package dev.killua.iptv.domain.sync

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class TapUnlockTest {

    @Test
    fun `seven quick taps unlock, on the seventh`() {
        val unlock = TapUnlock()
        val results = (0 until 7).map { unlock.tap(1_000L + it * 300) }
        assertThat(results.dropLast(1).none { it }).isTrue()
        assertThat(results.last()).isTrue()
    }

    @Test
    fun `a pause starts the count again`() {
        val unlock = TapUnlock()
        repeat(6) { unlock.tap(1_000L + it * 300) }
        assertThat(unlock.tap(10_000)).isFalse()
        val again = (1..6).map { unlock.tap(10_000L + it * 300) }
        assertThat(again.last()).isTrue()
    }
}
