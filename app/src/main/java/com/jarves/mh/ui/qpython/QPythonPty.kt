package com.jarves.mh.ui.qpython

import android.content.Context
import com.jarves.mh.qpython.QPYTHON_PTY_SLUG
import com.jarves.mh.qpython.QPythonHostLayout
import com.jarves.mh.qpython.QPythonPaths
import com.jarves.mh.qpython.qpythonConsoleSpec
import com.jarves.mh.qpython.qpythonScriptSpec
import com.jarves.mh.runtime.RuntimeInstaller
import com.jarves.mh.ui.PtySessionSpec
import com.jarves.mh.ui.PtySessionSpecProvider
import com.jarves.mh.ui.ptySessionTitles
import com.jarves.mh.ui.startPtySession
import java.io.File

internal class QPythonSessionSpecProvider(
    private val layout: QPythonHostLayout,
) : PtySessionSpecProvider {
    override fun specForNewSession(existingTitles: List<String>): PtySessionSpec =
        qpythonConsoleSpec(layout, QPythonPaths.nextConsoleTitle(existingTitles))
}

internal fun startQPythonScriptSession(
    installer: RuntimeInstaller,
    context: Context,
    layout: QPythonHostLayout,
    hostScript: File,
): Boolean {
    val spec = qpythonScriptSpec(layout, hostScript, ptySessionTitles(QPYTHON_PTY_SLUG)) ?: return false
    return startPtySession(installer, context, spec)
}
