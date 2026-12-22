package org.xutil.aicli.service.tools;

import com.intellij.codeInsight.*;
import com.intellij.codeInsight.navigation.actions.*;
import com.intellij.ide.structureView.*;
import com.intellij.ide.util.gotoByName.*;
import com.intellij.ide.util.treeView.smartTree.*;
import com.intellij.lang.injection.*;
import com.intellij.navigation.*;
import com.intellij.openapi.*;
import com.intellij.openapi.application.*;
import com.intellij.openapi.diagnostic.*;
import com.intellij.openapi.editor.*;
import com.intellij.openapi.fileEditor.*;
import com.intellij.openapi.progress.*;
import com.intellij.openapi.project.*;
import com.intellij.openapi.util.*;
import com.intellij.openapi.vfs.*;
import com.intellij.psi.*;
import com.intellij.psi.codeStyle.*;
import com.intellij.psi.search.*;
import com.intellij.psi.search.searches.*;
import com.intellij.psi.util.*;
import com.intellij.util.indexing.*;
import com.intellij.util.text.matching.*;
import org.jetbrains.annotations.*;

import java.nio.file.*;
import java.util.*;
import java.util.function.*;

/**
 * PSI-backed LSP-like IDE MCP tool implementations ({@code ide_find_references},
 * {@code ide_get_file_symbols}, {@code ide_get_implementations}, and {@code ide_go_to_definition}).
 */
public final class SymbolNavigationTools {

  private static final Logger LOG = Logger.getInstance(SymbolNavigationTools.class);

  /**
   * Standard response returned when PSI operations are invoked while IDE indices are updating.
   */
  static final String INDEXING_MESSAGE =
      "IDE is currently indexing (dumb_mode), retry or check ide_get_ide_status.";

  /**
   * Maximum symbol names inspected per ranked {@code GotoSymbolModel2} lookup.
   */
  static final int MAX_SYMBOL_NAME_SCAN = 10_000;

  /**
   * Minimum number of top-ranked symbol name candidates kept during name resolution.
   */
  static final int MIN_RANKED_SYMBOL_NAMES = 10;
  private static final int MAX_DISAMBIGUATED_REFERENCE_TARGETS = 3;
  private static final int MAX_DISAMBIGUATED_SYMBOL_NAMES = 5;

  private record RankedNamesResult(@NotNull List<String> names, boolean hitScanLimit) {
  }

  private record PreparedTarget(
      @Nullable Project project,
      @Nullable VirtualFile file,
      @Nullable String error
  ) {
    static PreparedTarget ok(@NotNull Project project, @Nullable VirtualFile file) {
      return new PreparedTarget(project, file, null);
    }

    static PreparedTarget error(@NotNull String message) {
      return new PreparedTarget(null, null, message);
    }
  }

  /**
   * Single semantic usage, implementation, or definition location formatted for PSI symbol tools
   * ({@code ide_find_references}, {@code ide_get_implementations}, and {@code ide_go_to_definition}).
   *
   * @param filePath normalized project-relative or absolute file path
   * @param line     1-based source line number (or {@code 0} when unavailable)
   * @param column   1-based source column number (or {@code 0} when unavailable)
   * @param lineText trimmed single-line source excerpt or symbol label
   */
  record ReferenceHit(
      @NotNull String filePath,
      int line,
      int column,
      @NotNull String lineText
  ) {
  }

  /**
   * Single outline entry formatted for {@code ide_get_file_symbols}.
   *
   * @param depth     0-based nesting depth inside the file outline
   * @param label     formatted declaration label
   * @param detail    optional signature or type detail, or {@code null}
   * @param startLine 1-based starting line number
   * @param endLine   1-based ending line number
   */
  record OutlineNode(
      int depth,
      @NotNull String label,
      @Nullable String detail,
      int startLine,
      int endLine
  ) {
  }

  private record TargetResolution(
      @NotNull List<PsiElement> targets,
      boolean hitScanLimit,
      @Nullable String error
  ) {
    static TargetResolution ok(@NotNull List<PsiElement> targets, boolean hitScanLimit) {
      return new TargetResolution(targets, hitScanLimit, null);
    }

    static TargetResolution error(@NotNull String message) {
      return new TargetResolution(List.of(), false, message);
    }
  }

  private record NamedTargetLookup(
      @NotNull List<PsiElement> targets,
      boolean hitScanLimit
  ) {
  }

  private record PathPrefixResolution(
      @Nullable String normalizedPrefix,
      @Nullable VirtualFile prefixVf,
      @Nullable String error
  ) {
  }

  /**
   * Parsed {@code symbol_name} query splitting optional {@code qualifier.shortName} segments.
   *
   * @param full      trimmed full query string
   * @param shortName short member/type name to look up in the symbol index
   * @param qualifier optional enclosing class/namespace qualifier, or {@code null}
   */
  record SymbolQuery(
      @NotNull String full,
      @NotNull String shortName,
      @Nullable String qualifier
  ) {
  }

  /**
   * 1-based inclusive line span of a PSI outline element.
   *
   * @param startLine 1-based start line (or {@code 0} when unavailable)
   * @param endLine   1-based end line (or {@code 0} when unavailable)
   */
  record LineSpan(int startLine, int endLine) {
    /**
     * Sentinel span used when a structure node has no resolvable document range.
     */
    static final LineSpan EMPTY = new LineSpan(0, 0);
  }

  private SymbolNavigationTools() {
  }

  /**
   * Finds typed semantic references/usages across the project for a symbol at 1-based
   * {@code filePath:line:column} or by {@code symbolName}, optionally filtered by {@code pathPrefix}
   * and {@code scopeParam}.
   *
   * @param projectPath optional open project path or name
   * @param filePath    optional target file path (required with {@code line}/{@code column})
   * @param line        optional 1-based line number
   * @param column      optional 1-based column number
   * @param symbolName  optional symbol name when {@code line} is omitted (supports {@code Class.member})
   * @param pathPrefix  optional project-relative or absolute path prefix filter
   * @param scopeParam  scope filter: {@code "all"}, {@code "production"}, or {@code "tests"}
   * @param maxResults  maximum references to return
   * @return formatted references report or error message
   */
  public static @NotNull String findReferences(
      @Nullable String projectPath,
      @Nullable String filePath,
      @Nullable Integer line,
      @Nullable Integer column,
      @Nullable String symbolName,
      @Nullable String pathPrefix,
      @Nullable String scopeParam,
      int maxResults
  ) {
    String scope = normalizeReferenceScope(scopeParam);
    if (scope == null) {
      return "Invalid parameter 'scope': expected 'all', 'production', or 'tests'.";
    }
    String argError = validatePositionOrSymbolArgs("ide_find_references", filePath, line, column, symbolName);
    if (argError != null) {
      return argError;
    }

    int clampedMaxResults = Math.clamp(maxResults, 1, IdeToolConstants.MAX_SYMBOL_RESULTS);
    PreparedTarget prepared = prepareTarget(projectPath, filePath, pathPrefix, line != null);
    if (prepared.error() != null) {
      return prepared.error();
    }
    Project project = Objects.requireNonNull(prepared.project());
    VirtualFile vf = prepared.file();

    return ProjectToolSupport.read(() -> {
      if (project.isDisposed()) {
        return "Project is closed.";
      }
      if (DumbService.isDumb(project)) {
        return INDEXING_MESSAGE;
      }
      String basePath = project.getBasePath();
      PathPrefixResolution prefixRes = resolvePathPrefix(basePath, pathPrefix);
      if (prefixRes.error() != null) {
        return prefixRes.error();
      }
      String normalizedPrefix = prefixRes.normalizedPrefix();
      VirtualFile prefixVf = prefixRes.prefixVf();

      TargetResolution resolution = resolveRequestedTargets(project, vf, line, column, symbolName, true);
      if (resolution.error() != null) {
        return resolution.error();
      }
      List<PsiElement> targets = resolution.targets();
      if (targets.isEmpty()) {
        return formatNoReferenceTargetMessage(project, vf, line, column, symbolName, resolution.hitScanLimit());
      }

      try {
        int cappedTargets = Math.min(targets.size(), MAX_DISAMBIGUATED_REFERENCE_TARGETS);
        int omittedTargets = Math.max(0, targets.size() - cappedTargets);
        List<PsiElement> searchTargets = targets.subList(0, cappedTargets);
        GlobalSearchScope searchScope = buildReferencesScope(project, prefixVf, scope);

        BoundedSortedHitCollector collector = new BoundedSortedHitCollector(clampedMaxResults);
        PsiDocumentManager pdm = PsiDocumentManager.getInstance(project);
        FileDocumentManager fdm = FileDocumentManager.getInstance();

        for (PsiElement target : searchTargets) {
          BoundedSortedHitCollector.TargetSession session = collector.newTargetSession();
          ReferencesSearch.search(target, searchScope, false).forEach(ref -> {
            ProgressManager.checkCanceled();
            ReferenceHit hit = toReferenceHit(basePath, pdm, fdm, ref);
            if (hit == null || !matchesPathPrefix(hit.filePath(), normalizedPrefix)) {
              return true;
            }
            return session.accept(hit);
          });
        }

        List<ReferenceHit> sortedHits = collector.sortedHits();
        List<String> targetLabels = collectTargetSummaries(project, searchTargets);
        return formatReferencesReport(
            project, targetLabels, normalizedPrefix, scope, sortedHits, collector.isTruncated(), omittedTargets
        );
      } catch (IndexNotReadyException e) {
        return INDEXING_MESSAGE;
      }
    });
  }

  /**
   * Resolves the declaration/definition location(s) for a symbol at 1-based
   * {@code filePath:line:column} or by {@code symbolName}.
   *
   * @param projectPath optional open project path or name
   * @param filePath    optional target file path (required with {@code line}/{@code column}, optional filter with {@code symbolName})
   * @param line        optional 1-based line number
   * @param column      optional 1-based column number
   * @param symbolName  optional symbol name when {@code line} is omitted (supports {@code Class.member})
   * @param maxResults  maximum definition targets to return
   * @return formatted definition locations or error message
   */
  public static @NotNull String goToDefinition(
      @Nullable String projectPath,
      @Nullable String filePath,
      @Nullable Integer line,
      @Nullable Integer column,
      @Nullable String symbolName,
      int maxResults
  ) {
    String argError = validatePositionOrSymbolArgs("ide_go_to_definition", filePath, line, column, symbolName);
    if (argError != null) {
      return argError;
    }

    int clampedMaxResults = Math.clamp(maxResults, 1, IdeToolConstants.MAX_SYMBOL_RESULTS);
    PreparedTarget prepared = prepareTarget(projectPath, filePath, null, line != null);
    if (prepared.error() != null) {
      return prepared.error();
    }
    Project project = Objects.requireNonNull(prepared.project());
    VirtualFile vf = prepared.file();

    return ProjectToolSupport.read(() -> {
      if (project.isDisposed()) {
        return "Project is closed.";
      }
      if (DumbService.isDumb(project)) {
        return INDEXING_MESSAGE;
      }
      String basePath = project.getBasePath();
      TargetResolution resolution = resolveRequestedTargets(project, vf, line, column, symbolName, true);
      if (resolution.error() != null) {
        return resolution.error();
      }
      List<PsiElement> targets = resolution.targets();
      if (targets.isEmpty()) {
        return formatNoTargetMessage(project, "definitions", vf, line, column, symbolName, resolution.hitScanLimit());
      }

      try {
        PsiDocumentManager pdm = PsiDocumentManager.getInstance(project);
        FileDocumentManager fdm = FileDocumentManager.getInstance();
        BoundedSortedHitCollector collector = new BoundedSortedHitCollector(clampedMaxResults);
        for (PsiElement target : targets) {
          ProgressManager.checkCanceled();
          ReferenceHit hit = toElementHit(basePath, pdm, fdm, target);
          if (hit != null) {
            collector.addDirect(hit);
          }
        }
        List<ReferenceHit> sortedHits = collector.sortedHits();
        return formatDefinitionsReport(project, sortedHits, collector.isTruncated());
      } catch (IndexNotReadyException e) {
        return INDEXING_MESSAGE;
      }
    });
  }

