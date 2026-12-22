package org.xutil.aicli.service.tools;

import com.intellij.build.*;
import com.intellij.execution.ui.*;
import com.intellij.notification.*;
import com.intellij.openapi.application.*;
import com.intellij.openapi.diagnostic.*;
import com.intellij.openapi.progress.*;
import com.intellij.openapi.project.*;
import com.intellij.openapi.wm.*;
import com.intellij.openapi.wm.ex.*;
import com.intellij.ui.content.*;
import org.jetbrains.annotations.*;

import javax.swing.*;
import java.time.*;
import java.time.format.*;
import java.util.*;

/**
 * IDE MCP tool implementations for reading Build/Sync output, Run/Debug/Test output, and live
 * IDE indexing, background task, and notification status.
 */
public final class IdeStatusAndOutputTools {

  private static final Logger LOG = Logger.getInstance(IdeStatusAndOutputTools.class);
  private static final DateTimeFormatter NOTIFICATION_TIME_FORMAT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

  private IdeStatusAndOutputTools() {
  }

  /**
   * Snapshot of an active IDE background progress indicator.
   *
   * @param title    task title
   * @param text     primary progress status text
   * @param text2    secondary progress detail text
   * @param fraction determinate completion fraction in {@code [0.0, 1.0]}, or {@code null} if indeterminate
   */
  public record BackgroundTaskSummary(
      @NotNull String title,
      @NotNull String text,
      @NotNull String text2,
      @Nullable Double fraction
  ) {
  }

  /**
   * Normalized summary of an IDE notification entry.
   *
   * @param timestamp formatted local timestamp
   * @param type      notification severity/type name
   * @param groupId   notification group identifier
   * @param title     notification title
   * @param subtitle  notification subtitle
   * @param content   plain-text notification body
   * @param expired   whether the notification has expired
   */
  public record NotificationSummary(
      @NotNull String timestamp,
      @NotNull String type,
      @NotNull String groupId,
      @NotNull String title,
      @NotNull String subtitle,
      @NotNull String content,
      boolean expired
  ) {
  }

  /**
   * Reads the selected or most recent Build/Sync tab output from the Build tool window.
   *
   * @param projectPath  optional open project path or name
   * @param tabName      optional exact or partial tab name filter
   * @param maxLines     maximum lines per section (head of tree, trailing lines of console)
   * @param failuresOnly whether to filter the build tree to failure/error branches
   * @return formatted build output or status message
   */
  public static @NotNull String readLastBuildOutput(
      @Nullable String projectPath,
      @Nullable String tabName,
      int maxLines,
      boolean failuresOnly
  ) {
    return readLastBuildOutput(projectPath, tabName, maxLines, failuresOnly, null);
  }

  /**
   * Reads the selected or most recent Build/Sync tab output from the Build tool window,
   * optionally filtering console lines by {@code consoleFilter}.
   *
   * @param projectPath   optional open project path or name
   * @param tabName       optional exact or partial tab name filter
   * @param maxLines      maximum lines per section (head of tree, trailing/filtered lines of console)
   * @param failuresOnly  whether to filter the build tree to failure/error branches
   * @param consoleFilter optional regex or substring filter for console lines
   * @return formatted build output or status message
   */
  public static @NotNull String readLastBuildOutput(
      @Nullable String projectPath,
      @Nullable String tabName,
      int maxLines,
      boolean failuresOnly,
      @Nullable String consoleFilter
  ) {
    return readLastBuildOutput(projectPath, tabName, maxLines, failuresOnly, consoleFilter, 0);
  }

