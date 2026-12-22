package org.xutil.aicli.service.tools;

import com.intellij.openapi.application.*;
import com.intellij.openapi.project.*;
import com.intellij.openapi.util.*;
import com.intellij.openapi.wm.*;
import com.intellij.terminal.frontend.toolwindow.*;
import com.intellij.terminal.frontend.view.*;
import com.intellij.ui.content.*;
import org.jetbrains.annotations.*;
import org.jetbrains.plugins.terminal.view.*;
import org.xutil.aicli.service.tools.TextSliceSupport.*;
import org.xutil.aicli.settings.*;

import java.util.*;
import java.util.regex.*;

/**
 * Reads trailing or filtered output from open non-{@code AI CLI} IDE Terminal tabs using the
 * typed IntelliJ Terminal frontend API ({@link TerminalToolWindowTabsManager} and immutable
 * {@link TerminalOutputModelSnapshot} snapshots).
 */
public final class TerminalOutputTools {

  /**
   * User-data marker attached to terminal tab {@link Content} created by this plugin so renamed
   * or duplicated {@code AI CLI} tabs remain excluded from {@code ide_get_terminal_output}.
   */
  public static final Key<Boolean> AI_CLI_TAB_KEY = Key.create("org.xutil.aicli.terminalTab");

  private static final String TERMINAL_TOOL_WINDOW_ID = "Terminal";
  private static final Pattern NUMERIC_DUPLICATE_SUFFIX = Pattern.compile(" \\(\\d+\\)");
  private static final String NO_TERMINAL_OUTPUT_MESSAGE =
      "No non-AI-CLI terminal tab is open right now.\n"
          + "hint: Check ide_get_last_run_output or ide_get_last_build_output for IDE console output, or run a new command.";

  private TerminalOutputTools() {
  }

  /**
   * Reads the active or matching non-{@code AI CLI} IDE Terminal tab output.
   *
   * @param projectPath   optional open project path or name
   * @param tabName       optional exact or partial tab name filter
   * @param maxLines      maximum trailing or filtered lines to return
   * @param consoleFilter optional regex or substring filter for terminal lines
   * @param contextLines  surrounding context lines around each {@code consoleFilter} match
   * @return formatted terminal output or status/error message
   */
  @SuppressWarnings("UnstableApiUsage")
  public static @NotNull String readTerminalOutput(
      @Nullable String projectPath,
      @Nullable String tabName,
      int maxLines,
      @Nullable String consoleFilter,
      int contextLines
  ) {
    String validationError = IdeStatusAndOutputTools.validateContextLines(consoleFilter, contextLines);
    if (validationError != null) {
      return validationError;
    }
    TerminalCapture capture = ProjectToolSupport.onProjectEdt(
        ModalityState.any(),
        IdeToolConstants.EDT_TIMEOUT_MS,
        projectPath,
        project -> ProjectToolSupport.read(() -> captureTerminalSnapshot(project, tabName)),
        TerminalCapture::error
    );
    if (capture.error() != null) {
      return capture.error();
    }
    StringBuilder sb = new StringBuilder(capture.projectHeader());
    formatTerminalOutput(
        sb,
        capture.tabDisplayName(),
        capture.status(),
        capture.cwd(),
        capture.alternateBuffer(),
        capture.availableNames(),
        capture.source(),
        maxLines,
        consoleFilter,
        contextLines
    );
    return sb.toString();
  }

  @SuppressWarnings("UnstableApiUsage")
  private static @NotNull TerminalCapture captureTerminalSnapshot(@NotNull Project project, @Nullable String tabName) {
    ToolWindow toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TERMINAL_TOOL_WINDOW_ID);
    if (toolWindow == null) {
      return TerminalCapture.error(NO_TERMINAL_OUTPUT_MESSAGE);
    }
    ContentManager contentManager = toolWindow.getContentManagerIfCreated();
    if (contentManager == null || contentManager.isDisposed()) {
      return TerminalCapture.error(NO_TERMINAL_OUTPUT_MESSAGE);
    }
    List<TerminalToolWindowTab> allTabs = TerminalToolWindowTabsManager.getInstance(project).getTabs();
    if (allTabs.isEmpty()) {
      return TerminalCapture.error(NO_TERMINAL_OUTPUT_MESSAGE);
    }

