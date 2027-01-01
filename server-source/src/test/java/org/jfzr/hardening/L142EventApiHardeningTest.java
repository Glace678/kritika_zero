/* 【模块职责】安全加固回归测试：验证 claimDailyProgress 存活/封禁/会话绑定校验、无会话重载弃用标注，以及 7 参默认幂等键防参数污染。
 * 【上游入口与下游输出】使用独立临时 SQLite 库直接调用 EventRequests 与 EventRewardLedger，覆盖 POC 4A/4B 回归场景。
 * 【线程模型与不变量】测试绝不触碰真实存档库；每次用例验证失败调用不留脏进度/脏台账并在结束时清理临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 EventRequests 或 EventRewardLedger 后运行本类 main 与 L142EventRewardHardeningTest。
 */

package org.jfzr.hardening;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.progression.social.EventRequests;
import org.jfzr.progression.social.EventRewardLedger;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class L142EventApiHardeningTest {
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private L142EventApiHardeningTest() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static void expectRejected(Runnable action, String message) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      CHECKS.incrementAndGet();
      return;
    }
    throw new AssertionError("FAIL (expected BusinessRejectionException): " + message);
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "query returned no rows: " + sql);
      return rs.getLong(1);
    }
  }

  private static Session makeSession(int characterId, String login, long accountId) {
    Session session = new Session("l142-api-test-" + characterId, null, null);
    session.characterId(characterId);
    session.account(login);
    session.accountId(accountId);
    session.playerSerial(characterId + 6000);
    return session;
  }

  private static void seedFullSchema(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE account("
            + "id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL, banned INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE game_character("
            + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
            + "level INTEGER NOT NULL DEFAULT 40, gold INTEGER NOT NULL DEFAULT 10000, "
            + "class_id INTEGER NOT NULL DEFAULT 1, delete_at TEXT)");
    exec(db, "CREATE TABLE character_inventory_expansion(character_id INT, paid_expand_level INT)");
    exec(
        db,
        "CREATE TABLE InventoryExtendLevelInfo("
            + "ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
    exec(db, "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
    exec(
        db,
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
            + "MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL)");
    exec(
        db,
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, "
            + "slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
            + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, "
            + "option_choice TEXT, UNIQUE(character_id, tab, slot_index))");

    exec(
        db,
        "INSERT INTO account(id, login, banned) VALUES "
            + "(1, 'alice', 0), (2, 'bob', 0), (3, 'carol', 0), "
            + "(7, 'deleted_acc', 0), (8, 'banned_acc', 1)");
    exec(
        db,
        "INSERT INTO game_character(id, account_id, name, level, gold, class_id, delete_at) VALUES "
            + "(101, 1, 'Alice', 50, 10000, 1, NULL),"
            + "(102, 2, 'Bob', 50, 10000, 1, NULL),"
            + "(103, 3, 'Carol', 50, 10000, 1, NULL),"
            + "(107, 7, 'DeletedHero', 50, 10000, 1, '2026-01-01T00:00:00Z'),"
            + "(108, 8, 'BannedHero', 50, 10000, 1, NULL)");
    exec(db, "INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
    exec(db, "INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
    exec(
        db,
        "INSERT INTO ItemInfo VALUES(5, '"
            + EventRewardLedger.DEFAULT_REWARD_ITEM
            + "', 'CONSUME_TAB', 99, 99, 'MIDDLE', 0.0)");
  }

  @SuppressWarnings("deprecation")
  private static void testClaimDailyProgressActiveCharacterCheck(Path dir) throws Exception {
    Database db = new Database(dir.resolve("claim-progress.db").toString());
    seedFullSchema(db);
    P12WaveStateDao dao = new P12WaveStateDao(db);

    // POC 4A: 软删 107、封禁 108、不存在 99999 均须被无会话重载拒绝
    expectRejected(
        () -> EventRequests.claimDailyProgress(dao, 107, "daily:poc4a", "prog:poc4a", 1, 1),
        "soft-deleted character 107 must be rejected by claimDailyProgress");
    expectRejected(
        () -> EventRequests.claimDailyProgress(dao, 108, "daily:poc4a", "prog:poc4a", 1, 1),
        "banned character 108 must be rejected by claimDailyProgress");
    expectRejected(
        () -> EventRequests.claimDailyProgress(dao, 99999, "daily:poc4a", "prog:poc4a", 1, 1),
        "nonexistent character 99999 must be rejected by claimDailyProgress");

    check(
        dao.loadEventProgress(107, "prog:poc4a") == 0,
        "soft-deleted 107 progress remains 0");
    check(
        dao.loadEventProgress(108, "prog:poc4a") == 0,
        "banned 108 progress remains 0");
    check(
        dao.loadEventProgress(99999, "prog:poc4a") == 0,
        "nonexistent 99999 progress remains 0");

    // 活跃正常角色 101 首次成功，超每日上限被拒
    int updated = EventRequests.claimDailyProgress(dao, 101, "daily:poc4a", "prog:poc4a", 1, 1);
    check(updated == 1, "active character 101 claimDailyProgress returns 1");
    expectRejected(
        () -> EventRequests.claimDailyProgress(dao, 101, "daily:poc4a", "prog:poc4a", 1, 1),
        "active character 101 second claim on same day rejected by dailyLimit=1");
  }

  private static void testClaimDailyProgressSessionOverload(Path dir) throws Exception {
    Database db = new Database(dir.resolve("claim-session.db").toString());
    seedFullSchema(db);
    P12WaveStateDao dao = new P12WaveStateDao(db);

    Session alice = makeSession(101, "alice", 1L);
    Session bob = makeSession(102, "bob", 2L);
    Session deleted = makeSession(107, "deleted_acc", 7L);
    Session banned = makeSession(108, "banned_acc", 8L);

    // 拒绝 null 会话与跨会话冒名
    expectRejected(
        () -> EventRequests.claimDailyProgress(dao, 101, null, "daily:sess", "prog:sess", 1, 1),
        "null session rejected on Session-bound claimDailyProgress");
    expectRejected(
        () -> EventRequests.claimDailyProgress(dao, 102, alice, "daily:sess", "prog:sess", 1, 1),
        "cross-session impersonation (alice -> 102) rejected");
    expectRejected(
        () -> EventRequests.claimDailyProgress(dao, 107, deleted, "daily:sess", "prog:sess", 1, 1),
        "soft-deleted session 107 rejected on Session-bound claimDailyProgress");
    expectRejected(
        () -> EventRequests.claimDailyProgress(dao, 108, banned, "daily:sess", "prog:sess", 1, 1),
        "banned session 108 rejected on Session-bound claimDailyProgress");
    expectRejected(
        () -> EventRequests.claimDailyProgress(dao, 99999, alice, "daily:sess", "prog:sess", 1, 1),
        "nonexistent character 99999 with alice session rejected");

    check(
        dao.loadEventProgress(102, "prog:sess") == 0,
        "impersonated target 102 progress remains 0");

    // 合法匹配的会话成功推进进度
    int bobProgress =
        EventRequests.claimDailyProgress(dao, 102, bob, "daily:sess", "prog:sess", 2, 1);
    check(bobProgress == 1, "valid bob session first claim returns 1");
    int bobProgress2 =
        EventRequests.claimDailyProgress(dao, 102, bob, "daily:sess", "prog:sess", 2, 1);
    check(bobProgress2 == 2, "valid bob session second claim within dailyLimit=2 returns 2");
    expectRejected(
        () -> EventRequests.claimDailyProgress(dao, 102, bob, "daily:sess", "prog:sess", 2, 1),
        "bob session third claim rejected when dailyLimit=2 reached");
  }

  private static void testSevenArgDefaultIdempotencyKeyHardening(Path dir) throws Exception {
    Database db = new Database(dir.resolve("idem-7arg.db").toString());
    seedFullSchema(db);
    P12WaveStateDao dao = new P12WaveStateDao(db);
    long now = System.currentTimeMillis();

    // POC 4B (变异 count): 同日依次以 count=1、2、3 调用 7 参 recordAndGrant，仅首次成功发 1 件
    dao.runAtomic(
        true,
        conn -> {
          EventRewardLedger.recordAndGrant(
              conn, 101, P12EventSessionService.OP_EVENT_LUCKY_DRAW, "lucky_draw:record", 0L, 1, now);
          return Boolean.TRUE;
        });
    expectRejected(
        () ->
            dao.runAtomic(
                true,
                conn -> {
                  EventRewardLedger.recordAndGrant(
                      conn,
                      101,
                      P12EventSessionService.OP_EVENT_LUCKY_DRAW,
                      "lucky_draw:record",
                      0L,
                      2,
                      now + 10);
                  return Boolean.TRUE;
                }),
        "7-arg recordAndGrant must reject same-day replay with mutated count=2");
    expectRejected(
        () ->
            dao.runAtomic(
                true,
                conn -> {
                  EventRewardLedger.recordAndGrant(
                      conn,
                      101,
                      P12EventSessionService.OP_EVENT_LUCKY_DRAW,
                      "lucky_draw:record",
                      0L,
                      3,
                      now + 20);
                  return Boolean.TRUE;
                }),
        "7-arg recordAndGrant must reject same-day replay with mutated count=3");

    check(
        queryLong(
                db,
                "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
                    + "WHERE character_id=101 AND item_id='"
                    + EventRewardLedger.DEFAULT_REWARD_ITEM
                    + "'")
            == 1,
        "character 101 must receive exactly 1 item (not 6) across mutated count calls");
    check(
        queryLong(
                db,
                "SELECT count(*) FROM p12_event_reward_ledger "
                    + "WHERE character_id=101 AND event_key='lucky_draw:record'")
            == 1,
        "only 1 ledger row written for lucky_draw:record on same day");

    // POC 4B (变异 recipientOid): 同日切换 recipientOid=102 -> 103 同样必须被拒
    dao.runAtomic(
        true,
        conn -> {
          EventRewardLedger.recordAndGrant(
              conn,
              101,
              P12EventSessionService.OP_EVENT_PRESENT_READY,
              "event_present_ready",
              102L,
              1,
              now);
          return Boolean.TRUE;
        });
    expectRejected(
        () ->
            dao.runAtomic(
                true,
                conn -> {
                  EventRewardLedger.recordAndGrant(
                      conn,
                      101,
                      P12EventSessionService.OP_EVENT_PRESENT_READY,
                      "event_present_ready",
                      103L,
                      1,
                      now + 30);
                  return Boolean.TRUE;
                }),
        "7-arg recordAndGrant must reject same-day replay with mutated recipientOid=103");
    check(
        queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=102")
            == 1,
        "first recipient 102 received 1 item");
    check(
        queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=103")
            == 0,
        "second mutated recipient 103 received 0 items");

    // 显式 8 参重载传入服务端唯一步进键仍可同日合法多次发放
    String day = DailyGrants.businessDay().toString();
    dao.runAtomic(
        true,
        conn -> {
          EventRewardLedger.recordAndGrant(
              conn,
              103,
              P12EventSessionService.OP_EVENT_LUCKY_DRAW,
              "multi_step_event",
              day + ":step1",
              0L,
              1,
              now);
          EventRewardLedger.recordAndGrant(
              conn,
              103,
              P12EventSessionService.OP_EVENT_LUCKY_DRAW,
              "multi_step_event",
              day + ":step2",
              0L,
              1,
              now + 1);
          return Boolean.TRUE;
        });
    check(
        queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=103")
            == 2,
        "8-arg explicit idempotency keys still support multi-step same-day grants");
  }

  private static void testDeprecatedSessionlessOverloads() throws Exception {
    Method legacyRecordEvent =
        EventRequests.class.getMethod(
            "recordEvent", P12WaveStateDao.class, int.class, Packet.class, Map.class);
    Method legacyTimeAttack =
        EventRequests.class.getMethod(
            "timeAttack", P12WaveStateDao.class, int.class, Packet.class);
    Method legacyClaimDaily =
        EventRequests.class.getMethod(
            "claimDailyProgress",
            P12WaveStateDao.class,
            int.class,
            String.class,
            String.class,
            int.class,
            int.class);
    check(
        legacyRecordEvent.isAnnotationPresent(Deprecated.class),
        "session-less EventRequests.recordEvent must be @Deprecated");
    check(
        legacyTimeAttack.isAnnotationPresent(Deprecated.class),
        "session-less EventRequests.timeAttack must be @Deprecated");
    check(
        legacyClaimDaily.isAnnotationPresent(Deprecated.class),
        "session-less EventRequests.claimDailyProgress must be @Deprecated");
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
                  // best-effort temp cleanup
                }
              });
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l142-event-api-hardening-");
    try {
      testClaimDailyProgressActiveCharacterCheck(tempDir);
      testClaimDailyProgressSessionOverload(tempDir);
      testSevenArgDefaultIdempotencyKeyHardening(tempDir);
      testDeprecatedSessionlessOverloads();
      System.out.println(
          "{\"l142EventApiHardeningAssertions\":" + CHECKS.get() + ",\"status\":\"PASS\"}");
    } finally {
      deleteTree(tempDir);
    }
  }
}
