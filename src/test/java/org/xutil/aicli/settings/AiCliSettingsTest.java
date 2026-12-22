package org.xutil.aicli.settings;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.*;
import org.xutil.aicli.action.*;
import org.xutil.aicli.service.*;
import org.xutil.aicli.settings.AiCliSettings.*;
import org.xutil.aicli.settings.AiCliSettingsConfigurable.*;
import org.xutil.aicli.vcs.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link AiCliSettings}.
 */
class AiCliSettingsTest {

  /**
   * Verifies that {@code findAgyOnPath} respects PATH order, checks {@code ~/.local/bin}, and skips directories.
   *
   * @param tempDir JUnit temporary directory
   * @throws IOException if creating test executables fails
   */
  @Test
  void findAgyOnPathFindsExecutableInPathOrderAndHomeFallback(@TempDir Path tempDir) throws IOException {
    Path firstDir = Files.createDirectory(tempDir.resolve("first"));
    Path secondDir = Files.createDirectory(tempDir.resolve("second"));
    Path homeDir = Files.createDirectory(tempDir.resolve("home"));
    Path localBin = Files.createDirectories(homeDir.resolve(".local").resolve("bin"));

    String binaryName = AiCliSettings.isWindows() ? "agy.exe" : "agy";
    boolean windowsMode = AiCliSettings.isWindows();

    // Directory named "agy" must be ignored in favor of actual executable files.
    Files.createDirectory(firstDir.resolve(binaryName));
    Path secondBin = createExecutableFile(secondDir.resolve(binaryName));
    Path homeBin = createExecutableFile(localBin.resolve(binaryName));

    String pathEnv = firstDir + File.pathSeparator + secondDir;
    assertEquals(secondBin.toAbsolutePath().toString(),
        AiCliSettings.findAgyOnPath(pathEnv, homeDir.toString(), windowsMode));

    assertEquals(homeBin.toAbsolutePath().toString(),
        AiCliSettings.findAgyOnPath("", homeDir.toString(), windowsMode));

    assertNull(AiCliSettings.findAgyOnPath(firstDir.toString(), tempDir.resolve("emptyHome").toString(), windowsMode));
  }

  /**
   * Verifies Windows binary preference ({@code .exe} &gt; {@code .cmd} &gt; {@code .bat}) and {@code PATH} order.
   *
   * @param tempDir JUnit temporary directory
   * @throws IOException if creating test executables fails
   */
  @Test
  void findAgyOnPathSupportsWindowsCmdAndBatInPathOrder(@TempDir Path tempDir) throws IOException {
    Path firstDir = Files.createDirectory(tempDir.resolve("first"));
    Path secondDir = Files.createDirectory(tempDir.resolve("second"));

    Path firstCmd = createExecutableFile(firstDir.resolve("agy.cmd"));
    Path firstBat = createExecutableFile(firstDir.resolve("agy.bat"));
    Path secondExe = createExecutableFile(secondDir.resolve("agy.exe"));

    // Earlier PATH directory wins even when a later directory has .exe.
    assertEquals(firstCmd.toAbsolutePath().toString(),
        AiCliSettings.findAgyOnPath(firstDir + File.pathSeparator + secondDir, null, true));

    // Within the same directory, .exe > .cmd > .bat.
    Files.delete(firstCmd);
    assertEquals(firstBat.toAbsolutePath().toString(),
        AiCliSettings.findAgyOnPath(firstDir.toString(), null, true));

    Path firstExe = createExecutableFile(firstDir.resolve("agy.exe"));
    assertEquals(firstExe.toAbsolutePath().toString(),
        AiCliSettings.findAgyOnPath(firstDir.toString(), null, true));
    assertEquals(secondExe.toAbsolutePath().toString(),
        AiCliSettings.findAgyOnPath(secondDir.toString(), null, true));
    assertEquals(secondExe.toAbsolutePath().toString(),
        AiCliSettings.findAgyOnPath("\"" + secondDir + "\"", null, true));
  }

