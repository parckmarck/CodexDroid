package io.evanescia.codexdroid

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.compose.runtime.Composable
import io.evanescia.agydroid.core.runtime.RemoteCodexHostContainer

class CodexHostProvider(container: RemoteCodexHostContainer) {
    constructor(context: Context) : this(RemoteCodexHostContainer(context))

    val hostFacade = container.hostFacade
    val terminalContent: (@Composable () -> Unit)? = null

    @SuppressLint("InlinedApi") // The caller supplies SDK_INT so the boundary is unit-testable.
    fun foregroundServiceType(sdk: Int): Int =
        if (sdk >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
}
