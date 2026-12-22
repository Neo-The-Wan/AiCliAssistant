package org.xutil.aicli.service;

import com.google.gson.*;
import org.junit.jupiter.api.*;
import org.xutil.aicli.service.McpJsonRpcServer.*;
import org.xutil.aicli.service.tools.*;
import org.xutil.aicli.settings.*;
import org.xutil.aicli.settings.AiCliSettings.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link IdeMcpTools} and its schema definitions.
 */
class IdeMcpToolsTest {

  private static final List<String> EXPECTED_TOOLS = List.of(
      "ide_find_references",
      "ide_get_active_editor",
      "ide_get_editor_problems",
      "ide_get_file_symbols",
      "ide_get_ide_status",
      "ide_get_implementations",
      "ide_get_last_build_output",
      "ide_get_last_run_output",
      "ide_get_open_editors",
      "ide_get_project_selection",
      "ide_get_terminal_output",
      "ide_get_vcs_diff",
      "ide_go_to_definition",
      "ide_navigate_to",
      "ide_refresh_files",
      "ide_save_all"
  );

  /**
   * Verifies dynamic MCP server instruction generation for automatic and explicit response languages.
   */
  @Test
  void buildServerInstructionsAppendsLanguageDirectiveOnlyWhenExplicit() {
    assertEquals(IdeToolSchemas.SERVER_INSTRUCTIONS, IdeToolSchemas.buildServerInstructions(null));
    assertEquals(IdeToolSchemas.SERVER_INSTRUCTIONS, IdeToolSchemas.buildServerInstructions(ResponseLanguage.AUTO));

    String french = IdeToolSchemas.buildServerInstructions(ResponseLanguage.FRENCH);
    assertTrue(french.startsWith(IdeToolSchemas.SERVER_INSTRUCTIONS));
    assertTrue(french.contains("Always respond in French"));

    String english = IdeToolSchemas.buildServerInstructions(ResponseLanguage.ENGLISH);
    assertTrue(english.startsWith(IdeToolSchemas.SERVER_INSTRUCTIONS));
    assertTrue(english.contains("Always respond in English"));

    String dutch = IdeToolSchemas.buildServerInstructions(ResponseLanguage.DUTCH);
    assertTrue(dutch.startsWith(IdeToolSchemas.SERVER_INSTRUCTIONS));
    assertTrue(dutch.contains("Always respond in Dutch"));

    String german = IdeToolSchemas.buildServerInstructions(ResponseLanguage.GERMAN);
    assertTrue(german.startsWith(IdeToolSchemas.SERVER_INSTRUCTIONS));
    assertTrue(german.contains("Always respond in German"));
  }

