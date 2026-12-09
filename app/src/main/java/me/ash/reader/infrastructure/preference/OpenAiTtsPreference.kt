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
 * Configuration for any server with an OpenAI-compatible `POST /v1/audio/speech` endpoint, e.g.
 * OpenAI itself, Unsloth Studio, LocalAI or Kokoro-FastAPI.
 *
 * @param endpoint server URL; a base URL (`https://host`, `https://host/v1`) or the full speech URL
 * @param apiKey bearer token, empty if the server needs none
 * @param model model ID, empty to let the server choose
 * @param voices voices to choose from, empty for the server's default voice
 */
data class OpenAiTtsPreference(
    val endpoint: String,
    override val apiKey: String,
    val model: String,
    override val voices: List<TtsVoice>,
    override val speed: Float,
    override val parallelRequests: Int,
    override val maxChunkLength: Int,
) : Preference(), CloudTtsPreference {

    override val isConfigured: Boolean
        get() = endpoint.isNotBlank()

    override fun put(context: Context, scope: CoroutineScope) {
        scope.launch {
            context.dataStore.put(DataStoreKey.openAiTtsEndpoint, endpoint.trim())
            context.dataStore.put(DataStoreKey.openAiTtsApiKey, apiKey.trim())
            context.dataStore.put(DataStoreKey.openAiTtsModel, model.trim())
            context.dataStore.put(DataStoreKey.openAiTtsVoices, CloudTtsPreference.encodeVoices(voices))
            context.dataStore.put(DataStoreKey.openAiTtsSpeed, speed)
            context.dataStore.put(DataStoreKey.openAiTtsParallelRequests, parallelRequests)
            context.dataStore.put(DataStoreKey.openAiTtsMaxChunkLength, maxChunkLength)
        }
    }

    companion object {
        val default = OpenAiTtsPreference(
            endpoint = "",
            apiKey = "",
            model = "",
            voices = emptyList(),
            speed = 1.0f,
            // Self-hosted servers usually generate one request at a time; a second one in flight
            // keeps the next chunk ready without piling up work.
            parallelRequests = 2,
            maxChunkLength = 500,
        )

        fun fromPreferences(preferences: Preferences) =
            OpenAiTtsPreference(
                endpoint = preferences.string(DataStoreKey.openAiTtsEndpoint) ?: default.endpoint,
                apiKey = preferences.string(DataStoreKey.openAiTtsApiKey) ?: default.apiKey,
                model = preferences.string(DataStoreKey.openAiTtsModel) ?: default.model,
                voices = CloudTtsPreference.decodeVoices(preferences.string(DataStoreKey.openAiTtsVoices))
                    ?: default.voices,
                speed = preferences.float(DataStoreKey.openAiTtsSpeed) ?: default.speed,
                parallelRequests = preferences.parallelRequests(DataStoreKey.openAiTtsParallelRequests)
                    ?: default.parallelRequests,
                maxChunkLength = preferences[
                    DataStoreKey.keys[DataStoreKey.openAiTtsMaxChunkLength]?.key as Preferences.Key<Int>
                ]?.coerceAtLeast(50) ?: default.maxChunkLength,
            )
    }
}
