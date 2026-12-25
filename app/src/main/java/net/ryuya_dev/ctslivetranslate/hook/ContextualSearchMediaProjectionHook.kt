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
import java.lang.reflect.Method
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
    private val retry: SettingsRetry = SettingsRetry(),
) {
    @Volatile var preferences: SharedPreferences? = null
    internal val settingsLoaded: Boolean get() = preferences != null

    private val failures = AtomicInteger()
    private val invoked = AtomicBoolean()
    private val attached = AtomicBoolean()
    val disabled: Boolean get() = failures.get() >= MAX_FAILURES

    fun isActive(installed: Int): Boolean = installed > 0 && settingsLoaded && !disabled

    fun install(loader: ClassLoader): Int {
        val transaction = HookTransaction { error -> warn("フックのロールバックに失敗しました", error) }
        try {
            val owner = Class.forName(SERVICE, false, loader)
            val interceptor = createInterceptor(owner)
            val installed = mutableListOf<Method>()
            for (method in owner.declaredMethods) {
                if (method.name != "getContextualSearchIntent" || method.returnType != Intent::class.java) continue
                val handle = try {
                    xposed.hook(method).intercept(interceptor)
                } catch (error: Throwable) {
                    warn("起動 Intent のフック登録に失敗しました", error)
                    continue
                }
                transaction.addHook(handle)
                installed.add(method)
            }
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
            warn("かこって検索のフックを初期化できません", error)
            return 0
        }
    }

    internal fun createInterceptor(owner: Class<*>): Hooker {
        val fields = ServiceFields(owner)
        return Hooker { chain -> reloadGate.invoke(chain) { intercept(chain, fields) } }
    }

    private fun intercept(chain: Chain, fields: ServiceFields): Intent? {
        // 元の例外は補完失敗に含めず、そのまま呼び出し元へ渡す。
        val intent = chain.proceed() as? Intent ?: return null
        if (disabled) return intent
        val prefs = preferences
        if (prefs == null) {
            // 未取得時は初回通知を消費せず、問い合わせの集中時だけ再試行を抑える。
            if (retry.tryAcquire()) notifyInvocation()
            return intent
        }
        var notify = invoked.compareAndSet(false, true)
        try {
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
                    .onFailure { warn("補完ログを記録できません", it) }
            }
        } catch (error: Throwable) {
            val before = failures.getAndUpdate { if (it < MAX_FAILURES) it + 1 else it }
            if (before < MAX_FAILURES) warn("画面共有情報の補完に失敗しました", error)
            if (before == MAX_FAILURES - 1) {
                runCatching(onDisabled).onFailure { warn("停止を通知できません", it) }
            }
        } finally {
            // 初回がスキップされた場合は、初めて補完できたときにも報告の機会を設ける。
            if (notify) notifyInvocation()
        }
        return intent
    }

    private fun notifyInvocation() {
        runCatching(onFirstInvocation).onFailure { warn("起動を通知できません", it) }
    }

    private val getDisplayId by lazy {
        runCatching { Class.forName(CONFIG).getMethod("getDisplayId") }.getOrNull()
    }

    private fun displayId(args: List<*>): Int {
        val config = args.firstOrNull { it?.javaClass?.name == CONFIG } ?: return Display.DEFAULT_DISPLAY
        return runCatching {
            (getDisplayId?.invoke(config) as? Int)?.takeIf { it >= 0 }
        }.getOrNull() ?: Display.DEFAULT_DISPLAY
    }

    /** サービスのメンバーだけを保持し、ユーザーごとの UID は毎回解決する。 */
    private class ServiceFields(owner: Class<*>) {
        private val context = owner.field("mContext")
        private val internalManager = owner.field("mPackageManager")
        private val getUidAsUser = runCatching {
            PackageManager::class.java.getMethod("getPackageUidAsUser", String::class.java, Integer.TYPE)
        }.getOrNull()
        private val getInternalUid = runCatching {
            internalManager?.type?.getMethod("getPackageUid", String::class.java, java.lang.Long.TYPE, Integer.TYPE)
        }.getOrNull()

        fun uid(service: Any, name: String, userId: Int): Int? {
            val manager = runCatching { (context?.get(service) as? Context)?.packageManager }.getOrNull()
            if (manager != null) {
                runCatching {
                    getUidAsUser?.invoke(manager, name, userId) as? Int
                }.getOrNull()?.takeIf { it >= 0 }?.let { return it }
            }
            runCatching {
                val field = internalManager ?: return@runCatching null
                getInternalUid?.invoke(field.get(service), name, 0L, userId) as? Int
            }.getOrNull()?.takeIf { it >= 0 }?.let { return it }
            if (userId != 0) return null
            return runCatching { manager?.getPackageUid(name, 0) }.getOrNull()?.takeIf { it >= 0 }
        }
    }

    // 必須メソッドは解決失敗も保存する。サービス本体や権限判定結果は再利用しない。
    private val getService by lazy {
        runCatching { Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java) }
    }
    private val asInterface by lazy {
        runCatching { Class.forName("$MANAGER\$Stub").getMethod("asInterface", IBinder::class.java) }
    }
    private val createProjectionMethod by lazy {
        runCatching {
            val type = Class.forName(MANAGER)
            val parameters = arrayOf(Integer.TYPE, String::class.java, Integer.TYPE, java.lang.Boolean.TYPE)
            try {
                type.getMethod("createProjection", *parameters, Integer.TYPE)
            } catch (_: NoSuchMethodException) {
                type.getMethod("createProjection", *parameters)
            }
        }
    }
    private val setRecordingOverlay by lazy {
        runCatching {
            Class.forName("android.media.projection.IMediaProjection")
                .getMethod("setRecordingOverlay", java.lang.Boolean.TYPE)
        }.getOrNull()
    }

    private fun createProjection(uid: Int, name: String, displayId: Int): IBinder? {
        val service = getService.getOrThrow().invoke(null, "media_projection") as? IBinder ?: return null
        val manager = asInterface.getOrThrow().invoke(null, service) ?: return null
        val method = createProjectionMethod.getOrThrow()
        // 呼び出し自体が失敗した場合、別の形式で同じ要求を再実行しない。
        val projection = try {
            if (method.parameterCount == 5) {
                method.invoke(manager, uid, name, 0, false, displayId)
            } else {
                method.invoke(manager, uid, name, 0, false)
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
        try {
            setRecordingOverlay?.invoke(projection, true)
        } catch (_: Throwable) {
            // オーバーレイ非対応の端末でも作成済みの情報は返す。
        }
        return projection.asBinder()
    }

    // 実装クラスが異なる場合は別々に解決し、存在しないメンバーも記録する。
    private val outerFields = object : ClassValue<Field?>() {
        override fun computeValue(type: Class<*>) = type.field("this\$0")
    }
    private val serviceMembers = object : ClassValue<ProjectionMembers>() {
        override fun computeValue(type: Class<*>) = ProjectionMembers(type)
    }

    private class ProjectionMembers(owner: Class<*>) {
        val context = owner.field("mContext")
        val createInternal = runCatching {
            val parameters = arrayOf(
                Integer.TYPE, String::class.java, Integer.TYPE, java.lang.Boolean.TYPE, UserHandle::class.java,
            )
            val method = try {
                owner.getDeclaredMethod("createProjectionInternal", *parameters, Integer.TYPE)
            } catch (_: NoSuchMethodException) {
                owner.getDeclaredMethod("createProjectionInternal", *parameters)
            }
            method.apply { isAccessible = true }
        }
    }

    private fun createProjectionViaSystemSelf(
        binderService: IBinder,
        uid: Int,
        name: String,
        displayId: Int,
        originalError: SecurityException,
    ): Any? {
        val outer = outerFields.get(binderService.javaClass)?.get(binderService) ?: throw originalError
        val members = serviceMembers.get(outer.javaClass)
        val serviceContext = members.context?.get(outer) as? Context ?: throw originalError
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
        val method = members.createInternal.getOrThrow()
        return if (method.parameterCount == 6) {
            method.invoke(outer, uid, name, 0, false, targetUser, displayId)
        } else {
            method.invoke(outer, uid, name, 0, false, targetUser)
        }
    }

    private companion object {
        fun Class<*>.field(name: String): Field? = runCatching {
            getDeclaredField(name).apply { isAccessible = true }
        }.getOrNull()

        const val MAX_FAILURES = 5
        const val SERVICE = "com.android.server.contextualsearch.ContextualSearchManagerService"
        const val CONFIG = "android.app.contextualsearch.ContextualSearchConfig"
        const val ACTION = "android.app.contextualsearch.action.LAUNCH_CONTEXTUAL_SEARCH"
        const val MANAGER = "android.media.projection.IMediaProjectionManager"
        const val PERMISSION_MANAGE_MEDIA_PROJECTION = "android.permission.MANAGE_MEDIA_PROJECTION"
        const val PERMISSION_INTERACT_ACROSS_USERS_FULL = "android.permission.INTERACT_ACROSS_USERS_FULL"
    }
}
