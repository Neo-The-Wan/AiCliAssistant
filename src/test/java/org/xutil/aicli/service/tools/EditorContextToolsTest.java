package org.xutil.aicli.service.tools;

import com.intellij.openapi.editor.impl.*;
import org.junit.jupiter.api.*;
import org.xutil.aicli.service.tools.EditorContextTools.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link EditorContextTools}.
 */
class EditorContextToolsTest {

  /**
   * Verifies that single-caret editors emit no extra multi-caret lines while multi-caret editors
   * report sorted 1-based caret coordinates bounded by {@code maxCarets}.
   */
  @Test
  void appendMultiCaretInfoSkipsSingleCaretAndFormatsBoundedSortedList() {
    StringBuilder single = new StringBuilder();
    EditorContextTools.appendMultiCaretInfo(single, List.of(new CaretLocation(3, 7)), 20);
    assertEquals("", single.toString());

    StringBuilder multi = new StringBuilder();
    EditorContextTools.appendMultiCaretInfo(
        multi,
        List.of(
            new CaretLocation(24, 5),
            new CaretLocation(12, 9),
            new CaretLocation(12, 3),
            new CaretLocation(18, 1)
        ),
        3
    );
    assertEquals(
        "caret_count: 4\ncarets: 12:3, 12:9, 18:1 (+1 more)\n",
        multi.toString()
    );
  }

  /**
   * Verifies that multi-caret selection ranges are sorted, formatted, and bounded, while single
   * selections omit the extra {@code selection_ranges} line.
   */
  @Test
  void appendMultiSelectionRangesSkipsSingleAndFormatsBoundedSortedList() {
    StringBuilder single = new StringBuilder();
    EditorContextTools.appendMultiSelectionRanges(single, List.of(new SelectionRange(1, 2, 1, 5)), 20);
    assertEquals("", single.toString());

    StringBuilder multi = new StringBuilder();
    EditorContextTools.appendMultiSelectionRanges(
        multi,
        List.of(
            new SelectionRange(20, 1, 20, 8),
            new SelectionRange(5, 4, 5, 10),
            new SelectionRange(5, 1, 5, 3)
        ),
        2
    );
    assertEquals(
        "selection_ranges: 5:1-5:3, 5:4-5:10 (+1 more)\n",
        multi.toString()
    );
  }

  /**
   * Verifies {@code computeNavigationPlacement} updates reported 1-based start and end columns
   * when offsets are adjusted out of a UTF-16 surrogate pair.
   */
  @Test
  void computeNavigationPlacementAdjustsColumnsForSurrogatePairs() {
    DocumentImpl doc = new DocumentImpl("A\uD83D\uDE00Z\nsecond");

    // Column 3 lands in the middle of the surrogate pair at offset 2 -> snaps backward to offset 1 (column 2).
    // selectionEndColumn 3 lands in the middle of the surrogate pair -> snaps forward to offset 3 (column 4).
    NavigationPlacement placement = EditorContextTools.computeNavigationPlacement(doc, 1, 3, 1, 3);
    assertEquals(1, placement.line());
    assertEquals(2, placement.column());
    assertEquals(1, placement.startOffset());
    assertTrue(placement.applySelection());
    assertEquals(1, placement.selectionEndLine());
    assertEquals(4, placement.selectionEndColumn());
    assertEquals(3, placement.selectionEndOffset());

    // Reversed line range (line > selectionEndLine) must not highlight even after targetLine is clamped.
    NavigationPlacement reversed = EditorContextTools.computeNavigationPlacement(doc, 100, 1, 50, null);
    assertEquals(2, reversed.line());
    assertFalse(reversed.applySelection());
  }

  /**
   * Verifies per-pane line budgets in multi-pane editors respect {@code maxLines} when smaller
   * than {@code MIN_PANE_LINES} while splitting larger budgets evenly.
   */
  @Test
  void computePerPaneLinesRespectsRequestedMaxLinesAndFullMode() {
    assertEquals(200, EditorContextTools.computePerPaneLines(400, 2, false));
    assertEquals(20, EditorContextTools.computePerPaneLines(30, 2, false));
    assertEquals(5, EditorContextTools.computePerPaneLines(5, 2, false));
    assertEquals(IdeToolConstants.MAX_ALLOWED_LINES, EditorContextTools.computePerPaneLines(5, 2, true));
  }

  /**
   * Verifies empty-editor responses guide callers to {@code ide_get_project_selection} except when
   * filtering strictly for unsaved buffers.
   */
  @Test
  void emptyEditorMessagesIncludeSelectionHintUnlessUnsavedOnly() {
    String noActive = EditorContextTools.formatNoActiveEditorMessage("Demo");
    assertTrue(noActive.startsWith("No active editor in project 'Demo' right now."));
    assertFalse(noActive.contains("other_open_projects:"));
    assertTrue(noActive.contains("ide_get_project_selection"));

    String noActiveMultiProject = EditorContextTools.formatNoActiveEditorMessage("Demo", "App2 (C:/work/app2)");
    assertTrue(noActiveMultiProject.startsWith("No active editor in project 'Demo' right now.\nother_open_projects: App2 (C:/work/app2)\n"));
    assertTrue(noActiveMultiProject.contains("ide_get_project_selection"));

    String noOpen = EditorContextTools.formatEmptyOpenEditorsTail(false);
    assertTrue(noOpen.startsWith("(no open editors)"));
    assertTrue(noOpen.contains("ide_get_project_selection"));

    assertEquals("(no unsaved open editors)", EditorContextTools.formatEmptyOpenEditorsTail(true));
  }

  /**
   * Verifies {@code ide_navigate_to} argument validation rejects non-positive coordinates and
   * inconsistent selection ranges before EDT dispatch.
   */
  @Test
  void validateNavigationArgumentsRejectsInvalidCoordinatesAndOrphanEndColumn() {
    assertNull(EditorContextTools.validateNavigationArguments(null, null, null, null));
    assertNull(EditorContextTools.validateNavigationArguments(5, 2, 5, 10));

    assertEquals("Invalid line range: line (0) must be >= 1.",
        EditorContextTools.validateNavigationArguments(0, null, null, null));
    assertEquals("Invalid line range: column (0) must be >= 1.",
        EditorContextTools.validateNavigationArguments(1, 0, null, null));
    assertEquals("Invalid line range: selection_end_line (0) must be >= 1.",
        EditorContextTools.validateNavigationArguments(1, 1, 0, null));
    assertEquals("Invalid line range: selection_end_column (0) must be >= 1.",
        EditorContextTools.validateNavigationArguments(1, 1, 2, 0));
    assertEquals("Invalid parameter 'selection_end_column': requires 'selection_end_line'.",
        EditorContextTools.validateNavigationArguments(2, 1, null, 5));
    assertEquals("Invalid line range: selection_end_line (3) must be >= line (5).",
        EditorContextTools.validateNavigationArguments(5, 1, 3, null));
  }
}
