package org.xutil.aicli.action;

import com.intellij.openapi.project.*;
import com.intellij.openapi.ui.*;
import com.intellij.openapi.util.text.*;
import com.intellij.ui.*;
import com.intellij.ui.components.*;
import com.intellij.util.ui.*;
import org.jetbrains.annotations.*;
import org.xutil.aicli.action.AskAiCliPresetAction.*;
import org.xutil.aicli.settings.*;
import org.xutil.aicli.settings.AiCliSettings.*;

import javax.swing.*;
import javax.swing.event.*;
import javax.swing.text.*;
import java.awt.*;
import java.awt.event.*;

/**
 * Lightweight modal prompt dialog with quick preset actions and a focused multi-line input area
 * for {@link AskAiCliAction}.
 */
final class AskAiCliDialog extends DialogWrapper {

  private static final String SUBMIT_ACTION_KEY = "aicli.submitPrompt";

  private final AskPromptContext context;
  private JBTextArea inputArea;
  private ComboBox<AiCliBackend> cliBackendCombo;
  private String selectedInstruction = "";

  /**
   * Creates the prompt composition dialog for the given project and captured context.
   *
   * @param project active IDE project
   * @param context captured IDE invocation context
   */
  AskAiCliDialog(@NotNull Project project, @NotNull AskPromptContext context) {
    super(project, true);
    this.context = context;
    setTitle("Ask AI CLI");
    setOKButtonText("Send");
    init();
  }

