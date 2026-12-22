package org.xutil.aicli.service;

import com.intellij.openapi.*;
import com.intellij.openapi.application.*;
import com.intellij.openapi.components.*;
import com.intellij.openapi.diagnostic.*;
import com.intellij.openapi.project.*;
import kotlin.*;
import kotlin.coroutines.*;
import kotlinx.coroutines.*;
import kotlinx.coroutines.flow.*;
import org.jetbrains.annotations.*;
import org.xutil.aicli.service.JetBrainsMcpChecker.*;
import org.xutil.aicli.service.McpConfigRegistry.*;
import org.xutil.aicli.settings.*;
import org.xutil.aicli.settings.AiCliSettings.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.*;
import java.util.function.*;

/**
 * Application service that keeps the IDE's built-in JetBrains MCP server entry synchronized with
 * its active port in {@code ~/.gemini/config/mcp_config.json} and {@code ~/.copilot/mcp-config.json},
 * and removes plain entries on close.
 */
@Service(Service.Level.APP)
public final class BuiltinMcpSyncService implements Disposable {

  private static final Logger LOG = Logger.getInstance(BuiltinMcpSyncService.class);

  private final McpConfigRegistry configRegistry;
  private final McpConfigRegistry copilotConfigRegistry;
  private final ExecutorService executor;
  private final CoroutineScope coroutineScope;
  private final ReentrantLock syncLock = new ReentrantLock();
  private final AtomicBoolean disposed = new AtomicBoolean(false);
  private final AtomicBoolean appClosing = new AtomicBoolean(false);
  private final AtomicBoolean portFlowSubscribed = new AtomicBoolean(false);
  private final AtomicBoolean syncPending = new AtomicBoolean(false);
  private final AtomicBoolean warnedFailure = new AtomicBoolean(false);
  private final AtomicBoolean warnedCopilotFailure = new AtomicBoolean(false);
  private final AtomicReference<@Nullable Status> lastInspectedStatus = new AtomicReference<>();
  private final AtomicReference<@Nullable String> lastRegisteredServerKey = new AtomicReference<>();
  private final AtomicReference<@Nullable String> lastRegisteredCopilotServerKey = new AtomicReference<>();
  private final AtomicReference<@Nullable Project> pendingProject = new AtomicReference<>();

  /**
   * Creates the application service and tracks IDE shutdown lifecycle events.
   */
  public BuiltinMcpSyncService() {
    this.configRegistry = new McpConfigRegistry(McpConfigRegistry.defaultGeminiDir(), ConfigFormat.GEMINI);
    this.copilotConfigRegistry = new McpConfigRegistry(McpConfigRegistry.defaultCopilotDir(), ConfigFormat.COPILOT);
    this.executor = Executors.newThreadPerTaskExecutor(
        Thread.ofVirtual().name("ai-cli-builtin-mcp-sync-", 1).factory()
    );
    this.coroutineScope = CoroutineScopeKt.CoroutineScope(
        SupervisorKt.SupervisorJob(null).plus(Dispatchers.getIO())
    );
    AiCliAssistantService.trackAppClosing(this, appClosing);
  }

  /**
   * Returns the application-level {@link BuiltinMcpSyncService} instance.
   *
   * @return service instance
   */
  public static BuiltinMcpSyncService getInstance() {
    return ApplicationManager.getApplication().getService(BuiltinMcpSyncService.class);
  }

  /**
   * Asynchronously subscribes to the built-in MCP server's port flow (if available) and performs
   * an immediate configuration sync.
   *
   * @param project optional project for surfacing one-time registration error notifications
   */
  public void ensureSubscribedAndSyncAsync(@Nullable Project project) {
    submitTask(() -> {
      if (disposed.get()) return;
      try {
        syncNow(project);
      } catch (RuntimeException e) {
        if (e instanceof ControlFlowException) {
          LOG.debug("Built-in MCP subscription/sync cancelled", e);
          return;
        }
        throw e;
      }
    });
  }

