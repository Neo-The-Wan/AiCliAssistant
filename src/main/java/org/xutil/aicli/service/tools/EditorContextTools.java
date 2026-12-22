package org.xutil.aicli.service.tools;

import com.intellij.openapi.application.*;
import com.intellij.openapi.editor.*;
import com.intellij.openapi.editor.impl.*;
import com.intellij.openapi.fileEditor.*;
import com.intellij.openapi.project.*;
import com.intellij.openapi.util.*;
import com.intellij.openapi.vfs.*;
import org.jetbrains.annotations.*;
import org.xutil.aicli.service.tools.EditorDiagnosticsTools.*;
import org.xutil.aicli.service.tools.TextSliceSupport.*;

import javax.swing.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * IDE MCP tool implementations for inspecting the active editor (including embedded Diff/multi-pane
 * editors), listing open editor tabs, and navigating to specific file locations and selections.
 */
public final class EditorContextTools {

  private static final String NO_OPEN_EDITOR_SELECTION_HINT =
      "hint: Check ide_get_project_selection for a selected module, folder, or VCS/Commit item before scanning the workspace.";

  /**
   * 1-based logical caret position inside a text editor.
   *
   * @param line   1-based line number
   * @param column 1-based column number
   */
  record CaretLocation(int line, int column) {
  }

  /**
   * 1-based inclusive start and exclusive end coordinates of an editor text selection.
   *
   * @param startLine   1-based start line
   * @param startColumn 1-based start column
   * @param endLine     1-based end line
   * @param endColumn   1-based exclusive end column
   */
  record SelectionRange(int startLine, int startColumn, int endLine, int endColumn) {
  }

  /**
   * Computed clamped coordinates and document offsets for {@link #navigateTo}, guaranteed not to
   * split UTF-16 surrogate pairs.
   *
   * @param line               1-based clamped caret line
   * @param column             1-based clamped caret column
   * @param startOffset        clamped start offset in the document
   * @param applySelection     whether a non-empty forward selection should be applied
   * @param selectionEndLine   1-based selection end line
   * @param selectionEndColumn 1-based exclusive selection end column
   * @param selectionEndOffset clamped exclusive selection end offset
   */
  record NavigationPlacement(
      int line,
      int column,
      int startOffset,
      boolean applySelection,
      int selectionEndLine,
      int selectionEndColumn,
      int selectionEndOffset
  ) {
  }

  private EditorContextTools() {
  }

  /**
   * Returns metadata, cursor/selection state, live problem counts, and a bounded content window
   * for the active editor (or embedded text panes in Diff/multi-pane editors).
   *
   * @param projectPath optional open project path or name
   * @param maxLines    maximum content lines when {@code full} is {@code false}
   * @param full        when {@code true}, returns full file text up to character limits
   * @return formatted editor context report
   */
  public static @NotNull String readActiveEditor(@Nullable String projectPath, int maxLines, boolean full) {
    return readActiveEditor(projectPath, null, maxLines, full);
  }

  /**
   * Returns metadata, cursor/selection state, live problem counts, and a bounded content window
   * for the active editor or a specific open {@code requestedFilePath} tab (without changing focus
   * or cursor position), including embedded text panes in Diff/multi-pane editors.
   *
   * @param projectPath       optional open project path or name
   * @param requestedFilePath optional relative or absolute path of an open editor tab
   * @param maxLines          maximum content lines when {@code full} is {@code false}
   * @param full              when {@code true}, returns full file text up to character limits
   * @return formatted editor context report
   */
  public static @NotNull String readActiveEditor(
      @Nullable String projectPath,
      @Nullable String requestedFilePath,
      int maxLines,
      boolean full
  ) {
    return readActiveEditor(projectPath, requestedFilePath, maxLines, full, null, null, true);
  }

  /**
   * Returns metadata, cursor/selection state, live problem counts, and a bounded content window
   * for the active editor or a specific open {@code requestedFilePath} tab (without changing focus
   * or cursor position), optionally targeting an explicit 1-based line range or omitting content.
   *
   * @param projectPath       optional open project path or name
   * @param requestedFilePath optional relative or absolute path of an open editor tab
   * @param maxLines          maximum content lines when {@code full} is {@code false}
   * @param full              when {@code true}, returns full file text up to character limits
   * @param startLine         optional 1-based explicit start line
   * @param endLine           optional 1-based explicit end line
   * @param includeContent    whether to include the file content section (default {@code true})
   * @return formatted editor context report
   */
  public static @NotNull String readActiveEditor(
      @Nullable String projectPath,
      @Nullable String requestedFilePath,
      int maxLines,
      boolean full,
      @Nullable Integer startLine,
      @Nullable Integer endLine,
      boolean includeContent
  ) {
    String lineRangeError = ProjectToolSupport.validateLineRange(startLine, endLine);
    if (lineRangeError != null) {
      return lineRangeError;
    }
    List<String> projectHints = (requestedFilePath != null && !requestedFilePath.isBlank())
        ? List.of(requestedFilePath)
        : List.of();
    return ProjectToolSupport.onProjectEdt(ModalityState.any(), IdeToolConstants.EDT_TIMEOUT_MS, projectPath, projectHints, project ->
        ProjectToolSupport.read(() -> {
          FileEditorManager fem = FileEditorManager.getInstance(project);
          if (requestedFilePath != null && !requestedFilePath.isBlank()) {
            return switch (ProjectToolSupport.resolveOpenFile(project, fem, requestedFilePath)) {
              case ProjectToolSupport.FileLookup.Error(String message) -> message;
              case ProjectToolSupport.FileLookup.Found(VirtualFile vf) -> {
                FileEditor targetEditor = selectOpenFileEditor(fem, vf);
                if (targetEditor == null) {
                  yield "File is not open in an editor tab in project '" + project.getName() + "': "
                      + vf.getPath() + ". Use ide_get_file_symbols for a compact outline, ide_navigate_to to open it, or read_file to read from disk.";
                }
                Editor textEditor = (targetEditor instanceof TextEditor te) ? te.getEditor() : null;
                yield formatFileEditor(project, targetEditor, textEditor, maxLines, full, startLine, endLine, includeContent);
              }
            };
          }

          Editor activeTextEditor = fem.getSelectedTextEditor();
          FileEditor selectedEditor = fem.getSelectedEditor();
          if (activeTextEditor == null && selectedEditor instanceof TextEditor te) {
            activeTextEditor = te.getEditor();
          }
          if (activeTextEditor == null && selectedEditor == null) {
            return formatNoActiveEditorMessage(project.getName(), ProjectToolSupport.formatOtherOpenProjects(project));
          }
          return formatFileEditor(project, selectedEditor, activeTextEditor, maxLines, full, startLine, endLine, includeContent);
        })
    );
  }

