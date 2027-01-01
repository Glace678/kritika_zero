import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.jfzr.admin.*;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.SaveGuardianService;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.fairplay.*;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.handler.GatewayHandler;
import org.jfzr.launcher.LauncherApi;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

/**
 * End-to-end verification of live read-write GM operations (-AdminWrite), persistent SHA-256 audit
 * chain + rollback, live ServerTuning hot-reload, live GM mail send/recall, live WAL online backup,
 * and Fair-Play ban/unban enforcement.
 */
public final class LiveGmAndBanRegression {
  private static int assertions;

  private static void ok(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }

    assertions++;
  }

  private static String enc(String encKey) {
    return URLEncoder.encode(encKey, StandardCharsets.UTF_8);
  }

  private static String form(String... kv) {
    var sb = new StringBuilder();
    for (int i = 0; i < kv.length; i += 2) {
      if (i > 0) {
        sb.append('&');
      }

      sb.append(enc(kv[i])).append('=').append(enc(kv[i + 1]));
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

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p9-live-gm-test-");
    Path dbFile = dir.resolve("live-gm.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      org.jfzr.data.EquipmentMigration.apply(db);
      seedFixture(db);

      var secrets =
          Map.of(
              "admin", "Adm1n-Strong#2026!LiveGM".toCharArray(),
              "operator", "Oper-Strong#2026!LiveGM".toCharArray(),
              "viewer", "View-Strong#2026!LiveGM".toCharArray());
      var sessions = new SessionManager();

      try (var plane = new AdminControlPlane(db, sessions, 0, secrets, true)) {
        String base = "http://127.0.0.1:" + plane.port();
        var adminClient = HttpClient.newHttpClient();
        var viewerClient = HttpClient.newHttpClient();

        // 1. Admin login reports read-write mode
        var loginRes =
            post(
                adminClient,
                base + "/api/login",
                null,
                null,
                form("user", "admin", "password", "Adm1n-Strong#2026!LiveGM"));
        ok(loginRes.statusCode() == 200, "admin login 200");
        ok(loginRes.body().contains("\"mode\":\"read-write\""), "mode is read-write");
        String aCookie = extractCookie(loginRes);
        String csrf = extractJsonString(loginRes.body(), "csrf");
        ok(csrf != null && csrf.length() >= 16 && aCookie != null, "csrf & cookie issued");

        verifyViewerWriteDenied(db, viewerClient, base);
        verifyMissingCsrf(adminClient, base, aCookie);
        verifyRates(db, adminClient, base, aCookie, csrf);
        verifyFairPlayPolicyRateRbac(db, adminClient, base, aCookie, csrf);
        String charRb = verifyCharacterEdit(db, adminClient, base, aCookie, csrf);
        verifyCharacterRollback(db, adminClient, base, aCookie, csrf, charRb);
        verifyCharacterLevelValidation(db, adminClient, base, aCookie, csrf);

        verifyMailLifecycle(db, adminClient, base, aCookie, csrf);
        verifyMuteAndBroadcast(db, adminClient, base, aCookie, csrf);
        verifyTemporaryBanLifecycle(db, adminClient, base, aCookie, csrf);
        verifyAutomaticSuspension(db, sessions);
        verifyConcurrentEnforceDecision(db, sessions);
        verifyEnforceDecisionRollbackAndSingleObservation(db, sessions);
        verifyBanDimensionsNormalizationAndFailClosed(dir);
        verifyGatewayAndRoleSelectionBanRevocation(dir);
        verifyCrossRoomRiskRegistryAndEpoch(db, sessions, dir);
        verifyInGameGmAuthBoundaryAndAuditFlood(db, sessions, adminClient, base, aCookie, csrf);
        verifySaveBackup(adminClient, base, aCookie, csrf);
        verifyManualBackupIsolationAndConcurrency(db, adminClient, base, aCookie, csrf);
        verifyKickMuteAndRollbackGuards(db, adminClient, base, aCookie, csrf);
        verifyRoleHierarchyReservedIpAndUnbanGuards(db, sessions, adminClient, base, aCookie, csrf);
        verifyGmRoleGrantAuditActive(db);
        verifyGmRoleCaseNormalizationAndMigration(db, sessions, dir);
        verifyGmRoleCaseNormalizationAndRevocation(db, sessions, base);
        verifyHealthAndAudit(db, adminClient, base, aCookie);
        verifyConsoleSessionAudit(db, adminClient, base, aCookie, csrf);
        verifySecurityDenialAndViewAudit(db, base);
      }
      verifyMutePersistenceAcrossRestart(db, sessions);
      verifyMailIdempotencyAndRestart(dir, sessions);
      verifyGmRoleGrantAuditOfflineAndRestart(db, sessions);
      verifyLegacyGmRolesMigrationAndUniqueIndex(dir);
      verifyAdminBindHostIpRejection(dir);
      verifyFairPlayThresholdSnapshotAndConcurrency(dir, sessions);
      verifyAuditBeforeSideEffectsOnClosedEngine(db, sessions);
      verifyLoginAuditFailureRollsBackSessionAndOmitsCookie(dir, sessions);
      verifyConcurrentMuteAndReloadConsistency(dir, sessions);
      verifyMailQuotaRestartAndRollbackConsistency(dir, sessions);
      verifyNativeIpv6Rfc5952AndLegacyExpanded(dir);
      verifyConcurrentSameTargetBanDedupAndUpgrade(dir);
      verifyUnbanResetsRiskRegistryIsolated(dir);
      verifyAtomicPolicySnapshotConcurrency(dir, sessions);
      verifyReadOnlyDbFailSafeKick(dir, sessions);
      verifyMailQuotaRollbackIdempotencyAndRecallBounds(dir);
      verifyEditQuotaRestartRollbackAndExpiryConsistency(dir, sessions);
      verifyDualChainIntegrityAuditAndFailFast(dir, sessions);

      verifyUnicodeAccountKeyNormalizationAndGuards(dir, sessions);
      verifyBackupWithSharedGuardianNoLockCollision(dir, sessions);
      verifyConcurrentEphemeralBackupsSerialized(dir, sessions);
      verifyBackupAuditFailClosedZeroDiskSideEffects(dir, sessions);
      verifyUnauthFloodDoesNotStarveAuthRbacAudit(dir, sessions);
      verifyLauncherFairPlayBanSingleActiveAndLogout(dir);
      verifyProtectedBanIssuerOverwriteGuard(dir, sessions);

    } finally {
      cleanFixture(dir);
    }
    System.out.println("LiveGmAndBanRegression PASS assertions=" + assertions);
  }

  private static String extractCookie(HttpResponse<String> httpResponse) {
    String sc = httpResponse.headers().firstValue("Set-Cookie").orElse("");
    int semi = sc.indexOf(';');
    return semi > 0 ? sc.substring(0, semi) : sc;
  }

  private static HttpResponse<String> get(HttpClient httpClient, String url, String cookie)
      throws Exception {
    var builder = HttpRequest.newBuilder(URI.create(url)).GET();
    if (cookie != null && !cookie.isEmpty()) {
      builder.header("Cookie", cookie);
    }

    return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> post(
      HttpClient httpClient, String url, String cookie, String csrf, String body) throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create(url))
            .header("Content-Type", "application/x-www-form-urlencoded");
    if (cookie != null && !cookie.isEmpty()) {
      builder.header("Cookie", cookie);
    }

    if (csrf != null) {
      builder.header("X-P9-CSRF", csrf);
    }

    return httpClient.send(
        builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private static void seedFixture(Database db) throws Exception {
    try (var connection = db.open()) {
      AdminSupport.update(
          connection, "INSERT INTO account(id,login,cash_point) VALUES(1,'player1',500)");
      AdminSupport.update(
          connection, "INSERT INTO account(id,login,cash_point) VALUES(2,'player2',100)");
      AdminSupport.update(
          connection,
          "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
              + "VALUES(10,1,0,'HeroA',30,1,1200,5000)");
      AdminSupport.update(
          connection,
          "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
              + "VALUES(20,2,0,'HeroB',20,2,300,1000)");
      AdminSupport.update(
          connection, "INSERT INTO character_vip(character_id,vip_step) VALUES(10,2)");
      AdminSupport.update(
          connection,
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY AUTOINCREMENT, Id TEXT UNIQUE NOT NULL,"
              + " BindType TEXT DEFAULT 'NONE', InventoryTab TEXT DEFAULT 'MATERIAL_TAB',"
              + " MarketCategory TEXT DEFAULT '', ItemLevel INTEGER DEFAULT 10,"
              + " Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 999,"
              + " MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      AdminSupport.update(
          connection, "INSERT OR IGNORE INTO ItemInfo(Id) VALUES('Event_Bind_EnhanceStone')");
      AdminSupport.update(
          connection,
          "CREATE TABLE IF NOT EXISTS gameplay_setting("
              + "key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL)");
      AdminSupport.update(
          connection,
          "INSERT OR REPLACE INTO gameplay_setting(key,value,source) VALUES('progression.max_level','70','test')");
      AdminSupport.update(
          connection,
          "CREATE TABLE IF NOT EXISTS character_exp_curve("
              + "level INTEGER PRIMARY KEY,required_exp INTEGER NOT NULL CHECK(required_exp>0),source TEXT NOT NULL)");
      for (int lv = 1; lv <= 70; lv++) {
        AdminSupport.update(
            connection,
            "INSERT OR REPLACE INTO character_exp_curve(level,required_exp,source) VALUES(?,?,?)",
            lv,
            lv * 1000L,
            "test");
      }
    }
  }

  private static void verifyViewerWriteDenied(Database db, HttpClient viewerClient, String base)
      throws Exception {
    // 2. Viewer login cannot call POST /api/gm (RBAC 403)
    var vLogin =
        post(
            viewerClient,
            base + "/api/login",
            null,
            null,
            form("user", "viewer", "password", "View-Strong#2026!LiveGM"));
    ok(vLogin.statusCode() == 200, "viewer login 200");
    String vCookie = extractCookie(vLogin);
    String vCsrf = extractJsonString(vLogin.body(), "csrf");
    var vWrite =
        post(
            viewerClient,
            base + "/api/gm",
            vCookie,
            vCsrf,
            form("action", "rates", "key", "experience", "value", "3.0"));
    ok(
        vWrite.statusCode() == 403,
        "viewer blocked 403 on /api/gm got=" + vWrite.statusCode() + " body=" + vWrite.body());

    var vEditChar =
        post(
            viewerClient,
            base + "/api/gm",
            vCookie,
            vCsrf,
            form(
                "action",
                "edit_character",
                "id",
                "10",
                "level",
                "99",
                "gold",
                "8888888",
                "cash_point",
                "77777",
                "vip_step",
                "12"));
    ok(
        vEditChar.statusCode() == 403,
        "viewer blocked 403 on edit_character got=" + vEditChar.statusCode());
    try (var conn = db.open()) {
      ok(
          AdminSupport.scalar(conn, "SELECT level FROM game_character WHERE id=10") == 30,
          "viewer edit_character denied leaves level unchanged");
      ok(
          AdminSupport.scalar(conn, "SELECT gold FROM game_character WHERE id=10") == 5000,
          "viewer edit_character denied leaves gold unchanged");
      ok(
          AdminSupport.scalar(conn, "SELECT cash_point FROM account WHERE id=1") == 500,
          "viewer edit_character denied leaves cash_point unchanged");
      ok(
          AdminSupport.scalar(conn, "SELECT vip_step FROM character_vip WHERE character_id=10")
              == 2,
          "viewer edit_character denied leaves vip_step unchanged");
      ok(
          AdminSupport.scalar(
                  conn,
                  "SELECT COUNT(*) FROM p9_admin_audit_log "
                      + "WHERE action='access_denied' AND target='edit_character:403' AND actor='viewer'")
              >= 1,
          "viewer 403 edit_character persisted in p9_admin_audit_log");
    }
  }

  private static void verifyMissingCsrf(HttpClient adminClient, String base, String aCookie)
      throws Exception {
    // 3. Missing CSRF rejected on /api/gm
    var noCsrf =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            null,
            form("action", "rates", "key", "experience", "value", "3.0"));
    ok(noCsrf.statusCode() == 403, "missing csrf rejected 403");
  }

  private static void verifyRates(
      Database db, HttpClient adminClient, String base, String aCookie, String csrf)
      throws Exception {
    // 4. Live ServerTuning hot-reload + persistence + rollback
    var rateRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "rates", "key", "experience", "value", "8.5"));
    ok(rateRes.statusCode() == 200 && rateRes.body().contains("\"ok\":true"), "rates update ok");
    ok(
        Math.abs(ServerTuning.factor(db, "experience") - 8.5) < 1e-6,
        "live ServerTuning updated immediately");
    String rateRb = extractJsonString(rateRes.body(), "rollbackToken");
    ok(rateRb != null && rateRb.startsWith("rb_rate_"), "rate rollback token issued");

    var rbRateRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "rollback", "token", rateRb));
    ok(rbRateRes.statusCode() == 200, "rate rollback ok");
    ok(
        Math.abs(ServerTuning.factor(db, "experience") - 1.0) < 1e-6,
        "ServerTuning restored to 1.0");
  }

  private static void verifyFairPlayPolicyRateRbac(
      Database db, HttpClient adminClient, String base, String aCookie, String csrf)
      throws Exception {
    // Verify immutable SECURITY_POLICY_KEYS classification
    ok(
        ServerTuning.SECURITY_POLICY_KEYS.equals(
            Set.of("enforce", "observe", "correct", "quarantine", "suspend")),
        "SECURITY_POLICY_KEYS contains all 5 FairPlay keys");
    boolean immutable = false;
    try {
      ServerTuning.SECURITY_POLICY_KEYS.add("experience");
    } catch (UnsupportedOperationException expected) {
      immutable = true;
    }
    ok(immutable, "SECURITY_POLICY_KEYS is immutable");
    for (String policyKey : ServerTuning.SECURITY_POLICY_KEYS) {
      ok(ServerTuning.isSecurityPolicyKey(policyKey), "isSecurityPolicyKey true for " + policyKey);
    }
    ok(!ServerTuning.isSecurityPolicyKey(null), "isSecurityPolicyKey false for null");
    for (String econKey : List.of("experience", "gold", "drop", "enhance", "raid", "water", "fishing", "fatigue")) {
      ok(!ServerTuning.isSecurityPolicyKey(econKey), "isSecurityPolicyKey false for " + econKey);
    }

    // Login as GM_OPERATOR
    var opClient = HttpClient.newHttpClient();
    var opLogin =
        post(
            opClient,
            base + "/api/login",
            null,
            null,
            form("user", "operator", "password", "Oper-Strong#2026!LiveGM"));
    ok(opLogin.statusCode() == 200, "operator login 200");
    String opCookie = extractCookie(opLogin);
    String opCsrf = extractJsonString(opLogin.body(), "csrf");
    ok(opCookie != null && opCsrf != null && opCsrf.length() >= 16, "operator cookie & csrf issued");

    // GM_OPERATOR must be rejected (403) on all 5 FairPlay policy keys with DB, memory unchanged and audit logged
    var policyAttempts =
        new String[][] {
          {"enforce", "0", "1.0"},
          {"observe", "10", "30.0"},
          {"correct", "50", "60.0"},
          {"quarantine", "75", "85.0"},
          {"suspend", "90", "100.0"},
        };
    for (String[] attempt : policyAttempts) {
      String key = attempt[0];
      String attemptedVal = attempt[1];
      double expectedVal = Double.parseDouble(attempt[2]);
      long deniedBefore;
      try (var conn = db.open()) {
        deniedBefore =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action='gm_denied' AND actor='operator' AND target=?",
                key);
      }
      var res =
          post(
              opClient,
              base + "/api/gm",
              opCookie,
              opCsrf,
              form("action", "rates", "key", key, "value", attemptedVal));
      ok(
          res.statusCode() == 403 && res.body().contains("access_denied"),
          "GM_OPERATOR denied 403 on FairPlay key=" + key + " got=" + res.statusCode());
      ok(
          Math.abs(ServerTuning.factor(db, key) - expectedVal) < 1e-6,
          "memory value unchanged for key=" + key + " got=" + ServerTuning.factor(db, key));
      try (var conn = db.open()) {
        var cfgRows =
            AdminSupport.rows(conn, "SELECT value FROM p9_server_live_config WHERE key=?", key);
        ok(
            cfgRows.isEmpty()
                || Math.abs(((Number) cfgRows.getFirst().get("value")).doubleValue() - expectedVal)
                    < 1e-6,
            "DB p9_server_live_config unchanged for key=" + key);
        long deniedAfter =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action='gm_denied' AND actor='operator' AND target=?",
                key);
        ok(deniedAfter == deniedBefore + 1, "denied attempt audited for key=" + key);
        var lastDenied =
            AdminSupport.rows(
                conn,
                "SELECT actor,role,target,after_json FROM p9_admin_audit_log "
                    + "WHERE action='gm_denied' AND actor='operator' AND target=? ORDER BY id DESC LIMIT 1",
                key);
        ok(
            !lastDenied.isEmpty()
                && "GM_OPERATOR".equals(lastDenied.getFirst().get("role"))
                && String.valueOf(lastDenied.getFirst().get("after_json"))
                    .contains("super_admin_required"),
            "denied audit captures role and reason for key=" + key);
        ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after denied key=" + key);
      }
    }

    // GM_OPERATOR can still update economic multiplier keys
    for (String[] econ :
        new String[][] {
          {"experience", "2.5"},
          {"gold", "2.0"},
          {"drop", "1.5"},
        }) {
      String key = econ[0];
      double val = Double.parseDouble(econ[1]);
      var opOk =
          post(
              opClient,
              base + "/api/gm",
              opCookie,
              opCsrf,
              form("action", "rates", "key", key, "value", econ[1]));
      ok(
          opOk.statusCode() == 200 && opOk.body().contains("\"ok\":true"),
          "GM_OPERATOR allowed on economic key=" + key);
      ok(
          Math.abs(ServerTuning.factor(db, key) - val) < 1e-6,
          "GM_OPERATOR updated memory for economic key=" + key);
      // Restore economic rate to 1.0
      var restore =
          post(
              opClient,
              base + "/api/gm",
              opCookie,
              opCsrf,
              form("action", "rates", "key", key, "value", "1.0"));
      ok(restore.statusCode() == 200, "GM_OPERATOR restored economic key=" + key);
    }

    // SUPER_ADMIN can update all 5 FairPlay policy keys and restore them to defaults
    var adminUpdates =
        new String[][] {
          {"enforce", "0", "0.0"},
          {"observe", "25", "25.0"},
          {"correct", "55", "55.0"},
          {"quarantine", "80", "80.0"},
          {"suspend", "95", "95.0"},
        };
    for (String[] upd : adminUpdates) {
      String key = upd[0];
      double expected = Double.parseDouble(upd[2]);
      var admRes =
          post(
              adminClient,
              base + "/api/gm",
              aCookie,
              csrf,
              form("action", "rates", "key", key, "value", upd[1]));
      ok(
          admRes.statusCode() == 200 && admRes.body().contains("\"ok\":true"),
          "SUPER_ADMIN allowed on FairPlay key=" + key + " got=" + admRes.statusCode());
      ok(
          Math.abs(ServerTuning.factor(db, key) - expected) < 1e-6,
          "SUPER_ADMIN updated memory for key=" + key);
      try (var conn = db.open()) {
        var cfgRows =
            AdminSupport.rows(conn, "SELECT value FROM p9_server_live_config WHERE key=?", key);
        ok(
            !cfgRows.isEmpty()
                && Math.abs(((Number) cfgRows.getFirst().get("value")).doubleValue() - expected)
                    < 1e-6,
            "SUPER_ADMIN persisted key=" + key + " to p9_server_live_config");
      }
    }

    // Restore FairPlay policy keys in strict threshold order so downstream tests see defaults
    for (String[] restore :
        new String[][] {
          {"suspend", "100"},
          {"quarantine", "85"},
          {"correct", "60"},
          {"observe", "30"},
          {"enforce", "1"},
        }) {
      var res =
          post(
              adminClient,
              base + "/api/gm",
              aCookie,
              csrf,
              form("action", "rates", "key", restore[0], "value", restore[1]));
      ok(res.statusCode() == 200, "SUPER_ADMIN restored FairPlay key=" + restore[0]);
    }
  }

  private static String verifyCharacterEdit(
      Database db, HttpClient adminClient, String base, String aCookie, String csrf)
      throws Exception {
    // 5. Live character edit + DB check + 1-click rollback
    var editRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form(
                "action",
                "edit_character",
                "id",
                "10",
                "level",
                "70",
                "gold",
                "999999",
                "cash_point",
                "50000",
                "vip_step",
                "9"));
    ok(editRes.statusCode() == 200 && editRes.body().contains("\"ok\":true"), "edit_character ok");
    String charRb = extractJsonString(editRes.body(), "rollbackToken");
    try (var currentConnection = db.open()) {
      ok(
          AdminSupport.scalar(currentConnection, "SELECT level FROM game_character WHERE id=10")
              == 70,
          "level updated");
      ok(
          AdminSupport.scalar(currentConnection, "SELECT gold FROM game_character WHERE id=10")
              == 999999,
          "gold updated");
      ok(
          AdminSupport.scalar(currentConnection, "SELECT cash_point FROM account WHERE id=1")
              == 50000,
          "cash updated");
      ok(
          AdminSupport.scalar(
                  currentConnection, "SELECT vip_step FROM character_vip WHERE character_id=10")
              == 9,
          "vip updated");
      ok(
          org.jfzr.data.dao.CharacterProgressionDao.required(currentConnection, 70) > 0L,
          "downstream progression curve available for level 70");
    }
    return charRb;
  }

  private static void verifyCharacterRollback(
      Database db, HttpClient adminClient, String base, String aCookie, String csrf, String charRb)
      throws Exception {
    var rbCharRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "rollback", "token", charRb));
    ok(rbCharRes.statusCode() == 200, "char rollback ok");
    try (var localConnection = db.open()) {
      ok(
          AdminSupport.scalar(localConnection, "SELECT level FROM game_character WHERE id=10")
              == 30,
          "level rolled back");
      ok(
          AdminSupport.scalar(localConnection, "SELECT gold FROM game_character WHERE id=10")
              == 5000,
          "gold rolled back");
      ok(
          AdminSupport.scalar(localConnection, "SELECT cash_point FROM account WHERE id=1") == 500,
          "cash rolled back");
      ok(
          AdminSupport.scalar(
                  localConnection, "SELECT vip_step FROM character_vip WHERE character_id=10")
              == 2,
          "vip rolled back");
    }
  }

  private static void verifyCharacterLevelValidation(
      Database db, HttpClient adminClient, String base, String aCookie, String csrf)
      throws Exception {
    long auditBefore = countRowsIfTableExists(db, "p9_admin_audit_log");
    var overCapRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "edit_character", "id", "10", "level", "100"));
    ok(overCapRes.statusCode() == 400, "level=100 over max_level=70 rejected 400");
    try (var conn = db.open()) {
      ok(
          AdminSupport.scalar(conn, "SELECT level FROM game_character WHERE id=10") == 30,
          "over-cap level leaves game_character.level unchanged");
      ok(
          countRowsIfTableExists(db, "p9_admin_audit_log") == auditBefore,
          "over-cap level writes no audit row");
    }

    try {
      try (var conn = db.open()) {
        AdminSupport.update(conn, "DELETE FROM character_exp_curve WHERE level=65");
      }
      var missingCurveRes =
          post(
              adminClient,
              base + "/api/gm",
              aCookie,
              csrf,
              form("action", "edit_character", "id", "10", "level", "65"));
      ok(missingCurveRes.statusCode() == 400, "missing curve row rejected 400");
      try (var conn = db.open()) {
        ok(
            AdminSupport.scalar(conn, "SELECT level FROM game_character WHERE id=10") == 30,
            "missing curve leaves game_character.level unchanged");
        ok(
            countRowsIfTableExists(db, "p9_admin_audit_log") == auditBefore,
            "missing curve writes no audit row");
      }
    } finally {
      try (var conn = db.open()) {
        AdminSupport.update(
            conn,
            "INSERT OR REPLACE INTO character_exp_curve(level,required_exp,source) VALUES(65,65000,'test')");
      }
    }

    try {
      try (var conn = db.open()) {
        AdminSupport.update(
            conn, "DELETE FROM gameplay_setting WHERE key='progression.max_level'");
      }
      var missingMaxRes =
          post(
              adminClient,
              base + "/api/gm",
              aCookie,
              csrf,
              form("action", "edit_character", "id", "10", "level", "50"));
      ok(missingMaxRes.statusCode() == 400, "missing progression.max_level rejected 400");
      try (var conn = db.open()) {
        AdminSupport.update(
            conn,
            "INSERT OR REPLACE INTO gameplay_setting(key,value,source) VALUES('progression.max_level','not_a_number','test')");
      }
      var invalidMaxRes =
          post(
              adminClient,
              base + "/api/gm",
              aCookie,
              csrf,
              form("action", "edit_character", "id", "10", "level", "50"));
      ok(invalidMaxRes.statusCode() == 400, "non-numeric progression.max_level rejected 400");
      try (var conn = db.open()) {
        ok(
            AdminSupport.scalar(conn, "SELECT level FROM game_character WHERE id=10") == 30,
            "missing/invalid max_level leaves game_character.level unchanged");
        ok(
            countRowsIfTableExists(db, "p9_admin_audit_log") == auditBefore,
            "missing/invalid max_level writes no audit row");
      }
    } finally {
      try (var conn = db.open()) {
        AdminSupport.update(
            conn,
            "INSERT OR REPLACE INTO gameplay_setting(key,value,source) VALUES('progression.max_level','70','test')");
      }
    }

    // Omitting level still allows editing gold without triggering level validation
    var goldOnlyRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "edit_character", "id", "10", "gold", "5555"));
    ok(
        goldOnlyRes.statusCode() == 200 && goldOnlyRes.body().contains("\"ok\":true"),
        "gold-only edit without level succeeds 200");
    String goldOnlyRb = extractJsonString(goldOnlyRes.body(), "rollbackToken");
    try (var conn = db.open()) {
      ok(
          AdminSupport.scalar(conn, "SELECT level FROM game_character WHERE id=10") == 30
              && AdminSupport.scalar(conn, "SELECT gold FROM game_character WHERE id=10") == 5555,
          "gold-only edit updates gold and preserves level");
    }
    var rbGoldOnly =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "rollback", "token", goldOnlyRb));
    ok(rbGoldOnly.statusCode() == 200, "gold-only edit rolled back");

    // Pre-existing over-cap character can still be edited for gold-only or corrected down to level=70
    try {
      try (var conn = db.open()) {
        AdminSupport.update(conn, "UPDATE game_character SET level=100 WHERE id=10");
      }
      var legacyGoldRes =
          post(
              adminClient,
              base + "/api/gm",
              aCookie,
              csrf,
              form("action", "edit_character", "id", "10", "gold", "5100"));
      ok(
          legacyGoldRes.statusCode() == 200,
          "pre-existing level=100 character can still edit gold without level");
      String legacyGoldRb = extractJsonString(legacyGoldRes.body(), "rollbackToken");
      ok(
          post(
                      adminClient,
                      base + "/api/gm",
                      aCookie,
                      csrf,
                      form("action", "rollback", "token", legacyGoldRb))
                  .statusCode()
              == 200,
          "legacy gold edit rolled back");

      var repairLevelRes =
          post(
              adminClient,
              base + "/api/gm",
              aCookie,
              csrf,
              form("action", "edit_character", "id", "10", "level", "70"));
      ok(repairLevelRes.statusCode() == 200, "repairing level=100 down to level=70 succeeds 200");
      try (var conn = db.open()) {
        ok(
            AdminSupport.scalar(conn, "SELECT level FROM game_character WHERE id=10") == 70,
            "repaired level persisted as 70");
        ok(
            org.jfzr.data.dao.CharacterProgressionDao.required(conn, 70) > 0L,
            "CharacterProgressionDao.required succeeds for repaired level 70");
      }
    } finally {
      try (var conn = db.open()) {
        AdminSupport.update(conn, "UPDATE game_character SET level=30, gold=5000 WHERE id=10");
      }
    }
  }

  private static long countRowsIfTableExists(Database db, String table) throws Exception {
    try (var conn = db.open()) {
      if (AdminSupport.scalar(
              conn, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?", table)
          == 0) {
        return 0L;
      }
      return AdminSupport.scalar(conn, "SELECT COUNT(*) FROM " + table);
    }
  }

  private static String auditRollbackToken(Database db, long auditId) throws Exception {
    try (var conn = db.open()) {
      var found =
          AdminSupport.rows(
              conn, "SELECT rollback_token FROM p9_admin_audit_log WHERE id=?", auditId);
      return found.isEmpty() ? null : String.valueOf(found.getFirst().get("rollback_token"));
    }
  }

  private static void verifyMailLifecycle(
      Database db, HttpClient adminClient, String base, String aCookie, String csrf)
      throws Exception {
    // 6. Live GM mail send (catalog validation, single & broadcast, caps) + single & batch recall
    long mailBeforeBad = countRowsIfTableExists(db, "track2_mail");
    long auditBeforeBad = countRowsIfTableExists(db, "p9_admin_audit_log");
    var badItemRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form(
                "action",
                "send_mail",
                "owner",
                "10",
                "title",
                "非法道具",
                "gold",
                "100",
                "item",
                "NON_EXISTENT_TYPO_ITEM_999",
                "qty",
                "1"));
    ok(badItemRes.statusCode() == 400, "unknown item rejected 400 got=" + badItemRes.statusCode());
    ok(
        countRowsIfTableExists(db, "track2_mail") == mailBeforeBad
            && countRowsIfTableExists(db, "p9_admin_audit_log") == auditBeforeBad,
        "unknown item writes zero mail and audit rows");

    var mailRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form(
                "action",
                "send_mail",
                "owner",
                "10",
                "title",
                "测试奖励",
                "message",
                "欢迎游玩",
                "gold",
                "12345",
                "item",
                "Event_Bind_EnhanceStone",
                "qty",
                "25"));
    ok(
        mailRes.statusCode() == 200 && mailRes.body().contains("\"sentCount\":1"),
        "single mail sent");
    String singleBatchId = extractJsonString(mailRes.body(), "batchId");
    long singleAuditId = extractJsonLong(mailRes.body(), "auditId");
    ok(
        singleBatchId != null && singleBatchId.startsWith("mail_batch_"),
        "single mail returns batchId");
    ok(
        singleBatchId.equals(auditRollbackToken(db, singleAuditId)),
        "single mail audit rollback_token equals batchId");

    var mailView = get(adminClient, base + "/api/view?view=mail&owner=10", aCookie);
    ok(
        mailView.statusCode() == 200
            && mailView.body().contains("Event_Bind_EnhanceStone")
            && mailView.body().contains("\"gm_issued\":1"),
        "mail query visible with gm_issued=1");
    long mailId = extractJsonLong(mailView.body(), "id");
    var globalGmView = get(adminClient, base + "/api/view?view=mail&owner=0", aCookie);
    ok(
        globalGmView.statusCode() == 200 && globalGmView.body().contains("Event_Bind_EnhanceStone"),
        "single gm mail visible in global view");
    try (var conn = db.open()) {
      ok(
          AdminSupport.scalar(
                  conn,
                  "SELECT COUNT(*) FROM p9_gm_mail_dispatches WHERE mail_id=? AND owner=10 "
                      + "AND actor='admin' AND recalled_at IS NULL",
                  mailId)
              == 1,
          "single gm mail registered in p9_gm_mail_dispatches");
    }

    var recallRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "recall_mail", "mail_id", Long.toString(mailId)));
    ok(recallRes.statusCode() == 200, "unclaimed mail recalled");
    try (var conn = db.open()) {
      ok(
          AdminSupport.scalar(
                  conn,
                  "SELECT COUNT(*) FROM p9_gm_mail_dispatches WHERE mail_id=? AND recalled_at IS NOT NULL",
                  mailId)
              == 1,
          "recalled gm mail updates recalled_at");
    }
    var duplicateRecallRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "recall_mail", "mail_id", Long.toString(mailId)));
    ok(
        duplicateRecallRes.statusCode() == 400
            && duplicateRecallRes.body().contains("invalid_request"),
        "duplicate recall rejected 400 got=" + duplicateRecallRes.statusCode());

    verifyMailOwnerAndBroadcastConfirmationGuard(db, adminClient, base, aCookie, csrf);

    var allMailRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form(
                "action",
                "send_mail",
                "owner",
                "0",
                "confirm_broadcast",
                "true",
                "title",
                "全服补偿",
                "gold",
                "8888"));
    ok(
        allMailRes.statusCode() == 200 && allMailRes.body().contains("\"sentCount\":2"),
        "broadcast mail to all 2 chars");
    try (var conn = db.open()) {
      ok(
          AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_gm_mail_dispatches") == 3,
          "broadcast gm mail registered for both recipients");
    }

    // Player escrowed mail after GM mail inherits large negative milestone, but must stay isolated
    var mailService = new MailService(db);
    var playerSend =
        mailService.sendMail(
            10L, "HeroB", "玩家托管邮件", "玩家间寄送金币", 1500L, 0L, 0L, List.of());
    long playerMailId = playerSend.mailId();
    ok(playerSend.goldAfter() == 3500L, "sender HeroA gold deducted to 3500");
    try (var conn = db.open()) {
      long playerMilestone =
          AdminSupport.scalar(conn, "SELECT milestone FROM track2_mail WHERE id=?", playerMailId);
      ok(
          playerMilestone < -1000L,
          "player mail inherited large negative milestone got=" + playerMilestone);
    }

    var globalAfterPlayer = get(adminClient, base + "/api/view?view=mail&owner=0", aCookie);
    ok(
        globalAfterPlayer.statusCode() == 200
            && globalAfterPlayer.body().contains("全服补偿")
            && !globalAfterPlayer.body().contains("玩家托管邮件")
            && !globalAfterPlayer.body().contains("\"id\":" + playerMailId),
        "player escrowed mail excluded from global GM mail view");

    var heroBMailView = get(adminClient, base + "/api/view?view=mail&owner=20", aCookie);
    ok(
        heroBMailView.statusCode() == 200
            && heroBMailView.body().contains("玩家托管邮件")
            && heroBMailView.body().contains("\"gm_issued\":0"),
        "per-character mail view marks player mail with gm_issued=0");

    var recallPlayerRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "recall_mail", "mail_id", Long.toString(playerMailId)));
    ok(
        recallPlayerRes.statusCode() == 400
            && recallPlayerRes.body().contains("invalid_request"),
        "recall_mail rejects player escrowed mail 400 got=" + recallPlayerRes.statusCode());
    try (var conn = db.open()) {
      ok(
          AdminSupport.scalar(conn, "SELECT deleted FROM track2_mail WHERE id=?", playerMailId)
              == 0,
          "player escrowed mail remains undeleted");
      ok(
          AdminSupport.scalar(conn, "SELECT gold FROM game_character WHERE id=10") == 3500L,
          "sender HeroA balance intact");
    }

    var claim = mailService.claim(20L, playerMailId);
    ok(claim.wallet() == 2500L, "recipient HeroB can still claim player escrowed mail");

    String batchId = extractJsonString(allMailRes.body(), "batchId");
    long allAuditId = extractJsonLong(allMailRes.body(), "auditId");
    ok(batchId != null && batchId.startsWith("mail_batch_"), "broadcast mail returns batchId");
    ok(
        batchId.equals(auditRollbackToken(db, allAuditId)),
        "broadcast mail audit rollback_token equals batchId");

    // Mark HeroA (owner=10) mail as claimed; batch recall must only delete HeroB's unclaimed mail
    long batchMilestone = -Long.parseLong(batchId.substring("mail_batch_".length()));
    try (var conn = db.open()) {
      int marked =
          AdminSupport.update(
              conn,
              "UPDATE track2_mail SET claimed=1 WHERE milestone=? AND owner=10",
              batchMilestone);
      ok(marked == 1, "marked owner=10 broadcast mail as claimed");
    }

    var badBatchRecall =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "recall_mail", "batch_id", "invalid_batch_0"));
    ok(badBatchRecall.statusCode() == 400, "malformed batch_id rejected 400");

    var batchRecallRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "recall_mail", "batch_id", batchId));
    ok(
        batchRecallRes.statusCode() == 200
            && extractJsonLong(batchRecallRes.body(), "recalledCount") == 1
            && batchId.equals(extractJsonString(batchRecallRes.body(), "batchId")),
        "batch recall recalled 1 unclaimed mail got=" + batchRecallRes.body());
    try (var conn = db.open()) {
      ok(
          AdminSupport.scalar(
                  conn,
                  "SELECT deleted FROM track2_mail WHERE milestone=? AND owner=10",
                  batchMilestone)
              == 0,
          "claimed mail not deleted by batch recall");
      ok(
          AdminSupport.scalar(
                  conn,
                  "SELECT deleted FROM track2_mail WHERE milestone=? AND owner=20",
                  batchMilestone)
              == 1,
          "unclaimed mail deleted by batch recall");
    }

    var repeatRecallRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "recall_mail", "batch_id", batchId));
    ok(repeatRecallRes.statusCode() == 400, "repeat batch recall rejected 400");

    verifyMailMissingCatalogAndCaps(db, adminClient, base, aCookie, csrf);
    verifyMailControlCharsAndOperatorQuota(db, adminClient, base, aCookie, csrf);
  }

  private static void verifyMailOwnerAndBroadcastConfirmationGuard(
      Database db, HttpClient adminClient, String base, String aCookie, String csrf)
      throws Exception {
    long mailBefore = countRowsIfTableExists(db, "track2_mail");
    long dispatchBefore = countRowsIfTableExists(db, "p9_gm_mail_dispatches");
    long auditBefore = countRowsIfTableExists(db, "p9_admin_audit_log");

    List<String> rejectedPayloads =
        List.of(
            form("action", "send_mail", "title", "缺owner测试", "message", "不应全服广播", "gold", "1"),
            form("action", "send_mail", "owner", "", "title", "空owner测试", "gold", "1"),
            form("action", "send_mail", "owner", "   ", "title", "空白owner测试", "gold", "1"),
            form(
                "action",
                "send_mail",
                "character_id",
                "10",
                "title",
                "误传character_id",
                "gold",
                "1"),
            form("action", "send_mail", "owner", "0", "title", "缺确认全服广播", "gold", "1"),
            form(
                "action",
                "send_mail",
                "owner",
                "0",
                "confirm_broadcast",
                "false",
                "title",
                "假确认全服广播",
                "gold",
                "1"),
            form(
                "action",
                "send_mail",
                "owner",
                "0",
                "confirm_broadcast",
                "1",
                "title",
                "数字确认全服广播",
                "gold",
                "1"),
            form(
                "action",
                "send_mail",
                "owner",
                "0",
                "confirm_broadcast",
                "",
                "title",
                "空确认全服广播",
                "gold",
                "1"));
    for (int i = 0; i < rejectedPayloads.size(); i++) {
      var res = post(adminClient, base + "/api/gm", aCookie, csrf, rejectedPayloads.get(i));
      ok(
          res.statusCode() == 400 && res.body().contains("invalid_request"),
          "invalid owner or unconfirmed broadcast rejected 400 at idx="
              + i
              + " got="
              + res.statusCode()
              + " body="
              + res.body());
    }
    ok(
        countRowsIfTableExists(db, "track2_mail") == mailBefore
            && countRowsIfTableExists(db, "p9_gm_mail_dispatches") == dispatchBefore
            && countRowsIfTableExists(db, "p9_admin_audit_log") == auditBefore,
        "rejected missing-owner and unconfirmed-broadcast requests write zero mail/dispatch/audit rows");
  }

  private static void verifyMailControlCharsAndOperatorQuota(
      Database db, HttpClient adminClient, String base, String aCookie, String csrf)
      throws Exception {
    long mailBefore = countRowsIfTableExists(db, "track2_mail");
    long auditBefore = countRowsIfTableExists(db, "p9_admin_audit_log");

    for (String badTitle :
        new String[] {"标题\r\n注入", "标题\n换行", "标题\u0000截断", "标题\u0007响铃", "\r\n"}) {
      var res =
          post(
              adminClient,
              base + "/api/gm",
              aCookie,
              csrf,
              form("action", "send_mail", "owner", "10", "title", badTitle, "gold", "10"));
      ok(res.statusCode() == 400, "control-char title rejected 400 got=" + res.statusCode());
    }
    for (String badMsg :
        new String[] {"正文\r\n注入", "正文\r回车", "正文\u0000空字节", "正文\u0007响铃"}) {
      var res =
          post(
              adminClient,
              base + "/api/gm",
              aCookie,
              csrf,
              form(
                  "action",
                  "send_mail",
                  "owner",
                  "10",
                  "title",
                  "正常标题",
                  "message",
                  badMsg,
                  "gold",
                  "10"));
      ok(res.statusCode() == 400, "control-char message rejected 400 got=" + res.statusCode());
    }
    ok(
        countRowsIfTableExists(db, "track2_mail") == mailBefore
            && countRowsIfTableExists(db, "p9_admin_audit_log") == auditBefore,
        "rejected control-char mails write zero mail and audit rows");

    String multilineBody = "第一行通知\n第二行奖励说明";
    var multilineRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form(
                "action",
                "send_mail",
                "owner",
                "10",
                "title",
                "多行正文测试",
                "message",
                multilineBody,
                "gold",
                "10"));
    ok(multilineRes.statusCode() == 200, "multiline message with \\n accepted 200");
    try (var conn = db.open()) {
      var saved =
          AdminSupport.rows(
              conn, "SELECT message FROM track2_mail WHERE title=? ORDER BY id DESC LIMIT 1",
              "多行正文测试");
      ok(
          !saved.isEmpty() && multilineBody.equals(saved.getFirst().get("message")),
          "multiline message persisted with \\n intact");
    }

    var opClient = HttpClient.newHttpClient();
    var opLogin =
        post(
            opClient,
            base + "/api/login",
            null,
            null,
            form("user", "operator", "password", "Oper-Strong#2026!LiveGM"));
    ok(opLogin.statusCode() == 200, "operator login 200");
    String opCookie = extractCookie(opLogin);
    String opCsrf = extractJsonString(opLogin.body(), "csrf");

    for (int i = 1; i <= 10; i++) {
      var opSend =
          post(
              opClient,
              base + "/api/gm",
              opCookie,
              opCsrf,
              form("action", "send_mail", "owner", "10", "title", "配额测试" + i, "gold", "10"));
      ok(opSend.statusCode() == 200, "operator send_mail within quota ok at i=" + i);
    }

    long mailBeforeQuota = countRowsIfTableExists(db, "track2_mail");
    long deniedAuditBefore;
    try (var conn = db.open()) {
      deniedAuditBefore =
          AdminSupport.scalar(
              conn, "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action='send_mail_denied'");
    }
    var overQuotaRes =
        post(
            opClient,
            base + "/api/gm",
            opCookie,
            opCsrf,
            form("action", "send_mail", "owner", "10", "title", "超配额邮件", "gold", "10"));
    ok(overQuotaRes.statusCode() == 400, "11th operator send_mail rejected 400 by quota");
    ok(
        countRowsIfTableExists(db, "track2_mail") == mailBeforeQuota,
        "quota-rejected send_mail writes zero track2_mail rows");
    try (var conn = db.open()) {
      var deniedRows =
          AdminSupport.rows(
              conn,
              "SELECT actor,after_json FROM p9_admin_audit_log "
                  + "WHERE action='send_mail_denied' ORDER BY id DESC LIMIT 1");
      ok(
          AdminSupport.scalar(
                  conn, "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action='send_mail_denied'")
              == deniedAuditBefore + 1,
          "quota rejection wrote send_mail_denied audit row");
      ok(
          !deniedRows.isEmpty()
              && "operator".equals(deniedRows.getFirst().get("actor"))
              && String.valueOf(deniedRows.getFirst().get("after_json"))
                  .contains("mail_quota_exceeded"),
          "send_mail_denied audit records actor and mail_quota_exceeded");
      ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after mail quota denial");
    }

    var adminStillAllowed =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "send_mail", "owner", "10", "title", "超管隔离验证", "gold", "10"));
    ok(adminStillAllowed.statusCode() == 200, "super admin mail quota isolated from operator");
  }

  private static void verifyMailMissingCatalogAndCaps(
      Database db, HttpClient adminClient, String base, String aCookie, String csrf)
      throws Exception {
    // Missing ItemInfo table must fail-closed for item attachments while still allowing gold-only
    try (var conn = db.open()) {
      AdminSupport.update(conn, "ALTER TABLE ItemInfo RENAME TO ItemInfo_bak");
    }
    try {
      long mailBefore = countRowsIfTableExists(db, "track2_mail");
      long auditBefore = countRowsIfTableExists(db, "p9_admin_audit_log");
      var noCatalogItemRes =
          post(
              adminClient,
              base + "/api/gm",
              aCookie,
              csrf,
              form(
                  "action",
                  "send_mail",
                  "owner",
                  "10",
                  "item",
                  "Event_Bind_EnhanceStone",
                  "qty",
                  "1"));
      ok(noCatalogItemRes.statusCode() == 400, "missing ItemInfo rejects item attachment 400");
      ok(
          countRowsIfTableExists(db, "track2_mail") == mailBefore
              && countRowsIfTableExists(db, "p9_admin_audit_log") == auditBefore,
          "missing ItemInfo writes zero mail and audit rows");

      var goldOnlyRes =
          post(
              adminClient,
              base + "/api/gm",
              aCookie,
              csrf,
              form("action", "send_mail", "owner", "10", "gold", "50"));
      ok(goldOnlyRes.statusCode() == 200, "gold-only mail allowed even without ItemInfo");
    } finally {
      try (var conn = db.open()) {
        AdminSupport.update(conn, "ALTER TABLE ItemInfo_bak RENAME TO ItemInfo");
      }
    }

    // Aggregate gold/item caps (11 active chars) and recipient count cap (1001 active chars)
    try {
      try (var conn = db.open()) {
        conn.setAutoCommit(false);
        for (int i = 1001; i <= 1009; i++) {
          AdminSupport.update(
              conn,
              "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
                  + "VALUES(?,1,?,'CapChar' || ?,10,1,0,0)",
              i,
              i,
              i);
        }
        conn.commit();
      }
      long mailBeforeCaps = countRowsIfTableExists(db, "track2_mail");
      long auditBeforeCaps = countRowsIfTableExists(db, "p9_admin_audit_log");

      var goldCapRes =
          post(
              adminClient,
              base + "/api/gm",
              aCookie,
              csrf,
              form(
                  "action",
                  "send_mail",
                  "owner",
                  "0",
                  "confirm_broadcast",
                  "true",
                  "gold",
                  "1000000000"));
      ok(goldCapRes.statusCode() == 400, "aggregate gold cap exceeded returns 400");
      ok(
          countRowsIfTableExists(db, "track2_mail") == mailBeforeCaps
              && countRowsIfTableExists(db, "p9_admin_audit_log") == auditBeforeCaps,
          "aggregate gold cap rejection writes zero rows");

      var itemCapRes =
          post(
              adminClient,
              base + "/api/gm",
              aCookie,
              csrf,
              form(
                  "action",
                  "send_mail",
                  "owner",
                  "0",
                  "confirm_broadcast",
                  "true",
                  "gold",
                  "0",
                  "item",
                  "Event_Bind_EnhanceStone",
                  "qty",
                  "9999"));
      ok(itemCapRes.statusCode() == 400, "aggregate item qty cap exceeded returns 400");
      ok(
          countRowsIfTableExists(db, "track2_mail") == mailBeforeCaps
              && countRowsIfTableExists(db, "p9_admin_audit_log") == auditBeforeCaps,
          "aggregate item qty cap rejection writes zero rows");

      try (var conn = db.open()) {
        conn.setAutoCommit(false);
        for (int i = 1010; i <= 2000; i++) {
          AdminSupport.update(
              conn,
              "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
                  + "VALUES(?,1,?,'CapChar' || ?,10,1,0,0)",
              i,
              i,
              i);
        }
        conn.commit();
      }
      var recipientCapRes =
          post(
              adminClient,
              base + "/api/gm",
              aCookie,
              csrf,
              form(
                  "action",
                  "send_mail",
                  "owner",
                  "0",
                  "confirm_broadcast",
                  "true",
                  "gold",
                  "100"));
      ok(recipientCapRes.statusCode() == 400, "recipient cap >1000 rejected 400");
      ok(
          countRowsIfTableExists(db, "track2_mail") == mailBeforeCaps
              && countRowsIfTableExists(db, "p9_admin_audit_log") == auditBeforeCaps,
          "recipient cap rejection writes zero rows");
    } finally {
      try (var conn = db.open()) {
        AdminSupport.update(conn, "DELETE FROM game_character WHERE id >= 1001");
      }
    }


    verifyEscrowedMailRecallBlocked(db, adminClient, base, aCookie, csrf);
  }

  private static void seedEscrowedMailFixture(Database db, MailService mail) throws Exception {
    try (var conn = db.open()) {
      AdminSupport.update(
          conn,
          "CREATE TABLE IF NOT EXISTS ItemInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT,"
              + "MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, Grade TEXT DEFAULT 'RARE',"
              + "MaxStackCount INTEGER DEFAULT 1, MaxPossessionLimit INTEGER DEFAULT 0,"
              + "EquipInfo_MaxDurability REAL DEFAULT 100)");
      AdminSupport.update(
          conn,
          "CREATE TABLE IF NOT EXISTS p4_mail_delivery ("
              + "owner INTEGER NOT NULL, source_key TEXT NOT NULL, mail_id INTEGER NOT NULL UNIQUE,"
              + "PRIMARY KEY(owner,source_key))");
      AdminSupport.update(
          conn,
          "INSERT OR IGNORE INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount)"
              + " VALUES(10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1)");
      AdminSupport.update(conn, "UPDATE game_character SET dia=1000 WHERE id=10");
      AdminSupport.update(conn, "UPDATE game_character SET dia=200 WHERE id=20");
      AdminSupport.update(
          conn,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice)"
              + " VALUES(10,1,0,1001,0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,7,'CRIT+5'),"
              + "(10,2,1,1002,0,'Equip_Blade_01',10,'RARE',90.0,1,0,0,5,'ATK+8')");
    }
    mail.creditQuartz(10L, 500L);
    mail.creditQuartz(20L, 100L);
  }

  private static long[] captureAssetTotals(Database db, MailService mail) throws Exception {
    try (var conn = db.open()) {
      long gold = AdminSupport.scalar(conn, "SELECT SUM(gold) FROM game_character WHERE id IN (10,20)");
      long dia = AdminSupport.scalar(conn, "SELECT SUM(dia) FROM game_character WHERE id IN (10,20)");
      long equip =
          AdminSupport.scalar(
              conn, "SELECT COUNT(*) FROM character_inventory WHERE character_id IN (10,20)");
      return new long[] {gold, dia, mail.getQuartz(10L) + mail.getQuartz(20L), equip};
    }
  }

  private static void verifyEscrowedMailRecallBlocked(
      Database db, HttpClient adminClient, String base, String aCookie, String csrf)
      throws Exception {
    var mail = new MailService(db);
    seedEscrowedMailFixture(db, mail);
    long[] before = captureAssetTotals(db, mail);

    var mixed =
        mail.sendMail(
            10L, "HeroB", "混合玩家邮件", "附带货币与装备", 250L, 120L, 80L,
            List.of(new MailService.AttachmentSpec(0, 0, 1)));
    var plainGold =
        mail.sendMail(10L, "HeroB", "纯金币玩家邮件", "双录金币托管", 300L, 0L, 0L, List.of());
    long auctionMailId =
        TradeModels.runImmediate(
            db,
            conn -> {
              var escrowed = TradeModels.extractItemForEscrow(conn, 10L, 0, 1, 1, 0L);
              AdminSupport.update(conn, "UPDATE game_character SET gold=gold-250 WHERE id=10");
              return MailService.deliverEscrowedItem(
                  conn, 10L, "auction:return:recall-guard-1", "拍卖退回", "流拍退回",
                  250, 0L, 0L, "拍卖行", "AUCTION", escrowed);
            });

    long auditBefore;
    try (var conn = db.open()) {
      auditBefore = AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_admin_audit_log");
    }
    for (long blockedId : new long[] {mixed.mailId(), plainGold.mailId(), auctionMailId}) {
      var res =
          post(
              adminClient, base + "/api/gm", aCookie, csrf,
              form("action", "recall_mail", "mail_id", Long.toString(blockedId)));
      ok(res.statusCode() == 400, "escrowed mail recall rejected 400 mailId=" + blockedId);
      try (var conn = db.open()) {
        ok(
            AdminSupport.scalar(conn, "SELECT deleted FROM track2_mail WHERE id=?", blockedId) == 0,
            "escrowed mail remains undeleted mailId=" + blockedId);
      }
    }
    try (var conn = db.open()) {
      ok(
          AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_admin_audit_log") == auditBefore,
          "rejected escrowed mail recalls write no audit record");
    }

    mail.claimDetailed(20L, mixed.mailId());
    mail.claimDetailed(20L, plainGold.mailId());
    mail.claimDetailed(10L, auctionMailId);
    verifyEscrowedMailConservation(db, mail, before, plainGold.mailId());

    long sysMailId =
        mail.deliver(10L, "sys:recallable:1", "系统补偿", "无托管系统邮件", 100, "", 0);
    long sysAuditBefore;
    try (var conn = db.open()) {
      sysAuditBefore = AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_admin_audit_log");
    }
    var sysRecall =
        post(
            adminClient, base + "/api/gm", aCookie, csrf,
            form("action", "recall_mail", "mail_id", Long.toString(sysMailId)));
    ok(
        sysRecall.statusCode() == 400 && sysRecall.body().contains("invalid_request"),
        "system reward mail recall rejected 400 got=" + sysRecall.statusCode());
    try (var conn = db.open()) {
      ok(
          AdminSupport.scalar(conn, "SELECT deleted FROM track2_mail WHERE id=?", sysMailId) == 0,
          "system reward mail remains undeleted");
      ok(
          AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_admin_audit_log") == sysAuditBefore,
          "rejected system reward mail recall writes no audit record");
    }
    ok(
        mail.deliver(10L, "sys:recallable:1", "系统补偿", "无托管系统邮件", 100, "", 0) == sysMailId,
        "system reward mail idempotent delivery stays intact");
    var sysClaim = mail.claim(10L, sysMailId);
    ok(sysClaim.wallet() >= 100L, "player can still claim protected system reward mail");

    // Defense-in-depth: p4_mail_delivery binding blocks recall even if a dispatch row exists
    long forgedSysMailId =
        mail.deliver(10L, "sys:recallable:forged", "系统奖励", "幂等投递保护", 50, "", 0);
    try (var conn = db.open()) {
      AdminSupport.update(
          conn,
          "INSERT INTO p9_gm_mail_dispatches(mail_id, owner, actor, batch_milestone, sent_at)"
              + " VALUES(?, 10, 'admin', -999999, 1)",
          forgedSysMailId);
    }
    var forgedRecall =
        post(
            adminClient, base + "/api/gm", aCookie, csrf,
            form("action", "recall_mail", "mail_id", Long.toString(forgedSysMailId)));
    ok(
        forgedRecall.statusCode() == 400 && forgedRecall.body().contains("invalid_request"),
        "p4_mail_delivery bound mail rejected even with dispatch row");
    try (var conn = db.open()) {
      ok(
          AdminSupport.scalar(conn, "SELECT deleted FROM track2_mail WHERE id=?", forgedSysMailId)
              == 0,
          "p4_mail_delivery bound mail remains undeleted");
      AdminSupport.update(
          conn, "DELETE FROM p9_gm_mail_dispatches WHERE mail_id=?", forgedSysMailId);
    }

    // Legitimate GM-dispatched unclaimed mail remains recallable via single recall_mail
    var gmSendRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "send_mail", "owner", "10", "title", "GM单封撤回测试", "gold", "321"));
    ok(gmSendRes.statusCode() == 200 && gmSendRes.body().contains("\"sentCount\":1"),
        "gm mail sent status=" + gmSendRes.statusCode() + " body=" + gmSendRes.body());
    long gmMailId;
    try (var conn = db.open()) {
      gmMailId =
          AdminSupport.scalar(
              conn, "SELECT MAX(mail_id) FROM p9_gm_mail_dispatches WHERE owner=10 AND recalled_at IS NULL");
    }
    var gmRecallRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "recall_mail", "mail_id", Long.toString(gmMailId)));
    ok(
        gmRecallRes.statusCode() == 200 && gmRecallRes.body().contains("\"ok\":true"),
        "gm-dispatched mail remains recallable got=" + gmRecallRes.body());
    try (var conn = db.open()) {
      ok(
          AdminSupport.scalar(conn, "SELECT deleted FROM track2_mail WHERE id=?", gmMailId) == 1,
          "recalled gm mail marked deleted=1");
      ok(
          AdminSupport.scalar(
                  conn,
                  "SELECT COUNT(*) FROM p9_gm_mail_dispatches WHERE mail_id=? AND recalled_at IS NOT NULL",
                  gmMailId)
              == 1,
          "recalled gm mail stamps recalled_at");
    }
  }

  private static void verifyEscrowedMailConservation(
      Database db, MailService mail, long[] before, long plainGoldMailId) throws Exception {
    long[] after = captureAssetTotals(db, mail);
    ok(after[0] == before[0], "cross-character gold conserved");
    ok(after[1] == before[1], "cross-character dia conserved");
    ok(after[2] == before[2], "cross-character quartz conserved");
    ok(after[3] == before[3], "cross-character equipment conserved");
    String escrowAcct = "escrow:mail:20:" + plainGoldMailId;
    try (var conn = db.open()) {
      ok(
          AdminSupport.scalar(conn, "SELECT COUNT(*) FROM mail_attachments WHERE state='HELD'")
              == 0,
          "no orphaned HELD mail attachments");
      long openEscrow =
          AdminSupport.scalar(
              conn,
              "SELECT COALESCE(SUM(CASE WHEN sink_account=? AND side=1 THEN delta_amount "
                  + "WHEN source_account=? AND side=-1 THEN delta_amount ELSE 0 END), 0) "
                  + "FROM economy_double_entry_journal",
              escrowAcct,
              escrowAcct);
      ok(openEscrow == 0, "escrow:mail ledger position netted to zero");
    }
  }

  private static void verifyMuteAndBroadcast(
      Database db, HttpClient adminClient, String base, String aCookie, String csrf)
      throws Exception {
    // 7. Live Mute + Kick + Broadcast
    var muteRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "mute", "id", "10", "seconds", "120"));
    ok(muteRes.statusCode() == 200 && ServerTuning.silenced(db, 10), "mute active");
    var unmuteRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "mute", "id", "10", "seconds", "0"));
    ok(unmuteRes.statusCode() == 200 && !ServerTuning.silenced(db, 10), "unmute active");
    verifyMuteColdCacheAuditAndConcurrency(db, adminClient, base, aCookie, csrf);
    var bcRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "broadcast", "message", "服务器将在 5 分钟后维护"));
    ok(bcRes.statusCode() == 200, "broadcast ok");
  }

  private static void verifyMuteColdCacheAuditAndConcurrency(
      Database db, HttpClient adminClient, String base, String aCookie, String csrf)
      throws Exception {
    long presetUntil = 9999999999L;
    try (var conn = db.open()) {
      AdminSupport.update(
          conn,
          "INSERT INTO p9_character_mutes(character_id,mute_until,updated_at,updated_by) "
              + "VALUES(?,?,?,?) ON CONFLICT(character_id) DO UPDATE SET "
              + "mute_until=excluded.mute_until,updated_at=excluded.updated_at,"
              + "updated_by=excluded.updated_by",
          10L,
          presetUntil,
          AdminSupport.now(),
          "external_seed");
    }
    ok(!ServerTuning.silenced(db, 10), "cold cache does not contain seeded mute");
    var clearColdRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "mute", "id", "10", "seconds", "0"));
    ok(clearColdRes.statusCode() == 200 && !ServerTuning.silenced(db, 10), "clear cold mute ok");
    try (var conn = db.open()) {
      var auditRows =
          AdminSupport.rows(
              conn,
              "SELECT before_json, after_json FROM p9_admin_audit_log "
                  + "WHERE action='mute' AND target='char:10' ORDER BY id DESC LIMIT 1");
      ok(auditRows.size() == 1, "cold mute audit row exists");
      ok(
          ("{\"mute_until\":" + presetUntil + "}").equals(auditRows.get(0).get("before_json")),
          "cold cache mute audit before_json matches DB preset");
      ok(
          "{\"mute_until\":0}".equals(auditRows.get(0).get("after_json")),
          "cold cache mute audit after_json is 0");
    }

    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      for (int round = 0; round < 12; round++) {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
          String secs = (i % 2 == 0) ? "300" : "0";
          futures.add(
              pool.submit(
                  () -> {
                    start.await();
                    return post(
                        adminClient,
                        base + "/api/gm",
                        aCookie,
                        csrf,
                        form("action", "mute", "id", "10", "seconds", secs));
                  }));
        }
        start.countDown();
        for (var f : futures) {
          ok(f.get().statusCode() == 200, "concurrent mute/unmute 200");
        }
        boolean dbSilenced;
        try (var conn = db.open()) {
          var muteRows =
              AdminSupport.rows(
                  conn, "SELECT mute_until FROM p9_character_mutes WHERE character_id=?", 10L);
          dbSilenced =
              !muteRows.isEmpty()
                  && ((Number) muteRows.get(0).get("mute_until")).longValue() > AdminSupport.now();
        }
        ok(
            ServerTuning.silenced(db, 10) == dbSilenced,
            "concurrent mute/unmute cache matches DB on round " + round);
      }
    } finally {
      pool.shutdownNow();
    }
    var cleanupRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "mute", "id", "10", "seconds", "0"));
    ok(cleanupRes.statusCode() == 200 && !ServerTuning.silenced(db, 10), "cleanup unmute ok");
  }

  private static void verifyTemporaryBanLifecycle(
      Database db, HttpClient adminClient, String base, String aCookie, String csrf)
      throws Exception {
    // 8. Live Fair-Play Ban + isBanned check + Unban + Auto-Suspend enforcement
    ok(!FairPlayBanStore.isBanned(db, "player1", 10, "192.168.1.50"), "initially not banned");
    var banRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form(
                "action",
                "ban",
                "target_type",
                "ACCOUNT",
                "target_value",
                "player1",
                "duration",
                "3600",
                "reason",
                "测试封禁"));
    ok(banRes.statusCode() == 200, "ban ok");
    long banId = extractJsonLong(banRes.body(), "banId");
    ok(FairPlayBanStore.isBanned(db, "player1", 0, ""), "account ban active immediately");
    var bansView = get(adminClient, base + "/api/view?view=bans&active=true", aCookie);
    ok(
        bansView.statusCode() == 200 && bansView.body().contains("player1"),
        "bans view lists player1 got=" + bansView.statusCode() + " body=" + bansView.body());

    var unbanRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "unban", "ban_id", Long.toString(banId)));
    ok(unbanRes.statusCode() == 200, "unban ok");
    ok(!FairPlayBanStore.isBanned(db, "player1", 0, ""), "account unbanned");
  }

  private static void verifyAutomaticSuspension(Database db, SessionManager sessions)
      throws Exception {
    FairPlayBanStore.bindSessions(db, sessions);

    // Synchronous revocation visibility on kickMatching without waiting for async Netty close
    var p1Channel = new EmbeddedChannel();
    var p1Session = new Session(sessions.nextId(), p1Channel, Stage.GAME);
    p1Session.account("player1");
    sessions.add(p1Session);
    try {
      int kicked = FairPlayBanStore.kickMatching(sessions, "ACCOUNT", "player1");
      ok(kicked == 1, "kickMatching matched player1 session");
      ok(p1Session.isRevoked(), "kickMatching synchronously sets session revoked=true");
    } finally {
      sessions.remove(p1Session);
      p1Channel.finishAndReleaseAll();
    }

    // Auto-suspend enforcement with sessions=null resolves bound SessionManager and revokes all sibling sessions
    var p2ChannelA = new EmbeddedChannel();
    var p2ChannelB = new EmbeddedChannel();
    var p2SessionA = new Session(sessions.nextId(), p2ChannelA, Stage.GAME);
    var p2SessionB = new Session(sessions.nextId(), p2ChannelB, Stage.GATEWAY);
    p2SessionA.account("player2");
    p2SessionB.account("player2");
    sessions.add(p2SessionA);
    sessions.add(p2SessionB);
    try {
      var fp = new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
      var hardSig = CombatConsistencyValidator.damage(50000, 1000); // hard 50x spike -> AUTO_SUSPEND
      var dec = fp.assess(20, 5000, hardSig);
      ok(
          dec.grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND,
          "hard damage triggers AUTO_SUSPEND");
      long autoBanId =
          FairPlayBanStore.enforceDecision(db, null, dec, "player2", "10.0.0.5", true);
      ok(autoBanId > 0, "auto-suspend persisted ban");
      try (var conn = db.open()) {
        var ev =
            AdminSupport.rows(
                    conn,
                    "SELECT account,ip,ban_id,digest_ver FROM p9_fairplay_evidence ORDER BY id DESC LIMIT 1")
                .getFirst();
        ok("player2".equals(ev.get("account")), "evidence row binds account");
        ok("10.0.0.5".equals(ev.get("ip")), "evidence row binds ip");
        ok(((Number) ev.get("ban_id")).longValue() == autoBanId, "evidence row binds ban_id");
        ok(((Number) ev.get("digest_ver")).intValue() == 2, "evidence row uses digest_ver=2");
      }
      ok(p2SessionA.isRevoked(), "sibling game session revoked when enforceDecision receives sessions=null");
      ok(p2SessionB.isRevoked(), "sibling gateway session revoked when enforceDecision receives sessions=null");
      ok(
          FairPlayBanStore.isBanned(db, "player2", 20, "10.0.0.5"),
          "auto-suspended player2 blocked at login");
      ok(
          FairPlayBanStore.activeBan(db, "player2", 0L, "10.0.0.5") != null,
          "auto-suspended player2 intercepted on switch-channel ban check");
    } finally {
      sessions.remove(p2SessionA);
      sessions.remove(p2SessionB);
      p2ChannelA.finishAndReleaseAll();
      p2ChannelB.finishAndReleaseAll();
    }
  }

  private static void verifyConcurrentEnforceDecision(Database db, SessionManager sessions)
      throws Exception {
    int threads = 8;
    int perThread = 10;
    long evidenceBefore;
    long bansBefore;
    try (var conn = db.open()) {
      evidenceBefore = AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_fairplay_evidence");
      bansBefore = AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_fairplay_bans");
    }
    var startGate = new CountDownLatch(1);
    var errors = new ConcurrentLinkedQueue<Throwable>();
    var pool = Executors.newFixedThreadPool(threads);
    var futures = new ArrayList<Future<?>>();
    for (int t = 0; t < threads; t++) {
      int workerId = t;
      futures.add(
          pool.submit(
              () -> runEnforceWorker(db, sessions, workerId, perThread, startGate, errors)));
    }
    startGate.countDown();
    for (var future : futures) {
      future.get(30, TimeUnit.SECONDS);
    }
    pool.shutdown();
    ok(errors.isEmpty(), "concurrent enforceDecision errors: " + errors);
    long expectedDelta = (long) threads * perThread;
    try (var conn = db.open()) {
      ok(FairPlayEnforcementEngine.verifyJournal(conn), "concurrent enforceDecision chain valid");
      ok(
          AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_fairplay_evidence")
              == evidenceBefore + expectedDelta,
          "concurrent enforceDecision evidence delta");
      ok(
          AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_fairplay_bans")
              == bansBefore + expectedDelta,
          "concurrent enforceDecision bans delta");
    }
  }

  private static void runEnforceWorker(
      Database db,
      SessionManager sessions,
      int workerId,
      int perThread,
      CountDownLatch startGate,
      ConcurrentLinkedQueue<Throwable> errors) {
    try {
      startGate.await(10, TimeUnit.SECONDS);
      var fp = new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
      for (int i = 0; i < perThread; i++) {
        var sig = CombatConsistencyValidator.damage(60_000 + workerId * 100 + i, 1_000);
        var dec = fp.assess(20_000L + workerId * 100L + i, 60_000L + workerId * 100L + i, sig);
        long banId =
            FairPlayBanStore.enforceDecision(
                db, sessions, dec, "conc_" + workerId + "_" + i, "10.0.1." + workerId, true);
        if (banId <= 0) {
          throw new AssertionError("expected persisted banId > 0");
        }
      }
    } catch (Throwable failure) {
      errors.add(failure);
    }
  }

  private static void verifyEnforceDecisionRollbackAndSingleObservation(
      Database db, SessionManager sessions) throws Exception {
    long evidenceBefore;
    long bansBefore;
    try (var conn = db.open()) {
      evidenceBefore = AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_fairplay_evidence");
      bansBefore = AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_fairplay_bans");
    }
    long obsBefore = SessionObservations.revision(db);
    var fp = new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
    var badSig = CombatConsistencyValidator.damage(99_999, 1_000);
    var badDec = fp.assess(99_001, 90_000, badSig);
    boolean threw = false;
    try {
      FairPlayBanStore.enforceDecision(db, sessions, badDec, "x".repeat(200), "", true);
    } catch (IllegalArgumentException expected) {
      threw = true;
      ok(
          SessionObservations.revision(db) == obsBefore,
          "failed enforceDecision must not pre-write SessionObservations");
      // Mirror StageProjectileContact.recordIntegrityViolation fallback branch
      SessionObservations.add(db, badDec);
    }
    ok(threw, "over-length account triggers ban validation failure");
    ok(
        SessionObservations.revision(db) == obsBefore + 1,
        "fallback observation recorded exactly once (no double-write)");
    try (var conn = db.open()) {
      ok(
          AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_fairplay_evidence") == evidenceBefore,
          "evidence rolled back on ban failure");
      ok(
          AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_fairplay_bans") == bansBefore,
          "bans unchanged on ban failure");
      ok(FairPlayEnforcementEngine.verifyJournal(conn), "journal intact after rollback");
    }
  }

  private static void verifyBanDimensionsNormalizationAndFailClosed(Path dir) throws Exception {
    Path isolatedDbFile = dir.resolve("fairplay-ban-isolation.db");
    Database isolatedDb = new Database(isolatedDbFile.toString());
    try {
      // Empty DB read path must return null and must not trigger DDL table creation
      ok(
          FairPlayBanStore.activeBan(isolatedDb, "player1", 0L, "") == null,
          "empty db activeBan returns null");
      try (var conn = isolatedDb.open()) {
        ok(
            AdminSupport.scalar(
                    conn,
                    "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_fairplay_bans'")
                == 0,
            "activeBan read path does not create p9_fairplay_bans");
      }

      // Case 1: CHARACTER=42 dimension isolation between gateway login (0L) and role selection (42L)
      try (var conn = isolatedDb.open()) {
        long charBanId =
            FairPlayBanStore.ban(conn, "CHARACTER", "42", 3600, "char_violation", "gm");
        ok(charBanId > 0, "character ban persisted");
      }
      ok(
          FairPlayBanStore.activeBan(isolatedDb, "player1", 0L, "") == null,
          "gateway login for owner account does not hit character ban");
      ok(
          FairPlayBanStore.activeBan(isolatedDb, "acctA", 0L, "") == null,
          "gateway login acctA with 0L not blocked by character ban");
      ok(
          FairPlayBanStore.activeBan(isolatedDb, "player2", 0L, "") == null,
          "innocent accountId=42 gateway login not falsely blocked");
      Map<String, Object> charHit = FairPlayBanStore.activeBan(isolatedDb, "player1", 42L, "");
      ok(
          charHit != null
              && "CHARACTER".equals(charHit.get("target_type"))
              && "42".equals(charHit.get("target_value")),
          "role selection hits CHARACTER=42 ban");
      ok(
          FairPlayBanStore.activeBan(isolatedDb, "acctB", 42L, "") != null,
          "role selection acctB with characterId=42 hits ban");
      ok(
          FairPlayBanStore.activeBan(isolatedDb, "player1", 43L, "") == null,
          "other character on same account not blocked");

      // Case 2: ACCOUNT case normalization & legacy mixed-case compatibility
      try (var conn = isolatedDb.open()) {
        long accBan1 = FairPlayBanStore.ban(conn, "ACCOUNT", "Player1", 3600, "case_ban", "gm");
        ok(accBan1 > 0, "account ban Player1 persisted");
        var stored =
            AdminSupport.rows(
                conn, "SELECT target_value FROM p9_fairplay_bans WHERE id=?", accBan1);
        ok(
            !stored.isEmpty() && "player1".equals(stored.getFirst().get("target_value")),
            "ACCOUNT ban target_value normalized to lowercase");
        long accBan2 = FairPlayBanStore.ban(conn, "ACCOUNT", "hero01", 3600, "case_ban2", "gm");
        ok(accBan2 > 0, "account ban hero01 persisted");
        // Direct-insert legacy mixed-case row
        AdminSupport.update(
            conn,
            "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active)"
                + " VALUES(?,0,'ACCOUNT','LegacyHero02','legacy_ban','gm',1)",
            AdminSupport.now());
      }
      ok(FairPlayBanStore.isBanned(isolatedDb, "player1", 0L, ""), "lowercase player1 banned");
      ok(FairPlayBanStore.isBanned(isolatedDb, "PLAYER1", 0L, ""), "uppercase PLAYER1 banned");
      ok(FairPlayBanStore.isBanned(isolatedDb, "Player1", 0L, ""), "mixed-case Player1 banned");
      ok(FairPlayBanStore.isBanned(isolatedDb, "Hero01", 0L, ""), "Hero01 matches hero01 ban");
      ok(
          FairPlayBanStore.isBanned(isolatedDb, "legacyhero02", 0L, "")
              && FairPlayBanStore.isBanned(isolatedDb, "LEGACYHERO02", 0L, "")
              && FairPlayBanStore.isBanned(isolatedDb, "LegacyHero02", 0L, ""),
          "legacy mixed-case account row matched case-insensitively");

      // Case 2b: IP dual-stack normalization (IPv4 <-> IPv4-mapped IPv6, brackets, zone ID, kickMatching)
      long ipv4BanId;
      long mappedBanId;
      long ipv6BanId;
      try (var conn = isolatedDb.open()) {
        ipv4BanId = FairPlayBanStore.ban(conn, "IP", "192.168.1.50", 3600, "ipv4_ban", "gm");
        ok(ipv4BanId > 0, "IPv4 ban persisted");
        mappedBanId =
            FairPlayBanStore.ban(conn, "IP", "::ffff:192.168.1.51", 3600, "mapped_ban", "gm");
        ok(mappedBanId > 0, "IPv4-mapped IPv6 ban persisted");
        var storedMapped =
            AdminSupport.rows(
                conn, "SELECT target_value FROM p9_fairplay_bans WHERE id=?", mappedBanId);
        ok(
            !storedMapped.isEmpty() && "192.168.1.51".equals(storedMapped.getFirst().get("target_value")),
            "IPv4-mapped IPv6 ban normalized to plain IPv4 on write");
        ipv6BanId =
            FairPlayBanStore.ban(conn, "IP", "[2001:DB8::1%eth0]", 3600, "ipv6_ban", "gm");
        var storedIpv6 =
            AdminSupport.rows(
                conn, "SELECT target_value FROM p9_fairplay_bans WHERE id=?", ipv6BanId);
        ok(
            !storedIpv6.isEmpty() && "2001:db8::1".equals(storedIpv6.getFirst().get("target_value")),
            "native IPv6 normalized to lowercase without brackets/zone");
        // Direct-insert legacy ::FFFF: row
        AdminSupport.update(
            conn,
            "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active)"
                + " VALUES(?,0,'IP','::FFFF:192.168.1.52','legacy_mapped_ban','gm',1)",
            AdminSupport.now());
      }
      Map<String, Object> hitIpv4 = FairPlayBanStore.activeBan(isolatedDb, "", 0L, "192.168.1.50");
      Map<String, Object> hitMappedLower =
          FairPlayBanStore.activeBan(isolatedDb, "", 0L, "::ffff:192.168.1.50");
      Map<String, Object> hitMappedUpper =
          FairPlayBanStore.activeBan(isolatedDb, "", 0L, "::FFFF:192.168.1.50");
      Map<String, Object> hitMappedBracketZone =
          FairPlayBanStore.activeBan(isolatedDb, "", 0L, "[::ffff:192.168.1.50%0]");
      ok(
          hitIpv4 != null
              && hitMappedLower != null
              && hitMappedUpper != null
              && hitMappedBracketZone != null
              && ((Number) hitIpv4.get("id")).longValue() == ipv4BanId
              && ((Number) hitMappedLower.get("id")).longValue() == ipv4BanId
              && ((Number) hitMappedUpper.get("id")).longValue() == ipv4BanId
              && ((Number) hitMappedBracketZone.get("id")).longValue() == ipv4BanId,
          "IPv4 ban hits identically for 192.168.1.50, ::ffff:, ::FFFF:, and bracket+zone forms");

      Map<String, Object> hitReverse =
          FairPlayBanStore.activeBan(isolatedDb, "", 0L, "192.168.1.51");
      ok(
          hitReverse != null && ((Number) hitReverse.get("id")).longValue() == mappedBanId,
          "banning ::ffff:192.168.1.51 matches query for 192.168.1.51");

      ok(
          FairPlayBanStore.activeBan(isolatedDb, "", 0L, "192.168.1.52") != null
              && FairPlayBanStore.activeBan(isolatedDb, "", 0L, "::ffff:192.168.1.52") != null,
          "legacy ::FFFF: IP row matched by both IPv4 and mapped IPv6 queries");

      Map<String, Object> hitIpv6 =
          FairPlayBanStore.activeBan(isolatedDb, "", 0L, "[2001:DB8::1]");
      ok(
          hitIpv6 != null && ((Number) hitIpv6.get("id")).longValue() == ipv6BanId,
          "native IPv6 ban matched without stripping valid prefix");

      ok(
          FairPlayBanStore.activeBan(isolatedDb, "", 0L, "   ") == null
              && FairPlayBanStore.activeBan(isolatedDb, "", 0L, "[]") == null
              && FairPlayBanStore.activeBan(isolatedDb, "", 0L, "%eth0") == null,
          "blank/empty normalized IP does not match any ban");

      verifyIpKickMatchingDualStack();
    } finally {
      isolatedDb.close();
    }

    // Case 3: Closed Database triggers Fail-Closed by default and Fail-Open only when explicitly disabled
    Map<String, Object> failClosedHit = FairPlayBanStore.activeBan(isolatedDb, "player1", 0L, "");
    ok(
        failClosedHit != null
            && Long.valueOf(-1L).equals(failClosedHit.get("id"))
            && "fairplay_store_unavailable".equals(failClosedHit.get("reason")),
        "closed db triggers Fail-Closed block by default");
    ok(FairPlayBanStore.isBanned(isolatedDb, "player1", 0L, ""), "isBanned true on closed db");

    String prevProp = System.getProperty("jfzr.p9.banCheckFailClosed");
    try {
      System.setProperty("jfzr.p9.banCheckFailClosed", "false");
      ok(
          FairPlayBanStore.activeBan(isolatedDb, "player1", 0L, "") == null,
          "explicit banCheckFailClosed=false degrades to null");
      ok(
          !FairPlayBanStore.isBanned(isolatedDb, "player1", 0L, ""),
          "isBanned false when banCheckFailClosed=false");
    } finally {
      if (prevProp == null) {
        System.clearProperty("jfzr.p9.banCheckFailClosed");
      } else {
        System.setProperty("jfzr.p9.banCheckFailClosed", prevProp);
      }
    }
  }

  private static EmbeddedChannel channelWithRemote(SocketAddress remote) {
    return new EmbeddedChannel() {
      @Override
      protected SocketAddress remoteAddress0() {
        return remote;
      }
    };
  }

  private static void verifyIpKickMatchingDualStack() throws Exception {
    SessionManager sm = new SessionManager();
    EmbeddedChannel chIpv4 =
        channelWithRemote(
            new InetSocketAddress(InetAddress.getByAddress(new byte[] {(byte) 192, (byte) 168, 1, 50}), 40001));
    EmbeddedChannel chMapped =
        channelWithRemote(InetSocketAddress.createUnresolved("::FFFF:192.168.1.60", 40002));
    try {
      Session sIpv4 = new Session("ip-kick-1", chIpv4, Stage.GAME);
      Session sMapped = new Session("ip-kick-2", chMapped, Stage.GAME);
      sm.add(sIpv4);
      sm.add(sMapped);

      int kicked1 = FairPlayBanStore.kickMatching(sm, "IP", "::ffff:192.168.1.50");
      ok(kicked1 == 1 && sIpv4.isRevoked() && !chIpv4.isOpen(),
          "kickMatching(::ffff:192.168.1.50) kicks IPv4 session");
      ok(!sMapped.isRevoked() && chMapped.isOpen(), "other IP session unaffected");

      int kicked2 = FairPlayBanStore.kickMatching(sm, "IP", "192.168.1.60");
      ok(kicked2 == 1 && sMapped.isRevoked() && !chMapped.isOpen(),
          "kickMatching(192.168.1.60) kicks IPv4-mapped IPv6 session");
    } finally {
      chIpv4.finishAndReleaseAll();
      chMapped.finishAndReleaseAll();
    }
  }

  private static void verifyGatewayAndRoleSelectionBanRevocation(Path dir) throws Exception {
    Path dbPath = dir.resolve("ban-revoke-handler.db");
    ServerConfig config =
        new ServerConfig(
            "127.0.0.1", 23333, 23332, 23331,
            dbPath.toString(), dir.toString(), ServerConfig.FrameMode.FRAMED, 4096,
            "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
            false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
            SoloBalance.VANILLA);
    Database handlerDb = new Database(dbPath.toString(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      handlerDb.applySchema();
      String pwHash = GatewayHandler.hashSaltedPassword("TestPass#2026");
      try (var conn = handlerDb.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE IF NOT EXISTS login_channel(number INTEGER, id TEXT PRIMARY KEY, title TEXT, enabled INTEGER, capacity INTEGER, min_pvp_point INTEGER, max_pvp_point INTEGER, property_id TEXT, crowded_low INTEGER, crowded_high INTEGER)");
        stmt.execute("CREATE TABLE IF NOT EXISTS login_protocol_config(key TEXT PRIMARY KEY, value TEXT NOT NULL, evidence TEXT NOT NULL)");
        stmt.execute("CREATE TABLE IF NOT EXISTS account_login_profile(account_id INTEGER PRIMARY KEY, premium_slots INTEGER NOT NULL DEFAULT 0, kirenos_spent_fatigue INTEGER NOT NULL DEFAULT 0, is_returnee INTEGER NOT NULL DEFAULT 0, return_expiration TEXT, returnee_grade INTEGER NOT NULL DEFAULT 0, yesterday_fatigue_used INTEGER NOT NULL DEFAULT 0, return_attend_count INTEGER NOT NULL DEFAULT 0, returnee_fatigue_seed_grade INTEGER NOT NULL DEFAULT 0, leave_days INTEGER NOT NULL DEFAULT 0)");
        stmt.execute("CREATE TABLE IF NOT EXISTS account_item_package_fever(account_id INTEGER NOT NULL, package_id INTEGER NOT NULL, point INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(account_id,package_id))");
        stmt.execute("INSERT OR IGNORE INTO login_channel VALUES(1,'local-game','LocalGame',1,1000,0,0,'prop',100,800)");
        stmt.execute("INSERT OR IGNORE INTO login_protocol_config VALUES('default.channel.id','local-game','test'),('world.id','local-world','test'),('payments.url','','test'),('portal.id','','test'),('gateway.channel.id','local-login','test'),('period.event.elapsed.day','0','test')");
        AdminSupport.update(
            conn,
            "INSERT INTO account(id,login,password_hash,publisher) VALUES(101,'banned_gw',?,'tencent')",
            pwHash);
        AdminSupport.update(
            conn,
            "INSERT INTO account(id,login,password_hash,publisher) VALUES(102,'char_ban_acct',?,'tencent')",
            pwHash);
        AdminSupport.update(
            conn,
            "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
                + "VALUES(501,102,0,'BannedHero',20,1,0,100)");
        FairPlayBanStore.ban(conn, "ACCOUNT", "banned_gw", 3600, "gw_ban", "gm");
        FairPlayBanStore.ban(conn, "CHARACTER", "501", 3600, "char_ban", "gm");
      }

      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      ctx = ctor.newInstance(config, handlerDb);

      // 1) GatewayHandler: banned account logon revokes session immediately and blocks follow-up packets
      GatewayHandler gatewayHandler = new GatewayHandler(ctx);
      EmbeddedChannel gwCh = new EmbeddedChannel();
      try {
        Session gwSession = new Session("gw-ban-1", gwCh, Stage.GATEWAY);
        gatewayHandler.onPacket(gwSession, buildLogonPacket("banned_gw", "TestPass#2026"));
        ok(gwSession.isRevoked(), "GatewayHandler sets session revoked immediately on activeBan");
        ok(!gwCh.isOpen(), "GatewayHandler closes channel on activeBan");
        drainOutbound(gwCh);

        // Follow-up pipelined business packet on same revoked session must not enter business routing
        gatewayHandler.onPacket(gwSession, new Packet(63239, new byte[0]));
        ok(
            drainOutbound(gwCh) == 0 && !gwSession.accountOptionSent(),
            "GatewayHandler drops follow-up packet on revoked session");
      } finally {
        gwCh.finishAndReleaseAll();
      }

      // 2) RoleSelection (via GameHandler): banned character selection revokes session and blocks follow-up
      GameHandler gameHandler = new GameHandler(ctx);
      EmbeddedChannel gameCh = new EmbeddedChannel();
      try {
        Session gameSession = new Session("game-ban-1", gameCh, Stage.GAME);
        ctx.sessions().add(gameSession);
        gameHandler.onPacket(gameSession, issueSwitchPacket(ctx, "char_ban_acct"));
        ok(!gameSession.isRevoked() && gameCh.isOpen(), "unbanned account enters game stage");
        drainOutbound(gameCh);

        gameHandler.onPacket(gameSession, buildSelectPlayerPacket("BannedHero"));
        ok(gameSession.isRevoked(), "RoleSelection sets session revoked immediately on character ban");
        ok(gameSession.characterId() <= 0, "banned character was not selected");
        ok(!gameCh.isOpen(), "RoleSelection closes channel on character ban");
        drainOutbound(gameCh);

        // Follow-up pipelined packet on same revoked session must not enter business routing
        gameHandler.onPacket(gameSession, new Packet(43611, new byte[0]));
        ok(drainOutbound(gameCh) == 0, "GameHandler drops follow-up packet on revoked session");
        ctx.sessions().remove(gameSession);
      } finally {
        gameCh.finishAndReleaseAll();
      }
    } finally {
      if (ctx != null) {
        ctx.close();
      } else {
        handlerDb.close();
      }
    }
  }

  private static Packet buildLogonPacket(String account, String password) {
    PacketWriter w = new PacketWriter();
    writeWide(w, account);
    writeWide(w, "");
    writeNarrow(w, password);
    w.u8(0);
    w.u8(0);
    writeNarrow(w, "");
    return new Packet(28971, w.toByteArray());
  }

  private static Packet buildSelectPlayerPacket(String characterName) {
    PacketWriter w = new PacketWriter();
    writeWide(w, characterName);
    return new Packet(36015, w.toByteArray());
  }

  private static Packet issueSwitchPacket(GameContext ctx, String account) {
    EmbeddedChannel gwCh = new EmbeddedChannel();
    try {
      Session gwSession = new Session("gw-switch-" + account, gwCh, Stage.GATEWAY);
      gwSession.account(account);
      Packet allow = ctx.loginFrames().allowSwitchChannel(gwSession);
      PacketReader reader = new PacketReader(allow.body());
      reader.u32();
      String channelId = readWide(reader);
      String accountId = readWide(reader);
      String sessionKey = readWide(reader);
      PacketWriter writer = new PacketWriter();
      writeWide(writer, channelId);
      writeWide(writer, accountId);
      writeWide(writer, sessionKey);
      return new Packet(46725, writer.toByteArray());
    } finally {
      gwCh.finishAndReleaseAll();
    }
  }

  private static String readWide(PacketReader reader) {
    int count = reader.u16();
    byte[] raw = reader.bytes(count * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static void writeWide(PacketWriter writer, String text) {
    byte[] utf16 = text.getBytes(StandardCharsets.UTF_16LE);
    writer.u16(text.length() + 1);
    writer.bytes(utf16);
    writer.u16(0);
  }

  private static void writeNarrow(PacketWriter writer, String text) {
    byte[] bytes = text.getBytes(StandardCharsets.ISO_8859_1);
    writer.u16(bytes.length + 1);
    writer.bytes(bytes);
    writer.u8(0);
  }

  private static int drainOutbound(EmbeddedChannel channel) {
    channel.runPendingTasks();
    int count = 0;
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        buf.release();
      }
      count++;
    }
    return count;
  }

  private static void verifyCrossRoomRiskRegistryAndEpoch(
      Database db, SessionManager sessions, Path dir) throws Exception {
    var policy = FairPlayEnforcementEngine.Policy.standard();
    var roomOne = new org.jfzr.protocol.StageCombatState();
    var roomTwo = new org.jfzr.protocol.StageCombatState();
    ok(roomOne != roomTwo, "simulated room recreation uses distinct StageCombatState");

    var engineRoom1 = FairPlayRiskRegistry.engineFor(db, "PlayerCross", 101L, policy);
    var engineRoom2 = FairPlayRiskRegistry.engineFor(db, "  playercross ", 102L, policy);
    ok(engineRoom1 == engineRoom2, "same account across rooms and characters shares risk engine");

    long epochMs = System.currentTimeMillis();
    var soft = new Signal(Signal.Kind.DAMAGE, 40, 1300, 1000, false);
    FairPlayEnforcementEngine.Decision last = null;
    for (int i = 0; i < 6; i++) {
      long charId = (i % 2 == 0) ? 101L : 102L;
      var engine = FairPlayRiskRegistry.engineFor(db, "PlayerCross", charId, policy);
      last = engine.assessMonotonic(charId, epochMs + i * 30_000L, soft);
    }
    ok(
        last != null
            && last.grade() == FairPlayEnforcementEngine.Grade.QUARANTINE
            && last.at() >= epochMs,
        "cross-room/cross-character accumulation reaches QUARANTINE with Unix epoch ms");

    var rolledBack = engineRoom2.assessMonotonic(102L, epochMs, soft);
    ok(rolledBack.at() == last.at(), "monotonic clock resists rollback in shared engine");
    long banId =
        FairPlayBanStore.enforceDecision(db, sessions, rolledBack, "PlayerCross", "10.0.0.9", true);
    ok(banId > 0 && FairPlayBanStore.isBanned(db, "PlayerCross", 102L, ""),
        "shared account quarantine persisted to ban store");

    var fallbackA = FairPlayRiskRegistry.engineFor(db, "  ", 201L, policy);
    var fallbackB = FairPlayRiskRegistry.engineFor(db, "", 202L, policy);
    var fallbackAReuse = FairPlayRiskRegistry.engineFor(db, null, 201L, policy);
    ok(fallbackA == fallbackAReuse && fallbackA != fallbackB,
        "blank account falls back to char:<id>");

    Path otherDbPath = dir.resolve("isolated-risk.db");
    try (Database otherDb = new Database(otherDbPath.toString())) {
      var isolated = FairPlayRiskRegistry.engineFor(otherDb, "PlayerCross", 101L, policy);
      ok(isolated != engineRoom1, "distinct Database instances isolate risk registries");
      var freshDec = isolated.assessMonotonic(101L, epochMs, soft);
      ok(freshDec.grade() == FairPlayEnforcementEngine.Grade.OBSERVE,
          "isolated Database starts with clean score");
    }
  }

  private static void verifyInGameGmAuthBoundaryAndAuditFlood(
      Database db,
      SessionManager sessions,
      HttpClient adminClient,
      String base,
      String aCookie,
      String csrf)
      throws Exception {
    Session normalSession = new Session(sessions.nextId(), null, Stage.GAME);
    normalSession.account("player1");
    normalSession.characterId(10);

    long auditBeforePrefix;
    try (var conn = db.open()) {
      auditBeforePrefix = AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_admin_audit_log");
    }
    var gmFoo = LiveGmOperator.dispatchInGameGmCommand(normalSession, "/gmfoo");
    var gmStatusMerged = LiveGmOperator.dispatchInGameGmCommand(normalSession, "/gmstatus");
    ok(
        Boolean.FALSE.equals(gmFoo.get("ok")) && "not_gm_command".equals(gmFoo.get("error")),
        "/gmfoo returns not_gm_command");
    ok(
        Boolean.FALSE.equals(gmStatusMerged.get("ok"))
            && "not_gm_command".equals(gmStatusMerged.get("error")),
        "/gmstatus returns not_gm_command");
    try (var conn = db.open()) {
      ok(
          AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_admin_audit_log") == auditBeforePrefix,
          "/gmfoo and /gmstatus write zero audit rows");
    }

    // Grant GM_OPERATOR, verify revoked session and banned account are denied, unban restores
    LiveGmOperator.grantGmRole(db, "player1", "GM_OPERATOR", "admin");
    Session revokedGm = new Session(sessions.nextId(), null, Stage.GAME);
    revokedGm.account("player1");
    revokedGm.characterId(10);
    revokedGm.revoke();
    var revokedRes = LiveGmOperator.dispatchInGameGmCommand(revokedGm, "/gm status");
    ok(
        Boolean.FALSE.equals(revokedRes.get("ok"))
            && "access_denied".equals(revokedRes.get("error")),
        "revoked GM session denied on /gm status");

    Session activeGm = new Session(sessions.nextId(), null, Stage.GAME);
    activeGm.account("player1");
    activeGm.characterId(10);
    long gmBanId;
    try (var conn = db.open()) {
      gmBanId = FairPlayBanStore.ban(conn, "ACCOUNT", "player1", 3600, "gm_account_ban", "admin");
    }
    var bannedRes = LiveGmOperator.dispatchInGameGmCommand(activeGm, "/gm status");
    ok(
        Boolean.FALSE.equals(bannedRes.get("ok"))
            && "access_denied".equals(bannedRes.get("error")),
        "banned GM account denied on /gm status");
    try (var conn = db.open()) {
      ok(FairPlayBanStore.unban(conn, gmBanId, "admin"), "unban GM account");
    }
    var unbannedRes = LiveGmOperator.dispatchInGameGmCommand(activeGm, "/gm status");
    ok(Boolean.TRUE.equals(unbannedRes.get("ok")), "unbanned GM account restored on /gm status");
    var auditRes = LiveGmOperator.dispatchInGameGmCommand(activeGm, "/gm audit");
    ok(
        Boolean.TRUE.equals(auditRes.get("ok"))
            && "audit".equals(auditRes.get("action"))
            && Boolean.TRUE.equals(auditRes.get("evidenceChainOk"))
            && Boolean.TRUE.equals(auditRes.get("auditChainOk")),
        "authorized GM can invoke read-only /gm audit with healthy dual-chain status");

    // Real rates mutation followed by 205 unauthorized /gm notice spam attempts
    var rateRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "rates", "key", "gold", "value", "2.5"));
    ok(rateRes.statusCode() == 200 && rateRes.body().contains("\"ok\":true"), "rates update ok");

    long deniedBefore;
    try (var conn = db.open()) {
      deniedBefore =
          AdminSupport.scalar(
              conn, "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action='gm_denied'");
    }
    Session attacker = new Session(sessions.nextId(), null, Stage.GAME);
    attacker.account("spam_attacker");
    attacker.characterId(777);
    for (int i = 0; i < 205; i++) {
      var res = LiveGmOperator.dispatchInGameGmCommand(attacker, "/gm notice spam");
      ok(
          Boolean.FALSE.equals(res.get("ok")) && "access_denied".equals(res.get("error")),
          "unauthorized /gm notice spam denied at i=" + i);
    }
    long deniedAdded;
    try (var conn = db.open()) {
      deniedAdded =
          AdminSupport.scalar(
                  conn, "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action='gm_denied'")
              - deniedBefore;
      ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after flood");
    }
    ok(
        deniedAdded >= 1 && deniedAdded <= 3,
        "205 unauthorized attempts wrote <= 3 gm_denied rows, got=" + deniedAdded);

    var auditView = get(adminClient, base + "/api/view?view=audit", aCookie);
    ok(
        auditView.statusCode() == 200 && auditView.body().contains("\"event\":\"rates\""),
        "recentAudit still retains real rates record after flood");

    verifyEnforcementDeniedAuditFlood(db, adminClient, base, aCookie, csrf);

    // Denied audit must strip ISO control chars from sub and truncate target to <= 32 chars
    Session subAttacker = new Session(sessions.nextId(), null, Stage.GAME);
    subAttacker.account("sub_ctrl_attacker");
    subAttacker.characterId(778);
    var longSubRes =
        LiveGmOperator.dispatchInGameGmCommand(
            subAttacker, "/gm " + "\u0007ab\u0000cd" + "x".repeat(60) + "\r\nignored");
    ok(
        Boolean.FALSE.equals(longSubRes.get("ok"))
            && "access_denied".equals(longSubRes.get("error")),
        "unauthorized long control-char sub denied");
    var onlyCtrlSubRes =
        LiveGmOperator.dispatchInGameGmCommand(subAttacker, "/gm \u0000\u0007\u001b");
    ok(
        Boolean.FALSE.equals(onlyCtrlSubRes.get("ok"))
            && "access_denied".equals(onlyCtrlSubRes.get("error")),
        "unauthorized all-control sub denied");
    try (var conn = db.open()) {
      var rows =
          AdminSupport.rows(
              conn,
              "SELECT target,after_json FROM p9_admin_audit_log "
                  + "WHERE action='gm_denied' AND actor='sub_ctrl_attacker' ORDER BY id");
      ok(rows.size() == 2, "two sanitized gm_denied rows recorded for sub_ctrl_attacker");
      String firstTarget = String.valueOf(rows.get(0).get("target"));
      String secondTarget = String.valueOf(rows.get(1).get("target"));
      ok(
          firstTarget.length() == 32
              && firstTarget.equals("abcd" + "x".repeat(28))
              && firstTarget.codePoints().noneMatch(Character::isISOControl),
          "denied audit sub stripped control chars and truncated to 32 got=" + firstTarget);
      ok(
          "unknown".equals(secondTarget)
              && secondTarget.codePoints().noneMatch(Character::isISOControl),
          "all-control sub falls back safely to unknown got=" + secondTarget);
      ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after sanitized gm_denied");
    }
  }

  private static void verifySaveBackup(
      HttpClient adminClient, String base, String aCookie, String csrf) throws Exception {
    // 9. Live SaveGuardian Online WAL Backup via GM API
    var bakRes = post(adminClient, base + "/api/gm", aCookie, csrf, form("action", "backup"));
    ok(bakRes.statusCode() == 200 && bakRes.body().contains(".idx"), "live online WAL backup ok");
    var bakList = get(adminClient, base + "/api/view?view=backups", aCookie);
    ok(
        bakList.statusCode() == 200 && bakList.body().contains("\"indexVerified\":true"),
        "backup index verified");
  }

  private static void verifyManualBackupIsolationAndConcurrency(
      Database db, HttpClient adminClient, String base, String aCookie, String csrf)
      throws Exception {
    // Concurrent manual backups without active guardian serialize cleanly via guardian channel
    var concurrentGuardian = runConcurrentBackups(adminClient, base, aCookie, csrf);
    for (int i = 0; i < concurrentGuardian.size(); i++) {
      var res = concurrentGuardian.get(i);
      ok(
          res.statusCode() == 200 && res.body().contains(".idx"),
          "concurrent backup without guardian ok idx=" + i + " status=" + res.statusCode());
    }

    // Active SaveGuardianService holding <db>.guard/single.lock coexists with manual backup
    String guardianManifest;
    String manualManifest;
    try (var activeGuard = new org.jfzr.data.SaveGuardianService(db.file(), 5)) {
      guardianManifest = activeGuard.snapshot().getFileName().toString();
      var manualRes = post(adminClient, base + "/api/gm", aCookie, csrf, form("action", "backup"));
      ok(
          manualRes.statusCode() == 200,
          "manual backup while guardian active returns 200 got=" + manualRes.statusCode());
      manualManifest = extractJsonString(manualRes.body(), "manifest");
      long manualAuditId = extractJsonLong(manualRes.body(), "auditId");
      ok(
          manualManifest != null && manualManifest.endsWith(".idx") && manualAuditId > 0,
          "manual backup returns valid .idx manifest and auditId");

      // Guardian lock and directory remain intact after manual backup
      Path guardianAfter = activeGuard.snapshot();
      ok(
          Files.isRegularFile(guardianAfter, LinkOption.NOFOLLOW_LINKS),
          "active guardian still snapshots cleanly after manual backup");

      // Backups view immediately reflects manual snapshot (cache invalidated) with channel=manual
      var bakList = get(adminClient, base + "/api/view?view=backups", aCookie);
      ok(
          bakList.statusCode() == 200
              && bakList.body().contains(manualManifest)
              && bakList.body().contains("\"indexVerified\":true")
              && bakList.body().contains("\"channel\":\"manual\"")
              && bakList.body().contains("\"channel\":\"guardian\""),
          "backups view lists verified manual and guardian snapshots");

      // Inspect view verifies both manual and guardian snapshots
      var inspectManual =
          get(
              adminClient,
              base + "/api/view?view=inspect&manifest=" + enc(manualManifest),
              aCookie);
      ok(
          inspectManual.statusCode() == 200
              && inspectManual.body().contains("\"payloadVerified\":true"),
          "inspect verifies manual isolated snapshot");
      var inspectGuardian =
          get(
              adminClient,
              base + "/api/view?view=inspect&manifest=" + enc(guardianManifest),
              aCookie);
      ok(
          inspectGuardian.statusCode() == 200
              && inspectGuardian.body().contains("\"payloadVerified\":true"),
          "inspect verifies guardian snapshot");

      // Concurrent manual backups while guardian is active both succeed with HTTP 200
      var concurrentManual = runConcurrentBackups(adminClient, base, aCookie, csrf);
      for (int i = 0; i < concurrentManual.size(); i++) {
        var res = concurrentManual.get(i);
        ok(
            res.statusCode() == 200 && res.body().contains(".idx"),
            "concurrent backup while guardian active ok idx=" + i + " status=" + res.statusCode());
      }

      // Out-of-bounds jfzr.p9.keep values are safely clamped to [2, 64]
      String previousKeep = System.getProperty("jfzr.p9.keep");
      try {
        for (String badKeep : List.of("1", "999")) {
          System.setProperty("jfzr.p9.keep", badKeep);
          var clampedRes =
              post(adminClient, base + "/api/gm", aCookie, csrf, form("action", "backup"));
          ok(
              clampedRes.statusCode() == 200 && clampedRes.body().contains(".idx"),
              "out-of-bounds jfzr.p9.keep=" + badKeep + " clamped safely");
        }
      } finally {
        if (previousKeep == null) {
          System.clearProperty("jfzr.p9.keep");
        } else {
          System.setProperty("jfzr.p9.keep", previousKeep);
        }
      }
    }

    // Verify audit chain and manual channel provenance
    try (var conn = db.open()) {
      var manualAuditRows =
          AdminSupport.rows(
              conn,
              "SELECT after_json FROM p9_admin_audit_log WHERE action='backup' AND target=?",
              manualManifest);
      ok(
          !manualAuditRows.isEmpty()
              && String.valueOf(manualAuditRows.getFirst().get("after_json"))
                  .contains("\"channel\":\"manual\""),
          "manual backup audit records channel=manual");
      ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after manual backup tests");
    }
  }

  private static List<HttpResponse<String>> runConcurrentBackups(
      HttpClient adminClient, String base, String aCookie, String csrf) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(2);
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch go = new CountDownLatch(1);
    try {
      List<Future<HttpResponse<String>>> futures = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  go.await(5, TimeUnit.SECONDS);
                  return post(
                      adminClient, base + "/api/gm", aCookie, csrf, form("action", "backup"));
                }));
      }
      ok(ready.await(5, TimeUnit.SECONDS), "concurrent backup threads ready");
      go.countDown();
      List<HttpResponse<String>> responses = new ArrayList<>(2);
      for (var future : futures) {
        responses.add(future.get(30, TimeUnit.SECONDS));
      }
      return responses;
    } finally {
      pool.shutdownNow();
    }
  }

  private static void verifyGmRoleGrantAuditActive(Database db) throws Exception {
    LiveGmOperator.grantGmRole(db, "gm_audit_active", "GM_OPERATOR", "admin_ops");
    LiveGmOperator.grantGmRole(db, "gm_audit_active", "SUPER_ADMIN", "root_ops");
    long rolesBefore;
    long auditsBefore;
    try (var conn = db.open()) {
      var rows =
          AdminSupport.rows(
              conn,
              "SELECT actor,before_json,after_json FROM p9_admin_audit_log "
                  + "WHERE action='grant_gm_role' AND target='account:gm_audit_active' ORDER BY id");
      ok(rows.size() == 2, "active grantGmRole wrote 2 audit rows");
      ok(
          "admin_ops".equals(rows.get(0).get("actor"))
              && String.valueOf(rows.get(0).get("before_json")).contains("\"role\":\"NONE\"")
              && String.valueOf(rows.get(0).get("after_json")).contains("\"role\":\"GM_OPERATOR\"")
              && String.valueOf(rows.get(0).get("after_json"))
                  .contains("\"grantedBy\":\"admin_ops\""),
          "active first grant audit before/after snapshot");
      ok(
          "root_ops".equals(rows.get(1).get("actor"))
              && String.valueOf(rows.get(1).get("before_json")).contains("\"role\":\"GM_OPERATOR\"")
              && String.valueOf(rows.get(1).get("after_json")).contains("\"role\":\"SUPER_ADMIN\"")
              && String.valueOf(rows.get(1).get("after_json"))
                  .contains("\"grantedBy\":\"root_ops\""),
          "active role upgrade audit before/after snapshot");
      ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after active grantGmRole");
      rolesBefore = AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_gm_roles");
      auditsBefore = AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_admin_audit_log");
    }

    for (String[] badCase :
        new String[][] {
          {"bad\naccount", "GM_OPERATOR", "admin_ops"},
          {"bad\0account", "GM_OPERATOR", "admin_ops"},
          {"good_account", "GM_OPERATOR", "bad\ngrantor"},
          {"good_account", "GM_OPERATOR", "bad\rgrantor"},
          {"good_account", "GM_OPERATOR", "g".repeat(65)}
        }) {
      boolean threw = false;
      try {
        LiveGmOperator.grantGmRole(db, badCase[0], badCase[1], badCase[2]);
      } catch (IllegalArgumentException expected) {
        threw = true;
      }
      ok(threw, "invalid grantGmRole input rejected: " + badCase[0] + "/" + badCase[2]);
    }
    try (var conn = db.open()) {
      ok(
          AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_gm_roles") == rolesBefore,
          "rejected grantGmRole did not modify p9_gm_roles");
      ok(
          AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_admin_audit_log") == auditsBefore,
          "rejected grantGmRole did not write p9_admin_audit_log");
    }
  }

  private static boolean callIsProtectedAccount(java.sql.Connection conn, String account)
      throws Exception {
    var m =
        Class.forName("org.jfzr.admin.GmEnforcementGuards")
            .getDeclaredMethod("isProtectedAccount", java.sql.Connection.class, String.class);
    m.setAccessible(true);
    return (Boolean) m.invoke(null, conn, account);
  }

  private static void callEnsureSchema(java.sql.Connection conn) throws Exception {
    var m =
        Class.forName("org.jfzr.admin.GmDataOperations")
            .getDeclaredMethod("ensureSchema", java.sql.Connection.class);
    m.setAccessible(true);
    m.invoke(null, conn);
  }

  private static void verifyGmRoleCaseNormalizationAndMigration(
      Database db, SessionManager sessions, Path dir) throws Exception {
    // 1. 混合大小写授降权：Alice -> SUPER_ADMIN，再以 alice 降权为 VIEWER
    LiveGmOperator.grantGmRole(db, "Alice", "SUPER_ADMIN", "admin_ops");
    try (var conn = db.open()) {
      ok(callIsProtectedAccount(conn, "Alice"), "Alice protected while SUPER_ADMIN");
      ok(callIsProtectedAccount(conn, "alice"), "alice protected while SUPER_ADMIN");
    }
    LiveGmOperator.grantGmRole(db, "alice", "VIEWER", "root_ops");
    try (var conn = db.open()) {
      var roleRows =
          AdminSupport.rows(
              conn, "SELECT account,role FROM p9_gm_roles WHERE LOWER(account)='alice'");
      ok(roleRows.size() == 1, "mixed-case grant/demote leaves exactly 1 p9_gm_roles row");
      ok(
          "alice".equals(roleRows.getFirst().get("account"))
              && "VIEWER".equals(roleRows.getFirst().get("role")),
          "canonical lowercase account alice demoted to VIEWER");
      ok(!callIsProtectedAccount(conn, "Alice"), "Alice no longer protected after demotion");
      ok(!callIsProtectedAccount(conn, "alice"), "alice no longer protected after demotion");
      var auditRows =
          AdminSupport.rows(
              conn,
              "SELECT before_json,after_json FROM p9_admin_audit_log "
                  + "WHERE action='grant_gm_role' AND target='account:alice' ORDER BY id");
      ok(auditRows.size() == 2, "mixed-case grant/demote wrote 2 audit rows on account:alice");
      ok(
          String.valueOf(auditRows.get(1).get("before_json")).contains("\"role\":\"SUPER_ADMIN\"")
              && String.valueOf(auditRows.get(1).get("after_json")).contains("\"role\":\"VIEWER\""),
          "demote audit before_json records SUPER_ADMIN instead of NONE");
      ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after mixed-case demotion");
    }
    Session aliceSession = new Session(sessions.nextId(), null, Stage.GAME);
    aliceSession.account("Alice");
    aliceSession.characterId(101);
    var aliceStatus = LiveGmOperator.dispatchInGameGmCommand(aliceSession, "/gm status");
    ok(
        Boolean.FALSE.equals(aliceStatus.get("ok"))
            && "access_denied".equals(aliceStatus.get("error")),
        "demoted Alice session denied on /gm status");

    // 2. 合法 GM 跨大小写执行：ModUser 授 GM_OPERATOR，以 moduser 执行 /gm status
    LiveGmOperator.grantGmRole(db, "ModUser", "GM_OPERATOR", "admin_ops");
    Session modSession = new Session(sessions.nextId(), null, Stage.GAME);
    modSession.account("moduser");
    modSession.characterId(102);
    var modStatus = LiveGmOperator.dispatchInGameGmCommand(modSession, "/gm status");
    ok(Boolean.TRUE.equals(modStatus.get("ok")), "cross-case GM moduser allowed on /gm status");

    // 3. 存量旧表（无 COLLATE NOCASE 且含双行）单事务幂等去重迁移
    Path legacyDbPath = dir.resolve("legacy-gm-roles-nocase.db");
    try (Database legacyDb = new Database(legacyDbPath.toString())) {
      try (var conn = legacyDb.open()) {
        AdminSupport.update(
            conn,
            "CREATE TABLE p9_gm_roles("
                + "account TEXT PRIMARY KEY, "
                + "role TEXT NOT NULL CHECK(role IN ('SUPER_ADMIN','GM_OPERATOR','VIEWER')), "
                + "granted_at INTEGER NOT NULL, granted_by TEXT NOT NULL)");
        AdminSupport.update(
            conn,
            "INSERT INTO p9_gm_roles(account,role,granted_at,granted_by) VALUES(?,?,?,?)",
            "LegacyGm",
            "SUPER_ADMIN",
            100L,
            "sys");
        AdminSupport.update(
            conn,
            "INSERT INTO p9_gm_roles(account,role,granted_at,granted_by) VALUES(?,?,?,?)",
            "legacygm",
            "VIEWER",
            200L,
            "sys");
      }
      LiveGmOperator.grantGmRole(legacyDb, "OtherGm", "VIEWER", "sys");
      try (var conn = legacyDb.open()) {
        var migrated =
            AdminSupport.rows(
                conn, "SELECT account,role FROM p9_gm_roles WHERE LOWER(account)='legacygm'");
        ok(migrated.size() == 1, "legacy duplicate p9_gm_roles deduplicated to 1 row");
        ok(
            "legacygm".equals(migrated.getFirst().get("account"))
                && "VIEWER".equals(migrated.getFirst().get("role")),
            "legacy migration keeps latest granted_at row as lowercase legacygm=VIEWER");
        var ddlRows =
            AdminSupport.rows(
                conn, "SELECT sql FROM sqlite_master WHERE type='table' AND name='p9_gm_roles'");
        ok(
            !ddlRows.isEmpty()
                && String.valueOf(ddlRows.getFirst().get("sql"))
                    .toUpperCase(Locale.ROOT)
                    .contains("COLLATE NOCASE"),
            "migrated p9_gm_roles schema includes COLLATE NOCASE");
        callEnsureSchema(conn);
        var afterIdempotent =
            AdminSupport.rows(
                conn, "SELECT account,role FROM p9_gm_roles WHERE LOWER(account)='legacygm'");
        ok(
            afterIdempotent.size() == 1
                && "legacygm".equals(afterIdempotent.getFirst().get("account"))
                && "VIEWER".equals(afterIdempotent.getFirst().get("role")),
            "repeated ensureSchema remains idempotent on migrated p9_gm_roles");
      }
    }
  }

  private static void verifyGmRoleCaseNormalizationAndRevocation(
      Database db, SessionManager sessions, String base) throws Exception {
    Class<?> guardsClass = Class.forName("org.jfzr.admin.GmEnforcementGuards");
    var isProtectedMethod =
        guardsClass.getDeclaredMethod("isProtectedAccount", java.sql.Connection.class, String.class);
    isProtectedMethod.setAccessible(true);

    LiveGmOperator.grantGmRole(db, "SuperAlice", "SUPER_ADMIN", "admin");
    var aliceChannel = new EmbeddedChannel();
    var aliceSession = new Session(sessions.nextId(), aliceChannel, Stage.GAME);
    aliceSession.account("SuperAlice");
    aliceSession.characterId(9101);
    sessions.add(aliceSession);
    try {
      var statusBefore = LiveGmOperator.dispatchInGameGmCommand(aliceSession, "/gm status");
      ok(
          Boolean.TRUE.equals(statusBefore.get("ok")),
          "SuperAlice granted SUPER_ADMIN can run /gm status");
      try (var conn = db.open()) {
        ok(
            Boolean.TRUE.equals(isProtectedMethod.invoke(null, conn, "SuperAlice")),
            "SuperAlice is protected while SUPER_ADMIN");
        ok(
            Boolean.TRUE.equals(isProtectedMethod.invoke(null, conn, "superalice")),
            "superalice is protected while SUPER_ADMIN");
      }

      // Demote using different casing
      LiveGmOperator.grantGmRole(db, "superalice", "VIEWER", "admin");
      try (var conn = db.open()) {
        var roleRows =
            AdminSupport.rows(
                conn,
                "SELECT account, role FROM p9_gm_roles WHERE LOWER(account)='superalice'");
        ok(roleRows.size() == 1, "p9_gm_roles has exactly 1 row for superalice after demotion");
        ok(
            "superalice".equals(roleRows.get(0).get("account"))
                && "VIEWER".equals(roleRows.get(0).get("role")),
            "p9_gm_roles stores normalized lowercase account with VIEWER role");
        ok(
            Boolean.FALSE.equals(isProtectedMethod.invoke(null, conn, "SuperAlice")),
            "SuperAlice no longer protected after lowercase demotion");
        ok(
            Boolean.FALSE.equals(isProtectedMethod.invoke(null, conn, "superalice")),
            "superalice no longer protected after lowercase demotion");
        var auditRows =
            AdminSupport.rows(
                conn,
                "SELECT before_json, after_json FROM p9_admin_audit_log "
                    + "WHERE action='grant_gm_role' AND target='account:superalice' ORDER BY id");
        ok(auditRows.size() == 2, "case-normalized grant and demotion wrote 2 audit rows");
        ok(
            String.valueOf(auditRows.get(1).get("before_json")).contains("\"role\":\"SUPER_ADMIN\"")
                && String.valueOf(auditRows.get(1).get("after_json")).contains("\"role\":\"VIEWER\""),
            "demotion audit accurately records SUPER_ADMIN -> VIEWER");
        ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after case-normalized demotion");
      }

      var statusAfter = LiveGmOperator.dispatchInGameGmCommand(aliceSession, "/gm status");
      ok(
          Boolean.FALSE.equals(statusAfter.get("ok"))
              && "access_denied".equals(statusAfter.get("error")),
          "demoted SuperAlice denied on /gm status");

      var opClient = HttpClient.newHttpClient();
      var opLogin =
          post(
              opClient,
              base + "/api/login",
              null,
              null,
              form("user", "operator", "password", "Oper-Strong#2026!LiveGM"));
      ok(opLogin.statusCode() == 200, "operator login 200 for demoted SuperAlice enforcement");
      String opCookie = extractCookie(opLogin);
      String opCsrf = extractJsonString(opLogin.body(), "csrf");

      var kickRes =
          post(
              opClient,
              base + "/api/gm",
              opCookie,
              opCsrf,
              form("action", "kick", "target_type", "ACCOUNT", "target_value", "SuperAlice"));
      ok(
          kickRes.statusCode() == 200 && kickRes.body().contains("\"ok\":true"),
          "GM_OPERATOR can kick demoted SuperAlice got=" + kickRes.statusCode());
      ok(aliceSession.isRevoked(), "demoted SuperAlice session revoked by GM_OPERATOR kick");

      var banRes =
          post(
              opClient,
              base + "/api/gm",
              opCookie,
              opCsrf,
              form(
                  "action",
                  "ban",
                  "target_type",
                  "ACCOUNT",
                  "target_value",
                  "SuperAlice",
                  "duration",
                  "600",
                  "reason",
                  "post_demotion_enforcement"));
      ok(
          banRes.statusCode() == 200 && banRes.body().contains("\"ok\":true"),
          "GM_OPERATOR can ban demoted SuperAlice got=" + banRes.statusCode());
      ok(FairPlayBanStore.isBanned(db, "SuperAlice", 9101L, ""), "demoted SuperAlice is banned");
    } finally {
      sessions.remove(aliceSession);
      aliceChannel.finishAndReleaseAll();
    }
  }

  private static void verifyLegacyGmRolesMigrationAndUniqueIndex(Path dir) throws Exception {
    Class<?> dataOpsClass = Class.forName("org.jfzr.admin.GmDataOperations");
    var ensureSchemaMethod =
        dataOpsClass.getDeclaredMethod("ensureSchema", java.sql.Connection.class);
    ensureSchemaMethod.setAccessible(true);

    Path legacyDbPath = dir.resolve("legacy-gm-roles.db");
    try (Database legacyDb = new Database(legacyDbPath.toString());
        var conn = legacyDb.open()) {
      AdminSupport.update(
          conn,
          "CREATE TABLE p9_gm_roles("
              + "account TEXT PRIMARY KEY, "
              + "role TEXT NOT NULL CHECK(role IN ('SUPER_ADMIN','GM_OPERATOR','VIEWER')), "
              + "granted_at INTEGER NOT NULL, granted_by TEXT NOT NULL)");
      // Equal timestamp: revocation safety keeps lowest privilege (VIEWER)
      AdminSupport.update(
          conn,
          "INSERT INTO p9_gm_roles(account,role,granted_at,granted_by) "
              + "VALUES('SuperAlice','SUPER_ADMIN',1000,'admin')");
      AdminSupport.update(
          conn,
          "INSERT INTO p9_gm_roles(account,role,granted_at,granted_by) "
              + "VALUES('superalice','VIEWER',1000,'admin')");
      // Newer timestamp wins regardless of casing
      AdminSupport.update(
          conn,
          "INSERT INTO p9_gm_roles(account,role,granted_at,granted_by) "
              + "VALUES('MixedBob','SUPER_ADMIN',1000,'admin')");
      AdminSupport.update(
          conn,
          "INSERT INTO p9_gm_roles(account,role,granted_at,granted_by) "
              + "VALUES('MIXEDBOB','GM_OPERATOR',2000,'admin')");
      // Single non-lowercase row normalized to lowercase
      AdminSupport.update(
          conn,
          "INSERT INTO p9_gm_roles(account,role,granted_at,granted_by) "
              + "VALUES('OnlyUpper','GM_OPERATOR',1500,'admin')");

      ensureSchemaMethod.invoke(null, conn);

      var aliceRows =
          AdminSupport.rows(
              conn, "SELECT account, role FROM p9_gm_roles WHERE LOWER(account)='superalice'");
      ok(
          aliceRows.size() == 1
              && "superalice".equals(aliceRows.get(0).get("account"))
              && "VIEWER".equals(aliceRows.get(0).get("role")),
          "legacy duplicate superalice collapsed to single lowercase VIEWER row");

      var bobRows =
          AdminSupport.rows(
              conn,
              "SELECT account, role, granted_at FROM p9_gm_roles WHERE LOWER(account)='mixedbob'");
      ok(
          bobRows.size() == 1
              && "mixedbob".equals(bobRows.get(0).get("account"))
              && "GM_OPERATOR".equals(bobRows.get(0).get("role"))
              && ((Number) bobRows.get(0).get("granted_at")).longValue() == 2000L,
          "legacy duplicate mixedbob collapsed to latest timestamp lowercase row");

      var upperRows =
          AdminSupport.rows(
              conn, "SELECT account, role FROM p9_gm_roles WHERE LOWER(account)='onlyupper'");
      ok(
          upperRows.size() == 1
              && "onlyupper".equals(upperRows.get(0).get("account"))
              && "GM_OPERATOR".equals(upperRows.get(0).get("role")),
          "legacy single mixed-case row normalized to lowercase");

      ok(
          AdminSupport.scalar(
                  conn,
                  "SELECT COUNT(*) FROM sqlite_master WHERE type='index' "
                      + "AND name='idx_p9_gm_roles_account_lower'")
              == 1,
          "unique expression index idx_p9_gm_roles_account_lower created");

      boolean uniqueEnforced = false;
      try {
        AdminSupport.update(
            conn,
            "INSERT INTO p9_gm_roles(account,role,granted_at,granted_by) "
                + "VALUES('SUPERALICE','SUPER_ADMIN',3000,'raw')");
      } catch (java.sql.SQLException expected) {
        uniqueEnforced = true;
      }
      ok(uniqueEnforced, "unique expression index rejects raw mixed-case duplicate insert");
    }
  }

  private static void verifyConsoleSessionAudit(
      Database db, HttpClient adminClient, String base, String aCookie, String csrf)
      throws Exception {
    var charsView = get(adminClient, base + "/api/view?view=characters", aCookie);
    ok(charsView.statusCode() == 200, "characters view 200");
    var logoutRes = post(adminClient, base + "/api/logout", aCookie, csrf, "");
    ok(logoutRes.statusCode() == 200, "admin logout 200");
    var reloginRes =
        post(
            adminClient,
            base + "/api/login",
            null,
            null,
            form("user", "admin", "password", "Adm1n-Strong#2026!LiveGM"));
    ok(reloginRes.statusCode() == 200, "admin relogin 200");
    String newCookie = extractCookie(reloginRes);
    var auditView = get(adminClient, base + "/api/view?view=audit", newCookie);
    ok(auditView.statusCode() == 200, "audit view 200 after relogin");
    String body = auditView.body();
    ok(body.contains("\"event\":\"login\""), "write-mode audit includes login");
    ok(body.contains("\"event\":\"view:characters\""), "write-mode audit includes view:characters");
    ok(body.contains("\"event\":\"logout\""), "write-mode audit includes logout");
    ok(body.contains("\"event\":\"grant_gm_role\""), "write-mode audit includes grant_gm_role");
    try (var conn = db.open()) {
      ok(
          AdminSupport.scalar(
                  conn, "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action LIKE 'gm:%'")
              == 0,
          "no duplicate gm:* rows in p9_admin_audit_log");
      ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after console events");
    }
  }

  private static void verifyGmRoleGrantAuditOfflineAndRestart(Database db, SessionManager sessions)
      throws Exception {
    LiveGmOperator.grantGmRole(db, "gm_audit_offline", "VIEWER", "offline_cli");
    LiveGmOperator.grantGmRole(db, "gm_audit_offline", "GM_OPERATOR", "offline_cli");
    try (var conn = db.open()) {
      var rows =
          AdminSupport.rows(
              conn,
              "SELECT actor,before_json,after_json FROM p9_admin_audit_log "
                  + "WHERE action='grant_gm_role' AND target='account:gm_audit_offline' ORDER BY id");
      ok(rows.size() == 2, "offline grantGmRole wrote 2 audit rows");
      ok(
          String.valueOf(rows.get(0).get("before_json")).contains("\"role\":\"NONE\"")
              && String.valueOf(rows.get(0).get("after_json")).contains("\"role\":\"VIEWER\""),
          "offline first grant snapshot");
      ok(
          String.valueOf(rows.get(1).get("before_json")).contains("\"role\":\"VIEWER\"")
              && String.valueOf(rows.get(1).get("after_json")).contains("\"role\":\"GM_OPERATOR\""),
          "offline role change snapshot");
      ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after offline grantGmRole");
    }

    var freshSecrets =
        Map.of(
            "admin", "Adm1n-Strong#2026!LiveGM".toCharArray(),
            "operator", "Oper-Strong#2026!LiveGM".toCharArray(),
            "viewer", "View-Strong#2026!LiveGM".toCharArray());
    try (var restarted = new AdminControlPlane(db, sessions, 0, freshSecrets, true)) {
      String base = "http://127.0.0.1:" + restarted.port();
      var client = HttpClient.newHttpClient();
      var loginRes =
          post(
              client,
              base + "/api/login",
              null,
              null,
              form("user", "admin", "password", "Adm1n-Strong#2026!LiveGM"));
      ok(loginRes.statusCode() == 200, "restarted admin login 200");
      String cookie = extractCookie(loginRes);
      var auditView = get(client, base + "/api/view?view=audit", cookie);
      ok(auditView.statusCode() == 200, "restarted audit view 200");
      String body = auditView.body();
      ok(body.contains("\"event\":\"login\""), "persisted login survives restart");
      ok(body.contains("\"event\":\"view:characters\""), "persisted view:characters survives restart");
      ok(body.contains("\"event\":\"logout\""), "persisted logout survives restart");
      ok(body.contains("\"event\":\"grant_gm_role\""), "persisted grant_gm_role survives restart");
      ok(body.contains("account:gm_audit_offline"), "offline grant_gm_role visible after restart");
      try (var conn = db.open()) {
        ok(
            AdminSupport.scalar(
                    conn, "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action LIKE 'gm:%'")
                == 0,
            "still zero duplicate gm:* rows after restart");
        ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after restart");
      }
    }
  }

  private static void verifyHealthAndAudit(
      Database db, HttpClient adminClient, String base, String aCookie) throws Exception {
    // 10. Windows RSS != -1 & Persistent SHA-256 Audit Chain intact
    var liveView = get(adminClient, base + "/api/view?view=live", aCookie);
    ok(
        liveView.statusCode() == 200 && !liveView.body().contains("\"rssMiB\":-1"),
        "RSS reported on Windows");
    try (var connection2 = db.open()) {
      ok(FairPlayEnforcementEngine.verifyJournal(connection2), "fairplay evidence chain valid");
      var verifyAudit =
          LiveGmOperator.class.getDeclaredMethod("verifyAuditChain", java.sql.Connection.class);
      verifyAudit.setAccessible(true);
      ok((Boolean) verifyAudit.invoke(null, connection2), "gm audit chain valid");
    }
    var auditView = get(adminClient, base + "/api/view?view=audit", aCookie);
    ok(
        auditView.statusCode() == 200 && auditView.body().contains("rollback"),
        "persistent audit log returned");
    try (var connection3 = db.open()) {
      var verifyMethod =
          LiveGmOperator.class.getDeclaredMethod("verifyAuditChain", java.sql.Connection.class);
      verifyMethod.setAccessible(true);
      ok(
          Boolean.TRUE.equals(verifyMethod.invoke(null, connection3)),
          "persistent admin audit chain valid");
    }
  }

  private static void verifyKickMuteAndRollbackGuards(
      Database db, HttpClient adminClient, String base, String aCookie, String csrf)
      throws Exception {
    long auditBefore;
    try (var conn = db.open()) {
      auditBefore = AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_admin_audit_log");
    }
    var badKick =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "kick", "target_type", "INVALID_TYPE", "target_value", "HeroA"));
    ok(badKick.statusCode() == 400, "kick INVALID_TYPE rejected 400");
    var ctrlKick =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "kick", "target_type", "CHARACTER\n", "target_value", "HeroA"));
    ok(ctrlKick.statusCode() == 400, "kick control-char target_type rejected 400");
    try (var conn = db.open()) {
      ok(
          AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_admin_audit_log") == auditBefore,
          "rejected kick writes no audit");
    }
    var okKick =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "kick", "target_type", "ACCOUNT", "target_value", "player1"));
    ok(okKick.statusCode() == 200 && okKick.body().contains("\"ok\":true"), "valid ACCOUNT kick ok");

    // Non-existent and soft-deleted character mute rejected without polluting memory or audit
    try (var conn = db.open()) {
      AdminSupport.update(
          conn,
          "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold,delete_at) "
              + "VALUES(30,1,1,'DeletedHero',10,1,0,0,1700000000)");
      auditBefore = AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_admin_audit_log");
    }
    var missingMute =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "mute", "id", "99999", "seconds", "300"));
    ok(
        missingMute.statusCode() == 400 && !ServerTuning.silenced(db, 99999),
        "mute nonexistent character rejected 400 and memory clean");
    var deletedMute =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "mute", "id", "30", "seconds", "300"));
    ok(
        deletedMute.statusCode() == 400 && !ServerTuning.silenced(db, 30),
        "mute soft-deleted character rejected 400 and memory clean");
    try (var conn = db.open()) {
      ok(
          AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_admin_audit_log") == auditBefore,
          "rejected mute writes no audit");
    }

    // Single-use rollback token protection (including legacy audit-log-only compatibility)
    var rate1 =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "rates", "key", "experience", "value", "4.0"));
    ok(rate1.statusCode() == 200, "rate set 4.0 ok");
    String rateToken = extractJsonString(rate1.body(), "rollbackToken");
    var firstRb =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "rollback", "token", rateToken));
    ok(firstRb.statusCode() == 200, "first rate rollback ok");
    var rate2 =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "rates", "key", "experience", "value", "5.0"));
    ok(
        rate2.statusCode() == 200 && Math.abs(ServerTuning.factor(db, "experience") - 5.0) < 1e-6,
        "subsequent valid rate 5.0 applied");
    var replayRb =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "rollback", "token", rateToken));
    ok(
        replayRb.statusCode() == 400 && Math.abs(ServerTuning.factor(db, "experience") - 5.0) < 1e-6,
        "replayed rollback token rejected 400 and rate 5.0 preserved");
    try (var conn = db.open()) {
      AdminSupport.update(
          conn, "DELETE FROM p9_rollback_consumptions WHERE rollback_token=?", rateToken);
    }
    var legacyReplayRb =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "rollback", "token", rateToken));
    ok(
        legacyReplayRb.statusCode() == 400
            && Math.abs(ServerTuning.factor(db, "experience") - 5.0) < 1e-6,
        "legacy audit-only rollback token replay rejected 400");

    // Deleted character edit_character rollback returns 400 and rolls back transaction atomically
    try (var conn = db.open()) {
      AdminSupport.update(
          conn,
          "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
              + "VALUES(31,2,1,'TempHero',15,1,100,200)");
    }
    var tempEdit =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "edit_character", "id", "31", "level", "40", "cash_point", "777"));
    ok(tempEdit.statusCode() == 200, "temp character edit ok");
    String tempCharRb = extractJsonString(tempEdit.body(), "rollbackToken");
    try (var conn = db.open()) {
      AdminSupport.update(conn, "DELETE FROM game_character WHERE id=31");
      auditBefore = AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_admin_audit_log");
    }
    var deletedCharRb =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "rollback", "token", tempCharRb));
    ok(deletedCharRb.statusCode() == 400, "edit_character rollback on deleted char rejected 400");
    try (var conn = db.open()) {
      ok(
          AdminSupport.scalar(conn, "SELECT cash_point FROM account WHERE id=2") == 777,
          "failed edit_character rollback leaves account cash_point unchanged");
      ok(
          AdminSupport.scalar(
                  conn,
                  "SELECT COUNT(*) FROM p9_rollback_consumptions WHERE rollback_token=?",
                  tempCharRb)
              == 0,
          "failed rollback does not consume token");
      ok(
          AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_admin_audit_log") == auditBefore,
          "failed edit_character rollback writes no audit");
    }

    // Orphan character (missing account row) edit_character returns 400 and rolls back atomically
    try (var conn = db.open();
        var st = conn.createStatement()) {
      st.execute("PRAGMA foreign_keys=OFF");
      try {
        AdminSupport.update(
            conn,
            "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
                + "VALUES(32,99999,0,'OrphanHero',25,1,500,800)");
      } finally {
        st.execute("PRAGMA foreign_keys=ON");
      }
      auditBefore = AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_admin_audit_log");
    }
    var orphanEdit =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form(
                "action",
                "edit_character",
                "id",
                "32",
                "level",
                "50",
                "exp",
                "9999",
                "gold",
                "88888",
                "cash_point",
                "555"));
    ok(orphanEdit.statusCode() == 400, "orphan character edit_character rejected 400");
    try (var conn = db.open()) {
      var orphanRow =
          AdminSupport.rows(conn, "SELECT level,exp,gold FROM game_character WHERE id=32")
              .getFirst();
      ok(
          ((Number) orphanRow.get("level")).longValue() == 25
              && ((Number) orphanRow.get("exp")).longValue() == 500
              && ((Number) orphanRow.get("gold")).longValue() == 800,
          "failed orphan edit_character rolls back game_character atomically");
      ok(
          AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_admin_audit_log") == auditBefore,
          "failed orphan edit_character writes no audit");
      AdminSupport.update(conn, "DELETE FROM game_character WHERE id=32");
    }

    // Leave character 10 muted to verify persistence across control-plane restart
    var persistMute =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "mute", "id", "10", "seconds", "300"));
    ok(
        persistMute.statusCode() == 200 && ServerTuning.silenced(db, 10),
        "mute persisted before restart");
  }

  private static void verifyRoleHierarchyReservedIpAndUnbanGuards(
      Database db,
      SessionManager sessions,
      HttpClient adminClient,
      String base,
      String aCookie,
      String aCsrf)
      throws Exception {
    try (var conn = db.open()) {
      AdminSupport.update(
          conn, "INSERT OR IGNORE INTO account(id,login,cash_point) VALUES(3,'root_gm',9999)");
      AdminSupport.update(
          conn,
          "INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
              + "VALUES(35,3,0,'RootHero',70,1,0,10000)");
    }
    LiveGmOperator.grantGmRole(db, "root_gm", "SUPER_ADMIN", "admin");
    LiveGmOperator.grantGmRole(db, "peer_gm", "GM_OPERATOR", "admin");

    var opClient = HttpClient.newHttpClient();
    var opLogin =
        post(
            opClient,
            base + "/api/login",
            null,
            null,
            form("user", "operator", "password", "Oper-Strong#2026!LiveGM"));
    ok(opLogin.statusCode() == 200, "operator login 200");
    String opCookie = extractCookie(opLogin);
    String opCsrf = extractJsonString(opLogin.body(), "csrf");

    verifyOperatorCannotTargetSuperAdmin(db, sessions, opClient, base, opCookie, opCsrf);
    verifyKickIpNormalizationAndSuperAdminGuard(db, sessions, opClient, base, opCookie, opCsrf);
    verifyEditCharacterSuperAdminGuardAndQuota(
        db, sessions, adminClient, base, aCookie, aCsrf, opClient, opCookie, opCsrf);
    verifyReservedIpBanBlacklist(db, adminClient, base, aCookie, aCsrf, opClient, opCookie, opCsrf);
    verifyUnbanIssuerHierarchy(db, adminClient, base, aCookie, aCsrf, opClient, opCookie, opCsrf);

    try (var conn = db.open()) {
      ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after hierarchy/IP/unban guards");
      var deniedRows =
          AdminSupport.rows(
              conn,
              "SELECT action, after_json FROM p9_admin_audit_log "
                  + "WHERE action IN ('ban_denied','unban_denied','kick_denied','mute_denied','edit_character_denied')");
      ok(deniedRows.size() >= 10, "all denied branches recorded in audit log");
      for (var row : deniedRows) {
        String after = String.valueOf(row.get("after_json"));
        ok(
            !after.contains("Adm1n-Strong") && !after.contains("Oper-Strong"),
            "denied audit does not leak credentials");
      }
      long enforcementDeniedTotal =
          AdminSupport.scalar(
              conn,
              "SELECT COUNT(*) FROM p9_admin_audit_log "
                  + "WHERE action IN ('ban_denied','unban_denied','kick_denied','mute_denied','send_mail_denied')");
      ok(
          enforcementDeniedTotal > 20,
          "expected > 20 enforcement denied rows in DB to test recentAudit quota, got="
              + enforcementDeniedTotal);
      var recent = LiveGmOperator.activeInstance().recentAudit();
      long recentDenied =
          recent.stream()
              .filter(r -> String.valueOf(r.get("event")).endsWith("_denied"))
              .count();
      long recentReal = recent.size() - recentDenied;
      boolean hasRates =
          recent.stream().anyMatch(r -> "rates".equals(String.valueOf(r.get("event"))));
      ok(
          recentDenied <= 20,
          "recentAudit caps all *_denied events at <= 20, got=" + recentDenied);
      ok(
          recentReal <= 180 && hasRates,
          "recentAudit preserves real ops quota (<= 180) and retains rates, real=" + recentReal);
      ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after quota isolation check");
    }
  }

  private static void verifyEnforcementDeniedAuditFlood(
      Database db, HttpClient adminClient, String base, String aCookie, String csrf)
      throws Exception {
    var rateRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "rates", "key", "gold", "value", "2.6"));
    ok(rateRes.statusCode() == 200 && rateRes.body().contains("\"ok\":true"), "rates update ok");

    long banDeniedBefore = countAuditByAction(db, "ban_denied");
    for (int i = 0; i < 190; i++) {
      var res =
          post(
              adminClient,
              base + "/api/gm",
              aCookie,
              csrf,
              form(
                  "action",
                  "ban",
                  "target_type",
                  "IP",
                  "target_value",
                  "127.0.0.99",
                  "duration",
                  "3600",
                  "reason",
                  "flood_ban_denied"));
      ok(res.statusCode() == 400, "reserved IP ban flood rejected 400 at i=" + i);
    }
    long banDeniedAdded = countAuditByAction(db, "ban_denied") - banDeniedBefore;
    ok(
        banDeniedAdded >= 1 && banDeniedAdded <= 3,
        "190 repeated ban_denied attempts throttled to <= 3 rows, got=" + banDeniedAdded);

    var opClient = HttpClient.newHttpClient();
    var opLogin =
        post(
            opClient,
            base + "/api/login",
            null,
            null,
            form("user", "operator", "password", "Oper-Strong#2026!LiveGM"));
    ok(opLogin.statusCode() == 200, "operator login 200 for send_mail_denied flood");
    String opCookie = extractCookie(opLogin);
    String opCsrf = extractJsonString(opLogin.body(), "csrf");

    long mailDeniedBefore = countAuditByAction(db, "send_mail_denied");
    for (int i = 0; i < 20; i++) {
      var res =
          post(
              opClient,
              base + "/api/gm",
              opCookie,
              opCsrf,
              form("action", "send_mail", "owner", "10", "title", "洪泛超配额" + i, "gold", "10"));
      ok(res.statusCode() == 400, "over-quota send_mail flood rejected 400 at i=" + i);
    }
    long mailDeniedAdded = countAuditByAction(db, "send_mail_denied") - mailDeniedBefore;
    ok(
        mailDeniedAdded <= 3,
        "20 repeated send_mail_denied attempts throttled to <= 3 rows, got=" + mailDeniedAdded);

    var recent = LiveGmOperator.activeInstance().recentAudit();
    long recentDenied =
        recent.stream().filter(r -> String.valueOf(r.get("event")).endsWith("_denied")).count();
    boolean hasRates =
        recent.stream().anyMatch(r -> "rates".equals(String.valueOf(r.get("event"))));
    ok(recentDenied <= 20, "recentAudit denied entries <= 20 after enforcement flood, got=" + recentDenied);
    ok(hasRates, "recentAudit still retains real rates record after enforcement flood");
    try (var conn = db.open()) {
      ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after enforcement flood");
    }
  }

  private static void verifyEditCharacterSuperAdminGuardAndQuota(
      Database db,
      SessionManager sessions,
      HttpClient adminClient,
      String base,
      String aCookie,
      String aCsrf,
      HttpClient opClient,
      String opCookie,
      String opCsrf)
      throws Exception {
    // 1. GM_OPERATOR cannot edit offline SUPER_ADMIN character (char 35 owned by root_gm)
    var offlineDenied =
        post(
            opClient,
            base + "/api/gm",
            opCookie,
            opCsrf,
            form(
                "action", "edit_character",
                "id", "35",
                "gold", "0",
                "cash_point", "0",
                "level", "1"));
    ok(
        offlineDenied.statusCode() == 403,
        "GM_OPERATOR edit_character on offline SUPER_ADMIN rejected 403 got="
            + offlineDenied.statusCode());
    try (var conn = db.open()) {
      ok(
          AdminSupport.scalar(conn, "SELECT gold FROM game_character WHERE id=35") == 10000
              && AdminSupport.scalar(conn, "SELECT level FROM game_character WHERE id=35") == 70
              && AdminSupport.scalar(conn, "SELECT cash_point FROM account WHERE id=3") == 9999,
          "offline SUPER_ADMIN character and account unchanged after 403");
    }

    // 2. GM_OPERATOR cannot edit online SUPER_ADMIN session character (built-in admin session)
    try (var conn = db.open()) {
      AdminSupport.update(
          conn, "INSERT OR IGNORE INTO account(id,login,cash_point) VALUES(4,'quota_player',1000)");
      AdminSupport.update(
          conn,
          "INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
              + "VALUES(36,4,0,'QuotaHero',25,1,0,100000)");
    }
    var adminChannel = new EmbeddedChannel();
    var adminSession = new Session(sessions.nextId(), adminChannel, Stage.GAME);
    adminSession.account("admin");
    adminSession.characterId(36);
    sessions.add(adminSession);
    try {
      var onlineDenied =
          post(
              opClient,
              base + "/api/gm",
              opCookie,
              opCsrf,
              form("action", "edit_character", "id", "36", "gold", "0"));
      ok(
          onlineDenied.statusCode() == 403,
          "GM_OPERATOR edit_character on online admin session rejected 403 got="
              + onlineDenied.statusCode());
      try (var conn = db.open()) {
        ok(
            AdminSupport.scalar(conn, "SELECT gold FROM game_character WHERE id=36") == 100000,
            "online SUPER_ADMIN session character gold unchanged after 403");
      }
    } finally {
      sessions.remove(adminSession);
      adminChannel.finishAndReleaseAll();
    }

    // 3. SUPER_ADMIN sliding-window edit quota rejections (zero DB mutation) under scoped caps
    // Clear prior admin quota rows from earlier edit_character assertions in main() so this
    // scoped-cap check starts with a fresh 10-minute sliding window.
    try (var conn = db.open()) {
      AdminSupport.update(conn, "DELETE FROM p9_gm_character_edit_quota WHERE actor='admin'");
    }
    String prevReqCap = System.getProperty("jfzr.p9.gmEditSuperAdminMaxRequests");
    String prevGoldCap = System.getProperty("jfzr.p9.gmEditSuperAdminMaxGoldDelta");
    String prevCashCap = System.getProperty("jfzr.p9.gmEditSuperAdminMaxCashDelta");
    long goldBefore11th;
    try (var quotaPlane =
        new AdminControlPlane(
            db,
            sessions,
            0,
            Map.of("admin", "Adm1n-Strong#2026!LiveGM".toCharArray()),
            true)) {
      String qBase = "http://127.0.0.1:" + quotaPlane.port();
      var qClient = HttpClient.newHttpClient();
      var qLogin =
          post(
              qClient,
              qBase + "/api/login",
              null,
              null,
              form("user", "admin", "password", "Adm1n-Strong#2026!LiveGM"));
      ok(qLogin.statusCode() == 200, "quota plane admin login 200");
      String qCookie = extractCookie(qLogin);
      String qCsrf = extractJsonString(qLogin.body(), "csrf");
      System.setProperty("jfzr.p9.gmEditSuperAdminMaxRequests", "10");
      System.setProperty("jfzr.p9.gmEditSuperAdminMaxGoldDelta", "50000000");
      System.setProperty("jfzr.p9.gmEditSuperAdminMaxCashDelta", "100000");
      var overGoldSingle =
          post(qClient, qBase + "/api/gm", qCookie, qCsrf,
              form("action", "edit_character", "id", "36", "gold", "50100001"));
      ok(overGoldSingle.statusCode() == 400, "single edit exceeding gold_delta rejected 400");
      var overCashSingle =
          post(qClient, qBase + "/api/gm", qCookie, qCsrf,
              form("action", "edit_character", "id", "36", "cash_point", "101001"));
      ok(overCashSingle.statusCode() == 400, "single edit exceeding cash_delta rejected 400");
      try (var conn = db.open()) {
        ok(
            AdminSupport.scalar(conn, "SELECT gold FROM game_character WHERE id=36") == 100000
                && AdminSupport.scalar(conn, "SELECT cash_point FROM account WHERE id=4") == 1000,
            "quota-rejected single edits leave DB unchanged");
      }
      var edit1 =
          post(qClient, qBase + "/api/gm", qCookie, qCsrf,
              form("action", "edit_character", "id", "36", "gold", "30100000"));
      ok(edit1.statusCode() == 200, "edit #1 within gold_delta ok");
      var overGoldCumulative =
          post(qClient, qBase + "/api/gm", qCookie, qCsrf,
              form("action", "edit_character", "id", "36", "gold", "0"));
      ok(overGoldCumulative.statusCode() == 400, "cumulative gold_delta rejected 400");
      var edit2 =
          post(qClient, qBase + "/api/gm", qCookie, qCsrf,
              form("action", "edit_character", "id", "36", "cash_point", "61000"));
      ok(edit2.statusCode() == 200, "edit #2 within cash_delta ok");
      var overCashCumulative =
          post(qClient, qBase + "/api/gm", qCookie, qCsrf,
              form("action", "edit_character", "id", "36", "cash_point", "0"));
      ok(overCashCumulative.statusCode() == 400, "cumulative cash_delta rejected 400");
      for (int i = 3; i <= 10; i++) {
        long targetGold = 30100000L + (i * 100L);
        var reqRes =
            post(qClient, qBase + "/api/gm", qCookie, qCsrf,
                form("action", "edit_character", "id", "36", "gold", Long.toString(targetGold)));
        ok(reqRes.statusCode() == 200, "edit within 10-request quota ok at i=" + i);
      }
      try (var conn = db.open()) {
        goldBefore11th = AdminSupport.scalar(conn, "SELECT gold FROM game_character WHERE id=36");
      }
      var overReq =
          post(qClient, qBase + "/api/gm", qCookie, qCsrf,
              form("action", "edit_character", "id", "36", "gold", Long.toString(goldBefore11th + 100L)));
      ok(overReq.statusCode() == 400, "11th edit_character rejected 400 by requests cap");
      try (var conn = db.open()) {
        ok(AdminSupport.scalar(conn, "SELECT gold FROM game_character WHERE id=36") == goldBefore11th,
            "11th quota-rejected edit leaves gold unchanged");
        var reqDenied =
            AdminSupport.rows(conn,
                "SELECT actor,after_json FROM p9_admin_audit_log "
                    + "WHERE action='edit_character_denied' ORDER BY id DESC LIMIT 1");
        ok(!reqDenied.isEmpty()
                && String.valueOf(reqDenied.getFirst().get("after_json")).contains("edit_quota_exceeded")
                && String.valueOf(reqDenied.getFirst().get("after_json")).contains("\"requests\""),
            "11th edit rejection audited with reason=requests");
      }
    } finally {
      if (prevReqCap == null) System.clearProperty("jfzr.p9.gmEditSuperAdminMaxRequests");
      else System.setProperty("jfzr.p9.gmEditSuperAdminMaxRequests", prevReqCap);
      if (prevGoldCap == null) System.clearProperty("jfzr.p9.gmEditSuperAdminMaxGoldDelta");
      else System.setProperty("jfzr.p9.gmEditSuperAdminMaxGoldDelta", prevGoldCap);
      if (prevCashCap == null) System.clearProperty("jfzr.p9.gmEditSuperAdminMaxCashDelta");
      else System.setProperty("jfzr.p9.gmEditSuperAdminMaxCashDelta", prevCashCap);
    }

    // 5. SUPER_ADMIN remains isolated from operator quota and can edit + rollback normally
    var adminEdit =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            aCsrf,
            form(
                "action", "edit_character",
                "id", "36",
                "gold", "1234567",
                "cash_point", "7777"));
    ok(
        adminEdit.statusCode() == 200 && adminEdit.body().contains("\"ok\":true"),
        "SUPER_ADMIN edit_character isolated from exhausted GM_OPERATOR quota");
    String adminEditRb = extractJsonString(adminEdit.body(), "rollbackToken");
    var adminRb =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            aCsrf,
            form("action", "rollback", "token", adminEditRb));
    ok(adminRb.statusCode() == 200, "SUPER_ADMIN rollback after edit_character ok");
    try (var conn = db.open()) {
      ok(
          AdminSupport.scalar(conn, "SELECT gold FROM game_character WHERE id=36")
                  == goldBefore11th
              && AdminSupport.scalar(conn, "SELECT cash_point FROM account WHERE id=4") == 61000,
          "SUPER_ADMIN rollback restored char 36 gold and cash_point");
      ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after SUPER_ADMIN edit+rollback");
    }
  }

  private static void verifyOperatorCannotTargetSuperAdmin(
      Database db,
      SessionManager sessions,
      HttpClient opClient,
      String base,
      String opCookie,
      String opCsrf)
      throws Exception {
    long banDeniedBefore = countAuditByAction(db, "ban_denied");
    for (String[] target :
        new String[][] {
          {"ACCOUNT", "admin"},
          {"ACCOUNT", "root_gm"},
          {"ACCOUNT", "ROOT_GM"},
          {"CHARACTER", "35"}
        }) {
      var res =
          post(
              opClient,
              base + "/api/gm",
              opCookie,
              opCsrf,
              form(
                  "action",
                  "ban",
                  "target_type",
                  target[0],
                  "target_value",
                  target[1],
                  "duration",
                  "3600",
                  "reason",
                  "p03_escalation"));
      ok(
          res.statusCode() == 403,
          "GM_OPERATOR ban " + target[0] + ":" + target[1] + " rejected 403 got=" + res.statusCode());
    }
    ok(!FairPlayBanStore.isBanned(db, "admin", 0L, ""), "console admin not banned");
    ok(!FairPlayBanStore.isBanned(db, "root_gm", 35L, ""), "rootBanned=false");
    ok(
        countAuditByAction(db, "ban_denied") == banDeniedBefore + 4,
        "4 protected ban attempts audited as ban_denied");

    // Kick protection on ACCOUNT, CHARACTER, and IP (via live SUPER_ADMIN session)
    var rootChannel =
        new EmbeddedChannel() {
          @Override
          protected SocketAddress remoteAddress0() {
            return new InetSocketAddress("203.0.113.99", 55000);
          }
        };
    var rootSession = new Session(sessions.nextId(), rootChannel, Stage.GAME);
    rootSession.account("root_gm");
    rootSession.characterId(35);
    sessions.add(rootSession);
    long kickDeniedBefore = countAuditByAction(db, "kick_denied");
    try {
      for (String[] target :
          new String[][] {
            {"ACCOUNT", "root_gm"},
            {"CHARACTER", "35"},
            {"IP", "203.0.113.99"}
          }) {
        var kickRes =
            post(
                opClient,
                base + "/api/gm",
                opCookie,
                opCsrf,
                form("action", "kick", "target_type", target[0], "target_value", target[1]));
        ok(
            kickRes.statusCode() == 403,
            "GM_OPERATOR kick " + target[0] + ":" + target[1] + " rejected 403");
        ok(!rootSession.isRevoked(), "SUPER_ADMIN session remains active after denied kick");
      }
      // In-game /gm kick by GM_OPERATOR against SUPER_ADMIN also denied cleanly
      Session opGameSession = new Session(sessions.nextId(), null, Stage.GAME);
      opGameSession.account("peer_gm");
      opGameSession.characterId(20);
      var inGameKick = LiveGmOperator.dispatchInGameGmCommand(opGameSession, "/gm kick ACCOUNT root_gm");
      ok(
          Boolean.FALSE.equals(inGameKick.get("ok"))
              && "access_denied".equals(inGameKick.get("error"))
              && !rootSession.isRevoked(),
          "in-game /gm kick against SUPER_ADMIN denied cleanly");
    } finally {
      sessions.remove(rootSession);
      rootChannel.finishAndReleaseAll();
    }
    ok(
        countAuditByAction(db, "kick_denied") == kickDeniedBefore + 4,
        "protected kick attempts audited as kick_denied");

    // Mute protection on SUPER_ADMIN character
    long muteDeniedBefore = countAuditByAction(db, "mute_denied");
    var muteRes =
        post(
            opClient,
            base + "/api/gm",
            opCookie,
            opCsrf,
            form("action", "mute", "id", "35", "seconds", "600"));
    ok(muteRes.statusCode() == 403, "GM_OPERATOR mute SUPER_ADMIN char rejected 403");
    ok(!ServerTuning.silenced(db, 35L), "SUPER_ADMIN char not silenced");
    ok(
        countAuditByAction(db, "mute_denied") == muteDeniedBefore + 1,
        "protected mute attempt audited as mute_denied");

    // Regular player mute & unmute still works for GM_OPERATOR
    var regMute =
        post(
            opClient,
            base + "/api/gm",
            opCookie,
            opCsrf,
            form("action", "mute", "id", "20", "seconds", "120"));
    ok(regMute.statusCode() == 200 && ServerTuning.silenced(db, 20L), "GM_OPERATOR can mute regular char");
    var regUnmute =
        post(
            opClient,
            base + "/api/gm",
            opCookie,
            opCsrf,
            form("action", "mute", "id", "20", "seconds", "0"));
    ok(regUnmute.statusCode() == 200 && !ServerTuning.silenced(db, 20L), "GM_OPERATOR can unmute regular char");

    // GM_OPERATOR cannot call edit_character on SUPER_ADMIN or regular player characters
    verifyOperatorCannotEditCharacter(db, opClient, base, opCookie, opCsrf);
  }

  private static void verifyKickIpNormalizationAndSuperAdminGuard(
      Database db,
      SessionManager sessions,
      HttpClient opClient,
      String base,
      String opCookie,
      String opCsrf)
      throws Exception {
    // 1. GM_OPERATOR 使用空白括号、%zone 或 IPv4-mapped IPv6 变体踢 SUPER_ADMIN 在线会话均应被 403 拒绝
    var saChannel =
        new EmbeddedChannel() {
          @Override
          protected SocketAddress remoteAddress0() {
            return new InetSocketAddress("10.0.0.5", 55100);
          }
        };
    var saSession = new Session(sessions.nextId(), saChannel, Stage.GAME);
    saSession.account("root_gm");
    saSession.characterId(35);
    sessions.add(saSession);

    Session opGameSession = new Session(sessions.nextId(), null, Stage.GAME);
    opGameSession.account("peer_gm");
    opGameSession.characterId(20);

    long kickDeniedBefore = countAuditByAction(db, "kick_denied");
    long kickBefore = countAuditByAction(db, "kick");
    try {
      String[] protectedVariants = {
        "10.0.0.5",
        "[ 10.0.0.5 ]",
        "10.0.0.5 %eth0",
        "::ffff:10.0.0.5",
        "[ ::ffff:10.0.0.5 %eth0 ]"
      };
      for (String ipVariant : protectedVariants) {
        var res =
            post(
                opClient,
                base + "/api/gm",
                opCookie,
                opCsrf,
                form("action", "kick", "target_type", "IP", "target_value", ipVariant));
        ok(
            res.statusCode() == 403,
            "GM_OPERATOR Web kick IP=" + ipVariant + " 应返回 403，实际=" + res.statusCode());
        ok(!saSession.isRevoked() && saChannel.isActive(), "SUPER_ADMIN 会话与通道应保持活跃");
        try (var conn = db.open()) {
          var latestDenied =
              AdminSupport.rows(
                  conn,
                  "SELECT target, after_json FROM p9_admin_audit_log "
                      + "WHERE action='kick_denied' ORDER BY id DESC LIMIT 1");
          ok(
              !latestDenied.isEmpty()
                  && "IP:10.0.0.5".equals(latestDenied.getFirst().get("target")),
              "kick_denied 审计目标应为规范化后的 IP:10.0.0.5，变体=" + ipVariant);
        }
      }

      // 游戏内 /gm kick IP 含空格变体同样被拒且返回 access_denied
      for (String cmd :
          new String[] {"/gm kick IP [ 10.0.0.5 ]", "/gm kick IP 10.0.0.5 %eth0"}) {
        var inGameRes = LiveGmOperator.dispatchInGameGmCommand(opGameSession, cmd);
        ok(
            Boolean.FALSE.equals(inGameRes.get("ok"))
                && "access_denied".equals(inGameRes.get("error"))
                && !saSession.isRevoked()
                && saChannel.isActive(),
            "游戏内踢人命令应拒绝并保持 SUPER_ADMIN 会话活跃: " + cmd);
      }

      ok(
          countAuditByAction(db, "kick_denied") == kickDeniedBefore + protectedVariants.length + 2,
          "所有被拒的 IP 踢人变体均应写入 kick_denied 审计");
      ok(
          countAuditByAction(db, "kick") == kickBefore,
          "被拒的 IP 踢人不应写入 kick 审计");

      // 2. 非法 IP 字面量在 Web 返回 400 invalid_request、游戏内返回 invalid_ip_target 且不写审计
      long totalAuditBefore;
      try (var conn = db.open()) {
        totalAuditBefore = AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_admin_audit_log");
      }
      for (String invalidIp : new String[] {"bad-ip", "not-an-ip", "[ ]"}) {
        var webBad =
            post(
                opClient,
                base + "/api/gm",
                opCookie,
                opCsrf,
                form("action", "kick", "target_type", "IP", "target_value", invalidIp));
        ok(
            webBad.statusCode() == 400 && webBad.body().contains("invalid_request"),
            "非法 IP=" + invalidIp + " Web 踢人应返回 400 invalid_request，实际=" + webBad.statusCode());
        var gameBad =
            LiveGmOperator.dispatchInGameGmCommand(opGameSession, "/gm kick IP " + invalidIp);
        ok(
            Boolean.FALSE.equals(gameBad.get("ok"))
                && "invalid_ip_target".equals(gameBad.get("error")),
            "非法 IP=" + invalidIp + " 游戏内踢人应返回 invalid_ip_target，实际=" + gameBad);
      }
      ok(!saSession.isRevoked() && saChannel.isActive(), "非法 IP 踢人后 SUPER_ADMIN 会话仍活跃");
      try (var conn = db.open()) {
        ok(
            AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_admin_audit_log")
                == totalAuditBefore,
            "非法 IP 踢人不应写入任何审计记录");
      }
    } finally {
      sessions.remove(saSession);
      saChannel.finishAndReleaseAll();
    }

    // 3. 普通玩家合法 IPv4 与 IPv6 踢人应正常规范化、写入审计并踢出对应会话
    var ipv4Channel =
        new EmbeddedChannel() {
          @Override
          protected SocketAddress remoteAddress0() {
            return new InetSocketAddress("198.51.100.12", 55200);
          }
        };
    var ipv4Session = new Session(sessions.nextId(), ipv4Channel, Stage.GAME);
    ipv4Session.account("player1");
    ipv4Session.characterId(10);
    sessions.add(ipv4Session);

    var ipv6Channel =
        new EmbeddedChannel() {
          @Override
          protected SocketAddress remoteAddress0() {
            try {
              return new InetSocketAddress(InetAddress.getByName("2001:db8::42"), 55201);
            } catch (UnknownHostException ex) {
              throw new IllegalStateException(ex);
            }
          }
        };
    var ipv6Session = new Session(sessions.nextId(), ipv6Channel, Stage.GAME);
    ipv6Session.account("player2");
    ipv6Session.characterId(20);
    sessions.add(ipv6Session);

    try {
      var v4Res =
          post(
              opClient,
              base + "/api/gm",
              opCookie,
              opCsrf,
              form("action", "kick", "target_type", "IP", "target_value", "[ 198.51.100.12 ]"));
      ok(
          v4Res.statusCode() == 200
              && v4Res.body().contains("\"ok\":true")
              && extractJsonLong(v4Res.body(), "kicked") == 1L,
          "普通玩家合法 IPv4 踢人应返回 ok=true, kicked=1，实际=" + v4Res.body());
      ok(ipv4Session.isRevoked() && !ipv4Channel.isActive(), "普通玩家 IPv4 会话应被断开");

      var v6Res =
          post(
              opClient,
              base + "/api/gm",
              opCookie,
              opCsrf,
              form("action", "kick", "target_type", "IP", "target_value", "[ 2001:db8::42 %eth0 ]"));
      ok(
          v6Res.statusCode() == 200
              && v6Res.body().contains("\"ok\":true")
              && extractJsonLong(v6Res.body(), "kicked") == 1L,
          "普通玩家合法 IPv6 踢人应返回 ok=true, kicked=1，实际=" + v6Res.body());
      ok(ipv6Session.isRevoked() && !ipv6Channel.isActive(), "普通玩家 IPv6 会话应被断开");

      try (var conn = db.open()) {
        ok(
            AdminSupport.scalar(
                    conn,
                    "SELECT COUNT(*) FROM p9_admin_audit_log "
                        + "WHERE action='kick' AND target='IP:198.51.100.12'")
                >= 1,
            "IPv4 踢人审计应记录规范化目标 IP:198.51.100.12");
        ok(
            AdminSupport.scalar(
                    conn,
                    "SELECT COUNT(*) FROM p9_admin_audit_log "
                        + "WHERE action='kick' AND target='IP:2001:db8:0:0:0:0:0:42'")
                >= 1,
            "IPv6 踢人审计应记录规范化目标 IP:2001:db8:0:0:0:0:0:42");
        ok(LiveGmOperator.verifyAuditChain(conn), "IP 踢人护栏回归后审计链应完整");
      }
    } finally {
      sessions.remove(ipv4Session);
      sessions.remove(ipv6Session);
      ipv4Channel.finishAndReleaseAll();
      ipv6Channel.finishAndReleaseAll();
    }
  }

  private static void verifyOperatorCannotEditCharacter(
      Database db, HttpClient opClient, String base, String opCookie, String opCsrf)
      throws Exception {
    long deniedBefore;
    long rootLevelBefore;
    long rootGoldBefore;
    long rootCashBefore;
    long playerLevelBefore;
    long playerGoldBefore;
    long playerCashBefore;
    long playerVipBefore;
    try (var conn = db.open()) {
      deniedBefore =
          AdminSupport.scalar(
              conn,
              "SELECT COUNT(*) FROM p9_admin_audit_log "
                  + "WHERE action='access_denied' AND target='edit_character:403' AND actor='operator'");
      rootLevelBefore = AdminSupport.scalar(conn, "SELECT level FROM game_character WHERE id=35");
      rootGoldBefore = AdminSupport.scalar(conn, "SELECT gold FROM game_character WHERE id=35");
      rootCashBefore = AdminSupport.scalar(conn, "SELECT cash_point FROM account WHERE id=3");
      playerLevelBefore = AdminSupport.scalar(conn, "SELECT level FROM game_character WHERE id=10");
      playerGoldBefore = AdminSupport.scalar(conn, "SELECT gold FROM game_character WHERE id=10");
      playerCashBefore = AdminSupport.scalar(conn, "SELECT cash_point FROM account WHERE id=1");
      playerVipBefore =
          AdminSupport.scalar(conn, "SELECT vip_step FROM character_vip WHERE character_id=10");
    }

    var editRootRes =
        post(
            opClient,
            base + "/api/gm",
            opCookie,
            opCsrf,
            form(
                "action",
                "edit_character",
                "id",
                "35",
                "level",
                "1",
                "gold",
                "0",
                "cash_point",
                "0"));
    ok(
        editRootRes.statusCode() == 403,
        "GM_OPERATOR edit_character on SUPER_ADMIN char rejected 403 got="
            + editRootRes.statusCode());

    var editPlayerRes =
        post(
            opClient,
            base + "/api/gm",
            opCookie,
            opCsrf,
            form(
                "action",
                "edit_character",
                "id",
                "10",
                "level",
                "99",
                "gold",
                "99999999",
                "cash_point",
                "888888",
                "vip_step",
                "15"));
    ok(
        editPlayerRes.statusCode() == 403,
        "GM_OPERATOR edit_character on regular player char rejected 403 got="
            + editPlayerRes.statusCode());

    try (var conn = db.open()) {
      ok(
          AdminSupport.scalar(conn, "SELECT level FROM game_character WHERE id=35")
              == rootLevelBefore,
          "SUPER_ADMIN char level unchanged after denied edit_character");
      ok(
          AdminSupport.scalar(conn, "SELECT gold FROM game_character WHERE id=35")
              == rootGoldBefore,
          "SUPER_ADMIN char gold unchanged after denied edit_character");
      ok(
          AdminSupport.scalar(conn, "SELECT cash_point FROM account WHERE id=3") == rootCashBefore,
          "SUPER_ADMIN account cash_point unchanged after denied edit_character");
      ok(
          AdminSupport.scalar(conn, "SELECT level FROM game_character WHERE id=10")
              == playerLevelBefore,
          "regular player char level unchanged after denied edit_character");
      ok(
          AdminSupport.scalar(conn, "SELECT gold FROM game_character WHERE id=10")
              == playerGoldBefore,
          "regular player char gold unchanged after denied edit_character");
      ok(
          AdminSupport.scalar(conn, "SELECT cash_point FROM account WHERE id=1")
              == playerCashBefore,
          "regular player account cash_point unchanged after denied edit_character");
      ok(
          AdminSupport.scalar(conn, "SELECT vip_step FROM character_vip WHERE character_id=10")
              == playerVipBefore,
          "regular player vip_step unchanged after denied edit_character");
      long deniedAfter =
          AdminSupport.scalar(
              conn,
              "SELECT COUNT(*) FROM p9_admin_audit_log "
                  + "WHERE action='access_denied' AND target='edit_character:403' AND actor='operator'");
      ok(
          deniedAfter >= deniedBefore + 1,
          "GM_OPERATOR 403 edit_character persisted as access_denied in p9_admin_audit_log");
    }
  }

  private static void verifyReservedIpBanBlacklist(
      Database db,
      HttpClient adminClient,
      String base,
      String aCookie,
      String aCsrf,
      HttpClient opClient,
      String opCookie,
      String opCsrf)
      throws Exception {
    long banDeniedBefore = countAuditByAction(db, "ban_denied");
    List<String> reservedIps =
        List.of(
            "127.0.0.1",
            "127.0.0.2",
            "::1",
            "0:0:0:0:0:0:0:1",
            "[::1]",
            "::ffff:127.0.0.1",
            "0.0.0.0",
            "::",
            "localhost");
    for (String ip : reservedIps) {
      var opRes =
          post(
              opClient,
              base + "/api/gm",
              opCookie,
              opCsrf,
              form(
                  "action",
                  "ban",
                  "target_type",
                  "IP",
                  "target_value",
                  ip,
                  "duration",
                  "3600",
                  "reason",
                  "reserved_ip_test"));
      ok(opRes.statusCode() == 400, "operator IP ban " + ip + " rejected 400 got=" + opRes.statusCode());
      ok(!FairPlayBanStore.isBanned(db, "", 0L, ip), "reserved IP not persisted: " + ip);
    }
    var adminLoopback =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            aCsrf,
            form(
                "action",
                "ban",
                "target_type",
                "IP",
                "target_value",
                "127.0.0.1",
                "duration",
                "3600",
                "reason",
                "admin_loopback_test"));
    ok(adminLoopback.statusCode() == 400, "even SUPER_ADMIN cannot ban 127.0.0.1");
    ok(
        countAuditByAction(db, "ban_denied") == banDeniedBefore + reservedIps.size() + 1,
        "reserved IP rejections audited as ban_denied");

    // Regular routable player IP ban + unban by GM_OPERATOR still succeeds
    var okIpBan =
        post(
            opClient,
            base + "/api/gm",
            opCookie,
            opCsrf,
            form(
                "action",
                "ban",
                "target_type",
                "IP",
                "target_value",
                "203.0.113.42",
                "duration",
                "3600",
                "reason",
                "regular_ip_ban"));
    ok(okIpBan.statusCode() == 200, "regular IP ban allowed for GM_OPERATOR");
    long ipBanId = extractJsonLong(okIpBan.body(), "banId");
    ok(FairPlayBanStore.isBanned(db, "", 0L, "203.0.113.42"), "regular IP ban active");
    var okIpUnban =
        post(
            opClient,
            base + "/api/gm",
            opCookie,
            opCsrf,
            form("action", "unban", "ban_id", Long.toString(ipBanId)));
    ok(okIpUnban.statusCode() == 200, "GM_OPERATOR can unban own IP ban");
    ok(!FairPlayBanStore.isBanned(db, "", 0L, "203.0.113.42"), "regular IP unbanned");
  }

  private static void verifyAdminBindHostIpRejection(Path dir) throws Exception {
    Path bindDbFile = dir.resolve("bind-host-check.db");
    String prevHost = System.getProperty("jfzr.p9.adminHost");
    System.setProperty("jfzr.p9.adminHost", "198.51.100.10");
    try (var bindDb = new Database(bindDbFile.toString());
        var bindPlane =
            new AdminControlPlane(
                bindDb,
                new SessionManager(),
                0,
                Map.of("admin", "Adm1n-Strong#2026!LiveGM".toCharArray()),
                true)) {
      String bindBase = "http://127.0.0.1:" + bindPlane.port();
      var bindClient = HttpClient.newHttpClient();
      var bindLogin =
          post(
              bindClient,
              bindBase + "/api/login",
              null,
              null,
              form("user", "admin", "password", "Adm1n-Strong#2026!LiveGM"));
      ok(bindLogin.statusCode() == 200, "bind host plane login 200");
      String bCookie = extractCookie(bindLogin);
      String bCsrf = extractJsonString(bindLogin.body(), "csrf");
      for (String boundIp : List.of("198.51.100.10", "::ffff:198.51.100.10")) {
        var boundRes =
            post(
                bindClient,
                bindBase + "/api/gm",
                bCookie,
                bCsrf,
                form(
                    "action",
                    "ban",
                    "target_type",
                    "IP",
                    "target_value",
                    boundIp,
                    "duration",
                    "3600",
                    "reason",
                    "bind_host_ban_test"));
        ok(
            boundRes.statusCode() == 400,
            "current admin bind host IP rejected 400: " + boundIp);
        ok(!FairPlayBanStore.isBanned(bindDb, "", 0L, boundIp), "admin bind host IP not persisted");
      }
      try (var conn = bindDb.open()) {
        ok(
            AdminSupport.scalar(
                    conn, "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action='ban_denied'")
                == 2,
            "admin bind host rejections audited");
        ok(LiveGmOperator.verifyAuditChain(conn), "bind host plane audit chain valid");
      }
    } finally {
      if (prevHost == null) {
        System.clearProperty("jfzr.p9.adminHost");
      } else {
        System.setProperty("jfzr.p9.adminHost", prevHost);
      }
    }
  }

  private static void verifyUnbanIssuerHierarchy(
      Database db,
      HttpClient adminClient,
      String base,
      String aCookie,
      String aCsrf,
      HttpClient opClient,
      String opCookie,
      String opCsrf)
      throws Exception {
    // 1. SUPER_ADMIN issues ban on player1 -> GM_OPERATOR cannot unban (403, playerStillBanned=true)
    var adminBan =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            aCsrf,
            form(
                "action",
                "ban",
                "target_type",
                "ACCOUNT",
                "target_value",
                "player1",
                "duration",
                "3600",
                "reason",
                "super_admin_ban"));
    ok(adminBan.statusCode() == 200, "SUPER_ADMIN ban player1 ok");
    long adminBanId = extractJsonLong(adminBan.body(), "banId");

    long unbanDeniedBefore = countAuditByAction(db, "unban_denied");
    var opUnbanAdmin =
        post(
            opClient,
            base + "/api/gm",
            opCookie,
            opCsrf,
            form("action", "unban", "ban_id", Long.toString(adminBanId)));
    ok(opUnbanAdmin.statusCode() == 403, "GM_OPERATOR unban SUPER_ADMIN ban rejected 403");
    ok(FairPlayBanStore.isBanned(db, "player1", 0L, ""), "playerStillBanned=true after denied unban");

    // 2. fairplay-engine ban -> GM_OPERATOR cannot unban (403)
    long fpBanId;
    long peerBanId;
    try (var conn = db.open()) {
      fpBanId =
          FairPlayBanStore.ban(conn, "ACCOUNT", "fp_victim", 3600, "fairplay_auto", "fairplay-engine");
      peerBanId = FairPlayBanStore.ban(conn, "ACCOUNT", "peer_victim", 3600, "peer_ban", "peer_gm");
    }
    var opUnbanFp =
        post(
            opClient,
            base + "/api/gm",
            opCookie,
            opCsrf,
            form("action", "unban", "ban_id", Long.toString(fpBanId)));
    ok(opUnbanFp.statusCode() == 403, "GM_OPERATOR unban fairplay-engine ban rejected 403");
    ok(FairPlayBanStore.isBanned(db, "fp_victim", 0L, ""), "fairplay-engine ban remains active");
    ok(
        countAuditByAction(db, "unban_denied") == unbanDeniedBefore + 2,
        "2 protected unban attempts audited as unban_denied");

    // 3. GM_OPERATOR CAN unban peer GM_OPERATOR ban
    var opUnbanPeer =
        post(
            opClient,
            base + "/api/gm",
            opCookie,
            opCsrf,
            form("action", "unban", "ban_id", Long.toString(peerBanId)));
    ok(opUnbanPeer.statusCode() == 200, "GM_OPERATOR can unban peer GM_OPERATOR ban");
    ok(!FairPlayBanStore.isBanned(db, "peer_victim", 0L, ""), "peer GM ban lifted");

    // 4. SUPER_ADMIN CAN unban both SUPER_ADMIN ban and fairplay-engine ban
    var adminUnbanOwn =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            aCsrf,
            form("action", "unban", "ban_id", Long.toString(adminBanId)));
    ok(adminUnbanOwn.statusCode() == 200, "SUPER_ADMIN unban own ban ok");
    var adminUnbanFp =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            aCsrf,
            form("action", "unban", "ban_id", Long.toString(fpBanId)));
    ok(adminUnbanFp.statusCode() == 200, "SUPER_ADMIN unban fairplay-engine ban ok");
    ok(!FairPlayBanStore.isBanned(db, "player1", 0L, ""), "player1 unbanned by SUPER_ADMIN");
    ok(!FairPlayBanStore.isBanned(db, "fp_victim", 0L, ""), "fp_victim unbanned by SUPER_ADMIN");
  }

  private static long countAuditByAction(Database db, String action) throws Exception {
    try (var conn = db.open()) {
      return AdminSupport.scalar(
          conn, "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action=?", action);
    }
  }

  private static void verifyMutePersistenceAcrossRestart(
      Database db, SessionManager sessions) throws Exception {
    Map<String, char[]> freshSecrets1 =
        Map.of("admin", "Adm1n-Strong#2026!LiveGM".toCharArray());
    try (var restarted = new AdminControlPlane(db, sessions, 0, freshSecrets1, true)) {
      ok(ServerTuning.silenced(db, 10), "mute survives AdminControlPlane restart");
      String base = "http://127.0.0.1:" + restarted.port();
      var client = HttpClient.newHttpClient();
      var loginRes =
          post(
              client,
              base + "/api/login",
              null,
              null,
              form("user", "admin", "password", "Adm1n-Strong#2026!LiveGM"));
      ok(loginRes.statusCode() == 200, "restarted admin login 200");
      var unmuteRes =
          post(
              client,
              base + "/api/gm",
              extractCookie(loginRes),
              extractJsonString(loginRes.body(), "csrf"),
              form("action", "mute", "id", "10", "seconds", "0"));
      ok(unmuteRes.statusCode() == 200 && !ServerTuning.silenced(db, 10), "unmute after restart ok");
    }
    Map<String, char[]> freshSecrets2 =
        Map.of("admin", "Adm1n-Strong#2026!LiveGM".toCharArray());
    try (var restartedAgain = new AdminControlPlane(db, sessions, 0, freshSecrets2, true)) {
      ok(!ServerTuning.silenced(db, 10), "unmute persists across subsequent restart");
    }
  }

  private static String extractJsonArray(String json, String key) {
    String pat = "\"" + key + "\":[";
    int idx = json.indexOf(pat);
    if (idx < 0) {
      throw new AssertionError("Missing array key " + key + " in " + json);
    }
    int start = idx + pat.length() - 1;
    int end = json.indexOf(']', start);
    if (end < 0) {
      throw new AssertionError("Unterminated array key " + key + " in " + json);
    }
    return json.substring(start, end + 1);
  }

  private static void verifyMailIdempotencyAndRestart(
      Path dir, SessionManager sessions) throws Exception {
    Path idemDbPath = dir.resolve("mail-idempotency.db");
    try (Database db = new Database(idemDbPath.toString())) {
      db.applySchema();
      org.jfzr.data.EquipmentMigration.apply(db);
      seedFixture(db);
      verifyMailIdempotencyAndRestartOnDb(db, sessions);
    }
  }

  private static void verifyMailIdempotencyAndRestartOnDb(
      Database db, SessionManager sessions) throws Exception {
    final String batchId1;
    final long auditId1;
    final String mailIds1;
    final long mailCountBeforeRestart;

    Map<String, char[]> secrets1 =
        Map.of(
            "admin", "Adm1n-Strong#2026!LiveGM".toCharArray(),
            "operator", "Oper-Strong#2026!LiveGM".toCharArray());
    try (var plane1 = new AdminControlPlane(db, sessions, 0, secrets1, true)) {
      String base = "http://127.0.0.1:" + plane1.port();
      var adminClient = HttpClient.newHttpClient();
      var opClient = HttpClient.newHttpClient();

      var aLogin =
          post(
              adminClient,
              base + "/api/login",
              null,
              null,
              form("user", "admin", "password", "Adm1n-Strong#2026!LiveGM"));
      ok(aLogin.statusCode() == 200, "idempotency test admin login 200");
      String aCookie = extractCookie(aLogin);
      String aCsrf = extractJsonString(aLogin.body(), "csrf");

      var opLogin =
          post(
              opClient,
              base + "/api/login",
              null,
              null,
              form("user", "operator", "password", "Oper-Strong#2026!LiveGM"));
      ok(opLogin.statusCode() == 200, "idempotency test operator login 200");
      String opCookie = extractCookie(opLogin);
      String opCsrf = extractJsonString(opLogin.body(), "csrf");

      long mailBefore = countRowsIfTableExists(db, "track2_mail");
      long dispatchBefore = countRowsIfTableExists(db, "p9_gm_mail_dispatches");
      long sendAuditBefore = countAuditByAction(db, "send_mail");

      String firstBody =
          form(
              "action", "send_mail",
              "owner", "10",
              "title", "幂等测试奖励",
              "message", "首笔发放内容",
              "gold", "500",
              "item", "Event_Bind_EnhanceStone",
              "qty", "3",
              "idempotency_key", "idem-mail-001");
      var firstRes = post(adminClient, base + "/api/gm", aCookie, aCsrf, firstBody);
      ok(
          firstRes.statusCode() == 200
              && firstRes.body().contains("\"sentCount\":1")
              && !firstRes.body().contains("\"idempotentReplay\":true"),
          "first idempotent send_mail succeeds got=" + firstRes.body());
      batchId1 = extractJsonString(firstRes.body(), "batchId");
      auditId1 = extractJsonLong(firstRes.body(), "auditId");
      mailIds1 = extractJsonArray(firstRes.body(), "mailIds");
      ok(
          countRowsIfTableExists(db, "track2_mail") == mailBefore + 1
              && countRowsIfTableExists(db, "p9_gm_mail_dispatches") == dispatchBefore + 1
              && countAuditByAction(db, "send_mail") == sendAuditBefore + 1,
          "first idempotent send_mail writes single mail, dispatch, and audit row");

      // Replay exact same key & payload
      var replayRes = post(adminClient, base + "/api/gm", aCookie, aCsrf, firstBody);
      ok(
          replayRes.statusCode() == 200
              && replayRes.body().contains("\"idempotentReplay\":true")
              && replayRes.body().contains("\"sentCount\":1")
              && batchId1.equals(extractJsonString(replayRes.body(), "batchId"))
              && auditId1 == extractJsonLong(replayRes.body(), "auditId")
              && mailIds1.equals(extractJsonArray(replayRes.body(), "mailIds")),
          "idempotent replay returns identical batchId/mailIds/auditId got=" + replayRes.body());
      ok(
          countRowsIfTableExists(db, "track2_mail") == mailBefore + 1
              && countRowsIfTableExists(db, "p9_gm_mail_dispatches") == dispatchBefore + 1
              && countAuditByAction(db, "send_mail") == sendAuditBefore + 1,
          "idempotent replay writes zero duplicate mail, dispatch, or audit rows");

      // Same key with modified gold / owner / title / actor -> 400 conflict, zero writes
      var conflictGold =
          post(
              adminClient,
              base + "/api/gm",
              aCookie,
              aCsrf,
              form(
                  "action", "send_mail",
                  "owner", "10",
                  "title", "幂等测试奖励",
                  "message", "首笔发放内容",
                  "gold", "501",
                  "item", "Event_Bind_EnhanceStone",
                  "qty", "3",
                  "idempotency_key", "idem-mail-001"));
      ok(
          conflictGold.statusCode() == 400 && conflictGold.body().contains("invalid_request"),
          "idempotency conflict on gold rejected 400 got=" + conflictGold.statusCode());

      var conflictOwner =
          post(
              adminClient,
              base + "/api/gm",
              aCookie,
              aCsrf,
              form(
                  "action", "send_mail",
                  "owner", "20",
                  "title", "幂等测试奖励",
                  "message", "首笔发放内容",
                  "gold", "500",
                  "item", "Event_Bind_EnhanceStone",
                  "qty", "3",
                  "idempotency_key", "idem-mail-001"));
      ok(
          conflictOwner.statusCode() == 400 && conflictOwner.body().contains("invalid_request"),
          "idempotency conflict on owner rejected 400 got=" + conflictOwner.statusCode());

      var conflictActor = post(opClient, base + "/api/gm", opCookie, opCsrf, firstBody);
      ok(
          conflictActor.statusCode() == 400 && conflictActor.body().contains("invalid_request"),
          "idempotency conflict on different actor rejected 400 got=" + conflictActor.statusCode());

      // Invalid idempotency_key formats rejected 400
      for (String badKey : List.of("bad key", "k".repeat(65), "bad\nkey")) {
        var badKeyRes =
            post(
                adminClient,
                base + "/api/gm",
                aCookie,
                aCsrf,
                form(
                    "action", "send_mail",
                    "owner", "10",
                    "gold", "10",
                    "idempotency_key", badKey));
        ok(badKeyRes.statusCode() == 400, "invalid idempotency_key rejected 400");
      }
      ok(
          countRowsIfTableExists(db, "track2_mail") == mailBefore + 1,
          "conflicts and invalid keys write zero track2_mail rows");

      // Quota non-consumption on replay & quota failure does not occupy key
      String opFirstBody =
          form(
              "action", "send_mail",
              "owner", "10",
              "title", "配额幂等首笔",
              "gold", "10",
              "idempotency_key", "idem-op-quota-1");
      var opFirst = post(opClient, base + "/api/gm", opCookie, opCsrf, opFirstBody);
      ok(opFirst.statusCode() == 200, "operator first idempotent send ok");
      long mailAfterOpFirst = countRowsIfTableExists(db, "track2_mail");
      for (int i = 0; i < 11; i++) {
        var opReplay = post(opClient, base + "/api/gm", opCookie, opCsrf, opFirstBody);
        ok(
            opReplay.statusCode() == 200
                && opReplay.body().contains("\"idempotentReplay\":true"),
            "operator replay does not consume quota at i=" + i);
      }
      ok(
          countRowsIfTableExists(db, "track2_mail") == mailAfterOpFirst,
          "11 operator replays write zero extra mail rows");
      for (int i = 2; i <= 10; i++) {
        var opNext =
            post(
                opClient,
                base + "/api/gm",
                opCookie,
                opCsrf,
                form(
                    "action", "send_mail",
                    "owner", "10",
                    "title", "配额幂等" + i,
                    "gold", "10",
                    "idempotency_key", "idem-op-quota-" + i));
        ok(opNext.statusCode() == 200, "operator distinct send within quota ok at i=" + i);
      }
      var opOverQuota =
          post(
              opClient,
              base + "/api/gm",
              opCookie,
              opCsrf,
              form(
                  "action", "send_mail",
                  "owner", "10",
                  "title", "配额超限不占键",
                  "gold", "10",
                  "idempotency_key", "idem-op-quota-exceeded"));
      ok(opOverQuota.statusCode() == 400, "operator 11th distinct send rejected 400 by quota");
      try (var conn = db.open()) {
        ok(
            AdminSupport.scalar(
                    conn,
                    "SELECT COUNT(*) FROM p9_gm_mail_idempotency WHERE idempotency_key=?",
                    "idem-op-quota-exceeded")
                == 0,
            "quota-rejected send_mail does not occupy idempotency ledger");
      }

      // System property jfzr.p9.requireMailIdempotencyKey=true
      System.setProperty("jfzr.p9.requireMailIdempotencyKey", "true");
      try {
        var missingKeyRes =
            post(
                adminClient,
                base + "/api/gm",
                aCookie,
                aCsrf,
                form("action", "send_mail", "owner", "10", "title", "缺键校验", "gold", "10"));
        ok(
            missingKeyRes.statusCode() == 400,
            "requireMailIdempotencyKey=true rejects missing key 400 got="
                + missingKeyRes.statusCode());
        var withKeyRes =
            post(
                adminClient,
                base + "/api/gm",
                aCookie,
                aCsrf,
                form(
                    "action", "send_mail",
                    "owner", "10",
                    "title", "带键校验",
                    "gold", "10",
                    "idempotency_key", "idem-required-ok-1"));
        ok(
            withKeyRes.statusCode() == 200,
            "requireMailIdempotencyKey=true accepts valid key 200");
      } finally {
        System.clearProperty("jfzr.p9.requireMailIdempotencyKey");
      }

      mailCountBeforeRestart = countRowsIfTableExists(db, "track2_mail");
    }

    // Restart AdminControlPlane and replay persisted idempotency key
    Map<String, char[]> secrets2 = Map.of("admin", "Adm1n-Strong#2026!LiveGM".toCharArray());
    try (var plane2 = new AdminControlPlane(db, sessions, 0, secrets2, true)) {
      String base2 = "http://127.0.0.1:" + plane2.port();
      var adminClient2 = HttpClient.newHttpClient();
      var aLogin2 =
          post(
              adminClient2,
              base2 + "/api/login",
              null,
              null,
              form("user", "admin", "password", "Adm1n-Strong#2026!LiveGM"));
      ok(aLogin2.statusCode() == 200, "restarted idempotency admin login 200");
      String aCookie2 = extractCookie(aLogin2);
      String aCsrf2 = extractJsonString(aLogin2.body(), "csrf");

      var restartReplay =
          post(
              adminClient2,
              base2 + "/api/gm",
              aCookie2,
              aCsrf2,
              form(
                  "action", "send_mail",
                  "owner", "10",
                  "title", "幂等测试奖励",
                  "message", "首笔发放内容",
                  "gold", "500",
                  "item", "Event_Bind_EnhanceStone",
                  "qty", "3",
                  "idempotency_key", "idem-mail-001"));
      ok(
          restartReplay.statusCode() == 200
              && restartReplay.body().contains("\"idempotentReplay\":true")
              && batchId1.equals(extractJsonString(restartReplay.body(), "batchId"))
              && auditId1 == extractJsonLong(restartReplay.body(), "auditId")
              && mailIds1.equals(extractJsonArray(restartReplay.body(), "mailIds")),
          "replayed key after restart returns original batchId/mailIds/auditId got="
              + restartReplay.body());
      ok(
          countRowsIfTableExists(db, "track2_mail") == mailCountBeforeRestart,
          "replayed key after restart writes zero track2_mail rows");
      try (var conn = db.open()) {
        ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after mail idempotency tests");
      }
    }
  }

  private static void cleanFixture(Path dir) throws Exception {
    try (var stream = Files.walk(dir)) {
      stream
          .sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                }
              });
    }
  }

  private static void verifyFairPlayThresholdSnapshotAndConcurrency(
      Path dir, SessionManager sessions) throws Exception {
    // 1. Direct ServerTuning.validateSnapshot checks
    ServerTuning.validateSnapshot(
        Map.of("observe", 90.0, "correct", 120.0, "quarantine", 150.0, "suspend", 200.0));
    expectIllegalArgument(
        () ->
            ServerTuning.validateSnapshot(
                Map.of("observe", 90.0, "correct", 90.0, "quarantine", 150.0, "suspend", 200.0)),
        "threshold_order",
        "validateSnapshot rejects observe == correct");
    expectIllegalArgument(
        () ->
            ServerTuning.validateSnapshot(
                Map.of("observe", 120.0, "correct", 90.0, "quarantine", 150.0, "suspend", 200.0)),
        "threshold_order",
        "validateSnapshot rejects observe > correct");
    expectIllegalArgument(
        () -> ServerTuning.validateSnapshot(Map.of("unknown_key", 1.0)),
        "setting",
        "validateSnapshot rejects unknown key");

    Path snapDbFile = dir.resolve("threshold-snapshot.db");
    try (Database snapDb = new Database(snapDbFile.toString())) {
      snapDb.applySchema();
      org.jfzr.data.EquipmentMigration.apply(snapDb);
      var client = HttpClient.newHttpClient();

      // 2. Elevate all four FairPlay thresholds to 90/120/150/200 via /api/gm
      try (var plane =
          new AdminControlPlane(
              snapDb,
              sessions,
              0,
              Map.of("admin", "Adm1n-Strong#2026!LiveGM".toCharArray()),
              true)) {
        String base = "http://127.0.0.1:" + plane.port();
        var loginRes =
            post(
                client,
                base + "/api/login",
                null,
                null,
                form("user", "admin", "password", "Adm1n-Strong#2026!LiveGM"));
        ok(loginRes.statusCode() == 200, "threshold test admin login 200");
        String cookie = extractCookie(loginRes);
        String csrf = extractJsonString(loginRes.body(), "csrf");

        for (String[] pair :
            new String[][] {
              {"suspend", "200"},
              {"quarantine", "150"},
              {"correct", "120"},
              {"observe", "90"}
            }) {
          var res =
              post(
                  client,
                  base + "/api/gm",
                  cookie,
                  csrf,
                  form("action", "rates", "key", pair[0], "value", pair[1]));
          ok(res.statusCode() == 200, "elevated threshold update ok: " + pair[0]);
        }
        assertThresholds(snapDb, 90.0, 120.0, 150.0, 200.0, "before restart");
      }

      // 3. Restart control plane -> all 4 elevated thresholds restored -> /gm reload preserves them
      LiveGmOperator.grantGmRole(snapDb, "snap_gm", "SUPER_ADMIN", "bootstrap");
      Session gmSession = new Session(sessions.nextId(), null, Stage.GAME);
      gmSession.account("snap_gm");
      try (var restarted =
          new AdminControlPlane(
              snapDb,
              sessions,
              0,
              Map.of("admin", "Adm1n-Strong#2026!LiveGM".toCharArray()),
              true)) {
        assertThresholds(snapDb, 90.0, 120.0, 150.0, 200.0, "after restart");

        var reloadRes = LiveGmOperator.dispatchInGameGmCommand(gmSession, "/gm reload");
        ok(Boolean.TRUE.equals(reloadRes.get("ok")), "/gm reload ok with elevated thresholds");
        assertThresholds(snapDb, 90.0, 120.0, 150.0, 200.0, "after /gm reload");

        // 4. Concurrent updateRate calls + /gm reload stay serialized without lost updates
        String base = "http://127.0.0.1:" + restarted.port();
        var loginRes =
            post(
                client,
                base + "/api/login",
                null,
                null,
                form("user", "admin", "password", "Adm1n-Strong#2026!LiveGM"));
        String cookie = extractCookie(loginRes);
        String csrf = extractJsonString(loginRes.body(), "csrf");
        verifyConcurrentRatesAndReload(snapDb, client, base, cookie, csrf, gmSession);

        // 5. Inverted thresholds in DB -> /gm reload rejects atomically and preserves valid memory
        try (var conn = snapDb.open()) {
          AdminSupport.update(
              conn, "UPDATE p9_server_live_config SET value=120.0 WHERE key='observe'");
          AdminSupport.update(
              conn, "UPDATE p9_server_live_config SET value=90.0 WHERE key='correct'");
        }
        expectIllegalArgument(
            () -> {
              try {
                LiveGmOperator.dispatchInGameGmCommand(gmSession, "/gm reload");
              } catch (IllegalArgumentException ex) {
                throw ex;
              } catch (Exception ex) {
                throw new RuntimeException(ex);
              }
            },
            "threshold_order",
            "/gm reload rejects inverted thresholds");
        assertThresholds(snapDb, 90.0, 120.0, 150.0, 200.0, "preserved after rejected reload");
      }

      // 6. Restart against DB with inverted thresholds -> whole snapshot rejected, defaults kept
      try (var invertedRestart =
          new AdminControlPlane(
              snapDb,
              sessions,
              0,
              Map.of("admin", "Adm1n-Strong#2026!LiveGM".toCharArray()),
              true)) {
        assertThresholds(snapDb, 30.0, 60.0, 85.0, 100.0, "defaults kept on inverted restart");
      }
    }
  }

  private static void verifyConcurrentRatesAndReload(
      Database db,
      HttpClient client,
      String base,
      String cookie,
      String csrf,
      Session gmSession)
      throws Exception {
    Map<String, String> updates =
        Map.of(
            "experience", "2.5",
            "gold", "3.0",
            "drop", "4.0",
            "enhance", "1.5",
            "raid", "2.0");
    ExecutorService pool = Executors.newFixedThreadPool(6);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (var entry : updates.entrySet()) {
        futures.add(
            pool.submit(
                () -> {
                  try {
                    var res =
                        post(
                            client,
                            base + "/api/gm",
                            cookie,
                            csrf,
                            form("action", "rates", "key", entry.getKey(), "value", entry.getValue()));
                    ok(res.statusCode() == 200, "concurrent rate ok: " + entry.getKey());
                  } catch (Exception ex) {
                    throw new RuntimeException(ex);
                  }
                }));
      }
      futures.add(
          pool.submit(
              () -> {
                try {
                  var res = LiveGmOperator.dispatchInGameGmCommand(gmSession, "/gm reload");
                  ok(Boolean.TRUE.equals(res.get("ok")), "concurrent /gm reload ok");
                } catch (Exception ex) {
                  throw new RuntimeException(ex);
                }
              }));
      for (Future<?> future : futures) {
        future.get(15, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    for (var entry : updates.entrySet()) {
      double expected = Double.parseDouble(entry.getValue());
      ok(
          Math.abs(ServerTuning.factor(db, entry.getKey()) - expected) < 1e-6,
          "concurrent rate preserved: " + entry.getKey());
    }
    assertThresholds(db, 90.0, 120.0, 150.0, 200.0, "after concurrent updates and reload");
  }

  private static void assertThresholds(
      Database db, double obs, double cor, double qua, double sus, String stage) {
    ok(Math.abs(ServerTuning.factor(db, "observe") - obs) < 1e-6, "observe " + stage);
    ok(Math.abs(ServerTuning.factor(db, "correct") - cor) < 1e-6, "correct " + stage);
    ok(Math.abs(ServerTuning.factor(db, "quarantine") - qua) < 1e-6, "quarantine " + stage);
    ok(Math.abs(ServerTuning.factor(db, "suspend") - sus) < 1e-6, "suspend " + stage);
  }

  private static void expectIllegalArgument(Runnable action, String expectedCode, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException ex) {
      ok(expectedCode.equals(ex.getMessage()), label + " error=" + ex.getMessage());
      return;
    }
    throw new AssertionError("FAIL: expected IllegalArgumentException(" + expectedCode + "): " + label);
  }

  private static void verifySecurityDenialAndViewAudit(Database db, String base) throws Exception {
    var opClient = HttpClient.newHttpClient();
    var opLogin =
        post(
            opClient,
            base + "/api/login",
            null,
            null,
            form("user", "operator", "password", "Oper-Strong#2026!LiveGM"));
    ok(opLogin.statusCode() == 200, "operator login 200");
    String opCookie = extractCookie(opLogin);
    String opCsrf = extractJsonString(opLogin.body(), "csrf");

    long deniedRollbackBefore;
    try (var conn = db.open()) {
      deniedRollbackBefore =
          AdminSupport.scalar(
              conn,
              "SELECT COUNT(*) FROM p9_admin_audit_log "
                  + "WHERE action='access_denied' AND target='rollback:403'");
    }
    var opRollback =
        post(
            opClient,
            base + "/api/gm",
            opCookie,
            opCsrf,
            form("action", "rollback", "token", "SecretRbTok999"));
    ok(opRollback.statusCode() == 403, "operator rollback denied 403");
    try (var conn = db.open()) {
      long deniedRollbackAfter =
          AdminSupport.scalar(
              conn,
              "SELECT COUNT(*) FROM p9_admin_audit_log "
                  + "WHERE action='access_denied' AND target='rollback:403'");
      ok(
          deniedRollbackAfter == deniedRollbackBefore + 1,
          "403 rollback persisted in p9_admin_audit_log");
      ok(
          AdminSupport.scalar(
                  conn,
                  "SELECT COUNT(*) FROM p9_admin_audit_log "
                      + "WHERE action='access_denied' AND target='rates:403' AND actor='viewer'")
              >= 1,
          "viewer 403 rates persisted in p9_admin_audit_log");
    }

    var viewRes =
        get(
            opClient,
            base
                + "/api/view?view=characters&character_id=10&account_id=1&limit=25"
                + "&password=ViewPassLeak555&token=ViewTokLeak444",
            opCookie);
    ok(viewRes.statusCode() == 200, "characters view with query params 200");

    long auditViewBefore;
    try (var conn = db.open()) {
      auditViewBefore =
          AdminSupport.scalar(
              conn, "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action='view:audit'");
    }
    ok(get(opClient, base + "/api/view?view=audit", opCookie).statusCode() == 200, "audit view #1");
    ok(get(opClient, base + "/api/view?view=audit", opCookie).statusCode() == 200, "audit view #2");
    try (var conn = db.open()) {
      long auditViewAfter =
          AdminSupport.scalar(
              conn, "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action='view:audit'");
      ok(
          auditViewAfter == auditViewBefore + 1,
          "view=audit persisted once and deduplicated within short session window");
      ok(
          AdminSupport.scalar(
                  conn,
                  "SELECT COUNT(*) FROM p9_admin_audit_log "
                      + "WHERE action='view:characters' "
                      + "AND target='characters?character_id=10&account_id=1&limit=25'")
              >= 1,
          "view:characters persisted allowlisted query summary");
    }

    var badClient = HttpClient.newHttpClient();
    var fail401 =
        post(
            badClient,
            base + "/api/login",
            null,
            null,
            form("user", "viewer", "password", "BadLoginSecret777"));
    ok(fail401.statusCode() == 401, "bad login returns 401");
    var fail429 =
        post(
            badClient,
            base + "/api/login",
            null,
            null,
            form("user", "viewer", "password", "BadLoginSecret777"));
    ok(fail429.statusCode() == 429, "rapid retry login returns 429");

    try (var conn = db.open()) {
      ok(
          AdminSupport.scalar(
                  conn,
                  "SELECT COUNT(*) FROM p9_admin_audit_log "
                      + "WHERE action='auth_denied' AND target='login:401' AND actor='viewer'")
              >= 1,
          "401 login failure persisted");
      ok(
          AdminSupport.scalar(
                  conn,
                  "SELECT COUNT(*) FROM p9_admin_audit_log "
                      + "WHERE action='auth_denied' AND target='login:429' AND actor='viewer'")
              >= 1,
          "429 login throttle persisted");
      for (String secret :
          List.of(
              "BadLoginSecret777",
              "SecretRbTok999",
              "ViewPassLeak555",
              "ViewTokLeak444",
              "Oper-Strong#2026!LiveGM",
              "Adm1n-Strong#2026!LiveGM",
              "P9=")) {
        long leaked =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM p9_admin_audit_log "
                    + "WHERE instr(actor,?)>0 OR instr(target,?)>0 "
                    + "OR instr(before_json,?)>0 OR instr(after_json,?)>0",
                secret,
                secret,
                secret,
                secret);
        ok(leaked == 0, "no sensitive plaintext leaked into audit log: " + secret);
      }
      ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after security denial checks");
    }
  }

  private static void verifyAuditBeforeSideEffectsOnClosedEngine(
      Database db, SessionManager sessions) throws Exception {
    var deliveredCount = new java.util.concurrent.atomic.AtomicInteger();
    var victimChannel = new EmbeddedChannel();
    var victimSession = new Session(sessions.nextId(), victimChannel, Stage.GAME);
    victimSession.account("victim_closed_engine");
    victimSession.characterId(10);
    sessions.add(victimSession);
    try {
      var engine = new SqliteWriteBatchEngine(db, 8, 3);
      var gm = new LiveGmOperator(db, sessions, engine);
      try {
        gm.setNoticeBroadcaster((sess, pkt) -> deliveredCount.incrementAndGet());
        Class<?> roleClass = Class.forName("org.jfzr.admin.AdminAuth$Role");
        Class<?> loginClass = Class.forName("org.jfzr.admin.AdminAuth$Login");
        var valueOf = roleClass.getDeclaredMethod("valueOf", String.class);
        valueOf.setAccessible(true);
        Object superAdmin = valueOf.invoke(null, "SUPER_ADMIN");
        var loginCtor =
            loginClass.getDeclaredConstructor(
                String.class, roleClass, String.class, long.class, String.class);
        loginCtor.setAccessible(true);
        Object adminLogin =
            loginCtor.newInstance("admin", superAdmin, "", AdminSupport.now() + 60, "127.0.0.1");
        var execMethod =
            LiveGmOperator.class.getDeclaredMethod("execute", loginClass, Map.class);
        execMethod.setAccessible(true);

        // Close engine before broadcast and kick: both must fail BEFORE side effects
        engine.close();

        boolean broadcastFailed = false;
        try {
          execMethod.invoke(
              gm, adminLogin, Map.of("action", "broadcast", "message", "must not broadcast"));
        } catch (java.lang.reflect.InvocationTargetException ite) {
          broadcastFailed = ite.getCause() instanceof RejectedExecutionException;
        }
        ok(broadcastFailed, "broadcast fails with RejectedExecutionException when engine closed");
        ok(
            deliveredCount.get() == 0,
            "closed engine triggers zero broadcast side effects got=" + deliveredCount.get());

        boolean kickFailed = false;
        try {
          execMethod.invoke(
              gm,
              adminLogin,
              Map.of("action", "kick", "target_type", "ACCOUNT", "target_value", "victim_closed_engine"));
        } catch (java.lang.reflect.InvocationTargetException ite) {
          kickFailed = ite.getCause() instanceof RejectedExecutionException;
        }
        ok(kickFailed, "kick fails with RejectedExecutionException when engine closed");
        ok(!victimSession.isRevoked(), "closed engine triggers zero kick side effects");
      } finally {
        gm.close();
        engine.close();
      }
    } finally {
      sessions.remove(victimSession);
      victimChannel.finishAndReleaseAll();
    }
  }

  private static Map<String, char[]> mailTestSecrets() {
    return Map.of(
        "admin", "Adm1n-Strong#2026!LiveGM".toCharArray(),
        "operator", "Oper-Strong#2026!LiveGM".toCharArray());
  }

  private static void verifyMailQuotaRollbackIdempotencyAndRecallBounds(Path dir) throws Exception {
    // 1. 批提交回滚不扣减配额 + 空白 batch_id 回落单封撤回
    Path rollbackDbFile = dir.resolve("gm-mail-rollback-quota.db");
    try (Database isoDb = new Database(rollbackDbFile.toString())) {
      isoDb.applySchema();
      org.jfzr.data.EquipmentMigration.apply(isoDb);
      seedFixture(isoDb);
      try (var plane =
          new AdminControlPlane(isoDb, new SessionManager(), 0, mailTestSecrets(), true)) {
        String base = "http://127.0.0.1:" + plane.port();
        var opClient = HttpClient.newHttpClient();
        var loginRes =
            post(
                opClient,
                base + "/api/login",
                null,
                null,
                form("user", "operator", "password", "Oper-Strong#2026!LiveGM"));
        ok(loginRes.statusCode() == 200, "isolated operator login 200");
        String opCookie = extractCookie(loginRes);
        String opCsrf = extractJsonString(loginRes.body(), "csrf");

        try (var conn = isoDb.open()) {
          AdminSupport.update(conn, "CREATE TABLE test_deferred_parent(id INTEGER PRIMARY KEY)");
          AdminSupport.update(
              conn,
              "CREATE TABLE test_deferred_child("
                  + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                  + "parent_id INTEGER NOT NULL REFERENCES test_deferred_parent(id) "
                  + "DEFERRABLE INITIALLY DEFERRED)");
          AdminSupport.update(
              conn,
              "CREATE TRIGGER test_fail_send_mail_commit "
                  + "AFTER INSERT ON p9_admin_audit_log "
                  + "WHEN NEW.action = 'send_mail' "
                  + "BEGIN INSERT INTO test_deferred_child(parent_id) VALUES(999999); END");
        }

        for (int i = 0; i < 10; i++) {
          var failRes =
              post(
                  opClient,
                  base + "/api/gm",
                  opCookie,
                  opCsrf,
                  form(
                      "action", "send_mail",
                      "owner", "10",
                      "title", "回滚测试" + i,
                      "gold", "100"));
          ok(
              failRes.statusCode() == 500,
              "forced commit rollback returns 500 attempt=" + i + " got=" + failRes.statusCode());
        }
        ok(
            countRowsIfTableExists(isoDb, "track2_mail") == 0,
            "10 batch commit rollbacks write 0 rows to track2_mail");

        try (var conn = isoDb.open()) {
          AdminSupport.update(conn, "DROP TRIGGER test_fail_send_mail_commit");
        }

        var okAfterRollback =
            post(
                opClient,
                base + "/api/gm",
                opCookie,
                opCsrf,
                form(
                    "action", "send_mail",
                    "owner", "10",
                    "title", "回滚后正常发信",
                    "gold", "100"));
        ok(
            okAfterRollback.statusCode() == 200
                && okAfterRollback.body().contains("\"sentCount\":1"),
            "send_mail succeeds after 10 rollbacks without quota leak got="
                + okAfterRollback.statusCode()
                + " body="
                + okAfterRollback.body());
        ok(
            countRowsIfTableExists(isoDb, "track2_mail") == 1,
            "track2_mail has 1 row after recovery send");

        long mailId;
        try (var conn = isoDb.open()) {
          mailId = AdminSupport.scalar(conn, "SELECT MAX(id) FROM track2_mail");
        }
        var blankBatchRecall =
            post(
                opClient,
                base + "/api/gm",
                opCookie,
                opCsrf,
                form(
                    "action", "recall_mail",
                    "batch_id", "    ",
                    "mail_id", Long.toString(mailId)));
        ok(
            blankBatchRecall.statusCode() == 200
                && blankBatchRecall.body().contains("\"mailId\":" + mailId),
            "blank batch_id falls back to single mail_id recall got="
                + blankBatchRecall.statusCode()
                + " body="
                + blankBatchRecall.body());
        try (var conn = isoDb.open()) {
          ok(
              AdminSupport.scalar(conn, "SELECT deleted FROM track2_mail WHERE id=?", mailId) == 1,
              "blank batch_id single recall marks track2_mail.deleted=1");
          ok(LiveGmOperator.verifyAuditChain(conn), "rollback db audit chain valid");
        }
      }
    }

    // 2. 持久化幂等重放（含重启新 LiveGmOperator 实例）与冲突拒绝
    Path idemDbFile = dir.resolve("gm-mail-idempotency.db");
    try (Database idemDb = new Database(idemDbFile.toString())) {
      idemDb.applySchema();
      org.jfzr.data.EquipmentMigration.apply(idemDb);
      seedFixture(idemDb);
      String batchId1;
      long auditId1;
      String mailIds1;
      long mailCountAfterFirst;
      long auditCountAfterFirst;
      try (var plane =
          new AdminControlPlane(idemDb, new SessionManager(), 0, mailTestSecrets(), true)) {
        String base = "http://127.0.0.1:" + plane.port();
        var opClient = HttpClient.newHttpClient();
        var loginRes =
            post(
                opClient,
                base + "/api/login",
                null,
                null,
                form("user", "operator", "password", "Oper-Strong#2026!LiveGM"));
        ok(loginRes.statusCode() == 200, "idempotency operator login 200");
        String opCookie = extractCookie(loginRes);
        String opCsrf = extractJsonString(loginRes.body(), "csrf");

        String idemForm =
            form(
                "action", "send_mail",
                "owner", "0",
                "title", "幂等发奖",
                "message", "重复提交防重",
                "gold", "500",
                "item", "Event_Bind_EnhanceStone",
                "qty", "2",
                "idempotency_key", "req_mail_idem_001");
        var firstRes = post(opClient, base + "/api/gm", opCookie, opCsrf, idemForm);
        ok(
            firstRes.statusCode() == 200 && firstRes.body().contains("\"sentCount\":2"),
            "first idempotent send_mail succeeds got=" + firstRes.statusCode());
        batchId1 = extractJsonString(firstRes.body(), "batchId");
        auditId1 = extractJsonLong(firstRes.body(), "auditId");
        mailIds1 = extractJsonArray(firstRes.body(), "mailIds");
        mailCountAfterFirst = countRowsIfTableExists(idemDb, "track2_mail");
        auditCountAfterFirst = countRowsIfTableExists(idemDb, "p9_admin_audit_log");
        ok(mailCountAfterFirst == 2, "first broadcast wrote 2 mail rows");

        var secondRes = post(opClient, base + "/api/gm", opCookie, opCsrf, idemForm);
        ok(secondRes.statusCode() == 200, "second idempotent send_mail returns 200");
        ok(
            batchId1.equals(extractJsonString(secondRes.body(), "batchId"))
                && auditId1 == extractJsonLong(secondRes.body(), "auditId")
                && mailIds1.equals(extractJsonArray(secondRes.body(), "mailIds")),
            "second idempotent send_mail returns identical batchId/auditId/mailIds");
        ok(
            countRowsIfTableExists(idemDb, "track2_mail") == mailCountAfterFirst
                && countRowsIfTableExists(idemDb, "p9_admin_audit_log") == auditCountAfterFirst,
            "second idempotent send_mail writes zero extra mail or audit rows");

        // 连续重放 10 次不应消耗配额，之后新请求仍可成功
        for (int i = 0; i < 10; i++) {
          var replayRes = post(opClient, base + "/api/gm", opCookie, opCsrf, idemForm);
          ok(
              replayRes.statusCode() == 200
                  && batchId1.equals(extractJsonString(replayRes.body(), "batchId")),
              "replay #" + i + " succeeds without consuming quota");
        }
        var conflictHttp =
            post(
                opClient,
                base + "/api/gm",
                opCookie,
                opCsrf,
                form(
                    "action", "send_mail",
                    "owner", "0",
                    "title", "幂等发奖",
                    "message", "重复提交防重",
                    "gold", "999",
                    "item", "Event_Bind_EnhanceStone",
                    "qty", "2",
                    "idempotency_key", "req_mail_idem_001"));
        ok(
            conflictHttp.statusCode() == 400 && conflictHttp.body().contains("invalid_request"),
            "conflicting payload for same idempotency_key rejected 400 got="
                + conflictHttp.statusCode());
        ok(
            countRowsIfTableExists(idemDb, "track2_mail") == mailCountAfterFirst
                && countRowsIfTableExists(idemDb, "p9_admin_audit_log") == auditCountAfterFirst,
            "conflicting idempotency_key writes zero rows");

        var badKeyChars =
            post(
                opClient,
                base + "/api/gm",
                opCookie,
                opCsrf,
                form("action", "send_mail", "owner", "10", "gold", "100", "idempotency_key", "bad key!"));
        ok(badKeyChars.statusCode() == 400, "illegal chars idempotency_key rejected 400");

        try (var conn = idemDb.open()) {
          AdminSupport.update(
              conn,
              "INSERT INTO p9_gm_mail_idempotency("
                  + "idempotency_key, actor, payload_hash, batch_id, batch_milestone, "
                  + "audit_id, sent_count, created_at) VALUES(?,?,?,?,?,?,?,?)",
              "expired_idem_key_001",
              "operator",
              "deadbeef",
              "mail_batch_999999",
              -999999L,
              1L,
              1,
              AdminSupport.now() - 2_592_001L);
        }

        var freshAfterReplays =
            post(
                opClient,
                base + "/api/gm",
                opCookie,
                opCsrf,
                form(
                    "action", "send_mail",
                    "owner", "10",
                    "title", "重放后新请求",
                    "gold", "100",
                    "idempotency_key", "req_mail_idem_002"));
        ok(
            freshAfterReplays.statusCode() == 200
                && freshAfterReplays.body().contains("\"sentCount\":1"),
            "new request succeeds after 11 replays proving quota charged only once");
        try (var conn = idemDb.open()) {
          ok(
              AdminSupport.scalar(
                      conn,
                      "SELECT COUNT(*) FROM p9_gm_mail_idempotency WHERE idempotency_key=?",
                      "expired_idem_key_001")
                  == 0,
              "expired idempotency row older than 30 days pruned on new send_mail");
        }
      }

      // 模拟重启：新建 LiveGmOperator 实例重放 req_mail_idem_001 与冲突检验
      long mailBeforeRestartReplay = countRowsIfTableExists(idemDb, "track2_mail");
      long auditBeforeRestartReplay = countRowsIfTableExists(idemDb, "p9_admin_audit_log");
      var restartEngine = new SqliteWriteBatchEngine(idemDb, 8, 3);
      var restartGm = new LiveGmOperator(idemDb, new SessionManager(), restartEngine);
      try {
        Class<?> roleClass = Class.forName("org.jfzr.admin.AdminAuth$Role");
        Class<?> loginClass = Class.forName("org.jfzr.admin.AdminAuth$Login");
        var valueOf = roleClass.getDeclaredMethod("valueOf", String.class);
        valueOf.setAccessible(true);
        Object gmOperatorRole = valueOf.invoke(null, "GM_OPERATOR");
        var loginCtor =
            loginClass.getDeclaredConstructor(
                String.class, roleClass, String.class, long.class, String.class);
        loginCtor.setAccessible(true);
        Object opLogin =
            loginCtor.newInstance(
                "operator", gmOperatorRole, "", AdminSupport.now() + 60, "127.0.0.1");
        var execMethod =
            LiveGmOperator.class.getDeclaredMethod("execute", loginClass, Map.class);
        execMethod.setAccessible(true);

        @SuppressWarnings("unchecked")
        Map<String, Object> thirdRes =
            (Map<String, Object>)
                execMethod.invoke(
                    restartGm,
                    opLogin,
                    Map.of(
                        "action", "send_mail",
                        "owner", "0",
                        "title", "幂等发奖",
                        "message", "重复提交防重",
                        "gold", "500",
                        "item", "Event_Bind_EnhanceStone",
                        "qty", "2",
                        "idempotency_key", "req_mail_idem_001"));
        ok(
            batchId1.equals(thirdRes.get("batchId"))
                && auditId1 == ((Number) thirdRes.get("auditId")).longValue()
                && mailIds1.equals(AdminSupport.json(thirdRes.get("mailIds")))
                && ((Number) thirdRes.get("sentCount")).intValue() == 2,
            "restarted LiveGmOperator replay returns identical batchId/auditId/mailIds");
        ok(
            countRowsIfTableExists(idemDb, "track2_mail") == mailBeforeRestartReplay
                && countRowsIfTableExists(idemDb, "p9_admin_audit_log") == auditBeforeRestartReplay,
            "restarted replay writes zero extra mail or audit rows");

        String conflictMsg = null;
        try {
          execMethod.invoke(
              restartGm,
              opLogin,
              Map.of(
                  "action", "send_mail",
                  "owner", "0",
                  "title", "幂等发奖",
                  "message", "重复提交防重",
                  "gold", "999",
                  "item", "Event_Bind_EnhanceStone",
                  "qty", "2",
                  "idempotency_key", "req_mail_idem_001"));
        } catch (java.lang.reflect.InvocationTargetException ite) {
          if (ite.getCause() instanceof IllegalArgumentException iae) {
            conflictMsg = iae.getMessage();
          }
        }
        ok(
            "idempotency_key_conflict".equals(conflictMsg),
            "restarted conflict throws idempotency_key_conflict got=" + conflictMsg);
        ok(
            countRowsIfTableExists(idemDb, "track2_mail") == mailBeforeRestartReplay
                && countRowsIfTableExists(idemDb, "p9_admin_audit_log") == auditBeforeRestartReplay,
            "restarted conflict writes zero rows");
      } finally {
        restartGm.close();
        restartEngine.close();
      }
      try (var conn = idemDb.open()) {
        ok(LiveGmOperator.verifyAuditChain(conn), "idempotency db audit chain valid");
      }
    }

    // 3. 空库（未建 track2_mail 表）批次撤回返回 HTTP 400 而非 HTTP 500
    Path emptyDbFile = dir.resolve("gm-mail-empty-recall.db");
    try (Database emptyDb = new Database(emptyDbFile.toString())) {
      emptyDb.applySchema();
      try (var plane =
          new AdminControlPlane(emptyDb, new SessionManager(), 0, mailTestSecrets(), true)) {
        String base = "http://127.0.0.1:" + plane.port();
        var adminClient = HttpClient.newHttpClient();
        var loginRes =
            post(
                adminClient,
                base + "/api/login",
                null,
                null,
                form("user", "admin", "password", "Adm1n-Strong#2026!LiveGM"));
        ok(loginRes.statusCode() == 200, "empty db admin login 200");
        String aCookie = extractCookie(loginRes);
        String aCsrf = extractJsonString(loginRes.body(), "csrf");

        var emptyBatchRecall =
            post(
                adminClient,
                base + "/api/gm",
                aCookie,
                aCsrf,
                form("action", "recall_mail", "batch_id", "mail_batch_1"));
        ok(
            emptyBatchRecall.statusCode() == 400
                && emptyBatchRecall.body().contains("invalid_request"),
            "empty db batch recall returns 400 instead of 500 got="
                + emptyBatchRecall.statusCode()
                + " body="
                + emptyBatchRecall.body());
      }
      try (var conn = emptyDb.open()) {
        ok(LiveGmOperator.verifyAuditChain(conn), "empty db audit chain valid");
      }
    }
  }

  private static void verifyLoginAuditFailureRollsBackSessionAndOmitsCookie(
      Path dir, SessionManager sessions) throws Exception {
    Path failDbFile = dir.resolve("login-audit-fail.db");
    var secrets = Map.of("admin", "Adm1n-Strong#2026!LiveGM".toCharArray());
    try (Database failDb = new Database(failDbFile.toString())) {
      failDb.applySchema();
      try (var plane = new AdminControlPlane(failDb, sessions, 0, secrets, true)) {
        var authField = AdminControlPlane.class.getDeclaredField("auth");
        authField.setAccessible(true);
        Object authObj = authField.get(plane);
        var activeField = authObj.getClass().getDeclaredField("active");
        activeField.setAccessible(true);
        var issuedOrderField = authObj.getClass().getDeclaredField("issuedOrder");
        issuedOrderField.setAccessible(true);
        Map<?, ?> activeSessions = (Map<?, ?>) activeField.get(authObj);
        Map<?, ?> issuedOrder = (Map<?, ?>) issuedOrderField.get(authObj);

        try (var conn = failDb.open()) {
          AdminSupport.update(
              conn,
              "CREATE TRIGGER p9_fail_login_audit BEFORE INSERT ON p9_admin_audit_log "
                  + "BEGIN SELECT RAISE(ABORT, 'simulated_login_audit_failure'); END");
        }

        String base = "http://127.0.0.1:" + plane.port();
        var client = HttpClient.newHttpClient();
        var failedLogin =
            post(
                client,
                base + "/api/login",
                null,
                null,
                form("user", "admin", "password", "Adm1n-Strong#2026!LiveGM"));
        ok(
            failedLogin.statusCode() == 500,
            "login audit failure returns 500 got=" + failedLogin.statusCode());
        ok(
            failedLogin.body().contains("\"error\":\"unavailable\""),
            "login audit failure body reports unavailable");
        ok(
            failedLogin.headers().allValues("Set-Cookie").isEmpty(),
            "login audit failure omits Set-Cookie header");
        ok(
            activeSessions.isEmpty(),
            "login audit failure rolls back active session size=" + activeSessions.size());
        ok(
            issuedOrder.isEmpty(),
            "login audit failure rolls back issuedOrder size=" + issuedOrder.size());
        ok(
            get(client, base + "/api/session", null).statusCode() == 401,
            "unauthenticated /api/session returns 401 after failed login");

        try (var conn = failDb.open()) {
          AdminSupport.update(conn, "DROP TRIGGER p9_fail_login_audit");
        }

        var recoveredLogin =
            post(
                client,
                base + "/api/login",
                null,
                null,
                form("user", "admin", "password", "Adm1n-Strong#2026!LiveGM"));
        ok(
            recoveredLogin.statusCode() == 200,
            "login succeeds after audit DB recovery got=" + recoveredLogin.statusCode());
        String cookie = extractCookie(recoveredLogin);
        ok(cookie != null && cookie.startsWith("P9="), "recovered login issues P9 cookie");
        ok(activeSessions.size() == 1, "recovered login retains 1 active session");
        ok(
            get(client, base + "/api/session", cookie).statusCode() == 200,
            "recovered session accesses /api/session 200");
        try (var conn = failDb.open()) {
          ok(
              AdminSupport.scalar(
                      conn,
                      "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action='login' AND actor='admin'")
                  == 1,
              "recovered login recorded exactly 1 login audit row");
          ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after recovery");
        }
      }
    }
  }

  private static void verifyConcurrentMuteAndReloadConsistency(Path dir, SessionManager sessions)
      throws Exception {
    Path dbFile = dir.resolve("mute-concurrency-reload.db");
    var secrets = Map.of("admin", "Adm1n-Strong#2026!LiveGM".toCharArray());
    try (Database muteDb = new Database(dbFile.toString())) {
      muteDb.applySchema();
      org.jfzr.data.EquipmentMigration.apply(muteDb);
      seedFixture(muteDb);
      LiveGmOperator.grantGmRole(muteDb, "mute_gm", "SUPER_ADMIN", "bootstrap");
      Session gmSession = new Session(sessions.nextId(), null, Stage.GAME);
      gmSession.account("mute_gm");
      var client = HttpClient.newHttpClient();
      try (var plane = new AdminControlPlane(muteDb, sessions, 0, secrets, true)) {
        String base = "http://127.0.0.1:" + plane.port();
        var loginRes =
            post(
                client,
                base + "/api/login",
                null,
                null,
                form("user", "admin", "password", "Adm1n-Strong#2026!LiveGM"));
        ok(loginRes.statusCode() == 200, "mute concurrency admin login 200");
        String cookie = extractCookie(loginRes);
        String csrf = extractJsonString(loginRes.body(), "csrf");

        int threads = 8;
        int rounds = 10;
        var startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
          List<Future<?>> futures = new ArrayList<>();
          for (int t = 0; t < threads; t++) {
            final int worker = t;
            futures.add(
                pool.submit(
                    () -> {
                      try {
                        startGate.await(5, TimeUnit.SECONDS);
                        for (int r = 0; r < rounds; r++) {
                          String secs = ((worker + r) % 2 == 0) ? "120" : "0";
                          var res =
                              post(
                                  client,
                                  base + "/api/gm",
                                  cookie,
                                  csrf,
                                  form("action", "mute", "id", "10", "seconds", secs));
                          ok(res.statusCode() == 200, "concurrent mute/unmute 200");
                        }
                      } catch (Exception ex) {
                        throw new RuntimeException(ex);
                      }
                    }));
          }
          startGate.countDown();
          for (Future<?> f : futures) {
            f.get(30, TimeUnit.SECONDS);
          }
        } finally {
          pool.shutdownNow();
        }

        try (var conn = muteDb.open()) {
          var rows =
              AdminSupport.rows(
                  conn, "SELECT mute_until FROM p9_character_mutes WHERE character_id=10");
          boolean dbMuted =
              !rows.isEmpty()
                  && ((Number) rows.getFirst().get("mute_until")).longValue() > AdminSupport.now();
          ok(
              ServerTuning.silenced(muteDb, 10L) == dbMuted,
              "concurrent mute/unmute memory matches DB (dbMuted=" + dbMuted + ")");
          ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after concurrent mutes");
        }

        // Verify gm_reload syncs manually inserted and manually deleted mutes
        ok(!ServerTuning.silenced(muteDb, 20L), "char 20 initially not silenced");
        long nowTs = AdminSupport.now();
        try (var conn = muteDb.open()) {
          AdminSupport.update(
              conn,
              "INSERT OR REPLACE INTO p9_character_mutes(character_id,mute_until,updated_at,updated_by) "
                  + "VALUES(20,?,?,?)",
              nowTs + 600L,
              nowTs,
              "manual_ops");
        }
        var reloadAdd = LiveGmOperator.dispatchInGameGmCommand(gmSession, "/gm reload");
        ok(Boolean.TRUE.equals(reloadAdd.get("ok")), "/gm reload ok after manual mute insert");
        ok(ServerTuning.silenced(muteDb, 20L), "gm_reload loaded manually inserted mute");

        try (var conn = muteDb.open()) {
          AdminSupport.update(conn, "DELETE FROM p9_character_mutes WHERE character_id=20");
        }
        var reloadDel = LiveGmOperator.dispatchInGameGmCommand(gmSession, "/gm reload");
        ok(Boolean.TRUE.equals(reloadDel.get("ok")), "/gm reload ok after manual mute delete");
        ok(!ServerTuning.silenced(muteDb, 20L), "gm_reload cleared manually deleted mute");
      }
    }
  }

  private static void verifyMailQuotaRestartAndRollbackConsistency(
      Path dir, SessionManager sessions) throws Exception {
    var client = HttpClient.newHttpClient();

    // 1. Quota persists across AdminControlPlane restart
    Path restartDbFile = dir.resolve("mail-quota-restart.db");
    try (Database quotaDb = new Database(restartDbFile.toString())) {
      quotaDb.applySchema();
      org.jfzr.data.EquipmentMigration.apply(quotaDb);
      seedFixture(quotaDb);

      try (var plane1 =
          new AdminControlPlane(
              quotaDb,
              sessions,
              0,
              Map.of("operator", "Oper-Strong#2026!LiveGM".toCharArray()),
              true)) {
        String base = "http://127.0.0.1:" + plane1.port();
        var loginRes =
            post(
                client,
                base + "/api/login",
                null,
                null,
                form("user", "operator", "password", "Oper-Strong#2026!LiveGM"));
        ok(loginRes.statusCode() == 200, "quota restart operator login #1 200");
        String cookie = extractCookie(loginRes);
        String csrf = extractJsonString(loginRes.body(), "csrf");
        for (int i = 1; i <= 10; i++) {
          var res =
              post(
                  client,
                  base + "/api/gm",
                  cookie,
                  csrf,
                  form("action", "send_mail", "owner", "10", "title", "重启配额" + i, "gold", "10"));
          ok(res.statusCode() == 200, "pre-restart operator send_mail ok at i=" + i);
        }
      }

      try (var plane2 =
          new AdminControlPlane(
              quotaDb,
              sessions,
              0,
              Map.of("operator", "Oper-Strong#2026!LiveGM".toCharArray()),
              true)) {
        String base = "http://127.0.0.1:" + plane2.port();
        var loginRes =
            post(
                client,
                base + "/api/login",
                null,
                null,
                form("user", "operator", "password", "Oper-Strong#2026!LiveGM"));
        ok(loginRes.statusCode() == 200, "quota restart operator login #2 200");
        String cookie = extractCookie(loginRes);
        String csrf = extractJsonString(loginRes.body(), "csrf");
        var deniedRes =
            post(
                client,
                base + "/api/gm",
                cookie,
                csrf,
                form("action", "send_mail", "owner", "10", "title", "重启超额", "gold", "10"));
        ok(deniedRes.statusCode() == 400, "post-restart 11th send_mail rejected 400 by quota");
        try (var conn = quotaDb.open()) {
          var deniedRows =
              AdminSupport.rows(
                  conn,
                  "SELECT actor,after_json FROM p9_admin_audit_log "
                      + "WHERE action='send_mail_denied' ORDER BY id DESC LIMIT 1");
          ok(
              !deniedRows.isEmpty()
                  && "operator".equals(deniedRows.getFirst().get("actor"))
                  && String.valueOf(deniedRows.getFirst().get("after_json"))
                      .contains("mail_quota_exceeded"),
              "post-restart quota denial wrote send_mail_denied audit");
          ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after restart quota denial");
        }
      }
    }

    // 2. Rolled-back send_mail transactions must not deduct operator quota
    Path rollbackDbFile = dir.resolve("mail-quota-rollback.db");
    try (Database rbDb = new Database(rollbackDbFile.toString())) {
      rbDb.applySchema();
      org.jfzr.data.EquipmentMigration.apply(rbDb);
      seedFixture(rbDb);

      try (var plane =
          new AdminControlPlane(
              rbDb,
              sessions,
              0,
              Map.of("operator", "Oper-Strong#2026!LiveGM".toCharArray()),
              true)) {
        String base = "http://127.0.0.1:" + plane.port();
        var loginRes =
            post(
                client,
                base + "/api/login",
                null,
                null,
                form("user", "operator", "password", "Oper-Strong#2026!LiveGM"));
        ok(loginRes.statusCode() == 200, "quota rollback operator login 200");
        String cookie = extractCookie(loginRes);
        String csrf = extractJsonString(loginRes.body(), "csrf");

        try (var conn = rbDb.open()) {
          AdminSupport.update(
              conn,
              "CREATE TRIGGER test_fail_send_mail_audit "
                  + "BEFORE INSERT ON p9_admin_audit_log "
                  + "WHEN NEW.action = 'send_mail' "
                  + "BEGIN SELECT RAISE(ABORT, 'injected_mail_commit_failure'); END");
        }
        try {
          for (int i = 1; i <= 3; i++) {
            var failRes =
                post(
                    client,
                    base + "/api/gm",
                    cookie,
                    csrf,
                    form("action", "send_mail", "owner", "10", "title", "回滚测试" + i, "gold", "10"));
            ok(failRes.statusCode() >= 500, "triggered rollback send_mail fails at i=" + i);
          }
          ok(
              countRowsIfTableExists(rbDb, "p9_gm_mail_dispatches") == 0,
              "rolled-back send_mail leaves zero dispatch rows");
        } finally {
          try (var conn = rbDb.open()) {
            AdminSupport.update(conn, "DROP TRIGGER IF EXISTS test_fail_send_mail_audit");
          }
        }

        for (int i = 1; i <= 10; i++) {
          var okRes =
              post(
                  client,
                  base + "/api/gm",
                  cookie,
                  csrf,
                  form("action", "send_mail", "owner", "10", "title", "正常配额" + i, "gold", "10"));
          ok(okRes.statusCode() == 200, "full quota still available after rollbacks at i=" + i);
        }
        var eleventhRes =
            post(
                client,
                base + "/api/gm",
                cookie,
                csrf,
                form("action", "send_mail", "owner", "10", "title", "满额超限", "gold", "10"));
        ok(eleventhRes.statusCode() == 400, "11th send_mail rejected 400 after full 10 succeeded");
      }
    }
  }

  private static void verifyNativeIpv6Rfc5952AndLegacyExpanded(Path dir) throws Exception {
    Path dbPath = dir.resolve("ipv6-rfc5952.db");
    try (Database isolatedDb = new Database(dbPath.toString())) {
      long ipv6BanId;
      long hexMappedBanId;
      long singleZeroBanId;
      long tieZeroBanId;
      try (var conn = isolatedDb.open()) {
        ipv6BanId = FairPlayBanStore.ban(conn, "IP", "2001:db8::1", 3600, "ipv6_inv8", "gm");
        ok(ipv6BanId > 0, "native IPv6 ban persisted");

        hexMappedBanId =
            FairPlayBanStore.ban(conn, "IP", "::ffff:c0a8:0135", 3600, "hex_mapped", "gm");
        var storedHexMapped =
            AdminSupport.rows(
                conn, "SELECT target_value FROM p9_fairplay_bans WHERE id=?", hexMappedBanId);
        ok(
            !storedHexMapped.isEmpty()
                && "192.168.1.53".equals(storedHexMapped.getFirst().get("target_value")),
            "hex IPv4-mapped IPv6 normalized to IPv4 dotted decimal");

        singleZeroBanId =
            FairPlayBanStore.ban(conn, "IP", "2001:0DB8:0000:1:1:1:1:1", 3600, "rfc5952_single", "gm");
        var storedSingle =
            AdminSupport.rows(
                conn, "SELECT target_value FROM p9_fairplay_bans WHERE id=?", singleZeroBanId);
        ok(
            !storedSingle.isEmpty()
                && "2001:db8:0:1:1:1:1:1".equals(storedSingle.getFirst().get("target_value")),
            "RFC 5952 does not compress a single zero group");

        tieZeroBanId =
            FairPlayBanStore.ban(conn, "IP", "2001:db8:0:0:1:0:0:1", 3600, "rfc5952_tie", "gm");
        var storedTie =
            AdminSupport.rows(
                conn, "SELECT target_value FROM p9_fairplay_bans WHERE id=?", tieZeroBanId);
        ok(
            !storedTie.isEmpty()
                && "2001:db8::1:0:0:1".equals(storedTie.getFirst().get("target_value")),
            "RFC 5952 compresses leftmost zero run on tie");

        // Direct-insert legacy expanded IPv6 row (2001:db8:0:0:0:0:0:2)
        AdminSupport.update(
            conn,
            "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active)"
                + " VALUES(?,0,'IP','2001:db8:0:0:0:0:0:2','legacy_expanded_ipv6','gm',1)",
            AdminSupport.now());
      }

      Map<String, Object> hitExpanded =
          FairPlayBanStore.activeBan(isolatedDb, "", 0L, "2001:db8:0:0:0:0:0:1");
      Map<String, Object> hitPadded =
          FairPlayBanStore.activeBan(isolatedDb, "", 0L, "2001:0DB8::0001");
      Map<String, Object> hitBracketZone =
          FairPlayBanStore.activeBan(isolatedDb, "", 0L, "[2001:db8::1%eth0]");
      ok(
          hitExpanded != null
              && hitPadded != null
              && hitBracketZone != null
              && ((Number) hitExpanded.get("id")).longValue() == ipv6BanId
              && ((Number) hitPadded.get("id")).longValue() == ipv6BanId
              && ((Number) hitBracketZone.get("id")).longValue() == ipv6BanId,
          "INV-8: expanded, padded, and bracket+zone IPv6 queries all hit same canonical banId");

      Map<String, Object> hitLegacyExpanded =
          FairPlayBanStore.activeBan(isolatedDb, "", 0L, "2001:db8::2");
      ok(
          hitLegacyExpanded != null
              && "legacy_expanded_ipv6".equals(hitLegacyExpanded.get("reason")),
          "INV-8: compressed IPv6 query hits legacy expanded DB row");

      // Malformed IPv6 strings degrade cleanly without throwing
      ok(
          FairPlayBanStore.activeBan(isolatedDb, "", 0L, "2001:db8:::1") == null
              && FairPlayBanStore.activeBan(isolatedDb, "", 0L, "2001:db8::1::2") == null,
          "malformed IPv6 literals degrade safely without exception");

      // Online session kickMatching with Java Inet6Address.getHostAddress() expanded form
      SessionManager sm = new SessionManager();
      byte[] ipv6Bytes =
          new byte[] {0x20, 0x01, 0x0d, (byte) 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1};
      InetAddress ipv6Addr = InetAddress.getByAddress(ipv6Bytes);
      ok(
          "2001:db8:0:0:0:0:0:1".equals(ipv6Addr.getHostAddress()),
          "Java Inet6Address.getHostAddress() emits expanded form");
      EmbeddedChannel chIpv6 = channelWithRemote(new InetSocketAddress(ipv6Addr, 40010));
      try {
        Session sIpv6 = new Session("ipv6-kick-1", chIpv6, Stage.GAME);
        sm.add(sIpv6);
        int kicked = FairPlayBanStore.kickMatching(sm, "IP", "2001:db8::1");
        ok(
            kicked == 1 && sIpv6.isRevoked() && !chIpv6.isOpen(),
            "INV-8: kickMatching(2001:db8::1) kicks session with expanded IPv6 remoteAddress");
      } finally {
        chIpv6.finishAndReleaseAll();
      }
    }
  }

  private static Set<String> listGuardIdxFiles(Path guardDir) throws Exception {
    if (!Files.isDirectory(guardDir)) {
      return Set.of();
    }
    try (var stream = Files.list(guardDir)) {
      var names = new TreeSet<String>();
      for (Path p : stream.toList()) {
        String name = p.getFileName().toString();
        if (name.endsWith(".idx")) {
          names.add(name);
        }
      }
      return names;
    }
  }

  private static void verifyBackupWithSharedGuardianNoLockCollision(
      Path dir, SessionManager sessions) throws Exception {
    Path dbFile = dir.resolve("shared-guardian-backup.db");
    var client = HttpClient.newHttpClient();
    try (Database backupDb = new Database(dbFile.toString())) {
      backupDb.applySchema();
      org.jfzr.data.EquipmentMigration.apply(backupDb);
      seedFixture(backupDb);
      try (var sharedGuard = new SaveGuardianService(backupDb.file(), 5)) {
        String firstManifest;
        String secondManifest;
        try (var plane =
            new AdminControlPlane(
                backupDb,
                sessions,
                0,
                Map.of("admin", "Adm1n-Strong#2026!LiveGM".toCharArray()),
                true,
                sharedGuard)) {
          String base = "http://127.0.0.1:" + plane.port();
          var loginRes =
              post(
                  client,
                  base + "/api/login",
                  null,
                  null,
                  form("user", "admin", "password", "Adm1n-Strong#2026!LiveGM"));
          ok(loginRes.statusCode() == 200, "shared guardian backup admin login 200");
          String cookie = extractCookie(loginRes);
          String csrf = extractJsonString(loginRes.body(), "csrf");

          var res1 = post(client, base + "/api/gm", cookie, csrf, form("action", "backup"));
          ok(
              res1.statusCode() == 200 && res1.body().contains("\"ok\":true"),
              "shared guardian manual backup #1 ok got=" + res1.statusCode() + " " + res1.body());
          firstManifest = extractJsonString(res1.body(), "manifest");
          long audit1 = extractJsonLong(res1.body(), "auditId");
          ok(
              firstManifest != null && firstManifest.endsWith(".idx") && audit1 > 0,
              "shared guardian backup #1 manifest and auditId valid");

          var res2 = post(client, base + "/api/gm", cookie, csrf, form("action", "backup"));
          ok(
              res2.statusCode() == 200 && res2.body().contains("\"ok\":true"),
              "shared guardian manual backup #2 ok got=" + res2.statusCode() + " " + res2.body());
          secondManifest = extractJsonString(res2.body(), "manifest");
          long audit2 = extractJsonLong(res2.body(), "auditId");
          ok(
              secondManifest != null && secondManifest.endsWith(".idx") && audit2 > audit1,
              "shared guardian backup #2 manifest and auditId valid");

          long seq1 = Long.parseLong(firstManifest.substring(0, 16));
          long seq2 = Long.parseLong(secondManifest.substring(0, 16));
          ok(seq2 > seq1, "shared guardian manifests strictly increment seq1=" + seq1 + " seq2=" + seq2);

          // Shared guardian remains open and usable immediately after manual backups
          String directManifest1 = sharedGuard.snapshot().getFileName().toString();
          long seq3 = Long.parseLong(directManifest1.substring(0, 16));
          ok(seq3 > seq2, "shared guardian still holds lock and snapshots after manual backup");

          try (var conn = backupDb.open()) {
            var reqRows =
                AdminSupport.rows(
                    conn,
                    "SELECT id,target,after_json FROM p9_admin_audit_log "
                        + "WHERE action='backup_requested' ORDER BY id");
            var doneRows =
                AdminSupport.rows(
                    conn,
                    "SELECT id,target,after_json FROM p9_admin_audit_log "
                        + "WHERE action='backup' ORDER BY id");
            ok(reqRows.size() == 2 && doneRows.size() == 2, "two paired backup_requested and backup rows");
            ok(
                "guardian:shared".equals(reqRows.get(0).get("target"))
                    && firstManifest.equals(doneRows.get(0).get("target"))
                    && secondManifest.equals(doneRows.get(1).get("target")),
                "shared guardian audit targets recorded");
            String reqId1 = extractJsonString(String.valueOf(reqRows.get(0).get("after_json")), "requestId");
            String doneReqId1 = extractJsonString(String.valueOf(doneRows.get(0).get("after_json")), "requestId");
            long startId1 = ((Number) reqRows.get(0).get("id")).longValue();
            long linkedStartId1 = extractJsonLong(String.valueOf(doneRows.get(0).get("after_json")), "startAuditId");
            ok(
                reqId1 != null && reqId1.equals(doneReqId1) && startId1 == linkedStartId1,
                "backup audit linked to backup_requested via requestId and startAuditId");
            ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after shared guardian backups");
          }
        }
        // Closing AdminControlPlane must NOT close the shared SaveGuardianService
        String directManifestAfterClose = sharedGuard.snapshot().getFileName().toString();
        ok(
            directManifestAfterClose.endsWith(".idx"),
            "shared guardian remains open after AdminControlPlane.close()");
      }
    }
  }

  private static void verifyUnicodeAccountKeyNormalizationAndGuards(
      Path dir, SessionManager sessions) throws Exception {
    verifyUnicodeSuperAdminProtectionAndUnban(dir, sessions);
    verifyUnicodeMailQuotaWindow(dir, sessions);
    verifyUnicodeLegacyDataMigration(dir);
  }

  private static void verifyUnicodeSuperAdminProtectionAndUnban(
      Path dir, SessionManager sessions) throws Exception {
    Path dbFile = dir.resolve("unicode-superadmin-guard.db");
    Class<?> guardsClass = Class.forName("org.jfzr.admin.GmEnforcementGuards");
    var isProtectedMethod =
        guardsClass.getDeclaredMethod("isProtectedAccount", java.sql.Connection.class, String.class);
    isProtectedMethod.setAccessible(true);
    Class<?> roleClass = Class.forName("org.jfzr.admin.AdminAuth$Role");
    Class<?> loginClass = Class.forName("org.jfzr.admin.AdminAuth$Login");
    Class<?> deniedClass = Class.forName("org.jfzr.admin.AdminAuth$Denied");
    var valueOf = roleClass.getDeclaredMethod("valueOf", String.class);
    valueOf.setAccessible(true);
    var loginCtor =
        loginClass.getDeclaredConstructor(
            String.class, roleClass, String.class, long.class, String.class);
    loginCtor.setAccessible(true);
    var execMethod = LiveGmOperator.class.getDeclaredMethod("execute", loginClass, Map.class);
    execMethod.setAccessible(true);

    try (Database uDb = new Database(dbFile.toString())) {
      uDb.applySchema();
      org.jfzr.data.EquipmentMigration.apply(uDb);
      seedFixture(uDb);
      try (var conn = uDb.open()) {
        AdminSupport.update(
            conn, "INSERT INTO account(id,login,cash_point) VALUES(301,'Üadmin',100)");
        AdminSupport.update(
            conn,
            "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
                + "VALUES(3010,301,0,'UnicodeBoss',50,1,1000,1000)");
      }
      LiveGmOperator.grantGmRole(uDb, "Üadmin", "SUPER_ADMIN", "system");

      try (var conn = uDb.open()) {
        ok(
            Boolean.TRUE.equals(isProtectedMethod.invoke(null, conn, "Üadmin")),
            "非 ASCII 超管 Üadmin 应被 isProtectedAccount 识别");
        ok(
            Boolean.TRUE.equals(isProtectedMethod.invoke(null, conn, "üadmin")),
            "非 ASCII 超管 üadmin 应被 isProtectedAccount 识别");
      }

      var bossChannel = new EmbeddedChannel();
      var bossSession = new Session(sessions.nextId(), bossChannel, Stage.GAME);
      bossSession.account("Üadmin");
      bossSession.characterId(3010);
      sessions.add(bossSession);
      var engine = new SqliteWriteBatchEngine(uDb, 8, 3);
      var gm = new LiveGmOperator(uDb, sessions, engine);
      try {
        Object opRole = valueOf.invoke(null, "GM_OPERATOR");
        Object superRole = valueOf.invoke(null, "SUPER_ADMIN");
        Object opLogin =
            loginCtor.newInstance("operator", opRole, "", AdminSupport.now() + 300, "127.0.0.1");
        Object unicodeSuperLogin =
            loginCtor.newInstance("Üadmin", superRole, "", AdminSupport.now() + 300, "127.0.0.1");

        // GM_OPERATOR 尝试封禁 ACCOUNT=Üadmin 必须被拒且零封禁写入
        boolean banDenied = false;
        try {
          execMethod.invoke(
              gm,
              opLogin,
              Map.of(
                  "action", "ban",
                  "target_type", "ACCOUNT",
                  "target_value", "Üadmin",
                  "duration", "600",
                  "reason", "绕过测试"));
        } catch (java.lang.reflect.InvocationTargetException ite) {
          banDenied = deniedClass.isInstance(ite.getCause());
        }
        ok(banDenied, "GM_OPERATOR 封禁非 ASCII 超管 ACCOUNT=Üadmin 必须被拒绝");
        try (var conn = uDb.open()) {
          ok(
              AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_fairplay_bans WHERE active=1") == 0,
              "拒绝封禁非 ASCII 超管后应零封禁写入");
        }

        // GM_OPERATOR 尝试踢出/禁言其绑定角色必须被拒
        boolean kickDenied = false;
        try {
          execMethod.invoke(
              gm,
              opLogin,
              Map.of("action", "kick", "target_type", "CHARACTER", "target_value", "3010"));
        } catch (java.lang.reflect.InvocationTargetException ite) {
          kickDenied = deniedClass.isInstance(ite.getCause());
        }
        ok(kickDenied, "GM_OPERATOR 踢出非 ASCII 超管角色必须被拒绝");
        ok(!bossSession.isRevoked(), "被保护的非 ASCII 超管会话未被踢出");

        boolean muteDenied = false;
        try {
          execMethod.invoke(
              gm, opLogin, Map.of("action", "mute", "id", "3010", "seconds", "300"));
        } catch (java.lang.reflect.InvocationTargetException ite) {
          muteDenied = deniedClass.isInstance(ite.getCause());
        }
        ok(muteDenied, "GM_OPERATOR 禁言非 ASCII 超管角色必须被拒绝");
        ok(!ServerTuning.silenced(uDb, 3010L), "被保护的非 ASCII 超管角色未被禁言");

        // 由 Üadmin 签发封禁后，GM_OPERATOR 尝试 unban 必须被 protected_ban_issuer 拒绝
        @SuppressWarnings("unchecked")
        Map<String, Object> banResp =
            (Map<String, Object>)
                execMethod.invoke(
                    gm,
                    unicodeSuperLogin,
                    Map.of(
                        "action", "ban",
                        "target_type", "ACCOUNT",
                        "target_value", "player2",
                        "duration", "600",
                        "reason", "超管签发"));
        long banId = ((Number) banResp.get("banId")).longValue();
        boolean unbanDenied = false;
        try {
          execMethod.invoke(
              gm, opLogin, Map.of("action", "unban", "ban_id", String.valueOf(banId)));
        } catch (java.lang.reflect.InvocationTargetException ite) {
          unbanDenied = deniedClass.isInstance(ite.getCause());
        }
        ok(unbanDenied, "GM_OPERATOR 解封由 Üadmin 签发的封禁必须被拒绝");
        try (var conn = uDb.open()) {
          var deniedRows =
              AdminSupport.rows(
                  conn,
                  "SELECT after_json FROM p9_admin_audit_log "
                      + "WHERE action='unban_denied' ORDER BY id DESC LIMIT 1");
          ok(
              !deniedRows.isEmpty()
                  && String.valueOf(deniedRows.getFirst().get("after_json"))
                      .contains("protected_ban_issuer"),
              "解封拒绝审计必须记录 protected_ban_issuer");
          ok(LiveGmOperator.verifyAuditChain(conn), "非 ASCII 超管保护测试后审计链完整");
        }
      } finally {
        gm.close();
        engine.close();
        sessions.remove(bossSession);
        bossChannel.finishAndReleaseAll();
      }
    }
  }

  private static void verifyConcurrentSameTargetBanDedupAndUpgrade(Path dir) throws Exception {
    Path dbPath = dir.resolve("ban-dedup-inv9.db");
    try (Database isolatedDb = new Database(dbPath.toString())) {
      int threads = 4;
      var startGate = new CountDownLatch(1);
      var banIds = new ConcurrentLinkedQueue<Long>();
      var errors = new ConcurrentLinkedQueue<Throwable>();
      var pool = Executors.newFixedThreadPool(threads);
      var futures = new ArrayList<Future<?>>();
      for (int t = 0; t < threads; t++) {
        int worker = t;
        futures.add(
            pool.submit(
                () -> {
                  try {
                    startGate.await(10, TimeUnit.SECONDS);
                    var fp =
                        new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
                    var sig = CombatConsistencyValidator.damage(50_000 + worker * 100, 1_000);
                    var dec = fp.assess(30_001L, 80_000L + worker * 10L, sig);
                    long id =
                        FairPlayBanStore.enforceDecision(
                            isolatedDb, null, dec, "DupCheater", "2001:0db8::0009", true);
                    banIds.add(id);
                  } catch (Throwable failure) {
                    errors.add(failure);
                  }
                }));
      }
      startGate.countDown();
      for (var future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
      pool.shutdown();

      ok(errors.isEmpty(), "INV-9 concurrent same-target enforceDecision errors: " + errors);
      ok(banIds.size() == threads, "INV-9 all 4 threads returned banId");
      var uniqueIds = new HashSet<>(banIds);
      ok(
          uniqueIds.size() == 1,
          "INV-9 concurrent same-target enforceDecision returns identical banId got=" + banIds);
      long onlyBanId = uniqueIds.iterator().next();
      ok(onlyBanId > 0, "INV-9 deduplicated banId > 0");

      try (var conn = isolatedDb.open()) {
        long activeCount =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM p9_fairplay_bans "
                    + "WHERE active=1 AND target_type='ACCOUNT' AND LOWER(target_value)='dupcheater'");
        ok(activeCount == 1, "INV-9 exactly 1 active ban row exists got=" + activeCount);

        boolean unbanned = FairPlayBanStore.unban(conn, onlyBanId, "gm");
        ok(unbanned, "INV-9 single unban succeeds");
      }
      ok(
          !FairPlayBanStore.isBanned(isolatedDb, "DupCheater", 30_001L, ""),
          "INV-9 single unban completely clears ban");

      // QUARANTINE (1800s) -> AUTO_SUSPEND (0 = permanent) upgrades in place without adding row
      var policy = FairPlayEnforcementEngine.Policy.standard();
      var engine = new FairPlayEnforcementEngine(policy);
      var soft = new Signal(Signal.Kind.DAMAGE, 40, 1300, 1000, false);
      FairPlayEnforcementEngine.Decision quarDec = null;
      for (int i = 0; i < 6; i++) {
        quarDec = engine.assess(30_002L, 100_000L + i * 30_000L, soft);
      }
      ok(
          quarDec != null && quarDec.grade() == FairPlayEnforcementEngine.Grade.QUARANTINE,
          "INV-9 setup reaches QUARANTINE");
      long quarBanId =
          FairPlayBanStore.enforceDecision(isolatedDb, null, quarDec, "UpgradeAcct", "", true);
      ok(quarBanId > 0, "INV-9 QUARANTINE ban persisted");

      var hardSig = CombatConsistencyValidator.damage(50_000, 1_000);
      var suspDec = engine.assess(30_002L, 300_000L, hardSig);
      ok(
          suspDec.grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND,
          "INV-9 setup reaches AUTO_SUSPEND");
      long upgradedBanId =
          FairPlayBanStore.enforceDecision(isolatedDb, null, suspDec, "UpgradeAcct", "", true);
      ok(
          upgradedBanId == quarBanId,
          "INV-9 QUARANTINE->AUTO_SUSPEND upgrades in place keeping same banId");

      // Re-applying QUARANTINE must not downgrade permanent ban
      long afterQuarId =
          FairPlayBanStore.enforceDecision(isolatedDb, null, quarDec, "UpgradeAcct", "", true);
      ok(afterQuarId == quarBanId, "INV-9 subsequent QUARANTINE reuses permanent banId");

      try (var conn = isolatedDb.open()) {
        long activeCount =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM p9_fairplay_bans "
                    + "WHERE active=1 AND target_type='ACCOUNT' AND LOWER(target_value)='upgradeacct'");
        ok(activeCount == 1, "INV-9 upgrade keeps active count == 1 got=" + activeCount);
        var row =
            AdminSupport.rows(
                conn, "SELECT expires_at FROM p9_fairplay_bans WHERE id=?", upgradedBanId);
        ok(
            !row.isEmpty() && ((Number) row.getFirst().get("expires_at")).longValue() == 0L,
            "INV-9 upgraded ban has permanent expires_at=0");
      }
    }
  }

  private static void verifyUnicodeMailQuotaWindow(Path dir, SessionManager sessions)
      throws Exception {
    Path dbFile = dir.resolve("unicode-mail-quota.db");
    Class<?> roleClass = Class.forName("org.jfzr.admin.AdminAuth$Role");
    Class<?> loginClass = Class.forName("org.jfzr.admin.AdminAuth$Login");
    var valueOf = roleClass.getDeclaredMethod("valueOf", String.class);
    valueOf.setAccessible(true);
    var loginCtor =
        loginClass.getDeclaredConstructor(
            String.class, roleClass, String.class, long.class, String.class);
    loginCtor.setAccessible(true);
    var execMethod = LiveGmOperator.class.getDeclaredMethod("execute", loginClass, Map.class);
    execMethod.setAccessible(true);

    try (Database qDb = new Database(dbFile.toString())) {
      qDb.applySchema();
      org.jfzr.data.EquipmentMigration.apply(qDb);
      seedFixture(qDb);
      var engine = new SqliteWriteBatchEngine(qDb, 8, 3);
      var gm = new LiveGmOperator(qDb, sessions, engine);
      try {
        Object opRole = valueOf.invoke(null, "GM_OPERATOR");
        Object upperOp =
            loginCtor.newInstance("Üoperator", opRole, "", AdminSupport.now() + 300, "127.0.0.1");
        Object lowerOp =
            loginCtor.newInstance("üoperator", opRole, "", AdminSupport.now() + 300, "127.0.0.1");

        for (int i = 1; i <= 10; i++) {
          @SuppressWarnings("unchecked")
          Map<String, Object> resp =
              (Map<String, Object>)
                  execMethod.invoke(
                      gm,
                      upperOp,
                      Map.of(
                          "action", "send_mail",
                          "owner", "10",
                          "title", "Unicode配额" + i,
                          "gold", "10"));
          ok(Boolean.TRUE.equals(resp.get("ok")), "Üoperator 第 " + i + " 次发信应成功");
        }

        // 第 11 次必须抛出 IllegalArgumentException("mail_quota_exceeded")
        boolean eleventhRejected = false;
        try {
          execMethod.invoke(
              gm,
              upperOp,
              Map.of(
                  "action", "send_mail",
                  "owner", "10",
                  "title", "Unicode超额11",
                  "gold", "10"));
        } catch (java.lang.reflect.InvocationTargetException ite) {
          eleventhRejected =
              ite.getCause() instanceof IllegalArgumentException iae
                  && "mail_quota_exceeded".equals(iae.getMessage());
        }
        ok(eleventhRejected, "Üoperator 第 11 次发信必须抛出 mail_quota_exceeded");

        // 混合大小写变体 üoperator 在同一窗口发起第 12 次同样被拒
        boolean twelfthRejected = false;
        try {
          execMethod.invoke(
              gm,
              lowerOp,
              Map.of(
                  "action", "send_mail",
                  "owner", "10",
                  "title", "Unicode超额12",
                  "gold", "10"));
        } catch (java.lang.reflect.InvocationTargetException ite) {
          twelfthRejected =
              ite.getCause() instanceof IllegalArgumentException iae
                  && "mail_quota_exceeded".equals(iae.getMessage());
        }
        ok(twelfthRejected, "üoperator 变体第 12 次发信同样必须抛出 mail_quota_exceeded");

        try (var conn = qDb.open()) {
          ok(
              AdminSupport.scalar(conn, "SELECT COUNT(*) FROM track2_mail") == 10L,
              "超额拒绝后零新邮件写入，总计 10 封");
          ok(
              AdminSupport.scalar(
                      conn,
                      "SELECT COUNT(*) FROM p9_gm_mail_dispatches WHERE actor='üoperator'")
                  == 10L,
              "p9_gm_mail_dispatches.actor 应持久化为规范化小写键 üoperator");
          ok(
              AdminSupport.scalar(
                      conn,
                      "SELECT COUNT(*) FROM p9_admin_audit_log "
                          + "WHERE action='send_mail_denied' AND actor='Üoperator'")
                  == 1L,
              "Üoperator 超额拒绝应记录保留原始展示名的 send_mail_denied 审计");
          ok(
              AdminSupport.scalar(
                      conn,
                      "SELECT COUNT(*) FROM p9_admin_audit_log "
                          + "WHERE action='send_mail_denied' AND actor='üoperator'")
                  == 1L,
              "üoperator 变体超额拒绝同样记录 send_mail_denied 审计");
          ok(LiveGmOperator.verifyAuditChain(conn), "非 ASCII 发信配额测试后审计链完整");
        }
      } finally {
        gm.close();
        engine.close();
      }
    }
  }

  private static void verifyUnbanResetsRiskRegistryIsolated(Path dir) throws Exception {
    Path dbAPath = dir.resolve("fp4-reset-a.db");
    Path dbBPath = dir.resolve("fp4-reset-b.db");
    try (Database dbA = new Database(dbAPath.toString());
        Database dbB = new Database(dbBPath.toString())) {
      var policy = FairPlayEnforcementEngine.Policy.standard();
      long baseMs = System.currentTimeMillis();

      // Accumulate account "fp4_player" in dbA to AUTO_SUSPEND (12 soft signals)
      var lowSpeed = new Signal(Signal.Kind.SPEED, 34, 1200, 1000, false);
      FairPlayEnforcementEngine.Decision suspendDecision = null;
      for (int i = 0; i < 12; i++) {
        var engA = FairPlayRiskRegistry.engineFor(dbA, "fp4_player", 40_001L, policy);
        suspendDecision = engA.assessMonotonic(40_001L, baseMs + i * 5_000L, lowSpeed);
      }
      ok(
          suspendDecision != null
              && suspendDecision.grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND,
          "FP-4 setup reaches AUTO_SUSPEND after 12 violations");
      long banIdA =
          FairPlayBanStore.enforceDecision(dbA, null, suspendDecision, "fp4_player", "", true);
      ok(banIdA > 0, "FP-4 AUTO_SUSPEND ban persisted in dbA");
      ok(FairPlayRiskRegistry.size(dbA) == 1, "FP-4 dbA risk registry has 1 entry before unban");

      // Populate same account in independent dbB to verify isolation
      var engB = FairPlayRiskRegistry.engineFor(dbB, "fp4_player", 40_001L, policy);
      engB.assessMonotonic(40_001L, baseMs, lowSpeed);
      ok(FairPlayRiskRegistry.size(dbB) == 1, "FP-4 dbB risk registry has 1 entry");

      // GM unbans fp4_player in dbA
      try (var connA = dbA.open()) {
        ok(FairPlayBanStore.unban(connA, banIdA, "gm"), "FP-4 unban succeeds in dbA");
      }
      ok(
          FairPlayRiskRegistry.size(dbA) == 0,
          "FP-4 unban clears dbA FairPlayRiskRegistry entry");
      ok(
          FairPlayRiskRegistry.size(dbB) == 1,
          "FP-4 unban in dbA does not affect independent dbB risk registry");

      // 2 minutes later, single SPEED(34) signal in dbA must be OBSERVE, not QUARANTINE/AUTO_SUSPEND
      var engAfterUnban = FairPlayRiskRegistry.engineFor(dbA, "fp4_player", 40_001L, policy);
      var afterDecision =
          engAfterUnban.assessMonotonic(40_001L, baseMs + 12 * 5_000L + 120_000L, lowSpeed);
      ok(
          afterDecision.grade() == FairPlayEnforcementEngine.Grade.OBSERVE,
          "FP-4 post-unban single SPEED(34) grades OBSERVE got=" + afterDecision.grade());
      long secondaryBanId =
          FairPlayBanStore.enforceDecision(dbA, null, afterDecision, "fp4_player", "", true);
      ok(
          secondaryBanId == 0L && !FairPlayBanStore.isBanned(dbA, "fp4_player", 40_001L, ""),
          "FP-4 post-unban low-risk signal does not trigger secondary ban");

      // Also verify CHARACTER target unban resets char:<id> in FairPlayRiskRegistry
      var charEng = FairPlayRiskRegistry.engineFor(dbA, "", 40_002L, policy);
      var charDec = charEng.assessMonotonic(40_002L, baseMs, CombatConsistencyValidator.damage(50_000, 1_000));
      long charBanId = FairPlayBanStore.enforceDecision(dbA, null, charDec, "", "", true);
      ok(charBanId > 0 && FairPlayRiskRegistry.size(dbA) == 2, "FP-4 char ban & registry active");
      try (var connA = dbA.open()) {
        ok(FairPlayBanStore.unban(connA, charBanId, "gm"), "FP-4 char unban succeeds");
      }
      ok(
          FairPlayRiskRegistry.size(dbA) == 1,
          "FP-4 char unban resets char:<id> entry while preserving other account entry");
    }
  }

  private static void verifyAtomicPolicySnapshotConcurrency(Path dir, SessionManager sessions)
      throws Exception {
    Path dbFile = dir.resolve("atomic-policy-snapshot.db");
    var bindMethod = ServerTuning.class.getDeclaredMethod("bind", Database.class, ServerTuning.class);
    bindMethod.setAccessible(true);
    var removeMethod = ServerTuning.class.getDeclaredMethod("remove", Database.class);
    removeMethod.setAccessible(true);
    var replaceMethod = ServerTuning.class.getDeclaredMethod("replaceSnapshot", Map.class);
    replaceMethod.setAccessible(true);

    Map<String, Double> lowThresholds =
        Map.of(
            "observe", 10.0,
            "correct", 20.0,
            "quarantine", 30.0,
            "suspend", 40.0,
            "enforce", 0.0);
    Map<String, Double> highThresholds =
        Map.of(
            "observe", 100.0,
            "correct", 200.0,
            "quarantine", 300.0,
            "suspend", 400.0,
            "enforce", 0.0);

    try (Database snapDb = new Database(dbFile.toString())) {
      snapDb.applySchema();
      var tuning = new ServerTuning();
      replaceMethod.invoke(tuning, lowThresholds);
      bindMethod.invoke(null, snapDb, tuning);
      var stop = new java.util.concurrent.atomic.AtomicBoolean(false);
      var writerErrors = new ConcurrentLinkedQueue<Throwable>();
      Thread writer =
          new Thread(
              () -> {
                boolean flip = false;
                while (!stop.get()) {
                  try {
                    replaceMethod.invoke(tuning, flip ? highThresholds : lowThresholds);
                    flip = !flip;
                  } catch (Throwable ex) {
                    writerErrors.add(ex);
                    break;
                  }
                }
              });
      writer.start();

      Session geoSession = new Session(sessions.nextId(), null, Stage.GAME);
      geoSession.account("atomic_geo_tester");
      geoSession.characterId(7001);
      int tornPolicyCount = 0;
      int silentBypassCount = 0;
      try {
        for (int i = 0; i < 40_000; i++) {
          try {
            FairPlayEnforcementEngine.Policy p = FairPlayReportBridge.policyFor(snapDb);
            boolean matchesLow =
                p.watch() == 10.0
                    && p.correct() == 20.0
                    && p.quarantine() == 30.0
                    && p.suspend() == 40.0;
            boolean matchesHigh =
                p.watch() == 100.0
                    && p.correct() == 200.0
                    && p.quarantine() == 300.0
                    && p.suspend() == 400.0;
            if (!matchesLow && !matchesHigh) {
              tornPolicyCount++;
            }
          } catch (IllegalArgumentException ex) {
            tornPolicyCount++;
          }
        }
        for (int i = 0; i < 1_000; i++) {
          Signal sig = FairPlayReportBridge.recordGeometryViolation(snapDb, geoSession);
          if (sig == null || sig.allowedEvent()) {
            silentBypassCount++;
          }
        }
      } finally {
        stop.set(true);
        writer.join(5_000);
        FairPlayReportBridge.clear(geoSession);
        removeMethod.invoke(null, snapDb);
      }
      ok(writerErrors.isEmpty(), "snapshot writer had zero errors: " + writerErrors);
      ok(tornPolicyCount == 0, "atomic policyFor observed zero torn snapshots got=" + tornPolicyCount);
      ok(
          silentBypassCount == 0,
          "recordGeometryViolation observed zero Signal.OK silent bypasses got=" + silentBypassCount);
    }
  }

  private static void verifyReadOnlyDbFailSafeKick(Path dir, SessionManager sessions)
      throws Exception {
    Path dbFile = dir.resolve("readonly-kick.db");
    try (Database seedDb = new Database(dbFile.toString())) {
      seedDb.applySchema();
      try (var conn = seedDb.open()) {
        FairPlayBanStore.ensureSchema(conn);
        FairPlayEnforcementEngine.createJournal(conn);
      }
    }
    String prevEnforce = System.getProperty("jfzr.p9.fairplayEnforce");
    try (Database roDb = Database.readOnlySnapshot(dbFile, SoloBalance.VANILLA)) {
      ok(roDb.isReadOnlySnapshot(), "opened true read-only snapshot database");

      // 1. FairPlayReportBridge: enforce=true + QUARANTINE on read-only DB kicks & records observation
      System.setProperty("jfzr.p9.fairplayEnforce", "true");
      EmbeddedChannel bridgeChannel = new EmbeddedChannel();
      Session bridgeSession = new Session(sessions.nextId(), bridgeChannel, Stage.GAME);
      bridgeSession.account("ro_bridge_cheater");
      bridgeSession.characterId(8101);
      long obsBefore = SessionObservations.revision(roDb);
      Signal geoSig = FairPlayReportBridge.recordGeometryViolation(roDb, bridgeSession);
      ok(
          geoSig != null && !geoSig.allowedEvent(),
          "read-only DB geometry violation returns non-OK signal");
      ok(
          SessionObservations.revision(roDb) > obsBefore,
          "read-only DB failure still increments SessionObservations");
      ok(
          !FairPlayBanStore.isBanned(roDb, "ro_bridge_cheater", 8101L, ""),
          "read-only DB write failed as expected (no ban persisted)");
      ok(bridgeSession.isRevoked(), "read-only DB QUARANTINE revokes bridge session");
      ok(!bridgeChannel.isOpen(), "read-only DB QUARANTINE closes bridge channel");
      FairPlayReportBridge.clear(bridgeSession);

      // 2. StageProjectileContact: enforce=true + AUTO_SUSPEND on read-only DB kicks & records observation
      EmbeddedChannel contactChannel = new EmbeddedChannel();
      Session contactSession = new Session(sessions.nextId(), contactChannel, Stage.GAME);
      contactSession.account("ro_contact_cheater");
      contactSession.characterId(8102);
      contactSession.playerSerial(1000);
      var room = new org.jfzr.protocol.StageCombatState();
      var combatDbField = org.jfzr.protocol.StageCombatState.class.getDeclaredField("combatDb");
      combatDbField.setAccessible(true);
      combatDbField.set(room, roDb);
      room.monsterHp(9001, 1000.0);
      long contactObsBefore = SessionObservations.revision(roDb);
      boolean accepted =
          room.validateClientDamageClaim(
              contactSession, 9001, 1000, 99_999.0, false, 600.0, (op, body) -> {});
      ok(!accepted, "read-only DB tampered damage claim rejected");
      ok(
          SessionObservations.revision(roDb) > contactObsBefore,
          "read-only DB StageProjectileContact increments SessionObservations");
      ok(
          !FairPlayBanStore.isBanned(roDb, "ro_contact_cheater", 8102L, ""),
          "read-only DB contact write failed as expected (no ban persisted)");
      ok(contactSession.isRevoked(), "read-only DB AUTO_SUSPEND revokes contact session");
      ok(!contactChannel.isOpen(), "read-only DB AUTO_SUSPEND closes contact channel");

      // 3. Negative guard: enforce=false must NOT kick session on read-only DB
      System.setProperty("jfzr.p9.fairplayEnforce", "false");
      EmbeddedChannel observeChannel = new EmbeddedChannel();
      Session observeSession = new Session(sessions.nextId(), observeChannel, Stage.GAME);
      observeSession.account("ro_observe_only");
      observeSession.characterId(8103);
      long obsOnlyBefore = SessionObservations.revision(roDb);
      FairPlayReportBridge.recordGeometryViolation(roDb, observeSession);
      ok(
          SessionObservations.revision(roDb) > obsOnlyBefore,
          "enforce=false still records observation on read-only DB");
      ok(!observeSession.isRevoked(), "enforce=false does not revoke session");
      ok(observeChannel.isOpen(), "enforce=false does not close channel");
      observeChannel.close();
      FairPlayReportBridge.clear(observeSession);
    } finally {
      if (prevEnforce == null) {
        System.clearProperty("jfzr.p9.fairplayEnforce");
      } else {
        System.setProperty("jfzr.p9.fairplayEnforce", prevEnforce);
      }
    }
  }

  private static void verifyEditQuotaRestartRollbackAndExpiryConsistency(
      Path dir, SessionManager sessions) throws Exception {
    var client = HttpClient.newHttpClient();
    String prevReqCap = System.getProperty("jfzr.p9.gmEditSuperAdminMaxRequests");
    String prevGoldCap = System.getProperty("jfzr.p9.gmEditSuperAdminMaxGoldDelta");
    String prevCashCap = System.getProperty("jfzr.p9.gmEditSuperAdminMaxCashDelta");
    try {
      System.setProperty("jfzr.p9.gmEditSuperAdminMaxRequests", "3");
      System.setProperty("jfzr.p9.gmEditSuperAdminMaxGoldDelta", "50000");
      System.setProperty("jfzr.p9.gmEditSuperAdminMaxCashDelta", "10000");

      // 1. Rolled-back edit_character transactions must not deduct quota ([N06])
      Path rollbackDbFile = dir.resolve("edit-quota-rollback.db");
      try (Database rbDb = new Database(rollbackDbFile.toString())) {
        rbDb.applySchema();
        org.jfzr.data.EquipmentMigration.apply(rbDb);
        seedFixture(rbDb);

        try (var plane =
            new AdminControlPlane(
                rbDb,
                sessions,
                0,
                Map.of("admin", "Adm1n-Strong#2026!LiveGM".toCharArray()),
                true)) {
          String base = "http://127.0.0.1:" + plane.port();
          var loginRes =
              post(
                  client,
                  base + "/api/login",
                  null,
                  null,
                  form("user", "admin", "password", "Adm1n-Strong#2026!LiveGM"));
          ok(loginRes.statusCode() == 200, "edit quota rollback admin login 200");
          String cookie = extractCookie(loginRes);
          String csrf = extractJsonString(loginRes.body(), "csrf");

          try (var conn = rbDb.open()) {
            AdminSupport.update(
                conn,
                "CREATE TRIGGER test_fail_edit_char_audit "
                    + "BEFORE INSERT ON p9_admin_audit_log "
                    + "WHEN NEW.action = 'edit_character' "
                    + "BEGIN SELECT RAISE(ABORT, 'injected_edit_commit_failure'); END");
          }
          try {
            for (int i = 1; i <= 4; i++) {
              var failRes =
                  post(
                      client,
                      base + "/api/gm",
                      cookie,
                      csrf,
                      form("action", "edit_character", "id", "10", "gold", "45000"));
              ok(failRes.statusCode() >= 500, "triggered rollback edit_character fails at i=" + i);
            }
            try (var conn = rbDb.open()) {
              ok(
                  AdminSupport.scalar(conn, "SELECT gold FROM game_character WHERE id=10") == 5000L,
                  "rolled-back edit_character leaves character gold unchanged at 5000");
            }
            ok(
                countRowsIfTableExists(rbDb, "p9_gm_character_edit_quota") == 0,
                "rolled-back edit_character leaves zero quota rows");
          } finally {
            try (var conn = rbDb.open()) {
              AdminSupport.update(conn, "DROP TRIGGER IF EXISTS test_fail_edit_char_audit");
            }
          }

          var leg1 =
              post(
                  client,
                  base + "/api/gm",
                  cookie,
                  csrf,
                  form("action", "edit_character", "id", "10", "gold", "45000"));
          ok(leg1.statusCode() == 200, "legitimate edit #1 succeeds after rollbacks (no false quota_exceeded)");
          var leg2 =
              post(
                  client,
                  base + "/api/gm",
                  cookie,
                  csrf,
                  form("action", "edit_character", "id", "10", "gold", "46000"));
          ok(leg2.statusCode() == 200, "legitimate edit #2 succeeds after rollbacks");
          var leg3 =
              post(
                  client,
                  base + "/api/gm",
                  cookie,
                  csrf,
                  form("action", "edit_character", "id", "10", "gold", "47000"));
          ok(leg3.statusCode() == 200, "legitimate edit #3 succeeds after rollbacks");
          var over4 =
              post(
                  client,
                  base + "/api/gm",
                  cookie,
                  csrf,
                  form("action", "edit_character", "id", "10", "gold", "48000"));
          ok(
              over4.statusCode() == 400,
              "4th edit_character rejected 400 after 3 committed edits");
          try (var conn = rbDb.open()) {
            ok(
                AdminSupport.scalar(conn, "SELECT gold FROM game_character WHERE id=10") == 47000L,
                "4th quota-rejected edit leaves gold unchanged at 47000");
            var deniedRows =
                AdminSupport.rows(
                    conn,
                    "SELECT actor,after_json FROM p9_admin_audit_log "
                        + "WHERE action='edit_character_denied' ORDER BY id DESC LIMIT 1");
            ok(
                !deniedRows.isEmpty()
                    && "admin".equals(deniedRows.getFirst().get("actor"))
                    && String.valueOf(deniedRows.getFirst().get("after_json"))
                        .contains("edit_quota_exceeded"),
                "4th edit rejection audited with edit_quota_exceeded");
          }
        }
      }

      // 2. Edit quota persists across AdminControlPlane / LiveGmOperator restart
      // 3. Edit quota automatically recovers after 10-minute window expiry and prunes expired rows
      Path restartDbFile = dir.resolve("edit-quota-restart.db");
      try (Database quotaDb = new Database(restartDbFile.toString())) {
        quotaDb.applySchema();
        org.jfzr.data.EquipmentMigration.apply(quotaDb);
        seedFixture(quotaDb);

        try (var plane1 =
            new AdminControlPlane(
                quotaDb,
                sessions,
                0,
                Map.of("admin", "Adm1n-Strong#2026!LiveGM".toCharArray()),
                true)) {
          String base = "http://127.0.0.1:" + plane1.port();
          var loginRes =
              post(
                  client,
                  base + "/api/login",
                  null,
                  null,
                  form("user", "admin", "password", "Adm1n-Strong#2026!LiveGM"));
          ok(loginRes.statusCode() == 200, "edit quota restart admin login #1 200");
          String cookie = extractCookie(loginRes);
          String csrf = extractJsonString(loginRes.body(), "csrf");
          for (int i = 1; i <= 3; i++) {
            var res =
                post(
                    client,
                    base + "/api/gm",
                    cookie,
                    csrf,
                    form("action", "edit_character", "id", "10", "gold", Long.toString(5000L + i * 100L)));
            ok(res.statusCode() == 200, "pre-restart edit_character ok at i=" + i);
          }
        }

        try (var plane2 =
            new AdminControlPlane(
                quotaDb,
                sessions,
                0,
                Map.of("admin", "Adm1n-Strong#2026!LiveGM".toCharArray()),
                true)) {
          String base = "http://127.0.0.1:" + plane2.port();
          var loginRes =
              post(
                  client,
                  base + "/api/login",
                  null,
                  null,
                  form("user", "admin", "password", "Adm1n-Strong#2026!LiveGM"));
          ok(loginRes.statusCode() == 200, "edit quota restart admin login #2 200");
          String cookie = extractCookie(loginRes);
          String csrf = extractJsonString(loginRes.body(), "csrf");

          var deniedRes =
              post(
                  client,
                  base + "/api/gm",
                  cookie,
                  csrf,
                  form("action", "edit_character", "id", "10", "gold", "5400"));
          ok(
              deniedRes.statusCode() == 400,
              "post-restart 4th edit_character rejected 400 by persisted quota");
          try (var conn = quotaDb.open()) {
            ok(
                AdminSupport.scalar(conn, "SELECT gold FROM game_character WHERE id=10") == 5300L,
                "post-restart quota denial leaves gold unchanged at 5300");
            var deniedRows =
                AdminSupport.rows(
                    conn,
                    "SELECT actor,after_json FROM p9_admin_audit_log "
                        + "WHERE action='edit_character_denied' ORDER BY id DESC LIMIT 1");
            ok(
                !deniedRows.isEmpty()
                    && "admin".equals(deniedRows.getFirst().get("actor"))
                    && String.valueOf(deniedRows.getFirst().get("after_json"))
                        .contains("edit_quota_exceeded"),
                "post-restart edit quota denial wrote edit_character_denied audit");
            ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after edit quota restart denial");

            // Age all quota rows beyond the 600s window to verify automatic recovery & cleanup
            AdminSupport.update(
                conn, "UPDATE p9_gm_character_edit_quota SET at_sec = at_sec - 601");
          }

          var recoveredRes =
              post(
                  client,
                  base + "/api/gm",
                  cookie,
                  csrf,
                  form("action", "edit_character", "id", "10", "gold", "5400"));
          ok(
              recoveredRes.statusCode() == 200 && recoveredRes.body().contains("\"ok\":true"),
              "edit_character succeeds automatically after 10-minute quota window expires");
          try (var conn = quotaDb.open()) {
            ok(
                AdminSupport.scalar(conn, "SELECT gold FROM game_character WHERE id=10") == 5400L,
                "post-expiry edit_character updated gold to 5400");
            ok(
                AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_gm_character_edit_quota") == 1L,
                "expired quota rows pruned on subsequent edit_character commit");
          }
        }
      }
    } finally {
      if (prevReqCap == null) System.clearProperty("jfzr.p9.gmEditSuperAdminMaxRequests");
      else System.setProperty("jfzr.p9.gmEditSuperAdminMaxRequests", prevReqCap);
      if (prevGoldCap == null) System.clearProperty("jfzr.p9.gmEditSuperAdminMaxGoldDelta");
      else System.setProperty("jfzr.p9.gmEditSuperAdminMaxGoldDelta", prevGoldCap);
      if (prevCashCap == null) System.clearProperty("jfzr.p9.gmEditSuperAdminMaxCashDelta");
      else System.setProperty("jfzr.p9.gmEditSuperAdminMaxCashDelta", prevCashCap);
    }
  }

  private static void verifyDualChainIntegrityAuditAndFailFast(Path dir, SessionManager sessions)
      throws Exception {
    Path integrityDbFile = dir.resolve("dual-chain-integrity.db");
    java.util.function.Supplier<Map<String, char[]>> freshSecrets =
        () -> Map.of("admin", "Adm1n-Strong#2026!LiveGM".toCharArray());
    try (Database idb = new Database(integrityDbFile.toString())) {
      idb.applySchema();
      org.jfzr.data.EquipmentMigration.apply(idb);
      seedFixture(idb);
      LiveGmOperator.grantGmRole(idb, "player1", "GM_OPERATOR", "admin");

      Session gmSession = new Session(sessions.nextId(), null, Stage.GAME);
      gmSession.account("player1");
      gmSession.characterId(10);

      try (var plane = new AdminControlPlane(idb, sessions, 0, freshSecrets.get(), true)) {
        var fp = new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
        var dec = fp.assess(20L, 8_000_000L, CombatConsistencyValidator.damage(50_000, 1_000));
        long banId =
            FairPlayBanStore.enforceDecision(
                idb, sessions, dec, "Player2 ", "::ffff:10.0.9.8", true);
        ok(banId > 0, "integrity test enforceDecision persisted ban");
        try (var conn = idb.open()) {
          var row =
              AdminSupport.rows(
                      conn,
                      "SELECT account,ip,ban_id,digest_ver FROM p9_fairplay_evidence ORDER BY id DESC LIMIT 1")
                  .getFirst();
          ok("player2".equals(row.get("account")), "enforceDecision normalizes evidence account");
          ok("10.0.9.8".equals(row.get("ip")), "enforceDecision normalizes IPv4-mapped IPv6");
          ok(((Number) row.get("ban_id")).longValue() == banId, "enforceDecision binds ban_id");
          ok(((Number) row.get("digest_ver")).intValue() == 2, "enforceDecision writes digest_ver=2");
        }
        var okAudit = LiveGmOperator.dispatchInGameGmCommand(gmSession, "/gm audit");
        ok(
            Boolean.TRUE.equals(okAudit.get("evidenceChainOk"))
                && Boolean.TRUE.equals(okAudit.get("auditChainOk")),
            "healthy DB /gm audit reports both chains ok");
      }

      // Offline tamper evidence chain
      try (var conn = idb.open()) {
        AdminSupport.update(conn, "DROP TRIGGER p9_evidence_no_UPDATE");
        AdminSupport.update(conn, "UPDATE p9_fairplay_evidence SET ip='9.9.9.9' WHERE id=1");
      }

      // Default mode starts up (non-blocking) and /gm audit detects tampered evidence chain
      try (var plane = new AdminControlPlane(idb, sessions, 0, freshSecrets.get(), true)) {
        var tamperedAudit = LiveGmOperator.dispatchInGameGmCommand(gmSession, "/gm audit");
        ok(
            Boolean.FALSE.equals(tamperedAudit.get("evidenceChainOk"))
                && Boolean.TRUE.equals(tamperedAudit.get("auditChainOk")),
            "/gm audit detects offline evidence chain tamper");
      }

      // Fail-fast mode blocks startup when integrity check fails
      System.setProperty("jfzr.p9.integrityFailFast", "true");
      boolean blocked = false;
      try (var ignored = new AdminControlPlane(idb, sessions, 0, freshSecrets.get(), true)) {
        ok(false, "integrityFailFast should block startup on tampered DB");
      } catch (IllegalStateException expected) {
        blocked = true;
      } finally {
        System.clearProperty("jfzr.p9.integrityFailFast");
      }
      ok(blocked, "integrityFailFast=true blocks startup on tampered evidence chain");

      // Offline tamper audit chain with backdated timestamp
      try (var conn = idb.open()) {
        AdminSupport.update(conn, "DROP TRIGGER p9_gm_audit_no_UPDATE");
        AdminSupport.update(conn, "UPDATE p9_admin_audit_log SET at=1 WHERE id=1");
        ok(!LiveGmOperator.verifyAuditChain(conn), "offline tampered audit chain fails verifyAuditChain");
      }
      try (var plane = new AdminControlPlane(idb, sessions, 0, freshSecrets.get(), true)) {
        var bothTampered = LiveGmOperator.dispatchInGameGmCommand(gmSession, "/gm audit");
        ok(
            Boolean.FALSE.equals(bothTampered.get("evidenceChainOk"))
                && Boolean.FALSE.equals(bothTampered.get("auditChainOk")),
            "/gm audit detects both tampered chains");
      }
    }
  }

  private static void verifyUnicodeLegacyDataMigration(Path dir) throws Exception {
    Class<?> dataOpsClass = Class.forName("org.jfzr.admin.GmDataOperations");
    var ensureSchemaMethod =
        dataOpsClass.getDeclaredMethod("ensureSchema", java.sql.Connection.class);
    ensureSchemaMethod.setAccessible(true);

    Path legacyDbPath = dir.resolve("unicode-legacy-migration.db");
    try (Database legacyDb = new Database(legacyDbPath.toString());
        var conn = legacyDb.open()) {
      AdminSupport.update(
          conn,
          "CREATE TABLE p9_gm_roles("
              + "account TEXT PRIMARY KEY, "
              + "role TEXT NOT NULL CHECK(role IN ('SUPER_ADMIN','GM_OPERATOR','VIEWER')), "
              + "granted_at INTEGER NOT NULL, granted_by TEXT NOT NULL)");
      AdminSupport.update(
          conn,
          "CREATE TABLE p9_gm_mail_dispatches("
              + "mail_id INTEGER PRIMARY KEY, owner INTEGER NOT NULL, actor TEXT NOT NULL, "
              + "batch_milestone INTEGER NOT NULL, sent_at INTEGER NOT NULL, recalled_at INTEGER)");

      AdminSupport.update(
          conn,
          "INSERT INTO p9_gm_roles(account,role,granted_at,granted_by) "
              + "VALUES('Ülegacy','SUPER_ADMIN',1500,'admin')");
      AdminSupport.update(
          conn,
          "INSERT INTO p9_gm_roles(account,role,granted_at,granted_by) "
              + "VALUES('Édup','SUPER_ADMIN',1000,'admin')");
      AdminSupport.update(
          conn,
          "INSERT INTO p9_gm_roles(account,role,granted_at,granted_by) "
              + "VALUES('édup','VIEWER',1000,'admin')");
      AdminSupport.update(
          conn,
          "INSERT INTO p9_gm_mail_dispatches(mail_id,owner,actor,batch_milestone,sent_at) "
              + "VALUES(1,10,'Üop',-100,1700000000)");
      AdminSupport.update(
          conn,
          "INSERT INTO p9_gm_mail_dispatches(mail_id,owner,actor,batch_milestone,sent_at) "
              + "VALUES(2,10,'Üop',-101,1700000001)");

      ensureSchemaMethod.invoke(null, conn);
      // 再次调用验证幂等性
      ensureSchemaMethod.invoke(null, conn);

      var legacyRows =
          AdminSupport.rows(conn, "SELECT account, role FROM p9_gm_roles WHERE account='ülegacy'");
      ok(
          legacyRows.size() == 1 && "SUPER_ADMIN".equals(legacyRows.getFirst().get("role")),
          "历史非 ASCII 角色 Ülegacy 应规范化为 ülegacy");
      ok(
          AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_gm_roles WHERE account='Ülegacy'")
              == 0L,
          "规范化后不应残留未折叠键 Ülegacy");

      var dupRows =
          AdminSupport.rows(conn, "SELECT account, role FROM p9_gm_roles WHERE account='édup'");
      ok(
          dupRows.size() == 1 && "VIEWER".equals(dupRows.getFirst().get("role")),
          "历史非 ASCII 重复键 Édup/édup 同时间戳应按保守降权规则保留 VIEWER");

      ok(
          AdminSupport.scalar(
                  conn, "SELECT COUNT(*) FROM p9_gm_mail_dispatches WHERE actor='üop'")
              == 2L,
          "历史发信记录 actor=Üop 应批量规范化为 üop");
      ok(
          AdminSupport.scalar(
                  conn, "SELECT COUNT(*) FROM p9_gm_mail_dispatches WHERE actor='Üop'")
              == 0L,
          "规范化后不应残留 actor=Üop");
      ok(
          AdminSupport.scalar(
                  conn,
                  "SELECT COUNT(*) FROM sqlite_master WHERE type='index' "
                      + "AND name='idx_p9_gm_mail_dispatches_actor_sent_exact'")
              == 1L,
          "应创建精确索引 idx_p9_gm_mail_dispatches_actor_sent_exact");
    }
  }

  private static void verifyConcurrentEphemeralBackupsSerialized(
      Path dir, SessionManager sessions) throws Exception {
    Path dbFile = dir.resolve("ephemeral-concurrent-backup.db");
    var client = HttpClient.newHttpClient();
    try (Database concurrentDb = new Database(dbFile.toString())) {
      concurrentDb.applySchema();
      org.jfzr.data.EquipmentMigration.apply(concurrentDb);
      seedFixture(concurrentDb);
      try (var plane =
          new AdminControlPlane(
              concurrentDb,
              sessions,
              0,
              Map.of("admin", "Adm1n-Strong#2026!LiveGM".toCharArray()),
              true)) {
        String base = "http://127.0.0.1:" + plane.port();
        var loginRes =
            post(
                client,
                base + "/api/login",
                null,
                null,
                form("user", "admin", "password", "Adm1n-Strong#2026!LiveGM"));
        ok(loginRes.statusCode() == 200, "concurrent backup admin login 200");
        String cookie = extractCookie(loginRes);
        String csrf = extractJsonString(loginRes.body(), "csrf");

        var startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
          Callable<HttpResponse<String>> task =
              () -> {
                startGate.await(5, TimeUnit.SECONDS);
                return post(client, base + "/api/gm", cookie, csrf, form("action", "backup"));
              };
          Future<HttpResponse<String>> f1 = pool.submit(task);
          Future<HttpResponse<String>> f2 = pool.submit(task);
          startGate.countDown();
          HttpResponse<String> r1 = f1.get(30, TimeUnit.SECONDS);
          HttpResponse<String> r2 = f2.get(30, TimeUnit.SECONDS);
          ok(
              r1.statusCode() == 200 && r1.body().contains("\"ok\":true"),
              "concurrent ephemeral backup #1 ok got=" + r1.statusCode() + " " + r1.body());
          ok(
              r2.statusCode() == 200 && r2.body().contains("\"ok\":true"),
              "concurrent ephemeral backup #2 ok got=" + r2.statusCode() + " " + r2.body());
          String m1 = extractJsonString(r1.body(), "manifest");
          String m2 = extractJsonString(r2.body(), "manifest");
          ok(
              m1 != null && m2 != null && m1.endsWith(".idx") && m2.endsWith(".idx") && !m1.equals(m2),
              "concurrent ephemeral backups produced two distinct manifests");
        } finally {
          pool.shutdownNow();
        }
        try (var conn = concurrentDb.open()) {
          long reqCount =
              AdminSupport.scalar(
                  conn,
                  "SELECT COUNT(*) FROM p9_admin_audit_log "
                      + "WHERE action='backup_requested' AND target='guardian:ephemeral'");
          long doneCount =
              AdminSupport.scalar(
                  conn, "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action='backup'");
          ok(reqCount == 2 && doneCount == 2, "concurrent ephemeral backups audited 2+2 rows");
          ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after concurrent backups");
        }
      }
    }
  }

  private static void verifyBackupAuditFailClosedZeroDiskSideEffects(
      Path dir, SessionManager sessions) throws Exception {
    Path dbFile = dir.resolve("audit-failclosed-backup.db");
    Path guardDir = dbFile.resolveSibling(dbFile.getFileName() + ".guard");
    var client = HttpClient.newHttpClient();
    try (Database fcDb = new Database(dbFile.toString())) {
      fcDb.applySchema();
      org.jfzr.data.EquipmentMigration.apply(fcDb);
      seedFixture(fcDb);
      try (var plane =
          new AdminControlPlane(
              fcDb,
              sessions,
              0,
              Map.of("admin", "Adm1n-Strong#2026!LiveGM".toCharArray()),
              true)) {
        String base = "http://127.0.0.1:" + plane.port();
        var loginRes =
            post(
                client,
                base + "/api/login",
                null,
                null,
                form("user", "admin", "password", "Adm1n-Strong#2026!LiveGM"));
        ok(loginRes.statusCode() == 200, "fail-closed backup admin login 200");
        String cookie = extractCookie(loginRes);
        String csrf = extractJsonString(loginRes.body(), "csrf");

        // Baseline backup so .guard/ already has an existing .idx file
        var baseRes = post(client, base + "/api/gm", cookie, csrf, form("action", "backup"));
        ok(baseRes.statusCode() == 200, "baseline backup before trigger ok");
        Set<String> idxBefore = listGuardIdxFiles(guardDir);
        ok(idxBefore.size() == 1, "baseline .guard/ has 1 .idx file");

        try (var conn = fcDb.open()) {
          AdminSupport.update(
              conn,
              "CREATE TRIGGER test_fail_backup_requested "
                  + "BEFORE INSERT ON p9_admin_audit_log "
                  + "WHEN NEW.action = 'backup_requested' "
                  + "BEGIN SELECT RAISE(ABORT, 'injected_backup_requested_failure'); END");
        }
        try {
          var failRes = post(client, base + "/api/gm", cookie, csrf, form("action", "backup"));
          ok(
              failRes.statusCode() >= 500,
              "backup fails closed when backup_requested audit fails got=" + failRes.statusCode());
          Set<String> idxAfterFail = listGuardIdxFiles(guardDir);
          ok(
              idxAfterFail.equals(idxBefore),
              "zero disk .idx changes when Phase 1 audit fails before="
                  + idxBefore
                  + " after="
                  + idxAfterFail);
        } finally {
          try (var conn = fcDb.open()) {
            AdminSupport.update(conn, "DROP TRIGGER IF EXISTS test_fail_backup_requested");
          }
        }

        // After removing trigger, normal backup succeeds and writes chained backup_requested + backup
        var recoverRes = post(client, base + "/api/gm", cookie, csrf, form("action", "backup"));
        ok(
            recoverRes.statusCode() == 200 && recoverRes.body().contains("\"ok\":true"),
            "backup recovers after trigger removed got=" + recoverRes.statusCode());
        String recoveredManifest = extractJsonString(recoverRes.body(), "manifest");
        Set<String> idxAfterRecover = listGuardIdxFiles(guardDir);
        ok(
            idxAfterRecover.size() == idxBefore.size() + 1 && idxAfterRecover.contains(recoveredManifest),
            "new .idx manifest written after trigger removed");
        try (var conn = fcDb.open()) {
          var reqRows =
              AdminSupport.rows(
                  conn,
                  "SELECT id,after_json FROM p9_admin_audit_log "
                      + "WHERE action='backup_requested' ORDER BY id DESC LIMIT 1");
          var doneRows =
              AdminSupport.rows(
                  conn,
                  "SELECT id,target,after_json FROM p9_admin_audit_log "
                      + "WHERE action='backup' ORDER BY id DESC LIMIT 1");
          ok(!reqRows.isEmpty() && !doneRows.isEmpty(), "recovered backup wrote both audit rows");
          String reqId = extractJsonString(String.valueOf(reqRows.getFirst().get("after_json")), "requestId");
          String doneReqId = extractJsonString(String.valueOf(doneRows.getFirst().get("after_json")), "requestId");
          long reqIdNum = ((Number) reqRows.getFirst().get("id")).longValue();
          long linkedStartId = extractJsonLong(String.valueOf(doneRows.getFirst().get("after_json")), "startAuditId");
          ok(
              reqId != null
                  && reqId.equals(doneReqId)
                  && reqIdNum == linkedStartId
                  && recoveredManifest.equals(doneRows.getFirst().get("target")),
              "recovered backup_requested and backup records are linked");
          ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after fail-closed recovery");
        }
      }

      // Verify Phase 2 snapshot failure writes backup_failed linked to backup_requested
      SaveGuardianService closedGuard = new SaveGuardianService(fcDb.file(), 5);
      closedGuard.close();
      try (var plane =
          new AdminControlPlane(
              fcDb,
              sessions,
              0,
              Map.of("admin", "Adm1n-Strong#2026!LiveGM".toCharArray()),
              true,
              closedGuard)) {
        String base = "http://127.0.0.1:" + plane.port();
        var loginRes =
            post(
                client,
                base + "/api/login",
                null,
                null,
                form("user", "admin", "password", "Adm1n-Strong#2026!LiveGM"));
        ok(loginRes.statusCode() == 200, "backup_failed admin login 200");
        String cookie = extractCookie(loginRes);
        String csrf = extractJsonString(loginRes.body(), "csrf");
        var snapFailRes = post(client, base + "/api/gm", cookie, csrf, form("action", "backup"));
        ok(snapFailRes.statusCode() >= 500, "closed shared guardian snapshot fails with 500");
        try (var conn = fcDb.open()) {
          var failedRows =
              AdminSupport.rows(
                  conn,
                  "SELECT target,after_json FROM p9_admin_audit_log "
                      + "WHERE action='backup_failed' ORDER BY id DESC LIMIT 1");
          ok(
              !failedRows.isEmpty()
                  && "guardian:shared".equals(failedRows.getFirst().get("target"))
                  && String.valueOf(failedRows.getFirst().get("after_json"))
                      .contains("IllegalStateException"),
              "Phase 2 snapshot failure persisted backup_failed audit");
          ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after backup_failed");
        }
      }
    }
  }

  private static void verifyUnauthFloodDoesNotStarveAuthRbacAudit(
      Path dir, SessionManager sessions) throws Exception {
    Path dbPath = dir.resolve("throttle-tier-isolation.db");
    try (Database isoDb = new Database(dbPath.toString())) {
      isoDb.applySchema();
      org.jfzr.data.EquipmentMigration.apply(isoDb);
      seedFixture(isoDb);
      var secrets =
          Map.of(
              "admin", "Adm1n-Strong#2026!LiveGM".toCharArray(),
              "operator", "Oper-Strong#2026!LiveGM".toCharArray(),
              "viewer", "View-Strong#2026!LiveGM".toCharArray());
      try (var plane = new AdminControlPlane(isoDb, sessions, 0, secrets, true)) {
        String base = "http://127.0.0.1:" + plane.port();
        var opClient = HttpClient.newHttpClient();
        var viewerClient = HttpClient.newHttpClient();
        var unauthClient = HttpClient.newHttpClient();

        var opLogin =
            post(
                opClient,
                base + "/api/login",
                null,
                null,
                form("user", "operator", "password", "Oper-Strong#2026!LiveGM"));
        ok(opLogin.statusCode() == 200, "isolation operator login 200");
        String opCookie = extractCookie(opLogin);
        String opCsrf = extractJsonString(opLogin.body(), "csrf");

        var viewerLogin =
            post(
                viewerClient,
                base + "/api/login",
                null,
                null,
                form("user", "viewer", "password", "View-Strong#2026!LiveGM"));
        ok(viewerLogin.statusCode() == 200, "isolation viewer login 200");
        String vCookie = extractCookie(viewerLogin);
        String vCsrf = extractJsonString(viewerLogin.body(), "csrf");

        // Flood 40 varying-path 401 probes and 40 varying-user login failures from the same IP.
        for (int i = 0; i < 40; i++) {
          var probeRes = get(unauthClient, base + "/api/probe/" + i, null);
          ok(probeRes.statusCode() == 401, "unauth path probe returns 401 at i=" + i);
        }
        for (int i = 0; i < 40; i++) {
          var loginFail =
              post(
                  unauthClient,
                  base + "/api/login",
                  null,
                  null,
                  form("user", "probe_user_" + i, "password", "WrongPassword123!"));
          ok(
              loginFail.statusCode() == 401 || loginFail.statusCode() == 429,
              "unauth login probe returns 401 or 429 at i=" + i + " got=" + loginFail.statusCode());
        }

        // Authenticated RBAC 403 denials must still be persisted without starvation.
        var opRollback =
            post(
                opClient,
                base + "/api/gm",
                opCookie,
                opCsrf,
                form("action", "rollback", "token", "probe_rb_token"));
        ok(opRollback.statusCode() == 403, "operator rollback denied 403 after unauth flood");

        var viewerMail =
            post(
                viewerClient,
                base + "/api/gm",
                vCookie,
                vCsrf,
                form("action", "send_mail", "owner", "10", "title", "probe", "gold", "1"));
        ok(viewerMail.statusCode() == 403, "viewer send_mail denied 403 after unauth flood");

        try (var conn = isoDb.open()) {
          long opRollbackAudited =
              AdminSupport.scalar(
                  conn,
                  "SELECT COUNT(*) FROM p9_admin_audit_log "
                      + "WHERE action='access_denied' AND actor='operator' AND target='rollback:403'");
          ok(
              opRollbackAudited == 1,
              "operator rollback 403 persisted after unauth flood, got=" + opRollbackAudited);

          long viewerMailAudited =
              AdminSupport.scalar(
                  conn,
                  "SELECT COUNT(*) FROM p9_admin_audit_log "
                      + "WHERE action='access_denied' AND actor='viewer' AND target='send_mail:403'");
          ok(
              viewerMailAudited == 1,
              "viewer send_mail 403 persisted after unauth flood, got=" + viewerMailAudited);

          long probeAuthDenied =
              AdminSupport.scalar(
                  conn,
                  "SELECT COUNT(*) FROM p9_admin_audit_log "
                      + "WHERE action='auth_denied' AND target LIKE '/api/probe/%:401'");
          ok(
              probeAuthDenied >= 1 && probeAuthDenied <= 3,
              "40 varying-path unauth probes converged to <= 3 auth_denied rows, got="
                  + probeAuthDenied);

          long login401Denied =
              AdminSupport.scalar(
                  conn,
                  "SELECT COUNT(*) FROM p9_admin_audit_log "
                      + "WHERE action='auth_denied' AND target='login:401'");
          long login429Denied =
              AdminSupport.scalar(
                  conn,
                  "SELECT COUNT(*) FROM p9_admin_audit_log "
                      + "WHERE action='auth_denied' AND target='login:429'");
          ok(
              login401Denied >= 1 && login401Denied <= 3 && login429Denied <= 3,
              "40 varying-user login failures converged to <= 3 per status, 401="
                  + login401Denied
                  + " 429="
                  + login429Denied);
          ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after web flood isolation");
        }

        // In-game tier isolation: unauthorized player flood must not starve registered VIEWER GM denial.
        LiveGmOperator.grantGmRole(isoDb, "low_gm_viewer", "VIEWER", "admin");
        for (int i = 0; i < 25; i++) {
          Session spammer = new Session(sessions.nextId(), null, Stage.GAME);
          spammer.account("unauth_spam_" + i);
          spammer.characterId(1000 + i);
          var res = LiveGmOperator.dispatchInGameGmCommand(spammer, "/gm status");
          ok(
              Boolean.FALSE.equals(res.get("ok")) && "access_denied".equals(res.get("error")),
              "in-game unauthorized player denied at i=" + i);
        }
        Session viewerGm = new Session(sessions.nextId(), null, Stage.GAME);
        viewerGm.account("low_gm_viewer");
        viewerGm.characterId(2000);
        var viewerGmRes = LiveGmOperator.dispatchInGameGmCommand(viewerGm, "/gm status");
        ok(
            Boolean.FALSE.equals(viewerGmRes.get("ok"))
                && "access_denied".equals(viewerGmRes.get("error")),
            "in-game VIEWER GM denied on /gm status");
        try (var conn = isoDb.open()) {
          long viewerGmAudited =
              AdminSupport.scalar(
                  conn,
                  "SELECT COUNT(*) FROM p9_admin_audit_log "
                      + "WHERE action='gm_denied' AND actor='low_gm_viewer'");
          ok(
              viewerGmAudited == 1,
              "in-game VIEWER GM denial persisted despite unauthorized flood, got="
                  + viewerGmAudited);
          ok(LiveGmOperator.verifyAuditChain(conn), "audit chain valid after in-game flood isolation");
        }
      }
    }
  }

  private static HttpResponse<String> postLauncher(
      HttpClient httpClient, String url, String controlKey, String origin, String body)
      throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create(url))
            .header("Content-Type", "application/x-www-form-urlencoded");
    if (controlKey != null) {
      builder.header("X-JFZR-Control", controlKey);
    }
    if (origin != null) {
      builder.header("Origin", origin);
    }
    return httpClient.send(
        builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private static String buildSaltedSha256(String password) throws Exception {
    byte[] salt = "launcher-test-salt".getBytes(StandardCharsets.UTF_8);
    var sha = java.security.MessageDigest.getInstance("SHA-256");
    sha.update(salt);
    sha.update(password.getBytes(StandardCharsets.UTF_8));
    return "sha256$"
        + Base64.getEncoder().encodeToString(salt)
        + "$"
        + HexFormat.of().formatHex(sha.digest());
  }

  @SuppressWarnings("unchecked")
  private static Map<String, ?> inspectLauncherMap(LauncherApi launcher, String fieldName)
      throws Exception {
    var field = LauncherApi.class.getDeclaredField(fieldName);
    field.setAccessible(true);
    return (Map<String, ?>) field.get(launcher);
  }

  private static void verifyLauncherFairPlayBanSingleActiveAndLogout(Path dir) throws Exception {
    Path dbFile = dir.resolve("launcher-fairplay-ban.db");
    Path keyFile = dir.resolve("launcher-test.key");
    String controlKey = "0123456789abcdef0123456789abcdef0123456789abcdef";
    Files.writeString(keyFile, controlKey, StandardCharsets.UTF_8);

    int port;
    try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      port = ss.getLocalPort();
    }

    String prevKey = System.getProperty("jfzr.launcher.key");
    String prevPort = System.getProperty("jfzr.launcher.port");
    String prevEnabled = System.getProperty("jfzr.launcher.enabled");
    System.setProperty("jfzr.launcher.key", keyFile.toString());
    System.setProperty("jfzr.launcher.port", Integer.toString(port));
    System.setProperty("jfzr.launcher.enabled", "true");

    GameContext ctx = null;
    try (Database launcherDb = new Database(dbFile.toString())) {
      launcherDb.applySchema();
      ServerConfig config = ServerConfig.load();
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      ctx = ctor.newInstance(config, launcherDb);

      try (LauncherApi launcher = new LauncherApi(ctx)) {
        String base = "http://127.0.0.1:" + port;
        var client = HttpClient.newHttpClient();
        var sessionsMap = inspectLauncherMap(launcher, "sessions");
        var ticketsMap = inspectLauncherMap(launcher, "tickets");
        var localLaunchesMap = inspectLauncherMap(launcher, "localLaunches");

        // 1a. FairPlayBanStore.ban() revokes active 24h session & ticket while account.banned stays 0
        ok(
            postLauncher(
                        client,
                        base + "/api/register",
                        controlKey,
                        null,
                        form("account", "launcher_ban_user", "password", "Pass#2026"))
                    .statusCode()
                == 200,
            "launcher_ban_user register 200");
        var loginBanUser =
            postLauncher(
                client,
                base + "/api/login",
                controlKey,
                null,
                form("account", "launcher_ban_user", "password", "Pass#2026"));
        ok(loginBanUser.statusCode() == 200, "launcher_ban_user login 200");
        String banSession = extractJsonString(loginBanUser.body(), "session");
        ok(banSession != null && sessionsMap.containsKey(banSession), "banSession stored in memory");

        var ticketBeforeBan =
            postLauncher(
                client, base + "/api/ticket", controlKey, null, form("session", banSession));
        ok(ticketBeforeBan.statusCode() == 200, "ticket issued before FairPlay ban");
        String banTicket = extractJsonString(ticketBeforeBan.body(), "ticket");
        ok(banTicket != null && ticketsMap.containsKey(banTicket), "banTicket stored in memory");

        try (var conn = launcherDb.open()) {
          FairPlayBanStore.ban(
              conn, "ACCOUNT", "launcher_ban_user", 3600, "fairplay_launcher_gap", "gm");
          ok(
              AdminSupport.scalar(
                      conn, "SELECT banned FROM account WHERE LOWER(login)='launcher_ban_user'")
                  == 0,
              "account.banned remains 0 after FairPlayBanStore.ban");
        }

        ok(!sessionsMap.containsKey(banSession), "FairPlay ban listener evicted session");
        ok(!ticketsMap.containsKey(banTicket), "FairPlay ban listener evicted ticket");
        ok(
            !localLaunchesMap.containsKey("launcher_ban_user"),
            "FairPlay ban listener evicted localLaunches");
        var ticketAfterBan =
            postLauncher(
                client, base + "/api/ticket", controlKey, null, form("session", banSession));
        ok(ticketAfterBan.statusCode() == 401, "/api/ticket returns 401 after FairPlay ban");
        ok(
            !LauncherApi.accept("launcher_ban_user", banTicket),
            "LauncherApi.accept rejects ticket after FairPlay ban");

        // 1b. Direct p9_fairplay_bans SQL insert (without callback) caught by accountsEnabled()
        ok(
            postLauncher(
                        client,
                        base + "/api/register",
                        controlKey,
                        null,
                        form("account", "launcher_sql_ban", "password", "Pass#2026"))
                    .statusCode()
                == 200,
            "launcher_sql_ban register 200");
        var loginSqlBan =
            postLauncher(
                client,
                base + "/api/login",
                controlKey,
                null,
                form("account", "launcher_sql_ban", "password", "Pass#2026"));
        ok(loginSqlBan.statusCode() == 200, "launcher_sql_ban login 200");
        String sqlBanSession = extractJsonString(loginSqlBan.body(), "session");
        var ticketSqlBefore =
            postLauncher(
                client, base + "/api/ticket", controlKey, null, form("session", sqlBanSession));
        ok(ticketSqlBefore.statusCode() == 200, "launcher_sql_ban ticket issued before SQL ban");
        String sqlBanTicket = extractJsonString(ticketSqlBefore.body(), "ticket");

        try (var conn = launcherDb.open()) {
          AdminSupport.update(
              conn,
              "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active) "
                  + "VALUES(1,0,'ACCOUNT','launcher_sql_ban','direct_sql_ban','gm',1)");
        }
        ok(sessionsMap.containsKey(sqlBanSession), "session still present before accountsEnabled check");
        var ticketSqlAfter =
            postLauncher(
                client, base + "/api/ticket", controlKey, null, form("session", sqlBanSession));
        ok(ticketSqlAfter.statusCode() == 401, "/api/ticket returns 401 on direct p9_fairplay_bans row");
        ok(
            !sessionsMap.containsKey(sqlBanSession) && !ticketsMap.containsKey(sqlBanTicket),
            "accountsEnabled evicted session and ticket on FairPlay ban");
        ok(
            !LauncherApi.accept("launcher_sql_ban", sqlBanTicket),
            "LauncherApi.accept returns false for direct p9_fairplay_bans row");

        // 1c. LauncherApi.accept() directly rejects & evicts when p9_fairplay_bans row appears post-ticket
        ok(
            postLauncher(
                        client,
                        base + "/api/register",
                        controlKey,
                        null,
                        form("account", "launcher_accept_ban", "password", "Pass#2026"))
                    .statusCode()
                == 200,
            "launcher_accept_ban register 200");
        var loginAcceptBan =
            postLauncher(
                client,
                base + "/api/login",
                controlKey,
                null,
                form("account", "launcher_accept_ban", "password", "Pass#2026"));
        String acceptBanSession = extractJsonString(loginAcceptBan.body(), "session");
        String acceptBanTicket =
            extractJsonString(
                postLauncher(
                        client,
                        base + "/api/ticket",
                        controlKey,
                        null,
                        form("session", acceptBanSession))
                    .body(),
                "ticket");
        try (var conn = launcherDb.open()) {
          AdminSupport.update(
              conn,
              "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active) "
                  + "VALUES(1,0,'ACCOUNT','launcher_accept_ban','direct_accept_ban','gm',1)");
        }
        ok(
            !LauncherApi.accept("launcher_accept_ban", acceptBanTicket),
            "LauncherApi.accept returns false when p9_fairplay_bans active");
        ok(
            !sessionsMap.containsKey(acceptBanSession),
            "LauncherApi.accept evicted active session on FairPlay ban");

        // 2. Single account 5000 consecutive /api/login calls occupy exactly 1 session slot
        try (var conn = launcherDb.open()) {
          AdminSupport.update(
              conn,
              "INSERT INTO account(login,password_hash,publisher) VALUES(?,?,'tencent')",
              "launcher_flood",
              buildSaltedSha256("FloodPass#2026"));
        }
        int totalLogins = 5000;
        int workers = 4;
        ExecutorService loginPool = Executors.newFixedThreadPool(workers);
        try {
          List<Future<?>> futures = new ArrayList<>();
          int perWorker = (totalLogins - 2) / workers;
          for (int w = 0; w < workers; w++) {
            final int workerId = w;
            final int count =
                (w == workers - 1) ? (totalLogins - 2 - perWorker * (workers - 1)) : perWorker;
            futures.add(
                loginPool.submit(
                    () -> {
                      var workerClient = HttpClient.newHttpClient();
                      for (int i = 0; i < count; i++) {
                        String acctName =
                            ((i + workerId) % 2 == 0) ? "launcher_flood" : "Launcher_Flood";
                        var res =
                            postLauncher(
                                workerClient,
                                base + "/api/login",
                                controlKey,
                                null,
                                form("account", acctName, "password", "FloodPass#2026"));
                        if (res.statusCode() != 200) {
                          throw new AssertionError(
                              "5000-login failed worker="
                                  + workerId
                                  + " i="
                                  + i
                                  + " status="
                                  + res.statusCode());
                        }
                      }
                      return null;
                    }));
          }
          for (Future<?> f : futures) {
            f.get();
          }
        } finally {
          loginPool.shutdownNow();
        }
        var penultimateLogin =
            postLauncher(
                client,
                base + "/api/login",
                controlKey,
                null,
                form("account", "launcher_flood", "password", "FloodPass#2026"));
        ok(penultimateLogin.statusCode() == 200, "4999th login returns 200");
        String previousSession = extractJsonString(penultimateLogin.body(), "session");
        var finalLogin =
            postLauncher(
                client,
                base + "/api/login",
                controlKey,
                null,
                form("account", "Launcher_Flood", "password", "FloodPass#2026"));
        ok(finalLogin.statusCode() == 200, "5000th login returns 200");
        String latestSession = extractJsonString(finalLogin.body(), "session");
        ok(sessionsMap.size() == 1, "5000 logins for one account occupy exactly 1 session slot");
        ok(
            previousSession != null
                && postLauncher(
                            client,
                            base + "/api/ticket",
                            controlKey,
                            null,
                            form("session", previousSession))
                        .statusCode()
                    == 401,
            "previous replaced session rejected with 401");
        ok(
            latestSession != null
                && postLauncher(
                            client,
                            base + "/api/ticket",
                            controlKey,
                            null,
                            form("session", latestSession))
                        .statusCode()
                    == 200,
            "latest session succeeds with 200");

        // Second account still logs in and issues ticket normally
        ok(
            postLauncher(
                        client,
                        base + "/api/register",
                        controlKey,
                        null,
                        form("account", "launcher_second", "password", "Second#2026"))
                    .statusCode()
                == 200,
            "launcher_second register 200");
        var secondLogin =
            postLauncher(
                client,
                base + "/api/login",
                controlKey,
                null,
                form("account", "launcher_second", "password", "Second#2026"));
        ok(secondLogin.statusCode() == 200, "launcher_second login 200");
        String secondSession = extractJsonString(secondLogin.body(), "session");
        var secondTicketRes =
            postLauncher(
                client, base + "/api/ticket", controlKey, null, form("session", secondSession));
        ok(secondTicketRes.statusCode() == 200, "launcher_second ticket 200");
        String secondTicket = extractJsonString(secondTicketRes.body(), "ticket");
        ok(sessionsMap.size() == 2, "two active accounts occupy 2 session slots");

        // 3. /api/logout security guards, idempotency, and credential revocation
        ok(
            postLauncher(
                        client,
                        base + "/api/logout",
                        "wrong-control-key",
                        null,
                        form("session", secondSession))
                    .statusCode()
                == 403,
            "/api/logout rejects invalid X-JFZR-Control with 403");
        ok(
            postLauncher(
                        client,
                        base + "/api/logout",
                        controlKey,
                        "https://evil.example",
                        form("session", secondSession))
                    .statusCode()
                == 403,
            "/api/logout rejects Origin header with 403");
        var logoutRes =
            postLauncher(
                client, base + "/api/logout", controlKey, null, form("session", secondSession));
        ok(logoutRes.statusCode() == 200, "/api/logout returns 200");
        var logoutAgain =
            postLauncher(
                client, base + "/api/logout", controlKey, null, form("session", secondSession));
        ok(logoutAgain.statusCode() == 200, "repeated /api/logout is idempotent 200");
        ok(
            !sessionsMap.containsKey(secondSession) && !ticketsMap.containsKey(secondTicket),
            "/api/logout removed session and associated ticket");
        ok(
            postLauncher(
                        client,
                        base + "/api/ticket",
                        controlKey,
                        null,
                        form("session", secondSession))
                    .statusCode()
                == 401,
            "/api/ticket returns 401 after /api/logout");
        ok(
            !LauncherApi.accept("launcher_second", secondTicket),
            "LauncherApi.accept rejects ticket after /api/logout");
      }
    } finally {
      if (ctx != null) {
        ctx.close();
      }
      restoreProperty("jfzr.launcher.key", prevKey);
      restoreProperty("jfzr.launcher.port", prevPort);
      restoreProperty("jfzr.launcher.enabled", prevEnabled);
    }
  }

  private static void verifyProtectedBanIssuerOverwriteGuard(Path dir, SessionManager sessions)
      throws Exception {
    Path guardDbPath = dir.resolve("protected-ban-issuer-guard.db");
    try (Database db = new Database(guardDbPath.toString())) {
      db.applySchema();
      org.jfzr.data.EquipmentMigration.apply(db);
      seedFixture(db);
      LiveGmOperator.grantGmRole(db, "peer_gm", "GM_OPERATOR", "admin");

      var secrets =
          Map.of(
              "admin", "Adm1n-Strong#2026!LiveGM".toCharArray(),
              "operator", "Oper-Strong#2026!LiveGM".toCharArray());
      try (var plane = new AdminControlPlane(db, sessions, 0, secrets, true)) {
        String base = "http://127.0.0.1:" + plane.port();
        var adminClient = HttpClient.newHttpClient();
        var opClient = HttpClient.newHttpClient();

        var adminLogin =
            post(
                adminClient,
                base + "/api/login",
                null,
                null,
                form("user", "admin", "password", "Adm1n-Strong#2026!LiveGM"));
        ok(adminLogin.statusCode() == 200, "受保护签发者回归：admin 登录 200");
        String aCookie = extractCookie(adminLogin);
        String aCsrf = extractJsonString(adminLogin.body(), "csrf");

        var opLogin =
            post(
                opClient,
                base + "/api/login",
                null,
                null,
                form("user", "operator", "password", "Oper-Strong#2026!LiveGM"));
        ok(opLogin.statusCode() == 200, "受保护签发者回归：operator 登录 200");
        String opCookie = extractCookie(opLogin);
        String opCsrf = extractJsonString(opLogin.body(), "csrf");

        // 1. SUPER_ADMIN 限时封禁账号 -> GM_OPERATOR 用大小写变体延长/永封必须 403，且不踢线、不覆写 actor
        var adminAccBan =
            post(
                adminClient,
                base + "/api/gm",
                aCookie,
                aCsrf,
                form(
                    "action", "ban",
                    "target_type", "ACCOUNT",
                    "target_value", "player1",
                    "duration", "600",
                    "reason", "sa_timed_account"));
        ok(adminAccBan.statusCode() == 200, "SUPER_ADMIN 限时封禁 player1 200");
        long saAccBanId = extractJsonLong(adminAccBan.body(), "banId");
        long saAccExpires;
        try (var conn = db.open()) {
          var row =
              AdminSupport.rows(
                      conn, "SELECT actor, reason, expires_at FROM p9_fairplay_bans WHERE id=?", saAccBanId)
                  .getFirst();
          saAccExpires = ((Number) row.get("expires_at")).longValue();
          var createAudit =
              AdminSupport.rows(
                      conn,
                      "SELECT before_json FROM p9_admin_audit_log WHERE action='ban' AND target='ACCOUNT:player1' ORDER BY id DESC LIMIT 1")
                  .getFirst();
          ok(
              String.valueOf(createAudit.get("before_json")).contains("\"active\":0"),
              "首次新建封禁审计 before 摘要应为 active=0");
        }

        // 挂一个模拟在线会话，确认被 403 拒绝时不会触发多余踢线
        var victimChannel = new EmbeddedChannel();
        var victimSession = new Session(sessions.nextId(), victimChannel, Stage.GAME);
        victimSession.account("player1");
        sessions.add(victimSession);
        try {
          long deniedBefore = countAuditByAction(db, "ban_denied");
          var opExtendAcc =
              post(
                  opClient,
                  base + "/api/gm",
                  opCookie,
                  opCsrf,
                  form(
                      "action", "ban",
                      "target_type", "ACCOUNT",
                      "target_value", "Player1",
                      "duration", "7200",
                      "reason", "op_overwrite_attempt"));
          ok(opExtendAcc.statusCode() == 403, "GM_OPERATOR 延长 SUPER_ADMIN 账号封禁（大小写变体）必须 403");
          var opPermAcc =
              post(
                  opClient,
                  base + "/api/gm",
                  opCookie,
                  opCsrf,
                  form(
                      "action", "ban",
                      "target_type", "ACCOUNT",
                      "target_value", "PLAYER1",
                      "duration", "0",
                      "reason", "op_perm_overwrite_attempt"));
          ok(opPermAcc.statusCode() == 403, "GM_OPERATOR 永封覆盖 SUPER_ADMIN 账号封禁必须 403");
          ok(!victimSession.isRevoked() && victimChannel.isOpen(), "被拒绝覆写封禁不应触发多余踢线");

          // 验证重复拒绝受到节流保护，不产生无节流写库放大
          for (int i = 0; i < 15; i++) {
            var repeat =
                post(
                    opClient,
                    base + "/api/gm",
                    opCookie,
                    opCsrf,
                    form(
                        "action", "ban",
                        "target_type", "ACCOUNT",
                        "target_value", "Player1",
                        "duration", "9000",
                        "reason", "throttle_probe_" + i));
            ok(repeat.statusCode() == 403, "重复覆盖尝试必须 403 i=" + i);
          }
          long deniedDelta = countAuditByAction(db, "ban_denied") - deniedBefore;
          ok(
              deniedDelta >= 1 && deniedDelta <= 6,
              "重复受保护签发者拒绝审计应受节流保护，delta=" + deniedDelta);

          try (var conn = db.open()) {
            var row =
                AdminSupport.rows(
                        conn,
                        "SELECT actor, reason, expires_at, active FROM p9_fairplay_bans WHERE id=?",
                        saAccBanId)
                    .getFirst();
            ok(
                "admin".equals(row.get("actor"))
                    && "sa_timed_account".equals(row.get("reason"))
                    && ((Number) row.get("expires_at")).longValue() == saAccExpires
                    && ((Number) row.get("active")).intValue() == 1,
                "SUPER_ADMIN 账号封禁记录 actor/reason/expires_at 保持不变");
            var deniedAudit =
                AdminSupport.rows(
                        conn,
                        "SELECT before_json, after_json FROM p9_admin_audit_log "
                            + "WHERE action='ban_denied' AND actor='operator' ORDER BY id DESC LIMIT 1")
                    .getFirst();
            String afterJson = String.valueOf(deniedAudit.get("after_json"));
            String beforeJson = String.valueOf(deniedAudit.get("before_json"));
            ok(
                afterJson.contains("protected_ban_issuer") && afterJson.contains("\"issuer\":\"admin\""),
                "ban_denied 审计必须记录 protected_ban_issuer 与原 issuer=admin");
            ok(
                beforeJson.contains("\"active\":1") && beforeJson.contains("\"banId\":" + saAccBanId),
                "ban_denied 审计 before 摘要应记录原活动封禁");
          }
        } finally {
          sessions.remove(victimSession);
          victimChannel.finishAndReleaseAll();
        }
        var opUnbanAcc =
            post(
                opClient,
                base + "/api/gm",
                opCookie,
                opCsrf,
                form("action", "unban", "ban_id", Long.toString(saAccBanId)));
        ok(opUnbanAcc.statusCode() == 403, "GM_OPERATOR 随后解封 SUPER_ADMIN 账号封禁仍必须 403");

        // 2. fairplay-engine 1800 秒自动封禁 -> GM_OPERATOR 延长与永封均返回 403，随后 unban 仍返回 403
        long fpBanId;
        long fpExpires;
        try (var conn = db.open()) {
          fpBanId =
              FairPlayBanStore.ban(
                  conn, "ACCOUNT", "fp_auto_target", 1800, "fairplay:SPEED score=88.0", "fairplay-engine");
          fpExpires =
              ((Number)
                      AdminSupport.rows(
                              conn, "SELECT expires_at FROM p9_fairplay_bans WHERE id=?", fpBanId)
                          .getFirst()
                          .get("expires_at"))
                  .longValue();
        }
        var opExtendFp =
            post(
                opClient,
                base + "/api/gm",
                opCookie,
                opCsrf,
                form(
                    "action", "ban",
                    "target_type", "ACCOUNT",
                    "target_value", "FP_AUTO_TARGET",
                    "duration", "3600",
                    "reason", "op_hijack_fp"));
        ok(opExtendFp.statusCode() == 403, "GM_OPERATOR 延长 fairplay-engine 1800s 封禁必须 403");
        var opPermFp =
            post(
                opClient,
                base + "/api/gm",
                opCookie,
                opCsrf,
                form(
                    "action", "ban",
                    "target_type", "ACCOUNT",
                    "target_value", "fp_auto_target",
                    "duration", "0",
                    "reason", "op_hijack_fp_perm"));
        ok(opPermFp.statusCode() == 403, "GM_OPERATOR 永封覆盖 fairplay-engine 封禁必须 403");
        try (var conn = db.open()) {
          var row =
              AdminSupport.rows(
                      conn, "SELECT actor, reason, expires_at FROM p9_fairplay_bans WHERE id=?", fpBanId)
                  .getFirst();
          ok(
              "fairplay-engine".equals(row.get("actor"))
                  && "fairplay:SPEED score=88.0".equals(row.get("reason"))
                  && ((Number) row.get("expires_at")).longValue() == fpExpires,
              "fairplay-engine 封禁记录 actor/reason/expires_at 保持不变");
        }
        var opUnbanFp =
            post(
                opClient,
                base + "/api/gm",
                opCookie,
                opCsrf,
                form("action", "unban", "ban_id", Long.toString(fpBanId)));
        ok(opUnbanFp.statusCode() == 403, "GM_OPERATOR 随后解封 fairplay-engine 封禁仍必须 403");

        // 3. IP 等价形式（IPv4 <-> ::ffff:IPv4 及 IPv6 压缩 <-> 展开）与 CHARACTER 目标保护
        var adminIpv4Ban =
            post(
                adminClient,
                base + "/api/gm",
                aCookie,
                aCsrf,
                form(
                    "action", "ban",
                    "target_type", "IP",
                    "target_value", "198.51.100.77",
                    "duration", "600",
                    "reason", "sa_ipv4_ban"));
        ok(adminIpv4Ban.statusCode() == 200, "SUPER_ADMIN 封禁 IPv4 200");
        long saIpv4BanId = extractJsonLong(adminIpv4Ban.body(), "banId");
        var opMappedIpv4 =
            post(
                opClient,
                base + "/api/gm",
                opCookie,
                opCsrf,
                form(
                    "action", "ban",
                    "target_type", "IP",
                    "target_value", "::ffff:198.51.100.77",
                    "duration", "0",
                    "reason", "op_mapped_ipv4"));
        ok(opMappedIpv4.statusCode() == 403, "GM_OPERATOR 使用 ::ffff:IPv4 覆盖 SUPER_ADMIN IPv4 封禁必须 403");
        ok(
            post(
                        opClient,
                        base + "/api/gm",
                        opCookie,
                        opCsrf,
                        form("action", "unban", "ban_id", Long.toString(saIpv4BanId)))
                    .statusCode()
                == 403,
            "GM_OPERATOR 随后解封 IPv4 封禁仍必须 403");

        var adminIpv6Ban =
            post(
                adminClient,
                base + "/api/gm",
                aCookie,
                aCsrf,
                form(
                    "action", "ban",
                    "target_type", "IP",
                    "target_value", "2001:db8::77",
                    "duration", "600",
                    "reason", "sa_ipv6_ban"));
        ok(adminIpv6Ban.statusCode() == 200, "SUPER_ADMIN 封禁 IPv6 200");
        long saIpv6BanId = extractJsonLong(adminIpv6Ban.body(), "banId");
        var opExpandedIpv6 =
            post(
                opClient,
                base + "/api/gm",
                opCookie,
                opCsrf,
                form(
                    "action", "ban",
                    "target_type", "IP",
                    "target_value", "2001:0db8:0000:0000:0000:0000:0000:0077",
                    "duration", "3600",
                    "reason", "op_expanded_ipv6"));
        ok(opExpandedIpv6.statusCode() == 403, "GM_OPERATOR 使用展开 IPv6 覆盖 SUPER_ADMIN IPv6 封禁必须 403");
        ok(
            post(
                        opClient,
                        base + "/api/gm",
                        opCookie,
                        opCsrf,
                        form("action", "unban", "ban_id", Long.toString(saIpv6BanId)))
                    .statusCode()
                == 403,
            "GM_OPERATOR 随后解封 IPv6 封禁仍必须 403");

        var adminCharBan =
            post(
                adminClient,
                base + "/api/gm",
                aCookie,
                aCsrf,
                form(
                    "action", "ban",
                    "target_type", "CHARACTER",
                    "target_value", "20",
                    "duration", "600",
                    "reason", "sa_char_ban"));
        ok(adminCharBan.statusCode() == 200, "SUPER_ADMIN 封禁角色 20 200");
        var opExtendChar =
            post(
                opClient,
                base + "/api/gm",
                opCookie,
                opCsrf,
                form(
                    "action", "ban",
                    "target_type", "CHARACTER",
                    "target_value", "20",
                    "duration", "0",
                    "reason", "op_char_override"));
        ok(opExtendChar.statusCode() == 403, "GM_OPERATOR 覆盖 SUPER_ADMIN 角色封禁必须 403");

        // 4. GM_OPERATOR 延长自身签发的限时封禁正常放行，且 ban 审计 before 摘要准确
        var opOwnBan =
            post(
                opClient,
                base + "/api/gm",
                opCookie,
                opCsrf,
                form(
                    "action", "ban",
                    "target_type", "ACCOUNT",
                    "target_value", "player2",
                    "duration", "600",
                    "reason", "op_initial_ban"));
        ok(opOwnBan.statusCode() == 200, "GM_OPERATOR 首次封禁 player2 200");
        long opOwnBanId = extractJsonLong(opOwnBan.body(), "banId");
        long opOwnInitialExpires;
        try (var conn = db.open()) {
          opOwnInitialExpires =
              ((Number)
                      AdminSupport.rows(
                              conn, "SELECT expires_at FROM p9_fairplay_bans WHERE id=?", opOwnBanId)
                          .getFirst()
                          .get("expires_at"))
                  .longValue();
        }
        var opExtendOwn =
            post(
                opClient,
                base + "/api/gm",
                opCookie,
                opCsrf,
                form(
                    "action", "ban",
                    "target_type", "ACCOUNT",
                    "target_value", "player2",
                    "duration", "3600",
                    "reason", "op_extended_ban"));
        ok(opExtendOwn.statusCode() == 200, "GM_OPERATOR 延长自身签发封禁 200");
        ok(extractJsonLong(opExtendOwn.body(), "banId") == opOwnBanId, "延长自身封禁复用原 banId");
        try (var conn = db.open()) {
          var auditRow =
              AdminSupport.rows(
                      conn,
                      "SELECT before_json FROM p9_admin_audit_log "
                          + "WHERE action='ban' AND actor='operator' AND target='ACCOUNT:player2' ORDER BY id DESC LIMIT 1")
                  .getFirst();
          String beforeJson = String.valueOf(auditRow.get("before_json"));
          ok(
              beforeJson.contains("\"active\":1")
                  && beforeJson.contains("\"banId\":" + opOwnBanId)
                  && beforeJson.contains("\"actor\":\"operator\"")
                  && beforeJson.contains("\"expiresAt\":" + opOwnInitialExpires),
              "GM_OPERATOR 延长自身封禁审计 before 摘要准确: " + beforeJson);
        }

        // 5. SUPER_ADMIN 覆盖 GM_OPERATOR 与 fairplay-engine 封禁均正常放行，且 before 摘要准确
        var saOverrideOp =
            post(
                adminClient,
                base + "/api/gm",
                aCookie,
                aCsrf,
                form(
                    "action", "ban",
                    "target_type", "ACCOUNT",
                    "target_value", "player2",
                    "duration", "0",
                    "reason", "sa_escalate_op"));
        ok(saOverrideOp.statusCode() == 200, "SUPER_ADMIN 升级 GM_OPERATOR 封禁 200");
        try (var conn = db.open()) {
          var row =
              AdminSupport.rows(
                      conn, "SELECT actor, expires_at FROM p9_fairplay_bans WHERE id=?", opOwnBanId)
                  .getFirst();
          ok(
              "admin".equals(row.get("actor")) && ((Number) row.get("expires_at")).longValue() == 0L,
              "SUPER_ADMIN 升级后 actor=admin 且 expires_at=0");
          var auditRow =
              AdminSupport.rows(
                      conn,
                      "SELECT before_json FROM p9_admin_audit_log "
                          + "WHERE action='ban' AND actor='admin' AND target='ACCOUNT:player2' ORDER BY id DESC LIMIT 1")
                  .getFirst();
          String beforeJson = String.valueOf(auditRow.get("before_json"));
          ok(
              beforeJson.contains("\"active\":1")
                  && beforeJson.contains("\"banId\":" + opOwnBanId)
                  && beforeJson.contains("\"actor\":\"operator\""),
              "SUPER_ADMIN 覆盖 GM_OPERATOR 封禁审计 before 摘要准确: " + beforeJson);
        }

        var saOverrideFp =
            post(
                adminClient,
                base + "/api/gm",
                aCookie,
                aCsrf,
                form(
                    "action", "ban",
                    "target_type", "ACCOUNT",
                    "target_value", "fp_auto_target",
                    "duration", "0",
                    "reason", "sa_escalate_fp"));
        ok(saOverrideFp.statusCode() == 200, "SUPER_ADMIN 升级 fairplay-engine 封禁 200");
        try (var conn = db.open()) {
          var row =
              AdminSupport.rows(
                      conn, "SELECT actor, expires_at FROM p9_fairplay_bans WHERE id=?", fpBanId)
                  .getFirst();
          ok(
              "admin".equals(row.get("actor")) && ((Number) row.get("expires_at")).longValue() == 0L,
              "SUPER_ADMIN 升级 fairplay-engine 后 actor=admin 且 expires_at=0");
          var auditRow =
              AdminSupport.rows(
                      conn,
                      "SELECT before_json FROM p9_admin_audit_log "
                          + "WHERE action='ban' AND actor='admin' AND target='ACCOUNT:fp_auto_target' ORDER BY id DESC LIMIT 1")
                  .getFirst();
          String beforeJson = String.valueOf(auditRow.get("before_json"));
          ok(
              beforeJson.contains("\"active\":1")
                  && beforeJson.contains("\"banId\":" + fpBanId)
                  && beforeJson.contains("\"actor\":\"fairplay-engine\"")
                  && beforeJson.contains("\"expiresAt\":" + fpExpires),
              "SUPER_ADMIN 覆盖 fairplay-engine 封禁审计 before 摘要准确: " + beforeJson);
          ok(LiveGmOperator.verifyAuditChain(conn), "受保护签发者回归测试后审计链完整有效");
        }
      }
    }
  }

  private static void restoreProperty(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);

    }
  }
}
