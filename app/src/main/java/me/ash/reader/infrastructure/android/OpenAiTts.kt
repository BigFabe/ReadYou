package me.ash.reader.infrastructure.android

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import me.ash.reader.infrastructure.preference.OpenAiTtsPreference
import me.ash.reader.infrastructure.preference.TtsVoice
import org.json.JSONObject

/**
 * Client for OpenAI-compatible speech endpoints (`POST /v1/audio/speech`), as offered by OpenAI,
 * Unsloth Studio, LocalAI, Kokoro-FastAPI and others.
 *
 * Models and voices are discovered where the server offers them: `GET /v1/models` (filtered to
 * speech models when the server says which are), downloaded speech models from Unsloth Studio's
 * `GET /api/models/local` (its `/v1/models` lists them only while loaded), the loaded model's
 * speakers from Unsloth Studio's `GET /v1/status`, and saved voices from `GET /v1/audio/voices`
 * (Unsloth Studio, Kokoro-FastAPI).
 */
object OpenAiTts {

    /**
     * The speech URL for a user-entered [endpoint]: a full `…/audio/speech` URL is used as is, a URL
     * ending in `/v1` gets `/audio/speech`, anything else `/v1/audio/speech`. A missing scheme
     * defaults to https.
     */
    fun speechUrl(endpoint: String): String {
        var url = endpoint.trim().trimEnd('/')
        if (!url.contains("://")) url = "https://$url"
        return when {
            url.endsWith("/audio/speech") -> url
            url.endsWith("/v1") -> "$url/audio/speech"
            else -> "$url/v1/audio/speech"
        }
    }

    /** The API root the speech URL lives under, e.g. `https://host/v1`. */
    fun apiBase(endpoint: String): String = speechUrl(endpoint).removeSuffix("/audio/speech")

    private fun authHeaders(config: OpenAiTtsPreference) =
        if (config.apiKey.isBlank()) emptyMap()
        else mapOf("Authorization" to "Bearer ${config.apiKey.trim()}")

    /** Synthesizes [text] as MP3 into [out] with [voice] (null: the server's default voice). */
    suspend fun synthesize(
        config: OpenAiTtsPreference,
        voice: String?,
        text: String,
        out: File,
    ): File {
        val json =
            JSONObject().apply {
                put("input", text)
                if (config.model.isNotBlank()) put("model", config.model.trim())
                if (!voice.isNullOrBlank()) put("voice", voice.trim())
                put("response_format", "mp3")
                // Only sent when changed: not every server supports it.
                if (config.speed != 1.0f) put("speed", config.speed.toDouble())
            }
        return CloudTts.postForAudio(speechUrl(config.endpoint), json, out, authHeaders(config))
    }

    /** The server root above the API base, e.g. `https://host` for `https://host/v1`. */
    private fun serverRoot(endpoint: String): String = apiBase(endpoint).removeSuffix("/v1")

    /**
     * IDs of the server's speech models, see [parseModels], followed by downloaded speech models
     * that Unsloth Studio doesn't list there while they aren't loaded.
     */
    suspend fun fetchModels(config: OpenAiTtsPreference): List<String> {
        val headers = authHeaders(config)
        val listed = parseModels(CloudTts.get("${apiBase(config.endpoint)}/models", headers))
        val downloaded =
            runCatching {
                    parseLocalSpeechModels(
                        CloudTts.get("${serverRoot(config.endpoint)}/api/models/local", headers)
                    )
                }
                // Not Unsloth Studio, or an older version: the standard list is all there is.
                .getOrDefault(emptyList())
        return (listed.map { it.id } + downloaded).distinct()
    }

    /**
     * Voices for [OpenAiTtsPreference.model]: built-in speakers when the server lists them for the
     * loaded model, plus saved voices. Servers like Unsloth Studio only list the speakers of the
     * loaded model; if another one is loaded, a tiny speech request loads the selected model first
     * (as reading aloud would).
     */
    suspend fun fetchVoices(config: OpenAiTtsPreference): VoiceDiscovery {
        val base = apiBase(config.endpoint)
        val headers = authHeaders(config)
        var lastError: Exception? = null
        var anySuccess = false
        suspend fun tryGet(path: String): String? =
            try {
                CloudTts.get("$base$path", headers).also { anySuccess = true }
            } catch (e: Exception) {
                lastError = e
                null
            }
        suspend fun selectedIsLoaded() =
            tryGet("/models")?.let { isLoaded(parseModels(it), config.model.trim()) } ?: true

        var loaded = selectedIsLoaded()
        if (!loaded) {
            val probe = File.createTempFile("tts-load", ".mp3")
            try {
                synthesize(config, voice = null, text = "Hi.", out = probe)
                loaded = selectedIsLoaded()
            } catch (e: Exception) {
                lastError = e
            } finally {
                probe.delete()
            }
        }
        val speakers =
            if (loaded) tryGet("/status")?.let(::parseLoadedModelSpeakers).orEmpty()
            else emptyList()
        val saved = tryGet("/audio/voices")?.let(::parseSavedVoices).orEmpty()

        if (!anySuccess) lastError?.let { throw it }
        return VoiceDiscovery(
            voices = (speakers + saved).distinctBy { it.id },
            modelNotLoaded = !loaded,
        )
    }

