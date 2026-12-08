package me.ash.reader.infrastructure.preference

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.ash.reader.ui.ext.DataStoreKey
import me.ash.reader.ui.ext.dataStore
import me.ash.reader.ui.ext.put

/**
 * A Fish Audio voice model. Voices are bound to a language, so users keep a list of them and pick
 * one before playback.
 *
 * @param name user-chosen label, e.g. "German – Anna"
 * @param id the voice model's ID on fish.audio, sent as `reference_id`
 */
@Serializable
data class FishAudioVoice(val name: String, val id: String)

/**
 * Configuration for the Fish Audio text-to-speech API (https://docs.fish.audio).
 *
 * @param apiKey API key from https://fish.audio/app/api-keys/
 * @param voices voices to choose from, empty for Fish Audio's default voice
 * @param model TTS model, sent as the `model` header
 * @param speed speaking rate, 0.5 – 2.0
 * @param parallelRequests chunks generated at the same time. Fish Audio's free model waits ~55 s
 *   per request and generates slower than real time, so playback only keeps up with several
 *   requests in flight; 1 means one request after another, with long pauses between chunks.
 */
data class FishAudioPreference(
    val apiKey: String,
    val voices: List<FishAudioVoice>,
    val model: String,
    val speed: Float,
    val parallelRequests: Int,
) : Preference() {

    val isConfigured: Boolean
        get() = apiKey.isNotBlank()

    /** Whether the user has to pick a voice before playback starts. */
    val needsVoiceSelection: Boolean
        get() = voices.size > 1

    override fun put(context: Context, scope: CoroutineScope) {
        scope.launch {
            context.dataStore.put(DataStoreKey.fishAudioApiKey, apiKey.trim())
            context.dataStore.put(DataStoreKey.fishAudioVoices, json.encodeToString(voices))
            context.dataStore.put(DataStoreKey.fishAudioModel, model)
            context.dataStore.put(DataStoreKey.fishAudioSpeed, speed)
            context.dataStore.put(DataStoreKey.fishAudioParallelRequests, parallelRequests)
        }
    }

    companion object {
        const val DEFAULT_MODEL = "s3-pro"

        val models = listOf("s3-pro", "s3-pro-free", "s2.1-pro", "s2-pro", "s1")
        val speeds = listOf(0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
        val parallelRequestOptions = listOf(1, 2, 3, 4, 6)

        private val json = Json { ignoreUnknownKeys = true }

        val default = FishAudioPreference(
            apiKey = "",
            voices = emptyList(),
            model = DEFAULT_MODEL,
            speed = 1.0f,
            parallelRequests = 4,
        )

        fun fromPreferences(preferences: Preferences): FishAudioPreference {
            fun string(name: String) =
                preferences[DataStoreKey.keys[name]?.key as Preferences.Key<String>]

            return FishAudioPreference(
                apiKey = string(DataStoreKey.fishAudioApiKey) ?: default.apiKey,
                voices = string(DataStoreKey.fishAudioVoices)
                    ?.let { runCatching { json.decodeFromString<List<FishAudioVoice>>(it) }.getOrNull() }
                    ?: default.voices,
                model = string(DataStoreKey.fishAudioModel)?.takeIf { it.isNotBlank() }
                    ?: default.model,
                speed = preferences[
                    DataStoreKey.keys[DataStoreKey.fishAudioSpeed]?.key as Preferences.Key<Float>
                ] ?: default.speed,
                parallelRequests = preferences[
                    DataStoreKey.keys[DataStoreKey.fishAudioParallelRequests]?.key
                        as Preferences.Key<Int>
                ]?.coerceIn(1, parallelRequestOptions.max()) ?: default.parallelRequests,
            )
        }
    }
}
