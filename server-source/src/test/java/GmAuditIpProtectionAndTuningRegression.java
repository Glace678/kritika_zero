// 【模块职责】验证游戏内审计闭环、超管多源 IP 保护与批写排空期调优基线单调性及内存/磁盘一致性。
// 【上游入口与下游输出】独立回归主类驱动 AdminControlPlane、LiveGmOperator 与 SqliteWriteBatchEngine 验证边界。
// 【线程模型与不变量】每个场景使用独立临时 SQLite 库，结束前释放控制面、批写引擎与通道资源。
// 【安全修改指南（供人类与轻量 AI 阅读）】按任务验收命令编译并运行本类，全部断言通过后输出 PASS。
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.admin.AdminSupport;
import org.jfzr.admin.LiveGmOperator;
import org.jfzr.admin.ServerTuning;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class GmAuditIpProtectionAndTuningRegression {
  private static int assertions;

  private static void ok(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p9-gm-audit-ip-tuning-");
    try {
      verifyInGameAuditAndControlCharSanitization(dir);
      verifyRecentAuditRoleRedaction(dir);
      verifyMultiSourceSuperAdminIpProtectionAndKickGuards(dir);
      verifyBatchDrainTuningMonotonicityAndMultiKeyConsistency(dir);
    } finally {
      cleanDir(dir);
    }
    System.out.println("PASS GmAuditIpProtectionAndTuningRegression assertions=" + assertions);
  }

  private static void verifyInGameAuditAndControlCharSanitization(Path dir) throws Exception {
    Path dbFile = dir.resolve("audit-sanitization.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      org.jfzr.data.EquipmentMigration.apply(db);
      var sessions = new SessionManager();
      var secrets =
          Map.of(
              "admin", "Adm1n-Strong#2026!AuditT".toCharArray(),
              "operator", "Oper-Strong#2026!AuditT".toCharArray());
      try (var plane = new AdminControlPlane(db, sessions, 0, secrets, true)) {
        String base = "http://127.0.0.1:" + plane.port();
        var client = HttpClient.newHttpClient();
        var adminSession = login(client, base, "admin", "Adm1n-Strong#2026!AuditT");

        // 1. /gm audit writes p9_admin_audit_log (action='gm_audit') and returns auditId
        LiveGmOperator.grantGmRole(db, "audit_gm", "GM_OPERATOR", "admin");
        Session gmSession = new Session(sessions.nextId(), null, Stage.GAME);
        gmSession.account("audit_gm");
        gmSession.characterId(101);

        var auditRes = LiveGmOperator.dispatchInGameGmCommand(gmSession, "/gm audit");
        ok(Boolean.TRUE.equals(auditRes.get("ok")), "/gm audit ok=true");
        ok("audit".equals(auditRes.get("action")), "/gm audit action=audit");
        ok(auditRes.containsKey("duplicateOids"), "/gm audit keeps duplicateOids");
        ok(auditRes.containsKey("telemetryStreams"), "/gm audit keeps telemetryStreams");
        ok(auditRes.containsKey("telemetryReviewStreams"), "/gm audit keeps telemetryReviewStreams");
        ok(auditRes.get("auditId") instanceof Number, "/gm audit returns numeric auditId");
        long auditId = ((Number) auditRes.get("auditId")).longValue();
        ok(auditId > 0, "/gm audit auditId > 0");

        try (var conn = db.open()) {
          var rows =
              AdminSupport.rows(
                  conn,
                  "SELECT actor, role, action, target, after_json FROM p9_admin_audit_log WHERE id=?",
                  auditId);
          ok(rows.size() == 1, "gm_audit row persisted with matching auditId");
          var row = rows.getFirst();
          ok("audit_gm".equals(row.get("actor")), "gm_audit actor recorded");
          ok("GM_OPERATOR".equals(row.get("role")), "gm_audit role recorded");
          ok("gm_audit".equals(row.get("action")), "gm_audit action recorded");
          ok("inventory_snapshot".equals(row.get("target")), "gm_audit target recorded");
          String afterJson = String.valueOf(row.get("after_json"));
          ok(
              afterJson.contains("duplicateOids")
                  && afterJson.contains("telemetryStreams")
                  && afterJson.contains("telemetryReviewStreams"),
              "gm_audit after_json contains summary metrics");
          ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after /gm audit");
        }

        // 2. banTarget rejects ISO control chars in reason (\r, \n, ANSI ESC, trailing CRLF)
        long bansBefore;
        try (var conn = db.open()) {
          bansBefore = AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_fairplay_bans");
        }
        List<String> badReasons =
            List.of("line1\nline2", "line1\r\nFAKE", "\u001b[31mred\u001b[0m", "trailing\r\n");
        for (String badReason : badReasons) {
          var res =
              post(
                  client,
                  base + "/api/gm",
                  adminSession.cookie(),
                  adminSession.csrf(),
                  form(
                      "action", "ban",
                      "target_type", "ACCOUNT",
                      "target_value", "ctrl_victim",
                      "duration", "600",
                      "reason", badReason));
          ok(
              res.statusCode() == 400,
              "banTarget rejects ISO control char reason status=" + res.statusCode());
        }
        try (var conn = db.open()) {
          ok(
              AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_fairplay_bans") == bansBefore,
              "rejected ban reasons write zero bans");
        }
        var goodBan =
            post(
                client,
                base + "/api/gm",
                adminSession.cookie(),
                adminSession.csrf(),
                form(
                    "action", "ban",
                    "target_type", "ACCOUNT",
                    "target_value", "clean_victim",
                    "duration", "600",
                    "reason", "合法封禁原因"));
        ok(goodBan.statusCode() == 200, "clean ban reason succeeds 200");

        // 3. recordDeniedGmAttempt sanitizes control chars in actor and falls back to anonymous
        Session dirtyAttacker = new Session(sessions.nextId(), null, Stage.GAME);
        dirtyAttacker.account("evil\r\n\u001b[31m_actor\t");
        dirtyAttacker.characterId(501);
        var deniedDirty = LiveGmOperator.dispatchInGameGmCommand(dirtyAttacker, "/gm status");
        ok(
            Boolean.FALSE.equals(deniedDirty.get("ok"))
                && "access_denied".equals(deniedDirty.get("error")),
            "dirty attacker denied");

        Session ctrlOnlyAttacker = new Session(sessions.nextId(), null, Stage.GAME);
        ctrlOnlyAttacker.account("\r\n\u001b\t");
        ctrlOnlyAttacker.characterId(502);
        var deniedCtrlOnly = LiveGmOperator.dispatchInGameGmCommand(ctrlOnlyAttacker, "/gm notice x");
        ok(
            Boolean.FALSE.equals(deniedCtrlOnly.get("ok"))
                && "access_denied".equals(deniedCtrlOnly.get("error")),
            "control-only attacker denied");

        try (var conn = db.open()) {
          var deniedRows =
              AdminSupport.rows(
                  conn,
                  "SELECT actor FROM p9_admin_audit_log WHERE action='gm_denied' ORDER BY id DESC LIMIT 2");
          ok(deniedRows.size() == 2, "two gm_denied rows recorded");
          String latestActor = String.valueOf(deniedRows.get(0).get("actor"));
          String priorActor = String.valueOf(deniedRows.get(1).get("actor"));
          ok("anonymous".equals(latestActor), "control-only actor falls back to anonymous");
          ok(
              priorActor.codePoints().noneMatch(Character::isISOControl)
                  && priorActor.equals("evil[31m_actor"),
              "dirty actor stripped of ISO control chars, got=" + priorActor);
          ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after denied actor sanitization");
        }
      }
    }
  }

  private static void verifyRecentAuditRoleRedaction(Path dir) throws Exception {
    Path dbFile = dir.resolve("recent-audit-redaction.db");
    try (Database db = new Database(dbFile.toString());
        SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 8, 2)) {
      db.applySchema();
      LiveGmOperator gm = new LiveGmOperator(db, new SessionManager(), sql);
      try {
        Object adminLogin = newLogin("admin", "SUPER_ADMIN", "127.0.0.1");
        Method exec =
            LiveGmOperator.class.getDeclaredMethod("execute", adminLogin.getClass(), Map.class);
        exec.setAccessible(true);
        Map<String, Object> rateRes =
            invokeExec(exec, gm, adminLogin, Map.of("action", "rates", "key", "gold", "value", "2.0"));
        String expectedToken = String.valueOf(rateRes.get("rollbackToken"));
        ok(expectedToken != null && !expectedToken.isEmpty(), "rates update issued rollbackToken");

        // Also seed a *_denied audit row with a non-empty rollback_token to cover the deniedOps SQL branch
        try (var conn = db.open()) {
          AdminSupport.update(
              conn,
              "INSERT INTO p9_admin_audit_log"
                  + "(at,actor,role,action,target,before_json,after_json,rollback_token,digest,previous) "
                  + "VALUES(?,?,?,?,?,?,?,?,?,?)",
              AdminSupport.now(),
              "op",
              "GM_OPERATOR",
              "kick_denied",
              "ip:127.0.0.1",
              "{}",
              "{}",
              "denied_secret_token_24ch",
              "d",
              "p");
        }

        Class<?> roleClass = Class.forName("org.jfzr.admin.AdminAuth$Role");
        @SuppressWarnings({"unchecked", "rawtypes"})
        Object superRole = Enum.valueOf((Class<Enum>) roleClass, "SUPER_ADMIN");
        @SuppressWarnings({"unchecked", "rawtypes"})
        Object operatorRole = Enum.valueOf((Class<Enum>) roleClass, "GM_OPERATOR");
        @SuppressWarnings({"unchecked", "rawtypes"})
        Object viewerRole = Enum.valueOf((Class<Enum>) roleClass, "VIEWER");
        Method recentAuditByRole = LiveGmOperator.class.getMethod("recentAudit", roleClass);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> superRows =
            (List<Map<String, Object>>) recentAuditByRole.invoke(gm, superRole);
        ok(superRows.size() >= 2, "SUPER_ADMIN recentAudit returns both real and denied audit rows");
        ok(
            superRows.stream().anyMatch(r -> expectedToken.equals(r.get("rollback_token"))),
            "SUPER_ADMIN recentAudit retains plaintext rollback_token for real op");
        ok(
            superRows.stream().anyMatch(r -> "denied_secret_token_24ch".equals(r.get("rollback_token"))),
            "SUPER_ADMIN recentAudit retains plaintext rollback_token for denied op");

        for (Object nonSuperRole : List.of(operatorRole, viewerRole)) {
          @SuppressWarnings("unchecked")
          List<Map<String, Object>> rows =
              (List<Map<String, Object>>) recentAuditByRole.invoke(gm, nonSuperRole);
          ok(rows.size() >= 2, nonSuperRole + " recentAudit returns both real and denied audit rows");
          for (Map<String, Object> row : rows) {
            ok(
                row.containsKey("rollback_token") && "".equals(row.get("rollback_token")),
                nonSuperRole + " recentAudit must redact rollback_token to empty string");
          }
        }
      } finally {
        gm.close();
      }
    }
  }

  private static void verifyMultiSourceSuperAdminIpProtectionAndKickGuards(Path dir)
      throws Exception {
    Path dbFile = dir.resolve("ip-protection.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      org.jfzr.data.EquipmentMigration.apply(db);
      var sessions = new SessionManager();
      var secrets =
          Map.of(
              "admin", "Adm1n-Strong#2026!IpProt".toCharArray(),
              "operator", "Oper-Strong#2026!IpProt".toCharArray());

      try (var plane = new AdminControlPlane(db, sessions, 0, secrets, true)) {
        String base = "http://127.0.0.1:" + plane.port();
        var client = HttpClient.newHttpClient();
        var adminWeb = login(client, base, "admin", "Adm1n-Strong#2026!IpProt");
        var opWeb = login(client, base, "operator", "Oper-Strong#2026!IpProt");

        // Web SUPER_ADMIN login records its address in p9_super_admin_ips
        try (var conn = db.open()) {
          long recordedWeb =
              AdminSupport.scalar(
                  conn,
                  "SELECT COUNT(*) FROM p9_super_admin_ips WHERE ip='127.0.0.1' AND account='admin'");
          ok(recordedWeb == 1, "SUPER_ADMIN web login recorded in p9_super_admin_ips");
        }

        // A. Unresolved InetSocketAddress on online SUPER_ADMIN game session is protected
        LiveGmOperator.grantGmRole(db, "sa_unresolved", "SUPER_ADMIN", "admin");
        var unresolvedCh = remoteChannel(InetSocketAddress.createUnresolved("198.51.100.21", 40001));
        var saUnresolved = new Session(sessions.nextId(), unresolvedCh, Stage.GAME);
        saUnresolved.account("sa_unresolved");
        saUnresolved.characterId(201);
        sessions.add(saUnresolved);
        try {
          var banUnresolved =
              post(
                  client,
                  base + "/api/gm",
                  opWeb.cookie(),
                  opWeb.csrf(),
                  form(
                      "action", "ban",
                      "target_type", "IP",
                      "target_value", "198.51.100.21",
                      "duration", "600"));
          ok(banUnresolved.statusCode() == 403, "operator cannot ban unresolved SUPER_ADMIN IP");
          var kickUnresolved =
              post(
                  client,
                  base + "/api/gm",
                  opWeb.cookie(),
                  opWeb.csrf(),
                  form("action", "kick", "target_type", "IP", "target_value", "::ffff:198.51.100.21"));
          ok(
              kickUnresolved.statusCode() == 403,
              "operator cannot kick unresolved SUPER_ADMIN IP via IPv4-mapped form");
          ok(!saUnresolved.isRevoked(), "unresolved SUPER_ADMIN session remains active");
        } finally {
          sessions.remove(saUnresolved);
          unresolvedCh.finishAndReleaseAll();
        }

        // B. Offline SUPER_ADMIN IP recorded via in-game command stays protected for 30 days
        LiveGmOperator.grantGmRole(db, "sa_offline", "SUPER_ADMIN", "admin");
        var offlineCh = remoteChannel(InetSocketAddress.createUnresolved("198.51.100.31", 40002));
        var saOffline = new Session(sessions.nextId(), offlineCh, Stage.GAME);
        saOffline.account("sa_offline");
        saOffline.characterId(202);
        sessions.add(saOffline);
        var statusRes = LiveGmOperator.dispatchInGameGmCommand(saOffline, "/gm status");
        ok(Boolean.TRUE.equals(statusRes.get("ok")), "in-game SUPER_ADMIN /gm status succeeds");
        sessions.remove(saOffline);
        offlineCh.finishAndReleaseAll();

        var banOffline =
            post(
                client,
                base + "/api/gm",
                opWeb.cookie(),
                opWeb.csrf(),
                form(
                    "action", "ban",
                    "target_type", "IP",
                    "target_value", "198.51.100.31",
                    "duration", "600"));
        ok(banOffline.statusCode() == 403, "operator cannot ban offline SUPER_ADMIN IP");
        var kickOffline =
            post(
                client,
                base + "/api/gm",
                opWeb.cookie(),
                opWeb.csrf(),
                form("action", "kick", "target_type", "IP", "target_value", "198.51.100.31"));
        ok(kickOffline.statusCode() == 403, "operator cannot kick offline SUPER_ADMIN IP");

        // After 30-day TTL expires, offline IP is no longer protected
        try (var conn = db.open()) {
          AdminSupport.update(
              conn,
              "UPDATE p9_super_admin_ips SET last_seen_at=? WHERE ip='198.51.100.31'",
              AdminSupport.now() - (31L * 86_400L));
        }
        var kickExpired =
            post(
                client,
                base + "/api/gm",
                opWeb.cookie(),
                opWeb.csrf(),
                form("action", "kick", "target_type", "IP", "target_value", "198.51.100.31"));
        ok(kickExpired.statusCode() == 200, "expired offline SUPER_ADMIN IP no longer blocks kick");

        // C. kickSession rejects reserved & invalid IPs and records kick_denied
        for (String badIp : List.of("127.0.0.1", "localhost", "0.0.0.0", "::1", "not-an-ip")) {
          var opKickBad =
              post(
                  client,
                  base + "/api/gm",
                  opWeb.cookie(),
                  opWeb.csrf(),
                  form("action", "kick", "target_type", "IP", "target_value", badIp));
          ok(opKickBad.statusCode() == 400, "operator kick reserved/invalid IP rejected 400: " + badIp);
          var adminKickBad =
              post(
                  client,
                  base + "/api/gm",
                  adminWeb.cookie(),
                  adminWeb.csrf(),
                  form("action", "kick", "target_type", "IP", "target_value", badIp));
          ok(
              adminKickBad.statusCode() == 400,
              "admin kick reserved/invalid IP rejected 400: " + badIp);
        }
        try (var conn = db.open()) {
          long kickDeniedCount =
              AdminSupport.scalar(
                  conn, "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action='kick_denied'");
          ok(kickDeniedCount >= 12, "kick_denied audit rows recorded for reserved & protected IPs");
          ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after IP protection checks");
        }
      }

      // D. Active Web SUPER_ADMIN session (AdminAuth) protects IP even without DB row or game session
      verifyActiveWebSuperAdminIpAndProtectedAwareKick(dir);
    }
  }

  private static void verifyActiveWebSuperAdminIpAndProtectedAwareKick(Path dir) throws Exception {
    Path dbFile = dir.resolve("web-ip-and-reconnect.db");
    try (Database db = new Database(dbFile.toString());
        SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 8, 2)) {
      db.applySchema();
      var sessions = new SessionManager();

      Class<?> adminAuthClass = Class.forName("org.jfzr.admin.AdminAuth");
      Constructor<?> authCtor = adminAuthClass.getDeclaredConstructor(Map.class);
      authCtor.setAccessible(true);
      Object adminAuth =
          authCtor.newInstance(
              Map.of(
                  "admin", "Adm1n-Strong#2026!WebIP".toCharArray(),
                  "operator", "Oper-Strong#2026!WebIP".toCharArray()));

      Method authLogin =
          adminAuthClass.getDeclaredMethod("login", String.class, String.class, char[].class);
      authLogin.setAccessible(true);
      Object issued =
          authLogin.invoke(adminAuth, "198.51.100.41", "admin", "Adm1n-Strong#2026!WebIP".toCharArray());
      Method tokenMethod = issued.getClass().getDeclaredMethod("token");
      tokenMethod.setAccessible(true);
      String adminToken = (String) tokenMethod.invoke(issued);

      Constructor<LiveGmOperator> gmCtor =
          LiveGmOperator.class.getDeclaredConstructor(
              Database.class,
              SessionManager.class,
              SqliteWriteBatchEngine.class,
              String.class,
              String.class,
              adminAuthClass);
      gmCtor.setAccessible(true);
      LiveGmOperator gm = gmCtor.newInstance(db, sessions, sql, "127.0.0.1", null, adminAuth);
      try {
        Object opLogin = newLogin("operator", "GM_OPERATOR", "127.0.0.1");
        Method exec =
            LiveGmOperator.class.getDeclaredMethod("execute", opLogin.getClass(), Map.class);
        exec.setAccessible(true);

        // Both ban and kick on active Web SUPER_ADMIN IP must be denied 403
        expectDenied(
            () ->
                exec.invoke(
                    gm,
                    opLogin,
                    Map.of(
                        "action", "ban",
                        "target_type", "IP",
                        "target_value", "198.51.100.41",
                        "duration", "600")),
            "ban active Web SUPER_ADMIN IP denied");
        expectDenied(
            () ->
                exec.invoke(
                    gm,
                    opLogin,
                    Map.of(
                        "action", "kick",
                        "target_type", "IP",
                        "target_value", "198.51.100.41")),
            "kick active Web SUPER_ADMIN IP denied");

        // Logout Web SUPER_ADMIN session -> IP is now kickable
        Method logout = adminAuthClass.getDeclaredMethod("logout", String.class);
        logout.setAccessible(true);
        logout.invoke(adminAuth, adminToken);
        @SuppressWarnings("unchecked")
        Map<String, Object> kickAfterLogout =
            (Map<String, Object>)
                exec.invoke(
                    gm,
                    opLogin,
                    Map.of("action", "kick", "target_type", "IP", "target_value", "198.51.100.41"));
        ok(Boolean.TRUE.equals(kickAfterLogout.get("ok")), "kick succeeds after Web SUPER_ADMIN logout");

        // Protected-aware kickNonProtectedIpSessions skips reconnected SUPER_ADMIN on shared IP
        LiveGmOperator.grantGmRole(db, "sa_reconnected", "SUPER_ADMIN", "admin");
        var chPlayer = remoteChannel(InetSocketAddress.createUnresolved("198.51.100.55", 40010));
        var chSuper = remoteChannel(InetSocketAddress.createUnresolved("198.51.100.55", 40011));
        var playerSession = new Session(sessions.nextId(), chPlayer, Stage.GAME);
        playerSession.account("normal_player");
        playerSession.characterId(301);
        var superSession = new Session(sessions.nextId(), chSuper, Stage.GAME);
        superSession.account("sa_reconnected");
        superSession.characterId(302);
        sessions.add(playerSession);
        sessions.add(superSession);
        try {
          Class<?> guardsClass = Class.forName("org.jfzr.admin.GmEnforcementGuards");
          Method kickSafe =
              guardsClass.getDeclaredMethod(
                  "kickNonProtectedIpSessions", SessionManager.class, String.class, Set.class);
          kickSafe.setAccessible(true);
          int kicked =
              (int)
                  kickSafe.invoke(
                      null, sessions, "198.51.100.55", Set.of("admin", "sa_reconnected"));
          ok(kicked == 1, "kickNonProtectedIpSessions kicks only normal player, got=" + kicked);
          ok(playerSession.isRevoked() && !chPlayer.isOpen(), "normal player session kicked");
          ok(!superSession.isRevoked() && chSuper.isOpen(), "reconnected SUPER_ADMIN session spared");
        } finally {
          sessions.remove(playerSession);
          sessions.remove(superSession);
          chPlayer.finishAndReleaseAll();
          chSuper.finishAndReleaseAll();
        }
      } finally {
        gm.close();
      }
    }
  }

  private static void verifyBatchDrainTuningMonotonicityAndMultiKeyConsistency(Path dir)
      throws Exception {
    // Part 1: Same-batch drain with adjacent threshold monotonicity violation
    Path monoDbFile = dir.resolve("tuning-mono-drain.db");
    try (Database db = new Database(monoDbFile.toString())) {
      db.applySchema();
      var sessions = new SessionManager();
      SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 10, 2);
      LiveGmOperator gm = new LiveGmOperator(db, sessions, sql);
      ExecutorService pool = Executors.newFixedThreadPool(3);
      try {
        Object adminLogin = newLogin("admin", "SUPER_ADMIN", "127.0.0.1");
        Method exec =
            LiveGmOperator.class.getDeclaredMethod("execute", adminLogin.getClass(), Map.class);
        exec.setAccessible(true);

        CountDownLatch blockerStarted = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);
        Future<Void> blocker =
            sql.submit(
                true,
                conn -> {
                  blockerStarted.countDown();
                  if (!releaseBlocker.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("blocker timeout");
                  }
                  return null;
                });
        ok(blockerStarted.await(5, TimeUnit.SECONDS), "batch blocker entered writer thread");

        Future<Map<String, Object>> lowerCorrect =
            pool.submit(
                () -> {
                  @SuppressWarnings("unchecked")
                  Map<String, Object> res =
                      (Map<String, Object>)
                          exec.invoke(
                              gm,
                              adminLogin,
                              Map.of("action", "rates", "key", "correct", "value", "40"));
                  return res;
                });
        awaitQueued(sql, 1);

        Future<Map<String, Object>> raiseObserve =
            pool.submit(
                () -> {
                  @SuppressWarnings("unchecked")
                  Map<String, Object> res =
                      (Map<String, Object>)
                          exec.invoke(
                              gm,
                              adminLogin,
                              Map.of("action", "rates", "key", "observe", "value", "45"));
                  return res;
                });
        awaitQueued(sql, 2);

        // Initiate shutdown drain so both queued rate updates execute in one combined transaction
        Future<Void> closer =
            pool.submit(
                () -> {
                  sql.close();
                  return null;
                });
        Thread.sleep(30);
        releaseBlocker.countDown();

        blocker.get(5, TimeUnit.SECONDS);
        Map<String, Object> firstRes = lowerCorrect.get(5, TimeUnit.SECONDS);
        ok(Boolean.TRUE.equals(firstRes.get("ok")), "first threshold update correct=40 committed");

        boolean secondRejected = false;
        try {
          raiseObserve.get(5, TimeUnit.SECONDS);
        } catch (Exception ex) {
          Throwable root = unwrap(ex);
          secondRejected =
              root instanceof IllegalArgumentException
                  && "threshold_order".equals(root.getMessage());
        }
        ok(
            secondRejected,
            "second threshold update observe=45 rejected with threshold_order in same batch");
        closer.get(5, TimeUnit.SECONDS);

        ok(Math.abs(ServerTuning.factor(db, "correct") - 40.0) < 1e-6, "memory correct=40");
        ok(Math.abs(ServerTuning.factor(db, "observe") - 30.0) < 1e-6, "memory observe=30");
        try (var conn = db.open()) {
          var rows =
              AdminSupport.rows(
                  conn, "SELECT key, value FROM p9_server_live_config WHERE key IN ('observe','correct')");
          ok(rows.size() == 1, "only valid correct=40 persisted in p9_server_live_config");
          ok(
              "correct".equals(rows.getFirst().get("key"))
                  && Math.abs(((Number) rows.getFirst().get("value")).doubleValue() - 40.0) < 1e-6,
              "DB persisted correct=40");
        }
      } finally {
        gm.close();
        pool.shutdownNow();
      }

      // Fresh startup on same DB loads persisted correct=40 without rejecting snapshot
      try (SqliteWriteBatchEngine restartedSql = new SqliteWriteBatchEngine(db, 10, 2)) {
        LiveGmOperator restartedGm = new LiveGmOperator(db, sessions, restartedSql);
        try {
          ok(
              Math.abs(ServerTuning.factor(db, "correct") - 40.0) < 1e-6
                  && Math.abs(ServerTuning.factor(db, "observe") - 30.0) < 1e-6,
              "restarted operator loads monotonic snapshot cleanly");
        } finally {
          restartedGm.close();
        }
      }
    }

    // Part 2: Same-batch drain with multi-key updates + rate rollback (no lost updates)
    Path multiDbFile = dir.resolve("tuning-multi-drain.db");
    try (Database db = new Database(multiDbFile.toString())) {
      db.applySchema();
      var sessions = new SessionManager();
      SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 10, 2);
      LiveGmOperator gm = new LiveGmOperator(db, sessions, sql);
      ExecutorService pool = Executors.newFixedThreadPool(5);
      try {
        Object adminLogin = newLogin("admin", "SUPER_ADMIN", "127.0.0.1");
        Method exec =
            LiveGmOperator.class.getDeclaredMethod("execute", adminLogin.getClass(), Map.class);
        exec.setAccessible(true);

        // First set enhance=5.0 so we have a valid rollback token to execute inside the same batch
        @SuppressWarnings("unchecked")
        Map<String, Object> enhanceRes =
            (Map<String, Object>)
                exec.invoke(
                    gm, adminLogin, Map.of("action", "rates", "key", "enhance", "value", "5.0"));
        String enhanceToken = String.valueOf(enhanceRes.get("rollbackToken"));
        ok(Math.abs(ServerTuning.factor(db, "enhance") - 5.0) < 1e-6, "enhance updated to 5.0");

        CountDownLatch blockerStarted = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);
        Future<Void> blocker =
            sql.submit(
                true,
                conn -> {
                  blockerStarted.countDown();
                  if (!releaseBlocker.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("blocker timeout");
                  }
                  return null;
                });
        ok(blockerStarted.await(5, TimeUnit.SECONDS), "multi-key blocker started");

        Future<Map<String, Object>> expUpd =
            pool.submit(() -> invokeExec(exec, gm, adminLogin, Map.of("action", "rates", "key", "experience", "value", "3.5")));
        awaitQueued(sql, 1);
        Future<Map<String, Object>> goldUpd =
            pool.submit(() -> invokeExec(exec, gm, adminLogin, Map.of("action", "rates", "key", "gold", "value", "4.5")));
        awaitQueued(sql, 2);
        Future<Map<String, Object>> dropUpd =
            pool.submit(() -> invokeExec(exec, gm, adminLogin, Map.of("action", "rates", "key", "drop", "value", "2.5")));
        awaitQueued(sql, 3);
        Future<Map<String, Object>> rbEnhance =
            pool.submit(() -> invokeExec(exec, gm, adminLogin, Map.of("action", "rollback", "token", enhanceToken)));
        awaitQueued(sql, 4);

        Future<Void> closer =
            pool.submit(
                () -> {
                  sql.close();
                  return null;
                });
        Thread.sleep(30);
        releaseBlocker.countDown();

        blocker.get(5, TimeUnit.SECONDS);
        ok(Boolean.TRUE.equals(expUpd.get(5, TimeUnit.SECONDS).get("ok")), "experience=3.5 ok");
        ok(Boolean.TRUE.equals(goldUpd.get(5, TimeUnit.SECONDS).get("ok")), "gold=4.5 ok");
        ok(Boolean.TRUE.equals(dropUpd.get(5, TimeUnit.SECONDS).get("ok")), "drop=2.5 ok");
        ok(Boolean.TRUE.equals(rbEnhance.get(5, TimeUnit.SECONDS).get("ok")), "enhance rollback ok");
        closer.get(5, TimeUnit.SECONDS);

        Map<String, Double> expected =
            Map.of("experience", 3.5, "gold", 4.5, "drop", 2.5, "enhance", 1.0);
        try (var conn = db.open()) {
          for (var entry : expected.entrySet()) {
            double memVal = ServerTuning.factor(db, entry.getKey());
            ok(
                Math.abs(memVal - entry.getValue()) < 1e-6,
                "memory matches key=" + entry.getKey() + " expected=" + entry.getValue() + " got=" + memVal);
            var dbRows =
                AdminSupport.rows(
                    conn, "SELECT value FROM p9_server_live_config WHERE key=?", entry.getKey());
            ok(!dbRows.isEmpty(), "DB row exists for key=" + entry.getKey());
            double dbVal = ((Number) dbRows.getFirst().get("value")).doubleValue();
            ok(
                Math.abs(dbVal - entry.getValue()) < 1e-6,
                "DB matches memory for key=" + entry.getKey() + " got=" + dbVal);
          }
        }
      } finally {
        gm.close();
        pool.shutdownNow();
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> invokeExec(
      Method exec, LiveGmOperator gm, Object login, Map<String, String> args) throws Exception {
    return (Map<String, Object>) exec.invoke(gm, login, args);
  }

  private static void awaitQueued(SqliteWriteBatchEngine sql, int minQueued) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (sql.queued() < minQueued && System.nanoTime() < deadline) {
      Thread.sleep(5);
    }
    ok(sql.queued() >= minQueued, "expected sql.queued() >= " + minQueued + " got=" + sql.queued());
  }

  private static Throwable unwrap(Throwable err) {
    Throwable cur = err;
    while (cur != null && cur.getCause() != null
        && (cur instanceof java.util.concurrent.ExecutionException
            || cur instanceof InvocationTargetException)) {
      cur = cur.getCause();
    }
    return cur;
  }

  private static Object newLogin(String user, String roleName, String address) throws Exception {
    Class<?> roleClass = Class.forName("org.jfzr.admin.AdminAuth$Role");
    @SuppressWarnings({"unchecked", "rawtypes"})
    Object role = Enum.valueOf((Class<Enum>) roleClass, roleName);
    Class<?> loginClass = Class.forName("org.jfzr.admin.AdminAuth$Login");
    Constructor<?> ctor =
        loginClass.getDeclaredConstructor(
            String.class, roleClass, String.class, long.class, String.class);
    ctor.setAccessible(true);
    return ctor.newInstance(user, role, "", AdminSupport.now() + 600, address);
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectDenied(ThrowingAction action, String message) {
    try {
      action.run();
    } catch (Exception ex) {
      Throwable root = unwrap(ex);
      if (root != null && "org.jfzr.admin.AdminAuth$Denied".equals(root.getClass().getName())) {
        assertions++;
        return;
      }
      throw new AssertionError("FAIL: " + message + " (unexpected exception: " + root + ")", ex);
    }
    throw new AssertionError("FAIL: " + message + " (expected AdminAuth.Denied)");
  }

  private static EmbeddedChannel remoteChannel(SocketAddress remote) {
    return new EmbeddedChannel() {
      @Override
      protected SocketAddress remoteAddress0() {
        return remote;
      }
    };
  }

  private record WebSession(String cookie, String csrf) {}

  private static WebSession login(HttpClient client, String base, String user, String password)
      throws Exception {
    var res = post(client, base + "/api/login", null, null, form("user", user, "password", password));
    ok(res.statusCode() == 200, "login 200 for " + user);
    String setCookie = res.headers().firstValue("Set-Cookie").orElse("");
    int semi = setCookie.indexOf(';');
    String cookie = semi > 0 ? setCookie.substring(0, semi) : setCookie;
    String csrf = extractJsonString(res.body(), "csrf");
    ok(cookie != null && !cookie.isEmpty() && csrf != null, "cookie and csrf issued for " + user);
    return new WebSession(cookie, csrf);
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

  private static void cleanDir(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // Temporary test directory cleanup best-effort
                }
              });
    }
  }
}
