package com.jun.galweather

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 한 기간의 리포트를 만든다.
 *  - 양(활동량): 글 속도를 평소 수준과 비교 (LLM 없이 계산)
 *  - 수위(적대도): LLM이 글마다 매긴 비난 강도로 계산
 *  - 요약: LLM이 순화된 표현으로 작성, 원문 인용 없음
 */
class Analyzer(
    private val prefs: Prefs,
    private val gal: Gallery,
    private val state: GalleryState,
    private val db: Db,
    private val dc: DcClient,
    private val log: (String) -> Unit = {}
) {
    private val gallery = gal.key

    fun buildReport(startMs: Long, endMs: Long): JSONObject {
        val all = db.postsBetween(gallery, startMs, endMs).filter { !it.head.contains("공지") }
        val report = JSONObject()
            .put("start", startMs).put("end", endMs).put("created", System.currentTimeMillis())
            .put("gallery", gal.id)

        // ---------- 양 ----------
        // 설치 직후처럼 수집 기록이 기간보다 짧으면, 실제로 수집한 구간 길이로 나눈다
        val effectiveStart = if (state.coverageStart > startMs) state.coverageStart else startMs
        val hours = max(1.0, (endMs - effectiveStart) / Db.HOUR.toDouble())
        val rate = all.size / hours
        val commentSum = all.sumOf { it.replies }
        val baseRate = baselineRate(startMs)
        val volRatio = if (baseRate > 0) rate / baseRate else -1.0
        val volLevel = when {
            volRatio < 0 -> -1
            volRatio < 0.7 -> 0
            volRatio < 1.6 -> 1
            volRatio < 2.5 -> 2
            else -> 3
        }
        report.put("postCount", all.size).put("commentSum", commentSum)
            .put("rate", rate).put("baseRate", baseRate).put("volRatio", volRatio).put("volLevel", volLevel)

        // ---------- 도배 쏠림 (사실 그대로 표시) ----------
        if (all.size >= 30) {
            val byUser = all.groupingBy { it.uid.ifEmpty { it.writer } }.eachCount().values.sortedDescending()
            val top3 = byUser.take(3).sum() * 100.0 / all.size
            if (top3 >= 30) report.put("concentration", "작성자 상위 3명이 글의 ${top3.roundToInt()}%를 차지")
        }

        if (all.isEmpty()) {
            report.put("llmOk", false).put("llmError", "이 기간에 수집된 글이 없음")
            report.put("sev", -1.0).put("sevLevel", -1)
            report.put("state", stateOf(volLevel, -1))
            return report
        }

        // ---------- LLM에 넘길 표본 ----------
        val sample = sampleTitles(all, 500)
        report.put("sampled", sample.size)
        val detailTargets = pickDetailTargets(all, if (hours <= 3) 8 else 12)
        val details = LinkedHashMap<Long, PostDetail>()
        for ((i, p) in detailTargets.withIndex()) {
            log("반응 많은 글 읽는 중 (${i + 1}/${detailTargets.size})")
            dc.fetchDetail(p.no)?.let { details[p.no] = it }
        }
        // 본문 받은 글은 반드시 제목 목록에 들어가게
        val titleList = (sample + detailTargets.filter { d -> sample.none { it.no == d.no } })
        val indexOf = HashMap<Long, Int>()
        titleList.forEachIndexed { i, p -> indexOf[p.no] = i + 1 }

        if (prefs.apiKey.isEmpty()) {
            report.put("llmOk", false).put("llmError", "설정에서 제미나이 API 키를 넣어줘")
            report.put("sev", -1.0).put("sevLevel", -1).put("state", stateOf(volLevel, -1))
            return report
        }

        val system = systemPrompt()
        val fullPrompt = buildUserPrompt(startMs, endMs, titleList, indexOf, details)
        val titlesOnly = buildUserPrompt(startMs, endMs, titleList, indexOf, emptyMap())
        var llm: JSONObject? = null
        var usedModel = ""
        val errors = ArrayList<String>()

        // 기본 모델 → 예비 모델 순서로 시도. 모델마다: 본문 포함 → (거부되면) 제목만
        val deadline = System.currentTimeMillis() + 4 * 60_000L // 요약 단계는 최대 4분
        models@ for (model in prefs.models) {
            if (System.currentTimeMillis() > deadline) {
                errors += "시간 초과로 남은 모델은 건너뜀"
                break@models
            }
            log("요약 중 ($model)")
            val gemini = Gemini(prefs.apiKey, model)
            for ((n, prompt) in listOf(fullPrompt, titlesOnly).withIndex()) {
                try {
                    llm = gemini.generateJson(system, prompt)
                    usedModel = model
                    break@models
                } catch (e: GeminiAuthException) {
                    errors += e.message.orEmpty()
                    break@models // 키 문제는 모델을 바꿔도 같다
                } catch (e: GeminiBlockedException) {
                    log("요약 중 ($model, 본문 빼고 다시)")
                    if (n == 1) errors += "'$model' 내용 거부 (${e.message})"
                    // 본문 빼고 같은 모델로 한 번 더
                } catch (e: Exception) {
                    errors += e.message ?: "'$model' ${e.javaClass.simpleName}"
                    continue@models // 한도 초과·모델 없음·서버 오류 → 다음 모델
                }
            }
        }

        if (llm == null) {
            // 요약 실패: 원문을 대신 보여주지 않고, 양 지표만 남긴다
            report.put("llmOk", false).put("llmError", errors.joinToString("\n").ifEmpty { "요약 실패" })
            report.put("sev", -1.0).put("sevLevel", -1).put("state", stateOf(volLevel, -1))
            return report
        }

        // ---------- 수위 (v2) ----------
        // 1) 제목: 글마다 반응(추천·댓글)으로 가중. 가벼운 불만(1)도 일부 반영
        val byIndex = HashMap<Int, Post>()
        titleList.forEachIndexed { i, p -> byIndex[i + 1] = p }
        val titleScore = HashMap<Int, Int>()
        llm.optJSONArray("hostileTitles")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val idx = o.optInt("i", -1)
                val sc = o.optInt("s", 0)
                if (byIndex.containsKey(idx) && sc in 1..3) titleScore[idx] = sc
            }
        }
        fun weight(p: Post) = 1.0 + minOf(p.reco + p.replies, 200)
        fun value(sc: Int) = when (sc) { 1 -> 0.35; 2 -> 0.75; 3 -> 1.0; else -> 0.0 }
        var wSum = 0.0; var vSum = 0.0; var hostileCount = 0
        for ((idx, p) in byIndex) {
            val w = weight(p)
            val sc = titleScore[idx] ?: 0
            wSum += w; vSum += w * value(sc)
            if (sc >= 2) hostileCount++
        }
        val titlePart = if (wSum > 0) vSum / wSum else 0.0

        // 2) 인기글 본문 강도, 3) 인기글 댓글 중 비난 비율 (댓글 수로 가중)
        var bodySum = 0.0; var bodyN = 0
        var cSum = 0.0; var cW = 0.0
        llm.optJSONArray("detailScores")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val p = byIndex[o.optInt("i", -1)] ?: continue
                val sc = o.optInt("s", -1)
                if (sc in 0..3) { bodySum += sc / 3.0; bodyN++ }
                val c = o.optInt("c", -1)
                if (c in 0..100) {
                    val w = 1.0 + minOf(p.replies, 300)
                    cSum += w * c / 100.0; cW += w
                }
            }
        }
        val bodyPart = if (bodyN > 0) bodySum / bodyN else -1.0
        val commentPart = if (cW > 0) cSum / cW else -1.0

        // 있는 것만으로 가중 평균
        var raw = 0.0; var rawW = 0.0
        raw += 0.40 * titlePart; rawW += 0.40
        if (bodyPart >= 0) { raw += 0.25 * bodyPart; rawW += 0.25 }
        if (commentPart >= 0) { raw += 0.35 * commentPart; rawW += 0.35 }
        raw /= rawW
        // 눈금: 평소 20~30, 크게 불타면 60~80 정도가 나오게 완만한 곡선으로 변환
        val k = 2.5
        val sev = (100 * (1 - exp(-k * raw)) / (1 - exp(-k))).coerceIn(0.0, 100.0)
        val baseSev = baselineSeverity()
        val sevLevel = severityLevel(sev, baseSev)
        // ---------- 맑음 판정: 부정적인 글 비율 vs 게임·세계관 글 비율 ----------
        val negCount = titleScore.size // 가벼운 불만(1)까지 포함
        val contentIdx = HashSet<Int>()
        llm.optJSONArray("contentTitles")?.let { arr ->
            for (i in 0 until arr.length()) {
                val idx = arr.optInt(i, -1)
                // 내용 글이라도 비난(2 이상)이 섞이면 빼고 센다
                if (byIndex.containsKey(idx) && (titleScore[idx] ?: 0) < 2) contentIdx += idx
            }
        }
        val nTitles = titleList.size.toDouble()
        val negPct = negCount * 100.0 / nTitles
        val contentPct = contentIdx.size * 100.0 / nTitles
        val cleanEval = titleList.size >= 20 && llm.has("contentTitles")
        val clean = cleanEval && negPct <= prefs.cleanNegMax && contentPct >= prefs.cleanContentMin && sevLevel <= 1
        report.put("negPct", negPct).put("contentPct", if (llm.has("contentTitles")) contentPct else -1.0)
            .put("cleanEval", cleanEval).put("clean", clean)

        report.put("sev", sev).put("baseSev", baseSev).put("sevLevel", sevLevel).put("sevVersion", 2)
            .put("hostilePct", hostileCount * 100.0 / titleList.size)
            .put("titlePart", titlePart * 100).put("bodyPart", bodyPart * 100).put("commentPart", commentPart * 100)

        // ---------- 요약 ----------
        report.put("llmOk", true).put("model", usedModel)
            .put("headline", llm.optString("headline"))
            .put("mood", llm.optString("mood"))
            .put("infoTrend", llm.optString("infoTrend"))
            .put("goodNews", if (prefs.gentle) (llm.optJSONArray("goodNews") ?: JSONArray()) else JSONArray())
            .put("tone", prefs.tone)
            .put("hiddenCount", llm.optInt("hiddenCount", 0))
            .put("topics", llm.optJSONArray("topics") ?: JSONArray())
            .put("state", stateOf(volLevel, sevLevel))
        return report
    }

    // ---------------- 평소 수준 ----------------

    /**
     * 지난 7일을 6시간 단위로 나눠 각 구간의 시간당 글 수를 구하고 그 중앙값을 평소 수준으로 쓴다.
     * (글이 적은 갤에서도 0인 시간을 그대로 반영하고, 불탔던 날 하루에 기준이 끌려가지 않게)
     * 수집 기록이 24시간 미만이면 -1 (측정 중)
     */
    private fun baselineRate(windowStart: Long): Double {
        if (state.coverageStart == 0L) return -1.0
        val from = max(state.coverageStart, windowStart - 7 * Db.DAY)
        if (windowStart - from < Db.DAY) return -1.0
        val hourly = db.hourlyCounts(gallery, from, windowStart)
        val block = 6 * Db.HOUR
        val rates = ArrayList<Double>()
        var t = windowStart - block
        while (t >= from) {
            var sum = 0
            for (h in (t / Db.HOUR) until ((t + block) / Db.HOUR)) sum += hourly[h] ?: 0
            rates += sum / 6.0
            t -= block
        }
        if (rates.size < 4) return -1.0
        rates.sort()
        val median = rates[rates.size / 2]
        return if (median > 0) median else 0.1 // 아주 조용한 갤: 0으로 나누지 않게
    }

    /** 최근 리포트들의 적대도 중앙값. 3개 미만이면 -1 */
    private fun baselineSeverity(): Double {
        val values = db.recentReports(gallery, 20).mapNotNull {
            try {
                val o = JSONObject(it.second)
                // 빠른 확인과 예전 계산식(v1) 점수는 기준에서 제외
                if (o.optBoolean("quick") || o.optInt("sevVersion", 1) < 2) null else o.optDouble("sev", -1.0)
            } catch (e: Exception) { null }
        }.filter { it >= 0 }.sorted()
        if (values.size < 3) return -1.0
        return values[values.size / 2]
    }

    private fun severityLevel(sev: Double, base: Double): Int {
        if (base < 0) return when {
            sev < 25 -> 0; sev < 40 -> 1; sev < 55 -> 2; else -> 3
        }
        val high = maxOf(base * 1.4, base + 12, 40.0)
        val veryHigh = maxOf(base * 1.8, base + 25, 55.0)
        return when {
            sev >= veryHigh -> 3
            sev >= high -> 2
            sev <= base * 0.8 -> 0
            else -> 1
        }
    }

    // ---------------- 표본 ----------------

    private fun score(p: Post) = p.reco * 3 + p.replies + if (p.isConcept) 30 else 0

    /** 반응 많은 글 절반 + 나머지 무작위. 한 사람이 표본을 도배하지 않게 1인당 8개 제한 */
    private fun sampleTitles(all: List<Post>, limit: Int): List<Post> {
        val perUser = HashMap<String, Int>()
        fun ok(p: Post): Boolean {
            val k = p.uid.ifEmpty { p.writer }
            val c = perUser.getOrDefault(k, 0)
            if (c >= 8) return false
            perUser[k] = c + 1
            return true
        }
        val picked = LinkedHashMap<Long, Post>()
        for (p in all.sortedByDescending { score(it) }) {
            if (picked.size >= limit / 2) break
            if (ok(p)) picked[p.no] = p
        }
        for (p in all.shuffled()) {
            if (picked.size >= limit) break
            if (!picked.containsKey(p.no) && ok(p)) picked[p.no] = p
        }
        return picked.values.sortedBy { it.no }
    }

    private fun pickDetailTargets(all: List<Post>, count: Int): List<Post> =
        all.filter { it.reco > 0 || it.replies > 0 || it.isConcept }
            .sortedByDescending { score(it) }
            .take(count)

    // ---------------- 프롬프트 ----------------

    private fun systemPrompt(): String {
        val sb = StringBuilder()
        sb.append("[대상 갤러리] ${gal.name} 갤러리 — ${gal.description}\n\n")
        sb.append(
            """
너는 디시인사이드 갤러리의 여론을 정리해 주는 분석가야. 이 요약을 보는 사람은 갤 분위기를 알고 싶지만,
불타는 이슈의 원문을 직접 보다가 정신적으로 지치는 것을 피하려고 이 요약을 본다.

[규칙]
1. 사실을 왜곡하지 않는다. 분위기가 나쁘면 나쁘다고 분명히 말한다. 비난의 비율이나 강도를 줄이거나 부풀리지 않는다.
   다만 표현은 차분하고 중립적인 서술로 한다.
2. 원문을 직접 인용하지 않는다. 욕설, 비속어, 조롱, 비하, 혐오 표현은 절대 옮기지 않는다.
   "~에 대한 불만이 많음", "~를 비판하는 의견" 같은 식으로 서술한다.
3. 개별 갤러(닉네임, 고정닉, IP)는 언급하지 않는다. 개발사·운영사·공식 인물, 그리고 갤러리에서 다루는 인터넷 방송인(스트리머)은 이름을 언급해도 된다.
4. 디시 특유의 거친 말투(습관적 욕설, 밈, 과장)는 그 자체로 적대로 보지 않는다.
   특정 대상(개발사/운영, 다른 유저나 집단, 갤 내부 상대)을 실제로 공격·비난·조롱하는지로 판단한다.
5. 커뮤니티 은어나 밈은 직역하지 말고 뜻이 바로 통하게 풀어서 쓴다.
6. 한국어로, 짧고 읽기 편하게 쓴다.

[적대도 기준]
0 = 없음, 1 = 가벼운 불만·투덜거림, 2 = 대상이 분명한 비난·공격, 3 = 심한 욕설을 동반한 공격·조롱·혐오
""".trimIndent()
        )
        if (prefs.hideSpoiler) {
            sb.append(
                "\n\n[스포일러 금지]\n게임 스토리·설정 스포일러를 쓰지 않는다. 신규 스토리 전개, 인물의 생사·정체·반전, " +
                    "새로 밝혀진 설정 등은 언급하지 않는다. \"신규 스토리에 대한 반응\" 수준으로만, 호평/혹평의 정도와 " +
                    "평가가 갈리는 큰 갈래(연출, 분량, 전개 속도 등 내용을 드러내지 않는 기준)만 쓴다."
            )
        }
        if (prefs.gentle) {
            sb.append(
                """

[부드러운 표현]
- 감정이 실린 단어(분노, 폭발, 난리, 박살, 혐오, 저격, 참사 등) 대신 담담한 단어(불만, 비판, 논쟁, 의견 차이)를 쓴다.
- 비판의 구체적인 표현이나 모욕적인 주장 내용은 옮기지 않는다. 무엇에 대한 비판인지(주제)와 얼마나 많은지만 쓴다.
- 부정적인 주제를 쓸 때, 실제로 있는 경우에만 반대 의견이나 진정시키는 의견도 함께 적는다. 없는 의견을 지어내지 않는다.
- 분위기가 나쁘다는 사실 자체는 숨기지 않는다. 다만 읽는 사람을 몰아붙이지 않는 차분한 안내 말투로 쓴다.
- goodNews에는 이 기간 갤에서 실제로 있었던 무난하거나 즐거운 이야기를 1~2개 짧게 쓴다 (없으면 빈 배열)."""
            )
            if (prefs.tone == "softer") sb.append(
                """
- 비판·비난의 대상이 개인(방송인, 특정 인물)이면 이름을 쓰지 않고 "한 방송인", "일부 인물"처럼 쓴다. target도 "방송인", "운영", "유저 간"처럼 범주로만 쓴다.
- headline은 판단을 덜어낸 안내 문장으로 쓴다. 예: "운영 관련 불만이 많은 편이고, 정보글은 평소처럼 올라오는 중"
- 각 topic의 summary는 2문장 이내로 짧게 쓴다."""
            )
        }
        val hidden = prefs.hiddenTopics
        if (hidden.isNotEmpty()) {
            sb.append(
                "\n\n[제외 주제]\n다음 주제는 headline, topics, infoTrend 어디에도 언급하지 않는다: " +
                    hidden.joinToString(", ") +
                    "\n관련 글이 몇 개였는지만 hiddenCount에 센다. (적대도 채점은 평소대로 한다)"
            )
        }
        sb.append(
            """

[출력 형식] 아래 JSON 하나만 출력한다.
{
  "headline": "지금 분위기를 한 문장으로 (50자 이내)",
  "mood": "긍정적 | 대체로 긍정적 | 중립 | 엇갈림 | 대체로 부정적 | 부정적 중 하나",
  "topics": [
    {"title": "주제 이름", "summary": "2~3문장 중립 요약", "share": 전체 글 중 대략적인 비중(정수 %),
     "tone": "긍정 | 중립 | 부정 | 엇갈림", "target": "비난 대상이 있으면 짧게, 없으면 빈 문자열"}
  ],
  "infoTrend": "공략·정보글 동향 한 줄, 없으면 빈 문자열",
  "hostileTitles": [{"i": 제목 번호, "s": 1~3}],
  "detailScores": [{"i": 제목 번호, "s": 0~3, "c": 0~100}],
  "contentTitles": [제목 번호, ...],
  "goodNews": ["무난하거나 즐거운 이야기 한 줄"],
  "hiddenCount": 정수
}
- topics는 비중 큰 순서로 최대 5개.
- hostileTitles에는 제목 목록 중 적대도 1 이상인 것을 빠짐없이 넣는다. 제목 하나하나 확인해서 누락하지 않는다.
- contentTitles에는 제목 목록 중 게임 내용·세계관 글을 빠짐없이 넣는다: 스토리·설정·세계관·캐릭터 이야기와 해석, 공략·플레이·덱/편성,
  팬아트·팬픽 같은 창작, 작품 내용에 대한 감상. 운영·이슈·논란·과금 불만, 방송인 이야기, 작품과 상관없는 잡담·질문은 넣지 않는다.
- detailScores에는 본문이 제공된 글 전부를 넣는다. s는 본문 자체의 적대도, c는 제공된 댓글 중 적대도 2 이상(대상이 분명한 비난·공격)인 댓글의 비율(%)이다. 댓글이 없으면 c는 -1.
""".trimEnd()
        )
        return sb.toString()
    }

    private fun buildUserPrompt(
        startMs: Long, endMs: Long, titles: List<Post>, indexOf: Map<Long, Int>, details: Map<Long, PostDetail>
    ): String {
        val f = SimpleDateFormat("M/d HH:mm", Locale.KOREA).apply { timeZone = TimeZone.getTimeZone("Asia/Seoul") }
        val sb = StringBuilder()
        sb.append("기간: ${f.format(startMs)} ~ ${f.format(endMs)} (한국 시간)\n")
        sb.append("제목 목록 (형식: 번호|말머리|제목|추천|댓글수):\n")
        for (p in titles) {
            sb.append(indexOf[p.no]).append('|').append(p.head).append('|')
                .append(p.title.replace('|', '/').take(80)).append('|')
                .append(p.reco).append('|').append(p.replies).append('\n')
        }
        if (details.isNotEmpty()) {
            sb.append("\n반응 많은 글의 본문과 댓글 일부:\n")
            for ((no, d) in details) {
                sb.append("\n[제목 번호 ${indexOf[no]}]\n본문: ").append(d.body.ifEmpty { "(이미지 위주, 텍스트 없음)" }).append('\n')
                if (d.comments.isNotEmpty()) {
                    sb.append("댓글:\n")
                    d.comments.forEach { sb.append("- ").append(it).append('\n') }
                }
            }
        }
        return sb.toString()
    }

    companion object {
        /** calm 평온 / lively 떠들썩 / tense 험악 / burning 불탐 / unknown */
        fun stateOf(volLevel: Int, sevLevel: Int): String {
            if (sevLevel < 0) return "unknown"
            val volHigh = volLevel >= 2
            val sevHigh = sevLevel >= 2
            return when {
                volHigh && sevHigh -> "burning"
                sevHigh -> "tense"
                volHigh -> "lively"
                else -> "calm"
            }
        }
    }
}
