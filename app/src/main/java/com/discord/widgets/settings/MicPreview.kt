package com.discord.widgets.settings

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.SystemClock
import com.discord.rtcconnection.mediaengine.MicCapture
import com.discord.rtcconnection.mediaengine.MicMeter
import com.discord.rtcconnection.mediaengine.MicOptions
import com.discord.rtcconnection.mediaengine.MicProcessor

/** A short, memory-only A/B loop. Release the microphone before opening the speaker. */
internal class MicPreview(private val manager: AudioManager, initial: MicOptions) {
    @Volatile var options = initial
    @Volatile var original = false
    @Volatile var secondsLeft = SECONDS
        private set
    @Volatile var finished = false
        private set
    @Volatile var failed = false
        private set
    @Volatile private var cancelled = false
    val meter = MicMeter()

    fun stop() { cancelled = true }

    fun start() {
        Thread({
            val clip = ShortArray(RATE * SECONDS)
            try {
                val source = record(clip)
                if (!cancelled) play(clip, source)
            } catch (_: RuntimeException) {
                failed = true
            } finally {
                clip.fill(0)
                finished = true
            }
        }, "MicPreview").start()
    }

    @SuppressLint("MissingPermission") // WidgetSettingsVoice requests permission before starting.
    private fun record(clip: ShortArray): Int {
        val mask = AudioFormat.CHANNEL_IN_MONO
        val size = AudioRecord.getMinBufferSize(RATE, mask, PCM)
        check(size > 0)
        val input = MicCapture.create(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, mask, PCM, size * 2, manager)
        try {
            val source = input.audioSource
            if (cancelled) return source
            input.startRecording()
            val processor = MicProcessor(RATE)
            val block = ShortArray(FRAME)
            var pos = 0
            while (!cancelled && pos < clip.size) {
                val count = input.read(clip, pos, minOf(FRAME, clip.size - pos))
                check(count > 0)
                clip.copyInto(block, 0, pos, pos + count)
                processor.process(block, count, options)
                meter.update(processor, source)
                pos += count
                secondsLeft = (clip.size - pos + RATE - 1) / RATE
            }
            return source
        } finally {
            input.release()
        }
    }

    private fun play(clip: ShortArray, source: Int) {
        val mask = AudioFormat.CHANNEL_OUT_MONO
        val size = AudioTrack.getMinBufferSize(RATE, mask, PCM)
        check(size > 0)
        val output = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setChannelMask(mask).setEncoding(PCM).build())
            .setBufferSizeInBytes(size).build()
        try {
            val block = ShortArray(FRAME)
            val processor = MicProcessor(RATE)
            val end = SystemClock.elapsedRealtime() + 60_000
            var pos = 0
            output.play()
            while (!cancelled && SystemClock.elapsedRealtime() < end) {
                clip.copyInto(block, 0, pos, pos + FRAME)
                processor.process(block, FRAME, options)
                meter.update(processor, source)
                if (original) clip.copyInto(block, 0, pos, pos + FRAME)
                var written = 0
                while (!cancelled && written < FRAME) {
                    val n = output.write(block, written, FRAME - written)
                    check(n > 0)
                    written += n
                }
                pos = (pos + FRAME) % clip.size
            }
        } finally {
            output.release()
        }
    }

    private companion object {
        const val RATE = 48000
        const val FRAME = RATE / 100
        const val SECONDS = 4
        const val PCM = AudioFormat.ENCODING_PCM_16BIT
    }
}
