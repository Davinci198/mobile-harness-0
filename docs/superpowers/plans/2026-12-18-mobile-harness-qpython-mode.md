# Mobile Harness Python Mode (QPython-like) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add a QPython-like Python mode (persistent console, script browser/editor/runner over `/sdcard/qpython`, pip package manager) to Mobile Harness using its existing arm64 proot Python stack.

**Architecture:** A new Home tool (`HomeTool.PYTHON`) opens a Compose surface (`QPythonScreen`) with Console / Scripts / Packages tabs. Pure logic (paths, env, pip parsing, script store, PTY specs) lives in testable Kotlin files; PTY sessions reuse the existing terminal view and registry through a parameterized `PtySessionSpec`; proot invocation comes from a shared `RuntimeInstaller.buildProotLaunch(...)` helper; a dedicated activity-scoped `QPythonViewModel` owns mode state and runs pip/version commands through `RuntimeInstaller.process(...)`.

**Tech Stack:** Kotlin, Jetpack Compose + Material3, AndroidX Lifecycle/ViewModel, existing Termux terminal emulator, existing Ubuntu 26.04 arm64 proot runtime (`RuntimeInstaller`), JUnit 4.

**Spec:** `docs/superpowers/specs/2026-12-18-mobile-harness-qpython-mode-design.md`

## Global Constraints

- Repo: `/data/data/com.termux/files/home/dev/Mobile-Harness`; package `com.jarves.mh`; `minSdk = 28`, `compileSdk = 36`; existing app versionName stays untouched unless CI needs it.
- Do NOT run Gradle locally on the phone (Termux/aapt2 policy). Verification is through GitHub Actions `dany-debug-apk.yml` on a pushed branch (`feat/qpython-mode`): it runs `:app:testOnlineDebugUnitTest :app:testOfflineDebugUnitTest` and uploads artifact `mh-dany-debug`. Use `gh run list --workflow dany-debug-apk.yml --branch feat/qpython-mode --limit 1`, `gh run watch <id> --exit-status`, and `gh run view <id> --log-failed` to inspect failures.
- Do not commit or modify untracked `workspace-reorg-ideas.html`.
- No new third-party dependencies. No new locale folders. Every new string goes into both `app/src/main/res/values/strings.xml` and `app/src/main/res/values-ro/strings.xml`; no East-Asian characters in any string resource (`I18nGuardTest` enforces this).
- PYTHON stack env for Python mode: `PYTHONUNBUFFERED=1`, `PIP_USER=1`, `PIP_BREAK_SYSTEM_PACKAGES=1`, `PYTHONUSERBASE=/root/.local`, PATH prefix `/root/.local/bin`. Never install packages outside `/root/.local` for Python mode.
- Existing Projects, Agent, Files, workspace terminal, and global Quick Terminal behavior must remain unchanged (bash login default, numeric chips, bash quick-command row).
- `RuntimeInstaller` remains the only owner of proot argv/env/rootfs setup. New binds are only host `<externalStorage>/qpython` → guest `/qpython` and `/sdcard/qpython`.
- Never run `adb reboot`, never stop the adb server on port 5040, and leave no background adb/logcat/forward processes after device verification. Use `adb install -r` on `emulator-5554` only with the CI-built APK.
- Task commits: commit only the files listed for that task; never `git add -A`.

## Review Focus

