package br.familia.e.data

/**
 * Utilitários puros para mensagens sem limite artificial de caracteres:
 * - Fragmenta por bytes UTF-8 respeitando fronteiras de code point (nunca quebra emojis).
 * - Reconstrói partes em ordem estrita validando completude (sem perda, duplicação ou lacunas).
 * - Divide mensagens gigantes em segmentos curtos para renderização paginada/reciclável na UI.
 */
object MessageChunkUtils {

    fun utf8ByteLength(codePoint: Int): Int = when {
        codePoint <= 0x7F -> 1
        codePoint <= 0x7FF -> 2
        codePoint <= 0xFFFF -> 3
        else -> 4
    }

    fun utf8ByteLength(text: String): Int {
        var total = 0
        var i = 0
        val len = text.length
        while (i < len) {
            val cp = Character.codePointAt(text, i)
            total += utf8ByteLength(cp)
            i += Character.charCount(cp)
        }
        return total
    }

    fun splitIntoUtf8Chunks(
        text: String,
        maxBytes: Int = HeProtocol.MESSAGE_CHUNK_MAX_BYTES
    ): List<String> {
        if (text.isEmpty()) return emptyList()
        val limit = maxBytes.coerceAtLeast(4)
        val result = mutableListOf<String>()
        var chunkStart = 0
        var chunkBytes = 0
        var i = 0
        val len = text.length

        while (i < len) {
            val cp = Character.codePointAt(text, i)
            val charCount = Character.charCount(cp)
            val cpBytes = utf8ByteLength(cp)

            if (chunkBytes + cpBytes > limit && i > chunkStart) {
                result.add(text.substring(chunkStart, i))
                chunkStart = i
                chunkBytes = 0
            }
            chunkBytes += cpBytes
            i += charCount
        }
        if (chunkStart < len) {
            result.add(text.substring(chunkStart, len))
        }
        return result
    }

    fun reassembleChunks(chunks: Map<Int, String>, expectedCount: Int): String? {
        if (expectedCount <= 0 || chunks.size != expectedCount) return null
        val sb = StringBuilder()
        for (idx in 0 until expectedCount) {
            val part = chunks[idx] ?: return null
            sb.append(part)
        }
        return sb.toString()
    }

    /**
     * Divide mensagens muito longas em segmentos menores para exibição reciclável em ListView,
     * preservando emojis, quebras de linha e ordem exata sem travar a UI thread com um único
     * StaticLayout gigante.
     */
    fun splitIntoDisplaySegments(
        text: String,
        maxSegmentChars: Int = 1200
    ): List<String> {
        if (text.isEmpty()) return emptyList()
        val safeMax = maxSegmentChars.coerceAtLeast(16)
        val segments = mutableListOf<String>()
        var start = 0
        val len = text.length

        while (start < len) {
            var end = (start + safeMax).coerceAtMost(len)
            if (end < len) {
                // Evita cortar no meio de um par substituto (emoji)
                if (Character.isHighSurrogate(text[end - 1]) && Character.isLowSurrogate(text[end])) {
                    end -= 1
                }
                // Prefere cortar em quebra de linha natural dentro da segunda metade do segmento
                val minBreak = start + safeMax / 2
                val nlPos = text.lastIndexOf('\n', end - 1)
                if (nlPos >= minBreak) {
                    end = nlPos + 1
                } else {
                    val spPos = text.lastIndexOf(' ', end - 1)
                    if (spPos >= minBreak) {
                        end = spPos + 1
                    }
                }
            }
            if (end <= start) {
                val cp = Character.codePointAt(text, start)
                end = (start + Character.charCount(cp)).coerceAtMost(len)
            }
            val seg = text.substring(start, end)
            segments.add(if (seg.endsWith('\n')) seg.dropLast(1) else seg)
            start = end
        }
        return segments
    }
}
