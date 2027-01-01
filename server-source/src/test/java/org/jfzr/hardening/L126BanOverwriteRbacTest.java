// 【模块职责】红队回归验证非超管 GM 禁止覆写高权限活跃封禁，同时保留合法加严语义。
// 【上游入口与下游输出】在独立临时 SQLite 库启动本机 AdminControlPlane，通过真实 HTTP /api/gm 校验 ban/unban 与审计落盘。
// 【线程模型与不变量】每个场景使用隔离临时数据库与本地端口，不触碰生产库且结束后清理临时目录。
// 【修改后的验证入口】编译 server-source 后运行 org.jfzr.hardening.L126BanOverwriteRbacTest。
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
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.admin.AdminSupport;
import org.jfzr.admin.LiveGmOperator;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.session.SessionManager;

public final class L126BanOverwriteRbacTest {
  private static final String ADMIN_PASS = "Adm1n-Strong#2026!BanRbac";
  private static final String OPER_PASS = "Oper-Strong#2026!BanRbac";
  private static int assertions;

  private record AuthSession(String cookie, String csrf) {}

  private L126BanOverwriteRbacTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l126-ban-overwrite-rbac-");
    try {
      testSuperAdminBanProtectedFromOperatorOverwrite(dir);
      testFairPlayEngineBanProtectedFromOperatorOverwrite(dir);
      testOperatorCanTightenOwnTimedBan(dir);
      testSuperAdminCanTightenAnyBan(dir);
      testExpiredProtectedBanDoesNotBlockOperator(dir);
      testIpAlternateFormProtectedFromOperatorOverwrite(dir);
      System.out.println("L126BanOverwriteRbacTest PASS assertions=" + assertions);
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void testSuperAdminBanProtectedFromOperatorOverwrite(Path dir) throws Exception {
    Path dbFile = dir.resolve("super-admin-ban-protected.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      try (var plane = new AdminControlPlane(db, new SessionManager(), 0, freshSecrets(), true)) {
        String base = "http://127.0.0.1:" + plane.port();
        HttpClient client = HttpClient.newHttpClient();
        AuthSession admin = login(client, base, "admin", ADMIN_PASS);
        AuthSession oper = login(client, base, "operator", OPER_PASS);

        HttpResponse<String> superBan =
            ban(client, base, admin, "ACCOUNT", "victim_sa", "600", "super admin timed ban");
        ok(superBan.statusCode() == 200, "super admin ban 200 got=" + superBan.body());
        long banId = extractJsonLong(superBan.body(), "banId");
        Map<String, Object> beforeRow = loadBan(db, banId);
        ok("admin".equals(beforeRow.get("actor")), "initial actor is admin");
        long initialExpires = ((Number) beforeRow.get("expires_at")).longValue();
        ok(initialExpires > 0L, "initial ban is timed");

        HttpResponse<String> overwrite =
            ban(client, base, oper, "ACCOUNT", "victim_sa", "0", "operator escalation attempt");
        ok(overwrite.statusCode() == 403, "operator overwrite super_admin ban must return 403");

        Map<String, Object> afterRow = loadBan(db, banId);
        ok("admin".equals(afterRow.get("actor")), "actor must remain admin after denied overwrite");
        ok(
            ((Number) afterRow.get("expires_at")).longValue() == initialExpires,
            "expires_at must remain unchanged after denied overwrite");

        HttpResponse<String> unbanAttempt = unban(client, base, oper, banId);
        ok(unbanAttempt.statusCode() == 403, "operator still cannot unban protected ban");
        verifyBanDeniedAudit(db, "operator", "ACCOUNT:victim_sa", "admin");
      }
    }
  }

