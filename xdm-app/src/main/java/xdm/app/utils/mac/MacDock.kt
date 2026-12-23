package xdm.app.utils.mac

import xdm.app.AppContext
import xdm.app.OS
import xdm.app.utils.detectOS
import xdm.app.utils.win.Ffm
import xdm.core.util.Logger
import java.awt.AWTEvent
import java.awt.Dialog
import java.awt.Frame
import java.awt.Image
import java.awt.Taskbar
import java.awt.Toolkit
import java.awt.Window
import java.awt.event.ComponentEvent
import java.awt.event.WindowEvent
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_LONG
import javax.swing.SwingUtilities
import javax.swing.Timer

/**
 * "Hide the Dock icon when no XDM window is open" ([xdm.app.IAppConfig.macHideDockWhenNoWindow]).
 *
 * XDM keeps running with only its menu-bar icon while no window is open, and is in the Dock and
 * Cmd+Tab while any frame or dialog is on screen. This switches `NSApp`'s activation policy at run
 * time: Regular (Dock icon, app menu) and Accessory (neither). No restart and no `LSUIElement`.
 *
 * Shows at once and hides after [HIDE_DELAY_MS]: XDM often closes one window and opens the next
 * (new download, then its progress), and the icon should not blink out in between. Bringing a
 * window forward needs nothing extra: AWT's `toFront` already activates the app. The Dock icon set at
 * run time ([dockIcon]) is set again each time XDM comes back: macOS rebuilds the tile with the generic one.
 *
 * Without a menu-bar icon the Dock icon never hides, or nothing would lead back to XDM.
 * All methods except [onMainThread] run on the EDT.
 */
object MacDock {
    private const val HIDE_DELAY_MS = 500

    /** `NSApplicationActivationPolicyRegular` / `...Accessory`. */
    private const val POLICY_REGULAR = 0L
    private const val POLICY_ACCESSORY = 1L

    private var hasMenuBarIcon = false

    /** The icon given to `Taskbar.iconImage` at startup; null leaves the bundle's own. */
    @Volatile
    var dockIcon: Image? = null
    private var installed = false

    /** What was last asked of AppKit; XDM starts Regular, as every AWT app does. */
    private var inDock = true

    /** Read on the AppKit main thread by [onMainThread]. */
    @Volatile
    private var policy = POLICY_REGULAR

    private val hideTimer by lazy { Timer(HIDE_DELAY_MS) { update(immediately = true) }.apply { isRepeats = false } }

    /** `dispatch_async_f(dispatch_get_main_queue(), NULL, onMainThread)`: AppKit only on its main thread, which is not the EDT. */
    private val dispatchAsync by lazy {
        Ffm.downcall(Ffm.linker.defaultLookup(), "dispatch_async_f", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS))
    }
    private val mainQueue: MemorySegment by lazy {
        Ffm.linker.defaultLookup().find("_dispatch_main_q").orElseThrow { UnsatisfiedLinkError("_dispatch_main_q") }
    }
    private val applyPolicy: MemorySegment by lazy {
        ObjC.upcall(MacDock::class.java, "onMainThread", FunctionDescriptor.ofVoid(ADDRESS))
    }

    /** Once, on the EDT, after the menu-bar icon is (or isn't) in place. */
    fun install(menuBarIcon: Boolean) {
        if (detectOS() != OS.MacOS || installed) return
        installed = true
        hasMenuBarIcon = menuBarIcon
        Toolkit.getDefaultToolkit().addAWTEventListener({ e ->
            if (e.source is Frame || e.source is Dialog) {
                when (e.id) {
                    ComponentEvent.COMPONENT_SHOWN, WindowEvent.WINDOW_OPENED,
                    ComponentEvent.COMPONENT_HIDDEN, WindowEvent.WINDOW_CLOSED -> update(immediately = false)
                }
            }
        }, AWTEvent.COMPONENT_EVENT_MASK or AWTEvent.WINDOW_EVENT_MASK)
        // Through the delay: the main window is shown right after this on a normal start, and must not
        // flip the Dock icon out and back. A minimized start goes to the menu bar once it has passed.
        update(immediately = false)
    }

    /** After Settings are saved: the option may have changed. */
    fun refresh() {
        if (installed) update(immediately = true)
    }

    private fun update(immediately: Boolean) {
        val hide = AppContext.config.macHideDockWhenNoWindow && hasMenuBarIcon && !anyWindowShowing()
        if (!hide) {
            hideTimer.stop()
            setInDock(true)
        } else if (inDock) {
            if (immediately) setInDock(false) else hideTimer.restart()
        }
    }

    /** Frames and dialogs only: popup menus and tooltips are windows too, and never count. */
    private fun anyWindowShowing() = Window.getWindows().any { (it is Frame || it is Dialog) && it.isShowing }

    private fun setInDock(show: Boolean) {
        if (show == inDock) return
        inDock = show
        policy = if (show) POLICY_REGULAR else POLICY_ACCESSORY
        runCatching { dispatchAsync.invoke(mainQueue, MemorySegment.NULL, applyPolicy) }
            .onFailure { Logger.error("Dock", "Could not switch the Dock icon", it) }
    }

    /** On the AppKit main thread. An exception escaping an upcall ends the process. */
    @JvmStatic
    fun onMainThread(context: MemorySegment) {
        runCatching {
            ObjC.autoreleasing {
                val app = ObjC.call(ObjC.cls("NSApplication"), "sharedApplication")
                val ok = ObjC.send(FunctionDescriptor.of(JAVA_BYTE, ADDRESS, ADDRESS, JAVA_LONG))
                    .invoke(app, ObjC.sel("setActivationPolicy:"), policy) as Byte
                Logger.info("Dock", (if (policy == POLICY_REGULAR) "In the Dock" else "Menu bar only") + if (ok.toInt() != 0) "" else " (refused)")
            }
            // Back in the Dock: the icon again. AWT sets it on this thread too, so after the switch above.
            if (policy == POLICY_REGULAR) dockIcon?.let { icon ->
                SwingUtilities.invokeLater {
                    runCatching { Taskbar.getTaskbar().iconImage = icon }
                        .onFailure { Logger.error("Dock", "Could not set the Dock icon", it) }
                }
            }
        }
    }
}
