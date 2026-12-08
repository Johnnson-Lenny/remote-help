package com.remotehelp.app

import com.remotehelp.app.protocol.ControlMsg
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 控制通道 JSON 协议的序列化往返与判别字段。 */
class ControlProtocolTest {

    @Test
    fun `pointer roundtrip`() {
        val msg = ControlMsg.Pointer(ControlMsg.POINTER_DOWN, 0.25f, 0.5f)
        val decoded = ControlMsg.decode(ControlMsg.encode(msg))
        assertEquals(msg, decoded)
    }

    @Test
    fun `key roundtrip`() {
        val msg = ControlMsg.Key(ControlMsg.KEY_BACK)
        assertEquals(msg, ControlMsg.decode(ControlMsg.encode(msg)))
    }

    @Test
    fun `text roundtrip with cjk content`() {
        val msg = ControlMsg.Text("验证码是1234，请输入")
        assertEquals(msg, ControlMsg.decode(ControlMsg.encode(msg)))
    }

    @Test
    fun `hello carries discriminator`() {
        val json = ControlMsg.encode(ControlMsg.Hello(name = "小明", w = 1080, h = 2400))
        assertTrue(json.contains("\"t\":\"hello\""))
        assertEquals(ControlMsg.Hello("小明", 1080, 2400), ControlMsg.decode(json))
    }

    @Test
    fun `bye default reason encoded and decoded`() {
        val json = ControlMsg.encode(ControlMsg.Bye())
        assertEquals(ControlMsg.Bye(""), ControlMsg.decode(json))
    }

    @Test
    fun `garbage input returns null instead of throwing`() {
        assertNull(ControlMsg.decode("not json"))
        assertNull(ControlMsg.decode("{\"t\":\"unknown-type\"}"))
        assertNull(ControlMsg.decode(""))
    }
}
