package cn.youzifeile.chirp.media

import android.media.AudioDeviceInfo
import androidx.core.telecom.CallEndpointCompat
import org.junit.Assert.*
import org.junit.Test

class AudioControlTest {
    private val earpiece = AudioDevice(3, "Phone", AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
    private val speaker = AudioDevice(4, "Phone", AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
    private val headset = AudioDevice(5, "Headset", AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
    private val outputs = listOf(earpiece, speaker)
    private val speakerType = CallEndpointCompat.TYPE_SPEAKER
    private val earType = CallEndpointCompat.TYPE_EARPIECE
    private val endpoints = listOf(earType, speakerType)

    @Test fun anInputCannotMoveToOrFromBluetoothOrFallBackSilently() {
        val phone = AudioDevice(6, "Phone", AudioDeviceInfo.TYPE_BUILTIN_MIC)
        val selected = AudioState(input = headset.id, inputs = listOf(headset, phone))
        assertTrue(selected.acceptsInput(headset.id, null))
        assertFalse(selected.acceptsInput(phone.id, null))
        val automatic = selected.copy(input = 0)
        assertFalse(automatic.acceptsInput(headset.id, phone.id))
        assertFalse(automatic.acceptsInput(phone.id, headset.id))
        assertFalse(automatic.acceptsInput(0, null))
        val bluetooth = automatic.copy(outputs = listOf(headset), output = headset.id)
        assertFalse(bluetooth.acceptsInput(phone.id, null))
        assertTrue(bluetooth.acceptsInput(headset.id, null))
        assertFalse(automatic.copy(inputs = listOf(phone)).acceptsInput(headset.id, headset.id))
    }

    @Test fun observingTheActualRouteDoesNotOverwriteAnExplicitSystemChoice() {
        val automatic = AudioState(preferredOutput = 0).observedDevices(emptyList(), outputs, earpiece.id)
        assertEquals(0, automatic.preferredOutput)
        assertEquals(earpiece.id, automatic.output)
        assertFalse(automatic.fellBack)
        assertNull(automatic.initialEndpoint(earType, endpoints))
        val selected = AudioState(preferredOutput = speaker.id).observedDevices(emptyList(), outputs, earpiece.id)
        assertEquals(speaker.id, selected.preferredOutput)
        assertEquals(earpiece.id, selected.output)
        assertEquals(speakerType, selected.initialEndpoint(earType, endpoints))
        assertNull(selected.initialEndpoint(speakerType, endpoints))
        assertEquals(earType, selected.copy(preferredOutput = earpiece.id).initialEndpoint(speakerType, endpoints))
    }

    @Test fun defaultUsesSystemInputAndSpeakerForTestsAndCallsWithoutOverridingAHeadset() {
        val initial = AudioState().observedDevices(emptyList(), outputs, earpiece.id)
        assertEquals(0, initial.input)
        assertEquals(speaker, initial.selectedOutput)
        assertEquals(speakerType, initial.initialEndpoint(earType, endpoints))
        assertNull(initial.initialEndpoint(speakerType, endpoints))
        assertNull(initial.copy(outputs = listOf(earpiece)).selectedOutput)
        val connected = initial.observedDevices(listOf(headset), outputs + headset, headset.id)
        assertNull(connected.selectedOutput)
        assertNull(connected.initialEndpoint(earType, endpoints))
        assertEquals(speaker, connected.observedDevices(emptyList(), outputs, earpiece.id).selectedOutput)
        assertNull(initial.copy(preferredOutput = 0).selectedOutput)
    }

    @Test fun neverMoveAHeadsetUserOrGuessBetweenAmbiguousEndpoints() {
        val selected = AudioState(outputs = outputs, preferredOutput = speaker.id)
        assertNull(selected.initialEndpoint(earType, endpoints + CallEndpointCompat.TYPE_BLUETOOTH))
        assertNull(selected.initialEndpoint(earType, endpoints + CallEndpointCompat.TYPE_WIRED_HEADSET))
        assertNull(selected.initialEndpoint(earType, endpoints + speakerType))
        assertNull(selected.initialEndpoint(earType, listOf(speakerType)))
        assertNull(selected.copy(outputs = outputs + headset).initialEndpoint(earType, endpoints))
    }

    @Test fun losingASelectedDeviceFallsBackWithoutReselectingItOnReconnect() {
        val selected = AudioState(input = headset.id, outputs = outputs + headset, preferredOutput = headset.id)
        val fallback = selected.observedDevices(emptyList(), outputs, speaker.id)
        assertEquals(0, fallback.input)
        assertEquals(0, fallback.preferredOutput)
        assertEquals(speaker.id, fallback.output)
        assertTrue(fallback.fellBack)
        val reattached = fallback.observedDevices(listOf(headset), outputs + headset, headset.id)
        assertEquals(0, reattached.input)
        assertEquals(0, reattached.preferredOutput)
    }
}
