package io.evanescia.agydroid.core.runtime

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Proxy
import java.net.URI

class RuntimeBaseTest {
    @Test
    fun eachEngineCanSignOutWithoutClearingTheOther() {
        val store = InMemoryHostSecretStore()
        fun configureBoth() {
            store.codexRemoteBearerToken = "remote"
            store.codexOpenAiApiKey = "official"
            store.codexThirdPartyApiKey = "codex-provider"
            store.codexThirdPartyApiConfig = ThirdPartyApiConfig(modelId = "codex-model")
            store.codexAuthModeName = "THIRD_PARTY_PROXY"
            store.geminiApiKey = "gemini"
            store.thirdPartyApiKey = "agy-provider"
            store.thirdPartyApiConfig = ThirdPartyApiConfig(modelId = "agy-model")
            store.preferredAuthModeName = "THIRD_PARTY_API"
            store.httpProxyUrl = "http://localhost:7890"
        }
        fun assertCodexEmpty() {
            assertEquals("UNAUTHENTICATED", store.codexAuthModeName)
            assertNull(store.codexRemoteBearerToken)
            assertNull(store.codexOpenAiApiKey)
            assertNull(store.codexThirdPartyApiKey)
            assertNull(store.codexThirdPartyApiConfig)
        }
        assertCodexEmpty()
        configureBoth()
        repeat(2) { assertTrue(store.clearCodexSecretsSynchronously()) }
        assertCodexEmpty()
        assertEquals("gemini", store.geminiApiKey)
        assertEquals("agy-provider", store.thirdPartyApiKey)
        assertEquals("agy-model", store.thirdPartyApiConfig?.modelId)
        assertEquals("THIRD_PARTY_API", store.preferredAuthModeName)
        assertEquals("http://localhost:7890", store.httpProxyUrl)
        configureBoth()
        assertTrue(store.clearAgySecretsSynchronously())
        assertEquals("remote", store.codexRemoteBearerToken)
        assertEquals("official", store.codexOpenAiApiKey)
        assertEquals("codex-provider", store.codexThirdPartyApiKey)
        assertEquals("codex-model", store.codexThirdPartyApiConfig?.modelId)
        assertEquals("THIRD_PARTY_PROXY", store.codexAuthModeName)
        configureBoth()
        assertTrue(store.clearAuthSecretsSynchronously())
        assertCodexEmpty()
        assertNull(store.geminiApiKey)
        assertNull(store.thirdPartyApiKey)
    }

    @Test
    fun logoutClearsCredentialsAndDeviceAuthorizationButKeepsPreferences() {
        val config = ThirdPartyApiConfig(modelId = "unit-test")
        val store: HostSecretStore = InMemoryHostSecretStore(
            codexRemoteBearerToken = "remote",
            codexRemoteEndpointUrl = "wss://example.org/rpc",
            codexRemoteWorkspacePath = "/remote",
            codexSelectedModelId = "codex-test",
            codexSelectedEffortLevel = "low",
            httpProxyUrl = "http://user:secret@proxy.test:8080",
            geminiApiKey = "gemini",
            thirdPartyApiKey = "provider",
            thirdPartyApiConfig = config,
            selectedModelId = "unit-test",
            selectedEffortLevel = "high",
            preferredAuthModeName = "THIRD_PARTY_API",
            onboardingCompleted = true,
            v2DeviceControlMode = "FULL_CONTROL",
            v2UserBlockedPackages = setOf("com.example.private"),
            v2EmergencyOverlayEnabled = false,
        )

        repeat(2) { assertTrue(store.clearAuthSecretsSynchronously()) }
        assertNull(store.codexRemoteBearerToken)
        assertEquals("wss://example.org/rpc", store.codexRemoteEndpointUrl)
        assertEquals("/remote", store.codexRemoteWorkspacePath)
        assertEquals("codex-test", store.codexSelectedModelId)
        assertEquals("low", store.codexSelectedEffortLevel)
        assertNull(store.httpProxyUrl)
        assertNull(store.geminiApiKey)
        assertNull(store.thirdPartyApiKey)
        assertNull(store.v2DeviceControlMode)
        assertEquals("UNAUTHENTICATED", store.preferredAuthModeName)
        assertEquals(config, store.thirdPartyApiConfig)
        assertEquals("unit-test", store.selectedModelId)
        assertEquals("high", store.selectedEffortLevel)
        assertTrue(store.onboardingCompleted)
        assertEquals(setOf("com.example.private"), store.v2UserBlockedPackages)
        assertFalse(store.v2EmergencyOverlayEnabled)
    }