  /**
   * Finds concrete implementations, subclasses, or overriding declarations across the project for a
   * symbol at 1-based {@code filePath:line:column} or by {@code symbolName}, optionally filtered by
   * {@code pathPrefix} and {@code scopeParam}.
   *
   * @param projectPath optional open project path or name
   * @param filePath    optional target file path (required with {@code line}/{@code column}, optional filter with {@code symbolName})
   * @param line        optional 1-based line number
   * @param column      optional 1-based column number
   * @param symbolName  optional symbol name when {@code line} is omitted (supports {@code Class.member})
   * @param pathPrefix  optional project-relative or absolute path prefix filter
   * @param scopeParam  scope filter: {@code "all"}, {@code "production"}, or {@code "tests"}
   * @param maxResults  maximum implementations to return
   * @return formatted implementations report or error message
   */
  public static @NotNull String getImplementations(
      @Nullable String projectPath,
      @Nullable String filePath,
      @Nullable Integer line,
      @Nullable Integer column,
      @Nullable String symbolName,
      @Nullable String pathPrefix,
      @Nullable String scopeParam,
      int maxResults
  ) {
    String scope = normalizeReferenceScope(scopeParam);
    if (scope == null) {
      return "Invalid parameter 'scope': expected 'all', 'production', or 'tests'.";
    }
    String argError = validatePositionOrSymbolArgs("ide_get_implementations", filePath, line, column, symbolName);
    if (argError != null) {
      return argError;
    }

    int clampedMaxResults = Math.clamp(maxResults, 1, IdeToolConstants.MAX_SYMBOL_RESULTS);
    PreparedTarget prepared = prepareTarget(projectPath, filePath, pathPrefix, line != null);
    if (prepared.error() != null) {
      return prepared.error();
    }
    Project project = Objects.requireNonNull(prepared.project());
    VirtualFile vf = prepared.file();

    return ProjectToolSupport.read(() -> {
      if (project.isDisposed()) {
        return "Project is closed.";
      }
      if (DumbService.isDumb(project)) {
        return INDEXING_MESSAGE;
      }
      String basePath = project.getBasePath();
      PathPrefixResolution prefixRes = resolvePathPrefix(basePath, pathPrefix);
      if (prefixRes.error() != null) {
        return prefixRes.error();
      }
      String normalizedPrefix = prefixRes.normalizedPrefix();
      VirtualFile prefixVf = prefixRes.prefixVf();

      TargetResolution resolution = resolveRequestedTargets(project, vf, line, column, symbolName, true);
      if (resolution.error() != null) {
        return resolution.error();
      }
      List<PsiElement> targets = resolution.targets();
      if (targets.isEmpty()) {
        return formatNoTargetMessage(project, "implementations", vf, line, column, symbolName, resolution.hitScanLimit());
      }

      try {
        int cappedTargets = Math.min(targets.size(), MAX_DISAMBIGUATED_REFERENCE_TARGETS);
        int omittedTargets = Math.max(0, targets.size() - cappedTargets);
        List<PsiElement> searchTargets = targets.subList(0, cappedTargets);
        GlobalSearchScope searchScope = buildReferencesScope(project, prefixVf, scope);

        BoundedSortedHitCollector collector = new BoundedSortedHitCollector(clampedMaxResults);
        PsiManager psiManager = PsiManager.getInstance(project);
        PsiDocumentManager pdm = PsiDocumentManager.getInstance(project);
        FileDocumentManager fdm = FileDocumentManager.getInstance();

        for (PsiElement target : searchTargets) {
          BoundedSortedHitCollector.TargetSession session = collector.newTargetSession();
          DefinitionsScopedSearch.search(target, searchScope, true).forEach(impl -> {
            ProgressManager.checkCanceled();
            if (impl == null || !impl.isValid() || psiManager.areElementsEquivalent(target, impl)) {
              return true;
            }
            ReferenceHit hit = toElementHit(basePath, pdm, fdm, impl);
            if (hit == null || !matchesPathPrefix(hit.filePath(), normalizedPrefix)) {
              return true;
            }
            return session.accept(hit);
          });
        }

        List<ReferenceHit> sortedHits = collector.sortedHits();
        List<String> targetLabels = collectTargetSummaries(project, searchTargets);
        return formatImplementationsReport(
            project, targetLabels, normalizedPrefix, scope, sortedHits, collector.isTruncated(), omittedTargets
        );
      } catch (IndexNotReadyException e) {
        return INDEXING_MESSAGE;
      }
    });
  }

  /**
   * Finds typed semantic references/usages across the project for a symbol at 1-based
   * {@code filePath:line:column} or by {@code symbolName}, optionally filtered by {@code pathPrefix}.
   *
   * @param projectPath optional open project path or name
   * @param filePath    optional target file path (required with {@code line}/{@code column})
   * @param line        optional 1-based line number
   * @param column      optional 1-based column number
   * @param symbolName  optional symbol name when {@code line} is omitted
   * @param pathPrefix  optional project-relative or absolute path prefix filter
   * @param maxResults  maximum references to return
   * @return formatted references report or error message
   */
  public static @NotNull String findReferences(
      @Nullable String projectPath,
      @Nullable String filePath,
      @Nullable Integer line,
      @Nullable Integer column,
      @Nullable String symbolName,
      @Nullable String pathPrefix,
      int maxResults
  ) {
    return findReferences(projectPath, filePath, line, column, symbolName, pathPrefix, "all", maxResults);
  }

  /**
   * Finds typed semantic references/usages across the project for a symbol at 1-based
   * {@code filePath:line:column} or by {@code symbolName}.
   *
   * @param projectPath optional open project path or name
   * @param filePath    optional target file path (required with {@code line}/{@code column})
   * @param line        optional 1-based line number
   * @param column      optional 1-based column number
   * @param symbolName  optional symbol name when {@code line} is omitted
   * @param maxResults  maximum references to return
   * @return formatted references report or error message
   */
  public static @NotNull String findReferences(
      @Nullable String projectPath,
      @Nullable String filePath,
      @Nullable Integer line,
      @Nullable Integer column,
      @Nullable String symbolName,
      int maxResults
  ) {
    return findReferences(projectPath, filePath, line, column, symbolName, null, "all", maxResults);
  }

  /**
   * Normalizes the optional {@code scope} parameter for {@code ide_find_references}.
   *
   * @param raw caller-supplied scope string, or {@code null}
   * @return {@code "all"}, {@code "production"}, {@code "tests"}, or {@code null} when invalid
   */
  static @Nullable String normalizeReferenceScope(@Nullable String raw) {
    if (raw == null || raw.isBlank()) {
      return "all";
    }
    String normalized = raw.trim().toLowerCase(Locale.ROOT);
    return switch (normalized) {
      case "all", "production", "tests" -> normalized;
      default -> null;
    };
  }

  private static @NotNull TargetResolution resolveRequestedTargets(
      @NotNull Project project,
      @Nullable VirtualFile vf,
      @Nullable Integer line,
      @Nullable Integer column,
      @Nullable String symbolName,
      boolean allowLibrariesFallback
  ) {
    if (project.isDisposed()) {
      return TargetResolution.error("Project is closed.");
    }
    if (vf != null && !vf.isValid()) {
      return TargetResolution.error("File is no longer valid: " + vf.getPath());
    }
    if (DumbService.isDumb(project)) {
      return TargetResolution.error(INDEXING_MESSAGE);
    }
    try {
      if (line != null) {
        PsiFile psiFile = PsiManager.getInstance(project).findFile(Objects.requireNonNull(vf));
        Document doc = psiFile != null ? getDocument(project, psiFile, vf) : null;
        if (psiFile == null || doc == null) {
          return TargetResolution.error("No text document available for: " + vf.getPath());
        }
        String boundsError = validateLineBounds(doc, line);
        if (boundsError != null) {
          return TargetResolution.error(boundsError);
        }
        int offset = resolveOffset(doc, line, column);
        return TargetResolution.ok(resolveTargetsAtOffset(psiFile, doc, line, offset, column != null), false);
      }
      NamedTargetLookup byName = resolveTargetsByName(
          project, vf, Objects.requireNonNull(symbolName).trim(), allowLibrariesFallback
      );
      return TargetResolution.ok(byName.targets(), byName.hitScanLimit());
    } catch (IndexNotReadyException e) {
      return TargetResolution.error(INDEXING_MESSAGE);
    }
  }

  /**
   * Returns a lightweight symbol outline (classes, methods, fields, and line numbers without bodies)
   * for an open or closed {@code filePath}, bounded by {@code maxDepth}.
   *
   * @param projectPath optional open project path or name
   * @param filePath    target file path (relative or absolute)
   * @param maxDepth    maximum 1-based nesting depth ({@code 1} = top-level symbols only)
   * @return formatted outline report or error message
   */
  public static @NotNull String getFileSymbols(
      @Nullable String projectPath,
      @NotNull String filePath,
      int maxDepth
  ) {
    if (filePath.isBlank()) {
      return "Missing required parameter: file_path";
    }
    int clampedMaxDepth = Math.clamp(maxDepth, 1, IdeToolConstants.MAX_FILE_SYMBOL_DEPTH);

    PreparedTarget prepared = prepareTarget(projectPath, filePath, null, true);
    if (prepared.error() != null) {
      return prepared.error();
    }
    Project project = Objects.requireNonNull(prepared.project());
    VirtualFile vf = Objects.requireNonNull(prepared.file());

    return ProjectToolSupport.read(() -> {
      if (project.isDisposed()) {
        return "Project is closed.";
      }
      if (!vf.isValid()) {
        return "File is no longer valid: " + vf.getPath();
      }
      try {
        PsiFile psiFile = PsiManager.getInstance(project).findFile(vf);
        Document doc = psiFile != null ? getDocument(project, psiFile, vf) : null;
        if (psiFile == null || doc == null) {
          return "No text document available for: " + vf.getPath();
        }

        List<OutlineNode> nodes = new ArrayList<>();
        boolean truncated = collectStructureViewOutline(project, vf, doc, clampedMaxDepth, nodes);
        if (nodes.isEmpty()) {
          truncated = collectPsiFallbackOutline(psiFile, doc, clampedMaxDepth, nodes);
        }

        String displayPath = ProjectToolSupport.toDisplayPath(project.getBasePath(), vf.getPath());
        return formatFileSymbolsReport(project, displayPath, psiFile.getLanguage().getDisplayName(), nodes, truncated);
      } catch (IndexNotReadyException e) {
        return INDEXING_MESSAGE;
      }
    });
  }

