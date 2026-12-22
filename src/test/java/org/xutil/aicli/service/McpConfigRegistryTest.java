package org.xutil.aicli.service;

import com.google.gson.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.*;
import org.xutil.aicli.service.McpConfigRegistry.*;
import org.xutil.aicli.util.*;

import java.io.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link McpConfigRegistry}.
 */
class McpConfigRegistryTest {

  /**
   * Temporary Gemini config home directory injected by JUnit.
   */
  @TempDir
  Path geminiDir;

  /**
   * Verifies built-in server registration preserves custom headers/properties and selective shutdown cleanup.
   *
   * @throws IOException if temporary config I/O fails
   */
  @Test
  void builtinRegistrationPreservesCustomizationsAndCleanupSkipsCustomizedEntries() throws IOException {
    McpConfigRegistry registry = new McpConfigRegistry(geminiDir);
    Files.createDirectories(registry.mcpConfigFile().getParent());
    Files.writeString(registry.mcpConfigFile(), """
        {
          "mcpServers": {
            "custom-ide": {
              "type": "sse",
              "url": "http://127.0.0.1:1000/sse",
              "headers": {
                "Authorization": "Bearer secret"
              },
              "disabled": false
            }
          }
        }
        """, StandardCharsets.UTF_8);

    assertEquals(RegisterOutcome.SUCCESS, registry.registerBuiltinMcpServer("custom-ide", "http://127.0.0.1:64342/stream"));
    assertEquals(RegisterOutcome.SUCCESS, registry.registerBuiltinMcpServer("plain-ide", "http://127.0.0.1:64342/stream"));

    JsonObject root = JsonParser.parseString(Files.readString(registry.mcpConfigFile())).getAsJsonObject();
    JsonObject servers = root.getAsJsonObject("mcpServers");

    JsonObject custom = servers.getAsJsonObject("custom-ide");
    assertEquals("streamable-http", custom.get("type").getAsString());
    assertEquals("http://127.0.0.1:64342/stream", custom.get("serverUrl").getAsString());
    assertFalse(custom.has("url"));
    assertEquals("Bearer secret", custom.getAsJsonObject("headers").get("Authorization").getAsString());
    assertFalse(custom.get("disabled").getAsBoolean());

    // Non-SSE entry with custom "url" preserves it and is not treated as plain.
    assertEquals(RegisterOutcome.SUCCESS, registry.registerBuiltinMcpServer("custom-url-ide", "http://127.0.0.1:64342/stream"));
    JsonObject beforeCustomUrl = JsonParser.parseString(Files.readString(registry.mcpConfigFile())).getAsJsonObject();
    beforeCustomUrl.getAsJsonObject("mcpServers").getAsJsonObject("custom-url-ide").addProperty("url", "https://custom.local/legacy");
    Files.writeString(registry.mcpConfigFile(), beforeCustomUrl.toString(), StandardCharsets.UTF_8);
    assertEquals(RegisterOutcome.SUCCESS, registry.registerBuiltinMcpServer("custom-url-ide", "http://127.0.0.1:64343/stream"));
    JsonObject afterCustomUrl = JsonParser.parseString(Files.readString(registry.mcpConfigFile())).getAsJsonObject()
        .getAsJsonObject("mcpServers").getAsJsonObject("custom-url-ide");
    assertEquals("https://custom.local/legacy", afterCustomUrl.get("url").getAsString());

    registry.unregisterBuiltinIfPlain("custom-ide");
    registry.unregisterBuiltinIfPlain("custom-url-ide");
    registry.unregisterBuiltinIfPlain("plain-ide");

    JsonObject afterCleanup = JsonParser.parseString(Files.readString(registry.mcpConfigFile())).getAsJsonObject();
    JsonObject serversAfter = afterCleanup.getAsJsonObject("mcpServers");
    assertTrue(serversAfter.has("custom-ide"));
    assertTrue(serversAfter.has("custom-url-ide"));
    assertFalse(serversAfter.has("plain-ide"));
  }

