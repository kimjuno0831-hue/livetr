package com.jun.galweather

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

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

class Db(context: Context) : SQLiteOpenHelper(context, "galweather.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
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

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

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
    }

    companion object {
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR
    }
}
