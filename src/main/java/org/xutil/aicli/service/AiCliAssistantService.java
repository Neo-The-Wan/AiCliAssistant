package org.xutil.aicli.service;

import com.intellij.ide.*;
import com.intellij.ide.plugins.*;
import com.intellij.openapi.*;
import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.actionSystem.ex.*;
import com.intellij.openapi.application.*;
import com.intellij.openapi.components.*;
import com.intellij.openapi.diagnostic.*;
import com.intellij.openapi.project.*;
import com.intellij.openapi.util.*;
import com.intellij.serviceContainer.*;
import org.jetbrains.annotations.*;
import org.xutil.aicli.action.*;
import org.xutil.aicli.service.McpConfigRegistry.*;
import org.xutil.aicli.service.tools.*;
import org.xutil.aicli.settings.*;
import org.xutil.aicli.settings.AiCliSettings.*;

import java.awt.*;
import java.awt.event.*;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Core application service hosting the loopback MCP server, registering this IDE in
 * {@code ~/.gemini/config/mcp_config.json} and {@code ~/.copilot/mcp-config.json}, and launching
 * {@code agy} or {@code copilot} terminal sessions.
 */
@Service(Service.Level.APP)
public final class AiCliAssistantService implements Disposable {

  /**
   * Snapshot of the companion MCP entry key, URL, and bearer token registered by an
   * {@link AiCliAssistantService} instance so shutdown cleanup avoids deleting a newer session's entry.
   *
   * @param entryName   key under {@code mcpServers}
   * @param streamUrl   bound loopback MCP endpoint URL, or {@code null} before server startup
   * @param bearerToken per-session bearer token, or {@code null} if auth is disabled
   */
  record CompanionOwnership(
      @NotNull String entryName,
      @Nullable String streamUrl,
      @Nullable String bearerToken
  ) {
  }

  private static final Logger LOG = Logger.getInstance(AiCliAssistantService.class);
  private static final String VERSION_RESOURCE = "/META-INF/ai-cli-assistant-version.properties";
  private static final long SPAWN_DEBOUNCE_NANOS = TimeUnit.MILLISECONDS.toNanos(1000L);
  /**
   * Maximum time in milliseconds to wait for startup MCP server and config initialization.
   */
  // Startup registers both Antigravity and Copilot configs sequentially, each bounded by LOCK_TIMEOUT_MS.
  static final long INIT_TIMEOUT_MS = 2 * McpConfigRegistry.LOCK_TIMEOUT_MS + 1000L;

  private static final String PLUGIN_VERSION = loadPluginVersion();
  private static final SecureRandom SECURE_RANDOM = new SecureRandom();
  private static final AtomicReference<@Nullable CompanionOwnership> LATEST_COMPANION = new AtomicReference<>();
  private static final AtomicReference<@Nullable CompanionOwnership> LATEST_COPILOT_COMPANION = new AtomicReference<>();

  private final ExecutorService executor;
  private final String productCode;
  private final McpConfigRegistry configRegistry;
  private final McpConfigRegistry copilotConfigRegistry;
  private final CompletableFuture<Void> initFuture;
  private final Object registerRetryLock = new Object();
  private final Object listenerLock = new Object();

  private final AtomicBoolean disposed = new AtomicBoolean(false);
  private final AtomicBoolean appClosing = new AtomicBoolean(false);
  private final AtomicBoolean popupListenersRegistered = new AtomicBoolean(false);
  private final AtomicBoolean warnedMcpInactive = new AtomicBoolean(false);
  private final EnumMap<AiCliBackend, AtomicBoolean> warnedRegisterFailures = createBackendFlags();
  private final AtomicLong lastSpawnTimeNanos = new AtomicLong(System.nanoTime() - SPAWN_DEBOUNCE_NANOS);

  private volatile McpJsonRpcServer mcpServer;
  private volatile @Nullable AWTEventListener registeredAwtWindowListener;
  private volatile String activeStreamUrl;
  private volatile String activeSessionToken;
  private volatile String initFailureReason;
  private volatile RegisterOutcome initRegisterOutcome = RegisterOutcome.SUCCESS;
  private volatile RegisterOutcome initCopilotRegisterOutcome = RegisterOutcome.SUCCESS;

