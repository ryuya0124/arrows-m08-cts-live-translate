package net.ryuya_dev.ctslivetranslate.ui

import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PackageReplacedReceiverTest {
    private val finished = AtomicInteger()
    private lateinit var timeout: () -> Unit
    private lateinit var complete: () -> Unit
    private var cancelled = false

    private fun start() {
        PackageReplacedReceiver.runWithDeadline(
            finish = { finished.incrementAndGet() },
            schedule = { delay, callback ->
                assertEquals(6_000L, delay)
                timeout = callback
                return@runWithDeadline { cancelled = true }
            },
            start = { complete = it },
        )
    }

    @Test
    fun timeoutSurvivesServiceBindingAndWorkerCompletionCannotFinishTwice() {
        var finishes = 0
        val queue = ArrayDeque<() -> Unit>()
        var bindTimeoutCancelled = false
        val coordinator = ServiceBindCoordinator<String>(
            scheduleTimeout = { _, _ -> { bindTimeoutCancelled = true } },
            executeWork = { queue.addLast(it) },
        )
        PackageReplacedReceiver.runWithDeadline(
            finish = { finishes++ },
            schedule = { _, callback ->
                timeout = callback
                return@runWithDeadline {}
            },
            start = { coordinator.trigger(6_000L, {}, it) },
        )
        coordinator.onServiceBind("service") {}
        assertEquals(true, bindTimeoutCancelled)
        assertEquals(0, finishes)
        timeout()
        assertEquals(1, finishes)
        queue.removeFirst().invoke()
        timeout()
        assertEquals(1, finishes)
    }

    @Test
    fun normalCompletionCancelsDeadlineAndIgnoresLateTimeout() {
        start()
        complete()
        assertEquals(true, cancelled)
        timeout()
        complete()
        assertEquals(1, finished.get())
    }

    @Test
    fun concurrentTimeoutAndCompletionFinishExactlyOnce() {
        start()
        val barrier = CyclicBarrier(2)
        val task = thread(isDaemon = true) {
            barrier.await(5, TimeUnit.SECONDS)
            timeout()
        }
        barrier.await(5, TimeUnit.SECONDS)
        complete()
        task.join(5_000)
        assertFalse(task.isAlive)
        assertEquals(1, finished.get())
    }

    @Test
    fun dispatchFailureAndTimerFailureBothFinishImmediately() {
        for (timerFails in listOf(false, true)) {
            PackageReplacedReceiver.runWithDeadline(
                finish = { finished.incrementAndGet() },
                schedule = { _, _ ->
                    if (timerFails) error("タイマー登録失敗")
                    return@runWithDeadline {}
                },
                start = { error("処理の開始失敗") },
            )
        }
        assertEquals(2, finished.get())
    }
}
