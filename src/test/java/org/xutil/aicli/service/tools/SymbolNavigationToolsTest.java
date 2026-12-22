package org.xutil.aicli.service.tools;

import com.intellij.ide.structureView.*;
import com.intellij.ide.util.treeView.smartTree.*;
import com.intellij.navigation.*;
import com.intellij.openapi.editor.impl.*;
import com.intellij.openapi.util.*;
import com.intellij.openapi.vfs.*;
import com.intellij.psi.*;
import com.intellij.testFramework.*;
import org.junit.jupiter.api.*;
import org.xutil.aicli.service.tools.SymbolNavigationTools.*;

import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link SymbolNavigationTools}.
 */
class SymbolNavigationToolsTest {

  /**
   * Verifies that position and symbol argument combinations are validated.
   */
  @Test
  void validatePositionOrSymbolArgsEnforcesValidCombinations() {
    assertNull(SymbolNavigationTools.validatePositionOrSymbolArgs("ide_find_references", "src/A.java", 10, 5, null));
    assertNull(SymbolNavigationTools.validatePositionOrSymbolArgs("ide_find_references", "src/A.java", 10, null, null));
    assertNull(SymbolNavigationTools.validatePositionOrSymbolArgs("ide_find_references", null, null, null, "MyService"));
    assertNull(SymbolNavigationTools.validatePositionOrSymbolArgs("ide_find_references", "src/A.java", null, null, "run"));

    assertTrue(SymbolNavigationTools.validatePositionOrSymbolArgs("ide_find_references", "src/A.java", 0, null, null)
        .contains("line (0)"));
    assertTrue(SymbolNavigationTools.validatePositionOrSymbolArgs("ide_find_references", "src/A.java", 2, 0, null)
        .contains("column (0)"));
    assertTrue(SymbolNavigationTools.validatePositionOrSymbolArgs("ide_find_references", null, 2, null, null)
        .contains("file_path"));
    assertTrue(SymbolNavigationTools.validatePositionOrSymbolArgs("ide_find_references", "src/A.java", null, 3, null)
        .contains("line"));
    assertTrue(SymbolNavigationTools.validatePositionOrSymbolArgs("ide_find_references", "src/A.java", null, null, "  ")
        .contains("symbol_name"));
    assertTrue(SymbolNavigationTools.validatePositionOrSymbolArgs("ide_find_references", "src/A.java", 10, null, "run")
        .contains("not both"));
  }

  /**
   * Verifies offset resolution and line bounds handle indentation and boundaries.
   */
  @Test
  void resolveOffsetAndLineBoundsHandleIndentationAndBoundaries() {
    DocumentImpl emptyDoc = new DocumentImpl("");
    assertEquals("Invalid line range: file is empty.", SymbolNavigationTools.validateLineBounds(emptyDoc, 1));

    DocumentImpl doc = new DocumentImpl("package demo;\n    public void run() {\n    }\n");
    assertNull(SymbolNavigationTools.validateLineBounds(doc, 2));
    assertTrue(SymbolNavigationTools.validateLineBounds(doc, 10).contains("exceeds file line count"));

    // Omitting column advances to the first non-whitespace token ('p' in 'public').
    int autoOffset = SymbolNavigationTools.resolveOffset(doc, 2, null);
    assertEquals('p', doc.getCharsSequence().charAt(autoOffset));

    // Explicit column maps 1-based column and clamps at line end.
    int explicitOffset = SymbolNavigationTools.resolveOffset(doc, 2, 12);
    assertEquals('v', doc.getCharsSequence().charAt(explicitOffset));
    int clampedOffset = SymbolNavigationTools.resolveOffset(doc, 2, 500);
    assertEquals(doc.getLineEndOffset(1), clampedOffset);
  }

