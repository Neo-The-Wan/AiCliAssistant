package org.xutil.aicli.service.tools;

import com.intellij.openapi.application.*;
import com.intellij.openapi.diagnostic.*;
import com.intellij.openapi.editor.*;
import com.intellij.openapi.fileEditor.*;
import com.intellij.openapi.project.*;
import com.intellij.openapi.util.*;
import com.intellij.openapi.vfs.*;
import com.intellij.openapi.vfs.newvfs.*;
import com.intellij.openapi.wm.*;
import org.jetbrains.annotations.*;

import java.awt.*;
import java.nio.file.*;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.*;

/**
 * Shared project resolution, EDT marshaling, read-action, path normalization, and parameter
 * clamping utilities for IDE MCP tools.
 */
public final class ProjectToolSupport {

  /**
   * Result of resolving a requested file path to a non-directory VFS {@link VirtualFile}.
   */
  sealed interface FileLookup {
    /**
     * File resolved successfully.
     *
     * @param file resolved virtual file
     */
    record Found(@NotNull VirtualFile file) implements FileLookup {
    }

    /**
     * File lookup failed with a user-facing error message.
     *
     * @param message descriptive error text
     */
    record Error(@NotNull String message) implements FileLookup {
    }
  }

  private sealed interface ProjectLookup {
    record Found(@NotNull Project project) implements ProjectLookup {
    }

    record Missing(@NotNull String message) implements ProjectLookup {
    }
  }

  /**
   * Outcome of matching a requested project path or name against open project candidates.
   *
   * @param <T> candidate type
   */
  sealed interface ProjectMatchResult<T> {
    /**
     * Unambiguous single candidate match.
     *
     * @param value matched candidate
     * @param <T>   candidate type
     */
    record Matched<T>(@NotNull T value) implements ProjectMatchResult<T> {
    }

    /**
     * Multiple candidates matched the selector.
     *
     * @param matches matching candidates
     * @param <T>     candidate type
     */
    record Ambiguous<T>(@NotNull List<T> matches) implements ProjectMatchResult<T> {
    }

    /**
     * No candidate matched the selector.
     *
     * @param <T> candidate type
     */
    record NotFound<T>() implements ProjectMatchResult<T> {
    }
  }

  private ProjectToolSupport() {
  }

  /**
   * Executes {@code block} inside an IntelliJ platform read action.
   *
   * @param block computation requiring read access
   * @param <T>   return type
   * @return value returned by {@code block}
   */
  static <T> T read(@NotNull Computable<T> block) {
    return ApplicationManager.getApplication().runReadAction(block);
  }

  /**
   * Resolves the target open project and runs {@code block} on the EDT, returning a formatted error
   * string if no matching project is open.
   *
   * @param modalityState        EDT modality state under which {@code block} can run
   * @param timeoutMs            maximum wait time in milliseconds when called from a background thread
   * @param requestedProjectPath optional project path or name filter
   * @param block                callback receiving the resolved {@link Project}
   * @return formatted tool result or missing-project message
   */
  static @NotNull String onProjectEdt(
      @NotNull ModalityState modalityState,
      long timeoutMs,
      @Nullable String requestedProjectPath,
      @NotNull Function<Project, String> block
  ) {
    return onProjectEdt(modalityState, timeoutMs, requestedProjectPath, List.of(), block, Function.identity());
  }

  /**
   * Resolves the target open project (using {@code fallbackHintPaths} to match by path when
   * {@code requestedProjectPath} is omitted) and runs {@code block} on the EDT, returning a
   * formatted error string if no matching project is open.
   *
   * @param modalityState        EDT modality state under which {@code block} can run
   * @param timeoutMs            maximum wait time in milliseconds when called from a background thread
   * @param requestedProjectPath optional project path or name filter
   * @param fallbackHintPaths    optional file/directory paths used to infer the target project when {@code requestedProjectPath} is blank
   * @param block                callback receiving the resolved {@link Project}
   * @return formatted tool result or missing-project message
   */
  static @NotNull String onProjectEdt(
      @NotNull ModalityState modalityState,
      long timeoutMs,
      @Nullable String requestedProjectPath,
      @NotNull List<String> fallbackHintPaths,
      @NotNull Function<Project, String> block
  ) {
    return onProjectEdt(modalityState, timeoutMs, requestedProjectPath, fallbackHintPaths, block, Function.identity());
  }

  /**
   * Resolves the target open project and runs {@code block} on the EDT, delegating missing or
   * disposed projects to {@code onMissing}.
   *
   * @param modalityState        EDT modality state under which {@code block} can run
   * @param timeoutMs            maximum wait time in milliseconds when called from a background thread
   * @param requestedProjectPath optional project path or name filter
   * @param block                callback receiving the resolved {@link Project}
   * @param onMissing            fallback producing a value when no matching open project exists
   * @param <T>                  result type
   * @return result produced by {@code block} or {@code onMissing}
   */
  static <T> T onProjectEdt(
      @NotNull ModalityState modalityState,
      long timeoutMs,
      @Nullable String requestedProjectPath,
      @NotNull Function<Project, T> block,
      @NotNull Function<String, T> onMissing
  ) {
    return onProjectEdt(modalityState, timeoutMs, requestedProjectPath, List.of(), block, onMissing);
  }

