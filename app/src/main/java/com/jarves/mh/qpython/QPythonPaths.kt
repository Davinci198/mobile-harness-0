package com.jarves.mh.qpython

import java.io.File

data class QPythonHostLayout(
    val root: File,
    val scripts: File,
    val projects: File,
)

data class QPythonScriptEntry(
    val relativePath: String,
    val name: String,
    val isDirectory: Boolean,
)

object QPythonPaths {
    const val GUEST_ROOT = "/qpython"
    const val GUEST_SDCARD_ROOT = "/sdcard/qpython"
    const val GUEST_SCRIPTS_DIR = "/qpython/scripts3"
    const val GUEST_PROJECTS_DIR = "/qpython/projects3"
    const val SCRIPTS_DIR_NAME = "scripts3"
    const val PROJECTS_DIR_NAME = "projects3"
    const val MAX_SCRIPT_BYTES = 1_048_576
    const val MAX_EDITOR_CHARS = 16_000
    const val MAX_EDITOR_LINE_CHARS = 4_000

    fun hostLayout(externalStorageRoot: File): QPythonHostLayout =
        QPythonHostLayout(
            root = File(externalStorageRoot, "qpython"),
            scripts = File(externalStorageRoot, "qpython/$SCRIPTS_DIR_NAME"),
            projects = File(externalStorageRoot, "qpython/$PROJECTS_DIR_NAME"),
        )

    fun ensureHostLayout(layout: QPythonHostLayout): Boolean {
        return runCatching {
            layout.root.mkdirs()
            layout.scripts.mkdirs()
            layout.projects.mkdirs()
            if (!(layout.root.isDirectory && layout.scripts.isDirectory && layout.projects.isDirectory)) {
                return@runCatching false
            }
            if (layout.scripts.listFiles() == null || layout.projects.listFiles() == null) {
                return@runCatching false
            }
            val probe = File(layout.scripts, ".qpy-write-probe-${System.nanoTime()}")
            try {
                probe.writeText("ok")
            } finally {
                probe.delete()
            }
            true
        }.getOrDefault(false)
    }

    fun bindMounts(layout: QPythonHostLayout): List<Pair<String, String>> = listOf(
        layout.root.absolutePath to GUEST_ROOT,
        layout.root.absolutePath to GUEST_SDCARD_ROOT,
    )

    fun ensureGuestMountPoints(rootfs: File): Boolean {
        val points = guestMountPointDirs(rootfs)
        return runCatching {
            points.forEach { it.mkdirs() }
            points.all { it.isDirectory }
        }.getOrDefault(false)
    }

    private fun guestMountPointDirs(rootfs: File): List<File> = listOf(
        File(rootfs, "qpython"),
        File(rootfs, "sdcard/qpython"),
    )

    fun relativePath(root: File, file: File): String? = runCatching {
        val rootPath = root.canonicalPath
        val filePath = file.canonicalPath
        when {
            filePath == rootPath -> ""
            filePath.startsWith(rootPath + File.separator) ->
                filePath.removePrefix(rootPath + File.separator).replace(File.separatorChar, '/')
            else -> null
        }
    }.getOrNull()

    fun hostFile(root: File, relativePath: String): File? {
        if (relativePath.isBlank()) return null
        if (relativePath.startsWith("/") || relativePath.startsWith("\\")) return null
        if (relativePath.any { it == '\\' || it == '\u0000' || it.isISOControl() }) return null
        val segments = relativePath.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        val candidate = File(root, relativePath)
        return if (relativePath(root, candidate) != null) {
            runCatching { candidate.canonicalFile }.getOrNull()
        } else {
            null
        }
    }

    fun guestPathForHost(layout: QPythonHostLayout, hostFile: File): String? {
        val rel = relativePath(layout.root, hostFile) ?: return null
        return if (rel.isEmpty()) GUEST_ROOT else "$GUEST_ROOT/$rel"
    }

    fun guestScriptCwd(guestScriptPath: String): String =
        guestScriptPath.substringBeforeLast('/', GUEST_SCRIPTS_DIR)

    fun scriptCommand(guestScriptPath: String): List<String> =
        listOf("python3", "-u", guestScriptPath)

    fun replCommand(): List<String> = listOf("python3", "-i")

