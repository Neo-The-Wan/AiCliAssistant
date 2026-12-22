package org.xutil.aicli.service.tools;

import com.intellij.execution.process.*;
import com.intellij.openapi.diagnostic.*;
import com.intellij.openapi.editor.*;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.impl.*;
import com.intellij.ui.*;
import org.jetbrains.annotations.*;
import org.xutil.aicli.service.tools.TextSliceSupport.*;

import javax.swing.*;
import javax.swing.text.*;
import javax.swing.tree.*;
import java.awt.*;
import java.util.*;
import java.util.List;
import java.util.function.*;
import java.util.regex.*;

/**
 * Swing component traversal and formatting helpers for extracting build/run trees, console
 * excerpts, process status, and tab selections from JetBrains tool windows.
 */
public final class ToolWindowOutputExtractor {

  private static final int MAX_BUILD_TREE_NODES = IdeToolConstants.MAX_OUTPUT_TREE_NODES;
  private static final int MAX_FAILURE_SCAN_NODES = IdeToolConstants.MAX_OUTPUT_TREE_FAILURE_SCAN_NODES;
  private static final int MAX_BUILD_TREE_DEPTH = IdeToolConstants.MAX_OUTPUT_TREE_DEPTH;

  // Scrub zero-count summaries like "0 errors" or "no failures" before scanning for failure keywords.
  private static final Pattern ZERO_COUNT_PATTERN = Pattern.compile(
      "\\b(?:0+|no|without)\\s+(?:error|errors|failure|failures|failed|warning|warnings)\\b"
          + "|\\b(?:error|errors|failure|failures|failed)\\s*[:=]\\s*0+\\b",
      Pattern.CASE_INSENSITIVE
  );
  private static final Pattern FAILURE_KEYWORD_PATTERN = Pattern.compile(
      "\\b(?:error|errors|fail|failed|failing|failure|failures|exception|assertionerror|assertionfailederror|"
          + "compilation failed|unresolved|fatal|(?-i:[A-Z][A-Za-z0-9_]*(?:Exception|Error)))\\b|\\[error]|\\[fatal]|❌|✗",
      Pattern.CASE_INSENSITIVE
  );
  private static final Pattern NEWLINE_RUN_PATTERN = Pattern.compile("[\\r\\n]+");
  private static final String TREE_TRUNCATED_NOTICE = "... [tree truncated: scan/display limit reached]";
  private static final String NO_FAILURE_NODES_PLACEHOLDER = "(no failure nodes detected in tree)";
  private static final String NO_FAILURE_WITHIN_LIMIT_PLACEHOLDER = "(no failure nodes detected within scanned tree limit)";
  private static final String FAILURES_ONLY_FALLBACK_HINT =
      "hint: Retry with failures_only: false or console_filter to inspect the full tree or console output.";

  private record RenderedNode(@NotNull String text, boolean failureCue) {
  }

  private record TreeCapture(
      int depth,
      @NotNull String text,
      boolean failure,
      @NotNull List<TreeCapture> children
  ) {
  }

  private ToolWindowOutputExtractor() {
  }

  /**
   * Appends the selected tab name, optional process status, and available tab list to {@code sb}.
   *
   * @param sb           output buffer
   * @param selectedName display name of the selected tab
   * @param status       optional run process status string
   * @param allTabNames  all candidate tab names in the tool window
   */
  static void appendTabHeader(
      StringBuilder sb,
      @Nullable String selectedName,
      @Nullable String status,
      List<String> allTabNames
  ) {
    sb.append("tab_name: ").append(Objects.toString(selectedName, "(unnamed)")).append('\n');
    if (status != null) {
      sb.append("status: ").append(status).append('\n');
    }
    if (allTabNames.size() > 1) {
      sb.append("available_tabs: ").append(String.join(", ", allTabNames)).append('\n');
    }
  }

  /**
   * Appends unfiltered build tree and console output extracted from {@code root}.
   *
   * @param sb       output buffer
   * @param root     Build tool window tab root component
   * @param maxLines maximum lines per section (head of tree, trailing lines of console)
   */
  public static void appendBuildContent(StringBuilder sb, @Nullable JComponent root, int maxLines) {
    appendBuildContent(sb, root, maxLines, false);
  }

