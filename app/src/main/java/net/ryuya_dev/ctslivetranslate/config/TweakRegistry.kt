package net.ryuya_dev.ctslivetranslate.config

import net.ryuya_dev.ctslivetranslate.R

object TweakRegistry {
    val all = listOf(
        TweakDescriptor(
            TweaksConfig.KEY_ENABLE_LIVE_TRANSLATE,
            TweaksConfig.FEATURE_LIVE_TRANSLATE,
            TweaksConfig.DEFAULT_LIVE_TRANSLATE,
            R.string.live_title,
            R.string.live_description,
            liveApply = true,
        ),
        TweakDescriptor(
            TweaksConfig.KEY_ENABLE_CONTEXTUAL_SEARCH,
            TweaksConfig.FEATURE_CONTEXTUAL_SEARCH,
            TweaksConfig.DEFAULT_CONTEXTUAL_SEARCH,
            R.string.search_title,
            R.string.search_description,
            liveApply = true,
        ),
    )
}
