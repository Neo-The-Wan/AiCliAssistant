package org.xutil.aicli.service.tools;

import com.intellij.ide.*;
import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.application.*;
import com.intellij.openapi.diagnostic.*;
import com.intellij.openapi.util.*;
import com.intellij.openapi.vfs.*;
import com.intellij.openapi.wm.*;
import com.intellij.ui.content.*;
import org.jetbrains.annotations.*;
import org.xutil.aicli.vcs.*;

import javax.swing.*;
import javax.swing.tree.*;
import java.awt.*;
import java.util.*;
import java.util.List;
import java.util.function.*;
import java.util.regex.*;
import java.util.stream.*;

/**
 * IDE MCP tool implementation for {@code ide_get_project_selection}: inspects Project View
 * (or Rider Solution Explorer), Commit (including checked files and draft commit message),
 * Git/Version Control, and other selection-oriented tool windows or focused components.
 */
public final class ProjectSelectionTools {

  private static final int MAX_COMMIT_MESSAGE_CHARS = IdeToolConstants.MAX_COMMIT_MESSAGE_CHARS;
  /**
   * Default cap on fallback non-file tree/list/table selection labels collected per view.
   */
  static final int MAX_NON_FILE_SELECTION_LABELS = IdeToolConstants.MAX_NON_FILE_SELECTION_LABELS;
  private static final Pattern COMPACT_VIEW_NAME_PATTERN = Pattern.compile("[\\s_-]+");
  private static final Pattern NEWLINE_RUN_PATTERN = Pattern.compile("[\\r\\n]+");

  private static final Set<String> SECONDARY_SELECTION_VIEW_IDS = Collections.unmodifiableSet(
      new LinkedHashSet<>(List.of(
          ToolWindowId.COMMIT,
          ToolWindowId.VCS,
          "Git",
          "VcsChanges",
          ToolWindowId.STRUCTURE_VIEW,
          ToolWindowId.BOOKMARKS,
          ToolWindowId.FAVORITES_VIEW,
          ToolWindowId.FIND,
          ToolWindowId.PROBLEMS_VIEW,
          ToolWindowId.TODO_VIEW,
          ToolWindowId.HIERARCHY,
          ToolWindowId.SERVICES,
          ToolWindowId.ENDPOINTS,
          ToolWindowId.DATABASE_VIEW
      ))
  );

  private static final Set<String> ALWAYS_CHECK_IF_INITIALIZED_VIEWS = Set.of(
      ToolWindowId.COMMIT,
      ToolWindowId.VCS,
      "Git",
      "VcsChanges"
  );

  private static final Set<String> EXCLUDED_AUTO_VIEW_IDS = Set.of(
      ToolWindowId.PROJECT_VIEW,
      "Terminal",
      ToolWindowId.RUN,
      ToolWindowId.DEBUG,
      "Build",
      ToolWindowId.MESSAGES_WINDOW,
      "Notifications",
      "Documentation",
      ToolWindowId.PREVIEW,
      "Event Log",
      IdeToolConstants.UNIT_TESTS_TOOL_WINDOW_ID
  );

  private static final Map<String, List<String>> VIEW_ALIASES = Map.of(
      "project", List.of(ToolWindowId.PROJECT_VIEW),
      "solution", List.of(ToolWindowId.PROJECT_VIEW),
      "solutionexplorer", List.of(ToolWindowId.PROJECT_VIEW),
      "git", List.of("Git", ToolWindowId.VCS),
      "vcs", List.of(ToolWindowId.VCS, "Git"),
      "vcschanges", List.of("VcsChanges", ToolWindowId.COMMIT, ToolWindowId.VCS, "Git"),
      "changes", List.of(ToolWindowId.COMMIT, ToolWindowId.VCS, "Git", "VcsChanges")
  );

  private static final String SPECIFIC_VIEW_EMPTY_HINT =
      "hint: No selection in this view. If looking for selection in another view (e.g. Project View, Commit, Git), call with view=\"auto\" or view=\"all\".";

  private ProjectSelectionTools() {
  }

  /**
   * Single selected file or directory entry normalized for display and deduplication.
   *
   * @param displayPath  project-relative path when inside the project, otherwise {@code absolutePath}
   * @param absolutePath normalized full path
   * @param directory    {@code true} if the entry represents a directory
   */
  record SelectedEntry(
      @NotNull String displayPath,
      @NotNull String absolutePath,
      boolean directory
  ) {
  }

  /**
   * Snapshot of selection state extracted from a single IDE tool window.
   *
   * @param id                  tool window identifier
   * @param title               resolved display title
   * @param active              whether the tool window currently has focus
   * @param visible             whether the tool window is currently visible
   * @param initialized         whether the tool window content has been initialized
   * @param files               selected files/directories
   * @param nodeLabels          fallback tree/list/table node labels when {@code files} is empty
   * @param nodeLabelsTruncated {@code true} when {@code nodeLabels} exceeded the collection cap
   * @param includedFiles       checked/included files (e.g. in the Commit tool window)
   * @param commitMessage       draft commit message, or {@code null}
   * @param pathStatuses        optional map from normalized path dedup keys to VCS status labels
   */
  record ViewSelection(
      @NotNull String id,
      @NotNull String title,
      boolean active,
      boolean visible,
      boolean initialized,
      @NotNull List<SelectedEntry> files,
      @NotNull List<String> nodeLabels,
      boolean nodeLabelsTruncated,
      @NotNull List<SelectedEntry> includedFiles,
      @Nullable String commitMessage,
      @NotNull Map<String, String> pathStatuses
  ) {
    /**
     * Convenience constructor defaulting {@code pathStatuses} to an empty map.
     *
     * @param id                  canonical view identifier
     * @param title               display title of the view
     * @param active              whether this view currently holds focus
     * @param visible             whether this tool window is visible
     * @param initialized         whether the underlying component/window is initialized
     * @param files               selected files/directories
     * @param nodeLabels          non-file tree/list/table labels
     * @param nodeLabelsTruncated whether {@code nodeLabels} hit the per-view cap
     * @param includedFiles       files checked for inclusion (e.g. in Commit view)
     * @param commitMessage       draft commit message, or {@code null}
     */
    ViewSelection(
        @NotNull String id,
        @NotNull String title,
        boolean active,
        boolean visible,
        boolean initialized,
        @NotNull List<SelectedEntry> files,
        @NotNull List<String> nodeLabels,
        boolean nodeLabelsTruncated,
        @NotNull List<SelectedEntry> includedFiles,
        @Nullable String commitMessage
    ) {
      this(id, title, active, visible, initialized, files, nodeLabels, nodeLabelsTruncated, includedFiles, commitMessage, Map.of());
    }

    /**
     * Convenience constructor defaulting {@code nodeLabelsTruncated} to {@code false} and
     * {@code pathStatuses} to an empty map.
     *
     * @param id            canonical view identifier
     * @param title         display title of the view
     * @param active        whether this view currently holds focus
     * @param visible       whether this tool window is visible
     * @param initialized   whether the underlying component/window is initialized
     * @param files         selected files/directories
     * @param nodeLabels    non-file tree/list/table labels
     * @param includedFiles files checked for inclusion (e.g. in Commit view)
     * @param commitMessage draft commit message, or {@code null}
     */
    ViewSelection(
        @NotNull String id,
        @NotNull String title,
        boolean active,
        boolean visible,
        boolean initialized,
        @NotNull List<SelectedEntry> files,
        @NotNull List<String> nodeLabels,
        @NotNull List<SelectedEntry> includedFiles,
        @Nullable String commitMessage
    ) {
      this(id, title, active, visible, initialized, files, nodeLabels, false, includedFiles, commitMessage, Map.of());
    }

    /**
     * Returns {@code true} if this view contains any selected files, labels, included files, or draft message.
     *
     * @return {@code true} when non-empty selection data is present
     */
    boolean hasSelection() {
      return !files.isEmpty()
          || !nodeLabels.isEmpty()
          || !includedFiles.isEmpty()
          || (commitMessage != null && !commitMessage.isBlank());
    }
  }

