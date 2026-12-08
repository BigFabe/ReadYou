package me.ash.reader.infrastructure.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FishAudioTtsTest {

    @Test
    fun `blank lines and image placeholders are dropped`() {
        val chunks = FishAudioTts.splitIntoChunks("Hello.\n\n￼\n  \nWorld.")
        assertEquals(listOf("Hello.\nWorld."), chunks)
    }

    @Test
    fun `leading chunks are short and later chunks respect the max length`() {
        val paragraph = "This is a sentence with some words in it."
        val text = List(100) { paragraph }.joinToString("\n")

        val chunks =
            FishAudioTts.splitIntoChunks(
                text,
                leadingChunkLengths = listOf(100, 200),
                maxChunkLength = 500,
            )

        assertTrue(chunks[0].length <= 100)
        assertTrue(chunks[1].length in 101..200)
        assertTrue(chunks[2].length > 200)
        assertTrue(chunks.all { it.length <= 500 })
        assertEquals(text, chunks.joinToString("\n"))
    }

    @Test
    fun `long paragraphs are split at sentences and then at spaces`() {
        val sentence = "word ".repeat(60).trim() + "."
        val chunks = FishAudioTts.splitIntoChunks(sentence + " " + sentence, maxChunkLength = 100)

        assertTrue(chunks.all { it.length <= 100 })
        assertEquals(
            (sentence + " " + sentence).split(" ").filter { it.isNotBlank() },
            chunks.joinToString(" ").split(Regex("\\s+")),
        )
    }
}
