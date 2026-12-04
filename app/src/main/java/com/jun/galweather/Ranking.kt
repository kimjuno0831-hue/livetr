package com.jun.galweather

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** 실북갤(실시간 북적 갤러리) 순위표의 한 줄 */
data class RankEntry(
    val rank: Int,
    val id: String,
    val name: String,
    /** 디시가 보여주는 직전 갱신 대비 변화. 올라가면 +, 내려가면 - */
    val dcChange: Int,
)

/** 한 시점에 기록한 우리 갤러리 순위 (rank = -1 이면 순위표에 없음) */
data class RankPoint(val ts: Long, val rank: Int, val listSize: Int, val dcChange: Int)

/**
 * 디시 앱이 쓰는 실북갤 순위표(JSON)를 읽는다.
 * 마이너·미니 갤은 100위까지, 정식 갤은 디시가 주는 만큼만 나온다.
 */
object RankClient {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    // 두 갤러리가 같은 순위표를 쓰니 몇 분 동안은 다시 받지 않는다
    private val cache = HashMap<String, Pair<Long, List<RankEntry>>>()
    private const val CACHE_MS = 5 * 60_000L

    private fun url(type: String) = when (type) {
        "major" -> "https://json2.dcinside.com/json1/ranking_gallery.php"
        "mini" -> "https://json2.dcinside.com/json1/migallmain/migallery_ranking.php"
        else -> "https://json2.dcinside.com/json1/mgallmain/mgallery_ranking.php"
    }

    @Synchronized
    fun fetch(type: String, now: Long = System.currentTimeMillis()): List<RankEntry> {
        cache[type]?.let { (at, list) -> if (now - at < CACHE_MS) return list }
        val req = Request.Builder().url(url(type))
            .header("User-Agent", "dcinside.app")
            .header("Referer", "http://www.dcinside.com/")
            .build()
        val text = http.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IOException("순위표 응답 오류 ${res.code}")
            res.body?.string() ?: throw IOException("빈 응답")
        }
        val list = parse(text)
        if (list.isEmpty()) throw IOException("순위표가 비어 있음")
        cache[type] = now to list
        return list
    }

    /** JSON 배열, JSONP `( ... )`, 숫자 키 객체를 모두 받아준다. */
    fun parse(text: String): List<RankEntry> {
        var body = text.trim()
        if (body.startsWith("(") && body.endsWith(")")) body = body.substring(1, body.length - 1).trim()
        val items = ArrayList<JSONObject>()
        when {
            body.startsWith("[") -> {
                val arr = JSONArray(body)
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { items += it }
            }
            body.startsWith("{") -> {
                val obj = JSONObject(body)
                val keys = obj.keys().asSequence().toList()
                for (k in keys.sortedBy { it.toIntOrNull() ?: Int.MAX_VALUE }) obj.optJSONObject(k)?.let { items += it }
            }
        }
        val out = ArrayList<RankEntry>()
        for ((i, o) in items.withIndex()) {
            val id = o.optString("id").trim()
            if (id.isEmpty()) continue
            val rank = o.optString("rank").trim().toIntOrNull()
                ?: o.optString("num").trim().toIntOrNull()
                ?: (i + 1)
            val amount = abs(o.optString("rank_updown").trim().toIntOrNull() ?: 0)
            val change = when (o.optString("rank_type").trim()) {
                "up" -> amount
                "down" -> -amount
                else -> 0
            }
            out += RankEntry(rank, id, o.optString("ko_name").trim(), change)
        }
        return out.sortedBy { it.rank }
    }
}

/**
 * 정기 수집 때마다 우리 갤러리의 실북갤 순위를 남기고, 화면에 보여줄 비교값을 만든다.
 */
class RankTracker(private val db: Db) {

    /** 지금 순위를 기록하고, 바로 앞 기록을 함께 돌려준다 (알림 판단용) */
    fun record(g: Gallery, now: Long): Pair<RankPoint?, RankPoint> {
        val list = RankClient.fetch(g.type, now)
        val me = list.firstOrNull { it.id == g.id }
        val prev = db.rankHistory(g.key, now - 3 * Db.HOUR).lastOrNull()
        val point = RankPoint(now, me?.rank ?: -1, list.size, me?.dcChange ?: 0)
        db.insertRank(g.key, point)
        return prev to point
    }

    data class Summary(
        val now: RankPoint,
        val ago6h: RankPoint?,
        val ago24h: RankPoint?,
        val best7d: Int?,          // 가장 높았던 순위 (순위 밖뿐이면 null)
        val worst7d: Int?,         // 가장 낮았던 순위 (한 번이라도 순위 밖이면 -1)
        val topShare7d: Double?,   // 기록 중 상위 N위 안이었던 비율
        val spark: List<Double?>,  // 6시간 칸별 평균 높이 (1=1위, 0=순위 밖, null=기록 없음)
    )

    fun summary(g: Gallery, now: Long, topN: Int): Summary? {
        val hist = db.rankHistory(g.key, now - 7 * Db.DAY)
        val last = hist.lastOrNull() ?: return null
        fun near(target: Long): RankPoint? =
            hist.filter { abs(it.ts - target) <= 90 * 60_000L }.minByOrNull { abs(it.ts - target) }
        val listed = hist.filter { it.rank > 0 }
        val buckets = 28 // 7일 × 4칸
        val start = now - 7 * Db.DAY
        val bucketMs = 7 * Db.DAY / buckets
        val spark = (0 until buckets).map { b ->
            val inB = hist.filter { it.ts >= start + b * bucketMs && it.ts < start + (b + 1) * bucketMs }
            if (inB.isEmpty()) null
            else inB.map { if (it.rank > 0) (it.listSize + 1 - it.rank).toDouble() / it.listSize else 0.0 }.average()
        }
        return Summary(
            now = last,
            ago6h = near(last.ts - 6 * Db.HOUR),
            ago24h = near(last.ts - Db.DAY),
            best7d = listed.minOfOrNull { it.rank },
            worst7d = if (hist.any { it.rank <= 0 }) -1 else listed.maxOfOrNull { it.rank },
            topShare7d = if (hist.size >= 6) hist.count { it.rank in 1..topN }.toDouble() / hist.size else null,
            spark = spark,
        )
    }

    companion object {
        /** 두 순위 사이의 변화를 말로 (a = 예전, b = 지금) */
        fun change(a: RankPoint, b: RankPoint, listSize: Int): String = when {
            a.rank <= 0 && b.rank <= 0 -> "계속 순위 밖"
            a.rank <= 0 -> "순위 밖에서 ${b.rank}위로 올라옴"
            b.rank <= 0 -> "${a.rank}위에서 순위 밖(${listSize}위 아래)으로 내려감"
            a.rank == b.rank -> "그대로 (${b.rank}위)"
            b.rank < a.rank -> "${a.rank - b.rank}계단 올라감 (${a.rank}위 → ${b.rank}위)"
            else -> "${b.rank - a.rank}계단 내려감 (${a.rank}위 → ${b.rank}위)"
        }

        /** 크게 움직였는지: 10계단 이상, 또는 순위표 안팎을 오감 */
        fun big(a: RankPoint, b: RankPoint): Boolean =
            (a.rank <= 0) != (b.rank <= 0) || (a.rank > 0 && b.rank > 0 && abs(a.rank - b.rank) >= 10)
    }
}
