package org.xutil.aicli.service;

import com.intellij.openapi.application.*;
import com.intellij.openapi.diagnostic.*;
import com.intellij.openapi.project.*;
import com.intellij.openapi.util.*;
import com.intellij.openapi.wm.*;
import com.intellij.terminal.frontend.toolwindow.*;
import com.intellij.terminal.frontend.view.*;
import com.intellij.ui.content.*;
import kotlin.*;
import kotlin.coroutines.*;
import kotlinx.coroutines.*;
import kotlinx.coroutines.flow.*;
import org.jetbrains.annotations.*;
import org.jetbrains.plugins.terminal.view.*;
import org.xutil.aicli.service.tools.*;
import org.xutil.aicli.settings.*;
import org.xutil.aicli.settings.AiCliSettings.*;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.regex.*;

/**
 * Opens or focuses an IDE Terminal tab running the configured AI CLI ({@code agy} or {@code copilot})
 * for a project.
 */
final class AiCliTerminalLauncher {

  private static final Logger LOG = Logger.getInstance(AiCliTerminalLauncher.class);
  private static final String AGY_SKIP_PERMISSIONS_FLAG = "--dangerously-skip-permissions";
  private static final String AGY_PROMPT_INTERACTIVE_FLAG = "--prompt-interactive";
  private static final String COPILOT_ALLOW_ALL_FLAG = "--allow-all";
  private static final String COPILOT_ALLOW_MCP_INSTRUCTIONS_FLAG = "--allow-all-mcp-server-instructions";
  private static final String COPILOT_PROMPT_INTERACTIVE_FLAG = "-i";
  private static final String TERMINAL_TOOL_WINDOW_ID = "Terminal";

  private static final long STARTUP_PROMPT_DELAY_MS = 500L;
  private static final Pattern PROMPT_BREAKS_PATTERN = Pattern.compile("[\\r\\n\\t]+");
  private static final Pattern PROMPT_CONTROL_CHARS_PATTERN = Pattern.compile("[\\u0000-\\u001F\\u007F]+");
  private static final Executor DELAYED_PROMPT_EXECUTOR =
      CompletableFuture.delayedExecutor(STARTUP_PROMPT_DELAY_MS, TimeUnit.MILLISECONDS);
  private static final Map<TerminalView, PendingPromptQueue> PENDING_PROMPTS =
      Collections.synchronizedMap(new WeakHashMap<>());

  /**
   * Outcome of attempting to enqueue a prompt onto a {@link PendingPromptQueue}.
   */
  enum EnqueueResult {
    /**
     * Caller is the first waiter and must attach the session-state listener.
     */
    ATTACH_LISTENER,
    /**
     * Prompt was appended to the active FIFO queue; the existing listener will deliver it.
     */
    QUEUED,
    /**
     * Queue has already drained and completed; caller should deliver or spawn directly.
     */
    ALREADY_COMPLETED
  }

  /**
   * Thread-safe per-tab FIFO buffer coalescing prompts sent while an {@code AI CLI} terminal tab
   * is still in {@code NotStarted} state.
   */
  static final class PendingPromptQueue {
    private final List<String> prompts = new ArrayList<>();
    private boolean listenerAttached;
    private boolean completed;

    /**
     * Creates an empty pending-prompt queue.
     */
    PendingPromptQueue() {
    }

    /**
     * Enqueues {@code prompt} if the queue is still pending and indicates whether the caller must
     * attach the session-state listener.
     *
     * @param prompt normalized single-line prompt
     * @return enqueue disposition
     */
    synchronized @NotNull EnqueueResult enqueue(@NotNull String prompt) {
      if (completed) {
        return EnqueueResult.ALREADY_COMPLETED;
      }
      prompts.add(prompt);
      if (listenerAttached) {
        return EnqueueResult.QUEUED;
      }
      listenerAttached = true;
      return EnqueueResult.ATTACH_LISTENER;
    }

