package org.xutil.aicli.service.tools;

import com.intellij.openapi.progress.*;
import org.junit.jupiter.api.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link ProjectToolSupport}.
 */
class ProjectToolSupportTest {

  private record Candidate(String basePath, String name) {
  }

  /**
   * Verifies {@link ProjectToolSupport#awaitFuture} behavior on success, timeout, interruption, and failures.
   */
  @Test
  void awaitFutureTranslatesTimeoutsInterruptionsAndExceptions() {
    assertEquals("ok", ProjectToolSupport.awaitFuture(
        CompletableFuture.completedFuture("ok"), 1000L, "timeout", "interrupted"));

    CompletableFuture<String> never = new CompletableFuture<>();
    IllegalStateException timeoutEx = assertThrows(IllegalStateException.class,
        () -> ProjectToolSupport.awaitFuture(never, 20L, "timed out", "interrupted"));
    assertEquals("timed out", timeoutEx.getMessage());
    assertTrue(never.isCancelled());

    CompletableFuture<String> runtimeFail = new CompletableFuture<>();
    runtimeFail.completeExceptionally(new IllegalArgumentException("bad arg"));
    assertThrows(IllegalArgumentException.class,
        () -> ProjectToolSupport.awaitFuture(runtimeFail, 1000L, "t", "i"));

    CompletableFuture<String> checkedFail = new CompletableFuture<>();
    checkedFail.completeExceptionally(new Exception("checked"));
    IllegalStateException wrapped = assertThrows(IllegalStateException.class,
        () -> ProjectToolSupport.awaitFuture(checkedFail, 1000L, "t", "i"));
    assertEquals("checked", wrapped.getCause().getMessage());

    CompletableFuture<String> cancelled = new CompletableFuture<>();
    cancelled.cancel(false);
    IllegalStateException cancelledEx = assertThrows(IllegalStateException.class,
        () -> ProjectToolSupport.awaitFuture(cancelled, 1000L, "t", "i", "Editor open cancelled."));
    assertEquals("Editor open cancelled.", cancelledEx.getMessage());

    CompletableFuture<String> pceFuture = new CompletableFuture<>();
    pceFuture.completeExceptionally(new ProcessCanceledException());
    assertThrows(ProcessCanceledException.class,
        () -> ProjectToolSupport.awaitFuture(pceFuture, 1000L, "t", "i", "Project is closed."));

    CompletableFuture<String> pending = new CompletableFuture<>();
    Thread.currentThread().interrupt();
    try {
      IllegalStateException interruptedEx = assertThrows(IllegalStateException.class,
          () -> ProjectToolSupport.awaitFuture(pending, 1000L, "timeout", "interrupted"));
      assertEquals("interrupted", interruptedEx.getMessage());
      assertTrue(Thread.currentThread().isInterrupted());
      assertTrue(pending.isCancelled());
    } finally {
      Thread.interrupted();
    }
  }

  /**
   * Verifies positive parameter clamping helpers.
   */
  @Test
  void clampingHelpers() {
    assertEquals(400, ProjectToolSupport.clampMaxLines(null, 400));
    assertEquals(400, ProjectToolSupport.clampMaxLines(0, 400));
    assertEquals(400, ProjectToolSupport.clampMaxLines(-5, 400));
    assertEquals(50, ProjectToolSupport.clampMaxLines(50, 400));
    assertEquals(IdeToolConstants.MAX_ALLOWED_LINES, ProjectToolSupport.clampMaxLines(99_999, 400));

    assertEquals(10, ProjectToolSupport.clampPositive(null, 10, 50));
    assertEquals(50, ProjectToolSupport.clampPositive(100, 10, 50));

    assertEquals(1, ProjectToolSupport.clampMinOne(null));
    assertEquals(1, ProjectToolSupport.clampMinOne(0));
    assertEquals(1, ProjectToolSupport.clampMinOne(-3));
    assertEquals(7, ProjectToolSupport.clampMinOne(7));
  }

