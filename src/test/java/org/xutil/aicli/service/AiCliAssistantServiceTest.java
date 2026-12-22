package org.xutil.aicli.service;

import com.intellij.openapi.application.*;
import com.intellij.serviceContainer.*;
import org.jetbrains.annotations.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.*;
import org.xutil.aicli.service.McpConfigRegistry.*;
import org.xutil.aicli.settings.*;
import org.xutil.aicli.settings.AiCliSettings.*;

import java.io.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for lifecycle helper methods in {@link AiCliAssistantService}.
 */
class AiCliAssistantServiceTest {

  private static final class DirectExecutorService extends AbstractExecutorService {
    private boolean shutdown;

    @Override
    public void shutdown() {
      shutdown = true;
    }

    @Override
    public @NotNull List<Runnable> shutdownNow() {
      shutdown = true;
      return List.of();
    }

    @Override
    public boolean isShutdown() {
      return shutdown;
    }

    @Override
    public boolean isTerminated() {
      return shutdown;
    }

    @Override
    public boolean awaitTermination(long timeout, @NotNull TimeUnit unit) {
      return shutdown;
    }

    @Override
    public void execute(@NotNull Runnable command) {
      if (shutdown) {
        throw new RejectedExecutionException("shut down");
      }
      command.run();
    }
  }

  /**
   * Verifies that {@code cleanupIfDisposed} closes the server and removes the registered MCP entry
   * even when the startup thread has been interrupted by {@code executor.shutdownNow()}.
   *
   * @param tempDir JUnit temporary directory
   * @throws IOException if temporary config I/O fails
   */
  @Test
  void cleanupIfDisposedClosesServerAndUnregistersEvenWhenInterrupted(@TempDir Path tempDir) throws IOException {
    McpConfigRegistry registry = new McpConfigRegistry(tempDir, "iu");
    assertEquals(McpConfigRegistry.RegisterOutcome.SUCCESS, registry.register("http://127.0.0.1:12345/mcp"));

    AtomicBoolean serverClosed = new AtomicBoolean(false);
    Closeable fakeServer = () -> serverClosed.set(true);
    AtomicBoolean disposed = new AtomicBoolean(false);

    assertFalse(AiCliAssistantService.cleanupIfDisposed(disposed, fakeServer, registry));
    assertFalse(serverClosed.get());

    disposed.set(true);
    Thread.currentThread().interrupt();
    try {
      assertTrue(AiCliAssistantService.cleanupIfDisposed(disposed, fakeServer, registry));
      assertTrue(Thread.interrupted());
    } finally {
      Thread.interrupted();
    }

    assertTrue(serverClosed.get());
    String json = Files.readString(registry.mcpConfigFile(), StandardCharsets.UTF_8);
    assertFalse(json.contains("jetbrains-intellij-aicli"));
  }

  /**
   * Verifies that {@code executeIfActive} runs tasks only when active and suppresses disposal rejections.
   */
  @Test
  void executeIfActiveGuardsAgainstDisposal() {
    AtomicBoolean disposed = new AtomicBoolean(false);
    AtomicInteger ran = new AtomicInteger(0);

    try (DirectExecutorService direct = new DirectExecutorService()) {
      AiCliAssistantService.executeIfActive(direct, disposed, ran::incrementAndGet);
      assertEquals(1, ran.get());

      disposed.set(true);
      AiCliAssistantService.executeIfActive(direct, disposed, ran::incrementAndGet);
      assertEquals(1, ran.get());

      direct.shutdown();
      assertDoesNotThrow(() -> AiCliAssistantService.executeIfActive(direct, disposed, () -> {
      }));

      disposed.set(false);
      assertThrows(RejectedExecutionException.class,
          () -> AiCliAssistantService.executeIfActive(direct, disposed, () -> {
          }));
    }
  }

  /**
   * Verifies that {@code runDisposeTask} executes inline during shutdown or when no Application is active.
   */
  @Test
  void runDisposeTaskRunsSynchronouslyWhenClosingOrHeadless() {
    AtomicBoolean executed = new AtomicBoolean(false);
    AiCliAssistantService.runDisposeTask(true, "test-dispose", () -> executed.set(true));
    assertTrue(executed.get());

    AtomicBoolean headlessExecuted = new AtomicBoolean(false);
    AiCliAssistantService.runDisposeTask(false, "test-dispose-headless", () -> headlessExecuted.set(true));
    assertTrue(headlessExecuted.get());
    assertTrue(AiCliAssistantService.INIT_TIMEOUT_MS > 2 * McpConfigRegistry.LOCK_TIMEOUT_MS);
  }

  /**
   * Verifies that {@code alwaysOpenNewTab} applies to toolbar launches ({@code prompt == null})
   * while explicit prompts reuse an active AI CLI tab when available.
   */
  @Test
  void shouldReuseTabHonorsAlwaysOpenNewTabOnlyForToolbarLaunches() {
    assertTrue(AiCliAssistantService.shouldReuseTab(null, false));
    assertFalse(AiCliAssistantService.shouldReuseTab(null, true));
    assertTrue(AiCliAssistantService.shouldReuseTab("Explain", false));
    assertTrue(AiCliAssistantService.shouldReuseTab("Explain", true));
  }

