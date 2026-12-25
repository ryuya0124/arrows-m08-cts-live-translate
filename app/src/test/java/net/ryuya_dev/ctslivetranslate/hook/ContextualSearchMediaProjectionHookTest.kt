package net.ryuya_dev.ctslivetranslate.hook

import android.content.Intent
import android.content.SharedPreferences
import dev.ryuya.xposedkit.HotReloadGate
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import net.ryuya_dev.ctslivetranslate.config.TweaksConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextualSearchMediaProjectionHookTest {
    // 補完の判定が Intent の参照まで進んだかを、スタブのメソッドを呼ばずに記録する。
    private class ProbeIntent : Intent() {
        var actionReads = 0
            private set

        override fun getAction(): String? {
            actionReads++
            return null
        }
    }

    private inline fun <reified T> proxy(handler: InvocationHandler): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java), handler) as T

    private val gate = HotReloadGate().apply { track() }
    private var notifications = 0
    private var nowMs = 0L
    private val reads = mutableListOf<List<Any?>>()
    private val hook = ContextualSearchMediaProjectionHook(
        xposed = proxy<XposedInterface> { _, method, _ -> error("想定外の呼び出し: ${method.name}") },
        onFirstInvocation = { notifications++ },
        onDisabled = {},
        reloadGate = gate,
        retry = SettingsRetry { nowMs },
    )
    private val interceptor = hook.createInterceptor(Any::class.java)

    private fun preferences(enabled: Boolean): SharedPreferences = proxy { _, method, args ->
        check(method.name == "getBoolean")
        reads.add(requireNotNull(args).toList())
        enabled
    }

    private fun intercept(original: Any) {
        val calls = mutableListOf<String>()
        val chain = proxy<Chain> { _, method, args ->
            calls.add(method.name)
            check(method.name == "proceed" && args == null)
            original
        }
        assertSame(original, interceptor.intercept(chain))
        assertEquals(listOf("proceed"), calls)
    }

    @Test
    fun originalFailureIsPropagatedOncePerCallWithoutDisablingTheHook() {
        val original = IllegalStateException("元の処理の例外")
        var calls = 0
        val chain = proxy<Chain> { _, method, _ ->
            check(method.name == "proceed")
            calls++
            throw original
        }
        hook.preferences = preferences(true)
        repeat(6) {
            assertSame(original, assertThrows(IllegalStateException::class.java) { interceptor.intercept(chain) })
            assertFalse(hook.disabled)
        }
        assertEquals(6, calls)
        assertEquals(0, notifications)
        val intent = ProbeIntent()
        intercept(intent)
        assertEquals(1, intent.actionReads)
    }

    @Test
    fun missingSettingsRetryInBurstsAndKeepFirstLoadedNotification() {
        val intent = ProbeIntent()
        for (time in listOf(0L, 0L, 4_999L, 5_000L, 10_000L, 15_000L, 69_999L)) {
            nowMs = time
            intercept(intent)
        }
        assertEquals(3, notifications)
        nowMs = 70_000L
        intercept(intent)
        assertEquals(4, notifications)
        assertEquals(0, intent.actionReads)

        hook.preferences = preferences(false)
        repeat(2) { intercept(intent) }
        assertEquals(5, notifications)
        assertEquals(2, reads.size)
        assertEquals(0, intent.actionReads)
    }

    @Test
    fun activeStatusRequiresInstallationAndLoadedSettingsAndStopsAfterFiveModuleFailures() {
        assertFalse(hook.isActive(1))
        hook.preferences = preferences(false)
        assertFalse(hook.isActive(0))
        assertTrue(hook.isActive(1))
        hook.preferences = proxy<SharedPreferences> { _, _, _ -> error("設定の読み取り失敗") }
        repeat(4) { intercept(ProbeIntent()) }
        assertTrue(hook.isActive(1))
        val original = IllegalArgumentException("元の処理の例外")
        val chain = proxy<Chain> { _, _, _ -> throw original }
        assertSame(original, assertThrows(IllegalArgumentException::class.java) { interceptor.intercept(chain) })
        assertTrue(hook.isActive(1))
        intercept(ProbeIntent())
        assertFalse(hook.isActive(1))
    }

    @Test
    fun absentAndNullPreferencesLeaveSettingsUnloaded() {
        assertFalse(hook.settingsLoaded)
        hook.preferences = null
        assertFalse(hook.settingsLoaded)
        val intent = ProbeIntent()
        intercept(intent)
        assertEquals(0, intent.actionReads)
        assertEquals(1, notifications)
    }

    @Test
    fun clearingPreferencesNeverFallsBackToEnabledDefault() {
        hook.preferences = preferences(true)
        assertTrue(hook.settingsLoaded)
        hook.preferences = null
        assertFalse(hook.settingsLoaded)
        val intent = ProbeIntent()
        intercept(intent)
        assertTrue(reads.isEmpty())
        assertEquals(0, intent.actionReads)
    }

    @Test
    fun disabledPreferenceSkipsIntentInspection() {
        hook.preferences = preferences(false)
        assertTrue(hook.settingsLoaded)
        val intent = ProbeIntent()
        intercept(intent)
        assertEquals(
            listOf(TweaksConfig.KEY_ENABLE_LIVE_TRANSLATE, TweaksConfig.DEFAULT_LIVE_TRANSLATE),
            reads.single(),
        )
        assertEquals(0, intent.actionReads)
    }

    @Test
    fun enabledPreferenceAllowsIntentInspection() {
        hook.preferences = preferences(true)
        val intent = ProbeIntent()
        intercept(intent)
        assertEquals(1, intent.actionReads)
    }

    @Test
    fun retiredInterceptorOnlyProceedsAndPreservesTheResult() {
        hook.preferences = preferences(true)
        assertTrue(gate.tryRetire {})
        intercept(Any())
        assertTrue(reads.isEmpty())
        assertEquals(0, notifications)
    }
}
