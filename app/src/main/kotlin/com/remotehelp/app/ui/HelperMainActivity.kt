package com.remotehelp.app.ui

import android.content.Intent
import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import android.widget.ImageView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.remotehelp.app.R
import com.remotehelp.app.data.Settings
import com.remotehelp.app.databinding.ActivityHelperMainBinding

/**
 * 子女端主页：输入父母手机显示的 6 位连接码 + 家庭安全码 → 连接。
 * "配对二维码"按钮生成给父母扫的码（服务器地址 + 安全码 + 昵称）。
 */
class HelperMainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHelperMainBinding
    private lateinit var settings: Settings

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHelperMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        settings = Settings.get(this)

        binding.btnConnect.setOnClickListener { onConnect() }
        binding.btnQr.setOnClickListener { showPairingQr() }
        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        // 已配对时预填安全码，减少每次输入
        if (settings.securityCode.isNotEmpty()) {
            binding.inputSecurityCode.setText(settings.securityCode)
        }
    }

    private fun onConnect() {
        val code = binding.inputCode.text.toString().trim()
        val securityCode = binding.inputSecurityCode.text.toString().trim()

        if (code.length != 6 || !code.all { it.isDigit() }) {
            Toast.makeText(this, R.string.err_code_format, Toast.LENGTH_SHORT).show()
            return
        }
        if (securityCode.length !in 4..8 || !securityCode.all { it.isDigit() }) {
            Toast.makeText(this, R.string.err_security_code_format, Toast.LENGTH_SHORT).show()
            return
        }
        if (settings.serverUrl.isBlank()) {
            Toast.makeText(this, R.string.helper_need_server, Toast.LENGTH_LONG).show()
            return
        }

        // 记住安全码，下次免输
        settings.securityCode = securityCode

        Intent(this, HelperSessionActivity::class.java).apply {
            putExtra(HelperSessionActivity.EXTRA_CODE, code)
            putExtra(HelperSessionActivity.EXTRA_SECURITY_CODE, securityCode)
            startActivity(this)
        }
    }

    private fun showPairingQr() {
        if (!settings.isPaired()) {
            Toast.makeText(this, R.string.helper_need_server, Toast.LENGTH_LONG).show()
            return
        }
        val payload = Pairing.encodePayload(
            settings.serverUrl,
            settings.securityCode,
            settings.myName.ifBlank { getString(R.string.default_helper_name) },
        )
        val qrSize = (260 * resources.displayMetrics.density).toInt()
        val bitmap = Pairing.generateBitmap(payload, qrSize)

        val view = layoutInflater.inflate(R.layout.dialog_qr, null)
        view.findViewById<ImageView>(R.id.qr_image).setImageDrawable(BitmapDrawable(resources, bitmap))

        AlertDialog.Builder(this)
            .setTitle(R.string.pair_qr_title)
            .setView(view)
            .setMessage(getString(R.string.pair_qr_hint))
            .setPositiveButton(R.string.ok, null)
            .show()
    }
}