  /**
   * Verifies concurrent multi-threaded registrations do not corrupt the MCP config file.
   *
   * @throws Exception if concurrent registration tasks fail or time out
   */
  @Test
  void concurrentRegistrationsRemainConsistent() throws Exception {
    int threadCount = 6;
    List<Future<RegisterOutcome>> futures = new ArrayList<>();
    try (ExecutorService pool = Executors.newFixedThreadPool(threadCount)) {
      for (int i = 0; i < threadCount; i++) {
        int port = 52000 + i;
        String key = "server-" + i;
        futures.add(pool.submit(() -> {
          McpConfigRegistry reg = new McpConfigRegistry(geminiDir);
          return reg.registerBuiltinMcpServer(key, "http://127.0.0.1:" + port + "/stream");
        }));
      }
      for (Future<RegisterOutcome> future : futures) {
        assertEquals(RegisterOutcome.SUCCESS, future.get(10, TimeUnit.SECONDS));
      }
    }

    JsonObject root = JsonParser.parseString(Files.readString(new McpConfigRegistry(geminiDir).mcpConfigFile()))
        .getAsJsonObject();
    JsonObject servers = root.getAsJsonObject("mcpServers");
    assertEquals(threadCount, servers.size());
  }

  /**
   * Verifies UTF-8 BOM handling, stdio-to-streamable-http migration, and per-IDE built-in key cleanup.
   *
   * @throws IOException if temporary config I/O fails
   */
  @Test
  void handlesUtf8BomStdioMigrationAndPerIdeBuiltinCleanup() throws IOException {
    McpConfigRegistry intellij = new McpConfigRegistry(geminiDir, "iu");
    McpConfigRegistry rider = new McpConfigRegistry(geminiDir, "rd");
    Files.createDirectories(intellij.mcpConfigFile().getParent());

    // Leading UTF-8 BOM should parse cleanly and legacy stdio command/args/env/cwd should be stripped on migration.
    String bomConfig = "\uFEFF" + """
        {
          "mcpServers": {
            "jetbrains-intellij": {
              "command": "npx",
              "args": ["-y", "legacy-mcp"],
              "env": {"SECRET_TOKEN": "should-be-dropped"},
              "cwd": "/legacy/dir",
              "disabled": false
            }
          }
        }
        """;
    Files.writeString(intellij.mcpConfigFile(), bomConfig, StandardCharsets.UTF_8);

    assertEquals(RegisterOutcome.SUCCESS, intellij.register("http://127.0.0.1:51001/mcp", List.of(), "tok-iu"));
    assertEquals(RegisterOutcome.SUCCESS, rider.register("http://127.0.0.1:51002/mcp", List.of(), "tok-rd"));
    assertEquals(RegisterOutcome.SUCCESS, intellij.registerBuiltinMcpServer("jetbrains-intellij", "http://127.0.0.1:64342/stream"));

    JsonObject servers = JsonParser.parseString(Files.readString(intellij.mcpConfigFile()))
        .getAsJsonObject().getAsJsonObject("mcpServers");
    JsonObject migrated = servers.getAsJsonObject("jetbrains-intellij");
    assertEquals("streamable-http", migrated.get("type").getAsString());
    assertFalse(migrated.has("command"));
    assertFalse(migrated.has("args"));
    assertFalse(migrated.has("env"));
    assertFalse(migrated.has("cwd"));
    assertFalse(migrated.get("disabled").getAsBoolean());

    // Distinct per-IDE built-in keys (e.g. "jetbrains-rider") are cleaned up when that IDE closes while another stays open.
    assertEquals(RegisterOutcome.SUCCESS, rider.registerBuiltinMcpServer("jetbrains-rider", "http://127.0.0.1:64343/stream"));
    rider.unregisterBuiltinIfPlain("jetbrains-rider", "jetbrains-rider-aicli", "http://127.0.0.1:51002/mcp", "tok-rd");
    JsonObject afterRiderClose = JsonParser.parseString(Files.readString(rider.mcpConfigFile()))
        .getAsJsonObject().getAsJsonObject("mcpServers");
    assertFalse(afterRiderClose.has("jetbrains-rider"));
    assertTrue(afterRiderClose.has("jetbrains-intellij"));
  }