  /**
   * Verifies shortcut summary formatting across unbound, primary-only, Ask-only, and multi-action bindings.
   */
  @Test
  void formatShortcutSummaryCoversSingleAndMultipleBoundActions() {
    assertEquals("Not set", AiCliSettingsConfigurable.formatShortcutSummary(Map.of()));
    assertEquals("Ctrl+Alt+G", AiCliSettingsConfigurable.formatShortcutSummary(
        Map.of("Open AI CLI", "Ctrl+Alt+G")
    ));
    assertEquals("Ask AI CLI…: Ctrl+Alt+A", AiCliSettingsConfigurable.formatShortcutSummary(
        Map.of("Ask AI CLI…", "Ctrl+Alt+A")
    ));

    Map<String, String> multi = new LinkedHashMap<>();
    multi.put("Open AI CLI", "Ctrl+Alt+G");
    multi.put("AI CLI: Review", "Ctrl+Alt+R");
    assertEquals(
        "Open AI CLI: Ctrl+Alt+G, AI CLI: Review: Ctrl+Alt+R",
        AiCliSettingsConfigurable.formatShortcutSummary(multi)
    );
  }

  /**
   * Verifies that {@code loadState} and setters trim whitespace and coerce {@code null} to empty strings.
   */
  @Test
  void loadStateAndSettersNormalizeStrings() {
    AiCliSettings settings = new AiCliSettings();
    State loaded = new State();
    loaded.agyPath = "  /usr/local/bin/agy  ";
    loaded.alwaysOpenNewTab = true;
    loaded.autoApproveTools = true;
    loaded.responseLanguage = "  FRENCH  ";
    loaded.syncBuiltinMcpConfig = false;

    settings.loadState(loaded);
    assertEquals("/usr/local/bin/agy", settings.getAgyPath());
    assertTrue(settings.isAlwaysOpenNewTab());
    assertTrue(settings.isAutoApproveTools());
    assertEquals(ResponseLanguage.FRENCH, settings.getResponseLanguage());
    assertFalse(settings.isSyncBuiltinMcpConfig());

    settings.setAgyPath("  \"C:\\Program Files\\agy\\agy.cmd\"  ");
    assertEquals("C:\\Program Files\\agy\\agy.cmd", settings.getAgyPath());

    settings.setAgyPath("  \"\"  ");
    assertEquals("", settings.getAgyPath());

    settings.setAgyPath(null);
    assertEquals("", settings.getAgyPath());

    assertEquals(ResponseLanguage.AUTO, ResponseLanguage.fromId(null));
    assertEquals(ResponseLanguage.AUTO, ResponseLanguage.fromId("  "));
    assertEquals(ResponseLanguage.AUTO, ResponseLanguage.fromId("unknown"));
    assertEquals(ResponseLanguage.DUTCH, ResponseLanguage.fromId("Dutch"));
    assertEquals(ResponseLanguage.ENGLISH, ResponseLanguage.fromId("English"));
    assertEquals(ResponseLanguage.FRENCH, ResponseLanguage.fromId("french"));
    assertEquals(ResponseLanguage.GERMAN, ResponseLanguage.fromId("  GERMAN  "));

    settings.setResponseLanguage(ResponseLanguage.ENGLISH);
    assertEquals(ResponseLanguage.ENGLISH, settings.getResponseLanguage());
    settings.setResponseLanguage(null);
    assertEquals(ResponseLanguage.AUTO, settings.getResponseLanguage());
    assertEquals(ResponseLanguage.AUTO, AiCliSettings.currentResponseLanguage());
  }

