package me.ash.reader.infrastructure.android

import me.ash.reader.infrastructure.preference.TtsVoice
import org.junit.Assert.assertEquals
import org.junit.Test

class OpenAiTtsTest {

    // Shape of Unsloth Studio's GET /v1/models, trimmed.
    private val unslothModels =
        """
        {"object":"list","data":[
          {"id":"unsloth/orpheus-3b-0.1-ft","object":"model","task":"text-to-speech",
           "audio_workflows":["speak"],"parallel_slots":1,"loaded":true},
          {"id":"openai/whisper-small","object":"model","task":"automatic-speech-recognition",
           "audio_workflows":["transcribe"],"loaded":false},
          {"id":"audio-cpp/audio.cpp-gguf/Kokoro-82M-GGUF","object":"model","task":"text-to-speech",
           "audio_workflows":["speak"],"loaded":false},
          {"id":"unsloth/some-llm-GGUF","object":"model","loaded":false,"quant":"Q4_K_M"}
        ]}
        """

    @Test
    fun `only speech models are kept when the server tags tasks`() {
        assertEquals(
            listOf(
                OpenAiTts.ServerModel("unsloth/orpheus-3b-0.1-ft", loaded = true),
                OpenAiTts.ServerModel("audio-cpp/audio.cpp-gguf/Kokoro-82M-GGUF", loaded = false),
            ),
            OpenAiTts.parseModels(unslothModels),
        )
    }

    @Test
    fun `all models are kept when the server doesn't tag tasks`() {
        val openAi = """{"object":"list","data":[{"id":"tts-1"},{"id":"gpt-4o-mini-tts"}]}"""
        assertEquals(listOf("tts-1", "gpt-4o-mini-tts"), OpenAiTts.parseModels(openAi).map { it.id })
    }

    @Test
    fun `speakers of the loaded model come from Unsloth's status`() {
        val status =
            """
            {"is_audio":true,"audio_options":[
              {"name":"temperature","type":"float"},
              {"name":"voice","type":"enum","values":["tara","leah"],"default":null}
            ]}
            """
        assertEquals(
            listOf(TtsVoice("Tara", "tara"), TtsVoice("Leah", "leah")),
            OpenAiTts.parseLoadedModelSpeakers(status),
        )
        assertEquals(emptyList<TtsVoice>(), OpenAiTts.parseLoadedModelSpeakers("""{"is_audio":false}"""))
    }

    @Test
    fun `saved voices are read as IDs or objects`() {
        assertEquals(emptyList<TtsVoice>(), OpenAiTts.parseSavedVoices("""{"voices":[]}"""))
        assertEquals(
            listOf(TtsVoice("af_bella", "af_bella"), TtsVoice("bm_george", "bm_george")),
            OpenAiTts.parseSavedVoices("""{"voices":["af_bella","bm_george"]}"""),
        )
        assertEquals(
            listOf(TtsVoice("My clone", "v_1"), TtsVoice("v_2", "v_2")),
            OpenAiTts.parseSavedVoices("""{"voices":[{"id":"v_1","name":"My clone"},{"id":"v_2"}]}"""),
        )
    }

    @Test
    fun `API base is derived from the endpoint`() {
        assertEquals("https://tts.example.com/v1", OpenAiTts.apiBase("tts.example.com"))
        assertEquals("https://tts.example.com/v1", OpenAiTts.apiBase("https://tts.example.com/v1/audio/speech"))
    }

    @Test
    fun `downloaded speech models come from Unsloth's local models`() {
        val local =
            """
            {"models_dir":"/models","models":[
              {"id":"unsloth/orpheus-3b-0.1-ft","task":"text-to-speech","partial":false},
              {"id":"unsloth/half-downloaded-tts","task":"text-to-speech","partial":true},
              {"id":"unsloth/some-llm-GGUF","task":"text-generation","partial":false},
              {"id":"Systran/faster-whisper-medium","task":null,"partial":false}
            ]}
            """
        assertEquals(listOf("unsloth/orpheus-3b-0.1-ft"), OpenAiTts.parseLocalSpeechModels(local))
    }

    @Test
    fun `a model is loaded only if a load-aware server says so`() {
        val unsloth = OpenAiTts.parseModels(unslothModels)
        assertEquals(true, OpenAiTts.isLoaded(unsloth, "unsloth/orpheus-3b-0.1-ft"))
        assertEquals(false, OpenAiTts.isLoaded(unsloth, "audio-cpp/audio.cpp-gguf/Kokoro-82M-GGUF"))
        // Unsloth lists downloaded models only while they're loaded.
        assertEquals(false, OpenAiTts.isLoaded(unsloth, "unsloth/not-listed-tts"))
        assertEquals(true, OpenAiTts.isLoaded(unsloth, ""))

        val openAi = OpenAiTts.parseModels("""{"object":"list","data":[{"id":"tts-1"}]}""")
        assertEquals(true, OpenAiTts.isLoaded(openAi, "tts-1"))
        assertEquals(true, OpenAiTts.isLoaded(openAi, "gpt-4o-mini-tts"))
    }
}
