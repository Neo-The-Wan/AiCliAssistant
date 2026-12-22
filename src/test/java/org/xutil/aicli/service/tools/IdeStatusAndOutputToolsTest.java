package org.xutil.aicli.service.tools;

import org.junit.jupiter.api.*;
import org.xutil.aicli.service.tools.IdeStatusAndOutputTools.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link IdeStatusAndOutputTools}.
 */
class IdeStatusAndOutputToolsTest {

  /**
   * Verifies formatting of indexing state, background tasks, and notifications.
   */
  @Test
  void formatIdeStatusSectionsFormatsTasksNotificationsAndEmptyState() {
    StringBuilder emptySb = new StringBuilder();
    IdeStatusAndOutputTools.formatIdeStatusSections(emptySb, false, List.of(), List.of());
    String emptyOut = emptySb.toString();
    assertTrue(emptyOut.contains("dumb_mode: false"));
    assertTrue(emptyOut.contains("indexing: false"));
    assertFalse(emptyOut.contains("indexing_note:"));
    assertTrue(emptyOut.contains("background_tasks: 0\n--- background tasks ---\n(none)"));
    assertTrue(emptyOut.contains("recent_notifications: 0\n--- notifications ---\n(none)"));

    String longBody = "x".repeat(450);
    List<BackgroundTaskSummary> tasks = List.of(
        new BackgroundTaskSummary("Indexing", "Scanning files", "module-a", 1.5),
        new BackgroundTaskSummary("Sync", "", "", null)
    );
    List<NotificationSummary> notifications = List.of(
        new NotificationSummary("2026-11-16 12:00:00", "WARNING", "Build", "Sync Issue", "Details", longBody, true)
    );

    StringBuilder sb = new StringBuilder();
    IdeStatusAndOutputTools.formatIdeStatusSections(sb, true, tasks, notifications);
    String out = sb.toString();
    assertTrue(out.contains("dumb_mode: true"));
    assertTrue(out.contains("indexing_note: IDE is currently indexing"));
    assertTrue(out.contains("- Indexing [100%] | Scanning files (module-a)"));
    assertTrue(out.contains("- Sync\n"));
    assertTrue(out.contains("- [2026-11-16 12:00:00] [WARNING] (Build) Sync Issue - Details: "));
    assertTrue(out.contains("... [truncated at 400 of 450 chars]"));
    assertTrue(out.endsWith(" [expired]"));
  }

  /**
   * Verifies Rider Unit Tests window preference when {@code tab_name} is omitted.
   */
  @Test
  void shouldPreferUnitTestsWindowHandlesActiveVisibleAndQueryStates() {
    assertFalse(IdeStatusAndOutputTools.shouldPreferUnitTestsWindow(false, true, false, false, false, false, false));
    assertTrue(IdeStatusAndOutputTools.shouldPreferUnitTestsWindow(false, false, true, false, false, false, false));
    assertFalse(IdeStatusAndOutputTools.shouldPreferUnitTestsWindow(true, true, true, true, true, false, false));
    assertTrue(IdeStatusAndOutputTools.shouldPreferUnitTestsWindow(false, true, true, true, true, false, true));
    assertTrue(IdeStatusAndOutputTools.shouldPreferUnitTestsWindow(false, true, true, false, true, false, false));
    assertFalse(IdeStatusAndOutputTools.shouldPreferUnitTestsWindow(false, true, true, false, true, false, true));
    assertFalse(IdeStatusAndOutputTools.shouldPreferUnitTestsWindow(false, true, true, false, false, false, false));

    assertTrue(IdeStatusAndOutputTools.shouldPreferUnitTestsForPartial(true, true, true, false, true));
    assertTrue(IdeStatusAndOutputTools.shouldPreferUnitTestsForPartial(true, false, true, false, false));
    assertFalse(IdeStatusAndOutputTools.shouldPreferUnitTestsForPartial(true, false, true, false, true));
    assertFalse(IdeStatusAndOutputTools.shouldPreferUnitTestsForPartial(false, true, true, false, false));
  }

  /**
   * Verifies empty build/run output messages cross-reference each other as fallback tools.
   */
  @Test
  void emptyBuildAndRunMessagesCrossReferenceEachOther() {
    String noBuild = IdeStatusAndOutputTools.formatNoBuildOutputMessage();
    assertTrue(noBuild.startsWith("No build or sync output available in the IDE."));
    assertTrue(noBuild.contains("ide_get_last_run_output"));
    assertTrue(noBuild.contains("ide_get_terminal_output"));

    String noRun = IdeStatusAndOutputTools.formatNoRunOutputMessage();
    assertTrue(noRun.startsWith("No run or test output available in the IDE."));
    assertTrue(noRun.contains("ide_get_last_build_output"));
    assertTrue(noRun.contains("ide_get_terminal_output"));
  }

  /**
   * Verifies {@code context_lines} validation rejects negative values and positive values without
   * {@code console_filter} while allowing {@code 0} when schema defaults are populated.
   */
  @Test
  void validateContextLinesEnforcesBoundsAndConsoleFilterDependency() {
    assertNull(IdeStatusAndOutputTools.validateContextLines(null, 0));
    assertNull(IdeStatusAndOutputTools.validateContextLines("Exception", 3));
    assertEquals("Invalid parameter 'context_lines': must be >= 0.",
        IdeStatusAndOutputTools.validateContextLines("Exception", -1));
    assertEquals("Invalid parameter 'context_lines': requires a non-blank 'console_filter'.",
        IdeStatusAndOutputTools.validateContextLines(null, 2));
    assertEquals("Invalid parameter 'context_lines': requires a non-blank 'console_filter'.",
        IdeStatusAndOutputTools.validateContextLines("   ", 1));
  }
}
