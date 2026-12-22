package org.xutil.aicli.service.tools;

import com.intellij.openapi.editor.impl.*;
import org.junit.jupiter.api.*;
import org.xutil.aicli.service.tools.TextSliceSupport.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link TextSliceSupport}.
 */
class TextSliceSupportTest {

  /**
   * Verifies combining multiple text tails deduplicates identical excerpts and preserves distinct ones.
   */
  @Test
  void combineTextTailsDeduplicatesAndCombines() {
    assertNull(TextSliceSupport.combineTextTails(List.of("", ""), 10, 1000));

    LineSlice deduped = TextSliceSupport.combineTextTails(
        List.of("line1\nline2", "line1\nline2"), 10, 1000);
    assertNotNull(deduped);
    assertEquals("line1\nline2", deduped.content());
    assertFalse(deduped.truncated());

    LineSlice combined = TextSliceSupport.combineTextTails(
        List.of("a1\na2\na3", "b1\nb2\nb3"), 3, 1000);
    assertNotNull(combined);
    assertTrue(combined.truncated());
    assertEquals(6, combined.totalLines());
    assertTrue(combined.content().contains("b2"));
    assertTrue(combined.content().contains("b3"));

    LineSlice charTruncatedSources = TextSliceSupport.combineTextTails(
        List.of("1234567890", "abcdefghij"), 10, 5);
    assertNotNull(charTruncatedSources);
    assertTrue(charTruncatedSources.truncated());
    assertTrue(charTruncatedSources.content().contains("... [truncated"));
    assertTrue(charTruncatedSources.content().contains("of 20 chars]"));
    assertEquals(1, charTruncatedSources.content().split("\\.\\.\\. \\[truncated", -1).length - 1);

    LineSlice lineAndCharTruncatedSources = TextSliceSupport.combineTextTails(
        List.of("11111\n22222\n33333", "aaaaa\nbbbbb\nccccc"), 2, 5);
    assertNotNull(lineAndCharTruncatedSources);
    assertTrue(lineAndCharTruncatedSources.truncated());
    assertTrue(lineAndCharTruncatedSources.content().contains("of 34 chars]"));

    // If a surrogate trim causes one source to shrink below maxChars while truncated, marker must still appear.
    LineSlice surrogateCharTruncated = TextSliceSupport.combineTextTails(
        List.of("\uD83D\uDE00X", "Z"), 10, 2);
    assertNotNull(surrogateCharTruncated);
    assertTrue(surrogateCharTruncated.truncated());
    assertTrue(surrogateCharTruncated.content().contains("... [truncated"));

    // Distinct buffers whose trailing excerpts match must not collapse to a single source.
    LineSlice distinctHeadsSameTail = TextSliceSupport.combineTextTails(
        List.of("job-1\nDONE\nexit 0", "job-2\nDONE\nexit 0"), 2, 1000);
    assertNotNull(distinctHeadsSameTail);
    assertTrue(distinctHeadsSameTail.truncated());
    assertEquals(6, distinctHeadsSameTail.totalLines());

    // When character truncation drops earlier lines from the combined tail, startLine reflects retained lines.
    assertEquals(2, charTruncatedSources.startLine());
    assertEquals(2, charTruncatedSources.endLine());
    assertEquals(6, lineAndCharTruncatedSources.startLine());
    assertEquals(6, lineAndCharTruncatedSources.endLine());
  }

