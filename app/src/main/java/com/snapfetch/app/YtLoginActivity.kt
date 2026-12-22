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
            MaterialTheme {
                YtLoginScreen(
                    onSaveClick = {
                        saveCookies()
                        finish()
                    }
                )
            }
        }
    }

    private fun saveCookies() {
        val cm = CookieManager.getInstance()
        cm.flush()
        val raw = cm.getCookie("https://www.youtube.com").orEmpty()
        if (raw.isBlank()) {
            Toast.makeText(this, "No cookies found yet", Toast.LENGTH_SHORT).show()
            return
        }
        val expiry = (System.currentTimeMillis() / 1000L) + 31536000L
        val sb = StringBuilder("# Netscape HTTP Cookie File\n")
        raw.split(";").forEach { part ->
            val kv = part.trim().split("=", limit = 2)
            if (kv.size == 2 && kv[0].isNotBlank()) {
                sb.append(".youtube.com\tTRUE\t/\tTRUE\t$expiry\t${kv[0].trim()}\t${kv[1].trim()}\n")
            }
        }
        File(filesDir, "yt_cookies.txt").writeText(sb.toString())
        Toast.makeText(this, "YouTube Cookies Saved!", Toast.LENGTH_SHORT).show()
    }
}

@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun YtLoginScreen(onSaveClick: () -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Login YouTube (Bypass Bot)") },
                actions = {
                    TextButton(onClick = onSaveClick) {
                        Text("Save & Done")
                    }
                }
            )
        }
    ) { pad ->
        AndroidView(
            modifier = Modifier
                .padding(pad)
                .fillMaxSize(),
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
