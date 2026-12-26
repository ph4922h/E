package br.familia.e.data

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore

enum class DevicePermission(val id: String, val title: String) {
    SCREEN("screen", "Transmissão de tela"),
    CAMERA("camera", "Câmera"),
    MICROPHONE("microphone", "Microfone"),
    LOCATION("location", "Localização"),
    NOTIFICATIONS("notifications", "Notificações"),
    BACKGROUND("background", "Segundo plano")
}

enum class AppStage {
    ONBOARDING,
    PERMISSIONS,
    LOCKED
}

class DeviceStateStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("br_familia_e_prefs", Context.MODE_PRIVATE)

    fun getStage(): AppStage {
        val raw = prefs.getString("stage", AppStage.ONBOARDING.name)
        return runCatching { AppStage.valueOf(raw ?: AppStage.ONBOARDING.name) }
            .getOrDefault(AppStage.ONBOARDING)
    }

    fun setStage(stage: AppStage) {
        prefs.edit().putString("stage", stage.name).apply()
    }

    fun getPairingCode(): String = prefs.getString("pairing_code", "") ?: ""

    fun setPairingCode(code: String) {
        prefs.edit().putString("pairing_code", code).apply()
    }

    fun getGrantedPermissions(): Set<DevicePermission> {
        val saved = prefs.getStringSet("granted_permissions", emptySet()) ?: emptySet()
        return saved.mapNotNull { id -> DevicePermission.entries.find { it.id == id } }.toSet()
    }

    fun markPermissionGranted(permission: DevicePermission): Set<DevicePermission> {
        val updated = getGrantedPermissions() + permission
        prefs.edit()
            .putStringSet("granted_permissions", updated.map { it.id }.toSet())
            .apply()
        syncToFirestore(updated, getStage())
        return updated
    }

    fun syncToFirestore(
        permissions: Set<DevicePermission>,
        stage: AppStage,
        pairingCode: String = getPairingCode()
    ) {
        if (FirebaseApp.getApps(context).isEmpty()) return
        runCatching {
            val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return
            val db = FirebaseFirestore.getInstance("ai-studio-2a0c4e4b-1279-45bd-a916-774dd4f7fabe")
            val docRef = db.collection("devices").document(uid)
            docRef.get().addOnSuccessListener { snap ->
                if (!snap.exists()) {
                    val payload = hashMapOf(
                        "ownerId" to uid,
                        "pairingCode" to pairingCode,
                        "grantedPermissions" to permissions.map { it.id },
                        "stage" to if (stage == AppStage.LOCKED) "locked" else "permissions",
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                    docRef.set(payload)
                } else {
                    docRef.update(
                        mapOf(
                            "grantedPermissions" to permissions.map { it.id },
                            "stage" to if (stage == AppStage.LOCKED) "locked" else "permissions",
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    )
                }
            }
        }
    }
}
