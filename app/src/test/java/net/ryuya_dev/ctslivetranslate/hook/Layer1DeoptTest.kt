package net.ryuya_dev.ctslivetranslate.hook

import dev.ryuya.xposedkit.InlineDeoptimizer
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Test

class Layer1DeoptTest {
    private abstract class Target {
        fun caller() = helper()
        private fun helper() = Unit
        abstract fun abstractMethod()
        external fun nativeMethod()
    }

    private fun mockXposed(deoptimize: (Executable) -> Boolean): XposedInterface {
        val api = XposedInterface::class.java
        return Proxy.newProxyInstance(api.classLoader, arrayOf(api)) { _, method, args ->
            check(method.name == "deoptimize") { "想定外の呼び出し: ${method.name}" }
            deoptimize(args.single() as Executable)
        } as XposedInterface
    }

    @Test
    fun deoptimizeClassesVisitsOnlyConcreteMembersOnce() {
        val owner = Target::class.java
        val expected = setOf(
            owner.getDeclaredConstructor(),
            owner.getDeclaredMethod("caller"),
            owner.getDeclaredMethod("helper"),
        )
        val calls = mutableListOf<Executable>()
        val count = InlineDeoptimizer.deoptimizeClasses(mockXposed { calls.add(it) }, owner, owner)

        assertEquals(expected, calls.toSet())
        assertEquals(expected.size, calls.size)
        assertEquals(expected.size, count)
    }

    @Test
    fun deoptimizeExecutablesReportsFailureAndContinuesWithoutRetries() {
        val owner = Target::class.java
        val failed = owner.getDeclaredMethod("caller")
        val skipped = owner.getDeclaredConstructor()
        val succeeded = owner.getDeclaredMethod("helper")
        val failure = IllegalStateException("最適化解除に失敗しました")
        val calls = mutableListOf<Executable>()
        val errors = mutableListOf<Pair<Executable, Throwable>>()
        val xposed = mockXposed { member ->
            calls.add(member)
            if (member == failed) throw failure
            member != skipped
        }

        val count = InlineDeoptimizer.deoptimizeExecutables(
            xposed,
            listOf(failed, failed, skipped, succeeded, succeeded),
            onError = { member, error -> errors.add(member to error) },
        )

        assertEquals(listOf(failed, skipped, succeeded), calls)
        assertEquals(listOf(failed to failure), errors)
        assertEquals(1, count)
    }
}