    @Test
    fun persistedProtocolNamesAndConfigurationRemainCompatible() {
        assertEquals("io.evanescia.agydroid.core.runtime.ThirdPartyProtocol", ThirdPartyProtocol::class.java.name)
        val oldJson = """{"protocol":"GEMINI_COMPATIBLE","modelId":"custom","displayLabel":""}"""
        val config = Json.decodeFromString(ThirdPartyApiConfig.serializer(), oldJson)
        assertEquals(ThirdPartyProtocol.GEMINI_COMPATIBLE, config.protocol)
        assertEquals("custom", config.effectiveLabel)
        val encoded = Json.encodeToString(ThirdPartyApiConfig.serializer(), config)
        assertEquals(config, Json.decodeFromString(ThirdPartyApiConfig.serializer(), encoded))
        assertEquals(ThirdPartyProtocol.OPENAI_COMPATIBLE, ThirdPartyApiConfig().protocol)
    }

    @Test
    fun effortPreservesCliAliasesAndBridgeFallbacks() {
        assertEquals(ReasoningEffortLevel.XHIGH, ReasoningEffortLevel.fromCliValue(" Extra "))
        assertEquals("high", ReasoningEffortLevel.MAX.toOpenAiReasoningEffort())
        assertNull(ReasoningEffortLevel.fromCliValue("unknown").toOpenAiReasoningEffort())
        ReasoningEffortLevel.entries.forEach { assertEquals(it, ReasoningEffortLevel.fromCliValue(it.cliValue)) }
    }

    @Test
    fun diagnosticsRedactSecretsButKeepNonSensitiveContext() {
        val raw = """
            Authorization: Bearer top.secret
            http://alice:p4ss@proxy.test:8080/mcp/0123456789abcdef?code=hidden
            {"apiKey":"private","safe":"visible"}
            {"codexRemoteBearerToken":"private","codexOpenAiApiKey":"private","codexThirdPartyApiKey":"private"}
            {"proxyBridgeToken":"private"}
            CODEXDROID_PROXY_TOKEN=private
            codexdroid-bridge-0123456789abcdef
            sk-12345678901234567890
        """.trimIndent()
        val clean = SensitiveLogSanitizer.redact(raw)
        for (secret in listOf("top.secret", "alice", "p4ss", "0123456789abcdef", "hidden", "private", "1234567890")) {
            assertFalse(clean.contains(secret))
        }
        assertTrue(clean.contains("proxy.test"))
        assertTrue(clean.contains("visible"))
    }

    @Test
    fun applicationProxyBypassesLoopbackAndNeverResolvesDuringSelection() {
        val url = "socks5://user:p%40ss@proxy.invalid:1080"
        val proxy = OkHttpProxyFactory.parseProxyUrlOrThrow(url)
        assertEquals("p@ss", proxy.password)
        assertFalse(proxy.sanitizedDisplayUrl.contains("p%40ss"))
        val selector = OkHttpProxyFactory.buildExternalClient(url).proxySelector
        for (host in listOf("localhost", "127.0.0.1", "[::1]")) {
            assertEquals(Proxy.NO_PROXY, selector.select(URI("http://$host:8080")).single())
        }
        val selected = selector.select(URI("https://example.invalid")).single()
        assertEquals(Proxy.Type.SOCKS, selected.type())
        assertTrue((selected.address() as java.net.InetSocketAddress).isUnresolved)
        assertThrows(IllegalArgumentException::class.java) { OkHttpProxyFactory.parseProxyUrlOrThrow("http://host:0") }
    }

    @Test
    fun telemetryCountsFailedDriverAndKeepsOnlyMostRecentTriggerTimes() {
        val telemetry = EmergencyStopTelemetry(capacity = 2)
        fun record(timestamp: Long, duration: Long, success: Boolean) {
            telemetry.record(
                EmergencyStopMetrics(
                    StopTriggerSource.SETTINGS_UI, timestamp, 1, 1, duration - 2, duration,
                    2_000, BackendStopOutcome.HARD_KILLED_TIMEOUT, driverCancelSucceeded = success,
                ),
            )
        }
        record(3, 500, true)
        record(1, 900, true)
        record(2, 10, false)
        with(telemetry.stats.value) {
            assertEquals(3L, totalTriggers)
            assertEquals(1L, slaPassCount)
            assertEquals(900L, localStopMaxMs)
            assertEquals(10L, localStopP50Ms)
            assertEquals(500L, localStopP95Ms)
            assertEquals(listOf(2L, 3L), recentEvents.map { it.triggeredAtEpochMs })
            assertTrue(lastEvent!!.withinLocalSla500Ms)
        }
    }
}
