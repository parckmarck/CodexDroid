package io.evanescia.agydroid.core.runtime

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.serialization.json.Json

private const val SIGNED_OUT = "UNAUTHENTICATED"

/** Host preferences only. Engines interpret their own persisted auth mode names. */
interface HostSecretStore {
    var lastActiveEngineKind: String?
    var codexRemoteBearerToken: String?
    /** The host's remote engine must revoke its live link too when all credentials are purged. */
    var onRemoteSecretsCleared: (() -> Unit)?
    var codexRemoteEndpointUrl: String?
    var codexRemoteWorkspacePath: String?
    var codexSelectedModelId: String?
    var codexSelectedEffortLevel: String?
    var codexRemoteSelectedModelId: String?
    var codexRemoteSelectedEffortLevel: String?
    var codexAuthModeName: String
    var codexOpenAiApiKey: String?
    var codexThirdPartyApiKey: String?
    var codexThirdPartyApiConfig: ThirdPartyApiConfig?
    var httpProxyUrl: String?
    var geminiApiKey: String?
    var thirdPartyApiKey: String?
    var thirdPartyApiConfig: ThirdPartyApiConfig?
    var selectedModelId: String?
    var selectedEffortLevel: String?
    var preferredAuthModeName: String
    var onboardingCompleted: Boolean
    var mountSdcardEnabled: Boolean
    var useSdcardWorkspace: Boolean
    var v2DeviceControlMode: String?
    var v2UserBlockedPackages: Set<String>
    var v2EmergencyOverlayEnabled: Boolean

    fun persistCodexAuthState(
        modeName: String, openAiApiKey: String?, thirdPartyApiKey: String?, thirdPartyApiConfig: ThirdPartyApiConfig?,
    ): Boolean

    fun persistAgyAuthState(
        preferredAuthModeName: String,
        geminiApiKey: String? = this.geminiApiKey,
        thirdPartyApiKey: String? = this.thirdPartyApiKey,
        thirdPartyApiConfig: ThirdPartyApiConfig? = this.thirdPartyApiConfig,
    ): Boolean

    fun clearAuthSecrets() {
        clearAuthSecretsSynchronously()
    }

    fun clearAuthSecretsSynchronously(): Boolean {
        val codexCleared = clearCodexSecretsSynchronously()
        return clearAgySecretsSynchronously() && codexCleared
    }

    fun clearCodexSecretsSynchronously(): Boolean {
        codexRemoteBearerToken = null
        onRemoteSecretsCleared?.invoke()
        return clearLocalCodexSecretsSynchronously() && codexRemoteBearerToken == null
    }

    fun clearLocalCodexSecretsSynchronously(): Boolean {
        codexOpenAiApiKey = null
        codexThirdPartyApiKey = null
        codexThirdPartyApiConfig = null
        codexAuthModeName = SIGNED_OUT
        return localCodexSecretsCleared()
    }

    fun clearAgySecretsSynchronously(): Boolean {
        httpProxyUrl = null
        geminiApiKey = null
        thirdPartyApiKey = null
        v2DeviceControlMode = null
        preferredAuthModeName = SIGNED_OUT
        return agySecretsCleared()
    }
}

private fun HostSecretStore.localCodexSecretsCleared() = codexOpenAiApiKey == null &&
    codexThirdPartyApiKey == null && codexThirdPartyApiConfig == null && codexAuthModeName == SIGNED_OUT

private fun HostSecretStore.agySecretsCleared() = httpProxyUrl == null && geminiApiKey == null &&
    thirdPartyApiKey == null && v2DeviceControlMode == null && preferredAuthModeName == SIGNED_OUT

