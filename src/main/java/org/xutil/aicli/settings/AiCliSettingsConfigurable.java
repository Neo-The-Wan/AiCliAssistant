package org.xutil.aicli.settings;

import com.intellij.icons.*;
import com.intellij.ide.*;
import com.intellij.openapi.*;
import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.application.*;
import com.intellij.openapi.diagnostic.*;
import com.intellij.openapi.fileChooser.*;
import com.intellij.openapi.keymap.*;
import com.intellij.openapi.options.*;
import com.intellij.openapi.options.ex.*;
import com.intellij.openapi.project.*;
import com.intellij.openapi.ui.*;
import com.intellij.openapi.util.*;
import com.intellij.openapi.util.text.*;
import com.intellij.openapi.wm.*;
import com.intellij.serviceContainer.*;
import com.intellij.ui.*;
import com.intellij.ui.components.*;
import com.intellij.util.*;
import com.intellij.util.ui.*;
import org.jetbrains.annotations.*;
import org.xutil.aicli.action.*;
import org.xutil.aicli.service.*;
import org.xutil.aicli.settings.AiCliSettings.*;
import org.xutil.aicli.vcs.*;

import javax.swing.*;
import javax.swing.event.*;
import java.awt.*;
import java.awt.event.*;
import java.io.*;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Settings UI panel under <em>Settings → Tools → AI CLI Assistant</em> for configuring the default
 * AI CLI backend, {@code agy} and {@code copilot} binary paths, terminal reuse, auto-approve mode,
 * built-in MCP synchronization, response language, shortcut navigation, and collapsible
 * reflection-compatibility diagnostics.
 */
public class AiCliSettingsConfigurable implements SearchableConfigurable {

  private static final Logger LOG = Logger.getInstance(AiCliSettingsConfigurable.class);
  private static final int HINT_WRAP_WIDTH = 460;
  private static final int COMPATIBILITY_HINT_WRAP_WIDTH = 380;
  private static final int PATH_HINT_DEBOUNCE_MS = 250;
  private static final String KEYMAP_CONFIGURABLE_ID = "preferences.keymap";
  private static final String PRIMARY_SHORTCUT_LABEL = "Open AI CLI";

  private record ShortcutAction(String id, String label) {
  }

  private static final List<ShortcutAction> SHORTCUT_ACTIONS = List.of(
      new ShortcutAction(StartSessionAction.ACTION_ID, PRIMARY_SHORTCUT_LABEL),
      new ShortcutAction(OpenCliBackendAction.ANTIGRAVITY_ACTION_ID, "Open AI CLI (agy)"),
      new ShortcutAction(OpenCliBackendAction.COPILOT_ACTION_ID, "Open AI CLI (copilot)"),
      new ShortcutAction(AskAiCliAction.ACTION_ID, "Ask AI CLI…"),
      new ShortcutAction(AskAiCliPresetAction.DOCUMENT_ACTION_ID, "AI CLI: Document"),
      new ShortcutAction(AskAiCliPresetAction.EXPLAIN_ACTION_ID, "AI CLI: Explain"),
      new ShortcutAction(AskAiCliPresetAction.FIX_ACTION_ID, "AI CLI: Fix"),
      new ShortcutAction(AskAiCliPresetAction.REVIEW_ACTION_ID, "AI CLI: Review"),
      new ShortcutAction(AskAiCliPresetAction.SIMPLIFY_ACTION_ID, "AI CLI: Simplify"),
      new ShortcutAction(AskAiCliPresetAction.TEST_ACTION_ID, "AI CLI: Test")
  );

  private ComboBox<AiCliBackend> defaultCliBackendCombo;
  private PathInput agyPathInput;
  private PathInput copilotPathInput;
  private Disposable uiDisposable;
  private JBCheckBox alwaysOpenNewTabBox;
  private JBCheckBox autoApproveBox;
  private JBCheckBox syncBuiltinMcpBox;
  private ComboBox<ResponseLanguage> responseLanguageCombo;
  private JBLabel shortcutValueLabel;
  private CompatibilityPanel compatibilityPanel;

  /**
   * Health classification for a reflection-dependent compatibility probe in the Settings UI.
   */
  enum FeatureHealth {
    /**
     * Integration resolved cleanly at runtime.
     */
    OK,
    /**
     * Integration works via partial or fallback paths.
     */
    DEGRADED,
    /**
     * Optional integration is not installed or enabled in this IDE.
     */
    UNAVAILABLE,
    /**
     * Probe failed with an unexpected reflection or API mismatch.
     */
    BROKEN,
    /**
     * Status can only be determined during live IDE actions.
     */
    RUNTIME_ONLY
  }

  /**
   * Single compatibility row rendered inside the collapsible diagnostics section.
   *
   * @param name             human-readable integration name
   * @param health           probed health state
   * @param summary          user-facing status summary displayed inline
   * @param technicalDetails internal class, field, or method details shown in the row tooltip
   */
  record FeatureCheckRow(
      @NotNull String name,
      @NotNull FeatureHealth health,
      @NotNull String summary,
      @NotNull String technicalDetails
  ) {
  }

  /**
   * Aggregated compatibility check snapshot displayed in Settings.
   *
   * @param rows       ordered feature diagnostic rows
   * @param hasIssue   {@code true} when at least one row is {@link FeatureHealth#DEGRADED} or {@link FeatureHealth#BROKEN}
   * @param issueCount number of {@code DEGRADED} or {@code BROKEN} rows
   */
  record CompatibilitySnapshot(
      @NotNull List<FeatureCheckRow> rows,
      boolean hasIssue,
      int issueCount
  ) {
  }

  private static final class CompatibilityPanel {
    private static final String BASE_TITLE = "Compatibility and reflection checks";

    private final AtomicBoolean uiDisposed = new AtomicBoolean(false);
    private final AtomicLong generation = new AtomicLong(0);
    private final JPanel container;
    private final JPanel rowsPanel;
    private final HideableDecorator decorator;
    private boolean programmaticToggle;
    private boolean userToggled;
    private boolean renderedSnapshot;

