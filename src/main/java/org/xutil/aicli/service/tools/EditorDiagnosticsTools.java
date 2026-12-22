package org.xutil.aicli.service.tools;

import com.intellij.codeInsight.daemon.impl.*;
import com.intellij.lang.annotation.*;
import com.intellij.openapi.application.*;
import com.intellij.openapi.diagnostic.*;
import com.intellij.openapi.editor.*;
import com.intellij.openapi.fileEditor.*;
import com.intellij.openapi.project.*;
import com.intellij.openapi.vfs.*;
import org.jetbrains.annotations.*;

import java.util.*;

/**
 * Extracts, deduplicates, counts, and formats live in-memory IDE daemon highlights (errors,
 * warnings, and weak warnings) for open editor documents.
 */
public final class EditorDiagnosticsTools {

  private static final Logger LOG = Logger.getInstance(EditorDiagnosticsTools.class);

  private EditorDiagnosticsTools() {
  }

  /**
   * Aggregated error and warning counts for a single document.
   *
   * @param errors   number of error-level diagnostics
   * @param warnings number of warning-level diagnostics
   */
  public record ProblemCounts(int errors, int warnings) {
  }

  /**
   * Single normalized editor diagnostic entry.
   *
   * @param line         1-based start line
   * @param column       1-based start column
   * @param endLine      1-based end line
   * @param endColumn    1-based end column
   * @param severity     severity display name
   * @param severityRank numeric severity value from {@link HighlightSeverity#myVal}
   * @param description  human-readable diagnostic message
   * @param toolId       optional inspection tool identifier
   * @param quickFixes   up to 3 available quick-fix display names
   */
  public record EditorProblem(
      int line,
      int column,
      int endLine,
      int endColumn,
      @NotNull String severity,
      int severityRank,
      @NotNull String description,
      @Nullable String toolId,
      @NotNull List<String> quickFixes
  ) {
    /**
     * Legacy 8-argument constructor with no quick-fix hints.
     *
     * @param line         1-based start line
     * @param column       1-based start column
     * @param endLine      1-based end line
     * @param endColumn    1-based end column
     * @param severity     severity display name
     * @param severityRank numeric severity value from {@link HighlightSeverity#myVal}
     * @param description  human-readable diagnostic message
     * @param toolId       optional inspection tool identifier
     */
    public EditorProblem(
        int line,
        int column,
        int endLine,
        int endColumn,
        @NotNull String severity,
        int severityRank,
        @NotNull String description,
        @Nullable String toolId
    ) {
      this(line, column, endLine, endColumn, severity, severityRank, description, toolId, List.of());
    }

    /**
     * Normalizes {@code quickFixes} to an immutable list.
     */
    public EditorProblem {
      quickFixes = quickFixes != null ? List.copyOf(quickFixes) : List.of();
    }
  }

  /**
   * Diagnostics collected for a single open editor file.
   *
   * @param filePath file path or {@code "(unsaved buffer)"}
   * @param unsaved  whether the document has unsaved modifications
   * @param problems raw collected diagnostics
   */
  public record FileProblemsEntry(
      @NotNull String filePath,
      boolean unsaved,
      @NotNull List<EditorProblem> problems
  ) {
  }

  /**
   * Reads live daemon highlights for the active text editor, a specific open {@code requestedFilePath},
   * or all open text editor tabs when {@code allOpen} is {@code true}.
   *
   * @param projectPath       optional open project path or name
   * @param requestedFilePath optional open file path (ignored when {@code allOpen} is {@code true})
   * @param severityParam     minimum severity filter ({@code "error"}, {@code "warning"}, or {@code "all"})
   * @param maxItems          maximum diagnostics to include in the report
   * @param allOpen           whether to aggregate diagnostics across all open text editors
   * @return formatted diagnostics report
   */
  public static @NotNull String readEditorProblems(
      @Nullable String projectPath,
      @Nullable String requestedFilePath,
      @Nullable String severityParam,
      int maxItems,
      boolean allOpen
  ) {
    return readEditorProblems(projectPath, requestedFilePath, severityParam, maxItems, allOpen, null, null);
  }

