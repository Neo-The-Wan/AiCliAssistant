package org.xutil.aicli.action;

import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.project.*;
import org.jetbrains.annotations.*;
import org.xutil.aicli.service.*;
import org.xutil.aicli.settings.*;
import org.xutil.aicli.settings.AiCliSettings.*;

/**
 * Toolbar and Keymap action that opens or focuses the default AI CLI terminal session for the
 * active project.
 */
public class StartSessionAction extends DumbAwareAction {

  /**
   * Action identifier registered in {@code plugin.xml} and referenced by Keymap settings.
   */
  public static final String ACTION_ID = "org.xutil.aicli.StartSessionAction";

  /**
   * Creates the action with its default toolbar title and description.
   */
  public StartSessionAction() {
    super(
        "Open AI CLI",
        "Open the default AI CLI in an IDE-embedded terminal",
        null
    );
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public @NotNull ActionUpdateThread getActionUpdateThread() {
    return ActionUpdateThread.BGT;
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public void update(@NotNull AnActionEvent e) {
    Project project = e.getProject();
    Presentation presentation = e.getPresentation();
    presentation.setEnabledAndVisible(project != null && !project.isDisposed());
    AiCliBackend backend = AiCliSettings.defaultCliBackend();
    presentation.setText("Open AI CLI (" + backend.executableName() + ")");
    presentation.setDescription("Open " + backend.displayName() + " in an IDE-embedded terminal");
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public void actionPerformed(@NotNull AnActionEvent e) {
    Project project = e.getProject();
    if (project == null || project.isDisposed()) return;

    AiCliAssistantService service = AiCliAssistantService.getInstance();
    if (service != null) {
      service.triggerNewTerminalSession(project);
    }
  }
}
