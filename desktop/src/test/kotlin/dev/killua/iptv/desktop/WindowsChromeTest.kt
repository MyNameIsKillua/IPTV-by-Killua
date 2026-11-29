package dev.killua.iptv.desktop

import com.google.common.truth.Truth.assertThat
import dev.killua.iptv.ui.BrandPalette
import org.junit.Test

/**
 * The part of [WindowsChrome] that is arithmetic rather than a call into Windows.
 *
 * It is the part worth a test because getting it wrong is silent: Windows takes any integer as a
 * colour, so a caption painted in the palette's bytes the wrong way round is not an error, it is a
 * title bar in the wrong colour on someone's screen.
 */
class WindowsChromeTest {

    @Test
    fun `a colour reaches Windows with red and blue swapped and no alpha`() {
        assertThat(WindowsChrome.colorRef(0xFF112233L)).isEqualTo(0x00332211)
    }

    @Test
    fun `alpha never leaks into the colour`() {
        assertThat(WindowsChrome.colorRef(0x80112233L)).isEqualTo(WindowsChrome.colorRef(0xFF112233L))
        assertThat(WindowsChrome.colorRef(0x00112233L)).isEqualTo(WindowsChrome.colorRef(0xFF112233L))
    }

    @Test
    fun `the caption is the client's own background, and that background is dark`() {
        val caption = WindowsChrome.colorRef(BrandPalette.NIGHT)
        val red = caption and 0xFF
        val green = (caption shr 8) and 0xFF
        val blue = (caption shr 16) and 0xFF
        assertThat(caption ushr 24).isEqualTo(0)
        // Dark by any measure a title bar would be judged by: every channel well under a fifth.
        assertThat(listOf(red, green, blue).all { it < 0x33 }).isTrue()
    }

    @Test
    fun `asking a window that does not exist on screen does nothing rather than throwing`() {
        // On a build machine without a display there is no window to make, and off Windows there
        // is no DWM to ask. Neither may become an exception at startup.
        if (java.awt.GraphicsEnvironment.isHeadless()) return
        val window = java.awt.Window(null)
        try {
            WindowsChrome.darkenTitleBar(window, BrandPalette.NIGHT)
            WindowsChrome.coverMonitor(window)
            WindowsChrome.markFullscreen(window)
        } finally {
            window.dispose()
        }
    }
}
