package com.shushino.voicediary.data.manager

import org.junit.Assert.*
import org.junit.Test

class VoiceGainTest {
    @Test fun silenceAndUnityArePreservedBelowKnee() {
        val input = shortArrayOf(0, -22000, 12000, 500)
        val original = input.copyOf()
        assertEquals(22000, VoiceGain.apply(input, input.size, VoiceGain.multiplier(0)))
        assertArrayEquals(original, input)
    }

    @Test fun gainRaisesQuietSpeechButDoesNotClipOrWrap() {
        val samples = shortArrayOf(-32768, -6000, 0, 6000, 32767, 42)
        val peak = VoiceGain.apply(samples, 5, VoiceGain.multiplier(6))
        assertTrue(peak in 32000..32766)
        assertEquals(-peak, samples.first().toInt())
        assertEquals(peak, samples[4].toInt())
        assertEquals(11972, samples[3].toInt())
        assertEquals(42, samples.last().toInt())
        assertTrue(samples.take(5).zipWithNext().all { (a,b) -> a < b })
    }
}
