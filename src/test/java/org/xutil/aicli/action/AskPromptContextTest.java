package org.xutil.aicli.action;

import com.intellij.dvcs.branch.*;
import com.intellij.execution.ui.*;
import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.vcs.*;
import com.intellij.openapi.vcs.changes.*;
import com.intellij.openapi.vcs.history.*;
import com.intellij.openapi.vfs.*;
import com.intellij.testFramework.*;
import com.intellij.util.ui.*;
import com.intellij.vcs.log.*;
import org.jetbrains.annotations.*;
import org.junit.jupiter.api.*;
import org.xutil.aicli.settings.*;
import org.xutil.aicli.settings.AiCliSettings.*;
import org.xutil.aicli.vcs.*;

import javax.swing.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link AskPromptContext}.
 */
class AskPromptContextTest {

  /**
   * Verifies Build, Run, and Unit Tests output context formatting, excerpt truncation, and
   * output-context flag behavior.
   */
  @Test
  void buildAndRunOutputContextsFormatPromptsWithTabAndExcerpt() {
    AskPromptContext buildNoTab = AskPromptContext.buildOutput(null, null);
    assertTrue(buildNoTab.isOutputContext());
    assertEquals("Build output", buildNoTab.summary());
    assertEquals(
        "Explain — inspect the last build output (use ide_get_last_build_output with failures_only: true).",
        buildNoTab.buildPrompt("Explain")
    );

    AskPromptContext buildWithTabAndExcerpt = AskPromptContext.buildOutput(
        "compile-app",
        "error:\ncannot find symbol\tFooBar"
    );
    assertEquals("Build: compile-app", buildWithTabAndExcerpt.summary());
    assertEquals(
        "Find and fix issues — inspect the build output for tab 'compile-app' "
            + "(focusing on \"error: cannot find symbol FooBar\") "
            + "(use ide_get_last_build_output with failures_only: true).",
        buildWithTabAndExcerpt.buildPrompt("Find and fix issues")
    );

    AskPromptContext runCtx = AskPromptContext.runOutput("AppTest", null, false);
    assertTrue(runCtx.isOutputContext());
    assertEquals("Run: AppTest", runCtx.summary());
    assertEquals(
        "Explain — inspect the run/test output for tab 'AppTest' "
            + "(use ide_get_last_run_output with failures_only: true).",
        runCtx.buildPrompt("Explain")
    );

    AskPromptContext unitTestCtx = AskPromptContext.runOutput("SolutionTests", "AuthTests.ShouldRejectExpiredToken", true);
    assertTrue(unitTestCtx.isOutputContext());
    assertEquals("Unit Tests: SolutionTests", unitTestCtx.summary());
    assertEquals(
        "Find and fix issues — inspect the unit test output for tab 'SolutionTests' "
            + "(focusing on \"AuthTests.ShouldRejectExpiredToken\") "
            + "(use ide_get_last_run_output with failures_only: true).",
        unitTestCtx.buildPrompt("Find and fix issues")
    );

    String longExcerpt = "x".repeat(200);
    String sanitized = AskPromptContext.sanitizeExcerpt(longExcerpt);
    assertNotNull(sanitized);
    assertEquals(120, sanitized.length());
    assertTrue(sanitized.endsWith("…"));

    String emojiAtCut = "x".repeat(118) + "\uD83D\uDE00tail";
    String sanitizedEmoji = AskPromptContext.sanitizeExcerpt(emojiAtCut);
    assertNotNull(sanitizedEmoji);
    assertFalse(Character.isHighSurrogate(sanitizedEmoji.charAt(sanitizedEmoji.length() - 2)));
    assertTrue(sanitizedEmoji.endsWith("…"));
  }

  /**
   * Verifies explicit response language instructions are appended cleanly while {@code AUTO} preserves
   * the prompt unchanged.
   */
  @Test
  void buildPromptAppendsExplicitResponseLanguageInstruction() {
    AskPromptContext selection = AskPromptContext.editorSelection("src/App.java", 10, 12);
    assertEquals(
        "Explain — inspect lines 10-12 of src/App.java (use ide_get_active_editor).",
        selection.buildPrompt("Explain", ResponseLanguage.AUTO)
    );
    assertEquals(
        "Explain — inspect lines 10-12 of src/App.java (use ide_get_active_editor). Respond in French.",
        selection.buildPrompt("Explain", ResponseLanguage.FRENCH)
    );

    AskPromptContext project = AskPromptContext.projectContext("Demo");
    assertEquals(
        "Summarize architecture. Respond in English.",
        project.buildPrompt("Summarize architecture", ResponseLanguage.ENGLISH)
    );
    assertEquals(
        "Why does this fail? Respond in French.",
        project.buildPrompt("Why does this fail?", ResponseLanguage.FRENCH)
    );
    assertEquals(
        "Why does this fail? Respond in Dutch.",
        project.buildPrompt("Why does this fail?", ResponseLanguage.DUTCH)
    );
    assertEquals(
        "Why does this fail? Respond in German.",
        project.buildPrompt("Why does this fail?", ResponseLanguage.GERMAN)
    );
    assertEquals("", project.buildPrompt("   ", ResponseLanguage.FRENCH));

    AskPromptContext diffSelection = AskPromptContext.editorSelection("(active diff)", 4, 9);
    assertEquals("Active diff:4-9", diffSelection.summary());
    assertEquals(
        "Review — inspect lines 4-9 in the active diff (use ide_get_active_editor).",
        diffSelection.buildPrompt("Review")
    );

    AskPromptContext diffCursor = AskPromptContext.editorCursor("(active diff)", 15);
    assertEquals("Active diff:15", diffCursor.summary());
    assertEquals(
        "Explain — inspect around line 15 in the active diff (use ide_get_active_editor).",
        diffCursor.buildPrompt("Explain")
    );

    assertEquals(
        "Explain — inspect around line 15 in the active diff (detached diff pane; run git diff/git show or use ide_get_vcs_diff, project_path: \"/proj\").",
        AskPromptContext.editorCursor("(active diff)", 15, false).withProjectPath("/proj").buildPrompt("Explain")
    );

    AskPromptContext wholeDiffWithFile = AskPromptContext.diffEditor("src/App.java");
    assertEquals("Diff: src/App.java", wholeDiffWithFile.summary());
    assertEquals(
        "Review — inspect the active diff (src/App.java) (use ide_get_active_editor).",
        wholeDiffWithFile.buildPrompt("Review")
    );

    AskPromptContext wholeDiffUnnamed = AskPromptContext.diffEditor(null);
    assertEquals("Active diff", wholeDiffUnnamed.summary());
    assertEquals(
        "Review — inspect the active diff (use ide_get_active_editor).",
        wholeDiffUnnamed.buildPrompt("Review")
    );

    AskPromptContext previewEditor = AskPromptContext.nonTextEditor("assets/logo.png");
    assertEquals("assets/logo.png", previewEditor.summary());
    assertEquals(
        "Describe — inspect assets/logo.png in the active editor (use ide_get_active_editor).",
        previewEditor.buildPrompt("Describe")
    );
  }

