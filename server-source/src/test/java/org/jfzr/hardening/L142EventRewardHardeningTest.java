/* 【模块职责】安全加固回归测试：验证 EventRequests 会话/角色/收礼目标/拉黑校验与 EventRewardLedger 幂等唯一键和原子回滚。
 * 【上游入口与下游输出】使用独立临时 SQLite 库直接调用 EventRequests 与 EventRewardLedger，验证 32 线程并发重放与异常身份拦截。
 * 【线程模型与不变量】测试绝不触碰真实存档库；每次用例验证无 STATUS_LEDGER_ONLY 脏行并在结束时清理临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 EventRequests 或 EventRewardLedger 后运行本类 main。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.progression.social.EventRequests;
import org.jfzr.progression.social.EventRewardLedger;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class L142EventRewardHardeningTest {
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private L142EventRewardHardeningTest() {}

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

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "query returned no rows: " + sql);
      return rs.getString(1);
    }
  }

  private static Session makeSession(int characterId, String login, long accountId) {
    Session session = new Session("l142-test-" + characterId, null, null);
    session.characterId(characterId);
    session.account(login);
    session.accountId(accountId);
    session.playerSerial(characterId + 5000);
    return session;
  }

  private static Packet luckyDrawPacket(String eventId, int requestedCount) {
    byte[] body =
        new PacketWriter().bytes(RoleListBuilder.wstr(eventId)).u32(requestedCount).toByteArray();
    return new Packet(P12EventSessionService.OP_EVENT_LUCKY_DRAW, body);
  }

  private static Packet presentPacket(long recipientOid, int requestedCount) {
    byte[] body = new PacketWriter().u64(recipientOid).u32(requestedCount).toByteArray();
    return new Packet(P12EventSessionService.OP_EVENT_PRESENT_READY, body);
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
            + "(1, 'alice', 0), (2, 'bob', 0), (3, 'banned_acc', 1), "
            + "(4, 'blocker_acc', 0), (5, 'blocked_acc', 0), (6, 'deleted_acc', 0), (7, 'full_acc', 0)");
    exec(
        db,
        "INSERT INTO game_character(id, account_id, name, level, gold, class_id, delete_at) VALUES "
            + "(101, 1, 'Alice', 50, 10000, 1, NULL),"
            + "(102, 2, 'Bob', 50, 10000, 1, NULL),"
            + "(103, 3, 'BannedChar', 50, 10000, 1, NULL),"
            + "(104, 4, 'BlockerHero', 50, 10000, 1, NULL),"
            + "(105, 5, 'BlockedHero', 50, 10000, 1, NULL),"
            + "(106, 6, 'DeletedChar', 50, 10000, 1, '2026-01-01T00:00:00Z'),"
            + "(107, 7, 'FullBagHero', 50, 10000, 1, NULL)");
    exec(db, "INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
    exec(db, "INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
    exec(
        db,
        "INSERT INTO ItemInfo VALUES(5, '"
            + EventRewardLedger.DEFAULT_REWARD_ITEM
            + "', 'CONSUME_TAB', 99, 5, 'MIDDLE', 0.0)");
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
            + "option_choice) VALUES(107,1,0,9001,0,'"
            + EventRewardLedger.DEFAULT_REWARD_ITEM
            + "',5,'MIDDLE',0.0,5,0,1,'')");
  }

  private static void testConcurrentReplay32Threads(Path dir) throws Exception {
    Database db = new Database(dir.resolve("concurrent.db").toString());
    seedFullSchema(db);
    P12WaveStateDao dao = new P12WaveStateDao(db);

    int threads = 32;
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger succeeded = new AtomicInteger();
    AtomicInteger rejected = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    List<Future<?>> futures = new ArrayList<>(threads);
    String sharedIdemKey = "replay-32-key-001";
    long now = System.currentTimeMillis();

    try {
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  try {
                    start.await();
                    dao.runAtomic(
                        true,
                        conn -> {
                          EventRewardLedger.recordAndGrant(
                              conn,
                              101,
                              P12EventSessionService.OP_EVENT_LUCKY_DRAW,
                              "lucky_draw:record",
                              sharedIdemKey,
                              0L,
                              1,
                              now);
                          return Boolean.TRUE;
                        });
                    succeeded.incrementAndGet();
                  } catch (BusinessRejectionException e) {
                    rejected.incrementAndGet();
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                }));
      }
      ready.await();
      start.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }

    check(succeeded.get() == 1, "32-thread replay must succeed exactly once, got " + succeeded.get());
    check(rejected.get() == 31, "32-thread replay must reject 31 times, got " + rejected.get());
    check(
        queryLong(
                db,
                "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
                    + "WHERE character_id=101 AND item_id='"
                    + EventRewardLedger.DEFAULT_REWARD_ITEM
                    + "'")
            == 1,
        "32-thread replay must grant exactly 1 item");
    check(
        queryLong(
                db,
                "SELECT count(*) FROM p12_event_reward_ledger "
                    + "WHERE character_id=101 AND idempotency_key='"
                    + sharedIdemKey
                    + "' AND grant_status='GRANTED'")
            == 1,
        "32-thread replay must write exactly 1 GRANTED ledger row");
    check(
        queryLong(
                db,
                "SELECT count(*) FROM p12_event_reward_ledger WHERE grant_status='LEDGER_ONLY'")
            == 0,
        "no LEDGER_ONLY rows allowed after concurrent replay");
  }

  private static void testLegacySchemaUpgrade(Path dir) throws Exception {
    Database db = new Database(dir.resolve("upgrade.db").toString());
    seedFullSchema(db);
    exec(
        db,
        "CREATE TABLE p12_event_reward_ledger ("
            + "ledger_id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,"
            + "opcode INTEGER NOT NULL,"
            + "event_key TEXT NOT NULL,"
            + "recipient_oid INTEGER NOT NULL DEFAULT 0,"
            + "claim_count INTEGER NOT NULL,"
            + "reward_item_id TEXT NOT NULL DEFAULT '',"
            + "reward_qty INTEGER NOT NULL DEFAULT 0,"
            + "grant_status TEXT NOT NULL,"
            + "created_at INTEGER NOT NULL)");
    // Seed 2 historical rows with same (character_id, opcode, event_key) before upgrade.
    exec(
        db,
        "INSERT INTO p12_event_reward_ledger "
            + "(character_id,opcode,event_key,recipient_oid,claim_count,reward_item_id,reward_qty,grant_status,created_at) "
            + "VALUES (101, 24584, 'lucky_draw:record', 0, 1, 'Event_Bind_EnhanceStone', 1, 'GRANTED', 1000),"
            + "       (101, 24584, 'lucky_draw:record', 0, 1, 'Event_Bind_EnhanceStone', 1, 'GRANTED', 2000)");

    P12WaveStateDao dao = new P12WaveStateDao(db);
    dao.runAtomic(
        true,
        conn -> {
          EventRewardLedger.recordAndGrant(
              conn,
              101,
              P12EventSessionService.OP_EVENT_LUCKY_DRAW,
              "lucky_draw:record",
              "upgraded-key-1",
              0L,
              1,
              3000L);
          return Boolean.TRUE;
        });
    check(
        queryLong(db, "SELECT count(*) FROM p12_event_reward_ledger WHERE character_id=101") == 3,
        "legacy rows preserved and upgraded row inserted");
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
                      "upgraded-key-1",
                      0L,
                      1,
                      4000L);
                  return Boolean.TRUE;
                }),
        "duplicate idempotency_key rejected after legacy table upgrade");
  }

  private static void testActorAndRecipientHardening(Path dir) throws Exception {
    Database db = new Database(dir.resolve("hardening.db").toString());
    seedFullSchema(db);
    P12WaveStateDao dao = new P12WaveStateDao(db);
    // Ensure p12_friend_relation, p12_progression_state, and p12_event_reward_ledger exist.
    dao.runAtomic(
        true,
        conn -> {
          EventRewardLedger.ensureSchema(conn);
          return Boolean.TRUE;
        });
    // Mutual block setup: 104 blocked Alice (101); Alice (101) blocked BlockedHero (105).
    exec(
        db,
        "INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) VALUES "
            + "(104, 'Alice', 'BLOCKED', '', 1000),"
            + "(101, 'BlockedHero', 'BLOCKED', '', 1000)");
    // Seed time attack READY rows for 101, 103, 106.
    exec(
        db,
        "INSERT INTO p12_progression_state(character_id,state_key,state_value,updated_at) VALUES "
            + "(101, 'special_time_attack_state', 'READY', 1000),"
            + "(103, 'special_time_attack_state', 'READY', 1000),"
            + "(106, 'special_time_attack_state', 'READY', 1000)");

    Session alice = makeSession(101, "alice", 1L);
    Session banned = makeSession(103, "banned_acc", 3L);
    Session deleted = makeSession(106, "deleted_acc", 6L);

    // 1. Soft-deleted 106 attempting to present to banned 103 with requestedCount=5 (both signatures).
    Map<String, Object> badReply = new LinkedHashMap<>();
    expectRejected(
        () -> EventRequests.recordEvent(dao, 106, deleted, presentPacket(103L, 5), badReply),
        "soft-deleted 106 with session cannot present to banned 103");
    expectRejected(
        () -> EventRequests.recordEvent(dao, 106, presentPacket(103L, 5), badReply),
        "soft-deleted 106 legacy overload cannot present to banned 103");
    check(badReply.isEmpty(), "rejected present leaves reply empty");

    // 2. Banned 103 cannot claim lucky draw or present (both signatures).
    expectRejected(
        () -> EventRequests.recordEvent(dao, 103, banned, luckyDrawPacket("record", 1), badReply),
        "banned 103 with session cannot claim lucky draw");
    expectRejected(
        () -> EventRequests.recordEvent(dao, 103, luckyDrawPacket("record", 1), badReply),
        "banned 103 legacy overload cannot claim lucky draw");

    // 3. Session mismatch and null session on Session-bound overload rejected.
    expectRejected(
        () -> EventRequests.recordEvent(dao, 102, alice, luckyDrawPacket("record", 1), badReply),
        "mismatched session (alice -> 102) rejected");
    expectRejected(
        () -> EventRequests.recordEvent(dao, 101, null, luckyDrawPacket("record", 1), badReply),
        "null session on Session-bound recordEvent rejected");

    // 4. OP_EVENT_PRESENT_READY target validation: nonexistent, banned, deleted, self, blocked (both directions).
    expectRejected(
        () -> EventRequests.recordEvent(dao, 101, alice, presentPacket(999L, 5), badReply),
        "nonexistent recipient 999 rejected");
    expectRejected(
        () -> EventRequests.recordEvent(dao, 101, alice, presentPacket(103L, 5), badReply),
        "banned recipient 103 rejected");
    expectRejected(
        () -> EventRequests.recordEvent(dao, 101, alice, presentPacket(106L, 5), badReply),
        "soft-deleted recipient 106 rejected");
    expectRejected(
        () -> EventRequests.recordEvent(dao, 101, alice, presentPacket(101L, 5), badReply),
        "self-gift 101 -> 101 rejected");
    expectRejected(
        () -> EventRequests.recordEvent(dao, 101, alice, presentPacket(104L, 5), badReply),
        "recipient 104 who blocked actor rejected");
    expectRejected(
        () -> EventRequests.recordEvent(dao, 101, alice, presentPacket(105L, 5), badReply),
        "recipient 105 blocked by actor rejected");
    // Full bag recipient 107 rolls back daily participation and progress cleanly.
    expectRejected(
        () -> EventRequests.recordEvent(dao, 101, alice, presentPacket(107L, 5), badReply),
        "full-bag recipient 107 rolls back atomically");

    check(
        dao.loadEventProgress(101, "event_present_ready") == 0,
        "failed present attempts did not increment sender 101 progress");
    check(
        queryLong(
                db,
                "SELECT count(*) FROM p12_event_reward_ledger WHERE grant_status='LEDGER_ONLY'")
            == 0,
        "failed present attempts wrote zero LEDGER_ONLY rows");
    check(
        queryLong(
                db,
                "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=103")
            == 0,
        "banned 103 received 0 items");

    // 5. Legitimate present from 101 to 102 with forged requestedCount=5 must echo ReceiveCount=1.
    Map<String, Object> okReply = new LinkedHashMap<>();
    EventRequests.recordEvent(dao, 101, alice, presentPacket(102L, 5), okReply);
    check(Long.valueOf(102L).equals(okReply.get("TargetOidPlayer")), "TargetOidPlayer == 102");
    check(
        Integer.valueOf(1).equals(okReply.get("ReceiveCount")),
        "ReceiveCount must equal actual granted step 1, not forged 5");
    check(
        queryLong(
                db,
                "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
                    + "WHERE character_id=102 AND item_id='"
                    + EventRewardLedger.DEFAULT_REWARD_ITEM
                    + "'")
            == 1,
        "recipient 102 actually received 1 item");
    check(
        queryLong(
                db,
                "SELECT count(*) FROM p12_event_reward_ledger "
                    + "WHERE character_id=101 AND recipient_oid=102 AND grant_status='GRANTED' AND reward_qty=1")
            == 1,
        "legitimate present wrote 1 GRANTED ledger row with qty=1");

    // Same-day replay rejected cleanly.
    expectRejected(
        () -> EventRequests.recordEvent(dao, 101, alice, presentPacket(102L, 1), new LinkedHashMap<>()),
        "same-day replay of present rejected");

    // 6. timeAttack rejects soft-deleted 106, banned 103, mismatched session; allows valid 101.
    Packet taReward = new Packet(P12EventSessionService.OP_PREVENT_LEAVING_REWARD, new byte[0]);
    expectRejected(
        () -> EventRequests.timeAttack(dao, 106, deleted, taReward),
        "soft-deleted 106 rejected on timeAttack(session)");
    expectRejected(
        () -> EventRequests.timeAttack(dao, 106, taReward),
        "soft-deleted 106 rejected on timeAttack(legacy)");
    expectRejected(
        () -> EventRequests.timeAttack(dao, 103, banned, taReward),
        "banned 103 rejected on timeAttack(session)");
    expectRejected(
        () -> EventRequests.timeAttack(dao, 103, taReward),
        "banned 103 rejected on timeAttack(legacy)");
    expectRejected(
        () -> EventRequests.timeAttack(dao, 101, makeSession(102, "bob", 2L), taReward),
        "mismatched session rejected on timeAttack");
    expectRejected(
        () -> EventRequests.timeAttack(dao, 101, null, taReward),
        "null session rejected on timeAttack(session)");

    EventRequests.timeAttack(dao, 101, alice, taReward);
    check(
        "CLAIMED"
            .equals(
                queryString(
                    db,
                    "SELECT state_value FROM p12_progression_state "
                        + "WHERE character_id=101 AND state_key='special_time_attack_state'")),
        "valid 101 transitioned timeAttack to CLAIMED");
    check(
        "READY"
            .equals(
                queryString(
                    db,
                    "SELECT state_value FROM p12_progression_state "
                        + "WHERE character_id=103 AND state_key='special_time_attack_state'")),
        "banned 103 timeAttack state remained READY");
    check(
        "READY"
            .equals(
                queryString(
                    db,
                    "SELECT state_value FROM p12_progression_state "
                        + "WHERE character_id=106 AND state_key='special_time_attack_state'")),
        "soft-deleted 106 timeAttack state remained READY");
  }

  private static void testFailClosedWithoutInventorySchema(Path dir) throws Exception {
    Database db = new Database(dir.resolve("minimal.db").toString());
    P12WaveStateDao dao = new P12WaveStateDao(db);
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
                      "minimal-key-1",
                      0L,
                      1,
                      System.currentTimeMillis());
                  return Boolean.TRUE;
                }),
        "EventRewardLedger must fail closed when inventory schema is missing");
    // Verify no STATUS_LEDGER_ONLY row was persisted.
    try (Connection conn = db.open()) {
      EventRewardLedger.ensureSchema(conn);
    }
    check(
        queryLong(db, "SELECT count(*) FROM p12_event_reward_ledger") == 0,
        "fail-closed minimal DB leaves 0 rows in p12_event_reward_ledger");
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
    Path tempDir = Files.createTempDirectory("l142-event-reward-hardening-");
    try {
      testConcurrentReplay32Threads(tempDir);
      testLegacySchemaUpgrade(tempDir);
      testActorAndRecipientHardening(tempDir);
      testFailClosedWithoutInventorySchema(tempDir);
      System.out.println(
          "{\"l142EventRewardHardeningAssertions\":" + CHECKS.get() + ",\"status\":\"PASS\"}");
    } finally {
      deleteTree(tempDir);
    }
  }
}
