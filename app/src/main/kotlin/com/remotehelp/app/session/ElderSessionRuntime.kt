package com.remotehelp.app.session

import com.remotehelp.app.rtc.RtcEngine
import kotlinx.coroutines.flow.MutableStateFlow
import org.webrtc.VideoTrack

/**
 * 老人端会话运行时状态（单例）。前台服务写入，UI 观察渲染。
 * v1 全局单会话，全局单例是刻意取舍（见 docs/ARCHITECTURE.md）。
 */
object ElderSessionRuntime {

    enum class Status { IDLE, WAITING, CONNECTING, CONNECTED, ENDED, FAILED }

    val status = MutableStateFlow(Status.IDLE)
    /** 当前连接码（WAITING/CONNECTING 期间非空） */
    val code = MutableStateFlow<String?>(null)
    /** 连接方（子女）昵称 */
    val helperName = MutableStateFlow("")
    /** 子女摄像头视频轨（UI 把 SurfaceViewRenderer 挂上去） */
    val helperCamTrack = MutableStateFlow<VideoTrack?>(null)
    /** 失败原因/结束原因（一次性展示，展示后置空） */
    val notice = MutableStateFlow<String?>(null)

    /** 当前会话的引擎（渲染器需要其 EGL 上下文）。会话结束置空。 */
    var engine: RtcEngine? = null

    fun reset() {
        status.value = Status.IDLE
        code.value = null
        helperName.value = ""
        helperCamTrack.value = null
        notice.value = null
        engine = null
    }
}
