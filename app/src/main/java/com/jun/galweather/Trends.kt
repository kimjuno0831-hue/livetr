package com.jun.galweather

import org.json.JSONObject
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 화제 흐름 추적.
 *  1) 수집할 때마다 제목을 단어로 쪼개 날짜별 빈도를 쌓는다
 *  2) 최근 24시간 동안 평소보다 갑자기 많이 쓰인 단어를 찾아, 같이 쓰인 단어끼리 묶어 '화제'로 등록한다
 *  3) 화제별 날짜별 글 수에서 반감기·재점화 간격·재점화 크기를 재고, 정점의 10% 아래로 잠잠해질 날을 예측한다
 * 원문 단어는 화면에 기본으로 보여주지 않는다 (이름은 제미나이가 중립적으로 붙임).
 */
object TextTokens {
    // 긴 것부터 떼어낸다. 남는 말이 두 글자 이상일 때만 뗀다 (예: '얀이'는 그대로)
    private val JOSA = """에서는 으로는 에게서 이라는 이라고 이라서 에서도 으로도 한테서 까지는 부터는
에서 으로 에게 한테 까지 부터 처럼 보다 이랑 이나 이는 이가 이도 이를 들이 들은 들을 들의 들도 이고 이면 인데 이지
은 는 이 가 을 를 의 에 도 로 와 과 만 랑 고 면""".split(Regex("\\s+")).filter { it.isNotEmpty() }.sortedByDescending { it.length }

    private val STOP = """그냥 진짜 근데 이거 저거 그거 이게 저게 그게 지금 오늘 어제 내일 아니 이제 혹시 다들 우리 너희 개념글
뭐냐 뭐임 뭔데 이건 저건 그건 있음 없음 같음 하는 하고 해서 했는데 하면 근황 질문 정보 일반 갤러 갤럼""".split(Regex("\\s+")).toSet()

    private val WORD = Regex("[가-힣]+|[a-z][a-z0-9]+")
    private val HANGUL = Regex("[가-힣]+")

    /** 제목 하나의 단어 집합 */
    fun of(title: String): Set<String> {
        val out = HashSet<String>()
        for (m in WORD.findAll(title.lowercase())) {
            var w = m.value
            if (HANGUL.matches(w)) {
                for (j in JOSA) {
                    if (w.endsWith(j) && w.length - j.length >= 2) {
                        w = w.substring(0, w.length - j.length); break
                    }
                }
            }
            if (w.length < 2 || w in STOP) continue
            out += w
        }
        return out
    }
}

/** 순수 계산 (안드로이드 의존 없음). scratch/trendmath.py 로 합성 데이터에서 검증한 규칙 그대로 */
object TrendMath {
    const val QUIET = 0.1 // 정점의 10% 아래면 잠잠
    private val LN2 = ln(2.0)

    /** 정점 위치. 마지막 날은 다음 날을 봐야 알 수 있어서 제외 */
    fun peaks(x: DoubleArray, minPeak: Double = 8.0): List<Int> {
        val out = ArrayList<Int>()
        var trough = Double.MAX_VALUE
        var maxSoFar = 0.0
        for (i in 0 until x.size - 1) {
            val prev = if (i > 0) x[i - 1] else 0.0
            val isMax = x[i] >= prev && x[i] > x[i + 1]
            if (isMax) {
                val ok = if (out.isEmpty()) x[i] >= minPeak
                else x[i] >= trough * 1.4 + 3 && (x[i] - trough) >= 0.15 * maxSoFar
                if (ok) {
                    out += i; maxSoFar = max(maxSoFar, x[i]); trough = x[i]; continue
                }
            }
            trough = min(trough, x[i])
        }
        return out
    }

    /** 정점 뒤 감쇠 구간마다 ln(x)를 직선으로 맞춘 반감기 (점 수로 가중 평균). 점이 모자라면 null */
    fun halfLife(x: DoubleArray, peaks: List<Int>): Double? {
        var num = 0.0; var den = 0.0
        for ((k, p) in peaks.withIndex()) {
            val end = if (k + 1 < peaks.size) peaks[k + 1] - 1 else x.size - 1
            val pts = ArrayList<Pair<Double, Double>>()
            for (j in p..end) {
                if (x[j] < 1.0) continue
                pts += j.toDouble() to ln(x[j])
                if (x[j] < 0.05 * x[p]) break // 바닥에 닿은 뒤 잡음은 빼고
            }
            if (pts.size < 3) continue
            val mx = pts.sumOf { it.first } / pts.size
            val my = pts.sumOf { it.second } / pts.size
            val sxx = pts.sumOf { (it.first - mx).pow(2) }
            val sxy = pts.sumOf { (it.first - mx) * (it.second - my) }
            if (sxx <= 0) continue
            val slope = sxy / sxx
            if (slope >= -0.01) continue
            num += (LN2 / -slope) * pts.size; den += pts.size
        }
        return if (den == 0.0) null else (num / den).coerceIn(0.3, 60.0)
    }

