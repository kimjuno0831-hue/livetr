package com.jun.galweather

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.preference.PreferenceManager
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * "지금 ○○ 얘기 분위기 어때?" 같은 질문에 답한다.
 * 1) 최근 글을 새로 수집 → 2) 질문과 관련된 글을 제미나이가 고름 → 3) 그 글들의 본문·댓글을 읽고 → 4) 순화 규칙대로 답변
 */
class Asker(private val ctx: Context, private val progress: (String) -> Unit) {

    private val prefs = Prefs(ctx)
    private val db = Db(ctx)

    fun ask(g: Gallery, question: String, hours: Int, history: List<QA>): String {
        if (prefs.apiKey.isEmpty()) return "설정에서 제미나이 API 키를 먼저 넣어줘."

        progress("최신 글 확인 중")
        try { Pipeline(ctx, progress).refreshPosts(g) } catch (e: Exception) { /* 못 받아와도 쌓인 글로 답한다 */ }

        val now = System.currentTimeMillis()
        val from = now - hours * Db.HOUR
        val st = prefs.state(g)
        val all = db.postsBetween(g.key, from, now).filter { !it.head.contains("공지") }
        if (all.isEmpty()) return "그 기간에 수집된 글이 없어. 기간을 늘려서 다시 물어봐줘."

        val titles = sample(all, 600)
        val indexOf = HashMap<Long, Int>()
        titles.forEachIndexed { i, p -> indexOf[p.no] = i + 1 }
        val titleBlock = buildString {
            for (p in titles) {
                append(indexOf[p.no]).append('|').append(p.head).append('|')
                    .append(p.title.replace('|', '/').take(80)).append('|')
                    .append(p.reco).append('|').append(p.replies).append('\n')
            }
        }
        val f = SimpleDateFormat("M/d HH:mm", Locale.KOREA).apply { timeZone = TimeZone.getTimeZone("Asia/Seoul") }
        val coverageNote = if (st.coverageStart > from)
            "참고: 이 앱의 수집 기록은 ${f.format(st.coverageStart)}부터라서 그 이전 글은 없음.\n" else ""

        // 1단계: 관련 글 고르기
        progress("질문과 관련된 글 찾는 중")
        val pick = call(
            "너는 게시판 글 제목 목록에서 질문과 관련된 글을 고르는 도우미야. JSON만 출력한다.",
            """
질문: $question

제목 목록 (형식: 번호|말머리|제목|추천|댓글수):
$titleBlock
위 목록에서 질문과 관련된 글 번호를 관련성과 반응(추천·댓글)이 큰 순서로 최대 8개 골라줘.
관련 글이 전체에서 대략 몇 개인지도 세줘.
출력: {"relevant": [번호...], "relatedCount": 정수}
""".trimIndent()
        )
        val byIndex = titles.withIndex().associate { (i, p) -> i + 1 to p }
        val picked = ArrayList<Post>()
        pick?.optJSONArray("relevant")?.let { arr ->
            for (i in 0 until arr.length()) byIndex[arr.optInt(i)]?.let { if (picked.size < 8) picked += it }
        }
        val relatedCount = pick?.optInt("relatedCount", -1) ?: -1

        // 2단계: 본문·댓글 읽기
        val dc = DcClient(g.type, g.id)
        val details = LinkedHashMap<Long, PostDetail>()
        for ((i, p) in picked.withIndex()) {
            progress("관련 글 읽는 중 (${i + 1}/${picked.size})")
            dc.fetchDetail(p.no)?.let { details[p.no] = it }
        }

        // 3단계: 답변
        progress("답변 정리 중")
        val user = buildString {
            append("기간: 최근 ${hours}시간 (${f.format(from)} ~ ${f.format(now)}, 한국 시간)\n")
            append(coverageNote)
            append("이 기간 전체 글 ${all.size}개 중 제목 ${titles.size}개 제공")
            if (relatedCount >= 0) append(", 질문 관련 글은 대략 ${relatedCount}개로 추정")
            append("\n\n")
            if (history.isNotEmpty()) {
                append("이전 질문과 답변 (맥락 참고용):\n")
                for (h in history.takeLast(3)) append("Q: ").append(h.q).append("\nA: ").append(h.a.take(400)).append("\n")
                append('\n')
            }
            append("질문: ").append(question).append("\n\n")
            append("제목 목록 (형식: 번호|말머리|제목|추천|댓글수):\n").append(titleBlock)
            if (details.isNotEmpty()) {
                append("\n질문과 관련된 글의 본문과 댓글 일부:\n")
                for ((no, d) in details) {
                    append("\n[제목 번호 ${indexOf[no]}]\n본문: ").append(d.body.ifEmpty { "(이미지 위주)" }).append('\n')
                    d.comments.forEach { append("- ").append(it).append('\n') }
                }
            }
        }
        val ans = call(systemPrompt(g), user) ?: return lastError.ifEmpty { "답변을 만들지 못했어." }
        val text = ans.optString("answer").trim()
        val basis = ans.optString("basis").trim()
        if (text.isEmpty()) return "답변을 만들지 못했어."
        return if (basis.isNotEmpty()) "$text\n\n($basis)" else text
    }