  /**
   * Returns a lightweight symbol outline (classes, methods, fields, and line numbers without bodies)
   * for an open or closed {@code filePath}.
   *
   * @param projectPath optional open project path or name
   * @param filePath    target file path (relative or absolute)
   * @return formatted outline report or error message
   */
  public static @NotNull String getFileSymbols(
      @Nullable String projectPath,
      @NotNull String filePath
  ) {
    return getFileSymbols(projectPath, filePath, IdeToolConstants.MAX_FILE_SYMBOL_DEPTH);
  }

  private static @NotNull PreparedTarget prepareTarget(
      @Nullable String projectPath,
      @Nullable String filePath,
      @Nullable String pathPrefix,
      boolean resolveFile
  ) {
    List<String> hints = new ArrayList<>(2);
    addAbsoluteHint(hints, filePath);
    addAbsoluteHint(hints, pathPrefix);
    return ProjectToolSupport.onProjectEdt(
        ProjectToolSupport.safeDefaultModality(),
        IdeToolConstants.EDT_TIMEOUT_MS,
        projectPath,
        hints,
        project -> WriteIntentReadAction.compute((Computable<PreparedTarget>) () -> {
          PsiDocumentManager pdm = PsiDocumentManager.getInstance(project);
          if (pdm.hasUncommitedDocuments()) {
            pdm.commitAllDocuments();
          }
          if (filePath == null || filePath.isBlank()) {
            return resolveFile
                ? PreparedTarget.error("Missing required parameter: file_path")
                : PreparedTarget.ok(project, null);
          }
          return switch (ProjectToolSupport.resolveOpenFile(project, FileEditorManager.getInstance(project), filePath)) {
            case ProjectToolSupport.FileLookup.Error(String msg) -> PreparedTarget.error(msg);
            case ProjectToolSupport.FileLookup.Found(VirtualFile vf) -> PreparedTarget.ok(project, vf);
          };
        }),
        PreparedTarget::error
    );
  }

  private static void addAbsoluteHint(@NotNull List<String> hints, @Nullable String candidate) {
    if (candidate == null || candidate.isBlank()) {
      return;
    }
    try {
      if (Path.of(candidate.trim()).isAbsolute()) {
        hints.add(candidate);
      }
    } catch (InvalidPathException ignored) {
    }
  }

  /**
   * Validates coordinate and {@code symbol_name} parameter combinations for position-or-symbol tools.
   *
   * @param toolName   MCP tool name for error context
   * @param filePath   optional file path
   * @param line       optional 1-based line number
   * @param column     optional 1-based column number
   * @param symbolName optional symbol name
   * @return descriptive validation error, or {@code null} if valid
   */
  static @Nullable String validatePositionOrSymbolArgs(
      @NotNull String toolName,
      @Nullable String filePath,
      @Nullable Integer line,
      @Nullable Integer column,
      @Nullable String symbolName
  ) {
    if (line != null && line < 1) {
      return "Invalid line range: line (" + line + ") must be >= 1.";
    }
    if (column != null && column < 1) {
      return "Invalid line range: column (" + column + ") must be >= 1.";
    }
    boolean hasFile = filePath != null && !filePath.isBlank();
    if ((line != null || column != null) && !hasFile) {
      return "Missing required parameter 'file_path' when 'line' or 'column' is specified.";
    }
    if (column != null && line == null) {
      return "Missing required parameter 'line' when 'column' is specified.";
    }
    boolean hasSymbol = symbolName != null && !symbolName.isBlank();
    if (line != null && hasSymbol) {
      return "Provide either file_path and line or symbol_name for " + toolName + ", not both.";
    }
    if (line == null && !hasSymbol) {
      return "Provide either file_path and line (with optional column) or symbol_name for " + toolName + ".";
    }
    return null;
  }

  /**
   * Validates that {@code line} falls within {@code 1..doc.getLineCount()} on a non-empty document.
   *
   * @param doc  target editor document
   * @param line 1-based line number
   * @return error message if invalid, or {@code null} when in bounds
   */
  static @Nullable String validateLineBounds(@NotNull Document doc, int line) {
    int lineCount = doc.getLineCount();
    if (lineCount == 0) {
      return "Invalid line range: file is empty.";
    }
    if (line > lineCount) {
      return "Invalid line range: line (" + line + ") exceeds file line count (" + lineCount + ").";
    }
    return null;
  }

  /**
   * Converts 1-based {@code (line, column)} coordinates to a 0-based document offset, advancing to
   * the first non-whitespace character on {@code line} when {@code column} is omitted.
   *
   * @param doc    target document (non-empty, {@code 1 <= line <= doc.getLineCount()})
   * @param line   1-based line number
   * @param column optional 1-based column number
   * @return 0-based offset inside {@code doc}
   */
  static int resolveOffset(@NotNull Document doc, int line, @Nullable Integer column) {
    int line0 = line - 1;
    int lineStart = doc.getLineStartOffset(line0);
    int lineEnd = doc.getLineEndOffset(line0);
    if (column != null) {
      return lineStart + Math.min(column - 1, lineEnd - lineStart);
    }
    CharSequence seq = doc.getCharsSequence();
    for (int i = lineStart; i < lineEnd; i++) {
      if (!Character.isWhitespace(seq.charAt(i))) {
        return i;
      }
    }
    return lineStart;
  }

  private static @NotNull List<PsiElement> resolveTargetsAtOffset(
      @NotNull PsiFile psiFile,
      @NotNull Document doc,
      int line,
      int offset,
      boolean hasExplicitColumn
  ) {
    int adjusted = TargetElementUtil.adjustOffset(psiFile, doc, offset);
    List<PsiElement> targets = new ArrayList<>();

    collectReferenceTargets(psiFile, adjusted, offset, targets);

    PsiElement leaf = findLeafAt(psiFile, adjusted, offset);
    boolean onCommentOrWhitespace = isCommentOrWhitespace(leaf);
    if (targets.isEmpty() && leaf != null && !onCommentOrWhitespace) {
      collectGotoHandlerTargets(leaf, adjusted, targets);
    }

    if (targets.isEmpty()) {
      collectInjectedTargets(psiFile, adjusted, offset, targets);
    }

    if (targets.isEmpty() && leaf != null && !onCommentOrWhitespace) {
      collectDirectDeclarationTargets(leaf, adjusted, doc, line, hasExplicitColumn, targets);
    }

    return deduplicatePsiElements(psiFile.getProject(), targets);
  }

  private static @Nullable PsiElement findLeafAt(@NotNull PsiFile psiFile, int adjusted, int rawOffset) {
    PsiElement leaf = psiFile.findElementAt(adjusted);
    if (leaf == null && adjusted != rawOffset) {
      leaf = psiFile.findElementAt(rawOffset);
    }
    return leaf;
  }

  private static boolean isCommentOrWhitespace(@Nullable PsiElement leaf) {
    return leaf instanceof PsiWhiteSpace
        || (leaf != null && PsiTreeUtil.getParentOfType(leaf, PsiComment.class, false) != null);
  }

  private static void collectReferenceTargets(
      @NotNull PsiFile psiFile,
      int adjusted,
      int rawOffset,
      @NotNull List<PsiElement> targets
  ) {
    PsiReference ref = psiFile.findReferenceAt(adjusted);
    if (ref == null && adjusted != rawOffset) {
      ref = psiFile.findReferenceAt(rawOffset);
    }
    if (ref != null) {
      for (PsiElement candidate : TargetElementUtil.getInstance().getTargetCandidates(ref)) {
        addIfValid(targets, candidate);
      }
    }
  }

  private static void collectGotoHandlerTargets(
      @NotNull PsiElement leaf,
      int offset,
      @NotNull List<PsiElement> targets
  ) {
    for (GotoDeclarationHandler handler : GotoDeclarationHandler.EP_NAME.getExtensionList()) {
      try {
        PsiElement[] handlerTargets = handler.getGotoDeclarationTargets(leaf, offset, null);
        if (handlerTargets != null) {
          for (PsiElement candidate : handlerTargets) {
            addIfValid(targets, candidate);
          }
        }
      } catch (IndexNotReadyException e) {
        throw e;
      } catch (Exception e) {
        if (e instanceof ControlFlowException) {
          throw e;
        }
        LOG.debug("GotoDeclarationHandler failed without editor context: " + handler.getClass().getName(), e);
      }
    }
  }

  private static void collectInjectedTargets(
      @NotNull PsiFile hostFile,
      int adjusted,
      int rawOffset,
      @NotNull List<PsiElement> targets
  ) {
    InjectedLanguageManager injectedManager = InjectedLanguageManager.getInstance(hostFile.getProject());
    PsiElement injectedLeaf = injectedManager.findInjectedElementAt(hostFile, adjusted);
    if (injectedLeaf == null && adjusted != rawOffset) {
      injectedLeaf = injectedManager.findInjectedElementAt(hostFile, rawOffset);
    }
    if (injectedLeaf == null || !injectedLeaf.isValid()) {
      return;
    }
    PsiFile injectedFile = injectedLeaf.getContainingFile();
    if (injectedFile == null || !injectedFile.isValid()) {
      return;
    }
    int injectedOffset = injectedLeaf.getTextRange() != null ? injectedLeaf.getTextRange().getStartOffset() : 0;
    collectReferenceTargets(injectedFile, injectedOffset, injectedOffset, targets);
    if (targets.isEmpty() && !isCommentOrWhitespace(injectedLeaf)) {
      collectGotoHandlerTargets(injectedLeaf, injectedOffset, targets);
    }
    if (targets.isEmpty() && !isCommentOrWhitespace(injectedLeaf)) {
      collectDirectDeclarationTargets(injectedLeaf, injectedOffset, null, -1, true, targets);
    }
  }

  private static void collectDirectDeclarationTargets(
      @NotNull PsiElement leaf,
      int offset,
      @Nullable Document doc,
      int line,
      boolean hasExplicitColumn,
      @NotNull List<PsiElement> targets
  ) {
    TextRange leafRange = leaf.getTextRange();
    int offsetInLeaf = leafRange != null ? Math.max(0, offset - leafRange.getStartOffset()) : 0;
    PsiElement named = TargetElementUtil.getInstance().getNamedElement(leaf, offsetInLeaf);
    addIfValid(targets, named);
    if (targets.isEmpty()) {
      PsiNameIdentifierOwner owner = PsiTreeUtil.getParentOfType(leaf, PsiNameIdentifierOwner.class, false);
      if (owner != null) {
        PsiElement nameId = owner.getNameIdentifier();
        if (nameId == null || PsiTreeUtil.isAncestor(nameId, leaf, false)) {
          addIfValid(targets, owner);
        } else if (!hasExplicitColumn && doc != null && nameId.getTextRange() != null) {
          int nameLine = doc.getLineNumber(Math.clamp(nameId.getTextRange().getStartOffset(), 0, doc.getTextLength())) + 1;
          if (nameLine == line) {
            addIfValid(targets, owner);
          }
        }
      }
    }
    if (targets.isEmpty()) {
      PsiNamedElement namedParent = PsiTreeUtil.getParentOfType(leaf, PsiNamedElement.class, false);
      if (namedParent != null && !(namedParent instanceof PsiFile) && !(namedParent instanceof PsiNameIdentifierOwner)) {
        addIfValid(targets, namedParent);
      }
    }
  }

