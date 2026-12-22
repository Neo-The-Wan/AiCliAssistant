package org.xutil.aicli.service.tools;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.*;
import org.xutil.aicli.service.tools.WorkspaceActionTools.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link WorkspaceActionTools}.
 */
class WorkspaceActionToolsTest {

  /**
   * Temporary project root directory injected by JUnit.
   */
  @TempDir
  Path projectDir;

  /**
   * Verifies project path containment checks used when scoping {@code ide_save_all}.
   */
  @Test
  void isPathInProjectMatchesNestedFilesAndAvoidsSiblingPrefixes() {
    assertTrue(WorkspaceActionTools.isPathInProject("C:\\Repo\\App\\", "c:/repo/app/src/Main.java", true));
    assertTrue(WorkspaceActionTools.isPathInProject("/work/app", "/work/app", false));
    assertFalse(WorkspaceActionTools.isPathInProject("/work/app", "/work/app-other/Main.java", false));
    assertFalse(WorkspaceActionTools.isPathInProject("/work/app", "/WORK/app/Main.java", false));
    assertFalse(WorkspaceActionTools.isPathInProject(null, "/work/app/Main.java", true));
  }

  /**
   * Verifies refresh path planning for empty lists, existing files, deleted files, and missing paths.
   *
   * @throws IOException if creating temporary test files fails
   */
  @Test
  void resolveRefreshPathsHandlesExistingDeletedAndMissingTargets() throws IOException {
    RefreshPlan noBaseEmpty = WorkspaceActionTools.resolveRefreshPaths(null, List.of());
    assertNotNull(noBaseEmpty.errorMessage());

    RefreshPlan baseRoot = WorkspaceActionTools.resolveRefreshPaths(projectDir.toString(), List.of());
    assertNull(baseRoot.errorMessage());
    assertEquals(List.of(projectDir.normalize()), baseRoot.targets());
    assertTrue(baseRoot.missingPaths().isEmpty());

    RefreshPlan blankListRoot = WorkspaceActionTools.resolveRefreshPaths(projectDir.toString(), Arrays.asList(" ", "\t"));
    assertNull(blankListRoot.errorMessage());
    assertEquals(List.of(projectDir.normalize()), blankListRoot.targets());
    assertTrue(blankListRoot.missingPaths().isEmpty());

    Path missingBase = projectDir.resolve("deleted-project");
    RefreshPlan missingBasePlan = WorkspaceActionTools.resolveRefreshPaths(missingBase.toString(), List.of());
    assertNull(missingBasePlan.errorMessage());
    assertTrue(missingBasePlan.targets().isEmpty());
    assertEquals(List.of(missingBase.toString()), missingBasePlan.missingPaths());

    Path srcDir = Files.createDirectories(projectDir.resolve("src"));
    Path existingFile = Files.writeString(srcDir.resolve("App.java"), "class App {}");
    Path deletedInExistingDir = srcDir.resolve("Deleted.java");
    Path missingDeep = projectDir.resolve("nonexistent/dir/File.java");

    RefreshPlan mixed = WorkspaceActionTools.resolveRefreshPaths(
        projectDir.toString(),
        Arrays.asList(" ", "src/App.java", "src/Deleted.java", "nonexistent/dir/File.java", existingFile.toString())
    );
    assertNull(mixed.errorMessage());
    assertEquals(List.of(existingFile.normalize(), srcDir.normalize()), mixed.targets());
    assertEquals(List.of(missingDeep.normalize().toString()), mixed.missingPaths());

    RefreshPlan relativeWithoutBase = WorkspaceActionTools.resolveRefreshPaths(null, List.of("src/App.java"));
    assertTrue(relativeWithoutBase.targets().isEmpty());
    assertEquals(List.of("src/App.java"), relativeWithoutBase.missingPaths());

    RefreshPlan invalidPathChars = WorkspaceActionTools.resolveRefreshPaths(projectDir.toString(), List.of("bad\0path"));
    assertTrue(invalidPathChars.targets().isEmpty());
    assertEquals(List.of("bad\0path"), invalidPathChars.missingPaths());
  }

  /**
   * Verifies refresh report formatting emits a deletion-sync fallback hint only when {@code missingPaths} is non-empty.
   */
  @Test
  void formatRefreshReportIncludesFallbackHintOnlyWhenPathsAreMissing() {
    RefreshPlan clean = new RefreshPlan(List.of(projectDir.resolve("src")), List.of(), null);
    String cleanReport = WorkspaceActionTools.formatRefreshReport("Demo", projectDir.toString(), true, clean);
    assertTrue(cleanReport.contains("refreshed_count: 1"));
    assertFalse(cleanReport.contains("missing_paths:"));
    assertFalse(cleanReport.contains("hint:"));

    RefreshPlan withMissing = new RefreshPlan(List.of(), List.of("deleted/pkg/A.java"), null);
    String missingReport = WorkspaceActionTools.formatRefreshReport("Demo", projectDir.toString(), true, withMissing);
    assertTrue(missingReport.contains("missing_paths: 1"));
    assertTrue(missingReport.contains("ide_refresh_files"));
  }
}
