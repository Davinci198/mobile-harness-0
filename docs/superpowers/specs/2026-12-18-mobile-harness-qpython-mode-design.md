# Mobile Harness Python Mode (QPython-like) — Design

Date: 2026-12-18
Status: Draft for approval

## Intent and why

QPython 3L 3.0.0 (`org.qpython.qpy3`) is installed on the target phone, but it cannot run there: the app bundles 32-bit ARM Python 3.6 binaries whose ELF interpreter is `/system/bin/linker`, while the device is a 64-bit-only Android 17 phone (`ro.product.cpu.abilist=arm64-v8a`, `ro.product.cpu.abilist32` empty, only `/system/bin/linker64`). Every QPython entry point — Console, scripts, QPYPI/pip — dies before Python starts with `.../python3-android5: No such file or directory`.

The user wants a functional QPython-like environment and chose to build it inside **Mobile Harness** (`com.jarves.mh`, repo `~/dev/Mobile-Harness`) rather than as a separate app. Mobile Harness already provides:

- an arm64 Ubuntu 26.04 proot rootfs with a VT terminal (`ui/PtyTerminalScreen.kt`, `runtime/PtySession.kt`),
- an optional Python stack (`DevStack.PYTHON`, bundle `pocketdev-python-arm64-2026.09.2.tar.zst`) with `python3`, `pip`, `venv`,
- All-files access (`MANAGE_EXTERNAL_STORAGE` already granted on the device),
- a home "Tools" surface (`HomeTool` overlay in `ui/PocketDevApp.kt`) and existing stack-install state/actions in `MainViewModel`.

The new mode gives the user the three QPython surfaces — interactive Console, script browser/editor/runner, and a pip package manager — on top of the existing 64-bit proot Python stack.

## Goals

- Open a first-class **Python** surface from Mobile Harness Home → Tools (home tool overlay, like Dashboard/Studio).
- **Console**: persistent interactive Python REPL inside the proot rootfs, with real PTY input, `input()`, Ctrl+C, extra keys, Resize, and a Restart action. Switching Python tabs or leaving/re-entering the surface does not kill the live console session.
- **Scripts**: list, open, edit, create, rename, delete, save and run `.py` files directly in the user's existing QPython folders on shared storage:
  - `/sdcard/qpython/scripts3` (scripts root)
  - `/sdcard/qpython/projects3` (projects root)
  No import step; existing files from the device appear immediately.
- Running a script starts it inside the same proot Python environment as a PTY session (so `input()`, long-running jobs, Ctrl+C and pip calls inside the script behave like QPython). The run switches to the Console surface showing that session; the plain REPL session remains available.
- **Packages (QPYPI)**: show interpreter and pip versions; list installed packages; install/upgrade a requirement; uninstall a package; upgrade pip; show command output/errors and refresh the installed list after success.
- Pip installs must work end-to-end from inside this mode (including scripts that invoke `pip`), install into a persistent user location that survives runtime bundle reinstalls, and work with arm64 manylinux wheels available for the rootfs Python version.
- Reuse the existing `DevStack.PYTHON` installer and progress when Python is not installed yet; do not ship a second runtime.
- All UI strings in English (`values/strings.xml`) and Romanian (`values-ro/strings.xml`), unit tests for pure logic, CI-built debug APK.

## Non-goals

- No SL4A / Android API bridge (`android`, `sl4a`, `qpy` modules). Scripts needing Android APIs are out of scope.
- No attempt to clone QPython's exact UI or package list (`QPYPI` server); use PyPI through normal pip.
- No separate APK, no new runtime bundle/rootfs download, no native CPython build, no 32-bit support.
- No per-script virtualenvs; one shared environment like QPython.
- No background execution with the app closed; sessions live with the app process (same lifecycle as the existing terminal).
- No legacy QPython Python-API compatibility layer (e.g. `pip.main(...)` as an import); the `pip`/`pip3` CLI and `python3 -m pip` are the supported interfaces.
- No changes to existing Projects, Agent, Files, or workspace terminal behavior.

## Anti-goals (failure modes to avoid)

