package com.discord.widgets.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.method.LinkMovementMethod
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import android.widget.SeekBar
import androidx.annotation.IdRes
import androidx.core.widget.NestedScrollView
import com.discord.R
import com.discord.databinding.WidgetSettingsVoiceBinding
import com.discord.databinding.WidgetSettingsVoiceInputModeBinding
import com.discord.app.AppBottomSheet
import com.discord.app.AppFragment
import com.discord.databinding.ViewSettingsVoiceBluetoothPhoneMicBinding
import com.discord.rtcconnection.mediaengine.MediaEngineConnection
import com.discord.rtcconnection.mediaengine.KrispAvailability
import com.discord.stores.StoreMediaSettings
import com.discord.stores.StoreStream
import com.discord.utilities.accessibility.AccessibilityUtils
import com.discord.utilities.analytics.AnalyticsTracker
import com.discord.utilities.cache.SharedPreferencesProvider
import com.discord.utilities.feature.ClientSettings
import com.discord.utilities.rx.ui
import com.discord.utilities.voice.DiscordOverlayService
import rx.functions.Action1
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * "Voice & Video" user settings.
 *
 * Reference: `com.discord.widgets.settings.WidgetSettingsVoice`. Everything on this screen writes
 * through `StoreMediaSettings`, which persists the whole [StoreMediaSettings.VoiceConfiguration] and
 * supplies both the local microphone processor and the call engine.
 *
 * The output-volume and sensitivity sliders are not linear in the stored value: volume is linear in
 * *perceived loudness* and is converted to amplitude on write, and sensitivity is stored in dBFS
 * (−100…0) and offset by 100 to fit a progress bar.
 *
 * The Krisp radio group and Advanced Voice Activity are shown only when
 * [KrispAvailability.isAvailable]; without them a lone suppression switch stands in, which is the
 * fallback the reference uses when the engine reports Krisp unsupported.
 */
class WidgetSettingsVoice : AppFragment(R.layout.widget_settings_voice) {

    private var bound: WidgetSettingsVoiceBinding? = null
    private val binding get() = checkNotNull(bound)
    private var panel: MicPanel? = null
    private var pendingPreview: (() -> Unit)? = null

    override fun onViewBound(view: View) {
        super.onViewBound(view)
        // Title and subtitle come from the toolbar declared in the layout.
        setActionBarDisplayHomeAsUpEnabled()
        SettingsNavigation.bindBack(this)

        bound = WidgetSettingsVoiceBinding.bind(view)
        panel = MicPanel(binding) { start ->
            requestMicrophone(null) {
                if (bound?.root === view) {
                    if (isResumed) start() else pendingPreview = start
                }
            }
        }
        binding.settingsVoiceVideoTroubleshootingGuide.text = SettingsStrings.render(
            view.context,
            R.string.form_help_voice_video_troubleshooting_guide,
            "guideURL" to VOICE_VIDEO_TROUBLESHOOTING_URL,
        )
        binding.settingsVoiceKrispInfo.text = SettingsStrings.render(
            view.context,
            R.string.learn_more_link,
            "helpdeskArticle" to KRISP_HELP_URL,
        )
        binding.settingsVoiceKrispInfo.movementMethod = LinkMovementMethod.getInstance()
        configureOverlayToggle()
        addBluetoothPhoneMicToggle(view)

        listOf(
            binding.settingsVoiceInputHeader,
            binding.settingsVoiceOutputHeader,
            binding.settingsVoiceOverlayHeader,
            binding.settingsVoiceProcessingHeader,
            binding.settingsVoiceNoiseHeader,
            binding.settingsVoiceAdvancedHeader,
        ).forEach(AccessibilityUtils::setViewIsHeading)

        val targetResId = mostRecentIntent.getIntExtra(ARG_TARGET_RES_ID, 0)
        if (targetResId != 0) {
            val target = view.findViewById<View>(targetResId)
            target.post {
                if (bound?.root !== view) return@post
                (target.parent?.parent as? NestedScrollView)?.smoothScrollTo(0, target.top)
                if (target === binding.settingsVoiceOverlayToggle &&
                    mostRecentIntent.getBooleanExtra(ARG_TARGET_AUTO_TOGGLE, false) &&
                    !binding.settingsVoiceOverlayToggle.isChecked
                ) {
                    binding.settingsVoiceOverlayToggle.setChecked(true, true)
                }
            }
        }
    }