  /**
   * Reads the selected or most recent Build/Sync tab output from the Build tool window,
   * optionally filtering console lines by {@code consoleFilter} with surrounding context lines.
   *
   * @param projectPath   optional open project path or name
   * @param tabName       optional exact or partial tab name filter
   * @param maxLines      maximum lines per section (head of tree, trailing/filtered lines of console)
   * @param failuresOnly  whether to filter the build tree to failure/error branches
   * @param consoleFilter optional regex or substring filter for console lines
   * @param contextLines  surrounding context lines around each {@code consoleFilter} match
   * @return formatted build output or status message
   */
  public static @NotNull String readLastBuildOutput(
      @Nullable String projectPath,
      @Nullable String tabName,
      int maxLines,
      boolean failuresOnly,
      @Nullable String consoleFilter,
      int contextLines
  ) {
    String validationError = validateContextLines(consoleFilter, contextLines);
    if (validationError != null) {
      return validationError;
    }
    return ProjectToolSupport.onProjectEdt(ModalityState.any(), IdeToolConstants.EDT_TIMEOUT_MS, projectPath, project ->
        ProjectToolSupport.read(() -> {
          ToolWindow toolWindow = ToolWindowManager.getInstance(project).getToolWindow(BuildContentManager.TOOL_WINDOW_ID);
          if (toolWindow == null) {
            return formatNoBuildOutputMessage();
          }
          ContentManager contentManager = toolWindow.getContentManagerIfCreated();
          if (contentManager == null) {
            return formatNoBuildOutputMessage();
          }
          List<Content> contents = List.of(contentManager.getContents());
          if (contents.isEmpty()) {
            return formatNoBuildOutputMessage();
          }

          Content selected = ToolWindowOutputExtractor.selectTab(
              contents, contentManager.getSelectedContent(), tabName, c -> Objects.toString(c.getDisplayName(), "(unnamed)")
          );
          if (selected == null) {
            String available = String.join(", ", contents.stream()
                .map(c -> Objects.toString(c.getDisplayName(), "(unnamed)"))
                .toList());
            String displayQuery = tabName != null ? tabName.trim() : "";
            return "No build tab matching '" + displayQuery + "'. Available tabs: " + available;
          }

          StringBuilder sb = new StringBuilder();
          ProjectToolSupport.appendProjectHeader(sb, project);
          ToolWindowOutputExtractor.appendTabHeader(
              sb,
              selected.getDisplayName(),
              null,
              contents.stream().map(c -> Objects.toString(c.getDisplayName(), "(unnamed)")).toList()
          );
          if (failuresOnly) {
            sb.append("tree_filter: failures_only\n");
          }
          ToolWindowOutputExtractor.appendBuildContent(sb, selected.getComponent(), maxLines, failuresOnly, consoleFilter, contextLines);
          return sb.toString();
        })
    );
  }

  /**
   * Reads the selected or most recent Run/Debug/Test tab output from {@link RunContentManager} or
   * Rider's {@code Unit Tests} tool window.
   *
   * @param projectPath  optional open project path or name
   * @param tabName      optional exact or partial tab name filter
   * @param maxLines     maximum lines per section (head of tree, trailing lines of console)
   * @param failuresOnly whether to filter the test/run tree to failure branches
   * @return formatted run output or status message
   */
  public static @NotNull String readLastRunOutput(
      @Nullable String projectPath,
      @Nullable String tabName,
      int maxLines,
      boolean failuresOnly
  ) {
    return readLastRunOutput(projectPath, tabName, maxLines, failuresOnly, null);
  }

  /**
   * Reads the selected or most recent Run/Debug/Test tab output from {@link RunContentManager} or
   * Rider's {@code Unit Tests} tool window, optionally filtering console lines by {@code consoleFilter}.
   *
   * @param projectPath   optional open project path or name
   * @param tabName       optional exact or partial tab name filter
   * @param maxLines      maximum lines per section (head of tree, trailing/filtered lines of console)
   * @param failuresOnly  whether to filter the test/run tree to failure branches
   * @param consoleFilter optional regex or substring filter for console lines
   * @return formatted run output or status message
   */
  public static @NotNull String readLastRunOutput(
      @Nullable String projectPath,
      @Nullable String tabName,
      int maxLines,
      boolean failuresOnly,
      @Nullable String consoleFilter
  ) {
    return readLastRunOutput(projectPath, tabName, maxLines, failuresOnly, consoleFilter, 0);
  }

