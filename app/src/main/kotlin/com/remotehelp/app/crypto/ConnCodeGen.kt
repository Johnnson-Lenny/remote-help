package com.remotehelp.app.crypto

import java.security.SecureRandom

/**
 * 连接码生成：用密码学安全随机源生成 6 位数字（含前导零）。
 *
 * 连接码只标识"本次求助"在信令服务器上的房间，安全由安全码的
 * HMAC 认证保证（见 SignalCrypto）。有效期 10 分钟、一次性使用。
 */
object ConnCodeGen {

    private val random = SecureRandom()

    /** 生成 6 位数字连接码，格式如 "042917"。 */
    fun next(): String = "%06d".format(random.nextInt(1_000_000))
}
