package com.remotehelp.app.rtc

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * WebRTC 引擎：连接工厂、音视频源、屏幕采集、PeerConnection 组装。
 *
 * 一条 PeerConnection 同时承载：屏幕共享视频、双向语音、可选双向视频、
 * 控制数据通道。媒体经 DTLS-SRTP 端到端加密，信令服务器无法查看或篡改
 * （SDP 中的 DTLS 指纹经由带签名的信令传递，见 docs/SECURITY.md）。
 */
class RtcEngine(private val context: Context) {

    /** 全局共享的 EGL 上下文（所有渲染器与采集用同一个） */
    val eglBase: EglBase = EglBase.create()

    private var factory: PeerConnectionFactory? = null
    private var adm: org.webrtc.audio.JavaAudioDeviceModule? = null

    private var screenCapturer: VideoCapturer? = null
    private var cameraCapturer: VideoCapturer? = null
    private var screenHelper: SurfaceTextureHelper? = null
    private var cameraHelper: SurfaceTextureHelper? = null

    /** 麦克风源。 */
    fun createAudioSource(): AudioSource = factory().createAudioSource(MediaConstraints())

    fun createAudioTrack(source: AudioSource): AudioTrack =
        factory().createAudioTrack("mic", source)

    /** 前置摄像头源；无可用前摄返回 null。capturer 尚未启动。 */
    fun createFrontCameraSource(): Pair<VideoSource, CameraVideoCapturer>? {
        val enumerator = Camera2Enumerator(context)
        val name = enumerator.deviceNames.firstOrNull { enumerator.isFrontFacing(it) }
            ?: enumerator.deviceNames.firstOrNull()
            ?: return null
        val capturer = enumerator.createCapturer(name, null) ?: return null
        val source = factory().createVideoSource(false)
        cameraHelper = SurfaceTextureHelper.create("rh-cam", eglBase.eglBaseContext)
        capturer.initialize(cameraHelper, context, source.capturerObserver)
        cameraCapturer = capturer
        return source to capturer
    }

    /**
     * 屏幕采集源（需要 MediaProjection 授权结果 Intent）。内部立即开始采集。
     * [onProjectionStop]：系统终止投屏（用户从状态栏停止等）时回调。
     */
    fun createScreenSource(
        projectionIntent: Intent,
        fps: Int = SCREEN_FPS,
        onProjectionStop: () -> Unit,
    ): Pair<VideoSource, VideoCapturer> {
        val capturer = ScreenCapturerAndroid(
            projectionIntent,
            object : MediaProjection.Callback() {
                override fun onStop() {
                    onProjectionStop()
                }
            },
        )
        val source = factory().createVideoSource(true)
        screenHelper = SurfaceTextureHelper.create("rh-screen", eglBase.eglBaseContext)
        capturer.initialize(screenHelper, context, source.capturerObserver)
        val (w, h) = realScreenSize()
        capturer.startCapture(w, h, fps)
        screenCapturer = capturer
        return source to capturer
    }

