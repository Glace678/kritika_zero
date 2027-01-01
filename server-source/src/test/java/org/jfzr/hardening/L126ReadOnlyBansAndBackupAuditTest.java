// 【模块职责】回归验证只读 bans 视图 ?active 过滤语义与 backup_requested 审计 keep 裁剪校准。
// 【上游入口与下游输出】在独立临时 SQLite 库中驱动 ConsoleData.view 与 AdminControlPlane /api/gm backup，核对返回集合与 p9_admin_audit_log。
// 【线程模型与不变量】每个用例使用独立临时目录并在退出时清理；恢复 jfzr.p9.keep 系统属性，不触碰生产库。
// 【修改后的验证入口】执行 python3 server-source/build.py 后运行 org.jfzr.hardening.L126ReadOnlyBansAndBackupAuditTest。
package org.jfzr.hardening;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.admin.AdminSupport;
import org.jfzr.admin.LiveGmOperator;
import org.jfzr.data.Database;
import org.jfzr.data.SaveGuardianService;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.session.SessionManager;

public final class L126ReadOnlyBansAndBackupAuditTest {
  private static final String KEEP_PROP = "jfzr.p9.keep";
  private static final String ADMIN_PASS = "Adm1n-Strong#2026!L126Audit";
  private static final Pattern KEEP_JSON_PATTERN = Pattern.compile("\"keep\"\\s*:\\s*(-?\\d+)");
  private static final Pattern CSRF_PATTERN = Pattern.compile("\"csrf\"\\s*:\\s*\"([^\"]+)\"");
  private static int passed;

