// Copyright 2026 Subhra Das Gupta
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-XDM-Android-Official-Store-Builds
// Additional terms and the exception: xdm-android/NOTICE

package xdm.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import xdm.core.downloaders.DownloadError
import xdm.core.util.httpDateMillis
import java.util.concurrent.TimeUnit

/** "Use the server's file timestamp": the finished file gets the response's Last-Modified. */
class TestServerTime : HttpDownloadTestBase() {
    private val modified = "Mon, 01 Jan 2024 00:00:00 GMT"
    private val modifiedMillis = 1_704_067_200_000L

    private fun finishedTime(id: Long, lastModified: String?, serverTime: Boolean): Long {
        val bytes = randomData(300_000, seed = id)
        server.register("/f$id", Endpoint(bytes, lastModified = lastModified))
        val host = host()
        newTask(id, "/f$id", host, TestConfig(4, getServerTime = serverTime)).start()
        awaitSuccess(host)
        assertDownloaded(host, bytes)
        return host.finalFile!!.lastModified()
    }

    private fun assertDownloadTime(time: Long, message: String) =
        assertTrue(time > System.currentTimeMillis() - 60_000, "$message: $time")

    @Test
    fun settingOn_fileGetsTheServersTime() =
        assertEquals(modifiedMillis, finishedTime(1, modified, serverTime = true))

    @Test
    fun settingOff_fileKeepsTheDownloadTime() =
        assertDownloadTime(finishedTime(2, modified, serverTime = false), "the setting is off")

    @Test
    fun missingOrBadDate_downloadStillSucceeds() {
        assertDownloadTime(finishedTime(3, null, serverTime = true), "no Last-Modified")
        assertDownloadTime(finishedTime(4, "yesterday", serverTime = true), "not a date")
        assertDownloadTime(finishedTime(5, "Thu, 01 Jan 1970 00:00:00 GMT", serverTime = true), "the epoch")
    }

    @Test
    fun pausedAndResumed_fileGetsTheServersTime() {
        val bytes = randomData(2 * 1024 * 1024, seed = 6)
        server.register("/slow", Endpoint(bytes, lastModified = modified, plan = {
            ConnPlan(throttleChunk = 16 * 1024, throttleSleepMs = 20)
        }))
        val config = TestConfig(4, getServerTime = true)
        val host1 = host()
        val task1 = newTask(6, "/slow", host1, config)
        task1.start()
        Thread.sleep(300)
        task1.stop()
        assertTrue(host1.pauseLatch.await(5, TimeUnit.SECONDS), "pause callback should fire")
        assertNull(host1.success, "download should not have completed before pause")

        val host2 = host()
        newTask(6, "/slow", host2, config).resume()
        awaitSuccess(host2)
        assertDownloaded(host2, bytes)
        assertEquals(modifiedMillis, host2.finalFile!!.lastModified())
    }

    /** Everything downloaded but the publish failed: the resume only publishes, with no new response. */
    @Test
    fun publishedOnResume_fileGetsTheServersTime() {
        val bytes = randomData(300_000, seed = 7)
        val ep = server.register("/publish", Endpoint(bytes, lastModified = modified))
        val config = TestConfig(4, getServerTime = true)
        val host1 = host()
        // The final name is a folder with something in it, so the file can't take it.
        val blocker = java.io.File(outDir, "out-7.bin/x").apply { mkdirs() }
        newTask(7, "/publish", host1, config).start()
        awaitDone(host1)
        assertEquals(DownloadError.OutputWriteError, host1.failure)
        val requests = ep.connCount.get()
        blocker.parentFile.deleteRecursively()

        val host2 = host()
        newTask(7, "/publish", host2, config).resume()
        awaitSuccess(host2)
        assertDownloaded(host2, bytes)
        assertEquals(requests, ep.connCount.get(), "nothing is asked again")
        assertEquals(modifiedMillis, host2.finalFile!!.lastModified())
    }

    @Test
    fun httpDates() {
        assertEquals(modifiedMillis, httpDateMillis(modified))
        assertNull(httpDateMillis(null))
        assertNull(httpDateMillis(""))
        assertNull(httpDateMillis("Wed, 31 Dec 1969 00:00:00 GMT"))
    }
}
