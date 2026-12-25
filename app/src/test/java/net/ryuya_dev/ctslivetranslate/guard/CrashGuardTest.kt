package net.ryuya_dev.ctslivetranslate.guard

import dev.ryuya.xposedkit.CrashGuardPolicy
import dev.ryuya.xposedkit.CrashGuardState
import dev.ryuya.xposedkit.CrashGuardStorage
import java.io.File
import java.util.Properties
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CrashGuardTest {
    @get:Rule val temp = TemporaryFolder()
    private val file by lazy { CrashGuard.appFile(temp.root.path, "google:search") }

    private fun begin(
        processId: String,
        nowMs: Long = START,
        resetEpoch: Long? = EPOCH,
        moduleVersion: Int = VERSION,
        hostSignature: String = HOST,
    ) = CrashGuard.beginAttempt(file, hostSignature, resetEpoch, moduleVersion, nowMs, processId)

    private fun reachLimit(): CrashGuard.Attempt {
        begin("p1")
        begin("p2")
        return begin("p3")
    }

    private fun properties() = Properties().apply { file.inputStream().use { load(it) } }

    @Test
    fun publicEntryPointsWorkWithAndroidStubs() {
        assertEquals(File(temp.root, "files/ctslivetranslate_guard/crash_guard_google_search.properties"), file)
        val attempt = CrashGuard.beginAttempt(file, HOST, null)
        assertEquals(1, attempt.strikes)
        assertEquals(attempt, CrashGuard.beginAttempt(file, HOST, null))
        assertTrue(CrashGuard.markHealthy(attempt))
    }

    @Test
    fun malformedPropertiesOrInvalidFieldsAreReplacedOnNextAttempt() {
        file.parentFile!!.mkdirs()
        for (corrupt in listOf(
            "hostSignature=\\u00xt",
            "moduleVersion=$VERSION\nhostSignature=$HOST\nstrikes=three",
            "moduleVersion=$VERSION\nhostSignature=$HOST\nstrikes=3\ndisabled=invalid",
            "moduleVersion=$VERSION\nhostSignature=$HOST\nstrikes=42",
            "moduleVersion=$VERSION\nhostSignature=$HOST\nstrikes=3\nresetEpoch=bad",
        )) {
            file.writeText(corrupt)
            val attempt = begin("recovered")
            assertEquals(CrashGuard.Attempt(file, HOST, EPOCH, 1, false), attempt)
            assertEquals("recovered", properties().getProperty("processId"))
            assertTrue(CrashGuard.markHealthy(attempt, VERSION, "recovered"))
        }
    }

    @Test
    fun corruptionBeforeHealthyDoesNotValidateAnUnknownAttempt() {
        val attempt = begin("p1")
        file.writeText("processId=\\uBROKEN")
        assertFalse(CrashGuard.markHealthy(attempt, VERSION, "p1"))
        assertEquals(1, begin("p2").strikes)
    }

    @Test
    fun zeroEpochPreservesGuardForANewProcess() {
        begin("p1")
        val attempt = begin("p2", resetEpoch = 0L)
        assertEquals(EPOCH, attempt.resetEpoch)
        assertEquals(2, attempt.strikes)
        begin("p3", resetEpoch = 0L)
        assertTrue(begin("p4", resetEpoch = 0L).blocked)
    }

    @Test
    fun legacyFileAtLimitStillBlocksOtherProcesses() {
        file.parentFile!!.mkdirs()
        file.writeText(
            """
            moduleVersion=$VERSION
            hostSignature=$HOST
            resetEpoch=$EPOCH
            processId=p3
            strikes=3
            """.trimIndent(),
        )

        assertTrue(begin("p4", resetEpoch = null).blocked)
        val reload = begin("p3", resetEpoch = null)
        assertEquals(CrashGuard.Attempt(file, HOST, EPOCH, 3, false), reload)
        assertTrue(CrashGuard.markHealthy(reload, VERSION, "p3"))
        assertEquals(1, begin("p4", resetEpoch = null).strikes)
    }

    @Test
    fun thirdAttemptIsAllowedAndFourthLeavesItsStateIntact() {
        for (i in 1..3) {
            val attempt = begin("p$i", nowMs = START + i)
            assertFalse(attempt.blocked)
            assertEquals(i, attempt.strikes)
        }
        assertEquals(
            mapOf(
                "moduleVersion" to VERSION.toString(),
                "hostSignature" to HOST,
                "strikes" to "3",
                "disabled" to "true",
                "resetEpoch" to EPOCH.toString(),
                "lastAttemptAtMs" to (START + 3).toString(),
                "windowStartAtMs" to (START + 1).toString(),
                "processId" to "p3",
            ),
            properties(),
        )
        val saved = file.readBytes()
        val fourth = begin("p4", nowMs = START + 4)
        assertTrue(fourth.blocked)
        assertEquals(3, fourth.strikes)
        assertFalse(CrashGuard.markHealthy(fourth, VERSION, "p3"))
        assertArrayEquals(saved, file.readBytes())
    }

    @Test
    fun positiveResetEpochClearsBlockEvenInSameProcess() {
        reachLimit()
        assertTrue(begin("p4").blocked)
        val reset = begin("p3", resetEpoch = EPOCH + 1)
        assertEquals(CrashGuard.Attempt(file, HOST, EPOCH + 1, 1, false), reset)
    }

    @Test
    fun moduleVersionChangeClearsBlock() {
        reachLimit()
        val reset = begin("p4", moduleVersion = VERSION + 1)
        assertFalse(reset.blocked)
        assertEquals(1, reset.strikes)
        assertEquals(VERSION + 1, CrashGuardStorage.read(file).moduleVersion)
    }

    @Test
    fun hostSignatureChangeClearsBlock() {
        reachLimit()
        val reset = begin("p4", hostSignature = "updated")
        assertEquals(CrashGuard.Attempt(file, "updated", EPOCH, 1, false), reset)
        assertEquals("updated", properties().getProperty("hostSignature"))
    }

    @Test
    fun missingPreferencesPreserveEpochAndStrikes() {
        begin("p1")
        val second = begin("p2", resetEpoch = null)
        assertEquals(EPOCH, second.resetEpoch)
        assertEquals(2, second.strikes)
        assertEquals(EPOCH, CrashGuardStorage.read(file).resetEpoch)
        begin("p3")
        assertTrue(begin("p4", resetEpoch = null).blocked)
    }

    @Test
    fun hotReloadAtLimitPreservesAttemptAndTimestamps() {
        val third = reachLimit()
        val saved = file.readBytes()
        assertEquals(third, begin("p3", nowMs = START + 1, resetEpoch = null))
        assertEquals(third, begin("p3", nowMs = START + 2, resetEpoch = 0L))
        assertArrayEquals(saved, file.readBytes())
    }

    @Test
    fun onlyCurrentAttemptCanClearStrikesAndProcessId() {
        val old = begin("p1")
        begin("p2")
        val current = begin("p3")
        val saved = file.readBytes()
        assertFalse(CrashGuard.markHealthy(old, VERSION, "p1"))
        assertFalse(CrashGuard.markHealthy(current, VERSION, "p2"))
        assertFalse(CrashGuard.markHealthy(current, VERSION + 1, "p3"))
        assertFalse(CrashGuard.markHealthy(current.copy(hostSignature = "old"), VERSION, "p3"))
        assertFalse(CrashGuard.markHealthy(current.copy(resetEpoch = EPOCH - 1), VERSION, "p3"))
        assertFalse(CrashGuard.markHealthy(current.copy(strikes = 2), VERSION, "p3"))
        assertArrayEquals(saved, file.readBytes())

        assertTrue(CrashGuard.markHealthy(current, VERSION, "p3"))
        assertEquals(CrashGuardState(VERSION, HOST, resetEpoch = EPOCH), CrashGuardStorage.read(file))
        assertFalse(properties().containsKey("processId"))
        assertFalse(CrashGuard.markHealthy(current, VERSION, "p3"))
        assertEquals(1, begin("p4").strikes)
    }

    @Test
    fun strikeWindowExpiresRelativeToFirstAttempt() {
        val end = START + CrashGuardPolicy.DEFAULT_STRIKE_WINDOW_MS
        begin("p1")
        assertEquals(2, begin("p2", nowMs = end).strikes)
        val next = begin("p3", nowMs = end + 1)
        assertFalse(next.blocked)
        assertEquals(1, next.strikes)
        assertEquals(end + 1, CrashGuardStorage.read(file).windowStartAtMs)
    }

    private companion object {
        const val START = 1_700_000_000_000L
        const val VERSION = 42
        const val EPOCH = 7L
        const val HOST = "host"
    }
}
