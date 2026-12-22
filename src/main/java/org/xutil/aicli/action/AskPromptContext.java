package org.xutil.aicli.action;

import com.intellij.build.*;
import com.intellij.execution.ui.*;
import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.application.*;
import com.intellij.openapi.editor.*;
import com.intellij.openapi.fileEditor.*;
import com.intellij.openapi.project.*;
import com.intellij.openapi.vfs.*;
import com.intellij.openapi.wm.*;
import com.intellij.ui.content.*;
import org.jetbrains.annotations.*;
import org.xutil.aicli.service.tools.*;
import org.xutil.aicli.settings.*;
import org.xutil.aicli.settings.AiCliSettings.*;
import org.xutil.aicli.vcs.*;

import javax.swing.*;
import javax.swing.tree.*;
import java.awt.*;
import java.util.*;
import java.util.List;
import java.util.regex.*;

/**
 * Captures editor, Diff, Project View, VCS, or Build/Run/Test context for
 * {@link AskAiCliAction} and formats compact single-line prompts pointing the active AI CLI
 * ({@code agy} or {@code copilot}) to live IDE MCP tools.
 */
final class AskPromptContext {

  private static final int MAX_INLINE_FILES = 3;
  private static final int MAX_INLINE_COMMITS = 3;
  private static final int MAX_COMMIT_SUBJECT_CHARS = 80;
  private static final int MAX_OUTPUT_EXCERPT_CHARS = 120;
  private static final Pattern SAFE_GIT_REF_TOKEN = Pattern.compile("[A-Za-z0-9._/@^~:+=-]+");
  private static final String UNSAVED_BUFFER_LABEL = "(unsaved buffer)";
  private static final String ACTIVE_DIFF_LABEL = "(active diff)";
  private static final String TEST_TREE_POPUP_PLACE = "TestTreeViewPopup";
  private static final String RIDER_UNIT_TEST_SESSION_POPUP_PLACE = "UnitTests.SessionPopup";
  private static final String CONSOLE_POPUP_PLACE_PREFIX = "Console";
  private static final DataKey<Object> TEST_FRAMEWORK_MODEL_KEY = DataKey.create("testFrameworkModel.dataId");

  /**
   * Classification of the resolved IDE action invocation context.
   */
  enum Kind {
    /**
     * Active text selection inside an editor.
     */
    EDITOR_SELECTION,
    /**
     * Cursor location inside an editor without selection.
     */
    EDITOR_CURSOR,
    /**
     * Diff viewer editor context.
     */
    DIFF_EDITOR,
    /**
     * Non-text editor tab (e.g. designer or preview).
     */
    NON_TEXT_EDITOR,
    /**
     * Selected files or directories in a tool window or editor tab.
     */
    FILES,
    /**
     * VCS log, commit, or branch comparison context.
     */
    VCS_LOG,
    /**
     * Build or sync tool window output context.
     */
    BUILD_OUTPUT,
    /**
     * Run, test, or debug console output context.
     */
    RUN_OUTPUT,
    /**
     * Fallback project-wide invocation context.
     */
    PROJECT
  }

  /**
   * Extracted VCS log, commit, or branch-comparison metadata included in prompt summaries.
   *
   * @param branchRange   branch comparison range (e.g. {@code "main..feature"}), or {@code null}
   * @param commitRefs    selected short commit hashes/references
   * @param commitSubject single commit subject excerpt when one commit is selected, or {@code null}
   * @param changeRange   revision range across selected changes, or {@code null}
   */
  record VcsContext(
      @Nullable String branchRange,
      @NotNull List<String> commitRefs,
      @Nullable String commitSubject,
      @Nullable String changeRange
  ) {
    /**
     * Empty VCS metadata sentinel.
     */
    static final VcsContext EMPTY = new VcsContext(null, List.of(), null, null);

    /**
     * Normalizes multiline strings and truncates commit subjects.
     */
    VcsContext {
      branchRange = sanitizeSingleLine(branchRange);
      commitRefs = commitRefs.stream()
          .map(AskPromptContext::sanitizeSingleLine)
          .filter(Objects::nonNull)
          .distinct()
          .toList();
      commitSubject = sanitizeExcerpt(commitSubject, MAX_COMMIT_SUBJECT_CHARS);
      changeRange = sanitizeSingleLine(changeRange);
    }

    /**
     * Returns {@code true} when no branch range, commit refs, or revision range were captured.
     *
     * @return {@code true} if empty
     */
    boolean isEmpty() {
      return branchRange == null && commitRefs.isEmpty() && changeRange == null;
    }
  }

  private final Kind kind;
  private final String summary;
  private final @Nullable String filePath;
  private final int startLine;
  private final int endLine;
  private final List<String> selectedPaths;
  private final VcsContext vcsContext;
  private final @Nullable String tabName;
  private final @Nullable String excerpt;
  private final boolean unitTests;
  private final boolean activeEditorTab;
  private final @Nullable String projectPath;

  private AskPromptContext(
      @NotNull Kind kind,
      @NotNull String summary,
      @Nullable String filePath,
      int startLine,
      int endLine,
      @NotNull List<String> selectedPaths,
      @NotNull VcsContext vcsContext,
      @Nullable String tabName,
      @Nullable String excerpt,
      boolean unitTests,
      boolean activeEditorTab,
      @Nullable String projectPath
  ) {
    this.kind = kind;
    this.summary = summary;
    this.filePath = filePath;
    this.startLine = startLine;
    this.endLine = endLine;
    this.selectedPaths = List.copyOf(selectedPaths);
    this.vcsContext = vcsContext;
    this.tabName = tabName;
    this.excerpt = excerpt;
    this.unitTests = unitTests;
    this.activeEditorTab = activeEditorTab;
    this.projectPath = sanitizeSingleLine(projectPath);
  }

  private AskPromptContext(
      @NotNull Kind kind,
      @NotNull String summary,
      @Nullable String filePath,
      int startLine,
      int endLine,
      @NotNull List<String> selectedPaths
  ) {
    this(kind, summary, filePath, startLine, endLine, selectedPaths, VcsContext.EMPTY, null, null, false, true, null);
  }

  /**
   * Creates an editor-selection context assuming an active editor tab.
   *
   * @param filePath  target file path or {@value #ACTIVE_DIFF_LABEL}
   * @param startLine 1-based start line
   * @param endLine   1-based end line
   * @return constructed context
   */
  static @NotNull AskPromptContext editorSelection(@NotNull String filePath, int startLine, int endLine) {
    return editorSelection(filePath, startLine, endLine, true);
  }

  /**
   * Creates an editor-selection context specifying whether the source editor is an active tab.
   *
   * @param filePath        target file path or {@value #ACTIVE_DIFF_LABEL}
   * @param startLine       1-based start line
   * @param endLine         1-based end line
   * @param activeEditorTab {@code true} when backed by the active main editor tab
   * @return constructed context
   */
  static @NotNull AskPromptContext editorSelection(
      @NotNull String filePath,
      int startLine,
      int endLine,
      boolean activeEditorTab
  ) {
    int normalizedStart = Math.max(1, startLine);
    int normalizedEnd = Math.max(normalizedStart, endLine);
    String lineLabel = normalizedStart == normalizedEnd
        ? String.valueOf(normalizedStart)
        : normalizedStart + "-" + normalizedEnd;
    String cleanFilePath = Objects.requireNonNullElse(sanitizeSingleLine(filePath), UNSAVED_BUFFER_LABEL);
    String summaryLabel = ACTIVE_DIFF_LABEL.equals(cleanFilePath) ? "Active diff" : cleanFilePath;
    return new AskPromptContext(
        Kind.EDITOR_SELECTION,
        summaryLabel + ":" + lineLabel,
        cleanFilePath,
        normalizedStart,
        normalizedEnd,
        List.of(),
        VcsContext.EMPTY,
        null,
        null,
        false,
        activeEditorTab,
        null
    );
  }

