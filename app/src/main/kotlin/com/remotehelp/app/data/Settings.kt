package com.remotehelp.app.data

import android.content.Context
import android.content.SharedPreferences

/**
 * 本机设置（SharedPreferences，应用私有存储，allowBackup=false 不参与云备份）。
 *
 * 安全码 [securityCode] 是配对时双方共享的秘密，仅存在各自设备上；
 * 它从不通过网络明文传输，也不会被信令服务器学到——两台设备只用它
 * 派生密钥对信令做 HMAC 认证（见 crypto/SignalCrypto.kt）。
 */
class Settings private constructor(context: Context) {

    private val sp: SharedPreferences =
        context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** 自建信令服务器地址，如 https://help.example.com（来自配对二维码） */
    var serverUrl: String
        get() = sp.getString(KEY_SERVER, "")!!.trim().trimEnd('/')
        set(value) = sp.edit().putString(KEY_SERVER, value.trim().trimEnd('/')).apply()

    /** 家庭共享安全码（4–8 位数字） */
    var securityCode: String
        get() = sp.getString(KEY_SECURITY_CODE, "")!!
        set(value) = sp.edit().putString(KEY_SECURITY_CODE, value.trim()).apply()

    /** 配对时对端的昵称（老人端存的是子女昵称；子女端存的是老人昵称） */
    var pairedName: String
        get() = sp.getString(KEY_PAIRED_NAME, "")!!
        set(value) = sp.edit().putString(KEY_PAIRED_NAME, value.trim()).apply()

    /** 本机昵称（子女端发起连接时显示在父母手机上） */
    var myName: String
        get() = sp.getString(KEY_MY_NAME, "")!!
        set(value) = sp.edit().putString(KEY_MY_NAME, value.trim()).apply()

    /** 老人端：协助时同时开启摄像头（视频通话）。默认关闭，仅语音。 */
    var elderVideoEnabled: Boolean
        get() = sp.getBoolean(KEY_ELDER_VIDEO, false)
        set(value) = sp.edit().putBoolean(KEY_ELDER_VIDEO, value).apply()

    /** 可选的自建 TURN 中继（穿透严格 NAT 用），如 turn:turn.example.com:3478 */
    var turnUrl: String
        get() = sp.getString(KEY_TURN_URL, "")!!.trim()
        set(value) = sp.edit().putString(KEY_TURN_URL, value.trim()).apply()

    var turnUser: String
        get() = sp.getString(KEY_TURN_USER, "")!!.trim()
        set(value) = sp.edit().putString(KEY_TURN_USER, value.trim()).apply()

    var turnPassword: String
        get() = sp.getString(KEY_TURN_PASS, "")!!
        set(value) = sp.edit().putString(KEY_TURN_PASS, value).apply()

    /** 是否已完成配对（服务器与安全码就绪） */
    fun isPaired(): Boolean = serverUrl.isNotEmpty() && securityCode.isNotEmpty()

    /** 安全码是否是 4–8 位数字 */
    fun securityCodeValid(): Boolean = securityCode.length in 4..8 && securityCode.all { it.isDigit() }

    fun clearPairing() {
        sp.edit()
            .remove(KEY_SERVER)
            .remove(KEY_SECURITY_CODE)
            .remove(KEY_PAIRED_NAME)
            .apply()
    }

    companion object {
        private const val KEY_SERVER = "server_url"
        private const val KEY_SECURITY_CODE = "security_code"
        private const val KEY_PAIRED_NAME = "paired_name"
        private const val KEY_MY_NAME = "my_name"
        private const val KEY_ELDER_VIDEO = "elder_video"
        private const val KEY_TURN_URL = "turn_url"
        private const val KEY_TURN_USER = "turn_user"
        private const val KEY_TURN_PASS = "turn_password"

        fun get(context: Context): Settings = Settings(context.applicationContext)
    }
}
