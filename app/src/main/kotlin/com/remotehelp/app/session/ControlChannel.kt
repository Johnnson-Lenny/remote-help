package com.remotehelp.app.session

import com.remotehelp.app.protocol.ControlMsg
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.webrtc.DataChannel
import java.nio.ByteBuffer

/**
 * DataChannel "control" 的封装：JSON 消息收发。
 * 通道本身走 DTLS 加密，与信令服务器无关。
 */
class ControlChannel(private val dc: DataChannel) {

    var onMessage: ((ControlMsg) -> Unit)? = null
    var onOpen: (() -> Unit)? = null
    var onClose: (() -> Unit)? = null

    private val observer = object : DataChannel.Observer {
        override fun onBufferedAmountChange(l: Long) {}
        override fun onStateChange() {
            when (dc.state()) {
                DataChannel.State.OPEN -> onOpen?.invoke()
                DataChannel.State.CLOSED, DataChannel.State.CLOSING -> onClose?.invoke()
                else -> {}
            }
        }

        override fun onMessage(buffer: DataChannel.Buffer) {
            val bytes = ByteArray(buffer.data.remaining())
            buffer.data.get(bytes)
            val text = runCatching { String(bytes, Charsets.UTF_8) }.getOrNull() ?: return
            ControlMsg.decode(text)?.let { onMessage?.invoke(it) }
        }
    }

    init {
        dc.registerObserver(observer)
    }

    /** 发送控制消息。返回 false 表示通道不可用。 */
    fun send(msg: ControlMsg): Boolean {
        if (dc.state() != DataChannel.State.OPEN) return false
        val bytes = ControlMsg.encode(msg).toByteArray(Charsets.UTF_8)
        return try {
            dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), true))
            true
        } catch (e: Exception) {
            false
        }
    }

    fun close() {
        runCatching { dc.close() }
    }
}

/**
 * 服务 → 无障碍服务 的进程内消息总线。
 * 老人端会话服务收到控制消息后投递到这里，由无障碍服务消费并注入。
 */
object ControlBus {
    val events: MutableSharedFlow<ControlMsg> = MutableSharedFlow(
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    fun post(msg: ControlMsg) {
        events.tryEmit(msg)
    }
}