  /**
   * Creates an editor-cursor context assuming an active editor tab.
   *
   * @param filePath target file path or {@value #ACTIVE_DIFF_LABEL}
   * @param line     1-based caret line
   * @return constructed context
   */
  static @NotNull AskPromptContext editorCursor(@NotNull String filePath, int line) {
    return editorCursor(filePath, line, true);
  }

  /**
   * Creates an editor-cursor context specifying whether the source editor is an active tab.
   *
   * @param filePath        target file path or {@value #ACTIVE_DIFF_LABEL}
   * @param line            1-based caret line
   * @param activeEditorTab {@code true} when backed by the active main editor tab
   * @return constructed context
   */
  static @NotNull AskPromptContext editorCursor(@NotNull String filePath, int line, boolean activeEditorTab) {
    int normalizedLine = Math.max(1, line);
    String cleanFilePath = Objects.requireNonNullElse(sanitizeSingleLine(filePath), UNSAVED_BUFFER_LABEL);
    String summaryLabel = ACTIVE_DIFF_LABEL.equals(cleanFilePath) ? "Active diff" : cleanFilePath;
    return new AskPromptContext(
        Kind.EDITOR_CURSOR,
        summaryLabel + ":" + normalizedLine,
        cleanFilePath,
        normalizedLine,
        normalizedLine,
        List.of(),
        VcsContext.EMPTY,
        null,
        null,
        false,
        activeEditorTab,
        null
    );
  }

  /**
   * Creates a Diff-editor context for the given display path or active diff viewer.
   *
   * @param displayPath optional display path of the diff target
   * @return constructed context
   */
  static @NotNull AskPromptContext diffEditor(@Nullable String displayPath) {
    String clean = sanitizeSingleLine(displayPath);
    String summary = clean != null ? "Diff: " + clean : "Active diff";
    return new AskPromptContext(Kind.DIFF_EDITOR, summary, clean, 0, 0, List.of());
  }

  /**
   * Creates a non-text editor context (e.g. designer, preview, or binary tab).
   *
   * @param targetLabel display label of the editor tab
   * @return constructed context
   */
  static @NotNull AskPromptContext nonTextEditor(@NotNull String targetLabel) {
    String clean = Objects.requireNonNullElse(sanitizeSingleLine(targetLabel), targetLabel.trim());
    return new AskPromptContext(Kind.NON_TEXT_EDITOR, clean, clean, 0, 0, List.of());
  }

  /**
   * Creates a file/directory selection context without extra VCS log metadata.
   *
   * @param displayPaths selected file or directory paths
   * @return constructed context
   */
  static @NotNull AskPromptContext files(@NotNull List<String> displayPaths) {
    return files(displayPaths, VcsContext.EMPTY);
  }

  /**
   * Creates a file/directory selection context optionally enriched with VCS log/branch metadata.
   *
   * @param displayPaths selected file or directory paths
   * @param vcsContext   optional VCS metadata
   * @return constructed context
   */
  static @NotNull AskPromptContext files(@NotNull List<String> displayPaths, @NotNull VcsContext vcsContext) {
    List<String> nonBlank = displayPaths.stream()
        .map(AskPromptContext::sanitizeSingleLine)
        .filter(Objects::nonNull)
        .distinct()
        .toList();
    if (nonBlank.isEmpty()) {
      return vcsContext.isEmpty() ? projectContext("workspace") : vcsLog(vcsContext);
    }
    String baseSummary = nonBlank.size() == 1
        ? nonBlank.getFirst()
        : nonBlank.size() + " selected items";
    String summary = appendVcsSummarySuffix(baseSummary, vcsContext);
    return new AskPromptContext(Kind.FILES, summary, null, 0, 0, nonBlank, vcsContext, null, null, false, true, null);
  }

  /**
   * Creates a VCS log / Compare Branches context from captured {@code vcsContext}.
   *
   * @param vcsContext captured branch/commit/revision metadata
   * @return constructed context
   */
  static @NotNull AskPromptContext vcsLog(@NotNull VcsContext vcsContext) {
    if (vcsContext.isEmpty()) {
      return projectContext("workspace");
    }
    String summary;
    List<String> commits = vcsContext.commitRefs();
    String range = vcsContext.branchRange();
    if (commits.isEmpty()) {
      summary = range != null
          ? "Compare " + range
          : "Revisions " + vcsContext.changeRange();
    } else if (commits.size() == 1) {
      String commitLabel = "Commit " + commits.getFirst();
      if (range != null) {
        summary = commitLabel + " (" + range + ")";
      } else if (vcsContext.commitSubject() != null) {
        summary = commitLabel + ": " + vcsContext.commitSubject();
      } else {
        summary = commitLabel;
      }
    } else {
      String commitsLabel = commits.size() + " selected commits";
      summary = range != null ? commitsLabel + " (" + range + ")" : commitsLabel;
    }
    return new AskPromptContext(Kind.VCS_LOG, summary, null, 0, 0, List.of(), vcsContext, null, null, false, true, null);
  }

  private static @NotNull String appendVcsSummarySuffix(@NotNull String baseSummary, @NotNull VcsContext vcsContext) {
    if (vcsContext.branchRange() != null) {
      return baseSummary + " (" + vcsContext.branchRange() + ")";
    }
    if (!vcsContext.commitRefs().isEmpty()) {
      String commitLabel = vcsContext.commitRefs().size() == 1
          ? vcsContext.commitRefs().getFirst()
          : vcsContext.commitRefs().size() + " commits";
      return baseSummary + " @ " + commitLabel;
    }
    if (vcsContext.changeRange() != null) {
      return baseSummary + " (" + vcsContext.changeRange() + ")";
    }
    return baseSummary;
  }

  /**
   * Creates a Build/Sync output context.
   *
   * @param tabName optional Build/Sync tab name
   * @param excerpt optional selected console/tree excerpt
   * @return constructed context
   */
  static @NotNull AskPromptContext buildOutput(@Nullable String tabName, @Nullable String excerpt) {
    String cleanTab = sanitizeSingleLine(tabName);
    String cleanExcerpt = sanitizeExcerpt(excerpt);
    String summary = cleanTab != null ? "Build: " + cleanTab : "Build output";
    return new AskPromptContext(Kind.BUILD_OUTPUT, summary, null, 0, 0, List.of(), VcsContext.EMPTY, cleanTab, cleanExcerpt, false, true, null);
  }