  /**
   * Splits a symbol query into {@link SymbolQuery#shortName()} and optional
   * {@link SymbolQuery#qualifier()} (e.g. {@code Class.member}).
   *
   * @param rawQuery raw symbol name query
   * @return parsed symbol query
   */
  static @NotNull SymbolQuery parseSymbolQuery(@NotNull String rawQuery) {
    String trimmed = rawQuery.trim();
    int lastDot = trimmed.lastIndexOf('.');
    if (lastDot > 0 && lastDot < trimmed.length() - 1) {
      String qualifier = trimmed.substring(0, lastDot).trim();
      String shortName = trimmed.substring(lastDot + 1).trim();
      if (!qualifier.isEmpty() && !shortName.isEmpty()) {
        return new SymbolQuery(trimmed, shortName, qualifier);
      }
    }
    return new SymbolQuery(trimmed, trimmed, null);
  }

  /**
   * Tests whether {@code element} or its enclosing declaration matches the qualifier in {@code query}.
   *
   * @param element candidate target PSI element
   * @param query   parsed symbol query
   * @return {@code true} when {@code query} has no qualifier or {@code element} matches it
   */
  static boolean matchesSymbolQualifier(@NotNull PsiElement element, @NotNull SymbolQuery query) {
    String qualifier = query.qualifier();
    if (qualifier == null || qualifier.isBlank()) {
      return true;
    }
    String targetQName = (element instanceof PsiQualifiedNamedElement qualified) ? qualified.getQualifiedName() : null;
    List<String> containerNames = new ArrayList<>();
    boolean checkedImmediateQualifier = false;
    PsiElement cur = element.getParent();
    while (cur != null && !(cur instanceof PsiFile)) {
      if (!checkedImmediateQualifier && cur instanceof PsiQualifiedNamedElement qParent) {
        String pq = qParent.getQualifiedName();
        if (pq != null && !pq.isBlank()) {
          checkedImmediateQualifier = true;
          if (pq.equals(qualifier) || pq.endsWith("." + qualifier)) {
            return true;
          }
        }
      }
      if (cur instanceof PsiNamedElement namedParent) {
        String pName = namedParent.getName();
        if (pName != null && !pName.isBlank()) {
          checkedImmediateQualifier = true;
          containerNames.addFirst(pName);
        }
      }
      cur = cur.getParent();
    }
    String containerChain = containerNames.isEmpty() ? null : String.join(".", containerNames);
    String locationString = (element instanceof NavigationItem navItem && navItem.getPresentation() != null)
        ? navItem.getPresentation().getLocationString()
        : null;
    return matchesQualifiedContext(query, targetQName, containerChain, locationString);
  }

  /**
   * Checks whether candidate qualified metadata satisfies {@link SymbolQuery#qualifier()}.
   *
   * @param query               parsed symbol query
   * @param targetQualifiedName optional FQN of the candidate element itself
   * @param containerChain      optional dot-joined enclosing symbol names
   * @param locationString      optional presentation location suffix
   * @return {@code true} when unqualified or matching {@code query}
   */
  static boolean matchesQualifiedContext(
      @NotNull SymbolQuery query,
      @Nullable String targetQualifiedName,
      @Nullable String containerChain,
      @Nullable String locationString
  ) {
    String qualifier = query.qualifier();
    if (qualifier == null || qualifier.isBlank()) {
      return true;
    }
    if (targetQualifiedName != null
        && (targetQualifiedName.equals(query.full()) || targetQualifiedName.endsWith("." + query.full()))) {
      return true;
    }
    if (containerChain != null
        && (containerChain.equals(qualifier) || containerChain.endsWith("." + qualifier))) {
      return true;
    }
    if (locationString != null && !locationString.isBlank()) {
      String normalizedLoc = locationString.trim();
      String unwrapped = (normalizedLoc.startsWith("(") && normalizedLoc.endsWith(")") && normalizedLoc.length() > 2)
          ? normalizedLoc.substring(1, normalizedLoc.length() - 1).trim()
          : normalizedLoc;
      String core = unwrapped.startsWith("in ") ? unwrapped.substring(3).trim() : unwrapped;
      return normalizedLoc.equals(qualifier)
          || unwrapped.equals(qualifier)
          || core.equals(qualifier)
          || normalizedLoc.endsWith("." + qualifier)
          || unwrapped.endsWith("." + qualifier)
          || core.endsWith("." + qualifier)
          || unwrapped.endsWith(" " + qualifier)
          || normalizedLoc.endsWith(" " + qualifier)
          || normalizedLoc.contains("(" + qualifier + ")")
          || normalizedLoc.contains("." + qualifier + ")");
    }
    return false;
  }

  private static @NotNull NamedTargetLookup resolveTargetsByName(
      @NotNull Project project,
      @Nullable VirtualFile filterFile,
      @NotNull String symbolName,
      boolean allowLibrariesFallback
  ) {
    SymbolQuery query = parseSymbolQuery(symbolName);
    String shortName = query.shortName();
    List<PsiElement> exact = new ArrayList<>();
    List<PsiElement> caseInsensitive = new ArrayList<>();

    if (filterFile != null) {
      // Prefer GotoSymbol declarations inside filterFile so parameters/locals do not shadow class members.
      NamedTargetLookup indexedInFile = searchTargetsViaGotoSymbol(project, filterFile, query, false, false);
      if (!indexedInFile.targets().isEmpty()) {
        return new NamedTargetLookup(deduplicatePsiElements(project, indexedInFile.targets()), indexedInFile.hitScanLimit());
      }
      PsiFile psiFile = PsiManager.getInstance(project).findFile(filterFile);
      if (psiFile != null) {
        MinusculeMatcher fuzzyMatcher = createSymbolMatcher(shortName);
        List<PsiElement> fuzzy = new ArrayList<>();
        for (PsiElement el : SyntaxTraverser.psiTraverser(psiFile)) {
          if (el instanceof PsiNamedElement named && !(el instanceof PsiFile)) {
            String name = named.getName();
            if (name == null || !matchesSymbolQualifier(named, query)) {
              continue;
            }
            if (shortName.equals(name)) {
              addIfValid(exact, named);
            } else if (shortName.equalsIgnoreCase(name)) {
              addIfValid(caseInsensitive, named);
            } else if (fuzzyMatcher.matches(name)) {
              addIfValid(fuzzy, named);
            }
          }
        }
        if (!exact.isEmpty()) {
          return new NamedTargetLookup(deduplicatePsiElements(project, exact), false);
        }
        if (!caseInsensitive.isEmpty()) {
          return new NamedTargetLookup(deduplicatePsiElements(project, caseInsensitive), false);
        }
        if (!fuzzy.isEmpty()) {
          rankNamedElementsByQuery(fuzzy, fuzzyMatcher, shortName);
          return new NamedTargetLookup(deduplicatePsiElements(project, fuzzy), false);
        }
      }
      // file_path was explicitly given as a filter with symbol_name; do not leak outside it.
      return new NamedTargetLookup(List.of(), indexedInFile.hitScanLimit());
    }

    NamedTargetLookup projectLookup = searchTargetsViaGotoSymbol(project, null, query, false, false);
    boolean[] hitScanLimit = {projectLookup.hitScanLimit()};
    List<PsiElement> globalMatches = mergeGlobalAndLibraryMatches(
        projectLookup.targets(),
        shortName,
        allowLibrariesFallback,
        exactOnly -> {
          NamedTargetLookup libLookup = searchTargetsViaGotoSymbol(project, null, query, true, exactOnly);
          hitScanLimit[0] = hitScanLimit[0] || libLookup.hitScanLimit();
          return libLookup.targets();
        }
    );
    return new NamedTargetLookup(deduplicatePsiElements(project, globalMatches), hitScanLimit[0]);
  }

  /**
   * Merges project symbol matches with library fallback matches, preferring an exact library key
   * hit when the project index yielded only fuzzy matches.
   *
   * @param projectMatches         matches resolved in project scope
   * @param shortName              exact symbol short name
   * @param allowLibrariesFallback whether library fallback is enabled
   * @param libraryLookup          callback receiving {@code exactOnly} and returning library matches
   * @return selected symbol candidates
   */
  static @NotNull List<PsiElement> mergeGlobalAndLibraryMatches(
      @NotNull List<PsiElement> projectMatches,
      @NotNull String shortName,
      boolean allowLibrariesFallback,
      @NotNull Function<Boolean, List<PsiElement>> libraryLookup
  ) {
    if (!allowLibrariesFallback || hasExactShortNameMatch(projectMatches, shortName)) {
      return projectMatches;
    }
    List<PsiElement> libraryMatches = libraryLookup.apply(!projectMatches.isEmpty());
    return !libraryMatches.isEmpty() ? libraryMatches : projectMatches;
  }

  /**
   * Checks whether any resolved PSI element has an exact match on {@code shortName}.
   *
   * @param elements  resolved candidate elements
   * @param shortName expected exact symbol name
   * @return {@code true} if at least one element matches {@code shortName} exactly
   */
  static boolean hasExactShortNameMatch(@NotNull List<PsiElement> elements, @NotNull String shortName) {
    for (PsiElement element : elements) {
      if (element instanceof PsiNamedElement named && shortName.equals(named.getName())) {
        return true;
      }
      if (element instanceof NavigationItem nav && shortName.equals(nav.getName())) {
        return true;
      }
    }
    return false;
  }

  private static @NotNull NamedTargetLookup searchTargetsViaGotoSymbol(
      @NotNull Project project,
      @Nullable VirtualFile filterFile,
      @NotNull SymbolQuery query,
      boolean includeLibraries,
      boolean exactOnly
  ) {
    Disposable tempDisposable = Disposer.newDisposable("ai-cli-symbol-resolve");
    try {
      GotoSymbolModel2 model = new GotoSymbolModel2(project, tempDisposable);
      String shortName = query.shortName();
      FindSymbolParameters params = FindSymbolParameters.wrap(shortName, project, includeLibraries);

      List<PsiElement> exact = new ArrayList<>();
      EmptyProgressIndicator indicator = new EmptyProgressIndicator();
      // Try exact-key index lookup first so common short names never miss due to MAX_SYMBOL_NAME_SCAN.
      collectMatchingElements(
          model.getElementsByName(shortName, params, indicator), filterFile, query, exact
      );
      if (!exact.isEmpty() || exactOnly) {
        sortTargetsDeterministically(exact);
        return new NamedTargetLookup(exact, false);
      }

      MinusculeMatcher matcher = createSymbolMatcher(shortName);

      RankedNamesResult ranked = collectRankedSymbolNames(
          model, params, matcher, shortName, MAX_DISAMBIGUATED_SYMBOL_NAMES
      );
      List<String> names = ranked.names();
      List<PsiElement> fallback = new ArrayList<>();

      for (String candidateName : names) {
        boolean isExactName = shortName.equals(candidateName);
        if (!exact.isEmpty() && !isExactName) {
          break;
        }
        collectMatchingElements(
            model.getElementsByName(candidateName, params, indicator),
            filterFile,
            query,
            isExactName ? exact : fallback
        );
      }
      List<PsiElement> chosen = !exact.isEmpty() ? exact : fallback;
      sortTargetsDeterministically(chosen);
      return new NamedTargetLookup(chosen, chosen.isEmpty() && ranked.hitScanLimit());
    } finally {
      Disposer.dispose(tempDisposable);
    }
  }

  private static void collectMatchingElements(
      @NotNull Object[] items,
      @Nullable VirtualFile filterFile,
      @NotNull SymbolQuery query,
      @NotNull List<PsiElement> out
  ) {
    for (Object item : items) {
      if (item instanceof PsiElement psiEl && psiEl.isValid()
          && isInTargetFile(psiEl, filterFile)
          && matchesSymbolQualifier(psiEl, query)) {
        out.add(psiEl);
      }
    }
  }

