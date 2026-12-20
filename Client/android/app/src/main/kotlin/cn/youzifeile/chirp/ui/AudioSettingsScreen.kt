package cn.youzifeile.chirp.ui

import androidx.activity.ComponentActivity
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.telecom.CallEndpointCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.LogEvent
import cn.youzifeile.chirp.media.*
import java.text.NumberFormat
import java.util.UUID
import kotlin.math.roundToInt
import kotlin.math.roundToLong

@Composable
internal fun AudioSettings(activity: ComponentActivity, call: CallState, model: MainViewModel, back: () -> Unit) {
    LogScreen(LogEvent.audioSettings)
    val control = model.calls.audio
    val audio by control.state.collectAsStateWithLifecycle()
    val membershipSounds by model.calls.membershipSounds.collectAsStateWithLifecycle()
    // The selected preset can be restored. A recording owner belongs to one visible page.
    val owner = remember(activity, control) { UUID.randomUUID().toString() }
    val requestMic = rememberPermission(activity, ChirpPermission.Microphone, onRetryableDenial = {
        control.reportError("MICROPHONE_PERMISSION")
    }) {
        control.startTest(owner)
    }
    // Telecom owns the in-call route. Only the standalone microphone test
    // may request an idle communication route or resume it after an interruption.
    if (call.room == null) DisposableEffect(activity, control, owner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> control.openSettings(owner)
                Lifecycle.Event.ON_PAUSE -> control.stopTest(owner = owner)
                Lifecycle.Event.ON_STOP -> control.closeSettings(owner)
                else -> Unit
            }
        }
        activity.lifecycle.addObserver(observer)
        onDispose { activity.lifecycle.removeObserver(observer); control.closeSettings(owner) }
    }
    AudioSettingsForm(
        audio, call, back, model::configureAudio, control::chooseInput, control::chooseIdleOutput,
        { if (model.calls.admission?.entry == call.entryID) model.calls.route(it) }, requestMic,
        { control.stopTest(play = it, owner = owner) }, model.calls::resume, control::retryPreset,
        { if (call.entryID != null && model.calls.admission?.entry == call.entryID) model.calls.listen(it) },
        membershipSounds, model::membershipSounds, model::setInputVolume, model::setPlaybackVolume,
    )
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun AudioSettingsForm(
    audio: AudioState, call: CallState, back: () -> Unit,
    change: (AudioPreset, Boolean, Float) -> Unit = { _, _, _ -> }, chooseInput: (Int) -> Unit = {},
    chooseOutput: (Int) -> Unit = {}, chooseEndpoint: (CallEndpointCompat) -> Unit = {},
    startTest: () -> Unit = {}, stopTest: (Boolean) -> Unit = {}, resumeAudio: () -> Unit = {},
    retryPreset: () -> Unit = {}, listen: (Boolean) -> Unit = {},
    membershipSounds: Boolean = true, setMembershipSounds: (Boolean) -> Unit = {},
    setInputVolume: (Int) -> Unit = {}, setPlaybackVolume: (Int) -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    val view = LocalView.current
    var selection by rememberSaveable(audio.preset) { mutableStateOf(audio.preset) }
    val idle = audio.test == MicrophoneTestPhase.Idle
    val canSelect = idle && !call.micChanging && !call.routeChanging && !call.held && !audio.changingPreset
    val canApplyPreset = idle && call.canChangePreset && !audio.changingPreset
    val presetError = audio.error == "AUDIO_PRESET_FAILED" || audio.error == "CLIENT_AUDIO_PRESET_RECOVERY_FAILED"
    var choosingAgain by remember(audio.error, audio.changingPreset) { mutableStateOf(false) }
    fun configure(preset: AudioPreset = audio.preset, enabled: Boolean = audio.activation, threshold: Float = audio.threshold) =
        change(preset, enabled, threshold)

    SettingsPage(stringResource(R.string.audio_settings), back, backEnabled = !audio.changingPreset) {
        if (audio.cleanupFailed) ErrorNote("AUDIO_TEST_CLEANUP_FAILED")
        else if (audio.error != null && !presetError) ErrorNote(audio.error)
        else call.failure?.let { ErrorNote(it) }

        // 1. Devices & sound test
        SectionHeading(stringResource(R.string.audio_section_devices))
        val defaultRoute = stringResource(R.string.audio_default)
        val inputName = audio.inputs.find { it.id == audio.input }?.name ?: defaultRoute
        val outputName = if (call.room == null) audio.actualOutput?.outputLabel() ?: defaultRoute
            else call.outputName(audio.actualOutput) ?: stringResource(
                if (call.chatVisible) R.string.audio_managed else R.string.output_pending)
        SettingsGroup {
            SettingsDisclosure(R.drawable.ic_mic, stringResource(R.string.audio_input), inputName) {
                Column(Modifier.selectableGroup()) {
                    RadioSetting(defaultRoute, audio.input == 0, { chooseInput(0) }, canSelect)
                    audio.inputs.forEach { device ->
                        RadioSetting(device.name, audio.input == device.id, { chooseInput(device.id) }, canSelect)
                    }
                }
            }
            SettingsDivider()
            SettingsDisclosure(R.drawable.ic_speaker, stringResource(R.string.audio_output), outputName) {
                if (call.room != null) CallOutputOptions(call, audio.changingPreset, audio.actualOutput, chooseEndpoint)
                else Column(Modifier.selectableGroup()) {
                    RadioSetting(defaultRoute, audio.preferredOutput == 0, { chooseOutput(0) }, canSelect)
                    audio.outputs.forEach { device ->
                        RadioSetting(device.outputLabel(), audio.preferredOutput == device.id, { chooseOutput(device.id) }, canSelect)
                    }
                }
            }
        }
        audio.actualInput?.let { actual ->
            Note(R.drawable.ic_mic, stringResource(R.string.audio_actual_input, actual.name))
        }
        val actualOutput = audio.actualOutput
        if (actualOutput != null && (call.room == null && audio.preferredOutput != 0 && audio.preferredOutput != actualOutput.id ||
                call.room != null && call.reportedEndpoint(actualOutput) == null)) {
            Note(R.drawable.ic_speaker, stringResource(R.string.audio_actual_output, actualOutput.outputLabel()))
        }
        if (audio.fellBack) Notice(stringResource(R.string.audio_device_fallback))
        if (call.routeChanging) Note(R.drawable.ic_speaker, stringResource(R.string.audio_route_changing))

        SettingsCard {
            AudioVolumeControl(
                title = R.string.audio_mic_volume,
                value = audio.inputVolume,
                enabled = !audio.changingPreset,
                zeroIcon = R.drawable.ic_mic_off,
                zeroText = R.string.audio_mic_volume_zero,
                defaultText = R.string.audio_mic_volume_default,
                boostText = R.string.audio_mic_volume_boost,
                onChange = setInputVolume,
            )
        }

        // Starting expands the card below the original button. Keep the timed
        // controls visible without following every meter reading or timer tick.
        val sampleCard = remember { BringIntoViewRequester() }
        LaunchedEffect(audio.test) {
            if (audio.test != MicrophoneTestPhase.Idle && audio.test != MicrophoneTestPhase.Stopping) {
                withFrameNanos { }
                sampleCard.bringIntoView()
            }
        }
        SettingsCard(Modifier.bringIntoViewRequester(sampleCard), title = stringResource(R.string.microphone_test)) {
            val guidance = when (audio.test) {
                MicrophoneTestPhase.Idle, MicrophoneTestPhase.Starting,
                MicrophoneTestPhase.Measuring -> R.string.microphone_test_detail
                else -> R.string.microphone_test_discard
            }
            SettingsDescription(stringResource(guidance))
            if (audio.test == MicrophoneTestPhase.Idle && call.room == null && audio.playbackVolume == 0) {
                Notice(stringResource(R.string.audio_test_playback_muted), icon = R.drawable.ic_speaker_off)
            }
            if (audio.test == MicrophoneTestPhase.Idle) {
                Button(
                    onClick = startTest,
                    modifier = Modifier.heightIn(min = 48.dp),
                    enabled = call.room == null && selection == audio.preset && !audio.cleanupFailed && canSelect,
                    shape = CircleShape,
                ) {
                    Glyph(R.drawable.ic_mic, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.microphone_test_start))
                }
            } else {
                Surface(shape = CircleShape, color = colors.secondaryContainer, contentColor = colors.primary) {
                    Text(
                        stringResource(when (audio.test) {
                            MicrophoneTestPhase.Starting -> R.string.microphone_test_starting
                            MicrophoneTestPhase.Measuring -> R.string.microphone_test_measuring
                            MicrophoneTestPhase.PreparingPlayback -> R.string.microphone_test_preparing_playback
                            MicrophoneTestPhase.Playing -> R.string.microphone_test_playing
                            else -> R.string.microphone_test_stopping
                        }),
                        Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
                if (audio.test == MicrophoneTestPhase.Measuring) {
                    val remaining = ((1f - audio.progress.coerceIn(0f, 1f)) * MIC_TEST_DURATION_MS).roundToLong()
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(if (audio.reading.processing) stringResource(R.string.voice_input_level, audio.reading.db.toInt())
                            else stringResource(R.string.audio_wait_input), Modifier.weight(1f),
                            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"))
                        Text(stringResource(R.string.test_remaining, clockDuration((remaining + 999) / 1000)),
                            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"), color = colors.primary)
                    }
                    LinearProgressIndicator(progress = { audio.reading.level }, modifier = Modifier.fillMaxWidth()
                        .height(12.dp).clip(CircleShape), gapSize = 0.dp, drawStopIndicator = {})
                } else if (audio.test == MicrophoneTestPhase.Playing) {
                    LinearProgressIndicator(
                        progress = { audio.progress },
                        modifier = Modifier.fillMaxWidth().clip(CircleShape),
                    )
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = { stopTest(false) },
                        modifier = Modifier.heightIn(min = 48.dp),
                        enabled = audio.test != MicrophoneTestPhase.Stopping,
                        shape = CircleShape,
                    ) {
                        Text(stringResource(when (audio.test) {
                            MicrophoneTestPhase.PreparingPlayback -> R.string.microphone_cancel_playback
                            MicrophoneTestPhase.Playing -> R.string.microphone_stop_playback
                            else -> R.string.microphone_test_stop
                        }))
                    }
                    if (audio.test == MicrophoneTestPhase.Measuring) Button(
                        onClick = { stopTest(true) },
                        modifier = Modifier.heightIn(min = 48.dp),
                        enabled = audio.progress < 1f,
                        shape = CircleShape,
                    ) {
                        Glyph(R.drawable.ic_headphones, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.microphone_test_listen))
                    }
                }
            }
            if (audio.test == MicrophoneTestPhase.Idle) {
                SettingsDescription(stringResource(when {
                    call.room != null -> R.string.microphone_test_leave
                    selection != audio.preset -> R.string.test_apply_first
                    else -> R.string.permission_mic_purpose
                }))
            }
        }

        // 2. Playback & alerts
        SectionHeading(stringResource(R.string.audio_section_playback))
        SettingsCard {
            AudioVolumeControl(
                title = R.string.audio_playback_volume,
                value = audio.playbackVolume,
                enabled = true,
                zeroIcon = R.drawable.ic_speaker_off,
                zeroText = R.string.audio_playback_volume_zero,
                defaultText = R.string.audio_playback_volume_default,
                boostText = R.string.audio_playback_volume_boost,
                onChange = setPlaybackVolume,
            )
        }
        if (call.entryID != null) SettingsCard {
            SettingsToggle(stringResource(R.string.receiving_audio), call.listening,
                enabled = call.canChooseListening, change = listen)
            SettingsDescription(stringResource(R.string.receiving_audio_help))
            if (!call.listening) call.microphoneNotice?.let { Notice(stringResource(it), icon = R.drawable.ic_notice) }
            if (call.held) {
                if (!call.resumingAudio) Notice(stringResource(
                    if (call.listening) R.string.manual_resume_hint else R.string.resume_keeps_paused))
                Button(
                    onClick = resumeAudio,
                    modifier = Modifier.heightIn(min = 48.dp),
                    enabled = !call.resumingAudio,
                    shape = CircleShape,
                ) {
                    Text(stringResource(if (call.resumingAudio) R.string.resuming_audio else R.string.audio_resume_call))
                }
            }
        }
        SettingsCard(title = stringResource(R.string.room_sounds)) {
            SettingsToggle(stringResource(R.string.membership_sounds), membershipSounds,
                enabled = true, change = setMembershipSounds)
            SettingsDescription(stringResource(R.string.membership_sounds_help))
        }

        // 3. Audio processing
        SectionHeading(stringResource(R.string.audio_section_processing))
        SettingsCard(title = stringResource(R.string.audio_presets)) {
            Note(R.drawable.ic_lock, stringResource(R.string.audio_process_locally))
            SettingsDescription(stringResource(R.string.audio_chain_note))
            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AudioPreset.entries.forEach { preset ->
                    val selected = selection == preset
                    val fill by animateColorAsState(
                        if (selected) colors.secondaryContainer else colors.surface,
                        animationSpec = tween(160),
                        label = "Preset card fill",
                    )
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = fill,
                        contentColor = if (selected) colors.onSecondaryContainer else colors.onSurface,
                    ) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 56.dp)
                                .selectable(
                                    selected = selected,
                                    enabled = idle && !audio.changingPreset,
                                    role = Role.RadioButton,
                                    onClick = {
                                        view.chirpHaptic()
                                        if (selection != preset && audio.error == "AUDIO_PRESET_FAILED") choosingAgain = true
                                        selection = preset
                                    },
                                )
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            RadioButton(selected, onClick = null, enabled = idle && !audio.changingPreset, modifier = Modifier.padding(top = 2.dp))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(
                                    stringResource(preset.label()),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    stringResource(preset.description()),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
            if (audio.changingPreset) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(stringResource(R.string.preset_changing), color = colors.primary, style = MaterialTheme.typography.labelLarge)
            } else if (selection != audio.preset) {
                if (!canApplyPreset) SettingsDescription(stringResource(R.string.preset_wait))
                Actions {
                    TextButton({ selection = audio.preset }, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.cancel)) }
                    Button({ configure(preset = selection) }, Modifier.heightIn(min = 48.dp), enabled = canApplyPreset) {
                        Text(stringResource(R.string.apply_preset))
                    }
                }
            } else if (audio.reading.processing && !audio.applied && audio.reading.preset != audio.preset) {
                Text(stringResource(R.string.preset_changing), color = colors.primary, style = MaterialTheme.typography.labelLarge)
            }
            if (presetError && !choosingAgain) {
                ErrorNote(requireNotNull(audio.error))
                if (audio.error == "AUDIO_PRESET_FAILED") {
                    SettingsDescription(stringResource(R.string.audio_kept, stringResource(audio.preset.label())))
                }
            }
            if (!audio.changingPreset) Surface(shape = RoundedCornerShape(12.dp), color = colors.primaryContainer.copy(alpha = .65f)) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Glyph(R.drawable.ic_tune, Modifier.size(18.dp), tint = colors.primary)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            stringResource(when {
                                audio.applied -> R.string.preset_in_use
                                audio.unconfirmed -> R.string.preset_unconfirmed
                                call.wantsMic && !call.live -> R.string.preset_pending_audio
                                call.wantsMic || audio.test == MicrophoneTestPhase.Starting -> R.string.preset_applying
                                call.room != null -> R.string.preset_selected_muted
                                else -> R.string.preset_selected
                            }, stringResource(audio.preset.label())),
                            style = MaterialTheme.typography.labelLarge,
                            color = colors.onPrimaryContainer,
                        )
                        Text(
                            stringResource(if (audio.preset.rnnoise) R.string.audio_rnnoise_on else R.string.audio_rnnoise_off),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
            if (audio.unconfirmed) {
                SettingsDescription(stringResource(R.string.preset_unconfirmed_help))
                if (selection == audio.preset && idle) OutlinedButton(
                    retryPreset,
                    Modifier.heightIn(min = 48.dp),
                    enabled = canApplyPreset,
                ) {
                    Text(stringResource(R.string.retry_preset))
                }
            }
            SettingsDescription(stringResource(R.string.audio_switch_help))
            Note(R.drawable.ic_tune, stringResource(R.string.audio_gain_ceiling_note))
        }
        SettingsCard(title = stringResource(R.string.voice_activation)) {
            SettingsToggle(stringResource(R.string.voice_activation_enable), audio.activation, enabled = !audio.changingPreset) {
                view.chirpHaptic(confirm = true)
                configure(enabled = it)
            }
            VoiceActivationMeter(
                audio = audio,
                muted = call.room != null && (!call.wantsMic || call.held || call.systemMuted),
                onThresholdChange = { configure(threshold = it) },
            )
            SettingsDescription(stringResource(R.string.audio_threshold_help))
            SettingsDescription(stringResource(R.string.audio_wait_capture))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AudioVolumeControl(
    @StringRes title: Int,
    value: Int,
    enabled: Boolean,
    @DrawableRes zeroIcon: Int,
    @StringRes zeroText: Int,
    @StringRes defaultText: Int,
    @StringRes boostText: Int,
    onChange: (Int) -> Unit,
) {
    val label = stringResource(title)
    val locale = LocalConfiguration.current.locales[0]
    val clamped = audioVolumePercent(value)
    val percent = remember(locale) { NumberFormat.getPercentInstance(locale) }.format(clamped / 100.0)
    SectionHeading(label, trailing = percent)
    val slider = rememberSliderState(value = clamped.toFloat(), steps = 39, trackRange = 0f..MAX_AUDIO_VOLUME.toFloat())
    slider.value = clamped.toFloat()
    Slider(
        slider,
        { onChange(((it / 5f).roundToInt() * 5).coerceIn(0, MAX_AUDIO_VOLUME)) },
        enabled = enabled,
        colors = audioSliderColors(),
        modifier = Modifier.semantics {
            contentDescription = label
            stateDescription = percent
        },
    )
    if (clamped == 0) {
        Note(zeroIcon, stringResource(zeroText), color = MaterialTheme.colorScheme.tertiary)
    } else {
        SettingsDescription(stringResource(if (clamped > DEFAULT_AUDIO_VOLUME) boostText else defaultText))
    }
    val resetLabel = stringResource(R.string.audio_reset_volume_desc, label)
    Actions {
        OutlinedButton(
            onClick = { onChange(DEFAULT_AUDIO_VOLUME) },
            modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = resetLabel },
            enabled = enabled && clamped != DEFAULT_AUDIO_VOLUME,
        ) {
            Text(stringResource(R.string.audio_reset_volume))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VoiceActivationMeter(
    audio: AudioState,
    muted: Boolean,
    onThresholdChange: (Float) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val animatedLevel by animateFloatAsState(
        targetValue = if (muted) 0f else audio.reading.level.coerceIn(0f, 1f),
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
        label = "Voice level",
    )
    val thresholdFraction = voiceLevelFraction(audio.threshold)
    val gateOpen = !muted && audio.activation && audio.reading.processing && audio.reading.open
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = colors.surface,
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.voice_threshold, audio.threshold.toInt()),
                    style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                )
                Surface(
                    shape = CircleShape,
                    color = if (gateOpen) colors.primaryContainer else colors.surfaceContainerHigh,
                    contentColor = if (gateOpen) colors.primary else colors.onSurfaceVariant,
                ) {
                    Text(
                        stringResource(when {
                            muted -> R.string.microphone_off
                            !audio.activation -> R.string.audio_activation_off
                            !audio.reading.processing -> R.string.audio_wait_input
                            audio.reading.open -> R.string.audio_activation_open
                            else -> R.string.audio_activation_wait
                        }),
                        Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            val trackFill = colors.surfaceContainerHighest
            val activeFill = if (gateOpen || !audio.activation && audio.reading.processing) colors.primary else colors.onSurfaceVariant
            val markerColor = colors.onSurface
            Canvas(Modifier.fillMaxWidth().height(22.dp).clip(CircleShape)) {
                val radius = CornerRadius(size.height * .5f)
                drawRoundRect(trackFill, cornerRadius = radius)
                if (animatedLevel > 0.005f) {
                    drawRoundRect(
                        color = activeFill,
                        size = Size((size.width * animatedLevel).coerceAtLeast(size.height * .5f), size.height),
                        cornerRadius = radius,
                    )
                }
                if (audio.activation) {
                    val x = (size.width * thresholdFraction).coerceIn(3.dp.toPx(), size.width - 3.dp.toPx())
                    drawLine(colors.surface, Offset(x, 0f), Offset(x, size.height), strokeWidth = 6.dp.toPx())
                    drawLine(
                        color = markerColor,
                        start = Offset(x, 2.dp.toPx()),
                        end = Offset(x, size.height - 2.dp.toPx()),
                        strokeWidth = 3.dp.toPx(),
                    )
                }
            }
            Text(
                if (muted) stringResource(R.string.mic_muted_hint)
                else if (audio.reading.processing) stringResource(R.string.voice_input_level, audio.reading.db.toInt())
                else stringResource(R.string.voice_no_input),
                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                color = colors.onSurfaceVariant,
            )
            val threshold = rememberSliderState(value = audio.threshold, steps = 69, trackRange = -80f..-10f)
            threshold.value = audio.threshold
            val label = stringResource(R.string.voice_threshold, audio.threshold.toInt())
            Slider(threshold, onThresholdChange, enabled = audio.activation && !audio.changingPreset, colors = audioSliderColors(),
                modifier = Modifier.semantics { contentDescription = label })
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                SettingsDescription(stringResource(R.string.more_sensitive))
                SettingsDescription(stringResource(R.string.more_quiet))
            }
        }
    }
}

