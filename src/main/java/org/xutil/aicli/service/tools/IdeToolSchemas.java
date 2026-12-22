package org.xutil.aicli.service.tools;

import com.google.gson.*;
import org.jetbrains.annotations.*;
import org.xutil.aicli.settings.*;
import org.xutil.aicli.settings.AiCliSettings.*;

import java.util.*;

import static org.xutil.aicli.service.tools.IdeToolConstants.*;

/**
 * Static and IDE-profile-aware MCP server instructions and JSON Schema definitions for all exposed IDE tools.
 */
public final class IdeToolSchemas {

  private enum IdeProfile {
    INTELLIJ,
    RIDER,
    GENERIC;

    static @NotNull IdeProfile fromProductCode(@Nullable String productCode) {
      if (productCode == null || productCode.isBlank()) {
        return GENERIC;
      }
      return switch (productCode.trim().toLowerCase(Locale.ROOT)) {
        case "rd" -> RIDER;
        case "ic", "ie", "iu" -> INTELLIJ;
        default -> GENERIC;
      };
    }
  }

  private static final Map<IdeProfile, String> SERVER_INSTRUCTIONS_BY_PROFILE = createServerInstructionsByProfile();
  private static final Map<IdeProfile, List<JsonObject>> TOOL_DEFINITIONS_BY_PROFILE = createToolDefinitionsByProfile();

  /**
   * Default generic MCP server instructions template used when {@link ResponseLanguage#AUTO} is active
   * and no IDE-specific profile is supplied.
   */
  public static final String SERVER_INSTRUCTIONS = SERVER_INSTRUCTIONS_BY_PROFILE.get(IdeProfile.GENERIC);

  /**
   * Returns the base MCP server instructions template tailored to {@code productCode} and naming both
   * this companion server and the paired default built-in JetBrains MCP server key when known.
   *
   * @param productCode JetBrains product code (for example {@code "iu"} or {@code "rd"}), or {@code null}
   * @return IDE-tailored base instructions, falling back to generic cross-IDE wording
   */
  public static @NotNull String serverInstructions(@Nullable String productCode) {
    if (productCode == null || productCode.isBlank()) {
      return SERVER_INSTRUCTIONS_BY_PROFILE.get(IdeProfile.GENERIC);
    }
    return buildInstructionsForProfile(
        IdeProfile.fromProductCode(productCode),
        resolveCompanionServerLabel(productCode),
        resolveBuiltinServerLabel(productCode)
    );
  }

  /**
   * Builds the MCP {@code initialize} system instructions using the generic cross-IDE template, appending
   * a response-language directive when {@code responseLanguage} is set to an explicit language rather than
   * {@link ResponseLanguage#AUTO}.
   *
   * @param responseLanguage configured response language preference, or {@code null}
   * @return effective MCP server instructions
   */
  public static @NotNull String buildServerInstructions(@Nullable ResponseLanguage responseLanguage) {
    return buildServerInstructions(null, responseLanguage);
  }

  /**
   * Builds the MCP {@code initialize} system instructions tailored to {@code productCode}, appending
   * a response-language directive when {@code responseLanguage} is set to an explicit language rather than
   * {@link ResponseLanguage#AUTO}.
   *
   * @param productCode      JetBrains product code (for example {@code "iu"} or {@code "rd"}), or {@code null}
   * @param responseLanguage configured response language preference, or {@code null}
   * @return effective MCP server instructions
   */
  public static @NotNull String buildServerInstructions(
      @Nullable String productCode,
      @Nullable ResponseLanguage responseLanguage
  ) {
    String base = serverInstructions(productCode);
    String promptLanguage = responseLanguage != null ? responseLanguage.promptLanguage() : null;
    if (promptLanguage == null) {
      return base;
    }
    return base + "\n\nLanguage: Always respond in " + promptLanguage + ", regardless of the language of the user's prompt.";
  }

  /**
   * Immutable, alphabetically sorted list of generic MCP tool descriptor objects.
   *
   * <p>The list itself is unmodifiable; callers needing isolated mutable Gson objects should use
   * {@link #toolDefinitions(String)}, which returns deep copies.
   */
  public static final List<JsonObject> TOOL_DEFINITIONS = TOOL_DEFINITIONS_BY_PROFILE.get(IdeProfile.GENERIC);