    private CompatibilityPanel(@NotNull Disposable parentDisposable) {
      Disposer.register(parentDisposable, () -> uiDisposed.set(true));

      this.container = new JPanel(new BorderLayout());
      this.rowsPanel = new JPanel(new GridBagLayout());
      this.rowsPanel.setBorder(JBUI.Borders.empty(6, 16, 4, 0));
      showStatusPlaceholder("Checking compatibility…");

      this.decorator = new HideableDecorator(container, BASE_TITLE + " (checking…)", false) {
        @Override
        protected void on() {
          super.on();
          if (!programmaticToggle) {
            userToggled = true;
          }
        }

        @Override
        protected void off() {
          super.off();
          if (!programmaticToggle) {
            userToggled = true;
          }
        }
      };
      this.decorator.setContentComponent(rowsPanel);
      setExpandedProgrammatically(false);
    }

    private void setExpandedProgrammatically(boolean expanded) {
      programmaticToggle = true;
      try {
        decorator.setOn(expanded);
      } finally {
        programmaticToggle = false;
      }
    }

    private void showStatusPlaceholder(@NotNull String message) {
      rowsPanel.removeAll();
      GridBagConstraints gbc = new GridBagConstraints();
      gbc.anchor = GridBagConstraints.NORTHWEST;
      gbc.gridx = 0;
      gbc.gridy = 0;
      gbc.weightx = 1;
      gbc.fill = GridBagConstraints.HORIZONTAL;
      rowsPanel.add(wrappingHint(StringUtil.escapeXmlEntities(message), COMPATIBILITY_HINT_WRAP_WIDTH), gbc);
      rowsPanel.revalidate();
      rowsPanel.repaint();
      container.revalidate();
      container.repaint();
    }

    void refreshAsync() {
      long gen = generation.incrementAndGet();
      Application app = ApplicationManager.getApplication();
      if (app == null || app.isDisposed()) {
        return;
      }
      if (SwingUtilities.isEventDispatchThread() && !uiDisposed.get()) {
        decorator.setTitle(BASE_TITLE + " (checking…)");
        if (!renderedSnapshot) {
          showStatusPlaceholder("Checking compatibility…");
        }
      }
      try {
        app.executeOnPooledThread(() -> {
          if (uiDisposed.get() || generation.get() != gen) {
            return;
          }
          CompatibilitySnapshot snapshot = null;
          try {
            snapshot = collectCompatibilitySnapshot();
          } catch (RuntimeException e) {
            if (e instanceof ControlFlowException) {
              LOG.debug("Compatibility check cancelled", e);
            } else {
              LOG.warn("Compatibility check failed", e);
            }
          } finally {
            CompatibilitySnapshot resolved = snapshot;
            invokeLaterIfActive(app, () -> {
              if (!uiDisposed.get() && generation.get() == gen) {
                if (resolved != null) {
                  render(resolved);
                } else {
                  decorator.setTitle(BASE_TITLE + " (check unavailable)");
                  if (!renderedSnapshot) {
                    showStatusPlaceholder("Compatibility check unavailable.");
                  }
                }
              }
            });
          }
        });
      } catch (RejectedExecutionException ignored) {
        if (SwingUtilities.isEventDispatchThread() && !uiDisposed.get() && generation.get() == gen) {
          decorator.setTitle(BASE_TITLE);
        }
      }
    }

    private void render(@NotNull CompatibilitySnapshot snapshot) {
      renderedSnapshot = true;
      String suffix = snapshot.hasIssue()
          ? (snapshot.issueCount() == 1 ? " (1 issue)" : " (" + snapshot.issueCount() + " issues)")
          : " (all OK)";
      decorator.setTitle(BASE_TITLE + suffix);

      rowsPanel.removeAll();
      GridBagConstraints gbc = new GridBagConstraints();
      gbc.anchor = GridBagConstraints.NORTHWEST;
      gbc.insets = JBUI.insets(2, 0, 4, 8);
      int rowIndex = 0;
      for (FeatureCheckRow row : snapshot.rows()) {
        String tooltipHtml = "<html>" + StringUtil.escapeXmlEntities(row.technicalDetails()) + "</html>";
        JBLabel nameLabel = new JBLabel(row.name() + ":", iconForHealth(row.health()), SwingConstants.LEFT);
        nameLabel.setFont(nameLabel.getFont().deriveFont(Font.BOLD));
        nameLabel.setToolTipText(tooltipHtml);
        gbc.gridx = 0;
        gbc.gridy = rowIndex;
        gbc.weightx = 0;
        gbc.fill = GridBagConstraints.NONE;
        rowsPanel.add(nameLabel, gbc);

        JBLabel summaryLabel = wrappingHint(
            StringUtil.escapeXmlEntities(row.summary()),
            COMPATIBILITY_HINT_WRAP_WIDTH
        );
        summaryLabel.setToolTipText(tooltipHtml);
        gbc.gridx = 1;
        gbc.weightx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        rowsPanel.add(summaryLabel, gbc);
        rowIndex++;
      }
      rowsPanel.revalidate();
      rowsPanel.repaint();
      container.revalidate();
      container.repaint();

      if (snapshot.hasIssue() && !userToggled) {
        setExpandedProgrammatically(true);
      }
    }
  }

  private final class PathInput {
    private final AiCliBackend backend;
    private final AtomicBoolean uiDisposed = new AtomicBoolean(false);
    private final TextFieldWithBrowseButton field;
    private final JBLabel hintLabel;
    private final Alarm hintAlarm;
    private final AtomicLong generation = new AtomicLong(0);

