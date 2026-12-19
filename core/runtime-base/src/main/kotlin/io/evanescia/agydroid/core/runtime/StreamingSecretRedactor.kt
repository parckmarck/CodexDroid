package io.evanescia.agydroid.core.runtime

class StreamingSecretRedactor(private val secret: String) {
    private var pending = ""
    val hasPending get() = pending.isNotEmpty()

    fun feed(chunk: String): String {
        if (secret.isEmpty()) return chunk
        val text = (pending + chunk).replace(secret, "[REDACTED]")
        var split = (text.length - secret.length + 1).coerceAtLeast(0)
        while (split < text.length && !text.regionMatches(split, secret, 0, text.length - split)) split++
        pending = text.substring(split)
        return text.substring(0, split)
    }

    fun finish(): String = pending.also { pending = "" }
}
