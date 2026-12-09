package me.ash.reader.infrastructure.android

import java.io.File
import me.ash.reader.infrastructure.preference.FishAudioPreference
import org.json.JSONObject

/** Client for the Fish Audio text-to-speech endpoint, see https://docs.fish.audio */
object FishAudioTts {

    private const val ENDPOINT = "https://api.fish.audio/v1/tts"

    /**
     * Synthesizes [text] as MP3 into [out] using the voice [referenceId] (null: Fish Audio's default
     * voice).
     */
    suspend fun synthesize(
        config: FishAudioPreference,
        referenceId: String?,
        text: String,
        out: File,
    ): File {
        val json =
            JSONObject().apply {
                put("text", text)
                if (!referenceId.isNullOrBlank()) put("reference_id", referenceId.trim())
                put("format", "mp3")
                put("mp3_bitrate", 128)
                put("latency", "balanced")
                put("prosody", JSONObject().put("speed", config.speed.toDouble()))
            }
        return CloudTts.postForAudio(
            ENDPOINT,
            json,
            out,
            headers = mapOf("Authorization" to "Bearer ${config.apiKey.trim()}", "model" to config.model),
        )
    }
}
