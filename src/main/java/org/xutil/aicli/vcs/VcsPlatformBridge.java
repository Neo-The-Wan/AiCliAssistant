package org.xutil.aicli.vcs;

import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.application.*;
import com.intellij.openapi.diagnostic.*;
import com.intellij.openapi.project.*;
import com.intellij.openapi.vfs.*;
import org.jetbrains.annotations.*;

import javax.swing.*;
import java.awt.*;
import java.util.*;
import java.util.List;

/**
 * Optional bridge to JetBrains Platform VCS APIs (loaded only when {@code com.intellij.modules.vcs}
 * is active in the IDE), avoiding reflective method lookups on public VCS types.
 */
public interface VcsPlatformBridge {

  /**
   * Receiver for file or directory selections extracted from VCS objects.
   */
  @FunctionalInterface
  interface EntrySink {
    /**
     * Records a selected file or directory path.
     *
     * @param absolutePath filesystem or VFS path
     * @param directory    {@code true} if the target is a directory
     */
    void accept(@NotNull String absolutePath, boolean directory);

    /**
     * Records a selected file or directory path along with an optional VCS status label.
     *
     * @param absolutePath filesystem or VFS path
     * @param directory    {@code true} if the target is a directory
     * @param status       optional VCS status such as {@code "MODIFICATION"} or {@code "UNVERSIONED"}
     */
    default void accept(@NotNull String absolutePath, boolean directory, @Nullable String status) {
      accept(absolutePath, directory);
    }

    /**
     * Forwards a non-null, valid {@link VirtualFile} to {@link #acceptVirtualFile(VirtualFile, String)}
     * with a {@code null} status.
     *
     * @param vf candidate virtual file, or {@code null}
     */
    default void acceptVirtualFile(@Nullable VirtualFile vf) {
      acceptVirtualFile(vf, null);
    }

    /**
     * Forwards a non-null, valid {@link VirtualFile} with an optional VCS status label.
     *
     * @param vf     candidate virtual file, or {@code null}
     * @param status optional VCS status label
     */
    default void acceptVirtualFile(@Nullable VirtualFile vf, @Nullable String status) {
      if (vf != null && vf.isValid()) {
        accept(vf.getPath(), vf.isDirectory(), status);
      }
    }
  }

  /**
   * Extracted VCS log or branch-comparison context.
   *
   * @param branchRange   branch comparison range (e.g. {@code "main..feature"}), or {@code null}
   * @param commitRefs    selected shortened commit hashes or revision numbers
   * @param commitSubject subject of the single selected commit (when exactly one commit is selected), or {@code null}
   * @param changeRange   selected change before/after revision range, or {@code null}
   */
  record VcsContextData(
      @Nullable String branchRange,
      @NotNull List<String> commitRefs,
      @Nullable String commitSubject,
      @Nullable String changeRange
  ) {
    /**
     * Empty VCS context constant when no VCS metadata is present.
     */
    public static final VcsContextData EMPTY = new VcsContextData(null, List.of(), null, null);
  }

  /**
   * Returns the active {@link VcsPlatformBridge} service when VCS is available, or a direct
   * fallback instance in headless unit tests where no {@link Application} is running.
   *
   * @return active bridge, or {@code null} when VCS is disabled in the IDE
   */
  static @Nullable VcsPlatformBridge getInstance() {
    Application app = ApplicationManager.getApplication();
    if (app != null) {
      return app.isDisposed() ? null : app.getService(VcsPlatformBridge.class);
    }
    return TestFallbackHolder.INSTANCE;
  }

  /**
   * Extracts selected files/changes from VCS {@link DataContext} keys into {@code sink}.
   *
   * @param ctx  UI data context to inspect
   * @param sink receiver collecting resolved entries
   */
  void collectDataContextEntries(@NotNull DataContext ctx, @NotNull EntrySink sink);

  /**
   * Extracts Commit tool window state (included changes/unversioned files and draft commit message).
   *
   * @param ctx          UI data context to inspect
   * @param includedSink optional receiver for checked/included entries, or {@code null}
   * @return raw commit message text if present and non-blank, otherwise {@code null}
   */
  @Nullable String collectCommitState(@NotNull DataContext ctx, @Nullable EntrySink includedSink);

  /**
   * Collects included entries from a VCS {@code ChangesTree} if {@code tree} is one.
   *
   * @param tree candidate Swing tree component
   * @param sink receiver collecting checked/included entries
   */
  void collectIncludedSetFromTree(@NotNull JTree tree, @NotNull EntrySink sink);

  /**
   * Extracts branch range, commit hashes, subject, and change revision range from {@code ctx}.
   *
   * @param ctx UI data context to inspect
   * @return extracted {@link VcsContextData}
   */
  @NotNull VcsContextData extractVcsContext(@NotNull DataContext ctx);

  /**
   * Reflection-compatibility status for internal JetBrains VCS UI fields.
   *
   * @param changesBrowserPopupGroupAvailable whether {@code ChangesBrowserBase.myPopupMenuGroup}
   *                                          resolved with expected type
   * @param compareBranchesRangeAvailable     whether {@code CompareBranchesDiffPanel} branch/settings
   *                                          fields resolved with expected types
   */
  record ReflectionDiagnostics(
      boolean changesBrowserPopupGroupAvailable,
      boolean compareBranchesRangeAvailable
  ) {
  }

