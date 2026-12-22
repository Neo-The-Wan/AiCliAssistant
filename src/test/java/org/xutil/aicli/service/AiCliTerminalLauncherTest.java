package org.xutil.aicli.service;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.*;
import org.junit.jupiter.api.io.*;
import org.xutil.aicli.settings.AiCliSettings.*;

import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link AiCliTerminalLauncher}.
 */
class AiCliTerminalLauncherTest {

  /**
   * Verifies single-line prompt normalization and {@code --prompt-interactive} command construction
   * across Windows {@code .exe}, Windows batch wrappers, and POSIX shells.
   */
  @Test
  void buildAgyInvocationSupportsInitialPromptAcrossPlatforms() {
    assertNull(AiCliTerminalLauncher.normalizeSingleLinePrompt(null));
    assertNull(AiCliTerminalLauncher.normalizeSingleLinePrompt("  \r\n\t "));
    assertEquals(
        "Explain this method",
        AiCliTerminalLauncher.normalizeSingleLinePrompt("  Explain\n\tthis\r\n\u001b\u0000method  ")
    );
    assertEquals(
        List.of("cmd.exe", "/d", "/v:off", "/c", "@", "\"C:\\a&b\\agy.cmd\""),
        AiCliTerminalLauncher.buildAgyInvocation("C:\\a&b\\agy.cmd", false, true)
    );
    assertEquals("\"\"", AiCliTerminalLauncher.sanitizeBatchArg(""));

    assertEquals(
        List.of("C:\\Tools\\agy.exe", "--prompt-interactive", "Explain \"foo\""),
        AiCliTerminalLauncher.buildAgyInvocation("C:\\Tools\\agy.exe", false, true, "Explain \"foo\"")
    );
    assertEquals(
        List.of("cmd.exe", "/d", "/v:off", "/c", "@", "C:\\Tools\\agy.cmd", "--dangerously-skip-permissions", "--prompt-interactive", "Explain \"\"foo\"\""),
        AiCliTerminalLauncher.buildAgyInvocation("C:\\Tools\\agy.cmd", true, true, "Explain\n\"foo\"")
    );
    assertEquals(
        List.of("cmd.exe", "/d", "/v:off", "/c", "@", "C:\\Tools\\agy.cmd", "--prompt-interactive", "\"List<String>\""),
        AiCliTerminalLauncher.buildAgyInvocation("C:\\Tools\\agy.cmd", false, true, "List<String>")
    );
    assertEquals(
        List.of("cmd.exe", "/d", "/v:off", "/c", "@", "C:\\Tools\\agy.cmd", "--prompt-interactive", "\"a=b;c,d\""),
        AiCliTerminalLauncher.buildAgyInvocation("C:\\Tools\\agy.cmd", false, true, "a=b;c,d")
    );
    assertEquals(
        List.of("cmd.exe", "/d", "/v:off", "/c", "@", "C:\\Tools\\agy.cmd", "--prompt-interactive", "\"Check C:\\foo\\\\\""),
        AiCliTerminalLauncher.buildAgyInvocation("C:\\Tools\\agy.cmd", false, true, "Check C:\\foo\\")
    );
    assertEquals(
        List.of("cmd.exe", "/d", "/v:off", "/c", "@", "C:\\Tools\\agy.cmd", "--prompt-interactive", "\"Check C:\\foo\\\\\\\\\""),
        AiCliTerminalLauncher.buildAgyInvocation("C:\\Tools\\agy.cmd", false, true, "Check C:\\foo\\\\")
    );
    assertEquals(
        List.of("cmd.exe", "/d", "/v:off", "/c", "@", "C:\\Tools\\agy.cmd", "--prompt-interactive", "\"\"^%\"PATH\"^%\"!\""),
        AiCliTerminalLauncher.buildAgyInvocation("C:\\Tools\\agy.cmd", false, true, "%PATH%!")
    );

    List<String> unix = AiCliTerminalLauncher.buildAgyInvocation("/opt/agy", false, false, "Fix it's bug");
    assertEquals("exec '/opt/agy' '--prompt-interactive' 'Fix it'\\''s bug'", unix.getLast());

    // Unsupported non-POSIX $SHELL values (like pwsh or nu) must not be used for POSIX exec wrapping.
    String resolvedForPwsh = AiCliTerminalLauncher.resolveLoginShell("/usr/local/bin/pwsh");
    assertNotEquals("/usr/local/bin/pwsh", resolvedForPwsh);
  }

