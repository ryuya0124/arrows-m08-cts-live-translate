package net.ryuya_dev.ctslivetranslate.config

import androidx.annotation.StringRes

data class TweakDescriptor(
    val prefKey: String,
    val featureName: String,
    val defaultValue: Boolean,
    @param:StringRes val title: Int,
    @param:StringRes val description: Int,
    val liveApply: Boolean,
)
