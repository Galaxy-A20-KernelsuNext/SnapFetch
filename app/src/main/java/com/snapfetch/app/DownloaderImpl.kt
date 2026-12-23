package com.snapfetch.app

import android.content.Context
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.dnsoverhttps.DnsOverHttps
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import java.io.File
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class DownloaderImpl private constructor(private val appContext: Context) : Downloader() {

    val sharedClient: OkHttpClient = run {
        val bootstrap = OkHttpClient.Builder()
            .connectionPool(ConnectionPool(8, 3, TimeUnit.MINUTES))
            .readTimeout(25, TimeUnit.SECONDS)
            .connectTimeout(10, TimeUnit.SECONDS)
            .build()

        val doh = runCatching {
            DnsOverHttps.Builder()
                .client(bootstrap)
                .url("https://1.1.1.1/dns-query".toHttpUrl())
                .bootstrapDnsHosts(
                    InetAddress.getByName("1.1.1.1"),
                    InetAddress.getByName("1.0.0.1")
                )
                .includeIPv6(false)
                .build()
        }.getOrNull()

        val hybridDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                return try {
                    Dns.SYSTEM.lookup(hostname).filter { it.address.size == 4 }
                        .ifEmpty { Dns.SYSTEM.lookup(hostname) }
                } catch (_: Exception) {
                    doh?.lookup(hostname) ?: throw java.net.UnknownHostException(hostname)
                }
            }
        }

        bootstrap.newBuilder().dns(hybridDns).build()
    }

    fun readCookieMap(): Map<String, String> {
        val file = File(appContext.filesDir, "yt_cookies.txt")
        if (!file.exists() || file.length() < 20L) return emptyMap()
        val map = linkedMapOf<String, String>()
        runCatching {
            file.forEachLine { line ->
                if (line.isNotBlank() && !line.startsWith("#")) {
                    val cols = line.split("\t")
                    if (cols.size >= 7 && cols[5].isNotBlank()) {
                        map[cols[5]] = cols[6]
                    }
                }
            }
        }
        return map
    }

    fun buildYouTubeAuthHeaders(): Map<String, String> {
        val cookies = readCookieMap()
        if (cookies.isEmpty()) return emptyMap()
        val cookieHeader = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        val origin = "https://www.youtube.com"
        val ts = System.currentTimeMillis() / 1000L
        val authParts = mutableListOf<String>()

        fun addScheme(scheme: String, key: String) {
            val sid = cookies[key] ?: return
            val hex = MessageDigest.getInstance("SHA-1")
                .digest("$ts $sid $origin".toByteArray())
                .joinToString("") { "%02x".format(it) }
            authParts.add("$scheme ${ts}_$hex")
        }
        addScheme("SAPISIDHASH", "SAPISID")
        addScheme("SAPISID1PHASH", "__Secure-1PAPISID")
        addScheme("SAPISID3PHASH", "__Secure-3PAPISID")

        val out = linkedMapOf("Cookie" to cookieHeader)
        if (authParts.isNotEmpty()) {
            out["Authorization"] = authParts.joinToString(" ")
            out["X-Origin"] = origin
        }
        return out
    }

    override fun execute(request: Request): Response {
        val url = request.url()
        val builder = okhttp3.Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0")

        request.headers().forEach { (key, values) ->
            if (values.isNotEmpty()) {
                builder.header(key, values.first())
                for (i in 1 until values.size) builder.addHeader(key, values[i])
            }
        }

        if (url.contains("youtube.com", true) || url.contains("youtubei.googleapis.com", true)) {
            buildYouTubeAuthHeaders().forEach { (k, v) -> builder.header(k, v) }
        }

        val body = request.dataToSend()?.toRequestBody()
        when (request.httpMethod().uppercase()) {
            "POST" -> builder.post(body ?: ByteArray(0).toRequestBody())
            "HEAD" -> builder.head()
            else -> builder.get()
        }

        sharedClient.newCall(builder.build()).execute().use { res ->
            if (res.code == 429) throw ReCaptchaException("reCaptcha Challenge requested", url)
            val resBody = res.body?.string().orEmpty()
            return Response(res.code, res.message, res.headers.toMultimap(), resBody, res.request.url.toString())
        }
    }

    companion object {
        @Volatile private var instance: DownloaderImpl? = null

        fun init(context: Context): DownloaderImpl =
            instance ?: synchronized(this) {
                instance ?: DownloaderImpl(context.applicationContext).also { instance = it }
            }

        fun clientOrNull(): OkHttpClient? = instance?.sharedClient
        fun authHeadersOrEmpty(): Map<String, String> = instance?.buildYouTubeAuthHeaders().orEmpty()
    }
}
