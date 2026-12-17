package org.xutil.aicli.service;

import com.intellij.notification.*;
import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.application.*;
import com.intellij.openapi.options.*;
import com.intellij.openapi.project.*;
import com.intellij.openapi.util.text.*;
import org.jetbrains.annotations.*;
import org.xutil.aicli.service.McpConfigRegistry.*;
import org.xutil.aicli.settings.*;

import java.util.concurrent.atomic.*;
import java.util.function.*;

/**
 * Centralized balloon notifications for initialization failures, MCP config registration issues,
 * missing CLI binary configuration, terminal launch errors, and inactive JetBrains MCP status.
 */
final class AiCliNotifications {

  private static final String NOTIFICATION_GROUP_ID = "AI CLI Assistant";
  private static final String PLUGIN_MANAGER_CONFIGURABLE_ID = "preferences.pluginManager";

  private AiCliNotifications() {
  }

  /**
   * Displays an error balloon reporting that the plugin's local MCP server failed to initialize.
   *
   * @param project target project
   * @param detail  human-readable failure cause
   */
  static void notifyInitFailure(@NotNull Project project, @NotNull String detail) {
    notify(
        project,
        "AI CLI Assistant failed to initialize",
        StringUtil.escapeXmlEntities(detail) + " See idea.log and restart the IDE to retry.",
        NotificationType.ERROR,
        null
    );
  }

  /**
   * Displays a warning or error balloon when registering an entry in an MCP config file fails.
   *
   * @param project  target project
   * @param registry config registry providing file and lock paths for the message
   * @param outcome  registration result; {@link RegisterOutcome#SUCCESS} is ignored
   */
  static void notifyRegisterOutcome(
      @NotNull Project project,
      @NotNull McpConfigRegistry registry,
      @NotNull RegisterOutcome outcome
  ) {
    if (outcome == RegisterOutcome.SUCCESS) {
      return;
    }
    String configPath = StringUtil.escapeXmlEntities(registry.mcpConfigFile().toAbsolutePath().toString());
    String lockPath = StringUtil.escapeXmlEntities(registry.mcpConfigLockFile().toAbsolutePath().toString());
    String title = outcome == RegisterOutcome.WRITE_FAILED
        ? "Could not write MCP config"
        : "Could not register MCP server";
    NotificationType type = outcome == RegisterOutcome.WRITE_FAILED
        ? NotificationType.ERROR
        : NotificationType.WARNING;
    String body = switch (outcome) {
      case SUCCESS -> "";
      case UNREADABLE_CONFIG -> configPath
          + " is unreadable or has an invalid <code>mcpServers</code> field. Fix or delete it, then restart the IDE (see idea.log).";
      case WRITE_FAILED -> "Failed to write " + configPath
          + ". Check file permissions and disk space (see idea.log).";
      case LOCK_TIMEOUT -> "Timed out after " + McpConfigRegistry.LOCK_TIMEOUT_MS + " ms waiting for lock "
          + lockPath + ". Close any busy IDE instance and restart the IDE to retry (see idea.log).";
      case LOCK_UNAVAILABLE -> "Could not lock " + lockPath
          + " (unsupported filesystem or insufficient permissions; see idea.log).";
    };
    notify(project, title, body, type, null);
  }

  /**
   * Displays an error balloon when opening the AI CLI terminal tab fails.
   *
   * @param project target project
   * @param error   exception thrown while opening the terminal
   */
  static void notifySpawnFailure(@NotNull Project project, @NotNull Throwable error) {
    String message = error.getMessage() != null ? error.getMessage() : "(no message)";
    notify(
        project,
        "Could not open AI CLI terminal",
        error.getClass().getSimpleName() + ": " + StringUtil.escapeXmlEntities(message)
            + " — see idea.log for the stack trace.",
        NotificationType.ERROR,
        null
    );
  }

  /**
   * Displays a warning balloon with a direct action to configure the executable path for {@code backend}.
   *
   * @param project target project
   * @param backend target AI CLI backend
   */
  static void notifyMissingExecutable(@NotNull Project project, @NotNull AiCliSettings.AiCliBackend backend) {
    String cliName = backend.executableName();
    notifyWithAction(
        project,
        cliName + " executable not found",
        "Set the path to the " + cliName + " CLI in Settings → Tools → AI CLI Assistant.",
        "Configure…",
        () -> ShowSettingsUtil.getInstance().showSettingsDialog(
            project, AiCliSettingsConfigurable.class
        )
    );
  }

  /**
   * Displays a warning balloon reporting that the explicitly configured executable path for
   * {@code backend} is invalid, with a direct action to fix or clear it in settings.
   *
   * @param project        target project
   * @param backend        target AI CLI backend
   * @param configuredPath invalid path configured by the user
   * @param reason         human-readable validation failure reason
   */
  static void notifyInvalidConfiguredExecutable(
      @NotNull Project project,
      @NotNull AiCliSettings.AiCliBackend backend,
      @NotNull String configuredPath,
      @NotNull String reason
  ) {
    String cliName = backend.executableName();
    notifyWithAction(
        project,
        "Configured " + cliName + " executable is invalid",
        "Configured path \"" + StringUtil.escapeXmlEntities(configuredPath) + "\" is invalid ("
            + StringUtil.escapeXmlEntities(reason)
            + "). Update it or clear the field to auto-detect in Settings → Tools → AI CLI Assistant.",
        "Configure…",
        () -> ShowSettingsUtil.getInstance().showSettingsDialog(
            project, AiCliSettingsConfigurable.class
        )
    );
  }

