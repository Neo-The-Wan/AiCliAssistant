package org.xutil.aicli.service.tools;

import com.intellij.openapi.application.*;
import com.intellij.openapi.editor.*;
import com.intellij.openapi.fileEditor.*;
import com.intellij.openapi.project.*;
import com.intellij.openapi.util.*;
import com.intellij.openapi.vfs.*;
import org.jetbrains.annotations.*;
import org.xutil.aicli.vcs.*;
import org.xutil.aicli.vcs.VcsPlatformBridge.*;

import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/**
 * IDE MCP tool implementation for {@code ide_get_vcs_diff}: renders bounded unified diffs from
 * the active IDE Diff editor, selected VCS changes, Commit included changes, a named changelist,
 * or all working-tree changes.
 */
public final class VcsDiffTools {

  private static final int DEFAULT_CONTEXT_LINES = 3;
  private static final int MAX_LCS_CELLS = 4_000_000;
  private static final Pattern LINE_SPLIT_PATTERN = Pattern.compile("\\R");

  private record DiffCapture(
      @Nullable String header,
      @Nullable String error,
      @Nullable ActiveDiffSnapshot activeDiff,
      @Nullable VcsDiffTask vcsTask,
      @Nullable String normalizedFileFilter
  ) {
    static DiffCapture error(@NotNull String message) {
      return new DiffCapture(null, message, null, null, null);
    }
  }

  private record ActiveDiffSnapshot(
      @NotNull String leftLabel,
      @Nullable String rightLabel,
      @NotNull String leftText,
      @Nullable String rightText
  ) {
    boolean isSinglePane() {
      return rightText == null;
    }
  }

  /**
   * Bounded unified diff text slice with line count and truncation indicator.
   *
   * @param text       bounded diff text
   * @param linesShown number of kept diff lines
   * @param truncated  {@code true} when lines or characters exceeded budget
   */
  record BoundedDiff(
      @NotNull String text,
      int linesShown,
      boolean truncated
  ) {
  }

  private VcsDiffTools() {
  }

  /**
   * Returns a bounded unified diff for the requested IDE diff or VCS source.
   *
   * @param projectPath    optional open project path or name
   * @param sourceParam    diff source: {@code "auto"}, {@code "active_diff"}, {@code "selection"},
   *                       {@code "commit"}, {@code "changelist"}, or {@code "working_tree"}
   * @param filePath       optional relative or absolute file/directory filter
   * @param changelistName optional changelist name (routes {@code "auto"} to {@code "changelist"}, or selects a named changelist when {@code source} is {@code "changelist"})
   * @param maxLines       maximum diff lines to return
   * @return formatted diff report or error message
   */
  public static @NotNull String getVcsDiff(
      @Nullable String projectPath,
      @Nullable String sourceParam,
      @Nullable String filePath,
      @Nullable String changelistName,
      int maxLines
  ) {
    String normalizedSource = normalizeDiffSource(sourceParam);
    if (normalizedSource == null) {
      return "Invalid parameter 'source': expected 'auto', 'active_diff', 'selection', 'commit', 'changelist', or 'working_tree'.";
    }
    String source = resolveEffectiveSource(normalizedSource, changelistName);
    int clampedMaxLines = ProjectToolSupport.clampMaxLines(maxLines, IdeToolConstants.DEFAULT_OUTPUT_MAX_LINES);
    List<String> hints = new ArrayList<>(1);
    if (filePath != null && !filePath.isBlank()) {
      try {
        if (Path.of(filePath.trim()).isAbsolute()) {
          hints.add(filePath);
        }
      } catch (InvalidPathException ignored) {
      }
    }

    DiffCapture capture = ProjectToolSupport.onProjectEdt(
        ModalityState.any(),
        IdeToolConstants.EDT_TIMEOUT_MS,
        projectPath,
        hints,
        project -> ProjectToolSupport.read(() -> captureOnEdt(project, source, filePath, changelistName)),
        DiffCapture::error
    );

    if (capture.error() != null) {
      return capture.error();
    }
    String header = Objects.requireNonNull(capture.header());
    String fileFilter = capture.normalizedFileFilter();

    VcsDiffOutput output;
    if (capture.activeDiff() != null) {
      ActiveDiffSnapshot snap = capture.activeDiff();
      if (snap.isSinglePane()) {
        String rawUnified = stripTrailingLineBreaks(snap.leftText());
        int filesChanged = countUnifiedDiffFiles(rawUnified);
        output = new VcsDiffOutput("active_diff", null, filesChanged, rawUnified, null);
      } else {
        String diffText = buildUnifiedDiff(
            snap.leftLabel(),
            Objects.requireNonNull(snap.rightLabel()),
            snap.leftText(),
            Objects.requireNonNull(snap.rightText()),
            DEFAULT_CONTEXT_LINES
        );
        int filesChanged = diffText.isEmpty() ? 0 : 1;
        output = new VcsDiffOutput("active_diff", null, filesChanged, diffText, null);
      }
    } else if (capture.vcsTask() != null) {
      output = capture.vcsTask().buildDiff(fileFilter);
    } else {
      output = VcsDiffOutput.empty(source, null);
    }

    if (output.error() != null) {
      return output.error();
    }
    return formatVcsDiffReport(header, output, fileFilter, clampedMaxLines, IdeToolConstants.MAX_CONTENT_CHARS);
  }

