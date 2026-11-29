package dev.killua.iptv.desktop

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.COM.Unknown
import com.sun.jna.platform.win32.Guid
import com.sun.jna.platform.win32.Ole32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.awt.Window
import java.awt.event.HierarchyEvent
import java.awt.event.HierarchyListener

/**
 * The two things about a window that AWT cannot say to Windows by itself.
 *
 * **A dark title bar.** A decorated window gets its caption from Windows, not from Compose, and
 * Windows draws it light unless told otherwise — a white strip across the top of a client that is
 * dark everywhere else, which is exactly what a viewer watching a film in a window notices first.
 * [darkenTitleBar] tells it otherwise.
 *
 * **Fullscreen that is not on top of everything.** The fullscreen window used to be always-on-top,
 * because that was the way to get over the taskbar. It was also the way to get over everything else:
 * alt-tabbing to a browser left the browser behind the picture, and so did a notification. A browser
 * playing a video full-screen does neither, and the reason is that it never asks to be on top — it
 * tells the taskbar it is full-screen, and the taskbar steps aside only while that window is the
 * active one. [markFullscreen] and [coverMonitor] are that, and nothing more.
 *
 * Every call here is a courtesy rather than a requirement. Each one fails silently, on another
 * platform, on an older Windows, or if JNA cannot reach the library: the worst outcome is a light
 * title bar or a visible taskbar, never a client that does not start.
 *
 * JNA is already here for libvlc and for DPAPI, so this costs no new dependency.
 */
internal object WindowsChrome {

    private val isWindows: Boolean =
        System.getProperty("os.name").orEmpty().startsWith("Windows")

    /**
     * Paints the caption [captionArgb] where Windows allows it, and dark where it does not.
     *
     * Two layers, because Windows grew them in that order:
     *
     * - **Immersive dark mode** exists from Windows 10 1809. It turns the caption, its text and its
     *   buttons dark grey. Attribute 20 since 20H1; 19 on the three builds that had it before it was
     *   documented. Asking for 20 first and falling back is cheaper and more honest than reading a
     *   build number, which `os.version` does not even report.
     * - **An exact caption colour** exists from Windows 11. With it the caption is the client's own
     *   background, so the title bar and the picture under it read as one dark surface. Windows 10
     *   refuses the attribute, and keeps the grey from the first layer — still dark, which is what was
     *   asked for.
     *
     * Applied before the window is first shown where possible, so it never flashes white.
     */
    fun darkenTitleBar(window: Window, captionArgb: Long) {
        if (!isWindows) return
        whenDisplayable(window) {
            val hwnd = hwndOf(window) ?: return@whenDisplayable
            val dwm = dwmapi ?: return@whenDisplayable
            val on = IntByReference(1)
            if (dwm.DwmSetWindowAttribute(hwnd, DWMWA_USE_IMMERSIVE_DARK_MODE, on, Int.SIZE_BYTES) != S_OK) {
                dwm.DwmSetWindowAttribute(hwnd, DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1, on, Int.SIZE_BYTES)
            }
            dwm.DwmSetWindowAttribute(
                hwnd,
                DWMWA_CAPTION_COLOR,
                IntByReference(colorRef(captionArgb)),
                Int.SIZE_BYTES,
            )
            // Windows 10 repaints the caption only when the frame changes, so the window would stay
            // light until it was next resized or refocused. This changes nothing about the frame
            // except making Windows draw it again.
            User32.INSTANCE.SetWindowPos(
                hwnd,
                null,
                0,
                0,
                0,
                0,
                SWP_NOMOVE or SWP_NOSIZE or SWP_NOZORDER or SWP_NOACTIVATE or SWP_FRAMECHANGED,
            )
        }
    }

    /**
     * Sizes [window] to the monitor it is on, in physical pixels.
     *
     * The fullscreen window is placed in AWT's scaled coordinates, and at some scale factors the
     * round trip from physical to scaled and back lands one pixel short — 3840 wide at 175% comes
     * back as 3839. One pixel is invisible to a viewer, but not to the taskbar: it only steps aside
     * for a window that covers the *whole* monitor, so a window one pixel short is a very large
     * window with a taskbar across its bottom. Asking Windows for the monitor's own rectangle makes
     * the answer exact on every scale.
     */
    fun coverMonitor(window: Window) {
        if (!isWindows) return
        whenDisplayable(window) {
            val hwnd = hwndOf(window) ?: return@whenDisplayable
            val user32 = User32.INSTANCE
            val monitor = user32.MonitorFromWindow(hwnd, WinUser.MONITOR_DEFAULTTONEAREST)
                ?: return@whenDisplayable
            val info = WinUser.MONITORINFO()
            if (!user32.GetMonitorInfo(monitor, info).booleanValue()) return@whenDisplayable
            val bounds = info.rcMonitor
            user32.SetWindowPos(
                hwnd,
                null,
                bounds.left,
                bounds.top,
                bounds.right - bounds.left,
                bounds.bottom - bounds.top,
                SWP_NOZORDER or SWP_NOACTIVATE,
            )
        }
    }

