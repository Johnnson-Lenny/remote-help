package com.remotehelp.app.ui

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.remotehelp.app.R
import com.remotehelp.app.crypto.ConnCodeGen
import com.remotehelp.app.data.Settings
import com.remotehelp.app.databinding.ActivityElderMainBinding
import com.remotehelp.app.net.SignalingClient
import com.remotehelp.app.net.SignalingException
import com.remotehelp.app.session.ElderSessionService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 老人端主页：超大按钮"发起求助"。
 *
 * 前提（首次使用时由子女协助完成）：扫配对码、开启悬浮窗权限、
 * 开启无障碍服务。三者状态在本页顶部一目了然。
 */
class ElderMainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityElderMainBinding
    private lateinit var settings: Settings

    private var pendingCode: String? = null
    private var pendingToken: String? = null

    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        result.contents?.let { applyPairing(it) }
    }

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            val code = pendingCode
            val token = pendingToken
            if (result.resultCode == Activity.RESULT_OK && data != null && code != null && token != null) {
                ElderSessionService.start(this, code, token, result.resultCode, data)
                startActivity(Intent(this, ElderCodeActivity::class.java))
                finish()
            } else {
                // 用户取消投屏授权：释放已创建的房间
                pendingCode = null
                pendingToken = null
                Toast.makeText(this, R.string.toast_cancelled, Toast.LENGTH_SHORT).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityElderMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        settings = Settings.get(this)

        if (ElderSessionService.isRunning()) {
            startActivity(Intent(this, ElderSessionActivity::class.java))
            finish()
            return
        }

        binding.btnScan.setOnClickListener { scanLauncher.launch(scanOptions()) }
        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.btnHelp.setOnClickListener { onStartHelp() }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun refreshStatus() {
        val paired = settings.isPaired()
        binding.statusCard.visibility = if (paired) View.VISIBLE else View.GONE
        binding.unpairedCard.visibility = if (paired) View.GONE else View.VISIBLE
        if (paired) {
            binding.statusText.text = getString(R.string.elder_paired_with, settings.pairedName.ifBlank { getString(R.string.default_helper_name) })
        }
    }

    private fun scanOptions(): ScanOptions = ScanOptions().apply {
        setDesiredBarcodeFormats(ScanOptions.QR_CODE)
        setPrompt(getString(R.string.scan_prompt))
        setBeepEnabled(false)
        setOrientationLocked(true)
    }

    /** 扫到子女的配对码：保存服务器地址与安全码。 */
    private fun applyPairing(raw: String) {
        val info = Pairing.parsePayload(raw)
        if (info == null) {
            Toast.makeText(this, R.string.pair_invalid, Toast.LENGTH_LONG).show()
            return
        }
        settings.serverUrl = info.serverUrl
        settings.securityCode = info.securityCode
        settings.pairedName = info.name
        Toast.makeText(this, getString(R.string.pair_done, info.name), Toast.LENGTH_LONG).show()
        refreshStatus()
    }

    /** 点"发起求助"：依次确认配对/权限，创建房间，请求投屏授权。 */
    private fun onStartHelp() {
        if (!settings.isPaired()) {
            Toast.makeText(this, R.string.elder_need_pairing, Toast.LENGTH_LONG).show()
            return
        }
        if (Perms.needsOverlay(this)) {
            AlertDialog.Builder(this)
                .setTitle(R.string.dialog_overlay_title)
                .setMessage(R.string.dialog_overlay_message)
                .setPositiveButton(R.string.go_enable) { _, _ ->
                    startActivity(
                        Intent(
                            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName"),
                        ),
                    )
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return
        }
        if (!Perms.isAccessibilityEnabled(this)) {
            AlertDialog.Builder(this)
                .setTitle(R.string.dialog_accessibility_title)
                .setMessage(R.string.dialog_accessibility_message)
                .setPositiveButton(R.string.go_enable) { _, _ ->
                    startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                .setNeutralButton(R.string.view_only) { _, _ -> proceedToPermissions() }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return
        }
        proceedToPermissions()
    }

    private fun proceedToPermissions() {
        val wanted = mutableListOf<String>()
        if (Perms.needsPostNotifications(this)) wanted.add(android.Manifest.permission.POST_NOTIFICATIONS)
        if (!Perms.hasMic(this)) wanted.add(android.Manifest.permission.RECORD_AUDIO)
        if (settings.elderVideoEnabled && !Perms.hasCamera(this)) {
            wanted.add(android.Manifest.permission.CAMERA)
        }
        // 麦克风/摄像头是可选能力（拒绝后仍可纯屏幕协助），不阻塞主流程。
        if (wanted.isNotEmpty()) {
            requestPermissions(wanted.toTypedArray(), REQ_START_HELP)
        }
        createRoomAndRequestProjection()
    }

    private fun createRoomAndRequestProjection() {
        val serverUrl = settings.serverUrl
        if (serverUrl.isBlank()) {
            Toast.makeText(this, R.string.elder_need_pairing, Toast.LENGTH_LONG).show()
            return
        }
        binding.progress.visibility = View.VISIBLE
        binding.btnHelp.isEnabled = false
        lifecycleScope.launch {
            var ok = false
            for (attempt in 1..3) {
                val candidate = ConnCodeGen.next()
                try {
                    val token = withContext(Dispatchers.IO) {
                        SignalingClient(serverUrl).createRoom(candidate)
                    }
                    pendingCode = candidate
                    pendingToken = token
                    ok = true
                    break
                } catch (e: SignalingException) {
                    if (e.status != 409) break // 409=码撞车可换码重试；其余无意义
                } catch (e: Exception) {
                    break
                }
            }
            binding.progress.visibility = View.GONE
            binding.btnHelp.isEnabled = true
            if (!ok) {
                Toast.makeText(this@ElderMainActivity, R.string.err_network, Toast.LENGTH_LONG).show()
                return@launch
            }
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projectionLauncher.launch(manager.createScreenCaptureIntent())
        }
    }

    companion object {
        private const val REQ_START_HELP = 1001
    }
}
