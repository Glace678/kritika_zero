// 【模块职责】验证 L025 平行迷宫有序配置层索引解锁、超时跳层阻断、旧表迁移与组队原子开本联动契约。
// 【上游入口与下游输出】独立 main 入口驱动 L025ParallelMazeEntryGuard 与 L025PartyMazeAtomicStarter；使用临时 SQLite。
// 【线程模型与不变量】单线程确定性回归验证；所有临时 SQLite 数据库在 /tmp 创建并在 finally 中清理。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 L025 阶梯推进或表结构迁移后须先执行 build.py 再运行本测试。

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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.expansion.l025.L025ParallelMazeEntryGuard;
import org.jfzr.expansion.l025.L025PartyMazeAtomicStarter;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageReferences;

public final class L025ParallelMazeStepUnlockTest {
  private static final String MAZE_STAGE_ID = "Stage_ParallelMaze";
  private static final String TICKET_ID = "Item_ParallelMaze_Ticket";
  private static final LocalDate TEST_DAY = LocalDate.of(2027, 1, 2);

  private L025ParallelMazeStepUnlockTest() {}

  public static void main(String[] args) throws Exception {
    testTimeoutBlocksBonusJumpAndMonotonic();
    testTwoSegmentDiscontinuousStepSpan();
    testNonOneMinStepInitialEntry();
    testLegacySchemaMigrationAndConservativeRead();
    testPartyAtomicStarterIntegration();
    System.out.println("L025ParallelMazeStepUnlockTest PASS");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
  }

  private static StageReferences.Maze buildMaze(
      List<Integer> stepNumbers, int baseClearStep, int bonusSteps) {
    Map<Integer, ParallelMazeRules.Step> levels = new LinkedHashMap<>();
    int minStep = Integer.MAX_VALUE;
    int maxStep = Integer.MIN_VALUE;
    for (int step : stepNumbers) {
      minStep = Math.min(minStep, step);
      maxStep = Math.max(maxStep, step);
      levels.put(step, new ParallelMazeRules.Step(
          70, step * 1000, "Boss_" + step, 10_000L, 1_000L, Map.of(TICKET_ID, 1), Map.of()));
    }
    Map<Integer, ParallelMazeRules.Kind> kinds = Map.of(
        1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(minStep, maxStep), 1));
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

  private static List<Integer> rangeSteps(int startInclusive, int endInclusive) {
    List<Integer> steps = new ArrayList<>();
    for (int i = startInclusive; i <= endInclusive; i++) {
      steps.add(i);
    }
    return steps;
  }

  private static List<Integer> twoSegmentSteps() {
    List<Integer> steps = rangeSteps(1, 10);
    steps.addAll(rangeSteps(101, 110));
    return steps;
  }

  private static void testTimeoutBlocksBonusJumpAndMonotonic() throws Exception {
    Path dbPath = Files.createTempFile("l025-unlock-timeout-", ".db");
    try {
      Database db = initTestDatabase(dbPath);
      StageReferences.Maze maze = buildMaze(rangeSteps(1, 10), 1, 2);
      long charId = 1001L;

      try (Connection conn = db.open()) {
        L025ParallelMazeEntryGuard.recordClearStep(conn, maze, charId, 1, false);
      }
      int unlockedAfterTimeout = L025ParallelMazeEntryGuard.readMaxUnlockedStep(db, maze, charId);
      check(unlockedAfterTimeout == 2, "超时通关第 1 阶应仅解锁至 2，实际=" + unlockedAfterTimeout);

      var denyJump4 = L025ParallelMazeEntryGuard.verifyEntryWithUnlockedStep(
          maze, MAZE_STAGE_ID, 4, 50_000L, unlockedAfterTimeout);
      check(!denyJump4.allowed()
          && L025ParallelMazeEntryGuard.CODE_STEP_LOCKED.equals(denyJump4.code()),
          "超时通关后申请第 4 阶必须返回 MAZE_STEP_LOCKED");

      var allowStep2 = L025ParallelMazeEntryGuard.verifyEntryWithUnlockedStep(
          maze, MAZE_STAGE_ID, 2, 50_000L, unlockedAfterTimeout);
      check(allowStep2.allowed() && allowStep2.verifiedStep() == 2, "申请第 2 阶应放行");

      try (Connection conn = db.open()) {
        L025ParallelMazeEntryGuard.recordClearStep(conn, maze, charId, 1, true);
      }
      int unlockedAfterInTime = L025ParallelMazeEntryGuard.readMaxUnlockedStep(db, maze, charId);
      check(unlockedAfterInTime == 4, "时限内通关第 1 阶(bonus=2)应解锁至 4，实际=" + unlockedAfterInTime);

      try (Connection conn = db.open()) {
        L025ParallelMazeEntryGuard.recordClearStep(conn, maze, charId, 1, false);
      }
      int unlockedAfterRepeat = L025ParallelMazeEntryGuard.readMaxUnlockedStep(db, maze, charId);
      check(unlockedAfterRepeat == 4, "再次超时复刷第 1 阶不得回退解锁上限，实际=" + unlockedAfterRepeat);
    } finally {
      deleteTempDb(dbPath);
    }
  }

