package dev.alsatianconsulting.cryptocontainer.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.alsatianconsulting.cryptocontainer.usb.UsbMountOptions
import dev.alsatianconsulting.cryptocontainer.usb.UsbVolumeType

/**
 * Unlock dialog for an external (USB) VeraCrypt drive.
 *
 * Safety model:
 *  - Opens READ-ONLY by default, so nothing can be altered by accident.
 *  - Auto-detect finds the outer or the hidden volume from the password alone, like desktop VeraCrypt.
 *  - Read/write on an outer volume can destroy a hidden volume that lives inside it. The
 *    "Protect hidden volume" option takes the hidden volume's password so writes that would
 *    touch it are blocked instead.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UsbUnlockDialog(
    onDismiss: () -> Unit,
    onConfirm: (password: CharArray, options: UsbMountOptions) -> Unit
) {
    var password by remember { mutableStateOf("") }
    var pimText by remember { mutableStateOf("") }
    var type by remember { mutableStateOf(UsbVolumeType.AUTO) }
    var readOnly by remember { mutableStateOf(true) }
    var keyfiles by remember { mutableStateOf<List<String>>(emptyList()) }
    var protect by remember { mutableStateOf(false) }
    var protPassword by remember { mutableStateOf("") }
    var protPimText by remember { mutableStateOf("") }
    var protKeyfiles by remember { mutableStateOf<List<String>>(emptyList()) }

    val keyfilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) keyfiles = uris.map { it.toString() }
    }
    val protKeyfilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) protKeyfiles = uris.map { it.toString() }
    }

    val canProtect = !readOnly && type != UsbVolumeType.HIDDEN
    val protectionReady = !protect || !canProtect || protPassword.isNotEmpty() || protKeyfiles.isNotEmpty()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Unlock USB VeraCrypt Drive") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SecureTextField(
                    value = password, onValueChange = { password = it },
                    label = "Password", modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = pimText, onValueChange = { pimText = it.filter(Char::isDigit).take(7) },
                    label = { Text("PIM (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth()
                )
                KeyfilePickerField(
                    label = "Keyfiles (optional)", selectedUris = keyfiles,
                    onPick = { keyfilePicker.launch(arrayOf("*/*")) }, onClear = { keyfiles = emptyList() }
                )

                Text("Volume", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(type == UsbVolumeType.AUTO, { type = UsbVolumeType.AUTO }, { Text("Auto-detect") })
                    FilterChip(type == UsbVolumeType.STANDARD, { type = UsbVolumeType.STANDARD }, { Text("Outer") })
                    FilterChip(type == UsbVolumeType.HIDDEN, { type = UsbVolumeType.HIDDEN }, { Text("Hidden") })
                }
                Text(
                    "Auto-detect tries the outer volume, then the hidden one, using your password.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Read-only (recommended)")
                        Text(
                            "Nothing on the drive can be changed.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = readOnly, onCheckedChange = { readOnly = it })
                }

                if (!readOnly && type != UsbVolumeType.HIDDEN) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Protect hidden volume")
                            Text(
                                "Writing to an outer volume can silently destroy a hidden volume inside it. " +
                                    "Enter the hidden volume's password to block any write that would touch it.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(checked = protect, onCheckedChange = { protect = it })
                    }
                    if (protect) {
                        SecureTextField(
                            value = protPassword, onValueChange = { protPassword = it },
                            label = "Hidden volume password", modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = protPimText, onValueChange = { protPimText = it.filter(Char::isDigit).take(7) },
                            label = { Text("Hidden volume PIM (optional)") }, singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        KeyfilePickerField(
                            label = "Hidden volume keyfiles (optional)", selectedUris = protKeyfiles,
                            onPick = { protKeyfilePicker.launch(arrayOf("*/*")) }, onClear = { protKeyfiles = emptyList() }
                        )
                    } else {
                        Text(
                            "Protection is off. If this drive has a hidden volume, writing may corrupt it.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val options = UsbMountOptions(
                        volumeType = if (canProtect && protect) UsbVolumeType.STANDARD else type,
                        pim = pimText.toIntOrNull() ?: 0,
                        readOnly = readOnly,
                        keyfileUris = keyfiles,
                        protectionPassword = if (canProtect && protect) protPassword.toCharArray() else null,
                        protectionPim = protPimText.toIntOrNull() ?: 0,
                        protectionKeyfileUris = if (canProtect && protect) protKeyfiles else emptyList()
                    )
                    val pw = password.toCharArray()
                    password = ""; protPassword = ""
                    onConfirm(pw, options)
                },
                enabled = (password.isNotEmpty() || keyfiles.isNotEmpty()) && protectionReady
            ) { Text("Unlock") }
        },
        dismissButton = { Button(onClick = onDismiss) { Text("Cancel") } }
    )
}