  private static boolean isInTargetFile(@NotNull PsiElement element, @Nullable VirtualFile filterFile) {
    if (filterFile == null) {
      return true;
    }
    PsiFile containingFile = element.getContainingFile();
    VirtualFile vf = containingFile != null ? containingFile.getVirtualFile() : null;
    return vf != null && vf.equals(filterFile);
  }

  private static void sortTargetsDeterministically(@NotNull List<PsiElement> elements) {
    if (elements.size() <= 1) {
      return;
    }
    elements.sort(Comparator.comparing((PsiElement el) -> {
          PsiFile file = el.getContainingFile();
          VirtualFile vf = file != null ? file.getVirtualFile() : null;
          return vf != null ? vf.getPath() : "";
        })
        .thenComparingInt(PsiElement::getTextOffset));
  }

  private static @NotNull GlobalSearchScope buildReferencesScope(
      @NotNull Project project,
      @Nullable VirtualFile prefixVf,
      @NotNull String scope
  ) {
    GlobalSearchScope baseScope = switch (scope) {
      case "production" -> GlobalSearchScopes.projectProductionScope(project);
      case "tests" -> GlobalSearchScopes.projectTestScope(project);
      default -> GlobalSearchScope.projectScope(project);
    };
    if (prefixVf == null || !prefixVf.isValid()) {
      return baseScope;
    }
    if (prefixVf.isDirectory()) {
      return baseScope.intersectWith(GlobalSearchScopes.directoryScope(project, prefixVf, true));
    }
    return baseScope.intersectWith(GlobalSearchScope.fileScope(project, prefixVf));
  }

  /**
   * Normalizes a caller-supplied {@code path_prefix} relative to {@code basePath} using forward slashes.
   *
   * @param basePath      project base directory path, or {@code null}
   * @param rawPathPrefix optional path prefix filter
   * @return normalized prefix, or {@code null} when blank or representing project root
   */
  static @Nullable String normalizePathPrefix(@Nullable String basePath, @Nullable String rawPathPrefix) {
    if (rawPathPrefix == null || rawPathPrefix.isBlank()) {
      return null;
    }
    String candidateDisplay = ProjectToolSupport.toDisplayPath(basePath, rawPathPrefix.trim());
    String normalized = ProjectToolSupport.normalizePathForMatch(candidateDisplay, false);
    if (normalized.isEmpty() || ".".equals(normalized)) {
      return null;
    }
    return normalized;
  }

  /**
   * Tests whether {@code filePath} falls within {@code normalizedPrefix} on segment boundaries.
   *
   * @param filePath         display path of the candidate hit
   * @param normalizedPrefix normalized path prefix, or {@code null} to accept all files
   * @return {@code true} if {@code filePath} matches the prefix
   */
  static boolean matchesPathPrefix(@NotNull String filePath, @Nullable String normalizedPrefix) {
    if (normalizedPrefix == null || normalizedPrefix.isBlank()) {
      return true;
    }
    boolean caseInsensitive = !SystemInfo.isFileSystemCaseSensitive;
    String normFile = ProjectToolSupport.normalizePathForMatch(filePath, caseInsensitive);
    String normPrefix = ProjectToolSupport.normalizePathForMatch(normalizedPrefix, caseInsensitive);
    return ProjectToolSupport.isNormalizedPathWithinBase(normPrefix, normFile);
  }

  private static void addIfValid(@NotNull List<PsiElement> list, @Nullable PsiElement element) {
    if (element != null && element.isValid()) {
      list.add(element);
    }
  }

  private static @NotNull List<PsiElement> deduplicatePsiElements(
      @NotNull Project project,
      @NotNull List<PsiElement> elements
  ) {
    if (elements.size() <= 1) {
      return elements;
    }
    PsiManager psiManager = PsiManager.getInstance(project);
    List<PsiElement> result = new ArrayList<>(elements.size());
    for (PsiElement candidate : elements) {
      boolean duplicate = false;
      for (PsiElement existing : result) {
        if (psiManager.areElementsEquivalent(existing, candidate)) {
          duplicate = true;
          break;
        }
      }
      if (!duplicate) {
        result.add(candidate);
      }
    }
    return result;
  }


  private static @NotNull PathPrefixResolution resolvePathPrefix(
      @Nullable String basePath,
      @Nullable String pathPrefix
  ) {
    String normalizedPrefix = normalizePathPrefix(basePath, pathPrefix);
    VirtualFile prefixVf = null;
    if (normalizedPrefix != null) {
      Path candidate = ProjectToolSupport.resolveCandidatePath(basePath, pathPrefix);
      prefixVf = candidate != null ? LocalFileSystem.getInstance().findFileByNioFile(candidate) : null;
      if (prefixVf == null || !prefixVf.isValid()
          || (basePath != null && !ProjectToolSupport.isPathWithinBase(
          basePath, prefixVf.getPath(), !SystemInfo.isFileSystemCaseSensitive))) {
        return new PathPrefixResolution(
            null, null, "Invalid parameter 'path_prefix': path not found in project: " + pathPrefix.trim() + "."
        );
      }
      String resolvedDisplay = normalizePathPrefix(basePath, prefixVf.getPath());
      if (resolvedDisplay == null) {
        return new PathPrefixResolution(null, null, null);
      }
      normalizedPrefix = resolvedDisplay;
    }
    return new PathPrefixResolution(normalizedPrefix, prefixVf, null);
  }

  /**
   * Bounded collector retaining the earliest-ordered {@link ReferenceHit} entries by file, line, column, and line text.
   */
  static final class BoundedSortedHitCollector {
    private static final Comparator<ReferenceHit> HIT_ORDER = Comparator.comparing(ReferenceHit::filePath)
        .thenComparingInt(ReferenceHit::line)
        .thenComparingInt(ReferenceHit::column)
        .thenComparing(ReferenceHit::lineText);

    private final int maxResults;
    private final int perTargetScanLimit;
    private final TreeSet<ReferenceHit> kept = new TreeSet<>(HIT_ORDER);
    private boolean truncated;

    /**
     * Creates a bounded hit collector using a default per-target scan limit derived from {@code maxResults}.
     *
     * @param maxResults maximum sorted hits to retain
     */
    BoundedSortedHitCollector(int maxResults) {
      this(maxResults, Math.max(500, maxResults * 10));
    }

    /**
     * Creates a bounded hit collector with explicit retention and per-target inspection limits.
     *
     * @param maxResults         maximum sorted hits to retain
     * @param perTargetScanLimit maximum hits inspected per target symbol
     */
    BoundedSortedHitCollector(int maxResults, int perTargetScanLimit) {
      this.maxResults = Math.max(1, maxResults);
      this.perTargetScanLimit = Math.max(this.maxResults, perTargetScanLimit);
    }

    /**
     * Starts a per-target scan session subject to {@code perTargetScanLimit}.
     *
     * @return new per-target scan session
     */
    @NotNull TargetSession newTargetSession() {
      return new TargetSession();
    }

    /**
     * Adds a hit directly to the bounded sorted set, evicting the tail element if full.
     *
     * @param hit candidate reference or implementation hit
     */
    void addDirect(@NotNull ReferenceHit hit) {
      if (kept.contains(hit)) {
        return;
      }
      if (kept.size() < maxResults) {
        kept.add(hit);
        return;
      }
      truncated = true;
      ReferenceHit worst = kept.last();
      if (HIT_ORDER.compare(hit, worst) < 0) {
        kept.pollLast();
        kept.add(hit);
      }
    }

    /**
     * Returns the retained hits in deterministic source-order sequence.
     *
     * @return sorted hit list
     */
    @NotNull List<ReferenceHit> sortedHits() {
      return new ArrayList<>(kept);
    }

    /**
     * Returns {@code true} if retention or per-target inspection caps dropped any hits.
     *
     * @return {@code true} when results were truncated
     */
    boolean isTruncated() {
      return truncated;
    }

    /**
     * Per-target bounded inspection cursor feeding hits into {@link BoundedSortedHitCollector}.
     */
    final class TargetSession {
      private int inspectedForTarget;

      /**
       * Creates a per-target session.
       */
      private TargetSession() {
      }

      /**
       * Records {@code hit} unless the per-target scan limit has been reached.
       *
       * @param hit candidate hit for the current target
       * @return {@code true} to continue scanning this target, or {@code false} when capped
       */
      boolean accept(@NotNull ReferenceHit hit) {
        if (inspectedForTarget >= perTargetScanLimit) {
          truncated = true;
          return false;
        }
        inspectedForTarget++;
        addDirect(hit);
        return true;
      }
    }
  }

  private static @Nullable ReferenceHit toElementHit(
      @Nullable String basePath,
      @NotNull PsiDocumentManager pdm,
      @NotNull FileDocumentManager fdm,
      @NotNull PsiElement element
  ) {
    if (!element.isValid()) {
      return null;
    }
    PsiElement nav = element.getNavigationElement();
    PsiElement el = (nav != null && nav.isValid()) ? nav : element;
    PsiFile file = el.getContainingFile();
    VirtualFile vf = file != null ? file.getVirtualFile() : null;
    if (vf == null) {
      return null;
    }
    String displayPath = ProjectToolSupport.toDisplayPath(basePath, vf.getPath());
    PsiElement anchor = el;
    if (el instanceof PsiNameIdentifierOwner owner) {
      PsiElement nameId = owner.getNameIdentifier();
      if (nameId != null && nameId.isValid() && Objects.equals(nameId.getContainingFile(), file)) {
        anchor = nameId;
      }
    }
    TextRange range = anchor.getTextRange();
    Document doc = getDocument(file.getProject(), pdm, fdm, file, vf);
    if (doc != null && range != null && doc.getLineCount() > 0) {
      int offset = Math.clamp(range.getStartOffset(), 0, doc.getTextLength());
      int line0 = doc.getLineNumber(offset);
      int line = line0 + 1;
      int col = (offset - doc.getLineStartOffset(line0)) + 1;
      String rawLine = doc.getText(new TextRange(doc.getLineStartOffset(line0), doc.getLineEndOffset(line0))).trim();
      String lineText = truncateSingleLine(rawLine, IdeToolConstants.MAX_REFERENCE_LINE_CHARS);
      return new ReferenceHit(displayPath, line, col, lineText);
    }
    return new ReferenceHit(displayPath, 0, 0, formatSymbolLabel(el));
  }

  private static @Nullable ReferenceHit toReferenceHit(
      @Nullable String basePath,
      @NotNull PsiDocumentManager pdm,
      @NotNull FileDocumentManager fdm,
      @NotNull PsiReference ref
  ) {
    PsiElement refElement = ref.getElement();
    if (!refElement.isValid()) {
      return null;
    }
    PsiFile refFile = refElement.getContainingFile();
    if (refFile == null) {
      return null;
    }
    TextRange elRange = refElement.getTextRange();
    if (elRange == null) {
      return null;
    }
    TextRange targetRange = resolveElementSubRange(elRange, ref.getRangeInElement());
    if (targetRange == null) {
      return null;
    }
    Project refProject = refFile.getProject();
    InjectedLanguageManager injectedManager = InjectedLanguageManager.getInstance(refProject);
    if (injectedManager.isInjectedFragment(refFile)) {
      PsiLanguageInjectionHost host = injectedManager.getInjectionHost(refElement);
      PsiFile hostFile = host != null ? host.getContainingFile() : null;
      if (hostFile == null || !hostFile.isValid()) {
        return null;
      }
      targetRange = injectedManager.injectedToHost(refElement, targetRange);
      if (targetRange == null || targetRange.getStartOffset() < 0) {
        return null;
      }
      refFile = hostFile;
    }
    VirtualFile vf = refFile.getVirtualFile();
    if (vf == null) {
      return null;
    }
    Document doc = getDocument(refProject, pdm, fdm, refFile, vf);
    if (doc == null || doc.getLineCount() == 0) {
      return null;
    }
    int offset = Math.clamp(targetRange.getStartOffset(), 0, doc.getTextLength());
    int line0 = doc.getLineNumber(offset);
    int line = line0 + 1;
    int col = (offset - doc.getLineStartOffset(line0)) + 1;
    String rawLine = doc.getText(new TextRange(doc.getLineStartOffset(line0), doc.getLineEndOffset(line0))).trim();
    String lineText = truncateSingleLine(rawLine, IdeToolConstants.MAX_REFERENCE_LINE_CHARS);
    return new ReferenceHit(ProjectToolSupport.toDisplayPath(basePath, vf.getPath()), line, col, lineText);
  }