    /**
     * Tells the taskbar that [window] is full-screen, through `ITaskbarList2::MarkFullscreenWindow`.
     *
     * This is the documented way to do what always-on-top was standing in for: while the window is
     * the active one, the taskbar moves to the bottom of the pile; the moment anything else is
     * activated — a browser, a notification, a window on the other monitor — it comes back and that
     * window goes in front, exactly as it would over a browser playing full-screen. Windows also
     * works this out on its own for a captionless window that covers the monitor, which is why
     * [coverMonitor] exists; this makes it explicit rather than inferred.
     *
     * Nothing has to be undone afterwards: the fullscreen window is destroyed on the way out, and
     * the taskbar forgets a window that no longer exists.
     */
    fun markFullscreen(window: Window) {
        if (!isWindows) return
        whenDisplayable(window) {
            val hwnd = hwndOf(window) ?: return@whenDisplayable
            val ole32 = Ole32.INSTANCE
            // COM on this thread, which is the event thread. Every call that succeeds — S_FALSE, for
            // "already initialised", included — has to be balanced; one that fails because COM is
            // already here in the other threading model must not be, and works anyway.
            val initialised = ole32.CoInitializeEx(null, COINIT_APARTMENTTHREADED).toInt()
            try {
                val created = PointerByReference()
                val result = ole32.CoCreateInstance(
                    CLSID_TASKBAR_LIST,
                    null,
                    CLSCTX_INPROC_SERVER,
                    IID_ITASKBAR_LIST_2,
                    created,
                ).toInt()
                if (result != S_OK || created.value == null) return@whenDisplayable
                val taskbar = TaskbarList2(created.value)
                try {
                    if (taskbar.hrInit() == S_OK) taskbar.markFullscreenWindow(hwnd, fullscreen = true)
                } finally {
                    taskbar.Release()
                }
            } finally {
                if (initialised == S_OK || initialised == S_FALSE) ole32.CoUninitialize()
            }
        }
    }

    /**
     * A colour as Windows wants it: `0x00BBGGRR`, the reverse of the `0xAARRGGBB` the palette is
     * written in, with no alpha.
     */
    fun colorRef(argb: Long): Int {
        val red = (argb shr 16) and 0xFF
        val green = (argb shr 8) and 0xFF
        val blue = argb and 0xFF
        return ((blue shl 16) or (green shl 8) or red).toInt()
    }

    /**
     * Runs [action] once [window] has a native handle — now if it already has one, or the moment AWT
     * creates it, which is before the window is first painted.
     *
     * Compose may compose a window's content before that window exists as far as Windows is
     * concerned, and a handle asked for then is an exception rather than a window. Waiting for it is
     * also what keeps the title bar from showing white for a frame before turning dark.
     */
    private fun whenDisplayable(window: Window, action: () -> Unit) {
        val guarded = { runCatching(action) }
        if (window.isDisplayable) {
            guarded()
            return
        }
        window.addHierarchyListener(
            object : HierarchyListener {
                override fun hierarchyChanged(event: HierarchyEvent) {
                    val becameDisplayable =
                        (event.changeFlags and HierarchyEvent.DISPLAYABILITY_CHANGED.toLong()) != 0L
                    if (becameDisplayable && window.isDisplayable) {
                        window.removeHierarchyListener(this)
                        guarded()
                    }
                }
            },
        )
    }

    private fun hwndOf(window: Window): HWND? =
        runCatching { Native.getWindowPointer(window) }.getOrNull()?.let(::HWND)

    /** `null` when the library cannot be loaded, which on Windows means something is very wrong. */
    private val dwmapi: Dwmapi? by lazy {
        runCatching { Native.load("dwmapi", Dwmapi::class.java, W32APIOptions.DEFAULT_OPTIONS) }
            .getOrNull()
    }

    @Suppress("FunctionName")
    private interface Dwmapi : StdCallLibrary {
        fun DwmSetWindowAttribute(hwnd: HWND, attribute: Int, value: IntByReference, size: Int): Int
    }

    /**
     * Just enough of `ITaskbarList2` to call two methods on it. The slots are fixed by the
     * interface: three for `IUnknown`, then `HrInit` at 3 and the rest of `ITaskbarList` up to 7,
     * and `MarkFullscreenWindow` — the one method `ITaskbarList2` adds — at 8.
     */
    private class TaskbarList2(pointer: Pointer) : Unknown(pointer) {
        fun hrInit(): Int = _invokeNativeInt(3, arrayOf(this.pointer))

        fun markFullscreenWindow(hwnd: HWND, fullscreen: Boolean): Int =
            _invokeNativeInt(8, arrayOf(this.pointer, hwnd, if (fullscreen) 1 else 0))
    }

    private const val S_OK = 0
    private const val S_FALSE = 1

    private const val DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1 = 19
    private const val DWMWA_USE_IMMERSIVE_DARK_MODE = 20
    private const val DWMWA_CAPTION_COLOR = 35

    private const val SWP_NOSIZE = 0x0001
    private const val SWP_NOMOVE = 0x0002
    private const val SWP_NOZORDER = 0x0004
    private const val SWP_NOACTIVATE = 0x0010
    private const val SWP_FRAMECHANGED = 0x0020

    private const val COINIT_APARTMENTTHREADED = 0x2
    private const val CLSCTX_INPROC_SERVER = 0x1

    private val CLSID_TASKBAR_LIST = Guid.CLSID("{56FDF344-FD6D-11d0-958A-006097C9A090}")
    private val IID_ITASKBAR_LIST_2 = Guid.IID("{602D4995-B13A-429b-A66E-1935E44F4317}")
}
