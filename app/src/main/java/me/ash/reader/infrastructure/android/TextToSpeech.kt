package me.ash.reader.infrastructure.android

import android.content.Context
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.Html
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextLanguage
import androidx.annotation.RequiresApi
import androidx.core.content.getSystemService
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import me.ash.reader.R
import me.ash.reader.infrastructure.di.ApplicationScope
import me.ash.reader.infrastructure.preference.CloudTtsPreference
import me.ash.reader.infrastructure.preference.FishAudioPreference
import me.ash.reader.infrastructure.preference.OpenAiTtsPreference
import me.ash.reader.infrastructure.preference.TtsEnginePreference
import me.ash.reader.infrastructure.preference.TtsVoice
import me.ash.reader.ui.ext.dataStore
import me.ash.reader.ui.ext.showToast
import me.ash.reader.ui.ext.showToastSuspend
import timber.log.Timber
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TextToSpeechManager @Inject constructor(
    @ApplicationContext
    private val context: Context,
    @ApplicationScope
    private val coroutineScope: CoroutineScope
) {


    private val _stateFlow = MutableStateFlow<State>(State.Idle)
    val stateFlow = _stateFlow.asStateFlow()

    var state
        get() = stateFlow.value
        private set(value) {
            _stateFlow.value = value
        }

    private val _pausedFlow = MutableStateFlow(false)
    /** Whether the current reading is paused, e.g. from the notification or by another app's audio. */
    val pausedFlow = _pausedFlow.asStateFlow()

    private val _titleFlow = MutableStateFlow<String?>(null)
    /** Title of what is being read, shown in the playback notification. */
    val titleFlow = _titleFlow.asStateFlow()

    @Volatile private var systemTtsInitFailed = false

    /** Paragraphs of the current system-engine reading, kept so a pause can resume from them. */
    @Volatile private var systemSegments: List<String> = emptyList()

    private val tts: TextToSpeech = initTts()

    @Volatile private var cloudJob: Job? = null

    private fun initTts(): TextToSpeech {
        return TextToSpeech(context, TextToSpeech.OnInitListener {
            when (it) {
                TextToSpeech.SUCCESS -> {}
                else -> {
                    // Don't block the UI in an error state: a cloud engine may still work.
                    systemTtsInitFailed = true
                    Timber.e("TextToSpeech initialization failed $it")
                }
            }
        })
    }

    sealed interface State {
        object Idle : State
        object Preparing : State
        class Reading(val current: Int, val total: Int) : State {
            val progress: Float
                get() = current.toFloat() / total
        }

        object Error : State
    }


    /**
     * Reads [htmlContent] aloud with the engine chosen in the settings. [voice] selects the voice of
     * a cloud engine; without it, the first configured voice (or the engine's default) is used.
     * [title] is shown in the playback notification.
     */
    fun readHtml(htmlContent: String, voice: TtsVoice? = null, title: String? = null) {
        coroutineScope.launch {
            val plainText = Html.fromHtml(htmlContent, Html.FROM_HTML_MODE_LEGACY).toString()
            val preferences = context.dataStore.data.first()
            when (TtsEnginePreference.fromPreferences(preferences)) {
                TtsEnginePreference.System ->
                    if (systemTtsInitFailed) {
                        context.showToastSuspend(context.getString(R.string.system_tts_unavailable))
                    } else {
                        readText(plainText, title)
                    }

                TtsEnginePreference.FishAudio -> {
                    val config = FishAudioPreference.fromPreferences(preferences)
                    val voiceId = (voice ?: config.voices.firstOrNull())?.id
                    withContext(Dispatchers.Main) {
                        readTextWithCloudEngine(plainText, title, config) { text, out ->
                            FishAudioTts.synthesize(config, voiceId, text, out)
                        }
                    }
                }

                TtsEnginePreference.OpenAiCompatible -> {
                    val config = OpenAiTtsPreference.fromPreferences(preferences)
                    val voiceId = (voice ?: config.voices.firstOrNull())?.id
                    withContext(Dispatchers.Main) {
                        readTextWithCloudEngine(plainText, title, config) { text, out ->
                            OpenAiTts.synthesize(config, voiceId, text, out)
                        }
                    }
                }
            }
        }
    }

    /**
     * Splits [text] into chunks, has [synthesize] turn them into audio files and plays those in
     * order, with [CloudTtsPreference.parallelRequests] chunks generated at the same time.
     */
    private fun readTextWithCloudEngine(
        text: String,
        title: String?,
        config: CloudTtsPreference,
        synthesize: suspend (text: String, out: File) -> File,
    ) {
        stop()

        if (!config.isConfigured) {
            context.showToast(context.getString(R.string.tts_not_configured))
            return
        }

        val chunks = CloudTts.splitIntoChunks(text, maxChunkLength = config.maxChunkLength)
        if (chunks.isEmpty()) return
        val total = chunks.size
        state = State.Reading(0, total)
        startPlaybackService(title)

        cloudJob =
            coroutineScope.launch {
                // One directory per session, so a cancelled session can't delete a new one's files.
                val dir = File(context.cacheDir, "tts/${System.nanoTime()}").apply { mkdirs() }
                try {
                    // Contains failures of the requests below instead of cancelling the outer job.
                    kotlinx.coroutines.coroutineScope {
                        // Request every chunk up front, in order, with a fixed number in flight, so
                        // generation runs continuously instead of waiting for playback to advance.
                        val permits = Semaphore(config.parallelRequests)
                        val files =
                            chunks.mapIndexed { i, chunk ->
                                // UNDISPATCHED: queue for a permit right away, keeping chunk order.
                                async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                                    permits.withPermit {
                                        CloudTts.withRetry { synthesize(chunk, File(dir, "$i.mp3")) }
                                    }
                                }
                            }

                        for ((index, file) in files.withIndex()) {
                            val audio = file.await()
                            pausedFlow.first { !it }
                            state = State.Reading(index + 1, total)
                            CloudTts.play(audio, pausedFlow)
                            audio.delete()
                        }
                    }
                    state = State.Idle
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "Cloud text-to-speech failed")
                    state = State.Idle
                    withContext(Dispatchers.Main) {
                        context.showToast(
                            context.getString(R.string.read_aloud_failed, e.message ?: e.toString())
                        )
                    }
                } finally {
                    dir.deleteRecursively()
                }
            }
    }

    private fun readText(text: String, title: String?) {
        stop()

        if (state != State.Idle) return

        state = State.Preparing

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tts.language =
                context.detectLocaleFromText(text.take(text.lastIndex.coerceAtMost(500)))
                    .firstOrNull()?.locale
        }

        val textSegments = text.split("\n").filterNot { it.isBlank() }
        if (textSegments.isEmpty()) {
            state = State.Idle
            return
        }
        systemSegments = textSegments
        val total = textSegments.size
        state = State.Reading(0, total)
        startPlaybackService(title)

        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                state = State.Reading(utteranceId?.toIntOrNull() ?: 0, total)
            }

            override fun onDone(utteranceId: String?) {
                val index = utteranceId?.toIntOrNull() ?: 0
                val cur = state
                if (cur is State.Reading && index >= cur.total) {
                    state = State.Idle
                }
            }

            override fun onError(utteranceId: String?) {
                state = State.Error
            }
        })

        speakSystemSegments(from = 0)
    }

    /** Queues the paragraphs from index [from] on; utterance IDs are the 1-based paragraph numbers. */
    private fun speakSystemSegments(from: Int) {
        systemSegments.forEachIndexed { index, text ->
            if (index >= from) {
                tts.speak(text, TextToSpeech.QUEUE_ADD, null, (index + 1).toString())
            }
        }
    }

    private fun startPlaybackService(title: String?) {
        _titleFlow.value = title
        _pausedFlow.value = false
        ReadAloudService.start(context)
    }

    fun pause() {
        val cur = state
        if (cur !is State.Reading || _pausedFlow.value) return
        _pausedFlow.value = true
        // The system engine can't pause: stop it and start over at the current paragraph later.
        if (cloudJob == null) tts.stop()
    }

    fun resume() {
        val cur = state
        if (cur !is State.Reading || !_pausedFlow.value) return
        _pausedFlow.value = false
        if (cloudJob == null) speakSystemSegments(from = (cur.current - 1).coerceAtLeast(0))
    }

    fun stop() {
        cloudJob?.cancel()
        cloudJob = null
        tts.stop()
        systemSegments = emptyList()
        _pausedFlow.value = false
        state = State.Idle
    }
}

@RequiresApi(Build.VERSION_CODES.Q)
private fun Context.detectLocaleFromText(
    text: CharSequence,
    minConfidence: Float = 80.0f,
): Sequence<LocaleWithConfidence> {
    val textClassificationManager =
        getSystemService<TextClassificationManager>() ?: return emptySequence()
    val textClassifier = textClassificationManager.textClassifier

    val textRequest = TextLanguage.Request.Builder(text).build()
    val detectedLanguage = textClassifier.detectLanguage(textRequest)

    return sequence {
        for (i in 0 until detectedLanguage.localeHypothesisCount) {
            val localeDetected = detectedLanguage.getLocale(i)
            val confidence = detectedLanguage.getConfidenceScore(localeDetected) * 100.0f
            if (confidence >= minConfidence) {
                yield(
                    LocaleWithConfidence(
                        locale = localeDetected.toLocale(),
                        confidence = confidence,
                    ),
                )
            }
        }
    }
}

data class LocaleWithConfidence(
    val locale: Locale,
    val confidence: Float,
)