package com.snapfetch.app

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.io.File

data class MediaFormatOption(
    val id: String,
    val label: String,
    val ext: String,
    val codec: String,
    val sizeText: String,
    val isAudioOnly: Boolean,
    val maxHeight: Int? = null,
    val directUrl: String? = null,
    val directAudioUrl: String? = null,
    val directVideoBytes: Long = -1L,
    val directAudioBytes: Long = -1L,
    val thumbnailUrl: String = "",
    val audioBitrateKbps: Int = 320,
    val isMuxed: Boolean = false
) {
    fun buildYtDlpSelector(): String {
        if (isAudioOnly) {
            return when (ext.uppercase()) {
                "M4A" -> "bestaudio[ext=m4a]/bestaudio/best"
                "OPUS", "OGG" -> "bestaudio[ext=webm]/bestaudio/best"
                else -> "bestaudio/best"
            }
        }
        val h = maxHeight ?: return "bestvideo+bestaudio/best"
        val codecPrefix = when (codec.uppercase()) {
            "AV1" -> "[vcodec^=av01]"
            "VP9" -> "[vcodec^=vp9]"
            "H.264" -> "[vcodec^=avc1]"
            else -> ""
        }
        val audioPref = if (ext.equals("MP4", true)) "[ext=m4a]" else ""
        return if (codecPrefix.isNotEmpty()) {
            "bestvideo[height<=$h]$codecPrefix+bestaudio$audioPref/bestvideo[height<=$h]+bestaudio/best[height<=$h]/best"
        } else {
            "bestvideo[height<=$h]+bestaudio$audioPref/bestvideo[height<=$h]+bestaudio/best[height<=$h]/best"
        }
    }
}

data class ExtractedMedia(
    val title: String,
    val uploader: String,
    val thumbnailUrl: String,
    val durationSec: Long,
    val videoOptions: List<MediaFormatOption>,
    val audioOptions: List<MediaFormatOption>
)

data class PlaylistEntryItem(
    val title: String,
    val url: String
)

object FastExtractor {

