// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.adblock

/**
 * Element hiding rules by site. Generic rules (no domains) become one shared style sheet built
 * once; site rules are looked up by the page host and its parent domains.
 */
internal class CosmeticIndex(filters: List<CosmeticFilter>) {
    private val generic = LinkedHashSet<String>()
    private val genericScoped = ArrayList<CosmeticFilter>()
    private val specific = HashMap<String, ArrayList<CosmeticFilter>>()
    private val exceptions = HashMap<String, HashSet<String>>()

    init {
        val genericExceptions = HashSet<String>()
        for (f in filters) {
            if (f.isException) {
                val domains = f.includeDomains
                if (domains == null) genericExceptions += f.selector else domains.forEach { exceptions.getOrPut(it) { HashSet() } += f.selector }
                continue
            }
            val domains = f.includeDomains
            when {
                domains != null -> domains.forEach { specific.getOrPut(it) { ArrayList(2) } += f }
                f.excludeDomains != null -> genericScoped += f
                else -> generic += f.selector
            }
        }
        generic.removeAll(genericExceptions)
        genericScoped.removeAll { it.selector in genericExceptions }
    }

    private val genericCss: String by lazy { toCss(generic) }

    fun css(host: String, includeGeneric: Boolean): String {
        val excepted = HashSet<String>()
        forEachKey(host) { key -> exceptions[key]?.let { excepted.addAll(it) } }
        val selectors = LinkedHashSet<String>()
        forEachKey(host) { key ->
            specific[key]?.forEach { f -> if (f.selector !in excepted && !excluded(f, host)) selectors += f.selector }
        }
        val out = StringBuilder(toCss(selectors))
        if (includeGeneric) {
            // A site that cancels a generic rule gets its own copy of the generic sheet.
            if (excepted.any { it in generic }) out.append(toCss(generic.filter { it !in excepted })) else out.append(genericCss)
            out.append(toCss(genericScoped.filter { it.selector !in excepted && !excluded(it, host) }.map { it.selector }))
        }
        return out.toString()
    }

    private fun excluded(filter: CosmeticFilter, host: String): Boolean =
        filter.excludeDomains?.any { Domains.matches(host, it) } == true

    /** The host, its parent domains, and the "name.*" entity form of its registrable domain. */
    private inline fun forEachKey(host: String, action: (String) -> Unit) {
        Domains.forEachSuffix(host, action)
        val base = Domains.base(host)
        action(base.substringBefore('.') + ".*")
    }

    private companion object {
        /**
         * Rules grouped in `:is(...)`, whose selector list is forgiving: one selector this
         * WebView doesn't understand drops only itself, not the whole group.
         */
        fun toCss(selectors: Collection<String>): String {
            if (selectors.isEmpty()) return ""
            val css = StringBuilder()
            selectors.chunked(400).forEach { group ->
                css.append(":is(").append(group.joinToString(",")).append("){display:none!important}\n")
            }
            return css.toString()
        }
    }
}