    /** 재점화 크기 = 정점 - 직전 바닥 (이전 불씨의 잔여분은 빼고 새로 붙은 만큼) */
    fun amplitudes(x: DoubleArray, peaks: List<Int>): List<Double> = peaks.mapIndexed { k, p ->
        if (k == 0) x[p] else {
            var trough = Double.MAX_VALUE
            for (j in peaks[k - 1]..p) trough = min(trough, x[j])
            max(x[p] - trough, 0.5)
        }
    }

    /** (재점화 크기 비율의 기하평균, 평균 간격) — 정점이 2개 미만이면 null */
    fun rekindle(x: DoubleArray, peaks: List<Int>): Pair<Double, Double>? {
        if (peaks.size < 2) return null
        val a = amplitudes(x, peaks)
        var s = 0.0
        for (i in 0 until a.size - 1) s += ln(a[i + 1] / a[i])
        val r = exp(s / (a.size - 1))
        val t = (peaks.last() - peaks.first()).toDouble() / (peaks.size - 1)
        return r to t
    }

    /**
     * 지금 값이 반감기 h로 줄고, 앞으로 t일마다 직전 재점화의 r배 크기로 다시 붙는다고 보고 날짜별로 굴린다.
     * 정점의 10% 아래로 내려가 다시 올라오지 않는 첫날(배열 기준 인덱스). horizon 안에 안 되면 null
     */
    fun eta(x: DoubleArray, peaks: List<Int>, h: Double, r: Double? = null, t: Double? = null, horizon: Int = 365): Int? {
        val n = x.size
        val maxPeak = peaks.maxOf { x[it] }
        val thr = QUIET * maxPeak
        val last = n - 1
        val cur = if (n >= 2) (x[n - 1] + x[n - 2]) / 2 else x[n - 1]
        val spikes = ArrayList<Pair<Double, Double>>()
        if (r != null && t != null && t > 0) {
            val amp = amplitudes(x, peaks).last()
            var k = 1
            while (k <= 200) {
                val ak = amp * r.pow(k)
                if (ak < 0.02 * maxPeak) break
                val day = peaks.last() + k * t
                if (day > last) spikes += day to ak
                k++
            }
        }
        var quietFrom: Int? = null
        for (d in last..last + horizon) {
            var v = cur * 0.5.pow((d - last) / h)
            for ((sd, sa) in spikes) if (d >= sd) v += sa * 0.5.pow((d - sd) / h)
            if (v < thr) { if (quietFrom == null) quietFrom = d } else quietFrom = null
        }
        return quietFrom
    }

    /** 화제 하나의 분석 결과 */
    data class Analysis(
        val days: Int,              // 분석한 완료된 날 수
        val peaks: List<Int>,
        val maxPeak: Double,
        val level: Double,          // 최근 이틀 평균 / 최고 정점
        val rising: Boolean,
        val quiet: Boolean,
        val quietIndex: Int,        // 잠잠해진 첫날 인덱스 (-1)
        val halfLife: Double?,
        val r: Double?,
        val t: Double?,
        val etaNone: Int?,          // 재점화가 더 없을 때
        val etaFit: Int?,           // 측정한 재점화 추세가 이어질 때
        val etaAssumed: Int?,       // 재점화를 아직 못 재서 기본 가정(7일마다 0.7배)을 넣었을 때
        val growing: Boolean        // 재점화가 약해지지 않는 중 (r >= 1)
    )