  /**
   * Verifies formatting and truncation of reference search hits.
   */
  @Test
  void appendReferencesBodyFormatsHitsAndTruncation() {
    StringBuilder sb = new StringBuilder();
    String out = SymbolNavigationTools.appendReferencesBody(
        sb,
        List.of("run (src/Service.java:42)"),
        List.of(
            new ReferenceHit("src/App.java", 18, 12, "service.run();"),
            new ReferenceHit("src/AppTest.java", 29, 5, "service.run();")
        ),
        true
    );
    assertEquals("""
        target_symbol: run (src/Service.java:42)
        references: 2
        truncated: true
        - src/App.java:18:12 | service.run();
        - src/AppTest.java:29:5 | service.run();""", out);
  }

  /**
   * Verifies formatting of definition and implementation results including compiled entries without line numbers.
   */
  @Test
  void appendDefinitionsAndImplementationsBodyFormatHitsAndEmptyStates() {
    String defOut = SymbolNavigationTools.appendDefinitionsBody(
        new StringBuilder(),
        List.of(
            new ReferenceHit("src/ServiceImpl.java", 14, 19, "public class ServiceImpl implements Service {"),
            new ReferenceHit("jar:///jdk/java/lang/String.class", 0, 0, "String")
        ),
        false
    );
    assertEquals("""
        definitions: 2
        truncated: false
        - src/ServiceImpl.java:14:19 | public class ServiceImpl implements Service {
        - jar:///jdk/java/lang/String.class | String""", defOut);

    String implOut = SymbolNavigationTools.appendImplementationsBody(
        new StringBuilder(),
        List.of("Service (src/Service.java:3)"),
        "src/main",
        "production",
        List.of(new ReferenceHit("src/main/ServiceImpl.java", 14, 14, "public class ServiceImpl implements Service {")),
        true,
        1
    );
    assertEquals("""
        target_symbol: Service (src/Service.java:3)
        omitted_target_candidates: 1
        hint: Pass file_path + line or Class.member to narrow target.
        path_prefix: src/main
        scope: production
        implementations: 1
        truncated: true
        - src/main/ServiceImpl.java:14:14 | public class ServiceImpl implements Service {""", implOut);

    String emptyImpl = SymbolNavigationTools.appendImplementationsBody(
        new StringBuilder(),
        List.of("FinalService (src/FinalService.java:3)"),
        null,
        "all",
        List.of(),
        false,
        0
    );
    assertTrue(emptyImpl.contains("implementations: 0\ntruncated: false\n(no project implementations found)"));

    String scopedEmptyImpl = SymbolNavigationTools.appendImplementationsBody(
        new StringBuilder(),
        List.of("Service (src/Service.java:3)"),
        "src/main",
        "tests",
        List.of(),
        false,
        0
    );
    assertTrue(scopedEmptyImpl.contains("search_symbol"));
    assertFalse(scopedEmptyImpl.contains("search_text"));

    String scanLimited = SymbolNavigationTools.appendNoTargetBody(
        new StringBuilder(),
        "references",
        null,
        null,
        null,
        null,
        "get",
        true
    );
    assertTrue(scanLimited.contains("symbol_scan_limit_reached: true"));
    assertTrue(scanLimited.contains("Class.member"));
  }

  /**
   * Verifies indented formatting of file symbol outlines.
   */
  @Test
  void appendFileSymbolsBodyFormatsIndentedOutline() {
    StringBuilder sb = new StringBuilder();
    String out = SymbolNavigationTools.appendFileSymbolsBody(
        sb,
        "src/Service.java",
        "Java",
        List.of(
            new OutlineNode(0, "Service", null, 3, 50),
            new OutlineNode(1, "run()", "void", 10, 15),
            new OutlineNode(1, "count", "int", 5, 5)
        ),
        false
    );
    assertEquals("""
        file_path: src/Service.java
        language: Java
        symbols: 3
        truncated: false
        - Service [L3-50]
          - run() (void) [L10-15]
          - count (int) [L5]""", out);
  }