  /**
   * Schedules an asynchronous synchronization of the built-in MCP server config entry.
   *
   * @param project optional project for surfacing one-time registration error notifications
   */
  public void syncNowAsync(@Nullable Project project) {
    submitTask(() -> {
      try {
        syncNow(project);
      } catch (RuntimeException e) {
        if (e instanceof ControlFlowException) {
          LOG.debug("Built-in MCP sync cancelled", e);
          return;
        }
        throw e;
      }
    });
  }

  private void submitTask(@NotNull Runnable task) {
    AiCliAssistantService.executeIfActive(executor, disposed, task);
  }

  /**
   * Coalesces concurrent sync requests and updates {@code mcp_config.json} and
   * {@code mcp-config.json} with the current built-in JetBrains MCP server endpoint if sync is
   * enabled and the server is running.
   *
   * @param project optional project for surfacing one-time registration error notifications
   * @return the latest inspected {@link Status}, or {@code null} if disposed or interrupted
   */
  public @Nullable Status syncNow(@Nullable Project project) {
    if (disposed.get()) return null;
    if (project != null) {
      pendingProject.set(project);
    }
    syncPending.set(true);
    try {
      syncLock.lockInterruptibly();
    } catch (InterruptedException e) {
      if (disposed.get()) {
        pendingProject.set(null);
      }
      Thread.currentThread().interrupt();
      return null;
    }
    Status lastStatus = null;
    String attemptedGeminiKey = null;
    String attemptedCopilotKey = null;
    try {
      while (syncPending.getAndSet(false) && !disposed.get()) {
        Project targetProject = pendingProject.getAndSet(null);
        ServerSnapshot snapshot;
        try {
          snapshot = JetBrainsMcpChecker.inspect();
        } catch (RuntimeException e) {
          if (e instanceof ControlFlowException && disposed.get()) {
            pendingProject.set(null);
            return null;
          }
          throw e;
        }
        lastStatus = snapshot.status();
        lastInspectedStatus.set(lastStatus);
        ensureSubscribed(snapshot);
        if (disposed.get()) {
          pendingProject.set(null);
          return null;
        }

        AiCliSettings settings = AiCliSettings.getInstance();
        if (settings == null) {
          settings = new AiCliSettings();
        }
        AiCliBackend backend = settings.getDefaultCliBackend();
        String serverKey = AiCliSettings.defaultBuiltinMcpServerName(AiCliSettings.resolveProductCode());
        boolean syncEnabled = settings.isSyncBuiltinMcpConfig();
        if (disposed.get()) {
          pendingProject.set(null);
          return null;
        }
        boolean syncGemini = shouldSyncRegistry(backend, AiCliBackend.ANTIGRAVITY, configRegistry, settings);
        boolean syncCopilot = shouldSyncRegistry(backend, AiCliBackend.COPILOT, copilotConfigRegistry, settings);
        String streamUrl = snapshot.effectiveStreamUrl();
        boolean willWriteSnapshot = syncEnabled && snapshot.isRunning() && streamUrl != null && !streamUrl.isBlank();
        if (syncGemini && willWriteSnapshot) {
          attemptedGeminiKey = serverKey;
        }
        if (syncCopilot && willWriteSnapshot) {
          attemptedCopilotKey = serverKey;
        }
        RegisterOutcome outcome = syncGemini
            ? syncSnapshot(configRegistry, snapshot, syncEnabled, serverKey)
            : RegisterOutcome.SUCCESS;
        RegisterOutcome copilotOutcome = syncCopilot
            ? syncSnapshot(copilotConfigRegistry, snapshot, syncEnabled, serverKey)
            : RegisterOutcome.SUCCESS;
        boolean hasStreamUrl = streamUrl != null && !streamUrl.isBlank();
        if (!syncEnabled || snapshot.status() != Status.UNKNOWN) {
          if (syncGemini || lastRegisteredServerKey.get() != null) {
            outcome = reconcileRegisteredKeyWithOutcome(
                configRegistry,
                lastRegisteredServerKey,
                syncEnabled && syncGemini,
                snapshot.isRunning() && hasStreamUrl,
                outcome,
                serverKey,
                resolveCompanionOwnershipForShutdown()
            ).outcome();
            if (!syncEnabled || !syncGemini || !snapshot.isRunning() || !hasStreamUrl) {
              attemptedGeminiKey = null;
            }
          }
          if (syncCopilot || lastRegisteredCopilotServerKey.get() != null) {
            copilotOutcome = reconcileRegisteredKeyWithOutcome(
                copilotConfigRegistry,
                lastRegisteredCopilotServerKey,
                syncEnabled && syncCopilot,
                snapshot.isRunning() && hasStreamUrl,
                copilotOutcome,
                serverKey,
                resolveCopilotCompanionOwnershipForShutdown()
            ).outcome();
            if (!syncEnabled || !syncCopilot || !snapshot.isRunning() || !hasStreamUrl) {
              attemptedCopilotKey = null;
            }
          }
        }
        if (disposed.get()) {
          pendingProject.set(null);
          return null;
        }
        if (syncGemini || outcome != RegisterOutcome.SUCCESS) {
          handleOutcome(targetProject, configRegistry, outcome, shouldNotifyOutcome(backend, ConfigFormat.GEMINI));
        }
        if (syncCopilot || copilotOutcome != RegisterOutcome.SUCCESS) {
          handleOutcome(targetProject, copilotConfigRegistry, copilotOutcome, shouldNotifyOutcome(backend, ConfigFormat.COPILOT));
        }
      }
      if (lastStatus == null && !disposed.get()) {
        lastStatus = lastInspectedStatus.get();
      }
      return lastStatus;
    } finally {
      if (disposed.get()) {
        pendingProject.set(null);
        cleanupTrackedKeysOnDispose(attemptedGeminiKey, attemptedCopilotKey);
      }
      syncLock.unlock();

      // Re-dispatch if another sync was requested in the window between loop exit and unlock.
      if (syncPending.get() && !disposed.get()) {
        syncNowAsync(pendingProject.getAndSet(null));
      }
    }
  }

