// 【模块职责】验证管理控制面在 HTTPS 反向代理场景下的公开 Origin 与 Host 规范化校验及越权拒绝。
// 【上游入口与下游输出】独立运行 main，拉起带临时 SQLite 与 P9_ADMIN_PASSWORD 的子进程验证配置与 HTTP 请求。
// 【线程模型与不变量】所有测试使用 /tmp 下隔离库与临时端口，不污染仓库状态或全局系统属性。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 AdminControlPlane/AdminSupport 校验逻辑后须运行本回归。

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.admin.AdminSupport;
import org.jfzr.data.Database;
import org.jfzr.session.SessionManager;

public final class AdminReverseProxyOriginRegression {
  private static final List<String> CONFIG_KEYS =
      List.of(
          "jfzr.p9.adminPort",
          "jfzr.p9.adminBind",
          "jfzr.p9.adminAllow",
          "jfzr.p9.adminHost",
          "jfzr.p9.adminSecureCookie",
          "jfzr.p9.adminPublicOrigin");
  private static int assertions;

  private record RawResponse(int status, String raw) {
    String headerValue(String name) {
      String target = name.toLowerCase(Locale.ROOT) + ":";
      int headerEnd = raw.indexOf("\r\n\r\n");
      String block = headerEnd >= 0 ? raw.substring(0, headerEnd) : raw;
      for (String line : block.split("\r\n")) {
        if (line.toLowerCase(Locale.ROOT).startsWith(target)) {
          return line.substring(target.length()).strip();
        }
      }
      return null;
    }