  /**
   * {@inheritDoc}
   */
  @Override
  protected @Nullable JComponent createCenterPanel() {
    String fullSummary = context.summary();
    JBLabel contextLabel = new JBLabel("Context: " + StringUtil.shortenTextWithEllipsis(fullSummary, 64, 16, true));
    contextLabel.setToolTipText(fullSummary.regionMatches(true, 0, "<html>", 0, 6)
        ? "<html>" + StringUtil.escapeXmlEntities(fullSummary) + "</html>"
        : fullSummary);
    contextLabel.setForeground(JBUI.CurrentTheme.ContextHelp.FOREGROUND);

    cliBackendCombo = createBackendSelector(AiCliSettings.defaultCliBackend());
    JBLabel cliLabel = new JBLabel("CLI:");
    cliLabel.setLabelFor(cliBackendCombo);
    cliLabel.setForeground(JBUI.CurrentTheme.ContextHelp.FOREGROUND);
    JPanel cliPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0));
    cliPanel.add(cliLabel);
    cliPanel.add(cliBackendCombo);

    JPanel headerPanel = new JPanel(new BorderLayout(JBUI.scale(10), 0));
    headerPanel.add(contextLabel, BorderLayout.CENTER);
    headerPanel.add(cliPanel, BorderLayout.EAST);

    inputArea = new JBTextArea(4, 48);
    applyInputAreaAppearance(inputArea);
    inputArea.setMargin(JBUI.insets(6, 8));
    inputArea.getDocument().addDocumentListener(new DocumentAdapter() {
      @Override
      protected void textChanged(@NotNull DocumentEvent e) {
        setErrorText(null);
      }
    });
    configureSubmitKeyBindings(inputArea);

    JBScrollPane scrollPane = new JBScrollPane(
        inputArea,
        ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
        ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
    );
    scrollPane.setPreferredSize(new Dimension(JBUI.scale(540), JBUI.scale(105)));

    JPanel presetsPanel = new JPanel(new WrapLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(4)));
    presetsPanel.setBorder(JBUI.Borders.emptyTop(2));
    for (Preset preset : AskAiCliPresetAction.presetsForContext(context)) {
      JButton button = new JButton(preset.label());
      button.setToolTipText(preset.instruction() + " (appends any custom text entered above)");
      button.addActionListener(e -> {
        String custom = inputArea.getText() != null ? inputArea.getText().trim() : "";
        selectedInstruction = custom.isEmpty() ? preset.instruction() : preset.instruction() + ": " + custom;
        close(OK_EXIT_CODE);
      });
      presetsPanel.add(button);
    }

    JPanel panel = new JPanel(new BorderLayout(0, JBUI.scale(8)));
    panel.setMinimumSize(new Dimension(JBUI.scale(580), JBUI.scale(170)));
    panel.add(headerPanel, BorderLayout.NORTH);
    panel.add(scrollPane, BorderLayout.CENTER);
    panel.add(presetsPanel, BorderLayout.SOUTH);
    return panel;
  }

  /**
   * Builds the per-prompt CLI backend selector preselected to {@code initialBackend}.
   *
   * @param initialBackend initially selected backend
   * @return configured {@link ComboBox}
   */
  static @NotNull ComboBox<AiCliBackend> createBackendSelector(@NotNull AiCliBackend initialBackend) {
    ComboBox<AiCliBackend> combo = new ComboBox<>(AiCliBackend.values());
    combo.setSelectedItem(initialBackend);
    combo.setToolTipText("Target AI CLI for this prompt (does not change the default setting)");
    return combo;
  }

  /**
   * Configures UI font, wrapping, tab focus traversal, and empty-text hint on the prompt input area.
   *
   * @param area target prompt text area
   */
  static void applyInputAreaAppearance(@NotNull JTextArea area) {
    // JTextArea defaults to Swing's monospaced TextArea.font; align both text and placeholder with the IDE UI font.
    JBFont labelFont = JBFont.label();
    area.setFont(labelFont);
    area.setLineWrap(true);
    area.setWrapStyleWord(true);
    // Allow Tab / Shift+Tab to move focus to dialog buttons instead of inserting literal tab chars.
    area.setFocusTraversalKeys(KeyboardFocusManager.FORWARD_TRAVERSAL_KEYS, null);
    area.setFocusTraversalKeys(KeyboardFocusManager.BACKWARD_TRAVERSAL_KEYS, null);
    if (area instanceof JBTextArea jbArea) {
      jbArea.getEmptyText().setText("Ask AI CLI… (Enter to send, Shift+Enter for newline)");
      jbArea.getEmptyText().setFont(labelFont);
    }
  }

  private void configureSubmitKeyBindings(@NotNull JBTextArea area) {
    InputMap inputMap = area.getInputMap(JComponent.WHEN_FOCUSED);
    ActionMap actionMap = area.getActionMap();

    inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), SUBMIT_ACTION_KEY);
    inputMap.put(
        KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx()),
        SUBMIT_ACTION_KEY
    );
    inputMap.put(
        KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.SHIFT_DOWN_MASK),
        DefaultEditorKit.insertBreakAction
    );

    actionMap.put(SUBMIT_ACTION_KEY, new AbstractAction() {
      @Override
      public void actionPerformed(ActionEvent e) {
        getOKAction().actionPerformed(e);
      }
    });
  }

  /**
   * {@inheritDoc}
   */
  @Override
  protected @Nullable String getDimensionServiceKey() {
    return "org.xutil.aicli.AskAiCliDialog";
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public @Nullable JComponent getPreferredFocusedComponent() {
    return inputArea;
  }

  /**
   * {@inheritDoc}
   */
  @Override
  protected void doOKAction() {
    if (selectedInstruction.isBlank() && inputArea != null && inputArea.getText() != null) {
      selectedInstruction = inputArea.getText().trim();
    }
    if (selectedInstruction.isBlank()) {
      setErrorText("Enter an instruction or click a quick action.", inputArea);
      if (inputArea != null) {
        inputArea.requestFocusInWindow();
      }
      return;
    }
    super.doOKAction();
  }

  /**
   * Builds the final prompt combining the user instruction and captured context.
   *
   * @return formatted prompt text
   */
  @NotNull String builtPrompt() {
    return context.buildPrompt(selectedInstruction);
  }

  /**
   * Returns the AI CLI backend chosen in the dialog combo box, or the configured default.
   *
   * @return selected CLI backend
   */
  @NotNull AiCliBackend selectedBackend() {
    if (cliBackendCombo != null && cliBackendCombo.getSelectedItem() instanceof AiCliBackend backend) {
      return backend;
    }
    return AiCliSettings.defaultCliBackend();
  }
}
