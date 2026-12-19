package io.evanescia.agydroid.core.runtime.codex

import io.evanescia.agydroid.core.runtime.SourceTrustLevel
import io.evanescia.agydroid.core.runtime.InMemoryRuntimeSecretStore
import io.evanescia.agydroid.core.runtime.InsufficientStorageException
import io.evanescia.agydroid.core.runtime.RiskConsentRequiredException
import io.evanescia.agydroid.core.runtime.RuntimePaths
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest

class CodexRuntimeInstallerTest {
    @get:Rule val temp = TemporaryFolder()
    private val paths by lazy { RuntimePaths(temp.root, "/native") }
    private val marker by lazy { paths.runDir.resolve("codex-update-failed.tx") }
    private var available = Long.MAX_VALUE
    private var pageSize = 4096L
    private var smokeCalls = 0
    private val proxy = "http://localhost:8765"

    private fun installer(
        runner: AptInstallRunner = AptInstallRunner { error("Unexpected apt invocation") },
        extractor: TarXzExtractor? = null,
        healthy: (File) -> Boolean = { true },
    ) = CodexRuntimeInstaller(
        paths = paths,
        secretStore = InMemoryRuntimeSecretStore(httpProxyUrl = proxy),
        availableBytesProvider = { available },
        kernelPageSizeProvider = { pageSize },
        aptInstallRunner = runner,
        tarXzExtractor = extractor,
        smokeTester = CodexSmokeTester { cli, url ->
            smokeCalls++
            assertEquals(proxy, url)
            assertTrue(cli.isExecutableBinary())
            assertTrue(cli.resolveSibling("codex-code-mode-host").isExecutableBinary())
            CodexSmokeOutcome(healthy(cli), "codex test", "fixture")
        },
    )

    private inline fun <reified T : Throwable> failure(block: () -> Unit): T {
        val thrown = runCatching(block).exceptionOrNull() ?: error("Expected ${T::class.java.name}")
        if (thrown !is T) throw thrown
        return thrown
    }

    @Test fun storageGateTracksAgyPresenceAndAllowsExactThreshold() = runBlocking {
        val installer = installer()
        for (mb in listOf(600L, 1024L)) {
            if (mb == 1024L) {
                paths.binDir.mkdirs()
                paths.agyBinary.writeText("")
            }
            val limit = mb * 1024 * 1024
            assertEquals(limit, installer.requiredFreeBytes())
            available = limit - 1
            val exception = failure<InsufficientStorageException> { installer.installViaTermuxApt() }
            assertEquals(limit - 1, exception.availableBytes)
            assertEquals(limit, exception.requiredBytes)
            available = limit
            installer.checkStorageSpaceOrThrow()
        }
        assertEquals(0, smokeCalls)
    }

    @Test fun elfRequiresTwoArm64LoadSegmentsAlignedForThisKernel() {
        val installer = installer()
        val cli = temp.newFile("codex")
        val host = temp.newFile("codex-code-mode-host")
        fun inspect() = installer.inspectBinaryPair(cli, host)
        for (lowerAlignment in listOf(host, cli)) {
            cli.writeBytes(elf(1))
            host.writeBytes(elf(2))
            assertTrue(inspect().isCompatibleWithKernelPageSize(16384))
            lowerAlignment.writeBytes(elf(2, alignment = 4096))
            assertTrue(inspect().isCompatibleWithKernelPageSize(4096))
            assertFalse(inspect().isCompatibleWithKernelPageSize(16384))
            lowerAlignment.writeBytes(elf(2, machine = 62))
            failure<CodexRuntimeValidationException> { inspect() }
            lowerAlignment.writeBytes(elf(2).also { it[4] = 1 })
            failure<CodexRuntimeValidationException> { inspect() }
            lowerAlignment.delete()
            failure<CodexRuntimeValidationException> { inspect() }
        }
    }