  /**
   * Reads live daemon highlights for the active text editor, a specific open {@code requestedFilePath},
   * or all open text editor tabs when {@code allOpen} is {@code true}, optionally constrained to
   * diagnostics overlapping {@code [startLine, endLine]}.
   *
   * @param projectPath       optional open project path or name
   * @param requestedFilePath optional open file path (ignored when {@code allOpen} is {@code true})
   * @param severityParam     minimum severity filter ({@code "error"}, {@code "warning"}, or {@code "all"})
   * @param maxItems          maximum diagnostics to include in the report
   * @param allOpen           whether to aggregate diagnostics across all open text editors
   * @param startLine         optional 1-based minimum diagnostic line
   * @param endLine           optional 1-based maximum diagnostic line
   * @return formatted diagnostics report or error message for invalid parameters
   */
  public static @NotNull String readEditorProblems(
      @Nullable String projectPath,
      @Nullable String requestedFilePath,
      @Nullable String severityParam,
      int maxItems,
      boolean allOpen,
      @Nullable Integer startLine,
      @Nullable Integer endLine
  ) {
    String lineRangeError = ProjectToolSupport.validateLineRange(startLine, endLine);
    if (lineRangeError != null) {
      return lineRangeError;
    }
    HighlightSeverity minSeverity = resolveMinSeverity(severityParam);
    if (minSeverity == null) {
      return "Invalid parameter 'severity': expected 'error', 'warning', or 'all'.";
    }
    List<String> projectHints = (!allOpen && requestedFilePath != null && !requestedFilePath.isBlank())
        ? List.of(requestedFilePath)
        : List.of();
    return ProjectToolSupport.onProjectEdt(ModalityState.any(), IdeToolConstants.EDT_TIMEOUT_MS, projectPath, projectHints, project ->
        ProjectToolSupport.read(() -> {
          FileDocumentManager fdm = FileDocumentManager.getInstance();
          if (allOpen) {
            return collectAllOpenEditorsProblems(project, fdm, minSeverity, maxItems, startLine, endLine);
          }

          FileEditorManager fem = FileEditorManager.getInstance(project);
          if (requestedFilePath == null || requestedFilePath.isBlank()) {
            Editor editor = fem.getSelectedTextEditor();
            if (editor != null && !editor.isDisposed()) {
              Document doc = editor.getDocument();
              return formatSingleDocumentReport(project, fdm, doc, fdm.getFile(doc), minSeverity, maxItems, startLine, endLine);
            }
            FileEditor selectedFe = fem.getSelectedEditor();
            List<Editor> embedded = EditorContextTools.collectTextEditors(selectedFe);
            if (!embedded.isEmpty()) {
              return readEmbeddedEditorsProblems(project, fdm, embedded, minSeverity, maxItems, startLine, endLine);
            }
            return formatNoActiveTextEditorMessage(project.getName());
          }

          return switch (ProjectToolSupport.resolveOpenFile(project, fem, requestedFilePath)) {
            case ProjectToolSupport.FileLookup.Error(String message) -> message;
            case ProjectToolSupport.FileLookup.Found(VirtualFile vf) -> {
              if (!isFileOpenInAnyEditor(fem, fdm, vf)) {
                yield formatFileNotOpenMessage(project.getName(), vf.getPath());
              }
              Document doc = fdm.getDocument(vf);
              if (doc == null) {
                List<Editor> embedded = collectEmbeddedEditorsForVirtualFile(fem, fdm, vf);
                if (!embedded.isEmpty()) {
                  yield readEmbeddedEditorsProblems(project, fdm, embedded, minSeverity, maxItems, startLine, endLine);
                }
                yield "No text document available for: " + vf.getPath();
              }
              yield formatSingleDocumentReport(project, fdm, doc, vf, minSeverity, maxItems, startLine, endLine);
            }
          };
        })
    );
  }

  private static @NotNull String formatSingleDocumentReport(
      @NotNull Project project,
      @NotNull FileDocumentManager fdm,
      @NotNull Document doc,
      @Nullable VirtualFile vf,
      @NotNull HighlightSeverity minSeverity,
      int maxItems,
      @Nullable Integer startLine,
      @Nullable Integer endLine
  ) {
    String path = vf != null ? vf.getPath() : "(unsaved buffer)";
    boolean unsaved = fdm.isDocumentUnsaved(doc);
    List<EditorProblem> collected = collectDocumentProblems(doc, project, minSeverity, startLine, endLine, true);
    String report = formatProblemsReport(
        project.getName(), project.getBasePath(), path, unsaved, minSeverity.getName(), collected, maxItems, startLine, endLine
    );
    return appendIndexingWarningIfDumb(report, DumbService.isDumb(project));
  }