  private static @NotNull DiffCapture captureOnEdt(
      @NotNull Project project,
      @NotNull String source,
      @Nullable String filePath,
      @Nullable String changelistName
  ) {
    if (project.isDisposed()) {
      return DiffCapture.error("Project is closed.");
    }
    StringBuilder header = new StringBuilder();
    ProjectToolSupport.appendProjectHeader(header, project);
    String basePath = project.getBasePath();
    String normalizedFilter = SymbolNavigationTools.normalizePathPrefix(basePath, filePath);

    FileEditorManager fem = FileEditorManager.getInstance(project);
    FileEditor selected = fem.getSelectedEditor();
    if ("active_diff".equals(source) || ("auto".equals(source) && isDiffFileEditor(selected))) {
      ActiveDiffSnapshot activeSnap = captureActiveDiffSnapshot(selected, basePath);
      if (activeSnap != null) {
        if ("active_diff".equals(source) || activeDiffMatchesFilter(activeSnap, basePath, normalizedFilter)) {
          return new DiffCapture(header.toString(), null, activeSnap, null, normalizedFilter);
        }
      } else if ("active_diff".equals(source)) {
        return new DiffCapture(header.toString(), null, null, null, normalizedFilter);
      }
    }

    VcsPlatformBridge bridge = VcsPlatformBridge.getInstance();
    if (bridge == null) {
      return DiffCapture.error("VCS integration is unavailable because JetBrains' VCS module is disabled.");
    }
    VcsDiffTask task = bridge.captureVcsDiffTask(project, source, changelistName, normalizedFilter);
    return new DiffCapture(header.toString(), null, null, task, normalizedFilter);
  }

  private static boolean isDiffFileEditor(@Nullable FileEditor editor) {
    return editor != null && EditorContextTools.looksLikeDiffEditor(editor);
  }

