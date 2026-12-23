package com.snapfetch.app

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.io.File
import java.net.URLEncoder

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

data class PlaylistEntryItem(val title: String, val url: String)

object FastExtractor {

    private const val VISIONOS_UA =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15"
    private const val IOS_UA =
        "com.google.ios.youtube/21.03.2 (iPhone16,2; U; CPU iOS 18_7_2 like Mac OS X)"
    private const val TV_UA =
        "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version"

    @Volatile private var cachedVisitorData: String? = null
    @Volatile private var visitorFetchedAtMs: Long = 0L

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

    fun extractAllUrls(raw: String): List<String> =
        Regex("https?://\\S+").findAll(raw).map { normalizeUrl(it.value) }.distinct().toList()

    fun isPlaylistUrl(url: String): Boolean =
        url.contains("list=", true) || url.contains("/playlist", true)

    private fun isYouTube(url: String): Boolean =
        url.contains("youtube.com", true) || url.contains("youtu.be", true) || url.contains("youtube-nocookie.com", true)

    private fun extractYouTubeId(url: String): String? =
        Regex("(?:v=|youtu\\.be/|shorts/|live/)([A-Za-z0-9_-]{11})").find(url)?.groupValues?.get(1)

    fun quickDefaultOption(): MediaFormatOption {
        val h = SettingsStore.quickVideoHeight.value
        return MediaFormatOption("quick_$h", "${h}p", "MP4", "H.264", "Auto", false, h)
    }

    suspend fun extractPlaylistEntries(context: Context, url: String): List<PlaylistEntryItem> = withContext(Dispatchers.IO) {
        App.repairYtDlpIfCorrupt(context)
        val entries = mutableListOf<PlaylistEntryItem>()
        val req = YoutubeDLRequest(url).apply {
            addOption("--flat-playlist")
            addOption("--skip-download")
            addOption("--print", "%(title)s|||%(webpage_url,url)s")
            val cookieFile = File(context.filesDir, "yt_cookies.txt")
            if (cookieFile.exists() && cookieFile.length() > 20L) addOption("--cookies", cookieFile.absolutePath)
        }
        YoutubeDL.getInstance().execute(req, "pl_${System.currentTimeMillis()}") { _, _, line ->
            if (line.contains("|||")) {
                val parts = line.split("|||", limit = 2)
                val title = parts[0].trim().ifBlank { "Playlist Item" }
                val itemUrl = parts.getOrNull(1)?.trim().orEmpty()
                if (itemUrl.startsWith("http")) entries.add(PlaylistEntryItem(title, itemUrl))
                else if (itemUrl.length == 11 && isYouTube(url)) entries.add(PlaylistEntryItem(title, "https://www.youtube.com/watch?v=$itemUrl"))
            }
        }
        entries
    }

    suspend fun extract(context: Context, rawUrl: String): ExtractedMedia = withContext(Dispatchers.IO) {
        val url = normalizeUrl(rawUrl)
        val key = SettingsStore.canonicalUrlKey(url)
        synchronized(memoryCache) { memoryCache[key] }?.let {
            DebugLog.log("Fetch", "Cache hit (0ms)")
            return@withContext it
        }

        val t0 = System.currentTimeMillis()
        val useFastYt = isYouTube(url) && !SettingsStore.preferYtDlpEngine.value

        val result = when {
            useFastYt -> {
                val ytId = extractYouTubeId(url)
                val fromInnerTube = if (ytId != null) extractWithInnerTube(ytId) else null
                fromInnerTube ?: try {
                    val np = extractWithNewPipe(url)
                    DebugLog.log("Fetch", "NewPipe OK in ${System.currentTimeMillis() - t0}ms")
                    np
                } catch (e: Exception) {
                    DebugLog.log("Fetch", "NewPipe fail (${e.message?.take(40)}), trying yt-dlp")
                    extractWithYtDlpSafe(context, url, isYt = true)
                }
            }
            url.contains("tiktok.com", true) -> {
                extractTikTokFast(url) ?: extractWithYtDlpSafe(context, url, isYt = false)
            }
            else -> extractWithYtDlpSafe(context, url, isYt = isYouTube(url))
        }

        synchronized(memoryCache) { memoryCache[key] = result }
        result
    }

