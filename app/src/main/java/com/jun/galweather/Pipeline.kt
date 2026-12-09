package com.jun.galweather

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.max

/**
 * 수집 → 요약 → 알림의 실제 작업.
 * 정기 실행(WorkManager)과 화면에서 누르는 수동 실행이 같이 쓴다. 둘이 겹치지 않게 잠금을 건다.
 */
class Pipeline(private val ctx: Context, private val progress: (String) -> Unit = {}) {

    private val prefs = Prefs(ctx)
    private val db = Db(ctx)

    /** quickHours > 0: 빠른 확인 / force: 지금 갱신 / 둘 다 아니면 정기 실행 */
    fun runGallery(g: Gallery, force: Boolean, quickHours: Int = 0) {
        val st = prefs.state(g)
        val dc = DcClient(g.type, g.id)
        val now = System.currentTimeMillis()
        val intervalMs = prefs.reportIntervalHours * Db.HOUR
        try {
            collect(st, dc, g.key, now, intervalMs)
            st.lastCollectAt = now
            if (prefs.rankOn) {
                try {
                    progress("실북갤 순위 확인 중")
                    val (prev, cur) = RankTracker(db).record(g, now)
                    if (prev != null && prefs.rankNotify) maybeNotifyRank(g, prev, cur)
                } catch (e: Exception) { /* 순위표를 못 받아도 요약은 계속 */ }
            }
            if (prefs.trendOn) {
                try {
                    progress("화제 흐름 갱신 중")
                    val quiet = TrendTracker(prefs, db, g, progress).update(now, st.coverageStart)
                    for (issue in quiet) notifyQuietIssue(g, issue)
                } catch (e: Exception) { /* 화제 추적 실패가 요약을 막지 않게 */ }
            }
            val due = now - st.lastReportAt >= intervalMs - 10 * 60_000L
            if (quickHours > 0) {
                // 빠른 확인: 최근 몇 시간만 따로 요약. 정기 요약 일정에는 영향 없음
                val windowMs = quickHours * Db.HOUR
                val report = Analyzer(prefs, g, st, db, dc, progress).buildReport(now - windowMs, now).put("quick", true)
                db.insertReport(g.key, now - windowMs, now, report.toString())
                st.lastError = if (report.optBoolean("llmOk")) "" else report.optString("llmError")
            } else if (force || due) {
                val report = Analyzer(prefs, g, st, db, dc, progress).buildReport(now - intervalMs, now)
                db.insertReport(g.key, now - intervalMs, now, report.toString())
                st.lastReportAt = now
                st.lastError = if (report.optBoolean("llmOk")) "" else report.optString("llmError")
                if (!force) maybeNotify(g, report)
                if (report.optBoolean("cleanEval")) {
                    val clean = report.optBoolean("clean")
                    if (clean && !st.wasClean && prefs.cleanNotify) notifyClean(g, report)
                    st.wasClean = clean
                }
            } else {
                st.lastError = ""
            }
        } catch (e: Exception) {
            st.lastError = "수집 실패: ${e.message ?: e.javaClass.simpleName}" // 다음 실행에서 이어서 따라잡는다
        }
    }

    fun cleanup() = db.cleanup(System.currentTimeMillis())

    /** 질문하기 전에 최신 글만 따라잡기 (요약은 만들지 않음) */
    fun refreshPosts(g: Gallery) {
        val st = prefs.state(g)
        val now = System.currentTimeMillis()
        collect(st, DcClient(g.type, g.id), g.key, now, prefs.reportIntervalHours * Db.HOUR)
        st.lastCollectAt = now
    }

    private fun collect(st: GalleryState, dc: DcClient, gallery: String, now: Long, intervalMs: Long) {
        val last = st.lastSeenNo
        var maxNo = last
        var oldestDate = Long.MAX_VALUE
        for (page in 1..MAX_PAGES) {
            progress("새 글 목록 가져오는 중 (${page}쪽)")
            val posts = dc.fetchList(page)
            if (posts.isEmpty()) break
            db.upsertPosts(gallery, posts)
            maxNo = max(maxNo, posts.maxOf { it.no })
            oldestDate = minOf(oldestDate, posts.minOf { it.dateMs })
            if (last == 0L) {
                if (oldestDate <= now - intervalMs) break // 첫 실행: 보고 주기 한 번만큼 채운다
            } else if (posts.minOf { it.no } <= last) {
                break
            }
        }
        if (st.coverageStart == 0L && oldestDate != Long.MAX_VALUE) st.coverageStart = oldestDate
        progress("념글 확인 중")
        try { db.upsertPosts(gallery, dc.fetchList(1, concept = true)) } catch (e: Exception) {}
        if (maxNo > last) st.lastSeenNo = maxNo
    }

