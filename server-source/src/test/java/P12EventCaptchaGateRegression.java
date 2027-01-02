/* 【模块职责】定向回归账号级持久化人机验证码门禁与活动路由显式读写契约。
 * 【上游入口与下游输出】创建隔离临时 SQLite 库，驱动 P12WaveRouter 与 P12EventSessionService 验证 6 组风控门禁与白名单场景。
 * 【线程模型与不变量】通过可注入测试时钟确定性推进冷却与 TTL，退出前关闭批引擎并清理全部临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 P12SessionCaptchaStore 或 P12EventSessionService 门禁后运行本类 main。
 */

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12BingoEventService;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12GachaBoardService;
import org.jfzr.feature.P12MinigameEventService;
import org.jfzr.feature.P12PreventLeavingTimeAttackService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class P12EventCaptchaGateRegression {
  private static final long ACCOUNT_A = 100L;
  private static final long ACCOUNT_B = 200L;
  private static final int CHAR_A_MAIN = 1001;
  private static final int CHAR_A_ALT = 1002;
  private static final int CHAR_B_MAIN = 2001;
  private static final long INITIAL_GOLD = 50_000L;
  private static final long CHALLENGE_TTL_MS = 5L * 60L * 1000L;
  private static final byte[] EMPTY = new byte[0];
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private P12EventCaptchaGateRegression() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static Session makeSession(long accountId, int characterId, String account) {
    Session session = new Session("captcha-gate-" + accountId + "-" + characterId, null, Stage.GAME);
    session.accountId(accountId);
    session.characterId(characterId);
    session.account(account);
    session.playerSerial(10_000 + characterId);
    return session;
  }

  private static byte[] u32Body(int value) {
    return new PacketWriter().u32(value).toByteArray();
  }

  private static byte[] captchaBody(String key) {
    return new PacketWriter().bytes(RoleListBuilder.wstr(key)).toByteArray();
  }

  private static Map<String, Object> dispatchAndDecode(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled, "route must be handled for 0x" + Integer.toHexString(opcode));
    check(sink.size() == 1, "expected 1 reply for 0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static int intField(Map<String, Object> reply, String key) {
    return ((Number) reply.get(key)).intValue();
  }

  private static String issueAndDecodeKey(P12WaveStateDao dao, int characterId) {
    Packet issued = P12EventSessionService.issueCaptchaChallenge(dao, characterId);
    check(issued.opcode() == P12EventSessionService.OP_ISSUE_CAPTCHA, "issued opcode is 0x8A67");
    Map<String, Object> fields =
        P12BinaryWireCodec.decodeS2c(P12EventSessionService.OP_ISSUE_CAPTCHA, issued.body());
    String key = String.valueOf(fields.get("Key"));
    check(key.length() >= 4, "issued captcha key must be non-empty");
    return key;
  }

  private static void seedStockTables(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, level INTEGER, "
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, "
              + "updated_at TEXT)");
      st.execute(
          "INSERT INTO game_character(id, account_id, name, level, gold, dia) VALUES "
              + "(" + CHAR_A_MAIN + ", " + ACCOUNT_A + ", 'MainA', 70, " + INITIAL_GOLD + ", 0), "
              + "(" + CHAR_A_ALT + ", " + ACCOUNT_A + ", 'AltA', 70, " + INITIAL_GOLD + ", 0), "
              + "(" + CHAR_B_MAIN + ", " + ACCOUNT_B + ", 'MainB', 70, " + INITIAL_GOLD + ", 0)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "tab INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, "
              + "enhance_level INTEGER NOT NULL DEFAULT 0, durability REAL NOT NULL DEFAULT 100, "
              + "grade TEXT NOT NULL DEFAULT 'NORMAL', option_choice TEXT NOT NULL DEFAULT '')");
      st.execute(
          "CREATE TABLE character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo("
              + "src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml', 1, 24, 0)");
      st.execute(
          "CREATE TABLE inventory_tab_map("
              + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)");
      st.execute("INSERT INTO inventory_tab_map VALUES ('MATERIAL', 2, 'ROLE')");
      st.execute(
          "CREATE TABLE ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL, "
              + "MaxStackCount INTEGER NOT NULL, MaxPossessionLimit INTEGER NOT NULL, "
              + "Grade TEXT NOT NULL, EquipInfo_MaxDurability REAL NOT NULL)");
      st.execute(
          "INSERT INTO ItemInfo VALUES (101, '"
              + P12MinigameEventService.REWARD_ITEM_ID
              + "', 'MATERIAL', 9999, 9999, 'RARE', 100.0)");
    }
  }

  private static void enableEvents(P12WaveStateDao dao) {
    P12EventConfigStore.configureWindow(
        dao, P12MinigameEventService.EVENT_KEY_PAPER_AIRPLANE, true, 0L, 0L);
    P12EventConfigStore.configureWindow(
        dao, P12MinigameEventService.EVENT_KEY_BUILDING, true, 0L, 0L);
    P12EventConfigStore.configureWindow(
        dao, P12PreventLeavingTimeAttackService.EVENT_KEY_PREVENT_LEAVING, true, 0L, 0L);
    P12EventConfigStore.configureWindow(
        dao, P12BingoEventService.eventConfigKey(P12BingoEventService.DEFAULT_EVENT_ID), true, 0L, 0L);
    P12EventConfigStore.configureWindow(
        dao, P12GachaBoardService.eventConfigKey(P12GachaBoardService.DEFAULT_EVENT_ID), true, 0L, 0L);
  }

  private static long readGold(Database db, int characterId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "character gold row exists for " + characterId);
        return rs.getLong(1);
      }
    }
  }

  private static int readRewardItemCount(Database db, int characterId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                    + "WHERE character_id=? AND item_id=?")) {
      ps.setInt(1, characterId);
      ps.setString(2, P12MinigameEventService.REWARD_ITEM_ID);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int readMinigamePlayCount(Database db, int characterId, String gameType)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='p12_minigame_state'")) {
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return 0;
        }
      }
    }
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT play_count FROM p12_minigame_state WHERE character_id=? AND game_type=?")) {
      ps.setInt(1, characterId);
      ps.setString(2, gameType);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static String triggerThreeFailures(Database db, Session actor) {
    byte[] wrong = captchaBody("WRONG9");
    Map<String, Object> f1 =
        dispatchAndDecode(db, actor, P12EventSessionService.OP_VALIDATE_CAPTCHA, wrong);
    check(intField(f1, "Result") == 1 && intField(f1, "FailCount") == 1, "1st failure Result=1");
    Map<String, Object> f2 =
        dispatchAndDecode(db, actor, P12EventSessionService.OP_VALIDATE_CAPTCHA, wrong);
    check(intField(f2, "Result") == 1 && intField(f2, "FailCount") == 2, "2nd failure Result=1");
    Map<String, Object> f3 =
        dispatchAndDecode(db, actor, P12EventSessionService.OP_VALIDATE_CAPTCHA, wrong);
    check(intField(f3, "Result") == 2 && intField(f3, "FailCount") == 3, "3rd failure Result=2");
    check(intField(f3, "RemainSeconds") == 30, "3rd failure enters 30s cooldown");
    String rotatedKey = String.valueOf(f3.get("NewCaptchaKey"));
    check(rotatedKey.length() >= 4, "3rd failure returns rotated key");
    return rotatedKey;
  }

  private static void testPendingBlocksEventWrites(
      Database db, P12WaveStateDao dao, Session mainA) throws Exception {
    P12PreventLeavingTimeAttackService.markReady(
        dao, CHAR_A_MAIN, 3_600_000L, System.currentTimeMillis());
    issueAndDecodeKey(dao, CHAR_A_MAIN);
    check(P12EventSessionService.hasPendingCaptcha(CHAR_A_MAIN), "mainA pending after issue");

    long goldBefore = readGold(db, CHAR_A_MAIN);
    int itemsBefore = readRewardItemCount(db, CHAR_A_MAIN);
    int airplaneBefore =
        readMinigamePlayCount(db, CHAR_A_MAIN, P12MinigameEventService.GAME_PAPER_AIRPLANE);
    int buildingBefore =
        readMinigamePlayCount(db, CHAR_A_MAIN, P12MinigameEventService.GAME_BUILDING);

    Map<String, Object> airplane =
        dispatchAndDecode(
            db, mainA, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(200));
    Map<String, Object> building =
        dispatchAndDecode(db, mainA, P12EventSessionService.OP_EVENT_BUILDING, u32Body(1));
    Map<String, Object> preventLeaving =
        dispatchAndDecode(db, mainA, P12EventSessionService.OP_PREVENT_LEAVING_REWARD, EMPTY);

    check(intField(airplane, "Result") != 0, "0x12BB blocked while captcha pending");
    check(intField(building, "Result") != 0, "0xA3D1 blocked while captcha pending");
    check(intField(preventLeaving, "Result") != 0, "0x15A9 blocked while captcha pending");

    P12WaveRouter.flushBatchEngine(db);
    check(readGold(db, CHAR_A_MAIN) == goldBefore, "pending block causes zero gold delta");
    check(readRewardItemCount(db, CHAR_A_MAIN) == itemsBefore, "pending block causes zero item delta");
    check(
        readMinigamePlayCount(db, CHAR_A_MAIN, P12MinigameEventService.GAME_PAPER_AIRPLANE)
            == airplaneBefore,
        "pending block causes zero airplane progress");
    check(
        readMinigamePlayCount(db, CHAR_A_MAIN, P12MinigameEventService.GAME_BUILDING)
            == buildingBefore,
        "pending block causes zero building progress");
  }

  private static String testCooldownBlocksWritesAndCaptcha(
      Database db, Session mainA, AtomicLong fakeNow) throws Exception {
    String rotatedKey = triggerThreeFailures(db, mainA);
    fakeNow.addAndGet(5_000L);

    long goldBefore = readGold(db, CHAR_A_MAIN);
    Map<String, Object> airplane =
        dispatchAndDecode(
            db, mainA, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(200));
    Map<String, Object> building =
        dispatchAndDecode(db, mainA, P12EventSessionService.OP_EVENT_BUILDING, u32Body(1));
    Map<String, Object> captchaDuringCooldown =
        dispatchAndDecode(
            db, mainA, P12EventSessionService.OP_VALIDATE_CAPTCHA, captchaBody(rotatedKey));

    check(intField(airplane, "Result") != 0, "0x12BB blocked during 30s cooldown");
    check(intField(building, "Result") != 0, "0xA3D1 blocked during 30s cooldown");
    check(intField(captchaDuringCooldown, "Result") == 2, "0xABA7 rejected with Result=2 in cooldown");
    check(intField(captchaDuringCooldown, "RemainSeconds") >= 24, "cooldown RemainSeconds > 0");
    P12WaveRouter.flushBatchEngine(db);
    check(readGold(db, CHAR_A_MAIN) == goldBefore, "cooldown block causes zero gold delta");
    return rotatedKey;
  }

  private static void testTtlExpiryDoesNotAutoUnblockAndRotationUnlocks(
      Database db, Session mainA, AtomicLong fakeNow, String staleKey) throws Exception {
    fakeNow.addAndGet(CHALLENGE_TTL_MS + 1L);
    check(P12EventSessionService.hasPendingCaptcha(CHAR_A_MAIN), "TTL expiry keeps pending=true");

    long goldBefore = readGold(db, CHAR_A_MAIN);
    Map<String, Object> blockedAfterTtl =
        dispatchAndDecode(
            db, mainA, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(200));
    check(intField(blockedAfterTtl, "Result") != 0, "0x12BB still blocked after 5-min TTL");
    P12WaveRouter.flushBatchEngine(db);
    check(readGold(db, CHAR_A_MAIN) == goldBefore, "post-TTL block causes zero gold delta");

    Map<String, Object> expiredReply =
        dispatchAndDecode(
            db, mainA, P12EventSessionService.OP_VALIDATE_CAPTCHA, captchaBody(staleKey));
    check(intField(expiredReply, "Result") == 1, "expired key submission returns Result=1");
    String freshKey = String.valueOf(expiredReply.get("NewCaptchaKey"));
    check(freshKey.length() >= 4 && !freshKey.equals(staleKey), "expired key rotates NewCaptchaKey");

    Map<String, Object> okReply =
        dispatchAndDecode(
            db, mainA, P12EventSessionService.OP_VALIDATE_CAPTCHA, captchaBody(freshKey));
    check(intField(okReply, "Result") == 0, "rotated fresh key unlocks captcha");
    check(!P12EventSessionService.hasPendingCaptcha(CHAR_A_MAIN), "pending cleared after unlock");

    Map<String, Object> airplaneAfterUnlock =
        dispatchAndDecode(
            db, mainA, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(200));
    Map<String, Object> preventLeavingAfterUnlock =
        dispatchAndDecode(db, mainA, P12EventSessionService.OP_PREVENT_LEAVING_REWARD, EMPTY);
    check(intField(airplaneAfterUnlock, "Result") == 0, "0x12BB succeeds immediately after unlock");
    check(
        intField(preventLeavingAfterUnlock, "Result") == 0,
        "0x15A9 succeeds immediately after unlock");
  }

  private static void testAltSwitchAndSharedCooldownAndAccountIsolation(
      Database db,
      P12WaveStateDao dao,
      Session mainA,
      Session altA,
      Session mainB,
      AtomicLong fakeNow)
      throws Exception {
    issueAndDecodeKey(dao, CHAR_A_MAIN);
    String rotatedKey = triggerThreeFailures(db, mainA);

    long altGoldBefore = readGold(db, CHAR_A_ALT);
    Map<String, Object> altBlocked =
        dispatchAndDecode(
            db, altA, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(200));
    Map<String, Object> altCooldownCaptcha =
        dispatchAndDecode(
            db, altA, P12EventSessionService.OP_VALIDATE_CAPTCHA, captchaBody(rotatedKey));
    check(intField(altBlocked, "Result") != 0, "same-account alt blocked on 0x12BB");
    check(intField(altCooldownCaptcha, "Result") == 2, "same-account alt shares 30s cooldown");
    P12WaveRouter.flushBatchEngine(db);
    check(readGold(db, CHAR_A_ALT) == altGoldBefore, "alt block causes zero gold delta");

    Map<String, Object> otherAccountOk =
        dispatchAndDecode(
            db, mainB, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(200));
    check(intField(otherAccountOk, "Result") == 0, "different account unaffected by account A gate");

    fakeNow.addAndGet(31_000L);
    Map<String, Object> altUnlock =
        dispatchAndDecode(
            db, altA, P12EventSessionService.OP_VALIDATE_CAPTCHA, captchaBody(rotatedKey));
    check(intField(altUnlock, "Result") == 0, "alt unlocks whole account after cooldown");

    Map<String, Object> mainAfterAltUnlock =
        dispatchAndDecode(
            db, mainA, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(200));
    Map<String, Object> altAfterAltUnlock =
        dispatchAndDecode(
            db, altA, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(200));
    check(intField(mainAfterAltUnlock, "Result") == 0, "mainA unlocked after alt solved captcha");
    check(intField(altAfterAltUnlock, "Result") == 0, "altA unlocked after solving captcha");
  }

  private static void testRestartPersistenceRecovery(
      Database db, P12WaveStateDao dao, Session mainA, Session altA) throws Exception {
    String keyBeforeRestart = issueAndDecodeKey(dao, CHAR_A_MAIN);
    P12WaveRouter.flushBatchEngine(db);

    // Simulate process restart by wiping all in-memory captcha caches.
    P12EventSessionService.clearCaptchaStateForTest();

    long goldBefore = readGold(db, CHAR_A_MAIN);
    Map<String, Object> mainBlocked =
        dispatchAndDecode(
            db, mainA, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(200));
    Map<String, Object> altBlocked =
        dispatchAndDecode(
            db, altA, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(200));
    check(intField(mainBlocked, "Result") != 0, "mainA blocked after simulated restart");
    check(intField(altBlocked, "Result") != 0, "altA blocked after simulated restart");
    P12WaveRouter.flushBatchEngine(db);
    check(readGold(db, CHAR_A_MAIN) == goldBefore, "post-restart block causes zero gold delta");

    Map<String, Object> rotateAfterRestart =
        dispatchAndDecode(
            db, mainA, P12EventSessionService.OP_VALIDATE_CAPTCHA, captchaBody(keyBeforeRestart));
    check(intField(rotateAfterRestart, "Result") == 1, "restart rotates missing memory key");
    String newKey = String.valueOf(rotateAfterRestart.get("NewCaptchaKey"));
    check(newKey.length() >= 4, "restart rotation returns NewCaptchaKey");

    Map<String, Object> unlockAfterRestart =
        dispatchAndDecode(
            db, mainA, P12EventSessionService.OP_VALIDATE_CAPTCHA, captchaBody(newKey));
    check(intField(unlockAfterRestart, "Result") == 0, "solving rotated key unlocks post-restart");

    Map<String, Object> airplaneAfterRestartUnlock =
        dispatchAndDecode(
            db, mainA, P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, u32Body(200));
    check(
        intField(airplaneAfterRestartUnlock, "Result") == 0,
        "0x12BB succeeds after post-restart unlock");
  }

  private static void testAllowlistRoutesRemainAccessible(
      Database db, P12WaveStateDao dao, Session mainA) {
    String key = issueAndDecodeKey(dao, CHAR_A_MAIN);

    // SessionSystem routes: heartbeat (0x0A45), logoff (0x7B9C), captcha validate (0xABA7).
    List<Packet> aliveSink = new ArrayList<>();
    check(
        P12WaveRouter.dispatch(
            db, mainA, new Packet(P12EventSessionService.OP_ALIVE, EMPTY), aliveSink::add),
        "0x0A45 heartbeat handled while captcha pending");
    check(
        P12EventSessionService.aliveHeartbeatCount(CHAR_A_MAIN) >= 1L,
        "0x0A45 heartbeat recorded while captcha pending");

    Map<String, Object> logoffReply =
        dispatchAndDecode(db, mainA, P12EventSessionService.OP_LOGOFF, EMPTY);
    check(intField(logoffReply, "Result") == 0, "0x7B9C logoff allowed while captcha pending");

    // 4 read-only EventSystem routes: 0x0F7C, 0xF722, 0xF069, 0xE93B.
    Map<String, Object> fatigue =
        dispatchAndDecode(db, mainA, P12EventSessionService.OP_EVENT_FATIGUE, EMPTY);
    Map<String, Object> bingoData =
        dispatchAndDecode(db, mainA, P12EventSessionService.OP_BINGO_DATA, EMPTY);
    Map<String, Object> puzzleInfo =
        dispatchAndDecode(db, mainA, P12EventSessionService.OP_EVENT_PUZZLE_INFO, EMPTY);
    Map<String, Object> gachaGet =
        dispatchAndDecode(db, mainA, P12EventSessionService.OP_EVENT_GACHA_GET, EMPTY);

    check(intField(fatigue, "Result") == 0, "0x0F7C read-only fatigue event allowed while pending");
    check(intField(bingoData, "Result") == 0, "0xF722 read-only bingo query allowed while pending");
    check(
        intField(puzzleInfo, "Result") == 0, "0xF069 read-only puzzle query allowed while pending");
    check(intField(gachaGet, "Result") == 0, "0xE93B read-only gacha query allowed while pending");

    // Unlock via 0xABA7 still works cleanly.
    Map<String, Object> solved =
        dispatchAndDecode(db, mainA, P12EventSessionService.OP_VALIDATE_CAPTCHA, captchaBody(key));
    check(intField(solved, "Result") == 0, "0xABA7 unlock allowed while pending");
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a))
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // Best-effort temp cleanup.
                }
              });
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p12-event-captcha-gate-");
    Path dbPath = dir.resolve("captcha-gate.db");
    AtomicLong fakeNow = new AtomicLong(1_700_000_000_000L);
    P12EventSessionService.setCaptchaClockForTest(fakeNow::get);
    P12EventSessionService.clearCaptchaStateForTest();
    P12EventSessionService.clearHeartbeatStateForTest();
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedStockTables(db);
        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        enableEvents(dao);

        Session mainA = makeSession(ACCOUNT_A, CHAR_A_MAIN, "AccountA");
        Session altA = makeSession(ACCOUNT_A, CHAR_A_ALT, "AccountA");
        Session mainB = makeSession(ACCOUNT_B, CHAR_B_MAIN, "AccountB");

        testPendingBlocksEventWrites(db, dao, mainA);
        String rotatedKey = testCooldownBlocksWritesAndCaptcha(db, mainA, fakeNow);
        testTtlExpiryDoesNotAutoUnblockAndRotationUnlocks(db, mainA, fakeNow, rotatedKey);
        testAltSwitchAndSharedCooldownAndAccountIsolation(db, dao, mainA, altA, mainB, fakeNow);
        testRestartPersistenceRecovery(db, dao, mainA, altA);
        testAllowlistRoutesRemainAccessible(db, dao, mainA);

        P12WaveRouter.flushBatchEngine(db);
        check(
            P12WaveRouter.batchEngineFor(db).errors() == 0L,
            "batchEngine errors()==0 after all scenarios");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      P12EventSessionService.setCaptchaClockForTest(null);
      P12EventSessionService.clearCaptchaStateForTest();
      P12EventSessionService.clearHeartbeatStateForTest();
      deleteTree(dir);
    }
    System.out.println(
        "{\"p12EventCaptchaGateAssertions\":" + CHECKS.get() + ",\"status\":\"PASS\"}");
  }
}
