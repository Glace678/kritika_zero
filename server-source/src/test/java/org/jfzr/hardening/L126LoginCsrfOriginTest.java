// 【模块职责】回归验证 AdminControlPlane.dispatch 对缺失 Origin 时的 Sec-Fetch-Site 与 Referer 同源校验。
// 【上游入口与下游输出】通过真实本地 TCP/HTTP 请求访问 AdminControlPlane，核对状态码、Set-Cookie 与审计记录。
// 【线程模型与不变量】每个用例使用独立临时 SQLite 库与随机端口，退出时清理临时目录，不污染工作区。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先构建 server.jar，再编译并执行 org.jfzr.hardening.L126LoginCsrfOriginTest。
package org.jfzr.hardening;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.admin.AdminSupport;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.SaveGuardianService;
import org.jfzr.session.SessionManager;

public final class L126LoginCsrfOriginTest {
  private static final String PASSWORD = "Adm1n-Strong#2026!CsrfOrigin";
  private static int assertions;

  private record RawResponse(int status, Map<String, String> headers, String body) {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l126-login-csrf-origin-");
    Path dbFile = dir.resolve("csrf-origin.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      SessionManager sessions = new SessionManager();
      try (AdminControlPlane plane =
          new AdminControlPlane(db, sessions, 0, Map.of("admin", PASSWORD.toCharArray()), false)) {
        verifyDefaultLoopbackOriginAndReferer(plane);
      }
      verifyPublicOriginSecureCookieReferer(db, sessions, Map.of("admin", PASSWORD.toCharArray()));
    } finally {
      deleteTree(dir);
    }
    System.out.println("L126LoginCsrfOriginTest PASS assertions=" + assertions);
  }

  private static void verifyDefaultLoopbackOriginAndReferer(AdminControlPlane plane)
      throws Exception {
    int port = plane.port();
    String host = "127.0.0.1:" + port;
    String sameOrigin = "http://" + host;
    String loginBody = "user=admin&password=" + PASSWORD;

    // 1. 省略 Origin + Sec-Fetch-Site: cross-site -> 403 且无 Set-Cookie
    RawResponse crossSiteFetch =
        rawRequest(
            port,
            "POST",
            "/api/login",
            host,
            Map.of("Sec-Fetch-Site", "cross-site"),
            loginBody);
    check(
        crossSiteFetch.status() == 403,
        "missing Origin + Sec-Fetch-Site: cross-site must return 403, got=" + crossSiteFetch.status());
    check(
        !crossSiteFetch.headers().containsKey("set-cookie"),
        "403 cross-site login must not issue Set-Cookie");

    // 2. 省略 Origin + Sec-Fetch-Site: Cross-Site (大小写与空白) -> 403
    RawResponse crossSiteCase =
        rawRequest(
            port,
            "POST",
            "/api/login",
            host,
            Map.of("Sec-Fetch-Site", "  Cross-Site  "),
            loginBody);
    check(
        crossSiteCase.status() == 403 && !crossSiteCase.headers().containsKey("set-cookie"),
        "case/whitespace Sec-Fetch-Site: Cross-Site must return 403 without Set-Cookie");

    // 3. 省略 Origin + Sec-Fetch-Site: same-site -> POST 拒绝 403
    RawResponse sameSitePost =
        rawRequest(
            port,
            "POST",
            "/api/login",
            host,
            Map.of("Sec-Fetch-Site", "same-site"),
            loginBody);
    check(
        sameSitePost.status() == 403 && !sameSitePost.headers().containsKey("set-cookie"),
        "POST with Sec-Fetch-Site: same-site must return 403 without Set-Cookie");

    // 4. 省略 Origin + 跨站 Referer -> 403 且无 Set-Cookie
    RawResponse crossSiteReferer =
        rawRequest(
            port,
            "POST",
            "/api/login",
            host,
            Map.of("Referer", "https://evil.example/form.html"),
            loginBody);
    check(
        crossSiteReferer.status() == 403 && !crossSiteReferer.headers().containsKey("set-cookie"),
        "missing Origin + cross-site Referer must return 403 without Set-Cookie");

    // 5. 省略 Origin + 无法解析 / 含 userinfo 的 Referer -> 403
    RawResponse badReferer =
        rawRequest(
            port,
            "POST",
            "/api/login",
            host,
            Map.of("Referer", "http://user@" + host + "/"),
            loginBody);
    check(
        badReferer.status() == 403 && !badReferer.headers().containsKey("set-cookie"),
        "Referer with userinfo must return 403");

    RawResponse malformedReferer =
        rawRequest(
            port,
            "POST",
            "/api/login",
            host,
            Map.of("Referer", "not a valid uri"),
            loginBody);
    check(
        malformedReferer.status() == 403 && !malformedReferer.headers().containsKey("set-cookie"),
        "malformed Referer must return 403");

    // 6. 合法同源 Origin -> 200 + Set-Cookie
    RawResponse sameOriginLogin =
        rawRequest(
            port,
            "POST",
            "/api/login",
            host,
            Map.of("Origin", sameOrigin, "Sec-Fetch-Site", "same-origin"),
            loginBody);
    check(
        sameOriginLogin.status() == 200 && sameOriginLogin.headers().containsKey("set-cookie"),
        "valid same-origin Origin login must return 200 with Set-Cookie");

    // 7. 省略 Origin + 合法同源 Referer -> 200 + Set-Cookie
    RawResponse sameOriginRefererLogin =
        rawRequest(
            port,
            "POST",
            "/api/login",
            host,
            Map.of("Referer", sameOrigin + "/?from=console", "Sec-Fetch-Site", "same-origin"),
            loginBody);
    check(
        sameOriginRefererLogin.status() == 200
            && sameOriginRefererLogin.headers().containsKey("set-cookie"),
        "valid same-origin Referer login must return 200 with Set-Cookie");

    // 8. 无头本地脚本（无 Origin、无 Referer、无 Sec-Fetch-Site）-> 200 + Set-Cookie
    RawResponse headlessLogin =
        rawRequest(port, "POST", "/api/login", host, Map.of(), loginBody);
    check(
        headlessLogin.status() == 200 && headlessLogin.headers().containsKey("set-cookie"),
        "headless local CLI login without browser headers must return 200 with Set-Cookie");

    // 9. GET / 静态页面导航允许 Sec-Fetch-Site: cross-site 与外部 Referer
    RawResponse staticNav =
        rawRequest(
            port,
            "GET",
            "/",
            host,
            Map.of("Sec-Fetch-Site", "cross-site", "Referer", "https://bookmark.example/"),
            null);
    check(
        staticNav.status() == 200,
        "GET / static page with cross-site navigation headers must return 200, got="
            + staticNav.status());

    // 10. 验证审计记录中存在 origin_or_host:403 拒绝记录
    String cookie = extractSessionCookie(headlessLogin.headers().get("set-cookie"));
    RawResponse auditRes =
        rawRequest(port, "GET", "/api/view?view=audit", host, Map.of("Cookie", cookie), null);
    check(
        auditRes.status() == 200 && auditRes.body().contains("origin_or_host:403"),
        "audit log must record origin_or_host:403 denials");
  }