  /**
   * Counts changed files represented in a single-pane unified diff buffer by scanning
   * {@code diff --git}, {@code Index:}, or paired {@code ---}/{@code +++} headers (defaulting
   * to {@code 1} when non-empty without recognizable file headers).
   *
   * @param rawUnified single-pane diff text (stripped of trailing line breaks)
   * @return number of files represented, or {@code 0} when {@code rawUnified} is empty
   */
  static int countUnifiedDiffFiles(@NotNull String rawUnified) {
    if (rawUnified.isEmpty()) {
      return 0;
    }
    int gitHeaders = 0;
    int indexHeaders = 0;
    int unifiedPairs = 0;
    boolean sawMinusHeader = false;
    int hunkOldRemaining = 0;
    int hunkNewRemaining = 0;
    for (String line : rawUnified.split("\n", -1)) {
      if (line.endsWith("\r")) {
        line = line.substring(0, line.length() - 1);
      }
      if (hunkOldRemaining > 0 || hunkNewRemaining > 0) {
        if (line.startsWith("+")) {
          hunkNewRemaining = Math.max(0, hunkNewRemaining - 1);
          continue;
        } else if (line.startsWith("-")) {
          hunkOldRemaining = Math.max(0, hunkOldRemaining - 1);
          continue;
        } else if (line.startsWith(" ")) {
          hunkOldRemaining = Math.max(0, hunkOldRemaining - 1);
          hunkNewRemaining = Math.max(0, hunkNewRemaining - 1);
          continue;
        } else if (line.startsWith("\\")) {
          continue;
        }
        // Unexpected non-hunk line terminates the hunk tracking cleanly.
        hunkOldRemaining = 0;
        hunkNewRemaining = 0;
      }
      if (line.startsWith("@@ ")) {
        int[] counts = parseHunkCounts(line);
        if (counts != null) {
          hunkOldRemaining = counts[0];
          hunkNewRemaining = counts[1];
        }
        sawMinusHeader = false;
      } else if (line.startsWith("diff --git ")) {
        gitHeaders++;
        sawMinusHeader = false;
      } else if (line.startsWith("Index: ")) {
        indexHeaders++;
        sawMinusHeader = false;
      } else if (line.startsWith("--- ")) {
        sawMinusHeader = true;
      } else if (sawMinusHeader && line.startsWith("+++ ")) {
        unifiedPairs++;
        sawMinusHeader = false;
      } else {
        sawMinusHeader = false;
      }
    }
    if (gitHeaders > 0) {
      return gitHeaders;
    }
    if (indexHeaders > 0) {
      return indexHeaders;
    }
    return unifiedPairs > 0 ? unifiedPairs : 1;
  }

  private static int @Nullable [] parseHunkCounts(@NotNull String headerLine) {
    int closeIdx = headerLine.indexOf(" @@", 3);
    if (closeIdx < 0) {
      return null;
    }
    String rangePart = headerLine.substring(3, closeIdx).trim();
    String[] sides = rangePart.split("\\s+");
    if (sides.length < 2 || !sides[0].startsWith("-") || !sides[1].startsWith("+")) {
      return null;
    }
    int oldCount = parseHunkSideCount(sides[0].substring(1));
    int newCount = parseHunkSideCount(sides[1].substring(1));
    return oldCount >= 0 && newCount >= 0 ? new int[]{oldCount, newCount} : null;
  }

  private static int parseHunkSideCount(@NotNull String spec) {
    int comma = spec.indexOf(',');
    if (comma < 0) {
      return 1;
    }
    try {
      return Integer.parseInt(spec.substring(comma + 1));
    } catch (NumberFormatException ignored) {
      return -1;
    }
  }

  private static @Nullable ActiveDiffSnapshot captureActiveDiffSnapshot(
      @Nullable FileEditor editor,
      @Nullable String basePath
  ) {
    List<Editor> panes = EditorContextTools.collectTextEditors(editor);
    if (panes.isEmpty()) {
      return null;
    }
    FileDocumentManager fdm = FileDocumentManager.getInstance();
    if (panes.size() == 1) {
      if (!EditorContextTools.looksLikeDiffEditor(editor)) {
        return null;
      }
      Editor single = panes.getFirst();
      String label = resolvePaneLabel(single, fdm, basePath, "diff");
      return new ActiveDiffSnapshot(label, null, single.getDocument().getText(), null);
    }
    Editor left = panes.getFirst();
    // For 3-pane merge editors (ours, result, theirs), diff ours -> result rather than skipping result.
    Editor right = panes.size() == 3 ? panes.get(1) : panes.getLast();
    String leftLabel = resolvePaneLabel(left, fdm, basePath, panes.size() == 3 ? "ours" : "before");
    String rightLabel = resolvePaneLabel(right, fdm, basePath, panes.size() == 3 ? "result" : "after");
    return new ActiveDiffSnapshot(
        leftLabel,
        rightLabel,
        left.getDocument().getText(),
        right.getDocument().getText()
    );
  }