  /**
   * Verifies default built-in and companion MCP server name mappings for known and unknown product codes.
   */
  @Test
  void productCodeMappings() {
    assertEquals("jetbrains-intellij", AiCliSettings.defaultBuiltinMcpServerName("IU"));
    assertEquals("jetbrains-intellij", AiCliSettings.defaultBuiltinMcpServerName("ic"));
    assertEquals("jetbrains-rider", AiCliSettings.defaultBuiltinMcpServerName("RD"));
    assertEquals("jetbrains-pycharm", AiCliSettings.defaultBuiltinMcpServerName("py"));
    assertEquals("jetbrains-ide", AiCliSettings.defaultBuiltinMcpServerName(null));
    assertEquals("jetbrains-ide", AiCliSettings.defaultBuiltinMcpServerName("  "));
    assertEquals("jetbrains-xy", AiCliSettings.defaultBuiltinMcpServerName("XY"));

    assertEquals("jetbrains-intellij-aicli", AiCliSettings.defaultAssistantMcpServerName("iu"));
    assertEquals("jetbrains-rider-aicli", AiCliSettings.defaultAssistantMcpServerName("rd"));
    assertTrue(AiCliSettings.knownProductCodes().contains("iu"));
  }

  /**
   * Verifies tilde home expansion in explicit {@code agy} paths.
   *
   * @param tempDir JUnit temporary directory
   * @throws IOException if creating test executables fails
   */
  @Test
  void resolveAgyExecutableExpandsHomeTilde(@TempDir Path tempDir) throws IOException {
    Path localBin = Files.createDirectories(tempDir.resolve(".local").resolve("bin"));
    String binaryName = AiCliSettings.isWindows() ? "agy.exe" : "agy";
    Path bin = createExecutableFile(localBin.resolve(binaryName));

    assertEquals(
        new AgyResolution.Found(bin.toAbsolutePath().toString(), true),
        AiCliSettings.resolveAgyExecutable("~/.local/bin/" + binaryName, null, tempDir.toString(), AiCliSettings.isWindows())
    );
  }

  /**
   * Verifies explicit {@code agy} path resolution returns explicit errors instead of falling back to {@code PATH}.
   *
   * @param tempDir JUnit temporary directory
   * @throws IOException if creating test executables fails
   */
  @Test
  void resolveAgyExecutableRejectsInvalidConfiguredPathWithoutPathFallback(@TempDir Path tempDir) throws IOException {
    Path pathDir = Files.createDirectory(tempDir.resolve("bin"));
    String binaryName = AiCliSettings.isWindows() ? "agy.exe" : "agy";
    Path pathBin = createExecutableFile(pathDir.resolve(binaryName));

    // Blank configuration uses auto-detection on PATH.
    assertEquals(
        new AgyResolution.Found(pathBin.toAbsolutePath().toString(), false),
        AiCliSettings.resolveAgyExecutable("  ", pathDir.toString(), null, AiCliSettings.isWindows())
    );
    assertEquals(
        new AgyResolution.NotFound(),
        AiCliSettings.resolveAgyExecutable("", tempDir.toString(), null, AiCliSettings.isWindows())
    );

    // Valid configured path takes precedence and is marked configured=true.
    Path customBin = createExecutableFile(tempDir.resolve("custom-" + binaryName));
    assertEquals(
        new AgyResolution.Found(customBin.toAbsolutePath().toString(), true),
        AiCliSettings.resolveAgyExecutable(" " + customBin + " ", pathDir.toString(), null, AiCliSettings.isWindows())
    );

    // Missing or directory configured paths must fail explicitly without falling back to pathBin.
    Path missing = tempDir.resolve("missing-" + binaryName);
    AgyResolution missingRes = AiCliSettings.resolveAgyExecutable(
        missing.toString(), pathDir.toString(), null, AiCliSettings.isWindows());
    assertInstanceOf(AgyResolution.InvalidConfiguredPath.class, missingRes);
    assertEquals(missing.toString(), ((AgyResolution.InvalidConfiguredPath) missingRes).configuredPath());

    AgyResolution dirRes = AiCliSettings.resolveAgyExecutable(
        pathDir.toString(), pathDir.toString(), null, AiCliSettings.isWindows());
    assertInstanceOf(AgyResolution.InvalidConfiguredPath.class, dirRes);

    // resolvedAgyPath() must return "" when the configured path is invalid even if PATH has agy.
    AiCliSettings settings = new AiCliSettings();
    settings.setAgyPath(missing.toString());
    assertEquals("", settings.resolvedAgyPath());
  }