    Content selectedContent = contentManager.getSelectedContent();
    List<TerminalToolWindowTab> eligibleTabs = new ArrayList<>(allTabs.size());
    TerminalToolWindowTab activeEligible = null;
    boolean sawAiCliTabMatch = false;
    String query = (tabName != null && !tabName.isBlank()) ? tabName.trim().toLowerCase(Locale.ROOT) : null;
    for (TerminalToolWindowTab tab : allTabs) {
      Content content = tab.getContent();
      if (contentManager.getIndexOfContent(content) < 0) {
        continue;
      }
      String displayName = Objects.toString(content.getDisplayName(), "(unnamed)");
      if (Boolean.TRUE.equals(content.getUserData(AI_CLI_TAB_KEY)) || isAiCliTabName(displayName)) {
        if (query != null && displayName.toLowerCase(Locale.ROOT).contains(query)) {
          sawAiCliTabMatch = true;
        }
        continue;
      }
      eligibleTabs.add(tab);
      if (Objects.equals(content, selectedContent)) {
        activeEligible = tab;
      }
    }
    if (eligibleTabs.isEmpty()) {
      if (sawAiCliTabMatch) {
        return TerminalCapture.error("No terminal tab matching '" + tabName.trim() + "' (AI CLI tabs are excluded).");
      }
      return TerminalCapture.error(NO_TERMINAL_OUTPUT_MESSAGE);
    }

    List<String> availableNames = eligibleTabs.stream()
        .map(t -> Objects.toString(t.getContent().getDisplayName(), "(unnamed)"))
        .toList();
    TerminalToolWindowTab selected = ToolWindowOutputExtractor.selectTab(
        eligibleTabs,
        activeEligible,
        tabName,
        t -> Objects.toString(t.getContent().getDisplayName(), "(unnamed)")
    );
    if (selected == null) {
      String displayQuery = tabName != null ? tabName.trim() : "";
      String suffix = sawAiCliTabMatch ? " (AI CLI tabs are excluded)" : "";
      return TerminalCapture.error("No terminal tab matching '" + displayQuery + "'" + suffix
          + ". Available tabs: " + String.join(", ", availableNames));
    }

