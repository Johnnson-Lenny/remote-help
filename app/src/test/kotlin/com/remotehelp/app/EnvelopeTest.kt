package com.remotehelp.app

import com.remotehelp.app.crypto.SignalCrypto
import com.remotehelp.app.protocol.AnswerBody
import com.remotehelp.app.protocol.Envelopes
import com.remotehelp.app.protocol.JoinBody
import com.remotehelp.app.protocol.ProtocolJson
import com.remotehelp.app.protocol.ReasonBody
import com.remotehelp.app.protocol.SignalEvent
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 信令信封的构建/校验 + SSE 事件 JSON 与服务器 wire 格式的一致性。
 */
class EnvelopeTest {

    private val secCode = "888888"
    private val room = "246810"

    @Test
    fun `build and verify roundtrip`() {
        val body = ProtocolJson.json.encodeToString(JoinBody("offer-sdp", "小明"))
        val env = Envelopes.build(secCode, room, SignalCrypto.Role.HELPER, body)
        assertTrue(Envelopes.verify(secCode, room, SignalCrypto.Role.HELPER, env))
    }

    @Test
    fun `role cannot be swapped - anti reflection`() {
        val body = """{"answer":"x"}"""
        val env = Envelopes.build(secCode, room, SignalCrypto.Role.HELPER, body)
        // 接收端必须以"期望角色"校验：同一信封不能冒充另一个角色
        assertFalse(Envelopes.verify(secCode, room, SignalCrypto.Role.ELDER, env))
    }

    @Test
    fun `wrong security code fails verification`() {
        val env = Envelopes.build(secCode, room, SignalCrypto.Role.ELDER, """{"answer":"y"}""")
        assertFalse(Envelopes.verify("888889", room, SignalCrypto.Role.ELDER, env))
    }

    @Test
    fun `sse event json matches server wire format`() {
        // 服务器（Go）输出的字段：type/ts/auth/body
        val raw = """{"type":"join","ts":1733600000,"auth":"QUJD","body":"{\"offer\":\"v=0\",\"name\":\"Amy\"}"}"""
        val ev = ProtocolJson.json.decodeFromString(SignalEvent.serializer(), raw)
        assertEquals("join", ev.type)
        assertEquals(1733600000, ev.ts)
        assertEquals("QUJD", ev.auth)
        val env = ev.envelope()!!
        val join = ProtocolJson.json.decodeFromString(JoinBody.serializer(), env.body)
        assertEquals("Amy", join.name)
    }

    @Test
    fun `answer body carries cam flag`() {
        val json = ProtocolJson.json.encodeToString(AnswerBody("sdp", true))
        val body = ProtocolJson.json.decodeFromString(AnswerBody.serializer(), json)
        assertTrue(body.cam)
    }

    @Test
    fun `reason body with defaults`() {
        val body = ProtocolJson.json.decodeFromString(ReasonBody.serializer(), """{"reason":"bad-auth"}""")
        assertEquals("bad-auth", body.reason)
    }
}
