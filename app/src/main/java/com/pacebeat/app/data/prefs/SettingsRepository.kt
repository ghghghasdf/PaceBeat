package com.pacebeat.app.data.prefs

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.pacebeat.app.domain.contract.SettingsStore
import com.pacebeat.app.domain.model.AccentPattern
import com.pacebeat.app.domain.model.AppSettings
import com.pacebeat.app.domain.model.DefaultSpeedStrategy
import com.pacebeat.app.domain.model.MetronomeSound
import java.io.IOException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

private val Context.settingsStore by preferencesDataStore(name = "pacebeat_settings")

class SettingsRepository(context: Context) : SettingsStore {
    private val store = context.applicationContext.settingsStore
    private val defaults = AppSettings()
    private val target = intPreferencesKey("targetBpm")
    private val strategyKey = stringPreferencesKey("defaultSpeedStrategy")
    private val pitch = booleanPreferencesKey("defaultPitchLock")
    private val metronome = booleanPreferencesKey("metronomeEnabled")
    private val songVolume = floatPreferencesKey("songVolume")
    private val clickVolume = floatPreferencesKey("metronomeVolume")
    private val soundKey = stringPreferencesKey("metronomeSound")
    private val patternKey = stringPreferencesKey("accentPattern")

    override val settings = store.data.catch {
        if (it is IOException) emit(emptyPreferences()) else throw it
    }.map { prefs ->
        AppSettings(
            targetBpm = prefs[target] ?: defaults.targetBpm,
            defaultSpeedStrategy = DefaultSpeedStrategy.entries.find { it.name == prefs[strategyKey] }
                ?: defaults.defaultSpeedStrategy,
            defaultPitchLock = prefs[pitch] ?: defaults.defaultPitchLock,
            metronomeEnabled = prefs[metronome] ?: defaults.metronomeEnabled,
            songVolume = prefs[songVolume] ?: defaults.songVolume,
            metronomeVolume = prefs[clickVolume] ?: defaults.metronomeVolume,
            metronomeSound = MetronomeSound.entries.find { it.name == prefs[soundKey] }
                ?: defaults.metronomeSound,
            accentPattern = AccentPattern.entries.find { it.name == prefs[patternKey] }
                ?: defaults.accentPattern
        )
    }

    private suspend fun <T> set(key: Preferences.Key<T>, value: T) {
        store.edit { it[key] = value }
    }

    override suspend fun updateTargetBpm(bpm: Int) = set(target, bpm)
    override suspend fun updateDefaultSpeedStrategy(strategy: DefaultSpeedStrategy) = set(strategyKey, strategy.name)
    override suspend fun updateDefaultPitchLock(enabled: Boolean) = set(pitch, enabled)
    override suspend fun updateMetronomeEnabled(enabled: Boolean) = set(metronome, enabled)
    override suspend fun updateSongVolume(volume: Float) = set(songVolume, volume)
    override suspend fun updateMetronomeVolume(volume: Float) = set(clickVolume, volume)
    override suspend fun updateMetronomeSound(sound: MetronomeSound) = set(soundKey, sound.name)
    override suspend fun updateAccentPattern(pattern: AccentPattern) = set(patternKey, pattern.name)
}
