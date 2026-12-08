package com.remotehelp.app.ui

import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.remotehelp.app.R
import com.remotehelp.app.databinding.ActivityElderSessionBinding
import com.remotehelp.app.session.ElderSessionRuntime
import com.remotehelp.app.session.ElderSessionService
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.webrtc.RendererCommon

/**
 * 老人端会话页：看到子女（视频）、听到子女（语音）、一键结束。
 * 同时服务层会展示常驻横幅与通知——即使老人回到桌面也始终可见可断开。
 */
class ElderSessionActivity : AppCompatActivity() {

    private lateinit var binding: ActivityElderSessionBinding
    private var bound = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityElderSessionBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding.btnExit.setOnClickListener { ElderSessionService.stop(this) }

        lifecycleScope.launch {
            ElderSessionRuntime.helperCamTrack.collect { track ->
                bindChildVideo(track)
            }
        }
        lifecycleScope.launch {
            ElderSessionRuntime.status.collect { status ->
                when (status) {
                    ElderSessionRuntime.Status.CONNECTED,
                    ElderSessionRuntime.Status.CONNECTING,
                    -> binding.titleText.text = getString(
                        R.string.elder_session_title,
                        ElderSessionRuntime.helperName.value,
                    )
                    ElderSessionRuntime.Status.WAITING -> finish()

                    ElderSessionRuntime.Status.ENDED,
                    ElderSessionRuntime.Status.FAILED,
                    -> {
                        if (!isFinishing) {
                            bindChildVideo(null)
                            binding.messageText.text =
                                ElderSessionRuntime.notice.value ?: getString(R.string.ended_generic)
                            binding.messageText.visibility = View.VISIBLE
                            binding.btnExit.text = getString(R.string.back)
                            delay(2500)
                            finish()
                        }
                    }
                    ElderSessionRuntime.Status.IDLE -> {}
                }
            }
        }
    }

    private var currentTrack: org.webrtc.VideoTrack? = null

    private fun bindChildVideo(track: org.webrtc.VideoTrack?) {
        val engine = ElderSessionRuntime.engine
        if (track != null && engine != null && !bound) {
            runCatching {
                binding.childVideo.init(engine.eglBase.eglBaseContext, null)
                binding.childVideo.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                track.addSink(binding.childVideo)
                bound = true
                currentTrack = track
                binding.videoHint.visibility = View.GONE
            }
        }
    }

    override fun onDestroy() {
        currentTrack?.let { runCatching { it.removeSink(binding.childVideo) } }
        runCatching { binding.childVideo.release() }
        super.onDestroy()
    }
}