  private static void testFairPlayEngineBanProtectedFromOperatorOverwrite(Path dir)
      throws Exception {
    Path dbFile = dir.resolve("fairplay-ban-protected.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      long banId;
      try (Connection conn = db.open()) {
        banId =
            FairPlayBanStore.ban(
                conn, "ACCOUNT", "victim_fp", 1800L, "fairplay:AUTO score=99.0", "fairplay-engine");
      }
      try (var plane = new AdminControlPlane(db, new SessionManager(), 0, freshSecrets(), true)) {
        String base = "http://127.0.0.1:" + plane.port();
        HttpClient client = HttpClient.newHttpClient();
        AuthSession oper = login(client, base, "operator", OPER_PASS);

        HttpResponse<String> overwrite =
            ban(client, base, oper, "ACCOUNT", "VICTIM_FP", "0", "attempt hijack fairplay ban");
        ok(overwrite.statusCode() == 403, "operator overwrite fairplay-engine ban must return 403");

        Map<String, Object> afterRow = loadBan(db, banId);
        ok(
            "fairplay-engine".equals(afterRow.get("actor")),
            "actor must remain fairplay-engine after denied overwrite");
        ok(
            ((Number) afterRow.get("expires_at")).longValue() > 0L,
            "fairplay-engine timed ban must not be overwritten to permanent");
        verifyBanDeniedAudit(db, "operator", "ACCOUNT:VICTIM_FP", "fairplay-engine");
      }
    }
  }

