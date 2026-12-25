package net.ryuya_dev.ctslivetranslate.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        runWithDeadline(pending::finish, ::scheduleTimeout) { complete ->
            VectorServiceHolder.initialize()
            VectorServiceHolder.triggerAutoHotReloadIfStale(waitForServiceTimeoutMs = TIMEOUT_MS, onComplete = complete)
        }
    }

    internal companion object {
        const val TIMEOUT_MS = 6_000L

        // メインスレッドや Vector の通信ワーカーが停止しても受信処理を完了させる。
        private val timer = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "CtsLiveTranslate-Receiver").apply { isDaemon = true }
        }.apply {
            removeOnCancelPolicy = true
            setKeepAliveTime(10, TimeUnit.SECONDS)
            allowCoreThreadTimeOut(true)
        }

        private fun scheduleTimeout(delayMs: Long, timeout: () -> Unit): () -> Unit {
            val future = timer.schedule(timeout, delayMs, TimeUnit.MILLISECONDS)
            return { future.cancel(false) }
        }

        internal fun runWithDeadline(
            finish: () -> Unit,
            schedule: (Long, () -> Unit) -> () -> Unit,
            start: (() -> Unit) -> Unit,
        ) {
            val completion = CompletionOnce(finish)
            val cancel = try {
                schedule(TIMEOUT_MS, completion::completeOnce)
            } catch (_: Throwable) {
                completion.completeOnce()
                return
            }
            fun complete() {
                completion.completeOnce()
                cancel()
            }
            try {
                start(::complete)
            } catch (_: Throwable) {
                complete()
            }
        }
    }
}