    private PathInput(@NotNull AiCliSettings.AiCliBackend backend, @NotNull Disposable parentDisposable, @NotNull String initialPath) {
      this.backend = backend;
      Disposer.register(parentDisposable, () -> uiDisposed.set(true));
      this.hintAlarm = new Alarm(Alarm.ThreadToUse.SWING_THREAD, parentDisposable);

      String exeName = backend.executableName();
      FileChooserDescriptor descriptor = FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor()
          .withTitle("Select '" + exeName + "' Executable")
          .withDescription("Choose the " + exeName + " CLI binary to launch.");

      this.field = new TextFieldWithBrowseButton();
      Disposer.register(parentDisposable, this.field);
      this.field.setText(initialPath);
      this.field.addBrowseFolderListener(null, descriptor);
      this.field.getTextField().setToolTipText("Absolute path (or ~/…) to the " + exeName + " executable");

      this.hintLabel = wrappingHint("Leave blank to auto-detect from " + cliSearchScope(backend) + " (checking…)");
      this.field.getTextField().getDocument().addDocumentListener(new DocumentAdapter() {
        @Override
        protected void textChanged(@NotNull DocumentEvent e) {
          hintAlarm.cancelAllRequests();
          hintAlarm.addRequest(() -> refreshHintAsync(field.getText()), PATH_HINT_DEBOUNCE_MS);
        }
      });
    }

    boolean isModified(@NotNull AiCliSettings settings) {
      return !AiCliSettings.normalizeAgyPath(field.getText()).equals(settings.getExecutablePath(backend));
    }

    void refreshAfterApply(@NotNull AiCliSettings settings) {
      String normalized = settings.getExecutablePath(backend);
      if (!Objects.equals(field.getText(), normalized)) {
        field.setText(normalized);
      }
      hintAlarm.cancelAllRequests();
      refreshHintAsync(normalized);
    }

    void reset(@NotNull AiCliSettings settings) {
      String path = settings.getExecutablePath(backend);
      boolean textChanged = !Objects.equals(field.getText(), path);
      if (textChanged) {
        field.setText(path);
      }
      hintAlarm.cancelAllRequests();
      if (generation.get() == 0 || textChanged) {
        refreshHintAsync(path);
      }
    }

    void refreshHintAsync(@Nullable String configuredPath) {
      long gen = generation.incrementAndGet();
      String trimmed = AiCliSettings.normalizeAgyPath(configuredPath);
      String searchScope = cliSearchScope(backend);
      Application app = ApplicationManager.getApplication();
      if (app == null || app.isDisposed()) {
        return;
      }
      // Probe PATH and validate configured path off the EDT because stat calls can stall on network mounts or WSL.
      try {
        app.executeOnPooledThread(() -> {
          if (uiDisposed.get() || generation.get() != gen) {
            return;
          }
          String invalidReason = null;
          if (!trimmed.isEmpty()) {
            String expanded = AiCliSettings.expandHomePath(trimmed, System.getProperty("user.home"));
            invalidReason = AiCliSettings.invalidExecutableReason(new File(expanded));
          }
          String detected = (trimmed.isEmpty() || invalidReason != null)
              ? AiCliSettings.findExecutableOnPath(backend)
              : null;
          String resolvedHint = buildPathHintHtml(trimmed, invalidReason, detected, searchScope);
          invokeLaterIfActive(app, () -> {
            if (!uiDisposed.get() && generation.get() == gen) {
              hintLabel.setText(wrapHtml(resolvedHint));
            }
          });
        });
      } catch (RejectedExecutionException ignored) {
      }
    }
  }

  private static void invokeLaterIfActive(@NotNull Application app, @NotNull Runnable task) {
    if (app.isDisposed()) {
      return;
    }
    try {
      app.invokeLater(task, ModalityState.any());
    } catch (RejectedExecutionException | AlreadyDisposedException ignored) {
    }
  }

