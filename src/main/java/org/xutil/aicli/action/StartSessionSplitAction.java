package org.xutil.aicli.action;

import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.application.*;
import com.intellij.openapi.project.*;
import org.jetbrains.annotations.*;
import org.xutil.aicli.service.*;
import org.xutil.aicli.settings.*;
import org.xutil.aicli.settings.AiCliSettings.*;

/**
 * Main-toolbar split button wrapping {@link StartSessionAction} as the primary click target while
 * offering quick launch actions for both {@code agy} and {@code copilot} and a one-click default CLI
 * switcher in the dropdown popup.
 */
public class StartSessionSplitAction extends SplitButtonAction {

  /**
   * Group identifier registered in {@code plugin.xml} under {@code MainToolbarRight}.
   */
  public static final String TOOLBAR_GROUP_ID = "org.xutil.aicli.StartSessionToolbarGroup";

  private final AnAction fallbackMainAction = new StartSessionAction();

  /**
   * Creates the toolbar split button backed by {@link StartSessionToolbarGroup}.
   */
  public StartSessionSplitAction() {
    super(new StartSessionToolbarGroup());
    Presentation template = getTemplatePresentation();
    template.setText("Open AI CLI");
    template.setDescription("Open the default AI CLI in an IDE-embedded terminal");
  }

  /**
   * {@inheritDoc}
   */
  @Override
  protected boolean useDynamicSplitButton() {
    return false;
  }

  /**
   * {@inheritDoc}
   */
  @Override
  protected boolean isGroupPresentationDependsOnSelectedAction() {
    return true;
  }

  /**
   * {@inheritDoc}
   */
  @Override
  protected @NotNull AnAction getMainAction(@NotNull AnActionEvent e) {
    return resolveRegisteredAction(StartSessionAction.ACTION_ID, fallbackMainAction);
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public void update(@NotNull AnActionEvent e) {
    super.update(e);
    Presentation presentation = e.getPresentation();
    if (presentation.getIcon() == null) {
      presentation.setIcon(getTemplatePresentation().getIcon());
    }
  }

  /**
   * Resolves {@code actionId} from {@link ActionManager} when running inside an IDE, falling back
   * to {@code fallback} when unavailable.
   *
   * @param actionId registered action ID
   * @param fallback fallback action instance
   * @return resolved or fallback {@link AnAction}
   */
  static @NotNull AnAction resolveRegisteredAction(@NotNull String actionId, @NotNull AnAction fallback) {
    try {
      Application app = ApplicationManager.getApplication();
      if (app != null && !app.isDisposed()) {
        ActionManager manager = ActionManager.getInstance();
        if (manager != null) {
          AnAction registered = manager.getAction(actionId);
          if (registered != null) {
            return registered;
          }
        }
      }
    } catch (Exception ex) {
      if (ex instanceof com.intellij.openapi.diagnostic.ControlFlowException
          && ex instanceof RuntimeException re) {
        throw re;
      }
    }
    return fallback;
  }

  /**
   * Dropdown action group displayed when clicking the split button's arrow.
   */
  static final class StartSessionToolbarGroup extends ActionGroup implements DumbAware {

    private final AnAction fallbackAntigravity = new OpenCliBackendAction.Antigravity();
    private final AnAction fallbackCopilot = new OpenCliBackendAction.Copilot();
    private final AnAction defaultSectionSeparator = Separator.create("Default AI CLI");
    private final AnAction setAntigravityDefault = new SetDefaultBackendAction(AiCliBackend.ANTIGRAVITY);
    private final AnAction setCopilotDefault = new SetDefaultBackendAction(AiCliBackend.COPILOT);

    /**
     * Creates the split-button toolbar action group.
     */
    StartSessionToolbarGroup() {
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
    public AnAction @NotNull [] getChildren(@Nullable AnActionEvent e) {
      return new AnAction[]{
          resolveRegisteredAction(OpenCliBackendAction.ANTIGRAVITY_ACTION_ID, fallbackAntigravity),
          resolveRegisteredAction(OpenCliBackendAction.COPILOT_ACTION_ID, fallbackCopilot),
          defaultSectionSeparator,
          setAntigravityDefault,
          setCopilotDefault
      };
    }
  }

  /**
   * Toggle action switching the persisted default {@link AiCliBackend} without opening Settings.
   */
  static final class SetDefaultBackendAction extends ToggleAction implements DumbAware {

    private final AiCliBackend backend;

    /**
     * Creates a toggle action that selects {@code backend} as the default AI CLI.
     *
     * @param backend target CLI backend
     */
    SetDefaultBackendAction(@NotNull AiCliBackend backend) {
      super(
          backend.displayName(),
          "Use " + backend.displayName() + " as the default AI CLI",
          null
      );
      this.backend = backend;
    }

    /**
     * Returns the backend bound to this toggle action.
     *
     * @return configured backend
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
    public boolean isSelected(@NotNull AnActionEvent e) {
      return AiCliSettings.defaultCliBackend() == backend;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void setSelected(@NotNull AnActionEvent e, boolean state) {
      if (!state) {
        return;
      }
      AiCliSettings settings = AiCliSettings.getInstance();
      if (settings != null && settings.getDefaultCliBackend() != backend) {
        settings.setDefaultCliBackend(backend);
        AiCliAssistantService service = AiCliAssistantService.getInstance();
        if (service != null) {
          service.ensureBackendRegisteredAsync(e.getProject());
        }
        if (settings.isSyncBuiltinMcpConfig()) {
          Application app = ApplicationManager.getApplication();
          if (app != null && !app.isDisposed()) {
            BuiltinMcpSyncService.getInstance().syncNowAsync(e.getProject());
          }
        }
      }
    }
  }
}