  /**
   * Verifies compact single-line prompt formatting across editor selection, editor cursor,
   * multi-file selection, and project-level fallback contexts.
   */
  @Test
  void buildPromptFormatsAllContextKindsAndSanitizesWhitespace() {
    AskPromptContext multiLine = AskPromptContext.editorSelection("src/App.java", 12, 24);
    assertEquals("src/App.java:12-24", multiLine.summary());
    assertEquals(
        "Explain; how this works — inspect lines 12-24 of src/App.java (use ide_get_active_editor).",
        multiLine.buildPrompt("Explain\nhow\tthis works")
    );
    assertEquals(
        "Check the following: null input; empty list. Then report!",
        AskPromptContext.formatSingleLineInstruction("  Check the following:\r\n\r\n  null\tinput\n  empty list.\nThen report!  ")
    );
    assertEquals(
        "Why? Because: A, B; C… D",
        AskPromptContext.formatSingleLineInstruction("Why?\nBecause:\nA,\nB;\nC…\nD")
    );

    AskPromptContext singleLine = AskPromptContext.editorSelection("(unsaved buffer)", 7, 7);
    assertEquals(
        "Review — inspect line 7 in the active editor (use ide_get_active_editor).",
        singleLine.buildPrompt("Review")
    );

    AskPromptContext cursor = AskPromptContext.editorCursor("src/App.java", 42);
    assertEquals("src/App.java:42", cursor.summary());
    assertEquals(
        "Fix bug — inspect src/App.java around line 42 (use ide_get_active_editor).",
        cursor.buildPrompt("Fix bug")
    );

    AskPromptContext fewFiles = AskPromptContext.files(List.of("src/A.java", "src/B.java", "src/A.java"));
    assertEquals("2 selected items", fewFiles.summary());
    assertEquals(
        "Refactor — inspect src/A.java, src/B.java (use ide_get_project_selection or read_file).",
        fewFiles.buildPrompt("Refactor")
    );

    AskPromptContext manyFiles = AskPromptContext.files(List.of("a.java", "b.java", "c.java", "d.java", "e.java"));
    assertEquals(
        "Review — inspect the 5 selected items (a.java, b.java, c.java, +2 more) (use ide_get_project_selection).",
        manyFiles.buildPrompt("Review")
    );

    AskPromptContext project = AskPromptContext.projectContext("Demo");
    assertEquals("Project Demo", project.summary());
    assertEquals("Summarize architecture", project.buildPrompt("Summarize architecture"));
    assertEquals(
        "Summarize architecture — project: \"C:\\Work\\My 'Demo'\".",
        project.withProjectPath("C:\\Work\\My \"Demo\"").buildPrompt("Summarize architecture")
    );
    assertEquals("", project.buildPrompt("   \r\n "));
  }

  /**
   * Verifies the Ask AI CLI dialog input area uses the IDE UI label font rather than Swing's
   * monospaced default text-area font.
   */
  @Test
  void dialogInputAreaUsesIdeLabelFont() {
    JTextArea area = new JTextArea(4, 48);
    AskAiCliDialog.applyInputAreaAppearance(area);
    JBFont expected = JBFont.label();
    assertEquals(expected.getFamily(), area.getFont().getFamily());
    assertEquals(expected.getSize(), area.getFont().getSize());
    assertTrue(area.getLineWrap());
    assertTrue(area.getWrapStyleWord());
  }