  /**
   * Checks whether JetBrains' built-in MCP server is stopped or unavailable and emits a one-time
   * warning balloon guarded by {@code warnedMcpInactive}.
   *
   * @param project           target project
   * @param warnedMcpInactive per-session guard ensuring the notification is shown at most once
   * @param backend           active AI CLI backend
   */
  static void warnIfJetBrainsMcpInactive(
      @NotNull Project project,
      @NotNull AtomicBoolean warnedMcpInactive,
      @NotNull AiCliSettings.AiCliBackend backend
  ) {
    warnIfJetBrainsMcpInactive(project, warnedMcpInactive, backend, null);
  }

  /**
   * Checks whether JetBrains' built-in MCP server is stopped or unavailable (using
   * {@code preInspectedStatus} when already captured) and emits a one-time warning balloon
   * guarded by {@code warnedMcpInactive}.
   *
   * @param project            target project
   * @param warnedMcpInactive  per-session guard ensuring the notification is shown at most once
   * @param backend            active AI CLI backend
   * @param preInspectedStatus previously inspected status, or {@code null} to inspect now
   */
  static void warnIfJetBrainsMcpInactive(
      @NotNull Project project,
      @NotNull AtomicBoolean warnedMcpInactive,
      @NotNull AiCliSettings.AiCliBackend backend,
      @Nullable JetBrainsMcpChecker.Status preInspectedStatus
  ) {
    if (warnedMcpInactive.get() || !canNotify(project)) {
      return;
    }
    String cliName = backend.executableName();
    JetBrainsMcpChecker.Status status = preInspectedStatus != null
        ? preInspectedStatus
        : JetBrainsMcpChecker.checkStatus();
    switch (status) {
      case SERVER_STOPPED -> {
        if (warnedMcpInactive.compareAndSet(false, true)) {
          boolean shown = notifyWithAction(
              project,
              "JetBrains MCP Server is not active",
              "AI CLI Assistant complements the IDE's built-in MCP server. Enable it so "
                  + cliName + " can also use JetBrains refactoring, VCS/Git, database, and debugger tools.",
              "Open MCP Server Settings…",
              () -> openJetBrainsMcpSettings(project)
          );
          if (!shown) {
            warnedMcpInactive.set(false);
          }
        }
      }
      case PLUGIN_UNAVAILABLE -> {
        if (warnedMcpInactive.compareAndSet(false, true)) {
          boolean shown = notifyWithAction(
              project,
              "JetBrains MCP Server plugin is unavailable",
              "The built-in JetBrains MCP Server plugin is disabled or unavailable. Without it, "
                  + cliName + " still has AI CLI Assistant's editor, selection, navigation, diagnostics, and Build/Run/Test tools, but not JetBrains refactoring, VCS/Git, database, or debugger tools.",
              "Open Plugins…",
              () -> AiCliSettingsConfigurable.openById(project, PLUGIN_MANAGER_CONFIGURABLE_ID)
          );
          if (!shown) {
            warnedMcpInactive.set(false);
          }
        }
      }
      case RUNNING, UNKNOWN -> {
      }
    }
  }

  private static void openJetBrainsMcpSettings(@NotNull Project project) {
    if (JetBrainsMcpChecker.checkStatus() == JetBrainsMcpChecker.Status.PLUGIN_UNAVAILABLE) {
      AiCliSettingsConfigurable.openById(project, PLUGIN_MANAGER_CONFIGURABLE_ID);
      return;
    }
    AiCliSettingsConfigurable.openById(project, JetBrainsMcpChecker.JETBRAINS_MCP_SETTINGS_ID);
  }

  private static boolean notifyWithAction(
      @NotNull Project project,
      String title,
      String body,
      String actionText,
      Runnable onAction
  ) {
    return notify(
        project,
        title,
        body,
        NotificationType.WARNING,
        n -> n.addAction(new NotificationAction(actionText) {
          @Override
          public void actionPerformed(@NotNull AnActionEvent e, @NotNull Notification notification) {
            notification.expire();
            if (!project.isDisposed()) {
              onAction.run();
            }
          }
        })
    );
  }

  private static boolean canNotify(@NotNull Project project) {
    Application app = ApplicationManager.getApplication();
    return app != null
        && !app.isDisposed()
        && !project.isDisposed()
        && NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP_ID) != null;
  }

  private static boolean notify(
      @NotNull Project project,
      String title,
      String body,
      NotificationType type,
      @Nullable Consumer<Notification> configure
  ) {
    Application app = ApplicationManager.getApplication();
    if (app == null || app.isDisposed() || project.isDisposed()) {
      return false;
    }
    NotificationGroup group = NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP_ID);
    if (group == null) {
      return false;
    }
    Notification notification = group.createNotification(title, body, type);
    if (configure != null) {
      configure.accept(notification);
    }
    notification.notify(project);
    return true;
  }
}
