package org.xutil.aicli.settings;

import com.intellij.openapi.application.*;
import com.intellij.openapi.components.*;
import com.intellij.openapi.util.*;
import com.intellij.serviceContainer.*;
import org.jetbrains.annotations.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/**
 * Application-level persistent configuration for the AI CLI Assistant plugin.
 *
 * <p>Stores the default AI CLI backend, {@code agy} and {@code copilot} binary paths, terminal reuse
 * behavior, auto-approve mode, response language preference, and JetBrains built-in MCP server
 * synchronization preferences in {@code ai-cli-assistant.xml}.
 */
@Service(Service.Level.APP)
@State(
    name = "AiCliAssistantSettings",
    storages = {@Storage("ai-cli-assistant.xml")}
)
public final class AiCliSettings implements PersistentStateComponent<AiCliSettings.State> {

  /**
   * Supported AI CLI backends that can be launched in the IDE terminal and wired via MCP.
   */
  public enum AiCliBackend {
    /**
     * Antigravity CLI ({@code agy}).
     */
    ANTIGRAVITY(
        "agy",
        "Antigravity CLI (agy)",
        "agy",
        List.of("agy.exe", "agy.cmd", "agy.bat", "agy.com"),
        List.of("agy")
    ),
    /**
     * Copilot CLI ({@code copilot}).
     */
    COPILOT(
        "copilot",
        "Copilot CLI (copilot)",
        "copilot",
        List.of("copilot.exe", "copilot.cmd", "copilot.bat", "copilot.com"),
        List.of("copilot")
    );

    private final String id;
    private final String displayName;
    private final String executableName;
    private final List<String> windowsBinaries;
    private final List<String> unixBinaries;

    AiCliBackend(
        @NotNull String id,
        @NotNull String displayName,
        @NotNull String executableName,
        @NotNull List<String> windowsBinaries,
        @NotNull List<String> unixBinaries
    ) {
      this.id = id;
      this.displayName = displayName;
      this.executableName = executableName;
      this.windowsBinaries = windowsBinaries;
      this.unixBinaries = unixBinaries;
    }

    /**
     * Returns the stable serialized identifier for this AI CLI backend.
     *
     * @return lowercase identifier ({@code "agy"} or {@code "copilot"})
     */
    public @NotNull String id() {
      return id;
    }

    /**
     * Returns the human-readable label displayed in the settings UI dropdown.
     *
     * @return UI display label
     */
    public @NotNull String displayName() {
      return displayName;
    }

    /**
     * Returns the base CLI executable name (for example {@code "agy"} or {@code "copilot"}).
     *
     * @return executable name
     */
    public @NotNull String executableName() {
      return executableName;
    }

    /**
     * Returns the IDE terminal tab title used for this AI CLI backend.
     *
     * @return terminal tab display name
     */
    public @NotNull String terminalTabName() {
      return "AI CLI (" + executableName + ")";
    }

    /**
     * Returns the candidate binary filenames for the target OS.
     *
     * @param windows {@code true} on Windows
     * @return immutable list of candidate filenames in priority order
     */
    @NotNull List<String> binaryCandidates(boolean windows) {
      return windows ? windowsBinaries : unixBinaries;
    }

    /**
     * Parses a persisted identifier or display label into an {@link AiCliBackend}, falling back to
     * {@link #ANTIGRAVITY} for {@code null}, blank, or unrecognized values.
     *
     * @param raw persisted identifier or label, or {@code null}
     * @return matching {@link AiCliBackend}, never {@code null}
     */
    public static @NotNull AiCliSettings.AiCliBackend fromId(@Nullable String raw) {
      if (raw == null || raw.isBlank()) {
        return ANTIGRAVITY;
      }
      String normalized = raw.trim().toLowerCase(Locale.ROOT);
      for (AiCliBackend value : values()) {
        if (value.id.equals(normalized)
            || value.displayName.toLowerCase(Locale.ROOT).equals(normalized)
            || value.name().toLowerCase(Locale.ROOT).equals(normalized)) {
          return value;
        }
      }
      return ANTIGRAVITY;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public String toString() {
      return displayName;
    }
  }

  /**
   * Preferred agent response language for IDE-scoped MCP instructions and {@code Ask AI CLI} prompts.
   */
  public enum ResponseLanguage {
    /**
     * Follow the language of the user's prompt (no explicit language override).
     */
    AUTO("auto", "Auto"),
    /**
     * Always instruct the agent to respond in Dutch.
     */
    DUTCH("dutch", "Dutch"),
    /**
     * Always instruct the agent to respond in English.
     */
    ENGLISH("english", "English"),
    /**
     * Always instruct the agent to respond in French.
     */
    FRENCH("french", "French"),
    /**
     * Always instruct the agent to respond in German.
     */
    GERMAN("german", "German");