- Reimplementing a terminal emulator, proot invocation, or Python runtime from scratch.
- Creating a second proot wrapper that drifts from `RuntimeInstaller`'s mounts/env/rootfs handling.
- Installing packages into an ephemeral path that a Python-stack reinstall wipes, or hitting Ubuntu PEP 668 "externally-managed-environment" errors while following QPython expectations.
- Requiring the user to move scripts out of `/sdcard/qpython`.
- Breaking the existing workspace terminal PTY sessions or changing their default bash login behavior.

## Constraints

- Target device is arm64-only; the app's `minSdk` is 28, `compileSdk` 36. QPython issue is irrelevant once we use the existing arm64 proot Python.
- Builds are done by GitHub CI (`dany-debug-apk.yml`); no local Gradle build on the phone. CI runs `:app:testOnlineDebugUnitTest :app:testOfflineDebugUnitTest` and produces the debug APK artifact.
- `I18nGuardTest` enforces only `values`/`values-ro`, EN/RO key parity, and no East-Asian script in resources.
- `RuntimeInstaller` owns rootfs layout, proot args, mounts, env, `DevStack` install/remove, and guest process spawning. QPython code must go through it (or a small extension of it).
- The app already has `MANAGE_EXTERNAL_STORAGE` and the device grants it. If it is ever not granted, Python mode shows an allow-access prompt and does not silently switch to a different scripts directory.
- No new third-party dependencies. UI is Jetpack Compose + Material3; PTY is the existing Termux terminal view; terminal screen/session registry lives in `ui/PtyTerminalScreen.kt`.
- `MainViewModel` is very large; mode-specific state should not be added as dozens of new fields there.

## Approaches considered

1. **Separate QPython replacement app with new runtime** (rejected earlier by the user): standalone proot app or embedded native CPython. Native CPython would limit pip to pure-Python packages and need a custom 64-bit build; a standalone proot app duplicates what Mobile Harness already has.
2. **Extend Mobile Harness with a new Home tool over the existing proot Python stack (chosen)**. Lowest new infrastructure, reuses runtime/PTY/stack installer, and keeps QPython-like UX as a self-contained surface.
3. Within option 2, alternate implementation shapes:
   - *Reuse the existing project workspace/Files state for Scripts*: high coupling to `FileManagerPlusScreen`/DeviceFs state and editing flow; not aligned with browsing `/sdcard/qpython` directly. **Not chosen.**
   - *Dedicated light QPython storage layer + dedicated screen files*: direct host `File` access under `/sdcard/qpython`, simple editor, own PTY session specs. **Chosen** — smaller, testable, independent.
   - *Run scripts via captured `RuntimeInstaller.process()`*: fine for pip commands, but breaks interactive `input()` and Ctrl+C. **Rejected for scripts/console**; pip commands use captured processes.

## Detailed design

### Entry point and navigation

- Add `HomeTool.PYTHON`.
- Home → Tools card gets a third tile **Python** (existing two tiles remain), showing ready/not-installed status derived from `installedDevStacks` and the existing Python stack installer state. Selecting it opens the full-screen Python surface with a top app bar (`Python`, back arrow).
- The surface has three tabs: **Console**, **Scripts**, **Packages**. Back from the surface returns Home; back inside a script editor returns to the script list; back in the surface tab returns to Home. Tab state survives while the screen is mounted; Console session persists in the PTY registry.
- The back/close behavior must not kill the interactive Python console session (only Restart, process exit, or app process death ends it), matching the quick-terminal persistence model.

### Python stack gate

- When `DevStack.PYTHON` is not installed (`installedDevStacks` / `RuntimeInstaller.isStackInstalled(DevStack.PYTHON)`), the Python surface shows a setup card: explanation that Python runs in the existing arm64 Ubuntu environment, approximate download size (55 MB, same as existing onboarding text), **Install Python** button, and live progress/error from the existing stack-install path.
- The button calls the same `MainViewModel.installDevStack(DevStack.PYTHON)` action used by onboarding/settings so progress, cancellation/error handling, and state stay in one place. On success the tabs become usable.
- Once installed, show `python3 --version` and `pip --version` in the Packages header (fetched through guest command). If verification fails, show the captured error and a Retry action.

### Shared proot / PTY setup