  /**
   * Verifies Unix shell-wrapped command construction, quoting paths and auto-approve flags cleanly.
   */
  @Test
  void buildAgyInvocationUnixWrapsExecCommand() {
    List<String> standard = AiCliTerminalLauncher.buildAgyInvocation("/opt/my tools/agy", false, false);
    assertTrue(standard.size() == 3 || standard.size() == 5);
    assertEquals("-c", standard.get(standard.size() - 2));
    assertEquals("exec '/opt/my tools/agy'", standard.getLast());

    List<String> autoApprove = AiCliTerminalLauncher.buildAgyInvocation("/opt/agy", true, false);
    assertEquals("exec '/opt/agy' '--dangerously-skip-permissions'", autoApprove.getLast());
  }

  /**
   * Verifies Windows command-line invocation with and without auto-approve enabled.
   */
  @Test
  void buildAgyInvocationWindows() {
    assertEquals(
        List.of("C:\\Tools\\agy.exe"),
        AiCliTerminalLauncher.buildAgyInvocation("C:\\Tools\\agy.exe", false, true)
    );
    assertEquals(
        List.of("C:\\Tools\\agy.exe", "--dangerously-skip-permissions"),
        AiCliTerminalLauncher.buildAgyInvocation("C:\\Tools\\agy.exe", true, true)
    );
    assertEquals(
        List.of("cmd.exe", "/d", "/v:off", "/c", "@", "C:\\Tools\\agy.cmd"),
        AiCliTerminalLauncher.buildAgyInvocation("C:\\Tools\\agy.cmd", false, true)
    );
    assertEquals(
        List.of("cmd.exe", "/d", "/v:off", "/c", "@", "C:\\My Tools\\AGY.BAT", "--dangerously-skip-permissions"),
        AiCliTerminalLauncher.buildAgyInvocation("C:\\My Tools\\AGY.BAT", true, true)
    );
  }

  /**
   * Verifies POSIX single-quote escaping across normal text, spaces, empty strings, and embedded quotes.
   */
  @Test
  void shellEscapeQuotesAndEscapesSingleQuotes() {
    assertEquals("''", AiCliTerminalLauncher.shellEscape(""));
    assertEquals("'/usr/local/bin/agy'", AiCliTerminalLauncher.shellEscape("/usr/local/bin/agy"));
    assertEquals("'/opt/my tools/agy'", AiCliTerminalLauncher.shellEscape("/opt/my tools/agy"));
    assertEquals("'it'\\''s'", AiCliTerminalLauncher.shellEscape("it's"));

    assertEquals("'fix \\\\'", AiCliTerminalLauncher.fishShellEscape("fix \\"));
    assertEquals("'it\\'s \\\\ok'", AiCliTerminalLauncher.fishShellEscape("it's \\ok"));
  }

  /**
   * Executes a real {@code .cmd} wrapper through {@code ProcessBuilder} on Windows to verify that
   * quotes, {@code %VAR%} expressions, backslashes, and {@code cmd.exe} metacharacters arrive
   * unmodified at the wrapped target executable.
   *
   * @param tempDir JUnit temporary directory
   * @throws Exception if process execution or file setup fails
   */
  @Test
  @EnabledOnOs(OS.WINDOWS)
  void windowsBatchWrapperDeliversPromptLosslessly(@TempDir Path tempDir) throws Exception {
    Path spacedDir = Files.createDirectory(tempDir.resolve("My Tools"));
    Path receiver = Files.writeString(spacedDir.resolve("EchoArg.java"), """
        public class EchoArg {
          public static void main(String[] args) {
            for (String arg : args) {
              System.out.println("ARG=" + arg);
            }
          }
        }
        """, StandardCharsets.US_ASCII);
    String javaExe = Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
    Path cmdWrapper = Files.writeString(spacedDir.resolve("agy.cmd"),
        "@echo off\r\n\"" + javaExe + "\" \"" + receiver + "\" %*\r\n",
        StandardCharsets.US_ASCII);

    List<String> prompts = List.of(
        "Explain \"foo\"",
        "Explain \"a & b\"",
        "List<String>",
        "a=b;c,d",
        "Check C:\\foo\\",
        "%PATH%!",
        "\"%PATH%\" baz",
        "C:\\foo\\%PATH%",
        "foo\\\"bar",
        "\"foo\" \"bar\"",
        "\"foo\" bar\\",
        "a & b | c > d < e ^ f (g)"
    );

    for (String prompt : prompts) {
      List<String> argv = AiCliTerminalLauncher.buildAgyInvocation(cmdWrapper.toString(), false, true, prompt);
      Process proc = new ProcessBuilder(argv).redirectErrorStream(true).start();
      String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      int exitCode = proc.waitFor();
      assertEquals(0, exitCode, "Wrapper failed for prompt: " + prompt + "\nOutput: " + output);
      List<String> lines = output.lines().toList();
      assertEquals(List.of("ARG=--prompt-interactive", "ARG=" + prompt), lines,
          "Prompt mutated for input: " + prompt);
    }
  }

