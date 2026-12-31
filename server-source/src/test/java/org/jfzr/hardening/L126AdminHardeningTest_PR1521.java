// 【模块职责】验证 GmEnforcementGuards 在非 ASCII Unicode 大小写变体下的角色层级隔离与解封拦截。
// 【上游入口与下游输出】通过隔离临时 SQLite 库与 AdminControlPlane HTTP 接口驱动 ban/kick/mute/unban 对抗用例。
// 【线程模型与不变量】仅使用临时目录与本地回环端口，不触碰生产库、配置或外部网络。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动 GmEnforcementGuards 或角色规范化逻辑后运行本测试与全量管理面回归。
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

public final class L126AdminHardeningTest_PR1521 {
  private static int assertions;

  private record OperatorSession(HttpClient client, String base, String cookie, String csrf) {}

  private static void ok(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAIL: " + label);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l126-admin-hardening-");
    Path dbFile = dir.resolve("hardening.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      seedAccountsAndRoles(db);
      var secrets =
          Map.of(
              "admin", "Adm1n-Strong#2026!Hardening".toCharArray(),
              "operator", "Oper-Strong#2026!Hardening".toCharArray());
      var sessions = new SessionManager();
      try (var plane = new AdminControlPlane(db, sessions, 0, secrets, true)) {
        OperatorSession op = loginOperator("http://127.0.0.1:" + plane.port());
        verifyUnicodeSuperAdminEnforcementBlocked(db, op);
        verifyTurkishAndLegacySuperAdminBlocked(db, op);
        verifyUnicodeSuperAdminIssuerUnbanBlocked(db, op);
        verifyUnicodePeerOperatorUnbanAndNormalBanAllowed(db, op);
        try (var conn = db.open()) {
          ok(LiveGmOperator.verifyAuditChain(conn), "审计哈希链完整");
        }
      }
    } finally {
      deleteTree(dir);
    }
    System.out.println("L126AdminHardeningTest PASS assertions=" + assertions);
  }

  private static void seedAccountsAndRoles(Database db) throws Exception {
    LiveGmOperator.grantGmRole(db, "Ädmin", "SUPER_ADMIN", "admin");
    LiveGmOperator.grantGmRole(db, "İvan", "SUPER_ADMIN", "admin");
    LiveGmOperator.grantGmRole(db, "Öp_Peer", "GM_OPERATOR", "admin");
    try (var conn = db.open()) {
      AdminSupport.update(
          conn, "INSERT INTO account(id,login,cash_point) VALUES(101,'Ädmin',9999)");
      AdminSupport.update(
          conn, "INSERT INTO account(id,login,cash_point) VALUES(102,'İvan',9999)");
      AdminSupport.update(
          conn, "INSERT INTO account(id,login,cash_point) VALUES(103,'normal_player',100)");
      AdminSupport.update(
          conn,
          "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
              + "VALUES(201,101,0,'UmlautAdmin',70,1,0,5000)");
      AdminSupport.update(
          conn,
          "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
              + "VALUES(202,102,0,'DottedAdmin',70,1,0,5000)");
      // 模拟历史遗留未做 Locale.ROOT 小写规范化的 p9_gm_roles 记录
      AdminSupport.update(
          conn,
          "INSERT INTO p9_gm_roles(account,role,granted_at,granted_by) VALUES(?,?,?,?)",
          "Älpha",
          "SUPER_ADMIN",
          System.currentTimeMillis() / 1000L,
          "admin");
      AdminSupport.update(
          conn,
          "INSERT INTO p9_gm_roles(account,role,granted_at,granted_by) VALUES(?,?,?,?)",
          "Öp_Legacy",
          "GM_OPERATOR",
          System.currentTimeMillis() / 1000L,
          "admin");
    }
  }

  private static void verifyUnicodeSuperAdminEnforcementBlocked(Database db, OperatorSession op)
      throws Exception {
    var banRes =
        postGm(op, "action", "ban", "target_type", "ACCOUNT", "target_value", "Ädmin", "duration", "3600");
    ok(banRes.statusCode() == 403, "GM_OPERATOR 封禁 Ädmin 必须返回 403，实际=" + banRes.statusCode());
    var banLowerRes =
        postGm(op, "action", "ban", "target_type", "ACCOUNT", "target_value", "ädmin", "duration", "3600");
    ok(banLowerRes.statusCode() == 403, "GM_OPERATOR 封禁 ädmin 必须返回 403");
    var kickRes =
        postGm(op, "action", "kick", "target_type", "ACCOUNT", "target_value", "Ädmin");
    ok(kickRes.statusCode() == 403, "GM_OPERATOR 踢出 Ädmin 必须返回 403");
    var muteRes = postGm(op, "action", "mute", "id", "201", "seconds", "600");
    ok(muteRes.statusCode() == 403, "GM_OPERATOR 禁言 Ädmin 角色必须返回 403");
    try (var conn = db.open()) {
      ok(countRows(conn, "p9_fairplay_bans") == 0, "拦截 Ädmin 封禁后 p9_fairplay_bans 应为 0 行");
      ok(countRows(conn, "p9_character_mutes") == 0, "拦截 Ädmin 禁言后 p9_character_mutes 应为 0 行");
      ok(countAudit(conn, "ban_denied") >= 2, "应记录 ban_denied 拒绝审计");
      ok(countAudit(conn, "kick_denied") >= 1, "应记录 kick_denied 拒绝审计");
      ok(countAudit(conn, "mute_denied") >= 1, "应记录 mute_denied 拒绝审计");
    }
  }

  private static void verifyTurkishAndLegacySuperAdminBlocked(Database db, OperatorSession op)
      throws Exception {
    var banDotted =
        postGm(op, "action", "ban", "target_type", "ACCOUNT", "target_value", "İvan", "duration", "3600");
    ok(banDotted.statusCode() == 403, "GM_OPERATOR 封禁 İvan 必须返回 403");
    var muteDotted = postGm(op, "action", "mute", "id", "202", "seconds", "300");
    ok(muteDotted.statusCode() == 403, "GM_OPERATOR 禁言 İvan 角色必须返回 403");
    var banLegacyLower =
        postGm(op, "action", "ban", "target_type", "ACCOUNT", "target_value", "älpha", "duration", "3600");
    ok(banLegacyLower.statusCode() == 403, "GM_OPERATOR 封禁遗留未规范化 SUPER_ADMIN(älpha) 必须返回 403");
    var banLegacyUpper =
        postGm(op, "action", "ban", "target_type", "ACCOUNT", "target_value", "ÄLPHA", "duration", "3600");
    ok(banLegacyUpper.statusCode() == 403, "GM_OPERATOR 封禁遗留未规范化 SUPER_ADMIN(ÄLPHA) 必须返回 403");
    try (var conn = db.open()) {
      ok(countRows(conn, "p9_fairplay_bans") == 0, "İvan 与遗留行拦截后 p9_fairplay_bans 仍应为 0 行");
      ok(countRows(conn, "p9_character_mutes") == 0, "İvan 禁言拦截后 p9_character_mutes 仍应为 0 行");
    }
  }

  private static void verifyUnicodeSuperAdminIssuerUnbanBlocked(Database db, OperatorSession op)
      throws Exception {
    long banByUmlaut;
    long banByDotted;
    long banByLegacy;
    try (var conn = db.open()) {
      banByUmlaut =
          FairPlayBanStore.ban(conn, "ACCOUNT", "victim_u1", 3600, "super_admin_ban", "Ädmin");
      banByDotted =
          FairPlayBanStore.ban(conn, "ACCOUNT", "victim_u2", 3600, "super_admin_ban", "İvan");
      banByLegacy =
          FairPlayBanStore.ban(conn, "ACCOUNT", "victim_u3", 3600, "super_admin_ban", "älpha");
    }
    var unbanUmlaut = postGm(op, "action", "unban", "ban_id", String.valueOf(banByUmlaut));
    ok(unbanUmlaut.statusCode() == 403, "GM_OPERATOR 解封 Ädmin 签发封禁必须返回 403");
    var unbanDotted = postGm(op, "action", "unban", "ban_id", String.valueOf(banByDotted));
    ok(unbanDotted.statusCode() == 403, "GM_OPERATOR 解封 İvan 签发封禁必须返回 403");
    var unbanLegacy = postGm(op, "action", "unban", "ban_id", String.valueOf(banByLegacy));
    ok(unbanLegacy.statusCode() == 403, "GM_OPERATOR 解封遗留 SUPER_ADMIN 签发封禁必须返回 403");
    try (var conn = db.open()) {
      ok(isBanActive(conn, banByUmlaut), "Ädmin 签发封禁应保持 active=1");
      ok(isBanActive(conn, banByDotted), "İvan 签发封禁应保持 active=1");
      ok(isBanActive(conn, banByLegacy), "遗留 SUPER_ADMIN 签发封禁应保持 active=1");
      ok(countAudit(conn, "unban_denied") >= 3, "应记录 3 条 unban_denied 拒绝审计");
    }
  }

  private static void verifyUnicodePeerOperatorUnbanAndNormalBanAllowed(
      Database db, OperatorSession op) throws Exception {
    long banByPeer;
    long banByLegacyPeer;
    try (var conn = db.open()) {
      banByPeer =
          FairPlayBanStore.ban(conn, "ACCOUNT", "victim_p1", 3600, "peer_gm_ban", "Öp_Peer");
      banByLegacyPeer =
          FairPlayBanStore.ban(conn, "ACCOUNT", "victim_p2", 3600, "peer_gm_ban", "öp_legacy");
    }
    var unbanPeer = postGm(op, "action", "unban", "ban_id", String.valueOf(banByPeer));
    ok(unbanPeer.statusCode() == 200, "GM_OPERATOR 应允许解封非 ASCII 同级 GM_OPERATOR(Öp_Peer) 封禁");
    var unbanLegacyPeer = postGm(op, "action", "unban", "ban_id", String.valueOf(banByLegacyPeer));
    ok(unbanLegacyPeer.statusCode() == 200, "GM_OPERATOR 应允许解封遗留非 ASCII 同级 GM_OPERATOR 封禁");
    var banNormal =
        postGm(op, "action", "ban", "target_type", "ACCOUNT", "target_value", "normal_player", "duration", "600");
    ok(banNormal.statusCode() == 200, "GM_OPERATOR 封禁普通玩家账号应保持正常放行 200");
    try (var conn = db.open()) {
      ok(!isBanActive(conn, banByPeer), "Öp_Peer 签发封禁应已解封");
      ok(!isBanActive(conn, banByLegacyPeer), "Öp_Legacy 签发封禁应已解封");
    }
  }

  private static OperatorSession loginOperator(String base) throws Exception {
    var client = HttpClient.newHttpClient();
    var res =
        post(
            client,
            base + "/api/login",
            null,
            null,
            form("user", "operator", "password", "Oper-Strong#2026!Hardening"));
    ok(res.statusCode() == 200, "operator 登录成功 200");
    String sc = res.headers().firstValue("Set-Cookie").orElse("");
    int semi = sc.indexOf(';');
    String cookie = semi > 0 ? sc.substring(0, semi) : sc;
    String csrf = extractJsonString(res.body(), "csrf");
    ok(csrf != null && !csrf.isBlank() && !cookie.isBlank(), "operator 获得有效会话 Cookie 与 CSRF");
    return new OperatorSession(client, base, cookie, csrf);
  }

  private static HttpResponse<String> postGm(OperatorSession op, String... kv) throws Exception {
    return post(op.client(), op.base() + "/api/gm", op.cookie(), op.csrf(), form(kv));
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
    var sb = new StringBuilder();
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
    String pat = "\"" + key + "\":\"";
    int idx = json.indexOf(pat);
    if (idx < 0) {
      return null;
    }
    int start = idx + pat.length();
    int end = json.indexOf('"', start);
    return end < 0 ? null : json.substring(start, end);
  }

  private static long countRows(java.sql.Connection conn, String table) throws Exception {
    if (AdminSupport.scalar(
            conn, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?", table)
        == 0) {
      return 0L;
    }
    return AdminSupport.scalar(conn, "SELECT COUNT(*) FROM " + table);
  }

  private static long countAudit(java.sql.Connection conn, String action) throws Exception {
    return AdminSupport.scalar(
        conn, "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action=?", action);
  }

  private static boolean isBanActive(java.sql.Connection conn, long banId) throws Exception {
    return AdminSupport.scalar(conn, "SELECT active FROM p9_fairplay_bans WHERE id=?", banId) == 1L;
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
