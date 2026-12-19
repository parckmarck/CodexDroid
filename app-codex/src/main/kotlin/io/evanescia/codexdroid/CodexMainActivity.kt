package io.evanescia.codexdroid

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.lifecycleScope
import io.evanescia.agydroid.core.designsystem.EvanesciaSplashOverlay
import io.evanescia.agydroid.core.designsystem.EvanesciaTheme
import kotlinx.coroutines.launch

class CodexMainActivity : ComponentActivity() {
    private val app get() = application as CodexDroidApp

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        CodexSessionService.ensureNotificationChannel(this)
        setContent {
            EvanesciaTheme {
                var showSplash by rememberSaveable { mutableStateOf(true) }
                Box(Modifier.fillMaxSize()) {
                    CodexNavGraph(app.hostProvider)
                    if (showSplash) {
                        EvanesciaSplashOverlay(
                            onFinished = { showSplash = false },
                            productName = stringResource(R.string.app_name),
                            subtitle = "Codex Android 客户端",
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val host = app.hostFacade
        host.deviceControl.refreshEmergencyOverlay()
        lifecycleScope.launch {
            host.authFor(host.engineOrchestrator.activeEngine.value.kind).onHostActivityResumed()
        }
    }
}