  private static @NotNull String readEmbeddedEditorsProblems(
      @NotNull Project project,
      @NotNull FileDocumentManager fdm,
      @NotNull List<Editor> embedded,
      @NotNull HighlightSeverity minSeverity,
      int maxItems,
      @Nullable Integer startLine,
      @Nullable Integer endLine
  ) {
    for (Editor pane : embedded) {
      if (pane.getContentComponent().isFocusOwner()) {
        Document doc = pane.getDocument();
        return formatSingleDocumentReport(project, fdm, doc, fdm.getFile(doc), minSeverity, maxItems, startLine, endLine);
      }
    }
    Set<Document> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    List<Document> docs = new ArrayList<>();
    for (Editor pane : embedded) {
      Document doc = pane.getDocument();
      if (seen.add(doc)) {
        docs.add(doc);
      }
    }
    if (docs.size() == 1) {
      Document doc = docs.getFirst();
      return formatSingleDocumentReport(project, fdm, doc, fdm.getFile(doc), minSeverity, maxItems, startLine, endLine);
    }
    List<FileProblemsEntry> entries = new ArrayList<>(docs.size());
    for (Document doc : docs) {
      entries.add(buildFileProblemsEntry(project, fdm, doc, minSeverity, startLine, endLine));
    }
    String report = formatMultiFileProblemsReport(
        project.getName(), project.getBasePath(), "active_diff_or_multipane", minSeverity.getName(), entries, maxItems, startLine, endLine
    );
    return appendIndexingWarningIfDumb(report, DumbService.isDumb(project));
  }

  private static String collectAllOpenEditorsProblems(
      Project project,
      FileDocumentManager fdm,
      HighlightSeverity minSeverity,
      int maxItems,
      @Nullable Integer startLine,
      @Nullable Integer endLine
  ) {
    FileEditorManager fem = FileEditorManager.getInstance(project);
    Editor activeEditor = fem.getSelectedTextEditor();
    Set<Document> seenDocs = Collections.newSetFromMap(new IdentityHashMap<>());
    List<FileProblemsEntry> entries = new ArrayList<>();
    if (activeEditor != null && !activeEditor.isDisposed() && seenDocs.add(activeEditor.getDocument())) {
      entries.add(buildFileProblemsEntry(project, fdm, activeEditor.getDocument(), minSeverity, startLine, endLine));
    } else {
      for (Editor embedded : EditorContextTools.collectTextEditors(fem.getSelectedEditor())) {
        if (seenDocs.add(embedded.getDocument())) {
          entries.add(buildFileProblemsEntry(project, fdm, embedded.getDocument(), minSeverity, startLine, endLine));
        }
      }
    }
    List<Document> otherDocs = new ArrayList<>();
    for (FileEditor fe : fem.getAllEditors()) {
      for (Editor ed : EditorContextTools.collectTextEditors(fe)) {
        Document d = ed.getDocument();
        if (seenDocs.add(d)) {
          otherDocs.add(d);
        }
      }
    }
    otherDocs.sort(Comparator.comparing(d -> {
      VirtualFile f = fdm.getFile(d);
      return f != null ? f.getPath() : "";
    }));
    for (Document d : otherDocs) {
      entries.add(buildFileProblemsEntry(project, fdm, d, minSeverity, startLine, endLine));
    }
    if (entries.isEmpty()) {
      return formatNoOpenTextEditorsMessage(project.getName());
    }
    String report = formatMultiFileProblemsReport(
        project.getName(), project.getBasePath(), "all_open_editors", minSeverity.getName(), entries, maxItems, startLine, endLine
    );
    return appendIndexingWarningIfDumb(report, DumbService.isDumb(project));
  }

  private static FileProblemsEntry buildFileProblemsEntry(
      Project project,
      FileDocumentManager fdm,
      Document doc,
      HighlightSeverity minSeverity,
      @Nullable Integer startLine,
      @Nullable Integer endLine
  ) {
    VirtualFile vf = fdm.getFile(doc);
    String path = vf != null ? vf.getPath() : "(unsaved buffer)";
    boolean unsaved = fdm.isDocumentUnsaved(doc);
    List<EditorProblem> collected = collectDocumentProblems(doc, project, minSeverity, startLine, endLine, true);
    return new FileProblemsEntry(path, unsaved, collected);
  }

  /**
   * Parses a severity filter parameter into the minimum {@link HighlightSeverity} threshold,
   * falling back to {@link HighlightSeverity#WARNING} when {@code requested} is blank or unrecognized.
   * Use {@link #resolveMinSeverity(String)} when invalid values must be rejected.
   *
   * @param requested caller-supplied severity string, or {@code null}
   * @return resolved {@link HighlightSeverity}
   */
  public static @NotNull HighlightSeverity parseMinSeverity(@Nullable String requested) {
    return Objects.requireNonNullElse(resolveMinSeverity(requested), HighlightSeverity.WARNING);
  }