  /**
   * Reads files, directories, or bounded non-file tree/list/table selection labels in Project View
   * or a requested IDE view ({@code "auto"} by default, {@code "all"}, or a specific view
   * alias/ID/title such as {@code "commit"}, {@code "git"}, {@code "structure"}, {@code "bookmarks"},
   * {@code "find"}, {@code "problems"}), including checked files and draft commit message in Commit
   * and reporting {@code *_truncated: true} when non-file labels exceed the cap.
   *
   * @param projectPath   optional open project path or name
   * @param requestedView optional view filter ({@code null} or {@code "auto"} by default)
   * @return formatted selection report
   */
  public static @NotNull String readProjectSelection(
      @Nullable String projectPath,
      @Nullable String requestedView
  ) {
    return readProjectSelection(projectPath, requestedView, MAX_NON_FILE_SELECTION_LABELS);
  }

  /**
   * Reads files, directories, or bounded non-file tree/list/table selection labels in Project View
   * or a requested IDE view up to {@code maxItems} labels per view.
   *
   * @param projectPath   optional open project path or name
   * @param requestedView optional view filter ({@code null} or {@code "auto"} by default)
   * @param maxItems      maximum non-file selection labels per view
   * @return formatted selection report
   */
  public static @NotNull String readProjectSelection(
      @Nullable String projectPath,
      @Nullable String requestedView,
      int maxItems
  ) {
    int clampedMaxItems = Math.clamp(maxItems, 1, IdeToolConstants.MAX_SELECTION_ALLOWED_ITEMS);
    return ProjectToolSupport.onProjectEdt(ModalityState.any(), IdeToolConstants.EDT_TIMEOUT_MS, projectPath, project ->
        ProjectToolSupport.read(() -> {
          String basePath = project.getBasePath();
          ToolWindowManager twm = ToolWindowManager.getInstance(project);
          String normalizedView = normalizeViewRequest(requestedView);

          StringBuilder header = new StringBuilder();
          ProjectToolSupport.appendProjectHeader(header, project);

          if (!"auto".equals(normalizedView) && !"all".equals(normalizedView)) {
            ToolWindow target = resolveToolWindow(twm, normalizedView);
            if (target == null) {
              return formatUnknownViewReport(header.toString(), normalizedView, listAvailableViewLabels(twm));
            }
            boolean isProjectView = ToolWindowId.PROJECT_VIEW.equals(target.getId());
            ViewSelection view = readToolWindowSelection(target, target.getId(), basePath, isProjectView, clampedMaxItems);
            return formatSpecificViewReport(header.toString(), view, isProjectView);
          }

          boolean includeAll = "all".equals(normalizedView);
          ViewSelection projectView = readToolWindowSelection(
              twm.getToolWindow(ToolWindowId.PROJECT_VIEW), ToolWindowId.PROJECT_VIEW, basePath, true, clampedMaxItems
          );
          List<ViewSelection> otherViews = collectOtherViewSelections(twm, basePath, includeAll, clampedMaxItems);

          List<SelectedEntry> focusedFiles = new ArrayList<>();
          Map<String, String> focusedStatuses = new HashMap<>();
          String focusedOwnerName = null;
          Component focusedComp = WindowManager.getInstance().getFocusedComponent(project);
          if (focusedComp != null && !isTextEditorComponent(focusedComp)) {
            String simpleName = focusedComp.getClass().getSimpleName();
            focusedOwnerName = !simpleName.isEmpty() ? simpleName : focusedComp.getClass().getName();
            collectEntriesFromDataContext(
                DataManager.getInstance().getDataContext(focusedComp), basePath, focusedFiles, null, focusedStatuses
            );
          }

          return formatMultiViewReport(
              header.toString(), projectView, otherViews, focusedOwnerName, focusedFiles, focusedStatuses, includeAll
          );
        })
    );
  }

  /**
   * Formats the combined multi-view selection report used by {@code auto} and {@code all} modes.
   *
   * @param projectHeader    preformatted IDE/project header lines
   * @param projectView      Project View (or Solution Explorer) selection
   * @param otherViews       secondary tool window selections
   * @param focusedOwnerName class name of the focused non-editor component, or {@code null}
   * @param focusedFiles     files extracted from the focused component when distinct from other views
   * @return formatted report text
   */
  static @NotNull String formatMultiViewReport(
      @NotNull String projectHeader,
      @NotNull ViewSelection projectView,
      @NotNull List<ViewSelection> otherViews,
      @Nullable String focusedOwnerName,
      @NotNull List<SelectedEntry> focusedFiles
  ) {
    return formatMultiViewReport(projectHeader, projectView, otherViews, focusedOwnerName, focusedFiles, Map.of());
  }

  /**
   * Formats the combined multi-view selection report used by {@code auto} and {@code all} modes,
   * including optional VCS status tags for focused-component files.
   *
   * @param projectHeader    preformatted IDE/project header lines
   * @param projectView      Project View (or Solution Explorer) selection
   * @param otherViews       secondary tool window selections
   * @param focusedOwnerName class name of the focused non-editor component, or {@code null}
   * @param focusedFiles     files extracted from the focused component when distinct from other views
   * @param focusedStatuses  optional map from normalized path dedup keys to VCS status labels
   * @return formatted report text
   */
  static @NotNull String formatMultiViewReport(
      @NotNull String projectHeader,
      @NotNull ViewSelection projectView,
      @NotNull List<ViewSelection> otherViews,
      @Nullable String focusedOwnerName,
      @NotNull List<SelectedEntry> focusedFiles,
      @NotNull Map<String, String> focusedStatuses
  ) {
    return formatMultiViewReport(
        projectHeader, projectView, otherViews, focusedOwnerName, focusedFiles, focusedStatuses, false
    );
  }

