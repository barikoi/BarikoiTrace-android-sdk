package com.barikoi.barikoitrace.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.media.RingtoneManager
import android.os.Build
import android.os.IBinder
import com.barikoi.barikoitrace.R
import com.barikoi.barikoitrace.api.ApiRoutes
import com.barikoi.barikoitrace.api.MqttManager
import com.barikoi.barikoitrace.api.locationPayload
import com.barikoi.barikoitrace.location.LocationEngine
import com.barikoi.barikoitrace.location.LocationUpdateListener
import com.barikoi.barikoitrace.model.TraceError
import com.barikoi.barikoitrace.storage.OfflineLocationEntity
import com.barikoi.barikoitrace.storage.TraceDataStore
import com.barikoi.barikoitrace.util.SystemSettingsManager
import com.barikoi.barikoitrace.util.TraceLogger
import com.google.gson.JsonObject
import java.lang.ref.WeakReference
import java.time.LocalTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class LocTraceForegroundService : Service(), LocationUpdateListener {

    companion object {
        private const val TAG = "LocTraceService"
        private const val CHANNEL_ID = "BarikoiTrace"
        private const val NOTIFICATION_ID = 1
        @Volatile private var active = WeakReference<LocTraceForegroundService>(null)

        internal fun finishSession() {
            active.get()?.finishTracking()
        }

        internal val startup = ForegroundServiceStartup()
        internal const val ACTION_START_TRACKING = "com.barikoi.barikoitrace.action.START_TRACKING"
        const val ACTION_UPDATE_USER_NAME = "com.barikoi.barikoitrace.action.UPDATE_USER_NAME"
        const val ACTION_TRACE_MODE_CHANGED = "com.barikoi.barikoitrace.action.TRACE_MODE_CHANGED"
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val logger by lazy { TraceLogger(this, TAG) }
    private lateinit var dataStore: TraceDataStore
    private lateinit var locationEngine: LocationEngine
    private lateinit var offlineDb: com.barikoi.barikoitrace.storage.OfflineLocationDb
    private var mqttManager: MqttManager? = null
    private var connectionToken: Any? = null
    private var lastTripFix: JsonObject? = null
    private var pendingWrite: Job? = null
    private var finished = false
    private var directCompletion: Job? = null
    private var mqttUserId: String? = null
    private var foregroundStartFailed = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        active = WeakReference(this)
        ensureForegroundStarted()
    }

    @Synchronized
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!ensureForegroundStarted()) return START_NOT_STICKY

        // Only the manager's start command can consume its pending stop.
        if (intent?.action == ACTION_START_TRACKING && startup.onPromoted { stopSelf() }) {
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_UPDATE_USER_NAME) {
            handleUpdateUserName()
            return START_STICKY
        }

        if (intent?.action == ACTION_TRACE_MODE_CHANGED) {
            handleTraceModeChanged()
            return START_STICKY
        }

        try {
            finished = false
            dataStore = TraceDataStore(this)
            // Reuse the engine so it can remove its previous callback before restarting.
            if (!::locationEngine.isInitialized) locationEngine = LocationEngine(this)
            offlineDb = com.barikoi.barikoitrace.storage.OfflineLocationDb.getInstance(this)

            val user = dataStore.getUser()
            val uuid = dataStore.getDeviceToken()
            val traceMode = dataStore.getTraceMode()

            if (user != null && uuid != null) {
                val mqttUrl = dataStore.getMqttUrl() ?: ApiRoutes.MQTT_URL
                initializeMqtt(mqttUrl, user.userId, uuid, user.companyId ?: "", user.group ?: "", user.name)
            }

            locationEngine.startLocationUpdates(traceMode, this)
        } catch (e: Exception) {
            logger.e("Error starting service", e)
        }

        return START_STICKY
    }

    @Synchronized
    private fun finishTracking() {
        if (finished || !::dataStore.isInitialized || !::offlineDb.isInitialized) return
        finished = true
        val completion = lastTripFix?.takeIf {
            it["trip_id"].asString == dataStore.getLocalTripId() &&
                it["user_id"]?.asString == dataStore.getUserId()
        }?.apply { addProperty("trip_status", "completed") }
        lastTripFix = null
        val mqtt = mqttManager
        if (!dataStore.isOfflineTracking() && completion != null && mqtt?.isConnected() == true) {
            // Respect the storage opt-out, but give QoS 1 time to finish before disconnect.
            directCompletion = serviceScope.launch {
                try {
                    mqtt.publishLocationJsonAndAwaitDelivery(completion)
                } catch (e: Exception) {
                    logger.w("Trip completion was not confirmed", e)
                }
            }
        }
        runBlocking {
            pendingWrite?.join()
            val dao = offlineDb.locationDao()
            if (completion != null && dataStore.isOfflineTracking()) {
                dao.insert(OfflineLocationEntity(json = completion.toString()))
            }
            if (dao.getCount() > 0) OfflineUploadWorker.schedule(applicationContext)
        }
    }

    @Synchronized
    override fun onDestroy() {
        if (active.get() === this) active.clear()
        TraceConnectionState.clear(connectionToken)
        // A refresh or a sticky restart keeps its existing trip.
        if (::dataStore.isInitialized && !dataStore.isSdkTracking()) finishTracking()
        val client = mqttManager
        val completion = directCompletion
        if (completion == null) client?.destroy()
        else completion.invokeOnCompletion { client?.destroy() }
        mqttManager = null
        if (::locationEngine.isInitialized) locationEngine.stopLocationUpdates()
        super.onDestroy()
    }

    // --- LocationUpdateListener ---

    @Synchronized
    override fun onLocationReceived(location: Location) {
        if (finished) return
        val receivedAtMs = System.currentTimeMillis()
        val ageMs = receivedAtMs - location.time

        fun logFix(outcome: String) {
            logger.d(
                "Location update $outcome fixTimeMs=${location.time} receivedAtMs=$receivedAtMs " +
                    "ageMs=$ageMs accuracyM=${location.accuracy}"
            )
        }

        val traceMode = dataStore.getTraceMode()

        if (!traceMode.isWithinTrackingWindow(LocalTime.now())) {
            logFix("rejected reason=outside_tracking_window")
            finishTracking()
            runBlocking {
                dataStore.setSdkTracking(false)
                dataStore.clearLocalTrip()
            }
            stopSelf()
            return
        }

        if (ageMs > 10_000) {
            logFix("rejected reason=stale maxAgeMs=10000")
            return
        }

        if (SystemSettingsManager.checkIfMockProvider(this, location)) {
            logFix("rejected reason=mock_location")
            logger.w("Mock location detected")
            return
        }

        val traceModeAccuracy = traceMode.accuracyFilter
        if (location.accuracy > traceModeAccuracy.toFloat()) {
            logFix("rejected reason=poor_accuracy maxAccuracyM=$traceModeAccuracy")
            return
        }

        if (location.accuracy < 0) {
            logFix("rejected reason=invalid_accuracy")
            return
        }

        logFix("accepted")

        val user = dataStore.getUser()
        if (mqttUserId != null && mqttUserId != user?.userId) return
        val tripId = dataStore.getLocalTripId()
        val payload = locationPayload(location, user, tripId)
        lastTripFix = payload.takeIf { tripId != null }?.deepCopy()

        // Broadcast location to in-app subscribers
        if (dataStore.isBroadcasting()) {
            com.barikoi.barikoitrace.LocTraceManager.getInstance(this).broadcastLocation(location)
        }

        val mqtt = mqttManager
        if (!dataStore.isOfflineTracking()) {
            if (mqtt?.isConnected() == true) mqtt.publishLocation(location, tripId)
            return
        }

        // Serialize inserts only. Never hold up a later fix waiting for a network ACK.
        val previous = pendingWrite
        pendingWrite = serviceScope.launch {
            previous?.join()
            if (!dataStore.isOfflineTracking() || dataStore.getUserId() != user?.userId) return@launch
            try {
                offlineDb.locationDao().insert(OfflineLocationEntity(json = payload.toString()))
                if (mqtt?.isConnected() == true) flushOfflineData()
            } catch (e: Exception) {
                logger.e("Could not buffer location", e)
            }
        }
    }

    override fun onFailure(error: TraceError) {
        logger.e("Location update failed")
    }

    override fun onProviderAvailabilityChanged(available: Boolean) {
        if (!available) {
            showLocationDisabledNotification()
        } else {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(2)
        }
    }

    private fun handleUpdateUserName() {
        if (!::dataStore.isInitialized) dataStore = TraceDataStore(this)
        val name = dataStore.getUser()?.name
        val mqtt = mqttManager
        if (mqtt == null) {
            logger.w("updateUserName action ignored - MQTT not initialized")
            return
        }
        if (name.isNullOrBlank()) {
            logger.w("updateUserName action ignored - no stored user name")
            return
        }
        mqtt.updateUserName(name)
        logger.i("MQTT user name updated")
    }

    private fun handleTraceModeChanged() {
        try {
            if (!::dataStore.isInitialized) dataStore = TraceDataStore(this)
            if (!::locationEngine.isInitialized) locationEngine = LocationEngine(this)
            val traceMode = dataStore.getTraceMode()
            // startLocationUpdates stops the previous request first, so this safely replaces it
            locationEngine.startLocationUpdates(traceMode, this)
            logger.i(
                "Trace mode re-applied: interval=${traceMode.updateInterval}s distance=${traceMode.distanceFilter}m accuracyFilter=${traceMode.accuracyFilter}m"
            )
        } catch (e: Exception) {
            logger.e("Error applying new trace mode", e)
        }
    }

    // --- MQTT ---

    private fun initializeMqtt(
        serverUri: String, userId: String, uuid: String,
        companyId: String, groupId: String, userName: String?
    ) {
        // Tear down any previous client before replacing it (re-starts of the
        // service would otherwise leave the old connection alive)
        mqttManager?.destroy()
        val token = Any()
        connectionToken = token
        TraceConnectionState.bind(token)
        mqttUserId = userId
        mqttManager = MqttManager(
            this, serverUri, userId, companyId, groupId, uuid,
            callback = object : MqttManager.MqttStatusCallback {
                override fun onConnectionStatusChanged(connected: Boolean, message: String) {
                    TraceConnectionState.update(token, connected)
                    logger.i("MQTT connection status changed: connected=$connected")
                    if (connected) {
                        flushOfflineData()
                    }
                }
                override fun onMessageDelivered(topic: String) {
                    logger.d("MQTT message delivered")
                }
                override fun onMessageReceived(topic: String, message: String) {
                    if (topic.endsWith("/command")) {
                        logger.d("Received MQTT command")
                    }
                }
            },
            userName = userName
        )
        mqttManager?.connect()
    }

    // --- Offline Data Sync ---

    private fun flushOfflineData() {
        serviceScope.launch {
            val dao = offlineDb.locationDao()
            val mqtt = mqttManager
            if (mqtt == null || !mqtt.isConnected()) return@launch
            try {
                val userId = dataStore.getUserId() ?: return@launch
                OfflineDataFlusher(dao) {
                    check(mqtt === mqttManager && dataStore.getUserId() == userId)
                    check(mqttUserId == null || mqttUserId == userId)
                    mqtt.publishLocationJsonAndAwaitDelivery(it)
                }.flush(userId)
            } catch (e: TimeoutCancellationException) {
                OfflineUploadWorker.schedule(applicationContext)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.e("Auto-sync failed", e)
                OfflineUploadWorker.schedule(applicationContext)
            }
        }
    }

    // --- Notifications ---

    private fun ensureForegroundStarted(): Boolean {
        if (foregroundStartFailed) return false
        return try {
            startForegroundNotification()
            true
        } catch (e: Exception) {
            foregroundStartFailed = true
            startup.onPromotionFailed { stopSelf() }
            logger.e("Unable to start foreground service", e)
            false
        }
    }

    private fun startForegroundNotification() {
        val channelId = CHANNEL_ID
        val channelName = "Trace is running as Background service"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId, channelName, NotificationManager.IMPORTANCE_DEFAULT
            )
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }

        val notification = buildNotification(channelName)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(text: String): Notification {
        return androidx.core.app.NotificationCompat.Builder(this, CHANNEL_ID)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_trace_logo)
            .setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION))
            .setOngoing(true)
            .setForegroundServiceBehavior(androidx.core.app.NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun showLocationDisabledNotification() {
        val pm = packageManager
        val intent = pm.getLaunchIntentForPackage(packageName)
        val contentIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Need to turn on location service",
                NotificationManager.IMPORTANCE_HIGH
            )
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }

        val notification = androidx.core.app.NotificationCompat.Builder(this, CHANNEL_ID)
            .setCategory(Notification.CATEGORY_ERROR)
            .setContentText("Need to turn on location service")
            .setSmallIcon(R.drawable.ic_trace_logo)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_MAX)
            .setContentIntent(contentIntent)
            .build()

        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .notify(2, notification)
    }
}