- Extract/generalize the PTY launch description used by `ui/PtyTerminalScreen.kt` so a session is defined by a small spec:
  - registry slug,
  - session title (shown in session chips, e.g. `Console`, script filename),
  - guest command argv (default unchanged: `/bin/bash --login`; QPython console: `python3 -i`; script run: `python3 -u <guestScriptPath>`),
  - guest working directory (default project workspace; QPython console/scripts: `/qpython/scripts3` or script parent),
  - extra host:guest bind mounts (`<hostQpython>:/qpython` and `<hostQpython>:/sdcard/qpython`),
  - extra environment variables.
- Proot argv/env construction should stay in one place shared with `RuntimeInstaller.process()` (or in a small helper called by both) so existing mounts `/dev`, `/proc`, `/sys`, `/system`, `/apex`, `/vendor`, `/product`, workspace, bridge, `PROOT_*`, `LD_LIBRARY_PATH` stay identical.
- Create guest mount-point directories under the rootfs (`<rootfs>/qpython`, `<rootfs>/sdcard/qpython`) before launching.
- Existing workspace/global terminal keeps its current slug/session behavior, default bash command, and existing extra keys unchanged.
- QPython session env additions:
  - `PYTHONUNBUFFERED=1`
  - `PIP_USER=1`
  - `PIP_BREAK_SYSTEM_PACKAGES=1`
  - `PATH` prefixed with `/root/.local/bin` (so pip-installed console scripts are found)
  - `PYTHONUSERBASE=/root/.local` (explicit; matches `carryOverUserHome` preservation)
  - `HOME=/root` inherited as today.
- Rationale for `PIP_USER` + `PIP_BREAK_SYSTEM_PACKAGES`: Ubuntu 26.04 Python is PEP 668 externally managed; plain `pip install` fails. Installing with `--user` semantics places packages under `/root/.local/lib/python3.X/site-packages`, which root's `python3` includes automatically and which `carryOverUserHome` preserves across runtime bundle reinstalls. Console scripts land in `/root/.local/bin` and are on `PATH` in QPython sessions. Both env vars must also be present when scripts spawn `pip`/`pip3` subprocesses inside a QPython PTY session.

### Scripts storage

- Host root: `Environment.getExternalStorageDirectory()` + `/qpython` (normally `/storage/emulated/0/qpython`), with `scripts3/` and `projects3/`.
- On first open, create `scripts3` and `projects3` if missing. If external storage is unavailable or All-files permission is missing, show a permission card with a button that opens the app's all-files access settings screen (same intent already built in `RootScreenHost`/FileManager remedy); do not silently fall back to app-private storage.
- No need for SAF pickers. `.py` files and subdirectories are shown; other file types are ignored for the script list (or shown disabled) in this version. Directory recursion is bounded to normal project use; reject names that are empty, `.`/`..`, contain `/` or NUL, or escape the root through symlinks.
- Editor: dedicated monospace text editor for UTF-8 `.py` files, with dirty indicator, Save, and Run. Loading/saving errors are shown inline/toast. Oversized files (> 1 MiB) show a clear message instead of loading binary/large content; save uses UTF-8. Run auto-saves a dirty file first.
- New script: creates `name.py` in the current folder (append `.py` if missing), refuses to overwrite existing files.
- Delete/Rename require a confirmation/error on collision. These operate only via the validated relative path under the host QPython root.
- Mapping: host `<hostQpython>/<rel>` ↔ guest `/qpython/<rel>`; guest also exposes the same directory at `/sdcard/qpython/<rel>` so existing QPython scripts that hardcode `/sdcard/qpython/...` keep working.

### Console tab

- When Python stack is ready and the Console tab is opened, ensure a persistent PTY session exists in the PTY registry with slug `qpython` and title `Console`, running `python3 -i` with cwd `/qpython/scripts3` and the QPython env/binds above.
- Reuse the existing VT terminal view and extra-key row (Ctrl, Esc, Tab, arrows, etc.). Keep the existing workspace/global terminal unchanged: bash login default, numeric session chips, bash quick-command row. For the `qpython` slug:
  - **New session** (`+`) creates another `python3 -i` REPL titled `Console` (then `Console 2`, `Console 3`, ...), never a bash shell.
  - The bash quick-command row (`uname -a`, `ls -la`, `pwd`, `mtop --adb`) is hidden; the extra-key row remains.
  - Session chips show each session's spec title (`Console`, script filename, ...), with the same select/close behavior.
  - **Restart** acts on the currently selected session: kills it and recreates it from its retained launch spec (same command, cwd, env, binds, title). Restart on `Console` restarts the REPL; Restart on a script session reruns that script in place.
