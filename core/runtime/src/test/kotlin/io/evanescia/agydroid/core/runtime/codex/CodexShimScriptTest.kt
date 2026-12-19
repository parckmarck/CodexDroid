package io.evanescia.agydroid.core.runtime.codex

import io.evanescia.agydroid.core.runtime.ProcessGroupLauncher
import io.evanescia.agydroid.core.runtime.RuntimePaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

class CodexShimScriptTest {
    @get:Rule val temp = TemporaryFolder()
    private val root = generateSequence(File(".").canonicalFile) { it.parentFile }
        .first { it.resolve("app/src/main/assets/shims/agy").isFile }
    private val shims = root.resolve("app/src/main/assets/shims")
    private val codexShims = listOf("codex", root.resolve("app-codex/src/full/assets/shims/codex").path)
    private val paths by lazy { RuntimePaths(temp.root, "/native") }
    private val active by lazy { temp.root.resolve("real bin") }
    private val next by lazy { paths.filesDir.resolve("next") }
    private val failed by lazy { paths.runDir.resolve("codex-update-failed.tx") }

    private data class Result(val exit: Int, val out: String, val err: String)

    private fun start(shim: String, args: List<String>, env: Map<String, String> = emptyMap()): Process {
        val builder = ProcessBuilder(listOf("/bin/sh", shims.resolve(shim).path) + args)
        with(builder.environment()) {
            remove("CODEX_HOME")
            put("AGY_APP_FILES_DIR", paths.filesDir.path)
            put("CODEX_REAL_BIN_DIR", active.path)
            put("CODEX_SMOKE_TIMEOUT_SEC", "1")
            putAll(env)
        }
        return builder.start()
    }

