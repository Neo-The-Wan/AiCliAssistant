package org.xutil.aicli.service.tools;

import org.junit.jupiter.api.*;

import javax.swing.*;
import javax.swing.tree.*;
import java.awt.*;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link ToolWindowOutputExtractor}.
 */
class ToolWindowOutputExtractorTest {

  /**
   * Verifies tree-only Run output uses the tree section label and keeps root lines when truncated by maxLines.
   */
  @Test
  void appendRunContentLabelsTreeOnlyOutputAndPreservesTreeRoot() {
    DefaultMutableTreeNode root = new DefaultMutableTreeNode("RootSuite");
    for (int i = 1; i <= 10; i++) {
      root.add(new DefaultMutableTreeNode("Case" + i));
    }
    JTree tree = new JTree(root);
    tree.setCellRenderer((t, value, s, e, l, r, f) -> new JLabel(value.toString()));

    StringBuilder sb = new StringBuilder();
    ToolWindowOutputExtractor.appendRunContent(sb, tree, null, 3);
    String out = sb.toString();
    assertTrue(out.contains("--- test/run tree ---"));
    assertFalse(out.contains("--- console output ---"));
    assertTrue(out.contains("RootSuite"));
    assertTrue(out.contains("Case2"));
    assertFalse(out.contains("Case10"));

    // Tree truncated by depth limit must report truncated: true even when line count <= maxLines.
    DefaultMutableTreeNode deepRoot = new DefaultMutableTreeNode("DeepRoot");
    DefaultMutableTreeNode deepCur = deepRoot;
    for (int i = 0; i < 16; i++) {
      DefaultMutableTreeNode child = new DefaultMutableTreeNode("L" + i);
      deepCur.add(child);
      deepCur = child;
    }
    JTree deepTree = new JTree(deepRoot);
    deepTree.setCellRenderer((t, value, s, e, l, r, f) -> new JLabel("<html><b>" + value + "</b></html>"));
    StringBuilder deepSb = new StringBuilder();
    ToolWindowOutputExtractor.appendRunContent(deepSb, deepTree, null, 100);
    String deepOut = deepSb.toString();
    assertTrue(deepOut.contains("truncated: true"));
    assertTrue(deepOut.contains("... [tree truncated: scan/display limit reached]"));
    assertFalse(deepOut.contains("<html>"));
    assertTrue(deepOut.contains("DeepRoot"));

    StringBuilder deepFilteredSb = new StringBuilder();
    ToolWindowOutputExtractor.appendRunContent(deepFilteredSb, deepTree, null, 100, true);
    String deepFilteredOut = deepFilteredSb.toString();
    assertTrue(deepFilteredOut.contains("truncated: true"));
    assertTrue(deepFilteredOut.contains("(no failure nodes detected within scanned tree limit)"));
  }

  /**
   * Verifies tab header and empty root formatting in {@link ToolWindowOutputExtractor}.
   */
  @Test
  void appendTabHeaderAndEmptyRoots() {
    StringBuilder sb = new StringBuilder();
    ToolWindowOutputExtractor.appendTabHeader(sb, "TestTab", "terminated (exit_code=1)", List.of("Build", "TestTab"));
    ToolWindowOutputExtractor.appendBuildContent(sb, null, 50);
    sb.append('\n');
    ToolWindowOutputExtractor.appendRunContent(sb, null, null, 50);

    String out = sb.toString();
    assertTrue(out.contains("tab_name: TestTab"));
    assertTrue(out.contains("status: terminated (exit_code=1)"));
    assertTrue(out.contains("available_tabs: Build, TestTab"));
    assertTrue(out.contains("--- build output ---\n(empty)"));
    assertTrue(out.contains("--- console output ---\n(empty)"));
  }

  /**
   * Verifies tree truncation marker when depth or node limits are exceeded.
   */
  @Test
  void extractTreesTextAppendsTruncationNoticeWhenDepthLimitExceeded() {
    DefaultMutableTreeNode root = new DefaultMutableTreeNode("Root");
    DefaultMutableTreeNode current = root;
    for (int i = 0; i < 16; i++) {
      DefaultMutableTreeNode child = new DefaultMutableTreeNode("Level " + i);
      current.add(child);
      current = child;
    }
    JTree tree = new JTree(root);
    tree.setCellRenderer((t, value, s, e, l, r, f) -> new JLabel(value.toString()));

    String extracted = ToolWindowOutputExtractor.extractTreesText(tree, false);
    assertNotNull(extracted);
    assertTrue(extracted.contains("... [tree truncated: scan/display limit reached]"));

    assertEquals(
        "(no failure nodes detected within scanned tree limit)",
        ToolWindowOutputExtractor.extractTreesText(tree, true)
    );
  }

