package net.ryuya_dev.ctslivetranslate.guard

import net.ryuya_dev.ctslivetranslate.BuildConfig
import net.ryuya_dev.ctslivetranslate.config.TweaksConfig
import net.ryuya_dev.ctslivetranslate.guard.GuardStatusStore.Report
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardStatusStoreTest {
    private val google = Report(
        TweaksConfig.TARGET_PACKAGE, false, 0, BuildConfig.VERSION_CODE, 7L, 100L, 23, true, 4,
    )
    private val system = google.copy(processName = TweaksConfig.SYSTEM_SERVER_PACKAGE, resetEpoch = 0L)

    @Test
    fun zeroAndUnavailableEpochKeepReportsButPositiveEpochMustMatch() {
        for (requested in listOf(null, 0L, 7L, 8L)) {
            val summary = GuardStatusStore.summarize(listOf(google, system), requested, 4) { true }
            assertEquals(requested != 8L, GuardStatusStore.matchesResetEpoch(requested, 7L))
            assertEquals(if (requested == 8L) 0 else 1, summary.activeCount)
            assertEquals(system, summary.systemReport)
        }
        assertFalse(GuardStatusStore.matchesResetEpoch(7L, 0L))
    }

    @Test
    fun systemReportUsesKnownBootOnlyRegardlessOfWallClock() {
        for (timestamp in listOf(0L, Long.MAX_VALUE)) {
            val report = system.copy(updatedAt = timestamp)
            assertEquals(report, GuardStatusStore.summarize(listOf(report), null, 4) { false }.systemReport)
            assertNull(GuardStatusStore.summarize(listOf(report), null, 5) { true }.systemReport)
            assertNull(GuardStatusStore.summarize(listOf(report), null, -1) { true }.systemReport)
        }
        assertTrue(GuardStatusStore.matchesBoot(0, 0))
        assertFalse(GuardStatusStore.matchesBoot(-1, -1))
        assertNull(GuardStatusStore.summarize(listOf(system.copy(bootCount = -1)), null, 4) { true }.systemReport)
    }

    @Test
    fun onlyLiveReportsAffectHealthAndPreviousProtectionIsKeptSeparately() {
        val blocked = google.copy(processName = "${google.processName}:search", pid = 99, blocked = true, strikes = 3)
        val checking = google.copy(processName = "${google.processName}:voice", pid = 15, strikes = 2, updatedAt = 90L)
        val reports = listOf(google, blocked, checking)
        val unloaded = GuardStatusStore.summarize(reports, 0L, 4) { false }
        assertTrue(unloaded.reports.isEmpty())
        assertEquals(listOf(blocked, checking), unloaded.history)
        val active = GuardStatusStore.summarize(reports, 7L, 4) { it.pid == 23 }
        assertEquals(1, active.activeCount)
        assertTrue(active.blockedProcesses.isEmpty())
        assertEquals(0, active.maxStrikes)
        assertEquals(unloaded.history, active.history)
        assertTrue(GuardStatusStore.summarize(reports, 8L, 4) { false }.history.isEmpty())
        assertTrue(GuardStatusStore.summarize(reports, 7L, 5) { true }.reports.isEmpty())
    }

    @Test
    fun noTimestampIsReadUntilTheGoogleLimitIsExceeded() {
        val entries = (1..15).associate { "${google.processName}:$it" to it }.toMutableMap()
        val incoming = "${google.processName}:16"
        assertTrue(GuardStatusStore.evictions(entries, incoming) { error("上限未満") }.isEmpty())
        entries[system.processName] = 0
        assertTrue(GuardStatusStore.evictions(entries, incoming) { error("システム枠は別") }.isEmpty())
        entries[incoming] = 16
        assertTrue(GuardStatusStore.evictions(entries, incoming) { error("既存の更新") }.isEmpty())
        val reads = mutableListOf<Int>()
        val removed = GuardStatusStore.evictions(entries, "${google.processName}:17") {
            reads.add(it as Int)
            it.toLong()
        }
        assertEquals(listOf("${google.processName}:1"), removed)
        assertEquals((1..16).toList(), reads.sorted())
    }
}