  /**
   * Verifies that all shared submenu/dialog presets instantiate cleanly and produce non-blank prompts.
   */
  @Test
  void presetActionsAndDefinitionsAreConsistent() {
    assertEquals(6, AskAiCliPresetAction.PRESETS.size());
    AskPromptContext ctx = AskPromptContext.editorCursor("src/App.java", 10);
    for (AskAiCliPresetAction.Preset preset : AskAiCliPresetAction.PRESETS) {
      assertFalse(preset.label().isBlank());
      assertTrue(ctx.buildPrompt(preset.instruction()).startsWith(preset.instruction()));
    }
    assertNotNull(new AskAiCliPresetAction.Document());
    assertNotNull(new AskAiCliPresetAction.Explain());
    assertNotNull(new AskAiCliPresetAction.Fix());
    assertNotNull(new AskAiCliPresetAction.Review());
    assertNotNull(new AskAiCliPresetAction.Simplify());
    assertNotNull(new AskAiCliPresetAction.Test());

    AskPromptContext buildCtx = AskPromptContext.buildOutput("Build", null);
    List<String> outputLabels = AskAiCliPresetAction.presetsForContext(buildCtx).stream()
        .map(AskAiCliPresetAction.Preset::label)
        .toList();
    assertEquals(List.of("Explain", "Fix"), outputLabels);
    List<String> allLabels = AskAiCliPresetAction.presetsForContext(ctx).stream()
        .map(AskAiCliPresetAction.Preset::label)
        .toList();
    assertEquals(List.of("Document", "Explain", "Fix", "Review", "Simplify", "Test"), allLabels);
  }

  /**
   * Verifies the Ask AI CLI dialog backend selector and toolbar split-action group expose both CLIs cleanly.
   */
  @Test
  void dialogSelectorAndToolbarSplitGroupExposeBothBackends() {
    assertEquals(AiCliBackend.ANTIGRAVITY, AiCliSettings.defaultCliBackend());

    var selector = AskAiCliDialog.createBackendSelector(AiCliBackend.COPILOT);
    assertEquals(AiCliBackend.COPILOT, selector.getSelectedItem());
    assertEquals(2, selector.getItemCount());
    assertEquals(AiCliBackend.ANTIGRAVITY, selector.getItemAt(0));
    assertEquals(AiCliBackend.COPILOT, selector.getItemAt(1));

    var antigravityAction = new OpenCliBackendAction.Antigravity();
    var copilotAction = new OpenCliBackendAction.Copilot();
    assertEquals(AiCliBackend.ANTIGRAVITY, antigravityAction.backend());
    assertEquals(AiCliBackend.COPILOT, copilotAction.backend());

    StartSessionSplitAction splitAction = new StartSessionSplitAction();
    assertTrue(splitAction.isDumbAware());
    assertFalse(splitAction.useDynamicSplitButton());
    assertTrue(splitAction.isGroupPresentationDependsOnSelectedAction());

    AnAction[] children = splitAction.getActionGroup().getChildren(null);
    assertEquals(5, children.length);
    assertInstanceOf(OpenCliBackendAction.Antigravity.class, children[0]);
    assertInstanceOf(OpenCliBackendAction.Copilot.class, children[1]);
    assertInstanceOf(Separator.class, children[2]);
    assertInstanceOf(StartSessionSplitAction.SetDefaultBackendAction.class, children[3]);
    assertInstanceOf(StartSessionSplitAction.SetDefaultBackendAction.class, children[4]);
    assertEquals(
        AiCliBackend.ANTIGRAVITY,
        ((StartSessionSplitAction.SetDefaultBackendAction) children[3]).backend()
    );
    assertEquals(
        AiCliBackend.COPILOT,
        ((StartSessionSplitAction.SetDefaultBackendAction) children[4]).backend()
    );
  }

  /**
   * Verifies text editor path resolution classifies non-local diff panes as {@code (active diff)}
   * while preserving local file paths and normal unsaved buffers.
   */
  @Test
  void resolveTextEditorDisplayPathHandlesDiffAndLocalFiles() {
    LightVirtualFile headRevision = new LightVirtualFile("App.java", "class App {}");
    assertEquals("(active diff)", AskPromptContext.resolveTextEditorDisplayPath(headRevision, true, "/repo"));
    assertEquals("(active diff)", AskPromptContext.resolveTextEditorDisplayPath(null, true, "/repo"));
    assertEquals("(unsaved buffer)", AskPromptContext.resolveTextEditorDisplayPath(null, false, "/repo"));
    assertEquals("/App.java", AskPromptContext.resolveTextEditorDisplayPath(headRevision, false, "/repo"));

    VirtualFile localStub = new LightVirtualFile("App.java", "class App {}") {
      @Override
      public boolean isInLocalFileSystem() {
        return true;
      }

      @Override
      public @NotNull String getPath() {
        return "/repo/src/App.java";
      }
    };
    assertEquals("src/App.java", AskPromptContext.resolveTextEditorDisplayPath(localStub, true, "/repo"));

    // Leading-slash synthetic LightVirtualFile diff titles must be filtered when non-local,
    // while local files and nested non-local paths remain allowed.
    LightVirtualFile leadingSlashDiff = new LightVirtualFile("Diff", "");
    LightVirtualFile suffixedDiff = new LightVirtualFile("App.java - Diff", "");
    LightVirtualFile localRootDiff = new LightVirtualFile("Diff.java", "class Diff {}") {
      @Override
      public boolean isInLocalFileSystem() {
        return true;
      }
    };
    assertTrue(AskPromptContext.looksLikeSyntheticDiffPath("Diff"));
    assertTrue(AskPromptContext.looksLikeSyntheticDiffPath("/Diff"));
    assertTrue(AskPromptContext.looksLikeSyntheticDiffPath("/App.java - Diff"));
    assertFalse(AskPromptContext.looksLikeSyntheticDiffPath("jar:///repo/lib.jar!/pkg/DiffHelper.class"));
    assertFalse(AskPromptContext.isAllowedSelectedVirtualFile(leadingSlashDiff));
    assertFalse(AskPromptContext.isAllowedSelectedVirtualFile(suffixedDiff));
    assertTrue(AskPromptContext.isAllowedSelectedVirtualFile(localRootDiff));
  }