  /**
   * Reads the selected or most recent Run/Debug/Test tab output from {@link RunContentManager} or
   * Rider's {@code Unit Tests} tool window, optionally filtering console lines by {@code consoleFilter}
   * with surrounding context lines.
   *
   * @param projectPath   optional open project path or name
   * @param tabName       optional exact or partial tab name filter
   * @param maxLines      maximum lines per section (head of tree, trailing/filtered lines of console)
   * @param failuresOnly  whether to filter the test/run tree to failure branches
   * @param consoleFilter optional regex or substring filter for console lines
   * @param contextLines  surrounding context lines around each {@code consoleFilter} match
   * @return formatted run output or status message
   */
  public static @NotNull String readLastRunOutput(
      @Nullable String projectPath,
      @Nullable String tabName,
      int maxLines,
      boolean failuresOnly,
      @Nullable String consoleFilter,
      int contextLines
  ) {
    String validationError = validateContextLines(consoleFilter, contextLines);
    if (validationError != null) {
      return validationError;
    }
    return ProjectToolSupport.onProjectEdt(ModalityState.any(), IdeToolConstants.EDT_TIMEOUT_MS, projectPath, project ->
        ProjectToolSupport.read(() -> {
          RunContentManager rcm = RunContentManager.getInstanceIfCreated(project);
          List<RunContentDescriptor> descriptors = rcm != null ? rcm.getAllDescriptors() : List.of();

          ToolWindowManager twm = ToolWindowManager.getInstance(project);
          ToolWindow unitTestsWindow = twm.getToolWindow(IdeToolConstants.UNIT_TESTS_TOOL_WINDOW_ID);
          ContentManager unitTestManager = unitTestsWindow != null ? unitTestsWindow.getContentManagerIfCreated() : null;
          List<Content> unitTestContents = unitTestManager != null ? List.of(unitTestManager.getContents()) : List.of();

          if (descriptors.isEmpty() && unitTestContents.isEmpty()) {
            return formatNoRunOutputMessage();
          }

          Set<String> uniqueTabNames = new LinkedHashSet<>(descriptors.size() + unitTestContents.size());
          for (RunContentDescriptor d : descriptors) {
            uniqueTabNames.add(Objects.toString(d.getDisplayName(), "(unnamed)"));
          }
          for (Content c : unitTestContents) {
            uniqueTabNames.add(Objects.toString(c.getDisplayName(), "(unnamed)"));
          }
          List<String> allTabNames = List.copyOf(uniqueTabNames);

          ToolWindow runWindow = twm.getToolWindow(ToolWindowId.RUN);
          ToolWindow debugWindow = twm.getToolWindow(ToolWindowId.DEBUG);
          boolean hasTabQuery = tabName != null && !tabName.isBlank();
          boolean unitTestsActive = isToolWindowActive(unitTestsWindow);
          boolean unitTestsVisible = isToolWindowVisible(unitTestsWindow);
          boolean runOrDebugActive = isToolWindowActive(runWindow) || isToolWindowActive(debugWindow);
          boolean runOrDebugVisible = isToolWindowVisible(runWindow) || isToolWindowVisible(debugWindow);
          boolean preferUnitTests = shouldPreferUnitTestsWindow(
              hasTabQuery,
              !descriptors.isEmpty(),
              !unitTestContents.isEmpty(),
              unitTestsActive,
              unitTestsVisible,
              runOrDebugActive,
              runOrDebugVisible
          );

          boolean preferUnitTestsForQuery = shouldPreferUnitTestsForPartial(
              hasTabQuery, unitTestsActive, unitTestsVisible, runOrDebugActive, runOrDebugVisible
          );
          if (hasTabQuery) {
            if (preferUnitTestsForQuery) {
              String exactUnit = tryFormatUnitTestTab(
                  project, unitTestContents, unitTestManager, tabName, allTabNames, maxLines, failuresOnly, consoleFilter, contextLines, true
              );
              if (exactUnit != null) {
                return exactUnit;
              }
              String exactRun = tryFormatDescriptorRunTab(
                  project, descriptors, rcm, tabName, allTabNames, maxLines, failuresOnly, consoleFilter, contextLines, true
              );
              if (exactRun != null) {
                return exactRun;
              }
            } else {
              String exactRun = tryFormatDescriptorRunTab(
                  project, descriptors, rcm, tabName, allTabNames, maxLines, failuresOnly, consoleFilter, contextLines, true
              );
              if (exactRun != null) {
                return exactRun;
              }
              String exactUnit = tryFormatUnitTestTab(
                  project, unitTestContents, unitTestManager, tabName, allTabNames, maxLines, failuresOnly, consoleFilter, contextLines, true
              );
              if (exactUnit != null) {
                return exactUnit;
              }
            }
          }

          boolean preferUnitTestsForPartial = preferUnitTests || preferUnitTestsForQuery;
          if (preferUnitTestsForPartial) {
            String unitOutput = tryFormatUnitTestTab(
                project, unitTestContents, unitTestManager, tabName, allTabNames, maxLines, failuresOnly, consoleFilter, contextLines, false
            );
            if (unitOutput != null) {
              return unitOutput;
            }
          }

          String runOutput = tryFormatDescriptorRunTab(
              project, descriptors, rcm, tabName, allTabNames, maxLines, failuresOnly, consoleFilter, contextLines, false
          );
          if (runOutput != null) {
            return runOutput;
          }

          if (!preferUnitTestsForPartial) {
            String unitOutput = tryFormatUnitTestTab(
                project, unitTestContents, unitTestManager, tabName, allTabNames, maxLines, failuresOnly, consoleFilter, contextLines, false
            );
            if (unitOutput != null) {
              return unitOutput;
            }
          }

          String displayQuery = tabName != null ? tabName.trim() : "";
          return "No run tab matching '" + displayQuery + "'. Available tabs: " + String.join(", ", allTabNames);
        })
    );
  }

