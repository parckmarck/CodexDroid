package io.evanescia.agydroid.core.runtime.codex

import io.evanescia.agydroid.core.codex.protocol.CodexJson
import io.evanescia.agydroid.core.codex.protocol.InitializeResponse
import io.evanescia.agydroid.core.runtime.ProcessGroupLauncher
import io.evanescia.agydroid.core.runtime.ProotCommandBuilder.ProotInvocation
import io.evanescia.agydroid.core.runtime.LocalRuntimeEnvManager
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import java.io.File
import java.io.InputStream
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

fun interface CodexSmokeTester {
    suspend fun runSmokeTest(codexFile: File, httpProxyUrl: String?): CodexSmokeOutcome
}

data class CodexSmokeOutcome(
    val passed: Boolean,
    val versionOutput: String = "",
    val userAgent: String = "",
    val failureReason: String = "",
)

private const val INITIALIZE =
    """{"id":1,"method":"initialize","params":{"clientInfo":{"name":"codexdroid-smoke","version":"1.0"},"capabilities":{"experimentalApi":true}}}"""
private val smokeJson = Json(CodexJson) { isLenient = false }

private fun InputStream.drainAsync(): FutureTask<String> {
    val task = FutureTask { LocalRuntimeEnvManager.readBoundedCommandOutput(this) }
    thread(isDaemon = true, name = "codex-drain") { task.run() }
    return task
}

private inline fun <T> ProotInvocation.withProcess(block: (Process) -> T): T {
    val group = ProcessGroupLauncher.startInNewProcessGroup(command, environment, workingDirectory)
    return try {
        group.process.errorStream.drainAsync()
        block(group.process)
    } finally {
        group.terminateProcessGroup()
    }
}

internal fun runAptProcess(invocation: ProotInvocation): Int = invocation.withProcess { process ->
    process.inputStream.drainAsync()
    process.outputStream.close()
    if (process.waitFor(15, TimeUnit.MINUTES)) process.exitValue() else -1
}

private fun readInitializeResponse(input: InputStream): InitializeResponse {
    val reader = input.bufferedReader(Charsets.UTF_8)
    val line = StringBuilder()
    while (true) {
        val next = reader.read()
        check(next != -1) { "EOF before initialize response" }
        if (next != '\n'.code) {
            check(line.length < 1024 * 1024) { "Oversized initialize frame" }
            line.append(next.toChar())
            continue
        }
        val frame = runCatching { smokeJson.parseToJsonElement(line.toString()) }.getOrNull()
        line.setLength(0)
        if (frame !is JsonObject || frame["id"] != JsonPrimitive(1)) continue
        check("method" !in frame && ("jsonrpc" !in frame || frame["jsonrpc"] == JsonPrimitive("2.0")))
        check("error" !in frame || frame["error"] == JsonNull)
        val result = frame["result"] as? JsonObject ?: error("Missing initialize result")
        check((result["userAgent"] as? JsonPrimitive)?.isString == true)
        return smokeJson.decodeFromJsonElement<InitializeResponse>(result).also {
            check(it.userAgent.isNotBlank())
        }
    }
}

/** Direct execution is for local fixtures; the Android installer supplies a proot invocation. */
internal fun runOpenStdinCodexSmokeTest(
    codexFile: File,
    timeoutSeconds: Long = CodexRuntimeInstaller.SMOKE_TEST_TIMEOUT_SECONDS,
    invocation: (List<String>) -> ProotInvocation = { args ->
        ProotInvocation(args, emptyMap(), requireNotNull(codexFile.absoluteFile.parentFile))
    },
): CodexSmokeOutcome {
    val host = codexFile.resolveSibling("codex-code-mode-host")
    if (!codexFile.isExecutableBinary() || !host.isExecutableBinary()) {
        return CodexSmokeOutcome(false, failureReason = "Missing or non-executable Codex pair")
    }
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
    fun remaining(): Long = (deadline - System.nanoTime()).also { if (it <= 0) throw TimeoutException() }

    return try {
        val version = invocation(listOf(codexFile.absolutePath, "--version")).withProcess { process ->
            val stdout = process.inputStream.drainAsync()
            process.outputStream.close()
            if (!process.waitFor(remaining(), TimeUnit.NANOSECONDS)) throw TimeoutException()
            check(process.exitValue() == 0)
            stdout.get(remaining(), TimeUnit.NANOSECONDS).trim()
        }
        remaining()
        invocation(listOf(codexFile.absolutePath, "app-server", "--stdio")).withProcess { process ->
            val stdin = process.outputStream.bufferedWriter(Charsets.UTF_8)
            stdin.write("$INITIALIZE\n")
            stdin.flush()
            // A blocking read must not outlive the deadline or require closing stdin to finish.
            val response = FutureTask { readInitializeResponse(process.inputStream) }
            thread(isDaemon = true, name = "codex-initialize") { response.run() }
            val result = response.get(remaining(), TimeUnit.NANOSECONDS)
            remaining()
            stdin.write("{\"method\":\"initialized\"}\n")
            stdin.flush()
            CodexSmokeOutcome(true, version, result.userAgent)
        }
    } catch (_: TimeoutException) {
        CodexSmokeOutcome(false, failureReason = "Codex smoke test timed out after ${timeoutSeconds}s")
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw e
    } catch (_: Exception) {
        CodexSmokeOutcome(false, failureReason = "Codex version or initialize check failed")
    }
}
