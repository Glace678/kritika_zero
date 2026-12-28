import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.jfzr.admin.*;
import org.jfzr.data.Database;
import org.jfzr.fairplay.*;
import org.jfzr.session.SessionManager;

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

        verifyViewerWriteDenied(viewerClient, base);
        verifyMissingCsrf(adminClient, base, aCookie);
        verifyRates(db, adminClient, base, aCookie, csrf);
        String charRb = verifyCharacterEdit(db, adminClient, base, aCookie, csrf);
        verifyCharacterRollback(db, adminClient, base, aCookie, csrf, charRb);

        verifyMailLifecycle(adminClient, base, aCookie, csrf);
        verifyMuteAndBroadcast(db, adminClient, base, aCookie, csrf);
        verifyTemporaryBanLifecycle(db, adminClient, base, aCookie, csrf);
        verifyAutomaticSuspension(db, sessions);
        verifyCrossRoomRiskRegistryAndEpoch(db, sessions, dir);
        verifySaveBackup(adminClient, base, aCookie, csrf);
        verifyHealthAndAudit(db, adminClient, base, aCookie);
      }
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
    }
  }

  private static void verifyViewerWriteDenied(HttpClient viewerClient, String base)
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

  private static void verifyMailLifecycle(
      HttpClient adminClient, String base, String aCookie, String csrf) throws Exception {
    // 6. Live GM mail send (single & broadcast all) + recall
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
    var mailView = get(adminClient, base + "/api/view?view=mail&owner=10", aCookie);
    ok(
        mailView.statusCode() == 200 && mailView.body().contains("Event_Bind_EnhanceStone"),
        "mail query visible");
    long mailId = extractJsonLong(mailView.body(), "id");
    var recallRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "recall_mail", "mail_id", Long.toString(mailId)));
    ok(recallRes.statusCode() == 200, "unclaimed mail recalled");

    var allMailRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "send_mail", "owner", "0", "title", "全服补偿", "gold", "8888"));
    ok(
        allMailRes.statusCode() == 200 && allMailRes.body().contains("\"sentCount\":2"),
        "broadcast mail to all 2 chars");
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
    var bcRes =
        post(
            adminClient,
            base + "/api/gm",
            aCookie,
            csrf,
            form("action", "broadcast", "message", "服务器将在 5 分钟后维护"));
    ok(bcRes.statusCode() == 200, "broadcast ok");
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
    // Auto-suspend enforcement from FairPlayEnforcementEngine decision
    var fp = new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
    var hardSig = CombatConsistencyValidator.damage(50000, 1000); // hard 50x spike -> AUTO_SUSPEND
    var dec = fp.assess(20, 5000, hardSig);
    ok(
        dec.grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND,
        "hard damage triggers AUTO_SUSPEND");
    long autoBanId =
        FairPlayBanStore.enforceDecision(db, sessions, dec, "player2", "10.0.0.5", true);
    ok(autoBanId > 0, "auto-suspend persisted ban");
    ok(
        FairPlayBanStore.isBanned(db, "player2", 20, "10.0.0.5"),
        "auto-suspended player2 blocked at login");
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

  private static void verifyHealthAndAudit(
      Database db, HttpClient adminClient, String base, String aCookie) throws Exception {
    // 10. Windows RSS != -1 & Persistent SHA-256 Audit Chain intact
    var liveView = get(adminClient, base + "/api/view?view=live", aCookie);
    ok(
        liveView.statusCode() == 200 && !liveView.body().contains("\"rssMiB\":-1"),
        "RSS reported on Windows");
    try (var connection2 = db.open()) {
      ok(FairPlayEnforcementEngine.verifyJournal(connection2), "fairplay evidence chain valid");
    }
    var auditView = get(adminClient, base + "/api/view?view=audit", aCookie);
    ok(
        auditView.statusCode() == 200 && auditView.body().contains("rollback"),
        "persistent audit log returned");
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
}