  /**
   * Resolves the target open project (using {@code fallbackHintPaths} to match by path when
   * {@code requestedProjectPath} is omitted) and runs {@code block} on the EDT, delegating missing
   * or disposed projects to {@code onMissing}.
   *
   * @param modalityState        EDT modality state under which {@code block} can run
   * @param timeoutMs            maximum wait time in milliseconds when called from a background thread
   * @param requestedProjectPath optional project path or name filter
   * @param fallbackHintPaths    optional file/directory paths used to infer the target project when {@code requestedProjectPath} is blank
   * @param block                callback receiving the resolved {@link Project}
   * @param onMissing            fallback producing a value when no matching open project exists
   * @param <T>                  result type
   * @return result produced by {@code block} or {@code onMissing}
   */
  static <T> T onProjectEdt(
      @NotNull ModalityState modalityState,
      long timeoutMs,
      @Nullable String requestedProjectPath,
      @NotNull List<String> fallbackHintPaths,
      @NotNull Function<Project, T> block,
      @NotNull Function<String, T> onMissing
  ) {
    return runEdtTask(modalityState, timeoutMs, () -> switch (resolveOpenProject(requestedProjectPath, fallbackHintPaths)) {
      case ProjectLookup.Missing(String msg) -> onMissing.apply(msg);
      case ProjectLookup.Found(Project project) -> project.isDisposed()
          ? onMissing.apply("Project is closed.")
          : block.apply(project);
    });
  }

  /**
   * Runs {@code block} on the EDT for an already-resolved {@link Project}, avoiding re-resolving
   * active-window fallback across multi-step operations.
   *
   * @param modalityState EDT modality state under which {@code block} can run
   * @param timeoutMs     maximum wait time in milliseconds when called from a background thread
   * @param targetProject previously resolved project instance
   * @param block         callback receiving {@code targetProject}
   * @return formatted tool result or closed-project message
   */
  static @NotNull String onResolvedProjectEdt(
      @NotNull ModalityState modalityState,
      long timeoutMs,
      @NotNull Project targetProject,
      @NotNull Function<Project, String> block
  ) {
    return runEdtTask(modalityState, timeoutMs, () -> targetProject.isDisposed()
        ? "Project is closed."
        : block.apply(targetProject));
  }

  private static <T> T runEdtTask(
      @NotNull ModalityState modalityState,
      long timeoutMs,
      @NotNull Supplier<T> task
  ) {
    Application app = ApplicationManager.getApplication();
    if (app == null || app.isDisposed()) {
      throw new IllegalStateException("IDE application is not available.");
    }
    if (app.isDispatchThread()) {
      return task.get();
    }
    CompletableFuture<T> future = new CompletableFuture<>();
    app.invokeLater(() -> {
      if (future.isCancelled()) {
        return;
      }
      try {
        future.complete(task.get());
      } catch (Throwable t) {
        future.completeExceptionally(t);
      }
    }, modalityState);
    return awaitFuture(
        future,
        timeoutMs,
        "Timed out waiting for the IDE UI thread (a modal dialog may be open).",
        "Interrupted while waiting for the IDE UI thread."
    );
  }

  /**
   * Awaits {@code future} up to {@code timeoutMs}, unwrapping {@link RuntimeException} and
   * {@link Error} causes and translating timeouts or interruptions into {@link IllegalStateException}.
   *
   * @param future             future to await
   * @param timeoutMs          timeout in milliseconds
   * @param timeoutMessage     exception message used on timeout
   * @param interruptedMessage exception message used on thread interruption
   * @param <T>                future result type
   * @return completed future value
   */
  static <T> T awaitFuture(
      @NotNull CompletableFuture<T> future,
      long timeoutMs,
      @NotNull String timeoutMessage,
      @NotNull String interruptedMessage
  ) {
    return awaitFuture(future, timeoutMs, timeoutMessage, interruptedMessage, "Project is closed.");
  }

  /**
   * Awaits {@code future} up to {@code timeoutMs}, unwrapping {@link RuntimeException} and
   * {@link Error} causes and translating timeouts, interruptions, or cancellations into
   * {@link IllegalStateException}.
   *
   * @param future             future to await
   * @param timeoutMs          timeout in milliseconds
   * @param timeoutMessage     exception message used on timeout
   * @param interruptedMessage exception message used on thread interruption
   * @param cancelledMessage   exception message used on cancellation
   * @param <T>                future result type
   * @return completed future value
   */
  static <T> T awaitFuture(
      @NotNull CompletableFuture<T> future,
      long timeoutMs,
      @NotNull String timeoutMessage,
      @NotNull String interruptedMessage,
      @NotNull String cancelledMessage
  ) {
    try {
      return future.get(timeoutMs, TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      future.cancel(false);
      throw new IllegalStateException(timeoutMessage);
    } catch (InterruptedException e) {
      future.cancel(false);
      Thread.currentThread().interrupt();
      throw new IllegalStateException(interruptedMessage);
    } catch (CancellationException e) {
      if (e instanceof ControlFlowException) {
        throw e;
      }
      if (e.getCause() instanceof ControlFlowException && e.getCause() instanceof RuntimeException re) {
        throw re;
      }
      throw new IllegalStateException(cancelledMessage);
    } catch (ExecutionException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException re) throw re;
      if (cause instanceof Error err) throw err;
      throw new IllegalStateException(cause);
    }
  }

  /**
   * Lightweight descriptor of an open IDE project for reporting {@code other_open_projects}.
   *
   * @param name     project display name
   * @param basePath project root directory path, or {@code null}
   */
  record OpenProjectSummary(@NotNull String name, @Nullable String basePath) {
  }

  /**
   * Appends the IDE product header, project name, base path (when present), and any additional open
   * projects to {@code sb}.
   *
   * @param sb      target output buffer
   * @param project open IDE project
   */
  static void appendProjectHeader(@NotNull StringBuilder sb, @NotNull Project project) {
    appendProjectHeader(sb, project.getName(), project.getBasePath());
    String otherProjects = formatOtherOpenProjects(project);
    if (otherProjects != null) {
      sb.append("other_open_projects: ").append(otherProjects).append('\n');
    }
  }

