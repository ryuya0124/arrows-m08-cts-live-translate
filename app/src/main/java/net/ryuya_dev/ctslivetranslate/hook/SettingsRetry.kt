package net.ryuya_dev.ctslivetranslate.hook

/** 未取得時の問い合わせをまとめる。長時間のサービス停止後にも再試行できるようにする。 */
internal class SettingsRetry(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private var attempts = 0
    private var nextAttempt = Long.MIN_VALUE

    @Synchronized
    fun tryAcquire(): Boolean {
        val now = nowMs()
        if (now < nextAttempt) return false
        if (++attempts == 3) {
            attempts = 0
            nextAttempt = now + 60_000L
        } else {
            nextAttempt = now + 5_000L
        }
        return true
    }
}