  /**
   * Formats the combined multi-view selection report used by {@code auto} and {@code all} modes,
   * including optional VCS status tags for focused-component files and empty-selection guidance.
   *
   * @param projectHeader    preformatted IDE/project header lines
   * @param projectView      Project View (or Solution Explorer) selection
   * @param otherViews       secondary tool window selections
   * @param focusedOwnerName class name of the focused non-editor component, or {@code null}
   * @param focusedFiles     files extracted from the focused component when distinct from other views
   * @param focusedStatuses  optional map from normalized path dedup keys to VCS status labels
   * @param includeAll       whether {@code view="all"} was requested rather than {@code view="auto"}
   * @return formatted report text
   */
  static @NotNull String formatMultiViewReport(
      @NotNull String projectHeader,
      @NotNull ViewSelection projectView,
      @NotNull List<ViewSelection> otherViews,
      @Nullable String focusedOwnerName,
      @NotNull List<SelectedEntry> focusedFiles,
      @NotNull Map<String, String> focusedStatuses,
      boolean includeAll
  ) {
    StringBuilder sb = new StringBuilder(projectHeader);
    appendProjectViewSection(sb, projectView);

    if (!otherViews.isEmpty()) {
      sb.append("other_views: ").append(otherViews.size()).append('\n');
      for (ViewSelection view : otherViews) {
        String idPart = view.id().equals(view.title()) ? "" : "id=" + view.id() + ", ";
        sb.append("[view: ").append(view.title()).append("] (")
            .append(idPart)
            .append("active=").append(view.active())
            .append(", visible=").append(view.visible())
            .append(")\n");
        appendViewDetails(sb, view, "selected_files", "selected_nodes");
      }
    }

    if (!focusedFiles.isEmpty() && !matchesAnyReportedSelection(focusedFiles, projectView, otherViews)) {
      String componentLabel = (focusedOwnerName != null && !focusedOwnerName.isBlank()) ? focusedOwnerName : "unknown";
      sb.append("focused_component: ").append(componentLabel).append('\n');
      sb.append("focused_selected_files: ").append(focusedFiles.size()).append('\n');
      for (SelectedEntry entry : focusedFiles) {
        appendSelectedEntry(sb, entry, focusedStatuses);
      }
    }
    if (!projectView.hasSelection() && otherViews.isEmpty() && focusedFiles.isEmpty()) {
      sb.append(includeAll
          ? "hint: No selection found across IDE views. Check ide_get_open_editors, ide_get_vcs_diff, or git status / git diff.\n"
          : "hint: No selection found in auto mode. Retry with view=\"all\" for hidden initialized views, or check ide_get_open_editors / ide_get_vcs_diff / git status.\n");
    }
    return sb.toString().trim();
  }

  /**
   * Formats a single requested tool window's selection report, including fallback guidance when the
   * view is uninitialized or has no active selection.
   *
   * @param projectHeader preformatted IDE/project header lines
   * @param view          inspected view selection
   * @param isProjectView {@code true} when formatting the Project View / Solution Explorer
   * @return formatted report text
   */
  static @NotNull String formatSpecificViewReport(
      @NotNull String projectHeader,
      @NotNull ViewSelection view,
      boolean isProjectView
  ) {
    StringBuilder sb = new StringBuilder(projectHeader);
    if (isProjectView) {
      appendProjectViewSection(sb, view);
      if (!view.hasSelection()) {
        sb.append(SPECIFIC_VIEW_EMPTY_HINT).append('\n');
      }
      return sb.toString().trim();
    }
    sb.append("view_id: ").append(view.id()).append('\n');
    sb.append("view_title: ").append(view.title()).append('\n');
    sb.append("view_active: ").append(view.active()).append('\n');
    sb.append("view_visible: ").append(view.visible()).append('\n');
    if (!view.initialized()) {
      sb.append("selected_files: 0\n");
      sb.append("note: View is not initialized yet (no selection). Try view=\"auto\" or view=\"all\" to inspect other views.");
      return sb.toString().trim();
    }
    appendViewDetails(sb, view, "selected_files", "selected_nodes");
    if (!view.hasSelection()) {
      sb.append(SPECIFIC_VIEW_EMPTY_HINT).append('\n');
    }
    return sb.toString().trim();
  }

  /**
   * Formats an error report listing all available tool window IDs/titles when a requested view is unknown.
   *
   * @param projectHeader  preformatted IDE/project header lines
   * @param requestedView  normalized unknown view name
   * @param availableViews sorted available tool window labels
   * @return formatted unknown-view report
   */
  static @NotNull String formatUnknownViewReport(
      @NotNull String projectHeader,
      @NotNull String requestedView,
      @NotNull List<String> availableViews
  ) {
    return (projectHeader
        + "unknown_view: " + requestedView + '\n'
        + "available_views: " + String.join(", ", availableViews)).trim();
  }

  private static void appendProjectViewSection(@NotNull StringBuilder sb, @NotNull ViewSelection projectView) {
    sb.append("project_view_active: ").append(projectView.active()).append('\n');
    appendViewDetails(sb, projectView, "project_view_selected_files", "project_view_selected_nodes");
  }

  private static void appendViewDetails(
      @NotNull StringBuilder sb,
      @NotNull ViewSelection view,
      @NotNull String filesKey,
      @NotNull String nodesKey
  ) {
    sb.append(filesKey).append(": ").append(view.files().size()).append('\n');
    for (SelectedEntry entry : view.files()) {
      appendSelectedEntry(sb, entry, view.pathStatuses());
    }
    if (view.files().isEmpty() && !view.nodeLabels().isEmpty()) {
      sb.append(nodesKey).append(": ").append(view.nodeLabels().size()).append('\n');
      for (String label : view.nodeLabels()) {
        sb.append("- ").append(label).append('\n');
      }
      if (view.nodeLabelsTruncated()) {
        sb.append(nodesKey).append("_truncated: true\n");
      }
    }
    if (!view.includedFiles().isEmpty()) {
      sb.append("included_files: ").append(view.includedFiles().size()).append('\n');
      for (SelectedEntry entry : view.includedFiles()) {
        appendSelectedEntry(sb, entry, view.pathStatuses());
      }
    }
    if (view.commitMessage() != null && !view.commitMessage().isBlank()) {
      sb.append("--- commit message ---\n");
      sb.append(view.commitMessage());
      if (!view.commitMessage().endsWith("\n")) {
        sb.append('\n');
      }
      sb.append("--- end commit message ---\n");
    }
  }