    private var lastError = ""

    /** 기본 모델 → 예비 모델 순서로 시도 */
    private fun call(system: String, user: String): JSONObject? {
        val errors = ArrayList<String>()
        for (model in prefs.models) {
            try {
                return Gemini(prefs.apiKey, model).generateJson(system, user)
            } catch (e: GeminiAuthException) {
                errors += e.message.orEmpty(); break
            } catch (e: Exception) {
                errors += e.message ?: e.javaClass.simpleName
            }
        }
        lastError = "답변 실패:\n" + errors.joinToString("\n")
        return null
    }

    private fun systemPrompt(g: Gallery): String = buildString {
        append("[대상 갤러리] ${g.name} 갤러리 — ${g.description}\n\n")
        append(
            """
너는 이 갤러리의 최근 글을 바탕으로 사용자의 질문에 답하는 도우미야. 사용자는 원문을 직접 보다가 지치는 걸 피하려고 너에게 묻는다.

[규칙]
1. 사실을 왜곡하지 않는다. 분위기가 나쁘면 나쁘다고 분명히 말하되, 차분하고 중립적인 말투로 쓴다. 비난의 양이나 강도를 줄이거나 부풀리지 않는다.
2. 원문을 직접 인용하지 않는다. 욕설, 비속어, 조롱, 비하, 혐오 표현은 옮기지 않는다.
3. 개별 갤러(닉네임, 고정닉, IP)는 언급하지 않는다. 개발사·운영사·공식 인물, 그리고 갤러리에서 다루는 인터넷 방송인은 언급해도 된다.
4. 디시 특유의 거친 말투는 그 자체로 적대로 보지 않는다. 실제로 대상을 공격하는지로 판단한다.
5. 커뮤니티 은어·밈은 뜻이 바로 통하게 풀어서 쓴다.
6. 제공된 글에 근거가 없으면 모른다고 말한다. 추측은 추측이라고 밝힌다.
7. 관련 글이 얼마나 되는지(대략적인 양)를 함께 알려준다.
8. 한국어로, 질문에 맞는 길이로 쓴다. 보통 3~8문장.
""".trimIndent()
        )
        if (prefs.gentle) append(
            "\n\n[부드러운 표현]\n감정 실린 단어(분노, 폭발, 난리, 박살, 저격 등) 대신 담담한 단어(불만, 비판, 의견 차이)를 쓴다. " +
                "비판의 구체적인 표현 대신 무엇에 대한 비판인지와 얼마나 많은지만 쓴다. 실제로 있는 경우에만 진정시키는 의견도 함께 적는다."
        )
        if (prefs.tone == "softer") append(
            "\n비판·비난의 대상이 개인(방송인, 특정 인물)이면 이름 대신 \"한 방송인\"처럼 쓴다. 단, 사용자가 그 사람을 직접 지목해 물으면 그 이름은 써도 된다."
        )
        if (prefs.hideSpoiler) append(
            "\n\n[스포일러 금지]\n게임 스토리·설정 스포일러(전개, 인물의 생사·정체·반전, 새 설정)는 쓰지 않는다. 사용자가 물어도 반응의 방향(호평/혹평)과 크기만 말한다."
        )
        val hidden = prefs.hiddenTopics
        if (hidden.isNotEmpty()) append(
            "\n\n[제외 주제]\n다음 주제는 다루지 않는다: ${hidden.joinToString(", ")}. 사용자가 이 주제를 직접 물으면 \"숨기기로 설정한 주제라 답하지 않을게\"라고만 답한다."
        )
        append("\n\n[출력] JSON 하나만: {\"answer\": \"답변\", \"basis\": \"근거 범위 한 줄 (예: 관련 글 약 40개, 본문 6개 확인)\"}")
    }

