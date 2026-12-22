package org.xutil.aicli.service;

import com.google.gson.*;
import com.intellij.openapi.diagnostic.*;
import org.jetbrains.annotations.*;
import org.xutil.aicli.service.McpJsonRpcServer.*;
import org.xutil.aicli.service.tools.*;
import org.xutil.aicli.util.*;

import java.util.*;

import static org.xutil.aicli.service.tools.IdeToolConstants.*;

/**
 * {@link ToolExecutor} dispatcher routing MCP {@code tools/call} invocations to the live IDE tool
 * implementations in {@code org.xutil.aicli.service.tools}.
 */
final class IdeMcpTools implements ToolExecutor {

  private static final Logger LOG = Logger.getInstance(IdeMcpTools.class);

  /**
   * Base system instructions template for {@link org.xutil.aicli.settings.AiCliSettings.ResponseLanguage#AUTO};
   * at runtime, {@link IdeToolSchemas#buildServerInstructions} appends any explicit response-language directive.
   */
  static final String SERVER_INSTRUCTIONS = IdeToolSchemas.SERVER_INSTRUCTIONS;

  /**
   * Alphabetically sorted MCP tool JSON schemas advertised in {@code tools/list}.
   */
  static final List<JsonObject> TOOL_DEFINITIONS = IdeToolSchemas.TOOL_DEFINITIONS;

  private static final Map<String, Map<String, String>> PARAMETER_TYPES_BY_TOOL = buildParameterTypes();

  private static Map<String, Map<String, String>> buildParameterTypes() {
    Map<String, Map<String, String>> map = new HashMap<>();
    for (JsonObject tool : TOOL_DEFINITIONS) {
      String toolName = tool.get("name").getAsString();
      JsonObject props = tool.getAsJsonObject("inputSchema").getAsJsonObject("properties");
      Map<String, String> propTypes = new LinkedHashMap<>();
      for (Map.Entry<String, JsonElement> entry : props.entrySet()) {
        propTypes.put(entry.getKey(), entry.getValue().getAsJsonObject().get("type").getAsString());
      }
      map.put(toolName, Collections.unmodifiableMap(propTypes));
    }
    return Map.copyOf(map);
  }

  /**
   * Creates the IDE MCP tool dispatcher.
   */
  IdeMcpTools() {
  }