  /**
   * Tests whether either pane label of {@code snap} matches {@code normalizedFilter}.
   *
   * @param snap             captured active diff snapshot
   * @param basePath         project base directory path, or {@code null}
   * @param normalizedFilter normalized relative or absolute path filter, or {@code null}
   * @return {@code true} when no filter is set or at least one pane matches
   */
  static boolean activeDiffMatchesFilter(
      @NotNull ActiveDiffSnapshot snap,
      @Nullable String basePath,
      @Nullable String normalizedFilter
  ) {
    if (normalizedFilter == null || normalizedFilter.isBlank()) {
      return true;
    }
    return matchesDisplayFilter(snap.leftLabel(), basePath, normalizedFilter)
        || (snap.rightLabel() != null && matchesDisplayFilter(snap.rightLabel(), basePath, normalizedFilter));
  }

  private static boolean matchesDisplayFilter(
      @NotNull String label,
      @Nullable String basePath,
      @NotNull String normalizedFilter
  ) {
    boolean caseInsensitive = !SystemInfo.isFileSystemCaseSensitive;
    String normLabel = ProjectToolSupport.normalizePathForMatch(
        ProjectToolSupport.toDisplayPath(basePath, label), caseInsensitive
    );
    String normFilter = ProjectToolSupport.normalizePathForMatch(normalizedFilter, caseInsensitive);
    return ProjectToolSupport.isNormalizedPathWithinBase(normFilter, normLabel);
  }

  private static @NotNull String resolvePaneLabel(
      @NotNull Editor editor,
      @NotNull FileDocumentManager fdm,
      @Nullable String basePath,
      @NotNull String fallback
  ) {
    VirtualFile vf = fdm.getFile(editor.getDocument());
    if (vf == null) {
      return fallback;
    }
    String display = ProjectToolSupport.toDisplayPath(basePath, vf.getPath());
    return (display != null && !display.isBlank()) ? display : fallback;
  }

  /**
   * Normalizes the optional {@code source} parameter for {@code ide_get_vcs_diff}.
   *
   * @param raw caller-supplied source string, or {@code null}
   * @return normalized source name, or {@code null} when invalid
   */
  static @Nullable String normalizeDiffSource(@Nullable String raw) {
    if (raw == null || raw.isBlank()) {
      return "auto";
    }
    String normalized = raw.trim().toLowerCase(Locale.ROOT);
    return switch (normalized) {
      case "auto", "active_diff", "selection", "commit", "changelist", "working_tree" -> normalized;
      default -> null;
    };
  }

  /**
   * Promotes {@code "auto"} to {@code "changelist"} when a non-blank {@code changelistName} is provided.
   *
   * @param normalizedSource normalized diff source
   * @param changelistName   optional changelist name
   * @return effective diff source
   */
  static @NotNull String resolveEffectiveSource(
      @NotNull String normalizedSource,
      @Nullable String changelistName
  ) {
    if ("auto".equals(normalizedSource) && changelistName != null && !changelistName.isBlank()) {
      return "changelist";
    }
    return normalizedSource;
  }