  /**
   * Verifies {@link McpConfigRegistry#isPlainBuiltinEntry(JsonElement)} edge cases.
   */
  @Test
  void isPlainBuiltinEntryDetection() {
    assertFalse(McpConfigRegistry.isPlainBuiltinEntry(null));
    assertFalse(McpConfigRegistry.isPlainBuiltinEntry(new JsonArray()));
    assertTrue(McpConfigRegistry.isPlainBuiltinEntry(JsonParser.parseString(
        """
            {"type":"streamable-http","serverUrl":"http://127.0.0.1:1/stream","headers":{}}
            """)));
    assertFalse(McpConfigRegistry.isPlainBuiltinEntry(JsonParser.parseString(
        """
            {"type":"streamable-http","serverUrl":"http://127.0.0.1:1/stream","headers":{"X-Auth":"1"}}
            """)));
    assertFalse(McpConfigRegistry.isPlainBuiltinEntry(JsonParser.parseString(
        """
            {"type":"streamable-http","headers":[]}
            """)));
    assertFalse(McpConfigRegistry.isPlainBuiltinEntry(JsonParser.parseString(
        """
            {"type":"streamable-http","timeout":30}
            """)));
  }

  /**
   * Verifies entry key resolution, config/lock paths, and constructor scoping guards.
   */
  @Test
  void pathsAndEntryScoping() {
    McpConfigRegistry unscoped = new McpConfigRegistry(geminiDir);
    assertNull(unscoped.mcpEntryName());
    assertEquals(geminiDir.resolve("config").resolve("mcp_config.json"), unscoped.mcpConfigFile());
    assertEquals(geminiDir.resolve("config").resolve("mcp_config.json.lock"), unscoped.mcpConfigLockFile());
    assertThrows(IllegalStateException.class, () -> unscoped.register("http://127.0.0.1:1234/mcp"));

    McpConfigRegistry scoped = new McpConfigRegistry(geminiDir, "iu");
    assertEquals("jetbrains-intellij-aicli", scoped.mcpEntryName());
    assertThrows(IllegalArgumentException.class, () -> scoped.register("   "));
    assertThrows(IllegalArgumentException.class, () -> scoped.registerBuiltinMcpServer(" ", "http://127.0.0.1:1/stream"));
    assertThrows(IllegalArgumentException.class, () -> scoped.registerBuiltinMcpServer("key", " "));
  }

  /**
   * Verifies that malformed or unexpected JSON config shapes return {@link RegisterOutcome#UNREADABLE_CONFIG} without overwriting.
   *
   * @throws IOException if temporary config I/O fails
   */
  @Test
  void refusesToOverwriteMalformedOrInvalidConfigs() throws IOException {
    McpConfigRegistry registry = new McpConfigRegistry(geminiDir, "iu");
    Files.createDirectories(registry.mcpConfigFile().getParent());

    for (String badContent : List.of("{not valid json", "[]", "{\"mcpServers\": \"invalid\"}")) {
      Files.writeString(registry.mcpConfigFile(), badContent, StandardCharsets.UTF_8);
      assertEquals(RegisterOutcome.UNREADABLE_CONFIG, registry.register("http://127.0.0.1:9000/mcp"));
      assertEquals(badContent, Files.readString(registry.mcpConfigFile()));
    }

    // Blank config file is treated as an empty object and initialized cleanly.
    Files.writeString(registry.mcpConfigFile(), "   ", StandardCharsets.UTF_8);
    assertEquals(RegisterOutcome.SUCCESS, registry.register("http://127.0.0.1:9000/mcp"));
  }

