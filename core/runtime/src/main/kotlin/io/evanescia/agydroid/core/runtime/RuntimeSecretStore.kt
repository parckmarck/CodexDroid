package io.evanescia.agydroid.core.runtime

import android.content.Context
import kotlinx.serialization.Serializable

enum class AgyAuthMode {
    UNAUTHENTICATED,
    GOOGLE_OAUTH,
    GEMINI_API_KEY,
    THIRD_PARTY_API,
}

@Serializable
data class InstalledBinaryMetadata(
    val version: String,
    val sha256: String,
    val trustLevel: SourceTrustLevel,
    val sourceDescription: String,
    val installedAtEpochMs: Long,
)

interface RuntimeSecretStore : HostSecretStore {
    var preferredAuthMode: AgyAuthMode
        get() {
            val name = preferredAuthModeName
            return AgyAuthMode.entries.firstOrNull { it.name == name }
                ?: AgyAuthMode.UNAUTHENTICATED
        }
        set(value) {
            preferredAuthModeName = value.name
        }
    var activeBinaryMetadata: InstalledBinaryMetadata?
    var backupBinaryMetadata: InstalledBinaryMetadata?
}

class InMemoryRuntimeSecretStore(
    httpProxyUrl: String? = null,
    geminiApiKey: String? = null,
    thirdPartyApiKey: String? = null,
    thirdPartyApiConfig: ThirdPartyApiConfig? = null,
    selectedModelId: String? = null,
    selectedEffortLevel: String? = null,
    preferredAuthMode: AgyAuthMode = AgyAuthMode.UNAUTHENTICATED,
    @Volatile override var activeBinaryMetadata: InstalledBinaryMetadata? = null,
    @Volatile override var backupBinaryMetadata: InstalledBinaryMetadata? = null,
    onboardingCompleted: Boolean = false,
    mountSdcardEnabled: Boolean = false,
    useSdcardWorkspace: Boolean = false,
    v2DeviceControlMode: String? = null,
    v2UserBlockedPackages: Set<String> = emptySet(),
    v2EmergencyOverlayEnabled: Boolean = true,
) : InMemoryHostSecretStore(
    httpProxyUrl = httpProxyUrl,
    geminiApiKey = geminiApiKey,
    thirdPartyApiKey = thirdPartyApiKey,
    thirdPartyApiConfig = thirdPartyApiConfig,
    selectedModelId = selectedModelId,
    selectedEffortLevel = selectedEffortLevel,
    preferredAuthModeName = preferredAuthMode.name,
    onboardingCompleted = onboardingCompleted,
    mountSdcardEnabled = mountSdcardEnabled,
    useSdcardWorkspace = useSdcardWorkspace,
    v2DeviceControlMode = v2DeviceControlMode,
    v2UserBlockedPackages = v2UserBlockedPackages,
    v2EmergencyOverlayEnabled = v2EmergencyOverlayEnabled,
), RuntimeSecretStore

class AndroidEncryptedSecretStore(context: Context) : AndroidEncryptedHostSecretStore(context), RuntimeSecretStore {
    override var activeBinaryMetadata: InstalledBinaryMetadata?
        get() = readMetadata(KEY_ACTIVE_BINARY_META)
        set(value) = writeMetadata(KEY_ACTIVE_BINARY_META, value)

    override var backupBinaryMetadata: InstalledBinaryMetadata?
        get() = readMetadata(KEY_BACKUP_BINARY_META)
        set(value) = writeMetadata(KEY_BACKUP_BINARY_META, value)

    private fun readMetadata(key: String): InstalledBinaryMetadata? =
        prefs.getString(key, null)?.let { raw ->
            runCatching { json.decodeFromString(InstalledBinaryMetadata.serializer(), raw) }.getOrNull()
        }

    private fun writeMetadata(key: String, value: InstalledBinaryMetadata?) {
        prefs.edit().apply {
            if (value == null) remove(key) else putString(key, json.encodeToString(InstalledBinaryMetadata.serializer(), value))
        }.apply()
    }

    private companion object {
        const val KEY_ACTIVE_BINARY_META = "active_binary_metadata"
        const val KEY_BACKUP_BINARY_META = "backup_binary_metadata"
    }
}
