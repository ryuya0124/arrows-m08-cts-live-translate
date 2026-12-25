package net.ryuya_dev.ctslivetranslate.hook

import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** モジュールの世代ごとに 1 個だけ作成し、停止要求後の再利用はしない。 */
internal class ModuleWorker(private val onError: (Throwable) -> Unit) {
    private val scheduler = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "CtsLiveTranslate-Guard").apply { isDaemon = true }
    }.apply {
        setKeepAliveTime(20, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
        setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
        removeOnCancelPolicy = true
    }
    private var stopping = false
    @Volatile private var running: Thread? = null

    fun schedule(delayMs: Long, task: () -> Unit) {
        synchronized(this) {
            if (stopping) return
            scheduler.schedule({ runTask(task) }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun runTask(task: () -> Unit) {
        synchronized(this) {
            if (stopping) return
            running = Thread.currentThread()
        }
        try {
            runCatching(task).onFailure(onError)
        } finally {
            running = null
        }
    }

    /** 実行中のファイル操作や通信は中断せず、期限を超えたら次回の退役要求で再確認する。 */
    fun stopAndAwait(timeoutMs: Long): Boolean {
        synchronized(this) { stopping = true }
        scheduler.shutdown()
        if (running === Thread.currentThread()) return false
        return try {
            scheduler.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS) && running == null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }
}