  private static @NotNull List<ViewSelection> collectOtherViewSelections(
      @NotNull ToolWindowManager twm,
      @Nullable String basePath,
      boolean includeAll,
      int maxItems
  ) {
    List<String> orderedIds = new ArrayList<>(SECONDARY_SELECTION_VIEW_IDS);
    for (String id : twm.getToolWindowIds()) {
      if (!SECONDARY_SELECTION_VIEW_IDS.contains(id) && !EXCLUDED_AUTO_VIEW_IDS.contains(id)) {
        orderedIds.add(id);
      }
    }

    List<ViewSelection> results = new ArrayList<>();
    Set<String> checkedIds = new HashSet<>();
    for (String candidateId : orderedIds) {
      ToolWindow tw = twm.getToolWindow(candidateId);
      if (tw == null || !checkedIds.add(tw.getId())) {
        continue;
      }
      boolean isKnown = SECONDARY_SELECTION_VIEW_IDS.contains(tw.getId());
      boolean alwaysCheck = isKnown && (includeAll || ALWAYS_CHECK_IF_INITIALIZED_VIEWS.contains(tw.getId()));
      if (!alwaysCheck && !tw.isVisible() && !tw.isActive()) {
        continue;
      }
      ViewSelection selection = readToolWindowSelection(tw, tw.getId(), basePath, false, maxItems);
      boolean include = isKnown
          ? selection.hasSelection()
          : (!selection.files().isEmpty() || (includeAll && selection.hasSelection()));
      if (include) {
        results.add(selection);
      }
    }
    return results;
  }

  private static @NotNull ViewSelection readToolWindowSelection(
      @Nullable ToolWindow tw,
      @NotNull String fallbackId,
      @Nullable String basePath,
      boolean allowComponentFallback,
      int maxItems
  ) {
    if (tw == null) {
      return new ViewSelection(fallbackId, fallbackId, false, false, false, List.of(), List.of(), List.of(), null);
    }
    String id = tw.getId();
    String title = resolveToolWindowTitle(tw);
    boolean active = tw.isActive();
    boolean visible = tw.isVisible();
    ContentManager cm = tw.getContentManagerIfCreated();
    Content selectedContent = cm != null ? cm.getSelectedContent() : null;
    JComponent root = selectedContent != null ? selectedContent.getComponent() : null;
    if (root == null && (allowComponentFallback || active || visible)) {
      root = tw.getComponent();
    }
    if (root == null) {
      return new ViewSelection(id, title, active, visible, false, List.of(), List.of(), List.of(), null);
    }

    List<SelectedEntry> files = new ArrayList<>();
    List<String> nodeLabels = new ArrayList<>();
    List<SelectedEntry> includedFiles = new ArrayList<>();
    Map<String, String> pathStatuses = new HashMap<>();
    boolean[] nodeLabelsTruncated = {false};
    String commitMessage = collectSelectionFromRoot(
        root, basePath, files, nodeLabels, nodeLabelsTruncated, includedFiles, pathStatuses, maxItems
    );
    return new ViewSelection(
        id,
        title,
        active,
        visible,
        true,
        List.copyOf(files),
        List.copyOf(nodeLabels),
        nodeLabelsTruncated[0],
        List.copyOf(includedFiles),
        commitMessage,
        Map.copyOf(pathStatuses)
    );
  }

  private static @NotNull String resolveToolWindowTitle(@NotNull ToolWindow tw) {
    String stripe = tw.getStripeTitle();
    if (stripe != null && !stripe.isBlank()) {
      return stripe;
    }
    String title = tw.getTitle();
    if (title != null && !title.isBlank()) {
      return title;
    }
    return tw.getId();
  }

  private static @Nullable ToolWindow resolveToolWindow(@NotNull ToolWindowManager twm, @NotNull String requestedView) {
    for (String candidateId : resolveViewCandidateIds(requestedView)) {
      ToolWindow direct = twm.getToolWindow(candidateId);
      if (direct != null) {
        return direct;
      }
    }
    String compactTarget = compactViewName(requestedView);
    if (compactTarget.isEmpty()) {
      return null;
    }
    ToolWindow partialMatch = null;
    for (String id : twm.getToolWindowIds()) {
      ToolWindow tw = twm.getToolWindow(id);
      if (tw == null) {
        continue;
      }
      List<String> candidates = Arrays.asList(tw.getId(), tw.getStripeTitle(), tw.getTitle());
      if (matchesNameCandidates(candidates, compactTarget, false)) {
        return tw;
      }
      if (partialMatch == null && matchesNameCandidates(candidates, compactTarget, true)) {
        partialMatch = tw;
      }
    }
    return partialMatch;
  }

  /**
   * Checks whether any non-blank view identifier/title in {@code candidates} matches
   * {@code compactTarget} (either exactly or by substring when {@code partial} is {@code true}).
   *
   * @param candidates    candidate tool window IDs and titles
   * @param compactTarget compacted lower-case query string
   * @param partial       whether substring matches are accepted
   * @return {@code true} if any candidate matches
   */
  static boolean matchesNameCandidates(
      @NotNull List<@Nullable String> candidates,
      @NotNull String compactTarget,
      boolean partial
  ) {
    if (compactTarget.isEmpty()) {
      return false;
    }
    for (String candidate : candidates) {
      if (candidate == null || candidate.isBlank()) {
        continue;
      }
      String compactCandidate = compactViewName(candidate);
      if (partial ? compactCandidate.contains(compactTarget) : compactCandidate.equals(compactTarget)) {
        return true;
      }
    }
    return false;
  }

  private static @NotNull List<String> listAvailableViewLabels(@NotNull ToolWindowManager twm) {
    List<String> labels = new ArrayList<>();
    for (String id : twm.getToolWindowIds()) {
      ToolWindow tw = twm.getToolWindow(id);
      if (tw == null) {
        continue;
      }
      String title = resolveToolWindowTitle(tw);
      labels.add(title.equals(id) ? id : id + " (" + title + ")");
    }
    labels.sort(String.CASE_INSENSITIVE_ORDER);
    return labels;
  }

  /**
   * Normalizes a {@code view} argument, defaulting blank values to {@code "auto"}.
   *
   * @param requestedView raw view filter, or {@code null}
   * @return {@code "auto"}, {@code "all"}, or trimmed view query
   */
  static @NotNull String normalizeViewRequest(@Nullable String requestedView) {
    if (requestedView == null || requestedView.isBlank()) {
      return "auto";
    }
    String trimmed = requestedView.trim();
    String lower = trimmed.toLowerCase(Locale.ROOT);
    return ("auto".equals(lower) || "all".equals(lower)) ? lower : trimmed;
  }