    /**
     * Keeps the Compose editor responsive: a single 46-200 KB minified line
     * makes Android's line breaker spin the main thread into an ANR. Each
     * editor chunk stays within these limits; larger scripts are split into
     * chunks by [splitEditorChunks] and joined back on save/run.
     */
    fun isEditableScriptText(text: String): Boolean {
        if (text.length > MAX_EDITOR_CHARS) return false
        var lineStart = 0
        var index = 0
        while (index < text.length) {
            val c = text[index]
            if (c == '\n' || c == '\r') {
                if (index - lineStart > MAX_EDITOR_LINE_CHARS) return false
                if (c == '\r' && index + 1 < text.length && text[index + 1] == '\n') {
                    index++
                }
                lineStart = index + 1
            }
            index++
        }
        return text.length - lineStart <= MAX_EDITOR_LINE_CHARS
    }

    /**
     * Splits scripts into editor-sized chunks without changing the bytes:
     * concatenating the result always reproduces [text] exactly. Very long
     * lines are split at fixed character boundaries.
     */
    fun splitEditorChunks(text: String): List<String> {
        if (text.isEmpty()) return listOf("")
        if (isEditableScriptText(text)) return listOf(text)

        val chunks = mutableListOf<String>()
        val current = StringBuilder()
        fun flush() {
            if (current.isNotEmpty()) {
                chunks.add(current.toString())
                current.clear()
            }
        }

        var pos = 0
        while (pos < text.length) {
            val newline = text.indexOf('\n', pos)
            val end = if (newline < 0) text.length else newline + 1
            var lineEnd = end
            if (lineEnd > pos && text[lineEnd - 1] == '\n') lineEnd--
            if (lineEnd > pos && text[lineEnd - 1] == '\r') lineEnd--
            val lineLen = lineEnd - pos
            if (lineLen > MAX_EDITOR_LINE_CHARS) {
                flush()
                var offset = pos
                while (offset < end) {
                    val pieceEnd = minOf(offset + MAX_EDITOR_LINE_CHARS, end)
                    chunks.add(text.substring(offset, pieceEnd))
                    offset = pieceEnd
                }
            } else {
                val lineText = text.substring(pos, end)
                if (current.length + lineText.length > MAX_EDITOR_CHARS) flush()
                current.append(lineText)
            }
            pos = end
        }
        flush()
        return chunks.ifEmpty { listOf("") }
    }

    fun normalizeScriptName(input: String): String? {
        val trimmed = input.trim()
        if (trimmed.isEmpty() || trimmed == "." || trimmed == ".." || trimmed.startsWith(".")) return null
        if (trimmed.length > 255) return null
        if (trimmed.any { it == '/' || it == '\\' || it == '\u0000' || it.isISOControl() }) return null
        return if (trimmed.endsWith(".py")) trimmed else "$trimmed.py"
    }

    fun relativeChild(dirRelative: String, name: String): String? {
        if (name.isEmpty() || name == "." || name == "..") return null
        if (name.any { it == '/' || it == '\\' || it == '\u0000' || it.isISOControl() }) return null
        return if (dirRelative.isEmpty()) name else "$dirRelative/$name"
    }

    fun parentRelative(relativePath: String): String =
        if ('/' in relativePath) relativePath.substringBeforeLast('/') else ""

    fun listDirectory(layout: QPythonHostLayout, dirRelativePath: String): List<QPythonScriptEntry> {
        val dir = hostFile(layout.root, dirRelativePath) ?: return emptyList()
        if (!dir.isDirectory) return emptyList()
        val children = dir.listFiles()?.mapNotNull { child ->
            val rel = relativeChild(dirRelativePath, child.name) ?: return@mapNotNull null
            if (relativePath(layout.root, child) == null) return@mapNotNull null
            val isDir = child.isDirectory
            val visible = if (isDir) {
                !child.name.startsWith(".") && child.name != "__pycache__"
            } else {
                child.isFile && child.name.endsWith(".py") && !child.name.startsWith(".")
            }
            if (!visible) return@mapNotNull null
            QPythonScriptEntry(relativePath = rel, name = child.name, isDirectory = isDir)
        }.orEmpty()
        return children.sortedWith(
            compareBy<QPythonScriptEntry>({ !it.isDirectory }, { it.name.lowercase() }),
        )
    }

    fun nextConsoleTitle(existingTitles: List<String>): String {
        if ("Console" !in existingTitles) return "Console"
        var n = 2
        while ("Console $n" in existingTitles) n++
        return "Console $n"
    }

    fun uniqueTitle(base: String, existingTitles: List<String>): String {
        if (base !in existingTitles) return base
        var n = 2
        while ("$base $n" in existingTitles) n++
        return "$base $n"
    }
}
