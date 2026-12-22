package org.xutil.aicli.service;

import com.google.gson.*;
import com.intellij.openapi.diagnostic.*;
import org.jetbrains.annotations.*;
import org.xutil.aicli.settings.*;
import org.xutil.aicli.util.*;

import java.io.*;
import java.nio.channels.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.*;
import java.util.function.*;

/**
 * Manages {@code streamable-http} / {@code http} server entries in {@code ~/.gemini/config/mcp_config.json}
 * or {@code ~/.copilot/mcp-config.json} safely across threads and multiple concurrent JetBrains IDE
 * processes using both an in-process {@link ReentrantLock} and an OS {@link FileLock}.
 */
final class McpConfigRegistry {

  /**
   * Target MCP configuration file layout and entry schema.
   */
  enum ConfigFormat {
    /**
     * Antigravity CLI format ({@code ~/.gemini/config/mcp_config.json}) using {@code streamable-http} and {@code serverUrl}.
     */
    GEMINI("streamable-http", "serverUrl", Set.of("type", "serverUrl", "headers")),
    /**
     * Copilot CLI format ({@code mcp-config.json}) using {@code http}, {@code url}, and {@code tools: ["*"]}.
     */
    COPILOT("http", "url", Set.of("type", "url", "headers"));

    private final String typeValue;
    private final String urlField;
    private final Set<String> managedBuiltinKeys;

    ConfigFormat(
        @NotNull String typeValue,
        @NotNull String urlField,
        @NotNull Set<String> managedBuiltinKeys
    ) {
      this.typeValue = typeValue;
      this.urlField = urlField;
      this.managedBuiltinKeys = managedBuiltinKeys;
    }

    /**
     * Returns the JSON {@code type} field value written for servers in this config format.
     *
     * @return server transport type string
     */
    @NotNull String typeValue() {
      return typeValue;
    }

    /**
     * Returns the JSON property name used for the server endpoint URL.
     *
     * @return URL property name
     */
    @NotNull String urlField() {
      return urlField;
    }

    /**
     * Returns the JSON property names managed on a built-in server entry under this format.
     *
     * @return unmodifiable set of managed JSON property names
     */
    @NotNull Set<String> managedBuiltinKeys() {
      return managedBuiltinKeys;
    }

    /**
     * Resolves the MCP config file path under {@code baseDir}.
     *
     * @param baseDir base CLI config directory
     * @return config file path
     */
    @NotNull Path configFile(@NotNull Path baseDir) {
      return switch (this) {
        case GEMINI -> baseDir.resolve("config").resolve("mcp_config.json");
        case COPILOT -> baseDir.resolve("mcp-config.json");
      };
    }

    /**
     * Resolves the lock file path under {@code baseDir}.
     *
     * @param baseDir base CLI config directory
     * @return lock file path
     */
    @NotNull Path lockFile(@NotNull Path baseDir) {
      return switch (this) {
        case GEMINI -> baseDir.resolve("config").resolve("mcp_config.json.lock");
        case COPILOT -> baseDir.resolve("mcp-config.json.lock");
      };
    }

    /**
     * Returns the companion MCP server entry name for the given JetBrains product code.
     *
     * @param productCode short JetBrains product code (e.g. {@code "iu"}, {@code "rd"})
     * @return companion MCP entry name
     */
    @NotNull String companionEntryName(@NotNull String productCode) {
      return switch (this) {
        case GEMINI -> AiCliSettings.defaultAssistantMcpServerName(productCode);
        case COPILOT -> AiCliSettings.defaultCopilotMcpServerName(productCode);
      };
    }
  }

  private static final Logger LOG = Logger.getInstance(McpConfigRegistry.class);
  private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
  // Serializes threads in this JVM per config file before acquiring the OS FileLock.
  private static final ConcurrentMap<Path, ReentrantLock> IN_PROCESS_LOCKS = new ConcurrentHashMap<>();

  /**
   * Maximum time in milliseconds to wait for the config lock during normal registration.
   */
  static final long LOCK_TIMEOUT_MS = 5000L;
  private static final long SHUTDOWN_LOCK_TIMEOUT_MS = 1000L;
  private static final long LOCK_INITIAL_BACKOFF_MS = 25L;
  private static final long LOCK_MAX_BACKOFF_MS = 500L;
  private static final int MAX_MOVE_RETRIES = 3;
  private static final long MOVE_RETRY_BASE_DELAY_MS = 20L;

  /**
   * Outcome of attempting to read, lock, and update an MCP config file.
   */
  enum RegisterOutcome {
    /**
     * Entry was written or already up to date.
     */
    SUCCESS,
    /**
     * Existing config file could not be parsed or had a non-object {@code mcpServers} member.
     */
    UNREADABLE_CONFIG,
    /**
     * Atomic file write or rename failed.
     */
    WRITE_FAILED,
    /**
     * Timed out waiting for the in-process or OS file lock.
     */
    LOCK_TIMEOUT,
    /**
     * File locking failed or was interrupted.
     */
    LOCK_UNAVAILABLE
  }

