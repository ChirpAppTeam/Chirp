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

    @Test fun observingTheActualRouteDoesNotOverwriteAnExplicitSystemChoice() {
        val automatic = AudioState().observedDevices(emptyList(), outputs, earpiece.id)
        assertEquals(0, automatic.preferredOutput)
        assertEquals(earpiece.id, automatic.output)
        assertFalse(automatic.fellBack)
        assertNull(automatic.initialEndpoint(earType, endpoints))
        val selected = AudioState(output = speaker.id).observedDevices(emptyList(), outputs, earpiece.id)
        assertEquals(speaker.id, selected.preferredOutput)
        assertEquals(earpiece.id, selected.output)
        assertEquals(speakerType, selected.initialEndpoint(earType, endpoints))
        assertNull(selected.initialEndpoint(speakerType, endpoints))
        assertEquals(earType, selected.copy(preferredOutput = earpiece.id).initialEndpoint(speakerType, endpoints))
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
