// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.adblock

/** Scriptlet rules by site, with the exceptions that cancel them. `/regex/` sites are checked one by one. */
internal class ScriptletIndex(filters: List<ScriptletFilter>) {
    private val rules = HashMap<String, ArrayList<ScriptletFilter>>()
    private val regexRules = ArrayList<Pair<String, ScriptletFilter>>()
    private val exceptions = HashMap<String, ArrayList<ScriptletFilter>>()
    private val genericExceptions = ArrayList<ScriptletFilter>()

    init {
        for (f in filters) {
            val domains = f.includeDomains
            when {
                f.isException && domains == null -> genericExceptions += f
                f.isException -> domains!!.forEach { exceptions.getOrPut(it) { ArrayList(1) } += f }
                else -> domains!!.forEach { d ->
                    if (Domains.isRegex(d)) regexRules += d to f else rules.getOrPut(d) { ArrayList(1) } += f
                }
            }
        }
    }

    fun rules(host: String): List<ScriptletFilter> {
        if (rules.isEmpty() && regexRules.isEmpty()) return emptyList()
        val cancel = ArrayList<ScriptletFilter>(genericExceptions)
        forEachKey(host) { key -> exceptions[key]?.let { list -> list.filterTo(cancel) { !excluded(it, host) } } }
        // `site#@#+js()` (no arguments) switches every scriptlet off on the site.
        if (cancel.any { it.args.isEmpty() && it.includeDomains != null }) return emptyList()
        // One rule per distinct call; trusted if any list giving it is.
        val out = LinkedHashMap<List<String>, ScriptletFilter>()
        fun add(f: ScriptletFilter) {
            if (excluded(f, host) || cancel.any { it.args == f.args }) return
            val seen = out[f.args]
            if (seen == null || (!seen.trusted && f.trusted)) out[f.args] = f
        }
        forEachKey(host) { key -> rules[key]?.forEach(::add) }
        for ((domain, f) in regexRules) if (Domains.matches(host, domain)) add(f)
        return out.values.toList()
    }

    private fun excluded(filter: ScriptletFilter, host: String): Boolean =
        filter.excludeDomains?.any { Domains.matches(host, it) } == true

    private inline fun forEachKey(host: String, action: (String) -> Unit) {
        Domains.forEachSuffix(host, action)
        action(Domains.base(host).substringBefore('.') + ".*")
    }
}
