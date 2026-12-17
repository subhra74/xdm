package xdm

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import xdm.app.AppConfig
import xdm.app.AppContext
import xdm.app.GuiDownloadRequest
import xdm.capture.CapturedVideoTracker
import xdm.app.IAppInstance
import xdm.integration.BrowserIntegration
import java.io.File
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Single-instance handling. The integration port is the lock: whoever binds it is XDM, a second
 * launch hands its arguments over and exits, and a port held by something else is a hard failure
 * rather than a silently half-started app.
 */
class SingleInstanceTest {

    private lateinit var dir: File
    private val shown = AtomicInteger()
    private val guiDownload = AtomicReference<GuiDownloadRequest?>()
    private val strays = mutableListOf<ServerSocket>()

    @BeforeEach
    fun setup() {
        dir = Files.createTempDirectory("xdm-single-instance").toFile()
        AppContext.configDir = dir.absolutePath
        AppContext.config = AppConfig(dir.absolutePath)
        AppContext.videoTracker = CapturedVideoTracker()
        guiDownload.set(null)
        // /show calls the app facade before falling through to the usual /sync reply.
        AppContext.app = Proxy.newProxyInstance(
            IAppInstance::class.java.classLoader, arrayOf(IAppInstance::class.java)
        ) { _, method, arguments ->
            when (method.name) {
                "showAppWindow" -> shown.incrementAndGet()
                "showGuiDownload" -> guiDownload.set(arguments?.firstOrNull() as? GuiDownloadRequest)
            }
            null
        } as IAppInstance
    }

    @AfterEach
    fun tearDown() {
        releaseAcquiredPort()
        strays.forEach { runCatching { it.close() } }
        dir.deleteRecursively()
    }

    // BrowserIntegration is an object, so the socket a test acquires has to be given back before
    // the next one runs.
    private fun releaseAcquiredPort() {
        val field = BrowserIntegration::class.java.getDeclaredField("serverSocket").apply { isAccessible = true }
        (field.get(BrowserIntegration) as ServerSocket?)?.let { runCatching { it.close() } }
        field.set(BrowserIntegration, null)
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    /** A listener that is not XDM: it accepts and hangs up without answering. */
    private fun rudeListener(port: Int): ServerSocket =
        ServerSocket().apply {
            bind(InetSocketAddress("127.0.0.1", port))
            strays.add(this)
            Thread {
                while (!isClosed) {
                    runCatching { accept().close() }
                }
            }.apply { isDaemon = true }.start()
        }

    @Test
    fun freePortIsAcquiredAndHeld() {
        val port = freePort()
        assertEquals(BrowserIntegration.Acquired.Primary, BrowserIntegration.acquire(emptyArray(), port))

        // Holding it means holding it: nothing else can bind while we are primary.
        val second = runCatching { ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", port)) } }
        second.getOrNull()?.close()
        assertTrue(second.isFailure, "the port should still be held by the primary instance")
    }

    @Test
    fun secondLaunchHandsOverAndIsToldToExit() {
        val port = freePort()
        assertEquals(BrowserIntegration.Acquired.Primary, BrowserIntegration.acquire(emptyArray(), port))
        BrowserIntegration.serve()

        val outcome = BrowserIntegration.acquire(arrayOf("xdm-app://launch"), port)

        assertEquals(BrowserIntegration.Acquired.AnotherInstance, outcome)
        assertEquals(1, shown.get(), "the running instance should have been asked to show itself")
    }

    @Test
    fun secondGuiDownloadLaunchHandsOverUrlAndFileNameToDownloadFlow() {
        val port = freePort()
        assertEquals(BrowserIntegration.Acquired.Primary, BrowserIntegration.acquire(emptyArray(), port))
        BrowserIntegration.serve()

        val outcome = BrowserIntegration.acquire(
            arrayOf(
                "--gui-download=https://example.com/archive.zip",
                "--file-name", "backup.zip",
                "--output-dir", "C:\\Downloads"
            ),
            port
        )

        assertEquals(BrowserIntegration.Acquired.AnotherInstance, outcome)
        assertEquals(
            GuiDownloadRequest("https://example.com/archive.zip", "backup.zip", "C:\\Downloads"),
            guiDownload.get(),
            "the existing instance should open the GUI download flow with all supplied values"
        )
        assertEquals(0, shown.get(), "GUI download launches should not only raise the main window")
    }

    @Test
    fun portHeldByAnotherProgramIsReported() {
        val port = freePort()
        rudeListener(port)

        assertEquals(BrowserIntegration.Acquired.PortTaken, BrowserIntegration.acquire(emptyArray(), port))
        assertEquals(0, shown.get(), "nothing should have been asked to show a window")
    }

    /**
     * The instance that answered the probe goes away before the handover request. Without the
     * retry this launch would exit and leave the user with no XDM at all.
     */
    @Test
    fun instanceThatDiesDuringHandoverLetsThisLaunchTakeOver() {
        val port = freePort()
        val probed = CountDownLatch(1)
        val listener = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", port)) }
        strays.add(listener)
        Thread {
            runCatching {
                // Answer the /sync probe convincingly, then vanish.
                listener.accept().use { answerLikeXdm(it) }
                listener.close()
                probed.countDown()
            }
        }.apply { isDaemon = true }.start()

        val outcome = BrowserIntegration.acquire(emptyArray(), port)

        assertTrue(probed.await(5, TimeUnit.SECONDS), "the fake instance was never probed")
        assertEquals(BrowserIntegration.Acquired.Primary, outcome)
    }

    private fun answerLikeXdm(socket: Socket) {
        socket.getInputStream().read(ByteArray(4096))
        val body = """{"enabled":true,"fileExts":[],"instanceId":"fake"}"""
        val response = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${body.toByteArray(StandardCharsets.UTF_8).size}\r\nConnection: close\r\n\r\n$body"
        socket.getOutputStream().apply {
            write(response.toByteArray(StandardCharsets.UTF_8))
            flush()
        }
    }
}
