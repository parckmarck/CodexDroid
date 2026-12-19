package io.evanescia.codexdroid

import android.content.Context
import android.content.ContextWrapper
import io.evanescia.agydroid.core.agent.engine.AgentSessionEngine
import io.evanescia.agydroid.core.agent.engine.EngineOrchestrator
import io.evanescia.agydroid.core.agent.engine.observeCodexForegroundSessions
import io.evanescia.agydroid.core.agent.model.ConnectionState
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.ProductProfile
import io.evanescia.agydroid.core.agent.model.TurnPhase
import io.evanescia.agydroid.core.agent.model.UnifiedChatSessionState
import io.evanescia.agydroid.core.codex.engine.CodexAppServerEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

internal class HostContext : ContextWrapper(null) {
    override fun getApplicationContext(): Context = this
}

internal fun assertSessionManifest(flavor: String, type: String, permission: String, storage: Boolean) {
    val module = File("app-codex").takeIf { it.isDirectory } ?: File(".")
    val parser = DocumentBuilderFactory.newInstance().newDocumentBuilder()
    val manifests = listOf("main", flavor).map { parser.parse(module.resolve("src/$it/AndroidManifest.xml")) }
    val permissions = manifests.flatMap { doc ->
        val nodes = doc.getElementsByTagName("uses-permission")
        (0 until nodes.length).map { nodes.item(it).attributes.getNamedItem("android:name").nodeValue }
    }
    assertEquals(listOf("android.permission.FOREGROUND_SERVICE_$permission"),
        permissions.filter { it.startsWith("android.permission.FOREGROUND_SERVICE_") })
    for (access in listOf("READ", "WRITE")) {
        assertEquals(storage, "android.permission.${access}_EXTERNAL_STORAGE" in permissions)
    }
    val services = manifests.last().getElementsByTagName("service")
    assertEquals(1, services.length)
    val attributes = services.item(0).attributes
    assertEquals(".CodexSessionService", attributes.getNamedItem("android:name").nodeValue)
    assertEquals(type, attributes.getNamedItem("android:foregroundServiceType").nodeValue)
    assertEquals("false", attributes.getNamedItem("android:exported").nodeValue)
}

class ForegroundSessionsTest {
    @Test fun approvalsDoNotRestartServicesAndDisconnectStopsTheActiveTurn() = runBlocking {
        for (profile in listOf(ProductProfile.CODEX_STANDALONE_FULL, ProductProfile.CODEX_REMOTE_ONLY)) {
            val full = profile == ProductProfile.CODEX_STANDALONE_FULL
            val kind = if (full) EngineKind.CODEX_LOCAL else EngineKind.CODEX_REMOTE
            val snapshots = MutableStateFlow(UnifiedChatSessionState())
            val engine = object : AgentSessionEngine by CodexAppServerEngine(kind) {
                override val state = snapshots
            }
            val router = EngineOrchestrator(listOf(engine), kind)
            val actions = mutableListOf<SessionAction>()
            val bridge = CodexSessionBridge(profile) { actions += it }
            var refreshes = 0
            val job = launch(Dispatchers.Unconfined) {
                router.observeCodexForegroundSessions(bridge) { refreshes++ }
            }
            try {
                val ready = UnifiedChatSessionState(connectionState = ConnectionState.READY)
                snapshots.value = ready
                assertEquals(full, actions.isNotEmpty())
                snapshots.value = ready.copy(turnPhase = TurnPhase.STREAMING)
                snapshots.value = ready.copy(turnPhase = TurnPhase.WAITING_APPROVAL)
                snapshots.value = ready
                snapshots.value = ready.copy(turnPhase = TurnPhase.STREAMING)
                snapshots.value = UnifiedChatSessionState()
                val expected = if (full) {
                    listOf(SessionAction.IDLE, SessionAction.ACTIVE, SessionAction.IDLE, SessionAction.ACTIVE, SessionAction.STOP)
                } else {
                    listOf(SessionAction.ACTIVE, SessionAction.STOP, SessionAction.ACTIVE, SessionAction.STOP)
                }
                assertEquals(expected, actions)
                assertEquals(6, refreshes)
                assertTrue(job.isActive)
            } finally {
                job.cancelAndJoin()
            }
            assertFalse(job.isActive)
            assertEquals(0, snapshots.subscriptionCount.value)
        }
    }
}
