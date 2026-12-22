package org.xutil.aicli.service.tools;

import org.junit.jupiter.api.*;
import org.xutil.aicli.vcs.VcsPlatformBridge.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link VcsDiffTools} unified diff construction, source validation, and bounding.
 */
class VcsDiffToolsTest {

  /**
   * Verifies diff source normalization and effective source resolution accept valid values and reject unknown ones.
   */
  @Test
  void normalizeDiffSourceAcceptsSupportedValuesAndRejectsUnknown() {
    assertEquals("auto", VcsDiffTools.normalizeDiffSource(null));
    assertEquals("auto", VcsDiffTools.normalizeDiffSource("  "));
    assertEquals("active_diff", VcsDiffTools.normalizeDiffSource(" ACTIVE_DIFF "));
    assertEquals("selection", VcsDiffTools.normalizeDiffSource("selection"));
    assertEquals("commit", VcsDiffTools.normalizeDiffSource("Commit"));
    assertEquals("changelist", VcsDiffTools.normalizeDiffSource("changelist"));
    assertEquals("working_tree", VcsDiffTools.normalizeDiffSource("working_tree"));
    assertNull(VcsDiffTools.normalizeDiffSource("stash"));

    assertEquals("changelist", VcsDiffTools.resolveEffectiveSource("auto", "Feature"));
    assertEquals("auto", VcsDiffTools.resolveEffectiveSource("auto", "  "));
    assertEquals("commit", VcsDiffTools.resolveEffectiveSource("commit", "Feature"));
  }

  /**
   * Verifies unified diff generation produces minimal hunks, handles EOF newline markers, and skips identical inputs.
   */
  @Test
  void buildUnifiedDiffProducesMinimalHunksAndHandlesIdenticalInputs() {
    assertEquals("", VcsDiffTools.buildUnifiedDiff("a.txt", "a.txt", "one\ntwo\n", "one\ntwo\n", 3));

    String eofDiff = VcsDiffTools.buildUnifiedDiff("a.txt", "a.txt", "one\ntwo\n", "one\ntwo", 3);
    assertTrue(eofDiff.contains("\\ No newline at end of file"));
    assertTrue(eofDiff.contains("@@ -2,1 +2,1 @@\n-two\n+two\n\\ No newline at end of file"));

    String before = "line1\nline2\nline3\nline4\nline5\nline6\nline7\nline8\nline9\nline10\n";
    String after = "line1\nline2-edited\nline3\nline4\nline5\nline6\nline7\nline8\nadded\nline9\nline10\n";
    String diff = VcsDiffTools.buildUnifiedDiff("src/Demo.java", "src/Demo.java", before, after, 1);

    assertTrue(diff.startsWith("--- a/src/Demo.java\n+++ b/src/Demo.java\n"));
    assertTrue(diff.contains("@@ -1,3 +1,3 @@\n line1\n-line2\n+line2-edited\n line3"));
    assertTrue(diff.contains("@@ -8,2 +8,3 @@\n line8\n+added\n line9"));
    assertFalse(diff.contains("line5"));
    assertFalse(diff.contains("line10"));
  }

