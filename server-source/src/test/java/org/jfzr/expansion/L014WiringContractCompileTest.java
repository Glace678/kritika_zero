// 【模块职责】编译级与运行级契约单测，验证 L014AdminBridgeAdapter 与 L014GameHostAdapter 与现网宿主的签名、鉴权、JSON 序列化及毫秒时间戳契约。
// 【上游入口与下游输出】独立 main 测试入口，操作 /tmp 隔离 SQLite 库，校验 AdminSupport.json 输出、VIEWER/只读拦截、举报毫秒冷却与门面方法签名。
// 【线程模型与不变量】单线程确定性断言；不触碰任何存量生产数据库，覆盖正向与安全负向边界。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L014 适配门面或宿主契约后须运行本单测并保持 100% 通过。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.jfzr.admin.AdminSupport;
import org.jfzr.data.Database;
import org.jfzr.expansion.l014.L014AdminBridgeAdapter;
import org.jfzr.expansion.l014.L014AdminBridgeAdapter.AdminRole;
import org.jfzr.expansion.l014.L014AdminBridgeAdapter.BridgeResponse;
import org.jfzr.expansion.l014.L014GameHostAdapter;
import org.jfzr.expansion.l014.L014HiddenAchievementEvaluator;
import org.jfzr.expansion.l014.L014HiddenAchievementEvaluator.AuthoritativeStageClearEvent;
import org.jfzr.expansion.l014.L014HiddenAchievementEvaluator.EvaluationOutcome;
import org.jfzr.expansion.l014.L014TitleSyncCoordinator;
import org.jfzr.feature.ContractAndLuckyService.ActionResult;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/** Compile-time and runtime contract tests for L014 host adapters. */
public final class L014WiringContractCompileTest {
  @FunctionalInterface
  private interface PetitionRouterHook {
    boolean dispatch(GameContext ctx, Session session, Packet packet);
  }

  @FunctionalInterface
  private interface ReportStoreHook {
    ActionResult report(
        Database db, long reporter, String target, int category, String reason, long now);
  }

  @FunctionalInterface
  private interface StageClearHook {
    EvaluationOutcome onClear(
        GameContext ctx, Session session, AuthoritativeStageClearEvent event);
  }

  @FunctionalInterface
  private interface PickAvailablePetHook {
    String pick(Connection connection, long owner) throws SQLException;
  }

  private static int passed;

