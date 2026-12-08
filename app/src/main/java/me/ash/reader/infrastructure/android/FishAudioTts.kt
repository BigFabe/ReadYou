package me.ash.reader.infrastructure.android

import android.media.AudioAttributes
import android.media.MediaPlayer
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import me.ash.reader.infrastructure.preference.FishAudioPreference
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.executeAsync
import org.json.JSONObject

class FishAudioException(val code: Int, message: String) : IOException("$code: $message") {
    /** Rate limits and server errors are worth another try, auth or payment errors are not. */
    val isRetryable: Boolean
        get() = code == 408 || code == 429 || code >= 500
}

/** Minimal client for the Fish Audio text-to-speech endpoint, see https://docs.fish.audio */
object FishAudioTts {

    private const val ENDPOINT = "https://api.fish.audio/v1/tts"

    // Dedicated client: the app-wide one trusts all certificates, which must not see the API key.
    // No call timeout: long chunks on the free model take several minutes, but keep streaming.
    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .build()
    }

    /** [synthesize] with up to [retries] further attempts on rate limits, server or network errors. */
    suspend fun synthesizeWithRetry(
        config: FishAudioPreference,
        referenceId: String?,
        text: String,
        out: File,
        retries: Int = 2,
    ): File {
        var attempt = 0
        while (true) {
            try {
                return synthesize(config, referenceId, text, out)
            } catch (e: IOException) {
                val retryable = e !is FishAudioException || e.isRetryable
                if (!retryable || attempt >= retries) throw e
                attempt++
                delay(5_000L * attempt)
            }
        }
    }

    /**
     * Synthesizes [text] as MP3 into [out] using the voice [referenceId] (null: Fish Audio's default
     * voice). Cancelling the coroutine cancels the request.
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
        val request =
            Request.Builder()
                .url(ENDPOINT)
                .header("Authorization", "Bearer ${config.apiKey.trim()}")
                .header("model", config.model)
                .post(json.toString().toRequestBody("application/json".toMediaType()))
                .build()

        httpClient.newCall(request).executeAsync().use { response ->
            if (!response.isSuccessful) {
                val body = withContext(Dispatchers.IO) { runCatching { response.body.string() } }
                val message =
                    body.getOrNull()?.let { runCatching { JSONObject(it).optString("message") }.getOrNull() }
                        ?.takeIf { it.isNotBlank() }
                        ?: response.message.ifBlank { "HTTP ${response.code}" }
                throw FishAudioException(response.code, message)
            }
            withContext(Dispatchers.IO) {
                out.outputStream().use { response.body.byteStream().copyTo(it) }
            }
        }
        return out
    }

    /** Plays [file] and suspends until playback finished. Cancelling stops playback. */
    suspend fun play(file: File) =
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                val player = MediaPlayer()
                val released = AtomicBoolean(false)
                fun release() {
                    if (released.compareAndSet(false, true)) {
                        runCatching { player.stop() }
                        player.release()
                    }
                }

                cont.invokeOnCancellation { release() }
                try {
                    player.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    player.setOnCompletionListener {
                        release()
                        if (cont.isActive) cont.resume(Unit)
                    }
                    player.setOnErrorListener { _, what, extra ->
                        release()
                        if (cont.isActive) cont.resumeWithException(IOException("MediaPlayer error $what/$extra"))
                        true
                    }
                    player.setOnPreparedListener { if (!released.get()) it.start() }
                    player.setDataSource(file.path)
                    player.prepareAsync()
                } catch (e: Exception) {
                    release()
                    if (cont.isActive) cont.resumeWithException(e)
                }
            }
        }

    /**
     * Splits plain text into request-sized chunks along paragraph and sentence boundaries. The first
     * chunks follow [leadingChunkLengths] and are short so playback starts quickly; the rest are up
     * to [maxChunkLength] long and are generated while earlier ones play.
     */
    fun splitIntoChunks(
        text: String,
        leadingChunkLengths: List<Int> = listOf(300, 600),
        maxChunkLength: Int = 1000,
    ): List<String> {
        val pieces =
            text.replace('￼', ' ') // image placeholders from Html.fromHtml
                .split('\n')
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .flatMap { splitLongParagraph(it, maxChunkLength) }

        val chunks = mutableListOf<String>()
        val current = StringBuilder()
        for (piece in pieces) {
            val limit = minOf(leadingChunkLengths.getOrNull(chunks.size) ?: maxChunkLength, maxChunkLength)
            if (current.isNotEmpty() && current.length + 1 + piece.length > limit) {
                chunks += current.toString()
                current.clear()
            }
            if (current.isNotEmpty()) current.append('\n')
            current.append(piece)
        }
        if (current.isNotEmpty()) chunks += current.toString()
        return chunks
    }

    private val sentenceEnd = Regex("(?<=[.!?…。！？])\\s+")

    private fun splitLongParagraph(paragraph: String, maxLength: Int): List<String> {
        if (paragraph.length <= maxLength) return listOf(paragraph)
        return paragraph.split(sentenceEnd).flatMap { sentence ->
            if (sentence.length <= maxLength) listOf(sentence)
            else sentence.chunkedAtSpaces(maxLength)
        }
    }

    private fun String.chunkedAtSpaces(maxLength: Int): List<String> {
        val result = mutableListOf<String>()
        var rest = this
        while (rest.length > maxLength) {
            val cut = rest.lastIndexOf(' ', maxLength).takeIf { it > 0 } ?: maxLength
            result += rest.substring(0, cut).trim()
            rest = rest.substring(cut).trim()
        }
        if (rest.isNotBlank()) result += rest
        return result
    }
}
