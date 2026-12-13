package com.hewei.hukori.ui.editor

import android.content.Context
import android.os.Bundle
import com.hewei.hukori.model.Language as ScriptLanguage
import io.github.rosemoe.sora.lang.Language
import io.github.rosemoe.sora.lang.completion.*
import io.github.rosemoe.sora.lang.completion.snippet.parser.CodeSnippetParser
import io.github.rosemoe.sora.langs.textmate.TextMateLanguage
import io.github.rosemoe.sora.langs.textmate.TextMateColorScheme
import io.github.rosemoe.sora.langs.textmate.registry.*
import io.github.rosemoe.sora.langs.textmate.registry.model.ThemeModel
import io.github.rosemoe.sora.langs.textmate.registry.model.DefaultGrammarDefinition
import io.github.rosemoe.sora.langs.textmate.registry.provider.AssetsFileResolver
import io.github.rosemoe.sora.text.CharPosition
import io.github.rosemoe.sora.text.ContentReference
import io.github.rosemoe.sora.widget.CodeEditor
import org.eclipse.tm4e.core.registry.IGrammarSource
import org.eclipse.tm4e.core.registry.IThemeSource

/** Registry data is loaded once on IO; analyzers, completion and editor views are never shared. */
object SoraLanguages {
    @Volatile private var ready = false
    @Synchronized fun preload(context: Context) {
        if (ready) return
        FileProviderRegistry.getInstance().addFileProvider(AssetsFileResolver(context.applicationContext.assets))
        val themes = ThemeRegistry.getInstance()
        for (name in listOf("light", "dark")) context.assets.open("editor/$name.json").use {
            // Sora's demo marks dark TextMate themes explicitly; parsing a dark JSON palette
            // does not set this flag, which also drives the editor's remaining native defaults.
            themes.loadTheme(ThemeModel(IThemeSource.fromInputStream(it, "$name.json", null)).apply {
                isDark = name == "dark"
            }, false)
        }
        for (language in ScriptLanguage.entries) {
            val name = language.name.lowercase()
            context.assets.open("editor/$name.json").use {
                GrammarRegistry.getInstance().loadGrammar(DefaultGrammarDefinition.withLanguageConfiguration(
                    IGrammarSource.fromInputStream(it, "$name.json", null), "editor/$name-configuration.json", name, "source.hukori.$name"))
            }
        }
        ready = true
    }

    fun theme(editor: CodeEditor, dark: Boolean) {
        ThemeRegistry.getInstance().setTheme(if (dark) "Hukori dark" else "Hukori light")
        editor.colorScheme = TextMateColorScheme.create(ThemeRegistry.getInstance())
    }

    fun create(language: ScriptLanguage, hook: Boolean, words: List<String>, prefs: EditorPreferences): Language {
        check(ready)
        val delegate = TextMateLanguage.create("source.hukori.${language.name.lowercase()}", true).apply {
            setTabSize(prefs.tabWidth); useTab(prefs.useTabs)
            setCompleterKeywords((keywords.getValue(language).split(' ') + words).distinct().toTypedArray())
        }
        val completions = if (language == ScriptLanguage.SHELL) emptyList() else if (hook) hookMembers else scriptMembers
        return HukoriLanguage(delegate, completions, snippets(language, hook))
    }

