package cn.youzifeile.chirp.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import cn.youzifeile.chirp.media.AudioPreset
import cn.youzifeile.chirp.media.DEFAULT_AUDIO_VOLUME
import cn.youzifeile.chirp.media.activationThreshold
import cn.youzifeile.chirp.media.audioVolumePercent
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

internal enum class ThemeMode { System, Light, Dark }

private val Context.settings by preferencesDataStore(LocalStorage.SETTINGS)
private val presetKey = stringPreferencesKey("audio_preset")
private val activationKey = booleanPreferencesKey("voice_activation")
private val thresholdKey = floatPreferencesKey("voice_threshold")
private val inputVolumeKey = intPreferencesKey("audio_input_volume")
private val playbackVolumeKey = intPreferencesKey("audio_playback_volume")
private val dynamicColorKey = booleanPreferencesKey("dynamic_color")
private val themeModeKey = stringPreferencesKey("theme_mode")
private val presenceKey = booleanPreferencesKey("membership_sounds")

internal class LocalSettings(private val context: Context) {
    val dynamicColorFlow = context.settings.data.map { it[dynamicColorKey] ?: false }.distinctUntilChanged()
    val themeModeFlow = context.settings.data.map { saved ->
        saved[themeModeKey]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: ThemeMode.System
    }.distinctUntilChanged()
    val membershipSounds = context.settings.data.map { it[presenceKey] ?: true }.distinctUntilChanged()

    suspend fun saveMembershipSounds(enabled: Boolean) {
        context.settings.edit { it[presenceKey] = enabled }
    }

    suspend fun saveDynamicColor(enabled: Boolean) {
        context.settings.edit { it[dynamicColorKey] = enabled }
    }

    suspend fun saveThemeMode(mode: ThemeMode) {
        context.settings.edit { it[themeModeKey] = mode.name }
    }

    suspend fun audioSettings(): Triple<AudioPreset, Boolean, Float> {
        val saved = context.settings.data.first()
        val preset = saved[presetKey]?.let { runCatching { AudioPreset.valueOf(it) }.getOrNull() }
            ?: AudioPreset.RNNoise
        return Triple(preset, saved[activationKey] ?: false, activationThreshold(saved[thresholdKey] ?: -45f))
    }

    suspend fun saveAudioSettings(preset: AudioPreset, activation: Boolean, threshold: Float) {
        context.settings.edit { it[presetKey] = preset.name; it[activationKey] = activation; it[thresholdKey] = activationThreshold(threshold) }
    }

    suspend fun audioVolumes(): Pair<Int, Int> {
        val saved = context.settings.data.first()
        return audioVolumePercent(saved[inputVolumeKey] ?: DEFAULT_AUDIO_VOLUME) to
            audioVolumePercent(saved[playbackVolumeKey] ?: DEFAULT_AUDIO_VOLUME)
    }

    suspend fun saveInputVolume(value: Int) {
        context.settings.edit { it[inputVolumeKey] = audioVolumePercent(value) }
    }

    suspend fun savePlaybackVolume(value: Int) {
        context.settings.edit { it[playbackVolumeKey] = audioVolumePercent(value) }
    }
}
