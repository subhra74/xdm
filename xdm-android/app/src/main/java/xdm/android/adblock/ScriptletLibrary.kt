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
import java.io.IOException

/**
 * The scriptlet code that filter rules switch on, taken from upstream as-is (GPL-3.0):
 *
 * - uBlock Origin's built-in scriptlets (assets/adblock/scriptlets/ubo.json, exported from uBO's
 *   source by tools/export-ubo-scriptlets.mjs): each a function plus the helper functions it
 *   depends on, called with the rule's arguments;
 * - AdGuard Scriptlets' corelibs build (adguard.json): self-contained `function(source, args)`.
 *
 * A uBO-syntax rule resolves against uBO's library first, then against uBO's stand-in resources
 * that lists also run as scriptlets ([Shims]), then AdGuard's `ubo-` aliases. AdGuard-syntax rules
 * use AdGuard's library. `trusted-*` scriptlets run only for rules from trusted lists.
 */
class ScriptletLibrary(private val context: Context) {
    private class UboEntry(val name: String, val fnName: String, val code: String, val dependencies: List<String>, val requiresTrust: Boolean)

    private val ubo = HashMap<String, UboEntry>()
    private val uboAliases = HashMap<String, String>()
    private val adguard = HashMap<String, String>()
    private var adguardVersion = ""

    init {
        try {
            val uboJson = JSONObject(read("adblock/scriptlets/ubo.json")).getJSONArray("scriptlets")
            for (i in 0 until uboJson.length()) {
                val o = uboJson.getJSONObject(i)
                val entry = UboEntry(o.getString("name"), o.getString("fnName"), o.getString("code"), strings(o.optJSONArray("dependencies")), o.optBoolean("requiresTrust"))
                ubo[entry.name] = entry
                strings(o.optJSONArray("aliases")).forEach { uboAliases[it] = entry.name }
            }
            val adg = JSONObject(read("adblock/scriptlets/adguard.json"))
            adguardVersion = adg.optString("version")
            val list = adg.getJSONArray("scriptlets")
            for (i in 0 until list.length()) {
                val o = list.getJSONObject(i)
                val code = o.getString("scriptlet")
                strings(o.getJSONArray("names")).forEach { adguard[it] = code }
            }
        } catch (e: Exception) {
            Log.e("XDM.adblock", "Couldn't load the scriptlet libraries", e)
        }
    }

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
        return ubo[token] ?: ubo[uboAliases[token] ?: return null]
    }

    /** [entry] and every helper it needs, each once. Declarations are hoisted, so order is free. */
    private fun collect(entry: UboEntry, functions: LinkedHashMap<String, String>) {
        val pending = ArrayDeque(listOf(entry))
        while (pending.isNotEmpty()) {
            val e = pending.removeFirst()
            if (functions.containsKey(e.name)) continue
            functions[e.name] = e.code
            e.dependencies.forEach { dep -> ubo[dep]?.let(pending::addLast) }
        }
    }

    private fun addAdGuard(name: String, args: List<String>, trusted: Boolean, calls: StringBuilder): Boolean {
        val code = adguard[name] ?: return false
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

    private fun strings(array: JSONArray?): List<String> = if (array == null) emptyList() else List(array.length()) { array.getString(it) }

    private fun jsArgs(args: List<String>) = args.joinToString(",") { JSONObject.quote(it) }
}