  /**
   * Verifies default values, equality, and hashCode behavior of {@link State}.
   */
  @Test
  void stateDefaultsAndEquality() {
    State a = new State();
    State b = new State();

    assertEquals(AiCliBackend.ANTIGRAVITY.id(), a.defaultCliBackend);
    assertEquals("", a.agyPath);
    assertEquals("", a.copilotPath);
    assertFalse(a.alwaysOpenNewTab);
    assertFalse(a.autoApproveTools);
    assertEquals("auto", a.responseLanguage);
    assertTrue(a.syncBuiltinMcpConfig);
    assertEquals(a, b);
    assertEquals(a.hashCode(), b.hashCode());

    b.autoApproveTools = true;
    assertNotEquals(a, b);

    // getState() and loadState() must isolate internal State from external mutation.
    AiCliSettings settings = new AiCliSettings();
    State exported = settings.getState();
    exported.agyPath = "/mutated/externally";
    assertEquals("", settings.getAgyPath());

    State input = new State();
    input.agyPath = "  /opt/agy  ";
    settings.loadState(input);
    input.agyPath = "/mutated/after/load";
    assertEquals("/opt/agy", settings.getAgyPath());

    State bulk = new State();
    bulk.defaultCliBackend = "copilot";
    bulk.copilotPath = " \"/usr/bin/copilot\" ";
    bulk.alwaysOpenNewTab = true;
    bulk.autoApproveTools = true;
    bulk.responseLanguage = "french";
    bulk.syncBuiltinMcpConfig = false;
    settings.applyState(bulk);
    assertEquals(AiCliBackend.COPILOT, settings.getDefaultCliBackend());
    assertEquals("/usr/bin/copilot", settings.getCopilotPath());
    assertTrue(settings.isAlwaysOpenNewTab());
    assertTrue(settings.isAutoApproveTools());
    assertEquals(ResponseLanguage.FRENCH, settings.getResponseLanguage());
    assertFalse(settings.isSyncBuiltinMcpConfig());
  }

  /**
   * Verifies Windows configured executable extension validation and sibling suggestion (e.g. npm shims).
   *
   * @param tempDir JUnit temporary directory
   * @throws IOException if creating test executables fails
   */
  @Test
  void windowsExecutableValidationRejectsExtensionlessShimAndSuggestsSibling(@TempDir Path tempDir) throws IOException {
    Path npmDir = Files.createDirectory(tempDir.resolve("npm"));
    Path extensionlessShim = createExecutableFile(npmDir.resolve("agy"));

    // Extensionless script is valid on Unix, but rejected on Windows.
    assertNull(AiCliSettings.invalidExecutableReason(extensionlessShim.toFile(), false));
    String noSiblingReason = AiCliSettings.invalidExecutableReason(extensionlessShim.toFile(), true);
    assertNotNull(noSiblingReason);
    assertFalse(noSiblingReason.contains("try adding"));

    // When agy.cmd sits next to agy (like npm installs), suggest .cmd and accept quoted .cmd paths.
    Path cmdWrapper = createExecutableFile(npmDir.resolve("agy.cmd"));
    String withSiblingReason = AiCliSettings.invalidExecutableReason(extensionlessShim.toFile(), true);
    assertNotNull(withSiblingReason);
    assertTrue(withSiblingReason.contains(".cmd"));

    assertEquals(
        new AgyResolution.Found(cmdWrapper.toAbsolutePath().toString(), true),
        AiCliSettings.resolveAgyExecutable("\"" + cmdWrapper + "\"", null, null, true)
    );

    String relativeReason = AiCliSettings.invalidExecutableReason(new File("agy"), false);
    assertNotNull(relativeReason);
    assertTrue(relativeReason.contains("absolute"));
  }

