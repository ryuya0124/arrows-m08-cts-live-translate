package net.ryuya_dev.ctslivetranslate.hook

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.os.Binder
import android.util.Log
import dev.ryuya.xposedkit.HotReloadGate
import dev.ryuya.xposedkit.PendingOldHooks
import dev.ryuya.xposedkit.ProcessGuards
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import net.ryuya_dev.ctslivetranslate.config.TweaksConfig
import net.ryuya_dev.ctslivetranslate.guard.CrashGuard
import net.ryuya_dev.ctslivetranslate.guard.GuardStatusProvider

class CtsLiveTranslateModule : XposedModule() {
    private data class Host(
        val loader: ClassLoader,
        val processName: String,
        val apkPath: String,
        val dePath: String,
        val splits: List<String>,
        val isSystemServer: Boolean = false,
    ) {
        // クラスローダーをまたぐ状態にはモジュール固有の型を含めない。
        fun save() = arrayListOf<Any>(loader, processName, apkPath, dePath, isSystemServer).apply {
            addAll(splits)
        }
    }

    private var host: Host? = null
    private var processName: String? = null
    private var isSystemServer = false
    @Volatile private var generation = 0
    private val pendingOldHooks = PendingOldHooks { error -> warn("旧フックを解除できませんでした", error) }
    private val reloadGate = HotReloadGate { error -> warn("ホットリロード終了処理に失敗しました", error) }
    private val scheduler = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "CtsLiveTranslate-Guard").apply { isDaemon = true }
    }.apply {
        setKeepAliveTime(20, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
        setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
        removeOnCancelPolicy = true
    }

    init {
        reloadGate.addRetireAction { scheduler.shutdown() }
    }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        runCatching {
            isSystemServer = param.isSystemServer
            processName = param.processName
        }
    }

    @Synchronized
    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        if (!isSystemServer || host != null) return
        runCatching {
            initializeSystemServer(
                Host(param.classLoader, TweaksConfig.SYSTEM_SERVER_PACKAGE, "", "", emptyList(), true),
            )
        }.onFailure { warn("システムフックを初期化できません", it) }
    }

    @Synchronized
    override fun onPackageReady(param: PackageReadyParam) {
        if (isSystemServer || host != null || param.packageName != TweaksConfig.TARGET_PACKAGE) return
        if (!param.isFirstPackage || ProcessGuards.isIsolatedProcess()) return
        val name = processName?.takeIf { it.isNotBlank() } ?: Application.getProcessName()
        if (
            !ProcessGuards.isEligibleAppProcess(
                packageName = param.packageName,
                processName = name,
                isFirstPackage = param.isFirstPackage,
                isolated = false,
            )
        ) return
        if (!TweaksConfig.isTargetProcess(name)) return
        val info = param.applicationInfo
        val target = Host(
            param.classLoader, name, info.sourceDir ?: return,
            info.deviceProtectedDataDir ?: return, info.splitSourceDirs.orEmpty().toList(),
        )
        initialize(target)
    }

    @Synchronized
    override fun onHotReloading(param: HotReloadingParam): Boolean {
        val current = host ?: return false
        return runCatching {
            reloadGate.tryRetire {
                param.setSavedInstanceState(current.save())
                generation++
            }
        }.getOrDefault(false)
    }

    @Synchronized
    override fun onHotReloaded(param: HotReloadedParam) {
        pendingOldHooks.track(param.oldHookHandles)
        // 新しいフックを先に登録する。保護発動時や復元失敗時にも旧世代を残さない。
        pendingOldHooks.unhookAfter {
            try {
                val state = param.savedInstanceState as? List<*> ?: return
                val name = state.getOrNull(1) as? String ?: return
                // v1.0.0 では 5 番目の要素が分割 APK のリストだった。
                val saved = state.getOrNull(4)
                val system = saved as? Boolean ?: false
                if (system != param.isSystemServer) return
                if (!system && ProcessGuards.isIsolatedProcess()) return
                if (system) {
                    if (name != TweaksConfig.SYSTEM_SERVER_PACKAGE) return
                } else if (name != param.processName || !TweaksConfig.isTargetProcess(name)) return
                isSystemServer = system
                processName = param.processName
                val target = Host(
                    state.getOrNull(0) as? ClassLoader ?: return,
                    name,
                    state.getOrNull(2) as? String ?: return,
                    state.getOrNull(3) as? String ?: return,
                    (saved as? List<*> ?: state.drop(5)).filterIsInstance<String>(),
                    system,
                )
                if (system) initializeSystemServer(target) else initialize(target)
            } catch (error: Throwable) {
                warn("ホットリロード後の初期化に失敗しました", error)
            }
        }
    }

    private fun warn(message: String, error: Throwable) {
        runCatching { Log.w(TweaksConfig.LOG_TAG, message, error) }
    }

    private fun initializeSystemServer(target: Host) {
        host = target
        val expected = ++generation
        var reported: Boolean? = null
        var installed = 0
        lateinit var hook: ContextualSearchMediaProjectionHook

        fun loadPreferences() {
            if (hook.preferences == null && generation == expected) {
                val prefs = runCatching { getRemotePreferences(TweaksConfig.PREFS_GROUP) }.getOrNull()
                if (prefs != null) hook.preferences = prefs
            }
        }

        // 報告済みの状態は単一のワーカースレッドだけが読み書きする。
        fun scheduleReport(delaySeconds: Long) {
            scheduler.schedule({
                runCatching {
                    loadPreferences()
                    // 登録完了を待つ。プロバイダとの通信中はロックを保持しない。
                    val active = synchronized(this) {
                        if (generation != expected) return@runCatching
                        installed > 0 && !hook.disabled
                    }
                    if (reported == active) return@runCatching
                    val identity = Binder.clearCallingIdentity()
                    try {
                        val context = currentSystemContext() ?: currentApplication() ?: return@runCatching
                        GuardStatusProvider.report(context, target.processName, false, 0, 0L, active)
                        reported = active
                    } finally {
                        Binder.restoreCallingIdentity(identity)
                    }
                }
            }, delaySeconds, TimeUnit.SECONDS)
        }

        hook = ContextualSearchMediaProjectionHook(
            this,
            onFirstInvocation = { scheduleReport(0) },
            onDisabled = { scheduleReport(0) },
            reloadGate = reloadGate,
        )
        // 設定サービスとの初回通信は起動スレッドで行わない。
        scheduler.execute(::loadPreferences)
        reloadGate.track()
        installed = hook.install(target.loader)
        scheduleReport(15)
        scheduleReport(45)
        Log.i(TweaksConfig.LOG_TAG, "${target.processName}: フック登録 $installed 件")
    }

    private fun initialize(target: Host) {
        host = target
        val currentGeneration = ++generation
        val prefs = runCatching { getRemotePreferences(TweaksConfig.PREFS_GROUP) }
            .onFailure { Log.w(TweaksConfig.LOG_TAG, "設定を取得できないため既定値を使います", it) }
            .getOrNull()
        val requestedEpoch = runCatching { prefs?.getLong(TweaksConfig.KEY_CRASH_GUARD_RESET_EPOCH, 0L) }
            .getOrNull()
        val attempt = runCatching {
            CrashGuard.beginAttempt(
                CrashGuard.appFile(target.dePath, target.processName),
                CrashGuard.hostSignature(target.apkPath, target.splits),
                requestedEpoch,
            )
        }.getOrElse {
            Log.w(TweaksConfig.LOG_TAG, "保護状態を保存できないためフックを見送ります", it)
            schedule(currentGeneration, 0) { report(target, requestedEpoch ?: 0L, false, 0, false) }
            return
        }
        val epoch = attempt.resetEpoch
        if (attempt.blocked) {
            Log.w(TweaksConfig.LOG_TAG, "セーフモード: ${target.processName}")
            schedule(currentGeneration, 0) { report(target, epoch, true, attempt.strikes, false) }
            return
        }

        var strikes = attempt.strikes
        val hook = ApplicationPackageManagerFeatureHook(this, prefs, reloadGate) {
            schedule(currentGeneration, 0) { report(target, epoch, false, strikes, false) }
        }
        reloadGate.track()
        val installed = hook.install(target.loader)
        Log.i(TweaksConfig.LOG_TAG, "${target.processName}: フック登録 $installed 件")
        fun reportCurrent() = report(target, epoch, false, strikes, installed > 0 && !hook.disabled)
        schedule(currentGeneration, 1000) { reportCurrent() }
        schedule(currentGeneration, 10_000) {
            if (CrashGuard.markHealthy(attempt)) {
                strikes = 0
                reportCurrent()
            }
        }
    }

    @Synchronized
    private fun schedule(expected: Int, delayMs: Long, task: () -> Unit) {
        if (scheduler.isShutdown) return
        scheduler.schedule({
            synchronized(this) {
                if (generation != expected) return@synchronized
                runCatching(task).onFailure { Log.w(TweaksConfig.LOG_TAG, "保護状態の更新に失敗しました", it) }
            }
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun report(target: Host, epoch: Long, blocked: Boolean, strikes: Int, active: Boolean) {
        // 起動直後は Application の生成前なので、取得できるまで短時間だけ再試行する。
        val context = currentApplication()
        if (context == null) {
            val expected = generation
            schedule(expected, 1500) {
                val app = currentApplication() ?: error("Google アプリの初期化待ちがタイムアウトしました")
                GuardStatusProvider.report(app, target.processName, blocked, strikes, epoch, active)
            }
            return
        }
        GuardStatusProvider.report(context, target.processName, blocked, strikes, epoch, active)
    }

    @SuppressLint("PrivateApi")
    private fun currentSystemContext(): Context? = runCatching {
        resolveSystemContext(Class.forName("android.app.ActivityThread"))
    }.getOrNull()

    @SuppressLint("PrivateApi")
    private fun currentApplication(): Context? = runCatching {
        Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication")
            .invoke(null) as? Context
    }.getOrNull()

    companion object {
        internal fun resolveSystemContext(activityThreadClass: Class<*>): Context? = runCatching {
            val thread = activityThreadClass.getDeclaredMethod("currentActivityThread")
                .apply { isAccessible = true }.invoke(null) ?: return@runCatching null
            activityThreadClass.getDeclaredMethod("getSystemContext")
                .apply { isAccessible = true }.invoke(thread) as? Context
        }.getOrNull()
    }
}
