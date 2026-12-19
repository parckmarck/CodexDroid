package io.evanescia.agydroid.core.runtime.codex

import android.os.StatFs
import android.system.Os
import android.system.OsConstants
import io.evanescia.agydroid.core.runtime.SourceTrustLevel
import io.evanescia.agydroid.core.runtime.computeFileHashHex
import io.evanescia.agydroid.core.runtime.BootstrapInstaller
import io.evanescia.agydroid.core.runtime.ElfAlignmentInspector
import io.evanescia.agydroid.core.runtime.InMemoryRuntimeSecretStore
import io.evanescia.agydroid.core.runtime.InsufficientStorageException
import io.evanescia.agydroid.core.runtime.ProotCommandBuilder
import io.evanescia.agydroid.core.runtime.RiskConsentRequiredException
import io.evanescia.agydroid.core.runtime.RuntimePaths
import io.evanescia.agydroid.core.runtime.RuntimeSecretStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.PosixFilePermissions

class CodexRuntimeValidationException(
    message: String,
    val rolledBackToBackup: Boolean = false,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

data class PairedElfReport(
    val codexReport: ElfAlignmentInspector.ElfAlignmentReport,
    val codeModeHostReport: ElfAlignmentInspector.ElfAlignmentReport,
) {
    fun isCompatibleWithKernelPageSize(kernelPageSizeBytes: Long): Boolean =
        kernelPageSizeBytes > 0 &&
            codexReport.isCompatibleWithKernelPageSize(kernelPageSizeBytes) &&
            codeModeHostReport.isCompatibleWithKernelPageSize(kernelPageSizeBytes)
}

class OfflineCodexImportCandidate internal constructor(
    val stagingDir: File,
    val sourceLabel: String,
    val codexSha256: String,
    val codeModeHostSha256: String,
    val elfReport: PairedElfReport,
) {
    val codexFile = stagingDir.resolve("codex")
    val codeModeHostFile = stagingDir.resolve("codex-code-mode-host")
    val trustLevel = SourceTrustLevel.UNVERIFIED_CUSTOM_IMPORT_REQUIRES_RISK_CONSENT
    val untrustedWarningBanner = "未验证来源（无官方签名或可信哈希源）：请核对两个文件的实际 SHA-256，确认来源可信后再继续。"
}

data class CodexInstallResult(
    val elfReport: PairedElfReport,
    val smokeOutcome: CodexSmokeOutcome,
    val backedUpPreviousPair: Boolean,
)

fun interface AptInstallRunner {
    suspend fun run(invocation: ProotCommandBuilder.ProotInvocation): Int
}

private fun File.isBinary() = Files.isRegularFile(toPath(), NOFOLLOW_LINKS) && length() > 0L
internal fun File.isExecutableBinary() = isBinary() && canExecute()
private fun File.sha256() = computeFileHashHex(this, "SHA-256")

class CodexRuntimeInstaller(
    private val paths: RuntimePaths,
    private val secretStore: RuntimeSecretStore = InMemoryRuntimeSecretStore(),
    private val commandBuilder: ProotCommandBuilder = ProotCommandBuilder(paths),
    private val availableBytesProvider: (File) -> Long = { StatFs(it.path).availableBytes },
    private val kernelPageSizeProvider: () -> Long = {
        runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }.getOrDefault(ElfAlignmentInspector.PAGE_SIZE_4KB)
    },
    private val smokeTester: CodexSmokeTester = createProotSmokeTester(paths, commandBuilder),
    private val aptInstallRunner: AptInstallRunner = AptInstallRunner { runAptProcess(it) },
    private val tarXzExtractor: TarXzExtractor? = null,
) {
    private val mutationMutex = Mutex()
    private val activeDir = requireNotNull(paths.codexBinary.parentFile)
    private val failedUpdate = paths.runDir.resolve("codex-update-failed.tx")
    private val needsRecovery get() = !Files.notExists(failedUpdate.toPath(), NOFOLLOW_LINKS)
    private val mutationLock = paths.runDir.resolve("codex-mutation.lock")
    private val readers = paths.runDir.resolve("codex-readers")
    private val names = listOf(paths.codexBinary.name, paths.codexCodeModeHostBinary.name)

    fun requiredFreeBytes(): Long =
        if (paths.agyBinary.isFile) MIN_FREE_BYTES_DUAL_ENGINE else MIN_FREE_BYTES_CODEX_ONLY

    fun checkStorageSpaceOrThrow() {
        paths.filesDir.mkdirs()
        val available = availableBytesProvider(paths.filesDir)
        val required = requiredFreeBytes()
        if (available < required) throw InsufficientStorageException(available, required)
    }

    private fun hasPair() =
        paths.codexBinary.isExecutableBinary() && paths.codexCodeModeHostBinary.isExecutableBinary()

    fun isInstalled(): Boolean = !mutationMutex.isLocked &&
        (Files.notExists(mutationLock.toPath(), NOFOLLOW_LINKS) || deadOwner() != null) &&
        !needsRecovery && hasPair()

    fun canRollback(): Boolean = paths.codexBackupBinary.isBinary() && paths.codexBackupCodeModeHostBinary.isBinary()

    fun inspectBinaryPair(codexFile: File, codeModeHostFile: File): PairedElfReport {
        fun inspect(file: File): ElfAlignmentInspector.ElfAlignmentReport {
            if (!file.isBinary()) throw CodexRuntimeValidationException("Missing or empty ${file.name}")
            val report = try {
                ElfAlignmentInspector.inspect(file)
            } catch (e: Exception) {
                throw CodexRuntimeValidationException("Cannot inspect ${file.name}", cause = e)
            }
            if (!report.isArm64 || report.loadSegmentAlignments.isEmpty()) {
                throw CodexRuntimeValidationException("Invalid AArch64 ELF64: ${file.name}")
            }
            return report
        }
        return PairedElfReport(inspect(codexFile), inspect(codeModeHostFile))
    }

    private suspend fun verify(dir: File, proxy: String?, backedUp: Boolean = false): CodexInstallResult {
        val cli = dir.resolve(paths.codexBinary.name)
        val host = dir.resolve(paths.codexCodeModeHostBinary.name)
        val report = inspectBinaryPair(cli, host)
        if (!report.isCompatibleWithKernelPageSize(kernelPageSizeProvider())) {
            throw CodexRuntimeValidationException("Incompatible Codex ELF page alignment")
        }
        if (!cli.isExecutableBinary() || !host.isExecutableBinary()) {
            throw CodexRuntimeValidationException("Both Codex binaries must be executable")
        }
        val outcome = try {
            smokeTester.runSmokeTest(cli, proxy)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw CodexRuntimeValidationException("Unable to run Codex smoke test", cause = e)
        }
        if (!outcome.passed || !cli.isExecutableBinary() || !host.isExecutableBinary()) {
            throw CodexRuntimeValidationException("Codex smoke test failed: ${outcome.failureReason}")
        }
        return CodexInstallResult(report, outcome, backedUp)
    }

    // The terminal shim cannot participate in mutationMutex. Only reclaim a lock by
    // removing its specific dead owner's entry; never recursively delete a competing lock.
    private fun deadOwner(): File? {
        if (!Files.isDirectory(mutationLock.toPath(), NOFOLLOW_LINKS) || !mutationLock.canWrite()) return null
        return mutationLock.listFiles()?.singleOrNull()?.takeIf(::isDeadOwner)
    }

    private fun isDeadOwner(owner: File): Boolean {
        val pid = owner.name.toIntOrNull() ?: return false
        return pid > 0 && pid.toString() == owner.name && Files.isRegularFile(owner.toPath(), NOFOLLOW_LINKS) &&
            Files.notExists(File("/proc/$pid").toPath())
    }

    private fun requireNoReaders() {
        if (Files.notExists(readers.toPath(), NOFOLLOW_LINKS)) return
        if (Files.isSymbolicLink(readers.toPath())) throw IOException("Unsafe Codex reader directory")
        for (reader in readers.listFiles() ?: throw IOException("Cannot inspect Codex readers")) {
            if (isDeadOwner(reader)) Files.deleteIfExists(reader.toPath())
            else if (!Files.notExists(reader.toPath(), NOFOLLOW_LINKS)) throw IOException("Codex is busy: active reader")
        }
    }

    private fun acquireMutationLock(): File {
        paths.runDir.mkdirs()
        val pid = File("/proc/self").canonicalFile.name
        if (!mutationLock.mkdir()) {
            if (deadOwner()?.delete() != true || !mutationLock.delete() || !mutationLock.mkdir()) {
                throw IOException("Codex mutation lock is busy")
            }
        }
        return mutationLock.resolve(pid).also { owner ->
            try {
                Files.createFile(owner.toPath())
            } catch (e: IOException) {
                mutationLock.delete()
                throw e
            }
        }
    }

    private suspend fun <T> mutate(launching: Boolean = false, block: suspend () -> T): T = withContext(Dispatchers.IO) {
        if (!launching) mutationMutex.lock()
        else if (!mutationMutex.tryLock()) throw CodexRuntimeValidationException("Codex update in progress")
        try {
            val owner = acquireMutationLock()
            try {
                if (!launching || needsRecovery) requireNoReaders()
                block()
            } finally {
                Files.deleteIfExists(owner.toPath())
                Files.deleteIfExists(mutationLock.toPath())
            }
        } finally {
            mutationMutex.unlock()
        }
    }

    suspend fun ensureHealthyOrRecover(httpProxyUrl: String? = secretStore.httpProxyUrl, launch: () -> Unit = {}) {
        try {
            mutate(launching = true) {
                if (needsRecovery && !rollbackPairedBackupLocked(httpProxyUrl)) {
                    throw CodexRuntimeValidationException("Cannot recover the last verified Codex pair")
                }
                if (!hasPair()) throw CodexRuntimeValidationException("Codex and codex-code-mode-host must both be installed")
                launch()
            }
        } catch (e: IOException) {
            throw CodexRuntimeValidationException("Cannot launch Codex: ${e.message}", cause = e)
        }
    }

    suspend fun backupCurrentPairIfHealthy(httpProxyUrl: String? = secretStore.httpProxyUrl): Boolean =
        mutate { backupCurrentPairLocked(httpProxyUrl) }

    internal suspend fun verifyInstalledPair(httpProxyUrl: String?): CodexInstallResult =
        mutate { verify(activeDir, httpProxyUrl) }

    private suspend fun backupCurrentPairLocked(proxy: String?): Boolean {
        if (!hasPair() || needsRecovery) return false
        try {
            verify(activeDir, proxy)
        } catch (_: CodexRuntimeValidationException) {
            return false
        }
        val staged = stageCopy(activeDir)
        try {
            swapPair(staged, paths.codexBackupDir) {
                check(canRollback()) { "Incomplete Codex backup" }
            }
            return true
        } finally {
            BootstrapInstaller.deleteTreeNoFollow(staged)
        }
    }

    suspend fun rollbackPairedBackup(httpProxyUrl: String? = secretStore.httpProxyUrl): Boolean =
        mutate { rollbackPairedBackupLocked(httpProxyUrl) }

    private suspend fun rollbackPairedBackupLocked(proxy: String?): Boolean {
        if (!canRollback()) return false
        return try {
            val staged = stageCopy(paths.codexBackupDir)
            try {
                verify(staged, proxy)
                swapPair(staged, activeDir) {
                    verify(activeDir, proxy)
                    Files.deleteIfExists(failedUpdate.toPath())
                }
                true
            } finally {
                BootstrapInstaller.deleteTreeNoFollow(staged)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: CodexRuntimeValidationException) {
            false
        } catch (_: IOException) {
            false
        } catch (e: IllegalStateException) {
            throw CodexRuntimeValidationException("Cannot restore the verified Codex pair", cause = e)
        }
    }

    private fun markUpdate() {
        if (!failedUpdate.createNewFile() && !Files.isRegularFile(failedUpdate.toPath(), NOFOLLOW_LINKS)) {
            throw IOException("Unsafe Codex update marker")
        }
    }

    suspend fun installViaTermuxApt(httpProxyUrl: String? = secretStore.httpProxyUrl): CodexInstallResult = mutate {
        checkStorageSpaceOrThrow()
        val backedUp = backupCurrentPairLocked(httpProxyUrl)
        markUpdate()
        try {
            val exitCode = aptInstallRunner.run(commandBuilder.buildTermuxAptInstallCodexCommand(httpProxyUrl))
            if (exitCode != 0) throw CodexRuntimeValidationException("Termux apt failed (exit=$exitCode)")
            verify(activeDir, httpProxyUrl, backedUp).also { Files.deleteIfExists(failedUpdate.toPath()) }
        } catch (e: Exception) {
            val restored = withContext(NonCancellable) { rollbackPairedBackupLocked(httpProxyUrl) }
            if (e is CancellationException) throw e
            throw CodexRuntimeValidationException("Codex apt installation failed", restored, e)
        }
    }

    suspend fun inspectOfflineArchive(
        archiveFile: File,
        sourceLabel: String = archiveFile.name,
    ): OfflineCodexImportCandidate = withContext(Dispatchers.IO) {
        val staged = newTempDir("codex-import-")
        try {
            CodexOfflineArchive.extract(archiveFile, staged, tarXzExtractor)
            val cli = staged.resolve(paths.codexBinary.name)
            val host = staged.resolve(paths.codexCodeModeHostBinary.name)
            val report = inspectBinaryPair(cli, host)
            OfflineCodexImportCandidate(staged, sourceLabel, cli.sha256(), host.sha256(), report)
        } catch (e: Exception) {
            BootstrapInstaller.deleteTreeNoFollow(staged)
            if (e is CancellationException || e is CodexRuntimeValidationException) throw e
            throw CodexRuntimeValidationException("Cannot extract Codex pair: ${e.message}", cause = e)
        }
    }

    fun discardOfflineCandidate(candidate: OfflineCodexImportCandidate) {
        require(candidate.stagingDir.parentFile == paths.tmpStagingDir && candidate.stagingDir.name.startsWith("codex-import-"))
        BootstrapInstaller.deleteTreeNoFollow(candidate.stagingDir)
    }

    suspend fun installFromOfflineCandidate(
        candidate: OfflineCodexImportCandidate,
        riskAccepted: Boolean,
        httpProxyUrl: String? = secretStore.httpProxyUrl,
    ): CodexInstallResult {
        if (!riskAccepted) {
            withContext(Dispatchers.IO) { discardOfflineCandidate(candidate) }
            throw RiskConsentRequiredException()
        }
        return mutate { installOfflineLocked(candidate, httpProxyUrl) }
    }

    private suspend fun installOfflineLocked(
        candidate: OfflineCodexImportCandidate,
        httpProxyUrl: String?,
    ): CodexInstallResult {
        val staged = candidate.stagingDir
        require(staged.parentFile == paths.tmpStagingDir && staged.name.startsWith("codex-import-"))
        return try {
            checkStorageSpaceOrThrow()
            if (!Files.isDirectory(staged.toPath(), NOFOLLOW_LINKS)) {
                throw CodexRuntimeValidationException("Missing offline staging directory")
            }
            fun checkHashes() {
                if (!candidate.codexFile.isBinary() || !candidate.codeModeHostFile.isBinary() ||
                    candidate.codexFile.sha256() != candidate.codexSha256 ||
                    candidate.codeModeHostFile.sha256() != candidate.codeModeHostSha256
                ) throw CodexRuntimeValidationException("Offline Codex pair changed after inspection")
            }
            checkHashes()
            names.forEach { setExecutable(staged.resolve(it)) }
            verify(staged, httpProxyUrl)
            val backedUp = backupCurrentPairLocked(httpProxyUrl)
            checkHashes()
            markUpdate()
            try {
                swapPair(staged, activeDir, originalVerified = backedUp) {
                    verify(activeDir, httpProxyUrl, backedUp).also { Files.deleteIfExists(failedUpdate.toPath()) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e !is CodexRuntimeValidationException && e !is IOException) throw e
                // swapPair has already restored the originals. Prefer a verified backup over a broken original.
                val restored = backedUp || rollbackPairedBackupLocked(httpProxyUrl)
                throw CodexRuntimeValidationException("Offline Codex installation failed", restored, e)
            }
        } finally {
            discardOfflineCandidate(candidate)
        }
    }

    private fun newTempDir(prefix: String): File {
        paths.tmpStagingDir.mkdirs()
        return Files.createTempDirectory(paths.tmpStagingDir.toPath(), prefix).toFile()
    }

    private fun stageCopy(source: File): File {
        val staged = newTempDir("codex-copy-")
        try {
            for (name in names) {
                val original = source.resolve(name)
                if (!original.isBinary()) throw CodexRuntimeValidationException("Missing $name")
                val copy = staged.resolve(name)
                Files.copy(original.toPath(), copy.toPath(), NOFOLLOW_LINKS)
                if (!copy.isBinary() || copy.length() != original.length()) throw IOException("Incomplete $name copy")
                setExecutable(copy)
            }
            return staged
        } catch (e: Throwable) {
            BootstrapInstaller.deleteTreeNoFollow(staged)
            throw e
        }
    }

    // usr/bin is shared with apt. Withdraw the CLI first and publish it last, never alongside
    // the other generation's host. Undo the successful atomic renames in reverse on any failure.
    private suspend fun <T> swapPair(
        staged: File,
        target: File,
        originalVerified: Boolean = false,
        validate: suspend () -> T,
    ): T {
        target.mkdirs()
        if (!Files.isDirectory(target.toPath(), NOFOLLOW_LINKS)) throw IOException("Unsafe Codex target directory")
        val previous = newTempDir("codex-previous-")
        val moves = mutableListOf<Pair<File, File>>()
        fun move(from: File, to: File) {
            Files.move(from.toPath(), to.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            moves.add(Pair(from, to))
        }
        var keepPrevious = false
        try {
            for (name in names) {
                val old = target.resolve(name)
                if (Files.exists(old.toPath(), NOFOLLOW_LINKS)) {
                    if (!Files.isRegularFile(old.toPath(), NOFOLLOW_LINKS)) throw IOException("Unsafe target: $name")
                    move(old, previous.resolve(name))
                }
            }
            for (name in names.asReversed()) move(staged.resolve(name), target.resolve(name))
            return validate()
        } catch (failure: Throwable) {
            for ((from, to) in moves.asReversed()) {
                try {
                    if (from.parentFile == staged) Files.deleteIfExists(to.toPath())
                    else Files.move(to.toPath(), from.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                } catch (restore: IOException) {
                    keepPrevious = true
                    failure.addSuppressed(restore)
                    // Do not republish the previous CLI if its host could not be restored.
                    break
                }
            }
            if (keepPrevious) throw IllegalStateException("Codex recovery copies retained in $previous", failure)
            if (originalVerified) Files.deleteIfExists(failedUpdate.toPath())
            throw failure
        } finally {
            if (!keepPrevious) BootstrapInstaller.deleteTreeNoFollow(previous)
        }
    }

    companion object {
        const val MIN_FREE_BYTES_CODEX_ONLY = 600L * 1024L * 1024L
        const val MIN_FREE_BYTES_DUAL_ENGINE = 1024L * 1024L * 1024L
        const val SMOKE_TEST_TIMEOUT_SECONDS = 10L

        private fun setExecutable(file: File) {
            Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rwx------"))
        }

        fun createProotSmokeTester(
            paths: RuntimePaths,
            commandBuilder: ProotCommandBuilder = ProotCommandBuilder(paths),
        ): CodexSmokeTester = CodexSmokeTester { cli, proxy ->
            runOpenStdinCodexSmokeTest(cli) { args ->
                commandBuilder.buildExecCommand(
                    innerArgs = args,
                    httpProxy = proxy,
                    extraEnv = mapOf("CODEX_HOME" to paths.codexHomeDir.path),
                )
            }
        }
    }
}
