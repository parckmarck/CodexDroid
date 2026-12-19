package io.evanescia.agydroid.core.agent.transport

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class BoundedStdioFrameTransportTest {
    @Test fun terminationFailurePropagatesAfterClosingBothPipesAndCanBeRetried() {
        var closed = 0
        val input = object : ByteArrayInputStream(byteArrayOf()) {
            override fun close() { closed++ }
        }
        val output = object : ByteArrayOutputStream() {
            override fun close() { closed++ }
        }
        var attempts = 0
        val error = IOException("termination failed")
        val transport = BoundedStdioFrameTransport(input, output, onCloseHook = {
            if (++attempts == 1) throw error
        })
        assertTrue(runCatching { transport.close() }.exceptionOrNull() === error)
        assertEquals(2, closed)
        assertTrue(transport.isClosed)
        transport.close()
        transport.close()
        assertEquals(2, attempts)
    }

    @Test
    fun readsUtf8CrLfAndFinalUnterminatedFrameAtByteLimit() = runBlocking {
        val input = "\"中文\"\r\n{}\n\"中文\"".byteInputStream()
        BoundedStdioFrameTransport(input, ByteArrayOutputStream(), maxFrameBytes = 8).use {
            assertEquals("\"中文\"", it.readNextFrame())
            assertEquals("{}", it.readNextFrame())
            assertEquals("\"中文\"", it.readNextFrame())
            assertNull(it.readNextFrame())
        }
    }

    @Test
    fun defaultCeilingAllowsSixteenMiBButNotOneByteMore() = runBlocking {
        val limit = 16 * 1024 * 1024
        val bytes = ByteArray(limit + 2) { 'x'.code.toByte() }
        bytes[0] = '"'.code.toByte()
        bytes[limit - 1] = '"'.code.toByte()
        bytes[limit] = '\r'.code.toByte()
        bytes[limit + 1] = '\n'.code.toByte()
        BoundedStdioFrameTransport(bytes.inputStream(), ByteArrayOutputStream()).use {
            assertEquals(limit, it.readNextFrame()?.length)
            assertNull(it.readNextFrame())
        }
        bytes[limit - 1] = 'x'.code.toByte()
        bytes[limit] = '"'.code.toByte()
        BoundedStdioFrameTransport(bytes.inputStream(), ByteArrayOutputStream()).use {
            assertTrue(runCatching { it.readNextFrame() }.exceptionOrNull() is FrameTooLargeException)
        }
    }

    @Test
    fun oversizedInputClosesWithoutParsingItsSuffix() = runBlocking {
        val input = "\"中文\"\n{}\n".byteInputStream()
        val transport = BoundedStdioFrameTransport(input, ByteArrayOutputStream(), maxFrameBytes = 7)
        val error = runCatching { transport.readNextFrame() }.exceptionOrNull()
        assertTrue(error is FrameTooLargeException)
        assertTrue(transport.isClosed)
        assertNull(transport.readNextFrame())
    }

    @Test
    fun outputIsValidatedBeforeWritingAndHasExactlyOneDelimiter() = runBlocking {
        val output = ByteArrayOutputStream()
        BoundedStdioFrameTransport("".byteInputStream(), output, maxFrameBytes = 8).use {
            assertTrue(runCatching { it.writeFrame("\"中文a\"") }.exceptionOrNull() is FrameTooLargeException)
            assertTrue(runCatching { it.writeFrame("{}\n{}") }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { it.writeFrame("{}\r{}") }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(0, output.size())
            it.writeFrame("\"中文\"\r\n")
            assertEquals("\"中文\"\n", output.toString("UTF-8"))
        }
    }

    @Test
    fun simultaneousWritersCannotInterleaveFrames() = runBlocking {
        val output = ByteArrayOutputStream()
        val frames = List(100) { """{"id":$it}""" }
        BoundedStdioFrameTransport("".byteInputStream(), output).use { transport ->
            frames.map { async(Dispatchers.Default) { transport.writeFrame(it) } }.awaitAll()
        }
        val sent = output.toString("UTF-8").split('\n')
        assertEquals("", sent.last())
        assertEquals(frames.sorted(), sent.dropLast(1).sorted())
    }

    @Test
    fun stderrIsDrainedByADaemonAndRetainsOnlyRecentRedactedLines() = runBlocking {
        val log = "evicted\nAuthorization: Bearer abc123\n${"x".repeat(100_000)}secret-tail\nok\n"
        val stderr = object : ByteArrayInputStream(log.toByteArray()) {
            @Volatile var daemon = false
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                daemon = Thread.currentThread().isDaemon
                return super.read(b, off, len)
            }
        }
        BoundedStdioFrameTransport(
            "{}\n".byteInputStream(), ByteArrayOutputStream(), stderr, maxStderrLines = 2,
        ).use {
            assertEquals("{}", it.readNextFrame())
            assertNull(it.readNextFrame())
            withTimeout(3_000) {
                while (!it.recentDiagnosticTail().endsWith("ok")) delay(5)
            }
            assertTrue(stderr.daemon)
            assertEquals("Authorization: [REDACTED]\nok", it.recentDiagnosticTail())
        }
    }

    @Test
    fun closeUnblocksReaderClosesAllStreamsAndCallsHookOnce() = runBlocking {
        val started = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val input = object : InputStream() {
            override fun read(): Int {
                started.countDown()
                check(closed.await(3, TimeUnit.SECONDS))
                throw IOException("stream closed")
            }
            override fun close() = closed.countDown()
        }
        val closeCount = AtomicInteger()
        val stderr = object : ByteArrayInputStream(byteArrayOf()) {
            override fun close() { closeCount.incrementAndGet() }
        }
        val output = object : ByteArrayOutputStream() {
            override fun close() {
                closeCount.incrementAndGet()
                throw IOException("already closed")
            }
        }
        val hooks = AtomicInteger()
        val transport = BoundedStdioFrameTransport(input, output, stderr, onCloseHook = { hooks.incrementAndGet() })
        val reader = async(Dispatchers.IO) { transport.readNextFrame() }
        assertTrue(started.await(3, TimeUnit.SECONDS))
        List(8) { async(Dispatchers.Default) { transport.close() } }.awaitAll()
        assertNull(reader.await())
        assertEquals(1, hooks.get())
        assertEquals(2, closeCount.get())
        assertTrue(transport.isClosed)
        assertTrue(runCatching { transport.writeFrame("{}") }.exceptionOrNull() is TransportClosedException)
    }

    @Test
    fun unexpectedReadFailureIsNotNormalEof() = runBlocking {
        val original = IOException("pipe failed")
        val input = object : InputStream() {
            override fun read(): Int = throw original
        }
        val transport = BoundedStdioFrameTransport(input, ByteArrayOutputStream())
        val failure = runCatching { transport.readNextFrame() }.exceptionOrNull()
        assertTrue(failure is TransportClosedException)
        // Coroutine stack trace recovery may insert a copy of TransportClosedException.
        assertTrue(generateSequence(failure?.cause) { it.cause }.any { it === original })
        assertTrue(transport.isClosed)
    }

    @Test
    fun writeFailurePreservesCauseAndClosesTransport() = runBlocking {
        val original = IOException("broken pipe")
        val output = object : OutputStream() {
            override fun write(b: Int): Unit = throw original
        }
        val transport = BoundedStdioFrameTransport("".byteInputStream(), output)
        assertFalse(transport.isClosed)
        val failure = runCatching { transport.writeFrame("{}") }.exceptionOrNull()
        assertTrue(failure is TransportClosedException)
        assertTrue(generateSequence(failure?.cause) { it.cause }.any { it === original })
        assertTrue(transport.isClosed)
    }
}