  /**
   * Verifies Git Log and Compare Branches contexts format summaries and prompts with branch ranges,
   * commit hashes, and file selections.
   */
  @Test
  @SuppressWarnings({"deprecation", "removal"})
  void vcsLogAndBranchComparisonContextsFormatPromptsAndExtractDataKeys() {
    AskPromptContext fileInBranchCompare = AskPromptContext.files(
        List.of("src/Auth.java"),
        new AskPromptContext.VcsContext("main..feature/auth", List.of("a1b2c3d4"), "Fix refresh", null)
    );
    assertEquals("src/Auth.java (main..feature/auth)", fileInBranchCompare.summary());
    assertEquals(
        "Review — inspect src/Auth.java in branch comparison main..feature/auth (commit a1b2c3d4) "
            + "(run git diff/git show to inspect the compared changes, or use ide_get_project_selection).",
        fileInBranchCompare.buildPrompt("Review")
    );

    AskPromptContext rangeOnly = AskPromptContext.vcsLog(
        new AskPromptContext.VcsContext("main..feature/auth", List.of(), null, null)
    );
    assertEquals("Compare main..feature/auth", rangeOnly.summary());
    assertEquals(
        "Explain — inspect branch comparison main..feature/auth "
            + "(run git diff main..feature/auth and git log main..feature/auth). Respond in French.",
        rangeOnly.buildPrompt("Explain", ResponseLanguage.FRENCH)
    );

    AskPromptContext singleCommit = AskPromptContext.vcsLog(
        new AskPromptContext.VcsContext(null, List.of("deadbeef"), "Handle \"null\" tokens", null)
    );
    assertEquals("Commit deadbeef: Handle \"null\" tokens", singleCommit.summary());
    assertEquals(
        "Review — inspect commit deadbeef (\"Handle 'null' tokens\") "
            + "(run git show deadbeef to inspect the changes).",
        singleCommit.buildPrompt("Review")
    );

    AskPromptContext manyCommits = AskPromptContext.vcsLog(
        new AskPromptContext.VcsContext("main..dev", List.of("1111aaaa", "2222bbbb", "3333cccc", "4444dddd"), null, null)
    );
    assertEquals("4 selected commits (main..dev)", manyCommits.summary());
    assertEquals(
        "Summarize — inspect the 4 selected commits (1111aaaa, 2222bbbb, 3333cccc, +1 more) "
            + "in branch comparison main..dev (run git show / git diff to inspect the changes).",
        manyCommits.buildPrompt("Summarize")
    );

    AskPromptContext vcsLogMultiProj = AskPromptContext.vcsLog(
        new AskPromptContext.VcsContext(null, List.of("1111aaaa"), "Fix auth", null)
    ).withProjectPath("backend");
    assertEquals(
        "Review — inspect commit 1111aaaa (\"Fix auth\") in project \"backend\" "
            + "(run git show 1111aaaa to inspect the changes).",
        vcsLogMultiProj.buildPrompt("Review")
    );

    AskPromptContext singleRevisionChange = AskPromptContext.vcsLog(
        new AskPromptContext.VcsContext(null, List.of(), null, "cafe1234")
    );
    assertEquals(
        "Review — inspect revision cafe1234 (run git show cafe1234).",
        singleRevisionChange.buildPrompt("Review")
    );

    AskPromptContext unsafeBranchRange = AskPromptContext.vcsLog(
        new AskPromptContext.VcsContext("main..feat$(id)", List.of(), null, null)
    );
    String unsafeBranchPrompt = unsafeBranchRange.buildPrompt("Review");
    assertFalse(unsafeBranchPrompt.contains("git diff main..feat$(id)"));
    assertFalse(unsafeBranchPrompt.contains("git log main..feat$(id)"));
    assertTrue(unsafeBranchPrompt.contains("inspect the branch comparison with git diff/git log"));

    AskPromptContext unsafeOptionRef = AskPromptContext.vcsLog(
        new AskPromptContext.VcsContext(null, List.of(), null, "--output=/tmp/pwn")
    );
    String unsafeOptionPrompt = unsafeOptionRef.buildPrompt("Review");
    assertFalse(unsafeOptionPrompt.contains("git show --output=/tmp/pwn"));

    for (String rangeWithOption : List.of("main..--exec=id", "main...--exec=id")) {
      String optionRangePrompt = AskPromptContext.vcsLog(
          new AskPromptContext.VcsContext(rangeWithOption, List.of(), null, null)
      ).buildPrompt("Review");
      assertFalse(optionRangePrompt.contains("git diff " + rangeWithOption));
      assertFalse(optionRangePrompt.contains("git log " + rangeWithOption));
    }

    AskPromptContext unsafeCommitRef = AskPromptContext.vcsLog(
        new AskPromptContext.VcsContext(null, List.of("HEAD;whoami"), null, null)
    );
    String unsafeCommitPrompt = unsafeCommitRef.buildPrompt("Review");
    assertFalse(unsafeCommitPrompt.contains("git show HEAD;whoami"));

    AskPromptContext multilinePaths = AskPromptContext.files(List.of("src/a\nb.java"))
        .withProjectPath("proj\nname");
    String multilinePrompt = multilinePaths.buildPrompt("Review");
    assertFalse(multilinePrompt.contains("\n"));
    assertFalse(multilinePrompt.contains("\r"));

    AskPromptContext buildQuotedExcerpt = AskPromptContext.buildOutput(
        "compile",
        "cannot find \"Foo\""
    );
    assertEquals(
        "Fix — inspect the build output for tab 'compile' (focusing on \"cannot find 'Foo'\") "
            + "(use ide_get_last_build_output with failures_only: true).",
        buildQuotedExcerpt.buildPrompt("Fix")
    );

    VcsLogUi stubLogUi = new StubLogUi(List.of("main..feature/login"));
    VcsRevisionNumber rev1 = new StubRevNum("0123456789abcdef0123456789abcdef01234567");
    Change change = new Change(new StubContentRevision("aaaa1111bbbb2222"), new StubContentRevision("cccc3333dddd4444"));
    DataContext ctx = dataId -> switch (dataId) {
      case "Vcs.Log.Ui" -> stubLogUi;
      case "VCS_REVISION_NUMBERS" -> new VcsRevisionNumber[]{rev1};
      case "VCS_COMMIT_SUBJECTS" -> new String[]{"Implement OAuth flow"};
      case "vcs.Change" -> new Change[]{change};
      default -> null;
    };

    AskPromptContext.VcsContext extracted = AskPromptContext.extractVcsContext(ctx);
    assertEquals("main..feature/login", extracted.branchRange());
    assertEquals(List.of("01234567"), extracted.commitRefs());
    assertEquals("Implement OAuth flow", extracted.commitSubject());
    assertEquals("aaaa1111..cccc3333", extracted.changeRange());

    StubCompareBranchesDiffPanel diffPanel = new StubCompareBranchesDiffPanel("main", "feature/login", false);
    assertEquals("main..feature/login", VcsInternalFieldReflector.extractComparePanelRangeFromFields(diffPanel));

    StubCompareBranchesDiffPanel swappedPanel = new StubCompareBranchesDiffPanel("main", "feature/login", true);
    assertEquals("feature/login..main", VcsInternalFieldReflector.extractComparePanelRangeFromFields(swappedPanel));

    StubCompareBranchesDiffPanelSub subPanel = new StubCompareBranchesDiffPanelSub("main", "feature/sub", false);
    assertEquals("main..feature/sub", VcsInternalFieldReflector.extractComparePanelRangeFromFields(subPanel));

    // Uncommitted local change (before=HEAD, after=null) must not fabricate a committed revision range.
    Change localEdit = new Change(new StubContentRevision("aaaa1111bbbb2222"), null);
    DataContext localCtx = dataId -> switch (dataId) {
      case "vcs.Change" -> new Change[]{localEdit};
      default -> null;
    };
    assertNull(AskPromptContext.extractVcsContext(localCtx).changeRange());

    // Multiple range filters must not join with ", " into an invalid git CLI argument.
    VcsLogUi multiRangeUi = new StubLogUi(List.of("main..a", "dev..b"));
    DataContext multiRangeCtx = dataId -> switch (dataId) {
      case "Vcs.Log.Ui" -> multiRangeUi;
      default -> null;
    };
    assertNull(AskPromptContext.extractVcsContext(multiRangeCtx).branchRange());
  }