    /**
     * Enqueues {@code prompt} only if a listener is already attached and the queue has not yet
     * completed (for example during the startup delay after transitioning to {@code Running}).
     *
     * @param prompt normalized single-line prompt
     * @return {@code true} if {@code prompt} was appended to the pending queue
     */
    synchronized boolean enqueueIfAttached(@NotNull String prompt) {
      if (!listenerAttached || completed) {
        return false;
      }
      prompts.add(prompt);
      return true;
    }

    /**
     * Marks this queue completed and returns all accumulated prompts in FIFO order.
     *
     * @return immutable list of queued prompts (empty if already drained)
     */
    synchronized @NotNull List<String> drainAndComplete() {
      completed = true;
      if (prompts.isEmpty()) {
        return List.of();
      }
      List<String> copy = List.copyOf(prompts);
      prompts.clear();
      return copy;
    }
  }

  private AiCliTerminalLauncher() {
  }

  /**
   * Sends {@code prompt} to an active AI CLI terminal tab for {@code backend} when
   * {@code reuseTab} is {@code true} and a live session accepts input, or launches a new CLI tab
   * with the backend's interactive-prompt flag.
   *
   * @param project        target IDE project
   * @param backend        target AI CLI backend ({@code agy} or {@code copilot})
   * @param executablePath resolved path to the CLI executable
   * @param reuseTab       whether to reuse an existing live tab for {@code backend} when available
   * @param prompt         optional single-line prompt to deliver to the CLI
   * @param onError        callback invoked if creating, focusing, or writing to the terminal tab fails
   */
  @SuppressWarnings("UnstableApiUsage")
  static void openOrSendPrompt(
      @NotNull Project project,
      @NotNull AiCliSettings.AiCliBackend backend,
      @NotNull String executablePath,
      boolean reuseTab,
      @Nullable String prompt,
      @NotNull java.util.function.Consumer<Exception> onError
  ) {
    if (project.isDisposed()) return;
    String tabName = backend.terminalTabName();
    String normalizedPrompt = normalizeSingleLinePrompt(prompt);
    try {
      if (reuseTab) {
        TerminalToolWindowTab existing = findLiveAiCliTab(project, tabName);
        if (existing != null) {
          if (normalizedPrompt == null) {
            focusTab(project, existing.getContent());
            LOG.info("Focused existing " + tabName + " terminal tab (project " + project.getName() + ")");
            return;
          }
          TerminalViewSessionState state = existing.getView().getSessionState().getValue();
          if (state instanceof TerminalViewSessionState.Running) {
            focusTab(project, existing.getContent());
            if (tryEnqueueToPending(existing.getView(), normalizedPrompt)) {
              LOG.info("Queued prompt behind pending startup delivery for " + tabName
                  + " terminal tab (project " + project.getName() + ")");
              return;
            }
            if (sendPromptToTab(existing, normalizedPrompt)) {
              LOG.info("Sent prompt to existing " + tabName + " terminal tab (project " + project.getName() + ")");
              return;
            }
          }
          if (state instanceof TerminalViewSessionState.NotStarted) {
            focusTab(project, existing.getContent());
            sendWhenStarted(project, existing, backend, executablePath, normalizedPrompt, onError);
            LOG.info("Queued prompt for starting " + tabName + " terminal tab (project " + project.getName() + ")");
            return;
          }
        }
      }
      spawnNewTab(project, backend, executablePath, normalizedPrompt);
    } catch (Exception e) {
      LOG.error("Failed to spawn or write to " + backend.executableName() + " terminal session", e);
      onError.accept(e);
    }
  }