  /**
   * Initializes the virtual-thread executor, registers lifecycle listeners, and starts the
   * loopback MCP server asynchronously.
   */
  public AiCliAssistantService() {
    this.executor = Executors.newThreadPerTaskExecutor(
        Thread.ofVirtual().name("ai-cli-assistant-", 1).factory()
    );

    this.productCode = AiCliSettings.resolveProductCode();
    this.configRegistry = new McpConfigRegistry(McpConfigRegistry.defaultGeminiDir(), productCode, ConfigFormat.GEMINI);
    this.copilotConfigRegistry = new McpConfigRegistry(McpConfigRegistry.defaultCopilotDir(), productCode, ConfigFormat.COPILOT);
    trackAppClosing(this, appClosing);
    this.initFuture = CompletableFuture.runAsync(this::initialize, executor);
  }

  private static EnumMap<AiCliBackend, AtomicBoolean> createBackendFlags() {
    EnumMap<AiCliBackend, AtomicBoolean> map = new EnumMap<>(AiCliBackend.class);
    for (AiCliBackend b : AiCliBackend.values()) {
      map.put(b, new AtomicBoolean(false));
    }
    return map;
  }

  /**
   * Subscribes to {@link AppLifecycleListener#TOPIC} so {@code appClosing} is flagged before
   * application services are disposed.
   *
   * @param parent     disposable owning the message bus connection
   * @param appClosing flag set to {@code true} when IDE shutdown begins
   */
  static void trackAppClosing(@NotNull Disposable parent, @NotNull AtomicBoolean appClosing) {
    Application app = ApplicationManager.getApplication();
    if (app != null) {
      app.getMessageBus().connect(parent).subscribe(AppLifecycleListener.TOPIC, new AppLifecycleListener() {
        @Override
        public void appClosing() {
          appClosing.set(true);
        }

        @Override
        public void appWillBeClosed(boolean isRestart) {
          appClosing.set(true);
        }
      });
    }
  }

  /**
   * Submits {@code task} to {@code executor} only if {@code disposed} is {@code false},
   * suppressing {@link RejectedExecutionException} caused by concurrent disposal.
   *
   * @param executor target executor service
   * @param disposed disposal flag checked before and on rejection
   * @param task     work item to execute
   */
  static void executeIfActive(
      @NotNull ExecutorService executor,
      @NotNull AtomicBoolean disposed,
      @NotNull Runnable task
  ) {
    if (disposed.get()) return;
    try {
      executor.execute(task);
    } catch (RejectedExecutionException e) {
      if (!disposed.get()) {
        throw e;
      }
    }
  }

  /**
   * Closes {@code server} and removes this IDE's companion MCP entry when {@code disposed}
   * became {@code true} concurrently with startup, clearing any interrupt flag from
   * {@code executor.shutdownNow()} so unregistration can acquire the config lock reliably.
   *
   * @param disposed disposal flag
   * @param server   started MCP server to close if disposed
   * @param registry config registry whose entry should be cleaned up if disposed
   * @return {@code true} if disposed and cleanup ran
   */
  static boolean cleanupIfDisposed(
      @NotNull AtomicBoolean disposed,
      @NotNull Closeable server,
      @NotNull McpConfigRegistry registry
  ) {
    return cleanupIfDisposed(disposed, server, registry, null, null);
  }

  /**
   * Closes {@code server} and removes this IDE's companion MCP entry (matching
   * {@code expectedStreamUrl} and {@code expectedBearerToken} when {@code expectedStreamUrl} is
   * non-null, or unconditionally otherwise) when {@code disposed} became {@code true} concurrently
   * with startup.
   *
   * @param disposed            disposal flag
   * @param server              started MCP server to close if disposed
   * @param registry            config registry whose entry should be cleaned up if disposed
   * @param expectedStreamUrl   stream URL owned by the starting session, or {@code null}
   * @param expectedBearerToken bearer token owned by the starting session, or {@code null}
   * @return {@code true} if disposed and cleanup ran
   */
  static boolean cleanupIfDisposed(
      @NotNull AtomicBoolean disposed,
      @NotNull Closeable server,
      @NotNull McpConfigRegistry registry,
      @Nullable String expectedStreamUrl,
      @Nullable String expectedBearerToken
  ) {
    return cleanupIfDisposed(disposed, server, registry, null, expectedStreamUrl, expectedBearerToken);
  }