  /**
   * Verifies VCS diff report formatting handles empty outputs and bounds displayed lines and characters.
   */
  @Test
  void formatVcsDiffReportBoundsLinesAndCharacters() {
    String header = "ide: IntelliJ IDEA\nproject_name: Demo\n";
    String empty = VcsDiffTools.formatVcsDiffReport(
        header,
        VcsDiffOutput.empty("commit", "Default"),
        "src/main",
        50,
        10_000
    );
    assertTrue(empty.contains("source: commit\nchangelist: Default\nfile_filter: src/main\nfiles_changed: 0\nlines_shown: 0\ntruncated: false\n(no changes found)"));
    assertTrue(empty.contains("Try source=\"working_tree\", omit file_path"));

    String workingTreeEmpty = VcsDiffTools.formatVcsDiffReport(
        header,
        VcsDiffOutput.empty("working_tree", null),
        null,
        50,
        10_000
    );
    assertFalse(workingTreeEmpty.contains("Try source=\"working_tree\""));
    assertTrue(workingTreeEmpty.contains("git diff / git show"));

    String longDiff = "--- a/Foo.java\n+++ b/Foo.java\n@@ -1,3 +1,3 @@\n-old1\n+new1\n-old2\n+new2\n";
    String lineTruncated = VcsDiffTools.formatVcsDiffReport(
        header,
        new VcsDiffOutput("working_tree", null, 1, longDiff, null),
        null,
        4,
        10_000
    );
    assertTrue(lineTruncated.contains("files_changed: 1\nlines_shown: 4\ntruncated: true\n--- diff ---\n"));
    assertFalse(lineTruncated.contains("+new1"));

    VcsDiffTools.BoundedDiff charBounded = VcsDiffTools.boundDiffLines("abcdef\nghijkl", 10, 8);
    assertTrue(charBounded.truncated());
    assertEquals(1, charBounded.linesShown());
    assertEquals("abcdef", charBounded.text());

    String blankContextPreserved = VcsDiffTools.formatVcsDiffReport(
        header,
        new VcsDiffOutput("active_diff", null, 1, "--- a/Foo.java\n+++ b/Foo.java\n@@ -1,2 +1,2 @@\n-old\n+new\n \n", null),
        "src/Ignored.java",
        50,
        10_000
    );
    assertFalse(blankContextPreserved.contains("file_filter:"));
    assertTrue(blankContextPreserved.endsWith("\n "));
  }

  /**
   * Verifies single-pane unified diff file counting across {@code diff --git}, {@code Index:},
   * bare unified headers, empty text, and plain single-pane text.
   */
  @Test
  void countUnifiedDiffFilesDetectsGitIndexAndUnifiedHeaders() {
    assertEquals(0, VcsDiffTools.countUnifiedDiffFiles(""));
    assertEquals(1, VcsDiffTools.countUnifiedDiffFiles("plain single-pane content"));

    String gitMulti = "diff --git a/A.java b/A.java\r\n--- a/A.java\r\n+++ b/A.java\r\n@@ -1 +1 @@\r\n-a\r\n+b\r\n"
        + "diff --git a/B.java b/B.java\n--- a/B.java\n+++ b/B.java\n@@ -1 +1 @@\n-c\n+d";
    assertEquals(2, VcsDiffTools.countUnifiedDiffFiles(gitMulti));

    String indexMulti = "Index: src/A.java\n===================================================================\n"
        + "--- a/src/A.java\n+++ b/src/A.java\n"
        + "Index: src/B.java\n---\n--- a/src/B.java\n+++ b/src/B.java";
    assertEquals(2, VcsDiffTools.countUnifiedDiffFiles(indexMulti));

    String unifiedOnlyMulti = "--- a/One.txt\n+++ b/One.txt\n@@ -1 +1 @@\n-x\n+y\n"
        + "--- a/Two.txt\n+++ b/Two.txt\n@@ -1 +1 @@\n-1\n+2";
    assertEquals(2, VcsDiffTools.countUnifiedDiffFiles(unifiedOnlyMulti));

    // Hunk body lines starting with "--- " / "+++ " must not be counted as extra file headers.
    String bareWithDashPlusBody = "--- a/Doc.md\n+++ b/Doc.md\n@@ -1,2 +1,2 @@\n--- old heading\n+++ new heading\n context";
    assertEquals(1, VcsDiffTools.countUnifiedDiffFiles(bareWithDashPlusBody));
  }

  /**
   * Verifies {@code buildUnifiedDiff} emits {@code \ No newline at end of file} when changed or
   * trailing lines differ in final newline presence.
   */
  @Test
  void buildUnifiedDiffEmitsNoNewlineMarkerWhenLinesDiffer() {
    String changedLast = VcsDiffTools.buildUnifiedDiff("a.txt", "b.txt", "foo\nbar", "foo\nbaz\n", 1);
    assertTrue(changedLast.contains("-bar\n\\ No newline at end of file"), changedLast);
    assertFalse(changedLast.contains("+baz\n\\ No newline at end of file"), changedLast);

    String sameLastDiffNewline = VcsDiffTools.buildUnifiedDiff("a.txt", "b.txt", "one\nend", "two\nend\n", 1);
    assertTrue(sameLastDiffNewline.contains("-end\n\\ No newline at end of file"), sameLastDiffNewline);
    assertTrue(sameLastDiffNewline.contains("\n+end"), sameLastDiffNewline);
  }
}