  /**
   * Formats a complete {@code ide_get_vcs_diff} response bounded by {@code maxLines} and {@code maxChars}.
   *
   * @param projectHeader preformatted IDE/project header lines
   * @param output        rendered VCS diff output
   * @param fileFilter    optional normalized file/directory filter
   * @param maxLines      maximum diff lines to include
   * @param maxChars      maximum diff characters to include
   * @return formatted tool response
   */
  static @NotNull String formatVcsDiffReport(
      @NotNull String projectHeader,
      @NotNull VcsDiffOutput output,
      @Nullable String fileFilter,
      int maxLines,
      int maxChars
  ) {
    StringBuilder sb = new StringBuilder(projectHeader);
    sb.append("source: ").append(output.resolvedSource()).append('\n');
    if (output.changelistName() != null && !output.changelistName().isBlank()) {
      sb.append("changelist: ").append(output.changelistName()).append('\n');
    }
    if (fileFilter != null && !fileFilter.isBlank() && !"active_diff".equals(output.resolvedSource())) {
      sb.append("file_filter: ").append(fileFilter).append('\n');
    }
    sb.append("files_changed: ").append(output.filesChanged()).append('\n');

    String rawDiff = stripTrailingLineBreaks(output.unifiedDiff());
    if (rawDiff.isEmpty()) {
      sb.append("lines_shown: 0\n");
      sb.append("truncated: false\n");
      sb.append("(no changes found)\n");
      boolean canBroaden = (fileFilter != null && !fileFilter.isBlank())
          || !"working_tree".equals(output.resolvedSource());
      sb.append(canBroaden
          ? "hint: Try source=\"working_tree\", omit file_path, check ide_get_project_selection, or run git diff / git show for branch/commit ranges."
          : "hint: Check ide_get_project_selection, or run git diff / git show for branch/commit ranges.");
      return sb.toString();
    }

    BoundedDiff bounded = boundDiffLines(rawDiff, maxLines, maxChars);
    sb.append("lines_shown: ").append(bounded.linesShown()).append('\n');
    sb.append("truncated: ").append(bounded.truncated()).append('\n');
    sb.append("--- diff ---\n");
    sb.append(bounded.text());
    return sb.toString();
  }

  private static @NotNull String stripTrailingLineBreaks(@NotNull String text) {
    int end = text.length();
    while (end > 0) {
      char c = text.charAt(end - 1);
      if (c != '\n' && c != '\r') {
        break;
      }
      end--;
    }
    return end == text.length() ? text : text.substring(0, end);
  }

  /**
   * Slices {@code diffText} cleanly on line boundaries up to {@code maxLines} and {@code maxChars}.
   *
   * @param diffText raw unified diff text
   * @param maxLines maximum number of lines to keep
   * @param maxChars maximum character budget
   * @return bounded diff slice with line count and truncation flag
   */
  static @NotNull BoundedDiff boundDiffLines(@NotNull String diffText, int maxLines, int maxChars) {
    if (diffText.isEmpty()) {
      return new BoundedDiff("", 0, false);
    }
    String[] lines = LINE_SPLIT_PATTERN.split(diffText, -1);
    int limitLines = Math.max(1, maxLines);
    int limitChars = Math.max(1, maxChars);
    StringBuilder sb = new StringBuilder();
    int kept = 0;
    boolean truncated = false;
    for (String line : lines) {
      if (kept >= limitLines) {
        truncated = true;
        break;
      }
      int extra = (kept > 0 ? 1 : 0) + line.length();
      if (sb.length() + extra > limitChars) {
        if (kept == 0) {
          sb.append(SymbolNavigationTools.truncateSingleLine(line, limitChars));
          kept = 1;
        }
        truncated = true;
        break;
      }
      if (kept > 0) {
        sb.append('\n');
      }
      sb.append(line);
      kept++;
    }
    return new BoundedDiff(sb.toString(), kept, truncated);
  }