  private final Path baseDir;
  private final ConfigFormat format;
  private final @Nullable String mcpEntryName;

  /**
   * Creates a Gemini-format registry scoped to managing custom/built-in server keys in {@code baseDir}.
   *
   * @param baseDir base {@code .gemini} directory
   */
  McpConfigRegistry(@NotNull Path baseDir) {
    this(baseDir, ConfigFormat.GEMINI);
  }

  /**
   * Creates a registry with the specified {@code format} scoped to managing custom/built-in server keys.
   *
   * @param baseDir base config directory ({@code ~/.gemini} or {@code ~/.copilot})
   * @param format  target config format
   */
  McpConfigRegistry(@NotNull Path baseDir, @NotNull ConfigFormat format) {
    this.baseDir = baseDir;
    this.format = format;
    this.mcpEntryName = null;
  }

  /**
   * Creates an IDE-scoped Gemini-format registry managing both the companion {@code -aicli} entry for
   * {@code productCode} and optional built-in server entries in {@code baseDir}.
   *
   * @param baseDir     base {@code .gemini} directory
   * @param productCode JetBrains product code used to derive the assistant entry key
   */
  McpConfigRegistry(@NotNull Path baseDir, @NotNull String productCode) {
    this(baseDir, productCode, ConfigFormat.GEMINI);
  }

  /**
   * Creates an IDE-scoped registry managing both the companion entry for {@code productCode} and
   * optional built-in server entries in {@code baseDir}.
   *
   * @param baseDir     base config directory ({@code ~/.gemini} or {@code ~/.copilot})
   * @param productCode JetBrains product code used to derive the assistant entry key
   * @param format      target config format
   */
  McpConfigRegistry(@NotNull Path baseDir, @NotNull String productCode, @NotNull ConfigFormat format) {
    this.baseDir = baseDir;
    this.format = format;
    this.mcpEntryName = format.companionEntryName(productCode);
  }

  /**
   * Returns the target {@link ConfigFormat} used by this registry.
   *
   * @return config format
   */
  @NotNull ConfigFormat format() {
    return format;
  }

  /**
   * Returns the base configuration directory managed by this registry.
   *
   * @return base config directory ({@code ~/.gemini} or Copilot home)
   */
  @NotNull Path baseDir() {
    return baseDir;
  }

  /**
   * Returns the IDE-scoped assistant entry key in {@code mcpServers}, or {@code null} if unscoped.
   *
   * @return assistant MCP entry key, or {@code null}
   */
  @Nullable String mcpEntryName() {
    return mcpEntryName;
  }

  /**
   * Returns the default {@code ~/.gemini} directory path.
   *
   * @return path to {@code ~/.gemini}
   */
  static Path defaultGeminiDir() {
    return Path.of(System.getProperty("user.home"), ".gemini");
  }

  /**
   * Returns the Copilot CLI home directory ({@code $COPILOT_HOME} when set, otherwise {@code ~/.copilot}).
   *
   * @return path to Copilot home directory
   */
  static Path defaultCopilotDir() {
    return defaultCopilotDir(System.getenv("COPILOT_HOME"), System.getProperty("user.home"));
  }

  /**
   * Resolves the Copilot CLI home directory from an explicit {@code COPILOT_HOME} value, falling
   * back to {@code <userHome>/.copilot}.
   *
   * @param copilotHomeEnv value of {@code $COPILOT_HOME}, or {@code null}/blank/invalid
   * @param userHome       fallback user home directory
   * @return path to Copilot home directory
   */
  static Path defaultCopilotDir(@Nullable String copilotHomeEnv, @NotNull String userHome) {
    if (copilotHomeEnv != null && !copilotHomeEnv.isBlank()) {
      try {
        return Path.of(copilotHomeEnv.trim());
      } catch (InvalidPathException e) {
        LOG.warn("Ignoring invalid COPILOT_HOME value '" + copilotHomeEnv + "': " + e.getMessage());
      }
    }
    return Path.of(userHome, ".copilot");
  }

  /**
   * Returns the path to the managed MCP config file ({@code config/mcp_config.json} or {@code mcp-config.json}).
   *
   * @return path to the config file
   */
  Path mcpConfigFile() {
    return format.configFile(baseDir);
  }

  /**
   * Returns the default companion lock file path used to synchronize writes to the MCP config file
   * (when the config file or a parent directory is a symlink, writes lock the canonical target's
   * sibling {@code .lock} file via {@link #effectiveLockFile()}).
   *
   * @return path to the default lock file
   */
  Path mcpConfigLockFile() {
    return format.lockFile(baseDir);
  }