  /**
   * Appends build tree and console output extracted from {@code root}, optionally filtering the
   * tree to failure/error branches.
   *
   * @param sb           output buffer
   * @param root         Build tool window tab root component
   * @param maxLines     maximum lines per section (head of tree, trailing lines of console)
   * @param failuresOnly whether to keep only failing tree nodes and their ancestors
   */
  public static void appendBuildContent(StringBuilder sb, @Nullable JComponent root, int maxLines, boolean failuresOnly) {
    appendBuildContent(sb, root, maxLines, failuresOnly, null);
  }

  /**
   * Appends build tree and console output extracted from {@code root}, optionally filtering the
   * tree to failure/error branches and filtering console lines by {@code consoleFilter}.
   *
   * @param sb            output buffer
   * @param root          Build tool window tab root component
   * @param maxLines      maximum lines per section (head of tree, trailing/matching lines of console)
   * @param failuresOnly  whether to keep only failing tree nodes and their ancestors
   * @param consoleFilter optional regex or literal filter for console lines
   */
  public static void appendBuildContent(
      StringBuilder sb,
      @Nullable JComponent root,
      int maxLines,
      boolean failuresOnly,
      @Nullable String consoleFilter
  ) {
    appendBuildContent(sb, root, maxLines, failuresOnly, consoleFilter, 0);
  }

  /**
   * Appends build tree and console output extracted from {@code root}, optionally filtering the
   * tree to failure/error branches and filtering console lines by {@code consoleFilter} with
   * surrounding context lines.
   *
   * @param sb            output buffer
   * @param root          Build tool window tab root component
   * @param maxLines      maximum lines per section (head of tree, trailing/matching lines of console)
   * @param failuresOnly  whether to keep only failing tree nodes and their ancestors
   * @param consoleFilter optional regex or literal filter for console lines
   * @param contextLines  surrounding context lines around each {@code consoleFilter} match
   */
  public static void appendBuildContent(
      StringBuilder sb,
      @Nullable JComponent root,
      int maxLines,
      boolean failuresOnly,
      @Nullable String consoleFilter,
      int contextLines
  ) {
    appendTreeAndConsole(sb, root, root, "build tree", "build console", "build output", maxLines, failuresOnly, consoleFilter, contextLines);
  }

  /**
   * Appends unfiltered run/test tree and console output extracted from descriptor and console roots.
   *
   * @param sb             output buffer
   * @param descriptorRoot run descriptor root component (may hold the test tree)
   * @param consoleRoot    execution console root component
   * @param maxLines       maximum lines per section (head of tree, trailing lines of console)
   */
  public static void appendRunContent(
      StringBuilder sb,
      @Nullable JComponent descriptorRoot,
      @Nullable JComponent consoleRoot,
      int maxLines
  ) {
    appendRunContent(sb, descriptorRoot, consoleRoot, maxLines, false);
  }

  /**
   * Appends run/test tree and console output, falling back to {@code descriptorRoot} for trees
   * when {@code consoleRoot} wraps only the console editor.
   *
   * @param sb             output buffer
   * @param descriptorRoot run descriptor root component
   * @param consoleRoot    execution console root component
   * @param maxLines       maximum lines per section (head of tree, trailing lines of console)
   * @param failuresOnly   whether to filter the tree to failing branches
   */
  public static void appendRunContent(
      StringBuilder sb,
      @Nullable JComponent descriptorRoot,
      @Nullable JComponent consoleRoot,
      int maxLines,
      boolean failuresOnly
  ) {
    appendRunContent(sb, descriptorRoot, consoleRoot, maxLines, failuresOnly, null);
  }

  /**
   * Appends run/test tree and console output, falling back to {@code descriptorRoot} for trees
   * when {@code consoleRoot} wraps only the console editor, optionally filtering console lines.
   *
   * @param sb             output buffer
   * @param descriptorRoot run descriptor root component
   * @param consoleRoot    execution console root component
   * @param maxLines       maximum lines per section (head of tree, trailing/matching lines of console)
   * @param failuresOnly   whether to filter the tree to failing branches
   * @param consoleFilter  optional regex or literal filter for console lines
   */
  public static void appendRunContent(
      StringBuilder sb,
      @Nullable JComponent descriptorRoot,
      @Nullable JComponent consoleRoot,
      int maxLines,
      boolean failuresOnly,
      @Nullable String consoleFilter
  ) {
    appendRunContent(sb, descriptorRoot, consoleRoot, maxLines, failuresOnly, consoleFilter, 0);
  }