    @Test fun offlineTarAndDebAreUntrustedAndRequireConsentBeforeExecution() = runBlocking {
        val installer = installer()
        val payload = gzip(tar("bin/codex" to elf(1), "bin/codex-code-mode-host" to elf(2)))
        for ((name, bytes) in listOf("codex.tar.gz" to payload, "codex.deb" to deb("data.tar.gz", payload))) {
            val archive = temp.newFile(name).apply { writeBytes(bytes) }
            val candidate = installer.inspectOfflineArchive(archive, "offline")
            assertEquals("offline", candidate.sourceLabel)
            assertEquals(paths.tmpStagingDir, candidate.stagingDir.parentFile)
            assertEquals(sha(elf(1)), candidate.codexSha256)
            assertEquals(sha(elf(2)), candidate.codeModeHostSha256)
            assertTrue(candidate.elfReport.isCompatibleWithKernelPageSize(16384L))
            assertEquals(SourceTrustLevel.UNVERIFIED_CUSTOM_IMPORT_REQUIRES_RISK_CONSENT, candidate.trustLevel)
            assertTrue(candidate.untrustedWarningBanner.contains("SHA-256"))
            failure<RiskConsentRequiredException> { installer.installFromOfflineCandidate(candidate, false) }
            assertFalse(candidate.stagingDir.exists())
            assertFalse(installer.isInstalled())
        }
        assertEquals(0, smokeCalls)
    }

    @Test fun hostFacadeStagesOwnedPairsRequiresConsentAndRestoresBothFiles() = runBlocking {
        val store = InMemoryRuntimeSecretStore(httpProxyUrl = proxy)
        var mutations = 0
        val installer = installer(AptInstallRunner {
            assertEquals(proxy, it.environment["HTTPS_PROXY"])
            writePair(1)
            0
        }) { it.readBytes().last().toInt() != 7 }
        val facade = CodexLocalBinaryHostFacade(installer, paths, store) { mutations++ }
        val foreign = CodexLocalBinaryHostFacade(installer(), paths, store) { error("wrong owner") }
        val payload = gzip(tar("bin/codex" to elf(3), "bin/codex-code-mode-host" to elf(4, alignment = 4096)))
        suspend fun stage() = facade.prepareCustomImportCandidate({
            assertTrue(paths.tmpStagingDir.listFiles()!!.single().name.endsWith(".tar.gz"))
            payload.inputStream()
        }, "../untrusted.tar.gz")
        assertNull(facade.officialInstallConsentText)
        assertEquals("codex 配对备份", facade.backupLabel)
        val denied = stage()
        assertEquals("../untrusted.tar.gz", denied.sourceLabel)
        assertEquals(242L, denied.fileSizeBytes)
        assertEquals("codex=${sha(elf(3))} | host=${sha(elf(4, 4096))}", denied.actualSha256)
        assertTrue(denied.isArm64)
        assertEquals(4096L, denied.minLoadAlignment)
        assertFalse(denied.is16KbPageAligned)
        assertTrue(paths.tmpStagingDir.listFiles()!!.single().isDirectory)
        failure<IllegalArgumentException> { foreign.discardCustomCandidate(denied) }
        failure<RiskConsentRequiredException> { facade.installCustomCandidate(denied, false) }
        assertEquals(0, mutations)
        assertEquals(0, smokeCalls)
        assertTrue(paths.tmpStagingDir.listFiles()!!.isEmpty())
        facade.discardCustomCandidate(stage())
        assertTrue(paths.tmpStagingDir.listFiles()!!.isEmpty())
        failure<CodexRuntimeValidationException> {
            facade.prepareCustomImportCandidate({ "bad".byteInputStream() }, "broken.deb")
        }
        assertTrue(paths.tmpStagingDir.listFiles()!!.isEmpty())
        val apt = facade.installFromOfficialRelease { _, _ -> }
        assertEquals(1, mutations)
        assertTrue(apt.metadata.officialHashVerified)
        assertEquals("codex test", apt.metadata.version)
        assertEquals(sha(elf(1)), apt.metadata.sha256)
        assertEquals(apt.metadata, facade.activeMetadata())
        assertFalse(apt.backedUpPreviousBinary)
        val imported = facade.installCustomCandidate(stage(), true)
        assertEquals(2, mutations)
        assertFalse(imported.metadata.officialHashVerified)
        assertEquals(sha(elf(3)), imported.metadata.sha256)
        assertTrue(imported.backedUpPreviousBinary)
        assertTrue(facade.canRollback())
        expectPair(1, backup = true)
        assertTrue(facade.rollbackToBackup())
        assertEquals(3, mutations)
        expectPair(1)
        writePair(7)
        assertTrue(facade.verifyInstalledBinaryOrRollback().contains("回滚"))
        expectPair(1)
        paths.codexCodeModeHostBinary.writeText("broken")
        facade.verifyInstalledBinaryOrRollback()
        expectPair(1)
        assertEquals(5, mutations)
        assertTrue(paths.tmpStagingDir.listFiles()!!.isEmpty())
    }