  private L014WiringContractCompileTest() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l014_wiring_contract_");
    try {
      testHostSignatureCompileContracts();
      testAdminBridgeJsonAndRbacAndReadOnly(tmpDir.resolve("admin_bridge.db"));
      testReportMillisTimestampCooldownAndNoThrow(tmpDir.resolve("report_millis.db"));
      testPetitionOpcodeAndStageClearDispatch(tmpDir.resolve("stage_clear.db"));
      testPickAvailablePetStringAndNullFallback(tmpDir.resolve("pet_pick.db"));
      testTitleExpired0x9484NullSafety();
      System.out.println(
          "L014WiringContractCompileTest: ALL 6 SUITES PASSED (" + passed + " checks)");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void testHostSignatureCompileContracts() {
    PetitionRouterHook routerHook = L014GameHostAdapter::tryHandlePetitionAfterWearSync;
    ReportStoreHook reportHook = L014GameHostAdapter::submitReport;
    StageClearHook stageClearHook = L014GameHostAdapter::evaluateAndDispatchStageClear;
    PickAvailablePetHook petHook = L014GameHostAdapter::pickAvailablePet;
    check(routerHook != null && reportHook != null && stageClearHook != null && petHook != null,
        "all 4 host method references compile with exact host signatures");
  }

  private static void testAdminBridgeJsonAndRbacAndReadOnly(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedAdminTestTables(db);

      // 1. VIEWER denied (403) on read petitions, read reports, and write resolve.
      BridgeResponse viewerPetitions =
          L014AdminBridgeAdapter.listPetitions(db, "VIEWER", Map.of("limit", "10"));
      check(viewerPetitions.status() == 403, "VIEWER blocked on listPetitions with 403");
      check("access_denied".equals(viewerPetitions.body().get("error")),
          "VIEWER error body matches AdminControlPlane access_denied");

      BridgeResponse viewerReports =
          L014AdminBridgeAdapter.listReports(db, "VIEWER", Map.of("limit", "10"));
      check(viewerReports.status() == 403, "VIEWER blocked on listReports with 403");

      BridgeResponse viewerResolve =
          L014AdminBridgeAdapter.resolvePetition(
              db,
              "gm_admin",
              "VIEWER",
              true,
              Map.of("ticketId", "1", "newStatus", "CLOSED", "resolutionNote", "done"));
      check(viewerResolve.status() == 403, "VIEWER blocked on resolvePetition with 403");

      // 2. Unknown / null role fails closed with 403.
      check(L014AdminBridgeAdapter.listPetitions(db, (String) null, Map.of()).status() == 403,
          "null role fails closed with 403");
      check(L014AdminBridgeAdapter.listPetitions(db, "UNKNOWN_ROLE", Map.of()).status() == 403,
          "unknown role fails closed with 403");

      // 3. Read-only console (writesEnabled=false) allows GM_OPERATOR/SUPER_ADMIN read, blocks write (403).
      BridgeResponse roList =
          L014AdminBridgeAdapter.listPetitions(db, "GM_OPERATOR", Map.of("status", "OPEN"));
      check(roList.status() == 200, "GM_OPERATOR allowed to listPetitions in read-only mode");
      String listJson = AdminSupport.json(roList.body());
      check(listJson.startsWith("{") && listJson.endsWith("}"),
          "AdminSupport.json(listPetitions) produces JSON object, got: " + listJson);
      check(!listJson.contains("PagedResult[") && !listJson.contains("PetitionDto["),
          "AdminSupport.json must NOT emit record.toString()");
      check(listJson.contains("\"items\":[{") && listJson.contains("\"ticketId\":1"),
          "listPetitions JSON contains structured items array with ticketId");

      BridgeResponse roReports =
          L014AdminBridgeAdapter.listReports(db, "SUPER_ADMIN", Map.of("limit", "20"));
      check(roReports.status() == 200, "SUPER_ADMIN allowed to listReports");
      String reportsJson = AdminSupport.json(roReports.body());
      check(reportsJson.startsWith("{") && reportsJson.contains("\"targetName\":\"CheaterA\""),
          "AdminSupport.json(listReports) produces structured JSON object");
      check(!reportsJson.contains("ReportDto["), "listReports JSON must not emit record.toString()");

      BridgeResponse roResolve =
          L014AdminBridgeAdapter.resolvePetition(
              db,
              "gm_admin",
              "SUPER_ADMIN",
              false,
              Map.of("ticketId", "1", "newStatus", "CLOSED", "resolutionNote", "fixed"));
      check(roResolve.status() == 403,
          "SUPER_ADMIN resolvePetition blocked with 403 when read-only (writesEnabled=false)");
      check("read_only_console".equals(roResolve.body().get("reason")),
          "read-only denial reports read_only_console reason");

      // 4. Non-GM account SecurityException mapped to 403 (never 500).
      BridgeResponse nonGmResolve =
          L014AdminBridgeAdapter.resolvePetition(
              db,
              "regular_user",
              "GM_OPERATOR",
              true,
              Map.of("ticketId", "1", "newStatus", "CLOSED", "resolutionNote", "hijack"));
      check(nonGmResolve.status() == 403,
          "non-GM DB account SecurityException maps to 403, not 500");

      // 5. Authorized GM in write mode succeeds and AdminSupport.json emits structured JSON object.
      BridgeResponse okResolve =
          L014AdminBridgeAdapter.resolvePetition(
              db,
              "gm_admin",
              "SUPER_ADMIN",
              true,
              Map.of("ticketId", "1", "newStatus", "CLOSED", "resolutionNote", "compensated"));
      check(okResolve.status() == 200, "authorized SUPER_ADMIN resolve succeeds with 200");
      String resolveJson = AdminSupport.json(okResolve.body());
      check(resolveJson.startsWith("{") && resolveJson.endsWith("}"),
          "AdminSupport.json(resolvePetition) produces JSON object");
      check(!resolveJson.contains("ResolutionResult["),
          "resolvePetition JSON must NOT emit record.toString()");
      check(resolveJson.contains("\"ticketId\":1") && resolveJson.contains("\"newStatus\":\"CLOSED\""),
          "resolvePetition JSON contains structured ticketId and newStatus fields");

      // 6. Bad numeric query param returns 400 (never 500).
      BridgeResponse badParam =
          L014AdminBridgeAdapter.listPetitions(db, AdminRole.SUPER_ADMIN, Map.of("limit", "abc"));
      check(badParam.status() == 400, "non-numeric limit returns 400 invalid_request");
    }
  }

