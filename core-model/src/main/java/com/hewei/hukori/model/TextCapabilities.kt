package com.hewei.hukori.model

import com.github.promeg.pinyinhelper.Pinyin
import kotlinx.serialization.json.*
import java.util.Locale
import java.util.regex.Pattern

/** Text contracts. Android regex evaluation belongs to the owned isolated worker. */
object TextCapabilities {
    const val PROCESS = "text.process"
    const val REGEX_MATCH = "text.regex.match"
    const val REGEX_REPLACE = "text.regex.replace"
    const val REGEX_CONDITION = "text.regex.condition"
    const val MAX_INPUT_CHARS = 262_144
    const val MAX_PATTERN_CHARS = 4096
    const val MAX_OUTPUT_CHARS = 262_144
    val actions = setOf(PROCESS, REGEX_MATCH, REGEX_REPLACE)
    val conditions = setOf(REGEX_CONDITION)
    val providers = actions + conditions
    private fun text(key: String, label: String, default: String = "", multiline: Boolean = false) =
        ParameterField(key, label, defaultValue = JsonPrimitive(default), multiline = multiline)
    private fun choice(key: String, label: String, vararg values: String) =
        ParameterField(key, label, ParameterType.CHOICE, defaultValue = JsonPrimitive(values.first()), choices = values.toList())
    val definitions: List<CapabilityDefinition> by lazy {
        fun item(id: String, name: String, fields: List<ParameterField>, detail: String) = CapabilityDefinition(
            id = "builtin.$id", kind = if (id in conditions) CapabilityKind.CONDITION else CapabilityKind.ACTION,
            name = name, category = "文本", description = detail, keywords = listOf("文本", "字符串", "正则", "拼音", name),
            icon = "material:TextFields", parameters = fields, outputs = output(id), script = ScriptNode(provider = id), createdAt = 0)
        val input = text("text", "文本", multiline = true)
        val pattern = text("pattern", "正则表达式")
        val mode = choice("mode", "匹配方式", "CONTAINS", "FULL")
        listOf(
            item(PROCESS, "文本处理", listOf(input,
                ParameterField("trimSpace", "去除首尾空白", ParameterType.BOOLEAN, defaultValue = JsonPrimitive(false)),
                text("maxLength", "最大码点数 / 0 为不限", "0"),
                ParameterField("toPinyin", "转换为拼音", ParameterType.BOOLEAN, defaultValue = JsonPrimitive(false)),
                choice("case", "大小写转换", "NONE", "UPPER", "LOWER", "TITLE", "SENTENCE")),
                "依次去除首尾空白、按 Unicode 码点截断、转拼音、转换大小写。拼音小写无声调，汉字音节间以空格分隔；其他内容原样保留。"),
            item(REGEX_MATCH, "正则匹配", listOf(input, pattern, mode), "返回是否匹配及全部完整匹配项。支持标准正则与捕获组，错误和资源超限不会返回部分成功。"),
            item(REGEX_REPLACE, "正则替换", listOf(input, pattern, text("replacement", "替换文本", multiline = true)),
                "替换全部匹配项。支持 $0 / $1 等数字捕获组、\${name} 命名组及反斜线转义。"),
            item(REGEX_CONDITION, "文本正则匹配", listOf(input, pattern, mode), "只返回匹配与否；无效表达式或执行失败报告错误。"))
    }
    fun output(id: String) = when (id) {
        PROCESS, REGEX_REPLACE -> "result：String，处理后的完整文本"
        REGEX_MATCH -> "result：Map，matched（Boolean）、matches（全部完整匹配字符串）、count（数量）"
        REGEX_CONDITION -> "result：Boolean，表达式无效不视为不匹配"
        else -> error("未知文本能力")
    }
    fun parse(node: ScriptNode, deferred: Boolean = false, template: Boolean = false, validatePattern: Boolean = true): SystemControlPlan {
        val definition = definitions.single { it.script?.provider == node.provider }
        val raw = definition.parameters.associate { it.key to it.defaultValue } + node.configuration + node.boundParameters
        val values = definition.parameters.associate { field ->
            val v = raw.getValue(field.key)
            require(v is JsonPrimitive && v != JsonNull) { "${field.label}需要简单值" }
            field.key to v.content
        }
        fun dynamic(key: String) = deferred && mayReference(key, values.getValue(key))
        definition.parameters.forEach { field ->
            val value = values.getValue(field.key)
            require(value.length <= if (field.key == "pattern") MAX_PATTERN_CHARS else MAX_INPUT_CHARS) { "${field.label}超出长度上限" }
            if (field.type == ParameterType.CHOICE) require(value in field.choices) { "${field.label}无效" }
            if (field.type == ParameterType.BOOLEAN) require(value.toBooleanStrictOrNull() != null) { "${field.label}需要布尔值" }
        }
        if (node.provider == PROCESS && !dynamic("maxLength")) require(values.getValue("maxLength").toIntOrNull()?.let { it in 0..MAX_INPUT_CHARS } == true) { "最大码点数无效" }
        if (validatePattern && node.provider != PROCESS && !dynamic("pattern")) {
            val compiled = pattern(values.getValue("pattern"))
            if (node.provider == REGEX_REPLACE && !dynamic("replacement")) {
                // Parse replacement independently of matching; invalid syntax fails even with zero hits.
                replacement(values.getValue("replacement"), compiled.matcher("").groupCount()) { "" }
            }
        }
        return SystemControlPlan(node.provider, node.id, values)
    }
    fun resolve(node: ScriptNode, source: InputReferences.Source): SystemControlPlan {
        val definition = definitions.single { it.script?.provider == node.provider }
        val raw = definition.parameters.associate { it.key to it.defaultValue } + node.configuration + node.boundParameters
        val resolved = raw.mapValues { (key, value) ->
            if (key !in setOf("text", "pattern", "replacement", "maxLength") || value !is JsonPrimitive || !value.isString) value
            else JsonPrimitive(resolveField(key, value.content, source))
        }
        return parse(node.copy(configuration = resolved, boundParameters = emptyMap()), validatePattern = false)
    }
    private val replacementSyntax = Regex("""\$\{[A-Za-z][A-Za-z0-9]*\}""")
    private val patternSyntax = Regex("""\\Q.*?(?:\\E|$)|\\[pPxN]\{[^}]*\}|\{[0-9]+(?:,[0-9]*)?\}""", RegexOption.DOT_MATCHES_ALL)
    private fun syntax(key: String) = when(key) { "replacement" -> replacementSyntax; "pattern" -> patternSyntax; else -> null }
    fun mayReference(key: String, value: String): Boolean = InputReferences.mayDeferValidation(syntax(key)?.replace(value, "") ?: value)
    private fun resolveField(key: String, value: String, source: InputReferences.Source): String {
        val protected = syntax(key) ?: return InputReferences.render(InputReferences.resolve(value, source).value)
        val out = StringBuilder(); var end = 0
        // A named replacement group or regex property/count is grammar, even if a context
        // output happens to have the same name. References in the remaining spans still work.
        protected.findAll(value).forEach { hit ->
            out.append(InputReferences.render(InputReferences.resolve(value.substring(end, hit.range.first), source).value))
            out.append(hit.value); end = hit.range.last + 1
        }
        out.append(InputReferences.render(InputReferences.resolve(value.substring(end), source).value))
        return out.toString()
    }
    private fun pattern(value: String): Pattern = try { Pattern.compile(value) }
        catch (e: StackOverflowError) { throw IllegalArgumentException("正则表达式嵌套过深", e) }
    data class Compiled internal constructor(val plan: SystemControlPlan, val pattern: Pattern?)
    fun compile(plan: SystemControlPlan, cachedPattern: Pattern? = null): Compiled {
        val regex = if (plan.provider == PROCESS) null else cachedPattern?.also { require(it.pattern() == plan.text("pattern")) } ?: pattern(plan.text("pattern"))
        if (plan.provider == REGEX_REPLACE) replacement(plan.text("replacement"), requireNotNull(regex).matcher("").groupCount()) { "" }
        return Compiled(plan, regex)
    }
    fun withInput(compiled: Compiled, plan: SystemControlPlan): Compiled {
        require(compiled.plan.provider == plan.provider && compiled.plan.text("pattern") == plan.text("pattern"))
        if(plan.provider == REGEX_REPLACE) replacement(plan.text("replacement"), requireNotNull(compiled.pattern).matcher("").groupCount()) { "" }
        return Compiled(plan, compiled.pattern)
    }
    fun execute(compiled: Compiled, check: () -> Unit = {}): Any {
        check()
        val plan = compiled.plan
        val input = plan.text("text")
        require(input.length <= MAX_INPUT_CHARS) { "文本超出长度上限" }
        if (plan.provider == PROCESS) {
            var value = input.trim { it.isWhitespace() || Character.isSpaceChar(it) }.takeIf { plan.text("trimSpace").toBoolean() } ?: input
            val max = plan.text("maxLength", "0").toInt()
            if (max > 0 && value.codePointCount(0, value.length) > max) value = value.substring(0, value.offsetByCodePoints(0, max))
            if (plan.text("toPinyin").toBoolean()) value = pinyin(value, check)
            value = when (plan.text("case", "NONE")) {
                "UPPER" -> value.uppercase(Locale.ROOT)
                "LOWER" -> value.lowercase(Locale.ROOT)
                "TITLE" -> title(value, check)
                "SENTENCE" -> initial(value)
                else -> value
            }
            require(value.length <= MAX_OUTPUT_CHARS) { "处理结果超出长度上限" }
            check(); return value
        }
        val matcher = requireNotNull(compiled.pattern).matcher(input)
        if (plan.provider == REGEX_CONDITION) return (if (plan.text("mode") == "FULL") matcher.matches() else matcher.find()).also { check() }
        if (plan.provider == REGEX_MATCH) {
            val matches = ArrayList<String>()
            var length = 0L
            fun collect() {
                check(); val match = matcher.group(); length += match.length + 8L
                require(length <= MAX_OUTPUT_CHARS) { "完整匹配结果超出资源上限" }
                matches += match
            }
            if (plan.text("mode") == "FULL") { if (matcher.matches()) collect() }
            else while (matcher.find()) collect()
            return mapOf("matched" to matches.isNotEmpty(), "matches" to matches, "count" to matches.size)
        }
        val out = StringBuilder()
        var copied = 0
        while (matcher.find()) {
            check()
            append(out, input.substring(copied, matcher.start()))
            append(out, replacement(plan.text("replacement"), matcher.groupCount()) { key ->
                if (key.startsWith("{")) matcher.group(key.substring(1, key.length - 1)).orEmpty() else matcher.group(key.toInt()).orEmpty()
            })
            copied = matcher.end()
        }
        append(out, input.substring(copied)); check(); return out.toString()
    }
    private fun append(out: StringBuilder, value: String) {
        require(value.length <= MAX_OUTPUT_CHARS - out.length) { "处理结果超出长度上限" }; out.append(value)
    }
    private fun replacement(value: String, groups: Int, group: (String) -> String): String {
        val out = StringBuilder(); var i = 0
        while (i < value.length) when (value[i]) {
            '\\' -> { require(i + 1 < value.length) { "替换文本以反斜线结尾" }; append(out, value[++i].toString()); i++ }
            '$' -> {
                i++; require(i < value.length) { "替换文本缺少捕获组" }
                if (value[i] == '{') {
                    val end = value.indexOf('}', i + 1); require(end > i + 1) { "命名捕获组格式无效" }
                    val name = value.substring(i + 1, end)
                    require(name.matches(Regex("[A-Za-z][A-Za-z0-9]*"))) { "命名捕获组格式无效" }
                    append(out, group(value.substring(i, end + 1))); i = end + 1
                } else {
                    require(value[i] in '0'..'9') { "替换文本缺少捕获组编号" }
                    var number = value[i++].digitToInt(); require(number <= groups) { "捕获组不存在：$number" }
                    while (i < value.length && value[i] in '0'..'9' && number.toLong() * 10 + value[i].digitToInt() <= groups) number = number * 10 + value[i++].digitToInt()
                    append(out, group(number.toString()))
                }
            }
            else -> { append(out, value[i++].toString()) }
        }
        return out.toString()
    }
    private fun initial(value: String): String {
        if (value.isEmpty()) return value
        val end = Character.charCount(value.codePointAt(0))
        return value.substring(0, end).uppercase(Locale.ROOT) + value.substring(end)
    }
    private fun title(value: String, check: () -> Unit): String {
        val out = StringBuilder()
        var index = 0
        while (index < value.length) {
            val start = index
            val word = Character.isLetterOrDigit(value.codePointAt(index))
            do {
                check()
                index += Character.charCount(value.codePointAt(index))
            } while (index < value.length && Character.isLetterOrDigit(value.codePointAt(index)) == word)
            val part = value.substring(start, index)
            // The user selected non-letter/digit boundaries, not locale-dependent word breaks.
            // Lower a whole word so ROOT's contextual casing (e.g. final sigma) is preserved.
            append(out, if (word) initial(part.lowercase(Locale.ROOT)) else part)
        }
        return out.toString()
    }
    fun pinyin(value: String, check: () -> Unit = {}): String {
        val out = StringBuilder(); var previousHan = false; var i = 0
        while (i < value.length) {
            check(); val cp = value.codePointAt(i); val han = cp <= Char.MAX_VALUE.code && Pinyin.isChinese(cp.toChar())
            if (han) { if (previousHan) append(out, " "); append(out, Pinyin.toPinyin(cp.toChar()).lowercase(Locale.ROOT)) }
            else append(out, String(Character.toChars(cp)))
            previousHan = han; i += Character.charCount(cp)
        }
        return out.toString()
    }
    fun label(value: String) = when (value) { "NONE" -> "不转换"; "UPPER" -> "全部大写"; "LOWER" -> "全部小写"; "TITLE" -> "每词首字母大写"; "SENTENCE" -> "整段仅首字母大写"; "CONTAINS" -> "包含匹配"; "FULL" -> "全串匹配"; else -> value }
}
