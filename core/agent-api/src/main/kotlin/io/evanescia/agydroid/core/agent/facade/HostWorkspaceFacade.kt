package io.evanescia.agydroid.core.agent.facade

import io.evanescia.agydroid.core.agent.engine.EngineOrchestrator
import io.evanescia.agydroid.core.agent.model.ConfigOptionItem
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.ProductProfile
import io.evanescia.agydroid.core.runtime.EmergencyStopMetrics
import io.evanescia.agydroid.core.runtime.EmergencyStopStats
import io.evanescia.agydroid.core.runtime.ModelChoiceItem
import io.evanescia.agydroid.core.runtime.ReasoningEffortLevel
import io.evanescia.agydroid.core.runtime.StopTriggerSource
import io.evanescia.agydroid.core.runtime.ThirdPartyApiConfig
import io.evanescia.agydroid.core.runtime.ThirdPartyProviderPreset
import kotlinx.coroutines.flow.StateFlow
import java.io.InputStream

/** Application-scoped entry point for chat, onboarding and settings. */
interface HostWorkspaceFacade {
    val productProfile: ProductProfile
    val engineOrchestrator: EngineOrchestrator
    val localRuntime: LocalRuntimeHostFacade?
    val deviceControl: DeviceControlHostFacade
    var httpProxyUrl: String?
    var onboardingCompleted: Boolean

    fun isOnboardingSatisfied(): Boolean
    fun isEngineReady(kind: EngineKind): Boolean
    fun workspacePathFor(kind: EngineKind): String
    fun authFor(kind: EngineKind): AuthHostFacade
    fun modelsFor(kind: EngineKind): ModelHostFacade
}

enum class AuthMode {
    UNAUTHENTICATED, GOOGLE_OAUTH, GEMINI_API_KEY, CHATGPT_DEVICE_CODE, CHATGPT_OAUTH, OPENAI_API_KEY, THIRD_PARTY_API,
}

data class AuthStatus(val mode: AuthMode, val isAuthenticated: Boolean, val summary: String)
data class CallbackReplayResult(val success: Boolean, val message: String)
data class LogoutResult(val localPurgeVerified: Boolean, val fullySucceeded: Boolean, val message: String)

sealed interface OAuthLoginFlowState {
    data object Idle : OAuthLoginFlowState
    data class StartingProcess(val message: String) : OAuthLoginFlowState
    data class AwaitingBrowserCallback(
        val authUrl: String?,
        val statusMessage: String,
        val expectedCallbackPort: Int?,
        val deadlineAtEpochMs: Long,
        val returnedFromBrowserWithoutCompletion: Boolean = false,
        val usesStdinCodePrompt: Boolean = false,
    ) : OAuthLoginFlowState
    data class AwaitingDeviceCode(
        val verificationUrl: String,
        val userCode: String,
        val deadlineAtEpochMs: Long,
    ) : OAuthLoginFlowState
    data class Completed(val mode: AuthMode, val message: String) : OAuthLoginFlowState
    data class CancelledOrFailed(
        val timedOut: Boolean,
        val cancelledByUser: Boolean,
        val message: String,
    ) : OAuthLoginFlowState
}

/** The host resolves its saved proxy and keys. A null third-party key reuses the saved key. */
interface AuthHostFacade {
    val supportedModes: Set<AuthMode>
    val apiKeyLabel: String get() = "API Key"
    val supportsOnlineApiKeyVerification: Boolean get() = true
    val loginFlowState: StateFlow<OAuthLoginFlowState>
    val thirdPartyPresets: List<ThirdPartyProviderPreset>
    val thirdPartyApiConfig: ThirdPartyApiConfig?
    val hasSavedThirdPartyApiKey: Boolean

    fun currentAuthStatus(): AuthStatus
    suspend fun refreshAccountStatus(): AuthStatus = currentAuthStatus()
    fun hasSavedOAuthCredentials(): Boolean
    suspend fun switchToSavedOAuth(): AuthStatus
    suspend fun startOAuthLogin(mode: AuthMode)
    fun markBrowserLaunched()
    suspend fun onHostActivityResumed()
    suspend fun cancelActiveOAuthLogin()
    suspend fun replayManualCallbackUrl(rawPastedUrl: String): CallbackReplayResult
    suspend fun configureApiKey(rawApiKey: String, verifyConnectivity: Boolean = true): AuthStatus
    suspend fun configureThirdPartyApi(
        config: ThirdPartyApiConfig,
        rawApiKey: String?,
        verifyConnectivity: Boolean = true,
    ): AuthStatus
    suspend fun logoutDetailed(): LogoutResult
}

/** Selection goes through AgentSessionEngine so an active session and persisted settings agree. */
interface ModelHostFacade {
    val selectedModelId: String?
    val selectedEffort: ReasoningEffortLevel
    val effortLevels: List<ReasoningEffortLevel>
    suspend fun queryAvailableModels(): List<String>
    fun buildMergedModelChoices(
        modelOption: ConfigOptionItem?,
        discoveredModels: List<String> = emptyList(),
    ): List<ModelChoiceItem>
    fun formatActiveModelBadge(modelOption: ConfigOptionItem?): String
}

data class RuntimeInstallSummary(
    val skippedAlreadyCurrent: Boolean,
    val extractedFiles: Int,
    val createdSymlinks: Int,
)

