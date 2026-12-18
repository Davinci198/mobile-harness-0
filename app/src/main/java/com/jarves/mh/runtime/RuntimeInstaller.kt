package com.jarves.mh.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.system.Os
import com.jarves.mh.BuildConfig
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import com.jarves.mh.model.AgentKind
import com.jarves.mh.model.DevStack
import com.jarves.mh.tools.skill.BundledSkills
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream
import org.json.JSONObject

data class InstalledRuntime(
    val proot: File,
    val rootfs: File,
)

data class RuntimeInstallProgress(
    val message: String,
    val fraction: Float,
    val downloadedBytes: Long? = null,
    val totalBytes: Long? = null,
    val terminalLine: String? = null,
    val indeterminate: Boolean = false,
    val event: RuntimeInstallEvent = RuntimeInstallEvent.STAGE,
)

data class AgentUpdateInfo(
    val installedVersion: String,
    val latestVersion: String,
)

private const val L2S_PREFIX = ".l2s."

enum class RuntimeInstallEvent { STAGE, COMMAND, OUTPUT, DOWNLOAD, COMMAND_COMPLETED, COMPLETED }

/**
 * Repairs what `--link2symlink` leaves behind after an apt run.
 *
 * Every `link(2)` becomes a symlink to an absolute `/data/.../.l2s.*` file, so
 * dpkg's `status-old` backup and the coreutils/perl shims in `usr/bin` end up as
 * links pointing outside the rootfs. The next apt run then fails with
 * `error creating new backup file '/var/lib/dpkg/status-old': Permission
 * denied`, which leaves the package database half-installed and breaks every
 * later install. Materialising the shims as real copies and dropping the
 * temporaries is what the canonical builder does for the same reason.
 */
internal fun repairLink2symlinkArtifacts(rootfs: File) {
    if (!rootfs.isDirectory) return
    listOf("usr/bin", "usr/sbin", "bin", "sbin").forEach { dir ->
        val dirFile = File(rootfs, dir)
        dirFile.listFiles()?.forEach { link ->
            val target = try {
                val path = link.toPath()
                if (!java.nio.file.Files.isSymbolicLink(path)) return@forEach
                File(java.nio.file.Files.readSymbolicLink(path).toString())
            } catch (_: Exception) {
                return@forEach
            }
            // Only the .l2s.* names that --link2symlink itself creates. Matching on
            // the host path prefix instead would copy a guest symlink that points at
            // an absolute host path such as /usr/bin/dash into the rootfs.
            if (!target.name.startsWith(L2S_PREFIX)) return@forEach
            if (!target.isFile) return@forEach
            link.delete()
            target.copyTo(link, overwrite = true)
            runCatching { link.setExecutable(true, false) }
        }
    }
    // proot turns hard links into a symlink plus a .l2s.* sidecar that holds the
    // bytes. apt leaves those sidecars scattered across the bin dirs and a later
    // dpkg run trips over them, so they must go. Only clean inside the bin dirs:
    // tools like uv also rely on link(2) and keep live .l2s.* sidecars outside
    // them (e.g. under ~/.hermes/cache), which would break if swept blindly.
    listOf("usr/bin", "usr/sbin", "bin", "sbin").forEach { dir ->
        File(rootfs, dir).listFiles()?.forEach { it ->
            if (it.name.startsWith(L2S_PREFIX)) it.delete()
        }
    }
    File(rootfs, "var/lib/dpkg/status-old").delete()
    File(rootfs, "var/lib/dpkg/status-new").delete()
}

/**
 * True when an overlay archive entry may never replace an identical path that is
 * already installed in the runtime. Stack bundles are only additive by contract:
 * the Core bundle owns the base system. The legacy Python 3.8 overlay, however,
 * was built against Ubuntu 20.04 and ships its own glibc 2.31 multilib plus a
 * `usr/bin/python3` symlink. Applied over the 26.04 Core it regressed libc 2.43
 * back to 2.31 (107 base libraries, including the loader) and re-pointed
 * `/usr/bin/python3` at Python 3.8, so every fresh install after it broke and
 * `pip`/build tools refused to stay installed. Guarding the base multilib and
 * the default Python keeps the Core authoritative while overlays still add
 * their own files freely.
 */
internal fun isCoreSystemPathOverlayGuarded(cleanName: String): Boolean {
    if (cleanName == "usr/lib/aarch64-linux-gnu") return true
    if (cleanName.startsWith("usr/lib/aarch64-linux-gnu/")) return true
    if (cleanName.startsWith("usr/lib/gcc/")) return true
    if (!cleanName.startsWith("usr/bin/")) return false
    val name = cleanName.substringAfterLast('/')
    return name == "easy_install" ||
        name.startsWith("python3") || name.startsWith("pip")
}

/** Existing base-system paths an additive stack overlay may never replace. */
private fun overlayMustNotReplace(existing: Boolean, cleanName: String): Boolean =
    existing && isCoreSystemPathOverlayGuarded(cleanName)

/**
 * Normalizes /etc/hosts for the guest.
 *
 * The base image only pins models.opencode.ai, so nothing maps "localhost".
 * Antigravity's OAuth login starts a loopback callback on "localhost" and
 * otherwise fails at startup ("listen tcp: lookup localhost on <dns>: no such
 * host"). This guarantees the standard loopback aliases, refreshes the
 * A-record pin for models.opencode.ai, and keeps user-added lines — while
 * staying idempotent on every startup.
 */
internal fun rewriteGuestHosts(hostsFile: File, ipv4Pin: String?) {
    val previous = runCatching { hostsFile.readText() }.getOrDefault("")
    val lines = previous.lineSequence().toList()
    val hasLocalhost = lines.any { line ->
        line.split(Regex("\\s+")).drop(1).contains("localhost")
    }
    if (ipv4Pin == null && hasLocalhost) return
    val desiredLoopback = listOf(
        "127.0.0.1 localhost",
        "127.0.1.1 guest",
        "::1 localhost ip6-localhost ip6-loopback",
    )
    // Keep every existing non-blank line except the models.opencode.ai pin, which
    // is regenerated below so the A-record tracks the pinned address. Existing
    // loopback aliases are preserved verbatim (never dropped and re-derived),
    // which keeps the rewrite idempotent: dropping them made `hasLocalhost` flip
    // to false on the next boot and re-add duplicates.
    val kept = lines
        .filter { it.isNotBlank() && !it.contains(" models.opencode.ai") }
        .map { it.trim() }
        .toList()
    val present = kept.toSet()
    val missing = desiredLoopback.filter { it !in present }
    val updated = buildString {
        for (line in kept) append(line).append("\n")
        for (line in missing) append(line).append("\n")
        if (ipv4Pin != null) append(ipv4Pin).append(" models.opencode.ai\n")
    }
    hostsFile.parentFile?.mkdirs()
    hostsFile.writeText(updated)
}


internal data class RuntimeBundle(
    val label: String,
    val fileName: String,
    val sha256: String,
    val compressedBytes: Long,
)

/** Recursively removes a file, directory or symlink, failing loudly if it survives. */
internal fun removePathFrom(file: File) {
    if (file.isDirectory && !java.nio.file.Files.isSymbolicLink(file.toPath())) {
        check(file.deleteRecursively()) { "Could not remove ${file.name}" }
    } else if (file.exists() || java.nio.file.Files.isSymbolicLink(file.toPath())) {
        check(file.delete()) { "Could not remove ${file.name}" }
    }
}

/**
 * Removes the optional legacy Python 3.8 bundle from a rootfs that has no
 * system interpreter. When Ubuntu already provides Python, use
 * [removePythonStackArtifacts] so the base interpreter survives.
 */
internal fun removePythonStackFrom(root: File) {
    listOf(
        ".pocket-python-tools-version",
        "usr/bin/python3",
        "usr/bin/pip",
        "usr/bin/pip3",
        "usr/lib/python3",
        "usr/share/python3",
        "usr/share/python-wheels",
        "usr/share/python3-wheels",
        "root/.cache/pip",
    ).forEach { removePathFrom(File(root, it)) }
    listOf("usr/bin", "usr/local/bin", "usr/lib", "usr/local/lib", "usr/lib/aarch64-linux-gnu")
        .flatMap { directory ->
            File(root, directory)
                .listFiles()
                .orEmpty()
                .filter { it.name.startsWith("python3.") || it.name.startsWith("libpython3.") }
                .map { File(root, it.absolutePath.removePrefix(root.absolutePath).removePrefix("/")) }
        }
        .forEach { removePathFrom(it) }
}

private val SYSTEM_PYTHON_BINARY = Regex("^python3\\.(\\d+)$")

/** True when the rootfs has an Ubuntu-provided Python (everything except the legacy 3.8 bundle). */
internal fun hasSystemPythonInterpreter(root: File): Boolean =
    File(root, "usr/bin")
        .listFiles()
        .orEmpty()
        .mapNotNull { SYSTEM_PYTHON_BINARY.matchEntire(it.name)?.groupValues?.get(1) }
        .any { minor -> minor != "8" }

private fun removeLegacyPython38Paths(root: File) {
    listOf(
        "usr/bin/python3.8",
        "usr/bin/python3.8-config",
        "usr/local/bin/python3.8",
        "usr/lib/python3.8",
        "usr/local/lib/python3.8",
    ).forEach { removePathFrom(File(root, it)) }
    listOf("usr/lib", "usr/local/lib", "usr/lib/aarch64-linux-gnu")
        .flatMap { directory ->
            File(root, directory)
                .listFiles()
                .orEmpty()
                .filter { it.name.startsWith("libpython3.8") }
                .map { entry -> File(root, entry.absolutePath.removePrefix(root.absolutePath).removePrefix("/")) }
        }
        .forEach { removePathFrom(it) }
}

/**
 * Removes the legacy Python 3.8 bundle (if it was ever extracted) without
 * touching the Ubuntu Python/pip that Hermes and other tools use. Returns
 * whether the system pip environment was repaired after removing the overlay.
 */
internal fun removeLegacyPythonOverlayFrom(root: File): Boolean {
    removeLegacyPython38Paths(root)
    val repaired = restoreSystemPythonPipFrom(root)
    if (repaired) {
        removePathFrom(File(root, ".pocket-python-tools-version"))
        removePathFrom(File(root, "root/.cache/pip"))
    }
    return repaired
}

/** Removes the Python dev stack, preserving any system Python the stack adopted. */
internal fun removePythonStackArtifacts(root: File) {
    if (hasSystemPythonInterpreter(root)) {
        if (File(root, ".pocket-python-tools-version").exists() ||
            File(root, "usr/bin/python3.8").exists()
        ) {
            removeLegacyPythonOverlayFrom(root)
        }
    } else {
        removePythonStackFrom(root)
    }
}

// Paths the pinned 2026.09.2 Python bundle writes into the shared Python 3
// dist-packages directory. On a rootfs that already has Ubuntu's Python they
// shadow the system pip (20.0.2 vs 25.1.1) and lack distutils on Python 3.14.
private val LEGACY_PYTHON_OVERLAY_DIST_PACKAGES = listOf(
    "easy_install.py",
    "pkg_resources",
    "setuptools",
    "setuptools-45.2.0.egg-info",
    "wheel",
    "wheel-0.34.2.egg-info",
    "pip",
    "pip-20.0.2.egg-info",
    "__pycache__",
)

private val PIP_WHEEL_NAME = Regex("^pip-(\\d+(?:\\.\\d+)*)-(?:py2\\.)?py3-none-any\\.whl$")
private val SETUPTOOLS_WHEEL_NAME = Regex("^setuptools-(\\d+(?:\\.\\d+)*)-(?:py2\\.)?py3-none-any\\.whl$")
private val WHEEL_PACKAGE_WHEEL_NAME = Regex("^wheel-(\\d+(?:\\.\\d+)*)-(?:py2\\.)?py3-none-any\\.whl$")

internal fun findSystemPipWheel(root: File): File? =
    findNewestPureWheel(root, PIP_WHEEL_NAME)

private fun findNewestPureWheel(root: File, pattern: Regex): File? {
    val wheels = File(root, "usr/share/python-wheels").listFiles() ?: return null
    return wheels
        .filter { it.isFile && pattern.matches(it.name) }
        .maxWithOrNull(
            Comparator { left, right ->
                compareNumericVersions(versionFromWheel(pattern, left.name), versionFromWheel(pattern, right.name))
            },
        )
}

private fun versionFromWheel(pattern: Regex, name: String): String =
    pattern.matchEntire(name)?.groupValues?.get(1).orEmpty()

private fun compareNumericVersions(left: String, right: String): Int {
    val leftParts = left.split('.').map { it.toIntOrNull() ?: 0 }
    val rightParts = right.split('.').map { it.toIntOrNull() ?: 0 }
    repeat(maxOf(leftParts.size, rightParts.size)) { index ->
        val comparison = leftParts.getOrElse(index) { 0 }.compareTo(rightParts.getOrElse(index) { 0 })
        if (comparison != 0) return comparison
    }
    return 0
}

/**
 * Restores the system Python packages from Ubuntu's `python3-*-whl` wheels
 * after an older installer extracted the legacy Python 3.8 overlay over the
 * Python 3.14 dist-packages. Removes only files known to come from that
 * overlay; stale metadata for packages that cannot be restored is dropped so
 * `pip list` never claims a broken module is importable.
 */
internal fun restoreSystemPythonPipFrom(root: File): Boolean {
    val pipWheel = findSystemPipWheel(root) ?: return false
    val distPackages = File(root, "usr/lib/python3/dist-packages")
    if (!distPackages.isDirectory) return false
    LEGACY_PYTHON_OVERLAY_DIST_PACKAGES.forEach { legacy ->
        val target = File(distPackages, legacy)
        if (target.exists() || java.nio.file.Files.isSymbolicLink(target.toPath())) {
            removePathFrom(target)
        }
    }
    distPackages.mkdirs()

    replaceDistInfoWithWheel(distPackages, "pip", pipWheel)
    val setuptoolsWheel = findNewestPureWheel(root, SETUPTOOLS_WHEEL_NAME)
    if (setuptoolsWheel != null) {
        replaceDistInfoWithWheel(distPackages, "setuptools", setuptoolsWheel)
    } else {
        removeDistInfo(distPackages, "setuptools")
    }
    val wheelPackage = findNewestPureWheel(root, WHEEL_PACKAGE_WHEEL_NAME)
        ?.takeIf { compareNumericVersions(versionFromWheel(WHEEL_PACKAGE_WHEEL_NAME, it.name), "0.40") >= 0 }
    if (wheelPackage != null) {
        replaceDistInfoWithWheel(distPackages, "wheel", wheelPackage)
    } else {
        removeDistInfo(distPackages, "wheel")
    }
    return true
}

private fun replaceDistInfoWithWheel(distPackages: File, packageName: String, wheel: File) {
    removeDistInfo(distPackages, packageName)
    val base = distPackages.canonicalFile
    ZipInputStream(BufferedInputStream(wheel.inputStream())).use { zip ->
        var entry = zip.nextEntry
        while (entry != null) {
            val name = entry.name.removePrefix("./").trimStart('/')
            if (name.isNotBlank()) {
                val target = File(distPackages, name)
                val parent = (target.parentFile ?: distPackages).canonicalFile
                require(parent == base || parent.toPath().startsWith(base.toPath())) {
                    "Unsafe path in Python wheel"
                }
                if (entry.isDirectory) {
                    target.mkdirs()
                } else {
                    target.parentFile?.mkdirs()
                    FileOutputStream(target).use { output -> zip.copyTo(output) }
                }
            }
            zip.closeEntry()
            entry = zip.nextEntry
        }
    }
}

private fun removeDistInfo(distPackages: File, packageName: String) {
    distPackages.listFiles().orEmpty()
        .filter { it.name.startsWith("$packageName-") && it.name.endsWith(".dist-info") }
        .forEach { removePathFrom(it) }
}

class RuntimeInstaller(private val context: Context) {
    private val runtimeDir = File(context.filesDir, "runtime")
    private val rootfs = File(runtimeDir, "ubuntu")
    private val downloads = File(context.cacheDir, "runtime-downloads")
    private val coreReadyMarker = File(rootfs, ".pocket-runtime-ready")
    private val claudeMarker = File(rootfs, ".pocket-claude-version")
    // Read only for migration from Core bundles that embedded Claude Code.
    private val bundledClaudeMarker = File(rootfs, ".pocket-bundled-claude-version")
    private val rootfsMarker = File(rootfs, ".pocket-rootfs-version")
    private val languageToolsMarker = File(rootfs, ".pocket-language-tools-version")
    private val coreToolsMarker = File(rootfs, ".pocket-core-tools-version")
    private val systemUpgradeMarker = File(rootfs, ".pocket-system-upgrade-version")
    private val devStacksFile = File(rootfs, ".pocket-dev-stacks.json")
    private val dshMarker = File(rootfs, ".pocket-dsh-version")
    private val agyMarker = File(rootfs, ".pocket-agy-version")
    private val opencodeMarker = File(rootfs, ".pocket-opencode-version")
    private val hermesMarker = File(rootfs, ".pocket-hermes-version")
    private val githubCliMarker = File(rootfs, ".pocket-github-cli-version")
    private val dshAndroidCompatibilityMarker = File(rootfs, ".pocket-dsh-android-compat-version")
    private val macosMetadataRepairMarker = File(rootfs, ".pocket-macos-metadata-repair")
    private val studioMarker = File(rootfs, ".pocket-studio-version")

    fun isInstalled(): Boolean {
        val proot = File(context.applicationInfo.nativeLibraryDir, "libproot.so")
        val rootfsLayoutReady = ensureRootfsCompatibilityLinks()
        // Devices set up before staged toolchains keep working through the legacy marker;
        // fresh installs require the new core-tools marker instead.
        val legacyLanguageTools = languageToolsMarker.readTextOrNull() == LANGUAGE_TOOLS_VERSION
        val coreToolsReady = File(rootfs, "usr/bin/git").exists() && isSupportedCoreToolsVersion()
        val ready = rootfsLayoutReady &&
            proot.canExecute() &&
            File(rootfs, "usr/bin/bash").exists() &&
            rootfsMarker.readTextOrNull() == ROOTFS_VERSION &&
            File(rootfs, "usr/local/bin/node").exists() &&
            (legacyLanguageTools || coreToolsReady) &&
            coreReadyMarker.exists()
        if (ready) repairLegacyMacosMetadata()
        return ready
    }