- Each session backend retains its launch spec for recreation. Script sessions from the Scripts tab live under the same `qpython` slug with their own titles (file name); the first session stays `Console`. Scripts **Run** still creates a new script session/chip each time.
- Console banner/prompt is plain `python3 -i` output; no fake prompt injection. When a session exits, the terminal remains readable and Restart/New console recreates it.
- Keep-alive hold uses the existing PTY session keep-alive mechanism.

### Script run flow

- **Run** from the editor (or script list): save if dirty, open Console tab, create a new PTY session with title = filename, cwd = script's guest parent directory, command `python3 -u /qpython/<rel>`.
- The new session's input/output are fully interactive (stdin/PTY). On EOF/exit, terminal content remains visible; user can switch back to `Console` or restart the script. Multiple script runs create additional sessions through the existing PTY registry (chips show each title); process exit does not kill the Console session.
- Script output and behavior are identical to running `python3` in the workspace terminal from `/qpython/scripts3` with the QPython env.

### Packages (QPYPI) tab

- Header: `python3 --version` and `pip --version` (or `python3 -m pip --version`) result; refresh on entering tab if stale.
- Install field: single requirement string (e.g. `requests`, `numpy==2.1.*`, `package[extra]>=1`). Validate client-side as a non-empty requirement that is not an option/flag, has no whitespace/newlines, and contains no shell control characters; still pass it as one argv element without a shell.
- Install action runs (captured process via `RuntimeInstaller.process()`, no PTY):
  `python3 -m pip install --upgrade <requirement>`
  with the QPython env (`PIP_USER`, `PIP_BREAK_SYSTEM_PACKAGES`, etc.), cwd `/qpython/scripts3`.
- Installed list: parse `python3 -m pip list --format=json` (all interpreter packages) and `python3 -m pip list --user --format=json` (packages in `/root/.local`) into a merged list. Show name and version; packages only in the all-list are marked **System** and have no Uninstall action. User-site packages get an uninstall action with confirmation. Uninstall runs `python3 -m pip uninstall -y <name>` (validated package name, verified against the current user-site list at action time), then refreshes both lists.
- Safety rule: never allow uninstalling a package whose location is not in the user site. `pip`/`setuptools`/Ubuntu system packages stay protected unless installed into `/root/.local`; uninstalling a user copy of such a package only removes the user copy and falls back to the system copy.
- Upgrade pip action: `python3 -m pip install --upgrade pip`.
- During a command: disable conflicting actions, show running indicator, stream the captured output into a scrollable monospace log region (grow file/read periodically or update on completion with live progress if straightforward). Keep the last command, exit code, and full output visible after completion; on failure show output verbatim and keep the list unchanged. On success refresh installed list and versions.
- Packages install into `/root/.local` via user site, survive runtime bundle reinstall, and are visible to `python3` started in Console and script runs.

### State, files, and ViewModel placement

- Add a dedicated `QPythonViewModel` (`AndroidViewModel`) scoped to the activity for QPython-specific state: active tab, scripts directory/browser state, editor buffer/dirty flag, pip form/last output/running state, installed package list, version strings. It persists across leaving and reopening the Home tool for the app-process lifetime (only process death resets it). It creates/uses `RuntimeInstaller(application)`; stack install/installed state remains in `MainViewModel` and is passed in.
- Pure logic lives in small Kotlin files under `com.jarves.mh.qpython` with no Android dependencies:
  - `QPythonPaths`: host root/guest mapping, mount specs, guest cwd/script path mapping, script name/path validation.
  - `QPythonPip`: requirement validation, package-name validation, pip command argv builders, `pip list --format=json` parser.
  - `QPythonEnv`: QPython environment map additions and mount-point list.