  /**
   * Verifies Copilot CLI command construction across Windows {@code .exe}, Windows {@code .cmd}
   * shims, and POSIX shells, including {@code --allow-all-mcp-server-instructions}, {@code --allow-all},
   * and {@code -i}.
   */
  @Test
  void buildCopilotInvocationSupportsFlagsAndInitialPromptAcrossPlatforms() {
    assertEquals(
        List.of("C:\\Tools\\copilot.exe", "--allow-all-mcp-server-instructions"),
        AiCliTerminalLauncher.buildCliInvocation(AiCliBackend.COPILOT, "C:\\Tools\\copilot.exe", false, true, null)
    );
    assertEquals(
        List.of("C:\\Tools\\copilot.exe", "--allow-all-mcp-server-instructions", "--allow-all", "-i", "Explain \"foo\""),
        AiCliTerminalLauncher.buildCliInvocation(AiCliBackend.COPILOT, "C:\\Tools\\copilot.exe", true, true, "Explain \"foo\"")
    );
    assertEquals(
        List.of(
            "cmd.exe", "/d", "/v:off", "/c", "@", "C:\\Tools\\copilot.cmd",
            "--allow-all-mcp-server-instructions", "--allow-all", "-i", "\"a=b;c,d\""
        ),
        AiCliTerminalLauncher.buildCliInvocation(AiCliBackend.COPILOT, "C:\\Tools\\copilot.cmd", true, true, "a=b;c,d")
    );

    List<String> unix = AiCliTerminalLauncher.buildCliInvocation(
        AiCliBackend.COPILOT, "/opt/copilot", true, false, "Fix it's bug"
    );
    assertEquals(
        "exec '/opt/copilot' '--allow-all-mcp-server-instructions' '--allow-all' '-i' 'Fix it'\\''s bug'",
        unix.getLast()
    );
  }

  /**
   * Verifies {@link AiCliTerminalLauncher.PendingPromptQueue} attaches one listener, preserves FIFO
   * ordering across multiple queued prompts, and signals completion for subsequent calls.
   */
  @Test
  void pendingPromptQueueCoalescesPromptsAndCompletesCleanly() {
    AiCliTerminalLauncher.PendingPromptQueue unattached = new AiCliTerminalLauncher.PendingPromptQueue();
    assertFalse(unattached.enqueueIfAttached("too-early"));

    AiCliTerminalLauncher.PendingPromptQueue queue = new AiCliTerminalLauncher.PendingPromptQueue();
    assertEquals(AiCliTerminalLauncher.EnqueueResult.ATTACH_LISTENER, queue.enqueue("first"));
    assertEquals(AiCliTerminalLauncher.EnqueueResult.QUEUED, queue.enqueue("second"));
    assertTrue(queue.enqueueIfAttached("third"));

    assertEquals(List.of("first", "second", "third"), queue.drainAndComplete());
    assertEquals(List.of(), queue.drainAndComplete());
    assertFalse(queue.enqueueIfAttached("after-complete"));
    assertEquals(AiCliTerminalLauncher.EnqueueResult.ALREADY_COMPLETED, queue.enqueue("fourth"));
  }
}
