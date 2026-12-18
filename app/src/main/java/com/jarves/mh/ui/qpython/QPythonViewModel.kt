package com.jarves.mh.ui.qpython

import android.app.Application
import android.os.Build
import android.os.Environment
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.jarves.mh.R
import com.jarves.mh.model.DevStack
import com.jarves.mh.qpython.QPythonEnv
import com.jarves.mh.qpython.QPythonHostLayout
import com.jarves.mh.qpython.QPythonInstalledPackage
import com.jarves.mh.qpython.QPythonPaths
import com.jarves.mh.qpython.QPythonPip
import com.jarves.mh.qpython.QPythonScriptEntry
import com.jarves.mh.qpython.QPythonScriptStore
import com.jarves.mh.runtime.NativeSpawnProcess
import com.jarves.mh.runtime.RuntimeInstaller
import com.jarves.mh.storage.DeviceFsFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile

enum class QPythonTab { CONSOLE, SCRIPTS, PACKAGES }

enum class QPythonScriptRoot(val dirName: String) {
    SCRIPTS("scripts3"),
    PROJECTS("projects3"),
}

data class QPythonUiState(
    val tab: QPythonTab = QPythonTab.CONSOLE,
    val layoutReady: Boolean = false,
    val storageAvailable: Boolean = true,
    val scriptsRoot: QPythonScriptRoot = QPythonScriptRoot.SCRIPTS,
    val currentDir: String = "scripts3",
    val entries: List<QPythonScriptEntry> = emptyList(),
    val openScriptPath: String? = null,
    val editorText: String = "",
    val editorChunks: List<String> = emptyList(),
    val editorChunkIndex: Int = 0,
    val editorDirty: Boolean = false,
    val pythonVersion: String? = null,
    val pipVersion: String? = null,
    val packages: List<QPythonInstalledPackage> = emptyList(),
    val packagesLoading: Boolean = false,
    val pipRequirement: String = "",
    val pipRunning: Boolean = false,
    val pipOutput: String = "",
    val pipExitCode: Int? = null,
    val message: String? = null,
)

private data class QPythonExecResult(
    val exitCode: Int,
    val output: String,
)

class QPythonViewModel(application: Application) : AndroidViewModel(application) {
    private val app: Application = application
    private val installer = RuntimeInstaller(application)
    val hostLayout: QPythonHostLayout = QPythonPaths.hostLayout(Environment.getExternalStorageDirectory())
    private val store = QPythonScriptStore(hostLayout)

    private val _state = MutableStateFlow(QPythonUiState())
    val state: StateFlow<QPythonUiState> = _state.asStateFlow()

    private fun msg(id: Int): String = app.getString(id)

    private fun msg(id: Int, arg: String): String = app.getString(id, arg)

    fun ensureReady() {
        viewModelScope.launch(Dispatchers.IO) {
            val allFilesGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
                DeviceFsFactory(app).isAllFilesGranted()
            if (!allFilesGranted) {
                _state.update {
                    it.copy(
                        layoutReady = true,
                        storageAvailable = false,
                        message = msg(R.string.qpy_error_storage),
                    )
                }
                return@launch
            }
            if (!store.ensureLayout()) {
                _state.update {
                    it.copy(
                        layoutReady = true,
                        storageAvailable = false,
                        message = msg(R.string.qpy_error_storage),
                    )
                }
                return@launch
            }
            _state.update { it.copy(layoutReady = true, storageAvailable = true) }
            refreshScriptsInternal()
            if (installer.isStackInstalled(DevStack.PYTHON)) {
                refreshVersionsInternal()
                refreshPackagesInternal()
            } else {
                _state.update { it.copy(message = msg(R.string.qpy_error_runtime)) }
            }
        }
    }

    fun selectTab(tab: QPythonTab) {
        _state.update { it.copy(tab = tab) }
    }

    fun consumeMessage() {
        _state.update { it.copy(message = null) }
    }

    fun selectScriptRoot(root: QPythonScriptRoot) {
        _state.update { it.copy(scriptsRoot = root, currentDir = root.dirName) }
        refreshScripts()
    }

