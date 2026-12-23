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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Collections

enum class TaskState { QUEUED, DOWNLOADING, PAUSED, COMPLETED, ERROR }

data class DownloadTaskItem(
    val id: String,
    val url: String,
    val title: String,
    val uploader: String,
    val option: MediaFormatOption,
    val trimRange: String? = null,
    val state: TaskState = TaskState.QUEUED,
    val progress: Float = 0f,
    val speedText: String = "",
    val status: String = "In Queue",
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

    fun loadHistory(context: Context) {
        val file = File(context.filesDir, "history.json")
        if (!file.exists()) return
        runCatching {
            val arr = JSONArray(file.readText())
            val restored = mutableListOf<DownloadTaskItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val opt = MediaFormatOption(
                    id = obj.optString("optId", "hist"),
                    label = obj.optString("optLabel", "HD"),
                    ext = obj.optString("optExt", "MP4"),
                    codec = obj.optString("optCodec", "Auto"),
                    sizeText = "~",
                    isAudioOnly = obj.optBoolean("isAudio", false),
                    maxHeight = obj.optInt("maxHeight", 0).takeIf { it > 0 }
                )
                restored.add(
                    DownloadTaskItem(
                        id = obj.getString("id"),
                        url = obj.getString("url"),
                        title = obj.getString("title"),
                        uploader = obj.optString("uploader", ""),
                        option = opt,
                        state = TaskState.COMPLETED,
                        progress = 1f,
                        status = obj.optString("status", "Completed ✓"),
                        savedUri = obj.optString("savedUri").takeIf { it.isNotBlank() }?.let { Uri.parse(it) },
                        mimeType = obj.optString("mimeType", "video/mp4")
                    )
                )
            }
            _tasks.value = restored
        }
    }

    private fun persistHistory(context: Context) {
        val completed = _tasks.value.filter { it.state == TaskState.COMPLETED }.take(80)
        val arr = JSONArray()
        completed.forEach { t ->
            arr.put(JSONObject().apply {
                put("id", t.id)
                put("url", t.url)
                put("title", t.title)
                put("uploader", t.uploader)
                put("optId", t.option.id)
                put("optLabel", t.option.label)
                put("optExt", t.option.ext)
                put("optCodec", t.option.codec)
                put("isAudio", t.option.isAudioOnly)
                put("maxHeight", t.option.maxHeight ?: 0)
                put("status", t.status)
                put("savedUri", t.savedUri?.toString().orEmpty())
                put("mimeType", t.mimeType)
            })
        }
        runCatching { File(context.filesDir, "history.json").writeText(arr.toString()) }
    }

    fun hasActiveTasks(): Boolean = _tasks.value.any {
        it.state == TaskState.DOWNLOADING || it.state == TaskState.QUEUED
    }

    fun getActiveTempIds(): Set<String> = _tasks.value
        .filter { it.state == TaskState.DOWNLOADING || it.state == TaskState.PAUSED || it.state == TaskState.QUEUED }
        .map { it.id }.toSet()

    fun enqueue(
        context: Context,
        url: String,
        title: String,
        uploader: String,
        option: MediaFormatOption,
        trimRange: String? = null
    ) {
        val taskId = "${System.currentTimeMillis()}_${(100..999).random()}"
        val mime = StorageHelper.getMime(option.ext, option.isAudioOnly)
        val item = DownloadTaskItem(
            id = taskId,
            url = url,
            title = title,
            uploader = uploader,
            option = option,
            trimRange = trimRange?.takeIf { it.contains("-") },
            mimeType = mime
        )
        _tasks.update { listOf(item) + it }
        DownloadService.start(context)
        tryStartNext(context.applicationContext)
    }

    fun moveQueueItem(taskId: String, moveUp: Boolean) {
        _tasks.update { list ->
            val queued = list.filter { it.state == TaskState.QUEUED }.toMutableList()
            val others = list.filter { it.state != TaskState.QUEUED }
            val idx = queued.indexOfFirst { it.id == taskId }
            if (idx != -1) {
                val targetIdx = if (moveUp) idx - 1 else idx + 1
                if (targetIdx in queued.indices) {
                    Collections.swap(queued, idx, targetIdx)
                }
            }
            queued + others
        }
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
            it.copy(state = TaskState.QUEUED, status = "In Queue", errorMsg = null)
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
        persistHistory(context)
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

                // ১) Snaptube-স্টাইল ইনস্ট্যান্ট Kotlin OkHttp ডাউনলোড (যদি Direct Muxed বা Direct M4A/Opus হয়)
                val canFastDirect = opt.directUrl != null &&
                    task.trimRange == null &&
                    !SettingsStore.sponsorBlock.value &&
                    !SettingsStore.embedSubtitles.value &&
                    (opt.isMuxed || (opt.isAudioOnly && (opt.ext == "M4A" || opt.ext == "OPUS")))

                var outFile: File? = if (canFastDirect) {
                    tryDirectOkHttpDownload(context, taskId, task, tempDir)
                } else null

                // ২) DASH HD মার্জ / MP3 / Trim / SponsorBlock / Fallback এর জন্য yt-dlp + FFmpeg
                if (outFile == null && !pausedIds.contains(taskId) && !cancelledIds.contains(taskId)) {
                    outFile = runYtDlpDownload(context, taskId, task, tempDir)
                }

                if (pausedIds.remove(taskId)) return@launch
                if (cancelledIds.remove(taskId)) {
                    tempDir.deleteRecursively()
                    return@launch
                }

                updateTask(taskId) { it.copy(status = "Saving to folder...", progress = 0.99f) }

                val savedUri = if (outFile != null && outFile.exists()) {
                    StorageHelper.moveTempToTarget(context, outFile, opt.isAudioOnly, task.uploader)
                } else null

                tempDir.deleteRecursively()

                if (savedUri != null) {
                    SettingsStore.recordDownloadedUrl(context, task.url)
                    updateTask(taskId) {
                        it.copy(
                            state = TaskState.COMPLETED,
                            progress = 1f,
                            speedText = "",
                            status = "Saved to ${StorageHelper.getFolderDisplayName(context, opt.isAudioOnly)} ✓",
                            savedUri = savedUri
                        )
                    }
                    if (!SettingsStore.incognitoMode.value) {
                        persistHistory(context)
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
                tempDir.deleteRecursively()
                val msg = e.message?.lines()?.lastOrNull { it.isNotBlank() }?.take(110) ?: "Download failed"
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

    private fun tryDirectOkHttpDownload(
        context: Context,
        taskId: String,
        task: DownloadTaskItem,
        tempDir: File
    ): File? {
        val url = task.option.directUrl ?: return null
        val client = DownloaderImpl.clientOrNull() ?: return null
        return try {
            val safeBase = buildLocalFilename(task.title, task.uploader)
            val ext = task.option.ext.lowercase()
            val outFile = File(tempDir, "$safeBase.$ext")
            val req = okhttp3.Request.Builder()
                .url(url)
                .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0")
                .build()
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return null
                val body = res.body ?: return null
                val total = body.contentLength()
                var downloaded = 0L
                var lastUiUpdate = 0L
                val startMs = System.currentTimeMillis()
                body.byteStream().use { inp ->
                    FileOutputStream(outFile).use { out ->
                        val buf = ByteArray(16 * 1024)
                        var read: Int
                        while (inp.read(buf).also { read = it } != -1) {
                            if (pausedIds.contains(taskId) || cancelledIds.contains(taskId)) return null
                            out.write(buf, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastUiUpdate > 300) {
                                lastUiUpdate = now
                                val elapsedSec = ((now - startMs) / 1000.0).coerceAtLeast(0.1)
                                val mbps = (downloaded / (1024.0 * 1024.0)) / elapsedSec
                                val speedStr = String.format("%.1f MB/s", mbps)
                                val pct = if (total > 0) ((downloaded * 100) / total).toInt().coerceIn(0, 100) else -1
                                val msg = if (pct >= 0) "$pct% • $speedStr" else speedStr
                                updateTask(taskId) {
                                    if (it.state == TaskState.DOWNLOADING) {
                                        it.copy(progress = if (pct >= 0) pct / 100f else it.progress, speedText = speedStr, status = msg)
                                    } else it
                                }
                                DownloadService.updateProgressNotification(context, taskId, task.title, pct, msg)
                            }
                        }
                    }
                }
            }
            if (outFile.exists() && outFile.length() > 10_000L) outFile else null
        } catch (_: Exception) {
            null
        }
    }

    private fun runYtDlpDownload(
        context: Context,
        taskId: String,
        task: DownloadTaskItem,
        tempDir: File
    ): File? {
        val opt = task.option
        val rawTpl = if (opt.isAudioOnly) SettingsStore.audioTemplate.value else SettingsStore.videoTemplate.value
        val formatSelector = opt.buildYtDlpSelector()

        val request = YoutubeDLRequest(task.url).apply {
            addOption("--no-playlist")
            addOption("--newline")
            addOption("--continue")
            addOption("--concurrent-fragments", "6")

            if (SettingsStore.trimFilenames.value) addOption("--trim-filenames", "180")
            if (SettingsStore.restrictFilenames.value) addOption("--restrict-filenames")

            if (SettingsStore.sponsorBlock.value) {
                addOption("--sponsorblock-remove", "sponsor,selfpromo")
            }
            if (SettingsStore.embedSubtitles.value && !opt.isAudioOnly) {
                addOption("--write-subs")
                addOption("--write-auto-subs")
                addOption("--sub-langs", "en,bn")
                addOption("--embed-subs")
            }
            task.trimRange?.let { range ->
                addOption("--download-sections", "*$range")
                addOption("--force-keyframes-at-cuts")
            }

            val cookieFile = File(context.filesDir, "yt_cookies.txt")
            if (cookieFile.exists() && cookieFile.length() > 20L) {
                addOption("--cookies", cookieFile.absolutePath)
            } else {
                addOption("--extractor-args", "youtube:player_client=tv,android_vr,web_safari")
            }

            addOption("--embed-metadata")
            addOption("--parse-metadata", "%(uploader,channel,creator|Unknown)s:%(meta_artist)s")
            if (!opt.ext.equals("WEBM", true) && !opt.ext.equals("OPUS", true) && !opt.ext.equals("WAV", true)) {
                addOption("--embed-thumbnail")
            }

            addOption("-o", "${tempDir.absolutePath}/$rawTpl.%(ext)s")
            addOption("-f", formatSelector)

            if (opt.isAudioOnly) {
                if (opt.ext == "MP3" || opt.ext == "FLAC" || opt.ext == "WAV") {
                    addOption("-x")
                    addOption("--audio-format", opt.ext.lowercase())
                    if (opt.ext == "MP3") addOption("--audio-quality", "${opt.audioBitrateKbps}K")
                    else addOption("--audio-quality", "0")
                }
            } else {
                val mergeExt = when {
                    opt.ext.equals("MKV", true) -> "mkv"
                    opt.ext.equals("WEBM", true) -> "webm"
                    else -> "mp4"
                }
                addOption("--merge-output-format", mergeExt)
            }
        }

        YoutubeDL.getInstance().execute(request, taskId) { progress, _, line ->
            if (pausedIds.contains(taskId) || cancelledIds.contains(taskId)) return@execute
            val speed = speedRegex.find(line)?.groupValues?.get(1).orEmpty()
            val isMerging = line.contains("[Merger]") || line.contains("[ffmpeg]") ||
                line.contains("[ExtractAudio]") || line.contains("[EmbedThumbnail]")
            val pctInt = progress.toInt().coerceIn(0, 100)
            val statusMsg = when {
                isMerging -> "Merging & embedding..."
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

        return tempDir.listFiles()
            ?.filter {
                it.isFile &&
                    !it.name.endsWith(".part") &&
                    !it.name.endsWith(".ytdl") &&
                    !it.name.endsWith(".temp") &&
                    !it.name.endsWith(".jpg") &&
                    !it.name.endsWith(".webp") &&
                    !it.name.endsWith(".png") &&
                    !it.name.endsWith(".vtt")
            }
            ?.maxByOrNull { it.length() }
    }

    private fun buildLocalFilename(title: String, uploader: String): String {
        val raw = if (uploader.isNotBlank()) "${uploader.take(30)} - ${title.take(100)}" else title.take(110)
        return raw.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifBlank { "SnapFetch_Media" }
    }

    private fun updateTask(taskId: String, transform: (DownloadTaskItem) -> DownloadTaskItem) {
        _tasks.update { list -> list.map { if (it.id == taskId) transform(it) else it } }
    }
}
