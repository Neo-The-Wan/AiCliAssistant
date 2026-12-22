package org.xutil.aicli.service.tools;

import com.intellij.lang.annotation.*;
import org.junit.jupiter.api.*;
import org.xutil.aicli.service.tools.EditorDiagnosticsTools.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link EditorDiagnosticsTools}.
 */
class EditorDiagnosticsToolsTest {

  /**
   * Verifies multi-file report aggregation, shared {@code maxItems} budget, and empty-file skipping.
   */
  @Test
  void formatMultiFileProblemsReportRespectsSharedBudget() {
    FileProblemsEntry f1 = new FileProblemsEntry("/proj/A.java", true, List.of(
        new EditorProblem(1, 1, 1, 2, "ERROR", HighlightSeverity.ERROR.myVal, "Err A1", null),
        new EditorProblem(3, 1, 3, 2, "WARNING", HighlightSeverity.WARNING.myVal, "Warn A2", null)
    ));
    FileProblemsEntry f2 = new FileProblemsEntry("/proj/Clean.java", false, List.of());
    FileProblemsEntry f3 = new FileProblemsEntry("/proj/B.java", false, List.of(
        new EditorProblem(5, 2, 5, 4, "ERROR", HighlightSeverity.ERROR.myVal, "Err B1", "InspB")
    ));

    String report = EditorDiagnosticsTools.formatMultiFileProblemsReport(
        "Demo", "WARNING", List.of(f1, f2, f3), 2);

    assertTrue(report.contains("scope: all_open_editors"));
    assertTrue(report.contains("files_inspected: 3"));
    assertTrue(report.contains("files_with_problems: 2"));
    assertTrue(report.contains("total_problems: 3 (errors=2, warnings=1, other=0)"));
    assertTrue(report.contains("truncated: true"));
    assertTrue(report.contains("## /proj/A.java (unsaved=true, count=2)"));
    assertFalse(report.contains("Clean.java"));
    assertFalse(report.contains("## /proj/B.java"));

    String noProblems = EditorDiagnosticsTools.formatMultiFileProblemsReport(
        "Demo", "WARNING", List.of(f2), 10);
    assertTrue(noProblems.endsWith("--- problems ---\n(none)"));

    String diffScopeReport = EditorDiagnosticsTools.formatMultiFileProblemsReport(
        "Demo", "active_diff_or_multipane", "WARNING", List.of(f1, f3), 10);
    assertTrue(diffScopeReport.contains("scope: active_diff_or_multipane"));
    assertTrue(diffScopeReport.contains("files_inspected: 2"));
    assertTrue(diffScopeReport.contains("## /proj/B.java"));
  }

  /**
   * Verifies single-file report deduplication, sorting, newline sanitization, counts, and truncation.
   */
  @Test
  void formatProblemsReportDeduplicatesSortsAndTruncates() {
    List<EditorProblem> raw = List.of(
        new EditorProblem(10, 5, 10, 9, "WARNING", HighlightSeverity.WARNING.myVal, "Unused\nvar", "UnusedSymbol"),
        new EditorProblem(10, 5, 10, 9, "WARNING", HighlightSeverity.WARNING.myVal, "Unused\nvar", "UnusedSymbol"),
        new EditorProblem(2, 1, 2, 8, "ERROR", HighlightSeverity.ERROR.myVal, "Syntax\r\nerror", null, List.of("Insert semicolon")),
        new EditorProblem(2, 1, 2, 8, "WEAK WARNING", HighlightSeverity.WEAK_WARNING.myVal, "Style hint", "Style")
    );

    String report = EditorDiagnosticsTools.formatProblemsReport(
        "Demo", "/work/demo", "/proj/Main.java", true, "WEAK WARNING", raw, 2, null, null);

    assertTrue(report.contains("project_name: Demo"));
    assertTrue(report.contains("project_base_path: /work/demo"));
    assertTrue(report.contains("file_path: /proj/Main.java"));
    assertTrue(report.contains("unsaved: true"));
    assertTrue(report.contains("total_problems: 3 (errors=1, warnings=1, other=1)"));
    assertTrue(report.contains("truncated: true"));
    assertTrue(report.contains("2:1 [ERROR] Syntax error [fixes: Insert semicolon]"));
    assertTrue(report.contains("2:1 [WEAK WARNING] Style hint (Style)"));
    assertFalse(report.contains("Unused var"));

    String emptyReport = EditorDiagnosticsTools.formatProblemsReport(
        "Demo", "/proj/Clean.java", false, "WARNING", List.of(), 10);
    assertTrue(emptyReport.endsWith("--- problems ---\n(none)"));
  }