- UI lives in new files under `ui/qpython/` (`QPythonScreen.kt`, plus console/scripts/packages composables) instead of adding hundreds of lines to `PocketDevApp.kt`; `PocketDevApp` only gains `HomeTool.PYTHON`, the home tile, and the `HomeToolScreen` branch.
- PTY changes stay in `ui/PtyTerminalScreen.kt` + a small runtime helper; `RuntimeInstaller` gains only shared proot/PTY launch support and any guest command helpers needed.
- Strings: add EN + RO keys for tile/title, tabs, install prompt/progress/errors, console actions, scripts actions, package actions/log labels, permission card. Keep all user-visible text in resources.

## Testing and verification

### JVM unit tests (run by CI)

- `QPythonPathsTest`: host↔guest path mapping for scripts/projects, script guest command/cwd, bind mounts, traversal/name rejection, `.py` suffix behavior, path containment.
- `QPythonPipTest`: requirement validation (valid/invalid/option/whitespace), uninstall name validation, argv builders for install/uninstall/upgrade pip, JSON list parsing including malformed JSON, merging all-packages + user-site lists into System/user entries and uninstall eligibility.
- `QPythonEnvTest`: env contains `PYTHONUNBUFFERED=1`, `PIP_USER=1`, `PIP_BREAK_SYSTEM_PACKAGES=1`, `PYTHONUSERBASE=/root/.local`, PATH prefix `/root/.local/bin`, and does not strip existing env.
- Existing `I18nGuardTest` covers EN/RO parity for new strings automatically.

### CI and device verification (GitHub Actions → adb)

1. Push a feature branch; `dany-debug-apk.yml` runs both debug unit-test tasks and builds the online debug APK artifact; install via adb on `emulator-5554` (`com.jarves.mh`).
2. Fresh Python stack state (or remove/reinstall `DevStack.PYTHON`): opening Home → Python shows the install card; installing succeeds through the existing bundle path; versions render.
3. Console: open, run `print(1+1)`, `input("x?")`, interrupt a `while True: pass` with Ctrl+C, Restart, switch tabs and return (session still alive). Verify both `/qpython` and `/sdcard/qpython` paths resolve inside Python.
4. Scripts: existing `/sdcard/qpython/scripts3` and `projects3` files appear without copying; create a new `.py` file, edit, save, run a script that prints, reads `input()`, writes a file in its folder, and imports a pip package; output shows in the Console session; rename/delete work; delete test files afterward.
5. Packages: install `six` (pure Python) and `requests` (with dependencies); verify `python3 -c "import six, requests"` in Console and in a script; `pip list` includes them as user-site entries; system packages such as system `pip`/`setuptools` are marked System without Uninstall; uninstall removes the user packages; `Upgrade pip` succeeds or reports output; log shows command output. Confirm packages live under `/root/.local` (persist across Python bundle reinstall if tested).
6. Regression: workspace project terminal and global Quick Terminal still open bash login, show `/workspace`, accept input; no leftover guest/orphan processes or adb forwards after tests.
7. Confirm EN and RO strings both display correctly (app locale switch if available in settings/device).

## Builder-review decisions

- Packages list merges all interpreter packages with user-site packages; system-only packages are marked System and cannot be uninstalled; only `/root/.local` packages get Uninstall.
- For the `qpython` slug, bash quick commands are hidden, New session creates another `python3 -i` session (`Console N`), and chips show spec titles; workspace/global terminal stays unchanged.
- Restart targets the currently selected session and recreates it from its retained launch spec, so Restart on a script session reruns that script in place.
- `QPythonViewModel` keeps selected tab, browser folder, editor buffer/dirty state, pip log and package list across leaving and reopening the Python surface for the app-process lifetime.

## Open items left to implementation

- Exact Compose layout/spacing and file split inside `ui/qpython/`; whether script list shows a root toggle or two section headers.
- Exact live-output implementation for pip (poll output file vs append on completion) as long as output is readable and failures are verbatim.
- Whether to expose convenience buttons beyond the required Restart/Install/Uninstall/Upgrade pip/Run/Save/New/Delete/Rename (e.g. clear log) — only if they fit without scope creep.
- Exact helper signatures for shared proot/PTY argv construction, provided `RuntimeInstaller.process()` behavior and existing terminal sessions stay unchanged.