  private static @Nullable FileEditor selectOpenFileEditor(@NotNull FileEditorManager fem, @NotNull VirtualFile vf) {
    FileEditor[] editors = fem.getEditors(vf);
    if (editors.length == 0) {
      return findEmbeddedEditorForFile(fem, FileDocumentManager.getInstance(), vf);
    }
    FileEditor selectedGlobal = fem.getSelectedEditor();
    if (selectedGlobal != null && Arrays.asList(editors).contains(selectedGlobal)) {
      return selectedGlobal;
    }
    FileEditor selectedForFile = fem.getSelectedEditor(vf);
    if (selectedForFile != null) {
      return selectedForFile;
    }
    for (FileEditor fe : editors) {
      if (fe instanceof TextEditor) {
        return fe;
      }
    }
    return editors[0];
  }

  /**
   * Finds the first open {@link FileEditor} whose primary or embedded text editors back {@code vf}.
   *
   * @param fem project file editor manager
   * @param fdm file document manager
   * @param vf  target virtual file
   * @return matching {@link FileEditor}, or {@code null} if none contains {@code vf}
   */
  static @Nullable FileEditor findEmbeddedEditorForFile(
      @NotNull FileEditorManager fem,
      @NotNull FileDocumentManager fdm,
      @NotNull VirtualFile vf
  ) {
    for (FileEditor fe : fem.getAllEditors()) {
      for (Editor embedded : collectTextEditors(fe)) {
        if (vf.equals(fdm.getFile(embedded.getDocument()))) {
          return fe;
        }
      }
    }
    return null;
  }

  /**
   * Returns {@code true} if {@code fileEditor} looks like a Diff or merge editor.
   *
   * @param fileEditor candidate file editor, or {@code null}
   * @return {@code true} when its name or implementation class indicates a diff view
   */
  public static boolean looksLikeDiffEditor(@Nullable FileEditor fileEditor) {
    if (fileEditor == null) {
      return false;
    }
    String name = Objects.toString(fileEditor.getName(), "").toLowerCase(Locale.ROOT);
    String simpleClass = fileEditor.getClass().getSimpleName().toLowerCase(Locale.ROOT);
    return name.contains("diff") || simpleClass.contains("diff");
  }

  private static @NotNull String formatFileEditor(
      @NotNull Project project,
      @Nullable FileEditor fileEditor,
      @Nullable Editor textEditor,
      int maxLines,
      boolean full,
      @Nullable Integer startLine,
      @Nullable Integer endLine,
      boolean includeContent
  ) {
    if (textEditor != null) {
      StringBuilder sb = new StringBuilder();
      ProjectToolSupport.appendProjectHeader(sb, project);
      appendTextEditorSection(sb, project, textEditor, maxLines, full, IdeToolConstants.MAX_CONTENT_CHARS, true, startLine, endLine, includeContent, false);
      return sb.toString();
    }
    if (fileEditor == null) {
      return formatNoActiveEditorMessage(project.getName(), ProjectToolSupport.formatOtherOpenProjects(project));
    }

    List<Editor> embedded = collectEmbeddedTextEditors(fileEditor);
    if (embedded.isEmpty()) {
      StringBuilder sb = new StringBuilder();
      ProjectToolSupport.appendProjectHeader(sb, project);
      VirtualFile vf = fileEditor.getFile();
      sb.append("file_path: ").append(vf != null ? vf.getPath() : "(non-file editor)").append('\n');
      sb.append("editor_type: non-text\n");
      sb.append("editor_name: ").append(fileEditor.getName()).append('\n');
      sb.append("modified: ").append(fileEditor.isModified()).append('\n');
      sb.append("note: Editor is not a text editor (e.g. image, preview, or designer).");
      return sb.toString();
    }

    String editorName = Objects.toString(fileEditor.getName(), "");
    boolean looksLikeDiff = looksLikeDiffEditor(fileEditor);
    if (embedded.size() == 1 && !looksLikeDiff) {
      StringBuilder singleSb = new StringBuilder();
      ProjectToolSupport.appendProjectHeader(singleSb, project);
      appendTextEditorSection(singleSb, project, embedded.getFirst(), maxLines, full, IdeToolConstants.MAX_CONTENT_CHARS, true, startLine, endLine, includeContent, false);
      return singleSb.toString();
    }
    StringBuilder sb = new StringBuilder();
    ProjectToolSupport.appendProjectHeader(sb, project);
    VirtualFile vf = fileEditor.getFile();
    sb.append("file_path: ").append(vf != null ? vf.getPath() : "(non-file editor)").append('\n');
    sb.append("editor_type: ").append(looksLikeDiff ? "diff" : "multi-pane").append('\n');
    sb.append("editor_name: ").append(editorName).append('\n');
    sb.append("modified: ").append(fileEditor.isModified()).append('\n');
    sb.append("pane_count: ").append(embedded.size()).append('\n');

    int perPaneLines = computePerPaneLines(maxLines, embedded.size(), full);
    int perPaneChars = Math.max(IdeToolConstants.MIN_PANE_CHARS, IdeToolConstants.MAX_CONTENT_CHARS / embedded.size());
    for (int i = 0; i < embedded.size(); i++) {
      Editor pane = embedded.get(i);
      boolean focused = pane.getContentComponent().isFocusOwner();
      sb.append("--- pane ").append(i + 1).append('/').append(embedded.size())
          .append(focused ? " [focused]" : "").append(" ---\n");
      appendTextEditorSection(sb, project, pane, perPaneLines, full, perPaneChars, true, startLine, endLine, includeContent, true);
      if (i + 1 < embedded.size()) {
        sb.append('\n');
      }
    }
    return sb.toString();
  }