    TerminalView view = selected.getView();
    TerminalOutputModelsSet models = view.getOutputModels();
    TerminalOutputModel activeModel = models.getActive().getValue();
    boolean alternateBuffer = activeModel != null && activeModel == models.getAlternative();
    TerminalOutputModelSnapshot snapshot = activeModel != null ? activeModel.takeSnapshot() : null;
    LineSource source = snapshot != null ? new SnapshotLineSource(snapshot) : null;
    String status = formatSessionStatus(view.getSessionState().getValue());
    String cwd = view.getCurrentDirectory();
    StringBuilder header = new StringBuilder();
    ProjectToolSupport.appendProjectHeader(header, project);
    return new TerminalCapture(
        null,
        header.toString(),
        selected.getContent().getDisplayName(),
        status,
        cwd,
        alternateBuffer,
        availableNames,
        source
    );
  }

  private record TerminalCapture(
      @Nullable String error,
      @NotNull String projectHeader,
      @Nullable String tabDisplayName,
      @Nullable String status,
      @Nullable String cwd,
      boolean alternateBuffer,
      @NotNull List<String> availableNames,
      @Nullable LineSource source
  ) {
    static @NotNull TerminalCapture error(@NotNull String message) {
      return new TerminalCapture(message, "", null, null, null, false, List.of(), null);
    }
  }

  /**
   * Returns {@code true} when {@code tabName} matches one of the plugin's own {@code AI CLI} tabs
   * case-insensitively (including numeric IDE-suffixed duplicates such as {@code AI CLI (agy) (2)}).
   *
   * @param tabName terminal tab display name, or {@code null}
   * @return {@code true} if the tab belongs to an {@code AI CLI} backend
   */
  static boolean isAiCliTabName(@Nullable String tabName) {
    if (tabName == null) {
      return false;
    }
    String lower = tabName.toLowerCase(Locale.ROOT);
    for (AiCliSettings.AiCliBackend backend : AiCliSettings.AiCliBackend.values()) {
      String baseLower = backend.terminalTabName().toLowerCase(Locale.ROOT);
      if (lower.equals(baseLower)) {
        return true;
      }
      if (lower.startsWith(baseLower)
          && NUMERIC_DUPLICATE_SUFFIX.matcher(lower.substring(baseLower.length())).matches()) {
        return true;
      }
    }
    return false;
  }

  /**
   * Formats terminal session metadata and trailing or filtered output into {@code sb}.
   *
   * @param sb              output buffer
   * @param tabDisplayName  selected terminal tab display name
   * @param status          session status label ({@code running}, {@code not_started}, {@code terminated})
   * @param cwd             current working directory reported by the terminal, or {@code null}
   * @param alternateBuffer {@code true} when the terminal is displaying its alternate screen buffer
   * @param allTabNames     names of all eligible non-{@code AI CLI} terminal tabs
   * @param source          immutable line source for the terminal buffer, or {@code null}
   * @param maxLines        maximum trailing or filtered lines to emit
   * @param consoleFilter   optional regex or substring filter
   * @param contextLines    surrounding context lines for {@code consoleFilter}
   */
  static void formatTerminalOutput(
      @NotNull StringBuilder sb,
      @Nullable String tabDisplayName,
      @Nullable String status,
      @Nullable String cwd,
      boolean alternateBuffer,
      @NotNull List<String> allTabNames,
      @Nullable LineSource source,
      int maxLines,
      @Nullable String consoleFilter,
      int contextLines
  ) {
    ToolWindowOutputExtractor.appendTabHeader(sb, tabDisplayName, status, allTabNames);
    if (cwd != null && !cwd.isBlank()) {
      String cleanCwd = cwd.replaceAll("[\\r\\n\\t]+", " ")
          .replaceAll("[\\u0000-\\u001F\\u007F]+", "")
          .trim();
      if (!cleanCwd.isEmpty()) {
        sb.append("cwd: ").append(cleanCwd).append('\n');
      }
    }
    if (alternateBuffer) {
      sb.append("buffer: alternative\n");
    }
    String cleanFilter = (consoleFilter != null && !consoleFilter.isBlank()) ? consoleFilter.trim() : null;
    int safeContext = Math.max(0, contextLines);
    if (cleanFilter != null) {
      FilteredLinesResult filtered = source != null
          ? TextSliceSupport.filterSourceLines(List.of(source), cleanFilter, maxLines, IdeToolConstants.MAX_CONTENT_CHARS, safeContext)
          : null;
      ToolWindowOutputExtractor.appendFilteredSection(sb, "terminal", cleanFilter, safeContext, filtered);
      return;
    }
    LineSlice slice = source != null
        ? TextSliceSupport.combineLineTails(List.of(source), maxLines, IdeToolConstants.MAX_CONTENT_CHARS)
        : null;
    ToolWindowOutputExtractor.appendSliceSection(sb, "terminal", slice);
  }

  @SuppressWarnings("UnstableApiUsage")
  private static @NotNull String formatSessionStatus(@Nullable TerminalViewSessionState state) {
    if (state instanceof TerminalViewSessionState.Running) {
      return "running";
    }
    if (state instanceof TerminalViewSessionState.NotStarted) {
      return "not_started";
    }
    if (state instanceof TerminalViewSessionState.Terminated) {
      return "terminated";
    }
    return "unknown";
  }

  /**
   * Adapts an immutable {@link TerminalOutputModelSnapshot} to {@link LineSource}, normalizing
   * non-zero scrollback start offsets and line indices to 0-based coordinates.
   */
  @SuppressWarnings("UnstableApiUsage")
  static final class SnapshotLineSource implements LineSource {
    private final TerminalOutputModelSnapshot snapshot;
    private final long baseOffset;
    private final long firstLine;

    /**
     * Wraps {@code snapshot} as a 0-based {@link LineSource}.
     *
     * @param snapshot immutable terminal output model snapshot
     */
    SnapshotLineSource(@NotNull TerminalOutputModelSnapshot snapshot) {
      this.snapshot = snapshot;
      this.baseOffset = snapshot.getStartOffset().toAbsolute();
      this.firstLine = snapshot.getFirstLineIndex().toAbsolute();
    }

    @Override
    public int textLength() {
      return Math.max(0, snapshot.getTextLength());
    }

    @Override
    public int lineCount() {
      return Math.max(0, snapshot.getLineCount());
    }

    @Override
    public int lineStartOffset(int line0) {
      return clampOffset(snapshot.getStartOfLine(TerminalLineIndex.of(firstLine + line0)).toAbsolute() - baseOffset);
    }

    @Override
    public int lineEndOffset(int line0) {
      return clampOffset(snapshot.getEndOfLine(TerminalLineIndex.of(firstLine + line0), false).toAbsolute() - baseOffset);
    }

    @Override
    public @NotNull String getText(int startOffset, int endOffset) {
      int clampedStart = clampOffset(startOffset);
      int clampedEnd = clampOffset(endOffset);
      if (clampedEnd <= clampedStart) {
        return "";
      }
      return snapshot.getText(
          TerminalOffset.of(baseOffset + clampedStart),
          TerminalOffset.of(baseOffset + clampedEnd)
      ).toString();
    }

    private int clampOffset(long relativeOffset) {
      return (int) Math.clamp(relativeOffset, 0L, textLength());
    }
  }
}