  /**
   * Creates a Run/Debug/Test or Rider Unit Tests output context.
   *
   * @param tabName   optional tab name
   * @param excerpt   optional selected console/tree excerpt
   * @param unitTests {@code true} for Rider Unit Tests tabs
   * @return constructed context
   */
  static @NotNull AskPromptContext runOutput(@Nullable String tabName, @Nullable String excerpt, boolean unitTests) {
    String cleanTab = sanitizeSingleLine(tabName);
    String cleanExcerpt = sanitizeExcerpt(excerpt);
    String prefix = unitTests ? "Unit Tests" : "Run";
    String summary = cleanTab != null ? prefix + ": " + cleanTab : prefix + " output";
    return new AskPromptContext(Kind.RUN_OUTPUT, summary, null, 0, 0, List.of(), VcsContext.EMPTY, cleanTab, cleanExcerpt, unitTests, true, null);
  }

  /**
   * Creates a fallback project-wide context when no specific editor, file, or output item is targeted.
   *
   * @param projectName display name of the active project
   * @return constructed context
   */
  static @NotNull AskPromptContext projectContext(@NotNull String projectName) {
    String clean = Objects.requireNonNullElse(sanitizeSingleLine(projectName), "workspace");
    return new AskPromptContext(Kind.PROJECT, "Project " + clean, null, 0, 0, List.of());
  }

  /**
   * Returns a copy of this context scoped to {@code targetProjectPath} for multi-project disambiguation.
   *
   * @param targetProjectPath project base path or identifier
   * @return updated context (or {@code this} if unchanged)
   */
  @NotNull AskPromptContext withProjectPath(@Nullable String targetProjectPath) {
    String clean = trimToNull(targetProjectPath);
    if (clean == null || clean.equals(projectPath)) {
      return this;
    }
    return new AskPromptContext(
        kind, summary, filePath, startLine, endLine, selectedPaths, vcsContext, tabName, excerpt, unitTests, activeEditorTab, clean
    );
  }

  /**
   * Determines whether the {@code Ask AI CLI} action should be enabled and visible for {@code e},
   * hiding it on non-Build/Run/Test console popups.
   *
   * @param e action update event
   * @return {@code true} if the action should be shown
   */
  static boolean isActionVisible(@NotNull AnActionEvent e) {
    return isActionVisible(e, true);
  }

  /**
   * Determines whether the action should be enabled and visible for {@code e}, restricting
   * console popups according to {@code supportsOutputContext}.
   *
   * @param e                     action update event
   * @param supportsOutputContext whether the action supports Build/Run/Test output contexts
   * @return {@code true} if the action should be shown
   */
  static boolean isActionVisible(@NotNull AnActionEvent e, boolean supportsOutputContext) {
    Project project = e.getProject();
    if (project == null || project.isDisposed()) {
      return false;
    }
    boolean consolePopup = e.isFromContextMenu() && isConsolePopupEvent(e);
    if (consolePopup) {
      return supportsOutputContext && isOutputContextEvent(e, project);
    }
    if (!supportsOutputContext && isOutputContextEvent(e, project)) {
      return false;
    }
    return true;
  }

  /**
   * Returns {@code true} when {@code e} originates from a Build, Run, Debug, Unit Tests, or
   * Services run/test output context.
   *
   * @param e       action event
   * @param project current project, or {@code null}
   * @return {@code true} if targeting Build/Run/Test output
   */
  static boolean isOutputContextEvent(@NotNull AnActionEvent e, @Nullable Project project) {
    return resolveOutputTarget(e, project) != null;
  }

  private enum OutputKind {
    BUILD,
    RUN,
    UNIT_TESTS
  }

  private static boolean isConsolePopupEvent(@NotNull AnActionEvent e) {
    if (e.getData(ConsoleView.DATA_KEY) != null) {
      return true;
    }
    String place = e.getPlace();
    return place != null && place.startsWith(CONSOLE_POPUP_PLACE_PREFIX);
  }

  private static @Nullable OutputKind resolveOutputTarget(@NotNull AnActionEvent e, @Nullable Project project) {
    ToolWindow toolWindow = e.getData(PlatformDataKeys.TOOL_WINDOW);
    String toolWindowId = toolWindow != null ? toolWindow.getId() : e.getData(PlatformDataKeys.TOOL_WINDOW_ID);
    if (BuildContentManager.TOOL_WINDOW_ID.equals(toolWindowId)) {
      return OutputKind.BUILD;
    }
    if (IdeToolConstants.UNIT_TESTS_TOOL_WINDOW_ID.equals(toolWindowId)
        || RIDER_UNIT_TEST_SESSION_POPUP_PLACE.equals(e.getPlace())) {
      return OutputKind.UNIT_TESTS;
    }
    if (ToolWindowId.RUN.equals(toolWindowId)
        || ToolWindowId.DEBUG.equals(toolWindowId)
        || TEST_TREE_POPUP_PLACE.equals(e.getPlace())
        || e.getData(TEST_FRAMEWORK_MODEL_KEY) != null) {
      return OutputKind.RUN;
    }
    if (ToolWindowId.SERVICES.equals(toolWindowId)
        && project != null
        && !project.isDisposed()
        && isConsolePopupEvent(e)) {
      RunContentManager rcm = RunContentManager.getInstanceIfCreated(project);
      if (rcm != null && findMatchingRunDescriptor(e, rcm) != null) {
        return OutputKind.RUN;
      }
    }
    return null;
  }

  private static @Nullable RunContentDescriptor findMatchingRunDescriptor(
      @NotNull AnActionEvent e,
      @NotNull RunContentManager rcm
  ) {
    ContentManager cm = e.getData(PlatformDataKeys.TOOL_WINDOW_CONTENT_MANAGER);
    if (cm == null) {
      cm = e.getData(PlatformDataKeys.CONTENT_MANAGER);
    }
    ConsoleView console = e.getData(ConsoleView.DATA_KEY);
    Component contextComp = e.getData(PlatformCoreDataKeys.CONTEXT_COMPONENT);
    Application app = ApplicationManager.getApplication();
    if (app != null && !app.isDisposed() && !app.isDispatchThread()) {
      ContentManager resolvedCm = cm;
      return e.getUpdateSession().compute(
          AskPromptContext.class,
          "findMatchingRunDescriptor",
          ActionUpdateThread.EDT,
          () -> findMatchingRunDescriptorOnEdt(resolvedCm, rcm, console, contextComp)
      );
    }
    return findMatchingRunDescriptorOnEdt(cm, rcm, console, contextComp);
  }

  private static @Nullable RunContentDescriptor findMatchingRunDescriptorOnEdt(
      @Nullable ContentManager cm,
      @NotNull RunContentManager rcm,
      @Nullable ConsoleView console,
      @Nullable Component contextComp
  ) {
    if (cm != null && !cm.isDisposed()) {
      Content selectedContent = cm.getSelectedContent();
      RunContentDescriptor byUserData = selectedContent != null
          ? selectedContent.getUserData(RunContentDescriptor.DESCRIPTOR_KEY)
          : null;
      if (byUserData != null && descriptorOwnsConsole(byUserData, console, contextComp)) {
        return byUserData;
      }
      if (selectedContent != null) {
        for (RunContentDescriptor descriptor : rcm.getAllDescriptors()) {
          if (descriptor != null && selectedContent.equals(descriptor.getAttachedContent())
              && descriptorOwnsConsole(descriptor, console, contextComp)) {
            return descriptor;
          }
        }
      }
    }
    RunContentDescriptor selected = rcm.getSelectedContent();
    if (selected != null && descriptorOwnsConsole(selected, console, contextComp)) {
      return selected;
    }
    for (RunContentDescriptor descriptor : rcm.getAllDescriptors()) {
      if (descriptor != null && descriptor != selected && descriptorOwnsConsole(descriptor, console, contextComp)) {
        return descriptor;
      }
    }
    return null;
  }