  /**
   * Computes the per-pane line budget when splitting {@code maxLines} across {@code paneCount}
   * Diff or multi-pane editors.
   *
   * @param maxLines  requested total line budget
   * @param paneCount number of embedded text panes
   * @param full      whether full content mode is enabled
   * @return clamped per-pane line budget
   */
  static int computePerPaneLines(int maxLines, int paneCount, boolean full) {
    if (full) {
      return IdeToolConstants.MAX_ALLOWED_LINES;
    }
    int safeMaxLines = Math.max(1, maxLines);
    int safePaneCount = Math.max(1, paneCount);
    return Math.min(safeMaxLines, Math.max(IdeToolConstants.MIN_PANE_LINES, safeMaxLines / safePaneCount));
  }

  /**
   * Collects the primary or embedded non-disposed text {@link Editor} instances owned by {@code fileEditor}.
   *
   * @param fileEditor IDE file editor (text editor, diff editor, or multi-pane wrapper), or {@code null}
   * @return list of backing text editors (never {@code null})
   */
  public static @NotNull List<Editor> collectTextEditors(@Nullable FileEditor fileEditor) {
    if (fileEditor == null) {
      return List.of();
    }
    if (fileEditor instanceof TextEditor te) {
      Editor editor = te.getEditor();
      return !editor.isDisposed() ? List.of(editor) : List.of();
    }
    return collectEmbeddedTextEditors(fileEditor);
  }

  /**
   * Collects embedded non-disposed text {@link Editor} panes from a Diff or multi-pane {@link FileEditor}.
   *
   * @param selectedEditor file editor to inspect
   * @return deduplicated list of embedded text editors
   */
  static @NotNull List<Editor> collectEmbeddedTextEditors(@NotNull FileEditor selectedEditor) {
    Set<Editor> unique = Collections.newSetFromMap(new IdentityHashMap<>());
    List<Editor> result = new ArrayList<>();
    if (selectedEditor instanceof FileEditorWithTextEditors withTextEditors) {
      for (Editor ed : withTextEditors.getEmbeddedEditors()) {
        if (ed != null && !ed.isDisposed() && unique.add(ed)) {
          result.add(ed);
        }
      }
    }
    if (result.isEmpty()) {
      JComponent root = selectedEditor.getComponent();
      if (root != null) {
        List<EditorComponentImpl> components = new ArrayList<>();
        ToolWindowOutputExtractor.collectComponents(root, EditorComponentImpl.class, components);
        for (EditorComponentImpl comp : components) {
          Editor ed = comp.getEditor();
          if (ed != null && !ed.isDisposed() && unique.add(ed)) {
            result.add(ed);
          }
        }
      }
    }
    return result;
  }

  private static void appendTextEditorSection(
      StringBuilder sb,
      Project project,
      Editor editor,
      int maxLines,
      boolean full,
      int maxChars,
      boolean includeProblems,
      @Nullable Integer startLine,
      @Nullable Integer endLine,
      boolean includeContent,
      boolean includePaneAccessMetadata
  ) {
    if (editor.isDisposed()) {
      sb.append("editor_disposed: true\n");
      return;
    }
    Document doc = editor.getDocument();
    FileDocumentManager fdm = FileDocumentManager.getInstance();
    VirtualFile file = fdm.getFile(doc);
    String path = file != null ? file.getPath() : "(unsaved buffer)";
    String language = file != null ? file.getFileType().getName() : "Unknown";
    boolean unsaved = fdm.isDocumentUnsaved(doc);
    CaretModel caretModel = editor.getCaretModel();
    CaretLocation primaryCaret = caretLocationFromOffset(doc, caretModel.getOffset());
    int cursorLine = primaryCaret.line();
    SelectionModel sel = editor.getSelectionModel();

    sb.append("file_path: ").append(path).append('\n');
    sb.append("language: ").append(language).append('\n');
    sb.append("unsaved: ").append(unsaved).append('\n');
    if (includePaneAccessMetadata) {
      sb.append("pane_writable: ").append(doc.isWritable()).append('\n');
      sb.append("in_local_fs: ").append(file != null && file.isInLocalFileSystem()).append('\n');
    }
    sb.append("total_lines: ").append(doc.getLineCount()).append('\n');
    sb.append("cursor_line: ").append(cursorLine).append('\n');
    sb.append("cursor_column: ").append(primaryCaret.column()).append('\n');
    if (caretModel.getCaretCount() > 1) {
      List<CaretLocation> carets = caretModel.getAllCarets().stream()
          .map(c -> caretLocationFromOffset(doc, c.getOffset()))
          .toList();
      appendMultiCaretInfo(sb, carets, IdeToolConstants.MAX_CARETS_REPORTED);
    }
    if (includeProblems && (file == null || file.isInLocalFileSystem())) {
      ProblemCounts counts = EditorDiagnosticsTools.countDocumentProblems(doc, project);
      sb.append("problems: errors=").append(counts.errors()).append(", warnings=").append(counts.warnings()).append('\n');
    }

    int focusStartLine = cursorLine;
    int focusEndLine = cursorLine;
    List<SelectionRange> selectionRanges = caretModel.getCaretCount() > 1
        ? collectCaretSelectionRanges(doc, caretModel)
        : List.of();
    if (sel.hasSelection() || !selectionRanges.isEmpty()) {
      if (!selectionRanges.isEmpty()) {
        int minStart = Integer.MAX_VALUE;
        int maxEnd = Integer.MIN_VALUE;
        for (Caret caret : caretModel.getAllCarets()) {
          if (caret.hasSelection()) {
            int[] bounds = TextSliceSupport.offsetRangeToLineBounds(doc, caret.getSelectionStart(), caret.getSelectionEnd());
            minStart = Math.min(minStart, bounds[0]);
            maxEnd = Math.max(maxEnd, bounds[1]);
          }
        }
        focusStartLine = minStart <= maxEnd ? minStart : cursorLine;
        focusEndLine = minStart <= maxEnd ? maxEnd : cursorLine;
      } else {
        int[] bounds = TextSliceSupport.offsetRangeToLineBounds(doc, sel.getSelectionStart(), sel.getSelectionEnd());
        focusStartLine = bounds[0];
        focusEndLine = bounds[1];
      }
      sb.append("selection_start_line: ").append(focusStartLine).append('\n');
      sb.append("selection_end_line: ").append(focusEndLine).append('\n');
      appendMultiSelectionRanges(sb, selectionRanges, IdeToolConstants.MAX_CARETS_REPORTED);
      sb.append("--- selection ---\n");
      String selText = TextSliceSupport.extractSelectedText(editor, doc, sel);
      sb.append(selText);
      if (!selText.endsWith("\n")) {
        sb.append('\n');
      }
      sb.append("--- end selection ---\n");
    } else {
      sb.append("selection: (none)\n");
    }

    if (!includeContent) {
      sb.append("content_omitted: true");
      return;
    }
    LineSlice slice = TextSliceSupport.sliceDocument(doc, startLine, endLine, focusStartLine, focusEndLine, maxLines, full, maxChars);
    sb.append("content_start_line: ").append(slice.startLine()).append('\n');
    sb.append("content_end_line: ").append(slice.endLine()).append('\n');
    sb.append("truncated: ").append(slice.truncated()).append('\n');
    sb.append("--- file content ---\n");
    sb.append(slice.content());
  }