  /**
   * Verifies outline node truncation and overflow flagging past max node limits.
   */
  @Test
  void addOutlineNodeTruncatesVerboseLabelsAndOnlyFlagsOverflowPastMaxNodes() {
    List<OutlineNode> nodes = new ArrayList<>();
    boolean[] truncated = {false};

    String longLabel = "m".repeat(IdeToolConstants.MAX_OUTLINE_LABEL_CHARS + 40);
    String longDetail = "d".repeat(IdeToolConstants.MAX_OUTLINE_DETAIL_CHARS + 30);
    assertTrue(SymbolNavigationTools.addOutlineNode(nodes, truncated, 0, "  " + longLabel + "  ", longDetail, new SymbolNavigationTools.LineSpan(1, 5)));
    assertEquals(1, nodes.size());
    assertTrue(nodes.getFirst().label().length() <= IdeToolConstants.MAX_OUTLINE_LABEL_CHARS);
    assertTrue(nodes.getFirst().label().endsWith("..."));
    assertFalse(nodes.getFirst().label().contains("\n"));
    assertNotNull(nodes.getFirst().detail());
    assertTrue(nodes.getFirst().detail().length() <= IdeToolConstants.MAX_OUTLINE_DETAIL_CHARS);
    assertTrue(nodes.getFirst().detail().endsWith("..."));

    // Blank labels at capacity must not falsely set truncated.
    for (int i = 1; i < IdeToolConstants.MAX_FILE_SYMBOL_NODES; i++) {
      assertTrue(SymbolNavigationTools.addOutlineNode(nodes, truncated, 0, "sym" + i, null, new SymbolNavigationTools.LineSpan(i, i)));
    }
    assertFalse(truncated[0]);
    assertTrue(SymbolNavigationTools.addOutlineNode(nodes, truncated, 0, "   ", null, new SymbolNavigationTools.LineSpan(1, 1)));
    assertFalse(truncated[0]);

    // Adding a non-blank node past MAX_FILE_SYMBOL_NODES triggers truncation.
    assertFalse(SymbolNavigationTools.addOutlineNode(nodes, truncated, 0, "overflow", null, new SymbolNavigationTools.LineSpan(999, 999)));
    assertTrue(truncated[0]);
    assertEquals(IdeToolConstants.MAX_FILE_SYMBOL_NODES, nodes.size());
  }

  /**
   * Verifies symbol name ranking surfaces late exact matches within the scan limit.
   */
  @Test
  void rankMatchingSymbolNamesFindsLateExactMatchWithinScanLimit() {
    List<String> indexOrder = new ArrayList<>();
    for (int i = 0; i < 40; i++) {
      indexOrder.add("otherServiceHelper" + i);
    }
    indexOrder.add("Service");

    List<String> ranked = SymbolNavigationTools.rankMatchingSymbolNames(indexOrder, "Service", 5, 100);
    assertEquals(5, ranked.size());
    assertEquals("Service", ranked.getFirst());
  }

  /**
   * Verifies path prefix normalization and segment-boundary matching.
   */
  @Test
  void normalizeAndMatchPathPrefixRespectSegmentBoundaries() {
    assertNull(SymbolNavigationTools.normalizePathPrefix("C:/repo", "   "));
    assertNull(SymbolNavigationTools.normalizePathPrefix("C:/repo", "."));
    assertNull(SymbolNavigationTools.normalizePathPrefix("C:/repo", "src/.."));
    assertEquals("main", SymbolNavigationTools.normalizePathPrefix("C:/repo", "src/../main/"));
    assertEquals("src/main", SymbolNavigationTools.normalizePathPrefix("C:/repo", ".\\src\\main\\"));
    assertEquals("src/main", SymbolNavigationTools.normalizePathPrefix("C:/repo", "C:/repo/src/main/"));

    assertTrue(SymbolNavigationTools.matchesPathPrefix("src/main/App.java", "src/main"));
    assertFalse(SymbolNavigationTools.matchesPathPrefix("src/main2/App.java", "src/main"));
    assertTrue(SymbolNavigationTools.matchesPathPrefix("src/main/App.java", null));
  }