    /** 物理屏幕尺寸（像素）。 */
    fun realScreenSize(): Pair<Int, Int> {
        return try {
            if (Build.VERSION.SDK_INT >= 30) {
                realScreenSizeApi30()
            } else {
                val dm = context.resources.displayMetrics
                dm.widthPixels to dm.heightPixels
            }
        } catch (e: Exception) {
            val dm = context.resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
    }

    @RequiresApi(30)
    private fun realScreenSizeApi30(): Pair<Int, Int> {
        val wm = context.getSystemService(android.view.WindowManager::class.java)
        val bounds = wm.maximumWindowMetrics.bounds
        return bounds.width() to bounds.height()
    }

    fun createVideoTrack(source: VideoSource, id: String): VideoTrack =
        factory().createVideoTrack(id, source)

    /**
     * 创建 PeerConnection。ICE：公共 STUN（默认）+ 用户自建 TURN（如有）。
     * 同一局域网场景即使 STUN 不可达也能以 host 候选直连。
     */
    fun createPeerConnection(
        iceServers: List<PeerConnection.IceServer>,
        observer: PeerConnection.Observer,
    ): PeerConnection? {
        val config = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        return factory().createPeerConnection(config, observer)
    }

    /**
     * 创建 offer 并等待 ICE 收集完成（非 trickle：SDP 内含完整候选）。
     * 收集超时返回当前结果（局域网 host 候选可用时仍能连上）。
     */
    suspend fun offerWithCandidates(pc: PeerConnection, gatherTimeoutMs: Long = GATHER_TIMEOUT_MS): String {
        pc.setLocalSuspend(pc.createOfferSuspend())
        waitForGathering(pc, gatherTimeoutMs)
        return requireNotNull(pc.localDescription).description
    }

    /** 同上，创建 answer。 */
    suspend fun answerWithCandidates(pc: PeerConnection, gatherTimeoutMs: Long = GATHER_TIMEOUT_MS): String {
        pc.setLocalSuspend(pc.createAnswerSuspend())
        waitForGathering(pc, gatherTimeoutMs)
        return requireNotNull(pc.localDescription).description
    }

    private suspend fun waitForGathering(pc: PeerConnection, timeoutMs: Long) {
        withTimeoutOrNull(timeoutMs) {
            while (pc.iceGatheringState() != PeerConnection.IceGatheringState.COMPLETE) {
                delay(50)
            }
        }
    }

    /** 释放采集与工厂。PeerConnection 由会话控制器自行 close。 */
    fun release() {
        runCatching { screenCapturer?.stopCapture() }
        runCatching { cameraCapturer?.stopCapture() }
        screenCapturer = null
        cameraCapturer = null
        screenHelper?.dispose()
        cameraHelper?.dispose()
        screenHelper = null
        cameraHelper = null
        factory?.dispose()
        factory = null
        adm?.release()
        adm = null
        eglBase.release()
    }

    @Synchronized
    private fun factory(): PeerConnectionFactory {
        if (factory == null) {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions(),
            )
            val audioModule = org.webrtc.audio.JavaAudioDeviceModule.builder(context)
                .setUseHardwareAcousticEchoCanceler(true)
                .setUseHardwareNoiseSuppressor(true)
                .createAudioDeviceModule()
            adm = audioModule
            factory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext))
                .setAudioDeviceModule(audioModule)
                .createPeerConnectionFactory()
        }
        return requireNotNull(factory)
    }

    companion object {
        const val SCREEN_FPS = 12
        const val GATHER_TIMEOUT_MS = 4_000L
    }

    /**
     * 轨道/流 id 约定：发送方 createVideoTrack 用这些名字命名，
     * 接收方 onTrack 按 track.id() 路由到对应渲染器；流 id（msid）仅用于
     * SDP 展示与调试。音频由 AudioDeviceModule 自动播放，无需路由。
     */
    object TrackIds {
        const val SCREEN = "screen"
        const val ELDER_CAM = "elder-cam"
        const val ELDER_VOICE = "voice"
        const val HELPER_CAM = "helper-cam"
        const val HELPER_VOICE = "helper-voice"
    }
}

// ---- SdpObserver 的协程封装（一次性等待，双 observer 区分 create/set 回调） ----

private class CreateObserver(
    private val onCreated: (SessionDescription) -> Unit,
    private val onFailed: (String?) -> Unit,
) : SdpObserver {
    override fun onCreateSuccess(sdp: SessionDescription) = onCreated(sdp)
    override fun onCreateFailure(error: String?) = onFailed(error)
    override fun onSetSuccess() {}
    override fun onSetFailure(error: String?) {}
}

private class SetObserver(
    private val onSet: () -> Unit,
    private val onFailed: (String?) -> Unit,
) : SdpObserver {
    override fun onCreateSuccess(sdp: SessionDescription) {}
    override fun onCreateFailure(error: String?) {}
    override fun onSetSuccess() = onSet()
    override fun onSetFailure(error: String?) = onFailed(error)
}

suspend fun PeerConnection.createOfferSuspend(): SessionDescription =
    suspendCancellableCoroutine { cont ->
        createOffer(
            CreateObserver(
                onCreated = { cont.resume(it) },
                onFailed = { cont.resumeWithException(IllegalStateException("createOffer failed: $it")) },
            ),
            MediaConstraints(),
        )
    }

suspend fun PeerConnection.createAnswerSuspend(): SessionDescription =
    suspendCancellableCoroutine { cont ->
        createAnswer(
            CreateObserver(
                onCreated = { cont.resume(it) },
                onFailed = { cont.resumeWithException(IllegalStateException("createAnswer failed: $it")) },
            ),
            MediaConstraints(),
        )
    }

suspend fun PeerConnection.setLocalSuspend(sdp: SessionDescription) {
    suspendCancellableCoroutine { cont ->
        setLocalDescription(
            SetObserver(
                onSet = { cont.resume(Unit) },
                onFailed = { cont.resumeWithException(IllegalStateException("setLocalDescription failed: $it")) },
            ),
            sdp,
        )
    }
}

suspend fun PeerConnection.setRemoteSuspend(sdp: SessionDescription) {
    suspendCancellableCoroutine { cont ->
        setRemoteDescription(
            SetObserver(
                onSet = { cont.resume(Unit) },
                onFailed = { cont.resumeWithException(IllegalStateException("setRemoteDescription failed: $it")) },
            ),
            sdp,
        )
    }
}
