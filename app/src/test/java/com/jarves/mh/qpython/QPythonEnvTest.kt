package com.jarves.mh.qpython

import org.junit.Assert.assertEquals
import org.junit.Test

class QPythonEnvTest {
    @Test
    fun `envAdditions exposes pip user settings`() {
        assertEquals(
            mapOf(
                "PYTHONUNBUFFERED" to "1",
                "PIP_USER" to "1",
                "PIP_BREAK_SYSTEM_PACKAGES" to "1",
                "PYTHONUSERBASE" to "/root/.local",
            ),
            QPythonEnv.envAdditions(),
        )
    }

    @Test
    fun `pathPrefix prepends user bin`() {
        assertEquals(listOf("/root/.local/bin"), QPythonEnv.pathPrefix())
    }

    @Test
    fun `listEnvAdditions disables PIP_USER while keeping other user-site settings`() {
        val env = QPythonEnv.listEnvAdditions()
        assertEquals("0", env["PIP_USER"])
        assertEquals("1", env["PIP_BREAK_SYSTEM_PACKAGES"])
        assertEquals("1", env["PYTHONUNBUFFERED"])
        assertEquals("/root/.local", env["PYTHONUSERBASE"])
    }
}