  /**
   * Builds a compact unified diff with {@code contextLines} context lines between {@code leftText}
   * and {@code rightText}, returning an empty string when both texts have identical lines and trailing-newline state.
   *
   * @param leftLabel    label for the before pane
   * @param rightLabel   label for the after pane
   * @param leftText     original text
   * @param rightText    modified text
   * @param contextLines surrounding unchanged lines per hunk
   * @return unified diff string, or empty string if identical (including trailing-newline state)
   */
  static @NotNull String buildUnifiedDiff(
      @NotNull String leftLabel,
      @NotNull String rightLabel,
      @NotNull String leftText,
      @NotNull String rightText,
      int contextLines
  ) {
    String normLeft = normalizeLineEndings(leftText);
    String normRight = normalizeLineEndings(rightText);
    List<String> left = splitNormalizedLines(normLeft);
    List<String> right = splitNormalizedLines(normRight);
    boolean leftNoNewline = !normLeft.isEmpty() && !normLeft.endsWith("\n");
    boolean rightNoNewline = !normRight.isEmpty() && !normRight.endsWith("\n");

    int prefix = 0;
    int maxPrefix = Math.min(left.size(), right.size());
    while (prefix < maxPrefix && left.get(prefix).equals(right.get(prefix))) {
      prefix++;
    }
    int suffix = 0;
    int maxSuffix = Math.min(left.size() - prefix, right.size() - prefix);
    while (suffix < maxSuffix
        && left.get(left.size() - 1 - suffix).equals(right.get(right.size() - 1 - suffix))) {
      suffix++;
    }
    if (prefix + suffix == left.size() && prefix + suffix == right.size()) {
      if (leftNoNewline == rightNoNewline || left.isEmpty()) {
        return "";
      }
      int lastIdx = left.size();
      String lastLine = left.getLast();
      return "--- a/" + leftLabel + "\n+++ b/" + rightLabel
          + "\n@@ -" + lastIdx + ",1 +" + lastIdx + ",1 @@"
          + "\n-" + lastLine + (leftNoNewline ? "\n\\ No newline at end of file" : "")
          + "\n+" + lastLine + (rightNoNewline ? "\n\\ No newline at end of file" : "");
    }

    boolean trailingNewlineMismatch = leftNoNewline != rightNoNewline && suffix > 0;
    int unchangedSuffix = trailingNewlineMismatch ? suffix - 1 : suffix;
    int leftMidEnd = left.size() - suffix;
    int rightMidEnd = right.size() - suffix;
    int leftMidLen = leftMidEnd - prefix;
    int rightMidLen = rightMidEnd - prefix;
    List<DiffOp> ops = new ArrayList<>();
    for (int i = 0; i < prefix; i++) {
      ops.add(new DiffOp(' ', i, i, left.get(i)));
    }
    if ((long) leftMidLen * rightMidLen <= MAX_LCS_CELLS) {
      appendLcsOps(left, right, prefix, leftMidEnd, rightMidEnd, ops);
    } else {
      for (int i = prefix; i < leftMidEnd; i++) {
        ops.add(new DiffOp('-', i, -1, left.get(i)));
      }
      for (int j = prefix; j < rightMidEnd; j++) {
        ops.add(new DiffOp('+', -1, j, right.get(j)));
      }
    }
    for (int k = 0; k < unchangedSuffix; k++) {
      int li = leftMidEnd + k;
      int ri = rightMidEnd + k;
      ops.add(new DiffOp(' ', li, ri, left.get(li)));
    }
    if (trailingNewlineMismatch) {
      int li = left.size() - 1;
      int ri = right.size() - 1;
      ops.add(new DiffOp('-', li, -1, left.get(li)));
      ops.add(new DiffOp('+', -1, ri, right.get(ri)));
    }

    return formatHunks(
        leftLabel, rightLabel, ops, Math.max(0, contextLines),
        leftNoNewline, left.size() - 1, rightNoNewline, right.size() - 1
    );
  }

  private record DiffOp(char kind, int leftIdx, int rightIdx, @NotNull String text) {
  }

  private static @NotNull String normalizeLineEndings(@NotNull String text) {
    return text.replace("\r\n", "\n").replace('\r', '\n');
  }

  private static @NotNull List<String> splitNormalizedLines(@NotNull String normalized) {
    if (normalized.isEmpty()) {
      return List.of();
    }
    String trimmed = normalized.endsWith("\n")
        ? normalized.substring(0, normalized.length() - 1)
        : normalized;
    return Arrays.asList(trimmed.split("\n", -1));
  }

  private static void appendLcsOps(
      @NotNull List<String> left,
      @NotNull List<String> right,
      int start,
      int leftEnd,
      int rightEnd,
      @NotNull List<DiffOp> out
  ) {
    int m = leftEnd - start;
    int n = rightEnd - start;
    int[][] dp = new int[m + 1][n + 1];
    for (int i = m - 1; i >= 0; i--) {
      String l = left.get(start + i);
      for (int j = n - 1; j >= 0; j--) {
        if (l.equals(right.get(start + j))) {
          dp[i][j] = dp[i + 1][j + 1] + 1;
        } else {
          dp[i][j] = Math.max(dp[i + 1][j], dp[i][j + 1]);
        }
      }
    }
    int i = 0;
    int j = 0;
    while (i < m && j < n) {
      if (left.get(start + i).equals(right.get(start + j))) {
        out.add(new DiffOp(' ', start + i, start + j, left.get(start + i)));
        i++;
        j++;
      } else if (dp[i + 1][j] >= dp[i][j + 1]) {
        out.add(new DiffOp('-', start + i, -1, left.get(start + i)));
        i++;
      } else {
        out.add(new DiffOp('+', -1, start + j, right.get(start + j)));
        j++;
      }
    }
    while (i < m) {
      out.add(new DiffOp('-', start + i, -1, left.get(start + i)));
      i++;
    }
    while (j < n) {
      out.add(new DiffOp('+', -1, start + j, right.get(start + j)));
      j++;
    }
  }

