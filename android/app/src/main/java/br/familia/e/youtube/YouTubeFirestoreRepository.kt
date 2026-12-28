package br.familia.e.youtube

import android.util.Log
import br.familia.e.data.HeProtocol
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions

/**
 * Repositório dedicado para rooms/{roomCode}/signals/youtube.
 *
 * Mantém paridade transacional com `src/services/youtubeService.ts` do Projeto H v2:
 * - Lê o estado atual antes de gravar dentro de `runTransaction`.
 * - Mescla via `YouTubeProtocol.mergeTransactionSignal()`:
 *   - Incremento monotônico estrito de `actionSeq` (`effectiveSeq`).
 *   - Preserva `hReady`/`eReady` verdadeiros durante a mesma sessão.
 *   - Preserva `sessionId` e metadados de vídeo em atualizações parciais.
 *   - Impede que `ending` atrasado sobrescreva `ended` (`suppressedOverwrite = true`).
 * - Retorna `MergedYouTubeSignalResult` para sincronizar `actionSeq` e flags no controlador.
 * - Mantém estritamente os 24 campos e 13 estados de `isValidYoutubeSignal()`.
 * - Nunca toca em signals/call, signals/screen ou signals/message.
 */
class YouTubeFirestoreRepository {

    private fun firestore(): FirebaseFirestore =
        FirebaseFirestore.getInstance(HeProtocol.FIRESTORE_DATABASE_ID)

    fun subscribeYouTubeSignal(
        roomCode: String,
        onSignal: (YouTubeSignalDoc?) -> Unit,
        onError: ((Throwable) -> Unit)? = null
    ): ListenerRegistration {
        return firestore()
            .collection("rooms").document(roomCode)
            .collection("signals").document(YouTubeProtocol.SIGNAL_YOUTUBE)
            .addSnapshotListener { snap, error ->
                if (error != null) {
                    Log.w(TAG, "subscribeYouTubeSignal error: ${describeError(error)}")
                    onError?.invoke(error)
                    return@addSnapshotListener
                }
                if (snap == null || !snap.exists()) {
                    onSignal(null)
                    return@addSnapshotListener
                }
                val parsed = parseSignalSnapshot(snap)
                if (parsed == null) {
                    Log.w(TAG, "Ignored malformed signals/youtube snapshot")
                    return@addSnapshotListener
                }
                onSignal(parsed)
            }
    }