    @Test fun debPlainTarAndInjectedDecompressionUseSameRestrictedReader() = runBlocking {
        val tar = tar("./usr/bin/codex" to elf(1), "./usr/bin/codex-code-mode-host" to elf(2))
        val archive = temp.newFile("codex.deb")
        for (name in listOf("data.tar", "data.tar.xz", "data.tar.zst")) {
            archive.writeBytes(deb(name, tar))
            if (name != "data.tar") {
                failure<CodexRuntimeValidationException> { installer().inspectOfflineArchive(archive) }
            }
            val installer = installer(extractor = TarXzExtractor { member, stream ->
                assertEquals(name, member)
                stream
            })
            val candidate = installer.inspectOfflineArchive(archive)
            assertEquals(sha(elf(2)), candidate.codeModeHostSha256)
            installer.discardOfflineCandidate(candidate)
        }
    }

    @Test fun debSkipsGlobalPaxAndUnrelatedLinksButNeverAcceptsLinksForThePair() = runBlocking {
        val installer = installer()
        val file = temp.newFile("links.deb")
        val cli = "bin/codex" to elf(1)
        val host = "bin/codex-code-mode-host" to elf(2)
        for (type in listOf('1', '2')) {
            for (name in listOf("bin/other", cli.first, host.first)) {
                val payload = tar("pax" to "11 uid=123\n".toByteArray(), name to byteArrayOf(), cli, host,
                    types = listOf('g', type))
                file.writeBytes(deb("data.tar.gz", gzip(payload)))
                if (name == "bin/other") {
                    val candidate = installer.inspectOfflineArchive(file)
                    assertEquals(sha(elf(2)), candidate.codeModeHostSha256)
                    installer.discardOfflineCandidate(candidate)
                } else {
                    failure<CodexRuntimeValidationException> { installer.inspectOfflineArchive(file) }
                }
            }
        }
    }

    @Test fun missingDuplicateTraversalAndTruncationNeverLeaveStaging() = runBlocking {
        val installer = installer()
        val file = temp.newFile("payload.tgz")
        val cli = "codex" to elf(1)
        val host = "codex-code-mode-host" to elf(2)
        for (tar in listOf(
            tar(cli), tar(host), tar(cli, host, "other/codex" to elf(3)),
            tar("../codex" to elf(1), host), tar(cli, "/codex-code-mode-host" to elf(2)),
            tar(cli, host, "bin/../../escape" to byteArrayOf(1)), tar(cli, host).copyOf(1600),
        )) {
            file.writeBytes(gzip(tar))
            failure<CodexRuntimeValidationException> { installer.inspectOfflineArchive(file) }
            assertTrue(paths.tmpStagingDir.listFiles().orEmpty().isEmpty())
        }
        assertEquals(0, smokeCalls)
    }

    @Test fun offlineImportRejectsChangedBytesLowSpaceAndIncompatibleHostBeforeSmoke() = runBlocking {
        val installer = installer()
        val file = temp.newFile("payload.tgz")
        file.writeBytes(gzip(tar("codex" to elf(1), "codex-code-mode-host" to elf(2, 4096))))
        val changed = installer.inspectOfflineArchive(file)
        changed.codeModeHostFile.writeBytes(elf(9))
        failure<CodexRuntimeValidationException> { installer.installFromOfflineCandidate(changed, true) }
        val low = installer.inspectOfflineArchive(file)
        available = 1
        failure<InsufficientStorageException> { installer.installFromOfflineCandidate(low, true) }
        assertFalse(low.stagingDir.exists())
        available = Long.MAX_VALUE
        pageSize = 16384
        val misaligned = installer.inspectOfflineArchive(file)
        failure<CodexRuntimeValidationException> { installer.installFromOfflineCandidate(misaligned, true) }
        assertFalse(misaligned.stagingDir.exists())
        assertEquals(0, smokeCalls)
    }

