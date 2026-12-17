package org.xutil.aicli.service.tools;

import com.intellij.openapi.application.*;
import com.intellij.openapi.editor.*;
import com.intellij.openapi.fileEditor.*;
import com.intellij.openapi.project.*;
import com.intellij.openapi.util.*;
import com.intellij.openapi.vfs.*;
import org.jetbrains.annotations.*;

import java.nio.file.*;
import java.util.*;

/**
 * IDE MCP tool implementations for refreshing VFS paths from disk and saving unsaved editor buffers.
 */
public final class WorkspaceActionTools {

  private WorkspaceActionTools() {
  }

  /**
   * Resolved filesystem targets and missing paths computed for a VFS refresh request.
   *
   * @param targets      existing files/directories (or existing parents of deleted targets) to refresh
   * @param missingPaths requested paths whose target and parent directory are both absent
   * @param errorMessage fatal validation message when no refresh can be performed, or {@code null}
   */
  public record RefreshPlan(
      @NotNull List<Path> targets,
      @NotNull List<String> missingPaths,
      @Nullable String errorMessage
  ) {
  }

  /**
   * Synchronizes the IDE VFS with disk for the specified paths (or the project root when empty).
   *
   * @param projectPath    optional open project path or name
   * @param requestedPaths relative or absolute paths to refresh
   * @param recursive      whether directory refreshes recurse into subdirectories
   * @return summary of refreshed and missing paths
   */
  public static @NotNull String refreshFiles(
      @Nullable String projectPath,
      @NotNull List<String> requestedPaths,
      boolean recursive
  ) {
    record ProjectInfo(@Nullable String name, @Nullable String basePath, @Nullable String error) {
    }
    ProjectInfo info = ProjectToolSupport.onProjectEdt(
        ModalityState.defaultModalityState(),
        IdeToolConstants.EDT_TIMEOUT_MS,
        projectPath,
        requestedPaths,
        project -> new ProjectInfo(project.getName(), project.getBasePath(), null),
        err -> new ProjectInfo(null, null, err)
    );
    if (info.error() != null) {
      return info.error();
    }

    RefreshPlan plan = resolveRefreshPaths(info.basePath(), requestedPaths);
    if (plan.errorMessage() != null) {
      return plan.errorMessage();
    }
    if (!plan.targets().isEmpty()) {
      ProjectToolSupport.refreshPathsBounded(plan.targets(), recursive, true, IdeToolConstants.EDT_TIMEOUT_MS);
    }

    return formatRefreshReport(Objects.requireNonNullElse(info.name(), ""), info.basePath(), recursive, plan);
  }

  /**
   * Formats the VFS refresh summary for {@code plan}, adding a fallback hint when
   * {@code missingPaths} is non-empty.
   *
   * @param projectName resolved project display name
   * @param basePath    project root directory path, or {@code null}
   * @param recursive   whether directory refreshes recursed into subdirectories
   * @param plan        computed refresh targets and missing paths
   * @return formatted refresh summary
   */
  static @NotNull String formatRefreshReport(
      @NotNull String projectName,
      @Nullable String basePath,
      boolean recursive,
      @NotNull RefreshPlan plan
  ) {
    StringBuilder sb = new StringBuilder();
    ProjectToolSupport.appendProjectHeader(sb, projectName, basePath);
    sb.append("recursive: ").append(recursive).append('\n');
    sb.append("refreshed_count: ").append(plan.targets().size()).append('\n');
    for (Path p : plan.targets()) {
      sb.append("- ").append(p).append('\n');
    }
    if (!plan.missingPaths().isEmpty()) {
      sb.append("missing_paths: ").append(plan.missingPaths().size()).append('\n');
      for (String missing : plan.missingPaths()) {
        sb.append("- ").append(missing).append('\n');
      }
      sb.append("hint: If missing_paths were deleted along with their parent directory, call ide_refresh_files without paths (or on an existing ancestor directory) to sync the deletion.\n");
    }
    return sb.toString().trim();
  }

  /**
   * Resolves {@code requestedPaths} against {@code basePath} into concrete VFS refresh targets,
   * substituting existing parent directories when a requested file was deleted on disk.
   *
   * @param basePath       project root path, or {@code null}
   * @param requestedPaths requested relative or absolute paths (empty refreshes {@code basePath})
   * @return computed {@link RefreshPlan}
   */
  public static @NotNull RefreshPlan resolveRefreshPaths(@Nullable String basePath, @NotNull List<String> requestedPaths) {
    if (requestedPaths.stream().allMatch(s -> s == null || s.isBlank())) {
      if (basePath == null || basePath.isBlank()) {
        return new RefreshPlan(List.of(), List.of(), "Project has no base path and no paths were provided.");
      }
      Path root;
      try {
        root = Path.of(basePath).normalize();
      } catch (InvalidPathException e) {
        return new RefreshPlan(List.of(), List.of(basePath), null);
      }
      if (!Files.exists(root)) {
        return new RefreshPlan(List.of(), List.of(root.toString()), null);
      }
      return new RefreshPlan(List.of(root), List.of(), null);
    }

    Set<Path> targets = new LinkedHashSet<>();
    List<String> missing = new ArrayList<>();

    for (String raw : requestedPaths) {
      if (raw == null || raw.isBlank()) {
        continue;
      }
      String trimmed = raw.trim();
      Path candidate = ProjectToolSupport.resolveCandidatePath(basePath, trimmed);
      if (candidate == null) {
        missing.add(trimmed);
        continue;
      }

      if (Files.exists(candidate)) {
        targets.add(candidate);
      } else {
        Path parent = candidate.getParent();
        if (parent != null && Files.exists(parent)) {
          targets.add(parent);
        } else {
          missing.add(candidate.toString());
        }
      }
    }
    return new RefreshPlan(List.copyOf(targets), List.copyOf(missing), null);
  }

