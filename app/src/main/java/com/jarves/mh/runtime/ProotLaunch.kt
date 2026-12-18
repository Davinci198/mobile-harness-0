package com.jarves.mh.runtime

import java.io.File

internal data class ProotLaunch(
    val argv: List<String>,
    val environment: Map<String, String>,
)

internal fun buildProotArgv(
    prootPath: String,
    rootfs: File,
    workspace: File,
    bridgeDir: File,
    guestWorkspacePath: String,
    guestCwd: String,
    guestCommand: List<String>,
    extraBinds: List<Pair<String, String>> = emptyList(),
    emulateHardLinks: Boolean = true,
): List<String> {
    require(guestWorkspacePath == "/workspace" || WORKSPACE_PATH.matches(guestWorkspacePath)) {
        "Invalid project workspace path"
    }
    validateGuestPath(guestCwd, "guest working directory")
    extraBinds.forEach { (_, guestPath) ->
        validateGuestPath(guestPath, "bind target")
    }

    return buildList {
        add(prootPath)
        if (emulateHardLinks) add("--link2symlink")
        add("-0")
        add("-r")
        add(rootfs.absolutePath)
        add("-b")
        add("/dev")
        add("-b")
        add("/proc")
        add("-b")
        add("/sys")
        listOf("/system", "/apex", "/vendor", "/product").forEach { hostPath ->
            if (File(hostPath).exists()) {
                File(rootfs, hostPath.removePrefix("/")).mkdirs()
                add("-b")
                add(hostPath)
            }
        }
        add("-b")
        add("${workspace.absolutePath}:$guestWorkspacePath")
        add("-b")
        add("${bridgeDir.absolutePath}:/pocket-bridge")
        for ((hostPath, guestPath) in extraBinds) {
            add("-b")
            add("$hostPath:$guestPath")
        }
        add("-w")
        add(guestCwd)
        addAll(guestCommand)
    }
}

internal fun mergeProotEnvironment(
    base: Map<String, String>,
    extra: Map<String, String>,
    prependPath: List<String> = emptyList(),
): Map<String, String> {
    val merged = LinkedHashMap(base)
    merged.putAll(extra)
    if (prependPath.isNotEmpty()) {
        val existing = merged["PATH"].orEmpty().split(':').filter { it.isNotBlank() }
        val combined = (prependPath.filter { it.isNotBlank() } + existing).distinct()
        merged["PATH"] = combined.joinToString(":")
    }
    return merged
}

private val WORKSPACE_PATH = Regex("^/workspace/[a-z0-9](?:[a-z0-9-]{0,62}[a-z0-9])?$")

private fun validateGuestPath(path: String, label: String) {
    require(path.startsWith("/") && path.split('/').none { it == ".." }) {
        "Invalid $label: $path"
    }
}
