package br.familia.e.data

import android.content.Context

enum class DevicePermission(val id: String, val title: String) {
    SCREEN("screen", "Transmissão de tela"),
    CAMERA("camera", "Câmera"),
    MICROPHONE("microphone", "Microfone"),
    LOCATION("location", "Localização"),
    NOTIFICATIONS("notifications", "Notificações"),
    OVERLAY("overlay", "Exibir sobre outros apps"),
    BACKGROUND("background", "Segundo plano"),
    ACCESSIBILITY("accessibility", "Controle remoto da tela")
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

    fun getHostUid(): String = prefs.getString("host_uid", "") ?: ""

    fun setHostUid(hostUid: String) {
        prefs.edit().putString("host_uid", hostUid).apply()
    }

    fun getHostName(): String = prefs.getString("host_name", "H") ?: "H"

    fun setHostName(hostName: String) {
        prefs.edit().putString("host_name", hostName.ifBlank { "H" }).apply()
    }

    fun clearPairing() {
        prefs.edit()
            .remove("room_id")
            .remove("pairing_code")
            .remove("host_uid")
            .remove("host_name")
            .putString("stage", AppStage.ONBOARDING.name)
            .apply()
    }

    fun getGrantedPermissions(): Set<DevicePermission> {
        val saved = prefs.getStringSet("granted_permissions", emptySet()) ?: emptySet()
        return saved.mapNotNull { id -> DevicePermission.entries.find { it.id == id } }.toSet()
    }

    fun setGrantedPermissions(permissions: Set<DevicePermission>): Set<DevicePermission> {
        prefs.edit()
            .putStringSet("granted_permissions", permissions.map { it.id }.toSet())
            .apply()
        return permissions
    }

    fun markPermissionGranted(permission: DevicePermission): Set<DevicePermission> {
        val updated = getGrantedPermissions() + permission
        return setGrantedPermissions(updated)
    }

    fun removePermission(permission: DevicePermission): Set<DevicePermission> {
        val updated = getGrantedPermissions() - permission
        return setGrantedPermissions(updated)
    }
}