  private static void verifyPublicOriginSecureCookieReferer(
      Database db, SessionManager sessions, Map<String, char[]> secrets) throws Exception {
    AdminSupport.PublicOrigin pubOrigin =
        AdminSupport.parsePublicOrigin("https://admin.example.com", true);
    Class<?> rehearsalClass = Class.forName("org.jfzr.admin.AdminControlPlane$Rehearsal");
    Constructor<AdminControlPlane> ctor =
        AdminControlPlane.class.getDeclaredConstructor(
            Database.class,
            SessionManager.class,
            int.class,
            Map.class,
            rehearsalClass,
            SqliteWriteBatchEngine.class,
            boolean.class,
            String.class,
            String.class,
            String.class,
            boolean.class,
            AdminSupport.PublicOrigin.class,
            AdminSupport.Cidr.class,
            SaveGuardianService.class);
    ctor.setAccessible(true);
    try (AdminControlPlane plane =
        ctor.newInstance(
            db,
            sessions,
            0,
            secrets,
            null,
            null,
            false,
            "127.0.0.1",
            "127.0.0.1/32",
            null,
            true,
            pubOrigin,
            null,
            null)) {
      int port = plane.port();
      String loginBody = "user=admin&password=" + PASSWORD;

      RawResponse httpReferer =
          rawRequest(
              port,
              "POST",
              "/api/login",
              "admin.example.com",
              Map.of("Referer", "http://admin.example.com/"),
              loginBody);
      check(
          httpReferer.status() == 403 && !httpReferer.headers().containsKey("set-cookie"),
          "publicOrigin secureCookie=true must reject http Referer");

      RawResponse httpsReferer =
          rawRequest(
              port,
              "POST",
              "/api/login",
              "admin.example.com",
              Map.of("Referer", "https://admin.example.com/"),
              loginBody);
      check(
          httpsReferer.status() == 200 && httpsReferer.headers().containsKey("set-cookie"),
          "publicOrigin secureCookie=true must allow matching https Referer");
    }
  }

  private static RawResponse rawRequest(
      int port,
      String method,
      String path,
      String host,
      Map<String, String> extraHeaders,
      String body)
      throws Exception {
    try (Socket socket = new Socket("127.0.0.1", port)) {
      socket.setSoTimeout(5000);
      byte[] payload = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
      StringBuilder req = new StringBuilder();
      req.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
      req.append("Host: ").append(host).append("\r\n");
      req.append("Connection: close\r\n");
      if (body != null) {
        req.append("Content-Type: application/x-www-form-urlencoded\r\n");
        req.append("Content-Length: ").append(payload.length).append("\r\n");
      }
      for (var entry : extraHeaders.entrySet()) {
        req.append(entry.getKey()).append(": ").append(entry.getValue()).append("\r\n");
      }
      req.append("\r\n");
      OutputStream out = socket.getOutputStream();
      out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
      if (payload.length > 0) {
        out.write(payload);
      }
      out.flush();

      BufferedReader reader =
          new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
      String statusLine = reader.readLine();
      check(statusLine != null && statusLine.startsWith("HTTP/1.1 "), "valid HTTP status line");
      int status = Integer.parseInt(statusLine.split(" ")[1]);
      Map<String, String> headers = new LinkedHashMap<>();
      String line;
      while ((line = reader.readLine()) != null && !line.isEmpty()) {
        int colon = line.indexOf(':');
        if (colon > 0) {
          headers.put(line.substring(0, colon).strip().toLowerCase(), line.substring(colon + 1).strip());
        }
      }
      StringBuilder respBody = new StringBuilder();
      char[] buf = new char[1024];
      int read;
      while ((read = reader.read(buf)) != -1) {
        respBody.append(buf, 0, read);
      }
      return new RawResponse(status, headers, respBody.toString());
    }
  }

  private static String extractSessionCookie(String setCookie) {
    check(setCookie != null && !setCookie.isEmpty(), "Set-Cookie must be present");
    int semi = setCookie.indexOf(';');
    return semi > 0 ? setCookie.substring(0, semi) : setCookie;
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream
          .sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ex) {
                  System.err.println("Failed to clean temp path " + path + ": " + ex.getMessage());
                }
              });
    }
  }
}
