package com.discord.rtcconnection.mediaengine

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Device preferences. The gate threshold is measured before gain, independently of Discord VAD. */
data class MicSettings(
    val gainDb: Int = 0,
    val lowCutHz: Int = 0,
    val warmthDb: Int = 0,
    val presenceDb: Int = 0,
    val gate: Boolean = false,
    val thresholdDb: Int = -50,
    val holdMs: Int = 150,
    val releaseMs: Int = 120,
    val reductionDb: Int = 12,
) {
    companion object {
        val CLEAR = MicSettings(lowCutHz = 85, warmthDb = -3, presenceDb = 4, reductionDb = 8)
    }
}

data class MicOptions(
    val mic: MicSettings = MicSettings(),
    val suppress: Boolean = false,
    val autoLevel: Boolean = false,
)

/** One instance per capture channel. Reuse all scratch space across WebRTC's 10 ms PCM16 blocks. */
internal class MicProcessor(private val rate: Int) {
    private var options: MicOptions? = null
    private val cut = Biquad()
    private val warmth = Biquad()
    private val presence = Biquad()
    private val noise = NoiseReducer(rate)
    private var block = DoubleArray(rate / 100)
    private var gain = 1.0
    private var level = 1.0
    private var gateGain = 0.0
    private var remaining = 0
    var inputDb = -100
        private set
    var outputDb = -100
        private set
    var open = false
        private set
    var limited = false
        private set

    fun process(samples: ShortArray, count: Int, settings: MicOptions) {
        if (count == 0) return
        val mic = settings.mic
        if (settings != options) {
            cut.configure(rate, mic.lowCutHz, 0, highPass = true)
            warmth.configure(rate, 320, mic.warmthDb)
            presence.configure(rate, min(3400, rate * 2 / 5), mic.presenceDb)
            if (options == null) gain = amplitude(mic.gainDb)
            if (options?.suppress != settings.suppress) noise.reset()
            options = settings
        }

        if (count > block.size) block = DoubleArray(count)
        var power = 0.0
        for (i in 0 until count) {
            val x = cut.filter(samples[i] / 32768.0)
            power += x * x
            block[i] = presence.filter(warmth.filter(x))
        }
        val rms = sqrt(power / count)
        inputDb = db(rms)
        if (settings.suppress && mic.reductionDb > 0) noise.reduce(block, count, mic.reductionDb)

        // Hysteresis, hold and a ramp avoid chatter and clicks at word boundaries.
        if (!mic.gate) {
            open = true
            remaining = 0
            gateGain = 1.0
        } else if (rms >= amplitude(mic.thresholdDb - if (open) 3 else 0)) {
            remaining = rate * mic.holdMs / 1000
            open = true
        } else {
            open = remaining > 0
            remaining = (remaining - count).coerceAtLeast(0)
        }
        val gateStep = 1000.0 / (rate * if (open) 3 else mic.releaseMs)
        // Only follow speech. Limit upward gain so pauses don't bring up the room noise.
        val target = when {
            !settings.autoLevel -> 1.0
            !open || inputDb < -48 -> level
            else -> (0.126 / rms).coerceIn(0.25, 3.0)
        }
        level = if (!settings.autoLevel) 1.0 else level + (target - level) * if (target < level) 0.25 else 0.025
        val nextGain = amplitude(mic.gainDb) * level
        val gainStep = (nextGain - gain) / count
        power = 0.0
        limited = false
        for (i in 0 until count) {
            gateGain = if (open) min(1.0, gateGain + gateStep) else max(0.0, gateGain - gateStep)
            gain += gainStep
            val x = block[i] * gain * gateGain
            // Soft knee only at the top of the range. Never wrap an overdriven sample.
            val excess = abs(x) - 0.9
            val y = if (excess <= 0) x else {
                limited = true
                Math.copySign(0.9 + 0.099 * excess / (0.099 + excess), x)
            }
            samples[i] = (y * 32768).roundToInt().toShort()
            power += y * y
        }
        gain = nextGain
        outputDb = db(sqrt(power / count))
    }

    private fun db(rms: Double) = (20 * log10(rms.coerceAtLeast(0.00001))).roundToInt()
    private fun amplitude(db: Int) = 10.0.pow(db / 20.0)
}

/** RBJ high-pass (Butterworth) or broad peaking EQ. */
private class Biquad {
    private var b0 = 1.0
    private var b1 = 0.0
    private var b2 = 0.0
    private var a1 = 0.0
    private var a2 = 0.0
    private var z1 = 0.0
    private var z2 = 0.0
    private var previousHz = -1
    private var previousDb = 0

    fun configure(rate: Int, hz: Int, db: Int, highPass: Boolean = false) {
        if (hz == previousHz && db == previousDb) return
        previousHz = hz
        previousDb = db
        z1 = 0.0
        z2 = 0.0
        val angle = 2 * PI * hz / rate
        val c = cos(angle)
        val a = 10.0.pow(db / 40.0)
        val alpha = sin(angle) / if (highPass) sqrt(2.0) else 1.6
        val norm = 1 + alpha / a
        a1 = -2 * c / norm
        a2 = (1 - alpha / a) / norm
        b0 = (if (highPass) (1 + c) / 2 else 1 + alpha * a) / norm
        b1 = if (highPass) -(1 + c) / norm else a1
        b2 = if (highPass) b0 else (1 - alpha * a) / norm
    }

    fun filter(x: Double): Double {
        if (previousHz == 0 || (b0 == 1.0 && b1 == a1 && b2 == a2)) return x
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b2 * x - a2 * y
        return y
    }
}

/** Complementary bands sum back to the input at unity. Track a slow noise floor per band,
 * attenuating steady sounds while quickly opening for speech transients. No FFT lookahead. */
private class NoiseReducer(rate: Int) {
    private val split = intArrayOf(180, 550, 1500, 4000).map { 1 - exp(-2 * PI * it / rate) }.toDoubleArray()
    private val low = DoubleArray(split.size)
    private val floor = DoubleArray(split.size + 1)
    private val gain = DoubleArray(floor.size)
    private var scratch = DoubleArray(rate / 100)
    private var first = true

    fun reset() {
        first = true
        gain.fill(1.0)
        low.fill(0.0)
    }

    fun reduce(block: DoubleArray, count: Int, depth: Int) {
        if (count > scratch.size) scratch = DoubleArray(count)
        val minimum = 10.0.pow(-depth / 20.0)
        // Split the residual in place, from low to high. Accumulate the cleaned bands separately.
        scratch.fill(0.0, 0, count)
        for (band in floor.indices) {
            var power = 0.0
            var state = if (band < split.size) low[band] else 0.0
            val start = state
            val k = if (band < split.size) split[band] else 1.0
            for (i in 0 until count) {
                state += k * (block[i] - state)
                power += state * state
            }
            val rms = sqrt(power / count)
            val old = floor[band]
            floor[band] = when {
                first -> min(0.003, rms)
                rms < old -> old + 0.3 * (rms - old)
                else -> min(0.012, old + 0.025 * min(rms - old, old + 0.0001))
            }
            val ratio = rms / max(0.000001, floor[band])
            val target = minimum + (1 - minimum) * ((ratio - 1.2) / 2.8).coerceIn(0.0, 1.0)
            var weight = gain[band]
            val step = (target - weight) * (if (target > weight) 1.0 else 0.15) / count
            state = start
            for (i in 0 until count) {
                state += k * (block[i] - state)
                block[i] -= state
                weight += step
                scratch[i] += state * weight
            }
            if (band < split.size) low[band] = state
            gain[band] = weight
        }
        first = false
        scratch.copyInto(block, endIndex = count)
    }
}
