package io.evanescia.agydroid.feature.chat

import io.evanescia.agydroid.core.designsystem.remoteHostLabel

import io.evanescia.agydroid.core.agent.engine.RemoteEndpointStatus
import io.evanescia.agydroid.core.agent.model.ApprovalOptionItem
import io.evanescia.agydroid.core.agent.model.ConnectionState
import io.evanescia.agydroid.core.agent.model.EngineCapabilitySet
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.ProductProfile
import io.evanescia.agydroid.core.agent.model.RateLimitSummary
import io.evanescia.agydroid.core.agent.model.TurnPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatAdaptivePolicyTest {
    private val policy = ChatAdaptivePolicy
    private val all = EngineKind.entries
    private val local = EngineKind.CODEX_LOCAL
    private val remote = EngineKind.CODEX_REMOTE

    @Test
    fun switcherRespectsRegistrationOrderProfileAndSelection() {
        val studio = policy.resolveTopBarMode(ProductProfile.STUDIO_DUAL_ENGINE, all, local, null)
            as TopBarEngineMode.Switcher
        assertEquals(listOf("Agy 本地", "Codex 本地", "Codex 远程"), studio.items.map { it.shortLabel })
        assertEquals(local, studio.items.single { it.selected }.kind)
        val full = policy.resolveTopBarMode(ProductProfile.CODEX_STANDALONE_FULL, all, remote, null)
            as TopBarEngineMode.Switcher
        assertEquals(listOf("本地 proot", "远程开发机"), full.items.map { it.shortLabel })
        assertEquals(remote, full.items.single { it.selected }.kind)
        assertEquals("AgyDroid", policy.defaultHeaderTitle(ProductProfile.STUDIO_DUAL_ENGINE, EngineKind.AGY_LOCAL))
        assertEquals("CodexDroid", policy.defaultHeaderTitle(ProductProfile.CODEX_STANDALONE_FULL, local))
    }

    @Test
    fun remoteOnlyShowsStatusEvenWhenNotYetConfigured() {
        val profile = ProductProfile.CODEX_REMOTE_ONLY
        assertEquals(
            TopBarEngineMode.RemoteStatusOnly("未配置远程开发机", null, false),
            policy.resolveTopBarMode(profile, listOf(remote), remote, null),
        )
        val endpoint = RemoteEndpointStatus("wss://dev.example:4444/ws?token=test", "/work", true, 42)
        assertEquals(
            TopBarEngineMode.RemoteStatusOnly("dev.example:4444", 42, true),
            policy.resolveTopBarMode(profile, all, remote, endpoint),
        )
        assertEquals("CodexDroid", policy.defaultHeaderTitle(profile, remote))
    }

    @Test
    fun remoteHostNeverFallsBackToUrlOrAuthority() {
        assertEquals("未配置远程开发机", remoteHostLabel("  "))
        assertEquals("dev.example", remoteHostLabel("wss://name:secret@dev.example:443/secret?token=secret"))
        assertEquals("127.0.0.1", remoteHostLabel("ws://127.0.0.1:80/path#secret"))
        assertEquals("[::1]:9999", remoteHostLabel("ws://user@[::1]:9999/?bearer=secret"))
        listOf("Bearer secret", "wss://secret@/bad", "wss://secret@bad host", "http://secret").forEach {
            assertFalse(remoteHostLabel(it).contains("secret"))
        }
    }

    @Test
    fun connectionAndActionErrorsHideRemoteCredentials() {
        val text = policy.redactStatus("Failed wss://name:pass@dev.example:8443/secret?token=value Bearer fixture-token")
        assertEquals("Failed dev.example:8443 Bearer [REDACTED]", text)
    }

    @Test
    fun statusRedactsWebSocketCredentialsBearerAndApiKeyTogether() {
        val text = policy.redactStatus(
            "Failed ws://user:secret@dev.example:8443/rpc?token=abc Bearer xyz sk-1234567890abcdef123456",
        )
        assertEquals("Failed dev.example:8443 Bearer [REDACTED] sk-[REDACTED]", text)
    }

    @Test
    fun steeringRequiresStreamingFlagAndCapability() {
        val flags = EngineCapabilitySet(supportsInTurnSteer = true)
        assertEquals(ComposerActionMode.SEND, policy.resolveComposerMode(TurnPhase.IDLE, flags, true))
        assertEquals(ComposerActionMode.STOP_ONLY, policy.resolveComposerMode(TurnPhase.STREAMING, flags, true))
        assertEquals(ComposerActionMode.STEER_AND_STOP, policy.resolveComposerMode(TurnPhase.STREAMING, flags, true, true))
        assertEquals(ComposerActionMode.STOP_ONLY, policy.resolveComposerMode(TurnPhase.STREAMING, flags, false))
        assertEquals(ComposerActionMode.STOP_ONLY, policy.resolveComposerMode(TurnPhase.STREAMING, EngineCapabilitySet(), true))
        assertEquals(ComposerActionMode.STOP_ONLY, policy.resolveComposerMode(TurnPhase.WAITING_APPROVAL, flags, true))
    }

    @Test
    fun composerModeCoversEveryTurnPhaseAndSteeringCombination() {
        val cases = listOf(
            Triple(false, false, ComposerActionMode.STOP_ONLY),
            Triple(false, true, ComposerActionMode.STOP_ONLY),
            Triple(true, false, ComposerActionMode.STOP_ONLY),
            Triple(true, true, ComposerActionMode.STEER_AND_STOP),
        )
        for ((supportsSteer, hasSteer, streamingMode) in cases) {
            val flags = EngineCapabilitySet(supportsInTurnSteer = supportsSteer)
            assertEquals(
                "supportsInTurnSteer=$supportsSteer, hasSteerCapability=$hasSteer",
                mapOf(
                    TurnPhase.IDLE to ComposerActionMode.SEND,
                    TurnPhase.STREAMING to streamingMode,
                    TurnPhase.WAITING_APPROVAL to ComposerActionMode.STOP_ONLY,
                ),
                TurnPhase.entries.associateWith { policy.resolveComposerMode(it, flags, hasSteer, hasActiveTurnId = true) },
            )
        }
    }

    @Test
    fun quickActionsRequireImplementationAndAtLeastOneFlag() {
        val review = EngineCapabilitySet(supportsInlineCodeReview = true)
        assertTrue(policy.shouldShowQuickActions(review, true))
        assertTrue(policy.shouldShowQuickActions(EngineCapabilitySet(supportsThreadForkAndRevert = true), true))
        assertFalse(policy.shouldShowQuickActions(review, false))
        assertFalse(policy.shouldShowQuickActions(EngineCapabilitySet(), true))
    }

    @Test
    fun onlyDisconnectedEnginesWithTheirOwnPrerequisitesAutoConnect() {
        val off = ConnectionState.DISCONNECTED
        assertTrue(policy.shouldAutoConnect(off, true, true, true, false))
        assertFalse(policy.shouldAutoConnect(off, true, true, false, true))
        assertFalse(policy.shouldAutoConnect(off, true, false, true, true))
        assertTrue(policy.shouldAutoConnect(off, false, false, false, true))
        assertFalse(policy.shouldAutoConnect(off, false, true, true, false))
        assertFalse(policy.shouldAutoConnect(ConnectionState.READY, true, true, true, false))
        assertFalse(policy.shouldAutoConnect(ConnectionState.CONNECTING, false, false, false, true))
    }

    @Test
    fun quotaClampsAndShowsWindowAndOnlyFutureResets() {
        val rate = RateLimitSummary(78.0, resetsAtEpochMs = 181_000L, windowMinutes = 300, planName = " Plus ")
        assertEquals("配额 78% · 5h · 3m 后重置 · Plus", policy.formatRateLimitBadge(rate, 1_000L))
        assertEquals("配额 0% · 30m", policy.formatRateLimitBadge(RateLimitSummary(-1.0, 1L, 30), 2L))
        assertEquals("配额 100%", policy.formatRateLimitBadge(RateLimitSummary(101.0, planName = "x".repeat(50))))
    }

    @Test
    fun quotaHandlesNonFiniteAndOutOfRangeValuesAcrossWindowFormats() {
        val now = 60_000L
        val expired = RateLimitSummary(Double.NaN, resetsAtEpochMs = now - 1, windowMinutes = 30)
        assertEquals("配额 0% · 30m", policy.formatRateLimitBadge(expired, now))
        val negative = RateLimitSummary(-0.9, resetsAtEpochMs = now, windowMinutes = 90)
        assertEquals("配额 0% · 1h30m", policy.formatRateLimitBadge(negative, now))
        val aboveLimit = RateLimitSummary(120.0, resetsAtEpochMs = now + 1, windowMinutes = 300)
        assertEquals("配额 100% · 5h · 1m 后重置", policy.formatRateLimitBadge(aboveLimit, now))
    }

    @Test
    fun quotaIncludesTrimmedPlanNamesUpToSixteenCharacters() {
        val name = "0123456789abcdef"
        val rate = RateLimitSummary(50.0, planName = " $name ")
        assertEquals("配额 50% · $name", policy.formatRateLimitBadge(rate))
        assertEquals("配额 50%", policy.formatRateLimitBadge(rate.copy(planName = "${name}g")))
    }

    @Test
    fun approvalLabelsPreserveEngineNamesAndProvideGradedFallbacks() {
        mapOf(
            "allow_once" to "允许一次", "allow_always" to "本会话允许",
            "reject_once" to "拒绝但继续", "reject_always" to "拒绝并中断本轮", "other" to "确认",
        ).forEach { (kind, fallback) ->
            assertEquals(fallback, policy.resolveApprovalOptionLabel(ApprovalOptionItem("id", "", kind)))
            assertEquals(fallback, policy.resolveApprovalOptionLabel(ApprovalOptionItem("id", " ", kind)))
            assertEquals(fallback, policy.resolveApprovalOptionLabel(ApprovalOptionItem("id", "\t \n", kind)))
            assertEquals("协议选项", policy.resolveApprovalOptionLabel(ApprovalOptionItem("id", " 协议选项 ", kind)))
        }
    }
}
