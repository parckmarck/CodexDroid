package io.evanescia.agydroid.core.runtime.codex

import io.evanescia.agydroid.core.runtime.MAX_EXTRACTED_BINARY_BYTES
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.zip.GZIPInputStream

/** Only decompression is delegated. The same bounded tar reader handles every payload. */
fun interface TarXzExtractor {
    fun decompress(memberName: String, input: InputStream): InputStream
}

internal object CodexOfflineArchive {
    const val MAX_TAR_BYTES = 2 * MAX_EXTRACTED_BINARY_BYTES
    private const val BLOCK = 512

    fun extract(archive: File, directory: File, tarXzExtractor: TarXzExtractor?) {
        require(archive.isFile && archive.length() in 1..MAX_TAR_BYTES)
        FileInputStream(archive).use { file ->
            val magic = ByteArray(8)
            DataInputStream(file).readFully(magic)
            file.channel.position(0)
            val tar = when {
                magic.contentEquals("!<arch>\n".toByteArray()) -> openDebPayload(file, tarXzExtractor)
                magic[0] == 0x1f.toByte() && magic[1] == 0x8b.toByte() -> GZIPInputStream(file.buffered())
                else -> error("Expected a .deb or .tar.gz archive")
            }
            tar.use { extractPair(DataInputStream(it.buffered()), directory) }
        }
    }

    private fun openDebPayload(file: FileInputStream, extractor: TarXzExtractor?): InputStream {
        val input = DataInputStream(file)
        val channel = file.channel
        channel.position(8)
        val header = ByteArray(60)
        while (channel.position() < channel.size()) {
            input.readFully(header)
            require(header.ascii(58, 2) == "`\n") { "Malformed ar member" }
            val name = header.ascii(0, 16).trimEnd().removeSuffix("/")
            val length = header.ascii(48, 10).trim().toLong()
            require(length in 0..(channel.size() - channel.position())) { "Invalid ar member length" }
            val member = object : InputStream() {
                var remaining = length
                override fun read(): Int {
                    if (remaining == 0L) return -1
                    remaining--
                    return input.readUnsignedByte()
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (remaining == 0L) return -1
                    val count = minOf(remaining, len.toLong()).toInt()
                    input.readFully(b, off, count)
                    remaining -= count
                    return count
                }
            }
            when (name) {
                "data.tar.gz" -> return GZIPInputStream(member.buffered())
                "data.tar" -> return member
                "data.tar.xz", "data.tar.zst" -> return extractor?.decompress(name, member)
                    ?: error("No decompressor for $name")
            }
            channel.position(channel.position() + length + length % 2)
        }
        error("No data.tar member in .deb")
    }

    private fun extractPair(input: DataInputStream, directory: File) {
        val remaining = mutableSetOf("codex", "codex-code-mode-host")
        val header = ByteArray(BLOCK)
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        var pendingPath: String? = null
        while (true) {
            input.readFully(header)
            total += BLOCK
            if (header.all { it == 0.toByte() }) break
            val checksum = header.indices.sumOf { if (it in 148..155) 32L else header[it].toLong() and 255L }
            require(checksum == header.octal(148, 8)) { "Invalid tar checksum" }
            val size = header.octal(124, 12)
            require(size in 0..MAX_EXTRACTED_BINARY_BYTES) { "Oversized tar entry" }
            val padding = (BLOCK - size % BLOCK) % BLOCK
            total += size + padding
            require(total <= MAX_TAR_BYTES) { "Oversized expanded tar" }

            val prefix = header.field(345, 155)
            val name = header.field(0, 100)
            val path = safePath(if (prefix.isEmpty()) name else "$prefix/$name")
            when (header[156].toInt().toChar()) {
                'g' -> input.transferExact(size, buffer)
                '1', '2' -> {
                    require(size == 0L)
                    for (link in listOfNotNull(path, pendingPath)) {
                        val leaf = link.trimEnd('/').substringAfterLast('/')
                        require(leaf != "codex" && leaf != "codex-code-mode-host") { "Codex links are not allowed" }
                    }
                    pendingPath = null
                }
                'x', 'L' -> {
                    require(size <= 65536 && pendingPath == null)
                    val bytes = ByteArray(size.toInt()).also { input.readFully(it) }
                    pendingPath = if (header[156].toInt().toChar() == 'L') {
                        safePath(bytes.decodeToString().trimEnd('\u0000'))
                    } else {
                        paxPath(bytes)
                    }
                }
                '5' -> {
                    require(size == 0L)
                    pendingPath = null
                }
                '0', '\u0000' -> {
                    val leaf = (pendingPath ?: path).substringAfterLast('/')
                    pendingPath = null
                    // Never materialize archive paths, links, or permissions on the host.
                    if (leaf == "codex" || leaf == "codex-code-mode-host") {
                        require(remaining.remove(leaf) && size > 0L) { "Duplicate or empty $leaf" }
                        Files.newOutputStream(directory.resolve(leaf).toPath(), StandardOpenOption.CREATE_NEW).use {
                            input.transferExact(size, buffer, it)
                        }
                    } else {
                        input.transferExact(size, buffer)
                    }
                }
                else -> error("Unsupported tar link or special entry")
            }
            input.transferExact(padding, buffer)
        }
        require(remaining.isEmpty() && pendingPath == null) { "Incomplete Codex pair in archive" }
        // Drain through the gzip trailer (CRC) without accepting appended entries or a padding bomb.
        while (true) {
            val count = input.read(buffer)
            if (count == -1) break
            total += count
            require(total <= MAX_TAR_BYTES && (0 until count).all { buffer[it].toInt() == 0 })
        }
    }

    private fun safePath(path: String): String {
        require(path.isNotBlank() && !path.startsWith('/') && '\\' !in path && ':' !in path &&
            '\u0000' !in path && ".." !in path.split('/')
        ) { "Unsafe tar path" }
        return path
    }

    private fun paxPath(bytes: ByteArray): String? {
        var path: String? = null
        var start = 0
        while (start < bytes.size) {
            val space = (start until bytes.size).first { bytes[it].toInt() == 32 }
            val length = bytes.ascii(start, space - start).toInt()
            require(length in (space - start + 3)..(bytes.size - start))
            val end = start + length
            require(bytes[end - 1].toInt() == 10)
            val record = bytes.decodeToString(space + 1, end - 1)
            when (record.substringBefore('=')) {
                "path" -> path = safePath(record.substringAfter('='))
                "size", "linkpath" -> error("Unsupported pax override")
            }
            start = end
        }
        return path
    }

    private fun ByteArray.ascii(offset: Int, length: Int) = String(this, offset, length, Charsets.US_ASCII)
    private fun ByteArray.field(offset: Int, length: Int) = ascii(offset, length).substringBefore('\u0000')
    private fun ByteArray.octal(offset: Int, length: Int) = field(offset, length).trim().toLong(8)

    private fun DataInputStream.transferExact(size: Long, buffer: ByteArray, output: OutputStream? = null) {
        var left = size
        while (left > 0) {
            val count = minOf(left, buffer.size.toLong()).toInt()
            readFully(buffer, 0, count)
            output?.write(buffer, 0, count)
            left -= count
        }
    }
}
