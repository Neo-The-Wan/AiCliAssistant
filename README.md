<p align="center">
  <img src="src/main/resources/META-INF/pluginIcon.svg" width="120" alt="AI CLI Assistant plugin icon">
</p>

# AI CLI Assistant for JetBrains IDEs

[![IntelliJ Platform](https://img.shields.io/badge/IntelliJ%20Platform-2026.3-blue)](https://plugins.jetbrains.com/docs/intellij/welcome.html)
[![Java 25](https://img.shields.io/badge/Java-25-orange)](https://openjdk.org/projects/jdk/25/)
[![Maven](https://img.shields.io/badge/Build-Maven-C71A36)](pom.xml)
[![License: MIT](https://img.shields.io/badge/License-MIT-green)](LICENSE)

A JetBrains plugin that bridges the [Antigravity CLI](https://github.com/google-antigravity/antigravity-cli) (`agy`) and [Copilot CLI](https://github.com/github/copilot-cli) (`copilot`) with JetBrains IDEs (IntelliJ IDEA, Rider, PhpStorm, WebStorm, PyCharm, GoLand, etc.), giving the agent live interactive context and IDE actions beyond JetBrains' built-in MCP server.

> **Not an official Google or GitHub extension.** Independent third-party plugin running `agy` or `copilot` in an IDE terminal on IntelliJ Platform 2026.3 (`263.*`) with no JetBrains AI dependency.

## Features

The plugin exposes sixteen complementary MCP tools to `agy` and `copilot` (see [`IdeToolSchemas.java`](src/main/java/org/xutil/aicli/service/tools/IdeToolSchemas.java) and [`IdeToolConstants.java`](src/main/java/org/xutil/aicli/service/tools/IdeToolConstants.java) for exact limits and schemas):

| Tool                        | Purpose                                                                                                                                                                                                                                                                                                                |
|-----------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `ide_find_references`       | Finds typed semantic usages across the project (excluding comments/text false positives) for a symbol at 1-based `file_path:line:column` or `symbol_name` (`Class.member` supported), returning `file_path`, `line`, and trimmed line excerpts (`path_prefix`, `scope`, `max_results`).                                |
| `ide_get_active_editor`     | Returns metadata (IDE/project, path, language, `unsaved`, 1-based cursor/multi-caret, selection, problem counts) and live in-memory content (centered or paginated via `start_line`/`end_line`, or `include_content: false`/`full`) for the active or specified open tab, including Diff/multi-pane and non-text tabs. |
| `ide_get_editor_problems`   | Returns deduplicated live in-memory diagnostics (`error`, `warning`, `all`) and up to 3 quick-fix names `[fixes: ...]` for the active tab, a specified open `file_path`, or all open tabs (`all_open`).                                                                                                                |
| `ide_get_file_symbols`      | Returns a lightweight structural outline (classes, methods, fields, and line numbers without bodies) for an open or closed `file_path` (`max_depth`).                                                                                                                                                                  |
| `ide_get_ide_status`        | Reports IDE indexing (`dumb_mode`/`indexing`), active background tasks with progress, and recent IDE notifications.                                                                                                                                                                                                    |
| `ide_get_implementations`   | Finds concrete implementations, subclasses, or overriding declarations across the project for a symbol at 1-based `file_path:line:column` or `symbol_name`, with optional `path_prefix`, `scope`, and `max_results` filters.                                                                                           |
| `ide_get_last_build_output` | Reads the active or matching Build/Sync tab tree (`failures_only` supported) and trailing or regex-filtered console output (`console_filter`, `context_lines`).                                                                                                                                                        |
| `ide_get_last_run_output`   | Reads status/exit code (omitted on Rider Unit Tests), test/run tree (`failures_only` supported), and trailing or filtered console output from UI Run/Debug/Test or Rider Unit Tests tabs.                                                                                                                              |
| `ide_get_open_editors`      | Lists open editor tabs (marking the active tab `[active]`), with language, `unsaved`, and 1-based `cursor` for text tabs, or `editor` name and `modified` for non-text tabs (`unsaved_only` supported).                                                                                                                |
| `ide_get_project_selection` | Lists selected files/directories (with VCS status), Commit `included_files` & draft message, or item labels across Project View / Rider Solution Explorer, Commit, Git/VCS, Structure, Bookmarks, Find, Problems, or focused tool windows (`view`, `max_items`).                                                       |
| `ide_get_terminal_output`   | Reads session status, `cwd`, buffer type (`alternative` for full-screen TUI), and trailing or regex-filtered output from an open non-AI-CLI IDE Terminal tab (`tab_name`, `max_lines`, `console_filter`, `context_lines`).                                                                                             |
| `ide_get_vcs_diff`          | Returns a bounded unified diff from the active Diff editor, selected VCS changes, Commit checked files, a named changelist, or working-tree changes (`source`, `file_path`, `changelist_name`, `max_lines`).                                                                                                           |
| `ide_go_to_definition`      | Resolves declaration/definition location(s) for a symbol at 1-based `file_path:line:column` or `symbol_name` without opening a tab (`max_results`).                                                                                                                                                                    |
| `ide_navigate_to`           | Opens a file (refreshing VFS if needed), unfolds covering folds, and moves the caret to 1-based `line`/`column` or highlights up to `selection_end_line`/`selection_end_column`.                                                                                                                                       |
| `ide_refresh_files`         | Synchronizes IDE VFS with disk for the project root or specified `paths` (refreshing the immediate parent dir for new/deleted files).                                                                                                                                                                                  |
| `ide_save_all`              | Saves modified IDE buffers to disk (scoped to the targeted project) and lists saved paths plus any `unsaved_remaining`.                                                                                                                                                                                                |

All sixteen tools accept an optional `project_path` parameter (root, subpath, or project name) when multiple projects are open, and return `isError: true` on invalid arguments or lookup/operational failures.

- **Open AI CLI** (toolbar split button, *Find Action*, or Keymap): opens or focuses the live *AI CLI (`agy`)* / *AI CLI (`copilot`)* terminal tab for the default backend, with a toolbar dropdown to launch either CLI directly (*Open AI CLI (`agy`)* / *Open AI CLI (`copilot`)*) or switch the default (clicks debounced over 1 s; wrapped in a login interactive shell on macOS/Linux for `bash`/`zsh`/`fish`; Copilot CLI passes `--allow-all-mcp-server-instructions`). Tabs are not persisted across IDE restarts. If JetBrains' built-in MCP Server plugin is stopped or disabled, a one-time notification offers quick links to enable it.
- **Ask AI CLI** (context submenu & *Find Action* / Keymap): right-click in an editor (including Diffs), Project View / Rider Solution Explorer, Commit/Changes (including Git Staging Area), Git Log / Compare Branches (`VcsChanges`), or a Build/Run/Test console or tree (including Services consoles and Rider *Unit Tests*) to send one-click presets (*Document*, *Explain*, *Fix*, *Review*, *Simplify*, *Test*; *Explain*, *Fix*, *Custom…* on output views) or open the *Custom…* multi-line prompt dialog (`Enter` or `Ctrl/Cmd+Enter` to send, `Shift+Enter` for newline, with a per-prompt CLI selector that defaults to the configured backend without changing it). Prompts inject straight into the active tab (coalesced in FIFO order during startup) or launch a new `agy --prompt-interactive` / `copilot -i` session.

## Requirements

- JetBrains IDE on IntelliJ Platform 2026.3 (`263.*` — IntelliJ IDEA, Rider, PhpStorm, WebStorm, PyCharm, GoLand, RustRover, …).
- Antigravity CLI (`agy`) and/or Copilot CLI (`copilot`) installed locally (auto-detected or configured in Settings).
- macOS, Linux, or Windows (uses the JDK's loopback HTTP server with no external bridge processes).
- Maven 3.8+ (only required when [building from source](#building-from-source)).
- *(Recommended)* JetBrains' built-in **MCP Server** plugin (`com.intellij.mcpServer`) enabled for workspace-wide symbol/text/file search, refactoring, and project-wide inspections alongside this plugin's live IDE tools.

## Installation

### Custom Plugin Repository (recommended)

1. In the IDE: **Settings → Plugins → ⚙ → Manage Plugin Repositories…**
2. Click **+** and add the repository URL:
   ```
   https://raw.githubusercontent.com/Neo-The-Wan/AiCliAssistant/master/updatePlugins.xml
   ```
3. Click **OK** to save.
4. Open the **Marketplace** tab, search for **AI CLI Assistant**, click **Install**, and restart the IDE when prompted.

Subsequent updates published to [`updatePlugins.xml`](updatePlugins.xml) will appear automatically in the IDE's plugin updates.

### Manual installation (from disk)

1. Download `AiCliAssistant_<version>.zip` from [GitHub Releases](https://github.com/Neo-The-Wan/AiCliAssistant/releases) or build it from source (see [Building from source](#building-from-source)).
2. In the IDE: **Settings → Plugins → ⚙ → Install Plugin from Disk…**
3. Select the ZIP and restart when prompted.

## Configuration

Open **Settings → Tools → AI CLI Assistant**:

- **Default AI CLI backend** — choose whether **Antigravity CLI (`agy`)** or **Copilot CLI (`copilot`)** is launched by default by **Open AI CLI** and **Ask AI CLI** presets (can also be switched from the toolbar dropdown, or overridden per launch/prompt via **Open AI CLI (`agy`/`copilot`)** and the **Ask AI CLI…** dialog).
- **Path to agy executable / Path to copilot executable** — leave blank to auto-detect from `PATH` and standard install directories (`~/.local/bin`, `~/.volta/bin`, `~/.npm-global/bin`, `/opt/homebrew/bin`, `/usr/local/bin` on Unix; `~/.local/bin`, `%APPDATA%\npm`, and Copilot's Windows JetBrains terminal shim on Windows, supporting `.exe`, `.cmd`, `.bat`, `.com`). Explicit paths expand leading `~/`, strip surrounding quotes, and are validated strictly without falling back to `PATH`.
- **Always open a new tab** — off by default (toolbar click focuses an existing live *AI CLI* tab for the target backend); when on, each toolbar click spawns a new session while *Ask AI CLI* still reuses an active tab.
- **Auto-approve tool calls (skip permission prompts)** — **off by default.** Passes `--dangerously-skip-permissions` (`agy`) or `--allow-all` (`copilot`) only for sessions started from this IDE (explicit `deny` rules remain blocked).
- **Sync JetBrains MCP Server config** — **on by default.** Keeps the IDE's built-in JetBrains MCP server entry (`jetbrains-<ide>`, e.g. `jetbrains-intellij`, `jetbrains-rider`) aligned with its active port in `~/.gemini/config/mcp_config.json` (`streamable-http`) and `~/.copilot/mcp-config.json` / `$COPILOT_HOME/mcp-config.json` (`http`, JSONC-aware) for each configured/present CLI, and removes plain session-managed entries when disabled, stopped, or on IDE exit.
- **Response language** — **Auto** by default (`Auto`, `Dutch`, `English`, `French`, `German`). Explicit languages apply immediately to *Ask AI CLI* prompts and to new sessions via MCP `initialize` instructions.
- **Keyboard shortcut** — unbound by default; configure *Open AI CLI*, *Ask AI CLI…*, or *AI CLI: …* presets in **Settings → Keymap**.
- **Compatibility and reflection checks** — collapsible diagnostic panel (auto-expands if an internal IDE integration degrades) reporting live status for JetBrains MCP reflection, *Changes*/*Compare Branches* hooks, and *Services* console unwrapping.

## Usage

1. Open a project and the file you want the CLI (`agy` or `copilot`) to inspect.
2. Click the **Open AI CLI** toolbar button (top-right) or run **Open AI CLI** from *Find Action* (`⇧⌘A` / `Ctrl+Shift+A`).
3. Ask about your code in the `AI CLI (agy)` / `AI CLI (copilot)` terminal tab — the CLI queries the plugin's MCP tools automatically.
4. Or right-click in an editor, Project View / Solution Explorer, Commit/Changes, Git Log / Compare Branches, or Build/Run/Test console/tree and pick a preset or *Custom…* under **Ask AI CLI**.

Starter prompt: *"What file am I looking at? Use `ide_get_active_editor`."*

## How it works

On project open, `AiCliStartupActivity` initializes `AiCliAssistantService`:

1. Starts a loopback Streamable HTTP JSON-RPC 2.0 server on `http://127.0.0.1:<random>/mcp` (supporting MCP `2024-11-05`, `2025-03-26`, and `2025-06-18`, validating `Host`/`Origin` loopback headers, requiring a per-session `Authorization: Bearer` token, and enforcing a 1 MiB request cap).
2. Registers `mcpServers.<ideKey>-aicli` (e.g. `jetbrains-intellij-aicli` or `jetbrains-rider-aicli`) for each CLI that is selected, installed/configured, or already has a config directory:
    - `~/.gemini/config/mcp_config.json` (`type: "streamable-http"`, `serverUrl`, Bearer header, 16 tools marked `"eager": true`).
    - `~/.copilot/mcp-config.json` or `$COPILOT_HOME/mcp-config.json` (`type: "http"`, `url`, Bearer header, `"tools": ["*"]`, accepting JSONC comments/trailing commas on read; rewrites emit standard JSON and comments-only files are left untouched).
    - `BuiltinMcpSyncService` monitors JetBrains' built-in MCP server via `JetBrainsMcpChecker` / `JetBrainsMcpReflector` and keeps its port aligned in those configs.
3. Routes tool calls across open projects via optional `project_path` (reporting ambiguous duplicate names), falling back to an unambiguous absolute `file_path`/`path_prefix`/`paths` match, the single open project, or the focused project (and listing any `other_open_projects` when multiple projects are open).

On IDE shutdown, plugin entries (and plain session-registered built-in entries) are cleaned up safely via file locks.

```
┌──────────────────────────┐  HTTP / streamable-http (POST /mcp)  ┌─────────────────┐
│ agy / copilot (terminal) │ ───────────────────────────────────► │ Plugin MCP svr  │
│                          │ ◄─────────────────────────────────── │ (in JetBrains)  │
└──────────────────────────┘                                      └─────────────────┘
```

## Where things live

| Path                                    | Purpose                                                                                                                              |
|-----------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------|
| `~/.gemini/config/mcp_config.json`      | Antigravity CLI MCP config (`<ideKey>-aicli` + synced built-in JetBrains entry).                                                     |
| `~/.gemini/config/mcp_config.json.lock` | Cross-process lock file for concurrent IDE instances updating `mcp_config.json` (next to the resolved target when symlinked).        |
| `~/.copilot/mcp-config.json`            | Copilot CLI MCP config (or `$COPILOT_HOME/mcp-config.json`; `<ideKey>-aicli` + synced built-in entry).                               |
| `~/.copilot/mcp-config.json.lock`       | Cross-process lock file (or `$COPILOT_HOME/mcp-config.json.lock`, next to the resolved target when symlinked) for `mcp-config.json`. |
| `~/.gemini/antigravity-cli/cli.log`     | `agy` CLI log for diagnosing MCP traffic.                                                                                            |
| `~/.copilot/logs/`                      | `copilot` CLI process logs.                                                                                                          |
| IDE `idea.log`                          | Plugin logs (`AiCliAssistantService`: listening port and lifecycle events).                                                          |

## Troubleshooting

- **"JetBrains MCP Server is not active" / "plugin is unavailable"** — Click **Open MCP Server Settings…** or **Open Plugins…** in the notification to enable it (the CLI still works without it using this plugin's 16 live IDE tools).
- **"`agy`/`copilot` executable not found" or invalid** — Click **Configure…** (or open **Settings → Tools → AI CLI Assistant**) to set a valid path or clear the field to auto-detect.
- **CLI says it has no visibility into your IDE** — Confirm the plugin is enabled, check `idea.log` for `MCP server listening on http://127.0.0.1:<port>/mcp`, and verify a `jetbrains-*-aicli` entry exists in `~/.gemini/config/mcp_config.json` or `~/.copilot/mcp-config.json`.
- **`Connection refused` on startup** — The IDE exited while the CLI stayed open; quit the CLI and relaunch from **Open AI CLI**.
- **Corrupted `mcp_config.json` / `mcp-config.json`** — Fix the invalid JSON/JSONC or delete the file and restart the IDE to regenerate it.

## Building from source

### Prerequisites

- JDK 25 (Temurin, Zulu, or IDE bundled JBR).
- Maven 3.8+.
- Local IntelliJ IDEA 2026.3 matching `intellij.sdk.dir` in `pom.xml` (default `C:/IntelliJ`; override with `-Dintellij.sdk.dir=/path/to/idea`).

### Steps

```bash
mvn clean package                  # builds target/AiCliAssistant_<version>.zip (default 1.0.0)
mvn clean package -Drevision=1.0.0 # explicit release version
mvn clean verify -Pverify-plugin   # also runs JetBrains Plugin Verifier against ${intellij.sdk.dir}
```

Install the generated `target/AiCliAssistant_<version>.zip` via **Settings → Plugins → ⚙ → Install Plugin from Disk…**.

### Project layout

```
src/main/
├── java/org/xutil/aicli/
│   ├── action/
│   │   ├── AiCliTerminalAllowedActionsProvider.java ← keeps Open AI CLI shortcuts active inside IDE terminals
│   │   ├── AskAiCliAction.java                      ← Custom… dialog & keymap/Find Action entry
│   │   ├── AskAiCliChangesPopupHook.java            ← hooks VcsChanges tool window tabs for branch-compare popups
│   │   ├── AskAiCliDialog.java                      ← quick-preset & multi-line custom instruction dialog
│   │   ├── AskAiCliPopupPositioner.java             ← keeps Ask AI CLI at the bottom of popup menus, hooks ChangesTree/ChangesBrowser popups & deduplicates Rider Tools
│   │   ├── AskAiCliPresetAction.java                ← direct submenu & keymap preset actions (Document/Explain/Fix/Review/Simplify/Test)
│   │   ├── AskPromptContext.java                    ← editor/selection/Project View/VCS/Build-Run-Test context & prompt builder
│   │   ├── ConsoleWrapperReflector.java             ← isolated reflective ExecutionConsole wrapper unwrapping & runtime diagnostics
│   │   ├── OpenCliBackendAction.java                ← direct Open AI CLI (agy) / (copilot) actions
│   │   ├── StartSessionAction.java                  ← default Open AI CLI keymap & primary action
│   │   └── StartSessionSplitAction.java             ← main-toolbar split button & default CLI switcher
│   ├── service/
│   │   ├── AiCliAssistantService.java               ← IDE-wide MCP server lifecycle & session coordinator
│   │   ├── AiCliNotifications.java                  ← IDE balloon notifications & quick-action links
│   │   ├── AiCliTerminalLauncher.java               ← Terminal tab open/focus/send & OS shell command builder
│   │   ├── BuiltinMcpSyncService.java               ← reactive sync for JetBrains' built-in MCP server
│   │   ├── IdeMcpTools.java                         ← MCP tool facade & tools/call dispatcher
│   │   ├── JetBrainsMcpChecker.java                 ← built-in JetBrains MCP server status, port & compatibility diagnostics
│   │   ├── JetBrainsMcpReflector.java               ← isolated reflective access to JetBrains' McpServerService
│   │   ├── McpConfigRegistry.java                   ← mcp_config.json / mcp-config.json (JSONC) registration, FileLock & atomic persistence
│   │   ├── McpJsonRpcServer.java                    ← loopback Streamable HTTP JSON-RPC/MCP server
│   │   └── tools/
│   │       ├── EditorContextTools.java              ← ide_get_active_editor, ide_get_open_editors, ide_navigate_to
│   │       ├── EditorDiagnosticsTools.java          ← ide_get_editor_problems & highlight severity reporting
│   │       ├── IdeStatusAndOutputTools.java         ← ide_get_last_build_output, ide_get_last_run_output, ide_get_ide_status
│   │       ├── IdeToolConstants.java                ← shared line, item, char & EDT timeout bounds
│   │       ├── IdeToolSchemas.java                  ← dynamic SERVER_INSTRUCTIONS & MCP JSON tool schemas
│   │       ├── ProjectSelectionTools.java           ← ide_get_project_selection across Project, Commit, Git & views
│   │       ├── ProjectToolSupport.java              ← open project resolution, EDT dispatch, VFS path helpers & bounded VFS refresh
│   │       ├── SymbolNavigationTools.java           ← ide_find_references, ide_get_file_symbols, ide_get_implementations, ide_go_to_definition
│   │       ├── TerminalOutputTools.java             ← ide_get_terminal_output via typed TerminalToolWindowTabsManager & immutable snapshots
│   │       ├── TextSliceSupport.java                ← line range slicing, console filtering, tail deduplication & HTML stripping
│   │       ├── ToolWindowOutputExtractor.java       ← Swing tree capture/filtering & console tail extraction
│   │       ├── VcsDiffTools.java                    ← ide_get_vcs_diff across Diff tabs, Commit, selection, changelist & working tree
│   │       └── WorkspaceActionTools.java            ← ide_refresh_files, ide_save_all
│   ├── settings/
│   │   ├── AiCliSettings.java                       ← persistent state, default AiCliBackend selection & agy/copilot binary resolution
│   │   └── AiCliSettingsConfigurable.java           ← Settings panel & collapsible reflection compatibility checks
│   ├── startup/AiCliStartupActivity.java            ← ProjectActivity eager-init on project open
│   ├── util/
│   │   └── JsonUtils.java                           ← shared JSON parsing helpers
│   └── vcs/
│       ├── VcsInternalFieldReflector.java           ← isolated reflective access for internal VCS UI fields lacking public APIs
│       ├── VcsPlatformBridge.java                   ← optional VCS bridge interface (with test ServiceLoader fallback)
│       └── VcsPlatformBridgeImpl.java               ← strongly-typed JetBrains Platform VCS integration
└── resources/
    ├── META-INF/
    │   ├── ai-cli-assistant-version.properties      ← filtered plugin version resource
    │   ├── ai-cli-git.xml                           ← optional Git4Idea Staging Area menu descriptor
    │   ├── ai-cli-rider.xml                         ← optional Rider Solution Explorer & Unit Tests menu descriptor
    │   ├── ai-cli-vcs.xml                           ← optional VCS module descriptor, VcsPlatformBridge service & VCS/Git Log menus
    │   ├── plugin.xml                               ← filtered plugin manifest
    │   └── pluginIcon.svg                           ← plugin icon
    └── icons/                                       ← toolbar icon
src/test/
├── java/org/xutil/aicli/                            ← JUnit 6 unit tests (action, service, service/tools, settings, util, vcs)
└── resources/META-INF/services/
    └── org.xutil.aicli.vcs.VcsPlatformBridge        ← ServiceLoader registration for headless unit tests
src/assembly/
└── plugin-zip.xml                                   ← Maven assembly descriptor
LICENSE
pom.xml
updatePlugins.xml                                    ← JetBrains custom plugin repository descriptor
```

## Known limitations

- **WSL2 on Windows.** When running the JetBrains IDE on Windows against a WSL2 project (`\\wsl.localhost\<distro>\...`), the plugin cannot launch a Linux `agy`/`copilot` binary inside WSL2 via `wsl.exe` (nor run Windows `.cmd`/`.bat` wrappers on a UNC working directory). Run the IDE locally inside WSL2 via WSLg instead (JetBrains Gateway / Remote Development split sessions are untested).
- **No automatic context push.** The IDE does not push editor or selection changes mid-conversation; the CLI pulls state over MCP on demand, or you can inject updated context via **Ask AI CLI**.
- **Multi-project & same-IDE instances.** Each IDE product shares one `<ideKey>-aicli` entry (multiple open projects are disambiguated via `project_path`). Two separate processes of the **same** IDE product overwrite that shared key; if the newer process exits and removes it, any remaining instance re-registers itself on the next **Open AI CLI** / **Ask AI CLI** action.
