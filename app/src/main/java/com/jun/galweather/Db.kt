package com.jun.galweather

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray

data class Post(
    val no: Long,
    val head: String,      // 말머리
    val title: String,
    val writer: String,    // 닉네임 (요약에는 넘기지 않음, 도배 판단용)
    val uid: String,       // 고닉 아이디 또는 유동 IP 앞자리
    val dateMs: Long,
    val views: Int,
    val reco: Int,
    val replies: Int,
    val isConcept: Boolean // 념글 여부
)

/** 자동으로 찾아낸 화제 하나 */
data class Issue(
    val id: Long,
    val gallery: String,
    val created: Long,
    val startDay: Int,          // 한국 시간 기준 날짜 번호 (Db.dayOf)
    val tokens: List<String>,   // 이 화제를 가리키는 단어 묶음
    val name: String,           // 제미나이가 붙인 중립적인 이름 (없으면 빈 문자열)
    val nameTokens: List<String>,
    val hidden: Boolean,        // 숨길 주제·스포일러에 해당
    val status: String,         // active / quiet / ended
    val quietDay: Int,          // 잠잠해진 날 (-1 = 아직)
    val notifiedQuiet: Boolean
)

class Db(context: Context) : SQLiteOpenHelper(context, "galweather.db", null, 3) {