  /**
   * Registers or updates this IDE's companion {@code -aicli} MCP server entry in the target MCP config file.
   *
   * @param streamUrl non-blank Streamable HTTP endpoint URL
   * @return registration outcome
   * @throws IllegalStateException    if this registry was constructed without a {@code productCode}
   * @throws IllegalArgumentException if {@code streamUrl} is blank
   */
  @NotNull RegisterOutcome register(@NotNull String streamUrl) {
    return register(streamUrl, List.of());
  }

  /**
   * Registers or updates this IDE's companion {@code -aicli} MCP server entry in the target MCP config file
   * (marking the specified tools {@code "eager": true} for Gemini, or {@code "tools": ["*"]} for Copilot).
   *
   * @param streamUrl      non-blank Streamable HTTP endpoint URL
   * @param eagerToolNames tool names to mark {@code "eager": true} (Gemini) or force {@code "tools": ["*"]} (Copilot); empty leaves Gemini {@code tools} unset and defaults missing Copilot {@code tools} to {@code ["*"]}
   * @return registration outcome
   * @throws IllegalStateException    if this registry was constructed without a {@code productCode}
   * @throws IllegalArgumentException if {@code streamUrl} is blank
   */
  @NotNull RegisterOutcome register(@NotNull String streamUrl, @NotNull Collection<String> eagerToolNames) {
    return register(streamUrl, eagerToolNames, null);
  }

  /**
   * Registers or updates this IDE's companion {@code -aicli} MCP server entry in the target MCP config file
   * (marking the specified tools {@code "eager": true} for Gemini, or {@code "tools": ["*"]} for Copilot)
   * and sets a per-session {@code Authorization: Bearer <token>} header.
   *
   * @param streamUrl      non-blank Streamable HTTP endpoint URL
   * @param eagerToolNames tool names to mark {@code "eager": true} (Gemini) or force {@code "tools": ["*"]} (Copilot); empty leaves Gemini {@code tools} unset and defaults missing Copilot {@code tools} to {@code ["*"]}
   * @param bearerToken    optional bearer token written to {@code headers.Authorization}
   * @return registration outcome
   * @throws IllegalStateException    if this registry was constructed without a {@code productCode}
   * @throws IllegalArgumentException if {@code streamUrl} is blank
   */
  @NotNull RegisterOutcome register(
      @NotNull String streamUrl,
      @NotNull Collection<String> eagerToolNames,
      @Nullable String bearerToken
  ) {
    if (mcpEntryName == null) {
      throw new IllegalStateException("IDE-scoped register() requires productCode");
    }
    String url = requireNonBlank(streamUrl, "MCP server URL must not be blank");
    List<String> normalizedTools = normalizeToolNames(eagerToolNames);
    String token = (bearerToken != null && !bearerToken.isBlank()) ? bearerToken : null;
    return upsertServer(mcpEntryName, url, false, normalizedTools, token,
        () -> LOG.info("Registered MCP entry '" + mcpEntryName + "' -> " + url
            + (normalizedTools.isEmpty() ? "" : " (" + normalizedTools.size() + " eager tools)")));
  }

  /**
   * Registers or updates a built-in JetBrains MCP server entry while preserving any existing
   * custom {@code headers} or extra properties on that entry.
   *
   * @param serverKey non-blank key under {@code mcpServers}
   * @param streamUrl non-blank Streamable HTTP endpoint URL
   * @return registration outcome
   * @throws IllegalArgumentException if {@code serverKey} or {@code streamUrl} is blank
   */
  @NotNull RegisterOutcome registerBuiltinMcpServer(@NotNull String serverKey, @NotNull String streamUrl) {
    String key = requireNonBlank(serverKey, "Built-in MCP server key must not be blank");
    String url = requireNonBlank(streamUrl, "Built-in MCP server URL must not be blank");
    return upsertServer(key, url, true, List.of(), null,
        () -> LOG.info("Aligned built-in " + (format == ConfigFormat.COPILOT ? "Copilot " : "")
            + "MCP entry '" + key + "' -> " + url));
  }

  private RegisterOutcome upsertServer(
      String key,
      String streamUrl,
      boolean preserveExisting,
      List<String> eagerToolNames,
      @Nullable String bearerToken,
      Runnable onWritten
  ) {
    return mutateMcpServers(LOCK_TIMEOUT_MS, true, servers -> {
      JsonElement current = servers.get(key);
      JsonObject existingObj = preserveExisting && current != null && current.isJsonObject()
          ? current.getAsJsonObject()
          : null;
      JsonObject desired = buildDesiredEntry(existingObj, streamUrl, eagerToolNames, bearerToken, format);
      if (desired.equals(current)) {
        return false;
      }
      servers.add(key, desired);
      return true;
    }, onWritten);
  }

