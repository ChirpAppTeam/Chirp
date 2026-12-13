package cn.youzifeile.chirp.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import cn.youzifeile.chirp.media.AudioPreset
import cn.youzifeile.chirp.media.activationThreshold
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.settings by preferencesDataStore("chirp")
private val presetKey = stringPreferencesKey("audio_preset")
private val activationKey = booleanPreferencesKey("voice_activation")
private val thresholdKey = floatPreferencesKey("voice_threshold")
private val dynamicColorKey = booleanPreferencesKey("dynamic_color")

internal class LocalSettings(private val context: Context) {
    val dynamicColorFlow = context.settings.data.map { it[dynamicColorKey] ?: false }.distinctUntilChanged()

    suspend fun saveDynamicColor(enabled: Boolean) {
        context.settings.edit { it[dynamicColorKey] = enabled }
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
}
