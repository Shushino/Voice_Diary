package com.shushino.voicediary.data.manager

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.tanh

/** SE Record's gain presets and soft knee, applied to mono PCM before AAC encoding. */
internal object VoiceGain {
    val presets = listOf(-6, -3, 0, 3, 6, 9, 12)
    const val DEFAULT_DB = 6

    fun multiplier(db: Int): Float {
        require(db in presets)
        return 10.0.pow(db / 20.0).toFloat()
    }

    fun apply(samples: ShortArray, count: Int, gain: Float): Int {
        var peak = 0
        for (i in 0 until count) {
            val value = samples[i] * gain / 32768f
            val magnitude = abs(value)
            val limited = if (magnitude <= 0.8f) value else {
                val compressed = 0.8f + 0.199f * tanh((magnitude - 0.8f) / 0.199f)
                if (value < 0) -compressed else compressed
            }
            val pcm = (limited * 32768f).roundToInt().coerceIn(-32768, 32767)
            samples[i] = pcm.toShort()
            peak = maxOf(peak, abs(pcm))
        }
        return peak
    }
}