  /**
   * Verifies {@code failuresOnly} returns an explicit placeholder when a populated tree has no failures.
   */
  @Test
  void extractTreesTextFailuresOnlyReportsNoFailureNodes() {
    DefaultMutableTreeNode root = new DefaultMutableTreeNode("Suite");
    root.add(new DefaultMutableTreeNode("testGreen"));
    JTree tree = new JTree(root);
    tree.setCellRenderer((t, value, s, e, l, r, f) -> {
      JPanel panel = new JPanel();
      panel.add(new JLabel(value.toString()));
      return panel;
    });

    assertEquals("(no failure nodes detected in tree)", ToolWindowOutputExtractor.extractTreesText(tree, true));
  }

  /**
   * Verifies tree extraction, renderer color cues, and {@code failuresOnly} ancestor/descendant filtering.
   */
  @Test
  void extractTreesTextFiltersFailuresAndPreservesContext() {
    DefaultMutableTreeNode root = new DefaultMutableTreeNode("Run");
    DefaultMutableTreeNode passingSuite = new DefaultMutableTreeNode("PassingSuite");
    passingSuite.add(new DefaultMutableTreeNode("testOk"));
    DefaultMutableTreeNode failingSuite = new DefaultMutableTreeNode("FailingSuite");
    DefaultMutableTreeNode failingTest = new DefaultMutableTreeNode("myBrokenCase");
    failingTest.add(new DefaultMutableTreeNode("expected <true> but was <false>"));
    failingSuite.add(failingTest);
    failingSuite.add(new DefaultMutableTreeNode("otherGreenTest"));
    root.add(passingSuite);
    root.add(failingSuite);

    JTree tree = new JTree(root);
    tree.setRootVisible(false);
    // Mark "myBrokenCase" with a reddish foreground cue even though its label lacks failure keywords.
    tree.setCellRenderer((t, value, selected, expanded, leaf, row, hasFocus) -> {
      JLabel label = new JLabel(value.toString());
      if ("myBrokenCase".equals(value.toString())) {
        label.setForeground(new Color(210, 40, 40));
      }
      return label;
    });

    String full = ToolWindowOutputExtractor.extractTreesText(tree, false);
    assertNotNull(full);
    assertTrue(full.contains("PassingSuite"));
    assertTrue(full.contains("otherGreenTest"));
    assertTrue(full.contains("myBrokenCase"));

    String filtered = ToolWindowOutputExtractor.extractTreesText(tree, true);
    assertNotNull(filtered);
    assertFalse(filtered.contains("PassingSuite"));
    assertFalse(filtered.contains("otherGreenTest"));
    assertTrue(filtered.contains("FailingSuite"));
    assertTrue(filtered.contains("myBrokenCase"));
    assertTrue(filtered.contains("expected <true> but was <false>"));

    // A failing summary parent (e.g. "All Tests (1 failed, 500 passed)") must still prune passing sibling suites.
    DefaultMutableTreeNode summaryRoot = new DefaultMutableTreeNode("All Tests (1 failed, 1 passed)");
    DefaultMutableTreeNode okSuite = new DefaultMutableTreeNode("OkSuite");
    okSuite.add(new DefaultMutableTreeNode("greenCase"));
    DefaultMutableTreeNode badSuite = new DefaultMutableTreeNode("BadSuite");
    badSuite.add(new DefaultMutableTreeNode("NullPointerException in badCase"));
    summaryRoot.add(okSuite);
    summaryRoot.add(badSuite);
    JTree summaryTree = new JTree(summaryRoot);
    summaryTree.setCellRenderer((t, value, s, e, l, r, f) -> new JLabel(value.toString()));
    String summaryFiltered = ToolWindowOutputExtractor.extractTreesText(summaryTree, true);
    assertNotNull(summaryFiltered);
    assertFalse(summaryFiltered.contains("OkSuite"));
    assertFalse(summaryFiltered.contains("greenCase"));
    assertTrue(summaryFiltered.contains("BadSuite"));
    assertTrue(summaryFiltered.contains("NullPointerException"));
  }

