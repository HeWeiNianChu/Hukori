package com.hewei.hukori.runtime

import com.hewei.hukori.model.Language
import com.hewei.hukori.model.SourceDiagnostic
import org.mozilla.javascript.CompilerEnvirons
import org.mozilla.javascript.Context
import org.mozilla.javascript.ErrorReporter
import org.mozilla.javascript.EvaluatorException
import org.mozilla.javascript.Parser
import org.mozilla.javascript.RhinoException
import org.mvel2.CompileException
import org.mvel2.MVEL
import org.mvel2.ParserContext
import java.util.concurrent.TimeUnit

/** Parsing only. Never evaluate a script or bind a live Android/Hook object here. */
object ScriptDiagnostics {
    // Diagnostics preserve the exact UTF-8 digest; reuse the allocation-bounded hex encoder.
    fun fingerprint(source: String): String = scriptDigest(source)

    fun check(language: Language, source: String): List<SourceDiagnostic> {
        if (source.length > 32768) return listOf(SourceDiagnostic(1, 1, "单节点最多 32,768 个字符；草稿已保留"))
        return when (language) {
            Language.JS -> javascript(source)
            Language.MVEL -> try {
                // Compilation does not execute an expression. Disable class resolution in the
                // editor: imported application types and static members belong to the target.
                val parser = ParserContext().apply {
                    parserConfiguration.classLoader = object : ClassLoader(null) {
                        override fun loadClass(name: String, resolve: Boolean): Class<*> =
                            throw ClassNotFoundException("editor_target_type:$name")
                    }
                }
                MVEL.compileExpression(source, parser)
                emptyList()
            } catch (e: CompileException) {
                val message = e.message.orEmpty().substringBefore("[Near").trim()
                val unknown = sequenceOf(e as Throwable?).generateCauses().any {
                    it is ClassNotFoundException || it.message.orEmpty().contains("unable to resolve", true) ||
                        it.message.orEmpty().contains("could not resolve", true) || it.message.orEmpty().contains("class not found", true)
                }
                listOf(SourceDiagnostic(e.lineNumber.coerceAtLeast(1), e.column.coerceAtLeast(1),
                    if (unknown) "类型或成员将在目标运行环境中解析" else message, warning = unknown))
            } catch (e: Exception) {
                listOf(SourceDiagnostic(1, 1, "当前表达式需在目标环境中检查", warning = true))
            }
            Language.SHELL -> shell(source)
        }
    }

    private fun Sequence<Throwable?>.generateCauses() = flatMap { first -> generateSequence(first) { it.cause?.takeIf { cause -> cause !== it } }.take(8) }

    private fun javascript(source: String): List<SourceDiagnostic> {
        val errors = ArrayList<SourceDiagnostic>()
        val reporter = object : ErrorReporter {
            override fun warning(message: String, sourceName: String?, line: Int, lineSource: String?, offset: Int) {
                if (errors.size < 32) errors += SourceDiagnostic(line.coerceAtLeast(1), offset.coerceAtLeast(1), message, true)
            }
            override fun error(message: String, sourceName: String?, line: Int, lineSource: String?, offset: Int) {
                if (errors.size < 32) errors += SourceDiagnostic(line.coerceAtLeast(1), offset.coerceAtLeast(1), message)
            }
            override fun runtimeError(message: String, sourceName: String?, line: Int, lineSource: String?, offset: Int) =
                EvaluatorException(message, sourceName, line, lineSource, offset)
        }
        val environment = CompilerEnvirons().apply {
            languageVersion = Context.VERSION_ES6
            setRecoverFromErrors(true)
            errorReporter = reporter
        }
        try { Parser(environment, reporter).parse(source, "hukori.js", 1) }
        catch (e: EvaluatorException) { if (errors.isEmpty()) errors += runtime(e) ?: SourceDiagnostic(1, 1, e.message.orEmpty()) }
        return errors
    }

    private fun shell(source: String): List<SourceDiagnostic> {
        val command = if (java.io.File("/system/bin/sh").exists()) "/system/bin/sh" else "/bin/sh"
        val process = ProcessBuilder(command, "-n").redirectErrorStream(true).apply {
            environment().clear(); environment()["PATH"] = "/system/bin:/usr/bin:/bin"
        }.start()
        return try {
            process.outputStream.bufferedWriter().use { it.write(source); it.write("\n") }
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                listOf(SourceDiagnostic(1, 1, "语法检查超时", warning = true))
            } else {
                val message = process.inputStream.bufferedReader().use { it.readText().take(4096) }.trim()
                if (process.exitValue() == 0) emptyList() else {
                    val line = Regex("(?:line |: |\\[)(\\d+)").find(message)?.groupValues?.get(1)?.toIntOrNull() ?: 1
                    listOf(SourceDiagnostic(line, 1, message.ifBlank { "Shell 语法错误" }))
                }
            }
        } finally { process.destroy(); process.inputStream.close(); process.errorStream.close() }
    }

    fun runtime(error: Throwable): SourceDiagnostic? = when (error) {
        is RhinoException -> error.lineNumber().takeIf { it > 0 }?.let {
            SourceDiagnostic(it, error.columnNumber().coerceAtLeast(1), error.details().take(512))
        }
        is CompileException -> SourceDiagnostic(error.lineNumber.coerceAtLeast(1), error.column.coerceAtLeast(1), error.message.orEmpty().take(512))
        else -> null
    }
}
