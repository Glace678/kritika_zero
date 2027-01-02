// 【模块职责】红队对抗验证 GM 禁言签发者权限层级守卫与归因保留，防止低权限操作员越权解禁或缩短高权限禁言。
// 【上游入口与下游输出】在独立临时 SQLite 库中通过 AdminControlPlane HTTP /api/gm 驱动 GmCommunityOperations.muteCharacter，校验 403、ServerTuning.silenced、p9_character_mutes 与 p9_admin_audit_log。
// 【线程模型与不变量】每次运行使用独立临时目录并在结束清理；不触碰生产库，校验审计链完整性。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后编译并运行 org.jfzr.hardening.L126MuteHierarchyTest。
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
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.admin.AdminSupport;
import org.jfzr.admin.LiveGmOperator;
import org.jfzr.admin.ServerTuning;
import org.jfzr.data.Database;
import org.jfzr.session.SessionManager;

public final class L126MuteHierarchyTest {
  private static final String ADMIN_PASS = "Adm1n-Strong#2026!Hierarchy";
  private static final String OPERATOR_PASS = "Oper8r-Strong#2026!Hierarchy";
  private static int assertions;

  private record HttpSession(String cookie, String csrf) {}

  private record MuteRow(boolean present, long muteUntil, String updatedBy) {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l126-mute-hierarchy-");
    Path dbFile = dir.resolve("mute-hierarchy.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      seedCharacters(db);
      Map<String, char[]> secrets =
          Map.of(
              "admin", ADMIN_PASS.toCharArray(),
              "operator", OPERATOR_PASS.toCharArray());
      SessionManager sessions = new SessionManager();
      try (AdminControlPlane plane = new AdminControlPlane(db, sessions, 0, secrets, true)) {
        String base = "http://127.0.0.1:" + plane.port();
        HttpClient client = HttpClient.newHttpClient();
        HttpSession admin = login(client, base, "admin", ADMIN_PASS);
        HttpSession operator = login(client, base, "operator", OPERATOR_PASS);

        testSuperAdminMuteBlockedForOperator(client, base, admin, operator, db);
        testSuperAdminMuteExtensionPreservesAttribution(client, base, admin, operator, db);
        testProtectedSystemAndFailClosedIssuers(client, base, admin, operator, db);
        testExpiredHighPrivilegeMuteUnblocked(client, base, operator, db);
        testPeerOperatorMuteAllowed(client, base, operator, db);
        testSuperAdminCanModifyAnyMute(client, base, admin, operator, db);

        try (Connection conn = db.open()) {
          check(LiveGmOperator.verifyAuditChain(conn), "全部操作后审计 SHA-256 哈希链必须保持完整");
        }
      }
    } finally {
      deleteTree(dir);
    }
    System.out.println("L126MuteHierarchyTest PASS assertions=" + assertions);
  }

  private static void seedCharacters(Database db) throws Exception {
    try (Connection conn = db.open()) {
      AdminSupport.update(
          conn,
          "INSERT INTO account(id,login,cash_point) "
              + "VALUES(1,'p1',0),(2,'p2',0),(3,'p3',0),(4,'p4',0),"
              + "(5,'p5',0),(6,'p6',0),(7,'p7',0),(8,'p8',0),(9,'p9',0)");
      AdminSupport.update(
          conn,
          "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
              + "VALUES(101,1,0,'Victim101',30,1,0,1000),"
              + "(102,2,0,'Victim102',30,1,0,1000),"
              + "(103,3,0,'Victim103',30,1,0,1000),"
              + "(104,4,0,'Victim104',30,1,0,1000),"
              + "(105,5,0,'Victim105',30,1,0,1000),"
              + "(106,6,0,'Victim106',30,1,0,1000),"
              + "(107,7,0,'Victim107',30,1,0,1000),"
              + "(108,8,0,'Victim108',30,1,0,1000),"
              + "(109,9,0,'Victim109',30,1,0,1000)");
    }
  }

