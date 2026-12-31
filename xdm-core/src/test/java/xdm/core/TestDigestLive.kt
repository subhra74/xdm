// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import xdm.core.network.http.BasicCredentials
import xdm.core.network.http.HttpAuth
import xdm.core.network.http.impl.HttpClientImpl
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Digest against real servers; skipped unless `XDM_DIGEST_URLS` (comma-separated, all answering "hello") is set.
 * `XDM_DIGEST_USER` / `XDM_DIGEST_PASSWORD` log in to the server; `XDM_DIGEST_PROXY` (`host:port`) with
 * `XDM_DIGEST_PROXY_USER` / `XDM_DIGEST_PROXY_PASSWORD` puts a proxy in between.
 */
@EnabledIfEnvironmentVariable(named = "XDM_DIGEST_URLS", matches = ".+")
class TestDigestLive {
    private fun env(name: String) = System.getenv("XDM_DIGEST_$name").orEmpty()

    @Test
    fun wrongThenRight_thenParallel() {
        val login = BasicCredentials(env("USER"), env("PASSWORD"))
        val proxy = env("PROXY").takeIf { it.isNotEmpty() }
            ?.let { Proxy(Proxy.Type.HTTP, InetSocketAddress(it.substringBefore(':'), it.substringAfter(':').toInt())) }
        for (url in env("URLS").split(',')) {
            val asked = AtomicInteger()
            val auth = HttpAuth { scope, _ ->
                check(!scope.proxy) { "the proxy refused its configured login" }
                if (asked.incrementAndGet() == 1) login.copy(password = "wrong") else login
            }
            val client = HttpClientImpl(
                8, proxy, TrustAllForTests, proxyUser = env("PROXY_USER"), proxyPassword = env("PROXY_PASSWORD"), auth = auth, serverAuth = true,
            )
            val pool = Executors.newFixedThreadPool(8)
            try {
                fun fetch() = client.getResponse(url, null, null, null).getOrThrow()
                    .use { it.statusCode to it.inputStream.readBytes().toString(Charsets.UTF_8).trim() }
                assertEquals(200 to "hello", fetch(), url)
                assertEquals(2, asked.get(), "prompts for $url")
                assertEquals(List(40) { 200 to "hello" }, (1..40).map { pool.submit<Pair<Int, String>> { fetch() } }.map { it.get() }, "parallel $url")
                assertEquals(2, asked.get(), "prompted again for $url")
            } finally {
                pool.shutdownNow()
                client.close()
            }
        }
    }
}
