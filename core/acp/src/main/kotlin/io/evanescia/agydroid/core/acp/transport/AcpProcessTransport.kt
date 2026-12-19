package io.evanescia.agydroid.core.acp.transport

import io.evanescia.agydroid.core.agent.transport.BoundedStdioFrameTransport
import io.evanescia.agydroid.core.agent.transport.JsonRpcFrameTransport
import io.evanescia.agydroid.core.runtime.SensitiveLogSanitizer
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

typealias FrameTooLargeException = io.evanescia.agydroid.core.agent.transport.FrameTooLargeException
typealias TransportClosedException = io.evanescia.agydroid.core.agent.transport.TransportClosedException

/**
 * Bounded UTF-8 NDJSON line transport (`16 MB` single-line ceiling) preventing host OOM on malformed
 * frames while strictly isolating `stderr` diagnostic logs from `stdout` JSON-RPC 2.0 traffic.
 */
class AcpProcessTransport(
    private val maxFrameBytes: Int = DEFAULT_MAX_FRAME_BYTES,
) {
    // The binary smoke probe reuses the raw stream between calls. Do not prefetch the next line.
    fun readBoundedLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream(1024)
        var sawAnyByte = false
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (sawAnyByte) decodeTrimmedCr(buffer.toByteArray()) else null
            }
            sawAnyByte = true
            if (b == '\n'.code) {
                return decodeTrimmedCr(buffer.toByteArray())
            }
            if (buffer.size() >= maxFrameBytes) {
                throw FrameTooLargeException(maxFrameBytes)
            }
            buffer.write(b)
        }
    }

    /**
     * Wraps a live `stdin`/`stdout`/`stderr` stream triplet into a thread-safe [DuplexSession]
     * with bounded `stdout` framing and non-blocking `stderr` ring-buffer capture.
     */
    fun attachStreams(
        stdout: InputStream,
        stdin: OutputStream,
        stderr: InputStream? = null,
        stderrLineSanitizer: (String) -> String = SensitiveLogSanitizer::redact,
        maxStderrLines: Int = 80,
        onCloseHook: (() -> Unit)? = null,
    ): DuplexSession =
        DuplexSession(
            BoundedStdioFrameTransport(
                stdout = stdout,
                stdin = stdin,
                stderr = stderr,
                maxFrameBytes = maxFrameBytes,
                stderrLineSanitizer = stderrLineSanitizer,
                maxStderrLines = maxStderrLines,
                onCloseHook = onCloseHook,
            ),
        )

    private fun decodeTrimmedCr(bytes: ByteArray): String {
        val length = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) {
            bytes.size - 1
        } else {
            bytes.size
        }
        return String(bytes, 0, length, StandardCharsets.UTF_8)
    }

    class DuplexSession internal constructor(
        val frameTransport: JsonRpcFrameTransport,
    ) : Closeable {
        // Blocking compatibility API. JsonRpcConnection uses the suspending transport directly.
        fun readNextFrameLine(): String? = runBlocking { frameTransport.readNextFrame() }

        fun writeFrameLine(jsonSingleLine: String) {
            runBlocking { frameTransport.writeFrame(jsonSingleLine) }
        }

        fun recentStderrSummary(maxLines: Int = 15): String =
            frameTransport.recentDiagnosticTail().lines().takeLast(maxLines).joinToString("\n")

        fun isClosed(): Boolean = frameTransport.isClosed

        override fun close() = frameTransport.close()
    }

    companion object {
        const val DEFAULT_MAX_FRAME_BYTES: Int = BoundedStdioFrameTransport.DEFAULT_MAX_FRAME_BYTES
    }
}