  /**
   * Appends the IDE product header, project name, and optional base path to {@code sb}.
   *
   * @param sb          target output buffer
   * @param projectName display name of the open project
   * @param basePath    project root directory path, or {@code null}
   */
  static void appendProjectHeader(@NotNull StringBuilder sb, @NotNull String projectName, @Nullable String basePath) {
    String ide = resolveIdeLabel();
    if (!ide.isBlank()) {
      sb.append("ide: ").append(ide).append('\n');
    }
    sb.append("project_name: ").append(projectName).append('\n');
    if (basePath != null) {
      sb.append("project_base_path: ").append(basePath).append('\n');
    }
  }

  /**
   * Returns a comma-separated summary of open IDE projects other than {@code currentProject},
   * or {@code null} when only one project is open or the IDE application context is unavailable.
   *
   * @param currentProject resolved project for the current tool call
   * @return formatted list of additional open projects, or {@code null}
   */
  static @Nullable String formatOtherOpenProjects(@NotNull Project currentProject) {
    try {
      List<Project> openProjects = listOpenProjects();
      if (openProjects.size() <= 1) {
        return null;
      }
      List<OpenProjectSummary> summaries = new ArrayList<>(openProjects.size());
      for (Project p : openProjects) {
        if (!p.equals(currentProject)) {
          summaries.add(new OpenProjectSummary(p.getName(), p.getBasePath()));
        }
      }
      return formatOtherOpenProjectsList(summaries);
    } catch (Exception ignored) {
      return null;
    }
  }

  /**
   * Formats {@code otherProjects} as a comma-separated {@code name (basePath)} list, or returns
   * {@code null} if empty.
   *
   * @param otherProjects summaries of additional open projects
   * @return formatted list, or {@code null}
   */
  static @Nullable String formatOtherOpenProjectsList(@NotNull List<OpenProjectSummary> otherProjects) {
    if (otherProjects.isEmpty()) {
      return null;
    }
    StringBuilder sb = new StringBuilder();
    for (OpenProjectSummary p : otherProjects) {
      if (!sb.isEmpty()) {
        sb.append(", ");
      }
      sb.append(p.name());
      if (p.basePath() != null && !p.basePath().isBlank()) {
        sb.append(" (").append(p.basePath()).append(')');
      }
    }
    return sb.isEmpty() ? null : sb.toString();
  }

  private static String resolveIdeLabel() {
    try {
      String name = ApplicationNamesInfo.getInstance().getFullProductName();
      String code = ApplicationInfo.getInstance().getBuild().getProductCode();
      return code.isBlank() ? name : name + " (" + code + ")";
    } catch (Exception ignored) {
      return "";
    }
  }

  private static @NotNull ProjectLookup resolveOpenProject(
      @Nullable String requestedProjectPath,
      @NotNull List<String> fallbackHintPaths
  ) {
    List<Project> openProjects = listOpenProjects();
    if (openProjects.isEmpty()) {
      return new ProjectLookup.Missing("No open project in the IDE right now.");
    }
    if (requestedProjectPath != null && !requestedProjectPath.isBlank()) {
      return switch (resolveProjectMatch(
          openProjects,
          Project::getBasePath,
          Project::getName,
          requestedProjectPath,
          !SystemInfo.isFileSystemCaseSensitive
      )) {
        case ProjectMatchResult.Matched<Project>(Project matched) -> new ProjectLookup.Found(matched);
        case ProjectMatchResult.Ambiguous<Project>(List<Project> matches) -> new ProjectLookup.Missing(
            "Multiple open projects match '" + requestedProjectPath.trim() + "': "
                + formatProjectList(matches) + ". Pass the full project path to disambiguate."
        );
        case ProjectMatchResult.NotFound<Project>() -> new ProjectLookup.Missing(
            "No open project matching '" + requestedProjectPath.trim() + "'. Open projects: "
                + formatProjectList(openProjects)
        );
      };
    }
    if (openProjects.size() == 1) {
      return new ProjectLookup.Found(openProjects.getFirst());
    }
    Project hinted = resolveUniqueHintProject(
        openProjects,
        Project::getBasePath,
        fallbackHintPaths,
        !SystemInfo.isFileSystemCaseSensitive
    );
    if (hinted != null) {
      return new ProjectLookup.Found(hinted);
    }
    IdeFrame focusedFrame = IdeFocusManager.getGlobalInstance().getLastFocusedFrame();
    if (focusedFrame != null) {
      Project frameProject = focusedFrame.getProject();
      if (frameProject != null && openProjects.contains(frameProject)) {
        return new ProjectLookup.Found(frameProject);
      }
    }
    Window activeWindow = WindowManager.getInstance().getMostRecentFocusedWindow();
    if (activeWindow != null) {
      for (Project p : openProjects) {
        if (activeWindow.equals(WindowManager.getInstance().getFrame(p))) {
          return new ProjectLookup.Found(p);
        }
      }
    }
    return new ProjectLookup.Found(openProjects.getFirst());
  }

  private static @NotNull String formatProjectList(@NotNull List<Project> projects) {
    StringBuilder sb = new StringBuilder();
    for (Project p : projects) {
      if (!sb.isEmpty()) {
        sb.append(", ");
      }
      sb.append(p.getName());
      if (p.getBasePath() != null) {
        sb.append(" (").append(p.getBasePath()).append(')');
      }
    }
    return sb.toString();
  }

