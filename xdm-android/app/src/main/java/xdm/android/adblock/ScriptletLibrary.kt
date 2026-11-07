// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.android.adblock

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import xdm.adblock.FilterParser
import xdm.adblock.ScriptletFilter
import xdm.adblock.ScriptletTable
import xdm.adblock.ScriptletTable.UboEntry
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * The scriptlet code that filter rules switch on, taken from upstream as-is (GPL-3.0) and
 * compiled at build time into `assets/adblock/scriptlets.xsl` ([ScriptletTable]), which is
 * memory-mapped: a function's code is read only when a page needs it.
 *
 * - uBlock Origin's built-in scriptlets (exported from uBO's source by
 *   tools/export-ubo-scriptlets.mjs): each a function plus the helper functions it depends on,
 *   called with the rule's arguments;
 * - AdGuard Scriptlets' corelibs build: self-contained `function(source, args)`.
 *
 * A uBO-syntax rule resolves against uBO's library first, then against uBO's stand-in resources
 * that lists also run as scriptlets ([Shims]), then AdGuard's `ubo-` aliases. AdGuard-syntax rules
 * use AdGuard's library. `trusted-*` scriptlets run only for rules from trusted lists.
 */
class ScriptletLibrary(private val context: Context) {
    private val table: ScriptletTable? = try {
        ScriptletTable(MappedAssets.map(context, "adblock/scriptlets.xsl"))
    } catch (e: IOException) {
        Log.e("XDM.adblock", "Couldn't load the scriptlet table", e)
        null
    }

    private val adguardVersion get() = table?.adguardVersion.orEmpty()

    // Decoded code of the scriptlets pages have used, so the same sites don't decode it again.
    private val uboCache = ConcurrentHashMap<String, UboEntry>()
    private val adguardCache = ConcurrentHashMap<String, String>()

    private fun ubo(name: String): UboEntry? = uboCache[name] ?: table?.ubo(name)?.also { uboCache[name] = it }

    private fun adguard(name: String): String? = adguardCache[name] ?: table?.adguard(name)?.also { adguardCache[name] = it }

    /** The script running [rules] in a frame, or "" when none of them resolve. */
    fun build(rules: List<ScriptletFilter>): String {
        val functions = LinkedHashMap<String, String>()
        val calls = StringBuilder()
        var resolved = 0
        for (rule in rules) {
            val name = rule.args.firstOrNull() ?: continue
            val args = rule.args.drop(1)
            if (name.startsWith(FilterParser.ADGUARD)) {
                if (addAdGuard(name.removePrefix(FilterParser.ADGUARD), args, rule.trusted, calls)) resolved++
                continue
            }
            val entry = uboEntry(name)
            if (entry != null) {
                if (entry.requiresTrust && !rule.trusted) continue
                collect(entry, functions)
                calls.append("try{").append(entry.fnName).append('(').append(jsArgs(args)).append(");}catch(e){}\n")
                resolved++
                continue
            }
            // uBO's stand-in resources that lists run as scriptlets (nobab, nofab, noeval, ...).
            val file = Shims.resourceFile("$name.js") ?: Shims.resourceFile(name)
            if (file != null && file.endsWith(".js")) {
                val code = resource(file)
                if (code.isNotEmpty()) {
                    calls.append("try{").append(code).append("\n}catch(e){}\n")
                    resolved++
                    continue
                }
            }
            if (addAdGuard("ubo-$name.js", args, rule.trusted, calls) || addAdGuard(name, args, rule.trusted, calls)) resolved++
        }
        if (resolved == 0) return ""
        val out = StringBuilder("(function(){\nconst scriptletGlobals = {};\n")
        functions.values.forEach { out.append(it).append('\n') }
        out.append(calls).append("})();")
        return out.toString()
    }

    private fun uboEntry(name: String): UboEntry? {
        val token = if (name.endsWith(".js") || name.endsWith(".fn")) name else "$name.js"
        return ubo(token) ?: table?.uboAlias(token)?.let { ubo(it.name) }
    }

    /** [entry] and every helper it needs, each once. Declarations are hoisted, so order is free. */
    private fun collect(entry: UboEntry, functions: LinkedHashMap<String, String>) {
        val pending = ArrayDeque(listOf(entry))
        while (pending.isNotEmpty()) {
            val e = pending.removeFirst()
            if (functions.containsKey(e.name)) continue
            functions[e.name] = e.code
            e.dependencies.forEach { dep -> if (dep !in functions) ubo(dep)?.let(pending::addLast) }
        }
    }

    private fun addAdGuard(name: String, args: List<String>, trusted: Boolean, calls: StringBuilder): Boolean {
        val code = adguard(name) ?: return false
        if (name.startsWith("trusted-") && !trusted) return false
        val source = JSONObject()
            .put("name", name)
            .put("args", JSONArray(args))
            .put("engine", "corelibs")
            .put("version", adguardVersion)
            .put("verbose", false)
            .put("ruleText", "")
        calls.append("try{(").append(code).append(")(").append(source).append(',').append(JSONArray(args)).append(");}catch(e){}\n")
        return true
    }

    private val resources = HashMap<String, String>()

    private fun resource(file: String): String = resources.getOrPut(file) {
        try {
            read("adblock/shims/$file")
        } catch (e: IOException) {
            ""
        }
    }

    private fun read(path: String) = context.assets.open(path).bufferedReader().use { it.readText() }

    private fun jsArgs(args: List<String>) = args.joinToString(",") { JSONObject.quote(it) }
}