  private static @NotNull CaretLocation caretLocationFromOffset(@NotNull Document doc, int rawOffset) {
    if (doc.getLineCount() <= 0) {
      return new CaretLocation(1, 1);
    }
    int offset = Math.clamp(rawOffset, 0, doc.getTextLength());
    int line0 = doc.getLineNumber(offset);
    int col = offset - doc.getLineStartOffset(line0) + 1;
    return new CaretLocation(line0 + 1, col);
  }

  /**
   * Appends sorted, bounded 1-based caret coordinates when more than one caret is active.
   *
   * @param sb        output buffer
   * @param carets    caret locations in the editor
   * @param maxCarets maximum number of carets to list
   */
  static void appendMultiCaretInfo(
      @NotNull StringBuilder sb,
      @NotNull List<CaretLocation> carets,
      int maxCarets
  ) {
    if (carets.size() <= 1) {
      return;
    }
    List<CaretLocation> sorted = carets.stream()
        .sorted(Comparator.comparingInt(CaretLocation::line).thenComparingInt(CaretLocation::column))
        .toList();
    sb.append("caret_count: ").append(sorted.size()).append('\n');
    appendBoundedFormattedList(sb, "carets", sorted, maxCarets, loc -> loc.line() + ":" + loc.column());
  }

  private static List<SelectionRange> collectCaretSelectionRanges(@NotNull Document doc, @NotNull CaretModel caretModel) {
    List<SelectionRange> ranges = new ArrayList<>();
    for (Caret caret : caretModel.getAllCarets()) {
      if (!caret.hasSelection()) {
        continue;
      }
      CaretLocation start = caretLocationFromOffset(doc, caret.getSelectionStart());
      CaretLocation end = caretLocationFromOffset(doc, caret.getSelectionEnd());
      ranges.add(new SelectionRange(start.line(), start.column(), end.line(), end.column()));
    }
    return ranges;
  }

  /**
   * Appends sorted, bounded 1-based selection ranges when multiple carets have selections.
   *
   * @param sb        output buffer
   * @param ranges    collected per-caret selection ranges
   * @param maxRanges maximum number of ranges to list
   */
  static void appendMultiSelectionRanges(
      @NotNull StringBuilder sb,
      @NotNull List<SelectionRange> ranges,
      int maxRanges
  ) {
    if (ranges.size() <= 1) {
      return;
    }
    List<SelectionRange> sorted = ranges.stream()
        .sorted(Comparator.comparingInt(SelectionRange::startLine)
            .thenComparingInt(SelectionRange::startColumn)
            .thenComparingInt(SelectionRange::endLine)
            .thenComparingInt(SelectionRange::endColumn))
        .toList();
    appendBoundedFormattedList(
        sb,
        "selection_ranges",
        sorted,
        maxRanges,
        r -> r.startLine() + ":" + r.startColumn() + "-" + r.endLine() + ":" + r.endColumn()
    );
  }

  private static <T> void appendBoundedFormattedList(
      @NotNull StringBuilder sb,
      @NotNull String label,
      @NotNull List<T> items,
      int maxItems,
      @NotNull java.util.function.Function<T, String> formatter
  ) {
    int limit = Math.max(1, maxItems);
    int shown = Math.min(items.size(), limit);
    sb.append(label).append(": ");
    for (int i = 0; i < shown; i++) {
      if (i > 0) {
        sb.append(", ");
      }
      sb.append(formatter.apply(items.get(i)));
    }
    if (items.size() > shown) {
      sb.append(" (+").append(items.size() - shown).append(" more)");
    }
    sb.append('\n');
  }

  /**
   * Lists all open editor tabs in the resolved project, marking the active tab along with
   * language, unsaved state, and 1-based cursor coordinates.
   *
   * @param projectPath optional open project path or name
   * @return formatted list of open editors
   */
  public static @NotNull String readOpenEditors(@Nullable String projectPath) {
    return readOpenEditors(projectPath, false);
  }

