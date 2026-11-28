package com.juan.habitos.ui.adult

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.juan.habitos.ui.state.AdultWeeklyDeclarationsUiState
import com.juan.habitos.ui.state.WeeklyDeclarationFormState
import com.juan.habitos.ui.state.WeeklyDeclarationStatus
import com.juan.habitos.ui.state.WeeklyDeclarationUiItem
import com.juan.habitos.ui.theme.AppColors
import java.time.LocalDate
import java.time.format.DateTimeFormatter

private val weeklyDateFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy")

@Composable
fun WeeklyDeclarationsSection(
    state: AdultWeeklyDeclarationsUiState,
    onRefresh: () -> Unit,
    onBeginCreate: () -> Unit,
    onDismissCreate: () -> Unit,
    onDevice: (String) -> Unit,
    onAssignmentVerified: (Boolean) -> Unit,
    onSharedPhone: (Boolean) -> Unit,
    onContextDeclared: (Boolean) -> Unit,
    onSave: () -> Unit,
    onRequestRevoke: (String) -> Unit,
    onConfirmRevoke: () -> Unit,
    onCancelRevoke: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        HorizontalDivider(color = AppColors.Divider)
        Text("DECLARACIONES SEMANALES", color = Color(0xFF94A3B8), fontSize = 11.sp, fontWeight = FontWeight.Bold)
        Text("Hábitos reales", color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.Bold)
        Text(
            "Confirmá qué dispositivo usa el niño y el contexto de esta semana. Estas respuestas no se infieren automáticamente.",
            color = Color(0xFFCBD5E1), fontSize = 13.sp, lineHeight = 19.sp,
        )
        if (state.demoMode) {
            WeeklyInformationCard("No disponible en demostración", "Las declaraciones reales requieren una sesión adulta y un perfil vinculado.")
        } else {
            if (state.loading) {
                Row(Modifier.fillMaxWidth().padding(20.dp), horizontalArrangement = Arrangement.Center) {
                    CircularProgressIndicator(color = AppColors.PurpleSoft)
                }
            }
            state.errorMessage?.let { Text(it, color = Color(0xFFFCA5A5), fontSize = 13.sp) }
            state.successMessage?.let { Text(it, color = Color(0xFF86EFAC), fontSize = 13.sp) }
            Text("DECLARACIÓN VIGENTE", color = Color(0xFF94A3B8), fontSize = 11.sp, fontWeight = FontWeight.Bold)
            state.current?.let { declaration ->
                WeeklyDeclarationCard(declaration, state.revokingId == declaration.declarationId) {
                    onRequestRevoke(declaration.declarationId)
                }
            } ?: WeeklyInformationCard(
                "Sin declaración vigente",
                "Registrá una confirmación explícita con vigencia abierta hasta que cambie la situación.",
            )
            val usableDevices = state.devices.count { it.timeZone != null }
            Button(
                onClick = onBeginCreate,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                enabled = !state.hasOpenDeclaration && !state.loading && !state.refreshing && !state.submitting && state.revokingId == null && usableDevices > 0,
                colors = ButtonDefaults.buttonColors(containerColor = AppColors.Purple),
            ) { Text("Registrar declaración semanal", fontWeight = FontWeight.Bold) }
            if (state.hasOpenDeclaration) {
                Text("Para registrar un cambio, revocá primero la declaración abierta. El historial se conservará.", color = Color(0xFF94A3B8), fontSize = 12.sp)
            }
            if (!state.loading && usableDevices == 0) {
                Text(
                    "No hay una zona horaria verificable para un dispositivo activo. Se necesita al menos una medición /usage de la serie infantil.",
                    color = Color(0xFFFBBF24), fontSize = 13.sp, lineHeight = 19.sp,
                )
            }
            Text("HISTORIAL", color = Color(0xFF94A3B8), fontSize = 11.sp, fontWeight = FontWeight.Bold)
            if (!state.loading && state.history.isEmpty()) {
                WeeklyInformationCard("Sin historial", "Las declaraciones anteriores y revocadas aparecerán aquí.")
            }
            state.history.forEach { declaration ->
                WeeklyDeclarationCard(declaration, state.revokingId == declaration.declarationId) {
                    onRequestRevoke(declaration.declarationId)
                }
            }
            OutlinedButton(
                onClick = onRefresh,
                modifier = Modifier.fillMaxWidth().height(48.dp),
                enabled = !state.loading && !state.refreshing && !state.submitting && state.revokingId == null,
            ) {
                if (state.refreshing) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.size(8.dp))
                }
                Text(if (state.refreshing) "Actualizando…" else "Actualizar declaraciones")
            }
            Text(
                "Revocar detiene la vigencia desde la fecha local informada por el backend; el registro permanece en el historial.",
                color = Color(0xFF94A3B8), fontSize = 12.sp, lineHeight = 18.sp,
            )
        }
    }

    state.form?.let { form ->
        WeeklyDeclarationDialog(
            state = state,
            form = form,
            onDismiss = onDismissCreate,
            onDevice = onDevice,
            onAssignmentVerified = onAssignmentVerified,
            onSharedPhone = onSharedPhone,
            onContextDeclared = onContextDeclared,
            onSave = onSave,
        )
    }
    if (state.confirmationId != null) {
        AlertDialog(
            onDismissRequest = onCancelRevoke,
            title = { Text("¿Revocar esta declaración?") },
            text = { Text("Dejará de estar vigente desde la fecha local registrada por el backend. El historial se conservará.") },
            confirmButton = {
                TextButton(onConfirmRevoke, enabled = state.revokingId == null) {
                    Text(if (state.revokingId != null) "Revocando…" else "Revocar", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onCancelRevoke, enabled = state.revokingId == null) { Text("Cancelar") } },
        )
    }
}

