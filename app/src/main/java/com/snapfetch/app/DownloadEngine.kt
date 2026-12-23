package com.snapfetch.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaMuxer
import android.net.Uri
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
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
    private const val CHUNK_SIZE = 1024L * 1024L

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

    fun clearDoneTasks(context: Context) {
        _tasks.update { list -> list.filterNot { it.state == TaskState.COMPLETED || it.state == TaskState.ERROR } }
        persistHistory(context)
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

        updateTask(taskId) { it.copy(state = TaskState.DOWNLOADING, status = "Starting fast...", errorMsg = null) }

        scope.launch {
            val tempDir = File(context.cacheDir, "dl_$taskId").apply { mkdirs() }
            try {
                val opt = task.option

                var outFile: File? = if (
                    opt.directUrl != null &&
                    !SettingsStore.preferYtDlpEngine.value &&
                    !SettingsStore.sponsorBlock.value &&
                    !SettingsStore.embedSubtitles.value
                ) {
                    tryDirectNewPipePipeline(context, taskId, task, tempDir)
                } else null

                if (outFile == null && !pausedIds.contains(taskId) && !cancelledIds.contains(taskId)) {
                    updateTask(taskId) { it.copy(status = "Switching to yt-dlp...") }
                    outFile = runYtDlpWithStrategies(context, taskId, task, tempDir)
                }

                if (pausedIds.remove(taskId)) return@launch
                if (cancelledIds.remove(taskId)) {
                    tempDir.deleteRecursively()
                    return@launch
                }

                updateTask(taskId) { it.copy(status = "Saving to folder...", progress = 0.99f) }

                val savedUri = if (outFile != null && outFile.exists() && outFile.length() > 1024L) {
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
                        it.copy(state = TaskState.ERROR, status = "Failed", errorMsg = "Could not download or save file")
                    }
                }
            } catch (e: Exception) {
                if (pausedIds.remove(taskId)) return@launch
                if (cancelledIds.remove(taskId)) {
                    tempDir.deleteRecursively()
                    return@launch
                }
                tempDir.deleteRecursively()
                val msg = e.message?.lines()?.lastOrNull { it.isNotBlank() }?.take(120) ?: "Download failed"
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

    private fun userAgentForUrl(url: String): String = when {
        url.contains("c=ANDROID", true) -> "com.google.android.youtube/19.29.37 (Linux; U; Android 14) gzip"
        url.contains("c=IOS", true) -> "com.google.ios.youtube/19.29.1 (iPhone16,2; U; CPU iOS 17_5_1 like Mac OS X;)"
        else -> "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"
    }

    private suspend fun tryDirectNewPipePipeline(
        context: Context,
        taskId: String,
        task: DownloadTaskItem,
        tempDir: File
    ): File? = coroutineScope {
        val opt = task.option
        val primaryUrl = opt.directUrl ?: return@coroutineScope null
        val client = DownloaderImpl.clientOrNull() ?: return@coroutineScope null

        val coverFuture = async(Dispatchers.IO) {
            downloadCoverAsJpeg(client, opt.thumbnailUrl, task.url, File(tempDir, "cover.jpg"))
        }

        val baseName = buildFormattedFilename(task.title, task.uploader, opt.isAudioOnly)
        val outExt = opt.ext.lowercase()
        val finalExt = if (opt.isAudioOnly && outExt == "opus") "ogg" else outExt
        val finalFile = File(tempDir, "$baseName.$finalExt")

        if (opt.isAudioOnly) {
            val rawAudio = File(tempDir, "raw_audio.bin")
            val ok = downloadFastChunked(context, taskId, task.title, client, primaryUrl, opt.directAudioBytes, rawAudio, 0f, 0.85f)
            if (!ok) return@coroutineScope null

            val coverJpg = coverFuture.await()
            updateTask(taskId) { it.copy(status = "Converting & embedding cover...", progress = 0.92f) }
            val trimArgs = buildFfmpegTrimArgs(task.trimRange)

            val ffmpegOk = when (outExt) {
                "mp3" -> runMp3WithCover(context, rawAudio, coverJpg, finalFile, task, trimArgs, opt.audioBitrateKbps)
                "m4a" -> runM4aWithCover(context, rawAudio, coverJpg, finalFile, task, trimArgs)
                "flac" -> runFlacWithCover(context, rawAudio, coverJpg, finalFile, task, trimArgs)
                "wav" -> runLocalFfmpeg(
                    context,
                    listOf("-y") + trimArgs + listOf("-i", rawAudio.absolutePath, "-c:a", "pcm_s16le", finalFile.absolutePath)
                )
                else -> {
                    val meta = listOf("-metadata", "title=${task.title}", "-metadata", "artist=${task.uploader.ifBlank { "Unknown" }}")
                    runLocalFfmpeg(context, listOf("-y") + trimArgs + listOf("-i", rawAudio.absolutePath, "-vn", "-c:a", "copy") + meta + listOf(finalFile.absolutePath))
                }
            }
            return@coroutineScope if (ffmpegOk && finalFile.exists() && finalFile.length() > 4096L) finalFile else null
        }

        if (opt.isMuxed || opt.directAudioUrl == null) {
            val rawVideo = File(tempDir, "raw_muxed.mp4")
            val ok = downloadFastChunked(context, taskId, task.title, client, primaryUrl, opt.directVideoBytes, rawVideo, 0f, 0.90f)
            if (!ok) return@coroutineScope null

            val coverJpg = coverFuture.await()
            val trimArgs = buildFfmpegTrimArgs(task.trimRange)
            if (coverJpg != null || trimArgs.isNotEmpty()) {
                updateTask(taskId) { it.copy(status = "Adding cover & metadata...", progress = 0.95f) }
                val mergedOk = mergeVideoWithFfmpeg(context, rawVideo, null, coverJpg, finalFile, task, trimArgs)
                if (mergedOk && finalFile.exists()) return@coroutineScope finalFile
            }
            rawVideo.renameTo(finalFile)
            return@coroutineScope if (finalFile.exists()) finalFile else null
        }

        val rawVideo = File(tempDir, "raw_video.bin")
        val rawAudio = File(tempDir, "raw_audio.bin")

        val okVideo = downloadFastChunked(context, taskId, task.title, client, primaryUrl, opt.directVideoBytes, rawVideo, 0f, 0.72f)
        if (!okVideo) return@coroutineScope null

        val okAudio = downloadFastChunked(context, taskId, task.title, client, opt.directAudioUrl, opt.directAudioBytes, rawAudio, 0.72f, 0.88f)
        if (!okAudio) return@coroutineScope null

        val coverJpg = coverFuture.await()
        updateTask(taskId) { it.copy(status = "Merging & embedding cover...", progress = 0.93f) }
        DownloadService.updateProgressNotification(context, taskId, task.title, -1, "Merging & embedding cover...")

        val trimArgs = buildFfmpegTrimArgs(task.trimRange)
        val mergedByFfmpeg = mergeVideoWithFfmpeg(context, rawVideo, rawAudio, coverJpg, finalFile, task, trimArgs)
        if (mergedByFfmpeg && finalFile.exists() && finalFile.length() > 10_000L) {
            return@coroutineScope finalFile
        }

        val isWebm = outExt == "webm"
        if (outExt == "mp4" || isWebm) {
            val muxOk = muxWithMediaMuxer(rawVideo, rawAudio, finalFile, isWebm)
            if (muxOk && finalFile.exists() && finalFile.length() > 10_000L) {
                return@coroutineScope finalFile
            }
        }
        null
    }

    private suspend fun downloadFastChunked(
        context: Context,
        taskId: String,
        title: String,
        client: okhttp3.OkHttpClient,
        url: String,
        knownSize: Long,
        destFile: File,
        progStart: Float,
        progEnd: Float
    ): Boolean {
        val ua = userAgentForUrl(url)
        return try {
            val firstReq = okhttp3.Request.Builder()
                .url(url)
                .addHeader("Range", "bytes=0-${CHUNK_SIZE - 1}")
                .addHeader("User-Agent", ua)
                .build()

            var firstBytes: ByteArray? = null
            var totalBytes = knownSize
            var gotFullStream = false

            client.newCall(firstReq).execute().use { res ->
                if (!res.isSuccessful) return false
                val body = res.body ?: return false

                if (res.code == 200) {
                    gotFullStream = true
                    val streamTotal = if (body.contentLength() > 0) body.contentLength() else knownSize
                    var downloaded = 0L
                    var lastUi = 0L
                    val startMs = System.currentTimeMillis()
                    body.byteStream().use { inp ->
                        FileOutputStream(destFile).use { out ->
                            val buf = ByteArray(32 * 1024)
                            var read: Int
                            while (inp.read(buf).also { read = it } != -1) {
                                if (pausedIds.contains(taskId) || cancelledIds.contains(taskId)) return false
                                out.write(buf, 0, read)
                                downloaded += read
                                val now = System.currentTimeMillis()
                                if (now - lastUi > 350) {
                                    lastUi = now
                                    val sec = ((now - startMs) / 1000.0).coerceAtLeast(0.1)
                                    val speedStr = String.format("%.1f MB/s", (downloaded / (1024.0 * 1024.0)) / sec)
                                    val frac = if (streamTotal > 0) (downloaded.toFloat() / streamTotal).coerceIn(0f, 1f) else 0.5f
                                    val overall = progStart + frac * (progEnd - progStart)
                                    val pct = (overall * 100).toInt().coerceIn(0, 100)
                                    val msg = "$pct% • $speedStr"
                                    updateTask(taskId) {
                                        if (it.state == TaskState.DOWNLOADING) it.copy(progress = overall, speedText = speedStr, status = msg) else it
                                    }
                                    DownloadService.updateProgressNotification(context, taskId, title, pct, msg)
                                }
                            }
                        }
                    }
                } else {
                    val crTotal = res.header("Content-Range")?.substringAfter("/")?.toLongOrNull() ?: -1L
                    if (crTotal > 0) totalBytes = crTotal
                    firstBytes = body.bytes()
                }
            }

            if (gotFullStream) {
                return destFile.exists() && destFile.length() > 4096L
            }

            val chunk0 = firstBytes ?: return false
            if (totalBytes <= chunk0.size) {
                destFile.writeBytes(chunk0)
                return destFile.length() > 1024L
            }

            val totalChunks = ((totalBytes + CHUNK_SIZE - 1) / CHUNK_SIZE).toInt()
            var downloaded = chunk0.size.toLong()
            val startMs = System.currentTimeMillis()
            var lastUiMs = 0L

            BufferedOutputStream(FileOutputStream(destFile), 64 * 1024).use { out ->
                out.write(chunk0)
                var idx = 1
                while (idx < totalChunks) {
                    if (pausedIds.contains(taskId) || cancelledIds.contains(taskId)) return false
                    val batchEnd = minOf(idx + 3, totalChunks)
                    val chunks = coroutineScope {
                        (idx until batchEnd).map { cIdx ->
                            async(Dispatchers.IO) {
                                val start = cIdx * CHUNK_SIZE
                                val end = minOf(start + CHUNK_SIZE - 1, totalBytes - 1)
                                fetchRangeBytes(client, url, ua, start, end)
                            }
                        }.awaitAll()
                    }
                    for (bytes in chunks) {
                        if (bytes == null) return false
                        out.write(bytes)
                        downloaded += bytes.size
                    }
                    idx = batchEnd

                    val now = System.currentTimeMillis()
                    if (now - lastUiMs > 350 || idx == totalChunks) {
                        lastUiMs = now
                        val sec = ((now - startMs) / 1000.0).coerceAtLeast(0.1)
                        val speedStr = String.format("%.1f MB/s", (downloaded / (1024.0 * 1024.0)) / sec)
                        val fraction = (downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                        val overall = progStart + fraction * (progEnd - progStart)
                        val pctInt = (overall * 100).toInt().coerceIn(0, 100)
                        val msg = "$pctInt% • $speedStr"
                        updateTask(taskId) {
                            if (it.state == TaskState.DOWNLOADING) it.copy(progress = overall, speedText = speedStr, status = msg) else it
                        }
                        DownloadService.updateProgressNotification(context, taskId, title, pctInt, msg)
                    }
                }
            }
            destFile.exists() && destFile.length() > 4096L
        } catch (_: Exception) {
            false
        }
    }

    private fun fetchRangeBytes(client: okhttp3.OkHttpClient, url: String, ua: String, start: Long, end: Long): ByteArray? {
        repeat(2) {
            val req = okhttp3.Request.Builder()
                .url(url)
                .addHeader("Range", "bytes=$start-$end")
                .addHeader("User-Agent", ua)
                .build()
            try {
                client.newCall(req).execute().use { res ->
                    if (res.code == 206 || res.code == 200) return res.body?.bytes()
                    if (res.code == 403) return null
                }
            } catch (_: Exception) {}
        }
        return null
    }

    private fun downloadCoverAsJpeg(client: okhttp3.OkHttpClient, thumbUrl: String, videoUrl: String, destJpg: File): File? {
        val candidates = mutableListOf<String>()
        if (thumbUrl.isNotBlank()) candidates.add(thumbUrl)
        Regex("(?:v=|youtu\\.be/|shorts/)([A-Za-z0-9_-]{11})").find(videoUrl)?.groupValues?.get(1)?.let { id ->
            candidates.add("https://i.ytimg.com/vi/$id/hqdefault.jpg")
        }

        for (u in candidates) {
            try {
                val req = okhttp3.Request.Builder().url(u).build()
                client.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) return@use
                    val bytes = res.body?.bytes() ?: return@use
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@use
                    val side = minOf(bmp.width, bmp.height)
                    val x = (bmp.width - side) / 2
                    val y = (bmp.height - side) / 2
                    val cropped = Bitmap.createBitmap(bmp, x, y, side, side)
                    FileOutputStream(destJpg).use { out ->
                        cropped.compress(Bitmap.CompressFormat.JPEG, 92, out)
                    }
                    if (cropped !== bmp) cropped.recycle()
                    bmp.recycle()
                    if (destJpg.exists() && destJpg.length() > 500L) return destJpg
                }
            } catch (_: Exception) {}
        }
        return null
    }

    private fun buildFfmpegTrimArgs(trimRange: String?): List<String> {
        val parts = trimRange?.split("-")?.map { it.trim() } ?: return emptyList()
        if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) return emptyList()
        return listOf("-ss", parts[0], "-to", parts[1])
    }

    private fun runMp3WithCover(
        context: Context,
        rawAudio: File,
        coverJpg: File?,
        outFile: File,
        task: DownloadTaskItem,
        trimArgs: List<String>,
        bitrateKbps: Int
    ): Boolean {
        val meta = listOf("-metadata", "title=${task.title}", "-metadata", "artist=${task.uploader.ifBlank { "Unknown" }}")
        if (coverJpg != null) {
            val withCover = listOf("-y") + trimArgs + listOf(
                "-i", rawAudio.absolutePath,
                "-i", coverJpg.absolutePath,
                "-map", "0:a:0", "-map", "1:0",
                "-c:a", "libmp3lame", "-b:a", "${bitrateKbps}k",
                "-c:v", "copy",
                "-id3v2_version", "3",
                "-metadata:s:v", "title=Album cover",
                "-metadata:s:v", "comment=Cover (front)"
            ) + meta + listOf(outFile.absolutePath)
            if (runLocalFfmpeg(context, withCover) && outFile.exists() && outFile.length() > 2048L) return true
        }
        val noCover = listOf("-y") + trimArgs + listOf(
            "-i", rawAudio.absolutePath, "-vn",
            "-c:a", "libmp3lame", "-b:a", "${bitrateKbps}k", "-id3v2_version", "3"
        ) + meta + listOf(outFile.absolutePath)
        return runLocalFfmpeg(context, noCover)
    }

    private fun runM4aWithCover(
        context: Context,
        rawAudio: File,
        coverJpg: File?,
        outFile: File,
        task: DownloadTaskItem,
        trimArgs: List<String>
    ): Boolean {
        val meta = listOf("-metadata", "title=${task.title}", "-metadata", "artist=${task.uploader.ifBlank { "Unknown" }}")
        if (coverJpg != null) {
            val copyWithCover = listOf("-y") + trimArgs + listOf(
                "-i", rawAudio.absolutePath,
                "-i", coverJpg.absolutePath,
                "-map", "0:a:0", "-map", "1:0",
                "-c:a", "copy",
                "-c:v", "copy",
                "-disposition:v:0", "attached_pic",
                "-movflags", "+faststart"
            ) + meta + listOf(outFile.absolutePath)
            if (runLocalFfmpeg(context, copyWithCover) && outFile.exists() && outFile.length() > 2048L) return true

            val aacWithCover = listOf("-y") + trimArgs + listOf(
                "-i", rawAudio.absolutePath,
                "-i", coverJpg.absolutePath,
                "-map", "0:a:0", "-map", "1:0",
                "-c:a", "aac", "-b:a", "192k",
                "-c:v", "copy",
                "-disposition:v:0", "attached_pic",
                "-movflags", "+faststart"
            ) + meta + listOf(outFile.absolutePath)
            if (runLocalFfmpeg(context, aacWithCover) && outFile.exists() && outFile.length() > 2048L) return true
        }
        val noCover = listOf("-y") + trimArgs + listOf("-i", rawAudio.absolutePath, "-vn", "-c:a", "copy") + meta + listOf(outFile.absolutePath)
        return runLocalFfmpeg(context, noCover)
    }

    private fun runFlacWithCover(
        context: Context,
        rawAudio: File,
        coverJpg: File?,
        outFile: File,
        task: DownloadTaskItem,
        trimArgs: List<String>
    ): Boolean {
        val meta = listOf("-metadata", "title=${task.title}", "-metadata", "artist=${task.uploader.ifBlank { "Unknown" }}")
        if (coverJpg != null) {
            val withCover = listOf("-y") + trimArgs + listOf(
                "-i", rawAudio.absolutePath,
                "-i", coverJpg.absolutePath,
                "-map", "0:a:0", "-map", "1:0",
                "-c:a", "flac",
                "-c:v", "copy",
                "-disposition:v:0", "attached_pic"
            ) + meta + listOf(outFile.absolutePath)
            if (runLocalFfmpeg(context, withCover) && outFile.exists() && outFile.length() > 2048L) return true
        }
        val noCover = listOf("-y") + trimArgs + listOf("-i", rawAudio.absolutePath, "-vn", "-c:a", "flac") + meta + listOf(outFile.absolutePath)
        return runLocalFfmpeg(context, noCover)
    }

    private fun mergeVideoWithFfmpeg(
        context: Context,
        videoFile: File,
        audioFile: File?,
        coverJpg: File?,
        outFile: File,
        task: DownloadTaskItem,
        trimArgs: List<String>
    ): Boolean {
        val isMkv = outFile.extension.equals("mkv", true)
        val isWebm = outFile.extension.equals("webm", true)
        val metaArgs = listOf("-metadata", "title=${task.title}", "-metadata", "artist=${task.uploader.ifBlank { "Unknown" }}")

        val inputArgs = mutableListOf("-y").apply {
            addAll(trimArgs)
            add("-i"); add(videoFile.absolutePath)
            if (audioFile != null) {
                add("-i"); add(audioFile.absolutePath)
            }
        }

        if (coverJpg != null && !isWebm) {
            val coverArgs = if (isMkv) {
                val mapAudio = if (audioFile != null) listOf("-map", "0:v:0", "-map", "1:a:0") else listOf("-map", "0")
                inputArgs + mapAudio + listOf(
                    "-c", "copy",
                    "-attach", coverJpg.absolutePath,
                    "-metadata:s:t", "mimetype=image/jpeg"
                ) + metaArgs + listOf(outFile.absolutePath)
            } else {
                val coverIdx = if (audioFile != null) "2" else "1"
                val maps = if (audioFile != null) listOf("-map", "0:v:0", "-map", "1:a:0", "-map", "$coverIdx:0")
                else listOf("-map", "0:v:0", "-map", "0:a?", "-map", "$coverIdx:0")
                inputArgs + listOf("-i", coverJpg.absolutePath) + maps + listOf(
                    "-c:v:0", "copy",
                    "-c:a", "copy",
                    "-c:v:1", "copy",
                    "-disposition:v:1", "attached_pic",
                    "-movflags", "+faststart"
                ) + metaArgs + listOf(outFile.absolutePath)
            }
            if (runLocalFfmpeg(context, coverArgs) && outFile.exists() && outFile.length() > 10_000L) {
                return true
            }
        }

        val plainMaps = if (audioFile != null) listOf("-map", "0:v:0", "-map", "1:a:0") else listOf("-map", "0")
        val plainArgs = inputArgs + plainMaps + listOf("-c", "copy") + metaArgs + listOf(outFile.absolutePath)
        return runLocalFfmpeg(context, plainArgs)
    }

    private fun runLocalFfmpeg(context: Context, args: List<String>): Boolean {
        return try {
            val nativeDir = context.applicationInfo.nativeLibraryDir
            val ffmpegBin = File(nativeDir, "libffmpeg.so")
            if (!ffmpegBin.exists()) return false

            var libDir = File(context.noBackupFilesDir, "youtubedl-android")
                .walkTopDown()
                .firstOrNull { it.isFile && it.name.startsWith("libavcodec.so") }
                ?.parentFile

            if (libDir == null) {
                runCatching { FFmpeg.getInstance().init(context) }
                libDir = File(context.noBackupFilesDir, "youtubedl-android")
                    .walkTopDown()
                    .firstOrNull { it.isFile && it.name.startsWith("libavcodec.so") }
                    ?.parentFile
            }

            // nativeDir (যেখানে libc++_shared.so থাকবে) + FFmpeg libDir দুটোই LD_LIBRARY_PATH-এ যোগ করা হয়েছে
            val paths = listOfNotNull(nativeDir, libDir?.absolutePath, System.getenv("LD_LIBRARY_PATH"))
                .filter { it.isNotBlank() }
                .distinct()
                .joinToString(":")

            val pb = ProcessBuilder(listOf(ffmpegBin.absolutePath) + args).apply {
                redirectErrorStream(true)
                environment()["LD_LIBRARY_PATH"] = paths
            }
            val proc = pb.start()
            proc.inputStream.bufferedReader().use { r -> while (r.readLine() != null) {} }
            proc.waitFor() == 0
        } catch (_: Exception) {
            false
        }
    }

    private fun muxWithMediaMuxer(videoFile: File, audioFile: File, outFile: File, isWebm: Boolean): Boolean {
        val vExt = MediaExtractor()
        val aExt = MediaExtractor()
        var muxer: MediaMuxer? = null
        return try {
            vExt.setDataSource(videoFile.absolutePath)
            aExt.setDataSource(audioFile.absolutePath)
            val vTrack = (0 until vExt.trackCount).firstOrNull {
                vExt.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return false
            val aTrack = (0 until aExt.trackCount).firstOrNull {
                aExt.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return false

            vExt.selectTrack(vTrack)
            aExt.selectTrack(aTrack)

            val formatCode = if (isWebm) MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM else MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            muxer = MediaMuxer(outFile.absolutePath, formatCode)
            val outV = muxer.addTrack(vExt.getTrackFormat(vTrack))
            val outA = muxer.addTrack(aExt.getTrackFormat(aTrack))
            muxer.start()

            val buffer = ByteBuffer.allocate(1024 * 1024)
            val info = MediaCodec.BufferInfo()

            while (true) {
                val size = vExt.readSampleData(buffer, 0)
                if (size < 0) break
                info.set(0, size, vExt.sampleTime, if ((vExt.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                muxer.writeSampleData(outV, buffer, info)
                vExt.advance()
            }
            while (true) {
                val size = aExt.readSampleData(buffer, 0)
                if (size < 0) break
                info.set(0, size, aExt.sampleTime, if ((aExt.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                muxer.writeSampleData(outA, buffer, info)
                aExt.advance()
            }
            true
        } catch (_: Exception) {
            outFile.delete()
            false
        } finally {
            runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { vExt.release() }
            runCatching { aExt.release() }
        }
    }

    private fun runYtDlpWithStrategies(
        context: Context,
        taskId: String,
        task: DownloadTaskItem,
        tempDir: File
    ): File? {
        App.repairYtDlpIfCorrupt(context)
        val cookieFile = File(context.filesDir, "yt_cookies.txt")
        val hasCookies = cookieFile.exists() && cookieFile.length() > 20L
        val qjs = File(context.applicationInfo.nativeLibraryDir, "libqjs.so")

        val strategies = if (hasCookies) {
            listOf<String?>(null)
        } else {
            listOf(
                null,
                "youtube:player_client=tv_simply,web_embedded",
                "youtube:player_client=mweb,default,-android_sdkless",
                "FORMAT_18_NUCLEAR"
            )
        }

        var lastError: Exception? = null
        var lastUiMs = 0L
        for ((idx, strategy) in strategies.withIndex()) {
            if (pausedIds.contains(taskId) || cancelledIds.contains(taskId)) return null
            if (idx > 0) {
                updateTask(taskId) { it.copy(status = "Retrying mode ${idx + 1}...") }
            }
            try {
                val opt = task.option
                val rawTpl = if (opt.isAudioOnly) SettingsStore.audioTemplate.value else SettingsStore.videoTemplate.value
                val formatSelector = if (strategy == "FORMAT_18_NUCLEAR" && !opt.isAudioOnly) {
                    "18/best[ext=mp4]/best"
                } else {
                    opt.buildYtDlpSelector()
                }

                val request = YoutubeDLRequest(task.url).apply {
                    addOption("--no-playlist")
                    addOption("--newline")
                    addOption("--continue")
                    addOption("--force-ipv4")
                    addOption("--no-check-certificates")
                    addOption("--socket-timeout", "15")
                    addOption("--concurrent-fragments", "6")
                    if (qjs.exists()) addOption("--js-runtimes", "quickjs:${qjs.absolutePath}")
                    if (SettingsStore.trimFilenames.value) addOption("--trim-filenames", "180")
                    if (SettingsStore.restrictFilenames.value) addOption("--restrict-filenames")

                    if (SettingsStore.sponsorBlock.value) addOption("--sponsorblock-remove", "sponsor,selfpromo")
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

                    if (hasCookies) {
                        addOption("--cookies", cookieFile.absolutePath)
                    } else if (strategy != null && strategy != "FORMAT_18_NUCLEAR") {
                        addOption("--extractor-args", strategy)
                    }

                    addOption("--embed-metadata")
                    addOption("--parse-metadata", "%(uploader,channel,creator|Unknown)s:%(meta_artist)s")
                    if (!opt.ext.equals("WEBM", true) && !opt.ext.equals("WAV", true)) {
                        addOption("--embed-thumbnail")
                        addOption("--convert-thumbnails", "jpg")
                    }

                    addOption("-o", "${tempDir.absolutePath}/$rawTpl.%(ext)s")
                    addOption("-f", formatSelector)

                    if (opt.isAudioOnly) {
                        if (opt.ext == "MP3" || opt.ext == "FLAC" || opt.ext == "WAV" || opt.ext == "M4A") {
                            addOption("-x")
                            addOption("--audio-format", opt.ext.lowercase())
                            if (opt.ext == "MP3") addOption("--audio-quality", "${opt.audioBitrateKbps}K")
                            else addOption("--audio-quality", "0")
                        } else if (opt.ext == "OPUS" || opt.ext == "OGG") {
                            addOption("-x")
                            addOption("--audio-format", "opus")
                        }
                    } else if (strategy != "FORMAT_18_NUCLEAR") {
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
                    val now = System.currentTimeMillis()
                    if (progress < 0f && now - lastUiMs < 350) return@execute
                    lastUiMs = now

                    val speed = speedRegex.find(line)?.groupValues?.get(1).orEmpty()
                    val pctInt = progress.toInt().coerceIn(0, 100)
                    val statusMsg = when {
                        line.contains("[Merger]") || line.contains("[ffmpeg]") || line.contains("[EmbedThumbnail]") -> "Merging & embedding..."
                        line.contains("[ExtractAudio]") -> "Converting audio..."
                        line.contains("[youtube]") -> "Fetching stream..."
                        line.contains("[info]") -> "Resolving format..."
                        progress >= 0f -> if (speed.isNotEmpty()) "$pctInt% • $speed" else "$pctInt%"
                        else -> "Preparing..."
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
                        if (progress < 0f) -1 else pctInt,
                        statusMsg
                    )
                }

                val found = tempDir.listFiles()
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

                if (found != null && found.length() > 4096L) return found
            } catch (e: Exception) {
                val m = e.message.orEmpty()
                if (m.contains("zlib", true) || m.contains("truncated", true)) {
                    File(context.noBackupFilesDir, "youtubedl-android/yt-dlp").deleteRecursively()
                    runCatching { YoutubeDL.getInstance().init(context) }
                }
                lastError = e
            }
        }
        if (lastError != null) throw lastError
        return null
    }

    private fun buildFormattedFilename(title: String, uploader: String, isAudio: Boolean): String {
        val tpl = if (isAudio) SettingsStore.audioTemplate.value else SettingsStore.videoTemplate.value
        val replaced = tpl
            .replace(Regex("%\\(uploader\\)[^a-zA-Z]*[a-zA-Z]"), uploader.ifBlank { "Unknown" })
            .replace(Regex("%\\(title\\)[^a-zA-Z]*[a-zA-Z]"), title)
            .replace("%(uploader)s", uploader.ifBlank { "Unknown" })
            .replace("%(title)s", title)
        var clean = replaced.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
        if (SettingsStore.restrictFilenames.value) {
            clean = clean.replace(Regex("[^\\p{L}\\p{N}._\\- ]"), "").trim()
        }
        if (SettingsStore.trimFilenames.value && clean.length > 120) {
            clean = clean.take(120).trim()
        }
        return clean.ifBlank { "SnapFetch_Media" }
    }

    private fun updateTask(taskId: String, transform: (DownloadTaskItem) -> DownloadTaskItem) {
        _tasks.update { list -> list.map { if (it.id == taskId) transform(it) else it } }
    }
}
