package com.remotehelp.app.ui

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.remotehelp.app.R
import com.remotehelp.app.databinding.ActivityElderCodeBinding
import com.remotehelp.app.session.ElderSessionRuntime
import com.remotehelp.app.session.ElderSessionService
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 老人端"等待连接"页：以超大字号展示 6 位连接码 + 倒计时。
 * 语音播报连接码（"再念一遍"按钮），避免老人看不清数字。
 * 子女连接成功后自动跳到会话页。
 */
class ElderCodeActivity : AppCompatActivity() {

    private lateinit var binding: ActivityElderCodeBinding
    private var tts: ElderTts? = null
    private var spokenOnce = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityElderCodeBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val code = ElderSessionRuntime.code.value
        if (code == null) {
            finish()
            return
        }

        // 数字间加空格便于逐位阅读："4 2 9 1 7 3"
        binding.codeText.text = code.toCharArray().joinToString(" ")
        binding.btnCancel.setOnClickListener {
            ElderSessionService.stop(this)
            finish()
        }
        binding.btnRepeat.setOnClickListener { speakCode(code) }
        if (!spokenOnce) {
            spokenOnce = true
            speakCode(code)
        }

        startCountdown()

        lifecycleScope.launch {
            ElderSessionRuntime.status.collect { status ->
                when (status) {
                    ElderSessionRuntime.Status.CONNECTED -> {
                        startActivity(Intent(this@ElderCodeActivity, ElderSessionActivity::class.java))
                        finish()
                    }
                    ElderSessionRuntime.Status.ENDED,
                    ElderSessionRuntime.Status.FAILED,
                    -> {
                        ElderSessionRuntime.notice.value?.let {
                            Toast.makeText(this@ElderCodeActivity, it, Toast.LENGTH_LONG).show()
                        }
                        finish()
                    }
                    else -> {}
                }
            }
        }
    }

    private fun startCountdown() {
        lifecycleScope.launch {
            var secondsLeft = ROOM_TTL_SECONDS
            while (secondsLeft > 0 && ElderSessionRuntime.status.value == ElderSessionRuntime.Status.WAITING) {
                binding.countdownText.text = getString(
                    R.string.code_countdown, secondsLeft / 60, secondsLeft % 60,
                )
                delay(1_000)
                secondsLeft--
            }
            if (secondsLeft <= 0 && ElderSessionRuntime.status.value == ElderSessionRuntime.Status.WAITING) {
                ElderSessionService.stop(this@ElderCodeActivity)
                Toast.makeText(this@ElderCodeActivity, R.string.code_expired, Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }

    private fun speakCode(code: String) {
        if (tts == null) tts = ElderTts(this)
        tts?.speak(getString(R.string.code_tts, code.toCharArray().joinToString("，")))
    }

    override fun onDestroy() {
        tts?.release()
        tts = null
        super.onDestroy()
    }

    companion object {
        private const val ROOM_TTL_SECONDS = 10 * 60
    }
}