open class InMemoryHostSecretStore(
    @Volatile override var httpProxyUrl: String? = null,
    @Volatile override var geminiApiKey: String? = null,
    @Volatile override var thirdPartyApiKey: String? = null,
    @Volatile override var thirdPartyApiConfig: ThirdPartyApiConfig? = null,
    @Volatile override var selectedModelId: String? = null,
    @Volatile override var selectedEffortLevel: String? = null,
    @Volatile override var preferredAuthModeName: String = SIGNED_OUT,
    @Volatile override var onboardingCompleted: Boolean = false,
    @Volatile override var mountSdcardEnabled: Boolean = false,
    @Volatile override var useSdcardWorkspace: Boolean = false,
    @Volatile override var v2DeviceControlMode: String? = null,
    @Volatile override var v2UserBlockedPackages: Set<String> = emptySet(),
    @Volatile override var v2EmergencyOverlayEnabled: Boolean = true,
    @Volatile override var codexRemoteBearerToken: String? = null,
    @Volatile override var codexAuthModeName: String = SIGNED_OUT,
    @Volatile override var codexOpenAiApiKey: String? = null,
    @Volatile override var codexThirdPartyApiKey: String? = null,
    @Volatile override var codexThirdPartyApiConfig: ThirdPartyApiConfig? = null,
    @Volatile override var codexRemoteEndpointUrl: String? = null,
    @Volatile override var codexRemoteWorkspacePath: String? = null,
    @Volatile override var codexSelectedModelId: String? = null,
    @Volatile override var codexSelectedEffortLevel: String? = null,
    @Volatile override var codexRemoteSelectedModelId: String? = null,
    @Volatile override var codexRemoteSelectedEffortLevel: String? = null,
    @Volatile override var lastActiveEngineKind: String? = null,
) : HostSecretStore {
    @Volatile override var onRemoteSecretsCleared: (() -> Unit)? = null

    @Synchronized override fun persistCodexAuthState(
        modeName: String, openAiApiKey: String?, thirdPartyApiKey: String?, thirdPartyApiConfig: ThirdPartyApiConfig?,
    ): Boolean {
        codexOpenAiApiKey = openAiApiKey
        codexThirdPartyApiKey = thirdPartyApiKey
        codexThirdPartyApiConfig = thirdPartyApiConfig
        codexAuthModeName = modeName
        return true
    }

    @Synchronized override fun persistAgyAuthState(
        preferredAuthModeName: String, geminiApiKey: String?, thirdPartyApiKey: String?, thirdPartyApiConfig: ThirdPartyApiConfig?,
    ): Boolean {
        this.geminiApiKey = geminiApiKey
        this.thirdPartyApiKey = thirdPartyApiKey
        this.thirdPartyApiConfig = thirdPartyApiConfig
        this.preferredAuthModeName = preferredAuthModeName
        return true
    }
}

