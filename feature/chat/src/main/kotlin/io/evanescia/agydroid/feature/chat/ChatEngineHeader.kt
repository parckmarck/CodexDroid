package io.evanescia.agydroid.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.evanescia.agydroid.core.agent.engine.RemoteEndpointStatus
import io.evanescia.agydroid.core.agent.model.ConnectionState
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.RateLimitSummary
import io.evanescia.agydroid.core.designsystem.EvanesciaPalette
import kotlinx.coroutines.delay

private fun connectionBadge(state: ConnectionState): String = when (state) {
    ConnectionState.READY -> "[在线]"
    ConnectionState.CONNECTING -> "[握手中]"
    ConnectionState.CRASH_CIRCUIT_OPEN -> "[已熔断]"
    ConnectionState.INCOMPATIBLE_PROTOCOL -> "[版本不兼容]"
    ConnectionState.DISCONNECTED -> "[未连接]"
}

@Composable
internal fun ChatEngineHeader(
    title: String,
    mode: TopBarEngineMode,
    connectionState: ConnectionState,
    connectionMessage: String,
    rateLimit: RateLimitSummary?,
    remoteEndpoint: RemoteEndpointStatus?,
    probing: Boolean,
    onProbe: (() -> Unit)?,
    onSwitch: (EngineKind) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            title, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.titleMedium, color = EvanesciaPalette.FrostText,
        )
        if (rateLimit != null) RateLimitBadge(rateLimit)
    }
    if (mode is TopBarEngineMode.Switcher) {
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            mode.items.forEach { item ->
                FilterChip(
                    selected = item.selected,
                    onClick = { if (!item.selected) onSwitch(item.kind) },
                    label = { Text(item.shortLabel, style = MaterialTheme.typography.labelMedium) },
                )
            }
        }
    }
    val status = when (mode) {
        is TopBarEngineMode.RemoteStatusOnly -> mode
        is TopBarEngineMode.Switcher -> if (onProbe != null) ChatAdaptivePolicy.remoteStatus(remoteEndpoint) else null
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val message = remember(connectionMessage) { ChatAdaptivePolicy.redactStatus(connectionMessage) }
        Text(
            "${connectionBadge(connectionState)} $message",
            modifier = Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall,
            color = when (connectionState) {
                ConnectionState.READY -> EvanesciaPalette.SakuraSoft
                ConnectionState.CRASH_CIRCUIT_OPEN,
                ConnectionState.INCOMPATIBLE_PROTOCOL -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        if (status != null) {
            AssistChip(
                modifier = Modifier.weight(2f, fill = false),
                enabled = status.isConfigured && !probing && onProbe != null,
                onClick = { onProbe?.invoke() },
                label = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(status.hostLabel, modifier = Modifier.weight(1f, fill = false)
                            .horizontalScroll(rememberScrollState()),
                            maxLines = 1, style = MaterialTheme.typography.labelMedium)
                        status.latencyMs?.let {
                            Text(
                                "${it}ms",
                                modifier = Modifier.background(EvanesciaPalette.MoonVioletContainer, RoundedCornerShape(4.dp))
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                                color = EvanesciaPalette.OnMoonVioletContainer,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                        if (status.isConfigured) Text(if (probing) "测速中" else "测速")
                    }
                },
            )
        }
    }
}

@Composable
private fun RateLimitBadge(rateLimit: RateLimitSummary) {
    var now by remember(rateLimit) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(rateLimit) {
        val reset = rateLimit.resetsAtEpochMs ?: return@LaunchedEffect
        while (reset > now) {
            delay((reset - now - 1) % 60_000L + 1)
            now = System.currentTimeMillis()
        }
    }
    Text(
        ChatAdaptivePolicy.formatRateLimitBadge(rateLimit, now),
        modifier = Modifier.widthIn(max = 208.dp)
            .background(EvanesciaPalette.ArbiterGoldContainer, RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        color = EvanesciaPalette.ArbiterGoldBright,
        style = MaterialTheme.typography.labelSmall,
    )
}
