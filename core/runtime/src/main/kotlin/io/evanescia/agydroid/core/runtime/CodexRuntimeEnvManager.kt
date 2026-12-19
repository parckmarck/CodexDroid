package io.evanescia.agydroid.core.runtime

import android.content.Context
import io.evanescia.agydroid.core.agent.model.ProductProfile
import io.evanescia.agydroid.core.runtime.codex.CodexRuntimeInstaller

class CodexRuntimeEnvManager(
    context: Context,
    paths: RuntimePaths = RuntimePaths.fromAppDataDir(
        context.filesDir.parentFile ?: context.filesDir, context.applicationInfo.nativeLibraryDir,
    ),
    secretStore: RuntimeSecretStore = AndroidEncryptedSecretStore(context),
) : LocalRuntimeEnvManager(
    context = context,
    profile = ProductProfile.CODEX_STANDALONE_FULL,
    paths = paths,
    secretStore = secretStore,
    bootstrapInstaller = BootstrapInstaller(paths, minimumFreeBytes = CodexRuntimeInstaller.MIN_FREE_BYTES_CODEX_ONLY),
)