  /**
   * Verifies failure text heuristics including scrubbing zero-count phrases.
   */
  @Test
  void isFailureNodeTextIgnoresZeroCountsAndDetectsFailures() {
    assertFalse(ToolWindowOutputExtractor.isFailureNodeText(null));
    assertFalse(ToolWindowOutputExtractor.isFailureNodeText("   "));
    assertFalse(ToolWindowOutputExtractor.isFailureNodeText("Build succeeded with 0 errors and 0 warnings"));
    assertFalse(ToolWindowOutputExtractor.isFailureNodeText("Tests run: 12, failures: 0, errors: 0"));
    assertFalse(ToolWindowOutputExtractor.isFailureNodeText("Completed without failures"));
    assertFalse(ToolWindowOutputExtractor.isFailureNodeText("handle onerror callback"));

    assertTrue(ToolWindowOutputExtractor.isFailureNodeText("Compilation failed in Main.java"));
    assertTrue(ToolWindowOutputExtractor.isFailureNodeText("AssertionFailedError: expected 1"));
    assertTrue(ToolWindowOutputExtractor.isFailureNodeText("[ERROR] Cannot resolve symbol"));
    assertTrue(ToolWindowOutputExtractor.isFailureNodeText("TestSuite ❌"));
    assertTrue(ToolWindowOutputExtractor.isFailureNodeText("java.lang.NullPointerException: boom"));
    assertTrue(ToolWindowOutputExtractor.isFailureNodeText("OutOfMemoryError"));
  }

  /**
   * Verifies tab selection by exact name, substring, active fallback, and last-item fallback.
   */
  @Test
  void selectTabMatchesExactSubstringActiveAndLast() {
    assertNull(ToolWindowOutputExtractor.selectTab(List.<String>of(), null, null, s -> s));

    List<String> tabs = List.of("Build", "Gradle Sync", "Unit Tests");
    assertEquals("Gradle Sync", ToolWindowOutputExtractor.selectTab(tabs, "Build", "gradle sync", s -> s));
    assertEquals("Gradle Sync", ToolWindowOutputExtractor.selectTab(tabs, "Build", "sync", s -> s));
    assertNull(ToolWindowOutputExtractor.selectExactTab(tabs, "sync", s -> s));
    assertEquals("Unit Tests", ToolWindowOutputExtractor.selectExactTab(tabs, "unit tests", s -> s));
    assertNull(ToolWindowOutputExtractor.selectTab(tabs, "Build", "missing", s -> s));
    assertEquals("Build", ToolWindowOutputExtractor.selectTab(tabs, "Build", null, s -> s));
    assertEquals("Unit Tests", ToolWindowOutputExtractor.selectTab(tabs, "Gone", "  ", s -> s));

    // When multiple tabs match a partial query, prefer the currently active tab.
    List<String> multiTestTabs = List.of("TestSuiteA", "TestSuiteB");
    assertEquals("TestSuiteB", ToolWindowOutputExtractor.selectTab(multiTestTabs, "TestSuiteB", "test", s -> s));
    assertEquals("TestSuiteA", ToolWindowOutputExtractor.selectTab(multiTestTabs, "Other", "test", s -> s));

    // When duplicate tab objects share the same name, prefer the active instance.
    record Tab(String name) {
    }
    Tab firstMain = new Tab("Main");
    Tab secondMain = new Tab("Main");
    assertSame(secondMain, ToolWindowOutputExtractor.selectTab(List.of(firstMain, secondMain), secondMain, "main", Tab::name));
  }

  /**
   * Verifies {@code appendBuildContent} with {@code consoleFilter} metadata and null-root handling.
   */
  @Test
  void appendContentWithConsoleFilterHandlesEmptyAndNullRoots() {
    StringBuilder emptySb = new StringBuilder();
    ToolWindowOutputExtractor.appendBuildContent(emptySb, null, 50, false, "Exception");
    assertTrue(emptySb.toString().contains("--- build output ---\n(empty)"));

    StringBuilder panelSb = new StringBuilder();
    JPanel panel = new JPanel();
    ToolWindowOutputExtractor.appendBuildContent(panelSb, panel, 50, false, "Exception");
    assertTrue(panelSb.toString().contains("console_filter: Exception"));
    assertTrue(panelSb.toString().contains("(empty)"));

    // Tree present + consoleFilter + empty console must still emit console_filter and (empty).
    DefaultMutableTreeNode root = new DefaultMutableTreeNode("BuildRoot");
    JTree tree = new JTree(root);
    tree.setCellRenderer((t, value, s, e, l, r, f) -> new JLabel(value.toString()));
    JPanel treeWithNoConsole = new JPanel();
    treeWithNoConsole.add(tree);
    StringBuilder treeFilterSb = new StringBuilder();
    ToolWindowOutputExtractor.appendBuildContent(treeFilterSb, treeWithNoConsole, 50, false, "Exception");
    assertTrue(treeFilterSb.toString().contains("console_filter: Exception"));
    assertTrue(treeFilterSb.toString().contains("(empty)"));

    StringBuilder contextEmptySb = new StringBuilder();
    ToolWindowOutputExtractor.appendRunContent(contextEmptySb, null, panel, 50, false, "Exception", 3);
    assertTrue(contextEmptySb.toString().contains("console_filter: Exception"));
    assertTrue(contextEmptySb.toString().contains("context_lines: 3"));
    assertTrue(contextEmptySb.toString().contains("(empty)"));
  }