@Composable
private fun WeeklyDeclarationDialog(
    state: AdultWeeklyDeclarationsUiState,
    form: WeeklyDeclarationFormState,
    onDismiss: () -> Unit,
    onDevice: (String) -> Unit,
    onAssignmentVerified: (Boolean) -> Unit,
    onSharedPhone: (Boolean) -> Unit,
    onContextDeclared: (Boolean) -> Unit,
    onSave: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = { if (!state.submitting) onDismiss() },
        title = { Text("Nueva declaración semanal") },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 590.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(13.dp),
            ) {
                Text("Elegí explícitamente la serie infantil:", fontWeight = FontWeight.Bold)
                state.devices.forEach { device ->
                    val enabled = device.timeZone != null
                    Surface(
                        onClick = { if (enabled) onDevice(device.deviceId) },
                        enabled = enabled,
                        color = if (form.selectedDeviceId == device.deviceId) AppColors.Purple.copy(.18f) else Color.Transparent,
                        border = BorderStroke(1.dp, if (form.selectedDeviceId == device.deviceId) AppColors.PurpleSoft else AppColors.Divider),
                        shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
                    ) {
                        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(form.selectedDeviceId == device.deviceId, { if (enabled) onDevice(device.deviceId) }, enabled = enabled)
                            Column {
                                Text(device.title, fontWeight = FontWeight.Bold)
                                Text(device.timeZone ?: "Sin zona horaria de la serie", fontSize = 12.sp, color = if (enabled) Color.Gray else MaterialTheme.colorScheme.error)
                                if (enabled && !device.f12TimeZoneVerified) {
                                    Text("Zona confirmada por /usage; F12 no expone zona para cotejo adulto", fontSize = 11.sp, color = Color(0xFFFBBF24))
                                }
                            }
                        }
                    }
                }
                form.effectiveFrom?.let { from ->
                    Text(
                        "Vigente desde ${from.asWeeklyDate()} hasta su revocación o reemplazo. La fecha local se calcula con la zona de la serie y no puede editarse.",
                        color = AppColors.PurpleSoft, fontSize = 13.sp, lineHeight = 18.sp,
                    )
                }
                ExplicitBooleanQuestion("¿Este dispositivo corresponde al niño de este perfil?", form.assignmentVerified, onAssignmentVerified)
                ExplicitBooleanQuestion("¿El teléfono se comparte con otras personas?", form.sharedPhone, onSharedPhone)
                ExplicitBooleanQuestion("¿Existe algún contexto familiar relevante para interpretar el uso?", form.contextDeclared, onContextDeclared)
                if (!form.complete) Text("Confirmá las tres respuestas y el dispositivo para continuar.", color = Color(0xFFFBBF24), fontSize = 12.sp)
            }
        },
        confirmButton = {
            Button(onSave, enabled = form.complete && !state.submitting, colors = ButtonDefaults.buttonColors(containerColor = AppColors.Purple)) {
                Text(if (state.submitting) "Guardando…" else "Guardar")
            }
        },
        dismissButton = { TextButton(onDismiss, enabled = !state.submitting) { Text("Cancelar") } },
    )
}

