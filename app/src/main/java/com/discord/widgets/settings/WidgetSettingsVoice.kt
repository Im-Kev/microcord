package com.discord.widgets.settings

import android.annotation.SuppressLint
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
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.annotation.IdRes
import androidx.core.widget.NestedScrollView
import com.discord.R
import com.discord.app.AppBottomSheet
import com.discord.app.AppFragment
import com.discord.app.AppToast
import com.discord.app.AppViewModel
import com.discord.app.appViewModels
import com.discord.databinding.ViewSettingsVoiceBluetoothPhoneMicBinding
import com.discord.databinding.ViewSettingsVoiceMicControlsBinding
import com.discord.rtcconnection.mediaengine.MediaEngine
import com.discord.rtcconnection.mediaengine.MediaEngineConnection
import com.discord.rtcconnection.mediaengine.KrispAvailability
import com.discord.rtcconnection.mediaengine.MediaEngineLegacy
import com.discord.stores.StoreMediaSettings
import com.discord.stores.StoreStream
import com.discord.utilities.accessibility.AccessibilityUtils
import com.discord.utilities.analytics.AnalyticsTracker
import com.discord.utilities.cache.SharedPreferencesProvider
import com.discord.utilities.feature.ClientSettings
import com.discord.utilities.rx.computationLatest
import com.discord.utilities.rx.ui
import com.discord.utilities.voice.DiscordOverlayService
import com.discord.utilities.voice.MicTestLoopback
import com.discord.views.CheckedSetting
import rx.Observable
import rx.functions.Action1
import rx.subjects.BehaviorSubject
import java.text.NumberFormat
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * "Voice & Video" user settings.
 *
 * Reference: `com.discord.widgets.settings.WidgetSettingsVoice`. Everything on this screen writes
 * through `StoreMediaSettings`, which persists the whole [StoreMediaSettings.VoiceConfiguration] and
 * pushes it into the native engine; the screen holds no state of its own.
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

    private val viewModel: SettingsVoiceViewModel by appViewModels { SettingsVoiceViewModel() }

    private lateinit var inputModeRow: RelativeLayout
    private lateinit var inputModeValue: TextView
    private lateinit var automaticVadToggle: CheckedSetting
    private lateinit var sensitivityWrap: RelativeLayout
    private lateinit var sensitivityTestingContainer: LinearLayout
    private lateinit var sensitivityTestButton: View
    private lateinit var sensitivityManual: SeekBar
    private lateinit var sensitivityAutomatic: View
    private lateinit var sensitivityLabel: TextView
    private lateinit var outputVolume: SeekBar
    private lateinit var troubleshootingGuide: TextView
    private lateinit var overlayToggle: CheckedSetting
    private lateinit var echoCancellationToggle: CheckedSetting
    private lateinit var noiseSuppressionToggle: CheckedSetting
    private lateinit var gainControlToggle: CheckedSetting
    private lateinit var noiseHeader: TextView
    private lateinit var noiseKrisp: CheckedSetting
    private lateinit var noiseStandard: CheckedSetting
    private lateinit var noiseNone: CheckedSetting
    private lateinit var krispFooter: TextView
    private lateinit var krispInfo: TextView
    private lateinit var krispVadToggle: CheckedSetting
    private lateinit var sidechainCompressionToggle: CheckedSetting
    private var micControls: ViewSettingsVoiceMicControlsBinding? = null
    private var micTest: MicTestLoopback? = null

    override fun onViewBound(view: View) {
        super.onViewBound(view)
        // Title and subtitle come from the toolbar declared in the layout.
        setActionBarDisplayHomeAsUpEnabled()
        SettingsNavigation.bindBack(this)

        inputModeRow = view.findViewById(R.id.settings_voice_mode)
        inputModeValue = view.findViewById(R.id.settings_voice_mode_value)
        automaticVadToggle = view.findViewById(R.id.settings_voice_auto_vad_toggle)
        sensitivityWrap = view.findViewById(R.id.settings_voice_sensitivity_wrap)
        sensitivityTestingContainer =
            view.findViewById(R.id.settings_voice_sensitivity_testing_container)
        sensitivityTestButton = view.findViewById(R.id.settings_voice_sensitivity_test_button)
        sensitivityManual = view.findViewById(R.id.settings_voice_sensitivity_manual)
        sensitivityAutomatic = view.findViewById(R.id.settings_voice_sensitivity_automatic)
        sensitivityLabel = view.findViewById(R.id.settings_voice_sensitivity_label)
        outputVolume = view.findViewById(R.id.settings_voice_output_volume)
        troubleshootingGuide = view.findViewById(R.id.settings_voice_video_troubleshooting_guide)
        overlayToggle = view.findViewById(R.id.settings_voice_overlay_toggle)
        echoCancellationToggle = view.findViewById(R.id.settings_voice_echo_cancellation_toggle)
        noiseSuppressionToggle = view.findViewById(R.id.settings_voice_noise_suppression_toggle)
        gainControlToggle = view.findViewById(R.id.settings_voice_gain_control_toggle)
        noiseHeader = view.findViewById(R.id.settings_voice_noise_header)
        noiseKrisp = view.findViewById(R.id.settings_voice_noise_krisp)
        noiseStandard = view.findViewById(R.id.settings_voice_noise_standard)
        noiseNone = view.findViewById(R.id.settings_voice_noise_none)
        krispFooter = view.findViewById(R.id.settings_voice_krisp_footer)
        krispInfo = view.findViewById(R.id.settings_voice_krisp_info)
        krispVadToggle = view.findViewById(R.id.settings_voice_krisp_vad_toggle)
        sidechainCompressionToggle =
            view.findViewById(R.id.settings_voice_sidechain_compression_toggle)
        troubleshootingGuide.text = SettingsStrings.render(
            view.context,
            R.string.form_help_voice_video_troubleshooting_guide,
            "guideURL" to VOICE_VIDEO_TROUBLESHOOTING_URL,
        )
        krispInfo.text = SettingsStrings.render(
            view.context,
            R.string.learn_more_link,
            "helpdeskArticle" to KRISP_HELP_URL,
        )
        krispInfo.movementMethod = LinkMovementMethod.getInstance()
        configureOverlayToggle()
        addBluetoothPhoneMicToggle(view)
        addMicControls(view)

        listOf(
            view.findViewById<View>(R.id.settings_voice_input_header),
            view.findViewById(R.id.settings_voice_output_header),
            view.findViewById(R.id.settings_voice_overlay_header),
            view.findViewById(R.id.settings_voice_processing_header),
            view.findViewById(R.id.settings_voice_noise_header),
            view.findViewById(R.id.settings_voice_advanced_header),
        ).forEach(AccessibilityUtils::setViewIsHeading)

        val targetResId = mostRecentIntent.getIntExtra(ARG_TARGET_RES_ID, 0)
        if (targetResId != 0) {
            val target = view.findViewById<View>(targetResId)
            target.post {
                (target.parent?.parent as? NestedScrollView)?.smoothScrollTo(0, target.top)
                if (target === overlayToggle &&
                    mostRecentIntent.getBooleanExtra(ARG_TARGET_AUTO_TOGGLE, false) &&
                    !overlayToggle.isChecked
                ) {
                    overlayToggle.setChecked(true, true)
                }
            }
        }
    }

    override fun onViewBoundOrOnResume() {
        super.onViewBoundOrOnResume()
        outputVolume.setOnSeekBarChangeListener(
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
        sensitivityManual.setOnSeekBarChangeListener(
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
        viewModel.observeViewState().ui(this).subscribe(::configureUI)
    }

    private fun configureUI(viewState: SettingsVoiceViewModel.ViewState) {
        val config = viewState.voiceConfig

        outputVolume.progress = amplitudeToPerceptual(config.outputVolume).roundToInt()

        inputModeRow.setOnClickListener {
            InputModeSelector().show(childFragmentManager, InputModeSelector::class.java.name)
        }
        inputModeValue.setText(
            when (config.inputMode) {
                MediaEngineConnection.InputMode.PUSH_TO_TALK -> R.string.input_mode_ptt
                MediaEngineConnection.InputMode.VOICE_ACTIVITY -> R.string.input_mode_vad
            },
        )

        gainControlToggle.setChecked(config.automaticGainControl, false)
        gainControlToggle.setOnCheckedListener(
            Action1 { StoreStream.getMediaSettings().toggleAutomaticGainControl() },
        )

        configureNoiseProcessing(config)

        sidechainCompressionToggle.setChecked(config.sidechainCompression, false)
        sidechainCompressionToggle.setOnCheckedListener(
            Action1 { StoreStream.getMediaSettings().toggleSidechainCompression() },
        )

        echoCancellationToggle.setChecked(config.echoCancellation, false)
        echoCancellationToggle.setOnCheckedListener(
            Action1 { StoreStream.getMediaSettings().toggleEchoCancellation() },
        )

        automaticVadToggle.setChecked(config.automaticVad, false)
        // Automatic voice activity only means anything in voice-activity mode.
        automaticVadToggle.visibility = if (viewState.isVoiceActivityMode) View.VISIBLE else View.GONE
        automaticVadToggle.setOnCheckedListener(
            Action1 { StoreStream.getMediaSettings().toggleAutomaticVAD() },
        )

        configureVoiceSensitivity(viewState)
    }

    /**
     * Krisp cancellation and plain suppression are one choice. While Krisp is unavailable its rows
     * are absent entirely and suppression stands alone, which is the fallback the reference uses.
     */
    private fun configureNoiseProcessing(config: StoreMediaSettings.VoiceConfiguration) {
        val krisp = KrispAvailability.isAvailable
        val options = listOf(
            noiseKrisp to StoreMediaSettings.NoiseProcessing.Cancellation,
            noiseStandard to StoreMediaSettings.NoiseProcessing.Suppression,
            noiseNone to StoreMediaSettings.NoiseProcessing.None,
        )
        listOf<View>(noiseHeader, krispFooter, krispInfo, krispVadToggle).plus(options.map { it.first })
            .forEach { it.isVisible = krisp }
        noiseSuppressionToggle.isVisible = !krisp

        if (krisp) {
            options.forEach { (row, value) ->
                row.setChecked(config.noiseProcessing == value, false)
                row.setOnCheckedListener(
                    Action1 { checked ->
                        if (checked) StoreStream.getMediaSettings().setNoiseProcessing(value)
                    },
                )
            }
            krispVadToggle.setChecked(
                config.vadUseKrisp == StoreMediaSettings.VadUseKrisp.Enabled,
                false,
            )
            krispVadToggle.setOnCheckedListener(
                Action1 { StoreStream.getMediaSettings().toggleVADUseKrisp() },
            )
            return
        }

        noiseSuppressionToggle.setChecked(
            config.noiseProcessing != StoreMediaSettings.NoiseProcessing.None,
            false,
        )
        noiseSuppressionToggle.setOnCheckedListener(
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

    private fun configureVoiceSensitivity(viewState: SettingsVoiceViewModel.ViewState) {
        val config = viewState.voiceConfig
        sensitivityWrap.visibility = if (viewState.isVoiceActivityMode) View.VISIBLE else View.GONE
        sensitivityLabel.visibility = if (config.automaticVad) View.VISIBLE else View.GONE

        // The meter appears once the engine reports a level; until then "Test microphone" starts it.
        val listening = viewState.localVoiceStatus != null
        sensitivityTestingContainer.visibility = if (listening) View.VISIBLE else View.GONE
        sensitivityTestButton.visibility = if (listening) View.GONE else View.VISIBLE
        sensitivityTestButton.setOnClickListener {
            requestMicrophone(null) { viewModel.listenForSensitivity() }
        }
        val status = viewState.localVoiceStatus ?: return

        if (config.automaticVad) {
            // Automatic mode has nothing to drag, only a live speaking indicator.
            sensitivityAutomatic.visibility = View.VISIBLE
            sensitivityManual.visibility = View.INVISIBLE
            sensitivityAutomatic.setBackgroundResource(
                if (status.isSpeaking) {
                    R.drawable.drawable_voice_indicator_speaking
                } else {
                    R.drawable.drawable_voice_indicator_not_speaking
                },
            )
        } else {
            sensitivityAutomatic.visibility = View.INVISIBLE
            sensitivityManual.visibility = View.VISIBLE
            sensitivityManual.secondaryProgress = (status.amplitude + SENSITIVITY_DBFS_OFFSET).roundToInt()
            sensitivityManual.progress =
                (config.sensitivity + SENSITIVITY_DBFS_OFFSET).roundToInt()
        }
    }

    private fun configureOverlayToggle() {
        val userSettings = StoreStream.getUserSettings()
        overlayToggle.setChecked(
            userSettings.getIsMobileOverlayEnabled() && hasOverlayPermission(requireContext()),
            false,
        )
        overlayToggle.setOnCheckedListener(
            Action1 { isChecked ->
                if (isChecked && !hasOverlayPermission(requireContext())) {
                    // The switch cannot commit until the system grants the permission.
                    overlayToggle.setChecked(false, false)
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
        val anchor = view.findViewById<View>(R.id.settings_voice_output_volume_wrap)
        val parent = anchor.parent as ViewGroup
        val toggle = ViewSettingsVoiceBluetoothPhoneMicBinding.inflate(layoutInflater, parent, false).root
        parent.addView(toggle, parent.indexOfChild(anchor) + 1)
        val preferences = SharedPreferencesProvider.get()
        toggle.setChecked(ClientSettings.bluetoothPhoneMic.get(preferences), false)
        toggle.setOnCheckedListener(
            Action1 { checked -> ClientSettings.bluetoothPhoneMic.set(preferences, checked) },
        )
    }

    /**
     * Manticord addition: Input Volume and a Discord-style Mic Test, placed under the input
     * sensitivity. Input Volume is read by the voice engine directly (see `MediaEngineLegacy`), so a
     * change applies mid-call; the mic test is [MicTestLoopback] and refuses to run during a call,
     * when the engine already holds the microphone.
     */
    private fun addMicControls(view: View) {
        val anchor = view.findViewById<View>(R.id.settings_voice_sensitivity_wrap)
        val parent = anchor.parent as ViewGroup
        val binding = ViewSettingsVoiceMicControlsBinding.inflate(layoutInflater, parent, false)
        parent.addView(binding.root, parent.indexOfChild(anchor) + 1)
        micControls = binding

        val preferences = SharedPreferencesProvider.get()
        val volume = ClientSettings.inputVolume.get(preferences).coerceAtMost(100)
        binding.settingsVoiceInputVolume.progress = volume
        binding.settingsVoiceInputVolumeValue.text = formatPercent(volume)
        binding.settingsVoiceInputVolume.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    binding.settingsVoiceInputVolumeValue.text = formatPercent(progress)
                    ClientSettings.inputVolume.set(preferences, progress)
                    micTest?.setGain(MediaEngineLegacy.inputVolumeScale(progress))
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
            },
        )
        binding.settingsVoiceMicTestButton.setOnClickListener { toggleMicTest() }
        renderMicTest(testing = false)
    }

    private fun toggleMicTest() {
        if (micTest != null) {
            stopMicTest()
            return
        }
        if (StoreStream.getVoiceChannelSelected().getSelectedVoiceChannelId() > 0L) {
            AppToast.show(this, R.string.manticord_voice_mic_test_in_call)
            return
        }
        requestMicrophone(null) { startMicTest() }
    }

    // Only reached through requestMicrophone's success callback, so RECORD_AUDIO is granted.
    @SuppressLint("MissingPermission")
    private fun startMicTest() {
        val binding = micControls ?: return
        if (micTest != null) return
        val test = MicTestLoopback { level -> binding.root.post { showMicLevel(level) } }
        test.setGain(
            MediaEngineLegacy.inputVolumeScale(ClientSettings.inputVolume.get(SharedPreferencesProvider.get())),
        )
        if (!test.start()) {
            AppToast.show(this, R.string.manticord_voice_mic_test_failed)
            return
        }
        micTest = test
        renderMicTest(testing = true)
    }

    private fun stopMicTest() {
        val test = micTest ?: return
        micTest = null
        test.stop()
        renderMicTest(testing = false)
    }

    private fun renderMicTest(testing: Boolean) {
        val binding = micControls ?: return
        binding.settingsVoiceMicTestButton.setText(
            if (testing) {
                R.string.user_settings_voice_mic_test_button_active
            } else {
                R.string.user_settings_voice_mic_test_button_inactive
            },
        )
        binding.settingsVoiceMicTestLevel.isVisible = testing
        binding.settingsVoiceMicTestCaption.isVisible = testing
        if (!testing) binding.settingsVoiceMicTestLevel.progress = 0
    }

    private fun showMicLevel(levelDbfs: Float) {
        if (micTest == null) return
        micControls?.settingsVoiceMicTestLevel?.progress = (levelDbfs + SENSITIVITY_DBFS_OFFSET).roundToInt()
    }

    private fun formatPercent(percent: Int): String =
        NumberFormat.getPercentInstance().format(percent / 100.0)

    override fun onPause() {
        // The loop holds the microphone and plays to the speaker; never leave it running unseen.
        stopMicTest()
        super.onPause()
    }

    override fun onDestroyView() {
        stopMicTest()
        micControls = null
        super.onDestroyView()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != OVERLAY_PERMISSION_REQUEST_CODE) {
            super.onActivityResult(requestCode, resultCode, data)
            return
        }
        // The system dialog reports nothing useful, so the permission is re-read directly.
        val granted = hasOverlayPermission(requireContext())
        StoreStream.getUserSettings().setIsMobileOverlayEnabled(granted)
        overlayToggle.setChecked(granted, false)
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
            view.findViewById<View>(R.id.settings_voice_input_mode_ptt).setOnClickListener {
                StoreStream.getMediaSettings()
                    .setVoiceInputMode(MediaEngineConnection.InputMode.PUSH_TO_TALK)
                dismiss()
            }
            view.findViewById<View>(R.id.settings_voice_input_mode_vad).setOnClickListener {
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

/**
 * State for [WidgetSettingsVoice].
 *
 * Reference: `WidgetSettingsVoice.Model`. The microphone meter listens once the user taps "Test
 * microphone" or the native engine is already up; until then [ViewState.localVoiceStatus] is `null`.
 * The OpenSL ES config the reference also carries has no setting on this screen and is left out.
 *
 * There is no loading state: `StoreMediaSettings.getVoiceConfig()` is backed by a persisted
 * configuration and emits immediately, so the screen is never empty.
 */
class SettingsVoiceViewModel(
    voiceConfig: Observable<StoreMediaSettings.VoiceConfiguration> =
        StoreStream.getMediaSettings().getVoiceConfig(),
    isNativeEngineInitialized: Observable<Boolean> =
        StoreStream.getMediaEngine().getIsNativeEngineInitialized(),
    localVoiceStatus: Observable<MediaEngine.LocalVoiceStatus> =
        StoreStream.getMediaEngine().localVoiceStatus,
) : AppViewModel<SettingsVoiceViewModel.ViewState>() {

    private val requestListenForSensitivity = BehaviorSubject.create(false)

    fun listenForSensitivity() = requestListenForSensitivity.onNext(true)

    data class ViewState(
        val voiceConfig: StoreMediaSettings.VoiceConfiguration,
        val localVoiceStatus: MediaEngine.LocalVoiceStatus? = null,
    ) {
        val isPushToTalkMode: Boolean
            get() = voiceConfig.inputMode == MediaEngineConnection.InputMode.PUSH_TO_TALK

        val isVoiceActivityMode: Boolean
            get() = voiceConfig.inputMode == MediaEngineConnection.InputMode.VOICE_ACTIVITY
    }

    init {
        val status = Observable.combineLatest(requestListenForSensitivity, isNativeEngineInitialized) { requested, ready ->
            requested || ready
        }.distinctUntilChanged().switchMap { listening ->
            if (listening) localVoiceStatus.map<MediaEngine.LocalVoiceStatus?> { it } else Observable.just(null)
        }
        Observable.combineLatest(voiceConfig, status, ::ViewState)
            .computationLatest().distinctUntilChanged().ui(this).subscribe(::updateViewState)
    }
}
