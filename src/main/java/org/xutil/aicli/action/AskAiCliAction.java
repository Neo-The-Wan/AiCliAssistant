package org.xutil.aicli.action;

import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.project.*;
import org.jetbrains.annotations.*;
import org.xutil.aicli.service.*;
import org.xutil.aicli.settings.AiCliSettings.*;

/**
 * Editor, Diff, Project View / Solution Explorer, Commit/Changes, Git Log / Compare Branches,
 * Build/Run/Test, and Keymap action that prompts the user for an instruction (or quick preset)
 * and dispatches it with the current IDE context to the {@code AI CLI} session.
 */
public class AskAiCliAction extends DumbAwareAction {

  /**
   * Action identifier registered in {@code plugin.xml}.
   */
  public static final String ACTION_ID = "org.xutil.aicli.AskAiCliAction";

  /**
   * Creates the action with its default menu text and description.
   */
  public AskAiCliAction() {
    super(
        "Ask AI CLI…",
        "Send the current editor, Project View / Solution Explorer, Commit/Changes, Git Log / Compare Branches, or Build/Run/Test context to the AI CLI",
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
    Presentation presentation = e.getPresentation();
    presentation.setEnabledAndVisible(AskPromptContext.isActionVisible(e));
    presentation.setText(e.isFromContextMenu() ? "Custom…" : "Ask AI CLI…");
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public void actionPerformed(@NotNull AnActionEvent e) {
    Project project = e.getProject();
    if (project == null || project.isDisposed()) return;

    AskPromptContext context = AskPromptContext.fromActionEvent(e, project);
    AskAiCliDialog dialog = new AskAiCliDialog(project, context);
    if (!dialog.showAndGet()) {
      return;
    }

    dispatchPrompt(project, dialog.builtPrompt(), dialog.selectedBackend());
  }

  /**
   * Sends {@code prompt} to the active AI CLI session for {@code project} using the default backend.
   *
   * @param project owning IntelliJ project
   * @param prompt  prompt text to dispatch
   */
  static void dispatchPrompt(@NotNull Project project, @NotNull String prompt) {
    dispatchPrompt(project, prompt, null);
  }

  /**
   * Sends {@code prompt} to the active AI CLI session for {@code project}, optionally overriding
   * the target CLI backend.
   *
   * @param project         owning IntelliJ project
   * @param prompt          prompt text to dispatch
   * @param backendOverride optional CLI backend override, or {@code null} for the default setting
   */
  static void dispatchPrompt(
      @NotNull Project project,
      @NotNull String prompt,
      @Nullable AiCliBackend backendOverride
  ) {
    if (prompt.isBlank()) {
      return;
    }
    AiCliAssistantService service = AiCliAssistantService.getInstance();
    if (service != null) {
      service.askInTerminalSession(project, prompt, backendOverride);
    }
  }
}
