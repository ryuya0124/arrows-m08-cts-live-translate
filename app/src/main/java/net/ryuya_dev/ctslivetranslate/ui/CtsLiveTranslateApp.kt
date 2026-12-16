package net.ryuya_dev.ctslivetranslate.ui

import android.app.Application
import com.google.android.material.color.DynamicColors

class CtsLiveTranslateApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
        VectorServiceHolder.initialize()
    }
}