1. **Path escape** — scripts/names containing `..`, `/`, `\`, NUL, control chars, absolute paths, or symlinks pointing outside `/sdcard/qpython` must be rejected and never read/write/delete outside the root; expected: clean error message, no filesystem change outside root. Pinned by `QPythonPathsTest` / `QPythonScriptStoreTest`.
2. **Missing All-files access or uncreatable storage root** — expected: Python surface shows the All-files-access card, no crash and no silent fallback to app-private storage; `ensureHostLayout` returns false. Pinned by `QPythonPathsTest.ensureLayout...` and Task 8 device check.
3. **Hostile package requirement / name** — option flags (`-e .`, `--upgrade`), whitespace, newlines, shell metacharacters, and non-user-site uninstall targets must be rejected before any process starts, and valid specs are passed as one argv element without a shell. Pinned by `QPythonPipTest`.
4. **Pip failure/hang leaves UI stuck** — a failing pip command (bad package name, no network) must finish with non-zero exit, show verbatim output, refresh nothing broken, clear `pipRunning`, and keep existing packages; test with a nonexistent package in Task 8 plus malformed-JSON handling in `QPythonPipTest`.
5. **Workspace terminal regression** — the default PTY spec must stay `bash --login`, cwd `/workspace/<slug>`, no extra binds/env, title `null` (numeric chips), and quick commands unchanged; pinned by `PtySessionSpecTest` and a Task 8 device regression check.

---

### Task 1: Pure QPython helpers (paths, env, pip)

**Files:**
- Create: `app/src/main/java/com/jarves/mh/qpython/QPythonPaths.kt`
- Create: `app/src/main/java/com/jarves/mh/qpython/QPythonEnv.kt`
- Create: `app/src/main/java/com/jarves/mh/qpython/QPythonPip.kt`
- Test: `app/src/test/java/com/jarves/mh/qpython/QPythonPathsTest.kt`
- Test: `app/src/test/java/com/jarves/mh/qpython/QPythonEnvTest.kt`
- Test: `app/src/test/java/com/jarves/mh/qpython/QPythonPipTest.kt`

**Interfaces:**
- Produces:
  - `data class QPythonHostLayout(val root: File, val scripts: File, val projects: File)`
  - `data class QPythonScriptEntry(val relativePath: String, val name: String, val isDirectory: Boolean)`
  - `object QPythonPaths` with:
    - constants `GUEST_ROOT="/qpython"`, `GUEST_SDCARD_ROOT="/sdcard/qpython"`, `GUEST_SCRIPTS_DIR="/qpython/scripts3"`, `GUEST_PROJECTS_DIR="/qpython/projects3"`, `SCRIPTS_DIR_NAME="scripts3"`, `PROJECTS_DIR_NAME="projects3"`, `MAX_SCRIPT_BYTES=1_048_576`
    - `fun hostLayout(externalStorageRoot: File): QPythonHostLayout`
    - `fun ensureHostLayout(layout: QPythonHostLayout): Boolean`
    - `fun bindMounts(layout: QPythonHostLayout): List<Pair<String, String>>` (host root absolute path → `/qpython`, same host path → `/sdcard/qpython`)
    - `fun ensureGuestMountPoints(rootfs: File): Boolean` (creates `rootfs/qpython`, `rootfs/sdcard/qpython`)
    - `fun relativePath(root: File, file: File): String?` (canonical containment; `/` separators)
    - `fun hostFile(root: File, relativePath: String): File?` (reject blank/absolute/`..`/backslash; canonical containment)
    - `fun guestPathForHost(layout: QPythonHostLayout, hostFile: File): String?`
    - `fun guestScriptCwd(guestScriptPath: String): String`
    - `fun scriptCommand(guestScriptPath: String): List<String>` (`["python3","-u",path]`)
    - `fun replCommand(): List<String>` (`["python3","-i"]`)
    - `fun normalizeScriptName(input: String): String?` (trim; reject empty/`.`/`..`/separators/NUL/control/len>255; append `.py` if missing)
    - `fun relativeChild(dirRelative: String, name: String): String?` (reject separators/`..`/blank; join with `/`)
    - `fun parentRelative(relativePath: String): String` (`""` at top)
    - `fun listDirectory(layout: QPythonHostLayout, dirRelativePath: String): List<QPythonScriptEntry>` (dirs + `.py` files only, skip hidden names and `__pycache__`, sorted dirs first then case-insensitive name; each entry `relativePath` is full relative to `layout.root`)
    - `fun nextConsoleTitle(existingTitles: List<String>): String` (`Console`, then smallest free `Console N`, N≥2)
    - `fun uniqueTitle(base: String, existingTitles: List<String>): String` (`base`, then `base 2`, `base 3`, ...)
  - `object QPythonEnv`:
    - `const val USER_BASE = "/root/.local"`, `const val USER_BIN = "/root/.local/bin"`
    - `fun envAdditions(): Map<String, String>` = `PYTHONUNBUFFERED=1`, `PIP_USER=1`, `PIP_BREAK_SYSTEM_PACKAGES=1`, `PYTHONUSERBASE=/root/.local`
    - `fun pathPrefix(): List<String>` = `listOf("/root/.local/bin")`
  - `data class QPythonPackage(val name: String, val version: String)`
  - `data class QPythonInstalledPackage(val name: String, val version: String, val userInstalled: Boolean)`
  - `object QPythonPip` with:
    - `fun isValidRequirement(spec: String): Boolean` (trimmed non-empty; first char alphanumeric; chars `[A-Za-z0-9._+\[\],<>=!~*-]` only; no whitespace/semicolon/slash; no leading `-`)
    - `fun isValidPackageName(name: String): Boolean` (`^[A-Za-z0-9][A-Za-z0-9._-]*$`)
    - `fun installCommand(requirement: String): List<String>` = `python3 -m pip install --upgrade <trimmed>`
    - `fun uninstallCommand(name: String): List<String>` = `python3 -m pip uninstall -y <name>`
    - `fun upgradePipCommand(): List<String>` = `python3 -m pip install --upgrade pip`
    - `fun listAllCommand(): List<String>` = `python3 -m pip list --format=json`
    - `fun listUserCommand(): List<String>` = `python3 -m pip list --user --format=json`
    - `fun parsePackageList(json: String): Result<List<QPythonPackage>>`
    - `fun mergePackages(all: List<QPythonPackage>, user: List<QPythonPackage>): List<QPythonInstalledPackage>` (case-insensitive normalized name `lowercase().replace('_','-')`; union; sorted by name lowercase; user flag true for user list entries)
    - `fun isUninstallAllowed(name: String, packages: List<QPythonInstalledPackage>): Boolean` (case-insensitive match with `userInstalled == true`)

- [ ] **Step 1: Write the failing tests**

In `QPythonPathsTest.kt` cover with JUnit `@Test` functions:
- `hostLayout maps scripts and projects under qpython` — temp root `/tmp/x` → root `x/qpython`, scripts `x/qpython/scripts3`, projects `x/qpython/projects3`.
- `bindMounts exposes host root at both guest paths` — `listOf(layout.root.absolutePath to "/qpython", layout.root.absolutePath to "/sdcard/qpython")`.
- `guest paths map and reject outside files` — `guestPathForHost(layout, File(layout.scripts,"a.py")) == "/qpython/scripts3/a.py"`; outside file returns null; `relativePath` returns null for sibling root.
- `hostFile rejects traversal and prefix tricks` — `hostFile(layout.root,"scripts3/a.py")` resolves inside; `"../x"`, `"/etc/passwd"`, `"scripts3/../../x"`, `"scripts3\\a.py"` return null.
- `normalizeScriptName appends py and rejects bad names` — `" hello "` → `"hello.py"`; `"a.py"` → `"a.py"`; `""`, `"."`, `".."`, `"a/b"`, `"a\\b"`, `"a\u0000b"`, `"x".repeat(256)` → null.
- `listDirectory filters sorts and skips pycache` — build temp scripts3 with `b.py`, `a.py`, `sub/` dir, `notes.txt`, `__pycache__/`, `.hidden.py`; result `[sub(dir), a.py, b.py]` with relative paths `"scripts3/sub"`, `"scripts3/a.py"`, `"scripts3/b.py"`.
- `nextConsoleTitle and uniqueTitle number duplicates` — empty → `"Console"`; `["Console"]` → `"Console 2"`; `["Console","Console 2"]` → `"Console 3"`; `uniqueTitle("a.py", ["a.py"]) == "a.py 2"`.
- `ensureHostLayout creates directories and fails when root is a file` — temp dir succeeds; create temp file `parent/qpython` then `ensureHostLayout` returns false.
- `guest script cwd and commands` — `guestScriptCwd("/qpython/scripts3/x.py")=="/qpython/scripts3"`, `scriptCommand(...)==["python3","-u","/qpython/scripts3/x.py"]`, `replCommand()==["python3","-i"]`.

In `QPythonEnvTest.kt`:
- `envAdditions exposes pip user settings` — exact 4-entry map.
- `pathPrefix prepends user bin` — `listOf("/root/.local/bin")`.

In `QPythonPipTest.kt`:
- valid requirements: `requests`, `numpy==2.1.*`, `uvicorn[standard]>=0.30`, `requests>=2,<3`; invalid: `""`, `" requests"`? — trimmed valid only if no inner whitespace; use invalid `"` `"foo bar"`, `"-e ."`, `"--upgrade"`, `"foo\nbar"`, `"foo; rm"`, `"foo/bar"`, `"@url"`.
- uninstall names valid: `six`, `typing_extensions`, `pip`; invalid: `-x`, `a b`, `../x`, empty.
- command builders exact lists (see Interfaces).
- `parsePackageList parses valid json and fails malformed` — `[{"name":"six","version":"1.16.0"},{"name":"pip","version":"24.0"}]` → `[six 1.16.0, pip 24.0]`; `"not json"` and `"{}"` are failures.
- `mergePackages marks user site packages and sorts` — all `[pip, six]`, user `[six]` → `[pip(system false), six(user true)]`; case/underscore normalization test `typing_extensions` vs `typing-extensions`.
- `isUninstallAllowed only accepts user packages` — six true; pip false; unknown false.

- [ ] **Step 2: Run tests in CI and verify they fail**

