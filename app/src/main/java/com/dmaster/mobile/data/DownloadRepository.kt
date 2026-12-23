package com.dmaster.mobile.data

import android.content.Context
import com.dmaster.mobile.model.DownloadStatus
import com.dmaster.mobile.model.DownloadTask
import com.dmaster.mobile.model.ResolvedMedia
import com.dmaster.mobile.model.StreamKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

class DownloadRepository(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _tasks = MutableStateFlow(loadTasks())
    val tasksFlow: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    /** Latest detected/resolved media items (newest first) shown in Overlay & MainActivity. */
    private val _detectedMedia = MutableStateFlow<List<ResolvedMedia>>(emptyList())
    val detectedMediaFlow: StateFlow<List<ResolvedMedia>> = _detectedMedia.asStateFlow()

    private val _lastSharedUrl = MutableStateFlow("")
    val lastSharedUrlFlow: StateFlow<String> = _lastSharedUrl.asStateFlow()

    fun setLastSharedUrl(url: String) {
        _lastSharedUrl.value = url
    }

    fun upsertDetected(media: ResolvedMedia) {
        val current = _detectedMedia.value.toMutableList()
        current.removeAll { it.sourcePageUrl == media.sourcePageUrl }
        current.add(0, media)
        if (current.size > 30) current.subList(30, current.size).clear()
        _detectedMedia.value = current
    }

    fun clearDetected() {
        _detectedMedia.value = emptyList()
    }

    fun addTask(task: DownloadTask) {
        val next = (_tasks.value.toMutableList()).apply {
            add(0, task)
            if (size > 80) subList(80, size).clear()
        }
        _tasks.value = next
        persistTasks(next)
    }

    fun updateTask(taskId: String, transform: (DownloadTask) -> DownloadTask) {
        var changed = false
        val next = _tasks.value.map { t ->
            if (t.id == taskId) {
                changed = true
                transform(t)
            } else {
                t
            }
        }
        if (changed) {
            _tasks.value = next
            val updated = next.firstOrNull { it.id == taskId }
            if (updated != null && updated.status in TERMINAL_STATES) {
                persistTasks(next)
            }
        }
    }

    fun removeTask(taskId: String) {
        val next = _tasks.value.filterNot { it.id == taskId }
        _tasks.value = next
        persistTasks(next)
    }

    fun clearCompleted() {
        val next = _tasks.value.filter { it.status !in TERMINAL_STATES }
        _tasks.value = next
        persistTasks(next)
    }

    fun getTask(taskId: String): DownloadTask? = _tasks.value.firstOrNull { it.id == taskId }

    private fun persistTasks(list: List<DownloadTask>) {
        val arr = JSONArray()
        list.take(60).forEach { t ->
            val obj = JSONObject().apply {
                put("id", t.id)
                put("title", t.title)
                put("url", t.url)
                put("audioUrl", t.audioUrl ?: "")
                put("subtitleUrl", t.subtitleUrl ?: "")
                put("pageUrl", t.pageUrl)
                put("kind", t.kind.name)
                put("qualityLabel", t.qualityLabel)
                put("thumbnailUrl", t.thumbnailUrl)
                put("width", t.width)
                put("height", t.height)
                put("isLive", t.isLive)
                put("durationSec", t.durationSec)
                put("status", t.status.name)
                put("percent", t.percent)
                put("downloadedBytes", t.downloadedBytes)
                put("totalBytes", t.totalBytes)
                put("savedUri", t.savedUri)
                put("savedPath", t.savedPath)
                put("error", t.error)
                put("createdAt", t.createdAt)
            }
            arr.put(obj)
        }
        prefs.edit().putString(KEY_TASKS, arr.toString()).apply()
    }

    private fun loadTasks(): List<DownloadTask> {
        val raw = prefs.getString(KEY_TASKS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val parsedStatus = runCatching { DownloadStatus.valueOf(o.getString("status")) }
                        .getOrDefault(DownloadStatus.FAILED)
                    val safeStatus = if (parsedStatus !in TERMINAL_STATES) DownloadStatus.FAILED else parsedStatus
                    add(
                        DownloadTask(
                            id = o.getString("id"),
                            title = o.optString("title", "Video"),
                            url = o.optString("url", ""),
                            audioUrl = o.optString("audioUrl").ifBlank { null },
                            subtitleUrl = o.optString("subtitleUrl").ifBlank { null },
                            pageUrl = o.optString("pageUrl", ""),
                            kind = runCatching { StreamKind.valueOf(o.getString("kind")) }
                                .getOrDefault(StreamKind.DIRECT),
                            qualityLabel = o.optString("qualityLabel", "Best"),
                            thumbnailUrl = o.optString("thumbnailUrl", ""),
                            width = o.optInt("width", 0),
                            height = o.optInt("height", 0),
                            isLive = o.optBoolean("isLive", false),
                            durationSec = o.optDouble("durationSec", 0.0),
                            status = safeStatus,
                            percent = o.optInt("percent", 0),
                            downloadedBytes = o.optLong("downloadedBytes", 0L),
                            totalBytes = o.optLong("totalBytes", 0L),
                            savedUri = o.optString("savedUri", ""),
                            savedPath = o.optString("savedPath", ""),
                            error = if (parsedStatus !in TERMINAL_STATES) "Interrupted by app restart" else o.optString("error", ""),
                            createdAt = o.optLong("createdAt", 0L)
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    companion object {
        private const val PREFS_NAME = "dmaster_downloads"
        private const val KEY_TASKS = "tasks_json"
        val TERMINAL_STATES = setOf(
            DownloadStatus.COMPLETED,
            DownloadStatus.FAILED,
            DownloadStatus.CANCELLED
        )
    }
}