  /**
   * Saves modified editor documents to disk and returns the saved file paths.
   *
   * <p>When {@code projectPath} is supplied or multiple projects are open in the same IDE, only
   * documents belonging to the resolved project (under its base directory or open in its editors)
   * are saved.
   *
   * @param projectPath optional open project path or name
   * @return summary of saved documents
   */
  public static @NotNull String saveAllDocuments(@Nullable String projectPath) {
    return ProjectToolSupport.onProjectEdt(ModalityState.defaultModalityState(), IdeToolConstants.SAVE_EDT_TIMEOUT_MS, projectPath, project ->
        WriteIntentReadAction.compute((Computable<String>) () -> {
          FileDocumentManager fdm = FileDocumentManager.getInstance();
          Document[] unsavedDocs = fdm.getUnsavedDocuments();
          boolean scopeToProject = (projectPath != null && !projectPath.isBlank())
              || ProjectToolSupport.countOpenProjects() > 1;

          if (unsavedDocs.length == 0) {
            return scopeToProject
                ? "All documents in project '" + project.getName() + "' are already saved."
                : "All documents are already saved.";
          }

          FileEditorManager fem = FileEditorManager.getInstance(project);
          Set<Document> embeddedProjectDocs = scopeToProject
              ? collectEmbeddedProjectDocuments(fem)
              : Set.of();
          List<Document> toSave = new ArrayList<>();
          for (Document doc : unsavedDocs) {
            if (!scopeToProject || isDocumentInProject(project, fem, fdm, doc, embeddedProjectDocs)) {
              toSave.add(doc);
            }
          }

          if (toSave.isEmpty()) {
            return "All documents in project '" + project.getName() + "' are already saved.";
          }

          if (scopeToProject) {
            Set<Document> targetDocs = Collections.newSetFromMap(new IdentityHashMap<>());
            targetDocs.addAll(toSave);
            fdm.saveDocuments(targetDocs::contains);
          } else {
            fdm.saveAllDocuments();
          }

          Set<String> savedPaths = new LinkedHashSet<>();
          Set<String> stillUnsavedPaths = new LinkedHashSet<>();
          int unnamedSavedCount = 0;
          int unnamedUnsavedCount = 0;
          for (Document doc : toSave) {
            VirtualFile vf = fdm.getFile(doc);
            if (fdm.isDocumentUnsaved(doc)) {
              if (vf != null) {
                stillUnsavedPaths.add(vf.getPath());
              } else {
                unnamedUnsavedCount++;
                stillUnsavedPaths.add(unnamedUnsavedCount == 1
                    ? "(unsaved buffer)"
                    : "(unsaved buffer #" + unnamedUnsavedCount + ")");
              }
            } else if (vf != null) {
              savedPaths.add(vf.getPath());
            } else {
              unnamedSavedCount++;
              savedPaths.add(unnamedSavedCount == 1
                  ? "(unsaved buffer)"
                  : "(unsaved buffer #" + unnamedSavedCount + ")");
            }
          }

          StringBuilder sb = new StringBuilder();
          sb.append("Saved ").append(savedPaths.size()).append(" document(s):\n");
          for (String path : savedPaths) {
            sb.append("- ").append(path).append('\n');
          }
          if (!stillUnsavedPaths.isEmpty()) {
            sb.append("unsaved_remaining: ").append(stillUnsavedPaths.size()).append('\n');
            for (String path : stillUnsavedPaths) {
              sb.append("- ").append(path).append('\n');
            }
          }
          return sb.toString().trim();
        })
    );
  }

  private static Set<Document> collectEmbeddedProjectDocuments(@NotNull FileEditorManager fem) {
    Set<Document> docs = Collections.newSetFromMap(new IdentityHashMap<>());
    for (FileEditor fe : fem.getAllEditors()) {
      for (Editor embedded : EditorContextTools.collectTextEditors(fe)) {
        docs.add(embedded.getDocument());
      }
    }
    return docs;
  }

  private static boolean isDocumentInProject(
      @NotNull Project project,
      @NotNull FileEditorManager fem,
      @NotNull FileDocumentManager fdm,
      @NotNull Document doc,
      @NotNull Set<Document> embeddedProjectDocs
  ) {
    VirtualFile vf = fdm.getFile(doc);
    if (vf != null && (fem.isFileOpen(vf)
        || (vf.isInLocalFileSystem() && isPathInProject(project.getBasePath(), vf.getPath(), !SystemInfo.isFileSystemCaseSensitive)))) {
      return true;
    }
    return embeddedProjectDocs.contains(doc);
  }

  /**
   * Checks whether {@code filePath} belongs to the project rooted at {@code basePath}.
   *
   * @param basePath        project root path, or {@code null}
   * @param filePath        candidate file path, or {@code null}
   * @param caseInsensitive whether filesystem path comparisons ignore case
   * @return {@code true} if {@code filePath} resides within {@code basePath}
   */
  static boolean isPathInProject(@Nullable String basePath, @Nullable String filePath, boolean caseInsensitive) {
    return ProjectToolSupport.isPathWithinBase(basePath, filePath, caseInsensitive);
  }
}