  /**
   * Verifies registering, idempotency, preserving unrelated servers, and unregistering the assistant entry.
   *
   * @throws IOException if temporary config I/O fails
   */
  @Test
  void registerAndUnregisterPreservesOtherServers() throws IOException {
    McpConfigRegistry registry = new McpConfigRegistry(geminiDir, "rd");
    Files.createDirectories(registry.mcpConfigFile().getParent());
    Files.writeString(registry.mcpConfigFile(), """
        {
          "theme": "dark",
          "mcpServers": {
            "other-server": {
              "command": "node",
              "args": ["server.js"]
            }
          }
        }
        """, StandardCharsets.UTF_8);

    assertEquals(RegisterOutcome.SUCCESS, registry.register("http://127.0.0.1:51000/mcp"));
    assertEquals(RegisterOutcome.SUCCESS, registry.register("http://127.0.0.1:51000/mcp"));

    JsonObject root = JsonParser.parseString(Files.readString(registry.mcpConfigFile())).getAsJsonObject();
    assertEquals("dark", root.get("theme").getAsString());
    JsonObject servers = root.getAsJsonObject("mcpServers");
    assertTrue(servers.has("other-server"));

    JsonObject companionEntry = servers.getAsJsonObject("jetbrains-rider-aicli");
    assertEquals("streamable-http", companionEntry.get("type").getAsString());
    assertEquals("http://127.0.0.1:51000/mcp", companionEntry.get("serverUrl").getAsString());
    assertTrue(companionEntry.getAsJsonObject("headers").isEmpty());

    registry.unregister();
    JsonObject afterUnregister = JsonParser.parseString(Files.readString(registry.mcpConfigFile())).getAsJsonObject();
    JsonObject serversAfter = afterUnregister.getAsJsonObject("mcpServers");
    assertFalse(serversAfter.has("jetbrains-rider-aicli"));
    assertTrue(serversAfter.has("other-server"));
  }

  /**
   * Verifies registering with a per-session bearer token writes {@code headers.Authorization}.
   *
   * @throws IOException if temporary config I/O fails
   */
  @Test
  void registerWithBearerTokenWritesAuthorizationHeader() throws IOException {
    McpConfigRegistry registry = new McpConfigRegistry(geminiDir, "iu");

    assertEquals(RegisterOutcome.SUCCESS,
        registry.register("http://127.0.0.1:51000/mcp", List.of("ide_save_all"), "tok-abc"));
    JsonObject companionEntry = JsonParser.parseString(Files.readString(registry.mcpConfigFile()))
        .getAsJsonObject()
        .getAsJsonObject("mcpServers")
        .getAsJsonObject("jetbrains-intellij-aicli");
    assertEquals("Bearer tok-abc", companionEntry.getAsJsonObject("headers").get("Authorization").getAsString());
  }

  /**
   * Verifies registering eager tools writes {@code "tools": {"<name>": {"eager": true}}} and
   * re-registering without eager tools removes the {@code tools} block.
   *
   * @throws IOException if temporary config I/O fails
   */
  @Test
  void registerWithEagerToolsWritesAndClearsToolsBlock() throws IOException {
    McpConfigRegistry registry = new McpConfigRegistry(geminiDir, "iu");

    assertEquals(RegisterOutcome.SUCCESS, registry.register(
        "http://127.0.0.1:51000/mcp",
        Arrays.asList("ide_get_active_editor", "  ", null, "ide_save_all", "ide_get_active_editor")
    ));

    JsonObject companionEntry = JsonParser.parseString(Files.readString(registry.mcpConfigFile()))
        .getAsJsonObject()
        .getAsJsonObject("mcpServers")
        .getAsJsonObject("jetbrains-intellij-aicli");
    assertTrue(companionEntry.has("tools"));
    JsonObject tools = companionEntry.getAsJsonObject("tools");
    assertEquals(List.of("ide_get_active_editor", "ide_save_all"), new ArrayList<>(tools.keySet()));
    assertTrue(tools.getAsJsonObject("ide_get_active_editor").get("eager").getAsBoolean());
    assertTrue(tools.getAsJsonObject("ide_save_all").get("eager").getAsBoolean());

    // Toggling eager tools off removes the tools block.
    assertEquals(RegisterOutcome.SUCCESS, registry.register("http://127.0.0.1:51000/mcp", List.of()));
    JsonObject afterDisable = JsonParser.parseString(Files.readString(registry.mcpConfigFile()))
        .getAsJsonObject()
        .getAsJsonObject("mcpServers")
        .getAsJsonObject("jetbrains-intellij-aicli");
    assertFalse(afterDisable.has("tools"));
  }

