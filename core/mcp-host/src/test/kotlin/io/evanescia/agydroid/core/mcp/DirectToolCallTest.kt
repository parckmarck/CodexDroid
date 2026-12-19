package io.evanescia.agydroid.core.mcp

import io.evanescia.agydroid.core.mcp.Phase5LocalMcpServerAndGuardTest.Harness
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class DirectToolCallTest {
    private val h = Harness().apply {
        guard.setDeviceControlAuthorized(true)
        guard.beginPromptTurn()
    }
    private val server = h.server

    private suspend fun screenshot(session: String) =
        server.executeDirectToolCall(session, "capture", "device_screenshot", JsonObject(emptyMap()))

    private suspend fun tap(session: String) = server.executeDirectToolCall(
        session, "tap", "device_tap", buildJsonObject { put("x", 288); put("y", 640) },
    )

    private fun DirectToolCallResult.assertError(reason: String) {
        assertTrue(toString(), isError)
        val text = content.single() as DirectToolContentItem.Text
        assertTrue(text.text, reason in text.text)
    }

    @Test
    fun sessionsOwnTheirLeasesWithoutAnHttpServer() = runBlocking {
        val a = server.openDirectSession()
        val b = server.openDirectSession()
        assertTrue(a.matches(Regex("direct-[0-9a-f]+")))
        assertNotEquals(a, b)
        val shot = screenshot(a)
        assertFalse(shot.toString(), shot.isError)
        val image = shot.content.filterIsInstance<DirectToolContentItem.Image>().single()
        assertEquals("image/webp", image.mimeType)
        assertEquals("WEBP_576x1280", Base64.getDecoder().decode(image.base64Data).decodeToString())
        assertTrue(shot.content.filterIsInstance<DirectToolContentItem.Text>().single().text.contains("scaledWidth"))
        tap(b).assertError("[OBSERVATION_REQUIRED]")
        assertFalse(tap(a).isError)
        assertEquals(listOf(540 to 1200), h.tappedPoints)
        server.closeDirectSession(a)
        server.closeDirectSession(a)
        val probes = h.backendProbes.get()
        screenshot(a).assertError("[SESSION_TERMINATED]")
        assertEquals(probes, h.backendProbes.get())
        assertFalse(screenshot(b).isError)
        server.closeDirectSession(b)
        assertNull(server.currentEndpoint())
    }

    @Test
    fun delayedRemoteCallCannotBorrowTheNextHostTurn() = runBlocking {
        val session = server.openDirectSession()
        val lease = h.guard.activeTurnId
        h.guard.beginPromptTurn()
        server.executeDirectToolCall(session, "stale", "device_screenshot", JsonObject(emptyMap()), lease)
            .assertError("[NO_ACTIVE_TURN]")
        assertEquals(0, h.backendProbes.get())
        assertFalse(screenshot(session).isError)
    }

    @Test
    fun deletionCancelsOnlyItsSessionAndDuplicateIdsCannotReplaceTheOwner() = runBlocking {
        val a = server.openDirectSession()
        val b = server.openDirectSession()
        val entered = CompletableDeferred<Unit>()
        h.blockingScreencapHook.set { entered.complete(Unit); awaitCancellation() }
        val pending = async { screenshot(a) }
        withTimeout(3_000) {
            entered.await()
            screenshot(a).assertError("Duplicate in-flight")
            h.blockingScreencapHook.set(null)
            val other = async { screenshot(b) }
            server.closeDirectSession(a)
            pending.await().assertError("[SESSION_TERMINATED]")
            assertFalse(other.await().isError)
        }
    }

    @Test
    fun callerCancellationReleasesTheCallIdAndInvalidRequestsFailClosed() = runBlocking {
        val id = server.openDirectSession()
        val entered = CompletableDeferred<Unit>()
        h.blockingScreencapHook.set { entered.complete(Unit); awaitCancellation() }
        val pending = async { screenshot(id) }
        withTimeout(3_000) {
            entered.await()
            pending.cancelAndJoin()
        }
        h.blockingScreencapHook.set(null)
        assertFalse(screenshot(id).isError)
        val empty = JsonObject(emptyMap())
        server.executeDirectToolCall(id, "", "device_screenshot", empty).assertError("[INVALID_ARGUMENTS]")
        server.executeDirectToolCall(id, "x", "unknown", empty).assertError("Unknown device tool")
        server.executeDirectToolCall(id, "x", "device_launch_app", buildJsonObject { put("packageName", empty) })
            .assertError("[INVALID_PACKAGE]")
    }

    @Test
    fun haltAuthorizationAndSessionRevocationSuppressEncodedImagesAtCommit() = runBlocking {
        val id = server.openDirectSession()
        server.onAfterSerializeBeforeCommitHook = {
            h.guard.triggerEmergencyHalt()
            h.guard.resetEmergencyHalt()
            h.guard.beginPromptTurn()
        }
        screenshot(id).assertError("[HALTED]")
        server.onAfterSerializeBeforeCommitHook = {
            h.guard.setAuthorizationMode(HostSecurityGuard.AuthorizationMode.OBSERVE_ONLY)
            h.guard.setAuthorizationMode(HostSecurityGuard.AuthorizationMode.FULL_CONTROL)
        }
        screenshot(id).assertError("[AUTH_STATE_CHANGED]")
        server.onAfterSerializeBeforeCommitHook = null
        tap(id).assertError("[OBSERVATION_REQUIRED]")
        server.onAfterSerializeBeforeCommitHook = { h.guard.updateUserBlockedPackages(setOf("com.example.reader")) }
        screenshot(id).assertError("[BLOCKED_PACKAGE]")
        h.guard.updateUserBlockedPackages(emptySet())
        server.onAfterSerializeBeforeCommitHook = { server.invalidateAllSessions() }
        screenshot(id).assertError("[SESSION_TERMINATED]")
        server.onAfterSerializeBeforeCommitHook = null
        screenshot(id).assertError("[SESSION_TERMINATED]")
        assertEquals(4, h.executedRawCommands.count { "screencap -p" in it })
    }

    private val path = "/mcp/${server.secretPathToken}"
    private val capture = """{"jsonrpc":"2.0","id":"capture","method":"tools/call","params":{"name":"device_screenshot"}}"""

    private suspend fun HttpClient.rpc(session: String?, body: String, accept: String = "application/json") = post(path) {
        header(HttpHeaders.Authorization, server.authorizationHeader)
        header(HttpHeaders.Host, "127.0.0.1")
        header(HttpHeaders.Accept, accept)
        if (session != null) header(LocalMcpServer.HEADER_MCP_SESSION_ID, session)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun HttpClient.initialize(): String {
        val init = rpc(null, """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}""")
        return requireNotNull(init.headers[LocalMcpServer.HEADER_MCP_SESSION_ID])
    }

    @Test
    fun httpAndDirectSessionsCannotBorrowOrDeleteOneAnother() = testApplication {
        application { server.installMcpStreamableHttpRoutes(this) }
        val http = client.initialize()
        val direct = server.openDirectSession()
        assertEquals(HttpStatusCode.NotFound, client.rpc(direct, capture).status)
        val deletion = client.delete(path) {
            header(HttpHeaders.Authorization, server.authorizationHeader)
            header(HttpHeaders.Host, "127.0.0.1")
            header(LocalMcpServer.HEADER_MCP_SESSION_ID, direct)
        }
        assertEquals(HttpStatusCode.NotFound, deletion.status)
        assertFalse(screenshot(direct).isError)
        screenshot(http).assertError("[SESSION_TERMINATED]")
        server.closeDirectSession(http)
        assertTrue(client.rpc(http, capture).bodyAsText().contains("image/webp"))
    }

    @Test
    fun sharedCommitSuppressesOnlyRevokedResultsInJsonAndSseBatches() = testApplication {
        application { server.installMcpStreamableHttpRoutes(this) }
        val http = client.initialize()
        val batch = """[$capture,{"jsonrpc":"2.0","id":2,"method":"tools/list"}]"""
        server.onAfterSerializeBeforeCommitHook = { h.guard.endPromptTurn() }
        for (accept in listOf("application/json", "text/event-stream")) {
            h.guard.beginPromptTurn()
            val response = client.rpc(http, batch, accept)
            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(response.headers[HttpHeaders.ContentType].orEmpty().startsWith(accept))
            val wire = response.bodyAsText()
            val replies = Json.parseToJsonElement(wire.substringAfter("data: ")).jsonArray
            assertEquals(2, replies.size)
            assertTrue(replies[0].toString().contains("[NO_ACTIVE_TURN]"))
            assertFalse(replies[0].toString().contains("image/webp"))
            assertTrue("tools" in replies[1].jsonObject.getValue("result").jsonObject)
        }
    }
}