  private static void testTwoSegmentDiscontinuousStepSpan() throws Exception {
    Path dbPath = Files.createTempFile("l025-unlock-twoseg-", ".db");
    try {
      Database db = initTestDatabase(dbPath);
      StageReferences.Maze maze = buildMaze(twoSegmentSteps(), 1, 2);

      check(L025ParallelMazeEntryGuard.nextUnlockedStep(maze, 10, false) == 101,
          "通关第 10 阶超时应跨段解锁 101");
      check(L025ParallelMazeEntryGuard.nextUnlockedStep(maze, 10, true) == 103,
          "通关第 10 阶时限内(bonus=2)应跨段解锁 103");
      check(L025ParallelMazeEntryGuard.nextUnlockedStep(maze, 110, true) == 110,
          "通关顶层 110 应夹紧返回 110");
      check(L025ParallelMazeEntryGuard.nextUnlockedStep(maze, 50, false) == 101,
          "历史删层 50 应按最后一个 <50 的层(10)推进至 101");
      check(L025ParallelMazeEntryGuard.nextUnlockedStep(maze, 999, false) == 110,
          "超过最大配置层时应夹紧至 110");

      long charId = 2001L;
      try (Connection conn = db.open()) {
        L025ParallelMazeEntryGuard.recordClearStep(conn, maze, charId, 10, false);
      }
      int unlocked = L025ParallelMazeEntryGuard.readMaxUnlockedStep(db, maze, charId);
      check(unlocked == 101, "落库后读回上限应为 101，实际=" + unlocked);

      var allow101 = L025ParallelMazeEntryGuard.verifyEntryWithUnlockedStep(
          maze, MAZE_STAGE_ID, 101, 50_000L, unlocked);
      check(allow101.allowed() && allow101.verifiedStep() == 101, "跨段申请 101 阶应放行");
    } finally {
      deleteTempDb(dbPath);
    }
  }

  private static void testNonOneMinStepInitialEntry() throws Exception {
    Path dbPath = Files.createTempFile("l025-unlock-min101-", ".db");
    try {
      Database db = initTestDatabase(dbPath);
      StageReferences.Maze maze = buildMaze(rangeSteps(101, 110), 0, 2);
      long freshCharId = 3001L;

      check(L025ParallelMazeEntryGuard.initialUnlockedStep(maze) == 101,
          "minStep=101 且 baseClearStep=0 时 initialUnlockedStep 应为 101");
      int unlocked = L025ParallelMazeEntryGuard.readMaxUnlockedStep(db, maze, freshCharId);
      check(unlocked == 101, "新角色无记录时 readMaxUnlockedStep 应为 101，实际=" + unlocked);

      var allow101 = L025ParallelMazeEntryGuard.verifyEntryWithUnlockedStep(
          maze, MAZE_STAGE_ID, 101, 50_000L, unlocked);
      check(allow101.allowed() && allow101.verifiedStep() == 101, "新角色首入 101 阶应放行");

      var deny102 = L025ParallelMazeEntryGuard.verifyEntryWithUnlockedStep(
          maze, MAZE_STAGE_ID, 102, 50_000L, unlocked);
      check(!deny102.allowed()
          && L025ParallelMazeEntryGuard.CODE_STEP_LOCKED.equals(deny102.code()),
          "新角色越级申请 102 阶必须返回 MAZE_STEP_LOCKED");
    } finally {
      deleteTempDb(dbPath);
    }
  }