data class LocalWorkspaceSettings(
    val hasExternalStoragePermission: Boolean,
    val mountSdcardEnabled: Boolean,
    val useSdcardWorkspace: Boolean,
    val effectiveWorkspacePath: String,
    val virtualSdcardWorkspacePath: String,
)

/** Absent on remote-only hosts. No process handles or local filesystem layout escape to the UI. */
interface LocalRuntimeHostFacade {
    val lockedBootstrapVersion: String
    val binaries: Map<EngineKind, LocalBinaryHostFacade>
    val storagePermissions: List<String>
    fun isBootstrapInstalled(): Boolean
    suspend fun ensureRuntimeReady(forceReset: Boolean = false): RuntimeInstallSummary
    suspend fun runRuntimeDiagnostics(): String
    suspend fun runFourChannelProbe(httpProxyUrl: String?, browserExplicitlyVerified: Boolean): String
    fun workspaceSettings(): LocalWorkspaceSettings
    fun openDeveloperOptionsSettings(): Boolean

    /** Apply the new mount and directory together and disconnect affected sessions. */
    suspend fun configureWorkspace(mountSdcardEnabled: Boolean, useSdcardWorkspace: Boolean)

    /** Close terminals and forget local sessions before deleting private data. Returns the count deleted. */
    suspend fun clearPrivateWorkspaceAndConversationHistory(): Int
}

data class BinaryMetadata(val version: String, val sha256: String, val officialHashVerified: Boolean)
data class BinaryInstallResult(val metadata: BinaryMetadata, val backedUpPreviousBinary: Boolean)

/** Opaque host-owned staging handle. The caller cannot substitute an executable path. */
interface CustomImportCandidate {
    val sourceLabel: String
    val untrustedWarningBanner: String
    val fileSizeBytes: Long
    val actualSha256: String
    val machine: Int
    val isArm64: Boolean
    val minLoadAlignment: Long
    val is16KbPageAligned: Boolean
}

interface LocalBinaryHostFacade {
    val displayName: String
    val backupLabel: String
    val officialInstallActionLabel: String
    val officialUpgradeActionLabel: String
    val officialInstallConsentText: String?
    val customImportActionLabel: String

    fun isInstalled(): Boolean
    fun canRollback(): Boolean
    fun activeMetadata(): BinaryMetadata?
    suspend fun installFromOfficialRelease(
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): BinaryInstallResult
    suspend fun prepareCustomImportCandidate(openInput: () -> InputStream, sourceLabel: String): CustomImportCandidate
    fun discardCustomCandidate(candidate: CustomImportCandidate)
    suspend fun installCustomCandidate(
        candidate: CustomImportCandidate,
        userExplicitlyAcceptedRisk: Boolean,
    ): BinaryInstallResult
    suspend fun verifyInstalledBinaryOrRollback(): String
    suspend fun rollbackToBackup(): Boolean
}

enum class DeviceControlMode { DISABLED, OBSERVE_ONLY, FULL_CONTROL }
enum class RootProbeState { GRANTED, DENIED_OR_UNAVAILABLE, SKIPPED_SHIZUKU_READY, NOT_PROBED_PASSIVE }

data class BackendStatusSnapshot(
    val shizukuBinderAlive: Boolean,
    val shizukuGranted: Boolean,
    val rootProbeState: RootProbeState,
    val accessibilityEnabled: Boolean,
    val accessibilityServiceConnected: Boolean,
    val summary: String,
) {
    val rootGranted get() = rootProbeState == RootProbeState.GRANTED
}

data class SecurityCenterSnapshot(
    val mode: DeviceControlMode,
    val isHalted: Boolean,
    val maxStepsPerTurn: Int,
    val redactedMcpEndpoint: String?,
    val protectedPackageCount: Int,
    val userBlockedPackages: Set<String>,
    val accessibilityEnabled: Boolean,
    val overlayPermissionGranted: Boolean,
    val emergencyOverlayEnabled: Boolean,
)

/** V2 safety controls remain local and available even when the remote session is unreachable. */
interface DeviceControlHostFacade {
    val accessibilityConnected: StateFlow<Boolean>
    val emergencyOverlayVisible: StateFlow<Boolean>
    val emergencyStopStats: StateFlow<EmergencyStopStats>

    fun securitySnapshot(): SecurityCenterSnapshot
    suspend fun configureV2DeviceControlMode(mode: DeviceControlMode)
    suspend fun probeBackendStatus(allowInteractiveRootProbe: Boolean = false): BackendStatusSnapshot
    fun requestShizukuPermission(): Boolean
    fun openAccessibilitySettings()
    fun openOverlayPermissionSettings()
    fun refreshEmergencyOverlay()
    fun setEmergencyOverlayEnabled(enabled: Boolean)
    fun isValidAndroidPackageName(packageName: String): Boolean
    fun updateV2UserBlockedPackages(packages: Set<String>): Set<String>
    fun resetEmergencyHalt()
    suspend fun executeThreeTierEmergencyStop(
        triggerSource: StopTriggerSource = StopTriggerSource.API,
        timeoutMs: Long = 2_000L,
        stopBackend: Boolean = false,
        onLocalStopCompleted: ((Long) -> Unit)? = null,
    ): EmergencyStopMetrics
}
