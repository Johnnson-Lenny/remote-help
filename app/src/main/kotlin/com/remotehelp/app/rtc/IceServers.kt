package com.remotehelp.app.rtc

import com.remotehelp.app.data.Settings
import org.webrtc.PeerConnection

/**
 * ICE 服务器配置：默认公共 STUN + 可选自建 TURN（家庭部署建议自建，
 * 见 docs/DEPLOY.md）。同一局域网时 host 候选直连即可，不依赖 STUN。
 */
object IceServers {

    private val DEFAULT_STUN = listOf(
        "stun:stun.l.google.com:19302",
        "stun:stun1.l.google.com:19302",
    )

    fun from(settings: Settings): List<PeerConnection.IceServer> {
        val servers = DEFAULT_STUN.map {
            PeerConnection.IceServer.builder(it).createIceServer()
        }.toMutableList()

        if (settings.turnUrl.isNotBlank()) {
            val builder = PeerConnection.IceServer.builder(settings.turnUrl)
            if (settings.turnUser.isNotBlank()) builder.setUsername(settings.turnUser)
            if (settings.turnPassword.isNotEmpty()) builder.setPassword(settings.turnPassword)
            servers += builder.createIceServer()
        }
        return servers
    }
}
