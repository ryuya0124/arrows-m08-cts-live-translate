package net.ryuya_dev.ctslivetranslate.hook

import android.content.SharedPreferences
import android.content.pm.FeatureInfo
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import net.ryuya_dev.ctslivetranslate.config.TweaksConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ApplicationPackageManagerFeatureHookTest {
    private inline fun <reified T> proxy(handler: InvocationHandler): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java), handler) as T

    private var retries = 0
    private var calls = 0
    private val hook = ApplicationPackageManagerFeatureHook(
        xposed = proxy<XposedInterface> { _, method, _ -> error("想定外の呼び出し: ${method.name}") },
        preferences = null,
        onSettingsMissing = { retries++ },
        onDisabled = { error("フックの誤停止") },
    )

    private fun preferences(enabled: Boolean): SharedPreferences = proxy { _, method, _ ->
        check(method.name == "getBoolean")
        enabled
    }

    private fun chain(original: Any, vararg arguments: Any): Chain = proxy { _, method, _ ->
        when (method.name) {
            "getArgs" -> arguments.toList()
            "proceed" -> {
                calls++
                original
            }
            else -> error("想定外の呼び出し: ${method.name}")
        }
    }

    @Test
    fun missingPreferencesUseNativeResultsUntilRecovery() {
        val query = chain(false, TweaksConfig.FEATURE_LIVE_TRANSLATE)
        val original = emptyArray<FeatureInfo>()
        assertEquals(false, hook.hasSystemFeature(query))
        assertSame(original, hook.availableFeatures(chain(original)))
        assertEquals(1, retries)
        hook.preferences = preferences(false)
        assertEquals(false, hook.hasSystemFeature(query))
        hook.preferences = preferences(true)
        assertEquals(true, hook.hasSystemFeature(query))
        assertEquals(3, calls)
    }

    @Test
    fun positiveVersionRequirementsPreserveBothNativeResults() {
        hook.preferences = preferences(true)
        for (name in listOf(TweaksConfig.FEATURE_LIVE_TRANSLATE, TweaksConfig.FEATURE_CONTEXTUAL_SEARCH)) {
            assertEquals(false, hook.hasSystemFeature(chain(false, name, 1)))
            assertEquals(true, hook.hasSystemFeature(chain(true, name, 2)))
            assertEquals(true, hook.hasSystemFeature(chain(false, name, 0)))
        }
        assertEquals(4, calls)
    }

    @Test
    fun existingFeaturesKeepTheSameArrayAndOnlyMissingFeaturesAreAppended() {
        hook.preferences = preferences(true)
        val live = FeatureInfo().apply { name = TweaksConfig.FEATURE_LIVE_TRANSLATE }
        val search = FeatureInfo().apply { name = TweaksConfig.FEATURE_CONTEXTUAL_SEARCH }
        val complete = arrayOf(search, live)
        assertSame(complete, hook.availableFeatures(chain(complete)))
        val added = hook.availableFeatures(chain(arrayOf(live))) as Array<*>
        assertEquals(2, added.size)
        assertSame(live, added[0])
        assertEquals(search.name, (added[1] as FeatureInfo).name)
        val both = hook.availableFeatures(chain(emptyArray<FeatureInfo>())) as Array<*>
        assertEquals(listOf(live.name, search.name), both.map { (it as FeatureInfo).name })
        assertEquals(3, calls)
    }
}
