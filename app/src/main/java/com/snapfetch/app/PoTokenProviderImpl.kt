package com.snapfetch.app

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.services.youtube.InnertubeClientRequestInfo
import org.schabi.newpipe.extractor.services.youtube.PoTokenProvider
import org.schabi.newpipe.extractor.services.youtube.PoTokenResult
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object PoTokenProviderImpl : PoTokenProvider {

    private lateinit var appContext: Context
    private val lock = Any()
    private var visitorData: String? = null
    private var streamingPot: String? = null
    private var generator: WebViewPoTokenGenerator? = null
    private var webViewBroken = false

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun warmUp() {
        if (!::appContext.isInitialized || webViewBroken) return
        runCatching { ensureGeneratorReady() }
    }

    override fun getWebClientPoToken(videoId: String): PoTokenResult? {
        if (!::appContext.isInitialized || webViewBroken) return null
        return try {
            val (gen, vData, sPot) = ensureGeneratorReady()
            val playerPot = try {
                gen.generatePoToken(videoId)
            } catch (_: Throwable) {
                val (gen2, vData2, sPot2) = ensureGeneratorReady(forceRecreate = true)
                return PoTokenResult(vData2, gen2.generatePoToken(videoId), sPot2)
            }
            PoTokenResult(vData, playerPot, sPot)
        } catch (_: Throwable) {
            null
        }
    }

    private fun ensureGeneratorReady(forceRecreate: Boolean = false): Triple<WebViewPoTokenGenerator, String, String> {
        synchronized(lock) {
            val expired = generator?.isExpired() ?: true
            if (generator == null || forceRecreate || expired) {
                val clientReqInfo = InnertubeClientRequestInfo.ofWebClient()
                clientReqInfo.clientInfo.clientVersion = YoutubeParsingHelper.getClientVersion()
                val vData = YoutubeParsingHelper.getVisitorDataFromInnertube(
                    clientReqInfo,
                    NewPipe.getPreferredLocalization(),
                    NewPipe.getPreferredContentCountry(),
                    YoutubeParsingHelper.getYouTubeHeaders(),
                    YoutubeParsingHelper.YOUTUBEI_V1_URL,
                    null,
                    false
                )

                generator?.let { old -> Handler(Looper.getMainLooper()).post { old.close() } }
                val newGen = WebViewPoTokenGenerator.create(appContext)
                val sPot = newGen.generatePoToken(vData)

                generator = newGen
                visitorData = vData
                streamingPot = sPot
            }
            return Triple(generator!!, visitorData!!, streamingPot!!)
        }
    }

    fun markBroken() {
        webViewBroken = true
    }
}

