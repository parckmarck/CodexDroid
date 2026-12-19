package io.evanescia.agydroid.core.codex.bridge

import io.evanescia.agydroid.core.codex.protocol.DynamicToolCallOutputContentItem
import io.evanescia.agydroid.core.codex.protocol.DynamicToolCallParams
import io.evanescia.agydroid.core.codex.protocol.DynamicToolCallResponse
import io.evanescia.agydroid.core.codex.protocol.DynamicToolSpec
import io.evanescia.agydroid.core.mcp.DeviceToolRegistry
import io.evanescia.agydroid.core.mcp.DirectToolContentItem
import io.evanescia.agydroid.core.mcp.HostSecurityGuard.AuthorizationMode
import io.evanescia.agydroid.core.mcp.LocalMcpServer
import kotlinx.serialization.json.JsonObject

data class EmergencyLocalHaltResult(
    val guardHaltElapsedMs: Long,
    val driverAbortElapsedMs: Long,
    val abortedDrivers: Boolean,
)

class DynamicToolDeviceBridge(internal val mcpServer: LocalMcpServer) {
    val securityGuard get() = mcpServer.securityGuard
    val deviceRouter get() = mcpServer.deviceRouter

    private val sessionLock = Any()
    private var sessionId: String? = null
    private var closed = false

    fun exportDynamicTools(): List<DynamicToolSpec> {
        val tools = when (securityGuard.currentAuthorizationMode()) {
            AuthorizationMode.DISABLED -> return emptyList()
            AuthorizationMode.OBSERVE_ONLY -> DeviceToolRegistry.toolDescriptors.filter {
                DeviceToolRegistry.isReadOnlyObservationTool(it.name)
            }
            AuthorizationMode.FULL_CONTROL -> DeviceToolRegistry.toolDescriptors
        }
        return tools.map {
            DynamicToolSpec(type = "function", name = it.name, description = it.description, inputSchema = it.inputSchema)
        }
    }

    fun openSession(): String = synchronized(sessionLock) {
        check(!securityGuard.isHalted) { HALTED }
        sessionId ?: mcpServer.openDirectSession().also {
            sessionId = it
            closed = false
        }
    }

    suspend fun closeSession() {
        val previous = synchronized(sessionLock) {
            closed = true
            sessionId.also { sessionId = null }
        }
        if (previous != null) mcpServer.closeDirectSession(previous)
    }

    suspend fun resetSession(): String {
        closeSession()
        return openSession()
    }

    fun onTurnBoundary(abortDrivers: Boolean = true) = mcpServer.onTurnBoundary(abortDrivers)

    fun emergencyHaltLocal(abortDrivers: Boolean = true): EmergencyLocalHaltResult {
        val start = System.nanoTime()
        securityGuard.triggerEmergencyHalt()
        mcpServer.onTurnBoundary(abortDrivers = false)
        val revoked = System.nanoTime()
        val aborted = abortDrivers && deviceRouter.abortActiveDriverProcessesSync().isEmpty()
        return EmergencyLocalHaltResult(
            guardHaltElapsedMs = (revoked - start) / 1_000_000,
            driverAbortElapsedMs = if (abortDrivers) (System.nanoTime() - revoked) / 1_000_000 else 0,
            abortedDrivers = aborted,
        )
    }

    suspend fun handleToolCall(params: DynamicToolCallParams): DynamicToolCallResponse = handleToolCall(params, null)

    internal suspend fun handleToolCall(params: DynamicToolCallParams, expectedTurnId: Long?): DynamicToolCallResponse {
        if (securityGuard.isHalted) return failure(HALTED)
        if (!securityGuard.isDeviceControlAuthorized) return failure("[UNAUTHORIZED] Device control is disabled")
        val arguments = params.arguments as? JsonObject
            ?: return failure("[INVALID_ARGUMENTS] Tool arguments must be a JSON object")

        // Only the first call may open lazily. An invalidated ID stays bound until explicit reset.
        val id = synchronized(sessionLock) {
            if (closed) return failure("[SESSION_TERMINATED] Device session is closed")
            sessionId ?: try {
                openSession()
            } catch (e: IllegalStateException) {
                // Halt may have won the guard lock after the fast check above.
                if (securityGuard.isHalted) return failure(HALTED)
                throw e
            }
        }
        val result = mcpServer.executeDirectToolCall(id, params.callId, params.tool, arguments, expectedTurnId)
        val items = result.content.map { item ->
            when (item) {
                is DirectToolContentItem.Text -> {
                    // Keep the host's existing MCP error code intact for HTTP clients.
                    val text = if (result.isError && item.text.startsWith(PASSWORD_FIELD)) {
                        "[PASSWORD_FIELD_BLOCKED]" + item.text.removePrefix(PASSWORD_FIELD)
                    } else item.text
                    DynamicToolCallOutputContentItem.inputText(text)
                }
                is DirectToolContentItem.Image ->
                    DynamicToolCallOutputContentItem.inputImage("data:${item.mimeType};base64,${item.base64Data}")
            }
        }.ifEmpty {
            listOf(DynamicToolCallOutputContentItem.inputText(if (result.isError) "Device tool failed" else "OK"))
        }
        return DynamicToolCallResponse(success = !result.isError, contentItems = items)
    }

    private fun failure(message: String) = DynamicToolCallResponse(
        success = false,
        contentItems = listOf(DynamicToolCallOutputContentItem.inputText(message)),
    )

    private companion object {
        const val HALTED = "[HALTED] Emergency stop circuit breaker is active"
        const val PASSWORD_FIELD = "[SENSITIVE_PASSWORD_FIELD]"
    }
}
