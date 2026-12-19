package io.evanescia.agydroid.core.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostSecurityGuardTest {
    @Test
    fun `host suffixes are protected without blocking similarly named applications`() {
        val guard = HostSecurityGuard()
        for (pkg in listOf("io.evanescia.agydroid.debug", "io.evanescia.codexdroid.debug",
            "io.evanescia.codexdroid.remote.debug", "IO.EVANESCIA.CODEXDROID.BETA")) {
            assertTrue(pkg, guard.isPackageBlocked(pkg))
        }
        assertFalse(guard.isPackageBlocked("io.evanescia.codexdroidtools"))
    }

    @Test
    fun `clearing custom blocks cannot enable capture or input on any installed host`() {
        val hosts = setOf("io.evanescia.agydroid", "io.evanescia.codexdroid", "io.evanescia.codexdroid.remote")
        val guard = HostSecurityGuard(userBlockedPackages = hosts)
        guard.setAuthorizationMode(HostSecurityGuard.AuthorizationMode.FULL_CONTROL)
        guard.updateUserBlockedPackages(emptySet())
        assertTrue(guard.userBlockedPackagesSnapshot().isEmpty())
        val turn = guard.beginPromptTurn()
        for (host in hosts) {
            assertTrue(host in HostSecurityGuard.HARDCODED_PROTECTED_PACKAGES)
            assertTrue(guard.isPackageBlocked(host))
            for (tool in listOf(DeviceToolRegistry.TOOL_SCREENSHOT, DeviceToolRegistry.TOOL_UI_TREE, DeviceToolRegistry.TOOL_TAP)) {
                val verdict = guard.verifyInFlightWindowState(tool, turn, listOf(host))
                assertEquals("$tool on $host", "BLOCKED_PACKAGE", (verdict as HostSecurityGuard.GateVerdict.Denied).code)
                assertTrue(verdict.reason.contains("device_launch_app"))
            }
        }
        assertEquals(HostSecurityGuard.GateVerdict.Allowed,
            guard.verifyInFlightWindowState(DeviceToolRegistry.TOOL_TAP, turn, listOf("com.android.chrome")))
    }

    @Test
    fun `rejects requests when V2 authorization is disabled or foreground is protected`() {
        val guard = HostSecurityGuard(maxStepsPerTurn = 3)

        val unauth = guard.evaluateToolCall("com.android.chrome")
        assertTrue(unauth is HostSecurityGuard.GateVerdict.Denied)

        guard.setDeviceControlAuthorized(true)

        val selfAttempt = guard.evaluateToolCall("io.evanescia.agydroid")
        assertTrue("Must block clicking AgyDroid itself", selfAttempt is HostSecurityGuard.GateVerdict.Denied)

        val permAttempt = guard.evaluateToolCall("com.android.permissioncontroller")
        assertTrue(permAttempt is HostSecurityGuard.GateVerdict.Denied)
        assertTrue(guard.verifyInFlightWindowState(
            toolName = DeviceToolRegistry.TOOL_SCREENSHOT,
            expectedTurnId = null,
            foregroundPackages = listOf("com.android.settings"),
            additionalWindowDescriptors = listOf("com.android.settings/.DeviceAdminAdd"),
            requireActiveTurn = false,
        ) is HostSecurityGuard.GateVerdict.Denied)

        assertEquals(HostSecurityGuard.GateVerdict.Allowed, guard.evaluateToolCall("com.android.chrome"))
        assertEquals(HostSecurityGuard.GateVerdict.Allowed, guard.evaluateToolCall("com.android.chrome"))
        assertEquals(HostSecurityGuard.GateVerdict.Allowed, guard.evaluateToolCall("com.android.chrome"))

        val overLimit = guard.evaluateToolCall("com.android.chrome")
        assertTrue(overLimit is HostSecurityGuard.GateVerdict.Denied)
    }

    @Test
    fun `emergency halt trips in under 50ms and blocks subsequent tool calls`() {
        val guard = HostSecurityGuard()
        guard.setDeviceControlAuthorized(true)

        val startNs = System.nanoTime()
        guard.triggerEmergencyHalt()
        val verdict = guard.evaluateToolCall("com.android.settings")
        val elapsedNs = System.nanoTime() - startNs
        assertTrue(verdict is HostSecurityGuard.GateVerdict.Denied)
        assertTrue("Emergency halt and denial must take < 50ms (was ${elapsedNs}ns)", elapsedNs < 50_000_000L)
    }
}
