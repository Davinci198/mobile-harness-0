package com.jarves.mh.runtime

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemPythonPipRepairTest {
    private fun tempRoot(): File = Files.createTempDirectory("mh-python-repair").toFile()

    private fun writeWheel(file: File, content: String) {
        file.parentFile?.mkdirs()
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("pip/__init__.py"))
            zip.write(content.toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("pip-25.1.1.dist-info/RECORD"))
            zip.write("pip/__init__.py,,\n".toByteArray())
            zip.closeEntry()
        }
    }

    @Test
    fun `findSystemPipWheel picks the newest pure python pip wheel`() {
        val root = tempRoot()
        val wheels = File(root, "usr/share/python-wheels").apply { mkdirs() }
        File(wheels, "pip-20.0.2-py2.py3-none-any.whl").writeText("old")
        File(wheels, "pip-25.1.1-py3-none-any.whl").writeText("new")
        File(wheels, "pip-9.0.0-cp314-cp314-linux_aarch64.whl").writeText("binary")
        File(wheels, "notpip-99.0-py3-none-any.whl").writeText("other")

        assertEquals("pip-25.1.1-py3-none-any.whl", findSystemPipWheel(root)?.name)
    }

    @Test
    fun `findSystemPipWheel handles numeric version ordering`() {
        val root = tempRoot()
        val wheels = File(root, "usr/share/python-wheels").apply { mkdirs() }
        File(wheels, "pip-25.9.0-py3-none-any.whl").writeText("nine")
        File(wheels, "pip-25.10.0-py3-none-any.whl").writeText("ten")

        assertEquals("pip-25.10.0-py3-none-any.whl", findSystemPipWheel(root)?.name)
        assertNull(findSystemPipWheel(tempRoot()))
    }

    @Test
    fun `restoreSystemPythonPipFrom removes legacy overlay and extracts pip wheel`() {
        val root = tempRoot()
        val dist = File(root, "usr/lib/python3/dist-packages").apply { mkdirs() }
        val wheels = File(root, "usr/share/python-wheels").apply { mkdirs() }
        writeWheel(File(wheels, "pip-25.1.1-py3-none-any.whl"), "# base pip\n")
        writeWheel(File(wheels, "pip-20.0.2-py2.py3-none-any.whl"), "# legacy pip\n")

        File(dist, "pip/__init__.py").apply { parentFile?.mkdirs(); writeText("# legacy pip\n") }
        File(dist, "pip-20.0.2.egg-info/PKG-INFO").apply { parentFile?.mkdirs(); writeText("legacy") }
        File(dist, "setuptools/__init__.py").apply { parentFile?.mkdirs(); writeText("legacy") }
        File(dist, "setuptools-45.2.0.egg-info/PKG-INFO").apply { parentFile?.mkdirs(); writeText("legacy") }
        File(dist, "wheel/__init__.py").apply { parentFile?.mkdirs(); writeText("legacy") }
        File(dist, "wheel-0.34.2.egg-info/PKG-INFO").apply { parentFile?.mkdirs(); writeText("legacy") }
        File(dist, "pkg_resources/__init__.py").apply { parentFile?.mkdirs(); writeText("legacy") }
        File(dist, "easy_install.py").writeText("legacy")
        File(dist, "__pycache__/old.pyc").apply { parentFile?.mkdirs(); writeText("legacy") }
        File(dist, "packaging-26.0.dist-info/METADATA").apply { parentFile?.mkdirs(); writeText("base") }
        File(dist, "pip-25.1.1.dist-info/METADATA").apply { parentFile?.mkdirs(); writeText("base") }
        File(dist, "wheel-0.46.3.dist-info/METADATA").apply { parentFile?.mkdirs(); writeText("base") }
        File(dist, "keep.txt").writeText("keep")

        assertTrue(restoreSystemPythonPipFrom(root))

        assertEquals("# base pip\n", File(dist, "pip/__init__.py").readText())
        assertTrue(File(dist, "pip-25.1.1.dist-info/RECORD").isFile)
        assertFalse(File(dist, "pip-20.0.2.egg-info").exists())
        assertFalse(File(dist, "setuptools").exists())
        assertFalse(File(dist, "setuptools-45.2.0.egg-info").exists())
        assertFalse(File(dist, "wheel").exists())
        assertFalse(File(dist, "wheel-0.34.2.egg-info").exists())
        assertFalse(File(dist, "pkg_resources").exists())
        assertFalse(File(dist, "easy_install.py").exists())
        assertFalse(File(dist, "__pycache__").exists())
        assertTrue(File(dist, "packaging-26.0.dist-info/METADATA").isFile)
        assertTrue(File(dist, "pip-25.1.1.dist-info/METADATA").isFile)
        assertTrue(File(dist, "wheel-0.46.3.dist-info/METADATA").isFile)
        assertTrue(File(dist, "keep.txt").isFile)
    }

    @Test
    fun `restoreSystemPythonPipFrom returns false without wheel or dist-packages`() {
        val root = tempRoot()
        File(root, "usr/lib/python3/dist-packages").mkdirs()
        assertFalse(restoreSystemPythonPipFrom(root))

        val rootWithWheelOnly = tempRoot()
        writeWheel(
            File(rootWithWheelOnly, "usr/share/python-wheels/pip-25.1.1-py3-none-any.whl"),
            "# base pip\n",
        )
        assertFalse(restoreSystemPythonPipFrom(rootWithWheelOnly))
    }
}