  /**
   * Tracks the active built-in server key and removes any previously registered plain entry when
   * synchronization is disabled or the built-in server stops mid-session.
   *
   * @param registry             config registry to update
   * @param lastRegisteredKeyRef holder tracking the last key registered in this session
   * @param syncEnabled          whether built-in MCP config sync is currently enabled
   * @param serverRunning        whether the built-in MCP server is currently running
   * @param outcome              result of the latest sync attempt
   * @param serverKey            target entry key under {@code mcpServers}
   * @return unregistered server key when removed, or {@code null}
   */
  static @Nullable String reconcileRegisteredKey(
      @NotNull McpConfigRegistry registry,
      @NotNull AtomicReference<@Nullable String> lastRegisteredKeyRef,
      boolean syncEnabled,
      boolean serverRunning,
      @NotNull RegisterOutcome outcome,
      @NotNull String serverKey
  ) {
    return reconcileRegisteredKey(registry, lastRegisteredKeyRef, syncEnabled, serverRunning, outcome, serverKey, null);
  }

  /**
   * Outcome of reconciling a session-tracked built-in server key, reporting both any removed key
   * and the effective {@link RegisterOutcome} (including unregister failures).
   *
   * @param unregisteredKey server key removed during reconciliation, or {@code null}
   * @param outcome         resulting {@link RegisterOutcome} (preserving unregister failures)
   */
  record ReconcileResult(@Nullable String unregisteredKey, @NotNull RegisterOutcome outcome) {
  }

