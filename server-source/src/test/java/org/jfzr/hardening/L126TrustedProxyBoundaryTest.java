// 【模块职责】验证管理控制面反代模式客户端 CIDR 强制校验、IPv6 转发头规范化与超管 IP 防污染。
// 【上游入口与下游输出】在隔离临时 SQLite 库中驱动 AdminSupport 与 AdminControlPlane，校验 HTTP 403、cidr_denied 审计与 p9_super_admin_ips。
// 【线程模型与不变量】每次运行使用独立临时目录并恢复所有系统属性，不触碰生产库且不发起任何外部 DNS 查询。
// 【修改后的验证入口】构建 server-source 后运行 org.jfzr.hardening.L126TrustedProxyBoundaryTest。
package org.jfzr.hardening;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.admin.AdminSupport;
import org.jfzr.admin.AdminSupport.Cidr;
import org.jfzr.data.Database;
import org.jfzr.session.SessionManager;

public final class L126TrustedProxyBoundaryTest {
  private static final String ADMIN_PASSWORD = "Adm1n-Strong#2026!ProxyTest";
  private static final String PROP_TRUSTED_PROXY = "jfzr.p9.adminTrustedProxyCidr";
  private static final String PROP_CLIENT_ALLOW = "jfzr.p9.adminClientAllow";

  private static int passed;

  private L126TrustedProxyBoundaryTest() {}

  private static void check(boolean cond, String label) {
    if (!cond) {
      throw new AssertionError("FAIL: " + label);
    }
    passed++;
  }

