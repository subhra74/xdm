// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.adblock.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import xdm.adblock.BuiltInLists
import xdm.adblock.CompiledList
import xdm.adblock.ListCompiler
import xdm.adblock.ScriptletTable
import java.io.File
import java.util.Properties

/**
 * Compiles the built-in filter lists and the scriptlet libraries into the APK's assets, run by
 * the app's build (`compileAdblockAssets`):
 *
 * - `adblock/<id>.xab` for each list in [BuiltInLists], with `$badfilter` rules of any list
 *   cancelling rules in all of them;
 * - `adblock/scriptlets.xsl` from uBO's and AdGuard's scriptlet libraries.
 *
 * Usage: CompileAssets <lists dir> <scriptlets dir> <output dir>
 */
object CompileAssets {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 3) { "usage: CompileAssets <lists dir> <scriptlets dir> <output dir>" }
        val lists = File(args[0])
        val scriptlets = File(args[1])
        val out = File(args[2], "adblock")
        out.deleteRecursively()
        out.mkdirs()

        val dates = Properties().apply { File(lists, "dates.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) } }
        val compilers = BuiltInLists.ALL.map { list ->
            val file = File(lists, "${list.id}.txt")
            check(file.isFile) { "Missing snapshot ${file.path}: run ./gradlew :adblock-tools:fetchLists" }
            list to file.bufferedReader().useLines { ListCompiler(list.trusted).add(it) }
        }
        val cancelled = compilers.flatMapTo(HashSet()) { it.second.badFilters }
        for ((list, compiler) in compilers) {
            val date = (dates[list.id] as String?)?.toLongOrNull() ?: 0L
            val file = File(out, "${list.id}.xab")
            file.outputStream().use { compiler.write(it, date, cancelled) }
            val compiled = CompiledList(java.nio.ByteBuffer.wrap(file.readBytes()))
            println(
                "adblock: ${list.id}: ${compiled.networkRuleCount} network, ${compiled.cosmeticRuleCount} hiding, " +
                    "${compiled.scriptletRuleCount} scriptlet rules, ${file.length() / 1024} KB",
            )
        }
        File(out, "scriptlets.xsl").outputStream().use { scriptletTable(scriptlets).write(it) }
        println("adblock: scriptlets.xsl ${File(out, "scriptlets.xsl").length() / 1024} KB")
    }

    /** uBO's export (tools/export-ubo-scriptlets.mjs) and AdGuard Scriptlets' corelibs build. */
    private fun scriptletTable(dir: File): ScriptletTable.Writer {
        val adguard = Json.parseToJsonElement(File(dir, "adguard.json").readText()).jsonObject
        val writer = ScriptletTable.Writer(adguard["version"]?.jsonPrimitive?.content.orEmpty())
        val ubo = Json.parseToJsonElement(File(dir, "ubo.json").readText()).jsonObject
        for (e in ubo.getValue("scriptlets").jsonArray) {
            val o = e.jsonObject
            val entry = ScriptletTable.UboEntry(
                name = o.string("name"),
                fnName = o.string("fnName"),
                code = o.string("code"),
                requiresTrust = o["requiresTrust"]?.jsonPrimitive?.boolean == true,
                dependencies = o.strings("dependencies"),
            )
            writer.addUbo(entry, o.strings("aliases"))
        }
        for (e in adguard.getValue("scriptlets").jsonArray) {
            val o = e.jsonObject
            writer.addAdGuard(o.strings("names"), o.string("scriptlet"))
        }
        return writer
    }

    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content

    private fun JsonObject.strings(key: String): List<String> = (this[key] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()
}