  /**
   * Tracks the active built-in server key and removes any previously registered plain entry when
   * synchronization is disabled or the built-in server stops mid-session, preserving newer IDE
   * sessions via {@code ownership}.
   *
   * @param registry             config registry to update
   * @param lastRegisteredKeyRef holder tracking the last key registered in this session
   * @param syncEnabled          whether built-in MCP config sync is currently enabled
   * @param serverRunning        whether the built-in MCP server is currently running
   * @param outcome              result of the latest sync attempt
   * @param serverKey            target entry key under {@code mcpServers}
   * @param ownership            companion ownership metadata for reload guards, or {@code null}
   * @return unregistered server key when removed, or {@code null}
   */
  static @Nullable String reconcileRegisteredKey(
      @NotNull McpConfigRegistry registry,
      @NotNull AtomicReference<@Nullable String> lastRegisteredKeyRef,
      boolean syncEnabled,
      boolean serverRunning,
      @NotNull RegisterOutcome outcome,
      @NotNull String serverKey,
      @Nullable AiCliAssistantService.CompanionOwnership ownership
  ) {
    return reconcileRegisteredKeyWithOutcome(
        registry, lastRegisteredKeyRef, syncEnabled, serverRunning, outcome, serverKey, ownership
    ).unregisteredKey();
  }

  /**
   * Tracks the active built-in server key and removes any previously registered plain entry when
   * synchronization is disabled or the built-in server stops mid-session, preserving newer IDE
   * sessions via {@code ownership} and surfacing unregister errors in {@link ReconcileResult#outcome()}.
   *
   * @param registry             config registry to update
   * @param lastRegisteredKeyRef holder tracking the last key registered in this session
   * @param syncEnabled          whether built-in MCP config sync is currently enabled
   * @param serverRunning        whether the built-in MCP server is currently running
   * @param outcome              result of the latest sync attempt
   * @param serverKey            target entry key under {@code mcpServers}
   * @param ownership            companion ownership metadata for reload guards, or {@code null}
   * @return reconciliation outcome with optional unregistered key and effective status
   */
  static @NotNull ReconcileResult reconcileRegisteredKeyWithOutcome(
      @NotNull McpConfigRegistry registry,
      @NotNull AtomicReference<@Nullable String> lastRegisteredKeyRef,
      boolean syncEnabled,
      boolean serverRunning,
      @NotNull RegisterOutcome outcome,
      @NotNull String serverKey,
      @Nullable AiCliAssistantService.CompanionOwnership ownership
  ) {
    if (!syncEnabled || !serverRunning) {
      String previousKey = lastRegisteredKeyRef.getAndSet(null);
      if (previousKey != null) {
        RegisterOutcome unregisterOutcome = unregisterPlain(registry, previousKey, ownership);
        if (unregisterOutcome != RegisterOutcome.SUCCESS) {
          lastRegisteredKeyRef.compareAndSet(null, previousKey);
          return new ReconcileResult(null, unregisterOutcome);
        }
      }
      return new ReconcileResult(previousKey, outcome);
    }
    if (outcome == RegisterOutcome.SUCCESS) {
      lastRegisteredKeyRef.set(serverKey);
    }
    return new ReconcileResult(null, outcome);
  }

  private static @NotNull RegisterOutcome unregisterPlain(
      @NotNull McpConfigRegistry registry,
      @NotNull String serverKey,
      @Nullable AiCliAssistantService.CompanionOwnership ownership
  ) {
    if (ownership != null) {
      return registry.unregisterBuiltinIfPlain(
          serverKey,
          ownership.entryName(),
          ownership.streamUrl(),
          ownership.bearerToken()
      );
    }
    return registry.unregisterBuiltinIfPlain(serverKey);
  }