  /**
   * Verifies reference scope parsing and qualified symbol parsing on valid and invalid inputs.
   */
  @Test
  void referenceScopeAndQualifiedSymbolParsingHandleValidAndInvalidInputs() {
    assertEquals("all", SymbolNavigationTools.normalizeReferenceScope(null));
    assertEquals("all", SymbolNavigationTools.normalizeReferenceScope("  "));
    assertEquals("production", SymbolNavigationTools.normalizeReferenceScope(" PRODUCTION "));
    assertEquals("tests", SymbolNavigationTools.normalizeReferenceScope("Tests"));
    assertNull(SymbolNavigationTools.normalizeReferenceScope("module"));

    SymbolQuery unqualified = SymbolNavigationTools.parseSymbolQuery("  run  ");
    assertEquals("run", unqualified.shortName());
    assertNull(unqualified.qualifier());
    assertTrue(SymbolNavigationTools.matchesQualifiedContext(unqualified, null, null, null));

    SymbolQuery memberQuery = SymbolNavigationTools.parseSymbolQuery("MyService.run");
    assertEquals("run", memberQuery.shortName());
    assertEquals("MyService", memberQuery.qualifier());
    assertTrue(SymbolNavigationTools.matchesQualifiedContext(memberQuery, null, "Outer.MyService", null));
    assertTrue(SymbolNavigationTools.matchesQualifiedContext(memberQuery, "org.demo.MyService.run", null, null));
    assertTrue(SymbolNavigationTools.matchesQualifiedContext(memberQuery, null, null, "(com.example.MyService)"));
    assertTrue(SymbolNavigationTools.matchesQualifiedContext(memberQuery, null, null, "(in com.example.MyService)"));
    assertTrue(SymbolNavigationTools.matchesQualifiedContext(memberQuery, null, null, "(in MyService)"));
    assertTrue(SymbolNavigationTools.matchesQualifiedContext(memberQuery, null, null, "method (MyService)"));
    assertFalse(SymbolNavigationTools.matchesQualifiedContext(memberQuery, null, "OtherService", null));
    assertFalse(SymbolNavigationTools.matchesQualifiedContext(memberQuery, null, null, "(in MyServiceHelper)"));
    assertFalse(SymbolNavigationTools.matchesQualifiedContext(memberQuery, null, null, "(in MyService.Inner)"));
    assertFalse(SymbolNavigationTools.matchesQualifiedContext(memberQuery, null, null, "method (MyService.Inner)"));

    StringBuilder refsScoped = new StringBuilder();
    assertEquals("""
            target_symbol: run (src/Service.java:42)
            omitted_target_candidates: 4
            hint: Pass file_path + line or Class.member to narrow target.
            path_prefix: src/main
            scope: production
            references: 0
            truncated: false
            (no project references found)
            hint: Retry with scope="all" or without path_prefix, or use search_text for string/comment matches.""",
        SymbolNavigationTools.appendReferencesBody(
            refsScoped, List.of("run (src/Service.java:42)"), "src/main", "production", List.of(), false, 4
        )
    );

    StringBuilder refsEmptyUnfiltered = new StringBuilder();
    String unfilteredOut = SymbolNavigationTools.appendReferencesBody(
        refsEmptyUnfiltered, List.of("run"), null, "all", List.of(), false, 0
    );
    assertTrue(unfilteredOut.contains("hint: Use search_text for string/comment occurrences"));

    StringBuilder missingAtPos = new StringBuilder();
    String missingPosOut = SymbolNavigationTools.appendNoReferenceTargetBody(
        missingAtPos, "C:/repo", "C:/repo/src/A.java", 10, 4, null
    );
    assertTrue(missingPosOut.contains("No symbol found at src/A.java:10:4."));
    assertTrue(missingPosOut.contains("hint: Check line/column via ide_get_file_symbols or ide_get_active_editor"));

    StringBuilder missingByName = new StringBuilder();
    String missingNameOut = SymbolNavigationTools.appendNoReferenceTargetBody(
        missingByName, "C:/repo", null, null, null, "MissingSym"
    );
    assertTrue(missingNameOut.contains("No symbol found matching 'MissingSym'."));
    assertTrue(missingNameOut.contains("hint: Check search_symbol, pass file_path + line, or verify ide_get_ide_status"));

    StringBuilder missingByNameInFile = new StringBuilder();
    String missingInFileOut = SymbolNavigationTools.appendNoReferenceTargetBody(
        missingByNameInFile, "C:/repo", "C:/repo/src/A.java", null, null, "MissingSym"
    );
    assertTrue(missingInFileOut.contains("No symbol found matching 'MissingSym' in src/A.java."));

    StringBuilder emptySymbols = new StringBuilder();
    String emptySymbolsOut = SymbolNavigationTools.appendFileSymbolsBody(
        emptySymbols, "notes.txt", "Plain text", List.of(), false
    );
    assertTrue(emptySymbolsOut.contains("(no structural symbols found)"));
    assertTrue(emptySymbolsOut.contains("hint: Use ide_get_active_editor (if open) or read_file"));
  }

