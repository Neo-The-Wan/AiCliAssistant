package org.xutil.aicli.action;

import com.intellij.openapi.*;
import com.intellij.openapi.application.*;
import com.intellij.openapi.components.*;
import com.intellij.openapi.project.*;
import com.intellij.openapi.wm.*;
import com.intellij.openapi.wm.ex.*;
import com.intellij.serviceContainer.*;
import com.intellij.ui.content.*;
import org.jetbrains.annotations.*;

import java.awt.*;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Project-scoped hook that attaches {@code AskAiCliPopupGroup} to {@code ChangesBrowserBase}
 * instances inside IntelliJ's {@code VcsChanges} ("Changes") tool window, such as the branch
 * comparison diff panel whose popup menu does not expose an XML action group.
 */
@Service(Service.Level.PROJECT)
public final class AskAiCliChangesPopupHook implements Disposable {

  private final Project project;
  private final AtomicBoolean installed = new AtomicBoolean(false);
  private final AtomicBoolean disposed = new AtomicBoolean(false);
  private final Set<ContentManager> attachedManagers =
      Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
  private final ContentManagerListener contentListener = new ContentManagerListener() {
    @Override
    public void contentAdded(@NotNull ContentManagerEvent event) {
      if (disposed.get() || project.isDisposed()) {
        return;
      }
      attachOrRetryOnce(event.getContent().getComponent());
    }
  };

  private void attachOrRetryOnce(@Nullable Component contentComponent) {
    if (AskAiCliPopupPositioner.attachToChangesBrowsersInTreeWithOutcome(contentComponent)
        == AskAiCliPopupPositioner.ChangesBrowserAttachOutcome.NONE_FOUND
        && contentComponent != null) {
      // Retry once on the next EDT turn if the tab constructs its ChangesBrowserBase lazily.
      Application app = ApplicationManager.getApplication();
      if (app != null && !app.isDisposed()) {
        try {
          app.invokeLater(() -> {
            if (!disposed.get() && !project.isDisposed() && !app.isDisposed()) {
              AskAiCliPopupPositioner.attachToChangesBrowsersInTree(contentComponent);
            }
          }, ModalityState.any());
        } catch (RejectedExecutionException | AlreadyDisposedException ignored) {
        }
      }
    }
  }

  /**
   * Creates the project service instance.
   *
   * @param project owning project
   */
  public AskAiCliChangesPopupHook(@NotNull Project project) {
    this.project = project;
  }

  /**
   * Installs the {@code VcsChanges} tool window listener and hooks any already-open tabs.
   *
   * @param project target project
   */
  public static void install(@NotNull Project project) {
    if (project.isDisposed()) {
      return;
    }
    Application app = ApplicationManager.getApplication();
    if (app != null && !app.isDispatchThread()) {
      if (!app.isDisposed()) {
        try {
          app.invokeLater(() -> {
            if (!app.isDisposed() && !project.isDisposed()) {
              AskAiCliChangesPopupHook hook = project.getService(AskAiCliChangesPopupHook.class);
              if (hook != null) {
                hook.ensureInstalled();
              }
            }
          }, ModalityState.any());
        } catch (RejectedExecutionException | AlreadyDisposedException ignored) {
        }
      }
      return;
    }
    AskAiCliChangesPopupHook hook = project.getService(AskAiCliChangesPopupHook.class);
    if (hook != null) {
      hook.ensureInstalled();
    }
  }

  private void ensureInstalled() {
    if (disposed.get() || project.isDisposed() || !installed.compareAndSet(false, true)) {
      return;
    }
    project.getMessageBus().connect(this).subscribe(ToolWindowManagerListener.TOPIC, new ToolWindowManagerListener() {
      @Override
      public void toolWindowsRegistered(@NotNull List<String> ids, @NotNull ToolWindowManager toolWindowManager) {
        if (!disposed.get() && !project.isDisposed() && ids.contains(AskAiCliPopupPositioner.VCS_CHANGES_TOOL_WINDOW_ID)) {
          hookToolWindow(toolWindowManager.getToolWindow(AskAiCliPopupPositioner.VCS_CHANGES_TOOL_WINDOW_ID));
        }
      }

      @Override
      public void toolWindowShown(@NotNull ToolWindow toolWindow) {
        if (!disposed.get() && !project.isDisposed() && AskAiCliPopupPositioner.VCS_CHANGES_TOOL_WINDOW_ID.equals(toolWindow.getId())) {
          hookToolWindow(toolWindow);
        }
      }
    });

    ToolWindowManager manager = ToolWindowManager.getInstance(project);
    if (manager != null) {
      hookToolWindow(manager.getToolWindow(AskAiCliPopupPositioner.VCS_CHANGES_TOOL_WINDOW_ID));
    }
  }

  private void hookToolWindow(@Nullable ToolWindow toolWindow) {
    if (disposed.get() || project.isDisposed() || toolWindow == null || toolWindow.isDisposed()) {
      return;
    }
    ContentManager cm = toolWindow.getContentManagerIfCreated();
    if (cm == null || cm.isDisposed()) {
      return;
    }
    synchronized (attachedManagers) {
      if (disposed.get() || project.isDisposed() || cm.isDisposed()) {
        return;
      }
      if (attachedManagers.add(cm)) {
        cm.addContentManagerListener(contentListener);
      }
    }
    for (Content content : cm.getContents()) {
      attachOrRetryOnce(content.getComponent());
    }
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public void dispose() {
    if (!disposed.compareAndSet(false, true)) {
      return;
    }
    List<ContentManager> snapshot;
    synchronized (attachedManagers) {
      snapshot = new ArrayList<>(attachedManagers);
      attachedManagers.clear();
    }
    for (ContentManager cm : snapshot) {
      if (!cm.isDisposed()) {
        cm.removeContentManagerListener(contentListener);
      }
    }
  }
}
