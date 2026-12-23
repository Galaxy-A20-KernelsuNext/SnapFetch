package com.snapfetch.app

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap

data class SniffedVideoInfo(
    val title: String,
    val uploader: String,
    val thumbnailUrl: String,
    val durationSec: Long,
    val formatsJson: JSONArray,
    val adaptiveJson: JSONArray,
    val itagToUrl: Map<Int, String>,
    val bestAudioM4aUrl: String?,
    val bestAudioOpusUrl: String?,
    val fallbackVideoUrl: String?,
    val webViewUserAgent: String,
    val cookiesHeader: String
)

data class GenericSniffItem(
    val title: String,
    val thumbnailUrl: String,
    val mediaUrls: List<String>,
    val userAgent: String,
    val cookiesHeader: String
)

object WebViewSniffer {

    private const val DESKTOP_CHROME_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessionCache = ConcurrentHashMap<String, SniffedVideoInfo>()

    fun getCachedYouTube(videoId: String): SniffedVideoInfo? = sessionCache[videoId]

    fun cleanVideoplaybackUrl(raw: String): String {
        val base = raw.substringBefore("?")
        val query = raw.substringAfter("?", "")
        if (query.isBlank()) return raw
        val stripKeys = setOf("ump", "srfvp", "range", "rn", "rbuf", "alr")
        val kept = query.split("&").filter { param ->
            val key = param.substringBefore("=").lowercase()
            key.isNotBlank() && !stripKeys.contains(key)
        }
        return "$base?${kept.joinToString("&")}"
    }

    private fun qualityTagForHeight(height: Int): String = when {
        height >= 2160 -> "highres"
        height >= 1440 -> "hd1440"
        height >= 1080 -> "hd1080"
        height >= 720 -> "hd720"
        height >= 480 -> "large"
        height >= 360 -> "medium"
        height >= 240 -> "small"
        else -> "tiny"
    }

    private fun shouldBlockResource(url: String): Boolean {
        val lower = url.lowercase()
        if (lower.contains("googlevideo.com/videoplayback")) return false
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") ||
            lower.endsWith(".webp") || lower.endsWith(".gif") || lower.endsWith(".woff") ||
            lower.endsWith(".woff2") || lower.endsWith(".ttf") ||
            lower.contains("doubleclick.net") || lower.contains("googleadservices.com") ||
            lower.contains("youtube.com/api/stats/") || lower.contains("youtube.com/ptracking")
    }

    private fun emptyResponse() = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun sniffYouTube(
        context: Context,
        videoId: String,
        targetHeight: Int? = null
    ): SniffedVideoInfo? = withContext(Dispatchers.Main) {
        val cached = sessionCache[videoId]
        if (cached != null && (targetHeight == null || findItagForHeight(cached, targetHeight) != null)) {
            return@withContext cached
        }

        val t0 = System.currentTimeMillis()
        val deferred = CompletableDeferred<SniffedVideoInfo?>()
        val itagMap = ConcurrentHashMap<Int, String>()
        var bestM4a: String? = null
        var bestOpus: String? = null
        var lastVideoUrl: String? = null
        var playerJson: JSONObject? = null
        var webView: WebView? = null
        var qualitySwitched = false

        try {
            val wv = WebView(context.applicationContext).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.userAgentString = DESKTOP_CHROME_UA
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    settings.safeBrowsingEnabled = false
                }
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                layout(0, 0, 1920, 1080)
            }
            webView = wv

            wv.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val u = request?.url?.toString() ?: return null
                    if (shouldBlockResource(u)) return emptyResponse()