  /**
   * Verifies depth truncation in one subtree does not abort sibling or subsequent top-level symbols.
   */
  @Test
  void collectTreeOutlineContinuesSiblingAndRootBranchesPastDepthTruncation() {
    TreeElement[] roots = new TreeElement[]{
        stubTree("ClassA", null,
            stubTree("Inner", null, stubTree("innerMethod()", "void")),
            stubTree("siblingAfterInner()", "int")
        ),
        stubTree("ClassB", null, stubTree("bMethod()", "void"))
    };

    List<OutlineNode> depth1Nodes = new ArrayList<>();
    assertTrue(SymbolNavigationTools.collectTreeOutline(roots, null, 1, depth1Nodes));
    assertEquals(List.of("ClassA", "ClassB"), depth1Nodes.stream().map(OutlineNode::label).toList());

    List<OutlineNode> depth2Nodes = new ArrayList<>();
    assertTrue(SymbolNavigationTools.collectTreeOutline(roots, null, 2, depth2Nodes));
    assertEquals(
        List.of("ClassA", "Inner", "siblingAfterInner()", "ClassB", "bMethod()"),
        depth2Nodes.stream().map(OutlineNode::label).toList()
    );

    List<OutlineNode> fullNodes = new ArrayList<>();
    assertFalse(SymbolNavigationTools.collectTreeOutline(roots, null, 3, fullNodes));
    assertEquals(6, fullNodes.size());

    // Embedded newlines in presentation labels/details must be collapsed to single lines.
    List<OutlineNode> sanitized = new ArrayList<>();
    assertFalse(SymbolNavigationTools.collectTreeOutline(
        new TreeElement[]{stubTree("Multi\nLine\r\nLabel", "ret\ntype")},
        null,
        2,
        sanitized
    ));
    assertEquals("Multi Line  Label", sanitized.getFirst().label());
    assertEquals("ret type", sanitized.getFirst().detail());
    assertEquals("crlf  text here", SymbolNavigationTools.collapseSingleLine("  crlf\r\ntext\nhere\r "));
  }