  /**
   * Strictly parses a severity filter parameter into the minimum {@link HighlightSeverity} threshold,
   * defaulting blank input to {@link HighlightSeverity#WARNING} and returning {@code null} for
   * unrecognized values.
   *
   * @param requested caller-supplied severity string, or {@code null}
   * @return resolved {@link HighlightSeverity}, or {@code null} when invalid
   */
  static @Nullable HighlightSeverity resolveMinSeverity(@Nullable String requested) {
    if (requested == null || requested.isBlank()) {
      return HighlightSeverity.WARNING;
    }
    return switch (requested.trim().toLowerCase(Locale.ROOT)) {
      case "error", "errors" -> HighlightSeverity.ERROR;
      case "warning", "warnings" -> HighlightSeverity.WARNING;
      case "all", "weak_warning", "weak-warning", "info" -> HighlightSeverity.WEAK_WARNING;
      default -> null;
    };
  }

  /**
   * Counts deduplicated errors and warnings in {@code doc}, returning zero counts on failure.
   *
   * @param doc     target document
   * @param project owning project
   * @return error and warning counts
   */
  static @NotNull ProblemCounts countDocumentProblems(@NotNull Document doc, @NotNull Project project) {
    try {
      int[] counts = countSeverities(dedupeAndSortProblems(collectDocumentProblems(doc, project, HighlightSeverity.WARNING, null, null, false)));
      return new ProblemCounts(counts[0], counts[1]);
    } catch (Exception e) {
      if (e instanceof ControlFlowException) {
        throw e;
      }
      LOG.debug("Failed to count document highlights", e);
      return new ProblemCounts(0, 0);
    }
  }

  private static @NotNull List<EditorProblem> collectDocumentProblems(
      @NotNull Document doc,
      @NotNull Project project,
      @NotNull HighlightSeverity minSeverity,
      @Nullable Integer filterStartLine,
      @Nullable Integer filterEndLine,
      boolean collectQuickFixes
  ) {
    List<EditorProblem> out = new ArrayList<>();
    int textLen = doc.getTextLength();
    int minLine = filterStartLine != null ? Math.max(1, filterStartLine) : 1;
    int maxLine = filterEndLine != null ? Math.max(minLine, filterEndLine) : Integer.MAX_VALUE;
    DaemonCodeAnalyzerEx.processHighlights(doc, project, minSeverity, 0, textLen, info -> {
      String desc = info.getDescription();
      if (desc == null || desc.isBlank()) {
        return true;
      }
      int startOffset = Math.clamp(info.getStartOffset(), 0, textLen);
      int endOffset = Math.clamp(info.getEndOffset(), startOffset, textLen);
      int startLine;
      int startCol;
      int endLine;
      int endCol;
      if (doc.getLineCount() == 0) {
        startLine = 1;
        startCol = 1;
        endLine = 1;
        endCol = 1;
      } else {
        startLine = doc.getLineNumber(startOffset) + 1;
        startCol = startOffset - doc.getLineStartOffset(startLine - 1) + 1;
        int endLine0 = doc.getLineNumber(endOffset);
        int adjustedEndOffset = endOffset;
        if (endOffset > startOffset && endLine0 > 0 && doc.getLineStartOffset(endLine0) == endOffset) {
          endLine0--;
          adjustedEndOffset = doc.getLineEndOffset(endLine0);
        }
        endLine = Math.max(startLine, endLine0 + 1);
        endCol = Math.max(1, adjustedEndOffset - doc.getLineStartOffset(endLine - 1) + 1);
      }
      if (endLine < minLine || startLine > maxLine) {
        return true;
      }

      HighlightSeverity sev = info.getSeverity();
      String toolId = info.getInspectionToolId();
      String cleanDesc = TextSliceSupport.stripHtml(desc);
      if (cleanDesc.isEmpty()) {
        return true;
      }
      List<String> fixes = collectQuickFixes ? extractQuickFixNames(info) : List.of();
      out.add(new EditorProblem(
          startLine,
          startCol,
          endLine,
          endCol,
          sev.getName(),
          sev.myVal,
          cleanDesc,
          (toolId != null && !toolId.isBlank()) ? toolId : null,
          fixes
      ));
      return true;
    });
    return out;
  }

  private static @NotNull List<String> extractQuickFixNames(@NotNull HighlightInfo info) {
    Set<String> names = new LinkedHashSet<>(3);
    try {
      info.findRegisteredQuickFix((descriptor, range) -> {
        if (descriptor != null) {
          String raw = descriptor.getDisplayName();
          String clean = TextSliceSupport.stripHtml(raw);
          if (!clean.isEmpty()) {
            names.add(clean);
            if (names.size() >= 3) {
              return Boolean.TRUE;
            }
          }
        }
        return null;
      });
    } catch (RuntimeException e) {
      if (e instanceof ControlFlowException) {
        throw e;
      }
    }
    return names.isEmpty() ? List.of() : List.copyOf(names);
  }

