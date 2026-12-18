package com.jarves.mh.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ProotLaunchTest {
    private fun tempDir(): File = Files.createTempDirectory("proot-launch").toFile()

    @Test
    fun `buildProotArgv includes workspace, extra binds, workdir, and command`() {
        val rootfs = tempDir()
        val workspace = tempDir()
        val bridge = tempDir()
        val hostQpython = tempDir()
        val argv = buildProotArgv(
            prootPath = "/native/proot",
            rootfs = rootfs,
            workspace = workspace,
            bridgeDir = bridge,
            guestWorkspacePath = "/workspace",
            guestCwd = "/qpython/scripts3",
            guestCommand = listOf("python3", "-i"),
            extraBinds = listOf(
                hostQpython.absolutePath to "/qpython",
                hostQpython.absolutePath to "/sdcard/qpython",
            ),
        )
        assertEquals("/native/proot", argv.first())
        val pairs = argv.windowed(2)
        assertTrue(pairs.contains(listOf("-r", rootfs.absolutePath)))
        assertTrue(pairs.contains(listOf("-b", "${workspace.absolutePath}:/workspace")))
        assertTrue(pairs.contains(listOf("-b", "${bridge.absolutePath}:/pocket-bridge")))
        assertTrue(pairs.contains(listOf("-b", "${hostQpython.absolutePath}:/qpython")))
        assertTrue(pairs.contains(listOf("-b", "${hostQpython.absolutePath}:/sdcard/qpython")))
        assertTrue(pairs.contains(listOf("-w", "/qpython/scripts3")))
        assertEquals(listOf("python3", "-i"), argv.takeLast(2))
    }

    @Test
    fun `buildProotArgv rejects bad bind targets and workdirs`() {
        val rootfs = tempDir()
        val workspace = tempDir()
        val bridge = tempDir()
        fun build(
            guestCwd: String = "/workspace",
            extraBinds: List<Pair<String, String>> = emptyList(),
        ): List<String> = buildProotArgv(
            prootPath = "/native/proot",
            rootfs = rootfs,
            workspace = workspace,
            bridgeDir = bridge,
            guestWorkspacePath = "/workspace",
            guestCwd = guestCwd,
            guestCommand = listOf("true"),
            extraBinds = extraBinds,
        )

        assertThrows(IllegalArgumentException::class.java) {
            build(extraBinds = listOf("/host" to "qpython"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            build(extraBinds = listOf("/host" to "/qpython/../etc"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            build(guestCwd = "/qpython/../")
        }
    }

    @Test
    fun `mergeProotEnvironment prepends path and applies overrides`() {
        val base = mapOf("PATH" to "/usr/bin:/bin", "HOME" to "/root")
        val merged = mergeProotEnvironment(
            base = base,
            extra = mapOf("PIP_USER" to "1"),
            prependPath = listOf("/root/.local/bin"),
        )
        assertEquals(
            mapOf("PATH" to "/root/.local/bin:/usr/bin:/bin", "HOME" to "/root", "PIP_USER" to "1"),
            merged,
        )
        assertEquals(base, mergeProotEnvironment(base, emptyMap()))
        assertEquals(
            "/root/.local/bin:/custom",
            mergeProotEnvironment(
                base = base,
                extra = mapOf("PATH" to "/custom"),
                prependPath = listOf("/root/.local/bin"),
            )["PATH"],
        )
    }
}
