package com.jarves.mh.ui.qpython

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.jarves.mh.R
import com.jarves.mh.model.DevStack
import com.jarves.mh.ui.AppUiState

@Composable
fun QPythonScreen(
    state: AppUiState,
    onInstallPython: () -> Unit,
    onClose: () -> Unit,
) {
    val vm: QPythonViewModel = viewModel()
    val qstate by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val pythonInstalled = DevStack.PYTHON in state.installedDevStacks

    LaunchedEffect(qstate.message) {
        qstate.message?.let { message ->
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            vm.consumeMessage()
        }
    }

    LaunchedEffect(pythonInstalled) {
        if (pythonInstalled) vm.ensureReady()
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, pythonInstalled) {
        if (!pythonInstalled) {
            onDispose {}
        } else {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) vm.ensureReady()
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
    }

    BackHandler(
        enabled = qstate.tab == QPythonTab.SCRIPTS && qstate.openScriptPath != null,
    ) { vm.closeEditor() }

    when {
        !pythonInstalled -> QPythonInstallGate(state = state, onInstallPython = onInstallPython)
        !qstate.layoutReady -> QPythonPreparingGate()
        !qstate.storageAvailable -> QPythonStorageGate()
        else -> QPythonTabs(vm = vm, qstate = qstate)
    }
}

@Composable
private fun QPythonPreparingGate() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CircularProgressIndicator()
            Text(
                text = stringResource(R.string.qpy_preparing),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun QPythonInstallGate(
    state: AppUiState,
    onInstallPython: () -> Unit,
) {
    val installing = state.devStackInstalling == DevStack.PYTHON
    val failed = state.devStackFailed && state.devStackMessageStack == DevStack.PYTHON
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.qpy_install_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = stringResource(R.string.qpy_install_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stringResource(R.string.qpy_install_size),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                when {
                    installing -> {
                        Text(
                            text = stringResource(R.string.qpy_install_progress),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        LinearProgressIndicator(
                            progress = { state.devStackProgress.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        state.devStackMessage?.takeIf { it.isNotBlank() }?.let { message ->
                            Text(
                                text = message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    failed -> {
                        state.devStackMessage?.takeIf { it.isNotBlank() }?.let { message ->
                            Text(
                                text = message,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        Button(
                            onClick = onInstallPython,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.qpy_install_retry))
                        }
                    }
                    else -> {
                        Button(
                            onClick = onInstallPython,
                            enabled = state.devStackInstalling == null,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.qpy_install_button))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QPythonStorageGate() {
    val context = LocalContext.current
    fun openAllFilesSettings() {
        val appDetails = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}"),
        )
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${context.packageName}"),
            )
        } else {
            appDetails
        }
        runCatching { context.startActivity(intent) }
            .onFailure { runCatching { context.startActivity(appDetails) } }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.qpy_storage_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = stringResource(R.string.qpy_storage_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = { openAllFilesSettings() },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.qpy_storage_button))
                }
            }
        }
    }
}

@Composable
private fun QPythonTabs(vm: QPythonViewModel, qstate: QPythonUiState) {
    val tabs = listOf(
        QPythonTab.CONSOLE to R.string.qpy_tab_console,
        QPythonTab.SCRIPTS to R.string.qpy_tab_scripts,
        QPythonTab.PACKAGES to R.string.qpy_tab_packages,
    )
    Column(Modifier.fillMaxSize()) {
        TabRow(
            selectedTabIndex = tabs.indexOfFirst { it.first == qstate.tab }.coerceAtLeast(0),
        ) {
            tabs.forEach { (tab, labelRes) ->
                Tab(
                    selected = qstate.tab == tab,
                    onClick = { vm.selectTab(tab) },
                    text = { Text(stringResource(labelRes)) },
                )
            }
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            when (qstate.tab) {
                QPythonTab.CONSOLE -> QPythonConsoleTab(vm, qstate)
                QPythonTab.SCRIPTS -> QPythonScriptsTab(vm, qstate, Modifier.fillMaxSize())
                QPythonTab.PACKAGES -> QPythonPackagesTab(vm, qstate, Modifier.fillMaxSize())
            }
        }
    }
}
