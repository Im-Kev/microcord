package com.discord.rtcconnection.mediaengine

import com.discord.play_delivery.PlayAssetDeliveryNativeWrapper
import com.discord.rtcconnection.micOptions
import com.discord.rtcconnection.toMediaEngineVoiceConfig
import com.discord.stores.StoreMediaSettings
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MicProcessorTest {
    private val flat = MicOptions()

    @Test
    fun directStereoBufferChangesInPlaceAndPreservesJniLayout() {
        val input = ByteBuffer.allocateDirect(480 * 4).order(ByteOrder.nativeOrder())
        val frames = PcmFrames(48000, 2, input.capacity())
        repeat(480) {
            input.putShort(4 * it, 2000)
            input.putShort(4 * it + 2, -3000)
        }
        input.order(ByteOrder.BIG_ENDIAN)
        input.position(12)
        frames.process(input, flat)
        frames.process(input, MicOptions(MicSettings(gainDb = 6)))
        assertEquals(12, input.position())
        assertEquals(ByteOrder.BIG_ENDIAN, input.order())
        input.order(ByteOrder.nativeOrder())
        assertEquals(3991, input.getShort(479 * 4).toInt())
        assertEquals(-5986, input.getShort(479 * 4 + 2).toInt())
    }

    @Test
    fun closedGateHoldsThenFadesAndReopens() {
        val processor = MicProcessor(48000)
        val options = MicOptions(MicSettings(gate = true, thresholdDb = -40, holdMs = 20, releaseMs = 30))
        fun frame(value: Short) = ShortArray(480) { value }.also { processor.process(it, it.size, options) }
        assertTrue(frame(70).all { it == 0.toShort() })
        assertEquals(2000, frame(2000).last().toInt())
        repeat(2) { assertEquals(70, frame(70).last().toInt()) }
        assertTrue(frame(70).last().toInt() in 1..69)
        assertFalse(processor.open)
        repeat(3) { frame(70) }
        assertEquals(0, frame(70).last().toInt())
        assertEquals(2000, frame(2000).last().toInt())
    }

    @Test
    fun flatIsTransparentAndExcessGainNeverWraps() {
        val processor = MicProcessor(48000)
        val samples = ShortArray(480) { (it * 100 - 24000).toShort() }
        val original = samples.copyOf()
        processor.process(samples, samples.size, flat)
        assertArrayEquals(original, samples)
        processor.process(samples, samples.size, MicOptions(MicSettings(gainDb = 24)))
        assertTrue(processor.limited)
        assertTrue(samples.last() > 30000)
        assertTrue(samples[120] < -30000)
        assertTrue(samples.all { abs(it.toInt()) < 32768 })
    }

    private fun amplitude(hz: Int, settings: MicOptions, peak: Int = 2000): Double {
        val processor = MicProcessor(48000)
        val block = ShortArray(480)
        // Preserve phase across 10 ms buffers. Resetting it would turn 30 Hz into a 100 Hz buzz.
        var power = 0.0
        repeat(200) { frame ->
            for (i in block.indices) {
                val t = (frame * block.size + i) / 48000.0
                block[i] = (peak * sin(2 * PI * hz * t)).toInt().toShort()
            }
            processor.process(block, block.size, settings)
            if (frame >= 100) power += block.sumOf { it.toDouble() * it }
        }
        return sqrt(power / 48000)
    }

    @Test
    fun clearPresetCutsRumbleAndMudButBoostsSpeechPresence() {
        val clear = MicOptions(MicSettings.CLEAR)
        assertTrue(amplitude(30, clear) < amplitude(30, flat) * 0.2)
        assertTrue(amplitude(320, clear) < amplitude(320, flat) * 0.8)
        assertTrue(amplitude(3400, clear) > amplitude(3400, flat) * 1.45)
    }

    @Test
    fun standardSuppressionReducesSteadyNoiseAndAutoLevelRaisesQuietSpeech() {
        val noise = amplitude(1000, flat, 100)
        val mild = amplitude(1000, MicOptions(MicSettings(reductionDb = 6), suppress = true), 100)
        val strong = amplitude(1000, MicOptions(MicSettings(reductionDb = 24), suppress = true), 100)
        assertTrue(mild < noise * 0.6)
        assertTrue(strong < mild * 0.25)
        assertTrue(amplitude(1000, MicOptions(autoLevel = true)) > amplitude(1000, flat) * 2)
    }

    @Test
    fun krispAndLocalSuppressionAreExclusiveAndMuteStillReachesDiscord() {
        val old = PlayAssetDeliveryNativeWrapper.getKrispAssetPackLocation()
        val config = StoreMediaSettings.VoiceConfiguration(isSelfDeafened = true)
        try {
            PlayAssetDeliveryNativeWrapper.setKrispAssetPackLocation("")
            assertTrue(config.micOptions().suppress)
            assertFalse(config.toMediaEngineVoiceConfig().noiseCancellation)
            PlayAssetDeliveryNativeWrapper.setKrispAssetPackLocation("test")
            assertFalse(config.micOptions().suppress)
            val native = config.toMediaEngineVoiceConfig()
            assertTrue(native.noiseCancellation)
            assertTrue(native.isSelfMuted)
            assertFalse(native.automaticGainControl)
            assertFalse(native.noiseSuppression)
            val standard = config.copy(noiseProcessing = StoreMediaSettings.NoiseProcessing.Suppression)
            assertTrue(standard.micOptions().suppress)
            assertFalse(standard.toMediaEngineVoiceConfig().noiseCancellation)
            assertFalse(config.copy(noiseProcessing = StoreMediaSettings.NoiseProcessing.None).micOptions().suppress)
        } finally {
            PlayAssetDeliveryNativeWrapper.setKrispAssetPackLocation(old)
        }
    }
}
