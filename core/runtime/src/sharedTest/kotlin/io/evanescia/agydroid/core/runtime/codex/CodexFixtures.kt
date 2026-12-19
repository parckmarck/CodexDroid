package io.evanescia.agydroid.core.runtime.codex

import io.evanescia.agydroid.core.runtime.ElfAlignmentInspector
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPOutputStream

internal fun elf(version: Int, alignment: Long = 16384L, machine: Int = ElfAlignmentInspector.EM_AARCH64): ByteArray =
    ByteBuffer.allocate(121).order(ByteOrder.LITTLE_ENDIAN).apply {
        put(byteArrayOf(127, 69, 76, 70, 2, 1, 1))
        putShort(18, machine.toShort())
        putLong(32, 64)
        putShort(54, 56)
        putShort(56, 1)
        putInt(64, 1)
        putLong(112, alignment)
        put(120, version.toByte())
    }.array()

internal fun gzip(bytes: ByteArray) = ByteArrayOutputStream().apply {
    GZIPOutputStream(this).use { it.write(bytes) }
}.toByteArray()

internal fun tar(vararg entries: Pair<String, ByteArray>, types: List<Char> = emptyList()) = ByteArrayOutputStream().apply {
    entries.forEachIndexed { index, (name, contents) ->
        val header = ByteArray(512)
        name.toByteArray().copyInto(header)
        contents.size.toString(8).padStart(11, '0').toByteArray().copyInto(header, 124)
        header.fill(32, 148, 156)
        header[156] = (types.getOrNull(index) ?: '0').code.toByte()
        "ustar".toByteArray().copyInto(header, 257)
        header.sumOf { it.toInt() and 255 }.toString(8).padStart(6, '0').toByteArray().copyInto(header, 148)
        header[154] = 0
        write(header)
        write(contents)
        write(ByteArray((512 - contents.size % 512) % 512))
    }
    write(ByteArray(1024))
}.toByteArray()

internal val CODEX_SERVER = """
    #!/bin/sh
    set -eu
    echo $$ > parent
    if [ -f spawn-child ]; then
        trap '' TERM
        /bin/sleep 60 &
        echo $! > child
    fi
    /usr/bin/env > environment
    printf '%s\n' "$@" > arguments
    reply() { printf '{"id":%s,"result":%s}\n' "${'$'}id" "${'$'}1"; }
    while IFS= read -r line; do
        printf '%s\n' "${'$'}line" >> requests
        id=${'$'}{line#*\"id\":}
        id=${'$'}{id%%[!0-9]*}
        case "${'$'}line" in
            *'"method":"initialize"'*)
                if [ -f fail-initialize ]; then reply '{}'; else reply '{"userAgent":"codex-fixture"}'; fi
                ;;
            *'"method":"initialized"'*) ;;
            *'"method":"model/list"'*) reply '{"data":[]}' ;;
            *'"method":"account/rateLimits/read"'*) reply '{"rateLimits":{}}' ;;
            *'"method":"thread/start"'*|*'"method":"thread/resume"'*) reply '{"thread":{"id":"thread-1"}}' ;;
            *'"method":"turn/start"'*)
                reply '{"turn":{"id":"turn-1","status":"inProgress"}}'
                echo '{"method":"turn/started","params":{"threadId":"thread-1","turn":{"id":"turn-1"}}}'
                echo '{"method":"item/agentMessage/delta","params":{"threadId":"thread-1","turnId":"turn-1","itemId":"m","delta":"partial"}}'
                ;;
            *'"method":"turn/steer"'*)
                reply '{"turnId":"turn-1"}'
                echo '{"id":99,"method":"item/commandExecution/requestApproval","params":{"threadId":"thread-1","turnId":"turn-1","itemId":"cmd"}}'
                ;;
            *'"id":99,'*)
                echo '{"method":"turn/completed","params":{"threadId":"thread-1","turn":{"id":"turn-1","status":"completed"}}}'
                ;;
            *'"method":"turn/interrupt"'*) ;;
            *'"method":"account/login/start"'*)
                reply '{"type":"chatgptDeviceCode","loginId":"login","userCode":"ABCD","verificationUrl":"https://auth.example/device"}'
                echo '{}' > "${'$'}CODEX_HOME/auth.json"
                echo '{"method":"account/login/completed","params":{"loginId":"login","success":true}}'
                ;;
            *'"method":"account/logout"'*) reply '{}' ;;
            *) exit 2 ;;
        esac
    done
""".trimIndent()
