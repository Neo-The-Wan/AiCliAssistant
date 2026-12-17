package org.xutil.aicli.action;

import com.intellij.terminal.frontend.view.*;
import org.jetbrains.annotations.*;

import java.util.*;

/**
 * Exposes AI CLI launch action shortcuts while focus is inside an IDE Terminal tab so global
 * keymap bindings such as {@code Open AI CLI} are not swallowed by the terminal emulator.
 */
@SuppressWarnings("UnstableApiUsage")
public final class AiCliTerminalAllowedActionsProvider implements TerminalAllowedActionsProvider {

  private static final List<String> ACTION_IDS = List.of(
      StartSessionAction.ACTION_ID,
      OpenCliBackendAction.ANTIGRAVITY_ACTION_ID,
      OpenCliBackendAction.COPILOT_ACTION_ID
  );

  /**
   * Creates the terminal allowed-actions provider.
   */
  public AiCliTerminalAllowedActionsProvider() {
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public @NotNull List<String> getActionIds() {
    return ACTION_IDS;
  }
}
