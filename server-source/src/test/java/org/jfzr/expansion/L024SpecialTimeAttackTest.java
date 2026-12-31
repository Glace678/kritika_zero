/* 【模块职责】全量回归验证 L024 7 类特殊竞速条件、在线 5 分钟免条件阻断、过期边界、8 线程并发防重与隐藏词缀护栏。
 * 【上游入口与下游输出】main 在隔离临时 SQLite 库驱动 L024SpecialTimeAttackService，输出 JSON 断言统计。
 * 【线程模型与不变量】每个场景使用独立临时库并显式清理；并发场景使用 CountDownLatch 同步 8 线程同时抢领。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建后运行 java -ea -cp ... org.jfzr.expansion.L024SpecialTimeAttackTest。
 */

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l024.L024ExplorationBuffGate;
import org.jfzr.expansion.l024.L024ExplorationBuffGate.AppliedBuff;
import org.jfzr.expansion.l024.L024ExplorationBuffGate.BuffPolicy;
import org.jfzr.expansion.l024.L024SpecialTimeAttackCodec;
import org.jfzr.expansion.l024.L024SpecialTimeAttackCodec.ChangeEvent;
import org.jfzr.expansion.l024.L024SpecialTimeAttackConditionEvaluator;
import org.jfzr.expansion.l024.L024SpecialTimeAttackConditionEvaluator.EvaluationResult;
import org.jfzr.expansion.l024.L024SpecialTimeAttackConditionEvaluator.MissionEvent;
import org.jfzr.expansion.l024.L024SpecialTimeAttackService;
import org.jfzr.expansion.l024.L024SpecialTimeAttackService.ClaimOutcome;
import org.jfzr.expansion.l024.L024SpecialTimeAttackStore.Status;
import org.jfzr.expansion.l024.L024SpecialTimeAttackStore.TimeAttackRow;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Award;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Condition;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Mission;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Rule;

/** Comprehensive regression test for L024 special time-attack rule engine and 0x15A9 handler. */
public final class L024SpecialTimeAttackTest {
  private static final byte[] EMPTY = new byte[0];
  private static final String ITEM_STONE = "L024_EnhanceStone";
  private static final String ITEM_POTION = "L024_StaminaPotion";
  private static int assertions;

