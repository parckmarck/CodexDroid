package io.evanescia.agydroid.core.agent.engine

import io.evanescia.agydroid.core.agent.model.ImageAttachmentPayload

interface SteerableTurnCapability {
    /** Only steer the current streaming turn. Never retry against a subsequent turn. */
    suspend fun steerActiveTurn(text: String, images: List<ImageAttachmentPayload> = emptyList()): Result<Unit>
}
