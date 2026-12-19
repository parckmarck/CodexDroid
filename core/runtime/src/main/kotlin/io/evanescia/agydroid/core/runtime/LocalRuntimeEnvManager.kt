package io.evanescia.agydroid.core.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.system.Os
import android.system.OsConstants
import io.evanescia.agydroid.core.agent.facade.HostWorkspaceFacade
import io.evanescia.agydroid.core.agent.facade.LocalBinaryHostFacade
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.ProductProfile
import io.evanescia.agydroid.core.runtime.codex.CodexAuthManager
import io.evanescia.agydroid.core.runtime.codex.CodexLocalAuthHostFacade
import io.evanescia.agydroid.core.runtime.codex.CodexLocalRuntimeConnector
import io.evanescia.agydroid.core.runtime.codex.CodexModelHostFacade
import io.evanescia.agydroid.core.runtime.codex.CodexRuntimeInstaller
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Coordinates host environment preparation (`BootstrapInstaller`, isolated `loader-lib`
 * symlinks `libtalloc.so.2` & `libandroid-shmem.so`, `resolv.conf` generation, `shims/` deployment)
 * and executes live `proot` & ELF page-alignment diagnostics.
 */
abstract class LocalRuntimeEnvManager(
    context: Context,
    val profile: ProductProfile,
    val paths: RuntimePaths = RuntimePaths.fromAppDataDir(
        appDataDir = context.filesDir.parentFile ?: context.filesDir,
        nativeLibraryDir = context.applicationInfo.nativeLibraryDir,
    ),
    val bootstrapInstaller: BootstrapInstaller = BootstrapInstaller(paths),
    val commandBuilder: ProotCommandBuilder = ProotCommandBuilder(paths),
    secretStore: RuntimeSecretStore = AndroidEncryptedSecretStore(context),
    val networkProbe: NetworkProbe = NetworkProbe(),
) : CodexHostContainer<RuntimeSecretStore>(context, secretStore) {
    val codexRuntimeInstaller by lazy { CodexRuntimeInstaller(paths, secretStore, commandBuilder) }
    val codexAuthManager by lazy { CodexAuthManager(paths, secretStore) }

    @Volatile
    var terminalSessionCleanupHook: (suspend () -> Unit)? = null

    val codexLocalConnector by lazy {
        CodexLocalRuntimeConnector(
            paths = paths,
            secretStore = secretStore,
            commandBuilder = commandBuilder,
            codexRuntimeInstaller = codexRuntimeInstaller,
            codexAuthManager = codexAuthManager,
            localMcpServer = localMcpServer,
            prepareHostEnvHook = {
                check(hostFacade.engineOrchestrator.activeEngine.value.kind == EngineKind.CODEX_LOCAL) {
                    "请先切换到本地 Codex 引擎"
                }
                prepareHostDirectories()
                deployLoaderLibraries()
                deployShimsFromAssets()
                refreshResolvConf()
            },
            mountSdcardProvider = { StorageWorkspaceHelper.resolveEffectiveMountSdcard(context, secretStore) },
            workspaceDirProvider = { StorageWorkspaceHelper.resolveEffectiveWorkspaceHostDir(context, paths, secretStore) },
        )
    }
    val localCodexEngine by lazy { codexLocalConnector.createLocalEngine(emergencyStopTelemetry = null) }

    protected open fun studioBinding(): HostEngineBinding? = null
    protected open fun studioBinary(): LocalBinaryHostFacade? = null

    final override val hostFacade: HostWorkspaceFacade by lazy {
        val localRuntime = AgyLocalRuntimeHostFacade(this, context, studioBinary())
        MultiEngineHostWorkspaceFacade(
            productProfile = profile,
            store = secretStore,
            engines = listOfNotNull(
                studioBinding(),
                HostEngineBinding(
                    localCodexEngine,
                    CodexLocalAuthHostFacade(codexAuthManager, localCodexEngine, secretStore) {
                        localRuntime.workspaceSettings().effectiveWorkspacePath
                    },
                    CodexModelHostFacade(localCodexEngine, secretStore),
                ),
                remoteBinding(),
            ),
            localRuntime = localRuntime,
            deviceControl = deviceControl,
        )
    }

    open fun prepareTerminalSession() {
        codexAuthManager.resolveEffectiveSessionEnv()
    }

    open fun terminalInvocation(workspaceDir: File, mountSdcard: Boolean): ProotCommandBuilder.ProotInvocation {
        return commandBuilder.buildShellSessionCommand(
            workspaceDir = workspaceDir, mountSdcard = mountSdcard, httpProxy = secretStore.httpProxyUrl,
            codexEnv = codexAuthManager.resolveEffectiveSessionEnv(),
        )
    }

    suspend fun runFourChannelProbe(
        httpProxyUrl: String? = secretStore.httpProxyUrl,
        browserExplicitlyVerified: Boolean = false,
    ): NetworkProbe.FourChannelReport {
        val runtimeInstalled = bootstrapInstaller.isInstalled(LOCKED_BOOTSTRAP_VERSION)
        return networkProbe.probeAll(
            httpProxyUrl = httpProxyUrl,
            systemVpnActive = NetworkProbe.isSystemVpnActive(context),
            cliProbeRunner = if (runtimeInstalled) NetworkProbe.createProotCliRunner(this) else null,
            loopbackInnerRunner = if (runtimeInstalled) NetworkProbe.createProotLoopbackRunner(this) else null,
            browserExplicitlyVerified = browserExplicitlyVerified,
        )
    }
    data class CommandResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val timedOut: Boolean = false,
    )

    data class RuntimeDiagnosticReport(
        val deviceModel: String,
        val sdkInt: Int,
        val primaryAbi: String,
        val kernelPageSizeBytes: Long,
        val bootstrapVersion: String,
        val prootVersionBanner: String,
        val elfReports: List<ElfAlignmentInspector.ElfAlignmentReport>,
        val uidOutput: String,
        val ldLibraryPathInsideProot: String,
        val aptVersionOutput: String,
    ) {
        val isNativeArm64Host: Boolean
            get() = primaryAbi == "arm64-v8a"

        val isNonRootUid: Boolean
            get() {
                val uid = uidOutput.trim().toLongOrNull()
                return uid != null && uid > 0L
            }

        val isLdLibraryPathClean: Boolean
            get() = ldLibraryPathInsideProot.trim().isEmpty()

        fun summary(): String = buildString {
            appendLine("$deviceModel · API $sdkInt · $primaryAbi · ${kernelPageSizeBytes / 1024} KB 页")
            appendLine("底座：$bootstrapVersion")
            appendLine("proot：$prootVersionBanner")
            if (!isNativeArm64Host) {
                appendLine("当前设备不支持原生 ARM64，已跳过底座命令。")
            } else {
                appendLine("UID：${uidOutput.trim()}（${if (isNonRootUid) "普通用户" else "异常"}）")
                appendLine("动态库路径：${if (isLdLibraryPathClean) "已清理" else ldLibraryPathInsideProot}")
                appendLine(aptVersionOutput.lineSequence().firstOrNull().orEmpty())
            }
            appendLine("ELF 页对齐：")
            elfReports.forEach { r ->
                val hexAlign = "0x" + r.minLoadAlignment.toString(16)
                appendLine("${r.fileName}：$hexAlign（${if (r.isCompatibleWithKernelPageSize(kernelPageSizeBytes)) "兼容" else "不兼容"}）")
            }
        }
    }

    suspend fun ensureRuntimeReady(forceReset: Boolean = false): BootstrapInstaller.InstallSummary =
        withContext(Dispatchers.IO) {
            val openZip = { context.assets.open(BOOTSTRAP_ASSET_NAME) }
            val openCert = { context.assets.open(CACERT_ASSET_NAME) }

            val summary = if (forceReset) {
                val orchestrator = hostFacade.engineOrchestrator
                orchestrator.withActiveEngine {
                    terminalSessionCleanupHook?.invoke()
                    orchestrator.availableKinds.filter { it.isLocal }.forEach { kind ->
                        orchestrator.engineFor(kind)?.disconnect("正在重置运行时底座...")
                    }
                    bootstrapInstaller.resetRuntimePreservingUserData(
                        bootstrapVersion = LOCKED_BOOTSTRAP_VERSION,
                        openBootstrapZip = openZip,
                        openCaCertPem = openCert,
                    )
                }
            } else {
                bootstrapInstaller.installIfNeeded(
                    bootstrapVersion = LOCKED_BOOTSTRAP_VERSION,
                    openBootstrapZip = openZip,
                    openCaCertPem = openCert,
                )
            }

            prepareHostDirectories()
            deployLoaderLibraries()
            deployShimsFromAssets()
            refreshResolvConf()
            summary
        }

    fun prepareHostDirectories() {
        listOf(
            paths.cacheDir,
            paths.aptArchivesPartialDir,
            File(paths.termuxCompatRootDir, "files/usr"),
            File(paths.termuxCompatRootDir, "files/home"),
            File(paths.termuxCompatRootDir, "cache"),
            paths.homeDir,
            paths.defaultWorkspaceDir,
            paths.codexHomeDir,
            paths.acpLogFile.parentFile.takeIf { profile == ProductProfile.STUDIO_DUAL_ENGINE },
            paths.binDir,
            paths.codexBackupDir,
            paths.runDir,
            paths.tmpStagingDir,
            paths.shimsDir,
            paths.loaderLibDir,
            paths.usrTmpDir,
        ).filterNotNull().forEach { dir ->
            dir.mkdirs()
        }
        setOwnerRwxOnly(paths.usrTmpDir)
    }

    /**
     * Populates `files/loader-lib/` exclusively with `libtalloc.so.2` and `libandroid-shmem.so`
     * pointing to `applicationInfo.nativeLibraryDir` so `libproot.so` resolves its `DT_NEEDED` libraries.
     */
    fun deployLoaderLibraries() {
        paths.loaderLibDir.mkdirs()
        linkOrCopyNativeLib(paths.libtallocNativeSo, paths.loaderLibTalloc2)
        linkOrCopyNativeLib(paths.libandroidShmemNativeSo, paths.loaderLibShmem)
    }

    fun deployShimsFromAssets() {
        paths.shimsDir.mkdirs()
        for (shimName in RuntimePaths.shimNames(profile)) {
            val dest = File(paths.shimsDir, shimName)
            context.assets.open("shims/$shimName").use { input ->
                dest.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            setOwnerRwxOnly(dest)
        }
        val profileDDir = File(paths.usrDir, "etc/profile.d")
        if (profileDDir.isDirectory || profileDDir.mkdirs()) {
            val shimPathGuard = File(profileDDir, "99-agydroid-path.sh")
            shimPathGuard.writeText(
                """
                # Keep the host shims ahead of usr/bin across interactive login shells.
                if [ -n "${'$'}{AGY_APP_FILES_DIR:-}" ] && [ -d "${'$'}AGY_APP_FILES_DIR/shims" ]; then
                    case ":${'$'}PATH:" in
                        *":${'$'}AGY_APP_FILES_DIR/shims:"*) ;;
                        *) export PATH="${'$'}AGY_APP_FILES_DIR/shims:${'$'}PATH" ;;
                    esac
                fi
                PS1='[${if (profile == ProductProfile.CODEX_STANDALONE_FULL) "CodexDroid" else "AgyDroid Studio"} \w]\$ '
                """.trimIndent() + "\n",
                StandardCharsets.UTF_8,
            )
        }
    }

    fun refreshResolvConf() {
        val dnsServers = queryActiveDnsLiterals(context)
        val content = buildResolvConfContent(dnsServers)
        paths.resolvConfFile.parentFile?.mkdirs()
        paths.resolvConfFile.writeText(content, StandardCharsets.UTF_8)
    }

    suspend fun runHostBinaryShortCommand(
        command: List<String>,
        environment: Map<String, String>,
        workingDir: File = paths.defaultWorkspaceDir,
        timeoutSeconds: Long = 30L,
    ): CommandResult = withContext(Dispatchers.IO) {
        val group = ProcessGroupLauncher.startInNewProcessGroup(command, environment, workingDir)
        val process = group.process
        val stdoutRef = AtomicReference("")
        val stderrRef = AtomicReference("")
        val outReader = Thread {
            runCatching {
                stdoutRef.set(readBoundedCommandOutput(process.inputStream))
            }
        }.apply { isDaemon = true; start() }
        val errReader = Thread {
            runCatching {
                stderrRef.set(readBoundedCommandOutput(process.errorStream))
            }
        }.apply { isDaemon = true; start() }

        val finished = try {
            process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        } finally {
            group.terminateProcessGroup(gracePeriodMs = 0)
        }
        if (!finished) {
            outReader.join(1000L)
            errReader.join(1000L)
            return@withContext CommandResult(
                exitCode = -1,
                stdout = stdoutRef.get(),
                stderr = "Command timed out after ${timeoutSeconds}s\n${stderrRef.get()}",
                timedOut = true,
            )
        }
        outReader.join(2000L)
        errReader.join(2000L)
        CommandResult(
            exitCode = process.exitValue(),
            stdout = stdoutRef.get(),
            stderr = stderrRef.get(),
        )
    }

    suspend fun runProotShortCommand(
        innerArgs: List<String>,
        timeoutSeconds: Long = 60L,
        httpProxy: String? = null,
    ): CommandResult {
        refreshResolvConf()
        val invocation = commandBuilder.buildExecCommand(
            innerArgs = innerArgs,
            httpProxy = httpProxy,
        )
        return runHostBinaryShortCommand(
            command = invocation.command,
            environment = invocation.environment,
            workingDir = invocation.workingDirectory,
            timeoutSeconds = timeoutSeconds,
        )
    }

    suspend fun runRuntimeDiagnostics(): RuntimeDiagnosticReport =
        withContext(Dispatchers.IO) {
            ensureRuntimeReady(forceReset = false)

            val primaryAbi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
            val pageSize = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }.getOrDefault(4096L)
            val elfTargets = listOfNotNull(
                paths.libprootBinary.takeIf { it.isFile },
                paths.libprootLoaderBinary.takeIf { it.isFile },
                paths.libtallocNativeSo.takeIf { it.isFile },
                paths.libandroidShmemNativeSo.takeIf { it.isFile },
                File(paths.usrDir, "bin/bash").takeIf { it.isFile },
                File(paths.usrDir, "bin/apt").takeIf { it.isFile },
                paths.agyBinary.takeIf { profile == ProductProfile.STUDIO_DUAL_ENGINE && it.isFile },
                paths.codexBinary.takeIf { it.isFile },
                paths.codexCodeModeHostBinary.takeIf { it.isFile },
            )
            val elfReports = elfTargets.map { ElfAlignmentInspector.inspect(it) }

            val prootVerRes = runHostBinaryShortCommand(
                command = listOf(paths.libprootBinary.path, "--version"),
                environment = mapOf(
                    "LD_LIBRARY_PATH" to paths.loaderLibDir.path,
                    "PROOT_TMP_DIR" to paths.usrTmpDir.path,
                    "PROOT_NO_SECCOMP" to "1",
                ),
                timeoutSeconds = 10L,
            )
            val prootBanner = parseProotVersion(prootVerRes.stdout + "\n" + prootVerRes.stderr)
                ?: "exit=${prootVerRes.exitCode}"

            if (primaryAbi != "arm64-v8a") {
                return@withContext RuntimeDiagnosticReport(
                    deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
                    sdkInt = Build.VERSION.SDK_INT,
                    primaryAbi = primaryAbi,
                    kernelPageSizeBytes = pageSize,
                    bootstrapVersion = LOCKED_BOOTSTRAP_VERSION,
                    prootVersionBanner = prootBanner,
                    elfReports = elfReports,
                    uidOutput = "SKIPPED_NON_ARM64_HOST($primaryAbi)",
                    ldLibraryPathInsideProot = "",
                    aptVersionOutput = "SKIPPED_NON_ARM64_HOST($primaryAbi)",
                )
            }

            val shBin = "${RuntimePaths.TERMUX_PREFIX}/bin/sh"
            val uidRes = runProotShortCommand(listOf(shBin, "-c", "id -u"), timeoutSeconds = 20L)
            val ldRes = runProotShortCommand(
                listOf(shBin, "-c", "printf '%s' \"\${LD_LIBRARY_PATH:-}\""),
                timeoutSeconds = 20L,
            )
            val aptVerRes = runProotShortCommand(
                listOf("${RuntimePaths.TERMUX_PREFIX}/bin/apt", "--version"),
                timeoutSeconds = 20L,
            )
            RuntimeDiagnosticReport(
                deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
                sdkInt = Build.VERSION.SDK_INT,
                primaryAbi = primaryAbi,
                kernelPageSizeBytes = pageSize,
                bootstrapVersion = LOCKED_BOOTSTRAP_VERSION,
                prootVersionBanner = prootBanner,
                elfReports = elfReports,
                uidOutput = if (uidRes.exitCode == 0) uidRes.stdout else "ERR(${uidRes.exitCode}): ${uidRes.stderr}",
                ldLibraryPathInsideProot = if (ldRes.exitCode == 0) ldRes.stdout else "检测失败",
                aptVersionOutput = if (aptVerRes.exitCode == 0) aptVerRes.stdout else "ERR(${aptVerRes.exitCode}): ${aptVerRes.stderr}",
            )
        }

    companion object {
        internal fun parseProotVersion(output: String): String? =
            Regex("""(?<![\d.])\d+(?:\.\d+){2,3}(?![\d.])""").find(output)?.value

        internal fun readBoundedCommandOutput(stream: java.io.InputStream): String =
            stream.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                val buffer = CharArray(8192)
                val result = StringBuilder()
                // Keep draining after the cap so a verbose child cannot block on a full pipe.
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    result.append(buffer, 0, minOf(count, 64 * 1024 - result.length))
                }
                result.toString()
            }

        const val BOOTSTRAP_ASSET_NAME = "bootstrap-aarch64.zip"
        const val CACERT_ASSET_NAME = "cacert.pem"
        const val LOCKED_BOOTSTRAP_VERSION = "bootstrap-2026.11.15-r1+apt.android-7"

        internal fun buildResolvConfContent(systemDnsServers: List<String>): String {
            val servers = LinkedHashSet<String>()
            systemDnsServers
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.contains('%') }
                .forEach { servers.add(it) }
            servers.add("8.8.8.8")
            servers.add("1.1.1.1")
            return servers.joinToString(separator = "\n", postfix = "\n") { "nameserver $it" }
        }

        private fun queryActiveDnsLiterals(context: Context): List<String> =
            runCatching {
                val cm = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
                val net = cm.activeNetwork ?: return emptyList()
                val props = cm.getLinkProperties(net) ?: return emptyList()
                props.dnsServers.mapNotNull { it.hostAddress }
            }.getOrDefault(emptyList())

        private fun linkOrCopyNativeLib(sourceSo: File, destLinkOrFile: File) {
            if (!sourceSo.isFile) return
            Files.deleteIfExists(destLinkOrFile.toPath())
            runCatching {
                Files.createSymbolicLink(destLinkOrFile.toPath(), Paths.get(sourceSo.absolutePath))
            }.onFailure {
                sourceSo.copyTo(destLinkOrFile, overwrite = true)
                setOwnerRwxOnly(destLinkOrFile)
            }
        }

        private fun setOwnerRwxOnly(file: File) {
            runCatching {
                Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rwx------"))
            }.onFailure {
                file.setReadable(true, true)
                file.setWritable(true, true)
                file.setExecutable(true, true)
            }
        }
    }
}
