package com.remotehelp.app.crypto

import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 信令认证密码学（纯 JVM，可在单元测试中验证）。
 *
 * 目标：信令服务器只做转发，绝不知道安全码。两台设备用共享的安全码
 * 对每条信令消息计算 HMAC，由接收方校验——发送方与接收方之外任何人
 * （包括服务器）都无法伪造或篡改信令。
 *
 * 规范（与 tools/crypto_check.py 保持一致，勿改动其中任何常量）：
 *   key      = PBKDF2-HMAC-SHA256(password=安全码, salt="remote-help/v1|"+连接码,
 *                                  iterations=60000, dkLen=32)
 *   canonical= "rh1|" + 连接码 + "|" + 角色 + "|" + ts(秒) + "|" + hex(SHA256(body))
 *   auth     = base64( HMAC-SHA256(key, canonical) )   （标准 base64 含 padding）
 *
 * 连接码参与盐值派生：每个会话的密钥都是一次性的。
 * 时间戳参与签名并由服务器限制在 ±120 秒窗口内：防重放。
 */
object SignalCrypto {

    const val SALT_PREFIX = "remote-help/v1|"
    const val CANONICAL_PREFIX = "rh1"
    private const val PBKDF2_ITERATIONS = 60_000
    private const val KEY_BITS = 256

    /** 角色常量（写入 canonical，防止把某一方消息原样回放给另一方） */
    object Role {
        const val ELDER = "elder"
        const val HELPER = "helper"
    }

    /** 由安全码与本次连接码派生一次会话密钥。 */
    fun deriveKey(securityCode: String, roomCode: String): ByteArray {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(
            securityCode.toCharArray(),
            (SALT_PREFIX + roomCode).toByteArray(Charsets.UTF_8),
            PBKDF2_ITERATIONS,
            KEY_BITS,
        )
        return factory.generateSecret(spec).encoded
    }

    /** 构造待签名的规范化字符串。 */
    fun canonical(roomCode: String, role: String, tsSeconds: Long, body: ByteArray): String =
        "$CANONICAL_PREFIX|$roomCode|$role|$tsSeconds|" + sha256Hex(body)

    /** 计算 auth = base64(HMAC-SHA256(key, canonical))。 */
    fun sign(key: ByteArray, canonical: String): String =
        Base64.getEncoder().encodeToString(mac(key, canonical))

    /** 常量时间校验 auth，避免时序侧信道。 */
    fun verify(key: ByteArray, canonical: String, auth: String): Boolean {
        val expected = mac(key, canonical)
        val actual = runCatching { Base64.getDecoder().decode(auth) }.getOrNull()
            ?: return false
        return MessageDigest.isEqual(expected, actual)
    }

    private fun mac(key: ByteArray, canonical: String): ByteArray {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(key, "HmacSHA256"))
        return m.doFinal(canonical.toByteArray(Charsets.UTF_8))
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
}
