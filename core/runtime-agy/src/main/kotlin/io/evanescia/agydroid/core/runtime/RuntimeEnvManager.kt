package io.evanescia.agydroid.core.runtime

import android.content.Context
import android.os.Build
import io.evanescia.agydroid.core.acp.protocol.AcpJson
import io.evanescia.agydroid.core.acp.protocol.McpHttpHeader
import io.evanescia.agydroid.core.acp.protocol.McpHttpServerEndpoint
import io.evanescia.agydroid.core.agent.facade.LocalBinaryHostFacade
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.ProductProfile
import io.evanescia.agydroid.core.mcp.HostSecurityGuard
import io.evanescia.agydroid.core.runtime.codex.CodexRuntimeInstaller
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class RuntimeEnvManager(
    context: Context,
    paths: RuntimePaths = RuntimePaths.fromAppDataDir(
        appDataDir = context.filesDir.parentFile ?: context.filesDir,
        nativeLibraryDir = context.applicationInfo.nativeLibraryDir,
    ),
    bootstrapInstaller: BootstrapInstaller = BootstrapInstaller(paths),
    commandBuilder: ProotCommandBuilder = ProotCommandBuilder(paths),
    secretStore: RuntimeSecretStore = AndroidEncryptedSecretStore(context),
    networkProbe: NetworkProbe = NetworkProbe(
        updateUrl = AgyBinaryManager.OFFICIAL_MANIFEST_URL,
        cliUrl = "https://generativelanguage.googleapis.com",
    ),
) : LocalRuntimeEnvManager(
    context, ProductProfile.STUDIO_DUAL_ENGINE, paths, bootstrapInstaller, commandBuilder, secretStore, networkProbe,
) {
    val binaryManager: AgyBinaryManager = AgyBinaryManager(
        paths = paths,
        secretStore = secretStore,
        smokeTester = AgyBinaryManager.createProotSmokeTester(this),
        checkInstallSpace = {
            val minimum = if (paths.codexBinary.isFile) {
                CodexRuntimeInstaller.MIN_FREE_BYTES_DUAL_ENGINE
            } else {
                BootstrapInstaller.MIN_FREE_SPACE_BYTES
            }
            bootstrapInstaller.requireFreeSpace(minimum)
        },
    )

    val acpSessionController: AcpSessionController = AcpSessionController(
        paths = paths,
        commandBuilder = commandBuilder,
        secretStore = secretStore,
        binaryManager = binaryManager,
        refreshDnsHook = {
            prepareHostDirectories()
            deployLoaderLibraries()
            deployShimsFromAssets()
            refreshResolvConf()
        },
        mountSdcardProvider = { StorageWorkspaceHelper.resolveEffectiveMountSdcard(context, secretStore) },
        workspaceDirProvider = { StorageWorkspaceHelper.resolveEffectiveWorkspaceHostDir(context, paths, secretStore) },
        mcpEndpointsProvider = {
            resolveActiveMcpEndpoints()
        },
        onSessionStoppedHook = {
            // Reset also disconnects dormant local engines. Only the owner can revoke shared V2 leases.
            if (hostFacade.engineOrchestrator.activeEngine.value.kind == EngineKind.AGY_LOCAL) {
                hostSecurityGuard.endPromptTurn()
                localMcpServer.stop()
                refreshEmergencyOverlay()
            }
        },
        sessionEnvResolver = {
            authManager.resolveEffectiveSessionEnv()
        },
        onTurnLeaseAcquireHook = {
            val turnId = hostSecurityGuard.beginPromptTurn()
            onHostTurnBoundary()
            turnId
        },
        onTurnLeaseReleaseHook = { expectedTurnId ->
            if (hostSecurityGuard.endPromptTurn(expectedTurnId)) {
                onHostTurnBoundary()
            }
        },
    )

    val authManager: AgyAuthManager = AgyAuthManager(
        paths = paths,
        secretStore = secretStore,
        hasOtherReadyEngine = {
            hostFacade.isEngineReady(EngineKind.CODEX_LOCAL) || hostFacade.isEngineReady(EngineKind.CODEX_REMOTE)
        },
        loginProcessStarter = { bridgePort, bridgeToken, httpProxyUrl, allocatePty ->
            refreshResolvConf()
            val invocation = commandBuilder.buildAcpLoginCommand(
                oauthBridgePort = bridgePort,
                oauthBridgeToken = bridgeToken,
                httpProxy = httpProxyUrl,
                allocatePtyWithScript = allocatePty,
            )
            ProcessGroupLauncher.startInNewProcessGroup(
                command = invocation.command,
                environment = invocation.environment,
                workingDir = invocation.workingDirectory,
            )
        },
        cliLogoutRunner = {
            executeProductionCliLogout(
                paths = paths,
                commandBuilder = commandBuilder,
                httpProxyUrl = secretStore.httpProxyUrl,
            )
        },
        persistentSessionController = {
            hostSecurityGuard.setAuthorizationMode(HostSecurityGuard.AuthorizationMode.DISABLED)
            secretStore.v2DeviceControlMode = null
            refreshEmergencyOverlay()
            try {
                localMcpServer.stop()
            } finally {
                try {
                    acpSessionController.stopActivePersistentSession()
                } finally {
                    terminalSessionCleanupHook?.invoke()
                }
            }
        },
    )

    override fun studioBinding() = HostEngineBinding(
        acpSessionController,
        AgyAuthHostFacade(authManager, secretStore),
        AgyModelHostFacade(authManager, secretStore, ::queryCliAvailableModels),
    )

    override fun studioBinary(): LocalBinaryHostFacade =
        AgyLocalBinaryHostFacade(binaryManager) {
            acpSessionController.disconnect("正在恢复上一版本...")
        }

    override fun prepareTerminalSession() {
        authManager.resolveEffectiveSessionEnv()
        if (codexRuntimeInstaller.isInstalled()) codexAuthManager.resolveEffectiveSessionEnv()
    }

    override fun terminalInvocation(workspaceDir: File, mountSdcard: Boolean): ProotCommandBuilder.ProotInvocation {
        val codexEnv = if (codexRuntimeInstaller.isInstalled()) codexAuthManager.resolveEffectiveSessionEnv() else null
        val env = authManager.resolveEffectiveSessionEnv()
        return commandBuilder.buildShellSessionCommand(
            workspaceDir = workspaceDir,
            mountSdcard = mountSdcard,
            httpProxy = secretStore.httpProxyUrl,
            geminiApiKey = env.geminiApiKey,
            googleGeminiBaseUrl = env.googleGeminiBaseUrl,
            preferredModel = env.preferredCliModel,
            preferredEffort = env.preferredCliEffort,
            codexEnv = codexEnv,
        )
    }

    suspend fun resolveActiveMcpEndpoints(): List<McpHttpServerEndpoint> {
        if (!hostSecurityGuard.isDeviceControlAuthorized || hostSecurityGuard.isHalted) {
            return emptyList()
        }
        val endpoint = localMcpServer.ensureStarted()
        return listOf(
            McpHttpServerEndpoint(
                name = V2_MCP_SERVER_NAME,
                type = "http",
                url = endpoint.url,
                headers = listOf(McpHttpHeader("Authorization", endpoint.authorizationHeader)),
            ),
        )
    }

    /**
     * Queries `agy models` on native `arm64-v8a` devices to enrich the model selector with
     * account-specific models discovered dynamically by the CLI.
     */
    suspend fun queryCliAvailableModels(): List<String> = withContext(Dispatchers.IO) {
        val primaryAbi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        if (primaryAbi != "arm64-v8a" || !binaryManager.isInstalled()) {
            return@withContext emptyList()
        }
        val sessionEnv = authManager.resolveEffectiveSessionEnv()
        refreshResolvConf()
        val invocation = buildModelsInvocation(paths, commandBuilder, secretStore.httpProxyUrl, sessionEnv)
        val res = runCatching {
            runHostBinaryShortCommand(
                command = invocation.command,
                environment = invocation.environment,
                workingDir = invocation.workingDirectory,
                timeoutSeconds = 12L,
            )
        }.getOrNull() ?: return@withContext emptyList()

        if (res.exitCode != 0) return@withContext emptyList()
        val ansiRegex = Regex("""\u001B\[[0-9;]*[A-Za-z]""")
        res.stdout.lineSequence()
            .map { ansiRegex.replace(it, "").trim() }
            .map { it.removePrefix("*").removePrefix("-").removePrefix("•").trim() }
            .filter { line ->
                line.isNotEmpty() &&
                    !line.startsWith("Available", ignoreCase = true) &&
                    !line.startsWith("Usage:", ignoreCase = true) &&
                    !line.startsWith("Model", ignoreCase = true) &&
                    !line.startsWith("─") &&
                    !line.startsWith("=") &&
                    line.length <= 64
            }
            .map { line ->
                // Strip trailing parenthetical annotations if formatted as `Gemini 4 Neon (default)`
                line.substringBefore("  ").substringBefore(" (").trim()
            }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
    }

    companion object {
        const val V2_MCP_SERVER_NAME = "agydroid-device"

        internal fun buildModelsInvocation(
            paths: RuntimePaths,
            builder: ProotCommandBuilder,
            httpProxy: String?,
            env: AgyAuthManager.EffectiveModelSessionEnv,
        ) = builder.buildExecCommand(
            innerArgs = listOf(paths.agyBinary.path, "models"),
            httpProxy = httpProxy,
            geminiApiKey = env.geminiApiKey,
            googleGeminiBaseUrl = env.googleGeminiBaseUrl,
            extraEnv = mapOf("AGY_CLI_DISABLE_AUTO_UPDATE" to "true"),
        )

        internal suspend fun executeProductionCliLogout(
            paths: RuntimePaths,
            commandBuilder: ProotCommandBuilder,
            httpProxyUrl: String?,
            primaryAbi: String = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty(),
            timeoutMs: Long = 4_000L,
            processGroupStarter: (ProotCommandBuilder.ProotInvocation) -> ProcessGroupLauncher.ManagedProcessGroup = { invocation ->
                ProcessGroupLauncher.startInNewProcessGroup(
                    command = invocation.command,
                    environment = invocation.environment,
                    workingDir = invocation.workingDirectory,
                )
            },
        ) {
            withContext(Dispatchers.IO) {
                if (primaryAbi != "arm64-v8a") {
                    throw CliLogoutSkippedException("当前宿主架构 ($primaryAbi) 不支持执行 ARM64 agy CLI，未运行远端登出")
                }
                if (!paths.agyBinary.isFile || !paths.agyBinary.canExecute()) {
                    throw CliLogoutSkippedException("本地 agy 可执行文件缺失或不可执行，无法运行 CLI 登出命令")
                }
                val acpInv = commandBuilder.buildAcpSessionCommand(
                    httpProxy = httpProxyUrl,
                    extraEnv = mapOf("AGY_CLI_DISABLE_AUTO_UPDATE" to "true"),
                )
                val group = processGroupStarter(acpInv)
                try {
                    thread(isDaemon = true, name = "agy-logout-stderr") {
                        try {
                            group.process.errorStream.use { stream ->
                                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                                while (stream.read(buffer) != -1) {
                                    // Drain without retaining potentially sensitive CLI diagnostics.
                                }
                            }
                        } catch (_: IOException) {
                            // Process group termination can close the pipe during a read.
                        }
                    }
                    val confirmedRef = AtomicReference(false)
                    val errMsgRef = AtomicReference<String?>(null)
                    val readerThread = Thread {
                        runCatching {
                            group.process.inputStream.bufferedReader(StandardCharsets.UTF_8).forEachLine { line ->
                                val trimmed = line.trim()
                                if (!trimmed.startsWith("{")) return@forEachLine
                                val root = runCatching { AcpJson.parseToJsonElement(trimmed) }.getOrNull() as? JsonObject
                                    ?: return@forEachLine
                                val ver = root["jsonrpc"] as? JsonPrimitive
                                val idElem = root["id"] as? JsonPrimitive
                                if (ver?.isString == true && ver.content == "2.0" &&
                                    "method" !in root &&
                                    idElem != null && !idElem.isString && idElem.content == "2"
                                ) {
                                    val errElem = root["error"]
                                    if (errElem != null && errElem !is JsonNull) {
                                        errMsgRef.set(errElem.toString().take(200))
                                    } else if ("result" in root) {
                                        confirmedRef.set(true)
                                    }
                                }
                            }
                        }
                    }.apply { isDaemon = true; start() }

                    val payload =
                        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":1,"clientCapabilities":{"fs":{"readTextFile":false,"writeTextFile":false},"terminal":false}}}""" + "\n" +
                            """{"jsonrpc":"2.0","id":2,"method":"logout","params":{}}""" + "\n"
                    group.process.outputStream.write(payload.toByteArray(StandardCharsets.UTF_8))
                    group.process.outputStream.flush()
                    runCatching { group.process.outputStream.close() }

                    val deadline = System.currentTimeMillis() + timeoutMs
                    while (System.currentTimeMillis() < deadline && !confirmedRef.get() && errMsgRef.get() == null) {
                        if (!group.isAlive() && !readerThread.isAlive) break
                        kotlinx.coroutines.delay(50L)
                    }
                    val remainingMs = (deadline - System.currentTimeMillis()).coerceAtLeast(0L)
                    if (remainingMs > 0L && readerThread.isAlive && !confirmedRef.get() && errMsgRef.get() == null) {
                        readerThread.join(remainingMs)
                    }
                    errMsgRef.get()?.let { rpcErr ->
                        throw IOException("CLI logout 返回错误: $rpcErr")
                    }
                    if (!confirmedRef.get()) {
                        throw IOException("CLI logout 未在超时内返回确认响应")
                    }
                } finally {
                    group.terminateProcessGroup()
                }
            }
        }
    }
}