  /**
   * Unified diff payload rendered from IDE VCS changes.
   *
   * @param resolvedSource resolved diff source ({@code "active_diff"}, {@code "selection"},
   *                       {@code "commit"}, {@code "changelist"}, or {@code "working_tree"})
   * @param changelistName resolved changelist name when applicable, or {@code null}
   * @param filesChanged   number of changed files included in {@code unifiedDiff}
   * @param unifiedDiff    rendered unified diff text (empty when no changes matched)
   * @param error          descriptive operational error message, or {@code null} on success
   */
  record VcsDiffOutput(
      @NotNull String resolvedSource,
      @Nullable String changelistName,
      int filesChanged,
      @NotNull String unifiedDiff,
      @Nullable String error
  ) {
    /**
     * Creates an empty diff output for {@code resolvedSource}.
     *
     * @param resolvedSource resolved source label
     * @param changelistName optional changelist name
     * @return empty {@link VcsDiffOutput}
     */
    public static @NotNull VcsDiffOutput empty(@NotNull String resolvedSource, @Nullable String changelistName) {
      return new VcsDiffOutput(resolvedSource, changelistName, 0, "", null);
    }

    /**
     * Creates an error diff output for {@code resolvedSource}.
     *
     * @param resolvedSource resolved source label
     * @param message        error message
     * @return error {@link VcsDiffOutput}
     */
    public static @NotNull VcsDiffOutput error(@NotNull String resolvedSource, @NotNull String message) {
      return new VcsDiffOutput(resolvedSource, null, 0, "", message);
    }
  }

  /**
   * EDT-captured VCS change snapshot that renders unified diffs on a background thread.
   */
  @FunctionalInterface
  interface VcsDiffTask {
    /**
     * Filters captured changes by optional {@code normalizedFileFilter} and builds a unified diff.
     *
     * @param normalizedFileFilter optional normalized project-relative or absolute path prefix filter
     * @return rendered {@link VcsDiffOutput}
     */
    @NotNull VcsDiffOutput buildDiff(@Nullable String normalizedFileFilter);
  }

  /**
   * Captures VCS changes on the EDT for {@code source} ({@code "auto"}, {@code "selection"},
   * {@code "commit"}, {@code "changelist"}, or {@code "working_tree"}) and returns a background-safe
   * {@link VcsDiffTask} to render the unified diff.
   *
   * @param project        target IDE project
   * @param source         normalized diff source mode
   * @param changelistName optional changelist name when targeting a changelist
   * @return captured {@link VcsDiffTask}
   */
  @NotNull VcsDiffTask captureVcsDiffTask(
      @NotNull Project project,
      @NotNull String source,
      @Nullable String changelistName
  );

  /**
   * Variant of {@link #captureVcsDiffTask(Project, String, String)} that accepts an optional
   * {@code normalizedFileFilter} so {@code source="auto"} can skip non-matching higher-priority
   * sources (such as unrelated VCS selections or checked Commit items).
   *
   * @param project              target IDE project
   * @param source               normalized diff source mode
   * @param changelistName       optional changelist name when targeting a changelist
   * @param normalizedFileFilter optional normalized project-relative or absolute path prefix filter
   * @return captured {@link VcsDiffTask}
   */
  default @NotNull VcsDiffTask captureVcsDiffTask(
      @NotNull Project project,
      @NotNull String source,
      @Nullable String changelistName,
      @Nullable String normalizedFileFilter
  ) {
    return captureVcsDiffTask(project, source, changelistName);
  }

  /**
   * Resolves the popup action group of a {@code ChangesBrowserBase} component, if {@code component}
   * is one.
   *
   * @param component candidate Swing component
   * @return backing popup {@link DefaultActionGroup}, or {@code null} if unavailable
   */
  @Nullable DefaultActionGroup resolveChangesBrowserPopupGroup(@NotNull Component component);

  /**
   * Reports whether localized reflective field lookups for internal VCS UI gaps succeeded.
   *
   * @return reflection diagnostics snapshot
   */
  @NotNull ReflectionDiagnostics checkReflectionDiagnostics();

  /**
   * Lazy holder used only when running outside an IDE {@link Application} (e.g., JUnit tests).
   */
  final class TestFallbackHolder {
    private static final Logger LOG = Logger.getInstance(VcsPlatformBridge.class);
    /**
     * Optional test bridge implementation discovered via {@link ServiceLoader}.
     */
    static final @Nullable VcsPlatformBridge INSTANCE = create();

    private TestFallbackHolder() {
    }

    private static @Nullable VcsPlatformBridge create() {
      try {
        return ServiceLoader.load(VcsPlatformBridge.class, VcsPlatformBridge.class.getClassLoader())
            .findFirst()
            .orElse(null);
      } catch (ServiceConfigurationError | LinkageError e) {
        LOG.debug("VCS test bridge unavailable on classpath", e);
        return null;
      }
    }
  }
}
