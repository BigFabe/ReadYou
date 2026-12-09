package me.ash.reader.infrastructure.preference

import androidx.datastore.preferences.core.Preferences
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.ash.reader.ui.ext.DataStoreKey

/**
 * A voice of a cloud text-to-speech engine. Voices are usually bound to a language, so users keep
 * a list of them and pick one before playback.
 *
 * @param name user-chosen label, e.g. "German – Anna"
 * @param id the engine's ID for the voice (Fish Audio `reference_id`, OpenAI `voice`)
 */
@Serializable data class TtsVoice(val name: String, val id: String)

/** Settings shared by the cloud text-to-speech engines. */
interface CloudTtsPreference {
    val apiKey: String
    val voices: List<TtsVoice>
    val speed: Float

    /**
     * Chunks generated at the same time. Slow engines (Fish Audio's free model waits ~55 s per
     * request and generates slower than real time) only keep up with several requests in flight;
     * 1 means one request after another.
     */
    val parallelRequests: Int

    /**
     * Longest text sent in one request. Some models cut off long input, e.g. Orpheus after ~25 s of
     * audio, and reverse proxies may time out on long generations.
     */
    val maxChunkLength: Int

    /** Whether everything needed for a request is set. */
    val isConfigured: Boolean

    /** Whether the user has to pick a voice before playback starts. */
    val needsVoiceSelection: Boolean
        get() = voices.size > 1

    companion object {
        val speeds = listOf(0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
        val parallelRequestOptions = listOf(1, 2, 3, 4, 6)
        val maxChunkLengthOptions = listOf(150, 200, 300, 500, 1000, 2000)

        private val json = Json { ignoreUnknownKeys = true }

        fun encodeVoices(voices: List<TtsVoice>): String = json.encodeToString(voices)

        fun decodeVoices(value: String?): List<TtsVoice>? =
            value?.let { runCatching { json.decodeFromString<List<TtsVoice>>(it) }.getOrNull() }

        internal fun Preferences.string(name: String): String? =
            this[DataStoreKey.keys[name]?.key as Preferences.Key<String>]

        internal fun Preferences.float(name: String): Float? =
            this[DataStoreKey.keys[name]?.key as Preferences.Key<Float>]

        internal fun Preferences.parallelRequests(name: String): Int? =
            this[DataStoreKey.keys[name]?.key as Preferences.Key<Int>]
                ?.coerceIn(1, parallelRequestOptions.max())
    }
}

/** The settings of the selected cloud engine, null for the system engine. */
val Settings.cloudTts: CloudTtsPreference?
    get() =
        when (ttsEngine) {
            TtsEnginePreference.System -> null
            TtsEnginePreference.FishAudio -> fishAudio
            TtsEnginePreference.OpenAiCompatible -> openAiTts
        }
