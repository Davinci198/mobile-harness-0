package com.jarves.mh.qpython

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class QPythonPathsTest {
    private fun tempDir(): File = Files.createTempDirectory("qpy-paths").toFile()

    @Test
    fun `hostLayout maps scripts and projects under qpython`() {
        val base = File("/tmp/x")
        val layout = QPythonPaths.hostLayout(base)
        assertEquals(File(base, "qpython"), layout.root)
        assertEquals(File(base, "qpython/scripts3"), layout.scripts)
        assertEquals(File(base, "qpython/projects3"), layout.projects)
    }

    @Test
    fun `bindMounts exposes host root at both guest paths`() {
        val layout = QPythonPaths.hostLayout(tempDir())
        assertEquals(
            listOf(layout.root.absolutePath to "/qpython", layout.root.absolutePath to "/sdcard/qpython"),
            QPythonPaths.bindMounts(layout),
        )
    }

    @Test
    fun `guest paths map and reject outside files`() {
        val base = tempDir()
        val layout = QPythonPaths.hostLayout(base)
        assertTrue(QPythonPaths.ensureHostLayout(layout))
        val script = File(layout.scripts, "a.py")
        assertEquals("/qpython/scripts3/a.py", QPythonPaths.guestPathForHost(layout, script))
        val outside = File(base, "outside.py").apply { writeText("x") }
        assertNull(QPythonPaths.guestPathForHost(layout, outside))
        assertNull(QPythonPaths.relativePath(layout.root, outside))
    }

    @Test
    fun `hostFile rejects traversal and prefix tricks`() {
        val layout = QPythonPaths.hostLayout(tempDir())
        assertTrue(QPythonPaths.ensureHostLayout(layout))
        val good = QPythonPaths.hostFile(layout.root, "scripts3/a.py")
        assertNotNull(good)
        assertTrue(good!!.canonicalPath.startsWith(layout.root.canonicalPath + File.separator))
        assertNull(QPythonPaths.hostFile(layout.root, "../x"))
        assertNull(QPythonPaths.hostFile(layout.root, "/etc/passwd"))
        assertNull(QPythonPaths.hostFile(layout.root, "scripts3/../../x"))
        assertNull(QPythonPaths.hostFile(layout.root, "scripts3\\a.py"))
    }

    @Test
    fun `normalizeScriptName appends py and rejects bad names`() {
        assertEquals("hello.py", QPythonPaths.normalizeScriptName(" hello "))
        assertEquals("a.py", QPythonPaths.normalizeScriptName("a.py"))
        listOf("", ".", "..", ".hidden", "a/b", "a\\b", "a\u0000b", "x".repeat(256)).forEach {
            assertNull("expected null for ${it.take(20)}", QPythonPaths.normalizeScriptName(it))
        }
    }

    @Test
    fun `listDirectory filters sorts and skips pycache`() {
        val layout = QPythonPaths.hostLayout(tempDir())
        assertTrue(QPythonPaths.ensureHostLayout(layout))
        File(layout.scripts, "b.py").writeText("b")
        File(layout.scripts, "a.py").writeText("a")
        File(layout.scripts, "sub").mkdirs()
        File(layout.scripts, "notes.txt").writeText("n")
        File(layout.scripts, "__pycache__").mkdirs()
        File(layout.scripts, ".hidden.py").writeText("h")

        val entries = QPythonPaths.listDirectory(layout, "scripts3")
        assertEquals(listOf("sub", "a.py", "b.py"), entries.map { it.name })
        assertEquals(listOf(true, false, false), entries.map { it.isDirectory })
        assertEquals(
            listOf("scripts3/sub", "scripts3/a.py", "scripts3/b.py"),
            entries.map { it.relativePath },
        )
    }

    @Test
    fun `nextConsoleTitle and uniqueTitle number duplicates`() {
        assertEquals("Console", QPythonPaths.nextConsoleTitle(emptyList()))
        assertEquals("Console 2", QPythonPaths.nextConsoleTitle(listOf("Console")))
        assertEquals("Console 3", QPythonPaths.nextConsoleTitle(listOf("Console", "Console 2")))
        assertEquals("Console 2", QPythonPaths.nextConsoleTitle(listOf("Console", "Console 3")))
        assertEquals("a.py 2", QPythonPaths.uniqueTitle("a.py", listOf("a.py")))
        assertEquals("a.py", QPythonPaths.uniqueTitle("a.py", listOf("b.py")))
    }

    @Test
    fun `ensureHostLayout creates directories and fails when root is a file`() {
        val goodBase = tempDir()
        val good = QPythonPaths.hostLayout(goodBase)
        assertTrue(QPythonPaths.ensureHostLayout(good))
        assertTrue(good.root.isDirectory && good.scripts.isDirectory && good.projects.isDirectory)

        val badBase = tempDir()
        File(badBase, "qpython").writeText("not a directory")
        assertFalse(QPythonPaths.ensureHostLayout(QPythonPaths.hostLayout(badBase)))
    }

    @Test
    fun `editor guard rejects oversized or wide scripts`() {
        assertTrue(QPythonPaths.isEditableScriptText("print('hi')\n"))
        assertTrue(QPythonPaths.isEditableScriptText("x".repeat(QPythonPaths.MAX_EDITOR_LINE_CHARS)))
        assertTrue(
            QPythonPaths.isEditableScriptText(
                "x\n".repeat(QPythonPaths.MAX_EDITOR_CHARS / 2),
            ),
        )
        assertFalse(QPythonPaths.isEditableScriptText("x".repeat(QPythonPaths.MAX_EDITOR_LINE_CHARS + 1)))
        assertFalse(QPythonPaths.isEditableScriptText("print(1)\n" + "x".repeat(QPythonPaths.MAX_EDITOR_LINE_CHARS + 1)))
        assertFalse(QPythonPaths.isEditableScriptText("x\n".repeat(QPythonPaths.MAX_EDITOR_CHARS / 2) + "x"))
    }

    @Test
    fun `split editor chunks keeps every chunk editable and text identical`() {
        val longLine = "x".repeat(QPythonPaths.MAX_EDITOR_LINE_CHARS * 2 + 123) + "\r\nprint('ok')\r\n"
        val large = "a = 1\n".repeat(5_000)
        listOf(longLine, large, "short\n", "", "x".repeat(QPythonPaths.MAX_EDITOR_LINE_CHARS + 1)).forEach { text ->
            val chunks = QPythonPaths.splitEditorChunks(text)
            assertEquals(text, chunks.joinToString(""))
            assertTrue(chunks.all { QPythonPaths.isEditableScriptText(it) })
        }
        assertEquals(listOf("short\n"), QPythonPaths.splitEditorChunks("short\n"))
        assertTrue(QPythonPaths.splitEditorChunks(longLine).size > 1)
        assertTrue(QPythonPaths.splitEditorChunks(large).size > 1)
    }

    @Test
    fun `guest script cwd and commands`() {
        assertEquals("/qpython/scripts3", QPythonPaths.guestScriptCwd("/qpython/scripts3/x.py"))
        assertEquals("/qpython", QPythonPaths.guestScriptCwd("/qpython/x.py"))
        assertEquals(
            listOf("python3", "-u", "/qpython/scripts3/x.py"),
            QPythonPaths.scriptCommand("/qpython/scripts3/x.py"),
        )
        assertEquals(listOf("python3", "-i"), QPythonPaths.replCommand())
        assertEquals("scripts3", QPythonPaths.relativeChild("", "scripts3"))
        assertEquals("scripts3/sub", QPythonPaths.relativeChild("scripts3", "sub"))
        assertNull(QPythonPaths.relativeChild("scripts3", ".."))
        assertEquals("scripts3", QPythonPaths.parentRelative("scripts3/a.py"))
        assertEquals("", QPythonPaths.parentRelative("scripts3"))
    }
}
