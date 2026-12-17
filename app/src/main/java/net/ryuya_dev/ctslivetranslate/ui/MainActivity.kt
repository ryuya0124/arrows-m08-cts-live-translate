package net.ryuya_dev.ctslivetranslate.ui

import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.snackbar.Snackbar
import io.github.libxposed.service.HookedTarget
import net.ryuya_dev.ctslivetranslate.BuildConfig
import net.ryuya_dev.ctslivetranslate.R
import net.ryuya_dev.ctslivetranslate.config.TweakDescriptor
import net.ryuya_dev.ctslivetranslate.config.TweakRegistry
import net.ryuya_dev.ctslivetranslate.config.TweaksConfig
import net.ryuya_dev.ctslivetranslate.guard.CrashGuard
import net.ryuya_dev.ctslivetranslate.guard.GuardStatusStore

class MainActivity : AppCompatActivity() {
    private val toggles = linkedMapOf<TweakDescriptor, MaterialSwitch>()
    private var state: VectorServiceHolder.State? = null
    private var binding = false
    private val serviceListener = VectorServiceHolder.Listener {
        state = it
        render()
    }
    private val guardListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        VectorServiceHolder.triggerAutoHotReloadIfStale()
        render()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        val scroll = findViewById<View>(R.id.scroll)
        val bottom = scroll.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { root, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            root.setPadding(bars.left, bars.top, bars.right, 0)
            scroll.setPadding(scroll.paddingLeft, scroll.paddingTop, scroll.paddingRight, bottom + bars.bottom)
            insets
        }
        findViewById<View>(R.id.app_info).setOnClickListener {
            val uri = Uri.fromParts("package", TweaksConfig.TARGET_PACKAGE, null)
            runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri)) }
                .onFailure { message(R.string.info_error) }
        }
        findViewById<View>(R.id.refresh).setOnClickListener {
            VectorServiceHolder.triggerAutoHotReloadIfStale()
            render()
        }
        findViewById<View>(R.id.reset).setOnClickListener { resetGuard() }
        findViewById<TextView>(R.id.version).text = getString(R.string.version, BuildConfig.VERSION_NAME)
        buildToggles()
    }

    override fun onStart() {
        super.onStart()
        GuardStatusStore.preferences(this).registerOnSharedPreferenceChangeListener(guardListener)
        VectorServiceHolder.addListener(serviceListener)
        VectorServiceHolder.triggerAutoHotReloadIfStale()
    }

    override fun onStop() {
        VectorServiceHolder.removeListener(serviceListener)
        GuardStatusStore.preferences(this).unregisterOnSharedPreferenceChangeListener(guardListener)
        super.onStop()
    }

    private fun buildToggles() {
        val parent = findViewById<LinearLayout>(R.id.tweaks)
        TweakRegistry.all.forEach { descriptor ->
            val row = layoutInflater.inflate(R.layout.item_tweak, parent, false)
            row.findViewById<TextView>(R.id.description).setText(descriptor.description)
            val toggle = row.findViewById<MaterialSwitch>(R.id.toggle)
            toggle.setText(descriptor.title)
            toggle.setOnCheckedChangeListener { _, checked ->
                if (!binding) {
                    runCatching {
                        val prefs = checkNotNull(state?.preferences)
                        prefs.edit().putBoolean(descriptor.prefKey, checked).apply()
                        if (!descriptor.liveApply) message(R.string.restart)
                    }.onFailure { message(R.string.save_error) }
                    render()
                }
            }
            toggles[descriptor] = toggle
            parent.addView(row)
        }
    }

    private fun resetGuard() {
        val prefs = state?.preferences ?: return
        runCatching {
            val key = TweaksConfig.KEY_CRASH_GUARD_RESET_EPOCH
            val next = maxOf(System.currentTimeMillis(), prefs.getLong(key, 0L) + 1)
            prefs.edit().putLong(key, next).apply()
        }.onSuccess {
            render()
            message(R.string.reset_done)
        }.onFailure { message(R.string.save_error) }
    }

    private fun render() {
        val snapshot = state
        val prefs = snapshot?.preferences
        val epoch = runCatching { prefs?.getLong(TweaksConfig.KEY_CRASH_GUARD_RESET_EPOCH, 0L) }.getOrNull()
        val summary = GuardStatusStore.summary(this, epoch)
        findViewById<TextView>(R.id.connection).setText(
            if (snapshot == null) R.string.disconnected else R.string.connected,
        )
        findViewById<TextView>(R.id.connection_detail).text = when {
            snapshot == null -> getString(R.string.enable_vector)
            snapshot.apiVersion < 102 -> getString(R.string.api_required, snapshot.apiVersion)
            prefs == null -> getString(R.string.prefs_error)
            else -> getString(R.string.connection_detail, snapshot.apiVersion)
        }
        val targets = snapshot?.googleTargets
        val activeCount = targets.orEmpty().count { target ->
            summary.reports.any {
                it.processName == target.processName && it.pid == target.pid &&
                    !it.blocked && it.hooksActive && it.moduleVersion.toLong() == target.loadedVersionCode
            }
        }
        findViewById<TextView>(R.id.target_status).text = when {
            snapshot == null -> getString(R.string.unknown)
            targets == null -> getString(R.string.targets_error)
            targets.isEmpty() -> getString(R.string.not_loaded)
            targets.any { it.pid in snapshot.requestedPids || it.state == HookedTarget.State.RELOADING } ->
                getString(R.string.reloading)
            targets.any { it.state == HookedTarget.State.FAILED } -> getString(R.string.reload_failed)
            targets.any(VectorServiceHolder::isStale) -> getString(R.string.stale)
            activeCount == targets.size -> resources.getQuantityString(
                R.plurals.running, activeCount, activeCount,
            )
            else -> getString(R.string.partial, activeCount, targets.size)
        }
        val system = snapshot?.systemServerTarget
        val report = summary.systemReport
        findViewById<TextView>(R.id.system_status).setText(when {
            snapshot == null -> R.string.system_unknown
            targets == null -> R.string.system_error
            system == null -> R.string.system_not_loaded
            system.pid in snapshot.requestedPids || system.state == HookedTarget.State.RELOADING ->
                R.string.system_reloading
            system.state == HookedTarget.State.FAILED -> R.string.system_reload_failed
            VectorServiceHolder.isStale(system) -> R.string.system_stale
            report != null && report.pid == system.pid && report.moduleVersion.toLong() == system.loadedVersionCode &&
                !report.hooksActive -> R.string.system_inactive
            else -> R.string.system_running
        })
        findViewById<TextView>(R.id.guard_status).text = when {
            !summary.hasReports -> getString(R.string.no_reports)
            summary.blockedProcesses.isNotEmpty() -> getString(
                R.string.blocked, summary.blockedProcesses.joinToString("\n"), summary.maxStrikes,
            )
            summary.reports.any { !it.hooksActive } -> getString(R.string.hooks_inactive)
            summary.maxStrikes > 0 -> getString(R.string.checking, summary.maxStrikes, CrashGuard.MAX_STRIKES)
            else -> getString(R.string.healthy)
        }
        findViewById<View>(R.id.reset).isEnabled = prefs != null

        binding = true
        try {
            toggles.forEach { (descriptor, toggle) ->
                toggle.isEnabled = prefs != null
                toggle.isChecked = runCatching {
                    prefs?.getBoolean(descriptor.prefKey, descriptor.defaultValue)
                }.getOrNull() ?: descriptor.defaultValue
                val id = if (descriptor.featureName == TweaksConfig.FEATURE_LIVE_TRANSLATE) {
                    R.id.live_value
                } else {
                    R.id.search_value
                }
                // 設定アプリは静的スコープの外なので、ここでは OS 本来の機能を確認できる。
                findViewById<TextView>(id).setText(when {
                    packageManager.hasSystemFeature(descriptor.featureName) -> R.string.present
                    prefs != null && toggle.isChecked && activeCount > 0 -> R.string.supplemented
                    prefs != null && toggle.isChecked -> R.string.configured
                    else -> R.string.absent
                })
            }
        } finally {
            binding = false
        }
    }

    private fun message(text: Int) {
        Snackbar.make(findViewById<View>(R.id.root), text, Snackbar.LENGTH_LONG).show()
    }
}