    private final String id;
    private final String displayName;

    ResponseLanguage(@NotNull String id, @NotNull String displayName) {
      this.id = id;
      this.displayName = displayName;
    }

    /**
     * Returns the stable serialized identifier for this language option.
     *
     * @return lowercase identifier such as {@code "auto"}, {@code "dutch"}, {@code "english"}, {@code "french"}, or {@code "german"}
     */
    public @NotNull String id() {
      return id;
    }

    /**
     * Returns the human-readable label displayed in the settings UI dropdown.
     *
     * @return UI display label
     */
    public @NotNull String displayName() {
      return displayName;
    }

    /**
     * Returns the language name used in prompt/MCP instructions, or {@code null} for {@link #AUTO}.
     *
     * @return language name for instructions, or {@code null} when automatic
     */
    public @Nullable String promptLanguage() {
      return this == AUTO ? null : displayName;
    }

    /**
     * Parses a persisted identifier or display label into a {@link ResponseLanguage}, falling back to
     * {@link #AUTO} for {@code null}, blank, or unrecognized values.
     *
     * @param raw persisted identifier or label, or {@code null}
     * @return matching {@link ResponseLanguage}, never {@code null}
     */
    public static @NotNull ResponseLanguage fromId(@Nullable String raw) {
      if (raw == null || raw.isBlank()) {
        return AUTO;
      }
      String normalized = raw.trim().toLowerCase(Locale.ROOT);
      for (ResponseLanguage value : values()) {
        if (value.id.equals(normalized) || value.displayName.toLowerCase(Locale.ROOT).equals(normalized)) {
          return value;
        }
      }
      return AUTO;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public String toString() {
      return displayName;
    }
  }

  /**
   * Serializable XML-backed state bean persisted by the IntelliJ Platform.
   */
  public static class State {

    /**
     * Serialized {@link AiCliBackend#id()} selecting which CLI is launched by default from the IDE.
     */
    public volatile String defaultCliBackend = AiCliBackend.ANTIGRAVITY.id();

    /**
     * Configured path to the {@code agy} executable, or blank to auto-detect from {@code PATH}
     * and standard install directories.
     */
    public volatile String agyPath = "";

    /**
     * Configured path to the {@code copilot} executable, or blank to auto-detect from {@code PATH}
     * and standard install directories.
     */
    public volatile String copilotPath = "";

    /**
     * When {@code true}, each toolbar click opens a fresh terminal tab instead of reusing an existing one.
     */
    public volatile boolean alwaysOpenNewTab = false;

    /**
     * When {@code true}, launches the CLI with auto-approve permissions ({@code --dangerously-skip-permissions}
     * for {@code agy} or {@code --allow-all} for {@code copilot}).
     */
    public volatile boolean autoApproveTools = false;

    /**
     * Serialized {@link ResponseLanguage#id()} controlling IDE-scoped response language overrides.
     */
    public volatile String responseLanguage = ResponseLanguage.AUTO.id();

    /**
     * When {@code true}, keeps the IDE's built-in MCP entry aligned in {@code ~/.gemini/config/mcp_config.json}
     * and {@code ~/.copilot/mcp-config.json}.
     */
    public volatile boolean syncBuiltinMcpConfig = true;

    /**
     * Creates a state instance with default settings.
     */
    public State() {
    }

    /**
     * Creates a defensive copy of {@code other}.
     *
     * @param other source state to copy
     */
    State(@NotNull State other) {
      this.defaultCliBackend = other.defaultCliBackend;
      this.agyPath = other.agyPath;
      this.copilotPath = other.copilotPath;
      this.alwaysOpenNewTab = other.alwaysOpenNewTab;
      this.autoApproveTools = other.autoApproveTools;
      this.responseLanguage = other.responseLanguage;
      this.syncBuiltinMcpConfig = other.syncBuiltinMcpConfig;
    }