  /**
   * Lists open editor tabs in the resolved project, marking the active tab along with
   * language, unsaved state, and 1-based cursor coordinates, optionally filtered to unsaved tabs.
   *
   * @param projectPath optional open project path or name
   * @param unsavedOnly when {@code true}, returns only tabs with unsaved/modified buffers
   * @return formatted list of open editors
   */
  public static @NotNull String readOpenEditors(@Nullable String projectPath, boolean unsavedOnly) {
    return ProjectToolSupport.onProjectEdt(ModalityState.any(), IdeToolConstants.EDT_TIMEOUT_MS, projectPath, project ->
        ProjectToolSupport.read(() -> {
          FileEditorManager fem = FileEditorManager.getInstance(project);
          FileEditor selectedEditor = fem.getSelectedEditor();
          FileEditor[] allEditors = fem.getAllEditors();
          FileDocumentManager fdm = FileDocumentManager.getInstance();

          List<FileEditor> targetEditors = new ArrayList<>(allEditors.length);
          for (FileEditor fe : allEditors) {
            if (!unsavedOnly || isEditorUnsavedOrModified(fe, fdm)) {
              targetEditors.add(fe);
            }
          }

          StringBuilder sb = new StringBuilder();
          ProjectToolSupport.appendProjectHeader(sb, project);
          sb.append("open_editors: ").append(allEditors.length).append('\n');
          if (unsavedOnly) {
            sb.append("showing: unsaved_only\n");
            sb.append("matching_editors: ").append(targetEditors.size()).append('\n');
          }
          if (targetEditors.isEmpty()) {
            sb.append(formatEmptyOpenEditorsTail(unsavedOnly));
            return sb.toString();
          }
          for (FileEditor fe : targetEditors) {
            boolean active = Objects.equals(fe, selectedEditor);
            VirtualFile vf = fe.getFile();
            String path = vf != null ? vf.getPath() : "(" + fe.getName() + ")";
            sb.append("- ");
            if (active) {
              sb.append("[active] ");
            }
            sb.append(path);
            if (fe instanceof TextEditor te) {
              appendOpenTextEditorDetails(sb, fe, vf, te.getEditor(), fdm);
            } else if (!looksLikeDiffEditor(fe)) {
              List<Editor> embedded = collectEmbeddedTextEditors(fe);
              if (embedded.size() == 1) {
                appendOpenTextEditorDetails(sb, fe, vf, embedded.getFirst(), fdm);
              } else {
                sb.append(" (editor=").append(fe.getName())
                    .append(", modified=").append(fe.isModified()).append(')');
              }
            } else {
              sb.append(" (editor=").append(fe.getName())
                  .append(", modified=").append(fe.isModified()).append(')');
            }
            sb.append('\n');
          }
          return sb.toString().trim();
        })
    );
  }

  private static boolean isEditorUnsavedOrModified(@NotNull FileEditor fe, @NotNull FileDocumentManager fdm) {
    if (fe instanceof TextEditor te) {
      Editor ed = te.getEditor();
      return (!ed.isDisposed() && fdm.isDocumentUnsaved(ed.getDocument())) || fe.isModified();
    }
    for (Editor ed : collectEmbeddedTextEditors(fe)) {
      if (fdm.isDocumentUnsaved(ed.getDocument())) {
        return true;
      }
    }
    return fe.isModified();
  }

  private static void appendOpenTextEditorDetails(
      @NotNull StringBuilder sb,
      @NotNull FileEditor fe,
      @Nullable VirtualFile vf,
      @NotNull Editor ed,
      @NotNull FileDocumentManager fdm
  ) {
    if (!ed.isDisposed()) {
      Document doc = ed.getDocument();
      VirtualFile resolvedFile = vf != null ? vf : fdm.getFile(doc);
      String lang = resolvedFile != null ? resolvedFile.getFileType().getName() : "Unknown";
      boolean unsaved = fdm.isDocumentUnsaved(doc);
      CaretLocation pos = caretLocationFromOffset(doc, ed.getCaretModel().getOffset());
      sb.append(" (").append(lang)
          .append(", unsaved=").append(unsaved)
          .append(", cursor=").append(pos.line()).append(':').append(pos.column()).append(')');
    } else {
      sb.append(" (editor=").append(fe.getName()).append(", disposed=true)");
    }
  }

