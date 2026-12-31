// 【模块职责】验证平行迷宫零信任准入守卫、RandomSector 豁免及组队单事务原子扣费回滚契约。
// 【上游入口与下游输出】独立 main 入口驱动 L025ParallelMazeEntryGuard 与 L025PartyMazeAtomicStarter；使用临时 SQLite。
// 【线程模型与不变量】单线程确定性验证；所有临时数据库在 /tmp 目录创建并在 finally 中清理。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L025 准入或扣费逻辑后须先执行 build.py 再运行本回归测试。

package org.jfzr.expansion;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.combat.ChaosTower;
import org.jfzr.data.Database;
import org.jfzr.expansion.l025.L025ParallelMazeEntryGuard;
import org.jfzr.expansion.l025.L025PartyMazeAtomicStarter;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageReferences;

public final class L025ParallelMazeEntryGuardTest {
  private static final String MAZE_STAGE_ID = "Stage_ParallelMaze";
  private static final String TICKET_ID = "Item_ParallelMaze_Ticket";
  private static final LocalDate TEST_DAY = LocalDate.of(2026, 12, 30);

  private L025ParallelMazeEntryGuardTest() {}

  public static void main(String[] args) throws Exception {
    testMazeNullFailClosed();
    testCrossTierStepLockAndSoloAllowed();
    testRandomSectorExemption();
    testPartyUnequipAfterReadyRejectedWithoutDebit();
    testPartyAtomicRollbackOnResourceShortage();
    testPartyLegalStartAtomicDebitAndRunLockAntiReroll();
    System.out.println("L025ParallelMazeEntryGuardTest PASS");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
  }