  /**
   * Filters {@code problems} to diagnostics overlapping the 1-based line interval
   * {@code [startLine, endLine]}.
   *
   * @param problems  candidate diagnostics
   * @param startLine optional 1-based minimum line
   * @param endLine   optional 1-based maximum line
   * @return filtered diagnostics list
   */
  static @NotNull List<EditorProblem> filterProblemsByLineRange(
      @NotNull List<EditorProblem> problems,
      @Nullable Integer startLine,
      @Nullable Integer endLine
  ) {
    if (startLine == null && endLine == null) {
      return problems;
    }
    int minLine = startLine != null ? Math.max(1, startLine) : 1;
    int maxLine = endLine != null ? Math.max(minLine, endLine) : Integer.MAX_VALUE;
    List<EditorProblem> filtered = new ArrayList<>(problems.size());
    for (EditorProblem p : problems) {
      if (p.endLine() >= minLine && p.line() <= maxLine) {
        filtered.add(p);
      }
    }
    return filtered;
  }

  private static List<EditorProblem> dedupeAndSortProblems(List<EditorProblem> rawProblems) {
    LinkedHashMap<String, EditorProblem> unique = new LinkedHashMap<>();
    for (EditorProblem p : rawProblems) {
      String key = p.line() + ":" + p.column() + ":" + p.endLine() + ":" + p.endColumn() + ":" + p.severity() + ":" + p.description();
      EditorProblem existing = unique.get(key);
      if (existing == null) {
        unique.put(key, p);
      } else {
        String mergedToolId = existing.toolId() != null ? existing.toolId() : p.toolId();
        List<String> mergedFixes = mergeQuickFixes(existing.quickFixes(), p.quickFixes());
        if (!Objects.equals(mergedToolId, existing.toolId()) || !mergedFixes.equals(existing.quickFixes())) {
          unique.put(key, new EditorProblem(
              existing.line(), existing.column(), existing.endLine(), existing.endColumn(),
              existing.severity(), existing.severityRank(), existing.description(), mergedToolId, mergedFixes
          ));
        }
      }
    }
    List<EditorProblem> sorted = new ArrayList<>(unique.values());
    sorted.sort(Comparator.comparingInt(EditorProblem::line)
        .thenComparingInt(EditorProblem::column)
        .thenComparing(Comparator.comparingInt(EditorProblem::severityRank).reversed())
        .thenComparing(EditorProblem::description));
    return sorted;
  }

  private static List<String> mergeQuickFixes(@NotNull List<String> first, @NotNull List<String> second) {
    if (second.isEmpty()) {
      return first;
    }
    if (first.isEmpty()) {
      return second;
    }
    Set<String> combined = new LinkedHashSet<>(first);
    for (String fix : second) {
      if (combined.size() >= 3) {
        break;
      }
      combined.add(fix);
    }
    return List.copyOf(combined);
  }

  private static int[] countSeverities(List<EditorProblem> problems) {
    int errors = 0;
    int warnings = 0;
    int others = 0;
    for (EditorProblem p : problems) {
      if (p.severityRank() >= HighlightSeverity.ERROR.myVal) {
        errors++;
      } else if (p.severityRank() >= HighlightSeverity.WARNING.myVal) {
        warnings++;
      } else {
        others++;
      }
    }
    return new int[]{errors, warnings, others};
  }

  private static void appendFormattedProblemLine(StringBuilder sb, EditorProblem p) {
    sb.append(p.line()).append(':').append(p.column())
        .append(" [").append(p.severity()).append("] ")
        .append(p.description().replace("\r\n", " ").replace('\n', ' ').replace('\r', ' '));
    if (p.toolId() != null) {
      sb.append(" (").append(p.toolId()).append(')');
    }
    if (!p.quickFixes().isEmpty()) {
      sb.append(" [fixes: ").append(String.join(", ", p.quickFixes())).append(']');
    }
  }

  private static void appendProblemsSummary(
      StringBuilder sb,
      String severityFilter,
      @Nullable Integer startLine,
      @Nullable Integer endLine,
      int totalProblems,
      int errors,
      int warnings,
      int others,
      boolean truncated
  ) {
    sb.append("severity_filter: ").append(severityFilter).append('\n');
    if (startLine != null || endLine != null) {
      int minLine = startLine != null ? Math.max(1, startLine) : 1;
      sb.append("line_range: ")
          .append(minLine)
          .append('-')
          .append(endLine != null ? Math.max(minLine, endLine) : "end")
          .append('\n');
    }
    sb.append("total_problems: ").append(totalProblems)
        .append(" (errors=").append(errors)
        .append(", warnings=").append(warnings)
        .append(", other=").append(others).append(")\n");
    sb.append("truncated: ").append(truncated).append('\n');
    sb.append("--- problems ---");
  }

