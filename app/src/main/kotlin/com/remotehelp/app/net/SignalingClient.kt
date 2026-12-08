package com.remotehelp.app.net

import com.remotehelp.app.protocol.CreateRoomRequest
import com.remotehelp.app.protocol.Envelope
import com.remotehelp.app.protocol.ErrorReply
import com.remotehelp.app.protocol.OkReply
import com.remotehelp.app.protocol.ProtocolJson
import com.remotehelp.app.protocol.SignalEvent
import com.remotehelp.app.protocol.TokenReply
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.encodeToString
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 信令服务器返回的错误（status 用于 UI 分提示文案）。 */
class SignalingException(
    val status: Int,
    message: String,
) : IOException(message) {

    /** 是否表示"连接码无效或已过期" */
    val isCodeInvalid: Boolean get() = status == 404
}

/**
 * 信令服务器客户端。
 *
 * 客户端只与自建服务器通信；所有敏感载荷先经 [Envelope] 签名——服务器
 * 全程零知识（详见 docs/SECURITY.md）。
 */
class SignalingClient(baseUrl: String) {

    private val base: String = baseUrl.trim().trimEnd('/')
    private val json = ProtocolJson.json

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    /** SSE 长连接专用：无读超时 */
    private val sseHttp: OkHttpClient = http.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    /** 老人端创建房间，返回 elder token。 */
    suspend fun createRoom(code: String): String {
        val rep = post(
            "$base/api/v1/rooms",
            CreateRoomRequest(code), CreateRoomRequest.serializer(),
            TokenReply.serializer(),
        )
        return rep.token
    }

    /** 子女端加入并发送 offer，返回 helper token。 */
    suspend fun join(code: String, envelope: Envelope): String {
        val rep = post(
            "$base/api/v1/rooms/$code/join",
            envelope, Envelope.serializer(),
            TokenReply.serializer(),
        )
        return rep.token
    }

    /** 老人端发送 answer。 */
    suspend fun answer(code: String, elderToken: String, envelope: Envelope) {
        post(
            "$base/api/v1/rooms/$code/answer?token=$elderToken",
            envelope, Envelope.serializer(),
            OkReply.serializer(),
        )
    }

    /** 老人端告知：子女的安全码校验失败。 */
    suspend fun reject(code: String, elderToken: String, envelope: Envelope) {
        post(
            "$base/api/v1/rooms/$code/reject?token=$elderToken",
            envelope, Envelope.serializer(),
            OkReply.serializer(),
        )
    }

    /** 任一端结束会话。 */
    suspend fun end(code: String, token: String, envelope: Envelope) {
        post(
            "$base/api/v1/rooms/$code/end?token=$token",
            envelope, Envelope.serializer(),
            OkReply.serializer(),
        )
    }

    /** 打开角色事件流（SSE）。返回可取消的 EventSource。 */
    fun events(
        code: String,
        role: String,
        token: String,
        onEvent: (SignalEvent) -> Unit,
        onClosed: (Throwable?) -> Unit,
    ): EventSource {
        val request = Request.Builder()
            .url("$base/api/v1/rooms/$code/events?role=$role&token=$token")
            .header("Accept", "text/event-stream")
            .build()
        return EventSources.createFactory(sseHttp)
            .newEventSource(request, object : EventSourceListener() {
                override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                    runCatching { json.decodeFromString(SignalEvent.serializer(), data) }
                        .onSuccess(onEvent)
                }

                override fun onClosed(eventSource: EventSource) {
                    onClosed(null)
                }

                override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                    onClosed(t)
                }
            })
    }

    private suspend fun <Req, Rep> post(
        url: String,
        body: Req,
        bodySerializer: KSerializer<Req>,
        replySerializer: KSerializer<Rep>,
    ): Rep = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .post(json.encodeToString(bodySerializer, body).toRequestBody("application/json".toMediaType()))
            .header("Accept", "application/json")
            .build()
        http.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val serverMsg = runCatching {
                    json.decodeFromString(ErrorReply.serializer(), text).error
                }.getOrNull()
                throw SignalingException(
                    resp.code,
                    serverMsg ?: resp.message,
                )
            }
            json.decodeFromString(replySerializer, text)
        }
    }
}