    /**
     * One-shot cleanup for devices that already extracted a tarball built on
     * macOS without the `--no-mac-metadata` flag. Such bundles contain
     * `._filename` AppleDouble metadata files that crash Python 3.8 when it
     * reads every `.pth` file in site-packages. After the first successful
     * cleanup we write a marker so we never walk the entire rootfs again.
     */
    private fun repairLegacyMacosMetadata() {
        if (macosMetadataRepairMarker.isFile) return
        if (!rootfs.isDirectory) return
        stripMacosMetadataArtifacts(rootfs)
        macosMetadataRepairMarker.parentFile?.mkdirs()
        macosMetadataRepairMarker.writeText("1")
    }

    /** Returns the already verified runtime without performing network or update checks. */
    fun installedRuntime(): InstalledRuntime {
        check(isInstalled()) { "Core runtime setup is incomplete. Reopen Mobile Harness to repair it." }
        return InstalledRuntime(
            proot = File(context.applicationInfo.nativeLibraryDir, "libproot.so"),
            rootfs = rootfs,
        )
    }

    /** Removes only scaffolding written automatically by earlier PocketDev alpha builds. */
    fun cleanupLegacyWorkspaceScaffolding() {
        val workspaces = File(context.filesDir, "workspaces")
        workspaces.listFiles { file -> file.isDirectory }.orEmpty().forEach { workspace ->
            File(workspace, "README.md").deleteIfExact(LEGACY_README)
            File(workspace, "index.html").deleteIfExact(LEGACY_INDEX)

            listOf(
                File(workspace, ".claude/settings.json"),
                File(workspace, ".claude.json"),
            ).forEach { settings ->
                if (settings.isFile && settings.readTextOrNull()?.contains("/opt/pocket/permission-hook.sh") == true) {
                    settings.delete()
                }
            }
            File(workspace, ".claude").takeIf { it.isDirectory && it.list().isNullOrEmpty() }?.delete()
        }
    }

    private fun File.deleteIfExact(expected: String) {
        if (isFile && runCatching { readText() }.getOrNull() == expected) delete()
    }

    suspend fun ensureInstalled(
        selectedStacks: Set<DevStack> = emptySet(),
        agent: com.jarves.mh.model.AgentKind = com.jarves.mh.model.AgentKind.CLAUDE_CODE,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ): InstalledRuntime {
        require(
            supportsArm64Runtime(
                android.os.Build.SUPPORTED_ABIS,
                System.getProperty("os.arch"),
            ),
        ) { "Unsupported architecture: Mobile Harness requires an ARM64 device or ARM64 emulator" }
        val proot = File(context.applicationInfo.nativeLibraryDir, "libproot.so")
        require(proot.canExecute()) { "The embedded PRoot launcher is unavailable" }

        val staging = File(runtimeDir, "ubuntu.installing")
        val repairBackup = File(runtimeDir, "ubuntu.repair-backup")
        RootfsRepair.reconcileInterruptedSwap(
            rootfs = rootfs,
            staging = staging,
            backup = repairBackup,
            validate = ::isValidCoreRootfs,
        )

        if (!File(rootfs, "usr/bin/bash").exists() || rootfsMarker.readTextOrNull() != ROOTFS_VERSION) {
            onProgress(RuntimeInstallProgress("Preparing the private development runtime", 0.03f))
            val archive = obtainRuntimeBundle(
                CORE_BUNDLE,
                from = 0.03f,
                to = 0.25f,
                onProgress,
            )
            onProgress(RuntimeInstallProgress("Verifying and unpacking the Core runtime", 0.28f))
            staging.deleteRecursively()
            staging.mkdirs()
            extractZstdTar(archive, staging)
            stripMacosMetadataArtifacts(staging)
            require(File(staging, "usr/bin/bash").isFile) { "Core bundle is missing Bash" }
            RootfsRepair.activate(
                rootfs = rootfs,
                staging = staging,
                backup = repairBackup,
                validate = ::isValidCoreRootfs,
            )
            writeResolver()
            if (archive.parentFile == downloads) archive.delete()
        }

        check(ensureRootfsCompatibilityLinks()) { "Core runtime has an invalid Linux filesystem layout" }

        migrateLegacyClaudeMarker()
        ensureSettingsAndHooks()
        ensureBundledSkills()

        // Node.js and Git are always available in the Core runtime. Python,
        // C/C++, PHP, and Android remain opt-in stacks during onboarding.
        val coreNeeded = !File(rootfs, "usr/bin/git").exists() || !isSupportedCoreToolsVersion()
        if (coreNeeded) {
            installNodeIfNeeded(proot, 0.58f, 0.66f, onProgress)
        }
        if (systemUpgradeMarker.readTextOrNull() != SYSTEM_UPGRADE_VERSION) {
            runSystemMaintenance(proot, onProgress)
            systemUpgradeMarker.writeText(SYSTEM_UPGRADE_VERSION)
        }
        if (coreNeeded) {
            aptInstall(
                proot,
                listOf("git", "ca-certificates"),
                "Installing Git and base tools",
                0.70f,
                onProgress,
            )
            writeResolver()
            verifyGuest(proot, "git --version", "Base tools could not be verified")
            coreToolsMarker.writeText(CORE_TOOLS_VERSION)
        }

        val missingStacks = selectedStacks.filterNot(::isStackInstalled)
        missingStacks.forEachIndexed { index, stack ->
            val slice = 0.26f / maxOf(1, missingStacks.size)
            val from = 0.72f + index * slice
            applyStack(proot, stack, from, from + slice, onProgress)
        }

        when (agent) {
            com.jarves.mh.model.AgentKind.CLAUDE_CODE -> ensureClaudeInstalled(proot, 0.985f, onProgress)
            com.jarves.mh.model.AgentKind.DEEPSEEK_HARNESS -> ensureDshInstalled(proot, 0.985f, onProgress)
            com.jarves.mh.model.AgentKind.ANTIGRAVITY -> ensureAgyInstalled(proot, 0.985f, onProgress)
            com.jarves.mh.model.AgentKind.OPENCODE -> ensureOpencodeInstalled(proot, 0.985f, onProgress)
            com.jarves.mh.model.AgentKind.HERMES -> ensureHermesInstalled(proot, 0.985f, onProgress)
        }
        onProgress(RuntimeInstallProgress("Setup complete", 1f))
        return InstalledRuntime(proot, rootfs)
    }

    /**
     * Installs one coding agent on demand. Safe to call again: an already-installed
     * agent returns immediately without network access. Every coding agent is a
     * separate overlay and is fetched or loaded only when selected.
     */
    suspend fun ensureAgentInstalled(
        agent: com.jarves.mh.model.AgentKind,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        val runtime = installedRuntime()
        when (agent) {
            com.jarves.mh.model.AgentKind.CLAUDE_CODE -> ensureClaudeInstalled(runtime.proot, 0.05f, onProgress)
            com.jarves.mh.model.AgentKind.DEEPSEEK_HARNESS -> ensureDshInstalled(runtime.proot, 0.05f, onProgress)
            com.jarves.mh.model.AgentKind.ANTIGRAVITY -> ensureAgyInstalled(runtime.proot, 0.05f, onProgress)
            com.jarves.mh.model.AgentKind.OPENCODE -> ensureOpencodeInstalled(runtime.proot, 0.05f, onProgress)
            com.jarves.mh.model.AgentKind.HERMES -> ensureHermesInstalled(runtime.proot, 0.05f, onProgress)
        }
        onProgress(RuntimeInstallProgress("${agent.title} is ready", 1f))
    }

    fun ensureAgentWrappers() {
        ensureShWrapper(OPENCODE_GUEST_PATH, OPENCODE2_GUEST_PATH)
        ensureShWrapper(HERMES_GUEST_PATH, HERMES2_GUEST_PATH)
    }

    /**
     * Instalează skill-urile livrate în APK în root-urile de skill-uri ale
     * agenților: `files/skills` pe host, de unde
     * [com.jarves.mh.tools.skill.SkillLoader] le servește (inclusiv DSH, prin
     * plugin-ul `mh-skills`), plus câte un root în guest pentru fiecare agent
     * care își citește singur skill-urile — vezi [AGENT_SKILL_DIRS].
     *
     * Idempotent: după prima rulare fiecare root are markerul lui de versiune,
     * deci apelul de pe căile fierbinți costă o citire de fișier per root.
     */
    fun ensureBundledSkills() {
        val source = BundledSkills.assetSource(context.assets)
        installBundle(File(context.filesDir, BundledSkills.HOST_DIR), source)
        if (!rootfs.isDirectory) return
        AGENT_SKILL_DIRS.values.filterNotNull().forEach { dir ->
            installBundle(File(rootfs, dir), source)
        }
    }

    private fun installBundle(target: File, source: BundledSkills.Source) {
        val report = runCatching { BundledSkills.ensure(target, source) }.getOrElse { error ->
            android.util.Log.w("RuntimeInstaller", "Skill bundle install failed for $target", error)
            return
        }
        if (report.skipped) return
        val stale = if (report.removed.isEmpty()) "" else " (${report.removed.size} stale removed)"
        android.util.Log.i("RuntimeInstaller", "Installed ${report.installed} bundled skills in $target$stale")
    }

    /**
     * Parks MCP servers whose guest executable is gone. Hermes reports them as
     * a permanent connection failure but still spends discovery and retry time
     * on them, and that wait sits on the critical path before the first API
     * call of a turn. Rewrites the config only when something changes.
     */
    fun parkMissingHermesMcpServers(): Int {
        val config = guestFile("root/.hermes/config.yaml")
        val text = runCatching { config.readText() }.getOrNull() ?: return 0
        val result = parkMissingMcpServers(text, ::guestCommandAvailable)
        if (result.parked > 0) runCatching { config.writeText(result.config) }
        return result.parked
    }

    /**
     * Points the guest Hermes config at this app's loopback hook listener so a
     * warm interactive session can report stream/tool/API events, and opts out
     * of the shared-metrics offer so the TUI never blocks on the first-run
     * telemetry dialog. Creates a minimal config when the file is missing:
     * Hermes only writes config.yaml during `hermes setup`, which the install
     * script skips in non-interactive mode.
     */
    fun ensureHermesHookConfig(url: String) {
        val config = guestFile("root/.hermes/config.yaml")
        val text = runCatching { config.readText() }.getOrElse { "" }
        val withHooks = ensureHermesHooks(text, url)
        val final = ensureHermesTelemetryOptOut(withHooks.config)
        if (withHooks.changed || final.changed) {
            runCatching {
                config.parentFile?.mkdirs()
                config.writeText(final.config)
            }.getOrElse {
                throw IllegalStateException("Could not register the Hermes hook endpoint", it)
            }
        }
    }

    private fun guestCommandAvailable(command: String): Boolean {
        if (command.contains('/')) return guestExecutableExists(command)
        return GUEST_PATH_DIRS.any { guestExecutableExists("$it/$command") }
    }

    private fun guestExecutableExists(path: String): Boolean {
        val file = File(rootfs, path.removePrefix("/"))
        if (file.exists()) return true
        // Absolute guest symlinks resolve against the host root and look missing.
        val target = runCatching { Files.readSymbolicLink(file.toPath()) }.getOrNull() ?: return false
        val resolved = if (target.isAbsolute) {
            File(rootfs, target.toString().removePrefix("/"))
        } else {
            File(file.parentFile, target.toString())
        }
        return resolved.exists()
    }

    fun isAgentInstalled(agent: com.jarves.mh.model.AgentKind): Boolean {
        return when (agent) {
            com.jarves.mh.model.AgentKind.CLAUDE_CODE -> {
                migrateLegacyClaudeMarker()
                isInstalled() && File(rootfs, CLAUDE_GUEST_PATH.removePrefix("/")).canExecute() &&
                    !claudeMarker.readTextOrNull().isNullOrBlank()
            }
            com.jarves.mh.model.AgentKind.DEEPSEEK_HARNESS -> isInstalled() &&
                // /usr/local/bin/dsh is an absolute guest symlink. File.exists() follows it
                // against Android's host root and therefore reports false outside PRoot.
                File(rootfs, "usr/local/lib/dsh/node_modules/.bin/dsh").isFile &&
                !dshMarker.readTextOrNull().isNullOrBlank()
            com.jarves.mh.model.AgentKind.ANTIGRAVITY -> isInstalled() &&
                File(rootfs, AGY_GUEST_PATH.removePrefix("/")).canExecute() &&
                !agyMarker.readTextOrNull().isNullOrBlank()
            com.jarves.mh.model.AgentKind.OPENCODE -> isInstalled() &&
                File(rootfs, OPENCODE_GUEST_PATH.removePrefix("/")).canExecute() &&
                !opencodeMarker.readTextOrNull().isNullOrBlank()
            com.jarves.mh.model.AgentKind.HERMES -> isInstalled() &&
                File(rootfs, HERMES_GUEST_PATH.removePrefix("/")).canExecute() &&
                !hermesMarker.readTextOrNull().isNullOrBlank()
        }
    }

    val dshVersion: String get() = dshMarker.readTextOrNull().orEmpty()

    val claudeVersion: String get() {
        migrateLegacyClaudeMarker()
        return claudeMarker.readTextOrNull().orEmpty()
    }

    val agyVersion: String get() = agyMarker.readTextOrNull().orEmpty()

    val githubCliVersion: String get() = githubCliMarker.readTextOrNull().orEmpty()

    fun isGitHubCliInstalled(): Boolean = isInstalled() &&
        File(rootfs, GITHUB_CLI_GUEST_PATH.removePrefix("/")).canExecute() &&
        githubCliMarker.readTextOrNull() == GITHUB_CLI_VERSION

    /** Installs GitHub's official ARM64 CLI on demand; it is not bundled in the APK. */
    suspend fun ensureGitHubCliInstalled(onProgress: suspend (RuntimeInstallProgress) -> Unit) {
        if (isGitHubCliInstalled()) return
        writeResolver()
        downloads.mkdirs()
        val downloaded = File(downloads, "gh-$GITHUB_CLI_VERSION-linux-arm64.tar.gz")
        onProgress(RuntimeInstallProgress("Downloading official GitHub CLI", 0.05f))
        downloadVerified(GITHUB_CLI_RELEASE_URL, downloaded, GITHUB_CLI_RELEASE_SHA256) { bytes, total ->
            val ratio = if (total > 0L) bytes.toFloat() / total else 0f
            onProgress(
                RuntimeInstallProgress(
                    message = "Downloading GitHub CLI $GITHUB_CLI_VERSION",
                    fraction = 0.05f + ratio * 0.75f,
                    downloadedBytes = bytes,
                    totalBytes = total.takeIf { it > 0L },
                    event = RuntimeInstallEvent.DOWNLOAD,
                ),
            )
        }
        onProgress(RuntimeInstallProgress("Installing GitHub CLI $GITHUB_CLI_VERSION", 0.85f, indeterminate = true))
        val destination = File(rootfs, GITHUB_CLI_GUEST_PATH.removePrefix("/"))
        destination.parentFile?.mkdirs()
        var found = false
        TarArchiveInputStream(GzipCompressorInputStream(BufferedInputStream(downloaded.inputStream()))).use { archive ->
            var entry = archive.nextEntry
            while (entry != null) {
                if (entry.isFile && entry.name.removePrefix("./").endsWith("/bin/gh")) {
                    val staged = File(destination.parentFile, ".gh-$GITHUB_CLI_VERSION.installing")
                    FileOutputStream(staged).use { archive.copyTo(it) }
                    Os.chmod(staged.absolutePath, 0b111101101)
                    Os.rename(staged.absolutePath, destination.absolutePath)
                    found = true
                    break
                }
                entry = archive.nextEntry
            }
        }
        check(found) { "Official GitHub CLI archive did not contain the expected binary" }
        downloaded.delete()
        verifyGuest(proot = installedRuntime().proot, command = "$GITHUB_CLI_GUEST_PATH --version", failureMessage = "GitHub CLI verification failed")
        githubCliMarker.writeText(GITHUB_CLI_VERSION)
        check(isGitHubCliInstalled()) { "GitHub CLI installation is incomplete" }
        onProgress(RuntimeInstallProgress("GitHub CLI is ready", 1f))
    }

    /**
     * Versions recorded after each real agent binary has been installed and verified.
     * This intentionally reports what is present in PRoot, even when a newer app build
     * would subsequently offer an agent update.
     */
    fun installedAgentVersions(): Map<com.jarves.mh.model.AgentKind, String> = buildMap {
        migrateLegacyClaudeMarker()
        claudeMarker.readTextOrNull()
            ?.trim()
            ?.takeIf { isAgentInstalled(com.jarves.mh.model.AgentKind.CLAUDE_CODE) && it.matches(CLAUDE_VERSION_PATTERN) }
            ?.let { put(com.jarves.mh.model.AgentKind.CLAUDE_CODE, it) }

        dshMarker.readTextOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() && File(rootfs, "usr/local/lib/dsh/node_modules/.bin/dsh").isFile }
            ?.let { put(com.jarves.mh.model.AgentKind.DEEPSEEK_HARNESS, it) }

