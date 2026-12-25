package net.ryuya_dev.ctslivetranslate.ui

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import io.github.libxposed.service.HookedTarget
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import net.ryuya_dev.ctslivetranslate.BuildConfig
import net.ryuya_dev.ctslivetranslate.config.TweaksConfig
import net.ryuya_dev.ctslivetranslate.guard.GuardStatusStore

/** サービス照会とリロード要求を直列化し、画面にはメインスレッドで状態を配信する。 */
internal object VectorServiceHolder {
    private const val DEFAULT_SERVICE_WAIT_TIMEOUT_MS = 6_000L

    data class State(
        val apiVersion: Int,
        val session: SettingsSession?,
        val googleTargets: List<HookedTarget>?,
        val systemServerTarget: HookedTarget?,
        val requestedPids: Set<Int>,
        val values: SettingsSession.Values? = session?.confirmed,
    )

    fun interface Listener {
        fun onStateChanged(state: State?)
    }

    private val initialized = AtomicBoolean()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val listeners = mutableSetOf<Listener>()
    private val attempted = mutableSetOf<String>()
    private val coordinator = ServiceBindCoordinator<XposedService>(
        scheduleTimeout = ::scheduleTimeout,
        executeWork = { worker.execute(it) },
    )
    // セッションの読み書きは直列ワーカーだけで行い、画面には確定済みの値を渡す。
    private var settings: SettingsSession? = null
    private var state: State? = null
    private var pendingService: XposedService? = null
    private var pendingDelay = 0L
    private val delayedCheck = Runnable {
        val service = pendingService
        pendingService = null
        if (service != null && listeners.isNotEmpty() && coordinator.current() === service) {
            triggerAutoHotReloadIfStale()
        }
    }