  /**
   * Resolves a bounded sub-range inside {@code elementRange} from a relative {@code rangeInElement},
   * returning {@code elementRange} when {@code rangeInElement} is missing, negative, inverted, or overflowing.
   *
   * @param elementRange   host element document text range
   * @param rangeInElement relative range within {@code elementRange}, or {@code null}
   * @return resolved document range, or {@code null} when {@code elementRange} is invalid
   */
  static @Nullable TextRange resolveElementSubRange(
      @NotNull TextRange elementRange,
      @Nullable TextRange rangeInElement
  ) {
    if (elementRange.getStartOffset() < 0 || elementRange.getEndOffset() < elementRange.getStartOffset()) {
      return null;
    }
    if (rangeInElement == null
        || rangeInElement.getStartOffset() < 0
        || rangeInElement.getEndOffset() < rangeInElement.getStartOffset()) {
      return elementRange;
    }
    int start = elementRange.getStartOffset() + rangeInElement.getStartOffset();
    int end = elementRange.getStartOffset() + rangeInElement.getEndOffset();
    if (start < 0 || end < start) {
      return elementRange;
    }
    return new TextRange(start, end);
  }

  private static boolean collectStructureViewOutline(
      @NotNull Project project,
      @NotNull VirtualFile vf,
      @NotNull Document doc,
      int maxDepth,
      @NotNull List<OutlineNode> out
  ) {
    StructureViewBuilder builder = StructureViewBuilder.getProvider()
        .getStructureViewBuilder(vf.getFileType(), vf, project);
    if (!(builder instanceof TreeBasedStructureViewBuilder treeBuilder)) {
      return false;
    }
    StructureViewModel model = null;
    try {
      model = treeBuilder.createStructureViewModel(null);
      StructureViewTreeElement root = model.getRoot();
      return collectTreeOutline(root.getChildren(), doc, vf, maxDepth, out);
    } catch (IndexNotReadyException e) {
      throw e;
    } catch (Exception e) {
      if (e instanceof ControlFlowException) {
        throw e;
      }
      LOG.debug("StructureView outline fallback triggered for " + vf.getPath(), e);
      out.clear();
      return false;
    } finally {
      if (model != null) {
        Disposer.dispose(model);
      }
    }
  }

  /**
   * Walks a {@link StructureView} tree up to {@code maxDepth} and {@link IdeToolConstants#MAX_FILE_SYMBOL_NODES},
   * ensuring depth truncation in one branch never aborts sibling or subsequent top-level declarations.
   *
   * @param rootChildren top-level structure tree nodes
   * @param doc          optional target document for resolving line spans
   * @param maxDepth     maximum 1-based nesting depth
   * @param out          output outline list
   * @return {@code true} if the node cap or {@code maxDepth} truncated any symbols
   */
  static boolean collectTreeOutline(
      @NotNull TreeElement[] rootChildren,
      @Nullable Document doc,
      int maxDepth,
      @NotNull List<OutlineNode> out
  ) {
    return collectTreeOutline(rootChildren, doc, null, maxDepth, out);
  }

  /**
   * Walks a {@link StructureView} tree up to {@code maxDepth} and {@link IdeToolConstants#MAX_FILE_SYMBOL_NODES},
   * restricting resolved line spans to elements belonging to {@code targetFile} when provided.
   *
   * @param rootChildren top-level structure tree nodes
   * @param doc          optional target document for resolving line spans
   * @param targetFile   optional target virtual file filter for line-span resolution
   * @param maxDepth     maximum 1-based nesting depth
   * @param out          output outline list
   * @return {@code true} if the node cap or {@code maxDepth} truncated any symbols
   */
  static boolean collectTreeOutline(
      @NotNull TreeElement[] rootChildren,
      @Nullable Document doc,
      @Nullable VirtualFile targetFile,
      int maxDepth,
      @NotNull List<OutlineNode> out
  ) {
    boolean[] capacityReached = {false};
    boolean[] depthTruncated = {false};
    for (TreeElement child : rootChildren) {
      if (capacityReached[0]) {
        break;
      }
      walkStructureTree(child, doc, targetFile, 0, maxDepth, out, capacityReached, depthTruncated);
    }
    return capacityReached[0] || depthTruncated[0];
  }

  private static void walkStructureTree(
      @NotNull TreeElement node,
      @Nullable Document doc,
      @Nullable VirtualFile targetFile,
      int depth,
      int maxDepth,
      @NotNull List<OutlineNode> out,
      boolean[] capacityReached,
      boolean[] depthTruncated
  ) {
    if (capacityReached[0]) {
      return;
    }
    ProgressManager.checkCanceled();
    ItemPresentation pres = node.getPresentation();
    String presentableText = pres.getPresentableText();
    if (depth >= maxDepth) {
      if (presentableText != null && !presentableText.isBlank()) {
        depthTruncated[0] = true;
      }
      return;
    }
    LineSpan span = (doc != null
        && node instanceof StructureViewTreeElement svEl
        && svEl.getValue() instanceof PsiElement psiEl
        && psiEl.isValid()
        && isInTargetFile(psiEl, targetFile))
        ? toLineSpan(doc, psiEl.getTextRange())
        : LineSpan.EMPTY;
    if (!addOutlineNode(out, capacityReached, depth, presentableText, pres.getLocationString(), span)) {
      return;
    }

    for (TreeElement child : node.getChildren()) {
      if (capacityReached[0]) {
        break;
      }
      walkStructureTree(child, doc, targetFile, depth + 1, maxDepth, out, capacityReached, depthTruncated);
    }
  }

  private static boolean collectPsiFallbackOutline(
      @NotNull PsiFile psiFile,
      @NotNull Document doc,
      int maxDepth,
      @NotNull List<OutlineNode> out
  ) {
    boolean[] capacityReached = {false};
    boolean[] depthTruncated = {false};
    for (PsiElement child : psiFile.getChildren()) {
      if (capacityReached[0]) {
        break;
      }
      walkPsiFallback(child, doc, 0, maxDepth, out, capacityReached, depthTruncated);
    }
    return capacityReached[0] || depthTruncated[0];
  }

  private static void walkPsiFallback(
      @NotNull PsiElement element,
      @NotNull Document doc,
      int depth,
      int maxDepth,
      @NotNull List<OutlineNode> out,
      boolean[] capacityReached,
      boolean[] depthTruncated
  ) {
    if (capacityReached[0]) {
      return;
    }
    ProgressManager.checkCanceled();
    int nextDepth = depth;
    if (element instanceof PsiNameIdentifierOwner owner && owner.getName() != null && !owner.getName().isBlank()) {
      if (depth >= maxDepth) {
        depthTruncated[0] = true;
        return;
      }
      LineSpan span = toLineSpan(doc, element.getTextRange());
      if (!addOutlineNode(out, capacityReached, depth, owner.getName(), null, span)) {
        return;
      }
      nextDepth = depth + 1;
    }
    for (PsiElement child : element.getChildren()) {
      if (capacityReached[0]) {
        break;
      }
      walkPsiFallback(child, doc, nextDepth, maxDepth, out, capacityReached, depthTruncated);
    }
  }

  /**
   * Appends a single outline entry to {@code out} while enforcing {@link IdeToolConstants#MAX_FILE_SYMBOL_NODES}
   * and label/detail character limits.
   *
   * @param out       target outline node list
   * @param truncated single-element flag set to {@code true} when capacity is exceeded
   * @param depth     0-based indentation depth
   * @param rawLabel  raw symbol label
   * @param rawDetail optional raw detail/signature suffix
   * @param span      1-based line span
   * @return {@code true} to keep walking children, {@code false} if {@code out} reached capacity
   */
  static boolean addOutlineNode(
      @NotNull List<OutlineNode> out,
      boolean[] truncated,
      int depth,
      @Nullable String rawLabel,
      @Nullable String rawDetail,
      @NotNull LineSpan span
  ) {
    if (rawLabel == null || rawLabel.isBlank()) {
      return true;
    }
    if (out.size() >= IdeToolConstants.MAX_FILE_SYMBOL_NODES) {
      truncated[0] = true;
      return false;
    }
    String label = truncateSingleLine(collapseSingleLine(rawLabel), IdeToolConstants.MAX_OUTLINE_LABEL_CHARS);
    String detail = (rawDetail != null && !rawDetail.isBlank())
        ? truncateSingleLine(collapseSingleLine(rawDetail), IdeToolConstants.MAX_OUTLINE_DETAIL_CHARS)
        : null;
    out.add(new OutlineNode(depth, label, detail, span.startLine(), span.endLine()));
    return true;
  }

  private static @NotNull LineSpan toLineSpan(@NotNull Document doc, @Nullable TextRange range) {
    if (range == null || doc.getLineCount() == 0) {
      return LineSpan.EMPTY;
    }
    int startOff = Math.clamp(range.getStartOffset(), 0, doc.getTextLength());
    int endOff = Math.clamp(Math.max(startOff, range.getEndOffset() - 1), 0, doc.getTextLength());
    return new LineSpan(doc.getLineNumber(startOff) + 1, doc.getLineNumber(endOff) + 1);
  }

  private static @NotNull MinusculeMatcher createSymbolMatcher(@NotNull String query) {
    return NameUtil.buildMatcher("*" + query)
        .withMatchingMode(MatchingMode.IGNORE_CASE)
        .preferringStartMatches()
        .build();
  }

  private static @NotNull RankedNamesResult collectRankedSymbolNames(
      @NotNull GotoSymbolModel2 model,
      @NotNull FindSymbolParameters params,
      @NotNull MinusculeMatcher matcher,
      @NotNull String query,
      int maxResults
  ) {
    int keepLimit = Math.max(MIN_RANKED_SYMBOL_NAMES, maxResults * 3);
    SymbolNameRanker ranker = new SymbolNameRanker(matcher, query, keepLimit, MAX_SYMBOL_NAME_SCAN);
    model.processNames(name -> {
      ProgressManager.checkCanceled();
      return ranker.accept(name);
    }, params);
    return ranker.finish();
  }

  /**
   * Ranks candidate symbol names by exactness, start match, and IntelliJ {@link MinusculeMatcher} degree.
   *
   * @param names     candidate symbol names in index order
   * @param query     target symbol name query
   * @param keepLimit maximum ranked names returned
   * @param scanLimit maximum matched names inspected before stopping
   * @return top-ranked matching symbol names
   */
  static @NotNull List<String> rankMatchingSymbolNames(
      @NotNull Iterable<String> names,
      @NotNull String query,
      int keepLimit,
      int scanLimit
  ) {
    SymbolNameRanker ranker = new SymbolNameRanker(createSymbolMatcher(query), query, keepLimit, scanLimit);
    for (String name : names) {
      if (!ranker.accept(name)) {
        break;
      }
    }
    return ranker.finish().names();
  }

