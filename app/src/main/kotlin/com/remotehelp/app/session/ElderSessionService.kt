package com.remotehelp.app.session

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.remotehelp.app.App
import com.remotehelp.app.R
import com.remotehelp.app.crypto.SignalCrypto
import com.remotehelp.app.data.Settings
import com.remotehelp.app.net.SignalingClient
import com.remotehelp.app.protocol.AnswerBody
import com.remotehelp.app.protocol.ControlMsg
import com.remotehelp.app.protocol.Envelopes
import com.remotehelp.app.protocol.JoinBody
import com.remotehelp.app.protocol.ProtocolJson
import com.remotehelp.app.protocol.ReasonBody
import com.remotehelp.app.protocol.SignalEvent
import com.remotehelp.app.rtc.IceServers
import com.remotehelp.app.rtc.RtcEngine
import com.remotehelp.app.rtc.setRemoteSuspend
import com.remotehelp.app.ui.ElderSessionActivity
import com.remotehelp.app.ui.ElderTts
import com.remotehelp.app.util.getParcelableCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.PeerConnection
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import okhttp3.sse.EventSource
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 老人端会话前台服务：屏幕采集 + 麦克风 + 可选摄像头 → WebRTC 发给子女端；
 * 接收子女的控制消息 → ControlBus → 无障碍服务注入。
 *
 * 生命周期完全由老人侧显式动作驱动：点"发起求助"开始（并完成系统投屏授权），
 * 一键"结束"或任何一方挂断即彻底停止——不存在无人值守的后台通道。
 */
class ElderSessionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ending = AtomicBoolean(false)

    private lateinit var settings: Settings
    private var client: SignalingClient? = null
    private var engine: RtcEngine? = null
    private var pc: PeerConnection? = null

    private var screenSource: VideoSource? = null
    private var screenTrack: VideoTrack? = null
    private var micSource: AudioSource? = null
    private var micTrack: AudioTrack? = null
    private var elderCamTrack: VideoTrack? = null
    private var elderCamCapturer: CameraVideoCapturer? = null

    private var control: ControlChannel? = null
    private var sse: EventSource? = null
    private var overlay: View? = null
    private var tts: ElderTts? = null

    private var code: String = ""
    private var elderToken: String = ""

    private val pcObserver = object : PcObserver() {
        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
            when (newState) {
                PeerConnection.PeerConnectionState.CONNECTED -> onConnected()
                PeerConnection.PeerConnectionState.FAILED -> scope.launch { endSession("connection-failed") }
                else -> {}
            }
        }

        override fun onDataChannel(dataChannel: DataChannel?) {
            dataChannel ?: return
            control = ControlChannel(dataChannel).apply {
                onMessage = { onControl(it) }
                onOpen = {
                    // 告知对端本机屏幕尺寸（协助端按比例映射触控坐标）
                    val (w, h) = engine?.realScreenSize() ?: (0 to 0)
                    send(ControlMsg.Hello(name = settings.myName, w = w, h = h))
                }
            }
        }

        override fun onTrack(transceiver: RtpTransceiver?) {
            val track = transceiver?.receiver?.track() ?: return
            // 轨道 id 即发送方 createVideoTrack 的命名，直接据此路由
            if (track.kind() == "video" && track.id() == RtcEngine.TrackIds.HELPER_CAM) {
                ElderSessionRuntime.helperCamTrack.value = track as VideoTrack
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            if (isRunning()) {
                scope.launch { endSession("elder-hangup") }
            } else {
                stopSelf()
            }
            return START_NOT_STICKY
        }

        val roomCode = intent?.getStringExtra(EXTRA_CODE)
        val token = intent?.getStringExtra(EXTRA_TOKEN)
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data = intent?.getParcelableCompat<Intent>(EXTRA_RESULT_DATA)
        if (roomCode.isNullOrBlank() || token.isNullOrBlank() || resultCode == null || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        code = roomCode
        elderToken = token

        settings = Settings.get(this)
        if (!settings.isPaired()) {
            stopSelf()
            return START_NOT_STICKY
        }

        ElderSessionRuntime.reset()
        ElderSessionRuntime.code.value = roomCode
        ElderSessionRuntime.status.value = ElderSessionRuntime.Status.WAITING

        val eng = RtcEngine(this)
        engine = eng
        ElderSessionRuntime.engine = eng
        client = SignalingClient(settings.serverUrl)
        tts = ElderTts(this)

        // Android 14+：必须先以 mediaProjection 类型进入前台，再使用投屏授权。
        startInForeground(getString(R.string.notif_waiting_title), getString(R.string.notif_waiting_text))

        try {
            val source = eng.createScreenSource(data) {
                scope.launch { endSession("projection-stopped") }
            }
            screenSource = source.first
            screenTrack = eng.createVideoTrack(screenSource!!, "screen")
        } catch (e: Exception) {
            fail(getString(R.string.err_projection))
            return START_NOT_STICKY
        }

        if (hasPermission(android.Manifest.permission.RECORD_AUDIO)) {
            micSource = eng.createAudioSource()
            micTrack = eng.createAudioTrack(micSource!!)
        }

        if (settings.elderVideoEnabled && hasPermission(android.Manifest.permission.CAMERA)) {
            eng.createFrontCameraSource()?.let { (source, capturer) ->
                elderCamTrack = eng.createVideoTrack(source, "elder-cam")
                elderCamCapturer = capturer
                runCatching { capturer.startCapture(640, 480, 15) }
            }
        }

        sse = client?.events(roomCode, "elder", token, ::onSignalEvent, ::onStreamClosed)

        return START_NOT_STICKY
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    // ---- 信令事件 ----

    private fun onSignalEvent(ev: SignalEvent) {
        when (ev.type) {
            "join" -> onJoin(ev)
            "bye" -> onBye(ev)
            else -> {}
        }
    }

    private fun onJoin(ev: SignalEvent) {
        if (ElderSessionRuntime.status.value != ElderSessionRuntime.Status.WAITING) return
        val env = ev.envelope() ?: return

        // 关键安全闸门：仅当对方能算出正确签名（即知道安全码）才继续。
        if (!Envelopes.verify(settings.securityCode, code, SignalCrypto.Role.HELPER, env)) {
            scope.launch {
                val body = ProtocolJson.json.encodeToString(ReasonBody("bad-auth"))
                try {
                    client?.reject(code, elderToken, Envelopes.build(settings.securityCode, code, SignalCrypto.Role.ELDER, body))
                } catch (_: Exception) {
                }
            }
            ElderSessionRuntime.notice.value = getString(R.string.elder_bad_auth)
            tts?.speak(getString(R.string.elder_bad_auth_tts))
            return
        }

        scope.launch { answerTo(env.body) }
    }

    private suspend fun answerTo(joinBodyJson: String) {
        val join = runCatching { ProtocolJson.json.decodeFromString(JoinBody.serializer(), joinBodyJson) }
            .getOrElse { return }
        ElderSessionRuntime.helperName.value =
            join.name.ifBlank { getString(R.string.default_helper_name) }
        ElderSessionRuntime.status.value = ElderSessionRuntime.Status.CONNECTING
        updateNotification(getString(R.string.notif_connecting_title), getString(R.string.notif_connecting_text))

        val newPc = engine?.createPeerConnection(IceServers.from(settings), pcObserver) ?: run {
            fail(getString(R.string.err_rtc))
            return
        }
        pc = newPc
        try {
            newPc.setRemoteSuspend(SessionDescription(SessionDescription.Type.OFFER, join.offer))
        } catch (e: Exception) {
            fail(getString(R.string.err_rtc))
            return
        }

        // 按对方 offer 的媒体行容量挂轨，绝不新增 m-line。
        val offerVideoLines = Regex("m=video").findAll(join.offer).count()
        micTrack?.let { newPc.addTrack(it, listOf(RtcEngine.TrackIds.ELDER_VOICE)) }
        newPc.addTrack(screenTrack!!, listOf(RtcEngine.TrackIds.SCREEN))
        val elderCamAttached = elderCamTrack != null && offerVideoLines >= 2
        if (elderCamAttached) {
            newPc.addTrack(elderCamTrack!!, listOf(RtcEngine.TrackIds.ELDER_CAM))
        }
        val answerSdp = try {
            engine!!.answerWithCandidates(newPc)
        } catch (e: Exception) {
            fail(getString(R.string.err_rtc))
            return
        }
        val answerBody = ProtocolJson.json.encodeToString(AnswerBody(answerSdp, elderCamAttached))
        try {
            client?.answer(
                code, elderToken,
                Envelopes.build(settings.securityCode, code, SignalCrypto.Role.ELDER, answerBody),
            )
        } catch (e: Exception) {
            fail(getString(R.string.err_network))
        }
    }

    private fun onBye(ev: SignalEvent) {
        val reason = runCatching {
            ProtocolJson.json.decodeFromString(ReasonBody.serializer(), ev.body ?: "")
        }.getOrNull()?.reason ?: "ended"
        scope.launch { endSession(reason) }
    }

    private fun onStreamClosed(t: Throwable?) {
        // 等待中的 SSE 断线（网络抖动）重连一次；已建立会话则忽略——
        // 媒体与控制都走 P2P，SSE 断开不影响进行中的会话。
        if (ElderSessionRuntime.status.value == ElderSessionRuntime.Status.WAITING) {
            scope.launch {
                delay(2000)
                if (ElderSessionRuntime.status.value == ElderSessionRuntime.Status.WAITING && !ending.get()) {
                    sse = client?.events(code, "elder", elderToken, ::onSignalEvent, ::onStreamClosed)
                }
            }
        }
    }

    private fun onConnected() {
        if (ElderSessionRuntime.status.value != ElderSessionRuntime.Status.CONNECTED) {
            ElderSessionRuntime.status.value = ElderSessionRuntime.Status.CONNECTED
            updateNotification(
                getString(R.string.notif_active_title),
                getString(R.string.notif_active_text, ElderSessionRuntime.helperName.value),
            )
            tts?.speak(getString(R.string.elder_connected_tts, ElderSessionRuntime.helperName.value))
            showOverlay()
        }
    }

    // ---- 控制消息 ----

    private fun onControl(msg: ControlMsg) {
        when (msg) {
            is ControlMsg.Pointer, is ControlMsg.Key, is ControlMsg.Text -> ControlBus.post(msg)
            is ControlMsg.Bye -> scope.launch { endSession(msg.reason.ifBlank { "helper-hangup" }) }
            is ControlMsg.Hello -> {}
        }
    }

    // ---- 覆盖层横幅（反滥用可见性核心）----

    private fun showOverlay() {
        if (!android.provider.Settings.canDrawOverlays(this)) return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val density = resources.displayMetrics.density

        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = 40 * density
                setColor(0xE6222222.toInt())
            }
            setPadding((24 * density).toInt(), (12 * density).toInt(), (8 * density).toInt(), (12 * density).toInt())
        }
        pill.addView(
            TextView(this).apply {
                text = getString(R.string.elder_overlay_banner)
                setTextColor(Color.WHITE)
                textSize = 16f
                setPadding((24 * density).toInt(), 0, (24 * density).toInt(), 0)
            },
        )
        pill.addView(
            Button(this).apply {
                text = getString(R.string.elder_overlay_stop)
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    cornerRadius = 28 * density
                    setColor(0xFFD32F2F.toInt())
                }
                setOnClickListener { scope.launch { endSession("elder-hangup") } }
            },
        )

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (64 * density).toInt()
        }
        runCatching {
            wm.addView(pill, params)
            overlay = pill
        }
    }

    private fun removeOverlay() {
        overlay?.let {
            runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) }
            overlay = null
        }
    }

    // ---- 通知与前台状态 ----

    private fun startInForeground(title: String, text: String) {
        val notification = buildNotification(title, text)
        if (Build.VERSION.SDK_INT >= 29) {
            // Android 14+：FGS 类型对应的运行时权限未授予就启动会抛 SecurityException。
            // 麦克风/摄像头是可选能力，按实际授权组装类型位掩码。
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            if (hasPermission(android.Manifest.permission.RECORD_AUDIO)) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            if (settings.elderVideoEnabled && hasPermission(android.Manifest.permission.CAMERA)) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            startForeground(App.NOTIFICATION_ID, notification, type)
        } else {
            startForeground(App.NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(title: String, text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, ElderSessionActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, App.CHANNEL_SESSION)
            .setSmallIcon(R.drawable.ic_stat_help)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun updateNotification(title: String, text: String) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
        nm.notify(App.NOTIFICATION_ID, buildNotification(title, text))
    }

    private fun fail(message: String) {
        ElderSessionRuntime.status.value = ElderSessionRuntime.Status.FAILED
        ElderSessionRuntime.notice.value = message
        cleanup()
    }

    // ---- 结束与清理 ----

    private suspend fun endSession(reason: String) {
        if (!ending.compareAndSet(false, true)) return

        val friendly = when (reason) {
            "expired" -> getString(R.string.ended_expired)
            "elder-hangup" -> getString(R.string.ended_self)
            "helper-hangup", "ended" -> getString(R.string.ended_helper)
            "projection-stopped" -> getString(R.string.ended_projection)
            else -> getString(R.string.ended_generic)
        }
        if (ElderSessionRuntime.status.value != ElderSessionRuntime.Status.FAILED) {
            ElderSessionRuntime.notice.value = friendly
        }
        ElderSessionRuntime.status.value = ElderSessionRuntime.Status.ENDED

        control?.send(ControlMsg.Bye(reason))
        val body = ProtocolJson.json.encodeToString(ReasonBody(reason))
        try {
            client?.end(code, elderToken, Envelopes.build(settings.securityCode, code, SignalCrypto.Role.ELDER, body))
        } catch (_: Exception) {
        }
        tts?.speak(getString(R.string.elder_ended_tts))
        cleanup()
    }

    private fun cleanup() {
        removeOverlay()
        runCatching { sse?.cancel() }
        sse = null
        control?.close()
        control = null
        runCatching { pc?.close() }
        pc = null
        runCatching { elderCamCapturer?.stopCapture() }
        elderCamCapturer = null
        runCatching { micSource?.dispose() }
        micSource = null
        runCatching { screenSource?.dispose() }
        screenSource = null
        screenTrack = null
        micTrack = null
        elderCamTrack = null

        // 引擎含共享 EGL 上下文：等 UI（可能仍持有渲染器）释放后再销毁。
        val engineRef = engine
        engine = null
        ElderSessionRuntime.engine = null
        val ttsRef = tts
        tts = null
        Handler(Looper.getMainLooper()).postDelayed({
            ttsRef?.release()
            engineRef?.release()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }, 600)
        scope.cancel()
    }

    override fun onDestroy() {
        removeOverlay()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_TOKEN = "elder_token"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val ACTION_STOP = "com.remotehelp.app.STOP"

        fun start(context: Context, code: String, elderToken: String, resultCode: Int, data: Intent) {
            val intent = Intent(context, ElderSessionService::class.java).apply {
                putExtra(EXTRA_CODE, code)
                putExtra(EXTRA_TOKEN, elderToken)
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        /** UI（老人端"结束"按钮）请求结束会话。 */
        fun stop(context: Context) {
            context.startService(
                Intent(context, ElderSessionService::class.java).setAction(ACTION_STOP),
            )
        }

        fun isRunning(): Boolean =
            ElderSessionRuntime.status.value in setOf(
                ElderSessionRuntime.Status.WAITING,
                ElderSessionRuntime.Status.CONNECTING,
                ElderSessionRuntime.Status.CONNECTED,
            )
    }
}