  /**
   * Returns an immutable, alphabetically sorted list of detached MCP tool descriptor copies tailored to {@code productCode}.
   *
   * @param productCode JetBrains product code (for example {@code "iu"} or {@code "rd"}), or {@code null}
   * @return IDE-tailored immutable list of deep-copied tool definitions
   */
  public static @NotNull List<JsonObject> toolDefinitions(@Nullable String productCode) {
    return TOOL_DEFINITIONS_BY_PROFILE.get(IdeProfile.fromProductCode(productCode)).stream()
        .map(JsonObject::deepCopy)
        .toList();
  }

  /**
   * Immutable, alphabetically sorted list of MCP tool names exposed by this plugin.
   */
  public static final List<String> TOOL_NAMES = TOOL_DEFINITIONS.stream()
      .map(t -> t.get("name").getAsString())
      .toList();

  private IdeToolSchemas() {
  }

  private static Map<IdeProfile, String> createServerInstructionsByProfile() {
    EnumMap<IdeProfile, String> map = new EnumMap<>(IdeProfile.class);
    for (IdeProfile profile : IdeProfile.values()) {
      map.put(profile, buildInstructionsForProfile(profile, "`*-aicli`", "JetBrains' built-in MCP"));
    }
    return Collections.unmodifiableMap(map);
  }

  private static String resolveCompanionServerLabel(@Nullable String productCode) {
    if (productCode == null || productCode.isBlank()) {
      return "`*-aicli`";
    }
    return "`" + AiCliSettings.defaultAssistantMcpServerName(productCode) + "`";
  }

  private static String resolveBuiltinServerLabel(@Nullable String productCode) {
    if (productCode == null || productCode.isBlank()) {
      return "JetBrains' built-in MCP";
    }
    String key = AiCliSettings.defaultBuiltinMcpServerName(productCode);
    String owner = IdeProfile.fromProductCode(productCode) == IdeProfile.RIDER
        ? "Rider's built-in MCP"
        : "JetBrains' built-in MCP";
    return "`" + key + "` (" + owner + ")";
  }

  private static Map<IdeProfile, List<JsonObject>> createToolDefinitionsByProfile() {
    EnumMap<IdeProfile, List<JsonObject>> map = new EnumMap<>(IdeProfile.class);
    for (IdeProfile profile : IdeProfile.values()) {
      map.put(profile, createToolDefinitions(profile));
    }
    return Collections.unmodifiableMap(map);
  }

  private static String buildInstructionsForProfile(
      IdeProfile profile,
      String companionServerLabel,
      String builtinServerLabel
  ) {
    String selectionViews = switch (profile) {
      case INTELLIJ -> "Project View";
      case RIDER -> "Rider Solution Explorer";
      case GENERIC -> "Project View / Solution Explorer";
    };
    String problemsFallback = switch (profile) {
      case RIDER -> "Rider's `get_file_problems` or `get_project_problems`";
      case INTELLIJ, GENERIC -> "JetBrains' `get_file_problems`";
    };
    String buildRuleTarget = switch (profile) {
      case INTELLIJ -> "re-running a build or calling `build_project`";
      case RIDER -> "re-running a build or calling `build_solution_start` (then `build_solution_state`)";
      case GENERIC -> "re-running a build via CLI or JetBrains' built-in MCP";
    };
    String runRuleTarget = switch (profile) {
      case RIDER -> "re-running or calling `execute_run_configuration` or `test_run_start` (then `test_run_state`)";
      case INTELLIJ, GENERIC -> "re-running or calling `execute_run_configuration`";
    };
    return """
        Scope split: Use THIS server (%s) for live IDE state (editors, selection, open-tab problems,
        build/run/terminal output, VCS diffs, VFS save/refresh, PSI symbols — compact key/value text); use %s
        for workspace search (`search_*`), closed-file reads/edits, refactoring, and running configs.
        
        Multi-project: Pass `project_path` (root, subpath, or name) or omit to target the focused
        project (or the project matching an absolute `file_path`/`path_prefix`/`paths`).
        
        Routing priority:
        1. On-screen & implicit context: Call `ide_get_active_editor` for on-screen context ("this code",
           "the selection", "this file", "this diff") before asking, reading disk, or calling `read_file`.
           Call `ide_get_project_selection` for items selected in %s, Commit, Git/VCS, Structure,
           Bookmarks, Find, or Problems ("these files", "this package", "this module", "selected in Commit"),
           AND when `open_editors: 0` or the prompt implies a current IDE/branch scope without naming files,
           before workspace-wide scans (for current-branch/local changes, call `ide_get_vcs_diff` first, then
           scope `git status`/`git diff` to the selected module/folder paths).
        2. Disk sync: If `ide_get_active_editor` or `ide_get_open_editors` (`unsaved_only: true`) shows
           unsaved buffers, call `ide_save_all` before shell/git, disk tools, or built-in MCP analysis.
           After modifying, creating, or deleting files via CLI/git, call `ide_refresh_files` so VFS updates.
        3. Diagnostics & status: Call `ide_get_editor_problems` for live in-memory errors/warnings and
           quick-fix names in open tabs (for closed files, open with `ide_navigate_to` first or use %s).
           Use `ide_get_ide_status` when indexing (`dumb_mode`), tasks, or notifications make results incomplete.
        4. Build, run, terminal & VCS: For recent compile/sync or test/run failures, call `ide_get_last_build_output`
           before %s and `ide_get_last_run_output` before %s; call `ide_get_terminal_output` to read an
           already-open non-AI-CLI IDE Terminal tab (e.g. running dev server or logs) — if one of these views has
           no matching tab, check the other two before re-running or calling `execute_terminal_command`; call
           `ide_get_vcs_diff` before shell `git diff` for the active Diff tab, Commit checked files, selected VCS
           changes, or working-tree edits.
        5. Symbols & navigation: Use `ide_go_to_definition`, `ide_get_implementations`, `ide_find_references`,
           and `ide_get_file_symbols` (open or closed) before `search_symbol`/`search_text` or `read_file`,
           and before falling back to shell grep/rg; use `ide_navigate_to` to open/jump to a file/line/selection in the IDE."""
        .formatted(companionServerLabel, builtinServerLabel, selectionViews, problemsFallback, buildRuleTarget, runRuleTarget);
  }

