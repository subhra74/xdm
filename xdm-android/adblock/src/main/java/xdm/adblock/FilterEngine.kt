// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.adblock

/**
 * Matches requests against a set of compiled filter lists ([CompiledList]) and builds element
 * hiding CSS and scriptlet rule sets for sites. [network], [hiding] and [scriptlets] switch each
 * kind of rule on or off; page switches (`$document`, `$elemhide`, ...) always apply.
 *
 * Immutable and thread-safe; switching lists or kinds means making a new engine, which is cheap
 * since the lists themselves stay mapped.
 */
class FilterEngine(
    val lists: List<CompiledList>,
    val network: Boolean = true,
    val hiding: Boolean = true,
    val scriptlets: Boolean = true,
) {
    private val pageExceptions: List<NetworkFilter> = lists.flatMap { it.pageFilters }

    /** The same lists with other kinds of rules switched on. */
    fun withKinds(network: Boolean, hiding: Boolean, scriptlets: Boolean) = FilterEngine(lists, network, hiding, scriptlets)

    /**
     * The stand-in resource named by a `$redirect` / `$redirect-rule` rule for [request], if any;
     * with [siteOnly], only from rules limited to named sites.
     */
    fun redirectFor(request: Request, siteOnly: Boolean = false): String? {
        if (!network) return null
        for (l in lists) l.findRedirect(request, siteOnly)?.let { return it.redirect }
        return null
    }

    /** The rule that blocks [request], or null if it may load. */
    fun shouldBlock(request: Request): NetworkFilter? {
        if (!network) return null
        for (l in lists) l.findImportant(request)?.let { return it }
        // Plain `||host^` rules come from host (DNS) lists: a listed host is blocked for every
        // request, whole pages and popups included.
        var blocked: NetworkFilter? = null
        for (l in lists) {
            val host = l.blockedHost(request) ?: continue
            blocked = hostFilter(host)
            break
        }
        if (blocked == null) {
            for (l in lists) {
                blocked = l.findBlock(request)
                if (blocked != null) break
            }
        }
        if (blocked == null) return null
        // `@@||host^` allows everything on the host, whichever rule blocked it.
        if (lists.any { it.allowsHost(request) }) return null
        if (lists.any { it.findAllow(request) != null }) return null
        return blocked
    }

    /**
     * Exceptions that switch features off for a whole page: a bit set of [PAGE_DISABLED]
     * (`$document`), [PAGE_NO_ELEMHIDE] and [PAGE_NO_GENERIC_ELEMHIDE].
     */
    fun pageSwitches(pageUrl: String): Int {
        if (pageExceptions.isEmpty()) return 0
        val page = Request(pageUrl, RequestType.DOCUMENT, pageUrl)
        var switches = 0
        for (filter in pageExceptions) {
            if (!filter.matches(page)) continue
            if (filter.flags and NetworkFilter.PAGE_DOCUMENT != 0) switches = switches or PAGE_DISABLED
            if (filter.flags and NetworkFilter.PAGE_ELEMHIDE != 0) switches = switches or PAGE_NO_ELEMHIDE
            if (filter.flags and NetworkFilter.PAGE_GENERICHIDE != 0) switches = switches or PAGE_NO_GENERIC_ELEMHIDE
        }
        return switches
    }

    /** Element hiding CSS written for a page on [host] (rules for every site aren't compiled). */
    fun elementHidingCss(host: String): String {
        if (!hiding) return ""
        val h = host.lowercase()
        val rules = lists.flatMap { it.hidingRules(h) }
        return if (rules.isEmpty()) "" else CosmeticIndex(rules).css(h, includeGeneric = false)
    }

    /** The scriptlets to run in a frame on [host]: each rule's args start with the scriptlet's name. */
    fun scriptletRules(host: String): List<ScriptletFilter> {
        if (!scriptlets) return emptyList()
        val h = host.lowercase()
        val rules = lists.flatMap { it.scriptletRules(h) }
        return if (rules.isEmpty()) emptyList() else ScriptletIndex(rules).rules(h)
    }

    val networkRuleCount: Int get() = lists.sumOf { it.networkRuleCount }
    val cosmeticRuleCount: Int get() = lists.sumOf { it.cosmeticRuleCount }

    /** Plain host rules are kept as hashes; this rebuilds one for the caller to report. */
    private fun hostFilter(host: String) =
        NetworkFilter("||$host^", "$host^", NetworkFilter.HOST_ANCHOR, RequestType.DEFAULT, null, null)

    /**
     * Compiles lists in memory into one engine (tests, tools). `$badfilter` rules in any of the
     * lists cancel rules in all of them, as when the built-in lists are compiled together.
     */
    class Builder {
        private val parts = ArrayList<ListCompiler>()

        /** Adds a list; [scriptletsOnly] keeps just its scriptlet rules, [trusted] lets them use `trusted-*` scriptlets. */
        fun addList(lines: Sequence<String>, scriptletsOnly: Boolean = false, trusted: Boolean = false): Builder {
            parts += ListCompiler(trusted).add(lines, scriptletsOnly)
            return this
        }

        fun build(): FilterEngine {
            val cancelled = parts.flatMapTo(HashSet()) { it.badFilters }
            return FilterEngine(parts.map { it.build(cancelled = cancelled) })
        }
    }

    companion object {
        const val PAGE_DISABLED = 1
        const val PAGE_NO_ELEMHIDE = 2
        const val PAGE_NO_GENERIC_ELEMHIDE = 4
    }
}
