package me.ash.reader.infrastructure.preference

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import me.ash.reader.R
import me.ash.reader.ui.ext.DataStoreKey
import me.ash.reader.ui.ext.DataStoreKey.Companion.ttsEngine
import me.ash.reader.ui.ext.dataStore
import me.ash.reader.ui.ext.put

sealed class TtsEnginePreference(val value: Int) : Preference() {
    /** The Android system text-to-speech engine. */
    object System : TtsEnginePreference(0)

    /** Cloud voices from https://fish.audio, requires an API key. */
    object FishAudio : TtsEnginePreference(1)

    /** Any server with an OpenAI-compatible speech endpoint, e.g. a self-hosted one. */
    object OpenAiCompatible : TtsEnginePreference(2)

    override fun put(context: Context, scope: CoroutineScope) {
        scope.launch { context.dataStore.put(DataStoreKey.ttsEngine, value) }
    }

    fun toDesc(context: Context): String =
        when (this) {
            System -> context.getString(R.string.tts_engine_system)
            FishAudio -> context.getString(R.string.tts_engine_fish_audio)
            OpenAiCompatible -> context.getString(R.string.tts_engine_openai_compatible)
        }

    companion object {
        val default: TtsEnginePreference = System
        val values = listOf(System, FishAudio, OpenAiCompatible)

        fun fromPreferences(preferences: Preferences): TtsEnginePreference =
            when (preferences[DataStoreKey.keys[ttsEngine]?.key as Preferences.Key<Int>]) {
                1 -> FishAudio
                2 -> OpenAiCompatible
                else -> System
            }
    }
}
