package net.ryuya_dev.ctslivetranslate.hook

import android.content.Context
import android.content.ContextWrapper
import io.github.libxposed.api.XposedInterface.HookHandle
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.lang.reflect.Proxy
import net.ryuya_dev.ctslivetranslate.config.TweaksConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