    @Test fun offlineInstallPublishes0700SiblingsAndRestoresBothOnFailedPostCheck() = runBlocking {
        val file = temp.newFile("pair.tar.gz")
        fun payload(version: Int) = gzip(tar("codex" to elf(version), "codex-code-mode-host" to elf(version + 1)))
        val installer = installer { it != paths.codexBinary || it.readBytes().last().toInt() != 3 }
        file.writeBytes(payload(1))
        installer.installFromOfflineCandidate(installer.inspectOfflineArchive(file), true)
        assertFalse(marker.exists())
        expectPair(1)
        for (fileInPair in listOf(paths.codexBinary, paths.codexCodeModeHostBinary)) {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(fileInPair.toPath())))
        }
        file.writeBytes(payload(3))
        val failed = failure<CodexRuntimeValidationException> {
            installer.installFromOfflineCandidate(installer.inspectOfflineArchive(file), true)
        }
        assertTrue(failed.rolledBackToBackup)
        assertFalse(marker.exists())
        expectPair(1)
        expectPair(1, backup = true)
        assertTrue(paths.tmpStagingDir.listFiles().orEmpty().isEmpty())
    }

    @Test fun interruptedOfflineSwapLeavesMarkerUntilVerifiedRecovery() = runBlocking {
        writePair(1)
        val file = temp.newFile("pair.tar.gz")
        file.writeBytes(gzip(tar("codex" to elf(3), "codex-code-mode-host" to elf(4))))
        val installer = installer { cli ->
            if (cli == paths.codexBinary && cli.readBytes().last().toInt() == 3) {
                assertTrue(marker.isFile)
                val host = paths.codexCodeModeHostBinary
                assertTrue(host.delete() && host.mkdir())
                host.resolve("block-restore").createNewFile()
            }
            true
        }
        failure<IllegalStateException> {
            installer.installFromOfflineCandidate(installer.inspectOfflineArchive(file), true)
        }
        assertTrue(marker.isFile)
        assertFalse(installer.isInstalled())
        assertTrue(paths.codexCodeModeHostBinary.deleteRecursively())
        installer().ensureHealthyOrRecover()
        expectPair(1)
        assertFalse(marker.exists())
    }

    @Test fun aptBacksUpHealthyPairAndRollsBackBothOnBrokenUpgradeOrCommandFailure() = runBlocking {
        var version = 1
        var exit = 0
        val installer = installer(AptInstallRunner { invocation ->
            assertTrue(invocation.command.last().contains("apt-get install"))
            assertEquals(proxy, invocation.environment["HTTPS_PROXY"])
            writePair(version)
            exit
        }) { it.readBytes().last().toInt() != 3 }
        assertFalse(installer.installViaTermuxApt().backedUpPreviousPair)
        assertTrue(installer.isInstalled())
        version = 3
        for (rc in listOf(0, 17)) {
            exit = rc
            val error = failure<CodexRuntimeValidationException> { installer.installViaTermuxApt() }
            assertTrue(error.rolledBackToBackup)
            assertFalse(marker.exists())
            assertTrue(installer.canRollback())
            expectPair(1, backup = true)
            expectPair(1)
        }
        version = 5
        exit = 0
        assertTrue(installer.installViaTermuxApt().backedUpPreviousPair)
        expectPair(5)
        expectPair(1, backup = true)
    }

    @Test fun manualRollbackChecksStagedAndFinalPairAndPreservesFailedTransaction() = runBlocking {
        var rejectActive = false
        val installer = installer { !rejectActive || it != paths.codexBinary }
        writePair(1)
        assertTrue(installer.backupCurrentPairIfHealthy())
        writePair(3)
        marker.writeText("failed")
        assertFalse(installer.backupCurrentPairIfHealthy())
        expectPair(1, backup = true)
        rejectActive = true
        assertFalse(installer.rollbackPairedBackup())
        assertTrue(marker.exists())
        expectPair(3)
        rejectActive = false
        assertTrue(installer.rollbackPairedBackup())
        assertFalse(marker.exists())
        expectPair(1)
        paths.codexBackupCodeModeHostBinary.writeText("")
        assertFalse(installer.canRollback())
        assertFalse(installer.rollbackPairedBackup())
        paths.codexCodeModeHostBinary.delete()
        assertFalse(installer.isInstalled())
    }

    @Test fun unsuccessfulSecondMoveRestoresFirstBackupFile() = runBlocking {
        writePair(1)
        paths.codexBackupCodeModeHostBinary.mkdirs()
        paths.codexBackupBinary.writeBytes(elf(7))
        failure<java.io.IOException> { installer().backupCurrentPairIfHealthy() }
        assertArrayEquals(elf(7), paths.codexBackupBinary.readBytes())
        assertTrue(paths.codexBackupCodeModeHostBinary.isDirectory)
        expectPair(1)
    }

    @Test fun coldRestartRecoversOnlyAfterBothSmokeChecksPass() = runBlocking {
        writePair(1)
        assertTrue(installer().backupCurrentPairIfHealthy())
        paths.codexBinary.writeBytes(elf(3))
        marker.createNewFile()
        val cold = installer { it != paths.codexBinary }
        assertFalse(cold.isInstalled())
        failure<CodexRuntimeValidationException> { cold.ensureHealthyOrRecover() }
        assertTrue(marker.exists())
        assertArrayEquals(elf(3), paths.codexBinary.readBytes())
        expectPair(1, backup = true)
        val restart = installer()
        smokeCalls = 0
        restart.ensureHealthyOrRecover()
        assertEquals(2, smokeCalls)
        expectPair(1)
        assertFalse(marker.exists())
        assertTrue(restart.isInstalled())
    }

    @Test fun launchDoesNotWaitForAnActiveInstaller() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val installer = installer(AptInstallRunner {
            writePair(1)
            entered.complete(Unit)
            resume.await()
            0
        })
        val install = async { installer.installViaTermuxApt() }
        try {
            withTimeout(3000) { entered.await() }
            assertFalse(installer.isInstalled())
            withTimeout(1000) { failure<CodexRuntimeValidationException> { installer.ensureHealthyOrRecover() } }
        } finally {
            resume.complete(Unit)
        }
        install.await()
        assertTrue(installer.isInstalled())
    }

    @Test fun terminalReadersBlockInstallAndRecoveryButNotHealthyLaunches() = runBlocking {
        writePair(1)
        val installer = installer(AptInstallRunner { writePair(3); 0 })
        assertTrue(installer.backupCurrentPairIfHealthy())
        smokeCalls = 0
        val readers = paths.runDir.resolve("codex-readers").apply { mkdirs() }
        val live = readers.resolve(File("/proc/self").canonicalFile.name).apply { createNewFile() }
        assertTrue(installer.isInstalled())
        installer.ensureHealthyOrRecover()
        val busy = failure<java.io.IOException> { installer.installViaTermuxApt() }
        assertTrue("busy" in busy.message.orEmpty())
        assertFalse(marker.exists())
        marker.createNewFile()
        failure<CodexRuntimeValidationException> { installer.ensureHealthyOrRecover() }
        assertEquals(0, smokeCalls)
        expectPair(1)
        assertTrue(marker.exists() && live.delete())
        val dead = readers.resolve("2147483647").apply { createNewFile() }
        installer.ensureHealthyOrRecover()
        assertFalse(marker.exists())
        assertFalse(dead.exists())
        installer.installViaTermuxApt()
        expectPair(3)
    }

    @Test fun terminalMutationLockBlocksConcurrentWritesButDeadOwnerCanBeReclaimed() = runBlocking {
        val installer = installer()
        writePair(1)
        val lock = paths.runDir.resolve("codex-mutation.lock")
        lock.mkdirs()
        assertFalse(installer.isInstalled())
        failure<CodexRuntimeValidationException> { installer.ensureHealthyOrRecover() }
        val liveOwner = lock.resolve(File("/proc/self").canonicalFile.name)
        liveOwner.createNewFile()
        assertFalse(installer.isInstalled())
        failure<CodexRuntimeValidationException> { installer.ensureHealthyOrRecover() }
        failure<java.io.IOException> { installer.backupCurrentPairIfHealthy() }
        assertTrue(liveOwner.delete())
        lock.resolve("2147483647").createNewFile()
        assertTrue(installer.isInstalled())
        installer.ensureHealthyOrRecover()
        assertFalse(lock.exists())
        assertTrue(installer.backupCurrentPairIfHealthy())
        assertFalse(lock.exists())
        expectPair(1, backup = true)
    }

    @Test fun openStdinSmokeRequiresLiveCorrelatedInitializeAndExecutableSibling() {
        assertEquals(10L, CodexRuntimeInstaller.SMOKE_TEST_TIMEOUT_SECONDS)
        val cli = temp.newFile("codex")
        val host = temp.newFile("codex-code-mode-host")
        val reply = """printf '%s\n' '{"id":1,"result":{"userAgent":"live","extra":true}}'"""
        fun probe(body: String, timeout: Long = 1, version: String = "echo 'codex 1.0'"): CodexSmokeOutcome {
            cli.writeText(
                """
                #!/bin/sh
                if [ "${'$'}1" = --version ]; then $version; exit 0; fi
                [ "${'$'}*" = 'app-server --stdio' ] || exit 7
                IFS= read -r line || exit 8
                case "${'$'}line" in *'"method":"initialize"'*'"experimentalApi":true'*) ;; *) exit 9 ;; esac
                $body
                IFS= read -r notification
                """.trimIndent() + "\n",
            )
            assertTrue(cli.setExecutable(true, true))
            return runOpenStdinCodexSmokeTest(cli, timeout)
        }
        host.writeText("host")
        assertFalse(probe(reply).passed)
        assertTrue(host.setExecutable(true, true))
        val live = probe("""echo '{"id":"1","error":{}}'; echo '{"id":2,"error":{}}'; $reply""", 10)
        assertTrue(live.failureReason, live.passed)
        assertEquals("live", live.userAgent)
        assertEquals("codex 1.0", live.versionOutput)
        assertFalse(probe(reply, version = "exit 7").passed)
        assertTrue(probe(reply, version = "exec sleep 20").failureReason.contains("timed out"))
        assertFalse(probe("cat >/dev/null; $reply").passed)
        assertFalse(probe("""echo '{"id":1,"error":{"code":42},"result":{"userAgent":"bad"}}'""").passed)
        assertFalse(probe("""echo '{"id":1,"result":{"userAgent":"  "}}'""").passed)
        assertTrue(probe("exec sleep 20").failureReason.contains("timed out"))
        host.delete()
        assertFalse(probe(reply).passed)
    }

    private fun writePair(version: Int) {
        paths.codexBinary.parentFile!!.mkdirs()
        listOf(paths.codexBinary, paths.codexCodeModeHostBinary).forEachIndexed { i, file ->
            file.writeBytes(elf(version + i))
            assertTrue(file.setExecutable(true, true))
        }
    }

    private fun expectPair(version: Int, backup: Boolean = false) {
        val cli = if (backup) paths.codexBackupBinary else paths.codexBinary
        val host = if (backup) paths.codexBackupCodeModeHostBinary else paths.codexCodeModeHostBinary
        assertArrayEquals(elf(version), cli.readBytes())
        assertArrayEquals(elf(version + 1), host.readBytes())
        assertTrue(cli.canExecute() && host.canExecute())
    }

    private fun sha(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun deb(member: String, payload: ByteArray) = ByteArrayOutputStream().apply {
        write("!<arch>\n".toByteArray())
        for ((name, data) in listOf("debian-binary" to "2.0\n".toByteArray(), "control.tar" to byteArrayOf(1), member to payload)) {
            val header = "$name/".padEnd(16) + "0".padEnd(12) + "0".padEnd(6) + "0".padEnd(6) +
                "100644".padEnd(8) + data.size.toString().padEnd(10) + "`\n"
            write(header.toByteArray())
            write(data)
            if (data.size % 2 == 1) write(10)
        }
    }.toByteArray()
}
