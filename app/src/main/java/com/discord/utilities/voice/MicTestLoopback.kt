package com.discord.utilities.voice

import android.Manifest
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import androidx.annotation.RequiresPermission
import com.discord.app.AppLog
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Manticord addition: the "Mic Test" on voice settings, which plays the microphone straight back.
 *
 * `libdiscord.so` has a loopback of its own (`Discord::SetLoopback`) but exposes no JNI entry for
 * it, so the test runs on the platform's capture and playback instead. It applies Input Volume but
 * not the engine's noise suppression, Krisp or echo cancellation, and it uses the plain `MIC`
 * source so the phone's call processing cannot cancel the playback it is meant to let you hear.
 *
 * Playback is media audio: it follows Bluetooth earbuds or wired headphones when connected and the
 * loudspeaker otherwise, where it will feed back. [onLevel] reports dBFS (−100..0) on the worker
 * thread about every [LEVEL_INTERVAL_MS].
 */
class MicTestLoopback(private val onLevel: (Float) -> Unit) {

    @Volatile
    private var gain = 1f

    @Volatile
    private var running = false

    private var worker: Thread? = null

    val isRunning: Boolean
        get() = worker != null

    /** Linear gain applied to every sample; 1 is unchanged. Safe to call while running. */
    fun setGain(gain: Float) {
        this.gain = gain
    }

    /** Starts the loop; `false` when the device would not open a recorder or a player. */
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun start(): Boolean {
        if (worker != null) return true
        val minRecord = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, ENCODING)
        val minPlay = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, ENCODING)
        if (minRecord <= 0 || minPlay <= 0) return false

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                ENCODING,
                max(minRecord, FRAME_SAMPLES * BYTES_PER_SAMPLE * 4),
            )
        } catch (e: Exception) {
            AppLog.w(TAG, "Unable to open the microphone", e)
            return false
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }
        val track = try {
            buildTrack(minPlay)
        } catch (e: Exception) {
            AppLog.w(TAG, "Unable to open playback", e)
            record.release()
            return false
        }
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            record.release()
            track.release()
            return false
        }

        running = true
        worker = Thread({ loop(record, track) }, TAG).apply { start() }
        return true
    }

    /** Stops and releases the loop; waits briefly for the worker, whose reads block for 10 ms. */
    fun stop() {
        val current = worker ?: return
        running = false
        worker = null
        try {
            current.join(STOP_TIMEOUT_MS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun buildTrack(minPlay: Int): AudioTrack {
        val builder = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(ENCODING)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(minPlay)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }
        return builder.build()
    }

    private fun loop(record: AudioRecord, track: AudioTrack) {
        val buffer = ShortArray(FRAME_SAMPLES)
        var sumSquares = 0.0
        var samples = 0
        var lastReport = SystemClock.elapsedRealtime()
        try {
            record.startRecording()
            track.play()
            while (running) {
                val read = record.read(buffer, 0, buffer.size)
                if (read < 0) break
                if (read == 0) continue
                sumSquares += applyGain(buffer, read, gain)
                samples += read
                track.write(buffer, 0, read)

                val now = SystemClock.elapsedRealtime()
                if (now - lastReport >= LEVEL_INTERVAL_MS) {
                    onLevel(levelDbfs(sumSquares, samples))
                    sumSquares = 0.0
                    samples = 0
                    lastReport = now
                }
            }
        } catch (e: Exception) {
            AppLog.w(TAG, "Mic test stopped", e)
        } finally {
            running = false
            try {
                record.stop()
            } catch (_: IllegalStateException) {
            }
            try {
                track.stop()
            } catch (_: IllegalStateException) {
            }
            record.release()
            track.release()
            onLevel(SILENCE_DBFS)
        }
    }

    companion object {
        private const val TAG = "MicTestLoopback"
        private const val SAMPLE_RATE = 48_000
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        private const val BYTES_PER_SAMPLE = 2

        /** 10 ms per read keeps the capture side of the round trip short. */
        private const val FRAME_SAMPLES = SAMPLE_RATE / 100
        private const val LEVEL_INTERVAL_MS = 50L
        private const val STOP_TIMEOUT_MS = 500L
        private const val FULL_SCALE = 32_768.0
        const val SILENCE_DBFS = -100f

        /** Scales the first [count] samples in place, clipping at full scale; returns their sum of squares. */
        @JvmStatic
        internal fun applyGain(buffer: ShortArray, count: Int, gain: Float): Double {
            var sumSquares = 0.0
            for (i in 0 until count) {
                val sample = (buffer[i] * gain).roundToInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                buffer[i] = sample.toShort()
                sumSquares += sample.toDouble() * sample
            }
            return sumSquares
        }

        /** RMS level in dBFS, clamped to −100..0 like the engine's voice level. */
        @JvmStatic
        internal fun levelDbfs(sumSquares: Double, count: Int): Float {
            if (count <= 0 || sumSquares <= 0.0) return SILENCE_DBFS
            val meanSquare = sumSquares / count / (FULL_SCALE * FULL_SCALE)
            return (10.0 * log10(meanSquare)).toFloat().coerceIn(SILENCE_DBFS, 0f)
        }
    }
}
