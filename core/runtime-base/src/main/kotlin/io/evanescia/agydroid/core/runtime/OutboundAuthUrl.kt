package io.evanescia.agydroid.core.runtime

import java.net.URI
import java.net.URLDecoder

/** Validate the exact browser destination before handing it to Android, without opening a listener. */
class OutboundAuthUrl(rawUrl: String) {
    val url = rawUrl.trim()
    val query: Map<String, String>

    init {
        val uri = URI(url)
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank() || uri.rawUserInfo != null) {
            throw SecurityException("Rejected non-HTTPS OAuth authorization URL")
        }
        query = parseQueryMap(uri.rawQuery.orEmpty())
    }

    companion object {
        fun parseQueryMap(rawQuery: String): Map<String, String> {
            if (rawQuery.isBlank()) return emptyMap()
            val out = LinkedHashMap<String, String>()
            for (pair in rawQuery.split('&')) {
                if (pair.isEmpty()) continue
                val key = URLDecoder.decode(pair.substringBefore('='), "UTF-8")
                require(key !in out || key !in setOf("code", "state", "error", "redirect_uri", "key")) {
                    "认证参数重复"
                }
                out[key] = URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
            }
            return out
        }
    }
}
