package io.evanescia.agydroid.core.designsystem

import java.net.URI

/** An editable endpoint can include its route, but never saved userinfo or query values. */
internal fun remoteAddressForEditor(url: String?): String {
    if (url.isNullOrBlank()) return ""
    val uri = runCatching { URI(url) }.getOrNull() ?: return ""
    if (uri.host.isNullOrBlank() || uri.rawUserInfo != null || uri.scheme?.lowercase() !in setOf("ws", "wss")) return ""
    return "${uri.scheme}://${uri.rawAuthority}${uri.rawPath.orEmpty()}"
}

/** Display only parsed host and port. Even a malformed URI can contain credentials. */
fun remoteHostLabel(url: String?): String {
    if (url.isNullOrBlank()) return "未配置远程开发机"
    val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return "远程地址无效"
    val defaultPort = when (uri.scheme?.lowercase()) {
        "ws" -> 80
        "wss" -> 443
        else -> return "远程地址无效"
    }
    val host = uri.host ?: return "远程地址无效"
    return when (uri.port) {
        -1, defaultPort -> host
        in 1..65535 -> "$host:${uri.port}"
        else -> "远程地址无效"
    }
}
