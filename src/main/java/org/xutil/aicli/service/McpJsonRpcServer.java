package org.xutil.aicli.service;

import com.google.gson.*;
import com.google.gson.stream.*;
import com.intellij.openapi.diagnostic.*;
import com.sun.net.httpserver.*;
import org.jetbrains.annotations.*;
import org.xutil.aicli.util.*;

import java.io.*;
import java.net.*;
import java.nio.charset.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/**
 * Loopback Streamable HTTP JSON-RPC 2.0 server implementing the Model Context Protocol (MCP).
 *
 * <p>Binds exclusively to {@code 127.0.0.1} on an ephemeral TCP port and serves {@value #MCP_PATH}
 * for HTTP {@code POST} (supporting single and batch payloads, returning {@code 200 OK} JSON or
 * {@code 202 Accepted} for notifications) and {@code DELETE} ({@code 204 No Content}). Enforces
 * loopback {@code Host} (with bound port matching) and {@code Origin} validation ({@code 403 Forbidden}),
 * optional per-session {@code Authorization: Bearer} authentication ({@code 401 Unauthorized}),
 * a {@value #MAX_REQUEST_BODY_BYTES}-byte request body cap ({@code 413 Payload Too Large}), and
 * MCP protocol versions {@code 2024-11-05}, {@code 2025-03-26}, and {@code 2025-06-18}.
 */
final class McpJsonRpcServer implements Closeable {

  private static final Logger LOG = Logger.getInstance(McpJsonRpcServer.class);

  /**
   * HTTP endpoint path exposed by the loopback server.
   */
  static final String MCP_PATH = "/mcp";
  /**
   * Maximum accepted HTTP request body size in bytes (1 MiB).
   */
  static final int MAX_REQUEST_BODY_BYTES = 1024 * 1024;
  private static final String LATEST_PROTOCOL_VERSION = "2025-06-18";
  private static final Set<String> SUPPORTED_PROTOCOL_VERSIONS = Set.of(
      "2024-11-05",
      "2025-03-26",
      LATEST_PROTOCOL_VERSION
  );

  /**
   * Textual outcome returned by an MCP tool invocation.
   *
   * @param text    plain-text payload wrapped into the MCP {@code content} array
   * @param isError whether the MCP response should mark {@code isError: true}
   */
  record ToolResult(@NotNull String text, boolean isError) {

    /**
     * Creates a successful tool result.
     *
     * @param text response text
     * @return non-error {@link ToolResult}
     */
    static ToolResult ok(@NotNull String text) {
      return new ToolResult(text, false);
    }

    /**
     * Creates an error tool result surfaced to the MCP client with {@code isError: true}.
     *
     * @param message error explanation
     * @return error {@link ToolResult}
     */
    static ToolResult error(@NotNull String message) {
      return new ToolResult(message, true);
    }
  }

  /**
   * Handler invoked by {@link McpJsonRpcServer} when servicing {@code tools/call} requests.
   */
  @FunctionalInterface
  interface ToolExecutor {

    /**
     * Executes the named MCP tool with validated JSON object arguments.
     *
     * @param name      MCP tool name
     * @param arguments JSON arguments object (empty object if omitted by the client)
     * @return tool execution outcome
     */
    @NotNull ToolResult execute(@NotNull String name, @NotNull JsonObject arguments);
  }

  private record RpcOutcome(int httpStatus, @Nullable JsonElement payload) {
    static RpcOutcome accepted() {
      return new RpcOutcome(202, null);
    }

    static RpcOutcome ok(@NotNull JsonElement payload) {
      return new RpcOutcome(200, payload);
    }

    static RpcOutcome badRequest(@NotNull JsonElement errorPayload) {
      return new RpcOutcome(400, errorPayload);
    }
  }