@Composable
private fun ExplicitBooleanQuestion(question: String, value: Boolean?, onValue: (Boolean) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Text(question, fontWeight = FontWeight.Bold, fontSize = 14.sp)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ onValue(true) }, Modifier.weight(1f), border = BorderStroke(1.dp, if (value == true) AppColors.PurpleSoft else AppColors.Divider)) { Text("Sí") }
            OutlinedButton({ onValue(false) }, Modifier.weight(1f), border = BorderStroke(1.dp, if (value == false) AppColors.PurpleSoft else AppColors.Divider)) { Text("No") }
        }
    }
}

@Composable
private fun WeeklyDeclarationCard(item: WeeklyDeclarationUiItem, revoking: Boolean, onRevoke: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = AppColors.Card),
        border = BorderStroke(1.dp, AppColors.Divider),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(item.deviceTitle, Modifier.weight(1f), color = Color.White, fontWeight = FontWeight.Bold)
                Text(item.status.label(), color = item.status.color(), fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            Text("Desde ${item.effectiveFrom.asWeeklyDate()} · ${item.effectiveTo?.let { "hasta ${it.asWeeklyDate()}" } ?: "hasta revocación"}", color = AppColors.PurpleSoft, fontSize = 13.sp)
            Text("Zona de la serie: ${item.timeZone ?: "no disponible"}", color = Color(0xFFCBD5E1), fontSize = 12.sp)
            Text("Dispositivo asignado: ${item.assignmentVerified.yesNo()}", color = Color(0xFFCBD5E1), fontSize = 13.sp)
            Text("Teléfono compartido: ${item.sharedPhone.yesNo()}", color = Color(0xFFCBD5E1), fontSize = 13.sp)
            Text("Contexto familiar declarado: ${item.contextDeclared.yesNo()}", color = Color(0xFFCBD5E1), fontSize = 13.sp)
            item.revokedEffectiveDate?.let { Text("Revocada desde ${it.asWeeklyDate()}", color = Color(0xFFFCA5A5), fontSize = 12.sp) }
            if (item.canRevoke) {
                TextButton(onRevoke, enabled = !revoking) { Text(if (revoking) "Revocando…" else "Revocar", color = MaterialTheme.colorScheme.error) }
            }
        }
    }
}

@Composable
private fun WeeklyInformationCard(title: String, message: String) {
    Card(colors = CardDefaults.cardColors(containerColor = AppColors.Card), border = BorderStroke(1.dp, AppColors.Divider)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, color = Color.White, fontWeight = FontWeight.Bold)
            Text(message, color = Color(0xFFCBD5E1), fontSize = 13.sp, lineHeight = 19.sp)
        }
    }
}

private fun LocalDate.asWeeklyDate() = format(weeklyDateFormatter)
private fun Boolean.yesNo() = if (this) "Sí" else "No"
private fun WeeklyDeclarationStatus.label() = when (this) {
    WeeklyDeclarationStatus.CURRENT -> "Vigente"
    WeeklyDeclarationStatus.UPCOMING -> "Próxima"
    WeeklyDeclarationStatus.EXPIRED -> "Finalizada"
    WeeklyDeclarationStatus.REVOKED -> "Revocada"
    WeeklyDeclarationStatus.UNKNOWN -> "Sin zona"
}
private fun WeeklyDeclarationStatus.color() = when (this) {
    WeeklyDeclarationStatus.CURRENT -> Color(0xFF86EFAC)
    WeeklyDeclarationStatus.UPCOMING -> Color(0xFF93C5FD)
    WeeklyDeclarationStatus.REVOKED -> Color(0xFFFCA5A5)
    else -> Color(0xFF94A3B8)
}
