package org.xutil.aicli.action;

import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.project.*;
import org.jetbrains.annotations.*;

import java.util.*;

/**
 * Context-menu and Keymap actions that immediately dispatch a preset AI CLI instruction with
 * the current editor, Diff, Project View / Solution Explorer, Commit/Changes, Git Log / Compare
 * Branches, or Build/Run/Test context without opening the modal dialog.
 */
public abstract class AskAiCliPresetAction extends DumbAwareAction {

  /**
   * Preset label and instruction pair shared between the context submenu and {@link AskAiCliDialog}.
   *
   * @param label                 concise UI label shown in the submenu and dialog buttons
   * @param instruction           instruction text prepended to the formatted context prompt
   * @param supportsOutputContext whether this preset is shown for Build/Run/Test output contexts
   */
  record Preset(@NotNull String label, @NotNull String instruction, boolean supportsOutputContext) {
  }

  /**
   * Action identifier for the Document preset registered in {@code plugin.xml}.
   */
  public static final String DOCUMENT_ACTION_ID = "org.xutil.aicli.AskDocumentAction";
  /**
   * Action identifier for the Explain preset registered in {@code plugin.xml}.
   */
  public static final String EXPLAIN_ACTION_ID = "org.xutil.aicli.AskExplainAction";
  /**
   * Action identifier for the Fix preset registered in {@code plugin.xml}.
   */
  public static final String FIX_ACTION_ID = "org.xutil.aicli.AskFixAction";
  /**
   * Action identifier for the Review preset registered in {@code plugin.xml}.
   */
  public static final String REVIEW_ACTION_ID = "org.xutil.aicli.AskReviewAction";
  /**
   * Action identifier for the Simplify preset registered in {@code plugin.xml}.
   */
  public static final String SIMPLIFY_ACTION_ID = "org.xutil.aicli.AskSimplifyAction";
  /**
   * Action identifier for the Test preset registered in {@code plugin.xml}.
   */
  public static final String TEST_ACTION_ID = "org.xutil.aicli.AskTestAction";

  private static final Preset DOCUMENT = new Preset(
      "Document",
      "Add or update concise, non-trivial documentation comments (purpose, contracts, and edge cases) matching project style without modifying code",
      false
  );
  private static final Preset EXPLAIN = new Preset(
      "Explain",
      "Explain concisely (purpose, key flow or root cause, and non-obvious details) without modifying files",
      true
  );
  private static final Preset FIX = new Preset(
      "Fix",
      "Find, fix, and verify the root cause (tests, build, or IDE diagnostics) with minimal, targeted changes without over-engineering",
      true
  );
  private static final Preset REVIEW = new Preset(
      "Review",
      "Review for bugs, edge cases, and regressions prioritized by severity (with exact file/line references; skip minor style issues) without modifying files or over-engineering",
      false
  );
  private static final Preset SIMPLIFY = new Preset(
      "Simplify",
      "Simplify for clarity and readability (reduce nesting/duplication, preserve behavior and edge-case guards) without over-engineering or unnecessary abstractions",
      false
  );
  private static final Preset TEST = new Preset(
      "Test",
      "Write and run focused unit tests covering behavior, edge cases, and failure paths matching project conventions without over-engineering or altering production behavior",
      false
  );

  /**
   * All registered Ask AI CLI quick-action presets in menu display order.
   */
  static final List<Preset> PRESETS = List.of(DOCUMENT, EXPLAIN, FIX, REVIEW, SIMPLIFY, TEST);

  /**
   * Returns the subset of {@link #PRESETS} applicable to {@code context}.
   *
   * @param context resolved invocation context
   * @return presets supported for {@code context}
   */
  static @NotNull List<Preset> presetsForContext(@NotNull AskPromptContext context) {
    if (!context.isOutputContext()) {
      return PRESETS;
    }
    return PRESETS.stream().filter(Preset::supportsOutputContext).toList();
  }

  private final String menuLabel;
  private final String instruction;
  private final boolean supportsOutputContext;

