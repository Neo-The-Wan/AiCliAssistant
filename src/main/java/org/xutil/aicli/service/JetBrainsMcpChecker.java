package org.xutil.aicli.service;

import com.intellij.ide.plugins.*;
import com.intellij.openapi.application.*;
import com.intellij.openapi.diagnostic.*;
import com.intellij.openapi.extensions.*;
import org.jetbrains.annotations.*;

import java.net.*;

/**
 * Inspects JetBrains' optional built-in MCP Server plugin ({@value #JETBRAINS_MCP_PLUGIN_ID})
 * using {@link JetBrainsMcpReflector} without requiring a compile-time dependency on it.
 */
public final class JetBrainsMcpChecker {

  private static final Logger LOG = Logger.getInstance(JetBrainsMcpChecker.class);
  /**
   * Plugin ID of JetBrains' built-in MCP Server plugin.
   */
  public static final String JETBRAINS_MCP_PLUGIN_ID = "com.intellij.mcpServer";

  /**
   * Application service FQN exposed by the built-in MCP Server plugin.
   */
  public static final String JETBRAINS_MCP_SERVICE_CLASS = "com.intellij.mcpserver.impl.McpServerService";

  /**
   * Settings configurable ID for the built-in MCP Server settings page.
   */
  static final String JETBRAINS_MCP_SETTINGS_ID = "com.intellij.mcpserver.settings";

  /**
   * Runtime availability state of JetBrains' built-in MCP server.
   */
  public enum Status {
    /**
     * Plugin is loaded and its MCP server reports {@code isRunning() == true}.
     */
    RUNNING,
    /**
     * Plugin is loaded, but its MCP server is currently stopped.
     */
    SERVER_STOPPED,
    /**
     * Built-in MCP Server plugin is missing, disabled, or not loaded.
     */
    PLUGIN_UNAVAILABLE,
    /**
     * Server state could not be determined reflectively.
     */
    UNKNOWN
  }

  /**
   * Detailed reflection-compatibility snapshot for JetBrains' built-in MCP Server inspection.
   *
   * @param status                  inspected availability state
   * @param pluginLoaded            whether {@value #JETBRAINS_MCP_PLUGIN_ID} is installed and loaded
   * @param serviceClassResolved    whether {@value #JETBRAINS_MCP_SERVICE_CLASS} was resolved
   * @param serviceLookupFailed     whether resolving or fetching the service instance threw an error
   * @param serviceInstancePresent  whether the application service instance was obtained
   * @param isRunningMethodResolved whether {@code isRunning()} was resolved reflectively
   * @param portMethodResolved      whether {@code getPort()} was resolved reflectively
   * @param streamUrlMethodResolved whether {@code getServerStreamUrl()} was resolved reflectively
   * @param portFlowMethodResolved  whether {@code getServerPortFlow()} was resolved reflectively
   * @param port                    active TCP port if running and valid, or {@code null}
   * @param streamUrl               advertised stream URL (or {@code buildStreamUrl(port)} fallback) if running and valid, or {@code null}
   */
  public record ReflectionDiagnostics(
      @NotNull Status status,
      boolean pluginLoaded,
      boolean serviceClassResolved,
      boolean serviceLookupFailed,
      boolean serviceInstancePresent,
      boolean isRunningMethodResolved,
      boolean portMethodResolved,
      boolean streamUrlMethodResolved,
      boolean portFlowMethodResolved,
      @Nullable Integer port,
      @Nullable String streamUrl
  ) {
  }

  private record PluginServiceResolution(
      @Nullable Status earlyStatus,
      boolean pluginLoaded,
      boolean serviceClassResolved,
      boolean serviceLookupFailed,
      @Nullable Object serviceInstance
  ) {
  }

  /**
   * Point-in-time snapshot of JetBrains' built-in MCP server status and endpoint metadata.
   *
   * @param status         current availability state
   * @param port           active TCP port if positive, or {@code null}
   * @param streamUrl      advertised stream URL (or {@code buildStreamUrl(port)} fallback) if non-blank, or {@code null}
   * @param serverPortFlow optional Kotlin {@code Flow<Integer>} emitting port updates
   */
  record ServerSnapshot(
      @NotNull Status status,
      @Nullable Integer port,
      @Nullable String streamUrl,
      @Nullable Object serverPortFlow
  ) {

    /**
     * Returns whether the snapshot represents a running built-in MCP server.
     *
     * @return {@code true} when {@link #status()} is {@link Status#RUNNING}
     */
    boolean isRunning() {
      return status == Status.RUNNING;
    }

    /**
     * Returns the effective streamable HTTP endpoint URL from {@link #streamUrl()} or {@link #port()}.
     *
     * @return stream URL, or {@code null} if neither a non-blank URL nor a positive port is present
     */
    @Nullable String effectiveStreamUrl() {
      if (streamUrl != null && !streamUrl.isBlank()) {
        return streamUrl;
      }
      if (port != null && port > 0) {
        return buildStreamUrl(port);
      }
      return null;
    }
  }