  private L024SpecialTimeAttackTest() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L024SpecialTimeAttackTest failed: " + label);
    }
  }

  private static Map<String, Rule> buildSevenMissionRules() {
    Map<String, Rule> rules = new LinkedHashMap<>();
    rules.put(
        "TA_START",
        new Rule(
            "TA_START", "Start Stage", "Enter target stage", "GRP_STAGE", List.of(),
            new Condition(Mission.START_STAGE, List.of("STG_01"), List.of("NORMAL"), 0, 1, 1, 10, 70),
            List.of(new Award("BUFF_STAGE_START", 1)),
            List.of(new Award(ITEM_STONE, 2))));
    rules.put(
        "TA_CLEAR",
        new Rule(
            "TA_CLEAR", "Clear Stage", "Clear target stage", "GRP_CLEAR", List.of(),
            new Condition(Mission.CLEAR_STAGE, List.of("STG_02"), List.of("MASTER"), 0, 1, 1, 20, 70),
            List.of(new Award("BUFF_STAGE_CLEAR", 2)),
            List.of(new Award(ITEM_STONE, 3))));
    rules.put(
        "TA_FATIGUE",
        new Rule(
            "TA_FATIGUE", "Spend Fatigue", "Spend 30 fatigue", "GRP_FATIGUE", List.of(),
            new Condition(Mission.FATIGUE, List.of(), List.of(), 30, 2, 1, 1, 70),
            List.of(new Award("BUFF_FATIGUE_SURGE", 1)),
            List.of(new Award(ITEM_POTION, 2))));
    rules.put(
        "TA_ENHANCE",
        new Rule(
            "TA_ENHANCE", "Enhance", "Enhance once", "GRP_ENHANCE", List.of(),
            new Condition(Mission.ENHANCE, List.of(), List.of(), 0, 1, 1, 15, 70),
            List.of(new Award("BUFF_SMITH_BLESS", 1)),
            List.of(new Award(ITEM_STONE, 1))));
    rules.put(
        "TA_MARKET",
        new Rule(
            "TA_MARKET", "Market", "Use auction market", "GRP_MARKET", List.of(),
            new Condition(Mission.MARKET, List.of(), List.of(), 0, 1, 1, 15, 70),
            List.of(new Award("BUFF_MERCHANT_LUCK", 1)),
            List.of(new Award(ITEM_POTION, 1))));
    rules.put(
        "TA_FISHING",
        new Rule(
            "TA_FISHING", "Fishing", "Complete fishing", "GRP_FISHING", List.of(),
            new Condition(Mission.FISHING, List.of(), List.of(), 0, 1, 1, 10, 70),
            List.of(new Award("BUFF_ANGLER_FOCUS", 1)),
            List.of(new Award(ITEM_POTION, 1))));
    rules.put(
        "TA_AUTOHUNT",
        new Rule(
            "TA_AUTOHUNT", "AutoHunting", "Run auto hunting", "GRP_AUTOHUNT", List.of(),
            new Condition(Mission.AUTOHUNTING, List.of(), List.of(), 0, 1, 1, 30, 70),
            List.of(new Award("BUFF_HUNTER_HASTE", 1)),
            List.of(new Award(ITEM_STONE, 4))));
    return rules;
  }

  private static void seedStockTables(Database db, int maxPossession, int... characterIds)
      throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, level INTEGER, "
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT)");
      for (int id : characterIds) {
        st.execute(
            "INSERT INTO game_character(id, account_id, name, level, gold, dia) "
                + "VALUES (" + id + ", " + id + ", 'L024Hero" + id + "', 50, 1000, 0)");
      }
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
          "INSERT INTO ItemInfo VALUES (101, '" + ITEM_STONE + "', 'MATERIAL', 99, "
              + maxPossession + ", 'RARE', 100.0)");
      st.execute(
          "INSERT INTO ItemInfo VALUES (102, '" + ITEM_POTION + "', 'MATERIAL', 99, "
              + maxPossession + ", 'RARE', 100.0)");
    }
  }

  private static int queryItemCount(Database db, int characterId, String itemId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                    + "WHERE character_id = ? AND item_id = ?")) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static List<AppliedBuff> queryActiveBuffs(
      Database db, L024ExplorationBuffGate gate, int characterId, long nowMs) throws SQLException {
    try (Connection conn = db.open()) {
      return gate.listActiveBuffs(conn, characterId, nowMs);
    }
  }

  private static int decodeReplyResult(Packet packet) {
    check(
        packet != null && packet.opcode() == L024SpecialTimeAttackService.S2C_SPECIAL_TIME_ATTACK_REWARD_RESULT,
        "reply packet opcode must be 0x2B70");
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeS2c(
            L024SpecialTimeAttackService.S2C_SPECIAL_TIME_ATTACK_REWARD_RESULT, packet.body());
    return ((Number) decoded.get("Result")).intValue();
  }

  private static void verifyAllSevenMissions(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l024-seven-missions.db");
    int[] chars = {1001, 1002, 1003, 1004, 1005, 1006, 1007};
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, 99, chars);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L024SpecialTimeAttackService service = new L024SpecialTimeAttackService(buildSevenMissionRules(), null);
      long t0 = 1_700_000_000_000L;

      // 1. START_STAGE (also verify wrong stage/tab and out-of-range level do not complete)
      service.activateMission(dao, 1001, 50, "TA_START", t0);
      TimeAttackRow r1 = service.recordMissionEvent(
          dao, 1001, "TA_START", MissionEvent.startStage(50, "WRONG_STG", "NORMAL", t0 + 1_000L));
      check(!r1.isComplete(), "START_STAGE wrong stage rejected");
      r1 = service.recordMissionEvent(
          dao, 1001, "TA_START", MissionEvent.startStage(50, "STG_01", "WRONG_TAB", t0 + 2_000L));
      check(!r1.isComplete(), "START_STAGE wrong tab rejected");
      r1 = service.recordMissionEvent(
          dao, 1001, "TA_START", MissionEvent.startStage(5, "STG_01", "NORMAL", t0 + 3_000L));
      check(!r1.isComplete(), "START_STAGE level below minimum rejected");
      r1 = service.recordMissionEvent(
          dao, 1001, "TA_START", MissionEvent.startStage(50, "STG_01", "NORMAL", t0 + 4_000L));
      check(r1.isComplete(), "START_STAGE valid event completes");
      ClaimOutcome c1 = service.claimReward(dao, 1001, "TA_START", t0 + 5_000L);
      check(c1.succeeded() && decodeReplyResult(c1.replyPacket()) == 0, "START_STAGE claim Result=0");
      check(queryItemCount(db, 1001, ITEM_STONE) == 2, "START_STAGE granted 2 stones");
      check(queryActiveBuffs(db, service.buffGate(), 1001, t0 + 5_000L).size() == 1, "START_STAGE granted buff");

      // 2. CLEAR_STAGE
      service.activateMission(dao, 1002, 50, "TA_CLEAR", t0);
      TimeAttackRow r2 = service.recordMissionEvent(
          dao, 1002, "TA_CLEAR", MissionEvent.clearStage(50, "STG_02", "MASTER", 8, t0 + 1_000L));
      check(r2.isComplete(), "CLEAR_STAGE valid event completes");
      ClaimOutcome c2 = service.claimReward(dao, 1002, "TA_CLEAR", t0 + 2_000L);
      check(c2.succeeded() && decodeReplyResult(c2.replyPacket()) == 0, "CLEAR_STAGE claim Result=0");
      check(queryItemCount(db, 1002, ITEM_STONE) == 3, "CLEAR_STAGE granted 3 stones");

      // 3. FATIGUE (multi-step cumulative spentFatigue: 10 + 15 = 25 < 30, then +5 = 30 -> complete)
      service.activateMission(dao, 1003, 50, "TA_FATIGUE", t0);
      TimeAttackRow r3 = service.recordMissionEvent(
          dao, 1003, "TA_FATIGUE", MissionEvent.fatigue(50, 10, t0 + 1_000L));
      check(!r3.isComplete() && r3.spentFatigue() == 10, "FATIGUE step 1 = 10/30");
      r3 = service.recordMissionEvent(
          dao, 1003, "TA_FATIGUE", MissionEvent.fatigue(50, 15, t0 + 2_000L));
      check(!r3.isComplete() && r3.spentFatigue() == 25, "FATIGUE step 2 = 25/30");
      r3 = service.recordMissionEvent(
          dao, 1003, "TA_FATIGUE", MissionEvent.fatigue(50, 5, t0 + 3_000L));
      check(r3.isComplete() && r3.spentFatigue() == 30, "FATIGUE step 3 = 30/30 complete");
      ClaimOutcome c3 = service.claimReward(dao, 1003, "TA_FATIGUE", t0 + 4_000L);
      check(c3.succeeded() && decodeReplyResult(c3.replyPacket()) == 0, "FATIGUE claim Result=0");
      check(queryItemCount(db, 1003, ITEM_POTION) == 2, "FATIGUE granted 2 potions");

      // 4. ENHANCE
      service.activateMission(dao, 1004, 50, "TA_ENHANCE", t0);
      TimeAttackRow r4 = service.recordMissionEvent(
          dao, 1004, "TA_ENHANCE", MissionEvent.enhance(50, t0 + 1_000L));
      check(r4.isComplete(), "ENHANCE completes");
      ClaimOutcome c4 = service.claimReward(dao, 1004, "TA_ENHANCE", t0 + 2_000L);
      check(c4.succeeded() && queryItemCount(db, 1004, ITEM_STONE) == 1, "ENHANCE claim granted 1 stone");

      // 5. MARKET
      service.activateMission(dao, 1005, 50, "TA_MARKET", t0);
      TimeAttackRow r5 = service.recordMissionEvent(
          dao, 1005, "TA_MARKET", MissionEvent.market(50, t0 + 1_000L));
      check(r5.isComplete(), "MARKET completes");
      ClaimOutcome c5 = service.claimReward(dao, 1005, "TA_MARKET", t0 + 2_000L);
      check(c5.succeeded() && queryItemCount(db, 1005, ITEM_POTION) == 1, "MARKET claim granted 1 potion");

      // 6. FISHING
      service.activateMission(dao, 1006, 50, "TA_FISHING", t0);
      TimeAttackRow r6 = service.recordMissionEvent(
          dao, 1006, "TA_FISHING", MissionEvent.fishing(50, t0 + 1_000L));
      check(r6.isComplete(), "FISHING completes");
      ClaimOutcome c6 = service.claimReward(dao, 1006, "TA_FISHING", t0 + 2_000L);
      check(c6.succeeded() && queryItemCount(db, 1006, ITEM_POTION) == 1, "FISHING claim granted 1 potion");

      // 7. AUTOHUNTING
      service.activateMission(dao, 1007, 50, "TA_AUTOHUNT", t0);
      TimeAttackRow r7 = service.recordMissionEvent(
          dao, 1007, "TA_AUTOHUNT", MissionEvent.autoHunting(50, t0 + 1_000L));
      check(r7.isComplete(), "AUTOHUNTING completes");
      ClaimOutcome c7 = service.claimReward(dao, 1007, "TA_AUTOHUNT", t0 + 2_000L);
      check(c7.succeeded() && queryItemCount(db, 1007, ITEM_STONE) == 4, "AUTOHUNTING claim granted 4 stones");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyOnlineFiveMinutesBypassBlocked(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l024-online-bypass.db");
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, 99, 2001, 2002);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L024SpecialTimeAttackService service = new L024SpecialTimeAttackService(buildSevenMissionRules(), null);

      // Session online for > 10 minutes (far exceeding old 5-minute bypass)
      Session idleSession = new Session("l024-idle-2001", null, null);
      idleSession.characterId(2001);
      long nowMs = Instant.now().toEpochMilli() + 600_000L;

      // Case A: no mission row at all -> handle 0x15A9 rejects with non-zero Result
      Map<String, Object> overridesA = new LinkedHashMap<>();
      service.handle(
          dao,
          2001,
          idleSession,
          new Packet(L024SpecialTimeAttackService.OP_REQUEST_SPECIAL_TIME_ATTACK_REWARD, EMPTY),
          overridesA,
          nowMs);
      int resultA = ((Number) overridesA.get("Result")).intValue();
      check(resultA == L024SpecialTimeAttackService.RESULT_NOT_FOUND, "online >5m with no row rejected");
      check(queryItemCount(db, 2001, ITEM_STONE) == 0, "online >5m no row grants 0 items");

      // Case B: mission activated but 0 fatigue spent -> handle 0x15A9 rejects with RESULT_NOT_COMPLETE
      service.activateMission(dao, 2002, 50, "TA_FATIGUE", nowMs - 400_000L);
      Session idleSession2 = new Session("l024-idle-2002", null, null);
      idleSession2.characterId(2002);
      Map<String, Object> overridesB = new LinkedHashMap<>();
      service.handle(
          dao,
          2002,
          idleSession2,
          new Packet(L024SpecialTimeAttackService.OP_REQUEST_SPECIAL_TIME_ATTACK_REWARD, EMPTY),
          overridesB,
          nowMs);
      int resultB = ((Number) overridesB.get("Result")).intValue();
      check(resultB == L024SpecialTimeAttackService.RESULT_NOT_COMPLETE, "online >5m incomplete mission rejected");
      check(queryItemCount(db, 2002, ITEM_POTION) == 0, "online >5m incomplete grants 0 items");
      check(queryActiveBuffs(db, service.buffGate(), 2002, nowMs).isEmpty(), "online >5m incomplete grants 0 buffs");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyExpirationBoundaries(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l024-expiry.db");
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, 99, 3001, 3002);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L024SpecialTimeAttackService service = new L024SpecialTimeAttackService(buildSevenMissionRules(), null);
      long t0 = 1_700_000_000_000L;
      long endMs = t0 + TimeUnit.HOURS.toMillis(1);

      // Boundary 1: nowMs == endTimeMs -> rejected & liquidated to expired
      service.activateMission(dao, 3001, 50, "TA_ENHANCE", t0);
      service.recordMissionEvent(dao, 3001, "TA_ENHANCE", MissionEvent.enhance(50, t0 + 10_000L));
      ClaimOutcome atBoundary = service.claimReward(dao, 3001, "TA_ENHANCE", endMs);
      check(
          atBoundary.resultCode() == L024SpecialTimeAttackService.RESULT_EXPIRED
              && decodeReplyResult(atBoundary.replyPacket()) == L024SpecialTimeAttackService.RESULT_EXPIRED,
          "nowMs == endTimeMs rejected as expired");
      TimeAttackRow row3001 = service.loadRow(dao, 3001, "TA_ENHANCE");
      check(row3001.isExpired() && !row3001.isReward(), "nowMs == endTimeMs liquidated to is_expired=1");
      check(queryItemCount(db, 3001, ITEM_STONE) == 0, "nowMs == endTimeMs grants 0 items");

      // Boundary 2: nowMs > endTimeMs -> rejected & liquidated to expired
      service.activateMission(dao, 3002, 50, "TA_ENHANCE", t0);
      service.recordMissionEvent(dao, 3002, "TA_ENHANCE", MissionEvent.enhance(50, t0 + 10_000L));
      ClaimOutcome afterBoundary = service.claimReward(dao, 3002, "TA_ENHANCE", endMs + 1L);
      check(
          afterBoundary.resultCode() == L024SpecialTimeAttackService.RESULT_EXPIRED,
          "nowMs > endTimeMs rejected as expired");
      TimeAttackRow row3002 = service.loadRow(dao, 3002, "TA_ENHANCE");
      check(row3002.isExpired() && !row3002.isReward(), "nowMs > endTimeMs liquidated to is_expired=1");
      check(queryItemCount(db, 3002, ITEM_STONE) == 0, "nowMs > endTimeMs grants 0 items");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyConcurrentEightThreadClaim(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l024-concurrency.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedStockTables(db, 99, 4001);
        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        L024SpecialTimeAttackService service =
            new L024SpecialTimeAttackService(buildSevenMissionRules(), null);
        long t0 = 1_700_000_000_000L;
        service.activateMission(dao, 4001, 50, "TA_AUTOHUNT", t0);
        service.recordMissionEvent(
            dao, 4001, "TA_AUTOHUNT", MissionEvent.autoHunting(50, t0 + 1_000L));

        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger(0);
        AtomicInteger failures = new AtomicInteger(0);

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
          List<Future<ClaimOutcome>> futures = new ArrayList<>(threads);
          for (int i = 0; i < threads; i++) {
            Callable<ClaimOutcome> task = () -> {
              ready.countDown();
              start.await();
              ClaimOutcome outcome = service.claimReward(dao, 4001, "TA_AUTOHUNT", t0 + 2_000L);
              if (outcome.succeeded()) {
                successes.incrementAndGet();
              } else {
                failures.incrementAndGet();
              }
              return outcome;
            };
            futures.add(pool.submit(task));
          }
          check(ready.await(5, TimeUnit.SECONDS), "all 8 threads ready");
          start.countDown();
          for (Future<ClaimOutcome> f : futures) {
            ClaimOutcome outcome = f.get(10, TimeUnit.SECONDS);
            check(outcome != null && outcome.replyPacket() != null, "concurrent thread received 0x2B70");
          }
        } finally {
          pool.shutdownNow();
        }

        check(successes.get() == 1, "8-thread race succeeds exactly 1 time, got " + successes.get());
        check(failures.get() == 7, "8-thread race rejects exactly 7 times, got " + failures.get());
        check(queryItemCount(db, 4001, ITEM_STONE) == 4, "8-thread race grants exactly 1x items (4)");
        check(
            queryActiveBuffs(db, service.buffGate(), 4001, t0 + 2_000L).size() == 1,
            "8-thread race grants exactly 1x buff");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyBuffGuardrailAndRollback(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l024-buff-gate.db");
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, 3, 5001, 5002, 5003, 5004);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long t0 = 1_700_000_000_000L;

      Map<String, Rule> rules = new LinkedHashMap<>();
      rules.put(
          "TA_ILLEGAL_BUFF",
          new Rule(
              "TA_ILLEGAL_BUFF", "Illegal Buff", "Unlisted buff", "GRP_X", List.of(),
              new Condition(Mission.ENHANCE, List.of(), List.of(), 0, 1, 1, 1, 70),
              List.of(new Award("BUFF_UNLISTED_HACK", 1)),
              List.of(new Award(ITEM_STONE, 2))));
      rules.put(
          "TA_MUTEX_A",
          new Rule(
              "TA_MUTEX_A", "Mutex A", "Group M buff A", "GRP_MUTEX", List.of(),
              new Condition(Mission.ENHANCE, List.of(), List.of(), 0, 1, 1, 1, 70),
              List.of(new Award("BUFF_MUTEX_A", 1)),
              List.of(new Award(ITEM_STONE, 1))));
      rules.put(
          "TA_MUTEX_B",
          new Rule(
              "TA_MUTEX_B", "Mutex B", "Group M buff B", "GRP_MUTEX", List.of(),
              new Condition(Mission.MARKET, List.of(), List.of(), 0, 1, 1, 1, 70),
              List.of(new Award("BUFF_MUTEX_B", 1)),
              List.of(new Award(ITEM_STONE, 1))));
      rules.put(
          "TA_OVER_LEVEL",
          new Rule(
              "TA_OVER_LEVEL", "Over Level", "Exceeds maxLevel", "GRP_Y", List.of(),
              new Condition(Mission.FISHING, List.of(), List.of(), 0, 1, 1, 1, 70),
              List.of(new Award("BUFF_MUTEX_A", 9)),
              List.of(new Award(ITEM_STONE, 1))));
      rules.put(
          "TA_INV_FULL",
          new Rule(
              "TA_INV_FULL", "Inv Full", "Exceeds MaxPossessionLimit=3", "GRP_Z", List.of(),
              new Condition(Mission.FISHING, List.of(), List.of(), 0, 1, 1, 1, 70),
              List.of(new Award("BUFF_MUTEX_A", 1)),
              List.of(new Award(ITEM_STONE, 5))));

      Map<String, BuffPolicy> whitelist = new LinkedHashMap<>();
      whitelist.put("BUFF_MUTEX_A", new BuffPolicy("BUFF_MUTEX_A", "GRP_MUTEX", 2, 3_600_000L));
      whitelist.put("BUFF_MUTEX_B", new BuffPolicy("BUFF_MUTEX_B", "GRP_MUTEX", 2, 3_600_000L));
      L024ExplorationBuffGate gate = new L024ExplorationBuffGate(whitelist, 1, 4);
      L024SpecialTimeAttackService service = new L024SpecialTimeAttackService(rules, gate);

      // 1. Non-whitelisted buff rejected + full rollback (is_reward=0, items=0)
      service.activateMission(dao, 5001, 50, "TA_ILLEGAL_BUFF", t0);
      service.recordMissionEvent(dao, 5001, "TA_ILLEGAL_BUFF", MissionEvent.enhance(50, t0 + 1_000L));
      ClaimOutcome illegal = service.claimReward(dao, 5001, "TA_ILLEGAL_BUFF", t0 + 2_000L);
      check(!illegal.succeeded(), "non-whitelisted buff rejected");
      check(!service.loadRow(dao, 5001, "TA_ILLEGAL_BUFF").isReward(), "non-whitelisted buff rolls back is_reward");
      check(queryItemCount(db, 5001, ITEM_STONE) == 0, "non-whitelisted buff rolls back items");

      // 2. Mutex-group cap (max 1 active in GRP_MUTEX): A succeeds, B rejected + full rollback
      service.activateMission(dao, 5002, 50, "TA_MUTEX_A", t0);
      service.recordMissionEvent(dao, 5002, "TA_MUTEX_A", MissionEvent.enhance(50, t0 + 1_000L));
      ClaimOutcome mutexA = service.claimReward(dao, 5002, "TA_MUTEX_A", t0 + 2_000L);
      check(mutexA.succeeded(), "first mutex-group buff succeeds");

      service.activateMission(dao, 5002, 50, "TA_MUTEX_B", t0);
      service.recordMissionEvent(dao, 5002, "TA_MUTEX_B", MissionEvent.market(50, t0 + 3_000L));
      ClaimOutcome mutexB = service.claimReward(dao, 5002, "TA_MUTEX_B", t0 + 4_000L);
      check(!mutexB.succeeded(), "second mutex-group buff blocked by cap");
      check(!service.loadRow(dao, 5002, "TA_MUTEX_B").isReward(), "mutex-group rejection rolls back is_reward");
      check(queryItemCount(db, 5002, ITEM_STONE) == 1, "mutex-group rejection rolls back second item grant");
      check(queryActiveBuffs(db, gate, 5002, t0 + 4_000L).size() == 1, "only 1 buff active in mutex group");

      // 3. Over-level buff rejected + rollback
      service.activateMission(dao, 5003, 50, "TA_OVER_LEVEL", t0);
      service.recordMissionEvent(dao, 5003, "TA_OVER_LEVEL", MissionEvent.fishing(50, t0 + 1_000L));
      ClaimOutcome overLv = service.claimReward(dao, 5003, "TA_OVER_LEVEL", t0 + 2_000L);
      check(!overLv.succeeded() && queryItemCount(db, 5003, ITEM_STONE) == 0, "over-level buff rejected & rolled back");

      // 4. Inventory full rolls back is_reward and buffs
      service.activateMission(dao, 5004, 50, "TA_INV_FULL", t0);
      service.recordMissionEvent(dao, 5004, "TA_INV_FULL", MissionEvent.fishing(50, t0 + 1_000L));
      ClaimOutcome invFull = service.claimReward(dao, 5004, "TA_INV_FULL", t0 + 2_000L);
      check(!invFull.succeeded(), "inventory full rejected");
      check(!service.loadRow(dao, 5004, "TA_INV_FULL").isReward(), "inventory full rolls back is_reward");
      check(queryActiveBuffs(db, gate, 5004, t0 + 2_000L).isEmpty(), "inventory full grants 0 buffs");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyRewardPushAndFiveTierRotation(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l024-reward-rotation.db");
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, 10, 6001, 6002, 6003);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Map<String, Rule> rules = new LinkedHashMap<>();
      rules.put("ROT_1", new Rule("ROT_1", "R1", "D1", "G1", List.of("ROT_2"),
          new Condition(Mission.ENHANCE, List.of(), List.of(), 0, 1, 1, 1, 70),
          List.of(), List.of(new Award(ITEM_STONE, 1))));
      rules.put("ROT_2", new Rule("ROT_2", "R2", "D2", "G1", List.of("ROT_3"),
          new Condition(Mission.ENHANCE, List.of(), List.of(), 0, 1, 2, 1, 70),
          List.of(), List.of(new Award(ITEM_STONE, 1))));
      rules.put("ROT_3", new Rule("ROT_3", "R3", "D3", "G1", List.of("ROT_4"),
          new Condition(Mission.ENHANCE, List.of(), List.of(), 0, 1, 3, 1, 70),
          List.of(), List.of(new Award(ITEM_STONE, 1))));
      rules.put("ROT_4", new Rule("ROT_4", "R4", "D4", "G1", List.of("ROT_5"),
          new Condition(Mission.ENHANCE, List.of(), List.of(), 0, 1, 4, 1, 70),
          List.of(), List.of(new Award(ITEM_STONE, 1))));
      rules.put("ROT_5", new Rule("ROT_5", "R5", "D5", "G1", List.of("ROT_6"),
          new Condition(Mission.ENHANCE, List.of(), List.of(), 0, 1, 5, 1, 70),
          List.of(), List.of(new Award(ITEM_STONE, 1))));
      rules.put("ROT_6", new Rule("ROT_6", "R6", "D6", "G1", List.of(),
          new Condition(Mission.ENHANCE, List.of(), List.of(), 0, 1, 6, 1, 70),
          List.of(), List.of(new Award(ITEM_STONE, 1))));
      rules.put("CYC_A", new Rule("CYC_A", "CA", "DA", "GC", List.of("CYC_B"),
          new Condition(Mission.ENHANCE, List.of(), List.of(), 0, 1, 1, 1, 70),
          List.of(), List.of(new Award(ITEM_POTION, 1))));
      rules.put("CYC_B", new Rule("CYC_B", "CB", "DB", "GC", List.of("CYC_A"),
          new Condition(Mission.ENHANCE, List.of(), List.of(), 0, 1, 2, 1, 70),
          List.of(), List.of(new Award(ITEM_POTION, 1))));
      rules.put("FULL_1", new Rule("FULL_1", "F1", "DF", "GF", List.of("ROT_2"),
          new Condition(Mission.ENHANCE, List.of(), List.of(), 0, 1, 1, 1, 70),
          List.of(), List.of(new Award(ITEM_STONE, 20))));

      List<Packet> pushed = new ArrayList<>();
      L024SpecialTimeAttackService service =
          new L024SpecialTimeAttackService(rules, null, (cid, pkt) -> pushed.add(pkt), cid -> 50);
      long t0 = ZonedDateTime.of(2026, 12, 30, 10, 0, 0, 0, ZoneId.of("Asia/Shanghai"))
          .toInstant().toEpochMilli();

      // 5-tier rotation chain: ROT_1 -> ... -> ROT_5 (stops before ROT_6)
      service.activateMission(dao, 6001, 50, "ROT_1", t0);
      String[] chain = {"ROT_1", "ROT_2", "ROT_3", "ROT_4", "ROT_5"};
      for (int i = 0; i < chain.length; i++) {
        long stepNow = t0 + (i + 1) * 10_000L;
        service.recordMissionEvent(dao, 6001, chain[i], MissionEvent.enhance(50, stepNow));
        pushed.clear();
        ClaimOutcome out = service.claimLatestReward(dao, 6001, stepNow + 1_000L);
        check(out.succeeded() && decodeReplyResult(out.replyPacket()) == 0, chain[i] + " claim ok");
        if (i < chain.length - 1) {
          check(pushed.size() == 2, chain[i] + " emits CHANGE_REWARD + CHANGE_START");
          ChangeEvent e0 = L024SpecialTimeAttackCodec.decodeOnChange(pushed.get(0));
          ChangeEvent e1 = L024SpecialTimeAttackCodec.decodeOnChange(pushed.get(1));
          check(e0.changeType() == L024SpecialTimeAttackCodec.CHANGE_REWARD && e0.reward(),
              chain[i] + " first push CHANGE_REWARD");
          check(e1.changeType() == L024SpecialTimeAttackCodec.CHANGE_START
              && chain[i + 1].equals(e1.timeAttackId()),
              chain[i] + " rotates to " + chain[i + 1]);
        } else {
          check(pushed.size() == 1, "tier 5 emits only CHANGE_REWARD without tier 6");
          check(service.loadRow(dao, 6001, "ROT_6") == null, "tier 6 never activated");
        }
      }

      // Cycle protection: CYC_A -> CYC_B -> stops
      service.activateMission(dao, 6002, 50, "CYC_A", t0);
      service.recordMissionEvent(dao, 6002, "CYC_A", MissionEvent.enhance(50, t0 + 1_000L));
      pushed.clear();
      check(service.claimLatestReward(dao, 6002, t0 + 2_000L).succeeded(), "CYC_A claim ok");
      check(pushed.size() == 2 && "CYC_B".equals(L024SpecialTimeAttackCodec.decodeOnChange(pushed.get(1)).timeAttackId()),
          "CYC_A rotates to CYC_B");
      service.recordMissionEvent(dao, 6002, "CYC_B", MissionEvent.enhance(50, t0 + 3_000L));
      pushed.clear();
      check(service.claimLatestReward(dao, 6002, t0 + 4_000L).succeeded(), "CYC_B claim ok");
      check(pushed.size() == 1, "cycle guard prevents CYC_B -> CYC_A loop");

      // Inventory full rollback: zero pushes, zero rotation, row unchanged
      service.activateMission(dao, 6003, 50, "FULL_1", t0);
      service.recordMissionEvent(dao, 6003, "FULL_1", MissionEvent.enhance(50, t0 + 1_000L));
      pushed.clear();
      ClaimOutcome fullOut = service.claimLatestReward(dao, 6003, t0 + 2_000L);
      check(!fullOut.succeeded() && pushed.isEmpty(), "inventory full emits 0 0x2EB7 pushes");
      check(!service.loadRow(dao, 6003, "FULL_1").isReward(), "inventory full keeps row unrewarded");
      check(service.loadRow(dao, 6003, "ROT_2") == null, "inventory full does not rotate to ROT_2");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyExpireAuthoritativeClockAndRotation(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l024-expire-clock.db");
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, 99, 7001);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Map<String, Rule> rules = new LinkedHashMap<>();
      rules.put("EXP_1", new Rule("EXP_1", "E1", "D1", "GE", List.of("EXP_2"),
          new Condition(Mission.ENHANCE, List.of(), List.of(), 0, 1, 1, 1, 70),
          List.of(), List.of(new Award(ITEM_STONE, 1))));
      rules.put("EXP_2", new Rule("EXP_2", "E2", "D2", "GE", List.of(),
          new Condition(Mission.ENHANCE, List.of(), List.of(), 0, 1, 2, 1, 70),
          List.of(), List.of(new Award(ITEM_STONE, 1))));

      List<Packet> pushed = new ArrayList<>();
      L024SpecialTimeAttackService service =
          new L024SpecialTimeAttackService(rules, null, (cid, pkt) -> pushed.add(pkt), cid -> 50);
      long t0 = ZonedDateTime.of(2026, 12, 30, 10, 0, 0, 0, ZoneId.of("Asia/Shanghai"))
          .toInstant().toEpochMilli();
      long endMs = t0 + TimeUnit.HOURS.toMillis(1);
      service.activateMission(dao, 7001, 50, "EXP_1", t0);

      // Premature 0xE2DB at endMs - 1 rejected by authoritative clock
      boolean premature = service.expireLatestMission(dao, 7001, endMs - 1L);
      check(!premature && pushed.isEmpty(), "premature 0xE2DB rejected with 0 pushes");
      TimeAttackRow stillActive = service.loadRow(dao, 7001, "EXP_1");
      check(!stillActive.isExpired() && stillActive.status() == Status.ACTIVE, "EXP_1 stays ACTIVE");

      // Authoritative 0xE2DB at endMs expires EXP_1 and rotates to EXP_2
      boolean expired = service.expireLatestMission(dao, 7001, endMs);
      check(expired && pushed.size() == 2, "0xE2DB at endMs expires and rotates");
      check(L024SpecialTimeAttackCodec.decodeOnChange(pushed.get(0)).changeType()
          == L024SpecialTimeAttackCodec.CHANGE_EXPIRE, "first push is CHANGE_EXPIRE");
      ChangeEvent started = L024SpecialTimeAttackCodec.decodeOnChange(pushed.get(1));
      check(started.changeType() == L024SpecialTimeAttackCodec.CHANGE_START
          && "EXP_2".equals(started.timeAttackId()), "second push starts EXP_2");

      // Cross-day 0xE2DB after 06:00 CST triggers daily reset
      pushed.clear();
      long nextDayMs = ZonedDateTime.of(2026, 12, 31, 6, 0, 1, 0, ZoneId.of("Asia/Shanghai"))
          .toInstant().toEpochMilli();
      boolean reset = service.expireLatestMission(dao, 7001, nextDayMs);
      check(reset && pushed.size() == 1, "cross-day 0xE2DB triggers daily reset");
      ChangeEvent resetEvt = L024SpecialTimeAttackCodec.decodeOnChange(pushed.get(0));
      check(resetEvt.changeType() == L024SpecialTimeAttackCodec.CHANGE_DAILY_RESET
          && "EXP_1".equals(resetEvt.timeAttackId()), "daily reset restores root EXP_1");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyConditionEvaluatorBoundaryAlignment() {
    long t0 = 1_700_000_000_000L;
    long endMs = t0 + TimeUnit.HOURS.toMillis(1);

    // 1. START_STAGE / CLEAR_STAGE with empty stages AND empty tabs must be rejected
    Rule emptyStageRule = new Rule(
        "TA_EMPTY_STAGE", "Empty", "No filter", "G", List.of(),
        new Condition(Mission.START_STAGE, List.of(), List.of(), 0, 1, 1, 1, 70),
        List.of(), List.of());
    EvaluationResult startRes = L024SpecialTimeAttackConditionEvaluator.evaluate(
        emptyStageRule, 0, t0, endMs, MissionEvent.startStage(50, "STG_01", "NORMAL", t0 + 1_000L));
    check(!startRes.matched() && !startRes.completed() && !startRes.rejectReason().isEmpty(),
        "START_STAGE with empty stages and tabs rejected");

    Rule emptyClearRule = new Rule(
        "TA_EMPTY_CLEAR", "Empty", "No filter", "G", List.of(),
        new Condition(Mission.CLEAR_STAGE, List.of(), List.of(), 0, 1, 1, 1, 70),
        List.of(), List.of());
    EvaluationResult clearRes = L024SpecialTimeAttackConditionEvaluator.evaluate(
        emptyClearRule, 0, t0, endMs, MissionEvent.clearStage(50, "STG_01", "NORMAL", 5, t0 + 1_000L));
    check(!clearRes.matched() && !clearRes.completed() && !clearRes.rejectReason().isEmpty(),
        "CLEAR_STAGE with empty stages and tabs rejected");

    // 2. FATIGUE with spentFatigue == 0 must be rejected
    Rule zeroFatigueRule = new Rule(
        "TA_ZERO_FATIGUE", "ZeroFatigue", "Threshold 0", "G", List.of(),
        new Condition(Mission.FATIGUE, List.of(), List.of(), 0, 1, 1, 1, 70),
        List.of(), List.of());
    EvaluationResult fatRes = L024SpecialTimeAttackConditionEvaluator.evaluate(
        zeroFatigueRule, 0, t0, endMs, MissionEvent.fatigue(50, 10, t0 + 1_000L));
    check(!fatRes.matched() && !fatRes.completed() && !fatRes.rejectReason().isEmpty(),
        "FATIGUE with spentFatigue=0 rejected");
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l024-special-time-attack-");
    try {
      verifyAllSevenMissions(tempDir);
      verifyOnlineFiveMinutesBypassBlocked(tempDir);
      verifyExpirationBoundaries(tempDir);
      verifyConcurrentEightThreadClaim(tempDir);
      verifyBuffGuardrailAndRollback(tempDir);
      verifyRewardPushAndFiveTierRotation(tempDir);
      verifyExpireAuthoritativeClockAndRotation(tempDir);
      verifyConditionEvaluatorBoundaryAlignment();
      System.out.println("{\"l024SpecialTimeAttackAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      Files.deleteIfExists(tempDir);
    }
  }
}
