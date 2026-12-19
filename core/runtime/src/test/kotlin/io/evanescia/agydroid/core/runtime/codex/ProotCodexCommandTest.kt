package io.evanescia.agydroid.core.runtime.codex

import io.evanescia.agydroid.core.mcp.LocalMcpServer
import io.evanescia.agydroid.core.runtime.ProotCommandBuilder
import io.evanescia.agydroid.core.runtime.RuntimePaths
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ProotCodexCommandTest {
    private val paths = RuntimePaths(File("/test/app"), "/native")
    private val builder = ProotCommandBuilder(paths)
    private val prefix = RuntimePaths.TERMUX_PREFIX

    private fun inner(invocation: ProotCommandBuilder.ProotInvocation): List<String> {
        assertEquals(paths.libprootBinary.path, invocation.command.first())
        assertFalse("-0" in invocation.command)
        assertTrue(paths.prootLaunchShim.path in invocation.command)
        assertEquals(paths.codexHomeDir.path, invocation.environment["CODEX_HOME"])
        for (key in listOf("NO_PROXY", "no_proxy")) {
            assertEquals(ProotCommandBuilder.REQUIRED_NO_PROXY, invocation.environment[key])
        }
        assertFalse(invocation.environment.keys.any { it.endsWith("_API_KEY") })
        assertFalse((invocation.command + invocation.environment.values).any { "sk-" in it })
        return invocation.command.drop(invocation.command.indexOf(paths.prootLaunchShim.path) + 1)
    }

    @Test fun defaultsUseNonRootTermuxAndExplicitSandboxAndApproval() {
        val invocation = builder.buildCodexAppServerCommand()
        assertEquals(
            listOf("$prefix/bin/codex", "-c", "sandbox_mode=\"danger-full-access\"",
                "-c", "approval_policy=\"on-request\"", "app-server", "--stdio"),
            inner(invocation),
        )
        assertEquals(paths.defaultWorkspaceDir, invocation.workingDirectory)
        assertFalse("CODEXDROID_PROXY_TOKEN" in invocation.environment)
        assertFalse(invocation.command.any { it.endsWith(":/sdcard") })
        assertTrue("codex" in RuntimePaths.SHIM_NAMES)
        assertEquals(paths.homeDir.resolve(".codex/config.toml"), paths.codexConfigFile)
        assertEquals(paths.homeDir.resolve(".codex/auth.json"), paths.codexAuthFile)
    }

    @Test fun overridesStayInSeparateArgumentsAndBridgeSecretStaysOutOfArgv() {
        val workspace = File("/test/my project")
        val proxy = "http://127.0.0.1:9000"
        val invocation = builder.buildCodexAppServerCommand(
            codexExecutablePath = "/stage/codex",
            workspaceDir = workspace,
            mountSdcard = true,
            httpProxy = proxy,
            proxyBridgeToken = "local-only-token",
            sandboxMode = "workspace-write",
            approvalPolicy = "never",
            extraConfigOverrides = listOf("a=true", "b=\"one two\""),
            oauthBridgePort = 9876,
            oauthBridgeToken = "oauth",
            extraEnv = mapOf("EXTRA" to "ok", "CODEX_HOME" to "/wrong", "NO_PROXY" to "*", "no_proxy" to "*"),
        )
        assertEquals(
            listOf("/stage/codex", "-c", "sandbox_mode=\"workspace-write\"", "-c", "approval_policy=\"never\"",
                "-c", "a=true", "-c", "b=\"one two\"", "app-server", "--stdio"),
            inner(invocation),
        )
        assertEquals(workspace, invocation.workingDirectory)
        assertTrue(invocation.command.any { it.endsWith(":/sdcard") })
        assertFalse(invocation.command.any { "local-only-token" in it })
        with(invocation.environment) {
            assertEquals("local-only-token", get("CODEXDROID_PROXY_TOKEN"))
            assertEquals("oauth", get("AGY_OAUTH_BRIDGE_TOKEN"))
            assertEquals("9876", get("AGY_OAUTH_BRIDGE_PORT"))
            assertEquals(proxy, get("HTTPS_PROXY"))
            assertEquals("ok", get("EXTRA"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            builder.buildCodexAppServerCommand(proxyBridgeToken = "sk-not-a-token")
        }
        assertThrows(IllegalArgumentException::class.java) {
            builder.buildCodexAppServerCommand(extraEnv = mapOf("OPENAI_API_KEY" to "sk-test"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            builder.buildCodexAppServerCommand(extraConfigOverrides = listOf("key=\"sk-test\""))
        }
    }

    @Test fun mcpConfigurationIsAnObjectForThreadStart() {
        val endpoint = LocalMcpServer.RunningMcpEndpoint(7654, "http://127.0.0.1:7654/mcp", "Bearer local")
        val expected = Json.parseToJsonElement(
            """{"mcp_servers":{"agydroid_device":{"url":"http://127.0.0.1:7654/mcp","http_headers":{"Authorization":"Bearer local"}}}}""",
        )
        assertEquals(expected, builder.buildCodexMcpServerConfigJson(endpoint))
    }

    @Test fun aptRunsOnlyTheRequestedNoninteractivePackages() {
        val invocation = builder.buildTermuxAptInstallCodexCommand("http://localhost:8888")
        assertEquals(
            listOf("$prefix/bin/bash", "-c", "DEBIAN_FRONTEND=noninteractive apt-get update && " +
                "DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends codex git ripgrep ca-certificates"),
            inner(invocation),
        )
        assertEquals("http://localhost:8888", invocation.environment["http_proxy"])
        assertFalse("CODEXDROID_PROXY_TOKEN" in invocation.environment)
    }
}