  private static void testSuperAdminMuteBlockedForOperator(
      HttpClient client, String base, HttpSession admin, HttpSession operator, Database db)
      throws Exception {
    HttpResponse<String> muteRes = mute(client, base, admin, 101L, 86400L);
    check(muteRes.statusCode() == 200, "SUPER_ADMIN 禁言应返回 200");
    MuteRow initial = readMuteRow(db, 101L);
    check(initial.present() && "admin".equals(initial.updatedBy()), "初始禁言归因应为 admin");
    check(ServerTuning.silenced(db, 101L), "SUPER_ADMIN 禁言后 ServerTuning.silenced 应为 true");

    long deniedBefore = countMuteDenied(db, "char:101");
    HttpResponse<String> unmuteAttempt = mute(client, base, operator, 101L, 0L);
    check(
        unmuteAttempt.statusCode() == 403,
        "GM_OPERATOR 请求 seconds=0 解除 SUPER_ADMIN 禁言必须返回 403, got=" + unmuteAttempt.statusCode());
    MuteRow afterUnmute = readMuteRow(db, 101L);
    check(
        afterUnmute.present()
            && afterUnmute.muteUntil() == initial.muteUntil()
            && "admin".equals(afterUnmute.updatedBy()),
        "越权解禁被拒后 DB 中 mute_until 与 updated_by 必须保持不变");
    check(ServerTuning.silenced(db, 101L), "越权解禁被拒后 ServerTuning.silenced 必须仍为 true");
    check(
        countMuteDenied(db, "char:101") == deniedBefore + 1,
        "越权解禁必须写入 1 条 mute_denied(protected_mute_issuer) 审计");

    long deniedBeforeShorten = countMuteDenied(db, "char:101");
    HttpResponse<String> shortenAttempt = mute(client, base, operator, 101L, 5L);
    check(
        shortenAttempt.statusCode() == 403,
        "GM_OPERATOR 请求更短时长(5s)缩短 SUPER_ADMIN 禁言必须返回 403, got=" + shortenAttempt.statusCode());
    MuteRow afterShorten = readMuteRow(db, 101L);
    check(
        afterShorten.present()
            && afterShorten.muteUntil() == initial.muteUntil()
            && "admin".equals(afterShorten.updatedBy()),
        "越权缩短被拒后 DB 中 mute_until 与 updated_by 必须保持不变");
    check(ServerTuning.silenced(db, 101L), "越权缩短被拒后 ServerTuning.silenced 必须仍为 true");
    check(
        countMuteDenied(db, "char:101") == deniedBeforeShorten + 1,
        "越权缩短必须写入 1 条 mute_denied(protected_mute_issuer) 审计");
  }

  private static void testSuperAdminMuteExtensionPreservesAttribution(
      HttpClient client, String base, HttpSession admin, HttpSession operator, Database db)
      throws Exception {
    HttpResponse<String> muteRes = mute(client, base, admin, 102L, 3600L);
    check(muteRes.statusCode() == 200, "SUPER_ADMIN 对 char:102 施加 3600s 禁言应返回 200");
    MuteRow initial = readMuteRow(db, 102L);
    check("admin".equals(initial.updatedBy()), "char:102 初始禁言归因应为 admin");

    HttpResponse<String> extendRes = mute(client, base, operator, 102L, 86400L);
    check(extendRes.statusCode() == 200, "GM_OPERATOR 严格延长高权限禁言应返回 200");
    MuteRow extended = readMuteRow(db, 102L);
    check(extended.muteUntil() > initial.muteUntil(), "延长后 mute_until 必须大于原截止时间");
    check(
        "admin".equals(extended.updatedBy()),
        "延长高权限禁言后 updated_by 必须保留原签发者 admin 防止降级覆写, got=" + extended.updatedBy());

    long deniedBefore = countMuteDenied(db, "char:102");
    HttpResponse<String> followUpUnmute = mute(client, base, operator, 102L, 0L);
    check(
        followUpUnmute.statusCode() == 403,
        "延长后 GM_OPERATOR 二次尝试解禁必须仍返回 403, got=" + followUpUnmute.statusCode());
    check(
        countMuteDenied(db, "char:102") == deniedBefore + 1,
        "二次越权解禁必须记录 mute_denied 审计");
    check(ServerTuning.silenced(db, 102L), "二次越权解禁被拒后 ServerTuning.silenced 必须仍为 true");
  }

