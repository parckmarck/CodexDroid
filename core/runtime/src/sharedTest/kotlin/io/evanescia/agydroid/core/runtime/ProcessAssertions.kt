package io.evanescia.agydroid.core.runtime

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertFalse
import java.io.File

internal fun isPidAlive(pid: Long): Boolean {
    val stat = runCatching { File("/proc/$pid/stat").readText() }.getOrNull() ?: return false
    val state = stat.substringAfterLast(") ", "").firstOrNull() ?: return false
    return state != 'Z' && state != 'X'
}

internal suspend fun assertPidReaped(pid: Long, timeoutMs: Long = 2_000) {
    withTimeoutOrNull(timeoutMs) {
        while (isPidAlive(pid)) delay(10)
    }
    assertFalse("Child PID $pid survived teardown", isPidAlive(pid))
}
