package io.evanescia.agydroid.core.designsystem

import org.junit.Assert.assertEquals
import org.junit.Test

class RemoteHostLabelTest {
    private fun assertEndpoint(url: String?, label: String, editor: String) {
        assertEquals("label for $url", label, remoteHostLabel(url))
        assertEquals("editor for $url", editor, remoteAddressForEditor(url))
    }

    @Test
    fun onlyLabelsOmitSchemeSpecificDefaultPortsAndRoutes() {
        mapOf(
            "ws://host" to "host",
            "ws://host:80/rpc" to "host",
            "ws://host:443/rpc" to "host:443",
            "wss://host/" to "host",
            "wss://host:443/rpc" to "host",
            "wss://host:80/rpc" to "host:80",
            "ws://host:1" to "host:1",
            "wss://host:65535" to "host:65535",
            "ws://[::1]:8100/rpc" to "[::1]:8100",
            "ws://100.64.1.2:8765/ws" to "100.64.1.2:8765",
        ).forEach { (url, label) -> assertEndpoint(url, label, url) }
    }

    @Test
    fun userInfoIsNeverDisplayedOrRestoredForEditing() {
        assertEndpoint("ws://user:secret@host:8080/rpc", "host:8080", "")
        assertEndpoint("wss://user@host:443/rpc?token=secret#frag", "host", "")
    }

    @Test
    fun queryAndFragmentAreRemovedWithoutDecodingThePath() {
        val address = "wss://dev.example:8443/a%2Fb/rpc%20route"
        for (suffix in listOf("?token=secret", "#frag", "?token=secret#frag")) {
            assertEndpoint(address + suffix, "dev.example:8443", address)
        }
    }

    @Test
    fun outOfRangePortsAreInvalidLabelsButRemainEditableWithoutSecrets() {
        for (address in listOf("ws://host:0/rpc", "wss://host:99999/rpc")) {
            assertEndpoint("$address?token=secret#frag", "远程地址无效", address)
        }
    }

    @Test
    fun nonWebSocketAndMalformedAddressesNeverFallBackToRawInput() {
        listOf(
            "http://host/rpc", "https://host/rpc", "file://host/rpc",
            "not a URL", "ws:///rpc", "wss://bad host?token=secret",
            "ws://[::1/rpc", "ws://host:abc/rpc", "ws://host/%zz",
        ).forEach { assertEndpoint(it, "远程地址无效", "") }
    }

    @Test
    fun missingAddressesAreUnconfiguredRatherThanInvalid() {
        listOf(null, "", " \t\n").forEach { assertEndpoint(it, "未配置远程开发机", "") }
    }
}