  /**
   * Returns {@code true} when {@code descriptor} owns or wraps {@code console} (or, on the EDT
   * or without an active {@link Application}, contains {@code contextComp} in its Swing
   * component hierarchy).
   *
   * @param descriptor  run content descriptor to inspect
   * @param console     console view extracted from the event, or {@code null}
   * @param contextComp Swing context component from the event, or {@code null}
   * @return {@code true} if {@code descriptor} corresponds to the console/component
   */
  static boolean descriptorOwnsConsole(
      @NotNull RunContentDescriptor descriptor,
      @Nullable ConsoleView console,
      @Nullable Component contextComp
  ) {
    ExecutionConsole execConsole = descriptor.getExecutionConsole();
    if (console != null && ConsoleWrapperReflector.consoleMatchesOrWraps(execConsole, console)) {
      return true;
    }
    Application app = ApplicationManager.getApplication();
    if (contextComp != null && (app == null || app.isDispatchThread())) {
      JComponent execComp = execConsole != null ? execConsole.getComponent() : null;
      if (execComp != null && (execComp == contextComp || SwingUtilities.isDescendingFrom(contextComp, execComp))) {
        return true;
      }
      JComponent descComp = descriptor.getComponent();
      return descComp != null && (descComp == contextComp || SwingUtilities.isDescendingFrom(contextComp, descComp));
    }
    return false;
  }

  /**
   * Extracts the most specific {@link AskPromptContext} for {@code e} (Build/Run/Test output,
   * active text or Diff/non-text editor, selected Project View/VCS items, VCS log/branch range,
   * or project-level fallback).
   *
   * @param e       invoking action event
   * @param project owning project
   * @return resolved prompt context
   */
  static @NotNull AskPromptContext fromActionEvent(@NotNull AnActionEvent e, @NotNull Project project) {
    String multiProjectPath = resolveMultiProjectTargetPath(project);
    Application app = ApplicationManager.getApplication();
    AskPromptContext resolved = (app != null && !app.isDisposed())
        ? ReadAction.compute(() -> resolveFromActionEvent(e, project))
        : resolveFromActionEvent(e, project);
    return resolved.withProjectPath(multiProjectPath);
  }

  private static @Nullable String resolveMultiProjectTargetPath(@NotNull Project project) {
    Application app = ApplicationManager.getApplication();
    if (app == null || app.isDisposed() || ProjectToolSupport.countOpenProjects() <= 1) {
      return null;
    }
    String basePath = project.getBasePath();
    return (basePath != null && !basePath.isBlank()) ? basePath : project.getName();
  }

  private static @NotNull AskPromptContext resolveFromActionEvent(@NotNull AnActionEvent e, @NotNull Project project) {
    OutputKind outputKind = resolveOutputTarget(e, project);
    if (outputKind != null) {
      String tabName = resolveOutputTabName(e, project, outputKind);
      String excerpt = extractOutputExcerpt(e);
      return outputKind == OutputKind.BUILD
          ? buildOutput(tabName, excerpt)
          : runOutput(tabName, excerpt, outputKind == OutputKind.UNIT_TESTS);
    }

    String basePath = project.getBasePath();
    DataContext dataContext = e.getDataContext();
    FileEditor explicitFileEditor = e.getData(PlatformCoreDataKeys.FILE_EDITOR);
    FileEditor activeFileEditor = resolveFileEditor(e, project);
    Editor editor = e.getData(CommonDataKeys.EDITOR);
    boolean unownedDiff = isUnownedDiffEditor(editor, explicitFileEditor, activeFileEditor);
    if (editor != null && isInspectableTextEditor(editor, activeFileEditor)) {
      if (!unownedDiff || hasLocalFile(editor)) {
        return fromTextEditor(
            editor,
            e.getData(CommonDataKeys.VIRTUAL_FILE),
            activeFileEditor,
            basePath,
            isActiveEditorTab(editor, explicitFileEditor, activeFileEditor)
        );
      }
    }

    List<String> selectedPaths = ProjectSelectionTools.collectSelectedDisplayPaths(
        dataContext, basePath, AskPromptContext::isAllowedSelectedVirtualFile
    );

    VcsContext vcsContext = extractVcsContext(dataContext);
    if (!selectedPaths.isEmpty()) {
      return files(selectedPaths, vcsContext);
    }
    if (!vcsContext.isEmpty()) {
      return vcsLog(vcsContext);
    }
    if (explicitFileEditor != null
        && (looksLikeDiffEditor(explicitFileEditor) || !looksLikeVcsLogEditor(explicitFileEditor))) {
      AskPromptContext explicitContext = fromFileEditorOrNull(explicitFileEditor, basePath);
      if (explicitContext != null) {
        return explicitContext;
      }
      if (looksLikeDiffEditor(explicitFileEditor)) {
        return diffEditor(null);
      }
    }
    if (unownedDiff && isInspectableTextEditor(editor, activeFileEditor)) {
      return fromTextEditor(
          editor,
          e.getData(CommonDataKeys.VIRTUAL_FILE),
          activeFileEditor,
          basePath,
          false
      );
    }

    if (!unownedDiff
        && shouldFallbackToActiveFileEditor(e.isFromContextMenu(), dataContext)
        && activeFileEditor != null && !looksLikeVcsLogEditor(activeFileEditor)) {
      AskPromptContext editorContext = fromFileEditorOrNull(activeFileEditor, basePath);
      if (editorContext != null) {
        return editorContext;
      }
    }

    return projectContext(project.getName());
  }

  /**
   * Returns {@code true} when {@code vf} is valid and either backed by the local filesystem or
   * not a synthetic IDE diff virtual file path.
   *
   * @param vf selected virtual file
   * @return whether {@code vf} should be retained as a selected file target
   */
  static boolean isAllowedSelectedVirtualFile(@NotNull VirtualFile vf) {
    return vf.isValid() && (vf.isInLocalFileSystem() || !looksLikeSyntheticDiffPath(vf.getPath()));
  }

  /**
   * Returns {@code false} for context menus opened inside a tool window (so an empty selection
   * falls back to project context rather than an unrelated background editor).
   *
   * @param fromContextMenu whether the action was invoked from a context menu
   * @param dataContext     event data context
   * @return {@code true} when falling back to {@code activeFileEditor} is appropriate
   */
  static boolean shouldFallbackToActiveFileEditor(boolean fromContextMenu, @NotNull DataContext dataContext) {
    return !(fromContextMenu && isToolWindowContext(dataContext));
  }

  private static boolean isToolWindowContext(@NotNull DataContext dataContext) {
    return PlatformDataKeys.TOOL_WINDOW.getData(dataContext) != null
        || PlatformDataKeys.TOOL_WINDOW_ID.getData(dataContext) != null;
  }

  /**
   * Returns {@code true} when {@code editor} is a diff viewer not owned by an open file editor tab.
   *
   * @param editor             focused editor component, or {@code null}
   * @param explicitFileEditor file editor explicitly attached to the event, or {@code null}
   * @param activeFileEditor   currently selected file editor, or {@code null}
   * @return {@code true} for standalone/unowned diff editors
   */
  static boolean isUnownedDiffEditor(
      @Nullable Editor editor,
      @Nullable FileEditor explicitFileEditor,
      @Nullable FileEditor activeFileEditor
  ) {
    return editor != null
        && editor.getEditorKind() == EditorKind.DIFF
        && explicitFileEditor == null
        && (activeFileEditor == null || !ownsDocument(activeFileEditor, editor.getDocument()));
  }