    private fun run(
        vararg args: String,
        shim: String = "codex",
        env: Map<String, String> = emptyMap(),
    ): Result {
        val process = start(shim, args.toList(), env)
        process.outputStream.close()
        try {
            assertTrue("Hung shim: ${args.toList()}", process.waitFor(12, TimeUnit.SECONDS))
            return Result(
                process.exitValue(),
                process.inputStream.bufferedReader().use { it.readText() }.trim(),
                process.errorStream.bufferedReader().use { it.readText() }.trim(),
            )
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun executable(file: File, text: String) {
        file.parentFile!!.mkdirs()
        file.writeText(text)
        assertTrue(file.setExecutable(true, true))
    }

    private fun pair(dir: File, version: String, handshake: String = LIVE) {
        executable(dir.resolve("codex-code-mode-host"), "#!/bin/sh\necho host-$version\n")
        executable(dir.resolve("codex"), """
            #!/bin/sh
            dir=${'$'}{0%/*}
            case "${'$'}{1:-}" in
                --version) echo cli-$version; exit 0 ;;
                app-server)
                    [ "${'$'}2" = --stdio ] || exit 2
                    [ "${'$'}("${'$'}dir/codex-code-mode-host")" = host-$version ] || exit 3
                    IFS= read -r request || exit 4
                    case "${'$'}request" in *'"method":"initialize"'*'"experimentalApi":true'*) ;; *) exit 5 ;; esac
                    if [ "${'$'}dir" = "${'$'}CODEX_REAL_BIN_DIR" ] && [ "${'$'}{REJECT_ACTIVE:-}" = "$version" ]; then
                        echo '{"id":1,"error":{"code":-1}}'
                        exit 0
                    fi
                    $handshake
                    IFS= read -r ack
                    ;;
                update|self-update)
                    touch "${'$'}AGY_APP_FILES_DIR/ran-update"
                    for name in codex-code-mode-host codex; do
                        mv "${'$'}AGY_APP_FILES_DIR/next/${'$'}name" "${'$'}dir/${'$'}name" || exit 6
                    done
                    exit "${'$'}{UPDATE_EXIT:-0}"
                    ;;
                *) printf '%s\n' "${'$'}CODEX_HOME" "${'$'}{TEST_PREFERENCE:-}" "${'$'}@" ;;
            esac
        """.trimIndent() + "\n")
    }

    private fun expectVersion(dir: File, version: String) {
        assertTrue(dir.resolve("codex").readText().contains("echo cli-$version;"))
        assertTrue(dir.resolve("codex-code-mode-host").readText().contains("echo host-$version\n"))
        assertTrue(dir.resolve("codex").canExecute())
        assertTrue(dir.resolve("codex-code-mode-host").canExecute())
    }

    @Test fun allShellScriptsAndShimsPassPosixSyntax() {
        val scripts = root.resolve("scripts").listFiles().orEmpty().filter { it.extension == "sh" }
        val assets = shims.listFiles().orEmpty().filter { it.isFile }
        assertTrue(scripts.isNotEmpty() && assets.any { it.name == "codex" })
        for (script in scripts + assets) {
            val process = ProcessBuilder("/bin/sh", "-n", script.path).start()
            val errors = process.errorStream.bufferedReader().use { it.readText() }
            assertEquals("${script.name}: $errors", 0, process.waitFor())
        }
    }

    @Test fun bothStreamingMarkersWarnOnStderrAndAgyHonorsTheSharedMarker() {
        pair(active, "one")
        executable(paths.agyBinary, "#!/bin/sh\necho agy\n")
        paths.runDir.mkdirs()
        for (marker in listOf(paths.activeAcpStreamingMarker, paths.activeAgentStreamingMarker)) {
            marker.writeText("chat")
            val result = run("--version")
            assertEquals(0, result.exit)
            assertEquals("cli-one", result.out)
            assertTrue(result.err, result.err.contains("并发防冲突提示"))
            assertTrue(run("--version", shim = "agy").err.contains("并发防冲突提示"))
            marker.delete()
        }
        assertTrue(run("--version").err.isEmpty())
    }

    @Test fun bothShimsRespectIndependentApprovalAndSandboxOverrides() {
        pair(active, "one")
        paths.runDir.mkdirs()
        paths.codexDynamicCliEnvFile.writeText("export TEST_PREFERENCE=local\n")
        val base = listOf(paths.codexHomeDir.path, "")
        val sandbox = listOf("-c", "sandbox_mode=\"danger-full-access\"")
        val approval = listOf("-c", "approval_policy=\"on-request\"")
        val defaults = sandbox + approval
        val home = temp.newFolder("alternate")
        home.resolve("config.toml").writeText("approval_policy = \"never\"\n")
        for (shim in codexShims) {
            fun expect(injected: List<String>, vararg args: String) {
                val result = run(*args, shim = shim)
                assertEquals(result.err, 0, result.exit)
                assertEquals(base + injected + args, result.out.lines())
            }
            expect(defaults)
            expect(defaults, "exec", "a b")
            expect(approval, "-c", "sandbox_mode=\"read-only\"", "exec")
            expect(approval, "--config", "sandbox_mode = \"read-only\"", "exec")
            expect(approval, "--config=sandbox_mode=read-only")
            expect(approval, "-s", "workspace-write")
            expect(approval, "--sandbox=read-only")
            expect(sandbox, "--config", "approval_policy = \"never\"")
            expect(sandbox, "-capproval_policy=never")
            expect(sandbox, "-a", "never")
            expect(sandbox, "--ask-for-approval=never")
            expect(emptyList(), "-a", "never", "-s", "read-only")
            expect(emptyList(), "--sandbox", "read-only", "-c", "approval_policy=never")
            expect(defaults, "exec", "--", "-s", "read-only", "-a", "never", "--help")
            for (arg in listOf("-h", "--help", "login", "logout", "doctor", "--dangerously-bypass-approvals-and-sandbox")) {
                expect(emptyList(), arg)
            }
            assertEquals("cli-one", run("--version", shim = shim).out)
            val alternate = run("exec", shim = shim, env = mapOf("CODEX_HOME" to home.path))
            assertEquals(listOf(home.path, "") + defaults + "exec", alternate.out.lines())
        }
    }

    @Test fun bothShimsRefuseBusyOrIncompletePairsAndRequireRollbackAfterInterruption() {
        val lock = paths.runDir.resolve("codex-mutation.lock")
        for (shim in codexShims) {
            pair(active, "one")
            lock.mkdirs()
            for (owner in listOf("malformed", "0", File("/proc/self").canonicalFile.name)) {
                val file = lock.resolve(owner)
                file.createNewFile()
                assertTrue(run("--version", shim = shim).exit != 0)
                assertTrue(file.delete())
            }
            assertTrue(run("exec", shim = shim).exit != 0)
            lock.resolve("2147483647").createNewFile()
            assertEquals("cli-one", run("--version", shim = shim).out)
            assertFalse(lock.exists())
            val host = active.resolve("codex-code-mode-host")
            assertTrue(host.setExecutable(false, false))
            assertEquals(127, run("exec", shim = shim).exit)
            assertTrue(host.delete())
            assertEquals(127, run("exec", shim = shim).exit)
            pair(paths.codexBackupDir, "good")
            pair(active, "two")
            failed.createNewFile()
            val denied = run("exec", shim = shim)
            assertTrue(denied.exit != 0)
            assertTrue("codex --codexdroid-rollback" in denied.err)
            assertEquals(0, run("--codexdroid-rollback", shim = shim).exit)
            assertEquals("cli-good", run("--version", shim = shim).out)
            expectVersion(active, "good")
        }
    }

    @Test fun liveLaunchBlocksEveryMutationAndDeadReadersAreReclaimed() {
        val readers = paths.runDir.resolve("codex-readers")
        for (shim in codexShims) {
            pair(active, "one")
            executable(active.resolve("codex"), "#!/bin/sh\necho ready\nread line\nexit 23\n")
            val session = start(shim, listOf("exec"))
            try {
                assertEquals("ready", session.inputStream.bufferedReader().readLine())
                assertTrue(readers.resolve(ProcessGroupLauncher.extractProcessPid(session).toString()).isFile)
                assertFalse(paths.runDir.resolve("codex-mutation.lock").exists())
                for (command in listOf("update", "self-update", "--codexdroid-rollback")) {
                    val blocked = run(command, shim = shim)
                    assertTrue(blocked.err, blocked.exit != 0 && "busy" in blocked.err)
                }
            } finally {
                session.outputStream.close()
                assertTrue(session.waitFor(3, TimeUnit.SECONDS))
            }
            assertEquals(23, session.exitValue())
            assertTrue(readers.listFiles()!!.isEmpty())
            readers.resolve("2147483647").createNewFile()
            pair(active, "one")
            pair(next, "two")
            val updated = run("update", shim = shim)
            assertEquals(updated.err, 0, updated.exit)
            assertTrue(readers.listFiles()!!.isEmpty())
            expectVersion(active, "two")
        }
    }

    @Test fun updateAndRetryPreserveBothLastKnownGoodFilesUntilManualRollback() {
        pair(active, "one")
        pair(next, "two")
        val lock = paths.runDir.resolve("codex-mutation.lock")
        lock.mkdirs()
        lock.resolve("2147483647").createNewFile()
        val updated = run("update")
        assertEquals(updated.err, 0, updated.exit)
        assertFalse(lock.exists())
        expectVersion(paths.codexBackupDir, "one")
        expectVersion(active, "two")
        assertFalse(failed.exists())

        for (version in listOf("three", "four")) {
            pair(next, version)
            val result = run("self-update", env = mapOf("UPDATE_EXIT" to "9"))
            assertEquals(result.err, 9, result.exit)
            assertTrue(result.err.contains("codex --codexdroid-rollback"))
            assertTrue(failed.exists())
            expectVersion(active, version)
            expectVersion(paths.codexBackupDir, "two")
        }
        val rejected = run("--codexdroid-rollback", env = mapOf("REJECT_ACTIVE" to "two"))
        assertTrue(rejected.exit != 0)
        expectVersion(active, "four")
        assertTrue(failed.exists())

        val restored = run("--codexdroid-rollback")
        assertEquals(restored.err, 0, restored.exit)
        expectVersion(active, "two")
        expectVersion(paths.codexBackupDir, "two")
        assertFalse(failed.exists())
    }

    @Test fun badHandshakeCannotRunUpdaterOrReplaceBackupEvenWithValidVersion() {
        pair(paths.codexBackupDir, "good")
        pair(next, "unused")
        for (bad in listOf(
            """cat >/dev/null; echo '{"id":1,"result":{"userAgent":"only-at-EOF"}}'""",
            """echo '{"id":1,"result":{"userAgent":"ok"},"error":{"code":12}}'""",
            """echo '{"id":1,"result":{"userAgent":" "}}'""",
            """echo '{"id":1,"result":{"userAgent":false}}'""",
            """echo '{"id":1,"result":{"nested":{"userAgent":"fake"}}}'""",
            """echo '{"id":1,"result":{"userAgent":"ok"},"id":1}'""",
            """echo '{"id":1,"result":{"userAgent":"ok"},}'""",
        )) {
            pair(active, "bad", bad)
            val result = run("update")
            assertTrue("$bad: ${result.err}", result.exit != 0)
            assertFalse(paths.filesDir.resolve("ran-update").exists())
            expectVersion(paths.codexBackupDir, "good")
        }
        pair(active, "bad")
        active.resolve("codex-code-mode-host").delete()
        assertTrue(run("update").exit != 0)
        expectVersion(paths.codexBackupDir, "good")
    }

    @Test fun zeroExitWithBrokenNewPairStillMarksFailureAndAllowsRecovery() {
        pair(active, "working")
        pair(next, "broken", """echo '{"id":1,"error":{"code":-1}}'""")
        val result = run("update")
        assertTrue(result.exit != 0)
        assertTrue(failed.exists())
        assertTrue(result.err.contains("codex --codexdroid-rollback"))
        expectVersion(paths.codexBackupDir, "working")
        assertEquals(0, run("--codexdroid-rollback").exit)
        expectVersion(active, "working")
    }

    companion object {
        private const val LIVE =
            """echo '{"id":"1","error":{}}'; echo '{"method":"notice"}'; echo '{"id":1,"result":{"userAgent":"live","extra":[true,1.2e3,null]}}'"""
    }
}
