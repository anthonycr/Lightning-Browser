package acr.browser.lightning.browser.tab

import android.app.DownloadManager
import android.content.Context
import android.media.RingtoneManager
import android.net.Uri
import android.database.Cursor
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

data class VideoDownloadTask(
    val id: String,
    val fileName: String,
    val isHls: Boolean,
    val status: String,
    val processedMillis: Long = 0L,
    val downloadManagerId: Long? = null,
    val ffmpegSessionId: Long? = null,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = -1L,
    val outputUri: String? = null,
    val updatedAt: Long = System.currentTimeMillis()
) {
    val isActive: Boolean
        get() = status == STATUS_QUEUED || status == STATUS_RUNNING

    companion object {
        const val STATUS_QUEUED = "queued"
        const val STATUS_RUNNING = "running"
        const val STATUS_COMPLETED = "completed"
        const val STATUS_FAILED = "failed"
        const val STATUS_CANCELLED = "cancelled"
    }
}

object DownloadTaskManager {
    private const val PREFERENCES_NAME = "video_download_tasks"
    private const val TASKS_KEY = "tasks"

    private val lock = Any()
    private val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "lightning-download-tracker").apply { isDaemon = true }
    }
    private val watchers = ConcurrentHashMap<String, ScheduledFuture<*>>()
    private val mutableTasks = MutableStateFlow<List<VideoDownloadTask>>(emptyList())
    val tasks: StateFlow<List<VideoDownloadTask>> = mutableTasks
    @Volatile private var appContext: Context? = null

    fun initialize(context: Context) {
        val applicationContext = context.applicationContext
        synchronized(lock) {
            if (appContext != null) return
            appContext = applicationContext
            mutableTasks.value = readTasks(applicationContext)
                .map { task ->
                    if (task.isActive && task.downloadManagerId == null) {
                        task.copy(
                            status = VideoDownloadTask.STATUS_FAILED,
                            updatedAt = System.currentTimeMillis()
                        )
                    } else task
                }
            persistLocked()
        }
        mutableTasks.value.filter { it.isActive && it.downloadManagerId != null }
            .forEach { watchDownload(it.id, requireNotNull(it.downloadManagerId)) }
    }

    fun create(fileName: String, isHls: Boolean): String {
        initialize(requireNotNull(appContext) { "DownloadTaskManager is not initialized" })
        val id = UUID.randomUUID().toString()
        update(id) {
            VideoDownloadTask(
                id = id,
                fileName = fileName,
                isHls = isHls,
                status = VideoDownloadTask.STATUS_QUEUED
            )
        }
        return id
    }

    fun attachDownloadManagerId(taskId: String, downloadManagerId: Long) {
        update(taskId) { it.copy(downloadManagerId = downloadManagerId) }
        watchDownload(taskId, downloadManagerId)
    }

    fun attachFfmpegSession(taskId: String, sessionId: Long) {
        update(taskId) {
            if (!it.isActive) return@update it
            it.copy(status = VideoDownloadTask.STATUS_RUNNING, ffmpegSessionId = sessionId)
        }
    }

    fun updateFfmpegProgress(taskId: String, processedMillis: Long) {
        update(taskId) {
            if (!it.isActive) return@update it
            it.copy(
                status = VideoDownloadTask.STATUS_RUNNING,
                processedMillis = processedMillis,
                updatedAt = System.currentTimeMillis()
            )
        }
    }

    fun complete(taskId: String, outputUri: Uri?, bytes: Long) {
        val context = appContext
        val wasActive = tasks.value.firstOrNull { it.id == taskId }?.isActive == true
        if (!wasActive) return
        update(taskId) {
            it.copy(
                status = VideoDownloadTask.STATUS_COMPLETED,
                outputUri = outputUri?.toString() ?: it.outputUri,
                bytesDownloaded = bytes,
                totalBytes = bytes,
                updatedAt = System.currentTimeMillis()
            )
        }
        watchers.remove(taskId)?.cancel(false)
        if (wasActive && context != null) playCompletionSound(context)
    }

    fun fail(taskId: String) {
        if (tasks.value.none { it.id == taskId && it.isActive }) return
        update(taskId) {
            it.copy(status = VideoDownloadTask.STATUS_FAILED, updatedAt = System.currentTimeMillis())
        }
        watchers.remove(taskId)?.cancel(false)
    }

    fun cancel(taskId: String) {
        update(taskId) {
            it.copy(status = VideoDownloadTask.STATUS_CANCELLED, updatedAt = System.currentTimeMillis())
        }
        watchers.remove(taskId)?.cancel(false)
    }

    private fun update(taskId: String, transform: (VideoDownloadTask) -> VideoDownloadTask) {
        synchronized(lock) {
            val current = mutableTasks.value.toMutableList()
            val index = current.indexOfFirst { it.id == taskId }
            if (index >= 0) current[index] = transform(current[index])
            else {
                val created = transform(
                    VideoDownloadTask(
                        id = taskId,
                        fileName = taskId,
                        isHls = false,
                        status = VideoDownloadTask.STATUS_QUEUED
                    )
                )
                current.add(0, created)
            }
            mutableTasks.value = current
            persistLocked()
        }
    }

    private fun watchDownload(taskId: String, downloadManagerId: Long) {
        if (watchers.containsKey(taskId)) return
        val future = executor.scheduleWithFixedDelay(
            { queryDownload(taskId, downloadManagerId) },
            1L,
            1L,
            TimeUnit.SECONDS
        )
        val existing = watchers.putIfAbsent(taskId, future)
        if (existing != null) {
            future.cancel(false)
        } else if (tasks.value.none { it.id == taskId && it.isActive }) {
            watchers.remove(taskId, future)?.cancel(false)
        }
    }

    private fun queryDownload(taskId: String, downloadManagerId: Long) {
        val context = appContext ?: return
        val downloadManager = context.getSystemService(DownloadManager::class.java) ?: run {
            fail(taskId)
            return
        }
        val cursor: Cursor? = try {
            downloadManager.query(DownloadManager.Query().setFilterById(downloadManagerId))
        } catch (_: RuntimeException) {
            fail(taskId)
            return
        }
        if (cursor == null) {
            fail(taskId)
            return
        }
        cursor.use {
            if (!it.moveToFirst()) {
                fail(taskId)
                return
            }
            val statusIndex = it.getColumnIndex(DownloadManager.COLUMN_STATUS)
            val bytesIndex = it.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
            val totalIndex = it.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
            if (statusIndex < 0) {
                fail(taskId)
                return
            }
            val status = it.getInt(statusIndex)
            val bytes = if (bytesIndex >= 0) it.getLong(bytesIndex) else 0L
            val total = if (totalIndex >= 0) it.getLong(totalIndex) else -1L
            when (status) {
                DownloadManager.STATUS_SUCCESSFUL -> {
                    val uri = downloadManager.getUriForDownloadedFile(downloadManagerId)
                    complete(taskId, uri, bytes)
                }
                DownloadManager.STATUS_FAILED -> fail(taskId)
                else -> update(taskId) {
                    it.copy(
                        status = VideoDownloadTask.STATUS_RUNNING,
                        bytesDownloaded = bytes,
                        totalBytes = total,
                        updatedAt = System.currentTimeMillis()
                    )
                }
            }
        }
    }

    private fun readTasks(context: Context): List<VideoDownloadTask> {
        val stored = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            .getString(TASKS_KEY, null) ?: return emptyList()
        return try {
            val json = JSONArray(stored)
            (0 until json.length()).mapNotNull { index ->
                val item = json.optJSONObject(index) ?: return@mapNotNull null
                VideoDownloadTask(
                    id = item.getString("id"),
                    fileName = item.getString("fileName"),
                    isHls = item.optBoolean("isHls"),
                    status = item.optString("status", VideoDownloadTask.STATUS_FAILED),
                    processedMillis = item.optLong("processedMillis"),
                    downloadManagerId = item.takeIf { it.has("downloadManagerId") }
                        ?.optLong("downloadManagerId"),
                    ffmpegSessionId = item.takeIf { it.has("ffmpegSessionId") }
                        ?.optLong("ffmpegSessionId"),
                    bytesDownloaded = item.optLong("bytesDownloaded"),
                    totalBytes = item.optLong("totalBytes", -1L),
                    outputUri = item.optString("outputUri").takeIf(String::isNotBlank),
                    updatedAt = item.optLong("updatedAt", System.currentTimeMillis())
                )
            }
        } catch (e: JSONException) {
            Log.e(TAG, "Unable to restore saved video download history", e)
            emptyList()
        }
    }

    private fun persistLocked() {
        val context = appContext ?: return
        val json = JSONArray()
        mutableTasks.value.forEach { task ->
            json.put(
                JSONObject().apply {
                    put("id", task.id)
                    put("fileName", task.fileName)
                    put("isHls", task.isHls)
                    put("status", task.status)
                    put("processedMillis", task.processedMillis)
                    task.downloadManagerId?.let { put("downloadManagerId", it) }
                    task.ffmpegSessionId?.let { put("ffmpegSessionId", it) }
                    put("bytesDownloaded", task.bytesDownloaded)
                    put("totalBytes", task.totalBytes)
                    task.outputUri?.let { put("outputUri", it) }
                    put("updatedAt", task.updatedAt)
                }
            )
        }
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(TASKS_KEY, json.toString())
            .apply()
    }

    private fun playCompletionSound(context: Context) {
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION) ?: return
        RingtoneManager.getRingtone(context, uri)?.play()
    }

    private const val TAG = "DownloadTaskManager"
}