  /**
   * Dispatches a single MCP tool call and wraps any thrown exception into an error {@link ToolResult}.
   *
   * @param name      requested MCP tool name
   * @param arguments JSON object of input arguments (validated before dispatch)
   * @return tool execution result
   */
  @Override
  public @NotNull ToolResult execute(@NotNull String name, @NotNull JsonObject arguments) {
    try {
      String invalid = validateOptionalTypes(name, arguments);
      if (invalid != null) {
        return ToolResult.error(invalid);
      }
      String projectPath = JsonUtils.optString(arguments, "project_path");
      return switch (name) {
        case "ide_find_references" -> toToolResult(SymbolNavigationTools.findReferences(
            projectPath,
            JsonUtils.optString(arguments, "file_path"),
            JsonUtils.optInteger(arguments, "line"),
            JsonUtils.optInteger(arguments, "column"),
            JsonUtils.optString(arguments, "symbol_name"),
            JsonUtils.optString(arguments, "path_prefix"),
            JsonUtils.optString(arguments, "scope"),
            ProjectToolSupport.clampPositive(
                JsonUtils.optInteger(arguments, "max_results"),
                DEFAULT_SYMBOL_RESULTS,
                MAX_SYMBOL_RESULTS
            )
        ));
        case "ide_get_active_editor" -> {
          String filePath = JsonUtils.optString(arguments, "file_path");
          Integer maxLines = JsonUtils.optInteger(arguments, "max_lines");
          Integer startLine = JsonUtils.optInteger(arguments, "start_line");
          Integer endLine = JsonUtils.optInteger(arguments, "end_line");
          boolean includeContent = JsonUtils.optBoolean(arguments, "include_content", true);
          boolean full = JsonUtils.optBoolean(arguments, "full", false);
          yield toToolResult(EditorContextTools.readActiveEditor(
              projectPath, filePath, ProjectToolSupport.clampMaxLines(maxLines, DEFAULT_EDITOR_MAX_LINES),
              full, startLine, endLine, includeContent
          ));
        }
        case "ide_get_editor_problems" -> {
          String filePath = JsonUtils.optString(arguments, "file_path");
          String severity = JsonUtils.optString(arguments, "severity");
          Integer maxItems = JsonUtils.optInteger(arguments, "max_items");
          Integer startLine = JsonUtils.optInteger(arguments, "start_line");
          Integer endLine = JsonUtils.optInteger(arguments, "end_line");
          boolean allOpen = JsonUtils.optBoolean(arguments, "all_open", false);
          yield toToolResult(EditorDiagnosticsTools.readEditorProblems(
              projectPath,
              filePath,
              severity,
              ProjectToolSupport.clampPositive(maxItems, DEFAULT_PROBLEMS_MAX_ITEMS, MAX_PROBLEMS_ALLOWED_ITEMS),
              allOpen,
              startLine,
              endLine
          ));
        }
        case "ide_get_file_symbols" -> {
          String filePath = JsonUtils.optString(arguments, "file_path");
          if (filePath == null || filePath.isBlank()) {
            yield ToolResult.error("Missing required parameter: file_path");
          }
          int maxDepth = ProjectToolSupport.clampPositive(
              JsonUtils.optInteger(arguments, "max_depth"),
              MAX_FILE_SYMBOL_DEPTH,
              MAX_FILE_SYMBOL_DEPTH
          );
          yield toToolResult(SymbolNavigationTools.getFileSymbols(projectPath, filePath, maxDepth));
        }
        case "ide_get_ide_status" -> {
          Integer maxNotifications = JsonUtils.optInteger(arguments, "max_notifications");
          yield toToolResult(IdeStatusAndOutputTools.readIdeStatus(
              projectPath,
              ProjectToolSupport.clampPositive(maxNotifications, DEFAULT_NOTIFICATIONS_MAX_ITEMS, MAX_NOTIFICATIONS_ALLOWED_ITEMS)
          ));
        }
        case "ide_get_implementations" -> toToolResult(SymbolNavigationTools.getImplementations(
            projectPath,
            JsonUtils.optString(arguments, "file_path"),
            JsonUtils.optInteger(arguments, "line"),
            JsonUtils.optInteger(arguments, "column"),
            JsonUtils.optString(arguments, "symbol_name"),
            JsonUtils.optString(arguments, "path_prefix"),
            JsonUtils.optString(arguments, "scope"),
            ProjectToolSupport.clampPositive(
                JsonUtils.optInteger(arguments, "max_results"),
                DEFAULT_SYMBOL_RESULTS,
                MAX_SYMBOL_RESULTS
            )
        ));
        case "ide_get_last_build_output" -> readTabOutputTool(projectPath, arguments, false);
        case "ide_get_last_run_output" -> readTabOutputTool(projectPath, arguments, true);
        case "ide_get_open_editors" -> toToolResult(EditorContextTools.readOpenEditors(
            projectPath,
            JsonUtils.optBoolean(arguments, "unsaved_only", false)
        ));
        case "ide_get_project_selection" -> toToolResult(ProjectSelectionTools.readProjectSelection(
            projectPath,
            JsonUtils.optString(arguments, "view"),
            ProjectToolSupport.clampPositive(
                JsonUtils.optInteger(arguments, "max_items"),
                MAX_NON_FILE_SELECTION_LABELS,
                MAX_SELECTION_ALLOWED_ITEMS
            )
        ));
        case "ide_get_terminal_output" -> readTerminalOutputTool(projectPath, arguments);
        case "ide_get_vcs_diff" -> toToolResult(VcsDiffTools.getVcsDiff(
            projectPath,
            JsonUtils.optString(arguments, "source"),
            JsonUtils.optString(arguments, "file_path"),
            JsonUtils.optString(arguments, "changelist_name"),
            ProjectToolSupport.clampMaxLines(JsonUtils.optInteger(arguments, "max_lines"), DEFAULT_OUTPUT_MAX_LINES)
        ));
        case "ide_go_to_definition" -> toToolResult(SymbolNavigationTools.goToDefinition(
            projectPath,
            JsonUtils.optString(arguments, "file_path"),
            JsonUtils.optInteger(arguments, "line"),
            JsonUtils.optInteger(arguments, "column"),
            JsonUtils.optString(arguments, "symbol_name"),
            ProjectToolSupport.clampPositive(
                JsonUtils.optInteger(arguments, "max_results"),
                DEFAULT_SYMBOL_RESULTS,
                MAX_SYMBOL_RESULTS
            )
        ));
        case "ide_navigate_to" -> {
          String filePath = JsonUtils.optString(arguments, "file_path");
          if (filePath == null || filePath.isBlank()) {
            yield ToolResult.error("Missing required parameter: file_path");
          }
          Integer line = JsonUtils.optInteger(arguments, "line");
          Integer column = JsonUtils.optInteger(arguments, "column");
          Integer selectionEndLine = JsonUtils.optInteger(arguments, "selection_end_line");
          Integer selectionEndColumn = JsonUtils.optInteger(arguments, "selection_end_column");
          boolean focus = JsonUtils.optBoolean(arguments, "focus", true);
          yield toToolResult(EditorContextTools.navigateTo(
              projectPath, filePath, line, column, selectionEndLine, selectionEndColumn, focus
          ));
        }
        case "ide_refresh_files" -> {
          List<String> paths = JsonUtils.optStringList(arguments, "paths");
          boolean recursive = JsonUtils.optBoolean(arguments, "recursive", true);
          yield toToolResult(WorkspaceActionTools.refreshFiles(projectPath, paths, recursive));
        }
        case "ide_save_all" -> toToolResult(WorkspaceActionTools.saveAllDocuments(projectPath));
        default -> ToolResult.error("Unknown tool: " + name);
      };
    } catch (Exception e) {
      // Clear thread interrupt state so sequential JSON-RPC batch calls on the same worker are not poisoned.
      Thread.interrupted();
      if (e instanceof ControlFlowException) {
        return ToolResult.error("Tool cancelled");
      }
      LOG.warn("Tool " + name + " failed", e);
      String detail = e.getMessage() != null && !e.getMessage().isBlank() ? ": " + e.getMessage() : "";
      return ToolResult.error("Tool error: " + e.getClass().getSimpleName() + detail);
    }
  }

