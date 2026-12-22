package org.xutil.aicli.vcs;

import com.intellij.dvcs.ui.*;
import com.intellij.ide.*;
import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.application.*;
import com.intellij.openapi.diagnostic.*;
import com.intellij.openapi.diff.impl.patch.*;
import com.intellij.openapi.editor.*;
import com.intellij.openapi.project.*;
import com.intellij.openapi.util.*;
import com.intellij.openapi.vcs.*;
import com.intellij.openapi.vcs.changes.*;
import com.intellij.openapi.vcs.changes.ui.*;
import com.intellij.openapi.vcs.history.*;
import com.intellij.openapi.vfs.*;
import com.intellij.openapi.wm.*;
import com.intellij.ui.content.*;
import com.intellij.vcs.commit.*;
import com.intellij.vcs.log.*;
import com.intellij.vcsUtil.*;
import org.jetbrains.annotations.*;
import org.xutil.aicli.service.tools.*;

import javax.swing.*;
import java.awt.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.List;

/**
 * Strongly-typed implementation of {@link VcsPlatformBridge} backed by JetBrains Platform VCS APIs.
 *
 * <p>Localized reflective access for the remaining internal JetBrains UI gaps lives in
 * {@link VcsInternalFieldReflector}.
 */
public final class VcsPlatformBridgeImpl implements VcsPlatformBridge {

  private static final int SHORT_HASH_LENGTH = 8;

