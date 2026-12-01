package app.cap.soopvod

import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 방송 상태. live: true=방송 중, false=안 함, null=알 수 없음 */
data class LiveInfo(val live: Boolean?, val title: String)

data class Vod(val no: String, val title: String) {
    val url: String get() = "https://vod.sooplive.co.kr/player/$no"
}

/** SOOP 채널 다시보기 목록 (yt-dlp가 쓰는 것과 같은 공개 API) */
object Soop {
    private const val UA =
        "Mozilla/5.0 (Linux; Android 10; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

    // .co.kr이 막히면 .com으로 재시도 (SOOP이 도메인을 옮기는 중)
    private val hosts = listOf("https://chapi.sooplive.co.kr", "https://chapi.sooplive.com")

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    /** 최신순 다시보기 목록 */
    fun latestReplays(id: String, count: Int = 20): List<Vod> {
        var last: Exception? = null
        for (h in hosts) {
            try {
                val url = "$h/api/$id/vods/review?page=1&per_page=$count&orderby=reg_date"
                val req = Request.Builder().url(url)
                    .header("User-Agent", UA)
                    .header("Accept", "application/json")
                    .header("Referer", "https://www.sooplive.co.kr/")
                    .build()
                http.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                    val body = r.body?.string() ?: throw IOException("빈 응답")
                    val arr = JSONObject(body).optJSONArray("data")
                        ?: throw IOException("목록 형식이 바뀜")
                    val out = ArrayList<Vod>()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val no = o.opt("title_no")?.toString().orEmpty()
                        if (no.isEmpty() || no == "null") continue
                        val title = o.optString("title_name").ifBlank { o.optString("title") }
                        out.add(Vod(no, title.ifBlank { "다시보기 $no" }))
                    }
                    return out
                }
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: IOException("알 수 없는 오류")
    }

    /**
     * 방송 중인지 확인 (yt-dlp와 같은 방식). true=방송 중, false=방송 안 함, null=알 수 없음
     */
    fun isLive(id: String): Boolean? = liveInfo(id).live

    /** 방송 상태 + 현재 방송 제목 */
    fun liveInfo(id: String): LiveInfo {
        val hostsLive = listOf(
            "https://live.sooplive.co.kr/afreeca/player_live_api.php",
            "https://live.sooplive.com/afreeca/player_live_api.php",
        )
        for (u in hostsLive) {
            try {
                val req = Request.Builder().url("$u?bjid=$id")
                    .header("User-Agent", UA)
                    .header("Referer", "https://play.sooplive.co.kr/$id")
                    .post(FormBody.Builder().add("bid", id).add("type", "live").add("player_type", "html5").build())
                    .build()
                http.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                    val ch = JSONObject(r.body?.string() ?: "").optJSONObject("CHANNEL")
                        ?: throw IOException("형식 다름")
                    val live = when (ch.optInt("RESULT", Int.MIN_VALUE)) {
                        0 -> false
                        1, -6 -> true // -6: 19금 등 로그인 필요한 방송
                        else -> null
                    }
                    val raw = ch.optString("TITLE").takeIf { it != "null" }.orEmpty()
                    val title = android.text.Html.fromHtml(raw, android.text.Html.FROM_HTML_MODE_LEGACY).toString().trim()
                    return LiveInfo(live, if (live == true) title else "")
                }
            } catch (e: Exception) {
                // 다음 주소로
            }
        }
        return LiveInfo(null, "")
    }

    /** 아이디 또는 채널/방송 주소에서 스트리머 아이디 뽑기 */
    fun parseId(input: String): String {
        val s = input.trim()
        val patterns = listOf(
            Regex("""/station/([A-Za-z0-9_]+)"""),
            Regex("""ch\.(?:sooplive\.co\.kr|sooplive\.com|afreecatv\.com)/([A-Za-z0-9_]+)"""),
            Regex("""play\.(?:sooplive\.co\.kr|sooplive\.com|afreecatv\.com)/([A-Za-z0-9_]+)"""),
            Regex("""bj\.afreecatv\.com/([A-Za-z0-9_]+)"""),
        )
        for (p in patterns) p.find(s)?.let { return it.groupValues[1] }
        return s.trimStart('@').filter { it.isLetterOrDigit() || it == '_' }
    }
}
