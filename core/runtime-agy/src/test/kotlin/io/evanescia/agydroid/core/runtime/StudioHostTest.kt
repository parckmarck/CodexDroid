package io.evanescia.agydroid.core.runtime

import android.content.Context
import android.content.ContextWrapper
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.ProductProfile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioHostTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun studioChecksBothInstallOrdersBeforeReadingAnAgyImport() = runBlocking {
        val paths = RuntimePaths(temp.root, "/native")
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }
        val mib = 1024L * 1024L
        var available = 499 * mib
        val studio = RuntimeEnvManager(
            context, paths, BootstrapInstaller(paths) { available }, secretStore = InMemoryRuntimeSecretStore(),
        )
        val host = studio.hostFacade
        assertEquals(ProductProfile.STUDIO_DUAL_ENGINE, host.productProfile)
        assertEquals(
            listOf(EngineKind.AGY_LOCAL, EngineKind.CODEX_LOCAL, EngineKind.CODEX_REMOTE),
            host.engineOrchestrator.availableKinds,
        )
        val binaries = requireNotNull(host.localRuntime).binaries
        assertEquals(setOf(EngineKind.AGY_LOCAL, EngineKind.CODEX_LOCAL), binaries.keys)
        val agy = binaries.getValue(EngineKind.AGY_LOCAL)
        suspend fun checkMinimum(expected: Long) {
            val failure = runCatching {
                agy.prepareCustomImportCandidate({ error("Import opened before preflight") }, "fixture")
            }.exceptionOrNull() as InsufficientStorageException
            assertEquals(expected, failure.requiredBytes)
            assertEquals(available, failure.availableBytes)
        }
        checkMinimum(500 * mib)
        paths.codexBinary.parentFile!!.mkdirs()
        paths.codexBinary.writeText("fixture")
        available = 1024 * mib - 1
        checkMinimum(1024 * mib)
        assertNull(studio.localMcpServer.currentEndpoint())
    }
}
