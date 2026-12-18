package com.jarves.mh.qpython

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class QPythonScriptStoreTest {
    private fun tempLayout(): QPythonHostLayout {
        val base = Files.createTempDirectory("qpy-store").toFile()
        return QPythonPaths.hostLayout(base)
    }

    @Test
    fun `ensureLayout creates scripts and projects dirs`() {
        val layout = tempLayout()
        val store = QPythonScriptStore(layout)
        assertTrue(store.ensureLayout())
        assertTrue(layout.root.isDirectory)
        assertTrue(layout.scripts.isDirectory)
        assertTrue(layout.projects.isDirectory)
    }

    @Test
    fun `create appends py and refuses duplicates`() {
        val layout = tempLayout()
        val store = QPythonScriptStore(layout)
        assertTrue(store.ensureLayout())
        val created = store.create("scripts3", "foo").getOrThrow()
        assertEquals("scripts3/foo.py", created)
        assertTrue(File(layout.scripts, "foo.py").isFile)
        assertTrue(store.create("scripts3", "foo").isFailure)
        assertTrue(store.create("scripts3", "../x").isFailure)
        assertTrue(store.create("scripts3", "..").isFailure)
    }

    @Test
    fun `read write roundtrip utf8 and rejects large files`() {
        val layout = tempLayout()
        val store = QPythonScriptStore(layout)
        assertTrue(store.ensureLayout())
        val text = "print('salut')\n"
        assertTrue(store.write("scripts3/ü.py", text).isSuccess)
        assertEquals(text, store.read("scripts3/ü.py").getOrThrow())

        assertTrue(store.write("scripts3/big.py", "x".repeat(QPythonPaths.MAX_SCRIPT_BYTES + 1)).isFailure)
        File(layout.scripts, "huge.py").writeText("x".repeat(QPythonPaths.MAX_SCRIPT_BYTES + 1))
        assertTrue(store.read("scripts3/huge.py").isFailure)
        assertTrue(store.write("scripts3/notes.txt", "x").isFailure)
        assertTrue(store.read("scripts3/notes.txt").isFailure)
    }

    @Test
    fun `traversal and outside paths are rejected`() {
        val layout = tempLayout()
        val store = QPythonScriptStore(layout)
        assertTrue(store.ensureLayout())
        val outside = File(layout.root.parentFile, "outside.py")
        assertTrue(store.write("scripts3/../../outside.py", "x").isFailure)
        assertTrue(store.write("/etc/x.py", "x").isFailure)
        assertTrue(store.write("scripts3\\x.py", "x").isFailure)
        assertTrue(store.delete("scripts3/../../outside.py").isFailure)
        assertTrue(store.write("notes.txt", "x").isFailure)
        assertFalse(outside.exists())
    }

    @Test
    fun `rename refuses collision and delete removes`() {
        val layout = tempLayout()
        val store = QPythonScriptStore(layout)
        assertTrue(store.ensureLayout())
        store.create("scripts3", "a").getOrThrow()
        store.create("scripts3", "b").getOrThrow()

        assertTrue(store.rename("scripts3/a.py", "b").isFailure)
        assertTrue(File(layout.scripts, "a.py").isFile)

        val renamed = store.rename("scripts3/a.py", "c").getOrThrow()
        assertEquals("scripts3/c.py", renamed)
        assertFalse(File(layout.scripts, "a.py").exists())
        assertTrue(File(layout.scripts, "c.py").isFile)

        assertTrue(store.delete("scripts3/c.py").isSuccess)
        assertFalse(File(layout.scripts, "c.py").exists())
        assertTrue(store.delete("scripts3/c.py").isFailure)
    }
}
