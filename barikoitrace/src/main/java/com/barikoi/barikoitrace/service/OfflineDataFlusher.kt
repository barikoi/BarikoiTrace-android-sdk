package com.barikoi.barikoitrace.service

import com.barikoi.barikoitrace.storage.OfflineLocationDao
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

internal class OfflineDataFlusher(
    private val dao: OfflineLocationDao,
    private val publish: suspend (JsonObject) -> Unit
) {
    companion object {
        private val legacyUtc = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        // The foreground service and background worker share a single publisher.
        private val syncMutex = Mutex()
    }

    suspend fun flush(userId: String) {
        // Reconnect and location callbacks may request a flush at the same time.
        if (!syncMutex.tryLock()) return
        try {
            do {
                currentCoroutineContext().ensureActive()
            } while (flushBatch(userId))
        } finally {
            syncMutex.unlock()
        }
    }

    /** The publisher must return only after delivery is confirmed, or throw on failure. */
    suspend fun flushBatch(userId: String): Boolean {
        val batch = dao.getBatch()
        for (entity in batch) {
            val json = JsonParser.parseString(entity.json).asJsonObject
            if (!json.has("user_id")) json.addProperty("user_id", userId)
            check(json["user_id"].asString == userId) { "Queued location belongs to a different user" }
            // Earlier versions stored UTC wall time without a zone or milliseconds.
            json.get("gpx_time")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.let {
                val millis = it.asString.toLongOrNull() ?: runCatching {
                    LocalDateTime.parse(it.asString, legacyUtc).toInstant(ZoneOffset.UTC).toEpochMilli()
                }.getOrNull()
                if (millis != null) json.addProperty("gpx_time", millis)
            }
            publish(json)
            // Delete exactly the delivered row; concurrent inserts must survive.
            dao.deleteById(entity.id)
        }
        return batch.isNotEmpty()
    }
}