    fun initialize() {
        if (!initialized.compareAndSet(false, true)) return
        XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
            override fun onServiceBind(service: XposedService) {
                coordinator.onServiceBind(service, ::runHotReloadCheck)
            }

            override fun onServiceDied(service: XposedService) {
                if (coordinator.onServiceDied(service)) {
                    worker.execute { if (coordinator.current() == null) settings = null }
                    main.post {
                        if (pendingService === service) cancelDelayedCheck()
                        if (coordinator.current() == null) publish(null)
                    }
                }
            }
        })
    }

    fun addListener(listener: Listener) {
        listeners.add(listener)
        listener.onStateChanged(state)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
        if (listeners.isEmpty()) cancelDelayedCheck()
    }

    private fun cancelDelayedCheck() {
        main.removeCallbacks(delayedCheck)
        pendingService = null
    }

    private fun scheduleCheck(service: XposedService, delayMs: Long) {
        if (listeners.isEmpty() || coordinator.current() !== service) return
        // 既に完了通知後の早い照会を予約していれば、通常の再照会で遅らせない。
        if (pendingService === service && pendingDelay < delayMs) return
        cancelDelayedCheck()
        pendingService = service
        pendingDelay = delayMs
        main.postDelayed(delayedCheck, delayMs)
    }

    fun save(
        session: SettingsSession,
        change: (SettingsSession) -> Boolean,
        onComplete: (Boolean) -> Unit,
    ) {
        val service = coordinator.current()
        worker.execute {
            val success = service != null && coordinator.current() === service && settings === session &&
                runCatching { change(session) }.getOrDefault(false)
            val values = session.confirmed
            main.post {
                val current = state
                if (success && current?.session === session && coordinator.current() === service) {
                    publish(current.copy(values = values))
                }
                onComplete(success)
            }
        }
    }

    fun loadSummary(context: Context, snapshot: State?, onComplete: (GuardStatusStore.Summary) -> Unit) {
        val app = context.applicationContext
        worker.execute {
            val targets = snapshot?.googleTargets.orEmpty()
            val summary = runCatching {
                GuardStatusStore.summary(app, snapshot?.values?.resetEpoch) { report ->
                    targets.any { target ->
                        report.processName == target.processName && report.pid == target.pid &&
                            report.moduleVersion.toLong() == target.loadedVersionCode
                    }
                }
            }.getOrElse {
                Log.w(TweaksConfig.LOG_TAG, "保護記録を読み込めません", it)
                GuardStatusStore.Summary()
            }
            main.post { onComplete(summary) }
        }
    }

    private fun publish(value: State?) {
        if (value == null) cancelDelayedCheck()
        state = value
        listeners.toList().forEach { it.onStateChanged(value) }
    }

    fun triggerAutoHotReloadIfStale(
        waitForServiceTimeoutMs: Long = DEFAULT_SERVICE_WAIT_TIMEOUT_MS,
        onComplete: (() -> Unit)? = null,
    ) {
        cancelDelayedCheck()
        coordinator.trigger(waitForServiceTimeoutMs, ::runHotReloadCheck, onComplete)
    }

    private fun scheduleTimeout(delayMs: Long, timeout: () -> Unit): () -> Unit {
        val callback = Runnable(timeout)
        if (!main.postDelayed(callback, delayMs)) timeout()
        return { main.removeCallbacks(callback) }
    }

    private fun runHotReloadCheck(service: XposedService) {
        try {
            val api = service.apiVersion
            val session = runCatching {
                val prefs = service.getRemotePreferences(TweaksConfig.PREFS_GROUP)
                settings?.takeIf { it.preferences === prefs } ?: SettingsSession(prefs).also { settings = it }
            }.onFailure { Log.w(TweaksConfig.LOG_TAG, "設定を取得できません", it) }.getOrNull()
            val targets = runCatching {
                service.runningTargets.filter {
                    TweaksConfig.isTargetProcess(it.processName) || isSystemServer(it)
                }
            }.onFailure { Log.w(TweaksConfig.LOG_TAG, "プロセス一覧を取得できません", it) }.getOrNull()
            val requested = mutableSetOf<Int>()
            if (targets != null) {
                attempted.retainAll(targets.map(::reloadKey).toSet())
                for (target in targets) {
                    if (target.state == HookedTarget.State.RELOADING || !isStale(target)) continue
                    val key = reloadKey(target)
                    if (!attempted.add(key)) continue
                    try {
                        service.hotReloadModule(target, Bundle()) { _, result ->
                            Log.i(TweaksConfig.LOG_TAG, "自動更新 $key: ${result.status()}")
                            main.post { scheduleCheck(service, 500L) }
                        }
                        requested.add(target.pid)
                    } catch (error: Exception) {
                        attempted.remove(key)
                        Log.w(TweaksConfig.LOG_TAG, "自動更新を要求できません: $key", error)
                    }
                }
                if (requested.isNotEmpty() || targets.any { it.state == HookedTarget.State.RELOADING }) {
                    main.post { scheduleCheck(service, 2_000L) }
                }
            }
            val google = targets?.filter { TweaksConfig.isTargetProcess(it.processName) }
            val system = targets?.firstOrNull { TweaksConfig.isSystemServerProcess(it.processName) }
                ?: targets?.firstOrNull(::isSystemServer)
            val snapshot = State(api, session, google, system, requested)
            main.post {
                if (coordinator.current() === service) publish(snapshot)
            }
        } catch (error: Exception) {
            Log.w(TweaksConfig.LOG_TAG, "Vector に接続できません", error)
            main.post { if (coordinator.current() === service) publish(null) }
        }
    }

    private fun isSystemServer(target: HookedTarget): Boolean =
        target.uid == Process.SYSTEM_UID || TweaksConfig.isSystemServerProcess(target.processName)

    fun isStale(target: HookedTarget): Boolean =
        target.state == HookedTarget.State.STALE ||
            target.loadedVersionCode < BuildConfig.VERSION_CODE.toLong()

    private fun reloadKey(target: HookedTarget) =
        "${target.pid}:${target.loadedVersionCode}->${BuildConfig.VERSION_CODE}"
}
