package com.remotehelp.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context

/**
 * 应用入口：创建通知渠道。
 *
 * remote-help 是一个面向老年人的远程协助应用：子女在得到父母手机上
 * 显示的"连接码"和双方预先共享的"安全码"后，才能远程查看与协助操作
 * 父母的手机屏幕，同时进行语音/视频通话。详见 docs/SECURITY.md。
 */
class App : Application() {

    override fun onCreate() {
        super.onCreate()
        createChannels()
    }

    private fun createChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val session = NotificationChannel(
            CHANNEL_SESSION,
            getString(R.string.channel_session),
            NotificationManager.IMPORTANCE_LOW, // 不响铃，但常驻可见
        ).apply {
            description = getString(R.string.channel_session_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(session)
    }

    companion object {
        const val CHANNEL_SESSION = "help_session"
        const val NOTIFICATION_ID = 42
    }
}
