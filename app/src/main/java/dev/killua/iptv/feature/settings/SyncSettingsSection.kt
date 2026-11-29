package dev.killua.iptv.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.killua.iptv.data.sync.AndroidSync
import dev.killua.iptv.domain.sync.SyncLogin
import dev.killua.iptv.domain.sync.SyncStatus
import dev.killua.iptv.ui.components.releasesFocusVertically
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/**
 * Connecting this device to the owner's own sync server, and what the last sync did.
 *
 * The address is not shown once connected, the same rule as the provider's: a settings screen ends
 * up in screenshots. The password field is never pre-filled and is cleared once connected.
 */
@Composable
fun SyncSettingsSection(sync: AndroidSync) {
    val on by sync.isOn.collectAsStateWithLifecycle()
    val status by sync.status.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { sync.refresh() }

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (on) {
            Text(statusLine(status), style = MaterialTheme.typography.bodyLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    onClick = { scope.launch { sync.syncNow() } },
                    enabled = status != SyncStatus.Running,
                ) { Text(if (status == SyncStatus.Running) "Syncing…" else "Sync now") }
                OutlinedButton(onClick = { scope.launch { sync.turnOff() } }) { Text("Turn off sync") }
            }
            Text(
                "Syncs when the app opens, every five minutes while it is open, and when you leave " +
                    "it. Progress, favourites, your list and recent channels travel; each device " +
                    "keeps its own file on your server. Turning it off forgets the login here and " +
                    "leaves the files on the server alone.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@Column
        }

        var address by rememberSaveable { mutableStateOf("") }
        var username by rememberSaveable { mutableStateOf("") }
        // Not saveable on purpose: a password has no business in saved instance state.
        var password by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        var message by remember { mutableStateOf<String?>(null) }

        OutlinedTextField(
            value = address,
            onValueChange = { address = it },
            label = { Text("Server address") },
            placeholder = { Text("https://pi.your-tailnet.ts.net/") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth().releasesFocusVertically(),
        )
        OutlinedTextField(
            value = username,
            onValueChange = { username = it },
            label = { Text("Username") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().releasesFocusVertically(),
        )
        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            label = { Text("Password") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth().releasesFocusVertically(),
        )
        Button(
            onClick = {
                busy = true
                message = null
                scope.launch {
                    message = sync.connect(SyncLogin(address.trim(), username.trim(), password))
                    if (message == null) password = ""
                    busy = false
                }
            },
            enabled = !busy,
        ) { Text(if (busy) "Connecting…" else "Connect") }
        (message ?: (status as? SyncStatus.Failed)?.reason)?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }
        Text(
            "Your own server - for example a WebDAV share on your Raspberry Pi, reached over " +
                "Tailscale. Connect your computers to the same address and every device stays in " +
                "step, with no export and import. The password is encrypted on this device and goes " +
                "nowhere but that server.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun statusLine(status: SyncStatus): String = when (status) {
    SyncStatus.Off -> "Off"
    SyncStatus.Waiting -> "Connected, not synced yet"
    SyncStatus.Running -> "Syncing…"
    is SyncStatus.Done -> buildString {
        append("Synced at ${time(status.atEpochMillis)}")
        append(
            when (status.otherDevices) {
                0 -> ", no other device yet"
                1 -> " with 1 other device"
                else -> " with ${status.otherDevices} other devices"
            },
        )
        if (status.changed > 0) append(", ${status.changed} ${if (status.changed == 1) "change" else "changes"}")
        if (status.skipped > 0) append(". ${status.skipped} file(s) from a newer version were skipped - update that device")
    }
    is SyncStatus.Failed -> "Failed at ${time(status.atEpochMillis)}: ${status.reason}"
}

private fun time(epochMillis: Long): String =
    DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(epochMillis))