  /**
   * Deduplicates, sorts, counts, and formats diagnostics for a single file into a bounded report.
   *
   * @param projectName    project display name
   * @param filePath       file path
   * @param unsaved        whether the buffer has unsaved edits
   * @param severityFilter active severity filter label
   * @param rawProblems    raw collected diagnostics
   * @param maxItems       maximum number of problem lines to include (clamped to {@code >= 1})
   * @return formatted single-file diagnostics report
   */
  public static @NotNull String formatProblemsReport(
      @NotNull String projectName,
      @NotNull String filePath,
      boolean unsaved,
      @NotNull String severityFilter,
      @NotNull List<EditorProblem> rawProblems,
      int maxItems
  ) {
    return formatProblemsReport(projectName, filePath, unsaved, severityFilter, rawProblems, maxItems, null, null);
  }

  /**
   * Deduplicates, sorts, counts, and formats diagnostics for a single file into a bounded report,
   * optionally annotating an active {@code [startLine, endLine]} line filter.
   *
   * @param projectName    project display name
   * @param filePath       file path
   * @param unsaved        whether the buffer has unsaved edits
   * @param severityFilter active severity filter label
   * @param rawProblems    raw collected diagnostics
   * @param maxItems       maximum number of problem lines to include (clamped to {@code >= 1})
   * @param startLine      optional 1-based minimum diagnostic line filter
   * @param endLine        optional 1-based maximum diagnostic line filter
   * @return formatted single-file diagnostics report
   */
  static @NotNull String formatProblemsReport(
      @NotNull String projectName,
      @NotNull String filePath,
      boolean unsaved,
      @NotNull String severityFilter,
      @NotNull List<EditorProblem> rawProblems,
      int maxItems,
      @Nullable Integer startLine,
      @Nullable Integer endLine
  ) {
    return formatProblemsReport(projectName, null, filePath, unsaved, severityFilter, rawProblems, maxItems, startLine, endLine);
  }

  /**
   * Deduplicates, sorts, counts, and formats diagnostics for a single file into a bounded report,
   * optionally including the project's base path and annotating an active
   * {@code [startLine, endLine]} line filter.
   *
   * @param projectName     project display name
   * @param projectBasePath optional project root path
   * @param filePath        file path
   * @param unsaved         whether the buffer has unsaved edits
   * @param severityFilter  active severity filter label
   * @param rawProblems     raw collected diagnostics
   * @param maxItems        maximum number of problem lines to include (clamped to {@code >= 1})
   * @param startLine       optional 1-based minimum diagnostic line filter
   * @param endLine         optional 1-based maximum diagnostic line filter
   * @return formatted single-file diagnostics report
   */
  static @NotNull String formatProblemsReport(
      @NotNull String projectName,
      @Nullable String projectBasePath,
      @NotNull String filePath,
      boolean unsaved,
      @NotNull String severityFilter,
      @NotNull List<EditorProblem> rawProblems,
      int maxItems,
      @Nullable Integer startLine,
      @Nullable Integer endLine
  ) {
    List<EditorProblem> sorted = dedupeAndSortProblems(rawProblems);
    int[] counts = countSeverities(sorted);

    int limit = Math.max(1, maxItems);
    int shown = Math.min(sorted.size(), limit);

    StringBuilder sb = new StringBuilder();
    ProjectToolSupport.appendProjectHeader(sb, projectName, projectBasePath);
    sb.append("file_path: ").append(filePath).append('\n');
    sb.append("unsaved: ").append(unsaved).append('\n');
    appendProblemsSummary(
        sb, severityFilter, startLine, endLine, sorted.size(), counts[0], counts[1], counts[2], sorted.size() > limit
    );
    if (shown == 0) {
      return sb.append("\n(none)").toString();
    }
    for (int i = 0; i < shown; i++) {
      sb.append('\n');
      appendFormattedProblemLine(sb, sorted.get(i));
    }
    return sb.toString();
  }

  /**
   * Deduplicates, sorts, counts, and formats diagnostics aggregated across multiple open editor
   * files while respecting a shared {@code maxItems} output budget.
   *
   * @param projectName    project display name
   * @param severityFilter active severity filter label
   * @param fileEntries    per-file diagnostic entries
   * @param maxItems       total maximum problem lines across all files (clamped to {@code >= 1})
   * @return formatted multi-file diagnostics report
   */
  public static @NotNull String formatMultiFileProblemsReport(
      @NotNull String projectName,
      @NotNull String severityFilter,
      @NotNull List<FileProblemsEntry> fileEntries,
      int maxItems
  ) {
    return formatMultiFileProblemsReport(projectName, "all_open_editors", severityFilter, fileEntries, maxItems, null, null);
  }

