package com.remotehelp.app.ui

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.remotehelp.app.R
import com.remotehelp.app.data.Settings
import com.remotehelp.app.databinding.ActivitySettingsBinding

/**
 * 设置页（双方共用）：服务器地址、安全码、昵称、老人端视频开关、TURN 中继。
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var settings: Settings

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        settings = Settings.get(this)

        binding.inputServerUrl.setText(settings.serverUrl)
        binding.inputSecurityCode.setText(settings.securityCode)
        binding.inputMyName.setText(settings.myName)
        binding.inputTurnUrl.setText(settings.turnUrl)
        binding.inputTurnUser.setText(settings.turnUser)
        binding.inputTurnPass.setText(settings.turnPassword)
        binding.switchElderVideo.isChecked = settings.elderVideoEnabled

        binding.btnSave.setOnClickListener { save() }
    }

    private fun save() {
        val server = binding.inputServerUrl.text.toString().trim().trimEnd('/')
        if (server.isNotEmpty() && !server.startsWith("https://")) {
            Toast.makeText(this, R.string.settings_need_https, Toast.LENGTH_LONG).show()
            return
        }
        val code = binding.inputSecurityCode.text.toString().trim()
        if (code.isNotEmpty() && (code.length !in 4..8 || !code.all { it.isDigit() })) {
            Toast.makeText(this, R.string.err_security_code_format, Toast.LENGTH_LONG).show()
            return
        }

        settings.serverUrl = server
        settings.securityCode = code
        settings.myName = binding.inputMyName.text.toString().trim()
        settings.turnUrl = binding.inputTurnUrl.text.toString().trim()
        settings.turnUser = binding.inputTurnUser.text.toString().trim()
        settings.turnPassword = binding.inputTurnPass.text.toString()
        settings.elderVideoEnabled = binding.switchElderVideo.isChecked

        Toast.makeText(this, R.string.settings_saved, Toast.LENGTH_SHORT).show()
        finish()
    }
}
