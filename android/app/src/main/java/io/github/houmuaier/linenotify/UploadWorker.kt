package io.github.houmuaier.linenotify

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Sends the queues to the server: exclusions, then messages, then images.
 * Runs when there is a network, and retries with backoff.
 */
class UploadWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    override fun doWork(): Result {
        val settings = Settings(applicationContext)
        val store = Store.get(applicationContext)
        val serverUrl = settings.serverUrl ?: return Result.success()
        if (settings.revoked) return Result.success()
        val token = settings.token ?: run {
            // The stored token cannot be read on this phone (restored data): pair again.
            settings.revoked = true
            return Result.success()
        }

        try {
            if (settings.exclusionsDirty) {
                Api.putExclusions(serverUrl, token, store.excludedEntries())
                settings.exclusionsDirty = false
            }
            while (true) {
                val batch = store.nextBatch(BATCH_SIZE)
                if (batch.isEmpty()) break
                Api.upload(serverUrl, token, batch)
                store.removeFromQueue(batch.map { it.rowId })
                settings.lastUploadAt = System.currentTimeMillis()
            }
            uploadHistory(store, settings, serverUrl, token)
            uploadMedia(store, settings, serverUrl, token)
            // While histories wait for tomorrow's budget, the line saying so stays on screen.
            if (System.currentTimeMillis() >= settings.historyPausedUntil) settings.lastError = null
            return Result.success()
        } catch (e: HttpStatusException) {
            if (e.status == 401) {
                // Another phone was paired, or this one was revoked. Stop until it is paired again.
                settings.revoked = true
                return Result.success()
            }
            settings.lastError = "HTTP ${e.status}" + (e.error?.let { " $it" } ?: "")
            // A 4xx will not fix itself by retrying; a 5xx might.
            return if (e.status in 400..499) Result.failure() else Result.retry()
        } catch (e: Exception) {
            settings.lastError = e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")
            return Result.retry()
        }
    }

    /**
     * Uploads queued images one at a time. An image the server refuses, or a
     * sticker LINE's server will not hand out, is dropped with a note in
     * lastError rather than blocking the queue. Network failures propagate,
     * so the run is retried.
     */
    private fun uploadMedia(store: Store, settings: Settings, serverUrl: String, token: String) {
        while (true) {
            val batch = store.nextMedia(MEDIA_BATCH)
            if (batch.isEmpty()) return
            for (media in batch) {
                val content = try {
                    load(media)
                } catch (e: HttpStatusException) {
                    if (e.status in 400..499) null else throw e
                } catch (e: NotAnImage) {
                    null
                }
                if (content == null) {
                    settings.lastError = "画像を取得できなかったため送信をやめました（${media.kind}）"
                    finish(store, media)
                    continue
                }
                try {
                    Api.uploadMedia(serverUrl, token, media, content.mime, content.bytes)
                } catch (e: HttpStatusException) {
                    if (e.status == 401 || e.status !in 400..499) throw e
                    settings.lastError = "サーバーが画像を受け付けませんでした（HTTP ${e.status}）"
                }
                finish(store, media)
                settings.lastUploadAt = System.currentTimeMillis()
            }
        }
    }

    /**
     * Sends queued chat histories a slice at a time. A history the server
     * refuses as malformed is dropped with a note, rather than blocking the queue.
     */
    private fun uploadHistory(store: Store, settings: Settings, serverUrl: String, token: String) {
        if (System.currentTimeMillis() < settings.historyPausedUntil) return
        while (true) {
            val batch = store.nextHistoryBatch(HISTORY_BATCH, HISTORY_CHARS) ?: return
            val kept = try {
                Api.uploadHistory(serverUrl, token, batch)
            } catch (e: HttpStatusException) {
                if (e.status == 429) {
                    // Today's budget for histories is used up: the rest goes up after it resets.
                    val delayMs = (e.retryAfterSeconds ?: DEFAULT_PAUSE_SECONDS) * 1000
                    val until = System.currentTimeMillis() + delayMs
                    settings.historyPausedUntil = until
                    settings.lastError = "トーク履歴は今日の送信量の上限に達しました。残り ${store.historyQueueSize()} 件は " +
                        android.text.format.DateFormat.format("M/d HH:mm", java.util.Date(until)) + " 以降に自動で送ります"
                    enqueueLater(applicationContext, delayMs)
                    return
                }
                if (e.status == 401 || e.status !in 400..499) throw e
                store.dropHistory(batch.import.importId)
                settings.lastError = "サーバーがトーク履歴を受け付けませんでした（HTTP ${e.status}）"
                continue
            }
            if (kept) store.removeHistory(batch.rowIds) else store.dropHistory(batch.import.importId)
            settings.lastUploadAt = System.currentTimeMillis()
        }
    }

    private class NotAnImage : IOException("not an image")

    private fun load(media: QueuedMedia): Downloaded? {
        media.filePath?.let { path ->
            val file = File(path)
            if (!file.exists()) return null
            return Downloaded(file.readBytes(), media.mime ?: "image/jpeg")
        }
        val url = media.sourceUrl ?: return null
        return try {
            Api.downloadImage(url)
        } catch (e: IOException) {
            if (e.message == "not an image" || e.message == "sticker too large") throw NotAnImage()
            throw e
        }
    }

    private fun finish(store: Store, media: QueuedMedia) {
        store.removeMedia(media.rowId)
        media.filePath?.let { File(it).delete() }
    }

    companion object {
        private const val BATCH_SIZE = 20
        private const val MEDIA_BATCH = 5
        // Kept small: the server matches each slice against what it already has, within a free plan's CPU budget.
        private const val HISTORY_BATCH = 100
        private const val HISTORY_CHARS = 80_000
        private const val DEFAULT_PAUSE_SECONDS = 6L * 60 * 60
        private const val LATER_WORK_NAME = "upload-later"
        private const val SOON_WORK_NAME = "upload-soon"
        private const val WORK_NAME = "upload"

        /**
         * Runs an upload in a minute, unless one is already waiting: messages
         * read off the screen while scrolling go up together.
         */
        fun enqueueSoon(context: Context) {
            val request = OneTimeWorkRequestBuilder<UploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInitialDelay(60, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(SOON_WORK_NAME, ExistingWorkPolicy.KEEP, request)
        }

        /** Runs an upload after [delayMs], replacing any earlier such request. */
        fun enqueueLater(context: Context, delayMs: Long) {
            val request = OneTimeWorkRequestBuilder<UploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(LATER_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }

        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<UploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            // Appended, not dropped, when a run is in progress: a message queued
            // just as that run finishes is still picked up by the next one.
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }
    }
}