@SuppressLint("SetJavaScriptEnabled")
private class WebViewPoTokenGenerator private constructor(
    private val context: Context,
    private val initFuture: CompletableFuture<WebViewPoTokenGenerator>
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val pendingTokens = ConcurrentHashMap<String, CompletableFuture<String>>()
    private lateinit var webView: WebView
    @Volatile
    private var expiresAtEpochSec: Long = 0L

    private fun start() {
        mainHandler.post {
            try {
                webView = WebView(context).apply {
                    settings.javaScriptEnabled = true
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        settings.safeBrowsingEnabled = false
                    }
                    settings.userAgentString = USER_AGENT
                    settings.blockNetworkLoads = true
                    addJavascriptInterface(this@WebViewPoTokenGenerator, JS_NAME)
                    webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                            if (m.message().contains("Uncaught") && m.message().contains("SyntaxError")) {
                                PoTokenProviderImpl.markBroken()
                                initFuture.completeExceptionally(IllegalStateException(m.message()))
                            }
                            return super.onConsoleMessage(m)
                        }
                    }
                }
                val html = context.assets.open("po_token.html").bufferedReader().use { it.readText() }
                webView.loadDataWithBaseURL(
                    "https://www.youtube.com",
                    html.replaceFirst("</script>", "\n$JS_NAME.downloadAndRunBotguard()</script>"),
                    "text/html",
                    "utf-8",
                    null
                )
            } catch (t: Throwable) {
                initFuture.completeExceptionally(t)
            }
        }
    }

    @JavascriptInterface
    fun downloadAndRunBotguard() {
        bgExecutor.execute {
            try {
                val rawChallenge = postBotguard(
                    "https://www.youtube.com/api/jnn/v1/Create",
                    """[ "$REQUEST_KEY" ]"""
                )
                val challengeJson = parseChallengeData(rawChallenge)
                mainHandler.post {
                    webView.evaluateJavascript(
                        """
                        try {
                            var data = $challengeJson;
                            runBotGuard(data).then(function(result) {
                                this.webPoSignalOutput = result.webPoSignalOutput;
                                $JS_NAME.onRunBotguardResult(result.botguardResponse);
                            }, function(err) {
                                $JS_NAME.onJsInitError(String(err));
                            });
                        } catch(e) {
                            $JS_NAME.onJsInitError(String(e));
                        }
                        """.trimIndent(),
                        null
                    )
                }
            } catch (t: Throwable) {
                initFuture.completeExceptionally(t)
            }
        }
    }

    @JavascriptInterface
    fun onJsInitError(error: String) {
        initFuture.completeExceptionally(IllegalStateException(error))
    }

    @JavascriptInterface
    fun onRunBotguardResult(botguardResponse: String) {
        bgExecutor.execute {
            try {
                val rawIt = postBotguard(
                    "https://www.youtube.com/api/jnn/v1/GenerateIT",
                    """[ "$REQUEST_KEY", "$botguardResponse" ]"""
                )
                val arr = JSONArray(rawIt)
                val itU8 = bytesToJsU8(decodeYtBase64(arr.getString(0)))
                val ttlSec = arr.getLong(1)
                expiresAtEpochSec = (System.currentTimeMillis() / 1000L) + ttlSec - 600L

                mainHandler.post {
                    webView.evaluateJavascript("this.integrityToken = $itU8;") {
                        initFuture.complete(this)
                    }
                }
            } catch (t: Throwable) {
                initFuture.completeExceptionally(t)
            }
        }
    }

    fun generatePoToken(identifier: String): String {
        val future = CompletableFuture<String>()
        pendingTokens[identifier] = future
        val u8Id = bytesToJsU8(identifier.toByteArray())
        val escapedId = JSONObject.quote(identifier)
        mainHandler.post {
            webView.evaluateJavascript(
                """
                try {
                    var id = $escapedId;
                    var u8Id = $u8Id;
                    var potU8 = obtainPoToken(webPoSignalOutput, integrityToken, u8Id);
                    var str = "";
                    for (var i = 0; i < potU8.length; i++) {
                        if (i !== 0) str += ",";
                        str += potU8[i];
                    }
                    $JS_NAME.onObtainPoTokenResult(id, str);
                } catch(e) {
                    $JS_NAME.onObtainPoTokenError($escapedId, String(e));
                }
                """.trimIndent(),
                null
            )
        }
        return future.get(12, TimeUnit.SECONDS)
    }

    @JavascriptInterface
    fun onObtainPoTokenError(identifier: String, error: String) {
        pendingTokens.remove(identifier)?.completeExceptionally(IllegalStateException(error))
    }

    @JavascriptInterface
    fun onObtainPoTokenResult(identifier: String, poTokenU8: String) {
        try {
            val bytes = poTokenU8.split(",").map { it.trim().toInt().toByte() }.toByteArray()
            val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)
                .replace("+", "-")
                .replace("/", "_")
            pendingTokens.remove(identifier)?.complete(encoded)
        } catch (t: Throwable) {
            pendingTokens.remove(identifier)?.completeExceptionally(t)
        }
    }

    fun isExpired(): Boolean = (System.currentTimeMillis() / 1000L) >= expiresAtEpochSec

    fun close() {
        runCatching {
            webView.clearHistory()
            webView.loadUrl("about:blank")
            webView.onPause()
            webView.removeAllViews()
            webView.destroy()
        }
        bgExecutor.shutdownNow()
    }

    private fun postBotguard(url: String, bodyStr: String): String {
        val client = DownloaderImpl.clientOrNull() ?: OkHttpClient()
        val req = Request.Builder()
            .url(url)
            .post(bodyStr.toRequestBody("application/json+protobuf".toMediaType()))
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .header("x-goog-api-key", GOOGLE_API_KEY)
            .header("x-user-agent", "grpc-web-javascript/0.1")
            .build()
        client.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IllegalStateException("BotGuard HTTP ${res.code}")
            return res.body?.string().orEmpty()
        }
    }

    private fun parseChallengeData(raw: String): String {
        val scrambled = JSONArray(raw)
        val challengeData = if (scrambled.length() > 1 && scrambled.opt(1) is String) {
            val decoded = decodeYtBase64(scrambled.getString(1)).map { (it + 97).toByte() }.toByteArray().decodeToString()
            JSONArray(decoded)
        } else {
            scrambled.getJSONArray(1)
        }
        val arr1 = challengeData.optJSONArray(1)
        var safeScript = ""
        if (arr1 != null) {
            for (i in 0 until arr1.length()) {
                val item = arr1.opt(i)
                if (item is String) {
                    safeScript = item
                    break
                }
            }
        }
        return JSONObject().apply {
            put("messageId", challengeData.getString(0))
            put("interpreterJavascript", JSONObject().apply {
                put("privateDoNotAccessOrElseSafeScriptWrappedValue", safeScript)
            })
            put("interpreterHash", challengeData.getString(3))
            put("program", challengeData.getString(4))
            put("globalName", challengeData.getString(5))
            put("clientExperimentsStateBlob", challengeData.optString(7))
        }.toString()
    }

    private fun decodeYtBase64(b64: String): ByteArray {
        val mod = b64.replace('-', '+').replace('_', '/').replace('.', '=')
        return Base64.decode(mod, Base64.DEFAULT)
    }

    private fun bytesToJsU8(bytes: ByteArray): String {
        return "new Uint8Array([" + bytes.joinToString(",") { it.toUByte().toString() } + "])"
    }

    companion object {
        private const val GOOGLE_API_KEY = "AIzaSyDyT5W0Jh49F30Pqqtyfdf7pDLFKLJoAnw"
        private const val REQUEST_KEY = "O43z0dpjhgX20SCx4KAo"
        private const val JS_NAME = "PoTokenWebView"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        fun create(context: Context): WebViewPoTokenGenerator {
            val future = CompletableFuture<WebViewPoTokenGenerator>()
            val gen = WebViewPoTokenGenerator(context, future)
            gen.start()
            return future.get(15, TimeUnit.SECONDS)
        }
    }
}
