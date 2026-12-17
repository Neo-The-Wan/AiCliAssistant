package org.xutil.aicli.service.tools;

import com.intellij.openapi.*;
import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.vcs.*;
import com.intellij.openapi.vcs.changes.*;
import com.intellij.openapi.vcs.history.*;
import com.intellij.openapi.wm.*;
import com.intellij.vcs.commit.*;
import org.jetbrains.annotations.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.*;
import org.xutil.aicli.service.tools.ProjectSelectionTools.*;

import javax.swing.*;
import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link ProjectSelectionTools}.
 */
class ProjectSelectionToolsTest {

  /**
   * Temporary project root directory injected by JUnit.
   */
  @TempDir
  Path projectDir;

  private record StubRevision(FilePath file) implements ContentRevision {
    @Override
    public @Nullable String getContent() {
      return null;
    }

    @Override
    public @NotNull FilePath getFile() {
      return file;
    }

    @Override
    public @NotNull VcsRevisionNumber getRevisionNumber() {
      return VcsRevisionNumber.NULL;
    }
  }

  private static final class StubCommitMessageUi implements CommitMessageUi {
    private String text;

    private StubCommitMessageUi(String text) {
      this.text = text;
    }

    @Override
    public @NotNull String getText() {
      return text;
    }

    @Override
    public void setText(@Nullable String value) {
      this.text = value != null ? value : "";
    }

    @Override
    public void focus() {
    }

    @Override
    public void startLoading() {
    }

    @Override
    public void stopLoading() {
    }
  }

  @SuppressWarnings("removal")
  private record StubCommitWorkflowUi(
      List<Change> includedChanges,
      List<FilePath> includedUnversioned,
      CommitMessageUi commitMessageUi
  ) implements CommitWorkflowUi {
    @Override
    public @NotNull CommitMessageUi getCommitMessageUi() {
      return commitMessageUi;
    }

    @Override
    public @NotNull String getDefaultCommitActionName() {
      return "Commit";
    }

    @Override
    public void setDefaultCommitActionName(@NotNull String actionName) {
    }

    @Override
    public boolean activate() {
      return true;
    }

    @Override
    public void addDataProvider(@NotNull DataProvider provider) {
    }

    @Override
    public void addExecutorListener(@NotNull CommitExecutorListener listener, @NotNull Disposable parent) {
    }

    @Override
    public @NotNull List<Change> getDisplayedChanges() {
      return includedChanges;
    }

    @Override
    public @NotNull List<Change> getIncludedChanges() {
      return includedChanges;
    }

    @Override
    public @NotNull List<FilePath> getDisplayedUnversionedFiles() {
      return includedUnversioned;
    }

    @Override
    public @NotNull List<FilePath> getIncludedUnversionedFiles() {
      return includedUnversioned;
    }

    @Override
    public void addInclusionListener(@NotNull InclusionListener listener, @NotNull Disposable parent) {
    }

    @Override
    public void startBeforeCommitChecks() {
    }

    @Override
    public void endBeforeCommitChecks(@NotNull CommitChecksResult result) {
    }

    @Override
    public void uiDataSnapshot(@NotNull DataSink sink) {
    }

    @Override
    public void dispose() {
    }
  }

  /**
   * Verifies that DataContext extraction handles VCS file paths, changes (including deleted files),
   * and Commit workflow state (included files and draft commit message).
   */
  @Test
  @SuppressWarnings({"deprecation", "removal"})
  void collectEntriesAndCommitStateFromDataContext() {

    String basePath = projectDir.toString().replace('\\', '/');
    FilePath modifiedFp = new LocalFilePath(basePath + "/src/App.java", false);
    FilePath deletedFp = new LocalFilePath(basePath + "/src/Removed.java", false);
    FilePath unversionedDirFp = new LocalFilePath(basePath + "/notes", true);
    FilePath unversionedFileFp = new LocalFilePath(basePath + "/notes/todo.md", false);

    Change modifiedChange = new Change(new StubRevision(modifiedFp), new StubRevision(modifiedFp));
    Change deletedChange = new Change(new StubRevision(deletedFp), null);
    CommitWorkflowUi workflowUi = new StubCommitWorkflowUi(
        List.of(modifiedChange),
        List.of(unversionedFileFp),
        new StubCommitMessageUi("feat: extend view selection")
    );

    Map<String, Object> data = Map.of(
        VcsDataKeys.FILE_PATHS.getName(), List.of(unversionedDirFp, modifiedFp),
        VcsDataKeys.SELECTED_CHANGES.getName(), new Change[]{modifiedChange, deletedChange},
        VcsDataKeys.COMMIT_WORKFLOW_UI.getName(), workflowUi
    );
    DataContext ctx = data::get;

    List<SelectedEntry> out = new ArrayList<>();
    ProjectSelectionTools.collectEntriesFromDataContext(ctx, basePath, out);
    assertEquals(
        List.of(
            new SelectedEntry("notes", basePath + "/notes", true),
            new SelectedEntry("src/App.java", basePath + "/src/App.java", false),
            new SelectedEntry("src/Removed.java", basePath + "/src/Removed.java", false)
        ),
        out
    );

    assertEquals(
        List.of("notes", "src/App.java", "src/Removed.java"),
        ProjectSelectionTools.collectSelectedDisplayPaths(ctx, basePath)
    );

    List<SelectedEntry> included = new ArrayList<>();
    Map<String, String> statuses = new HashMap<>();
    String commitMessage = ProjectSelectionTools.collectCommitStateFromDataContext(ctx, basePath, included, statuses);
    assertEquals("feat: extend view selection", commitMessage);
    assertEquals(
        List.of(
            new SelectedEntry("src/App.java", basePath + "/src/App.java", false),
            new SelectedEntry("notes/todo.md", basePath + "/notes/todo.md", false)
        ),
        included
    );
    assertEquals("MODIFICATION", statuses.get(ProjectSelectionTools.normalizeDedupKey(basePath + "/src/App.java", com.intellij.openapi.util.SystemInfo.isWindows)));
    assertEquals("UNVERSIONED", statuses.get(ProjectSelectionTools.normalizeDedupKey(basePath + "/notes/todo.md", com.intellij.openapi.util.SystemInfo.isWindows)));
  }