    private fun extractTikTokFast(url: String): ExtractedMedia? {
        val t0 = System.currentTimeMillis()
        val http = DownloaderImpl.clientOrNull() ?: OkHttpClient()
        return try {
            val api = "https://www.tikwm.com/api/?url=${URLEncoder.encode(url, "UTF-8")}&hd=1"
            val req = Request.Builder().url(api).header("User-Agent", "Mozilla/5.0").build()
            http.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return null
                val root = JSONObject(res.body?.string().orEmpty())
                if (root.optInt("code") != 0) return null
                val data = root.optJSONObject("data") ?: return null
                val title = data.optString("title", "TikTok Video").ifBlank { "TikTok Video" }
                val author = data.optJSONObject("author")?.optString("nickname").orEmpty()
                val thumb = data.optString("cover")
                val dur = data.optLong("duration", 0L)
                val hdUrl = data.optString("hdplay").ifBlank { data.optString("play") }
                val sdUrl = data.optString("play")
                val musicUrl = data.optString("music")

                val videos = mutableListOf<MediaFormatOption>()
                if (hdUrl.startsWith("http")) {
                    val sz = data.optLong("hd_size", -1L)
                    videos.add(MediaFormatOption("tt_hd", "1080p HD (No WM)", "MP4", "H.264", formatSize(sz), false, 1080, hdUrl, directVideoBytes = sz, thumbnailUrl = thumb, isMuxed = true))
                }
                if (sdUrl.startsWith("http") && sdUrl != hdUrl) {
                    val sz = data.optLong("size", -1L)
                    videos.add(MediaFormatOption("tt_sd", "720p (No WM)", "MP4", "H.264", formatSize(sz), false, 720, sdUrl, directVideoBytes = sz, thumbnailUrl = thumb, isMuxed = true))
                }
                if (videos.isEmpty()) return null

                val audios = mutableListOf<MediaFormatOption>()
                val baseAud = musicUrl.takeIf { it.startsWith("http") } ?: hdUrl
                audios.add(MediaFormatOption("tt_mp3", "MP3 320k (Cover Art)", "MP3", "FFmpeg", formatEstOnly(320, dur), true, directUrl = baseAud, thumbnailUrl = thumb, audioBitrateKbps = 320))
                audios.add(MediaFormatOption("tt_m4a", "Original Audio (Cover Art)", "M4A", "AAC", formatEstOnly(128, dur), true, directUrl = baseAud, thumbnailUrl = thumb))

                DebugLog.log("Fetch", "TikTok Fast OK in ${System.currentTimeMillis() - t0}ms")
                ExtractedMedia(title, author, thumb, dur, videos, audios)
            }
        } catch (_: Exception) { null }
    }

    private fun getOrFetchVisionOsVisitorData(http: OkHttpClient): String? {
        val now = System.currentTimeMillis()
        if (cachedVisitorData != null && now - visitorFetchedAtMs < 12L * 60 * 60 * 1000) return cachedVisitorData
        return try {
            val body = JSONObject().apply {
                put("context", JSONObject().apply {
                    put("client", JSONObject().apply {
                        put("clientName", "VISIONOS")
                        put("clientVersion", "1.02")
                        put("deviceMake", "Apple")
                        put("deviceModel", "RealityDevice17,1")
                        put("osName", "visionOS")
                        put("hl", "en")
                        put("gl", "US")
                    })
                })
            }.toString()
            val req = Request.Builder()
                .url("https://youtubei.googleapis.com/youtubei/v1/visitor_id?prettyPrint=false")
                .post(body.toRequestBody("application/json".toMediaType()))
                .header("User-Agent", VISIONOS_UA)
                .header("X-YouTube-Client-Name", "101")
                .header("X-YouTube-Client-Version", "1.02")
                .build()
            http.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return null
                val vd = JSONObject(res.body?.string().orEmpty())
                    .optJSONObject("responseContext")?.optString("visitorData")?.takeIf { it.isNotBlank() }
                if (vd != null) { cachedVisitorData = vd; visitorFetchedAtMs = now }
                vd
            }
        } catch (_: Exception) { null }
    }

    private fun extractWithInnerTube(videoId: String): ExtractedMedia? {
        val http = DownloaderImpl.clientOrNull() ?: OkHttpClient()
        val authHeaders = DownloaderImpl.authHeadersOrEmpty()
        val hasAuth = authHeaders.containsKey("Authorization")

        // কুকি+SAPISIDHASH থাকলে TVHTML5 ও VISIONOS-এ LOGIN_REQUIRED আসে না!
        val clientOrder = if (hasAuth) listOf("TVHTML5", "VISIONOS", "IOS") else listOf("VISIONOS", "IOS")

        for (clientName in clientOrder) {
            val tStart = System.currentTimeMillis()
            try {
                val visitorData = if (clientName == "VISIONOS" && !hasAuth) getOrFetchVisionOsVisitorData(http) else null
                val clientVer = when (clientName) {
                    "TVHTML5" -> "5.20260707"
                    "VISIONOS" -> "1.02"
                    else -> "21.03.2"
                }
                val clientId = when (clientName) {
                    "TVHTML5" -> "7"
                    "VISIONOS" -> "101"
                    else -> "5"
                }
                val ua = when (clientName) {
                    "TVHTML5" -> TV_UA
                    "VISIONOS" -> VISIONOS_UA
                    else -> IOS_UA
                }

                val payload = JSONObject().apply {
                    put("videoId", videoId)
                    put("racyCheckOk", true)
                    put("contentCheckOk", true)
                    put("context", JSONObject().apply {
                        put("client", JSONObject().apply {
                            put("clientName", clientName)
                            put("clientVersion", clientVer)
                            if (clientName == "TVHTML5") {
                                put("userAgent", TV_UA)
                            } else if (clientName == "VISIONOS") {
                                put("deviceMake", "Apple")
                                put("deviceModel", "RealityDevice17,1")
                                put("osName", "visionOS")
                                put("userAgent", VISIONOS_UA)
                            } else {
                                put("deviceMake", "Apple")
                                put("deviceModel", "iPhone16,2")
                                put("osName", "iPhone")
                                put("osVersion", "18.7.2.22H124")
                                put("userAgent", IOS_UA)
                            }
                            if (!visitorData.isNullOrBlank()) put("visitorData", visitorData)
                            put("hl", "en")
                            put("gl", "US")
                        })
                    })
                }.toString()

                val reqBuilder = Request.Builder()
                    .url("https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false")
                    .post(payload.toRequestBody("application/json".toMediaType()))
                    .header("User-Agent", ua)
                    .header("Content-Type", "application/json")
                    .header("X-YouTube-Client-Name", clientId)
                    .header("X-YouTube-Client-Version", clientVer)
                    .header("Origin", "https://www.youtube.com")

                if (hasAuth && (clientName == "TVHTML5" || clientName == "VISIONOS")) {
                    authHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }
                }

                http.newCall(reqBuilder.build()).execute().use { res ->
                    if (!res.isSuccessful) {
                        DebugLog.log("Fetch", "$clientName HTTP ${res.code}")
                        return@use
                    }
                    val root = JSONObject(res.body?.string().orEmpty())
                    val status = root.optJSONObject("playabilityStatus")?.optString("status")
                    if (status != "OK") {
                        DebugLog.log("Fetch", "$clientName status=$status (auth=$hasAuth)")
                        return@use
                    }

                    val details = root.optJSONObject("videoDetails") ?: return@use
                    val streaming = root.optJSONObject("streamingData") ?: return@use
                    val title = details.optString("title", "Video")
                    val author = details.optString("author", "")
                    val dur = details.optString("lengthSeconds").toLongOrNull() ?: 0L
                    val thumbs = details.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                    val thumb = if (thumbs != null && thumbs.length() > 0) {
                        thumbs.getJSONObject(thumbs.length() - 1).optString("url")
                    } else "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"

                    val muxedArr = streaming.optJSONArray("formats")
                    val adaptArr = streaming.optJSONArray("adaptiveFormats")
                    val rawAudios = mutableListOf<Triple<Int, String, Triple<String, Long, String>>>()

                    if (adaptArr != null) {
                        for (i in 0 until adaptArr.length()) {
                            val f = adaptArr.getJSONObject(i)
                            val fUrl = f.optString("url")
                            val mime = f.optString("mimeType")
                            if (fUrl.isBlank() || !mime.startsWith("audio/")) continue
                            val audioTrack = f.optJSONObject("audioTrack")
                            if (audioTrack != null && !audioTrack.optBoolean("audioIsDefault", true)) continue
                            val rawExt = mime.substringAfter("/").substringBefore(";").trim().uppercase()
                            val cleanExt = if (rawExt == "WEBM") "OPUS" else if (rawExt == "MP4") "M4A" else rawExt
                            val codec = simplifyCodec(mime.substringAfter("codecs=\"", "").substringBefore("\""))
                            val kbps = ((f.optInt("averageBitrate").takeIf { it > 0 } ?: f.optInt("bitrate")) / 1000).coerceAtLeast(48)
                            val bytes = f.optString("contentLength").toLongOrNull() ?: -1L
                            rawAudios.add(Triple(kbps, cleanExt, Triple(fUrl, bytes, codec)))
                        }
                    }

                    val bestM4a = rawAudios.filter { it.second == "M4A" }.maxByOrNull { it.first }
                    val bestAnyAudio = rawAudios.maxByOrNull { it.first }

                    val videos = mutableListOf<MediaFormatOption>()
                    if (muxedArr != null) {
                        for (i in 0 until muxedArr.length()) {
                            val f = muxedArr.getJSONObject(i)
                            val fUrl = f.optString("url")
                            val h = f.optInt("height")
                            if (fUrl.isBlank() || h <= 0) continue
                            val fps = f.optInt("fps", 30)
                            val fpsText = if (fps > 30) "$fps" else ""
                            val mime = f.optString("mimeType")
                            val ext = mime.substringAfter("/").substringBefore(";").trim().uppercase()
                            val codec = simplifyCodec(mime.substringAfter("codecs=\"", "").substringBefore(","))
                            val bytes = f.optString("contentLength").toLongOrNull() ?: -1L
                            val kbps = f.optInt("bitrate") / 1000
                            videos.add(MediaFormatOption("it_mux_${f.optInt("itag")}", "${h}p$fpsText", ext, codec, formatSizeWithEst(bytes, estimateBytes(kbps, dur)), false, h, fUrl, directVideoBytes = bytes, thumbnailUrl = thumb, isMuxed = true))
                        }
                    }

                    if (adaptArr != null && bestAnyAudio != null) {
                        for (i in 0 until adaptArr.length()) {
                            val f = adaptArr.getJSONObject(i)
                            val fUrl = f.optString("url")
                            val mime = f.optString("mimeType")
                            val h = f.optInt("height")
                            if (fUrl.isBlank() || !mime.startsWith("video/") || h <= 0) continue
                            val fps = f.optInt("fps", 30)
                            val fpsText = if (fps > 30) "$fps" else ""
                            val rawExt = mime.substringAfter("/").substringBefore(";").trim().uppercase()
                            val codec = simplifyCodec(mime.substringAfter("codecs=\"", "").substringBefore("\""))
                            val matchedAud = if (rawExt == "MP4") (bestM4a ?: bestAnyAudio) else bestAnyAudio
                            val vBytes = f.optString("contentLength").toLongOrNull() ?: -1L
                            val aBytes = matchedAud.third.second
                            val exactTotal = if (vBytes > 0 && aBytes > 0) vBytes + aBytes else -1L
                            val estV = if (vBytes > 0) vBytes else estimateBytes(f.optInt("bitrate") / 1000, dur)
                            val estA = if (aBytes > 0) aBytes else estimateBytes(matchedAud.first, dur)
                            val sizeStr = formatSizeWithEst(exactTotal, if (estV > 0 && estA > 0) estV + estA else -1L)

                            videos.add(MediaFormatOption("it_dash_${h}_${fpsText}_${rawExt}_$codec", "${h}p$fpsText", rawExt, codec, sizeStr, false, h, fUrl, matchedAud.third.first, vBytes, aBytes, thumb))
                            if (rawExt == "WEBM" && h >= 720) {
                                videos.add(MediaFormatOption("it_mkv_${h}_${fpsText}_$codec", "${h}p$fpsText", "MKV", codec, sizeStr, false, h, fUrl, matchedAud.third.first, vBytes, aBytes, thumb))
                            }
                        }
                    }

                    if (videos.isEmpty()) {
                        DebugLog.log("Fetch", "$clientName cipher-only (no direct url)")
                        return@use
                    }

                    val fallbackAudioUrl = bestM4a?.third?.first ?: bestAnyAudio?.third?.first ?: videos.firstOrNull()?.directUrl
                    val fallbackAudioBytes = bestM4a?.third?.second ?: bestAnyAudio?.third?.second ?: -1L
                    val audios = mutableListOf<MediaFormatOption>()
                    audios.add(MediaFormatOption("mp3_320", "MP3 320k (Cover Art)", "MP3", "FFmpeg", formatEstOnly(320, dur), true, directUrl = fallbackAudioUrl, directAudioBytes = fallbackAudioBytes, thumbnailUrl = thumb, audioBitrateKbps = 320))
                    if (bestM4a != null) {
                        audios.add(MediaFormatOption("it_m4a_${bestM4a.first}", "${bestM4a.first} kbps (Cover Art)", "M4A", "AAC", formatSizeWithEst(bestM4a.third.second, estimateBytes(bestM4a.first, dur)), true, directUrl = bestM4a.third.first, directAudioBytes = bestM4a.third.second, thumbnailUrl = thumb, audioBitrateKbps = bestM4a.first))
                    }
                    audios.add(MediaFormatOption("mp3_192", "MP3 192k (Cover Art)", "MP3", "FFmpeg", formatEstOnly(192, dur), true, directUrl = fallbackAudioUrl, directAudioBytes = fallbackAudioBytes, thumbnailUrl = thumb, audioBitrateKbps = 192))
                    audios.add(MediaFormatOption("mp3_128", "MP3 128k (Cover Art)", "MP3", "FFmpeg", formatEstOnly(128, dur), true, directUrl = fallbackAudioUrl, directAudioBytes = fallbackAudioBytes, thumbnailUrl = thumb, audioBitrateKbps = 128))
                    rawAudios.sortedByDescending { it.first }.filter { it.second != "M4A" }.forEach { (kbps, ext, data) ->
                        audios.add(MediaFormatOption("it_aud_${kbps}_$ext", "$kbps kbps", ext, data.third, formatSizeWithEst(data.second, estimateBytes(kbps, dur)), true, directUrl = data.first, directAudioBytes = data.second, thumbnailUrl = thumb, audioBitrateKbps = kbps))
                    }
                    audios.add(MediaFormatOption("flac_hq", "Lossless (Cover Art)", "FLAC", "FFmpeg", formatEstOnly(850, dur), true, directUrl = fallbackAudioUrl, directAudioBytes = fallbackAudioBytes, thumbnailUrl = thumb))
                    audios.add(MediaFormatOption("wav_hq", "PCM Studio", "WAV", "FFmpeg", formatEstOnly(1411, dur), true, directUrl = fallbackAudioUrl, directAudioBytes = fallbackAudioBytes, thumbnailUrl = thumb))

                    val sortedVideos = videos.distinctBy { "${it.label}_${it.ext}_${it.codec}" }
                        .sortedWith(compareByDescending<MediaFormatOption> { it.maxHeight ?: 0 }.thenBy { it.ext }.thenBy { it.codec })

                    DebugLog.log("Fetch", "$clientName OK in ${System.currentTimeMillis() - tStart}ms (${sortedVideos.size}v)")
                    return ExtractedMedia(title, author, thumb, dur, sortedVideos, audios.distinctBy { "${it.label}_${it.ext}" })
                }
            } catch (e: Exception) {
                DebugLog.log("Fetch", "$clientName err: ${e.message?.take(45)}")
            }
        }
        return null
    }

    private fun extractWithNewPipe(url: String): ExtractedMedia {
        val info = StreamInfo.getInfo(ServiceList.YouTube, url)
        val thumb = info.thumbnails.maxByOrNull { it.width }?.url.orEmpty()
        val dur = info.duration
        val bestM4aAudio = info.audioStreams.filter { it.format?.suffix == "m4a" }.maxByOrNull { it.averageBitrate }
        val bestOpusAudio = info.audioStreams.maxByOrNull { it.averageBitrate }
        val videos = mutableListOf<MediaFormatOption>()

        info.videoStreams.forEach { vs ->
            val h = vs.resolution?.filter { it.isDigit() }?.toIntOrNull()
            val fpsText = if (vs.fps > 30) "${vs.fps}" else ""
            val vBytes = vs.itagItem?.contentLength ?: -1L
            val kbps = (vs.bitrate / 1000).takeIf { it > 0 } ?: ((vs.itagItem?.bitrate ?: 0) / 1000)
            videos.add(MediaFormatOption("mux_${vs.itag}", "${vs.resolution}$fpsText", vs.format?.suffix?.uppercase() ?: "MP4", simplifyCodec(vs.codec), formatSizeWithEst(vBytes, estimateBytes(kbps, dur)), false, h, vs.content, directVideoBytes = vBytes, thumbnailUrl = thumb, isMuxed = true))
        }

        info.videoOnlyStreams.forEach { vs ->
            val h = vs.resolution?.filter { it.isDigit() }?.toIntOrNull()
            val fpsText = if (vs.fps > 30) "${vs.fps}" else ""
            val rawExt = vs.format?.suffix?.uppercase() ?: "MP4"
            val codecName = simplifyCodec(vs.codec)
            val matchedAudio = if (rawExt == "MP4") (bestM4aAudio ?: bestOpusAudio) else (bestOpusAudio ?: bestM4aAudio)
            val vBytes = vs.itagItem?.contentLength ?: -1L
            val aBytes = matchedAudio?.itagItem?.contentLength ?: -1L
            val exactTotal = if (vBytes > 0 && aBytes > 0) vBytes + aBytes else -1L
            val vKbps = (vs.bitrate / 1000).takeIf { it > 0 } ?: ((vs.itagItem?.bitrate ?: 0) / 1000)
            val aKbps = matchedAudio?.averageBitrate?.takeIf { it > 0 } ?: 128
            val estV = if (vBytes > 0) vBytes else estimateBytes(vKbps, dur)
            val estA = if (aBytes > 0) aBytes else estimateBytes(aKbps, dur)
            val sizeStr = formatSizeWithEst(exactTotal, if (estV > 0 && estA > 0) estV + estA else -1L)

            videos.add(MediaFormatOption("dash_${h}_${fpsText}_${rawExt}_$codecName", "${vs.resolution}$fpsText", rawExt, codecName, sizeStr, false, h, vs.content, matchedAudio?.content, vBytes, aBytes, thumb))
            if (rawExt == "WEBM" && (h ?: 0) >= 720) {
                videos.add(MediaFormatOption("mkv_${h}_${fpsText}_$codecName", "${vs.resolution}$fpsText", "MKV", codecName, sizeStr, false, h, vs.content, matchedAudio?.content, vBytes, aBytes, thumb))
            }
        }

        val audios = mutableListOf<MediaFormatOption>()
        val baseAudio = bestM4aAudio ?: bestOpusAudio
        val baseAudioBytes = baseAudio?.itagItem?.contentLength ?: -1L
        audios.add(MediaFormatOption("mp3_320", "MP3 320k (Cover Art)", "MP3", "FFmpeg", formatEstOnly(320, dur), true, directUrl = baseAudio?.content, directAudioBytes = baseAudioBytes, thumbnailUrl = thumb, audioBitrateKbps = 320))
        if (bestM4aAudio != null) {
            val m4aKbps = bestM4aAudio.averageBitrate.takeIf { it > 0 } ?: ((bestM4aAudio.itagItem?.bitrate ?: 128000) / 1000)
            val m4aBytes = bestM4aAudio.itagItem?.contentLength ?: -1L
            audios.add(MediaFormatOption("aud_${bestM4aAudio.itag}", "$m4aKbps kbps (Cover Art)", "M4A", "AAC", formatSizeWithEst(m4aBytes, estimateBytes(m4aKbps, dur)), true, directUrl = bestM4aAudio.content, directAudioBytes = m4aBytes, thumbnailUrl = thumb, audioBitrateKbps = m4aKbps))
        }
        audios.add(MediaFormatOption("mp3_192", "MP3 192k (Cover Art)", "MP3", "FFmpeg", formatEstOnly(192, dur), true, directUrl = baseAudio?.content, directAudioBytes = baseAudioBytes, thumbnailUrl = thumb, audioBitrateKbps = 192))
        audios.add(MediaFormatOption("mp3_128", "MP3 128k (Cover Art)", "MP3", "FFmpeg", formatEstOnly(128, dur), true, directUrl = baseAudio?.content, directAudioBytes = baseAudioBytes, thumbnailUrl = thumb, audioBitrateKbps = 128))

        info.audioStreams.sortedByDescending { it.averageBitrate }.forEach { aus ->
            val aKbps = aus.averageBitrate.takeIf { it > 0 } ?: ((aus.itagItem?.bitrate ?: 128000) / 1000)
            val aBytes = aus.itagItem?.contentLength ?: -1L
            val rawSuffix = aus.format?.suffix?.lowercase() ?: "m4a"
            val cleanExt = if (rawSuffix == "webm") "OPUS" else rawSuffix.uppercase()
            if (cleanExt != "M4A") {
                audios.add(MediaFormatOption("aud_${aus.itag}", "$aKbps kbps", cleanExt, simplifyCodec(aus.codec), formatSizeWithEst(aBytes, estimateBytes(aKbps, dur)), true, directUrl = aus.content, directAudioBytes = aBytes, thumbnailUrl = thumb, audioBitrateKbps = aKbps))
            }
        }
        audios.add(MediaFormatOption("flac_hq", "Lossless (Cover Art)", "FLAC", "FFmpeg", formatEstOnly(850, dur), true, directUrl = baseAudio?.content, directAudioBytes = baseAudioBytes, thumbnailUrl = thumb))
        audios.add(MediaFormatOption("wav_hq", "PCM Studio", "WAV", "FFmpeg", formatEstOnly(1411, dur), true, directUrl = baseAudio?.content, directAudioBytes = baseAudioBytes, thumbnailUrl = thumb))

        val sortedVideos = videos.distinctBy { "${it.label}_${it.ext}_${it.codec}" }
            .sortedWith(compareByDescending<MediaFormatOption> { it.maxHeight ?: 0 }.thenBy { it.ext }.thenBy { it.codec })

        return ExtractedMedia(info.name ?: "Video", info.uploaderName ?: "", thumb, dur, sortedVideos.ifEmpty { defaultFallbackVideos() }, audios.distinctBy { "${it.label}_${it.ext}" })
    }

    private fun extractWithYtDlpSafe(context: Context, url: String, isYt: Boolean): ExtractedMedia {
        return try {
            extractWithYtDlp(context, url, isYt)
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            if (msg.contains("zlib", true) || msg.contains("truncated", true) || msg.contains("zip", true)) {
                File(context.noBackupFilesDir, "youtubedl-android/yt-dlp").deleteRecursively()
                runCatching { YoutubeDL.getInstance().init(context) }
                extractWithYtDlp(context, url, isYt)
            } else throw e
        }
    }

    private fun extractWithYtDlp(context: Context, url: String, isYt: Boolean): ExtractedMedia {
        val t0 = System.currentTimeMillis()
        App.repairYtDlpIfCorrupt(context)
        val cookieFile = File(context.filesDir, "yt_cookies.txt")
        val hasCookies = cookieFile.exists() && cookieFile.length() > 20L
        val req = YoutubeDLRequest(url).apply {
            addOption("--no-playlist")
            addOption("--force-ipv4")
            addOption("--no-check-certificates")
            addOption("--socket-timeout", "10")
            val qjs = File(context.applicationInfo.nativeLibraryDir, "libqjs.so")
            if (qjs.exists()) addOption("--js-runtimes", "quickjs:${qjs.absolutePath}")
            if (hasCookies) addOption("--cookies", cookieFile.absolutePath)
            else if (isYt) addOption("--extractor-args", "youtube:skip=hls,translated_subs")
        }

        val info = YoutubeDL.getInstance().getInfo(req)
        DebugLog.log("Fetch", "yt-dlp OK in ${System.currentTimeMillis() - t0}ms")
        val thumb = info.thumbnail ?: ""
        val dur = info.duration.toLong()

        fun isDirectHttp(u: String?): Boolean =
            !u.isNullOrBlank() && u.startsWith("http") && !u.contains("m3u8", true) && !u.contains("/manifest/", true)

        val audioFormats = info.formats.orEmpty()
            .filter { (it.vcodec.isNullOrEmpty() || it.vcodec == "none") && !it.acodec.isNullOrEmpty() && it.acodec != "none" && isDirectHttp(it.url) }
        val bestM4a = audioFormats.filter { (it.ext ?: "").equals("m4a", true) }.maxByOrNull { it.tbr }
        val bestOpus = audioFormats.filter { (it.ext ?: "").equals("webm", true) || (it.ext ?: "").equals("opus", true) }.maxByOrNull { it.tbr }
        val bestAnyAudio = bestM4a ?: bestOpus ?: audioFormats.maxByOrNull { it.tbr }

        val videos = info.formats.orEmpty()
            .filter { !it.vcodec.isNullOrEmpty() && it.vcodec != "none" && it.height > 0 }
            .map { f ->
                val fps = if (f.fps > 30) "${f.fps}" else ""
                val ext = (f.ext ?: "mp4").uppercase()
                val codec = simplifyCodec(f.vcodec)
                val isMuxed = !f.acodec.isNullOrEmpty() && f.acodec != "none"
                val vUrl = f.url?.takeIf { isDirectHttp(it) }
                val matchedAud = if (isMuxed) null else if (ext == "MP4") (bestM4a ?: bestAnyAudio) else (bestOpus ?: bestAnyAudio)
                val rawSz = if (f.fileSize > 0) f.fileSize else f.fileSizeApproximate
                val aSz = if (matchedAud != null) (if (matchedAud.fileSize > 0) matchedAud.fileSize else matchedAud.fileSizeApproximate) else 0L
                val combinedExact = if (rawSz > 0 && aSz > 0) rawSz + aSz else rawSz
                val estTotal = estimateBytes(f.tbr.toInt() + (matchedAud?.tbr?.toInt() ?: 0), dur)
                MediaFormatOption("yt_${f.formatId}_${f.height}", "${f.height}p$fps", ext, codec, formatSizeWithEst(combinedExact, estTotal), false, f.height, vUrl, matchedAud?.url, rawSz, aSz, thumb, isMuxed = isMuxed)
            }
            .distinctBy { "${it.label}_${it.ext}_${it.codec}" }
            .sortedByDescending { it.maxHeight ?: 0 }

        val baseAudUrl = bestAnyAudio?.url
        val baseAudBytes = bestAnyAudio?.let { if (it.fileSize > 0) it.fileSize else it.fileSizeApproximate } ?: -1L
        val m4aAud = bestM4a ?: bestAnyAudio
        val m4aBytes = m4aAud?.let { if (it.fileSize > 0) it.fileSize else it.fileSizeApproximate } ?: -1L
        val opusAud = bestOpus ?: bestAnyAudio
        val opusBytes = opusAud?.let { if (it.fileSize > 0) it.fileSize else it.fileSizeApproximate } ?: -1L

        val audios = listOf(
            MediaFormatOption("ytdl_mp3_320", "MP3 320k (Cover Art)", "MP3", "FFmpeg", formatEstOnly(320, dur), true, directUrl = baseAudUrl, directAudioBytes = baseAudBytes, thumbnailUrl = thumb, audioBitrateKbps = 320),
            MediaFormatOption("ytdl_m4a", "Best M4A (Cover Art)", "M4A", "AAC", formatSizeWithEst(m4aBytes, estimateBytes(128, dur)), true, directUrl = m4aAud?.url, directAudioBytes = m4aBytes, thumbnailUrl = thumb),
            MediaFormatOption("ytdl_mp3_192", "MP3 192k (Cover Art)", "MP3", "FFmpeg", formatEstOnly(192, dur), true, directUrl = baseAudUrl, directAudioBytes = baseAudBytes, thumbnailUrl = thumb, audioBitrateKbps = 192),
            MediaFormatOption("ytdl_mp3_128", "MP3 128k (Cover Art)", "MP3", "FFmpeg", formatEstOnly(128, dur), true, directUrl = baseAudUrl, directAudioBytes = baseAudBytes, thumbnailUrl = thumb, audioBitrateKbps = 128),
            MediaFormatOption("ytdl_opus", "Best Opus", "OPUS", "Opus", formatSizeWithEst(opusBytes, estimateBytes(160, dur)), true, directUrl = opusAud?.url, directAudioBytes = opusBytes, thumbnailUrl = thumb),
            MediaFormatOption("ytdl_flac", "Lossless (Cover Art)", "FLAC", "FFmpeg", formatEstOnly(850, dur), true, directUrl = baseAudUrl, directAudioBytes = baseAudBytes, thumbnailUrl = thumb),
            MediaFormatOption("ytdl_wav", "PCM Studio", "WAV", "FFmpeg", formatEstOnly(1411, dur), true, directUrl = baseAudUrl, directAudioBytes = baseAudBytes, thumbnailUrl = thumb)
        )

        return ExtractedMedia(info.title ?: "Media", info.uploader ?: "", thumb, dur, videos.ifEmpty { defaultFallbackVideos() }, audios)
    }

    private fun defaultFallbackVideos() = listOf(
        MediaFormatOption("f_1080", "1080p", "MP4", "H.264", "Auto", false, 1080),
        MediaFormatOption("f_720", "720p", "MP4", "H.264", "Auto", false, 720),
        MediaFormatOption("f_480", "480p", "MP4", "H.264", "Auto", false, 480),
        MediaFormatOption("f_360", "360p", "MP4", "H.264", "Auto", false, 360)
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

    private fun estimateBytes(bitrateKbps: Int, durationSec: Long): Long =
        if (bitrateKbps <= 0 || durationSec <= 0) -1L else (bitrateKbps.toLong() * 1000L / 8L) * durationSec

    private fun formatEstOnly(bitrateKbps: Int, durationSec: Long): String {
        val bytes = estimateBytes(bitrateKbps, durationSec)
        return if (bytes > 0) formatSize(bytes) else "Auto"
    }

    private fun formatSizeWithEst(exactBytes: Long, estBytes: Long): String = when {
        exactBytes > 0 -> formatSize(exactBytes)
        estBytes > 0 -> formatSize(estBytes)
        else -> "Auto"
    }

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "Auto"
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024) String.format("%.2f GB", mb / 1024.0) else String.format("%.1f MB", mb)
    }
}