  /**
   * Determines whether {@code readLastRunOutput} should prioritize Rider's {@code Unit Tests} tool
   * window over {@code RunContentManager} descriptors based on availability, focus, and visibility.
   *
   * @param hasTabQuery       whether the caller specified a {@code tab_name} filter
   * @param hasRunDescriptors whether any Run/Debug/Test descriptors exist
   * @param hasUnitTests      whether any Rider Unit Tests tabs exist
   * @param unitTestsActive   whether the Unit Tests tool window currently has focus
   * @param unitTestsVisible  whether the Unit Tests tool window is visible
   * @param runOrDebugActive  whether Run or Debug currently has focus
   * @param runOrDebugVisible whether Run or Debug is visible
   * @return {@code true} to inspect Unit Tests first
   */
  static boolean shouldPreferUnitTestsWindow(
      boolean hasTabQuery,
      boolean hasRunDescriptors,
      boolean hasUnitTests,
      boolean unitTestsActive,
      boolean unitTestsVisible,
      boolean runOrDebugActive,
      boolean runOrDebugVisible
  ) {
    if (!hasUnitTests) {
      return false;
    }
    if (!hasRunDescriptors) {
      return true;
    }
    if (hasTabQuery) {
      return false;
    }
    return unitTestsActive || (!runOrDebugActive && unitTestsVisible && !runOrDebugVisible);
  }

  /**
   * Determines whether a named {@code tab_name} query should search Rider's {@code Unit Tests}
   * tool window before {@code RunContentManager} descriptors.
   *
   * @param hasTabQuery       whether the caller specified a {@code tab_name} filter
   * @param unitTestsActive   whether the Unit Tests tool window currently has focus
   * @param unitTestsVisible  whether the Unit Tests tool window is visible
   * @param runOrDebugActive  whether Run or Debug currently has focus
   * @param runOrDebugVisible whether Run or Debug is visible
   * @return {@code true} to check Unit Tests first for named tab matches
   */
  static boolean shouldPreferUnitTestsForPartial(
      boolean hasTabQuery,
      boolean unitTestsActive,
      boolean unitTestsVisible,
      boolean runOrDebugActive,
      boolean runOrDebugVisible
  ) {
    return hasTabQuery && (unitTestsActive || (!runOrDebugActive && unitTestsVisible && !runOrDebugVisible));
  }