  /**
   * Returns {@code true} if the target config file currently contains this IDE's companion
   * {@code -aicli} entry matching {@code expectedStreamUrl} and {@code expectedBearerToken}.
   *
   * @param expectedStreamUrl   stream URL owned by the active session
   * @param expectedBearerToken bearer token owned by the active session, or {@code null}
   * @return {@code true} if the matching entry is present on disk
   */
  boolean hasMatchingEntry(@NotNull String expectedStreamUrl, @Nullable String expectedBearerToken) {
    if (mcpEntryName == null || !Files.exists(mcpConfigFile())) {
      return false;
    }
    JsonObject root = readExistingMcpConfig();
    if (root == null) {
      return false;
    }
    JsonElement serversElem = root.get("mcpServers");
    if (serversElem == null || !serversElem.isJsonObject()) {
      return false;
    }
    String token = (expectedBearerToken != null && !expectedBearerToken.isBlank()) ? expectedBearerToken : null;
    return matchesOwnedEntry(serversElem.getAsJsonObject().get(mcpEntryName), expectedStreamUrl, token);
  }

  /**
   * Removes this IDE's companion {@code -aicli} MCP entry from the target MCP config file if present.
   */
  void unregister() {
    if (mcpEntryName != null) {
      removeEntryIf(mcpEntryName, ignored -> true,
          "Removed MCP entry '" + mcpEntryName + "' from " + mcpConfigFile().getFileName());
    }
  }

  /**
   * Removes this IDE's companion {@code -aicli} MCP entry only if it still matches the URL and
   * bearer token registered by the disposing server instance (preventing late dynamic-reload
   * cleanup from deleting a newly loaded instance's active entry).
   *
   * @param expectedStreamUrl   stream URL registered by the disposing instance
   * @param expectedBearerToken bearer token registered by the disposing instance, or {@code null}
   */
  void unregister(@NotNull String expectedStreamUrl, @Nullable String expectedBearerToken) {
    if (mcpEntryName != null) {
      removeEntryIf(mcpEntryName,
          element -> matchesOwnedEntry(element, expectedStreamUrl, expectedBearerToken),
          "Removed MCP entry '" + mcpEntryName + "' from " + mcpConfigFile().getFileName());
    }
  }

  private boolean matchesOwnedEntry(
      @Nullable JsonElement element,
      @NotNull String expectedStreamUrl,
      @Nullable String expectedBearerToken
  ) {
    if (element == null || !element.isJsonObject()) {
      return false;
    }
    JsonObject obj = element.getAsJsonObject();
    if (!expectedStreamUrl.equals(JsonUtils.optString(obj, format.urlField()))) {
      return false;
    }
    JsonObject headers = JsonUtils.optObject(obj, "headers");
    if (expectedBearerToken != null && !expectedBearerToken.isBlank()) {
      return ("Bearer " + expectedBearerToken).equals(JsonUtils.optString(headers, "Authorization"));
    }
    return JsonUtils.optString(headers, "Authorization") == null;
  }

  /**
   * Removes a built-in MCP server entry during shutdown only if it contains no custom headers,
   * custom {@code tools}, or extra user-defined properties.
   *
   * @param serverKey entry key under {@code mcpServers}
   * @return outcome of the unregistration attempt
   */
  RegisterOutcome unregisterBuiltinIfPlain(@NotNull String serverKey) {
    return unregisterBuiltinIfPlain(serverKey, null, null, null);
  }

  /**
   * Removes a plain built-in MCP server entry during shutdown unless a newer session's companion
   * {@code -aicli} entry is already registered in the target MCP config file.
   *
   * @param serverKey              built-in entry key under {@code mcpServers}
   * @param companionEntryName     companion {@code -aicli} key to guard against, or {@code null}
   * @param expectedCompanionUrl   stream URL owned by the disposing session, or {@code null}
   * @param expectedCompanionToken bearer token owned by the disposing session, or {@code null}
   * @return outcome of the unregistration attempt
   */
  RegisterOutcome unregisterBuiltinIfPlain(
      @NotNull String serverKey,
      @Nullable String companionEntryName,
      @Nullable String expectedCompanionUrl,
      @Nullable String expectedCompanionToken
  ) {
    String key = serverKey.trim();
    if (key.isEmpty()) {
      return RegisterOutcome.SUCCESS;
    }
    return removeKeyIf(key, servers -> {
      JsonElement existing = servers.get(key);
      if (existing == null || !isPlainBuiltinEntry(existing, format)) {
        return false;
      }
      if (companionEntryName != null) {
        JsonElement companion = servers.get(companionEntryName);
        if (companion != null && (expectedCompanionUrl == null
            || !matchesOwnedEntry(companion, expectedCompanionUrl, expectedCompanionToken))) {
          return false;
        }
      }
      return true;
    }, "Removed plain built-in MCP entry '" + key + "' from " + mcpConfigFile().getFileName());
  }