  private static final class StubCompareSettings implements DvcsCompareSettings {
    private boolean swapped;

    StubCompareSettings(boolean swapped) {
      this.swapped = swapped;
    }

    @Override
    public boolean shouldSwapSidesInCompareBranches() {
      return swapped;
    }

    @Override
    public void setSwapSidesInCompareBranches(boolean value) {
      this.swapped = value;
    }
  }

  private static class StubCompareBranchesDiffPanel {
    @SuppressWarnings("unused")
    private final String myBranchName;
    @SuppressWarnings("unused")
    private final String myCurrentBranchName;
    @SuppressWarnings("unused")
    private final DvcsCompareSettings myVcsSettings;

    StubCompareBranchesDiffPanel(String branchName, String currentBranchName, boolean swapped) {
      this.myBranchName = branchName;
      this.myCurrentBranchName = currentBranchName;
      this.myVcsSettings = new StubCompareSettings(swapped);
    }
  }

  private static final class StubCompareBranchesDiffPanelSub extends StubCompareBranchesDiffPanel {
    StubCompareBranchesDiffPanelSub(String branchName, String currentBranchName, boolean swapped) {
      super(branchName, currentBranchName, swapped);
    }
  }

  private static final class StubRangeFilter implements VcsLogRangeFilter {
    private final List<String> ranges;

    StubRangeFilter(List<String> ranges) {
      this.ranges = ranges;
    }

    @Override
    public @NotNull List<RefRange> getRanges() {
      return List.of();
    }

    @Override
    public @NotNull Collection<String> getTextPresentation() {
      return ranges;
    }

    @Override
    public @NotNull String getDisplayText() {
      return String.join(", ", ranges);
    }
  }

  private static final class StubFilterCollection implements VcsLogFilterCollection {
    private final VcsLogRangeFilter rangeFilter;

    StubFilterCollection(VcsLogRangeFilter rangeFilter) {
      this.rangeFilter = rangeFilter;
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T extends VcsLogFilter> T get(@NotNull FilterKey<T> key) {
      return key == RANGE_FILTER ? (T) rangeFilter : null;
    }

    @Override
    public @NotNull Collection<VcsLogFilter> getFilters() {
      return rangeFilter != null ? List.of(rangeFilter) : List.of();
    }
  }

  private static final class StubLogUi implements VcsLogUi {
    private final VcsLogFilterUi filterUi;

    StubLogUi(List<String> ranges) {
      VcsLogFilterCollection collection = new StubFilterCollection(new StubRangeFilter(ranges));
      this.filterUi = () -> collection;
    }

    @Override
    public @NotNull String getId() {
      return "stub";
    }

    @Override
    public @NotNull VcsLogFilterUi getFilterUi() {
      return filterUi;
    }