  private final String serverName;
  private final String serverVersion;
  private final Supplier<String> instructionsSupplier;
  private final JsonObject cachedToolsListResult;
  private final ToolExecutor toolExecutor;
  private final byte @Nullable [] bearerTokenBytes;
  private final HttpServer httpServer;

  /**
   * Starts an ephemeral {@code 127.0.0.1} HTTP server bound to {@value #MCP_PATH} without
   * bearer-token authentication.
   *
   * @param serverName      name advertised in {@code initialize.serverInfo}
   * @param serverVersion   version advertised in {@code initialize.serverInfo}
   * @param instructions    system instructions returned during {@code initialize}
   * @param toolDefinitions JSON tool descriptors returned by {@code tools/list}
   * @param toolExecutor    executor invoked for {@code tools/call}
   * @param executor        executor service used by the underlying {@link HttpServer}
   * @throws IOException if binding or starting the loopback HTTP socket fails
   */
  McpJsonRpcServer(
      @NotNull String serverName,
      @NotNull String serverVersion,
      @NotNull String instructions,
      @NotNull List<JsonObject> toolDefinitions,
      @NotNull ToolExecutor toolExecutor,
      @NotNull ExecutorService executor
  ) throws IOException {
    this(serverName, serverVersion, instructions, toolDefinitions, toolExecutor, executor, null);
  }

  /**
   * Starts an ephemeral {@code 127.0.0.1} HTTP server bound to {@value #MCP_PATH}, optionally
   * requiring a per-session {@code Authorization: Bearer <token>} header on every request.
   *
   * @param serverName      name advertised in {@code initialize.serverInfo}
   * @param serverVersion   version advertised in {@code initialize.serverInfo}
   * @param instructions    system instructions returned during {@code initialize}
   * @param toolDefinitions JSON tool descriptors returned by {@code tools/list}
   * @param toolExecutor    executor invoked for {@code tools/call}
   * @param executor        executor service used by the underlying {@link HttpServer}
   * @param bearerToken     optional per-session bearer token; {@code null} or blank disables auth
   * @throws IOException if binding or starting the loopback HTTP socket fails
   */
  McpJsonRpcServer(
      @NotNull String serverName,
      @NotNull String serverVersion,
      @NotNull String instructions,
      @NotNull List<JsonObject> toolDefinitions,
      @NotNull ToolExecutor toolExecutor,
      @NotNull ExecutorService executor,
      @Nullable String bearerToken
  ) throws IOException {
    this(serverName, serverVersion, () -> instructions, toolDefinitions, toolExecutor, executor, bearerToken);
  }

  /**
   * Starts an ephemeral {@code 127.0.0.1} HTTP server bound to {@value #MCP_PATH}, evaluating
   * {@code instructionsSupplier} on every {@code initialize} handshake and optionally requiring
   * a per-session {@code Authorization: Bearer <token>} header on every request.
   *
   * @param serverName           name advertised in {@code initialize.serverInfo}
   * @param serverVersion        version advertised in {@code initialize.serverInfo}
   * @param instructionsSupplier supplier providing system instructions on {@code initialize}
   * @param toolDefinitions      JSON tool descriptors returned by {@code tools/list}
   * @param toolExecutor         executor invoked for {@code tools/call}
   * @param executor             executor service used by the underlying {@link HttpServer}
   * @param bearerToken          optional per-session bearer token; {@code null} or blank disables auth
   * @throws IOException if binding or starting the loopback HTTP socket fails
   */
  McpJsonRpcServer(
      @NotNull String serverName,
      @NotNull String serverVersion,
      @NotNull Supplier<String> instructionsSupplier,
      @NotNull List<JsonObject> toolDefinitions,
      @NotNull ToolExecutor toolExecutor,
      @NotNull ExecutorService executor,
      @Nullable String bearerToken
  ) throws IOException {
    this.serverName = serverName;
    this.serverVersion = serverVersion;
    this.instructionsSupplier = instructionsSupplier;
    this.cachedToolsListResult = buildToolsListResult(List.copyOf(toolDefinitions));
    this.toolExecutor = toolExecutor;
    this.bearerTokenBytes = (bearerToken != null && !bearerToken.isBlank())
        ? bearerToken.getBytes(StandardCharsets.UTF_8)
        : null;
    this.httpServer = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
    try {
      this.httpServer.setExecutor(executor);
      this.httpServer.createContext(MCP_PATH, this::handleExchange);
      this.httpServer.start();
    } catch (Throwable t) {
      this.httpServer.stop(0);
      throw t;
    }
  }

