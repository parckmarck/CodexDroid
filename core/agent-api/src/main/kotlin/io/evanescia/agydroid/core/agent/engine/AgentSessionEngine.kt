package io.evanescia.agydroid.core.agent.engine

import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.ImageAttachmentPayload
import io.evanescia.agydroid.core.agent.model.StopOutcome
import io.evanescia.agydroid.core.agent.model.UnifiedChatSessionState
import kotlinx.coroutines.flow.StateFlow

interface AgentSessionEngine {
    val kind: EngineKind

    /** Turn transitions must be published immediately, even when text deltas are throttled. */
    val state: StateFlow<UnifiedChatSessionState>

    suspend fun ensureConnected(workspacePath: String): Result<String>
    suspend fun startNewSession(workspacePath: String): Result<String>
    suspend fun loadSession(sessionId: String, workspacePath: String): Result<Unit>
    suspend fun listSessions(workspacePath: String): Result<Unit>

    /** Returns true only after claiming the turn. The turn itself runs outside the caller's scope. */
    fun submitPrompt(
        text: String,
        images: List<ImageAttachmentPayload> = emptyList(),
        workspacePath: String,
        onError: ((Throwable) -> Unit)? = null,
    ): Boolean

    fun cancelActiveTurn()
    suspend fun emergencyStop(timeoutMs: Long = 2_000L, stopBackend: Boolean = false): StopOutcome

    /** Cancel reconnects and release the process group and lock before returning. Throw on failure. */
    suspend fun disconnect(reason: String, forgetSession: Boolean = false)

    /** Engines with a crash circuit breaker must also reset it on explicit reconnect. */
    suspend fun manualReconnect(workspacePath: String): Result<String> {
        disconnect("正在重新连接")
        return ensureConnected(workspacePath)
    }

    suspend fun selectModel(modelId: String): Result<String>
    suspend fun selectEffort(effortCliValue: String): Result<String>
    fun submitApprovalDecision(requestKey: String, optionId: String)
    fun cancelApprovalPrompt(requestKey: String)

    val steerCapability: SteerableTurnCapability? get() = null
    val reviewAndHistoryCapability: ReviewAndHistoryCapability? get() = null
    val remoteEndpointCapability: RemoteEndpointCapability? get() = null
    val binaryRollbackCapability: BinaryRollbackCapability? get() = null
    val userInputCapability: UserInputCapability? get() = null
}

interface UserInputCapability {
    fun submitUserInputAnswers(requestKey: String, answersByQuestionId: Map<String, List<String>>)
    fun cancelUserInputPrompt(requestKey: String)
}

fun interface BinaryRollbackCapability {
    suspend fun rollbackBinaryAndReconnect(workspacePath: String): Result<String>
}