  private static StageReferences.Maze sampleMaze(int baseClearStep, int bonusSteps) {
    Map<Integer, ParallelMazeRules.Step> levels = new LinkedHashMap<>();
    levels.put(1, new ParallelMazeRules.Step(
        70, 1000, "Boss_1", 10_000L, 1_000L, Map.of(TICKET_ID, 1), Map.of()));
    levels.put(2, new ParallelMazeRules.Step(
        70, 2000, "Boss_2", 15_000L, 2_500L, Map.of(TICKET_ID, 2), Map.of()));
    levels.put(3, new ParallelMazeRules.Step(
        70, 3000, "Boss_3", 20_000L, 3_000L, Map.of(TICKET_ID, 2), Map.of()));
    levels.put(4, new ParallelMazeRules.Step(
        70, 4000, "Boss_4", 25_000L, 4_000L, Map.of(TICKET_ID, 2), Map.of()));
    levels.put(50, new ParallelMazeRules.Step(
        70, 50_000, "Boss_50", 500_000L, 50_000L, Map.of(TICKET_ID, 5), Map.of()));

    Map<Integer, ParallelMazeRules.Kind> kinds = Map.of(
        1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 50), 1));
    ParallelMazeRules.Rank normalRank = new ParallelMazeRules.Rank(
        "Normal", 10, 100, new ParallelMazeRules.Range(1, 1), 1.0, "Bundle_1", null, Map.of());
    ParallelMazeRules rules = new ParallelMazeRules(
        levels,
        kinds,
        Map.of("Normal", normalRank),
        new ParallelMazeRules.Range(10, 10),
        new ParallelMazeRules.Range(1, 1),
        5.0,
        List.of("Buff_Affix_Fire", "Buff_Affix_Ice"),
        0.5,
        baseClearStep,
        bonusSteps,
        10,
        5,
        100);
    StageReferences.Branch branch = new StageReferences.Branch(
        "Stage_Branch_A", "Sector_Boss", List.of("Sector_01", "Sector_02"), Set.of());
    return new StageReferences.Maze(
        MAZE_STAGE_ID, 300, 100, List.of(branch), levels.keySet(), rules);
  }

  private static void testMazeNullFailClosed() {
    var d1 = L025ParallelMazeEntryGuard.verifyEntryStrict(null, MAZE_STAGE_ID, 0, 999_999L, 50);
    check(!d1.allowed(), "maze==null 且命中迷宫关卡、step=0 必须拒绝");
    check(L025ParallelMazeEntryGuard.CODE_MAZE_CATALOG_UNAVAILABLE.equals(d1.code()),
        "期望 MAZE_CATALOG_UNAVAILABLE，实际=" + d1.code());

    var d2 = L025ParallelMazeEntryGuard.verifyEntryStrict(null, MAZE_STAGE_ID, 999_999, 999_999L, 50);
    check(!d2.allowed(), "maze==null 且 step=999999 必须拒绝");
    check(L025ParallelMazeEntryGuard.CODE_MAZE_CATALOG_UNAVAILABLE.equals(d2.code()),
        "step=999999 应返回 MAZE_CATALOG_UNAVAILABLE");

    var d3 = L025ParallelMazeEntryGuard.verifyEntryStrict(null, "Stage_Normal_01", 999_999, 0L, 0);
    check(!d3.allowed(), "maze==null 且非迷宫关卡带正数 step 必须拒绝");
    check(L025ParallelMazeEntryGuard.CODE_MAZE_CATALOG_UNAVAILABLE.equals(d3.code()),
        "非迷宫关卡带正数 step 在 maze==null 时应返回 MAZE_CATALOG_UNAVAILABLE");

    var d4 = L025ParallelMazeEntryGuard.verifyEntryStrict(null, "Stage_Normal_01", 0, 0L, 0);
    check(d4.allowed(), "maze==null 且普通关卡 step=0 应放行");
    check(L025ParallelMazeEntryGuard.CODE_NON_MAZE.equals(d4.code()), "普通关卡应返回 NON_MAZE");

    var d5 = L025ParallelMazeEntryGuard.verifyEntryStrict(null, "Stage_Normal_01", -1, 0L, 0);
    check(!d5.allowed(), "负数 step 必须拒绝");
  }

  private static void testCrossTierStepLockAndSoloAllowed() {
    StageReferences.Maze strictMaze = sampleMaze(1, 0);

    var jump50 = L025ParallelMazeEntryGuard.verifyEntryStrict(strictMaze, MAZE_STAGE_ID, 50, 999_999L, 1);
    check(!jump50.allowed(), "仅通关 1 阶申请 50 阶必须拒绝");
    check(L025ParallelMazeEntryGuard.CODE_STEP_LOCKED.equals(jump50.code()),
        "越阶应返回 MAZE_STEP_LOCKED");

    var jump3 = L025ParallelMazeEntryGuard.verifyEntryStrict(strictMaze, MAZE_STAGE_ID, 3, 999_999L, 1);
    check(!jump3.allowed(), "bonusSteps=0 时 1 阶申请 3 阶必须拒绝");

    var lowPower = L025ParallelMazeEntryGuard.verifyEntryStrict(strictMaze, MAZE_STAGE_ID, 2, 14_999L, 1);
    check(!lowPower.allowed(), "战力低于 requiredDps 必须拒绝");
    check(L025ParallelMazeEntryGuard.CODE_INSUFFICIENT_POWER.equals(lowPower.code()),
        "低战力应返回 INSUFFICIENT_COMBAT_POWER");

    var okSolo = L025ParallelMazeEntryGuard.verifyEntryStrict(strictMaze, MAZE_STAGE_ID, 2, 15_000L, 1);
    check(okSolo.allowed(), "合法单人 2 阶应放行");
    check(okSolo.verifiedStep() == 2, "verifiedStep 应为 2");

    var freshAllowed = L025ParallelMazeEntryGuard.verifyEntryStrict(strictMaze, MAZE_STAGE_ID, 1, 10_000L, 0);
    check(freshAllowed.allowed(), "0 通关角色申请 baseClearStep=1 应放行");
    var freshJump = L025ParallelMazeEntryGuard.verifyEntryStrict(strictMaze, MAZE_STAGE_ID, 2, 20_000L, 0);
    check(!freshJump.allowed(), "0 通关角色申请 2 阶必须拒绝");

    StageReferences.Maze bonusMaze = sampleMaze(1, 1);
    var bonusOk = L025ParallelMazeEntryGuard.verifyEntryStrict(bonusMaze, MAZE_STAGE_ID, 3, 20_000L, 1);
    check(bonusOk.allowed(), "bonusSteps=1 时 1 阶申请 3 阶应放行");
    var bonusOver = L025ParallelMazeEntryGuard.verifyEntryStrict(bonusMaze, MAZE_STAGE_ID, 4, 25_000L, 1);
    check(!bonusOver.allowed(), "bonusSteps=1 时 1 阶申请 4 阶必须拒绝");
  }

  private static void testRandomSectorExemption() {
    StageReferences.Maze maze = sampleMaze(1, 0);
    check(L025ParallelMazeEntryGuard.isRandomSectorExempt(maze, MAZE_STAGE_ID, 2),
        "已加载配置且合法 step 的平行迷宫应豁免 RandomSector");
    check(!L025ParallelMazeEntryGuard.shouldBlockRandomSectorStage(maze, MAZE_STAGE_ID, 2, true),
        "合法平行迷宫不应误判为 BLOCK_STAGE");
    check(L025ParallelMazeEntryGuard.shouldBlockRandomSectorStage(null, MAZE_STAGE_ID, 2, true),
        "maze==null 时平行迷宫不得豁免 RandomSector");
    check(L025ParallelMazeEntryGuard.shouldBlockRandomSectorStage(maze, "Stage_Random_Other", 0, true),
        "普通随机扇区关卡应继续拦截为 BLOCK_STAGE");
    check(!L025ParallelMazeEntryGuard.shouldBlockRandomSectorStage(null, ChaosTower.ID, 0, true),
        "无尽之塔既有豁免应保持不变");
  }

  private static void testPartyUnequipAfterReadyRejectedWithoutDebit() throws Exception {
    Path dbPath = Files.createTempFile("l025-unequip-", ".db");
    try {
      Database db = initTestDatabase(dbPath);
      seedCharacter(db, 101L, "Leader", 10_000L, 5, 0, 1);
      seedCharacter(db, 102L, "Mate", 10_000L, 5, 0, 1);

      StageReferences.Maze maze = sampleMaze(1, 0);
      AtomicLong mateLivePower = new AtomicLong(20_000L);
      // 模拟 startEnterWaiting 阶段校验通过，随后成员 102 在 setReady 后卸装降低战力
      var preCheck = L025ParallelMazeEntryGuard.verifyEntryStrict(
          maze, MAZE_STAGE_ID, 2, mateLivePower.get(), 1);
      check(preCheck.allowed(), "卸装前初始校验应通过");

      mateLivePower.set(5_000L);
      var starter = new L025PartyMazeAtomicStarter(db, new Random(7L));
      var req = new L025PartyMazeAtomicStarter.PartyStartRequest(
          9001,
          MAZE_STAGE_ID,
          2,
          List.of(
              new L025PartyMazeAtomicStarter.MemberCandidate(101L, "Leader", true, null, 2, TEST_DAY),
              new L025PartyMazeAtomicStarter.MemberCandidate(102L, "Mate", true, null, 2, TEST_DAY)));

      // 场景补充：组队端 maze==null 与跨阶梯跳层（1 阶跳 50 阶）均须拦截且 0 扣费
      var nullMazeOutcome = starter.tryStartAtomic(null, req, id -> 20_000L);
      check(!nullMazeOutcome.started()
          && L025ParallelMazeEntryGuard.CODE_MAZE_CATALOG_UNAVAILABLE.equals(nullMazeOutcome.code()),
          "组队端 maze==null 必须返回 MAZE_CATALOG_UNAVAILABLE");

      var jump50Req = new L025PartyMazeAtomicStarter.PartyStartRequest(
          9001, MAZE_STAGE_ID, 50, req.members());
      var jump50Outcome = starter.tryStartAtomic(maze, jump50Req, id -> 999_999L);
      check(!jump50Outcome.started()
          && L025ParallelMazeEntryGuard.CODE_STEP_LOCKED.equals(jump50Outcome.code()),
          "组队端 1 阶跨跳 50 阶必须返回 MAZE_STEP_LOCKED");

      var outcome = starter.tryStartAtomic(maze, req, id -> id == 101L ? 20_000L : mateLivePower.get());
      check(!outcome.started(), "卸装降战力后二次校验必须拒绝开本");
      check(L025ParallelMazeEntryGuard.CODE_INSUFFICIENT_POWER.equals(outcome.code()),
          "期望 INSUFFICIENT_COMBAT_POWER，实际=" + outcome.code());
      check(outcome.failedCharacterId() == 102L, "失败角色应为 102");
      assertResourcesUnchanged(db, 101L, 10_000L, 5, 0);
      assertResourcesUnchanged(db, 102L, 10_000L, 5, 0);
      check(starter.findActiveRunLock(9001) == null, "失败不得写入 run_id 锁");
    } finally {
      deleteTempDb(dbPath);
    }
  }

  private static void testPartyAtomicRollbackOnResourceShortage() throws Exception {
    StageReferences.Maze maze = sampleMaze(1, 0);
    // 1) 队员 B 金币不足 -> 队员 A 全部回滚
    assertPartyShortageRollback(maze, 10_000L, 5, 0, 1_000L, 5, 0,
        L025PartyMazeAtomicStarter.CODE_INSUFFICIENT_GOLD);
    // 2) 队员 B 门票不足 -> 队员 A 全部回滚
    assertPartyShortageRollback(maze, 10_000L, 5, 0, 10_000L, 1, 0,
        L025PartyMazeAtomicStarter.CODE_INSUFFICIENT_TICKET);
    // 3) 队员 B 疲劳不足 -> 队员 A 全部回滚
    assertPartyShortageRollback(maze, 10_000L, 5, 0, 10_000L, 5, 9,
        L025PartyMazeAtomicStarter.CODE_INSUFFICIENT_FATIGUE);
  }

  private static void assertPartyShortageRollback(
      StageReferences.Maze maze,
      long goldA, int ticketsA, int spentFatigueA,
      long goldB, int ticketsB, int spentFatigueB,
      String expectedCode) throws Exception {
    Path dbPath = Files.createTempFile("l025-rollback-", ".db");
    try {
      Database db = initTestDatabase(dbPath);
      seedCharacter(db, 201L, "Alpha", goldA, ticketsA, spentFatigueA, 1);
      seedCharacter(db, 202L, "Beta", goldB, ticketsB, spentFatigueB, 1);

      var starter = new L025PartyMazeAtomicStarter(db, new Random(11L));
      var req = new L025PartyMazeAtomicStarter.PartyStartRequest(
          9002,
          MAZE_STAGE_ID,
          2,
          List.of(
              new L025PartyMazeAtomicStarter.MemberCandidate(201L, "Alpha", true, null, 2, TEST_DAY),
              new L025PartyMazeAtomicStarter.MemberCandidate(202L, "Beta", true, null, 2, TEST_DAY)));

      var outcome = starter.tryStartAtomic(maze, req, id -> 30_000L);
      check(!outcome.started(), "资源不足必须拒绝: " + expectedCode);
      check(expectedCode.equals(outcome.code()),
          "期望 " + expectedCode + "，实际=" + outcome.code());
      check(outcome.failedCharacterId() == 202L, "失败角色应为 202");
      assertResourcesUnchanged(db, 201L, goldA, ticketsA, spentFatigueA);
      assertResourcesUnchanged(db, 202L, goldB, ticketsB, spentFatigueB);
      check(starter.findActiveRunLock(9002) == null, "回滚后不得遗留 run_id 锁");
    } finally {
      deleteTempDb(dbPath);
    }
  }

  private static void testPartyLegalStartAtomicDebitAndRunLockAntiReroll() throws Exception {
    Path dbPath = Files.createTempFile("l025-legal-", ".db");
    try {
      Database db = initTestDatabase(dbPath);
      seedCharacter(db, 301L, "HeroA", 10_000L, 1, 0, 1);
      addInventorySlot(db, 301L, TICKET_ID, 2); // 跨格堆叠门票扣减
      seedCharacter(db, 302L, "HeroB", 5_000L, 3, 1, 1);

      StageReferences.Maze maze = sampleMaze(1, 0);
      var starter = new L025PartyMazeAtomicStarter(db, new Random(42L));
      var req = new L025PartyMazeAtomicStarter.PartyStartRequest(
          9003,
          MAZE_STAGE_ID,
          2,
          List.of(
              new L025PartyMazeAtomicStarter.MemberCandidate(301L, "HeroA", true, null, 2, TEST_DAY),
              new L025PartyMazeAtomicStarter.MemberCandidate(302L, "HeroB", true, null, 2, TEST_DAY)));

      var first = starter.tryStartAtomic(maze, req, id -> 25_000L);
      check(first.started(), "合法组队开本应放行: " + first.detail());
      check(first.lockedRoute() != null && !first.lockedRoute().runId().isBlank(),
          "应生成持久化 run_id");
      check("Stage_Branch_A".equals(first.lockedRoute().branchStageId()), "应锁定服务端路线分支");
      check(!first.lockedRoute().affixBuffs().isEmpty(), "应锁定服务端词缀");

      assertResourcesUnchanged(db, 301L, 7_500L, 1, 2);
      assertResourcesUnchanged(db, 302L, 2_500L, 1, 3);

      // 重复发起开本应被活跃 run_id 锁拦截，禁止取消重摇
      var reroll = starter.tryStartAtomic(maze, req, id -> 25_000L);
      check(!reroll.started(), "存在活跃 run_id 锁时禁止重摇开本");
      check(L025PartyMazeAtomicStarter.CODE_ACTIVE_LOCK.equals(reroll.code()),
          "期望 ACTIVE_MAZE_RUN_LOCKED，实际=" + reroll.code());
      assertResourcesUnchanged(db, 301L, 7_500L, 1, 2);
      assertResourcesUnchanged(db, 302L, 2_500L, 1, 3);

      check(starter.updateRunLockStatus(
          first.lockedRoute().runId(), L025PartyMazeAtomicStarter.STATUS_COMPLETED),
          "标记完成应成功");
      check(starter.findActiveRunLock(9003) == null, "完成后不再存在活跃锁");
    } finally {
      deleteTempDb(dbPath);
    }
  }

  private static Database initTestDatabase(Path dbPath) throws SQLException {
    Database db = new Database(dbPath.toString());
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, gold INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "item_id TEXT NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE fatigue_rule("
              + "id INTEGER PRIMARY KEY CHECK(id=1), base_max INTEGER NOT NULL, source TEXT NOT NULL)");
      st.execute("INSERT INTO fatigue_rule VALUES (1, 10, 'TEST')");
      st.execute(
          "CREATE TABLE character_fatigue("
              + "character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, "
              + "base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
    }
    L025PartyMazeAtomicStarter.ensureSchema(db);
    return db;
  }

  private static void seedCharacter(
      Database db, long charId, String name, long gold, int tickets, int baseSpent, int maxClearStep)
      throws SQLException {
    try (Connection conn = db.open()) {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO game_character(id,account_id,name,gold) VALUES(?,?,?,?)")) {
        ps.setLong(1, charId);
        ps.setLong(2, charId + 1000L);
        ps.setString(3, name);
        ps.setLong(4, gold);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO character_fatigue(character_id,business_day,base_spent,membership_spent) VALUES(?,?,?,0)")) {
        ps.setLong(1, charId);
        ps.setString(2, TEST_DAY.toString());
        ps.setInt(3, baseSpent);
        ps.executeUpdate();
      }
      if (tickets > 0) {
        addInventorySlot(conn, charId, TICKET_ID, tickets);
      }
      L025ParallelMazeEntryGuard.recordClearStep(conn, charId, maxClearStep);
    }
  }

  private static void addInventorySlot(Database db, long charId, String itemId, int count)
      throws SQLException {
    try (Connection conn = db.open()) {
      addInventorySlot(conn, charId, itemId, count);
    }
  }

  private static void addInventorySlot(Connection conn, long charId, String itemId, int count)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO character_inventory(character_id,item_id,equipped,stack_count) VALUES(?,?,0,?)")) {
      ps.setLong(1, charId);
      ps.setString(2, itemId);
      ps.setInt(3, count);
      ps.executeUpdate();
    }
  }

  private static void assertResourcesUnchanged(
      Database db, long charId, long expectedGold, int expectedTickets, int expectedBaseSpent)
      throws SQLException {
    try (Connection conn = db.open()) {
      long gold = queryLong(conn, "SELECT gold FROM game_character WHERE id=?", charId);
      long tickets = queryLong(conn,
          "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
              + "WHERE character_id=? AND item_id='" + TICKET_ID + "' AND equipped=0",
          charId);
      long spent = queryLong(conn,
          "SELECT base_spent FROM character_fatigue WHERE character_id=?", charId);
      check(gold == expectedGold, "char=" + charId + " gold=" + gold + " expected=" + expectedGold);
      check(tickets == expectedTickets, "char=" + charId + " tickets=" + tickets + " expected=" + expectedTickets);
      check(spent == expectedBaseSpent, "char=" + charId + " fatigueSpent=" + spent + " expected=" + expectedBaseSpent);
    }
  }

  private static long queryLong(Connection conn, String sql, long id) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, id);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void deleteTempDb(Path dbPath) {
    for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
      try {
        Files.deleteIfExists(Path.of(dbPath.toString() + suffix));
      } catch (IOException ignored) {
        // 清理临时测试文件失败不影响用例结论
      }
    }
  }
}
