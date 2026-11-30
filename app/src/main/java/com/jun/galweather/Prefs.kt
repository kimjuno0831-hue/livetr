package com.jun.galweather

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager

/** 설정값 모음. 화면(설정)은 res/xml/prefs.xml 에서 같은 키를 사용한다. */
class Prefs(context: Context) {
    private val sp: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)

    val enabled: Boolean get() = sp.getBoolean(KEY_ENABLED, true)
    val galleryId: String get() = sp.getString(KEY_GALLERY_ID, DEFAULT_GALLERY)!!.trim().ifEmpty { DEFAULT_GALLERY }
    val galleryType: String get() = sp.getString(KEY_GALLERY_TYPE, "mgallery")!!
    val reportIntervalHours: Int get() = sp.getString(KEY_INTERVAL, "3")!!.toIntOrNull()?.coerceIn(1, 24) ?: 3
    val notifyMode: String get() = sp.getString(KEY_NOTIFY, "none")!!
    val hideSpoiler: Boolean get() = sp.getBoolean(KEY_SPOILER, true)
    val hiddenTopics: List<String>
        get() = sp.getString(KEY_HIDDEN, "")!!.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }
    val apiKey: String get() = sp.getString(KEY_API_KEY, "")!!.trim()
    val model: String get() = sp.getString(KEY_MODEL, DEFAULT_MODEL)!!.trim().ifEmpty { DEFAULT_MODEL }

    /** 수집 상태 (갤러리가 바뀌면 초기화) */
    var lastSeenNo: Long
        get() = sp.getLong(stateKey("last_no"), 0L)
        set(v) = sp.edit().putLong(stateKey("last_no"), v).apply()

    var lastReportAt: Long
        get() = sp.getLong(stateKey("last_report"), 0L)
        set(v) = sp.edit().putLong(stateKey("last_report"), v).apply()

    /** 이 시각 이후로는 글을 빠짐없이 수집하고 있다 (평소 수준 계산의 시작점) */
    var coverageStart: Long
        get() = sp.getLong(stateKey("coverage"), 0L)
        set(v) = sp.edit().putLong(stateKey("coverage"), v).apply()

    var lastError: String
        get() = sp.getString("last_error", "")!!
        set(v) = sp.edit().putString("last_error", v).apply()

    var lastCollectAt: Long
        get() = sp.getLong("last_collect", 0L)
        set(v) = sp.edit().putLong("last_collect", v).apply()

    private fun stateKey(name: String) = "state_${galleryType}_${galleryId}_$name"

    companion object {
        const val KEY_ENABLED = "enabled"
        const val KEY_GALLERY_ID = "gallery_id"
        const val KEY_GALLERY_TYPE = "gallery_type"
        const val KEY_INTERVAL = "report_interval"
        const val KEY_NOTIFY = "notify_mode"
        const val KEY_SPOILER = "hide_spoiler"
        const val KEY_HIDDEN = "hidden_topics"
        const val KEY_API_KEY = "api_key"
        const val KEY_MODEL = "model"

        const val DEFAULT_GALLERY = "lobotomycorporation"
        const val DEFAULT_MODEL = "gemini-flash-latest"
    }
}
