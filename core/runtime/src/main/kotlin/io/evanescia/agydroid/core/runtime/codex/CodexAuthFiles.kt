package io.evanescia.agydroid.core.runtime.codex

import io.evanescia.agydroid.core.runtime.ProotCommandBuilder
import io.evanescia.agydroid.core.runtime.RuntimePaths
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions

internal class CodexAuthFiles(private val paths: RuntimePaths) {
    private val home = paths.codexHomeDir.toPath()
    private val config = paths.codexConfigFile.toPath()
    private val permissions = PosixFilePermissions.fromString("rw-------")

    private fun prepareHome() {
        for (dir in listOf(paths.filesDir, paths.homeDir, paths.codexHomeDir)) {
            require(!Files.isSymbolicLink(dir.toPath())) { "Unsafe Codex home" }
            Files.createDirectories(dir.toPath())
        }
    }

    private fun readConfig(): String {
        prepareHome()
        if (Files.notExists(config, NOFOLLOW_LINKS)) return ""
        require(Files.isRegularFile(config, NOFOLLOW_LINKS)) { "Unsafe Codex config" }
        return paths.codexConfigFile.readText()
    }

    fun hasProxyConfig() = PROVIDER_TABLE.containsMatchIn(readConfig())

    fun sync(proxyBaseUrl: String?, modelId: String?, wireApi: String, keys: List<String>) {
        require(wireApi == CodexAuthManager.DEFAULT_WIRE_API) { "Invalid wire API" }
        val existing = readConfig()
        val wasProxy = PROVIDER_TABLE.containsMatchIn(existing)
        val preserved = StringBuilder()
        var root = true
        var skipTable = false
        // Replace only managed root settings and our provider table, retaining project trust and other tables.
        for (line in existing.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith('[')) {
                root = false
                skipTable = PROVIDER_TABLE.matches(trimmed)
            }
            if (skipTable) continue
            if (proxyBaseUrl == null && containsKey(line, keys)) continue
            if (root) {
                val key = trimmed.substringBefore('=').trim().trim('"', '\'')
                if (key == "sandbox_mode" || key == "approval_policy" || key == "model_provider" ||
                    (key == "model" && (wasProxy || modelId != null))
                ) continue
            }
            preserved.appendLine(line)
        }
        val content = buildString {
            appendLine("sandbox_mode = \"${ProotCommandBuilder.DEFAULT_CODEX_SANDBOX_MODE}\"")
            appendLine("approval_policy = \"${ProotCommandBuilder.DEFAULT_CODEX_APPROVAL_POLICY}\"")
            if (proxyBaseUrl != null) {
                require(LOCAL_URL.matches(proxyBaseUrl)) { "Expected a local Codex proxy endpoint" }
                appendLine("model_provider = \"codexdroid_proxy\"")
                if (modelId != null) appendLine("model = ${quoted(modelId)}")
            }
            if (preserved.isNotBlank()) appendLine(preserved.toString().trim('\n', '\r'))
            if (proxyBaseUrl != null) {
                appendLine()
                appendLine("[model_providers.codexdroid_proxy]")
                appendLine("name = \"CodexDroid\"")
                appendLine("base_url = ${quoted(proxyBaseUrl)}")
                appendLine("env_key = \"CODEXDROID_PROXY_TOKEN\"")
                appendLine("wire_api = ${quoted(wireApi)}")
            }
        }
        checkPublic(content, keys)
        require(!BRIDGE_TOKEN.containsMatchIn(content)) { "Proxy tokens cannot be persisted" }
        if (existing == content && Files.getPosixFilePermissions(config, NOFOLLOW_LINKS) == permissions) return
        val tmp = Files.createTempFile(home, ".config-", ".tmp", PosixFilePermissions.asFileAttribute(permissions))
        try {
            Files.write(tmp, content.toByteArray())
            Files.setPosixFilePermissions(tmp, permissions)
            Files.move(tmp, config, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    fun purgeCredentials(errors: MutableList<String>): List<String> {
        prepareHome()
        fun scan(): List<Path> {
            val files = mutableListOf<Path>()
            Files.walkFileTree(home, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
                    if (dir != home && dir.fileName.toString().lowercase() in PRESERVED_DIRS) {
                        FileVisitResult.SKIP_SUBTREE
                    } else FileVisitResult.CONTINUE

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val name = file.fileName.toString().lowercase()
                    if ((name.startsWith("auth") && ".json" in name) || CREDENTIAL.matches(name)) files.add(file)
                    return FileVisitResult.CONTINUE
                }
            })
            return files
        }
        for (path in scan()) {
            try {
                Files.deleteIfExists(path)
            } catch (_: IOException) {
                errors.add("Unable to delete a Codex credential file")
            }
        }
        return scan().map { home.relativize(it).toString() }
    }

    fun removeTerminalEnv() {
        require(!Files.isSymbolicLink(paths.filesDir.toPath()) && !Files.isSymbolicLink(paths.runDir.toPath()))
        Files.deleteIfExists(paths.codexDynamicCliEnvFile.toPath())
    }

    companion object {
        private val PROVIDER_TABLE = Regex(
            """(?m)^[ \t]*\[\s*model_providers\s*\.\s*["']?codexdroid_proxy["']?\s*(?:\.[^\r\n]+)?][ \t]*(?:#.*)?$""",
        )
        private val LOCAL_URL = Regex("""http://127\.0\.0\.1:[0-9]{1,5}(?:/v1)?""")
        private val PRESERVED_DIRS = setOf("sessions", "archived_sessions", "workspace", "workspaces", "projects", ".git")
        private val CREDENTIAL = Regex("""\.?(?:.*[._-])?(?:credentials?|oauth|tokens?|api[_-]?key)(?:[._-].*)?""")
        private val KEY_PATTERN = Regex("""\bsk-[a-zA-Z0-9_-]+""")
        private val BRIDGE_TOKEN = Regex("""codexdroid-bridge-[a-f0-9]{64}""")

        private fun containsKey(value: String, keys: List<String>) =
            KEY_PATTERN.containsMatchIn(value) || keys.any { it.isNotBlank() && it in value }

        fun checkPublic(value: String, keys: List<String>) {
            require(!containsKey(value, keys)) {
                "Credentials cannot be included in Codex configuration or session variables"
            }
        }

        fun quoted(value: String): String {
            require(value.isNotBlank() && value.none { it.isISOControl() }) { "Invalid TOML string" }
            return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        }
    }
}