  private static Map<String, char[]> newSecrets() {
    var secrets = new HashMap<String, char[]>();
    secrets.put("admin", ADMIN_PASSWORD.toCharArray());
    return secrets;
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static boolean tableExists(Database db, String table) throws Exception {
    return scalar(
            db, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?", table)
        > 0L;
  }

  private static HttpResponse<String> getRequest(HttpClient client, URI base, String path, String xff)
      throws Exception {
    var builder = HttpRequest.newBuilder(base.resolve(path)).GET();
    if (xff != null) {
      builder.header("X-Forwarded-For", xff);
    }
    return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> postLogin(
      HttpClient client, URI base, String user, String password, String xff) throws Exception {
    String body =
        "user="
            + URLEncoder.encode(user, StandardCharsets.UTF_8)
            + "&password="
            + URLEncoder.encode(password, StandardCharsets.UTF_8);
    var builder =
        HttpRequest.newBuilder(base.resolve("/api/login"))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("Origin", base.toString())
            .POST(HttpRequest.BodyPublishers.ofString(body));
    if (xff != null) {
      builder.header("X-Forwarded-For", xff);
    }
    return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> getSession(
      HttpClient client, URI base, String cookie, String xff) throws Exception {
    var builder = HttpRequest.newBuilder(base.resolve("/api/session")).header("Cookie", cookie).GET();
    if (xff != null) {
      builder.header("X-Forwarded-For", xff);
    }
    return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void testIpv6CanonicalizationAndCidrMatching() {
    Cidr proxyCidr = Cidr.parse("127.0.0.1/32");

    // Acceptance criterion 2: valid IPv6 forwarded header returns canonical IPv6, not proxy IPv4.
    String resolved =
        AdminSupport.extractForwardedClientIp(List.of("2001:db8::1"), proxyCidr, "127.0.0.1");
    check("2001:db8::1".equals(resolved), "extractForwardedClientIp returns canonical 2001:db8::1");

    // Expanded, uppercase, and bracketed IPv6 literals canonicalize per RFC 5952.
    check(
        "2001:db8::1"
            .equals(
                AdminSupport.extractForwardedClientIp(
                    List.of("2001:0DB8:0000:0000:0000:0000:0000:0001"), proxyCidr, "127.0.0.1")),
        "expanded uppercase IPv6 canonicalizes to 2001:db8::1");
    check(
        "2001:db8::1"
            .equals(
                AdminSupport.extractForwardedClientIp(
                    List.of("[2001:DB8::0001], 127.0.0.1"), proxyCidr, "127.0.0.1")),
        "bracketed IPv6 behind trusted proxy hop resolves to 2001:db8::1");
    check(
        "::1".equals(AdminSupport.canonicalIpLiteral("0:0:0:0:0:0:0:1")),
        "loopback IPv6 canonicalizes to ::1");
    check(
        "2001:db8:0:1:1:1:1:1"
            .equals(AdminSupport.canonicalIpLiteral("2001:0db8:0000:0001:0001:0001:0001:0001")),
        "single zero group not compressed per RFC 5952");
    check(
        "127.0.0.1".equals(AdminSupport.canonicalIpLiteral("::ffff:127.0.0.1")),
        "IPv4-mapped IPv6 unwraps to canonical IPv4");

    // Malformed / hostname inputs must return null without DNS lookup and fallback cleanly.
    check(AdminSupport.canonicalIpLiteral("nonexistent.invalid") == null, "hostname rejected");
    check(AdminSupport.canonicalIpLiteral("2001:db8::1%eth0") == null, "zone id rejected");
    check(AdminSupport.canonicalIpLiteral("2001:db8::1::2") == null, "double :: rejected");
    check(AdminSupport.canonicalIpLiteral("[2001:db8::1]:8080") == null, "port rejected");
    check(
        "127.0.0.1"
            .equals(
                AdminSupport.extractForwardedClientIp(
                    List.of("malformed.invalid"), proxyCidr, "127.0.0.1")),
        "malformed XFF falls back to peer");

    // IPv6 CIDR prefix matching
    Cidr v6Net = Cidr.parse("2001:db8::/32");
    check(v6Net.contains("2001:db8::1"), "2001:db8::/32 contains 2001:db8::1");
    check(
        v6Net.contains("2001:0DB8:ffff:ffff:ffff:ffff:ffff:ffff"),
        "2001:db8::/32 contains expanded upper bound");
    check(!v6Net.contains("2001:db9::1"), "2001:db8::/32 rejects 2001:db9::1");
    check(!v6Net.contains("127.0.0.1"), "IPv6 CIDR rejects IPv4");
    check(!proxyCidr.contains("2001:db8::1"), "IPv4 CIDR rejects IPv6");
    check(proxyCidr.contains("::ffff:127.0.0.1"), "IPv4 CIDR matches IPv4-mapped IPv6");

    // Invalid CIDR prefixes rejected
    for (String bad : List.of("2001:db8::/0", "2001:db8::/129", "127.0.0.1/0", "127.0.0.1/33")) {
      boolean failed = false;
      try {
        Cidr.parse(bad);
      } catch (IllegalArgumentException expected) {
        failed = true;
      }
      check(failed, "invalid CIDR rejected: " + bad);
    }
  }

  private static void testTrustedProxyRejectsPublicXffWithCidrDenied(Path dir) throws Exception {
    Path dbFile = dir.resolve("cidr-denied.db");
    String prevProxy = System.getProperty(PROP_TRUSTED_PROXY);
    String prevClientAllow = System.getProperty(PROP_CLIENT_ALLOW);
    System.setProperty(PROP_TRUSTED_PROXY, "127.0.0.1/32");
    System.clearProperty(PROP_CLIENT_ALLOW);
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      try (var plane = new AdminControlPlane(db, new SessionManager(), 0, newSecrets(), true)) {
        HttpClient client = HttpClient.newHttpClient();
        URI base = URI.create("http://127.0.0.1:" + plane.port());

        // Acceptance criterion 1: adminBind=127.0.0.1, adminAllow=127.0.0.1/32,
        // adminTrustedProxyCidr=127.0.0.1/32 with X-Forwarded-For: 203.0.113.50 -> 403 + cidr_denied.
        HttpResponse<String> resp = getRequest(client, base, "/", "203.0.113.50");
        check(resp.statusCode() == 403, "public XFF 203.0.113.50 rejected with HTTP 403");
        check(
            resp.body() != null && resp.body().contains("access_denied"),
            "public XFF 403 returns access_denied body");

        long deniedRows =
            scalar(
                db,
                "SELECT COUNT(*) FROM p9_admin_audit_log "
                    + "WHERE action='access_denied' AND target='cidr_denied:403' "
                    + "AND after_json LIKE '%\"ip\":\"203.0.113.50\"%'");
        check(deniedRows >= 1L, "cidr_denied audit row recorded for 203.0.113.50");
      }
    } finally {
      restoreProperty(PROP_TRUSTED_PROXY, prevProxy);
      restoreProperty(PROP_CLIENT_ALLOW, prevClientAllow);
    }
  }

  private static void testAdminClientAllowIpv4AndIpv6AndSuperAdminIp(Path dir) throws Exception {
    Path dbFile = dir.resolve("client-allow-v6.db");
    String prevProxy = System.getProperty(PROP_TRUSTED_PROXY);
    String prevClientAllow = System.getProperty(PROP_CLIENT_ALLOW);
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();

      // Fail-fast on invalid adminClientAllow
      System.setProperty(PROP_TRUSTED_PROXY, "127.0.0.1/32");
      System.setProperty(PROP_CLIENT_ALLOW, "not-a-valid-cidr");
      boolean failedFast = false;
      try (var unused = new AdminControlPlane(db, new SessionManager(), 0, newSecrets(), true)) {
        // Expected IllegalArgumentException
      } catch (IllegalArgumentException expected) {
        failedFast = true;
      }
      check(failedFast, "invalid jfzr.p9.adminClientAllow fails fast at startup");

      // IPv6 adminClientAllow=2001:db8::/32
      System.setProperty(PROP_CLIENT_ALLOW, "2001:db8::/32");
      try (var plane = new AdminControlPlane(db, new SessionManager(), 0, newSecrets(), true)) {
        HttpClient client = HttpClient.newHttpClient();
        URI base = URI.create("http://127.0.0.1:" + plane.port());

        HttpResponse<String> deniedV6 = getRequest(client, base, "/", "2001:db9::1");
        check(deniedV6.statusCode() == 403, "non-allowed IPv6 client rejected with 403");

        HttpResponse<String> deniedV4 = getRequest(client, base, "/", "203.0.113.50");
        check(deniedV4.statusCode() == 403, "non-allowed IPv4 client rejected under IPv6 clientAllow");

        // SUPER_ADMIN login from allowed IPv6 (expanded uppercase) succeeds and records canonical IPv6
        HttpResponse<String> loginResp =
            postLogin(client, base, "admin", ADMIN_PASSWORD, "2001:0DB8:0000:0000::0001");
        check(loginResp.statusCode() == 200, "allowed IPv6 SUPER_ADMIN login succeeds -> 200");
        String cookie = loginResp.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];

        check(
            getSession(client, base, cookie, "2001:db8::1").statusCode() == 200,
            "IPv6 session valid for canonical 2001:db8::1");
        check(
            getSession(client, base, cookie, "2001:DB8::0001").statusCode() == 200,
            "IPv6 session valid for non-canonical equivalent 2001:DB8::0001");
        check(
            getSession(client, base, cookie, "2001:db8::2").statusCode() == 401,
            "IPv6 session rejected for different IPv6 client 2001:db8::2");

        check(
            scalar(
                    db,
                    "SELECT COUNT(*) FROM p9_super_admin_ips "
                        + "WHERE ip IN ('2001:db8::1', '2001:db8:0:0:0:0:0:1') AND account='admin'")
                == 1L,
            "p9_super_admin_ips records client IPv6 2001:db8::1");
        check(
            scalar(db, "SELECT COUNT(*) FROM p9_super_admin_ips WHERE ip='127.0.0.1'") == 0L,
            "p9_super_admin_ips does NOT contain proxy IP 127.0.0.1");
      }
    } finally {
      restoreProperty(PROP_TRUSTED_PROXY, prevProxy);
      restoreProperty(PROP_CLIENT_ALLOW, prevClientAllow);
    }
  }

  private static void testSuperAdminProxyIpNeverRecorded(Path dir) throws Exception {
    Path dbFile = dir.resolve("super-admin-no-proxy-ip.db");
    String prevProxy = System.getProperty(PROP_TRUSTED_PROXY);
    String prevClientAllow = System.getProperty(PROP_CLIENT_ALLOW);
    System.setProperty(PROP_TRUSTED_PROXY, "127.0.0.1/32");
    System.clearProperty(PROP_CLIENT_ALLOW);
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      try (var plane = new AdminControlPlane(db, new SessionManager(), 0, newSecrets(), true)) {
        HttpClient client = HttpClient.newHttpClient();
        URI base = URI.create("http://127.0.0.1:" + plane.port());

        // Acceptance criterion 3: SUPER_ADMIN login via trusted proxy with malformed XFF,
        // proxy IP, or IPv4-mapped proxy IP must NEVER insert 127.0.0.1 into p9_super_admin_ips.
        check(
            postLogin(client, base, "admin", ADMIN_PASSWORD, "not-an-ip").statusCode() == 200,
            "malformed XFF falls back to 127.0.0.1 allowed by default 127.0.0.1/32");
        check(
            postLogin(client, base, "admin", ADMIN_PASSWORD, "127.0.0.1").statusCode() == 200,
            "proxy IP XFF falls back to 127.0.0.1");
        check(
            postLogin(client, base, "admin", ADMIN_PASSWORD, "::ffff:127.0.0.1").statusCode() == 200,
            "IPv4-mapped proxy IP XFF falls back to 127.0.0.1");

        long proxyIpRows =
            tableExists(db, "p9_super_admin_ips")
                ? scalar(db, "SELECT COUNT(*) FROM p9_super_admin_ips WHERE ip='127.0.0.1'")
                : 0L;
        check(
            proxyIpRows == 0L,
            "p9_super_admin_ips never records proxy IP 127.0.0.1 when trustedProxy is enabled");
      }
    } finally {
      restoreProperty(PROP_TRUSTED_PROXY, prevProxy);
      restoreProperty(PROP_CLIENT_ALLOW, prevClientAllow);
    }
  }

  private static void testDirectModeBackwardCompatibility(Path dir) throws Exception {
    Path dbFile = dir.resolve("direct-mode.db");
    String prevProxy = System.getProperty(PROP_TRUSTED_PROXY);
    String prevClientAllow = System.getProperty(PROP_CLIENT_ALLOW);
    System.clearProperty(PROP_TRUSTED_PROXY);
    System.clearProperty(PROP_CLIENT_ALLOW);
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      try (var plane = new AdminControlPlane(db, new SessionManager(), 0, newSecrets(), true)) {
        HttpClient client = HttpClient.newHttpClient();
        URI base = URI.create("http://127.0.0.1:" + plane.port());

        // Without trustedProxy, spoofed XFF is ignored and direct 127.0.0.1 login works & records IP.
        HttpResponse<String> resp =
            postLogin(client, base, "admin", ADMIN_PASSWORD, "203.0.113.50");
        check(resp.statusCode() == 200, "direct mode ignores XFF and allows 127.0.0.1 login");
        check(
            scalar(db, "SELECT COUNT(*) FROM p9_super_admin_ips WHERE ip='127.0.0.1' AND account='admin'")
                == 1L,
            "direct mode still records 127.0.0.1 in p9_super_admin_ips");
      }
    } finally {
      restoreProperty(PROP_TRUSTED_PROXY, prevProxy);
      restoreProperty(PROP_CLIENT_ALLOW, prevClientAllow);
    }
  }

