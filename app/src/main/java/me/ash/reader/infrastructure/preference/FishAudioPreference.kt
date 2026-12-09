package me.ash.reader.infrastructure.preference

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import me.ash.reader.infrastructure.preference.CloudTtsPreference.Companion.float
import me.ash.reader.infrastructure.preference.CloudTtsPreference.Companion.parallelRequests
import me.ash.reader.infrastructure.preference.CloudTtsPreference.Companion.string
import me.ash.reader.ui.ext.DataStoreKey
import me.ash.reader.ui.ext.dataStore
import me.ash.reader.ui.ext.put

/**
 * Configuration for the Fish Audio text-to-speech API (https://docs.fish.audio).
 *
 * @param apiKey API key from https://fish.audio/app/api-keys/
 * @param voices voices to choose from, empty for Fish Audio's default voice
 * @param model TTS model, sent as the `model` header
 * @param speed speaking rate, 0.5 – 2.0
 */
data class FishAudioPreference(
    override val apiKey: String,
    override val voices: List<TtsVoice>,
    val model: String,
    override val speed: Float,
    override val parallelRequests: Int,
) : Preference(), CloudTtsPreference {

    override val isConfigured: Boolean
        get() = apiKey.isNotBlank()

    // Long chunks are fine; per-request overhead (~55 s on the free model) favors fewer of them.
    override val maxChunkLength: Int
        get() = 1000

    override fun put(context: Context, scope: CoroutineScope) {
        scope.launch {
            context.dataStore.put(DataStoreKey.fishAudioApiKey, apiKey.trim())
            context.dataStore.put(DataStoreKey.fishAudioVoices, CloudTtsPreference.encodeVoices(voices))
            context.dataStore.put(DataStoreKey.fishAudioModel, model)
            context.dataStore.put(DataStoreKey.fishAudioSpeed, speed)
            context.dataStore.put(DataStoreKey.fishAudioParallelRequests, parallelRequests)
        }
    }

    companion object {
        const val DEFAULT_MODEL = "s3-pro"

        val models = listOf("s3-pro", "s3-pro-free", "s2.1-pro", "s2-pro", "s1")

        val default = FishAudioPreference(
            apiKey = "",
            voices = emptyList(),
            model = DEFAULT_MODEL,
            speed = 1.0f,
            parallelRequests = 4,
        )

        fun fromPreferences(preferences: Preferences) =
            FishAudioPreference(
                apiKey = preferences.string(DataStoreKey.fishAudioApiKey) ?: default.apiKey,
                voices = CloudTtsPreference.decodeVoices(preferences.string(DataStoreKey.fishAudioVoices))
                    ?: default.voices,
                model = preferences.string(DataStoreKey.fishAudioModel)?.takeIf { it.isNotBlank() }
                    ?: default.model,
                speed = preferences.float(DataStoreKey.fishAudioSpeed) ?: default.speed,
                parallelRequests = preferences.parallelRequests(DataStoreKey.fishAudioParallelRequests)
                    ?: default.parallelRequests,
            )
    }
}