  private static void testProtectedSystemAndFailClosedIssuers(
      HttpClient client, String base, HttpSession admin, HttpSession operator, Database db)
      throws Exception {
    LiveGmOperator.grantGmRole(db, "sa_extra", "SUPER_ADMIN", "admin");
    String[] protectedIssuers = {"system", "fairplay-engine", "sa_extra", "", "unknown_actor"};
    for (int i = 0; i < protectedIssuers.length; i++) {
      String issuer = protectedIssuers[i];
      long charId = 105L + i;
      String target = "char:" + charId;
      long futureUntil = AdminSupport.now() + 7200L;
      upsertMuteRow(db, charId, futureUntil, issuer);

      long deniedBefore = countMuteDenied(db, target);
      HttpResponse<String> unmuteRes = mute(client, base, operator, charId, 0L);
      check(
          unmuteRes.statusCode() == 403,
          "签发者 '" + issuer + "' 的生效禁言不得被 GM_OPERATOR 解禁, got=" + unmuteRes.statusCode());
      HttpResponse<String> shortenRes = mute(client, base, operator, charId, 10L);
      check(
          shortenRes.statusCode() == 403,
          "签发者 '" + issuer + "' 的生效禁言不得被 GM_OPERATOR 缩短, got=" + shortenRes.statusCode());

      MuteRow unchanged = readMuteRow(db, charId);
      check(
          unchanged.present()
              && unchanged.muteUntil() == futureUntil
              && issuer.equals(unchanged.updatedBy()),
          "签发者 '" + issuer + "' 被越权操作后数据库记录必须原样不变");
      check(
          countMuteDenied(db, target) == deniedBefore + 2,
          "签发者 '" + issuer + "' 的 2 次越权请求必须写入 2 条 mute_denied 审计");

      HttpResponse<String> adminClear = mute(client, base, admin, charId, 0L);
      check(adminClear.statusCode() == 200, "SUPER_ADMIN 应可解除签发者 '" + issuer + "' 的禁言");
    }
  }

  private static void testExpiredHighPrivilegeMuteUnblocked(
      HttpClient client, String base, HttpSession operator, Database db) throws Exception {
    long expiredUntil = AdminSupport.now() - 60L;
    upsertMuteRow(db, 103L, expiredUntil, "admin");

    HttpResponse<String> remuteRes = mute(client, base, operator, 103L, 600L);
    check(remuteRes.statusCode() == 200, "既有高权限禁言已自然过期后，GM_OPERATOR 应可重新施加禁言");
    MuteRow updated = readMuteRow(db, 103L);
    check(
        updated.present() && "operator".equals(updated.updatedBy()),
        "过期后由 GM_OPERATOR 重新施加禁言时 updated_by 应更新为 operator");

    upsertMuteRow(db, 103L, expiredUntil, "system");
    HttpResponse<String> clearExpired = mute(client, base, operator, 103L, 0L);
    check(clearExpired.statusCode() == 200, "既有系统禁言已过期后，GM_OPERATOR 应可清理过期行");
    check(!readMuteRow(db, 103L).present(), "清理过期禁言行后记录应已删除");
  }

  private static void testPeerOperatorMuteAllowed(
      HttpClient client, String base, HttpSession operator, Database db) throws Exception {
    // 1. 自己签发的禁言可缩短、可解除
    HttpResponse<String> selfMute = mute(client, base, operator, 104L, 3600L);
    check(selfMute.statusCode() == 200, "GM_OPERATOR 自行施加禁言应返回 200");
    HttpResponse<String> selfShorten = mute(client, base, operator, 104L, 30L);
    check(selfShorten.statusCode() == 200, "GM_OPERATOR 应可缩短自己签发的禁言");
    HttpResponse<String> selfUnmute = mute(client, base, operator, 104L, 0L);
    check(selfUnmute.statusCode() == 200, "GM_OPERATOR 应可解除自己签发的禁言");
    check(!readMuteRow(db, 104L).present(), "解除自己签发的禁言后记录应删除");
    check(!ServerTuning.silenced(db, 104L), "解除禁言后 ServerTuning.silenced 应为 false");

    // 2. 其他 GM_OPERATOR 签发的禁言也可缩短、可解除
    LiveGmOperator.grantGmRole(db, "gm_peer", "GM_OPERATOR", "admin");
    upsertMuteRow(db, 104L, AdminSupport.now() + 7200L, "gm_peer");
    HttpResponse<String> peerShorten = mute(client, base, operator, 104L, 60L);
    check(peerShorten.statusCode() == 200, "GM_OPERATOR 应可缩短同级 GM_OPERATOR 签发的禁言");
    check("operator".equals(readMuteRow(db, 104L).updatedBy()), "修改同级禁言后 updated_by 应更新为 operator");
    HttpResponse<String> peerUnmute = mute(client, base, operator, 104L, 0L);
    check(peerUnmute.statusCode() == 200, "GM_OPERATOR 应可解除同级 GM_OPERATOR 签发的禁言");
    check(!readMuteRow(db, 104L).present(), "解除同级禁言后记录应删除");
  }

