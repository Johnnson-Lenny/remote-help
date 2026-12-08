package com.remotehelp.app.session

import android.content.Context
import com.remotehelp.app.R
import com.remotehelp.app.crypto.SignalCrypto
import com.remotehelp.app.net.SignalingClient
import com.remotehelp.app.net.SignalingException
import com.remotehelp.app.protocol.AnswerBody
import com.remotehelp.app.protocol.ControlMsg
import com.remotehelp.app.protocol.Envelope
import com.remotehelp.app.protocol.Envelopes
import com.remotehelp.app.protocol.JoinBody
import com.remotehelp.app.protocol.ProtocolJson
import com.remotehelp.app.protocol.ReasonBody
import com.remotehelp.app.protocol.SignalEvent
import com.remotehelp.app.rtc.IceServers
import com.remotehelp.app.rtc.RtcEngine
import com.remotehelp.app.rtc.setRemoteSuspend
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import okhttp3.sse.EventSource
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 子女端会话控制器：创建 offer（含语音/摄像头轨 + 屏幕接收轨 + 控制通道），
 * 加入信令房间，校验父母的 answer，随后：
 *  - 大屏渲染父母手机屏幕（screenTrack）
 *  - 触控事件归一化后经 DataChannel 回传
 *  - 同时保持双向语音/视频通话
 */