    private val memoryCache = object : LinkedHashMap<String, ExtractedMedia>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ExtractedMedia>?): Boolean = size > 30
    }

    fun normalizeUrl(raw: String): String {
        val t = raw.trim()
        return when {
            t.startsWith("//") -> "https:$t"
            t.startsWith("www.", true) -> "https://$t"
            !t.startsWith("http", true) -> "https://$t"
            else -> t
        }
    }

    fun extractAllUrls(raw: String): List<String> {
        return Regex("https?://\\S+")
            .findAll(raw)
            .map { normalizeUrl(it.value) }
            .distinct()
            .toList()
    }

    fun isPlaylistUrl(url: String): Boolean {
        return url.contains("list=", true) || url.contains("/playlist", true)
    }

    private fun isYouTube(url: String): Boolean {
        return url.contains("youtube.com", true) ||
               url.contains("youtu.be", true) ||
               url.contains("youtube-nocookie.com", true)
    }

    fun quickDefaultOption(): MediaFormatOption {
        val h = SettingsStore.quickVideoHeight.value
        return MediaFormatOption(
            id = "quick_$h",
            label = "${h}p",
            ext = "MP4",
            codec = "H.264",
            sizeText = "Auto",
            isAudioOnly = false,
            maxHeight = h
        )
    }

    suspend fun extractPlaylistEntries(context: Context, url: String): List<PlaylistEntryItem> = withContext(Dispatchers.IO) {
        App.repairYtDlpIfCorrupt(context)
        val entries = mutableListOf<PlaylistEntryItem>()
        val req = YoutubeDLRequest(url).apply {
            addOption("--flat-playlist")
            addOption("--skip-download")
            addOption("--print", "%(title)s|||%(webpage_url,url)s")
            val cookieFile = File(context.filesDir, "yt_cookies.txt")
            if (cookieFile.exists() && cookieFile.length() > 20L) {
                addOption("--cookies", cookieFile.absolutePath)
            }
        }
        YoutubeDL.getInstance().execute(req, "pl_${System.currentTimeMillis()}") { _, _, line ->
            if (line.contains("|||")) {
                val parts = line.split("|||", limit = 2)
                val title = parts[0].trim().ifBlank { "Playlist Item" }
                val itemUrl = parts.getOrNull(1)?.trim().orEmpty()
                if (itemUrl.startsWith("http")) {
                    entries.add(PlaylistEntryItem(title, itemUrl))
                } else if (itemUrl.length == 11 && isYouTube(url)) {
                    entries.add(PlaylistEntryItem(title, "https://www.youtube.com/watch?v=$itemUrl"))
                }
            }
        }
        entries
    }

    suspend fun extract(context: Context, rawUrl: String): ExtractedMedia = withContext(Dispatchers.IO) {
        val url = normalizeUrl(rawUrl)
        val key = SettingsStore.canonicalUrlKey(url)
        synchronized(memoryCache) { memoryCache[key] }?.let { return@withContext it }

        val useNewPipe = isYouTube(url) && !SettingsStore.preferYtDlpEngine.value
        val result = if (useNewPipe) {
            try {
                extractWithNewPipe(url)
            } catch (_: Exception) {
                extractWithYtDlpSafe(context, url)
            }
        } else {
            extractWithYtDlpSafe(context, url)
        }

        synchronized(memoryCache) { memoryCache[key] = result }
        result
    }

    private fun extractWithNewPipe(url: String): ExtractedMedia {
        val info = StreamInfo.getInfo(ServiceList.YouTube, url)
        val thumb = info.thumbnails.maxByOrNull { it.width }?.url.orEmpty()

        val bestM4aAudio = info.audioStreams
            .filter { it.format?.suffix == "m4a" }
            .maxByOrNull { it.averageBitrate }
        val bestOpusAudio = info.audioStreams.maxByOrNull { it.averageBitrate }

        val videos = mutableListOf<MediaFormatOption>()

        info.videoStreams.forEach { vs ->
            val h = vs.resolution?.filter { it.isDigit() }?.toIntOrNull()
            val fpsText = if (vs.fps > 30) "${vs.fps}" else ""
            val vBytes = vs.itagItem?.contentLength ?: -1L
            videos.add(
                MediaFormatOption(
                    id = "mux_${vs.itag}",
                    label = "${vs.resolution}$fpsText",
                    ext = vs.format?.suffix?.uppercase() ?: "MP4",
                    codec = simplifyCodec(vs.codec),
                    sizeText = formatSize(vBytes),
                    isAudioOnly = false,
                    maxHeight = h,
                    directUrl = vs.content,
                    directVideoBytes = vBytes,
                    thumbnailUrl = thumb,
                    isMuxed = true
                )
            )
        }

        info.videoOnlyStreams.forEach { vs ->
            val h = vs.resolution?.filter { it.isDigit() }?.toIntOrNull()
            val fpsText = if (vs.fps > 30) "${vs.fps}" else ""
            val rawExt = vs.format?.suffix?.uppercase() ?: "MP4"
            val codecName = simplifyCodec(vs.codec)
            val matchedAudio = if (rawExt == "MP4") (bestM4aAudio ?: bestOpusAudio) else (bestOpusAudio ?: bestM4aAudio)
            val vBytes = vs.itagItem?.contentLength ?: 0L
            val aBytes = matchedAudio?.itagItem?.contentLength ?: 0L
            val totalBytes = vBytes + aBytes
            val sizeStr = if (totalBytes > 0) formatSize(totalBytes) else "Auto"

            videos.add(
                MediaFormatOption(
                    id = "dash_${h}_${fpsText}_${rawExt}_$codecName",
                    label = "${vs.resolution}$fpsText",
                    ext = rawExt,
                    codec = codecName,
                    sizeText = sizeStr,
                    isAudioOnly = false,
                    maxHeight = h,
                    directUrl = vs.content,
                    directAudioUrl = matchedAudio?.content,
                    directVideoBytes = vBytes,
                    directAudioBytes = aBytes,
                    thumbnailUrl = thumb
                )
            )
            if (rawExt == "WEBM" && (h ?: 0) >= 720) {
                videos.add(
                    MediaFormatOption(
                        id = "mkv_${h}_${fpsText}_$codecName",
                        label = "${vs.resolution}$fpsText",
                        ext = "MKV",
                        codec = codecName,
                        sizeText = sizeStr,
                        isAudioOnly = false,
                        maxHeight = h,
                        directUrl = vs.content,
                        directAudioUrl = matchedAudio?.content,
                        directVideoBytes = vBytes,
                        directAudioBytes = aBytes,
                        thumbnailUrl = thumb
                    )
                )
            }
        }

        val audios = mutableListOf<MediaFormatOption>()
        val baseAudio = bestM4aAudio ?: bestOpusAudio
        val baseAudioBytes = baseAudio?.itagItem?.contentLength ?: -1L

        audios.add(MediaFormatOption("mp3_320", "MP3 320k (Cover Art)", "MP3", "FFmpeg", "~", true, directUrl = baseAudio?.content, directAudioBytes = baseAudioBytes, thumbnailUrl = thumb, audioBitrateKbps = 320))
        if (bestM4aAudio != null) {
            audios.add(
                MediaFormatOption(
                    id = "aud_${bestM4aAudio.itag}",
                    label = "${bestM4aAudio.averageBitrate} kbps (Cover Art)",
                    ext = "M4A",
                    codec = "AAC",
                    sizeText = formatSize(bestM4aAudio.itagItem?.contentLength ?: -1L),
                    isAudioOnly = true,
                    directUrl = bestM4aAudio.content,
                    directAudioBytes = bestM4aAudio.itagItem?.contentLength ?: -1L,
                    thumbnailUrl = thumb,
                    audioBitrateKbps = bestM4aAudio.averageBitrate
                )
            )
        }
        audios.add(MediaFormatOption("mp3_192", "MP3 192k (Cover Art)", "MP3", "FFmpeg", "~", true, directUrl = baseAudio?.content, directAudioBytes = baseAudioBytes, thumbnailUrl = thumb, audioBitrateKbps = 192))
        audios.add(MediaFormatOption("mp3_128", "MP3 128k (Cover Art)", "MP3", "FFmpeg", "~", true, directUrl = baseAudio?.content, directAudioBytes = baseAudioBytes, thumbnailUrl = thumb, audioBitrateKbps = 128))

        info.audioStreams.sortedByDescending { it.averageBitrate }.forEach { aus ->
            val aBytes = aus.itagItem?.contentLength ?: -1L
            val rawSuffix = aus.format?.suffix?.lowercase() ?: "m4a"
            val cleanExt = if (rawSuffix == "webm") "OPUS" else rawSuffix.uppercase()
            if (cleanExt != "M4A") {
                audios.add(
                    MediaFormatOption(
                        id = "aud_${aus.itag}",
                        label = "${aus.averageBitrate} kbps",
                        ext = cleanExt,
                        codec = simplifyCodec(aus.codec),
                        sizeText = formatSize(aBytes),
                        isAudioOnly = true,
                        directUrl = aus.content,
                        directAudioBytes = aBytes,
                        thumbnailUrl = thumb,
                        audioBitrateKbps = aus.averageBitrate
                    )
                )
            }
        }
        audios.add(MediaFormatOption("flac_hq", "Lossless (Cover Art)", "FLAC", "FFmpeg", "~", true, directUrl = baseAudio?.content, directAudioBytes = baseAudioBytes, thumbnailUrl = thumb))
        audios.add(MediaFormatOption("wav_hq", "PCM Studio", "WAV", "FFmpeg", "~", true, directUrl = baseAudio?.content, directAudioBytes = baseAudioBytes, thumbnailUrl = thumb))

        val sortedVideos = videos
            .distinctBy { "${it.label}_${it.ext}_${it.codec}" }
            .sortedWith(
                compareByDescending<MediaFormatOption> { it.maxHeight ?: 0 }
                    .thenBy { it.ext }
                    .thenBy { it.codec }
            )

        return ExtractedMedia(
            title = info.name ?: "Video",
            uploader = info.uploaderName ?: "",
            thumbnailUrl = thumb,
            durationSec = info.duration,
            videoOptions = sortedVideos.ifEmpty { defaultFallbackVideos() },
            audioOptions = audios.distinctBy { "${it.label}_${it.ext}" }
        )
    }

    private fun extractWithYtDlpSafe(context: Context, url: String): ExtractedMedia {
        return try {
            extractWithYtDlp(context, url)
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            if (msg.contains("zlib", true) || msg.contains("truncated", true) || msg.contains("zip", true)) {
                File(context.noBackupFilesDir, "youtubedl-android/yt-dlp").deleteRecursively()
                runCatching { YoutubeDL.getInstance().init(context) }
                extractWithYtDlp(context, url)
            } else throw e
        }
    }

    private fun extractWithYtDlp(context: Context, url: String): ExtractedMedia {
        App.repairYtDlpIfCorrupt(context)
        val req = YoutubeDLRequest(url).apply {
            addOption("--no-playlist")
            val qjs = File(context.applicationInfo.nativeLibraryDir, "libqjs.so")
            if (qjs.exists()) addOption("--js-runtimes", "quickjs:${qjs.absolutePath}")
            val cookieFile = File(context.filesDir, "yt_cookies.txt")
            if (cookieFile.exists() && cookieFile.length() > 20L) {
                addOption("--cookies", cookieFile.absolutePath)
            }
        }

        val info = YoutubeDL.getInstance().getInfo(req)
        val thumb = info.thumbnail ?: ""

        val videos = info.formats.orEmpty()
            .filter { !it.vcodec.isNullOrEmpty() && it.vcodec != "none" && it.height > 0 }
            .map { f ->
                val fps = if (f.fps > 30) "${f.fps}" else ""
                val ext = (f.ext ?: "mp4").uppercase()
                val codec = simplifyCodec(f.vcodec)
                val isMuxed = !f.acodec.isNullOrEmpty() && f.acodec != "none"
                MediaFormatOption(
                    id = "yt_${f.formatId}_${f.height}",
                    label = "${f.height}p$fps",
                    ext = ext,
                    codec = codec,
                    sizeText = formatSize(f.fileSize),
                    isAudioOnly = false,
                    maxHeight = f.height,
                    directUrl = if (isMuxed) f.url else null,
                    thumbnailUrl = thumb,
                    isMuxed = isMuxed
                )
            }
            .distinctBy { "${it.label}_${it.ext}_${it.codec}" }
            .sortedByDescending { it.maxHeight ?: 0 }

        val audios = listOf(
            MediaFormatOption("ytdl_mp3_320", "MP3 320k (Cover Art)", "MP3", "FFmpeg", "~", true, thumbnailUrl = thumb, audioBitrateKbps = 320),
            MediaFormatOption("ytdl_m4a", "Best M4A (Cover Art)", "M4A", "AAC", "~", true, thumbnailUrl = thumb),
            MediaFormatOption("ytdl_mp3_192", "MP3 192k (Cover Art)", "MP3", "FFmpeg", "~", true, thumbnailUrl = thumb, audioBitrateKbps = 192),
            MediaFormatOption("ytdl_mp3_128", "MP3 128k (Cover Art)", "MP3", "FFmpeg", "~", true, thumbnailUrl = thumb, audioBitrateKbps = 128),
            MediaFormatOption("ytdl_opus", "Best Opus", "OPUS", "Opus", "~", true, thumbnailUrl = thumb),
            MediaFormatOption("ytdl_flac", "Lossless (Cover Art)", "FLAC", "FFmpeg", "~", true, thumbnailUrl = thumb),
            MediaFormatOption("ytdl_wav", "PCM Studio", "WAV", "FFmpeg", "~", true, thumbnailUrl = thumb)
        )

        return ExtractedMedia(
            title = info.title ?: "Media",
            uploader = info.uploader ?: "",
            thumbnailUrl = thumb,
            durationSec = info.duration.toLong(),
            videoOptions = videos.ifEmpty { defaultFallbackVideos() },
            audioOptions = audios
        )
    }

    private fun defaultFallbackVideos() = listOf(
        MediaFormatOption("f_1080", "1080p", "MP4", "H.264", "~", false, 1080),
        MediaFormatOption("f_720", "720p", "MP4", "H.264", "~", false, 720),
        MediaFormatOption("f_480", "480p", "MP4", "H.264", "~", false, 480),
        MediaFormatOption("f_360", "360p", "MP4", "H.264", "~", false, 360)
    )

    private fun simplifyCodec(raw: String?): String = when {
        raw == null -> "Auto"
        raw.startsWith("av01") -> "AV1"
        raw.startsWith("vp9") || raw.startsWith("vp09") -> "VP9"
        raw.startsWith("avc1") -> "H.264"
        raw.startsWith("mp4a") -> "AAC"
        raw.contains("opus", true) -> "Opus"
        else -> raw.substringBefore(".")
    }

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "~"
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024) String.format("%.2f GB", mb / 1024.0)
        else String.format("%.1f MB", mb)
    }
}
