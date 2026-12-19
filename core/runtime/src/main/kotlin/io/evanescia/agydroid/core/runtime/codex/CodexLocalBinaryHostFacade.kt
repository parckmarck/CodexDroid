package io.evanescia.agydroid.core.runtime.codex

import io.evanescia.agydroid.core.agent.facade.BinaryInstallResult
import io.evanescia.agydroid.core.agent.facade.BinaryMetadata
import io.evanescia.agydroid.core.agent.facade.CustomImportCandidate
import io.evanescia.agydroid.core.agent.facade.LocalBinaryHostFacade
import io.evanescia.agydroid.core.runtime.computeFileHashHex
import io.evanescia.agydroid.core.runtime.ElfAlignmentInspector.PAGE_SIZE_16KB
import io.evanescia.agydroid.core.runtime.RuntimePaths
import io.evanescia.agydroid.core.runtime.RuntimeSecretStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

class CodexLocalBinaryHostFacade(
    private val installer: CodexRuntimeInstaller,
    private val paths: RuntimePaths,
    private val store: RuntimeSecretStore,
    private val beforeMutate: suspend () -> Unit,
) : LocalBinaryHostFacade {
    override val displayName = "Codex CLI (codex + codex-code-mode-host)"
    override val backupLabel = "codex 配对备份"
    override val officialInstallActionLabel = "通过 Termux apt 一键安装 Codex"
    override val officialUpgradeActionLabel = "通过 Termux apt 升级 Codex"
    override val officialInstallConsentText: String? = null
    override val customImportActionLabel = "离线导入 .deb / .tar.gz"

    // Settings polls synchronously. Never hash a large binary on the UI thread.
    @Volatile private var lastInstall: Pair<List<Long>, BinaryMetadata>? = null
    private fun pairStamp() = listOf(paths.codexBinary, paths.codexCodeModeHostBinary)
        .flatMap { listOf(it.lastModified(), it.length()) }

    override fun isInstalled() = installer.isInstalled()
    override fun canRollback() = installer.canRollback()
    override fun activeMetadata() = lastInstall?.takeIf { isInstalled() && it.first == pairStamp() }?.second

    override suspend fun installFromOfficialRelease(onProgress: (Long, Long) -> Unit): BinaryInstallResult {
        beforeMutate()
        lastInstall = null
        return installer.installViaTermuxApt(store.httpProxyUrl).toHostResult(official = true)
    }

    private suspend fun CodexInstallResult.toHostResult(official: Boolean) = withContext(Dispatchers.IO) {
        val version = smokeOutcome.versionOutput.trim().lineSequence().first().ifBlank {
            if (official) "codex-termux-apt" else "codex-offline"
        }
        val metadata = BinaryMetadata(version, computeFileHashHex(paths.codexBinary, "SHA-256"), official)
        lastInstall = pairStamp() to metadata
        BinaryInstallResult(metadata, backedUpPreviousPair)
    }

    override suspend fun prepareCustomImportCandidate(
        openInput: () -> InputStream,
        sourceLabel: String,
    ): CustomImportCandidate = withContext(Dispatchers.IO) {
        val suffix = listOf(".deb", ".tar.gz", ".tgz", ".tar.xz").firstOrNull {
            sourceLabel.endsWith(it, ignoreCase = true)
        } ?: ".archive"
        val dir = paths.tmpStagingDir.toPath()
        Files.createDirectories(dir)
        check(Files.isDirectory(dir, NOFOLLOW_LINKS)) { "Unsafe Codex staging directory" }
        val archive = Files.createTempFile(dir, "codex-archive-", suffix)
        try {
            openInput().use { input ->
                Files.newOutputStream(archive, NOFOLLOW_LINKS).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var copied = 0L
                    while (true) {
                        ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        copied += n
                        require(copied <= CodexOfflineArchive.MAX_TAR_BYTES) { "Codex archive is too large" }
                        output.write(buffer, 0, n)
                    }
                }
            }
            Candidate(installer, installer.inspectOfflineArchive(archive.toFile(), sourceLabel))
        } finally {
            Files.deleteIfExists(archive)
        }
    }

    private class Candidate(
        val owner: CodexRuntimeInstaller,
        val staged: OfflineCodexImportCandidate,
    ) : CustomImportCandidate {
        private val cli = staged.elfReport.codexReport
        private val host = staged.elfReport.codeModeHostReport
        override val sourceLabel = staged.sourceLabel
        override val untrustedWarningBanner = staged.untrustedWarningBanner
        override val fileSizeBytes = staged.codexFile.length() + staged.codeModeHostFile.length()
        override val actualSha256 = "codex=${staged.codexSha256} | host=${staged.codeModeHostSha256}"
        override val machine = cli.machine
        override val isArm64 = cli.isArm64 && host.isArm64
        override val minLoadAlignment = minOf(cli.minLoadAlignment, host.minLoadAlignment)
        override val is16KbPageAligned = staged.elfReport.isCompatibleWithKernelPageSize(PAGE_SIZE_16KB)
    }

    private fun unwrap(candidate: CustomImportCandidate): OfflineCodexImportCandidate {
        require(candidate is Candidate && candidate.owner === installer) { "Invalid Codex import candidate" }
        return candidate.staged
    }

    override fun discardCustomCandidate(candidate: CustomImportCandidate) =
        installer.discardOfflineCandidate(unwrap(candidate))

    override suspend fun installCustomCandidate(
        candidate: CustomImportCandidate,
        userExplicitlyAcceptedRisk: Boolean,
    ): BinaryInstallResult {
        val staged = unwrap(candidate)
        if (userExplicitlyAcceptedRisk) {
            beforeMutate()
            lastInstall = null
        }
        return installer.installFromOfflineCandidate(staged, userExplicitlyAcceptedRisk, store.httpProxyUrl)
            .toHostResult(official = false)
    }

    override suspend fun verifyInstalledBinaryOrRollback(): String = try {
        installer.verifyInstalledPair(store.httpProxyUrl)
        "Codex 配对文件 ELF 校验和启动自检通过。"
    } catch (_: CodexRuntimeValidationException) {
        if (rollbackToBackup()) "Codex 自检失败，已回滚至上一版配对备份。"
        else "Codex 自检失败，未找到可用的配对备份。"
    }

    override suspend fun rollbackToBackup(): Boolean {
        beforeMutate()
        val restored = installer.rollbackPairedBackup(store.httpProxyUrl)
        if (restored) lastInstall = null
        return restored
    }
}