class HelperSessionController(
    context: Context,
    private val code: String,
    private val serverUrl: String,
    private val securityCode: String,
    private val displayName: String,
    /** RECORD_AUDIO 已授权 */
    private val micGranted: Boolean,
    /** CAMERA 已授权且设备有摄像头 */
    private val cameraAvailable: Boolean,
) {

    enum class Status { CONNECTING, CONNECTED, ENDED, FAILED }

    data class UiState(
        val status: Status = Status.CONNECTING,
        val message: String = "",
        /** 对方（老人）昵称 */
        val elderName: String = "",
        /** 对方是否开启了摄像头 */
        val elderCamOn: Boolean = false,
    )

    private val appContext = context.applicationContext
    private val settings = com.remotehelp.app.data.Settings.get(appContext)

    /** WebRTC 引擎。UI 需要其 EGL 上下文来初始化渲染器，故公开。 */
    val engine = RtcEngine(appContext)
    private val client = SignalingClient(serverUrl)
    private val scope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate,
    )

    /** 结束/收尾网络调用专用：不随 UI 生命周期取消，保证"挂断"必达服务器。 */
    private val cleanupScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
    )

    val state = MutableStateFlow(UiState())
    val screenTrack = MutableStateFlow<VideoTrack?>(null)
    val elderCamTrack = MutableStateFlow<VideoTrack?>(null)

    /** 老人端在控制通道 Hello 中通告的屏幕尺寸（触控坐标映射用）。 */
    val helloDims = MutableStateFlow<Pair<Int, Int>?>(null)

    private var pc: PeerConnection? = null
    private var micSource: AudioSource? = null
    private var micTrack: AudioTrack? = null
    private var camTrack: VideoTrack? = null
    private var camCapturer: CameraVideoCapturer? = null
    private var control: ControlChannel? = null
    private var sse: EventSource? = null
    private var helperToken: String = ""
    private var cameraOn = cameraAvailable
    private var micOn = micGranted
    private val ending = AtomicBoolean(false)

    private val observer = object : PcObserver() {
        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
            when (newState) {
                PeerConnection.PeerConnectionState.CONNECTED -> {
                    if (state.value.status == Status.CONNECTING) {
                        state.value = state.value.copy(status = Status.CONNECTED)
                    }
                }
                PeerConnection.PeerConnectionState.FAILED ->
                    fail(appContext.getString(R.string.err_p2p_failed))
                else -> {}
            }
        }

        override fun onTrack(transceiver: RtpTransceiver?) {
            val track = transceiver?.receiver?.track() ?: return
            // 轨道 id 即发送方 createVideoTrack 的命名，直接据此路由
            when {
                track.kind() == "video" && track.id() == RtcEngine.TrackIds.SCREEN ->
                    screenTrack.value = track as VideoTrack
                track.kind() == "video" && track.id() == RtcEngine.TrackIds.ELDER_CAM ->
                    elderCamTrack.value = track as VideoTrack
            }
        }
    }

    fun start() {
        scope.launch {
            try {
                setupAndJoin()
            } catch (e: SignalingException) {
                fail(mapSignalingError(e))
            } catch (e: Exception) {
                fail(e.message ?: appContext.getString(R.string.err_generic))
            }
        }
    }

    private suspend fun setupAndJoin() {
        val newPc = engine.createPeerConnection(IceServers.from(settings), observer)
            ?: throw IllegalStateException(appContext.getString(R.string.err_rtc))
        pc = newPc

        // 媒体行顺序：[audio][helper-cam?][screen(recv)][data]
        if (micGranted) {
            micSource = engine.createAudioSource()
            micTrack = engine.createAudioTrack(micSource!!)
            newPc.addTrack(micTrack!!, listOf(RtcEngine.TrackIds.HELPER_VOICE))
        }
        if (cameraAvailable) {
            val (source, capturer) = engine.createFrontCameraSource()
                ?: throw IllegalStateException("no camera")
            camTrack = engine.createVideoTrack(source, RtcEngine.TrackIds.HELPER_CAM)
            camCapturer = capturer
            runCatching { capturer.startCapture(640, 480, 15) }
            newPc.addTrack(camTrack!!, listOf(RtcEngine.TrackIds.HELPER_CAM))
        }
        newPc.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
        )

        control = ControlChannel(
            newPc.createDataChannel("control", DataChannel.Init()),
        ).apply {
            onMessage = { onControl(it) }
        }

        val offer = engine.offerWithCandidates(newPc)
        val joinBody = ProtocolJson.json.encodeToString(JoinBody(offer, displayName))
        helperToken = client.join(code, Envelopes.build(securityCode, code, SignalCrypto.Role.HELPER, joinBody))
        sse = client.events(code, "helper", helperToken, ::onEvent, ::onSseClosed)
    }

    // ---- 信令事件 ----

    private fun onEvent(ev: SignalEvent) {
        when (ev.type) {
            "answer" -> onAnswer(ev)
            "reject" -> onReject(ev)
            "bye" -> onBye(ev)
            else -> {}
        }
    }

    private fun onAnswer(ev: SignalEvent) {
        val env: Envelope = ev.envelope() ?: return
        if (!Envelopes.verify(securityCode, code, SignalCrypto.Role.ELDER, env)) {
            // 签名对不上：可疑的中间人/重放，立即终止
            fail(appContext.getString(R.string.err_auth_failed))
            return
        }
        val body = runCatching { ProtocolJson.json.decodeFromString(AnswerBody.serializer(), ev.body ?: "") }
            .getOrElse { return }
        scope.launch {
            try {
                pc?.setRemoteSuspend(SessionDescription(SessionDescription.Type.ANSWER, body.answer))
                state.value = state.value.copy(elderCamOn = body.cam)
            } catch (e: Exception) {
                fail(appContext.getString(R.string.err_rtc))
            }
        }
    }

    private fun onReject(ev: SignalEvent) {
        val env = ev.envelope() ?: return
        if (!Envelopes.verify(securityCode, code, SignalCrypto.Role.ELDER, env)) return
        fail(appContext.getString(R.string.err_wrong_security_code))
    }

    private fun onBye(ev: SignalEvent) {
        val reason = runCatching {
            ProtocolJson.json.decodeFromString(ReasonBody.serializer(), ev.body ?: "")
        }.getOrNull()?.reason ?: "ended"
        end(reason)
    }

    private fun onSseClosed(t: Throwable?) {
        // 等待 answer 期间 SSE 断线：延迟后重挂（服务器保留 helper 槽位）。
        // 已建立会话则忽略——媒体与控制都走 P2P，SSE 断开不影响会话。
        if (state.value.status == Status.CONNECTING && !ending.get()) {
            scope.launch {
                delay(2000)
                if (state.value.status == Status.CONNECTING && !ending.get()) {
                    sse = client.events(code, "helper", helperToken, ::onEvent, ::onSseClosed)
                }
            }
        }
    }

    // ---- 控制通道 ----

    private fun onControl(msg: ControlMsg) {
        when (msg) {
            is ControlMsg.Bye -> end(msg.reason.ifBlank { "elder-hangup" })
            is ControlMsg.Hello -> {
                state.value = state.value.copy(elderName = msg.name)
                if (msg.w > 0 && msg.h > 0) {
                    helloDims.value = msg.w to msg.h
                }
            }
            else -> {}
        }
    }

    /** 触控（归一化 0..1）→ DataChannel。 */
    fun pointer(phase: Int, x: Float, y: Float) {
        control?.send(ControlMsg.Pointer(phase, x, y))
    }

    fun key(k: String) {
        control?.send(ControlMsg.Key(k))
    }

    fun setMicEnabled(enabled: Boolean) {
        micOn = enabled
        micTrack?.setEnabled(enabled)
    }

    fun micCurrentlyOn(): Boolean = micOn

    /** 开关自己的摄像头（无需重新协商：轨不变，仅启停采集与轨）。 */
    fun toggleCamera(): Boolean {
        val track = camTrack ?: return false
        cameraOn = !cameraOn
        track.setEnabled(cameraOn)
        if (cameraOn) {
            runCatching { camCapturer?.startCapture(640, 480, 15) }
        } else {
            runCatching { camCapturer?.stopCapture() }
        }
        return cameraOn
    }

    fun cameraCurrentlyOn(): Boolean = cameraOn

    // ---- 结束 ----

    fun end(reason: String = "helper-hangup") {
        if (!ending.compareAndSet(false, true)) return
        control?.send(ControlMsg.Bye(reason))
        cleanupScope.launch {
            try {
                val body = ProtocolJson.json.encodeToString(ReasonBody(reason))
                client.end(code, helperToken, Envelopes.build(securityCode, code, SignalCrypto.Role.HELPER, body))
            } catch (_: Exception) {
            }
        }
        val message = when (reason) {
            "expired" -> appContext.getString(R.string.ended_expired)
            "elder-hangup" -> appContext.getString(R.string.ended_elder)
            "ended" -> appContext.getString(R.string.ended_remote)
            else -> appContext.getString(R.string.ended_self)
        }
        state.value = state.value.copy(status = Status.ENDED, message = message)
        releasePeer()
    }

    private fun fail(message: String) {
        if (ending.get()) return
        ending.set(true)
        state.value = state.value.copy(status = Status.FAILED, message = message)
        runCatching { sse?.cancel() }
        releasePeer()
    }

    private fun releasePeer() {
        runCatching { sse?.cancel() }
        sse = null
        control?.close()
        control = null
        runCatching { pc?.close() }
        pc = null
        runCatching { camCapturer?.stopCapture() }
        camCapturer = null
        runCatching { micSource?.dispose() }
        micSource = null
        micTrack = null
        camTrack = null
    }

    /** Activity 销毁时调用：结束会话、停止会话协程、释放引擎（含 EGL）。 */
    fun release() {
        if (!ending.get()) {
            end("helper-hangup")
        }
        scope.cancel()
        engine.release()
    }

    private fun mapSignalingError(e: SignalingException): String = when {
        e.isCodeInvalid -> appContext.getString(R.string.err_code_invalid)
        e.status == 409 -> appContext.getString(R.string.err_already_joined)
        e.status == 429 -> appContext.getString(R.string.err_rate_limited)
        e.status in 500..599 -> appContext.getString(R.string.err_server_busy)
        else -> appContext.getString(R.string.err_network)
    }
}