  /**
   * Verifies library fallback behavior when project lookup returns exact, fuzzy, or empty results.
   */
  @Test
  void mergeGlobalAndLibraryMatchesPrefersExactLibraryOverFuzzyProjectHits() {
    PsiElement exactProject = stubNamedElement("Files");
    PsiElement fuzzyProject = stubNamedElement("MyFilesHelper");
    PsiElement exactLib = stubNamedElement("Files");

    assertTrue(SymbolNavigationTools.hasExactShortNameMatch(List.of(fuzzyProject, exactProject), "Files"));
    assertFalse(SymbolNavigationTools.hasExactShortNameMatch(List.of(fuzzyProject), "Files"));

    // Exact match in project must skip library lookup.
    AtomicInteger libraryCalls = new AtomicInteger();
    List<PsiElement> fromProject = SymbolNavigationTools.mergeGlobalAndLibraryMatches(
        List.of(exactProject), "Files", true,
        exactOnly -> {
          libraryCalls.incrementAndGet();
          return List.of(exactLib);
        }
    );
    assertEquals(List.of(exactProject), fromProject);
    assertEquals(0, libraryCalls.get());

    // Fuzzy-only project match queries libraries with exactOnly=true and prefers exact library hit.
    AtomicBoolean observedExactOnly = new AtomicBoolean(false);
    List<PsiElement> preferredLib = SymbolNavigationTools.mergeGlobalAndLibraryMatches(
        List.of(fuzzyProject), "Files", true,
        exactOnly -> {
          observedExactOnly.set(exactOnly);
          return List.of(exactLib);
        }
    );
    assertTrue(observedExactOnly.get());
    assertEquals(List.of(exactLib), preferredLib);

    // When library exact lookup finds nothing, retain the fuzzy project match.
    List<PsiElement> keptFuzzy = SymbolNavigationTools.mergeGlobalAndLibraryMatches(
        List.of(fuzzyProject), "Files", true, exactOnly -> List.of()
    );
    assertEquals(List.of(fuzzyProject), keptFuzzy);

    // Empty project results fall back to full library search (exactOnly=false).
    AtomicBoolean emptyExactOnly = new AtomicBoolean(true);
    List<PsiElement> fullLibFallback = SymbolNavigationTools.mergeGlobalAndLibraryMatches(
        List.of(), "Files", true,
        exactOnly -> {
          emptyExactOnly.set(exactOnly);
          return List.of(exactLib);
        }
    );
    assertFalse(emptyExactOnly.get());
    assertEquals(List.of(exactLib), fullLibFallback);

    // Disabled library fallback returns project matches unchanged.
    assertEquals(
        List.of(fuzzyProject),
        SymbolNavigationTools.mergeGlobalAndLibraryMatches(List.of(fuzzyProject), "Files", false, exactOnly -> List.of(exactLib))
    );
  }

  /**
   * Verifies immediate qualifier matching avoids matching nested inner-class members against outer qualifiers.
   */
  @Test
  void matchesSymbolQualifierRespectsImmediateEnclosingQualifier() {
    PsiElement outer = stubQualifiedElement("Outer", "pkg.Outer", null);
    PsiElement inner = stubQualifiedElement("Inner", "pkg.Outer.Inner", outer);
    PsiElement innerMethod = stubNamedElement("run", inner);
    PsiElement outerMethod = stubNamedElement("run", outer);

    assertTrue(SymbolNavigationTools.matchesSymbolQualifier(innerMethod, SymbolNavigationTools.parseSymbolQuery("Inner.run")));
    assertTrue(SymbolNavigationTools.matchesSymbolQualifier(innerMethod, SymbolNavigationTools.parseSymbolQuery("Outer.Inner.run")));
    assertFalse(SymbolNavigationTools.matchesSymbolQualifier(innerMethod, SymbolNavigationTools.parseSymbolQuery("Outer.run")));

    assertTrue(SymbolNavigationTools.matchesSymbolQualifier(outerMethod, SymbolNavigationTools.parseSymbolQuery("Outer.run")));
    assertTrue(SymbolNavigationTools.matchesSymbolQualifier(outerMethod, SymbolNavigationTools.parseSymbolQuery("pkg.Outer.run")));
  }