  /**
   * Matches {@code requestedProjectPath} against candidate open projects, preferring the longest
   * matching normalized base path prefix (falling back to canonical {@code Path.toRealPath()}
   * matching for symlinks/junctions when a path or its ancestor exists on disk) before falling back to
   * case-insensitive project name matching.
   *
   * @param candidates           candidate items
   * @param basePathFn           extracts a candidate's project root path
   * @param nameFn               extracts a candidate's project name
   * @param requestedProjectPath requested path, subdirectory path, or project name
   * @param caseInsensitive      whether filesystem paths should be compared case-insensitively
   * @param <T>                  candidate type
   * @return best matching candidate, or {@code null} if none matches
   */
  public static <T> @Nullable T matchProjectByPath(
      @NotNull List<T> candidates,
      @NotNull Function<T, @Nullable String> basePathFn,
      @NotNull Function<T, @Nullable String> nameFn,
      @NotNull String requestedProjectPath,
      boolean caseInsensitive
  ) {
    return switch (resolveProjectMatch(candidates, basePathFn, nameFn, requestedProjectPath, caseInsensitive)) {
      case ProjectMatchResult.Matched<T>(T value) -> value;
      case ProjectMatchResult.Ambiguous<T>(List<T> matches) -> matches.getFirst();
      case ProjectMatchResult.NotFound<T>() -> null;
    };
  }

  /**
   * Resolves {@code requestedProjectPath} against {@code candidates} using longest-prefix base-path
   * matching first and exact case-insensitive name matching second, distinguishing unambiguous
   * matches from duplicate-name ambiguity.
   *
   * @param candidates           candidate items
   * @param basePathFn           extracts a candidate's project root path
   * @param nameFn               extracts a candidate's project name
   * @param requestedProjectPath requested path, subdirectory path, or project name
   * @param caseInsensitive      whether filesystem paths should be compared case-insensitively
   * @param <T>                  candidate type
   * @return match result ({@link ProjectMatchResult.Matched}, {@link ProjectMatchResult.Ambiguous}, or {@link ProjectMatchResult.NotFound})
   */
  static <T> @NotNull ProjectMatchResult<T> resolveProjectMatch(
      @NotNull List<T> candidates,
      @NotNull Function<T, @Nullable String> basePathFn,
      @NotNull Function<T, @Nullable String> nameFn,
      @NotNull String requestedProjectPath,
      boolean caseInsensitive
  ) {
    T bestPathMatch = matchProjectByBasePathOnly(candidates, basePathFn, requestedProjectPath, caseInsensitive);
    if (bestPathMatch != null) {
      return new ProjectMatchResult.Matched<>(bestPathMatch);
    }

    String trimmed = requestedProjectPath.trim();
    if (trimmed.isEmpty()) {
      return new ProjectMatchResult.NotFound<>();
    }
    List<T> nameMatches = new ArrayList<>();
    for (T candidate : candidates) {
      String name = nameFn.apply(candidate);
      if (name != null && name.equalsIgnoreCase(trimmed)) {
        nameMatches.add(candidate);
      }
    }
    if (nameMatches.size() == 1) {
      return new ProjectMatchResult.Matched<>(nameMatches.getFirst());
    }
    if (nameMatches.size() > 1) {
      return new ProjectMatchResult.Ambiguous<>(List.copyOf(nameMatches));
    }
    return new ProjectMatchResult.NotFound<>();
  }

  /**
   * Resolves a unique matching candidate when every non-blank entry in {@code hintPaths} is an
   * absolute filesystem path belonging to the same candidate's base directory.
   *
   * @param candidates      candidate items
   * @param basePathFn      extracts a candidate's project root path
   * @param hintPaths       candidate file/directory paths from tool arguments
   * @param caseInsensitive whether filesystem paths should be compared case-insensitively
   * @param <T>             candidate type
   * @return unique matching candidate, or {@code null} if none/mixed/relative
   */
  static <T> @Nullable T resolveUniqueHintProject(
      @NotNull List<T> candidates,
      @NotNull Function<T, @Nullable String> basePathFn,
      @NotNull List<String> hintPaths,
      boolean caseInsensitive
  ) {
    T resolved = null;
    for (String hint : hintPaths) {
      if (hint == null || hint.isBlank()) {
        continue;
      }
      if (!isAbsoluteFileSystemPath(hint)) {
        return null;
      }
      T match = matchProjectByBasePathOnly(candidates, basePathFn, hint, caseInsensitive);
      if (match == null) {
        return null;
      }
      if (resolved == null) {
        resolved = match;
      } else if (!Objects.equals(resolved, match)) {
        return null;
      }
    }
    return resolved;
  }

  private static boolean isAbsoluteFileSystemPath(@NotNull String rawPath) {
    try {
      return Path.of(rawPath.trim()).isAbsolute();
    } catch (InvalidPathException ignored) {
      return false;
    }
  }

  private static <T> @Nullable T matchProjectByBasePathOnly(
      @NotNull List<T> candidates,
      @NotNull Function<T, @Nullable String> basePathFn,
      @NotNull String requestedPath,
      boolean caseInsensitive
  ) {
    String normalizedRequested = normalizePathForMatch(requestedPath, caseInsensitive);
    if (normalizedRequested.isEmpty()) {
      return null;
    }

    // Track longest matching base path so nested subprojects beat outer workspace roots.
    T bestPathMatch = matchByNormalizedPath(
        candidates, basePathFn, normalizedRequested, basePath -> normalizePathForMatch(basePath, caseInsensitive)
    );
    if (bestPathMatch != null) {
      return bestPathMatch;
    }

    String realRequested = resolveRealPathForMatch(requestedPath, caseInsensitive);
    if (realRequested != null) {
      return matchByNormalizedPath(
          candidates, basePathFn, realRequested, basePath -> resolveRealPathForMatch(basePath, caseInsensitive)
      );
    }
    return null;
  }