  /**
   * Deduplicates, sorts, counts, and formats diagnostics aggregated across multiple documents
   * with an explicit {@code scope} label while respecting a shared {@code maxItems} budget.
   *
   * @param projectName    project display name
   * @param scope          report scope label (e.g. {@code "all_open_editors"} or {@code "active_diff_or_multipane"})
   * @param severityFilter active severity filter label
   * @param fileEntries    per-file diagnostic entries
   * @param maxItems       total maximum problem lines across all files (clamped to {@code >= 1})
   * @return formatted multi-file diagnostics report
   */
  static @NotNull String formatMultiFileProblemsReport(
      @NotNull String projectName,
      @NotNull String scope,
      @NotNull String severityFilter,
      @NotNull List<FileProblemsEntry> fileEntries,
      int maxItems
  ) {
    return formatMultiFileProblemsReport(projectName, scope, severityFilter, fileEntries, maxItems, null, null);
  }

  /**
   * Deduplicates, sorts, counts, and formats diagnostics aggregated across multiple documents
   * with an explicit {@code scope} label and optional {@code [startLine, endLine]} line filter.
   *
   * @param projectName    project display name
   * @param scope          report scope label
   * @param severityFilter active severity filter label
   * @param fileEntries    per-file diagnostic entries
   * @param maxItems       total maximum problem lines across all files (clamped to {@code >= 1})
   * @param startLine      optional 1-based minimum diagnostic line filter
   * @param endLine        optional 1-based maximum diagnostic line filter
   * @return formatted multi-file diagnostics report
   */
  static @NotNull String formatMultiFileProblemsReport(
      @NotNull String projectName,
      @NotNull String scope,
      @NotNull String severityFilter,
      @NotNull List<FileProblemsEntry> fileEntries,
      int maxItems,
      @Nullable Integer startLine,
      @Nullable Integer endLine
  ) {
    return formatMultiFileProblemsReport(
        projectName, null, scope, severityFilter, fileEntries, maxItems, startLine, endLine
    );
  }

  /**
   * Deduplicates, sorts, counts, and formats diagnostics aggregated across multiple documents
   * with an explicit {@code scope} label, optional project base path, and optional
   * {@code [startLine, endLine]} line filter.
   *
   * @param projectName     project display name
   * @param projectBasePath optional project root path
   * @param scope           report scope label
   * @param severityFilter  active severity filter label
   * @param fileEntries     per-file diagnostic entries
   * @param maxItems        total maximum problem lines across all files (clamped to {@code >= 1})
   * @param startLine       optional 1-based minimum diagnostic line filter
   * @param endLine         optional 1-based maximum diagnostic line filter
   * @return formatted multi-file diagnostics report
   */
  static @NotNull String formatMultiFileProblemsReport(
      @NotNull String projectName,
      @Nullable String projectBasePath,
      @NotNull String scope,
      @NotNull String severityFilter,
      @NotNull List<FileProblemsEntry> fileEntries,
      int maxItems,
      @Nullable Integer startLine,
      @Nullable Integer endLine
  ) {
    record ProcessedFile(String filePath, boolean unsaved, List<EditorProblem> problems) {
    }
    List<ProcessedFile> processed = new ArrayList<>(fileEntries.size());
    int totalProblems = 0;
    int totalErrors = 0;
    int totalWarnings = 0;
    int totalOthers = 0;
    int filesWithProblems = 0;

    for (FileProblemsEntry entry : fileEntries) {
      List<EditorProblem> sorted = dedupeAndSortProblems(entry.problems());
      if (!sorted.isEmpty()) {
        filesWithProblems++;
      }
      int[] counts = countSeverities(sorted);
      totalProblems += sorted.size();
      totalErrors += counts[0];
      totalWarnings += counts[1];
      totalOthers += counts[2];
      processed.add(new ProcessedFile(entry.filePath(), entry.unsaved(), sorted));
    }

    int limit = Math.max(1, maxItems);

    StringBuilder sb = new StringBuilder();
    ProjectToolSupport.appendProjectHeader(sb, projectName, projectBasePath);
    sb.append("scope: ").append(scope).append('\n');
    sb.append("files_inspected: ").append(fileEntries.size()).append('\n');
    sb.append("files_with_problems: ").append(filesWithProblems).append('\n');
    appendProblemsSummary(
        sb, severityFilter, startLine, endLine, totalProblems, totalErrors, totalWarnings, totalOthers, totalProblems > limit
    );
    if (totalProblems == 0) {
      return sb.append("\n(none)").toString();
    }

    int remaining = limit;
    for (ProcessedFile file : processed) {
      if (file.problems().isEmpty()) {
        continue;
      }
      if (remaining <= 0) {
        break;
      }
      sb.append("\n## ").append(file.filePath()).append(" (unsaved=").append(file.unsaved()).append(", count=").append(file.problems().size()).append(')');
      int toShow = Math.min(file.problems().size(), remaining);
      for (int i = 0; i < toShow; i++) {
        sb.append('\n');
        appendFormattedProblemLine(sb, file.problems().get(i));
      }
      remaining -= toShow;
    }
    return sb.toString();
  }