  /**
   * Verifies {@code failuresOnly} does not flag truncation for trailing passing trees after a full tree.
   */
  @Test
  void failuresOnlyMultiTreeIgnoresPassingTrailingTrees() {
    DefaultMutableTreeNode root1 = new DefaultMutableTreeNode("FailuresRoot");
    for (int i = 0; i < 499; i++) {
      root1.add(new DefaultMutableTreeNode("ERROR item " + i));
    }
    JTree tree1 = new JTree(root1);
    tree1.setCellRenderer((t, value, s, e, l, r, f) -> new JLabel(value.toString()));

    DefaultMutableTreeNode passingRoot = new DefaultMutableTreeNode("PassingRoot");
    passingRoot.add(new DefaultMutableTreeNode("testPassed"));
    JTree passingTree = new JTree(passingRoot);
    passingTree.setCellRenderer((t, value, s, e, l, r, f) -> new JLabel(value.toString()));

    JPanel panelWithPassingTail = new JPanel();
    panelWithPassingTail.add(tree1);
    panelWithPassingTail.add(passingTree);

    String withoutTrailingFailure = ToolWindowOutputExtractor.extractTreesText(panelWithPassingTail, true);
    assertNotNull(withoutTrailingFailure);
    assertFalse(withoutTrailingFailure.contains("... [tree truncated"));

    passingRoot.add(new DefaultMutableTreeNode("ERROR lateFailure"));
    String withTrailingFailure = ToolWindowOutputExtractor.extractTreesText(panelWithPassingTail, true);
    assertNotNull(withTrailingFailure);
    assertTrue(withTrailingFailure.contains("... [tree truncated"));
  }

  /**
   * Verifies {@code failuresOnly} appends a fallback hint when no failure nodes exist in the tree.
   */
  @Test
  void appendBuildContentWithNoFailureNodesIncludesConsoleFallbackHint() {
    DefaultMutableTreeNode root = new DefaultMutableTreeNode("Build");
    root.add(new DefaultMutableTreeNode("Task :compileJava"));
    JTree greenTree = new JTree(root);
    greenTree.setCellRenderer((t, value, s, e, l, r, f) -> new JLabel(value.toString()));

    StringBuilder sb = new StringBuilder();
    ToolWindowOutputExtractor.appendBuildContent(sb, greenTree, 50, true);
    String out = sb.toString();
    assertTrue(out.contains("(no failure nodes detected in tree)"));
    assertTrue(out.contains("failures_only: false"));
    assertTrue(out.contains("console_filter"));
  }

  /**
   * Verifies {@link ToolWindowOutputExtractor#appendFilteredSection} preserves timeout notices
   * when zero lines matched before truncation and keeps the no-match placeholder otherwise.
   */
  @Test
  void appendFilteredSectionPreservesTimeoutNoticeWhenNoLinesMatched() {
    StringBuilder timedOut = new StringBuilder();
    ToolWindowOutputExtractor.appendFilteredSection(
        timedOut,
        "terminal",
        "(.*a){20}$",
        0,
        new TextSliceSupport.FilteredLinesResult("... [console_filter regex timed out]", 0, 0, 10, true)
    );
    assertTrue(timedOut.toString().contains("regex timed out"));
    assertFalse(timedOut.toString().contains("(no lines matching filter)"));

    StringBuilder noMatch = new StringBuilder();
    ToolWindowOutputExtractor.appendFilteredSection(
        noMatch,
        "terminal",
        "MISSING",
        0,
        new TextSliceSupport.FilteredLinesResult("", 0, 0, 10, false)
    );
    assertTrue(noMatch.toString().contains("(no lines matching filter)"));
  }
}