    override fun onViewBoundOrOnResume() {
        super.onViewBoundOrOnResume()
        binding.settingsVoiceOutputVolume.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    // Only user drags write; programmatic updates would echo straight back.
                    if (!fromUser) return
                    StoreStream.getMediaSettings()
                        .setOutputVolume(perceptualToAmplitude(progress.toFloat()))
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
            },
        )
        binding.settingsVoiceSensitivityManual.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    // The bar spans 0..100 but the setting is dBFS in −100..0.
                    StoreStream.getMediaSettings()
                        .setSensitivity(progress.toFloat() - SENSITIVITY_DBFS_OFFSET)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
            },
        )
        StoreStream.getMediaSettings().getVoiceConfig().ui(this).subscribe(::configureUI)
        StoreStream.getVoiceChannelSelected().observeSelectedVoiceChannelId().ui(this)
            .subscribe { panel?.selectChannel(it) }
    }

    override fun onResume() {
        super.onResume()
        panel?.resume()
        pendingPreview?.invoke()
        pendingPreview = null
    }

    override fun onPause() {
        pendingPreview = null
        panel?.pause()
        super.onPause()
    }

    override fun onDestroyView() {
        panel = null
        bound = null
        pendingPreview = null
        super.onDestroyView()
    }

    private fun configureUI(config: StoreMediaSettings.VoiceConfiguration) {
        panel?.bind(config)
        val vad = config.inputMode == MediaEngineConnection.InputMode.VOICE_ACTIVITY

        binding.settingsVoiceOutputVolume.progress = amplitudeToPerceptual(config.outputVolume).roundToInt()

        binding.settingsVoiceMode.setOnClickListener {
            InputModeSelector().show(childFragmentManager, InputModeSelector::class.java.name)
        }
        binding.settingsVoiceModeValue.setText(
            when (config.inputMode) {
                MediaEngineConnection.InputMode.PUSH_TO_TALK -> R.string.input_mode_ptt
                MediaEngineConnection.InputMode.VOICE_ACTIVITY -> R.string.input_mode_vad
            },
        )

        binding.settingsVoiceGainControlToggle.setChecked(config.automaticGainControl, false)
        binding.settingsVoiceGainControlToggle.setOnCheckedListener(
            Action1 { StoreStream.getMediaSettings().toggleAutomaticGainControl() },
        )

        configureNoiseProcessing(config)

        binding.settingsVoiceSidechainCompressionToggle.setChecked(config.sidechainCompression, false)
        binding.settingsVoiceSidechainCompressionToggle.setOnCheckedListener(
            Action1 { StoreStream.getMediaSettings().toggleSidechainCompression() },
        )

        binding.settingsVoiceEchoCancellationToggle.setChecked(config.echoCancellation, false)
        binding.settingsVoiceEchoCancellationToggle.setOnCheckedListener(
            Action1 { StoreStream.getMediaSettings().toggleEchoCancellation() },
        )

        binding.settingsVoiceAutoVadToggle.setChecked(config.automaticVad, false)
        // Automatic voice activity only means anything in voice-activity mode.
        binding.settingsVoiceAutoVadToggle.visibility = if (vad) View.VISIBLE else View.GONE
        binding.settingsVoiceAutoVadToggle.setOnCheckedListener(
            Action1 { StoreStream.getMediaSettings().toggleAutomaticVAD() },
        )

        // The private recording test works in either mode. Manual VAD remains editable
        // without opening the microphone or subscribing to the native audio input.
        binding.settingsVoiceSensitivityTestButton.isVisible = false
        binding.settingsVoiceSensitivityWrap.isVisible = vad && !config.automaticVad
        binding.settingsVoiceSensitivityTestingContainer.isVisible = true
        binding.settingsVoiceSensitivityAutomatic.isVisible = false
        binding.settingsVoiceSensitivityLabel.isVisible = false
        binding.settingsVoiceSensitivityManual.progress = (config.sensitivity + SENSITIVITY_DBFS_OFFSET).roundToInt()
    }

    /**
     * Krisp cancellation and plain suppression are one choice. While Krisp is unavailable its rows
     * are absent entirely and suppression stands alone, which is the fallback the reference uses.
     */
    private fun configureNoiseProcessing(config: StoreMediaSettings.VoiceConfiguration) {
        val krisp = KrispAvailability.isAvailable
        val options = listOf(
            binding.settingsVoiceNoiseKrisp to StoreMediaSettings.NoiseProcessing.Cancellation,
            binding.settingsVoiceNoiseStandard to StoreMediaSettings.NoiseProcessing.Suppression,
            binding.settingsVoiceNoiseNone to StoreMediaSettings.NoiseProcessing.None,
        )
        listOf<View>(binding.settingsVoiceNoiseHeader, binding.settingsVoiceKrispFooter, binding.settingsVoiceKrispInfo, binding.settingsVoiceKrispVadToggle).plus(options.map { it.first })
            .forEach { it.isVisible = krisp }
        binding.settingsVoiceNoiseSuppressionToggle.isVisible = !krisp

        if (krisp) {
            options.forEach { (row, value) ->
                row.setChecked(config.noiseProcessing == value, false)
                row.setOnCheckedListener(
                    Action1 { checked ->
                        if (checked) StoreStream.getMediaSettings().setNoiseProcessing(value)
                    },
                )
            }
            binding.settingsVoiceKrispVadToggle.setChecked(
                config.vadUseKrisp == StoreMediaSettings.VadUseKrisp.Enabled,
                false,
            )
            binding.settingsVoiceKrispVadToggle.setOnCheckedListener(
                Action1 { StoreStream.getMediaSettings().toggleVADUseKrisp() },
            )
            return
        }

        binding.settingsVoiceNoiseSuppressionToggle.setChecked(
            config.noiseProcessing != StoreMediaSettings.NoiseProcessing.None,
            false,
        )
        binding.settingsVoiceNoiseSuppressionToggle.setOnCheckedListener(
            Action1 { checked ->
                StoreStream.getMediaSettings().setNoiseProcessing(
                    if (checked) {
                        StoreMediaSettings.NoiseProcessing.Suppression
                    } else {
                        StoreMediaSettings.NoiseProcessing.None
                    },
                )
            },
        )
    }

    private fun configureOverlayToggle() {
        val userSettings = StoreStream.getUserSettings()
        binding.settingsVoiceOverlayToggle.setChecked(
            userSettings.getIsMobileOverlayEnabled() && hasOverlayPermission(requireContext()),
            false,
        )
        binding.settingsVoiceOverlayToggle.setOnCheckedListener(
            Action1 { isChecked ->
                if (isChecked && !hasOverlayPermission(requireContext())) {
                    // The switch cannot commit until the system grants the permission.
                    binding.settingsVoiceOverlayToggle.setChecked(false, false)
                    AnalyticsTracker.permissionsRequested("overlay")
                    startActivityForResult(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${requireContext().packageName}"),
                        ),
                        OVERLAY_PERMISSION_REQUEST_CODE,
                    )
                } else {
                    userSettings.setIsMobileOverlayEnabled(isChecked)
                    onOverlayToggled()
                }
            },
        )
    }

    /**
     * Manticord addition: the split Bluetooth route toggle, placed under the output volume.
     *
     * Inflated rather than declared because `widget_settings_voice` is a recovered layout. The
     * setting is read by the audio router directly (see `DiscordAudioManager.setPhoneMicWithBluetooth`),
     * so flipping it mid-call re-routes at once.
     */
    private fun addBluetoothPhoneMicToggle(view: View) {
        val anchor = binding.settingsVoiceOutputVolumeWrap
        val parent = anchor.parent as ViewGroup
        val toggle = ViewSettingsVoiceBluetoothPhoneMicBinding.inflate(layoutInflater, parent, false).root
        parent.addView(toggle, parent.indexOfChild(anchor) + 1)
        val preferences = SharedPreferencesProvider.get()
        toggle.setChecked(ClientSettings.bluetoothPhoneMic.get(preferences), false)
        toggle.setOnCheckedListener(
            Action1 { checked -> ClientSettings.bluetoothPhoneMic.set(preferences, checked) },
        )
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != OVERLAY_PERMISSION_REQUEST_CODE) {
            super.onActivityResult(requestCode, resultCode, data)
            return
        }
        // The system dialog reports nothing useful, so the permission is re-read directly.
        val granted = hasOverlayPermission(requireContext())
        StoreStream.getUserSettings().setIsMobileOverlayEnabled(granted)
        binding.settingsVoiceOverlayToggle.setChecked(granted, false)
        onOverlayToggled()
    }

    private fun onOverlayToggled() {
        val context = requireContext()
        if (StoreStream.getUserSettings().getIsMobileOverlayEnabled()) {
            DiscordOverlayService.launchForVoice(context)
        } else {
            DiscordOverlayService.launchForClose(context)
        }
    }

    /**
     * The push-to-talk / voice-activity chooser.
     *
     * Reference: `WidgetSettingsVoice.InputModeSelector`. It writes and dismisses; the parent screen
     * re-renders from the store rather than being told directly.
     */
    class InputModeSelector : AppBottomSheet() {

        override fun getContentViewResId(): Int = R.layout.widget_settings_voice_input_mode

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)
            setBottomSheetCollapsedStateDisabled()
            val input = WidgetSettingsVoiceInputModeBinding.bind(view)
            input.settingsVoiceInputModePtt.setOnClickListener {
                StoreStream.getMediaSettings()
                    .setVoiceInputMode(MediaEngineConnection.InputMode.PUSH_TO_TALK)
                dismiss()
            }
            input.settingsVoiceInputModeVad.setOnClickListener {
                StoreStream.getMediaSettings()
                    .setVoiceInputMode(MediaEngineConnection.InputMode.VOICE_ACTIVITY)
                dismiss()
            }
        }
    }

    companion object {
        private const val ARG_TARGET_RES_ID = "ARG_TARGET_RES_ID"
        private const val ARG_TARGET_AUTO_TOGGLE = "ARG_TARGET_AUTO_TOGGLE"
        private const val OVERLAY_PERMISSION_REQUEST_CODE = 2552

        /** Sensitivity is stored as dBFS in −100..0; the seek bar spans 0..100. */
        private const val SENSITIVITY_DBFS_OFFSET = 100f

        private const val VOLUME_DYNAMIC_RANGE_DB = 50f
        private const val VOLUME_BOOST_DYNAMIC_RANGE_DB = 6f
        private const val NORMALIZED_MAX_VOLUME = 100f

        private const val KRISP_HELP_URL =
            "https://support.discord.com/hc/en-us/articles/360040843952"
        private const val VOICE_VIDEO_TROUBLESHOOTING_URL =
            "https://support.discord.com/hc/en-us/articles/360045138471" +
                "?utm_source=discord&utm_medium=blog&utm_campaign=2020-06_help-voice-video" +
                "&utm_content=--t%3Apm"

        /**
         * Below API 23 an app cannot be denied the overlay permission, so it is always granted.
         */
        private fun hasOverlayPermission(context: Context): Boolean =
            Build.VERSION.SDK_INT <= Build.VERSION_CODES.LOLLIPOP_MR1 ||
                Settings.canDrawOverlays(context)

        /**
         * Amplitude → slider position.
         *
         * Port of the reference's `utilities/voice/PerceptualVolumeUtils`, which this project does
         * not have yet. A slider is linear in *perceived* loudness: below the nominal maximum it
         * spans a 50 dB range ending at 0 dB, above it a 6 dB boost range. **Belongs in
         * `utilities/voice`** — `StoreAudioManagerV2` already carries a private copy of the inverse.
         */
        internal fun amplitudeToPerceptual(
            amplitude: Float,
            normalizedMax: Float = NORMALIZED_MAX_VOLUME,
        ): Float {
            if (amplitude <= 0f) return 0f
            val decibels = log10(amplitude / normalizedMax) * 20f
            val perceptual = if (decibels > 0f) {
                decibels / VOLUME_BOOST_DYNAMIC_RANGE_DB + 1f
            } else {
                (decibels + VOLUME_DYNAMIC_RANGE_DB) / VOLUME_DYNAMIC_RANGE_DB
            }
            return normalizedMax * perceptual
        }

        /** Slider position → amplitude; the inverse of [amplitudeToPerceptual]. */
        internal fun perceptualToAmplitude(
            perceptual: Float,
            normalizedMax: Float = NORMALIZED_MAX_VOLUME,
        ): Float {
            if (perceptual <= 0f) return 0f
            val decibels = if (perceptual > normalizedMax) {
                (perceptual - normalizedMax) / normalizedMax * VOLUME_BOOST_DYNAMIC_RANGE_DB
            } else {
                perceptual / normalizedMax * VOLUME_DYNAMIC_RANGE_DB - VOLUME_DYNAMIC_RANGE_DB
            }
            return normalizedMax * 10f.pow(decibels / 20f)
        }

        @JvmOverloads
        fun launch(
            context: Context,
            @IdRes targetResId: Int? = null,
            isTargetAutoToggle: Boolean = false,
        ) {
            SettingsNavigation.launch(
                context,
                WidgetSettingsVoice::class.java,
                Intent().apply {
                    targetResId?.let { putExtra(ARG_TARGET_RES_ID, it) }
                    if (isTargetAutoToggle) putExtra(ARG_TARGET_AUTO_TOGGLE, true)
                },
            )
        }
    }
}
