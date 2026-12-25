package net.ryuya_dev.ctslivetranslate.hook

import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.content.pm.FeatureInfo
import android.util.Log
import dev.ryuya.xposedkit.HookTransaction
import dev.ryuya.xposedkit.HotReloadGate
import dev.ryuya.xposedkit.InlineDeoptimizer
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicInteger
import net.ryuya_dev.ctslivetranslate.config.TweaksConfig

/** Google アプリのプロセス内でのみ、端末機能の問い合わせ結果を補う。 */
internal class ApplicationPackageManagerFeatureHook(
    private val xposed: XposedInterface,
    @Volatile var preferences: SharedPreferences?,
    private val reloadGate: HotReloadGate = HotReloadGate(),
    private val onSettingsMissing: () -> Unit = {},
    private val onDisabled: () -> Unit,
) {
    private val failures = AtomicInteger()
    private val retry = SettingsRetry()

    val disabled: Boolean get() = failures.get() >= MAX_FAILURES

    @SuppressLint("PrivateApi")
    fun install(loader: ClassLoader): Int {
        val transaction = HookTransaction { error -> warn("フックのロールバックに失敗しました", error) }
        try {
            val owner = Class.forName("android.app.ApplicationPackageManager", false, loader)
            val installed = mutableListOf<Method>()
            fun register(name: String, vararg parameters: Class<*>, hook: Hooker) {
                val method: Method
                val handle = try {
                    method = owner.getDeclaredMethod(name, *parameters)
                    xposed.hook(method).intercept { chain ->
                        reloadGate.invoke(chain) { hook.intercept(chain) }
                    }
                } catch (error: Throwable) {
                    warn("$name (${parameters.size} 引数) の登録をスキップしました", error)
                    return
                }
                transaction.addHook(handle)
                installed.add(method)
            }
            register("hasSystemFeature", String::class.java, hook = ::hasSystemFeature)
            register("hasSystemFeature", String::class.java, Integer.TYPE, hook = ::hasSystemFeature)
            register("getSystemAvailableFeatures", hook = ::availableFeatures)
            if (installed.isEmpty()) {
                transaction.rollback()
                return 0
            }
            InlineDeoptimizer.deoptimizeExecutables(
                xposed,
                installed,
                onError = { member, error -> warn("最適化解除に失敗しました: ${member.name}", error) },
            )
            return transaction.commit().size
        } catch (error: Throwable) {
            transaction.rollback()
            warn("パッケージ管理のフックを初期化できません", error)
            return 0
        }
    }

    private fun settings(): SharedPreferences? {
        val current = preferences
        if (current == null && retry.tryAcquire()) {
            runCatching(onSettingsMissing).onFailure { warn("設定の再取得を予約できません", it) }
        }
        return current
    }

    internal fun hasSystemFeature(chain: Chain): Any? {
        val supported = guarded(false) {
            val args = chain.args
            if ((args.getOrNull(1) as? Int ?: 0) > 0) return@guarded false
            when (args[0]) {
                TweaksConfig.FEATURE_LIVE_TRANSLATE -> settings()?.getBoolean(
                    TweaksConfig.KEY_ENABLE_LIVE_TRANSLATE, TweaksConfig.DEFAULT_LIVE_TRANSLATE,
                ) == true
                TweaksConfig.FEATURE_CONTEXTUAL_SEARCH -> settings()?.getBoolean(
                    TweaksConfig.KEY_ENABLE_CONTEXTUAL_SEARCH, TweaksConfig.DEFAULT_CONTEXTUAL_SEARCH,
                ) == true
                else -> false
            }
        }
        return if (supported) true else chain.proceed()
    }

    internal fun availableFeatures(chain: Chain): Any? {
        // 元の呼び出しは例外保護の外で一度だけ実行する。元の例外もそのまま呼び出し側へ渡す。
        val original = chain.proceed()
        if (disabled || original !is Array<*>) return original
        return guarded<Any?>(original) {
            val prefs = settings() ?: return@guarded original
            var addLive = prefs.getBoolean(TweaksConfig.KEY_ENABLE_LIVE_TRANSLATE, TweaksConfig.DEFAULT_LIVE_TRANSLATE)
            var addSearch = prefs.getBoolean(
                TweaksConfig.KEY_ENABLE_CONTEXTUAL_SEARCH, TweaksConfig.DEFAULT_CONTEXTUAL_SEARCH,
            )
            for (feature in original) {
                if (!addLive && !addSearch) break
                when ((feature as? FeatureInfo)?.name) {
                    TweaksConfig.FEATURE_LIVE_TRANSLATE -> addLive = false
                    TweaksConfig.FEATURE_CONTEXTUAL_SEARCH -> addSearch = false
                }
            }
            if (!addLive && !addSearch) return@guarded original
            val result = arrayOfNulls<FeatureInfo>(original.size + if (addLive && addSearch) 2 else 1)
            System.arraycopy(original, 0, result, 0, original.size)
            if (addLive) result[original.size] = FeatureInfo().apply { name = TweaksConfig.FEATURE_LIVE_TRANSLATE }
            if (addSearch) result[result.lastIndex] = FeatureInfo().apply { name = TweaksConfig.FEATURE_CONTEXTUAL_SEARCH }
            result
        }
    }

    /** 上限到達後は別スレッドの成功で解除されないよう、停止と回数を同じ変数で管理する。 */
    private inline fun <T> guarded(fallback: T, operation: () -> T): T {
        if (disabled) return fallback
        return try {
            val result = operation()
            if (failures.get() != 0) failures.updateAndGet { if (it >= MAX_FAILURES) it else 0 }
            if (disabled) fallback else result
        } catch (error: Throwable) {
            val before = failures.getAndUpdate { if (it < MAX_FAILURES) it + 1 else it }
            if (before < MAX_FAILURES) warn("機能判定に失敗しました", error)
            if (before == MAX_FAILURES - 1) {
                runCatching { Log.e(TweaksConfig.LOG_TAG, "機能判定を停止しました") }
                    .onFailure { warn("停止ログを記録できません", it) }
                runCatching(onDisabled).onFailure { warn("停止を通知できません", it) }
            }
            fallback
        }
    }

    private companion object {
        const val MAX_FAILURES = 5
    }
}
