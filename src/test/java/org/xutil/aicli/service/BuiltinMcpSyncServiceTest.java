package org.xutil.aicli.service;

import com.google.gson.*;
import kotlinx.coroutines.*;
import kotlinx.coroutines.flow.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.*;
import org.xutil.aicli.service.JetBrainsMcpChecker.*;
import org.xutil.aicli.service.McpConfigRegistry.*;
import org.xutil.aicli.settings.*;
import org.xutil.aicli.settings.AiCliSettings.*;

import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link BuiltinMcpSyncService}.
 */
class BuiltinMcpSyncServiceTest {

  /**
   * Temporary Gemini config home directory injected by JUnit.
   */
  @TempDir
  Path geminiDir;

  /**
   * Verifies {@code cleanupOnShutdown} removes plain entries only when sync is enabled.
   *
   * @throws Exception if config serialization or I/O fails
   */
  @Test
  void cleanupOnShutdownRespectsSyncEnabledAndCustomEntries() throws Exception {
    McpConfigRegistry registry = new McpConfigRegistry(geminiDir);
    assertEquals(RegisterOutcome.SUCCESS,
        registry.registerBuiltinMcpServer("jetbrains-intellij", "http://127.0.0.1:64342/stream"));

    BuiltinMcpSyncService.cleanupOnShutdown(registry, false, "jetbrains-intellij");
    JsonObject stillPresent = JsonParser.parseString(Files.readString(registry.mcpConfigFile())).getAsJsonObject();
    assertTrue(stillPresent.getAsJsonObject("mcpServers").has("jetbrains-intellij"));

    BuiltinMcpSyncService.cleanupOnShutdown(registry, true, "jetbrains-intellij");
    JsonObject afterCleanup = JsonParser.parseString(Files.readString(registry.mcpConfigFile())).getAsJsonObject();
    assertFalse(afterCleanup.getAsJsonObject("mcpServers").has("jetbrains-intellij"));

    // Concurrent disposal via executor.shutdownNow() interrupts the worker thread; cleanup must still succeed.
    assertEquals(RegisterOutcome.SUCCESS,
        registry.registerBuiltinMcpServer("jetbrains-intellij", "http://127.0.0.1:64342/stream"));
    Thread.currentThread().interrupt();
    try {
      BuiltinMcpSyncService.cleanupOnShutdownIgnoringInterrupt(registry, true, "jetbrains-intellij");
      assertTrue(Thread.interrupted());
    } finally {
      Thread.interrupted();
    }
    JsonObject afterInterruptedCleanup = JsonParser.parseString(Files.readString(registry.mcpConfigFile())).getAsJsonObject();
    assertFalse(afterInterruptedCleanup.getAsJsonObject("mcpServers").has("jetbrains-intellij"));

    // Late dynamic-reload cleanup must NOT remove the built-in entry if a newer session's companion entry is present.
    McpConfigRegistry scoped = new McpConfigRegistry(geminiDir, "iu");
    assertEquals(RegisterOutcome.SUCCESS,
        scoped.register("http://127.0.0.1:52002/mcp", List.of(), "new-token"));
    assertEquals(RegisterOutcome.SUCCESS,
        scoped.registerBuiltinMcpServer("jetbrains-intellij", "http://127.0.0.1:64342/stream"));
    AiCliAssistantService.CompanionOwnership oldOwnership =
        new AiCliAssistantService.CompanionOwnership("jetbrains-intellij-aicli", "http://127.0.0.1:52001/mcp", "old-token");
    BuiltinMcpSyncService.cleanupOnShutdown(scoped, true, "jetbrains-intellij", oldOwnership);
    JsonObject preservedForNewSession = JsonParser.parseString(Files.readString(scoped.mcpConfigFile()))
        .getAsJsonObject().getAsJsonObject("mcpServers");
    assertTrue(preservedForNewSession.has("jetbrains-intellij"));

    // When the companion entry belongs to the disposing session (normal shutdown/uninstall), both clean up cleanly.
    AiCliAssistantService.CompanionOwnership matchingOwnership =
        new AiCliAssistantService.CompanionOwnership("jetbrains-intellij-aicli", "http://127.0.0.1:52002/mcp", "new-token");
    BuiltinMcpSyncService.cleanupOnShutdown(scoped, true, "jetbrains-intellij", matchingOwnership);
    JsonObject removedForMatchingSession = JsonParser.parseString(Files.readString(scoped.mcpConfigFile()))
        .getAsJsonObject().getAsJsonObject("mcpServers");
    assertFalse(removedForMatchingSession.has("jetbrains-intellij"));
  }

