// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import xdm.core.network.http.BasicCredentials
import xdm.core.network.http.Digest
import xdm.core.network.http.DigestNonceCounter

/** Digest answers against the examples in RFC 7616 and RFC 2617; the `-sess` values were computed separately. */
class TestDigest {
    private val cnonce = "f2/wE4q74E6zIJEtWaHKaf5wv/H5QzzpXusqGemxURZJ"

    private fun offer(vararg extra: Pair<String, String>): Map<String?, String> =
        mapOf<String?, String>("realm" to "http-auth@example.org", "nonce" to "7ypf/xlj9XXwfDPEoM4URrv/xwf94BcCAzFZH4GiTo0v") + extra

    private fun answer(offer: Map<String?, String>, user: String = "Mufasa", password: String = "Circle of Life") =
        Digest.authorization(Digest.choose(listOf(offer))!!, BasicCredentials(user, password), "GET", "/dir/index.html", 1, cnonce)

    @Test
    fun rfc7616Examples() {
        val opaque = "FQhe/qaU925kfnzjCev0ciny7QMkPqMAFRtzCUYo5tdS"
        assertEquals(
            "Digest username=\"Mufasa\", realm=\"http-auth@example.org\", nonce=\"7ypf/xlj9XXwfDPEoM4URrv/xwf94BcCAzFZH4GiTo0v\", " +
                "uri=\"/dir/index.html\", response=\"8ca523f5e9506fed4657c9700eebdbec\", algorithm=MD5, opaque=\"$opaque\", " +
                "qop=auth, nc=00000001, cnonce=\"$cnonce\"",
            answer(offer("qop" to "auth, auth-int", "algorithm" to "MD5", "opaque" to opaque)), "MD5",
        )
        val sha = answer(offer("qop" to "auth, auth-int", "algorithm" to "SHA-256"))
        assertTrue("response=\"753927fa0e85d155564e2e272a28d1802ca10daf4496794697cf8db5856cb6c1\"" in sha, "SHA-256: $sha")
    }

    @Test
    fun sessionAlgorithms() {
        val md5 = answer(offer("qop" to "auth", "algorithm" to "MD5-sess"))
        assertTrue("response=\"e783283f46242139c486a698fec7211d\"" in md5, "MD5-sess: $md5")
        val sha = answer(offer("qop" to "auth", "algorithm" to "SHA-256-sess"))
        assertTrue("response=\"2fd51b3a77ad75bad6afad6003e818d767133c46d9e2749e7f5232ae1ea3efd7\"" in sha, "SHA-256-sess: $sha")
    }

    @Test
    fun withoutQop_oldForm() {
        val old = answer(mapOf("realm" to "testrealm@host.com", "nonce" to "dcd98b7102dd2f0e8b11d0f600bfb0c093"), password = "Circle Of Life")
        assertTrue("response=\"670fd8c2df070c60b045671b8b24ff02\"" in old, "no qop: $old")
        listOf("qop=", "nc=", "cnonce=", "algorithm=").forEach { assertFalse(it in old.replace(" nonce=", ""), "$it was not offered: $old") }
    }

    @Test
    fun choosesTheStrongestUsableOffer() {
        val chosen = Digest.choose(listOf(offer("algorithm" to "SHA-512-256"), offer("algorithm" to "md5"), offer("algorithm" to "SHA-256")))
        assertEquals("SHA-256", chosen?.algorithm, "strongest")
        assertNull(Digest.choose(listOf(offer("algorithm" to "SHA-512-256"))), "unknown algorithm")
        assertNull(Digest.choose(listOf(offer("qop" to "auth-int"))), "body integrity only")
        assertNull(Digest.choose(listOf(mapOf("realm" to "r"))), "no nonce")
        assertTrue(Digest.choose(listOf(offer("stale" to "TRUE")))!!.stale, "stale is case-insensitive")
    }

    @Test
    fun namesAreQuotedAndControlCharactersRefused() {
        val quoted = answer(offer("realm" to "a \"b\" \\c"), user = "CORP\\zo\"é")
        assertTrue("username=\"CORP\\\\zo\\\"é\", realm=\"a \\\"b\\\" \\\\c\"" in quoted, quoted)
        assertTrue(Digest.canSend("CORP\\zoé"), "ordinary name")
        assertFalse(Digest.canSend("a\r\nX: y"), "line break in a name")
    }

    @Test
    fun nonceCounterCountsEachNonce() {
        val counter = DigestNonceCounter()
        assertEquals(listOf(1, 2, 1, 3), listOf("a", "a", "b", "a").map { counter.next(it) }, "counts per nonce")
    }
}
