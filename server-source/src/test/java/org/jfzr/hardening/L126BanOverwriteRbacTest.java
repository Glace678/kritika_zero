// 【模块职责】红队回归验证非 SUPER_ADMIN 无法通过加严封禁覆写高权限封禁的 actor 以绕过解封限制。
// 【上游入口与下游输出】在独立临时 SQLite 库启动 AdminControlPlane，经 HTTP /api/gm 校验状态码、p9_fairplay_bans 与 p9_admin_audit_log。
// 【线程模型与不变量】每次运行使用独立临时目录与回环随机端口，退出时清理临时目录，不触碰生产库。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后编译并运行 org.jfzr.hardening.L126BanOverwriteRbacTest。
package org.jfzr.hardening;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.admin.AdminSupport;
import org.jfzr.admin.LiveGmOperator;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.session.SessionManager;

public final class L126BanOverwriteRbacTest {
  private static int assertions;

  private record WebSession(HttpClient client, String base, String cookie, String csrf) {}

  private static void ok(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAIL: " + label);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l126-ban-overwrite-rbac-");
    Path dbFile = dir.resolve("hardening.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      LiveGmOperator.grantGmRole(db, "peer_gm", "GM_OPERATOR", "admin");
      Map<String, char[]> secrets =
          Map.of(
              "admin", "Adm1n-Strong#2026!Hardening".toCharArray(),
              "operator", "Oper-Strong#2026!Hardening".toCharArray());
      try (var plane = new AdminControlPlane(db, new SessionManager(), 0, secrets, true)) {
        String base = "http://127.0.0.1:" + plane.port();
        WebSession admin = login(base, "admin", "Adm1n-Strong#2026!Hardening");
        WebSession operator = login(base, "operator", "Oper-Strong#2026!Hardening");

        verifySuperAdminBanProtectedFromOperatorOverwrite(db, admin, operator);
        verifyFairPlayAndSystemBansProtected(db, operator);
        verifyOperatorCanTightenSelfAndPeerBans(db, operator);
        verifySuperAdminCanTightenAnyBan(db, admin);
        verifyExpiredAndIpCanonicalizationEdgeCases(db, admin, operator);

        try (var conn = db.open()) {
          ok(LiveGmOperator.verifyAuditChain(conn), "p9_admin_audit_log SHA-256 链必须完整");
        }
      }
    } finally {
      deleteTree(dir);
    }
    System.out.println("L126BanOverwriteRbacTest PASS assertions=" + assertions);
  }

  private static void verifySuperAdminBanProtectedFromOperatorOverwrite(
      Database db, WebSession admin, WebSession operator) throws Exception {
    HttpResponse<String> banRes =
        postGm(
            admin,
            "action", "ban",
            "target_type", "ACCOUNT",
            "target_value", "victim_sa",
            "duration", "3600",
            "reason", "super admin timed ban");
    ok(banRes.statusCode() == 200, "SUPER_ADMIN 限时封禁应返回 200, got=" + banRes.statusCode());
    Map<String, Object> before = latestActiveBan(db, "ACCOUNT", "victim_sa");
    long banId = ((Number) before.get("id")).longValue();
    long beforeExpires = ((Number) before.get("expires_at")).longValue();
    ok("admin".equals(before.get("actor")) && beforeExpires > 0L, "初始封禁签发者应为 admin 且限时");

    HttpResponse<String> overwriteRes =
        postGm(
            operator,
            "action", "ban",
            "target_type", "ACCOUNT",
            "target_value", "VICTIM_SA",
            "duration", "0",
            "reason", "attempt overwrite actor");
    ok(
        overwriteRes.statusCode() == 403,
        "GM_OPERATOR 覆写 SUPER_ADMIN 活跃封禁必须返回 403, got=" + overwriteRes.statusCode());

    Map<String, Object> after = latestActiveBan(db, "ACCOUNT", "victim_sa");
    ok("admin".equals(after.get("actor")), "被拒后 p9_fairplay_bans.actor 必须保持为 admin");
    ok(
        ((Number) after.get("expires_at")).longValue() == beforeExpires,
        "被拒后 expires_at 必须保持不变");
    ok(
        countDeniedAudit(db, "operator", "ACCOUNT:VICTIM_SA", "protected_ban_issuer") == 1L,
        "必须落盘 action='ban_denied' reason='protected_ban_issuer' 审计记录");

    HttpResponse<String> unbanRes =
        postGm(operator, "action", "unban", "ban_id", Long.toString(banId));
    ok(unbanRes.statusCode() == 403, "覆写被拒后 GM_OPERATOR 解封仍必须返回 403");
  }

  private static void verifyFairPlayAndSystemBansProtected(Database db, WebSession operator)
      throws Exception {
    try (var conn = db.open()) {
      FairPlayBanStore.ban(conn, "ACCOUNT", "victim_fp", 1800L, "fairplay auto", "fairplay-engine");
      FairPlayBanStore.ban(conn, "CHARACTER", "9001", 1800L, "system guard", "system");
    }

    HttpResponse<String> fpRes =
        postGm(
            operator,
            "action", "ban",
            "target_type", "ACCOUNT",
            "target_value", "victim_fp",
            "duration", "0",
            "reason", "try hijack fairplay ban");
    ok(fpRes.statusCode() == 403, "GM_OPERATOR 覆写 fairplay-engine 封禁必须返回 403");
    Map<String, Object> fpAfter = latestActiveBan(db, "ACCOUNT", "victim_fp");
    ok("fairplay-engine".equals(fpAfter.get("actor")), "fairplay-engine 封禁 actor 必须保持不变");
    ok(
        countDeniedAudit(db, "operator", "ACCOUNT:victim_fp", "protected_ban_issuer") == 1L,
        "fairplay-engine 拒绝必须写入 ban_denied 审计");

    HttpResponse<String> sysRes =
        postGm(
            operator,
            "action", "ban",
            "target_type", "CHARACTER",
            "target_value", "9001",
            "duration", "0",
            "reason", "try hijack system ban");
    ok(sysRes.statusCode() == 403, "GM_OPERATOR 覆写 system 封禁必须返回 403");
    Map<String, Object> sysAfter = latestActiveBan(db, "CHARACTER", "9001");
    ok("system".equals(sysAfter.get("actor")), "system 封禁 actor 必须保持不变");
  }

  private static void verifyOperatorCanTightenSelfAndPeerBans(Database db, WebSession operator)
      throws Exception {
    HttpResponse<String> selfTimed =
        postGm(
            operator,
            "action", "ban",
            "target_type", "ACCOUNT",
            "target_value", "self_target",
            "duration", "600",
            "reason", "self timed");
    ok(selfTimed.statusCode() == 200, "GM_OPERATOR 首次限时封禁应返回 200");

    HttpResponse<String> selfPerm =
        postGm(
            operator,
            "action", "ban",
            "target_type", "ACCOUNT",
            "target_value", "self_target",
            "duration", "0",
            "reason", "self escalate perm");
    ok(selfPerm.statusCode() == 200, "GM_OPERATOR 加严本人限时封禁应返回 200");
    Map<String, Object> selfRow = latestActiveBan(db, "ACCOUNT", "self_target");
    ok(((Number) selfRow.get("expires_at")).longValue() == 0L, "本人加严后 expires_at 应为 0");

    try (var conn = db.open()) {
      FairPlayBanStore.ban(conn, "ACCOUNT", "peer_target", 600L, "peer timed", "peer_gm");
    }
    HttpResponse<String> peerPerm =
        postGm(
            operator,
            "action", "ban",
            "target_type", "ACCOUNT",
            "target_value", "peer_target",
            "duration", "0",
            "reason", "peer escalate perm");
    ok(peerPerm.statusCode() == 200, "GM_OPERATOR 加严同级 GM_OPERATOR 封禁应返回 200");
    Map<String, Object> peerRow = latestActiveBan(db, "ACCOUNT", "peer_target");
    ok(((Number) peerRow.get("expires_at")).longValue() == 0L, "同级加严后 expires_at 应为 0");
  }

  private static void verifySuperAdminCanTightenAnyBan(Database db, WebSession admin)
      throws Exception {
    try (var conn = db.open()) {
      FairPlayBanStore.ban(conn, "ACCOUNT", "sa_escalate", 900L, "fp timed", "fairplay-engine");
    }
    HttpResponse<String> escalateRes =
        postGm(
            admin,
            "action", "ban",
            "target_type", "ACCOUNT",
            "target_value", "sa_escalate",
            "duration", "0",
            "reason", "super admin permanent");
    ok(escalateRes.statusCode() == 200, "SUPER_ADMIN 加严任意封禁应返回 200");
    Map<String, Object> row = latestActiveBan(db, "ACCOUNT", "sa_escalate");
    ok("admin".equals(row.get("actor")), "SUPER_ADMIN 加严后 actor 应更新为 admin");
    ok(((Number) row.get("expires_at")).longValue() == 0L, "SUPER_ADMIN 加严后 expires_at 应为 0");
  }

  private static void verifyExpiredAndIpCanonicalizationEdgeCases(
      Database db, WebSession admin, WebSession operator) throws Exception {
    long expiredAt = AdminSupport.now() - 60L;
    try (var conn = db.open()) {
      FairPlayBanStore.ensureSchema(conn);
      AdminSupport.update(
          conn,
          "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active)"
              + " VALUES(?,?,?,?,?,?,1)",
          expiredAt - 600L,
          expiredAt,
          "ACCOUNT",
          "expired_target",
          "old expired super admin ban",
          "admin");
    }
    HttpResponse<String> expiredRes =
        postGm(
            operator,
            "action", "ban",
            "target_type", "ACCOUNT",
            "target_value", "expired_target",
            "duration", "600",
            "reason", "new operator ban after expiry");
    ok(expiredRes.statusCode() == 200, "已过期的 SUPER_ADMIN 封禁不应阻断 GM_OPERATOR 新封禁");

    HttpResponse<String> ipBanV4 =
        postGm(
            admin,
            "action", "ban",
            "target_type", "IP",
            "target_value", "203.0.113.5",
            "duration", "3600",
            "reason", "sa ipv4 ban");
    ok(ipBanV4.statusCode() == 200, "SUPER_ADMIN 封禁 IPv4 应返回 200");
    HttpResponse<String> ipMappedBypass =
        postGm(
            operator,
            "action", "ban",
            "target_type", "IP",
            "target_value", "::ffff:203.0.113.5",
            "duration", "0",
            "reason", "mapped ipv6 bypass");
    ok(ipMappedBypass.statusCode() == 403, "GM_OPERATOR 用 ::ffff: IPv4 映射地址绕过必须返回 403");
    ok("admin".equals(latestActiveBan(db, "IP", "203.0.113.5").get("actor")), "IPv4 封禁 actor 不变");

    HttpResponse<String> ipBanV6 =
        postGm(
            admin,
            "action", "ban",
            "target_type", "IP",
            "target_value", "2001:db8::1",
            "duration", "3600",
            "reason", "sa ipv6 ban");
    ok(ipBanV6.statusCode() == 200, "SUPER_ADMIN 封禁 IPv6 应返回 200");
    HttpResponse<String> ipExpandedBypass =
        postGm(
            operator,
            "action", "ban",
            "target_type", "IP",
            "target_value", "2001:0db8:0:0:0:0:0:1",
            "duration", "0",
            "reason", "expanded ipv6 bypass");
    ok(ipExpandedBypass.statusCode() == 403, "GM_OPERATOR 用展开 IPv6 绕过必须返回 403");
    ok("admin".equals(latestActiveBan(db, "IP", "2001:db8::1").get("actor")), "IPv6 封禁 actor 不变");
  }

  private static Map<String, Object> latestActiveBan(
      Database db, String targetType, String targetValue) throws Exception {
    try (var conn = db.open()) {
      var rows =
          AdminSupport.rows(
              conn,
              "SELECT id, expires_at, actor, active FROM p9_fairplay_bans "
                  + "WHERE active=1 AND target_type=? AND LOWER(target_value)=? ORDER BY id DESC LIMIT 1",
              targetType,
              targetValue.toLowerCase(java.util.Locale.ROOT));
      ok(!rows.isEmpty(), "应存在活跃封禁记录: " + targetType + ":" + targetValue);
      return rows.getFirst();
    }
  }

  private static long countDeniedAudit(
      Database db, String actor, String target, String reasonFragment) throws Exception {
    try (var conn = db.open()) {
      return AdminSupport.scalar(
          conn,
          "SELECT COUNT(*) FROM p9_admin_audit_log "
              + "WHERE actor=? AND action='ban_denied' AND target=? AND after_json LIKE ?",
          actor,
          target,
          "%" + reasonFragment + "%");
    }
  }

  private static WebSession login(String base, String user, String password) throws Exception {
    HttpClient client = HttpClient.newHttpClient();
    HttpResponse<String> res =
        post(client, base + "/api/login", null, null, form("user", user, "password", password));
    ok(res.statusCode() == 200, "登录 " + user + " 应返回 200, got=" + res.statusCode());
    String sc = res.headers().firstValue("Set-Cookie").orElse("");
    int semi = sc.indexOf(';');
    String cookie = semi > 0 ? sc.substring(0, semi) : sc;
    String csrf = extractJsonString(res.body(), "csrf");
    ok(!cookie.isEmpty() && csrf != null, "登录 " + user + " 应返回有效 Cookie 与 CSRF");
    return new WebSession(client, base, cookie, csrf);
  }

  private static HttpResponse<String> postGm(WebSession session, String... kv) throws Exception {
    return post(session.client(), session.base() + "/api/gm", session.cookie(), session.csrf(), form(kv));
  }

  private static HttpResponse<String> post(
      HttpClient client, String url, String cookie, String csrf, String body) throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create(url))
            .header("Content-Type", "application/x-www-form-urlencoded");
    if (cookie != null && !cookie.isEmpty()) {
      builder.header("Cookie", cookie);
    }
    if (csrf != null) {
      builder.header("X-P9-CSRF", csrf);
    }
    return client.send(
        builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString());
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

  private static String extractJsonString(String json, String key) {
    String token = "\"" + key + "\":\"";
    int start = json.indexOf(token);
    if (start < 0) {
      return null;
    }
    int from = start + token.length();
    int end = json.indexOf('"', from);
    return end < 0 ? null : json.substring(from, end);
  }

  private static void deleteTree(Path dir) {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                }
              });
    } catch (Exception ignored) {
    }
  }
}