    fun openDirectory(relativePath: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val current = _state.value.currentDir
            val dir = QPythonPaths.hostFile(hostLayout.root, relativePath)
            if (dir == null || !dir.isDirectory) return@launch
            if (relativePath != current && !relativePath.startsWith("$current/")) return@launch
            _state.update { it.copy(currentDir = relativePath) }
            refreshScriptsInternal()
        }
    }

    fun goUpDirectory() {
        val current = _state.value.currentDir
        val rootDir = _state.value.scriptsRoot.dirName
        if (current == rootDir) return
        val parent = QPythonPaths.parentRelative(current)
        val target = if (parent == rootDir || parent.startsWith("$rootDir/")) parent else rootDir
        _state.update { it.copy(currentDir = target) }
        refreshScripts()
    }

    fun refreshScripts() {
        viewModelScope.launch(Dispatchers.IO) { refreshScriptsInternal() }
    }

    private fun refreshScriptsInternal() {
        val dir = _state.value.currentDir
        val entries = store.list(dir)
        _state.update { it.copy(entries = entries) }
    }

    fun openScript(relativePath: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val hostFile = QPythonPaths.hostFile(hostLayout.root, relativePath)
            if (hostFile != null && hostFile.isFile && hostFile.length() > QPythonPaths.MAX_SCRIPT_BYTES) {
                _state.update { it.copy(message = msg(R.string.qpy_error_script_size)) }
                return@launch
            }
            store.read(relativePath).fold(
                onSuccess = { text ->
                    val chunks = QPythonPaths.splitEditorChunks(text)
                    _state.update {
                        it.copy(
                            openScriptPath = relativePath,
                            editorText = chunks.first(),
                            editorChunks = chunks,
                            editorChunkIndex = 0,
                            editorDirty = false,
                        )
                    }
                },
                onFailure = { error ->
                    _state.update {
                        it.copy(message = msg(R.string.qpy_error_read, error.message ?: relativePath))
                    }
                },
            )
        }
    }

    fun updateEditor(text: String) {
        if (!QPythonPaths.isEditableScriptText(text)) {
            _state.update { it.copy(message = msg(R.string.qpy_error_script_size)) }
            return
        }
        _state.update { current ->
            if (current.openScriptPath == null) return@update current
            val chunks = if (current.editorChunks.isEmpty()) {
                listOf(text)
            } else {
                current.editorChunks.toMutableList().also { list ->
                    val index = current.editorChunkIndex.coerceIn(0, list.lastIndex)
                    list[index] = text
                }
            }
            current.copy(editorText = text, editorChunks = chunks, editorDirty = true)
        }
    }

    fun showEditorChunk(index: Int) {
        _state.update { current ->
            if (current.editorChunks.isEmpty()) return@update current
            val target = index.coerceIn(0, current.editorChunks.lastIndex)
            current.copy(
                editorChunkIndex = target,
                editorText = current.editorChunks[target],
            )
        }
    }

    fun closeEditor() {
        _state.update {
            it.copy(
                openScriptPath = null,
                editorText = "",
                editorChunks = emptyList(),
                editorChunkIndex = 0,
                editorDirty = false,
            )
        }
    }

    fun saveScript() {
        val snapshot = _state.value
        val path = snapshot.openScriptPath ?: return
        val content = editorContent(snapshot)
        viewModelScope.launch(Dispatchers.IO) {
            saveScriptInternal(path, content)
        }
    }

    private fun editorContent(state: QPythonUiState): String =
        if (state.editorChunks.isEmpty()) {
            state.editorText
        } else {
            state.editorChunks.joinToString("")
        }

    private fun saveScriptInternal(path: String, text: String): Boolean =
        store.write(path, text).fold(
            onSuccess = {
                _state.update { current ->
                    val stillCurrent = current.openScriptPath == path && editorContent(current) == text
                    current.copy(
                        editorDirty = if (stillCurrent) false else current.editorDirty,
                        message = msg(R.string.qpy_script_saved),
                    )
                }
                true
            },
            onFailure = { error ->
                _state.update { it.copy(message = msg(R.string.qpy_error_write, error.message ?: path)) }
                false
            },
        )

    fun newScript(name: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val currentDir = _state.value.currentDir
            store.create(currentDir, name).fold(
                onSuccess = { relativePath ->
                    _state.update {
                        it.copy(
                            openScriptPath = relativePath,
                            editorText = "",
                            editorChunks = listOf(""),
                            editorChunkIndex = 0,
                            editorDirty = false,
                            message = null,
                        )
                    }
                    refreshScriptsInternal()
                },
                onFailure = {
                    _state.update { it.copy(message = msg(R.string.qpy_error_script_name)) }
                },
            )
        }
    }

    fun deleteScript(relativePath: String) {
        viewModelScope.launch(Dispatchers.IO) {
            store.delete(relativePath).fold(
                onSuccess = {
                    _state.update { current ->
                        if (current.openScriptPath == relativePath) {
                            current.copy(
                                openScriptPath = null,
                                editorText = "",
                                editorChunks = emptyList(),
                                editorChunkIndex = 0,
                                editorDirty = false,
                            )
                        } else {
                            current
                        }
                    }
                    refreshScriptsInternal()
                },
                onFailure = { error ->
                    _state.update { it.copy(message = msg(R.string.qpy_error_write, error.message ?: relativePath)) }
                },
            )
        }
    }

    fun renameScript(relativePath: String, newName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            store.rename(relativePath, newName).fold(
                onSuccess = { newRelativePath ->
                    _state.update { current ->
                        val withRenamedOpen = if (current.openScriptPath == relativePath) {
                            current.copy(openScriptPath = newRelativePath)
                        } else {
                            current
                        }
                        withRenamedOpen.copy(message = null)
                    }
                    refreshScriptsInternal()
                },
                onFailure = {
                    _state.update { it.copy(message = msg(R.string.qpy_error_script_name)) }
                },
            )
        }
    }

    fun runScript(relativePath: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val snapshot = _state.value
            if (snapshot.openScriptPath == relativePath && snapshot.editorDirty) {
                if (!saveScriptInternal(relativePath, editorContent(snapshot))) return@launch
            }
            val hostFile = QPythonPaths.hostFile(hostLayout.root, relativePath)
            if (hostFile == null || !hostFile.isFile || !relativePath.endsWith(".py")) {
                _state.update { it.copy(message = msg(R.string.qpy_error_process, relativePath)) }
                return@launch
            }
            val started = withContext(Dispatchers.Main) {
                startQPythonScriptSession(installer, app, hostLayout, hostFile)
            }
            if (started) {
                _state.update { it.copy(tab = QPythonTab.CONSOLE, message = null) }
            } else {
                _state.update { it.copy(message = msg(R.string.qpy_error_process, hostFile.name)) }
            }
        }
    }

    fun onPipRequirementChange(value: String) {
        _state.update { it.copy(pipRequirement = value) }
    }

    fun installRequirement() {
        if (_state.value.pipRunning) return
        val requirement = _state.value.pipRequirement.trim()
        if (!QPythonPip.isValidRequirement(requirement)) {
            _state.update { it.copy(message = msg(R.string.qpy_error_requirement)) }
            return
        }
        startPipCommand(QPythonPip.installCommand(requirement), refreshVersions = true)
    }

    fun uninstallPackage(name: String) {
        if (_state.value.pipRunning) return
        if (!QPythonPip.isValidPackageName(name)) {
            _state.update { it.copy(message = msg(R.string.qpy_error_uninstall_system)) }
            return
        }
        _state.update { it.copy(pipRunning = true, pipExitCode = null) }
        viewModelScope.launch(Dispatchers.IO) {
            val userPackages = try {
                val user = runGuest(QPythonPip.listUserCommand())
                if (user.exitCode == 0) {
                    QPythonPip.parsePackageList(user.output.trim()).getOrNull()
                } else {
                    null
                }
            } catch (_: Throwable) {
                null
            }
            if (userPackages == null || !QPythonPip.isUserPackage(name, userPackages)) {
                _state.update {
                    it.copy(
                        pipRunning = false,
                        message = msg(R.string.qpy_error_uninstall_system),
                    )
                }
                return@launch
            }
            executePipCommand(QPythonPip.uninstallCommand(name), refreshVersions = false)
        }
    }

    fun upgradePip() {
        if (_state.value.pipRunning) return
        startPipCommand(QPythonPip.upgradePipCommand(), refreshVersions = true)
    }

    private fun startPipCommand(command: List<String>, refreshVersions: Boolean) {
        if (_state.value.pipRunning) return
        _state.update { it.copy(pipRunning = true, pipExitCode = null) }
        viewModelScope.launch(Dispatchers.IO) {
            executePipCommand(command, refreshVersions)
        }
    }

    private suspend fun executePipCommand(command: List<String>, refreshVersions: Boolean) {
        try {
            val result = runGuest(
                command = command,
                outputHeader = "$ ${command.joinToString(" ")}\n",
            )
            refreshPackagesInternal()
            if (refreshVersions) refreshVersionsInternal()
            _state.update {
                it.copy(
                    pipRunning = false,
                    pipExitCode = result.exitCode,
                    message = if (result.exitCode == 0) {
                        msg(R.string.qpy_pip_done)
                    } else {
                        msg(
                            R.string.qpy_error_process,
                            lastNonBlankLine(result.output) ?: command.joinToString(" "),
                        )
                    },
                )
            }
        } catch (t: Throwable) {
            _state.update {
                it.copy(
                    pipRunning = false,
                    pipExitCode = -1,
                    message = msg(R.string.qpy_error_process, t.message ?: command.joinToString(" ")),
                )
            }
        }
    }

    fun refreshPackages() {
        if (_state.value.packagesLoading) return
        viewModelScope.launch(Dispatchers.IO) { refreshPackagesInternal() }
    }

    fun refreshVersions() {
        viewModelScope.launch(Dispatchers.IO) { refreshVersionsInternal() }
    }

    private suspend fun refreshVersionsInternal() {
        try {
            val python = runGuest(listOf("python3", "--version"))
            val pip = runGuest(listOf("python3", "-m", "pip", "--version"))
            val pythonLine = if (python.exitCode == 0) {
                firstNonBlankLine(python.output)?.let { versionToken(it, "Python") }
            } else {
                null
            }
            val pipLine = if (pip.exitCode == 0) {
                firstNonBlankLine(pip.output)?.let { versionToken(it, "pip") }
            } else {
                null
            }
            if (pythonLine == null && pipLine == null) {
                _state.update { it.copy(message = msg(R.string.qpy_error_versions)) }
                return
            }
            _state.update {
                it.copy(
                    pythonVersion = pythonLine ?: it.pythonVersion,
                    pipVersion = pipLine ?: it.pipVersion,
                )
            }
        } catch (t: Throwable) {
            _state.update { it.copy(message = msg(R.string.qpy_error_versions)) }
        }
    }

    private suspend fun refreshPackagesInternal() {
        _state.update { it.copy(packagesLoading = true) }
        try {
            val all = runGuest(
                QPythonPip.listAllCommand(),
                environment = QPythonEnv.listEnvAdditions(),
            )
            val user = runGuest(QPythonPip.listUserCommand())
            check(all.exitCode == 0 && user.exitCode == 0) { "pip list failed" }
            val allPackages = QPythonPip.parsePackageList(all.output.trim()).getOrThrow()
            val userPackages = QPythonPip.parsePackageList(user.output.trim()).getOrThrow()
            val merged = QPythonPip.mergePackages(allPackages, userPackages)
            _state.update { it.copy(packages = merged, packagesLoading = false) }
        } catch (t: Throwable) {
            _state.update {
                it.copy(packagesLoading = false, message = msg(R.string.qpy_error_packages))
            }
        }
    }

    private suspend fun runGuest(
        command: List<String>,
        outputHeader: String? = null,
        environment: Map<String, String> = QPythonEnv.envAdditions(),
    ): QPythonExecResult = withContext(Dispatchers.IO) {
        val installed = installer.installedRuntime()
        val workspace = File(app.filesDir, "workspace/qpython").apply { mkdirs() }
        val running = installer.process(
            proot = installed.proot,
            rootfs = installed.rootfs,
            workspace = workspace,
            environment = environment,
            guestCommand = command,
            guestCwd = QPythonPaths.GUEST_SCRIPTS_DIR,
            extraBinds = QPythonPaths.bindMounts(hostLayout),
            prependPath = QPythonEnv.pathPrefix(),
        )
        if (outputHeader != null) {
            _state.update { it.copy(pipOutput = outputHeader) }
        }
        val outputFile = (running as? NativeSpawnProcess)?.outputFile
        val collected = StringBuilder()
        var offset = 0L
        val deadline = System.nanoTime() + 10L * 60L * 1_000_000_000L
        var timedOut = false
        try {
            while (true) {
                if (System.nanoTime() > deadline) {
                    timedOut = true
                    running.destroyForcibly()
                    break
                }
                var readAny = false
                if (outputFile != null && outputFile.length() > offset) {
                    val available = (outputFile.length() - offset).coerceAtMost(64L * 1024L).toInt()
                    if (available > 0) {
                        val bytes = ByteArray(available)
                        RandomAccessFile(outputFile, "r").use { raf ->
                            raf.seek(offset)
                            raf.readFully(bytes)
                        }
                        offset += available
                        val chunk = String(bytes, Charsets.UTF_8)
                        collected.append(chunk)
                        if (outputHeader != null) {
                            _state.update { it.copy(pipOutput = it.pipOutput + chunk) }
                        }
                        readAny = true
                    }
                }
                if (!running.isAlive) {
                    if (!readAny) break
                } else if (!readAny) {
                    delay(60)
                }
            }
            val exitCode = if (timedOut) -1 else running.waitFor()
            QPythonExecResult(exitCode, collected.toString())
        } finally {
            if (running.isAlive) running.destroyForcibly()
        }
    }

    private fun firstNonBlankLine(text: String): String? =
        text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }

    private fun versionToken(line: String, label: String): String {
        val match = Regex("^${Regex.escape(label)}\\s+(\\S+)", RegexOption.IGNORE_CASE).find(line)
        return match?.groupValues?.get(1) ?: line
    }

    private fun lastNonBlankLine(text: String): String? =
        text.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() }
}
