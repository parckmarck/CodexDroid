package io.evanescia.agydroid.core.agent.engine

import kotlinx.coroutines.flow.StateFlow

data class RemoteEndpointStatus(
    val url: String,
    val workspacePath: String,
    val hasSavedToken: Boolean,
    val latencyMs: Long? = null,
)

interface RemoteEndpointCapability {
    val endpoint: StateFlow<RemoteEndpointStatus?>

    /** Validate transport security before sending credentials. Never expose the token in [endpoint]. */
    suspend fun configureEndpoint(url: String, bearerToken: String, workspacePath: String): Result<Unit>
    suspend fun probeLatencyMs(): Result<Long>
    suspend fun selectWorkspace(workspacePath: String): Result<Unit>
    suspend fun clearEndpoint()
}