  /**
   * Normalizes a filesystem path or virtual file URI string with forward slashes and resolved
   * {@code .}/{@code ..} segments for prefix comparison, locking UNC share roots ({@code //server/share})
   * and preserving URI scheme prefixes ({@code scheme:///} and {@code scheme://host}).
   *
   * @param rawPath         raw path or URI string
   * @param caseInsensitive whether to lowercase the normalized path
   * @return normalized path string
   */
  public static @NotNull String normalizePathForMatch(@NotNull String rawPath, boolean caseInsensitive) {
    String raw = rawPath.trim().replace('\\', '/');
    if (raw.isEmpty()) {
      return "";
    }
    String prefix = "";
    boolean joinWithSlash = false;
    String rest = raw;
    int schemeSep = findUriSchemeSeparator(raw);
    if (schemeSep >= 2) {
      if (raw.length() > schemeSep + 3 && raw.charAt(schemeSep + 3) == '/') {
        prefix = raw.substring(0, schemeSep + 4);
        rest = raw.substring(schemeSep + 4);
      } else {
        int slash = raw.indexOf('/', schemeSep + 3);
        if (slash < 0) {
          prefix = raw;
          rest = "";
        } else {
          prefix = raw.substring(0, slash);
          joinWithSlash = true;
          rest = raw.substring(slash + 1);
        }
      }
    } else if (raw.startsWith("//") && (raw.length() == 2 || raw.charAt(2) != '/')) {
      String afterUnc = raw.substring(2);
      int firstSlash = afterUnc.indexOf('/');
      if (firstSlash < 0) {
        prefix = raw;
        rest = "";
      } else {
        String server = afterUnc.substring(0, firstSlash);
        String afterServer = stripLeadingSlashes(afterUnc.substring(firstSlash + 1));
        if (afterServer.isEmpty()) {
          prefix = "//" + server;
          rest = "";
        } else {
          int secondSlash = afterServer.indexOf('/');
          String share = secondSlash < 0 ? afterServer : afterServer.substring(0, secondSlash);
          prefix = "//" + server + "/" + share;
          joinWithSlash = true;
          rest = secondSlash < 0 ? "" : afterServer.substring(secondSlash + 1);
        }
      }
    } else if (raw.startsWith("/")) {
      prefix = "/";
      rest = raw.substring(1);
    } else if (raw.length() >= 2 && Character.isLetter(raw.charAt(0)) && raw.charAt(1) == ':') {
      if (raw.length() >= 3 && raw.charAt(2) == '/') {
        prefix = raw.substring(0, 3);
        rest = raw.substring(3);
      } else {
        prefix = raw.substring(0, 2);
        rest = raw.substring(2);
      }
    }

    boolean anchored = !prefix.isEmpty();
    List<String> segments = new ArrayList<>();
    for (String part : rest.split("/")) {
      if (part.isEmpty() || ".".equals(part)) {
        continue;
      }
      if ("..".equals(part)) {
        if (!segments.isEmpty() && !"..".equals(segments.getLast())) {
          segments.removeLast();
        } else if (!anchored) {
          segments.add(part);
        }
      } else {
        segments.add(part);
      }
    }

    String joined = String.join("/", segments);
    String normalized = segments.isEmpty()
        ? prefix
        : (joinWithSlash ? prefix + "/" + joined : prefix + joined);
    return caseInsensitive ? normalized.toLowerCase(Locale.ROOT) : normalized;
  }

  private static int findUriSchemeSeparator(@NotNull String raw) {
    int schemeSep = raw.indexOf("://");
    if (schemeSep < 2 || !Character.isLetter(raw.charAt(0))) {
      return -1;
    }
    for (int i = 1; i < schemeSep; i++) {
      char c = raw.charAt(i);
      if (!Character.isLetterOrDigit(c) && c != '+' && c != '-' && c != '.') {
        return -1;
      }
    }
    return schemeSep;
  }

  private static @NotNull String stripLeadingSlashes(@NotNull String path) {
    int idx = 0;
    while (idx < path.length() && path.charAt(idx) == '/') {
      idx++;
    }
    return idx == 0 ? path : path.substring(idx);
  }

  /**
   * Returns {@link ModalityState#defaultModalityState()} when an IntelliJ {@link Application} is active,
   * falling back to {@link ModalityState#any()} in headless/unit-test environments without one.
   *
   * @return safe default modality state for EDT dispatch
   */
  public static @NotNull ModalityState safeDefaultModality() {
    Application app = ApplicationManager.getApplication();
    return app != null ? ModalityState.defaultModalityState() : ModalityState.any();
  }

  private static <T> @Nullable T matchByNormalizedPath(
      @NotNull List<T> candidates,
      @NotNull Function<T, @Nullable String> basePathFn,
      @NotNull String normalizedRequested,
      @NotNull Function<String, @Nullable String> normalizeBaseFn
  ) {
    if (normalizedRequested.isEmpty()) {
      return null;
    }
    T bestMatch = null;
    int bestLength = -1;
    for (T candidate : candidates) {
      String basePath = basePathFn.apply(candidate);
      if (basePath == null || basePath.isBlank()) {
        continue;
      }
      String normalizedBase = normalizeBaseFn.apply(basePath);
      if (normalizedBase == null || normalizedBase.isEmpty()) {
        continue;
      }
      if (isNormalizedPathWithinBase(normalizedBase, normalizedRequested) && normalizedBase.length() > bestLength) {
        bestMatch = candidate;
        bestLength = normalizedBase.length();
      }
    }
    return bestMatch;
  }