  /**
   * Verifies fallback executable discovery in Windows {@code %APPDATA%\npm} and Unix {@code ~/.volta/bin}.
   *
   * @param tempDir JUnit temporary directory
   * @throws IOException if creating test executables fails
   */
  @Test
  void findExecutableOnPathChecksNpmAndVoltaFallbacks(@TempDir Path tempDir) throws IOException {
    Path appData = Files.createDirectory(tempDir.resolve("AppData"));
    Path winNpm = Files.createDirectories(appData.resolve("npm"));
    Path winCopilot = createExecutableFile(winNpm.resolve("copilot.cmd"));
    assertEquals(
        winCopilot.toAbsolutePath().toString(),
        AiCliSettings.findExecutableOnPath(AiCliBackend.COPILOT, "", null, null, appData.toString(), true)
    );
    assertEquals(
        new AgyResolution.Found(winCopilot.toAbsolutePath().toString(), false),
        AiCliSettings.resolveExecutable(AiCliBackend.COPILOT, "", "", null, null, appData.toString(), true)
    );

    Path home = Files.createDirectory(tempDir.resolve("home"));
    Path voltaBin = Files.createDirectories(home.resolve(".volta").resolve("bin"));
    Path unixCopilot = createExecutableFile(voltaBin.resolve("copilot"));
    assertEquals(
        unixCopilot.toAbsolutePath().toString(),
        AiCliSettings.findExecutableOnPath(AiCliBackend.COPILOT, "", home.toString(), null, null, false)
    );
    assertEquals(
        winCopilot.toAbsolutePath().toString(),
        AiCliSettings.findExecutableOnPath(
            AiCliBackend.COPILOT, "C:\\missing-dir;" + winNpm, null, null, null, true
        )
    );
    if (!com.intellij.openapi.util.SystemInfo.isWindows) {
      assertEquals(
          unixCopilot.toAbsolutePath().toString(),
          AiCliSettings.findExecutableOnPath(
              AiCliBackend.COPILOT, "/missing-dir:" + voltaBin, null, null, null, false
          )
      );
    }
    Path cwd = Path.of("").toAbsolutePath();
    if (Objects.equals(cwd.getRoot(), voltaBin.getRoot())) {
      Path relativeDir = cwd.relativize(voltaBin);
      assertNull(AiCliSettings.findExecutableOnPath(
          AiCliBackend.COPILOT, relativeDir.toString(), null, null, null, com.intellij.openapi.util.SystemInfo.isWindows
      ));
    }
  }

  /**
   * Verifies {@link AiCliBackend} parsing, Copilot MCP server naming, and Copilot executable resolution
   * including the Windows JetBrains terminal shim fallback.
   *
   * @param tempDir JUnit temporary directory
   * @throws IOException if creating test executables fails
   */
  @Test
  void copilotBackendSettingsAndExecutableResolution(@TempDir Path tempDir) throws IOException {
    assertEquals(AiCliBackend.ANTIGRAVITY, AiCliBackend.fromId(null));
    assertEquals(AiCliBackend.ANTIGRAVITY, AiCliBackend.fromId("unknown"));
    assertEquals(AiCliBackend.COPILOT, AiCliBackend.fromId("copilot"));
    assertEquals(AiCliBackend.COPILOT, AiCliBackend.fromId("Copilot CLI (copilot)"));

    assertEquals("jetbrains-intellij-aicli", AiCliSettings.defaultCopilotMcpServerName("iu"));
    assertEquals("jetbrains-rider-aicli", AiCliSettings.defaultCopilotMcpServerName("rd"));
    assertEquals("AI CLI (agy)", AiCliBackend.ANTIGRAVITY.terminalTabName());
    assertEquals("AI CLI (copilot)", AiCliBackend.COPILOT.terminalTabName());

    AiCliSettings settings = new AiCliSettings();
    settings.setDefaultCliBackend(AiCliBackend.COPILOT);
    settings.setCopilotPath("  \"/usr/local/bin/copilot\"  ");
    assertEquals(AiCliBackend.COPILOT, settings.getDefaultCliBackend());
    assertEquals("/usr/local/bin/copilot", settings.getCopilotPath());
    assertEquals("/usr/local/bin/copilot", settings.getExecutablePath(AiCliBackend.COPILOT));

    Path shimDir = Files.createDirectories(
        tempDir.resolve("LocalAppData").resolve("github-copilot").resolve("jetbrains-terminal")
            .resolve("copilot-cli-shim").resolve("v1")
    );
    Path copilotCmd = createExecutableFile(shimDir.resolve("copilot.cmd"));

    assertEquals(
        new AgyResolution.Found(copilotCmd.toAbsolutePath().toString(), false),
        AiCliSettings.resolveExecutable(
            AiCliBackend.COPILOT,
            "",
            "",
            tempDir.resolve("EmptyHome").toString(),
            tempDir.resolve("LocalAppData").toString(),
            true
        )
    );
  }

