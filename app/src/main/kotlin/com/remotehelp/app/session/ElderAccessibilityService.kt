package com.remotehelp.app.session

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.remotehelp.app.protocol.ControlMsg
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
/**
 * 老人端无障碍服务：把子女端经 DataChannel 发来的触控事件还原为本机手势。
 *
 * 只声明了 canPerformGestures 与 canRetrieveWindowContent（见
 * res/xml/accessibility_service_config.xml），不订阅无障碍事件流，
 * 不朗读、不上报任何屏幕内容。屏幕共享的内容走 MediaProjection 视频，
 * 与本服务无关。
 *
 * 实现要点：子女端把触控归一化为 0..1 坐标流（down/move/up），这里映射
 * 回屏幕像素；滑动/长按以"撤销并按全路径重派"近似（80ms 节流），对点按、
 * 滑动、长按、拖拽均有效。已知的系统限制：部分应用的拖拽体验可能不如
 * 本机操作顺滑（无障碍手势 API 的固有限制，RustDesk/AnyDesk 同样如此）。
 */
class ElderAccessibilityService : AccessibilityService() {

    private class GestureState(
        val startMs: Long,
        val points: ArrayList<PointF>,
        var lastDispatchMs: Long,
    )

    private data class PointF(val x: Float, val y: Float)

    private var gesture: GestureState? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        scope.launch {
            ControlBus.events.collect { handle(it) }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onInterrupt() {}

    /** 本服务不订阅无障碍事件（配置里未声明任何事件类型），空实现。 */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    private fun handle(msg: ControlMsg) {
        when (msg) {
            is ControlMsg.Pointer -> onPointer(msg)
            is ControlMsg.Key -> onKey(msg.key)
            is ControlMsg.Text -> injectText(msg.text)
            else -> {}
        }
    }

    // ---- 屏幕尺寸 ----

    private fun screenW(): Int {
        return try {
            if (Build.VERSION.SDK_INT >= 30) {
                getSystemService(android.view.WindowManager::class.java)
                    .maximumWindowMetrics.bounds.width()
            } else {
                resources.displayMetrics.widthPixels
            }
        } catch (e: Exception) {
            resources.displayMetrics.widthPixels
        }
    }

    private fun screenH(): Int {
        return try {
            if (Build.VERSION.SDK_INT >= 30) {
                getSystemService(android.view.WindowManager::class.java)
                    .maximumWindowMetrics.bounds.height()
            } else {
                resources.displayMetrics.heightPixels
            }
        } catch (e: Exception) {
            resources.displayMetrics.heightPixels
        }
    }

    // ---- 触控注入 ----

    private fun onPointer(msg: ControlMsg.Pointer) {
        val px = (msg.x.coerceIn(0f, 1f) * screenW())
        val py = (msg.y.coerceIn(0f, 1f) * screenH())
        val now = SystemClock.elapsedRealtime()

        when (msg.phase) {
            ControlMsg.POINTER_DOWN -> {
                gesture = GestureState(now, arrayListOf(PointF(px, py)), 0)
            }

            ControlMsg.POINTER_MOVE -> {
                val g = gesture ?: return
                g.points.add(PointF(px, py))
                val elapsed = now - g.startMs
                if (elapsed - g.lastDispatchMs >= REDISPATCH_INTERVAL_MS) {
                    g.lastDispatchMs = elapsed
                    dispatch(g.points, elapsed + REDISPATCH_PAD_MS)
                }
            }

            ControlMsg.POINTER_UP -> {
                val g = gesture
                gesture = null
                g ?: return
                g.points.add(PointF(px, py))
                dispatch(g.points, maxOf(TAP_MIN_MS, now - g.startMs + 30))
            }
        }
    }

    /** 以全路径派发手势；新的 dispatchGesture 自动撤销上一个进行中的手势。 */
    private fun dispatch(points: List<PointF>, durationMs: Long) {
        if (points.isEmpty() || durationMs <= 0) return
        val path = Path()
        path.moveTo(points[0].x, points[0].y)
        for (i in 1 until points.size) {
            path.lineTo(points[i].x, points[i].y)
        }
        // 超出系统手势范围保护（触点必须落在屏幕内）
        val bounds = screenBounds()
        val clamped = points.all { bounds.contains(it.x, it.y) }
        if (!clamped) return

        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val description = GestureDescription.Builder().addStroke(stroke).build()
        runCatching { dispatchGesture(description, null, null) }
    }

    private fun screenBounds(): RectF {
        return RectF(0f, 0f, screenW().toFloat(), screenH().toFloat())
    }

    // ---- 文本与系统导航 ----

    private fun onKey(key: String) {
        when (key) {
            ControlMsg.KEY_BACK -> performGlobalAction(GLOBAL_ACTION_BACK)
            ControlMsg.KEY_HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
            ControlMsg.KEY_RECENTS -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        }
    }

    /** 向当前聚焦的输入框写入文本（ACTION_SET_TEXT，绕过输入法）。 */
    private fun injectText(text: String) {
        val node = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return
        if (!node.isEditable) return
        val args = Bundle()
        args.putCharSequence(
            AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
            text,
        )
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    companion object {
        const val REDISPATCH_INTERVAL_MS = 80L
        const val REDISPATCH_PAD_MS = 200L
        const val TAP_MIN_MS = 60L
    }
}
