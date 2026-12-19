package io.evanescia.agydroid.feature.settings

import io.evanescia.agydroid.core.agent.facade.AuthMode
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.EngineKind.AGY_LOCAL
import io.evanescia.agydroid.core.agent.model.EngineKind.CODEX_LOCAL
import io.evanescia.agydroid.core.agent.model.EngineKind.CODEX_REMOTE
import io.evanescia.agydroid.core.agent.model.ProductProfile
import io.evanescia.agydroid.core.agent.model.ProductProfile.CODEX_REMOTE_ONLY
import io.evanescia.agydroid.core.agent.model.ProductProfile.CODEX_STANDALONE_FULL
import io.evanescia.agydroid.core.agent.model.ProductProfile.STUDIO_DUAL_ENGINE
import io.evanescia.agydroid.core.agent.model.RateLimitSummary
import io.evanescia.agydroid.core.runtime.ThirdPartyProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsProfileModelTest {
    @Test fun protocolChipsMatchTheActiveEngineEndpoint() {
        val label = SettingsProfileModel::protocolLabel
        assertEquals("OpenAI Responses 兼容 (/responses)", label(CODEX_LOCAL, ThirdPartyProtocol.OPENAI_COMPATIBLE))
        assertEquals("OpenAI 兼容 (/chat/completions)", label(AGY_LOCAL, ThirdPartyProtocol.OPENAI_COMPATIBLE))
        assertEquals("Gemini 原生兼容 (/v1beta)", label(AGY_LOCAL, ThirdPartyProtocol.GEMINI_COMPATIBLE))
    }

    private fun resolve(
        profile: ProductProfile,
        kind: EngineKind,
        runtime: Boolean = profile != CODEX_REMOTE_ONLY,
        binary: Boolean = kind.isLocal,
        remote: Boolean = kind == CODEX_REMOTE,
        telemetry: Boolean = kind != AGY_LOCAL,
        quota: Boolean = true,
        savedOAuth: Boolean = true,
        availableKinds: List<EngineKind> = when (profile) {
            CODEX_REMOTE_ONLY -> listOf(CODEX_REMOTE)
            CODEX_STANDALONE_FULL -> listOf(CODEX_LOCAL, CODEX_REMOTE)
            STUDIO_DUAL_ENGINE -> listOf(AGY_LOCAL, CODEX_LOCAL, CODEX_REMOTE)
        },
    ): SettingsVisibility = SettingsProfileModel.resolve(
        profile = profile,
        availableKinds = availableKinds,
        activeKind = kind,
        hasLocalRuntime = runtime,
        hasBinaryManager = binary,
        hasRemoteCapability = remote,
        supportsRateLimitTelemetry = telemetry,
        hasRateLimit = quota,
        authSupportedModes = when (kind) {
            AGY_LOCAL -> setOf(AuthMode.GOOGLE_OAUTH, AuthMode.GEMINI_API_KEY, AuthMode.THIRD_PARTY_API)
            CODEX_LOCAL -> setOf(AuthMode.CHATGPT_DEVICE_CODE, AuthMode.CHATGPT_OAUTH,
                AuthMode.OPENAI_API_KEY, AuthMode.THIRD_PARTY_API)
            CODEX_REMOTE -> setOf(AuthMode.CHATGPT_DEVICE_CODE, AuthMode.OPENAI_API_KEY)
        },
        hasSavedOAuthCredentials = savedOAuth,
    )

    private fun checkCards(
        view: SettingsVisibility,
        selector: Boolean,
        remote: Boolean,
        quota: Boolean,
        localTools: Boolean,
        runtime: Boolean,
        google: Boolean,
        codexBrand: Boolean,
    ) {
        assertEquals(selector, view.showEngineSelectorCard)
        assertEquals(remote, view.showRemoteEndpointCard)
        assertEquals(quota, view.showRateLimitCard)
        assertEquals(localTools, view.showLocalWorkspaceCard)
        assertEquals(localTools, view.showBinaryRollbackCard)
        assertEquals(localTools, view.showThirdPartyApiCard)
        assertEquals(runtime, view.showBootstrapResetCard)
        assertEquals(runtime, view.showPhantomProcessGuideCard)
        assertEquals(google, view.showGoogleOAuthSwitchBack)
        assertTrue(view.showModelAndEffortCard)
        assertTrue(view.showAccountCard)
        assertTrue(view.showDeviceControlCard)
        assertTrue(view.showKeepAliveCard)
        val copy = listOf(view.headerTitle, view.headerSubtitle, view.headerBadge, view.appTitle)
        assertTrue(copy.all { it.isNotBlank() })
        if (codexBrand) {
            assertTrue(view.headerTitle.contains("CodexDroid"))
            copy.forEach { assertFalse(it.contains("agy", ignoreCase = true)) }
        } else {
            assertTrue(view.headerTitle.contains("AgyDroid"))
        }
    }

    @Test
    fun remoteOnlyKeepsAccountModelsSecurityAndKeepAliveWithoutLocalTools() {
        checkCards(resolve(CODEX_REMOTE_ONLY, CODEX_REMOTE), selector = false, remote = true, quota = true,
            localTools = false, runtime = false, google = false, codexBrand = true)
    }

    @Test
    fun selectorDependsOnRegisteredEngineCountWithinTheSameProfile() {
        val single = resolve(CODEX_STANDALONE_FULL, CODEX_REMOTE, availableKinds = listOf(CODEX_REMOTE))
        val multiple = resolve(CODEX_STANDALONE_FULL, CODEX_REMOTE, availableKinds = listOf(CODEX_LOCAL, CODEX_REMOTE))
        assertFalse(single.showEngineSelectorCard)
        assertTrue(multiple.showEngineSelectorCard)
    }

    @Test
    fun remoteOnlyCannotExposeLocalRuntimeCardsThroughABinaryManager() {
        val view = resolve(CODEX_REMOTE_ONLY, CODEX_REMOTE, runtime = false, binary = true)
        assertFalse(view.showLocalWorkspaceCard)
        assertFalse(view.showBinaryRollbackCard)
        assertFalse(view.showBootstrapResetCard)
        assertFalse(view.showPhantomProcessGuideCard)
    }

    @Test
    fun standaloneSwitchesBetweenLocalAndRemoteCapabilities() {
        checkCards(resolve(CODEX_STANDALONE_FULL, CODEX_LOCAL), selector = true, remote = false, quota = true,
            localTools = true, runtime = true, google = false, codexBrand = true)
        checkCards(resolve(CODEX_STANDALONE_FULL, CODEX_REMOTE), selector = true, remote = true, quota = true,
            localTools = false, runtime = true, google = false, codexBrand = true)
    }

    @Test
    fun studioRetainsHostToolsAcrossAllThreeEngines() {
        checkCards(resolve(STUDIO_DUAL_ENGINE, AGY_LOCAL), selector = true, remote = false, quota = false,
            localTools = true, runtime = true, google = true, codexBrand = false)
        checkCards(resolve(STUDIO_DUAL_ENGINE, CODEX_LOCAL), selector = true, remote = false, quota = true,
            localTools = true, runtime = true, google = false, codexBrand = false)
        checkCards(resolve(STUDIO_DUAL_ENGINE, CODEX_REMOTE), selector = true, remote = true, quota = true,
            localTools = false, runtime = true, google = false, codexBrand = false)
    }

    @Test
    fun capabilitiesCredentialsAndRuntimeAreIndependentGates() {
        assertFalse(resolve(STUDIO_DUAL_ENGINE, AGY_LOCAL, savedOAuth = false).showGoogleOAuthSwitchBack)
        assertFalse(resolve(STUDIO_DUAL_ENGINE, CODEX_LOCAL, savedOAuth = true).showGoogleOAuthSwitchBack)
        assertFalse(resolve(CODEX_REMOTE_ONLY, CODEX_REMOTE, remote = false).showRemoteEndpointCard)
        assertFalse(resolve(CODEX_REMOTE_ONLY, CODEX_REMOTE, quota = false).showRateLimitCard)
        assertFalse(resolve(CODEX_REMOTE_ONLY, CODEX_REMOTE, telemetry = false).showRateLimitCard)
        val noBinary = resolve(CODEX_STANDALONE_FULL, CODEX_LOCAL, binary = false)
        assertFalse(noBinary.showBinaryRollbackCard)
        assertTrue(noBinary.showLocalWorkspaceCard)
        val noRuntime = resolve(CODEX_STANDALONE_FULL, CODEX_LOCAL, runtime = false)
        assertFalse(noRuntime.showLocalWorkspaceCard)
        assertFalse(noRuntime.showBinaryRollbackCard)
        assertTrue(noRuntime.showThirdPartyApiCard)
    }

    @Test
    fun rateLimitFormatsPlanWindowLocalResetTimeAndCountdown() {
        val now = 1_700_000_000_000L
        val quota = RateLimitSummary(77.8, now + 30 * 60_000L, 300, " Plus ")
        val text = SettingsProfileModel.formatRateLimitSummary(quota, now)
        assertTrue(text.contains("78%"))
        assertTrue(text.contains("套餐：Plus"))
        assertTrue(text.contains("统计窗口：5h"))
        assertTrue(Regex("重置时间：\\d\\d-\\d\\d \\d\\d:\\d\\d").containsMatchIn(text))
        assertTrue(text.contains("30m 后"))
        val expired = SettingsProfileModel.formatRateLimitSummary(quota.copy(windowMinutes = 90), now + 30 * 60_000L)
        assertTrue(expired.contains("已到重置时间"))
        assertTrue(expired.contains("1h30m"))
        assertEquals("剩余配额 100%", SettingsProfileModel.formatRateLimitSummary(RateLimitSummary(101.0), now))
        assertEquals("剩余配额 0%", SettingsProfileModel.formatRateLimitSummary(RateLimitSummary(-1.0, planName = " "), now))
    }

    @Test
    fun rateLimitHandlesNaNAndOmitsAbsentOrBlankDetails() {
        for (plan in listOf(null, "", " \t\n")) {
            val quota = RateLimitSummary(Double.NaN, resetsAtEpochMs = null, windowMinutes = null, planName = plan)
            assertEquals("剩余配额 0%", SettingsProfileModel.formatRateLimitSummary(quota))
        }
        val planOnly = RateLimitSummary(42.0, planName = " Plus ")
        assertEquals("剩余配额 42% · 套餐：Plus", SettingsProfileModel.formatRateLimitSummary(planOnly))
        val windowOnly = RateLimitSummary(42.0, windowMinutes = 30)
        assertEquals("剩余配额 42% · 统计窗口：30m", SettingsProfileModel.formatRateLimitSummary(windowOnly))
    }

    @Test
    fun remoteHostRemovesCredentialsAndRejectsInvalidInput() {
        val label = SettingsProfileModel::sanitizeRemoteHost
        assertEquals("未配置远程开发机", label(null))
        assertEquals("dev.example", label("wss://alice:private@dev.example:443/secret?bearer=key#fragment"))
        assertEquals("100.64.0.1:9000", label("ws://100.64.0.1:9000/?token=secret"))
        assertEquals("远程地址无效", label("wss://dev.example:99999?token=secret"))
        assertEquals("远程地址无效", label("https://secret.example"))
        assertEquals("远程地址无效", label("ws://bad host/?token=secret"))
    }
}
