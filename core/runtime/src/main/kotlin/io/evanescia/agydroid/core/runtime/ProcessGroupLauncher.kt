package io.evanescia.agydroid.core.runtime

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Spawns subprocesses in a dedicated session/process group (`setsid` when available) so
 * cancelling login or killing a timed-out `proot` invocation deterministically cleans up
 * the entire `-pgid` process tree without risking termination of the host Android app process
 * or leaking Android 12+ phantom processes.
 */
object ProcessGroupLauncher {
    class ManagedProcessGroup(
        val process: Process,
        val pid: Int?,
        val dedicatedProcessGroup: Boolean,
        private val requireDedicatedProcessGroup: Boolean = false,
    ) {
        private var terminated = false
        private val descendants = linkedSetOf<Int>()
        fun isAlive(): Boolean = process.isAlive

        fun waitFor(timeoutMs: Long): Boolean =
            process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)

        /**
         * Terminates all descendants and the `-pgid` process group safely.
         */
        @Synchronized fun terminateProcessGroup(gracePeriodMs: Long = 150L) {
            if (terminated) return

            val hostPid = queryHostPid()
            val rootPid = pid?.takeIf { it > 1 && it != hostPid }
            val safePgid = rootPid?.takeIf { dedicatedProcessGroup && it != hostPid?.let(::stat)?.group }
            check(safePgid != null || !requireDedicatedProcessGroup) { "No safe dedicated process group" }

            fun collect() {
                if (rootPid != null) descendants += collectDescendantPidsBottomUp(rootPid)
                descendants.remove(hostPid)
            }

            collect()
            if (gracePeriodMs > 0L) {
                if (safePgid != null) signal(-safePgid, 15) else runCatching { process.destroy() }
                runCatching { process.waitFor(gracePeriodMs, TimeUnit.MILLISECONDS) }
                collect()
            }

            if (safePgid != null) signal(-safePgid, 9)
            descendants.forEach { signal(it, 9) }
            if (process.isAlive) runCatching { process.destroyForcibly() }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
            while (process.isAlive || (safePgid != null && groupAlive(safePgid)) ||
                descendants.any { stat(it)?.live ?: signal(it, 0) }
            ) {
                check(System.nanoTime() < deadline) { "Agent process group did not exit after SIGKILL" }
                Thread.sleep(15)
            }
            terminated = true
        }
    }

    fun startInNewProcessGroup(
        command: List<String>,
        environment: Map<String, String>,
        workingDir: File,
        setsidBinaryCandidates: List<File> = defaultSetsidCandidates(),
        requireDedicatedProcessGroup: Boolean = false,
    ): ManagedProcessGroup {
        require(command.isNotEmpty()) { "Command must not be empty" }
        workingDir.mkdirs()

        val setsidBin = setsidBinaryCandidates.firstOrNull { it.isFile && it.canExecute() }
        check(!requireDedicatedProcessGroup || setsidBin != null) { "An executable setsid is required" }
        val finalCommand = if (setsidBin != null && command.first() != setsidBin.path) {
            buildList(command.size + 1) {
                add(setsidBin.path)
                addAll(command)
            }
        } else {
            command
        }

        val pb = ProcessBuilder(finalCommand).directory(workingDir)
        pb.environment().clear()
        pb.environment().putAll(environment)
        val process = pb.start()
        val childPid = extractProcessPid(process)
        val dedicated = setsidBin != null && childPid != null && childPid > 1 && childPid != queryHostPid()
        if (requireDedicatedProcessGroup) {
            try {
                check(dedicated && isolated(checkNotNull(childPid), process)) { "Failed to isolate agent process group" }
            } catch (failure: Exception) {
                ManagedProcessGroup(process, childPid, dedicated).terminateProcessGroup(0)
                throw IllegalStateException("Failed to isolate agent process group", failure)
            }
        }

        return ManagedProcessGroup(
            process = process,
            pid = childPid,
            dedicatedProcessGroup = dedicated,
            requireDedicatedProcessGroup = requireDedicatedProcessGroup,
        )
    }

    private data class Stat(val group: Int, val live: Boolean)

    private fun stat(pid: Int): Stat? = runCatching {
        val fields = File("/proc/$pid/stat").readText().substringAfterLast(") ").split(' ', limit = 4)
        Stat(fields[2].toInt(), fields[0] != "Z" && fields[0] != "X")
    }.getOrNull()

    private fun isolated(pid: Int, process: Process): Boolean {
        if (queryHostPid()?.let(::stat)?.group == pid) return false
        // ProcessBuilder returns after exec(setsid), before setsid has necessarily run.
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500)
        while (process.isAlive && System.nanoTime() < deadline) {
            if (stat(pid)?.group == pid) return true
            Thread.sleep(2)
        }
        return false
    }

    private fun groupAlive(pgid: Int): Boolean {
        if (!signal(-pgid, 0)) return false
        var zombies = false
        for (entry in File("/proc").list().orEmpty()) {
            val member = stat(entry.toIntOrNull() ?: continue) ?: continue
            if (member.group != pgid) continue
            if (member.live) return true
            zombies = true
        }
        return !zombies
    }

    internal fun extractProcessPid(process: Process): Int? {
        // 1. Try Java 9+ / Android API 33+ Process.pid() reflectively (Lint-safe on minSdk=28)
        runCatching {
            val pidMethod = Process::class.java.getMethod("pid")
            val value = (pidMethod.invoke(process) as? Number)?.toLong()
            if (value != null && value > 0L && value <= Int.MAX_VALUE) {
                return value.toInt()
            }
        }
        // 2. Fallback to UNIXProcess / ProcessImpl private `pid` field on Android API 28-32
        var cls: Class<*>? = process.javaClass
        while (cls != null && cls != Any::class.java) {
            val found = runCatching {
                val field = cls!!.getDeclaredField("pid")
                field.isAccessible = true
                (field.get(process) as? Number)?.toInt()
            }.getOrNull()
            if (found != null && found > 0) return found
            cls = cls.superclass
        }
        return null
    }

    private fun queryHostPid(): Int? {
        runCatching {
            val pid = Os.getpid()
            if (pid > 0) return pid
        }
        runCatching {
            val phClass = Class.forName("java.lang.ProcessHandle")
            val current = phClass.getMethod("current").invoke(null)
            val pid = (phClass.getMethod("pid").invoke(current) as? Number)?.toInt()
            if (pid != null && pid > 0) return pid
        }
        return null
    }

    private fun collectDescendantPidsBottomUp(rootPid: Int): List<Int> {
        val result = ArrayList<Int>()
        val visited = HashSet<Int>()

        fun dfs(currentPid: Int) {
            if (!visited.add(currentPid)) return
            val taskDir = File("/proc/$currentPid/task")
            val tids = taskDir.listFiles().orEmpty()
            for (tidDir in tids) {
                val childrenFile = File(tidDir, "children")
                val raw = runCatching { childrenFile.readText() }.getOrNull().orEmpty()
                raw.trim().split(Regex("\\s+"))
                    .mapNotNull { it.toIntOrNull() }
                    .filter { it > 1 }
                    .forEach { child -> dfs(child) }
            }
            if (currentPid != rootPid) {
                result.add(currentPid)
            }
        }

        runCatching { dfs(rootPid) }
        return result
    }

    private fun signal(target: Int, signal: Int): Boolean {
        try {
            if (Os.getpid() > 0) {
                Os.kill(target, signal)
                return true
            }
        } catch (error: ErrnoException) {
            return error.errno != OsConstants.ESRCH
        } catch (_: RuntimeException) {
            // Android stubs on the host JVM.
        }
        val kill = listOf("/system/bin/kill", "/bin/kill", "/usr/bin/kill")
            .firstOrNull { File(it).canExecute() } ?: return true
        val probe = ProcessBuilder(kill, "-$signal", "--", target.toString()).start()
        return !probe.waitFor(100, TimeUnit.MILLISECONDS) || probe.exitValue() == 0
    }

    private fun defaultSetsidCandidates(): List<File> = listOf(
        File("/system/bin/setsid"),
        File("/usr/bin/setsid"),
        File("/bin/setsid"),
    )
}