  /**
   * Verifies {@code JList} and {@code JTable} fallback label extraction and bounding.
   */
  @Test
  void collectListAndTableSelectionLabelsExtractsAndCapsEntries() {
    DefaultListModel<String> listModel = new DefaultListModel<>();
    for (int i = 0; i < ProjectSelectionTools.MAX_NON_FILE_SELECTION_LABELS + 10; i++) {
      listModel.addElement("Item " + i);
    }
    JList<String> list = new JList<>(listModel);
    list.setSelectionInterval(0, listModel.getSize() - 1);

    List<String> listLabels = new ArrayList<>();
    assertTrue(ProjectSelectionTools.collectListSelectionLabels(list, listLabels));
    assertEquals(ProjectSelectionTools.MAX_NON_FILE_SELECTION_LABELS, listLabels.size());
    assertEquals("Item 0", listLabels.getFirst());

    DefaultListModel<String> exactModel = new DefaultListModel<>();
    for (int i = 0; i < ProjectSelectionTools.MAX_NON_FILE_SELECTION_LABELS; i++) {
      exactModel.addElement("Exact " + i);
    }
    JList<String> exactList = new JList<>(exactModel);
    exactList.setSelectionInterval(0, exactModel.getSize() - 1);
    List<String> exactLabels = new ArrayList<>();
    assertFalse(ProjectSelectionTools.collectListSelectionLabels(exactList, exactLabels));
    assertEquals(ProjectSelectionTools.MAX_NON_FILE_SELECTION_LABELS, exactLabels.size());

    JTable table = new JTable(
        new Object[][]{{"Error", "Main.java:12"}, {"Warning", "Util.java:4"}},
        new Object[]{"Severity", "Location"}
    );
    table.setRowSelectionInterval(0, 1);

    List<String> tableLabels = new ArrayList<>();
    assertFalse(ProjectSelectionTools.collectTableSelectionLabels(table, tableLabels));
    assertEquals(List.of("Error | Main.java:12", "Warning | Util.java:4"), tableLabels);

    JTable nullRendererTable = new JTable(
        new Object[][]{{"Row1", "Col2"}},
        new Object[]{"A", "B"}
    ) {
      @Override
      public javax.swing.table.TableCellRenderer getCellRenderer(int row, int column) {
        return null;
      }
    };
    nullRendererTable.setRowSelectionInterval(0, 0);
    List<String> nullRendererLabels = new ArrayList<>();
    assertFalse(ProjectSelectionTools.collectTableSelectionLabels(nullRendererTable, nullRendererLabels));
    assertEquals(List.of("Row1 | Col2"), nullRendererLabels);

    assertEquals(
        ProjectSelectionTools.normalizeDedupKey("C:\\Repo\\App.java", true),
        ProjectSelectionTools.normalizeDedupKey("c:/repo/App.java", true)
    );
    assertNotEquals(
        ProjectSelectionTools.normalizeDedupKey("/Repo/App.java", false),
        ProjectSelectionTools.normalizeDedupKey("/repo/App.java", false)
    );
  }