  private static List<JsonObject> createToolDefinitions(IdeProfile profile) {
    String serverOwner = profile == IdeProfile.RIDER ? "Rider's" : "JetBrains'";
    String problemsFallback = switch (profile) {
      case INTELLIJ -> "JetBrains' `get_file_problems` or `lint_files`";
      case RIDER -> "Rider's `get_file_problems`, `lint_files`, or `get_project_problems`";
      case GENERIC -> "JetBrains' `get_file_problems`";
    };
    String buildFollowUp = switch (profile) {
      case INTELLIJ -> "Use before re-running a build or calling JetBrains' `build_project` when asked about a recent\n"
          + "compilation or Maven/Gradle sync failure. If no build tab is present, check `ide_get_last_run_output` or `ide_get_terminal_output`.";
      case RIDER -> "Use before re-running a build or calling Rider's `build_solution_start` (then `build_solution_state`) when asked about a recent\n"
          + "solution compilation or sync failure. If no build tab is present, check `ide_get_last_run_output` or `ide_get_terminal_output`.";
      case GENERIC -> "Use before re-running a build via CLI or JetBrains' built-in MCP when asked about a recent\n"
          + "compilation or build/sync failure. If no build tab is present, check `ide_get_last_run_output` or `ide_get_terminal_output`.";
    };
    String runTabScope = switch (profile) {
      case RIDER -> """
          Reads tab name, process status/exit code (omitted on Rider Unit Tests), available tabs,
          test/run tree (up to %d nodes, depth %d), and trailing console output (up to %d chars) from
          the active/most recent Run/Debug/Test or Unit Tests tab.""".formatted(
          MAX_OUTPUT_TREE_NODES, MAX_OUTPUT_TREE_DEPTH, MAX_CONTENT_CHARS
      );
      case INTELLIJ, GENERIC -> """
          Reads tab name, process status/exit code, available tabs, test/run tree (up to %d nodes, depth %d),
          and trailing console output (up to %d chars) from the active/most recent Run/Debug/Test tab.""".formatted(
          MAX_OUTPUT_TREE_NODES, MAX_OUTPUT_TREE_DEPTH, MAX_CONTENT_CHARS
      );
    };
    String runFollowUp = switch (profile) {
      case RIDER -> "Use before re-running or calling Rider's `execute_run_configuration` or `test_run_start` (then `test_run_state`) when asked\n"
          + "about a recent test failure or run error. If no run tab is present, check `ide_get_last_build_output` or `ide_get_terminal_output`.";
      case INTELLIJ, GENERIC -> "Use before re-running or calling JetBrains' `execute_run_configuration` when asked about a recent\n"
          + "test failure or run error. If no run tab is present, check `ide_get_last_build_output` or `ide_get_terminal_output`.";
    };
    String selectionViews = switch (profile) {
      case INTELLIJ -> "Project View";
      case RIDER -> "Rider Solution Explorer";
      case GENERIC -> "Project View / Solution Explorer";
    };
    List<JsonObject> list = new ArrayList<>(List.of(
        tool("ide_find_references", """
                Finds typed semantic usages across the project (excluding comments/text false positives) for a symbol
                at 1-based `file_path:line:column` or `symbol_name`, returning `file_path`, `line`, and trimmed line excerpts.
                
                Check `ide_get_ide_status` if indexing (`dumb_mode`), or fall back to %s `search_text`.""".formatted(serverOwner),
            schema(List.of(),
                Map.entry("project_path", projectPathProp("an absolute file_path or path_prefix")),
                Map.entry("file_path", prop("string", "Target file path (relative or absolute); required with line/column, optional filter with symbol_name.")),
                Map.entry("line", intMinProp(1, "1-based line number (requires file_path).")),
                Map.entry("column", intMinProp(1, "1-based column number (requires file_path and line; defaults to first token on line).")),
                Map.entry("symbol_name", prop("string", "Short symbol name or 'Class.member' to search usages for when line/column are omitted.")),
                Map.entry("path_prefix", prop("string", "Optional path prefix filter (e.g. 'src/main') to narrow usages.")),
                Map.entry("scope", enumProp("all", List.of("all", "production", "tests"), "Reference scope: 'all', 'production', or 'tests'.")),
                Map.entry("max_results", intProp(DEFAULT_SYMBOL_RESULTS, 1, MAX_SYMBOL_RESULTS, "Max references to return (max " + MAX_SYMBOL_RESULTS + ")."))
            )),

        tool("ide_get_active_editor", """
                Returns metadata (IDE/project, path, language, `unsaved`, 1-based cursor/multi-caret up to %d,
                error/warning counts, selection up to %d chars) and live in-memory content (up to %d chars,
                centered on cursor/selection by default) for the active editor or an open `file_path` tab
                without changing focus. Extracts Diff/multi-pane text panes (`pane_writable`/`in_local_fs`) or
                non-text tab metadata (`editor_type`, `editor_name`, `modified`).
                
                Call BEFORE asking the user, reading disk, or calling %s `read_file` for on-screen context
                ("this code", "this file", "this diff", "explain/review/refactor/fix this"), or pass a `file_path` from
                `ide_get_open_editors` (unnamed buffers require active focus). If no editor is open/active, call
                `ide_get_project_selection` to check for a selected module, folder, or VCS item before scanning the
                workspace. Call `ide_save_all` before shell/disk tools or %s MCP analysis if `unsaved: true`.""".formatted(MAX_CARETS_REPORTED, MAX_SELECTION_CHARS, MAX_CONTENT_CHARS, serverOwner, serverOwner),
            schema(List.of(),
                Map.entry("project_path", projectPathProp("an absolute file_path")),
                Map.entry("file_path", prop("string", "Open tab path (relative or absolute) to inspect without changing focus; omit for active editor.")),
                Map.entry("max_lines", intProp(DEFAULT_EDITOR_MAX_LINES, 1, MAX_ALLOWED_LINES, "Max content lines when full=false (max " + MAX_ALLOWED_LINES + "; split across Diff/multi-pane panes).")),
                Map.entry("start_line", intMinProp(1, "1-based start line for explicit pagination instead of cursor centering.")),
                Map.entry("end_line", intMinProp(1, "1-based inclusive end line (returned span capped at max_lines unless full=true).")),
                Map.entry("include_content", boolProp(true, "Include file content; set false for metadata, cursor/selection, and problem counts only.")),
                Map.entry("full", boolProp(false, "Return full file or start_line..end_line span up to " + MAX_CONTENT_CHARS + " chars."))
            )),

        tool("ide_get_editor_problems", """
                Returns deduplicated live in-memory diagnostics (errors, warnings, weak warnings, up to 3
                quick-fix names `[fixes: ...]`) for the active editor (including Diff/multi-pane), an open
                `file_path`, or all open tabs (`all_open: true`).
                
                Prefer over %s `get_file_problems` for on-screen or unsaved edits. Reads in-memory
                highlights only (closed `file_path` fails with `isError: true`; open via `ide_navigate_to`
                first or use %s).""".formatted(serverOwner, problemsFallback),
            schema(List.of(),
                Map.entry("project_path", projectPathProp("an absolute file_path when all_open=false")),
                Map.entry("file_path", prop("string", "Open file path (relative or absolute); omit for active editor.")),
                Map.entry("all_open", boolProp(false, "Aggregate across all open editor tabs (ignores file_path; excludes closed files).")),
                Map.entry("severity", severityProp()),
                Map.entry("start_line", intMinProp(1, "1-based minimum diagnostic line filter (applied per file).")),
                Map.entry("end_line", intMinProp(1, "1-based maximum diagnostic line filter (>= start_line; applied per file).")),
                Map.entry("max_items", intProp(DEFAULT_PROBLEMS_MAX_ITEMS, 1, MAX_PROBLEMS_ALLOWED_ITEMS, "Max diagnostics to return (max " + MAX_PROBLEMS_ALLOWED_ITEMS + ")."))
            )),

        tool("ide_get_file_symbols", """
                Returns a lightweight outline (classes, methods, fields, and line numbers without bodies) for an open or
                closed `file_path`. Use to inspect large files compactly before `ide_get_active_editor` or %s `read_file`.""".formatted(serverOwner),
            schema(List.of("file_path"),
                Map.entry("project_path", projectPathProp("an absolute file_path")),
                Map.entry("file_path", prop("string", "Target file path (relative or absolute).")),
                Map.entry("max_depth", intProp(MAX_FILE_SYMBOL_DEPTH, 1, MAX_FILE_SYMBOL_DEPTH, "Max outline nesting depth (1 = top-level symbols only, max " + MAX_FILE_SYMBOL_DEPTH + ")."))
            )),

        tool("ide_get_ide_status", """
                Reports IDE indexing state (`dumb_mode`/`indexing`), active background tasks with progress,
                and recent IDE notifications (newest first, up to %d chars each).
                
                Call when inspections, diagnostics, or symbol lookups look incomplete, or to check running
                sync/IDE tasks.""".formatted(MAX_NOTIFICATION_CONTENT_CHARS),
            schema(List.of(),
                Map.entry("project_path", projectPathProp()),
                Map.entry("max_notifications", intProp(DEFAULT_NOTIFICATIONS_MAX_ITEMS, 1, MAX_NOTIFICATIONS_ALLOWED_ITEMS, "Max recent notifications to include (max " + MAX_NOTIFICATIONS_ALLOWED_ITEMS + ")."))
            )),

        tool("ide_get_implementations", """
                Finds concrete implementations, subclasses, or overriding declarations across the project for a symbol
                at 1-based `file_path:line:column` or `symbol_name`, returning `file_path`, `line`, and trimmed line excerpts.
                
                Check `ide_get_ide_status` if indexing (`dumb_mode`), or fall back to %s `search_symbol`.""".formatted(serverOwner),
            schema(List.of(),
                Map.entry("project_path", projectPathProp("an absolute file_path or path_prefix")),
                Map.entry("file_path", prop("string", "Target file path (relative or absolute); required with line/column, optional filter with symbol_name.")),
                Map.entry("line", intMinProp(1, "1-based line number (requires file_path).")),
                Map.entry("column", intMinProp(1, "1-based column number (requires file_path and line; defaults to first token on line).")),
                Map.entry("symbol_name", prop("string", "Short symbol name or 'Class.member' to find implementations for when line/column are omitted.")),
                Map.entry("path_prefix", prop("string", "Optional path prefix filter (e.g. 'src/main') to narrow implementations.")),
                Map.entry("scope", enumProp("all", List.of("all", "production", "tests"), "Search scope: 'all', 'production', or 'tests'.")),
                Map.entry("max_results", intProp(DEFAULT_SYMBOL_RESULTS, 1, MAX_SYMBOL_RESULTS, "Max implementations to return (max " + MAX_SYMBOL_RESULTS + ")."))
            )),

        tool("ide_get_last_build_output", """
                Reads tab name, available tabs, build tree (up to %d nodes, depth %d), and trailing console
                log (up to %d chars) from the active/most recent IDE Build or Sync tab.
                
                %s""".formatted(
                MAX_OUTPUT_TREE_NODES, MAX_OUTPUT_TREE_DEPTH, MAX_CONTENT_CHARS, buildFollowUp
            ),
            tabOutputSchema(
                "Partial case-insensitive Build/Sync tab name (e.g. 'Build', 'Sync'); omit for active/most recent."
            )),

        tool("ide_get_last_run_output", """
                %s
                
                %s""".formatted(runTabScope, runFollowUp),
            tabOutputSchema(
                profile == IdeProfile.RIDER
                    ? "Partial case-insensitive Run/Debug/Test or Unit Tests tab name; omit for active/most recent."
                    : "Partial case-insensitive Run/Debug/Test tab name; omit for active/most recent."
            )),

        tool("ide_get_open_editors", """
                Lists open editor tabs (marking the active tab `[active]`): path/tab name, language, `unsaved`, and 1-based
                `cursor` for text tabs, or `editor` name and `modified` for non-text tabs (diffs, previews,
                designers).
                
                Prefer over %s `get_all_open_file_paths` to identify the active tab, dirty buffers
                (before `ide_save_all`), cursor positions, or non-text tabs. If `open_editors: 0` (when
                `unsaved_only` is false), call `ide_get_project_selection` to check what is selected in
                %s, Commit, or Git before scanning the workspace.""".formatted(serverOwner, selectionViews),
            schema(List.of(),
                Map.entry("project_path", projectPathProp()),
                Map.entry("unsaved_only", boolProp(false, "List only tabs with unsaved/modified buffers."))
            )),

        tool("ide_get_project_selection", """
                Returns selected files/directories (with VCS status like `MODIFICATION`/`NEW`/`DELETED`/`UNVERSIONED`)
                or tree/list/table labels in %s, Commit (including
                `included_files` and draft message up to %d chars), Git/VCS, Structure, Bookmarks, Find,
                Problems, or focused tool windows (NOT editor text selection).
                
                Call when the user references items selected outside an editor ("these files", "this folder",
                "this package", "this module", "selected in Commit"), or when no editor is open/active and you need
                to identify the user's current IDE scope (selected module, directory, or VCS/Commit context) before
                scanning the whole workspace. If `view="auto"` reports nothing, try `view="all"` for hidden views;
                for current-branch or local changes, call `ide_get_vcs_diff` or scope `git status`/`git diff` to
                the returned selection paths.""".formatted(selectionViews, MAX_COMMIT_MESSAGE_CHARS),
            schema(List.of(),
                Map.entry("project_path", projectPathProp()),
                Map.entry("view", stringProp("auto", "View: 'auto' (" + selectionViews + " + visible views + initialized Commit/VCS/Git), 'all', or alias/ID/title ('project', 'solution', 'solutionexplorer', 'commit', 'git', 'vcs', 'vcschanges', 'changes', 'structure', 'bookmarks', 'favorites', 'find', 'problems', 'todo', 'hierarchy', 'services', 'endpoints', 'database').")),
                Map.entry("max_items", intProp(MAX_NON_FILE_SELECTION_LABELS, 1, MAX_SELECTION_ALLOWED_ITEMS, "Max non-file selection labels per view (max " + MAX_SELECTION_ALLOWED_ITEMS + ")."))
            )),

        tool("ide_get_terminal_output", """
                Reads tab name, session status, `cwd`, buffer type (`alternative` when full-screen TUI is active),
                available tabs, and trailing or regex-filtered output (up to %d chars) from an open non-AI-CLI
                IDE Terminal tab using an immutable snapshot of its active buffer.
                
                Use when the user refers to output in an already-open IDE Terminal tab (e.g. a running dev
                server, logs, or stacktrace). AI CLI tabs are excluded. If no matching non-AI-CLI terminal tab
                is open, check `ide_get_last_run_output` or `ide_get_last_build_output`, or fall back to %s
                `execute_terminal_command` / shell to run a new command.""".formatted(MAX_CONTENT_CHARS, serverOwner),
            schema(List.of(),
                Map.entry("project_path", projectPathProp()),
                Map.entry("tab_name", prop("string", "Partial case-insensitive Terminal tab name; omit for the active non-AI-CLI tab.")),
                Map.entry("max_lines", intProp(DEFAULT_OUTPUT_MAX_LINES, 1, MAX_ALLOWED_LINES, "Max trailing or filtered lines to return from the active snapshot (max " + MAX_ALLOWED_LINES + ").")),
                Map.entry("console_filter", prop("string", "Case-insensitive regex or substring filter on the active snapshot (returns trailing matches with 1-based L<n>: numbers; 500 ms regex timeout).")),
                Map.entry("context_lines", intProp(DEFAULT_CONSOLE_CONTEXT_LINES, 0, MAX_CONSOLE_CONTEXT_LINES, "Context lines around each console_filter match (max " + MAX_CONSOLE_CONTEXT_LINES + "; requires console_filter when > 0)."))
            )),

        tool("ide_get_vcs_diff", """
                Returns a bounded unified diff (up to %d chars) from the active IDE Diff editor, selected VCS changes,
                Commit checked files, a named changelist, or all working-tree changes.
                
                Prefer over shell `git diff` for active Diff tabs, Commit selections, or local IDE changelists; fall
                back to `git diff` / `git show` for branch-range diffs or when the VCS module is unavailable.""".formatted(MAX_CONTENT_CHARS),
            schema(List.of(),
                Map.entry("project_path", projectPathProp("an absolute file_path")),
                Map.entry("source", enumProp("auto", List.of("auto", "active_diff", "selection", "commit", "changelist", "working_tree"), "Diff source: 'auto', 'active_diff', 'selection', 'commit', 'changelist', or 'working_tree'.")),
                Map.entry("file_path", prop("string", "Optional relative or absolute file/directory path to filter VCS diffs (ignored when source='active_diff'; used to skip non-matching sources when source='auto').")),
                Map.entry("changelist_name", prop("string", "Optional changelist name (routes 'auto' to 'changelist', or defaults to the active changelist when source='changelist').")),
                Map.entry("max_lines", intProp(DEFAULT_OUTPUT_MAX_LINES, 1, MAX_ALLOWED_LINES, "Max diff lines to return (max " + MAX_ALLOWED_LINES + ")."))
            )),

        tool("ide_go_to_definition", """
                Resolves the declaration/definition location(s) for a symbol at 1-based `file_path:line:column` or
                `symbol_name` without opening a tab, returning `file_path`, `line`, `column`, and declaration excerpt.
                
                Check `ide_get_ide_status` if indexing (`dumb_mode`), or fall back to %s `search_symbol`.""".formatted(serverOwner),
            schema(List.of(),
                Map.entry("project_path", projectPathProp("an absolute file_path")),
                Map.entry("file_path", prop("string", "Target file path (relative or absolute); required with line/column, optional filter with symbol_name.")),
                Map.entry("line", intMinProp(1, "1-based line number (requires file_path).")),
                Map.entry("column", intMinProp(1, "1-based column number (requires file_path and line; defaults to first token on line).")),
                Map.entry("symbol_name", prop("string", "Short symbol name or 'Class.member' to resolve when line/column are omitted.")),
                Map.entry("max_results", intProp(DEFAULT_SYMBOL_RESULTS, 1, MAX_SYMBOL_RESULTS, "Max definitions to return (max " + MAX_SYMBOL_RESULTS + ")."))
            )),

        tool("ide_navigate_to", """
                Opens a file in the IDE editor (refreshing VFS if externally modified/created), unfolds
                covering folds, and moves the caret to 1-based `line`/`column` (optionally highlighting up
                to `selection_end_line`/`selection_end_column`).
                
                Prefer over %s `open_file_in_editor` when jumping to a line/column or highlighting a range.""".formatted(serverOwner),
            schema(List.of("file_path"),
                Map.entry("project_path", projectPathProp("an absolute file_path")),
                Map.entry("file_path", prop("string", "File path (relative or absolute) to open.")),
                Map.entry("line", intPropWithMin(1, 1, "1-based target line.")),
                Map.entry("column", intPropWithMin(1, 1, "1-based target column.")),
                Map.entry("selection_end_line", intMinProp(1, "1-based end line (>= line) to highlight from (line, column).")),
                Map.entry("selection_end_column", intMinProp(1, "1-based exclusive end column (defaults to end of selection_end_line; requires selection_end_line).")),
                Map.entry("focus", boolProp(true, "Focus the opened editor tab."))
            )),

        tool("ide_refresh_files", """
                Synchronizes IDE VFS with disk for the project root or `paths` (refreshing the existing
                immediate parent dir for new/deleted files).
                
                Call after modifying, creating, deleting, or checking out files via CLI/git so editor tabs
                and inspections reflect disk state immediately.""",
            schema(List.of(),
                Map.entry("project_path", projectPathProp("absolute paths")),
                Map.entry("paths", pathsProp()),
                Map.entry("recursive", boolProp(true, "Recurse into subdirectories."))
            )),

        tool("ide_save_all", """
                Saves modified editor buffers to disk (scoped to `project_path` / active project when multiple
                projects are open) and lists saved paths plus any `unsaved_remaining`.
                
                Call before CLI builds/tests/git commands or %s MCP analysis when buffers may be unsaved
                (e.g. `unsaved: true`).""".formatted(serverOwner),
            schema(List.of(), Map.entry("project_path", projectPathProp())))
    ));

    list.sort(Comparator.comparing(t -> t.get("name").getAsString()));
    return List.copyOf(list);
  }

