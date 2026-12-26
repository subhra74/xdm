package xdm.app.utils

import xdm.app.OS
import xdm.app.utils.win.Win32Shell

/** Browsers XDM ships an extension for, with where each one lives on every platform. */
enum class Browser(
    val displayName: String,
    val app: DesktopApp,
) {
    CHROME(
        "Chrome",
        DesktopApp(
            listOf("com.google.Chrome", "com.google.Chrome.beta", "com.google.Chrome.dev", "com.google.Chrome.canary"),
            "chrome.exe", """Google\Chrome\Application""",
            listOf("google-chrome-stable", "google-chrome", "google-chrome-beta", "google-chrome-unstable"),
            listOf("/opt/google/chrome/google-chrome"),
            "com.google.Chrome",
        ),
    ),
    FIREFOX(
        "Firefox",
        DesktopApp(
            listOf("org.mozilla.firefox", "org.mozilla.firefoxdeveloperedition", "org.mozilla.nightly"),
            "firefox.exe", """Mozilla Firefox""",
            listOf("firefox", "firefox-esr", "firefox-developer-edition", "firefox-nightly"),
            listOf("/opt/firefox/firefox"),
            "org.mozilla.firefox",
        ),
    ),
    EDGE(
        "Edge",
        DesktopApp(
            listOf("com.microsoft.edgemac", "com.microsoft.edgemac.Beta", "com.microsoft.edgemac.Dev"),
            "msedge.exe", """Microsoft\Edge\Application""",
            listOf("microsoft-edge-stable", "microsoft-edge", "microsoft-edge-beta", "microsoft-edge-dev"),
            listOf("/opt/microsoft/msedge/microsoft-edge"),
            "com.microsoft.Edge",
        ),
    ),
    BRAVE(
        "Brave",
        DesktopApp(
            listOf("com.brave.Browser", "com.brave.Browser.beta", "com.brave.Browser.nightly"),
            "brave.exe", """BraveSoftware\Brave-Browser\Application""",
            listOf("brave-browser-stable", "brave-browser", "brave"),
            listOf("/opt/brave.com/brave/brave-browser", "/opt/brave-bin/brave"),
            "com.brave.Browser",
        ),
    ),
}

/**
 * Opens a URL in one specific browser (not the default one), so each browser tile lands on its own
 * extension store. [DesktopApp] says how each platform finds it.
 *
 * Blocking (it may wait on `open`), so call it off the EDT.
 */
object BrowserLauncher {

    /** Returns false when [browser] does not seem to be installed or could not be started. */
    fun launch(browser: Browser, url: String): Boolean =
        browser.app.open(url) ||
            // Edge ships with Windows 10/11 and always owns this scheme, even without App Paths.
            browser == Browser.EDGE && detectOS() == OS.Windows && Win32Shell.execute("microsoft-edge:$url")
}