  /**
   * Verifies token/URL-scoped unregistration preserves a newer session's entry across dynamic reloads.
   *
   * @throws IOException if temporary config I/O fails
   */
  @Test
  void scopedUnregisterOnlyRemovesMatchingSessionEntry() throws IOException {
    McpConfigRegistry registry = new McpConfigRegistry(geminiDir, "iu");
    assertEquals(RegisterOutcome.SUCCESS,
        registry.register("http://127.0.0.1:51001/mcp", List.of(), "new-token"));

    // Late unregister from an older session URL or token must leave the newer entry untouched.
    registry.unregister("http://127.0.0.1:51000/mcp", "old-token");
    registry.unregister("http://127.0.0.1:51001/mcp", "old-token");
    JsonObject stillPresent = JsonParser.parseString(Files.readString(registry.mcpConfigFile()))
        .getAsJsonObject().getAsJsonObject("mcpServers");
    assertTrue(stillPresent.has("jetbrains-intellij-aicli"));

    // Unauthenticated scoped unregister must not delete an entry secured with a bearer token.
    registry.unregister("http://127.0.0.1:51001/mcp", null);
    JsonObject stillAuthenticated = JsonParser.parseString(Files.readString(registry.mcpConfigFile()))
        .getAsJsonObject().getAsJsonObject("mcpServers");
    assertTrue(stillAuthenticated.has("jetbrains-intellij-aicli"));

    // Matching URL + token removes the entry cleanly.
    registry.unregister("http://127.0.0.1:51001/mcp", "new-token");
    JsonObject afterOwned = JsonParser.parseString(Files.readString(registry.mcpConfigFile()))
        .getAsJsonObject().getAsJsonObject("mcpServers");
    assertFalse(afterOwned.has("jetbrains-intellij-aicli"));
  }