  /**
   * Returns {@code true} if {@code filePath} lies inside or equals {@code basePath}, checking
   * both normalized paths and canonical real paths when a path or its ancestor exists on disk
   * (skipping real-path resolution for UNC paths on the EDT to avoid blocking the UI thread).
   *
   * @param basePath        project base directory path
   * @param filePath        candidate file path
   * @param caseInsensitive whether comparisons are case-insensitive
   * @return {@code true} when {@code filePath} is within {@code basePath}
   */
  static boolean isPathWithinBase(@Nullable String basePath, @Nullable String filePath, boolean caseInsensitive) {
    if (basePath == null || basePath.isBlank() || filePath == null || filePath.isBlank()) {
      return false;
    }
    String normBase = normalizePathForMatch(basePath, caseInsensitive);
    String normFile = normalizePathForMatch(filePath, caseInsensitive);
    if (normBase.isEmpty() || normFile.isEmpty()) {
      return false;
    }
    if (isNormalizedPathWithinBase(normBase, normFile)) {
      return true;
    }
    String realBase = resolveRealPathForMatch(basePath, caseInsensitive);
    String realFile = resolveRealPathForMatch(filePath, caseInsensitive);
    return realBase != null && realFile != null && isNormalizedPathWithinBase(realBase, realFile);
  }

  /**
   * Checks whether an already-normalized path equals or descends from {@code normalizedBase}
   * on a segment boundary.
   *
   * @param normalizedBase      normalized directory prefix
   * @param normalizedCandidate normalized candidate path
   * @return {@code true} if {@code normalizedCandidate} is equal to or under {@code normalizedBase}
   */
  public static boolean isNormalizedPathWithinBase(@NotNull String normalizedBase, @NotNull String normalizedCandidate) {
    return normalizedCandidate.equals(normalizedBase)
        || (normalizedBase.endsWith("/")
        ? normalizedCandidate.startsWith(normalizedBase)
        : normalizedCandidate.startsWith(normalizedBase + "/"));
  }

  private static @Nullable String resolveRealPathForMatch(@NotNull String rawPath, boolean caseInsensitive) {
    String trimmed = rawPath.trim();
    if (trimmed.isEmpty()) {
      return null;
    }
    if (trimmed.startsWith("\\\\") || trimmed.startsWith("//")) {
      Application app = ApplicationManager.getApplication();
      if (app != null && app.isDispatchThread()) {
        return null;
      }
    }
    try {
      Path p = Path.of(trimmed);
      if (!p.isAbsolute()) {
        return null;
      }
      Path resolved = resolveRealPathThroughAncestor(p);
      return resolved != null ? normalizePathForMatch(resolved.toString(), caseInsensitive) : null;
    } catch (Exception ignored) {
      return null;
    }
  }

  private static @Nullable Path resolveRealPathThroughAncestor(@NotNull Path target) {
    try {
      Path normalized = target.toAbsolutePath().normalize();
      if (Files.exists(normalized)) {
        return normalized.toRealPath();
      }
      List<Path> missingSegments = new ArrayList<>();
      Path current = normalized;
      while (current != null && !Files.exists(current)) {
        Path fileName = current.getFileName();
        if (fileName == null) {
          return null;
        }
        missingSegments.add(fileName);
        current = current.getParent();
      }
      if (current == null) {
        return null;
      }
      Path resolved = current.toRealPath();
      for (int i = missingSegments.size() - 1; i >= 0; i--) {
        resolved = resolved.resolve(missingSegments.get(i));
      }
      return resolved.normalize();
    } catch (Exception ignored) {
      return null;
    }
  }

  /**
   * Resolves a raw relative or absolute file path against {@code basePath}.
   *
   * @param basePath project root directory, or {@code null}
   * @param rawPath  relative or absolute path string
   * @return normalized {@link Path}, or {@code null} if {@code rawPath} is blank, invalid, drive-relative (rooted without {@code isAbsolute()}), or relative without a {@code basePath}
   */
  public static @Nullable Path resolveCandidatePath(@Nullable String basePath, @NotNull String rawPath) {
    String trimmed = rawPath.trim();
    if (trimmed.isEmpty()) {
      return null;
    }
    try {
      Path candidate = Path.of(trimmed);
      if (candidate.isAbsolute()) {
        return candidate.normalize();
      }
      if (candidate.getRoot() != null || basePath == null || basePath.isBlank()) {
        return null;
      }
      return Path.of(basePath).resolve(candidate).normalize();
    } catch (InvalidPathException ignored) {
      return null;
    }
  }

  /**
   * Resolves a project-relative or absolute path to an existing VFS {@link VirtualFile}.
   *
   * @param project open IDE project
   * @param rawPath relative or absolute path string
   * @return matching {@link VirtualFile}, or {@code null} if not found in VFS
   */
  static @Nullable VirtualFile resolveProjectVirtualFile(@NotNull Project project, @NotNull String rawPath) {
    Path candidate = resolveCandidatePath(project.getBasePath(), rawPath);
    if (candidate == null) {
      return null;
    }
    return LocalFileSystem.getInstance().findFileByNioFile(candidate);
  }

  /**
   * Resolves and validates a requested project file path into either a {@link FileLookup.Found}
   * non-directory {@link VirtualFile} or a formatted {@link FileLookup.Error}.
   *
   * @param project           open IDE project
   * @param fem               project file editor manager
   * @param requestedFilePath relative, absolute, or VFS file path
   * @return resolved {@link FileLookup}
   */
  static @NotNull FileLookup resolveOpenFile(
      @NotNull Project project,
      @NotNull FileEditorManager fem,
      @NotNull String requestedFilePath
  ) {
    VirtualFile vf = resolveOpenVirtualFile(project, fem, requestedFilePath);
    if (vf == null || !vf.isValid()) {
      return new FileLookup.Error(formatFileNotFoundMessage(project.getName(), requestedFilePath));
    }
    if (vf.isDirectory()) {
      return new FileLookup.Error("Path is a directory, expected a file: " + vf.getPath());
    }
    return new FileLookup.Found(vf);
  }