  private static boolean isToolWindowActive(@Nullable ToolWindow window) {
    return window != null && window.isActive();
  }

  private static boolean isToolWindowVisible(@Nullable ToolWindow window) {
    return window != null && window.isVisible();
  }

  private static @Nullable String tryFormatDescriptorRunTab(
      Project project,
      List<RunContentDescriptor> descriptors,
      @Nullable RunContentManager rcm,
      @Nullable String tabName,
      List<String> allTabNames,
      int maxLines,
      boolean failuresOnly,
      @Nullable String consoleFilter,
      int contextLines,
      boolean exactOnly
  ) {
    if (descriptors.isEmpty() || rcm == null) {
      return null;
    }
    RunContentDescriptor selected = exactOnly
        ? ToolWindowOutputExtractor.selectExactTab(descriptors, tabName, d -> Objects.toString(d.getDisplayName(), "(unnamed)"))
        : ToolWindowOutputExtractor.selectTab(descriptors, rcm.getSelectedContent(), tabName, d -> Objects.toString(d.getDisplayName(), "(unnamed)"));
    if (selected == null) {
      return null;
    }
    ExecutionConsole console = selected.getExecutionConsole();
    return formatRunTabOutput(
        project,
        selected.getDisplayName(),
        ToolWindowOutputExtractor.describeProcessStatus(selected.getProcessHandler()),
        allTabNames,
        selected.getComponent(),
        console != null ? console.getComponent() : null,
        maxLines,
        failuresOnly,
        consoleFilter,
        contextLines
    );
  }

  private static @Nullable String tryFormatUnitTestTab(
      Project project,
      List<Content> unitTestContents,
      @Nullable ContentManager unitTestManager,
      @Nullable String tabName,
      List<String> allTabNames,
      int maxLines,
      boolean failuresOnly,
      @Nullable String consoleFilter,
      int contextLines,
      boolean exactOnly
  ) {
    if (unitTestContents.isEmpty() || unitTestManager == null) {
      return null;
    }
    Content selectedUnitTest = exactOnly
        ? ToolWindowOutputExtractor.selectExactTab(unitTestContents, tabName, c -> Objects.toString(c.getDisplayName(), "(unnamed)"))
        : ToolWindowOutputExtractor.selectTab(unitTestContents, unitTestManager.getSelectedContent(), tabName, c -> Objects.toString(c.getDisplayName(), "(unnamed)"));
    if (selectedUnitTest == null) {
      return null;
    }
    return formatRunTabOutput(
        project,
        selectedUnitTest.getDisplayName(),
        null,
        allTabNames,
        selectedUnitTest.getComponent(),
        null,
        maxLines,
        failuresOnly,
        consoleFilter,
        contextLines
    );
  }

  private static String formatRunTabOutput(
      Project project,
      @Nullable String tabDisplayName,
      @Nullable String status,
      List<String> allTabNames,
      @Nullable JComponent descriptorRoot,
      @Nullable JComponent consoleRoot,
      int maxLines,
      boolean failuresOnly,
      @Nullable String consoleFilter,
      int contextLines
  ) {
    StringBuilder sb = new StringBuilder();
    ProjectToolSupport.appendProjectHeader(sb, project);
    ToolWindowOutputExtractor.appendTabHeader(sb, tabDisplayName, status, allTabNames);
    if (failuresOnly) {
      sb.append("tree_filter: failures_only\n");
    }
    ToolWindowOutputExtractor.appendRunContent(sb, descriptorRoot, consoleRoot, maxLines, failuresOnly, consoleFilter, contextLines);
    return sb.toString();
  }