  /**
   * Verifies pure selection report formatting for auto/all multi-view output, specific views,
   * and unknown views.
   */
  @Test
  void formatSelectionReportsCoverAutoSpecificAndUnknownModes() {
    String header = "project_name: Home\nproject_base_path: /repo\n";
    SelectedEntry pvEntry = new SelectedEntry("src", "/repo/src", true);
    SelectedEntry commitEntry = new SelectedEntry("src/App.java", "/repo/src/App.java", false);

    ViewSelection projectView = new ViewSelection(
        ToolWindowId.PROJECT_VIEW, "Project", false, true, true, List.of(pvEntry), List.of(), List.of(), null
    );
    ViewSelection commitView = new ViewSelection(
        ToolWindowId.COMMIT, "Commit", false, true, true, List.of(), List.of(), false, List.of(commitEntry), "fix: bug",
        Map.of(ProjectSelectionTools.normalizeDedupKey("/repo/src/App.java", com.intellij.openapi.util.SystemInfo.isWindows), "MODIFICATION")
    );

    String multi = ProjectSelectionTools.formatMultiViewReport(
        header, projectView, List.of(commitView), "ChangesListView", List.of(commitEntry),
        Map.of(ProjectSelectionTools.normalizeDedupKey("/repo/src/App.java", com.intellij.openapi.util.SystemInfo.isWindows), "NEW")
    );
    assertTrue(multi.contains("project_view_selected_files: 1"));
    assertTrue(multi.contains("other_views: 1"));
    assertTrue(multi.contains("[view: Commit] (active=false, visible=true)"));
    assertTrue(multi.contains("included_files: 1"));
    assertTrue(multi.contains("- [file] src/App.java [MODIFICATION] (/repo/src/App.java)"));
    assertTrue(multi.contains("--- commit message ---\nfix: bug\n--- end commit message ---"));
    assertTrue(multi.contains("focused_component: ChangesListView"));
    assertTrue(multi.contains("focused_selected_files: 1\n- [file] src/App.java [NEW]"));

    String specific = ProjectSelectionTools.formatSpecificViewReport(header, commitView, false);
    assertTrue(specific.contains("view_id: Commit"));
    assertTrue(specific.contains("included_files: 1"));

    ViewSelection truncatedCommitView = new ViewSelection(
        ToolWindowId.COMMIT, "Commit", false, true, true, List.of(), List.of("Node 1"), true, List.of(), null
    );
    assertTrue(ProjectSelectionTools.formatSpecificViewReport(header, truncatedCommitView, false)
        .contains("selected_nodes_truncated: true"));

    ViewSelection uninitialized = new ViewSelection(
        ToolWindowId.STRUCTURE_VIEW, "Structure", false, false, false, List.of(), List.of(), List.of(), null
    );
    assertTrue(ProjectSelectionTools.formatSpecificViewReport(header, uninitialized, false)
        .contains("View is not initialized yet"));

    String unknown = ProjectSelectionTools.formatUnknownViewReport(header, "Missing", List.of("Commit", "Project"));
    assertTrue(unknown.contains("unknown_view: Missing"));
    assertTrue(unknown.contains("available_views: Commit, Project"));
  }

  /**
   * Verifies view-filter normalization and alias-to-tool-window ID resolution.
   */
  @Test
  void viewRequestNormalizationAndAliasResolutionCoverCommonViews() {
    assertEquals("auto", ProjectSelectionTools.normalizeViewRequest(null));
    assertEquals("auto", ProjectSelectionTools.normalizeViewRequest("  "));
    assertEquals("auto", ProjectSelectionTools.normalizeViewRequest(" AUTO "));
    assertEquals("all", ProjectSelectionTools.normalizeViewRequest("All"));
    assertEquals("Commit", ProjectSelectionTools.normalizeViewRequest(" Commit "));

    assertEquals(
        List.of(ToolWindowId.PROJECT_VIEW, "project"),
        ProjectSelectionTools.resolveViewCandidateIds("project")
    );
    assertEquals(
        List.of("Git", ToolWindowId.VCS, "git"),
        ProjectSelectionTools.resolveViewCandidateIds("git")
    );
    assertEquals(
        List.of(ToolWindowId.COMMIT, ToolWindowId.VCS, "Git", "VcsChanges", "changes"),
        ProjectSelectionTools.resolveViewCandidateIds("changes")
    );
    assertEquals(
        List.of("VcsChanges", ToolWindowId.COMMIT, ToolWindowId.VCS, "Git", "vcschanges"),
        ProjectSelectionTools.resolveViewCandidateIds("vcschanges")
    );
    assertEquals(List.of("Commit"), ProjectSelectionTools.resolveViewCandidateIds("Commit"));
    assertEquals(List.of("CustomToolWindow"), ProjectSelectionTools.resolveViewCandidateIds("CustomToolWindow"));

    assertTrue(ProjectSelectionTools.matchesNameCandidates(List.of("Problems View"), "problemsview", false));
    assertTrue(ProjectSelectionTools.matchesNameCandidates(List.of("Problems View"), "problems", true));
    assertFalse(ProjectSelectionTools.matchesNameCandidates(List.of("Problems View"), "", true));
  }

