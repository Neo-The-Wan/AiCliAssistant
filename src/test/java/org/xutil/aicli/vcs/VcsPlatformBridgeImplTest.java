package org.xutil.aicli.vcs;

import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.vcs.*;
import com.intellij.openapi.vcs.changes.*;
import com.intellij.openapi.vcs.history.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.*;
import org.xutil.aicli.service.tools.*;
import org.xutil.aicli.vcs.VcsPlatformBridge.*;

import java.lang.reflect.*;
import java.nio.file.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link VcsPlatformBridgeImpl}.
 */
class VcsPlatformBridgeImplTest {

  /**
   * Verifies background VCS tool windows do not fall back to all CHANGES in auto diff mode.
   */
  @Test
  void shouldUseAllChangesFallbackRequiresActiveVcsViewOrExplicitSelection() {
    assertFalse(VcsPlatformBridgeImpl.shouldUseAllChangesFallback(false, true, false));
    assertTrue(VcsPlatformBridgeImpl.shouldUseAllChangesFallback(false, true, true));
    assertTrue(VcsPlatformBridgeImpl.shouldUseAllChangesFallback(true, true, false));
    assertFalse(VcsPlatformBridgeImpl.shouldUseAllChangesFallback(true, false, true));
  }

  /**
   * Verifies commit diff does not leak default changelist edits when Commit UI is initialized with zero checked items.
   */
  @Test
  void shouldFallbackCommitToDefaultListRespectsInitializedEmptyCommitUi() {
    assertFalse(VcsPlatformBridgeImpl.shouldFallbackCommitToDefaultList(true, true));
    assertTrue(VcsPlatformBridgeImpl.shouldFallbackCommitToDefaultList(false, true));
    assertFalse(VcsPlatformBridgeImpl.shouldFallbackCommitToDefaultList(false, false));
  }

  /**
   * Verifies deleted paths resolve via their closest existing ancestor for real-path filtering.
   *
   * @param tempDir temporary directory used to construct synthetic paths
   * @throws Exception if creating the test directory or resolving its real path fails
   */
  @Test
  void resolveRealPathForMatchAndFilterHandleDeletedFiles(@TempDir Path tempDir) throws Exception {
    Path srcDir = Files.createDirectories(tempDir.resolve("src"));
    String realSrc = srcDir.toRealPath().toString();
    String resolvedDeleted = VcsPlatformBridgeImpl.resolveRealPathForMatch(tempDir, "src/missing/Deleted.java", false);
    assertEquals(
        ProjectToolSupport.normalizePathForMatch(Path.of(realSrc, "missing", "Deleted.java").toString(), false),
        resolvedDeleted
    );

    String candidate = tempDir.resolve("src/Deleted.java").toString();
    String basePath = tempDir.toString();
    assertTrue(VcsPlatformBridgeImpl.matchesPathFilter(candidate, tempDir, basePath, "src"));
    assertTrue(VcsPlatformBridgeImpl.matchesPathFilter(candidate, tempDir, basePath, "src/Deleted.java"));
    assertFalse(VcsPlatformBridgeImpl.matchesPathFilter(candidate, tempDir, basePath, "src/Deleted2.java"));
    assertFalse(VcsPlatformBridgeImpl.matchesPathFilter(candidate, tempDir, basePath, ".."));
  }

  /**
   * Verifies change revision ranges emit committed ranges only and return {@code null} for local changes without an after revision.
   */
  @Test
  @SuppressWarnings("removal")
  void extractVcsContextFormatsCommittedChangeRangesWithoutFabricatingLocalRanges() {
    VcsPlatformBridgeImpl bridge = new VcsPlatformBridgeImpl();

    ContentRevision revBefore = stubRevision("0123456789abcdef");
    ContentRevision revAfter = stubRevision("fedcba9876543210");
    ContentRevision workingRev = stubRevision("");

    assertEquals("01234567..fedcba98", VcsPlatformBridgeImpl.formatChangeRevisionRange(revBefore, revAfter));
    assertEquals("fedcba98", VcsPlatformBridgeImpl.formatChangeRevisionRange(null, revAfter));
    assertNull(VcsPlatformBridgeImpl.formatChangeRevisionRange(revBefore, null));
    assertNull(VcsPlatformBridgeImpl.formatChangeRevisionRange(revBefore, workingRev));

    DataContext committedCtx = dataId -> VcsDataKeys.SELECTED_CHANGES.is(dataId)
        ? new Change[]{new Change(revBefore, revAfter)}
        : null;
    VcsContextData committedContext = bridge.extractVcsContext(committedCtx);
    assertEquals("01234567..fedcba98", committedContext.changeRange());

    DataContext localEditCtx = dataId -> VcsDataKeys.SELECTED_CHANGES.is(dataId)
        ? new Change[]{new Change(revBefore, workingRev)}
        : null;
    VcsContextData localEditContext = bridge.extractVcsContext(localEditCtx);
    assertNull(localEditContext.changeRange());
  }

  private static ContentRevision stubRevision(String revisionHash) {
    VcsRevisionNumber revNumber = (VcsRevisionNumber) Proxy.newProxyInstance(
        VcsPlatformBridgeImplTest.class.getClassLoader(),
        new Class<?>[]{VcsRevisionNumber.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "asString" -> revisionHash;
          case "compareTo" -> 0;
          default -> null;
        }
    );
    return (ContentRevision) Proxy.newProxyInstance(
        VcsPlatformBridgeImplTest.class.getClassLoader(),
        new Class<?>[]{ContentRevision.class},
        (proxy, method, args) -> "getRevisionNumber".equals(method.getName()) ? revNumber : null
    );
  }
}
