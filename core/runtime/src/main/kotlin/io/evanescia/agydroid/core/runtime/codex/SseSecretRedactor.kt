package io.evanescia.agydroid.core.runtime.codex

import io.evanescia.agydroid.core.runtime.StreamingSecretRedactor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okio.BufferedSource
import java.io.IOException

internal class SseSecretRedactor(private val key: String) {
    private class Event(val lines: List<String>) {
        var pending = 0
        val payloads = mutableMapOf<Int, JsonObject?>()

        fun render() = buildString {
            lines.forEachIndexed { i, line ->
                if (i !in payloads) appendLine(line)
                else payloads[i]?.let { appendLine("data: $it") }
            }
            appendLine()
        }
    }

    private data class Channel(val path: String, val output: JsonElement?, val part: JsonElement?)
    private class Prefix(val event: Event, val filter: StreamingSecretRedactor, val restore: (String) -> Unit)
    private val prefixes = mutableMapOf<Channel, Prefix>()
    private val events = ArrayDeque<Event>()

    fun stream(input: BufferedSource, emit: (String) -> Unit) {
        var buffered = 0
        fun drain() {
            while (events.firstOrNull()?.pending == 0) {
                val event = events.removeFirst()
                buffered -= event.lines.sumOf { it.length + 1 }
                emit(event.render().replace(key, "[REDACTED]"))
            }
        }
        val lines = mutableListOf<String>()
        while (true) {
            val remaining = MAX_BUFFER - buffered
            if (remaining <= 0) throw IOException("SSE event exceeds buffer limit")
            if (input.indexOf('\n'.code.toByte(), 0L, remaining.toLong()) < 0 && input.buffer.size >= remaining) {
                throw IOException("SSE event exceeds buffer limit")
            }
            val line = input.readUtf8Line()
            if (!line.isNullOrEmpty()) {
                val clean = line.removePrefix("\uFEFF")
                buffered += clean.length + 1
                lines += clean
                continue
            }
            if (lines.isNotEmpty()) {
                val event = Event(lines.toList())
                events.addLast(event)
                process(event)
                lines.clear()
                drain()
            }
            if (line == null) break
        }
        flushPrefixes()
        drain()
    }

    private fun process(event: Event) {
        val data = event.lines.indices.filter { event.lines[it].startsWith("data:") }
        if (data.isEmpty()) return
        fun value(i: Int) = event.lines[i].substringAfter(':').trimStart()
        fun parse(text: String) = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
        val joined = parse(data.joinToString("\n", transform = ::value))
        if (joined != null) {
            data.drop(1).forEach { event.payloads[it] = null }
            transform(event, data.first(), joined)
        } else {
            for (i in data) {
                val text = value(i)
                if (text.trimEnd() == "[DONE]") flushPrefixes()
                else if (data.size > 1) parse(text)?.let { transform(event, i, it) }
            }
        }
    }

    private fun flushPrefixes(matches: (Channel) -> Boolean = { true }) {
        prefixes.entries.removeAll { (channel, prefix) ->
            if (!matches(channel)) return@removeAll false
            prefix.restore(prefix.filter.finish())
            prefix.event.pending--
            true
        }
    }

    private fun transform(event: Event, line: Int, obj: JsonObject) {
        val type = (obj["type"] as? JsonPrimitive)?.content.orEmpty()
        val output = obj["output_index"]
        val part = obj["content_index"]
        val finishedChannels = mutableListOf<String>()
        fun MutableMap<String, JsonElement>.field(name: String, path: String) {
            val value = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return
            if (value.isEmpty()) return
            val channel = Channel(path, output, part)
            val previous = prefixes.remove(channel)
            if (previous != null) previous.event.pending--
            val filter = previous?.filter ?: StreamingSecretRedactor(key)
            val safe = filter.feed(value)
            this[name] = JsonPrimitive(safe)
            // Keep the original event and sequence number until the prefix is resolved.
            if (filter.hasPending) {
                event.pending++
                prefixes[channel] = Prefix(event, filter) { tail -> this[name] = JsonPrimitive(safe + tail) }
            }
        }

        fun visit(node: JsonElement, channel: String = ""): JsonElement = when (node) {
            is JsonArray -> JsonArray(node.mapIndexed { i, child ->
                val index = (child as? JsonObject)?.get("index") ?: i
                visit(child, if (channel.endsWith("/parts")) channel else "$channel/$index")
            })
            is JsonObject -> {
                val fields = node.mapValuesTo(linkedMapOf()) { (name, child) -> visit(child, "$channel/$name") }
                if (node["finish_reason"] is JsonPrimitive && node["finish_reason"] != JsonNull ||
                    node["finishReason"] is JsonPrimitive && node["finishReason"] != JsonNull
                ) finishedChannels += channel
                when {
                    channel.isEmpty() && (!type.startsWith("response.") || type.endsWith(".delta")) -> {
                        fields.field("delta", type)
                        fields.field("content", type)
                        fields.field("text", type)
                    }
                    channel.endsWith("/delta") -> {
                        fields.field("content", channel)
                        fields.field("text", channel)
                        fields.field("reasoning_content", "$channel/thought")
                        fields.field("reasoning", "$channel/thought")
                    }
                    channel.endsWith("/parts") -> fields.field("text", "$channel/${node["thought"] == JsonPrimitive(true)}")
                    channel.endsWith("/function") -> {
                        fields.field("name", "$channel/name")
                        fields.field("arguments", "$channel/arguments")
                    }
                }
                JsonObject(fields)
            }
            is JsonPrimitive -> if (node.isString && key in node.content) {
                JsonPrimitive(node.content.replace(key, "[REDACTED]"))
            } else node
        }
        event.payloads[line] = visit(obj) as JsonObject
        for (finished in finishedChannels) {
            flushPrefixes { finished.isEmpty() || it.path == finished || it.path.startsWith("$finished/") }
        }
        when (type) {
            "response.completed", "response.failed", "response.incomplete" -> flushPrefixes()
            "response.output_item.done" -> flushPrefixes { it.output == output }
            "response.content_part.done" -> flushPrefixes { it.output == output && it.part == part }
            "response.output_text.done" -> flushPrefixes {
                it.path == "response.output_text.delta" && it.output == output && it.part == part
            }
        }
    }

    private companion object {
        const val MAX_BUFFER = 16 * 1024 * 1024
    }
}