  private void removeEntryIf(String key, Predicate<JsonElement> predicate, String logMessage) {
    removeKeyIf(key, servers -> {
      JsonElement existing = servers.get(key);
      return existing != null && predicate.test(existing);
    }, logMessage);
  }

  private RegisterOutcome removeKeyIf(String key, Predicate<JsonObject> shouldRemove, String logMessage) {
    RegisterOutcome outcome = mutateMcpServers(SHUTDOWN_LOCK_TIMEOUT_MS, false, servers -> {
      if (!shouldRemove.test(servers)) {
        return false;
      }
      servers.remove(key);
      return true;
    }, () -> LOG.info(logMessage));
    if (outcome != RegisterOutcome.SUCCESS) {
      LOG.warn("Failed to remove MCP entry '" + key + "' from " + mcpConfigFile().getFileName() + ": " + outcome);
    }
    return outcome;
  }

  /**
   * Returns {@code true} if {@code element} is a JSON object containing only managed keys and at
   * most an empty {@code headers} object.
   *
   * @param element JSON element to inspect
   * @return {@code true} if safe to delete automatically on shutdown
   */
  static boolean isPlainBuiltinEntry(@Nullable JsonElement element) {
    return isPlainBuiltinEntry(element, ConfigFormat.GEMINI);
  }

  /**
   * Returns {@code true} if {@code element} is a JSON object containing only format-managed keys,
   * an empty {@code headers} object (if present), and for Copilot at most {@code "tools": ["*"]}.
   *
   * @param element JSON element to inspect
   * @param format  target MCP config format
   * @return {@code true} if safe to delete automatically on shutdown
   */
  static boolean isPlainBuiltinEntry(@Nullable JsonElement element, @NotNull ConfigFormat format) {
    if (element == null || !element.isJsonObject()) {
      return false;
    }
    Set<String> managedKeys = format.managedBuiltinKeys();
    for (Map.Entry<String, JsonElement> prop : element.getAsJsonObject().entrySet()) {
      String key = prop.getKey();
      if ("headers".equals(key)) {
        JsonElement headers = prop.getValue();
        if (!headers.isJsonObject() || !headers.getAsJsonObject().isEmpty()) {
          return false;
        }
      } else if (format == ConfigFormat.COPILOT && "tools".equals(key)) {
        if (!isWildcardToolsArray(prop.getValue())) {
          return false;
        }
      } else if (!managedKeys.contains(key)) {
        return false;
      }
    }
    return true;
  }

  private static boolean isWildcardToolsArray(@Nullable JsonElement element) {
    if (element == null || !element.isJsonArray()) {
      return false;
    }
    JsonArray arr = element.getAsJsonArray();
    return arr.size() == 1
        && arr.get(0).isJsonPrimitive()
        && arr.get(0).getAsJsonPrimitive().isString()
        && "*".equals(arr.get(0).getAsString());
  }

  private static JsonArray wildcardToolsArray() {
    JsonArray tools = new JsonArray();
    tools.add("*");
    return tools;
  }

  private static JsonObject buildDesiredEntry(
      @Nullable JsonObject existing,
      @NotNull String streamUrl,
      @NotNull List<String> eagerToolNames,
      @Nullable String bearerToken,
      @NotNull ConfigFormat format
  ) {
    JsonObject entry = new JsonObject();
    entry.addProperty("type", format.typeValue());
    entry.addProperty(format.urlField(), streamUrl);

    JsonElement existingHeaders = existing != null ? existing.get("headers") : null;
    JsonObject headers = existingHeaders != null && existingHeaders.isJsonObject()
        ? existingHeaders.getAsJsonObject().deepCopy()
        : new JsonObject();
    if (bearerToken != null) {
      headers.addProperty("Authorization", "Bearer " + bearerToken);
    }
    entry.add("headers", headers);

    if (!eagerToolNames.isEmpty()) {
      if (format == ConfigFormat.COPILOT) {
        entry.add("tools", wildcardToolsArray());
      } else {
        JsonObject tools = new JsonObject();
        for (String toolName : eagerToolNames) {
          JsonObject toolConfig = new JsonObject();
          toolConfig.addProperty("eager", true);
          tools.add(toolName, toolConfig);
        }
        entry.add("tools", tools);
      }
    } else if (format == ConfigFormat.COPILOT && (existing == null || !existing.has("tools"))) {
      entry.add("tools", wildcardToolsArray());
    }

    if (existing != null) {
      String existingType = JsonUtils.optString(existing, "type");
      boolean migratingFromSse = "sse".equalsIgnoreCase(existingType);
      boolean migratingFromStdio = "stdio".equalsIgnoreCase(existingType)
          || "local".equalsIgnoreCase(existingType)
          || (existingType == null && existing.has("command"));
      Set<String> managedKeys = format.managedBuiltinKeys();
      for (Map.Entry<String, JsonElement> prop : existing.entrySet()) {
        String key = prop.getKey();
        if (managedKeys.contains(key)) {
          continue;
        }
        // Drop legacy transport fields when upgrading an SSE or stdio/local entry.
        if (migratingFromSse && format == ConfigFormat.GEMINI && "url".equals(key)) {
          continue;
        }
        if (migratingFromSse && format == ConfigFormat.COPILOT && "serverUrl".equals(key)) {
          continue;
        }
        if (migratingFromStdio && ("command".equals(key) || "args".equals(key) || "env".equals(key) || "cwd".equals(key))) {
          continue;
        }
        entry.add(key, prop.getValue().deepCopy());
      }
    }
    return entry;
  }

