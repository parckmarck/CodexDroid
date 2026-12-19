package io.evanescia.agydroid.core.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OutboundAuthUrlTest {
    @Test fun onlyUnambiguousHttpsDestinationsCanLeaveTheHost() {
        val url = OutboundAuthUrl(" HTTPS://auth.example/device?state=one%20two ")
        assertEquals("HTTPS://auth.example/device?state=one%20two", url.url)
        assertEquals("one two", url.query["state"])
        for (bad in listOf("http://auth.example", "https:opaque", "https:///path", "javascript:alert(1)",
            "https://name:password@auth.example", "https://auth.example/?state=a&%73tate=b")) {
            assertTrue(bad, runCatching { OutboundAuthUrl(bad) }.isFailure)
        }
    }
}