  /**
   * Returns {@code true} when {@code editor} corresponds to an active editor tab rather than a
   * detached preview or unowned sub-editor.
   *
   * @param editor             target editor component
   * @param explicitFileEditor explicit file editor from the event, or {@code null}
   * @param activeFileEditor   selected file editor, or {@code null}
   * @return {@code true} if {@code editor} represents an active tab
   */
  static boolean isActiveEditorTab(
      @NotNull Editor editor,
      @Nullable FileEditor explicitFileEditor,
      @Nullable FileEditor activeFileEditor
  ) {
    EditorKind kind = editor.getEditorKind();
    if (kind == EditorKind.PREVIEW) {
      return false;
    }
    if (kind == EditorKind.MAIN_EDITOR) {
      return true;
    }
    return explicitFileEditor != null
        || (activeFileEditor != null && ownsDocument(activeFileEditor, editor.getDocument()));
  }

  private static boolean hasLocalFile(@NotNull Editor editor) {
    Application app = ApplicationManager.getApplication();
    if (app == null) {
      return false;
    }
    VirtualFile vf = FileDocumentManager.getInstance().getFile(editor.getDocument());
    return vf != null && vf.isValid() && vf.isInLocalFileSystem();
  }

  /**
   * Returns {@code true} when {@code editor} represents a real source/diff editor rather than a
   * console, single-line input, or untyped inline field (such as the commit message box).
   *
   * @param editor           candidate editor
   * @param activeFileEditor active {@link FileEditor} for document ownership checks, or {@code null}
   * @return {@code true} if {@code editor} should supply editor line/selection context
   */
  static boolean isInspectableTextEditor(@NotNull Editor editor, @Nullable FileEditor activeFileEditor) {
    if (editor.isDisposed() || editor.isOneLineMode()) {
      return false;
    }
    EditorKind kind = editor.getEditorKind();
    if (kind == EditorKind.CONSOLE) {
      return false;
    }
    if (kind == EditorKind.MAIN_EDITOR || kind == EditorKind.DIFF) {
      return true;
    }
    Document doc = editor.getDocument();
    if (ownsDocument(activeFileEditor, doc)) {
      return true;
    }
    Application app = ApplicationManager.getApplication();
    if (app == null) {
      return false;
    }
    VirtualFile vf = FileDocumentManager.getInstance().getFile(doc);
    return vf != null && vf.isValid() && vf.isInLocalFileSystem();
  }

  private static @NotNull AskPromptContext fromTextEditor(
      @NotNull Editor editor,
      @Nullable VirtualFile contextVf,
      @Nullable FileEditor activeFileEditor,
      @Nullable String basePath,
      boolean activeEditorTab
  ) {
    Document doc = editor.getDocument();
    VirtualFile docVf = FileDocumentManager.getInstance().getFile(doc);
    boolean diffEditor = editor.getEditorKind() == EditorKind.DIFF
        || (looksLikeDiffEditor(activeFileEditor) && ownsDocument(activeFileEditor, doc));
    VirtualFile vf = (docVf != null && docVf.isInLocalFileSystem())
        ? docVf
        : (diffEditor && docVf != null ? docVf : (contextVf != null ? contextVf : docVf));
    String displayPath = resolveTextEditorDisplayPath(vf, diffEditor, basePath);
    SelectionModel sel = editor.getSelectionModel();
    int[] selectionBounds = computeSelectionLineBounds(doc, editor.getCaretModel(), sel);
    if (selectionBounds != null) {
      return editorSelection(displayPath, selectionBounds[0], selectionBounds[1], activeEditorTab);
    }
    int cursorLine = cursorLineFromDocument(doc, editor.getCaretModel().getOffset());
    return editorCursor(displayPath, cursorLine, activeEditorTab);
  }

  /**
   * Resolves the 1-based cursor line for {@code rawOffset} inside {@code doc}.
   *
   * @param doc       target editor document
   * @param rawOffset character offset in {@code doc}
   * @return 1-based line number ({@code >= 1})
   */
  static int cursorLineFromDocument(@NotNull Document doc, int rawOffset) {
    if (doc.getLineCount() <= 0) {
      return 1;
    }
    int offset = Math.clamp(rawOffset, 0, doc.getTextLength());
    return doc.getLineNumber(offset) + 1;
  }

  /**
   * Formats the display path for a text editor backing {@code vf}, falling back to
   * {@code "(active diff)"} or {@code "(unsaved buffer)"} for non-local virtual files.
   *
   * @param vf         backing virtual file, or {@code null}
   * @param diffEditor whether the editor is a Diff viewer
   * @param basePath   project root path, or {@code null}
   * @return display path or synthetic buffer label
   */
  static @NotNull String resolveTextEditorDisplayPath(
      @Nullable VirtualFile vf,
      boolean diffEditor,
      @Nullable String basePath
  ) {
    if (vf != null && vf.isValid() && vf.isInLocalFileSystem()) {
      return ProjectToolSupport.toDisplayPath(basePath, vf.getPath());
    }
    if (diffEditor) {
      return ACTIVE_DIFF_LABEL;
    }
    if (vf != null && vf.isValid() && !looksLikeSyntheticDiffPath(vf.getPath())) {
      return ProjectToolSupport.toDisplayPath(basePath, vf.getPath());
    }
    return UNSAVED_BUFFER_LABEL;
  }

  private static int @Nullable [] computeSelectionLineBounds(
      @NotNull Document doc,
      @NotNull CaretModel caretModel,
      @NotNull SelectionModel sel
  ) {
    if (caretModel.getCaretCount() <= 1) {
      if (!sel.hasSelection()) {
        return null;
      }
      return TextSliceSupport.offsetRangeToLineBounds(doc, sel.getSelectionStart(), sel.getSelectionEnd());
    }
    int minStartLine = Integer.MAX_VALUE;
    int maxEndLine = 0;
    for (Caret caret : caretModel.getAllCarets()) {
      if (!caret.hasSelection()) {
        continue;
      }
      int[] bounds = TextSliceSupport.offsetRangeToLineBounds(doc, caret.getSelectionStart(), caret.getSelectionEnd());
      minStartLine = Math.min(minStartLine, bounds[0]);
      maxEndLine = Math.max(maxEndLine, bounds[1]);
    }
    return minStartLine <= maxEndLine ? new int[]{minStartLine, maxEndLine} : null;
  }

  private static @Nullable AskPromptContext fromFileEditorOrNull(
      @NotNull FileEditor fileEditor,
      @Nullable String basePath
  ) {
    if (fileEditor instanceof TextEditor te) {
      return !te.getEditor().isDisposed()
          ? fromTextEditor(te.getEditor(), fileEditor.getFile(), fileEditor, basePath, true)
          : null;
    }
    VirtualFile feFile = fileEditor.getFile();
    String feDisplayPath = (feFile != null && feFile.isValid() && feFile.isInLocalFileSystem())
        ? ProjectToolSupport.toDisplayPath(basePath, feFile.getPath())
        : null;
    if (looksLikeDiffEditor(fileEditor)) {
      return diffEditor(feDisplayPath);
    }
    if (feDisplayPath != null) {
      return nonTextEditor(feDisplayPath);
    }
    String editorName = fileEditor.getName();
    String cleanName = sanitizeSingleLine(editorName);
    if (cleanName != null) {
      return nonTextEditor(cleanName);
    }
    return null;
  }