  /**
   * Verifies {@code reconcileRegisteredKey} cleans up plain entries on mid-session sync disable or server stop.
   *
   * @throws Exception if config file reading fails
   */
  @Test
  void reconcileRegisteredKeyCleansUpOnDisableAndServerStop() throws Exception {
    McpConfigRegistry registry = new McpConfigRegistry(geminiDir);
    AtomicReference<String> lastKey = new AtomicReference<>();

    assertEquals(RegisterOutcome.SUCCESS,
        registry.registerBuiltinMcpServer("jetbrains-intellij", "http://127.0.0.1:64342/stream"));
    assertNull(BuiltinMcpSyncService.reconcileRegisteredKey(
        registry, lastKey, true, true, RegisterOutcome.SUCCESS, "jetbrains-intellij"));
    assertEquals("jetbrains-intellij", lastKey.get());

    // Disabling sync removes plain jetbrains-intellij and clears tracking.
    assertEquals("jetbrains-intellij", BuiltinMcpSyncService.reconcileRegisteredKey(
        registry, lastKey, false, true, RegisterOutcome.SUCCESS, "jetbrains-intellij"));
    assertNull(lastKey.get());
    JsonObject afterDisable = JsonParser.parseString(Files.readString(registry.mcpConfigFile())).getAsJsonObject()
        .getAsJsonObject("mcpServers");
    assertFalse(afterDisable.has("jetbrains-intellij"));

    // Stopping the built-in server mid-session also removes the previously registered plain entry.
    assertEquals(RegisterOutcome.SUCCESS,
        registry.registerBuiltinMcpServer("jetbrains-intellij", "http://127.0.0.1:64342/stream"));
    BuiltinMcpSyncService.reconcileRegisteredKey(
        registry, lastKey, true, true, RegisterOutcome.SUCCESS, "jetbrains-intellij");
    assertEquals("jetbrains-intellij", lastKey.get());

    BuiltinMcpSyncService.reconcileRegisteredKey(
        registry, lastKey, true, false, RegisterOutcome.SUCCESS, "jetbrains-intellij");
    assertNull(lastKey.get());
    JsonObject afterStop = JsonParser.parseString(Files.readString(registry.mcpConfigFile())).getAsJsonObject()
        .getAsJsonObject("mcpServers");
    assertFalse(afterStop.has("jetbrains-intellij"));
  }

  /**
   * Verifies {@code subscribePortFlow} forwards emitted ports and stops cleanly when its scope is cancelled.
   *
   * @throws Exception if coroutine synchronization is interrupted
   */
  @Test
  void subscribePortFlowReceivesPortUpdatesUntilCancelled() throws Exception {
    MutableStateFlow<Integer> portFlow = StateFlowKt.MutableStateFlow(null);
    CoroutineScope scope = CoroutineScopeKt.CoroutineScope(
        SupervisorKt.SupervisorJob(null).plus(Dispatchers.getDefault())
    );
    List<Integer> observed = Collections.synchronizedList(new ArrayList<>());
    CountDownLatch twoUpdates = new CountDownLatch(2);

    Job job = BuiltinMcpSyncService.subscribePortFlow(portFlow, scope, port -> {
      if (port != null) {
        observed.add(port);
        twoUpdates.countDown();
      }
    });
    try {
      portFlow.setValue(64001);
      // Allow StateFlow conflated collector to observe the first port before updating again.
      Thread.sleep(50);
      portFlow.setValue(64002);
      assertTrue(twoUpdates.await(5, TimeUnit.SECONDS), "Timed out waiting for port flow updates");
      assertEquals(List.of(64001, 64002), observed);
    } finally {
      CoroutineScopeKt.cancel(scope, "test finished", null);
      job.cancel(null);
    }
  }

  /**
   * Verifies unexpected non-{@code Integer} emissions on {@code portFlow} are ignored without
   * terminating the collector.
   *
   * @throws Exception if coroutine synchronization is interrupted
   */
  @Test
  void subscribePortFlowIgnoresUnexpectedElementTypes() throws Exception {
    MutableStateFlow<Object> portFlow = StateFlowKt.MutableStateFlow(null);
    CoroutineScope scope = CoroutineScopeKt.CoroutineScope(
        SupervisorKt.SupervisorJob(null).plus(Dispatchers.getDefault())
    );
    List<Integer> observed = Collections.synchronizedList(new ArrayList<>());
    CountDownLatch gotPort = new CountDownLatch(1);

    Job job = BuiltinMcpSyncService.subscribePortFlow(portFlow, scope, port -> {
      if (port != null) {
        observed.add(port);
        gotPort.countDown();
      }
    });
    try {
      portFlow.setValue("not-an-integer");
      Thread.sleep(50);
      portFlow.setValue(64009);
      assertTrue(gotPort.await(5, TimeUnit.SECONDS), "Collector died after unexpected element type");
      assertEquals(List.of(64009), observed);
    } finally {
      CoroutineScopeKt.cancel(scope, "test finished", null);
      job.cancel(null);
    }
  }