  private static void testReportMillisTimestampCooldownAndNoThrow(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT)");
        st.execute("INSERT INTO game_character(id, account_id, name) VALUES(101, 1001, 'HeroA')");
      }

      check(L014GameHostAdapter.toEpochSeconds(1_700_000_000_000L) == 1_700_000_000L,
          "toEpochSeconds converts epoch millis to epoch seconds");
      check(L014GameHostAdapter.toEpochSeconds(1_700_000_000L) == 1_700_000_000L,
          "toEpochSeconds preserves epoch seconds");

      // First report with epoch milliseconds succeeds.
      long t0Millis = 1_700_000_000_000L;
      ActionResult r1 =
          L014GameHostAdapter.submitReport(db, 101L, "BotPlayer1", 2, "Using speed hack", t0Millis);
      check(r1.accepted() && "submitted".equals(r1.reason()),
          "first report with millis timestamp accepted");

      // 5 seconds later (still in millis): 30-second cooldown MUST block instead of degrading to 30ms!
      ActionResult r2 =
          L014GameHostAdapter.submitReport(
              db, 101L, "BotPlayer2", 2, "Another violation", t0Millis + 5_000L);
      check(!r2.accepted() && "rate_limited".equals(r2.reason()),
          "report 5s later with millis timestamp blocked by 30s cooldown (rate_limited)");

      // 31 seconds later (in millis): succeeds.
      ActionResult r3 =
          L014GameHostAdapter.submitReport(
              db, 101L, "BotPlayer2", 2, "Another violation", t0Millis + 31_000L);
      check(r3.accepted() && "submitted".equals(r3.reason()),
          "report 31s later with millis timestamp accepted");

      // Duplicate target+category after cooldown returns duplicate_report without throwing.
      ActionResult rDup =
          L014GameHostAdapter.submitReport(
              db, 101L, "BotPlayer2", 2, "Duplicate report", t0Millis + 70_000L);
      check(!rDup.accepted() && "duplicate_report".equals(rDup.reason()),
          "duplicate report returns duplicate_report without throwing");

      // Invalid category / negative reporter returns invalid_report without throwing.
      ActionResult rBad =
          L014GameHostAdapter.submitReport(db, 101L, "BotPlayer3", 99, "Bad cat", t0Millis + 120_000L);
      check(!rBad.accepted() && "invalid_report".equals(rBad.reason()),
          "out-of-range category returns invalid_report without throwing");
      ActionResult rBadReporter =
          L014GameHostAdapter.submitReport(db, 0L, "BotPlayer3", 1, "Bad id", t0Millis + 120_000L);
      check(!rBadReporter.accepted() && "invalid_report".equals(rBadReporter.reason()),
          "non-positive reporter returns invalid_report without throwing");
    }
  }

  private static void testPetitionOpcodeAndStageClearDispatch(Path dbPath) throws Exception {
    check(L014GameHostAdapter.isPetitionOpcode(0xCF2E), "0xCF2E recognized as petition opcode");
    check(L014GameHostAdapter.isPetitionOpcode(0xC50F), "0xC50F recognized as petition opcode");
    check(!L014GameHostAdapter.isPetitionOpcode(0x54C1), "0x54C1 not a petition opcode");
    check(!L014GameHostAdapter.tryHandlePetitionAfterWearSync(null, null, null),
        "tryHandlePetitionAfterWearSync safely returns false on null inputs");

    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT)");
        st.execute(
            "CREATE TABLE character_quest_title ("
                + "oid INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "character_id INTEGER NOT NULL, "
                + "title_id TEXT NOT NULL, "
                + "source_quest TEXT NOT NULL, "
                + "UNIQUE(character_id, title_id))");
        st.execute("INSERT INTO game_character(id, account_id, name) VALUES(301, 3001, 'ClearHero')");
      }
      List<Packet> sent = new ArrayList<>();
      Consumer<Packet> sink = sent::add;
      L014HiddenAchievementEvaluator evaluator = new L014HiddenAchievementEvaluator();
      AuthoritativeStageClearEvent event =
          new AuthoritativeStageClearEvent(
              301L, "STG_TEST", "MASTER", 45.0f, 0, 0, 1200, 1, 1_700_000_000L);

      EvaluationOutcome outcome =
          L014GameHostAdapter.evaluateAndDispatchStageClear(evaluator, db, event, sink);
      check(outcome.committed(), "stage clear hidden achievement committed");
      check(!outcome.newlyGrantedTitles().isEmpty(), "hidden achievement title granted");
      check(!sent.isEmpty(), "postCommitFrames dispatched through callback");
      for (Packet pkt : sent) {
        check(pkt.opcode() != 0x2448, "drifted opcode 0x2448 must never be emitted");
        check(pkt.opcode() == 0xE4FA || pkt.opcode() == 0x297C,
            "dispatched frame opcode must be 0xE4FA or 0x297C, got 0x"
                + Integer.toHexString(pkt.opcode()));
      }
    }
  }

  private static void testPickAvailablePetStringAndNullFallback(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      try (Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL)");
        st.execute("CREATE TABLE p4_account_collection (account_id INTEGER NOT NULL, category TEXT NOT NULL, collection_id TEXT NOT NULL)");
        st.execute("CREATE TABLE p9_explore_pet_binding (owner INTEGER NOT NULL, account_id INTEGER NOT NULL, pet_id TEXT NOT NULL, pet_serial INTEGER NOT NULL DEFAULT 0)");
        st.execute("INSERT INTO game_character(id, account_id) VALUES(501, 5001), (502, 5001)");
        st.execute("INSERT INTO p4_account_collection(account_id, category, collection_id) VALUES(5001, 'PET', 'PET_FOX_01')");
      }

      String available = L014GameHostAdapter.pickAvailablePet(conn, 501L);
      check("PET_FOX_01".equals(available), "pickAvailablePet returns idle pet String");

      // Busy on sibling character 502 of same account -> null fallback on character 501!
      try (Statement st = conn.createStatement()) {
        st.execute("INSERT INTO p9_explore_pet_binding(owner, account_id, pet_id, pet_serial) VALUES(502, 5001, 'PET_FOX_01', 0)");
      }
      String none = L014GameHostAdapter.pickAvailablePet(conn, 501L);
      check(none == null, "pickAvailablePet returns null when account pet is busy on sibling char");
    }
  }

  private static void testTitleExpired0x9484NullSafety() {
    L014TitleSyncCoordinator coordinator = new L014TitleSyncCoordinator();
    check(L014GameHostAdapter.handleTitleExpired0x9484(coordinator, null, null) == null,
        "handleTitleExpired0x9484 safely no-ops when GameContext is null");
  }

  private static void seedAdminTestTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE account (id INTEGER PRIMARY KEY, login TEXT NOT NULL, banned INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE account_login_profile (account_id INTEGER PRIMARY KEY, is_gm INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL)");
      st.execute("CREATE TABLE p9_tickets (id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, created INTEGER NOT NULL, title TEXT NOT NULL, content TEXT NOT NULL, category INTEGER NOT NULL)");
      st.execute("CREATE TABLE e2_user_reports (report_id INTEGER PRIMARY KEY AUTOINCREMENT, reporter_id INTEGER NOT NULL, target_name TEXT NOT NULL, category INTEGER NOT NULL, reason TEXT NOT NULL, status TEXT NOT NULL, created_at INTEGER NOT NULL)");

      st.execute("INSERT INTO account(id, login, banned) VALUES(1, 'gm_admin', 0), (2, 'regular_user', 0)");
      st.execute("INSERT INTO account_login_profile(account_id, is_gm) VALUES(1, 1), (2, 0)");
      st.execute("INSERT INTO game_character(id, account_id, name) VALUES(101, 2, 'PlayerOne')");
      st.execute("INSERT INTO p9_tickets(id, owner, created, title, content, category) VALUES(1, 101, 1700000000, 'Need help', 'Stuck in dungeon', 1)");
      st.execute("INSERT INTO e2_user_reports(report_id, reporter_id, target_name, category, reason, status, created_at) VALUES(1, 101, 'CheaterA', 2, 'Speed hack', 'OPEN', 1700000100)");
    }
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAIL: " + label);
    }
    passed++;
  }

  private static void deleteTree(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
        }
      });
    }
  }
}
