package kr.ac.pbl.busdriver

/** 진주시 위치 갱신 지연과 단말 시계 오차를 승객 앱과 같은 기준으로 처리합니다. */
object GpsTiming {
    const val MAX_AGE_MS = 120_000L
    const val FUTURE_TOLERANCE_MS = 60_000L
    const val POLL_INTERVAL_MS = 5_000L
    fun isFresh(observedAt: Long, now: Long) = observedAt > 0 && now - observedAt in -FUTURE_TOLERANCE_MS..MAX_AGE_MS
    // 수신 시각이 아니라 API의 원래 측정 시각 기준으로 만료합니다.
    fun expiresIn(observedAt: Long, now: Long) =
        (observedAt + MAX_AGE_MS + 1 - now).coerceIn(1L, MAX_AGE_MS + FUTURE_TOLERANCE_MS + 1)
}
