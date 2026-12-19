package io.evanescia.codexdroid

import android.content.pm.ServiceInfo
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.ProductProfile
import io.evanescia.agydroid.core.runtime.CodexRuntimeEnvManager
import io.evanescia.agydroid.core.runtime.InMemoryRuntimeSecretStore
import io.evanescia.agydroid.core.runtime.RuntimePaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FullHostTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun fullRegistersOnlyCodexWithLocalRuntimeAndTerminal() {
        val runtime = CodexRuntimeEnvManager(HostContext(), RuntimePaths(temp.root, "/native"), InMemoryRuntimeSecretStore())
        val provider = CodexHostProvider(runtime)
        val host = provider.hostFacade
        assertEquals(ProductProfile.CODEX_STANDALONE_FULL, host.productProfile)
        assertEquals(listOf(EngineKind.CODEX_LOCAL, EngineKind.CODEX_REMOTE), host.engineOrchestrator.availableKinds)
        assertEquals(EngineKind.CODEX_LOCAL, host.engineOrchestrator.activeEngine.value.kind)
        assertEquals(setOf(EngineKind.CODEX_LOCAL), host.localRuntime?.binaries?.keys)
        assertNotNull(provider.terminalContent)
        assertNull(runtime.localMcpServer.currentEndpoint())
        assertEquals(0, provider.foregroundServiceType(33))
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, provider.foregroundServiceType(34))
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, provider.foregroundServiceType(35))
        assertSessionManifest("full", "specialUse", "SPECIAL_USE", storage = true)
    }
}
