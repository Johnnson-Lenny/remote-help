package com.remotehelp.app.protocol

import com.remotehelp.app.crypto.SignalCrypto
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 信令传输模型（与 signaling-server 的 wire 格式一一对应）。
 *
 * Envelope.body 是发送方序列化好的 JSON 字符串；auth 覆盖这些**精确字节**，
 * 因此对端校验时不依赖任何重新序列化——防歧义。
 */
object ProtocolJson {
    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        explicitNulls = false
    }
}

/** POST /rooms、/join、/answer、/reject、/end 的请求体 */
@Serializable
data class Envelope(
    /** 发送时刻的 Unix 秒，服务器限制在 ±120s 窗口内（防重放） */
    val ts: Long,
    /** 不透明 JSON 载荷（对服务器隐藏，仅对端解析） */
    val body: String,
    /** 对 canonical 的 HMAC 签名，仅对端可验证 */
    val auth: String,
)

object Envelopes {

    /** 用安全码对载荷签名，构造完整信令信封。 */
    fun build(securityCode: String, roomCode: String, role: String, body: String): Envelope {
        val ts = System.currentTimeMillis() / 1000
        val key = SignalCrypto.deriveKey(securityCode, roomCode)
        val canonical =
            SignalCrypto.canonical(roomCode, role, ts, body.toByteArray(Charsets.UTF_8))
        return Envelope(ts, body, SignalCrypto.sign(key, canonical))
    }

    /** 对端校验：期望角色必须与签名时的角色一致（防反射回放）。 */
    fun verify(securityCode: String, roomCode: String, expectedRole: String, env: Envelope): Boolean {
        val key = SignalCrypto.deriveKey(securityCode, roomCode)
        val canonical = SignalCrypto.canonical(
            roomCode, expectedRole, env.ts, env.body.toByteArray(Charsets.UTF_8),
        )
        return SignalCrypto.verify(key, canonical, env.auth)
    }
}

// ---- 各类载荷 ----

@Serializable
data class CreateRoomRequest(val code: String)

@Serializable
data class TokenReply(val token: String)

@Serializable
data class OkReply(val ok: Boolean = false)

@Serializable
data class ErrorReply(val error: String? = null)

/** /join 载荷：子女的 SDP offer 与昵称 */
@Serializable
data class JoinBody(val offer: String, val name: String = "")

/** /answer 载荷：父母的 SDP answer，以及是否开启了摄像头（对端画面路由用） */
@Serializable
data class AnswerBody(val answer: String, val cam: Boolean = false)

/** /reject、/end 载荷 */
@Serializable
data class ReasonBody(val reason: String = "")

/** SSE 事件（服务器转发或服务器自产） */
@Serializable
data class SignalEvent(
    val type: String,
    val ts: Long = 0,
    val auth: String? = null,
    val body: String? = null,
) {
    /** 解出其中的信封（auth 可能空——服务器自产事件没有签名） */
    fun envelope(): Envelope? {
        val b = body ?: return null
        return Envelope(ts, b, auth ?: "")
    }
}