  @SuppressWarnings("UnstableApiUsage")
  private static void spawnNewTab(
      @NotNull Project project,
      @NotNull AiCliSettings.AiCliBackend backend,
      @NotNull String executablePath,
      @Nullable String normalizedPrompt
  ) {
    TerminalToolWindowTab created = TerminalToolWindowTabsManager.getInstance(project)
        .createTabBuilder()
        .tabName(backend.terminalTabName())
        .userDefinedName(true)
        .workingDirectory(project.getBasePath())
        .shellCommand(buildCliInvocation(backend, executablePath, normalizedPrompt))
        .restoreOnProjectReopen(false)
        .requestFocus(true)
        .createTab();
    if (created != null && created.getContent() != null) {
      created.getContent().putUserData(TerminalOutputTools.AI_CLI_TAB_KEY, Boolean.TRUE);
    }
    ToolWindow toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TERMINAL_TOOL_WINDOW_ID);
    if (toolWindow != null) {
      toolWindow.activate(null, true);
    }
    LOG.info("Spawned " + backend.executableName() + " terminal session for project "
        + project.getName() + " (binary: " + executablePath + ")");
  }

  @SuppressWarnings("UnstableApiUsage")
  private static boolean tryEnqueueToPending(@NotNull TerminalView view, @NotNull String prompt) {
    PendingPromptQueue queue;
    synchronized (PENDING_PROMPTS) {
      queue = PENDING_PROMPTS.get(view);
    }
    return queue != null && queue.enqueueIfAttached(prompt);
  }

  @SuppressWarnings("UnstableApiUsage")
  private static void sendWhenStarted(
      @NotNull Project project,
      @NotNull TerminalToolWindowTab tab,
      @NotNull AiCliSettings.AiCliBackend backend,
      @NotNull String executablePath,
      @NotNull String prompt,
      @NotNull java.util.function.Consumer<Exception> onError
  ) {
    TerminalView view = tab.getView();
    PendingPromptQueue queue;
    synchronized (PENDING_PROMPTS) {
      queue = PENDING_PROMPTS.computeIfAbsent(view, ignored -> new PendingPromptQueue());
    }
    switch (queue.enqueue(prompt)) {
      case QUEUED -> {
        return;
      }
      case ALREADY_COMPLETED -> {
        if (!sendPromptToTab(tab, prompt) && isTabStillOpen(project, tab)) {
          spawnNewTab(project, backend, executablePath, prompt);
        }
        return;
      }
      case ATTACH_LISTENER -> {
      }
    }

    AtomicReference<Job> jobRef = new AtomicReference<>();
    AtomicBoolean handled = new AtomicBoolean(false);
    Job job = FlowKt.launchIn(
        FlowKt.onEach(view.getSessionState(), (TerminalViewSessionState state, Continuation<? super Unit> cont) -> {
          if (state instanceof TerminalViewSessionState.Running && handled.compareAndSet(false, true)) {
            Job j = jobRef.get();
            if (j != null) {
              j.cancel(null);
            }
            DELAYED_PROMPT_EXECUTOR.execute(() -> invokeLaterIfActive(() -> {
              PENDING_PROMPTS.remove(view, queue);
              List<String> queued = queue.drainAndComplete();
              if (project.isDisposed() || queued.isEmpty()) return;
              try {
                deliverQueuedPrompts(project, tab, backend, executablePath, queued);
              } catch (Exception e) {
                LOG.error("Failed to deliver queued prompt to " + backend.executableName() + " terminal session", e);
                onError.accept(e);
              }
            }));
          } else if (state instanceof TerminalViewSessionState.Terminated && handled.compareAndSet(false, true)) {
            Job j = jobRef.get();
            if (j != null) {
              j.cancel(null);
            }
            invokeLaterIfActive(() -> {
              PENDING_PROMPTS.remove(view, queue);
              List<String> queued = queue.drainAndComplete();
              spawnFallbackTabIfOpen(project, tab, backend, executablePath, queued, onError);
            });
          }
          return Unit.INSTANCE;
        }),
        view.getCoroutineScope()
    );
    jobRef.set(job);
    job.invokeOnCompletion(cause -> {
      if (handled.compareAndSet(false, true)) {
        PENDING_PROMPTS.remove(view, queue);
        List<String> queued = queue.drainAndComplete();
        // Cancellation means the NotStarted tab or scope was closed/disposed; do not reopen it.
        if (!(cause instanceof java.util.concurrent.CancellationException) && !queued.isEmpty() && !project.isDisposed()) {
          invokeLaterIfActive(() -> spawnFallbackTabIfOpen(project, tab, backend, executablePath, queued, onError));
        }
      }
      return Unit.INSTANCE;
    });
    if (handled.get()) {
      job.cancel(null);
    }
  }

  private static void invokeLaterIfActive(@NotNull Runnable action) {
    Application app = ApplicationManager.getApplication();
    if (app != null && !app.isDisposed()) {
      app.invokeLater(() -> {
        if (!app.isDisposed()) {
          action.run();
        }
      }, ModalityState.defaultModalityState());
    }
  }

  @SuppressWarnings("UnstableApiUsage")
  private static void deliverQueuedPrompts(
      @NotNull Project project,
      @NotNull TerminalToolWindowTab tab,
      @NotNull AiCliSettings.AiCliBackend backend,
      @NotNull String executablePath,
      @NotNull List<String> queued
  ) {
    if (queued.isEmpty()) {
      return;
    }
    String combined = queued.size() == 1 ? queued.getFirst() : String.join("; ", queued);
    if (!sendPromptToTab(tab, combined) && isTabStillOpen(project, tab)) {
      spawnNewTab(project, backend, executablePath, combined);
    }
  }

  @SuppressWarnings("UnstableApiUsage")
  private static void spawnFallbackTabIfOpen(
      @NotNull Project project,
      @NotNull TerminalToolWindowTab tab,
      @NotNull AiCliSettings.AiCliBackend backend,
      @NotNull String executablePath,
      @NotNull List<String> queued,
      @NotNull java.util.function.Consumer<Exception> onError
  ) {
    if (project.isDisposed() || queued.isEmpty() || !isTabStillOpen(project, tab)) {
      return;
    }
    try {
      spawnNewTab(project, backend, executablePath, String.join("; ", queued));
    } catch (Exception e) {
      LOG.error("Failed to spawn fallback " + backend.executableName() + " terminal session", e);
      onError.accept(e);
    }
  }

  @SuppressWarnings("UnstableApiUsage")
  private static boolean isTabStillOpen(@NotNull Project project, @NotNull TerminalToolWindowTab tab) {
    ToolWindow toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TERMINAL_TOOL_WINDOW_ID);
    return toolWindow != null && toolWindow.getContentManager().getIndexOfContent(tab.getContent()) >= 0;
  }

  @SuppressWarnings("UnstableApiUsage")
  private static @Nullable TerminalToolWindowTab findLiveAiCliTab(
      @NotNull Project project,
      @NotNull String tabName
  ) {
    ToolWindow toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TERMINAL_TOOL_WINDOW_ID);
    if (toolWindow == null) return null;

    ContentManager contentManager = toolWindow.getContentManager();
    TerminalToolWindowTab candidate = null;
    for (TerminalToolWindowTab tab : TerminalToolWindowTabsManager.getInstance(project).getTabs()) {
      Content content = tab.getContent();
      TerminalViewSessionState state = tab.getView().getSessionState().getValue();
      if (tabName.equals(content.getDisplayName())
          && contentManager.getIndexOfContent(content) >= 0
          && !(state instanceof TerminalViewSessionState.Terminated)) {
        content.putUserData(TerminalOutputTools.AI_CLI_TAB_KEY, Boolean.TRUE);
        if (Objects.equals(content, contentManager.getSelectedContent())) {
          return tab;
        }
        if (candidate == null) {
          candidate = tab;
        }
      }
    }
    return candidate;
  }

  private static void focusTab(@NotNull Project project, @NotNull Content content) {
    ToolWindow toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TERMINAL_TOOL_WINDOW_ID);
    if (toolWindow == null) return;
    toolWindow.activate(null, true);
    toolWindow.getContentManager().setSelectedContent(content, true);
  }

  @SuppressWarnings("UnstableApiUsage")
  private static boolean sendPromptToTab(@NotNull TerminalToolWindowTab tab, @NotNull String prompt) {
    TerminalView view = tab.getView();
    if (!(view.getSessionState().getValue() instanceof TerminalViewSessionState.Running)) {
      return false;
    }
    TerminalSendTextBuilder builder = view.createSendTextBuilder()
        .useBracketedPasteMode()
        .shouldExecute();
    return builder.trySend(prompt);
  }

  private static List<String> buildCliInvocation(
      @NotNull AiCliSettings.AiCliBackend backend,
      @NotNull String executablePath,
      @Nullable String initialPrompt
  ) {
    AiCliSettings settings = AiCliSettings.getInstance();
    return buildCliInvocation(
        backend,
        executablePath,
        settings != null && settings.isAutoApproveTools(),
        SystemInfo.isWindows,
        initialPrompt
    );
  }

  /**
   * Builds the OS-appropriate {@code agy} CLI invocation without an initial prompt.
   *
   * @param agyPath     path to the {@code agy} executable
   * @param autoApprove whether to append {@code --dangerously-skip-permissions}
   * @param windows     whether to build a Windows invocation rather than a POSIX shell wrapper
   * @return immutable argv list
   */
  static List<String> buildAgyInvocation(@NotNull String agyPath, boolean autoApprove, boolean windows) {
    return buildAgyInvocation(agyPath, autoApprove, windows, null);
  }

  /**
   * Builds the OS-appropriate {@code agy} CLI invocation with an optional initial prompt.
   *
   * @param agyPath       path to the {@code agy} executable
   * @param autoApprove   whether to append {@code --dangerously-skip-permissions}
   * @param windows       whether to build a Windows invocation rather than a POSIX shell wrapper
   * @param initialPrompt optional initial interactive prompt
   * @return immutable argv list
   */
  static List<String> buildAgyInvocation(
      @NotNull String agyPath,
      boolean autoApprove,
      boolean windows,
      @Nullable String initialPrompt
  ) {
    return buildCliInvocation(AiCliBackend.ANTIGRAVITY, agyPath, autoApprove, windows, initialPrompt);
  }

  /**
   * Builds the OS-appropriate command-line invocation for launching {@code backend}, optionally
   * passing auto-approve flags and an initial interactive prompt.
   *
   * <p>On Windows, executes {@code .exe}/{@code .com} binaries directly and wraps {@code .cmd}/{@code .bat}
   * scripts via {@code cmd.exe /d /v:off /c @} so AutoRun scripts and delayed {@code !VAR!} expansion
   * are skipped, {@code /c} outer-quote stripping is avoided without {@code call}'s second parse pass,
   * and prompts are preserved losslessly. On Unix-like systems, wraps {@code exec <cli>} in a login interactive shell (when
   * supported) so user {@code PATH} and environment exports load.
   *
   * @param backend        target AI CLI backend
   * @param executablePath path to the CLI executable
   * @param autoApprove    whether to append the backend's auto-approve flag
   * @param windows        whether to build a Windows invocation rather than a POSIX shell wrapper
   * @param initialPrompt  optional initial interactive prompt
   * @return immutable argv list ready for {@code shellCommand(...)}
   */
  static List<String> buildCliInvocation(
      @NotNull AiCliSettings.AiCliBackend backend,
      @NotNull String executablePath,
      boolean autoApprove,
      boolean windows,
      @Nullable String initialPrompt
  ) {
    String prompt = normalizeSingleLinePrompt(initialPrompt);
    List<String> extraFlags = cliFlagsForBackend(backend, autoApprove);
    String promptFlag = backend == AiCliBackend.COPILOT
        ? COPILOT_PROMPT_INTERACTIVE_FLAG
        : AGY_PROMPT_INTERACTIVE_FLAG;

    if (windows) {
      List<String> argv = new ArrayList<>();
      boolean batchScript = isWindowsBatchScript(executablePath);
      if (batchScript) {
        // '@' keeps cmd.exe /c from stripping outer quotes on quoted paths without call's double-parsing.
        // '/v:off' prevents delayed !VAR! expansion inside double-quoted arguments.
        argv.addAll(List.of("cmd.exe", "/d", "/v:off", "/c", "@"));
      }
      argv.add(batchScript ? sanitizeBatchArg(executablePath.trim()) : executablePath);
      argv.addAll(extraFlags);
      if (prompt != null) {
        argv.add(promptFlag);
        argv.add(batchScript ? sanitizeBatchArg(prompt) : prompt);
      }
      return List.copyOf(argv);
    }

    String shell = resolveLoginShell();
    boolean isFish = isFishShell(shell);
    StringBuilder cliCommand = new StringBuilder(quoteForShell(executablePath, isFish));
    for (String flag : extraFlags) {
      cliCommand.append(' ').append(quoteForShell(flag, isFish));
    }
    if (prompt != null) {
      cliCommand.append(' ').append(quoteForShell(promptFlag, isFish))
          .append(' ').append(quoteForShell(prompt, isFish));
    }

    // Replace the wrapper shell process with the CLI so tab termination tracks it directly.
    String command = "exec " + cliCommand;

    return supportsLoginInteractiveFlags(shell)
        ? List.of(shell, "-l", "-i", "-c", command)
        : List.of(shell, "-c", command);
  }

  private static List<String> cliFlagsForBackend(@NotNull AiCliSettings.AiCliBackend backend, boolean autoApprove) {
    List<String> flags = new ArrayList<>();
    if (backend == AiCliBackend.COPILOT) {
      flags.add(COPILOT_ALLOW_MCP_INSTRUCTIONS_FLAG);
      if (autoApprove) {
        flags.add(COPILOT_ALLOW_ALL_FLAG);
      }
    } else if (autoApprove) {
      flags.add(AGY_SKIP_PERMISSIONS_FLAG);
    }
    return flags;
  }

  /**
   * Normalizes a raw prompt string into a single line by collapsing line breaks and tabs and
   * stripping other ASCII control characters, returning
   * {@code null} if blank.
   *
   * @param rawPrompt raw prompt input, or {@code null}
   * @return single-line trimmed prompt, or {@code null} when empty
   */
  static @Nullable String normalizeSingleLinePrompt(@Nullable String rawPrompt) {
    if (rawPrompt == null) {
      return null;
    }
    String collapsed = PROMPT_BREAKS_PATTERN.matcher(rawPrompt).replaceAll(" ");
    collapsed = PROMPT_CONTROL_CHARS_PATTERN.matcher(collapsed).replaceAll("").trim();
    return collapsed.isEmpty() ? null : collapsed;
  }

  /**
   * Encodes an argument for passing through {@code cmd.exe /d /v:off /c @ <wrapper.cmd>} via Java's
   * {@link ProcessBuilder} so quotes, {@code %VAR%} tokens, backslashes, and shell metacharacters
   * arrive unmodified at the wrapped executable.
   *
   * @param value single-line argument text
   * @return encoded argument string for {@code cmd.exe}
   */
  static @NotNull String sanitizeBatchArg(@NotNull String value) {
    if (value.isEmpty()) {
      return "\"\"";
    }
    boolean hasWhitespace = value.indexOf(' ') >= 0 || value.indexOf('\t') >= 0;
    boolean hasQuote = value.indexOf('"') >= 0;
    boolean hasPercent = value.indexOf('%') >= 0;
    boolean hasMeta = containsCmdMetacharacter(value);

    if (!hasWhitespace && !hasQuote && !hasPercent && !hasMeta) {
      return value;
    }

    StringBuilder sb = new StringBuilder(value.length() + 8);
    int backslashes = 0;
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c == '\\') {
        backslashes++;
        continue;
      }
      if (c == '%') {
        // Exit quote mode briefly with "^%" so cmd.exe does not expand %VAR%, and double preceding backslashes.
        appendRepeatedBackslashes(sb, backslashes * 2);
        backslashes = 0;
        sb.append("\"^%\"");
      } else if (c == '"') {
        // Double backslashes and emit "" so cmd.exe stays quoted and CommandLineToArgvW decodes one ".
        appendRepeatedBackslashes(sb, backslashes * 2);
        backslashes = 0;
        sb.append("\"\"");
      } else {
        appendRepeatedBackslashes(sb, backslashes);
        backslashes = 0;
        sb.append(c);
      }
    }
    appendRepeatedBackslashes(sb, backslashes);

    String body = sb.toString();
    // ProcessImpl skips outer quotes when arg has no whitespace or already starts and ends with ",
    // and only appends a single trailing backslash when wrapping whitespace args (breaking >= 2 backslashes).
    boolean manualOuterQuotes = !hasWhitespace
        || backslashes > 0
        || (body.startsWith("\"") && body.endsWith("\""));
    if (manualOuterQuotes) {
      appendRepeatedBackslashes(sb, backslashes);
      return "\"" + sb + "\"";
    }
    return body;
  }

  private static void appendRepeatedBackslashes(@NotNull StringBuilder sb, int count) {
    for (int i = 0; i < count; i++) {
      sb.append('\\');
    }
  }

  private static boolean containsCmdMetacharacter(@NotNull String value) {
    for (int i = 0; i < value.length(); i++) {
      switch (value.charAt(i)) {
        case '&', '|', '<', '>', '^', '(', ')', ',', ';', '=', '!' -> {
          return true;
        }
        default -> {
        }
      }
    }
    return false;
  }

  /**
   * Single-quotes a value for safe interpolation inside a POSIX shell command string.
   *
   * @param value raw argument text
   * @return POSIX-escaped single-quoted token
   */
  static String shellEscape(@NotNull String value) {
    return "'" + value.replace("'", "'\\''") + "'";
  }

  /**
   * Single-quotes a value for safe interpolation inside a {@code fish} shell command string.
   *
   * @param value raw argument text
   * @return fish-escaped single-quoted token
   */
  static String fishShellEscape(@NotNull String value) {
    return "'" + value.replace("\\", "\\\\").replace("'", "\\'") + "'";
  }

  private static String quoteForShell(@NotNull String value, boolean fish) {
    return fish ? fishShellEscape(value) : shellEscape(value);
  }

  private static boolean isFishShell(@NotNull String shellPath) {
    return "fish".equalsIgnoreCase(new File(shellPath).getName());
  }

  private static final Set<String> SUPPORTED_UNIX_SHELL_NAMES = Set.of(
      "sh", "bash", "zsh", "dash", "ksh", "mksh", "ash", "fish"
  );

  private static String resolveLoginShell() {
    return resolveLoginShell(System.getenv("SHELL"));
  }

  /**
   * Resolves a supported POSIX login shell from {@code envShell} (falling back to standard
   * {@code zsh}/{@code bash}/{@code sh} paths when {@code envShell} is unset or unsupported).
   *
   * @param envShell value of {@code $SHELL}, or {@code null}
   * @return executable shell path
   */
  static String resolveLoginShell(@Nullable String envShell) {
    if (envShell != null && !envShell.isBlank()) {
      File shellFile = new File(envShell);
      String name = shellFile.getName().toLowerCase(Locale.ROOT);
      if (SUPPORTED_UNIX_SHELL_NAMES.contains(name) && shellFile.isFile() && shellFile.canExecute()) {
        return envShell;
      }
    }
    for (String candidate : List.of("/bin/zsh", "/bin/bash", "/usr/bin/zsh", "/usr/bin/bash")) {
      File candidateFile = new File(candidate);
      if (candidateFile.isFile() && candidateFile.canExecute()) {
        return candidate;
      }
    }
    return "/bin/sh";
  }

  private static boolean isWindowsBatchScript(@NotNull String agyPath) {
    String lower = agyPath.trim().toLowerCase(Locale.ROOT);
    return lower.endsWith(".cmd") || lower.endsWith(".bat");
  }

  private static boolean supportsLoginInteractiveFlags(String shellPath) {
    String name = new File(shellPath).getName().toLowerCase(Locale.ROOT);
    return switch (name) {
      case "bash", "zsh", "fish" -> true;
      default -> false;
    };
  }
}
