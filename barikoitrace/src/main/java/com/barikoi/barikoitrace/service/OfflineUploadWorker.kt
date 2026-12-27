package com.barikoi.barikoitrace.service

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.barikoi.barikoitrace.api.ApiRoutes
import com.barikoi.barikoitrace.api.MqttManager
import com.barikoi.barikoitrace.storage.OfflineLocationDb
import com.barikoi.barikoitrace.storage.TraceDataStore
import com.barikoi.barikoitrace.util.TraceLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

/** Drain stopped sessions without restarting location collection or announcing presence. */
internal class OfflineUploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    companion object {
        fun schedule(context: Context) {
            val request = OneTimeWorkRequestBuilder<OfflineUploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            try {
                WorkManager.getInstance(context).enqueueUniqueWork(
                    "barikoi-trace-upload", ExistingWorkPolicy.APPEND_OR_REPLACE, request
                )
            } catch (e: IllegalStateException) {
                // Hosts with custom WorkManager initialization can still drain on reconnect.
                TraceLogger(context, "TraceUpload").w("Background upload unavailable", e)
            }
        }
    }

    override suspend fun doWork(): Result {
        val store = TraceDataStore(applicationContext)
        val dao = OfflineLocationDb.getInstance(applicationContext).locationDao()
        val user = store.getUser() ?: return Result.success()
        if (dao.getCount() == 0) return Result.success()
        val ready = CompletableDeferred<Unit>()
        val mqtt = MqttManager(
            applicationContext, store.getMqttUrl() ?: ApiRoutes.MQTT_URL, user.userId,
            user.companyId.orEmpty(), user.group.orEmpty(), "upload-$id",
            object : MqttManager.MqttStatusCallback {
                override fun onConnectionStatusChanged(connected: Boolean, message: String) {
                    if (connected) ready.complete(Unit)
                }
                override fun onMessageDelivered(topic: String) = Unit
                override fun onMessageReceived(topic: String, message: String) = Unit
            }
        ).apply { reportPresence = false }
        return try {
            mqtt.connect()
            withTimeout(30_000L) { ready.await() }
            OfflineDataFlusher(dao) {
                check(store.getUserId() == user.userId)
                mqtt.publishLocationJsonAndAwaitDelivery(it)
            }.flush(user.userId)
            if (dao.getCount() == 0) Result.success() else Result.retry()
        } catch (_: TimeoutCancellationException) {
            Result.retry()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TraceLogger(applicationContext, "TraceUpload").w("Retrying queued locations", e)
            Result.retry()
        } finally {
            mqtt.destroy()
        }
    }
}
