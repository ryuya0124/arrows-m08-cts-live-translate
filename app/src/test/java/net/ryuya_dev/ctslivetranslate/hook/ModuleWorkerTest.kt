package net.ryuya_dev.ctslivetranslate.hook

import dev.ryuya.xposedkit.HotReloadGate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModuleWorkerTest {
    @Test
    fun retirementRejectsBusyWorkerThenConfirmsTerminationAndCancelsTheQueue() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val unexpected = AtomicInteger()
        val worker = ModuleWorker { unexpected.incrementAndGet() }
        val gate = HotReloadGate()
        gate.track()
        var timeout = 1L
        gate.addRequiredRetireAction { worker.stopAndAwait(timeout) }
        worker.schedule(0) {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            worker.schedule(0) { unexpected.incrementAndGet() }
            finished.countDown()
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            worker.schedule(60_000) { unexpected.incrementAndGet() }
            assertFalse(gate.tryRetire {})
            assertFalse(gate.isFullyRetired)
            worker.schedule(0) { unexpected.incrementAndGet() }
        } finally {
            release.countDown()
        }
        timeout = 5_000L
        assertTrue(gate.tryRetire {})
        assertTrue(gate.isFullyRetired)
        assertEquals(0L, finished.count)
        assertEquals(0, unexpected.get())
    }
}