  private static @Nullable FileEditor resolveFileEditor(@NotNull AnActionEvent e, @NotNull Project project) {
    FileEditor fromData = e.getData(PlatformCoreDataKeys.FILE_EDITOR);
    if (fromData != null) {
      return fromData;
    }
    try {
      FileEditorManager fem = FileEditorManager.getInstance(project);
      return fem != null ? fem.getSelectedEditor() : null;
    } catch (RuntimeException ex) {
      if (ex instanceof com.intellij.openapi.diagnostic.ControlFlowException) {
        throw ex;
      }
      return null;
    }
  }

  /**
   * Returns {@code true} if {@code fileEditor} looks like a Diff or merge editor.
   *
   * @param fileEditor candidate file editor, or {@code null}
   * @return {@code true} when {@code fileEditor} represents a diff view
   */
  static boolean looksLikeDiffEditor(@Nullable FileEditor fileEditor) {
    return EditorContextTools.looksLikeDiffEditor(fileEditor);
  }

  /**
   * Returns {@code true} if {@code fileEditor} represents a VCS Log or Compare Branches tab.
   *
   * @param fileEditor candidate file editor, or {@code null}
   * @return {@code true} when {@code fileEditor} is a VCS log or branch-comparison editor
   */
  static boolean looksLikeVcsLogEditor(@Nullable FileEditor fileEditor) {
    if (fileEditor == null) {
      return false;
    }
    String simpleClass = fileEditor.getClass().getSimpleName().toLowerCase(Locale.ROOT);
    if (simpleClass.contains("vcslog") || simpleClass.contains("comparebranches")) {
      return true;
    }
    VirtualFile file = fileEditor.getFile();
    if (file != null) {
      String fileClass = file.getClass().getSimpleName().toLowerCase(Locale.ROOT);
      return fileClass.contains("vcslog") || fileClass.contains("comparebranches");
    }
    return false;
  }

  /**
   * Extracts branch comparison, commit reference, and change revision metadata from {@code ctx}.
   *
   * @param ctx action data context
   * @return extracted {@link VcsContext}, or {@link VcsContext#EMPTY} when VCS is unavailable
   */
  static @NotNull VcsContext extractVcsContext(@NotNull DataContext ctx) {
    VcsPlatformBridge vcs = VcsPlatformBridge.getInstance();
    if (vcs == null) {
      return VcsContext.EMPTY;
    }
    VcsPlatformBridge.VcsContextData data = vcs.extractVcsContext(ctx);
    return new VcsContext(data.branchRange(), data.commitRefs(), data.commitSubject(), data.changeRange());
  }

  private static boolean ownsDocument(@Nullable FileEditor fileEditor, @NotNull Document document) {
    for (Editor embedded : EditorContextTools.collectTextEditors(fileEditor)) {
      if (embedded.getDocument() == document) {
        return true;
      }
    }
    return false;
  }

  /**
   * Returns {@code true} if {@code path} looks like a synthetic IDE diff title without slashes.
   *
   * @param path candidate virtual file path
   * @return {@code true} when {@code path} matches a synthetic diff label
   */
  static boolean looksLikeSyntheticDiffPath(@NotNull String path) {
    String lower = path.toLowerCase(Locale.ROOT);
    String normalized = lower.startsWith("/") ? lower.substring(1) : lower;
    return normalized.contains("diff") && !normalized.contains("/");
  }

  private static @Nullable String resolveOutputTabName(
      @NotNull AnActionEvent e,
      @NotNull Project project,
      @NotNull OutputKind outputKind
  ) {
    if (outputKind == OutputKind.RUN) {
      RunContentManager rcm = RunContentManager.getInstanceIfCreated(project);
      if (rcm != null) {
        RunContentDescriptor matched = findMatchingRunDescriptor(e, rcm);
        if (matched != null) {
          String matchedName = trimToNull(matched.getDisplayName());
          if (matchedName != null) {
            return matchedName;
          }
        }
      }
    }
    ToolWindow toolWindow = e.getData(PlatformDataKeys.TOOL_WINDOW);
    String toolWindowId = toolWindow != null ? toolWindow.getId() : e.getData(PlatformDataKeys.TOOL_WINDOW_ID);
    boolean isServicesToolWindow = ToolWindowId.SERVICES.equals(toolWindowId);
    ContentManager cm = e.getData(PlatformDataKeys.TOOL_WINDOW_CONTENT_MANAGER);
    if (cm == null) {
      cm = e.getData(PlatformDataKeys.CONTENT_MANAGER);
    }
    if (cm == null && toolWindow != null) {
      cm = toolWindow.getContentManagerIfCreated();
    }
    if (cm != null && !isServicesToolWindow) {
      Content selected = cm.getSelectedContent();
      String name = selected != null ? trimToNull(selected.getDisplayName()) : null;
      if (name != null) {
        return name;
      }
    }
    if (outputKind == OutputKind.RUN && !isServicesToolWindow) {
      RunContentManager rcm = RunContentManager.getInstanceIfCreated(project);
      if (rcm != null) {
        RunContentDescriptor selected = rcm.getSelectedContent();
        if (selected != null) {
          return trimToNull(selected.getDisplayName());
        }
      }
    } else if (outputKind == OutputKind.BUILD) {
      ToolWindowManager twm = ToolWindowManager.getInstance(project);
      ToolWindow buildWindow = twm != null ? twm.getToolWindow(BuildContentManager.TOOL_WINDOW_ID) : null;
      ContentManager buildCm = buildWindow != null ? buildWindow.getContentManagerIfCreated() : null;
      Content selected = buildCm != null ? buildCm.getSelectedContent() : null;
      if (selected != null) {
        return trimToNull(selected.getDisplayName());
      }
    }
    return null;
  }

  private static @Nullable String extractOutputExcerpt(@NotNull AnActionEvent e) {
    Component comp = e.getData(PlatformCoreDataKeys.CONTEXT_COMPONENT);
    if (comp instanceof JTree tree) {
      TreePath path = tree.getSelectionPath();
      if (path != null) {
        Object node = path.getLastPathComponent();
        if (node != null) {
          TreeModel model = tree.getModel();
          boolean leaf = model != null && model.isLeaf(node);
          int row = tree.getRowForPath(path);
          String rendered = ToolWindowOutputExtractor.renderTreeNodeText(tree, node, leaf, Math.max(0, row));
          String clean = trimToNull(rendered);
          if (clean != null) {
            return clean;
          }
        }
      }
    }
    Editor editor = e.getData(CommonDataKeys.EDITOR);
    if (editor != null && !editor.isDisposed()) {
      SelectionModel selection = editor.getSelectionModel();
      if (selection.hasSelection()) {
        CharSequence chars = editor.getDocument().getCharsSequence();
        int start = Math.max(0, Math.min(selection.getSelectionStart(), chars.length()));
        int end = Math.max(start, Math.min(selection.getSelectionEnd(), chars.length()));
        int maxRaw = Math.max(MAX_OUTPUT_EXCERPT_CHARS * 4, 1024);
        int cappedEnd = Math.min(end, start + maxRaw);
        if (cappedEnd < end && cappedEnd > start
            && Character.isHighSurrogate(chars.charAt(cappedEnd - 1))) {
          cappedEnd--;
        }
        return trimToNull(chars.subSequence(start, cappedEnd).toString());
      }
    }
    return null;
  }