  /**
   * Formats a file-not-found error message with fallback guidance to refresh VFS or search paths.
   *
   * @param projectName       resolved project display name
   * @param requestedFilePath caller-supplied file path
   * @return formatted operational error message
   */
  static @NotNull String formatFileNotFoundMessage(@NotNull String projectName, @NotNull String requestedFilePath) {
    return "File not found in project '" + projectName + "': " + requestedFilePath.trim()
        + ". If created or modified externally via CLI/git, call ide_refresh_files first; otherwise verify the path with search_file.";
  }

  /**
   * Resolves a path to a local project {@link VirtualFile}, falling back to matching currently
   * open editor tabs (such as non-local JAR or VCS virtual files).
   *
   * @param project open IDE project
   * @param fem     project file editor manager
   * @param rawPath relative, absolute, or VFS path string
   * @return matching {@link VirtualFile}, or {@code null} if not found
   */
  static @Nullable VirtualFile resolveOpenVirtualFile(
      @NotNull Project project,
      @NotNull FileEditorManager fem,
      @NotNull String rawPath
  ) {
    VirtualFile local = resolveProjectVirtualFile(project, rawPath);
    if (local != null && local.isValid()) {
      return local;
    }
    String trimmed = rawPath.trim();
    if (trimmed.isEmpty()) {
      return null;
    }
    String normalizedTarget = normalizePathForMatch(trimmed, !SystemInfo.isFileSystemCaseSensitive);
    for (VirtualFile openFile : fem.getOpenFiles()) {
      if (matchesVirtualFilePath(openFile, normalizedTarget)) {
        return openFile;
      }
    }
    FileDocumentManager fdm = FileDocumentManager.getInstance();
    for (FileEditor fe : fem.getAllEditors()) {
      for (Editor embedded : EditorContextTools.collectTextEditors(fe)) {
        VirtualFile embeddedFile = fdm.getFile(embedded.getDocument());
        if (matchesVirtualFilePath(embeddedFile, normalizedTarget)) {
          return embeddedFile;
        }
      }
    }
    return null;
  }

  private static boolean matchesVirtualFilePath(@Nullable VirtualFile vf, @NotNull String normalizedTarget) {
    if (vf == null || !vf.isValid()) {
      return false;
    }
    String normalizedPath = normalizePathForMatch(vf.getPath(), !SystemInfo.isFileSystemCaseSensitive);
    return normalizedPath.equals(normalizedTarget);
  }

  /**
   * Returns all currently open, non-disposed, non-default IDE projects.
   *
   * @return list of open projects
   */
  public static @NotNull List<Project> listOpenProjects() {
    List<Project> openProjects = new ArrayList<>();
    for (Project candidate : ProjectManager.getInstance().getOpenProjects()) {
      if (!candidate.isDisposed() && !candidate.isDefault()) {
        openProjects.add(candidate);
      }
    }
    return openProjects;
  }

  /**
   * Returns the number of currently open, non-disposed, non-default IDE projects.
   *
   * @return open project count
   */
  public static int countOpenProjects() {
    int count = 0;
    for (Project candidate : ProjectManager.getInstance().getOpenProjects()) {
      if (!candidate.isDisposed() && !candidate.isDefault()) {
        count++;
      }
    }
    return count;
  }

  /**
   * Formats {@code filePath} relative to {@code basePath} with forward slashes when inside the project,
   * or returns {@code filePath} unchanged otherwise.
   *
   * @param basePath project root path, or {@code null}
   * @param filePath target file path
   * @return project-relative display path, {@code "."} for the root itself, or {@code filePath}
   */
  public static String toDisplayPath(@Nullable String basePath, String filePath) {
    if (basePath == null || basePath.isBlank()) {
      return filePath;
    }
    try {
      Path base = Path.of(basePath).normalize();
      Path target = Path.of(filePath).normalize();
      String direct = relativizeNormalized(base, target);
      if (direct != null) {
        return direct;
      }
      if (base.isAbsolute() && target.isAbsolute()) {
        Path realBase = resolveRealPathThroughAncestor(base);
        Path realTarget = resolveRealPathThroughAncestor(target);
        if (realBase != null && realTarget != null) {
          String resolved = relativizeNormalized(realBase, realTarget);
          if (resolved != null) {
            return resolved;
          }
        }
      }
    } catch (Exception ignored) {
    }
    return filePath;
  }

  private static @Nullable String relativizeNormalized(@NotNull Path base, @NotNull Path target) {
    if (target.startsWith(base)) {
      String rel = base.relativize(target).toString().replace('\\', '/');
      return rel.isEmpty() ? "." : rel;
    }
    if (!SystemInfo.isFileSystemCaseSensitive
        && target.getNameCount() >= base.getNameCount()
        && Objects.equals(base.getRoot(), target.getRoot())
        && (base.getNameCount() == 0
        || base.subpath(0, base.getNameCount()).toString()
        .equalsIgnoreCase(target.subpath(0, base.getNameCount()).toString()))) {
      // Fallback when macOS/Windows case differs on a non-existent path.
      int count = target.getNameCount() - base.getNameCount();
      if (count == 0) {
        return ".";
      }
      StringBuilder rel = new StringBuilder();
      for (int i = base.getNameCount(); i < target.getNameCount(); i++) {
        if (!rel.isEmpty()) {
          rel.append('/');
        }
        rel.append(target.getName(i));
      }
      return rel.toString();
    }
    return null;
  }

