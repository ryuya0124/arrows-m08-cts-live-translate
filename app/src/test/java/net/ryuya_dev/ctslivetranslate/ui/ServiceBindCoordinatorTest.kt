package net.ryuya_dev.ctslivetranslate.ui

import java.util.concurrent.CyclicBarrier
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceBindCoordinatorTest {
    private data class Service(val id: Int)

    // 取り消し前に配信が始まった場合も再現できるよう、取り消し後も手動で発火できる。
    private class Timer(val delayMs: Long, val fire: () -> Unit) {
        var cancellations = 0
            private set

        fun cancel() {
            cancellations++
        }
    }

    private val service = Service(1)
    private val timers = mutableListOf<Timer>()
    private val queue = ArrayDeque<() -> Unit>()
    private val events = mutableListOf<String>()
    private var duringSchedule: (Timer) -> Unit = {}
    private val coordinator = ServiceBindCoordinator<Service>(
        scheduleTimeout = { delay, fire ->
            val timer = Timer(delay, fire)
            timers.add(timer)
            duringSchedule(timer)
            timer::cancel
        },
        executeWork = { queue.addLast(it) },
    )

    private fun runWork() {
        assertEquals(1, queue.size)
        queue.removeFirst().invoke()
    }

    @Test
    fun connectedTriggerQueuesWorkImmediatelyAndCompletesAfterWork() {
        coordinator.onServiceBind(service) {}
        runWork()
        coordinator.trigger(0L, { current ->
            assertSame(service, current)
            events.add("work")
        }) { events.add("complete") }

        assertTrue(timers.isEmpty())
        assertTrue(events.isEmpty())
        runWork()
        assertEquals(listOf("work", "complete"), events)
    }

    @Test
    fun bindCancelsTimeoutAndFinishesOnlyAfterBoundWork() {
        coordinator.trigger(6_000L, { events.add("trigger") }) { events.add("complete") }
        val timer = timers.single()
        assertEquals(6_000L, timer.delayMs)
        assertTrue(queue.isEmpty())
        assertTrue(events.isEmpty())

        coordinator.onServiceBind(service) { events.add("bind") }
        assertSame(service, coordinator.current())
        assertEquals(1, timer.cancellations)
        timer.fire()
        assertTrue(events.isEmpty())
        runWork()
        timer.fire()
        assertEquals(listOf("bind", "complete"), events)
    }

    @Test
    fun timeoutCompletesOnceEvenIfServiceArrivesLater() {
        coordinator.trigger(6_000L, { events.add("trigger") }) { events.add("complete") }
        val timer = timers.single()
        timer.fire()
        timer.fire()
        assertEquals(listOf("complete"), events)
        assertTrue(queue.isEmpty())

        coordinator.onServiceBind(service) { events.add("bind") }
        runWork()
        assertEquals(listOf("complete", "bind"), events)
    }

    @Test
    fun concurrentBindAndTimeoutCompleteExactlyOnce() {
        val completed = AtomicInteger()
        val start = CyclicBarrier(2)
        coordinator.trigger(6_000L, {}) { completed.incrementAndGet() }
        val timer = timers.single()
        val timeout = FutureTask {
            start.await(5, TimeUnit.SECONDS)
            timer.fire()
        }
        thread(isDaemon = true) { timeout.run() }
        start.await(5, TimeUnit.SECONDS)
        coordinator.onServiceBind(service) { events.add("bind") }
        timeout.get(5, TimeUnit.SECONDS)

        // 接続が先なら処理待ち、タイムアウトが先なら完了済み。
        assertEquals(1, timer.cancellations + completed.get())
        runWork()
        assertEquals(1, completed.get())
        assertEquals(listOf("bind"), events)
    }

    @Test
    fun missingCallbackDoesNotScheduleOrQueueAnythingUntilBind() {
        coordinator.trigger(6_000L, { events.add("trigger") }, onComplete = null)
        assertTrue(timers.isEmpty())
        assertTrue(queue.isEmpty())
        coordinator.onServiceBind(service) { events.add("bind") }
        runWork()
        assertEquals(listOf("bind"), events)
    }

    @Test
    fun nonPositiveTimeoutCompletesWithoutWaiting() {
        for (delay in listOf(0L, -1L)) {
            coordinator.trigger(delay, { events.add("trigger") }) { events.add("complete") }
        }
        assertTrue(timers.isEmpty())
        assertTrue(queue.isEmpty())
        assertEquals(listOf("complete", "complete"), events)
    }

    @Test
    fun onlyCurrentServiceDeathClearsConnectionAndNextTriggerWaitsForRebind() {
        coordinator.onServiceBind(service) {}
        runWork()
        assertFalse(coordinator.onServiceDied(service.copy()))
        assertSame(service, coordinator.current())
        assertTrue(coordinator.onServiceDied(service))
        assertNull(coordinator.current())

        coordinator.trigger(6_000L, { events.add("trigger") }) { events.add("complete") }
        assertTrue(queue.isEmpty())
        assertTrue(events.isEmpty())
        val replacement = Service(2)
        coordinator.onServiceBind(replacement) { events.add("bind") }
        assertFalse(coordinator.onServiceDied(service))
        assertSame(replacement, coordinator.current())
        runWork()
        assertEquals(listOf("bind", "complete"), events)
    }

    @Test
    fun bindBeforeTimerHandleIsReturnedCancelsItAndWaitsForWork() {
        duringSchedule = { coordinator.onServiceBind(service) { events.add("bind") } }
        coordinator.trigger(6_000L, {}) { events.add("complete") }
        assertEquals(1, timers.single().cancellations)
        timers.single().fire()
        assertTrue(events.isEmpty())
        runWork()
        assertEquals(listOf("bind", "complete"), events)
    }

    @Test
    fun timeoutBeforeTimerHandleIsReturnedCancelsItAndCompletesOnce() {
        duringSchedule = { it.fire() }
        coordinator.trigger(6_000L, {}) { events.add("complete") }
        assertEquals(1, timers.single().cancellations)
        timers.single().fire()
        assertEquals(listOf("complete"), events)
    }

    @Test
    fun oneBindRunsOneCheckAndCompletesAllWaitersDespiteFailures() {
        coordinator.trigger(6_000L, {}) {
            events.add("first")
            error("完了通知に失敗")
        }
        coordinator.trigger(6_000L, {}) { events.add("second") }
        coordinator.onServiceBind(service) {
            events.add("work")
            error("処理に失敗")
        }
        assertEquals(listOf(1, 1), timers.map { it.cancellations })
        assertThrows(IllegalStateException::class.java) { runWork() }
        assertEquals(listOf("work", "first", "second"), events)
    }

    @Test
    fun rejectedWorkCompletesBothPendingAndConnectedRequests() {
        val rejecting = ServiceBindCoordinator<Service>(
            scheduleTimeout = { delay, fire -> Timer(delay, fire)::cancel },
            executeWork = { throw RejectedExecutionException() },
        )
        rejecting.trigger(6_000L, {}) { events.add("pending") }
        rejecting.onServiceBind(service) {}
        rejecting.trigger(6_000L, {}) { events.add("connected") }
        assertEquals(listOf("pending", "connected"), events)
    }

    @Test
    fun inlineWorkFailureDoesNotCompleteTwice() {
        val direct = ServiceBindCoordinator<Service>(
            scheduleTimeout = { delay, fire -> Timer(delay, fire)::cancel },
            executeWork = { it() },
        )
        direct.trigger(6_000L, {}) { events.add("complete") }
        // 同期実行では処理中の例外が投入側にも伝わる。
        direct.onServiceBind(service) { error("処理に失敗") }
        assertEquals(listOf("complete"), events)
    }

    @Test
    fun schedulingFailureFinishesWaiterWithoutWaitingForBind() {
        duringSchedule = { error("予約に失敗") }
        coordinator.trigger(6_000L, {}) { events.add("complete") }
        assertEquals(listOf("complete"), events)
        coordinator.onServiceBind(service) { events.add("bind") }
        runWork()
        assertEquals(listOf("complete", "bind"), events)
    }
}
