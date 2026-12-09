package com.jun.galweather

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager

/** 설정값 모음. 설정 화면은 res/xml/prefs.xml + SettingsActivity 에서 같은 키를 사용한다. */
class Prefs(context: Context) {
    private val sp: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)

    fun isOn(g: Gallery): Boolean = sp.getBoolean(g.enabledPrefKey, true)
    val enabledGalleries: List<Gallery> get() = Galleries.ALL.filter { isOn(it) }

    val reportIntervalHours: Int get() = sp.getString(KEY_INTERVAL, "3")!!.toIntOrNull()?.coerceIn(1, 24) ?: 3
    val notifyMode: String get() = sp.getString(KEY_NOTIFY, "none")!!
    /** 순화 강도: normal 기본 / soft 부드럽게 / softer 아주 부드럽게 */
    val tone: String get() = sp.getString(KEY_TONE, "soft")!!
    val gentle: Boolean get() = tone != "normal"

    val hideSpoiler: Boolean get() = sp.getBoolean(KEY_SPOILER, true)
    val hiddenTopics: List<String>
        get() = sp.getString(KEY_HIDDEN, "")!!.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }
    /** 화제 흐름 추적 */
    val trendOn: Boolean get() = sp.getBoolean(KEY_TREND_ON, true)
    /** 화제 이름 대신(또는 이름이 없을 때) 원래 단어를 보여줄지 */
    val trendShowKeywords: Boolean get() = sp.getBoolean(KEY_TREND_KEYWORDS, false)
    /** 실북갤 순위 기록 */
    val rankOn: Boolean get() = sp.getBoolean(KEY_RANK_ON, true)
    /** '몇 위 안'의 기준 */
    val rankTop: Int get() = sp.getString(KEY_RANK_TOP, "10")!!.toIntOrNull()?.coerceIn(1, 100) ?: 10
    /** 기준 순위 안팎을 오가면 알림 */
    val rankNotify: Boolean get() = sp.getBoolean(KEY_RANK_NOTIFY, false)
    /** 맑은 갤 알림: 부정적인 글이 거의 없고 게임·세계관 글이 대부분일 때 */
    val cleanNotify: Boolean get() = sp.getBoolean(KEY_CLEAN_NOTIFY, false)
    val cleanContentMin: Int get() = sp.getString(KEY_CLEAN_CONTENT, "50")!!.toIntOrNull()?.coerceIn(10, 100) ?: 50
    val cleanNegMax: Int get() = sp.getString(KEY_CLEAN_NEG, "5")!!.toIntOrNull()?.coerceIn(0, 50) ?: 5
    val apiKey: String get() = sp.getString(KEY_API_KEY, "")!!.trim()
    val model: String get() = sp.getString(KEY_MODEL, DEFAULT_MODEL)!!.trim().ifEmpty { DEFAULT_MODEL }

    /** 기본 모델 + 예비 모델 (중복 제거, 입력 순서대로) */
    val models: List<String>
        get() = (listOf(model) + sp.getString(KEY_FALLBACK, DEFAULT_FALLBACK)!!
            .split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }).distinct()

    /** 메인 화면에서 보고 있는 갤러리 */
    var selectedGallery: Gallery
        get() = Galleries.byKey(sp.getString("selected_gallery", null)) ?: Galleries.ALL.first()
        set(v) = sp.edit().putString("selected_gallery", v.key).apply()

    fun state(g: Gallery) = GalleryState(sp, g)

    companion object {
        const val KEY_INTERVAL = "report_interval"
        const val KEY_NOTIFY = "notify_mode"
        const val KEY_SPOILER = "hide_spoiler"
        const val KEY_TONE = "tone"
        const val KEY_HIDDEN = "hidden_topics"
        const val KEY_TREND_ON = "trend_on"
        const val KEY_TREND_KEYWORDS = "trend_show_keywords"
        const val KEY_RANK_ON = "rank_on"
        const val KEY_RANK_TOP = "rank_top"
        const val KEY_RANK_NOTIFY = "rank_notify"
        const val KEY_CLEAN_NOTIFY = "clean_notify"
        const val KEY_CLEAN_CONTENT = "clean_content_min"
        const val KEY_CLEAN_NEG = "clean_neg_max"
        const val KEY_API_KEY = "api_key"
        const val KEY_MODEL = "model"
        const val KEY_FALLBACK = "fallback_models"
        const val DEFAULT_MODEL = "gemini-flash-latest"
        const val DEFAULT_FALLBACK = "gemini-flash-lite-latest, gemini-2.5-flash"
    }
}

/** 갤러리마다 따로 저장하는 수집 상태 */
class GalleryState(private val sp: SharedPreferences, g: Gallery) {
    private val prefix = "state_${g.type}_${g.id}_"

    var lastSeenNo: Long
        get() = sp.getLong(prefix + "last_no", 0L)
        set(v) = sp.edit().putLong(prefix + "last_no", v).apply()

    var lastReportAt: Long
        get() = sp.getLong(prefix + "last_report", 0L)
        set(v) = sp.edit().putLong(prefix + "last_report", v).apply()

    /** 이 시각 이후로는 글을 빠짐없이 수집하고 있다 (평소 수준 계산의 시작점) */
    var coverageStart: Long
        get() = sp.getLong(prefix + "coverage", 0L)
        set(v) = sp.edit().putLong(prefix + "coverage", v).apply()

    var lastCollectAt: Long
        get() = sp.getLong(prefix + "last_collect", 0L)
        set(v) = sp.edit().putLong(prefix + "last_collect", v).apply()

    /** 직전 정기 요약이 '맑음'이었는지 (맑아진 순간에만 알리려고) */
    var wasClean: Boolean
        get() = sp.getBoolean(prefix + "was_clean", false)
        set(v) = sp.edit().putBoolean(prefix + "was_clean", v).apply()

    var lastError: String
        get() = sp.getString(prefix + "last_error", "")!!
        set(v) = sp.edit().putString(prefix + "last_error", v).apply()
}