    fun writeYouTubeSignal(
        roomCode: String,
        payload: YouTubeSignalDoc,
        onComplete: ((Result<MergedYouTubeSignalResult>) -> Unit)? = null
    ) {
        val check = YouTubeProtocol.validatePayload(payload)
        if (check.isFailure) {
            onComplete?.invoke(Result.failure(check.exceptionOrNull() ?: IllegalArgumentException("Payload inválido.")))
            return
        }

        val db = firestore()
        val ref = db.collection("rooms").document(roomCode)
            .collection("signals").document(YouTubeProtocol.SIGNAL_YOUTUBE)

        db.runTransaction { tx ->
            val snap = tx.get(ref)
            val existing = if (snap.exists()) parseSignalSnapshot(snap) else null

            val result = YouTubeProtocol.mergeTransactionSignal(
                existing = existing,
                incoming = payload
            )

            if (result.suppressedOverwrite) {
                return@runTransaction result
            }

            val finalCheck = YouTubeProtocol.validatePayload(result.merged)
            if (finalCheck.isFailure) {
                throw finalCheck.exceptionOrNull()
                    ?: IllegalArgumentException("Payload mesclado inválido.")
            }

            val m = result.merged
            val data = hashMapOf<String, Any?>(
                "type" to YouTubeProtocol.TYPE_YOUTUBE_SYNC,
                "status" to m.status,
                "fromUid" to m.fromUid.take(YouTubeProtocol.MAX_UID_LENGTH),
                "toUid" to m.toUid.take(YouTubeProtocol.MAX_UID_LENGTH),
                "originUid" to m.originUid.take(YouTubeProtocol.MAX_UID_LENGTH),
                "requestId" to m.requestId.take(YouTubeProtocol.MAX_ID_LENGTH),
                "sessionId" to m.sessionId?.take(YouTubeProtocol.MAX_ID_LENGTH),
                "actionSeq" to result.effectiveSeq,
                "videoId" to m.videoId?.take(YouTubeProtocol.MAX_VIDEO_ID_LENGTH),
                "videoUrl" to m.videoUrl?.take(YouTubeProtocol.MAX_VIDEO_URL_LENGTH),
                "videoTitle" to m.videoTitle?.take(YouTubeProtocol.MAX_VIDEO_TITLE_LENGTH),
                "promptText" to m.promptText?.take(YouTubeProtocol.MAX_PROMPT_TEXT_LENGTH),
                "positionSec" to m.positionSec.coerceIn(0.0, YouTubeProtocol.MAX_POSITION_SEC),
                "playbackRate" to m.playbackRate.coerceIn(
                    YouTubeProtocol.MIN_PLAYBACK_RATE,
                    YouTubeProtocol.MAX_PLAYBACK_RATE
                ),
                "preferredQuality" to m.preferredQuality.take(YouTubeProtocol.MAX_QUALITY_LENGTH),
                "hReady" to m.hReady,
                "eReady" to m.eReady,
                "hPlaying" to m.hPlaying,
                "ePlaying" to m.ePlaying,
                "errorCode" to m.errorCode?.take(YouTubeProtocol.MAX_ERROR_CODE_LENGTH),
                "errorMessage" to m.errorMessage?.take(YouTubeProtocol.MAX_ERROR_MESSAGE_LENGTH),
                "expiresAtMs" to m.expiresAtMs?.coerceAtLeast(0L),
                "refTimeMs" to m.refTimeMs.coerceAtLeast(0L),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            tx.set(ref, data, SetOptions.merge())
            result
        }.addOnSuccessListener { mergedResult ->
            onComplete?.invoke(Result.success(mergedResult))
        }.addOnFailureListener { e ->
            Log.w(TAG, "writeYouTubeSignal(${payload.status}) failed: ${describeError(e)}")
            onComplete?.invoke(Result.failure(e))
        }
    }

    /**
     * Remove apenas o documento signals/youtube (usado no despareamento).
     */
    fun clearYouTubeSignal(roomCode: String, onComplete: (() -> Unit)? = null) {
        firestore()
            .collection("rooms").document(roomCode)
            .collection("signals").document(YouTubeProtocol.SIGNAL_YOUTUBE)
            .delete()
            .addOnCompleteListener { onComplete?.invoke() }
    }

    private fun parseSignalSnapshot(snap: DocumentSnapshot): YouTubeSignalDoc? {
        val type = snap.getString("type").orEmpty()
        val status = snap.getString("status").orEmpty()
        val fromUid = snap.getString("fromUid").orEmpty()
        val toUid = snap.getString("toUid").orEmpty()
        val originUid = snap.getString("originUid").orEmpty()
        val requestId = snap.getString("requestId").orEmpty()
        if (type != YouTubeProtocol.TYPE_YOUTUBE_SYNC ||
            status !in YouTubeProtocol.VALID_STATUSES ||
            fromUid.isBlank() ||
            toUid.isBlank() ||
            originUid.isBlank() ||
            requestId.isBlank()
        ) {
            return null
        }

        val actionSeq = snap.getLong("actionSeq")
            ?: snap.getDouble("actionSeq")?.toLong()
            ?: 0L
        val posSec = snap.getDouble("positionSec")
            ?: snap.getLong("positionSec")?.toDouble()
            ?: 0.0
        val playbackRate = snap.getDouble("playbackRate")
            ?: snap.getLong("playbackRate")?.toDouble()
            ?: 1.0
        val expiresAtMs = snap.getLong("expiresAtMs")
            ?: snap.getDouble("expiresAtMs")?.toLong()
        val refTimeMs = snap.getLong("refTimeMs")
            ?: snap.getDouble("refTimeMs")?.toLong()
            ?: 0L

        return YouTubeSignalDoc(
            type = type,
            status = status,
            fromUid = fromUid,
            toUid = toUid,
            originUid = originUid,
            requestId = requestId,
            sessionId = snap.getString("sessionId"),
            actionSeq = actionSeq,
            videoId = snap.getString("videoId"),
            videoUrl = snap.getString("videoUrl"),
            videoTitle = snap.getString("videoTitle"),
            promptText = snap.getString("promptText"),
            positionSec = posSec,
            playbackRate = playbackRate,
            preferredQuality = snap.getString("preferredQuality") ?: YouTubeProtocol.PREFERRED_QUALITY,
            hReady = snap.getBoolean("hReady") ?: false,
            eReady = snap.getBoolean("eReady") ?: false,
            hPlaying = snap.getBoolean("hPlaying") ?: false,
            ePlaying = snap.getBoolean("ePlaying") ?: false,
            errorCode = snap.getString("errorCode"),
            errorMessage = snap.getString("errorMessage"),
            expiresAtMs = expiresAtMs,
            refTimeMs = refTimeMs
        )
    }

    private fun describeError(error: Throwable): String {
        val code = (error as? FirebaseFirestoreException)?.code?.name ?: error.javaClass.simpleName
        return "$code: ${error.message.orEmpty()}"
    }

    companion object {
        private const val TAG = "HeYouTubeRepo"
    }
}