  /**
   * Expands known view aliases (such as {@code "solution"} or {@code "changes"}) into candidate
   * JetBrains tool window IDs while preserving the trimmed input as a fallback.
   *
   * @param requestedView non-blank view filter
   * @return ordered list of candidate tool window IDs
   */
  static @NotNull List<String> resolveViewCandidateIds(@NotNull String requestedView) {
    String trimmed = requestedView.trim();
    if (trimmed.isEmpty()) {
      return List.of();
    }
    String compactKey = compactViewName(trimmed);
    LinkedHashSet<String> candidates = new LinkedHashSet<>();
    List<String> aliased = VIEW_ALIASES.get(compactKey);
    if (aliased != null) {
      candidates.addAll(aliased);
    }
    candidates.add(trimmed);
    return List.copyOf(candidates);
  }

  private static @NotNull String compactViewName(@NotNull String raw) {
    return COMPACT_VIEW_NAME_PATTERN.matcher(raw.trim().toLowerCase(Locale.ROOT)).replaceAll("");
  }

  private static boolean matchesAnyReportedSelection(
      @NotNull List<SelectedEntry> focusedFiles,
      @NotNull ViewSelection projectView,
      @NotNull List<ViewSelection> otherViews
  ) {
    if (sameSelectedPaths(projectView.files(), focusedFiles)) {
      return true;
    }
    for (ViewSelection view : otherViews) {
      if (sameSelectedPaths(view.files(), focusedFiles)) {
        return true;
      }
    }
    return false;
  }

  private static void appendSelectedEntry(
      StringBuilder sb,
      SelectedEntry entry,
      Map<String, String> pathStatuses
  ) {
    String status = pathStatuses.get(normalizeDedupKey(entry.absolutePath(), !SystemInfo.isFileSystemCaseSensitive));
    sb.append("- [").append(entry.directory() ? "dir" : "file").append("] ").append(entry.displayPath());
    if (status != null && !status.isBlank()) {
      sb.append(" [").append(status).append(']');
    }
    if (!entry.displayPath().equals(entry.absolutePath())) {
      sb.append(" (").append(entry.absolutePath()).append(')');
    }
    sb.append('\n');
  }

  /**
   * Collects selected file entries, fallback non-file tree/list/table labels, Commit checked files,
   * VCS file statuses, and draft commit message from a tool-window root component.
   *
   * @param root                   tool-window root Swing component
   * @param basePath               project root path, or {@code null}
   * @param outFiles               output list receiving selected file entries
   * @param outNodeLabels          output list receiving fallback node labels when no files are found
   * @param outNodeLabelsTruncated single-element flag set to {@code true} if node labels exceed {@code maxItems}
   * @param outIncludedFiles       output list receiving checked/included Commit entries
   * @param pathStatuses           map collecting VCS status strings keyed by normalized path
   * @param maxItems               maximum fallback selection labels to collect
   * @return draft commit message if available, or {@code null}
   */
  static @Nullable String collectSelectionFromRoot(
      JComponent root,
      @Nullable String basePath,
      List<SelectedEntry> outFiles,
      List<String> outNodeLabels,
      boolean[] outNodeLabelsTruncated,
      List<SelectedEntry> outIncludedFiles,
      Map<String, String> pathStatuses,
      int maxItems
  ) {
    return collectSelectionFromRoot(
        root,
        basePath,
        outFiles,
        outNodeLabels,
        outNodeLabelsTruncated,
        outIncludedFiles,
        pathStatuses,
        maxItems,
        comp -> DataManager.getInstance().getDataContext(comp)
    );
  }

  /**
   * Collects selection, Commit, and VCS status metadata from {@code root} using {@code dataContextFn},
   * prioritizing focused child trees/lists/tables over panel-level contexts.
   *
   * @param root                   tool-window root Swing component
   * @param basePath               project root path, or {@code null}
   * @param outFiles               output list receiving selected file entries
   * @param outNodeLabels          output list receiving fallback node labels when no files are found
   * @param outNodeLabelsTruncated single-element flag set to {@code true} if node labels exceed {@code maxItems}
   * @param outIncludedFiles       output list receiving checked/included Commit entries
   * @param pathStatuses           map collecting VCS status strings keyed by normalized path
   * @param maxItems               maximum fallback selection labels to collect
   * @param dataContextFn          resolver obtaining the {@link DataContext} for a Swing component
   * @return draft commit message if available, or {@code null}
   */
  static @Nullable String collectSelectionFromRoot(
      JComponent root,
      @Nullable String basePath,
      List<SelectedEntry> outFiles,
      List<String> outNodeLabels,
      boolean[] outNodeLabelsTruncated,
      List<SelectedEntry> outIncludedFiles,
      Map<String, String> pathStatuses,
      int maxItems,
      Function<JComponent, DataContext> dataContextFn
  ) {
    List<JTree> trees = new ArrayList<>();
    ToolWindowOutputExtractor.collectComponents(root, JTree.class, trees);
    trees.sort(Comparator.comparing((JTree t) -> !t.isFocusOwner()));
    List<DataContext> treeContexts = new ArrayList<>(trees.size());
    for (JTree tree : trees) {
      treeContexts.add(dataContextFn.apply(tree));
    }

    // Prioritize focused subcomponents so panel-level rootCtx cannot mask an active tree/list/table selection.
    for (int i = 0; i < trees.size() && trees.get(i).isFocusOwner(); i++) {
      collectEntriesIntoSink(treeContexts.get(i), basePath, outFiles, pathStatuses);
    }

    List<JComponent> listOrTables = new ArrayList<>();
    ToolWindowOutputExtractor.collectComponents(root, JList.class, listOrTables);
    ToolWindowOutputExtractor.collectComponents(root, JTable.class, listOrTables);
    listOrTables.sort(Comparator.comparing((JComponent c) -> !c.isFocusOwner()));
    if (outFiles.isEmpty()) {
      for (JComponent comp : listOrTables) {
        if (!comp.isFocusOwner()) {
          break;
        }
        collectEntriesFromDataContext(dataContextFn.apply(comp), basePath, outFiles, null, pathStatuses);
        if (!outFiles.isEmpty()) {
          break;
        }
      }
    }

    DataContext rootCtx = dataContextFn.apply(root);
    collectEntriesIntoSink(rootCtx, basePath, outFiles, pathStatuses);
    String commitMessage = collectCommitStateFromDataContext(rootCtx, basePath, outIncludedFiles, pathStatuses);

    for (int i = 0; i < trees.size(); i++) {
      JTree tree = trees.get(i);
      DataContext treeCtx = treeContexts.get(i);
      if (!tree.isFocusOwner()) {
        collectEntriesIntoSink(treeCtx, basePath, outFiles, pathStatuses);
      }
      if (outIncludedFiles.isEmpty() || commitMessage == null) {
        List<SelectedEntry> includedSink = outIncludedFiles.isEmpty() ? outIncludedFiles : null;
        String treeCommitMsg = collectCommitStateFromDataContext(treeCtx, basePath, includedSink, pathStatuses);
        if (commitMessage == null) {
          commitMessage = treeCommitMsg;
        }
      }
      if (outIncludedFiles.isEmpty()) {
        collectIncludedSetFromTree(tree, basePath, outIncludedFiles, pathStatuses);
      }
      if (outFiles.isEmpty() && outNodeLabels.isEmpty()) {
        TreePath[] paths = tree.getSelectionPaths();
        if (paths != null && paths.length > 0) {
          Set<String> seenNodeLabels = new LinkedHashSet<>(outNodeLabels);
          for (TreePath tp : paths) {
            Object last = tp.getLastPathComponent();
            if (last == null) {
              continue;
            }
            int row = tree.getRowForPath(tp);
            String rendered = ToolWindowOutputExtractor.renderTreeNodeText(
                tree, last, tree.getModel() != null && tree.getModel().isLeaf(last), Math.max(0, row)
            );
            if (!appendBoundedLabel(rendered, seenNodeLabels, outNodeLabels, maxItems)) {
              outNodeLabelsTruncated[0] = true;
              break;
            }
          }
        }
      }
    }

    if (outFiles.isEmpty()) {
      for (JComponent comp : listOrTables) {
        if (comp.isFocusOwner()) {
          continue;
        }
        collectEntriesFromDataContext(dataContextFn.apply(comp), basePath, outFiles, null, pathStatuses);
        if (!outFiles.isEmpty()) {
          break;
        }
      }
      if (outFiles.isEmpty() && outNodeLabels.isEmpty()) {
        for (JComponent comp : listOrTables) {
          boolean truncated = false;
          if (comp instanceof JList<?> jList) {
            truncated = collectListSelectionLabels(jList, outNodeLabels, maxItems);
          } else if (comp instanceof JTable jTable) {
            truncated = collectTableSelectionLabels(jTable, outNodeLabels, maxItems);
          }
          if (truncated) {
            outNodeLabelsTruncated[0] = true;
          }
          if (!outNodeLabels.isEmpty()) {
            break;
          }
        }
      }
    }
    return commitMessage;
  }