        agyMarker.readTextOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() && File(rootfs, AGY_GUEST_PATH.removePrefix("/")).canExecute() }
            ?.let { put(com.jarves.mh.model.AgentKind.ANTIGRAVITY, it) }

        opencodeMarker.readTextOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() && File(rootfs, OPENCODE_GUEST_PATH.removePrefix("/")).canExecute() }
            ?.let { put(com.jarves.mh.model.AgentKind.OPENCODE, it) }

        hermesMarker.readTextOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() && File(rootfs, HERMES_GUEST_PATH.removePrefix("/")).canExecute() }
            ?.let { put(com.jarves.mh.model.AgentKind.HERMES, it) }
    }

    /** Checks each installed agent against its own authoritative release source. */
    suspend fun checkAgentUpdates(): Map<com.jarves.mh.model.AgentKind, AgentUpdateInfo> {
        val installed = installedAgentVersions()
        return buildMap {
            installed[com.jarves.mh.model.AgentKind.CLAUDE_CODE]?.let { current ->
                runCatching {
                    JSONObject(fetchText("https://registry.npmjs.org/@anthropic-ai/claude-code/latest")).getString("version")
                }.getOrNull()?.takeIf { isVersionNewer(it, current) }?.let { latest ->
                    put(com.jarves.mh.model.AgentKind.CLAUDE_CODE, AgentUpdateInfo(current, latest))
                }
            }
            installed[com.jarves.mh.model.AgentKind.DEEPSEEK_HARNESS]?.let { current ->
                runCatching {
                    JSONObject(fetchText("https://registry.npmjs.org/@deepseek-ai/dsh/latest")).getString("version")
                }.getOrNull()?.takeIf { isVersionNewer(it, current) }?.let { latest ->
                    put(com.jarves.mh.model.AgentKind.DEEPSEEK_HARNESS, AgentUpdateInfo(current, latest))
                }
            }
            installed[com.jarves.mh.model.AgentKind.ANTIGRAVITY]?.let { current ->
                runCatching { fetchAgyManifest().getString("version") }.getOrNull()
                    ?.takeIf { isVersionNewer(it, current) }?.let { latest ->
                        put(com.jarves.mh.model.AgentKind.ANTIGRAVITY, AgentUpdateInfo(current, latest))
                    }
            }
            installed[com.jarves.mh.model.AgentKind.OPENCODE]?.let { current ->
                runCatching {
                    JSONObject(fetchText("https://registry.npmjs.org/@opencode-ai/opencode/latest")).getString("version")
                }.getOrNull()?.takeIf { isVersionNewer(it, current) }?.let { latest ->
                    put(com.jarves.mh.model.AgentKind.OPENCODE, AgentUpdateInfo(current, latest))
                }
            }
        }
    }

    suspend fun updateAgent(
        agent: com.jarves.mh.model.AgentKind,
        expectedVersion: String,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        val runtime = installedRuntime()
        when (agent) {
            com.jarves.mh.model.AgentKind.CLAUDE_CODE -> updateClaude(runtime, expectedVersion, onProgress)
            com.jarves.mh.model.AgentKind.DEEPSEEK_HARNESS -> updateDsh(runtime, expectedVersion, onProgress)
            com.jarves.mh.model.AgentKind.ANTIGRAVITY -> updateAgy(runtime, expectedVersion, onProgress)
            com.jarves.mh.model.AgentKind.OPENCODE -> updateOpencode(runtime, expectedVersion, onProgress)
            com.jarves.mh.model.AgentKind.HERMES -> updateHermes(runtime, expectedVersion, onProgress)
        }
        onProgress(RuntimeInstallProgress("${agent.title} $expectedVersion is ready", 1f, event = RuntimeInstallEvent.COMPLETED))
    }

    private suspend fun updateClaude(
        runtime: InstalledRuntime,
        expectedVersion: String,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        val latest = JSONObject(fetchText("https://registry.npmjs.org/@anthropic-ai/claude-code/latest")).getString("version")
        check(latest == expectedVersion) { "A newer Claude Code release appeared. Check again before updating." }
        val base = "https://downloads.claude.ai/claude-code-releases/$latest"
        val manifest = JSONObject(fetchText("$base/manifest.json"))
        val checksum = manifest.getJSONObject("platforms").getJSONObject("linux-arm64").getString("checksum")
        val downloaded = File(downloads, "claude-$latest")
        downloadVerified("$base/linux-arm64/claude", downloaded, checksum) { bytes, total ->
            val ratio = if (total > 0L) bytes.toFloat() / total else 0f
            onProgress(RuntimeInstallProgress("Downloading Claude Code $latest", ratio * 0.9f, bytes, total.takeIf { it > 0L }, event = RuntimeInstallEvent.DOWNLOAD))
        }
        val claude = File(rootfs, CLAUDE_GUEST_PATH.removePrefix("/"))
        claude.parentFile?.mkdirs()
        val staged = File(claude.parentFile, ".claude-$latest.installing")
        downloaded.copyTo(staged, overwrite = true)
        Os.chmod(staged.absolutePath, 0b111101101)
        Os.rename(staged.absolutePath, claude.absolutePath)
        downloaded.delete()
        verifyGuest(runtime.proot, "$CLAUDE_GUEST_PATH --version", "Claude Code update verification failed")
        claudeMarker.writeText(latest)
    }

    private suspend fun updateAgy(
        runtime: InstalledRuntime,
        expectedVersion: String,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        val manifest = fetchAgyManifest()
        val latest = manifest.getString("version")
        check(latest == expectedVersion) { "A newer Antigravity release appeared. Check again before updating." }
        val downloaded = File(downloads, "antigravity-$latest-linux-arm64.tar.gz")
        downloadVerified(manifest.getString("url"), downloaded, manifest.getString("sha512"), algorithm = "SHA-512") { bytes, total ->
            val ratio = if (total > 0L) bytes.toFloat() / total else 0f
            onProgress(RuntimeInstallProgress("Downloading Antigravity CLI $latest", ratio * 0.9f, bytes, total.takeIf { it > 0L }, event = RuntimeInstallEvent.DOWNLOAD))
        }
        val destination = File(rootfs, AGY_GUEST_PATH.removePrefix("/"))
        var found = false
        TarArchiveInputStream(GzipCompressorInputStream(BufferedInputStream(downloaded.inputStream()))).use { archive ->
            var entry = archive.nextEntry
            while (entry != null) {
                if (entry.isFile && entry.name.removePrefix("./") == "antigravity") {
                    val staged = File(destination.parentFile, ".agy-$latest.installing")
                    FileOutputStream(staged).use { archive.copyTo(it) }
                    Os.chmod(staged.absolutePath, 0b111101101)
                    Os.rename(staged.absolutePath, destination.absolutePath)
                    found = true
                    break
                }
                entry = archive.nextEntry
            }
        }
        downloaded.delete()
        check(found) { "Antigravity update archive is incomplete" }
        verifyGuest(runtime.proot, "$AGY_GUEST_PATH --version", "Antigravity update verification failed")
        agyMarker.writeText(latest)
    }

    private suspend fun ensureOpencodeInstalled(
        proot: File,
        fraction: Float,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        val opencode = File(rootfs, OPENCODE_GUEST_PATH.removePrefix("/"))
        if (opencode.canExecute()) {
            ensureShWrapper(OPENCODE_GUEST_PATH, OPENCODE2_GUEST_PATH)
            opencodeMarker.writeText(readGuestVersion(proot, "$OPENCODE_GUEST_PATH --version"))
            return
        }
        runGuestCommand(
            proot = proot,
            command = "set -e; export HOME=/root; export OPENCODE_DISABLE_AUTOUPDATE=1; " +
                "curl -fsSL https://opencode.ai/v2/install | bash || true; " +
                "test -x $OPENCODE_GUEST_PATH",
            displayCommand = "curl -fsSL https://opencode.ai/v2/install | bash",
            fraction = fraction,
            timeoutMs = 10 * 60 * 1_000L,
            onProgress = onProgress,
            failureMessage = "OpenCode installation failed",
            emulateHardLinks = false,
        )
        ensureShWrapper(OPENCODE_GUEST_PATH, OPENCODE2_GUEST_PATH)
        val version = readGuestVersion(proot, "$OPENCODE_GUEST_PATH --version")
        opencodeMarker.writeText(version)
        verifyGuest(proot, "$OPENCODE_GUEST_PATH --version", "OpenCode installation verification failed")
    }

    private fun ensureShWrapper(binaryGuestPath: String, wrapperGuestPath: String) {
        val binary = File(rootfs, binaryGuestPath.removePrefix("/"))
        if (!binary.canExecute()) return
        val wrapper = File(rootfs, wrapperGuestPath.removePrefix("/"))
        val expected = "#!/bin/sh\nexec \"\$(dirname \"\$0\")/${binaryGuestPath.substringAfterLast('/')}\" \"\$@\""
        if (wrapper.readTextOrNull() == expected && wrapper.canExecute()) return
        wrapper.parentFile?.mkdirs()
        wrapper.writeText(expected + "\n")
        Os.chmod(wrapper.absolutePath, 0b111101101)
    }

    private suspend fun ensureHermesInstalled(
        proot: File,
        fraction: Float,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        val hermes = File(rootfs, HERMES_GUEST_PATH.removePrefix("/"))
        val hermesTarget = File(rootfs, "root/.local/bin/hermes")
        if (!hermes.canExecute() && hermesTarget.canExecute()) {
            // An absolute guest symlink dangles on the host (/root/... does not
            // exist outside the rootfs), so File.canExecute() — and with it
            // isAgentInstalled — stays false forever. Swap in a host-executable
            // shim; inside the guest it execs the real launcher unchanged.
            hermes.parentFile?.mkdirs()
            hermes.delete()
            hermes.writeText("#!/bin/sh\nexec /root/.local/bin/hermes \"\$@\"\n")
            Os.chmod(hermes.absolutePath, 0b111101101)
        }
        if (hermes.canExecute()) {
            ensureShWrapper(HERMES_GUEST_PATH, HERMES2_GUEST_PATH)
            hermesMarker.writeText(readGuestVersion(proot, "$HERMES_GUEST_PATH --version"))
            return
        }
        runGuestCommand(
            proot = proot,
            command = "set -euo pipefail; export HOME=/root; export UV_LINK_MODE=copy; " +
                "export DEBIAN_FRONTEND=noninteractive; " +
                "mkdir -p /etc/uv; " +
                "printf 'link-mode = \"copy\"\\n' > /etc/uv/uv.toml; " +
                "rm -f /var/lib/apt/lists/lock /var/lib/apt/lists/partial/.lock " +
                "/var/cache/apt/archives/lock /var/lib/dpkg/lock-frontend /var/lib/dpkg/lock 2>/dev/null || true; " +
                "dpkg --configure -a || true; " +
                "apt-get update -qq && apt-get install -y -qq " +
                "python3 python3-pip python3-venv curl git build-essential python3-dev libffi-dev; " +
                "if [ -d /usr/local/lib/hermes-agent ] && [ ! -d /usr/local/lib/hermes-agent/.git ]; then rm -rf /usr/local/lib/hermes-agent; fi; " +
                "if [ -d \"\$HOME/.hermes/hermes-agent\" ] && [ ! -d \"\$HOME/.hermes/hermes-agent/.git\" ]; then rm -rf \"\$HOME/.hermes/hermes-agent\"; fi; " +
                // A partially-extracted uv cache entry (missing WHEEL/dist-info)
                // makes pm.cli install fail permanently. Clear it before the
                // install so a retry starts from a clean slate.
                "rm -rf \"\$HOME/.hermes/cache/uv/archive-v0\" " +
                "\"\$HOME/.hermes/cache/uv/sdists-v9\" " +
                "\"\$HOME/.hermes/cache/uv/wheels-v\"* 2>/dev/null || true; " +
                "curl -fsSL https://hermes-agent.nousresearch.com/install.sh | " +
                "bash -s -- --skip-setup --non-interactive --skip-browser --skip-computer-use; " +
                "sed -i 's/\"--compile-bytecode\"\\]/\"--compile-bytecode\", \"--link-mode\", \"copy\"]/' " +
                "\"\$HOME/.hermes/hermes-agent/pm/environment.py\"; " +
                "if [ -x \"\$HOME/.local/bin/hermes\" ]; then " +
                "  rm -f \"$HERMES_GUEST_PATH\"; " +
                "  printf '%s\\n' '#!/bin/sh' 'exec /root/.local/bin/hermes \"\$@\"' > \"$HERMES_GUEST_PATH\"; " +
                "  chmod 755 \"$HERMES_GUEST_PATH\"; fi; " +
                "test -x $HERMES_GUEST_PATH",
            displayCommand = "curl -fsSL https://hermes-agent.nousresearch.com/install.sh | bash",
            fraction = fraction,
            timeoutMs = 20 * 60 * 1_000L,
            onProgress = onProgress,
            failureMessage = "Hermes installation failed",
            emulateHardLinks = true,
            onFinished = { repairLink2symlinkArtifacts(rootfs) },
        )
        ensureShWrapper(HERMES_GUEST_PATH, HERMES2_GUEST_PATH)
        val version = readGuestVersion(proot, "$HERMES_GUEST_PATH --version")
        hermesMarker.writeText(version)
        verifyGuest(proot, "$HERMES_GUEST_PATH --version", "Hermes installation verification failed")
    }

    private suspend fun updateOpencode(
        runtime: InstalledRuntime,
        expectedVersion: String,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        ensureOpencodeInstalled(runtime.proot, 0.2f, onProgress)
        val installed = opencodeMarker.readTextOrNull().orEmpty()
        check(installed.isNotEmpty()) { "OpenCode verification failed" }
        onProgress(
            RuntimeInstallProgress(
                "OpenCode $expectedVersion is ready",
                1f,
                event = RuntimeInstallEvent.COMPLETED,
            ),
        )
    }

    private suspend fun updateHermes(
        runtime: InstalledRuntime,
        expectedVersion: String,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        ensureHermesInstalled(runtime.proot, 0.2f, onProgress)
        val installed = hermesMarker.readTextOrNull().orEmpty()
        check(installed.isNotEmpty()) { "Hermes verification failed" }
        onProgress(
            RuntimeInstallProgress(
                "Hermes $expectedVersion is ready",
                1f,
                event = RuntimeInstallEvent.COMPLETED,
            ),
        )
    }

    /** Runs a command in the guest and returns its trimmed standard output. */
    private suspend fun readGuestVersion(proot: File, command: String): String {
        return try {
            val running = process(
                proot = proot,
                rootfs = rootfs,
                workspace = File(rootfs, "root"),
                environment = emptyMap(),
                guestCommand = listOf("/usr/bin/env", "bash", "-lc", "$command 2>&1"),
            )
            withTimeout(60_000L) { while (running.isAlive) delay(50) }
            val output = (running as? NativeSpawnProcess)?.outputFile
                ?.let(::readProcessOutputSafely)
                .orEmpty()
                .trim()
            val extracted = runCatching { Regex("(\\d+\\.\\d+(?:\\.\\d+)?)").find(output)?.groupValues?.get(1) }
                .getOrNull()
            if (!extracted.isNullOrBlank()) extracted else "installed"
        } catch (_: Exception) {
            "installed"
        }
    }

    private suspend fun updateDsh(
        runtime: InstalledRuntime,
        expectedVersion: String,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        val latest = JSONObject(fetchText("https://registry.npmjs.org/@deepseek-ai/dsh/latest")).getString("version")
        check(latest == expectedVersion) { "A newer DeepSeek Harness release appeared. Check again before updating." }
        val quotedVersion = latest.replace(Regex("[^0-9A-Za-z.+-]"), "")
        check(quotedVersion == latest) { "Invalid DeepSeek Harness version" }
        runGuestCommand(
            proot = runtime.proot,
            command = "set -e; next=/usr/local/lib/dsh.updating; old=/usr/local/lib/dsh.previous; " +
                "rm -rf \"${'$'}next\" \"${'$'}old\"; mkdir -p \"${'$'}next\"; " +
                "cd \"${'$'}next\"; npm init -y >/dev/null; " +
                "npm install --omit=dev --no-audit --no-fund @deepseek-ai/dsh@$quotedVersion; " +
                "mv /usr/local/lib/dsh \"${'$'}old\"; " +
                "if mv \"${'$'}next\" /usr/local/lib/dsh; then rm -rf \"${'$'}old\"; " +
                "else mv \"${'$'}old\" /usr/local/lib/dsh; exit 1; fi",
            displayCommand = "npm install @deepseek-ai/dsh@$quotedVersion",
            fraction = 0.55f,
            timeoutMs = 20 * 60 * 1_000L,
            onProgress = onProgress,
            failureMessage = "DeepSeek Harness update failed; the installed version was preserved",
        )
        dshMarker.writeText(latest)
        dshAndroidCompatibilityMarker.delete()
        ensureDshAndroidCompatibility()
        verifyGuest(runtime.proot, "/usr/local/bin/dsh --profile headless --help", "DeepSeek Harness update verification failed")
    }

    private fun fetchAgyManifest(): JSONObject = JSONObject(
        fetchText("https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/linux_arm64.json"),
    )

    private fun isVersionNewer(candidate: String, current: String): Boolean {
        fun parts(value: String) = Regex("\\d+").findAll(value).map { it.value.toIntOrNull() ?: 0 }.toList()
        val left = parts(candidate)
        val right = parts(current)
        repeat(maxOf(left.size, right.size)) { index ->
            val comparison = (left.getOrElse(index) { 0 }).compareTo(right.getOrElse(index) { 0 })
            if (comparison != 0) return comparison > 0
        }
        return candidate != current && !candidate.contains("alpha", true) && !candidate.contains("rc", true)
    }

    /**
     * Older Core bundles stored Claude Code and its version in Core-owned markers.
     * Preserve that verified installation when upgrading the app, while all fresh
     * installs use the independent Claude overlay and marker.
     */
    private fun migrateLegacyClaudeMarker() {
        if (claudeMarker.isFile) return
        val claude = File(rootfs, CLAUDE_GUEST_PATH.removePrefix("/"))
        if (!claude.isFile) return
        val legacyVersion = sequenceOf(
            coreReadyMarker.readTextOrNull(),
            bundledClaudeMarker.readTextOrNull(),
        ).mapNotNull { it?.trim() }.firstOrNull { it.matches(CLAUDE_VERSION_PATTERN) } ?: return
        claudeMarker.writeText(legacyVersion)
    }

    private fun isSupportedCoreToolsVersion(): Boolean = coreToolsMarker.readTextOrNull() in setOf(
        CORE_TOOLS_VERSION,
        LEGACY_CORE_TOOLS_VERSION,
    )

    private suspend fun ensureClaudeInstalled(
        proot: File,
        fraction: Float,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        migrateLegacyClaudeMarker()
        if (isAgentInstalled(com.jarves.mh.model.AgentKind.CLAUDE_CODE)) return
        installRuntimeOverlay(
            bundle = CLAUDE_BUNDLE,
            message = "Installing Claude Code $CLAUDE_BUNDLED_VERSION",
            from = fraction,
            to = 0.995f,
            onProgress = onProgress,
        )
        verifyGuest(proot, "$CLAUDE_GUEST_PATH --version", "Claude Code verification failed")
        require(claudeMarker.readTextOrNull() == CLAUDE_BUNDLED_VERSION) {
            "The Claude Code runtime bundle is incomplete"
        }
    }

    private suspend fun ensureAgyInstalled(
        proot: File,
        fraction: Float,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        if (isAgentInstalled(com.jarves.mh.model.AgentKind.ANTIGRAVITY)) return
        installRuntimeOverlay(
            bundle = AGY_BUNDLE,
            message = "Installing Antigravity CLI $AGY_VERSION",
            from = fraction,
            to = 0.995f,
            onProgress = onProgress,
        )
        verifyGuest(proot, "$AGY_GUEST_PATH --version", "Antigravity CLI verification failed")
        agyMarker.writeText(AGY_VERSION)
        require(isAgentInstalled(com.jarves.mh.model.AgentKind.ANTIGRAVITY)) {
            "Antigravity CLI installation is incomplete"
        }
    }

    private suspend fun ensureDshInstalled(
        proot: File,
        fraction: Float,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        if (isAgentInstalled(com.jarves.mh.model.AgentKind.DEEPSEEK_HARNESS)) {
            ensureDshAndroidCompatibility()
            // dsh self-updates or previous app versions can leave a different
            // release behind. Pull the guest back to the pinned DSH_VERSION so the
            // SDK wire contract the bridge speaks always matches. Best effort: the
            // bridge also speaks the older 0.1.2 contract, so an offline install
            // keeps working with whichever dsh is already staged.
            if (dshMarker.readTextOrNull() != DSH_VERSION) {
                runCatching {
                    updateDsh(InstalledRuntime(proot, rootfs), DSH_VERSION, onProgress)
                }.onFailure { error ->
                    android.util.Log.w(
                        "RuntimeInstaller",
                        "Could not pin DeepSeek Harness to $DSH_VERSION; continuing with the installed release",
                        error,
                    )
                }
            }
            return
        }
        installRuntimeOverlay(
            bundle = DSH_BUNDLE,
            message = "Installing DeepSeek Harness $DSH_VERSION",
            from = fraction,
            to = 0.995f,
            onProgress = onProgress,
        )
        ensureDshAndroidCompatibility()
        // The bundle shipped an earlier release; bring it up to the pinned version
        // so every fresh install ends at the same verified SDK contract.
        if (dshMarker.readTextOrNull() != DSH_VERSION) {
            runCatching {
                updateDsh(InstalledRuntime(proot, rootfs), DSH_VERSION, onProgress)
            }.onFailure { error ->
                android.util.Log.w(
                    "RuntimeInstaller",
                    "Could not upgrade DeepSeek Harness to $DSH_VERSION; keeping the bundled release",
                    error,
                )
            }
        }
        verifyGuest(proot, "/usr/local/bin/dsh --profile headless --help", "DeepSeek Harness verification failed")
        require(isAgentInstalled(com.jarves.mh.model.AgentKind.DEEPSEEK_HARNESS)) {
            "The DeepSeek Harness runtime bundle is incomplete"
        }
    }

    /** Host-side path into the guest rootfs (plain storage, no PRoot needed). */
    fun guestFile(relativePath: String): File = File(rootfs, relativePath.removePrefix("/"))

    /**
     * The anonymous Nous access token the guest mints for the Hermes free tier
     * (`/root/.hermes/auth.json`, refreshed by Hermes itself while it chats),
     * or null when the guest never signed in or the token already expired.
     */
    fun nousAccessToken(): String? = runCatching {
        val file = guestFile("root/.hermes/auth.json")
        if (!file.isFile) null
        else com.jarves.mh.network.parseNousAccessToken(file.readText(), System.currentTimeMillis() / 1000)
    }.getOrNull()

    /**
     * True when the extracted bundle is on disk. The version marker is
     * deliberately not required here: [ensureStudioInstalled] writes it only
     * after this verification passes, so including it would make the check
     * impossible to satisfy on a first install.
     */
    private fun studioBundleExtracted(): Boolean =
        File(rootfs, "usr/local/lib/studio/dist/server/index.js").isFile &&
            File(rootfs, STUDIO_GUEST_ENTRY.removePrefix("/")).isFile

    /** True when the Ekko Studio server bundle has been extracted into the guest. */
    fun isStudioInstalled(): Boolean =
        studioMarker.readTextOrNull() == STUDIO_VERSION && studioBundleExtracted()

    /**
     * Installs the Ekko Studio web UI server bundle (hermes-web-ui) into the
     * guest. The server is a long-running guest process managed by
     * [StudioServerManager]; installation only stages files and the wrapper.
     */
    suspend fun ensureStudioInstalled(
        proot: File,
        fraction: Float,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        check(STUDIO_BUNDLE.sha256.isNotBlank()) {
            "Studio bundle checksum is not configured yet; publish pocketdev-studio-arm64-$STUDIO_VERSION.tar.zst and fill STUDIO_BUNDLE"
        }
        if (isStudioInstalled()) return
        // Studio lives on its own host, so it always sets baseUrl explicitly.
        installRuntimeOverlay(
            bundle = STUDIO_BUNDLE,
            message = "Installing Ekko Studio $STUDIO_VERSION",
            from = fraction,
            to = 0.995f,
            onProgress = onProgress,
            forceDownload = true,
            baseUrl = STUDIO_BUNDLE_BASE_URL,
        )
        // Static verification only: launching the server entry from here would
        // start listening on the Studio port and hang verifyGuest.
        check(studioBundleExtracted()) { "The Ekko Studio runtime bundle is incomplete" }
        check(File(rootfs, "usr/local/bin/node").isFile) { "Guest Node.js is missing; repair the core runtime first" }
        studioMarker.writeText(STUDIO_VERSION)
    }

    /**
     * DSH uses POSIX hard links for no-clobber publication of new session and
     * workspace files. Android blocks that syscall inside PRoot. PRoot's
     * `--link2symlink` workaround is unsuitable here because DSH immediately
     * deletes its staging file, leaving the published symlink dangling.
     *
     * The publication calls are rewritten to COPYFILE_EXCL, which keeps the
     * same no-clobber guarantee; existing-file edits continue to use atomic
     * rename. Rules cover both the bundled 0.1.2-rc.1 release and the npm
     * 0.2.0-rc.2 update, whose sources moved call sites and import shapes.
     */
    fun ensureDshAndroidCompatibility() {
        if (!isAgentInstalled(com.jarves.mh.model.AgentKind.DEEPSEEK_HARNESS)) return
        val dshModules = File(rootfs, "usr/local/lib/dsh/node_modules/@deepseek-ai")
        patchDshHardLinkPublication(
            file = File(dshModules, "dsh-session-persistence-jsonl/lib/index.js"),
            importVariants = DSH_PERSISTENCE_IMPORT_VARIANTS,
            callVariants = DSH_PERSISTENCE_CALL_VARIANTS,
        )
        patchDshHardLinkPublication(
            file = File(dshModules, "dsh-fs-local/lib/index.js"),
            importVariants = DSH_FS_LOCAL_IMPORT_VARIANTS,
            callVariants = DSH_FS_LOCAL_CALL_VARIANTS,
        )
        // Attachment objects are published by hard link as well; bundles that
        // do not ship the package skip this patch.
        File(dshModules, "dsh-attachment-local/lib/index.js").takeIf { it.isFile }?.let { attachment ->
            patchDshHardLinkPublication(
                file = attachment,
                importVariants = DSH_ATTACHMENT_IMPORT_VARIANTS,
                callVariants = DSH_ATTACHMENT_CALL_VARIANTS,
            )
        }
        dshAndroidCompatibilityMarker.writeText(DSH_ANDROID_COMPATIBILITY_VERSION)
    }

    private fun patchDshHardLinkPublication(
        file: File,
        importVariants: List<Pair<String, String>>,
        callVariants: List<Pair<String, String>>,
    ) {
        check(file.isFile) { "DeepSeek Harness compatibility file is missing: ${file.name}" }
        val original = file.readText()
        val patched = patchDshHardLinkSource(
            source = original,
            importVariants = importVariants,
            callVariants = callVariants,
            incompatible = { dshIncompatibleMessage() },
        )
        if (patched != original) file.writeText(patched)
    }

    private fun dshIncompatibleMessage(): String {
        val installed = dshMarker.readTextOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: DSH_VERSION
        return "DeepSeek Harness $installed is not compatible with this PocketDev build"
    }

    /**
     * Installs one optional development stack inside Ubuntu. Safe to call again:
     * already-installed stacks return immediately without network access.
     */
    suspend fun ensureStackInstalled(
        stack: DevStack,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        val runtime = installedRuntime()
        if (isStackInstalled(stack)) return
        applyStack(runtime.proot, stack, 0.05f, 0.95f, onProgress)
        onProgress(RuntimeInstallProgress("${stack.label} tools are ready", 1f))
    }

    /**
     * Removes an optional development stack without touching projects or the core
     * Node.js/Git runtime. Package-backed stacks are purged through dpkg; bundled
     * stacks remove only their dedicated SDK/language directories.
     */
    suspend fun removeStack(
        stack: DevStack,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        require(stack != DevStack.WEB) { "Web tools are part of the core runtime and cannot be removed" }
        val runtime = installedRuntime()
        if (!isStackInstalled(stack)) return

        onProgress(RuntimeInstallProgress("Removing ${stack.label} tools", 0.1f, indeterminate = true))
        when (stack) {
            DevStack.WEB -> Unit
            DevStack.PYTHON -> removePythonStack()
            DevStack.ANDROID -> removeAndroidStack()
            DevStack.CPP -> aptRemove(
                runtime.proot,
                listOf("build-essential", "gcc", "g++", "make", "cmake", "gdb"),
                0.45f,
                onProgress,
            )
            DevStack.PHP -> {
                aptRemove(
                    runtime.proot,
                    listOf("php-cli", "php-mbstring", "php-xml", "php-curl", "php-zip"),
                    0.45f,
                    onProgress,
                )
                removePath(File(rootfs, "usr/local/bin/composer"))
                removePath(File(rootfs, "root/.cache/composer"))
                removePath(File(rootfs, "root/.composer"))
            }
        }

        writeDevStackState(readDevStackState().apply { put(stack.name, false) })
        onProgress(RuntimeInstallProgress("${stack.label} removed", 1f))
    }

    private fun removePythonStack(root: File = rootfs) = removePythonStackArtifacts(root)

    private fun removeAndroidStack() {
        listOf(
            "root/android-sdk",
            "root/maven",
            "root/.pocket-android-tools-version",
            "root/.gradle/caches",
            "root/.gradle/daemon",
            "root/.gradle/native",
            "root/.gradle/notifications",
            "root/.gradle/wrapper/dists",
            "root/.gradle/init.d/pocketdev-android.gradle",
            "opt/gradle",
            "opt/jdk-17.0.20.1+1",
            "usr/local/bin/jar",
            "usr/local/bin/jarsigner",
            "usr/local/bin/java",
            "usr/local/bin/javac",
            "usr/local/bin/javadoc",
            "usr/local/bin/keytool",
        ).forEach { removePath(File(rootfs, it)) }
        removeAndroidGradleProperty()
    }

    private fun removeAndroidGradleProperty() {
        val properties = File(rootfs, "root/.gradle/gradle.properties")
        if (!properties.isFile) return
        val remaining = properties.readLines().filterNot(::isManagedAndroidGradleProperty)
        if (remaining.isEmpty()) {
            properties.delete()
        } else {
            properties.writeText(remaining.joinToString("\n").trimEnd() + "\n")
        }
    }

    private fun isManagedAndroidGradleProperty(line: String): Boolean =
        MANAGED_ANDROID_GRADLE_PROPERTIES.any { key ->
            Regex("^\\s*${Regex.escape(key)}\\s*[:=].*$").matches(line)
        }

    private fun removePath(file: File) = removePathFrom(file)

    private suspend fun applyStack(
        proot: File,
        stack: DevStack,
        from: Float,
        to: Float,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        when (stack) {
            DevStack.WEB -> {
                onProgress(RuntimeInstallProgress("Checking Node.js and npm", from))
                verifyGuest(proot, "node --version && npm --version", "Node.js tools could not be verified")
            }
            DevStack.PYTHON -> {
                val pythonExit = guestCommandExitCode(proot, "python3 --version")
                check(pythonExit != null) { "Timed out while checking Python" }
                val pythonPresent = pythonExit == 0
                val pipExit = if (pythonPresent) {
                    guestCommandExitCode(proot, "python3 -m pip --version")
                } else {
                    1
                }
                check(pipExit != null) { "Timed out while checking Python pip" }
                val pipPresent = pipExit == 0
                when {
                    pipPresent -> {
                        onProgress(
                            RuntimeInstallProgress(
                                "Using the Python already installed in Ubuntu",
                                to,
                            ),
                        )
                    }
                    pythonPresent -> {
                        onProgress(
                            RuntimeInstallProgress(
                                "Repairing Python pip",
                                to,
                                indeterminate = true,
                            ),
                        )
                        check(removeLegacyPythonOverlayFrom(rootfs)) {
                            "Python is installed but pip could not be repaired: " +
                                "no /usr/share/python-wheels pip wheel was found"
                        }
                    }
                    else -> {
                        installRuntimeOverlay(
                            PYTHON_BUNDLE,
                            "Installing Python, pip, and venv",
                            from,
                            to,
                            onProgress,
                        )
                    }
                }
                verifyGuest(
                    proot,
                    "python3 --version && python3 -m pip --version",
                    "Python tools could not be verified",
                )
            }
            DevStack.ANDROID -> {
                installAndroidToolchain(proot, from, to, onProgress)
            }
            DevStack.CPP -> {
                aptInstall(
                    proot,
                    listOf("build-essential", "cmake", "gdb"),
                    "Installing C/C++ compilers and build tools",
                    from,
                    onProgress,
                )
                verifyGuest(
                    proot,
                    "gcc --version && g++ --version && make --version && cmake --version",
                    "C/C++ tools could not be verified",
                )
            }
            DevStack.PHP -> {
                aptInstall(
                    proot,
                    listOf("php-cli", "php-mbstring", "php-xml", "php-curl", "php-zip", "unzip"),
                    "Installing PHP and common extensions",
                    from,
                    onProgress,
                )
                installComposer(proot, from, onProgress)
                verifyGuest(proot, "php --version && composer --version", "PHP tools could not be verified")
            }
        }
        writeDevStackState(readDevStackState().apply { put(stack.name, true) })
        onProgress(RuntimeInstallProgress("${stack.label} installed", to))
    }

    /**
     * Installs Composer into Ubuntu from the official latest-stable release,
     * verified against getcomposer.org's published SHA-256 checksum.
     */
    private suspend fun installComposer(
        proot: File,
        fraction: Float,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        val composer = File(rootfs, "usr/local/bin/composer")
        if (composer.isFile) return
        onProgress(RuntimeInstallProgress("Downloading Composer", fraction))
        downloads.mkdirs()
        val staged = File(downloads, "composer.phar")
        val checksum = fetchText("https://getcomposer.org/download/latest-stable/composer.phar.sha256sum")
            .lineSequence()
            .firstOrNull()
            ?.trim()
            ?.substringBefore(' ')
            ?.takeIf { it.matches(Regex("[0-9a-fA-F]{64}")) }
            ?: error("Composer checksum was not found")
        downloadVerified(
            "https://getcomposer.org/download/latest-stable/composer.phar",
            staged,
            checksum,
        ) { _, _ -> }
        composer.parentFile?.mkdirs()
        if (composer.exists()) composer.delete()
        // cacheDir and filesDir can live on different mounts: copy instead of rename.
        staged.inputStream().use { input -> FileOutputStream(composer).use { input.copyTo(it) } }
        staged.delete()
        Os.chmod(composer.absolutePath, 0b111101101)
        onProgress(RuntimeInstallProgress("Installing Composer", fraction))
    }

    private suspend fun installAndroidToolchain(
        proot: File,
        from: Float,
        to: Float,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        val marker = File(rootfs, "root/.pocket-android-tools-version")
        val androidHome = File(rootfs, "root/android-sdk")
        val gradleHome = File(rootfs, "opt/gradle")
        val localMaven = File(rootfs, "root/maven/localMvnRepository")
        if (marker.readTextOrNull() != ANDROID_TOOLS_VERSION ||
            !File(androidHome, "platforms/android-36/android.jar").isFile ||
            !File(androidHome, "build-tools/35.0.0/aapt2").isFile ||
            !File(gradleHome, "gradle-8.14.3/bin/gradle").isFile ||
            !localMaven.isDirectory) {
            installRuntimeOverlay(
                ANDROID_BUNDLE,
                "Installing the Android development tools",
                from,
                to,
                onProgress,
            )
            makeAndroidToolsExecutable(androidHome, gradleHome)
            ensureCompileSdkPlatform(proot, androidHome, ANDROID_COMPILE_SDK_FALLBACK, onProgress)
            marker.parentFile?.mkdirs()
            marker.writeText(ANDROID_TOOLS_VERSION)
        }
        // Keep this outside the download/install branch so app updates repair
        // existing Android toolchains without downloading the bundles again.
        writeAndroidGradleConfiguration(rootfs)
        val platform = File(androidHome, "platforms/$ANDROID_COMPILE_SDK_FALLBACK/android.jar")
        if (!platform.isFile) {
            ensureCompileSdkPlatform(proot, androidHome, ANDROID_COMPILE_SDK_FALLBACK, onProgress)
        }

        verifyGuest(
            proot,
            "java -version 2>&1 | grep -E '\"17\\.|version 17' && " +
                "gradle --version && aapt2 version && test -f \"${'$'}ANDROID_HOME/platforms/android-36/android.jar\"",
            "Android SDK, Gradle, or Java could not be verified",
        )
    }

    private suspend fun installRuntimeOverlay(
        bundle: RuntimeBundle,
        message: String,
        from: Float,
        to: Float,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
        forceDownload: Boolean = false,
        baseUrl: String = BuildConfig.RUNTIME_RELEASE_BASE_URL,
    ) {
        // Every bundle is fetched from the release host and verified against the
        // SHA-256 pinned in this file.
        val archive = obtainRuntimeBundle(bundle, from, to * 0.8f + from * 0.2f, onProgress, forceDownload, baseUrl)
        onProgress(RuntimeInstallProgress(message, to * 0.8f + from * 0.2f, indeterminate = true))
        extractZstdTar(archive, rootfs, preserveCoreSystemPaths = true)
        stripMacosMetadataArtifacts(rootfs)
        if (archive.parentFile == downloads) archive.delete()
        onProgress(RuntimeInstallProgress("${bundle.label} tools installed", to))
    }

    /**
     * Moves the guest home directory from the outgoing rootfs into the staged one.
     *
     * A new base replaces the whole rootfs, and this used to delete the old tree before
     * activating the new one, so dotfiles, shell history and ~/.ssh were lost with no
     * rollback. Only regenerable caches are skipped; the core bundle ships none of them,
     * and ~/.gradle is rewritten by writeAndroidGradleConfiguration.
     */
    private fun carryOverUserHome(staging: File) {
        val previous = File(rootfs, "root")
        if (!previous.isDirectory) return
        val incoming = File(staging, "root").apply { mkdirs() }
        val regenerable = setOf(".cache", ".npm", ".composer", ".gradle")
        var carried = 0
        previous.listFiles().orEmpty()
            .filterNot { it.name in regenerable }
            .forEach { source ->
                runCatching { source.copyRecursively(File(incoming, source.name), overwrite = true) }
                    .onSuccess { carried++ }
            }
        if (carried > 0) android.util.Log.i("RuntimeInstaller", "Carried $carried home entries into the new rootfs")
    }

    /**
     * Removes AppleDouble-style metadata files (`._*`) that some on-device
     * tar builders and macOS tarballs embed alongside the real files. They
     * are harmless to most tools, but Python's site module reads every
     * `.pth` file in site-packages and crashes when one of them is a
     * binary metadata blob.
     */
    private fun stripMacosMetadataArtifacts(root: File) {
        if (!root.isDirectory) return
        val queue = ArrayDeque<File>()
        queue.add(root)
        var removed = 0
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            val children = current.listFiles() ?: continue
            for (child in children) {
                if (child.name.startsWith("._")) {
                    if (child.isDirectory) child.deleteRecursively() else child.delete()
                    removed++
                } else if (child.isDirectory && !java.nio.file.Files.isSymbolicLink(child.toPath())) {
                    queue.add(child)
                }
            }
        }
        if (removed > 0) {
            android.util.Log.i("RuntimeInstaller", "Stripped $removed macOS metadata artifacts")
        }
    }

    /**
     * Downloads [bundle] from the release host and verifies it against the pinned
     * SHA-256. There is no embedded copy: the old "offline" flavour pretended to
     * ship the archives, but they are gitignored, so CI always assembled an APK
     * without them and every "included" build silently downloaded everything.
     */
    private suspend fun obtainRuntimeBundle(
        bundle: RuntimeBundle,
        from: Float,
        to: Float,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
        forceDownload: Boolean = false,
        baseUrl: String = BuildConfig.RUNTIME_RELEASE_BASE_URL,
    ): File {
        downloads.mkdirs()
        val destination = File(downloads, bundle.fileName)
        val url = "$baseUrl/${bundle.fileName}"
        downloadVerified(url, destination, bundle.sha256) { downloaded, total ->
            val ratio = if (total > 0) downloaded.toFloat() / total else 0f
            onProgress(RuntimeInstallProgress("Downloading ${bundle.label} bundle", from + ratio * (to - from), downloaded, total.takeIf { it > 0 }))
        }
        return destination
    }

    private suspend fun installZipAsset(
        url: String,
        checksum: String,
        archiveName: String,
        destination: File,
        message: String,
        from: Float,
        to: Float,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        downloads.mkdirs()
        val archive = File(downloads, archiveName)
        downloadVerified(url, archive, checksum) { downloaded, total ->
            val ratio = if (total > 0) downloaded.toFloat() / total else 0f
            onProgress(RuntimeInstallProgress(message, from + ratio * (to - from), downloaded, total.takeIf { it > 0 }))
        }
        onProgress(RuntimeInstallProgress("Installing ${archiveName.removeSuffix(".zip")}", to, indeterminate = true))
        val staging = File(destination.parentFile, "${destination.name}.installing")
        staging.deleteRecursively()
        staging.mkdirs()
        extractZipArchive(archive, staging)
        destination.deleteRecursively()
        check(staging.renameTo(destination)) { "Could not activate ${destination.name}" }
        archive.delete()
    }

    private fun extractZipArchive(archive: File, destination: File) {
        ZipInputStream(BufferedInputStream(archive.inputStream())).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val name = entry.name.removePrefix("./").trimStart('/')
                if (name.isNotBlank()) {
                    val target = safeChild(destination, name)
                    if (entry.isDirectory) {
                        target.mkdirs()
                    } else {
                        target.parentFile?.mkdirs()
                        FileOutputStream(target).use { output -> zip.copyTo(output) }
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
    }

    private fun makeAndroidToolsExecutable(androidHome: File, gradleHome: File) {
        val buildTools = File(androidHome, "build-tools/35.0.0")
        listOf("aapt", "aapt2", "aidl", "apksigner", "d8", "dexdump", "split-select", "zipalign")
            .map { File(buildTools, it) }
            .plus(File(gradleHome, "gradle-8.14.3/bin/gradle"))
            .filter(File::isFile)
            .forEach { Os.chmod(it.absolutePath, 0b111101101) }
    }

    /**
     * Public repair path for the Health tab: installs the compileSdk platform
     * (e.g. android-34) when the project needs it but only android-36 is present.
     */
    suspend fun ensureAndroidCompileSdkPlatform(
        onProgress: suspend (RuntimeInstallProgress) -> Unit = {},
    ) {
        val runtime = installedRuntime()
        ensureCompileSdkPlatform(
            runtime.proot,
            File(rootfs, "root/android-sdk"),
            ANDROID_COMPILE_SDK_FALLBACK,
            onProgress,
        )
    }

    /**
     * Projects pin compileSdk (e.g. 34) while the offline Android bundle only ships
     * android-36. Install the missing platform via sdkmanager inside the guest so
     * AGP can resolve the target hash instead of failing with
     * "Failed to find target with hash string 'android-34'".
     */
    private suspend fun ensureCompileSdkPlatform(
        proot: File,
        androidHome: File,
        platform: String,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        if (File(androidHome, "platforms/$platform/android.jar").isFile) return
        val api = platform.removePrefix("android-")
        val packageSpec = "platforms;$platform"
        val sdkmanager = listOf(
            "cmdline-tools/latest/bin/sdkmanager",
            "cmdline-tools/bin/sdkmanager",
            "tools/bin/sdkmanager",
        ).map { File(androidHome, it) }.firstOrNull(File::isFile)
        if (sdkmanager != null) {
            onProgress(RuntimeInstallProgress("Installing $platform platform", 0.9f, indeterminate = true))
            val installed = runCatching {
                process(
                    proot, rootfs, androidHome, emptyMap(),
                    listOf(
                        "/usr/bin/bash", "-lc",
                        "yes | ANDROID_HOME=/root/android-sdk ANDROID_SDK_ROOT=/root/android-sdk " +
                            "${sdkmanager.absolutePath} --sdk_root=/root/android-sdk $packageSpec",
                    ),
                ).waitFor() == 0
            }.getOrDefault(false)
            if (installed && File(androidHome, "platforms/$platform/android.jar").isFile) return
        }
        // Fallback: extract the official platform zip (licenses already accepted
        // by the preinstalled SDK packages in the bundle). Google renamed the
        // base API 34 archive to platform-34-ext7_r03.zip (still platforms;android-34).
        val archiveName = when (platform) {
            "android-34" -> "platform-34-ext7_r03.zip"
            else -> "platform-${api}_r03.zip"
        }
        val url = "https://dl.google.com/android/repository/$archiveName"
        onProgress(RuntimeInstallProgress("Downloading $platform platform", 0.85f, indeterminate = true))
        val archive = File(downloads, "platform-${api}.zip")
        downloadPlatformArchive(url, archive)
        onProgress(RuntimeInstallProgress("Installing $platform platform", 0.95f, indeterminate = true))
        val staging = File(androidHome, "platforms/.${platform}.installing")
        staging.deleteRecursively()
        staging.mkdirs()
        extractZipArchive(archive, staging)
        // Zip roots are either android-XX/ or the platform files directly.
        val nested = staging.listFiles()?.singleOrNull { it.isDirectory && it.name.startsWith("android-") }
        val platformRoot = nested ?: staging
        val target = File(androidHome, "platforms/$platform")
        target.deleteRecursively()
        if (nested != null) {
            check(platformRoot.renameTo(target)) { "Could not activate $platform platform" }
        } else {
            check(staging.renameTo(target)) { "Could not activate $platform platform" }
        }
        archive.delete()
        require(File(target, "android.jar").isFile) { "$platform platform is missing android.jar" }
    }

    private suspend fun downloadPlatformArchive(url: String, destination: File) {
        destination.parentFile?.mkdirs()
        if (destination.isFile && destination.length() > 1_000_000L) return
        val temporary = File(destination.parentFile, "${destination.name}.part")
        temporary.delete()
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 20_000
        connection.readTimeout = 120_000
        connection.instanceFollowRedirects = true
        check(connection.responseCode in 200..299) { "Platform download failed with HTTP ${connection.responseCode}" }
        connection.inputStream.use { input ->
            FileOutputStream(temporary).use { output ->
                input.copyTo(output)
            }
        }
        connection.disconnect()
        require(temporary.length() > 1_000_000L) { "Downloaded platform archive is too small" }
        destination.delete()
        check(temporary.renameTo(destination)) { "Could not finish platform download" }
    }

    private fun writeAndroidGradleInitScript(runtimeRootfs: File) {
        val script = File(runtimeRootfs, "root/.gradle/init.d/pocketdev-android.gradle")
        script.parentFile?.mkdirs()
        script.writeText(
            """
            def pocketMaven = uri('/root/maven/localMvnRepository')
            beforeSettings { settings ->
                settings.pluginManagement.repositories {
                    maven { url = pocketMaven }
                    google()
                    mavenCentral()
                    gradlePluginPortal()
                }
            }
            settingsEvaluated { settings ->
                settings.dependencyResolutionManagement.repositories {
                    maven { url = pocketMaven }
                }
            }
            gradle.beforeProject { project ->
                project.extensions.extraProperties.set(
                    'android.aapt2FromMavenOverride',
                    '/root/android-sdk/build-tools/35.0.0/aapt2'
                )
                project.buildscript.repositories {
                    maven { url = pocketMaven }
                }
            }
            """.trimIndent() + "\n",
        )
    }

    @Synchronized
    private fun writeAndroidGradleConfiguration(runtimeRootfs: File) {
        val aapt2 = File(runtimeRootfs, ANDROID_AAPT2_HOST_PATH)
        if (!aapt2.isFile) return

        writeAndroidGradleInitScript(runtimeRootfs)
        val gradleDir = File(runtimeRootfs, "root/.gradle").apply { mkdirs() }
        val properties = File(gradleDir, "gradle.properties")
        val existingLines = properties.readTextOrNull()?.lineSequence()?.toList().orEmpty()
        val managedLines = listOf(
            "$ANDROID_AAPT2_PROPERTY=$ANDROID_AAPT2_GUEST_PATH",
            "$GRADLE_JVMARGS_PROPERTY=-Xmx512m -XX:MaxMetaspaceSize=256m -Dfile.encoding=UTF-8",
            "$GRADLE_WORKERS_PROPERTY=2",
            "$GRADLE_PARALLEL_PROPERTY=false",
            "$KOTLIN_EXECUTION_PROPERTY=in-process",
            // Gradle toolchain auto-detection does not see the guest JDK under
            // PRoot; without this path every jvmToolchain(17) build fails with
            // ToolchainDownloadFailedException.
            "$GRADLE_JAVA_INSTALLATIONS_PROPERTY=$ANDROID_JDK_GUEST_PATH",
        )
        val updatedLines = existingLines.filterNot(::isManagedAndroidGradleProperty) + managedLines
        if (existingLines == updatedLines) return

        val temporary = File(gradleDir, "gradle.properties.pocketdev.tmp")
        temporary.writeText(updatedLines.joinToString("\n").trimEnd() + "\n")
        Os.rename(temporary.absolutePath, properties.absolutePath)
    }

    /**
     * Instaleaza comanda `mtop` in guest (assets/mtop.py -> usr/local/bin/mtop).
     * E un monitor de procese care citeste /proc direct, fara /proc/stat pe care
     * SELinux il interzice aplicatiilor (htop si w nu pot merge in container).
     * Markerul forteaza rescrierea cand scriptul din assets se schimba.
     */
    fun ensureMtop() {
        val marker = File(rootfs, ".pocket-mtop-version")
        if (marker.readTextOrNull() == MTOP_VERSION) return
        val target = File(rootfs, "usr/local/bin/mtop")
        target.parentFile?.mkdirs()
        context.assets.open("mtop.py").use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        target.setExecutable(true)
        val readme = File(rootfs, "root/README_procwatch.md")
        readme.parentFile?.mkdirs()
        context.assets.open("README_procwatch.md").use { input ->
            readme.outputStream().use { output -> input.copyTo(output) }
        }
        marker.writeText(MTOP_VERSION)
    }

    /**
     * One-time upgrade path from the old single-bundle layout: devices that already
     * installed every tool keep all stacks without re-downloading anything.
     */
    fun migrateLegacyToolMarkers() {
        if (!File(rootfs, "usr/bin/bash").isFile) return
        if (languageToolsMarker.readTextOrNull() != LANGUAGE_TOOLS_VERSION) return
        if (coreToolsMarker.readTextOrNull() != CORE_TOOLS_VERSION) coreToolsMarker.writeText(CORE_TOOLS_VERSION)
        val state = readDevStackState()
        DevStack.entries.forEach { stack -> if (!state.containsKey(stack.name)) state[stack.name] = true }
        writeDevStackState(state)
    }

    fun installedStacks(): Set<DevStack> = readDevStackState()
        .filterValues { it }
        .keys
        .mapNotNull { name -> runCatching { DevStack.valueOf(name) }.getOrNull() }
        .filter(::isStackInstalled)
        .toSet()

    fun isStackInstalled(stack: DevStack): Boolean {
        if (readDevStackState()[stack.name] != true) return false
        if (stack != DevStack.ANDROID) return true
        return File(rootfs, "root/.pocket-android-tools-version").readTextOrNull() == ANDROID_TOOLS_VERSION &&
            File(rootfs, "root/android-sdk/platforms/android-36/android.jar").isFile &&
            File(rootfs, "root/android-sdk/build-tools/35.0.0/aapt2").isFile &&
            File(rootfs, "opt/gradle/gradle-8.14.3/bin/gradle").isFile &&
            File(rootfs, "root/maven/localMvnRepository").let { it.isDirectory && !it.list().isNullOrEmpty() } &&
            File(rootfs, "root/.gradle/init.d/pocketdev-android.gradle").isFile
    }

    private fun readDevStackState(): MutableMap<String, Boolean> {
        if (!devStacksFile.isFile) return mutableMapOf()
        return runCatching {
            val obj = JSONObject(devStacksFile.readText())
            mutableMapOf<String, Boolean>().apply {
                DevStack.entries.forEach { stack ->
                    if (obj.has(stack.name)) put(stack.name, obj.optBoolean(stack.name))
                }
            }
        }.getOrDefault(mutableMapOf())
    }

    private fun writeDevStackState(state: Map<String, Boolean>) {
        devStacksFile.parentFile?.mkdirs()
        val obj = JSONObject()
        state.forEach { (name, value) -> obj.put(name, value) }
        devStacksFile.writeText(obj.toString())
    }

    private suspend fun installNodeIfNeeded(
        proot: File,
        from: Float,
        to: Float,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        if (File(rootfs, "usr/local/bin/node").exists()) return
        onProgress(RuntimeInstallProgress("Downloading Node.js $NODE_VERSION LTS", from))
        downloads.mkdirs()
        val nodeFileName = "node-$NODE_VERSION-linux-arm64.tar.gz"
        val nodeBaseUrl = "https://nodejs.org/dist/$NODE_VERSION"
        val checksum = fetchText("$nodeBaseUrl/SHASUMS256.txt")
            .lineSequence()
            .map(String::trim)
            .firstOrNull { it.endsWith("  $nodeFileName") }
            ?.substringBefore(' ')
            ?: error("Node.js checksum was not found")
        val nodeArchive = File(downloads, nodeFileName)
        downloadVerified("$nodeBaseUrl/$nodeFileName", nodeArchive, checksum) { downloaded, total ->
            val ratio = if (total > 0) downloaded.toFloat() / total else 0f
            onProgress(
                RuntimeInstallProgress(
                    "Downloading Node.js $NODE_VERSION LTS",
                    from + ratio * (to - from),
                    downloaded,
                    total.takeIf { it > 0 },
                ),
            )
        }
        onProgress(RuntimeInstallProgress("Installing Node.js and npm", to))
        val nodeStaging = File(runtimeDir, "node.installing")
        nodeStaging.deleteRecursively()
        nodeStaging.mkdirs()
        extractNodeArchive(nodeArchive, nodeStaging)
        val nodeHome = File(rootfs, "usr/local/lib/nodejs")
        nodeHome.deleteRecursively()
        nodeHome.parentFile?.mkdirs()
        check(nodeStaging.renameTo(nodeHome)) { "Could not activate Node.js" }
        val localBin = File(rootfs, "usr/local/bin").apply { mkdirs() }
        listOf("node", "npm", "npx", "corepack").forEach { command ->
            val link = File(localBin, command)
            if (link.exists() || java.nio.file.Files.isSymbolicLink(link.toPath())) link.delete()
            Os.symlink("../lib/nodejs/bin/$command", link.absolutePath)
        }
        nodeArchive.delete()
    }

    private suspend fun aptInstall(
        proot: File,
        packages: List<String>,
        message: String,
        fraction: Float,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        onProgress(RuntimeInstallProgress(message, fraction))
        aptInstallInternal(proot, packages, fraction, onProgress)
    }

    private suspend fun runSystemMaintenance(
        proot: File,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        onProgress(
            RuntimeInstallProgress(
                message = "Updating the private Ubuntu environment",
                fraction = 0.69f,
                indeterminate = true,
            ),
        )
        writeResolver()
        val command = "export DEBIAN_FRONTEND=noninteractive; " +
            "dpkg --configure -a && " +
            "apt-get -o DPkg::Lock::Timeout=120 -f install -y && " +
            "apt-get -o DPkg::Lock::Timeout=120 update && " +
            "apt-get -o DPkg::Lock::Timeout=120 upgrade -y"
        runGuestCommand(
            proot = proot,
            command = command,
            onFinished = { repairLink2symlinkArtifacts(rootfs) },
            displayCommand = "dpkg --configure -a && apt-get -f install -y && apt-get update && apt-get upgrade -y",
            fraction = 0.69f,
            timeoutMs = 35 * 60 * 1_000L,
            onProgress = onProgress,
            failureMessage = "Ubuntu maintenance could not be completed",
        )
    }

    private suspend fun aptInstallInternal(
        proot: File,
        packages: List<String>,
        fraction: Float,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        require(packages.isNotEmpty()) { "No packages selected" }
        writeResolver()
        val packageNames = packages.joinToString(" ")
        val command = "export DEBIAN_FRONTEND=noninteractive; " +
            "dpkg --configure -a && " +
            "apt-get -o DPkg::Lock::Timeout=120 -f install -y && " +
            "apt-get -o DPkg::Lock::Timeout=120 update && " +
            "apt-get -o DPkg::Lock::Timeout=120 install -y --no-install-recommends $packageNames && " +
            "apt-get clean && rm -rf /var/lib/apt/lists/*"
        runGuestCommand(
            proot = proot,
            command = command,
            onFinished = { repairLink2symlinkArtifacts(rootfs) },
            displayCommand = "dpkg --configure -a && apt-get -f install -y && apt-get install -y $packageNames",
            fraction = fraction,
            timeoutMs = 30 * 60 * 1_000L,
            onProgress = onProgress,
            failureMessage = "Could not install: $packageNames",
        )
    }

    private suspend fun aptRemove(
        proot: File,
        packages: List<String>,
        fraction: Float,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        require(packages.isNotEmpty()) { "No packages selected" }
        val packageNames = packages.joinToString(" ")
        val command = "export DEBIAN_FRONTEND=noninteractive; " +
            "apt-get -o DPkg::Lock::Timeout=120 purge -y $packageNames && " +
            "apt-get clean && rm -rf /var/lib/apt/lists/*"
        runGuestCommand(
            proot = proot,
            command = command,
            displayCommand = "apt-get purge -y $packageNames",
            fraction = fraction,
            timeoutMs = 20 * 60 * 1_000L,
            onProgress = onProgress,
            failureMessage = "Could not remove: $packageNames",
        )
    }

    private suspend fun runGuestCommand(
        proot: File,
        command: String,
        displayCommand: String,
        fraction: Float,
        timeoutMs: Long,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
        failureMessage: String,
        emulateHardLinks: Boolean = true,
        onFinished: (() -> Unit)? = null,
    ) {
        onProgress(
            RuntimeInstallProgress(
                message = displayCommand,
                fraction = fraction,
                terminalLine = "root@pocket:~# $displayCommand",
                indeterminate = true,
                event = RuntimeInstallEvent.COMMAND,
            ),
        )
        val running = process(
            proot = proot,
            rootfs = rootfs,
            workspace = File(rootfs, "root"),
            environment = emptyMap(),
            guestCommand = listOf("/usr/bin/env", "bash", "-lc", command),
            emulateHardLinks = emulateHardLinks,
        )
        val native = running as? NativeSpawnProcess
        val collected = StringBuilder()
        try {
            withTimeout(timeoutMs) {
                var offset = 0L
                var pending = ""
                while (running.isAlive || (native?.outputFile?.length() ?: 0L) > offset) {
                    coroutineContext.ensureActive()
                    val file = native?.outputFile
                    if (file != null && file.length() > offset) {
                        RandomAccessFile(file, "r").use { input ->
                            input.seek(offset)
                            val available = (input.length() - offset).coerceAtMost(256 * 1024).toInt()
                            val bytes = ByteArray(available)
                            input.readFully(bytes)
                            offset += available
                            pending += bytes.toString(Charsets.UTF_8).replace('\r', '\n')
                        }
                        val parts = pending.split('\n')
                        pending = parts.last()
                        for (raw in parts.dropLast(1)) {
                            val line = sanitizeTerminalLine(raw)
                            if (line.isNotBlank()) {
                                collected.appendLine(line)
                                if (collected.length > MAX_COLLECTED_OUTPUT) collected.delete(0, collected.length - MAX_COLLECTED_OUTPUT)
                                onProgress(
                                    RuntimeInstallProgress(
                                        message = line,
                                        fraction = fraction,
                                        terminalLine = line,
                                        indeterminate = true,
                                        event = RuntimeInstallEvent.OUTPUT,
                                    ),
                                )
                            }
                        }
                    } else {
                        delay(80)
                    }
                }
                sanitizeTerminalLine(pending).takeIf(String::isNotBlank)?.let { line ->
                    collected.appendLine(line)
                    onProgress(RuntimeInstallProgress(line, fraction, terminalLine = line, indeterminate = true, event = RuntimeInstallEvent.OUTPUT))
                }
            }
        } finally {
            if (running.isAlive) running.destroy()
            // Runs even when apt failed: a half-applied dpkg transaction still
            // leaves the status-old backup as a dangling shim.
            onFinished?.invoke()
        }
        val exit = running.waitFor()
        onProgress(
            RuntimeInstallProgress(
                message = if (exit == 0) "Command completed" else "Command failed (exit $exit)",
                fraction = fraction,
                terminalLine = "[exit $exit] $displayCommand",
                event = RuntimeInstallEvent.COMMAND_COMPLETED,
            ),
        )
        check(exit == 0) { actionableProcessError(collected.toString(), failureMessage) }
    }

    private fun sanitizeTerminalLine(raw: String): String = raw
        .replace(ANSI_ESCAPE, "")
        .filter { it == '\t' || it.code >= 32 }
        .take(MAX_TERMINAL_LINE)

    /** Returns the exit code, or null when the probe times out. */
    private suspend fun guestCommandExitCode(proot: File, command: String): Int? {
        val check = process(
            proot = proot,
            rootfs = rootfs,
            workspace = File(rootfs, "root"),
            environment = emptyMap(),
            guestCommand = listOf("/usr/bin/env", "bash", "-lc", command),
        )
        return try {
            val finished = withTimeoutOrNull(30_000L) {
                while (check.isAlive) delay(50)
                true
            } == true
            if (!finished) {
                if (check.isAlive) check.destroyForcibly()
                runCatching { check.waitFor() }
                null
            } else {
                check.waitFor()
            }
        } catch (error: Throwable) {
            if (check.isAlive) check.destroyForcibly()
            throw error
        }
    }

    private suspend fun verifyGuest(proot: File, command: String, failureMessage: String) {
        val verify = process(
            proot = proot,
            rootfs = rootfs,
            workspace = File(rootfs, "root"),
            environment = emptyMap(),
            guestCommand = listOf("/usr/bin/env", "bash", "-lc", command),
        )
        withTimeout(60_000L) {
            while (verify.isAlive) delay(50)
        }
        val exit = verify.waitFor()
        val output = (verify as? NativeSpawnProcess)?.outputFile
            ?.let(::readProcessOutputSafely)
            .orEmpty()
            .trim()
        check(exit == 0) { actionableProcessError(output, failureMessage) }
    }

    /**
     * Ubuntu 20.04 uses a merged-/usr layout. A partially extracted or upgraded
     * runtime can lose these top-level links while all readiness markers remain,
     * making every ELF executable misleadingly fail with ENOENT. Restore only
     * the known Ubuntu compatibility links and never replace real directories.
     */
    private fun isValidCoreRootfs(targetRootfs: File): Boolean =
        ensureRootfsCompatibilityLinks(targetRootfs) &&
            File(targetRootfs, "usr/bin/bash").isFile &&
            File(targetRootfs, ".pocket-rootfs-version").readTextOrNull() == ROOTFS_VERSION

    private fun ensureRootfsCompatibilityLinks(targetRootfs: File = rootfs): Boolean {
        if (!targetRootfs.isDirectory) return false
        val links = mapOf(
            "bin" to "usr/bin",
            "lib" to "usr/lib",
            "sbin" to "usr/sbin",
        )
        return runCatching {
            links.forEach { (name, destination) ->
                val link = File(targetRootfs, name)
                val path = link.toPath()
                if (java.nio.file.Files.isSymbolicLink(path)) {
                    if (java.nio.file.Files.readSymbolicLink(path).toString() != destination) {
                        java.nio.file.Files.delete(path)
                        Os.symlink(destination, link.absolutePath)
                    }
                } else if (link.exists()) {
                    check(link.isDirectory) { "Linux /$name is not a directory or symbolic link" }
                } else {
                    Os.symlink(destination, link.absolutePath)
                }
            }
            File(targetRootfs, "usr/bin/env").canExecute() &&
                File(targetRootfs, "usr/bin/bash").canExecute() &&
                File(targetRootfs, "lib/ld-linux-aarch64.so.1").exists()
        }.onFailure {
            android.util.Log.e("RuntimeInstaller", "Could not repair Linux compatibility links", it)
        }.getOrDefault(false)
    }

    private fun actionableProcessError(output: String, fallback: String): String {
        val lines = output.lineSequence().map(String::trim).filter(String::isNotBlank).toList()
        val primaryProotError = lines.firstOrNull {
            it.startsWith("proot error:") && !it.contains("can't chmod")
        } ?: lines.firstOrNull { it.startsWith("proot error:") }
        return primaryProotError ?: output.trim().takeLast(1_000).ifBlank { fallback }
    }

    /**
     * Reads a captured PRoot process output file as UTF-8 with replacement,
     * so a stray non-UTF-8 byte in the bundled runtime (for example a binary
     * .pth file from a tarball built on a non-UTF-8 filesystem) does not
     * abort setup.
     */
    private fun readProcessOutputSafely(file: File): String = runCatching {
        val decoder = java.nio.charset.StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPLACE)
        val bytes = file.readBytes()
        val buffer = java.nio.ByteBuffer.wrap(bytes)
        decoder.decode(buffer).toString()
    }.getOrElse { error ->
        android.util.Log.w("RuntimeInstaller", "Could not decode process output as UTF-8: ${error.message}")
        ""
    }

    suspend fun initializeExisting(onProgress: suspend (RuntimeInstallProgress) -> Unit): InstalledRuntime {
        val installed = installedRuntime()
        onProgress(RuntimeInstallProgress("Checking private runtime files", 0.15f))
        writeResolver()
        ensureSettingsAndHooks()
        File(context.filesDir, "runtime-bridge").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        onProgress(RuntimeInstallProgress("Preparing the Android runtime bridge", 0.42f))
        check(File(rootfs, "usr/local/bin/node").canExecute()) { "Core runtime is missing Node.js" }
        check(File(rootfs, "usr/bin/git").canExecute()) { "Core runtime is missing Git" }
        onProgress(RuntimeInstallProgress("Private runtime is ready", 1f))
        return installed
    }

    internal fun buildProotLaunch(
        proot: File,
        rootfs: File,
        workspace: File,
        guestCommand: List<String>,
        guestWorkspacePath: String = "/workspace",
        guestCwd: String = guestWorkspacePath,
        extraBinds: List<Pair<String, String>> = emptyList(),
        environment: Map<String, String> = emptyMap(),
        prependPath: List<String> = emptyList(),
        emulateHardLinks: Boolean = true,
    ): ProotLaunch {
        require(
            guestWorkspacePath == "/workspace" ||
                Regex("^/workspace/[a-z0-9](?:[a-z0-9-]{0,62}[a-z0-9])?$").matches(guestWorkspacePath),
        ) { "Invalid project workspace path" }
        require(guestCwd.startsWith("/") && guestCwd.split('/').none { it == ".." }) {
            "Invalid guest working directory"
        }
        extraBinds.forEach { (_, guestPath) ->
            require(guestPath.startsWith("/") && guestPath.split('/').none { it == ".." }) {
                "Invalid bind target: $guestPath"
            }
        }
        workspace.mkdirs()
        File(rootfs, guestWorkspacePath.removePrefix("/")).mkdirs()
        extraBinds.forEach { (_, guestPath) ->
            File(rootfs, guestPath.removePrefix("/")).mkdirs()
        }
        File(rootfs, guestCwd.removePrefix("/")).mkdirs()
        val bridge = File(context.filesDir, "runtime-bridge").apply { mkdirs() }
        val argv = buildProotArgv(
            prootPath = proot.absolutePath,
            rootfs = rootfs,
            workspace = workspace,
            bridgeDir = bridge,
            guestWorkspacePath = guestWorkspacePath,
            guestCwd = guestCwd,
            guestCommand = guestCommand,
            extraBinds = extraBinds,
            emulateHardLinks = emulateHardLinks,
        )
        val prootTemp = File(context.cacheDir, "proot-tmp").apply { mkdirs() }
        val androidReady =
            File(rootfs, "root/.pocket-android-tools-version").readTextOrNull() == ANDROID_TOOLS_VERSION
        val basePath = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
        val baseEnv = buildMap {
            put("HOME", "/root")
            if (androidReady) {
                put("ANDROID_HOME", "/root/android-sdk")
                put("ANDROID_SDK_ROOT", "/root/android-sdk")
                put("GRADLE_HOME", "/opt/gradle/gradle-8.14.3")
                put("GRADLE_USER_HOME", "/root/.gradle")
                put("ORG_GRADLE_PROJECT_android.aapt2FromMavenOverride", "/root/android-sdk/build-tools/35.0.0/aapt2")
                put("PATH", "/opt/gradle/gradle-8.14.3/bin:/root/android-sdk/build-tools/35.0.0:/root/android-sdk/cmdline-tools/latest/bin:$basePath")
            } else {
                put("PATH", basePath)
            }
            put("LANG", "C.UTF-8")
            put("TERM", "xterm-256color")
            put("LD_LIBRARY_PATH", context.applicationInfo.nativeLibraryDir)
            put("PROOT_NO_SECCOMP", "1")
            put("PROOT_TMP_DIR", prootTemp.absolutePath)
            put("PROOT_LOADER", File(context.applicationInfo.nativeLibraryDir, "libprootloader.so").absolutePath)
            // Also protects any glibc helper Claude starts later.
            put("GLIBC_TUNABLES", "glibc.pthread.rseq=0")
        }
        return ProotLaunch(
            argv = argv,
            environment = mergeProotEnvironment(baseEnv, environment, prependPath),
        )
    }

    fun process(
        proot: File,
        rootfs: File,
        workspace: File,
        environment: Map<String, String>,
        guestCommand: List<String>,
        guestWorkspacePath: String = "/workspace",
        emulateHardLinks: Boolean = true,
        outputFile: File = File(context.cacheDir, "runtime-output-${System.nanoTime()}.log"),
        pseudoTerminal: Boolean = false,
        ptyRows: Int = 40,
        ptyColumns: Int = 120,
        rawInput: Boolean = false,
        guestCwd: String = guestWorkspacePath,
        extraBinds: List<Pair<String, String>> = emptyList(),
        prependPath: List<String> = emptyList(),
    ): Process {
        check(ensureRootfsCompatibilityLinks()) { "Core runtime has an invalid Linux filesystem layout" }
        require(
            guestWorkspacePath == "/workspace" ||
                Regex("^/workspace/[a-z0-9](?:[a-z0-9-]{0,62}[a-z0-9])?$").matches(guestWorkspacePath),
        ) { "Invalid project workspace path" }
        // Self-heal devices whose Android tools were installed by an older app
        // version before the global AAPT2 override was persisted.
        writeAndroidGradleConfiguration(rootfs)
        ensureMtop()
        ensureWorkspaceTrust(guestWorkspacePath)
        val launch = buildProotLaunch(
            proot = proot,
            rootfs = rootfs,
            workspace = workspace,
            guestCommand = guestCommand,
            guestWorkspacePath = guestWorkspacePath,
            guestCwd = guestCwd,
            extraBinds = extraBinds,
            environment = environment,
            prependPath = prependPath,
            emulateHardLinks = emulateHardLinks,
        )
        return NativeSpawnProcess.start(
            argv = launch.argv,
            environment = launch.environment,
            cwd = context.filesDir.absolutePath,
            outputFile = outputFile,
            pseudoTerminal = pseudoTerminal,
            ptyRows = ptyRows,
            ptyColumns = ptyColumns,
            rawInput = rawInput,
        )
    }

    fun processForProject(
        projectSlug: String,
        guestCommand: List<String>,
        pseudoTerminal: Boolean = false,
        ptyRows: Int = 40,
        ptyColumns: Int = 120,
    ): Process {
        val installed = installedRuntime()
        val guestWorkspacePath = "/workspace/$projectSlug"
        val workspace = File(context.filesDir, "workspace/$projectSlug")
        return process(
            proot = installed.proot,
            rootfs = installed.rootfs,
            workspace = workspace,
            environment = emptyMap(),
            guestCommand = guestCommand,
            guestWorkspacePath = guestWorkspacePath,
            pseudoTerminal = pseudoTerminal,
            ptyRows = ptyRows,
            ptyColumns = ptyColumns,
        )
    }

    fun ensureSettingsAndHooks() {
        val hook = File(rootfs, "opt/pocket/permission-hook.sh")
        hook.parentFile?.mkdirs()
        // Bridge each PermissionRequest through /pocket-bridge so the Android
        // ToolPermissionGate can ALLOW / ASK / FORBID. The guest waits for a
        // .response file written by ClaudeRuntimeBridge.respondToApproval.
        hook.writeText(
            """#!/bin/sh
INPUT=${'$'}(cat)
ID="${'$'}(date +%s%N 2>/dev/null || date +%s)-${'$'}${'$'}"
BRIDGE="/pocket-bridge"
REQUEST="${'$'}BRIDGE/${'$'}ID.request"
RESPONSE="${'$'}BRIDGE/${'$'}ID.response"
printf '%s' "${'$'}INPUT" > "${'$'}REQUEST" || exit 0
i=0
while [ ! -f "${'$'}RESPONSE" ] && [ "${'$'}i" -lt 600 ]; do
  sleep 0.1
  i=${'$'}((i+1))
done
if [ -f "${'$'}RESPONSE" ]; then
  DECISION=${'$'}(cat "${'$'}RESPONSE")
  rm -f "${'$'}REQUEST" "${'$'}RESPONSE"
  if [ "${'$'}DECISION" = "allow" ]; then
    printf '%s\n' '{"hookSpecificOutput":{"hookEventName":"PermissionRequest","decision":{"behavior":"allow"}}}'
  else
    printf '%s\n' '{"hookSpecificOutput":{"hookEventName":"PermissionRequest","decision":{"behavior":"deny","message":"Denied by Mobile Harness permission policy"}}}'
  fi
else
  rm -f "${'$'}REQUEST"
  printf '%s\n' '{"hookSpecificOutput":{"hookEventName":"PermissionRequest","decision":{"behavior":"deny","message":"Permission request timed out"}}}'
fi
""",
        )
        Os.chmod(hook.absolutePath, 0b111101101)

        // Only read-only tools stay in permissions.allow. Bash / Edit / Write /
        // NotebookEdit must hit the PermissionRequest hook so ToolPermissionGate
        // can enforce per-tool policy (ASK would never fire if pre-allowed).
        val settingsContent = JSONObject()
            .put("disableAllHooks", false)
            .put(
                "permissions",
                JSONObject()
                    .put("allow", claudeWorkspaceToolRules())
                    .put("defaultMode", "default"),
            )
            .put(
                "hooks",
                JSONObject().put(
                    "PermissionRequest",
                    org.json.JSONArray().put(
                        JSONObject()
                            .put("matcher", "Bash|Edit|Write|NotebookEdit")
                            .put(
                                "hooks",
                                org.json.JSONArray().put(
                                    JSONObject().put("type", "command").put("command", "/opt/pocket/permission-hook.sh"),
                                ),
                            ),
                    ),
                ),
            )
            .toString()

        val settingsPaths = listOf(
            File(rootfs, "root/.claude/pocket-settings.json"),
            File(rootfs, "root/.claude/settings.json"),
            File(rootfs, "etc/claude/settings.json"),
        )
        for (target in settingsPaths) {
            target.parentFile?.mkdirs()
            target.writeText(settingsContent)
        }
        ensureWorkspaceTrust("/workspace")
    }

    private fun ensureWorkspaceTrust(workspacePath: String) {
        val stateFile = File(rootfs, "root/.claude.json")
        val state = runCatching { JSONObject(stateFile.readText()) }.getOrElse { JSONObject() }
        // Older alpha builds incorrectly wrote settings into Claude's state file.
        // Keep Claude's generated state, but remove only those stale settings keys.
        listOf("disableAllHooks", "permissions", "hooks", "allowedTools", "autoApprove")
            .forEach(state::remove)
        val projects = state.optJSONObject("projects") ?: JSONObject()
        val workspace = projects.optJSONObject(workspacePath) ?: JSONObject()
        workspace.put("hasTrustDialogAccepted", true)
        projects.put(workspacePath, workspace)
        state.put("projects", projects)
        stateFile.writeText(state.toString())
    }

    private fun claudeWorkspaceToolRules() = org.json.JSONArray().apply {
        // Read-only tools only; mutating tools go through ToolPermissionGate.
        put("Read")
        put("Glob")
        put("Grep")
    }

    private fun writeResolver() {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val dns = manager.getLinkProperties(manager.activeNetwork)?.dnsServers.orEmpty()
        // The guest runs glibc on PRoot without an IPv6 stack, so IPv6
        // nameservers (common on cellular links) leave it unresolvable.
        //
        // Do not trust the network resolver first: some carrier/VPN resolvers
        // (e.g. 100.100.x.x) answer NXDOMAIN for github.com / opencode.ai.
        // glibc treats an authoritative NXDOMAIN as final and never tries the
        // next nameserver, so those hosts become unreachable (opencode, gh,
        // installers). Put known-good public resolvers first and keep the
        // network ones as a fallback for captive/private zones.
        val publicDns = listOf("1.1.1.1", "8.8.8.8")
        val networkDns = dns.mapNotNull { it.hostAddress }
            .filter { !it.contains(':') && it !in publicDns }
        val servers = publicDns + networkDns
        File(rootfs, "etc/resolv.conf").writeText(servers.joinToString("\n") { "nameserver $it" } + "\n")
        writeGuestIpv4Pins()
        writeAptSandboxConfig()
        writeNpmPathConfig()
        writeAndroidSdkProfileConfig()
    }

    /**
     * The guest has no IPv6 stack. Some hosts (models.opencode.ai is on
     * Cloudflare) can resolve AAAA-only depending on the link, and Bun —
     * opencode's runtime — then stalls on connect at server startup, which
     * blocks every headless `opencode run`. Refresh an A-record pin in
     * /etc/hosts while the host still has connectivity (keep the previous pin
     * when resolution fails) and bias glibc toward IPv4-mapped precedence.
     */
    private fun writeGuestIpv4Pins() {
        val hostsFile = File(rootfs, "etc/hosts")
        val previousPin = runCatching { hostsFile.readText() }.getOrDefault("")
            .lineSequence()
            .firstOrNull { it.contains(" models.opencode.ai") }
            ?.substringBefore(" models.opencode.ai")
            ?.trim()
        val fresh = runCatching {
            java.net.InetAddress.getAllByName("models.opencode.ai")
                .firstOrNull { it is java.net.Inet4Address }?.hostAddress
        }.getOrNull()
        rewriteGuestHosts(hostsFile, fresh ?: previousPin)
        val gai = File(rootfs, "etc/gai.conf")
        val gaiText = runCatching { gai.readText() }.getOrDefault("")
        if (!gaiText.contains("precedence ::ffff:0:0/96")) {
            gai.parentFile?.mkdirs()
            gai.writeText("$gaiText\nprecedence ::ffff:0:0/96  100\n")
        }
    }

    /**
     * A killed PRoot wrapper leaves guest children (bun/node/python) alive:
     * they reparent to init and a stale `opencode serve` then blocks the next
     * headless run at startup (socket/DB handshake against a dead instance).
     * Kill same-uid orphans (ppid == 1) whose cmdline matches guest agent
     * binaries. Interactive PTY sessions keep a live parent chain and are
     * never touched.
     */
    fun killGuestOrphans() {
        // After a process-death recovery the "orphans" may be the user's still
        // working agent (START_STICKY recreated the service, the guest survived).
        // The service clears this flag when the user presses Stop or when a new
        // task deliberately takes over the device.
        if (RuntimeTaskController.recoveryActive) {
            android.util.Log.w("RuntimeInstaller", "killGuestOrphans skipped: recovery in progress, sparing surviving guest processes")
            return
        }
        val markers = GuestOrphanScan.orphanMarkers()
        val mine = android.os.Process.myPid()
        val candidates = File("/proc").listFiles { file -> file.name.toIntOrNull() != null } ?: return
        for (dir in candidates) {
            runCatching {
                val pid = dir.name.toInt()
                if (pid == mine) return@runCatching
                val stat = File(dir, "stat").readText()
                val ppid = stat.substringAfterLast(')').trim().split(' ').getOrNull(1)?.toIntOrNull()
                    ?: return@runCatching
                if (ppid != 1) return@runCatching
                val cmdline = File(dir, "cmdline").inputStream().use { stream ->
                    stream.readBytes().decodeToString()
                }
                if (cmdline.isNotBlank() && markers.any { it in cmdline }) {
                    android.os.Process.killProcess(pid)
                }
            }
        }
        clearStaleOpencodeServiceRegistration()
    }

    /** Number of reparented guest processes currently alive (recovery reporting). */
    fun countGuestOrphans(): Int = GuestOrphanScan.countSurvivors(GuestOrphanScan.orphanMarkers())

    /**
     * `opencode run --standalone` registers a managed service in
     * `~/.local/state/opencode/service.json`. If that process is later killed
     * without deregistering, the next run tries to talk to the dead pid and
     * exits with zero stdout (empty runtime-output log). Drop the registration
     * whenever the recorded pid is gone.
     */
    private fun clearStaleOpencodeServiceRegistration() {
        val serviceState = File(rootfs, "root/.local/state/opencode/service.json")
        if (!serviceState.isFile) return
        runCatching {
            val json = JSONObject(serviceState.readText())
            val pid = json.optInt("pid", -1)
            if (pid > 0 && File("/proc/$pid").exists()) return
            serviceState.delete()
        }.onFailure {
            runCatching { serviceState.delete() }
        }
    }

    /**
     * npm global binaries land in `<npm-prefix>/bin` (here
     * /usr/local/lib/nodejs/bin), which is not part of the default guest
     * PATH. Profile the login shell so `bash --login` finds tools installed
     * with `npm install -g`.
     */
    private fun writeNpmPathConfig() {
        File(rootfs, "etc/profile.d/10-nodejs-bins.sh").writeText(
            "export PATH=/usr/local/lib/nodejs/bin:\$PATH\n",
        )
    }

    /**
     * Interactive login shells (and any bare `gradle`/`gradlew` the user runs
     * in the terminal tab) never go through RuntimeInstaller.process(), so
     * they used to miss ANDROID_HOME and Gradle demanded a project-local
     * local.properties for every cloned Android repo. Profile the login shell
     * the same way headless agent sessions already set the SDK.
     */
    private fun writeAndroidSdkProfileConfig() {
        val androidHome = File(rootfs, "root/android-sdk")
        if (!androidHome.isDirectory) return
        // Shell identifiers cannot contain dots, so the aapt2 override lives
        // in ~/.gradle/gradle.properties / process() env, not here.
        File(rootfs, "etc/profile.d/10-android-sdk.sh").writeText(
            """
            export ANDROID_HOME=/root/android-sdk
            export ANDROID_SDK_ROOT=/root/android-sdk
            export GRADLE_HOME=/opt/gradle/gradle-8.14.3
            export GRADLE_USER_HOME=/root/.gradle
            export PATH=/opt/gradle/gradle-8.14.3/bin:/root/android-sdk/build-tools/35.0.0:/root/android-sdk/cmdline-tools/latest/bin:${'$'}PATH
            """.trimIndent() + "\n",
        )
    }

    /**
     * Disable the apt root-sandbox. The http method tries to setuid() to the
     * `_apt` user, which fails under PRoot ("Could not switch saved set-user-ID",
     * "Method gave invalid 400 URI", exit 112). Running methods as root sidesteps
     * the setuid emulation gap.
     */
    private fun writeAptSandboxConfig() {
        File(rootfs, "etc/apt/apt.conf.d/99phonebox").writeText(
            "APT::Sandbox::User \"root\";\nAPT::Sandbox::NoUpdate \"true\";\n",
        )
    }

    private fun extractRootfs(archive: File, destination: File) {
        val deferredLinks = mutableListOf<Pair<File, File>>()
        TarArchiveInputStream(GzipCompressorInputStream(BufferedInputStream(archive.inputStream()))).use { tar ->
            var entry: TarArchiveEntry? = tar.nextEntry
            while (entry != null) {
                val cleanName = entry.name.removePrefix("./")
                val target = safeChild(destination, cleanName)
                when {
                    entry.isDirectory -> target.mkdirs()
                    entry.isSymbolicLink -> {
                        target.parentFile?.mkdirs()
                        if (target.exists() || java.nio.file.Files.isSymbolicLink(target.toPath())) target.delete()
                        Os.symlink(entry.linkName, target.absolutePath)
                    }
                    entry.isLink -> {
                        target.parentFile?.mkdirs()
                        val linkTarget = safeChild(destination, entry.linkName.removePrefix("./"))
                        if (linkTarget.exists()) {
                            linkTarget.inputStream().use { input -> FileOutputStream(target).use { input.copyTo(it) } }
                        } else {
                            deferredLinks += target to linkTarget
                        }
                    }
                    entry.isFile -> {
                        target.parentFile?.mkdirs()
                        FileOutputStream(target).use { output -> tar.copyTo(output) }
                        runCatching { Os.chmod(target.absolutePath, entry.mode and 0b111111111) }
                    }
                }
                entry = tar.nextEntry
            }
        }
        deferredLinks.forEach { (target, linkTarget) ->
            require(linkTarget.isFile) { "Archive hard-link target is missing" }
            target.parentFile?.mkdirs()
            linkTarget.inputStream().use { input -> FileOutputStream(target).use { input.copyTo(it) } }
            runCatching { Os.chmod(target.absolutePath, android.system.Os.stat(linkTarget.absolutePath).st_mode) }
        }
    }

    private fun extractZstdTar(archive: File, destination: File, preserveCoreSystemPaths: Boolean = false) {
        val deferredLinks = mutableListOf<Pair<File, File>>()
        TarArchiveInputStream(
            ZstdCompressorInputStream(BufferedInputStream(archive.inputStream())),
        ).use { tar ->
            var entry: TarArchiveEntry? = tar.nextEntry
            while (entry != null) {
                val cleanName = entry.name.removePrefix("./")
                if (cleanName.isNotBlank()) {
                    val target = safeChild(destination, cleanName)
                    val alreadyInstalled =
                        target.exists() || java.nio.file.Files.isSymbolicLink(target.toPath())
                    val blocked = preserveCoreSystemPaths &&
                        overlayMustNotReplace(alreadyInstalled, cleanName)
                    when {
                        entry.isDirectory -> if (!blocked) target.mkdirs()
                        entry.isSymbolicLink -> if (!blocked) {
                            target.parentFile?.mkdirs()
                            if (alreadyInstalled) target.delete()
                            Os.symlink(entry.linkName, target.absolutePath)
                        }
                        entry.isLink -> if (!blocked) {
                            val linkTarget = safeChild(destination, entry.linkName.removePrefix("./"))
                            if (linkTarget.exists()) {
                                createHardLink(target, linkTarget)
                            } else {
                                deferredLinks += target to linkTarget
                            }
                        }
                        entry.isFile -> if (!blocked) {
                            target.parentFile?.mkdirs()
                            FileOutputStream(target).use { output -> tar.copyTo(output) }
                            runCatching { Os.chmod(target.absolutePath, entry.mode and 0b111111111) }
                        }
                    }
                }
                entry = tar.nextEntry
            }
        }
        deferredLinks.forEach { (target, linkTarget) ->
            require(linkTarget.isFile) { "Archive hard-link target is missing" }
            createHardLink(target, linkTarget)
        }
    }

    /**
     * Materialises one archive hard link, preferring a real link over a byte copy.
     *
     * Best effort by design: the Core bundle published today contains no hard-link
     * entries, and `/data` is f2fs, which denies `link(2)` to untrusted apps even for
     * files they own, so on a normal device this falls back to copying. It still saves
     * space on hosts that allow links, and it keeps future bundles that do ship links
     * from filling the device with copies. Guest dpkg unlinks before writing, so
     * replacing a linked binary does not leak into its siblings.
     */
    private fun createHardLink(target: File, linkTarget: File) {
        target.parentFile?.mkdirs()
        if (target.exists() || java.nio.file.Files.isSymbolicLink(target.toPath())) target.delete()
        val linked = runCatching { Os.link(linkTarget.absolutePath, target.absolutePath) }
            .isSuccess
        if (linked) return
        linkTarget.inputStream().use { input -> FileOutputStream(target).use { input.copyTo(it) } }
        runCatching { Os.chmod(target.absolutePath, Os.stat(linkTarget.absolutePath).st_mode) }
    }

    private fun extractNodeArchive(archive: File, destination: File) {
        val deferredLinks = mutableListOf<Pair<File, File>>()
        TarArchiveInputStream(GzipCompressorInputStream(BufferedInputStream(archive.inputStream()))).use { tar ->
            var entry: TarArchiveEntry? = tar.nextEntry
            while (entry != null) {
                val relative = entry.name.removePrefix("./").substringAfter('/', "")
                if (relative.isNotBlank()) {
                    val target = safeChild(destination, relative)
                    when {
                        entry.isDirectory -> target.mkdirs()
                        entry.isSymbolicLink -> {
                            target.parentFile?.mkdirs()
                            if (target.exists() || java.nio.file.Files.isSymbolicLink(target.toPath())) target.delete()
                            Os.symlink(entry.linkName, target.absolutePath)
                        }
                        entry.isLink -> {
                            val relativeLink = entry.linkName.removePrefix("./").substringAfter('/', "")
                            val linkTarget = safeChild(destination, relativeLink)
                            target.parentFile?.mkdirs()
                            if (linkTarget.exists()) {
                                linkTarget.inputStream().use { input -> FileOutputStream(target).use { input.copyTo(it) } }
                            } else {
                                deferredLinks += target to linkTarget
                            }
                        }
                        entry.isFile -> {
                            target.parentFile?.mkdirs()
                            FileOutputStream(target).use { output -> tar.copyTo(output) }
                            runCatching { Os.chmod(target.absolutePath, entry.mode and 0b111111111) }
                        }
                    }
                }
                entry = tar.nextEntry
            }
        }
        deferredLinks.forEach { (target, linkTarget) ->
            require(linkTarget.isFile) { "Node.js archive hard-link target is missing" }
            target.parentFile?.mkdirs()
            linkTarget.inputStream().use { input -> FileOutputStream(target).use { input.copyTo(it) } }
            runCatching { Os.chmod(target.absolutePath, android.system.Os.stat(linkTarget.absolutePath).st_mode) }
        }
    }

    private fun safeChild(root: File, relative: String): File {
        require(relative.isNotBlank() && !relative.startsWith('/')) { "Unsafe archive path" }
        val file = File(root, relative)
        val rootPath = root.canonicalFile.toPath()
        val parentPath = (file.parentFile ?: root).canonicalFile.toPath()
        require(parentPath.startsWith(rootPath)) { "Archive path escapes runtime" }
        return file
    }

    private suspend fun downloadVerified(
        url: String,
        destination: File,
        expectedChecksum: String,
        algorithm: String = "SHA-256",
        onBytes: suspend (downloaded: Long, total: Long) -> Unit,
    ) {
        destination.parentFile?.mkdirs()
        if (destination.isFile && digest(destination, algorithm).equals(expectedChecksum, ignoreCase = true)) {
            onBytes(destination.length(), destination.length())
            return
        }
        val temporary = File(destination.parentFile, "${destination.name}.part")
        var existing = temporary.takeIf(File::isFile)?.length() ?: 0L
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 20_000
        connection.readTimeout = 120_000
        connection.instanceFollowRedirects = true
        if (existing > 0L) connection.setRequestProperty("Range", "bytes=$existing-")
        check(connection.responseCode in 200..299) { "Download failed with HTTP ${connection.responseCode}" }
        val resumed = connection.responseCode == HttpURLConnection.HTTP_PARTIAL && existing > 0L
        if (!resumed) {
            temporary.delete()
            existing = 0L
        }
        val total = connection.contentLengthLong.takeIf { it >= 0L }?.plus(existing) ?: -1L
        connection.inputStream.use { input ->
            FileOutputStream(temporary, resumed).use { output ->
                val buffer = ByteArray(128 * 1024)
                var downloaded = existing
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    downloaded += count
                    onBytes(downloaded, total)
                }
            }
        }
        connection.disconnect()
        if (expectedChecksum.isBlank()) {
            // No checksum configured (bundle not published yet): fail closed.
            temporary.delete()
            error("No checksum configured for ${destination.name}; refusing to install unverified content")
        }
        val actual = digest(temporary, algorithm)
        if (!actual.equals(expectedChecksum, ignoreCase = true)) {
            temporary.delete()
            error("Downloaded file checksum did not match")
        }
        destination.delete()
        check(temporary.renameTo(destination)) { "Could not finish download" }
    }

    private fun fetchText(url: String): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        connection.setRequestProperty("Accept", "application/json")
        check(connection.responseCode in 200..299) { "Request failed with HTTP ${connection.responseCode}" }
        return connection.inputStream.bufferedReader().use { it.readText() }.also { connection.disconnect() }
    }

    private fun digest(file: File, algorithm: String): String {
        val digest = MessageDigest.getInstance(algorithm)
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun File.readTextOrNull(): String? = runCatching { readText().trim() }.getOrNull()

    companion object {
        // Pinned mirrors of the private constants below, so the migration invariants
        // can be asserted without a Context. RuntimeBundle stays private on purpose.
        internal val ROOTFS_VERSION_FOR_TEST get() = ROOTFS_VERSION
        internal val ROOTFS_FILE_FOR_TEST get() = ROOTFS_FILE
        internal val ROOTFS_SHA256_FOR_TEST get() = ROOTFS_SHA256
        internal val SYSTEM_UPGRADE_VERSION_FOR_TEST get() = SYSTEM_UPGRADE_VERSION
        internal val CORE_TOOLS_VERSION_FOR_TEST get() = CORE_TOOLS_VERSION
        internal val LEGACY_CORE_TOOLS_VERSION_FOR_TEST get() = LEGACY_CORE_TOOLS_VERSION
        internal val CORE_BUNDLE_FILE_NAME_FOR_TEST get() = CORE_BUNDLE.fileName
        internal val CORE_BUNDLE_SHA256_FOR_TEST get() = CORE_BUNDLE.sha256
        internal val CORE_BUNDLE_COMPRESSED_BYTES_FOR_TEST get() = CORE_BUNDLE.compressedBytes

        /**
         * Every runtime bundle the installer can fetch, in the same shape the
         * release channel publishes. Used by the tests that keep
         * dist/runtime-bundles/manifest.json honest: a bundle whose name or
         * checksum drifts from the manifest fails the build instead of the
         * first install on a phone.
         */
        internal val BUNDLES_FOR_TEST: List<RuntimeBundle>
            get() = listOf(CORE_BUNDLE, CLAUDE_BUNDLE, PYTHON_BUNDLE, ANDROID_BUNDLE, DSH_BUNDLE, AGY_BUNDLE)

        // PATH dirs a guest `command:` is resolved from (Debian default plus
        // the user-local bin hermes installs into).
        private val GUEST_PATH_DIRS = listOf(
            "/usr/local/sbin",
            "/usr/local/bin",
            "/usr/sbin",
            "/usr/bin",
            "/sbin",
            "/bin",
            "/root/.local/bin",
        )
        const val AGY_GUEST_PATH = "/root/.local/bin/agy"
        const val GITHUB_CLI_GUEST_PATH = "/root/.local/bin/gh"
        const val OPENCODE_GUEST_PATH = "/root/.opencode/bin/opencode"
        const val OPENCODE2_GUEST_PATH = "/root/.opencode/bin/opencode2"
        const val HERMES_GUEST_PATH = "/usr/local/bin/hermes"
        const val HERMES2_GUEST_PATH = "/usr/local/bin/hermes2"
        const val STUDIO_VERSION = "0.7.32"
        const val STUDIO_GUEST_HOME = "/root/.hermes-web-ui"
        const val STUDIO_GUEST_ENTRY = "/usr/local/bin/studio"
        const val STUDIO_DEFAULT_PORT = 8648

        /**
         * The Studio bundle is published from this repository (tag
         * runtime-studio-<version>), not from the shared upstream release that
         * hosts the other runtime bundles — hence the dedicated base URL.
         */
        const val STUDIO_BUNDLE_BASE_URL =
            "https://github.com/Davinci198/mobile-harness-0/releases/download/runtime-studio-$STUDIO_VERSION"
        private const val AGY_VERSION = "1.1.27"
        private const val AGY_RELEASE_URL = "https://storage.googleapis.com/antigravity-public/antigravity-cli/1.1.27-5211191891591168/linux-arm/cli_linux_arm64.tar.gz"
        private const val AGY_RELEASE_SHA512 = "ed45f6930785aa4b42f14e07ace1c9d91a94fb76e760f54acbd7d3d3951e1f957fd456a0dae2a3124dd9a3b689bf7afb7c9303a3e4ba95037fc10063424d9bf9"
        private const val GITHUB_CLI_VERSION = "2.100.0"
        private const val GITHUB_CLI_RELEASE_URL = "https://github.com/cli/cli/releases/download/v2.100.0/gh_2.100.0_linux_arm64.tar.gz"
        private const val GITHUB_CLI_RELEASE_SHA256 = "ea4e7a581a32ccad6cc7923cb1576ac5859ba4b9a16ab22eb8f8a96e78e2e961"
        private const val LEGACY_README = "# Pocket Dev project\n\nThis project is managed locally on Android.\n"
        private const val LEGACY_INDEX = "<!doctype html><title>Pocket Dev</title><h1>Hello from Android</h1>\n"
        private const val ROOTFS_VERSION = "ubuntu-26.04.1-arm64"
        private const val ROOTFS_FILE = "ubuntu-base-26.04-base-arm64.tar.gz"
        private const val ROOTFS_URL = "https://cdimage.ubuntu.com/ubuntu-base/releases/26.04.1/release/$ROOTFS_FILE"
        private const val ROOTFS_SHA256 = "b2b46a37324ea1954e93f293fe6d7c2241daf2fc298c4022e6e4caceeed74cab"
        private const val NODE_VERSION = "v24.19.0"
        private const val LANGUAGE_TOOLS_VERSION = "node-v24.19.0-python3-v1"
        private const val CORE_TOOLS_VERSION = "core-bundle-2026.10.1"
        private const val LEGACY_CORE_TOOLS_VERSION = "core-bundle-2026.09.5"
        private const val SYSTEM_UPGRADE_VERSION = "ubuntu-maintenance-v2"
        private const val MTOP_VERSION = "2procwatch-4"
        private const val ANDROID_TOOLS_VERSION = "sdk36-build-tools35-gradle8.14.3-maven-2026.09"
        private const val ANDROID_ASSET_BASE = "https://appdevforall.org/dev-assets/debug"
        private const val ANDROID_SDK_URL = "$ANDROID_ASSET_BASE/android-sdk-arm64-v8a.zip"
        private const val ANDROID_SDK_SHA256 = "bfe5bc940a7ede14735817a40962256666ce4152b9f3135f34a4ab9bccb87c3f"
        private const val ANDROID_GRADLE_URL = "$ANDROID_ASSET_BASE/gradle-8.14.3-bin.zip"
        private const val ANDROID_GRADLE_SHA256 = "8e228b640319a7c739c0a93d002facdeb08e8f3ba394d57d74ee355a5e93072c"
        private const val ANDROID_MAVEN_URL = "$ANDROID_ASSET_BASE/localMvnRepository.zip"
        private const val ANDROID_MAVEN_SHA256 = "3ba89892b43377d60743568d1b9004f172c2eab75dac059064f82dec497819f9"
        private const val ANDROID_AAPT2_PROPERTY = "android.aapt2FromMavenOverride"
        private const val GRADLE_JVMARGS_PROPERTY = "org.gradle.jvmargs"
        private const val GRADLE_WORKERS_PROPERTY = "org.gradle.workers.max"
        private const val GRADLE_PARALLEL_PROPERTY = "org.gradle.parallel"
        private const val KOTLIN_EXECUTION_PROPERTY = "kotlin.compiler.execution.strategy"
        private const val GRADLE_JAVA_INSTALLATIONS_PROPERTY = "org.gradle.java.installations.paths"
        private const val ANDROID_JDK_GUEST_PATH = "/opt/jdk-17.0.20.1+1"
        private const val ANDROID_COMPILE_SDK_FALLBACK = "android-34"
        private val MANAGED_ANDROID_GRADLE_PROPERTIES = setOf(
            ANDROID_AAPT2_PROPERTY,
            GRADLE_JVMARGS_PROPERTY,
            GRADLE_WORKERS_PROPERTY,
            GRADLE_PARALLEL_PROPERTY,
            KOTLIN_EXECUTION_PROPERTY,
            GRADLE_JAVA_INSTALLATIONS_PROPERTY,
        )
        private const val ANDROID_AAPT2_GUEST_PATH = "/root/android-sdk/build-tools/35.0.0/aapt2"
        private const val ANDROID_AAPT2_HOST_PATH = "root/android-sdk/build-tools/35.0.0/aapt2"
        private val CLAUDE_VERSION_PATTERN = Regex("[0-9]+\\.[0-9]+\\.[0-9]+")
        /** Pinned DeepSeek Harness release installed via npm inside the guest (verified 2026-10-06). */
        const val DSH_VERSION = "0.2.0-rc.2"
        private const val DSH_ANDROID_COMPATIBILITY_VERSION = "copyfile-excl-v1"
        private val CORE_BUNDLE = RuntimeBundle(
            label = "Core",
            fileName = "pocketdev-core-arm64-2026.10.1.tar.zst",
            sha256 = "62fcc178df8846448a648aff2842d48a21b299261ecc79eb6a8149f632c3cb49",
            compressedBytes = 84_766_979L,
        )
        private const val CLAUDE_BUNDLED_VERSION = "2.1.263"
        private const val CLAUDE_GUEST_PATH = "/usr/local/bin/claude"
        /**
         * Root-ul de skill-uri din guest pentru fiecare agent, sau `null` când
         * agentul e servit pe host prin [com.jarves.mh.tools.skill.SkillLoader].
         *
         * Fiecare cale e convenția nativă a agentului, citită din binarul
         * instalat în guest — nu presupusă:
         *  - Claude Code — `.claude/skills`: binarul conține `/.claude/skills/`,
         *    `skillsDirs` și `skillsPaths`;
         *  - OpenCode — `.config/opencode/skills`: `Global.Path.config` + `skill`
         *    sau `skills`, iar `~/.config/opencode` e implicitul, pentru că
         *    aplicația setează `HOME=/root` și nu atinge `XDG_CONFIG_HOME`.
         *    Citește și `.claude/skills`, însă catalogul iese unic pe id, cu
         *    precedență pentru sursa ulterioară (`packages/core/test/config/
         *    skill.test.ts`, cazul `first-source`/`second-source`);
         *  - Antigravity — `.gemini/config/skills`: documentația din binar dă
         *    `~/.gemini/config/skills/<name>/SKILL.md` ca rădăcină globală;
         *  - Hermes — `.hermes/skills`: `get_skills_dir()` = `HERMES_HOME/skills`,
         *    iar aplicația nu setează `HERMES_HOME`, deci cade pe `$HOME/.hermes`.
         *    E root-ul `TIER_LOCAL` din ordinea lui de căutare și e scanat
         *    recursiv, deci ies în catalog și skill-urile plate. Acolo stau deja
         *    12 categorii ale lui (58 de skill-uri) plus un curator care mută
         *    skill-uri între activ/învechit/arhivat; verificarea de existență din
         *    [com.jarves.mh.tools.skill.BundledSkills.ensure] acoperă cazul în care
         *    un skill de-al nostru e mutat de altcineva.
         *
         * DSH nu primește fișiere în guest: canalul lui e plugin-ul `mh-skills`
         * peste [com.jarves.mh.tools.skill.SkillLoader], iar un `.dsh/skills`
         * real ar duplica fiecare skill în catalog.
         */
        internal val AGENT_SKILL_DIRS: Map<AgentKind, String?> = mapOf(
            AgentKind.CLAUDE_CODE to "root/.claude/skills",
            AgentKind.OPENCODE to "root/.config/opencode/skills",
            AgentKind.ANTIGRAVITY to "root/.gemini/config/skills",
            AgentKind.HERMES to "root/.hermes/skills",
            AgentKind.DEEPSEEK_HARNESS to null,
        )
        private val CLAUDE_BUNDLE = RuntimeBundle(
            label = "Claude Code",
            fileName = "pocketdev-claude-arm64-2026.09.1.tar.zst",
            sha256 = "0f68e15630e8c0fc941afe3f61ab5a3eb4407b334018de6dbdabfa5eca627724",
            compressedBytes = 75_289_800L,
        )
        private val PYTHON_BUNDLE = RuntimeBundle(
            label = "Python",
            fileName = "pocketdev-python-arm64-2026.09.2.tar.zst",
            sha256 = "6b3f56f7743fec142bc045db3ea561ee83fe89af87c2799165ef60351164ef85",
            compressedBytes = 55_419_626L,
        )
        private val ANDROID_BUNDLE = RuntimeBundle(
            label = "Android",
            fileName = "pocketdev-android-arm64-2026.09.1.tar.zst",
            sha256 = "01bea058ebcb17416d1eb08c0211b3782da3228eb3c8348eb3719f2d61dd3ec6",
            compressedBytes = 569_652_007L,
        )
        private val DSH_BUNDLE = RuntimeBundle(
            label = "DeepSeek Harness",
            fileName = "pocketdev-dsh-arm64-2026.09.1.tar.zst",
            sha256 = "88e6a23ba74e1cd74a2c923b7e0d6bd78ba4b7e5f8a9b649f12bf4ffe158cce5",
            compressedBytes = 27_752_194L,
        )
        private val AGY_BUNDLE = RuntimeBundle(
            label = "Antigravity CLI",
            fileName = "pocketdev-agy-arm64-2026.09.1.tar.zst",
            sha256 = "a659ab9188956fc4721ca86fb21b5118e0e489f47a5e02ae6b4f2fb423659d78",
            compressedBytes = 41_870_025L,
        )
        private val STUDIO_BUNDLE = RuntimeBundle(
            label = "Ekko Studio",
            fileName = "pocketdev-studio-arm64-$STUDIO_VERSION.tar.zst",
            // sha256 of the artifact published by the studio-bundle workflow on
            // the runtime-studio-0.7.32 release (studio-bundle.sha256).
            sha256 = "525cdb35464da0f7d0a9318f956acf22b149e8df253953301475ee7672f38430",
            compressedBytes = 46_172_395L,
        )
        private const val MAX_TERMINAL_LINE = 500
        private const val MAX_COLLECTED_OUTPUT = 24_000
        private val ANSI_ESCAPE = Regex("\\u001B(?:\\[[0-?]*[ -/]*[@-~]|\\][^\\u0007]*(?:\\u0007|\\u001B\\\\))")
    }
}
