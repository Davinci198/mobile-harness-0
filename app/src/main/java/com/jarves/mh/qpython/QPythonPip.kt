package com.jarves.mh.qpython

import org.json.JSONArray

data class QPythonPackage(
    val name: String,
    val version: String,
)

data class QPythonInstalledPackage(
    val name: String,
    val version: String,
    val userInstalled: Boolean,
)

object QPythonPip {
    private val REQUIREMENT_CHARS = Regex("^[A-Za-z0-9][A-Za-z0-9._+\\[\\],<>=!~*\\-]*$")
    private val PACKAGE_NAME = Regex("^[A-Za-z0-9][A-Za-z0-9._\\-]*$")

    fun isValidRequirement(spec: String): Boolean {
        val trimmed = spec.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.any { it.isWhitespace() || it == ';' || it == '/' || it == '\\' }) return false
        return REQUIREMENT_CHARS.matches(trimmed)
    }

    fun isValidPackageName(name: String): Boolean = PACKAGE_NAME.matches(name)

    fun installCommand(requirement: String): List<String> = listOf(
        "python3", "-m", "pip", "install", "--upgrade", requirement.trim(),
    )

    fun uninstallCommand(name: String): List<String> = listOf(
        "python3", "-m", "pip", "uninstall", "-y", name,
    )

    fun upgradePipCommand(): List<String> = listOf(
        "python3", "-m", "pip", "install", "--upgrade", "pip",
    )

    fun listAllCommand(): List<String> = listOf(
        "python3", "-m", "pip", "list", "--format=json",
    )

    fun listUserCommand(): List<String> = listOf(
        "python3", "-m", "pip", "list", "--user", "--format=json",
    )

    fun parsePackageList(json: String): Result<List<QPythonPackage>> = runCatching {
        val array = JSONArray(json)
        List(array.length()) { index ->
            val item = array.getJSONObject(index)
            QPythonPackage(
                name = item.getString("name"),
                version = item.getString("version"),
            )
        }
    }

    fun mergePackages(
        all: List<QPythonPackage>,
        user: List<QPythonPackage>,
    ): List<QPythonInstalledPackage> {
        val userKeys = user.mapTo(mutableSetOf()) { normalizedName(it.name) }
        val merged = LinkedHashMap<String, QPythonInstalledPackage>()
        for (pkg in all) {
            val key = normalizedName(pkg.name)
            merged[key] = QPythonInstalledPackage(pkg.name, pkg.version, key in userKeys)
        }
        for (pkg in user) {
            val key = normalizedName(pkg.name)
            if (key !in merged) {
                merged[key] = QPythonInstalledPackage(pkg.name, pkg.version, true)
            }
        }
        return merged.values.sortedBy { it.name.lowercase() }
    }

    fun isUninstallAllowed(name: String, packages: List<QPythonInstalledPackage>): Boolean {
        val key = normalizedName(name)
        return packages.any { normalizedName(it.name) == key && it.userInstalled }
    }

    fun isUserPackage(name: String, userPackages: List<QPythonPackage>): Boolean {
        val key = normalizedName(name)
        return userPackages.any { normalizedName(it.name) == key }
    }

    private fun normalizedName(name: String): String = name.lowercase().replace('_', '-')
}
