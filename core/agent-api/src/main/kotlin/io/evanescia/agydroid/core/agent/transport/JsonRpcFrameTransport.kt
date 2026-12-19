package io.evanescia.agydroid.core.agent.transport

import java.io.Closeable
import java.io.IOException

interface JsonRpcFrameTransport : Closeable {
    val isClosed: Boolean

    /** Returns null at EOF or on normal close. Framing does not validate the JSON-RPC dialect. */
    suspend fun readNextFrame(): String?

    /** Concurrent writers send complete frames, never interleaved fragments. */
    suspend fun writeFrame(jsonPayload: String)

    fun recentDiagnosticTail(): String
}

class FrameTooLargeException(val maxBytes: Int) :
    IllegalStateException("JSON-RPC frame exceeded $maxBytes UTF-8 bytes")

class TransportClosedException(message: String, cause: Throwable? = null) : IOException(message, cause)