  private static @Nullable String sanitizeSingleLine(@Nullable String raw) {
    if (raw == null) {
      return null;
    }
    String collapsed = raw.replaceAll("[\\r\\n\\t]+", " ").replaceAll(" {2,}", " ").trim();
    return collapsed.isEmpty() ? null : collapsed;
  }

  private static @Nullable String trimToNull(@Nullable String value) {
    if (value == null) {
      return null;
    }
    String trimmed = value.trim();
    return trimmed.isEmpty() ? null : trimmed;
  }

  /**
   * Normalizes {@code raw} to a single line and truncates it to {@value #MAX_OUTPUT_EXCERPT_CHARS}
   * characters with a trailing ellipsis when needed.
   *
   * @param raw raw output excerpt, or {@code null}
   * @return normalized single-line excerpt, or {@code null} if blank
   */
  static @Nullable String sanitizeExcerpt(@Nullable String raw) {
    return sanitizeExcerpt(raw, MAX_OUTPUT_EXCERPT_CHARS);
  }

  /**
   * Normalizes {@code raw} to a single line and truncates it to at most {@code maxChars}
   * characters with a trailing ellipsis when needed.
   *
   * @param raw      raw output excerpt, or {@code null}
   * @param maxChars maximum resulting length including ellipsis ({@code <= 0} disables truncation)
   * @return normalized single-line excerpt, or {@code null} if blank
   */
  static @Nullable String sanitizeExcerpt(@Nullable String raw, int maxChars) {
    if (raw == null) {
      return null;
    }
    String collapsed = raw.replaceAll("[\\r\\n\\t]+", " ").replaceAll(" {2,}", " ").trim();
    if (collapsed.isEmpty()) {
      return null;
    }
    return TextSliceSupport.truncateWithEllipsis(collapsed, maxChars);
  }

  /**
   * Returns the classified kind of this prompt context.
   *
   * @return context {@link Kind}
   */
  @NotNull Kind kind() {
    return kind;
  }

  /**
   * Returns {@code true} when this context originates from a Build/Sync or Run/Debug/Test output view.
   *
   * @return {@code true} for build or run output contexts
   */
  boolean isOutputContext() {
    return kind == Kind.BUILD_OUTPUT || kind == Kind.RUN_OUTPUT;
  }

  /**
   * Returns a compact single-line human-readable summary of this context for UI display.
   *
   * @return summary label
   */
  @NotNull String summary() {
    return summary;
  }

  /**
   * Builds a compact single-line CLI prompt combining {@code rawInstruction} with this context's
   * target references, MCP tool hint, and the active IDE response language preference.
   *
   * @param rawInstruction user or preset instruction text
   * @return formatted single-line prompt, or an empty string if {@code rawInstruction} is blank
   */
  @NotNull String buildPrompt(@Nullable String rawInstruction) {
    return buildPrompt(rawInstruction, AiCliSettings.currentResponseLanguage());
  }

  /**
   * Builds a compact single-line CLI prompt combining {@code rawInstruction} with this context's
   * target references, MCP tool hint, and the specified {@code responseLanguage}.
   *
   * @param rawInstruction   user or preset instruction text
   * @param responseLanguage response language preference, or {@code null} for automatic
   * @return formatted single-line prompt, or an empty string if {@code rawInstruction} is blank
   */
  @NotNull String buildPrompt(@Nullable String rawInstruction, @Nullable ResponseLanguage responseLanguage) {
    String instruction = formatSingleLineInstruction(rawInstruction);
    if (instruction.isEmpty()) {
      return "";
    }

    String projectArg = projectPath != null
        ? ", project_path: \"" + projectPath.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        : "";
    String prompt = switch (kind) {
      case EDITOR_SELECTION -> {
        String linesRef = startLine == endLine ? "line " + startLine : "lines " + startLine + "-" + endLine;
        String targetRef;
        if (UNSAVED_BUFFER_LABEL.equals(filePath)) {
          targetRef = linesRef + " in the active editor";
        } else if (ACTIVE_DIFF_LABEL.equals(filePath)) {
          targetRef = linesRef + " in the active diff";
        } else {
          targetRef = linesRef + " of " + filePath;
        }
        String toolHint = formatEditorToolHint(activeEditorTab, filePath, projectArg, projectPath);
        yield instruction + " — inspect " + targetRef + toolHint;
      }
      case EDITOR_CURSOR -> {
        String targetRef;
        if (UNSAVED_BUFFER_LABEL.equals(filePath)) {
          targetRef = "around line " + startLine + " in the active editor";
        } else if (ACTIVE_DIFF_LABEL.equals(filePath)) {
          targetRef = "around line " + startLine + " in the active diff";
        } else {
          targetRef = filePath + " around line " + startLine;
        }
        String toolHint = formatEditorToolHint(activeEditorTab, filePath, projectArg, projectPath);
        yield instruction + " — inspect " + targetRef + toolHint;
      }
      case DIFF_EDITOR -> {
        String suffix = filePath != null ? " (" + filePath + ")" : "";
        yield instruction + " — inspect the active diff" + suffix + " (use ide_get_active_editor" + projectArg + ").";
      }
      case NON_TEXT_EDITOR -> instruction + " — inspect " + filePath + " in the active editor (use ide_get_active_editor" + projectArg + ").";
      case FILES -> {
        String targetRef;
        if (selectedPaths.size() <= MAX_INLINE_FILES) {
          targetRef = String.join(", ", selectedPaths);
        } else {
          String preview = String.join(", ", selectedPaths.subList(0, MAX_INLINE_FILES));
          int extra = selectedPaths.size() - MAX_INLINE_FILES;
          targetRef = "the " + selectedPaths.size() + " selected items (" + preview + ", +" + extra + " more)";
        }
        if (vcsContext.isEmpty()) {
          String toolHint = selectedPaths.size() <= MAX_INLINE_FILES
              ? " (use ide_get_project_selection" + projectArg + " or read_file)."
              : " (use ide_get_project_selection" + projectArg + ").";
          yield instruction + " — inspect " + targetRef + toolHint;
        }
        String vcsScope = formatFilesVcsScope(vcsContext);
        yield instruction + " — inspect " + targetRef + vcsScope
            + " (run git diff/git show to inspect the compared changes, or use ide_get_project_selection" + projectArg + ").";
      }
      case VCS_LOG -> yieldVcsLogPrompt(instruction, vcsContext, projectPath);
      case BUILD_OUTPUT -> {
        String target = tabName != null
            ? "the build output for tab '" + tabName + "'"
            : "the last build output";
        String focus = excerpt != null ? " (focusing on \"" + sanitizeInlineQuoted(excerpt) + "\")" : "";
        yield instruction + " — inspect " + target + focus
            + " (use ide_get_last_build_output with failures_only: true" + projectArg + ").";
      }
      case RUN_OUTPUT -> {
        String kindLabel = unitTests ? "unit test output" : "run/test output";
        String target = tabName != null
            ? "the " + kindLabel + " for tab '" + tabName + "'"
            : "the last " + kindLabel;
        String focus = excerpt != null ? " (focusing on \"" + sanitizeInlineQuoted(excerpt) + "\")" : "";
        yield instruction + " — inspect " + target + focus
            + " (use ide_get_last_run_output with failures_only: true" + projectArg + ").";
      }
      case PROJECT -> projectPath != null
          ? instruction + " — project: \"" + sanitizeInlineQuoted(projectPath) + "\"."
          : instruction;
    };

    return appendResponseLanguage(prompt, responseLanguage);
  }

