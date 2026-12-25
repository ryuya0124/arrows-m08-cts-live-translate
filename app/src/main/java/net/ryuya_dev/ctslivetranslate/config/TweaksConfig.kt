package net.ryuya_dev.ctslivetranslate.config

object TweaksConfig {
    const val TARGET_PACKAGE = "com.google.android.googlequicksearchbox"
    const val SYSTEM_SERVER_PACKAGE = "android"
    const val EXTRA_MEDIA_PROJECTION = "android.media.projection.extra.EXTRA_MEDIA_PROJECTION"
    const val FEATURE_LIVE_TRANSLATE = "com.google.android.feature.CONTEXTUAL_SEARCH_LIVE_TRANSLATE"
    const val FEATURE_CONTEXTUAL_SEARCH = "com.google.android.feature.CONTEXTUAL_SEARCH"
    const val PREFS_GROUP = "cts_live_translate"
    const val LOG_TAG = "CtsLiveTranslate"
    const val KEY_CRASH_GUARD_RESET_EPOCH = "crash_guard_reset_epoch"
    const val KEY_ENABLE_LIVE_TRANSLATE = "enable_live_translate"
    const val KEY_ENABLE_CONTEXTUAL_SEARCH = "enable_contextual_search"
    const val DEFAULT_LIVE_TRANSLATE = true
    const val DEFAULT_CONTEXTUAL_SEARCH = false
    // サービス起動が遅れた場合は、機能の問い合わせがなくても再取得する。
    const val FIRST_SETTINGS_RETRY_MS = 15_000L
    const val SECOND_SETTINGS_RETRY_MS = 45_000L

    fun isTargetProcess(name: String): Boolean =
        name == TARGET_PACKAGE || name.startsWith("$TARGET_PACKAGE:")

    fun isSystemServerProcess(name: String): Boolean =
        name == SYSTEM_SERVER_PACKAGE || name == "system" || name == "system_server"

    fun isSupportedReportProcess(name: String): Boolean =
        isTargetProcess(name) || isSystemServerProcess(name)
}