  private static final List<String> OPERATIONAL_ERROR_PREFIXES = List.of(
      "No open project",
      "Multiple open projects match ",
      "Project is closed.",
      "Project has no base path",
      "File not found in project ",
      "File is no longer valid: ",
      "Path is a directory, expected a file: ",
      "File is not open in an editor tab ",
      "No text document available for: ",
      "Editor closed before navigation completed: ",
      "Failed to open editor for: ",
      "No build tab matching ",
      "No run tab matching ",
      "No terminal tab matching ",
      "No changelist matching ",
      "VCS integration is unavailable ",
      "Failed to build VCS diff: ",
      "Invalid line range:",
      "Invalid parameter ",
      "Missing required parameter",
      "Provide either file_path",
      "IDE is currently indexing "
  );

  private static @NotNull ToolResult readTabOutputTool(
      @Nullable String projectPath,
      @NotNull JsonObject arguments,
      boolean runOutput
  ) {
    Integer rawContextLines = JsonUtils.optInteger(arguments, "context_lines");
    if (rawContextLines != null && rawContextLines < 0) {
      return ToolResult.error("Invalid parameter 'context_lines': must be >= 0.");
    }
    String consoleFilter = JsonUtils.optString(arguments, "console_filter");
    int contextLines = clampNonNegative(
        rawContextLines,
        DEFAULT_CONSOLE_CONTEXT_LINES,
        MAX_CONSOLE_CONTEXT_LINES
    );
    String tabName = JsonUtils.optString(arguments, "tab_name");
    int maxLines = ProjectToolSupport.clampMaxLines(JsonUtils.optInteger(arguments, "max_lines"), DEFAULT_OUTPUT_MAX_LINES);
    boolean failuresOnly = JsonUtils.optBoolean(arguments, "failures_only", false);
    return toToolResult(runOutput
        ? IdeStatusAndOutputTools.readLastRunOutput(projectPath, tabName, maxLines, failuresOnly, consoleFilter, contextLines)
        : IdeStatusAndOutputTools.readLastBuildOutput(projectPath, tabName, maxLines, failuresOnly, consoleFilter, contextLines));
  }

  private static @NotNull ToolResult readTerminalOutputTool(
      @Nullable String projectPath,
      @NotNull JsonObject arguments
  ) {
    Integer rawContextLines = JsonUtils.optInteger(arguments, "context_lines");
    if (rawContextLines != null && rawContextLines < 0) {
      return ToolResult.error("Invalid parameter 'context_lines': must be >= 0.");
    }
    String consoleFilter = JsonUtils.optString(arguments, "console_filter");
    int contextLines = clampNonNegative(
        rawContextLines,
        DEFAULT_CONSOLE_CONTEXT_LINES,
        MAX_CONSOLE_CONTEXT_LINES
    );
    String tabName = JsonUtils.optString(arguments, "tab_name");
    int maxLines = ProjectToolSupport.clampMaxLines(JsonUtils.optInteger(arguments, "max_lines"), DEFAULT_OUTPUT_MAX_LINES);
    return toToolResult(TerminalOutputTools.readTerminalOutput(projectPath, tabName, maxLines, consoleFilter, contextLines));
  }