    @Override
    public @NotNull VcsLogDataPack getDataPack() {
      throw new UnsupportedOperationException();
    }

    @Override
    public void addLogListener(@NotNull VcsLogListener listener) {
    }

    @Override
    public void removeLogListener(@NotNull VcsLogListener listener) {
    }
  }

  private record StubRevNum(String value) implements VcsRevisionNumber {
    @Override
    public @NotNull String asString() {
      return value;
    }

    @Override
    public int compareTo(@NotNull VcsRevisionNumber o) {
      return value.compareTo(o.asString());
    }
  }

  private static final class StubContentRevision implements ContentRevision {
    private final VcsRevisionNumber rev;
    private final FilePath file = new LocalFilePath("/repo/Auth.java", false);

    StubContentRevision(String rev) {
      this.rev = new StubRevNum(rev);
    }

    @Override
    public @Nullable String getContent() {
      return null;
    }

    @Override
    public @NotNull FilePath getFile() {
      return file;
    }

    @Override
    public @NotNull VcsRevisionNumber getRevisionNumber() {
      return rev;
    }
  }

  /**
   * Verifies {@code isInspectableTextEditor} rejects one-line and untitled mini-editors while
   * accepting main and diff editors.
   */
  @Test
  void inspectableTextEditorFiltersOutOneLineAndUntitledEditors() {
    com.intellij.openapi.editor.Document doc = new com.intellij.openapi.editor.impl.DocumentImpl("hello");
    com.intellij.openapi.editor.Editor mainEditor = proxyEditor(doc, com.intellij.openapi.editor.EditorKind.MAIN_EDITOR, false);
    com.intellij.openapi.editor.Editor oneLineEditor = proxyEditor(doc, com.intellij.openapi.editor.EditorKind.MAIN_EDITOR, true);
    com.intellij.openapi.editor.Editor untypedMiniEditor = proxyEditor(doc, com.intellij.openapi.editor.EditorKind.UNTYPED, false);
    com.intellij.openapi.editor.Editor consoleEditor = proxyEditor(doc, com.intellij.openapi.editor.EditorKind.CONSOLE, false);
    com.intellij.openapi.editor.Editor diffEditor = proxyEditor(doc, com.intellij.openapi.editor.EditorKind.DIFF, false);

    assertTrue(AskPromptContext.isInspectableTextEditor(mainEditor, null));
    assertTrue(AskPromptContext.isInspectableTextEditor(diffEditor, null));
    assertFalse(AskPromptContext.isInspectableTextEditor(oneLineEditor, null));
    assertFalse(AskPromptContext.isInspectableTextEditor(untypedMiniEditor, null));
    assertFalse(AskPromptContext.isInspectableTextEditor(consoleEditor, null));

    com.intellij.openapi.editor.Editor previewEditor =
        proxyEditor(doc, com.intellij.openapi.editor.EditorKind.PREVIEW, false);
    assertTrue(AskPromptContext.isActiveEditorTab(mainEditor, null, null));
    assertFalse(AskPromptContext.isActiveEditorTab(previewEditor, null, null));
    assertFalse(AskPromptContext.isActiveEditorTab(diffEditor, null, null));
    assertFalse(AskPromptContext.isActiveEditorTab(untypedMiniEditor, null, null));
  }

  /**
   * Verifies cursor line computation clamps offsets past the end and on empty documents.
   */
  @Test
  void cursorLineFromDocumentClampsOffsetsPastEndAndEmptyDocuments() {
    com.intellij.openapi.editor.Document doc = new com.intellij.openapi.editor.impl.DocumentImpl("line1\nline2");
    assertEquals(2, AskPromptContext.cursorLineFromDocument(doc, 999));
    assertEquals(1, AskPromptContext.cursorLineFromDocument(doc, -5));
    assertEquals(1, AskPromptContext.cursorLineFromDocument(new com.intellij.openapi.editor.impl.DocumentImpl(""), 0));
  }

  /**
   * Verifies tool window context menus do not fall back to the background active editor.
   */
  @Test
  @SuppressWarnings("removal")
  void toolWindowContextMenusDoNotFallBackToBackgroundActiveEditor() {
    DataContext projectViewCtx = dataId -> PlatformDataKeys.TOOL_WINDOW_ID.getName().equals(dataId) ? "Project" : null;
    DataContext editorCtx = dataId -> null;

    assertFalse(AskPromptContext.shouldFallbackToActiveFileEditor(true, projectViewCtx));
    assertTrue(AskPromptContext.shouldFallbackToActiveFileEditor(false, projectViewCtx));
    assertTrue(AskPromptContext.shouldFallbackToActiveFileEditor(true, editorCtx));
  }

  /**
   * Verifies VCS context and output tab formatting sanitize multiline inputs and escape project paths.
   */
  @Test
  void vcsContextAndOutputTabSanitizeMultilineInputsAndEscapeProjectPath() {
    AskPromptContext.VcsContext multiLineVcs = new AskPromptContext.VcsContext(
        "main..\nfeature", List.of("abc\t123"), "Subject", "111..\r\n222"
    );
    assertEquals("main.. feature", multiLineVcs.branchRange());
    assertEquals(List.of("abc 123"), multiLineVcs.commitRefs());
    assertEquals("111.. 222", multiLineVcs.changeRange());

    AskPromptContext buildMultiLineTab = AskPromptContext.buildOutput("Build\nTab", null)
        .withProjectPath("C:\\Work\\My \"Repo\"");
    String prompt = buildMultiLineTab.buildPrompt("Explain");
    assertFalse(prompt.contains("\n"));
    assertTrue(prompt.contains("tab 'Build Tab'"));
    assertTrue(prompt.contains("project_path: \"C:\\\\Work\\\\My \\\"Repo\\\"\""));
  }

