// 【模块职责】验证四条 GM 拒绝审计路径统一接入 DeniedAuditThrottle 限流与非紧急写且不破坏正常业务。
// 【上游入口与下游输出】通过隔离临时 SQLite 库与 AdminControlPlane HTTP 接口驱动 kick/ban/rates 洪泛回归。
// 【线程模型与不变量】仅使用临时目录与本地回环端口，结束前关闭控制面与数据库并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 GM 拒绝审计限流或写通道优先级后编译并运行本类校验。
package org.jfzr.hardening;

import io.netty.channel.embedded.EmbeddedChannel;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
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
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class GmDeniedAuditThrottleRegression {
  private static final int FLOOD_ATTEMPTS = 25;
  private static final int PER_KEY_CAP = 10;
  private static int assertions;

  private record OperatorSession(HttpClient client, String base, String cookie, String csrf) {}

  private static void ok(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAIL: " + label);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("gm-denied-audit-throttle-");
    Path dbFile = dir.resolve("throttle.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      seedFixtures(db);
      var secrets =
          Map.of(
              "admin", "Adm1n-Strong#2026!Throttle".toCharArray(),
              "operator", "Oper-Strong#2026!Throttle".toCharArray());
      var sessions = new SessionManager();
      try (var plane = new AdminControlPlane(db, sessions, 0, secrets, true)) {
        OperatorSession op = loginOperator("http://127.0.0.1:" + plane.port());
        verifyInvalidIpKickThrottle(db, op);
        verifyProtectedKickThrottle(db, sessions, op);
        verifyProtectedBanThrottle(db, op);
        verifyFairPlayRateDeniedThrottle(db, op);
        verifyNormalOperationsAndAuditChain(db, op);
      }
    } finally {
      deleteTree(dir);
    }
    System.out.println("GmDeniedAuditThrottleRegression PASS assertions=" + assertions);
  }

  private static void seedFixtures(Database db) throws Exception {
    LiveGmOperator.grantGmRole(db, "root_sa", "SUPER_ADMIN", "admin");
    try (var conn = db.open()) {
      AdminSupport.update(
          conn, "INSERT INTO account(id,login,cash_point) VALUES(101,'root_sa',9999)");
      AdminSupport.update(
          conn, "INSERT INTO account(id,login,cash_point) VALUES(102,'regular_user',100)");
      AdminSupport.update(
          conn,
          "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
              + "VALUES(201,101,0,'RootChar',70,1,0,5000)");
    }
  }

  private static void verifyInvalidIpKickThrottle(Database db, OperatorSession op)
      throws Exception {
    long before = countAudit(db, "kick_denied");
    for (int i = 0; i < FLOOD_ATTEMPTS; i++) {
      var res =
          postGm(op, "action", "kick", "target_type", "IP", "target_value", "not-an-ip-" + i);
      ok(res.statusCode() == 400, "第 " + i + " 次非法 IP kick 应返回 400，实际=" + res.statusCode());
    }
    long added = countAudit(db, "kick_denied") - before;
    ok(
        added >= 1 && added <= PER_KEY_CAP,
        "25 次不同非法 IP kick 写入 kick_denied 应受限于单键上限 10，实际=" + added);
  }

  private static void verifyProtectedKickThrottle(
      Database db, SessionManager sessions, OperatorSession op) throws Exception {
    var ch =
        new EmbeddedChannel() {
          @Override
          protected SocketAddress remoteAddress0() {
            return new InetSocketAddress("198.51.100.77", 45001);
          }
        };
    var saSession = new Session(sessions.nextId(), ch, Stage.GAME);
    saSession.account("root_sa");
    saSession.characterId(201);
    sessions.add(saSession);
    long before = countAudit(db, "kick_denied");
    try {
      String[][] targets = {
        {"ACCOUNT", "root_sa"},
        {"CHARACTER", "201"},
        {"IP", "198.51.100.77"},
      };
      for (int i = 0; i < FLOOD_ATTEMPTS; i++) {
        String[] target = targets[i % targets.length];
        var res = postGm(op, "action", "kick", "target_type", target[0], "target_value", target[1]);
        ok(res.statusCode() == 403, "第 " + i + " 次越权 kick 超管应返回 403，实际=" + res.statusCode());
      }
      ok(!saSession.isRevoked() && ch.isActive(), "受保护超管会话应保持活跃");
    } finally {
      sessions.remove(saSession);
      ch.finishAndReleaseAll();
    }
    long added = countAudit(db, "kick_denied") - before;
    ok(
        added >= 1 && added <= PER_KEY_CAP,
        "25 次越权 kick 超管写入 kick_denied 应受限于单键上限 10，实际=" + added);
  }

  private static void verifyProtectedBanThrottle(Database db, OperatorSession op) throws Exception {
    long before = countAudit(db, "ban_denied");
    String[][] targets = {
      {"ACCOUNT", "admin"},
      {"ACCOUNT", "root_sa"},
      {"CHARACTER", "201"},
    };
    for (int i = 0; i < FLOOD_ATTEMPTS; i++) {
      String[] target = targets[i % targets.length];
      var res =
          postGm(
              op,
              "action",
              "ban",
              "target_type",
              target[0],
              "target_value",
              target[1],
              "duration",
              "600",
              "reason",
              "flood_protected_ban");
      ok(res.statusCode() == 403, "第 " + i + " 次越权 ban 超管应返回 403，实际=" + res.statusCode());
    }
    long added = countAudit(db, "ban_denied") - before;
    ok(
        added >= 1 && added <= PER_KEY_CAP,
        "25 次越权 ban 超管写入 ban_denied 应受限于单键上限 10，实际=" + added);
    try (var conn = db.open()) {
      long bans = AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_fairplay_bans");
      ok(bans == 0, "越权封禁超管不应产生封禁记录，实际=" + bans);
    }
  }

  private static void verifyFairPlayRateDeniedThrottle(Database db, OperatorSession op)
      throws Exception {
    long before = countAudit(db, "gm_denied");
    String[] keys = {"enforce", "observe", "correct", "quarantine", "suspend"};
    for (int i = 0; i < FLOOD_ATTEMPTS; i++) {
      String key = keys[i % keys.length];
      var res = postGm(op, "action", "rates", "key", key, "value", "10");
      ok(res.statusCode() == 403, "第 " + i + " 次越权修改 FairPlay 策略键应返回 403，实际=" + res.statusCode());
    }
    long added = countAudit(db, "gm_denied") - before;
    ok(
        added >= 1 && added <= PER_KEY_CAP,
        "25 次越权修改 FairPlay 策略键写入 gm_denied 应受限于单键上限 10，实际=" + added);
  }

  private static void verifyNormalOperationsAndAuditChain(Database db, OperatorSession op)
      throws Exception {
    var rateRes = postGm(op, "action", "rates", "key", "gold", "value", "2.0");
    ok(rateRes.statusCode() == 200, "GM_OPERATOR 正常修改经济倍率应返回 200");
    var banRes =
        postGm(
            op,
            "action",
            "ban",
            "target_type",
            "ACCOUNT",
            "target_value",
            "regular_user",
            "duration",
            "600",
            "reason",
            "normal_ban");
    ok(banRes.statusCode() == 200, "GM_OPERATOR 正常封禁普通账号应返回 200");
    try (var conn = db.open()) {
      ok(LiveGmOperator.verifyAuditChain(conn), "限流拒绝与正常操作后审计哈希链应完整");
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
            form("user", "operator", "password", "Oper-Strong#2026!Throttle"));
    ok(res.statusCode() == 200, "operator 登录成功 200");
    String sc = res.headers().firstValue("Set-Cookie").orElse("");
    int semi = sc.indexOf(';');
    String cookie = semi > 0 ? sc.substring(0, semi) : sc;
    String csrf = extractJsonString(res.body(), "csrf");
    ok(csrf != null && !csrf.isBlank() && !cookie.isBlank(), "operator 获得有效 Cookie 与 CSRF");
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

  private static long countAudit(Database db, String action) throws Exception {
    try (var conn = db.open()) {
      return AdminSupport.scalar(
          conn, "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action=?", action);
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