  /**
   * Converts a tool execution output string into an MCP {@link ToolResult}, marking operational and
   * lookup error messages with {@code isError: true}.
   *
   * @param output formatted tool response string
   * @return error or success {@link ToolResult}
   */
  static @NotNull ToolResult toToolResult(@NotNull String output) {
    return isOperationalError(output) ? ToolResult.error(output) : ToolResult.ok(output);
  }

  /**
   * Returns {@code true} when {@code output} represents an operational or lookup failure rather
   * than an empty-state informational response.
   *
   * @param output formatted tool response string
   * @return {@code true} if {@code output} indicates a tool error
   */
  static boolean isOperationalError(@NotNull String output) {
    for (String prefix : OPERATIONAL_ERROR_PREFIXES) {
      if (output.startsWith(prefix)) {
        return true;
      }
    }
    return output.contains("\nunknown_view: ") || output.startsWith("unknown_view: ");
  }

  /**
   * Clamps a non-negative integer parameter into {@code [0, maxAllowed]}, falling back to
   * {@code defaultValue} when {@code requested} is {@code null} or negative.
   *
   * @param requested    caller-supplied integer value, or {@code null}
   * @param defaultValue default value when omitted or negative
   * @param maxAllowed   maximum accepted value
   * @return clamped non-negative integer
   */
  static int clampNonNegative(@Nullable Integer requested, int defaultValue, int maxAllowed) {
    if (requested == null || requested < 0) {
      return defaultValue;
    }
    return Math.min(requested, maxAllowed);
  }

  private static @Nullable String validateOptionalTypes(@NotNull String toolName, @NotNull JsonObject arguments) {
    Map<String, String> propTypes = PARAMETER_TYPES_BY_TOOL.get(toolName);
    if (propTypes == null) {
      return null;
    }
    for (String key : arguments.keySet()) {
      if (!propTypes.containsKey(key)) {
        return "Unknown parameter '" + key + "' for tool '" + toolName + "'";
      }
    }
    for (Map.Entry<String, String> entry : propTypes.entrySet()) {
      String key = entry.getKey();
      String err = switch (entry.getValue()) {
        case "string" -> requireOptionalString(arguments, key);
        case "integer" -> requireOptionalInteger(arguments, key);
        case "boolean" -> requireOptionalBoolean(arguments, key);
        case "array" -> requireOptionalStringList(arguments, key);
        default -> null;
      };
      if (err != null) {
        return err;
      }
    }
    return null;
  }

  private static @Nullable String requireOptionalString(@NotNull JsonObject obj, @NotNull String key) {
    JsonElement elem = obj.get(key);
    if (elem == null || elem.isJsonNull()) return null;
    if (!elem.isJsonPrimitive() || !elem.getAsJsonPrimitive().isString()) {
      return "Invalid parameter '" + key + "': expected string";
    }
    return null;
  }

  private static @Nullable String requireOptionalInteger(@NotNull JsonObject obj, @NotNull String key) {
    JsonElement elem = obj.get(key);
    if (elem == null || elem.isJsonNull()) return null;
    if (JsonUtils.optInteger(obj, key) == null) {
      return "Invalid parameter '" + key + "': expected integer";
    }
    return null;
  }

  private static @Nullable String requireOptionalBoolean(@NotNull JsonObject obj, @NotNull String key) {
    JsonElement elem = obj.get(key);
    if (elem == null || elem.isJsonNull()) return null;
    if (!elem.isJsonPrimitive() || !elem.getAsJsonPrimitive().isBoolean()) {
      return "Invalid parameter '" + key + "': expected boolean";
    }
    return null;
  }

  private static @Nullable String requireOptionalStringList(@NotNull JsonObject obj, @NotNull String key) {
    JsonElement elem = obj.get(key);
    if (elem == null || elem.isJsonNull()) return null;
    if (!elem.isJsonArray()) {
      return "Invalid parameter '" + key + "': expected array of strings";
    }
    for (JsonElement item : elem.getAsJsonArray()) {
      if (item == null || !item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
        return "Invalid parameter '" + key + "': expected array of strings";
      }
      if (item.getAsString().isBlank()) {
        return "Invalid parameter '" + key + "': array elements must not be blank";
      }
    }
    return null;
  }
}