  private static void testOfficeAllowCidrBehindLocalTrustedProxy(Path dir) throws Exception {
    Path dbFile = dir.resolve("office-allow-behind-proxy.db");
    String prevProxy = System.getProperty(PROP_TRUSTED_PROXY);
    String prevClientAllow = System.getProperty(PROP_CLIENT_ALLOW);
    System.setProperty(PROP_TRUSTED_PROXY, "127.0.0.1/32");
    System.clearProperty(PROP_CLIENT_ALLOW);
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      Class<?> rehearsalType = Class.forName("org.jfzr.admin.AdminControlPlane$Rehearsal");
      var ctor =
          AdminControlPlane.class.getDeclaredConstructor(
              Database.class,
              SessionManager.class,
              int.class,
              Map.class,
              rehearsalType,
              org.jfzr.admin.SqliteWriteBatchEngine.class,
              boolean.class,
              String.class,
              String.class,
              String.class,
              boolean.class,
              AdminSupport.PublicOrigin.class,
              Cidr.class,
              org.jfzr.data.SaveGuardianService.class);
      ctor.setAccessible(true);
      try (var plane =
          ctor.newInstance(
              db,
              new SessionManager(),
              0,
              newSecrets(),
              null,
              null,
              true,
              "127.0.0.1",
              "10.10.0.0/16",
              null,
              false,
              null,
              Cidr.parse("127.0.0.1/32"),
              null)) {
        HttpClient client = HttpClient.newHttpClient();
        URI base = URI.create("http://127.0.0.1:" + plane.port());

        check(
            postLogin(client, base, "admin", ADMIN_PASSWORD, "10.10.1.5").statusCode() == 200,
            "office client 10.10.1.5 behind local trustedProxy 127.0.0.1 succeeds");
        check(
            getRequest(client, base, "/", "203.0.113.50").statusCode() == 403,
            "public client 203.0.113.50 behind local trustedProxy rejected 403");
        check(
            getRequest(client, base, "/", null).statusCode() == 403,
            "missing XFF falling back to proxy IP 127.0.0.1 rejected against 10.10.0.0/16");
        check(
            scalar(
                    db,
                    "SELECT COUNT(*) FROM p9_super_admin_ips WHERE ip='10.10.1.5' AND account='admin'")
                == 1L,
            "office client IP 10.10.1.5 recorded in p9_super_admin_ips");
      }
    } finally {
      restoreProperty(PROP_TRUSTED_PROXY, prevProxy);
      restoreProperty(PROP_CLIENT_ALLOW, prevClientAllow);
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l126-trusted-proxy-boundary-");
    try {
      testIpv6CanonicalizationAndCidrMatching();
      testTrustedProxyRejectsPublicXffWithCidrDenied(dir);
      testAdminClientAllowIpv4AndIpv6AndSuperAdminIp(dir);
      testSuperAdminProxyIpNeverRecorded(dir);
      testDirectModeBackwardCompatibility(dir);
      testOfficeAllowCidrBehindLocalTrustedProxy(dir);
      System.out.println("L126TrustedProxyBoundaryTest PASSED (" + passed + " checks)");
    } finally {
      try (var walk = Files.walk(dir)) {
        walk.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
      }
    }
  }
}
