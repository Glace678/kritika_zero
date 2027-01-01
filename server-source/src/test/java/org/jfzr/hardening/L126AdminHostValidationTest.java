// 【模块职责】验证非 0.0.0.0 绑定下显式 adminHost 与 publicOrigin 校验，以及 0.0.0.0 模式下远端伪造 Host: 127.0.0.1 拦截。
// 【上游入口与下游输出】直接调用 AdminControlPlane.configured、handle 与回环 TCP 请求，核对异常码与 HTTP 403/200 响应。
// 【线程模型与不变量】用例在独立临时 SQLite 库与临时端口中运行，退出时恢复系统属性并清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】先执行 python3 build.py，再编译并运行 org.jfzr.hardening.L126AdminHostValidationTest。
package org.jfzr.hardening;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpPrincipal;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.data.Database;
import org.jfzr.session.SessionManager;

public final class L126AdminHostValidationTest {
  private static final List<String> CONFIG_KEYS =
      List.of(
          "jfzr.p9.adminPort",
          "jfzr.p9.adminBind",
          "jfzr.p9.adminAllow",
          "jfzr.p9.adminHost",
          "jfzr.p9.adminSecureCookie",
          "jfzr.p9.adminPublicOrigin",
          "jfzr.p9.adminTrustedProxyCidr");
  private static int assertions;

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    String password = System.getenv("P9_ADMIN_PASSWORD");
    if (password == null || password.length() < 18) {
      runInChildWithPassword();
      return;
    }
    Path dir = Files.createTempDirectory("l126-admin-host-validation-");
    try (Database db = new Database(dir.resolve("host-validation.db").toString())) {
      db.applySchema();
      SessionManager sessions = new SessionManager();
      verifyNonWildcardInvalidAdminHostRejected(db, sessions);
      verifyAdminHostAndPublicOriginConflictRejected(db, sessions);
      verifyWildcardRemoteSpoofedLoopbackHostRejected(db, sessions);
    } finally {
      deleteTree(dir);
    }
    System.out.println("L126AdminHostValidationTest PASS assertions=" + assertions);
  }

  private static void runInChildWithPassword() throws Exception {
    String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    var pb =
        new ProcessBuilder(
            javaBin,
            "-Xmx256m",
            "-cp",
            System.getProperty("java.class.path"),
            L126AdminHostValidationTest.class.getName());
    pb.environment().put("P9_ADMIN_PASSWORD", "L126-Admin-" + UUID.randomUUID());
    pb.inheritIO();
    int code = pb.start().waitFor();
    if (code != 0) {
      throw new AssertionError("Child test process failed with exit code " + code);
    }
  }

  private static void verifyNonWildcardInvalidAdminHostRejected(
      Database db, SessionManager sessions) throws Exception {
    for (String badHost : List.of("*.example.com", "a/b", "a@b", "999.0.0.1", "0.0.0.0")) {
      expectConfiguredFailure(
          db,
          sessions,
          Map.of(
              "jfzr.p9.adminPort", "18080",
              "jfzr.p9.adminBind", "127.0.0.1",
              "jfzr.p9.adminHost", badHost),
          "admin_host");
      expectConfiguredFailure(
          db,
          sessions,
          Map.of(
              "jfzr.p9.adminPort", "18080",
              "jfzr.p9.adminBind", "10.0.0.5",
              "jfzr.p9.adminAllow", "10.0.0.0/24",
              "jfzr.p9.adminHost", badHost),
          "admin_host");
    }
    expectConfiguredFailure(
        db,
        sessions,
        Map.of(
            "jfzr.p9.adminPort", "18080",
            "jfzr.p9.adminBind", "0.0.0.0",
            "jfzr.p9.adminAllow", "127.0.0.1/32",
            "jfzr.p9.adminHost", "   "),
        "admin_host_required");
  }

  private static void verifyAdminHostAndPublicOriginConflictRejected(
      Database db, SessionManager sessions) throws Exception {
    expectConfiguredFailure(
        db,
        sessions,
        Map.of(
            "jfzr.p9.adminPort", "18080",
            "jfzr.p9.adminBind", "127.0.0.1",
            "jfzr.p9.adminHost", "admin.example.com",
            "jfzr.p9.adminSecureCookie", "true",
            "jfzr.p9.adminPublicOrigin", "https://other.example.com"),
        "admin_public_origin");
    expectConfiguredFailure(
        db,
        sessions,
        Map.of(
            "jfzr.p9.adminPort", "18080",
            "jfzr.p9.adminBind", "10.0.0.5",
            "jfzr.p9.adminAllow", "10.0.0.0/24",
            "jfzr.p9.adminHost", "admin.example.com",
            "jfzr.p9.adminPublicOrigin", "http://other.example.com:8080"),
        "admin_public_origin");
    expectConfiguredFailure(
        db,
        sessions,
        Map.of(
            "jfzr.p9.adminPort", "18080",
            "jfzr.p9.adminBind", "0.0.0.0",
            "jfzr.p9.adminAllow", "127.0.0.1/32",
            "jfzr.p9.adminHost", "admin.example.com",
            "jfzr.p9.adminSecureCookie", "true",
            "jfzr.p9.adminPublicOrigin", "https://other.example.com"),
        "admin_public_origin");
  }

  private static void verifyWildcardRemoteSpoofedLoopbackHostRejected(
      Database db, SessionManager sessions) throws Exception {
    int port = pickFreePort();
    Map<String, String> saved = saveAndClearConfigProps();
    try {
      System.setProperty("jfzr.p9.adminPort", Integer.toString(port));
      System.setProperty("jfzr.p9.adminBind", "0.0.0.0");
      System.setProperty("jfzr.p9.adminAllow", "0.0.0.0/1");
      System.setProperty("jfzr.p9.adminHost", "Admin.Example.COM");
      System.setProperty("jfzr.p9.adminTrustedProxyCidr", "10.20.30.0/24");
      try (AdminControlPlane plane = AdminControlPlane.configured(db, sessions)) {
        check(plane != null, "0.0.0.0 控制面应成功启动");
        int bound = plane.port();
        Method handleMethod = AdminControlPlane.class.getDeclaredMethod("handle", HttpExchange.class);
        handleMethod.setAccessible(true);

        // 1. 非回环远端伪造 Host: 127.0.0.1:<port>（即使带 X-Forwarded-For: 127.0.0.1）必须返回 403
        StubHttpExchange spoofed =
            new StubHttpExchange("10.20.30.40", "GET", "/", "127.0.0.1:" + bound, "127.0.0.1");
        handleMethod.invoke(plane, spoofed);
        check(
            spoofed.responseCode == 403 && spoofed.responseBody().contains("access_denied"),
            "非回环远端发送 Host: 127.0.0.1:<port> 必须被拒 403, got="
                + spoofed.responseCode
                + " body="
                + spoofed.responseBody());

        // 2. 非回环远端发送合法 adminHost 应返回 200
        StubHttpExchange validRemote =
            new StubHttpExchange("10.20.30.40", "GET", "/", "admin.example.com:" + bound, null);
        handleMethod.invoke(plane, validRemote);
        check(
            validRemote.responseCode == 200,
            "非回环远端发送合法 adminHost 应返回 200, got=" + validRemote.responseCode);

        // 3. 本机回环真实 TCP 访问 0.0.0.0 绑定端口时仍允许 Host: 127.0.0.1:<port>
        String localLoopbackResp = rawHttpGet(bound, "127.0.0.1:" + bound);
        check(
            localLoopbackResp.startsWith("HTTP/1.1 200"),
            "本机回环访问 0.0.0.0 端口应允许 Host: 127.0.0.1:<port>, got=" + localLoopbackResp);
      }
    } finally {
      restoreConfigProps(saved);
    }
  }

  private static void expectConfiguredFailure(
      Database db, SessionManager sessions, Map<String, String> props, String expectedCode)
      throws Exception {
    Map<String, String> saved = saveAndClearConfigProps();
    for (var entry : props.entrySet()) {
      System.setProperty(entry.getKey(), entry.getValue());
    }
    try {
      try (AdminControlPlane unexpected = AdminControlPlane.configured(db, sessions)) {
        throw new AssertionError("Expected IllegalArgumentException(" + expectedCode + ") for " + props);
      }
    } catch (IllegalArgumentException ex) {
      check(
          expectedCode.equals(ex.getMessage()),
          "Expected " + expectedCode + " but got " + ex.getMessage() + " for " + props);
    } finally {
      restoreConfigProps(saved);
    }
  }

  private static int pickFreePort() throws IOException {
    try (var probe = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      return probe.getLocalPort();
    }
  }

  private static String rawHttpGet(int port, String hostHeader) throws IOException {
    try (var sock = new Socket("127.0.0.1", port)) {
      sock.setSoTimeout(3000);
      String req = "GET / HTTP/1.1\r\nHost: " + hostHeader + "\r\nConnection: close\r\n\r\n";
      sock.getOutputStream().write(req.getBytes(StandardCharsets.US_ASCII));
      sock.getOutputStream().flush();
      return new String(sock.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static Map<String, String> saveAndClearConfigProps() {
    var saved = new HashMap<String, String>();
    for (String key : CONFIG_KEYS) {
      String val = System.getProperty(key);
      if (val != null) {
        saved.put(key, val);
      }
      System.clearProperty(key);
    }
    return saved;
  }

  private static void restoreConfigProps(Map<String, String> saved) {
    for (String key : CONFIG_KEYS) {
      System.clearProperty(key);
    }
    for (var entry : saved.entrySet()) {
      System.setProperty(entry.getKey(), entry.getValue());
    }
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (IOException ignored) {
          // Best-effort cleanup of temp test directory.
        }
      });
    }
  }

  private static final class StubHttpExchange extends HttpExchange {
    private final InetSocketAddress remoteAddress;
    private final String method;
    private final URI uri;
    private final Headers requestHeaders = new Headers();
    private final Headers responseHeaders = new Headers();
    private final ByteArrayOutputStream responseBody = new ByteArrayOutputStream();
    private int responseCode = -1;

    StubHttpExchange(
        String remoteIp, String method, String path, String hostHeader, String forwardedFor)
        throws IOException {
      this.remoteAddress = new InetSocketAddress(InetAddress.getByName(remoteIp), 54321);
      this.method = method;
      this.uri = URI.create(path);
      if (hostHeader != null) {
        this.requestHeaders.set("Host", hostHeader);
      }
      if (forwardedFor != null) {
        this.requestHeaders.set("X-Forwarded-For", forwardedFor);
      }
    }

    String responseBody() {
      return responseBody.toString(StandardCharsets.UTF_8);
    }

    @Override
    public Headers getRequestHeaders() {
      return requestHeaders;
    }

    @Override
    public Headers getResponseHeaders() {
      return responseHeaders;
    }

    @Override
    public URI getRequestURI() {
      return uri;
    }

    @Override
    public String getRequestMethod() {
      return method;
    }

    @Override
    public HttpContext getHttpContext() {
      return null;
    }

    @Override
    public void close() {}

    @Override
    public InputStream getRequestBody() {
      return new ByteArrayInputStream(new byte[0]);
    }

    @Override
    public OutputStream getResponseBody() {
      return responseBody;
    }

    @Override
    public void sendResponseHeaders(int rCode, long responseLength) {
      this.responseCode = rCode;
    }

    @Override
    public InetSocketAddress getRemoteAddress() {
      return remoteAddress;
    }

    @Override
    public int getResponseCode() {
      return responseCode;
    }

    @Override
    public InetSocketAddress getLocalAddress() {
      return new InetSocketAddress(0);
    }

    @Override
    public String getProtocol() {
      return "HTTP/1.1";
    }

    @Override
    public Object getAttribute(String name) {
      return null;
    }

    @Override
    public void setAttribute(String name, Object value) {}

    @Override
    public void setStreams(InputStream i, OutputStream o) {}

    @Override
    public HttpPrincipal getPrincipal() {
      return null;
    }
  }
}
