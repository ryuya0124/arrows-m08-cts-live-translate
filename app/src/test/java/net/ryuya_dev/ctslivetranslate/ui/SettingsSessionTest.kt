package net.ryuya_dev.ctslivetranslate.ui

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import net.ryuya_dev.ctslivetranslate.config.TweakRegistry
import net.ryuya_dev.ctslivetranslate.config.TweaksConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsSessionTest {
    private val local = mutableMapOf<String, Any>()
    private var result = false
    private var failure: RuntimeException? = null
    private val editor = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) {
        proxy, method, args ->
        when (method.name) {
            "putBoolean", "putLong" -> {
                // 通信が失敗してもメモリ上は既に新しい値になっている状態を再現する。
                local[args[0] as String] = args[1]
                proxy
            }
            "commit" -> failure?.let { throw it } ?: result
            else -> error("想定外の書き込み: ${method.name}")
        }
    } as SharedPreferences.Editor
    private val preferences = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) {
        _, method, args ->
        when (method.name) {
            "getLong", "getBoolean" -> local[args[0]] ?: args[1]
            "edit" -> editor
            else -> error("想定外の操作: ${method.name}")
        }
    } as SharedPreferences

    @Test
    fun failedCommitCannotContaminateConfirmedSwitchesOrTheNextSuccessfulSave() {
        val session = SettingsSession(preferences)
        val before = session.confirmed
        val live = TweakRegistry.all.first { it.prefKey == TweaksConfig.KEY_ENABLE_LIVE_TRANSLATE }
        val search = TweakRegistry.all.first { it.prefKey == TweaksConfig.KEY_ENABLE_CONTEXTUAL_SEARCH }
        assertFalse(session.setEnabled(live, false))
        assertEquals(false, local[live.prefKey])
        assertSame(before, session.confirmed)
        result = true
        assertTrue(session.setEnabled(search, true))
        assertEquals(true, session.confirmed.switches[live.prefKey])
        assertEquals(true, session.confirmed.switches[search.prefKey])
        assertTrue(session.setEnabled(live, false))
        assertEquals(false, session.confirmed.switches[live.prefKey])
    }

    @Test
    fun resetChangesEpochOnlyOnConfirmedSuccess() {
        val key = TweaksConfig.KEY_CRASH_GUARD_RESET_EPOCH
        local[key] = 42L
        val session = SettingsSession(preferences)
        assertFalse(session.resetGuard())
        assertEquals(42L, session.confirmed.resetEpoch)
        failure = IllegalStateException("通信失敗")
        assertThrows(IllegalStateException::class.java) { session.resetGuard() }
        assertEquals(42L, session.confirmed.resetEpoch)
        failure = null
        result = true
        assertTrue(session.resetGuard())
        assertTrue(session.confirmed.resetEpoch > 42L)
        assertEquals(local[key], session.confirmed.resetEpoch)
    }
}