Commit the tests, push branch `feat/qpython-mode`, watch `dany-debug-apk.yml`; expected: compile failure / unresolved references for `QPythonPaths`, `QPythonEnv`, `QPythonPip`.

- [ ] **Step 3: Implement the three pure files**

Create `QPythonPaths.kt`, `QPythonEnv.kt`, `QPythonPip.kt` exactly with the Interfaces signatures. Use `File.canonicalFile` containment checks with trailing separator safety; `parsePackageList` uses `org.json.JSONArray` (already a dependency/test lib) and `runCatching` returning `Result.failure` on malformed input.

- [ ] **Step 4: Run tests in CI and verify they pass**

Commit implementation; push; CI must show the new tests passing.

- [ ] **Step 5: Commit**

`git add app/src/main/java/com/jarves/mh/qpython/QPythonPaths.kt app/src/main/java/com/jarves/mh/qpython/QPythonEnv.kt app/src/main/java/com/jarves/mh/qpython/QPythonPip.kt app/src/test/java/com/jarves/mh/qpython/ && git commit -m "feat(qpython): add pure path, env, and pip helpers"`

---

### Task 2: Shared proot launch builder

**Files:**
- Create: `app/src/main/java/com/jarves/mh/runtime/ProotLaunch.kt`
- Modify: `app/src/main/java/com/jarves/mh/runtime/RuntimeInstaller.kt`
- Test: `app/src/test/java/com/jarves/mh/runtime/ProotLaunchTest.kt`

**Interfaces:**
- Produces (internal, `com.jarves.mh.runtime`):
  - `data class ProotLaunch(val argv: List<String>, val environment: Map<String, String>)`
  - `fun buildProotArgv(prootPath: String, rootfs: File, workspace: File, bridgeDir: File, guestWorkspacePath: String, guestCwd: String, guestCommand: List<String>, extraBinds: List<Pair<String, String>> = emptyList(), emulateHardLinks: Boolean = true): List<String>`
  - `fun mergeProotEnvironment(base: Map<String, String>, extra: Map<String, String>, prependPath: List<String> = emptyList()): Map<String, String>`
  - `RuntimeInstaller.buildProotLaunch(proot: File, rootfs: File, workspace: File, guestCommand: List<String>, guestWorkspacePath: String = "/workspace", guestCwd: String = guestWorkspacePath, extraBinds: List<Pair<String, String>> = emptyList(), environment: Map<String, String> = emptyMap(), prependPath: List<String> = emptyList(), emulateHardLinks: Boolean = true): ProotLaunch`
  - `RuntimeInstaller.process(...)` keeps its existing parameters and adds optional trailing: `guestCwd: String = guestWorkspacePath`, `extraBinds: List<Pair<String, String>> = emptyList()`, `prependPath: List<String> = emptyList()`. (`environment` already exists.)
- Behavior:
  - `buildProotArgv` reproduces the current `RuntimeInstaller.process` argv exactly: `prootPath`, optional `--link2symlink`, `-0 -r rootfs`, `-b /dev`, `-b /proc`, `-b /sys`, existing `/system /apex /vendor /product` host paths if present (mkdir target under rootfs), `-b workspace:guestWorkspacePath`, `-b bridgeDir:/pocket-bridge`, then each extra bind as `-b host:guest`, then `-w guestCwd`, then `guestCommand`.
  - Validate every extra bind guest path and `guestCwd`: absolute, no `..` segment; throw `IllegalArgumentException` otherwise. `guestWorkspacePath` keeps existing validation (`/workspace` or `/workspace/<slug>` regex).
  - `buildProotLaunch` creates `workspace`, `bridgeDir` (`context.filesDir/runtime-bridge`), and bind-target guest dirs under rootfs; validates `/workspace` guest path; builds the same base env as current `process` (`HOME`, Android/Gradle vars when Android tools ready, `PATH`, `LANG`, `TERM`, `LD_LIBRARY_PATH`, `PROOT_NO_SECCOMP`, `PROOT_TMP_DIR`, `PROOT_LOADER`, `GLIBC_TUNABLES`), then merges `environment` and prepends `prependPath` via `mergeProotEnvironment`; returns argv+env.
  - `process(...)` delegates argv/env construction to `buildProotLaunch`, preserving existing side effects (`ensureRootfsCompatibilityLinks`, `writeAndroidGradleConfiguration`, `ensureMtop`, `ensureWorkspaceTrust`) and keeping `NativeSpawnProcess.start(..., cwd = context.filesDir.absolutePath, ...)` behavior.
  - `processForProject` unchanged.

- [ ] **Step 1: Write failing `ProotLaunchTest.kt`**

Assertions:
- `buildProotArgv includes workspace, extra binds, workdir, and command` — temp rootfs/workspace/bridge; call with extra `hostQpython to "/qpython"`, `hostQpython to "/sdcard/qpython"`, guestCwd `"/qpython/scripts3"`, command `["python3","-i"]`; assert first element `prootPath`, contains sequence `"-r", rootfs.absolutePath`, contains `"-b", "${workspace.absolutePath}:/workspace"`, both extra bind pairs, `"-w", "/qpython/scripts3"`, and ends with `["python3","-i"]`.
- `buildProotArgv rejects bad bind targets and workdirs` — relative bind guest `"qpython"`, `"/qpython/../etc"`, guestCwd `"/qpython/../"` each throw `IllegalArgumentException`.
- `mergeProotEnvironment prepends path and applies overrides` — base `PATH=/usr/bin:/bin`, `HOME=/root`; extra `PIP_USER=1`, `PATH` absent → PATH `/root/.local/bin:/usr/bin:/bin`, `PIP_USER=1`. With no prepend, PATH unchanged. If extra has `PATH=/custom`, prepend yields `/root/.local/bin:/custom`.

- [ ] **Step 2: Push tests and verify CI fails**

Expected: unresolved `buildProotArgv` / `mergeProotEnvironment` / `ProotLaunch`.

- [ ] **Step 3: Implement `ProotLaunch.kt` and refactor `RuntimeInstaller.kt`**

Keep all existing call sites compiling (new params defaulted). Do not change `processForProject` behavior.

- [ ] **Step 4: Push implementation and verify CI passes** (all existing tests + new `ProotLaunchTest`).

- [ ] **Step 5: Commit**

`git add app/src/main/java/com/jarves/mh/runtime/ProotLaunch.kt app/src/main/java/com/jarves/mh/runtime/RuntimeInstaller.kt app/src/test/java/com/jarves/mh/runtime/ProotLaunchTest.kt && git commit -m "refactor(runtime): share proot launch argv/env builder"`

---

### Task 3: Parameterized PTY session specs + QPython PTY specs