  private static JsonObject projectPathProp() {
    return prop("string", "Target project root, subpath, or name; omit to target the focused project.");
  }

  private static JsonObject projectPathProp(@NotNull String inferredFrom) {
    return prop("string", "Target project root, subpath, or name; omit to target the focused project (or infer from " + inferredFrom + ").");
  }

  private static JsonObject tabOutputSchema(String tabDescription) {
    return schema(List.of(),
        Map.entry("project_path", projectPathProp()),
        Map.entry("tab_name", prop("string", tabDescription)),
        Map.entry("max_lines", intProp(DEFAULT_OUTPUT_MAX_LINES, 1, MAX_ALLOWED_LINES, "Max lines per section (tree head / trailing or filtered console; max " + MAX_ALLOWED_LINES + ").")),
        Map.entry("failures_only", boolProp(false, "Filter build/test tree to failure/error branches and ancestors (scans up to " + MAX_OUTPUT_TREE_FAILURE_SCAN_NODES + " nodes).")),
        Map.entry("console_filter", prop("string", "Case-insensitive regex or substring filter on full console buffer (returns trailing matches with 1-based L<n>: numbers, separated by '--- source N ---' when multiple consoles match; 500 ms regex timeout).")),
        Map.entry("context_lines", intProp(DEFAULT_CONSOLE_CONTEXT_LINES, 0, MAX_CONSOLE_CONTEXT_LINES, "Context lines around each console_filter match (max " + MAX_CONSOLE_CONTEXT_LINES + "; requires console_filter when > 0)."))
    );
  }

