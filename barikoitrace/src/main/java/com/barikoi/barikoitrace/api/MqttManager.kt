package com.barikoi.barikoitrace.api

import android.content.Context
import android.location.Location
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.barikoi.barikoitrace.util.DateTimeUtils
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import info.mqtt.android.service.Ack
import info.mqtt.android.service.MqttAndroidClient
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.IMqttToken
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttException
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MqttDefaultFilePersistence
import kotlin.coroutines.resume

class MqttManager(
    private val context: Context,
    private val serverUri: String,
    private val userId: String,
    private val companyId: String,
    private val groupId: String,
    private val uuid: String,
    private val callback: MqttStatusCallback? = null,
    private var userName: String? = null,
    // Required now — was a hardcoded companion-object constant shared by
    // every consumer of this library. Caller
    // (LocTraceForegroundService) reads the real per-app/per-environment
    // credentials from TraceDataStore. See BarikoiTrace.initialize()'s doc
    // comment for the migration note on this breaking change.
    private val mqttUsername: String,
    private val mqttPassword: String,
    /**
     * Client id is `"$clientIdPrefix$userId-$uuid"`. Configurable because
     * brokers commonly gate authorization on a client-id pattern as well as on
     * username/password, so an ACL written for one platform refuses the other
     * with credentials that are perfectly correct. Matches the iOS SDK's
     * `TraceMqttClient.defaultClientIdPrefix` / `BarikoiTrace.setMqttClientIdPrefix`.
     */
    private val clientIdPrefix: String = DEFAULT_CLIENT_ID_PREFIX
) {
    interface MqttStatusCallback {
        fun onConnectionStatusChanged(connected: Boolean, message: String)
        fun onMessageDelivered(topic: String)
        fun onMessageReceived(topic: String, message: String)

        /**
         * The broker examined the CONNECT and refused it — bad credentials, or
         * a client id its ACL does not allow. Distinct from a failed
         * connection because retrying cannot fix it; the SDK stops the backoff
         * ladder rather than burning ten attempts on a guaranteed refusal.
         *
         * Default no-op so existing implementors keep compiling. Mirrors the
         * iOS SDK's `TraceMqttState.rejected`.
         */
        fun onConnectionRejected(message: String) {}
    }

    private val tag = "MqttManager"

    private val clientId = "$clientIdPrefix$userId-$uuid"
    private val deviceId = userId
    private val channelTopic = "company/$companyId/$groupId/$userId/location"

    private var mqttClient: MqttAndroidClient? = null
    private var isConnected = false
    private var isConnecting = false
    private var reconnectAttempts = 0
    private val maxReconnectAttempts = 10
    private val reconnectIntervalMs = 5000L
    private val handler = Handler(Looper.getMainLooper())

    /** Last time anything was handed to the broker, for the idle heartbeat. */
    @Volatile
    private var lastOutboundAt = 0L

    // The pinned paho.mqtt.android 4.4 stops scheduling keepalive PINGREQs
    // after the first one: Paho calls AlarmPingSender.schedule() from inside
    // the running PingWorker, and 4.4 skips enqueueing while that unique work
    // is still RUNNING. With nothing else going out, the broker drops the
    // client after 1.5x keepAliveInterval and every in-flight QoS1 token fails
    // with "Connection lost (32109)". Fixed upstream in 4.5.3, which needs a
    // Kotlin 2.4 / compileSdk 37 toolchain this module isn't on yet. Until
    // then, any small packet resets the broker's keepalive timer, so send one
    // whenever the connection has been quiet for HEARTBEAT_INTERVAL_MS.
    private val heartbeat = object : Runnable {
        override fun run() {
            val client = mqttClient
            if (client != null && isConnected &&
                System.currentTimeMillis() - lastOutboundAt >= HEARTBEAT_INTERVAL_MS
            ) {
                sendHeartbeat(client)
            }
            handler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
        }
    }

    private val mqttCallback = object : MqttCallbackExtended {
        override fun connectComplete(reconnect: Boolean, serverURI: String?) {
            isConnected = true
            isConnecting = false
            startHeartbeat()
            Log.i(tag, "Connected to MQTT broker")
            callback?.onConnectionStatusChanged(true, if (reconnect) "reconnected" else "connected")
        }

        override fun connectionLost(cause: Throwable?) {
            isConnected = false
            isConnecting = false
            handler.removeCallbacks(heartbeat)
            Log.e(tag, "Connection lost", cause)
            callback?.onConnectionStatusChanged(false, "Connection lost: ${cause?.message ?: "Unknown"}")
            scheduleReconnect()
        }

        override fun messageArrived(topic: String?, message: MqttMessage?) {
            val payloadBytes = message?.payload ?: run {
                Log.w(tag, "Message arrived with empty payload on topic: $topic")
                return
            }
            val payload = String(payloadBytes, Charsets.UTF_8)
            Log.d(tag, "Message arrived on topic: $topic - $payload")
            callback?.onMessageReceived(topic ?: "", payload)
        }

        override fun deliveryComplete(token: IMqttDeliveryToken?) {
            try {
                val topics = token?.topics
                if (!topics.isNullOrEmpty()) {
                    Log.d(tag, "Message delivered to topic: ${topics[0]}")
                    callback?.onMessageDelivered(topics[0])
                }
            } catch (e: Exception) {
                Log.e(tag, "Error in delivery complete", e)
            }
        }
    }

    fun connect() {
        if (isConnecting) return

        val client = mqttClient ?: MqttAndroidClient(
            context, serverUri, clientId,
            Ack.AUTO_ACK, MqttDefaultFilePersistence(context.filesDir.absolutePath), false, 100
        ).also { mqttClient = it }

        if (client.isConnected) {
            isConnected = true
            startHeartbeat()
            callback?.onConnectionStatusChanged(true, "already connected")
            return
        }

        isConnecting = true
        client.setCallback(mqttCallback)
        val options = createConnectionOptions()

        Log.d(tag, "Attempting to connect to MQTT broker: $serverUri")
        callback?.onConnectionStatusChanged(false, "Connecting...")

        client.connect(options, null, object : IMqttActionListener {
            override fun onSuccess(asyncActionToken: IMqttToken?) {
                isConnected = true
                isConnecting = false
                reconnectAttempts = 0
                startHeartbeat()
                Log.i(tag, "Connected to MQTT broker")
                callback?.onConnectionStatusChanged(true, "Connected")
            }

            override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                isConnected = false
                isConnecting = false
                Log.e(tag, "Connection failed", exception)

                // A refusal the broker made deliberately is not worth
                // retrying: the same CONNECT will be refused every time, and
                // ten attempts only delay the one message the integrator
                // needs to see. Same three cases the iOS SDK treats as
                // permanent (notAuthorized / badUsernameOrPassword /
                // identifierRejected).
                if (isPermanentRefusal(exception)) {
                    val message = "Broker refused the connection (${refusalReason(exception)}) — " +
                        "check the mqttUsername/mqttPassword passed to BarikoiTrace.initialize"
                    Log.e(tag, message)
                    callback?.onConnectionRejected(message)
                    return
                }

                callback?.onConnectionStatusChanged(false, "Connection failed: ${exception?.message}")
                scheduleReconnect()
            }
        })
    }

    /** CONNACK codes that no amount of retrying will change. */
    private fun isPermanentRefusal(exception: Throwable?): Boolean {
        val code = (exception as? MqttException)?.reasonCode?.toInt() ?: return false
        return code == MqttException.REASON_CODE_FAILED_AUTHENTICATION.toInt() ||
            code == MqttException.REASON_CODE_NOT_AUTHORIZED.toInt() ||
            code == MqttException.REASON_CODE_INVALID_CLIENT_ID.toInt()
    }

    private fun refusalReason(exception: Throwable?): String =
        when ((exception as? MqttException)?.reasonCode?.toInt()) {
            MqttException.REASON_CODE_FAILED_AUTHENTICATION.toInt() -> "badUsernameOrPassword"
            MqttException.REASON_CODE_NOT_AUTHORIZED.toInt() -> "notAuthorized"
            MqttException.REASON_CODE_INVALID_CLIENT_ID.toInt() -> "identifierRejected"
            else -> exception?.message ?: "unknown"
        }

    private fun createConnectionOptions(): MqttConnectOptions {
        return MqttConnectOptions().apply {
            // Off, matching iOS: this class already owns an explicit backoff
            // ladder in scheduleReconnect(), and Paho's own reconnect ran
            // alongside it — two mechanisms racing on one connection, with the
            // Paho one ignoring the permanent-refusal rule above.
            isAutomaticReconnect = false
            isCleanSession = false
            keepAliveInterval = 60
            serverURIs = arrayOf(this@MqttManager.serverUri)
            try {
                setWill("device/$deviceId/status", "offline".toByteArray(), 1, true)
            } catch (e: Exception) {
                Log.e(tag, "Error setting LWT", e)
            }
            userName = mqttUsername
            password = mqttPassword.toCharArray()
        }
    }

    private fun startHeartbeat() {
        lastOutboundAt = System.currentTimeMillis()
        handler.removeCallbacks(heartbeat)
        handler.postDelayed(heartbeat, HEARTBEAT_INTERVAL_MS)
    }

    private fun sendHeartbeat(client: MqttAndroidClient) {
        try {
            // QoS 0, not retained, on the topic the LWT already uses, so a
            // broker ACL that allows the will also allows this.
            val message = MqttMessage("online".toByteArray()).apply {
                qos = 0
                isRetained = false
            }
            client.publish("device/$deviceId/status", message)
            lastOutboundAt = System.currentTimeMillis()
        } catch (e: Exception) {
            Log.w(tag, "Heartbeat publish failed", e)
        }
    }

    private fun scheduleReconnect() {
        if (isConnecting) return
        isConnecting = true
        if (reconnectAttempts >= maxReconnectAttempts) {
            reconnectAttempts = 0
            isConnecting = false
            return
        }

        val delay = (reconnectIntervalMs * (1L shl reconnectAttempts.coerceAtMost(4))).coerceAtMost(60_000L)
        reconnectAttempts++
        Log.d(tag, "Scheduling reconnect in ${delay}ms, attempt $reconnectAttempts")

        handler.postDelayed({
            isConnecting = false
            if (!isConnected) connect()
        }, delay)
    }

    internal fun buildLocationJson(
        location: Location,
        tripId: String? = null,
        tripStatus: String = "active"
    ): JsonObject {
        return JsonObject().apply {
            addProperty("latitude", location.latitude)
            addProperty("longitude", location.longitude)
            addProperty("gpx_time", DateTimeUtils.getDateTimeLocal(location.time))
            addProperty("user_id", deviceId)
            addProperty("company_id", companyId)
            addProperty("speed", location.speed)
            addProperty("bearing", location.bearing)
            addProperty("altitude", location.altitude)
            addProperty("accuracy", location.accuracy)
            userName?.takeIf { it.isNotBlank() }?.let {
                addProperty("user_name", it)
            }
            tripId?.let {
                addProperty("trip_id", it)
                addProperty("trip_status", tripStatus)
            }
        }
    }

    fun updateUserName(name: String?) {
        userName = name
    }

    fun publishLocation(location: Location, tripId: String? = null, tripStatus: String = "active") {
        try {
            val locationData = buildLocationJson(location, tripId, tripStatus)
            Log.d(tag, "Publishing location: $locationData")
            publishMessage(channelTopic, locationData.toString(), 1, false)
        } catch (e: Exception) {
            Log.e(tag, "Error creating location JSON", e)
        }
    }

    fun publishLocationJson(json: JsonObject) {
        Log.d(tag, "Publishing offline location: $json")
        publishMessage(channelTopic, json.toString(), 1, false)
    }

    /**
     * Publishes one queued offline row and suspends until the broker has
     * acknowledged it (PUBACK for QoS 1). Returns false if it was refused
     * locally (e.g. 32202 "Too many publishes in progress"), the connection
     * dropped, or no answer came within [timeoutMs]. The offline flush deletes
     * a row only when this returns true.
     */
    suspend fun publishLocationJsonAwait(json: JsonObject, timeoutMs: Long = PUBLISH_ACK_TIMEOUT_MS): Boolean {
        val client = mqttClient
        if (client == null || !isConnected) return false
        val message = MqttMessage(json.toString().toByteArray()).apply {
            qos = 1
            isRetained = false
        }
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                try {
                    lastOutboundAt = System.currentTimeMillis()
                    client.publish(channelTopic, message, null, object : IMqttActionListener {
                        override fun onSuccess(asyncActionToken: IMqttToken?) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                            Log.w(tag, "Offline row not delivered", exception)
                            if (cont.isActive) cont.resume(false)
                        }
                    })
                } catch (e: Exception) {
                    Log.w(tag, "Offline row publish threw", e)
                    if (cont.isActive) cont.resume(false)
                }
            }
        } ?: false
    }

    fun publishOfflineBatch(jsonArray: JsonArray) {
        Log.d(tag, "Publishing offline batch: $jsonArray")
        publishMessage(channelTopic, jsonArray.toString(), 1, false)
    }

    private fun publishMessage(topic: String, payload: String, qos: Int, retained: Boolean) {
        val client = mqttClient
        if (client != null && isConnected) {
            val message = MqttMessage(payload.toByteArray()).apply {
                this.qos = qos
                isRetained = retained
            }
            lastOutboundAt = System.currentTimeMillis()
            client.publish(topic, message, null, object : IMqttActionListener {
                override fun onSuccess(asyncActionToken: IMqttToken?) {
                    Log.d(tag, "Published to topic: $topic")
                }

                override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                    Log.e(tag, "Failed to publish to topic: $topic", exception)
                }
            })
        } else {
            Log.w(tag, "Cannot publish - not connected")
        }
    }

    fun isConnected(): Boolean = isConnected && mqttClient?.isConnected == true

    fun destroy() {
        handler.removeCallbacksAndMessages(null)
        val client = mqttClient ?: return
        
        isConnecting = false
        reconnectAttempts = 0
        
        client.removeCallback(mqttCallback)
        try {
            if (client.isConnected) {
                client.disconnect(1000, null, object : IMqttActionListener {
                    override fun onSuccess(asyncActionToken: IMqttToken?) {
                        Log.i(tag, "Disconnected from MQTT broker")
                    }
                    override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                        Log.e(tag, "Failed to disconnect", exception)
                    }
                })
            } else {
                client.close()
            }
        } catch (e: IllegalArgumentException) {
            Log.d(tag, "MQTT client already released: ${e.message}")
        } catch (e: Exception) {
            Log.e(tag, "Error during destroy", e)
        } finally {
            client.unregisterResources()
            mqttClient = null
            isConnected = false
        }
    }

    companion object {
        /**
         * Default client-id prefix. The iOS SDK's counterpart is
         * `TraceMqttClient.defaultClientIdPrefix` (`"iOSClient-"`), so a
         * broker ACL that authorizes by client id has to allow both.
         */
        const val DEFAULT_CLIENT_ID_PREFIX = "AndroidClient-"

        /** Under half of keepAliveInterval (60s), so the broker never sees 90s of silence. */
        internal const val HEARTBEAT_INTERVAL_MS = 25_000L

        internal const val PUBLISH_ACK_TIMEOUT_MS = 30_000L
    }
}
