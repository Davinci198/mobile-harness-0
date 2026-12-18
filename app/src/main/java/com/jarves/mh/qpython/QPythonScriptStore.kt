package com.jarves.mh.qpython

import java.io.File

class QPythonScriptStore(
    private val layout: QPythonHostLayout,
) {
    fun ensureLayout(): Boolean = QPythonPaths.ensureHostLayout(layout)

    fun list(relativeDir: String): List<QPythonScriptEntry> =
        QPythonPaths.listDirectory(layout, relativeDir)

    fun read(relativePath: String): Result<String> {
        if (!relativePath.endsWith(".py")) return fail("Not a Python script")
        val file = QPythonPaths.hostFile(layout.root, relativePath) ?: return fail("Invalid path")
        if (!file.isFile) return fail("File not found")
        if (file.length() > QPythonPaths.MAX_SCRIPT_BYTES) return fail("Script is too large")
        return runCatching { file.readText(Charsets.UTF_8) }
    }

    fun write(relativePath: String, text: String): Result<Unit> {
        if (!relativePath.endsWith(".py")) return fail("Not a Python script")
        if (text.toByteArray(Charsets.UTF_8).size > QPythonPaths.MAX_SCRIPT_BYTES) {
            return fail("Script is too large")
        }
        val file = QPythonPaths.hostFile(layout.root, relativePath) ?: return fail("Invalid path")
        if (file.parentFile?.isDirectory != true) return fail("Parent directory does not exist")
        return runCatching { file.writeText(text, Charsets.UTF_8) }
    }

    fun create(relativeDir: String, name: String): Result<String> {
        val normalized = QPythonPaths.normalizeScriptName(name) ?: return fail("Invalid script name")
        val relativePath = QPythonPaths.relativeChild(relativeDir, normalized) ?: return fail("Invalid directory")
        val file = QPythonPaths.hostFile(layout.root, relativePath) ?: return fail("Invalid path")
        if (file.parentFile?.isDirectory != true) return fail("Parent directory does not exist")
        if (file.exists()) return fail("File already exists")
        return runCatching {
            file.writeText("", Charsets.UTF_8)
            relativePath
        }
    }

    fun delete(relativePath: String): Result<Unit> {
        if (!relativePath.endsWith(".py")) return fail("Not a Python script")
        val file = QPythonPaths.hostFile(layout.root, relativePath) ?: return fail("Invalid path")
        if (!file.isFile) return fail("File not found")
        return runCatching {
            check(file.delete()) { "Could not delete script" }
        }
    }

    fun rename(relativePath: String, newName: String): Result<String> {
        if (!relativePath.endsWith(".py")) return fail("Not a Python script")
        val normalized = QPythonPaths.normalizeScriptName(newName) ?: return fail("Invalid script name")
        val source = QPythonPaths.hostFile(layout.root, relativePath) ?: return fail("Invalid path")
        if (!source.isFile) return fail("File not found")
        val targetRelative = QPythonPaths.relativeChild(QPythonPaths.parentRelative(relativePath), normalized)
            ?: return fail("Invalid script name")
        if (targetRelative == relativePath) return Result.success(relativePath)
        val target = QPythonPaths.hostFile(layout.root, targetRelative) ?: return fail("Invalid path")
        if (target.exists()) return fail("Target already exists")
        if (target.parentFile?.isDirectory != true) return fail("Parent directory does not exist")
        return runCatching {
            check(source.renameTo(target)) { "Could not rename script" }
            targetRelative
        }
    }

    private fun <T> fail(message: String): Result<T> =
        Result.failure(IllegalArgumentException(message))
}