  private static JsonObject prop(String type, String description) {
    JsonObject p = new JsonObject();
    p.addProperty("type", type);
    p.addProperty("description", description);
    return p;
  }

  private static JsonObject stringProp(String defaultValue, String description) {
    JsonObject p = prop("string", description);
    p.addProperty("default", defaultValue);
    return p;
  }

  private static JsonObject severityProp() {
    return enumProp("warning", List.of("error", "warning", "all"), "Minimum severity to include (includes weak warnings when 'all').");
  }

  private static JsonObject enumProp(String defaultValue, List<String> values, String description) {
    JsonObject p = stringProp(defaultValue, description);
    JsonArray allowed = new JsonArray();
    values.forEach(allowed::add);
    p.add("enum", allowed);
    return p;
  }

  private static JsonObject intMinProp(int minValue, String description) {
    JsonObject p = prop("integer", description);
    p.addProperty("minimum", minValue);
    return p;
  }

  private static JsonObject intPropWithMin(int defaultValue, int minValue, String description) {
    JsonObject p = intMinProp(minValue, description);
    p.addProperty("default", defaultValue);
    return p;
  }

  private static JsonObject intProp(int defaultValue, int minValue, int maxValue, String description) {
    JsonObject p = intPropWithMin(defaultValue, minValue, description);
    p.addProperty("maximum", maxValue);
    return p;
  }