  /**
   * Ranks candidate {@link PsiNamedElement}s in-place by relevance to {@code query} using
   * the same scoring criteria as {@link SymbolNameRanker}.
   *
   * @param elements candidate PSI elements
   * @param query    target symbol short name query
   */
  static void rankNamedElementsByQuery(@NotNull List<PsiElement> elements, @NotNull String query) {
    rankNamedElementsByQuery(elements, createSymbolMatcher(query), query);
  }

  private static void rankNamedElementsByQuery(
      @NotNull List<PsiElement> elements,
      @NotNull MinusculeMatcher matcher,
      @NotNull String query
  ) {
    if (elements.size() <= 1) {
      return;
    }
    Map<PsiElement, SymbolNameRanker.ScoredName> scores = new IdentityHashMap<>(elements.size());
    for (PsiElement el : elements) {
      String name = (el instanceof PsiNamedElement named && named.getName() != null) ? named.getName() : "";
      scores.put(el, SymbolNameRanker.score(matcher, query, name));
    }
    elements.sort(Comparator.comparing(scores::get, SymbolNameRanker.BEST_FIRST));
  }

  private static final class SymbolNameRanker {
    private record ScoredName(String name, int exactRank, int startRank, int degree) {
    }

    private static final Comparator<ScoredName> BEST_FIRST = Comparator.comparingInt(ScoredName::exactRank).reversed()
        .thenComparing(Comparator.comparingInt(ScoredName::startRank).reversed())
        .thenComparing(Comparator.comparingInt(ScoredName::degree).reversed())
        .thenComparing(ScoredName::name);

    static @NotNull ScoredName score(@NotNull MinusculeMatcher matcher, @NotNull String query, @NotNull String name) {
      int exact = query.equals(name) ? 2 : (query.equalsIgnoreCase(name) ? 1 : 0);
      int start = matcher.isStartMatch(name) ? 1 : 0;
      return new ScoredName(name, exact, start, matcher.matchingDegree(name));
    }

    private final MinusculeMatcher matcher;
    private final String query;
    private final int keepLimit;
    private final int scanLimit;
    private final Set<String> seen = new HashSet<>();
    private final PriorityQueue<ScoredName> topHeap = new PriorityQueue<>(BEST_FIRST.reversed());
    private int matchedCount;
    private boolean hitScanLimit;

    SymbolNameRanker(@NotNull MinusculeMatcher matcher, @NotNull String query, int keepLimit, int scanLimit) {
      this.matcher = matcher;
      this.query = query;
      this.keepLimit = Math.max(1, keepLimit);
      this.scanLimit = Math.max(1, scanLimit);
    }

    boolean accept(@Nullable String name) {
      if (name == null || name.isBlank() || !matcher.matches(name) || !seen.add(name)) {
        return true;
      }
      if (matchedCount >= scanLimit) {
        hitScanLimit = true;
        return false;
      }
      matchedCount++;
      ScoredName candidate = score(matcher, query, name);
      if (topHeap.size() < keepLimit) {
        topHeap.add(candidate);
      } else {
        ScoredName worst = topHeap.peek();
        if (worst != null && BEST_FIRST.compare(candidate, worst) < 0) {
          topHeap.poll();
          topHeap.add(candidate);
        }
      }
      return true;
    }

    @NotNull RankedNamesResult finish() {
      List<ScoredName> sorted = new ArrayList<>(topHeap);
      sorted.sort(BEST_FIRST);
      List<String> result = new ArrayList<>(sorted.size());
      for (ScoredName s : sorted) {
        result.add(s.name());
      }
      return new RankedNamesResult(result, hitScanLimit);
    }
  }

  private static @Nullable Document getDocument(
      @NotNull Project project,
      @NotNull PsiFile psiFile,
      @NotNull VirtualFile vf
  ) {
    return getDocument(project, PsiDocumentManager.getInstance(project), FileDocumentManager.getInstance(), psiFile, vf);
  }

  private static @Nullable Document getDocument(
      @NotNull Project project,
      @NotNull PsiDocumentManager pdm,
      @NotNull FileDocumentManager fdm,
      @NotNull PsiFile psiFile,
      @NotNull VirtualFile vf
  ) {
    Document doc = pdm.getDocument(psiFile);
    if (doc != null) {
      return doc;
    }
    return fdm.getDocument(vf);
  }

  private static @NotNull String formatSymbolLabel(@NotNull PsiElement element) {
    if (element instanceof NavigationItem navItem) {
      ItemPresentation pres = navItem.getPresentation();
      if (pres != null && pres.getPresentableText() != null && !pres.getPresentableText().isBlank()) {
        return pres.getPresentableText().trim();
      }
      if (navItem.getName() != null && !navItem.getName().isBlank()) {
        return navItem.getName().trim();
      }
    }
    if (element instanceof PsiNamedElement named && named.getName() != null && !named.getName().isBlank()) {
      return named.getName().trim();
    }
    return truncateSingleLine(collapseSingleLine(element.getText()), IdeToolConstants.MAX_OUTLINE_LABEL_CHARS);
  }

  /**
   * Collapses carriage returns and newlines into single spaces and trims outer whitespace.
   *
   * @param text raw symbol label or detail text
   * @return normalized single-line text
   */
  static @NotNull String collapseSingleLine(@NotNull String text) {
    return text.replace('\r', ' ').replace('\n', ' ').trim();
  }

  /**
   * Truncates a single-line string to at most {@code maxChars}, preserving UTF-16 surrogate pairs.
   *
   * @param text     input single-line string
   * @param maxChars maximum character budget
   * @return original or ellipsis-truncated string
   */
  static @NotNull String truncateSingleLine(@NotNull String text, int maxChars) {
    if (maxChars <= 0 || text.length() <= maxChars) {
      return text;
    }
    if (maxChars <= 3) {
      return text.substring(0, maxChars);
    }
    int cut = maxChars - 3;
    if (cut > 0 && Character.isHighSurrogate(text.charAt(cut - 1)) && Character.isLowSurrogate(text.charAt(cut))) {
      cut--;
    }
    return text.substring(0, cut) + "...";
  }

  private static @NotNull List<String> collectTargetSummaries(
      @NotNull Project project,
      @NotNull List<PsiElement> targets
  ) {
    List<String> labels = new ArrayList<>(targets.size());
    PsiDocumentManager pdm = PsiDocumentManager.getInstance(project);
    FileDocumentManager fdm = FileDocumentManager.getInstance();
    String basePath = project.getBasePath();
    for (PsiElement target : targets) {
      PsiElement nav = target.getNavigationElement();
      PsiElement el = (nav != null && nav.isValid()) ? nav : target;
      String label = formatSymbolLabel(el);
      PsiFile file = el.getContainingFile();
      VirtualFile vf = file != null ? file.getVirtualFile() : null;
      if (vf != null) {
        String path = ProjectToolSupport.toDisplayPath(basePath, vf.getPath());
        Document doc = getDocument(project, pdm, fdm, file, vf);
        TextRange range = el.getTextRange();
        if (doc != null && range != null && doc.getLineCount() > 0) {
          int line = doc.getLineNumber(Math.clamp(range.getStartOffset(), 0, doc.getTextLength())) + 1;
          labels.add(label + " (" + path + ":" + line + ")");
          continue;
        }
        labels.add(label + " (" + path + ")");
      } else {
        labels.add(label);
      }
    }
    return labels;
  }

  private static @NotNull String formatNoReferenceTargetMessage(
      @NotNull Project project,
      @Nullable VirtualFile vf,
      @Nullable Integer line,
      @Nullable Integer column,
      @Nullable String symbolName,
      boolean hitScanLimit
  ) {
    return formatNoTargetMessage(project, "references", vf, line, column, symbolName, hitScanLimit);
  }

  private static @NotNull String formatNoTargetMessage(
      @NotNull Project project,
      @NotNull String countLabel,
      @Nullable VirtualFile vf,
      @Nullable Integer line,
      @Nullable Integer column,
      @Nullable String symbolName,
      boolean hitScanLimit
  ) {
    StringBuilder sb = new StringBuilder();
    ProjectToolSupport.appendProjectHeader(sb, project);
    return appendNoTargetBody(
        sb, countLabel, project.getBasePath(), vf != null ? vf.getPath() : null, line, column, symbolName, hitScanLimit
    );
  }

  /**
   * Appends the no-target lookup body with fallback hints when no symbol could be resolved.
   *
   * @param sb         output buffer
   * @param basePath   project base path, or {@code null}
   * @param filePath   queried file path, or {@code null}
   * @param line       queried 1-based line, or {@code null}
   * @param column     queried 1-based column, or {@code null}
   * @param symbolName queried symbol name, or {@code null}
   * @return formatted message string
   */
  static @NotNull String appendNoReferenceTargetBody(
      @NotNull StringBuilder sb,
      @Nullable String basePath,
      @Nullable String filePath,
      @Nullable Integer line,
      @Nullable Integer column,
      @Nullable String symbolName
  ) {
    return appendNoTargetBody(sb, "references", basePath, filePath, line, column, symbolName, false);
  }

  /**
   * Appends the no-target lookup body with fallback hints when no symbol could be resolved.
   *
   * @param sb           output buffer
   * @param countLabel   result counter prefix ({@code "references"}, {@code "implementations"}, or {@code "definitions"})
   * @param basePath     project base path, or {@code null}
   * @param filePath     queried file path, or {@code null}
   * @param line         queried 1-based line, or {@code null}
   * @param column       queried 1-based column, or {@code null}
   * @param symbolName   queried symbol name, or {@code null}
   * @param hitScanLimit {@code true} when {@link #MAX_SYMBOL_NAME_SCAN} stopped ranked symbol scanning
   * @return formatted message string
   */
  static @NotNull String appendNoTargetBody(
      @NotNull StringBuilder sb,
      @NotNull String countLabel,
      @Nullable String basePath,
      @Nullable String filePath,
      @Nullable Integer line,
      @Nullable Integer column,
      @Nullable String symbolName,
      boolean hitScanLimit
  ) {
    if (filePath != null && line != null) {
      String loc = ProjectToolSupport.toDisplayPath(basePath, filePath) + ":" + line
          + (column != null ? ":" + column : "");
      sb.append(countLabel).append(": 0\nNo symbol found at ").append(loc).append('.')
          .append("\nhint: Check line/column via ide_get_file_symbols or ide_get_active_editor, or query by symbol_name.");
    } else if (filePath != null) {
      String displayPath = ProjectToolSupport.toDisplayPath(basePath, filePath);
      sb.append(countLabel).append(": 0\nNo symbol found matching '")
          .append(Objects.toString(symbolName, "").trim()).append("' in ").append(displayPath).append('.')
          .append("\nhint: Omit file_path to search across the project, or verify the symbol via ide_get_file_symbols.");
    } else {
      sb.append(countLabel).append(": 0\nNo symbol found matching '")
          .append(Objects.toString(symbolName, "").trim()).append("'.");
      if (hitScanLimit) {
        sb.append("\nsymbol_scan_limit_reached: true")
            .append("\nhint: Symbol scan cap reached; pass exact casing, Class.member, file_path + line, or use search_symbol.");
      } else {
        sb.append("\nhint: Check search_symbol, pass file_path + line, or verify ide_get_ide_status if indexing.");
      }
    }
    return sb.toString();
  }