  private static void collectEntriesIntoSink(
      DataContext ctx,
      @Nullable String basePath,
      List<SelectedEntry> outFiles,
      @Nullable Map<String, String> pathStatuses
  ) {
    if (outFiles.isEmpty()) {
      collectEntriesFromDataContext(ctx, basePath, outFiles, null, pathStatuses);
    } else if (pathStatuses != null) {
      collectEntriesFromDataContext(ctx, basePath, new ArrayList<>(), null, pathStatuses);
    }
  }

  /**
   * Extracts deduplicated project-relative or absolute display paths from {@code ctx}, including
   * standard VFS file keys as well as VCS change and file-path keys.
   *
   * @param ctx      action or component data context
   * @param basePath project root path, or {@code null}
   * @return immutable list of selected display paths
   */
  public static @NotNull List<String> collectSelectedDisplayPaths(
      @NotNull DataContext ctx,
      @Nullable String basePath
  ) {
    return collectSelectedDisplayPaths(ctx, basePath, null);
  }

  /**
   * Extracts deduplicated project-relative or absolute display paths from {@code ctx}, optionally
   * filtering candidate {@link VirtualFile}s before normalization.
   *
   * @param ctx        action or component data context
   * @param basePath   project root path, or {@code null}
   * @param fileFilter optional predicate filtering {@link VirtualFile} entries
   * @return immutable list of selected display paths
   */
  public static @NotNull List<String> collectSelectedDisplayPaths(
      @NotNull DataContext ctx,
      @Nullable String basePath,
      @Nullable Predicate<VirtualFile> fileFilter
  ) {
    List<SelectedEntry> entries = new ArrayList<>();
    collectEntriesFromDataContext(ctx, basePath, entries, fileFilter);
    return entries.stream().map(SelectedEntry::displayPath).distinct().toList();
  }

  /**
   * Collects bounded, deduplicated plain-text labels for selected items in a {@link JList}.
   *
   * @param list      Swing list component
   * @param outLabels output list receiving rendered item labels
   * @param <T>       list element type
   * @return {@code true} if selection exceeded {@link #MAX_NON_FILE_SELECTION_LABELS}
   */
  static <T> boolean collectListSelectionLabels(@NotNull JList<T> list, @NotNull List<String> outLabels) {
    return collectListSelectionLabels(list, outLabels, MAX_NON_FILE_SELECTION_LABELS);
  }