  /**
   * Appends run/test tree and console output, falling back to {@code descriptorRoot} for trees
   * when {@code consoleRoot} wraps only the console editor, optionally filtering console lines
   * with surrounding context lines.
   *
   * @param sb             output buffer
   * @param descriptorRoot run descriptor root component
   * @param consoleRoot    execution console root component
   * @param maxLines       maximum lines per section (head of tree, trailing/matching lines of console)
   * @param failuresOnly   whether to filter the tree to failing branches
   * @param consoleFilter  optional regex or literal filter for console lines
   * @param contextLines   surrounding context lines around each {@code consoleFilter} match
   */
  public static void appendRunContent(
      StringBuilder sb,
      @Nullable JComponent descriptorRoot,
      @Nullable JComponent consoleRoot,
      int maxLines,
      boolean failuresOnly,
      @Nullable String consoleFilter,
      int contextLines
  ) {
    JComponent primary = consoleRoot != null ? consoleRoot : descriptorRoot;
    JComponent treeFallback = (consoleRoot != null && descriptorRoot != consoleRoot) ? descriptorRoot : null;
    appendTreeAndConsole(sb, primary, treeFallback, "test/run tree", "console output", "console output", maxLines, failuresOnly, consoleFilter, contextLines);
  }

  private static void appendTreeAndConsole(
      StringBuilder sb,
      @Nullable JComponent primaryRoot,
      @Nullable JComponent treeFallbackRoot,
      String treeLabel,
      String consoleWithTreeLabel,
      String singleSectionLabel,
      int maxLines,
      boolean failuresOnly,
      @Nullable String consoleFilter,
      int contextLines
  ) {
    if (primaryRoot == null && treeFallbackRoot == null) {
      sb.append("--- ").append(singleSectionLabel).append(" ---\n(empty)");
      return;
    }

    String cleanConsoleFilter = (consoleFilter != null && !consoleFilter.isBlank()) ? consoleFilter.trim() : null;
    int safeContextLines = Math.max(0, contextLines);
    String treeText = primaryRoot != null ? extractTreesText(primaryRoot, failuresOnly) : null;
    if (treeText == null && treeFallbackRoot != null) {
      treeText = extractTreesText(treeFallbackRoot, failuresOnly);
    }
    FilteredLinesResult filteredConsole = null;
    LineSlice consoleSlice = null;
    if (cleanConsoleFilter != null) {
      filteredConsole = primaryRoot != null
          ? extractFilteredEditorsLines(primaryRoot, cleanConsoleFilter, maxLines, safeContextLines)
          : null;
      if (filteredConsole == null && treeFallbackRoot != null) {
        filteredConsole = extractFilteredEditorsLines(treeFallbackRoot, cleanConsoleFilter, maxLines, safeContextLines);
      }
    } else {
      consoleSlice = primaryRoot != null ? extractEditorsTail(primaryRoot, maxLines) : null;
      if (consoleSlice == null && treeFallbackRoot != null) {
        consoleSlice = extractEditorsTail(treeFallbackRoot, maxLines);
      }
    }

    if (treeText != null) {
      boolean noFailureWithinLimit = NO_FAILURE_WITHIN_LIMIT_PLACEHOLDER.equals(treeText);
      boolean scanTruncated = treeText.endsWith(TREE_TRUNCATED_NOTICE);
      String normalizedTreeText = treeText;
      String noticeSuffix = "\n" + TREE_TRUNCATED_NOTICE;
      if (normalizedTreeText.endsWith(noticeSuffix)) {
        normalizedTreeText = normalizedTreeText.substring(0, normalizedTreeText.length() - noticeSuffix.length());
      }
      LineSlice treeSlice = TextSliceSupport.sliceWindow(normalizedTreeText, 1, 1, maxLines, false);
      if (!treeSlice.truncated() && (scanTruncated || noFailureWithinLimit)) {
        String updatedContent = scanTruncated
            ? (treeSlice.content().isEmpty() ? TREE_TRUNCATED_NOTICE : treeSlice.content() + "\n" + TREE_TRUNCATED_NOTICE)
            : treeSlice.content();
        treeSlice = new LineSlice(
            updatedContent,
            treeSlice.startLine(),
            treeSlice.endLine(),
            treeSlice.totalLines(),
            true
        );
      }
      if (cleanConsoleFilter != null) {
        appendSliceSection(sb, treeLabel, treeSlice);
        sb.append('\n');
        appendFilteredSection(sb, consoleWithTreeLabel, cleanConsoleFilter, safeContextLines, filteredConsole);
      } else if (consoleSlice != null) {
        appendSliceSection(sb, treeLabel, treeSlice);
        sb.append('\n');
        appendSliceSection(sb, consoleWithTreeLabel, consoleSlice);
      } else {
        appendSliceSection(sb, treeLabel, treeSlice);
      }
      if (failuresOnly && (NO_FAILURE_NODES_PLACEHOLDER.equals(treeText) || noFailureWithinLimit)) {
        sb.append('\n').append(FAILURES_ONLY_FALLBACK_HINT);
      }
      return;
    }
    if (cleanConsoleFilter != null) {
      appendFilteredSection(sb, singleSectionLabel, cleanConsoleFilter, safeContextLines, filteredConsole);
      return;
    }
    appendSliceSection(sb, singleSectionLabel, consoleSlice);
  }