  /**
   * Verifies bounded hit collection sorts deterministically across targets without starving secondary targets.
   */
  @Test
  void boundedSortedHitCollectorSortsAcrossTargetsWithoutStarvingSecondaryTargets() {
    BoundedSortedHitCollector collector = new BoundedSortedHitCollector(2, 3);

    BoundedSortedHitCollector.TargetSession firstTarget = collector.newTargetSession();
    assertTrue(firstTarget.accept(new ReferenceHit("z/Z.java", 20, 1, "z20")));
    assertTrue(firstTarget.accept(new ReferenceHit("z/Z.java", 10, 1, "z10")));
    assertTrue(firstTarget.accept(new ReferenceHit("m/M.java", 5, 1, "m5")));
    // Reaching perTargetScanLimit stops only the first target scan cleanly.
    assertFalse(firstTarget.accept(new ReferenceHit("z/Z.java", 30, 1, "z30")));

    // Secondary target must still contribute earlier-sorted hits.
    BoundedSortedHitCollector.TargetSession secondTarget = collector.newTargetSession();
    assertTrue(secondTarget.accept(new ReferenceHit("a/A.java", 3, 2, "a3")));

    assertTrue(collector.isTruncated());
    assertEquals(
        List.of(
            new ReferenceHit("a/A.java", 3, 2, "a3"),
            new ReferenceHit("m/M.java", 5, 1, "m5")
        ),
        collector.sortedHits()
    );
  }

  /**
   * Verifies element sub-range computation rejects invalid offsets and safely falls back for bad relative ranges.
   */
  @Test
  void resolveElementSubRangeGuardsInvalidOffsets() {
    TextRange hostRange = new TextRange(10, 20);
    assertEquals(new TextRange(12, 15), SymbolNavigationTools.resolveElementSubRange(hostRange, new TextRange(2, 5)));
    assertEquals(hostRange, SymbolNavigationTools.resolveElementSubRange(hostRange, null));
    assertEquals(hostRange, SymbolNavigationTools.resolveElementSubRange(hostRange, new UnfairTextRange(-1, 3)));
    assertEquals(hostRange, SymbolNavigationTools.resolveElementSubRange(hostRange, new UnfairTextRange(6, 2)));
    assertNull(SymbolNavigationTools.resolveElementSubRange(new UnfairTextRange(-5, 2), new TextRange(0, 1)));
  }

  /**
   * Verifies local fuzzy PSI element fallback ranks stronger matches ahead of earlier file occurrences.
   */
  @Test
  void rankNamedElementsByQueryPrefersStartMatchOverEarlierSubstringMatch() {
    List<PsiElement> candidates = new ArrayList<>(List.of(
        stubNamedElement("zz_run_helper_x"),
        stubNamedElement("internalRunHelper"),
        stubNamedElement("runAsync")
    ));
    SymbolNavigationTools.rankNamedElementsByQuery(candidates, "run");
    assertEquals("runAsync", ((PsiNamedElement) candidates.getFirst()).getName());
  }

  /**
   * Verifies structure tree outline ignores line spans for PSI values belonging to other files.
   */
  @Test
  void collectTreeOutlineIgnoresPsiSpansFromForeignFiles() {
    LightVirtualFile targetVf = new LightVirtualFile("Target.java", "class Target {}");
    LightVirtualFile foreignVf = new LightVirtualFile("Foreign.java", "class Foreign {}");
    PsiFile targetPsiFile = stubPsiFile(targetVf);
    PsiFile foreignPsiFile = stubPsiFile(foreignVf);

    DocumentImpl doc = new DocumentImpl("line1\nline2\nline3\n");
    TreeElement[] roots = new TreeElement[]{
        stubStructureNode("localMethod()", targetPsiFile, new TextRange(6, 11)),
        stubStructureNode("foreignMember()", foreignPsiFile, new TextRange(12, 17))
    };

    List<OutlineNode> nodes = new ArrayList<>();
    assertFalse(SymbolNavigationTools.collectTreeOutline(roots, doc, targetVf, 3, nodes));
    assertEquals(2, nodes.size());
    assertEquals(2, nodes.get(0).startLine());
    assertEquals(2, nodes.get(0).endLine());
    assertEquals(0, nodes.get(1).startLine());
    assertEquals(0, nodes.get(1).endLine());
  }