  private static List<String> normalizeToolNames(@NotNull Collection<String> toolNames) {
    if (toolNames.isEmpty()) {
      return List.of();
    }
    Set<String> unique = new LinkedHashSet<>();
    for (String name : toolNames) {
      if (name != null) {
        String trimmed = name.trim();
        if (!trimmed.isEmpty()) {
          unique.add(trimmed);
        }
      }
    }
    return List.copyOf(unique);
  }

  private static String requireNonBlank(String value, String message) {
    String trimmed = value.trim();
    if (trimmed.isEmpty()) {
      throw new IllegalArgumentException(message);
    }
    return trimmed;
  }

  /**
   * Resolves the lock file path actually used to synchronize writes, following symlinks on the
   * config file or its parent directories via {@link #canonicalLockKey(Path)}.
   *
   * @return effective lock file path
   */
  Path effectiveLockFile() {
    return resolveLockFile(mcpConfigFile(), mcpConfigLockFile());
  }

  /**
   * Resolves the lock file path for {@code configFile}, targeting the canonical path's sibling
   * {@code .lock} file (following symlinks on the file itself or its existing parent directories)
   * and falling back to {@code defaultLockFile} if no filename segment is present.
   *
   * @param configFile      target MCP config file path
   * @param defaultLockFile default lock file path next to {@code configFile}
   * @return lock file path to synchronize cross-process writes
   */
  static @NotNull Path resolveLockFile(@NotNull Path configFile, @NotNull Path defaultLockFile) {
    Path canonical = canonicalLockKey(configFile);
    Path fileName = canonical.getFileName();
    return fileName != null ? canonical.resolveSibling(fileName + ".lock") : defaultLockFile;
  }

  private ReentrantLock inProcessLock() {
    return IN_PROCESS_LOCKS.computeIfAbsent(canonicalLockKey(mcpConfigFile()), ignored -> new ReentrantLock());
  }

  /**
   * Resolves a canonical lock-map key for {@code path} by running {@code toRealPath()} on its
   * nearest existing ancestor and re-attaching any not-yet-created segments, so lock keys remain
   * identical before and after parent directories are created.
   *
   * @param path target config file path
   * @return canonicalized path suitable for the in-process lock map
   */
  static @NotNull Path canonicalLockKey(@NotNull Path path) {
    Path normalized = path.toAbsolutePath().normalize();
    Deque<Path> missingSegments = new ArrayDeque<>();
    Path cur = normalized;
    while (cur != null && !Files.exists(cur)) {
      Path name = cur.getFileName();
      if (name != null) {
        missingSegments.addFirst(name);
      }
      cur = cur.getParent();
    }
    if (cur == null) {
      return normalized;
    }
    Path resolved = cur;
    try {
      resolved = cur.toRealPath();
    } catch (IOException ignored) {
    }
    for (Path segment : missingSegments) {
      resolved = resolved.resolve(segment);
    }
    return resolved;
  }