  /**
   * Appends a filtered console section header and matched lines (or empty/no-match placeholder) to {@code sb}.
   *
   * @param sb            output buffer
   * @param sectionLabel  section heading label
   * @param consoleFilter trimmed filter query
   * @param contextLines  number of surrounding context lines requested
   * @param result        filtered line result, or {@code null} when the source buffer was empty
   */
  static void appendFilteredSection(
      StringBuilder sb,
      String sectionLabel,
      String consoleFilter,
      int contextLines,
      @Nullable FilteredLinesResult result
  ) {
    if (result == null) {
      sb.append("console_filter: ").append(consoleFilter).append('\n');
      if (contextLines > 0) {
        sb.append("context_lines: ").append(contextLines).append('\n');
      }
      sb.append("--- ").append(sectionLabel).append(" ---\n(empty)");
      return;
    }
    sb.append("console_filter: ").append(consoleFilter).append('\n');
    if (contextLines > 0) {
      sb.append("context_lines: ").append(contextLines).append('\n');
    }
    sb.append("console_total_lines: ").append(result.totalLines()).append('\n');
    sb.append("filter_matches: ").append(result.matchedLines()).append('\n');
    sb.append("filter_shown: ").append(result.shownLines()).append('\n');
    sb.append("truncated: ").append(result.truncated()).append('\n');
    sb.append("--- ").append(sectionLabel).append(" ---\n");
    sb.append(result.matchedLines() == 0 && !result.truncated() ? "(no lines matching filter)" : result.content());
  }

  /**
   * Appends a line-slice metadata header and content (or empty placeholder) to {@code sb}.
   *
   * @param sb           output buffer
   * @param sectionLabel section heading label
   * @param slice        line slice to format, or {@code null} when empty
   */
  static void appendSliceSection(StringBuilder sb, String sectionLabel, @Nullable LineSlice slice) {
    if (slice == null) {
      sb.append("--- ").append(sectionLabel).append(" ---\n(empty)");
      return;
    }
    sb.append("total_lines: ").append(slice.totalLines()).append('\n');
    sb.append("output_start_line: ").append(slice.startLine()).append('\n');
    sb.append("output_end_line: ").append(slice.endLine()).append('\n');
    sb.append("truncated: ").append(slice.truncated()).append('\n');
    sb.append("--- ").append(sectionLabel).append(" ---\n");
    sb.append(slice.content());
  }

  /**
   * Selects a tab from {@code items} by exact case-insensitive name match.
   *
   * @param items   available tabs
   * @param tabName user-requested tab name query
   * @param nameFn  extracts a tab's display name
   * @param <T>     tab item type
   * @return exact matching tab, or {@code null} if {@code items} is empty or no exact match exists
   */
  public static <T> @Nullable T selectExactTab(
      @NotNull List<T> items,
      @Nullable String tabName,
      @NotNull Function<T, @Nullable String> nameFn
  ) {
    if (items.isEmpty() || tabName == null || tabName.isBlank()) {
      return null;
    }
    String query = tabName.trim().toLowerCase(Locale.ROOT);
    for (T item : items) {
      String name = Objects.toString(nameFn.apply(item), "").trim().toLowerCase(Locale.ROOT);
      if (name.equals(query)) {
        return item;
      }
    }
    return null;
  }