  private static void testLegacySchemaMigrationAndConservativeRead() throws Exception {
    Path dbPath = Files.createTempFile("l025-unlock-legacy-", ".db");
    try {
      Database db = new Database(dbPath.toString());
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE l025_character_maze_progress("
                + "character_id INTEGER PRIMARY KEY,"
                + "max_clear_step INTEGER NOT NULL DEFAULT 0,"
                + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
        st.execute("INSERT INTO l025_character_maze_progress(character_id,max_clear_step) VALUES(4001, 1)");
      }
      L025ParallelMazeEntryGuard.ensureSchema(db);
      L025ParallelMazeEntryGuard.ensureSchema(db);

      StageReferences.Maze bonusMaze = buildMaze(rangeSteps(1, 10), 1, 2);
      int unlocked = L025ParallelMazeEntryGuard.readMaxUnlockedStep(db, bonusMaze, 4001L);
      check(unlocked == 2, "旧表迁移后 max_clear_step=1 须保守推进至 2（不白嫖 bonus），实际=" + unlocked);
    } finally {
      deleteTempDb(dbPath);
    }
  }

  private static void testPartyAtomicStarterIntegration() throws Exception {
    Path dbPath = Files.createTempFile("l025-unlock-party-", ".db");
    try {
      Database db = initTestDatabase(dbPath);
      StageReferences.Maze bonusMaze = buildMaze(rangeSteps(1, 10), 1, 2);
      seedCharacter(db, 501L, "Leader", 10_000L, 5, 0);
      seedCharacter(db, 502L, "Mate", 10_000L, 5, 0);
      try (Connection conn = db.open()) {
        L025ParallelMazeEntryGuard.recordClearStep(conn, bonusMaze, 501L, 1, false);
        L025ParallelMazeEntryGuard.recordClearStep(conn, bonusMaze, 502L, 1, false);
      }

      var starter = new L025PartyMazeAtomicStarter(db, new Random(19L));
      var members = List.of(
          new L025PartyMazeAtomicStarter.MemberCandidate(501L, "Leader", true, null, 2, TEST_DAY),
          new L025PartyMazeAtomicStarter.MemberCandidate(502L, "Mate", true, null, 2, TEST_DAY));
      var jumpReq = new L025PartyMazeAtomicStarter.PartyStartRequest(9101, MAZE_STAGE_ID, 4, members);
      var jumpOutcome = starter.tryStartAtomic(bonusMaze, jumpReq, id -> 50_000L);
      check(!jumpOutcome.started()
          && L025ParallelMazeEntryGuard.CODE_STEP_LOCKED.equals(jumpOutcome.code()),
          "组队超时通关 1 阶后申请 4 阶必须返回 MAZE_STEP_LOCKED");
      assertResourcesUnchanged(db, 501L, 10_000L, 5, 0);
      assertResourcesUnchanged(db, 502L, 10_000L, 5, 0);
      check(starter.findActiveRunLock(9101) == null, "拒绝开本不得写入 run_id");

      StageReferences.Maze twoSegMaze = buildMaze(twoSegmentSteps(), 1, 2);
      try (Connection conn = db.open()) {
        L025ParallelMazeEntryGuard.recordClearStep(conn, twoSegMaze, 501L, 10, false);
        L025ParallelMazeEntryGuard.recordClearStep(conn, twoSegMaze, 502L, 10, false);
      }
      var crossReq = new L025PartyMazeAtomicStarter.PartyStartRequest(9102, MAZE_STAGE_ID, 101, members);
      var crossOutcome = starter.tryStartAtomic(twoSegMaze, crossReq, id -> 50_000L);
      check(crossOutcome.started(), "双段配置通关 10 阶后组队申请 101 阶应放行: " + crossOutcome.detail());
      check(crossOutcome.lockedRoute() != null && !crossOutcome.lockedRoute().runId().isBlank(),
          "跨段开本应写入活跃 run_id");
      assertResourcesUnchanged(db, 501L, 9_000L, 4, 2);
      assertResourcesUnchanged(db, 502L, 9_000L, 4, 2);
      check(starter.findActiveRunLock(9102) != null, "跨段开本后应可查到活跃 run_id 锁");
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
      Database db, long charId, String name, long gold, int tickets, int baseSpent)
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
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO character_inventory(character_id,item_id,equipped,stack_count) VALUES(?,?,0,?)")) {
        ps.setLong(1, charId);
        ps.setString(2, TICKET_ID);
        ps.setInt(3, tickets);
        ps.executeUpdate();
      }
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
        // 临时测试数据库清理失败不影响断言结论
      }
    }
  }
}
