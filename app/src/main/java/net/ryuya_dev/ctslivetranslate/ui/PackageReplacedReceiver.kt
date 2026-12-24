package net.ryuya_dev.ctslivetranslate.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        VectorServiceHolder.initialize()
        val pending = goAsync()
        VectorServiceHolder.triggerAutoHotReloadIfStale(waitForServiceTimeoutMs = SERVICE_BIND_TIMEOUT_MS) {
            pending.finish()
        }
    }

    private companion object {
        const val SERVICE_BIND_TIMEOUT_MS = 6_000L
    }
}