  private JetBrainsMcpChecker() {
  }

  /**
   * Builds the default loopback stream URL for JetBrains' built-in MCP server on {@code port}.
   *
   * @param port local TCP port number
   * @return URL of the form {@code http://127.0.0.1:<port>/stream}
   */
  static @NotNull String buildStreamUrl(int port) {
    return "http://127.0.0.1:" + port + "/stream";
  }

  /**
   * Returns the current {@link Status} of JetBrains' built-in MCP server.
   *
   * @return inspected status
   */
  static @NotNull Status checkStatus() {
    return inspect().status();
  }

  /**
   * Inspects the running IDE for JetBrains' built-in MCP Server plugin and reads its live status,
   * port, stream URL, and port change flow.
   *
   * @return inspected server snapshot
   */
  static @NotNull ServerSnapshot inspect() {
    PluginServiceResolution resolution = resolvePluginService();
    if (resolution.earlyStatus() != null) {
      return new ServerSnapshot(resolution.earlyStatus(), null, null, null);
    }
    return inspectServiceDetails(resolution.serviceInstance());
  }

  /**
   * Inspects JetBrains' built-in MCP Server plugin and reports detailed reflection compatibility
   * along with live server status.
   *
   * @return reflection diagnostics snapshot
   */
  public static @NotNull ReflectionDiagnostics inspectDiagnostics() {
    PluginServiceResolution resolution = resolvePluginService();
    if (resolution.earlyStatus() != null) {
      return new ReflectionDiagnostics(
          resolution.earlyStatus(),
          resolution.pluginLoaded(),
          resolution.serviceClassResolved(),
          resolution.serviceLookupFailed(),
          false,
          false,
          false,
          false,
          false,
          null,
          null
      );
    }
    return inspectServiceDiagnostics(
        resolution.serviceInstance(),
        resolution.pluginLoaded(),
        resolution.serviceClassResolved()
    );
  }

  /**
   * Inspects a given {@code McpServerService}-compatible object and returns detailed reflection
   * diagnostics alongside live status metadata.
   *
   * @param serviceInstance      service object, or {@code null}
   * @param pluginLoaded         whether {@value #JETBRAINS_MCP_PLUGIN_ID} is loaded
   * @param serviceClassResolved whether {@value #JETBRAINS_MCP_SERVICE_CLASS} was resolved
   * @return reflection diagnostics snapshot
   */
  static @NotNull ReflectionDiagnostics inspectServiceDiagnostics(
      @Nullable Object serviceInstance,
      boolean pluginLoaded,
      boolean serviceClassResolved
  ) {
    if (serviceInstance == null) {
      return new ReflectionDiagnostics(
          Status.UNKNOWN, pluginLoaded, serviceClassResolved, false, false, false, false, false, false, null, null
      );
    }
    Class<?> serviceClass = serviceInstance.getClass();
    boolean isRunningResolved = JetBrainsMcpReflector.hasAccessibleMethod(serviceClass, "isRunning");
    boolean portResolved = JetBrainsMcpReflector.hasAccessibleMethod(serviceClass, "getPort");
    boolean streamUrlResolved = JetBrainsMcpReflector.hasAccessibleMethod(serviceClass, "getServerStreamUrl");
    boolean portFlowResolved = JetBrainsMcpReflector.hasAccessibleMethod(serviceClass, "getServerPortFlow");
    ServerSnapshot snapshot = inspectServiceDetails(serviceInstance);
    return new ReflectionDiagnostics(
        snapshot.status(),
        pluginLoaded,
        serviceClassResolved,
        false,
        true,
        isRunningResolved,
        portResolved,
        streamUrlResolved,
        portFlowResolved,
        snapshot.port(),
        snapshot.streamUrl()
    );
  }