  /**
   * Closes {@code server} and removes this IDE's companion MCP entries from {@code registry} (and
   * optionally {@code copilotRegistry})—matching {@code expectedStreamUrl} and
   * {@code expectedBearerToken} when {@code expectedStreamUrl} is non-null, or unconditionally
   * otherwise—when {@code disposed} became {@code true} concurrently with startup.
   *
   * @param disposed            disposal flag
   * @param server              started MCP server to close if disposed
   * @param registry            primary Gemini config registry
   * @param copilotRegistry     optional Copilot config registry, or {@code null}
   * @param expectedStreamUrl   stream URL owned by the starting session, or {@code null}
   * @param expectedBearerToken bearer token owned by the starting session, or {@code null}
   * @return {@code true} if disposed and cleanup ran
   */
  static boolean cleanupIfDisposed(
      @NotNull AtomicBoolean disposed,
      @NotNull Closeable server,
      @NotNull McpConfigRegistry registry,
      @Nullable McpConfigRegistry copilotRegistry,
      @Nullable String expectedStreamUrl,
      @Nullable String expectedBearerToken
  ) {
    if (!disposed.get()) {
      return false;
    }
    try {
      server.close();
    } catch (IOException e) {
      LOG.debug("Failed to close MCP server during startup disposal cleanup", e);
    }
    runIgnoringInterrupt(() -> unregisterEntriesSafely(registry, copilotRegistry, expectedStreamUrl, expectedBearerToken));
    return true;
  }

