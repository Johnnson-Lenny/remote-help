package com.remotehelp.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.remotehelp.app.R
import com.remotehelp.app.data.Settings
import com.remotehelp.app.databinding.ActivityHelperSessionBinding
import com.remotehelp.app.protocol.ControlMsg
import com.remotehelp.app.session.HelperSessionController
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.webrtc.RendererCommon
import org.webrtc.VideoTrack

/**
 * 子女端会话页：满屏显示父母手机画面，点哪操作哪；
 * 顶栏与父母视频通话（PiP），底部控制条：返回/主页/多任务/麦克风/摄像头/结束。
 */
class HelperSessionActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHelperSessionBinding
    private lateinit var settings: Settings

    private var controller: HelperSessionController? = null
    private var screenBound = false
    private var pipBound = false
    private var lastMoveSent = 0L

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { startSession(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHelperSessionBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        settings = Settings.get(this)

        val code = intent.getStringExtra(EXTRA_CODE)
        val securityCode = intent.getStringExtra(EXTRA_SECURITY_CODE)
        if (code.isNullOrBlank() || securityCode.isNullOrBlank()) {
            finish()
            return
        }

        binding.remoteScreen.setOnTouchListener { v, ev -> onTouchRemote(v, ev) }

        val wanted = mutableListOf<String>()
        if (!Perms.hasMic(this)) wanted.add(Manifest.permission.RECORD_AUDIO)
        if (!Perms.hasCamera(this)) wanted.add(Manifest.permission.CAMERA)
        if (wanted.isEmpty()) {
            startSession(emptyMap())
        } else {
            permissionLauncher.launch(wanted.toTypedArray())
        }

        binding.btnKeyBack.setOnClickListener { controller?.key(ControlMsg.KEY_BACK) }
        binding.btnKeyHome.setOnClickListener { controller?.key(ControlMsg.KEY_HOME) }
        binding.btnKeyRecents.setOnClickListener { controller?.key(ControlMsg.KEY_RECENTS) }
        binding.btnMic.setOnClickListener {
            controller?.let {
                val on = !it.micCurrentlyOn()
                it.setMicEnabled(on)
                binding.btnMic.setImageResource(if (on) R.drawable.ic_mic else R.drawable.ic_mic_off)
            }
        }
        binding.btnCam.setOnClickListener {
            controller?.let {
                val on = it.toggleCamera()
                binding.btnCam.setImageResource(if (on) R.drawable.ic_video else R.drawable.ic_video_off)
            }
        }
        binding.btnExit.setOnClickListener { controller?.end() }
    }

    private fun startSession(grants: Map<String, Boolean>) {
        val code = intent.getStringExtra(EXTRA_CODE) ?: return finish()
        val securityCode = intent.getStringExtra(EXTRA_SECURITY_CODE) ?: return finish()

        val micGranted = grants[Manifest.permission.RECORD_AUDIO] ?: Perms.hasMic(this)
        val cameraGranted = grants[Manifest.permission.CAMERA] ?: Perms.hasCamera(this)
        val cameraAvailable = cameraGranted && hasAnyCamera()

        val ctrl = HelperSessionController(
            context = this,
            code = code,
            serverUrl = settings.serverUrl,
            securityCode = securityCode,
            displayName = settings.myName.ifBlank { getString(R.string.default_helper_name) },
            micGranted = micGranted,
            cameraAvailable = cameraAvailable,
        )
        controller = ctrl

        binding.btnMic.setImageResource(if (micGranted) R.drawable.ic_mic else R.drawable.ic_mic_off)
        binding.btnCam.setImageResource(
            if (cameraAvailable) R.drawable.ic_video else R.drawable.ic_video_off,
        )

        lifecycleScope.launch {
            ctrl.state.collect { st ->
                when (st.status) {
                    HelperSessionController.Status.CONNECTING ->
                        binding.statusText.setText(R.string.helper_connecting)

                    HelperSessionController.Status.CONNECTED ->
                        binding.statusText.text = getString(
                            R.string.helper_connected, st.elderName.ifBlank { getString(R.string.elder_default_name) },
                        )

                    HelperSessionController.Status.ENDED -> {
                        showEnd(st.message.ifBlank { getString(R.string.ended_remote) })
                    }

                    HelperSessionController.Status.FAILED -> {
                        showEnd(st.message.ifBlank { getString(R.string.err_generic) })
                    }
                }
            }
        }
        lifecycleScope.launch {
            ctrl.screenTrack.collect { bindTrack(it, TrackRole.SCREEN) }
        }
        lifecycleScope.launch {
            ctrl.elderCamTrack.collect { bindTrack(it, TrackRole.ELDER_CAM) }
        }

        ctrl.start()
    }

    private fun showEnd(message: String) {
        if (isFinishing) return
        binding.statusOverlay.visibility = View.VISIBLE
        binding.statusText.text = message
        binding.controlsBar.visibility = View.GONE
        lifecycleScope.launch {
            delay(2200)
            if (!isFinishing) finish()
        }
    }

    private fun hasAnyCamera(): Boolean =
        packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)

    // ---- 渲染 ----

    private enum class TrackRole { SCREEN, ELDER_CAM }

    private fun bindTrack(track: VideoTrack?, role: TrackRole) {
        val engine = controller?.engine ?: return
        val renderer = if (role == TrackRole.SCREEN) binding.remoteScreen else binding.elderCam
        val alreadyBound = if (role == TrackRole.SCREEN) screenBound else pipBound
        runCatching {
            if (track != null && !alreadyBound) {
                renderer.init(engine.eglBase.eglBaseContext, null)
                renderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                renderer.setMirror(role == TrackRole.ELDER_CAM)
                track.addSink(renderer)
                if (role == TrackRole.SCREEN) screenBound = true else pipBound = true
                if (role == TrackRole.SCREEN) {
                    binding.statusOverlay.visibility = View.GONE
                } else {
                    binding.elderCam.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun releaseRenderers() {
        controller?.screenTrack?.value?.let { runCatching { it.removeSink(binding.remoteScreen) } }
        controller?.elderCamTrack?.value?.let { runCatching { it.removeSink(binding.elderCam) } }
        runCatching { binding.remoteScreen.release() }
        runCatching { binding.elderCam.release() }
        screenBound = false
        pipBound = false
    }

    // ---- 触控映射 ----

    /**
     * 渲染器把视频按比例居中显示（letterbox）。把视图坐标映射回视频
     * 归一化坐标：nx=(x-offX)/dispW, ny=(y-offY)/dispH，并夹紧到 0..1。
     */
    private fun onTouchRemote(v: View, ev: MotionEvent): Boolean {
        val ctrl = controller ?: return false
        if (ctrl.state.value.status != HelperSessionController.Status.CONNECTED) return false

        val (videoW, videoH) = ctrl.helloDims.value ?: return false
        if (v.width == 0 || v.height == 0) return false

        val scale = minOf(
            v.width.toFloat() / videoW,
            v.height.toFloat() / videoH,
        )
        val dispW = videoW * scale
        val dispH = videoH * scale
        val offX = (v.width - dispW) / 2f
        val offY = (v.height - dispH) / 2f

        fun norm(x: Float, y: Float): Pair<Float, Float> {
            val nx = ((x - offX) / dispW).coerceIn(0f, 1f)
            val ny = ((y - offY) / dispH).coerceIn(0f, 1f)
            return nx to ny
        }

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val (nx, ny) = norm(ev.x, ev.y)
                ctrl.pointer(ControlMsg.POINTER_DOWN, nx, ny)
            }
            MotionEvent.ACTION_MOVE -> {
                val now = SystemClock.elapsedRealtime()
                if (now - lastMoveSent >= MOVE_THROTTLE_MS) {
                    lastMoveSent = now
                    val (nx, ny) = norm(ev.x, ev.y)
                    ctrl.pointer(ControlMsg.POINTER_MOVE, nx, ny)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val (nx, ny) = norm(ev.x, ev.y)
                ctrl.pointer(ControlMsg.POINTER_UP, nx, ny)
            }
        }
        return true
    }

    override fun onDestroy() {
        releaseRenderers()
        controller?.release()
        controller = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_SECURITY_CODE = "security"
        private const val MOVE_THROTTLE_MS = 30L
    }
}