                    if (u.contains("googlevideo.com/videoplayback", true) && !u.contains("sabr=1", true)) {
                        val parsed = runCatching { Uri.parse(u) }.getOrNull()
                        val itag = parsed?.getQueryParameter("itag")?.toIntOrNull()
                        val mime = parsed?.getQueryParameter("mime").orEmpty()
                        val clean = cleanVideoplaybackUrl(u)
                        if (itag != null) itagMap[itag] = clean
                        if (mime.contains("audio/mp4", true) || itag in listOf(139, 140, 141)) {
                            bestM4a = clean
                        } else if (mime.contains("audio/webm", true) || itag in listOf(249, 250, 251)) {
                            bestOpus = clean
                        } else if (mime.contains("video/", true)) {
                            lastVideoUrl = clean
                        }
                    }
                    return null
                }
            }

            wv.loadUrl("https://www.youtube.com/watch?v=$videoId&hl=en")

            // Poll JS every 300ms for player metadata + trigger playback & target quality
            val poller = launch {
                val targetTag = targetHeight?.let { qualityTagForHeight(it) }
                repeat(28) { step ->
                    delay(300)
                    if (deferred.isCompleted) return@launch

                    val jsCode = """
                        (function() {
                            var v = document.querySelector('video');
                            if (v) { v.muted = true; if (v.paused) v.play().catch(function(){}); }
                            var skip = document.querySelector('.ytp-ad-skip-button, .ytp-skip-ad-button');
                            if (skip) skip.click();
                            var mp = document.getElementById('movie_player');
                            if (mp && !window.__sf_qset && '${targetTag.orEmpty()}' !== '') {
                                if (mp.setPlaybackQualityRange) {
                                    mp.setPlaybackQualityRange('${targetTag.orEmpty()}', '${targetTag.orEmpty()}');
                                }
                                if (mp.setPlaybackQuality) mp.setPlaybackQuality('${targetTag.orEmpty()}');
                                window.__sf_qset = true;
                                if (v) v.currentTime = 1;
                            }
                            var pr = (mp && mp.getPlayerResponse) ? mp.getPlayerResponse() : window.ytInitialPlayerResponse;
                            if (!pr || !pr.videoDetails) return '';
                            return JSON.stringify({
                                title: pr.videoDetails.title || 'Video',
                                author: pr.videoDetails.author || '',
                                duration: pr.videoDetails.lengthSeconds || '0',
                                thumbnails: (pr.videoDetails.thumbnail && pr.videoDetails.thumbnail.thumbnails) ? pr.videoDetails.thumbnail.thumbnails : [],
                                formats: pr.streamingData ? (pr.streamingData.formats || []) : [],
                                adaptiveFormats: pr.streamingData ? (pr.streamingData.adaptiveFormats || []) : []
                            });
                        })();
                    """.trimIndent()

                    wv.evaluateJavascript(jsCode) { raw ->
                        val cleanedJson = raw?.removePrefix("\"")?.removeSuffix("\"")
                            ?.replace("\\\"", "\"")?.replace("\\\\", "\\")
                        if (!cleanedJson.isNullOrBlank() && cleanedJson != "null" && cleanedJson.startsWith("{")) {
                            runCatching { playerJson = JSONObject(cleanedJson) }
                        }
                    }

                    val pJson = playerJson
                    val hasAudio = bestM4a != null || bestOpus != null
                    if (pJson != null && hasAudio) {
                        val hasTargetVideo = if (targetHeight == null) {
                            lastVideoUrl != null || step >= 4
                        } else {
                            val built = buildSniffResult(pJson, itagMap, bestM4a, bestOpus, lastVideoUrl, videoId)
                            findItagForHeight(built, targetHeight) != null || step >= 18
                        }
                        if (hasTargetVideo) {
                            val built = buildSniffResult(pJson, itagMap, bestM4a, bestOpus, lastVideoUrl, videoId)
                            sessionCache[videoId] = built
                            DebugLog.log("WebView", "YouTube OK in ${System.currentTimeMillis() - t0}ms (itags=${itagMap.keys})")
                            deferred.complete(built)
                            return@launch
                        }
                    }
                    qualitySwitched = true
                }
                val finalP = playerJson
                if (finalP != null) {
                    val built = buildSniffResult(finalP, itagMap, bestM4a, bestOpus, lastVideoUrl, videoId)
                    sessionCache[videoId] = built
                    deferred.complete(built)
                } else {
                    deferred.complete(null)
                }
            }

            withTimeoutOrNull(9500L) { deferred.await() }?.also { poller.cancel() }
        } catch (e: Exception) {
            DebugLog.log("WebView", "YT sniff err: ${e.message?.take(45)}")
            null
        } finally {
            mainHandler.post {
                runCatching {
                    webView?.stopLoading()
                    webView?.loadUrl("about:blank")
                    webView?.destroy()
                }
            }
        }
    }

    private fun buildSniffResult(
        pJson: JSONObject,
        itagMap: Map<Int, String>,
        bestM4a: String?,
        bestOpus: String?,
        lastVideoUrl: String?,
        videoId: String
    ): SniffedVideoInfo {
        val thumbs = pJson.optJSONArray("thumbnails")
        val thumb = if (thumbs != null && thumbs.length() > 0) {
            thumbs.getJSONObject(thumbs.length() - 1).optString("url")
        } else "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        val cookies = CookieManager.getInstance().getCookie("https://www.youtube.com").orEmpty()
        return SniffedVideoInfo(
            title = pJson.optString("title", "Video"),
            uploader = pJson.optString("author", ""),
            thumbnailUrl = thumb,
            durationSec = pJson.optString("duration").toLongOrNull() ?: 0L,
            formatsJson = pJson.optJSONArray("formats") ?: JSONArray(),
            adaptiveJson = pJson.optJSONArray("adaptiveFormats") ?: JSONArray(),
            itagToUrl = HashMap(itagMap),
            bestAudioM4aUrl = bestM4a,
            bestAudioOpusUrl = bestOpus,
            fallbackVideoUrl = lastVideoUrl,
            webViewUserAgent = DESKTOP_CHROME_UA,
            cookiesHeader = cookies
        )
    }

    fun findItagForHeight(info: SniffedVideoInfo, height: Int): String? {
        for (arr in listOf(info.adaptiveJson, info.formatsJson)) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optInt("height") == height && obj.optString("mimeType").startsWith("video/")) {
                    val itag = obj.optInt("itag")
                    info.itagToUrl[itag]?.let { return it }
                }
            }
        }
        return null
    }

    /** Facebook, Instagram, X, Vimeo সহ যেকোনো সাইটের ভিডিও ধরার ইউনিভার্সাল WebView Sniffer */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun sniffGenericPage(context: Context, pageUrl: String): GenericSniffItem? = withContext(Dispatchers.Main) {
        val t0 = System.currentTimeMillis()
        val deferred = CompletableDeferred<GenericSniffItem?>()
        val foundUrls = linkedSetOf<String>()
        var pageTitle = "Media"
        var pageThumb = ""
        var webView: WebView? = null

        try {
            val wv = WebView(context.applicationContext).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.userAgentString = DESKTOP_CHROME_UA
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                layout(0, 0, 1280, 720)
            }
            webView = wv

            wv.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val u = request?.url?.toString() ?: return null
                    val lower = u.lowercase()
                    if (lower.endsWith(".jpg") || lower.endsWith(".png") || lower.endsWith(".webp") || lower.endsWith(".woff2")) {
                        return emptyResponse()
                    }
                    if (lower.contains(".mp4") || lower.contains(".m3u8") ||
                        lower.contains("fbcdn.net/v/") || lower.contains("cdninstagram.com/v/") ||
                        lower.contains("video.twimg.com/")
                    ) {
                        if (!lower.contains("bytestart=") || !lower.contains("byteend=")) {
                            synchronized(foundUrls) { foundUrls.add(u) }
                        } else {
                            val clean = cleanVideoplaybackUrl(u.replace(Regex("&?byte(?:start|end)=[^&]*"), ""))
                            synchronized(foundUrls) { foundUrls.add(clean) }
                        }
                    }
                    return null
                }
            }

            wv.loadUrl(pageUrl)

            val poller = launch {
                repeat(24) {
                    delay(350)
                    if (deferred.isCompleted) return@launch
                    val js = """
                        (function() {
                            var vids = [];
                            document.querySelectorAll('video, video source').forEach(function(el) {
                                if (el.src && el.src.indexOf('http') === 0) vids.push(el.src);
                            });
                            var ogVid = document.querySelector('meta[property="og:video"], meta[property="og:video:secure_url"]');
                            if (ogVid && ogVid.content) vids.push(ogVid.content);
                            var ogImg = document.querySelector('meta[property="og:image"]');
                            return JSON.stringify({
                                title: document.title || 'Video',
                                thumb: ogImg ? ogImg.content : '',
                                vids: vids
                            });
                        })();
                    """.trimIndent()
                    wv.evaluateJavascript(js) { raw ->
                        val cleaned = raw?.removePrefix("\"")?.removeSuffix("\"")
                            ?.replace("\\\"", "\"")?.replace("\\\\", "\\")
                        if (!cleaned.isNullOrBlank() && cleaned.startsWith("{")) {
                            runCatching {
                                val obj = JSONObject(cleaned)
                                pageTitle = obj.optString("title", "Video").ifBlank { "Video" }
                                pageThumb = obj.optString("thumb", "")
                                val arr = obj.optJSONArray("vids")
                                if (arr != null) {
                                    synchronized(foundUrls) {
                                        for (i in 0 until arr.length()) {
                                            val u = arr.optString(i)
                                            if (u.startsWith("http")) foundUrls.add(u)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    val snapshot = synchronized(foundUrls) { foundUrls.toList() }
                    if (snapshot.isNotEmpty() && it >= 3) {
                        val cookies = CookieManager.getInstance().getCookie(pageUrl).orEmpty()
                        DebugLog.log("WebView", "Generic OK in ${System.currentTimeMillis() - t0}ms (${snapshot.size} urls)")
                        deferred.complete(GenericSniffItem(pageTitle, pageThumb, snapshot, DESKTOP_CHROME_UA, cookies))
                        return@launch
                    }
                }
                val snapshot = synchronized(foundUrls) { foundUrls.toList() }
                if (snapshot.isNotEmpty()) {
                    val cookies = CookieManager.getInstance().getCookie(pageUrl).orEmpty()
                    deferred.complete(GenericSniffItem(pageTitle, pageThumb, snapshot, DESKTOP_CHROME_UA, cookies))
                } else deferred.complete(null)
            }

            withTimeoutOrNull(9000L) { deferred.await() }?.also { poller.cancel() }
        } catch (e: Exception) {
            DebugLog.log("WebView", "Generic err: ${e.message?.take(45)}")
            null
        } finally {
            mainHandler.post {
                runCatching {
                    webView?.stopLoading()
                    webView?.loadUrl("about:blank")
                    webView?.destroy()
                }
            }
        }
    }
}
