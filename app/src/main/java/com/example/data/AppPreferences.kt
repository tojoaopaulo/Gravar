package com.example.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

enum class VideoResolutionPreset(
    val labelResName: String,
    val targetWidth: Int,
    val targetHeight: Int,
    val targetBitrate: Int
) {
    AUTO_MAX("Máxima", 1920, 1080, 10_000_000),
    FHD_1080P("1080p", 1920, 1080, 8_000_000),
    HD_720P("720p", 1280, 720, 4_500_000)
}

private val Context.dataStore by preferencesDataStore(name = "ok_camera_prefs")

class AppPreferences(private val context: Context) {

    private val keyResolution = stringPreferencesKey("resolution_preset")
    private val keyVoiceEnabled = booleanPreferencesKey("voice_enabled")
    private val keyBackgroundEnabled = booleanPreferencesKey("background_enabled")

    val resolutionPreset: Flow<VideoResolutionPreset> = context.dataStore.data.map { prefs ->
        val raw = prefs[keyResolution] ?: VideoResolutionPreset.AUTO_MAX.name
        VideoResolutionPreset.entries.firstOrNull { it.name == raw } ?: VideoResolutionPreset.AUTO_MAX
    }

    val voiceEnabled: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[keyVoiceEnabled] ?: true
    }

    val backgroundEnabled: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[keyBackgroundEnabled] ?: false
    }

    suspend fun setResolutionPreset(preset: VideoResolutionPreset) {
        context.dataStore.edit { it[keyResolution] = preset.name }
    }

    suspend fun setVoiceEnabled(enabled: Boolean) {
        context.dataStore.edit { it[keyVoiceEnabled] = enabled }
    }

    suspend fun setBackgroundEnabled(enabled: Boolean) {
        context.dataStore.edit { it[keyBackgroundEnabled] = enabled }
    }
}