  private static void testOperatorCanTightenOwnTimedBan(Path dir) throws Exception {
    Path dbFile = dir.resolve("operator-tighten-own.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      try (var plane = new AdminControlPlane(db, new SessionManager(), 0, freshSecrets(), true)) {
        String base = "http://127.0.0.1:" + plane.port();
        HttpClient client = HttpClient.newHttpClient();
        AuthSession oper = login(client, base, "operator", OPER_PASS);

        HttpResponse<String> first =
            ban(client, base, oper, "ACCOUNT", "victim_op", "600", "initial operator ban");
        ok(first.statusCode() == 200, "operator initial ban 200");
        long banId = extractJsonLong(first.body(), "banId");

        HttpResponse<String> tightened =
            ban(client, base, oper, "ACCOUNT", "victim_op", "0", "tighten to permanent");
        ok(tightened.statusCode() == 200, "operator tighten own ban 200 got=" + tightened.body());
        ok(extractJsonLong(tightened.body(), "banId") == banId, "tightening reuses banId");

        Map<String, Object> row = loadBan(db, banId);
        ok("operator".equals(row.get("actor")), "actor remains operator");
        ok(((Number) row.get("expires_at")).longValue() == 0L, "ban tightened to permanent");
      }
    }
  }

  private static void testSuperAdminCanTightenAnyBan(Path dir) throws Exception {
    Path dbFile = dir.resolve("super-admin-tighten-any.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      long fpBanId;
      try (Connection conn = db.open()) {
        fpBanId =
            FairPlayBanStore.ban(
                conn, "ACCOUNT", "victim_any", 1800L, "fairplay:QUARANTINE", "fairplay-engine");
      }
      try (var plane = new AdminControlPlane(db, new SessionManager(), 0, freshSecrets(), true)) {
        String base = "http://127.0.0.1:" + plane.port();
        HttpClient client = HttpClient.newHttpClient();
        AuthSession admin = login(client, base, "admin", ADMIN_PASS);

        HttpResponse<String> tightened =
            ban(client, base, admin, "ACCOUNT", "victim_any", "0", "super admin escalate");
        ok(tightened.statusCode() == 200, "super admin tighten fairplay ban 200");
        ok(extractJsonLong(tightened.body(), "banId") == fpBanId, "reuses existing banId");

        Map<String, Object> row = loadBan(db, fpBanId);
        ok("admin".equals(row.get("actor")), "super admin becomes actor on escalation");
        ok(((Number) row.get("expires_at")).longValue() == 0L, "escalated to permanent");
      }
    }
  }

  private static void testExpiredProtectedBanDoesNotBlockOperator(Path dir) throws Exception {
    Path dbFile = dir.resolve("expired-protected-ban.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      try (Connection conn = db.open()) {
        FairPlayBanStore.ensureSchema(conn);
        long expiredAt = AdminSupport.now() - 60L;
        AdminSupport.update(
            conn,
            "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active) "
                + "VALUES(?,?,?,?,?,?,1)",
            expiredAt - 600L,
            expiredAt,
            "ACCOUNT",
            "victim_expired",
            "expired super admin ban",
            "admin");
      }
      try (var plane = new AdminControlPlane(db, new SessionManager(), 0, freshSecrets(), true)) {
        String base = "http://127.0.0.1:" + plane.port();
        HttpClient client = HttpClient.newHttpClient();
        AuthSession oper = login(client, base, "operator", OPER_PASS);

        HttpResponse<String> freshBan =
            ban(client, base, oper, "ACCOUNT", "victim_expired", "600", "new operator ban");
        ok(freshBan.statusCode() == 200, "expired protected ban must not block operator ban");
        long newBanId = extractJsonLong(freshBan.body(), "banId");
        Map<String, Object> row = loadBan(db, newBanId);
        ok("operator".equals(row.get("actor")), "new ban actor is operator");
      }
    }
  }

  private static void testIpAlternateFormProtectedFromOperatorOverwrite(Path dir) throws Exception {
    Path dbFile = dir.resolve("ip-alt-form-protected.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      try (var plane = new AdminControlPlane(db, new SessionManager(), 0, freshSecrets(), true)) {
        String base = "http://127.0.0.1:" + plane.port();
        HttpClient client = HttpClient.newHttpClient();
        AuthSession admin = login(client, base, "admin", ADMIN_PASS);
        AuthSession oper = login(client, base, "operator", OPER_PASS);

        HttpResponse<String> v4Ban =
            ban(client, base, admin, "IP", "203.0.113.10", "600", "super admin v4 ban");
        ok(v4Ban.statusCode() == 200, "super admin IPv4 ban 200");
        long v4BanId = extractJsonLong(v4Ban.body(), "banId");

        HttpResponse<String> mappedOverwrite =
            ban(client, base, oper, "IP", "::ffff:203.0.113.10", "0", "mapped v6 bypass");
        ok(
            mappedOverwrite.statusCode() == 403,
            "operator overwrite IPv4 ban via ::ffff: form must return 403");
        ok("admin".equals(loadBan(db, v4BanId).get("actor")), "IPv4 ban actor remains admin");

        HttpResponse<String> v6Ban =
            ban(client, base, admin, "IP", "2001:db8::1", "600", "super admin v6 ban");
        ok(v6Ban.statusCode() == 200, "super admin IPv6 ban 200");
        long v6BanId = extractJsonLong(v6Ban.body(), "banId");

        HttpResponse<String> expandedOverwrite =
            ban(
                client,
                base,
                oper,
                "IP",
                "2001:0db8:0000:0000:0000:0000:0000:0001",
                "0",
                "expanded v6 bypass");
        ok(
            expandedOverwrite.statusCode() == 403,
            "operator overwrite IPv6 ban via expanded form must return 403");
        ok("admin".equals(loadBan(db, v6BanId).get("actor")), "IPv6 ban actor remains admin");
      }
    }
  }

  private static void verifyBanDeniedAudit(
      Database db, String actor, String target, String expectedIssuer) throws Exception {
    try (Connection conn = db.open()) {
      List<Map<String, Object>> auditRows =
          AdminSupport.rows(
              conn,
              "SELECT actor, action, target, after_json FROM p9_admin_audit_log "
                  + "WHERE action='ban_denied' AND actor=? AND target=?",
              actor,
              target);
      ok(auditRows.size() == 1, "expected 1 ban_denied audit row for " + target);
      String afterJson = String.valueOf(auditRows.getFirst().get("after_json"));
      ok(
          afterJson.contains("\"reason\":\"protected_ban_issuer\""),
          "ban_denied audit must record protected_ban_issuer, got=" + afterJson);
      ok(
          afterJson.contains("\"issuer\":\"" + expectedIssuer + "\""),
          "ban_denied audit must record issuer=" + expectedIssuer + ", got=" + afterJson);
      ok(LiveGmOperator.verifyAuditChain(conn), "audit SHA-256 chain must remain intact");
    }
  }

  private static Map<String, Object> loadBan(Database db, long banId) throws Exception {
    try (Connection conn = db.open()) {
      List<Map<String, Object>> rows =
          AdminSupport.rows(
              conn, "SELECT id, actor, expires_at, active FROM p9_fairplay_bans WHERE id=?", banId);
      ok(rows.size() == 1, "ban row exists id=" + banId);
      return rows.getFirst();
    }
  }

  private static HttpResponse<String> ban(
      HttpClient client,
      String base,
      AuthSession auth,
      String targetType,
      String targetValue,
      String duration,
      String reason)
      throws Exception {
    return post(
        client,
        base + "/api/gm",
        auth.cookie(),
        auth.csrf(),
        form(
            "action", "ban",
            "target_type", targetType,
            "target_value", targetValue,
            "duration", duration,
            "reason", reason));
  }

  private static HttpResponse<String> unban(
      HttpClient client, String base, AuthSession auth, long banId) throws Exception {
    return post(
        client,
        base + "/api/gm",
        auth.cookie(),
        auth.csrf(),
        form("action", "unban", "ban_id", Long.toString(banId)));
  }

  private static Map<String, char[]> freshSecrets() {
    return Map.of(
        "admin", ADMIN_PASS.toCharArray(),
        "operator", OPER_PASS.toCharArray());
  }

  private static AuthSession login(HttpClient client, String base, String user, String pass)
      throws Exception {
    HttpResponse<String> res =
        post(client, base + "/api/login", null, null, form("user", user, "password", pass));
    ok(res.statusCode() == 200, "login 200 for " + user + " got=" + res.statusCode());
    String cookie = extractCookie(res);
    String csrf = extractJsonString(res.body(), "csrf");
    ok(cookie != null && csrf != null, "cookie and csrf issued for " + user);
    return new AuthSession(cookie, csrf);
  }

  private static HttpResponse<String> post(
      HttpClient client, String url, String cookie, String csrf, String body) throws Exception {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create(url))
            .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            .POST(HttpRequest.BodyPublishers.ofString(body));
    if (cookie != null) {
      builder.header("Cookie", cookie);
    }
    if (csrf != null) {
      builder.header("X-P9-CSRF", csrf);
    }
    return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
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

  private static String extractCookie(HttpResponse<?> res) {
    for (String header : res.headers().allValues("Set-Cookie")) {
      int semi = header.indexOf(';');
      return semi > 0 ? header.substring(0, semi) : header;
    }
    return null;
  }

  private static String extractJsonString(String json, String key) {
    String pat = "\"" + key + "\":\"";
    int idx = json.indexOf(pat);
    if (idx < 0) {
      return null;
    }
    int start = idx + pat.length();
    int end = json.indexOf('"', start);
    return end < 0 ? null : json.substring(start, end);
  }

  private static long extractJsonLong(String json, String key) {
    String pat = "\"" + key + "\":";
    int idx = json.indexOf(pat);
    if (idx < 0) {
      throw new AssertionError("Missing key " + key + " in " + json);
    }
    int start = idx + pat.length();
    int end = start;
    while (end < json.length()
        && (Character.isDigit(json.charAt(end)) || json.charAt(end) == '-')) {
      end++;
    }
    return Long.parseLong(json.substring(start, end));
  }

  private static void ok(boolean cond, String label) {
    if (!cond) {
      throw new AssertionError("FAIL: " + label);
    }
    assertions++;
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path p : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
