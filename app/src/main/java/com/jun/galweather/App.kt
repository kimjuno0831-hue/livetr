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
        migrate()
        CollectWorker.sync(this)
    }

    /** v1에서 공지글 때문에 망가진 '평소 수준' 기준점과 리포트를 한 번 정리 */
    private fun migrate() {
        val sp = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
        if (sp.getInt("data_version", 1) >= 2) return
        val prefs = Prefs(this)
        val db = Db(this)
        for (g in Galleries.ALL) {
            prefs.state(g).coverageStart = db.repairNotices(g.key)
        }
        sp.edit().putInt("data_version", 2).apply()
    }

    companion object {
        const val CHANNEL_ID = "report"
    }
}