  /**
   * Opens {@code requestedFilePath} in the IDE editor (refreshing VFS from disk with a bounded
   * modality-aware wait when newly created, externally modified, or deleted), positions the caret at
   * {@code (requestedLine, requestedColumn)}, and optionally highlights a selection up to
   * {@code (selectionEndLine, selectionEndColumn)}.
   *
   * @param projectPath        optional open project path or name
   * @param requestedFilePath  relative or absolute file path
   * @param requestedLine      optional 1-based target line (defaults to {@code 1})
   * @param requestedColumn    optional 1-based target column (defaults to {@code 1})
   * @param selectionEndLine   optional 1-based selection end line ({@code >= line})
   * @param selectionEndColumn optional 1-based selection end column (defaults to end of end line)
   * @param focus              whether to focus the opened editor tab
   * @return formatted navigation summary or error message
   */
  public static @NotNull String navigateTo(
      @Nullable String projectPath,
      @NotNull String requestedFilePath,
      @Nullable Integer requestedLine,
      @Nullable Integer requestedColumn,
      @Nullable Integer selectionEndLine,
      @Nullable Integer selectionEndColumn,
      boolean focus
  ) {
    String validationError = validateNavigationArguments(
        requestedLine, requestedColumn, selectionEndLine, selectionEndColumn
    );
    if (validationError != null) {
      return validationError;
    }
    record ProjectTarget(@Nullable Project project, @Nullable String basePath, @Nullable String error) {
    }
    ProjectTarget target = ProjectToolSupport.onProjectEdt(
        ProjectToolSupport.safeDefaultModality(),
        IdeToolConstants.EDT_TIMEOUT_MS,
        projectPath,
        List.of(requestedFilePath),
        project -> new ProjectTarget(project, project.getBasePath(), null),
        err -> new ProjectTarget(null, null, err)
    );
    if (target.error() != null || target.project() == null) {
      return Objects.requireNonNullElse(target.error(), "No open project in the IDE right now.");
    }
    Project targetProject = target.project();
    Path candidate = ProjectToolSupport.resolveCandidatePath(target.basePath(), requestedFilePath);
    if (candidate != null && needsVfsRefresh(candidate)) {
      // Refresh with bounded modality-aware wait so newly created, modified, or deleted files are current in VFS.
      ProjectToolSupport.refreshPathsBounded(List.of(candidate), false, false, IdeToolConstants.EDT_TIMEOUT_MS);
    }

    int targetLine = ProjectToolSupport.clampMinOne(requestedLine);
    int targetColumn = ProjectToolSupport.clampMinOne(requestedColumn);

    AtomicReference<CompletableFuture<Editor>> editorFutureRef = new AtomicReference<>();
    AtomicReference<VirtualFile> resolvedFileRef = new AtomicReference<>();
    AtomicReference<String> resolvedPathRef = new AtomicReference<>();
    // Use defaultModalityState so editor-opening requests are not dispatched while a modal dialog blocks input.
    String openValidation = openFileOnEdt(
        targetProject,
        requestedFilePath,
        (fem, vf) -> {
          resolvedFileRef.set(vf);
          resolvedPathRef.set(vf.getPath());
          editorFutureRef.set(
              requestOpenTextEditor(fem, new OpenFileDescriptor(targetProject, vf, targetLine - 1, targetColumn - 1), focus)
          );
        }
    );
    if (!openValidation.isEmpty()) {
      return openValidation;
    }

    Editor openedEditor = awaitFuture(editorFutureRef.get(), "Timed out waiting for the IDE editor to open.");
    if (openedEditor == null) {
      return openNonTextFileAndFormat(targetProject, requestedFilePath, resolvedFileRef.get(), resolvedPathRef.get(), focus);
    }

    String knownPath = resolvedPathRef.get();
    return ProjectToolSupport.onResolvedProjectEdt(ModalityState.defaultModalityState(), IdeToolConstants.EDT_TIMEOUT_MS, targetProject, project ->
        WriteIntentReadAction.compute((Computable<String>) () -> {
          if (openedEditor.isDisposed()) {
            return "Editor closed before navigation completed: " + requestedFilePath.trim();
          }
          String resolvedPath = knownPath != null ? knownPath : requestedFilePath.trim();
          return applyCaretOrSelectionAndFormat(
              project,
              openedEditor,
              resolvedPath,
              targetLine,
              targetColumn,
              selectionEndLine,
              selectionEndColumn,
              focus
          );
        })
    );
  }

  private static @NotNull String openNonTextFileAndFormat(
      @NotNull Project targetProject,
      @NotNull String requestedFilePath,
      @Nullable VirtualFile alreadyResolvedFile,
      @Nullable String knownResolvedPath,
      boolean focus
  ) {
    AtomicReference<CompletableFuture<FileEditorComposite>> compositeFutureRef = new AtomicReference<>();
    AtomicReference<String> resolvedPathRef = new AtomicReference<>(knownResolvedPath);
    if (alreadyResolvedFile != null && alreadyResolvedFile.isValid()) {
      String openError = ProjectToolSupport.onResolvedProjectEdt(ModalityState.defaultModalityState(), IdeToolConstants.EDT_TIMEOUT_MS, targetProject, project ->
          WriteIntentReadAction.compute((Computable<String>) () -> {
            if (!alreadyResolvedFile.isValid()) {
              return "";
            }
            resolvedPathRef.set(alreadyResolvedFile.getPath());
            compositeFutureRef.set(requestOpenFile(FileEditorManager.getInstance(project), alreadyResolvedFile, focus));
            return "";
          })
      );
      if (!openError.isEmpty()) {
        return openError;
      }
    }
    if (compositeFutureRef.get() == null) {
      String validation = openFileOnEdt(
          targetProject,
          requestedFilePath,
          (fem, vf) -> {
            resolvedPathRef.set(vf.getPath());
            compositeFutureRef.set(requestOpenFile(fem, vf, focus));
          }
      );
      if (!validation.isEmpty()) {
        return validation;
      }
    }

    FileEditorComposite composite = awaitFuture(compositeFutureRef.get(), "Timed out waiting for the IDE editor to open.");
    String knownPath = resolvedPathRef.get();
    String displayPath = knownPath != null ? knownPath : requestedFilePath.trim();
    return ProjectToolSupport.onResolvedProjectEdt(ModalityState.defaultModalityState(), IdeToolConstants.EDT_TIMEOUT_MS, targetProject, project ->
        ProjectToolSupport.read(() -> {
          List<FileEditor> opened = composite != null ? composite.getAllEditors() : List.of();
          if (opened.isEmpty()) {
            return "Failed to open editor for: " + displayPath;
          }
          StringBuilder sb = new StringBuilder();
          ProjectToolSupport.appendProjectHeader(sb, project);
          sb.append("file_path: ").append(displayPath).append('\n');
          sb.append("opened_as: ").append(opened.get(0).getName()).append('\n');
          sb.append("focused: ").append(focus);
          return sb.toString();
        })
    );
  }

  private static @NotNull String openFileOnEdt(
      @NotNull Project targetProject,
      @NotNull String requestedFilePath,
      @NotNull java.util.function.BiConsumer<FileEditorManager, VirtualFile> onValidFile
  ) {
    return ProjectToolSupport.onResolvedProjectEdt(ModalityState.defaultModalityState(), IdeToolConstants.EDT_TIMEOUT_MS, targetProject, project ->
        WriteIntentReadAction.compute((Computable<String>) () -> {
          FileEditorManager fem = FileEditorManager.getInstance(project);
          return switch (ProjectToolSupport.resolveOpenFile(project, fem, requestedFilePath)) {
            case ProjectToolSupport.FileLookup.Error(String message) -> message;
            case ProjectToolSupport.FileLookup.Found(VirtualFile vf) -> {
              onValidFile.accept(fem, vf);
              yield "";
            }
          };
        })
    );
  }

