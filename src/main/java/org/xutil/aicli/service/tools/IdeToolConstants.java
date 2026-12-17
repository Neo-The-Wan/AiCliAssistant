package org.xutil.aicli.service.tools;

/**
 * Shared limits, timeouts, and tool window identifiers used by the IDE MCP tool implementations.
 */
public final class IdeToolConstants {

  /**
   * Default maximum number of lines returned by {@code ide_get_active_editor}.
   */
  public static final int DEFAULT_EDITOR_MAX_LINES = 400;

  /**
   * Default maximum number of lines returned per section by build/run output and VCS diff tools.
   */
  public static final int DEFAULT_OUTPUT_MAX_LINES = 200;

  /**
   * Default number of surrounding context lines included around {@code console_filter} matches.
   */
  public static final int DEFAULT_CONSOLE_CONTEXT_LINES = 0;

  /**
   * Upper bound for {@code context_lines} in build/run output tools.
   */
  public static final int MAX_CONSOLE_CONTEXT_LINES = 20;

  /**
   * Upper bound for {@code max_lines} parameters across editor and output tools.
   */
  public static final int MAX_ALLOWED_LINES = 2000;

  /**
   * Default maximum number of diagnostics returned by {@code ide_get_editor_problems}.
   */
  public static final int DEFAULT_PROBLEMS_MAX_ITEMS = 100;

  /**
   * Upper bound for {@code max_items} in {@code ide_get_editor_problems}.
   */
  public static final int MAX_PROBLEMS_ALLOWED_ITEMS = 500;

  /**
   * Default maximum number of recent notifications returned by {@code ide_get_ide_status}.
   */
  public static final int DEFAULT_NOTIFICATIONS_MAX_ITEMS = 10;

  /**
   * Upper bound for {@code max_notifications} in {@code ide_get_ide_status}.
   */
  public static final int MAX_NOTIFICATIONS_ALLOWED_ITEMS = 50;

  /**
   * Maximum character budget for file or console content slices.
   */
  public static final int MAX_CONTENT_CHARS = 100_000;

  /**
   * Maximum character budget for selected editor text.
   */
  public static final int MAX_SELECTION_CHARS = 50_000;

  /**
   * Maximum number of caret coordinates listed when multiple carets are active.
   */
  public static final int MAX_CARETS_REPORTED = 20;

  /**
   * Maximum character budget for each IDE notification body returned by {@code ide_get_ide_status}.
   */
  public static final int MAX_NOTIFICATION_CONTENT_CHARS = 400;

  /**
   * Maximum number of tree nodes rendered in build/run output tools.
   */
  public static final int MAX_OUTPUT_TREE_NODES = 500;

  /**
   * Maximum number of tree nodes scanned when {@code failures_only} is {@code true} in build/run output tools.
   */
  public static final int MAX_OUTPUT_TREE_FAILURE_SCAN_NODES = 10_000;

  /**
   * Maximum tree depth traversed when capturing build/run output trees.
   */
  public static final int MAX_OUTPUT_TREE_DEPTH = 12;

  /**
   * Maximum character budget for draft commit message returned by {@code ide_get_project_selection}.
   */
  public static final int MAX_COMMIT_MESSAGE_CHARS = 4_000;

  /**
   * Default maximum number of non-file tree/list/table selection labels collected per view.
   */
  public static final int MAX_NON_FILE_SELECTION_LABELS = 100;

  /**
   * Upper bound for {@code max_items} in {@code ide_get_project_selection}.
   */
  public static final int MAX_SELECTION_ALLOWED_ITEMS = 500;

  /**
   * Minimum per-pane line budget when splitting {@code max_lines} across Diff/multi-pane editors.
   */
  static final int MIN_PANE_LINES = 20;

  /**
   * Minimum per-pane character budget when splitting {@link #MAX_CONTENT_CHARS} across Diff/multi-pane editors.
   */
  static final int MIN_PANE_CHARS = 10_000;

  /**
   * Maximum wait time in milliseconds for EDT and bounded VFS operations.
   */
  static final long EDT_TIMEOUT_MS = 10_000L;

  /**
   * Maximum wait time in milliseconds for saving all documents on the EDT.
   */
  static final long SAVE_EDT_TIMEOUT_MS = 10_000L;

  /**
   * Default maximum number of symbol results returned by {@code ide_find_references},
   * {@code ide_get_implementations}, and {@code ide_go_to_definition}.
   */
  public static final int DEFAULT_SYMBOL_RESULTS = 30;

  /**
   * Upper bound for {@code max_results} in {@code ide_find_references},
   * {@code ide_get_implementations}, and {@code ide_go_to_definition}.
   */
  public static final int MAX_SYMBOL_RESULTS = 200;

  /**
   * Maximum characters included per source line excerpt returned by {@code ide_find_references},
   * {@code ide_get_implementations}, and {@code ide_go_to_definition}.
   */
  public static final int MAX_REFERENCE_LINE_CHARS = 240;

  /**
   * Maximum outline nodes returned by {@code ide_get_file_symbols}.
   */
  public static final int MAX_FILE_SYMBOL_NODES = 400;

  /**
   * Maximum nesting depth traversed by {@code ide_get_file_symbols}.
   */
  public static final int MAX_FILE_SYMBOL_DEPTH = 10;

  /**
   * Maximum characters included per symbol label in {@code ide_get_file_symbols}.
   */
  public static final int MAX_OUTLINE_LABEL_CHARS = 160;

  /**
   * Maximum characters included per symbol signature/detail suffix in {@code ide_get_file_symbols}.
   */
  public static final int MAX_OUTLINE_DETAIL_CHARS = 80;

  /**
   * Tool window ID used by Rider for its Unit Tests view.
   */
  public static final String UNIT_TESTS_TOOL_WINDOW_ID = "Unit Tests";

  private IdeToolConstants() {
  }
}