  /**
   * Verifies project matching by exact path, subdirectory, most-specific nested root, case sensitivity, and name fallback.
   */
  @Test
  void matchProjectByPathHandlesNestedPathsCaseAndNameFallback() {
    Candidate root = new Candidate("C:\\Repo", "Workspace");
    Candidate nested = new Candidate("C:\\Repo\\SubModule\\", "SubModule");
    Candidate unix = new Candidate("/home/dev/project/", "Project");
    List<Candidate> candidates = List.of(root, nested, unix);

    assertEquals(root, ProjectToolSupport.matchProjectByPath(
        candidates, Candidate::basePath, Candidate::name, "c:/repo/README.md", true));
    assertEquals(root, ProjectToolSupport.matchProjectByPath(
        candidates, Candidate::basePath, Candidate::name, "c:/repo/sub/../.", true));
    assertEquals(nested, ProjectToolSupport.matchProjectByPath(
        candidates, Candidate::basePath, Candidate::name, "c:\\repo\\submodule\\src\\Main.java", true));
    assertNull(ProjectToolSupport.matchProjectByPath(
        candidates, Candidate::basePath, Candidate::name, "C:/REPO/src", false));
    assertEquals(unix, ProjectToolSupport.matchProjectByPath(
        candidates, Candidate::basePath, Candidate::name, "///home/dev/project/src/App.java", false));
    assertEquals("/home/user/proj", ProjectToolSupport.normalizePathForMatch("///home/user/proj", false));
    assertEquals("//server/share", ProjectToolSupport.normalizePathForMatch("//server/share", false));
    assertEquals("//server/share/x",
        ProjectToolSupport.normalizePathForMatch("//server/share/dir/../../x", false));
    assertEquals("//server/share",
        ProjectToolSupport.normalizePathForMatch("\\\\server\\share\\sub\\..", false));
    assertEquals("jar:///a/c.jar",
        ProjectToolSupport.normalizePathForMatch("jar:///a/b/../c.jar", false));
    assertEquals("temp:///main.java",
        ProjectToolSupport.normalizePathForMatch("temp:///src/../Main.java", true));
    assertEquals(root, ProjectToolSupport.matchProjectByPath(
        candidates, Candidate::basePath, Candidate::name, "workspace", false));
    // Relative project name matching a directory in user.dir must still match by project name, not CWD.
    Candidate aiCliCandidate = new Candidate("X:\\Other\\CustomRoot", "AiCliAssistant");
    assertEquals(aiCliCandidate, ProjectToolSupport.matchProjectByPath(
        List.of(root, aiCliCandidate), Candidate::basePath, Candidate::name, "AiCliAssistant", true));
    assertNull(ProjectToolSupport.matchProjectByPath(
        candidates, Candidate::basePath, Candidate::name, "   ", true));
    assertNull(ProjectToolSupport.matchProjectByPath(
        candidates, Candidate::basePath, Candidate::name, "nonexistent", true));
  }

  /**
   * Verifies path resolution and display-path relativization helpers.
   */
  @Test
  void resolveCandidatePathAndToDisplayPath() {
    assertNull(ProjectToolSupport.resolveCandidatePath("C:/work", "  "));
    assertNull(ProjectToolSupport.resolveCandidatePath(null, "src/Main.java"));
    if (!com.intellij.openapi.util.SystemInfo.isWindows) {
      assertEquals(
          Path.of("/other/File.txt").normalize(),
          ProjectToolSupport.resolveCandidatePath(null, "/other/File.txt")
      );
      assertEquals(
          Path.of("/other/File.txt").normalize(),
          ProjectToolSupport.resolveCandidatePath("/work", "/other/File.txt")
      );
    } else {
      assertNull(ProjectToolSupport.resolveCandidatePath(null, "/other/File.txt"));
      assertNull(ProjectToolSupport.resolveCandidatePath("C:/work", "/other/File.txt"));
    }
    assertEquals(
        Path.of("/work/src/Main.java").normalize(),
        ProjectToolSupport.resolveCandidatePath("/work", "src/./Main.java")
    );

    assertEquals("src/Main.java", ProjectToolSupport.toDisplayPath("/work/app", "/work/app/src/Main.java"));
    assertEquals(".", ProjectToolSupport.toDisplayPath("/work/app", "/work/app"));
    if (!com.intellij.openapi.util.SystemInfo.isFileSystemCaseSensitive) {
      assertEquals("src/Main.java", ProjectToolSupport.toDisplayPath("/Work/App", "/work/app/src/Main.java"));
      assertEquals(".", ProjectToolSupport.toDisplayPath("/Work/App", "/work/app"));
    }
    assertEquals("/outside/File.java", ProjectToolSupport.toDisplayPath("/work/app", "/outside/File.java"));
    assertEquals("/any/File.java", ProjectToolSupport.toDisplayPath(null, "/any/File.java"));
  }

