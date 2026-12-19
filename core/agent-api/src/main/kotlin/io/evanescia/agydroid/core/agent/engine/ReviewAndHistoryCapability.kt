package io.evanescia.agydroid.core.agent.engine

sealed interface ReviewTargetSpec {
    data object UncommittedChanges : ReviewTargetSpec
    data class BaseBranch(val branch: String) : ReviewTargetSpec
    data class Commit(val sha: String, val title: String? = null) : ReviewTargetSpec
    data class Custom(val instructions: String) : ReviewTargetSpec
}

interface ReviewAndHistoryCapability {
    suspend fun startCodeReview(targetSpec: ReviewTargetSpec): Result<Unit>
    suspend fun forkCurrentSession(): Result<String>
    suspend fun compactCurrentSession(): Result<Unit>
    suspend fun revertLastTurn(): Result<Unit>
}
