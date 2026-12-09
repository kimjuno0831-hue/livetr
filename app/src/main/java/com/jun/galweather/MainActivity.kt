package com.jun.galweather

import android.Manifest
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.Spinner
import android.widget.EditText
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), ManualRun.Listener, AskRun.Listener {

    private lateinit var prefs: Prefs
    private lateinit var db: Db
    private var shownReportId: Long? = null // null = 최신
    private var detailOpen = false

    private val fmt = SimpleDateFormat("M/d HH:mm", Locale.KOREA).apply { timeZone = TimeZone.getTimeZone("Asia/Seoul") }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        db = Db(this)
        Galleries.byKey(intent.getStringExtra(EXTRA_GALLERY))?.let { prefs.selectedGallery = it }

        if (Build.VERSION.SDK_INT >= 33 && prefs.notifyMode != "none") {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        findViewById<Button>(R.id.quick).setOnClickListener {
            val hours = intArrayOf(1, 2, 3)
            AlertDialog.Builder(this)
                .setTitle("최근 몇 시간을 볼까?")
                .setItems(arrayOf("최근 1시간", "최근 2시간", "최근 3시간")) { _, which ->
                    startManual(hours[which])
                }
                .show()
        }
        findViewById<Button>(R.id.refresh).setOnClickListener {
            startManual(0)
        }
        findViewById<Button>(R.id.settings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<Button>(R.id.history).setOnClickListener { showHistory() }
        findViewById<Button>(R.id.detailToggle).setOnClickListener {
            detailOpen = !detailOpen
            render()
        }

        // 물어보기
        val ranges = intArrayOf(3, 6, 12, 24, 72)
        findViewById<Spinner>(R.id.askRange).adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            arrayOf("최근 3시간", "최근 6시간", "최근 12시간", "최근 24시간", "최근 3일")
        )
        findViewById<Spinner>(R.id.askRange).setSelection(1)
        val send = {
            val input = findViewById<EditText>(R.id.askInput)
            val q = input.text.toString().trim()
            if (q.isEmpty()) {
                Toast.makeText(this, "질문을 적어줘", Toast.LENGTH_SHORT).show()
            } else {
                val h = ranges[findViewById<Spinner>(R.id.askRange).selectedItemPosition.coerceIn(0, ranges.size - 1)]
                if (AskRun.start(this, prefs.selectedGallery, q, h)) {
                    input.setText("")
                    (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(input.windowToken, 0)
                } else {
                    Toast.makeText(this, "이전 질문에 답하는 중이야", Toast.LENGTH_SHORT).show()
                }
            }
        }
        findViewById<Button>(R.id.askSend).setOnClickListener { send() }
        findViewById<EditText>(R.id.askInput).setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) { send(); true } else false
        }
        findViewById<Button>(R.id.askClear).setOnClickListener {
            AskRun.clear(this, prefs.selectedGallery); renderAsk()
        }

    }

    private var wasRunning = false

    private fun startManual(quickHours: Int) {
        if (!ManualRun.start(this, prefs.selectedGallery, quickHours)) {
            Toast.makeText(this, "이미 확인 중이야", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onStart() {
        super.onStart()
        ManualRun.addListener(this)
        AskRun.addListener(this)
    }

    override fun onStop() {
        ManualRun.removeListener(this)
        AskRun.removeListener(this)
        super.onStop()
    }

    override fun onManualRunChanged(running: Boolean, stage: String) {
        findViewById<Button>(R.id.refresh).apply {
            isEnabled = !running
            text = if (running) "수집 중…" else "지금 갱신"
        }
        findViewById<Button>(R.id.quick).isEnabled = !running
        findViewById<TextView>(R.id.progress).apply {
            visibility = if (running) View.VISIBLE else View.GONE
            text = stage
        }
        if (wasRunning && !running) { shownReportId = null; detailOpen = false; render() }
        wasRunning = running
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        Galleries.byKey(intent.getStringExtra(EXTRA_GALLERY))?.let {
            prefs.selectedGallery = it; shownReportId = null; detailOpen = false
        }
        render()
    }

    private val galleryKey get() = prefs.selectedGallery.key

    private fun renderTabs() {
        val row = findViewById<LinearLayout>(R.id.galleryTabs)
        row.removeAllViews()
        val selected = prefs.selectedGallery
        for ((i, g) in Galleries.ALL.withIndex()) {
            val isSel = g == selected
            val b = if (isSel) MaterialButton(this)
            else MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
            b.text = if (prefs.isOn(g)) g.name else "${g.name} (꺼짐)"
            b.setAllCaps(false)
            b.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (i > 0) marginStart = (8 * resources.displayMetrics.density).toInt()
            }
            b.setOnClickListener {
                if (!isSel) {
                    prefs.selectedGallery = g; shownReportId = null; detailOpen = false; render()
                }
            }
            row.addView(b)
        }
    }

    private fun render() {
        renderTabs()
        renderAsk()
        try { renderRank() } catch (e: Exception) { /* 순위 표시 실패가 화면 전체를 막지 않게 */ }
        try { renderTrends() } catch (e: Exception) { /* 화제 표시 실패가 화면 전체를 막지 않게 */ }
        val reports = db.recentReports(galleryKey, 200)
        val entry = if (shownReportId == null) reports.firstOrNull() else reports.firstOrNull { it.first == shownReportId }
        renderStatus()

        val stateLabel = findViewById<TextView>(R.id.stateLabel)
        val headline = findViewById<TextView>(R.id.headline)
        if (entry == null) {
            setCardColor("unknown")
            stateLabel.text = "아직 요약 없음"
            findViewById<TextView>(R.id.period).text = ""
            findViewById<TextView>(R.id.volLine).text = "설정에서 API 키를 넣고 '지금 갱신'을 눌러줘"
            findViewById<TextView>(R.id.sevLine).text = ""
            headline.text = ""
            findViewById<TextView>(R.id.mood).text = ""
            findViewById<View>(R.id.detailToggle).visibility = View.GONE
            findViewById<View>(R.id.detailBox).visibility = View.GONE
            findViewById<View>(R.id.errorText).visibility = View.GONE
            return
        }
        val r = JSONObject(entry.second)
        val state = r.optString("state", "unknown")
        setCardColor(state)
        stateLabel.text = stateName(state, prefs.gentle)
        val old = shownReportId != null
        findViewById<TextView>(R.id.period).text =
            "${fmt.format(r.optLong("start"))} ~ ${fmt.format(r.optLong("end"))}" +
                (if (r.optBoolean("quick")) "  (빠른 확인)" else "") + if (old) "  (지난 요약)" else ""

        // 양
        val volLevel = r.optInt("volLevel", -1)
        val rate = r.optDouble("rate", 0.0)
        val ratio = r.optDouble("volRatio", -1.0)
        findViewById<TextView>(R.id.volLine).text = buildString {
            append("활동량  ").append(volName(volLevel))
            append(" · 시간당 글 ${rate.roundToInt()}개")
            if (ratio > 0) append(" (평소의 ${"%.1f".format(ratio)}배)")
        }
        // 수위
        val sevLevel = r.optInt("sevLevel", -1)
        val sev = r.optDouble("sev", -1.0)
        val baseSev = r.optDouble("baseSev", -1.0)
        findViewById<TextView>(R.id.sevLine).text = buildString {
            append(if (prefs.gentle) "날카로움  " else "적대도  ").append(sevName(sevLevel, prefs.gentle))
            if (sev >= 0) {
                append(" · ${sev.roundToInt()}/100")
                if (baseSev >= 0) append(" (평소 ${baseSev.roundToInt()})") else append(" (평소 수준 측정 중)")
            }
        }
        findViewById<TextView>(R.id.concentration).apply {
            val c = r.optString("concentration")
            visibility = if (c.isEmpty()) View.GONE else View.VISIBLE
            text = c
        }

        val ok = r.optBoolean("llmOk")
        headline.text = if (ok) r.optString("headline") else "이번 회차는 요약을 만들지 못했어"
        findViewById<TextView>(R.id.mood).text = if (!ok) "" else buildString {
            append("전체 분위기: ").append(r.optString("mood"))
            val cp = r.optDouble("contentPct", -1.0)
            if (cp >= 0) {
                append("\n게임·세계관 글 약 ${cp.roundToInt()}% · 부정적인 글 약 ${r.optDouble("negPct", 0.0).roundToInt()}%")
                if (r.optBoolean("clean")) append("\n☀ 게임 얘기 위주로 맑아요")
            }
            val good = r.optJSONArray("goodNews")
            if (good != null && good.length() > 0) {
                append("\n\n그래도 이런 얘기도 있어")
                for (i in 0 until good.length()) append("\n· ").append(good.optString(i))
            }
        }
        findViewById<TextView>(R.id.errorText).apply {
            val e = r.optString("llmError")
            visibility = if (!ok && e.isNotEmpty()) View.VISIBLE else View.GONE
            text = e
        }

        val toggle = findViewById<Button>(R.id.detailToggle)
        toggle.visibility = if (ok) View.VISIBLE else View.GONE
        toggle.text = if (detailOpen) "접기" else "자세히 보기"
        val box = findViewById<LinearLayout>(R.id.detailBox)
        box.visibility = if (ok && detailOpen) View.VISIBLE else View.GONE
        box.removeAllViews()
        if (ok && detailOpen) fillDetails(box, r)
    }

    private fun fillDetails(box: LinearLayout, r: JSONObject) {
        val topics = r.optJSONArray("topics")
        if (topics != null) for (i in 0 until topics.length()) {
            val t = topics.optJSONObject(i) ?: continue
            val head = buildString {
                append(t.optString("title"))
                val share = t.optInt("share", -1)
                if (share > 0) append("  ·  약 $share%")
                val tone = t.optString("tone")
                if (tone.isNotEmpty()) append("  ·  $tone")
            }
            box.addView(text(head, 16f, bold = true, top = 18))
            box.addView(text(t.optString("summary"), 14f, top = 4))
            val target = t.optString("target")
            if (target.isNotEmpty() && prefs.tone != "softer") {
                box.addView(text("비판 대상: $target", 13f, secondary = true, top = 2))
            }
        }
        val info = r.optString("infoTrend")
        if (info.isNotEmpty()) {
            box.addView(text("공략·정보글", 16f, bold = true, top = 18))
            box.addView(text(info, 14f, top = 4))
        }
        val hidden = r.optInt("hiddenCount", 0)
        if (hidden > 0) box.addView(text("제외한 주제 관련 글 ${hidden}개는 요약에서 뺐어", 13f, secondary = true, top = 18))
        val sampled = r.optInt("sampled", 0)
        val total = r.optInt("postCount", 0)
        box.addView(
            text(
                (r.optString("model").let { if (it.isEmpty()) "" else "요약 모델: $it\n" }) +
                "분석: 글 ${total}개 중 제목 ${sampled}개, 반응 많은 글은 본문·댓글까지" +
                    (if (r.optInt("sevVersion", 1) >= 2) {
                        val c = r.optDouble("commentPart", -1.0)
                        "\n세부: 제목 ${r.optDouble("titlePart", 0.0).roundToInt()} · 인기글 본문 " +
                            "${r.optDouble("bodyPart", -1.0).let { if (it < 0) "-" else it.roundToInt().toString() }} · " +
                            "인기글 댓글 중 비난 ${if (c < 0) "-" else "${c.roundToInt()}%"}"
                    } else ""),
                12f, secondary = true, top = 14
            )
        )
    }

    private fun text(s: String, size: Float, bold: Boolean = false, secondary: Boolean = false, top: Int = 0) =
        TextView(this).apply {
            text = s
            textSize = size
            if (bold) setTypeface(typeface, Typeface.BOLD)
            if (secondary) setTextColor(0xFF777777.toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (top * resources.displayMetrics.density).toInt() }
        }

    // ---------------- 실북갤 순위 ----------------

    private fun renderRank() {
        val section = findViewById<View>(R.id.rankSection)
        if (!prefs.rankOn) { section.visibility = View.GONE; return }
        section.visibility = View.VISIBLE
        val box = findViewById<LinearLayout>(R.id.rankBox)
        box.removeAllViews()
        val g = prefs.selectedGallery
        val top = prefs.rankTop
        val s = RankTracker(db).summary(g, System.currentTimeMillis(), top)
        if (s == null) {
            box.addView(text("아직 기록이 없어. 다음 수집 때부터 쌓여 ('지금 갱신'을 누르면 바로 한 번 기록해)", 14f, secondary = true, top = 8))
            return
        }
        val n = s.now
        val head = if (n.rank > 0) "지금 ${n.rank}위 · " + (if (n.rank <= top) "${top}위 안" else "${top}위 밖")
        else "지금 순위표 밖 (${n.listSize}위 안에 없음)"
        box.addView(text(head, 15f, bold = true, top = 8))

        val lines = buildList {
            s.ago6h?.let { add("6시간 전보다 " + RankTracker.change(it, n, n.listSize) + if (RankTracker.big(it, n)) " ← 크게 움직임" else "") }
            s.ago24h?.let { add("어제 이맘때보다 " + RankTracker.change(it, n, n.listSize) + if (RankTracker.big(it, n)) " ← 크게 움직임" else "") }
        }
        if (lines.isEmpty()) box.addView(text("비교할 이전 기록이 아직 없어 (6시간쯤 지나면 생겨)", 13f, secondary = true, top = 2))
        else lines.forEach { box.addView(text(it, 13f, top = 2)) }

        if (s.spark.count { it != null } >= 2) {
            val bars = "▁▂▃▄▅▆▇█"
            val line = s.spark.joinToString("") { v ->
                if (v == null) " " else bars[(v * (bars.length - 1)).roundToInt().coerceIn(0, bars.length - 1)].toString()
            }
            box.addView(text("$line  (최근 7일, 높을수록 상위)", 15f, top = 6))
        }
        val stats = buildList {
            s.best7d?.let { add("7일 최고 ${it}위") }
            s.worst7d?.let { add(if (it < 0) "최저 순위표 밖" else "최저 ${it}위") }
            s.topShare7d?.let { add("${top}위 안에 있던 때 ${(it * 100).roundToInt()}%") }
        }
        if (stats.isNotEmpty()) box.addView(text(stats.joinToString(" · "), 12f, secondary = true, top = 2))
        box.addView(text("마지막 기록 ${fmt.format(n.ts)}", 12f, secondary = true, top = 2))
    }

    // ---------------- 화제 흐름 ----------------

    private val dayFmt = SimpleDateFormat("M/d", Locale.KOREA).apply { timeZone = TimeZone.getTimeZone("Asia/Seoul") }
    private fun dayLabel(day: Int) = dayFmt.format(Db.dayStart(day))

    private fun renderTrends() {
        val section = findViewById<View>(R.id.trendSection)
        if (!prefs.trendOn) { section.visibility = View.GONE; return }
        section.visibility = View.VISIBLE
        val box = findViewById<LinearLayout>(R.id.trendBox)
        box.removeAllViews()

        val g = prefs.selectedGallery
        val today = Db.dayOf(System.currentTimeMillis())
        val st = prefs.state(g)
        val tracker = TrendTracker(prefs, db, g)
        val order = mapOf("active" to 0, "quiet" to 1, "ended" to 2)
        val list = db.issues(g.key)
            .filter { it.status != "ended" || it.quietDay >= today - 14 }
            .sortedWith(compareBy<Issue> { order[it.status] ?: 3 }.thenByDescending { it.id })
            .take(5)

        if (list.isEmpty()) {
            val collected = if (st.coverageStart == 0L) 0 else today - (Db.dayOf(st.coverageStart) + 1)
            box.addView(
                text(
                    if (collected < 3) "평소 수준을 재는 중이야 (온전히 모은 날 ${maxOf(collected, 0)}일 / 3일 필요)"
                    else "지금은 평소보다 갑자기 늘어난 화제가 없어",
                    14f, secondary = true, top = 8
                )
            )
            return
        }

        for (issue in list) {
            val a = tracker.analyzeIssue(issue, today)
            val name = TrendTracker.displayName(issue, prefs.trendShowKeywords)
            val status = when {
                issue.status == "ended" -> "끝남"
                issue.status == "quiet" -> "잠잠해짐"
                a == null -> "막 시작됨"
                a.rising -> "커지는 중"
                else -> "이어지는 중"
            }
            box.addView(text("$name  ·  $status", 15f, bold = true, top = 16))

            if (a == null) {
                box.addView(text("${dayLabel(issue.startDay)}부터. 하루가 지나야 흐름을 볼 수 있어", 13f, secondary = true, top = 2))
                continue
            }
            val x = tracker.excessSeries(issue, today)
            box.addView(text(spark(x) + "  (${dayLabel(issue.startDay)}~)", 15f, top = 2))

            val peakIdx = a.peaks.maxByOrNull { x[it] } ?: x.indices.maxByOrNull { x[it] } ?: 0
            box.addView(
                text(
                    "정점 ${dayLabel(issue.startDay + peakIdx)} (평소보다 하루 ${a.maxPeak.toInt()}개 많음) · 지금은 정점의 ${(a.level * 100).toInt()}%",
                    13f, top = 2
                )
            )

            val eta = when {
                issue.status == "ended" -> "잠잠해진 지 한 달이 지나 추적을 마쳤어"
                a.quiet || issue.status == "quiet" ->
                    "${dayLabel(if (issue.quietDay >= 0) issue.quietDay else issue.startDay + a.quietIndex)}부터 정점의 10% 아래로 잠잠해"
                a.rising -> "아직 커지는 중이라, 예측은 정점이 지난 뒤에 할게"
                a.halfLife == null -> "줄어드는 속도를 재는 중이야 (정점 뒤로 이틀 이상 필요)"
                a.growing -> "다시 붙는 불이 약해지지 않고 있어서, 잠잠해질 시점을 아직 정할 수 없어"
                else -> buildString {
                    append("잠잠해질 예상: 빠르면 ").append(etaLabel(issue, a.etaNone)).append(" (더 이상 다시 불붙지 않으면)")
                    if (a.etaFit != null || a.r != null) {
                        append("\n늦으면 ").append(etaLabel(issue, a.etaFit)).append(" (지금까지처럼 다시 불붙으면)")
                    } else if (a.etaAssumed != null) {
                        append("\n늦으면 ").append(etaLabel(issue, a.etaAssumed)).append(" (일주일마다 0.7배 크기로 다시 불붙는다고 가정하면)")
                    }
                }
            }
            box.addView(text(eta, 13f, top = 2))

            val params = buildList {
                a.halfLife?.let { add("반감기 ${"%.1f".format(it)}일") }
                if (a.r != null && a.t != null) {
                    add("다시 불붙은 횟수 ${a.peaks.size - 1}회 (평균 ${"%.0f".format(a.t)}일 간격, 직전의 ${"%.2f".format(a.r)}배)")
                }
            }
            if (params.isNotEmpty()) box.addView(text(params.joinToString(" · "), 12f, secondary = true, top = 2))
            if (prefs.trendShowKeywords && !issue.hidden && issue.name.isNotEmpty()) {
                box.addView(text("단어: ${issue.tokens.joinToString(", ")}", 12f, secondary = true, top = 2))
            }
        }
    }

    private fun etaLabel(issue: Issue, idx: Int?): String =
        if (idx == null) "1년 넘게 걸림" else "${dayLabel(issue.startDay + idx)}쯤"

    /** 날짜별 양을 막대 문자로 (최근 21일) */
    private fun spark(x: DoubleArray): String {
        val bars = "▁▂▃▄▅▆▇█"
        val v = if (x.size > 21) x.copyOfRange(x.size - 21, x.size) else x
        val mx = v.maxOrNull() ?: 0.0
        if (mx <= 0) return bars.first().toString().repeat(v.size)
        return v.joinToString("") { bars[((it / mx) * (bars.length - 1)).roundToInt().coerceIn(0, bars.length - 1)].toString() }
    }

    override fun onAskChanged(running: Boolean, stage: String) {
        findViewById<Button>(R.id.askSend).isEnabled = !running
        findViewById<Button>(R.id.askSend).text = if (running) "답변 준비 중…" else "질문하기"
        findViewById<TextView>(R.id.askProgress).apply {
            visibility = if (running) View.VISIBLE else View.GONE
            text = stage
        }
        if (!running) renderAsk()
    }

    /** 질문 기록 (최신이 위) */
    private fun renderAsk() {
        val box = findViewById<LinearLayout>(R.id.askBox)
        box.removeAllViews()
        val list = AskRun.history(this, prefs.selectedGallery).reversed()
        for (qa in list) {
            box.addView(text("Q. ${qa.q}", 15f, bold = true, top = 16))
            box.addView(text("${fmt.format(qa.at)} · 최근 ${if (qa.hours >= 24 && qa.hours % 24 == 0) "${qa.hours / 24}일" else "${qa.hours}시간"} 기준", 12f, secondary = true, top = 2))
            box.addView(text(qa.a, 14f, top = 4))
        }
        findViewById<Button>(R.id.askClear).visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun renderStatus() {
        val g = prefs.selectedGallery
        val st = prefs.state(g)
        val sb = StringBuilder()
        if (!prefs.isOn(g)) sb.append("이 갤러리는 자동 수집 꺼짐 ('지금 갱신'은 가능) · ")
        val lc = st.lastCollectAt
        sb.append(if (lc > 0) "마지막 수집 ${fmt.format(lc)}" else "아직 수집 전")
        sb.append(" · 요약 주기 ${prefs.reportIntervalHours}시간")
        if (st.lastError.isNotEmpty() && shownReportId == null) sb.append("\n최근 오류: ").append(st.lastError)
        findViewById<TextView>(R.id.status).text = sb
    }

    private fun showHistory() {
        val reports = db.recentReports(galleryKey, 200)
        if (reports.isEmpty()) {
            Toast.makeText(this, "지난 요약이 없어", Toast.LENGTH_SHORT).show(); return
        }
        val labels = reports.map { (_, json) ->
            val r = JSONObject(json)
            (if (r.optBoolean("quick")) "[빠른 확인] " else "") +
                "${fmt.format(r.optLong("start"))} ~ ${fmt.format(r.optLong("end"))}   ${stateName(r.optString("state"), prefs.gentle)}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("지난 요약 (최근 2주)")
            .setItems(labels) { _, which ->
                shownReportId = if (which == 0) null else reports[which].first
                detailOpen = false
                render()
            }
            .show()
    }

    private fun setCardColor(state: String) {
        val gentle = prefs.gentle
        val color = when (state) {
            "calm" -> 0xFF5B9A78
            "lively" -> 0xFF4F7DB3
            "tense" -> if (gentle) 0xFF9C8466 else 0xFFC2803A
            "burning" -> if (gentle) 0xFF96706E else 0xFFB5524B
            else -> 0xFF8A8F98
        }.toInt()
        val bg = GradientDrawable().apply {
            setColor(color)
            cornerRadius = 18 * resources.displayMetrics.density
        }
        findViewById<View>(R.id.stateCard).background = bg
    }

    companion object {
        const val EXTRA_GALLERY = "gallery"

        fun stateName(s: String, gentle: Boolean = false) = when (s) {
            "calm" -> "평온"
            "lively" -> if (gentle) "북적임 (분위기는 괜찮음)" else "떠들썩 (분위기는 괜찮음)"
            "tense" -> if (gentle) "조용하지만 날카로운 편" else "조용하지만 험악함"
            "burning" -> if (gentle) "많이 시끄러운 중" else "불탐"
            else -> "판단 보류"
        }

        fun volName(l: Int) = when (l) {
            0 -> "적음"; 1 -> "보통"; 2 -> "많음"; 3 -> "매우 많음"; else -> "평소 수준 측정 중"
        }

        fun sevName(l: Int, gentle: Boolean = false) = when (l) {
            0 -> "낮음"; 1 -> "보통"
            2 -> if (gentle) "높은 편" else "높음"
            3 -> if (gentle) "꽤 높음" else "매우 높음"
            else -> "측정 못 함"
        }
    }
}