**Files:**
- Create: `app/src/main/java/com/jarves/mh/ui/PtySessionSpec.kt`
- Create: `app/src/main/java/com/jarves/mh/qpython/QPythonPtySpecs.kt`
- Create: `app/src/main/java/com/jarves/mh/ui/qpython/QPythonPty.kt`
- Modify: `app/src/main/java/com/jarves/mh/ui/PtyTerminalScreen.kt`
- Test: `app/src/test/java/com/jarves/mh/ui/PtySessionSpecTest.kt`
- Test: `app/src/test/java/com/jarves/mh/qpython/QPythonPtySpecsTest.kt`

**Interfaces:**
- `PtySessionSpec.kt` (pure Kotlin):
  - `data class PtySessionSpec(val slug: String, val projectId: String? = null, val title: String? = null, val guestCommand: List<String> = listOf("/bin/bash", "--login"), val guestCwd: String = "/workspace/$slug", val extraBinds: List<Pair<String, String>> = emptyList(), val extraEnv: Map<String, String> = emptyMap(), val prependPath: List<String> = emptyList())`
  - `fun interface PtySessionSpecProvider { fun specForNewSession(existingTitles: List<String>): PtySessionSpec }`
  - `fun defaultPtySessionSpec(slug: String, projectId: String?): PtySessionSpec` = `PtySessionSpec(slug = slug, projectId = projectId, title = null)`
- `QPythonPtySpecs.kt` (pure Kotlin, package `com.jarves.mh.qpython`):
  - `const val QPYTHON_PTY_SLUG = "qpython"`
  - `fun qpythonConsoleSpec(layout: QPythonHostLayout, title: String): PtySessionSpec` — slug `qpython`, projectId null, title, command `QPythonPaths.replCommand()`, cwd `QPythonPaths.GUEST_SCRIPTS_DIR`, binds `QPythonPaths.bindMounts(layout)`, extraEnv `QPythonEnv.envAdditions()`, prependPath `QPythonEnv.pathPrefix()`
  - `fun qpythonScriptSpec(layout: QPythonHostLayout, hostScript: File, existingTitles: List<String>): PtySessionSpec?` — null if hostScript not under layout.root; title `QPythonPaths.uniqueTitle(hostScript.name, existingTitles)`, command `QPythonPaths.scriptCommand(guest)`, cwd `QPythonPaths.guestScriptCwd(guest)`, same binds/env/prependPath
- `QPythonPty.kt` (Android/UI layer):
  - `internal class QPythonSessionSpecProvider(private val layout: QPythonHostLayout) : PtySessionSpecProvider` — returns `qpythonConsoleSpec(layout, QPythonPaths.nextConsoleTitle(existingTitles))`
  - `internal fun startQPythonScriptSession(installer: RuntimeInstaller, context: Context, layout: QPythonHostLayout, hostScript: File): Boolean` — builds spec with `ptySessionTitles(QPYTHON_PTY_SLUG)` and calls `startPtySession`; returns success
- `PtyTerminalScreen.kt` additions (internal top-level in `com.jarves.mh.ui`):
  - `internal fun ptySessionTitles(slug: String): List<String>`
  - `internal fun startPtySession(installer: RuntimeInstaller, context: Context, spec: PtySessionSpec): Boolean`
  - `internal fun restartActivePtySession(installer: RuntimeInstaller, context: Context, slug: String)`
  - `PtyTerminalScreen(...)` adds trailing param `specProvider: PtySessionSpecProvider? = null`.
  - Behavior:
    - When `specProvider != null`, session creation (initial LaunchedEffect, `+` chip, both "New session" menu callbacks) calls `PtyTerminalRegistry.newSession(installer, context, specProvider.specForNewSession(existingTitles))`; otherwise existing `newSession(installer, context, slug, projectId)` path unchanged.
    - `PtyTerminalRegistry.newSession(installer, context, spec)` stores spec; old 4-arg overload delegates with `defaultPtySessionSpec`.
    - `PtyTerminalRegistry.restart(installer, context, backend)`: close old session, replace at same global index with a new `PtyTerminalBackend(installer, context, backend.spec)`, keep active index mapping, KeepAlive hold retained.
    - `PtyTerminalBackend` uses `installer.buildProotLaunch(proot, rootfs, workspaceHost, guestWorkspacePath="/workspace/${spec.slug}", guestCwd=spec.guestCwd, guestCommand=spec.guestCommand, extraBinds=spec.extraBinds, environment=spec.extraEnv, prependPath=spec.prependPath)`; converts env map to `KEY=VALUE` array for `TerminalSession`; workspace host stays `filesDir/workspaces/<projectId>` if `spec.projectId != null` else `filesDir/workspace/<spec.slug>`. Keep existing `ensureMtop()` / `ensureSettingsAndHooks()` calls.
    - Session chip label: `b.title ?: "${i + 1}"`.
    - Quick-command Row is rendered only if `quickCommands.isNotEmpty()`.

- [ ] **Step 1: Write failing tests**
  - `PtySessionSpecTest`: `default spec keeps bash login numeric chips and workspace cwd` — `defaultPtySessionSpec("my-proj", "id1")` equals `PtySessionSpec(slug="my-proj", projectId="id1", title=null, guestCommand=listOf("/bin/bash","--login"), guestCwd="/workspace/my-proj", extraBinds=emptyList(), extraEnv=emptyMap(), prependPath=emptyList())`.
  - `QPythonPtySpecsTest`: temp layout with scripts3; console spec title `"Console"` has slug `qpython`, command `["python3","-i"]`, cwd `/qpython/scripts3`, binds list with host root → `/qpython` and → `/sdcard/qpython`, env additions exact, prepend `/root/.local/bin`; script spec for `scripts3/a.py` has command `["python3","-u","/qpython/scripts3/a.py"]`, cwd `/qpython/scripts3`, title `"a.py"` then `"a.py 2"` when existing titles contains `"a.py"`; file outside layout returns null.
- [ ] **Step 2: Push tests; CI fails** on unresolved `PtySessionSpec` / `QPythonPtySpecs`.
- [ ] **Step 3: Implement `PtySessionSpec.kt`, `QPythonPtySpecs.kt`, `QPythonPty.kt`, and refactor `PtyTerminalScreen.kt`.**
- [ ] **Step 4: Push; CI passes tests and compiles existing call sites unchanged.**
- [ ] **Step 5: Commit**

`git add app/src/main/java/com/jarves/mh/ui/PtySessionSpec.kt app/src/main/java/com/jarves/mh/qpython/QPythonPtySpecs.kt app/src/main/java/com/jarves/mh/ui/qpython/QPythonPty.kt app/src/main/java/com/jarves/mh/ui/PtyTerminalScreen.kt app/src/test/java/com/jarves/mh/ui/PtySessionSpecTest.kt app/src/test/java/com/jarves/mh/qpython/QPythonPtySpecsTest.kt && git commit -m "feat(qpython): parameterize PTY sessions for Python mode"`

