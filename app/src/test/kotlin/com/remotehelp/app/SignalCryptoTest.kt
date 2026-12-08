package com.remotehelp.app

import com.remotehelp.app.crypto.SignalCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 密码学规范向量测试。
 *
 * 期望值由 tools/crypto_check.py（Python 标准库实现）独立生成，
 * 交叉验证 PBKDF2 参数（算法/盐/轮数/长度）、canonical 构造与 HMAC/编码
 * 与规范文档（docs/SECURITY.md）完全一致。
 */
class SignalCryptoTest {

    @Test
    fun `deriveKey matches python vector 1`() {
        val key = SignalCrypto.deriveKey("1234", "654321")
        assertArrayEquals(
            hex("a019c280621d240f007e267d13d6b299130c14cd6636cfd29b1d3c36aa0b42e9"),
            key,
        )
    }

    @Test
    fun `canonical and sign match python vector 1`() {
        val key = SignalCrypto.deriveKey("1234", "654321")
        val body = """{"offer":"test","name":"Amy"}""".toByteArray(Charsets.UTF_8)
        val canonical = SignalCrypto.canonical("654321", SignalCrypto.Role.HELPER, 1733600000, body)
        assertEquals(
            "rh1|654321|helper|1733600000|6a82c9472f5ab4bc31cd08e200367107d834ec60491ef4aebd613db95e54e1ff",
            canonical,
        )
        assertEquals(
            "9TU02RiYAZKLdldzFckMyWnJtBoDw2XurWb0WyuYG8A=",
            SignalCrypto.sign(key, canonical),
        )
    }

    @Test
    fun `deriveKey matches python vector 2`() {
        val key = SignalCrypto.deriveKey("99887766", "012345")
        assertArrayEquals(
            hex("fa6848365fe2e1891e53140d792b34da6804bd9d4b3bb91e5434d2532328fba4"),
            key,
        )
    }

    @Test
    fun `canonical and sign match python vector 2`() {
        val key = SignalCrypto.deriveKey("99887766", "012345")
        val body = """{"answer":"sdp"}""".toByteArray(Charsets.UTF_8)
        val canonical = SignalCrypto.canonical("012345", SignalCrypto.Role.ELDER, 1733601234, body)
        assertEquals(
            "rh1|012345|elder|1733601234|91c29657b0e68f13296224041bd2e0059f1b3e2ceda7e2a2a4ed679b49ff93c1",
            canonical,
        )
        assertEquals(
            "UBrJx1A42tnr8M9gL6zbyoETekqEVVuBTIeJFJKy8ug=",
            SignalCrypto.sign(key, canonical),
        )
    }

    @Test
    fun `verify accepts correct auth and rejects tampering`() {
        val key = SignalCrypto.deriveKey("1234", "654321")
        val body = """{"offer":"test","name":"Amy"}""".toByteArray(Charsets.UTF_8)
        val canonical = SignalCrypto.canonical("654321", SignalCrypto.Role.HELPER, 1733600000, body)
        val auth = SignalCrypto.sign(key, canonical)

        assertTrue(SignalCrypto.verify(key, canonical, auth))
        assertFalse(SignalCrypto.verify(key, canonical + "x", auth))
        assertFalse(SignalCrypto.verify(key, canonical, auth.dropLast(2) + "xx"))
        assertFalse(SignalCrypto.verify(key, canonical, "not-base64!"))
        // 错误的安全码派生出不同密钥 → 校验必须失败
        val wrongKey = SignalCrypto.deriveKey("1235", "654321")
        assertFalse(SignalCrypto.verify(wrongKey, canonical, auth))
    }

    @Test
    fun `key differs per room code`() {
        val a = SignalCrypto.deriveKey("1234", "654321")
        val b = SignalCrypto.deriveKey("1234", "654322")
        assertFalse(a.contentEquals(b))
    }

    private fun hex(s: String): ByteArray =
        ByteArray(s.length / 2) { i -> ((Character.digit(s[i * 2], 16) shl 4) + Character.digit(s[i * 2 + 1], 16)).toByte() }
}