  /**
   * Verifies project path matching and containment across real paths and symlinks when supported.
   *
   * @param tempDir JUnit temporary directory
   * @throws Exception if temporary files or symlinks fail to create
   */
  @Test
  void pathContainmentAndRealPathMatching(@org.junit.jupiter.api.io.TempDir Path tempDir) throws Exception {
    Path realRoot = Files.createDirectories(tempDir.resolve("real-project"));
    Path nestedFile = Files.writeString(Files.createDirectories(realRoot.resolve("src")).resolve("App.java"), "class App {}");

    assertTrue(ProjectToolSupport.isPathWithinBase(
        realRoot.toString(),
        realRoot.resolve("src/../src/App.java").toString(),
        false
    ));

    Path linkPath = tempDir.resolve("linked-project");
    try {
      Files.createSymbolicLink(linkPath, realRoot);
    } catch (Exception e) {
      Assumptions.abort("Symbolic links are not permitted in this environment: " + e.getMessage());
    }

    Candidate realCandidate = new Candidate(realRoot.toString(), "Real");
    assertEquals(realCandidate, ProjectToolSupport.matchProjectByPath(
        List.of(realCandidate),
        Candidate::basePath,
        Candidate::name,
        linkPath.resolve("src/App.java").toString(),
        false
    ));
    assertTrue(ProjectToolSupport.isPathWithinBase(
        realRoot.toString(),
        nestedFile.toString().replace(realRoot.toString(), linkPath.toString()),
        false
    ));

    String missingUnderLink = linkPath.resolve("src/DeletedOrNew.java").toString();
    String missingNestedUnderLink = linkPath.resolve("new-pkg/sub/Created.java").toString();
    assertTrue(ProjectToolSupport.isPathWithinBase(realRoot.toString(), missingUnderLink, false));
    assertTrue(ProjectToolSupport.isPathWithinBase(realRoot.toString(), missingNestedUnderLink, false));
    assertEquals("src/DeletedOrNew.java", ProjectToolSupport.toDisplayPath(realRoot.toString(), missingUnderLink));
    assertEquals("new-pkg/sub/Created.java", ProjectToolSupport.toDisplayPath(realRoot.toString(), missingNestedUnderLink));
    Candidate otherCandidate = new Candidate(tempDir.resolve("other").toString(), "Other");
    assertEquals(
        realCandidate,
        ProjectToolSupport.resolveUniqueHintProject(
            List.of(realCandidate, otherCandidate),
            Candidate::basePath,
            List.of(missingUnderLink, missingNestedUnderLink),
            false
        )
    );
  }

  /**
   * Verifies formatting of additional open projects and file-not-found fallback guidance.
   */
  @Test
  void formatOtherOpenProjectsAndFileNotFoundMessage() {
    assertNull(ProjectToolSupport.formatOtherOpenProjectsList(List.of()));
    assertEquals(
        "App2 (C:/work/app2), Scratch",
        ProjectToolSupport.formatOtherOpenProjectsList(List.of(
            new ProjectToolSupport.OpenProjectSummary("App2", "C:/work/app2"),
            new ProjectToolSupport.OpenProjectSummary("Scratch", null)
        ))
    );

    String notFound = ProjectToolSupport.formatFileNotFoundMessage("Demo", " src/NewFile.java ");
    assertTrue(notFound.startsWith("File not found in project 'Demo': src/NewFile.java."));
    assertTrue(notFound.contains("ide_refresh_files"));
    assertTrue(notFound.contains("search_file"));
  }

  /**
   * Verifies duplicate-name ambiguity detection and automatic project inference from absolute hint paths.
   *
   * @param tempDir JUnit temporary directory
   */
  @Test
  void resolveProjectMatchFlagsAmbiguityAndHintPathsInferUniqueProject(@org.junit.jupiter.api.io.TempDir Path tempDir) {
    String rootA = tempDir.resolve("main/Bff").toString();
    String rootB = tempDir.resolve("feat/Bff").toString();
    String rootC = tempDir.resolve("other/Admin").toString();
    Candidate mainBff = new Candidate(rootA, "Bff");
    Candidate featBff = new Candidate(rootB, "Bff");
    Candidate admin = new Candidate(rootC, "Admin");
    List<Candidate> candidates = List.of(mainBff, featBff, admin);

    assertEquals(
        new ProjectToolSupport.ProjectMatchResult.Ambiguous<>(List.of(mainBff, featBff)),
        ProjectToolSupport.resolveProjectMatch(candidates, Candidate::basePath, Candidate::name, "bff", true)
    );
    assertEquals(
        new ProjectToolSupport.ProjectMatchResult.Matched<>(featBff),
        ProjectToolSupport.resolveProjectMatch(candidates, Candidate::basePath, Candidate::name, rootB, true)
    );
    assertEquals(
        new ProjectToolSupport.ProjectMatchResult.Matched<>(admin),
        ProjectToolSupport.resolveProjectMatch(candidates, Candidate::basePath, Candidate::name, "admin", true)
    );
    assertEquals(
        new ProjectToolSupport.ProjectMatchResult.NotFound<>(),
        ProjectToolSupport.resolveProjectMatch(candidates, Candidate::basePath, Candidate::name, "missing", true)
    );

    assertEquals(
        featBff,
        ProjectToolSupport.resolveUniqueHintProject(
            candidates,
            Candidate::basePath,
            List.of(tempDir.resolve("feat/Bff/src/App.java").toString(), tempDir.resolve("feat/Bff/pom.xml").toString()),
            true
        )
    );
    assertNull(ProjectToolSupport.resolveUniqueHintProject(
        candidates,
        Candidate::basePath,
        List.of(tempDir.resolve("main/Bff/A.java").toString(), tempDir.resolve("feat/Bff/B.java").toString()),
        true
    ));
    assertNull(ProjectToolSupport.resolveUniqueHintProject(
        candidates,
        Candidate::basePath,
        List.of("Bff"),
        true
    ));
    assertNull(ProjectToolSupport.resolveUniqueHintProject(
        candidates,
        Candidate::basePath,
        List.of(tempDir.resolve("feat/Bff/src/App.java").toString(), "relative/Other.java"),
        true
    ));
  }
}
