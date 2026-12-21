package cn.youzifeile.chirp.ui

import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.os.ParcelUuid
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.core.graphics.ColorUtils
import androidx.core.telecom.CallEndpointCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import cn.youzifeile.chirp.ChirpApplication
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.ClientFailure
import cn.youzifeile.chirp.media.AudioDevice
import cn.youzifeile.chirp.media.CallPhase
import cn.youzifeile.chirp.media.speakerVolume
import java.util.UUID
import org.junit.Rule
import org.junit.Test

/** Synthetic Telecom routes. No call, microphone, system output change or paired hardware is required. */
class RoomOutputTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private fun device(type: Int, name: String) = CallEndpointCompat(name, type, ParcelUuid(UUID.randomUUID()))
    private val ear = device(CallEndpointCompat.TYPE_EARPIECE, "Earpiece")
    private val speaker = device(CallEndpointCompat.TYPE_SPEAKER, "Speaker")
    private val headset = device(CallEndpointCompat.TYPE_BLUETOOTH, "Studio Buds")
    private val initial = previewCall().second.copy(endpoints = listOf(ear, speaker), endpoint = ear)
    private val call = mutableStateOf(initial)
    private val presetChanging = mutableStateOf(false)
    private val chosen = mutableListOf<CallEndpointCompat>()
    private fun action(id: Int) = compose.onNodeWithContentDescription(compose.activity.getString(id))
    private val observed = mutableStateOf<AudioDevice?>(null)
    private fun output() {
        compose.setContent {
            ChirpTheme {
                Row {
                    RoomAudioOutputButton(call.value, presetChanging.value, observed.value) { endpoint, quickFrom ->
                        check(quickFrom == if (endpoint == headset) null else call.value.reportedEndpoint(observed.value))
                        check(call.value.resolveOutput(endpoint, quickFrom, observed.value) == endpoint)
                        chosen.add(endpoint)
                        call.value = call.value.copy(endpoint = endpoint)
                    }
                }
            }
        }
    }

    @Test fun callRoutingUsesTelecomWithoutBluetoothPermissionsFromAudioLibraries() {
        val app = compose.activity.application
        val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong())
        val permissions = app.packageManager.getPackageInfo(app.packageName, flags).requestedPermissions.orEmpty()
        check("android.permission.MANAGE_OWN_CALLS" in permissions)
        check(permissions.none { it.startsWith("android.permission.BLUETOOTH") })
    }

    @Test fun volumeKeysFollowOnlyTheActiveConfirmedLoudspeaker() {
        val external = AudioDevice(7, "Speaker", AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        val connected = initial.copy(endpoint = speaker)
        check(connected.speakerVolume(external))
        check(connected.copy(endpoint = null).speakerVolume(external))
        check(!connected.speakerVolume(null))
        check(!connected.speakerVolume(AudioDevice(8, "Buds", AudioDeviceInfo.TYPE_BLUETOOTH_SCO)))
        check(!initial.speakerVolume(external))
        check(!connected.copy(endpoint = headset).speakerVolume(external))
        check(!connected.copy(routeChanging = true).speakerVolume(external))
        check(!connected.copy(held = true).speakerVolume(external))
        check(!connected.copy(phase = CallPhase.Leaving).speakerVolume(external))
        check(!connected.copy(admitted = false).speakerVolume(external))
    }

    @Test fun fourRoomControlsKeepAudioOutputSecondWithNoSettingsShortcut() {
        val activity = compose.activity
        val app = activity.application as ChirpApplication
        val state = previewCall().first
        compose.setContent {
            val model = viewModel { MainViewModel(app) }
            ChirpTheme { RoomScreen(activity, state, call.value, model, false, {}, {}) }
        }
        fun checkPosition() {
            val controls = listOf(R.string.unmute, R.string.audio_use_speaker, R.string.room_chat, R.string.leave_action)
                .map { action(it).assertIsDisplayed().fetchSemanticsNode().boundsInRoot }
            check(controls.zipWithNext().all { (a, b) -> a.right <= b.left && a.center.y == b.center.y })
        }
        checkPosition()
        action(R.string.audio_settings).assertDoesNotExist()
        action(R.string.resume_audio).assertDoesNotExist()
    }

    @Test fun tapChangesOnlyOutputAndLongPressOpensAllRoutes() {
        output()
        action(R.string.audio_use_speaker).performClick()
        compose.runOnIdle {
            check(chosen == listOf(speaker) && call.value == initial.copy(endpoint = speaker))
            call.value = call.value.copy(endpoints = initial.endpoints + headset)
        }
        action(R.string.audio_use_earpiece).performClick()
        compose.runOnIdle { check(chosen == listOf(speaker, ear) && call.value.live) }
        action(R.string.audio_use_speaker).performTouchInput { longClick() }
        compose.onNodeWithText(headset.name.toString()).assertIsDisplayed().performClick()
        compose.runOnIdle { check(chosen == listOf(speaker, ear, headset) && call.value.live) }
        action(R.string.audio_output_device).assertIsDisplayed()
    }

    @Test fun externalAndUnrecognizedRoutesOpenTheListWithoutSwitchingToSpeaker() {
        compose.runOnIdle { call.value = initial.copy(endpoints = initial.endpoints + headset, endpoint = headset) }
        output()
        action(R.string.audio_output_device).performClick()
        compose.onNodeWithText(headset.name.toString()).assertIsSelected().performClick()
        compose.runOnIdle {
            check(chosen.isEmpty())
            call.value = initial.copy(endpoint = device(CallEndpointCompat.TYPE_EARPIECE, "Old earpiece"))
        }
        action(R.string.audio_output_device).performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.audio_speaker)).assertIsNotSelected()
        compose.runOnIdle { check(chosen.isEmpty()) }
    }

    @Test fun ambiguousSystemIdentifiersCannotSelectTheWrongDevice() {
        val duplicate = CallEndpointCompat(headset.name, headset.type, headset.identifier)
        val ambiguous = initial.copy(endpoints = initial.endpoints + listOf(headset, duplicate), endpoint = headset)
        compose.runOnIdle { call.value = ambiguous }
        output()
        action(R.string.audio_output_device).performClick()
        compose.onNodeWithText(headset.name.toString()).assertIsNotSelected().assertIsNotEnabled()
        compose.onNodeWithText(compose.activity.getString(R.string.audio_duplicate_endpoint)).assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.audio_speaker)).assertIsEnabled()
        check(ambiguous.resolveOutput(headset, null) == null && chosen.isEmpty())
        val collision = CallEndpointCompat(headset.name, headset.type, speaker.identifier)
        val fresh = initial.copy(endpoints = initial.endpoints + collision)
        check(fresh.resolveOutput(speaker, null) == null)
        check(fresh.alternateBuiltInOutput() == null)
        check(fresh.copy(endpoint = speaker).alternateBuiltInOutput() == null)
        compose.runOnIdle { call.value = initial.copy(endpoints = initial.endpoints + headset, endpoint = headset) }
        compose.onNodeWithText(headset.name.toString()).assertIsSelected().assertIsEnabled()
        compose.onNodeWithText(compose.activity.getString(R.string.audio_duplicate_endpoint)).assertDoesNotExist()
    }

    @Test fun aRejectedQuickSwitchOpensOnePickerAndRetryKeepsTheCallLive() {
        compose.setContent {
            ChirpTheme {
                Row {
                    RoomAudioOutputButton(call.value, false, clearFailure = { call.value = call.value.copy(failure = null) }) { target, from ->
                        chosen += target
                        call.value = if (from == null) call.value.copy(endpoint = target)
                            else call.value.copy(failure = ClientFailure("AUDIO_ROUTE_UNAVAILABLE"))
                    }
                }
            }
        }
        action(R.string.audio_use_speaker).performClick()
        val label = compose.activity.getString(R.string.audio_output_device)
        compose.onNodeWithText(label).assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.audio_speaker)).performClick()
        compose.onNodeWithText(label).assertDoesNotExist()
        compose.runOnIdle {
            check(chosen == listOf(speaker, speaker))
            check(call.value == initial.copy(endpoint = speaker))
        }
    }

    @Test fun aStaleQuickSwitchCannotMoveANewRouteToSpeaker() {
        val connected = initial.copy(endpoints = initial.endpoints + headset)
        val changed = connected.copy(endpoint = headset)
        check(connected.resolveOutput(speaker, ear) == speaker)
        check(changed.resolveOutput(speaker, ear) == null)
        check(changed.resolveOutput(speaker, null) == speaker)
        check(connected.copy(endpoint = null).resolveOutput(speaker, ear) == null)
        check(connected.copy(endpoint = speaker).resolveOutput(speaker, ear) == null)
        check(initial.copy(endpoints = listOf(speaker)).resolveOutput(speaker, ear) == null)
        check(initial.resolveOutput(headset, null) == null)
        check(initial.resolveOutput(ear, ear) == null)
        check(initial.resolveOutput(speaker, device(CallEndpointCompat.TYPE_EARPIECE, "Old earpiece")) == null)
    }

    @Test fun anObservedRouteIsReadOnlyUntilThisCallPublishesItsOwnEndpoints() {
        val buds = AudioDevice(41, "Studio Buds", AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        compose.runOnIdle {
            observed.value = buds
            call.value = initial.copy(endpoint = null, endpoints = emptyList())
        }
        output()
        action(R.string.audio_output_device).assertIsEnabled().performClick()
        compose.onNodeWithText(buds.name).assertIsDisplayed().assertHasNoClickAction()
        val detail = compose.activity.getString(R.string.audio_managed_detail)
        compose.onNodeWithText(detail).assertIsDisplayed()
        compose.runOnIdle {
            check(chosen.isEmpty())
            observed.value = null
            call.value = initial
        }
        compose.onNodeWithText(buds.name).assertDoesNotExist()
        compose.onNodeWithText(detail).assertDoesNotExist()
        compose.onNodeWithText(compose.activity.getString(R.string.audio_earpiece)).assertIsSelected()
        compose.onNodeWithText(compose.activity.getString(R.string.audio_speaker)).assertIsNotSelected().assertIsEnabled()
        compose.runOnIdle { check(chosen.isEmpty()) }
    }

    @Test fun audioManagerCanReportAHeadsetBeforeTelecomUpdatesTheEarpiece() {
        val buds = AudioDevice(41, "Studio Buds", AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        val connected = initial.copy(endpoints = initial.endpoints + headset)
        check(connected.resolveOutput(speaker, ear, buds) == null)
        check(connected.resolveOutput(speaker, null, buds) == speaker)
        check(connected.resolveOutput(speaker, ear, buds.copy(type = AudioDeviceInfo.TYPE_WIRED_HEADSET)) == null)
        compose.runOnIdle { call.value = connected }
        output()
        action(R.string.audio_use_speaker).assertIsEnabled()
        compose.runOnIdle { observed.value = buds }
        action(R.string.audio_use_speaker).assertDoesNotExist()
        action(R.string.audio_output_device).performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.audio_actual_output, buds.name)).assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.audio_earpiece)).assertIsNotSelected()
        compose.runOnIdle {
            check(chosen.isEmpty())
            call.value = connected.copy(endpoint = headset)
        }
        compose.onNodeWithText(buds.name).assertIsSelected()
        compose.runOnIdle { check(chosen.isEmpty()) }
    }

    @Test fun blankHeadsetNamesKeepReadableActions() {
        val bluetooth = device(CallEndpointCompat.TYPE_BLUETOOTH, "")
        val wired = device(CallEndpointCompat.TYPE_WIRED_HEADSET, "  ")
        compose.runOnIdle {
            call.value = initial.copy(endpoint = bluetooth, endpoints = initial.endpoints + listOf(bluetooth, wired))
        }
        output()
        action(R.string.audio_output_device).performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.audio_bluetooth)).assertIsSelected().assertIsEnabled()
        compose.onNodeWithText(compose.activity.getString(R.string.audio_wired)).assertIsNotSelected().assertIsEnabled()
    }

    @Test fun pendingMicrophoneRemainsVisibleAndCanStillBeMutedInBothThemes() {
        var taps = 0
        compose.setContent {
            Column {
                for (dark in listOf(false, true)) ChirpTheme(darkTheme = dark) {
                    Row {
                        DeckAction(R.drawable.ic_mic_off, R.string.call_close_mic, R.string.mute,
                            enabled = true, fill = MaterialTheme.colorScheme.primary, busy = true) { taps++ }
                    }
                }
            }
        }
        val buttons = compose.onAllNodesWithContentDescription(compose.activity.getString(R.string.mute))
        buttons.assertCountEquals(2)
        for (n in 0..1) {
            val bitmap = buttons[n].assertIsEnabled().captureToImage().asAndroidBitmap()
            // Sample only the icon, excluding caption, corners and spinning ring.
            val background = bitmap.getPixel(bitmap.width / 3, bitmap.height / 3)
            val half = (6 * compose.activity.resources.displayMetrics.density).toInt()
            val ink = (-half..half).sumOf { dy -> (-half..half).count { dx ->
                val pixel = bitmap.getPixel(bitmap.width / 2 + dx, bitmap.height / 3 + dy)
                ColorUtils.calculateContrast(pixel, background) >= 3
            } }
            check(ink > half) { "Mic action disappeared into the button background" }
            buttons[n].performClick()
        }
        compose.runOnIdle { check(taps == 2) }
    }

    @Test fun outputIsLockedDuringHoldPresetAndMicrophoneOrRouteChanges() {
        output()
        for (busy in listOf(initial.interrupted(), initial.copy(micChanging = true), initial.copy(routeChanging = true))) {
            compose.runOnIdle { call.value = busy }
            action(R.string.audio_use_speaker).assertIsNotEnabled()
        }
        compose.runOnIdle { call.value = initial; presetChanging.value = true }
        action(R.string.audio_use_speaker).assertIsNotEnabled()
        compose.runOnIdle { presetChanging.value = false; call.value = initial.copy(chatVisible = false, endpoints = emptyList()) }
        action(R.string.audio_output_device).assertIsNotEnabled()
        compose.runOnIdle { check(chosen.isEmpty()) }
    }
}