---

### Task 4: Script store + QPythonViewModel

**Files:**
- Create: `app/src/main/java/com/jarves/mh/qpython/QPythonScriptStore.kt`
- Create: `app/src/main/java/com/jarves/mh/ui/qpython/QPythonViewModel.kt`
- Test: `app/src/test/java/com/jarves/mh/qpython/QPythonScriptStoreTest.kt`
- Modify: `app/src/main/res/values/strings.xml`, `app/src/main/res/values-ro/strings.xml` (ViewModel message keys only)

**Interfaces:**
- `QPythonScriptStore(layout: QPythonHostLayout)`:
  - `fun ensureLayout(): Boolean`
  - `fun list(relativeDir: String): List<QPythonScriptEntry>`
  - `fun read(relativePath: String): Result<String>` (reject non-`.py`, > `MAX_SCRIPT_BYTES`)
  - `fun write(relativePath: String, text: String): Result<Unit>` (UTF-8, ≤ `MAX_SCRIPT_BYTES` bytes, parent dir must exist, must stay in root, `.py` only)
  - `fun create(relativeDir: String, name: String): Result<String>` (normalize name, reject existing, create empty `.py`, return new relative path)
  - `fun delete(relativePath: String): Result<Unit>`
  - `fun rename(relativePath: String, newName: String): Result<String>` (normalize, reject collision, return new relative path)
- `QPythonViewModel(application: Application) : AndroidViewModel(application)` (package `com.jarves.mh.ui.qpython`):
  - `enum class QPythonTab { CONSOLE, SCRIPTS, PACKAGES }`
  - `enum class QPythonScriptRoot(val dirName: String) { SCRIPTS("scripts3"), PROJECTS("projects3") }`
  - `data class QPythonUiState(val tab: QPythonTab = QPythonTab.CONSOLE, val storageAvailable: Boolean = true, val scriptsRoot: QPythonScriptRoot = QPythonScriptRoot.SCRIPTS, val currentDir: String = "scripts3", val entries: List<QPythonScriptEntry> = emptyList(), val openScriptPath: String? = null, val editorText: String = "", val editorDirty: Boolean = false, val pythonVersion: String? = null, val pipVersion: String? = null, val packages: List<QPythonInstalledPackage> = emptyList(), val packagesLoading: Boolean = false, val pipRequirement: String = "", val pipRunning: Boolean = false, val pipOutput: String = "", val pipExitCode: Int? = null, val message: String? = null)`
  - `val hostLayout: QPythonHostLayout`
  - `val state: StateFlow<QPythonUiState>`
  - Actions: `ensureReady()`, `selectTab(tab)`, `consumeMessage()`, `selectScriptRoot(root)`, `openDirectory(relativePath)`, `goUpDirectory()`, `refreshScripts()`, `openScript(relativePath)`, `updateEditor(text)`, `closeEditor()`, `saveScript()`, `newScript(name)`, `deleteScript(relativePath)`, `renameScript(relativePath, newName)`, `runScript(relativePath)`, `onPipRequirementChange(value)`, `installRequirement()`, `uninstallPackage(name)`, `upgradePip()`, `refreshPackages()`, `refreshVersions()`.
- Behavior:
  - `hostLayout = QPythonPaths.hostLayout(Environment.getExternalStorageDirectory())`.
  - `ensureReady()`: on IO, `store.ensureLayout()`; if false set `storageAvailable=false`, message `qpy_error_storage`; else `storageAvailable=true`, refresh entries, versions, packages when `installer.isStackInstalled(DevStack.PYTHON)` (guard; if runtime missing, message only).
  - `openDirectory(relativePath)` sets `currentDir = relativePath` if it is a valid directory under root (or child of current), refreshes; `goUpDirectory()` moves to parent but stops at `"scripts3"` / `"projects3"`; `selectScriptRoot(root)` sets `currentDir = root.dirName` and refreshes.
  - `openScript`: reads via store; sets `editorText`, `openScriptPath`, `editorDirty=false`; on failure message `qpy_error_read` with detail. `updateEditor` sets text + dirty true. `closeEditor()` clears path/text/dirty. `saveScript()` writes current buffer; on success dirty false + `qpy_script_saved`; failure `qpy_error_write`. `newScript(name)` creates in current dir then opens it. `deleteScript`, `renameScript` update editor path/close if affected, refresh entries, message on error (`qpy_error_script_name`, etc.).
  - `runScript(relativePath)`: on IO, if open editor is the same path and dirty, save first (abort if write fails); resolve host file; call `startQPythonScriptSession(installer, app, hostLayout, hostFile)`; on true set `tab = QPythonTab.CONSOLE`, else message `qpy_error_process`.
  - `runGuest(command: List<String>, outputHeader: String)`: background helper using `installer.installedRuntime()`, `installer.process(proot, rootfs, workspace = File(app.filesDir,"workspace/qpython").apply { mkdirs() }, environment = QPythonEnv.envAdditions(), guestCommand = command, guestCwd = QPythonPaths.GUEST_SCRIPTS_DIR, extraBinds = QPythonPaths.bindMounts(hostLayout), prependPath = QPythonEnv.pathPrefix())`; poll `(process as? NativeSpawnProcess)?.outputFile` with `RandomAccessFile` every ~60 ms, appending new UTF-8 bytes to `pipOutput` (start with `"$ " + command.joinToString(" ") + "\n"`); timeout 10 min → `destroyForcibly()`; always capture final exit code and clean up. Guard `if (pipRunning) return` for pip actions.
  - `installRequirement()`: validate `QPythonPip.isValidRequirement(trimmed)`; invalid → message `qpy_error_requirement`; valid → run install command, set `pipRunning/pipExitCode/pipOutput`, then internal refresh packages + versions; success/failure message via `qpy_pip_done` / `qpy_error_process` (output stays visible). `upgradePip()` runs upgrade command then refresh versions/packages. `uninstallPackage(name)`: require `QPythonPip.isValidPackageName(name)` and `QPythonPip.isUninstallAllowed(name, state.value.packages)`, else message `qpy_error_uninstall_system`; run uninstall command, refresh packages. `refreshPackages()`: `packagesLoading=true`; run `listAllCommand()` and `listUserCommand()`; `QPythonPip.parsePackageList`; merge; on parse/process error message `qpy_error_packages`; always clear `packagesLoading`. `refreshVersions()`: run `["python3","--version"]` and `["python3","-m","pip","--version"]`; store first nonblank line trimmed (or raw trimmed); on failure message `qpy_error_versions`.
  - Message strings: `app.getString(...)`; message stored in state and cleared by `consumeMessage()`.
  - New string keys for both locales: `qpy_error_storage`, `qpy_error_read` (with `%1$s` detail), `qpy_error_write` (`%1$s`), `qpy_error_script_name`, `qpy_error_script_size`, `qpy_script_saved`, `qpy_error_versions`, `qpy_error_packages`, `qpy_error_requirement`, `qpy_error_uninstall_system`, `qpy_error_process` (`%1$s`), `qpy_pip_done`.

