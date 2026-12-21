package cn.youzifeile.chirp.ui

import androidx.activity.ComponentActivity
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.telecom.CallEndpointCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.LogEvent
import cn.youzifeile.chirp.media.*
import java.util.UUID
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
        membershipSounds, model::membershipSounds,
    )
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun AudioSettingsForm(
    audio: AudioState, call: CallState, back: () -> Unit,
    change: (AudioPreset, Boolean, Float) -> Unit = { _, _, _ -> }, chooseInput: (Int) -> Unit = {},
    chooseOutput: (Int) -> Unit = {}, chooseEndpoint: (CallEndpointCompat) -> Unit = {},
    startTest: () -> Unit = {}, stopTest: (Boolean) -> Unit = {}, resumeAudio: () -> Unit = {},
    retryPreset: () -> Unit = {},
    membershipSounds: Boolean = true, setMembershipSounds: (Boolean) -> Unit = {},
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

        SectionHeading(stringResource(R.string.audio_section_devices))
        val defaultRoute = stringResource(R.string.audio_default)
        val inputName = audio.inputs.find { it.id == audio.input }?.name ?: defaultRoute
        val selectedOutput = audio.selectedOutput
        val outputName = if (call.room == null) selectedOutput?.outputLabel() ?: defaultRoute
            else call.outputName(audio.actualOutput) ?: stringResource(
                if (call.chatVisible) R.string.audio_managed else R.string.output_pending)
        SettingsGroup {
            SettingsDisclosure(R.drawable.ic_mic, stringResource(R.string.audio_input), inputName, tone = ChirpTone.Mint) {
                Column(Modifier.selectableGroup()) {
                    RadioSetting(defaultRoute, audio.input == 0, { chooseInput(0) }, canSelect)
                    audio.inputs.forEach { device ->
                        RadioSetting(device.name, audio.input == device.id, { chooseInput(device.id) }, canSelect)
                    }
                }
            }
            SettingsDivider()
            SettingsDisclosure(R.drawable.ic_speaker, stringResource(R.string.audio_output), outputName, tone = ChirpTone.Blue) {
                if (call.room != null) CallOutputOptions(call, audio.changingPreset, audio.actualOutput, chooseEndpoint)
                else Column(Modifier.selectableGroup()) {
                    RadioSetting(defaultRoute, selectedOutput == null, { chooseOutput(0) }, canSelect)
                    audio.outputs.forEach { device ->
                        RadioSetting(device.outputLabel(), selectedOutput?.id == device.id, { chooseOutput(device.id) }, canSelect)
                    }
                }
            }
        }
        audio.actualInput?.let { actual ->
            Note(R.drawable.ic_mic, stringResource(R.string.audio_actual_input, actual.name))
        }
        val actualOutput = audio.actualOutput
        if (actualOutput != null && (call.room == null && selectedOutput?.id != actualOutput.id ||
                call.room != null && call.reportedEndpoint(actualOutput) == null)) {
            Note(R.drawable.ic_speaker, stringResource(R.string.audio_actual_output, actualOutput.outputLabel()))
        }
        if (audio.fellBack) Notice(stringResource(R.string.audio_device_fallback))
        if (call.routeChanging) Note(R.drawable.ic_speaker, stringResource(R.string.audio_route_changing))

        MicrophoneTestCard(
            audio, canStart = canSelect && !audio.cleanupFailed,
            inCall = call.room != null, pendingPreset = selection != audio.preset,
            startTest = startTest, stopTest = stopTest,
        )

        SectionHeading(stringResource(R.string.audio_section_playback))
        if (call.held) SettingsCard {
            if (!call.resumingAudio) Notice(stringResource(R.string.manual_resume_hint))
            Button(onClick = resumeAudio, modifier = Modifier.heightIn(min = 48.dp), enabled = !call.resumingAudio) {
                Text(stringResource(if (call.resumingAudio) R.string.resuming_audio else R.string.audio_resume_call))
            }
        }
        SettingsGroup {
            SettingSwitchRow(
                R.drawable.ic_speaker, stringResource(R.string.membership_sounds), membershipSounds,
                setMembershipSounds, supporting = stringResource(R.string.membership_sounds_help),
                tone = ChirpTone.Mint,
            )
        }

        SectionHeading(stringResource(R.string.audio_section_processing))
        SettingsCard(title = stringResource(R.string.audio_presets)) {
            val palette = LocalChirpPalette.current
            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AudioPreset.entries.forEach { preset ->
                    val selected = selection == preset
                    val fill by animateColorAsState(
                        if (selected) colors.primaryContainer.copy(alpha = .72f) else colors.surfaceContainer,
                        animationSpec = tween(160),
                        label = "Preset card fill",
                    )
                    val border = when {
                        selected -> BorderStroke(1.5.dp, colors.primary)
                        palette.highContrast -> BorderStroke(1.dp, colors.outlineVariant)
                        else -> null
                    }
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = fill,
                        contentColor = if (selected) colors.onPrimaryContainer else colors.onSurface,
                        border = border,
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
                    }
                }
            }
            if (audio.unconfirmed) {
                SettingsDescription(stringResource(R.string.preset_unconfirmed_help))
                if (selection == audio.preset && idle) ChirpSoftButton(
                    retryPreset,
                    enabled = canApplyPreset,
                ) {
                    Text(stringResource(R.string.retry_preset))
                }
            }
            if (call.room != null && selection != audio.preset) SettingsDescription(stringResource(R.string.audio_switch_help))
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

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun MicrophoneTestCard(
    audio: AudioState, canStart: Boolean, inCall: Boolean, pendingPreset: Boolean,
    startTest: () -> Unit, stopTest: (Boolean) -> Unit,
) {
    val phase = audio.test
    val idle = phase == MicrophoneTestPhase.Idle
    val measuring = phase == MicrophoneTestPhase.Measuring
    val playing = phase == MicrophoneTestPhase.Playing
    val title = when (phase) {
        MicrophoneTestPhase.Idle -> R.string.microphone_test
        MicrophoneTestPhase.Starting -> R.string.microphone_test_starting
        MicrophoneTestPhase.Measuring -> R.string.microphone_test_measuring
        MicrophoneTestPhase.PreparingPlayback -> R.string.microphone_test_preparing_playback
        MicrophoneTestPhase.Playing -> R.string.microphone_test_playing
        MicrophoneTestPhase.Stopping -> R.string.microphone_test_stopping
    }
    val guidance = when {
        idle && inCall -> R.string.microphone_test_leave
        idle && pendingPreset -> R.string.test_apply_first
        measuring -> R.string.microphone_test_detail
        else -> R.string.microphone_test_discard
    }
    // Scroll to both actions once on phase changes, never on meter or timer updates.
    val actions = remember { BringIntoViewRequester() }
    LaunchedEffect(phase) {
        if (!idle && phase != MicrophoneTestPhase.Stopping) {
            withFrameNanos { }
            actions.bringIntoView()
        }
    }
    SettingsCard {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (idle) SettingsGullIcon(SettingsGullPose.Microphone, size = 42.dp)
            else SettingIcon(if (playing) R.drawable.ic_headphones else R.drawable.ic_waveform,
                tone = if (measuring) ChirpTone.Mint else ChirpTone.Blue)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(stringResource(guidance), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (idle) {
            WideButton(stringResource(R.string.microphone_test_start), R.drawable.ic_mic,
                enabled = canStart && !inCall && !pendingPreset, click = startTest)
            return@SettingsCard
        }
        if (measuring) {
            val remaining = ((1f - audio.progress.coerceIn(0f, 1f)) * MIC_TEST_DURATION_MS).roundToLong()
            val label = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(if (audio.reading.processing) stringResource(R.string.voice_input_level, audio.reading.db.toInt())
                    else stringResource(R.string.audio_wait_input), Modifier.weight(1f), style = label)
                Text(stringResource(R.string.test_remaining, clockDuration((remaining + 999) / 1000)),
                    style = label, color = MaterialTheme.colorScheme.primary)
            }
            LinearProgressIndicator(progress = { audio.reading.level }, modifier = Modifier.fillMaxWidth()
                .height(10.dp).clip(CircleShape), gapSize = 0.dp, drawStopIndicator = {})
        } else if (playing) {
            LinearProgressIndicator(progress = { audio.progress }, modifier = Modifier.fillMaxWidth().clip(CircleShape))
        }
        FlowRow(Modifier.fillMaxWidth().bringIntoViewRequester(actions),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val button = Modifier.weight(1f).widthIn(min = 132.dp).heightIn(min = 48.dp)
            val padding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
            val shape = RoundedCornerShape(14.dp)
            ChirpSoftButton({ stopTest(false) }, button, enabled = phase != MicrophoneTestPhase.Stopping,
                contentPadding = padding) {
                Text(stringResource(when (phase) {
                    MicrophoneTestPhase.PreparingPlayback -> R.string.microphone_cancel_playback
                    MicrophoneTestPhase.Playing -> R.string.microphone_stop_playback
                    else -> R.string.microphone_test_stop
                }), textAlign = TextAlign.Center)
            }
            if (measuring) Button({ stopTest(true) }, button, enabled = audio.progress < 1f,
                shape = shape, contentPadding = padding) {
                Glyph(R.drawable.ic_headphones, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.microphone_test_listen), textAlign = TextAlign.Center)
            }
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
    val tones = LocalChirpTones.current
    val palette = LocalChirpPalette.current
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = colors.surfaceContainer,
        border = if (palette.highContrast) BorderStroke(1.dp, colors.outlineVariant) else null,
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
                StatusPill(
                    text = stringResource(when {
                        muted -> R.string.microphone_off
                        !audio.activation -> R.string.audio_activation_off
                        !audio.reading.processing -> R.string.audio_wait_input
                        audio.reading.open -> R.string.audio_activation_open
                        else -> R.string.audio_activation_wait
                    }),
                    tone = if (gateOpen) ChirpTone.Mint else ChirpTone.Neutral,
                )
            }
            val trackFill = colors.surfaceContainerHighest
            val activeFill = if (gateOpen || !audio.activation && audio.reading.processing) tones.mint.ink else colors.onSurfaceVariant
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
            ChirpSlider(
                state = threshold,
                onValueChange = onThresholdChange,
                enabled = audio.activation && !audio.changingPreset,
                modifier = Modifier.semantics { contentDescription = label },
            )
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
