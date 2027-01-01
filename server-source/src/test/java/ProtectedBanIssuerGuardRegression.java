// 【模块职责】验证非超管复封受保护签发者在生效封禁时被事务前置校验拒绝，并验证合法复封与限流审计兼容。
// 【上游入口与下游输出】独立回归主类驱动 AdminControlPlane、LiveGmOperator 与 FairPlayBanStore 验证封禁权限边界。
// 【线程模型与不变量】每个用例使用独立临时 SQLite 库，结束前释放控制面与连接资源，不修改生产数据。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更封禁或签发者守卫后编译并运行本类，全部断言通过后输出 PASS。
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
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class ProtectedBanIssuerGuardRegression {
  private static int assertions;

  private record WebSession(String cookie, String csrf) {}

  private static void ok(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p9-protected-ban-issuer-");
    try {
      verifySuperAdminAndSystemBanRebanDeniedAcrossTargets(dir);
      verifyMultiActiveRowsFailClosedAndIpEquivalents(dir);
      verifyAllowedRebansAndAuditThrottle(dir);
    } finally {
      cleanDir(dir);
    }
    System.out.println("PASS ProtectedBanIssuerGuardRegression assertions=" + assertions);
  }

  private static void verifySuperAdminAndSystemBanRebanDeniedAcrossTargets(Path dir)
      throws Exception {
    Path dbFile = dir.resolve("protected-issuers.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      var sessions = new SessionManager();
      var secrets =
          Map.of(
              "admin", "Adm1n-Strong#2026!BanGuard".toCharArray(),
              "operator", "Oper-Strong#2026!BanGuard".toCharArray());
      try (var plane = new AdminControlPlane(db, sessions, 0, secrets, true)) {
        String base = "http://127.0.0.1:" + plane.port();
        var client = HttpClient.newHttpClient();
        var adminWeb = login(client, base, "admin", "Adm1n-Strong#2026!BanGuard");
        var opWeb = login(client, base, "operator", "Oper-Strong#2026!BanGuard");

        // 1. SUPER_ADMIN 临时封禁 ACCOUNT / CHARACTER / IP 3600s 后，GM_OPERATOR 复封 7200s 或永久(0)均被 403 拒绝
        String[][] targets = {
          {"ACCOUNT", "victim_acct"},
          {"CHARACTER", "9001"},
          {"IP", "198.51.100.77"}
        };
        for (String[] target : targets) {
          String type = target[0];
          String value = target[1];
          var saBan =
              postGm(
                  client,
                  base,
                  adminWeb,
                  form(
                      "action", "ban",
                      "target_type", type,
                      "target_value", value,
                      "duration", "3600",
                      "reason", "超管临时封禁"));
          ok(saBan.statusCode() == 200, "SUPER_ADMIN 封禁 " + type + " 成功");
          long banId = extractJsonLong(saBan.body(), "banId");
          Map<String, Object> beforeRow = loadBanRow(db, banId);
          ok("admin".equals(beforeRow.get("actor")), type + " 原签发者为 admin");

          // 挂一个在线会话以验证被拒复封不触发额外踢人
          var ch = remoteChannel(InetSocketAddress.createUnresolved("198.51.100.77", 41001));
          var victimSession = new Session(sessions.nextId(), ch, Stage.GAME);
          victimSession.account("victim_acct");
          victimSession.characterId(9001);
          sessions.add(victimSession);
          try {
            var opExtend =
                postGm(
                    client,
                    base,
                    opWeb,
                    form(
                        "action", "ban",
                        "target_type", type,
                        "target_value", value,
                        "duration", "7200",
                        "reason", "尝试延长劫持"));
            ok(opExtend.statusCode() == 403, "GM_OPERATOR 复封 7200s 被 403 拒绝: " + type);

            var opPerm =
                postGm(
                    client,
                    base,
                    opWeb,
                    form(
                        "action", "ban",
                        "target_type", type,
                        "target_value", value,
                        "duration", "0",
                        "reason", "尝试永久劫持"));
            ok(opPerm.statusCode() == 403, "GM_OPERATOR 复封永久(0) 被 403 拒绝: " + type);
            ok(!victimSession.isRevoked(), "被拒复封不得踢出在线会话: " + type);
          } finally {
            sessions.remove(victimSession);
            ch.finishAndReleaseAll();
          }

          Map<String, Object> afterRow = loadBanRow(db, banId);
          ok("admin".equals(afterRow.get("actor")), type + " 复封被拒后 actor 仍为 admin");
          ok(
              beforeRow.get("expires_at").equals(afterRow.get("expires_at")),
              type + " 复封被拒后 expires_at 保持不变");
          ok(
              beforeRow.get("reason").equals(afterRow.get("reason")),
              type + " 复封被拒后 reason 保持不变");

          // 随后 GM_OPERATOR 尝试 unban 仍必须被 403 拒绝
          var opUnban =
              postGm(
                  client,
                  base,
                  opWeb,
                  form("action", "unban", "ban_id", Long.toString(banId)));
          ok(opUnban.statusCode() == 403, "GM_OPERATOR 随后解封仍被 403 拒绝: " + type);
        }

        // 2. fairplay-engine、system 与自定义 SUPER_ADMIN 签发的临时/永久封禁，GM_OPERATOR 复封同样被 403 拒绝
        LiveGmOperator.grantGmRole(db, "chief_sa", "SUPER_ADMIN", "admin");
        Object[][] systemCases = {
          {"ACCOUNT", "fp_temp_acct", 1800L, "fairplay-engine", "fairplay:SPEED"},
          {"ACCOUNT", "fp_perm_acct", 0L, "fairplay-engine", "fairplay:AUTO_SUSPEND"},
          {"CHARACTER", "9102", 1800L, "system", "system:TEMP"},
          {"IP", "198.51.100.88", 0L, "system", "system:PERM"},
          {"ACCOUNT", "custom_sa_acct", 3600L, "Chief_SA", "custom_sa:TEMP"}
        };
        for (Object[] sc : systemCases) {
          String type = (String) sc[0];
          String value = (String) sc[1];
          long duration = (Long) sc[2];
          String issuer = (String) sc[3];
          String reason = (String) sc[4];
          long banId = insertDirectBan(db, type, value, duration, reason, issuer);
          Map<String, Object> beforeRow = loadBanRow(db, banId);

          var opAttempt =
              postGm(
                  client,
                  base,
                  opWeb,
                  form(
                      "action", "ban",
                      "target_type", type,
                      "target_value", value,
                      "duration", "86400",
                      "reason", "越权复封"));
          ok(
              opAttempt.statusCode() == 403,
              "GM_OPERATOR 复封 " + issuer + " 封禁被 403 拒绝: " + type + ":" + value);

          Map<String, Object> afterRow = loadBanRow(db, banId);
          ok(issuer.equals(afterRow.get("actor")), issuer + " 封禁 actor 保持不变");
          ok(
              beforeRow.get("expires_at").equals(afterRow.get("expires_at")),
              issuer + " 封禁 expires_at 保持不变");
          ok(
              beforeRow.get("reason").equals(afterRow.get("reason")),
              issuer + " 封禁 reason 保持不变");
        }

        try (var conn = db.open()) {
          ok(LiveGmOperator.verifyAuditChain(conn), "受保护签发者拒绝场景审计链完整");
        }
      }
    }
  }

  private static void verifyMultiActiveRowsFailClosedAndIpEquivalents(Path dir) throws Exception {
    Path dbFile = dir.resolve("multi-and-ip.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      var sessions = new SessionManager();
      var secrets =
          Map.of(
              "admin", "Adm1n-Strong#2026!Multi".toCharArray(),
              "operator", "Oper-Strong#2026!Multi".toCharArray());
      try (var plane = new AdminControlPlane(db, sessions, 0, secrets, true)) {
        String base = "http://127.0.0.1:" + plane.port();
        var client = HttpClient.newHttpClient();
        var opWeb = login(client, base, "operator", "Oper-Strong#2026!Multi");

        // 1. 同目标存在两条 active=1 未过期记录（一条 fairplay-engine，一条 operator），必须 fail-closed 拒绝
        try (var conn = db.open()) {
          FairPlayBanStore.ensureSchema(conn);
          long now = AdminSupport.now();
          AdminSupport.update(
              conn,
              "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active) "
                  + "VALUES(?,?,?,?,?,?,1)",
              now,
              now + 3600L,
              "ACCOUNT",
              "dual_victim",
              "fairplay:FIRST",
              "fairplay-engine");
          AdminSupport.update(
              conn,
              "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active) "
                  + "VALUES(?,?,?,?,?,?,1)",
              now,
              now + 1800L,
              "ACCOUNT",
              "dual_victim",
              "operator:SECOND",
              "operator");
        }
        var dualRes =
            postGm(
                client,
                base,
                opWeb,
                form(
                    "action", "ban",
                    "target_type", "ACCOUNT",
                    "target_value", "DUAL_VICTIM",
                    "duration", "9000",
                    "reason", "绕过并存记录"));
        ok(dualRes.statusCode() == 403, "多条在生效记录含受保护签发者时 fail-closed 拒绝 403");

        // 2. IPv4 与 IPv4-mapped IPv6、压缩/展开 IPv6 等价形式互查均拒绝
        long ipv4BanId = insertDirectBan(db, "IP", "203.0.113.45", 3600L, "admin:v4", "admin");
        var mappedAttempt =
            postGm(
                client,
                base,
                opWeb,
                form(
                    "action", "ban",
                    "target_type", "IP",
                    "target_value", "::ffff:203.0.113.45",
                    "duration", "7200",
                    "reason", "IPv4映射绕过"));
        ok(mappedAttempt.statusCode() == 403, "IPv4-mapped IPv6 复封超管 IPv4 封禁被 403 拒绝");
        ok("admin".equals(loadBanRow(db, ipv4BanId).get("actor")), "IPv4 封禁 actor 仍为 admin");

        long v6BanId =
            insertDirectBan(db, "IP", "2001:db8::9", 3600L, "fairplay:v6", "fairplay-engine");
        var expandedV6Attempt =
            postGm(
                client,
                base,
                opWeb,
                form(
                    "action", "ban",
                    "target_type", "IP",
                    "target_value", "2001:0db8:0:0:0:0:0:9",
                    "duration", "7200",
                    "reason", "IPv6展开绕过"));
        ok(expandedV6Attempt.statusCode() == 403, "展开 IPv6 复封反作弊压缩 IPv6 封禁被 403 拒绝");
        ok(
            "fairplay-engine".equals(loadBanRow(db, v6BanId).get("actor")),
            "IPv6 封禁 actor 仍为 fairplay-engine");

        // 3. 历史已过期的超管封禁不阻塞 GM_OPERATOR 新封禁
        try (var conn = db.open()) {
          long now = AdminSupport.now();
          AdminSupport.update(
              conn,
              "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active) "
                  + "VALUES(?,?,?,?,?,?,1)",
              now - 7200L,
              now - 60L,
              "ACCOUNT",
              "expired_sa_target",
              "admin:old",
              "admin");
        }
        var expiredTargetBan =
            postGm(
                client,
                base,
                opWeb,
                form(
                    "action", "ban",
                    "target_type", "ACCOUNT",
                    "target_value", "expired_sa_target",
                    "duration", "1200",
                    "reason", "过期后合法封禁"));
        ok(expiredTargetBan.statusCode() == 200, "超管封禁已过期后 GM_OPERATOR 可正常封禁");

        try (var conn = db.open()) {
          ok(LiveGmOperator.verifyAuditChain(conn), "并存与 IP 等价场景审计链完整");
        }
      }
    }
  }

  private static void verifyAllowedRebansAndAuditThrottle(Path dir) throws Exception {
    Path dbFile = dir.resolve("allowed-and-throttle.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      var sessions = new SessionManager();
      var secrets =
          Map.of(
              "admin", "Adm1n-Strong#2026!Allow".toCharArray(),
              "operator", "Oper-Strong#2026!Allow".toCharArray());
      try (var plane = new AdminControlPlane(db, sessions, 0, secrets, true)) {
        String base = "http://127.0.0.1:" + plane.port();
        var client = HttpClient.newHttpClient();
        var adminWeb = login(client, base, "admin", "Adm1n-Strong#2026!Allow");
        var opWeb = login(client, base, "operator", "Oper-Strong#2026!Allow");

        // 1. GM_OPERATOR 复封自身签发与其他 GM_OPERATOR 签发的封禁正常成功
        LiveGmOperator.grantGmRole(db, "gm_peer", "GM_OPERATOR", "admin");
        long peerBanId =
            insertDirectBan(db, "ACCOUNT", "peer_victim", 1800L, "peer:initial", "gm_peer");
        var peerReban =
            postGm(
                client,
                base,
                opWeb,
                form(
                    "action", "ban",
                    "target_type", "ACCOUNT",
                    "target_value", "peer_victim",
                    "duration", "3600",
                    "reason", "同级GM延长"));
        ok(peerReban.statusCode() == 200, "GM_OPERATOR 复封其他 GM_OPERATOR 签发的封禁成功");
        ok(
            "operator".equals(loadBanRow(db, peerBanId).get("actor")),
            "合法复封普通 GM 封禁可正常更新记录");

        var selfBan =
            postGm(
                client,
                base,
                opWeb,
                form(
                    "action", "ban",
                    "target_type", "CHARACTER",
                    "target_value", "9303",
                    "duration", "1200",
                    "reason", "初次封禁"));
        ok(selfBan.statusCode() == 200, "GM_OPERATOR 初次封禁角色成功");
        var selfExtend =
            postGm(
                client,
                base,
                opWeb,
                form(
                    "action", "ban",
                    "target_type", "CHARACTER",
                    "target_value", "9303",
                    "duration", "3600",
                    "reason", "自身延长"));
        ok(selfExtend.statusCode() == 200, "GM_OPERATOR 复封自身签发封禁成功");

        // 2. SUPER_ADMIN 复封 fairplay-engine / system 签发的封禁仍正常成功
        long fpBanId =
            insertDirectBan(db, "ACCOUNT", "sa_override_victim", 1800L, "fairplay:temp", "fairplay-engine");
        var saOverride =
            postGm(
                client,
                base,
                adminWeb,
                form(
                    "action", "ban",
                    "target_type", "ACCOUNT",
                    "target_value", "sa_override_victim",
                    "duration", "7200",
                    "reason", "超管延长反作弊封禁"));
        ok(saOverride.statusCode() == 200, "SUPER_ADMIN 复封 fairplay-engine 封禁正常成功");
        ok(
            "admin".equals(loadBanRow(db, fpBanId).get("actor")),
            "SUPER_ADMIN 复封后记录正常更新为 admin");

        // 3. 被拒复封走限流审计（含 protected_ban_issuer 与 issuer），不线性放大审计落库
        insertDirectBan(db, "ACCOUNT", "throttle_victim", 3600L, "fairplay:throttle", "fairplay-engine");
        for (int i = 0; i < 15; i++) {
          var res =
              postGm(
                  client,
                  base,
                  opWeb,
                  form(
                      "action", "ban",
                      "target_type", "ACCOUNT",
                      "target_value", "throttle_victim",
                      "duration", "7200",
                      "reason", "高频越权重试"));
          ok(res.statusCode() == 403, "高频越权复封第 " + i + " 次返回 403");
        }
        try (var conn = db.open()) {
          var deniedRows =
              AdminSupport.rows(
                  conn,
                  "SELECT after_json FROM p9_admin_audit_log "
                      + "WHERE action='ban_denied' AND actor='operator' AND target='ACCOUNT:throttle_victim'");
          ok(
              !deniedRows.isEmpty() && deniedRows.size() < 15,
              "ban_denied 经 DeniedAuditThrottle 限流，实际落库=" + deniedRows.size());
          String afterJson = String.valueOf(deniedRows.getFirst().get("after_json"));
          ok(
              afterJson.contains("protected_ban_issuer")
                  && afterJson.contains("fairplay-engine"),
              "ban_denied 审计包含 protected_ban_issuer 与原签发者摘要: " + afterJson);
          ok(LiveGmOperator.verifyAuditChain(conn), "合法复封与限流审计场景审计链完整");
        }
      }
    }
  }

  private static long insertDirectBan(
      Database db,
      String targetType,
      String targetValue,
      long durationSeconds,
      String reason,
      String actor)
      throws Exception {
    try (var conn = db.open()) {
      return FairPlayBanStore.ban(conn, targetType, targetValue, durationSeconds, reason, actor);
    }
  }

  private static Map<String, Object> loadBanRow(Database db, long banId) throws Exception {
    try (var conn = db.open()) {
      var rows =
          AdminSupport.rows(
              conn,
              "SELECT id, expires_at, target_type, target_value, reason, actor, active "
                  + "FROM p9_fairplay_bans WHERE id=?",
              banId);
      ok(rows.size() == 1, "查询封禁记录存在 banId=" + banId);
      return rows.getFirst();
    }
  }

  private static WebSession login(HttpClient client, String base, String user, String pass)
      throws Exception {
    var res =
        post(client, base + "/api/login", null, null, form("user", user, "password", pass));
    ok(res.statusCode() == 200, "登录成功 user=" + user);
    String sc = res.headers().firstValue("Set-Cookie").orElse("");
    int semi = sc.indexOf(';');
    String cookie = semi > 0 ? sc.substring(0, semi) : sc;
    String csrf = extractJsonString(res.body(), "csrf");
    ok(cookie != null && !cookie.isEmpty() && csrf != null && !csrf.isEmpty(), "已签发 Cookie 与 CSRF");
    return new WebSession(cookie, csrf);
  }

  private static HttpResponse<String> postGm(
      HttpClient client, String base, WebSession session, String body) throws Exception {
    return post(client, base + "/api/gm", session.cookie(), session.csrf(), body);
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

  private static EmbeddedChannel remoteChannel(SocketAddress remote) {
    return new EmbeddedChannel() {
      @Override
      protected SocketAddress remoteAddress0() {
        return remote;
      }
    };
  }

  private static void cleanDir(Path dir) throws Exception {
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
    }
  }
}