- [ ] **Step 1: Write failing `QPythonScriptStoreTest.kt`**
  - `ensureLayout creates scripts and projects dirs`.
  - `create appends py and refuses duplicates` — create(layout,"scripts3","foo") returns `"scripts3/foo.py"` and file exists; second call fails; create with `"../x"` fails.
  - `read write roundtrip utf8 and rejects large files` — write `"scripts3/ü.py"`? name normalization allows unicode; write/read `"print('salut')\n"` roundtrip; write string of `MAX_SCRIPT_BYTES+1` chars fails; read of file > limit fails.
  - `traversal and outside paths are rejected` — write/read/delete `"scripts3/../../x.py"`, `"/etc/x.py"`, `"scripts3\\x.py"`, `"notes.txt"` fail and don't touch outside.
  - `rename refuses collision and delete removes` — rename a.py → b.py returns `scripts3/b.py`; renaming to existing fails and keeps original; delete returns success and file gone.
- [ ] **Step 2: Push tests; CI fails** unresolved `QPythonScriptStore`.
- [ ] **Step 3: Implement `QPythonScriptStore.kt`, `QPythonViewModel.kt`, and add the ViewModel message keys to both string files.**
- [ ] **Step 4: Push; CI passes `QPythonScriptStoreTest`, `I18nGuardTest`, and compilation.**
- [ ] **Step 5: Commit**

`git add app/src/main/java/com/jarves/mh/qpython/QPythonScriptStore.kt app/src/main/java/com/jarves/mh/ui/qpython/QPythonViewModel.kt app/src/test/java/com/jarves/mh/qpython/QPythonScriptStoreTest.kt app/src/main/res/values/strings.xml app/src/main/res/values-ro/strings.xml && git commit -m "feat(qpython): add script store and Python mode ViewModel"`

---

### Task 5: Python surface shell, Console tab, Home tile, stack gate

**Files:**
- Create: `app/src/main/java/com/jarves/mh/ui/qpython/QPythonScreen.kt`
- Create: `app/src/main/java/com/jarves/mh/ui/qpython/QPythonConsoleTab.kt`
- Modify: `app/src/main/java/com/jarves/mh/ui/PocketDevApp.kt`
- Modify: `app/src/main/res/values/strings.xml`, `app/src/main/res/values-ro/strings.xml`

**Interfaces:**
- `PocketDevApp.kt`:
  - `HomeTool` adds `PYTHON`; `openTool` treats `PYTHON` like `NONE` (no stop-latch).
  - `HomeToolScreen(tool, state, onInstallPython, onClose)` — called from `PocketDevApp` with `state = state`, `onInstallPython = { viewModel.installDevStack(DevStack.PYTHON) }`; top bar title handles `PYTHON` (`R.string.qpy_title`); content branch `HomeTool.PYTHON -> QPythonScreen(state, onInstallPython, onClose)`.
  - `RootScreenHost` passes `onOpenPython = { onOpenTool(HomeTool.PYTHON) }` into `ProjectsScreen`; `ProjectsScreen` passes `onOpenPython` to `HomeToolsCard`.
  - `HomeToolsCard(collapsed, onToggle, onOpenDashboard, onOpenStudio, pythonReady, onOpenPython)`: third `HomeToolTile` with `Icons.Default.Code`, accent `Color(0xFF3B82F6)`, title `stringResource(R.string.qpy_title)`, `running = pythonReady`, `onOpen = onOpenPython`.
- `QPythonScreen(state: AppUiState, onInstallPython: () -> Unit, onClose: () -> Unit)`:
  - `val vm: QPythonViewModel = viewModel()`; collect `vm.state` with `collectAsStateWithLifecycle()`.
  - Toast effect on `qstate.message` → `Toast.makeText(...).show()` + `vm.consumeMessage()`.
  - `LaunchedEffect(pythonInstalled) { if (pythonInstalled) vm.ensureReady() }`; lifecycle `ON_RESUME` observer calls `vm.ensureReady()` when pythonInstalled.
  - Gate: `val pythonInstalled = DevStack.PYTHON in state.installedDevStacks`.
    - Not installed: setup card with title `qpy_install_title`, description `qpy_install_desc`, size `qpy_install_size`, Button `qpy_install_button` calling `onInstallPython`; if `state.devStackInstalling == DevStack.PYTHON` show LinearProgressIndicator(`state.devStackProgress`) + `state.devStackMessage`; if `state.devStackFailed && state.devStackMessageStack == DevStack.PYTHON` show error message + retry button.
    - Installed but `!qstate.storageAvailable`: permission card title `qpy_storage_title`, desc `qpy_storage_desc`, button `qpy_storage_button` opening `Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION` for `package:${context.packageName}` (API 30+) or app details settings, same logic as `allFilesSettingsIntent()` in `PocketDevApp.kt`.
    - Otherwise: `TabRow` with 3 `Tab`s `qpy_tab_console`, `qpy_tab_scripts`, `qpy_tab_packages`; selected index from `qstate.tab`; `onClick = vm::selectTab`; content when `CONSOLE` → `QPythonConsoleTab(vm, qstate)`; `SCRIPTS`/`PACKAGES` placeholder `Box` for now (Tasks 6/7 replace).
  - Back handling: `BackHandler(enabled = qstate.openScriptPath != null) { vm.closeEditor() }`; otherwise outer `HomeToolScreen` BackHandler closes tool.
- `QPythonConsoleTab(vm: QPythonViewModel, qstate: QPythonUiState)`:
  - `installer = remember { RuntimeInstaller(context.applicationContext) }`.
  - `Column(fillMaxSize)` with a top row `TextButton` label `qpy_console_restart` calling `restartActivePtySession(installer, context, QPYTHON_PTY_SLUG)`.
  - Weighted box containing `PtyTerminalScreen(installer = installer, projectSlug = QPYTHON_PTY_SLUG, modifier = Modifier.fillMaxSize(), quickCommands = emptyList(), specProvider = remember(vm.hostLayout) { QPythonSessionSpecProvider(vm.hostLayout) })`.
- New strings (EN + RO): `qpy_title`, `qpy_tab_console`, `qpy_tab_scripts`, `qpy_tab_packages`, `qpy_install_title`, `qpy_install_desc`, `qpy_install_size`, `qpy_install_button`, `qpy_install_progress`, `qpy_install_retry`, `qpy_storage_title`, `qpy_storage_desc`, `qpy_storage_button`, `qpy_console_restart`.