  /**
   * Verifies compatibility-status evaluation across healthy, disabled, degraded, and broken states.
   */
  @Test
  void evaluateCompatibilityClassifiesHealthyDisabledDegradedAndBrokenStates() {
    CompatibilitySnapshot healthy = AiCliSettingsConfigurable.evaluateCompatibility(
        new JetBrainsMcpChecker.ReflectionDiagnostics(
            JetBrainsMcpChecker.Status.RUNNING, true, true, false, true, true, true, true, true, 64342, null
        ),
        new VcsPlatformBridge.ReflectionDiagnostics(true, true),
        new ConsoleWrapperReflector.ConsoleWrapperDiagnostics(0, null, 0, null)
    );
    assertFalse(healthy.hasIssue());
    assertEquals(0, healthy.issueCount());
    assertEquals(4, healthy.rows().size());
    assertEquals(FeatureHealth.OK, healthy.rows().get(0).health());
    assertEquals(FeatureHealth.OK, healthy.rows().get(1).health());
    assertEquals(FeatureHealth.OK, healthy.rows().get(2).health());
    assertEquals(FeatureHealth.RUNTIME_ONLY, healthy.rows().get(3).health());
    assertTrue(healthy.rows().get(1).technicalDetails().contains("ChangesBrowserBase.myPopupMenuGroup"));
    assertFalse(healthy.rows().get(1).summary().contains("myPopupMenuGroup"));

    CompatibilitySnapshot optionalDisabled = AiCliSettingsConfigurable.evaluateCompatibility(
        new JetBrainsMcpChecker.ReflectionDiagnostics(
            JetBrainsMcpChecker.Status.PLUGIN_UNAVAILABLE, false, false, false, false, false, false, false, false, null, null
        ),
        null,
        new ConsoleWrapperReflector.ConsoleWrapperDiagnostics(1, "WrappedConsole", 0, null)
    );
    assertFalse(optionalDisabled.hasIssue());
    assertEquals(FeatureHealth.UNAVAILABLE, optionalDisabled.rows().get(0).health());
    assertEquals(FeatureHealth.UNAVAILABLE, optionalDisabled.rows().get(1).health());
    assertEquals(FeatureHealth.UNAVAILABLE, optionalDisabled.rows().get(2).health());
    assertEquals(FeatureHealth.OK, optionalDisabled.rows().get(3).health());

    CompatibilitySnapshot degraded = AiCliSettingsConfigurable.evaluateCompatibility(
        new JetBrainsMcpChecker.ReflectionDiagnostics(
            JetBrainsMcpChecker.Status.RUNNING, true, true, false, true, true, true, false, false, 64342, null
        ),
        new VcsPlatformBridge.ReflectionDiagnostics(true, true),
        new ConsoleWrapperReflector.ConsoleWrapperDiagnostics(0, null, 2, "CustomWrapper")
    );
    assertTrue(degraded.hasIssue());
    assertEquals(2, degraded.issueCount());
    assertEquals(FeatureHealth.DEGRADED, degraded.rows().get(0).health());
    assertEquals(FeatureHealth.DEGRADED, degraded.rows().get(3).health());

    CompatibilitySnapshot broken = AiCliSettingsConfigurable.evaluateCompatibility(
        new JetBrainsMcpChecker.ReflectionDiagnostics(
            JetBrainsMcpChecker.Status.UNKNOWN, true, true, false, true, false, false, false, false, null, null
        ),
        new VcsPlatformBridge.ReflectionDiagnostics(false, false),
        new ConsoleWrapperReflector.ConsoleWrapperDiagnostics(0, null, 0, null)
    );
    assertTrue(broken.hasIssue());
    assertEquals(3, broken.issueCount());
    assertEquals(FeatureHealth.BROKEN, broken.rows().get(0).health());
    assertEquals(FeatureHealth.BROKEN, broken.rows().get(1).health());
    assertEquals(FeatureHealth.BROKEN, broken.rows().get(2).health());
    assertTrue(broken.rows().get(0).technicalDetails().contains("#isRunning()"));

    CompatibilitySnapshot runningWithoutEndpoint = AiCliSettingsConfigurable.evaluateCompatibility(
        new JetBrainsMcpChecker.ReflectionDiagnostics(
            JetBrainsMcpChecker.Status.RUNNING, true, true, false, true, true, true, true, true, null, null
        ),
        new VcsPlatformBridge.ReflectionDiagnostics(true, true),
        new ConsoleWrapperReflector.ConsoleWrapperDiagnostics(2, "GoodWrapper", 1, "BadWrapper")
    );
    assertTrue(runningWithoutEndpoint.hasIssue());
    assertEquals(2, runningWithoutEndpoint.issueCount());
    assertEquals(FeatureHealth.DEGRADED, runningWithoutEndpoint.rows().get(0).health());
    assertTrue(runningWithoutEndpoint.rows().get(0).summary().contains("no valid port or stream URL"));
    assertEquals(FeatureHealth.DEGRADED, runningWithoutEndpoint.rows().get(3).health());
    assertTrue(runningWithoutEndpoint.rows().get(3).summary().contains("unwrapped (2x)"));

    CompatibilitySnapshot missingServiceClass = AiCliSettingsConfigurable.evaluateCompatibility(
        new JetBrainsMcpChecker.ReflectionDiagnostics(
            JetBrainsMcpChecker.Status.UNKNOWN, true, false, false, false, false, false, false, false, null, null
        ),
        new VcsPlatformBridge.ReflectionDiagnostics(true, true),
        new ConsoleWrapperReflector.ConsoleWrapperDiagnostics(0, null, 0, null)
    );
    assertEquals(FeatureHealth.BROKEN, missingServiceClass.rows().get(0).health());
    assertTrue(missingServiceClass.rows().get(0).technicalDetails().contains("Class not found"));

    CompatibilitySnapshot lookupFailed = AiCliSettingsConfigurable.evaluateCompatibility(
        new JetBrainsMcpChecker.ReflectionDiagnostics(
            JetBrainsMcpChecker.Status.UNKNOWN, true, true, true, false, false, false, false, false, null, null
        ),
        new VcsPlatformBridge.ReflectionDiagnostics(true, true),
        new ConsoleWrapperReflector.ConsoleWrapperDiagnostics(0, null, 0, null)
    );
    assertEquals(FeatureHealth.BROKEN, lookupFailed.rows().get(0).health());
    assertTrue(lookupFailed.rows().get(0).technicalDetails().contains("Service lookup failed"));

    CompatibilitySnapshot missingServiceInstance = AiCliSettingsConfigurable.evaluateCompatibility(
        new JetBrainsMcpChecker.ReflectionDiagnostics(
            JetBrainsMcpChecker.Status.UNKNOWN, true, true, false, false, false, false, false, false, null, null
        ),
        new VcsPlatformBridge.ReflectionDiagnostics(true, true),
        new ConsoleWrapperReflector.ConsoleWrapperDiagnostics(0, null, 0, null)
    );
    assertEquals(FeatureHealth.BROKEN, missingServiceInstance.rows().get(0).health());
    assertTrue(missingServiceInstance.rows().get(0).technicalDetails().contains("instance unavailable"));
  }

  private static Path createExecutableFile(Path file) throws IOException {
    Files.writeString(file, "stub");
    assertTrue(file.toFile().setExecutable(true), "Expected stub binary to be marked executable");
    return file;
  }
}