  /**
   * Verifies that instructions and tool schemas adapt to IntelliJ, Rider, and unknown IDE product codes
   * without leaking IDE-specific built-in tool names to incompatible IDEs.
   */
  @Test
  void schemasAndInstructionsAdaptToIdeProductCode() {
    assertEquals(IdeToolSchemas.SERVER_INSTRUCTIONS, IdeToolSchemas.serverInstructions(null));
    assertEquals(IdeToolSchemas.SERVER_INSTRUCTIONS, IdeToolSchemas.serverInstructions(""));
    assertEquals(IdeToolSchemas.TOOL_DEFINITIONS, IdeToolSchemas.toolDefinitions(null));
    assertEquals(IdeToolSchemas.TOOL_DEFINITIONS, IdeToolSchemas.toolDefinitions("unknown"));
    assertFalse(IdeToolSchemas.SERVER_INSTRUCTIONS.contains("build_project"));
    assertFalse(IdeToolSchemas.SERVER_INSTRUCTIONS.contains("build_solution_start"));

    String genericInstructions = IdeToolSchemas.serverInstructions("py");
    assertTrue(genericInstructions.contains("`jetbrains-pycharm-aicli`"));
    assertTrue(genericInstructions.contains("`jetbrains-pycharm`"));
    assertFalse(genericInstructions.contains("build_project"));
    assertFalse(genericInstructions.contains("build_solution_start"));
    assertFalse(genericInstructions.contains("test_run_start"));
    assertFalse(genericInstructions.contains("get_project_problems"));
    assertTrue(genericInstructions.contains("execute_run_configuration"));
    assertTrue(genericInstructions.contains("get_file_problems"));

    String intellijInstructions = IdeToolSchemas.serverInstructions("IU");
    assertTrue(intellijInstructions.contains("`jetbrains-intellij-aicli`"));
    assertTrue(intellijInstructions.contains("`jetbrains-intellij`"));
    assertTrue(intellijInstructions.contains("build_project"));
    assertTrue(intellijInstructions.contains("Project View"));
    assertFalse(intellijInstructions.contains("build_solution_start"));
    assertFalse(intellijInstructions.contains("test_run_start"));
    assertFalse(intellijInstructions.contains("Rider Solution Explorer"));
    assertEquals(intellijInstructions, IdeToolSchemas.serverInstructions("ic"));
    assertEquals(intellijInstructions, IdeToolSchemas.serverInstructions("ie"));

    String riderInstructions = IdeToolSchemas.serverInstructions("RD");
    assertTrue(riderInstructions.contains("`jetbrains-rider-aicli`"));
    assertTrue(riderInstructions.contains("`jetbrains-rider`"));
    assertTrue(riderInstructions.contains("build_solution_start"));
    assertTrue(riderInstructions.contains("build_solution_state"));
    assertTrue(riderInstructions.contains("test_run_start"));
    assertTrue(riderInstructions.contains("test_run_state"));
    assertTrue(riderInstructions.contains("get_project_problems"));
    assertTrue(riderInstructions.contains("Rider Solution Explorer"));
    assertFalse(riderInstructions.contains("build_project"));

    String riderFrench = IdeToolSchemas.buildServerInstructions("rd", ResponseLanguage.FRENCH);
    assertTrue(riderFrench.contains("`jetbrains-rider-aicli`"));
    assertTrue(riderFrench.contains("`jetbrains-rider`"));
    assertTrue(riderFrench.contains("Always respond in French"));
    assertEquals(
        riderInstructions,
        IdeToolSchemas.buildServerInstructions("rd", ResponseLanguage.AUTO)
    );
    assertEquals("jetbrains-rider", AiCliSettings.defaultBuiltinMcpServerName("rd"));

    for (String code : Arrays.asList(null, "py", "iu", "rd")) {
      String instructions = IdeToolSchemas.serverInstructions(code);
      List<JsonObject> defs = IdeToolSchemas.toolDefinitions(code);
      assertEquals(EXPECTED_TOOLS, defs.stream().map(t -> t.get("name").getAsString()).toList());
      for (String name : EXPECTED_TOOLS) {
        assertTrue(instructions.contains(name), "Missing instructions mention for " + name + " (" + code + ")");
      }
    }

    assertTrue(toolDescription("iu", "ide_get_last_build_output").contains("build_project"));
    assertTrue(toolDescription("iu", "ide_get_last_build_output").contains("Maven/Gradle"));
    assertFalse(toolDescription("rd", "ide_get_last_build_output").contains("build_project"));
    assertFalse(toolDescription("rd", "ide_get_last_build_output").contains("Maven/Gradle"));
    assertTrue(toolDescription("rd", "ide_get_last_build_output").contains("build_solution_start"));
    assertTrue(toolDescription("rd", "ide_get_last_build_output").contains("build_solution_state"));
    assertFalse(toolDescription("ws", "ide_get_last_build_output").contains("build_project"));
    assertFalse(toolDescription("ws", "ide_get_last_build_output").contains("build_solution_start"));
    assertFalse(toolDescription("ws", "ide_get_last_build_output").contains("Maven/Gradle"));

    assertTrue(toolDescription("rd", "ide_get_last_run_output").contains("test_run_start"));
    assertTrue(toolDescription("rd", "ide_get_last_run_output").contains("test_run_state"));
    assertTrue(toolDescription("rd", "ide_get_last_run_output").contains("Rider Unit Tests"));
    assertFalse(toolDescription("iu", "ide_get_last_run_output").contains("test_run_start"));
    assertFalse(toolDescription("iu", "ide_get_last_run_output").contains("Rider Unit Tests"));
    assertFalse(toolDescription("cl", "ide_get_last_run_output").contains("test_run_start"));

    assertTrue(toolDescription("rd", "ide_get_editor_problems").contains("Prefer over Rider's `get_file_problems`"));
    assertTrue(toolDescription("rd", "ide_get_editor_problems").contains("get_project_problems"));
    assertFalse(toolDescription("iu", "ide_get_editor_problems").contains("get_project_problems"));
    assertFalse(toolDescription("py", "ide_get_editor_problems").contains("get_project_problems"));

    assertTrue(toolDescription("iu", "ide_get_project_selection").contains("Project View"));
    assertFalse(toolDescription("iu", "ide_get_project_selection").contains("Rider Solution Explorer"));
    assertTrue(toolDescription("rd", "ide_get_project_selection").contains("Rider Solution Explorer"));
    assertTrue(toolDescription("py", "ide_get_project_selection").contains("Project View / Solution Explorer"));
    assertTrue(toolDescription("iu", "ide_get_open_editors").contains("ide_get_project_selection"));
    assertTrue(toolDescription("iu", "ide_get_open_editors").contains("Project View"));
    assertTrue(toolDescription("rd", "ide_get_open_editors").contains("Rider Solution Explorer"));
    assertTrue(toolDescription("rd", "ide_get_active_editor").contains("Rider's `read_file`"));
    assertTrue(toolDescription("rd", "ide_get_open_editors").contains("Rider's `get_all_open_file_paths`"));
    assertTrue(toolDescription("rd", "ide_navigate_to").contains("Rider's `open_file_in_editor`"));
    assertTrue(toolDescription("rd", "ide_save_all").contains("Rider's MCP analysis"));
    assertFalse(toolDescription("rd", "ide_get_active_editor").contains("JetBrains"));
    assertFalse(toolDescription("rd", "ide_get_open_editors").contains("JetBrains"));
    assertFalse(toolDescription("rd", "ide_navigate_to").contains("JetBrains"));
    assertFalse(toolDescription("rd", "ide_save_all").contains("JetBrains"));
    assertTrue(toolDescription("iu", "ide_get_active_editor").contains("ide_get_project_selection"));
    assertTrue(intellijInstructions.contains("open_editors: 0"));
    assertTrue(intellijInstructions.contains("git status"));
    assertTrue(toolDescription("iu", "ide_get_project_selection").contains("view=\"all\""));
  }

