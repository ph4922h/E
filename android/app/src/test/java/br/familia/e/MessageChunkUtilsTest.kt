package br.familia.e

import br.familia.e.data.HeProtocol
import br.familia.e.data.MessageChunkUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageChunkUtilsTest {

    @Test
    fun splitAndReassemble_preservesHugeEmojiAndSpecialCharMessagesExactly() {
        val samples = listOf(
            "Oi",
            "a".repeat(5_000),
            "x".repeat(250_000),
            "😀🔥❤️🎉\n".repeat(25_000),
            "Especial: @#\$%&*()_+-=[]{}|;:',.<>?/\"\\\n\t éãõç ".repeat(8_000)
        )
        for (original in samples) {
            val chunks = MessageChunkUtils.splitIntoUtf8Chunks(original, HeProtocol.MESSAGE_CHUNK_MAX_BYTES)
            assertTrue(chunks.isNotEmpty())
            for (chunk in chunks) {
                assertTrue(chunk.toByteArray(Charsets.UTF_8).size <= HeProtocol.MESSAGE_CHUNK_MAX_BYTES)
            }
            val map = HashMap<Int, String>()
            chunks.forEachIndexed { idx, part -> map[idx] = part }
            assertEquals(original, MessageChunkUtils.reassembleChunks(map, chunks.size))

            if (chunks.size > 1) {
                map.remove(1)
                assertNull(MessageChunkUtils.reassembleChunks(map, chunks.size))
            }
        }
    }

    @Test
    fun splitIntoUtf8Chunks_neverSplitsSurrogatePairOnTightBoundary() {
        val emojis = "😀😀😀😀😀"
        val chunks = MessageChunkUtils.splitIntoUtf8Chunks(emojis, maxBytes = 6)
        assertEquals(5, chunks.size)
        for (chunk in chunks) {
            assertEquals("😀", chunk)
        }
    }

    @Test
    fun splitIntoDisplaySegments_reconstructsGiantMessageLosslessly() {
        val text = "Linha de teste com emoji 🎉 e acentuação éãõ.\n".repeat(1000)
        val segments = MessageChunkUtils.splitIntoDisplaySegments(text, maxSegmentChars = 1200)
        assertTrue(segments.size > 10)
        assertEquals(text.trimEnd('\n'), segments.joinToString("\n"))
    }
}
