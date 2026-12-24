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
import java.util.concurrent.atomic.AtomicInteger
import net.ryuya_dev.ctslivetranslate.config.TweaksConfig

/** Google アプリのプロセス内でのみ、端末機能の問い合わせ結果を補う。 */
internal class ApplicationPackageManagerFeatureHook(
    private val xposed: XposedInterface,
    private val preferences: SharedPreferences?,
    private val reloadGate: HotReloadGate = HotReloadGate(),
    private val onDisabled: () -> Unit,
) {
    private val failures = AtomicInteger()
    private val features = listOf(
        TweaksConfig.FEATURE_LIVE_TRANSLATE,
        TweaksConfig.FEATURE_CONTEXTUAL_SEARCH,
    )

    val disabled: Boolean get() = failures.get() >= MAX_FAILURES

    @SuppressLint("PrivateApi")
    fun install(loader: ClassLoader): Int {
        val transaction = HookTransaction { error -> warn("フックのロールバックに失敗しました", error) }
        try {
            val owner = Class.forName("android.app.ApplicationPackageManager", false, loader)
            var hasHooks = false
            fun register(name: String, vararg parameters: Class<*>, hook: Hooker) {
                val handle = try {
                    val method = owner.getDeclaredMethod(name, *parameters)
                    xposed.hook(method).intercept { chain ->
                        reloadGate.invoke(chain) { hook.intercept(chain) }
                    }
                } catch (error: Throwable) {
                    warn("$name (${parameters.size} 引数) の登録をスキップしました", error)
                    return
                }
                transaction.addHook(handle)
                hasHooks = true
            }
            register("hasSystemFeature", String::class.java, hook = ::hasSystemFeature)
            register("hasSystemFeature", String::class.java, Integer.TYPE, hook = ::hasSystemFeature)
            register("getSystemAvailableFeatures", hook = ::availableFeatures)
            if (!hasHooks) {
                transaction.rollback()
                return 0
            }
            InlineDeoptimizer.deoptimizeClasses(
                xposed,
                owner,
                onError = { member, error -> warn("最適化解除に失敗しました: ${member.name}", error) },
            )
            return transaction.commit().size
        } catch (error: Throwable) {
            transaction.rollback()
            warn("パッケージ管理のフックを初期化できません", error)
            return 0
        }
    }

    private fun warn(message: String, error: Throwable) {
        runCatching { Log.w(TweaksConfig.LOG_TAG, message, error) }
    }

    private fun enabled(name: String?): Boolean {
        val key: String
        val defaultValue: Boolean
        when (name) {
            TweaksConfig.FEATURE_LIVE_TRANSLATE -> {
                key = TweaksConfig.KEY_ENABLE_LIVE_TRANSLATE
                defaultValue = TweaksConfig.DEFAULT_LIVE_TRANSLATE
            }
            TweaksConfig.FEATURE_CONTEXTUAL_SEARCH -> {
                key = TweaksConfig.KEY_ENABLE_CONTEXTUAL_SEARCH
                defaultValue = TweaksConfig.DEFAULT_CONTEXTUAL_SEARCH
            }
            else -> return false
        }
        return preferences?.getBoolean(key, defaultValue) ?: defaultValue
    }

    private fun hasSystemFeature(chain: Chain): Any? {
        val supported = guarded(false) { enabled(chain.getArg(0) as? String) }
        return if (supported) true else chain.proceed()
    }

    private fun availableFeatures(chain: Chain): Any? {
        // 元の呼び出しは例外保護の外で一度だけ実行する。元の例外もそのまま呼び出し側へ渡す。
        val original = chain.proceed()
        if (disabled || original !is Array<*>) return original
        return guarded<Any?>(original) {
            val missing = features.filter { name ->
                enabled(name) && original.none { (it as? FeatureInfo)?.name == name }
            }
            if (missing.isEmpty()) return@guarded original
            val result = arrayOfNulls<FeatureInfo>(original.size + missing.size)
            System.arraycopy(original, 0, result, 0, original.size)
            missing.forEachIndexed { index, featureName ->
                result[original.size + index] = FeatureInfo().apply { name = featureName }
            }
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
            if (before < MAX_FAILURES) Log.w(TweaksConfig.LOG_TAG, "機能判定に失敗しました", error)
            if (before == MAX_FAILURES - 1) {
                Log.e(TweaksConfig.LOG_TAG, "機能判定を停止しました")
                runCatching { onDisabled() }
            }
            fallback
        }
    }

    private companion object {
        const val MAX_FAILURES = 5
    }
}