@Composable
internal fun audioSliderColors(): SliderColors {
    val clear = androidx.compose.ui.graphics.Color.Transparent
    return SliderDefaults.colors(activeTickColor = clear, inactiveTickColor = clear,
        disabledActiveTickColor = clear, disabledInactiveTickColor = clear)
}

internal fun AudioPreset.label() = when (this) {
    AudioPreset.RNNoise -> R.string.preset_rnnoise
    AudioPreset.WebRTC -> R.string.preset_webrtc
    AudioPreset.EchoOnly -> R.string.preset_echo
}

private fun AudioPreset.description() = when (this) {
    AudioPreset.RNNoise -> R.string.preset_desc_rnnoise
    AudioPreset.WebRTC -> R.string.preset_desc_webrtc
    AudioPreset.EchoOnly -> R.string.preset_desc_echo
}

@Composable
internal fun AudioDevice.outputLabel() = when (type) {
    android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> stringResource(R.string.audio_earpiece)
    android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> stringResource(R.string.audio_speaker)
    android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO, android.media.AudioDeviceInfo.TYPE_BLE_HEADSET ->
        name.ifBlank { stringResource(R.string.audio_bluetooth) }
    android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET, android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES ->
        name.ifBlank { stringResource(R.string.audio_wired) }
    else -> name.ifBlank { stringResource(R.string.audio_external) }
}

@Composable
internal fun CallState.outputName(observed: AudioDevice?): String? =
    reportedEndpoint(observed)?.outputLabel() ?: observed?.takeIf { chatVisible && !held }?.outputLabel()

@Composable
internal fun CallEndpointCompat.outputLabel() = when (type) {
    CallEndpointCompat.TYPE_EARPIECE -> stringResource(R.string.audio_earpiece)
    CallEndpointCompat.TYPE_SPEAKER -> stringResource(R.string.audio_speaker)
    CallEndpointCompat.TYPE_BLUETOOTH -> name.toString().ifBlank { stringResource(R.string.audio_bluetooth) }
    CallEndpointCompat.TYPE_WIRED_HEADSET -> name.toString().ifBlank { stringResource(R.string.audio_wired) }
    else -> name.toString().ifBlank { stringResource(R.string.audio_external) }
}