    override fun onCreate(db: SQLiteDatabase) {
        createV1(db)
        createV2(db)
        createV3(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createV2(db)
        if (oldVersion < 3) createV3(db)
    }

    private fun createV3(db: SQLiteDatabase) {
        // 실북갤 순위 기록 (rank = -1 이면 순위표에 없음)
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS rank_hist(
                gallery TEXT NOT NULL, ts INTEGER NOT NULL, rank INTEGER NOT NULL,
                list_size INTEGER NOT NULL, dc_change INTEGER DEFAULT 0, PRIMARY KEY(gallery, ts))"""
        )
    }

    private fun createV2(db: SQLiteDatabase) {
        // 날짜별 단어 빈도 (글 하나에 같은 단어가 여러 번 나와도 1로 센다)
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS token_day(
                gallery TEXT NOT NULL, day INTEGER NOT NULL, token TEXT NOT NULL, n INTEGER NOT NULL,
                PRIMARY KEY(gallery, day, token))"""
        )
        db.execSQL("CREATE TABLE IF NOT EXISTS day_total(gallery TEXT NOT NULL, day INTEGER NOT NULL, n INTEGER NOT NULL, PRIMARY KEY(gallery, day))")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS issues(
                id INTEGER PRIMARY KEY AUTOINCREMENT, gallery TEXT NOT NULL, created INTEGER, start_day INTEGER,
                tokens TEXT, name TEXT DEFAULT '', name_tokens TEXT DEFAULT '[]', hidden INTEGER DEFAULT 0,
                status TEXT DEFAULT 'active', quiet_day INTEGER DEFAULT -1, notified_quiet INTEGER DEFAULT 0)"""
        )
        db.execSQL("CREATE TABLE IF NOT EXISTS issue_day(issue_id INTEGER NOT NULL, day INTEGER NOT NULL, n INTEGER NOT NULL, PRIMARY KEY(issue_id, day))")
    }

    private fun createV1(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE posts(
                gallery TEXT NOT NULL, no INTEGER NOT NULL, head TEXT, title TEXT, writer TEXT, uid TEXT,
                date_ms INTEGER, views INTEGER, reco INTEGER, replies INTEGER, concept INTEGER DEFAULT 0,
                PRIMARY KEY(gallery, no))"""
        )
        db.execSQL("CREATE INDEX idx_posts_date ON posts(gallery, date_ms)")
        db.execSQL(
            """CREATE TABLE reports(
                id INTEGER PRIMARY KEY AUTOINCREMENT, gallery TEXT, created INTEGER,
                start_ms INTEGER, end_ms INTEGER, json TEXT)"""
        )
    }

    /** 새 글은 넣고, 이미 있는 글은 조회수·추천·댓글 수만 갱신 (념글 표시는 한 번 붙으면 유지) */
    fun upsertPosts(gallery: String, posts: List<Post>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (p in posts) {
                val cv = ContentValues().apply {
                    put("gallery", gallery); put("no", p.no); put("head", p.head); put("title", p.title)
                    put("writer", p.writer); put("uid", p.uid); put("date_ms", p.dateMs)
                    put("views", p.views); put("reco", p.reco); put("replies", p.replies)
                    put("concept", if (p.isConcept) 1 else 0)
                }
                val id = db.insertWithOnConflict("posts", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                if (id == -1L) {
                    val upd = ContentValues().apply {
                        put("views", p.views); put("reco", p.reco); put("replies", p.replies)
                        if (p.title.isNotEmpty()) put("title", p.title)
                    }
                    db.update("posts", upd, "gallery=? AND no=?", arrayOf(gallery, p.no.toString()))
                    if (p.isConcept) {
                        db.execSQL("UPDATE posts SET concept=1 WHERE gallery=? AND no=?", arrayOf(gallery, p.no))
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun postsBetween(gallery: String, fromMs: Long, toMs: Long): List<Post> {
        val out = ArrayList<Post>()
        readableDatabase.rawQuery(
            "SELECT no, head, title, writer, uid, date_ms, views, reco, replies, concept FROM posts " +
                "WHERE gallery=? AND date_ms>=? AND date_ms<? ORDER BY no",
            arrayOf(gallery, fromMs.toString(), toMs.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out += Post(
                    c.getLong(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getString(3) ?: "",
                    c.getString(4) ?: "", c.getLong(5), c.getInt(6), c.getInt(7), c.getInt(8), c.getInt(9) == 1
                )
            }
        }
        return out
    }

    /** 시간 버킷별 글 수 (평소 수준 계산용) */
    fun hourlyCounts(gallery: String, fromMs: Long, toMs: Long): Map<Long, Int> {
        val out = HashMap<Long, Int>()
        readableDatabase.rawQuery(
            "SELECT date_ms / 3600000 AS h, COUNT(*) FROM posts WHERE gallery=? AND date_ms>=? AND date_ms<? GROUP BY h",
            arrayOf(gallery, fromMs.toString(), toMs.toString())
        ).use { c -> while (c.moveToNext()) out[c.getLong(0)] = c.getInt(1) }
        return out
    }

    fun insertReport(gallery: String, startMs: Long, endMs: Long, json: String): Long {
        val cv = ContentValues().apply {
            put("gallery", gallery); put("created", System.currentTimeMillis())
            put("start_ms", startMs); put("end_ms", endMs); put("json", json)
        }
        return writableDatabase.insert("reports", null, cv)
    }

    /** 최근 리포트 (최신순) — id, json */
    fun recentReports(gallery: String, limit: Int): List<Pair<Long, String>> {
        val out = ArrayList<Pair<Long, String>>()
        readableDatabase.rawQuery(
            "SELECT id, json FROM reports WHERE gallery=? ORDER BY id DESC LIMIT ?",
            arrayOf(gallery, limit.toString())
        ).use { c -> while (c.moveToNext()) out += c.getLong(0) to c.getString(1) }
        return out
    }

    /** v2 이전에 잘못 들어간 공지글 제거 + 남은 글 중 가장 오래된 시각 (평소 수준 계산 시작점 복구용) */
    fun repairNotices(gallery: String): Long {
        writableDatabase.delete("posts", "gallery=? AND head IN ('공지','설문','AD','이슈')", arrayOf(gallery))
        writableDatabase.delete("reports", "gallery=?", arrayOf(gallery))
        return readableDatabase.rawQuery("SELECT MIN(date_ms) FROM posts WHERE gallery=?", arrayOf(gallery)).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L
        }
    }

    fun cleanup(now: Long) {
        writableDatabase.delete("posts", "date_ms<?", arrayOf((now - 9L * DAY).toString()))
        writableDatabase.delete("reports", "created<?", arrayOf((now - 14L * DAY).toString()))
        val today = dayOf(now)
        // 단어 빈도: 평소 수준 계산에 쓰는 기간만 남긴다. 한 번만 나온 단어는 사흘 뒤 정리
        writableDatabase.delete("token_day", "day<?", arrayOf((today - 60).toString()))
        writableDatabase.delete("token_day", "day<? AND n<2", arrayOf((today - 3).toString()))
        writableDatabase.delete("day_total", "day<?", arrayOf((today - 60).toString()))
        writableDatabase.delete("rank_hist", "ts<?", arrayOf((now - 30L * DAY).toString()))
        // 끝난 화제는 넉 달 뒤 정리
        val old = readableDatabase.rawQuery(
            "SELECT id FROM issues WHERE (status='ended' AND quiet_day>=0 AND quiet_day<?) OR start_day<?",
            arrayOf((today - 120).toString(), (today - 240).toString())
        ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
        for (id in old) {
            writableDatabase.delete("issue_day", "issue_id=?", arrayOf(id.toString()))
            writableDatabase.delete("issues", "id=?", arrayOf(id.toString()))
        }
    }

    // ---------------- 실북갤 순위 ----------------

    fun insertRank(gallery: String, p: RankPoint) {
        writableDatabase.insertWithOnConflict("rank_hist", null, ContentValues().apply {
            put("gallery", gallery); put("ts", p.ts); put("rank", p.rank)
            put("list_size", p.listSize); put("dc_change", p.dcChange)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun rankHistory(gallery: String, fromMs: Long): List<RankPoint> =
        readableDatabase.rawQuery(
            "SELECT ts, rank, list_size, dc_change FROM rank_hist WHERE gallery=? AND ts>=? ORDER BY ts",
            arrayOf(gallery, fromMs.toString())
        ).use { c -> buildList { while (c.moveToNext()) add(RankPoint(c.getLong(0), c.getInt(1), c.getInt(2), c.getInt(3))) } }

    // ---------------- 화제 추적 ----------------

    fun hasDayTotal(gallery: String, day: Int): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM day_total WHERE gallery=? AND day=?", arrayOf(gallery, day.toString()))
            .use { it.moveToFirst() }

    /** 하루치 단어 빈도를 통째로 다시 쓴다 */
    fun replaceTokenDay(gallery: String, day: Int, counts: Map<String, Int>, total: Int) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("token_day", "gallery=? AND day=?", arrayOf(gallery, day.toString()))
            val st = db.compileStatement("INSERT INTO token_day(gallery, day, token, n) VALUES (?,?,?,?)")
            for ((t, n) in counts) {
                st.clearBindings()
                st.bindString(1, gallery); st.bindLong(2, day.toLong()); st.bindString(3, t); st.bindLong(4, n.toLong())
                st.executeInsert()
            }
            db.execSQL("INSERT OR REPLACE INTO day_total(gallery, day, n) VALUES (?,?,?)", arrayOf<Any>(gallery, day, total))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** 기간 안의 날짜 목록 (집계가 있는 날만) */
    fun daysWithTotals(gallery: String, fromDay: Int, toDay: Int): List<Int> =
        readableDatabase.rawQuery(
            "SELECT day FROM day_total WHERE gallery=? AND day>=? AND day<=? ORDER BY day",
            arrayOf(gallery, fromDay.toString(), toDay.toString())
        ).use { c -> buildList { while (c.moveToNext()) add(c.getInt(0)) } }

    /** 기간 안의 단어별 날짜별 빈도 */
    fun tokenCounts(gallery: String, fromDay: Int, toDay: Int): Map<String, MutableMap<Int, Int>> {
        val out = HashMap<String, MutableMap<Int, Int>>()
        readableDatabase.rawQuery(
            "SELECT token, day, n FROM token_day WHERE gallery=? AND day>=? AND day<=?",
            arrayOf(gallery, fromDay.toString(), toDay.toString())
        ).use { c ->
            while (c.moveToNext()) out.getOrPut(c.getString(0)) { HashMap() }[c.getInt(1)] = c.getInt(2)
        }
        return out
    }

    fun issues(gallery: String, includeEnded: Boolean = true): List<Issue> {
        val out = ArrayList<Issue>()
        readableDatabase.rawQuery(
            "SELECT id, gallery, created, start_day, tokens, name, name_tokens, hidden, status, quiet_day, notified_quiet " +
                "FROM issues WHERE gallery=?" + (if (includeEnded) "" else " AND status<>'ended'") + " ORDER BY id DESC",
            arrayOf(gallery)
        ).use { c ->
            while (c.moveToNext()) out += Issue(
                c.getLong(0), c.getString(1), c.getLong(2), c.getInt(3),
                jsonList(c.getString(4)), c.getString(5) ?: "", jsonList(c.getString(6)), c.getInt(7) == 1,
                c.getString(8) ?: "active", c.getInt(9), c.getInt(10) == 1
            )
        }
        return out
    }

    fun insertIssue(gallery: String, startDay: Int, tokens: List<String>): Long {
        val cv = ContentValues().apply {
            put("gallery", gallery); put("created", System.currentTimeMillis()); put("start_day", startDay)
            put("tokens", JSONArray(tokens).toString())
        }
        return writableDatabase.insert("issues", null, cv)
    }

    fun updateIssueTokens(id: Long, tokens: List<String>) {
        writableDatabase.update("issues", ContentValues().apply { put("tokens", JSONArray(tokens).toString()) },
            "id=?", arrayOf(id.toString()))
    }

    fun updateIssueStart(id: Long, startDay: Int) {
        writableDatabase.update("issues", ContentValues().apply { put("start_day", startDay) }, "id=?", arrayOf(id.toString()))
    }

    fun updateIssueName(id: Long, name: String, nameTokens: List<String>, hidden: Boolean) {
        writableDatabase.update("issues", ContentValues().apply {
            put("name", name); put("name_tokens", JSONArray(nameTokens).toString()); put("hidden", if (hidden) 1 else 0)
        }, "id=?", arrayOf(id.toString()))
    }

    fun updateIssueStatus(id: Long, status: String, quietDay: Int, notifiedQuiet: Boolean) {
        writableDatabase.update("issues", ContentValues().apply {
            put("status", status); put("quiet_day", quietDay); put("notified_quiet", if (notifiedQuiet) 1 else 0)
        }, "id=?", arrayOf(id.toString()))
    }

    fun replaceIssueDay(id: Long, day: Int, n: Int) {
        writableDatabase.execSQL("INSERT OR REPLACE INTO issue_day(issue_id, day, n) VALUES (?,?,?)", arrayOf<Any>(id, day, n))
    }

    fun issueDays(id: Long): Map<Int, Int> {
        val out = HashMap<Int, Int>()
        readableDatabase.rawQuery("SELECT day, n FROM issue_day WHERE issue_id=?", arrayOf(id.toString()))
            .use { c -> while (c.moveToNext()) out[c.getInt(0)] = c.getInt(1) }
        return out
    }

    private fun jsonList(s: String?): List<String> = try {
        val a = JSONArray(s ?: "[]")
        List(a.length()) { a.optString(it) }.filter { it.isNotEmpty() }
    } catch (e: Exception) { emptyList() }

    companion object {
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR
        private const val KST_OFFSET = 9 * HOUR

        /** 한국 시간 기준 날짜 번호 */
        fun dayOf(ms: Long): Int = Math.floorDiv(ms + KST_OFFSET, DAY).toInt()
        /** 그 날짜의 0시 (한국 시간) */
        fun dayStart(day: Int): Long = day * DAY - KST_OFFSET
    }
}
