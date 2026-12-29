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
    // 設定アプリは静的スコープの外なので、画面の生成時に端末本来の機能を確認する。
    private val nativeFeatures by lazy {
        TweakRegistry.all.filter { packageManager.hasSystemFeature(it.featureName) }.toSet()
    }
    private var state: VectorServiceHolder.State? = null
    private var binding = false
    private var saving = false
    private var lastConfirmed: SettingsSession.Values? = null
    private var started = false
    private var summaryRequest = 0
    private var summary = GuardStatusStore.Summary()
    private val serviceListener = VectorServiceHolder.Listener { snapshot ->
        val previous = state
        state = snapshot
        if (snapshot?.values != null) lastConfirmed = snapshot.values
        val switchesOnly = previous != null && snapshot != null &&
            previous.googleTargets === snapshot.googleTargets && previous.values != snapshot.values &&
            previous.values?.resetEpoch == snapshot.values?.resetEpoch
        if (!switchesOnly) {
            // PID やリセット世代が変わった画面に古い集計を表示しない。
            if (previous?.googleTargets != snapshot?.googleTargets ||
                previous?.systemServerTarget != snapshot?.systemServerTarget ||
                previous?.values?.resetEpoch != snapshot?.values?.resetEpoch
            ) summary = GuardStatusStore.Summary()
            refreshSummary()
        }
        render()
    }
    private val guardListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        if (started) refreshStatus()
    }

    private fun refreshStatus() {
        VectorServiceHolder.triggerAutoHotReloadIfStale()
        if (state == null) refreshSummary()
    }

    private fun refreshSummary() {
        val request = ++summaryRequest
        VectorServiceHolder.loadSummary(this, state) { updated ->
            if (request != summaryRequest || !started || isDestroyed || isFinishing) return@loadSummary
            summary = updated
            render()
        }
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
        findViewById<View>(R.id.refresh).setOnClickListener { refreshStatus() }
        findViewById<View>(R.id.reset).setOnClickListener {
            save(R.string.reset_done, SettingsSession::resetGuard)
        }
        findViewById<View>(R.id.open_source_licenses).setOnClickListener {
            LicenseListDialog().show(supportFragmentManager, "licenses")
        }
        findViewById<TextView>(R.id.version).text = getString(R.string.version, BuildConfig.VERSION_NAME)
        buildToggles()
    }

    override fun onStart() {
        super.onStart()
        started = true
        GuardStatusStore.preferences(this).registerOnSharedPreferenceChangeListener(guardListener)
        VectorServiceHolder.addListener(serviceListener)
        VectorServiceHolder.triggerAutoHotReloadIfStale()
    }

    override fun onStop() {
        started = false
        summaryRequest++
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
                    val notification = if (descriptor.liveApply) R.string.save_done else R.string.restart
                    save(notification) { it.setEnabled(descriptor, checked) }
                }
            }
            toggles[descriptor] = toggle
            parent.addView(row)
        }
    }

    private fun save(successMessage: Int, change: (SettingsSession) -> Boolean) {
        val session = state?.session
        if (session == null || saving) {
            render()
            return
        }
        saving = true
        render()
        VectorServiceHolder.save(session, change) complete@{ success ->
            if (isDestroyed || isFinishing) return@complete
            saving = false
            if (!started) return@complete
            render()
            message(if (success) successMessage else R.string.save_error)
        }
    }

    private fun render() {
        val snapshot = state
        val values = snapshot?.values
        findViewById<TextView>(R.id.connection).setText(
            if (snapshot == null) R.string.disconnected else R.string.connected,
        )
        findViewById<TextView>(R.id.connection_detail).text = when {
            snapshot == null -> getString(R.string.enable_vector)
            snapshot.apiVersion < 102 -> getString(R.string.api_required, snapshot.apiVersion)
            values == null -> getString(R.string.prefs_error)
            else -> getString(R.string.connection_detail, snapshot.apiVersion)
        }
        val targets = snapshot?.googleTargets
        val activeCount = summary.activeCount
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
            report == null || report.pid <= 0 || report.pid != system.pid ||
                report.moduleVersion.toLong() != system.loadedVersionCode -> R.string.system_unknown
            !report.hooksActive -> R.string.system_inactive
            else -> R.string.system_running
        })
        val currentStatus = when {
            summary.reports.isEmpty() -> getString(R.string.no_reports)
            summary.blockedProcesses.isNotEmpty() -> getString(
                R.string.blocked, summary.blockedProcesses.joinToString("\n"), summary.maxStrikes,
            )
            summary.reports.any { !it.hooksActive } -> getString(R.string.hooks_inactive)
            summary.maxStrikes > 0 -> getString(R.string.checking, summary.maxStrikes, CrashGuard.MAX_STRIKES)
            else -> getString(R.string.healthy)
        }
        findViewById<TextView>(R.id.guard_status).text = buildString {
            append(currentStatus)
            for (record in summary.history) {
                val label = if (record.blocked) R.string.past_safe_mode else R.string.past_strikes
                append('\n').append(getString(label, record.processName, record.strikes))
            }
        }
        findViewById<View>(R.id.reset).isEnabled = values != null && !saving

        binding = true
        try {
            toggles.forEach { (descriptor, toggle) ->
                toggle.isEnabled = values != null && !saving
                val confirmed = lastConfirmed?.switches?.get(descriptor.prefKey) ?: descriptor.defaultValue
                if (!saving) toggle.isChecked = confirmed
                val id = if (descriptor.featureName == TweaksConfig.FEATURE_LIVE_TRANSLATE) {
                    R.id.live_value
                } else {
                    R.id.search_value
                }
                findViewById<TextView>(id).setText(when {
                    descriptor in nativeFeatures -> R.string.present
                    values != null && confirmed && activeCount > 0 -> R.string.supplemented
                    values != null && confirmed -> R.string.configured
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
