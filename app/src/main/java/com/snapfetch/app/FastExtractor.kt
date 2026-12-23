package com.snapfetch.app

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.StreamInfo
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
    val isMuxed: Boolean = false,
    val customHeaders: Map<String, String> = emptyMap()
)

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
    private const val ANDROID_UA =
        "com.google.android.youtube/20.10.38 (Linux; U; Android 11) gzip"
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

    fun isYouTube(url: String): Boolean =
        url.contains("youtube.com", true) || url.contains("youtu.be", true) || url.contains("youtube-nocookie.com", true)

    fun extractYouTubeId(url: String): String? =
        Regex("(?:v=|youtu\\.be/|shorts/|live/)([A-Za-z0-9_-]{11})").find(url)?.groupValues?.get(1)

    fun quickDefaultOption(): MediaFormatOption {
        val h = SettingsStore.quickVideoHeight.value
        return MediaFormatOption("quick_$h", "${h}p", "MP4", "H.264", "Auto", false, h)
    }

    /** কোনো yt-dlp ছাড়াই YouTube প্লেলিস্ট পার্সার (0.4s) */
    suspend fun extractPlaylistEntries(context: Context, url: String): List<PlaylistEntryItem> = withContext(Dispatchers.IO) {
        val listId = Regex("[?&]list=([A-Za-z0-9_-]+)").find(url)?.groupValues?.get(1) ?: return@withContext emptyList()
        val http = DownloaderImpl.clientOrNull() ?: OkHttpClient()
        val reqBuilder = Request.Builder()
            .url("https://www.youtube.com/playlist?list=$listId&hl=en")
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36")
        DownloaderImpl.authHeadersOrEmpty().forEach { (k, v) -> reqBuilder.header(k, v) }

        val entries = linkedMapOf<String, String>()
        runCatching {
            http.newCall(reqBuilder.build()).execute().use { res ->
                val html = res.body?.string().orEmpty()
                val regex = Regex("\"playlistVideoRenderer\":\\{\"videoId\":\"([A-Za-z0-9_-]{11})\".*?\"title\":\\{\"runs\":\\[\\{\"text\":\"(.*?)\"\\}")
                regex.findAll(html).forEach { m ->
                    val id = m.groupValues[1]
                    val title = m.groupValues[2].replace("\\\"", "\"")
                    entries.putIfAbsent(id, title)
                }
            }
        }
        entries.map { (id, title) -> PlaylistEntryItem(title, "https://www.youtube.com/watch?v=$id") }
    }

    suspend fun extract(context: Context, rawUrl: String): ExtractedMedia = withContext(Dispatchers.IO) {
        val url = normalizeUrl(rawUrl)
        val key = SettingsStore.canonicalUrlKey(url)
        synchronized(memoryCache) { memoryCache[key] }?.let {
            DebugLog.log("Fetch", "Cache hit (0ms)")
            return@withContext it
        }

        val t0 = System.currentTimeMillis()
        val result: ExtractedMedia = when {
            isYouTube(url) -> {
                val ytId = extractYouTubeId(url)
                // ১) 0.3s InnerTube -> ২) 0.5s NewPipe -> ৩) 1.5s Hidden WebView Sniffer
                (if (ytId != null) extractWithInnerTube(ytId) else null)
                    ?: runCatching {
                        val np = extractWithNewPipe(url)
                        DebugLog.log("Fetch", "NewPipe OK in ${System.currentTimeMillis() - t0}ms")
                        np
                    }.getOrNull()
                    ?: run {
                        if (ytId != null) {
                            val sniffed = WebViewSniffer.sniffYouTube(context, ytId)
                            if (sniffed != null) {
                                return@run buildFromSniffedYouTube(sniffed)
                            }
                        }
                        throw IllegalStateException("Video load kora jayni. Settings > YT Login check korun.")
                    }
            }
            url.contains("tiktok.com", true) -> {
                extractTikTokFast(url) ?: extractWithGenericSniffer(context, url)
            }
            else -> {
                extractWithGenericSniffer(context, url)
            }
        }

        synchronized(memoryCache) { memoryCache[key] = result }
        result
    }

    private suspend fun extractWithGenericSniffer(context: Context, url: String): ExtractedMedia {
        val sniff = WebViewSniffer.sniffGenericPage(context, url)
            ?: throw IllegalStateException("Ei link theke kono video paoa jayni")

        val hdrs = buildMap {
            put("User-Agent", sniff.userAgent)
            put("Referer", url)
            if (sniff.cookiesHeader.isNotBlank()) put("Cookie", sniff.cookiesHeader)
        }
        val videos = sniff.mediaUrls.mapIndexed { idx, mediaUrl ->
            val isHls = mediaUrl.contains(".m3u8", true)
            MediaFormatOption(
                id = "gen_$idx",
                label = if (idx == 0) "Best HD" else "Stream #${idx + 1}",
                ext = if (isHls) "MP4" else "MP4",
                codec = if (isHls) "HLS" else "Direct",
                sizeText = "Auto",
                isAudioOnly = false,
                maxHeight = 1080,
                directUrl = mediaUrl,
                thumbnailUrl = sniff.thumbnailUrl,
                isMuxed = true,
                customHeaders = hdrs
            )
        }
        val firstVid = sniff.mediaUrls.first()
        val audios = listOf(
            MediaFormatOption("gen_mp3", "MP3 320k (Cover Art)", "MP3", "FFmpeg", "Auto", true, directUrl = firstVid, thumbnailUrl = sniff.thumbnailUrl, audioBitrateKbps = 320, customHeaders = hdrs),
            MediaFormatOption("gen_m4a", "M4A Audio (Cover Art)", "M4A", "FFmpeg", "Auto", true, directUrl = firstVid, thumbnailUrl = sniff.thumbnailUrl, customHeaders = hdrs)
        )
        return ExtractedMedia(sniff.title, "", sniff.thumbnailUrl, 0L, videos, audios)
    }

    fun buildFromSniffedYouTube(info: SniffedVideoInfo): ExtractedMedia {
        val hdrs = buildMap {
            put("User-Agent", info.webViewUserAgent)
            put("Origin", "https://www.youtube.com")
            put("Referer", "https://www.youtube.com/")
            if (info.cookiesHeader.isNotBlank()) put("Cookie", info.cookiesHeader)
        }

        val dur = info.durationSec
        val videos = mutableListOf<MediaFormatOption>()
        val rawAudios = mutableListOf<Triple<Int, String, Triple<String?, Long, String>>>()

        for (i in 0 until info.adaptiveJson.length()) {
            val f = info.adaptiveJson.optJSONObject(i) ?: continue
            val itag = f.optInt("itag")
            val mime = f.optString("mimeType")
            val sniffUrl = info.itagToUrl[itag] ?: f.optString("url").takeIf { it.startsWith("http") }
            if (mime.startsWith("audio/")) {
                val rawExt = mime.substringAfter("/").substringBefore(";").trim().uppercase()
                val cleanExt = if (rawExt == "WEBM") "OPUS" else if (rawExt == "MP4") "M4A" else rawExt
                val codec = simplifyCodec(mime.substringAfter("codecs=\"", "").substringBefore("\""))
                val kbps = ((f.optInt("averageBitrate").takeIf { it > 0 } ?: f.optInt("bitrate")) / 1000).coerceAtLeast(48)
                val bytes = f.optString("contentLength").toLongOrNull() ?: -1L
                rawAudios.add(Triple(kbps, cleanExt, Triple(sniffUrl, bytes, codec)))
            }
        }

        val bestM4aUrl = info.bestAudioM4aUrl ?: rawAudios.firstOrNull { it.second == "M4A" && it.third.first != null }?.third?.first
        val bestOpusUrl = info.bestAudioOpusUrl ?: rawAudios.firstOrNull { it.second == "OPUS" && it.third.first != null }?.third?.first
        val bestAnyAudioUrl = bestM4aUrl ?: bestOpusUrl
        val bestM4aBytes = rawAudios.firstOrNull { it.second == "M4A" }?.third?.second ?: -1L
        val bestOpusBytes = rawAudios.firstOrNull { it.second == "OPUS" }?.third?.second ?: -1L

        for (i in 0 until info.formatsJson.length()) {
            val f = info.formatsJson.optJSONObject(i) ?: continue
            val h = f.optInt("height")
            if (h <= 0) continue
            val itag = f.optInt("itag")
            val fUrl = info.itagToUrl[itag] ?: f.optString("url").takeIf { it.startsWith("http") }
            val fps = f.optInt("fps", 30)
            val fpsText = if (fps > 30) "$fps" else ""
            val mime = f.optString("mimeType")
            val ext = mime.substringAfter("/").substringBefore(";").trim().uppercase()
            val codec = simplifyCodec(mime.substringAfter("codecs=\"", "").substringBefore(","))
            val bytes = f.optString("contentLength").toLongOrNull() ?: -1L
            val kbps = f.optInt("bitrate") / 1000
            videos.add(MediaFormatOption("wv_mux_$itag", "${h}p$fpsText", ext, codec, formatSizeWithEst(bytes, estimateBytes(kbps, dur)), false, h, fUrl, directVideoBytes = bytes, thumbnailUrl = info.thumbnailUrl, isMuxed = true, customHeaders = hdrs))
        }

        for (i in 0 until info.adaptiveJson.length()) {
            val f = info.adaptiveJson.optJSONObject(i) ?: continue
            val mime = f.optString("mimeType")
            val h = f.optInt("height")
            if (!mime.startsWith("video/") || h <= 0) continue
            val itag = f.optInt("itag")
            val fUrl = info.itagToUrl[itag] ?: f.optString("url").takeIf { it.startsWith("http") }
            val fps = f.optInt("fps", 30)
            val fpsText = if (fps > 30) "$fps" else ""
            val rawExt = mime.substringAfter("/").substringBefore(";").trim().uppercase()
            val codec = simplifyCodec(mime.substringAfter("codecs=\"", "").substringBefore("\""))
            val audUrl = if (rawExt == "MP4") (bestM4aUrl ?: bestAnyAudioUrl) else (bestOpusUrl ?: bestAnyAudioUrl)
            val aBytes = if (rawExt == "MP4") bestM4aBytes else bestOpusBytes
            val vBytes = f.optString("contentLength").toLongOrNull() ?: -1L
            val exactTotal = if (vBytes > 0 && aBytes > 0) vBytes + aBytes else -1L
            val estV = if (vBytes > 0) vBytes else estimateBytes(f.optInt("bitrate") / 1000, dur)
            val estA = if (aBytes > 0) aBytes else estimateBytes(128, dur)
            val sizeStr = formatSizeWithEst(exactTotal, if (estV > 0 && estA > 0) estV + estA else -1L)

            videos.add(MediaFormatOption("wv_dash_${h}_${fpsText}_${rawExt}_$codec", "${h}p$fpsText", rawExt, codec, sizeStr, false, h, fUrl, audUrl, vBytes, aBytes, info.thumbnailUrl, customHeaders = hdrs))
            if (rawExt == "WEBM" && h >= 720) {
                videos.add(MediaFormatOption("wv_mkv_${h}_${fpsText}_$codec", "${h}p$fpsText", "MKV", codec, sizeStr, false, h, fUrl, audUrl, vBytes, aBytes, info.thumbnailUrl, customHeaders = hdrs))
            }
        }

        val audios = mutableListOf<MediaFormatOption>()
        audios.add(MediaFormatOption("mp3_320", "MP3 320k (Cover Art)", "MP3", "FFmpeg", formatEstOnly(320, dur), true, directUrl = bestAnyAudioUrl, directAudioBytes = bestM4aBytes, thumbnailUrl = info.thumbnailUrl, audioBitrateKbps = 320, customHeaders = hdrs))
        audios.add(MediaFormatOption("wv_m4a", "Best M4A (Cover Art)", "M4A", "AAC", formatSizeWithEst(bestM4aBytes, estimateBytes(128, dur)), true, directUrl = bestM4aUrl ?: bestAnyAudioUrl, directAudioBytes = bestM4aBytes, thumbnailUrl = info.thumbnailUrl, customHeaders = hdrs))
        audios.add(MediaFormatOption("mp3_192", "MP3 192k (Cover Art)", "MP3", "FFmpeg", formatEstOnly(192, dur), true, directUrl = bestAnyAudioUrl, directAudioBytes = bestM4aBytes, thumbnailUrl = info.thumbnailUrl, audioBitrateKbps = 192, customHeaders = hdrs))
        audios.add(MediaFormatOption("mp3_128", "MP3 128k (Cover Art)", "MP3", "FFmpeg", formatEstOnly(128, dur), true, directUrl = bestAnyAudioUrl, directAudioBytes = bestM4aBytes, thumbnailUrl = info.thumbnailUrl, audioBitrateKbps = 128, customHeaders = hdrs))
        audios.add(MediaFormatOption("wv_opus", "Best Opus", "OPUS", "Opus", formatSizeWithEst(bestOpusBytes, estimateBytes(160, dur)), true, directUrl = bestOpusUrl ?: bestAnyAudioUrl, directAudioBytes = bestOpusBytes, thumbnailUrl = info.thumbnailUrl, customHeaders = hdrs))
        audios.add(MediaFormatOption("flac_hq", "Lossless (Cover Art)", "FLAC", "FFmpeg", formatEstOnly(850, dur), true, directUrl = bestAnyAudioUrl, directAudioBytes = bestM4aBytes, thumbnailUrl = info.thumbnailUrl, customHeaders = hdrs))
        audios.add(MediaFormatOption("wav_hq", "PCM Studio", "WAV", "FFmpeg", formatEstOnly(1411, dur), true, directUrl = bestAnyAudioUrl, directAudioBytes = bestM4aBytes, thumbnailUrl = info.thumbnailUrl, customHeaders = hdrs))

        val sortedVideos = videos.distinctBy { "${it.label}_${it.ext}_${it.codec}" }
            .sortedWith(compareByDescending<MediaFormatOption> { it.maxHeight ?: 0 }.thenBy { it.ext }.thenBy { it.codec })

        return ExtractedMedia(info.title, info.uploader, info.thumbnailUrl, dur, sortedVideos.ifEmpty { defaultFallbackVideos() }, audios)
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
                        put("clientName", "VISIONOS"); put("clientVersion", "1.02")
                        put("deviceMake", "Apple"); put("deviceModel", "RealityDevice17,1")
                        put("osName", "visionOS"); put("osVersion", "26.5.23O471")
                        put("hl", "en"); put("gl", "US")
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
        val clientOrder = if (hasAuth) listOf("TVHTML5", "VISIONOS", "ANDROID") else listOf("VISIONOS", "ANDROID")

        for (clientName in clientOrder) {
            val tStart = System.currentTimeMillis()
            try {
                val visitorData = if (clientName == "VISIONOS") getOrFetchVisionOsVisitorData(http) else null
                val clientVer = when (clientName) { "TVHTML5" -> "4"; "VISIONOS" -> "1.02"; else -> "20.10.38" }
                val clientId = when (clientName) { "TVHTML5" -> "7"; "VISIONOS" -> "101"; else -> "3" }
                val ua = when (clientName) { "TVHTML5" -> TV_UA; "VISIONOS" -> VISIONOS_UA; else -> ANDROID_UA }
                val endpoint = if (clientName == "TVHTML5") "https://www.youtube.com/youtubei/v1/player?prettyPrint=false"
                else "https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false"

                val payload = JSONObject().apply {
                    put("videoId", videoId); put("racyCheckOk", true); put("contentCheckOk", true)
                    put("context", JSONObject().apply {
                        put("client", JSONObject().apply {
                            put("clientName", clientName); put("clientVersion", clientVer)
                            when (clientName) {
                                "TVHTML5" -> put("userAgent", TV_UA)
                                "VISIONOS" -> {
                                    put("deviceMake", "Apple"); put("deviceModel", "RealityDevice17,1")
                                    put("osName", "visionOS"); put("osVersion", "26.5.23O471"); put("userAgent", VISIONOS_UA)
                                }
                                else -> { put("osName", "Android"); put("osVersion", "11"); put("userAgent", ANDROID_UA) }
                            }
                            if (!visitorData.isNullOrBlank()) put("visitorData", visitorData)
                            put("hl", "en"); put("gl", "US")
                        })
                    })
                }.toString()

                val reqBuilder = Request.Builder().url(endpoint)
                    .post(payload.toRequestBody("application/json".toMediaType()))
                    .header("User-Agent", ua).header("Content-Type", "application/json")
                    .header("X-YouTube-Client-Name", clientId).header("X-YouTube-Client-Version", clientVer)

                if (clientName == "TVHTML5" && hasAuth) {
                    reqBuilder.header("Origin", "https://www.youtube.com").header("Referer", "https://www.youtube.com/tv")
                    authHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }
                }

                http.newCall(reqBuilder.build()).execute().use { res ->
                    if (!res.isSuccessful) { DebugLog.log("Fetch", "$clientName HTTP ${res.code}"); return@use }
                    val root = JSONObject(res.body?.string().orEmpty())
                    val status = root.optJSONObject("playabilityStatus")?.optString("status")
                    if (status != "OK") { DebugLog.log("Fetch", "$clientName status=$status"); return@use }

                    val details = root.optJSONObject("videoDetails") ?: return@use
                    val streaming = root.optJSONObject("streamingData") ?: return@use
                    val title = details.optString("title", "Video")
                    val author = details.optString("author", "")
                    val dur = details.optString("lengthSeconds").toLongOrNull() ?: 0L
                    val thumbs = details.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                    val thumb = if (thumbs != null && thumbs.length() > 0) thumbs.getJSONObject(thumbs.length() - 1).optString("url")
                    else "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"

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
                            val fUrl = f.optString("url"); val h = f.optInt("height")
                            if (fUrl.isBlank() || h <= 0) continue
                            val fps = f.optInt("fps", 30); val fpsText = if (fps > 30) "$fps" else ""
                            val mime = f.optString("mimeType")
                            val ext = mime.substringAfter("/").substringBefore(";").trim().uppercase()
                            val codec = simplifyCodec(mime.substringAfter("codecs=\"", "").substringBefore(","))
                            val bytes = f.optString("contentLength").toLongOrNull() ?: -1L
                            videos.add(MediaFormatOption("it_mux_${f.optInt("itag")}", "${h}p$fpsText", ext, codec, formatSizeWithEst(bytes, estimateBytes(f.optInt("bitrate") / 1000, dur)), false, h, fUrl, directVideoBytes = bytes, thumbnailUrl = thumb, isMuxed = true))
                        }
                    }

                    if (adaptArr != null && bestAnyAudio != null) {
                        for (i in 0 until adaptArr.length()) {
                            val f = adaptArr.getJSONObject(i)
                            val fUrl = f.optString("url"); val mime = f.optString("mimeType"); val h = f.optInt("height")
                            if (fUrl.isBlank() || !mime.startsWith("video/") || h <= 0) continue
                            val fps = f.optInt("fps", 30); val fpsText = if (fps > 30) "$fps" else ""
                            val rawExt = mime.substringAfter("/").substringBefore(";").trim().uppercase()
                            val codec = simplifyCodec(mime.substringAfter("codecs=\"", "").substringBefore("\""))
                            val matchedAud = if (rawExt == "MP4") (bestM4a ?: bestAnyAudio) else bestAnyAudio
                            val vBytes = f.optString("contentLength").toLongOrNull() ?: -1L; val aBytes = matchedAud.third.second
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

                    if (videos.isEmpty()) { DebugLog.log("Fetch", "$clientName cipher-only"); return@use }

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
            val vBytes = vs.itagItem?.contentLength ?: -1L; val aBytes = matchedAudio?.itagItem?.contentLength ?: -1L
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
