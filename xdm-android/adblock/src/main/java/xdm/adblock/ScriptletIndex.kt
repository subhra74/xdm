// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.adblock

/** `nowoif` scriptlet rules by site, with the exceptions that cancel them. */
internal class ScriptletIndex(filters: List<ScriptletFilter>) {
    private val rules = HashMap<String, ArrayList<ScriptletFilter>>()
    private val exceptions = HashMap<String, ArrayList<ScriptletFilter>>()
    private val genericExceptions = ArrayList<ScriptletFilter>()

    init {
        for (f in filters) {
            val domains = f.includeDomains
            when {
                f.isException && domains == null -> genericExceptions += f
                f.isException -> domains!!.forEach { exceptions.getOrPut(it) { ArrayList(1) } += f }
                else -> domains!!.forEach { rules.getOrPut(it) { ArrayList(1) } += f }
            }
        }
    }

    fun rules(host: String): List<List<String>> {
        if (rules.isEmpty()) return emptyList()
        val cancel = ArrayList<ScriptletFilter>(genericExceptions)
        forEachKey(host) { key -> exceptions[key]?.let { list -> list.filterTo(cancel) { !excluded(it, host) } } }
        // `site#@#+js()` (no arguments) switches every scriptlet off on the site.
        if (cancel.any { it.args.isEmpty() && it.includeDomains != null }) return emptyList()
        val out = LinkedHashSet<List<String>>()
        forEachKey(host) { key ->
            rules[key]?.forEach { f -> if (!excluded(f, host) && cancel.none { it.args == f.args }) out += f.args }
        }
        return out.toList()
    }

    private fun excluded(filter: ScriptletFilter, host: String): Boolean =
        filter.excludeDomains?.any { Domains.matches(host, it) } == true

    private inline fun forEachKey(host: String, action: (String) -> Unit) {
        Domains.forEachSuffix(host, action)
        action(Domains.base(host).substringBefore('.') + ".*")
    }
}