  private static @NotNull String applyCaretOrSelectionAndFormat(
      @NotNull Project project,
      @NotNull Editor editor,
      @NotNull String filePath,
      int targetLine,
      int targetColumn,
      @Nullable Integer selectionEndLine,
      @Nullable Integer selectionEndColumn,
      boolean focus
  ) {
    Document doc = editor.getDocument();
    NavigationPlacement placement = computeNavigationPlacement(
        doc, targetLine, targetColumn, selectionEndLine, selectionEndColumn
    );
    if (placement.applySelection()) {
      unfoldRange(editor, placement.startOffset(), placement.selectionEndOffset());
      editor.getCaretModel().removeSecondaryCarets();
      editor.getCaretModel().moveToOffset(placement.startOffset());
      editor.getSelectionModel().setSelection(placement.startOffset(), placement.selectionEndOffset());
    } else {
      unfoldRange(editor, placement.startOffset(), placement.startOffset());
      editor.getCaretModel().removeSecondaryCarets();
      editor.getSelectionModel().removeSelection();
      editor.getCaretModel().moveToOffset(placement.startOffset());
    }
    editor.getScrollingModel().scrollToCaret(ScrollType.CENTER);

    StringBuilder sb = new StringBuilder();
    ProjectToolSupport.appendProjectHeader(sb, project);
    sb.append("file_path: ").append(filePath).append('\n');
    sb.append("line: ").append(placement.line()).append('\n');
    sb.append("column: ").append(placement.column()).append('\n');
    if (placement.applySelection()) {
      sb.append("selection_start: ").append(placement.line()).append(':').append(placement.column()).append('\n');
      sb.append("selection_end: ").append(placement.selectionEndLine()).append(':').append(placement.selectionEndColumn()).append('\n');
    } else if (selectionEndLine != null) {
      sb.append("selection_skipped: empty_or_reversed_range\n");
    }
    sb.append("focused: ").append(focus);
    return sb.toString();
  }

  private static void unfoldRange(@NotNull Editor editor, int startOffset, int endOffset) {
    FoldingModel foldingModel = editor.getFoldingModel();
    foldingModel.runBatchFoldingOperation(() -> {
      for (FoldRegion region : foldingModel.getAllFoldRegions()) {
        if (!region.isExpanded()
            && region.isValid()
            && !region.shouldNeverExpand()
            && region.getStartOffset() <= endOffset
            && region.getEndOffset() >= startOffset) {
          region.setExpanded(true);
        }
      }
    });
  }

  /**
   * Computes clamped 1-based caret and optional selection coordinates for {@code doc}, adjusting
   * offsets outside UTF-16 surrogate pairs and updating the reported columns accordingly.
   *
   * @param doc                target editor document
   * @param targetLine         clamped minimum 1-based line ({@code >= 1})
   * @param targetColumn       clamped minimum 1-based column ({@code >= 1})
   * @param selectionEndLine   optional 1-based selection end line
   * @param selectionEndColumn optional 1-based exclusive selection end column
   * @return resolved {@link NavigationPlacement}
   */
  static @NotNull NavigationPlacement computeNavigationPlacement(
      @NotNull Document doc,
      int targetLine,
      int targetColumn,
      @Nullable Integer selectionEndLine,
      @Nullable Integer selectionEndColumn
  ) {
    int lineCount = doc.getLineCount();
    int totalLines = Math.max(1, lineCount);
    int clampedLine = Math.min(targetLine, totalLines);
    int lineStart;
    int lineEnd;
    if (lineCount == 0) {
      lineStart = 0;
      lineEnd = 0;
    } else {
      int line0 = clampedLine - 1;
      lineStart = doc.getLineStartOffset(line0);
      lineEnd = doc.getLineEndOffset(line0);
    }
    int maxCol = (lineEnd - lineStart) + 1;
    int clampedInputColumn = Math.min(targetColumn, maxCol);
    int startOffset = adjustOutOfSurrogatePair(doc.getCharsSequence(), lineStart + (clampedInputColumn - 1), false);
    int clampedColumn = (startOffset - lineStart) + 1;

    boolean appliedSelection = false;
    int actualSelEndLine = clampedLine;
    int actualSelEndColumn = clampedColumn;
    int selectionEndOffset = startOffset;
    if (lineCount > 0 && selectionEndLine != null && selectionEndLine >= targetLine) {
      actualSelEndLine = Math.min(selectionEndLine, totalLines);
      int endLine0 = actualSelEndLine - 1;
      int endLineStart = doc.getLineStartOffset(endLine0);
      int endLineEnd = doc.getLineEndOffset(endLine0);
      int endOffset;
      if (selectionEndColumn != null) {
        int clampedEndColInput = Math.max(1, selectionEndColumn);
        int endMaxCol = (endLineEnd - endLineStart) + 1;
        int clampedEndCol = Math.min(clampedEndColInput, endMaxCol);
        endOffset = adjustOutOfSurrogatePair(doc.getCharsSequence(), endLineStart + (clampedEndCol - 1), true);
        actualSelEndColumn = (endOffset - endLineStart) + 1;
      } else {
        endOffset = endLineEnd;
        actualSelEndColumn = (endLineEnd - endLineStart) + 1;
      }
      if (endOffset > startOffset) {
        appliedSelection = true;
        selectionEndOffset = endOffset;
      }
    }
    return new NavigationPlacement(
        clampedLine,
        clampedColumn,
        startOffset,
        appliedSelection,
        actualSelEndLine,
        actualSelEndColumn,
        selectionEndOffset
    );
  }