  private static PsiElement stubNamedElement(String name) {
    return stubNamedElement(name, null);
  }

  private static PsiElement stubNamedElement(String name, PsiElement parent) {
    return (PsiElement) Proxy.newProxyInstance(
        SymbolNavigationToolsTest.class.getClassLoader(),
        new Class<?>[]{PsiNamedElement.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "getName" -> name;
          case "getParent" -> parent;
          default -> null;
        }
    );
  }

  private static PsiElement stubQualifiedElement(String name, String qualifiedName, PsiElement parent) {
    return (PsiElement) Proxy.newProxyInstance(
        SymbolNavigationToolsTest.class.getClassLoader(),
        new Class<?>[]{PsiQualifiedNamedElement.class, PsiNamedElement.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "getName" -> name;
          case "getQualifiedName" -> qualifiedName;
          case "getParent" -> parent;
          default -> null;
        }
    );
  }

  private static PsiFile stubPsiFile(VirtualFile vf) {
    return (PsiFile) Proxy.newProxyInstance(
        SymbolNavigationToolsTest.class.getClassLoader(),
        new Class<?>[]{PsiFile.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "getVirtualFile" -> vf;
          case "isValid" -> true;
          default -> null;
        }
    );
  }

  private static StructureViewTreeElement stubStructureNode(String label, PsiFile containingFile, TextRange range) {
    PsiElement value = (PsiElement) Proxy.newProxyInstance(
        SymbolNavigationToolsTest.class.getClassLoader(),
        new Class<?>[]{PsiElement.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "isValid" -> true;
          case "getContainingFile" -> containingFile;
          case "getTextRange" -> range;
          default -> null;
        }
    );
    return new StructureViewTreeElement() {
      @Override
      public Object getValue() {
        return value;
      }

      @Override
      public ItemPresentation getPresentation() {
        return stubTree(label, null).getPresentation();
      }

      @Override
      public TreeElement[] getChildren() {
        return TreeElement.EMPTY_ARRAY;
      }

      @Override
      public void navigate(boolean requestFocus) {
      }

      @Override
      public boolean canNavigate() {
        return false;
      }

      @Override
      public boolean canNavigateToSource() {
        return false;
      }
    };
  }

  private static TreeElement stubTree(String text, String detail, TreeElement... children) {
    return new TreeElement() {
      @Override
      public ItemPresentation getPresentation() {
        return new ItemPresentation() {
          @Override
          public String getPresentableText() {
            return text;
          }

          @Override
          public String getLocationString() {
            return detail;
          }

          @Override
          public javax.swing.Icon getIcon(boolean unused) {
            return null;
          }
        };
      }

      @Override
      public TreeElement[] getChildren() {
        return children;
      }
    };
  }

  /**
   * Verifies {@link BoundedSortedHitCollector} preserves distinct labels sharing {@code (filePath, 0, 0)}.
   */
  @Test
  void boundedSortedHitCollectorKeepsDistinctZeroLocationHits() {
    BoundedSortedHitCollector collector = new BoundedSortedHitCollector(10);
    collector.addDirect(new ReferenceHit("lib.jar!/Foo.class", 0, 0, "void bar(int)"));
    collector.addDirect(new ReferenceHit("lib.jar!/Foo.class", 0, 0, "void bar(String)"));
    collector.addDirect(new ReferenceHit("lib.jar!/Foo.class", 0, 0, "void bar(int)"));
    List<ReferenceHit> hits = collector.sortedHits();
    assertEquals(2, hits.size());
    assertEquals("void bar(String)", hits.get(0).lineText());
    assertEquals("void bar(int)", hits.get(1).lineText());
  }
}
