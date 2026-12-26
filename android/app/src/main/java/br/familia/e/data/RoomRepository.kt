package br.familia.e.data

import android.util.Log
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException

class RoomRepository {
    private fun firestore(): FirebaseFirestore =
        FirebaseFirestore.getInstance(H_FIRESTORE_DATABASE_ID)

    private fun resolveDisplayName(user: FirebaseUser): String {
        return user.displayName
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: user.email?.substringBefore("@")?.trim()?.takeIf { it.isNotEmpty() }
            ?: ROLE_E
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
        val normalizedRoomId = roomId?.trim()?.takeIf { it.isNotEmpty() }

        userRef.get()
            .addOnSuccessListener { snap ->
                if (!snap.exists()) {
                    val payload = hashMapOf<String, Any>(
                        "uid" to user.uid,
                        "displayName" to displayName,
                        "role" to ROLE_E,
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
                if (currentRole != ROLE_E) {
                    updates["role"] = ROLE_E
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
                        Log.i(TAG, "Updated divergent fields on users/${user.uid}: ${updates.keys}")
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

                val updates = hashMapOf<String, Any?>(
                    "roomId" to null,
                    "updatedAt" to FieldValue.serverTimestamp()
                )

                userRef.update(updates)
                    .addOnSuccessListener {
                        Log.i(TAG, "Unpaired users/${user.uid} (roomId=null)")
                        onComplete?.invoke(Result.success(Unit))
                    }
                    .addOnFailureListener { e ->
                        Log.w(
                            TAG,
                            "Profile unpair update skipped/denied for users/${user.uid}: ${describeFirestoreError(e)}"
                        )
                        onComplete?.invoke(Result.failure(e))
                    }
            }
            .addOnFailureListener { e ->
                Log.w(TAG, "Failed reading users/${user.uid} for unpair: ${describeFirestoreError(e)}")
                onComplete?.invoke(Result.failure(e))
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

        val roomCode = rawCode.trim().uppercase().filter { it.isLetterOrDigit() }
        if (roomCode.length !in 4..16) {
            onResult(Result.failure(IllegalArgumentException("Código inválido.")))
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
                val isAlreadyPairedOther = status == STATUS_PAIRED && existingGuestUid != user.uid
                val isUnavailableStatus = status in UNAVAILABLE_STATUSES

                if (isOccupiedByOther || isAlreadyPairedOther || isUnavailableStatus) {
                    onResult(
                        Result.failure(
                            IllegalStateException("Esta sala não está disponível para pareamento.")
                        )
                    )
                    return@addOnSuccessListener
                }

                val isAlreadyPairedToMe = existingGuestUid == user.uid && status == STATUS_PAIRED
                if (isAlreadyPairedToMe) {
                    Log.i(TAG, "Reentry detected on rooms/$roomCode for same UID; skipping room update")
                    syncUserRoomId(user, roomCode, onResult)
                    return@addOnSuccessListener
                }

                // Garante perfil base antes de ocupar a sala, evitando falha tardia de criação de perfil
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
                                "status" to STATUS_PAIRED,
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
        const val H_FIRESTORE_DATABASE_ID = "ai-studio-hhe-2dc1da6b-5ef4-4862-aba7-8382c109d399"
        private const val ROLE_E = "E"
        private const val STATUS_PAIRED = "paired"
        private val UNAVAILABLE_STATUSES = setOf("closed", "ended", "expired", "inactive", "archived")
    }
}
