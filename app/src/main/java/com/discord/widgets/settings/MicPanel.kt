package com.discord.widgets.settings

import android.content.Context
import android.media.AudioManager
import android.media.MediaRecorder.AudioSource
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.SeekBar
import androidx.core.view.isVisible
import com.discord.R
import com.discord.databinding.MicControlsBinding
import com.discord.databinding.MicSliderBinding
import com.discord.databinding.WidgetSettingsVoiceBinding
import com.discord.rtcconnection.mediaengine.MicCapture
import com.discord.rtcconnection.mediaengine.MicSettings
import com.discord.rtcconnection.micOptions
import com.discord.stores.StoreMediaSettings
import com.discord.stores.StoreStream
import com.discord.stores.StoreVoiceChannelSelected
import com.discord.utilities.accessibility.AccessibilityUtils

internal class MicPanel(
    private val voice: WidgetSettingsVoiceBinding,
    requestPermission: (() -> Unit) -> Unit,
) {
    private val context = voice.root.context
    private val store = StoreStream.getMediaSettings()
    private val channels = StoreStream.getVoiceChannelSelected()
    private val parent = voice.settingsVoiceInputHeader.parent as ViewGroup
    private val ui = MicControlsBinding.inflate(LayoutInflater.from(context), parent, false)
    private var preview: MicPreview? = null
    private var inCall = false
    private var active = false
    private var error = false
    private var gateEnabled = false
    private val refresh = Runnable { render() }

    init {
        parent.addView(ui.root, parent.indexOfChild(voice.settingsVoiceInputHeader) + 1)
        // Group the existing store-backed processing choices with the sliders they affect.
        // Keep them in the original scroll container so deep links can still target them.
        val controls = listOf(
            voice.settingsVoiceProcessingHeader, voice.settingsVoiceGainControlToggle,
            voice.settingsVoiceEchoCancellationToggle, voice.settingsVoiceNoiseHeader,
            voice.settingsVoiceNoiseKrisp, voice.settingsVoiceNoiseStandard, voice.settingsVoiceNoiseNone,
            voice.settingsVoiceNoiseSuppressionToggle, ui.reduction.root,
            voice.settingsVoiceKrispFooter, voice.settingsVoiceKrispInfo,
        )
        val index = parent.indexOfChild(ui.root) + 1
        controls.forEachIndexed { offset, row ->
            (row.parent as ViewGroup).removeView(row)
            parent.addView(row, index + offset)
        }
        AccessibilityUtils.setViewIsHeading(ui.tone)
        ui.record.setOnClickListener {
            if (preview != null) {
                stop()
            } else {
                requestPermission {
                    if (active && preview == null && channels.getSelectedVoiceChannelId() ==
                        StoreVoiceChannelSelected.VOICE_CHANNEL_ID_NONE) {
                        val manager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                        error = false
                        preview = MicPreview(manager, store.getVoiceConfigurationBlocking().micOptions()).also { it.start() }
                        render()
                    }
                }
            }
        }
        ui.original.setOnCheckedListener { value -> preview?.original = value }
        ui.clear.setOnClickListener { store.applyMicPreset(clear = true) }
        ui.flat.setOnClickListener { store.applyMicPreset(clear = false) }
        ui.gate.setOnCheckedListener { enabled -> store.adjustMic { it.copy(gate = enabled) } }
    }

    fun bind(config: StoreMediaSettings.VoiceConfiguration) = with(ui) {
        val options = config.micOptions()
        preview?.options = options
        val m = config.mic
        gateEnabled = m.gate
        gate.setChecked(m.gate, false)
        timing.isVisible = m.gate
        gain.bind(R.string.mic_gain, m.gainDb, -24..24, "dB") { copy(gainDb = it) }
        cut.bind(R.string.mic_cut, m.lowCutHz, 0..200 step 5, "Hz") { copy(lowCutHz = it) }
        warmth.bind(R.string.mic_warmth, m.warmthDb, -12..12, "dB") { copy(warmthDb = it) }
        presence.bind(R.string.mic_presence, m.presenceDb, -12..12, "dB") { copy(presenceDb = it) }
        threshold.bind(R.string.mic_threshold, m.thresholdDb, -80..-10, "dBFS") { copy(thresholdDb = it) }
        hold.bind(R.string.mic_hold, m.holdMs, 0..600 step 10, "ms") { copy(holdMs = it) }
        release.bind(R.string.mic_release, m.releaseMs, 20..600 step 10, "ms") { copy(releaseMs = it) }
        reduction.root.isVisible = options.suppress
        reduction.bind(R.string.mic_reduction, m.reductionDb, 0..30, "dB") { copy(reductionDb = it) }
    }

    private fun MicSliderBinding.bind(
        title: Int, value: Int, range: IntProgression, unit: String, change: MicSettings.(Int) -> MicSettings,
    ) {
        val name = context.getString(title)
        val text = context.getString(R.string.mic_value, name, value, unit)
        label.text = text
        slider.contentDescription = text
        slider.max = (range.last - range.first) / range.step
        if (!slider.isPressed) slider.progress = (value - range.first) / range.step
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) store.adjustMic { it.change(range.first + progress * range.step) }
            }
            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            override fun onStopTrackingTouch(bar: SeekBar) = Unit
        })
    }

    fun resume() {
        active = true
        selectChannel(channels.getSelectedVoiceChannelId())
    }

    fun selectChannel(id: Long) {
        inCall = id != StoreVoiceChannelSelected.VOICE_CHANNEL_ID_NONE
        if (inCall) stop() else render()
    }

    fun pause() {
        active = false
        stop()
    }

    private fun stop() {
        preview?.stop()
        preview = null
        ui.original.setChecked(false, false)
        render()
    }

    private fun render() {
        ui.root.removeCallbacks(refresh)
        if (!active) return
        val test = preview
        if (test?.finished == true) {
            error = test.failed
            stop()
            return
        }
        val seconds = test?.secondsLeft ?: 0
        val status = when {
            inCall -> context.getString(R.string.mic_in_call)
            error -> context.getString(R.string.mic_error)
            test == null -> context.getString(R.string.mic_ready)
            seconds > 0 -> context.getString(R.string.mic_recording, seconds)
            test.original -> context.getString(R.string.mic_original_playing)
            else -> context.getString(R.string.mic_playing)
        }
        if (ui.status.text != status) ui.status.text = status
        ui.record.isVisible = !inCall
        ui.scope.isVisible = !inCall
        ui.original.isVisible = test != null && seconds == 0
        val button = context.getString(if (test == null) R.string.mic_record else R.string.mic_stop)
        if (ui.record.text != button) ui.record.text = button

        val meter = test?.meter ?: MicCapture.meter
        val now = System.nanoTime()
        val receiving = meter.updated != 0L && now - meter.updated < 500_000_000L
        ui.levels.isVisible = inCall || test != null
        ui.meter.isVisible = ui.levels.isVisible && receiving
        if (ui.meter.isVisible) {
            val source = when (meter.source) {
                AudioSource.UNPROCESSED -> R.string.mic_raw
                AudioSource.VOICE_RECOGNITION -> R.string.mic_recognition
                else -> R.string.mic_device
            }
            val state = when {
                meter.lastPeak != 0L && now - meter.lastPeak < 600_000_000L -> context.getString(R.string.mic_limited)
                !gateEnabled -> ""
                meter.open -> context.getString(R.string.mic_open)
                else -> context.getString(R.string.mic_closed)
            }
            ui.meter.progress = 100 + meter.output
            ui.levels.text = context.getString(R.string.mic_meter, context.getString(source), meter.input, meter.output, state)
        } else {
            ui.levels.text = if (inCall) context.getString(R.string.mic_no_frames) else ""
        }
        voice.settingsVoiceSensitivityManual.secondaryProgress = if (ui.meter.isVisible) 100 + meter.output else 0
        if (inCall || test != null) ui.root.postDelayed(refresh, 100)
    }
}
