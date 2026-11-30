package com.jun.galweather

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(CHANNEL_ID, "요약 알림", NotificationManager.IMPORTANCE_DEFAULT)
            ch.description = "갤 분위기 요약이 준비됐을 때 알림"
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        if (Prefs(this).enabled) CollectWorker.schedule(this)
    }

    companion object {
        const val CHANNEL_ID = "report"
    }
}
