package com.remotehelp.app

import com.remotehelp.app.crypto.ConnCodeGen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnCodeGenTest {

    @Test
    fun `code is always 6 digits`() {
        repeat(500) {
            val code = ConnCodeGen.next()
            assertEquals(6, code.length)
            assertTrue(code.all { it.isDigit() })
        }
    }

    @Test
    fun `code has enough entropy across samples`() {
        // 500 次采样应产出远多于 1 个不同值（粗验证随机性非退化）
        val distinct = (1..500).map { ConnCodeGen.next() }.toSet()
        assertTrue(distinct.size > 100)
    }
}
