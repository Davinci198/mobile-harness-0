package com.jarves.mh.ui.qpython

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jarves.mh.R
import com.jarves.mh.qpython.QPythonScriptEntry
import java.io.File

@Composable
internal fun QPythonScriptsTab(
    vm: QPythonViewModel,
    state: QPythonUiState,
    modifier: Modifier = Modifier,
) {
    var showNewDialog by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    var renameTarget by remember { mutableStateOf<String?>(null) }
    var renameName by remember { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<QPythonScriptEntry?>(null) }

    val openPath = state.openScriptPath
    if (openPath != null) {
        Column(modifier = modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { vm.closeEditor() }) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.qpy_scripts_close),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = File(openPath).name,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (state.editorDirty) {
                        Text(
                            text = stringResource(R.string.qpy_scripts_dirty),
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                TextButton(onClick = { vm.saveScript() }) {
                    Text(stringResource(R.string.qpy_scripts_save))
                }
                TextButton(onClick = { vm.runScript(openPath) }) {
                    Text(stringResource(R.string.qpy_scripts_run))
                }
            }
            if (state.editorChunks.size > 1) {
                val chunkIndex = state.editorChunkIndex.coerceIn(0, state.editorChunks.lastIndex)
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = { vm.showEditorChunk(chunkIndex - 1) },
                        enabled = chunkIndex > 0,
                    ) {
                        Text(stringResource(R.string.qpy_scripts_chunk_prev))
                    }
                    Text(
                        text = stringResource(
                            R.string.qpy_scripts_chunk_status,
                            chunkIndex + 1,
                            state.editorChunks.size,
                        ),
                        modifier = Modifier.weight(1f),
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(
                        onClick = { vm.showEditorChunk(chunkIndex + 1) },
                        enabled = chunkIndex < state.editorChunks.lastIndex,
                    ) {
                        Text(stringResource(R.string.qpy_scripts_chunk_next))
                    }
                }
            }
            BasicTextField(
                value = state.editorText,
                onValueChange = vm::updateEditor,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(12.dp),
                textStyle = TextStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            )
        }
    } else {
        Column(modifier = modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilterChip(
                    selected = state.scriptsRoot == QPythonScriptRoot.SCRIPTS,
                    onClick = { vm.selectScriptRoot(QPythonScriptRoot.SCRIPTS) },
                    label = { Text(stringResource(R.string.qpy_scripts_root_scripts)) },
                )
                FilterChip(
                    selected = state.scriptsRoot == QPythonScriptRoot.PROJECTS,
                    onClick = { vm.selectScriptRoot(QPythonScriptRoot.PROJECTS) },
                    label = { Text(stringResource(R.string.qpy_scripts_root_projects)) },
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = { vm.goUpDirectory() },
                    enabled = state.currentDir != state.scriptsRoot.dirName,
                ) {
                    Icon(
                        imageVector = Icons.Default.ArrowUpward,
                        contentDescription = stringResource(R.string.qpy_scripts_up),
                    )
                }
                Text(
                    text = state.currentDir,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(
                    onClick = {
                        newName = ""
                        showNewDialog = true
                    },
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.qpy_scripts_new))
                }
            }
            if (state.entries.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.qpy_scripts_empty),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f)) {
                    items(items = state.entries, key = { it.relativePath }) { entry ->
                        if (entry.isDirectory) {
                            FolderRow(entry = entry, onClick = { vm.openDirectory(entry.relativePath) })
                        } else {
                            var menuOpen by remember(entry.relativePath) { mutableStateOf(false) }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { vm.openScript(entry.relativePath) }
                                    .padding(start = 16.dp, top = 2.dp, bottom = 2.dp, end = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Code,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    text = entry.name,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Box {
                                    IconButton(onClick = { menuOpen = true }) {
                                        Icon(
                                            imageVector = Icons.Default.MoreVert,
                                            contentDescription = stringResource(R.string.health_more_options),
                                        )
                                    }
                                    DropdownMenu(
                                        expanded = menuOpen,
                                        onDismissRequest = { menuOpen = false },
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.qpy_scripts_run)) },
                                            onClick = {
                                                menuOpen = false
                                                vm.runScript(entry.relativePath)
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.qpy_scripts_rename)) },
                                            onClick = {
                                                menuOpen = false
                                                renameName = entry.name
                                                renameTarget = entry.relativePath
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.qpy_scripts_delete_confirm)) },
                                            onClick = {
                                                menuOpen = false
                                                deleteTarget = entry
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showNewDialog) {
        AlertDialog(
            onDismissRequest = { showNewDialog = false },
            title = { Text(stringResource(R.string.qpy_scripts_new_title)) },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text(stringResource(R.string.qpy_scripts_name_label)) },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.newScript(newName)
                        showNewDialog = false
                    },
                    enabled = newName.isNotBlank(),
                ) {
                    Text(stringResource(R.string.qpy_scripts_create))
                }
            },
            dismissButton = {
                TextButton(onClick = { showNewDialog = false }) {
                    Text(stringResource(R.string.qpy_scripts_cancel))
                }
            },
        )
    }

    renameTarget?.let { targetPath ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text(stringResource(R.string.qpy_scripts_rename_title)) },
            text = {
                OutlinedTextField(
                    value = renameName,
                    onValueChange = { renameName = it },
                    label = { Text(stringResource(R.string.qpy_scripts_name_label)) },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.renameScript(targetPath, renameName)
                        renameTarget = null
                    },
                    enabled = renameName.isNotBlank(),
                ) {
                    Text(stringResource(R.string.qpy_scripts_rename))
                }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) {
                    Text(stringResource(R.string.qpy_scripts_cancel))
                }
            },
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text(stringResource(R.string.qpy_scripts_delete_title)) },
            text = { Text(stringResource(R.string.qpy_scripts_delete_message, target.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.deleteScript(target.relativePath)
                        deleteTarget = null
                    },
                ) {
                    Text(stringResource(R.string.qpy_scripts_delete_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text(stringResource(R.string.qpy_scripts_cancel))
                }
            },
        )
    }
}

@Composable
private fun FolderRow(
    entry: QPythonScriptEntry,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Default.Folder,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = entry.name,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