  private static @NotNull String formatFilesVcsScope(@NotNull VcsContext vcs) {
    if (vcs.branchRange() != null) {
      String commitsNote = vcs.commitRefs().isEmpty()
          ? ""
          : " (" + formatCommitList(vcs.commitRefs()) + ")";
      return " in branch comparison " + vcs.branchRange() + commitsNote;
    }
    if (!vcs.commitRefs().isEmpty()) {
      return " at " + formatCommitList(vcs.commitRefs());
    }
    if (vcs.changeRange() != null) {
      return " across revisions " + vcs.changeRange();
    }
    return "";
  }

  private static @NotNull String formatEditorToolHint(
      boolean activeEditorTab,
      @Nullable String filePath,
      @NotNull String projectArg,
      @Nullable String projectPath
  ) {
    if (activeEditorTab) {
      return " (use ide_get_active_editor" + projectArg + ").";
    }
    if (ACTIVE_DIFF_LABEL.equals(filePath)) {
      return " (detached diff pane; run git diff/git show or use ide_get_vcs_diff" + projectArg + ").";
    }
    if (filePath != null && !UNSAVED_BUFFER_LABEL.equals(filePath)) {
      return projectPath != null
          ? " (in project \"" + sanitizeInlineQuoted(projectPath) + "\"; use read_file)."
          : " (use read_file).";
    }
    return ".";
  }

  private static @NotNull String sanitizeInlineQuoted(@NotNull String text) {
    return text.replaceAll("[\\r\\n\\t]+", " ").replace('"', '\'');
  }

  private static boolean isSafeGitRef(@Nullable String ref) {
    if (ref == null || ref.isEmpty() || ref.startsWith("-") || !SAFE_GIT_REF_TOKEN.matcher(ref).matches()) {
      return false;
    }
    int dotDot = ref.indexOf("..");
    if (dotDot >= 0) {
      String left = ref.substring(0, dotDot);
      String rest = ref.substring(dotDot + 2);
      if (rest.startsWith(".")) {
        rest = rest.substring(1);
      }
      if (left.startsWith("-") || rest.startsWith("-")) {
        return false;
      }
    }
    return true;
  }

  private static @NotNull String yieldVcsLogPrompt(
      @NotNull String instruction,
      @NotNull VcsContext vcs,
      @Nullable String projectPath
  ) {
    String repoNote = projectPath != null
        ? " in project \"" + sanitizeInlineQuoted(projectPath) + "\""
        : "";
    List<String> commits = vcs.commitRefs();
    String range = vcs.branchRange();
    if (commits.isEmpty()) {
      if (range != null) {
        String hint = isSafeGitRef(range)
            ? " (run git diff " + range + " and git log " + range + ")."
            : " (inspect the branch comparison with git diff/git log).";
        String rangeLabel = isSafeGitRef(range) ? range : "\"" + sanitizeInlineQuoted(range) + "\"";
        return instruction + " — inspect branch comparison " + rangeLabel + repoNote + hint;
      }
      String changeRange = vcs.changeRange();
      if (changeRange != null && !changeRange.contains("..")) {
        String hint = isSafeGitRef(changeRange)
            ? " (run git show " + changeRange + ")."
            : " (inspect the revision with git show).";
        String changeLabel = isSafeGitRef(changeRange) ? changeRange : "\"" + sanitizeInlineQuoted(changeRange) + "\"";
        return instruction + " — inspect revision " + changeLabel + repoNote + hint;
      }
      String hint = isSafeGitRef(changeRange)
          ? " (run git diff " + changeRange + ")."
          : " (inspect the revisions with git diff).";
      String changeLabel = changeRange == null
          ? "unknown"
          : (isSafeGitRef(changeRange) ? changeRange : "\"" + sanitizeInlineQuoted(changeRange) + "\"");
      return instruction + " — inspect revisions " + changeLabel + repoNote + hint;
    }
    String commitsText = formatCommitList(commits);
    String subjectNote = (commits.size() == 1 && vcs.commitSubject() != null)
        ? " (\"" + sanitizeInlineQuoted(vcs.commitSubject()) + "\")"
        : "";
    String rangeNote = range != null
        ? " in branch comparison " + (isSafeGitRef(range) ? range : "\"" + sanitizeInlineQuoted(range) + "\"")
        : "";
    String toolHint = (commits.size() == 1 && isSafeGitRef(commits.getFirst()))
        ? " (run git show " + commits.getFirst() + " to inspect the changes)."
        : " (run git show / git diff to inspect the changes).";
    return instruction + " — inspect " + commitsText + subjectNote + rangeNote + repoNote + toolHint;
  }

  private static @NotNull String formatCommitList(@NotNull List<String> commits) {
    if (commits.size() == 1) {
      return "commit " + commits.getFirst();
    }
    if (commits.size() <= MAX_INLINE_COMMITS) {
      return "commits " + String.join(", ", commits);
    }
    String preview = String.join(", ", commits.subList(0, MAX_INLINE_COMMITS));
    int extra = commits.size() - MAX_INLINE_COMMITS;
    return "the " + commits.size() + " selected commits (" + preview + ", +" + extra + " more)";
  }

  /**
   * Collapses multi-line user instructions into a clean single-line sentence joined with {@code "; "}
   * where lines lack trailing clause punctuation.
   *
   * @param rawInstruction raw instruction text, or {@code null}
   * @return single-line normalized instruction (empty string if blank)
   */
  static @NotNull String formatSingleLineInstruction(@Nullable String rawInstruction) {
    if (rawInstruction == null || rawInstruction.isBlank()) {
      return "";
    }
    String[] rawLines = rawInstruction.split("\\R");
    StringBuilder sb = new StringBuilder(rawInstruction.length());
    String previousLine = null;
    for (String rawLine : rawLines) {
      String line = rawLine.trim().replaceAll("\\s+", " ");
      if (line.isEmpty()) {
        continue;
      }
      if (previousLine != null) {
        sb.append(endsWithClausePunctuation(previousLine) ? " " : "; ");
      }
      sb.append(line);
      previousLine = line;
    }
    return sb.toString();
  }

  private static boolean endsWithClausePunctuation(@NotNull String line) {
    char last = line.charAt(line.length() - 1);
    return last == '.' || last == '!' || last == '?' || last == ':' || last == ';' || last == ',' || last == '…';
  }

  private static @NotNull String appendResponseLanguage(
      @NotNull String prompt,
      @Nullable ResponseLanguage responseLanguage
  ) {
    if (prompt.isEmpty()) {
      return prompt;
    }
    String promptLanguage = responseLanguage != null ? responseLanguage.promptLanguage() : null;
    if (promptLanguage == null) {
      return prompt;
    }
    char lastChar = prompt.charAt(prompt.length() - 1);
    String separator = (lastChar == '.' || lastChar == '!' || lastChar == '?') ? " " : ". ";
    return prompt + separator + "Respond in " + promptLanguage + ".";
  }
}