  private static @NotNull String formatHunks(
      @NotNull String leftLabel,
      @NotNull String rightLabel,
      @NotNull List<DiffOp> ops,
      int contextLines,
      boolean leftNoNewline,
      int leftLastIdx,
      boolean rightNoNewline,
      int rightLastIdx
  ) {
    List<int[]> ranges = new ArrayList<>();
    int idx = 0;
    while (idx < ops.size()) {
      if (ops.get(idx).kind() == ' ') {
        idx++;
        continue;
      }
      int hunkStart = Math.max(0, idx - contextLines);
      int hunkEnd = idx;
      while (hunkEnd < ops.size()) {
        if (ops.get(hunkEnd).kind() != ' ') {
          hunkEnd++;
          continue;
        }
        int nextChange = hunkEnd;
        while (nextChange < ops.size() && ops.get(nextChange).kind() == ' ') {
          nextChange++;
        }
        if (nextChange < ops.size() && nextChange - hunkEnd <= 2 * contextLines) {
          hunkEnd = nextChange;
        } else {
          hunkEnd = Math.min(ops.size(), hunkEnd + contextLines);
          break;
        }
      }
      ranges.add(new int[]{hunkStart, hunkEnd});
      idx = hunkEnd;
    }
    if (ranges.isEmpty()) {
      return "";
    }

    StringBuilder sb = new StringBuilder();
    sb.append("--- a/").append(leftLabel).append('\n');
    sb.append("+++ b/").append(rightLabel);
    for (int[] range : ranges) {
      int start = range[0];
      int end = range[1];
      int leftCount = 0;
      int rightCount = 0;
      int leftStart = -1;
      int rightStart = -1;
      for (int k = start; k < end; k++) {
        DiffOp op = ops.get(k);
        if (op.kind() != '+') {
          if (leftStart < 0) {
            leftStart = op.leftIdx() + 1;
          }
          leftCount++;
        }
        if (op.kind() != '-') {
          if (rightStart < 0) {
            rightStart = op.rightIdx() + 1;
          }
          rightCount++;
        }
      }
      if (leftStart < 0) {
        leftStart = countPreceding(ops, start, '+');
      }
      if (rightStart < 0) {
        rightStart = countPreceding(ops, start, '-');
      }
      sb.append("\n@@ -").append(leftStart).append(',').append(leftCount)
          .append(" +").append(rightStart).append(',').append(rightCount).append(" @@");
      for (int k = start; k < end; k++) {
        DiffOp op = ops.get(k);
        sb.append('\n').append(op.kind()).append(op.text());
        boolean emitNoNewline = (op.kind() == '-' && leftNoNewline && op.leftIdx() == leftLastIdx)
            || (op.kind() == '+' && rightNoNewline && op.rightIdx() == rightLastIdx)
            || (op.kind() == ' ' && leftNoNewline && rightNoNewline
            && op.leftIdx() == leftLastIdx && op.rightIdx() == rightLastIdx);
        if (emitNoNewline) {
          sb.append("\n\\ No newline at end of file");
        }
      }
    }
    return sb.toString();
  }

  private static int countPreceding(@NotNull List<DiffOp> ops, int idx, char excludedKind) {
    int count = 0;
    for (int i = 0; i < idx; i++) {
      if (ops.get(i).kind() != excludedKind) {
        count++;
      }
    }
    return count;
  }
}
