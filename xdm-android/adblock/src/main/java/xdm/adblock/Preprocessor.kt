// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.adblock

/**
 * uBlock Origin's `!#if <condition>` / `!#else` / `!#endif` blocks: lines in a false branch are
 * dropped. Conditions name the environment (`env_mobile`, `env_firefox`, ...) combined with
 * `!`, `&&`, `||` and parentheses. This engine counts as uBO-compatible Chromium on mobile.
 *
 * `!#include` isn't handled here; whoever fetches a list splices included files in first.
 */
object Preprocessor {
    private val TRUE = setOf("env_chromium", "env_mobile", "ext_ublock", "cap_user_stylesheet")

    fun filter(lines: Sequence<String>): Sequence<String> = sequence {
        // One entry per open block: whether its current branch is active.
        val stack = ArrayList<Boolean>()
        for (line in lines) {
            val trimmed = line.trim()
            when {
                trimmed.startsWith("!#if ") || trimmed == "!#if" -> {
                    val parentActive = stack.lastOrNull() ?: true
                    stack += parentActive && evaluate(trimmed.removePrefix("!#if").trim())
                }
                trimmed == "!#else" -> if (stack.isNotEmpty()) {
                    val parentActive = if (stack.size > 1) stack[stack.size - 2] else true
                    stack[stack.size - 1] = parentActive && !stack.last()
                }
                trimmed == "!#endif" -> if (stack.isNotEmpty()) stack.removeAt(stack.size - 1)
                stack.isEmpty() || stack.last() -> yield(line)
            }
        }
    }

    internal fun evaluate(expression: String): Boolean = Parser(expression).run { val v = or(); v }

    private class Parser(private val s: String) {
        private var i = 0

        fun or(): Boolean {
            var v = and()
            while (skip("||")) v = and() || v
            return v
        }

        private fun and(): Boolean {
            var v = unary()
            while (skip("&&")) v = unary() && v
            return v
        }

        private fun unary(): Boolean {
            space()
            if (skip("!")) return !unary()
            if (skip("(")) {
                val v = or()
                skip(")")
                return v
            }
            val start = i
            while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_')) i++
            return s.substring(start, i) in TRUE
        }

        private fun skip(token: String): Boolean {
            space()
            if (!s.startsWith(token, i)) return false
            i += token.length
            return true
        }

        private fun space() {
            while (i < s.length && s[i] == ' ') i++
        }
    }
}