    fun analyze(x: DoubleArray): Analysis {
        val n = x.size
        val pk = peaks(x)
        val maxPeak = if (pk.isEmpty()) (x.maxOrNull() ?: 0.0) else pk.maxOf { x[it] }
        val level = if (n == 0 || maxPeak <= 0) 0.0 else (if (n >= 2) (x[n - 1] + x[n - 2]) / 2 else x[n - 1]) / maxPeak
        val rising = n >= 2 && x[n - 1] > x[n - 2] && x[n - 1] >= (x.maxOrNull() ?: 0.0) * 0.999
        var quietIdx = -1
        if (pk.isNotEmpty() && n >= pk.last() + 3) {
            val thr = QUIET * maxPeak
            if (x[n - 1] < thr && x[n - 2] < thr) {
                quietIdx = n - 2
                while (quietIdx - 1 > pk.last() && x[quietIdx - 1] < thr) quietIdx--
            }
        }
        val h = if (pk.isEmpty()) null else halfLife(x, pk)
        val rk = rekindle(x, pk)
        val growing = rk != null && rk.first >= 1.0
        var etaNone: Int? = null; var etaFit: Int? = null; var etaAssumed: Int? = null
        if (h != null && quietIdx < 0 && !rising) {
            etaNone = eta(x, pk, h)
            if (rk != null && !growing) etaFit = eta(x, pk, h, rk.first, rk.second)
            if (rk == null) etaAssumed = eta(x, pk, h, 0.7, 7.0)
        }
        return Analysis(n, pk, maxPeak, level, rising, quietIdx >= 0, quietIdx, h, rk?.first, rk?.second,
            etaNone, etaFit, etaAssumed, growing)
    }

    /** 중앙값 (빈 목록이면 0) */
    fun median(v: List<Double>): Double {
        if (v.isEmpty()) return 0.0
        val s = v.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
    }
}

/** 수집 직후 호출되는 화제 갱신기 */
class TrendTracker(private val prefs: Prefs, private val db: Db, private val g: Gallery, private val log: (String) -> Unit = {}) {

    private val gallery = g.key

    /** 이번 갱신에서 새로 잠잠해진 화제 (알림용) */
    fun update(now: Long, coverageStart: Long): List<Issue> {
        if (coverageStart == 0L) return emptyList()
        val today = Db.dayOf(now)
        val firstFullDay = Db.dayOf(coverageStart) + 1 // 수집을 시작한 날은 일부만 있어서 제외
        val retentionDay = Db.dayOf(now - 8 * Db.DAY) // 글 원본이 남아 있는 범위 (정리 주기 9일보다 하루 안쪽)
        val fromDay = max(firstFullDay, retentionDay)

        // 1) 날짜별 단어 빈도: 최근 이틀 + 아직 집계 안 된 날
        val tokenCache = HashMap<Int, List<Set<String>>>()
        fun tokensOfDay(d: Int): List<Set<String>> = tokenCache.getOrPut(d) {
            db.postsBetween(gallery, Db.dayStart(d), Db.dayStart(d + 1)).map { TextTokens.of(it.title) }
        }
        for (d in fromDay..today) {
            if (d >= today - 1 || !db.hasDayTotal(gallery, d)) {
                val sets = tokensOfDay(d)
                val counts = HashMap<String, Int>()
                for (s in sets) for (t in s) counts[t] = (counts[t] ?: 0) + 1
                db.replaceTokenDay(gallery, d, counts, sets.size)
            }
        }

        // 2) 새 화제 찾기
        try { detect(now, today, firstFullDay) } catch (e: Exception) { log("화제 찾기 실패: ${e.message}") }

        // 3) 화제별 날짜별 글 수 갱신 + 상태 판단
        val newlyQuiet = ArrayList<Issue>()
        for (issue in db.issues(gallery, includeEnded = false)) {
            val tokSet = issue.tokens.toSet()
            val from = max(fromDay, issue.startDay - 7)
            for (d in from..today) {
                val n = tokensOfDay(d).count { s -> s.any { it in tokSet } }
                db.replaceIssueDay(issue.id, d, n)
            }
            val a = analyzeIssue(issue, today) ?: continue
            var status = issue.status
            var quietDay = issue.quietDay
            var notified = issue.notifiedQuiet
            if (a.quiet) {
                if (status == "active") { status = "quiet"; quietDay = issue.startDay + a.quietIndex }
                if (today - quietDay >= 30) status = "ended"
            } else if (status == "quiet") {
                status = "active"; quietDay = -1; notified = false // 다시 불붙음
            }
            if (status == "quiet" && !notified) { newlyQuiet += issue.copy(status = status, quietDay = quietDay); notified = true }
            if (status != issue.status || quietDay != issue.quietDay || notified != issue.notifiedQuiet) {
                db.updateIssueStatus(issue.id, status, quietDay, notified)
            }
        }

        // 4) 이름 붙이기 (단어 묶음이 바뀐 화제만)
        if (prefs.apiKey.isNotEmpty()) {
            for (issue in db.issues(gallery, includeEnded = false)) {
                val changed = issue.name.isEmpty() || (issue.tokens.toSet() - issue.nameTokens.toSet()).size >= 2
                if (changed) try { nameIssue(issue, now) } catch (e: Exception) { log("화제 이름 붙이기 실패: ${e.message}") }
            }
        }
        return newlyQuiet
    }

