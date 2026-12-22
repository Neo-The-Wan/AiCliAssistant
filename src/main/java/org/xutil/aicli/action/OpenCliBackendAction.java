package org.xutil.aicli.action;

import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.project.*;
import org.jetbrains.annotations.*;
import org.xutil.aicli.service.*;
import org.xutil.aicli.settings.AiCliSettings.*;

/**
 * Direct Keymap, Find Action, and toolbar-dropdown actions for opening or focusing a specific
 * AI CLI terminal session ({@code agy} or {@code copilot}) regardless of the global default setting.
 */
public abstract class OpenCliBackendAction extends DumbAwareAction {

  /**
   * Action identifier for opening Antigravity CLI ({@code agy}).
   */
  public static final String ANTIGRAVITY_ACTION_ID = "org.xutil.aicli.OpenAntigravityAction";

  /**
   * Action identifier for opening Copilot CLI ({@code copilot}).
   */
  public static final String COPILOT_ACTION_ID = "org.xutil.aicli.OpenCopilotAction";

  private final AiCliBackend backend;

  /**
   * Creates an action targeting {@code backend}.
   *
   * @param backend target AI CLI backend
   */
  protected OpenCliBackendAction(@NotNull AiCliBackend backend) {
    super(
        "Open AI CLI (" + backend.executableName() + ")",
        "Open " + backend.displayName() + " in an IDE-embedded terminal",
        null
    );
    this.backend = backend;
  }

  /**
   * Returns the AI CLI backend targeted by this action.
   *
   * @return target {@link AiCliBackend}
   */
  @NotNull AiCliBackend backend() {
    return backend;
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
    e.getPresentation().setEnabledAndVisible(project != null && !project.isDisposed());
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
      service.triggerNewTerminalSession(project, backend);
    }
  }

  /**
   * Opens or focuses the Antigravity CLI ({@code agy}) terminal session.
   */
  public static final class Antigravity extends OpenCliBackendAction {
    /**
     * Creates the Antigravity CLI launch action.
     */
    public Antigravity() {
      super(AiCliBackend.ANTIGRAVITY);
    }
  }

  /**
   * Opens or focuses the Copilot CLI ({@code copilot}) terminal session.
   */
  public static final class Copilot extends OpenCliBackendAction {
    /**
     * Creates the Copilot CLI launch action.
     */
    public Copilot() {
      super(AiCliBackend.COPILOT);
    }
  }
}
