package com.remotehelp.app.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.remotehelp.app.session.ElderAccessibilityService

/** 权限与系统设置检查的辅助函数。 */
object Perms {

    fun has(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    fun hasMic(context: Context): Boolean = has(context, Manifest.permission.RECORD_AUDIO)

    fun hasCamera(context: Context): Boolean = has(context, Manifest.permission.CAMERA)

    fun needsPostNotifications(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 33 && !has(context, Manifest.permission.POST_NOTIFICATIONS)

    fun needsOverlay(context: Context): Boolean = !Settings.canDrawOverlays(context)

    /** 老人端无障碍服务（触控注入所需）是否已启用。 */
    fun isAccessibilityEnabled(context: Context): Boolean {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        val target = ComponentName(context, ElderAccessibilityService::class.java).flattenToString()
        return enabled.split(':').any { it.equals(target, ignoreCase = true) }
    }
}
