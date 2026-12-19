package io.evanescia.agydroid.core.runtime

import android.content.Context
import io.evanescia.agydroid.core.agent.facade.BackendStatusSnapshot
import io.evanescia.agydroid.core.agent.facade.DeviceControlHostFacade
import io.evanescia.agydroid.core.agent.facade.DeviceControlMode
import io.evanescia.agydroid.core.agent.facade.RootProbeState
import io.evanescia.agydroid.core.agent.facade.SecurityCenterSnapshot
import io.evanescia.agydroid.core.device.DeviceControlRouter
import io.evanescia.agydroid.core.device.driver.ShizukuDriver
import io.evanescia.agydroid.core.device.service.AgyAccessibilityService
import io.evanescia.agydroid.core.device.service.EmergencyStopOverlay
import io.evanescia.agydroid.core.mcp.DeviceToolRegistry
import io.evanescia.agydroid.core.mcp.HostSecurityGuard

internal class RemoteDeviceControlHostFacade(
    private val runtime: CodexHostContainer<*>,
    private val context: Context,
) : DeviceControlHostFacade {
    override val accessibilityConnected get() = AgyAccessibilityService.connectionState
    override val emergencyOverlayVisible get() = runtime.emergencyStopOverlay.visible
    override val emergencyStopStats get() = runtime.emergencyStopTelemetry.stats

    override fun securitySnapshot(): SecurityCenterSnapshot {
        val guard = runtime.hostSecurityGuard
        return SecurityCenterSnapshot(
            mode = DeviceControlMode.valueOf(guard.currentAuthorizationMode().name),
            isHalted = guard.isHalted,
            maxStepsPerTurn = guard.maxStepsPerTurn,
            redactedMcpEndpoint = runtime.localMcpServer.currentEndpoint()?.url?.let(SensitiveLogSanitizer::redact),
            protectedPackageCount = HostSecurityGuard.HARDCODED_PROTECTED_PACKAGES.size,
            userBlockedPackages = guard.userBlockedPackagesSnapshot().toSet(),
            accessibilityEnabled = DeviceControlRouter.isAccessibilityServiceEnabled(context),
            overlayPermissionGranted = EmergencyStopOverlay.canDrawOverlays(context),
            emergencyOverlayEnabled = runtime.secretStore.v2EmergencyOverlayEnabled,
        )
    }

    override suspend fun configureV2DeviceControlMode(mode: DeviceControlMode) {
        runtime.configureV2DeviceControlMode(HostSecurityGuard.AuthorizationMode.valueOf(mode.name))
    }

    override suspend fun probeBackendStatus(allowInteractiveRootProbe: Boolean): BackendStatusSnapshot {
        val probe = runtime.deviceControlRouter.probeBackendStatus(allowInteractiveRootProbe)
        return BackendStatusSnapshot(
            shizukuBinderAlive = probe.shizukuBinderAlive,
            shizukuGranted = probe.shizukuGranted,
            rootProbeState = RootProbeState.valueOf(probe.rootProbeState.name),
            accessibilityEnabled = probe.accessibilityEnabled,
            accessibilityServiceConnected = probe.accessibilityServiceConnected,
            summary = probe.summaryText(),
        )
    }

    override fun requestShizukuPermission() = ShizukuDriver.requestPermissionIfAlive()
    override fun openAccessibilitySettings() { EmergencyStopOverlay.openAccessibilitySettings(context) }
    override fun openOverlayPermissionSettings() { EmergencyStopOverlay.openOverlayPermissionSettings(context) }
    override fun refreshEmergencyOverlay() = runtime.refreshEmergencyOverlay()
    override fun setEmergencyOverlayEnabled(enabled: Boolean) = runtime.setEmergencyOverlayEnabled(enabled)
    override fun isValidAndroidPackageName(packageName: String) = DeviceToolRegistry.isValidAndroidPackageName(packageName)
    override fun updateV2UserBlockedPackages(packages: Set<String>) = runtime.updateV2UserBlockedPackages(packages)
    override fun resetEmergencyHalt() = runtime.resetEmergencyHalt()

    // Never queue the local guard and driver halt behind connection setup or an engine switch.
    override suspend fun executeThreeTierEmergencyStop(
        triggerSource: StopTriggerSource,
        timeoutMs: Long,
        stopBackend: Boolean,
        onLocalStopCompleted: ((Long) -> Unit)?,
    ) = runtime.executeThreeTierEmergencyStop(
        acpTimeoutMs = timeoutMs,
        triggerSource = triggerSource,
        stopProcessAfterCooperativeCancel = stopBackend,
        onLocalStopCompleted = onLocalStopCompleted,
    )
}
