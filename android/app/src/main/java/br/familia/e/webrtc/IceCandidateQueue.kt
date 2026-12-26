package br.familia.e.webrtc

import br.familia.e.data.IceCandidatePayload

/**
 * Fila segura e thread-safe para ICE candidates remotos que chegam antes de setRemoteDescription().
 * Evita descarte silencioso em redes móveis e negociações rápidas.
 */
class IceCandidateQueue(private val maxSize: Int = 100) {
    private val pending = ArrayDeque<IceCandidatePayload>()
    private val seenKeys = HashSet<String>()

    private fun keyFor(c: IceCandidatePayload): String =
        "${c.sdpMid.orEmpty()}|${c.sdpMLineIndex ?: ""}|${c.candidate}"

    @Synchronized
    fun enqueue(candidate: IceCandidatePayload): Boolean {
        if (candidate.candidate.isBlank()) return false
        val key = keyFor(candidate)
        if (!seenKeys.add(key)) return false
        if (pending.size >= maxSize) {
            pending.removeFirst()
        }
        pending.addLast(candidate)
        return true
    }

    @Synchronized
    fun markSeen(candidate: IceCandidatePayload): Boolean {
        if (candidate.candidate.isBlank()) return false
        return seenKeys.add(keyFor(candidate))
    }

    @Synchronized
    fun drain(): List<IceCandidatePayload> {
        val batch = pending.toList()
        pending.clear()
        return batch
    }

    @Synchronized
    fun clear() {
        pending.clear()
        seenKeys.clear()
    }
}
