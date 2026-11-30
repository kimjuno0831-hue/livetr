package com.jun.galweather

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * 1시간마다 실행: 새 글 수집 → (보고 주기가 됐으면) 리포트 생성 → 알림.
 * 수집은 "마지막으로 본 글 번호" 이후를 전부 따라가므로, 실행이 늦어져도 빠지는 글이 없다.
 */
class CollectWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val prefs = Prefs(applicationContext)
        val forceKey = inputData.getString(KEY_FORCE)
        val targets = if (forceKey != null) listOfNotNull(Galleries.byKey(forceKey)) else prefs.enabledGalleries
        val db = Db(applicationContext)
        val quickHours = inputData.getInt(KEY_QUICK_HOURS, 0)
        for (g in targets) runGallery(prefs, db, g, force = forceKey != null, quickHours = quickHours)
        db.cleanup(System.currentTimeMillis())
        Result.success()
    }

    private fun runGallery(prefs: Prefs, db: Db, g: Gallery, force: Boolean, quickHours: Int = 0) {
        val st = prefs.state(g)
        val dc = DcClient(g.type, g.id)
        val now = System.currentTimeMillis()
        val intervalMs = prefs.reportIntervalHours * Db.HOUR
        try {
            collect(st, db, dc, g.key, now, intervalMs)
            st.lastCollectAt = now
            val due = now - st.lastReportAt >= intervalMs - 10 * 60_000L
            if (quickHours > 0) {
                // 빠른 확인: 최근 몇 시간만 따로 요약. 정기 요약 일정에는 영향 없음
                val windowMs = quickHours * Db.HOUR
                val analyzer = Analyzer(prefs, g, st, db, dc) { Log.d(TAG, it) }
                val report = analyzer.buildReport(now - windowMs, now).put("quick", true)
                db.insertReport(g.key, now - windowMs, now, report.toString())
                st.lastError = if (report.optBoolean("llmOk")) "" else report.optString("llmError")
            } else if (force || due) {
                val analyzer = Analyzer(prefs, g, st, db, dc) { Log.d(TAG, it) }
                val report = analyzer.buildReport(now - intervalMs, now)
                db.insertReport(g.key, now - intervalMs, now, report.toString())
                st.lastReportAt = now
                st.lastError = if (report.optBoolean("llmOk")) "" else report.optString("llmError")
                if (!force) maybeNotify(prefs, g, report)
            } else {
                st.lastError = ""
            }
        } catch (e: Exception) {
            Log.w(TAG, "collect failed ${g.id}", e)
            st.lastError = "수집 실패: ${e.message ?: e.javaClass.simpleName}" // 다음 정기 실행에서 이어서 따라잡는다
        }
    }

    private fun collect(st: GalleryState, db: Db, dc: DcClient, gallery: String, now: Long, intervalMs: Long) {
        val last = st.lastSeenNo
        var maxNo = last
        var oldestDate = Long.MAX_VALUE
        for (page in 1..MAX_PAGES) {
            val posts = dc.fetchList(page)
            if (posts.isEmpty()) break
            db.upsertPosts(gallery, posts)
            maxNo = max(maxNo, posts.maxOf { it.no })
            oldestDate = minOf(oldestDate, posts.minOf { it.dateMs })
            if (last == 0L) {
                // 첫 실행: 보고 주기 한 번만큼 거슬러 올라가 채운다
                if (oldestDate <= now - intervalMs) break
            } else if (posts.minOf { it.no } <= last) {
                break
            }
        }
        if (st.coverageStart == 0L && oldestDate != Long.MAX_VALUE) st.coverageStart = oldestDate
        // 념글 목록: 추천 수 갱신 + 념글 표시
        try { db.upsertPosts(gallery, dc.fetchList(1, concept = true)) } catch (e: Exception) { Log.w(TAG, "concept", e) }
        if (maxNo > last) st.lastSeenNo = maxNo
    }

    private fun maybeNotify(prefs: Prefs, g: Gallery, report: org.json.JSONObject) {
        val state = report.optString("state")
        val sevHigh = report.optInt("sevLevel", -1) >= 2
        val calm = state == "calm"
        val send = when (prefs.notifyMode) {
            "calm" -> calm
            "hot" -> sevHigh
            "both" -> calm || sevHigh
            else -> false
        }
        if (!send) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) return

        // 알림 문구에는 내용을 넣지 않는다. 상태만 담담하게.
        val text = when {
            sevHigh && prefs.gentle -> "분위기가 평소보다 조금 날카로운 편이에요. 요약은 순하게 정리해뒀어요."
            sevHigh -> "분위기 지표가 평소보다 높아요. 요약을 확인할 수 있어요."
            else -> "지금은 잠잠해요. 요약이 준비됐어요."
        }
        val pi = PendingIntent.getActivity(
            applicationContext, g.notifyId,
            Intent(applicationContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(MainActivity.EXTRA_GALLERY, g.key),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(applicationContext, App.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("갤 날씨 · ${g.name}")
            .setContentText(text)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        try { NotificationManagerCompat.from(applicationContext).notify(g.notifyId, n) } catch (e: SecurityException) {}
    }

    companion object {
        private const val TAG = "GalWeather"
        private const val MAX_PAGES = 20
        const val KEY_FORCE = "force"
        const val KEY_QUICK_HOURS = "quick_hours"
        private const val PERIODIC = "collect_periodic"
        private const val NOW = "collect_now"

        private val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        fun schedule(context: Context, replace: Boolean = false) {
            val req = PeriodicWorkRequestBuilder<CollectWorker>(1, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC,
                if (replace) ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE else ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(PERIODIC)
        }

        /** 보고 있는 갤러리 하나만 바로 수집·요약 */
        fun runNow(context: Context, g: Gallery, quickHours: Int = 0) {
            val req = OneTimeWorkRequestBuilder<CollectWorker>()
                .setConstraints(constraints)
                .setInputData(workDataOf(KEY_FORCE to g.key, KEY_QUICK_HOURS to quickHours))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(NOW, ExistingWorkPolicy.KEEP, req)
        }

        /** 켜진 갤러리가 하나라도 있으면 정기 실행, 없으면 중지 */
        fun sync(context: Context) {
            if (Prefs(context).enabledGalleries.isEmpty()) cancel(context) else schedule(context)
        }

        const val NOW_WORK_NAME = NOW
    }
}
