package com.jarves.mh.ui.qpython

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.jarves.mh.R
import com.jarves.mh.qpython.QPYTHON_PTY_SLUG
import com.jarves.mh.runtime.RuntimeInstaller
import com.jarves.mh.ui.PtyTerminalScreen
import com.jarves.mh.ui.restartActivePtySession

@Composable
internal fun QPythonConsoleTab(vm: QPythonViewModel, qstate: QPythonUiState) {
    val context = LocalContext.current
    val installer = remember { RuntimeInstaller(context.applicationContext) }
    val restartFailed = stringResource(R.string.qpy_console_restart_failed)
    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = {
                    if (!restartActivePtySession(installer, context, QPYTHON_PTY_SLUG)) {
                        Toast.makeText(context, restartFailed, Toast.LENGTH_LONG).show()
                    }
                },
            ) {
                Text(stringResource(R.string.qpy_console_restart))
            }
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            PtyTerminalScreen(
                installer = installer,
                projectSlug = QPYTHON_PTY_SLUG,
                modifier = Modifier.fillMaxSize(),
                quickCommands = emptyList(),
                specProvider = remember(vm.hostLayout) {
                    QPythonSessionSpecProvider(vm.hostLayout)
                },
            )
        }
    }
}
