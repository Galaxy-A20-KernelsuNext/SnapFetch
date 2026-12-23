package com.snapfetch.app

import android.app.Application
import com.yausername.ffmpeg.FFmpeg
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
            runCatching { FFmpeg.getInstance().init(this@App) }
        }
    }
}
