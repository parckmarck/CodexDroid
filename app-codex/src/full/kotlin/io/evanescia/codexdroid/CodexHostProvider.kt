package io.evanescia.codexdroid

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.compose.runtime.Composable
import io.evanescia.agydroid.core.runtime.CodexRuntimeEnvManager
import io.evanescia.agydroid.feature.terminal.TerminalScreen

class CodexHostProvider(runtime: CodexRuntimeEnvManager) {
    constructor(context: Context) : this(CodexRuntimeEnvManager(context))

    val hostFacade = runtime.hostFacade
    val terminalContent: (@Composable () -> Unit)? = { TerminalScreen(runtime) }

    @SuppressLint("InlinedApi") // The caller supplies SDK_INT so the boundary is unit-testable.
    fun foregroundServiceType(sdk: Int): Int =
        if (sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
}