  /**
   * Verifies centered window slicing, full-file mode, edge clamping, and character limits.
   */
  @Test
  void sliceWindowCentersAroundFocusAndHandlesBounds() {
    LineSlice emptySlice = TextSliceSupport.sliceWindow("", 1, 1, 10, false);
    assertEquals("", emptySlice.content());
    assertEquals(0, emptySlice.startLine());
    assertEquals(0, emptySlice.endLine());
    assertEquals(0, emptySlice.totalLines());
    assertFalse(emptySlice.truncated());

    String tenLines = "L1\nL2\nL3\nL4\nL5\nL6\nL7\nL8\nL9\nL10";

    LineSlice middle = TextSliceSupport.sliceWindow(tenLines, 5, 6, 4, false);
    assertEquals(3, middle.startLine());
    assertEquals(6, middle.endLine());
    assertEquals(10, middle.totalLines());
    assertTrue(middle.truncated());
    assertEquals("L3\nL4\nL5\nL6", middle.content());

    LineSlice nearEnd = TextSliceSupport.sliceWindow(tenLines, 10, 10, 4, false);
    assertEquals(7, nearEnd.startLine());
    assertEquals(10, nearEnd.endLine());
    assertEquals("L7\nL8\nL9\nL10", nearEnd.content());

    LineSlice fullSlice = TextSliceSupport.sliceWindow(tenLines, 5, 5, 2, true);
    assertEquals(1, fullSlice.startLine());
    assertEquals(10, fullSlice.endLine());
    assertFalse(fullSlice.truncated());
    assertEquals(tenLines, fullSlice.content());

    LineSlice charCapped = TextSliceSupport.sliceWindow("abcdefghij", 1, 1, 10, true, 4);
    assertTrue(charCapped.truncated());
    assertTrue(charCapped.content().startsWith("abcd\n... [truncated at 4 of 10 chars]"));

    LineSlice nonPositiveMaxLines = TextSliceSupport.sliceWindow(tenLines, 5, 5, 0, false);
    assertEquals(5, nonPositiveMaxLines.startLine());
    assertEquals(5, nonPositiveMaxLines.endLine());
    assertEquals("L5", nonPositiveMaxLines.content());
  }

  /**
   * Verifies line indexing and CRLF/CR normalization in {@link StringLineSource}.
   */
  @Test
  void stringLineSourceNormalizesLineEndings() {
    StringLineSource empty = new StringLineSource("");
    assertEquals(0, empty.lineCount());
    assertEquals(0, empty.textLength());

    StringLineSource mixed = new StringLineSource("one\r\ntwo\rthree\n");
    assertEquals(4, mixed.lineCount());
    assertEquals("one", mixed.getText(mixed.lineStartOffset(0), mixed.lineEndOffset(0)));
    assertEquals("two", mixed.getText(mixed.lineStartOffset(1), mixed.lineEndOffset(1)));
    assertEquals("three", mixed.getText(mixed.lineStartOffset(2), mixed.lineEndOffset(2)));
    assertEquals("", mixed.getText(mixed.lineStartOffset(3), mixed.lineEndOffset(3)));
  }

  /**
   * Verifies HTML tag removal, entity decoding, and whitespace collapsing.
   */
  @Test
  void stripHtmlCleansTagsAndEntities() {
    assertEquals("", TextSliceSupport.stripHtml(null));
    assertEquals("", TextSliceSupport.stripHtml("   "));
    assertEquals(
        "Hello <world> & \"friends\" 'ok' &lt;not-a-tag&gt;",
        TextSliceSupport.stripHtml("<p>Hello&nbsp;<b>&lt;world&gt;</b> &amp; &quot;friends&quot; &#39;ok&#39; &amp;lt;not-a-tag&amp;gt;</p>")
    );
    assertEquals("It's fine", TextSliceSupport.stripHtml("It&apos;s fine"));
    assertEquals(
        "Expected List<String> where a < b && c > d — ok …",
        TextSliceSupport.stripHtml("Expected List<String> <!-- c -->where a < b && c > d &mdash; <b>ok</b>&hellip;")
    );
    assertEquals(
        "Expected Supplier<S> but found Box<B>",
        TextSliceSupport.stripHtml("Expected Supplier<S> but found Box<B>")
    );
  }

