package net.ryuya_dev.ctslivetranslate.ui

import android.content.SharedPreferences
import net.ryuya_dev.ctslivetranslate.config.TweakDescriptor
import net.ryuya_dev.ctslivetranslate.config.TweakRegistry
import net.ryuya_dev.ctslivetranslate.config.TweaksConfig

/** 同じ接続内では、保存が失敗しても書き換わる RemotePreferences の値を再読しない。 */
internal class SettingsSession(val preferences: SharedPreferences) {
    data class Values(val switches: Map<String, Boolean>, val resetEpoch: Long)

    var confirmed = Values(
        TweakRegistry.all.associate { it.prefKey to preferences.getBoolean(it.prefKey, it.defaultValue) },
        preferences.getLong(TweaksConfig.KEY_CRASH_GUARD_RESET_EPOCH, 0L),
    )
        private set

    fun setEnabled(descriptor: TweakDescriptor, enabled: Boolean): Boolean {
        val key = descriptor.prefKey
        if (!preferences.edit().putBoolean(key, enabled).commit()) return false
        confirmed = confirmed.copy(switches = confirmed.switches + (key to enabled))
        return true
    }

    fun resetGuard(): Boolean {
        val next = maxOf(System.currentTimeMillis(), Math.addExact(confirmed.resetEpoch, 1L))
        if (!preferences.edit().putLong(TweaksConfig.KEY_CRASH_GUARD_RESET_EPOCH, next).commit()) return false
        confirmed = confirmed.copy(resetEpoch = next)
        return true
    }
}