  private static JsonObject boolProp(boolean defaultValue, String description) {
    JsonObject p = prop("boolean", description);
    p.addProperty("default", defaultValue);
    return p;
  }

  private static JsonObject pathsProp() {
    JsonObject p = prop("array", "Non-blank file or directory paths (relative or absolute) to refresh; omit or [] for project root.");
    JsonObject items = new JsonObject();
    items.addProperty("type", "string");
    p.add("items", items);
    return p;
  }

  @SafeVarargs
  private static JsonObject schema(List<String> required, Map.Entry<String, JsonObject>... entries) {
    JsonObject props = new JsonObject();
    for (Map.Entry<String, JsonObject> entry : entries) {
      props.add(entry.getKey(), entry.getValue());
    }
    JsonObject schema = new JsonObject();
    schema.addProperty("type", "object");
    schema.add("properties", props);
    schema.addProperty("additionalProperties", false);
    if (!required.isEmpty()) {
      JsonArray req = new JsonArray();
      required.forEach(req::add);
      schema.add("required", req);
    }
    return schema;
  }

  private static JsonObject tool(String name, String description, JsonObject inputSchema) {
    JsonObject obj = new JsonObject();
    obj.addProperty("name", name);
    obj.addProperty("description", description);
    obj.add("inputSchema", inputSchema);
    return obj;
  }
}
