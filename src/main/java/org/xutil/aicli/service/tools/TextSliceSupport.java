package org.xutil.aicli.service.tools;

import com.intellij.openapi.editor.*;
import com.intellij.openapi.util.*;
import org.jetbrains.annotations.*;

import java.nio.charset.*;
import java.security.*;
import java.util.*;
import java.util.regex.*;

/**
 * Bounded line-window slicing, trailing-line extraction, character truncation (preserving UTF-16
 * surrogate pairs), and lightweight HTML stripping for IDE tool outputs.
 */
public final class TextSliceSupport {

  private static final Pattern HTML_COMMENT_PATTERN = Pattern.compile("<!--.*?-->", Pattern.DOTALL);
  private static final Pattern ANY_HTML_TAG_PATTERN = Pattern.compile("<[^>]+>");
  private static final Pattern KNOWN_HTML_TAG_PATTERN = Pattern.compile(
      "</?(?:html|head|body|p|div|span|br|hr|b|i|u|s|em|strong|code|pre|kbd|tt|a|ul|ol|li|dl|dt|dd|"
          + "h[1-6]|table|thead|tbody|tr|td|th|font|small|big|sub|sup|blockquote)(?:\\s[^>]*)?/?>"
  );
  private static final long FILTER_REGEX_TIMEOUT_NANOS = 500_000_000L;
  private static final Pattern HTML_ENTITY_PATTERN = Pattern.compile(
      "&(nbsp|amp|lt|gt|quot|apos|#39|mdash|ndash|hellip);"
  );
  private static final Pattern WHITESPACE_RUN_PATTERN = Pattern.compile("\\s+");
  private static final Pattern HTML_OPEN_TAG_PATTERN = Pattern.compile("^<html(?:\\s|>)", Pattern.CASE_INSENSITIVE);

  private TextSliceSupport() {
  }

  /**
   * Result of slicing a line-oriented text source.
   *
   * @param content    extracted text content (possibly with a character truncation marker)
   * @param startLine  1-based first line included, or {@code 0} when empty
   * @param endLine    1-based last line included, or {@code 0} when empty
   * @param totalLines total number of lines in the source
   * @param truncated  {@code true} if lines or characters were omitted
   */
  public record LineSlice(@NotNull String content, int startLine, int endLine, int totalLines, boolean truncated) {
  }

  /**
   * Result of filtering line-oriented console or log output against a query.
   *
   * @param content      matching and surrounding context lines joined by newlines (prefixed with {@code L<line>: })
   * @param matchedLines total number of matching lines in {@code source}
   * @param shownLines   number of output lines (matches plus context) included in {@code content}
   * @param totalLines   total number of lines in {@code source}
   * @param truncated    {@code true} when output lines or characters exceeded output bounds
   */
  public record FilteredLinesResult(
      @NotNull String content,
      int matchedLines,
      int shownLines,
      int totalLines,
      boolean truncated
  ) {
  }

  private record LineWindow(int startLine, int endLine) {
  }

  private record RawTail(
      @NotNull String excerpt,
      int totalLines,
      int totalChars,
      boolean truncated,
      @NotNull LineSource source
  ) {
  }

  /**
   * Abstraction over an indexed sequence of text lines backed by either a {@link Document} or a {@link String}.
   */
  interface LineSource {
    /**
     * Returns the number of lines in the source.
     *
     * @return total line count
     */
    int lineCount();

    /**
     * Returns the total character length of the source.
     *
     * @return character length
     */
    int textLength();

    /**
     * Returns the inclusive 0-based start offset of {@code zeroBasedLine}.
     *
     * @param zeroBasedLine 0-based line index
     * @return start offset
     */
    int lineStartOffset(int zeroBasedLine);

    /**
     * Returns the exclusive 0-based end offset of {@code zeroBasedLine}.
     *
     * @param zeroBasedLine 0-based line index
     * @return end offset
     */
    int lineEndOffset(int zeroBasedLine);

    /**
     * Returns the text slice between {@code startOffset} and {@code endOffset}.
     *
     * @param startOffset inclusive 0-based start offset
     * @param endOffset   exclusive 0-based end offset
     * @return substring text
     */
    String getText(int startOffset, int endOffset);
  }