  private static String toolDescription(String productCode, String toolName) {
    return IdeToolSchemas.toolDefinitions(productCode).stream()
        .filter(t -> toolName.equals(t.get("name").getAsString()))
        .findFirst()
        .orElseThrow()
        .get("description")
        .getAsString();
  }

  /**
   * Verifies validation and error-wrapping paths in {@link IdeMcpTools#execute}.
   */
  @Test
  void executeHandlesUnknownToolAndMissingRequiredArguments() {
    IdeMcpTools tools = new IdeMcpTools();

    ToolResult unknown = tools.execute("ide_nonexistent", new JsonObject());
    assertTrue(unknown.isError());
    assertTrue(unknown.text().contains("Unknown tool"));

    ToolResult unknownWithBadProjectPath = tools.execute(
        "ide_nonexistent",
        JsonParser.parseString("{\"project_path\":123}").getAsJsonObject()
    );
    assertTrue(unknownWithBadProjectPath.isError());
    assertTrue(unknownWithBadProjectPath.text().contains("Unknown tool"));

    ToolResult missingPath = tools.execute("ide_navigate_to", new JsonObject());
    assertTrue(missingPath.isError());
    assertTrue(missingPath.text().contains("file_path"));

    JsonObject blankPathArgs = new JsonObject();
    blankPathArgs.addProperty("file_path", "   ");
    ToolResult blankPath = tools.execute("ide_navigate_to", blankPathArgs);
    assertTrue(blankPath.isError());
    assertTrue(blankPath.text().contains("file_path"));

    // Wrong-typed optional parameters must be rejected rather than silently falling back.
    JsonObject wrongPathsType = new JsonObject();
    wrongPathsType.addProperty("paths", "src/Foo.java");
    ToolResult badPaths = tools.execute("ide_refresh_files", wrongPathsType);
    assertTrue(badPaths.isError());
    assertTrue(badPaths.text().contains("paths"));

    JsonObject wrongPathsElem = JsonParser.parseString("{\"paths\":[123]}").getAsJsonObject();
    ToolResult badPathsElem = tools.execute("ide_refresh_files", wrongPathsElem);
    assertTrue(badPathsElem.isError());

    JsonObject blankPathsElem = JsonParser.parseString("{\"paths\":[\"\", \"  \"]}").getAsJsonObject();
    ToolResult badBlankPathsElem = tools.execute("ide_refresh_files", blankPathsElem);
    assertTrue(badBlankPathsElem.isError());
    assertTrue(badBlankPathsElem.text().contains("paths"));

    JsonObject wrongLineType = JsonParser.parseString("{\"file_path\":\"A.java\",\"line\":\"5\"}").getAsJsonObject();
    ToolResult badLine = tools.execute("ide_navigate_to", wrongLineType);
    assertTrue(badLine.isError());
    assertTrue(badLine.text().contains("line"));

    JsonObject unknownParam = JsonParser.parseString("{\"path\":\"A.java\"}").getAsJsonObject();
    ToolResult badParam = tools.execute("ide_get_active_editor", unknownParam);
    assertTrue(badParam.isError());
    assertTrue(badParam.text().contains("Unknown parameter 'path'"));

    ToolResult badIncludeContent = tools.execute(
        "ide_get_active_editor",
        JsonParser.parseString("{\"include_content\":\"no\"}").getAsJsonObject()
    );
    assertTrue(badIncludeContent.isError());

    ToolResult badStartEnd = IdeMcpTools.toToolResult(
        EditorContextTools.readActiveEditor(null, null, 50, false, 20, 10, true)
    );
    assertTrue(badStartEnd.isError());
    assertTrue(badStartEnd.text().contains("Invalid line range"));

    ToolResult nonPositiveStart = IdeMcpTools.toToolResult(
        EditorContextTools.readActiveEditor(null, null, 50, false, 0, null, true)
    );
    assertTrue(nonPositiveStart.isError());
    assertTrue(nonPositiveStart.text().contains("start_line"));

    ToolResult nonPositiveProblemsRange = IdeMcpTools.toToolResult(
        EditorDiagnosticsTools.readEditorProblems(null, null, "warning", 50, false, -5, -2)
    );
    assertTrue(nonPositiveProblemsRange.isError());
    assertTrue(nonPositiveProblemsRange.text().contains("Invalid line range"));

    assertTrue(IdeMcpTools.isOperationalError("File not found in project 'Demo': src/Missing.java"));
    assertTrue(IdeMcpTools.isOperationalError("Multiple open projects match 'Bff': Bff (C:/a/Bff), Bff (C:/b/Bff)"));
    assertTrue(IdeMcpTools.isOperationalError("Project has no base path and no paths were provided."));
    assertTrue(IdeMcpTools.isOperationalError("project_name: Demo\nunknown_view: foo\navailable_views: Project"));
    assertTrue(IdeMcpTools.isOperationalError("Failed to open editor for: assets/logo.png"));
    assertTrue(IdeMcpTools.isOperationalError("No build tab matching 'foo'. Available tabs: Build"));
    assertTrue(IdeMcpTools.isOperationalError("IDE is currently indexing (dumb_mode), retry or check ide_get_ide_status."));
    assertTrue(IdeMcpTools.isOperationalError("Missing required parameter: file_path"));
    assertTrue(IdeMcpTools.isOperationalError("Provide either file_path and line (with optional column) or symbol_name for ide_find_references."));
    assertTrue(IdeMcpTools.isOperationalError("Provide either file_path and line (with optional column) or symbol_name for ide_get_implementations."));
    assertTrue(IdeMcpTools.isOperationalError("Provide either file_path and line (with optional column) or symbol_name for ide_go_to_definition."));
    assertTrue(IdeMcpTools.isOperationalError("No changelist matching 'Feature'."));
    assertTrue(IdeMcpTools.isOperationalError("VCS integration is unavailable because JetBrains' VCS module is disabled."));
    assertTrue(IdeMcpTools.isOperationalError("Failed to build VCS diff: git error"));
    assertTrue(IdeMcpTools.isOperationalError("Invalid parameter 'scope': expected 'all', 'production', or 'tests'."));
    assertTrue(IdeMcpTools.isOperationalError("Invalid parameter 'source': expected 'auto', 'active_diff', 'selection', 'commit', 'changelist', or 'working_tree'."));
    assertTrue(IdeMcpTools.isOperationalError("Invalid parameter 'path_prefix': path not found in project: src/missing."));

    ToolResult badImplScope = tools.execute(
        "ide_get_implementations",
        JsonParser.parseString("{\"symbol_name\":\"MyService\",\"scope\":\"module\"}").getAsJsonObject()
    );
    assertTrue(badImplScope.isError());
    assertTrue(badImplScope.text().contains("scope"));

    ToolResult missingDefArgs = tools.execute("ide_go_to_definition", new JsonObject());
    assertTrue(missingDefArgs.isError());
    assertTrue(missingDefArgs.text().contains("symbol_name"));

    ToolResult defLineWithoutFile = tools.execute(
        "ide_go_to_definition",
        JsonParser.parseString("{\"line\":10}").getAsJsonObject()
    );
    assertTrue(defLineWithoutFile.isError());
    assertTrue(defLineWithoutFile.text().contains("file_path"));

    ToolResult badDiffSource = tools.execute(
        "ide_get_vcs_diff",
        JsonParser.parseString("{\"source\":\"stash\"}").getAsJsonObject()
    );
    assertTrue(badDiffSource.isError());
    assertTrue(badDiffSource.text().contains("source"));

    ToolResult badDiffMaxLines = tools.execute(
        "ide_get_vcs_diff",
        JsonParser.parseString("{\"max_lines\":\"50\"}").getAsJsonObject()
    );
    assertTrue(badDiffMaxLines.isError());
    assertTrue(badDiffMaxLines.text().contains("max_lines"));

    ToolResult badRefsScope = tools.execute(
        "ide_find_references",
        JsonParser.parseString("{\"symbol_name\":\"MyService\",\"scope\":\"module\"}").getAsJsonObject()
    );
    assertTrue(badRefsScope.isError());
    assertTrue(badRefsScope.text().contains("scope"));

    ToolResult missingFileSymbolsPath = tools.execute("ide_get_file_symbols", new JsonObject());
    assertTrue(missingFileSymbolsPath.isError());
    assertTrue(missingFileSymbolsPath.text().contains("file_path"));

    ToolResult badRefsMax = tools.execute(
        "ide_find_references",
        JsonParser.parseString("{\"symbol_name\":\"Foo\",\"max_results\":\"10\"}").getAsJsonObject()
    );
    assertTrue(badRefsMax.isError());
    assertTrue(badRefsMax.text().contains("max_results"));

    ToolResult badFileDepth = tools.execute(
        "ide_get_file_symbols",
        JsonParser.parseString("{\"file_path\":\"A.java\",\"max_depth\":\"2\"}").getAsJsonObject()
    );
    assertTrue(badFileDepth.isError());
    assertTrue(badFileDepth.text().contains("max_depth"));

    ToolResult missingRefsArgs = tools.execute("ide_find_references", new JsonObject());
    assertTrue(missingRefsArgs.isError());
    assertTrue(missingRefsArgs.text().contains("symbol_name"));

    ToolResult refsLineWithoutFile = tools.execute(
        "ide_find_references",
        JsonParser.parseString("{\"line\":12}").getAsJsonObject()
    );
    assertTrue(refsLineWithoutFile.isError());
    assertTrue(refsLineWithoutFile.text().contains("file_path"));

    for (String removedTool : List.of("ide_find_tests", "ide_get_recent_files", "ide_get_type_hierarchy")) {
      ToolResult removed = tools.execute(removedTool, new JsonObject());
      assertTrue(removed.isError());
      assertTrue(removed.text().contains("Unknown tool"));
    }

    ToolResult refsNegativeLine = tools.execute(
        "ide_find_references",
        JsonParser.parseString("{\"file_path\":\"A.java\",\"line\":0}").getAsJsonObject()
    );
    assertTrue(refsNegativeLine.isError());
    assertTrue(refsNegativeLine.text().contains("Invalid line range"));

    ToolResult navOrphanEndColumn = tools.execute(
        "ide_navigate_to",
        JsonParser.parseString("{\"file_path\":\"A.java\",\"line\":2,\"selection_end_column\":5}").getAsJsonObject()
    );
    assertTrue(navOrphanEndColumn.isError());
    assertTrue(navOrphanEndColumn.text().contains("selection_end_line"));

    ToolResult navZeroLine = tools.execute(
        "ide_navigate_to",
        JsonParser.parseString("{\"file_path\":\"A.java\",\"line\":0}").getAsJsonObject()
    );
    assertTrue(navZeroLine.isError());
    assertTrue(navZeroLine.text().contains("Invalid line range"));

    ToolResult buildNegativeContext = tools.execute(
        "ide_get_last_build_output",
        JsonParser.parseString("{\"console_filter\":\"ERR\",\"context_lines\":-1}").getAsJsonObject()
    );
    assertTrue(buildNegativeContext.isError());
    assertTrue(buildNegativeContext.text().contains("context_lines"));

    ToolResult runMissingFilterContext = tools.execute(
        "ide_get_last_run_output",
        JsonParser.parseString("{\"context_lines\":2}").getAsJsonObject()
    );
    assertTrue(runMissingFilterContext.isError());
    assertTrue(runMissingFilterContext.text().contains("console_filter"));
    ToolResult termNegativeContext = tools.execute(
        "ide_get_terminal_output",
        JsonParser.parseString("{\"console_filter\":\"ERR\",\"context_lines\":-1}").getAsJsonObject()
    );
    assertTrue(termNegativeContext.isError());
    assertTrue(termNegativeContext.text().contains("context_lines"));
    ToolResult termMissingFilterContext = tools.execute(
        "ide_get_terminal_output",
        JsonParser.parseString("{\"context_lines\":2}").getAsJsonObject()
    );
    assertTrue(termMissingFilterContext.isError());
    assertTrue(termMissingFilterContext.text().contains("console_filter"));
    assertTrue(IdeMcpTools.isOperationalError("No terminal tab matching 'dev'. Available tabs: Local"));
    assertFalse(IdeMcpTools.isOperationalError("No non-AI-CLI terminal tab is open right now."));
    assertFalse(IdeMcpTools.isOperationalError("No active editor in project 'Demo' right now."));
    assertFalse(IdeMcpTools.isOperationalError(
        "No active text editor in project 'Demo' right now. Pass file_path to inspect a specific file or all_open=true.\n"
            + "hint: Check ide_get_project_selection."
    ));
    assertFalse(IdeMcpTools.isOperationalError(
        "No open text editors in project 'Demo' right now.\nhint: Check ide_get_project_selection."
    ));
    assertTrue(IdeMcpTools.isOperationalError(
        "File is not open in an editor tab in project 'Demo': src/A.java. "
            + "Open it with ide_navigate_to first to inspect live editor problems, or use JetBrains' get_file_problems for closed files."
    ));
    assertFalse(IdeMcpTools.isOperationalError(
        "No build or sync output available in the IDE.\nhint: Check ide_get_last_run_output."
    ));
    assertFalse(IdeMcpTools.isOperationalError(
        "No run or test output available in the IDE.\nhint: Check ide_get_last_build_output."
    ));
    assertFalse(IdeMcpTools.isOperationalError("All documents in project 'Demo' are already saved."));

    // Interrupted tool failure must not leave the caller thread interrupted across batch requests.
    Thread.currentThread().interrupt();
    try {
      ToolResult exceptionWithInterrupt = tools.execute(
          "ide_navigate_to",
          JsonParser.parseString("{\"file_path\":\"A.java\"}").getAsJsonObject()
      );
      assertTrue(exceptionWithInterrupt.isError());
      assertFalse(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
  }

  /**
   * Verifies that all expected tools are defined, sorted alphabetically, and have valid input schemas.
   */
  @Test
  void toolDefinitionsAreSortedAndWellFormed() {
    List<String> names = IdeMcpTools.TOOL_DEFINITIONS.stream()
        .map(t -> t.get("name").getAsString())
        .toList();
    assertEquals(EXPECTED_TOOLS, names);

    for (JsonObject tool : IdeMcpTools.TOOL_DEFINITIONS) {
      String name = tool.get("name").getAsString();
      assertFalse(tool.get("description").getAsString().isBlank(), "Blank description for " + name);
      assertTrue(IdeMcpTools.SERVER_INSTRUCTIONS.contains(name), "Missing instructions mention for " + name);

      JsonObject inputSchema = tool.getAsJsonObject("inputSchema");
      assertEquals("object", inputSchema.get("type").getAsString());
      assertFalse(inputSchema.get("additionalProperties").getAsBoolean(),
          "Expected additionalProperties=false for " + name);
      JsonObject properties = inputSchema.getAsJsonObject("properties");
      assertTrue(properties.has("project_path"), "Missing project_path property on " + name);
      String projectPathDesc = properties.getAsJsonObject("project_path").get("description").getAsString();
      if (!properties.has("file_path")) {
        assertFalse(projectPathDesc.contains("file_path"), "Unexpected file_path hint on " + name);
      }
      if (!properties.has("paths")) {
        assertFalse(projectPathDesc.contains("paths"), "Unexpected paths hint on " + name);
      }
    }

    JsonObject selectionSchema = IdeMcpTools.TOOL_DEFINITIONS.stream()
        .filter(t -> "ide_get_project_selection".equals(t.get("name").getAsString()))
        .findFirst()
        .orElseThrow()
        .getAsJsonObject("inputSchema");
    JsonObject selectionProps = selectionSchema.getAsJsonObject("properties");
    assertTrue(selectionProps.has("view"), "Missing view property on ide_get_project_selection");
    assertEquals("string", selectionProps.getAsJsonObject("view").get("type").getAsString());
    assertTrue(selectionProps.has("max_items"), "Missing max_items property on ide_get_project_selection");
    assertEquals("integer", selectionProps.getAsJsonObject("max_items").get("type").getAsString());
    assertNull(selectionSchema.get("required"));

    JsonObject navigateSchema = IdeMcpTools.TOOL_DEFINITIONS.stream()
        .filter(t -> "ide_navigate_to".equals(t.get("name").getAsString()))
        .findFirst()
        .orElseThrow()
        .getAsJsonObject("inputSchema");
    assertEquals(List.of("file_path"), navigateSchema.getAsJsonArray("required").asList().stream()
        .map(JsonElement::getAsString).toList());

    JsonObject activeProps = IdeMcpTools.TOOL_DEFINITIONS.stream()
        .filter(t -> "ide_get_active_editor".equals(t.get("name").getAsString()))
        .findFirst()
        .orElseThrow()
        .getAsJsonObject("inputSchema")
        .getAsJsonObject("properties");
    assertTrue(activeProps.has("file_path"), "Missing file_path property on ide_get_active_editor");
    assertEquals("string", activeProps.getAsJsonObject("file_path").get("type").getAsString());
    assertTrue(activeProps.has("start_line"));
    assertTrue(activeProps.has("end_line"));
    assertTrue(activeProps.has("include_content"));

    JsonObject openEditorsProps = IdeMcpTools.TOOL_DEFINITIONS.stream()
        .filter(t -> "ide_get_open_editors".equals(t.get("name").getAsString()))
        .findFirst()
        .orElseThrow()
        .getAsJsonObject("inputSchema")
        .getAsJsonObject("properties");
    assertTrue(openEditorsProps.has("unsaved_only"));

    JsonObject buildOutputProps = IdeMcpTools.TOOL_DEFINITIONS.stream()
        .filter(t -> "ide_get_last_build_output".equals(t.get("name").getAsString()))
        .findFirst()
        .orElseThrow()
        .getAsJsonObject("inputSchema")
        .getAsJsonObject("properties");
    assertTrue(buildOutputProps.has("console_filter"));
    assertTrue(buildOutputProps.has("context_lines"));
    assertEquals("integer", buildOutputProps.getAsJsonObject("context_lines").get("type").getAsString());
    assertEquals(0, buildOutputProps.getAsJsonObject("context_lines").get("default").getAsInt());

    JsonObject runOutputProps = IdeMcpTools.TOOL_DEFINITIONS.stream()
        .filter(t -> "ide_get_last_run_output".equals(t.get("name").getAsString()))
        .findFirst()
        .orElseThrow()
        .getAsJsonObject("inputSchema")
        .getAsJsonObject("properties");
    assertTrue(runOutputProps.has("context_lines"));

    JsonObject problemsProps = IdeMcpTools.TOOL_DEFINITIONS.stream()
        .filter(t -> "ide_get_editor_problems".equals(t.get("name").getAsString()))
        .findFirst()
        .orElseThrow()
        .getAsJsonObject("inputSchema")
        .getAsJsonObject("properties");
    assertTrue(problemsProps.has("start_line"));
    assertTrue(problemsProps.has("end_line"));
    JsonObject severityProp = problemsProps.getAsJsonObject("severity");
    assertEquals("warning", severityProp.get("default").getAsString());
    assertEquals(List.of("error", "warning", "all"), severityProp.getAsJsonArray("enum").asList().stream()
        .map(JsonElement::getAsString).toList());

    McpJsonRpcServer.ToolResult invalidSeverity = new IdeMcpTools().execute(
        "ide_get_editor_problems",
        JsonParser.parseString("{\"severity\":\"invalid\"}").getAsJsonObject()
    );
    assertTrue(invalidSeverity.isError());
    assertEquals("Invalid parameter 'severity': expected 'error', 'warning', or 'all'.", invalidSeverity.text());

    JsonObject fileSymbolsSchema = toolByName("ide_get_file_symbols").getAsJsonObject("inputSchema");
    assertEquals(List.of("file_path"), fileSymbolsSchema.getAsJsonArray("required").asList().stream()
        .map(JsonElement::getAsString).toList());
    JsonObject fileSymbolsProps = fileSymbolsSchema.getAsJsonObject("properties");
    assertEquals(IdeToolConstants.MAX_FILE_SYMBOL_DEPTH, fileSymbolsProps.getAsJsonObject("max_depth").get("default").getAsInt());
    assertTrue(toolDescription("rd", "ide_get_file_symbols").contains("Rider's `read_file`"));
    assertFalse(toolDescription("rd", "ide_get_file_symbols").contains("JetBrains"));

    JsonObject findRefsProps = toolByName("ide_find_references").getAsJsonObject("inputSchema")
        .getAsJsonObject("properties");
    assertEquals(IdeToolConstants.DEFAULT_SYMBOL_RESULTS, findRefsProps.getAsJsonObject("max_results").get("default").getAsInt());
    assertTrue(findRefsProps.has("symbol_name"));
    assertTrue(findRefsProps.has("path_prefix"));
    assertEquals("all", findRefsProps.getAsJsonObject("scope").get("default").getAsString());
    assertEquals(List.of("all", "production", "tests"),
        findRefsProps.getAsJsonObject("scope").getAsJsonArray("enum").asList().stream()
            .map(JsonElement::getAsString).toList());

    assertTrue(IdeMcpTools.SERVER_INSTRUCTIONS.contains("search_symbol"));
    assertTrue(IdeMcpTools.SERVER_INSTRUCTIONS.contains("before falling back to shell grep/rg"));
    assertTrue(IdeMcpTools.SERVER_INSTRUCTIONS.contains("For recent compile/sync or test/run failures"));

    String findRefsProjectPathDesc = toolByName("ide_find_references").getAsJsonObject("inputSchema")
        .getAsJsonObject("properties").getAsJsonObject("project_path").get("description").getAsString();
    assertTrue(findRefsProjectPathDesc.contains("path_prefix"));
    String implProjectPathDesc = toolByName("ide_get_implementations").getAsJsonObject("inputSchema")
        .getAsJsonObject("properties").getAsJsonObject("project_path").get("description").getAsString();
    assertTrue(implProjectPathDesc.contains("path_prefix"));

    List<JsonObject> copyA = IdeToolSchemas.toolDefinitions("iu");
    copyA.getFirst().addProperty("description", "mutated");
    List<JsonObject> copyB = IdeToolSchemas.toolDefinitions("iu");
    assertNotEquals("mutated", copyB.getFirst().get("description").getAsString());

    JsonObject implProps = toolByName("ide_get_implementations").getAsJsonObject("inputSchema")
        .getAsJsonObject("properties");
    assertEquals(IdeToolConstants.DEFAULT_SYMBOL_RESULTS, implProps.getAsJsonObject("max_results").get("default").getAsInt());
    assertEquals("all", implProps.getAsJsonObject("scope").get("default").getAsString());

    JsonObject defProps = toolByName("ide_go_to_definition").getAsJsonObject("inputSchema")
        .getAsJsonObject("properties");
    assertEquals(IdeToolConstants.DEFAULT_SYMBOL_RESULTS, defProps.getAsJsonObject("max_results").get("default").getAsInt());
    assertTrue(defProps.has("symbol_name"));

    JsonObject vcsDiffProps = toolByName("ide_get_vcs_diff").getAsJsonObject("inputSchema")
        .getAsJsonObject("properties");
    assertEquals("auto", vcsDiffProps.getAsJsonObject("source").get("default").getAsString());
    assertEquals(IdeToolConstants.DEFAULT_OUTPUT_MAX_LINES, vcsDiffProps.getAsJsonObject("max_lines").get("default").getAsInt());
    assertEquals(1, vcsDiffProps.getAsJsonObject("max_lines").get("minimum").getAsInt());
    assertEquals(IdeToolConstants.MAX_ALLOWED_LINES, vcsDiffProps.getAsJsonObject("max_lines").get("maximum").getAsInt());
    assertTrue(toolDescription("iu", "ide_get_vcs_diff").contains(Integer.toString(IdeToolConstants.MAX_CONTENT_CHARS)));
    assertTrue(vcsDiffProps.getAsJsonObject("file_path").get("description").getAsString().contains("active_diff"));
    assertEquals(
        List.of("auto", "active_diff", "selection", "commit", "changelist", "working_tree"),
        vcsDiffProps.getAsJsonObject("source").getAsJsonArray("enum").asList().stream()
            .map(JsonElement::getAsString).toList()
    );
    assertTrue(problemsProps.getAsJsonObject("start_line").get("description").getAsString().contains("per file"));
    assertEquals(1, problemsProps.getAsJsonObject("start_line").get("minimum").getAsInt());
    assertEquals(IdeToolConstants.MAX_PROBLEMS_ALLOWED_ITEMS, problemsProps.getAsJsonObject("max_items").get("maximum").getAsInt());
    assertEquals(0, buildOutputProps.getAsJsonObject("context_lines").get("minimum").getAsInt());
    assertEquals(IdeToolConstants.MAX_CONSOLE_CONTEXT_LINES, buildOutputProps.getAsJsonObject("context_lines").get("maximum").getAsInt());
  }

  /**
   * Verifies non-negative integer clamping preserves {@code 0} (e.g. {@code context_lines: 0})
   * while falling back to the default for missing/negative values and clamping to max.
   */
  @Test
  void clampNonNegativePreservesZeroAndBoundsRange() {
    assertEquals(0, IdeMcpTools.clampNonNegative(0, IdeToolConstants.DEFAULT_CONSOLE_CONTEXT_LINES, IdeToolConstants.MAX_CONSOLE_CONTEXT_LINES));
    assertEquals(IdeToolConstants.DEFAULT_CONSOLE_CONTEXT_LINES,
        IdeMcpTools.clampNonNegative(null, IdeToolConstants.DEFAULT_CONSOLE_CONTEXT_LINES, IdeToolConstants.MAX_CONSOLE_CONTEXT_LINES));
    assertEquals(IdeToolConstants.DEFAULT_CONSOLE_CONTEXT_LINES,
        IdeMcpTools.clampNonNegative(-1, IdeToolConstants.DEFAULT_CONSOLE_CONTEXT_LINES, IdeToolConstants.MAX_CONSOLE_CONTEXT_LINES));
    assertEquals(5, IdeMcpTools.clampNonNegative(5, IdeToolConstants.DEFAULT_CONSOLE_CONTEXT_LINES, IdeToolConstants.MAX_CONSOLE_CONTEXT_LINES));
    assertEquals(IdeToolConstants.MAX_CONSOLE_CONTEXT_LINES,
        IdeMcpTools.clampNonNegative(999, IdeToolConstants.DEFAULT_CONSOLE_CONTEXT_LINES, IdeToolConstants.MAX_CONSOLE_CONTEXT_LINES));
  }

  private static JsonObject toolByName(String toolName) {
    return IdeMcpTools.TOOL_DEFINITIONS.stream()
        .filter(t -> toolName.equals(t.get("name").getAsString()))
        .findFirst()
        .orElseThrow();
  }
}
