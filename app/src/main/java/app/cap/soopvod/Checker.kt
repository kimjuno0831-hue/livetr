package app.cap.soopvod

import android.content.Context
import java.util.concurrent.atomic.AtomicBoolean

/** 실제 확인 작업 (알람·WorkManager·버튼 모두 여기로) */
object Checker {
    private val running = AtomicBoolean(false)

    private const val HOT_AFTER_END = 3 * 60 * 60 * 1000L   // 방송 종료 후 3시간 동안 자주 확인
    private const val HOT_AFTER_FOUND = 20 * 60 * 1000L     // 찾은 뒤에도 20분은 더 (다시보기가 여러 개로 나뉠 때)

    /** 이미 돌고 있으면 false */
    fun run(c: Context): Boolean {
        if (!Store.enabled(c)) return false
        if (!running.compareAndSet(false, true)) return false
        try {
            for (id in Store.streamers(c)) checkOne(c, id)
            Store.setLastCheck(c, System.currentTimeMillis())
        } finally {
            running.set(false)
        }
        return true
    }

    /** 방제에 키워드가 있으면 알림 (한 방송에서 같은 키워드는 한 번만) */
    private fun checkKeywords(c: Context, id: String, title: String, kws: List<String>) {
        if (kws.isEmpty() || title.isBlank()) return
        val norm = { x: String -> x.lowercase().filterNot { it.isWhitespace() } }
        val t = norm(title)
        val matched = kws.filter { k -> norm(k).let { it.isNotEmpty() && t.contains(it) } }
        if (matched.isEmpty()) return
        val hit = Store.kwHit(c, id)
        val newOnes = matched.filter { it !in hit }
        if (newOnes.isEmpty()) return
        hit.addAll(newOnes)
        Store.setKwHit(c, id, hit)
        Notifier.keyword(c, id, title, newOnes)
        Store.log(c, "$id 방제 키워드 [${newOnes.joinToString(", ")}]: $title")
    }

    private fun checkOne(c: Context, id: String) {
        val now = System.currentTimeMillis()

        // 1) 방송 상태 (빠른 확인 모드거나 방제 키워드가 있을 때)
        val kws = Store.keywords(c)
        val info = if (Store.smart(c) || kws.isNotEmpty()) Soop.liveInfo(id) else null
        if (info != null) {
            Store.saveLiveInfo(c, id, info)
            when (info.live) {
                true -> checkKeywords(c, id, info.title, kws)
                false -> Store.setKwHit(c, id, emptySet())
                null -> {}
            }
        }
        if (info != null && Store.smart(c)) {
            when (info.live) {
                true -> if (!Store.wasLive(c, id)) {
                    Store.setWasLive(c, id, true)
                    Store.log(c, "$id 방송 시작 감지")
                }
                false -> if (Store.wasLive(c, id)) {
                    Store.setWasLive(c, id, false)
                    Store.setHotUntil(c, id, now + HOT_AFTER_END)
                    Store.log(c, "$id 방송 종료 감지 → 다시보기 나올 때까지 자주 확인")
                }
                null -> {}
            }
        }

        // 2) 다시보기 목록
        val vods = try {
            Soop.latestReplays(id)
        } catch (e: Exception) {
            Store.log(c, "$id 확인 실패: ${e.message}")
            return
        }
        val seen = Store.seen(c, id)

        if (!Store.isInit(c, id)) {
            seen.addAll(vods.map { it.no })
            Store.setSeen(c, id, seen)
            Store.setInit(c, id)
            Store.log(c, "$id 등록 완료 (기존 다시보기 ${vods.size}개는 건너뜀)")
            return
        }

        val minSeen = seen.mapNotNull { it.toLongOrNull() }.minOrNull()
        val fresh = vods.filter { v ->
            v.no !in seen && (minSeen == null || (v.no.toLongOrNull() ?: 0L) > minSeen)
        }.reversed()

        for (v in fresh) {
            val sent = Store.autoSend(c) && Handoff.send(c, v.url)
            Notifier.newVod(c, id, v, sent)
            Store.log(c, "$id 새 다시보기: ${v.title} → " + if (sent) "보냄" else "알림만")
            seen.add(v.no)
            Store.setSeen(c, id, seen)
            if (sent) Thread.sleep(4000)
        }
        if (fresh.isNotEmpty() && !Store.wasLive(c, id)) {
            Store.setHotUntil(c, id, now + HOT_AFTER_FOUND)
        }
    }
}