  /**
   * Validates optional 1-based cursor and selection arguments for {@code ide_navigate_to}.
   *
   * @param requestedLine      optional 1-based target line
   * @param requestedColumn    optional 1-based target column
   * @param selectionEndLine   optional 1-based selection end line
   * @param selectionEndColumn optional 1-based selection end column
   * @return error message when invalid, or {@code null} when valid
   */
  static @Nullable String validateNavigationArguments(
      @Nullable Integer requestedLine,
      @Nullable Integer requestedColumn,
      @Nullable Integer selectionEndLine,
      @Nullable Integer selectionEndColumn
  ) {
    if (requestedLine != null && requestedLine < 1) {
      return "Invalid line range: line (" + requestedLine + ") must be >= 1.";
    }
    if (requestedColumn != null && requestedColumn < 1) {
      return "Invalid line range: column (" + requestedColumn + ") must be >= 1.";
    }
    if (selectionEndLine != null && selectionEndLine < 1) {
      return "Invalid line range: selection_end_line (" + selectionEndLine + ") must be >= 1.";
    }
    if (selectionEndColumn != null && selectionEndColumn < 1) {
      return "Invalid line range: selection_end_column (" + selectionEndColumn + ") must be >= 1.";
    }
    if (selectionEndColumn != null && selectionEndLine == null) {
      return "Invalid parameter 'selection_end_column': requires 'selection_end_line'.";
    }
    int startLine = requestedLine != null ? requestedLine : 1;
    if (selectionEndLine != null && selectionEndLine < startLine) {
      return "Invalid line range: selection_end_line (" + selectionEndLine + ") must be >= line (" + startLine + ").";
    }
    return null;
  }

  private static boolean needsVfsRefresh(@NotNull Path candidate) {
    record VfsState(boolean directory, boolean fileModified, long length, long timeStamp) {
    }
    VfsState vfsState = ProjectToolSupport.read(() -> {
      VirtualFile existingVf = LocalFileSystem.getInstance().findFileByNioFile(candidate);
      if (existingVf == null) {
        return null;
      }
      return new VfsState(
          existingVf.isDirectory(),
          FileDocumentManager.getInstance().isFileModified(existingVf),
          existingVf.getLength(),
          existingVf.getTimeStamp()
      );
    });
    boolean diskExists = Files.exists(candidate);
    if (vfsState == null) {
      return diskExists;
    }
    if (!diskExists || vfsState.directory() != Files.isDirectory(candidate)) {
      return true;
    }
    return isDiskFileOutOfSync(candidate, vfsState.fileModified(), vfsState.length(), vfsState.timeStamp());
  }

  private static boolean isDiskFileOutOfSync(
      @NotNull Path candidate,
      boolean fileModified,
      long vfsLength,
      long vfsTimeStamp
  ) {
    try {
      if (fileModified || !Files.isRegularFile(candidate)) {
        return false;
      }
      return Files.size(candidate) != vfsLength
          || Files.getLastModifiedTime(candidate).toMillis() != vfsTimeStamp;
    } catch (Exception ignored) {
      return false;
    }
  }

  private static int adjustOutOfSurrogatePair(@NotNull CharSequence text, int offset, boolean advanceToEnd) {
    if (offset > 0 && offset < text.length()
        && Character.isHighSurrogate(text.charAt(offset - 1))
        && Character.isLowSurrogate(text.charAt(offset))) {
      return advanceToEnd ? offset + 1 : offset - 1;
    }
    return offset;
  }

  @SuppressWarnings("UnstableApiUsage")
  private static @NotNull CompletableFuture<Editor> requestOpenTextEditor(
      @NotNull FileEditorManager fem,
      @NotNull OpenFileDescriptor descriptor,
      boolean focus
  ) {
    return fem.requestOpenTextEditor(descriptor, FileEditorOpenRequest.withFocus(focus));
  }

  @SuppressWarnings("UnstableApiUsage")
  private static @NotNull CompletableFuture<FileEditorComposite> requestOpenFile(
      @NotNull FileEditorManager fem,
      @NotNull VirtualFile vf,
      boolean focus
  ) {
    return fem.requestOpenFile(vf, FileEditorOpenRequest.withFocus(focus));
  }

  private static <T> @Nullable T awaitFuture(@NotNull CompletableFuture<T> future, @NotNull String timeoutMessage) {
    if (ApplicationManager.getApplication().isDispatchThread() && !future.isDone()) {
      throw new IllegalStateException("Cannot block on async editor open from the IDE UI thread.");
    }
    return ProjectToolSupport.awaitFuture(
        future,
        IdeToolConstants.EDT_TIMEOUT_MS,
        timeoutMessage,
        "Interrupted while waiting for the IDE editor to open.",
        "Editor open request was cancelled."
    );
  }

  /**
   * Formats the empty-state message when no editor tab is active, guiding the caller toward
   * {@code ide_get_project_selection}.
   *
   * @param projectName resolved project display name
   * @return formatted informational message
   */
  static @NotNull String formatNoActiveEditorMessage(@NotNull String projectName) {
    return formatNoActiveEditorMessage(projectName, null);
  }

  /**
   * Formats the empty-state message when no editor tab is active, optionally listing
   * {@code otherOpenProjects} and guiding the caller toward {@code ide_get_project_selection}.
   *
   * @param projectName       resolved project display name
   * @param otherOpenProjects comma-separated summary of other open projects, or {@code null}
   * @return formatted informational message
   */
  static @NotNull String formatNoActiveEditorMessage(@NotNull String projectName, @Nullable String otherOpenProjects) {
    StringBuilder sb = new StringBuilder("No active editor in project '").append(projectName).append("' right now.\n");
    if (otherOpenProjects != null && !otherOpenProjects.isBlank()) {
      sb.append("other_open_projects: ").append(otherOpenProjects).append('\n');
    }
    return sb.append(NO_OPEN_EDITOR_SELECTION_HINT).toString();
  }

  /**
   * Formats the trailing message when {@code readOpenEditors} finds zero matching tabs, adding a
   * selection-check hint unless {@code unsavedOnly} filtering is active.
   *
   * @param unsavedOnly whether only unsaved/modified tabs were requested
   * @return formatted empty-list tail text
   */
  static @NotNull String formatEmptyOpenEditorsTail(boolean unsavedOnly) {
    if (unsavedOnly) {
      return "(no unsaved open editors)";
    }
    return "(no open editors)\n" + NO_OPEN_EDITOR_SELECTION_HINT;
  }
}
