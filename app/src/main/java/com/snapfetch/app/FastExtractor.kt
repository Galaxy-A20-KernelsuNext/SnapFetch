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
    val ytdlFormatId: String? = null
)

data class ExtractedMedia(
    val title: String,
    val uploader: String,
    val thumbnailUrl: String,
    val durationSec: Long,
    val videoOptions: List<MediaFormatOption>,
    val audioOptions: List<MediaFormatOption>
)

object FastExtractor {

    fun normalizeUrl(raw: String): String {
        val t = raw.trim()
        return when {
            t.startsWith("//") -> "https:$t"
            t.startsWith("www.", true) -> "https://$t"
            !t.startsWith("http", true) -> "https://$t"
            else -> t
        }
    }

    private fun isYouTube(url: String): Boolean {
        return url.contains("youtube.com", true) ||
               url.contains("youtu.be", true) ||
               url.contains("youtube-nocookie.com", true)
    }

    suspend fun extract(context: Context, rawUrl: String): ExtractedMedia = withContext(Dispatchers.IO) {
        val url = normalizeUrl(rawUrl)
        val cookieFile = File(context.filesDir, "yt_cookies.txt")
        val hasCookies = cookieFile.exists() && cookieFile.length() > 20L

        if (isYouTube(url) && !hasCookies) {
            try {
                return@withContext extractWithNewPipe(url)
            } catch (_: Exception) {
                return@withContext extractWithYtDlp(context, url, isYt = true)
            }
        }
        return@withContext extractWithYtDlp(context, url, isYt = isYouTube(url))
    }

    private fun extractWithNewPipe(url: String): ExtractedMedia {
        val info = StreamInfo.getInfo(ServiceList.YouTube, url)
        val thumb = info.thumbnails.maxByOrNull { it.width }?.url.orEmpty()

        val bestM4aAudio = info.audioStreams
            .filter { it.format?.suffix == "m4a" }
            .maxByOrNull { it.averageBitrate }
        val bestOpusAudio = info.audioStreams
            .maxByOrNull { it.averageBitrate }

        val videos = mutableListOf<MediaFormatOption>()

        info.videoStreams.forEach { vs ->
            val fpsText = if (vs.fps > 30) "${vs.fps}" else ""
            videos.add(
                MediaFormatOption(
                    id = "mux_${vs.itag}",
                    label = "${vs.resolution}$fpsText",
                    ext = vs.format?.suffix?.uppercase() ?: "MP4",
                    codec = "Muxed (${vs.codec ?: "H.264"})",
                    sizeText = formatSize(vs.itagItem?.contentLength ?: -1L),
                    isAudioOnly = false,
                    ytdlFormatId = vs.itag.toString()
                )
            )
        }

        info.videoOnlyStreams.forEach { vs ->
            val fpsText = if (vs.fps > 30) "${vs.fps}" else ""
            val ext = vs.format?.suffix?.uppercase() ?: "MP4"
            val matchedAudio = if (ext == "MP4") bestM4aAudio else bestOpusAudio
            val totalBytes = (vs.itagItem?.contentLength ?: 0L) + (matchedAudio?.itagItem?.contentLength ?: 0L)

            videos.add(
                MediaFormatOption(
                    id = "dash_${vs.itag}",
                    label = "${vs.resolution}$fpsText",
                    ext = ext,
                    codec = simplifyCodec(vs.codec),
                    sizeText = if (totalBytes > 0) formatSize(totalBytes) else "Auto",
                    isAudioOnly = false,
                    ytdlFormatId = "${vs.itag}+${matchedAudio?.itag ?: "bestaudio"}"
                )
            )
        }

        val audios = mutableListOf<MediaFormatOption>()
        info.audioStreams.sortedByDescending { it.averageBitrate }.forEach { aus ->
            audios.add(
                MediaFormatOption(
                    id = "aud_${aus.itag}",
                    label = "${aus.averageBitrate} kbps",
                    ext = aus.format?.suffix?.uppercase() ?: "M4A",
                    codec = simplifyCodec(aus.codec),
                    sizeText = formatSize(aus.itagItem?.contentLength ?: -1L),
                    isAudioOnly = true,
                    ytdlFormatId = aus.itag.toString()
                )
            )
        }
        audios.add(MediaFormatOption("mp3_320", "MP3 320k", "MP3", "FFmpeg", "~", true, "bestaudio"))
        audios.add(MediaFormatOption("flac_hq", "Lossless", "FLAC", "FFmpeg", "~", true, "bestaudio"))

        val sortedVideos = videos
            .distinctBy { "${it.label}_${it.ext}_${it.codec}" }
            .sortedByDescending { it.label.filter { c -> c.isDigit() }.toIntOrNull() ?: 0 }

        return ExtractedMedia(
            title = info.name ?: "Video",
            uploader = info.uploaderName ?: "",
            thumbnailUrl = thumb,
            durationSec = info.duration,
            videoOptions = sortedVideos,
            audioOptions = audios.distinctBy { "${it.label}_${it.ext}" }
        )
    }

    private fun extractWithYtDlp(context: Context, url: String, isYt: Boolean): ExtractedMedia {
        val req = YoutubeDLRequest(url).apply {
            addOption("--no-playlist")
            val cookieFile = File(context.filesDir, "yt_cookies.txt")
            if (cookieFile.exists() && cookieFile.length() > 20L) {
                addOption("--cookies", cookieFile.absolutePath)
            } else if (isYt) {
                addOption("--extractor-args", "youtube:player_client=tv,android_vr,web_safari")
            }
        }

        val info = YoutubeDL.getInstance().getInfo(req)

        val videos = info.formats.orEmpty()
            .filter { !it.vcodec.isNullOrEmpty() && it.vcodec != "none" }
            .map { f ->
                val fps = if (f.fps > 30) "${f.fps}" else ""
                MediaFormatOption(
                    id = f.formatId ?: "best",
                    label = if (f.height > 0) "${f.height}p$fps" else (f.formatNote ?: "HD"),
                    ext = (f.ext ?: "mp4").uppercase(),
                    codec = simplifyCodec(f.vcodec),
                    sizeText = formatSize(f.fileSize),
                    isAudioOnly = false,
                    ytdlFormatId = "${f.formatId}+bestaudio/best"
                )
            }
            .distinctBy { "${it.label}_${it.ext}_${it.codec}" }
            .sortedByDescending { it.label.filter { c -> c.isDigit() }.toIntOrNull() ?: 0 }

        val audios = listOf(
            MediaFormatOption("ytdl_m4a", "Best M4A", "M4A", "AAC", "~", true, "bestaudio[ext=m4a]/bestaudio"),
            MediaFormatOption("ytdl_opus", "Best Opus", "OPUS", "Opus", "~", true, "bestaudio[ext=webm]/bestaudio"),
            MediaFormatOption("ytdl_mp3", "MP3 320k", "MP3", "FFmpeg", "~", true, "bestaudio"),
            MediaFormatOption("ytdl_flac", "Lossless", "FLAC", "FFmpeg", "~", true, "bestaudio")
        )

        return ExtractedMedia(
            title = info.title ?: "Media",
            uploader = info.uploader ?: "",
            thumbnailUrl = info.thumbnail ?: "",
            durationSec = info.duration.toLong(),
            videoOptions = videos.ifEmpty {
                listOf(MediaFormatOption("best", "Best Quality", "MP4", "Auto", "~", false, "best"))
            },
            audioOptions = audios
        )
    }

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
