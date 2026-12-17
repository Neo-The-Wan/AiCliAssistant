package org.xutil.aicli.startup;

import com.intellij.openapi.application.*;
import com.intellij.openapi.project.*;
import com.intellij.openapi.startup.*;
import com.intellij.serviceContainer.*;
import kotlin.*;
import kotlin.coroutines.*;
import org.jetbrains.annotations.*;
import org.xutil.aicli.action.*;
import org.xutil.aicli.service.*;

import java.util.concurrent.*;

/**
 * Post-startup project activity that ensures {@link AiCliAssistantService} has initialized
 * its MCP server and synchronized IDE configuration, then schedules popup menu positioning and
 * {@link AskAiCliChangesPopupHook} installation on the EDT when a project opens.
 */
public class AiCliStartupActivity implements ProjectActivity {

  /**
   * Creates the startup activity instance.
   */
  public AiCliStartupActivity() {
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public @Nullable Object execute(@NotNull Project project, @NotNull Continuation<? super Unit> continuation) {
    Application app = ApplicationManager.getApplication();
    if (app == null || app.isDisposed() || project.isDisposed()) {
      return Unit.INSTANCE;
    }
    AiCliAssistantService service = AiCliAssistantService.getInstance();
    if (service != null) {
      service.ensureReady(project);
    }
    if (!app.isDisposed()) {
      try {
        app.invokeLater(() -> {
          if (!app.isDisposed()) {
            AskAiCliPopupPositioner.ensureLastInPopupMenus();
          }
          if (!app.isDisposed() && !project.isDisposed()) {
            AskAiCliChangesPopupHook.install(project);
          }
        }, ModalityState.nonModal());
      } catch (RejectedExecutionException | AlreadyDisposedException ignored) {
        // IDE is shutting down between isDisposed() and invokeLater().
      }
    }
    return Unit.INSTANCE;
  }
}
