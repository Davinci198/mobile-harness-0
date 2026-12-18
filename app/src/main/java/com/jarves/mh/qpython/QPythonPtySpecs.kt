package com.jarves.mh.qpython

import com.jarves.mh.ui.PtySessionSpec
import java.io.File

const val QPYTHON_PTY_SLUG = "qpython"

fun qpythonConsoleSpec(layout: QPythonHostLayout, title: String): PtySessionSpec = PtySessionSpec(
    slug = QPYTHON_PTY_SLUG,
    projectId = null,
    title = title,
    guestCommand = QPythonPaths.replCommand(),
    guestCwd = QPythonPaths.GUEST_SCRIPTS_DIR,
    extraBinds = QPythonPaths.bindMounts(layout),
    extraEnv = QPythonEnv.envAdditions(),
    prependPath = QPythonEnv.pathPrefix(),
)

fun qpythonScriptSpec(
    layout: QPythonHostLayout,
    hostScript: File,
    existingTitles: List<String>,
): PtySessionSpec? {
    val guest = QPythonPaths.guestPathForHost(layout, hostScript) ?: return null
    return PtySessionSpec(
        slug = QPYTHON_PTY_SLUG,
        projectId = null,
        title = QPythonPaths.uniqueTitle(hostScript.name, existingTitles),
        guestCommand = QPythonPaths.scriptCommand(guest),
        guestCwd = QPythonPaths.guestScriptCwd(guest),
        extraBinds = QPythonPaths.bindMounts(layout),
        extraEnv = QPythonEnv.envAdditions(),
        prependPath = QPythonEnv.pathPrefix(),
    )
}
