package io.evanescia.agydroid.feature.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalSessionRestartTest {
    @Test
    fun restartReplacesOnlyTheActiveSlotFromOneTabThroughCapacity() {
        for (size in 1..TerminalSessionManager.MAX_CONCURRENT_TABS) {
            val tabs = List(size) { "session-$it" }
            for (active in tabs.indices) {
                val terminated = mutableListOf<String>()
                val result = installTerminalTab(tabs, active, "fresh") { terminated.add(it) }
                assertEquals(listOf(tabs[active]), terminated)
                assertEquals(tabs.mapIndexed { i, tab -> if (i == active) "fresh" else tab }, result)
            }
        }
    }
}