  @SuppressWarnings("UnstableApiUsage")
  private static @NotNull PluginServiceResolution resolvePluginService() {
    PluginId pluginId = PluginId.getId(JETBRAINS_MCP_PLUGIN_ID);
    IdeaPluginDescriptor plugin = PluginManagerCore.getPlugin(pluginId);
    if (plugin == null || !PluginManagerCore.isLoaded(pluginId)) {
      return new PluginServiceResolution(Status.PLUGIN_UNAVAILABLE, false, false, false, null);
    }
    boolean serviceClassResolved = false;
    try {
      Application app = ApplicationManager.getApplication();
      if (app == null || app.isDisposed()) {
        return new PluginServiceResolution(Status.UNKNOWN, true, false, true, null);
      }
      ClassLoader loader = plugin.getPluginClassLoader();
      if (loader == null) {
        return new PluginServiceResolution(Status.UNKNOWN, true, false, true, null);
      }
      Class<?> serviceClass = JetBrainsMcpReflector.loadClass(JETBRAINS_MCP_SERVICE_CLASS, loader);
      serviceClassResolved = true;
      Object service = app.getService(serviceClass);
      return new PluginServiceResolution(null, true, true, false, service);
    } catch (RuntimeException | Error e) {
      if (e instanceof ControlFlowException) {
        throw e;
      }
      LOG.debug("Could not inspect JetBrains MCP server status", e);
      return new PluginServiceResolution(Status.UNKNOWN, true, serviceClassResolved, true, null);
    } catch (Throwable t) {
      LOG.debug("Could not inspect JetBrains MCP server status", t);
      return new PluginServiceResolution(Status.UNKNOWN, true, serviceClassResolved, true, null);
    }
  }

  /**
   * Inspects a given {@code McpServerService}-compatible object and returns its {@link Status}.
   *
   * @param serviceInstance service object, or {@code null}
   * @return inspected status
   */
  static @NotNull Status inspectService(@Nullable Object serviceInstance) {
    return inspectServiceDetails(serviceInstance).status();
  }

  /**
   * Reflectively reads {@code isRunning}, {@code getPort}, {@code getServerStreamUrl}, and
   * {@code getServerPortFlow} from {@code serviceInstance}.
   *
   * @param serviceInstance service object, or {@code null}
   * @return extracted {@link ServerSnapshot}
   */
  static @NotNull ServerSnapshot inspectServiceDetails(@Nullable Object serviceInstance) {
    if (serviceInstance == null) {
      return new ServerSnapshot(Status.UNKNOWN, null, null, null);
    }
    Object portFlow = invokeOptionalNoArg(serviceInstance, "getServerPortFlow");
    JetBrainsMcpReflector.MethodCallResult runningResult = JetBrainsMcpReflector.invokeNoArg(
        serviceInstance,
        "isRunning",
        "Failed to inspect JetBrains MCP service"
    );
    if (!runningResult.succeeded() || !(runningResult.value() instanceof Boolean running)) {
      return new ServerSnapshot(Status.UNKNOWN, null, null, portFlow);
    }
    if (!running) {
      return new ServerSnapshot(Status.SERVER_STOPPED, null, null, portFlow);
    }
    Integer port = extractPort(invokeOptionalNoArg(serviceInstance, "getPort"));
    String streamUrl = extractStreamUrl(invokeOptionalNoArg(serviceInstance, "getServerStreamUrl"));
    if (streamUrl == null && port != null) {
      streamUrl = buildStreamUrl(port);
    }
    return new ServerSnapshot(Status.RUNNING, port, streamUrl, portFlow);
  }

  private static @Nullable Object invokeOptionalNoArg(@NotNull Object target, @NotNull String methodName) {
    return JetBrainsMcpReflector.invokeNoArg(
        target,
        methodName,
        "Optional method " + methodName + "() unavailable or failed on JetBrains MCP service"
    ).value();
  }

  private static @Nullable Integer extractPort(@Nullable Object raw) {
    if (raw instanceof Integer i && i >= 1 && i <= 65535) {
      return i;
    }
    return null;
  }

  private static @Nullable String extractStreamUrl(@Nullable Object raw) {
    String rawText = switch (raw) {
      case String s -> s;
      case URI uri -> uri.toString();
      case URL url -> url.toString();
      case null, default -> null;
    };
    if (rawText != null) {
      String trimmed = rawText.trim();
      if (!trimmed.isEmpty()) {
        try {
          URI uri = URI.create(trimmed);
          String scheme = uri.getScheme();
          if (("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
              && uri.getHost() != null && !uri.getHost().isBlank()) {
            return trimmed;
          }
        } catch (IllegalArgumentException ignored) {
        }
      }
    }
    return null;
  }
}