  /**
   * Verifies VCS internal-field reflection diagnostics and runtime {@link ExecutionConsole}
   * wrapper unwrapping/error tracking.
   */
  @Test
  void reflectionDiagnosticsVerifyVcsFieldsAndRuntimeConsoleWrappers() {
    VcsPlatformBridge vcsBridge = VcsPlatformBridge.getInstance();
    assertNotNull(vcsBridge, "Expected VcsPlatformBridge via ServiceLoader in test classpath");
    VcsPlatformBridge.ReflectionDiagnostics vcsDiagnostics = vcsBridge.checkReflectionDiagnostics();
    assertTrue(vcsDiagnostics.changesBrowserPopupGroupAvailable());
    assertTrue(vcsDiagnostics.compareBranchesRangeAvailable());

    ConsoleWrapperReflector.resetDiagnosticsForTest();
    try {
      ExecutionConsole targetConsole = new LeafExecutionConsole();
      WrappedExecutionConsole wrapper = new WrappedExecutionConsole(targetConsole, false);
      assertTrue(ConsoleWrapperReflector.consoleMatchesOrWraps(wrapper, targetConsole));
      ConsoleWrapperReflector.ConsoleWrapperDiagnostics matched = ConsoleWrapperReflector.diagnostics();
      assertEquals(1, matched.unwrappedMatchCount());
      assertEquals("WrappedExecutionConsole", matched.lastMatchedClass());
      assertEquals(0, matched.invocationErrorCount());

      WrappedExecutionConsole throwingWrapper = new WrappedExecutionConsole(targetConsole, true);
      assertFalse(ConsoleWrapperReflector.consoleMatchesOrWraps(throwingWrapper, targetConsole));
      ConsoleWrapperReflector.ConsoleWrapperDiagnostics afterError = ConsoleWrapperReflector.diagnostics();
      assertEquals(1, afterError.invocationErrorCount());
      assertEquals("WrappedExecutionConsole", afterError.lastErrorClass());

      PublicConsoleWrapper publicInterfaceWrapper = new PackagePrivateInterfaceWrapper(targetConsole);
      assertTrue(ConsoleWrapperReflector.consoleMatchesOrWraps(publicInterfaceWrapper, targetConsole));
      assertEquals(2, ConsoleWrapperReflector.diagnostics().unwrappedMatchCount());

      PublicConsoleWrapper publicNestedInPrivateOuter = new PrivateOuter.PublicNestedWrapper(targetConsole);
      assertTrue(ConsoleWrapperReflector.consoleMatchesOrWraps(publicNestedInPrivateOuter, targetConsole));
      assertEquals(3, ConsoleWrapperReflector.diagnostics().unwrappedMatchCount());

      PublicInheritedWrapper inheritedWrapper = new PublicInheritedWrapper(targetConsole);
      assertTrue(ConsoleWrapperReflector.consoleMatchesOrWraps(inheritedWrapper, targetConsole));
      assertEquals(4, ConsoleWrapperReflector.diagnostics().unwrappedMatchCount());

      ExecutionConsole cancelledWrapper = new CancelledExecutionConsole();
      assertThrows(
          TestControlFlowException.class,
          () -> ConsoleWrapperReflector.consoleMatchesOrWraps(cancelledWrapper, targetConsole)
      );
      assertEquals(1, ConsoleWrapperReflector.diagnostics().invocationErrorCount());

      // Depth 4 (3 hops to throwingWrapper) must exit before invoking the discarded 4th hop.
      ExecutionConsole fourHopWrapper = new WrappedExecutionConsole(
          new WrappedExecutionConsole(
              new WrappedExecutionConsole(throwingWrapper, false),
              false
          ),
          false
      );
      assertFalse(ConsoleWrapperReflector.consoleMatchesOrWraps(fourHopWrapper, targetConsole));
      assertEquals(1, ConsoleWrapperReflector.diagnostics().invocationErrorCount());
    } finally {
      ConsoleWrapperReflector.resetDiagnosticsForTest();
    }
  }

  /**
   * Verifies that non-tab editor contexts (such as tool-window Preview Diff right panes or
   * detached Diff windows) hint {@code read_file} for local files and {@code git diff/git show} /
   * {@code ide_get_vcs_diff} instead of {@code ide_get_active_editor} for synthetic diff panes.
   */
  @Test
  void previewDiffLocalFileHintsReadFileInsteadOfActiveEditor() {
    String selectionPrompt = AskPromptContext.editorSelection("src/App.java", 10, 15, false).buildPrompt("Review");
    assertTrue(selectionPrompt.contains("lines 10-15 of src/App.java (use read_file)."));
    assertFalse(selectionPrompt.contains("ide_get_active_editor"));

    String cursorPrompt = AskPromptContext.editorCursor("src/App.java", 42, false).buildPrompt("Explain");
    assertTrue(cursorPrompt.contains("src/App.java around line 42 (use read_file)."));
    assertFalse(cursorPrompt.contains("ide_get_active_editor"));

    String syntheticDiffPrompt = AskPromptContext.editorSelection("(active diff)", 5, 9, false).buildPrompt("Review");
    assertTrue(syntheticDiffPrompt.contains("lines 5-9 in the active diff (detached diff pane; run git diff/git show or use ide_get_vcs_diff)."));
    assertFalse(syntheticDiffPrompt.contains("ide_get_active_editor"));
    assertFalse(syntheticDiffPrompt.contains("read_file"));

    String multiProjectPreviewSelection = AskPromptContext.editorSelection("src/App.java", 10, 15, false)
        .withProjectPath("/work/ProjectB")
        .buildPrompt("Review");
    assertTrue(multiProjectPreviewSelection.contains("lines 10-15 of src/App.java (in project \"/work/ProjectB\"; use read_file)."));

    String multiProjectPreviewCursor = AskPromptContext.editorCursor("src/App.java", 42, false)
        .withProjectPath("/work/ProjectB")
        .buildPrompt("Explain");
    assertTrue(multiProjectPreviewCursor.contains("src/App.java around line 42 (in project \"/work/ProjectB\"; use read_file)."));
  }

