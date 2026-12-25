package net.ryuya_dev.ctslivetranslate.hook

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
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
import java.util.concurrent.atomic.AtomicInteger
import net.ryuya_dev.ctslivetranslate.config.TweaksConfig
import net.ryuya_dev.ctslivetranslate.guard.CrashGuard
import net.ryuya_dev.ctslivetranslate.guard.GuardStatusProvider
import net.ryuya_dev.ctslivetranslate.guard.GuardStatusStore

/** 診断ログの失敗はホスト側へ伝播させない。 */
internal fun warn(message: String, error: Throwable) {
    try {
        Log.w(TweaksConfig.LOG_TAG, message, error)
    } catch (_: Throwable) {
        // 起動直後などログを利用できない場合も処理を続ける。
    }
}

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

    @Volatile private var host: Host? = null
    @Volatile private var processName: String? = null
    @Volatile private var isSystemServer = false
    private var initializing = false
    private var retiring = false
    private var latestAppReport = 0L
    private val pendingOldHooks = PendingOldHooks { error -> warn("旧フックを解除できませんでした", error) }
    private val reloadGate = HotReloadGate { error -> warn("ホットリロード終了処理に失敗しました", error) }
    private val worker = ModuleWorker { error -> warn("保護状態の更新に失敗しました", error) }

    init {
        reloadGate.addRequiredRetireAction { worker.stopAndAwait(1_000L) }
    }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        runCatching {
            isSystemServer = param.isSystemServer
            processName = param.processName
        }.onFailure { warn("プロセス情報を取得できません", it) }
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        if (!isSystemServer || host != null) return
        runCatching {
            start(
                Host(param.classLoader, TweaksConfig.SYSTEM_SERVER_PACKAGE, "", "", emptyList(), true),
            )
        }.onFailure { warn("システムフックを初期化できません", it) }
    }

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
        start(target)
    }

    // 同一インスタンスでは 1 世代だけを開始し、登録と初期化が終わるまでは退役させない。
    private fun start(target: Host) {
        synchronized(this) {
            if (host != null) return
            host = target
            initializing = true
        }
        try {
            reloadGate.track()
            if (target.isSystemServer) initializeSystemServer(target) else initialize(target)
        } finally {
            synchronized(this) { initializing = false }
        }
    }

    override fun onHotReloading(param: HotReloadingParam): Boolean {
        val current = synchronized(this) {
            if (initializing || retiring) return false
            val target = host ?: return false
            retiring = true
            target
        }
        return try {
            // 必須処理の再試行時はゲートの保存処理が再実行されないため、新しい要求にも状態を渡す。
            if (reloadGate.isRetired) param.setSavedInstanceState(current.save())
            reloadGate.tryRetire { param.setSavedInstanceState(current.save()) }
        } catch (error: Throwable) {
            warn("ホットリロードの退避に失敗しました", error)
            false
        } finally {
            synchronized(this) { retiring = false }
        }
    }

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
                start(target)
            } catch (error: Throwable) {
                warn("ホットリロード後の初期化に失敗しました", error)
            }
        }
    }

    private fun readPreferences(): SharedPreferences? =
        runCatching { getRemotePreferences(TweaksConfig.PREFS_GROUP) }
            .onFailure { warn("設定を取得できないため補完を見送ります", it) }
            .getOrNull()

    private fun scheduleRetries(task: () -> Unit) {
        worker.schedule(TweaksConfig.FIRST_SETTINGS_RETRY_MS, task)
        worker.schedule(TweaksConfig.SECOND_SETTINGS_RETRY_MS, task)
    }

    private fun initializeSystemServer(target: Host) {
        val installed = AtomicInteger(-1)
        var reported: Boolean? = null
        lateinit var hook: ContextualSearchMediaProjectionHook

        // 報告済みの状態は単一のワーカースレッドだけが読み書きする。
        fun refresh() {
            if (!hook.settingsLoaded) hook.preferences = readPreferences()
            val count = installed.get()
            if (count < 0) return
            val active = hook.isActive(count)
            if (reported == active) return
            val identity = Binder.clearCallingIdentity()
            try {
                val context = currentSystemContext() ?: currentApplication() ?: return
                GuardStatusProvider.report(context, target.processName, false, 0, 0L, active)
                reported = active
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        }

        hook = ContextualSearchMediaProjectionHook(
            this,
            onFirstInvocation = { worker.schedule(0, ::refresh) },
            onDisabled = { worker.schedule(0, ::refresh) },
            reloadGate = reloadGate,
        )
        // 起動直後は設定取得だけを行い、システムサービスが揃う前のプロバイダ起動を避ける。
        worker.schedule(0) { hook.preferences = readPreferences() }
        installed.set(hook.install(target.loader))
        scheduleRetries(::refresh)
        Log.i(TweaksConfig.LOG_TAG, "${target.processName}: フック登録 ${installed.get()} 件")
    }

    private fun initialize(target: Host, prefs: SharedPreferences? = readPreferences()) {
        val requestedEpoch = runCatching { prefs?.getLong(TweaksConfig.KEY_CRASH_GUARD_RESET_EPOCH, 0L) }
            .getOrNull()
        val attempt = runCatching {
            CrashGuard.beginAttempt(
                CrashGuard.appFile(target.dePath, target.processName),
                CrashGuard.hostSignature(target.apkPath, target.splits),
                requestedEpoch,
            )
        }.getOrElse {
            warn("保護状態を保存できないためフックを見送ります", it)
            worker.schedule(0) { report(target, requestedEpoch ?: 0L, false, 0, false) }
            return
        }
        if (attempt.blocked) {
            Log.w(TweaksConfig.LOG_TAG, "セーフモード: ${target.processName}")
            worker.schedule(0) { report(target, attempt.resetEpoch, true, attempt.strikes, false) }
            if (prefs == null) retryBlockedReset(target, attempt.resetEpoch)
            return
        }

        var current = attempt
        var healthy = false
        val installed = AtomicInteger(-1)
        lateinit var hook: ApplicationPackageManagerFeatureHook
        fun reportCurrent() {
            val count = installed.get()
            if (count < 0) return
            val active = count > 0 && hook.preferences != null && !hook.disabled
            report(target, current.resetEpoch, false, if (healthy) 0 else current.strikes, active)
        }
        fun recoverSettings() {
            if (hook.preferences != null) return
            val recovered = readPreferences() ?: return
            val epoch = recovered.getLong(TweaksConfig.KEY_CRASH_GUARD_RESET_EPOCH, 0L)
            // 起動前の手動リセットを初回通信の失敗で見落とした場合も報告世代を合わせる。
            if (!GuardStatusStore.matchesResetEpoch(epoch, current.resetEpoch)) {
                val updated = CrashGuard.beginAttempt(current.file, current.hostSignature, epoch)
                if (updated.blocked) return
                current = updated
                if (healthy) healthy = CrashGuard.markHealthy(current)
            }
            hook.preferences = recovered
            reportCurrent()
        }
        hook = ApplicationPackageManagerFeatureHook(
            this, prefs, reloadGate,
            onSettingsMissing = { worker.schedule(0, ::recoverSettings) },
            onDisabled = { worker.schedule(0, ::reportCurrent) },
        )
        installed.set(hook.install(target.loader))
        Log.i(TweaksConfig.LOG_TAG, "${target.processName}: フック登録 ${installed.get()} 件")
        if (prefs == null) scheduleRetries(::recoverSettings)
        worker.schedule(1_000, ::reportCurrent)
        worker.schedule(10_000) {
            if (CrashGuard.markHealthy(current)) {
                healthy = true
                reportCurrent()
            }
        }
    }

    // 設定未取得のまま保護が発動した場合は、明示的なリセットを確認できたときだけ再初期化する。
    private fun retryBlockedReset(target: Host, savedEpoch: Long) {
        var checked = false
        scheduleRetries {
            if (checked) return@scheduleRetries
            val prefs = readPreferences() ?: return@scheduleRetries
            val epoch = prefs.getLong(TweaksConfig.KEY_CRASH_GUARD_RESET_EPOCH, 0L)
            checked = true
            if (epoch > 0L && !GuardStatusStore.matchesResetEpoch(epoch, savedEpoch)) {
                reloadGate.runOrBypass({}) { initialize(target, prefs) }
            }
        }
    }

    private fun report(target: Host, epoch: Long, blocked: Boolean, strikes: Int, active: Boolean) {
        // ワーカーだけで番号を管理し、遅れて届いた古い報告で復旧後の状態を上書きしない。
        val sequence = ++latestAppReport
        // 起動直後は Application の生成前なので、取得できるまで短時間だけ再試行する。
        val context = currentApplication()
        if (context == null) {
            worker.schedule(1_500) {
                if (sequence != latestAppReport) return@schedule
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
