package com.remotehelp.app.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 控制通道消息（WebRTC DataChannel，端到端加密，不经过服务器）。
 * JSON 序列化，判别字段为 "t"。
 */
@Serializable
sealed class ControlMsg {

    /** 会话建立时老人端发出：自己的屏幕尺寸（归一化坐标换算用） */
    @Serializable
    @SerialName("hello")
    data class Hello(val name: String = "", val w: Int = 0, val h: Int = 0) : ControlMsg()

    /** 触控事件：phase ∈ {POINTER_DOWN, POINTER_MOVE, POINTER_UP}，坐标归一化到 0..1 */
    @Serializable
    @SerialName("pt")
    data class Pointer(val phase: Int, val x: Float, val y: Float) : ControlMsg()

    /** 系统导航键：back | home | recents */
    @Serializable
    @SerialName("key")
    data class Key(val key: String) : ControlMsg()

    /** 向当前聚焦的输入框注入文本（无障碍 ACTION_SET_TEXT） */
    @Serializable
    @SerialName("tx")
    data class Text(val text: String) : ControlMsg()

    /** 任一方结束会话 */
    @Serializable
    @SerialName("bye")
    data class Bye(val reason: String = "") : ControlMsg()

    companion object {
        const val POINTER_DOWN = 0
        const val POINTER_MOVE = 1
        const val POINTER_UP = 2

        const val KEY_BACK = "back"
        const val KEY_HOME = "home"
        const val KEY_RECENTS = "recents"

        private val json = Json {
            classDiscriminator = "t"
            ignoreUnknownKeys = true
            encodeDefaults = false
        }

        fun encode(msg: ControlMsg): String = json.encodeToString(msg)

        fun decode(raw: String): ControlMsg? = runCatching {
            json.decodeFromString<ControlMsg>(raw)
        }.getOrNull()
    }
}
