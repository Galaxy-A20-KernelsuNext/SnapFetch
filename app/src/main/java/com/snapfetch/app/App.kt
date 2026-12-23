package com.snapfetch.app

import android.app.Application
import android.content.Context
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.services.youtube.extractors.YoutubeStreamExtractor
import java.io.File
import java.util.zip.ZipFile

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        SettingsStore.init(this)
        DownloadEngine.loadHistory(this)
        NewPipe.init(DownloaderImpl.init(this))
        PoTokenProviderImpl.init(this)
        YoutubeStreamExtractor.setPoTokenProvider(PoTokenProviderImpl)

        CoroutineScope(Dispatchers.IO).launch {
            launch { PoTokenProviderImpl.warmUp() }
            repairYtDlpIfCorrupt(this@App)
            runCatching { YoutubeDL.getInstance().init(this@App) }
            runCatching { FFmpeg.getInstance().init(this@App) }

            if (SettingsStore.shouldAutoUpdateYtDlp(this@App)) {
                runCatching {
                    YoutubeDL.getInstance().updateYoutubeDL(this@App, YoutubeDL.UpdateChannel.NIGHTLY)
                    SettingsStore.markYtDlpUpdated(this@App)
                    repairYtDlpIfCorrupt(this@App)
                }
            }
        }
    }

    companion object {
        fun repairYtDlpIfCorrupt(context: Context) {
            val ytDir = File(context.noBackupFilesDir, "youtubedl-android/yt-dlp")
            val bin = File(ytDir, "yt-dlp")
            if (bin.exists()) {
                val isValid = runCatching {
                    ZipFile(bin).use { zf ->
                        zf.getEntry("yt_dlp/__init__.py") != null && zf.size() > 50
                    }
                }.getOrDefault(false)
                if (!isValid) {
                    ytDir.deleteRecursively()
                    runCatching { YoutubeDL.getInstance().init(context) }
                }
            }
        }
    }
}
