package net.ryuya_dev.ctslivetranslate.ui

import android.content.SharedPreferences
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

/** サービス照会とリロード要求を直列化し、画面にはメインスレッドで状態を配信する。 */
object VectorServiceHolder {
    private const val DEFAULT_SERVICE_WAIT_TIMEOUT_MS = 6_000L

    data class State(
        val apiVersion: Int,
        val preferences: SharedPreferences?,
        val googleTargets: List<HookedTarget>?,
        val systemServerTarget: HookedTarget?,
        val requestedPids: Set<Int>,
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
    private var state: State? = null

    fun initialize() {
        if (!initialized.compareAndSet(false, true)) return
        XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
            override fun onServiceBind(service: XposedService) {
                coordinator.onServiceBind(service, ::runHotReloadCheck)
            }

            override fun onServiceDied(service: XposedService) {
                if (coordinator.onServiceDied(service)) {
                    main.post { if (coordinator.current() == null) publish(null) }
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
    }

    private fun publish(value: State?) {
        state = value
        listeners.toList().forEach { it.onStateChanged(value) }
    }

    fun triggerAutoHotReloadIfStale(
        waitForServiceTimeoutMs: Long = DEFAULT_SERVICE_WAIT_TIMEOUT_MS,
        onComplete: (() -> Unit)? = null,
    ) {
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
            val prefs = runCatching { service.getRemotePreferences(TweaksConfig.PREFS_GROUP) }
                .onFailure { Log.w(TweaksConfig.LOG_TAG, "設定を取得できません", it) }.getOrNull()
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
                            main.postDelayed({ triggerAutoHotReloadIfStale() }, 500)
                        }
                        requested.add(target.pid)
                    } catch (error: Exception) {
                        attempted.remove(key)
                        Log.w(TweaksConfig.LOG_TAG, "自動更新を要求できません: $key", error)
                    }
                }
                if (requested.isNotEmpty() || targets.any { it.state == HookedTarget.State.RELOADING }) {
                    main.postDelayed({
                        if (listeners.isNotEmpty() && coordinator.current() === service) triggerAutoHotReloadIfStale()
                    }, 2000)
                }
            }
            val google = targets?.filter { TweaksConfig.isTargetProcess(it.processName) }
            val system = targets?.firstOrNull { TweaksConfig.isSystemServerProcess(it.processName) }
                ?: targets?.firstOrNull(::isSystemServer)
            main.post {
                if (coordinator.current() === service) publish(State(api, prefs, google, system, requested))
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