  /**
   * Reports indexing ({@code dumb_mode}), active background tasks, and up to
   * {@code maxNotifications} recent IDE notifications for the resolved project.
   *
   * @param projectPath      optional open project path or name
   * @param maxNotifications maximum number of recent notifications to include
   * @return formatted IDE status report
   */
  public static @NotNull String readIdeStatus(@Nullable String projectPath, int maxNotifications) {
    return ProjectToolSupport.onProjectEdt(ModalityState.any(), IdeToolConstants.EDT_TIMEOUT_MS, projectPath, project ->
        ProjectToolSupport.read(() -> {
          boolean dumbMode = DumbService.isDumb(project);
          List<BackgroundTaskSummary> tasks = collectBackgroundTasks(project);
          List<NotificationSummary> notifications = collectRecentNotifications(project, maxNotifications);

          StringBuilder sb = new StringBuilder();
          ProjectToolSupport.appendProjectHeader(sb, project);
          formatIdeStatusSections(sb, dumbMode, tasks, notifications);
          return sb.toString();
        })
    );
  }

  /**
   * Validates {@code context_lines} bounds and its {@code console_filter} dependency when positive.
   *
   * @param consoleFilter optional regex or substring filter for console lines
   * @param contextLines  surrounding context lines requested
   * @return error message starting with {@code "Invalid parameter "}, or {@code null} when valid
   */
  static @Nullable String validateContextLines(@Nullable String consoleFilter, int contextLines) {
    if (contextLines < 0) {
      return "Invalid parameter 'context_lines': must be >= 0.";
    }
    if (contextLines > 0 && (consoleFilter == null || consoleFilter.isBlank())) {
      return "Invalid parameter 'context_lines': requires a non-blank 'console_filter'.";
    }
    return null;
  }

  private static List<BackgroundTaskSummary> collectBackgroundTasks(Project project) {
    List<BackgroundTaskSummary> tasks = new ArrayList<>();
    try {
      StatusBar statusBar = WindowManager.getInstance().getStatusBar(project);
      if (statusBar instanceof StatusBarEx sbEx) {
        for (kotlin.Pair<TaskInfo, ProgressModel> pair : sbEx.getBackgroundProcessModels()) {
          TaskInfo info = pair.getFirst();
          ProgressModel model = pair.getSecond();
          String rawTitle = info != null ? info.getTitle() : null;
          if (rawTitle == null || rawTitle.isBlank()) {
            rawTitle = model != null ? model.getTitle() : null;
          }
          String title = (rawTitle != null && !rawTitle.isBlank()) ? rawTitle : "(untitled task)";
          String detail = model != null ? Objects.toString(model.getText(), "") : "";
          String subDetail = model != null ? Objects.toString(model.getDetails(), "") : "";
          Double fraction = null;
          if (model != null && !model.isIndeterminate()) {
            double rawFraction = model.getFraction();
            if (Double.isFinite(rawFraction)) {
              fraction = rawFraction;
            }
          }
          tasks.add(new BackgroundTaskSummary(
              TextSliceSupport.stripHtml(title),
              TextSliceSupport.stripHtml(detail),
              TextSliceSupport.stripHtml(subDetail),
              fraction
          ));
        }
      }
    } catch (Exception e) {
      if (e instanceof ControlFlowException) {
        throw e;
      }
      LOG.debug("Failed to inspect background tasks", e);
    }
    return tasks;
  }

  private static List<NotificationSummary> collectRecentNotifications(Project project, int maxNotifications) {
    List<NotificationSummary> notifications = new ArrayList<>();
    int limit = maxNotifications <= 0 ? IdeToolConstants.DEFAULT_NOTIFICATIONS_MAX_ITEMS : maxNotifications;
    try {
      List<Notification> raw = ActionCenter.getNotifications(project);
      List<Notification> sorted = new ArrayList<>(raw);
      sorted.sort(Comparator.comparingLong(Notification::getTimestamp).reversed());
      for (int i = 0; i < Math.min(sorted.size(), limit); i++) {
        Notification n = sorted.get(i);
        notifications.add(new NotificationSummary(
            NOTIFICATION_TIME_FORMAT.format(Instant.ofEpochMilli(n.getTimestamp())),
            n.getType().name(),
            Objects.toString(n.getGroupId(), ""),
            TextSliceSupport.stripHtml(n.getTitle()),
            TextSliceSupport.stripHtml(n.getSubtitle()),
            TextSliceSupport.stripHtml(n.getContent()),
            n.isExpired()
        ));
      }
    } catch (Exception e) {
      if (e instanceof ControlFlowException) {
        throw e;
      }
      LOG.debug("Failed to inspect ActionCenter notifications", e);
    }
    return notifications;
  }