  /**
   * Verifies {@code syncSnapshot} skips sync when disabled, stopped, or missing URL, and writes when running.
   *
   * @throws Exception if reading the written config file fails
   */
  @Test
  void syncSnapshotHonorsEnabledFlagAndServerState() throws Exception {
    McpConfigRegistry registry = new McpConfigRegistry(geminiDir);
    ServerSnapshot running = new ServerSnapshot(Status.RUNNING, 64342, "http://127.0.0.1:64342/stream", null);
    ServerSnapshot stopped = new ServerSnapshot(Status.SERVER_STOPPED, null, null, null);
    ServerSnapshot noUrl = new ServerSnapshot(Status.RUNNING, 0, "  ", null);

    assertEquals(RegisterOutcome.SUCCESS, BuiltinMcpSyncService.syncSnapshot(registry, running, false, "jetbrains-intellij"));
    assertFalse(Files.exists(registry.mcpConfigFile()));

    assertEquals(RegisterOutcome.SUCCESS, BuiltinMcpSyncService.syncSnapshot(registry, stopped, true, "jetbrains-intellij"));
    assertFalse(Files.exists(registry.mcpConfigFile()));

    assertEquals(RegisterOutcome.SUCCESS, BuiltinMcpSyncService.syncSnapshot(registry, noUrl, true, "jetbrains-intellij"));
    assertFalse(Files.exists(registry.mcpConfigFile()));

    assertEquals(RegisterOutcome.SUCCESS, BuiltinMcpSyncService.syncSnapshot(registry, running, true, "jetbrains-intellij"));
    JsonObject root = JsonParser.parseString(Files.readString(registry.mcpConfigFile())).getAsJsonObject();
    assertEquals(
        "http://127.0.0.1:64342/stream",
        root.getAsJsonObject("mcpServers").getAsJsonObject("jetbrains-intellij").get("serverUrl").getAsString()
    );
  }

  /**
   * Verifies sync failure notifications are scoped to the configured default AI CLI backend's config.
   */
  @Test
  void shouldNotifyOutcomeTargetsDefaultBackendOnly() {
    assertTrue(BuiltinMcpSyncService.shouldNotifyOutcome(AiCliBackend.ANTIGRAVITY, ConfigFormat.GEMINI));
    assertFalse(BuiltinMcpSyncService.shouldNotifyOutcome(AiCliBackend.ANTIGRAVITY, ConfigFormat.COPILOT));
    assertTrue(BuiltinMcpSyncService.shouldNotifyOutcome(AiCliBackend.COPILOT, ConfigFormat.COPILOT));
    assertFalse(BuiltinMcpSyncService.shouldNotifyOutcome(AiCliBackend.COPILOT, ConfigFormat.GEMINI));
  }

  /**
   * Verifies built-in MCP config sync follows default backend, config footprint, and executable availability.
   *
   * @param tempDir JUnit temporary directory
   * @throws Exception if creating temporary config files fails
   */
  @Test
  void shouldSyncRegistryRespectsDefaultBackendFootprintAndExecutable(@TempDir Path tempDir) throws Exception {
    Path geminiDir = tempDir.resolve("gemini-home");
    Path copilotDir = tempDir.resolve("copilot-home");
    McpConfigRegistry geminiRegistry = new McpConfigRegistry(geminiDir, ConfigFormat.GEMINI);
    McpConfigRegistry copilotRegistry = new McpConfigRegistry(copilotDir, ConfigFormat.COPILOT);

    AiCliSettings settings = new AiCliSettings();
    settings.setDefaultCliBackend(AiCliBackend.COPILOT);
    // Point the non-default backend to a non-existent path so host PATH installations do not affect the test.
    settings.setAgyPath(tempDir.resolve(AiCliSettings.isWindows() ? "missing-agy.exe" : "missing-agy").toString());

    assertTrue(BuiltinMcpSyncService.shouldSyncRegistry(
        AiCliBackend.COPILOT, AiCliBackend.COPILOT, copilotRegistry, settings));
    assertFalse(BuiltinMcpSyncService.shouldSyncRegistry(
        AiCliBackend.COPILOT, AiCliBackend.ANTIGRAVITY, geminiRegistry, settings));

    Path geminiConfig = geminiRegistry.mcpConfigFile();
    Files.createDirectories(geminiConfig.getParent());
    Files.writeString(geminiConfig, "{}", StandardCharsets.UTF_8);
    assertTrue(BuiltinMcpSyncService.shouldSyncRegistry(
        AiCliBackend.COPILOT, AiCliBackend.ANTIGRAVITY, geminiRegistry, settings));
  }