- [ ] **Step 1: Implement the screen shell, console tab, Home integration, and strings.**
- [ ] **Step 2: Push; CI passes unit tests and compiles; verify APK artifact builds.**
- [ ] **Step 3: Commit**

`git add app/src/main/java/com/jarves/mh/ui/qpython/QPythonScreen.kt app/src/main/java/com/jarves/mh/ui/qpython/QPythonConsoleTab.kt app/src/main/java/com/jarves/mh/ui/PocketDevApp.kt app/src/main/res/values/strings.xml app/src/main/res/values-ro/strings.xml && git commit -m "feat(qpython): add Python home tool with console and stack gate"`

---

### Task 6: Scripts tab (browser, editor, runner)

**Files:**
- Create: `app/src/main/java/com/jarves/mh/ui/qpython/QPythonScriptsTab.kt`
- Modify: `app/src/main/java/com/jarves/mh/ui/qpython/QPythonScreen.kt`
- Modify: `app/src/main/res/values/strings.xml`, `app/src/main/res/values-ro/strings.xml`

**Interfaces:**
- `@Composable internal fun QPythonScriptsTab(vm: QPythonViewModel, state: QPythonUiState, modifier: Modifier = Modifier)`
- UI behavior:
  - If `state.openScriptPath != null`: editor view:
    - Top row: back/close icon (`vm.closeEditor()`), filename (`File(state.openScriptPath).name`), dirty marker `qpy_scripts_dirty` when dirty, TextButton `qpy_scripts_save` (`vm.saveScript()`), TextButton `qpy_scripts_run` (`vm.runScript(state.openScriptPath)`).
    - Body: `BasicTextField` monospace `FontFamily.Monospace`, `fillMaxSize().weight(1f)`, value `state.editorText`, onValueChange `vm::updateEditor`.
  - Else browser:
    - Root selector row: two `FilterChip`s / buttons `qpy_scripts_root_scripts` and `qpy_scripts_root_projects`, selected by `state.scriptsRoot`, onClick `vm.selectScriptRoot(QPythonScriptRoot.SCRIPTS/PROJECTS)`.
    - Path row: current dir text (`state.currentDir`), Up icon button `qpy_scripts_up` enabled unless `currentDir == scripts3`/`projects3` (`vm.goUpDirectory()`), New icon/button `qpy_scripts_new` opens name dialog.
    - `LazyColumn` over `state.entries`: folder row (folder icon, name, click `vm.openDirectory(entry.relativePath)`); file row (code icon, name, click `vm.openScript(entry.relativePath)`), trailing overflow `DropdownMenu` with `Run` (`vm.runScript(entry.relativePath)`), `Rename` (opens prefilled name dialog → `vm.renameScript(entry.relativePath, newName)`), `Delete` (confirmation dialog → `vm.deleteScript(entry.relativePath)`); empty list shows `qpy_scripts_empty`.
    - New/Rename dialogs use `OutlinedTextField` with `qpy_scripts_name_label`, confirm `qpy_scripts_create` / `qpy_scripts_rename`, dismiss `qpy_scripts_cancel`; dialog closes on confirm (ViewModel reports errors via toast).
- `QPythonScreen` branch `QPythonTab.SCRIPTS -> QPythonScriptsTab(vm, qstate, Modifier.fillMaxSize())`.
- New strings (EN + RO): `qpy_scripts_root_scripts`, `qpy_scripts_root_projects`, `qpy_scripts_up`, `qpy_scripts_new`, `qpy_scripts_new_title`, `qpy_scripts_rename_title`, `qpy_scripts_delete_title`, `qpy_scripts_delete_message`, `qpy_scripts_delete_confirm`, `qpy_scripts_name_label`, `qpy_scripts_create`, `qpy_scripts_rename`, `qpy_scripts_cancel`, `qpy_scripts_save`, `qpy_scripts_run`, `qpy_scripts_close`, `qpy_scripts_dirty`, `qpy_scripts_empty`.

- [ ] **Step 1: Implement the Scripts tab and register it in `QPythonScreen`.**
- [ ] **Step 2: Push; CI passes tests/compile; APK builds.**
- [ ] **Step 3: Commit**

`git add app/src/main/java/com/jarves/mh/ui/qpython/QPythonScriptsTab.kt app/src/main/java/com/jarves/mh/ui/qpython/QPythonScreen.kt app/src/main/res/values/strings.xml app/src/main/res/values-ro/strings.xml && git commit -m "feat(qpython): add script browser, editor, and runner tab"`

---

### Task 7: Packages (QPYPI) tab

**Files:**
- Create: `app/src/main/java/com/jarves/mh/ui/qpython/QPythonPackagesTab.kt`
- Modify: `app/src/main/java/com/jarves/mh/ui/qpython/QPythonScreen.kt`
- Modify: `app/src/main/res/values/strings.xml`, `app/src/main/res/values-ro/strings.xml`

**Interfaces:**
- `@Composable internal fun QPythonPackagesTab(vm: QPythonViewModel, state: QPythonUiState, modifier: Modifier = Modifier)`
- UI behavior:
  - `LaunchedEffect(Unit) { vm.refreshVersions(); vm.refreshPackages() }`.
  - Header row: versions text `Python ${state.pythonVersion ?: "…"} · pip ${state.pipVersion ?: "…"}`, refresh IconButton `qpy_pkg_refresh` calling both refresh methods.
  - Install row: `OutlinedTextField` singleLine, label `qpy_pkg_install_label`, value `state.pipRequirement`, onValueChange `vm::onPipRequirementChange`, trailing/next `Button` `qpy_pkg_install_button` enabled when `!state.pipRunning && state.pipRequirement.isNotBlank()` calling `vm.installRequirement()`; `OutlinedButton` `qpy_pkg_upgrade_pip` calling `vm.upgradePip()`, enabled `!state.pipRunning`.
  - Running indicator: `LinearProgressIndicator` when `state.pipRunning`.
  - Output panel when `state.pipOutput.isNotBlank()`: label `qpy_pkg_output_title`, `Surface` with monospace scrollable/selectable text `state.pipOutput`; if `!pipRunning && pipExitCode != null` show exit code line (`qpy_pkg_exit` formatted with code).
  - Installed list header `qpy_pkg_installed_title` (+ count) and loading indicator when `state.packagesLoading`. `LazyColumn` over `state.packages` keyed by name: row name + version; if `pkg.userInstalled` show Uninstall icon/button (`qpy_pkg_uninstall`) that opens confirmation dialog (`qpy_pkg_uninstall_title`, `qpy_pkg_uninstall_confirm`, `qpy_pkg_cancel`) → `vm.uninstallPackage(pkg.name)`; else show `qpy_pkg_system_badge` text/icon with no uninstall. Empty shows `qpy_pkg_empty`.