  /**
   * Creates the settings configurable.
   */
  public AiCliSettingsConfigurable() {
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public @NotNull String getId() {
    return "org.xutil.aicli.settings";
  }

  /**
   * {@inheritDoc}
   */
  @Nls(capitalization = Nls.Capitalization.Title)
  @Override
  public String getDisplayName() {
    return "AI CLI Assistant";
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public @Nullable JComponent createComponent() {
    AiCliSettings settings = AiCliSettings.getInstance();

    if (uiDisposable != null) {
      Disposer.dispose(uiDisposable);
    }
    uiDisposable = Disposer.newDisposable("AiCliSettingsConfigurable");

    defaultCliBackendCombo = new ComboBox<>(AiCliBackend.values());
    defaultCliBackendCombo.setEditable(false);
    defaultCliBackendCombo.setSelectedItem(settings.getDefaultCliBackend());
    defaultCliBackendCombo.setToolTipText(
        "Choose which AI CLI is launched by default by Open AI CLI and Ask AI CLI "
            + "(can be overridden from the toolbar dropdown or Ask AI CLI… dialog)."
    );

    agyPathInput = new PathInput(AiCliBackend.ANTIGRAVITY, uiDisposable, settings.getAgyPath());
    copilotPathInput = new PathInput(AiCliBackend.COPILOT, uiDisposable, settings.getCopilotPath());

    alwaysOpenNewTabBox = new JBCheckBox("Always open a new tab", settings.isAlwaysOpenNewTab());
    alwaysOpenNewTabBox.setToolTipText(
        "When off, Open AI CLI focuses the existing live AI CLI terminal tab for the target CLI instead of starting a new session. "
            + "Ask AI CLI always reuses a running session when available."
    );

    autoApproveBox = new JBCheckBox("Auto-approve tool calls (skip permission prompts)", settings.isAutoApproveTools());
    autoApproveBox.setToolTipText(
        "When off, the CLI uses its default permission prompts. "
            + "When on, passes --dangerously-skip-permissions (agy) or --allow-all (copilot)."
    );

    String defaultBuiltinName = AiCliSettings.defaultBuiltinMcpServerName(AiCliSettings.resolveProductCode());
    syncBuiltinMcpBox = new JBCheckBox("Sync JetBrains MCP Server config", settings.isSyncBuiltinMcpConfig());
    syncBuiltinMcpBox.setToolTipText(
        "Automatically align JetBrains' built-in MCP Server URL and active port (" + defaultBuiltinName + ") in "
            + "~/.gemini/config/mcp_config.json and ~/.copilot/mcp-config.json (for configured/detected CLIs)."
    );

    responseLanguageCombo = new ComboBox<>(ResponseLanguage.values());
    responseLanguageCombo.setEditable(false);
    responseLanguageCombo.setSelectedItem(settings.getResponseLanguage());
    responseLanguageCombo.setToolTipText(
        "Auto follows the prompt's language; explicit languages instruct the CLI to reply in that language regardless of the prompt's language."
    );

    shortcutValueLabel = new JBLabel(wrapHtml(StringUtil.escapeXmlEntities(currentShortcutText())));
    HyperlinkLabel keymapLink = createKeymapLink();

    JBLabel shortcutHint = wrappingHint(
        "Tip: search for <code>Open AI CLI</code>, <code>Ask AI CLI…</code>, "
            + "or <code>AI CLI: …</code> in Keymap settings."
    );
    compatibilityPanel = new CompatibilityPanel(uiDisposable);

    FormBuilder formBuilder = FormBuilder.createFormBuilder()
        .addLabeledComponent(new JBLabel("Default AI CLI backend:"), defaultCliBackendCombo, 1, false)
        .addComponentToRightColumn(wrappingHint(
            "Select whether <i>Open AI CLI</i> and <i>Ask AI CLI</i> presets launch <b>Antigravity CLI</b> (<code>agy</code>) "
                + "or <b>Copilot CLI</b> (<code>copilot</code>) by default. You can still launch either CLI directly "
                + "from the toolbar dropdown or override it per prompt in <i>Ask AI CLI…</i>."
        ))
        .addLabeledComponent(new JBLabel("Path to agy executable:"), agyPathInput.field, 1, false)
        .addComponentToRightColumn(agyPathInput.hintLabel)
        .addLabeledComponent(new JBLabel("Path to copilot executable:"), copilotPathInput.field, 1, false)
        .addComponentToRightColumn(copilotPathInput.hintLabel);

    if (AiCliSettings.isWindows()) {
      formBuilder.addComponentToRightColumn(
          wrappingHint("WSL2 note: for WSL projects, run the IDE inside WSL (e.g. via Gateway/WSLg).")
      );
    }

    formBuilder
        .addComponent(alwaysOpenNewTabBox)
        .addComponentToRightColumn(wrappingHint(
            "When off, <i>Open AI CLI</i> focuses the existing live AI CLI tab for the target CLI instead of starting a new session. "
                + "<i>Ask AI CLI</i> always reuses a running session when available."
        ));

    formBuilder
        .addComponent(autoApproveBox)
        .addComponentToRightColumn(wrappingHint(
            "When off, the CLI uses its configured or default permission mode. "
                + "When on, passes <code>--dangerously-skip-permissions</code> (<code>agy</code>) or "
                + "<code>--allow-all</code> (<code>copilot</code>) to bypass tool prompts. "
                + "Takes effect for new terminal sessions. <b>Leave off unless you are watching the session.</b>"
        ))
        .addComponent(syncBuiltinMcpBox)
        .addComponentToRightColumn(wrappingHint(
            "When on, automatically aligns JetBrains' built-in MCP Server plugin entry (<code>"
                + StringUtil.escapeXmlEntities(defaultBuiltinName) + "</code>) in "
                + "<code>~/.gemini/config/mcp_config.json</code> and <code>~/.copilot/mcp-config.json</code> "
                + "(for configured/detected CLIs). AI CLI Assistant's own companion MCP server (<code>*-aicli</code>) is always registered."
        ))
        .addLabeledComponent(new JBLabel("Response language:"), responseLanguageCombo, 1, false)
        .addComponentToRightColumn(wrappingHint(
            "<b>Auto</b> follows the prompt's language. When set to <b>Dutch</b>, <b>English</b>, <b>French</b>, or <b>German</b>, instructs "
                + "the CLI to reply in that language regardless of the prompt's language. "
                + "Applies immediately to <i>Ask AI CLI</i> prompts, and to new sessions via MCP server instructions."
        ))
        .addLabeledComponent(new JBLabel("Keyboard shortcuts:"), shortcutValueLabel, 1, false)
        .addComponentToRightColumn(keymapLink)
        .addComponentToRightColumn(shortcutHint)
        .addComponent(compatibilityPanel.container, JBUI.scale(8))
        .addComponentFillVertically(new JPanel(), 0);

    JPanel container = new JPanel(new BorderLayout());
    container.add(formBuilder.getPanel(), BorderLayout.NORTH);
    container.addHierarchyListener(event -> {
      if ((event.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) != 0 && container.isShowing()) {
        if (shortcutValueLabel != null) {
          updateShortcutLabel();
        }
        if (compatibilityPanel != null) {
          compatibilityPanel.refreshAsync();
        }
      }
    });
    subscribeKeymapUpdates();
    agyPathInput.refreshHintAsync(settings.getAgyPath());
    copilotPathInput.refreshHintAsync(settings.getCopilotPath());
    return container;
  }

  private HyperlinkLabel createKeymapLink() {
    HyperlinkLabel keymapLink = new HyperlinkLabel("Configure shortcuts in Keymap settings…");
    keymapLink.addHyperlinkListener(event -> {
      if (event.getEventType() != HyperlinkEvent.EventType.ACTIVATED) return;

      // Navigate inside the already-open Settings dialog when available rather than opening a nested modal.
      DataContext ctx = DataManager.getInstance().getDataContext(keymapLink);
      Settings settingsDialog = Settings.KEY.getData(ctx);
      if (settingsDialog != null) {
        Configurable keymapConfigurable = settingsDialog.find(KEYMAP_CONFIGURABLE_ID);
        if (keymapConfigurable != null) {
          settingsDialog.select(keymapConfigurable);
          return;
        }
      }
      openById(findNotificationProject(), KEYMAP_CONFIGURABLE_ID);
      updateShortcutLabel();
    });
    return keymapLink;
  }

  /**
   * Opens the IDE Settings dialog directly on the configurable matching {@code configurableId}.
   *
   * @param project        optional project context for the settings dialog
   * @param configurableId {@link ConfigurableWithId#getId()} target identifier
   */
  public static void openById(@Nullable Project project, @NotNull String configurableId) {
    ShowSettingsUtil.getInstance().showSettingsDialog(
        project,
        c -> c instanceof ConfigurableWithId withId && configurableId.equals(withId.getId()),
        null
    );
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public boolean isModified() {
    AiCliSettings settings = AiCliSettings.getInstance();
    boolean backendChanged = defaultCliBackendCombo != null && selectedDefaultCliBackend() != settings.getDefaultCliBackend();
    boolean agyChanged = agyPathInput != null && agyPathInput.isModified(settings);
    boolean copilotChanged = copilotPathInput != null && copilotPathInput.isModified(settings);
    boolean flagChanged = alwaysOpenNewTabBox != null && alwaysOpenNewTabBox.isSelected() != settings.isAlwaysOpenNewTab();
    boolean autoApproveChanged = autoApproveBox != null && autoApproveBox.isSelected() != settings.isAutoApproveTools();
    boolean languageChanged = responseLanguageCombo != null
        && selectedResponseLanguage() != settings.getResponseLanguage();
    boolean syncBuiltinChanged = syncBuiltinMcpBox != null && syncBuiltinMcpBox.isSelected() != settings.isSyncBuiltinMcpConfig();
    return backendChanged || agyChanged || copilotChanged || flagChanged
        || autoApproveChanged || languageChanged || syncBuiltinChanged;
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public void apply() throws ConfigurationException {
    AiCliSettings settings = AiCliSettings.getInstance();
    AiCliBackend newBackend = selectedDefaultCliBackend();
    boolean backendChanged = defaultCliBackendCombo != null && newBackend != settings.getDefaultCliBackend();
    boolean wasSyncEnabled = settings.isSyncBuiltinMcpConfig();
    boolean newSyncEnabled = syncBuiltinMcpBox != null ? syncBuiltinMcpBox.isSelected() : wasSyncEnabled;
    boolean builtinChanged = (newSyncEnabled != wasSyncEnabled) || (newSyncEnabled && backendChanged);
    boolean agyChanged = agyPathInput != null && agyPathInput.isModified(settings);
    boolean copilotChanged = copilotPathInput != null && copilotPathInput.isModified(settings);
    boolean pathChanged = agyChanged || copilotChanged;
    AiCliSettings.State updated = settings.getState();
    if (defaultCliBackendCombo != null) updated.defaultCliBackend = newBackend.id();
    if (agyPathInput != null) updated.agyPath = AiCliSettings.normalizeAgyPath(agyPathInput.field.getText());
    if (copilotPathInput != null) updated.copilotPath = AiCliSettings.normalizeAgyPath(copilotPathInput.field.getText());
    if (alwaysOpenNewTabBox != null) updated.alwaysOpenNewTab = alwaysOpenNewTabBox.isSelected();
    if (autoApproveBox != null) updated.autoApproveTools = autoApproveBox.isSelected();
    if (responseLanguageCombo != null) updated.responseLanguage = selectedResponseLanguage().id();
    if (syncBuiltinMcpBox != null) updated.syncBuiltinMcpConfig = newSyncEnabled;
    settings.applyState(updated);

    if (agyPathInput != null) agyPathInput.refreshAfterApply(settings);
    if (copilotPathInput != null) copilotPathInput.refreshAfterApply(settings);
    Project notificationProject = findNotificationProject();
    if (backendChanged || pathChanged) {
      AiCliAssistantService service = AiCliAssistantService.getInstance();
      if (service != null) {
        service.ensureBackendRegisteredAsync(notificationProject);
      }
    }
    if (builtinChanged || (newSyncEnabled && pathChanged)) {
      Application app = ApplicationManager.getApplication();
      if (app != null && !app.isDisposed()) {
        BuiltinMcpSyncService.getInstance().syncNowAsync(notificationProject);
      }
    }
  }

  private static @Nullable Project findNotificationProject() {
    try {
      IdeFrame frame = IdeFocusManager.getGlobalInstance().getLastFocusedFrame();
      Project focusedProject = frame != null ? frame.getProject() : null;
      if (focusedProject != null && !focusedProject.isDisposed() && !focusedProject.isDefault()) {
        return focusedProject;
      }
      for (Project open : ProjectManager.getInstance().getOpenProjects()) {
        if (!open.isDisposed() && !open.isDefault()) {
          return open;
        }
      }
    } catch (Exception ignored) {
    }
    return null;
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public void reset() {
    AiCliSettings settings = AiCliSettings.getInstance();
    if (defaultCliBackendCombo != null) defaultCliBackendCombo.setSelectedItem(settings.getDefaultCliBackend());
    if (agyPathInput != null) agyPathInput.reset(settings);
    if (copilotPathInput != null) copilotPathInput.reset(settings);
    if (alwaysOpenNewTabBox != null) alwaysOpenNewTabBox.setSelected(settings.isAlwaysOpenNewTab());
    if (autoApproveBox != null) autoApproveBox.setSelected(settings.isAutoApproveTools());
    if (responseLanguageCombo != null) responseLanguageCombo.setSelectedItem(settings.getResponseLanguage());
    if (syncBuiltinMcpBox != null) syncBuiltinMcpBox.setSelected(settings.isSyncBuiltinMcpConfig());
    updateShortcutLabel();
    if (compatibilityPanel != null) {
      compatibilityPanel.refreshAsync();
    }
  }

  private static String buildPathHintHtml(
      String configured,
      @Nullable String invalidReason,
      @Nullable String detected,
      String searchScope
  ) {
    String detectedSuffix = detected != null
        ? " (auto-detected: <code>" + StringUtil.escapeXmlEntities(detected) + "</code>)"
        : "";
    if (!configured.isEmpty()) {
      if (invalidReason != null) {
        return "<b>Configured path is invalid</b> (" + StringUtil.escapeXmlEntities(invalidReason)
            + "). Update it or clear the field to auto-detect" + detectedSuffix + ".";
      }
      return "Using configured path. Leave blank to auto-detect" + detectedSuffix + ".";
    }
    return detected != null
        ? "Leave blank to auto-detect. Detected: <code>" + StringUtil.escapeXmlEntities(detected) + "</code>"
        : "Leave blank to auto-detect from " + searchScope + " (not found).";
  }

  private static String cliSearchScope(@NotNull AiCliSettings.AiCliBackend backend) {
    if (AiCliSettings.isWindows()) {
      return backend == AiCliBackend.COPILOT
          ? "<code>PATH</code>, <code>~/.local/bin</code>, <code>%APPDATA%\\npm</code>, or JetBrains' Copilot CLI shim (<code>%LOCALAPPDATA%\\github-copilot\\…</code>)"
          : "<code>PATH</code>, <code>~/.local/bin</code>, or <code>%APPDATA%\\npm</code>";
    }
    return "<code>PATH</code>, <code>~/.local/bin</code>, <code>~/.volta/bin</code>, <code>~/.npm-global/bin</code>, <code>/opt/homebrew/bin</code>, or <code>/usr/local/bin</code>";
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public void disposeUIResources() {
    if (uiDisposable != null) {
      Disposer.dispose(uiDisposable);
      uiDisposable = null;
    }
    defaultCliBackendCombo = null;
    agyPathInput = null;
    copilotPathInput = null;
    alwaysOpenNewTabBox = null;
    autoApproveBox = null;
    responseLanguageCombo = null;
    syncBuiltinMcpBox = null;
    shortcutValueLabel = null;
    compatibilityPanel = null;
  }

  private static @NotNull CompatibilitySnapshot collectCompatibilitySnapshot() {
    JetBrainsMcpChecker.ReflectionDiagnostics mcp = JetBrainsMcpChecker.inspectDiagnostics();
    VcsPlatformBridge vcsBridge = VcsPlatformBridge.getInstance();
    VcsPlatformBridge.ReflectionDiagnostics vcs = vcsBridge != null ? vcsBridge.checkReflectionDiagnostics() : null;
    ConsoleWrapperReflector.ConsoleWrapperDiagnostics console = ConsoleWrapperReflector.diagnostics();
    return evaluateCompatibility(mcp, vcs, console);
  }

  /**
   * Evaluates reflection diagnostics from the MCP, VCS, and console-wrapper subsystems into
   * user-facing rows and an overall issue count for the Settings panel.
   *
   * @param mcp     built-in JetBrains MCP server reflection diagnostics
   * @param vcs     optional VCS UI field reflection diagnostics, or {@code null} if VCS is unavailable
   * @param console runtime {@code ExecutionConsole} wrapper observation snapshot
   * @return evaluated compatibility snapshot
   */
  static @NotNull CompatibilitySnapshot evaluateCompatibility(
      @NotNull JetBrainsMcpChecker.ReflectionDiagnostics mcp,
      @Nullable VcsPlatformBridge.ReflectionDiagnostics vcs,
      @NotNull ConsoleWrapperReflector.ConsoleWrapperDiagnostics console
  ) {
    List<FeatureCheckRow> rows = new ArrayList<>(4);
    rows.add(evaluateMcpRow(mcp));
    rows.add(evaluateChangesBrowserRow(vcs));
    rows.add(evaluateCompareBranchesRow(vcs));
    rows.add(evaluateConsoleWrapperRow(console));
    int issues = 0;
    for (FeatureCheckRow row : rows) {
      if (row.health() == FeatureHealth.BROKEN || row.health() == FeatureHealth.DEGRADED) {
        issues++;
      }
    }
    return new CompatibilitySnapshot(List.copyOf(rows), issues > 0, issues);
  }

  private static @NotNull FeatureCheckRow evaluateMcpRow(@NotNull JetBrainsMcpChecker.ReflectionDiagnostics mcp) {
    String name = "Built-in JetBrains MCP sync";
    if (!mcp.pluginLoaded()) {
      return new FeatureCheckRow(
          name,
          FeatureHealth.UNAVAILABLE,
          "Optional JetBrains MCP Server plugin is not installed or is disabled.",
          "Plugin ID: " + JetBrainsMcpChecker.JETBRAINS_MCP_PLUGIN_ID
      );
    }
    if (!mcp.serviceClassResolved() && mcp.serviceLookupFailed()) {
      return new FeatureCheckRow(
          name,
          FeatureHealth.BROKEN,
          "Unavailable: could not resolve JetBrains' built-in MCP server class.",
          "Service class resolution failed (classloader unavailable or IDE shutting down): "
              + JetBrainsMcpChecker.JETBRAINS_MCP_SERVICE_CLASS
      );
    }
    if (!mcp.serviceClassResolved()) {
      return new FeatureCheckRow(
          name,
          FeatureHealth.BROKEN,
          "Unavailable: could not load JetBrains' built-in MCP server class.",
          "Class not found: " + JetBrainsMcpChecker.JETBRAINS_MCP_SERVICE_CLASS
      );
    }
    if (mcp.serviceLookupFailed()) {
      return new FeatureCheckRow(
          name,
          FeatureHealth.BROKEN,
          "Error: failed to obtain JetBrains' built-in MCP server service.",
          "Service lookup failed for " + JetBrainsMcpChecker.JETBRAINS_MCP_SERVICE_CLASS
      );
    }
    if (!mcp.serviceInstancePresent()) {
      return new FeatureCheckRow(
          name,
          FeatureHealth.BROKEN,
          "Unavailable: JetBrains' built-in MCP server service is not active yet.",
          "Application service instance unavailable: " + JetBrainsMcpChecker.JETBRAINS_MCP_SERVICE_CLASS
      );
    }
    if (!mcp.isRunningMethodResolved()) {
      return new FeatureCheckRow(
          name,
          FeatureHealth.BROKEN,
          "Unavailable: could not inspect JetBrains' built-in MCP server state.",
          "Missing or inaccessible: " + JetBrainsMcpChecker.JETBRAINS_MCP_SERVICE_CLASS + "#isRunning()"
      );
    }
    if (mcp.status() == JetBrainsMcpChecker.Status.UNKNOWN) {
      return new FeatureCheckRow(
          name,
          FeatureHealth.BROKEN,
          "Error: failed to read JetBrains' built-in MCP server status.",
          "McpServerService.isRunning() threw an error or returned a non-boolean value"
      );
    }
    if (!mcp.portMethodResolved() && !mcp.streamUrlMethodResolved()) {
      return new FeatureCheckRow(
          name,
          FeatureHealth.BROKEN,
          "Unavailable: cannot read JetBrains' built-in MCP server port or URL.",
          "Missing methods on McpServerService: getPort(), getServerStreamUrl()"
      );
    }
    if (mcp.status() == JetBrainsMcpChecker.Status.RUNNING
        && mcp.port() == null
        && (mcp.streamUrl() == null || mcp.streamUrl().isBlank())) {
      return new FeatureCheckRow(
          name,
          FeatureHealth.DEGRADED,
          "Partially working: JetBrains' built-in MCP server reports running, but returned no valid port or stream URL.",
          "McpServerService.isRunning() == true, but getPort() and getServerStreamUrl() returned null or invalid values"
      );
    }
    if (!mcp.portFlowMethodResolved()) {
      return new FeatureCheckRow(
          name,
          FeatureHealth.DEGRADED,
          "Partially working: port and URL sync work, but live port changes are not watched automatically.",
          "Optional method missing on McpServerService: getServerPortFlow()"
      );
    }
    List<String> resolvedNames = new ArrayList<>(4);
    resolvedNames.add("isRunning()");
    if (mcp.portMethodResolved()) {
      resolvedNames.add("getPort()");
    }
    if (mcp.streamUrlMethodResolved()) {
      resolvedNames.add("getServerStreamUrl()");
    }
    resolvedNames.add("getServerPortFlow()");
    String resolvedMethods = "Resolved on McpServerService: " + String.join(", ", resolvedNames);
    if (mcp.status() == JetBrainsMcpChecker.Status.SERVER_STOPPED) {
      return new FeatureCheckRow(
          name,
          FeatureHealth.OK,
          "Ready (JetBrains' built-in MCP server is currently stopped).",
          resolvedMethods
      );
    }
    String portNote = mcp.port() != null ? " on port " + mcp.port() : "";
    return new FeatureCheckRow(name, FeatureHealth.OK, "Working (active" + portNote + ").", resolvedMethods);
  }

  private static @NotNull FeatureCheckRow evaluateChangesBrowserRow(
      @Nullable VcsPlatformBridge.ReflectionDiagnostics vcs
  ) {
    String name = "Changes browser popup menu";
    if (vcs == null) {
      return new FeatureCheckRow(
          name,
          FeatureHealth.UNAVAILABLE,
          "VCS module is unavailable or disabled.",
          "Optional module com.intellij.modules.vcs is not active"
      );
    }
    return vcs.changesBrowserPopupGroupAvailable()
        ? new FeatureCheckRow(
        name,
        FeatureHealth.OK,
        "Working (Ask AI CLI menu can be added to dynamic Changes views).",
        "Resolved field: ChangesBrowserBase.myPopupMenuGroup (DefaultActionGroup)"
    )
        : new FeatureCheckRow(
        name,
        FeatureHealth.BROKEN,
        "Unavailable: dynamic Ask AI CLI menu injection in Changes views is disabled.",
        "Missing or incompatible field: ChangesBrowserBase.myPopupMenuGroup"
    );
  }

  private static @NotNull FeatureCheckRow evaluateCompareBranchesRow(
      @Nullable VcsPlatformBridge.ReflectionDiagnostics vcs
  ) {
    String name = "Compare Branches range";
    if (vcs == null) {
      return new FeatureCheckRow(
          name,
          FeatureHealth.UNAVAILABLE,
          "VCS module is unavailable or disabled.",
          "Optional module com.intellij.modules.vcs is not active"
      );
    }
    return vcs.compareBranchesRangeAvailable()
        ? new FeatureCheckRow(
        name,
        FeatureHealth.OK,
        "Working (branch range is auto-detected from Compare Branches).",
        "Resolved fields on CompareBranchesDiffPanel: myBranchName, myCurrentBranchName, myVcsSettings"
    )
        : new FeatureCheckRow(
        name,
        FeatureHealth.BROKEN,
        "Unavailable: branch range auto-detection in Compare Branches is disabled.",
        "Missing or incompatible fields on CompareBranchesDiffPanel: myBranchName, myCurrentBranchName, myVcsSettings"
    );
  }

  private static @NotNull FeatureCheckRow evaluateConsoleWrapperRow(
      @NotNull ConsoleWrapperReflector.ConsoleWrapperDiagnostics console
  ) {
    String name = "Services tool window consoles";
    if (console.invocationErrorCount() > 0) {
      String errCls = console.lastErrorClass() != null ? console.lastErrorClass() : "unknown wrapper";
      if (console.unwrappedMatchCount() > 0) {
        String matchCls = console.lastMatchedClass() != null ? console.lastMatchedClass() : "wrapper";
        return new FeatureCheckRow(
            name,
            FeatureHealth.DEGRADED,
            "Runtime error inspecting a console in Services (" + console.invocationErrorCount()
                + "x); other consoles unwrapped (" + console.unwrappedMatchCount() + "x).",
            "Failed getter on " + errCls + "; last unwrapped wrapper: " + matchCls + " (via getConsole / getConsoleView)"
        );
      }
      return new FeatureCheckRow(
          name,
          FeatureHealth.DEGRADED,
          "Runtime error while inspecting a console in Services (" + console.invocationErrorCount() + "x).",
          "Failed reflective getter invocation on " + errCls + " (getConsole / getConsoleView)"
      );
    }
    if (console.unwrappedMatchCount() > 0) {
      String cls = console.lastMatchedClass() != null ? console.lastMatchedClass() : "wrapper";
      return new FeatureCheckRow(
          name,
          FeatureHealth.OK,
          "Working at runtime (unwrapped a console in Services " + console.unwrappedMatchCount() + "x).",
          "Last unwrapped wrapper class: " + cls + " (via getConsole / getConsoleView)"
      );
    }
    return new FeatureCheckRow(
        name,
        FeatureHealth.RUNTIME_ONLY,
        "Verified on demand when using Ask AI CLI from a console in the Services tool window.",
        "Probes getConsole() / getConsoleView() on ExecutionConsole wrappers at runtime"
    );
  }

  private static @NotNull Icon iconForHealth(@NotNull FeatureHealth health) {
    return switch (health) {
      case OK -> AllIcons.General.InspectionsOK;
      case DEGRADED -> AllIcons.General.Warning;
      case BROKEN -> AllIcons.General.Error;
      case UNAVAILABLE, RUNTIME_ONLY -> AllIcons.General.Information;
    };
  }

  private @NotNull AiCliSettings.AiCliBackend selectedDefaultCliBackend() {
    if (defaultCliBackendCombo != null && defaultCliBackendCombo.getSelectedItem() instanceof AiCliBackend backend) {
      return backend;
    }
    return AiCliBackend.ANTIGRAVITY;
  }

  private @NotNull ResponseLanguage selectedResponseLanguage() {
    if (responseLanguageCombo != null && responseLanguageCombo.getSelectedItem() instanceof ResponseLanguage lang) {
      return lang;
    }
    return ResponseLanguage.AUTO;
  }

  private void subscribeKeymapUpdates() {
    Application app = ApplicationManager.getApplication();
    if (app == null || app.isDisposed() || uiDisposable == null) {
      return;
    }
    app.getMessageBus().connect(uiDisposable).subscribe(KeymapManagerListener.TOPIC, new KeymapManagerListener() {
      @Override
      public void activeKeymapChanged(@Nullable Keymap keymap) {
        refreshShortcutLabelOnEdt();
      }

      @Override
      public void shortcutChanged(@NotNull Keymap keymap, @NotNull String actionId, boolean fromSettings) {
        refreshShortcutLabelOnEdt();
      }

      @Override
      public void shortcutsChanged(@NotNull Keymap keymap, @NotNull Collection<String> actionIds, boolean fromSettings) {
        refreshShortcutLabelOnEdt();
      }
    });
  }

  private void refreshShortcutLabelOnEdt() {
    Application app = ApplicationManager.getApplication();
    if (app == null || app.isDisposed()) {
      return;
    }
    if (app.isDispatchThread()) {
      updateShortcutLabel();
    } else {
      invokeLaterIfActive(app, this::updateShortcutLabel);
    }
  }

  private void updateShortcutLabel() {
    if (shortcutValueLabel != null) {
      shortcutValueLabel.setText(wrapHtml(StringUtil.escapeXmlEntities(currentShortcutText())));
    }
  }

  private String currentShortcutText() {
    Map<String, String> shortcutsByLabel = new LinkedHashMap<>();
    for (ShortcutAction action : SHORTCUT_ACTIONS) {
      String text = KeymapUtil.getFirstKeyboardShortcutText(action.id());
      if (!text.isBlank()) {
        shortcutsByLabel.put(action.label(), text);
      }
    }
    return formatShortcutSummary(shortcutsByLabel);
  }

  /**
   * Formats configured action shortcuts into a concise single-line summary for the settings panel.
   *
   * @param shortcutsByLabel ordered map from action label to formatted shortcut string
   * @return formatted shortcut summary, or {@code "Not set"} when empty
   */
  static @NotNull String formatShortcutSummary(@NotNull Map<String, String> shortcutsByLabel) {
    if (shortcutsByLabel.isEmpty()) {
      return "Not set";
    }
    if (shortcutsByLabel.size() == 1 && shortcutsByLabel.containsKey(PRIMARY_SHORTCUT_LABEL)) {
      return shortcutsByLabel.get(PRIMARY_SHORTCUT_LABEL);
    }
    StringBuilder sb = new StringBuilder();
    for (Map.Entry<String, String> entry : shortcutsByLabel.entrySet()) {
      if (!sb.isEmpty()) {
        sb.append(", ");
      }
      sb.append(entry.getKey()).append(": ").append(entry.getValue());
    }
    return sb.toString();
  }

  private static JBLabel wrappingHint(String html) {
    return wrappingHint(html, HINT_WRAP_WIDTH);
  }

  private static JBLabel wrappingHint(String html, int wrapWidth) {
    JBLabel label = new JBLabel(wrapHtml(html, wrapWidth));
    label.setForeground(JBUI.CurrentTheme.ContextHelp.FOREGROUND);
    return label;
  }

  private static String wrapHtml(String html) {
    return wrapHtml(html, HINT_WRAP_WIDTH);
  }

  private static String wrapHtml(String html, int wrapWidth) {
    // Fixed HiDPI-scaled body width prevents HTML labels from stretching the form layout horizontally.
    return "<html><body style='width:" + JBUI.scale(wrapWidth) + "px'>" + html + "</body></html>";
  }
}
