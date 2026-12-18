package com.discord.utilities.voice

import com.discord.rtcconnection.mediaengine.MediaEngineLegacy
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class MicTestLoopbackTest {

    @Test
    fun `gain scales and clips samples in place`() {
        val buffer = shortArrayOf(1000, -1000, 30000, -30000, 7)
        MicTestLoopback.applyGain(buffer, count = 4, gain = 2f)
        assertArrayEquals(shortArrayOf(2000, -2000, Short.MAX_VALUE, Short.MIN_VALUE, 7), buffer)
    }

    @Test
    fun `level is rms dbfs clamped to the engine range`() {
        val fullScale = shortArrayOf(Short.MIN_VALUE, Short.MIN_VALUE)
        assertEquals(0f, MicTestLoopback.levelDbfs(MicTestLoopback.applyGain(fullScale, 2, 1f), 2), 0.01f)

        val half = shortArrayOf(16384, -16384)
        assertEquals(-6.02f, MicTestLoopback.levelDbfs(MicTestLoopback.applyGain(half, 2, 1f), 2), 0.01f)

        assertEquals(MicTestLoopback.SILENCE_DBFS, MicTestLoopback.levelDbfs(0.0, 480), 0f)
        assertEquals(MicTestLoopback.SILENCE_DBFS, MicTestLoopback.levelDbfs(1.0, 0), 0f)
    }

    @Test
    fun `input volume percent maps to linear engine gain`() {
        assertEquals(1f, MediaEngineLegacy.inputVolumeScale(100), 0f)
        assertEquals(0f, MediaEngineLegacy.inputVolumeScale(-5), 0f)
        assertEquals(2f, MediaEngineLegacy.inputVolumeScale(250), 0f)
        assertEquals(0.5f, MediaEngineLegacy.inputVolumeScale(50), 0f)
    }
}