  /**
   * Verifies ellipsis truncation and document line-bounds calculation.
   */
  @Test
  void truncateWithEllipsisAndOffsetRangeToLineBounds() {
    String emojiBoundary = "AB\uD83D\uDE00Z";
    assertEquals("AB…", TextSliceSupport.truncateWithEllipsis(emojiBoundary, 4));
    assertEquals(emojiBoundary, TextSliceSupport.truncateWithEllipsis(emojiBoundary, 5));

    DocumentImpl doc = new DocumentImpl("line1\nline2\nline3");
    // Selection ending exactly at column 1 of line 2 covers only line 1.
    assertArrayEquals(new int[]{1, 1}, TextSliceSupport.offsetRangeToLineBounds(doc, 0, doc.getLineStartOffset(1)));
    assertArrayEquals(new int[]{1, 2}, TextSliceSupport.offsetRangeToLineBounds(doc, 0, doc.getLineStartOffset(1) + 1));
    assertArrayEquals(new int[]{1, 1}, TextSliceSupport.offsetRangeToLineBounds(new DocumentImpl(""), 0, 0));
  }

  /**
   * Verifies trailing-line slicing and character truncation including UTF-16 surrogate pair safety.
   */
  @Test
  void tailLinesAndTruncateCharsPreserveSurrogatePairs() {
    LineSlice tail = TextSliceSupport.tailLines("a\nb\nc\nd\ne", 2);
    assertEquals(4, tail.startLine());
    assertEquals(5, tail.endLine());
    assertEquals(5, tail.totalLines());
    assertTrue(tail.truncated());
    assertEquals("d\ne", tail.content());

    LineSlice tailMinClamp = TextSliceSupport.tailLines("a\nb\nc", 0);
    assertEquals(3, tailMinClamp.startLine());
    assertEquals(3, tailMinClamp.endLine());
    assertEquals("c", tailMinClamp.content());

    // Supplementary code point (2 UTF-16 code units) right on the cut boundary must not leave an orphan surrogate.
    String textWithEmoji = "A\uD83D\uDE00Z";
    String headCut = TextSliceSupport.truncateChars(textWithEmoji, 2, false);
    assertTrue(headCut.startsWith("A\n... [truncated at 2 of 4 chars]"));

    String tailCut = TextSliceSupport.truncateChars(textWithEmoji, 2, true);
    assertTrue(tailCut.endsWith("\nZ"));
  }

