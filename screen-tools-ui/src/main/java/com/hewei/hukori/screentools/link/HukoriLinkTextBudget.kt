package com.hewei.hukori.screentools.link

/** Bounds work inside java.util.regex, including backtracking, without another thread. */
internal class HukoriLinkTextBudget private constructor(
    private val text: String, private val start: Int, override val length: Int, private val budget: Budget,
) : CharSequence {
    constructor(text: String) : this(text, 0, text.length, Budget()) { require(text.length <= 65_536) }
    private class Budget { var reads = 0; val deadline = System.nanoTime() + 40_000_000L }
    override fun get(index: Int): Char {
        require(index in 0 until length)
        check(++budget.reads <= 262_144 && (budget.reads % 256 != 0 || System.nanoTime() < budget.deadline)) { "链接规则匹配超过预算，请简化表达式" }
        return text[start + index]
    }
    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
        require(startIndex in 0..endIndex && endIndex <= length)
        return HukoriLinkTextBudget(text, start + startIndex, endIndex - startIndex, budget)
    }
    override fun toString(): String = text.substring(start, start + length)
}
