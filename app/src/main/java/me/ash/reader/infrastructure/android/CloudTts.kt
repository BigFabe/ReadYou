package me.ash.reader.infrastructure.android

import android.media.AudioAttributes
import android.media.MediaPlayer
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.executeAsync
import org.json.JSONObject

/** An HTTP error response from a text-to-speech server. */
class TtsHttpException(val code: Int, message: String) : IOException("$code: $message") {
    /** Rate limits and server errors are worth another try, auth or payment errors are not. */
    val isRetryable: Boolean
        get() = code == 408 || code == 429 || code >= 500
}

/** Shared plumbing of the cloud text-to-speech engines: HTTP, retries, chunking and playback. */
object CloudTts {

    // Dedicated client: the app-wide one trusts all certificates, which must not see API keys.
    // No call timeout: long chunks on slow models take several minutes, but keep streaming.
    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Posts [json] to [url] and writes the audio response into [out]. Cancelling the coroutine
     * cancels the request.
     */
    suspend fun postForAudio(
        url: String,
        json: JSONObject,
        out: File,
        headers: Map<String, String> = emptyMap(),
    ): File {
        val request =
            Request.Builder()
                .url(url)
                .apply { headers.forEach { (name, value) -> header(name, value) } }
                .post(json.toString().toRequestBody("application/json".toMediaType()))
                .build()

        httpClient.newCall(request).executeAsync().use { response ->
            if (!response.isSuccessful) {
                val body = withContext(Dispatchers.IO) { runCatching { response.body.string() } }
                val message =
                    body.getOrNull()?.let(::errorMessage)
                        ?: response.message.ifBlank { "HTTP ${response.code}" }
                throw TtsHttpException(response.code, message)
            }
            if (response.body.contentType()?.subtype == "json") {
                // Some servers answer errors with 200 and a JSON body.
                val body = withContext(Dispatchers.IO) { response.body.string() }
                throw IOException(errorMessage(body) ?: "Expected audio, got JSON")
            }
            withContext(Dispatchers.IO) {
                out.outputStream().use { response.body.byteStream().copyTo(it) }
            }
        }
        return out
    }

    /** GETs [url] and returns the response body; non-2xx responses throw [TtsHttpException]. */
    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): String {
        val request =
            Request.Builder()
                .url(url)
                .apply { headers.forEach { (name, value) -> header(name, value) } }
                .build()
        return httpClient.newCall(request).executeAsync().use { response ->
            val body = withContext(Dispatchers.IO) { response.body.string() }
            if (!response.isSuccessful) {
                throw TtsHttpException(
                    response.code,
                    errorMessage(body) ?: response.message.ifBlank { "HTTP ${response.code}" },
                )
            }
            body
        }
    }

    /**
     * The message of a JSON error body: Fish Audio `{"message"}`, OpenAI `{"error":{"message"}}`
     * or FastAPI `{"detail"}`.
     */
    internal fun errorMessage(body: String): String? =
        runCatching {
                val json = JSONObject(body)
                json.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
                    ?: json.optString("message").takeIf { it.isNotBlank() }
                    ?: json.opt("detail")?.toString()?.takeIf { it.isNotBlank() }
            }
            .getOrNull()

    /** Runs [request] with up to [retries] further attempts on rate limits, server or network errors. */
    suspend fun <T> withRetry(retries: Int = 2, request: suspend () -> T): T {
        var attempt = 0
        while (true) {
            try {
                return request()
            } catch (e: IOException) {
                val retryable = e !is TtsHttpException || e.isRetryable
                if (!retryable || attempt >= retries) throw e
                attempt++
                delay(5_000L * attempt)
            }
        }
    }

    /** Plays [file] and suspends until playback finished. Cancelling stops playback. */
    /**
     * Plays [file] and returns when it has finished. While [paused] is true, playback is held and
     * picks up where it stopped once it turns false again.
     */
    suspend fun play(file: File, paused: StateFlow<Boolean>) =
        withContext(Dispatchers.Main) {
            val player = MediaPlayer()
            // Only touched on the main thread.
            var prepared = false
            var released = false
            fun release() {
                if (!released) {
                    released = true
                    runCatching { player.stop() }
                    player.release()
                }
            }

            val pauseWatcher = launch {
                paused.collect { isPaused ->
                    if (prepared && !released) {
                        if (isPaused) player.pause() else player.start()
                    }
                }
            }
            try {
                suspendCancellableCoroutine { cont ->
                    player.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    player.setOnCompletionListener { if (cont.isActive) cont.resume(Unit) }
                    player.setOnErrorListener { _, what, extra ->
                        if (cont.isActive) {
                            cont.resumeWithException(IOException("MediaPlayer error $what/$extra"))
                        }
                        true
                    }
                    player.setOnPreparedListener {
                        if (!released) {
                            prepared = true
                            if (!paused.value) it.start()
                        }
                    }
                    player.setDataSource(file.path)
                    player.prepareAsync()
                }
            } finally {
                pauseWatcher.cancel()
                release()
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
