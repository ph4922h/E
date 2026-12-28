package br.familia.e.data

import android.util.Log
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.WriteBatch
import java.util.concurrent.atomic.AtomicInteger

class RoomRepository {
    private fun firestore(): FirebaseFirestore =
        FirebaseFirestore.getInstance(H_FIRESTORE_DATABASE_ID)

    private fun resolveDisplayName(user: FirebaseUser): String {
        val raw = user.displayName
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: user.email?.substringBefore("@")?.trim()?.takeIf { it.isNotEmpty() }
            ?: HeProtocol.ROLE_E
        return raw.take(HeProtocol.MAX_DISPLAY_NAME_LENGTH).ifEmpty { HeProtocol.ROLE_E }
    }

    fun normalizeRoomCode(rawCode: String): String {
        return rawCode.trim().uppercase().filter { it.isLetterOrDigit() || it == '_' || it == '-' }
    }

    private fun isValidRoomCode(code: String): Boolean {
        return code.length in HeProtocol.MIN_ROOM_CODE_LENGTH..HeProtocol.MAX_ROOM_CODE_LENGTH &&
            ROOM_CODE_REGEX.matches(code)
    }

    fun upsertUserProfile(
        appAvailable: Boolean,
        user: FirebaseUser,
        roomId: String? = null,
        onComplete: ((Result<Unit>) -> Unit)? = null
    ) {
        if (!appAvailable) {
            onComplete?.invoke(Result.failure(IllegalStateException("Firebase não inicializado.")))
            return
        }

        val db = firestore()
        val userRef = db.collection("users").document(user.uid)
        val displayName = resolveDisplayName(user)
        val normalizedRoomId = roomId?.trim()?.takeIf { it.isNotEmpty() && isValidRoomCode(it) }

        userRef.get()
            .addOnSuccessListener { snap ->
                if (!snap.exists()) {
                    val payload = hashMapOf<String, Any>(
                        "uid" to user.uid,
                        "displayName" to displayName,
                        "role" to HeProtocol.ROLE_E,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                    if (normalizedRoomId != null) {
                        payload["roomId"] = normalizedRoomId
                    }

                    userRef.set(payload)
                        .addOnSuccessListener {
                            Log.i(TAG, "Created users/${user.uid}")
                            onComplete?.invoke(Result.success(Unit))
                        }
                        .addOnFailureListener { e ->
                            Log.e(TAG, "Failed to create users/${user.uid}: ${describeFirestoreError(e)}", e)
                            onComplete?.invoke(Result.failure(e))
                        }
                    return@addOnSuccessListener
                }

                val currentDisplayName = snap.getString("displayName")?.trim().orEmpty()
                val currentRole = snap.getString("role")?.trim().orEmpty()
                val currentRoomId = snap.getString("roomId")?.trim().orEmpty()

                val updates = hashMapOf<String, Any>()
                if (currentDisplayName != displayName) {
                    updates["displayName"] = displayName
                }
                if (currentRole != HeProtocol.ROLE_E) {
                    updates["role"] = HeProtocol.ROLE_E
                }
                if (normalizedRoomId != null && currentRoomId != normalizedRoomId) {
                    updates["roomId"] = normalizedRoomId
                }

                if (updates.isEmpty()) {
                    onComplete?.invoke(Result.success(Unit))
                    return@addOnSuccessListener
                }

                updates["updatedAt"] = FieldValue.serverTimestamp()
                userRef.update(updates)
                    .addOnSuccessListener {
                        Log.i(TAG, "Updated users/${user.uid}: ${updates.keys}")
                        onComplete?.invoke(Result.success(Unit))
                    }
                    .addOnFailureListener { e ->
                        Log.e(TAG, "Failed to update users/${user.uid}: ${describeFirestoreError(e)}", e)
                        onComplete?.invoke(Result.failure(e))
                    }
            }
            .addOnFailureListener { e ->
                Log.e(TAG, "Failed to read users/${user.uid}: ${describeFirestoreError(e)}", e)
                onComplete?.invoke(Result.failure(e))
            }
    }

    fun unpairProfile(
        appAvailable: Boolean,
        user: FirebaseUser,
        onComplete: ((Result<Unit>) -> Unit)? = null
    ) {
        if (!appAvailable) {
            onComplete?.invoke(Result.failure(IllegalStateException("Firebase não inicializado.")))
            return
        }

        val db = firestore()
        val userRef = db.collection("users").document(user.uid)

        userRef.get()
            .addOnSuccessListener { snap ->
                if (!snap.exists()) {
                    onComplete?.invoke(Result.success(Unit))
                    return@addOnSuccessListener
                }

                val currentRoomId = snap.getString("roomId")
                if (currentRoomId == null) {
                    onComplete?.invoke(Result.success(Unit))
                    return@addOnSuccessListener
                }

                userRef.update(
                    "roomId", null,
                    "updatedAt", FieldValue.serverTimestamp()
                )
                    .addOnSuccessListener {
                        Log.i(TAG, "Unpaired users/${user.uid} (roomId=null)")
                        onComplete?.invoke(Result.success(Unit))
                    }
                    .addOnFailureListener { e ->
                        Log.w(TAG, "Profile unpair update failed: ${describeFirestoreError(e)}")
                        onComplete?.invoke(Result.failure(e))
                    }
            }
            .addOnFailureListener { e ->
                Log.w(TAG, "Failed reading users/${user.uid} for unpair: ${describeFirestoreError(e)}")
                onComplete?.invoke(Result.failure(e))
            }
    }

    /**
     * Desvincula E seguindo exatamente a ordem exigida por firestore.rules (isRoomMember):
     * 1. Apagar candidates de call e screen
     * 2. Apagar signals/call, signals/screen, signals/message
     * 3. Apagar state/telemetry
     * 4. Atualizar rooms/{roomCode} para guestUid=null, guestName=null, status="waiting"
     * 5. Atualizar users/{uid} para roomId=null
     */
    fun unpairFromRoomCleanly(
        roomCode: String,
        user: FirebaseUser,
        onComplete: (Result<Unit>) -> Unit
    ) {
        val normalized = normalizeRoomCode(roomCode)
        if (!isValidRoomCode(normalized)) {
            unpairProfile(true, user) { onComplete(Result.success(Unit)) }
            return
        }

        clearCandidates(normalized, HeProtocol.SIGNAL_CALL) {
            clearCandidates(normalized, HeProtocol.SIGNAL_SCREEN) {
                val roomRef = firestore().collection("rooms").document(normalized)
                val cleanupRefs = listOf(
                    roomRef.collection("signals").document(HeProtocol.SIGNAL_CALL),
                    roomRef.collection("signals").document(HeProtocol.SIGNAL_SCREEN),
                    roomRef.collection("signals").document(HeProtocol.SIGNAL_MESSAGE),
                    roomRef.collection("signals").document(HeProtocol.SIGNAL_YOUTUBE),
                    roomRef.collection("state").document("telemetry")
                )
                val remaining = AtomicInteger(cleanupRefs.size)
                val finishCleanup = {
                    roomRef.update(
                        "guestUid", null,
                        "guestName", null,
                        "status", HeProtocol.STATUS_WAITING,
                        "updatedAt", FieldValue.serverTimestamp()
                    )
                        .addOnCompleteListener { roomTask ->
                            if (!roomTask.isSuccessful) {
                                Log.w(TAG, "Room reset skipped/failed: ${roomTask.exception?.message}")
                            }
                            unpairProfile(true, user) { profileRes ->
                                onComplete(profileRes)
                            }
                        }
                }
                cleanupRefs.forEach { ref ->
                    ref.delete().addOnCompleteListener {
                        if (remaining.decrementAndGet() == 0) {
                            finishCleanup()
                        }
                    }
                }
            }
        }
    }

    fun pairWithRoom(
        appAvailable: Boolean,
        rawCode: String,
        user: FirebaseUser,
        onResult: (Result<String>) -> Unit
    ) {
        if (!appAvailable) {
            onResult(Result.failure(IllegalStateException("Firebase não configurado no aplicativo.")))
            return
        }

        val roomCode = normalizeRoomCode(rawCode)
        if (!isValidRoomCode(roomCode)) {
            onResult(Result.failure(IllegalArgumentException("Código inválido (use de 6 a 32 caracteres).")))
            return
        }

        val db = firestore()
        val roomRef = db.collection("rooms").document(roomCode)

        roomRef.get()
            .addOnSuccessListener { snap ->
                if (!snap.exists()) {
                    onResult(
                        Result.failure(
                            IllegalStateException("Sala não encontrada. Confira o código gerado no aplicativo H.")
                        )
                    )
                    return@addOnSuccessListener
                }

                val status = snap.getString("status")?.trim()?.lowercase().orEmpty()
                val existingGuestUid = snap.getString("guestUid")?.trim().orEmpty()

                val isOccupiedByOther = existingGuestUid.isNotEmpty() && existingGuestUid != user.uid
                val isAlreadyPairedOther = status == HeProtocol.STATUS_PAIRED && existingGuestUid != user.uid
                val isUnavailableStatus = status in UNAVAILABLE_STATUSES

                if (isOccupiedByOther || isAlreadyPairedOther || isUnavailableStatus) {
                    onResult(
                        Result.failure(
                            IllegalStateException("Esta sala não está disponível para pareamento.")
                        )
                    )
                    return@addOnSuccessListener
                }

                val isAlreadyPairedToMe = existingGuestUid == user.uid && status == HeProtocol.STATUS_PAIRED
                if (isAlreadyPairedToMe) {
                    Log.i(TAG, "Reentry detected on rooms/$roomCode for same UID; syncing user profile")
                    syncUserRoomId(user, roomCode, onResult)
                    return@addOnSuccessListener
                }

                upsertUserProfile(
                    appAvailable = true,
                    user = user,
                    roomId = null
                ) { preflightResult ->
                    preflightResult
                        .onFailure { profileError ->
                            onResult(
                                Result.failure(
                                    IllegalStateException(
                                        "Não foi possível preparar seu perfil (${describeUserMessage(profileError)})."
                                    )
                                )
                            )
                        }
                        .onSuccess {
                            val roomUpdates = hashMapOf<String, Any>(
                                "guestUid" to user.uid,
                                "guestName" to resolveDisplayName(user),
                                "status" to HeProtocol.STATUS_PAIRED,
                                "updatedAt" to FieldValue.serverTimestamp()
                            )

                            roomRef.update(roomUpdates)
                                .addOnSuccessListener {
                                    Log.i(TAG, "Joined rooms/$roomCode successfully")
                                    syncUserRoomId(user, roomCode, onResult)
                                }
                                .addOnFailureListener { e ->
                                    Log.e(TAG, "Failed to update rooms/$roomCode: ${describeFirestoreError(e)}", e)
                                    onResult(
                                        Result.failure(
                                            IllegalStateException(
                                                "Não foi possível entrar na sala (${describeUserMessage(e)})."
                                            )
                                        )
                                    )
                                }
                        }
                }
            }
            .addOnFailureListener { e ->
                Log.e(TAG, "Failed to read rooms/$roomCode: ${describeFirestoreError(e)}", e)
                onResult(
                    Result.failure(
                        IllegalStateException(
                            "Erro ao verificar a sala (${describeUserMessage(e)})."
                        )
                    )
                )
            }
    }

    private fun syncUserRoomId(
        user: FirebaseUser,
        roomCode: String,
        onResult: (Result<String>) -> Unit
    ) {
        upsertUserProfile(
            appAvailable = true,
            user = user,
            roomId = roomCode
        ) { profileResult ->
            profileResult
                .onSuccess { onResult(Result.success(roomCode)) }
                .onFailure { profileError ->
                    onResult(
                        Result.failure(
                            IllegalStateException(
                                "Sala vinculada, mas falhou ao salvar no perfil (${describeUserMessage(profileError)}). Toque em Continuar novamente para concluir."
                            )
                        )
                    )
                }
        }
    }

    fun subscribeRoom(
        roomCode: String,
        onRoom: (RoomState?) -> Unit,
        onError: ((Throwable) -> Unit)? = null
    ): ListenerRegistration {
        return firestore().collection("rooms").document(roomCode)
            .addSnapshotListener { snap, error ->
                if (error != null) {
                    Log.w(TAG, "subscribeRoom($roomCode) error: ${describeFirestoreError(error)}")
                    onError?.invoke(error)
                    return@addSnapshotListener
                }
                if (snap == null || !snap.exists()) {
                    onRoom(null)
                    return@addSnapshotListener
                }
                val state = RoomState(
                    roomCode = snap.getString("roomCode") ?: roomCode,
                    hostUid = snap.getString("hostUid").orEmpty(),
                    hostName = snap.getString("hostName")?.takeIf { it.isNotBlank() } ?: "H",
                    guestUid = snap.getString("guestUid")?.takeIf { it.isNotBlank() },
                    guestName = snap.getString("guestName")?.takeIf { it.isNotBlank() },
                    status = snap.getString("status").orEmpty()
                )
                onRoom(state)
            }
    }

    fun subscribeSignal(
        roomCode: String,
        channel: String,
        onSignal: (SignalDoc?) -> Unit,
        onError: ((Throwable) -> Unit)? = null
    ): ListenerRegistration {
        return firestore()
            .collection("rooms").document(roomCode)
            .collection("signals").document(channel)
            .addSnapshotListener { snap, error ->
                if (error != null) {
                    Log.w(TAG, "subscribeSignal($channel) error: ${describeFirestoreError(error)}")
                    onError?.invoke(error)
                    return@addSnapshotListener
                }
                if (snap == null || !snap.exists()) {
                    onSignal(null)
                    return@addSnapshotListener
                }
                val type = snap.getString("type").orEmpty()
                val status = snap.getString("status").orEmpty()
                val fromUid = snap.getString("fromUid").orEmpty()
                val toUid = snap.getString("toUid").orEmpty()
                if (type.isBlank() || status.isBlank() || fromUid.isBlank() || toUid.isBlank()) {
                    onSignal(null)
                    return@addSnapshotListener
                }
                onSignal(
                    SignalDoc(
                        type = type,
                        status = status,
                        fromUid = fromUid,
                        toUid = toUid,
                        messageText = snap.getString("messageText"),
                        messageId = snap.getString("messageId"),
                        chunkCount = snap.getLong("chunkCount")?.toInt(),
                        offerSdp = snap.getString("offerSdp"),
                        answerSdp = snap.getString("answerSdp")
                    )
                )
            }
    }

    fun writeSignal(
        roomCode: String,
        channel: String,
        signal: SignalDoc,
        onComplete: ((Result<Unit>) -> Unit)? = null
    ) {
        // Sem truncamento artificial: mantém integralmente mensagens de qualquer tamanho
        // que caibam no documento; mensagens maiores chegam fragmentadas via messageId + chunkCount.
        val msg = signal.messageText?.takeIf { it.isNotBlank() }
        val offer = signal.offerSdp
        val answer = signal.answerSdp

        if (offer != null && offer.length > HeProtocol.MAX_SDP_LENGTH) {
            onComplete?.invoke(Result.failure(IllegalArgumentException("offerSdp excede 16 KB.")))
            return
        }
        if (answer != null && answer.length > HeProtocol.MAX_SDP_LENGTH) {
            onComplete?.invoke(Result.failure(IllegalArgumentException("answerSdp excede 16 KB.")))
            return
        }
        if (signal.fromUid == signal.toUid || signal.fromUid.isBlank() || signal.toUid.isBlank()) {
            onComplete?.invoke(Result.failure(IllegalArgumentException("Participantes de sinalização inválidos.")))
            return
        }

        val payload = hashMapOf<String, Any?>(
            "type" to signal.type,
            "status" to signal.status,
            "fromUid" to signal.fromUid,
            "toUid" to signal.toUid,
            "messageText" to msg,
            "offerSdp" to offer,
            "answerSdp" to answer,
            "updatedAt" to FieldValue.serverTimestamp()
        )
        if (!signal.messageId.isNullOrBlank()) {
            payload["messageId"] = signal.messageId
        }
        if (signal.chunkCount != null && signal.chunkCount > 0) {
            payload["chunkCount"] = signal.chunkCount
        }

        firestore()
            .collection("rooms").document(roomCode)
            .collection("signals").document(channel)
            .set(payload)
            .addOnSuccessListener {
                onComplete?.invoke(Result.success(Unit))
            }
            .addOnFailureListener { e ->
                Log.e(TAG, "writeSignal($channel) failed: ${describeFirestoreError(e)}", e)
                onComplete?.invoke(Result.failure(e))
            }
    }

    fun fetchMessageChunks(
        roomCode: String,
        messageId: String,
        expectedCount: Int,
        onComplete: (Result<String>) -> Unit
    ) {
        if (expectedCount <= 0 || messageId.isBlank()) {
            onComplete(Result.failure(IllegalArgumentException("Metadados de mensagem fragmentada inválidos.")))
            return
        }
        firestore()
            .collection("rooms").document(roomCode)
            .collection("signals").document(HeProtocol.SIGNAL_MESSAGE)
            .collection("chunks")
            .whereEqualTo("messageId", messageId)
            .get()
            .addOnSuccessListener { snapshot ->
                val map = HashMap<Int, String>(snapshot.size())
                for (doc in snapshot.documents) {
                    val idx = doc.getLong("index")?.toInt() ?: continue
                    val part = doc.getString("text") ?: continue
                    map[idx] = part
                }
                val assembled = MessageChunkUtils.reassembleChunks(map, expectedCount)
                if (assembled != null) {
                    onComplete(Result.success(assembled))
                } else {
                    Log.w(
                        TAG,
                        "fetchMessageChunks($messageId) incomplete: got ${map.size}/$expectedCount"
                    )
                    onComplete(Result.failure(IllegalStateException("Mensagem incompleta (${map.size}/$expectedCount partes).")))
                }
            }
            .addOnFailureListener { e ->
                Log.e(TAG, "fetchMessageChunks($messageId) failed: ${describeFirestoreError(e)}", e)
                onComplete(Result.failure(e))
            }
    }

    fun deleteMessageChunks(roomCode: String, messageId: String) {
        if (messageId.isBlank()) return
        firestore()
            .collection("rooms").document(roomCode)
            .collection("signals").document(HeProtocol.SIGNAL_MESSAGE)
            .collection("chunks")
            .whereEqualTo("messageId", messageId)
            .get()
            .addOnSuccessListener { snapshot ->
                for (doc in snapshot.documents) {
                    doc.reference.delete()
                }
            }
    }

    fun addIceCandidate(
        roomCode: String,
        channel: String,
        fromUid: String,
        candidate: String,
        sdpMid: String?,
        sdpMLineIndex: Int?
    ) {
        if (candidate.isBlank() || candidate.length > HeProtocol.MAX_CANDIDATE_LENGTH) return
        val safeMid = sdpMid?.takeIf { it.isNotEmpty() && it.length <= HeProtocol.MAX_SDP_MID_LENGTH }
        val safeIndex = sdpMLineIndex?.takeIf { it in 0..HeProtocol.MAX_SDP_MLINE_INDEX }

        val payload = hashMapOf<String, Any?>(
            "fromUid" to fromUid,
            "candidate" to candidate,
            "sdpMid" to safeMid,
            "sdpMLineIndex" to safeIndex,
            "createdAt" to FieldValue.serverTimestamp()
        )

        firestore()
            .collection("rooms").document(roomCode)
            .collection("signals").document(channel)
            .collection("candidates")
            .add(payload)
            .addOnFailureListener { e ->
                Log.w(TAG, "addIceCandidate($channel) failed: ${describeFirestoreError(e)}")
            }
    }

    fun subscribeRemoteCandidates(
        roomCode: String,
        channel: String,
        myUid: String,
        onCandidate: (IceCandidatePayload) -> Unit,
        onError: ((Throwable) -> Unit)? = null
    ): ListenerRegistration {
        return firestore()
            .collection("rooms").document(roomCode)
            .collection("signals").document(channel)
            .collection("candidates")
            .orderBy("createdAt", Query.Direction.ASCENDING)
            .limit(100)
            .addSnapshotListener { snap, error ->
                if (error != null) {
                    Log.w(TAG, "subscribeRemoteCandidates($channel) error: ${describeFirestoreError(error)}")
                    onError?.invoke(error)
                    return@addSnapshotListener
                }
                if (snap == null) return@addSnapshotListener
                for (change in snap.documentChanges) {
                    if (change.type != DocumentChange.Type.ADDED) continue
                    val doc = change.document
                    val fromUid = doc.getString("fromUid").orEmpty()
                    val candidate = doc.getString("candidate").orEmpty()
                    if (fromUid == myUid || candidate.isBlank()) continue
                    val sdpMid = doc.getString("sdpMid")
                    val indexNum = doc.getLong("sdpMLineIndex")?.toInt()
                    onCandidate(
                        IceCandidatePayload(
                            fromUid = fromUid,
                            candidate = candidate,
                            sdpMid = sdpMid,
                            sdpMLineIndex = indexNum
                        )
                    )
                }
            }
    }

    fun clearCandidates(
        roomCode: String,
        channel: String,
        maxBatches: Int = 5,
        onComplete: (() -> Unit)? = null
    ) {
        clearCandidatesBatch(roomCode, channel, maxBatches, onComplete)
    }

    private fun clearCandidatesBatch(
        roomCode: String,
        channel: String,
        remainingBatches: Int,
        onComplete: (() -> Unit)?
    ) {
        if (remainingBatches <= 0) {
            onComplete?.invoke()
            return
        }
        val db = firestore()
        val ref = db.collection("rooms").document(roomCode)
            .collection("signals").document(channel)
            .collection("candidates")
        ref.limit(100).get()
            .addOnSuccessListener { snap ->
                if (snap.isEmpty) {
                    onComplete?.invoke()
                    return@addOnSuccessListener
                }
                val batch: WriteBatch = db.batch()
                snap.documents.forEach { batch.delete(it.reference) }
                batch.commit()
                    .addOnCompleteListener {
                        if (snap.size() < 100) {
                            onComplete?.invoke()
                        } else {
                            clearCandidatesBatch(roomCode, channel, remainingBatches - 1, onComplete)
                        }
                    }
            }
            .addOnFailureListener { e ->
                Log.w(TAG, "clearCandidates($channel) failed: ${describeFirestoreError(e)}")
                onComplete?.invoke()
            }
    }

    internal fun buildTelemetryPayload(
        snapshot: TelemetrySnapshot,
        includeLockStateFields: Boolean = HeProtocol.ENABLE_LOCK_STATE_TELEMETRY,
        serverTimestampValue: Any = FieldValue.serverTimestamp()
    ): HashMap<String, Any?> {
        val safeBattery = snapshot.batteryPercent?.coerceIn(0, 100)
        val safeWifi = snapshot.wifiName?.trim()?.takeIf { it.isNotEmpty() }
            ?.take(HeProtocol.MAX_WIFI_NAME_LENGTH)
        val safeLat = snapshot.lat?.takeIf { it in -90.0..90.0 }
        val safeLng = snapshot.lng?.takeIf { it in -180.0..180.0 }
        val safeAcc = snapshot.accuracyMeters?.takeIf { it in 0.0..50000.0 }

        val payload = hashMapOf<String, Any?>(
            "ownerUid" to snapshot.ownerUid,
            "batteryPercent" to safeBattery,
            "batteryCharging" to snapshot.batteryCharging,
            "wifiName" to safeWifi,
            "lat" to safeLat,
            "lng" to safeLng,
            "accuracyMeters" to safeAcc,
            "locationSharing" to snapshot.locationSharing,
            "cameraSharing" to snapshot.cameraSharing,
            "micSharing" to snapshot.micSharing,
            "screenSharing" to snapshot.screenSharing,
            "updatedAt" to serverTimestampValue
        )

        if (snapshot.hasBatteryUpdate) {
            payload["batteryUpdatedAt"] = serverTimestampValue
        } else if (safeBattery == null) {
            payload["batteryUpdatedAt"] = null
        }

        // Só renova locationUpdatedAt quando houver coordenada realmente nova;
        // caso contrário omite no merge() para preservar o Timestamp real no Firestore.
        if (snapshot.hasLocationUpdate) {
            payload["locationUpdatedAt"] = serverTimestampValue
        } else if (!snapshot.locationSharing || safeLat == null || safeLng == null) {
            payload["locationUpdatedAt"] = null
        }

        // Os campos de bloqueio seguem as firestore.rules publicadas.
        if (includeLockStateFields) {
            if (snapshot.deviceLocked != null && snapshot.screenOn != null) {
                payload["deviceLocked"] = snapshot.deviceLocked
                payload["screenOn"] = snapshot.screenOn
                if (snapshot.hasLockStateUpdate) {
                    payload["lockStateUpdatedAt"] = serverTimestampValue
                }
            } else {
                payload["deviceLocked"] = null
                payload["screenOn"] = null
                payload["lockStateUpdatedAt"] = null
            }
        }

        return payload
    }

    fun writeTelemetry(
        roomCode: String,
        snapshot: TelemetrySnapshot,
        onComplete: ((Result<Unit>) -> Unit)? = null
    ) {
        val payload = buildTelemetryPayload(
            snapshot = snapshot,
            includeLockStateFields = HeProtocol.ENABLE_LOCK_STATE_TELEMETRY
        )

        firestore()
            .collection("rooms").document(roomCode)
            .collection("state").document("telemetry")
            .set(payload, SetOptions.merge())
            .addOnSuccessListener {
                onComplete?.invoke(Result.success(Unit))
            }
            .addOnFailureListener { e ->
                Log.w(TAG, "writeTelemetry failed: ${describeFirestoreError(e)}")
                onComplete?.invoke(Result.failure(e))
            }
    }

    fun writeNotification(
        roomCode: String,
        ownerUid: String,
        appName: String,
        title: String,
        body: String
    ) {
        val safeAppName = appName.trim().take(HeProtocol.MAX_APP_NAME_LENGTH).ifEmpty { "App" }
        val safeTitle = title.trim().take(HeProtocol.MAX_NOTIFICATION_TITLE_LENGTH)
        val safeBody = body.trim().take(HeProtocol.MAX_NOTIFICATION_BODY_LENGTH)

        val payload = hashMapOf<String, Any>(
            "ownerUid" to ownerUid,
            "appName" to safeAppName,
            "title" to safeTitle,
            "body" to safeBody,
            "receivedAt" to FieldValue.serverTimestamp()
        )

        firestore()
            .collection("rooms").document(roomCode)
            .collection("notifications")
            .add(payload)
            .addOnFailureListener { e ->
                Log.w(TAG, "writeNotification failed: ${describeFirestoreError(e)}")
            }
    }

    private fun describeFirestoreError(error: Throwable): String {
        val code = (error as? FirebaseFirestoreException)?.code?.name ?: error.javaClass.simpleName
        return "$code: ${error.message.orEmpty()}"
    }

    private fun describeUserMessage(error: Throwable): String {
        val code = (error as? FirebaseFirestoreException)?.code
        return when (code) {
            FirebaseFirestoreException.Code.PERMISSION_DENIED -> "permissão negada pelas regras"
            FirebaseFirestoreException.Code.NOT_FOUND -> "sala não encontrada"
            FirebaseFirestoreException.Code.UNAVAILABLE -> "sem conexão com o servidor"
            else -> error.message ?: "falha de rede"
        }
    }

    companion object {
        private const val TAG = "HeRoomRepo"
        const val H_FIRESTORE_DATABASE_ID = HeProtocol.FIRESTORE_DATABASE_ID
        private val ROOM_CODE_REGEX = Regex("^[A-Za-z0-9_\\-]+$")
        private val UNAVAILABLE_STATUSES = setOf("closed", "ended", "expired", "inactive", "archived")
    }
}