    /** 화제가 정점의 10% 아래로 잠잠해졌을 때 ('잠잠할 때' 알림을 켠 경우만) */
    private fun notifyQuietIssue(g: Gallery, issue: Issue) {
        if (prefs.notifyMode != "calm" && prefs.notifyMode != "both") return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val name = TrendTracker.displayName(issue, prefs.trendShowKeywords)
        val id = (g.notifyId xor (issue.id.toInt() * 31 + 7)) and 0x7fffffff
        val pi = PendingIntent.getActivity(
            ctx, id,
            Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(MainActivity.EXTRA_GALLERY, g.key),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(ctx, App.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("갤 날씨 · ${g.name}")
            .setContentText("‘$name’ 화제가 정점의 10% 아래로 잠잠해졌어요.")
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        try { NotificationManagerCompat.from(ctx).notify(id, n) } catch (e: SecurityException) {}
    }

    /** 부정적인 글이 거의 없고 게임·세계관 글이 대부분이 된 순간 */
    private fun notifyClean(g: Gallery, r: JSONObject) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val id = (g.notifyId xor 0x3c3c) and 0x7fffffff
        val pi = PendingIntent.getActivity(
            ctx, id,
            Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(MainActivity.EXTRA_GALLERY, g.key),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = "게임·세계관 글이 ${r.optDouble("contentPct").toInt()}%, 부정적인 글은 ${r.optDouble("negPct").toInt()}%예요. 지금 들어가기 좋아요."
        val n = NotificationCompat.Builder(ctx, App.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("갤 날씨 · ${g.name} 맑음 ☀")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        try { NotificationManagerCompat.from(ctx).notify(id, n) } catch (e: SecurityException) {}
    }

    /** 기준 순위(상위 N위) 안으로 들어오거나 밖으로 나갔을 때만 */
    private fun maybeNotifyRank(g: Gallery, prev: RankPoint, cur: RankPoint) {
        val top = prefs.rankTop
        val wasIn = prev.rank in 1..top
        val isIn = cur.rank in 1..top
        if (wasIn == isIn) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val text = if (isIn) "실북갤 ${top}위 안으로 들어왔어요 (지금 ${cur.rank}위)"
        else "실북갤 ${top}위 밖으로 나갔어요 (" + (if (cur.rank > 0) "지금 ${cur.rank}위)" else "지금 순위표 밖)")
        val id = (g.notifyId xor 0x5a5a) and 0x7fffffff
        val pi = PendingIntent.getActivity(
            ctx, id,
            Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(MainActivity.EXTRA_GALLERY, g.key),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(ctx, App.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("갤 날씨 · ${g.name}")
            .setContentText(text)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        try { NotificationManagerCompat.from(ctx).notify(id, n) } catch (e: SecurityException) {}
    }

    private fun maybeNotify(g: Gallery, report: JSONObject) {
        val sevHigh = report.optInt("sevLevel", -1) >= 2
        val calm = report.optString("state") == "calm"
        val send = when (prefs.notifyMode) {
            "calm" -> calm
            "hot" -> sevHigh
            "both" -> calm || sevHigh
            else -> false
        }
        if (!send) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        // 알림 문구에는 내용을 넣지 않는다. 상태만 담담하게.
        val text = when {
            sevHigh && prefs.gentle -> "분위기가 평소보다 조금 날카로운 편이에요. 요약은 순하게 정리해뒀어요."
            sevHigh -> "분위기 지표가 평소보다 높아요. 요약을 확인할 수 있어요."
            else -> "지금은 잠잠해요. 요약이 준비됐어요."
        }
        val pi = PendingIntent.getActivity(
            ctx, g.notifyId,
            Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(MainActivity.EXTRA_GALLERY, g.key),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(ctx, App.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("갤 날씨 · ${g.name}")
            .setContentText(text)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        try { NotificationManagerCompat.from(ctx).notify(g.notifyId, n) } catch (e: SecurityException) {}
    }

    companion object {
        private const val MAX_PAGES = 20
        /** 정기 실행과 수동 실행이 동시에 돌지 않게 */
        val lock = ReentrantLock()
    }
}

/**
 * 화면에서 누르는 '지금 갱신' / '빠른 확인'.
 * WorkManager 대기열을 거치지 않고 바로 실행해서, 시스템이 작업을 미루느라 버튼이 막히는 일이 없게 한다.
 */
object ManualRun {
    interface Listener { fun onManualRunChanged(running: Boolean, stage: String) }

    @Volatile var running = false; private set
    @Volatile var stage = ""; private set
    private val listeners = mutableSetOf<Listener>()
    private val main = Handler(Looper.getMainLooper())

    fun addListener(l: Listener) { listeners += l; l.onManualRunChanged(running, stage) }
    fun removeListener(l: Listener) { listeners -= l }

    private fun emit() {
        val r = running; val s = stage
        main.post { listeners.toList().forEach { it.onManualRunChanged(r, s) } }
    }

    /** 이미 실행 중이면 false */
    fun start(context: Context, g: Gallery, quickHours: Int): Boolean {
        if (running) return false
        running = true
        stage = "시작하는 중"
        emit()
        val app = context.applicationContext
        Thread {
            try {
                if (!Pipeline.lock.tryLock()) {
                    stage = "정기 수집이 끝나길 기다리는 중"; emit()
                    Pipeline.lock.lock()
                }
                try {
                    Pipeline(app) { stage = it; emit() }.runGallery(g, force = true, quickHours = quickHours)
                } finally {
                    Pipeline.lock.unlock()
                }
            } catch (e: Exception) {
                Prefs(app).state(g).lastError = "실행 실패: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                running = false
                stage = ""
                emit()
            }
        }.start()
        return true
    }
}