  /**
   * Verifies Copilot {@code mcp-config.json} registration, {@code $COPILOT_HOME} resolution,
   * built-in entry alignment even when another entry (e.g. {@code "idea"}) targets the same URL,
   * and scoped cleanup.
   *
   * @param copilotDir JUnit temporary Copilot directory
   * @throws IOException if temporary config I/O fails
   */
  @Test
  void copilotFormatRegistrationAndBuiltinAlignment(@TempDir Path copilotDir) throws IOException {
    assertEquals(Path.of("C:/custom/copilot"), McpConfigRegistry.defaultCopilotDir(" C:/custom/copilot ", "C:/Users/me"));
    assertEquals(Path.of("C:/Users/me", ".copilot"), McpConfigRegistry.defaultCopilotDir("  ", "C:/Users/me"));

    McpConfigRegistry registry = new McpConfigRegistry(copilotDir, "iu", ConfigFormat.COPILOT);
    assertEquals(copilotDir.resolve("mcp-config.json"), registry.mcpConfigFile());
    assertEquals("jetbrains-intellij-aicli", registry.mcpEntryName());

    assertEquals(RegisterOutcome.SUCCESS,
        registry.register("http://127.0.0.1:53000/mcp", List.of("ide_get_active_editor"), "cop-tok"));
    JsonObject servers = JsonParser.parseString(Files.readString(registry.mcpConfigFile()))
        .getAsJsonObject().getAsJsonObject("mcpServers");
    JsonObject companion = servers.getAsJsonObject("jetbrains-intellij-aicli");
    assertEquals("http", companion.get("type").getAsString());
    assertEquals("http://127.0.0.1:53000/mcp", companion.get("url").getAsString());
    assertFalse(companion.has("serverUrl"));
    assertEquals("Bearer cop-tok", companion.getAsJsonObject("headers").get("Authorization").getAsString());
    assertEquals(List.of("*"), JsonUtils.optStringList(companion, "tools"));

    // Built-in sync writes "jetbrains-intellij" even when another entry (such as JetBrains' "idea") targets the same URL.
    JsonObject ideaEntry = new JsonObject();
    ideaEntry.addProperty("type", "http");
    ideaEntry.addProperty("url", "http://127.0.0.1:64343/stream");
    servers.add("idea", ideaEntry);
    JsonObject rootWithIdea = new JsonObject();
    rootWithIdea.add("mcpServers", servers);
    Files.writeString(registry.mcpConfigFile(), rootWithIdea.toString(), StandardCharsets.UTF_8);

    assertEquals(RegisterOutcome.SUCCESS,
        registry.registerBuiltinMcpServer("jetbrains-intellij", "http://127.0.0.1:64343/stream"));
    JsonObject withBuiltin = JsonParser.parseString(Files.readString(registry.mcpConfigFile()))
        .getAsJsonObject().getAsJsonObject("mcpServers");
    assertTrue(withBuiltin.has("idea"));
    assertEquals("http://127.0.0.1:64343/stream",
        withBuiltin.getAsJsonObject("jetbrains-intellij").get("url").getAsString());
    assertEquals(List.of("*"), JsonUtils.optStringList(withBuiltin.getAsJsonObject("jetbrains-intellij"), "tools"));

    // Custom tools list on built-in Copilot entry is preserved and blocks plain cleanup, while plain ["*"] cleans up.
    JsonObject customToolsBuiltin = new JsonObject();
    customToolsBuiltin.addProperty("type", "http");
    customToolsBuiltin.addProperty("url", "http://127.0.0.1:64343/stream");
    JsonArray customToolsArr = new JsonArray();
    customToolsArr.add("get_file_text");
    customToolsBuiltin.add("tools", customToolsArr);
    withBuiltin.add("custom-tools-ide", customToolsBuiltin);
    JsonObject rootWithCustomTools = new JsonObject();
    rootWithCustomTools.add("mcpServers", withBuiltin);
    Files.writeString(registry.mcpConfigFile(), rootWithCustomTools.toString(), StandardCharsets.UTF_8);

    registry.unregister("http://127.0.0.1:53000/mcp", "cop-tok");
    registry.unregisterBuiltinIfPlain("jetbrains-intellij");
    registry.unregisterBuiltinIfPlain("custom-tools-ide");
    JsonObject afterUnregister = JsonParser.parseString(Files.readString(registry.mcpConfigFile()))
        .getAsJsonObject().getAsJsonObject("mcpServers");
    assertFalse(afterUnregister.has("jetbrains-intellij-aicli"));
    assertFalse(afterUnregister.has("jetbrains-intellij"));
    assertTrue(afterUnregister.has("custom-tools-ide"));
    assertTrue(afterUnregister.has("idea"));
  }

  /**
   * Verifies Copilot {@code mcp-config.json} parses JSONC comments and trailing commas while
   * preserving {@code //} inside quoted URLs.
   *
   * @param copilotDir JUnit temporary Copilot directory
   * @throws IOException if temporary config I/O fails
   */
  @Test
  void copilotFormatParsesJsoncCommentsAndTrailingCommas(@TempDir Path copilotDir) throws IOException {
    McpConfigRegistry registry = new McpConfigRegistry(copilotDir, "iu", ConfigFormat.COPILOT);
    Files.createDirectories(copilotDir);
    Files.writeString(registry.mcpConfigFile(), """
        // User Copilot MCP config
        {
          /* Block comment */
          "mcpServers": {
            "remote": {
              "type": "http",
              "url": "https://example.com/mcp", // inline comment
            },
          },
        }
        """, StandardCharsets.UTF_8);

    assertEquals(RegisterOutcome.SUCCESS,
        registry.register("http://127.0.0.1:53001/mcp", List.of("ide_save_all"), "tok-jsonc"));
    JsonObject servers = JsonParser.parseString(Files.readString(registry.mcpConfigFile()))
        .getAsJsonObject().getAsJsonObject("mcpServers");
    assertEquals("https://example.com/mcp", servers.getAsJsonObject("remote").get("url").getAsString());
    assertEquals("http://127.0.0.1:53001/mcp",
        servers.getAsJsonObject("jetbrains-intellij-aicli").get("url").getAsString());

    // Block comments between adjacent JSON tokens must not glue tokens together.
    assertEquals("[1 2, true false]",
        McpConfigRegistry.stripJsoncCommentsAndTrailingCommas("[1/*c*/2, true/*c*/false]"));

    // Unterminated block comments (including "/*/") must not be stripped as valid comments.
    Files.writeString(registry.mcpConfigFile(), "{/*/}", StandardCharsets.UTF_8);
    assertEquals(RegisterOutcome.UNREADABLE_CONFIG,
        registry.register("http://127.0.0.1:53001/mcp", List.of(), "tok-jsonc"));
  }

