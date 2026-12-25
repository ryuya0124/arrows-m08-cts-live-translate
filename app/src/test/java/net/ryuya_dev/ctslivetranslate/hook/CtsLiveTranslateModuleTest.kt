package net.ryuya_dev.ctslivetranslate.hook

import android.content.Context
import android.content.ContextWrapper
import io.github.libxposed.api.XposedInterface.HookHandle
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.lang.reflect.Proxy
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import net.ryuya_dev.ctslivetranslate.config.TweaksConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CtsLiveTranslateModuleTest {
    private object FakeActivityThread {
        val context = ContextWrapper(null)

        @JvmStatic fun currentActivityThread() = this
        fun getSystemContext(): Context = context
    }

    private object MissingThread {
        @JvmStatic fun currentActivityThread(): MissingThread? = null
        fun getSystemContext(): Context = FakeActivityThread.context
    }

    private object MissingSystemContext {
        @JvmStatic fun currentActivityThread() = this
    }

    @Test
    fun resolvesContextFromCurrentActivityThreadInstance() {
        assertSame(
            FakeActivityThread.context,
            CtsLiveTranslateModule.resolveSystemContext(FakeActivityThread::class.java),
        )
    }

    @Test
    fun nullActivityThreadReturnsNull() {
        assertNull(CtsLiveTranslateModule.resolveSystemContext(MissingThread::class.java))
    }

    @Test
    fun missingMethodsReturnNull() {
        assertNull(CtsLiveTranslateModule.resolveSystemContext(Any::class.java))
        assertNull(CtsLiveTranslateModule.resolveSystemContext(MissingSystemContext::class.java))
    }

    @Test
    fun secondaryPackageStopsBeforeProcessAndApplicationLookups() {
        val calls = mutableListOf<String>()
        val param = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(PackageReadyParam::class.java)) {
            _, method, _ ->
            calls.add(method.name)
            when (method.name) {
                "getPackageName" -> TweaksConfig.TARGET_PACKAGE
                "isFirstPackage" -> false
                else -> error("想定外の呼び出し: ${method.name}")
            }
        } as PackageReadyParam

        CtsLiveTranslateModule().onPackageReady(param)
        assertEquals(listOf("getPackageName", "isFirstPackage"), calls)
    }

    @Test
    fun rejectedRetirementSavesTheHostAgainForTheNextRequest() {
        val module = CtsLiveTranslateModule()
        val host = listOf(javaClass.classLoader, TweaksConfig.SYSTEM_SERVER_PACKAGE, "", "", true)
        val restored = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(HotReloadedParam::class.java)) {
            _, method, _ ->
            when (method.name) {
                "getOldHookHandles" -> emptyList<HookHandle>()
                "getSavedInstanceState" -> host
                "isSystemServer" -> true
                "getProcessName" -> "system_server"
                else -> error("想定外の呼び出し: ${method.name}")
            }
        } as HotReloadedParam
        module.onHotReloaded(restored)

        val states = mutableListOf<Any>()
        fun request() = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(HotReloadingParam::class.java)) {
            _, method, args ->
            check(method.name == "setSavedInstanceState")
            states.add(args.single())
            null
        } as HotReloadingParam

        // 自分自身の終了は待てないため最初の要求を拒否し、次の要求で終了を確認する。
        val worker = module.javaClass.getDeclaredField("worker").apply { isAccessible = true }.get(module) as ModuleWorker
        val first = FutureTask { module.onHotReloading(request()) }
        worker.schedule(0) { first.run() }
        assertFalse(first.get(5, TimeUnit.SECONDS))
        assertTrue(module.onHotReloading(request()))
        assertEquals(listOf(host, host), states)
    }

    @Test
    fun oldHooksAreReleasedOnInvalidStateAndRestoreFailure() {
        val module = CtsLiveTranslateModule()
        var releases = 0
        val handle = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(HookHandle::class.java)) {
            _, method, _ ->
            check(method.name == "unhook")
            releases++
            null
        } as HookHandle
        for (fail in listOf(false, true)) {
            val param = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(HotReloadedParam::class.java)) {
                _, method, _ ->
                when (method.name) {
                    "getOldHookHandles" -> listOf(handle)
                    "getSavedInstanceState" -> if (fail) error("復元失敗") else emptyList<Any>()
                    else -> error("想定外の呼び出し: ${method.name}")
                }
            } as HotReloadedParam
            module.onHotReloaded(param)
            assertEquals(if (fail) 2 else 1, releases)
        }
    }
}
