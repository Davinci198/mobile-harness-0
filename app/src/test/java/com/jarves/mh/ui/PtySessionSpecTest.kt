package com.jarves.mh.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PtySessionSpecTest {
    @Test
    fun `default spec keeps bash login numeric chips and workspace cwd`() {
        val spec = defaultPtySessionSpec("my-proj", "id1")
        assertEquals(
            PtySessionSpec(
                slug = "my-proj",
                projectId = "id1",
                title = null,
                guestCommand = listOf("/bin/bash", "--login"),
                guestCwd = "/workspace/my-proj",
                extraBinds = emptyList(),
                extraEnv = emptyMap(),
                prependPath = emptyList(),
            ),
            spec,
        )
        assertNull(spec.title)
    }
}