  /**
   * Appends the indexing status, background tasks section, and recent notifications section to {@code sb}.
   *
   * @param sb            target output buffer
   * @param dumbMode      whether the project is currently in dumb/indexing mode
   * @param tasks         active background tasks
   * @param notifications recent IDE notifications
   */
  public static void formatIdeStatusSections(
      @NotNull StringBuilder sb,
      boolean dumbMode,
      @NotNull List<BackgroundTaskSummary> tasks,
      @NotNull List<NotificationSummary> notifications
  ) {
    sb.append("dumb_mode: ").append(dumbMode).append('\n');
    sb.append("indexing: ").append(dumbMode).append('\n');
    if (dumbMode) {
      sb.append("indexing_note: IDE is currently indexing; inspections and symbol resolution may be incomplete.\n");
    }

    sb.append("background_tasks: ").append(tasks.size()).append('\n');
    if (tasks.isEmpty()) {
      sb.append("--- background tasks ---\n(none)\n");
    } else {
      sb.append("--- background tasks ---\n");
      for (BackgroundTaskSummary task : tasks) {
        sb.append("- ").append(task.title());
        if (task.fraction() != null) {
          int pct = (int) Math.round(Math.clamp(task.fraction(), 0.0, 1.0) * 100);
          sb.append(" [").append(pct).append("%]");
        }
        if (!task.text().isBlank()) {
          sb.append(" | ").append(task.text());
        }
        if (!task.text2().isBlank()) {
          sb.append(" (").append(task.text2()).append(')');
        }
        sb.append('\n');
      }
    }

    sb.append("recent_notifications: ").append(notifications.size()).append('\n');
    sb.append("--- notifications ---");
    if (notifications.isEmpty()) {
      sb.append("\n(none)");
      return;
    }
    for (NotificationSummary n : notifications) {
      sb.append("\n- [").append(n.timestamp()).append("] [").append(n.type()).append(']');
      if (!n.groupId().isBlank()) {
        sb.append(" (").append(n.groupId()).append(')');
      }
      if (!n.title().isBlank()) {
        sb.append(' ').append(n.title());
      }
      if (!n.subtitle().isBlank()) {
        sb.append(" - ").append(n.subtitle());
      }
      if (!n.content().isBlank()) {
        sb.append(": ").append(TextSliceSupport.truncateChars(n.content(), IdeToolConstants.MAX_NOTIFICATION_CONTENT_CHARS, false));
      }
      if (n.expired()) {
        sb.append(" [expired]");
      }
    }
  }

  /**
   * Formats the empty-state message when no Build/Sync tabs are available, cross-referencing
   * {@code ide_get_last_run_output} and {@code ide_get_terminal_output}.
   *
   * @return formatted informational message
   */
  static @NotNull String formatNoBuildOutputMessage() {
    return "No build or sync output available in the IDE.\n"
        + "hint: Check ide_get_last_run_output or ide_get_terminal_output if the build ran in a run/test config or terminal tab.";
  }

  /**
   * Formats the empty-state message when no Run/Debug/Test or Unit Tests tabs are available,
   * cross-referencing {@code ide_get_last_build_output} and {@code ide_get_terminal_output}.
   *
   * @return formatted informational message
   */
  static @NotNull String formatNoRunOutputMessage() {
    return "No run or test output available in the IDE.\n"
        + "hint: Check ide_get_last_build_output or ide_get_terminal_output if execution failed during compile/sync or ran in a terminal tab.";
  }
}
