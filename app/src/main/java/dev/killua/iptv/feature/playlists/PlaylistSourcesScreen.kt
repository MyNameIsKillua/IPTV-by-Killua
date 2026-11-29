package dev.killua.iptv.feature.playlists

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.killua.iptv.domain.playlist.PlaylistSource
import dev.killua.iptv.domain.playlist.PlaylistSources

@Composable
fun PlaylistSourcesRoute(viewModel: PlaylistSourcesViewModel, onBack: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    PlaylistSourcesScreen(
        state = state,
        onBack = onBack,
        onAdd = viewModel::add,
        onRename = viewModel::rename,
        onSetEnabled = viewModel::setEnabled,
        onRemove = viewModel::remove,
        onDismissMessage = viewModel::dismissMessage,
    )
}

/**
 * The playlists, and the four things that can be done to one.
 *
 * **One focus target per row**, and the actions behind it rather than beside it. A row carrying a
 * switch and an overflow button is three stops on a remote and reads as one target on a phone;
 * this screen has to be the same screen on a Fire TV Stick, and the everyday action here is not
 * switching a list off - it is watching something, which happens elsewhere entirely. Paying one
 * extra press for an action nobody performs daily buys a row that behaves identically under a
 * finger and under a D-pad.
 *
 * **Adding is a row, not a floating button.** A FAB sits outside the list's focus order, which on
 * a remote means it is reached by guessing. As the first item it is simply where the focus already
 * is when the screen opens - and on an empty list it is the only thing to press.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaylistSourcesScreen(
    state: PlaylistSourcesUiState,
    onBack: () -> Unit,
    onAdd: (url: String, name: String) -> Unit,
    onRename: (id: String, name: String) -> Unit,
    onSetEnabled: (id: String, isEnabled: Boolean) -> Unit,
    onRemove: (id: String) -> Unit,
    onDismissMessage: () -> Unit,
) {
    var adding by remember { mutableStateOf(false) }
    var acting by remember { mutableStateOf<PlaylistSource?>(null) }
    var renaming by remember { mutableStateOf<PlaylistSource?>(null) }
    var removing by remember { mutableStateOf<PlaylistSource?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Playlists") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
            )
        },
    ) { padding ->
        LazyColumn(modifier = Modifier.fillMaxSize().padding(padding)) {
            item {
                AddRow(
                    isFull = state.isFull,
                    isAdding = state.isAdding,
                    onClick = { adding = true },
                )
            }

            state.errorMessage?.let { message ->
                item { NoticeCard(message, MaterialTheme.colorScheme.error, onDismissMessage) }
            }
            state.message?.let { message ->
                item { NoticeCard(message, MaterialTheme.colorScheme.primary, onDismissMessage) }
            }

            if (state.sources.isEmpty()) {
                item { EmptyExplanation() }
                return@LazyColumn
            }

            items(state.sources, key = { it.id }) { source ->
                SourceRow(source = source, onClick = { acting = source })
            }

            item { Footer() }
        }
    }

    if (adding) {
        AddDialog(
            onDismiss = { adding = false },
            onConfirm = { url, name ->
                adding = false
                onAdd(url, name)
            },
        )
    }

    acting?.let { source ->
        ActionsDialog(
            source = source,
            onDismiss = { acting = null },
            onRename = {
                acting = null
                renaming = source
            },
            onToggle = {
                acting = null
                onSetEnabled(source.id, !source.isEnabled)
            },
            onRemove = {
                acting = null
                removing = source
            },
        )
    }

    renaming?.let { source ->
        RenameDialog(
            source = source,
            onDismiss = { renaming = null },
            onConfirm = { name ->
                renaming = null
                onRename(source.id, name)
            },
        )
    }

    removing?.let { source ->
        RemoveDialog(
            source = source,
            onDismiss = { removing = null },
            onConfirm = {
                removing = null
                onRemove(source.id)
            },
        )
    }
}

@Composable
private fun AddRow(isFull: Boolean, isAdding: Boolean, onClick: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
        Button(
            onClick = onClick,
            enabled = !isFull && !isAdding,
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (isAdding) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text("Opening the address…")
                }
            } else {
                Text("Add a playlist")
            }
        }
        if (isFull) {
            Text(
                "That is ${PlaylistSources.MAX_SOURCES} playlists, which is as many as this " +
                    "holds. Remove one to add another.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}

@Composable
private fun SourceRow(source: PlaylistSource, onClick: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    source.label,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = if (source.isEnabled) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                // The host and never the address: the rest of it is the account. See
                // `PlaylistSource.host`.
                Text(
                    source.host,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (source.isCleartext) {
                    Text(
                        "Unencrypted (http)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            Text(
                if (source.isEnabled) "On" else "Off",
                style = MaterialTheme.typography.labelLarge,
                color = if (source.isEnabled) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

@Composable
private fun EmptyExplanation() {
    Column(modifier = Modifier.fillMaxWidth().padding(20.dp)) {
        Text("No playlists yet.", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(10.dp))
        Text(
            "A playlist is an .m3u address that lists channels. Anything that works in Kodi's " +
                "IPTV Simple Client works here, unchanged.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        // The mistake this screen will be asked about, answered before it is made.
        Text(
            "A Kodi repository address is not one. Those hold add-ons rather than channels, and " +
                "nothing in them is a list of programmes to watch.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun Footer() {
    Text(
        "A playlist that is off keeps everything you have marked and watched. Removing one does " +
            "not.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(20.dp),
    )
}

@Composable
private fun NoticeCard(message: String, color: Color, onDismiss: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        color = color.copy(alpha = 0.12f),
        contentColor = color,
        shape = MaterialTheme.shapes.medium,
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, top = 6.dp, bottom = 6.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(message, modifier = Modifier.weight(1f))
            TextButton(onClick = onDismiss) { Text("OK") }
        }
    }
}

@Composable
private fun AddDialog(onDismiss: () -> Unit, onConfirm: (url: String, name: String) -> Unit) {
    var url by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add a playlist") },
        text = {
            Column {
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("Playlist address") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(PlaylistSources.MAX_NAME_CHARACTERS) },
                    label = { Text("Name (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    "The address of an .m3u file. It is opened once now to check it is a " +
                        "playlist, and nothing is saved if it is not.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Button(onClick = { onConfirm(url, name) }, enabled = url.isNotBlank()) { Text("Add") }
        },
        dismissButton = { OutlinedButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ActionsDialog(
    source: PlaylistSource,
    onDismiss: () -> Unit,
    onRename: () -> Unit,
    onToggle: () -> Unit,
    onRemove: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(source.label) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    source.host,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(onClick = onRename, modifier = Modifier.fillMaxWidth()) {
                    Text("Rename")
                }
                OutlinedButton(onClick = onToggle, modifier = Modifier.fillMaxWidth()) {
                    Text(if (source.isEnabled) "Switch off" else "Switch on")
                }
                OutlinedButton(onClick = onRemove, modifier = Modifier.fillMaxWidth()) {
                    Text("Remove")
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun RenameDialog(
    source: PlaylistSource,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var name by remember { mutableStateOf(source.name) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it.take(PlaylistSources.MAX_NAME_CHARACTERS) },
                label = { Text("Name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = { Button(onClick = { onConfirm(name) }) { Text("Save") } },
        dismissButton = { OutlinedButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun RemoveDialog(
    source: PlaylistSource,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Remove ${source.label}?") },
        // Said plainly, because it is the one action here that cannot be undone by repeating it.
        text = {
            Text(
                "Its channels go, and so does what you have marked and how far you have watched " +
                    "in them. Switching it off instead keeps all of that.",
            )
        },
        confirmButton = { Button(onClick = onConfirm) { Text("Remove") } },
        dismissButton = { OutlinedButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