  /**
   * Applies a single {@link ServerSnapshot} to {@code registry} when sync is enabled and the server
   * is running with a valid stream URL.
   *
   * @param registry    config registry to update
   * @param snapshot    inspected built-in server state
   * @param syncEnabled whether built-in MCP config sync is enabled
   * @param serverKey   target entry key under {@code mcpServers}
   * @return registration outcome ({@link RegisterOutcome#SUCCESS} when skipped)
   */
  static @NotNull RegisterOutcome syncSnapshot(
      @NotNull McpConfigRegistry registry,
      @NotNull ServerSnapshot snapshot,
      boolean syncEnabled,
      @NotNull String serverKey
  ) {
    if (!syncEnabled || !snapshot.isRunning()) {
      return RegisterOutcome.SUCCESS;
    }
    String streamUrl = snapshot.effectiveStreamUrl();
    if (streamUrl == null || streamUrl.isBlank()) {
      return RegisterOutcome.SUCCESS;
    }
    return registry.registerBuiltinMcpServer(serverKey, streamUrl);
  }

  private void ensureSubscribed(@NotNull ServerSnapshot snapshot) {
    if (disposed.get() || portFlowSubscribed.get()) {
      return;
    }
    Object rawFlow = snapshot.serverPortFlow();
    if (!(rawFlow instanceof kotlinx.coroutines.flow.Flow<?>)) {
      return;
    }
    if (!portFlowSubscribed.compareAndSet(false, true)) {
      return;
    }
    try {
      kotlinx.coroutines.flow.Flow<?> portFlow = (kotlinx.coroutines.flow.Flow<?>) rawFlow;
      AtomicReference<@Nullable Integer> lastNotifiedPort = new AtomicReference<>(snapshot.port());
      Job job = subscribePortFlow(portFlow, coroutineScope, port -> {
        if (disposed.get()) {
          return;
        }
        Integer prev = lastNotifiedPort.getAndSet(port);
        if (!Objects.equals(prev, port)) {
          syncNowAsync(null);
        }
      });
      job.invokeOnCompletion(cause -> {
        if (!disposed.get()) {
          portFlowSubscribed.set(false);
        }
        return Unit.INSTANCE;
      });
      LOG.info("Subscribed to JetBrains built-in MCP server port changes");
    } catch (Throwable t) {
      portFlowSubscribed.set(false);
      LOG.debug("Could not subscribe to JetBrains built-in MCP server port flow", t);
    }
  }

  /**
   * Launches a coroutine collecting {@code portFlow} in {@code scope} and forwarding
   * {@code Integer} or {@code null} emissions to {@code onPort} (ignoring other types).
   *
   * @param portFlow Kotlin flow expected to emit active {@link Integer} port numbers
   * @param scope    coroutine scope governing the subscription lifetime
   * @param onPort   callback invoked for each emitted port value
   * @return launched coroutine {@link Job}
   */
  static @NotNull Job subscribePortFlow(
      @NotNull kotlinx.coroutines.flow.Flow<?> portFlow,
      @NotNull CoroutineScope scope,
      @NotNull Consumer<@Nullable Integer> onPort
  ) {
    return FlowKt.launchIn(
        FlowKt.onEach(portFlow, (Object value, Continuation<? super Unit> cont) -> {
          if (value == null || value instanceof Integer) {
            onPort.accept((Integer) value);
          } else {
            LOG.debug("Ignoring unexpected port flow element type: " + value.getClass().getName());
          }
          return Unit.INSTANCE;
        }),
        scope
    );
  }

  /**
   * Returns whether {@code targetBackend}'s MCP config should be synchronized with JetBrains'
   * built-in MCP server (when {@code targetBackend} is the default, already has a config footprint, or
   * has a resolvable executable).
   *
   * @param defaultBackend configured default AI CLI backend
   * @param targetBackend  backend associated with {@code registry}
   * @param registry       MCP config registry to evaluate
   * @param settings       plugin settings instance
   * @return {@code true} if {@code registry} should be synchronized
   */
  static boolean shouldSyncRegistry(
      @NotNull AiCliBackend defaultBackend,
      @NotNull AiCliBackend targetBackend,
      @NotNull McpConfigRegistry registry,
      @NotNull AiCliSettings settings
  ) {
    return AiCliAssistantService.shouldRegisterBackend(targetBackend, defaultBackend, registry, settings);
  }

