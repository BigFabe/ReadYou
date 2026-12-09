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
}