  /**
   * Verifies that {@link BuiltinMcpSyncService#reconcileRegisteredKey} keeps the tracked key when
   * {@link McpConfigRegistry#unregisterBuiltinIfPlain} fails so later syncs or shutdown can retry.
   *
   * @param tempDir JUnit temporary directory
   * @throws Exception if writing the malformed config file fails
   */
  @Test
  void reconcileRegisteredKeyRetainsKeyWhenUnregisterFails(@TempDir Path tempDir) throws Exception {
    McpConfigRegistry registry = new McpConfigRegistry(tempDir, ConfigFormat.GEMINI);
    Path configFile = registry.mcpConfigFile();
    Files.createDirectories(configFile.getParent());
    // Corrupted JSON causes readExistingMcpConfig() -> null -> RegisterOutcome.UNREADABLE_CONFIG.
    Files.writeString(configFile, "{invalid", StandardCharsets.UTF_8);

    AtomicReference<String> trackedKey = new AtomicReference<>("jetbrains-intellij");
    assertNull(BuiltinMcpSyncService.reconcileRegisteredKey(
        registry, trackedKey, false, false, RegisterOutcome.SUCCESS, "jetbrains-intellij"
    ));
    assertEquals("jetbrains-intellij", trackedKey.get());

    BuiltinMcpSyncService.ReconcileResult failedResult = BuiltinMcpSyncService.reconcileRegisteredKeyWithOutcome(
        registry,
        trackedKey,
        false,
        false,
        RegisterOutcome.SUCCESS,
        "jetbrains-intellij",
        null
    );
    assertNull(failedResult.unregisteredKey());
    assertEquals(RegisterOutcome.UNREADABLE_CONFIG, failedResult.outcome());
    assertEquals("jetbrains-intellij", trackedKey.get());

    // Succeeding when config becomes readable clears trackedKey and reports SUCCESS.
    Files.writeString(configFile, "{\"mcpServers\":{\"jetbrains-intellij\":{\"type\":\"streamable-http\",\"serverUrl\":\"http://127.0.0.1:64342/stream\"}}}", StandardCharsets.UTF_8);
    BuiltinMcpSyncService.ReconcileResult okResult = BuiltinMcpSyncService.reconcileRegisteredKeyWithOutcome(
        registry,
        trackedKey,
        false,
        false,
        RegisterOutcome.SUCCESS,
        "jetbrains-intellij",
        null
    );
    assertEquals("jetbrains-intellij", okResult.unregisteredKey());
    assertEquals(RegisterOutcome.SUCCESS, okResult.outcome());
    assertNull(trackedKey.get());
  }

  /**
   * Verifies {@link BuiltinMcpSyncService#cleanupTrackedKeysOnDispose} removes both previously
   * tracked and in-flight attempted built-in entries across both registries upon disposal.
   *
   * @param tempDir JUnit temporary directory
   * @throws Exception if reading config files fails
   */
  @Test
  void cleanupTrackedKeysOnDisposeCleansUpInFlightAndTrackedEntries(@TempDir Path tempDir) throws Exception {
    Path gDir = tempDir.resolve("gemini");
    Path cDir = tempDir.resolve("copilot");
    McpConfigRegistry gReg = new McpConfigRegistry(gDir, ConfigFormat.GEMINI);
    McpConfigRegistry cReg = new McpConfigRegistry(cDir, ConfigFormat.COPILOT);

    assertEquals(RegisterOutcome.SUCCESS,
        gReg.registerBuiltinMcpServer("jetbrains-intellij", "http://127.0.0.1:64342/stream"));
    assertEquals(RegisterOutcome.SUCCESS,
        cReg.registerBuiltinMcpServer("jetbrains-intellij", "http://127.0.0.1:64342/stream"));

    AtomicReference<String> lastGeminiKey = new AtomicReference<>("jetbrains-intellij");
    AtomicReference<String> lastCopilotKey = new AtomicReference<>();

    BuiltinMcpSyncService.cleanupTrackedKeysOnDispose(
        gReg,
        cReg,
        lastGeminiKey,
        lastCopilotKey,
        null,
        "jetbrains-intellij",
        null,
        null
    );

    assertNull(lastGeminiKey.get());
    assertNull(lastCopilotKey.get());
    JsonObject geminiServers = JsonParser.parseString(Files.readString(gReg.mcpConfigFile()))
        .getAsJsonObject().getAsJsonObject("mcpServers");
    JsonObject copilotServers = JsonParser.parseString(Files.readString(cReg.mcpConfigFile()))
        .getAsJsonObject().getAsJsonObject("mcpServers");
    assertFalse(geminiServers.has("jetbrains-intellij"));
    assertFalse(copilotServers.has("jetbrains-intellij"));
  }
}