  /**
   * Returns whether built-in MCP sync errors for {@code registryFormat} should be surfaced as a
   * user notification for the configured {@code defaultBackend}.
   *
   * @param defaultBackend configured default AI CLI backend
   * @param registryFormat MCP config format whose outcome is being reported
   * @return {@code true} when {@code registryFormat} corresponds to {@code defaultBackend}
   */
  static boolean shouldNotifyOutcome(@NotNull AiCliBackend defaultBackend, @NotNull ConfigFormat registryFormat) {
    return defaultBackend == AiCliBackend.COPILOT
        ? registryFormat == ConfigFormat.COPILOT
        : registryFormat == ConfigFormat.GEMINI;
  }

  private void handleOutcome(
      @Nullable Project project,
      @NotNull McpConfigRegistry registry,
      @NotNull RegisterOutcome outcome,
      boolean notifyUser
  ) {
    AtomicBoolean flag = registry == copilotConfigRegistry ? warnedCopilotFailure : warnedFailure;
    if (outcome == RegisterOutcome.SUCCESS) {
      flag.set(false);
      return;
    }
    LOG.warn("Built-in MCP config alignment finished with outcome: " + outcome
        + " (" + registry.mcpConfigFile().getFileName() + ")");
    if (!notifyUser) {
      return;
    }
    if (project != null && !project.isDisposed() && flag.compareAndSet(false, true)) {
      AiCliNotifications.notifyRegisterOutcome(project, registry, outcome);
    }
  }

  /**
   * Unregisters the plain built-in MCP entry on shutdown when sync is enabled.
   *
   * @param registry    config registry to update
   * @param syncEnabled whether built-in MCP config sync is enabled
   * @param serverKey   entry key under {@code mcpServers}
   */
  static void cleanupOnShutdown(
      @NotNull McpConfigRegistry registry,
      boolean syncEnabled,
      @NotNull String serverKey
  ) {
    cleanupOnShutdown(registry, syncEnabled, serverKey, null);
  }

  /**
   * Unregisters the plain built-in MCP entry on shutdown when sync is enabled, guarding against
   * deleting entries owned by a newer session via {@code companionOwnership}.
   *
   * @param registry           config registry to update
   * @param syncEnabled        whether built-in MCP config sync is enabled
   * @param serverKey          entry key under {@code mcpServers}
   * @param companionOwnership companion session ownership metadata, or {@code null}
   */
  static void cleanupOnShutdown(
      @NotNull McpConfigRegistry registry,
      boolean syncEnabled,
      @NotNull String serverKey,
      @Nullable AiCliAssistantService.CompanionOwnership companionOwnership
  ) {
    if (!syncEnabled) {
      return;
    }
    if (companionOwnership != null) {
      registry.unregisterBuiltinIfPlain(
          serverKey,
          companionOwnership.entryName(),
          companionOwnership.streamUrl(),
          companionOwnership.bearerToken()
      );
    } else {
      registry.unregisterBuiltinIfPlain(serverKey);
    }
  }

  /**
   * Unregisters the plain built-in MCP entry on shutdown while temporarily clearing any thread
   * interruption flag so file locking succeeds after {@code executor.shutdownNow()}.
   *
   * @param registry    config registry to update
   * @param syncEnabled whether built-in MCP config sync is enabled
   * @param serverKey   entry key under {@code mcpServers}
   */
  static void cleanupOnShutdownIgnoringInterrupt(
      @NotNull McpConfigRegistry registry,
      boolean syncEnabled,
      @NotNull String serverKey
  ) {
    cleanupOnShutdownIgnoringInterrupt(registry, syncEnabled, serverKey, null);
  }