  private L126ReadOnlyBansAndBackupAuditTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l126-ro-bans-backup-audit-");
    String prevKeep = System.getProperty(KEEP_PROP);
    try {
      verifyReadOnlyBansFiltering(dir);
      verifyEphemeralBackupAuditClampedKeep(dir);
      verifySharedBackupAuditOmitsKeep(dir);
    } finally {
      restoreProperty(KEEP_PROP, prevKeep);
      deleteTree(dir);
    }
    System.out.println("L126ReadOnlyBansAndBackupAuditTest PASS assertions=" + passed);
  }

  private static void verifyReadOnlyBansFiltering(Path dir) throws Exception {
    Path dbFile = dir.resolve("readonly-bans.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      try (var conn = db.open()) {
        FairPlayBanStore.ban(conn, "ACCOUNT", "active_user", 0L, "still_banned", "tester");
        long unbannedId =
            FairPlayBanStore.ban(conn, "ACCOUNT", "unbanned_user", 0L, "lifted_ban", "tester");
        check(FairPlayBanStore.unban(conn, unbannedId, "tester"), "seed unban succeeded");
      }
      Map<String, char[]> secrets = Map.of("admin", ADMIN_PASS.toCharArray());
      try (AdminControlPlane plane =
          new AdminControlPlane(db, new SessionManager(), 0, secrets, false)) {
        verifyConsoleDataReadOnlyBans(plane);
        verifyHttpReadOnlyBans(plane);
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static void verifyConsoleDataReadOnlyBans(AdminControlPlane plane) throws Exception {
    Field dataField = AdminControlPlane.class.getDeclaredField("data");
    dataField.setAccessible(true);
    Object consoleData = dataField.get(plane);
    Class<?> roleClass = Class.forName("org.jfzr.admin.AdminAuth$Role");
    Object superAdmin = Enum.valueOf((Class<Enum>) roleClass, "SUPER_ADMIN");
    Method viewMethod =
        consoleData.getClass().getDeclaredMethod("view", String.class, Map.class, roleClass);
    viewMethod.setAccessible(true);

    List<Map<String, Object>> activeRows =
        (List<Map<String, Object>>)
            viewMethod.invoke(consoleData, "bans", Map.of("active", "true"), superAdmin);
    check(activeRows.size() == 1, "read-only active=true returns 1 row, got=" + activeRows.size());
    check(
        "active_user".equals(activeRows.getFirst().get("target_value")),
        "read-only active=true retains active_user");

    List<Map<String, Object>> upperRows =
        (List<Map<String, Object>>)
            viewMethod.invoke(consoleData, "bans", Map.of("active", "TRUE"), superAdmin);
    check(upperRows.size() == 1, "read-only active=TRUE returns 1 row");

    List<Map<String, Object>> defaultRows =
        (List<Map<String, Object>>) viewMethod.invoke(consoleData, "bans", Map.of(), superAdmin);
    check(defaultRows.size() == 2, "read-only missing active returns all 2 rows");

    List<Map<String, Object>> falseRows =
        (List<Map<String, Object>>)
            viewMethod.invoke(consoleData, "bans", Map.of("active", "false"), superAdmin);
    check(falseRows.size() == 2, "read-only active=false returns all 2 rows");

    List<Map<String, Object>> otherRows =
        (List<Map<String, Object>>)
            viewMethod.invoke(consoleData, "bans", Map.of("active", "1"), superAdmin);
    check(otherRows.size() == 2, "read-only non-true active defaults to false");
  }

  private static void verifyHttpReadOnlyBans(AdminControlPlane plane) throws Exception {
    HttpClient client = HttpClient.newHttpClient();
    String base = "http://127.0.0.1:" + plane.port();
    LoginSession session = login(client, base);

    HttpResponse<String> activeRes = get(client, base + "/api/view?view=bans&active=true", session.cookie());
    check(activeRes.statusCode() == 200, "HTTP read-only bans?active=true returns 200");
    check(activeRes.body().contains("active_user"), "HTTP active=true includes active_user");
    check(!activeRes.body().contains("unbanned_user"), "HTTP active=true excludes unbanned_user");

    HttpResponse<String> allRes = get(client, base + "/api/view?view=bans", session.cookie());
    check(allRes.statusCode() == 200, "HTTP read-only bans returns 200");
    check(
        allRes.body().contains("active_user") && allRes.body().contains("unbanned_user"),
        "HTTP default bans includes both active and unbanned rows");
  }

  private static void verifyEphemeralBackupAuditClampedKeep(Path dir) throws Exception {
    Path dbFile = dir.resolve("ephemeral-backup-audit.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      Map<String, char[]> secrets = Map.of("admin", ADMIN_PASS.toCharArray());
      try (AdminControlPlane plane =
          new AdminControlPlane(db, new SessionManager(), 0, secrets, true)) {
        HttpClient client = HttpClient.newHttpClient();
        String base = "http://127.0.0.1:" + plane.port();
        LoginSession session = login(client, base);

        System.setProperty(KEEP_PROP, "1");
        HttpResponse<String> lowRes =
            post(client, base + "/api/gm", session.cookie(), session.csrf(), form("action", "backup"));
        check(lowRes.statusCode() == 200, "ephemeral backup keep=1 returns 200");

        System.setProperty(KEEP_PROP, "999");
        HttpResponse<String> highRes =
            post(client, base + "/api/gm", session.cookie(), session.csrf(), form("action", "backup"));
        check(highRes.statusCode() == 200, "ephemeral backup keep=999 returns 200");

        assertEphemeralAuditKeepValues(db);
      }
    }
  }

  private static void assertEphemeralAuditKeepValues(Database db) throws Exception {
    try (var conn = db.open()) {
      var rows =
          AdminSupport.rows(
              conn,
              "SELECT target,after_json FROM p9_admin_audit_log "
                  + "WHERE action='backup_requested' ORDER BY id ASC");
      check(rows.size() == 2, "expected 2 ephemeral backup_requested rows, got=" + rows.size());
      String lowJson = String.valueOf(rows.get(0).get("after_json"));
      String highJson = String.valueOf(rows.get(1).get("after_json"));
      check(
          "guardian:ephemeral".equals(rows.get(0).get("target"))
              && "guardian:ephemeral".equals(rows.get(1).get("target")),
          "ephemeral backup_requested targets recorded");
      check(extractKeep(lowJson) == 2, "jfzr.p9.keep=1 clamped to keep=2 in audit, json=" + lowJson);
      check(
          extractKeep(highJson) == 64,
          "jfzr.p9.keep=999 clamped to keep=64 in audit, json=" + highJson);
      check(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after ephemeral backups");
    }
  }

  private static void verifySharedBackupAuditOmitsKeep(Path dir) throws Exception {
    Path dbFile = dir.resolve("shared-backup-audit.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      System.setProperty(KEEP_PROP, "999");
      Map<String, char[]> secrets = Map.of("admin", ADMIN_PASS.toCharArray());
      try (SaveGuardianService shared = new SaveGuardianService(db.file(), 3);
          AdminControlPlane plane =
              new AdminControlPlane(db, new SessionManager(), 0, secrets, true, shared)) {
        HttpClient client = HttpClient.newHttpClient();
        String base = "http://127.0.0.1:" + plane.port();
        LoginSession session = login(client, base);
        HttpResponse<String> res =
            post(client, base + "/api/gm", session.cookie(), session.csrf(), form("action", "backup"));
        check(res.statusCode() == 200, "shared guardian backup returns 200");

        try (var conn = db.open()) {
          var rows =
              AdminSupport.rows(
                  conn,
                  "SELECT target,after_json FROM p9_admin_audit_log "
                      + "WHERE action='backup_requested' ORDER BY id ASC");
          check(rows.size() == 1, "expected 1 shared backup_requested row");
          check("guardian:shared".equals(rows.getFirst().get("target")), "shared target recorded");
          String json = String.valueOf(rows.getFirst().get("after_json"));
          check(!json.contains("\"keep\""), "shared backup_requested omits inactive keep: " + json);
          check(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after shared backup");
        }
      }
    }
  }

  private record LoginSession(String cookie, String csrf) {}

  private static LoginSession login(HttpClient client, String base) throws Exception {
    HttpResponse<String> res =
        post(client, base + "/api/login", null, null, form("user", "admin", "password", ADMIN_PASS));
    check(res.statusCode() == 200, "admin login returns 200");
    String rawCookie =
        res.headers().firstValue("Set-Cookie").orElseThrow(() -> new AssertionError("missing cookie"));
    String cookie = rawCookie.split(";", 2)[0];
    Matcher m = CSRF_PATTERN.matcher(res.body());
    check(m.find(), "login response contains csrf");
    return new LoginSession(cookie, m.group(1));
  }

  private static int extractKeep(String json) {
    Matcher m = KEEP_JSON_PATTERN.matcher(json);
    check(m.find(), "audit json contains keep: " + json);
    return Integer.parseInt(m.group(1));
  }

  private static HttpResponse<String> get(HttpClient client, String url, String cookie)
      throws Exception {
    HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url)).GET();
    if (cookie != null) {
      req.header("Cookie", cookie);
    }
    return client.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }

  private static HttpResponse<String> post(
      HttpClient client, String url, String cookie, String csrf, String body) throws Exception {
    HttpRequest.Builder req =
        HttpRequest.newBuilder(URI.create(url))
            .header("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
    if (cookie != null) {
      req.header("Cookie", cookie);
    }
    if (csrf != null) {
      req.header("X-P9-CSRF", csrf);
    }
    return client.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }

  private static String form(String... kv) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < kv.length; i += 2) {
      if (i > 0) {
        sb.append('&');
      }
      sb.append(URLEncoder.encode(kv[i], StandardCharsets.UTF_8))
          .append('=')
          .append(URLEncoder.encode(kv[i + 1], StandardCharsets.UTF_8));
    }
    return sb.toString();
  }

  private static void check(boolean cond, String label) {
    if (!cond) {
      throw new AssertionError("FAIL: " + label);
    }
    passed++;
  }

  private static void restoreProperty(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
