package br.familia.e.data

import android.content.Context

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

class DeviceStateStore(context: Context) {
    private val prefs = context.getSharedPreferences("br_familia_e_prefs", Context.MODE_PRIVATE)

    fun getStage(): AppStage {
        val raw = prefs.getString("stage", AppStage.ONBOARDING.name)
        return runCatching { AppStage.valueOf(raw ?: AppStage.ONBOARDING.name) }
            .getOrDefault(AppStage.ONBOARDING)
    }

    fun setStage(stage: AppStage) {
        prefs.edit().putString("stage", stage.name).apply()
    }

    fun getRoomId(): String {
        val current = prefs.getString("room_id", null)
        if (!current.isNullOrBlank()) return current
        return prefs.getString("pairing_code", "") ?: ""
    }

    fun setRoomId(roomId: String) {
        prefs.edit()
            .putString("room_id", roomId)
            .putString("pairing_code", roomId)
            .apply()
    }

    fun clearPairing() {
        prefs.edit()
            .remove("room_id")
            .remove("pairing_code")
            .putString("stage", AppStage.ONBOARDING.name)
            .apply()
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
        return updated
    }
}
