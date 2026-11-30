package com.jun.galweather

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * 1시간마다 실행: 켜진 갤러리마다 새 글 수집 → (보고 주기가 됐으면) 요약 → 알림.
 * 수집은 "마지막으로 본 글 번호" 이후를 전부 따라가므로, 실행이 늦어져도 빠지는 글이 없다.
 */
class CollectWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val prefs = Prefs(applicationContext)
        // 화면에서 수동 실행 중이면 이번 회차는 건너뜀 (다음 시간에 이어서 따라잡음)
        if (!Pipeline.lock.tryLock()) return@withContext Result.success()
        try {
            val p = Pipeline(applicationContext)
            for (g in prefs.enabledGalleries) {
                if (isStopped) break
                p.runGallery(g, force = false)
            }
            p.cleanup()
        } finally {
            Pipeline.lock.unlock()
        }
        Result.success()
    }

    companion object {
        private const val PERIODIC = "collect_periodic"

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

        /** 켜진 갤러리가 하나라도 있으면 정기 실행, 없으면 중지. 예전 버전의 수동 작업 대기열도 정리 */
        fun sync(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork("collect_now")
            if (Prefs(context).enabledGalleries.isEmpty()) cancel(context) else schedule(context)
        }
    }
}