    private val keywords = mapOf(
        ScriptLanguage.JS to "var let const function return if else for while do break continue switch case default new try catch finally throw typeof instanceof in of true false null undefined this importClass importPackage Packages context hook hukori shortx console jsRet mvelRet shellOut shellErr shellCode",
        ScriptLanguage.MVEL to "var def return if else for foreach while do until break continue new import in is contains matches with true false null empty context hook hukori shortx console",
        ScriptLanguage.SHELL to "if then elif else fi for while until do done case in esac function export local readonly unset read printf echo cd pwd test command return exit break continue"
    )
    private val dictionaryMembers = listOf("asDictionaryObject") + listOf("get","set","size","clear").flatMap{verb->listOf("${verb}GlobalDictionary","${verb}CommandDictionary")} + listOf("get","set","remove","compare").flatMap{verb->listOf("${verb}GlobalDictionaryValue","${verb}CommandDictionaryValue")} + listOf("hasGlobalDictionaryKey","hasCommandDictionaryKey","isGlobalDictionaryValueSet","isCommandDictionaryValueSet","listGlobalDictionaryKeys","listCommandDictionaryKeys","setGlobalDictionaryObject","setCommandDictionaryObject","borrowGlobalDictionaryObject","borrowCommandDictionaryObject")
    private val variableMembers = (dictionaryMembers + listOf("readGlobalVar", "writeGlobalVar", "writeGlobalVarWithOp", "getGlobalVar", "getCommandParam", "createGlobalVar", "createCommandParam",
        "setGlobalVar", "setCommandParam", "setGlobalObject", "setCommandObject", "borrowGlobalObject", "borrowCommandObject", "hasGlobalVar", "hasCommandParam",
        "isGlobalVarSet", "isCommandParamSet", "clearGlobalVar", "clearCommandParam", "deleteGlobalVar", "deleteCommandParam", "listGlobalVarNames", "listCommandParamNames",
        "describeGlobalVar", "describeCommandParam", "compareGlobalVar", "compareCommandParam", "updateGlobalVar", "updateCommandParam", "flushVariables", "callObjectMethod", "callFunction")).map { "hukori.$it" }
    private val scriptMembers = variableMembers + listOf(
        "console.log", "console.info", "console.warn", "console.error", "console.println", "console.group", "console.groupEnd",
        "console.time", "console.timeEnd", "console.count", "console.countReset", "hukori.log", "hukori.isCancelled", "hukori.checkCancelled",
        "hukori.getSql", "shortx.getSql", "getSql", "open", "query", "scalar", "execute", "batch", "stream", "exportQuery", "backup", "convert", "rekey", "int64", "toJson",
        "shortx.readGlobalVar", "shortx.writeGlobalVar", "shortx.writeGlobalVarWithOp", "shortx.getShortXDir",
        "shortx.queryDAIdByTitle", "shortx.queryDAIdByTitleAndDescription", "shortx.queryRuleIdByTitle",
        "shortx.queryRuleIdByTitleAndDescription", "shortx.executeDAById", "shortx.enableDisableRuleById",
        "hook.args", "hook.result", "hook.throwable", "hook.method", "hook.phase", "hook.packageName", "hook.processName")
    private val hookMembers = variableMembers + listOf("param.args", "param.result", "param.throwable", "param.thisObject", "param.method", "param.isBefore",
        "param.setResult", "param.setThrowable", "param.returnAndSkip", "param.throwAndSkip", "param.getMethodOrNull",
        "helper.getCurrentApplication", "helper.getCurrentApplicationInfo", "helper.getCurrentPackageName", "helper.getCurrentProcessName")

    fun snippets(language: ScriptLanguage, hook: Boolean): List<Pair<String, String>> = if (hook) listOf(
        "返回并跳过" to "param.returnAndSkip(\${1:value});\n\$0",
        "修改结果" to "param.setResult(\${1:value});\n\$0",
        "读取参数" to "param.args[\${1:0}]\$0")
    else when (language) {
        ScriptLanguage.JS -> listOf(
            "if" to "if (\${1:condition}) {\n    \$0\n}",
            "for" to "for (var \${1:i} = 0; \${1:i} < \${2:count}; \${1:i}++) {\n    \$0\n}",
            "function" to "function \${1:name}(\${2:args}) {\n    \$0\n}",
            "try" to "try {\n    \${1}\n} catch (e) {\n    console.error(e);\n    \$0\n}",
            "日志" to "console.log(\${1:value});\$0")
        ScriptLanguage.MVEL -> listOf("if" to "if (\${1:condition}) {\n    \$0\n}",
            "foreach" to "foreach (\${1:item} : \${2:items}) {\n    \$0\n}")
        ScriptLanguage.SHELL -> listOf("if" to "if [ \${1:condition} ]; then\n    \$0\nfi",
            "for" to "for \${1:item} in \${2:items}; do\n    \$0\ndone",
            "printf" to "printf '%s\\n' \"\${1:value}\"\$0")
    }
}

private class HukoriLanguage(
    private val delegate: TextMateLanguage, private val members: List<String>, snippets: List<Pair<String, String>>,
) : Language by delegate {
    private val templates = snippets.map { (label, source) -> label to CodeSnippetParser.parse(source) }
    override fun requireAutoComplete(content: ContentReference, position: CharPosition, publisher: CompletionPublisher, extraArguments: Bundle) {
        val prefix = CompletionHelper.computePrefix(content, position) { ch -> Character.isJavaIdentifierPart(ch) || ch == '.' }
        if (prefix.isNotEmpty()) {
            members.filter { it.startsWith(prefix, true) }.take(40).forEach {
                publisher.addItem(SimpleCompletionItem(it, "应弦运行环境", prefix.length, it))
            }
            templates.filter { it.first.startsWith(prefix, true) }.forEach { (label, template) ->
                publisher.addItem(SimpleSnippetCompletionItem(label, "代码片段", SnippetDescription(prefix.length, template.clone())))
            }
        }
        delegate.requireAutoComplete(content, position, publisher, extraArguments)
    }
}