- `QPythonScreen` branch `QPythonTab.PACKAGES -> QPythonPackagesTab(vm, qstate, Modifier.fillMaxSize())`.
- New strings (EN + RO): `qpy_pkg_versions`, `qpy_pkg_refresh`, `qpy_pkg_install_label`, `qpy_pkg_install_button`, `qpy_pkg_upgrade_pip`, `qpy_pkg_output_title`, `qpy_pkg_exit`, `qpy_pkg_installed_title`, `qpy_pkg_system_badge`, `qpy_pkg_uninstall`, `qpy_pkg_uninstall_title`, `qpy_pkg_uninstall_confirm`, `qpy_pkg_cancel`, `qpy_pkg_empty`, `qpy_pkg_loading`.

- [ ] **Step 1: Implement the Packages tab and register it in `QPythonScreen`.**
- [ ] **Step 2: Push; CI passes tests/compile; APK builds.**
- [ ] **Step 3: Commit**

`git add app/src/main/java/com/jarves/mh/ui/qpython/QPythonPackagesTab.kt app/src/main/java/com/jarves/mh/ui/qpython/QPythonScreen.kt app/src/main/res/values/strings.xml app/src/main/res/values-ro/strings.xml && git commit -m "feat(qpython): add pip package manager tab"`

---

### Task 8: End-to-end CI + device verification

**Files:** none created; use built APK and device `emulator-5554`.

- [ ] **Step 1: Confirm CI is green and download/install APK**

Run:
```bash
cd ~/dev/Mobile-Harness
git push -u origin feat/qpython-mode
gh run list --workflow dany-debug-apk.yml --branch feat/qpython-mode --limit 1
gh run watch <run-id> --exit-status
mkdir -p ~/9remote-uploads/opencode/mh-qpy
gh run download <run-id> -n mh-dany-debug -D ~/9remote-uploads/opencode/mh-qpy
adb install -r ~/9remote-uploads/opencode/mh-qpy/*.apk
```
Expected: both unit-test tasks pass; APK installed (`Success`).

- [ ] **Step 2: Verify stack gate + Console**

- Launch `com.jarves.mh`, go to Home → Tools → Python.
- If Python stack is not installed: setup card shows, install succeeds through existing `DevStack.PYTHON` path, then tabs appear. If already installed, tabs appear directly.
- Console: verify prompt; type `print(1+1)` → `2`; `import os; print(os.getcwd())` → `/qpython/scripts3`; `from pathlib import Path; print(Path('/sdcard/qpython/scripts3').exists())` → `True`; run `input("x?")` and answer; run `while True: pass` then Ctrl+C; press Restart → fresh interpreter; switch to Scripts/Packages and back → Console session still alive (history visible).

- [ ] **Step 3: Verify Scripts**

- Push a temporary script:
  ```bash
  adb shell 'cat > /sdcard/qpython/scripts3/qpy_verify.py' <<'EOF'
  import sys, pathlib
  print("QPY_VERIFY", sys.version.split()[0])
  print("cwd", pathlib.Path.cwd())
  print("input", input("name? "))
  pathlib.Path("qpy_marker.txt").write_text("ok")
  EOF
  ```
  (If `adb shell` heredoc quoting fails, write the file locally in Termux and `adb push` it.)
- Open Home → Tools → Python → Scripts: root Scripts shows existing user scripts + `qpy_verify.py`; root Projects shows `projects3`.
- Open `qpy_verify.py`, edit/add a comment, Save (dirty marker clears), Run: Console tab opens a session titled `qpy_verify.py`, shows `QPY_VERIFY`, prompts `name?`, answer `test`, prints `test`, exits. Verify `/sdcard/qpython/scripts3/qpy_marker.txt` exists with `ok` via `adb shell cat`.
- Create new script via New dialog (`qpy_tmp_new`), verify file appears and opens in editor; rename it; delete it with confirmation. Delete `qpy_verify.py` and `qpy_marker.txt` after.

- [ ] **Step 4: Verify Packages**

- Packages tab shows Python and pip versions; list marks system packages (e.g. `pip`/`setuptools`) as System with no Uninstall.
- Install `six`: output log shows pip output, exit code 0; list includes `six` as user package (Uninstall available); in Console `python3` prompt `import six; print(six.__version__)` works; run a temp script importing `six`.
- Install `requests` (with dependencies) and verify `import requests` in Console.
- Install nonexistent package `definitely-not-a-real-qpy-pkg-xyz`: exits nonzero, output visible, `pipRunning` clears, existing packages remain; subsequent action still works.
- Uninstall `six` via Uninstall + confirm; list refreshes; Console `import six` fails with `ModuleNotFoundError`. Uninstall `requests` and dependencies if listed; use `Upgrade pip` and verify it completes with output/exit code.
- Check package location in Console: `import six` unavailable after uninstall; before uninstall run `import six; print(six.__file__)` → starts with `/root/.local/`. (Optionally remove/reinstall Python stack via Settings and confirm user-site packages under `/root/.local` survive if tested; do not wipe unrelated runtime data.)

- [ ] **Step 5: Verify regression + cleanup**

- Regression: open Workspace Terminal or Home Quick Terminal; verify `pwd` is `/workspace/...`, prompt works, extra keys work, bash quick commands still shown, session chips numeric; `uname -a` quick button writes its command.
- Confirm EN and RO labels render (device/app language switch if available; otherwise spot-check strings exist in both files).
- Cleanup:
  ```bash
  adb shell 'rm -f /sdcard/qpython/scripts3/qpy_verify.py /sdcard/qpython/scripts3/qpy_marker.txt /sdcard/qpython/scripts3/qpy_tmp_new.py'
  adb forward --list
  adb shell 'ps -A -o PID,USER,ELAPSED,TIME,NAME | awk "\$2==\"shell\"" | head -20'
  ```
  Ensure no leftover test scripts, no adb forwards, no leftover background processes/commands from verification.
- `git status --short` shows only intended files (never `workspace-reorg-ideas.html`).

---

## Self-review notes

- Spec coverage: entry/tile/gate (Task 5), shared proot/PTY (Tasks 2–3), env/pip user site (Tasks 1, 4, 7), scripts storage/editor/run (Tasks 4, 6), packages/system protection (Tasks 1, 4, 7), i18n/unit tests/CI/device verification (Tasks 1–4, 8), regressions (Tasks 3, 8).
- Type consistency: `QPythonPaths`/`QPythonEnv`/`QPythonPip` names used by ViewModel, PTY specs, and UI tasks match Task 1 interfaces; `PtySessionSpec`/`PtySessionSpecProvider`/`ptySessionTitles`/`startPtySession`/`restartActivePtySession` match Tasks 3–5; ViewModel actions used by Tasks 5–7 match Task 4.
- Review Focus pins each risk to a test or explicit device check (paths/store tests, permission/storage test + device check, pip validation tests, malformed JSON + nonexistent-package device check, PTY default spec test + terminal regression check).
