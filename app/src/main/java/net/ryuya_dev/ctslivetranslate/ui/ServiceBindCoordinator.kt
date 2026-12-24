package net.ryuya_dev.ctslivetranslate.ui

import java.util.concurrent.atomic.AtomicBoolean

/** サービスの接続と待機登録を直列化し、タイマー操作や処理の実行はロックの外で行う。 */
internal class ServiceBindCoordinator<S : Any>(
    private val scheduleTimeout: (Long, () -> Unit) -> () -> Unit,
    private val executeWork: (() -> Unit) -> Unit,
) {
    private class Waiter(private val onComplete: () -> Unit) {
        private val completed = AtomicBoolean()
        // 待機リストにある間だけロック内で設定し、取り出した後は変更しない。
        var cancelTimeout: (() -> Unit)? = null

        fun completeOnce() {
            if (completed.compareAndSet(false, true)) onComplete()
        }
    }

    private val lock = Any()
    private var currentService: S? = null
    private val pendingWaiters = mutableSetOf<Waiter>()

    fun current(): S? = synchronized(lock) { currentService }

    fun trigger(waitForServiceTimeoutMs: Long, work: (S) -> Unit, onComplete: (() -> Unit)? = null) {
        val waiter = onComplete?.let(::Waiter)
        val service = synchronized(lock) {
            if (currentService == null && waiter != null && waitForServiceTimeoutMs > 0L) {
                pendingWaiters.add(waiter)
            }
            currentService
        }
        when {
            service != null -> dispatch(service, work, listOfNotNull(waiter))
            waiter == null -> return
            waitForServiceTimeoutMs <= 0L -> waiter.completeOnce()
            else -> startTimeout(waiter, waitForServiceTimeoutMs)
        }
    }

    private fun startTimeout(waiter: Waiter, delayMs: Long) {
        fun timeout() {
            // 接続側が取り出した後は、処理の終了まで完了通知を送らない。
            if (synchronized(lock) { pendingWaiters.remove(waiter) }) waiter.completeOnce()
        }

        val cancel = try {
            scheduleTimeout(delayMs, ::timeout)
        } catch (_: Throwable) {
            timeout()
            return
        }
        synchronized(lock) {
            if (waiter in pendingWaiters) {
                waiter.cancelTimeout = cancel
                return
            }
        }
        // 予約中に接続またはタイムアウトが先に発生した場合は、その場で取り消す。
        runCatching { cancel() }
    }

    fun onServiceBind(service: S, work: (S) -> Unit) {
        val waiters = synchronized(lock) {
            currentService = service
            pendingWaiters.toList().also { pendingWaiters.clear() }
        }
        waiters.forEach { runCatching { it.cancelTimeout?.invoke() } }
        dispatch(service, work, waiters)
    }

    fun onServiceDied(service: S): Boolean = synchronized(lock) {
        if (currentService !== service) return@synchronized false
        currentService = null
        true
    }

    private fun dispatch(service: S, work: (S) -> Unit, waiters: List<Waiter>) {
        fun complete() {
            waiters.forEach { runCatching { it.completeOnce() } }
        }
        try {
            executeWork {
                try {
                    work(service)
                } finally {
                    complete()
                }
            }
        } catch (_: Throwable) {
            // ワーカーへの投入に失敗しても、受信処理を待機状態に残さない。
            complete()
        }
    }
}
