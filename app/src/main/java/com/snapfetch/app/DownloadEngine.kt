package com.snapfetch.app

import android.content.Context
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

data class DownloadTaskItem(
    val id: String,
    val title: String,
    val formatLabel: String,
    val progress: Float = 0f,
    val status: String = "Starting..."
)

object DownloadEngine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _tasks = MutableStateFlow<List<DownloadTaskItem>>(emptyList())
    val tasks = _tasks.asStateFlow()

    fun startDownload(
        context: Context,
        url: String,
        title: String,
        option: MediaFormatOption
    ) {
        val taskId = System.currentTimeMillis().toString()
        val item = DownloadTaskItem(
            id = taskId,
            title = title,
            formatLabel = "${option.label} • ${option.ext}"
        )
        _tasks.update { listOf(item) + it }

        scope.launch {
            val tempDir = File(context.cacheDir, "dl_$taskId").apply { mkdirs() }
            try {
                val request = YoutubeDLRequest(url).apply {
                    addOption("--no-playlist")
                    addOption("--concurrent-fragments", "8")
                    val cookieFile = File(context.filesDir, "yt_cookies.txt")
                    if (cookieFile.exists() && cookieFile.length() > 20L) {
                        addOption("--cookies", cookieFile.absolutePath)
                    } else {
                        addOption("--extractor-args", "youtube:player_client=tv,android_vr,web_safari")
                    }
                    addOption("--embed-metadata")
                    addOption("-o", "${tempDir.absolutePath}/%(title).80s.%(ext)s")

                    if (option.isAudioOnly) {
                        if (option.ext == "MP3" || option.ext == "FLAC") {
                            addOption("-f", option.ytdlFormatId ?: "bestaudio")
                            addOption("-x")
                            addOption("--audio-format", option.ext.lowercase())
                            addOption("--audio-quality", "0")
                            addOption("--embed-thumbnail")
                        } else {
                            addOption("-f", option.ytdlFormatId ?: "bestaudio")
                        }
                    } else {
                        addOption("-f", option.ytdlFormatId ?: "bestvideo+bestaudio/best")
                        val mergeExt = when (option.ext.lowercase()) {
                            "webm" -> "webm"
                            "mkv" -> "mkv"
                            else -> "mp4"
                        }
                        addOption("--merge-output-format", mergeExt)
                    }
                }

                YoutubeDL.getInstance().execute(request, taskId) { progress, _, _ ->
                    val cleanStatus = if (progress >= 0f) "${progress.toInt()}%" else "Processing..."
                    _tasks.update { list ->
                        list.map {
                            if (it.id == taskId) it.copy(
                                progress = (progress / 100f).coerceIn(0f, 1f),
                                status = cleanStatus
                            ) else it
                        }
                    }
                }

                val outFile = tempDir.listFiles()?.maxByOrNull { it.length() }
                val saved = if (outFile != null) {
                    _tasks.update { list ->
                        list.map { if (it.id == taskId) it.copy(status = "Saving to folder...") else it }
                    }
                    StorageHelper.moveTempToTarget(context, outFile, option.isAudioOnly)
                } else false

                _tasks.update { list ->
                    list.map {
                        if (it.id == taskId) it.copy(
                            progress = if (saved) 1f else it.progress,
                            status = if (saved) "Completed ✓" else "Failed to save"
                        ) else it
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                _tasks.update { list ->
                    list.map {
                        if (it.id == taskId) it.copy(status = "Error: ${e.message?.take(40)}") else it
                    }
                }
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }
}