  /**
   * Public console wrapper interface fixture for reflection unwrapping tests.
   */
  public interface PublicConsoleWrapper extends ExecutionConsole {
    /**
     * Returns the wrapped execution console.
     *
     * @return wrapped console
     */
    ExecutionConsole getConsole();
  }

  private static final class PrivateOuter {
    public static final class PublicNestedWrapper implements PublicConsoleWrapper {
      private final ExecutionConsole inner;

      PublicNestedWrapper(ExecutionConsole inner) {
        this.inner = inner;
      }

      @Override
      public ExecutionConsole getConsole() {
        return inner;
      }

      @Override
      public @NotNull JComponent getComponent() {
        return new JPanel();
      }

      @Override
      public JComponent getPreferredFocusableComponent() {
        return getComponent();
      }

      @Override
      public void dispose() {
      }
    }
  }

  private static class PackagePrivateBaseWrapper implements ExecutionConsole {
    private final ExecutionConsole inner;

    PackagePrivateBaseWrapper(ExecutionConsole inner) {
      this.inner = inner;
    }

    /**
     * Returns the wrapped inner console instance.
     *
     * @return wrapped console
     */
    public ExecutionConsole getConsole() {
      return inner;
    }

    @Override
    public @NotNull JComponent getComponent() {
      return new JPanel();
    }

    @Override
    public JComponent getPreferredFocusableComponent() {
      return getComponent();
    }

    @Override
    public void dispose() {
    }
  }

  /**
   * Public wrapper inheriting its console accessor from a package-private base class.
   */
  public static final class PublicInheritedWrapper extends PackagePrivateBaseWrapper {
    /**
     * Creates a wrapper around the given console.
     *
     * @param inner wrapped console
     */
    PublicInheritedWrapper(ExecutionConsole inner) {
      super(inner);
    }
  }

  private static final class PackagePrivateInterfaceWrapper implements PublicConsoleWrapper {
    private final ExecutionConsole inner;

    PackagePrivateInterfaceWrapper(ExecutionConsole inner) {
      this.inner = inner;
    }

    @Override
    public ExecutionConsole getConsole() {
      return inner;
    }

    @Override
    public @NotNull JComponent getComponent() {
      return new JPanel();
    }

    @Override
    public JComponent getPreferredFocusableComponent() {
      return getComponent();
    }

    @Override
    public void dispose() {
    }
  }

  private static final class LeafExecutionConsole implements ExecutionConsole {
    @Override
    public @NotNull JComponent getComponent() {
      return new JPanel();
    }

    @Override
    public JComponent getPreferredFocusableComponent() {
      return getComponent();
    }

    @Override
    public void dispose() {
    }
  }

  private static final class TestControlFlowException extends RuntimeException
      implements com.intellij.openapi.diagnostic.ControlFlowException {
    TestControlFlowException() {
      super("cancelled");
    }
  }

  /**
   * Test fixture console whose unwrapping throws a cancellation exception.
   */
  @SuppressWarnings("unused")
  public static final class CancelledExecutionConsole implements ExecutionConsole {
    /**
     * Creates the cancelling test console fixture.
     */
    public CancelledExecutionConsole() {
    }

    /**
     * Throws a test control-flow cancellation exception.
     *
     * @return never returns normally
     */
    public ExecutionConsole getConsole() {
      throw new TestControlFlowException();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public @NotNull JComponent getComponent() {
      return new JPanel();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public JComponent getPreferredFocusableComponent() {
      return getComponent();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void dispose() {
    }
  }

  @SuppressWarnings("unused")
  private static final class WrappedExecutionConsole implements ExecutionConsole {
    private final ExecutionConsole inner;
    private final boolean failOnAccess;

    WrappedExecutionConsole(ExecutionConsole inner, boolean failOnAccess) {
      this.inner = inner;
      this.failOnAccess = failOnAccess;
    }

    public ExecutionConsole getConsole() {
      if (failOnAccess) {
        throw new IllegalStateException("wrapper failure");
      }
      return inner;
    }

    @Override
    public @NotNull JComponent getComponent() {
      return new JPanel();
    }

    @Override
    public JComponent getPreferredFocusableComponent() {
      return getComponent();
    }

    @Override
    public void dispose() {
    }
  }

  private static com.intellij.openapi.editor.Editor proxyEditor(
      com.intellij.openapi.editor.Document doc,
      com.intellij.openapi.editor.EditorKind kind,
      boolean oneLine
  ) {
    return (com.intellij.openapi.editor.Editor) java.lang.reflect.Proxy.newProxyInstance(
        AskPromptContextTest.class.getClassLoader(),
        new Class<?>[]{com.intellij.openapi.editor.Editor.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "isDisposed" -> false;
          case "isOneLineMode" -> oneLine;
          case "getEditorKind" -> kind;
          case "getDocument" -> doc;
          default -> null;
        }
    );
  }
}