  /**
   * Verifies that {@code unregister*} does not create directories or lock files when the config file is absent.
   *
   * @param tempDir JUnit temporary directory
   */
  @Test
  void unregisterWhenConfigMissingDoesNotCreateLockFileOrDirectory(@TempDir Path tempDir) {
    Path missingBaseDir = tempDir.resolve("nonexistent-copilot");
    McpConfigRegistry registry = new McpConfigRegistry(missingBaseDir, "iu", ConfigFormat.COPILOT);
    registry.unregister();
    registry.unregister("http://127.0.0.1:1234/mcp", "tok");
    registry.unregisterBuiltinIfPlain("jetbrains-intellij");

    assertFalse(Files.exists(missingBaseDir));
    assertFalse(Files.exists(registry.mcpConfigLockFile()));
  }

  /**
   * Verifies {@code hasMatchingEntry} detects missing, mismatched, or externally removed companion entries.
   *
   * @param tempDir JUnit temporary directory
   */
  @Test
  void hasMatchingEntryDetectsPresenceAndMismatch(@TempDir Path tempDir) {
    McpConfigRegistry registry = new McpConfigRegistry(tempDir, "iu");
    assertFalse(registry.hasMatchingEntry("http://127.0.0.1:51000/mcp", "tok-1"));

    assertEquals(RegisterOutcome.SUCCESS, registry.register("http://127.0.0.1:51000/mcp", List.of(), "tok-1"));
    assertTrue(registry.hasMatchingEntry("http://127.0.0.1:51000/mcp", "tok-1"));
    assertFalse(registry.hasMatchingEntry("http://127.0.0.1:51001/mcp", "tok-1"));
    assertFalse(registry.hasMatchingEntry("http://127.0.0.1:51000/mcp", "tok-2"));

    registry.unregister("http://127.0.0.1:51000/mcp", "tok-1");
    assertTrue(Files.exists(registry.mcpConfigFile()));
    assertFalse(registry.hasMatchingEntry("http://127.0.0.1:51000/mcp", "tok-1"));
  }

  /**
   * Verifies {@code canonicalLockKey} stays stable before and after missing parent directories are created.
   *
   * @param tempDir JUnit temporary directory
   * @throws IOException if creating temporary directories or files fails
   */
  @Test
  void canonicalLockKeyIsStableAcrossParentDirectoryCreation(@TempDir Path tempDir) throws IOException {
    Path nestedConfig = tempDir.resolve("nested").resolve("config").resolve("mcp_config.json");
    Path beforeCreate = McpConfigRegistry.canonicalLockKey(nestedConfig);

    Files.createDirectories(nestedConfig.getParent());
    Path afterDirCreate = McpConfigRegistry.canonicalLockKey(nestedConfig);
    assertEquals(beforeCreate, afterDirCreate);

    Files.writeString(nestedConfig, "{}", StandardCharsets.UTF_8);
    Path afterFileCreate = McpConfigRegistry.canonicalLockKey(nestedConfig);
    assertEquals(beforeCreate, afterFileCreate);
  }

