package io.evanescia.agydroid.core.runtime

import io.evanescia.agydroid.core.agent.facade.BinaryInstallResult
import io.evanescia.agydroid.core.agent.facade.BinaryMetadata
import io.evanescia.agydroid.core.agent.facade.CustomImportCandidate
import io.evanescia.agydroid.core.agent.facade.LocalBinaryHostFacade
import java.io.InputStream

internal class AgyLocalBinaryHostFacade(
    private val manager: AgyBinaryManager,
    private val beforeRollback: suspend () -> Unit,
) : LocalBinaryHostFacade {
    override val displayName = "agy"
    override val backupLabel = "agy.bak"
    override val officialInstallActionLabel = "在线下载官方 agy"
    override val officialUpgradeActionLabel = "在线升级官方 agy"
    override val officialInstallConsentText = "我同意从 Google Antigravity 官方更新源在线下载闭源 agy 可执行文件并执行本地哈希与握手自检"
    override val customImportActionLabel = "手动导入本地包"

    override fun isInstalled() = manager.isInstalled()
    override fun canRollback() = manager.canRollback()
    override fun activeMetadata() = manager.activeMetadata()?.toHostMetadata()

    override suspend fun installFromOfficialRelease(onProgress: (Long, Long) -> Unit) =
        manager.installFromOfficialRelease(onProgress = onProgress).toHostResult()

    override suspend fun prepareCustomImportCandidate(openInput: () -> InputStream, sourceLabel: String): CustomImportCandidate =
        Candidate(manager, manager.prepareCustomImportCandidate(openInput, sourceLabel))

    override fun discardCustomCandidate(candidate: CustomImportCandidate) =
        manager.discardCustomCandidate(unwrap(candidate))

    override suspend fun installCustomCandidate(candidate: CustomImportCandidate, userExplicitlyAcceptedRisk: Boolean) =
        manager.installCustomCandidate(unwrap(candidate), userExplicitlyAcceptedRisk).toHostResult()

    override suspend fun verifyInstalledBinaryOrRollback() = manager.verifyInstalledBinaryOrRollback().message

    override suspend fun rollbackToBackup(): Boolean {
        beforeRollback()
        return manager.rollbackToBackup()
    }

    private fun InstalledBinaryMetadata.toHostMetadata() = BinaryMetadata(
        version, sha256, officialHashVerified = trustLevel == SourceTrustLevel.OFFICIAL_HTTPS_HASH_VERIFIED,
    )

    private fun AgyBinaryManager.InstallResult.toHostResult() =
        BinaryInstallResult(metadata.toHostMetadata(), backedUpPreviousBinary)

    private fun unwrap(candidate: CustomImportCandidate): AgyBinaryManager.CustomImportCandidate {
        require(candidate is Candidate && candidate.owner === manager) { "Invalid binary import candidate" }
        return candidate.staged
    }

    private class Candidate(
        val owner: AgyBinaryManager,
        val staged: AgyBinaryManager.CustomImportCandidate,
    ) : CustomImportCandidate {
        override val sourceLabel get() = staged.sourceLabel
        override val untrustedWarningBanner get() = staged.untrustedWarningBanner
        override val fileSizeBytes get() = staged.fileSizeBytes
        override val actualSha256 get() = staged.actualSha256
        override val machine get() = staged.elfReport.machine
        override val isArm64 get() = staged.elfReport.isArm64
        override val minLoadAlignment get() = staged.elfReport.minLoadAlignment
        override val is16KbPageAligned get() = staged.elfReport.is16KbPageAligned
    }
}
