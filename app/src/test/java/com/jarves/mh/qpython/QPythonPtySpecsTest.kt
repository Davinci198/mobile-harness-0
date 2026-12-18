package com.jarves.mh.qpython

import com.jarves.mh.ui.PtySessionSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

class QPythonPtySpecsTest {
    private fun layout(): QPythonHostLayout {
        val base = Files.createTempDirectory("qpy-pty").toFile()
        val layout = QPythonPaths.hostLayout(base)
        QPythonPaths.ensureHostLayout(layout)
        return layout
    }

    @Test
    fun `console spec uses proot python env binds and scripts cwd`() {
        val layout = layout()
        val spec = qpythonConsoleSpec(layout, "Console")
        assertEquals(
            PtySessionSpec(
                slug = QPYTHON_PTY_SLUG,
                projectId = null,
                title = "Console",
                guestCommand = listOf("python3", "-i"),
                guestCwd = "/qpython/scripts3",
                extraBinds = listOf(
                    layout.root.absolutePath to "/qpython",
                    layout.root.absolutePath to "/sdcard/qpython",
                ),
                extraEnv = mapOf(
                    "PYTHONUNBUFFERED" to "1",
                    "PIP_USER" to "1",
                    "PIP_BREAK_SYSTEM_PACKAGES" to "1",
                    "PYTHONUSERBASE" to "/root/.local",
                ),
                prependPath = listOf("/root/.local/bin"),
            ),
            spec,
        )
    }

    @Test
    fun `script spec maps command cwd and unique title`() {
        val base = Files.createTempDirectory("qpy-pty-script").toFile()
        val layout = QPythonPaths.hostLayout(base)
        QPythonPaths.ensureHostLayout(layout)
        val script = File(layout.scripts, "a.py").apply { writeText("print(1)") }

        val first = qpythonScriptSpec(layout, script, emptyList())
        assertNotNull(first)
        assertEquals(listOf("python3", "-u", "/qpython/scripts3/a.py"), first!!.guestCommand)
        assertEquals("/qpython/scripts3", first.guestCwd)
        assertEquals("a.py", first.title)
        assertEquals("qpython", first.slug)

        val second = qpythonScriptSpec(layout, script, listOf("a.py"))
        assertEquals("a.py 2", second!!.title)

        val subdir = File(layout.scripts, "sub").apply { mkdirs() }
        val nested = File(subdir, "b.py").apply { writeText("print(2)") }
        val nestedSpec = qpythonScriptSpec(layout, nested, emptyList())
        assertEquals("/qpython/scripts3/sub/b.py", nestedSpec!!.guestCommand.last())
        assertEquals("/qpython/scripts3/sub", nestedSpec.guestCwd)

        val outside = File(base, "outside.py").apply { writeText("x") }
        assertNull(qpythonScriptSpec(layout, outside, emptyList()))
    }
}