  /**
   * Returns the ephemeral loopback TCP port bound by this server.
   *
   * @return local port number
   */
  int getPort() {
    return httpServer.getAddress().getPort();
  }

  /**
   * Returns the full Streamable HTTP endpoint URL for this server.
   *
   * @return URL of the form {@code http://127.0.0.1:<port>/mcp}
   */
  @NotNull String getStreamUrl() {
    return "http://127.0.0.1:" + getPort() + MCP_PATH;
  }

  private void handleExchange(HttpExchange exchange) {
    try (exchange) {
      try {
        if (!MCP_PATH.equals(exchange.getRequestURI().getPath())) {
          sendEmpty(exchange, 404);
          return;
        }

        List<String> hostHeaders = exchange.getRequestHeaders().get("Host");
        if (hostHeaders == null || hostHeaders.size() != 1 || !isLoopbackHostHeader(hostHeaders.getFirst(), getPort())) {
          sendEmpty(exchange, 403);
          return;
        }

        List<String> originHeaders = exchange.getRequestHeaders().get("Origin");
        if (originHeaders != null && (originHeaders.size() > 1 || (!originHeaders.isEmpty() && !isLoopbackOrigin(originHeaders.getFirst())))) {
          sendEmpty(exchange, 403);
          return;
        }

        List<String> authHeaders = exchange.getRequestHeaders().get("Authorization");
        String authHeader = authHeaders != null && authHeaders.size() == 1 ? authHeaders.getFirst() : null;
        if (bearerTokenBytes != null && (authHeaders == null || authHeaders.size() != 1 || !isAuthorized(authHeader))) {
          exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
          sendEmpty(exchange, 401);
          return;
        }

        String method = exchange.getRequestMethod();
        if ("DELETE".equalsIgnoreCase(method)) {
          sendEmpty(exchange, 204);
          return;
        }
        if (!"POST".equalsIgnoreCase(method)) {
          exchange.getResponseHeaders().set("Allow", "POST, DELETE");
          sendEmpty(exchange, 405);
          return;
        }

        List<String> contentLengthHeaders = exchange.getRequestHeaders().get("Content-Length");
        if (contentLengthHeaders != null && !contentLengthHeaders.isEmpty()) {
          if (contentLengthHeaders.size() > 1) {
            sendJson(exchange, 400, errorResponse(JsonNull.INSTANCE, -32600, "Invalid Request: duplicate Content-Length").toString());
            return;
          }
          String contentLengthHeader = contentLengthHeaders.getFirst().trim();
          if (!isAsciiDigits(contentLengthHeader)) {
            sendJson(exchange, 400, errorResponse(JsonNull.INSTANCE, -32600, "Invalid Request: invalid Content-Length").toString());
            return;
          }
          try {
            long declaredLength = Long.parseLong(contentLengthHeader);
            if (declaredLength > MAX_REQUEST_BODY_BYTES) {
              exchange.getResponseHeaders().set("Connection", "close");
              sendJson(exchange, 413, errorResponse(JsonNull.INSTANCE, -32600, "Payload too large").toString());
              return;
            }
          } catch (NumberFormatException ignored) {
            exchange.getResponseHeaders().set("Connection", "close");
            sendJson(exchange, 413, errorResponse(JsonNull.INSTANCE, -32600, "Payload too large").toString());
            return;
          }
        }

        byte[] rawBody;
        try (InputStream in = exchange.getRequestBody()) {
          rawBody = in.readNBytes(MAX_REQUEST_BODY_BYTES + 1);
        }
        if (rawBody.length > MAX_REQUEST_BODY_BYTES) {
          exchange.getResponseHeaders().set("Connection", "close");
          sendJson(exchange, 413, errorResponse(JsonNull.INSTANCE, -32600, "Payload too large").toString());
          return;
        }
        String body;
        try {
          body = decodeUtf8Strict(rawBody);
        } catch (CharacterCodingException e) {
          LOG.warn("Invalid UTF-8 in MCP request body: " + e.getMessage());
          sendJson(exchange, 400, errorResponse(JsonNull.INSTANCE, -32700, "Parse error").toString());
          return;
        }

        RpcOutcome outcome = processPayload(body);
        if (outcome.payload() == null) {
          sendEmpty(exchange, outcome.httpStatus());
        } else {
          sendJson(exchange, outcome.httpStatus(), outcome.payload().toString());
        }
      } catch (Exception | LinkageError | AssertionError | StackOverflowError e) {
        LOG.warn("Error handling MCP HTTP request", e);
        if (exchange.getResponseCode() == -1) {
          try {
            sendJson(exchange, 500, errorResponse(JsonNull.INSTANCE, -32603, "Internal error").toString());
          } catch (IOException ignored) {
          }
        }
      }
    }
  }

