package io.evanescia.agydroid.core.runtime

import kotlinx.serialization.Serializable
import java.io.File
import java.security.MessageDigest

class RiskConsentRequiredException(
    message: String = "自定义导入二进制无官方签名或可信哈希源，必须由用户显式勾选风险确认后方可执行安装",
) : SecurityException(message)

class ApiKeyValidationException(message: String, cause: Throwable? = null) :
    IllegalArgumentException(message, cause)

@Serializable
enum class SourceTrustLevel {
    OFFICIAL_HTTPS_HASH_VERIFIED,
    UNVERIFIED_CUSTOM_IMPORT_REQUIRES_RISK_CONSENT,
}

const val MAX_EXTRACTED_BINARY_BYTES: Long = 512L * 1024L * 1024L

fun computeFileHashHex(file: File, algorithm: String): String {
    val md = MessageDigest.getInstance(algorithm)
    val buf = ByteArray(65536)
    file.inputStream().use { input ->
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().toHexLower()
}

fun ByteArray.toHexLower(): String =
    joinToString("") { "%02x".format(it) }
