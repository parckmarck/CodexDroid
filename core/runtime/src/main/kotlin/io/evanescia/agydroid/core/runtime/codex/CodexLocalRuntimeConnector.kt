package io.evanescia.agydroid.core.runtime.codex

import io.evanescia.agydroid.core.agent.engine.BinaryRollbackCapability
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.TurnPhase
import io.evanescia.agydroid.core.agent.transport.BoundedStdioFrameTransport
import io.evanescia.agydroid.core.codex.bridge.DynamicToolDeviceBridge
import io.evanescia.agydroid.core.codex.engine.CodexAppServerEngine
import io.evanescia.agydroid.core.codex.engine.CodexTransportConnector
import io.evanescia.agydroid.core.codex.engine.ConnectedCodexTransport
import io.evanescia.agydroid.core.codex.engine.RemoteEndpointConfig
import io.evanescia.agydroid.core.mcp.LocalMcpServer
import io.evanescia.agydroid.core.runtime.EmergencyStopTelemetry
import io.evanescia.agydroid.core.runtime.ProcessGroupLauncher
import io.evanescia.agydroid.core.runtime.ProotCommandBuilder
import io.evanescia.agydroid.core.runtime.ProotCommandBuilder.ProotInvocation
import io.evanescia.agydroid.core.runtime.RuntimePaths
import io.evanescia.agydroid.core.runtime.RuntimeSecretStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW

class CodexLocalRuntimeConnector(
    private val paths: RuntimePaths,
    private val secretStore: RuntimeSecretStore,
    private val commandBuilder: ProotCommandBuilder = ProotCommandBuilder(paths),
    private val codexRuntimeInstaller: CodexRuntimeInstaller = CodexRuntimeInstaller(paths, secretStore, commandBuilder),
    private val codexAuthManager: CodexAuthManager = CodexAuthManager(paths, secretStore),
    private val localMcpServer: LocalMcpServer = LocalMcpServer(),
    private val prepareHostEnvHook: suspend () -> Unit = {},
    private val mountSdcardProvider: () -> Boolean = { false },
    private val workspaceDirProvider: () -> File = { paths.defaultWorkspaceDir },
    private val invocationBuilder: (ProotInvocation) -> ProotInvocation = { it },
) : CodexTransportConnector {
    private val guard get() = localMcpServer.securityGuard
    private val mcpMutex = Mutex()
    @Volatile private var owner: Connection? = null

    private inner class Connection {
        var group: ProcessGroupLauncher.ManagedProcessGroup? = null
        @Volatile private var closed = false

        suspend fun config(isOpen: () -> Boolean): JsonObject? = mcpMutex.withLock {
            fun authorized() = owner === this && !closed && isOpen() &&
                guard.isDeviceControlAuthorized && !guard.isHalted
            if (!authorized()) return null
            val endpoint = localMcpServer.ensureStarted()
            if (!authorized()) {
                localMcpServer.stop()
                return null
            }
            commandBuilder.buildCodexMcpServerConfigJson(endpoint)
        }

        @Synchronized fun teardown(gracePeriodMs: Long) {
            if (owner !== this) return
            closed = true
            try {
                group?.terminateProcessGroup(gracePeriodMs)
            } finally {
                runBlocking { mcpMutex.withLock { localMcpServer.stop() } }
            }
            owner = null
        }
    }

    override suspend fun cleanup() {
        owner?.teardown(0L)
    }

    override suspend fun connect(workspacePath: String, remoteEndpoint: RemoteEndpointConfig?): ConnectedCodexTransport {
        require(remoteEndpoint == null) { "Local Codex requires a stdio connection" }
        val connection = Connection()
        mcpMutex.withLock {
            check(owner == null) { "Previous local connection has not been reaped" }
            owner = connection
        }
        try {
            return withContext(Dispatchers.IO) {
                prepareHostEnvHook()
                codexRuntimeInstaller.ensureHealthyOrRecover(secretStore.httpProxyUrl) {
                    val env = codexAuthManager.resolveEffectiveSessionEnv()
                    val invocation = invocationBuilder(commandBuilder.buildCodexAppServerCommand(
                        workspaceDir = if (workspacePath.isBlank()) workspaceDirProvider() else File(workspacePath),
                        mountSdcard = mountSdcardProvider(),
                        httpProxy = secretStore.httpProxyUrl,
                        proxyBridgeToken = env.proxyBridgeToken,
                    ))
                    ensureActive()
                    connection.group = ProcessGroupLauncher.startInNewProcessGroup(
                        invocation.command, invocation.environment, invocation.workingDirectory,
                        requireDedicatedProcessGroup = true,
                    )
                }
                val process = checkNotNull(connection.group).process
                ConnectedCodexTransport(
                    frameTransport = BoundedStdioFrameTransport(
                        stdout = process.inputStream,
                        stdin = process.outputStream,
                        stderr = process.errorStream,
                        onCloseHook = { connection.teardown(gracePeriodMs = 250L) },
                    ),
                    localMcpConfigProvider = connection::config,
                    forceAbortTransport = { connection.teardown(gracePeriodMs = 0L) },
                )
            }
        } catch (failure: Throwable) {
            // Cancellation can discard the result of withContext after the child has already started.
            connection.teardown(gracePeriodMs = 0L)
            throw failure
        }
    }

    private fun updateStreamingMarker(phase: TurnPhase) {
        val marker = paths.activeAgentStreamingMarker.toPath()
        if (Files.isSymbolicLink(paths.filesDir.toPath()) || Files.isSymbolicLink(marker.parent)) return
        if (phase == TurnPhase.IDLE) {
            Files.deleteIfExists(marker)
        } else if (!Files.exists(marker)) {
            Files.createDirectories(marker.parent)
            Files.write(marker, "streaming_since=${System.currentTimeMillis()}\n".toByteArray(), CREATE_NEW)
        }
    }

    fun createLocalEngine(emergencyStopTelemetry: EmergencyStopTelemetry? = null): CodexAppServerEngine {
        lateinit var engine: CodexAppServerEngine
        val rollback = BinaryRollbackCapability { workspace ->
            engine.reconnectAfterLocalRollback(workspace) {
                codexRuntimeInstaller.rollbackPairedBackup(secretStore.httpProxyUrl)
            }
        }
        engine = CodexAppServerEngine(
            kind = EngineKind.CODEX_LOCAL,
            transportConnector = this,
            secretStore = secretStore,
            // Reuse the same turn leases, revocation and emergency halt as remote tools.
            // Only remote engines export dynamic tools; local threads use HTTP MCP.
            dynamicToolBridge = DynamicToolDeviceBridge(localMcpServer),
            emergencyStopTelemetry = emergencyStopTelemetry,
            binaryRollbackCapability = rollback,
            onTurnPhaseChanged = ::updateStreamingMarker,
            onAccountLoginCompleted = { codexAuthManager.onAccountLoginCompleted(it) },
        )
        return engine
    }
}