  /**
   * Initializes a context-aware preset action with its label, instruction, and description.
   *
   * @param preset      preset configuration (label, instruction, output-context visibility)
   * @param description localized action description matching {@code plugin.xml}
   */
  protected AskAiCliPresetAction(
      @NotNull Preset preset,
      @NotNull String description
  ) {
    super("AI CLI: " + preset.label(), description, null);
    this.menuLabel = preset.label();
    this.instruction = preset.instruction();
    this.supportsOutputContext = preset.supportsOutputContext();
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public @NotNull ActionUpdateThread getActionUpdateThread() {
    return ActionUpdateThread.BGT;
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public void update(@NotNull AnActionEvent e) {
    Presentation presentation = e.getPresentation();
    presentation.setEnabledAndVisible(AskPromptContext.isActionVisible(e, supportsOutputContext));
    presentation.setText(e.isFromContextMenu() ? menuLabel : "AI CLI: " + menuLabel);
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public void actionPerformed(@NotNull AnActionEvent e) {
    Project project = e.getProject();
    if (project == null || project.isDisposed()) return;
    AskPromptContext context = AskPromptContext.fromActionEvent(e, project);
    AskAiCliAction.dispatchPrompt(project, context.buildPrompt(instruction));
  }

  /**
   * Immediately asks the AI CLI to add or update documentation comments for the current context.
   */
  public static final class Document extends AskAiCliPresetAction {
    /**
     * Creates the Document preset action.
     */
    public Document() {
      super(DOCUMENT,
          "Add or update concise, non-trivial documentation comments without modifying code for the current editor, Project View / Solution Explorer, Commit/Changes, or Git Log / Compare Branches context with AI CLI");
    }
  }

  /**
   * Immediately asks the AI CLI to explain the current context without modifying files.
   */
  public static final class Explain extends AskAiCliPresetAction {
    /**
     * Creates the Explain preset action.
     */
    public Explain() {
      super(EXPLAIN,
          "Explain concisely (purpose, key flow, or root cause) without modifying files for the current editor, Project View / Solution Explorer, Commit/Changes, Git Log / Compare Branches, or Build/Run/Test context with AI CLI");
    }
  }

  /**
   * Immediately asks the AI CLI to find, fix, and verify root-cause issues in the current context.
   */
  public static final class Fix extends AskAiCliPresetAction {
    /**
     * Creates the Fix preset action.
     */
    public Fix() {
      super(FIX,
          "Find, fix, and verify root-cause issues with minimal, targeted changes without over-engineering in the current editor, Project View / Solution Explorer, Commit/Changes, Git Log / Compare Branches, or Build/Run/Test context with AI CLI");
    }
  }

  /**
   * Immediately asks the AI CLI to review the current context without modifying files.
   */
  public static final class Review extends AskAiCliPresetAction {
    /**
     * Creates the Review preset action.
     */
    public Review() {
      super(REVIEW,
          "Review the current editor, Project View / Solution Explorer, Commit/Changes, or Git Log / Compare Branches context for bugs, edge cases, and regressions prioritized by severity without modifying files or over-engineering with AI CLI");
    }
  }

  /**
   * Immediately asks the AI CLI to simplify the current context without changing behavior.
   */
  public static final class Simplify extends AskAiCliPresetAction {
    /**
     * Creates the Simplify preset action.
     */
    public Simplify() {
      super(SIMPLIFY,
          "Simplify for clarity and readability while preserving behavior and edge-case guards without over-engineering in the current editor, Project View / Solution Explorer, Commit/Changes, or Git Log / Compare Branches context with AI CLI");
    }
  }

  /**
   * Immediately asks the AI CLI to write and run focused unit tests for the current context.
   */
  public static final class Test extends AskAiCliPresetAction {
    /**
     * Creates the Test preset action.
     */
    public Test() {
      super(TEST,
          "Write and run focused unit tests covering behavior, edge cases, and failure paths matching project conventions without over-engineering in the current editor, Project View / Solution Explorer, Commit/Changes, or Git Log / Compare Branches context with AI CLI");
    }
  }
}