  private @NotNull RegisterOutcome mutateMcpServers(
      long timeoutMs,
      boolean createIfMissing,
      @NotNull Predicate<JsonObject> mutator,
      @NotNull Runnable onWritten
  ) {
    Path configFile = mcpConfigFile();
    String fileName = configFile.getFileName().toString();
    long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    ReentrantLock inProcessLock = inProcessLock();
    try {
      if (!inProcessLock.tryLock(timeoutMs, TimeUnit.MILLISECONDS)) {
        LOG.warn("Timed out waiting " + timeoutMs + "ms for in-process " + fileName + " lock");
        return RegisterOutcome.LOCK_TIMEOUT;
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return RegisterOutcome.LOCK_UNAVAILABLE;
    }

    try {
      if (!createIfMissing && !Files.exists(configFile)) {
        return RegisterOutcome.SUCCESS;
      }
      Path lockFile = effectiveLockFile();
      if (lockFile.getParent() != null) {
        createRestrictedDirectories(lockFile.getParent());
      }
      try (RandomAccessFile raf = new RandomAccessFile(lockFile.toFile(), "rw")) {
        FileLock lock = tryAcquireFileLock(raf.getChannel(), deadlineNanos, timeoutMs, fileName);
        if (lock == null) {
          return RegisterOutcome.LOCK_TIMEOUT;
        }
        try (lock) {
          JsonObject root = readExistingMcpConfig();
          if (root == null) {
            return RegisterOutcome.UNREADABLE_CONFIG;
          }
          JsonObject servers = JsonUtils.optObject(root, "mcpServers");
          if (!mutator.test(servers)) {
            return RegisterOutcome.SUCCESS;
          }
          root.add("mcpServers", servers);
          if (!writeConfigAtomically(root)) {
            return RegisterOutcome.WRITE_FAILED;
          }
          onWritten.run();
          return RegisterOutcome.SUCCESS;
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return RegisterOutcome.LOCK_UNAVAILABLE;
    } catch (OverlappingFileLockException | IOException e) {
      LOG.warn("File locking unavailable for " + fileName + ": " + e.getMessage(), e);
      return RegisterOutcome.LOCK_UNAVAILABLE;
    } finally {
      inProcessLock.unlock();
    }
  }

  @SuppressWarnings("BusyWait")
  private static @Nullable FileLock tryAcquireFileLock(
      FileChannel channel,
      long deadlineNanos,
      long timeoutMs,
      @NotNull String fileName
  ) throws IOException, InterruptedException {
    long backoff = LOCK_INITIAL_BACKOFF_MS;
    while (true) {
      FileLock lock = null;
      try {
        lock = channel.tryLock();
      } catch (OverlappingFileLockException ignored) {
        // Another thread in the same JVM (e.g., a previous plugin classloader during reload) holds the lock.
      }
      if (lock != null) {
        return lock;
      }
      long remainingNanos = deadlineNanos - System.nanoTime();
      if (remainingNanos <= 0) {
        LOG.warn("Timed out waiting " + timeoutMs + "ms for " + fileName + " lock");
        return null;
      }
      Thread.sleep(Math.min(backoff, Math.max(TimeUnit.NANOSECONDS.toMillis(remainingNanos), 1L)));
      backoff = Math.min(backoff * 2, LOCK_MAX_BACKOFF_MS);
    }
  }

  private @Nullable JsonObject readExistingMcpConfig() {
    Path configFile = mcpConfigFile();
    if (!Files.exists(configFile)) {
      return new JsonObject();
    }
    String fileName = configFile.getFileName().toString();
    try {
      String text = Files.readString(configFile, StandardCharsets.UTF_8);
      if (text.startsWith("\uFEFF")) {
        text = text.substring(1);
      }
      boolean hadContent = !text.isBlank();
      if (format == ConfigFormat.COPILOT) {
        text = stripJsoncCommentsAndTrailingCommas(text);
      }
      if (text.isBlank()) {
        if (hadContent) {
          LOG.warn(fileName + " contains only comments/whitespace; refusing to overwrite");
          return null;
        }
        return new JsonObject();
      }
      JsonElement parsed = JsonParser.parseString(text);
      if (!parsed.isJsonObject()) {
        LOG.warn(fileName + " is not a JSON object, it is a " + parsed.getClass().getSimpleName());
        return null;
      }
      JsonObject obj = parsed.getAsJsonObject();
      JsonElement mcpServers = obj.get("mcpServers");
      if (mcpServers != null && !mcpServers.isJsonObject()) {
        LOG.warn(fileName + "'s `mcpServers` is not a JSON object; refusing to overwrite");
        return null;
      }
      return obj;
    } catch (Exception e) {
      LOG.warn(fileName + " parsing failed: " + e.getMessage(), e);
      return null;
    }
  }

  /**
   * Strips JSONC line/block comments and trailing commas outside string literals so Copilot's
   * {@code mcp-config.json} (which allows VS Code-style JSONC) parses cleanly with Gson.
   *
   * @param input raw JSON/JSONC content
   * @return strict JSON string suitable for Gson parsing
   */
  static @NotNull String stripJsoncCommentsAndTrailingCommas(@NotNull String input) {
    StringBuilder withoutComments = new StringBuilder(input.length());
    boolean inString = false;
    boolean escaped = false;
    int len = input.length();
    for (int i = 0; i < len; i++) {
      char c = input.charAt(i);
      if (inString) {
        withoutComments.append(c);
        if (escaped) {
          escaped = false;
        } else if (c == '\\') {
          escaped = true;
        } else if (c == '"') {
          inString = false;
        }
        continue;
      }
      if (c == '"') {
        inString = true;
        withoutComments.append(c);
        continue;
      }
      if (c == '/' && i + 1 < len) {
        char next = input.charAt(i + 1);
        if (next == '/') {
          i += 2;
          while (i < len && input.charAt(i) != '\n' && input.charAt(i) != '\r') {
            i++;
          }
          if (i < len) {
            withoutComments.append(input.charAt(i));
          }
          continue;
        }
        if (next == '*') {
          int close = input.indexOf("*/", i + 2);
          if (close < 0) {
            withoutComments.append(input, i, len);
            break;
          }
          // Replace block comments with a space so adjacent tokens (e.g. 1/*c*/2) cannot merge.
          withoutComments.append(' ');
          i = close + 1;
          continue;
        }
      }
      withoutComments.append(c);
    }

    String noComments = withoutComments.toString();
    StringBuilder result = new StringBuilder(noComments.length());
    inString = false;
    escaped = false;
    int noCommentsLen = noComments.length();
    for (int i = 0; i < noCommentsLen; i++) {
      char c = noComments.charAt(i);
      if (inString) {
        result.append(c);
        if (escaped) {
          escaped = false;
        } else if (c == '\\') {
          escaped = true;
        } else if (c == '"') {
          inString = false;
        }
        continue;
      }
      if (c == '"') {
        inString = true;
        result.append(c);
        continue;
      }
      if (c == ',') {
        int j = i + 1;
        while (j < noCommentsLen && Character.isWhitespace(noComments.charAt(j))) {
          j++;
        }
        if (j < noCommentsLen && (noComments.charAt(j) == '}' || noComments.charAt(j) == ']')) {
          continue;
        }
      }
      result.append(c);
    }
    return result.toString();
  }

  private boolean writeConfigAtomically(JsonObject root) {
    Path configFile = mcpConfigFile();
    Path targetFile = configFile;
    if (Files.isSymbolicLink(configFile)) {
      try {
        targetFile = configFile.toRealPath();
      } catch (IOException e) {
        LOG.warn("Refusing to replace dangling symlink " + configFile + ": " + e.getMessage());
        return false;
      }
    }
    Path parentDir = targetFile.getParent();
    Path tmp = (parentDir != null ? parentDir : Path.of("."))
        .resolve(targetFile.getFileName() + ".tmp." + ProcessHandle.current().pid() + "." + System.nanoTime());
    try {
      if (parentDir != null) {
        createRestrictedDirectories(parentDir);
      }
      writeRestrictedTempFile(tmp, PRETTY_GSON.toJson(root));
      moveWithWindowsRetry(tmp, targetFile);
      return true;
    } catch (Exception e) {
      LOG.warn("Failed to write " + configFile.getFileName() + ": " + e.getMessage(), e);
      try {
        Files.deleteIfExists(tmp);
      } catch (Exception ignored) {
      }
      return false;
    }
  }

  @SuppressWarnings("BusyWait")
  private static void moveWithWindowsRetry(@NotNull Path source, @NotNull Path target) throws IOException {
    for (int attempt = 0; attempt < MAX_MOVE_RETRIES; attempt++) {
      try {
        try {
          Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
          Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
        return;
      } catch (AccessDeniedException e) {
        if (attempt == MAX_MOVE_RETRIES - 1) {
          throw e;
        }
        try {
          Thread.sleep(MOVE_RETRY_BASE_DELAY_MS * (attempt + 1));
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          throw e;
        }
      }
    }
  }

  private static void createRestrictedDirectories(@NotNull Path dir) throws IOException {
    List<Path> created = new ArrayList<>();
    for (Path cur = dir; cur != null && !Files.exists(cur); cur = cur.getParent()) {
      created.add(cur);
    }
    Files.createDirectories(dir);
    if (!created.isEmpty() && FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
      Set<PosixFilePermission> perms = PosixFilePermissions.fromString("rwx------");
      for (Path p : created) {
        try {
          Files.setPosixFilePermissions(p, perms);
        } catch (UnsupportedOperationException | IOException ignored) {
        }
      }
    }
  }

  private static void writeRestrictedTempFile(@NotNull Path file, @NotNull String content) throws IOException {
    if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
      Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
      Files.writeString(
          file,
          content,
          StandardCharsets.UTF_8,
          StandardOpenOption.WRITE,
          StandardOpenOption.TRUNCATE_EXISTING
      );
      return;
    }
    Files.writeString(file, content, StandardCharsets.UTF_8);
  }
}