  private static @NotNull List<Editor> collectEmbeddedEditorsForVirtualFile(
      @NotNull FileEditorManager fem,
      @NotNull FileDocumentManager fdm,
      @NotNull VirtualFile vf
  ) {
    List<Editor> result = new ArrayList<>();
    FileEditor selectedForFile = fem.getSelectedEditor(vf);
    collectMatchingEditors(selectedForFile, fdm, vf, result);
    if (result.isEmpty()) {
      for (FileEditor fe : fem.getEditors(vf)) {
        collectMatchingEditors(fe, fdm, vf, result);
        if (!result.isEmpty()) {
          break;
        }
      }
    }
    if (result.isEmpty()) {
      collectMatchingEditors(EditorContextTools.findEmbeddedEditorForFile(fem, fdm, vf), fdm, vf, result);
    }
    return result;
  }

  private static void collectMatchingEditors(
      @Nullable FileEditor fe,
      @NotNull FileDocumentManager fdm,
      @NotNull VirtualFile vf,
      @NotNull List<Editor> out
  ) {
    for (Editor ed : EditorContextTools.collectTextEditors(fe)) {
      if (vf.equals(fdm.getFile(ed.getDocument()))) {
        out.add(ed);
      }
    }
  }

  private static boolean isFileOpenInAnyEditor(
      @NotNull FileEditorManager fem,
      @NotNull FileDocumentManager fdm,
      @NotNull VirtualFile vf
  ) {
    return fem.isFileOpen(vf) || EditorContextTools.findEmbeddedEditorForFile(fem, fdm, vf) != null;
  }

  /**
   * Appends a {@code dumb_mode=true} advisory note to {@code report} when IDE indexing is active.
   *
   * @param report   formatted diagnostics report
   * @param indexing {@code true} when {@link DumbService#isDumb(Project)} is active
   * @return original report or report with indexing warning appended
   */
  static @NotNull String appendIndexingWarningIfDumb(@NotNull String report, boolean indexing) {
    if (!indexing) {
      return report;
    }
    return report + "\nnote: IDE is currently indexing (dumb_mode=true); diagnostics may be incomplete. Check ide_get_ide_status.";
  }

  /**
   * Formats the empty-state message when no active text editor exists, including fallback hints.
   *
   * @param projectName resolved project display name
   * @return formatted informational message
   */
  static @NotNull String formatNoActiveTextEditorMessage(@NotNull String projectName) {
    return "No active text editor in project '" + projectName
        + "' right now. Pass file_path to inspect a specific file or all_open=true.\n"
        + "hint: If no editor is open, check ide_get_project_selection, ide_get_last_build_output, or JetBrains' get_file_problems.";
  }

  /**
   * Formats the empty-state message when {@code all_open=true} finds no open text editors,
   * including fallback hints.
   *
   * @param projectName resolved project display name
   * @return formatted informational message
   */
  static @NotNull String formatNoOpenTextEditorsMessage(@NotNull String projectName) {
    return "No open text editors in project '" + projectName + "' right now.\n"
        + "hint: Check ide_get_project_selection for selected files/modules, ide_get_last_build_output for compile errors, or JetBrains' get_file_problems for closed files.";
  }

  /**
   * Formats the operational error message when a requested {@code file_path} is not open in an
   * editor tab, pointing to {@code ide_navigate_to} and {@code get_file_problems}.
   *
   * @param projectName resolved project display name
   * @param filePath    resolved path of the closed file
   * @return formatted operational error message
   */
  static @NotNull String formatFileNotOpenMessage(@NotNull String projectName, @NotNull String filePath) {
    return "File is not open in an editor tab in project '" + projectName + "': "
        + filePath + ". Open it with ide_navigate_to first to inspect live editor problems, or use JetBrains' get_file_problems for closed files.";
  }
}