  /**
   * Selects a tab from {@code items} by exact case-insensitive name, substring match (preferring
   * {@code activeItem} among ties), {@code activeItem} when {@code tabName} is omitted, or finally
   * the last item in the list.
   *
   * @param items      available tabs
   * @param activeItem currently active tab, or {@code null}
   * @param tabName    optional user-requested tab name query
   * @param nameFn     extracts a tab's display name
   * @param <T>        tab item type
   * @return selected tab, or {@code null} if {@code items} is empty or {@code tabName} matches nothing
   */
  public static <T> @Nullable T selectTab(
      @NotNull List<T> items,
      @Nullable T activeItem,
      @Nullable String tabName,
      @NotNull Function<T, @Nullable String> nameFn
  ) {
    if (items.isEmpty()) {
      return null;
    }
    if (tabName != null && !tabName.isBlank()) {
      String query = tabName.trim().toLowerCase(Locale.ROOT);
      boolean activeInItems = activeItem != null && items.contains(activeItem);
      String activeName = activeInItems
          ? Objects.toString(nameFn.apply(activeItem), "").trim().toLowerCase(Locale.ROOT)
          : null;
      if (activeName != null && activeName.equals(query)) {
        return activeItem;
      }
      for (T item : items) {
        String name = Objects.toString(nameFn.apply(item), "").trim().toLowerCase(Locale.ROOT);
        if (name.equals(query)) {
          return item;
        }
      }
      if (activeName != null && activeName.contains(query)) {
        return activeItem;
      }
      for (T item : items) {
        String name = Objects.toString(nameFn.apply(item), "").trim().toLowerCase(Locale.ROOT);
        if (name.contains(query)) {
          return item;
        }
      }
      return null;
    }
    if (activeItem != null && items.contains(activeItem)) {
      return activeItem;
    }
    return items.getLast();
  }

  /**
   * Formats a human-readable execution status (including exit code when terminated) for {@code handler}.
   *
   * @param handler run process handler, or {@code null}
   * @return status string such as {@code "running"}, {@code "terminating"}, or {@code "terminated (exit_code=0)"}
   */
  static String describeProcessStatus(@Nullable ProcessHandler handler) {
    if (handler == null) {
      return "unknown";
    }
    if (handler.isProcessTerminated()) {
      Integer exitCode = handler.getExitCode();
      return exitCode != null ? "terminated (exit_code=" + exitCode + ")" : "terminated";
    }
    if (handler.isProcessTerminating()) {
      return "terminating";
    }
    return "running";
  }

  private static @Nullable LineSlice extractEditorsTail(Component root, int maxLines) {
    List<DocumentLineSource> sources = collectEditorLineSources(root);
    if (sources.isEmpty()) {
      return null;
    }
    return TextSliceSupport.combineLineTails(sources, maxLines, IdeToolConstants.MAX_CONTENT_CHARS);
  }

  private static @Nullable FilteredLinesResult extractFilteredEditorsLines(
      Component root,
      String consoleFilter,
      int maxLines,
      int contextLines
  ) {
    List<DocumentLineSource> sources = collectEditorLineSources(root);
    if (sources.isEmpty()) {
      return null;
    }
    return TextSliceSupport.filterSourceLines(sources, consoleFilter, maxLines, IdeToolConstants.MAX_CONTENT_CHARS, contextLines);
  }

  private static @NotNull List<DocumentLineSource> collectEditorLineSources(Component root) {
    List<EditorComponentImpl> editorComponents = new ArrayList<>();
    collectComponents(root, EditorComponentImpl.class, editorComponents);
    if (editorComponents.isEmpty()) {
      return List.of();
    }
    Set<Document> uniqueDocs = Collections.newSetFromMap(new IdentityHashMap<>());
    List<DocumentLineSource> sources = new ArrayList<>(editorComponents.size());
    for (EditorComponentImpl editorComponent : editorComponents) {
      Editor ed = editorComponent.getEditor();
      if (ed == null || ed.isDisposed()) {
        continue;
      }
      Document doc = ed.getDocument();
      if (uniqueDocs.add(doc)) {
        sources.add(new DocumentLineSource(doc));
      }
    }
    return sources;
  }