@Suppress("DEPRECATION")
open class AndroidEncryptedHostSecretStore private constructor(
    preferences: Lazy<SharedPreferences>,
) : HostSecretStore {
    @Volatile override var onRemoteSecretsCleared: (() -> Unit)? = null

    protected val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    protected val prefs by preferences

    internal constructor(prefs: SharedPreferences) : this(lazyOf(prefs))

    constructor(context: Context) : this(lazy {
        val appContext = context.applicationContext
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            appContext,
            PREFS_FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    })

    @Synchronized private fun commitAuth(values: Map<String, String?>): Boolean {
        fun edit(entries: Map<String, String?>) = prefs.edit().apply {
            for ((key, value) in entries) {
                if (value == null) remove(key) else putString(key, value)
            }
        }
        val previous = values.keys.associateWith { prefs.getString(it, null) }
        if (edit(values).commit()) return true
        // Android can publish the in-memory edit before reporting a disk write failure.
        if (previous.any { (key, value) -> prefs.getString(key, null) != value }) edit(previous).apply()
        return false
    }

    override fun persistCodexAuthState(
        modeName: String, openAiApiKey: String?, thirdPartyApiKey: String?, thirdPartyApiConfig: ThirdPartyApiConfig?,
    ) = commitAuth(mapOf(
        KEY_CODEX_AUTH_MODE to modeName,
        KEY_CODEX_OPENAI_KEY to openAiApiKey,
        KEY_CODEX_THIRD_PARTY_KEY to thirdPartyApiKey,
        KEY_CODEX_THIRD_PARTY_CONFIG to thirdPartyApiConfig?.let { json.encodeToString(ThirdPartyApiConfig.serializer(), it) },
    ))

    override fun persistAgyAuthState(
        preferredAuthModeName: String, geminiApiKey: String?, thirdPartyApiKey: String?, thirdPartyApiConfig: ThirdPartyApiConfig?,
    ) = commitAuth(mapOf(
        KEY_AUTH_MODE to preferredAuthModeName,
        KEY_GEMINI_API_KEY to geminiApiKey,
        KEY_THIRD_PARTY_API_KEY to thirdPartyApiKey,
        KEY_THIRD_PARTY_CONFIG to thirdPartyApiConfig?.let { json.encodeToString(ThirdPartyApiConfig.serializer(), it) },
    ))

    private fun storeString(key: String, value: String?) {
        val editor = prefs.edit()
        if (value.isNullOrBlank()) editor.remove(key) else editor.putString(key, value.trim())
        editor.apply()
    }

    override var lastActiveEngineKind: String?
        get() = prefs.getString(KEY_LAST_ENGINE, null)
        set(value) = storeString(KEY_LAST_ENGINE, value)

    override var codexRemoteBearerToken: String?
        get() = prefs.getString(KEY_CODEX_REMOTE_BEARER, null)
        set(value) = storeString(KEY_CODEX_REMOTE_BEARER, value)

    override var codexRemoteEndpointUrl: String?
        get() = prefs.getString(KEY_CODEX_REMOTE_ENDPOINT, null)
        set(value) = storeString(KEY_CODEX_REMOTE_ENDPOINT, value)

    override var codexRemoteWorkspacePath: String?
        get() = prefs.getString(KEY_CODEX_REMOTE_WORKSPACE, null)
        set(value) = prefs.edit().putString(KEY_CODEX_REMOTE_WORKSPACE, value).apply()

    override var codexSelectedModelId: String?
        get() = prefs.getString(KEY_CODEX_SELECTED_MODEL, null)
        set(value) = storeString(KEY_CODEX_SELECTED_MODEL, value)

    override var codexSelectedEffortLevel: String?
        get() = prefs.getString(KEY_CODEX_SELECTED_EFFORT, null)
        set(value) = storeString(KEY_CODEX_SELECTED_EFFORT, value?.lowercase())

    override var codexRemoteSelectedModelId: String?
        get() = prefs.getString(KEY_CODEX_REMOTE_MODEL, null)
        set(value) = storeString(KEY_CODEX_REMOTE_MODEL, value)

    override var codexRemoteSelectedEffortLevel: String?
        get() = prefs.getString(KEY_CODEX_REMOTE_EFFORT, null)
        set(value) = storeString(KEY_CODEX_REMOTE_EFFORT, value?.lowercase())

    override var codexAuthModeName: String
        get() = prefs.getString(KEY_CODEX_AUTH_MODE, null) ?: SIGNED_OUT
        set(value) = storeString(KEY_CODEX_AUTH_MODE, value)

    override var codexOpenAiApiKey: String?
        get() = prefs.getString(KEY_CODEX_OPENAI_KEY, null)
        set(value) = storeString(KEY_CODEX_OPENAI_KEY, value)

    override var codexThirdPartyApiKey: String?
        get() = prefs.getString(KEY_CODEX_THIRD_PARTY_KEY, null)
        set(value) = storeString(KEY_CODEX_THIRD_PARTY_KEY, value)

    override var codexThirdPartyApiConfig: ThirdPartyApiConfig?
        get() = prefs.getString(KEY_CODEX_THIRD_PARTY_CONFIG, null)?.let {
            runCatching { json.decodeFromString(ThirdPartyApiConfig.serializer(), it) }.getOrNull()
        }
        set(value) = storeString(KEY_CODEX_THIRD_PARTY_CONFIG, value?.let {
            json.encodeToString(ThirdPartyApiConfig.serializer(), it)
        })

    override var httpProxyUrl: String?
        get() = prefs.getString(KEY_HTTP_PROXY, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().apply {
                if (value.isNullOrBlank()) remove(KEY_HTTP_PROXY) else putString(KEY_HTTP_PROXY, value.trim())
            }.apply()
        }

    override var geminiApiKey: String?
        get() = prefs.getString(KEY_GEMINI_API_KEY, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().apply {
                if (value.isNullOrBlank()) remove(KEY_GEMINI_API_KEY) else putString(KEY_GEMINI_API_KEY, value.trim())
            }.apply()
        }

    override var thirdPartyApiKey: String?
        get() = prefs.getString(KEY_THIRD_PARTY_API_KEY, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().apply {
                if (value.isNullOrBlank()) {
                    remove(KEY_THIRD_PARTY_API_KEY)
                } else {
                    putString(KEY_THIRD_PARTY_API_KEY, value.trim())
                }
            }.apply()
        }

    override var thirdPartyApiConfig: ThirdPartyApiConfig?
        get() = prefs.getString(KEY_THIRD_PARTY_CONFIG, null)?.let { raw ->
            runCatching { json.decodeFromString(ThirdPartyApiConfig.serializer(), raw) }.getOrNull()
        }
        set(value) {
            prefs.edit().apply {
                if (value == null) {
                    remove(KEY_THIRD_PARTY_CONFIG)
                } else {
                    putString(
                        KEY_THIRD_PARTY_CONFIG,
                        json.encodeToString(ThirdPartyApiConfig.serializer(), value),
                    )
                }
            }.apply()
        }

    override var selectedModelId: String?
        get() = prefs.getString(KEY_SELECTED_MODEL_ID, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().apply {
                if (value.isNullOrBlank()) remove(KEY_SELECTED_MODEL_ID) else putString(KEY_SELECTED_MODEL_ID, value.trim())
            }.apply()
        }

    override var selectedEffortLevel: String?
        get() = prefs.getString(KEY_SELECTED_EFFORT_LEVEL, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().apply {
                if (value.isNullOrBlank()) {
                    remove(KEY_SELECTED_EFFORT_LEVEL)
                } else {
                    putString(KEY_SELECTED_EFFORT_LEVEL, value.trim().lowercase())
                }
            }.apply()
        }

    override var preferredAuthModeName: String
        get() = prefs.getString(KEY_AUTH_MODE, null) ?: SIGNED_OUT
        set(value) {
            prefs.edit().putString(KEY_AUTH_MODE, value).apply()
        }

    override var onboardingCompleted: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING_COMPLETED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_ONBOARDING_COMPLETED, value).apply()
        }

    override var mountSdcardEnabled: Boolean
        get() = prefs.getBoolean(KEY_MOUNT_SDCARD_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_MOUNT_SDCARD_ENABLED, value).apply()
        }

    override var useSdcardWorkspace: Boolean
        get() = prefs.getBoolean(KEY_USE_SDCARD_WORKSPACE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_USE_SDCARD_WORKSPACE, value).apply()
        }

    override var v2DeviceControlMode: String?
        get() = prefs.getString(KEY_V2_DEVICE_CONTROL_MODE, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().apply {
                if (value.isNullOrBlank()) {
                    remove(KEY_V2_DEVICE_CONTROL_MODE)
                } else {
                    putString(KEY_V2_DEVICE_CONTROL_MODE, value.trim())
                }
            }.apply()
        }

    override var v2EmergencyOverlayEnabled: Boolean
        get() = prefs.getBoolean("v2_emergency_overlay_enabled", true)
        set(value) { prefs.edit().putBoolean("v2_emergency_overlay_enabled", value).apply() }

    override var v2UserBlockedPackages: Set<String>
        get() = prefs.getStringSet(KEY_V2_USER_BLOCKED_PACKAGES, emptySet())?.toSet() ?: emptySet()
        set(value) {
            val cleaned = value.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            prefs.edit().putStringSet(KEY_V2_USER_BLOCKED_PACKAGES, cleaned).apply()
        }

    private fun SharedPreferences.Editor.removeLocalCodexSecrets() = remove(KEY_CODEX_OPENAI_KEY)
        .remove(KEY_CODEX_THIRD_PARTY_KEY)
        .remove(KEY_CODEX_THIRD_PARTY_CONFIG)
        .remove(KEY_CODEX_AUTH_MODE)

    private fun SharedPreferences.Editor.removeAgySecrets() = remove(KEY_HTTP_PROXY)
        .remove(KEY_GEMINI_API_KEY)
        .remove(KEY_THIRD_PARTY_API_KEY)
        .remove(KEY_V2_DEVICE_CONTROL_MODE)
        .putString(KEY_AUTH_MODE, SIGNED_OUT)

    override fun clearLocalCodexSecretsSynchronously(): Boolean =
        prefs.edit().removeLocalCodexSecrets().commit() && localCodexSecretsCleared()

    private fun SharedPreferences.Editor.commitWithRemoteClear(): Boolean {
        val committed = remove(KEY_CODEX_REMOTE_BEARER).commit()
        onRemoteSecretsCleared?.invoke()
        return committed && localCodexSecretsCleared() && codexRemoteBearerToken == null
    }

    override fun clearCodexSecretsSynchronously(): Boolean =
        prefs.edit().removeLocalCodexSecrets().commitWithRemoteClear()

    override fun clearAgySecretsSynchronously(): Boolean =
        prefs.edit().removeAgySecrets().commit() && agySecretsCleared()

    override fun clearAuthSecretsSynchronously(): Boolean =
        prefs.edit().removeLocalCodexSecrets().removeAgySecrets().commitWithRemoteClear() && agySecretsCleared()

    companion object {
        private const val PREFS_FILE_NAME = "agydroid_secure_runtime_prefs"
        private const val KEY_LAST_ENGINE = "last_active_engine_kind"
        private const val KEY_CODEX_REMOTE_MODEL = "codex_remote_selected_model_id"
        private const val KEY_CODEX_REMOTE_EFFORT = "codex_remote_selected_effort_level"
        private const val KEY_CODEX_REMOTE_BEARER = "codex_remote_bearer"
        private const val KEY_CODEX_REMOTE_ENDPOINT = "codex_remote_endpoint_url"
        private const val KEY_CODEX_REMOTE_WORKSPACE = "codex_remote_workspace_path"
        private const val KEY_CODEX_SELECTED_MODEL = "codex_selected_model_id"
        private const val KEY_CODEX_SELECTED_EFFORT = "codex_selected_effort_level"
        private const val KEY_CODEX_AUTH_MODE = "codex_auth_mode"
        private const val KEY_CODEX_OPENAI_KEY = "codex_openai_api_key"
        private const val KEY_CODEX_THIRD_PARTY_KEY = "codex_third_party_api_key"
        private const val KEY_CODEX_THIRD_PARTY_CONFIG = "codex_third_party_api_config"
        private const val KEY_HTTP_PROXY = "http_proxy_url"
        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
        private const val KEY_THIRD_PARTY_API_KEY = "third_party_api_key"
        private const val KEY_THIRD_PARTY_CONFIG = "third_party_api_config"
        private const val KEY_SELECTED_MODEL_ID = "selected_model_id"
        private const val KEY_SELECTED_EFFORT_LEVEL = "selected_effort_level"
        private const val KEY_AUTH_MODE = "preferred_auth_mode"
        private const val KEY_ONBOARDING_COMPLETED = "onboarding_completed"
        private const val KEY_MOUNT_SDCARD_ENABLED = "mount_sdcard_enabled"
        private const val KEY_USE_SDCARD_WORKSPACE = "use_sdcard_workspace"
        private const val KEY_V2_DEVICE_CONTROL_MODE = "v2_device_control_mode"
        private const val KEY_V2_USER_BLOCKED_PACKAGES = "v2_user_blocked_packages"
    }
}