  /**
   * Formats a complete {@code ide_go_to_definition} report with project header and definition locations.
   *
   * @param project   target project
   * @param hits      resolved definition locations
   * @param truncated {@code true} when results exceeded {@code max_results}
   * @return formatted tool response
   */
  static @NotNull String formatDefinitionsReport(
      @NotNull Project project,
      @NotNull List<ReferenceHit> hits,
      boolean truncated
  ) {
    StringBuilder sb = new StringBuilder();
    ProjectToolSupport.appendProjectHeader(sb, project);
    return appendDefinitionsBody(sb, hits, truncated);
  }

  /**
   * Appends the {@code ide_go_to_definition} body.
   *
   * @param sb        output buffer
   * @param hits      resolved definition locations
   * @param truncated {@code true} when results exceeded {@code max_results}
   * @return formatted output string
   */
  static @NotNull String appendDefinitionsBody(
      @NotNull StringBuilder sb,
      @NotNull List<ReferenceHit> hits,
      boolean truncated
  ) {
    return appendHitReportBody(
        sb,
        "definitions",
        List.of(),
        null,
        "all",
        hits,
        truncated,
        0,
        "(no definition found)",
        "hint: Verify the symbol location via ide_get_active_editor or query by symbol_name.",
        "hint: Verify the symbol location via ide_get_active_editor or query by symbol_name."
    );
  }

  /**
   * Formats a complete {@code ide_get_implementations} report with project header and implementation hits.
   *
   * @param project        target project
   * @param targetLabels   resolved target symbol summaries
   * @param pathPrefix     optional normalized path prefix filter
   * @param scope          applied search scope
   * @param hits           collected implementation hits
   * @param truncated      {@code true} when results exceeded {@code max_results}
   * @param omittedTargets count of extra matching target candidates omitted past the disambiguation cap
   * @return formatted tool response
   */
  static @NotNull String formatImplementationsReport(
      @NotNull Project project,
      @NotNull List<String> targetLabels,
      @Nullable String pathPrefix,
      @NotNull String scope,
      @NotNull List<ReferenceHit> hits,
      boolean truncated,
      int omittedTargets
  ) {
    StringBuilder sb = new StringBuilder();
    ProjectToolSupport.appendProjectHeader(sb, project);
    return appendImplementationsBody(sb, targetLabels, pathPrefix, scope, hits, truncated, omittedTargets);
  }

  /**
   * Appends the {@code ide_get_implementations} body.
   *
   * @param sb             output buffer
   * @param targetLabels   resolved target symbol summaries
   * @param pathPrefix     optional normalized path prefix filter
   * @param scope          applied search scope
   * @param hits           collected implementation hits
   * @param truncated      {@code true} when results exceeded {@code max_results}
   * @param omittedTargets count of omitted homonym candidates
   * @return formatted output string
   */
  static @NotNull String appendImplementationsBody(
      @NotNull StringBuilder sb,
      @NotNull List<String> targetLabels,
      @Nullable String pathPrefix,
      @NotNull String scope,
      @NotNull List<ReferenceHit> hits,
      boolean truncated,
      int omittedTargets
  ) {
    return appendHitReportBody(
        sb,
        "implementations",
        targetLabels,
        pathPrefix,
        scope,
        hits,
        truncated,
        omittedTargets,
        "(no project implementations found)",
        "hint: Check ide_get_ide_status if indexing, or verify whether the symbol is concrete/final.",
        "hint: Retry with scope=\"all\" or without path_prefix, or use search_symbol to locate implementations by name."
    );
  }

  /**
   * Formats a complete {@code ide_find_references} report with project header and reference hits.
   *
   * @param project        target project
   * @param targetLabels   resolved target symbol summaries
   * @param pathPrefix     optional normalized path prefix filter
   * @param scope          applied reference scope ({@code "all"}, {@code "production"}, or {@code "tests"})
   * @param hits           collected semantic reference hits
   * @param truncated      {@code true} when results exceeded {@code max_results}
   * @param omittedTargets count of extra matching target candidates omitted past the disambiguation cap
   * @return formatted tool response
   */
  static @NotNull String formatReferencesReport(
      @NotNull Project project,
      @NotNull List<String> targetLabels,
      @Nullable String pathPrefix,
      @NotNull String scope,
      @NotNull List<ReferenceHit> hits,
      boolean truncated,
      int omittedTargets
  ) {
    StringBuilder sb = new StringBuilder();
    ProjectToolSupport.appendProjectHeader(sb, project);
    return appendReferencesBody(sb, targetLabels, pathPrefix, scope, hits, truncated, omittedTargets);
  }

  /**
   * Appends the {@code ide_find_references} body without {@code path_prefix}, {@code scope}, or
   * omitted-target metadata.
   *
   * @param sb           output buffer
   * @param targetLabels resolved target symbol summaries
   * @param hits         collected semantic reference hits
   * @param truncated    {@code true} when results exceeded {@code max_results}
   * @return formatted output string
   */
  static @NotNull String appendReferencesBody(
      @NotNull StringBuilder sb,
      @NotNull List<String> targetLabels,
      @NotNull List<ReferenceHit> hits,
      boolean truncated
  ) {
    return appendReferencesBody(sb, targetLabels, null, "all", hits, truncated, 0);
  }

  /**
   * Appends the {@code ide_find_references} body with an optional {@code pathPrefix}.
   *
   * @param sb           output buffer
   * @param targetLabels resolved target symbol summaries
   * @param pathPrefix   optional path prefix filter
   * @param hits         collected semantic reference hits
   * @param truncated    {@code true} when results exceeded {@code max_results}
   * @return formatted output string
   */
  static @NotNull String appendReferencesBody(
      @NotNull StringBuilder sb,
      @NotNull List<String> targetLabels,
      @Nullable String pathPrefix,
      @NotNull List<ReferenceHit> hits,
      boolean truncated
  ) {
    return appendReferencesBody(sb, targetLabels, pathPrefix, "all", hits, truncated, 0);
  }

  /**
   * Appends the {@code ide_find_references} body including ambiguity hints, scope metadata, and hits.
   *
   * @param sb             output buffer
   * @param targetLabels   resolved target symbol summaries
   * @param pathPrefix     optional normalized path prefix filter
   * @param scope          applied reference scope
   * @param hits           collected semantic reference hits
   * @param truncated      {@code true} when results exceeded {@code max_results}
   * @param omittedTargets number of omitted homonym candidates
   * @return formatted output string
   */
  static @NotNull String appendReferencesBody(
      @NotNull StringBuilder sb,
      @NotNull List<String> targetLabels,
      @Nullable String pathPrefix,
      @NotNull String scope,
      @NotNull List<ReferenceHit> hits,
      boolean truncated,
      int omittedTargets
  ) {
    return appendHitReportBody(
        sb,
        "references",
        targetLabels,
        pathPrefix,
        scope,
        hits,
        truncated,
        omittedTargets,
        "(no project references found)",
        "hint: Use search_text for string/comment occurrences, or check ide_get_ide_status if incomplete.",
        "hint: Retry with scope=\"all\" or without path_prefix, or use search_text for string/comment matches."
    );
  }

  private static @NotNull String appendHitReportBody(
      @NotNull StringBuilder sb,
      @NotNull String countLabel,
      @NotNull List<String> targetLabels,
      @Nullable String pathPrefix,
      @NotNull String scope,
      @NotNull List<ReferenceHit> hits,
      boolean truncated,
      int omittedTargets,
      @NotNull String emptyLine,
      @NotNull String emptyDefaultHint,
      @NotNull String emptyScopedHint
  ) {
    if (!targetLabels.isEmpty()) {
      sb.append("target_symbol: ").append(String.join("; ", targetLabels)).append('\n');
    }
    if (omittedTargets > 0) {
      sb.append("omitted_target_candidates: ").append(omittedTargets)
          .append("\nhint: Pass file_path + line or Class.member to narrow target.\n");
    }
    if (pathPrefix != null && !pathPrefix.isBlank()) {
      sb.append("path_prefix: ").append(pathPrefix).append('\n');
    }
    if (!"all".equals(scope)) {
      sb.append("scope: ").append(scope).append('\n');
    }
    sb.append(countLabel).append(": ").append(hits.size()).append('\n');
    sb.append("truncated: ").append(truncated);
    if (hits.isEmpty()) {
      sb.append('\n').append(emptyLine);
      if ((pathPrefix != null && !pathPrefix.isBlank()) || !"all".equals(scope)) {
        sb.append('\n').append(emptyScopedHint);
      } else {
        sb.append('\n').append(emptyDefaultHint);
      }
      return sb.toString();
    }
    for (ReferenceHit hit : hits) {
      sb.append("\n- ").append(hit.filePath());
      if (hit.line() > 0) {
        sb.append(':').append(hit.line());
        if (hit.column() > 0) {
          sb.append(':').append(hit.column());
        }
      }
      if (!hit.lineText().isEmpty()) {
        sb.append(" | ").append(hit.lineText());
      }
    }
    return sb.toString();
  }

  /**
   * Formats a complete {@code ide_get_file_symbols} outline report with project header.
   *
   * @param project     target project
   * @param displayPath normalized display path of the outlined file
   * @param language    PSI language display name
   * @param nodes       collected outline nodes
   * @param truncated   {@code true} when depth or node limits truncated the outline
   * @return formatted tool response
   */
  static @NotNull String formatFileSymbolsReport(
      @NotNull Project project,
      @NotNull String displayPath,
      @NotNull String language,
      @NotNull List<OutlineNode> nodes,
      boolean truncated
  ) {
    StringBuilder sb = new StringBuilder();
    ProjectToolSupport.appendProjectHeader(sb, project);
    return appendFileSymbolsBody(sb, displayPath, language, nodes, truncated);
  }

  /**
   * Appends the formatted outline tree (or empty-state fallback hint) for {@code ide_get_file_symbols}.
   *
   * @param sb          output buffer
   * @param displayPath normalized display path of the outlined file
   * @param language    PSI language display name
   * @param nodes       collected outline nodes
   * @param truncated   {@code true} when depth or node limits truncated the outline
   * @return formatted output string
   */
  static @NotNull String appendFileSymbolsBody(
      @NotNull StringBuilder sb,
      @NotNull String displayPath,
      @NotNull String language,
      @NotNull List<OutlineNode> nodes,
      boolean truncated
  ) {
    sb.append("file_path: ").append(displayPath).append('\n');
    sb.append("language: ").append(language).append('\n');
    sb.append("symbols: ").append(nodes.size()).append('\n');
    sb.append("truncated: ").append(truncated);
    if (nodes.isEmpty()) {
      sb.append("\n(no structural symbols found)")
          .append("\nhint: Use ide_get_active_editor (if open) or read_file to inspect this file.");
      return sb.toString();
    }
    for (OutlineNode node : nodes) {
      sb.append('\n').append("  ".repeat(Math.max(0, node.depth()))).append("- ").append(node.label());
      if (node.detail() != null && !node.detail().isBlank()) {
        sb.append(" (").append(node.detail()).append(')');
      }
      if (node.startLine() > 0) {
        sb.append(" [L").append(node.startLine());
        if (node.endLine() > node.startLine()) {
          sb.append('-').append(node.endLine());
        }
        sb.append(']');
      }
    }
    return sb.toString();
  }
}