  /**
   * Extracts indented text for all {@link JTree} components under {@code root}.
   *
   * @param root Swing component subtree to inspect
   * @return rendered tree lines joined by newlines, or {@code null} if no tree nodes exist
   */
  public static @Nullable String extractTreesText(@NotNull Component root) {
    return extractTreesText(root, false);
  }

  /**
   * Extracts indented text for all {@link JTree} components under {@code root}, optionally
   * pruning branches that neither fail nor lead to a failing descendant.
   *
   * @param root         Swing component subtree to inspect
   * @param failuresOnly whether to keep only failing branches and their ancestor paths
   * @return rendered tree text, a placeholder message if {@code failuresOnly} finds no failures, or {@code null}
   */
  public static @Nullable String extractTreesText(@NotNull Component root, boolean failuresOnly) {
    List<JTree> trees = new ArrayList<>();
    collectComponents(root, JTree.class, trees);
    if (trees.isEmpty()) {
      return null;
    }
    List<String> lines = new ArrayList<>();
    boolean sawAnyTreeContent = false;
    boolean truncatedScanOrDepth = false;
    boolean hitOutputNodeLimit = false;
    int scanBudget = failuresOnly ? MAX_FAILURE_SCAN_NODES : MAX_BUILD_TREE_NODES;
    for (int i = 0; i < trees.size(); i++) {
      JTree tree = trees.get(i);
      TreeModel model = tree.getModel();
      if (model == null || model.getRoot() == null) {
        continue;
      }
      int[] scanned = {0};
      boolean[] sawContent = {false};
      boolean[] treeTruncated = {false};
      TreeCapture captured = captureTree(tree, model, model.getRoot(), tree.isRootVisible() ? 0 : -1, scanned, scanBudget, sawContent, treeTruncated);
      if (sawContent[0]) {
        sawAnyTreeContent = true;
      }
      if (treeTruncated[0]) {
        truncatedScanOrDepth = true;
      }
      TreeCapture toRender = failuresOnly ? filterFailureTree(captured) : captured;
      if (toRender != null) {
        int beforeRender = lines.size();
        renderCapturedTree(toRender, lines, MAX_BUILD_TREE_NODES);
        if (lines.size() >= MAX_BUILD_TREE_NODES && countRenderedNodes(toRender) > (lines.size() - beforeRender)) {
          hitOutputNodeLimit = true;
        }
      }
      if (lines.size() >= MAX_BUILD_TREE_NODES) {
        int[] lookaheadScanned = {0};
        for (int j = i + 1; j < trees.size(); j++) {
          JTree nextTree = trees.get(j);
          TreeModel nextModel = nextTree.getModel();
          if (nextModel != null && nextModel.getRoot() != null
              && (nextTree.isRootVisible() || nextModel.getChildCount(nextModel.getRoot()) > 0)) {
            if (!failuresOnly) {
              hitOutputNodeLimit = true;
              break;
            }
            if (lookaheadScanned[0] >= scanBudget) {
              truncatedScanOrDepth = true;
              break;
            }
            boolean[] nextTruncated = {false};
            TreeCapture nextCaptured = captureTree(
                nextTree,
                nextModel,
                nextModel.getRoot(),
                nextTree.isRootVisible() ? 0 : -1,
                lookaheadScanned,
                scanBudget,
                new boolean[]{false},
                nextTruncated
            );
            if (nextTruncated[0]) {
              truncatedScanOrDepth = true;
            }
            if (filterFailureTree(nextCaptured) != null) {
              hitOutputNodeLimit = true;
              break;
            }
          }
        }
        break;
      }
    }
    if (!lines.isEmpty()) {
      if (truncatedScanOrDepth || hitOutputNodeLimit) {
        lines.add(TREE_TRUNCATED_NOTICE);
      }
      return String.join("\n", lines);
    }
    if (failuresOnly && sawAnyTreeContent) {
      return truncatedScanOrDepth
          ? NO_FAILURE_WITHIN_LIMIT_PLACEHOLDER
          : NO_FAILURE_NODES_PLACEHOLDER;
    }
    return null;
  }