    /** 화제의 '평소보다 늘어난 양' 시계열 (시작일부터 어제까지 = 완료된 날만) */
    fun excessSeries(issue: Issue, today: Int): DoubleArray {
        val days = db.issueDays(issue.id)
        val before = (issue.startDay - 7 until issue.startDay).mapNotNull { days[it]?.toDouble() }
        val base = TrendMath.median(before)
        val end = today - 1
        if (end < issue.startDay) return DoubleArray(0)
        return DoubleArray(end - issue.startDay + 1) { i -> max(0.0, (days[issue.startDay + i] ?: 0) - base) }
    }

    fun analyzeIssue(issue: Issue, today: Int): TrendMath.Analysis? {
        val x = excessSeries(issue, today)
        if (x.size < 2) return null
        return TrendMath.analyze(x)
    }

    private fun detect(now: Long, today: Int, firstFullDay: Int) {
        val windowStart = now - Db.DAY
        val coverage = Db.dayStart(firstFullDay)
        if (coverage > windowStart) return // 하루치도 안 모였음

        // 평소 수준: 창(최근 24시간)과 겹치지 않는 완료된 날 최대 14일, 최소 3일
        val baseTo = today - 2
        val baseFrom = max(firstFullDay, baseTo - 13)
        val baseDays = db.daysWithTotals(gallery, baseFrom, baseTo)
        if (baseDays.size < 3) return
        val baseCounts = db.tokenCounts(gallery, baseFrom, baseTo)

        val window = db.postsBetween(gallery, windowStart, now).map { TextTokens.of(it.title) }
        if (window.size < 50) return
        val postsOf = HashMap<String, MutableList<Int>>()
        window.forEachIndexed { i, s -> for (t in s) postsOf.getOrPut(t) { ArrayList() }.add(i) }

        val tracked = HashSet<String>()
        val live = db.issues(gallery, includeEnded = false)
        live.forEach { tracked += it.tokens }

        val minCount = max(MIN_BURST, (window.size * 0.004).toInt())
        data class Cand(val token: String, val z: Double)
        val cands = ArrayList<Cand>()
        for ((t, ps) in postsOf) {
            val c = ps.size
            if (c < minCount || t in tracked) continue
            val byDay = baseCounts[t]
            val b = TrendMath.median(baseDays.map { (byDay?.get(it) ?: 0).toDouble() })
            val e = max(b, 0.5)
            if (c < 4 * e) continue
            val z = (c - e) / sqrt(e)
            if (z >= 6) cands += Cand(t, z)
        }
        if (cands.isEmpty()) return
        cands.sortByDescending { it.z }
        val top = cands.take(25)

        // 같이 쓰인 단어끼리 묶기: 겹치는 글이 작은 쪽의 40% 이상
        val used = HashSet<String>()
        var created = 0
        for (seed in top) {
            if (seed.token in used) continue
            val seedSet = postsOf[seed.token]!!.toHashSet()
            val cluster = arrayListOf(seed.token)
            used += seed.token
            for (o in top) {
                if (o.token in used || cluster.size >= 6) continue
                val os = postsOf[o.token]!!
                val inter = os.count { it in seedSet }
                if (inter >= 0.4 * min(os.size, seedSet.size)) { cluster += o.token; used += o.token }
            }
            val union = HashSet<Int>()
            cluster.forEach { union += postsOf[it]!! }
            if (union.size < minCount) continue

            // 이미 추적 중인 화제와 같은 글을 다루면 단어만 보탠다
            val match = live.firstOrNull { iss ->
                val its = iss.tokens.toSet()
                val overlap = union.count { i -> window[i].any { it in its } }
                overlap >= 0.4 * union.size
            }
            if (match != null) {
                val merged = (match.tokens + cluster).distinct().take(MAX_TOKENS)
                if (merged.size > match.tokens.size) db.updateIssueTokens(match.id, merged)
                continue
            }
            if (created >= 2 || live.size + created >= MAX_LIVE) continue
            val id = db.insertIssue(gallery, Db.dayOf(windowStart), cluster)
            created++
            log("새 화제 감지 (#$id)")
            // 시작일 다듬기: 창 시작일에 아직 별로 없었다면 다음 날부터
            val tokSet = cluster.toSet()
            val firstDay = Db.dayOf(windowStart)
            val n0 = db.postsBetween(gallery, Db.dayStart(firstDay), Db.dayStart(firstDay + 1))
                .count { p -> TextTokens.of(p.title).any { it in tokSet } }
            val prev = (1..7).mapNotNull { k ->
                if (db.hasDayTotal(gallery, firstDay - k))
                    db.postsBetween(gallery, Db.dayStart(firstDay - k), Db.dayStart(firstDay - k + 1))
                        .count { p -> TextTokens.of(p.title).any { it in tokSet } }.toDouble()
                else null
            }
            if (firstDay < today && n0 < 2 * max(TrendMath.median(prev), 1.0)) db.updateIssueStart(id, firstDay + 1)
        }
    }

