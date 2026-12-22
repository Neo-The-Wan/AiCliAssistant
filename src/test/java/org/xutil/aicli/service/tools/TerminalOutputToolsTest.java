package org.xutil.aicli.service.tools;

import org.jetbrains.plugins.terminal.view.*;
import org.junit.jupiter.api.*;
import org.xutil.aicli.service.tools.TerminalOutputTools.*;
import org.xutil.aicli.service.tools.TextSliceSupport.*;

import java.lang.reflect.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link TerminalOutputTools}.
 */
class TerminalOutputToolsTest {

  /**
   * Verifies {@link TerminalOutputTools#isAiCliTabName(String)} matches only the plugin's own backend tab names.
   */
  @Test
  void isAiCliTabNameMatchesPluginBackendsOnly() {
    assertTrue(TerminalOutputTools.isAiCliTabName("AI CLI (agy)"));
    assertTrue(TerminalOutputTools.isAiCliTabName("ai cli (agy)"));
    assertTrue(TerminalOutputTools.isAiCliTabName("AI CLI (agy) (2)"));
    assertTrue(TerminalOutputTools.isAiCliTabName("AI CLI (copilot)"));
    assertTrue(TerminalOutputTools.isAiCliTabName("AI CLI (copilot) (3)"));
    assertFalse(TerminalOutputTools.isAiCliTabName("AI CLI (agy) (notes)"));
    assertFalse(TerminalOutputTools.isAiCliTabName("Local"));
    assertFalse(TerminalOutputTools.isAiCliTabName("AI CLI (custom)"));
    assertFalse(TerminalOutputTools.isAiCliTabName(null));
  }

  /**
   * Verifies terminal output formatting emits metadata, trailing slices, filtered matches, and empty placeholders.
   */
  @Test
  void formatTerminalOutputEmitsMetadataTailAndFilteredLines() {
    StringLineSource source = new StringLineSource("boot ok\nWARN cache miss\nERROR boom\nshutting down");

    StringBuilder tail = new StringBuilder();
    TerminalOutputTools.formatTerminalOutput(
        tail, "dev-server", "running", "/work/app", false, List.of("Local", "dev-server"), source, 2, null, 0
    );
    String tailText = tail.toString();
    assertTrue(tailText.contains("tab_name: dev-server\n"));
    assertTrue(tailText.contains("status: running\n"));
    assertTrue(tailText.contains("available_tabs: Local, dev-server\n"));
    assertTrue(tailText.contains("cwd: /work/app\n"));
    assertFalse(tailText.contains("buffer: alternative"));
    assertTrue(tailText.contains("--- terminal ---\nERROR boom\nshutting down"));

    StringBuilder filtered = new StringBuilder();
    TerminalOutputTools.formatTerminalOutput(
        filtered, "htop", "running", "/work/dir\u001b\u0000\nstatus: spoofed", true, List.of("htop"), source, 10, "ERROR", 1
    );
    String filteredText = filtered.toString();
    assertTrue(filteredText.contains("cwd: /work/dir status: spoofed\n"));
    assertFalse(filteredText.contains("\u001b"));
    assertFalse(filteredText.contains("\u0000"));
    assertFalse(filteredText.contains("\nstatus: spoofed"));
    assertTrue(filteredText.contains("buffer: alternative\n"));
    assertTrue(filteredText.contains("console_filter: ERROR\n"));
    assertTrue(filteredText.contains("context_lines: 1\n"));
    assertTrue(filteredText.contains("L2: WARN cache miss\nL3: ERROR boom\nL4: shutting down"));

    StringBuilder empty = new StringBuilder();
    TerminalOutputTools.formatTerminalOutput(empty, "Local", "terminated", null, false, List.of("Local"), null, 10, null, 0);
    assertTrue(empty.toString().contains("--- terminal ---\n(empty)"));
  }

  /**
   * Verifies {@link SnapshotLineSource} normalizes non-zero scrollback start offsets and line indices.
   */
  @Test
  @SuppressWarnings("UnstableApiUsage")
  void snapshotLineSourceNormalizesNonZeroScrollbackCoordinates() {
    String raw = "first\nsecond\nthird";
    long baseOffset = 100L;
    long firstLine = 50L;
    int[] lineStarts = {0, 6, 13};
    int[] lineEnds = {5, 12, 18};

    TerminalOutputModelSnapshot snapshot = (TerminalOutputModelSnapshot) Proxy.newProxyInstance(
        TerminalOutputModelSnapshot.class.getClassLoader(),
        new Class<?>[]{TerminalOutputModelSnapshot.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "getTextLength" -> raw.length();
          case "getLineCount" -> 3;
          case "getStartOffset" -> TerminalOffset.of(baseOffset);
          case "getFirstLineIndex" -> TerminalLineIndex.of(firstLine);
          case "getStartOfLine" -> {
            int idx = (int) (((TerminalLineIndex) args[0]).toAbsolute() - firstLine);
            yield TerminalOffset.of(baseOffset + lineStarts[idx]);
          }
          case "getEndOfLine" -> {
            int idx = (int) (((TerminalLineIndex) args[0]).toAbsolute() - firstLine);
            yield TerminalOffset.of(baseOffset + lineEnds[idx]);
          }
          case "getText" -> {
            int s = (int) (((TerminalOffset) args[0]).toAbsolute() - baseOffset);
            int e = (int) (((TerminalOffset) args[1]).toAbsolute() - baseOffset);
            yield raw.substring(s, e);
          }
          default -> null;
        }
    );

    SnapshotLineSource source = new SnapshotLineSource(snapshot);
    assertEquals(18, source.textLength());
    assertEquals(3, source.lineCount());
    assertEquals(6, source.lineStartOffset(1));
    assertEquals(12, source.lineEndOffset(1));
    assertEquals("second", source.getText(source.lineStartOffset(1), source.lineEndOffset(1)));

    FilteredLinesResult filtered = TextSliceSupport.filterSourceLines(List.of(source), "third", 10, 1000);
    assertNotNull(filtered);
    assertEquals("L3: third", filtered.content());
  }
}
