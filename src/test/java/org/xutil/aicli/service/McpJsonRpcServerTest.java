package org.xutil.aicli.service;

import com.google.gson.*;
import org.junit.jupiter.api.*;
import org.xutil.aicli.service.McpJsonRpcServer.*;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for {@link McpJsonRpcServer} over loopback HTTP.
 */
class McpJsonRpcServerTest {

  private ExecutorService executor;
  private HttpClient httpClient;

  /**
   * Starts a fresh JSON-RPC server instance before each test.
   */
  @BeforeEach
  void setUp() {
    executor = Executors.newVirtualThreadPerTaskExecutor();
    httpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build();
  }

  /**
   * Stops the JSON-RPC server instance after each test.
   */
  @AfterEach
  void tearDown() {
    executor.shutdownNow();
  }

  /**
   * Verifies optional per-session bearer token authentication rejects missing or invalid tokens with 401.
   *
   * @throws Exception if HTTP requests fail
   */
  @Test
  void bearerTokenAuthEnforcesAuthorizationHeader() throws Exception {
    JsonObject toolDef = new JsonObject();
    toolDef.addProperty("name", "echo");
    try (McpJsonRpcServer server = new McpJsonRpcServer(
        "TestServer", "1.2.3", "Use wisely", List.of(toolDef), (n, a) -> ToolResult.ok("ok"), executor, "secret-token-123"
    )) {
      URI uri = URI.create(server.getStreamUrl());
      String pingBody = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}";

      HttpResponse<String> missingAuth = httpClient.send(
          HttpRequest.newBuilder(uri).POST(HttpRequest.BodyPublishers.ofString(pingBody)).build(),
          HttpResponse.BodyHandlers.ofString()
      );
      assertEquals(401, missingAuth.statusCode());
      assertEquals("Bearer", missingAuth.headers().firstValue("WWW-Authenticate").orElse(""));

      HttpResponse<String> wrongAuth = httpClient.send(
          HttpRequest.newBuilder(uri)
              .header("Authorization", "Bearer wrong-token")
              .POST(HttpRequest.BodyPublishers.ofString(pingBody))
              .build(),
          HttpResponse.BodyHandlers.ofString()
      );
      assertEquals(401, wrongAuth.statusCode());

      HttpResponse<String> validAuth = httpClient.send(
          HttpRequest.newBuilder(uri)
              .header("Authorization", "Bearer secret-token-123")
              .POST(HttpRequest.BodyPublishers.ofString(pingBody))
              .build(),
          HttpResponse.BodyHandlers.ofString()
      );
      assertEquals(200, validAuth.statusCode());

      HttpResponse<String> lowerCaseSchemeAuth = httpClient.send(
          HttpRequest.newBuilder(uri)
              .header("Authorization", "bearer secret-token-123")
              .POST(HttpRequest.BodyPublishers.ofString(pingBody))
              .build(),
          HttpResponse.BodyHandlers.ofString()
      );
      assertEquals(200, lowerCaseSchemeAuth.statusCode());
    }
  }

  /**
   * Verifies HTTP method checks, loopback Origin enforcement, and response headers.
   *
   * @throws Exception if HTTP requests fail
   */
  @Test
  void httpMethodAndOriginEnforcement() throws Exception {
    try (McpJsonRpcServer server = createServer((name, args) -> ToolResult.ok("ok"))) {
      assertTrue(server.getPort() > 0);
      assertEquals("http://127.0.0.1:" + server.getPort() + "/mcp", server.getStreamUrl());

      URI uri = URI.create(server.getStreamUrl());

      HttpResponse<String> getResp = httpClient.send(
          HttpRequest.newBuilder(uri).GET().build(),
          HttpResponse.BodyHandlers.ofString()
      );
      assertEquals(405, getResp.statusCode());
      assertEquals("POST, DELETE", getResp.headers().firstValue("Allow").orElse(""));

      HttpResponse<String> deleteResp = httpClient.send(
          HttpRequest.newBuilder(uri).DELETE().build(),
          HttpResponse.BodyHandlers.ofString()
      );
      assertEquals(204, deleteResp.statusCode());

      HttpResponse<String> evilOrigin = httpClient.send(
          HttpRequest.newBuilder(uri)
              .header("Origin", "https://evil.example.com")
              .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
              .build(),
          HttpResponse.BodyHandlers.ofString()
      );
      assertEquals(403, evilOrigin.statusCode());

      HttpResponse<String> fileOrigin = httpClient.send(
          HttpRequest.newBuilder(uri)
              .header("Origin", "file://127.0.0.1")
              .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
              .build(),
          HttpResponse.BodyHandlers.ofString()
      );
      assertEquals(403, fileOrigin.statusCode());

      HttpResponse<String> pathOrigin = httpClient.send(
          HttpRequest.newBuilder(uri)
              .header("Origin", "http://127.0.0.1:8080/sub?q=1")
              .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
              .build(),
          HttpResponse.BodyHandlers.ofString()
      );
      assertEquals(403, pathOrigin.statusCode());

      HttpResponse<String> subPath = httpClient.send(
          HttpRequest.newBuilder(URI.create(server.getStreamUrl() + "/extra"))
              .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
              .build(),
          HttpResponse.BodyHandlers.ofString()
      );
      assertEquals(404, subPath.statusCode());

      HttpResponse<String> duplicateOrigin = httpClient.send(
          HttpRequest.newBuilder(uri)
              .header("Origin", "http://127.0.0.1:8080")
              .header("Origin", "https://evil.example.com")
              .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
              .build(),
          HttpResponse.BodyHandlers.ofString()
      );
      assertEquals(403, duplicateOrigin.statusCode());

      for (String allowedOrigin : List.of("http://localhost:3000", "http://127.0.0.1:8080", "http://[::1]:8080")) {
        HttpResponse<String> okOrigin = httpClient.send(
            HttpRequest.newBuilder(uri)
                .header("Origin", allowedOrigin)
                .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, okOrigin.statusCode(), "Expected loopback origin to be accepted: " + allowedOrigin);
      }

      assertTrue(McpJsonRpcServer.isLoopbackHostHeader("127.0.0.1:" + server.getPort(), server.getPort()));
      assertFalse(McpJsonRpcServer.isLoopbackHostHeader("127.0.0.1:" + (server.getPort() + 1), server.getPort()));
      assertTrue(McpJsonRpcServer.isLoopbackHostHeader("127.0.0.1:" + server.getPort()));
      assertTrue(McpJsonRpcServer.isLoopbackHostHeader("127.0.1.1:" + server.getPort()));
      assertTrue(McpJsonRpcServer.isLoopbackHostHeader("localhost"));
      assertTrue(McpJsonRpcServer.isLoopbackHostHeader("localhost."));
      assertTrue(McpJsonRpcServer.isLoopbackHostHeader("[::1]:8080"));
      assertTrue(McpJsonRpcServer.isLoopbackHostHeader("[0:0:0:0:0:0:0:1]:8080"));
      assertTrue(McpJsonRpcServer.isLoopbackHostHeader("[0:0:0:0:0:0:0:0001]:8080"));
      assertTrue(McpJsonRpcServer.isLoopbackHostHeader("[::ffff:7f00:1]:8080"));
      assertTrue(McpJsonRpcServer.isLoopbackHostHeader("[::ffff:127.0.0.1]:8080"));
      assertFalse(McpJsonRpcServer.isLoopbackHostHeader("127.00.0.1"));
      assertFalse(McpJsonRpcServer.isLoopbackHostHeader("127.0.0.256"));
      assertFalse(McpJsonRpcServer.isLoopbackHostHeader("127.0.0.1.evil.com"));
      assertFalse(McpJsonRpcServer.isLoopbackHostHeader("localhost:"));
      assertFalse(McpJsonRpcServer.isLoopbackHostHeader("evil.example.com:" + server.getPort()));
      assertFalse(McpJsonRpcServer.isLoopbackHostHeader("evil.example.com@127.0.0.1:" + server.getPort()));
      assertFalse(McpJsonRpcServer.isLoopbackHostHeader(" "));

      // Reject non-loopback Host headers with 403.
      try (Socket socket = new Socket("127.0.0.1", server.getPort())) {
        socket.setSoTimeout(3000);
        OutputStream out = socket.getOutputStream();
        out.write(("POST /mcp HTTP/1.1\r\nHost: evil.example.com\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}")
            .getBytes(StandardCharsets.US_ASCII));
        out.flush();
        String statusLine = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII))
            .readLine();
        assertNotNull(statusLine);
        assertTrue(statusLine.contains("403"), "Expected 403 for evil Host header, got: " + statusLine);
      }

      // Reject oversized payloads with 413.
      String oversized = "x".repeat(McpJsonRpcServer.MAX_REQUEST_BODY_BYTES + 1);
      HttpResponse<String> tooLarge = post(server, oversized);
      assertEquals(413, tooLarge.statusCode());
    }
  }

  /**
   * Verifies that {@code initialize} evaluates the supplied instructions dynamically per handshake.
   *
   * @throws Exception if HTTP requests fail
   */
  @Test
  void initializeReadsDynamicInstructionsSupplierPerSession() throws Exception {
    AtomicReference<String> instructionsRef = new AtomicReference<>("Initial instructions");
    JsonObject toolDef = new JsonObject();
    toolDef.addProperty("name", "echo");

    try (McpJsonRpcServer server = new McpJsonRpcServer(
        "TestServer",
        "1.2.3",
        instructionsRef::get,
        List.of(toolDef),
        (n, a) -> ToolResult.ok("ok"),
        executor,
        null
    )) {
      String initReq = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\"}}";

      JsonObject first = JsonParser.parseString(post(server, initReq).body())
          .getAsJsonObject().getAsJsonObject("result");
      assertEquals("Initial instructions", first.get("instructions").getAsString());

      instructionsRef.set("Updated instructions (Respond in French)");
      JsonObject second = JsonParser.parseString(post(server, initReq).body())
          .getAsJsonObject().getAsJsonObject("result");
      assertEquals("Updated instructions (Respond in French)", second.get("instructions").getAsString());
    }
  }

  /**
   * Verifies JSON-RPC parse errors, invalid requests, batch payloads, and unknown methods.
   *
   * @throws Exception if HTTP requests fail
   */
  @Test
  void invalidPayloadsAndBatchRequests() throws Exception {
    try (McpJsonRpcServer server = createServer((name, args) -> ToolResult.ok("pong"))) {
      assertEquals(400, post(server, "   ").statusCode());

      HttpResponse<String> parseError = post(server, "{broken");
      assertEquals(400, parseError.statusCode());
      assertEquals(-32700, JsonParser.parseString(parseError.body()).getAsJsonObject()
          .getAsJsonObject("error").get("code").getAsInt());

      HttpResponse<String> scalarPayload = post(server, "42");
      assertEquals(400, scalarPayload.statusCode());
      assertEquals(-32600, JsonParser.parseString(scalarPayload.body()).getAsJsonObject()
          .getAsJsonObject("error").get("code").getAsInt());

      assertEquals(400, post(server, "[]").statusCode());

      JsonObject invalidId = JsonParser.parseString(post(server, """
          {"jsonrpc":"2.0","id":{"bad":1},"method":"ping"}
          """).body()).getAsJsonObject();
      assertEquals(-32600, invalidId.getAsJsonObject("error").get("code").getAsInt());

      JsonObject missingVersion = JsonParser.parseString(post(server, """
          {"id":1,"method":"ping"}
          """).body()).getAsJsonObject();
      assertEquals(-32600, missingVersion.getAsJsonObject("error").get("code").getAsInt());

      JsonObject wrongVersion = JsonParser.parseString(post(server, """
          {"jsonrpc":"1.0","id":1,"method":"ping"}
          """).body()).getAsJsonObject();
      assertEquals(-32600, wrongVersion.getAsJsonObject("error").get("code").getAsInt());

      JsonObject invalidParams = JsonParser.parseString(post(server, """
          {"jsonrpc":"2.0","id":1,"method":"ping","params":[1,2]}
          """).body()).getAsJsonObject();
      assertEquals(-32602, invalidParams.getAsJsonObject("error").get("code").getAsInt());

      JsonObject unknownMethod = JsonParser.parseString(post(server, """
          {"jsonrpc":"2.0","id":1,"method":"does/not/exist"}
          """).body()).getAsJsonObject();
      assertEquals(-32601, unknownMethod.getAsJsonObject("error").get("code").getAsInt());

      HttpResponse<String> notifBatch = post(server, """
          [{"jsonrpc":"2.0","method":"notifications/initialized"}]
          """);
      assertEquals(202, notifBatch.statusCode());

      HttpResponse<String> mixedBatch = post(server, """
          [
            {"jsonrpc":"2.0","id":1,"method":"ping"},
            {"jsonrpc":"2.0","method":"notifications/progress"},
            99
          ]
          """);
      assertEquals(200, mixedBatch.statusCode());
      JsonArray batchArray = JsonParser.parseString(mixedBatch.body()).getAsJsonArray();
      assertEquals(2, batchArray.size());
      assertEquals(1, batchArray.get(0).getAsJsonObject().get("id").getAsInt());
      assertEquals(-32600, batchArray.get(1).getAsJsonObject().getAsJsonObject("error").get("code").getAsInt());

      // Malformed JSON-RPC objects omitting "id" must return -32600, never 202 Accepted.
      for (String invalidObj : List.of("{}", "{\"foo\":\"bar\"}", "{\"jsonrpc\":\"1.0\",\"method\":\"ping\"}", "{\"jsonrpc\":\"2.0\"}")) {
        HttpResponse<String> resp = post(server, invalidObj);
        assertEquals(200, resp.statusCode(), "Expected error JSON for " + invalidObj);
        assertEquals(-32600, JsonParser.parseString(resp.body()).getAsJsonObject()
            .getAsJsonObject("error").get("code").getAsInt());
      }
      HttpResponse<String> invalidBatch = post(server, "[{}]");
      assertEquals(200, invalidBatch.statusCode());
      assertEquals(-32600, JsonParser.parseString(invalidBatch.body()).getAsJsonArray()
          .get(0).getAsJsonObject().getAsJsonObject("error").get("code").getAsInt());

      // Fractional numeric IDs (including extreme negative exponents) must be rejected with -32600.
      JsonObject fractionalId = JsonParser.parseString(post(server, """
          {"jsonrpc":"2.0","id":1.5,"method":"ping"}
          """).body()).getAsJsonObject();
      assertEquals(-32600, fractionalId.getAsJsonObject("error").get("code").getAsInt());

      JsonObject extremeNegExpId = JsonParser.parseString(post(server, """
          {"jsonrpc":"2.0","id":1e-10000000,"method":"ping"}
          """).body()).getAsJsonObject();
      assertEquals(-32600, extremeNegExpId.getAsJsonObject("error").get("code").getAsInt());

      JsonObject integerFloatId = JsonParser.parseString(post(server, """
          {"jsonrpc":"2.0","id":1.0,"method":"ping"}
          """).body()).getAsJsonObject();
      assertTrue(integerFloatId.has("result"));

      // Deeply nested JSON triggering StackOverflowError in Gson must return 400 -32700, not 500.
      String deepJson = "[".repeat(12000) + "]".repeat(12000);
      HttpResponse<String> deepResp = post(server, deepJson);
      assertEquals(400, deepResp.statusCode());
      assertEquals(-32700, JsonParser.parseString(deepResp.body()).getAsJsonObject()
          .getAsJsonObject("error").get("code").getAsInt());

      // Invalid UTF-8 bytes must return 400 -32700.
      HttpRequest badUtf8 = HttpRequest.newBuilder(URI.create(server.getStreamUrl()))
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[]{(byte) 0xFF, (byte) 0xFE}))
          .build();
      HttpResponse<String> badUtf8Resp = httpClient.send(badUtf8, HttpResponse.BodyHandlers.ofString());
      assertEquals(400, badUtf8Resp.statusCode());
      assertEquals(-32700, JsonParser.parseString(badUtf8Resp.body()).getAsJsonObject()
          .getAsJsonObject("error").get("code").getAsInt());

      // Missing Host header on HTTP/1.0 must be rejected with 403 by the handler.
      try (Socket socket = new Socket("127.0.0.1", server.getPort())) {
        socket.setSoTimeout(3000);
        OutputStream out = socket.getOutputStream();
        out.write(("POST /mcp HTTP/1.0\r\nContent-Length: 2\r\n\r\n{}")
            .getBytes(StandardCharsets.US_ASCII));
        out.flush();
        String statusLine = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII))
            .readLine();
        assertNotNull(statusLine);
        assertTrue(statusLine.contains("403"), "Expected 403 for missing Host header, got: " + statusLine);
      }

      // Non-numeric Content-Length must be rejected with 400.
      try (Socket socket = new Socket("127.0.0.1", server.getPort())) {
        socket.setSoTimeout(3000);
        OutputStream out = socket.getOutputStream();
        out.write(("POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:" + server.getPort()
            + "\r\nContent-Length: abc\r\nConnection: close\r\n\r\n")
            .getBytes(StandardCharsets.US_ASCII));
        out.flush();
        String statusLine = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII))
            .readLine();
        assertNotNull(statusLine);
        assertTrue(statusLine.contains("400"), "Expected 400 for invalid Content-Length, got: " + statusLine);
      }
    }
  }

  /**
   * Verifies MCP lifecycle methods ({@code initialize}, {@code ping}, list methods) and notification handling.
   *
   * @throws Exception if HTTP requests fail
   */
  @Test
  void mcpHandshakeListMethodsAndNotifications() throws Exception {
    try (McpJsonRpcServer server = createServer((name, args) -> ToolResult.ok("unused"))) {
      HttpResponse<String> initLatest = post(server, """
          {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}
          """);
      assertEquals(200, initLatest.statusCode());
      JsonObject initResult = JsonParser.parseString(initLatest.body()).getAsJsonObject().getAsJsonObject("result");
      assertEquals("2025-06-18", initResult.get("protocolVersion").getAsString());
      assertEquals("TestServer", initResult.getAsJsonObject("serverInfo").get("name").getAsString());
      assertEquals("1.2.3", initResult.getAsJsonObject("serverInfo").get("version").getAsString());
      assertEquals("Use wisely", initResult.get("instructions").getAsString());
      assertFalse(initResult.getAsJsonObject("capabilities").getAsJsonObject("tools").get("listChanged").getAsBoolean());

      HttpResponse<String> initUnknownVer = post(server, """
          {"jsonrpc":"2.0","id":"abc","method":"initialize","params":{"protocolVersion":"1999-01-01"}}
          """);
      assertEquals("2025-06-18", JsonParser.parseString(initUnknownVer.body())
          .getAsJsonObject().getAsJsonObject("result").get("protocolVersion").getAsString());

      HttpResponse<String> toolsList = post(server, """
          {"jsonrpc":"2.0","id":2,"method":"tools/list"}
          """);
      assertEquals(1, JsonParser.parseString(toolsList.body())
          .getAsJsonObject().getAsJsonObject("result").getAsJsonArray("tools").size());

      assertEquals(0, postResult(server, "prompts/list").getAsJsonArray("prompts").size());
      assertEquals(0, postResult(server, "resources/list").getAsJsonArray("resources").size());
      assertEquals(0, postResult(server, "resources/templates/list").getAsJsonArray("resourceTemplates").size());

      HttpResponse<String> initializedNotif = post(server, """
          {"jsonrpc":"2.0","method":"notifications/initialized"}
          """);
      assertEquals(202, initializedNotif.statusCode());
      assertTrue(initializedNotif.body().isEmpty());

      HttpResponse<String> notifWithId = post(server, """
          {"jsonrpc":"2.0","id":99,"method":"notifications/initialized"}
          """);
      assertEquals(200, notifWithId.statusCode());
      assertEquals(-32600, JsonParser.parseString(notifWithId.body())
          .getAsJsonObject().getAsJsonObject("error").get("code").getAsInt());

      HttpResponse<String> otherNotifWithId = post(server, """
          {"jsonrpc":"2.0","id":100,"method":"notifications/roots/list_changed"}
          """);
      assertEquals(200, otherNotifWithId.statusCode());
      assertEquals(-32600, JsonParser.parseString(otherNotifWithId.body())
          .getAsJsonObject().getAsJsonObject("error").get("code").getAsInt());

      HttpResponse<String> nullIdRequest = post(server, """
          {"jsonrpc":"2.0","id":null,"method":"ping"}
          """);
      assertEquals(200, nullIdRequest.statusCode());
      JsonObject nullIdJson = JsonParser.parseString(nullIdRequest.body()).getAsJsonObject();
      assertTrue(nullIdJson.has("id") && nullIdJson.get("id").isJsonNull());
      assertTrue(nullIdJson.has("result"));

      HttpResponse<String> omittedIdNotif = post(server, """
          {"jsonrpc":"2.0","method":"ping"}
          """);
      assertEquals(202, omittedIdNotif.statusCode());
      assertTrue(omittedIdNotif.body().isEmpty());
    }
  }

  /**
   * Verifies {@code tools/call} dispatch, {@code isError} responses, parameter validation, and exception handling.
   *
   * @throws Exception if HTTP requests fail
   */
  @Test
  void toolsCallDispatchAndErrorHandling() throws Exception {
    AtomicReference<String> capturedName = new AtomicReference<>();
    AtomicReference<JsonObject> capturedArgs = new AtomicReference<>();
    ToolExecutor dispatcher = (name, args) -> {
      capturedName.set(name);
      capturedArgs.set(args);
      return switch (name) {
        case "echo" -> ToolResult.ok("hello " + args.get("who").getAsString());
        case "soft_fail" -> ToolResult.error("bad input");
        case "crash" -> throw new IllegalStateException("boom");
        case "crash_null" -> throw new IllegalStateException();
        default -> ToolResult.error("unknown");
      };
    };

    try (McpJsonRpcServer server = createServer(dispatcher)) {
      JsonObject okResp = JsonParser.parseString(post(server, """
          {"jsonrpc":"2.0","id":10,"method":"tools/call","params":{"name":"echo","arguments":{"who":"world"}}}
          """).body()).getAsJsonObject();
      assertEquals("echo", capturedName.get());
      assertEquals("world", capturedArgs.get().get("who").getAsString());
      JsonObject okResult = okResp.getAsJsonObject("result");
      assertFalse(okResult.has("isError"));
      assertEquals("hello world", okResult.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString());

      JsonObject errResult = JsonParser.parseString(post(server, """
          {"jsonrpc":"2.0","id":11,"method":"tools/call","params":{"name":"soft_fail"}}
          """).body()).getAsJsonObject().getAsJsonObject("result");
      assertTrue(errResult.get("isError").getAsBoolean());
      assertEquals("bad input", errResult.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString());

      JsonObject crashResp = JsonParser.parseString(post(server, """
          {"jsonrpc":"2.0","id":12,"method":"tools/call","params":{"name":"crash"}}
          """).body()).getAsJsonObject();
      assertEquals(-32603, crashResp.getAsJsonObject("error").get("code").getAsInt());

      JsonObject crashNullResp = JsonParser.parseString(post(server, """
          {"jsonrpc":"2.0","id":15,"method":"tools/call","params":{"name":"crash_null"}}
          """).body()).getAsJsonObject();
      assertEquals(-32603, crashNullResp.getAsJsonObject("error").get("code").getAsInt());
      assertFalse(crashNullResp.getAsJsonObject("error").get("message").getAsString().contains("null"));

      JsonObject missingToolName = JsonParser.parseString(post(server, """
          {"jsonrpc":"2.0","id":13,"method":"tools/call","params":{"name":"  "}}
          """).body()).getAsJsonObject();
      assertEquals(-32602, missingToolName.getAsJsonObject("error").get("code").getAsInt());

      JsonObject nonObjectArgs = JsonParser.parseString(post(server, """
          {"jsonrpc":"2.0","id":14,"method":"tools/call","params":{"name":"echo","arguments":[1,2]}}
          """).body()).getAsJsonObject();
      assertEquals(-32602, nonObjectArgs.getAsJsonObject("error").get("code").getAsInt());
    }
  }

  /**
   * Verifies strict Content-Length validation, Connection: close on 413, and strict JSON parsing.
   *
   * @throws Exception if socket/HTTP calls fail
   */
  @Test
  void rejectsInvalidContentLengthAndNonStrictJson() throws Exception {
    try (McpJsonRpcServer server = createServer((name, args) -> ToolResult.ok("ok"))) {
      URI uri = URI.create(server.getStreamUrl());
      String hostHeader = uri.getHost() + ":" + uri.getPort();

      String dupCl = sendRawHttp(uri, "POST " + uri.getPath() + " HTTP/1.1\r\n"
          + "Host: " + hostHeader + "\r\n"
          + "Content-Length: 2\r\n"
          + "Content-Length: 2\r\n"
          + "Connection: close\r\n\r\n{}");
      assertTrue(dupCl.startsWith("HTTP/1.1 400 "), dupCl);

      String plusCl = sendRawHttp(uri, "POST " + uri.getPath() + " HTTP/1.1\r\n"
          + "Host: " + hostHeader + "\r\n"
          + "Content-Length: +2\r\n"
          + "Connection: close\r\n\r\n{}");
      assertTrue(plusCl.startsWith("HTTP/1.1 400 "), plusCl);

      String tooLarge = sendRawHttp(uri, "POST " + uri.getPath() + " HTTP/1.1\r\n"
          + "Host: " + hostHeader + "\r\n"
          + "Content-Length: " + (McpJsonRpcServer.MAX_REQUEST_BODY_BYTES + 1) + "\r\n\r\n");
      assertTrue(tooLarge.startsWith("HTTP/1.1 413 "), tooLarge);
      assertTrue(tooLarge.toLowerCase(Locale.ROOT).contains("connection: close"), tooLarge);

      HttpResponse<String> unquotedKey = post(server, "{jsonrpc:\"2.0\",id:1,method:\"ping\"}");
      assertEquals(400, unquotedKey.statusCode());
      assertEquals(-32700, JsonParser.parseString(unquotedKey.body()).getAsJsonObject()
          .getAsJsonObject("error").get("code").getAsInt());

      HttpResponse<String> trailing = post(server, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"} trailing");
      assertEquals(400, trailing.statusCode());
      assertEquals(-32700, JsonParser.parseString(trailing.body()).getAsJsonObject()
          .getAsJsonObject("error").get("code").getAsInt());
    }
  }

  private static String sendRawHttp(URI uri, String rawRequest) throws IOException {
    try (java.net.Socket socket = new java.net.Socket(uri.getHost(), uri.getPort())) {
      socket.setSoTimeout(3000);
      socket.getOutputStream().write(rawRequest.getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
      socket.shutdownOutput();
      return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private McpJsonRpcServer createServer(ToolExecutor toolExecutor) throws IOException {
    JsonObject toolDef = new JsonObject();
    toolDef.addProperty("name", "echo");
    return new McpJsonRpcServer("TestServer", "1.2.3", "Use wisely", List.of(toolDef), toolExecutor, executor);
  }

  private HttpResponse<String> post(McpJsonRpcServer server, String body) throws Exception {
    HttpRequest req = HttpRequest.newBuilder(URI.create(server.getStreamUrl()))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
        .build();
    return httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }

  private JsonObject postResult(McpJsonRpcServer server, String method) throws Exception {
    HttpResponse<String> resp = post(server, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\"}");
    assertEquals(200, resp.statusCode());
    return JsonParser.parseString(resp.body()).getAsJsonObject().getAsJsonObject("result");
  }
}
