package com.discord.rtcconnection.mediaengine

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder.AudioSource
import android.os.Build
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Static entry points called from the app's WebRTC AAR (PrepareVoiceRuntime). */
object MicCapture {
    @Volatile internal var options = MicOptions()
    private val streams = ThreadLocal<Stream>()

    /** Written only by the capture thread. No PCM is retained for the settings meter. */
    internal val meter = MicMeter()

    @JvmStatic
    @SuppressLint("MissingPermission") // Both callers own the microphone permission check.
    fun create(defaultSource: Int, rate: Int, mask: Int, encoding: Int, size: Int, manager: AudioManager): AudioRecord {
        val format = AudioFormat.Builder().setEncoding(encoding).setSampleRate(rate).setChannelMask(mask).build()
        fun build(source: Int) = AudioRecord.Builder().setAudioSource(source)
            .setAudioFormat(format).setBufferSizeInBytes(size).build()

        // Some phones advertise raw input but reject the current route or sample rate.
        val raw = Build.VERSION.SDK_INT >= 24 &&
            manager.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        val sources = if (raw) intArrayOf(AudioSource.UNPROCESSED, AudioSource.VOICE_RECOGNITION)
            else intArrayOf(AudioSource.VOICE_RECOGNITION)
        for (source in sources) {
            val input = try {
                build(source)
            } catch (_: IllegalArgumentException) {
                continue
            } catch (_: UnsupportedOperationException) {
                continue
            }
            if (input.state == AudioRecord.STATE_INITIALIZED) return input
            input.release()
        }
        return build(defaultSource)
    }

    @JvmStatic
    fun read(input: AudioRecord, buffer: ByteBuffer, size: Int): Int {
        val bytes = input.read(buffer, size)
        if (bytes != size || bytes <= 0) return bytes
        var stream = streams.get()
        if (stream == null || stream.input !== input) {
            if (input.audioFormat != AudioFormat.ENCODING_PCM_16BIT || input.channelCount !in 1..2) return bytes
            stream = Stream(input, PcmFrames(input.sampleRate, input.channelCount, size))
            streams.set(stream)
        }
        val processor = stream.frames.process(buffer, options)
        meter.update(processor, stream.source)
        return bytes
    }

    private class Stream(val input: AudioRecord, val frames: PcmFrames) {
        val source = input.audioSource
    }
}

/** One direct, native-order buffer owned by WebRTC. Absolute I/O preserves its JNI position. */
internal class PcmFrames(rate: Int, private val channels: Int, size: Int) {
    private val processors = Array(channels) { MicProcessor(rate) }
    private val frame = ShortArray(size / (2 * channels))

    fun process(buffer: ByteBuffer, settings: MicOptions): MicProcessor {
        val order = buffer.order()
        buffer.order(ByteOrder.nativeOrder())
        for (ch in processors.indices) {
            for (i in frame.indices) frame[i] = buffer.getShort(2 * (i * channels + ch))
            processors[ch].process(frame, frame.size, settings)
            for (i in frame.indices) buffer.putShort(2 * (i * channels + ch), frame[i])
        }
        buffer.order(order)
        return processors[0]
    }
}

internal class MicMeter {
    var input = -100
    var output = -100
    var open = false
    var source = 0
    var lastPeak = 0L
    @Volatile var updated = 0L

    fun update(processor: MicProcessor, audioSource: Int) {
        val now = System.nanoTime()
        input = processor.inputDb
        output = processor.outputDb
        open = processor.open
        source = audioSource
        if (processor.limited) lastPeak = now
        updated = now
    }
}