  /**
   * Verifies empty multi-view selection reports emit mode-appropriate fallback hints.
   */
  @Test
  void emptyMultiViewReportIncludesModeSpecificFallbackHints() {
    String header = "project_name: Home\nproject_base_path: /repo\n";
    ViewSelection emptyProjectView = new ViewSelection(
        ToolWindowId.PROJECT_VIEW, "Project", false, true, true, List.of(), List.of(), List.of(), null
    );

    String autoEmpty = ProjectSelectionTools.formatMultiViewReport(
        header, emptyProjectView, List.of(), null, List.of(), Map.of(), false
    );
    assertTrue(autoEmpty.contains("view=\"all\""));
    assertTrue(autoEmpty.contains("ide_get_open_editors"));

    String allEmpty = ProjectSelectionTools.formatMultiViewReport(
        header, emptyProjectView, List.of(), null, List.of(), Map.of(), true
    );
    assertFalse(allEmpty.contains("Retry with view=\"all\""));
    assertTrue(allEmpty.contains("ide_get_open_editors"));
    assertTrue(allEmpty.contains("git status"));

    String specificEmptyProject = ProjectSelectionTools.formatSpecificViewReport(header, emptyProjectView, true);
    assertTrue(specificEmptyProject.contains("view=\"auto\""));

    ViewSelection emptyGitView = new ViewSelection(
        "Git", "Git", false, true, true, List.of(), List.of(), List.of(), null
    );
    String specificEmptyGit = ProjectSelectionTools.formatSpecificViewReport(header, emptyGitView, false);
    assertTrue(specificEmptyGit.contains("view=\"auto\""));
    assertTrue(specificEmptyGit.contains("view=\"all\""));
  }

  /**
   * Verifies that a focused child {@link JTree} selection takes precedence over a non-empty root context.
   */
  @Test
  @SuppressWarnings({"deprecation", "removal"})
  void focusedTreeSelectionTakesPrecedenceOverRootDataContext() {
    String basePath = projectDir.toString().replace('\\', '/');
    FilePath rootFile = new LocalFilePath(basePath + "/src/RootFallback.java", false);
    FilePath unfocusedFile = new LocalFilePath(basePath + "/src/Unfocused.java", false);
    FilePath focusedFile = new LocalFilePath(basePath + "/src/Focused.java", false);
    Change rootChange = new Change(new StubRevision(rootFile), new StubRevision(rootFile));

    JPanel root = new JPanel();
    JTree unfocusedTree = new JTree();
    JTree focusedTree = new JTree() {
      @Override
      public boolean isFocusOwner() {
        return true;
      }
    };
    root.add(unfocusedTree);
    root.add(focusedTree);

    Map<JComponent, DataContext> contexts = new IdentityHashMap<>();
    contexts.put(root, Map.<String, Object>of(
        VcsDataKeys.FILE_PATHS.getName(), List.of(rootFile),
        VcsDataKeys.SELECTED_CHANGES.getName(), new Change[]{rootChange},
        VcsDataKeys.COMMIT_WORKFLOW_UI.getName(), new StubCommitWorkflowUi(
            List.of(rootChange),
            List.of(),
            new StubCommitMessageUi("draft commit")
        )
    )::get);
    contexts.put(unfocusedTree, Map.<String, Object>of(
        VcsDataKeys.FILE_PATHS.getName(), List.of(unfocusedFile)
    )::get);
    contexts.put(focusedTree, Map.<String, Object>of(
        VcsDataKeys.FILE_PATHS.getName(), List.of(focusedFile)
    )::get);

    List<SelectedEntry> outFiles = new ArrayList<>();
    List<String> outNodeLabels = new ArrayList<>();
    boolean[] truncated = new boolean[1];
    List<SelectedEntry> outIncluded = new ArrayList<>();
    Map<String, String> pathStatuses = new HashMap<>();

    String commitMessage = ProjectSelectionTools.collectSelectionFromRoot(
        root, basePath, outFiles, outNodeLabels, truncated, outIncluded, pathStatuses, 20, contexts::get
    );

    assertEquals(List.of(new SelectedEntry("src/Focused.java", basePath + "/src/Focused.java", false)), outFiles);
    assertEquals("draft commit", commitMessage);
    assertEquals(List.of(new SelectedEntry("src/RootFallback.java", basePath + "/src/RootFallback.java", false)), outIncluded);
    assertEquals(
        "MODIFICATION",
        pathStatuses.get(ProjectSelectionTools.normalizeDedupKey(basePath + "/src/RootFallback.java", com.intellij.openapi.util.SystemInfo.isWindows))
    );
  }
}