  /**
   * Executes {@code action} while temporarily clearing the current thread's interrupt status,
   * restoring it afterward if it was set.
   *
   * @param action cleanup operation that needs interruptible locks or NIO operations to succeed
   */
  static void runIgnoringInterrupt(@NotNull Runnable action) {
    boolean wasInterrupted = Thread.interrupted();
    try {
      action.run();
    } finally {
      if (wasInterrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /**
   * Runs a cleanup task synchronously during IDE shutdown so config unregistration completes before
   * JVM exit, or asynchronously on a virtual thread during dynamic plugin unload.
   *
   * @param appClosing whether the IDE application is shutting down
   * @param threadName name of the virtual thread when run asynchronously
   * @param task       cleanup task to execute
   */
  static void runDisposeTask(boolean appClosing, @NotNull String threadName, @NotNull Runnable task) {
    Application app = ApplicationManager.getApplication();
    if (app != null && !appClosing) {
      Thread.ofVirtual().name(threadName).start(task);
    } else {
      task.run();
    }
  }

  /**
   * Returns the application-level {@link AiCliAssistantService} instance.
   *
   * @return service instance, or {@code null} if the application is unavailable or disposed
   */
  public static @Nullable AiCliAssistantService getInstance() {
    Application app = ApplicationManager.getApplication();
    return app != null && !app.isDisposed() ? app.getService(AiCliAssistantService.class) : null;
  }

  private static String loadPluginVersion() {
    try (InputStream stream = AiCliAssistantService.class.getResourceAsStream(VERSION_RESOURCE)) {
      if (stream != null) {
        Properties props = new Properties();
        props.load(stream);
        String val = props.getProperty("version");
        if (val != null && !val.isBlank()) {
          return val;
        }
      }
    } catch (Exception ignored) {
    }
    return "unknown";
  }

  private static String generateSessionToken() {
    byte[] bytes = new byte[32];
    SECURE_RANDOM.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  private void initialize() {
    if (disposed.get()) return;

    String sessionToken = generateSessionToken();
    McpJsonRpcServer server;
    try {
      server = new McpJsonRpcServer(
          "AI CLI Assistant",
          PLUGIN_VERSION,
          () -> IdeToolSchemas.buildServerInstructions(
              productCode,
              AiCliSettings.currentResponseLanguage()
          ),
          IdeToolSchemas.toolDefinitions(productCode),
          new IdeMcpTools(),
          executor,
          sessionToken
      );
      this.mcpServer = server;
      this.activeSessionToken = sessionToken;
      this.activeStreamUrl = server.getStreamUrl();
    } catch (Throwable e) {
      if (disposed.get()) {
        LOG.debug("MCP server startup aborted because service was disposed", e);
      } else {
        LOG.error("Failed to start MCP server", e);
        initFailureReason = "Could not start the MCP server on a local port (" + e.getClass().getSimpleName() + ").";
      }
      return;
    }

    if (cleanupIfDisposed(disposed, server, configRegistry, copilotConfigRegistry, activeStreamUrl, sessionToken)) {
      return;
    }

    if (configRegistry.mcpEntryName() != null) {
      LATEST_COMPANION.set(new CompanionOwnership(configRegistry.mcpEntryName(), activeStreamUrl, sessionToken));
    }
    if (copilotConfigRegistry.mcpEntryName() != null) {
      LATEST_COPILOT_COMPANION.set(
          new CompanionOwnership(copilotConfigRegistry.mcpEntryName(), activeStreamUrl, sessionToken)
      );
    }
    LOG.info("MCP server listening on " + server.getStreamUrl()
        + " (entries " + configRegistry.mcpEntryName() + " / " + copilotConfigRegistry.mcpEntryName() + ")");

    AiCliSettings settings = AiCliSettings.getInstance();
    if (settings == null) {
      settings = new AiCliSettings();
    }
    AiCliBackend backend = settings.getDefaultCliBackend();
    for (AiCliBackend targetBackend : AiCliBackend.values()) {
      McpConfigRegistry targetRegistry = registryForBackend(targetBackend);
      if (!shouldRegisterBackend(targetBackend, backend, targetRegistry, settings)) {
        continue;
      }
      synchronized (registerRetryLock) {
        if (disposed.get()) {
          cleanupIfDisposed(disposed, server, configRegistry, copilotConfigRegistry, activeStreamUrl, sessionToken);
          return;
        }
        registerBackendInternal(targetBackend, server.getStreamUrl(), sessionToken, targetBackend == backend);
      }
      if (cleanupIfDisposed(disposed, server, configRegistry, copilotConfigRegistry, activeStreamUrl, sessionToken)) {
        return;
      }
    }

    if (disposed.get()) {
      return;
    }

    try {
      BuiltinMcpSyncService.getInstance().ensureSubscribedAndSyncAsync(null);
    } catch (Throwable e) {
      LOG.warn("AiCliAssistantService: built-in MCP config sync initialization failed", e);
    }
  }

  private @NotNull RegisterOutcome registerBackendInternal(
      @NotNull AiCliSettings.AiCliBackend targetBackend,
      @NotNull String streamUrl,
      @Nullable String sessionToken,
      boolean notifyOnFailure
  ) {
    McpConfigRegistry registry = registryForBackend(targetBackend);
    try {
      RegisterOutcome outcome = registry.register(
          streamUrl,
          IdeToolSchemas.TOOL_NAMES,
          sessionToken
      );
      setOutcomeForBackend(targetBackend, outcome);
      if (outcome == RegisterOutcome.SUCCESS) {
        warnedFlagForBackend(targetBackend).set(false);
      } else if (notifyOnFailure && !disposed.get()) {
        notifyFirstOpenProjectIfNeeded(targetBackend, registry, outcome);
      } else {
        LOG.warn("AiCliAssistantService: " + targetBackend.executableName()
            + " MCP config registration finished with " + outcome);
      }
      return outcome;
    } catch (Throwable e) {
      setOutcomeForBackend(targetBackend, RegisterOutcome.WRITE_FAILED);
      if (!disposed.get()) {
        LOG.warn("AiCliAssistantService: register in " + registry.mcpConfigFile().getFileName() + " failed", e);
      }
      return RegisterOutcome.WRITE_FAILED;
    }
  }

  private static void unregisterEntriesSafely(
      @NotNull McpConfigRegistry primaryRegistry,
      @Nullable McpConfigRegistry copilotRegistry,
      @Nullable String expectedStreamUrl,
      @Nullable String expectedToken
  ) {
    try {
      if (expectedStreamUrl != null) {
        primaryRegistry.unregister(expectedStreamUrl, expectedToken);
      } else {
        primaryRegistry.unregister();
      }
    } catch (Exception e) {
      LOG.warn("Failed to unregister from mcp_config.json", e);
    }
    if (copilotRegistry != null) {
      try {
        if (expectedStreamUrl != null) {
          copilotRegistry.unregister(expectedStreamUrl, expectedToken);
        } else {
          copilotRegistry.unregister();
        }
      } catch (Exception e) {
        LOG.warn("Failed to unregister from Copilot mcp-config.json", e);
      }
    }
  }

  /**
   * Returns whether {@code targetBackend}'s MCP configuration should be registered/synchronized
   * automatically (because it is the configured default, already has a config file or base directory,
   * or has a resolvable executable).
   *
   * @param targetBackend  backend being evaluated
   * @param defaultBackend configured default backend in settings
   * @param registry       MCP config registry for {@code targetBackend}
   * @param settings       plugin settings instance
   * @return {@code true} if {@code targetBackend}'s MCP config should be written
   */
  static boolean shouldRegisterBackend(
      @NotNull AiCliBackend targetBackend,
      @NotNull AiCliBackend defaultBackend,
      @NotNull McpConfigRegistry registry,
      @NotNull AiCliSettings settings
  ) {
    return targetBackend == defaultBackend
        || Files.exists(registry.mcpConfigFile())
        || Files.isDirectory(registry.baseDir())
        || settings.resolveExecutable(targetBackend) instanceof AgyResolution.Found;
  }

  private static @NotNull AiCliSettings.AiCliBackend safeDefaultBackend() {
    try {
      AiCliSettings settings = AiCliSettings.getInstance();
      return settings != null ? settings.getDefaultCliBackend() : AiCliBackend.ANTIGRAVITY;
    } catch (Exception e) {
      return AiCliBackend.ANTIGRAVITY;
    }
  }

  /**
   * Ensures startup initialization has finished for {@code project}, surfacing any deferred MCP
   * config warning once and triggering built-in MCP synchronization.
   *
   * @param project newly opened or active IDE project
   */
  public void ensureReady(@NotNull Project project) {
    if (disposed.get() || project.isDisposed()) return;
    registerPopupOrderingListenersIfNeeded();
    submitTask(() -> {
      awaitInitialization();
      if (disposed.get() || project.isDisposed()) return;
      AiCliBackend backend = safeDefaultBackend();
      McpConfigRegistry activeRegistry = registryForBackend(backend);
      RegisterOutcome outcome = outcomeForBackend(backend);
      if (outcome != RegisterOutcome.SUCCESS && warnedFlagForBackend(backend).compareAndSet(false, true)) {
        AiCliNotifications.notifyRegisterOutcome(project, activeRegistry, outcome);
      }
      try {
        BuiltinMcpSyncService.getInstance().ensureSubscribedAndSyncAsync(project);
      } catch (Throwable e) {
        LOG.warn("AiCliAssistantService: built-in MCP config sync failed on project open", e);
      }
    });
  }

  /**
   * Re-synchronizes MCP configuration files when the user updates settings (for example switching
   * the default AI CLI backend or configuring an executable path).
   *
   * @param project optional open project for error notifications
   */
  public void ensureBackendRegisteredAsync(@Nullable Project project) {
    if (disposed.get()) return;
    submitTask(() -> {
      boolean initCompleted = awaitInitialization();
      if (!initCompleted || disposed.get() || activeStreamUrl == null) return;
      AiCliSettings settings = AiCliSettings.getInstance();
      if (settings == null) {
        settings = new AiCliSettings();
      }
      AiCliBackend defaultBackend = settings.getDefaultCliBackend();
      for (AiCliBackend targetBackend : AiCliBackend.values()) {
        McpConfigRegistry targetRegistry = registryForBackend(targetBackend);
        if (!shouldRegisterBackend(targetBackend, defaultBackend, targetRegistry, settings)) {
          continue;
        }
        synchronized (registerRetryLock) {
          if (disposed.get() || activeStreamUrl == null) return;
          RegisterOutcome outcome = registerBackendInternal(targetBackend, activeStreamUrl, activeSessionToken, false);
          if (disposed.get()) {
            unregisterOnDispose();
            return;
          }
          if (targetBackend == defaultBackend
              && outcome != RegisterOutcome.SUCCESS
              && project != null && !project.isDisposed()) {
            AiCliNotifications.notifyRegisterOutcome(project, targetRegistry, outcome);
          }
        }
      }
    });
  }

  private void registerPopupOrderingListenersIfNeeded() {
    Application app = ApplicationManager.getApplication();
    if (disposed.get() || Disposer.isDisposed(this) || app == null || app.isDisposed()
        || !popupListenersRegistered.compareAndSet(false, true)) {
      return;
    }
    try {
      app.getMessageBus().connect(this).subscribe(DynamicPluginListener.TOPIC, new DynamicPluginListener() {
        @Override
        public void pluginLoaded(@NotNull IdeaPluginDescriptor pluginDescriptor) {
          if (!disposed.get() && !app.isDisposed()) {
            invokeLaterIfActive(app, AskAiCliPopupPositioner::ensureLastInPopupMenus);
          }
        }
      });
    } catch (RuntimeException e) {
      popupListenersRegistered.set(false);
      if (disposed.get() || Disposer.isDisposed(this) || app.isDisposed()) {
        return;
      }
      throw e;
    }
    invokeLaterIfActive(app, () -> {
      if (disposed.get() || Disposer.isDisposed(this) || app.isDisposed()) {
        return;
      }
      synchronized (listenerLock) {
        if (disposed.get() || Disposer.isDisposed(this)) {
          return;
        }
        if (ActionManager.getInstance() instanceof ActionManagerEx actionManagerEx) {
          actionManagerEx.addActionPopupMenuListener(new ActionPopupMenuListener() {
            @Override
            public void actionPopupMenuCreated(@NotNull ActionPopupMenu menu) {
              if (!disposed.get()) {
                AskAiCliPopupPositioner.onActionPopupMenuCreated(menu);
              }
            }
          }, this);
        }
        if (!app.isHeadlessEnvironment() && registeredAwtWindowListener == null) {
          AWTEventListener windowListener = event -> {
            if (!disposed.get()
                && event instanceof WindowEvent windowEvent
                && windowEvent.getID() == WindowEvent.WINDOW_OPENED
                && (windowEvent.getWindow() instanceof Frame || windowEvent.getWindow() instanceof Dialog)) {
              AskAiCliPopupPositioner.attachToChangesBrowsersInTree(windowEvent.getWindow());
            }
          };
          Toolkit.getDefaultToolkit().addAWTEventListener(windowListener, AWTEvent.WINDOW_EVENT_MASK);
          registeredAwtWindowListener = windowListener;
        }
      }
    });
  }

  private static void invokeLaterIfActive(@NotNull Application app, @NotNull Runnable task) {
    invokeLaterIfActive(app, ModalityState.any(), task);
  }

  /**
   * Schedules {@code task} on the EDT under {@code modalityState} if {@code app} is not disposed,
   * suppressing shutdown races ({@link RejectedExecutionException} and {@link AlreadyDisposedException}).
   *
   * @param app           target IntelliJ application
   * @param modalityState EDT modality state for execution
   * @param task          runnable to invoke on the EDT
   */
  static void invokeLaterIfActive(
      @NotNull Application app,
      @NotNull ModalityState modalityState,
      @NotNull Runnable task
  ) {
    if (app.isDisposed()) {
      return;
    }
    try {
      app.invokeLater(task, modalityState);
    } catch (RejectedExecutionException | AlreadyDisposedException ignored) {
      // IDE is shutting down between isDisposed() and invokeLater().
    }
  }

  private McpConfigRegistry registryForBackend(@NotNull AiCliSettings.AiCliBackend backend) {
    return backend == AiCliBackend.COPILOT ? copilotConfigRegistry : configRegistry;
  }

  private RegisterOutcome outcomeForBackend(@NotNull AiCliSettings.AiCliBackend backend) {
    return backend == AiCliBackend.COPILOT ? initCopilotRegisterOutcome : initRegisterOutcome;
  }

  private void setOutcomeForBackend(@NotNull AiCliSettings.AiCliBackend backend, @NotNull RegisterOutcome outcome) {
    if (backend == AiCliBackend.COPILOT) {
      this.initCopilotRegisterOutcome = outcome;
    } else {
      this.initRegisterOutcome = outcome;
    }
  }

  private @NotNull AtomicBoolean warnedFlagForBackend(@NotNull AiCliSettings.AiCliBackend backend) {
    return warnedRegisterFailures.get(backend);
  }

  private void notifyFirstOpenProjectIfNeeded(
      @NotNull AiCliSettings.AiCliBackend targetBackend,
      @NotNull McpConfigRegistry registry,
      @NotNull RegisterOutcome outcome
  ) {
    try {
      for (Project open : ProjectManager.getInstance().getOpenProjects()) {
        if (!open.isDisposed() && !open.isDefault()) {
          if (warnedFlagForBackend(targetBackend).compareAndSet(false, true)) {
            AiCliNotifications.notifyRegisterOutcome(open, registry, outcome);
          }
          return;
        }
      }
    } catch (Throwable t) {
      LOG.debug("Could not surface MCP config registration warning on open project", t);
    }
  }

  /**
   * Verifies readiness, checks CLI binary availability and built-in MCP status, and opens
   * or focuses the configured default AI CLI terminal tab for {@code project}.
   *
   * @param project target IDE project
   */
  public void triggerNewTerminalSession(@NotNull Project project) {
    triggerNewTerminalSession(project, null);
  }

  /**
   * Verifies readiness, checks CLI binary availability and built-in MCP status, and opens
   * or focuses the AI CLI terminal tab for {@code project} using {@code backendOverride} or the
   * configured default backend when {@code null}.
   *
   * @param project         target IDE project
   * @param backendOverride explicit CLI backend to launch, or {@code null} for the configured default
   */
  public void triggerNewTerminalSession(@NotNull Project project, @Nullable AiCliBackend backendOverride) {
    launchOrSendPrompt(project, null, true, backendOverride);
  }

  /**
   * Verifies readiness and delivers {@code prompt} to an active {@code AI CLI} terminal tab
   * (or spawns a new interactive CLI session when none is running).
   *
   * @param project target IDE project
   * @param prompt  prompt text to deliver to the active CLI
   */
  public void askInTerminalSession(@NotNull Project project, @NotNull String prompt) {
    askInTerminalSession(project, prompt, null);
  }

  /**
   * Verifies readiness and delivers {@code prompt} to an active {@code AI CLI} terminal tab for
   * {@code backendOverride} (or spawns a new interactive CLI session when none is running).
   *
   * @param project         target IDE project
   * @param prompt          prompt text to deliver to the active CLI
   * @param backendOverride explicit CLI backend to target, or {@code null} for the configured default
   */
  public void askInTerminalSession(
      @NotNull Project project,
      @NotNull String prompt,
      @Nullable AiCliBackend backendOverride
  ) {
    String normalized = AiCliTerminalLauncher.normalizeSingleLinePrompt(prompt);
    if (normalized == null) {
      return;
    }
    launchOrSendPrompt(project, normalized, false, backendOverride);
  }

  private void launchOrSendPrompt(
      @NotNull Project project,
      @Nullable String prompt,
      boolean debounce,
      @Nullable AiCliBackend backendOverride
  ) {
    if (disposed.get() || project.isDisposed()) return;

    submitTask(() -> {
      boolean initCompleted = awaitInitialization();
      if (disposed.get() || project.isDisposed()) return;

      if (mcpServer == null || !initCompleted) {
        String detail = initFailureReason != null
            ? initFailureReason
            : (!initCompleted
            ? "Initialization did not finish before the startup timeout."
            : "Setup did not complete when the IDE started.");
        AiCliNotifications.notifyInitFailure(project, detail);
        return;
      }

      AiCliSettings settings = AiCliSettings.getInstance();
      if (settings == null) {
        settings = new AiCliSettings();
      }
      AiCliBackend backend = backendOverride != null ? backendOverride : settings.getDefaultCliBackend();
      McpConfigRegistry activeRegistry = registryForBackend(backend);
      if (activeStreamUrl != null) {
        boolean needsConfigInit = !activeRegistry.hasMatchingEntry(activeStreamUrl, activeSessionToken);
        if (outcomeForBackend(backend) != RegisterOutcome.SUCCESS || needsConfigInit) {
          synchronized (registerRetryLock) {
            if (disposed.get()) {
              return;
            }
            if (outcomeForBackend(backend) != RegisterOutcome.SUCCESS
                || !activeRegistry.hasMatchingEntry(activeStreamUrl, activeSessionToken)) {
              RegisterOutcome retryOutcome = registerBackendInternal(
                  backend, activeStreamUrl, activeSessionToken, false
              );
              if (disposed.get()) {
                unregisterOnDispose();
                return;
              }
              if (retryOutcome != RegisterOutcome.SUCCESS && warnedFlagForBackend(backend).compareAndSet(false, true)) {
                AiCliNotifications.notifyRegisterOutcome(project, activeRegistry, retryOutcome);
              }
            }
          }
        }
      }

      String executablePath;
      switch (settings.resolveExecutable(backend)) {
        case AgyResolution.Found(String resolvedPath, boolean configured) -> {
          executablePath = resolvedPath;
          LOG.info("launchOrSendPrompt: resolved " + backend.executableName() + " path = '"
              + executablePath + "' (configured=" + configured + ")");
        }
        case AgyResolution.InvalidConfiguredPath(String configuredPath, String reason) -> {
          LOG.warn("launchOrSendPrompt: configured " + backend.executableName()
              + " path is invalid ('" + configuredPath + "'): " + reason);
          AiCliNotifications.notifyInvalidConfiguredExecutable(project, backend, configuredPath, reason);
          return;
        }
        case AgyResolution.NotFound ignored -> {
          LOG.info("launchOrSendPrompt: " + backend.executableName() + " executable not found");
          AiCliNotifications.notifyMissingExecutable(project, backend);
          return;
        }
      }

      if (debounce && !acquireSpawnSlot()) {
        LOG.info("Suppressed duplicate terminal spawn");
        return;
      }

      JetBrainsMcpChecker.Status preInspectedStatus = null;
      try {
        preInspectedStatus = BuiltinMcpSyncService.getInstance().syncNow(project);
      } catch (Throwable e) {
        LOG.debug("Built-in MCP config sync before session launch failed", e);
      }
      if (disposed.get() || project.isDisposed()) {
        return;
      }

      AiCliNotifications.warnIfJetBrainsMcpInactive(project, warnedMcpInactive, backend, preInspectedStatus);

      boolean reuseTab = shouldReuseTab(prompt, settings.isAlwaysOpenNewTab());
      Application app = ApplicationManager.getApplication();
      if (app == null || app.isDisposed()) {
        return;
      }
      invokeLaterIfActive(app, ModalityState.defaultModalityState(), () -> {
        if (!disposed.get() && !project.isDisposed()) {
          AiCliTerminalLauncher.openOrSendPrompt(
              project,
              backend,
              executablePath,
              reuseTab,
              prompt,
              err -> AiCliNotifications.notifySpawnFailure(project, err)
          );
        }
      });
    });
  }

  /**
   * Determines whether terminal dispatch should reuse an open AI CLI tab rather than spawning a new one.
   *
   * @param prompt           optional prompt being injected ({@code null} for toolbar session open)
   * @param alwaysOpenNewTab user setting requiring a fresh tab on toolbar clicks
   * @return {@code true} if an active live tab should be reused
   */
  static boolean shouldReuseTab(@Nullable String prompt, boolean alwaysOpenNewTab) {
    return prompt != null || !alwaysOpenNewTab;
  }

  private void submitTask(@NotNull Runnable task) {
    executeIfActive(executor, disposed, task);
  }

  private boolean awaitInitialization() {
    try {
      initFuture.get(INIT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    } catch (TimeoutException e) {
      LOG.warn("Timed out waiting for AiCliAssistantService initialization", e);
      return false;
    } catch (Exception e) {
      LOG.debug("Waiting for initialization completed with exception", e);
      return false;
    }
  }

  private boolean acquireSpawnSlot() {
    long now = System.nanoTime();
    while (true) {
      long prev = lastSpawnTimeNanos.get();
      if (now - prev < SPAWN_DEBOUNCE_NANOS) {
        return false;
      }
      if (lastSpawnTimeNanos.compareAndSet(prev, now)) {
        return true;
      }
    }
  }

  /**
   * Closes the loopback MCP server, shuts down the virtual-thread executor, and removes this
   * IDE's companion entry from {@code mcp_config.json} and {@code mcp-config.json}.
   */
  @Override
  public void dispose() {
    if (!disposed.compareAndSet(false, true)) {
      return;
    }
    AWTEventListener awtListener;
    synchronized (listenerLock) {
      awtListener = registeredAwtWindowListener;
      registeredAwtWindowListener = null;
    }
    if (awtListener != null) {
      try {
        Toolkit.getDefaultToolkit().removeAWTEventListener(awtListener);
      } catch (Exception e) {
        LOG.debug("Failed to remove AWT window listener during dispose", e);
      }
    }
    LOG.info("Disposing AiCliAssistantService for IDE " + productCode);
    if (mcpServer != null) {
      mcpServer.close();
    }
    try {
      executor.shutdownNow();
    } catch (Exception e) {
      LOG.debug("executor.shutdownNow() failed during dispose", e);
    }
    // Wait for any in-flight registerBackendInternal holding registerRetryLock before removing entries.
    synchronized (registerRetryLock) {
      unregisterOnDispose();
    }
  }

  /**
   * Returns the latest Antigravity companion MCP entry ownership snapshot registered in this JVM.
   *
   * @return latest companion ownership snapshot, or {@code null} before registration
   */
  static @Nullable CompanionOwnership currentCompanionOwnership() {
    return LATEST_COMPANION.get();
  }

  /**
   * Returns the latest Copilot companion MCP entry ownership snapshot registered in this JVM.
   *
   * @return latest Copilot companion ownership snapshot, or {@code null} before registration
   */
  static @Nullable CompanionOwnership currentCopilotCompanionOwnership() {
    return LATEST_COPILOT_COMPANION.get();
  }

  private void unregisterOnDispose() {
    String ownedUrl = activeStreamUrl;
    String ownedToken = activeSessionToken;
    if (ownedUrl == null) {
      return;
    }
    runDisposeTask(appClosing.get(), "ai-cli-unregister-" + productCode, () ->
        runIgnoringInterrupt(() -> unregisterEntriesSafely(configRegistry, copilotConfigRegistry, ownedUrl, ownedToken))
    );
  }
}