  /**
   * Verifies startup/sync backend registration skips unconfigured absent CLIs while registering
   * default backends, backends with existing config footprints, and backends with valid executables.
   *
   * @param tempDir JUnit temporary directory
   * @throws IOException if temporary config I/O fails
   */
  @Test
  void shouldRegisterBackendChecksDefaultSelectionFootprintAndExecutable(@TempDir Path tempDir) throws IOException {
    Path geminiDir = tempDir.resolve("gemini-home");
    Path copilotDir = tempDir.resolve("copilot-home");
    McpConfigRegistry geminiRegistry = new McpConfigRegistry(geminiDir, "iu", ConfigFormat.GEMINI);
    McpConfigRegistry copilotRegistry = new McpConfigRegistry(copilotDir, "iu", ConfigFormat.COPILOT);

    AiCliSettings settings = new AiCliSettings();
    settings.setDefaultCliBackend(AiCliBackend.ANTIGRAVITY);
    // Point the non-default backend to a non-existent path so host PATH installations do not affect the test.
    settings.setCopilotPath(tempDir.resolve(AiCliSettings.isWindows() ? "missing-copilot.exe" : "missing-copilot").toString());

    // Default backend is always registered; absent non-default backend without footprint/executable is skipped.
    assertTrue(AiCliAssistantService.shouldRegisterBackend(
        AiCliBackend.ANTIGRAVITY, AiCliBackend.ANTIGRAVITY, geminiRegistry, settings));
    assertFalse(AiCliAssistantService.shouldRegisterBackend(
        AiCliBackend.COPILOT, AiCliBackend.ANTIGRAVITY, copilotRegistry, settings));

    // Existing config directory or config file enables registration even when inactive.
    Files.createDirectories(copilotDir);
    assertTrue(AiCliAssistantService.shouldRegisterBackend(
        AiCliBackend.COPILOT, AiCliBackend.ANTIGRAVITY, copilotRegistry, settings));
    Files.delete(copilotDir);
    assertFalse(AiCliAssistantService.shouldRegisterBackend(
        AiCliBackend.COPILOT, AiCliBackend.ANTIGRAVITY, copilotRegistry, settings));

    // Explicit valid executable also enables registration even without an existing config directory.
    Path fakeCopilot = tempDir.resolve(AiCliSettings.isWindows() ? "copilot.exe" : "copilot");
    Files.writeString(fakeCopilot, "stub", StandardCharsets.UTF_8);
    assertTrue(fakeCopilot.toFile().setExecutable(true));
    settings.setCopilotPath(fakeCopilot.toString());
    assertTrue(AiCliAssistantService.shouldRegisterBackend(
        AiCliBackend.COPILOT, AiCliBackend.ANTIGRAVITY, copilotRegistry, settings));
  }

  /**
   * Verifies {@code invokeLaterIfActive} skips disposed applications and suppresses
   * {@link RejectedExecutionException} and {@link AlreadyDisposedException} during shutdown.
   */
  @Test
  void invokeLaterIfActiveSuppressesShutdownRejections() {
    AtomicInteger invoked = new AtomicInteger(0);
    Application disposedApp = proxyApplication(true, null);
    AiCliAssistantService.invokeLaterIfActive(disposedApp, ModalityState.nonModal(), invoked::incrementAndGet);
    assertEquals(0, invoked.get());

    Application rejectingApp = proxyApplication(false, new RejectedExecutionException("stopping"));
    assertDoesNotThrow(() -> AiCliAssistantService.invokeLaterIfActive(
        rejectingApp, ModalityState.nonModal(), invoked::incrementAndGet));

    Application alreadyDisposedApp = proxyApplication(false, new AlreadyDisposedException("disposed"));
    assertDoesNotThrow(() -> AiCliAssistantService.invokeLaterIfActive(
        alreadyDisposedApp, ModalityState.nonModal(), invoked::incrementAndGet));
    assertEquals(0, invoked.get());

    Application activeApp = proxyApplication(false, null);
    AiCliAssistantService.invokeLaterIfActive(activeApp, ModalityState.nonModal(), invoked::incrementAndGet);
    assertEquals(1, invoked.get());
  }

  private static Application proxyApplication(boolean disposed, @Nullable RuntimeException throwOnInvoke) {
    return (Application) java.lang.reflect.Proxy.newProxyInstance(
        AiCliAssistantServiceTest.class.getClassLoader(),
        new Class<?>[]{Application.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "isDisposed" -> disposed;
          case "invokeLater" -> {
            if (throwOnInvoke != null) {
              throw throwOnInvoke;
            }
            if (args != null && args.length > 0 && args[0] instanceof Runnable r) {
              r.run();
            }
            yield null;
          }
          default -> null;
        }
    );
  }
}