  /**
   * Verifies invalid {@code COPILOT_HOME} falls back to {@code ~/.copilot}, writes disable HTML
   * escaping, and comment-only Copilot JSONC files are not overwritten as empty.
   *
   * @param tempDir JUnit temporary directory
   * @throws IOException if reading or writing config files fails
   */
  @Test
  void copilotEnvFallbackNoHtmlEscapingAndCommentOnlyRefusal(@TempDir Path tempDir) throws IOException {
    assertEquals(tempDir.resolve(".copilot"), McpConfigRegistry.defaultCopilotDir("bad\0path", tempDir.toString()));

    McpConfigRegistry agy = new McpConfigRegistry(tempDir, "iu");
    Files.createDirectories(agy.mcpConfigFile().getParent());
    Files.writeString(
        agy.mcpConfigFile(),
        "{\"mcpServers\":{\"other\":{\"url\":\"http://localhost/mcp?a=1&b=2\"}}}",
        StandardCharsets.UTF_8
    );
    assertEquals(RegisterOutcome.SUCCESS, agy.register("http://127.0.0.1:51000/mcp", List.of(), "tok"));
    String written = Files.readString(agy.mcpConfigFile(), StandardCharsets.UTF_8);
    assertTrue(written.contains("http://localhost/mcp?a=1&b=2"), written);
    assertFalse(written.contains("\\u003d"), written);
    assertFalse(written.contains("\\u0026"), written);

    Path copilotDir = tempDir.resolve("copilot-comments");
    McpConfigRegistry copilot = new McpConfigRegistry(copilotDir, "iu", ConfigFormat.COPILOT);
    Files.createDirectories(copilot.mcpConfigFile().getParent());
    Files.writeString(copilot.mcpConfigFile(), "// keep this comment\n", StandardCharsets.UTF_8);
    assertEquals(RegisterOutcome.UNREADABLE_CONFIG, copilot.register("http://127.0.0.1:51000/mcp", List.of(), "tok"));
    assertEquals("// keep this comment\n", Files.readString(copilot.mcpConfigFile(), StandardCharsets.UTF_8));
  }

  /**
   * Verifies {@link McpConfigRegistry#resolveLockFile(Path, Path)} targets the canonical file's
   * lock when the config path or a parent directory is a symbolic link and falls back to the
   * default lock otherwise.
   *
   * @param tempDir JUnit temporary directory
   * @throws IOException if temporary file operations fail
   */
  @Test
  void resolveLockFileFollowsSymlinkTarget(@TempDir Path tempDir) throws IOException {
    Path regular = tempDir.resolve("config").resolve("mcp_config.json");
    Path defaultLock = tempDir.resolve("config").resolve("mcp_config.json.lock");
    Path expectedRegularLock = McpConfigRegistry.canonicalLockKey(regular);
    assertEquals(expectedRegularLock.resolveSibling(expectedRegularLock.getFileName() + ".lock"),
        McpConfigRegistry.resolveLockFile(regular, defaultLock));

    Path realDir = Files.createDirectories(tempDir.resolve("dotfiles"));
    Path realFile = Files.writeString(realDir.resolve("mcp_config.json"), "{}", StandardCharsets.UTF_8);
    Path linkDir = Files.createDirectories(tempDir.resolve("linked").resolve("config"));
    Path linkFile = linkDir.resolve("mcp_config.json");
    Path linkDefaultLock = linkDir.resolve("mcp_config.json.lock");
    Path symlinkedParent = tempDir.resolve("linked-dir");
    try {
      Files.createSymbolicLink(linkFile, realFile);
      Files.createSymbolicLink(symlinkedParent, realDir);
    } catch (UnsupportedOperationException | IOException e) {
      Assumptions.abort("Symbolic links are not permitted in this environment: " + e.getMessage());
    }
    Path expectedRealLock = realFile.resolveSibling("mcp_config.json.lock");
    assertEquals(expectedRealLock, McpConfigRegistry.resolveLockFile(linkFile, linkDefaultLock));
    assertEquals(expectedRealLock, McpConfigRegistry.resolveLockFile(
        symlinkedParent.resolve("mcp_config.json"), symlinkedParent.resolve("mcp_config.json.lock")));
  }
}