  private static void testSuperAdminCanModifyAnyMute(
      HttpClient client, String base, HttpSession admin, HttpSession operator, Database db)
      throws Exception {
    // 1. SUPER_ADMIN 缩短并解除自己施加的禁言（char:101 当前为 86400s）
    MuteRow before = readMuteRow(db, 101L);
    HttpResponse<String> shortenRes = mute(client, base, admin, 101L, 60L);
    check(shortenRes.statusCode() == 200, "SUPER_ADMIN 应可缩短既有高权限禁言");
    MuteRow shortened = readMuteRow(db, 101L);
    check(shortened.muteUntil() < before.muteUntil(), "SUPER_ADMIN 缩短后 mute_until 应小于原值");
    HttpResponse<String> unmuteRes = mute(client, base, admin, 101L, 0L);
    check(unmuteRes.statusCode() == 200, "SUPER_ADMIN 应可解除既有高权限禁言");
    check(!readMuteRow(db, 101L).present(), "SUPER_ADMIN 解禁后 DB 记录应删除");
    check(!ServerTuning.silenced(db, 101L), "SUPER_ADMIN 解禁后 ServerTuning.silenced 应为 false");

    // 2. SUPER_ADMIN 解除 GM_OPERATOR 施加的禁言
    HttpResponse<String> opMute = mute(client, base, operator, 104L, 1800L);
    check(opMute.statusCode() == 200, "GM_OPERATOR 施加禁言应返回 200");
    HttpResponse<String> adminUnmuteOp = mute(client, base, admin, 104L, 0L);
    check(adminUnmuteOp.statusCode() == 200, "SUPER_ADMIN 应可解除 GM_OPERATOR 签发的禁言");
    check(!readMuteRow(db, 104L).present(), "SUPER_ADMIN 解除操作员禁言后 DB 记录应删除");
  }

  private static HttpSession login(
      HttpClient client, String base, String user, String password) throws Exception {
    HttpResponse<String> res =
        post(client, base + "/api/login", null, null, form("user", user, "password", password));
    check(res.statusCode() == 200, "登录 " + user + " 应返回 200, got=" + res.statusCode());
    String cookie = extractCookie(res);
    String csrf = extractJsonString(res.body(), "csrf");
    check(cookie != null && !cookie.isEmpty() && csrf != null, "登录 " + user + " 应返回 Cookie 与 CSRF");
    return new HttpSession(cookie, csrf);
  }

  private static HttpResponse<String> mute(
      HttpClient client, String base, HttpSession session, long charId, long seconds)
      throws Exception {
    return post(
        client,
        base + "/api/gm",
        session.cookie(),
        session.csrf(),
        form("action", "mute", "id", String.valueOf(charId), "seconds", String.valueOf(seconds)));
  }

  private static MuteRow readMuteRow(Database db, long charId) throws Exception {
    try (Connection conn = db.open()) {
      var list =
          AdminSupport.rows(
              conn, "SELECT mute_until, updated_by FROM p9_character_mutes WHERE character_id=?", charId);
      if (list.isEmpty()) {
        return new MuteRow(false, 0L, "");
      }
      var row = list.getFirst();
      long until = ((Number) row.get("mute_until")).longValue();
      Object rawBy = row.get("updated_by");
      return new MuteRow(true, until, rawBy == null ? "" : String.valueOf(rawBy));
    }
  }

  private static void upsertMuteRow(Database db, long charId, long until, String updatedBy)
      throws Exception {
    try (Connection conn = db.open()) {
      AdminSupport.update(
          conn,
          "INSERT INTO p9_character_mutes(character_id,mute_until,updated_at,updated_by) "
              + "VALUES(?,?,?,?) ON CONFLICT(character_id) DO UPDATE SET "
              + "mute_until=excluded.mute_until,updated_at=excluded.updated_at,"
              + "updated_by=excluded.updated_by",
          charId,
          until,
          AdminSupport.now(),
          updatedBy);
    }
  }

  private static long countMuteDenied(Database db, String target) throws Exception {
    try (Connection conn = db.open()) {
      return AdminSupport.scalar(
          conn,
          "SELECT COUNT(*) FROM p9_admin_audit_log "
              + "WHERE action='mute_denied' AND target=? AND after_json LIKE '%protected_mute_issuer%'",
          target);
    }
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

  private static String extractCookie(HttpResponse<String> res) {
    for (String header : res.headers().allValues("Set-Cookie")) {
      int semi = header.indexOf(';');
      String pair = semi >= 0 ? header.substring(0, semi) : header;
      if (!pair.isBlank()) {
        return pair;
      }
    }
    return null;
  }

  private static String extractJsonString(String json, String key) {
    Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
    return m.find() ? m.group(1) : null;
  }

  private static void deleteTree(Path root) throws Exception {
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    }
  }
}
