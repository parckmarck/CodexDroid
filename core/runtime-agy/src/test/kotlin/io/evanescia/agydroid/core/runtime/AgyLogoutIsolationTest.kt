package io.evanescia.agydroid.core.runtime

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class AgyLogoutIsolationTest {
    @get:Rule val temp = TemporaryFolder()
    private val paths by lazy { RuntimePaths(temp.root, "/native") }
    private val store = InMemoryRuntimeSecretStore(
        geminiApiKey = "agy-gemini",
        thirdPartyApiKey = "agy-third-party",
        thirdPartyApiConfig = ThirdPartyApiConfig(modelId = "agy-model"),
        preferredAuthMode = AgyAuthMode.THIRD_PARTY_API,
    )
    private val key = "sk-private-codex-fixture"

    @Test fun failedAuthCommitsNeverActivateAnotherProviderOrMode() = runBlocking {
        val failing = object : RuntimeSecretStore by store {
            override fun persistAgyAuthState(
                preferredAuthModeName: String, geminiApiKey: String?, thirdPartyApiKey: String?, thirdPartyApiConfig: ThirdPartyApiConfig?,
            ) = false
        }
        val auth = AgyAuthManager(paths, failing)
        val next = ThirdPartyApiConfig(baseUrl = "https://second.test", modelId = "second")
        paths.geminiDir.mkdirs()
        paths.geminiDir.resolve("oauth_creds.json").writeText("{}")
        assertTrue(runCatching { auth.configureThirdPartyApi(next, "other-key", false) }.exceptionOrNull() is IOException)
        assertTrue(runCatching { auth.configureGeminiApiKey("other-gemini-key", false) }.exceptionOrNull() is IOException)
        assertTrue(runCatching { auth.switchToSavedGoogleOAuth() }.exceptionOrNull() is IOException)
        assertEquals(AgyAuthMode.THIRD_PARTY_API, store.preferredAuthMode)
        assertEquals("agy-model", store.thirdPartyApiConfig?.modelId)
        assertEquals("agy-third-party", store.thirdPartyApiKey)
        assertEquals("agy-gemini", store.geminiApiKey)
    }

    @Test fun agyLogoutCannotEraseCodexCredentials() = runBlocking {
        store.codexOpenAiApiKey = key
        store.codexRemoteBearerToken = "remote"
        store.codexAuthModeName = "OPENAI_API_KEY"
        assertTrue(AgyAuthManager(paths, store).logoutDetailed().secretsCleared)
        assertNull(store.geminiApiKey)
        assertEquals(key, store.codexOpenAiApiKey)
        assertEquals("remote", store.codexRemoteBearerToken)
        assertEquals("OPENAI_API_KEY", store.codexAuthModeName)
    }
}
