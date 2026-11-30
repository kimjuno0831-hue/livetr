package com.jun.galweather

import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/** 본문 + 댓글 (요약에 넣을 상위 글용) */
data class PostDetail(val body: String, val comments: List<String>, val reco: Int?, val replies: Int?)

/**
 * 디시인사이드 PC 웹 페이지를 읽어오는 클라이언트.
 * 요청 사이에 간격을 둬서 서버에 부담을 주지 않는다.
 */
class DcClient(private val galleryType: String, private val galleryId: String) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val prefix = when (galleryType) {
        "major" -> "https://gall.dcinside.com/board"
        "mini" -> "https://gall.dcinside.com/mini/board"
        else -> "https://gall.dcinside.com/mgallery/board"
    }
    private val gallTypeCode = when (galleryType) {
        "major" -> "G"
        "mini" -> "MI"
        else -> "M"
    }

    private var lastRequestAt = 0L

    private fun politeWait() {
        val gap = System.currentTimeMillis() - lastRequestAt
        if (gap < MIN_GAP_MS) Thread.sleep(MIN_GAP_MS - gap)
        lastRequestAt = System.currentTimeMillis()
    }

    private fun get(url: String, referer: String? = null): String {
        politeWait()
        val req = Request.Builder().url(url)
            .header("User-Agent", UA)
            .header("Accept-Language", "ko-KR,ko;q=0.9")
            .apply { if (referer != null) header("Referer", referer) }
            .build()
        http.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IOException("디시 응답 오류 ${res.code} ($url)")
            return res.body?.string() ?: throw IOException("빈 응답")
        }
    }

    fun listUrl(page: Int, concept: Boolean): String =
        "$prefix/lists/?id=$galleryId&list_num=100&page=$page" + if (concept) "&exception_mode=recommend" else ""

    fun viewUrl(no: Long): String = "$prefix/view/?id=$galleryId&no=$no"

    /** 목록 한 페이지. 공지·설문·광고 줄은 빠진다. */
    fun fetchList(page: Int, concept: Boolean = false): List<Post> =
        parseList(get(listUrl(page, concept)), concept)

    /** 글 본문과 댓글 일부. 실패하면 null. */
    fun fetchDetail(no: Long, maxComments: Int = 15): PostDetail? {
        val url = viewUrl(no)
        val doc = try { Jsoup.parse(get(url)) } catch (e: Exception) { return null }
        val body = doc.selectFirst("div.write_div")?.text()?.trim().orEmpty()
        val reco = doc.selectFirst("p.up_num")?.text()?.filter { it.isDigit() }?.toIntOrNull()
        val token = doc.selectFirst("input#e_s_n_o")?.attr("value").orEmpty()
        val comments = if (token.isNotEmpty()) fetchComments(no, token, url, maxComments) else emptyList()
        return PostDetail(body.take(800), comments, reco, null)
    }

    private fun fetchComments(no: Long, token: String, referer: String, max: Int): List<String> {
        return try {
            politeWait()
            val form = FormBody.Builder()
                .add("id", galleryId).add("no", no.toString())
                .add("cmt_id", galleryId).add("cmt_no", no.toString())
                .add("e_s_n_o", token).add("comment_page", "1")
                .add("sort", "").add("prevCnt", "").add("board_type", "")
                .add("_GALLTYPE_", gallTypeCode)
                .build()
            val req = Request.Builder().url("https://gall.dcinside.com/board/comment/")
                .post(form)
                .header("User-Agent", UA)
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Referer", referer)
                .build()
            val text = http.newCall(req).execute().use { it.body?.string().orEmpty() }
            val arr = JSONObject(text).optJSONArray("comments") ?: return emptyList()
            val out = ArrayList<String>()
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                if (c.optString("nicktype") == "COMMENT_BOY") continue // 댓글돌이(광고)
                val memo = Jsoup.parse(c.optString("memo")).text().trim()
                if (memo.isEmpty()) continue
                out += memo.take(150)
                if (out.size >= max) break
            }
            out
        } catch (e: Exception) {
            emptyList()
        }
    }

    companion object {
        private const val MIN_GAP_MS = 1500L
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private val KST: TimeZone = TimeZone.getTimeZone("Asia/Seoul")

        fun parseList(html: String, concept: Boolean): List<Post> = parseList(Jsoup.parse(html), concept)

        fun parseList(doc: Document, concept: Boolean): List<Post> {
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA).apply { timeZone = KST }
            val out = ArrayList<Post>()
            for (tr in doc.select("tr.ub-content")) {
                val numText = tr.selectFirst("td.gall_num")?.text()?.trim().orEmpty()
                val no = numText.toLongOrNull() ?: continue // 설문/AD 는 번호가 숫자가 아님
                // 마이너 갤 공지는 번호가 숫자라서 따로 걸러야 한다 (예전 날짜가 섞여 들어오는 원인)
                val subject = tr.selectFirst("td.gall_subject")?.text()?.trim().orEmpty()
                if (tr.attr("data-type") == "icon_notice" || subject == "공지" || subject == "설문" ||
                    subject == "AD" || subject == "이슈") continue
                val titleA = tr.selectFirst("td.gall_tit a") ?: continue
                val title = titleA.ownText().trim().ifEmpty { titleA.text().trim() }
                val replies = tr.selectFirst("td.gall_tit .reply_num")?.text()
                    ?.filter { it.isDigit() }?.toIntOrNull() ?: 0
                val writerTd = tr.selectFirst("td.gall_writer")
                val nick = writerTd?.attr("data-nick").orEmpty()
                val uid = writerTd?.attr("data-uid").orEmpty().ifEmpty { writerTd?.attr("data-ip").orEmpty() }
                val dateAttr = tr.selectFirst("td.gall_date")?.attr("title").orEmpty()
                val dateMs = try { fmt.parse(dateAttr)?.time } catch (e: Exception) { null } ?: continue
                val views = tr.selectFirst("td.gall_count")?.text()?.filter { it.isDigit() }?.toIntOrNull() ?: 0
                val reco = tr.selectFirst("td.gall_recommend")?.text()?.filter { it.isDigit() }?.toIntOrNull() ?: 0
                val head = subject
                out += Post(no, head, title, nick, uid, dateMs, views, reco, replies, concept)
            }
            return out
        }
    }
}