  /**
   * Validates that an HTTP {@code Host} header names a loopback host ({@code localhost}, canonical
   * {@code 127.0.0.0/8}, or IPv6 loopback literals) without userinfo, path, query, or fragment.
   *
   * @param hostHeader raw {@code Host} header value
   * @return {@code true} if safe loopback host
   */
  static boolean isLoopbackHostHeader(@NotNull String hostHeader) {
    return isLoopbackHostHeader(hostHeader, null);
  }

  /**
   * Validates that an HTTP {@code Host} header names a loopback host ({@code localhost},
   * {@code localhost.}, canonical {@code 127.0.0.0/8}, or IPv6 loopback literals) without
   * userinfo, path, query, or fragment, and matches {@code expectedPort} when a port is present.
   *
   * @param hostHeader   raw {@code Host} header value
   * @param expectedPort expected local port when specified, or {@code null} to skip port check
   * @return {@code true} if safe loopback host
   */
  static boolean isLoopbackHostHeader(@NotNull String hostHeader, @Nullable Integer expectedPort) {
    String trimmed = hostHeader.trim();
    if (trimmed.isEmpty() || trimmed.endsWith(":")) {
      return false;
    }
    try {
      URI uri = URI.create("http://" + trimmed);
      int port = uri.getPort();
      if (expectedPort != null && port != -1 && port != expectedPort) {
        return false;
      }
      return uri.getRawUserInfo() == null
          && uri.getRawPath().isEmpty()
          && uri.getRawQuery() == null
          && uri.getRawFragment() == null
          && isLoopbackHost(uri.getHost());
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  private static boolean isLoopbackOrigin(@NotNull String origin) {
    try {
      URI uri = URI.create(origin.trim());
      String scheme = uri.getScheme();
      String rawPath = uri.getRawPath();
      return ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
          && uri.getRawUserInfo() == null
          && uri.getRawQuery() == null
          && uri.getRawFragment() == null
          && (rawPath == null || rawPath.isEmpty() || "/".equals(rawPath))
          && isLoopbackHost(uri.getHost());
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  private static boolean isLoopbackHost(@Nullable String host) {
    if (host == null) {
      return false;
    }
    String normalized = host.toLowerCase(Locale.ROOT);
    if ("localhost".equals(normalized)
        || "localhost.".equals(normalized)
        || "::1".equals(normalized)
        || "[::1]".equals(normalized)
        || "0:0:0:0:0:0:0:1".equals(normalized)
        || "[0:0:0:0:0:0:0:1]".equals(normalized)) {
      return true;
    }
    String unwrapped = normalized.startsWith("[") && normalized.endsWith("]")
        ? normalized.substring(1, normalized.length() - 1)
        : normalized;
    if (unwrapped.startsWith("::ffff:") && unwrapped.indexOf('.') >= 0) {
      return isLoopbackIpv4Literal(unwrapped.substring("::ffff:".length()));
    }
    if (unwrapped.indexOf(':') >= 0) {
      try {
        return InetAddress.ofLiteral(unwrapped).isLoopbackAddress();
      } catch (IllegalArgumentException e) {
        return false;
      }
    }
    return isLoopbackIpv4Literal(unwrapped);
  }

  private static boolean isLoopbackIpv4Literal(@NotNull String host) {
    String[] parts = host.split("\\.", -1);
    if (parts.length != 4 || !"127".equals(parts[0])) {
      return false;
    }
    for (int i = 1; i < 4; i++) {
      String part = parts[i];
      if (part.isEmpty() || part.length() > 3 || (part.length() > 1 && part.charAt(0) == '0')) {
        return false;
      }
      int octet = 0;
      for (int j = 0; j < part.length(); j++) {
        char ch = part.charAt(j);
        if (ch < '0' || ch > '9') {
          return false;
        }
        octet = octet * 10 + (ch - '0');
      }
      if (octet > 255) {
        return false;
      }
    }
    return true;
  }

  private static void sendEmpty(HttpExchange exchange, int statusCode) throws IOException {
    exchange.sendResponseHeaders(statusCode, -1);
  }

  private static void sendJson(HttpExchange exchange, int statusCode, String json) throws IOException {
    byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
    Headers headers = exchange.getResponseHeaders();
    headers.set("Content-Type", "application/json; charset=utf-8");
    headers.set("Cache-Control", "no-store");
    exchange.sendResponseHeaders(statusCode, bytes.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(bytes);
    }
  }

  private @NotNull RpcOutcome processPayload(@NotNull String body) {
    if (body.isBlank()) {
      return RpcOutcome.badRequest(errorResponse(JsonNull.INSTANCE, -32600, "Invalid Request"));
    }

    JsonElement parsed;
    try (JsonReader reader = new JsonReader(new StringReader(body))) {
      reader.setStrictness(Strictness.STRICT);
      parsed = JsonParser.parseReader(reader);
      if (reader.peek() != JsonToken.END_DOCUMENT) {
        throw new JsonSyntaxException("Trailing tokens after JSON payload");
      }
    } catch (Exception | StackOverflowError e) {
      LOG.warn("Bad JSON from MCP client: " + e.getMessage());
      return RpcOutcome.badRequest(errorResponse(JsonNull.INSTANCE, -32700, "Parse error"));
    }

    if (parsed.isJsonObject()) {
      JsonObject response = handleRequest(parsed.getAsJsonObject());
      return response != null ? RpcOutcome.ok(response) : RpcOutcome.accepted();
    }

    if (parsed.isJsonArray()) {
      JsonArray requests = parsed.getAsJsonArray();
      if (requests.isEmpty()) {
        return RpcOutcome.badRequest(errorResponse(JsonNull.INSTANCE, -32600, "Invalid Request"));
      }
      JsonArray responses = new JsonArray();
      for (JsonElement elem : requests) {
        if (elem.isJsonObject()) {
          JsonObject response = handleRequest(elem.getAsJsonObject());
          if (response != null) {
            responses.add(response);
          }
        } else {
          responses.add(errorResponse(JsonNull.INSTANCE, -32600, "Invalid Request"));
        }
      }
      return responses.isEmpty() ? RpcOutcome.accepted() : RpcOutcome.ok(responses);
    }

    LOG.warn("Unexpected JSON-RPC payload type: " + (parsed != null ? parsed.getClass().getSimpleName() : "null"));
    return RpcOutcome.badRequest(errorResponse(JsonNull.INSTANCE, -32600, "Invalid Request"));
  }

  private @Nullable JsonObject handleRequest(JsonObject req) {
    JsonElement id = req.get("id");
    if (id != null && !id.isJsonNull() && !isValidRpcId(id)) {
      return errorResponse(JsonNull.INSTANCE, -32600, "Invalid Request: invalid id");
    }
    String method = null;
    boolean isNotification = false;

    try {
      String jsonrpc = JsonUtils.optString(req, "jsonrpc");
      if (!"2.0".equals(jsonrpc)) {
        return errorResponse(id != null ? id : JsonNull.INSTANCE, -32600, "Invalid Request: jsonrpc must be '2.0'");
      }
      method = JsonUtils.optString(req, "method");
      if (method == null || method.isBlank()) {
        return errorResponse(id != null ? id : JsonNull.INSTANCE, -32600, "Missing or invalid method");
      }

      // Per JSON-RPC 2.0, only requests omitting "id" (after valid jsonrpc/method) are notifications; "id": null requires a response.
      isNotification = (id == null);

      JsonElement rawParams = req.get("params");
      if (rawParams != null && !rawParams.isJsonNull() && !rawParams.isJsonObject()) {
        return isNotification ? null : errorResponse(id, -32602, "Invalid params: expected object");
      }
      JsonObject params = rawParams != null && rawParams.isJsonObject()
          ? rawParams.getAsJsonObject()
          : new JsonObject();

      if (method.startsWith("notifications/")) {
        return isNotification ? null : errorResponse(id, -32600, "Invalid Request: notification must not include id");
      }

      if ("tools/call".equals(method)) {
        String name = JsonUtils.optString(params, "name");
        if (name == null || name.isBlank()) {
          return isNotification ? null : errorResponse(id, -32602, "Invalid params: missing tool name");
        }
        JsonElement rawArgs = params.get("arguments");
        if (rawArgs != null && !rawArgs.isJsonNull() && !rawArgs.isJsonObject()) {
          return isNotification ? null : errorResponse(id, -32602, "Invalid params: expected arguments object");
        }
        JsonObject args = rawArgs != null && rawArgs.isJsonObject()
            ? rawArgs.getAsJsonObject()
            : new JsonObject();
        ToolResult toolResult = toolExecutor.execute(name, args);
        return isNotification ? null : resultResponse(id, toMcpToolResponse(toolResult));
      }

      JsonElement result = switch (method) {
        case "initialize" -> buildInitializeResult(JsonUtils.optString(params, "protocolVersion"));
        case "ping" -> new JsonObject();
        case "tools/list" -> cachedToolsListResult;
        case "prompts/list" -> emptyListResult("prompts");
        case "resources/list" -> emptyListResult("resources");
        case "resources/templates/list" -> emptyListResult("resourceTemplates");
        default -> null;
      };

      if (result == null) {
        return isNotification ? null : errorResponse(id, -32601, "Method not found: " + method);
      }
      return isNotification ? null : resultResponse(id, result);
    } catch (Exception | LinkageError | AssertionError | StackOverflowError e) {
      LOG.warn("MCP method " + method + " failed", e);
      if (isNotification) {
        return null;
      }
      String detail = e.getMessage() != null && !e.getMessage().isBlank()
          ? e.getMessage()
          : e.getClass().getSimpleName();
      return errorResponse(id, -32603, "Internal error: " + detail);
    }
  }

  private boolean isAuthorized(@Nullable String authorizationHeader) {
    if (bearerTokenBytes == null) {
      return true;
    }
    if (authorizationHeader == null || authorizationHeader.length() < 7
        || !authorizationHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
      return false;
    }
    String providedToken = authorizationHeader.substring(7);
    return MessageDigest.isEqual(
        providedToken.getBytes(StandardCharsets.UTF_8),
        bearerTokenBytes
    );
  }

  private static @NotNull String decodeUtf8Strict(byte[] bytes) throws CharacterCodingException {
    CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT);
    return decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString();
  }

  private static boolean isValidRpcId(JsonElement id) {
    if (!id.isJsonPrimitive()) {
      return false;
    }
    JsonPrimitive prim = id.getAsJsonPrimitive();
    if (prim.isString()) {
      return true;
    }
    if (!prim.isNumber()) {
      return false;
    }
    try {
      java.math.BigDecimal bd = prim.getAsBigDecimal();
      if (bd.signum() == 0 || bd.scale() <= 0) {
        return true;
      }
      // Reject extreme positive scales before stripTrailingZeros() allocates or scans large values.
      if (bd.scale() > 1000) {
        return false;
      }
      return bd.stripTrailingZeros().scale() <= 0;
    } catch (NumberFormatException | ArithmeticException e) {
      return false;
    }
  }

  private JsonObject buildInitializeResult(@Nullable String requestedVersion) {
    String negotiated = (requestedVersion != null && SUPPORTED_PROTOCOL_VERSIONS.contains(requestedVersion))
        ? requestedVersion
        : LATEST_PROTOCOL_VERSION;

    JsonObject res = new JsonObject();
    res.addProperty("protocolVersion", negotiated);

    JsonObject serverInfo = new JsonObject();
    serverInfo.addProperty("name", serverName);
    serverInfo.addProperty("version", serverVersion);
    res.add("serverInfo", serverInfo);

    JsonObject capabilities = new JsonObject();
    JsonObject toolsCap = new JsonObject();
    toolsCap.addProperty("listChanged", false);
    capabilities.add("tools", toolsCap);
    res.add("capabilities", capabilities);

    res.addProperty("instructions", Objects.requireNonNullElse(instructionsSupplier.get(), ""));
    return res;
  }

  private static JsonObject buildToolsListResult(@NotNull List<JsonObject> toolDefinitions) {
    JsonObject res = new JsonObject();
    JsonArray tools = new JsonArray();
    for (JsonObject tool : toolDefinitions) {
      tools.add(tool);
    }
    res.add("tools", tools);
    return res;
  }

  private static JsonObject emptyListResult(String key) {
    JsonObject res = new JsonObject();
    res.add(key, new JsonArray());
    return res;
  }

  private static JsonObject toMcpToolResponse(ToolResult toolResult) {
    JsonObject result = new JsonObject();
    if (toolResult.isError()) {
      result.addProperty("isError", true);
    }
    JsonArray content = new JsonArray();
    JsonObject item = new JsonObject();
    item.addProperty("type", "text");
    item.addProperty("text", toolResult.text());
    content.add(item);
    result.add("content", content);
    return result;
  }

  private static JsonObject resultResponse(JsonElement id, JsonElement result) {
    return jsonRpcResponse(id, "result", result);
  }

  private static JsonObject errorResponse(JsonElement id, int code, String message) {
    JsonObject errorObj = new JsonObject();
    errorObj.addProperty("code", code);
    errorObj.addProperty("message", message);
    return jsonRpcResponse(id, "error", errorObj);
  }

  private static JsonObject jsonRpcResponse(JsonElement id, String field, JsonElement payload) {
    JsonObject response = new JsonObject();
    response.addProperty("jsonrpc", "2.0");
    response.add("id", id);
    response.add(field, payload);
    return response;
  }

  private static boolean isAsciiDigits(@NotNull String value) {
    if (value.isEmpty()) {
      return false;
    }
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c < '0' || c > '9') {
        return false;
      }
    }
    return true;
  }

  /**
   * Stops the loopback HTTP server immediately without waiting for active exchanges.
   */
  @Override
  public void close() {
    httpServer.stop(0);
  }
}
