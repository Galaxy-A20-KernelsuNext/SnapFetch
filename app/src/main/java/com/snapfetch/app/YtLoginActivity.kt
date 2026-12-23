package com.snapfetch.app

import android.annotation.SuppressLint
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import java.io.File

class YtLoginActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            SnapFetchTheme {
                YtLoginScreen(
                    onLogoutClick = {
                        CookieManager.getInstance().removeAllCookies(null)
                        CookieManager.getInstance().flush()
                        File(filesDir, "yt_cookies.txt").delete()
                        Toast.makeText(this, "Logged out & cookies cleared", Toast.LENGTH_SHORT).show()
                        finish()
                    },
                    onSaveClick = {
                        if (saveCookies()) finish()
                    }
                )
            }
        }
    }

    private fun saveCookies(): Boolean {
        val cm = CookieManager.getInstance()
        cm.flush()
        val merged = linkedMapOf<String, String>()
        listOf("https://www.youtube.com", "https://m.youtube.com", "https://youtube.com").forEach { domain ->
            cm.getCookie(domain).orEmpty().split(";").forEach { part ->
                val kv = part.trim().split("=", limit = 2)
                if (kv.size == 2 && kv[0].isNotBlank()) {
                    merged[kv[0].trim()] = kv[1].trim()
                }
            }
        }

        if (merged.isEmpty() || (!merged.containsKey("SAPISID") && !merged.containsKey("__Secure-3PAPISID") && !merged.containsKey("LOGIN_INFO"))) {
            Toast.makeText(this, "Age YouTube-e sign in complete korun, tarpor Save din!", Toast.LENGTH_LONG).show()
            return false
        }

        val expiry = (System.currentTimeMillis() / 1000L) + 31536000L
        val sb = StringBuilder("# Netscape HTTP Cookie File\n")
        merged.forEach { (k, v) ->
            sb.append(".youtube.com\tTRUE\t/\tTRUE\t$expiry\t$k\t$v\n")
        }
        File(filesDir, "yt_cookies.txt").writeText(sb.toString())
        DebugLog.log("Auth", "Saved ${merged.size} YT cookies (SAPISID=${merged.containsKey("SAPISID")})")
        Toast.makeText(this, "YouTube Login Saved ✓", Toast.LENGTH_SHORT).show()
        return true
    }
}

@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun YtLoginScreen(onLogoutClick: () -> Unit, onSaveClick: () -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("YouTube Login") },
                actions = {
                    TextButton(onClick = onLogoutClick) { Text("Clear") }
                    TextButton(onClick = onSaveClick) { Text("Save & Done") }
                }
            )
        }
    ) { pad ->
        AndroidView(
            modifier = Modifier.padding(pad).fillMaxSize(),
            factory = { ctx ->
                WebView(ctx).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    webViewClient = WebViewClient()
                    loadUrl("https://accounts.google.com/ServiceLogin?service=youtube&continue=https://m.youtube.com/")
                }
            }
        )
    }
}