  private static int countRenderedNodes(@NotNull TreeCapture node) {
    int count = (node.depth() >= 0 && !node.text().isBlank()) ? 1 : 0;
    for (TreeCapture child : node.children()) {
      count += countRenderedNodes(child);
    }
    return count;
  }

  private static @Nullable TreeCapture captureTree(
      JTree tree,
      TreeModel model,
      Object node,
      int depth,
      int[] scanned,
      int maxScanNodes,
      boolean[] sawContent,
      boolean[] truncated
  ) {
    if (scanned[0] >= maxScanNodes || depth > MAX_BUILD_TREE_DEPTH) {
      truncated[0] = true;
      return null;
    }
    boolean leaf = model.isLeaf(node);
    String text = "";
    boolean failure = false;
    if (depth >= 0) {
      RenderedNode rendered = renderTreeNode(tree, node, leaf, scanned[0]);
      scanned[0]++;
      text = rendered.text();
      if (!text.isBlank()) {
        sawContent[0] = true;
        failure = rendered.failureCue() || isFailureNodeText(text);
      }
    }
    List<TreeCapture> childCaptures = new ArrayList<>();
    if (!leaf) {
      int childCount = model.getChildCount(node);
      if (childCount > 0 && depth >= MAX_BUILD_TREE_DEPTH) {
        truncated[0] = true;
      } else {
        for (int i = 0; i < childCount; i++) {
          if (scanned[0] >= maxScanNodes) {
            truncated[0] = true;
            break;
          }
          Object child = model.getChild(node, i);
          if (child != null) {
            TreeCapture childCapture = captureTree(tree, model, child, depth + 1, scanned, maxScanNodes, sawContent, truncated);
            if (childCapture != null) {
              childCaptures.add(childCapture);
            }
          }
        }
      }
    }
    return new TreeCapture(depth, text, failure, childCaptures);
  }

  private static @Nullable TreeCapture filterFailureTree(@Nullable TreeCapture node) {
    if (node == null) {
      return null;
    }
    boolean selfMatches = node.depth() >= 0 && node.failure();
    List<TreeCapture> keptChildren = new ArrayList<>();
    for (TreeCapture child : node.children()) {
      TreeCapture filteredChild = filterFailureTree(child);
      if (filteredChild != null) {
        keptChildren.add(filteredChild);
      }
    }
    if (selfMatches && keptChildren.isEmpty() && !node.children().isEmpty()) {
      // Preserve leaf/assertion detail children when a failing case node has no failing sub-nodes.
      return new TreeCapture(node.depth(), node.text(), node.failure(), node.children());
    }
    if (selfMatches || !keptChildren.isEmpty()) {
      return new TreeCapture(node.depth(), node.text(), node.failure(), keptChildren);
    }
    return null;
  }

  private static void renderCapturedTree(TreeCapture node, List<String> lines, int maxLines) {
    if (lines.size() >= maxLines) {
      return;
    }
    if (node.depth() >= 0 && !node.text().isBlank()) {
      String singleLine = NEWLINE_RUN_PATTERN.matcher(node.text()).replaceAll(" ").trim();
      if (!singleLine.isEmpty()) {
        lines.add("  ".repeat(node.depth()) + singleLine);
      }
    }
    for (TreeCapture child : node.children()) {
      if (lines.size() >= maxLines) {
        break;
      }
      renderCapturedTree(child, lines, maxLines);
    }
  }

  /**
   * Determines whether a tree node's text indicates an error or failure after stripping zero-count
   * phrases such as {@code "0 errors"} or {@code "no failures"}.
   *
   * @param text rendered tree node text, or {@code null}
   * @return {@code true} if failure indicators are present
   */
  public static boolean isFailureNodeText(@Nullable String text) {
    if (text == null || text.isBlank()) {
      return false;
    }
    String scrubbed = ZERO_COUNT_PATTERN.matcher(text).replaceAll(" ");
    return FAILURE_KEYWORD_PATTERN.matcher(scrubbed).find();
  }

  /**
   * Renders a single {@link JTree} node to plain text using its cell renderer or fallback conversion.
   *
   * @param tree owning tree
   * @param node tree model node
   * @param leaf whether the node is a leaf
   * @param row  display row index
   * @return rendered node text
   */
  public static String renderTreeNodeText(JTree tree, Object node, boolean leaf, int row) {
    return renderTreeNode(tree, node, leaf, row).text();
  }

