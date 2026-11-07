// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.adblock

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream

class TestScriptletTable {
    @Test
    fun namesAliasesAndAdGuardResolve() {
        val w = ScriptletTable.Writer("2.5.1")
        w.addUbo(ScriptletTable.UboEntry("safe-self.fn", "safeSelf", "function safeSelf(){}", false, emptyList()), emptyList())
        w.addUbo(ScriptletTable.UboEntry("set-constant.js", "setConstant", "function setConstant(){}", false, listOf("safe-self.fn")), listOf("set.js"))
        w.addUbo(ScriptletTable.UboEntry("trusted-set.js", "trustedSet", "function trustedSet(){} // ünïcode", true, emptyList()), emptyList())
        w.addAdGuard(listOf("set-constant", "ubo-set-constant.js", "ubo-set.js"), "function SetConstant(source,args){}")
        val t = ScriptletTable.of(ByteArrayOutputStream().also { w.write(it) }.toByteArray())
        assertEquals("2.5.1", t.adguardVersion)
        val set = t.ubo("set-constant.js")!!
        assertEquals("setConstant", set.fnName)
        assertEquals(listOf("safe-self.fn"), set.dependencies)
        assertEquals("function safeSelf(){}", t.ubo("safe-self.fn")!!.code)
        assertEquals("set-constant.js", t.uboAlias("set.js")!!.name)
        assertTrue(t.ubo("trusted-set.js")!!.requiresTrust)
        assertTrue(t.ubo("trusted-set.js")!!.code.endsWith("ünïcode"))
        assertEquals("function SetConstant(source,args){}", t.adguard("ubo-set.js"))
        assertNull(t.ubo("nope.js"))
        assertNull(t.uboAlias("set-constant.js"))
        assertNull(t.adguard("nope"))
    }
}
