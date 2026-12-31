// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.core

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import xdm.core.network.http.BasicCredentials
import xdm.core.network.http.HttpAuth
import xdm.core.network.http.impl.HttpClientImpl
import java.io.Closeable
import java.util.Base64

/** Credentials given to a proxy or a server stay with it when a redirect leads elsewhere. */
class TestAuthRedirects {
    private val open = mutableListOf<Closeable>()

    @AfterEach
    fun tearDown() = open.asReversed().forEach { it.close() }

    private fun <T : Closeable> T.tracked() = also { open += it }

    private fun HttpClientImpl.fetch(url: String): Pair<Int, String> =
        getResponse(url, null, null, null).getOrThrow().use { it.statusCode to it.inputStream.readBytes().toString(Charsets.UTF_8) }

    @Test
    fun basicProxy_redirectToHttps_websiteNeverGetsProxyPassword() {
        val origin = SelfSignedOrigin().tracked()
        val expected = "Basic " + Base64.getEncoder().encodeToString("bob:proxypass".toByteArray())
        val proxy = RawHttpServer(origin.port) { r ->
            when {
                r.header("Proxy-Authorization") != expected ->
                    RawReply("407 Proxy Authentication Required", listOf("Proxy-Authenticate" to "Basic realm=\"p\""))
                r.method == "CONNECT" -> RawReply("200 OK")
                else -> RawReply("302 Found", listOf("Location" to "https://localhost:${origin.port}/file"))
            }
        }.tracked()
        val client = HttpClientImpl(
            4, proxy.asProxy, TrustAllForTests, readTimeoutSeconds = 10, proxyUser = "bob", proxyPassword = "proxypass",
        )
        open += Closeable { client.close() }

        assertEquals(200 to "secure", client.fetch("http://example.invalid/file"), "redirected download")
        assertEquals(listOf<List<String>?>(null), origin.requests.map { it["proxy-authorization"] }, "website was sent the proxy password")
    }

    @Test
    fun ntlmServer_redirectToAnotherHost_otherHostNeverGetsTheLogin() {
        val other = RawHttpServer { RawReply("401 Unauthorized", listOf("WWW-Authenticate" to "NTLM")) }.tracked()
        val ntlm = JdkNtlmServer("CORP", mapOf("alice" to "right"))
        val nonce = ByteArray(8) { it.toByte() }
        val first = RawHttpServer { r ->
            val token = r.header("Authorization")?.removePrefix("NTLM ")?.let { Base64.getDecoder().decode(it) }
            when (token?.get(8)?.toInt()) {
                1 -> RawReply("401 Unauthorized", listOf("WWW-Authenticate" to "NTLM " + Base64.getEncoder().encodeToString(ntlm.type2(token, nonce))))
                3 -> RawReply("302 Found", listOf("Location" to other.url()))
                else -> RawReply("401 Unauthorized", listOf("WWW-Authenticate" to "NTLM"))
            }
        }.tracked()
        val rejected = mutableListOf<Boolean>()
        val auth = HttpAuth { _, refused ->
            rejected += refused
            if (rejected.size == 1) BasicCredentials("CORP\\alice", "right") else null
        }
        val client = HttpClientImpl(4, readTimeoutSeconds = 10, auth = auth, serverAuth = true)
        open += Closeable { client.close() }

        assertEquals(401, client.fetch(first.url()).first, "the other host's 401 should stand after cancel")
        assertTrue(other.requests.isNotEmpty(), "redirect not followed")
        assertEquals(listOf<String>(), other.requests.mapNotNull { it.header("Authorization") }, "other host was sent the first one's login")
        assertEquals(listOf(false, false), rejected, "the other host has not refused anything yet")
    }
}
