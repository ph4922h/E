package br.familia.e.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AdminPanelSettings
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Monitor
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import br.familia.e.data.DevicePermission

private fun iconForPermission(permission: DevicePermission): ImageVector {
    return when (permission) {
        DevicePermission.SCREEN -> Icons.Rounded.Monitor
        DevicePermission.CAMERA -> Icons.Rounded.CameraAlt
        DevicePermission.MICROPHONE -> Icons.Rounded.Mic
        DevicePermission.LOCATION -> Icons.Rounded.LocationOn
        DevicePermission.NOTIFICATIONS -> Icons.Rounded.Notifications
        DevicePermission.OVERLAY -> Icons.Rounded.Layers
        DevicePermission.BACKGROUND -> Icons.Rounded.BatteryChargingFull
    }
}

@Composable
fun PermissionsScreen(
    grantedPermissions: Set<DevicePermission>,
    showRestrictedSettingsHelper: Boolean,
    onRequestPermission: (DevicePermission) -> Unit,
    onOpenRestrictedSettings: () -> Unit,
    onContinueClick: () -> Unit
) {
    val allGranted = grantedPermissions.size == DevicePermission.entries.size

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(HeColors.Background)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(HeColors.Card)
                    .border(1.dp, HeColors.CardBorder, RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "E",
                    color = HeColors.TextPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Text(
                text = "Permissões",
                color = HeColors.TextPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold
            )

            Spacer(modifier = Modifier.size(40.dp))
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            items(DevicePermission.entries, key = { it.id }) { permission ->
                val isGranted = permission in grantedPermissions
                PermissionRectangleRow(
                    title = permission.title,
                    icon = iconForPermission(permission),
                    isGranted = isGranted,
                    onActivateClick = {
                        if (!isGranted) {
                            onRequestPermission(permission)
                        }
                    }
                )
            }
            if (showRestrictedSettingsHelper) {
                item {
                    RestrictedSettingsHelperRow(onOpenClick = onOpenRestrictedSettings)
                }
            }
            item {
                Spacer(modifier = Modifier.height(8.dp))
            }
        }

        if (allGranted) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(HeColors.Background)
                    .border(1.dp, HeColors.CardBorder)
                    .padding(horizontal = 20.dp, vertical = 12.dp)
            ) {
                Button(
                    onClick = onContinueClick,
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = HeColors.AccentBlue,
                        contentColor = HeColors.AccentBlueText
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                ) {
                    Text(
                        text = "Continuar",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
private fun PermissionRectangleRow(
    title: String,
    icon: ImageVector,
    isGranted: Boolean,
    onActivateClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(HeColors.Card)
            .border(1.dp, HeColors.CardBorder, RoundedCornerShape(16.dp))
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (isGranted) HeColors.AccentBlue else HeColors.TextMuted,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(14.dp))
            Text(
                text = title,
                color = HeColors.TextPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Spacer(modifier = Modifier.width(12.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Chave com X enquanto desativado
            Box(
                modifier = Modifier
                    .width(54.dp)
                    .height(32.dp)
                    .clip(CircleShape)
                    .background(if (isGranted) HeColors.ActiveGreen else HeColors.ControlBg)
                    .border(
                        1.dp,
                        if (isGranted) HeColors.ActiveGreen else HeColors.ControlBorder,
                        CircleShape
                    )
                    .clickable(enabled = !isGranted) { onActivateClick() },
                contentAlignment = Alignment.CenterStart
            ) {
                Box(
                    modifier = Modifier
                        .offset(x = if (isGranted) 26.dp else 4.dp)
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(Color.White),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isGranted) Icons.Rounded.Check else Icons.Rounded.Close,
                        contentDescription = null,
                        tint = if (isGranted) HeColors.ActiveGreenIcon else HeColors.InactiveRed,
                        modifier = Modifier.size(14.dp)
                    )
                }
            }

            Button(
                onClick = onActivateClick,
                enabled = !isGranted,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = HeColors.ControlBg,
                    contentColor = HeColors.TextPrimary,
                    disabledContainerColor = HeColors.DisabledBg,
                    disabledContentColor = HeColors.TextMuted
                ),
                modifier = Modifier
                    .height(44.dp)
                    .width(92.dp)
            ) {
                Text(
                    text = if (isGranted) "Ativado" else "Ativar",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun RestrictedSettingsHelperRow(onOpenClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(HeColors.Card)
            .border(1.dp, HeColors.CardBorder, RoundedCornerShape(16.dp))
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Rounded.AdminPanelSettings,
                contentDescription = null,
                tint = HeColors.AccentBlue,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(14.dp))
            Column {
                Text(
                    text = "Configurações restritas",
                    color = HeColors.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "Se o Android bloquear, toque em ⋮ > Permitir",
                    color = HeColors.TextMuted,
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Spacer(modifier = Modifier.width(12.dp))

        Button(
            onClick = onOpenClick,
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = HeColors.ControlBg,
                contentColor = HeColors.TextPrimary
            ),
            modifier = Modifier
                .height(44.dp)
                .width(92.dp)
        ) {
            Text(
                text = "Abrir",
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }
    }
}