    private fun nameIssue(issue: Issue, now: Long) {
        val tokSet = issue.tokens.toSet()
        val titles = db.postsBetween(gallery, now - 3 * Db.DAY, now)
            .filter { p -> TextTokens.of(p.title).any { it in tokSet } }
            .sortedByDescending { it.reco * 3 + it.replies }
            .take(20)
        val system = """
너는 게시판에서 갑자기 많이 언급되기 시작한 화제에 짧은 이름을 붙이는 도우미야. JSON만 출력한다.
[규칙]
- 이름은 16자 이내의 중립적인 명사구. 욕설·비하·조롱 표현이나 특정 갤러(닉네임)는 쓰지 않는다.
- 감정이 실린 단어(분노, 폭발, 논란 확산, 참사 등) 대신 담담한 단어를 쓴다. 예: "업데이트 일정 관련 이야기", "신규 인격 평가"
- 갤러리: ${g.name} — ${g.description}
""".trimIndent() +
            (if (prefs.hideSpoiler) "\n- 게임 스토리 스포일러가 되는 내용(인물의 생사·정체·반전·새 설정)은 이름에 넣지 않는다. 그런 화제면 spoiler를 true로 하고 이름은 \"신규 스토리 관련 이야기\"처럼 쓴다." else "") +
            (if (prefs.hiddenTopics.isNotEmpty()) "\n- 사용자가 숨긴 주제: ${prefs.hiddenTopics.joinToString(", ")}. 이 화제가 여기에 해당하면 hidden을 true로 한다." else "") +
            "\n출력: {\"name\": \"...\", \"spoiler\": true|false, \"hidden\": true|false}"
        val user = "자주 함께 쓰인 단어: ${issue.tokens.joinToString(", ")}\n관련 글 제목 일부:\n" +
            titles.joinToString("\n") { "- " + it.title.take(80) }
        var res: JSONObject? = null
        for (model in prefs.models) {
            try { res = Gemini(prefs.apiKey, model).generateJson(system, user); break }
            catch (e: GeminiAuthException) { return }
            catch (e: Exception) { continue }
        }
        val r = res ?: return
        val name = r.optString("name").trim().take(24)
        if (name.isEmpty()) return
        // 스포일러 화제는 프롬프트에서 이미 내용 없는 이름("신규 스토리 관련 이야기")을 받는다
        db.updateIssueName(issue.id, name, issue.tokens, r.optBoolean("hidden"))
    }

    companion object {
        private const val MIN_BURST = 12
        private const val MAX_TOKENS = 8
        private const val MAX_LIVE = 8

        /** 숨김 여부와 이름 유무를 반영한 표시용 이름 */
        fun displayName(issue: Issue, showKeywords: Boolean): String = when {
            issue.hidden -> "숨긴 주제 관련 화제"
            issue.name.isNotEmpty() -> issue.name
            showKeywords -> issue.tokens.take(3).joinToString(" · ")
            else -> "화제 #${issue.id} (이름 준비 중)"
        }
    }
}