    /**
     * Whether [model] is loaded according to [models]. Servers that report no load state serve
     * every model; one that does but doesn't list [model] doesn't have it loaded (Unsloth Studio
     * lists unloaded downloaded models only in `/api/models/local`).
     */
    internal fun isLoaded(models: List<ServerModel>, model: String): Boolean {
        if (model.isBlank()) return true
        val listed = models.find { it.id == model }
        return listed?.loaded ?: models.none { it.loaded != null }
    }

    /**
     * @param modelNotLoaded the selected model isn't loaded on the server, so its built-in speakers
     *   couldn't be listed
     */
    data class VoiceDiscovery(val voices: List<TtsVoice>, val modelNotLoaded: Boolean)

    data class ServerModel(val id: String, val loaded: Boolean?)

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Models of an OpenAI `GET /v1/models` response. When the server tags models with a task (as
     * Unsloth Studio does), only speech models are kept; otherwise all are, as there's no telling.
     */
    fun parseModels(body: String): List<ServerModel> {
        val models =
            (json.parseToJsonElement(body).obj?.get("data") as? JsonArray).orEmpty().mapNotNull {
                it.obj
            }
        val tagged = models.any { "task" in it || "audio_workflows" in it }
        return models
            .filter { !tagged || it.isSpeechModel() }
            .mapNotNull { model ->
                model.string("id")?.let { ServerModel(it, model["loaded"]?.primitive?.booleanOrNull) }
            }
    }

    /**
     * Downloaded, complete speech models from Unsloth Studio's `GET /api/models/local`:
     * `{"models": [{"id": ..., "task": "text-to-speech", "partial": false}, ...]}`.
     */
    fun parseLocalSpeechModels(body: String): List<String> =
        (json.parseToJsonElement(body).obj?.get("models") as? JsonArray)
            .orEmpty()
            .mapNotNull { it.obj }
            .filter { it.isSpeechModel() && it["partial"]?.primitive?.booleanOrNull != true }
            .mapNotNull { it.string("id") }

    private fun JsonObject.isSpeechModel(): Boolean {
        val task = string("task").orEmpty().lowercase()
        val speechTask =
            task == "tts" || ("speech" in task && "recognition" !in task && "speech-to" !in task)
        val workflows = (this["audio_workflows"] as? JsonArray).orEmpty().mapNotNull { it.primitive?.contentOrNull }
        return speechTask || "speak" in workflows
    }

    /** Built-in speakers of the loaded model from Unsloth Studio's `GET /v1/status`. */
    fun parseLoadedModelSpeakers(body: String): List<TtsVoice> {
        val options = json.parseToJsonElement(body).obj?.get("audio_options") as? JsonArray
        val voiceOption = options.orEmpty().mapNotNull { it.obj }.find { it.string("name") == "voice" }
        return (voiceOption?.get("values") as? JsonArray).orEmpty().mapNotNull { value ->
            value.primitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let {
                TtsVoice(name = it.replaceFirstChar(Char::titlecase), id = it)
            }
        }
    }

    /**
     * Saved voices from `GET /v1/audio/voices`: `{"voices": [...]}` (or a bare array) of IDs
     * (Kokoro-FastAPI) or of objects with an `id` and optional `name` (Unsloth Studio).
     */
    fun parseSavedVoices(body: String): List<TtsVoice> {
        val root = json.parseToJsonElement(body)
        val voices = (root.obj?.get("voices") ?: root) as? JsonArray
        return voices.orEmpty().mapNotNull { voice ->
            voice.primitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { return@mapNotNull TtsVoice(it, it) }
            val obj = voice.obj ?: return@mapNotNull null
            val id = obj.string("id") ?: obj.string("voice_id") ?: return@mapNotNull null
            TtsVoice(name = obj.string("name")?.takeIf { it.isNotBlank() } ?: id, id = id)
        }
    }

    private val JsonElement.obj: JsonObject?
        get() = this as? JsonObject

    private val JsonElement.primitive: JsonPrimitive?
        get() = this as? JsonPrimitive

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
}