  /**
   * Verifies explicit {@code startLine}/{@code endLine} pagination and regex/literal line filtering.
   */
  @Test
  void sliceWindowRangeAndFilterTextLines() {
    String text = "line1\nINFO start\nERROR boom\nline4\nfoo[bar\nError second\nline7";

    LineSlice paged = TextSliceSupport.sliceWindowRange(text, 2, 4, 10, false, 1000);
    assertEquals(2, paged.startLine());
    assertEquals(4, paged.endLine());
    assertEquals(7, paged.totalLines());
    assertTrue(paged.truncated());
    assertEquals("INFO start\nERROR boom\nline4", paged.content());

    LineSlice capped = TextSliceSupport.sliceWindowRange(text, 2, null, 2, false, 1000);
    assertEquals(2, capped.startLine());
    assertEquals(3, capped.endLine());
    assertEquals("INFO start\nERROR boom", capped.content());

    LineSlice beyondEof = TextSliceSupport.sliceWindowRange(text, 99, null, 10, false, 1000);
    assertEquals("", beyondEof.content());
    assertEquals(0, beyondEof.startLine());
    assertEquals(0, beyondEof.endLine());
    assertEquals(7, beyondEof.totalLines());
    assertFalse(beyondEof.truncated());

    FilteredLinesResult regexFiltered = TextSliceSupport.filterTextLines(text, "error|info", 2, 1000);
    assertNotNull(regexFiltered);
    assertEquals(3, regexFiltered.matchedLines());
    assertEquals(2, regexFiltered.shownLines());
    assertEquals(7, regexFiltered.totalLines());
    assertTrue(regexFiltered.truncated());
    assertEquals("L3: ERROR boom\nL6: Error second", regexFiltered.content());

    // Invalid regex syntax falls back cleanly to literal case-insensitive substring matching.
    FilteredLinesResult literalFallback = TextSliceSupport.filterTextLines(text, "FOO[BAR", 10, 1000);
    assertNotNull(literalFallback);
    assertEquals(1, literalFallback.matchedLines());
    assertEquals("L5: foo[bar", literalFallback.content());

    FilteredLinesResult noMatch = TextSliceSupport.filterTextLines(text, "nonexistent", 10, 1000);
    assertNotNull(noMatch);
    assertEquals(0, noMatch.matchedLines());
    assertFalse(noMatch.truncated());

    // When maxChars drops earlier matched lines, shownLines must reflect only the retained lines.
    FilteredLinesResult charTruncatedFilter = TextSliceSupport.filterTextLines(
        "ERR first-long-line\nERR second-long-line\nERR third", "ERR", 10, 14);
    assertNotNull(charTruncatedFilter);
    assertEquals(3, charTruncatedFilter.matchedLines());
    assertEquals(1, charTruncatedFilter.shownLines());
    assertTrue(charTruncatedFilter.truncated());

    // Distinct logs ending with trailing newline and matching length/line-count must not collide.
    FilteredLinesResult distinctTrailingNl = TextSliceSupport.filterSourceLines(
        List.of(
            new TextSliceSupport.StringLineSource("ERR alpha\n"),
            new TextSliceSupport.StringLineSource("ERR omega\n")
        ),
        "ERR",
        10,
        1000
    );
    assertNotNull(distinctTrailingNl);
    assertEquals(2, distinctTrailingNl.matchedLines());

    // Distinct multi-line logs sharing identical first/last lines, length, and line count must not collide.
    FilteredLinesResult distinctMiddleLine = TextSliceSupport.filterSourceLines(
        List.of(
            new TextSliceSupport.StringLineSource("START\nERR alpha\nEND"),
            new TextSliceSupport.StringLineSource("START\nERR omega\nEND")
        ),
        "ERR",
        10,
        1000
    );
    assertNotNull(distinctMiddleLine);
    assertEquals(2, distinctMiddleLine.matchedLines());

    // 4-line logs matching at lines 0, 2 (total/2), and 3 must still be distinguished by line 1.
    FilteredLinesResult distinctLine1 = TextSliceSupport.filterSourceLines(
        List.of(
            new TextSliceSupport.StringLineSource("start\ntest_A: FAIL\n\nend"),
            new TextSliceSupport.StringLineSource("start\ntest_B: FAIL\n\nend")
        ),
        "FAIL",
        10,
        1000
    );
    assertNotNull(distinctLine1);
    assertEquals(2, distinctLine1.matchedLines());
    assertTrue(distinctLine1.content().contains("--- source 1 ---"));
    assertTrue(distinctLine1.content().contains("--- source 2 ---"));
    assertTrue(TextSliceSupport.looksLikeHtml("<html lang=\"en\"><body>Hi</body></html>"));
  }