  /**
   * Unregisters the plain built-in MCP entry on shutdown while temporarily clearing any thread
   * interruption flag and guarding against newer sessions via {@code companionOwnership}.
   *
   * @param registry           config registry to update
   * @param syncEnabled        whether built-in MCP config sync is enabled
   * @param serverKey          entry key under {@code mcpServers}
   * @param companionOwnership companion session ownership metadata, or {@code null}
   */
  static void cleanupOnShutdownIgnoringInterrupt(
      @NotNull McpConfigRegistry registry,
      boolean syncEnabled,
      @NotNull String serverKey,
      @Nullable AiCliAssistantService.CompanionOwnership companionOwnership
  ) {
    AiCliAssistantService.runIgnoringInterrupt(() -> cleanupOnShutdown(registry, syncEnabled, serverKey, companionOwnership));
  }

  /**
   * Cancels port-flow subscriptions, stops the background executor, and removes any plain
   * built-in MCP entry created by this service.
   */
  @Override
  public void dispose() {
    if (!disposed.compareAndSet(false, true)) {
      return;
    }
    pendingProject.set(null);
    try {
      CoroutineScopeKt.cancel(coroutineScope, "BuiltinMcpSyncService disposed", null);
    } catch (Exception e) {
      LOG.debug("Failed to cancel BuiltinMcpSyncService coroutine scope", e);
    }
    try {
      executor.shutdownNow();
    } catch (Exception e) {
      LOG.debug("Failed to shut down BuiltinMcpSyncService executor", e);
    }
    AiCliAssistantService.runIgnoringInterrupt(() -> {
      long lockWaitMs = appClosing.get() ? (McpConfigRegistry.LOCK_TIMEOUT_MS * 2L + 2_000L) : 1_000L;
      boolean locked = false;
      try {
        locked = syncLock.tryLock(lockWaitMs, TimeUnit.MILLISECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      if (!locked) {
        // An active syncNow() holds syncLock and will run cleanupTrackedKeysOnDispose() before unlocking.
        LOG.warn("BuiltinMcpSyncService.dispose() timed out waiting for syncLock; deferring cleanup to active sync");
        return;
      }
      try {
        unregisterBuiltinOnDispose();
      } finally {
        syncLock.unlock();
      }
    });
  }

  private void cleanupTrackedKeysOnDispose(@Nullable String attemptedGeminiKey, @Nullable String attemptedCopilotKey) {
    cleanupTrackedKeysOnDispose(
        configRegistry,
        copilotConfigRegistry,
        lastRegisteredServerKey,
        lastRegisteredCopilotServerKey,
        attemptedGeminiKey,
        attemptedCopilotKey,
        resolveCompanionOwnershipForShutdown(),
        resolveCopilotCompanionOwnershipForShutdown()
    );
  }

  /**
   * Removes session-registered built-in MCP server entries on shutdown across Gemini and Copilot configs.
   *
   * @param geminiRegistry      Antigravity config registry
   * @param copilotRegistry     Copilot config registry
   * @param lastGeminiKeyRef    reference holding the last registered Gemini server key
   * @param lastCopilotKeyRef   reference holding the last registered Copilot server key
   * @param attemptedGeminiKey  fallback Gemini server key
   * @param attemptedCopilotKey fallback Copilot server key
   * @param geminiOwnership     active Gemini companion ownership metadata
   * @param copilotOwnership    active Copilot companion ownership metadata
   */
  static void cleanupTrackedKeysOnDispose(
      @NotNull McpConfigRegistry geminiRegistry,
      @NotNull McpConfigRegistry copilotRegistry,
      @NotNull AtomicReference<@Nullable String> lastGeminiKeyRef,
      @NotNull AtomicReference<@Nullable String> lastCopilotKeyRef,
      @Nullable String attemptedGeminiKey,
      @Nullable String attemptedCopilotKey,
      @Nullable AiCliAssistantService.CompanionOwnership geminiOwnership,
      @Nullable AiCliAssistantService.CompanionOwnership copilotOwnership
  ) {
    String prevKey = lastGeminiKeyRef.getAndSet(null);
    String prevCopilotKey = lastCopilotKeyRef.getAndSet(null);
    String geminiKey = (prevKey != null && !prevKey.isBlank()) ? prevKey : attemptedGeminiKey;
    String copilotKey = (prevCopilotKey != null && !prevCopilotKey.isBlank()) ? prevCopilotKey : attemptedCopilotKey;
    if (geminiKey != null && !geminiKey.isBlank()) {
      try {
        cleanupOnShutdownIgnoringInterrupt(geminiRegistry, true, geminiKey, geminiOwnership);
      } catch (Exception e) {
        LOG.warn("Failed to unregister built-in MCP entry '" + geminiKey + "' during disposal cleanup", e);
      }
    }
    if (copilotKey != null && !copilotKey.isBlank()) {
      try {
        cleanupOnShutdownIgnoringInterrupt(copilotRegistry, true, copilotKey, copilotOwnership);
      } catch (Exception e) {
        LOG.warn("Failed to unregister built-in MCP entry '" + copilotKey + "' during disposal cleanup", e);
      }
    }
  }

  private void unregisterBuiltinOnDispose() {
    String previousKey = lastRegisteredServerKey.getAndSet(null);
    String previousCopilotKey = lastRegisteredCopilotServerKey.getAndSet(null);
    if ((previousKey == null || previousKey.isBlank())
        && (previousCopilotKey == null || previousCopilotKey.isBlank())) {
      return;
    }
    String serverKey = (previousKey != null && !previousKey.isBlank()) ? previousKey : null;
    String copilotServerKey = (previousCopilotKey != null && !previousCopilotKey.isBlank()) ? previousCopilotKey : null;
    final AiCliAssistantService.CompanionOwnership ownership = resolveCompanionOwnershipForShutdown();
    final AiCliAssistantService.CompanionOwnership copilotOwnership = resolveCopilotCompanionOwnershipForShutdown();
    AiCliAssistantService.runDisposeTask(appClosing.get(), "ai-cli-builtin-unregister", () -> {
      if (serverKey != null) {
        try {
          cleanupOnShutdownIgnoringInterrupt(configRegistry, true, serverKey, ownership);
        } catch (Exception e) {
          LOG.warn("Failed to unregister built-in MCP entry '" + serverKey + "' from mcp_config.json", e);
        }
      }
      if (copilotServerKey != null) {
        try {
          cleanupOnShutdownIgnoringInterrupt(copilotConfigRegistry, true, copilotServerKey, copilotOwnership);
        } catch (Exception e) {
          LOG.warn("Failed to unregister built-in MCP entry '" + copilotServerKey + "' from mcp-config.json", e);
        }
      }
    });
  }

  private static @NotNull AiCliAssistantService.CompanionOwnership resolveCompanionOwnershipForShutdown() {
    AiCliAssistantService.CompanionOwnership companion = AiCliAssistantService.currentCompanionOwnership();
    if (companion != null) {
      return companion;
    }
    String fallbackEntry = AiCliSettings.defaultAssistantMcpServerName(AiCliSettings.resolveProductCode());
    return new AiCliAssistantService.CompanionOwnership(fallbackEntry, null, null);
  }

  private static @NotNull AiCliAssistantService.CompanionOwnership resolveCopilotCompanionOwnershipForShutdown() {
    AiCliAssistantService.CompanionOwnership companion = AiCliAssistantService.currentCopilotCompanionOwnership();
    if (companion != null) {
      return companion;
    }
    String fallbackEntry = AiCliSettings.defaultCopilotMcpServerName(AiCliSettings.resolveProductCode());
    return new AiCliAssistantService.CompanionOwnership(fallbackEntry, null, null);
  }
}
