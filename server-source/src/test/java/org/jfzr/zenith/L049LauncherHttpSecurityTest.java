// 【模块职责】以原生 Socket 回归验证 LauncherApi 的 7 项 HTTP 安全基线与 Slowloris 看门狗。
// 【上游入口与下游输出】独立 main 启动隔离 SQLite 与 LauncherApi，发送原始 HTTP 报文校验状态码、响应头与状态隔离。
// 【线程模型与不变量】所有测试在临时目录与随机回环端口运行，结束后清理文件、系统属性与后台看门狗线程。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 LauncherApi 边界校验后重跑本测试与 build.py，确保零回归。
package org.jfzr.zenith;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.launcher.ExperiencePolicy;
import org.jfzr.launcher.LauncherApi;

public final class L049LauncherHttpSecurityTest {
  private static final String SECRET =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
  private static int assertions;

  private L049LauncherHttpSecurityTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l049-launcher-http-sec-");
    Path dbPath = tempDir.resolve("launcher.db");
    Path keyPath = tempDir.resolve("launcher.key");
    Files.writeString(keyPath, SECRET + "\n", StandardCharsets.UTF_8);

    String prevKey = System.getProperty("jfzr.launcher.key");
    String prevPort = System.getProperty("jfzr.launcher.port");
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    System.setProperty("jfzr.launcher.key", keyPath.toString());
    System.setProperty("jfzr.launcher.port", "0");
    System.setProperty(
        "jfzr.resourceRoot", Path.of("resource-minimal").toAbsolutePath().toString());

    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      try (Connection conn = db.open();
          var st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS gameplay_setting("
                + "key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT)");
      }
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      try (GameContext ctx = ctor.newInstance(ServerConfig.load(), db);
          LauncherApi api = new LauncherApi(ctx)) {
        int port = api.port();
        String adminToken = api.adminToken();
        testLegitimateRequestsAndSecurityHeaders(port, db, adminToken);
        testHostWhitelist(port);
        testChunkedTransferEncodingRejected(port, db);
        testContentLengthAndHeaderLimits(port);
        testContentTypeEnforcement(port);
        testDuplicateFormKeyHppRejected(port, db);
        testGenericErrorMasking(port, adminToken);
        testUnauthSlowlorisPostDoesNotBlockStatus(port);
        testNonBodyEndpointsRejectDeclaredBodyWithoutBlocking(port);
        testSlowlorisBodyReadTimeoutWatchdog(port);
      }
    } finally {
      restoreProperty("jfzr.launcher.key", prevKey);
      restoreProperty("jfzr.launcher.port", prevPort);
      restoreProperty("jfzr.resourceRoot", prevRoot);
      deleteRecursive(tempDir);
    }

    System.out.println("L049_LAUNCHER_HTTP_SECURITY_TEST PASS assertions=" + assertions);
  }

  private static void testLegitimateRequestsAndSecurityHeaders(
      int port, Database db, String adminToken) throws Exception {
    for (String host :
        List.of("127.0.0.1:" + port, "localhost:" + port, "127.0.0.1", "[::1]:" + port)) {
      HttpResponse status =
          sendRaw(
              port,
              "GET /api/status HTTP/1.1\r\n"
                  + "Host: "
                  + host
                  + "\r\n"
                  + "X-JFZR-Control: "
                  + SECRET
                  + "\r\n"
                  + "Connection: close\r\n\r\n");
      check(status.status == 200, "GET /api/status accepted for host " + host);
      check(status.body.contains("\"status\":\"ready\""), "status body ready for host " + host);
      assertSecurityHeaders(status, "GET /api/status (" + host + ")");
    }

    String form = "multiplier=5";
    HttpResponse update =
        sendRaw(
            port,
            "POST /api/experience HTTP/1.1\r\n"
                + "Host: 127.0.0.1:"
                + port
                + "\r\n"
                + "X-JFZR-Control: "
                + SECRET
                + "\r\n"
                + LauncherApi.ADMIN_TOKEN_HEADER
                + ": "
                + adminToken
                + "\r\n"
                + "Content-Type: application/x-www-form-urlencoded; charset=UTF-8\r\n"
                + "Content-Length: "
                + form.length()
                + "\r\n"
                + "Connection: close\r\n\r\n"
                + form);
    check(update.status == 200, "valid POST /api/experience returns 200");
    check(update.body.contains("\"multiplier\":5"), "valid POST /api/experience returns 5");
    assertSecurityHeaders(update, "POST /api/experience");
    check(readMultiplier(db) == 5, "ExperiencePolicy persisted multiplier 5");

    testLegitimateAuthAndTicketHeaders(port);
  }

  private static void testLegitimateAuthAndTicketHeaders(int port) throws Exception {
    String creds = "account=sec_player&password=StrongPass123";
    HttpResponse register = sendFormPost(port, "/api/register", creds);
    check(register.status == 200, "valid POST /api/register returns 200, got " + register.status);
    assertSecurityHeaders(register, "POST /api/register");

    HttpResponse login = sendFormPost(port, "/api/login", creds);
    check(login.status == 200, "valid POST /api/login returns 200, got " + login.status);
    assertSecurityHeaders(login, "POST /api/login");
    String session = extractJsonString(login.body, "session");
    check(!session.isEmpty(), "POST /api/login returns non-empty session");

    HttpResponse ticket = sendFormPost(port, "/api/ticket", "session=" + session);
    check(ticket.status == 200, "valid POST /api/ticket returns 200, got " + ticket.status);
    assertSecurityHeaders(ticket, "POST /api/ticket");
    check(!extractJsonString(ticket.body, "ticket").isEmpty(), "POST /api/ticket returns ticket");
  }

  private static HttpResponse sendFormPost(int port, String path, String body) throws Exception {
    return sendRaw(
        port,
        "POST "
            + path
            + " HTTP/1.1\r\n"
            + "Host: 127.0.0.1:"
            + port
            + "\r\n"
            + "X-JFZR-Control: "
            + SECRET
            + "\r\n"
            + "Content-Type: application/x-www-form-urlencoded\r\n"
            + "Content-Length: "
            + body.length()
            + "\r\n"
            + "Connection: close\r\n\r\n"
            + body);
  }

  private static String extractJsonString(String json, String key) {
    String needle = "\"" + key + "\":\"";
    int start = json.indexOf(needle);
    if (start < 0) {
      return "";
    }
    int valueStart = start + needle.length();
    int end = json.indexOf('"', valueStart);
    return end > valueStart ? json.substring(valueStart, end) : "";
  }

  private static void testHostWhitelist(int port) throws Exception {
    HttpResponse forged =
        sendRaw(
            port,
            "GET /api/status HTTP/1.1\r\n"
                + "Host: evil.attacker.example\r\n"
                + "X-JFZR-Control: "
                + SECRET
                + "\r\n"
                + "Connection: close\r\n\r\n");
    check(forged.status == 403, "forged Host returns 403, got " + forged.status);
    assertSecurityHeaders(forged, "forged Host");

    HttpResponse wrongPort =
        sendRaw(
            port,
            "GET /api/status HTTP/1.1\r\n"
                + "Host: 127.0.0.1:65432\r\n"
                + "X-JFZR-Control: "
                + SECRET
                + "\r\n"
                + "Connection: close\r\n\r\n");
    check(wrongPort.status == 403, "wrong Host port returns 403, got " + wrongPort.status);
    assertSecurityHeaders(wrongPort, "wrong Host port");

    HttpResponse duplicateHost =
        sendRaw(
            port,
            "GET /api/status HTTP/1.1\r\n"
                + "Host: 127.0.0.1:"
                + port
                + "\r\n"
                + "Host: evil.attacker.example\r\n"
                + "X-JFZR-Control: "
                + SECRET
                + "\r\n"
                + "Connection: close\r\n\r\n");
    check(
        duplicateHost.status == 403 || duplicateHost.status == 400,
        "duplicate Host rejected with 403/400, got " + duplicateHost.status);
    if (duplicateHost.status == 403) {
      assertSecurityHeaders(duplicateHost, "duplicate Host");
    }

    HttpResponse missingHost =
        sendRaw(
            port,
            "GET /api/status HTTP/1.0\r\n"
                + "X-JFZR-Control: "
                + SECRET
                + "\r\n"
                + "Connection: close\r\n\r\n");
    check(missingHost.status == 403, "missing Host returns 403, got " + missingHost.status);
    assertSecurityHeaders(missingHost, "missing Host");
  }

  private static void testChunkedTransferEncodingRejected(int port, Database db) throws Exception {
    HttpResponse chunked =
        sendRaw(
            port,
            "POST /api/experience HTTP/1.1\r\n"
                + "Host: 127.0.0.1:"
                + port
                + "\r\n"
                + "X-JFZR-Control: "
                + SECRET
                + "\r\n"
                + "Content-Type: application/x-www-form-urlencoded\r\n"
                + "Transfer-Encoding: chunked\r\n"
                + "Connection: close\r\n\r\n"
                + "d\r\nmultiplier=18\r\n0\r\n\r\n");
    check(chunked.status == 400, "Transfer-Encoding: chunked returns 400, got " + chunked.status);
    assertSecurityHeaders(chunked, "chunked Transfer-Encoding");
    check(readMultiplier(db) == 5, "chunked request must not modify ExperiencePolicy");
  }

  private static void testContentLengthAndHeaderLimits(int port) throws Exception {
    HttpResponse negativeCl =
        sendRaw(
            port,
            "POST /api/experience HTTP/1.1\r\n"
                + "Host: 127.0.0.1:"
                + port
                + "\r\n"
                + "X-JFZR-Control: "
                + SECRET
                + "\r\n"
                + "Content-Type: application/x-www-form-urlencoded\r\n"
                + "Content-Length: -5\r\n"
                + "Connection: close\r\n\r\n");
    check(negativeCl.status == 400, "negative Content-Length returns 400, got " + negativeCl.status);

    HttpResponse nonNumericCl =
        sendRaw(
            port,
            "POST /api/experience HTTP/1.1\r\n"
                + "Host: 127.0.0.1:"
                + port
                + "\r\n"
                + "X-JFZR-Control: "
                + SECRET
                + "\r\n"
                + "Content-Type: application/x-www-form-urlencoded\r\n"
                + "Content-Length: abc\r\n"
                + "Connection: close\r\n\r\n");
    check(
        nonNumericCl.status == 400,
        "non-numeric Content-Length returns 400, got " + nonNumericCl.status);

    HttpResponse duplicateCl =
        sendRaw(
            port,
            "POST /api/experience HTTP/1.1\r\n"
                + "Host: 127.0.0.1:"
                + port
                + "\r\n"
                + "X-JFZR-Control: "
                + SECRET
                + "\r\n"
                + "Content-Type: application/x-www-form-urlencoded\r\n"
                + "Content-Length: 12\r\n"
                + "Content-Length: 12\r\n"
                + "Connection: close\r\n\r\n"
                + "multiplier=6");
    check(
        duplicateCl.status == 400,
        "duplicate Content-Length returns 400, got " + duplicateCl.status);

    String oversizedBody = "multiplier=" + "9".repeat(4100);
    HttpResponse oversized =
        sendRaw(
            port,
            "POST /api/experience HTTP/1.1\r\n"
                + "Host: 127.0.0.1:"
                + port
                + "\r\n"
                + "X-JFZR-Control: "
                + SECRET
                + "\r\n"
                + "Content-Type: application/x-www-form-urlencoded\r\n"
                + "Content-Length: "
                + oversizedBody.length()
                + "\r\n"
                + "Connection: close\r\n\r\n"
                + oversizedBody);
    check(oversized.status == 413, "oversized body (>4096) returns 413, got " + oversized.status);
    assertSecurityHeaders(oversized, "oversized body");

    StringBuilder tooManyHeaders = new StringBuilder();
    tooManyHeaders
        .append("GET /api/status HTTP/1.1\r\n")
        .append("Host: 127.0.0.1:")
        .append(port)
        .append("\r\n")
        .append("X-JFZR-Control: ")
        .append(SECRET)
        .append("\r\n");
    for (int i = 0; i < 35; i++) {
      tooManyHeaders.append("X-Pad-").append(i).append(": v\r\n");
    }
    tooManyHeaders.append("Connection: close\r\n\r\n");
    HttpResponse headerLimit = sendRaw(port, tooManyHeaders.toString());
    check(
        headerLimit.status == 400,
        "excessive header count returns 400, got " + headerLimit.status);
    assertSecurityHeaders(headerLimit, "excessive header count");
  }

  private static void testContentTypeEnforcement(int port) throws Exception {
    String json = "{\"multiplier\":7}";
    for (String endpoint : List.of("/api/experience", "/api/login", "/api/register")) {
      HttpResponse wrongType =
          sendRaw(
              port,
              "POST "
                  + endpoint
                  + " HTTP/1.1\r\n"
                  + "Host: 127.0.0.1:"
                  + port
                  + "\r\n"
                  + "X-JFZR-Control: "
                  + SECRET
                  + "\r\n"
                  + "Content-Type: application/json\r\n"
                  + "Content-Length: "
                  + json.length()
                  + "\r\n"
                  + "Connection: close\r\n\r\n"
                  + json);
      check(
          wrongType.status == 415,
          "non-form Content-Type on " + endpoint + " returns 415, got " + wrongType.status);
      assertSecurityHeaders(wrongType, "wrong Content-Type " + endpoint);
    }

    String form = "multiplier=7";
    HttpResponse missingType =
        sendRaw(
            port,
            "POST /api/experience HTTP/1.1\r\n"
                + "Host: 127.0.0.1:"
                + port
                + "\r\n"
                + "X-JFZR-Control: "
                + SECRET
                + "\r\n"
                + "Content-Length: "
                + form.length()
                + "\r\n"
                + "Connection: close\r\n\r\n"
                + form);
    check(
        missingType.status == 415,
        "missing Content-Type on /api/experience returns 415, got " + missingType.status);
    assertSecurityHeaders(missingType, "missing Content-Type");
  }

  private static void testDuplicateFormKeyHppRejected(int port, Database db) throws Exception {
    String hpp = "multiplier=3&multiplier=19";
    HttpResponse response =
        sendRaw(
            port,
            "POST /api/experience HTTP/1.1\r\n"
                + "Host: 127.0.0.1:"
                + port
                + "\r\n"
                + "X-JFZR-Control: "
                + SECRET
                + "\r\n"
                + "Content-Type: application/x-www-form-urlencoded\r\n"
                + "Content-Length: "
                + hpp.length()
                + "\r\n"
                + "Connection: close\r\n\r\n"
                + hpp);
    check(response.status == 400, "duplicate form key returns 400, got " + response.status);
    assertSecurityHeaders(response, "duplicate form key HPP");
    check(readMultiplier(db) == 5, "HPP request must not overwrite ExperiencePolicy");
  }

  private static void testGenericErrorMasking(int port, String adminToken) throws Exception {
    for (String payload : List.of("multiplier=abc", "multiplier=%ZZ")) {
      HttpResponse response =
          sendRaw(
              port,
              "POST /api/experience HTTP/1.1\r\n"
                  + "Host: 127.0.0.1:"
                  + port
                  + "\r\n"
                  + "X-JFZR-Control: "
                  + SECRET
                  + "\r\n"
                  + LauncherApi.ADMIN_TOKEN_HEADER
                  + ": "
                  + adminToken
                  + "\r\n"
                  + "Content-Type: application/x-www-form-urlencoded\r\n"
                  + "Content-Length: "
                  + payload.length()
                  + "\r\n"
                  + "Connection: close\r\n\r\n"
                  + payload);
      check(response.status == 400, "malformed payload " + payload + " returns 400");
      assertSecurityHeaders(response, "error masking " + payload);
      check(
          !response.body.contains("For input string"),
          "body must not leak NumberFormatException details: " + response.body);
      check(
          !response.body.contains("URLDecoder"),
          "body must not leak URLDecoder details: " + response.body);
      check(
          !response.body.contains("Exception"),
          "body must not leak Java exception names: " + response.body);
    }
  }

  private static void testUnauthSlowlorisPostDoesNotBlockStatus(int port) throws Exception {
    String unauthPost =
        "POST /api/login HTTP/1.1\r\n"
            + "Host: 127.0.0.1:"
            + port
            + "\r\n"
            + "Content-Type: application/x-www-form-urlencoded\r\n"
            + "Content-Length: 100\r\n"
            + "Connection: keep-alive\r\n\r\n";
    verifyConcurrentTrickleDoesNotBlockStatus(
        port, unauthPost, 403, "unauth POST /api/login with Content-Length: 100");
  }

  private static void testNonBodyEndpointsRejectDeclaredBodyWithoutBlocking(int port)
      throws Exception {
    String getStatusWithBody =
        "GET /api/status HTTP/1.1\r\n"
            + "Host: 127.0.0.1:"
            + port
            + "\r\n"
            + "X-JFZR-Control: "
            + SECRET
            + "\r\n"
            + "Content-Length: 100\r\n"
            + "Connection: keep-alive\r\n\r\n";
    verifyConcurrentTrickleDoesNotBlockStatus(
        port, getStatusWithBody, 400, "GET /api/status with Content-Length: 100");

    String shutdownWithBody =
        "POST /api/shutdown HTTP/1.1\r\n"
            + "Host: 127.0.0.1:"
            + port
            + "\r\n"
            + "X-JFZR-Control: "
            + SECRET
            + "\r\n"
            + "Content-Length: 100\r\n"
            + "Connection: keep-alive\r\n\r\n";
    verifyConcurrentTrickleDoesNotBlockStatus(
        port, shutdownWithBody, 400, "POST /api/shutdown with Content-Length: 100");

    for (String req :
        List.of(
            "DELETE /api/login HTTP/1.1\r\nHost: 127.0.0.1:"
                + port
                + "\r\nX-JFZR-Control: "
                + SECRET
                + "\r\nContent-Length: 100\r\nConnection: keep-alive\r\n\r\n",
            "POST /api/unknown HTTP/1.1\r\nHost: 127.0.0.1:"
                + port
                + "\r\nX-JFZR-Control: "
                + SECRET
                + "\r\nContent-Length: 100\r\nConnection: keep-alive\r\n\r\n")) {
      HttpResponse resp = sendTricklingRequest(port, req, null);
      check(resp.status == 400, "non-body endpoint with Content-Length: 100 returns 400");
      assertSecurityHeaders(resp, "non-body endpoint with Content-Length: 100");
    }
  }

  private static void verifyConcurrentTrickleDoesNotBlockStatus(
      int port, String rawHeaders, int expectedStatus, String label) throws Exception {
    ExecutorService attackers = Executors.newFixedThreadPool(4);
    CountDownLatch headersSent = new CountDownLatch(4);
    try {
      List<Future<HttpResponse>> futures = new ArrayList<>();
      long attackStartNs = System.nanoTime();
      for (int i = 0; i < 4; i++) {
        futures.add(attackers.submit(() -> sendTricklingRequest(port, rawHeaders, headersSent)));
      }
      check(
          headersSent.await(2L, TimeUnit.SECONDS),
          "all 4 slowloris clients sent headers for " + label);
      long probeStartNs = System.nanoTime();
      HttpResponse probe =
          sendRaw(
              port,
              "GET /api/status HTTP/1.1\r\n"
                  + "Host: 127.0.0.1:"
                  + port
                  + "\r\n"
                  + "X-JFZR-Control: "
                  + SECRET
                  + "\r\n"
                  + "Connection: close\r\n\r\n");
      long probeMs = (System.nanoTime() - probeStartNs) / 1_000_000L;
      check(probe.status == 200, "healthy GET /api/status returns 200 during " + label);
      check(
          probeMs < 1_000L,
          "GET /api/status responds in <1000ms during " + label + ", elapsedMs=" + probeMs);
      assertSecurityHeaders(probe, "concurrent GET /api/status during " + label);

      for (int i = 0; i < futures.size(); i++) {
        HttpResponse response = futures.get(i).get(2L, TimeUnit.SECONDS);
        check(
            response.status == expectedStatus,
            label + " client " + i + " returns " + expectedStatus + ", got " + response.status);
        assertSecurityHeaders(response, label + " client " + i);
      }
      long totalAttackMs = (System.nanoTime() - attackStartNs) / 1_000_000L;
      check(
          totalAttackMs < 1_000L,
          "all 4 slowloris clients closed without drain blocking for "
              + label
              + ", totalMs="
              + totalAttackMs);
    } finally {
      attackers.shutdownNow();
    }
  }

  private static HttpResponse sendTricklingRequest(
      int port, String rawHeaders, CountDownLatch headersSent) throws Exception {
    try (Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress("127.0.0.1", port), 2_000);
      socket.setSoTimeout(2_000);
      OutputStream out = socket.getOutputStream();
      out.write(rawHeaders.getBytes(StandardCharsets.ISO_8859_1));
      out.write('a');
      out.flush();
      if (headersSent != null) {
        headersSent.countDown();
      }

      ByteArrayOutputStream buffer = new ByteArrayOutputStream();
      InputStream in = socket.getInputStream();
      byte[] chunk = new byte[4096];
      int read;
      try {
        while ((read = in.read(chunk)) != -1) {
          buffer.write(chunk, 0, read);
        }
      } catch (IOException ignoredAfterBody) {
        if (buffer.size() == 0) {
          throw ignoredAfterBody;
        }
      }
      return parseResponse(buffer.toString(StandardCharsets.UTF_8));
    }
  }

  private static void testSlowlorisBodyReadTimeoutWatchdog(int port) throws Exception {
    ExecutorService clients = Executors.newFixedThreadPool(4);
    try {
      List<Callable<Long>> tasks = new ArrayList<>();
      for (int i = 0; i < 4; i++) {
        tasks.add(() -> runSlowBodyClient(port));
      }
      long batchStart = System.nanoTime();
      List<Future<Long>> results = clients.invokeAll(tasks);
      for (int i = 0; i < results.size(); i++) {
        long elapsedMs = results.get(i).get();
        check(
            elapsedMs >= 4_500L && elapsedMs <= 6_500L,
            "slow client " + i + " disconnected around 5s watchdog, elapsedMs=" + elapsedMs);
      }
      long totalMs = (System.nanoTime() - batchStart) / 1_000_000L;
      check(totalMs <= 7_000L, "all 4 slowloris connections cleared in parallel, totalMs=" + totalMs);

      HttpResponse probe =
          sendRaw(
              port,
              "GET /api/status HTTP/1.1\r\n"
                  + "Host: 127.0.0.1:"
                  + port
                  + "\r\n"
                  + "X-JFZR-Control: "
                  + SECRET
                  + "\r\n"
                  + "Connection: close\r\n\r\n");
      check(probe.status == 200, "healthy GET /api/status returns 200 after Slowloris cleanup");
      assertSecurityHeaders(probe, "post-Slowloris GET /api/status");
    } finally {
      clients.shutdownNow();
    }
  }

  private static long runSlowBodyClient(int port) throws Exception {
    long startNs = System.nanoTime();
    try (Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress("127.0.0.1", port), 2_000);
      socket.setSoTimeout(8_000);
      OutputStream out = socket.getOutputStream();
      String partial =
          "POST /api/experience HTTP/1.1\r\n"
              + "Host: 127.0.0.1:"
              + port
              + "\r\n"
              + "X-JFZR-Control: "
              + SECRET
              + "\r\n"
              + "Content-Type: application/x-www-form-urlencoded\r\n"
              + "Content-Length: 100\r\n"
              + "Connection: close\r\n\r\n"
              + "multiplier=";
      out.write(partial.getBytes(StandardCharsets.ISO_8859_1));
      out.flush();

      InputStream in = socket.getInputStream();
      try {
        while (in.read() != -1) {
          // Wait until server watchdog closes the connection.
        }
      } catch (IOException expectedDisconnect) {
        // Connection reset by server watchdog is expected.
      }
      return (System.nanoTime() - startNs) / 1_000_000L;
    }
  }

  private static int readMultiplier(Database db) throws Exception {
    try (Connection conn = db.open()) {
      return ExperiencePolicy.get(conn);
    }
  }

  private static void assertSecurityHeaders(HttpResponse response, String label) {
    check(
        "close".equalsIgnoreCase(response.headers.get("connection")),
        label + " has Connection: close, got " + response.headers.get("connection"));
    check(
        "nosniff".equalsIgnoreCase(response.headers.get("x-content-type-options")),
        label + " has X-Content-Type-Options: nosniff");
    check(
        "DENY".equalsIgnoreCase(response.headers.get("x-frame-options")),
        label + " has X-Frame-Options: DENY");
    check(
        "no-referrer".equalsIgnoreCase(response.headers.get("referrer-policy")),
        label + " has Referrer-Policy: no-referrer");
    check(
        "no-store".equalsIgnoreCase(response.headers.get("cache-control")),
        label + " has Cache-Control: no-store");
    String csp = response.headers.get("content-security-policy");
    check(
        csp != null && csp.contains("default-src 'none'") && csp.contains("frame-ancestors 'none'"),
        label + " has strict Content-Security-Policy, got " + csp);
  }

  private static HttpResponse sendRaw(int port, String rawRequest) throws Exception {
    try (Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress("127.0.0.1", port), 2_000);
      socket.setSoTimeout(4_000);
      OutputStream out = socket.getOutputStream();
      out.write(rawRequest.getBytes(StandardCharsets.ISO_8859_1));
      out.flush();

      ByteArrayOutputStream buffer = new ByteArrayOutputStream();
      InputStream in = socket.getInputStream();
      byte[] chunk = new byte[4096];
      int read;
      try {
        while ((read = in.read(chunk)) != -1) {
          buffer.write(chunk, 0, read);
        }
      } catch (IOException ignoredAfterBody) {
        if (buffer.size() == 0) {
          throw ignoredAfterBody;
        }
      }
      return parseResponse(buffer.toString(StandardCharsets.UTF_8));
    }
  }

  private static HttpResponse parseResponse(String raw) {
    int sep = raw.indexOf("\r\n\r\n");
    String head = sep >= 0 ? raw.substring(0, sep) : raw;
    String body = sep >= 0 ? raw.substring(sep + 4) : "";
    String[] lines = head.split("\r\n");
    check(lines.length >= 1, "HTTP status line present: " + raw);
    String[] statusParts = lines[0].split(" ");
    check(statusParts.length >= 2, "valid HTTP status line: " + lines[0]);
    int status = Integer.parseInt(statusParts[1]);
    Map<String, String> headers = new LinkedHashMap<>();
    for (int i = 1; i < lines.length; i++) {
      int colon = lines[i].indexOf(':');
      if (colon > 0) {
        headers.put(
            lines[i].substring(0, colon).strip().toLowerCase(Locale.ROOT),
            lines[i].substring(colon + 1).strip());
      }
    }
    return new HttpResponse(status, headers, body);
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L049 security check failed: " + label);
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteRecursive(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a))
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (IOException ignored) {
                  // Best-effort temp cleanup.
                }
              });
    } catch (IOException ignored) {
      // Best-effort temp cleanup.
    }
  }

  private record HttpResponse(int status, Map<String, String> headers, String body) {}
}
