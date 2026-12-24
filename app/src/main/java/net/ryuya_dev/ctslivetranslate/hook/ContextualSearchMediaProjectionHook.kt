package net.ryuya_dev.ctslivetranslate.hook

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.IInterface
import android.os.UserHandle
import android.util.Log
import android.view.Display
import dev.ryuya.xposedkit.HookTransaction
import dev.ryuya.xposedkit.HotReloadGate
import dev.ryuya.xposedkit.InlineDeoptimizer
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import net.ryuya_dev.ctslivetranslate.config.TweaksConfig

/** かこって検索の起動時に限り、Google アプリ向けの一時的な画面共有情報を補う。 */
@SuppressLint("PrivateApi", "BlockedPrivateApi")
internal class ContextualSearchMediaProjectionHook(
    private val xposed: XposedInterface,
    private val onFirstInvocation: () -> Unit,
    private val onDisabled: () -> Unit,
    private val reloadGate: HotReloadGate = HotReloadGate(),
) {
    @Volatile internal var settingsLoaded = false
        private set
    @Volatile var preferences: SharedPreferences? = null
        set(value) {
            field = value
            settingsLoaded = value != null
        }

    private val failures = AtomicInteger()
    private val invoked = AtomicBoolean()
    private val attached = AtomicBoolean()
    val disabled: Boolean get() = failures.get() >= MAX_FAILURES

    fun install(loader: ClassLoader): Int {
        val transaction = HookTransaction { error -> warn("フックのロールバックに失敗しました", error) }
        try {
            val owner = Class.forName(SERVICE, false, loader)
            val interceptor = createInterceptor(owner)
            var hasHooks = false
            for (method in owner.declaredMethods) {
                if (method.name != "getContextualSearchIntent" || method.returnType != Intent::class.java) continue
                val handle = try {
                    xposed.hook(method).intercept(interceptor)
                } catch (error: Throwable) {
                    warn("起動 Intent のフック登録に失敗しました", error)
                    continue
                }
                transaction.addHook(handle)
                hasHooks = true
            }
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
            warn("かこって検索のフックを初期化できません", error)
            return 0
        }
    }

    internal fun createInterceptor(owner: Class<*>): Hooker {
        val fields = ServiceFields(owner)
        return Hooker { chain -> reloadGate.invoke(chain) { intercept(chain, fields) } }
    }

    private fun intercept(chain: Chain, fields: ServiceFields): Intent? {
        var original: Intent? = null
        var notify = false
        try {
            val intent = chain.proceed() as? Intent ?: return null
            original = intent
            if (disabled) return intent
            notify = invoked.compareAndSet(false, true)
            // 初回の読み込み中はオフ設定を尊重できないため、完了まで補完を見送る。
            if (!settingsLoaded) return intent
            val prefs = preferences ?: return intent
            val enabled = prefs.getBoolean(
                TweaksConfig.KEY_ENABLE_LIVE_TRANSLATE, TweaksConfig.DEFAULT_LIVE_TRANSLATE,
            )
            if (!enabled || intent.action != ACTION || intent.hasExtra(TweaksConfig.EXTRA_MEDIA_PROJECTION)) {
                return intent
            }
            val targetPackage = intent.component?.packageName ?: intent.`package`
            if (targetPackage != TweaksConfig.TARGET_PACKAGE) return intent
            val args = chain.args
            val userId = if (args.getOrNull(0) is Int && args.getOrNull(1) is Int) {
                (args[1] as Int).coerceAtLeast(0)
            } else 0
            val displayId = displayId(args)
            val service = chain.thisObject ?: return intent
            val identity = Binder.clearCallingIdentity()
            try {
                val uid = fields.uid(service, targetPackage, userId) ?: return intent
                val binder = createProjection(uid, targetPackage, displayId) ?: return intent
                if (disabled) return intent
                intent.putExtras(Bundle(1).apply { putBinder(TweaksConfig.EXTRA_MEDIA_PROJECTION, binder) })
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
            // 別スレッドで停止済みなら成功しても再開しない。
            failures.updateAndGet { if (it >= MAX_FAILURES) it else 0 }
            if (attached.compareAndSet(false, true)) {
                notify = true
                runCatching { Log.i(TweaksConfig.LOG_TAG, "画面共有情報を補完しました") }
            }
        } catch (error: Throwable) {
            runCatching {
                val before = failures.getAndUpdate { if (it < MAX_FAILURES) it + 1 else it }
                if (before < MAX_FAILURES) warn("画面共有情報の補完に失敗しました", error)
                if (before == MAX_FAILURES - 1) onDisabled()
            }
        } finally {
            // 初回がスキップされた場合は、初めて補完できたときにも報告の機会を設ける。
            if (notify) runCatching(onFirstInvocation)
        }
        return original
    }

    private fun displayId(args: List<*>): Int {
        val config = args.firstOrNull { it?.javaClass?.name == CONFIG } ?: return Display.DEFAULT_DISPLAY
        return runCatching {
            (config.javaClass.getMethod("getDisplayId").invoke(config) as? Int)?.takeIf { it >= 0 }
        }.getOrNull() ?: Display.DEFAULT_DISPLAY
    }

    /** サービスのフィールドだけを保持し、ユーザーごとの UID は毎回解決する。 */
    private class ServiceFields(owner: Class<*>) {
        private val context = owner.field("mContext")
        private val internalManager = owner.field("mPackageManager")

        private fun Class<*>.field(name: String): Field? = runCatching {
            getDeclaredField(name).apply { isAccessible = true }
        }.getOrNull()

        fun uid(service: Any, name: String, userId: Int): Int? {
            val manager = runCatching { (context?.get(service) as? Context)?.packageManager }.getOrNull()
            if (manager != null) {
                runCatching {
                    PackageManager::class.java.getMethod("getPackageUidAsUser", String::class.java, Integer.TYPE)
                        .invoke(manager, name, userId) as Int
                }.getOrNull()?.takeIf { it >= 0 }?.let { return it }
            }
            runCatching {
                val field = internalManager ?: return@runCatching null
                field.type.getMethod("getPackageUid", String::class.java, java.lang.Long.TYPE, Integer.TYPE)
                    .invoke(field.get(service), name, 0L, userId) as Int
            }.getOrNull()?.takeIf { it >= 0 }?.let { return it }
            if (userId != 0) return null
            return runCatching { manager?.getPackageUid(name, 0) }.getOrNull()?.takeIf { it >= 0 }
        }
    }

    private fun createProjection(uid: Int, name: String, displayId: Int): IBinder? {
        val service = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, "media_projection") as? IBinder ?: return null
        val manager = Class.forName("$MANAGER\$Stub").getMethod("asInterface", IBinder::class.java)
            .invoke(null, service) ?: return null
        val type = Class.forName(MANAGER)
        val parameters = arrayOf(Integer.TYPE, String::class.java, Integer.TYPE, java.lang.Boolean.TYPE)
        // 呼び出し自体が失敗した場合、別の形式で同じ要求を再実行しない。
        val withDisplay = try {
            type.getMethod("createProjection", *parameters, Integer.TYPE)
        } catch (_: NoSuchMethodException) {
            null
        }
        val projection = try {
            if (withDisplay != null) {
                withDisplay.invoke(manager, uid, name, 0, false, displayId)
            } else {
                type.getMethod("createProjection", *parameters).invoke(manager, uid, name, 0, false)
            }
        } catch (error: InvocationTargetException) {
            val cause = error.targetException
            if (cause is SecurityException) {
                // Android 16 初期 AOSP は checkCallingPermission を使うため system_server 同一プロセス内呼び出しが拒否される。
                // Android 16 QPR と同じ checkCallingOrSelfPermission 検証を行ったうえで createProjectionInternal を呼ぶ。
                createProjectionViaSystemSelf(service, uid, name, displayId, cause)
            } else {
                throw error
            }
        } as? IInterface ?: return null
        runCatching {
            Class.forName("android.media.projection.IMediaProjection")
                .getMethod("setRecordingOverlay", java.lang.Boolean.TYPE).invoke(projection, true)
        }
        return projection.asBinder()
    }

    private fun createProjectionViaSystemSelf(
        binderService: IBinder,
        uid: Int,
        name: String,
        displayId: Int,
        originalError: SecurityException,
    ): Any? {
        val outer = binderService.javaClass.getDeclaredField("this\$0").apply { isAccessible = true }
            .get(binderService) ?: throw originalError
        val serviceContext = outer.javaClass.getDeclaredField("mContext").apply { isAccessible = true }
            .get(outer) as? Context ?: throw originalError
        if (serviceContext.checkCallingOrSelfPermission(PERMISSION_MANAGE_MEDIA_PROJECTION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw originalError
        }
        val targetUser = UserHandle.getUserHandleForUid(uid)
        if (targetUser != Binder.getCallingUserHandle()) {
            serviceContext.enforceCallingOrSelfPermission(
                PERMISSION_INTERACT_ACROSS_USERS_FULL, "createProjection",
            )
        }
        val owner = outer.javaClass
        val baseParams = arrayOf(
            Integer.TYPE,
            String::class.java,
            Integer.TYPE,
            java.lang.Boolean.TYPE,
            UserHandle::class.java,
        )
        val withDisplay = try {
            owner.getDeclaredMethod("createProjectionInternal", *baseParams, Integer.TYPE)
                .apply { isAccessible = true }
        } catch (_: NoSuchMethodException) {
            null
        }
        return if (withDisplay != null) {
            withDisplay.invoke(outer, uid, name, 0, false, targetUser, displayId)
        } else {
            owner.getDeclaredMethod("createProjectionInternal", *baseParams)
                .apply { isAccessible = true }
                .invoke(outer, uid, name, 0, false, targetUser)
        }
    }

    private fun warn(message: String, error: Throwable) {
        runCatching { Log.w(TweaksConfig.LOG_TAG, message, error) }
    }

    private companion object {
        const val MAX_FAILURES = 5
        const val SERVICE = "com.android.server.contextualsearch.ContextualSearchManagerService"
        const val CONFIG = "android.app.contextualsearch.ContextualSearchConfig"
        const val ACTION = "android.app.contextualsearch.action.LAUNCH_CONTEXTUAL_SEARCH"
        const val MANAGER = "android.media.projection.IMediaProjectionManager"
        const val PERMISSION_MANAGE_MEDIA_PROJECTION = "android.permission.MANAGE_MEDIA_PROJECTION"
        const val PERMISSION_INTERACT_ACROSS_USERS_FULL = "android.permission.INTERACT_ACROSS_USERS_FULL"
    }
}