    String body() {
      int headerEnd = raw.indexOf("\r\n\r\n");
      return headerEnd >= 0 ? raw.substring(headerEnd + 4) : "";
    }
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("断言失败: " + message);
    }
    assertions++;
  }

  private static int pickFreePort() throws IOException {
    try (var probe = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      return probe.getLocalPort();
    }
  }

  private static RawResponse rawRequest(
      int port,
      String method,
      String path,
      String hostHeader,
      String originHeader,
      String cookieHeader,
      String csrfHeader,
      String body)
      throws IOException {
    byte[] payload = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
    try (var sock = new Socket("127.0.0.1", port)) {
      sock.setSoTimeout(3000);
      var req = new StringBuilder();
      req.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
      if (hostHeader != null) {
        req.append("Host: ").append(hostHeader).append("\r\n");
      }
      if (originHeader != null) {
        req.append("Origin: ").append(originHeader).append("\r\n");
      }
      if (cookieHeader != null) {
        req.append("Cookie: ").append(cookieHeader).append("\r\n");
      }
      if (csrfHeader != null) {
        req.append("X-P9-CSRF: ").append(csrfHeader).append("\r\n");
      }
      if ("POST".equals(method)) {
        req.append("Content-Type: application/x-www-form-urlencoded\r\n");
        req.append("Content-Length: ").append(payload.length).append("\r\n");
      }
      req.append("Connection: close\r\n\r\n");
      sock.getOutputStream().write(req.toString().getBytes(StandardCharsets.US_ASCII));
      if (payload.length > 0) {
        sock.getOutputStream().write(payload);
      }
      sock.getOutputStream().flush();
      String raw = new String(sock.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      Matcher statusMatcher = Pattern.compile("^HTTP/1\\.1 (\\d{3})").matcher(raw);
      check(statusMatcher.find(), "响应缺少 HTTP 状态行: " + raw);
      return new RawResponse(Integer.parseInt(statusMatcher.group(1)), raw);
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

  private static void verifySupportNormalization() {
    check("admin.example.com".equals(AdminSupport.normalizeHost("Admin.Example.COM")), "域名小写化");
    check(
        "admin.example.com:18080".equals(AdminSupport.normalizeHost("Admin.Example.COM:18080")),
        "带端口域名规范化");
    check("127.0.0.1:443".equals(AdminSupport.normalizeHost("127.0.0.1:443")), "IPv4 带端口规范化");
    for (String malformed :
        List.of(
            "",
            " admin.example.com",
            "admin.example.com ",
            "user@admin.example.com",
            "admin.example.com/path",
            "admin.example.com:80:443",
            "admin.example.com:",
            "admin.example.com:0",
            "admin.example.com:0443",
            "admin.example.com:65536",
            "admin.example.com\r\nX-Inject: 1",
            "0.0.0.0:18080")) {
      check(AdminSupport.normalizeHost(malformed) == null, "拒绝畸形 Host: " + malformed);
    }

    var httpsDefault = AdminSupport.parsePublicOrigin("HTTPS://Admin.Example.COM:443", true);
    check("https".equals(httpsDefault.scheme()), "scheme 规范化为小写 https");
    check("admin.example.com".equals(httpsDefault.host()), "host 规范化为小写");
    check(httpsDefault.port() == 443, "默认端口为 443");
    check("https://admin.example.com".equals(httpsDefault.canonicalOrigin()), "剥离 :443 默认端口");
    check("admin.example.com".equals(httpsDefault.canonicalAuthority()), "authority 剥离 :443");

    var httpDefault = AdminSupport.parsePublicOrigin("HTTP://Admin.Example.COM:80", false);
    check("http".equals(httpDefault.scheme()), "secureCookie=false 允许 http");
    check(httpDefault.port() == 80, "http 默认端口为 80");
    check("http://admin.example.com".equals(httpDefault.canonicalOrigin()), "剥离 :80 默认端口");

    var httpsCustom = AdminSupport.parsePublicOrigin("https://Admin.Example.COM:8443", true);
    check(httpsCustom.port() == 8443, "保留非标端口 8443");
    check(
        "https://admin.example.com:8443".equals(httpsCustom.canonicalOrigin()),
        "非标端口保留在 canonicalOrigin");
    check(
        "admin.example.com:8443".equals(httpsCustom.canonicalAuthority()),
        "非标端口保留在 canonicalAuthority");
  }

  private static void verifyLoginAndLogout(
      int port, String hostHeader, String originHeader, String password, boolean expectSecure)
      throws IOException {
    var loginResp =
        rawRequest(
            port,
            "POST",
            "/api/login",
            hostHeader,
            originHeader,
            null,
            null,
            "user=admin&password=" + password);
    check(
        loginResp.status() == 200,
        "登录应返回 200 (Host=" + hostHeader + ", Origin=" + originHeader + "): " + loginResp.raw());
    String loginCookie = loginResp.headerValue("Set-Cookie");
    check(loginCookie != null, "登录响应缺少 Set-Cookie");
    check(
        loginCookie.contains("; Secure") == expectSecure,
        "登录 Set-Cookie Secure 属性不符: " + loginCookie);
    Matcher csrf = Pattern.compile("\"csrf\":\"([^\"]+)\"").matcher(loginResp.body());
    check(csrf.find(), "登录响应缺少 csrf: " + loginResp.body());

    var logoutResp =
        rawRequest(
            port,
            "POST",
            "/api/logout",
            hostHeader,
            originHeader,
            loginCookie.split(";")[0],
            csrf.group(1),
            "");
    check(
        logoutResp.status() == 200,
        "登出应返回 200 (Host=" + hostHeader + ", Origin=" + originHeader + "): " + logoutResp.raw());
    String logoutCookie = logoutResp.headerValue("Set-Cookie");
    check(logoutCookie != null, "登出响应缺少 Set-Cookie");
    check(
        logoutCookie.contains("; Secure") == expectSecure,
        "登出 Set-Cookie Secure 属性不符: " + logoutCookie);
  }

  private static void verifyScenarioAAndB(String password) throws Exception {
    int port = pickFreePort();
    Map<String, String> saved = saveAndClearConfigProps();
    Path dir = Files.createTempDirectory("p9-reverse-proxy-ab-");
    try {
      System.setProperty("jfzr.p9.adminPort", Integer.toString(port));
      System.setProperty("jfzr.p9.adminBind", "0.0.0.0");
      System.setProperty("jfzr.p9.adminAllow", "127.0.0.1/32");
      System.setProperty("jfzr.p9.adminHost", "admin.example.com");
      System.setProperty("jfzr.p9.adminSecureCookie", "true");
      System.setProperty("jfzr.p9.adminPublicOrigin", "https://admin.example.com");
      try (var db = new Database(dir.resolve("ab.db").toString());
          var api = AdminControlPlane.configured(db, new SessionManager())) {
        check(api != null, "场景 A/B 控制面启动成功");
        int bound = api.port();

        // 场景 A：反代透传外部 Host（含混合大小写与显式 :443）
        verifyLoginAndLogout(bound, "admin.example.com", "https://admin.example.com", password, true);
        verifyLoginAndLogout(bound, "Admin.Example.COM", "https://admin.example.com", password, true);
        verifyLoginAndLogout(
            bound, "admin.example.com:443", "HTTPS://Admin.Example.COM:443", password, true);

        // 场景 B：反代改写为上游内部 Host:<port>
        verifyLoginAndLogout(
            bound, "admin.example.com:" + bound, "https://admin.example.com", password, true);
        verifyLoginAndLogout(
            bound, "Admin.Example.COM:" + bound, "https://admin.example.com", password, true);

        // 拒绝不匹配的 scheme / 端口 / 跨站 Origin / 恶意 Host
        var badHttp =
            rawRequest(
                bound,
                "POST",
                "/api/login",
                "admin.example.com",
                "http://admin.example.com",
                null,
                null,
                "user=admin&password=" + password);
        check(badHttp.status() == 403 && badHttp.body().contains("access_denied"), "拒绝 http Origin");
        var badEvilOrigin =
            rawRequest(
                bound,
                "POST",
                "/api/login",
                "admin.example.com",
                "https://evil.example.com",
                null,
                null,
                "user=admin&password=" + password);
        check(badEvilOrigin.status() == 403, "拒绝跨站 Origin");
        var badPortOrigin =
            rawRequest(
                bound,
                "POST",
                "/api/login",
                "admin.example.com",
                "https://admin.example.com:" + bound,
                null,
                null,
                "user=admin&password=" + password);
        check(badPortOrigin.status() == 403, "配置 publicOrigin 后拒绝非公开端口 Origin");
      }
    } finally {
      restoreConfigProps(saved);
    }
  }

  private static void verifyLoopbackBindWithPublicOrigin(String password) throws Exception {
    int port = pickFreePort();
    Map<String, String> saved = saveAndClearConfigProps();
    Path dir = Files.createTempDirectory("p9-reverse-proxy-loopback-");
    try {
      System.setProperty("jfzr.p9.adminPort", Integer.toString(port));
      System.setProperty("jfzr.p9.adminBind", "127.0.0.1");
      System.setProperty("jfzr.p9.adminSecureCookie", "true");
      System.setProperty("jfzr.p9.adminPublicOrigin", "https://admin.example.com");
      try (var db = new Database(dir.resolve("loopback.db").toString());
          var api = AdminControlPlane.configured(db, new SessionManager())) {
        check(api != null, "回环监听 + publicOrigin 启动成功");
        int bound = api.port();
        verifyLoginAndLogout(bound, "admin.example.com", "https://admin.example.com", password, true);
        verifyLoginAndLogout(
            bound, "admin.example.com:" + bound, "https://admin.example.com", password, true);
        verifyLoginAndLogout(
            bound, "127.0.0.1:" + bound, "https://admin.example.com", password, true);
      }
    } finally {
      restoreConfigProps(saved);
    }
  }

  private static void verifyScenarioC(String password) throws Exception {
    int port = pickFreePort();
    Map<String, String> saved = saveAndClearConfigProps();
    Path dir = Files.createTempDirectory("p9-reverse-proxy-c-");
    try {
      System.setProperty("jfzr.p9.adminPort", Integer.toString(port));
      System.setProperty("jfzr.p9.adminBind", "0.0.0.0");
      System.setProperty("jfzr.p9.adminAllow", "127.0.0.1/32");
      System.setProperty("jfzr.p9.adminHost", "admin.example.com");
      System.setProperty("jfzr.p9.adminSecureCookie", "true");
      System.setProperty("jfzr.p9.adminPublicOrigin", "https://admin.example.com:8443");
      try (var db = new Database(dir.resolve("c.db").toString());
          var api = AdminControlPlane.configured(db, new SessionManager())) {
        check(api != null, "场景 C 非标端口控制面启动成功");
        int bound = api.port();

        verifyLoginAndLogout(
            bound, "admin.example.com:8443", "https://admin.example.com:8443", password, true);
        verifyLoginAndLogout(
            bound, "admin.example.com:" + bound, "https://admin.example.com:8443", password, true);

        // 越权拒绝矩阵
        var wrongOriginNoPort =
            rawRequest(
                bound,
                "POST",
                "/api/login",
                "admin.example.com:8443",
                "https://admin.example.com",
                null,
                null,
                "user=admin&password=" + password);
        check(wrongOriginNoPort.status() == 403, "非标端口拒绝缺省 443 Origin");

        var wrongOriginHttp =
            rawRequest(
                bound,
                "POST",
                "/api/login",
                "admin.example.com:8443",
                "http://admin.example.com:8443",
                null,
                null,
                "user=admin&password=" + password);
        check(wrongOriginHttp.status() == 403, "非标端口拒绝 http Origin");

        var wrongOriginEvil =
            rawRequest(
                bound,
                "POST",
                "/api/login",
                "admin.example.com:8443",
                "https://evil.example.com",
                null,
                null,
                "user=admin&password=" + password);
        check(wrongOriginEvil.status() == 403, "非标端口拒绝跨站 Origin");

        var wrongHostEvil =
            rawRequest(
                bound,
                "POST",
                "/api/login",
                "evil.example.com",
                "https://admin.example.com:8443",
                null,
                null,
                "user=admin&password=" + password);
        check(wrongHostEvil.status() == 403, "拒绝恶意 Host");

        var wrongHostBare =
            rawRequest(
                bound,
                "POST",
                "/api/login",
                "admin.example.com",
                "https://admin.example.com:8443",
                null,
                null,
                "user=admin&password=" + password);
        check(wrongHostBare.status() == 403, "非标公开端口下拒绝无端口 Host");

        // 登录查看安全拒绝审计，确认 origin_or_host 被记录
        var loginResp =
            rawRequest(
                bound,
                "POST",
                "/api/login",
                "admin.example.com:8443",
                "https://admin.example.com:8443",
                null,
                null,
                "user=admin&password=" + password);
        check(loginResp.status() == 200, "查询审计前登录成功");
        String cookie = loginResp.headerValue("Set-Cookie").split(";")[0];
        var auditResp =
            rawRequest(
                bound,
                "GET",
                "/api/view?view=audit",
                "admin.example.com:8443",
                null,
                cookie,
                null,
                null);
        check(auditResp.status() == 200, "读取审计视图成功");
        check(
            auditResp.body().contains("origin_or_host"),
            "安全审计应记录 origin_or_host 拒绝事件: " + auditResp.body());
      }
    } finally {
      restoreConfigProps(saved);
    }
  }

  private static void expectPublicOriginFailure(
      Database db, SessionManager sessions, Map<String, String> props) throws Exception {
    Map<String, String> saved = saveAndClearConfigProps();
    for (var entry : props.entrySet()) {
      System.setProperty(entry.getKey(), entry.getValue());
    }
    try {
      try (var unexpected = AdminControlPlane.configured(db, sessions)) {
        throw new AssertionError("预期抛出 IllegalArgumentException(admin_public_origin): " + props);
      }
    } catch (IllegalArgumentException ex) {
      check(
          "admin_public_origin".equals(ex.getMessage()),
          "预期异常码 admin_public_origin，实际为: " + ex.getMessage());
    } finally {
      restoreConfigProps(saved);
    }
  }

  private static void verifyScenarioD() throws Exception {
    Path dir = Files.createTempDirectory("p9-reverse-proxy-d-");
    try (var db = new Database(dir.resolve("d.db").toString())) {
      var sessions = new SessionManager();
      // secureCookie=true 时拒绝 http://
      expectPublicOriginFailure(
          db,
          sessions,
          Map.of(
              "jfzr.p9.adminPort", "18080",
              "jfzr.p9.adminBind", "0.0.0.0",
              "jfzr.p9.adminAllow", "127.0.0.1/32",
              "jfzr.p9.adminHost", "admin.example.com",
              "jfzr.p9.adminSecureCookie", "true",
              "jfzr.p9.adminPublicOrigin", "http://admin.example.com"));
      // 拒绝带路径、尾斜杠、查询串、片段、userinfo、非法端口
      for (String badOrigin :
          List.of(
              "https://admin.example.com/admin",
              "https://admin.example.com/",
              "https://admin.example.com?x=1",
              "https://admin.example.com#frag",
              "https://user@admin.example.com",
              "https://admin.example.com:0",
              "https://admin.example.com:65536",
              "ftp://admin.example.com")) {
        expectPublicOriginFailure(
            db,
            sessions,
            Map.of(
                "jfzr.p9.adminPort", "18080",
                "jfzr.p9.adminBind", "127.0.0.1",
                "jfzr.p9.adminSecureCookie", "true",
                "jfzr.p9.adminPublicOrigin", badOrigin));
      }
      // 0.0.0.0 绑定下 adminHost 与 adminPublicOrigin 主机名冲突应 fail-fast
      expectPublicOriginFailure(
          db,
          sessions,
          Map.of(
              "jfzr.p9.adminPort", "18080",
              "jfzr.p9.adminBind", "0.0.0.0",
              "jfzr.p9.adminAllow", "127.0.0.1/32",
              "jfzr.p9.adminHost", "admin.example.com",
              "jfzr.p9.adminSecureCookie", "true",
              "jfzr.p9.adminPublicOrigin", "https://other.example.com"));
      // 127.0.0.1 绑定下 adminHost 与 adminPublicOrigin 主机名冲突也应 fail-fast
      expectPublicOriginFailure(
          db,
          sessions,
          Map.of(
              "jfzr.p9.adminPort", "18080",
              "jfzr.p9.adminBind", "127.0.0.1",
              "jfzr.p9.adminHost", "admin.example.com",
              "jfzr.p9.adminSecureCookie", "true",
              "jfzr.p9.adminPublicOrigin", "https://other.example.com"));
    }
  }

  private static void verifyFallback443WithoutPublicOrigin(String password) throws Exception {
    int port = pickFreePort();
    Map<String, String> saved = saveAndClearConfigProps();
    Path dir = Files.createTempDirectory("p9-reverse-proxy-fallback-");
    try {
      System.setProperty("jfzr.p9.adminPort", Integer.toString(port));
      System.setProperty("jfzr.p9.adminBind", "0.0.0.0");
      System.setProperty("jfzr.p9.adminAllow", "127.0.0.1/32");
      System.setProperty("jfzr.p9.adminHost", "admin.example.com");
      System.setProperty("jfzr.p9.adminSecureCookie", "true");
      try (var db = new Database(dir.resolve("fallback.db").toString());
          var api = AdminControlPlane.configured(db, new SessionManager())) {
        check(api != null, "未配置 publicOrigin 的 secureCookie 控制面启动成功");
        int bound = api.port();
        verifyLoginAndLogout(bound, "admin.example.com", "https://admin.example.com", password, true);
        verifyLoginAndLogout(
            bound, "admin.example.com:443", "https://admin.example.com", password, true);
        verifyLoginAndLogout(
            bound, "admin.example.com:" + bound, "https://admin.example.com", password, true);
        verifyLoginAndLogout(
            bound,
            "admin.example.com:" + bound,
            "https://admin.example.com:" + bound,
            password,
            true);
        var badWrongPort =
            rawRequest(
                bound,
                "POST",
                "/api/login",
                "admin.example.com",
                "https://admin.example.com:8443",
                null,
                null,
                "user=admin&password=" + password);
        check(badWrongPort.status() == 403, "未配置 publicOrigin 时拒绝任意非标端口 Origin");
      }
    } finally {
      restoreConfigProps(saved);
    }
  }

  private static void runAllChecks(String password) throws Exception {
    verifySupportNormalization();
    verifyScenarioAAndB(password);
    verifyLoopbackBindWithPublicOrigin(password);
    verifyScenarioC(password);
    verifyScenarioD();
    verifyFallback443WithoutPublicOrigin(password);
    System.out.println("AdminReverseProxyOriginRegression PASSED (" + assertions + " assertions)");
  }

  public static void main(String[] args) throws Exception {
    String password = System.getenv("P9_ADMIN_PASSWORD");
    if (password != null && password.length() >= 18) {
      runAllChecks(password);
      return;
    }
    String generated = "P9-" + UUID.randomUUID();
    String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    var pb =
        new ProcessBuilder(
            javaBin,
            "-Xmx256m",
            "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"),
            "-Djfzr.p9.adminTest=true",
            "-cp",
            System.getProperty("java.class.path"),
            "AdminReverseProxyOriginRegression");
    pb.environment().put("P9_ADMIN_PASSWORD", generated);
    pb.inheritIO();
    int code = pb.start().waitFor();
    if (code != 0) {
      throw new AssertionError("子进程执行失败，退出码=" + code);
    }
  }
}
