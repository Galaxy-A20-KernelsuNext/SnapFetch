package com.snapfetch.app

import android.content.Context
import android.net.Uri
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.Collections

enum class TaskState { QUEUED, DOWNLOADING, PAUSED, COMPLETED, ERROR }

data class DownloadTaskItem(
    val id: String,
    val url: String,
    val title: String,
    val option: MediaFormatOption,
    val state: TaskState = TaskState.QUEUED,
    val progress: Float = 0f,
    val speedText: String = "",
    val status: String = "Queued...",
    val errorMsg: String? = null,
    val savedUri: Uri? = null,
    val mimeType: String = "video/mp4"
)

object DownloadEngine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _tasks = MutableStateFlow<List<DownloadTaskItem>>(emptyList())
    val tasks = _tasks.asStateFlow()

    private val activeIds = Collections.synchronizedSet(mutableSetOf<String>())
    private val pausedIds = Collections.synchronizedSet(mutableSetOf<String>())
    private val cancelledIds = Collections.synchronizedSet(mutableSetOf<String>())
    private val speedRegex = Regex("at\\s+(\\S+/s)")

    fun hasActiveTasks(): Boolean = _tasks.value.any {
        it.state == TaskState.DOWNLOADING || it.state == TaskState.QUEUED
    }

    fun getActiveTempIds(): Set<String> = _tasks.value
        .filter { it.state == TaskState.DOWNLOADING || it.state == TaskState.PAUSED || it.state == TaskState.QUEUED }
        .map { it.id }.toSet()

    fun enqueue(context: Context, url: String, title: String, option: MediaFormatOption) {
        val taskId = System.currentTimeMillis().toString()
        val mime = StorageHelper.getMime(option.ext, option.isAudioOnly)
        val item = DownloadTaskItem(
            id = taskId,
            url = url,
            title = title,
            option = option,
            mimeType = mime
        )
        _tasks.update { listOf(item) + it }
        DownloadService.start(context)
        tryStartNext(context.applicationContext)
    }

    fun pauseTask(context: Context, taskId: String) {
        pausedIds.add(taskId)
        YoutubeDL.getInstance().destroyProcessById(taskId)
        updateTask(taskId) { it.copy(state = TaskState.PAUSED, status = "Paused", speedText = "") }
        activeIds.remove(taskId)
        tryStartNext(context.applicationContext)
        DownloadService.stopIfIdle(context)
    }

    fun resumeOrRetry(context: Context, taskId: String) {
        pausedIds.remove(taskId)
        cancelledIds.remove(taskId)
        updateTask(taskId) {
            it.copy(state = TaskState.QUEUED, status = "Queued...", errorMsg = null)
        }
        DownloadService.start(context)
        tryStartNext(context.applicationContext)
    }

    fun cancelTask(context: Context, taskId: String) {
        cancelledIds.add(taskId)
        YoutubeDL.getInstance().destroyProcessById(taskId)
        activeIds.remove(taskId)
        File(context.cacheDir, "dl_$taskId").deleteRecursively()
        _tasks.update { list -> list.filterNot { it.id == taskId } }
        tryStartNext(context.applicationContext)
        DownloadService.stopIfIdle(context)
    }

    fun deleteTask(context: Context, taskId: String) {
        cancelTask(context, taskId)
    }

    @Synchronized
    private fun tryStartNext(context: Context) {
        val limit = SettingsStore.concurrentLimit.value
        while (activeIds.size < limit) {
            val next = _tasks.value.lastOrNull { it.state == TaskState.QUEUED } ?: break
            activeIds.add(next.id)
            runTask(context, next.id)
        }
    }

    private fun runTask(context: Context, taskId: String) {
        val task = _tasks.value.find { it.id == taskId } ?: run {
            activeIds.remove(taskId)
            return
        }

        updateTask(taskId) { it.copy(state = TaskState.DOWNLOADING, status = "Connecting...", errorMsg = null) }

        scope.launch {
            val tempDir = File(context.cacheDir, "dl_$taskId").apply { mkdirs() }
            try {
                val opt = task.option
                val request = YoutubeDLRequest(task.url).apply {
                    addOption("--no-playlist")
                    addOption("--newline")
                    addOption("--continue")
                    addOption("--concurrent-fragments", "6")
                    val cookieFile = File(context.filesDir, "yt_cookies.txt")
                    if (cookieFile.exists() && cookieFile.length() > 20L) {
                        addOption("--cookies", cookieFile.absolutePath)
                    } else {
                        addOption("--extractor-args", "youtube:player_client=tv,android_vr,web_safari")
                    }
                    addOption("--embed-metadata")
                    addOption("-o", "${tempDir.absolutePath}/%(title).70s.%(ext)s")

                    if (opt.isAudioOnly) {
                        if (opt.ext == "MP3" || opt.ext == "FLAC") {
                            addOption("-f", opt.ytdlFormatId ?: "bestaudio")
                            addOption("-x")
                            addOption("--audio-format", opt.ext.lowercase())
                            addOption("--audio-quality", "0")
                            addOption("--embed-thumbnail")
                        } else {
                            addOption("-f", opt.ytdlFormatId ?: "bestaudio")
                        }
                    } else {
                        addOption("-f", opt.ytdlFormatId ?: "bestvideo+bestaudio/best")
                        val mergeExt = when (opt.ext.lowercase()) {
                            "webm" -> "webm"
                            "mkv" -> "mkv"
                            else -> "mp4"
                        }
                        addOption("--merge-output-format", mergeExt)
                    }
                }

                YoutubeDL.getInstance().execute(request, taskId) { progress, _, line ->
                    if (pausedIds.contains(taskId) || cancelledIds.contains(taskId)) return@execute
                    val speed = speedRegex.find(line)?.groupValues?.get(1).orEmpty()
                    val isMerging = line.contains("[Merger]") || line.contains("[ffmpeg]") || line.contains("[ExtractAudio]")
                    val pctInt = progress.toInt().coerceIn(0, 100)
                    val statusMsg = when {
                        isMerging -> "Merging audio & video..."
                        progress >= 0f -> if (speed.isNotEmpty()) "$pctInt% • $speed" else "$pctInt%"
                        else -> "Starting..."
                    }
                    updateTask(taskId) {
                        if (it.state == TaskState.DOWNLOADING) {
                            it.copy(
                                progress = if (progress >= 0f) (progress / 100f).coerceIn(0f, 1f) else it.progress,
                                speedText = speed,
                                status = statusMsg
                            )
                        } else it
                    }
                    DownloadService.updateProgressNotification(
                        context, taskId, task.title,
                        if (isMerging || progress < 0f) -1 else pctInt,
                        statusMsg
                    )
                }

                if (pausedIds.remove(taskId)) return@launch
                if (cancelledIds.remove(taskId)) {
                    tempDir.deleteRecursively()
                    return@launch
                }

                updateTask(taskId) { it.copy(status = "Saving to folder...", progress = 0.99f) }

                val outFile = tempDir.listFiles()
                    ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") && !it.name.endsWith(".temp") }
                    ?.maxByOrNull { it.length() }

                val savedUri = if (outFile != null) {
                    StorageHelper.moveTempToTarget(context, outFile, opt.isAudioOnly)
                } else null

                tempDir.deleteRecursively()

                if (savedUri != null) {
                    updateTask(taskId) {
                        it.copy(
                            state = TaskState.COMPLETED,
                            progress = 1f,
                            speedText = "",
                            status = "Saved to ${StorageHelper.getFolderDisplayName(context, opt.isAudioOnly)} ✓",
                            savedUri = savedUri
                        )
                    }
                    DownloadService.showCompletedNotification(context, taskId, task.title, savedUri, task.mimeType)
                } else {
                    updateTask(taskId) {
                        it.copy(state = TaskState.ERROR, status = "Failed", errorMsg = "Output file could not be saved")
                    }
                }
            } catch (e: Exception) {
                if (pausedIds.remove(taskId)) return@launch
                if (cancelledIds.remove(taskId)) {
                    tempDir.deleteRecursively()
                    return@launch
                }
                val msg = e.message?.lines()?.lastOrNull { it.isNotBlank() }?.take(90) ?: "Download failed"
                updateTask(taskId) {
                    it.copy(state = TaskState.ERROR, status = "Failed", speedText = "", errorMsg = msg)
                }
            } finally {
                activeIds.remove(taskId)
                tryStartNext(context)
                DownloadService.stopIfIdle(context)
            }
        }
    }

    private fun updateTask(taskId: String, transform: (DownloadTaskItem) -> DownloadTaskItem) {
        _tasks.update { list -> list.map { if (it.id == taskId) transform(it) else it } }
    }
}