  /**
   * Verifies severity string parsing defaults and case-insensitive aliases.
   */
  @Test
  void parseMinSeverity() {
    assertEquals(HighlightSeverity.WARNING, EditorDiagnosticsTools.parseMinSeverity(null));
    assertEquals(HighlightSeverity.WARNING, EditorDiagnosticsTools.parseMinSeverity("  "));
    assertEquals(HighlightSeverity.WARNING, EditorDiagnosticsTools.parseMinSeverity("unknown"));
    assertEquals(HighlightSeverity.ERROR, EditorDiagnosticsTools.parseMinSeverity("ERROR"));
    assertEquals(HighlightSeverity.ERROR, EditorDiagnosticsTools.parseMinSeverity("errors"));
    assertEquals(HighlightSeverity.WARNING, EditorDiagnosticsTools.parseMinSeverity("warnings"));
    assertEquals(HighlightSeverity.WEAK_WARNING, EditorDiagnosticsTools.parseMinSeverity("all"));
    assertEquals(HighlightSeverity.WEAK_WARNING, EditorDiagnosticsTools.parseMinSeverity("weak_warning"));
    assertEquals(HighlightSeverity.WEAK_WARNING, EditorDiagnosticsTools.parseMinSeverity("info"));

    assertNull(EditorDiagnosticsTools.resolveMinSeverity("unknown"));
    assertEquals(HighlightSeverity.WARNING, EditorDiagnosticsTools.resolveMinSeverity(null));
    assertEquals(HighlightSeverity.WARNING, EditorDiagnosticsTools.resolveMinSeverity("warnings"));
    assertEquals(
        "Invalid parameter 'severity': expected 'error', 'warning', or 'all'.",
        EditorDiagnosticsTools.readEditorProblems(null, null, "invalid", 10, false)
    );
  }

  /**
   * Verifies line-range problem filtering and {@code line_range} summary header output.
   */
  @Test
  void filterProblemsByLineRangeAndHeader() {
    List<EditorProblem> raw = List.of(
        new EditorProblem(2, 1, 2, 5, "ERROR", HighlightSeverity.ERROR.myVal, "Early", null),
        new EditorProblem(8, 1, 12, 5, "WARNING", HighlightSeverity.WARNING.myVal, "Spanning", null),
        new EditorProblem(25, 1, 25, 3, "ERROR", HighlightSeverity.ERROR.myVal, "Late", null)
    );
    List<EditorProblem> filtered = EditorDiagnosticsTools.filterProblemsByLineRange(raw, 10, 20);
    assertEquals(1, filtered.size());
    assertEquals("Spanning", filtered.getFirst().description());

    String ranged = EditorDiagnosticsTools.formatProblemsReport(
        "Demo", "/proj/Main.java", false, "WARNING", filtered, 10, 10, 20);
    assertTrue(ranged.contains("line_range: 10-20\n"));
    assertTrue(ranged.contains("8:1 [WARNING] Spanning"));

    String clampedEnd = EditorDiagnosticsTools.formatProblemsReport(
        "Demo", "/proj/Main.java", false, "WARNING", List.of(), 10, null, 0);
    assertTrue(clampedEnd.contains("line_range: 1-1\n"));
  }

  /**
   * Verifies duplicate diagnostics merge {@code toolId} and {@code quickFixes} without dropping existing metadata.
   */
  @Test
  void duplicateDiagnosticsMergeToolIdAndQuickFixes() {
    List<EditorProblem> duplicates = List.of(
        new EditorProblem(4, 2, 4, 10, "WARNING", HighlightSeverity.WARNING.myVal, "Unused import", "UnusedImport", List.of()),
        new EditorProblem(4, 2, 4, 10, "WARNING", HighlightSeverity.WARNING.myVal, "Unused import", null, List.of("Optimize imports"))
    );
    String report = EditorDiagnosticsTools.formatProblemsReport(
        "Demo", "/proj/Main.java", false, "WARNING", duplicates, 10);
    assertTrue(report.contains("total_problems: 1 "));
    assertTrue(report.contains("(UnusedImport)"));
    assertTrue(report.contains("[fixes: Optimize imports]"));
  }

  /**
   * Verifies empty-editor fallback hints and {@code dumb_mode} indexing warning annotations.
   */
  @Test
  void fallbackHintsAndIndexingWarningAreFormatted() {
    String noActive = EditorDiagnosticsTools.formatNoActiveTextEditorMessage("Demo");
    assertTrue(noActive.startsWith("No active text editor in project 'Demo' right now."));
    assertTrue(noActive.contains("ide_get_project_selection"));
    assertTrue(noActive.contains("ide_get_last_build_output"));

    String noOpen = EditorDiagnosticsTools.formatNoOpenTextEditorsMessage("Demo");
    assertTrue(noOpen.startsWith("No open text editors in project 'Demo' right now."));
    assertTrue(noOpen.contains("ide_get_project_selection"));
    assertTrue(noOpen.contains("get_file_problems"));

    String notOpen = EditorDiagnosticsTools.formatFileNotOpenMessage("Demo", "/proj/A.java");
    assertTrue(notOpen.startsWith("File is not open in an editor tab in project 'Demo': /proj/A.java."));
    assertTrue(notOpen.contains("get_file_problems"));

    String clean = "total_problems: 0 (errors=0, warnings=0, other=0)\ntruncated: false\n--- problems ---\n(none)";
    assertEquals(clean, EditorDiagnosticsTools.appendIndexingWarningIfDumb(clean, false));
    String duringIndexing = EditorDiagnosticsTools.appendIndexingWarningIfDumb(clean, true);
    assertTrue(duringIndexing.contains("dumb_mode=true"));
    assertTrue(duringIndexing.contains("ide_get_ide_status"));
  }
}
