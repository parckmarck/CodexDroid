package io.evanescia.agydroid.core.runtime

import android.content.SharedPreferences
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

class HostSecretStoreTest {
    private val data = mutableMapOf<String, String>()
    private val calls = mutableListOf<String>()
    private var commit = true
    private var publishOnFailure = false

    private fun editor(): SharedPreferences.Editor {
        val staged = data.toMutableMap()
        val type = SharedPreferences.Editor::class.java
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, args ->
            when (method.name) {
                "putString" -> { staged[args[0] as String] = args[1] as String; proxy }
                "remove" -> { staged.remove(args[0]); proxy }
                "apply", "commit" -> {
                    calls += method.name
                    if (commit || publishOnFailure) {
                        data.clear()
                        data.putAll(staged)
                    }
                    commit
                }
                else -> error(method.name)
            }
        } as SharedPreferences.Editor
    }

    private val type = SharedPreferences::class.java
    private val prefs = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
        when (method.name) {
            "getString" -> data[args[0]] ?: args[1]
            "edit" -> { calls += "edit"; editor() }
            else -> error(method.name)
        }
    } as SharedPreferences

    @Test fun providerSwitchIsOneCommitAndFailedWritesKeepTheEntirePreviousState() {
        val store = AndroidEncryptedHostSecretStore(prefs)
        val first = ThirdPartyApiConfig(baseUrl = "https://one.test", modelId = "first")
        val second = ThirdPartyApiConfig(baseUrl = "https://two.test", modelId = "second")
        for (codex in listOf(false, true)) {
            fun save(config: ThirdPartyApiConfig, key: String): Boolean {
                calls.clear()
                return if (codex) store.persistCodexAuthState("THIRD_PARTY_PROXY", null, key, config)
                else store.persistAgyAuthState("THIRD_PARTY_API", "gemini", key, config)
            }
            assertTrue(save(first, "key-one"))
            val before = data.toMap()
            commit = false
            publishOnFailure = false
            assertFalse(save(second, "key-two"))
            assertEquals(listOf("edit", "commit"), calls)
            assertEquals(before, data)
            publishOnFailure = true
            assertFalse(save(second, "key-two"))
            assertEquals(before, data)
            commit = true
            assertTrue(save(second, "key-two"))
            assertEquals(listOf("edit", "commit"), calls)
            val restored = AndroidEncryptedHostSecretStore(prefs)
            assertEquals(second, if (codex) restored.codexThirdPartyApiConfig else restored.thirdPartyApiConfig)
            assertEquals("key-two", if (codex) restored.codexThirdPartyApiKey else restored.thirdPartyApiKey)
            assertEquals("THIRD_PARTY_API", restored.preferredAuthModeName)
            assertEquals("gemini", restored.geminiApiKey)
            if (codex) assertEquals("THIRD_PARTY_PROXY", restored.codexAuthModeName)
        }
    }
}
