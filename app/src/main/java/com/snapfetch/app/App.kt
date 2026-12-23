package com.snapfetch.app

import android.app.Application
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.schabi.newpipe.extractor.NewPipe

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        SettingsStore.init(this)
        DownloadEngine.loadHistory(this)
        NewPipe.init(DownloaderImpl.init(this))

        CoroutineScope(Dispatchers.IO).launch {
            runCatching { YoutubeDL.getInstance().init(this@App) }
            runCatching { FFmpeg.getInstance().init(this@App) }

            if (SettingsStore.shouldAutoUpdateYtDlp(this@App)) {
                runCatching {
                    YoutubeDL.getInstance().updateYoutubeDL(this@App, YoutubeDL.UpdateChannel.NIGHTLY)
                    SettingsStore.markYtDlpUpdated(this@App)
                }
            }
        }
    }
}
