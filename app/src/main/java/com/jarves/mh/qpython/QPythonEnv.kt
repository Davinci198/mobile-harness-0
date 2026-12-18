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

    /**
     * `PIP_USER=1` is parsed as `pip --user` for every subcommand, which makes
     * `pip list` list only user-site packages. All-package queries must
     * explicitly disable it or system packages disappear from the list.
     */
    fun listEnvAdditions(): Map<String, String> = envAdditions() + ("PIP_USER" to "0")
}