  /**
   * Refreshes {@code paths} in the IDE VFS, executing asynchronously under
   * {@link ModalityState#defaultModalityState()} with a bounded wait when called off the EDT so a
   * modal dialog cannot stall the caller indefinitely.
   *
   * @param paths          local paths to refresh
   * @param recursive      whether directory refreshes recurse
   * @param reloadChildren whether to mark existing VFS directory children dirty
   * @param timeoutMs      maximum wait time in milliseconds when off the EDT
   */
  public static void refreshPathsBounded(
      @NotNull List<Path> paths,
      boolean recursive,
      boolean reloadChildren,
      long timeoutMs
  ) {
    if (paths.isEmpty()) {
      return;
    }
    Application app = ApplicationManager.getApplication();
    if (app == null || app.isDisposed()) {
      return;
    }
    if (app.isDispatchThread()) {
      VfsUtil.markDirtyAndRefresh(false, recursive, reloadChildren, paths.toArray(Path[]::new));
      return;
    }
    LocalFileSystem lfs = LocalFileSystem.getInstance();
    Set<VirtualFile> targets = new LinkedHashSet<>(paths.size());
    Set<VirtualFile> recursiveFallbackTargets = new LinkedHashSet<>();
    for (Path path : paths) {
      VirtualFile vf = lfs.findFileByNioFile(path);
      boolean ancestorFallback = false;
      boolean needsRecursive = recursive;
      if (vf == null) {
        Path parent = path.getParent();
        for (Path cur = parent; cur != null; cur = cur.getParent()) {
          vf = lfs.findFileByNioFile(cur);
          if (vf != null) {
            ancestorFallback = true;
            if (!cur.equals(parent)) {
              needsRecursive = true;
            }
            break;
          }
        }
      }
      if (vf != null && vf.isValid()) {
        VfsUtil.markDirty(needsRecursive, reloadChildren || ancestorFallback, vf);
        if (needsRecursive && !recursive) {
          targets.remove(vf);
          recursiveFallbackTargets.add(vf);
        } else if (!recursiveFallbackTargets.contains(vf)) {
          targets.add(vf);
        }
      }
    }
    if (!targets.isEmpty()) {
      launchAndAwaitRefresh(targets, recursive, timeoutMs);
    }
    if (!recursiveFallbackTargets.isEmpty()) {
      launchAndAwaitRefresh(recursiveFallbackTargets, true, timeoutMs);
    }
  }

  private static void launchAndAwaitRefresh(
      @NotNull Set<VirtualFile> targets,
      boolean recursive,
      long timeoutMs
  ) {
    CompletableFuture<Void> done = new CompletableFuture<>();
    RefreshSession session = RefreshQueue.getInstance().createSession(
        true,
        recursive,
        () -> done.complete(null),
        ModalityState.defaultModalityState()
    );
    session.addAllFiles(targets);
    session.launch();
    try {
      awaitFuture(
          done,
          timeoutMs,
          "Timed out waiting for the IDE UI thread (a modal dialog may be open).",
          "Interrupted while waiting for VFS refresh."
      );
    } catch (RuntimeException | Error e) {
      session.cancel();
      throw e;
    }
  }

  /**
   * Clamps a requested line limit into {@code [1, IdeToolConstants.MAX_ALLOWED_LINES]}, using
   * {@code defaultValue} when {@code requested} is {@code null} or non-positive.
   *
   * @param requested    caller-supplied limit, or {@code null}
   * @param defaultValue default limit when {@code requested} is missing or {@code <= 0}
   * @return clamped positive line limit
   */
  public static int clampMaxLines(@Nullable Integer requested, int defaultValue) {
    return clampPositive(requested, defaultValue, IdeToolConstants.MAX_ALLOWED_LINES);
  }

  /**
   * Clamps a positive integer parameter to {@code maxAllowed}, falling back to {@code defaultValue}
   * when {@code requested} is {@code null} or non-positive.
   *
   * @param requested    caller-supplied value, or {@code null}
   * @param defaultValue fallback value when {@code requested} is {@code null} or {@code <= 0}
   * @param maxAllowed   inclusive upper bound
   * @return clamped positive integer
   */
  public static int clampPositive(@Nullable Integer requested, int defaultValue, int maxAllowed) {
    if (requested == null || requested <= 0) {
      return defaultValue;
    }
    return Math.min(requested, maxAllowed);
  }

  /**
   * Validates optional 1-based inclusive {@code [startLine, endLine]} bounds.
   *
   * @param startLine optional 1-based start line
   * @param endLine   optional 1-based end line
   * @return error message starting with {@code "Invalid line range:"}, or {@code null} when valid
   */
  static @Nullable String validateLineRange(@Nullable Integer startLine, @Nullable Integer endLine) {
    if (startLine != null && startLine < 1) {
      return "Invalid line range: start_line (" + startLine + ") must be >= 1.";
    }
    if (endLine != null && endLine < 1) {
      return "Invalid line range: end_line (" + endLine + ") must be >= 1.";
    }
    if (startLine != null && endLine != null && endLine < startLine) {
      return "Invalid line range: end_line (" + endLine + ") must be >= start_line (" + startLine + ").";
    }
    return null;
  }

  /**
   * Returns {@code 1} when {@code value} is {@code null} or less than {@code 1}, otherwise {@code value}.
   *
   * @param value 1-based coordinate or index
   * @return integer {@code >= 1}
   */
  static int clampMinOne(@Nullable Integer value) {
    return value == null || value < 1 ? 1 : value;
  }
}