  /**
   * Collects bounded, deduplicated plain-text labels for selected items in a {@link JList} up to
   * {@code maxItems}.
   *
   * @param list      Swing list component
   * @param outLabels output list receiving rendered item labels
   * @param maxItems  maximum labels to collect
   * @param <T>       list element type
   * @return {@code true} if selection exceeded {@code maxItems}
   */
  static <T> boolean collectListSelectionLabels(
      @NotNull JList<T> list,
      @NotNull List<String> outLabels,
      int maxItems
  ) {
    int[] indices = list.getSelectedIndices();
    if (indices.length == 0) {
      return false;
    }
    ListModel<T> model = list.getModel();
    ListCellRenderer<? super T> renderer = list.getCellRenderer();
    Set<String> seen = new LinkedHashSet<>(outLabels);
    for (int idx : indices) {
      if (idx < 0 || idx >= model.getSize()) {
        continue;
      }
      String text = "";
      try {
        T value = model.getElementAt(idx);
        if (renderer != null) {
          Component comp = renderer.getListCellRendererComponent(list, value, idx, true, false);
          text = ToolWindowOutputExtractor.extractComponentText(comp).trim();
        }
        if (text.isEmpty()) {
          text = Objects.toString(value, "").trim();
        }
      } catch (RuntimeException e) {
        if (e instanceof ControlFlowException) {
          throw e;
        }
      }
      if (!appendBoundedLabel(text, seen, outLabels, maxItems)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Collects bounded, deduplicated row summaries ({@code col1 | col2 | ...}) for selected rows in
   * a {@link JTable}.
   *
   * @param table     Swing table component
   * @param outLabels output list receiving rendered row labels
   * @return {@code true} if selection exceeded {@link #MAX_NON_FILE_SELECTION_LABELS}
   */
  static boolean collectTableSelectionLabels(@NotNull JTable table, @NotNull List<String> outLabels) {
    return collectTableSelectionLabels(table, outLabels, MAX_NON_FILE_SELECTION_LABELS);
  }

  /**
   * Collects bounded, deduplicated row summaries ({@code col1 | col2 | ...}) for selected rows in
   * a {@link JTable} up to {@code maxItems}.
   *
   * @param table     Swing table component
   * @param outLabels output list receiving rendered row labels
   * @param maxItems  maximum labels to collect
   * @return {@code true} if selection exceeded {@code maxItems}
   */
  static boolean collectTableSelectionLabels(
      @NotNull JTable table,
      @NotNull List<String> outLabels,
      int maxItems
  ) {
    int[] rows = table.getSelectedRows();
    int colCount = table.getColumnCount();
    if (rows.length == 0 || colCount <= 0) {
      return false;
    }
    Set<String> seen = new LinkedHashSet<>(outLabels);
    for (int row : rows) {
      if (row < 0 || row >= table.getRowCount()) {
        continue;
      }
      StringBuilder rowText = new StringBuilder();
      for (int col = 0; col < colCount; col++) {
        String cell = "";
        try {
          Object val = table.getValueAt(row, col);
          javax.swing.table.TableCellRenderer renderer = table.getCellRenderer(row, col);
          if (renderer != null) {
            Component comp = renderer.getTableCellRendererComponent(table, val, true, false, row, col);
            cell = ToolWindowOutputExtractor.extractComponentText(comp).trim();
          }
          if (cell.isEmpty()) {
            cell = Objects.toString(val, "").trim();
          }
        } catch (RuntimeException e) {
          if (e instanceof ControlFlowException) {
            throw e;
          }
        }
        if (!cell.isEmpty()) {
          if (!rowText.isEmpty()) {
            rowText.append(" | ");
          }
          rowText.append(cell);
        }
      }
      if (!appendBoundedLabel(rowText.toString(), seen, outLabels, maxItems)) {
        return true;
      }
    }
    return false;
  }

  private static boolean appendBoundedLabel(
      @Nullable String rawLabel,
      @NotNull Set<String> seen,
      @NotNull List<String> outLabels,
      int maxItems
  ) {
    if (rawLabel == null || rawLabel.isBlank()) {
      return true;
    }
    String trimmed = NEWLINE_RUN_PATTERN.matcher(rawLabel).replaceAll(" ").trim();
    if (trimmed.isEmpty() || !seen.add(trimmed)) {
      return true;
    }
    if (outLabels.size() >= maxItems) {
      return false;
    }
    outLabels.add(trimmed);
    return true;
  }

  /**
   * Extracts deduplicated selected file/directory entries from {@code ctx} into {@code out}.
   *
   * @param ctx      action or component data context
   * @param basePath project root path, or {@code null}
   * @param out      output list receiving selected entries
   */
  static void collectEntriesFromDataContext(
      DataContext ctx,
      @Nullable String basePath,
      List<SelectedEntry> out
  ) {
    collectEntriesFromDataContext(ctx, basePath, out, null, null);
  }

  /**
   * Extracts deduplicated selected file/directory entries from {@code ctx} into {@code out},
   * optionally filtering candidate {@link VirtualFile}s.
   *
   * @param ctx        action or component data context
   * @param basePath   project root path, or {@code null}
   * @param out        output list receiving selected entries
   * @param fileFilter optional predicate filtering {@link VirtualFile} entries
   */
  static void collectEntriesFromDataContext(
      DataContext ctx,
      @Nullable String basePath,
      List<SelectedEntry> out,
      @Nullable Predicate<VirtualFile> fileFilter
  ) {
    collectEntriesFromDataContext(ctx, basePath, out, fileFilter, null);
  }

  /**
   * Extracts deduplicated selected file/directory entries and optional VCS statuses from {@code ctx}.
   *
   * @param ctx          action or component data context
   * @param basePath     project root path, or {@code null}
   * @param out          output list receiving selected entries
   * @param fileFilter   optional predicate filtering {@link VirtualFile} entries
   * @param pathStatuses optional map populated with VCS status labels keyed by normalized path
   */
  static void collectEntriesFromDataContext(
      DataContext ctx,
      @Nullable String basePath,
      List<SelectedEntry> out,
      @Nullable Predicate<VirtualFile> fileFilter,
      @Nullable Map<String, String> pathStatuses
  ) {
    Set<String> seen = existingPathSet(out);
    VirtualFile[] files = safeGetData(ctx, CommonDataKeys.VIRTUAL_FILE_ARRAY);
    if (files != null) {
      for (VirtualFile vf : files) {
        if (vf != null && vf.isValid() && (fileFilter == null || fileFilter.test(vf))) {
          addVirtualFileEntry(vf, basePath, seen, out);
        }
      }
    }
    VirtualFile single = safeGetData(ctx, CommonDataKeys.VIRTUAL_FILE);
    if (single != null && single.isValid() && (fileFilter == null || fileFilter.test(single))) {
      addVirtualFileEntry(single, basePath, seen, out);
    }

    VcsPlatformBridge vcs = VcsPlatformBridge.getInstance();
    if (vcs != null) {
      VcsPlatformBridge.EntrySink sink = new VcsPlatformBridge.EntrySink() {
        @Override
        public void accept(@NotNull String absPath, boolean isDir) {
          addPathEntry(absPath, isDir, basePath, seen, out, null, pathStatuses);
        }

        @Override
        public void accept(@NotNull String absPath, boolean isDir, @Nullable String status) {
          addPathEntry(absPath, isDir, basePath, seen, out, status, pathStatuses);
        }
      };
      if (fileFilter != null) {
        vcs.collectDataContextEntries(ctx, new VcsPlatformBridge.EntrySink() {
          @Override
          public void accept(@NotNull String absolutePath, boolean directory) {
            sink.accept(absolutePath, directory);
          }

          @Override
          public void accept(@NotNull String absolutePath, boolean directory, @Nullable String status) {
            sink.accept(absolutePath, directory, status);
          }

          @Override
          public void acceptVirtualFile(@Nullable VirtualFile vf) {
            acceptVirtualFile(vf, null);
          }

          @Override
          public void acceptVirtualFile(@Nullable VirtualFile vf, @Nullable String status) {
            if (vf != null && vf.isValid() && fileFilter.test(vf)) {
              accept(vf.getPath(), vf.isDirectory(), status);
            }
          }
        });
      } else {
        vcs.collectDataContextEntries(ctx, sink);
      }
    }
  }

  /**
   * Extracts Commit tool window state (checked files and bounded draft commit message) from {@code ctx}.
   *
   * @param ctx         action or component data context
   * @param basePath    project root path, or {@code null}
   * @param outIncluded optional output list receiving checked/included entries
   * @return bounded draft commit message, or {@code null} if absent or blank
   */
  static @Nullable String collectCommitStateFromDataContext(
      @NotNull DataContext ctx,
      @Nullable String basePath,
      @Nullable List<SelectedEntry> outIncluded
  ) {
    return collectCommitStateFromDataContext(ctx, basePath, outIncluded, null);
  }

  /**
   * Extracts Commit tool window state (checked files, VCS statuses, and bounded draft commit
   * message) from {@code ctx}.
   *
   * @param ctx          action or component data context
   * @param basePath     project root path, or {@code null}
   * @param outIncluded  optional output list receiving checked/included entries
   * @param pathStatuses optional map populated with VCS status labels keyed by normalized path
   * @return bounded draft commit message, or {@code null} if absent or blank
   */
  static @Nullable String collectCommitStateFromDataContext(
      @NotNull DataContext ctx,
      @Nullable String basePath,
      @Nullable List<SelectedEntry> outIncluded,
      @Nullable Map<String, String> pathStatuses
  ) {
    VcsPlatformBridge vcs = VcsPlatformBridge.getInstance();
    if (vcs == null) {
      return null;
    }
    VcsPlatformBridge.EntrySink sink = null;
    if (outIncluded != null) {
      Set<String> seen = existingPathSet(outIncluded);
      sink = new VcsPlatformBridge.EntrySink() {
        @Override
        public void accept(@NotNull String absPath, boolean isDir) {
          addPathEntry(absPath, isDir, basePath, seen, outIncluded, null, pathStatuses);
        }

        @Override
        public void accept(@NotNull String absPath, boolean isDir, @Nullable String status) {
          addPathEntry(absPath, isDir, basePath, seen, outIncluded, status, pathStatuses);
        }
      };
    }
    return formatCommitMessage(vcs.collectCommitState(ctx, sink));
  }

  private static @Nullable String formatCommitMessage(@Nullable String rawText) {
    if (rawText == null || rawText.isBlank()) {
      return null;
    }
    return TextSliceSupport.truncateChars(rawText.trim(), MAX_COMMIT_MESSAGE_CHARS, false);
  }

  private static void collectIncludedSetFromTree(
      @NotNull JTree tree,
      @Nullable String basePath,
      @NotNull List<SelectedEntry> outIncluded,
      @Nullable Map<String, String> pathStatuses
  ) {
    VcsPlatformBridge vcs = VcsPlatformBridge.getInstance();
    if (vcs == null) {
      return;
    }
    Set<String> seen = existingPathSet(outIncluded);
    vcs.collectIncludedSetFromTree(tree, new VcsPlatformBridge.EntrySink() {
      @Override
      public void accept(@NotNull String absPath, boolean isDir) {
        addPathEntry(absPath, isDir, basePath, seen, outIncluded, null, pathStatuses);
      }

      @Override
      public void accept(@NotNull String absPath, boolean isDir, @Nullable String status) {
        addPathEntry(absPath, isDir, basePath, seen, outIncluded, status, pathStatuses);
      }
    });
  }

  private static @NotNull Set<String> existingPathSet(@NotNull List<SelectedEntry> entries) {
    Set<String> seen = new HashSet<>();
    for (SelectedEntry existing : entries) {
      seen.add(normalizeDedupKey(existing.absolutePath(), !SystemInfo.isFileSystemCaseSensitive));
    }
    return seen;
  }

  /**
   * Normalizes a file path into a forward-slash deduplication key (lowercased when
   * {@code caseInsensitive} is {@code true}).
   *
   * @param path            file path string
   * @param caseInsensitive whether comparisons are case-insensitive
   * @return normalized deduplication key
   */
  static @NotNull String normalizeDedupKey(@NotNull String path, boolean caseInsensitive) {
    String normalized = path.replace('\\', '/');
    return caseInsensitive ? normalized.toLowerCase(Locale.ROOT) : normalized;
  }

  /**
   * Safely queries {@code key} from {@code ctx}, rethrowing {@link ControlFlowException} and
   * returning {@code null} if the data provider throws any other runtime exception.
   *
   * @param ctx data context to query
   * @param key typed data key
   * @param <T> expected value type
   * @return resolved data value, or {@code null} when absent or unavailable
   */
  public static <T> @Nullable T safeGetData(@NotNull DataContext ctx, @NotNull DataKey<T> key) {
    try {
      return key.getData(ctx);
    } catch (RuntimeException e) {
      if (e instanceof ControlFlowException) {
        throw e;
      }
      return null;
    }
  }

  private static void addVirtualFileEntry(
      @Nullable VirtualFile vf,
      @Nullable String basePath,
      @NotNull Set<String> seen,
      @NotNull List<SelectedEntry> out
  ) {
    if (vf != null && vf.isValid()) {
      addPathEntry(vf.getPath(), vf.isDirectory(), basePath, seen, out, null, null);
    }
  }

  private static void addPathEntry(
      @NotNull String pathStr,
      boolean isDir,
      @Nullable String basePath,
      @NotNull Set<String> seen,
      @NotNull List<SelectedEntry> out,
      @Nullable String status,
      @Nullable Map<String, String> pathStatuses
  ) {
    if (pathStr.isBlank()) {
      return;
    }
    String normalized = pathStr.replace('\\', '/');
    String key = normalizeDedupKey(normalized, !SystemInfo.isFileSystemCaseSensitive);
    if (status != null && !status.isBlank() && pathStatuses != null) {
      pathStatuses.putIfAbsent(key, status);
    }
    if (seen.add(key)) {
      out.add(new SelectedEntry(ProjectToolSupport.toDisplayPath(basePath, normalized), normalized, isDir));
    }
  }

  /**
   * Returns {@code true} when {@code component} is an editor text or gutter component.
   *
   * @param component Swing/AWT component to inspect
   * @return {@code true} if the component belongs to a text editor surface
   */
  public static boolean isTextEditorComponent(@NotNull Component component) {
    String name = component.getClass().getSimpleName();
    return name.startsWith("EditorComponent") || name.startsWith("EditorGutter");
  }

  private static boolean sameSelectedPaths(List<SelectedEntry> a, List<SelectedEntry> b) {
    if (a.size() != b.size()) {
      return false;
    }
    return a.stream().map(e -> normalizeDedupKey(e.absolutePath(), !SystemInfo.isFileSystemCaseSensitive)).collect(Collectors.toSet())
        .equals(b.stream().map(e -> normalizeDedupKey(e.absolutePath(), !SystemInfo.isFileSystemCaseSensitive)).collect(Collectors.toSet()));
  }
}
