package com.remotehelp.app.ui

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatWriter
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString

/**
 * 家庭配对二维码。
 *
 * 载荷：{"v":1,"u":"https://信令服务器","k":"安全码","n":"子女昵称"}
 * 由子女端生成，父母端扫码保存——安全码不经过服务器、不落库，
 * 只存在于两台手机上。请当面或视频时出示二维码，勿经聊天软件转发。
 */
object Pairing {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Serializable
    private data class PairPayload(
        val v: Int,
        val u: String,
        val k: String,
        val n: String = "",
    )

    data class PairInfo(val serverUrl: String, val securityCode: String, val name: String)

    fun encodePayload(serverUrl: String, securityCode: String, displayName: String): String =
        json.encodeToString(PairPayload(1, serverUrl, securityCode, displayName))

    /** 解析二维码内容；格式不符或字段非法返回 null。 */
    fun parsePayload(raw: String): PairInfo? {
        val payload = runCatching {
            json.decodeFromString(PairPayload.serializer(), raw.trim())
        }.getOrNull() ?: return null
        if (payload.v != 1) return null
        if (!payload.u.startsWith("https://")) return null
        val code = payload.k.trim()
        if (code.length !in 4..8 || !code.all { it.isDigit() }) return null
        return PairInfo(payload.u.trim().trimEnd('/'), code, payload.n.trim())
    }

    /** 生成二维码位图。 */
    fun generateBitmap(payload: String, sizePx: Int): Bitmap {
        val hints = mapOf(
            EncodeHintType.MARGIN to 1,
            EncodeHintType.CHARACTER_SET to "UTF-8",
        )
        val matrix: com.google.zxing.common.BitMatrix = MultiFormatWriter().encode(
            payload, BarcodeFormat.QR_CODE, sizePx, sizePx, hints,
        )
        val pixels = IntArray(sizePx * sizePx)
        for (y in 0 until sizePx) {
            for (x in 0 until sizePx) {
                pixels[y * sizePx + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(pixels, sizePx, sizePx, Bitmap.Config.RGB_565)
    }
}
