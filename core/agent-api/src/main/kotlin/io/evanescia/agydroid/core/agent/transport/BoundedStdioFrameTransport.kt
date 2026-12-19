package io.evanescia.agydroid.core.agent.transport

import io.evanescia.agydroid.core.runtime.SensitiveLogSanitizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.buffer
import okio.source
import okio.utf8Size
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class BoundedStdioFrameTransport(
    private val stdout: InputStream,
    private val stdin: OutputStream,
    private val stderr: InputStream? = null,
    private val maxFrameBytes: Int = DEFAULT_MAX_FRAME_BYTES,
    private val stderrLineSanitizer: (String) -> String = SensitiveLogSanitizer::redact,
    private val maxStderrLines: Int = 80,
    private val onCloseHook: (() -> Unit)? = null,
) : JsonRpcFrameTransport {
    init {
        require(maxFrameBytes in 1..DEFAULT_MAX_FRAME_BYTES)
        require(maxStderrLines > 0)
    }

    private val input = stdout.source().buffer()
    private val readLock = Mutex()
    private val writeLock = Mutex()
    private val closed = AtomicBoolean()
    private val diagnostics = ArrayDeque<String>()
    private val drain = stderr?.let {
        thread(isDaemon = true, name = "agydroid-agent-stderr-drain") { drainDiagnostics(it) }
    }

    override val isClosed: Boolean get() = closed.get()

    override suspend fun readNextFrame(): String? = readLock.withLock {
        if (isClosed) return null
        withContext(Dispatchers.IO) {
            try {
                val line = readBoundedLine()
                if (isClosed) null else line
            } catch (e: IOException) {
                if (isClosed) return@withContext null
                close()
                throw TransportClosedException("Failed reading agent stdout", e)
            } catch (e: FrameTooLargeException) {
                // Never parse the remainder of an oversized frame as a new request.
                close()
                throw e
            }
        }
    }

    private fun readBoundedLine(): String? {
        val limit = maxFrameBytes.toLong()
        val newline = input.indexOf(LF, 0, limit + 1)
        if (newline >= 0) {
            val length = if (newline > 0 && input.buffer[newline - 1] == CR) newline - 1 else newline
            return input.readUtf8(length).also { input.skip(newline + 1 - length) }
        }
        if (input.buffer.size == 0L) return null
        if (input.buffer.size <= limit) return input.buffer.readUtf8().removeSuffix("\r")

        // A CRLF delimiter may start immediately after a full-size payload.
        if (input.buffer[limit] != CR) throw FrameTooLargeException(maxFrameBytes)
        val hasLf = input.request(limit + 2)
        if (hasLf && input.buffer[limit + 1] != LF) throw FrameTooLargeException(maxFrameBytes)
        return input.readUtf8(limit).also { input.skip(if (hasLf) 2L else 1L) }
    }

    override suspend fun writeFrame(jsonPayload: String) = writeLock.withLock {
        if (isClosed) throw TransportClosedException("Agent transport is closed")
        withContext(Dispatchers.IO) {
            val end = jsonPayload.indexOfLast { it != '\r' && it != '\n' } + 1
            if (end > maxFrameBytes || jsonPayload.utf8Size(0, end) > maxFrameBytes) {
                throw FrameTooLargeException(maxFrameBytes)
            }
            val line = jsonPayload.substring(0, end)
            require('\n' !in line && '\r' !in line) { "Expected one NDJSON frame" }
            if (isClosed) throw TransportClosedException("Agent transport is closed")
            try {
                stdin.write(line.toByteArray(Charsets.UTF_8))
                stdin.write('\n'.code)
                stdin.flush()
            } catch (e: IOException) {
                close()
                throw TransportClosedException("Failed writing agent stdin", e)
            }
        }
    }

    private fun drainDiagnostics(stream: InputStream) {
        val source = stream.source().buffer()
        try {
            var discarding = false
            while (!isClosed && !source.exhausted()) {
                val newline = source.indexOf(LF, 0, MAX_DIAGNOSTIC_BYTES + 1)
                if (newline < 0 && source.buffer.size > MAX_DIAGNOSTIC_BYTES) {
                    // Drop the whole line, including split credentials, while still draining the pipe.
                    source.skip(MAX_DIAGNOSTIC_BYTES)
                    discarding = true
                    continue
                }
                val raw = source.buffer.readUtf8Line() ?: break
                if (discarding) {
                    discarding = false
                    continue
                }
                val clean = runCatching { stderrLineSanitizer(raw).trim() }.getOrNull() ?: continue
                if (clean.isNotEmpty()) synchronized(diagnostics) {
                    if (diagnostics.size == maxStderrLines) diagnostics.removeFirst()
                    diagnostics.addLast(clean)
                }
            }
        } catch (_: IOException) {
            // The process may close stderr independently of its JSON stream.
        }
    }

    override fun recentDiagnosticTail(): String = synchronized(diagnostics) {
        diagnostics.joinToString("\n")
    }

    private var terminated = false

    @Synchronized override fun close() {
        if (terminated) return
        closed.set(true)
        // Concurrent callers must wait for the producer, not just observe closed pipes.
        try {
            onCloseHook?.invoke()
            terminated = true
        } finally {
            runCatching { stdin.close() }
            runCatching { stdout.close() }
            runCatching { stderr?.close() }
            drain?.interrupt()
        }
    }

    companion object {
        const val DEFAULT_MAX_FRAME_BYTES = 16 * 1024 * 1024
        private const val MAX_DIAGNOSTIC_BYTES = 8_192L
        private const val LF: Byte = 10
        private const val CR: Byte = 13
    }
}
