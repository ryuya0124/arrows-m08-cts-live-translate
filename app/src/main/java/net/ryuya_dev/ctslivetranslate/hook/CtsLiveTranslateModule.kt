package net.ryuya_dev.ctslivetranslate.hook

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.util.Log
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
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
    ) {
        // クラスローダーをまたぐ状態にはモジュール固有の型を含めない。
        fun save() = arrayListOf<Any>(loader, processName, apkPath, dePath, ArrayList(splits))
    }

    private var host: Host? = null
    private var processName: String? = null
    private var generation = 0
    private val scheduler = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "CtsLiveTranslate-Guard").apply { isDaemon = true }
    }.apply {
        setKeepAliveTime(20, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
        setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
        removeOnCancelPolicy = true
    }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        processName = param.processName
    }

    @Synchronized
    override fun onPackageReady(param: PackageReadyParam) {
        if (param.packageName != TweaksConfig.TARGET_PACKAGE || host != null) return
        val name = processName?.takeIf { it.isNotBlank() } ?: Application.getProcessName()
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
        param.setSavedInstanceState(current.save())
        generation++
        scheduler.shutdown()
        return true
    }

    @Synchronized
    override fun onHotReloaded(param: HotReloadedParam) {
        try {
            val state = param.savedInstanceState as? List<*> ?: return
            val name = state.getOrNull(1) as? String ?: return
            if (name != param.processName || !TweaksConfig.isTargetProcess(name)) return
            val target = Host(
                state.getOrNull(0) as? ClassLoader ?: return,
                name,
                state.getOrNull(2) as? String ?: return,
                state.getOrNull(3) as? String ?: return,
                (state.getOrNull(4) as? List<*>)?.filterIsInstance<String>().orEmpty(),
            )
            initialize(target)
        } finally {
            // 新しいフックを先に登録する。保護発動時や復元失敗時にも旧世代を残さない。
            param.oldHookHandles.forEach { handle ->
                runCatching { handle.unhook() }.onFailure {
                    Log.w(TweaksConfig.LOG_TAG, "旧フックを解除できませんでした", it)
                }
            }
        }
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
        val hook = ApplicationPackageManagerFeatureHook(this, prefs) {
            schedule(currentGeneration, 0) { report(target, epoch, false, strikes, false) }
        }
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
    private fun currentApplication(): Context? = runCatching {
        Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication")
            .invoke(null) as? Context
    }.getOrNull()
}