  private static RenderedNode renderTreeNode(JTree tree, Object node, boolean leaf, int row) {
    TreeCellRenderer renderer = tree.getCellRenderer();
    if (renderer != null) {
      try {
        Component comp = renderer.getTreeCellRendererComponent(tree, node, false, true, leaf, row, false);
        String rendered = extractComponentText(comp);
        if (!rendered.isBlank()) {
          return new RenderedNode(rendered.trim(), hasFailureRendererCue(comp));
        }
      } catch (RuntimeException e) {
        if (e instanceof ControlFlowException) {
          throw e;
        }
      }
    }
    if (node instanceof DefaultMutableTreeNode treeNode && treeNode.getUserObject() != null) {
      return new RenderedNode(Objects.toString(treeNode.getUserObject(), "").trim(), false);
    }
    return new RenderedNode(
        Objects.toString(tree.convertValueToText(node, false, true, leaf, row, false), "").trim(),
        false
    );
  }

  private static boolean hasFailureRendererCue(@Nullable Component comp) {
    if (comp instanceof SimpleColoredComponent scc) {
      if (isFailureIcon(scc.getIcon())) {
        return true;
      }
      SimpleColoredComponent.ColoredIterator it = scc.iterator();
      while (it.hasNext()) {
        it.next();
        SimpleTextAttributes attrs = it.getTextAttributes();
        if (attrs != null && isReddishColor(attrs.getFgColor())) {
          return true;
        }
      }
      return false;
    }
    if (comp instanceof JLabel label) {
      return isFailureIcon(label.getIcon()) || isReddishColor(label.getForeground());
    }
    if (comp instanceof Container container) {
      for (Component child : container.getComponents()) {
        if (hasFailureRendererCue(child)) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean isFailureIcon(@Nullable Icon icon) {
    if (icon == null) {
      return false;
    }
    String desc = Objects.toString(icon, "").toLowerCase(Locale.ROOT);
    return desc.contains("error") || desc.contains("fail") || desc.contains("critical");
  }

  private static boolean isReddishColor(@Nullable Color color) {
    if (color == null) {
      return false;
    }
    return color.getRed() >= 160 && (color.getRed() - Math.max(color.getGreen(), color.getBlue())) >= 50;
  }

  /**
   * Extracts plain text from Swing cell-renderer components ({@link SimpleColoredComponent},
   * {@link JLabel}, {@link AbstractButton}, {@link JTextComponent}, or composite {@link Container}).
   *
   * @param comp rendered Swing component, or {@code null}
   * @return extracted plain text (empty string if none)
   */
  static String extractComponentText(@Nullable Component comp) {
    if (comp instanceof SimpleColoredComponent scc) {
      return scc.getCharSequence(false).toString();
    }
    if (comp instanceof JLabel label) {
      String text = Objects.toString(label.getText(), "");
      return TextSliceSupport.looksLikeHtml(text) ? TextSliceSupport.stripHtml(text) : text;
    }
    if (comp instanceof AbstractButton button) {
      String text = Objects.toString(button.getText(), "");
      return TextSliceSupport.looksLikeHtml(text) ? TextSliceSupport.stripHtml(text) : text;
    }
    if (comp instanceof JTextComponent textComp) {
      return Objects.toString(textComp.getText(), "");
    }
    if (comp instanceof Container container) {
      StringBuilder sb = new StringBuilder();
      for (Component child : container.getComponents()) {
        String part = extractComponentText(child);
        if (!part.isBlank()) {
          if (!sb.isEmpty()) {
            sb.append(' ');
          }
          sb.append(part.trim());
        }
      }
      return sb.toString();
    }
    return "";
  }

  /**
   * Collects all components assignable to {@code type} in {@code component}'s Swing subtree without
   * descending further inside matched components.
   *
   * @param component root Swing/AWT component
   * @param type      target component class
   * @param out       list receiving matched components
   * @param <T>       target component type
   */
  static <T extends Component> void collectComponents(Component component, Class<T> type, List<? super T> out) {
    if (type.isInstance(component)) {
      out.add(type.cast(component));
      return;
    }
    if (component instanceof Container container) {
      for (Component child : container.getComponents()) {
        collectComponents(child, type, out);
      }
    }
  }
}
