package xdm.app.utils.win

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT

/** Whether the clipboard changed, and by whom, without opening it. */
internal object Win32Clipboard {
    // DWORD GetClipboardSequenceNumber()
    private val sequence by lazy { Win32.user("GetClipboardSequenceNumber", FunctionDescriptor.of(JAVA_INT)) }

    // HWND GetClipboardOwner()
    private val owner by lazy { Win32.user("GetClipboardOwner", FunctionDescriptor.of(ADDRESS)) }

    // DWORD GetWindowThreadProcessId(HWND hWnd, LPDWORD lpdwProcessId)
    private val processOf by lazy { Win32.user("GetWindowThreadProcessId", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS)) }

    /** Grows with every change to the clipboard. */
    fun sequenceNumber(): Int = sequence.invokeWithArguments() as Int

    fun isOwnedByThisProcess(): Boolean {
        val window = owner.invokeWithArguments() as MemorySegment
        if (window.address() == 0L) return false
        return Arena.ofConfined().use { arena ->
            val pid = arena.allocate(JAVA_INT)
            processOf.invokeWithArguments(window, pid)
            pid.get(JAVA_INT, 0).toLong() == ProcessHandle.current().pid()
        }
    }
}
