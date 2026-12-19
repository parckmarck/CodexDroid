package io.evanescia.codexdroid

import android.content.pm.ServiceInfo
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.ProductProfile
import io.evanescia.agydroid.core.runtime.InMemoryHostSecretStore
import io.evanescia.agydroid.core.runtime.RemoteCodexHostContainer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RemoteHostTest {
    @Test fun remoteHasOnlyTheRemoteEngineAndNoLocalResources() {
        val container = RemoteCodexHostContainer(HostContext(), InMemoryHostSecretStore())
        val provider = CodexHostProvider(container)
        val host = provider.hostFacade
        assertEquals(ProductProfile.CODEX_REMOTE_ONLY, host.productProfile)
        assertEquals(listOf(EngineKind.CODEX_REMOTE), host.engineOrchestrator.availableKinds)
        assertEquals(EngineKind.CODEX_REMOTE, host.engineOrchestrator.activeEngine.value.kind)
        assertNull(host.localRuntime)
        assertNull(provider.terminalContent)
        assertNull(container.localMcpServer.currentEndpoint())
        assertEquals(0, provider.foregroundServiceType(28))
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, provider.foregroundServiceType(29))
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, provider.foregroundServiceType(35))
        assertSessionManifest("remote", "dataSync", "DATA_SYNC", storage = false)
    }
}