  /**
   * {@link LineSource} adapter backed directly by an IntelliJ {@link Document}.
   *
   * @param doc backing document
   */
  record DocumentLineSource(@NotNull Document doc) implements LineSource {
    /**
     * {@inheritDoc}
     */
    @Override
    public int lineCount() {
      return doc.getLineCount();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public int textLength() {
      return doc.getTextLength();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public int lineStartOffset(int zeroBasedLine) {
      return doc.getLineStartOffset(zeroBasedLine);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public int lineEndOffset(int zeroBasedLine) {
      return doc.getLineEndOffset(zeroBasedLine);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public String getText(int startOffset, int endOffset) {
      return doc.getText(new TextRange(startOffset, endOffset));
    }
  }

  /**
   * {@link LineSource} backed by an in-memory string with line endings normalized to {@code \n}.
   */
  static final class StringLineSource implements LineSource {
    private final String text;
    private final int[] lineStarts;

    /**
     * Creates a line source from {@code rawText}, normalizing CR/CRLF line endings to LF.
     *
     * @param rawText input text
     */
    StringLineSource(@NotNull String rawText) {
      this.text = rawText.indexOf('\r') >= 0
          ? rawText.replace("\r\n", "\n").replace('\r', '\n')
          : rawText;
      if (text.isEmpty()) {
        this.lineStarts = new int[0];
        return;
      }
      int count = 1;
      for (int pos = 0; (pos = text.indexOf('\n', pos)) >= 0; pos++) {
        count++;
      }
      this.lineStarts = new int[count];
      int idx = 1;
      for (int pos = 0; (pos = text.indexOf('\n', pos)) >= 0; pos++) {
        lineStarts[idx++] = pos + 1;
      }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public int lineCount() {
      return lineStarts.length;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public int textLength() {
      return text.length();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public int lineStartOffset(int zeroBasedLine) {
      return lineStarts[zeroBasedLine];
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public int lineEndOffset(int zeroBasedLine) {
      return zeroBasedLine + 1 < lineStarts.length ? lineStarts[zeroBasedLine + 1] - 1 : text.length();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public String getText(int startOffset, int endOffset) {
      return text.substring(startOffset, endOffset);
    }
  }

  /**
   * Extracts a line window from {@code text} centered around {@code [focusStartLine, focusEndLine]}
   * using the default {@link IdeToolConstants#MAX_CONTENT_CHARS} character cap.
   *
   * @param text           source text
   * @param focusStartLine 1-based start of the focused region
   * @param focusEndLine   1-based end of the focused region
   * @param maxLines       maximum lines to include when {@code full} is {@code false}
   * @param full           when {@code true}, returns all lines subject only to character capping
   * @return sliced line window with metadata
   */
  public static @NotNull LineSlice sliceWindow(
      @NotNull String text,
      int focusStartLine,
      int focusEndLine,
      int maxLines,
      boolean full
  ) {
    return sliceWindow(text, focusStartLine, focusEndLine, maxLines, full, IdeToolConstants.MAX_CONTENT_CHARS);
  }

  /**
   * Extracts a line window from {@code text} centered around {@code [focusStartLine, focusEndLine]}
   * bounded by {@code maxChars}.
   *
   * @param text           source text
   * @param focusStartLine 1-based start of the focused region
   * @param focusEndLine   1-based end of the focused region
   * @param maxLines       maximum lines to include when {@code full} is {@code false}
   * @param full           when {@code true}, returns all lines subject only to {@code maxChars}
   * @param maxChars       maximum characters to retain ({@code <= 0} disables character capping)
   * @return sliced line window with metadata
   */
  public static @NotNull LineSlice sliceWindow(
      @NotNull String text,
      int focusStartLine,
      int focusEndLine,
      int maxLines,
      boolean full,
      int maxChars
  ) {
    return sliceSource(new StringLineSource(text), focusStartLine, focusEndLine, maxLines, full, maxChars);
  }

  /**
   * Returns up to the last {@code maxLines} lines of {@code text}, bounded by
   * {@link IdeToolConstants#MAX_CONTENT_CHARS}.
   *
   * @param text     source text
   * @param maxLines maximum trailing lines to return
   * @return trailing line slice
   */
  public static @NotNull LineSlice tailLines(@NotNull String text, int maxLines) {
    return tailLines(text, maxLines, IdeToolConstants.MAX_CONTENT_CHARS);
  }

  /**
   * Returns up to the last {@code maxLines} lines of {@code text}, keeping the tail within {@code maxChars}.
   *
   * @param text     source text
   * @param maxLines maximum trailing lines to return
   * @param maxChars maximum characters to retain ({@code <= 0} disables character capping)
   * @return trailing line slice
   */
  public static @NotNull LineSlice tailLines(@NotNull String text, int maxLines, int maxChars) {
    return tailSource(new StringLineSource(text), maxLines, maxChars);
  }

  /**
   * Extracts a line window directly from an IntelliJ {@link Document} centered around the given
   * 1-based line range.
   *
   * @param doc            backing document
   * @param focusStartLine 1-based start of the focused region
   * @param focusEndLine   1-based end of the focused region
   * @param maxLines       maximum lines when {@code full} is {@code false}
   * @param full           when {@code true}, returns all lines subject to {@code maxChars}
   * @param maxChars       maximum characters to retain
   * @return sliced line window with metadata
   */
  static @NotNull LineSlice sliceDocument(
      @NotNull Document doc,
      int focusStartLine,
      int focusEndLine,
      int maxLines,
      boolean full,
      int maxChars
  ) {
    return sliceSource(new DocumentLineSource(doc), focusStartLine, focusEndLine, maxLines, full, maxChars);
  }

  /**
   * Extracts an explicit 1-based line range (or centered fallback around {@code [focusStartLine, focusEndLine]})
   * directly from an IntelliJ {@link Document}.
   *
   * @param doc                backing document
   * @param requestedStartLine optional 1-based start line
   * @param requestedEndLine   optional 1-based end line
   * @param focusStartLine     1-based start of the focused region
   * @param focusEndLine       1-based end of the focused region
   * @param maxLines           maximum lines when {@code full} is {@code false}
   * @param full               when {@code true}, returns all requested lines subject to {@code maxChars}
   * @param maxChars           maximum characters to retain
   * @return sliced line window with metadata
   */
  static @NotNull LineSlice sliceDocument(
      @NotNull Document doc,
      @Nullable Integer requestedStartLine,
      @Nullable Integer requestedEndLine,
      int focusStartLine,
      int focusEndLine,
      int maxLines,
      boolean full,
      int maxChars
  ) {
    return sliceSource(
        new DocumentLineSource(doc),
        requestedStartLine,
        requestedEndLine,
        focusStartLine,
        focusEndLine,
        maxLines,
        full,
        maxChars
    );
  }

  /**
   * Extracts an explicit 1-based line range (or centered fallback) from {@code text}, returning
   * an empty slice {@code (0, 0, total, false)} when {@code requestedStartLine} is past the end
   * of {@code text}.
   *
   * @param text               source text
   * @param requestedStartLine optional 1-based start line
   * @param requestedEndLine   optional 1-based end line
   * @param maxLines           maximum lines when {@code full} is {@code false}
   * @param full               whether to include all requested lines subject to character capping
   * @param maxChars           maximum characters to retain
   * @return sliced line window with metadata
   */
  public static @NotNull LineSlice sliceWindowRange(
      @NotNull String text,
      @Nullable Integer requestedStartLine,
      @Nullable Integer requestedEndLine,
      int maxLines,
      boolean full,
      int maxChars
  ) {
    return sliceSource(
        new StringLineSource(text),
        requestedStartLine,
        requestedEndLine,
        1,
        1,
        maxLines,
        full,
        maxChars
    );
  }

  /**
   * Filters lines from {@code text} matching {@code query} (case-insensitive regex with literal fallback),
   * retaining up to the last {@code maxLines} matches annotated with 1-based line numbers.
   *
   * @param text     source log/console text
   * @param query    regex or literal substring filter
   * @param maxLines maximum trailing matching lines to keep
   * @param maxChars maximum characters to retain
   * @return filtered result, or {@code null} when {@code text} is empty or {@code query} is blank
   */
  public static @Nullable FilteredLinesResult filterTextLines(
      @NotNull String text,
      @NotNull String query,
      int maxLines,
      int maxChars
  ) {
    return filterTextLines(text, query, maxLines, maxChars, 0);
  }

  /**
   * Filters lines from {@code text} matching {@code query} (case-insensitive regex with literal fallback),
   * optionally including up to {@code contextLines} surrounding lines around each match and
   * retaining up to the last {@code maxLines} output lines annotated with 1-based line numbers.
   *
   * @param text         source log/console text
   * @param query        regex or literal substring filter
   * @param maxLines     maximum trailing output lines to keep
   * @param maxChars     maximum characters to retain
   * @param contextLines surrounding context lines before and after each matching line
   * @return filtered result, or {@code null} when {@code text} is empty or {@code query} is blank
   */
  public static @Nullable FilteredLinesResult filterTextLines(
      @NotNull String text,
      @NotNull String query,
      int maxLines,
      int maxChars,
      int contextLines
  ) {
    if (query.isBlank() || text.isEmpty()) {
      return null;
    }
    return filterSourceLines(List.of(new StringLineSource(text)), query, maxLines, maxChars, contextLines);
  }

  /**
   * Filters lines across {@code sources} matching {@code query} (deduplicating mirrored console
   * buffers when multiple sources are provided, delimiting multi-source matches with
   * {@code --- source N ---}, and aborting regex matching after a 500 ms budget),
   * retaining up to the last {@code maxLines} matches annotated with 1-based line numbers.
   *
   * @param sources  line sources to search
   * @param query    regex or literal substring filter
   * @param maxLines maximum trailing output lines to keep
   * @param maxChars maximum characters to retain
   * @return filtered result, or {@code null} when no content exists or {@code query} is blank
   */
  static @Nullable FilteredLinesResult filterSourceLines(
      @NotNull List<? extends LineSource> sources,
      @NotNull String query,
      int maxLines,
      int maxChars
  ) {
    return filterSourceLines(sources, query, maxLines, maxChars, 0);
  }

  /**
   * Filters lines across {@code sources} matching {@code query} (deduplicating mirrored console
   * buffers when multiple sources are provided, delimiting multi-source matches with
   * {@code --- source N ---}, and aborting regex matching after a 500 ms budget),
   * optionally including {@code contextLines} surrounding lines around each match.
   *
   * @param sources      line sources to search
   * @param query        regex or literal substring filter
   * @param maxLines     maximum trailing output lines to keep
   * @param maxChars     maximum characters to retain
   * @param contextLines surrounding context lines before and after each matching line
   * @return filtered result, or {@code null} when no content exists or {@code query} is blank
   */
  static @Nullable FilteredLinesResult filterSourceLines(
      @NotNull List<? extends LineSource> sources,
      @NotNull String query,
      int maxLines,
      int maxChars,
      int contextLines
  ) {
    String cleanQuery = query.trim();
    if (cleanQuery.isEmpty() || sources.isEmpty()) {
      return null;
    }
    Pattern pattern = compileFilterPattern(cleanQuery);
    int safeMaxLines = Math.max(1, maxLines);
    int safeContext = Math.max(0, contextLines);

    int totalSourceLines = 0;
    int totalMatched = 0;
    int totalKeptCandidates = 0;
    boolean sawAnyContent = false;
    ArrayDeque<EmittedLine> kept = new ArrayDeque<>(Math.min(safeMaxLines, 128));
    boolean deduplicateMirrors = sources.size() > 1;
    Set<String> seenMirrorFingerprints = deduplicateMirrors ? new HashSet<>() : Set.of();
    long regexDeadlineNanos = System.nanoTime() + FILTER_REGEX_TIMEOUT_NANOS;
    boolean regexTimedOut = false;
    int sourceOrdinal = 0;

    sourceLoop:
    for (LineSource source : sources) {
      if (source.textLength() <= 0) {
        continue;
      }
      int total = source.lineCount();
      if (total <= 0) {
        continue;
      }
      if (deduplicateMirrors && !seenMirrorFingerprints.add(sourceFingerprint(source))) {
        continue;
      }
      sourceOrdinal++;
      sawAnyContent = true;
      totalSourceLines += total;
      int lastEmittedLine0 = -1;
      int pendingAfterUntil0 = -1;
      for (int line0 = 0; line0 < total; line0++) {
        String line = source.getText(source.lineStartOffset(line0), source.lineEndOffset(line0));
        boolean matched;
        try {
          matched = pattern.matcher(new DeadlineCharSequence(line, regexDeadlineNanos)).find();
        } catch (RegexTimeoutException ignored) {
          regexTimedOut = true;
          break sourceLoop;
        }
        if (matched) {
          totalMatched++;
          int windowStart0 = Math.max(lastEmittedLine0 + 1, line0 - safeContext);
          for (int prev0 = windowStart0; prev0 < line0; prev0++) {
            String prevLine = source.getText(source.lineStartOffset(prev0), source.lineEndOffset(prev0));
            totalKeptCandidates++;
            appendBoundedLine(kept, safeMaxLines, new EmittedLine(sourceOrdinal, "L" + (prev0 + 1) + ": " + prevLine));
            lastEmittedLine0 = prev0;
          }
          totalKeptCandidates++;
          appendBoundedLine(kept, safeMaxLines, new EmittedLine(sourceOrdinal, "L" + (line0 + 1) + ": " + line));
          lastEmittedLine0 = line0;
          pendingAfterUntil0 = (int) Math.min((long) total - 1, (long) line0 + safeContext);
        } else if (line0 <= pendingAfterUntil0 && line0 > lastEmittedLine0) {
          totalKeptCandidates++;
          appendBoundedLine(kept, safeMaxLines, new EmittedLine(sourceOrdinal, "L" + (line0 + 1) + ": " + line));
          lastEmittedLine0 = line0;
        }
      }
    }
    if (!sawAnyContent) {
      return null;
    }
    String content = formatEmittedLines(kept);
    int shownLines = kept.size();
    boolean truncated = totalKeptCandidates > safeMaxLines || regexTimedOut;
    if (regexTimedOut) {
      String notice = "... [console_filter regex timed out; narrow the pattern or use a simpler substring]";
      content = content.isEmpty() ? notice : content + "\n" + notice;
    }
    if (maxChars > 0 && content.length() > maxChars) {
      content = truncateChars(content, maxChars, true);
      shownLines = countLinesAfterTruncationHeader(content);
      truncated = true;
    }
    return new FilteredLinesResult(content, totalMatched, shownLines, totalSourceLines, truncated);
  }

  private record EmittedLine(int sourceOrdinal, @NotNull String text) {
  }

  private static @NotNull String formatEmittedLines(@NotNull ArrayDeque<EmittedLine> kept) {
    if (kept.isEmpty()) {
      return "";
    }
    StringBuilder sb = new StringBuilder();
    int previousSource = -1;
    boolean multiSource = false;
    for (EmittedLine line : kept) {
      if (previousSource != -1 && line.sourceOrdinal() != previousSource) {
        multiSource = true;
        break;
      }
      previousSource = line.sourceOrdinal();
    }
    previousSource = -1;
    for (EmittedLine line : kept) {
      if (sb.length() > 0) {
        sb.append('\n');
      }
      if (multiSource && line.sourceOrdinal() != previousSource) {
        sb.append("--- source ").append(line.sourceOrdinal()).append(" ---\n");
      }
      sb.append(line.text());
      previousSource = line.sourceOrdinal();
    }
    return sb.toString();
  }

  private static <T> void appendBoundedLine(@NotNull ArrayDeque<T> kept, int maxLines, @NotNull T line) {
    if (kept.size() == maxLines) {
      kept.removeFirst();
    }
    kept.addLast(line);
  }

  private static int countLinesAfterTruncationHeader(@NotNull String content) {
    int nl = content.indexOf('\n');
    String body = nl >= 0 ? content.substring(nl + 1) : "";
    if (body.startsWith("\n")) {
      body = body.substring(1);
    }
    if (body.isEmpty()) {
      return 0;
    }
    int count = 1;
    for (int pos = 0; (pos = body.indexOf('\n', pos)) >= 0; pos++) {
      count++;
    }
    return count;
  }

  private static @NotNull String sourceFingerprint(@NotNull LineSource source) {
    int total = source.lineCount();
    int textLen = source.textLength();
    if (total <= 0) {
      return "0:" + textLen;
    }
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      int chunkSize = 8192;
      for (int line0 = 0; line0 < total; line0++) {
        int start = source.lineStartOffset(line0);
        int end = source.lineEndOffset(line0);
        for (int pos = start; pos < end; ) {
          int chunkEnd = Math.min(end, pos + chunkSize);
          String chunk = source.getText(pos, chunkEnd);
          if (chunkEnd < end && !chunk.isEmpty() && Character.isHighSurrogate(chunk.charAt(chunk.length() - 1))) {
            chunkEnd++;
            chunk = chunk + source.getText(chunkEnd - 1, chunkEnd);
          }
          md.update(chunk.getBytes(StandardCharsets.UTF_8));
          pos = chunkEnd;
        }
        md.update((byte) '\0');
      }
      return total + ":" + textLen + ":" + HexFormat.of().formatHex(md.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  private static final class RegexTimeoutException extends RuntimeException {
    private static final RegexTimeoutException INSTANCE = new RegexTimeoutException();

    private RegexTimeoutException() {
      super(null, null, false, false);
    }
  }

  private static final class DeadlineCharSequence implements CharSequence {
    private final CharSequence delegate;
    private final long deadlineNanos;
    private int steps;

    private DeadlineCharSequence(@NotNull CharSequence delegate, long deadlineNanos) {
      this.delegate = delegate;
      this.deadlineNanos = deadlineNanos;
    }

    private void checkDeadline() {
      if ((++steps & 1023) == 0 && System.nanoTime() - deadlineNanos >= 0L) {
        throw RegexTimeoutException.INSTANCE;
      }
    }

    @Override
    public int length() {
      return delegate.length();
    }

    @Override
    public char charAt(int index) {
      checkDeadline();
      return delegate.charAt(index);
    }

    @Override
    public @NotNull CharSequence subSequence(int start, int end) {
      checkDeadline();
      return new DeadlineCharSequence(delegate.subSequence(start, end), deadlineNanos);
    }

    @Override
    public @NotNull String toString() {
      return delegate.toString();
    }
  }

  private static @NotNull Pattern compileFilterPattern(@NotNull String query) {
    try {
      return Pattern.compile(query, Pattern.CASE_INSENSITIVE);
    } catch (PatternSyntaxException ignored) {
      return Pattern.compile(query, Pattern.CASE_INSENSITIVE | Pattern.LITERAL);
    }
  }

  /**
   * Extracts selected editor text capped at {@link IdeToolConstants#MAX_SELECTION_CHARS}.
   *
   * @param editor active text editor
   * @param doc    editor document
   * @param sel    selection model
   * @return selected text, bounded in size without splitting surrogate pairs
   */
  static @NotNull String extractSelectedText(Editor editor, Document doc, SelectionModel sel) {
    if (editor.getCaretModel().getCaretCount() == 1) {
      int start = Math.max(0, sel.getSelectionStart());
      int end = Math.max(start, sel.getSelectionEnd());
      return extractBoundedText(new DocumentLineSource(doc), start, end, IdeToolConstants.MAX_SELECTION_CHARS, false, true);
    }
    List<Caret> carets = new ArrayList<>(editor.getCaretModel().getAllCarets());
    carets.sort(Comparator.comparingInt(Caret::getSelectionStart).thenComparingInt(Caret::getSelectionEnd));
    int maxChars = IdeToolConstants.MAX_SELECTION_CHARS;
    StringBuilder combined = new StringBuilder();
    int totalLen = 0;
    for (Caret caret : carets) {
      if (!caret.hasSelection()) {
        continue;
      }
      int segLen = Math.max(0, caret.getSelectionEnd() - caret.getSelectionStart());
      if (segLen == 0) {
        continue;
      }
      if (totalLen > 0) {
        totalLen += 1;
      }
      totalLen += segLen;
      if (combined.length() < maxChars) {
        String text = caret.getSelectedText();
        if (text != null && !text.isEmpty()) {
          if (!combined.isEmpty()) {
            if (combined.length() + 1 >= maxChars) {
              continue;
            }
            combined.append('\n');
          }
          int remaining = maxChars - combined.length();
          if (remaining > 0) {
            combined.append(text, 0, Math.min(text.length(), remaining));
          }
        }
      }
    }
    if (combined.isEmpty()) {
      return truncateChars(Objects.requireNonNullElse(sel.getSelectedText(), ""), maxChars, false);
    }
    String raw = combined.toString();
    if (totalLen <= maxChars && raw.length() <= maxChars) {
      return raw;
    }
    String rawExcerpt = raw.substring(0, Math.min(raw.length(), maxChars));
    String safeExcerpt = trimSplitSurrogate(rawExcerpt, false);
    return formatCharTruncation(safeExcerpt, Math.max(totalLen, raw.length()), maxChars, false);
  }

  /**
   * Deduplicates mirrored/identical buffers and combines trailing excerpts from multiple text buffers
   * into a single {@link LineSlice}.
   *
   * @param texts    candidate text buffers
   * @param maxLines maximum trailing lines in the combined slice
   * @param maxChars maximum characters in the combined slice
   * @return combined trailing slice, or {@code null} if all inputs are empty
   */
  public static @Nullable LineSlice combineTextTails(@NotNull List<String> texts, int maxLines, int maxChars) {
    List<StringLineSource> sources = texts.stream().map(StringLineSource::new).toList();
    return combineLineTails(sources, maxLines, maxChars);
  }

  /**
   * Combines non-empty {@link LineSource} tails, collapsing duplicate mirrored or split console
   * sources identified by source fingerprint.
   *
   * @param sources  candidate line sources
   * @param maxLines maximum trailing lines
   * @param maxChars maximum characters
   * @return combined trailing slice, or {@code null} if all sources are empty
   */
  static @Nullable LineSlice combineLineTails(
      @NotNull List<? extends LineSource> sources,
      int maxLines,
      int maxChars
  ) {
    List<LineSource> nonEmpty = sources.stream()
        .filter(s -> s.textLength() > 0)
        .map(LineSource.class::cast)
        .toList();
    if (nonEmpty.isEmpty()) {
      return null;
    }
    if (nonEmpty.size() == 1) {
      return tailSource(nonEmpty.getFirst(), maxLines, maxChars);
    }

    Map<String, RawTail> distinctSources = new LinkedHashMap<>(nonEmpty.size());
    for (LineSource source : nonEmpty) {
      String fingerprint = sourceFingerprint(source);
      if (!distinctSources.containsKey(fingerprint)) {
        distinctSources.put(fingerprint, tailSourceRaw(source, maxLines, maxChars));
      }
    }
    if (distinctSources.size() == 1) {
      return tailSource(distinctSources.values().iterator().next().source(), maxLines, maxChars);
    }

    List<RawTail> tails = List.copyOf(distinctSources.values());
    String joined = String.join("\n", tails.stream().map(RawTail::excerpt).toList());
    LineSlice combined = tailLines(joined, maxLines, maxChars);
    int totalLines = tails.stream().mapToInt(RawTail::totalLines).sum();
    int totalSourceChars = tails.stream().mapToInt(RawTail::totalChars).sum();
    boolean anyTruncated = combined.truncated() || tails.stream().anyMatch(RawTail::truncated);
    if (!anyTruncated) {
      return combined;
    }
    String content = combined.content();
    boolean charTruncated = false;
    if (maxChars > 0 && content.startsWith("... [truncated, kept last ") && totalSourceChars > 0) {
      content = content.replaceFirst(
          "\\.\\.\\. \\[truncated, kept last (\\d+) of \\d+ chars]",
          "... [truncated, kept last $1 of " + totalSourceChars + " chars]"
      );
      charTruncated = true;
    } else if (!combined.truncated() && !content.startsWith("... [truncated")) {
      content = "... [truncated, earlier output omitted]\n" + content;
    }
    int shownLines = charTruncated
        ? countLinesAfterTruncationHeader(content)
        : Math.max(1, combined.endLine() - combined.startLine() + 1);
    int startLine = Math.max(1, totalLines - Math.max(1, shownLines) + 1);
    return new LineSlice(content, startLine, totalLines, totalLines, true);
  }

  private static @NotNull LineSlice sliceSource(
      @NotNull LineSource source,
      int focusStartLine,
      int focusEndLine,
      int maxLines,
      boolean full,
      int maxChars
  ) {
    return sliceSource(source, null, null, focusStartLine, focusEndLine, maxLines, full, maxChars);
  }

  private static @NotNull LineSlice sliceSource(
      @NotNull LineSource source,
      @Nullable Integer requestedStartLine,
      @Nullable Integer requestedEndLine,
      int focusStartLine,
      int focusEndLine,
      int maxLines,
      boolean full,
      int maxChars
  ) {
    int total = source.lineCount();
    if (total <= 0) {
      return new LineSlice("", 0, 0, 0, false);
    }
    int safeMaxLines = Math.max(1, maxLines);
    if (requestedStartLine != null || requestedEndLine != null) {
      if (requestedStartLine != null && requestedStartLine > total) {
        return new LineSlice("", 0, 0, total, false);
      }
      int resolvedStart = requestedStartLine != null ? Math.clamp(requestedStartLine, 1, total) : 1;
      int resolvedEnd = requestedEndLine != null
          ? Math.clamp(requestedEndLine, resolvedStart, total)
          : (full ? total : Math.min(total, (int) Math.min(Integer.MAX_VALUE, (long) resolvedStart + safeMaxLines - 1)));
      if (!full && (resolvedEnd - resolvedStart + 1) > safeMaxLines) {
        resolvedEnd = resolvedStart + safeMaxLines - 1;
      }
      int startOffset = source.lineStartOffset(resolvedStart - 1);
      int endOffset = source.lineEndOffset(resolvedEnd - 1);
      boolean charTruncated = maxChars > 0 && (endOffset - startOffset) > maxChars;
      boolean lineTruncated = resolvedStart > 1 || resolvedEnd < total;
      String content = extractBoundedText(source, startOffset, endOffset, maxChars, false, true);
      return new LineSlice(content, resolvedStart, resolvedEnd, total, lineTruncated || charTruncated);
    }
    if (full || total <= safeMaxLines) {
      int totalLen = source.textLength();
      boolean charTruncated = maxChars > 0 && totalLen > maxChars;
      String content = extractBoundedText(source, 0, totalLen, maxChars, false, true);
      return new LineSlice(content, 1, total, total, charTruncated);
    }
    LineWindow window = computeWindow(total, focusStartLine, focusEndLine, safeMaxLines);
    int startOffset = source.lineStartOffset(window.startLine() - 1);
    int endOffset = source.lineEndOffset(window.endLine() - 1);
    String content = extractBoundedText(source, startOffset, endOffset, maxChars, false, true);
    return new LineSlice(content, window.startLine(), window.endLine(), total, true);
  }

  private static @NotNull RawTail tailSourceRaw(@NotNull LineSource source, int maxLines, int maxChars) {
    LineSlice slice = tailSource(source, maxLines, maxChars, false);
    return new RawTail(slice.content(), slice.totalLines(), source.textLength(), slice.truncated(), source);
  }

  private static @NotNull LineSlice tailSource(@NotNull LineSource source, int maxLines, int maxChars) {
    return tailSource(source, maxLines, maxChars, true);
  }

  private static @NotNull LineSlice tailSource(
      @NotNull LineSource source,
      int maxLines,
      int maxChars,
      boolean withTruncationMarker
  ) {
    int total = source.lineCount();
    if (total <= 0) {
      return new LineSlice("", 0, 0, 0, false);
    }
    int safeMaxLines = Math.max(1, maxLines);
    int startLine = total <= safeMaxLines ? 1 : total - safeMaxLines + 1;
    boolean lineTruncated = startLine > 1;
    int startOffset = source.lineStartOffset(startLine - 1);
    int endOffset = source.lineEndOffset(total - 1);
    boolean charTruncated = maxChars > 0 && (endOffset - startOffset) > maxChars;
    String content = extractBoundedText(source, startOffset, endOffset, maxChars, true, withTruncationMarker);
    return new LineSlice(content, startLine, total, total, lineTruncated || charTruncated);
  }

  private static String extractBoundedText(
      LineSource source,
      int startOffset,
      int endOffset,
      int maxChars,
      boolean keepTail,
      boolean withTruncationMarker
  ) {
    int maxLen = source.textLength();
    int clampedStart = Math.clamp(startOffset, 0, maxLen);
    int clampedEnd = Math.clamp(endOffset, clampedStart, maxLen);
    int len = clampedEnd - clampedStart;
    if (maxChars <= 0 || len <= maxChars) {
      return source.getText(clampedStart, clampedEnd);
    }
    String rawExcerpt = keepTail
        ? source.getText(clampedEnd - maxChars, clampedEnd)
        : source.getText(clampedStart, clampedStart + maxChars);
    String safeExcerpt = trimSplitSurrogate(rawExcerpt, keepTail);
    return withTruncationMarker ? formatCharTruncation(safeExcerpt, len, maxChars, keepTail) : safeExcerpt;
  }

  private static LineWindow computeWindow(int total, int focusStartLine, int focusEndLine, int maxLines) {
    int clampedStart = Math.clamp(focusStartLine, 1, total);
    int clampedEnd = Math.clamp(focusEndLine, clampedStart, total);
    int midpoint = clampedStart + (clampedEnd - clampedStart) / 2;

    int startLine = Math.max(1, midpoint - maxLines / 2);
    int endLine = startLine + maxLines - 1;
    if (endLine > total) {
      endLine = total;
      startLine = Math.max(1, endLine - maxLines + 1);
    }
    return new LineWindow(startLine, endLine);
  }

  /**
   * Truncates {@code text} to at most {@code maxChars} code units (avoiding split UTF-16 surrogate
   * pairs) and prepends or appends a truncation summary marker.
   *
   * @param text     input string
   * @param maxChars maximum characters to keep ({@code <= 0} disables truncation)
   * @param keepTail {@code true} to keep the end of {@code text}; {@code false} to keep the start
   * @return original string if within bounds, or bounded excerpt with marker
   */
  public static @NotNull String truncateChars(@NotNull String text, int maxChars, boolean keepTail) {
    if (maxChars <= 0 || text.length() <= maxChars) {
      return text;
    }
    String rawExcerpt = keepTail
        ? text.substring(text.length() - maxChars)
        : text.substring(0, maxChars);
    String safeExcerpt = trimSplitSurrogate(rawExcerpt, keepTail);
    return formatCharTruncation(safeExcerpt, text.length(), maxChars, keepTail);
  }

  private static String trimSplitSurrogate(String excerpt, boolean keepTail) {
    if (excerpt.isEmpty()) {
      return excerpt;
    }
    // Drop orphaned surrogate code units at the cut boundary so output remains valid UTF-16.
    if (keepTail && Character.isLowSurrogate(excerpt.charAt(0))) {
      return excerpt.substring(1);
    }
    if (!keepTail && Character.isHighSurrogate(excerpt.charAt(excerpt.length() - 1))) {
      return excerpt.substring(0, excerpt.length() - 1);
    }
    return excerpt;
  }

  private static String formatCharTruncation(String excerpt, int totalChars, int maxChars, boolean keepTail) {
    return keepTail
        ? "... [truncated, kept last " + maxChars + " of " + totalChars + " chars]\n" + excerpt
        : excerpt + "\n... [truncated at " + maxChars + " of " + totalChars + " chars]";
  }

  /**
   * Computes 1-based inclusive {@code [startLine, endLine]} bounds for a document offset range,
   * excluding a trailing newline boundary when {@code endOffset} sits at column 1 of the next line.
   *
   * @param doc         target document
   * @param startOffset selection start offset
   * @param endOffset   selection end offset
   * @return two-element array {@code [startLine, endLine]} (1-based)
   */
  public static int @NotNull [] offsetRangeToLineBounds(@NotNull Document doc, int startOffset, int endOffset) {
    int lineCount = doc.getLineCount();
    if (lineCount <= 0) {
      return new int[]{1, 1};
    }
    int clampedStart = Math.clamp(startOffset, 0, doc.getTextLength());
    int clampedEnd = Math.clamp(endOffset, clampedStart, doc.getTextLength());
    int startLine = doc.getLineNumber(clampedStart) + 1;
    int endLine0 = doc.getLineNumber(clampedEnd);
    if (clampedEnd > clampedStart && endLine0 > 0 && doc.getLineStartOffset(endLine0) == clampedEnd) {
      endLine0--;
    }
    int endLine = Math.max(startLine, endLine0 + 1);
    return new int[]{startLine, endLine};
  }

  /**
   * Returns {@code true} if {@code text} starts with an {@code <html>} tag (ignoring leading whitespace).
   *
   * @param text candidate text
   * @return {@code true} if HTML-wrapped
   */
  public static boolean looksLikeHtml(@NotNull String text) {
    String trimmed = text.stripLeading();
    return HTML_OPEN_TAG_PATTERN.matcher(trimmed).find();
  }

  /**
   * Truncates {@code text} to at most {@code maxChars} characters, appending {@code …} when truncated
   * and avoiding splitting UTF-16 surrogate pairs.
   *
   * @param text     input string
   * @param maxChars maximum resulting length including ellipsis ({@code <= 0} disables truncation)
   * @return bounded string
   */
  public static @NotNull String truncateWithEllipsis(@NotNull String text, int maxChars) {
    if (maxChars <= 0 || text.length() <= maxChars) {
      return text;
    }
    int cut = maxChars - 1;
    if (cut > 0 && Character.isHighSurrogate(text.charAt(cut - 1))) {
      cut--;
    }
    return text.substring(0, cut).trim() + "…";
  }

  /**
   * Strips HTML tags, decodes common entities, and collapses whitespace into single spaces.
   *
   * <p>When {@code raw} is not {@code <html>}-wrapped, only recognized lowercase HTML tags and comments are
   * removed so plain-text angle brackets such as {@code List<String>} are preserved.
   *
   * @param raw raw HTML or plain text, or {@code null}
   * @return normalized plain text, or an empty string when {@code raw} is {@code null} or blank
   */
  public static @NotNull String stripHtml(@Nullable String raw) {
    if (raw == null || raw.isBlank()) {
      return "";
    }
    String withoutComments = HTML_COMMENT_PATTERN.matcher(raw).replaceAll(" ");
    Pattern tagPattern = looksLikeHtml(withoutComments) ? ANY_HTML_TAG_PATTERN : KNOWN_HTML_TAG_PATTERN;
    String noTags = tagPattern.matcher(withoutComments).replaceAll(" ");
    String decoded = HTML_ENTITY_PATTERN.matcher(noTags).replaceAll(mr -> switch (mr.group(1)) {
      case "nbsp" -> " ";
      case "amp" -> "&";
      case "lt" -> "<";
      case "gt" -> ">";
      case "quot" -> "\"";
      case "apos", "#39" -> "'";
      case "mdash" -> "—";
      case "ndash" -> "–";
      case "hellip" -> "…";
      default -> mr.group(0);
    });
    return WHITESPACE_RUN_PATTERN.matcher(decoded).replaceAll(" ").trim();
  }
}