  /**
   * Verifies {@code contextLines} emits surrounding lines without duplicates on overlapping
   * windows and enforces {@code maxLines} over the expanded output.
   */
  @Test
  void filterTextLinesSupportsContextLinesAndMergesOverlaps() {
    String log = String.join("\n", List.of(
        "L1 init",
        "L2 step",
        "L3 ERROR first",
        "L4 detail-a",
        "L5 ERROR second",
        "L6 detail-b",
        "L7 ok",
        "L8 end"
    ));

    FilteredLinesResult merged = TextSliceSupport.filterTextLines(log, "ERROR", 20, 1000, 1);
    assertNotNull(merged);
    assertEquals(2, merged.matchedLines());
    assertEquals(5, merged.shownLines());
    assertFalse(merged.truncated());
    assertEquals(
        "L2: L2 step\nL3: L3 ERROR first\nL4: L4 detail-a\nL5: L5 ERROR second\nL6: L6 detail-b",
        merged.content()
    );

    FilteredLinesResult bounded = TextSliceSupport.filterTextLines(log, "ERROR", 3, 1000, 1);
    assertNotNull(bounded);
    assertEquals(2, bounded.matchedLines());
    assertEquals(3, bounded.shownLines());
    assertTrue(bounded.truncated());
    assertEquals("L4: L4 detail-a\nL5: L5 ERROR second\nL6: L6 detail-b", bounded.content());

    FilteredLinesResult noMatches = TextSliceSupport.filterTextLines(log, "MISSING", 10, 1000, 2);
    assertNotNull(noMatches);
    assertEquals(0, noMatches.matchedLines());
    assertEquals(0, noMatches.shownLines());
    assertFalse(noMatches.truncated());

    FilteredLinesResult maxContext = TextSliceSupport.filterTextLines(log, "ERROR first", 20, 1000, Integer.MAX_VALUE);
    assertNotNull(maxContext);
    assertEquals(1, maxContext.matchedLines());
    assertEquals(8, maxContext.shownLines());
  }

  /**
   * Verifies catastrophic-backtracking regex filters time out cleanly instead of hanging.
   */
  @Test
  void filterTextLinesTimesOutOnCatastrophicBacktrackingRegex() {
    String evilLine = "a".repeat(24) + "!";
    long startNanos = System.nanoTime();
    FilteredLinesResult result = TextSliceSupport.filterTextLines(evilLine, "(.*a){20}$", 10, 1000, 0);
    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
    assertNotNull(result);
    assertTrue(result.truncated());
    assertTrue(result.content().contains("timed out"));
    assertTrue(elapsedMs < 3_000L, "Regex filter took too long: " + elapsedMs + " ms");
  }

  /**
   * Verifies multi-source filter output omits source dividers when only one distinct source matches
   * and inserts {@code --- source N ---} dividers without dropping matched lines when multiple sources match.
   */
  @Test
  void filterSourceLinesDelimitsMultipleMatchingSources() {
    FilteredLinesResult singleMatching = TextSliceSupport.filterSourceLines(
        List.of(
            new TextSliceSupport.StringLineSource("ok line"),
            new TextSliceSupport.StringLineSource("ERR only-second")
        ),
        "ERR",
        10,
        1000
    );
    assertNotNull(singleMatching);
    assertEquals(1, singleMatching.matchedLines());
    assertEquals("L1: ERR only-second", singleMatching.content());

    FilteredLinesResult twoMatching = TextSliceSupport.filterSourceLines(
        List.of(
            new TextSliceSupport.StringLineSource("alpha\nERR one"),
            new TextSliceSupport.StringLineSource("beta\nERR two")
        ),
        "ERR",
        2,
        1000
    );
    assertNotNull(twoMatching);
    assertEquals(2, twoMatching.matchedLines());
    assertEquals(2, twoMatching.shownLines());
    assertFalse(twoMatching.truncated());
    assertEquals("--- source 1 ---\nL2: ERR one\n--- source 2 ---\nL2: ERR two", twoMatching.content());
  }

  /**
   * Verifies {@code sourceFingerprint} does not split UTF-16 surrogate pairs across its 8192-char chunk boundary.
   */
  @Test
  void filterSourceLinesDoesNotCollideOnSurrogatePairAtChunkBoundary() {
    String prefix = "x".repeat(8191);
    String sourceA = prefix + "\uD83D\uDE00\nERR hit";
    String sourceB = prefix + "\uD83D\uDE80\nERR hit";
    FilteredLinesResult result = TextSliceSupport.filterSourceLines(
        List.of(new TextSliceSupport.StringLineSource(sourceA), new TextSliceSupport.StringLineSource(sourceB)),
        "ERR",
        10,
        1000
    );
    assertNotNull(result);
    assertEquals(2, result.matchedLines());
    assertTrue(result.content().contains("--- source 1 ---"));
    assertTrue(result.content().contains("--- source 2 ---"));
  }
}
