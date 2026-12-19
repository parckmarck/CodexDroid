package io.evanescia.codexdroid

import androidx.compose.runtime.Composable
import io.evanescia.agydroid.app.navigation.AppNavGraph

@Composable
internal fun CodexNavGraph(hostProvider: CodexHostProvider) {
    AppNavGraph(hostFacade = hostProvider.hostFacade, terminalContent = hostProvider.terminalContent)
}
