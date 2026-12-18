package com.jarves.mh.ui

data class PtySessionSpec(
    val slug: String,
    val projectId: String? = null,
    val title: String? = null,
    val guestCommand: List<String> = listOf("/bin/bash", "--login"),
    val guestCwd: String = "/workspace/$slug",
    val extraBinds: List<Pair<String, String>> = emptyList(),
    val extraEnv: Map<String, String> = emptyMap(),
    val prependPath: List<String> = emptyList(),
)

fun interface PtySessionSpecProvider {
    fun specForNewSession(existingTitles: List<String>): PtySessionSpec
}

fun defaultPtySessionSpec(slug: String, projectId: String?): PtySessionSpec =
    PtySessionSpec(slug = slug, projectId = projectId, title = null)