    private fun sample(all: List<Post>, limit: Int): List<Post> {
        if (all.size <= limit) return all
        val score = { p: Post -> p.reco * 3 + p.replies + if (p.isConcept) 30 else 0 }
        val top = all.sortedByDescending(score).take(limit / 2)
        val rest = (all - top.toSet()).shuffled().take(limit - top.size)
        return (top + rest).sortedBy { it.no }
    }
}

data class QA(val q: String, val a: String, val at: Long, val hours: Int)

/** 갤러리별 질문 기록 (최근 10개 저장) + 실행 상태 */
object AskRun {
    interface Listener { fun onAskChanged(running: Boolean, stage: String) }

    @Volatile var running = false; private set
    @Volatile var stage = ""; private set
    private val listeners = mutableSetOf<Listener>()
    private val main = Handler(Looper.getMainLooper())

    fun addListener(l: Listener) { listeners += l; l.onAskChanged(running, stage) }
    fun removeListener(l: Listener) { listeners -= l }
    private fun emit() {
        val r = running; val s = stage
        main.post { listeners.toList().forEach { it.onAskChanged(r, s) } }
    }

    fun history(ctx: Context, g: Gallery): List<QA> {
        val raw = PreferenceManager.getDefaultSharedPreferences(ctx).getString("qa_${g.id}", "[]")!!
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                QA(o.optString("q"), o.optString("a"), o.optLong("at"), o.optInt("h"))
            }
        } catch (e: Exception) { emptyList() }
    }

    private fun save(ctx: Context, g: Gallery, list: List<QA>) {
        val arr = JSONArray()
        list.takeLast(10).forEach {
            arr.put(JSONObject().put("q", it.q).put("a", it.a).put("at", it.at).put("h", it.hours))
        }
        PreferenceManager.getDefaultSharedPreferences(ctx).edit().putString("qa_${g.id}", arr.toString()).apply()
    }

    fun clear(ctx: Context, g: Gallery) = save(ctx, g, emptyList())

    fun start(context: Context, g: Gallery, question: String, hours: Int): Boolean {
        if (running) return false
        running = true; stage = "시작하는 중"; emit()
        val app = context.applicationContext
        Thread {
            val answer = try {
                if (!Pipeline.lock.tryLock()) {
                    stage = "다른 수집이 끝나길 기다리는 중"; emit()
                    Pipeline.lock.lock()
                }
                try {
                    Asker(app) { stage = it; emit() }.ask(g, question, hours, history(app, g))
                } finally {
                    Pipeline.lock.unlock()
                }
            } catch (e: Exception) {
                "오류: ${e.message ?: e.javaClass.simpleName}"
            }
            save(app, g, history(app, g) + QA(question, answer, System.currentTimeMillis(), hours))
            running = false; stage = ""; emit()
        }.start()
        return true
    }
}
