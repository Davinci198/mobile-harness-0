package com.jarves.mh.qpython

object QPythonEnv {
    const val USER_BASE = "/root/.local"
    const val USER_BIN = "/root/.local/bin"

    fun envAdditions(): Map<String, String> = mapOf(
        "PYTHONUNBUFFERED" to "1",
        "PIP_USER" to "1",
        "PIP_BREAK_SYSTEM_PACKAGES" to "1",
        "PYTHONUSERBASE" to USER_BASE,
    )

    fun pathPrefix(): List<String> = listOf(USER_BIN)
}
