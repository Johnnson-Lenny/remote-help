package com.remotehelp.app.ui

import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * 老人端语音播报：用耳朵代替眼睛，降低老人对文字提示的依赖。
 * 系统无 TTS 数据时静默降级。
 */
class ElderTts(context: Context) : TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = null
    private var ready = false

    init {
        tts = TextToSpeech(context, this)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.getDefault()
            ready = true
        }
    }

    fun speak(text: String) {
        if (!ready) return
        runCatching {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "rh-$text")
        }
    }

    fun release() {
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        ready = false
    }
}