    /**
     * Returns an isolated defensive copy of this state bean.
     *
     * @return copied state instance
     */
    @NotNull State copy() {
      return new State(this);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public boolean equals(Object o) {
      if (this == o) return true;
      if (o == null || getClass() != o.getClass()) return false;
      State state = (State) o;
      return alwaysOpenNewTab == state.alwaysOpenNewTab &&
          autoApproveTools == state.autoApproveTools &&
          syncBuiltinMcpConfig == state.syncBuiltinMcpConfig &&
          Objects.equals(defaultCliBackend, state.defaultCliBackend) &&
          Objects.equals(agyPath, state.agyPath) &&
          Objects.equals(copilotPath, state.copilotPath) &&
          Objects.equals(responseLanguage, state.responseLanguage);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public int hashCode() {
      return Objects.hash(
          defaultCliBackend, agyPath, copilotPath, alwaysOpenNewTab, autoApproveTools,
          responseLanguage, syncBuiltinMcpConfig
      );
    }
  }

  private static final Map<String, String> PRODUCT_MCP_SERVER_NAMES = Map.ofEntries(
      Map.entry("ai", "jetbrains-android-studio"),
      Map.entry("cl", "jetbrains-clion"),
      Map.entry("db", "jetbrains-datagrip"),
      Map.entry("ds", "jetbrains-dataspell"),
      Map.entry("go", "jetbrains-goland"),
      Map.entry("ic", "jetbrains-intellij"),
      Map.entry("ie", "jetbrains-intellij"),
      Map.entry("iu", "jetbrains-intellij"),
      Map.entry("pc", "jetbrains-pycharm"),
      Map.entry("pe", "jetbrains-pycharm"),
      Map.entry("ps", "jetbrains-phpstorm"),
      Map.entry("py", "jetbrains-pycharm"),
      Map.entry("rd", "jetbrains-rider"),
      Map.entry("rm", "jetbrains-rubymine"),
      Map.entry("rr", "jetbrains-rustrover"),
      Map.entry("ws", "jetbrains-webstorm")
  );

  private static final List<String> WINDOWS_EXECUTABLE_EXTENSIONS = List.of(".exe", ".cmd", ".bat", ".com");

  /**
   * Result of resolving a CLI executable from settings or system search paths.
   */
  public sealed interface AgyResolution {

    /**
     * A valid executable path was resolved.
     *
     * @param path       absolute path to the executable or Windows batch wrapper
     * @param configured {@code true} if taken from the user's configured setting, {@code false} if auto-detected
     */
    record Found(@NotNull String path, boolean configured) implements AgyResolution {
    }

    /**
     * An explicit path was configured in settings, but it does not point to a valid executable file.
     *
     * @param configuredPath trimmed path configured in settings
     * @param reason         human-readable explanation of why the path is invalid
     */
    record InvalidConfiguredPath(@NotNull String configuredPath, @NotNull String reason) implements AgyResolution {
    }

    /**
     * No explicit path was configured and the executable could not be auto-detected.
     */
    record NotFound() implements AgyResolution {
    }
  }

  private volatile State state = new State();

  /**
   * Creates the application settings service with default state.
   */
  public AiCliSettings() {
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public synchronized @NotNull State getState() {
    return state.copy();
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public synchronized void loadState(@NotNull State loaded) {
    State copy = loaded.copy();
    copy.defaultCliBackend = AiCliBackend.fromId(copy.defaultCliBackend).id();
    copy.agyPath = normalizeAgyPath(copy.agyPath);
    copy.copilotPath = normalizeAgyPath(copy.copilotPath);
    copy.responseLanguage = ResponseLanguage.fromId(copy.responseLanguage).id();
    state = copy;
  }

  /**
   * Atomically validates, normalizes, and swaps all settings fields from {@code updated}.
   *
   * @param updated desired settings snapshot
   */
  public synchronized void applyState(@NotNull State updated) {
    loadState(updated);
  }

  /**
   * Returns the configured default AI CLI backend, defaulting to {@link AiCliBackend#ANTIGRAVITY}.
   *
   * @return default {@link AiCliBackend}
   */
  public @NotNull AiCliSettings.AiCliBackend getDefaultCliBackend() {
    return AiCliBackend.fromId(state.defaultCliBackend);
  }

  /**
   * Updates the configured default AI CLI backend.
   *
   * @param backend target AI CLI backend, or {@code null} to reset to {@link AiCliBackend#ANTIGRAVITY}
   */
  public synchronized void setDefaultCliBackend(@Nullable AiCliSettings.AiCliBackend backend) {
    state.defaultCliBackend = (backend != null ? backend : AiCliBackend.ANTIGRAVITY).id();
  }

  /**
   * Returns the configured {@code agy} executable path, trimmed and unquoted to an empty string if unset.
   *
   * @return configured {@code agy} path, never {@code null}
   */
  public String getAgyPath() {
    return normalizeAgyPath(state.agyPath);
  }

  /**
   * Updates the configured {@code agy} executable path, stripping whitespace and surrounding double quotes.
   *
   * @param value executable path, or {@code null} to clear
   */
  public synchronized void setAgyPath(@Nullable String value) {
    state.agyPath = normalizeAgyPath(value);
  }

  /**
   * Returns the configured {@code copilot} executable path, trimmed and unquoted to an empty string if unset.
   *
   * @return configured {@code copilot} path, never {@code null}
   */
  public String getCopilotPath() {
    return normalizeAgyPath(state.copilotPath);
  }

  /**
   * Updates the configured {@code copilot} executable path, stripping whitespace and surrounding double quotes.
   *
   * @param value executable path, or {@code null} to clear
   */
  public synchronized void setCopilotPath(@Nullable String value) {
    state.copilotPath = normalizeAgyPath(value);
  }

  /**
   * Returns the configured executable path for {@code backend}.
   *
   * @param backend AI CLI backend
   * @return configured path, never {@code null}
   */
  public @NotNull String getExecutablePath(@NotNull AiCliSettings.AiCliBackend backend) {
    return switch (backend) {
      case ANTIGRAVITY -> getAgyPath();
      case COPILOT -> getCopilotPath();
    };
  }

  /**
   * Updates the configured executable path for {@code backend}.
   *
   * @param backend AI CLI backend
   * @param value   executable path, or {@code null} to clear
   */
  public void setExecutablePath(@NotNull AiCliSettings.AiCliBackend backend, @Nullable String value) {
    switch (backend) {
      case ANTIGRAVITY -> setAgyPath(value);
      case COPILOT -> setCopilotPath(value);
    }
  }

  /**
   * Normalizes a configured executable path by trimming whitespace and stripping a matching pair
   * of surrounding double quotes (such as paths pasted via Windows "Copy as path").
   *
   * @param value raw path string, or {@code null}
   * @return normalized path, never {@code null}
   */
  public static @NotNull String normalizeAgyPath(@Nullable String value) {
    String trimmed = trimToEmpty(value);
    if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
      return trimmed.substring(1, trimmed.length() - 1).trim();
    }
    return trimmed;
  }

  private static @NotNull String trimToEmpty(@Nullable String value) {
    return value != null ? value.trim() : "";
  }

  /**
   * Returns whether clicking the toolbar action always opens a new terminal tab.
   *
   * @return {@code true} to always create a new tab; {@code false} to reuse an open tab
   */
  public boolean isAlwaysOpenNewTab() {
    return state.alwaysOpenNewTab;
  }

  /**
   * Sets whether clicking the toolbar action always opens a new terminal tab.
   *
   * @param value {@code true} to always create a new tab
   */
  public synchronized void setAlwaysOpenNewTab(boolean value) {
    state.alwaysOpenNewTab = value;
  }

  /**
   * Returns whether the CLI should be launched with auto-approved tool permissions.
   *
   * @return {@code true} when auto-approve ({@code --dangerously-skip-permissions} for {@code agy}
   * or {@code --allow-all} for {@code copilot}) is enabled
   */
  public boolean isAutoApproveTools() {
    return state.autoApproveTools;
  }

  /**
   * Sets whether the CLI is launched with auto-approved tool permissions
   * ({@code --dangerously-skip-permissions} for {@code agy} or {@code --allow-all} for {@code copilot}).
   *
   * @param value {@code true} to auto-approve tool calls
   */
  public synchronized void setAutoApproveTools(boolean value) {
    state.autoApproveTools = value;
  }

  /**
   * Returns the configured IDE-scoped agent response language preference.
   *
   * @return configured {@link ResponseLanguage}, defaulting to {@link ResponseLanguage#AUTO}
   */
  public @NotNull ResponseLanguage getResponseLanguage() {
    return ResponseLanguage.fromId(state.responseLanguage);
  }

  /**
   * Sets the preferred IDE-scoped agent response language.
   *
   * @param language preferred language, or {@code null} to reset to {@link ResponseLanguage#AUTO}
   */
  public synchronized void setResponseLanguage(@Nullable ResponseLanguage language) {
    state.responseLanguage = (language != null ? language : ResponseLanguage.AUTO).id();
  }

  /**
   * Reads the configured default {@link AiCliBackend} from the running IntelliJ application, falling back
   * to {@link AiCliBackend#ANTIGRAVITY} in headless or unit-test environments without an active application.
   *
   * @return default {@link AiCliBackend}, never {@code null}
   */
  public static @NotNull AiCliBackend defaultCliBackend() {
    AiCliSettings settings = settingsOrNull();
    return settings != null ? settings.getDefaultCliBackend() : AiCliBackend.ANTIGRAVITY;
  }

  /**
   * Reads the configured {@link ResponseLanguage} from the running IntelliJ application, falling back
   * to {@link ResponseLanguage#AUTO} in headless or unit-test environments without an active application.
   *
   * @return active {@link ResponseLanguage}, never {@code null}
   */
  public static @NotNull ResponseLanguage currentResponseLanguage() {
    AiCliSettings settings = settingsOrNull();
    return settings != null ? settings.getResponseLanguage() : ResponseLanguage.AUTO;
  }

  private static @Nullable AiCliSettings settingsOrNull() {
    try {
      Application app = ApplicationManager.getApplication();
      if (app != null && !app.isDisposed()) {
        return getInstance();
      }
    } catch (Exception ignored) {
    }
    return null;
  }

  /**
   * Returns whether the IDE's built-in MCP server URL is automatically synchronized in
   * {@code mcp_config.json} and {@code mcp-config.json}.
   *
   * @return {@code true} if built-in MCP sync is enabled
   */
  public boolean isSyncBuiltinMcpConfig() {
    return state.syncBuiltinMcpConfig;
  }

  /**
   * Enables or disables automatic synchronization of the built-in JetBrains MCP server entry.
   *
   * @param value {@code true} to enable sync
   */
  public synchronized void setSyncBuiltinMcpConfig(boolean value) {
    state.syncBuiltinMcpConfig = value;
  }

  /**
   * Maps a JetBrains product code to the default built-in MCP server key in {@code mcp_config.json}
   * and {@code mcp-config.json}.
   *
   * @param productCode two-letter JetBrains build product code, or {@code null}/blank
   * @return normalized server key such as {@code "jetbrains-intellij"} or {@code "jetbrains-ide"}
   */
  public static @NotNull String defaultBuiltinMcpServerName(@Nullable String productCode) {
    if (productCode == null || productCode.isBlank()) {
      return "jetbrains-ide";
    }
    String normalized = productCode.trim().toLowerCase(Locale.ROOT);
    return PRODUCT_MCP_SERVER_NAMES.getOrDefault(normalized, "jetbrains-" + normalized);
  }

  /**
   * Returns the default {@code mcp_config.json} server key for this plugin's companion MCP server.
   *
   * @param productCode JetBrains build product code, or {@code null}/blank
   * @return companion server key ending in {@code -aicli}
   */
  public static @NotNull String defaultAssistantMcpServerName(@Nullable String productCode) {
    return defaultBuiltinMcpServerName(productCode) + "-aicli";
  }

  /**
   * Returns the default Copilot {@code mcp-config.json} server key for this plugin's companion MCP server.
   *
   * @param productCode JetBrains build product code, or {@code null}/blank
   * @return companion server key ending in {@code -aicli}
   */
  public static @NotNull String defaultCopilotMcpServerName(@Nullable String productCode) {
    return defaultAssistantMcpServerName(productCode);
  }

  /**
   * Returns the set of JetBrains product codes with explicit built-in MCP server name mappings.
   *
   * @return unmodifiable set of lowercase product codes
   */
  public static @NotNull Set<String> knownProductCodes() {
    return PRODUCT_MCP_SERVER_NAMES.keySet();
  }

  /**
   * Resolves the lowercase product code of the running JetBrains IDE, falling back to {@code "ide"}.
   *
   * @return lowercase product code, never blank
   */
  public static @NotNull String resolveProductCode() {
    try {
      ApplicationInfo info = ApplicationInfo.getInstance();
      if (info != null) {
        String code = info.getBuild().getProductCode();
        if (!code.isBlank()) {
          return code.toLowerCase(Locale.ROOT);
        }
      }
    } catch (Exception ignored) {
    }
    return "ide";
  }

  /**
   * Resolves an executable {@code agy} binary path from the configured setting or system search locations.
   *
   * <p>When an explicit path is configured in settings but invalid, returns an empty string rather than
   * silently falling back to {@code PATH}.
   *
   * @return absolute path to an executable {@code agy} binary, or an empty string if missing or invalid
   */
  public String resolvedAgyPath() {
    return resolveAgyExecutable() instanceof AgyResolution.Found(String path, boolean ignored)
        ? path
        : "";
  }

  /**
   * Resolves the {@code agy} executable from the configured path or system search locations,
   * distinguishing an invalid explicit configuration from an unconfigured missing binary.
   *
   * @return resolution outcome
   */
  public @NotNull AgyResolution resolveAgyExecutable() {
    return resolveExecutable(AiCliBackend.ANTIGRAVITY);
  }

  /**
   * Resolves the executable for {@code backend} from its configured setting or system search paths.
   *
   * @param backend target AI CLI backend
   * @return resolution outcome
   */
  public @NotNull AgyResolution resolveExecutable(@NotNull AiCliSettings.AiCliBackend backend) {
    return resolveExecutable(
        backend,
        getExecutablePath(backend),
        System.getenv("PATH"),
        System.getProperty("user.home"),
        System.getenv("LOCALAPPDATA"),
        System.getenv("APPDATA"),
        isWindows()
    );
  }

  /**
   * Resolves the {@code agy} executable using explicit test/environment inputs.
   *
   * @param configuredPath configured path setting, or {@code null}/blank
   * @param pathEnv        {@code PATH} environment variable value, or {@code null}
   * @param home           user home directory, or {@code null}
   * @param windows        whether to apply Windows executable rules
   * @return resolution outcome
   */
  static @NotNull AgyResolution resolveAgyExecutable(
      @Nullable String configuredPath,
      @Nullable String pathEnv,
      @Nullable String home,
      boolean windows
  ) {
    return resolveExecutable(AiCliBackend.ANTIGRAVITY, configuredPath, pathEnv, home, null, null, windows);
  }

  /**
   * Resolves the executable for {@code backend} using explicit test/environment inputs without an
   * {@code APPDATA} override.
   *
   * @param backend        target AI CLI backend
   * @param configuredPath configured path setting, or {@code null}/blank
   * @param pathEnv        {@code PATH} environment variable value, or {@code null}
   * @param home           user home directory, or {@code null}
   * @param localAppData   {@code LOCALAPPDATA} directory, or {@code null}
   * @param windows        whether to apply Windows executable rules
   * @return resolution outcome
   */
  static @NotNull AgyResolution resolveExecutable(
      @NotNull AiCliSettings.AiCliBackend backend,
      @Nullable String configuredPath,
      @Nullable String pathEnv,
      @Nullable String home,
      @Nullable String localAppData,
      boolean windows
  ) {
    return resolveExecutable(backend, configuredPath, pathEnv, home, localAppData, null, windows);
  }

  /**
   * Resolves the executable for {@code backend} from {@code configuredPath} (with strict
   * validation) or by probing {@code pathEnv} and OS-specific install directories.
   *
   * @param backend        target AI CLI backend
   * @param configuredPath configured path setting, or {@code null}/blank
   * @param pathEnv        {@code PATH} environment variable value, or {@code null}
   * @param home           user home directory, or {@code null}
   * @param localAppData   {@code LOCALAPPDATA} directory, or {@code null}
   * @param appData        {@code APPDATA} directory, or {@code null}
   * @param windows        whether to apply Windows executable rules
   * @return resolution outcome
   */
  static @NotNull AgyResolution resolveExecutable(
      @NotNull AiCliSettings.AiCliBackend backend,
      @Nullable String configuredPath,
      @Nullable String pathEnv,
      @Nullable String home,
      @Nullable String localAppData,
      @Nullable String appData,
      boolean windows
  ) {
    String configured = expandHomePath(normalizeAgyPath(configuredPath), home);
    if (!configured.isEmpty()) {
      File file = new File(configured);
      String reason = invalidExecutableReason(file, windows);
      if (reason != null) {
        return new AgyResolution.InvalidConfiguredPath(configured, reason);
      }
      return new AgyResolution.Found(file.getAbsolutePath(), true);
    }
    String found = findExecutableOnPath(backend, pathEnv, home, localAppData, appData, windows);
    return found != null ? new AgyResolution.Found(found, false) : new AgyResolution.NotFound();
  }

  /**
   * Expands a leading {@code ~}, {@code ~/}, or {@code ~\} prefix using {@code home} when available.
   *
   * @param path normalized path string
   * @param home user home directory, or {@code null}
   * @return expanded path string
   */
  public static @NotNull String expandHomePath(@NotNull String path, @Nullable String home) {
    if (home == null || home.isBlank()) {
      return path;
    }
    String cleanHome = home.trim();
    if ("~".equals(path)) {
      return cleanHome;
    }
    if (path.startsWith("~/") || path.startsWith("~\\")) {
      String rest = path.substring(2);
      return cleanHome.endsWith("/") || cleanHome.endsWith("\\")
          ? cleanHome + rest
          : cleanHome + File.separator + rest;
    }
    return path;
  }

  /**
   * Validates whether {@code file} points to an existing, regular, executable file for the host OS.
   *
   * @param file candidate executable file
   * @return human-readable failure reason, or {@code null} when valid
   */
  public static @Nullable String invalidExecutableReason(@NotNull File file) {
    return invalidExecutableReason(file, isWindows());
  }

  /**
   * Validates whether {@code file} points to an existing, regular, executable file for the host OS.
   *
   * @param file    candidate executable file
   * @param windows whether to enforce Windows executable extensions ({@code .exe}, {@code .cmd}, {@code .bat}, {@code .com})
   * @return human-readable failure reason, or {@code null} when valid
   */
  static @Nullable String invalidExecutableReason(@NotNull File file, boolean windows) {
    if (!file.isAbsolute()) {
      return "path must be absolute (or start with ~/)";
    }
    if (!file.exists()) {
      return "file does not exist";
    }
    if (!file.isFile()) {
      return "path is not a file";
    }
    if (!file.canExecute()) {
      return "file is not executable";
    }
    if (windows && !hasWindowsExecutableExtension(file.getName())) {
      String siblingExt = findWindowsExecutableSiblingExtension(file);
      return siblingExt != null
          ? "Windows requires an .exe, .cmd, .bat, or .com executable (try adding " + siblingExt + ")"
          : "Windows requires an .exe, .cmd, .bat, or .com executable";
    }
    return null;
  }

  private static boolean hasWindowsExecutableExtension(@NotNull String fileName) {
    String lower = fileName.toLowerCase(Locale.ROOT);
    for (String ext : WINDOWS_EXECUTABLE_EXTENSIONS) {
      if (lower.endsWith(ext)) {
        return true;
      }
    }
    return false;
  }

  private static @Nullable String findWindowsExecutableSiblingExtension(@NotNull File file) {
    File parent = file.getParentFile();
    if (parent == null) {
      return null;
    }
    String baseName = file.getName();
    for (String ext : WINDOWS_EXECUTABLE_EXTENSIONS) {
      File sibling = new File(parent, baseName + ext);
      if (sibling.isFile() && sibling.canExecute()) {
        return ext;
      }
    }
    return null;
  }

  /**
   * Returns the application-level {@link AiCliSettings} service instance.
   *
   * @return settings service instance
   */
  public static AiCliSettings getInstance() {
    Application app = ApplicationManager.getApplication();
    if (app == null || app.isDisposed()) {
      return new AiCliSettings();
    }
    try {
      AiCliSettings service = app.getService(AiCliSettings.class);
      return service != null ? service : new AiCliSettings();
    } catch (AlreadyDisposedException ignored) {
      return new AiCliSettings();
    }
  }

  /**
   * Searches the current environment {@code PATH} and common user/system bin directories for {@code agy}.
   *
   * @return path to the first executable binary found, or {@code null} if not detected
   */
  public static @Nullable String findAgyOnPath() {
    return findExecutableOnPath(AiCliBackend.ANTIGRAVITY);
  }

  /**
   * Searches the current environment {@code PATH} and common user/system bin directories for {@code backend}.
   *
   * @param backend target AI CLI backend
   * @return path to the first executable binary found, or {@code null} if not detected
   */
  public static @Nullable String findExecutableOnPath(@NotNull AiCliSettings.AiCliBackend backend) {
    return findExecutableOnPath(
        backend,
        System.getenv("PATH"),
        System.getProperty("user.home"),
        System.getenv("LOCALAPPDATA"),
        System.getenv("APPDATA"),
        isWindows()
    );
  }

  /**
   * Searches the supplied {@code PATH} and standard per-OS fallback directories for an executable {@code agy} binary.
   *
   * @param pathEnv value of the {@code PATH} environment variable, or {@code null}
   * @param home    user home directory path, or {@code null}
   * @param windows whether to search for Windows {@code agy.exe}/{@code .cmd}/{@code .bat}/{@code .com}
   *                and Windows {@code npm} fallback directory instead of Unix-only system prefixes
   * @return path to the first executable match, or {@code null} if none exists
   */
  static @Nullable String findAgyOnPath(@Nullable String pathEnv, @Nullable String home, boolean windows) {
    return findExecutableOnPath(AiCliBackend.ANTIGRAVITY, pathEnv, home, null, null, windows);
  }

  /**
   * Searches the supplied {@code PATH} and OS-specific fallback directories for {@code backend}
   * without an {@code APPDATA} override.
   *
   * @param backend      target AI CLI backend
   * @param pathEnv      value of {@code PATH}, or {@code null}
   * @param home         user home directory, or {@code null}
   * @param localAppData {@code LOCALAPPDATA} directory, or {@code null}
   * @param windows      whether to apply Windows binary candidate names and search directories
   * @return path to the first executable match, or {@code null} if none exists
   */
  static @Nullable String findExecutableOnPath(
      @NotNull AiCliSettings.AiCliBackend backend,
      @Nullable String pathEnv,
      @Nullable String home,
      @Nullable String localAppData,
      boolean windows
  ) {
    return findExecutableOnPath(backend, pathEnv, home, localAppData, null, windows);
  }

  /**
   * Searches the supplied {@code PATH} and OS-specific fallback directories for {@code backend}.
   *
   * @param backend      target AI CLI backend
   * @param pathEnv      value of {@code PATH}, or {@code null}
   * @param home         user home directory, or {@code null}
   * @param localAppData {@code LOCALAPPDATA} directory, or {@code null}
   * @param appData      {@code APPDATA} directory, or {@code null}
   * @param windows      whether to apply Windows binary candidate names and search directories
   * @return path to the first executable match, or {@code null} if none exists
   */
  static @Nullable String findExecutableOnPath(
      @NotNull AiCliSettings.AiCliBackend backend,
      @Nullable String pathEnv,
      @Nullable String home,
      @Nullable String localAppData,
      @Nullable String appData,
      boolean windows
  ) {
    List<String> binaries = backend.binaryCandidates(windows);
    String splitPattern = windows ? ";" : ":";
    String[] pathDirs = (pathEnv != null && !pathEnv.isBlank())
        ? pathEnv.split(splitPattern)
        : new String[0];
    // Preserve PATH directory priority, checking .exe before .cmd/.bat within each directory.
    Set<String> candidates = new LinkedHashSet<>();

    String cleanHome = (home != null && !home.isBlank()) ? home.trim() : null;
    for (String dir : pathDirs) {
      String cleanDir = windows ? normalizeAgyPath(dir) : dir.trim();
      if (!cleanDir.isEmpty()) {
        cleanDir = expandHomePath(cleanDir, cleanHome);
        File dirFile = new File(cleanDir);
        if (dirFile.isAbsolute()) {
          addBinaryCandidates(candidates, dirFile, binaries);
        }
      }
    }
    if (cleanHome != null) {
      addBinaryCandidates(candidates, new File(cleanHome, ".local/bin"), binaries);
    }
    if (windows) {
      String cleanAppData = normalizeAgyPath(appData);
      try {
        Path appDataDir = !cleanAppData.isEmpty()
            ? Path.of(cleanAppData)
            : (cleanHome != null ? Path.of(cleanHome, "AppData", "Roaming") : null);
        if (appDataDir != null) {
          addBinaryCandidates(candidates, appDataDir.resolve("npm").toFile(), binaries);
        }
      } catch (InvalidPathException ignored) {
        // Ignore malformed APPDATA / user.home values when probing npm fallback paths.
      }
      if (backend == AiCliBackend.COPILOT) {
        String cleanLocalAppData = normalizeAgyPath(localAppData);
        try {
          Path localAppDataDir = !cleanLocalAppData.isEmpty()
              ? Path.of(cleanLocalAppData)
              : (cleanHome != null ? Path.of(cleanHome, "AppData", "Local") : null);
          if (localAppDataDir != null) {
            addBinaryCandidates(
                candidates,
                localAppDataDir.resolve("github-copilot")
                    .resolve("jetbrains-terminal")
                    .resolve("copilot-cli-shim")
                    .resolve("v1")
                    .toFile(),
                binaries
            );
          }
        } catch (InvalidPathException ignored) {
          // Ignore malformed LOCALAPPDATA / user.home values when probing fallback shim paths.
        }
      }
    } else {
      if (cleanHome != null) {
        addBinaryCandidates(candidates, new File(cleanHome, ".volta/bin"), binaries);
        addBinaryCandidates(candidates, new File(cleanHome, ".npm-global/bin"), binaries);
      }
      for (String systemDir : List.of("/opt/homebrew/bin", "/usr/local/bin")) {
        addBinaryCandidates(candidates, new File(systemDir), binaries);
      }
    }

    for (String candidate : candidates) {
      File file = new File(candidate);
      if (file.isFile() && file.canExecute()) {
        return candidate;
      }
    }
    return null;
  }

  private static void addBinaryCandidates(Set<String> candidates, File dir, List<String> binaries) {
    for (String binary : binaries) {
      try {
        candidates.add(new File(dir, binary).toPath().normalize().toAbsolutePath().toString());
      } catch (InvalidPathException ignored) {
        candidates.add(new File(dir, binary).getAbsolutePath());
      }
    }
  }

  /**
   * Returns whether the current host operating system is Windows.
   *
   * @return {@code true} on Windows
   */
  public static boolean isWindows() {
    return SystemInfo.isWindows;
  }
}
