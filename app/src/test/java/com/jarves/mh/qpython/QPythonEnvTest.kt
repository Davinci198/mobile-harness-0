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
}
