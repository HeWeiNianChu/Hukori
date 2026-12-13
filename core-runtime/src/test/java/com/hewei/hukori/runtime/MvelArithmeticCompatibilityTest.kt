package com.hewei.hukori.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Test
import org.mvel2.DataTypes
import org.mvel2.math.MathProcessor
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.math.BigDecimal
import java.math.BigInteger
import java.net.URLClassLoader
import java.util.Random

/** Compare values, result types and failures against the unmodified pinned binary. */
class MvelArithmeticCompatibilityTest {
    private data class Outcome(val type: String?, val value: Any?, val failure: String? = null)
    private fun outcome(call: () -> Any?): Outcome = try {
        val value = call()
        Outcome(value?.javaClass?.name, value)
    } catch (failure: Throwable) {
        val cause = if (failure is InvocationTargetException) failure.targetException else failure
        // JVM module/loader identities necessarily differ for the isolated oracle.
        val message = if (cause is ClassCastException) cause.message?.substringBefore(" (") else cause.message
        Outcome(null, null, cause.javaClass.name + ":" + message)
    }
    private fun compare(cases: (check: (Int, Any?, Int, Int, Any?) -> Unit) -> Unit) {
        val jar = File(requireNotNull(System.getProperty("hukori.mvel.reference")))
        URLClassLoader(arrayOf(jar.toURI().toURL()), null).use { loader ->
            val original = loader.loadClass("org.mvel2.math.MathProcessor")
            assertNotSame(MathProcessor::class.java, original)
            val method = original.getMethod("doOperations", Int::class.javaPrimitiveType, Any::class.java,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Any::class.java)
            var checked = 0
            cases { leftType, left, operation, rightType, right ->
                assertEquals("types=$leftType/$rightType values=$left/$right operation=$operation",
                    outcome { method.invoke(null, leftType, left, operation, rightType, right) },
                    outcome { MathProcessor.doOperations(leftType, left, operation, rightType, right) })
                checked++
            }
            println("MVEL_ARITHMETIC_REFERENCE comparisons=$checked jar=${jar.name}")
        }
    }
    @Test fun integerBoundariesAndExplicitTypePairsMatchUpstream() = compare { check ->
        val values = listOf(Int.MIN_VALUE, Int.MIN_VALUE + 1, -65536, -129, -1, 0, 1, 127, 65536,
            Int.MAX_VALUE - 1, Int.MAX_VALUE)
        val types = listOf(DataTypes.OBJECT, DataTypes.NULL, DataTypes.INTEGER, DataTypes.W_INTEGER)
        for (left in values) for (right in values) for (a in types) for (b in types)
            for (op in 0..19) check(a, left, op, b, right)
    }
    @Test fun randomizedIntegerArithmeticMatchesUpstream() = compare { check ->
        val random = Random(20261121)
        repeat(2000) {
            val left = random.nextInt(); val right = random.nextInt()
            for (a in listOf(DataTypes.INTEGER, DataTypes.W_INTEGER))
                for (b in listOf(DataTypes.INTEGER, DataTypes.W_INTEGER))
                    for (op in 0..19) check(a, left, op, b, right)
        }
    }
    @Test fun otherValuesAndTypeHintsKeepOriginalBehavior() = compare { check ->
        val values: List<Any?> = listOf(null, -1, 0, 1, 2L, 1.25, -0.0, Double.NaN,
            1.5f, 2.toShort(), 3.toByte(), '4', "5", "text", true, false,
            BigInteger.valueOf(6), BigDecimal("2.50"), listOf(1, 2))
        for (left in values) for (right in values) for (op in 0..19) {
            // Large/negative arbitrary-precision powers are unrelated to this guard.
            if (op == org.mvel2.Operator.POWER && (left is BigDecimal || left is BigInteger)) continue
            check(DataTypes.OBJECT, left, op, DataTypes.OBJECT, right)
            check(DataTypes.INTEGER, left, op, DataTypes.W_INTEGER, right)
        }
    }
    @Test fun inferredTypeOverloadsMatchUpstream() {
        val jar = File(requireNotNull(System.getProperty("hukori.mvel.reference")))
        URLClassLoader(arrayOf(jar.toURI().toURL()), null).use { loader ->
            val original = loader.loadClass("org.mvel2.math.MathProcessor")
            val three = original.getMethod("doOperations", Any::class.java, Int::class.javaPrimitiveType, Any::class.java)
            val four = original.getMethod("doOperations", Any::class.java, Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Any::class.java)
            val values: List<Any?> = listOf(null, Int.MIN_VALUE, Int.MIN_VALUE + 1, -65536, -129, -1, 0,
                1, 127, 65536, Int.MAX_VALUE - 1, Int.MAX_VALUE, 2L, 1.25, -0.0, Double.NaN,
                1.5f, 2.toShort(), 3.toByte(), '4', "5", "text", true, false,
                BigInteger.valueOf(6), BigDecimal("2.50"), listOf(1, 2))
            var checked = 0
            for (left in values) for (right in values) for (op in 0..19) {
                if (op == org.mvel2.Operator.POWER && (left is BigDecimal || left is BigInteger)) continue
                assertEquals("inferred values=$left/$right operation=$op",
                    outcome { three.invoke(null, left, op, right) },
                    outcome { MathProcessor.doOperations(left, op, right) })
                checked++
                for (type in listOf(DataTypes.OBJECT, DataTypes.NULL, DataTypes.INTEGER, DataTypes.W_INTEGER)) {
                    assertEquals("right type=$type values=$left/$right operation=$op",
                        outcome { four.invoke(null, left, op, type, right) },
                        outcome { MathProcessor.doOperations(left, op, type, right) })
                    checked++
                }
            }
            println("MVEL_ARITHMETIC_OVERLOAD_REFERENCE comparisons=$checked jar=${jar.name}")
        }
    }

}