  /**
   * Creates the VCS platform bridge instance (used by IntelliJ service registration and {@link java.util.ServiceLoader}).
   */
  public VcsPlatformBridgeImpl() {
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public void collectDataContextEntries(@NotNull DataContext ctx, @NotNull EntrySink sink) {
    forEachSafe(safeGetData(ctx, VcsDataKeys.VIRTUAL_FILES), sink::acceptVirtualFile);
    sink.acceptVirtualFile(safeGetData(ctx, VcsDataKeys.VCS_VIRTUAL_FILE));
    sink.acceptVirtualFile(safeGetData(ctx, VcsDataKeys.CURRENT_UNVERSIONED), "UNVERSIONED");

    forEachSafe(safeGetData(ctx, VcsDataKeys.FILE_PATHS), fp -> emitFilePath(fp, sink));
    emitFilePath(safeGetData(ctx, VcsDataKeys.FILE_PATH), sink);

    Change[] selectedChanges = safeGetData(ctx, VcsDataKeys.SELECTED_CHANGES);
    if (selectedChanges != null && selectedChanges.length > 0) {
      for (Change change : selectedChanges) {
        emitChange(change, sink);
      }
      return;
    }
    Change[] changes = safeGetData(ctx, VcsDataKeys.CHANGES);
    if (changes != null) {
      for (Change change : changes) {
        emitChange(change, sink);
      }
    }
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public @Nullable String collectCommitState(@NotNull DataContext ctx, @Nullable EntrySink includedSink) {
    CommitWorkflowUi workflowUi = safeGetData(ctx, VcsDataKeys.COMMIT_WORKFLOW_UI);
    if (workflowUi != null) {
      if (includedSink != null) {
        for (Change change : workflowUi.getIncludedChanges()) {
          emitChange(change, includedSink);
        }
        for (FilePath fp : workflowUi.getIncludedUnversionedFiles()) {
          emitFilePath(fp, sinkStatus(includedSink, "UNVERSIONED"));
        }
      }
      CommitMessageUi msgUi = workflowUi.getCommitMessageUi();
      if (msgUi != null) {
        String text = msgUi.getText();
        if (text != null && !text.isBlank()) {
          return text;
        }
      }
    }
    Document msgDoc = safeGetData(ctx, VcsDataKeys.COMMIT_MESSAGE_DOCUMENT);
    if (msgDoc != null) {
      String text = msgDoc.getText();
      if (!text.isBlank()) {
        return text;
      }
    }
    return null;
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public void collectIncludedSetFromTree(@NotNull JTree tree, @NotNull EntrySink sink) {
    if (!(tree instanceof ChangesTree changesTree)) {
      return;
    }
    for (Object item : changesTree.getIncludedSet()) {
      switch (item) {
        case VirtualFile vf -> sink.acceptVirtualFile(vf);
        case Change change -> emitChange(change, sink);
        case FilePath fp -> emitFilePath(fp, sink);
        default -> {
        }
      }
    }
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public @NotNull VcsContextData extractVcsContext(@NotNull DataContext ctx) {
    String branchRange = extractBranchRange(ctx);
    List<String> commitRefs = extractCommitRefs(ctx);
    String commitSubject = commitRefs.size() == 1 ? extractFirstCommitSubject(ctx) : null;
    String changeRange = extractChangeRange(ctx);
    return new VcsContextData(branchRange, commitRefs, commitSubject, changeRange);
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public @Nullable DefaultActionGroup resolveChangesBrowserPopupGroup(@NotNull Component component) {
    if (!(component instanceof ChangesBrowserBase browser)) {
      return null;
    }
    return VcsInternalFieldReflector.resolveChangesBrowserPopupGroup(browser);
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public @NotNull ReflectionDiagnostics checkReflectionDiagnostics() {
    return VcsInternalFieldReflector.checkDiagnostics();
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public @NotNull VcsDiffTask captureVcsDiffTask(
      @NotNull Project project,
      @NotNull String source,
      @Nullable String changelistName
  ) {
    return captureVcsDiffTask(project, source, changelistName, null);
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public @NotNull VcsDiffTask captureVcsDiffTask(
      @NotNull Project project,
      @NotNull String source,
      @Nullable String changelistName,
      @Nullable String normalizedFileFilter
  ) {
    ChangeListManager clm = ChangeListManager.getInstance(project);
    ToolWindowManager twm = ToolWindowManager.getInstance(project);
    String basePathStr = project.getBasePath();
    Path basePath = basePathStr != null && !basePathStr.isBlank() ? Path.of(basePathStr) : null;
    boolean hasFilter = normalizedFileFilter != null && !normalizedFileFilter.isBlank();

    if ("changelist".equals(source)) {
      String trimmedName = trimToNull(changelistName);
      LocalChangeList list = trimmedName != null ? clm.findChangeList(trimmedName) : clm.getDefaultChangeList();
      if (list == null) {
        return filter -> VcsDiffOutput.error("changelist", "No changelist matching '" + trimmedName + "'.");
      }
      List<Change> changes = List.copyOf(list.getChanges());
      String resolvedName = list.getName();
      return filter -> renderPatchDiff(project, "changelist", resolvedName, changes, List.of(), filter);
    }

    if ("selection".equals(source) || "auto".equals(source)) {
      CapturedChangesSnapshot selected = collectSelectedVcsChanges(
          project, twm, clm, "selection".equals(source)
      );
      if ("selection".equals(source)
          || (!selected.isEmpty() && (!hasFilter || basePath == null
          || hasMatchingSnapshotEntry(selected, basePath, basePathStr, normalizedFileFilter)))) {
        return filter -> renderPatchDiff(
            project, "selection", null, selected.changes(), selected.unversionedPaths(), filter
        );
      }
    }

    if ("commit".equals(source) || "auto".equals(source)) {
      CapturedChangesSnapshot commitSnapshot = collectCommitChanges(twm, clm, "commit".equals(source));
      if ("commit".equals(source)
          || (!commitSnapshot.isEmpty() && (!hasFilter || basePath == null
          || hasMatchingSnapshotEntry(commitSnapshot, basePath, basePathStr, normalizedFileFilter)))) {
        return filter -> renderPatchDiff(
            project,
            "commit",
            commitSnapshot.changelistName(),
            commitSnapshot.changes(),
            commitSnapshot.unversionedPaths(),
            filter
        );
      }
    }

    List<Change> allChanges = List.copyOf(clm.getAllChanges());
    List<FilePath> unversioned = List.copyOf(clm.getUnversionedFilesPaths());
    return filter -> renderPatchDiff(project, "working_tree", null, allChanges, unversioned, filter);
  }

  private static boolean hasMatchingSnapshotEntry(
      @NotNull CapturedChangesSnapshot snapshot,
      @NotNull Path basePath,
      @Nullable String basePathStr,
      @NotNull String normalizedFileFilter
  ) {
    for (Change change : snapshot.changes()) {
      if (matchesChangeFilter(change, basePath, basePathStr, normalizedFileFilter)) {
        return true;
      }
    }
    for (FilePath fp : snapshot.unversionedPaths()) {
      if (!fp.isDirectory() && matchesPathFilter(fp.getPath(), basePath, basePathStr, normalizedFileFilter)) {
        return true;
      }
    }
    return false;
  }

  private record CapturedChangesSnapshot(
      @NotNull List<Change> changes,
      @NotNull List<FilePath> unversionedPaths,
      @Nullable String changelistName
  ) {
    boolean isEmpty() {
      return changes.isEmpty() && unversionedPaths.isEmpty();
    }
  }

  /**
   * Determines whether an empty selection inside a VCS tool window should fall back to all
   * changes in that view.
   *
   * @param explicitSelectionSource whether the caller explicitly requested {@code source="selection"}
   * @param vcsViewToolWindow       whether the target tool window is a VCS changes view
   * @param toolWindowActive        whether the tool window currently has focus/selection
   * @return {@code true} when falling back to all changes is appropriate
   */
  static boolean shouldUseAllChangesFallback(
      boolean explicitSelectionSource,
      boolean vcsViewToolWindow,
      boolean toolWindowActive
  ) {
    return vcsViewToolWindow && (explicitSelectionSource || toolWindowActive);
  }

  /**
   * Determines whether the Commit tool window fallback should read the active default changelist
   * because the Commit workflow UI has not been initialized yet.
   *
   * @param commitUiInitialized   whether the Commit workflow UI is initialized
   * @param fallbackToDefaultList whether the caller allows falling back to the default changelist
   * @return {@code true} when the active default changelist should be inspected instead
   */
  static boolean shouldFallbackCommitToDefaultList(boolean commitUiInitialized, boolean fallbackToDefaultList) {
    return fallbackToDefaultList && !commitUiInitialized;
  }

  private static @NotNull CapturedChangesSnapshot collectSelectedVcsChanges(
      @NotNull Project project,
      @NotNull ToolWindowManager twm,
      @NotNull ChangeListManager clm,
      boolean explicitSelectionSource
  ) {
    Set<Change> selectedChanges = new LinkedHashSet<>();
    Set<FilePath> selectedUnversioned = new LinkedHashSet<>();
    Component focused = WindowManager.getInstance().getFocusedComponent(project);
    if (focused != null && !ProjectSelectionTools.isTextEditorComponent(focused)) {
      collectChangesFromDataContext(
          DataManager.getInstance().getDataContext(focused), clm, selectedChanges, selectedUnversioned, false
      );
      if (!selectedChanges.isEmpty() || !selectedUnversioned.isEmpty()) {
        return new CapturedChangesSnapshot(List.copyOf(selectedChanges), List.copyOf(selectedUnversioned), null);
      }
    }
    for (String viewId : List.of("VcsChanges", "Git", ToolWindowId.VCS, ToolWindowId.COMMIT)) {
      ToolWindow tw = twm.getToolWindow(viewId);
      if (tw == null || (!tw.isVisible() && !tw.isActive())) {
        continue;
      }
      ContentManager cm = tw.getContentManagerIfCreated();
      Content content = cm != null ? cm.getSelectedContent() : null;
      JComponent root = content != null ? content.getComponent() : null;
      if (root == null) {
        root = tw.getComponent();
      }
      if (root == null) {
        continue;
      }
      boolean vcsViewToolWindow = "VcsChanges".equals(viewId) || "Git".equals(viewId) || ToolWindowId.VCS.equals(viewId);
      boolean allowAllChangesFallback = shouldUseAllChangesFallback(
          explicitSelectionSource, vcsViewToolWindow, tw.isActive()
      );
      collectChangesFromComponentTree(root, clm, selectedChanges, selectedUnversioned, allowAllChangesFallback);
      if (!selectedChanges.isEmpty() || !selectedUnversioned.isEmpty()) {
        return new CapturedChangesSnapshot(List.copyOf(selectedChanges), List.copyOf(selectedUnversioned), null);
      }
    }
    return new CapturedChangesSnapshot(List.of(), List.of(), null);
  }

  private static void collectChangesFromComponentTree(
      @NotNull JComponent root,
      @NotNull ChangeListManager clm,
      @NotNull Set<Change> outChanges,
      @NotNull Set<FilePath> outUnversioned,
      boolean allowAllChangesFallback
  ) {
    collectChangesFromDataContext(
        DataManager.getInstance().getDataContext(root), clm, outChanges, outUnversioned, false
    );
    if (!outChanges.isEmpty() || !outUnversioned.isEmpty()) {
      return;
    }
    List<JTree> trees = new ArrayList<>();
    collectTrees(root, trees);
    trees.sort(Comparator.comparing((JTree t) -> !t.isFocusOwner()));
    for (JTree tree : trees) {
      collectChangesFromDataContext(
          DataManager.getInstance().getDataContext(tree), clm, outChanges, outUnversioned, allowAllChangesFallback
      );
      if (!outChanges.isEmpty() || !outUnversioned.isEmpty()) {
        return;
      }
    }
    if (allowAllChangesFallback) {
      collectChangesFromDataContext(
          DataManager.getInstance().getDataContext(root), clm, outChanges, outUnversioned, true
      );
    }
  }

  private static void collectChangesFromDataContext(
      @NotNull DataContext ctx,
      @NotNull ChangeListManager clm,
      @NotNull Set<Change> outChanges,
      @NotNull Set<FilePath> outUnversioned,
      boolean allowChangesArrayFallback
  ) {
    Change[] selectedChanges = safeGetData(ctx, VcsDataKeys.SELECTED_CHANGES);
    if (selectedChanges != null && selectedChanges.length > 0) {
      for (Change c : selectedChanges) {
        if (c != null) {
          outChanges.add(c);
        }
      }
      return;
    }
    if (allowChangesArrayFallback) {
      Change[] changes = safeGetData(ctx, VcsDataKeys.CHANGES);
      if (changes != null && changes.length > 0) {
        for (Change c : changes) {
          if (c != null) {
            outChanges.add(c);
          }
        }
        return;
      }
    }
    VirtualFile unversionedVf = safeGetData(ctx, VcsDataKeys.CURRENT_UNVERSIONED);
    if (unversionedVf != null && unversionedVf.isValid() && !unversionedVf.isDirectory()) {
      outUnversioned.add(VcsUtil.getFilePath(unversionedVf));
    }
    VirtualFile[] vfs = safeGetData(ctx, CommonDataKeys.VIRTUAL_FILE_ARRAY);
    if (vfs != null && vfs.length > 0) {
      addVirtualFilesToSelection(vfs, clm, outChanges, outUnversioned);
    } else {
      VirtualFile singleVf = safeGetData(ctx, CommonDataKeys.VIRTUAL_FILE);
      if (singleVf != null) {
        addVirtualFilesToSelection(new VirtualFile[]{singleVf}, clm, outChanges, outUnversioned);
      }
    }
  }

  private static void addVirtualFilesToSelection(
      @NotNull VirtualFile[] vfs,
      @NotNull ChangeListManager clm,
      @NotNull Set<Change> outChanges,
      @NotNull Set<FilePath> outUnversioned
  ) {
    for (VirtualFile vf : vfs) {
      if (vf != null && vf.isValid()) {
        if (vf.isDirectory()) {
          outChanges.addAll(clm.getChangesIn(vf));
        } else {
          addChangeForFile(clm, vf, outChanges, outUnversioned);
        }
      }
    }
  }

  private static @NotNull CapturedChangesSnapshot collectCommitChanges(
      @NotNull ToolWindowManager twm,
      @NotNull ChangeListManager clm,
      boolean fallbackToDefaultList
  ) {
    boolean commitUiInitialized = false;
    ToolWindow commitTw = twm.getToolWindow(ToolWindowId.COMMIT);
    if (commitTw != null) {
      ContentManager cm = commitTw.getContentManagerIfCreated();
      Content content = cm != null ? cm.getSelectedContent() : null;
      JComponent root = content != null ? content.getComponent() : null;
      if (root == null && (commitTw.isVisible() || commitTw.isActive())) {
        root = commitTw.getComponent();
      }
      if (root != null) {
        Set<Change> included = new LinkedHashSet<>();
        Set<FilePath> unversioned = new LinkedHashSet<>();
        if (collectIncludedFromCommitTree(DataManager.getInstance().getDataContext(root), clm, included, unversioned)) {
          commitUiInitialized = true;
        }
        List<JTree> trees = new ArrayList<>();
        collectTrees(root, trees);
        for (JTree tree : trees) {
          if (collectIncludedFromCommitTree(DataManager.getInstance().getDataContext(tree), clm, included, unversioned)) {
            commitUiInitialized = true;
          }
          if (tree instanceof ChangesTree changesTree) {
            commitUiInitialized = true;
            Set<FilePath> unversionedPaths = null;
            for (Object item : changesTree.getIncludedSet()) {
              switch (item) {
                case Change c -> included.add(c);
                case VirtualFile vf -> addChangeForFile(clm, vf, included, unversioned);
                case FilePath fp -> {
                  Change c = clm.getChange(fp);
                  if (c != null) {
                    included.add(c);
                  } else {
                    VirtualFile vf = fp.getVirtualFile();
                    if (vf != null && clm.isUnversioned(vf)) {
                      unversioned.add(fp);
                    } else {
                      if (unversionedPaths == null) {
                        unversionedPaths = new HashSet<>(clm.getUnversionedFilesPaths());
                      }
                      if (unversionedPaths.contains(fp)) {
                        unversioned.add(fp);
                      }
                    }
                  }
                }
                default -> {
                }
              }
            }
          }
        }
        if (!included.isEmpty() || !unversioned.isEmpty()) {
          return new CapturedChangesSnapshot(List.copyOf(included), List.copyOf(unversioned), null);
        }
      }
    }
    if (!shouldFallbackCommitToDefaultList(commitUiInitialized, fallbackToDefaultList)) {
      return new CapturedChangesSnapshot(List.of(), List.of(), null);
    }
    LocalChangeList defaultList = clm.getDefaultChangeList();
    return new CapturedChangesSnapshot(List.copyOf(defaultList.getChanges()), List.of(), defaultList.getName());
  }

  private static boolean collectIncludedFromCommitTree(
      @NotNull DataContext ctx,
      @NotNull ChangeListManager clm,
      @NotNull Set<Change> included,
      @NotNull Set<FilePath> unversioned
  ) {
    CommitWorkflowUi workflowUi = safeGetData(ctx, VcsDataKeys.COMMIT_WORKFLOW_UI);
    if (workflowUi != null) {
      included.addAll(workflowUi.getIncludedChanges());
      for (FilePath fp : workflowUi.getIncludedUnversionedFiles()) {
        Change c = clm.getChange(fp);
        if (c != null) {
          included.add(c);
        } else {
          unversioned.add(fp);
        }
      }
      return true;
    }
    return false;
  }

  private static void addChangeForFile(
      @NotNull ChangeListManager clm,
      @NotNull VirtualFile vf,
      @NotNull Set<Change> changes,
      @NotNull Set<FilePath> unversioned
  ) {
    if (!vf.isValid()) {
      return;
    }
    Change c = clm.getChange(vf);
    if (c != null) {
      changes.add(c);
    } else if (clm.isUnversioned(vf)) {
      unversioned.add(VcsUtil.getFilePath(vf));
    }
  }

  private static void collectTrees(@NotNull Component component, @NotNull List<JTree> out) {
    if (component instanceof JTree tree) {
      out.add(tree);
    }
    if (component instanceof Container container) {
      for (Component child : container.getComponents()) {
        collectTrees(child, out);
      }
    }
  }

  private static @NotNull VcsDiffOutput renderPatchDiff(
      @NotNull Project project,
      @NotNull String resolvedSource,
      @Nullable String changelistName,
      @NotNull List<Change> changes,
      @NotNull List<FilePath> unversionedPaths,
      @Nullable String normalizedFileFilter
  ) {
    if (project.isDisposed()) {
      return VcsDiffOutput.error(resolvedSource, "Project is closed.");
    }
    String basePathStr = project.getBasePath();
    if (basePathStr == null || basePathStr.isBlank()) {
      return VcsDiffOutput.error(resolvedSource, "Project has no base path.");
    }
    Path basePath = Path.of(basePathStr);

    List<Change> targetChanges = new ArrayList<>();
    for (Change change : changes) {
      if (matchesChangeFilter(change, basePath, basePathStr, normalizedFileFilter)) {
        targetChanges.add(change);
      }
    }
    // Include unversioned files when explicitly requested (commit/selection checked or selected, or explicit filter).
    boolean includeUnversioned = "commit".equals(resolvedSource)
        || "selection".equals(resolvedSource)
        || (normalizedFileFilter != null && !normalizedFileFilter.isBlank());
    if (includeUnversioned) {
      for (FilePath fp : unversionedPaths) {
        if (!fp.isDirectory() && matchesPathFilter(fp.getPath(), basePath, basePathStr, normalizedFileFilter)) {
          targetChanges.add(new Change(null, CurrentContentRevision.create(fp)));
        }
      }
    }

    if (targetChanges.isEmpty()) {
      return VcsDiffOutput.empty(resolvedSource, changelistName);
    }

    try {
      List<FilePatch> patches = IdeaTextPatchBuilder.buildPatch(project, targetChanges, basePath, false);
      if (patches.isEmpty()) {
        return VcsDiffOutput.empty(resolvedSource, changelistName);
      }
      StringWriter writer = new StringWriter();
      UnifiedDiffWriter.write(project, patches, writer, "\n", null);
      return new VcsDiffOutput(resolvedSource, changelistName, patches.size(), writer.toString(), null);
    } catch (VcsException | IOException e) {
      String msg = e.getMessage() != null && !e.getMessage().isBlank()
          ? e.getMessage()
          : e.getClass().getSimpleName();
      return VcsDiffOutput.error(resolvedSource, "Failed to build VCS diff: " + msg);
    }
  }

  private static boolean matchesChangeFilter(
      @NotNull Change change,
      @NotNull Path baseDir,
      @Nullable String basePath,
      @Nullable String normalizedFilter
  ) {
    if (normalizedFilter == null || normalizedFilter.isBlank()) {
      return true;
    }
    ContentRevision after = change.getAfterRevision();
    ContentRevision before = change.getBeforeRevision();
    return (after != null && matchesPathFilter(after.getFile().getPath(), baseDir, basePath, normalizedFilter))
        || (before != null && matchesPathFilter(before.getFile().getPath(), baseDir, basePath, normalizedFilter));
  }

  /**
   * Tests whether {@code candidatePath} falls within {@code normalizedFilter}, comparing both
   * normalized lexical paths and resolved canonical ancestor paths (requiring the canonical
   * filter path to remain within {@code baseDir}).
   *
   * @param candidatePath    candidate file path
   * @param baseDir          project root {@link Path}
   * @param basePath         project base directory string, or {@code null}
   * @param normalizedFilter normalized filter path, or {@code null}
   * @return {@code true} when no filter is given or {@code candidatePath} matches
   */
  static boolean matchesPathFilter(
      @NotNull String candidatePath,
      @NotNull Path baseDir,
      @Nullable String basePath,
      @Nullable String normalizedFilter
  ) {
    if (normalizedFilter == null || normalizedFilter.isBlank()) {
      return true;
    }
    boolean caseInsensitive = !SystemInfo.isFileSystemCaseSensitive;
    String displayCandidate = ProjectToolSupport.toDisplayPath(basePath, candidatePath);
    String normCandidate = ProjectToolSupport.normalizePathForMatch(displayCandidate, caseInsensitive);
    String normAbsCandidate = ProjectToolSupport.normalizePathForMatch(candidatePath, caseInsensitive);
    String normFilter = ProjectToolSupport.normalizePathForMatch(normalizedFilter, caseInsensitive);
    if (ProjectToolSupport.isNormalizedPathWithinBase(normFilter, normCandidate)
        || ProjectToolSupport.isNormalizedPathWithinBase(normFilter, normAbsCandidate)) {
      return true;
    }
    String realCandidate = resolveRealPathForMatch(baseDir, candidatePath, caseInsensitive);
    String realFilter = resolveRealPathForMatch(baseDir, normalizedFilter, caseInsensitive);
    String realBase = resolveRealPathForMatch(baseDir, baseDir.toString(), caseInsensitive);
    if (realCandidate == null || realFilter == null || realBase == null) {
      return false;
    }
    if (!ProjectToolSupport.isNormalizedPathWithinBase(realBase, realFilter)) {
      return false;
    }
    return ProjectToolSupport.isNormalizedPathWithinBase(realFilter, realCandidate);
  }

  /**
   * Resolves the canonical filesystem path for {@code rawPath} relative to {@code baseDir},
   * preserving non-existent trailing path segments for deleted/uncreated files.
   *
   * @param baseDir         base directory for resolving relative paths
   * @param rawPath         relative or absolute path string
   * @param caseInsensitive whether to lowercase the returned normalized path
   * @return normalized canonical path string, or {@code null} if resolution fails
   */
  static @Nullable String resolveRealPathForMatch(
      @NotNull Path baseDir,
      @NotNull String rawPath,
      boolean caseInsensitive
  ) {
    try {
      Path p = Path.of(rawPath);
      Path cur = (p.isAbsolute() ? p : baseDir.resolve(p)).toAbsolutePath().normalize();
      Deque<Path> missingSegments = new ArrayDeque<>();
      while (cur != null && !Files.exists(cur)) {
        Path name = cur.getFileName();
        if (name != null) {
          missingSegments.addFirst(name);
        }
        cur = cur.getParent();
      }
      if (cur == null) {
        return null;
      }
      Path resolved = cur.toRealPath();
      for (Path segment : missingSegments) {
        resolved = resolved.resolve(segment);
      }
      return ProjectToolSupport.normalizePathForMatch(resolved.toString(), caseInsensitive);
    } catch (Exception ignored) {
      return null;
    }
  }

  private static void emitChange(@Nullable Change change, @NotNull EntrySink sink) {
    if (change == null) {
      return;
    }
    String status = change.getType().name();
    EntrySink statusSink = sinkStatus(sink, status);
    Application app = ApplicationManager.getApplication();
    if (app != null && !app.isDisposed()) {
      VirtualFile vf = change.getVirtualFile();
      if (vf != null && vf.isValid()) {
        statusSink.acceptVirtualFile(vf);
        return;
      }
    }
    ContentRevision rev = change.getAfterRevision();
    if (rev == null) {
      rev = change.getBeforeRevision();
    }
    if (rev != null) {
      emitFilePath(rev.getFile(), statusSink);
    }
  }

  private static @NotNull EntrySink sinkStatus(@NotNull EntrySink delegate, @Nullable String status) {
    if (status == null || status.isBlank()) {
      return delegate;
    }
    return new EntrySink() {
      @Override
      public void accept(@NotNull String absolutePath, boolean directory) {
        delegate.accept(absolutePath, directory, status);
      }

      @Override
      public void accept(@NotNull String absolutePath, boolean directory, @Nullable String explicitStatus) {
        delegate.accept(absolutePath, directory, explicitStatus != null ? explicitStatus : status);
      }

      @Override
      public void acceptVirtualFile(@Nullable VirtualFile vf) {
        delegate.acceptVirtualFile(vf, status);
      }
    };
  }

  private static void emitFilePath(@Nullable FilePath filePath, @NotNull EntrySink sink) {
    if (filePath == null) {
      return;
    }
    Application app = ApplicationManager.getApplication();
    if (app != null && !app.isDisposed()) {
      VirtualFile vf = filePath.getVirtualFile();
      if (vf != null && vf.isValid()) {
        sink.acceptVirtualFile(vf);
        return;
      }
    }
    String path = filePath.getPath();
    if (!path.isBlank()) {
      sink.accept(path, filePath.isDirectory());
    }
  }

  private static @Nullable String extractBranchRange(@NotNull DataContext ctx) {
    VcsLogUi logUi = safeGetData(ctx, VcsLogDataKeys.VCS_LOG_UI);
    if (logUi != null) {
      VcsLogFilterUi filterUi = logUi.getFilterUi();
      VcsLogFilterCollection filters = filterUi != null ? filterUi.getFilters() : null;
      VcsLogRangeFilter rangeFilter = filters != null
          ? filters.get(VcsLogFilterCollection.RANGE_FILTER)
          : null;
      if (rangeFilter != null) {
        List<String> ranges = new ArrayList<>();
        for (String part : rangeFilter.getTextPresentation()) {
          String text = trimToNull(part);
          if (text != null) {
            ranges.add(text);
          }
        }
        if (ranges.size() == 1) {
          return ranges.getFirst();
        }
      }
    }
    CompareBranchesDiffPanel panel = safeGetData(ctx, CompareBranchesDiffPanel.DATA_KEY);
    return panel != null ? VcsInternalFieldReflector.extractComparePanelRange(panel) : null;
  }

  private static @NotNull List<String> extractCommitRefs(@NotNull DataContext ctx) {
    Set<String> refs = new LinkedHashSet<>();
    VcsRevisionNumber[] revNums = safeGetData(ctx, VcsDataKeys.VCS_REVISION_NUMBERS);
    if (revNums != null) {
      for (VcsRevisionNumber rev : revNums) {
        addRevisionNumber(rev, refs);
      }
    }
    if (refs.isEmpty()) {
      addRevisionNumber(safeGetData(ctx, VcsDataKeys.VCS_REVISION_NUMBER), refs);
    }
    return List.copyOf(refs);
  }

  private static void addRevisionNumber(@Nullable VcsRevisionNumber revNum, @NotNull Set<String> out) {
    String formatted = formatRevisionNumber(revNum);
    if (formatted != null) {
      out.add(formatted);
    }
  }

  private static @Nullable String formatRevisionNumber(@Nullable VcsRevisionNumber revNum) {
    if (revNum == null) {
      return null;
    }
    String text = trimToNull(revNum.asString());
    return text != null ? shortenHexHash(text) : null;
  }

  private static @Nullable String extractFirstCommitSubject(@NotNull DataContext ctx) {
    String[] subjects = safeGetData(ctx, VcsDataKeys.VCS_COMMIT_SUBJECTS);
    if (subjects == null) {
      return null;
    }
    for (String subject : subjects) {
      String trimmed = trimToNull(subject);
      if (trimmed != null) {
        return trimmed;
      }
    }
    return null;
  }

  private static @Nullable String extractChangeRange(@NotNull DataContext ctx) {
    Change[] changes = safeGetData(ctx, VcsDataKeys.SELECTED_CHANGES);
    if (changes == null || changes.length == 0) {
      changes = safeGetData(ctx, VcsDataKeys.CHANGES);
    }
    if (changes == null || changes.length == 0) {
      return null;
    }
    Set<String> ranges = new LinkedHashSet<>();
    for (Change change : changes) {
      if (change == null) {
        continue;
      }
      String range = formatChangeRevisionRange(change.getBeforeRevision(), change.getAfterRevision());
      if (range != null) {
        ranges.add(range);
      }
    }
    return ranges.size() == 1 ? ranges.iterator().next() : null;
  }

  /**
   * Formats a revision or revision range ({@code before..after}, or {@code after} alone) for two
   * content revisions.
   *
   * @param beforeRev before revision, or {@code null}
   * @param afterRev  after revision, or {@code null}
   * @return formatted revision label or range, or {@code null} when {@code afterRev} has no identifier
   */
  static @Nullable String formatChangeRevisionRange(
      @Nullable ContentRevision beforeRev,
      @Nullable ContentRevision afterRev
  ) {
    String before = formatContentRevision(beforeRev);
    String after = formatContentRevision(afterRev);
    if (before != null && after != null && !before.equals(after)) {
      return before + ".." + after;
    }
    return after;
  }

  private static @Nullable String formatContentRevision(@Nullable ContentRevision revision) {
    return revision != null ? formatRevisionNumber(revision.getRevisionNumber()) : null;
  }

  private static <T> void forEachSafe(@Nullable Iterable<T> items, @NotNull java.util.function.Consumer<T> consumer) {
    if (items == null) {
      return;
    }
    try {
      for (T item : items) {
        consumer.accept(item);
      }
    } catch (RuntimeException e) {
      if (e instanceof ControlFlowException) {
        throw e;
      }
    }
  }

  private static <T> @Nullable T safeGetData(@NotNull DataContext ctx, @NotNull DataKey<T> key) {
    try {
      return key.getData(ctx);
    } catch (RuntimeException e) {
      if (e instanceof ControlFlowException) {
        throw e;
      }
      return null;
    }
  }

  private static @NotNull String shortenHexHash(@NotNull String ref) {
    if (ref.length() > 12 && isHexString(ref)) {
      return ref.substring(0, SHORT_HASH_LENGTH);
    }
    return ref;
  }

  private static boolean isHexString(@NotNull String value) {
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
      if (!hex) {
        return false;
      }
    }
    return !value.isEmpty();
  }

  /**
   * Trims {@code value} and converts blank strings to {@code null}.
   *
   * @param value input string, or {@code null}
   * @return trimmed non-empty string, or {@code null}
   */
  static @Nullable String trimToNull(@Nullable String value) {
    if (value == null) {
      return null;
    }
    String trimmed = value.trim();
    return trimmed.isEmpty() ? null : trimmed;
  }
}
