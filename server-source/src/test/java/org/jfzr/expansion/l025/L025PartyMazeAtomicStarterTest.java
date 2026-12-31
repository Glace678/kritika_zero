// 【模块职责】并发红队验证 L025PartyMazeAtomicStarter 角色级活跃锁、非迷宫拒绝与同连接战力复核零死锁。
// 【上游入口与下游输出】独立 main 入口驱动 L025PartyMazeAtomicStarter；使用 /tmp 临时 SQLite 数据库并在 finally 清理。
// 【线程模型与不变量】多线程 CountDownLatch 同步抢占写锁；验证严格 1 队成功、零双重扣费、零 SQLITE_BUSY 与 100% 回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L025PartyMazeAtomicStarter 后先运行 build.py 再执行本并发回归测试。

package org.jfzr.expansion.l025;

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
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.Database;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageReferences;

public final class L025PartyMazeAtomicStarterTest {
  private static final String MAZE_STAGE_ID = "Stage_ParallelMaze";
  private static final String NORMAL_STAGE_ID = "Stage_Normal_01";
  private static final String TICKET_ID = "Item_ParallelMaze_Ticket";
  private static final LocalDate TEST_DAY = LocalDate.of(2026, 12, 31);

  private L025PartyMazeAtomicStarterTest() {}

  public static void main(String[] args) throws Exception {
    testCrossPartySameCharacterConcurrentLockAndRelease();
    testNonMazeStageRejectedWithoutDebitOrDirtyLock();
    testSameConnectionPowerResolverHighConcurrencyNoBusyDeadlock();
    testPartialDebitFailureRollsBackResourcesAndBothLockTables();
    System.out.println("L025PartyMazeAtomicStarterTest PASS");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
  }

  /**
   * 场景 1：两支携带同一角色（102）的队伍高并发抢占开本，严格只有 1 队成功扣费，
   * 另一队收到 CODE_CHARACTER_ACTIVE_LOCK 且零扣费；releaseRunLock 后两张锁表同步释放。
   */
  private static void testCrossPartySameCharacterConcurrentLockAndRelease() throws Exception {
    Path dbPath = Files.createTempFile("l025-cross-party-", ".db");
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Database db = initTestDatabase(dbPath);
      StageReferences.Maze maze = sampleMaze(1, 0);
      for (int round = 1; round <= 12; round++) {
        long charA = round * 100L + 1L;
        long sharedChar = round * 100L + 2L;
        long charC = round * 100L + 3L;
        seedCharacter(db, charA, "LeaderA_" + round, 10_000L, 5, 0, 1, 25_000L);
        seedCharacter(db, sharedChar, "Shared_" + round, 10_000L, 5, 0, 1, 25_000L);
        seedCharacter(db, charC, "LeaderC_" + round, 10_000L, 5, 0, 1, 25_000L);

        int party1 = round * 10 + 1;
        int party2 = round * 10 + 2;
        var req1 = new L025PartyMazeAtomicStarter.PartyStartRequest(
            party1,
            MAZE_STAGE_ID,
            2,
            List.of(
                new L025PartyMazeAtomicStarter.MemberCandidate(charA, "A", true, null, 2, TEST_DAY),
                new L025PartyMazeAtomicStarter.MemberCandidate(sharedChar, "S", true, null, 2, TEST_DAY)));
        var req2 = new L025PartyMazeAtomicStarter.PartyStartRequest(
            party2,
            MAZE_STAGE_ID,
            2,
            List.of(
                new L025PartyMazeAtomicStarter.MemberCandidate(charC, "C", true, null, 2, TEST_DAY),
                new L025PartyMazeAtomicStarter.MemberCandidate(sharedChar, "S", true, null, 2, TEST_DAY)));

        final long seedBase = round * 31L;
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        Callable<L025PartyMazeAtomicStarter.StartOutcome> task1 = () -> {
          ready.countDown();
          go.await(5, TimeUnit.SECONDS);
          var starter = new L025PartyMazeAtomicStarter(db, new Random(seedBase + 1L));
          return starter.tryStartAtomic(maze, req1, L025PartyMazeAtomicStarterTest::readLivePower);
        };
        Callable<L025PartyMazeAtomicStarter.StartOutcome> task2 = () -> {
          ready.countDown();
          go.await(5, TimeUnit.SECONDS);
          var starter = new L025PartyMazeAtomicStarter(db, new Random(seedBase + 2L));
          return starter.tryStartAtomic(maze, req2, L025PartyMazeAtomicStarterTest::readLivePower);
        };

        Future<L025PartyMazeAtomicStarter.StartOutcome> f1 = pool.submit(task1);
        Future<L025PartyMazeAtomicStarter.StartOutcome> f2 = pool.submit(task2);
        check(ready.await(5, TimeUnit.SECONDS), "并发线程未就绪");
        go.countDown();

        var o1 = f1.get(10, TimeUnit.SECONDS);
        var o2 = f2.get(10, TimeUnit.SECONDS);
        check(o1.started() ^ o2.started(),
            "第 " + round + " 轮必须严格只有 1 队成功: o1=" + o1.code() + " o2=" + o2.code());

        var winner = o1.started() ? o1 : o2;
        var loser = o1.started() ? o2 : o1;
        check(L025PartyMazeAtomicStarter.CODE_CHARACTER_ACTIVE_LOCK.equals(loser.code()),
            "败方必须返回 CODE_CHARACTER_ACTIVE_LOCK，实际=" + loser.code());
        check(loser.failedCharacterId() == sharedChar,
            "败方冲突角色必须为 " + sharedChar + "，实际=" + loser.failedCharacterId());

        // 共享角色严格只扣 1 次（金币 2500，门票 2，疲劳 2）
        assertResources(db, sharedChar, 7_500L, 3, 2);
        if (o1.started()) {
          assertResources(db, charA, 7_500L, 3, 2);
          assertResources(db, charC, 10_000L, 5, 0);
        } else {
          assertResources(db, charA, 10_000L, 5, 0);
          assertResources(db, charC, 7_500L, 3, 2);
        }

        var starter = new L025PartyMazeAtomicStarter(db, new Random(round));
        String winRunId = winner.lockedRoute().runId();
        check(winRunId.equals(starter.findActiveCharacterRunId(sharedChar)),
            "共享角色活跃锁应指向胜方 run_id");
        check(starter.releaseRunLock(winRunId, L025PartyMazeAtomicStarter.STATUS_COMPLETED),
            "releaseRunLock 应同步释放队伍锁与角色锁");
        check(starter.findActiveRunLock(winner.lockedRoute().partySerial()) == null,
            "释放后队伍活跃锁必须为空");
        check(starter.findActiveCharacterRunId(sharedChar) == null,
            "释放后角色活跃锁必须为空");

        // 释放后另一队应可正常开本
        var retryReq = o1.started() ? req2 : req1;
        var retry = starter.tryStartAtomic(maze, retryReq, L025PartyMazeAtomicStarterTest::readLivePower);
        check(retry.started(), "释放锁后原败方队伍应可重新开本: " + retry.code());
        check(starter.releaseRunLock(retry.lockedRoute().runId()), "释放重开局锁应成功");
      }
    } finally {
      pool.shutdownNow();
      deleteTempDb(dbPath);
    }
  }

  /**
   * 场景 2：传入非迷宫关卡（CODE_NON_MAZE）直接拒绝，不扣疲劳/金币/门票，也不写入两张活跃锁表。
   */
  private static void testNonMazeStageRejectedWithoutDebitOrDirtyLock() throws Exception {
    Path dbPath = Files.createTempFile("l025-non-maze-", ".db");
    try {
      Database db = initTestDatabase(dbPath);
      seedCharacter(db, 401L, "NormalA", 10_000L, 5, 0, 1, 30_000L);
      seedCharacter(db, 402L, "NormalB", 10_000L, 5, 0, 1, 30_000L);

      StageReferences.Maze maze = sampleMaze(1, 0);
      var starter = new L025PartyMazeAtomicStarter(db, new Random(99L));
      var req = new L025PartyMazeAtomicStarter.PartyStartRequest(
          9100,
          NORMAL_STAGE_ID,
          0,
          List.of(
              new L025PartyMazeAtomicStarter.MemberCandidate(401L, "NormalA", true, null, 2, TEST_DAY),
              new L025PartyMazeAtomicStarter.MemberCandidate(402L, "NormalB", true, null, 2, TEST_DAY)));

      var outcomeWithMaze = starter.tryStartAtomic(maze, req, L025PartyMazeAtomicStarterTest::readLivePower);
      check(!outcomeWithMaze.started(), "非迷宫关卡（maze 非空）必须拒绝");
      check(L025ParallelMazeEntryGuard.CODE_NON_MAZE.equals(outcomeWithMaze.code()),
          "期望 NON_MAZE，实际=" + outcomeWithMaze.code());

      var outcomeNullMaze = starter.tryStartAtomic(null, req, L025PartyMazeAtomicStarterTest::readLivePower);
      check(!outcomeNullMaze.started(), "非迷宫关卡（maze 为空）必须拒绝");
      check(L025ParallelMazeEntryGuard.CODE_NON_MAZE.equals(outcomeNullMaze.code()),
          "期望 NON_MAZE，实际=" + outcomeNullMaze.code());

      assertResources(db, 401L, 10_000L, 5, 0);
      assertResources(db, 402L, 10_000L, 5, 0);
      check(countRows(db, "l025_party_maze_run_lock") == 0L, "非迷宫拒绝后队伍锁表必须为 0 行");
      check(countRows(db, "l025_character_maze_run_lock") == 0L, "非迷宫拒绝后角色锁表必须为 0 行");
    } finally {
      deleteTempDb(dbPath);
    }
  }

  /**
   * 场景 3：多线程并发下通过 TransactionalPowerResolver 在写事务同连接读取装备战力，
   * 验证零 SQLITE_BUSY 死锁，且卸装后战力不足被精准拦截。
   */
  private static void testSameConnectionPowerResolverHighConcurrencyNoBusyDeadlock() throws Exception {
    Path dbPath = Files.createTempFile("l025-same-conn-", ".db");
    int partyCount = 16;
    ExecutorService pool = Executors.newFixedThreadPool(partyCount);
    try {
      Database db = initTestDatabase(dbPath);
      StageReferences.Maze maze = sampleMaze(1, 0);
      List<L025PartyMazeAtomicStarter.PartyStartRequest> requests = new ArrayList<>();
      for (int i = 0; i < partyCount; i++) {
        long c1 = 5000L + i * 2L;
        long c2 = 5000L + i * 2L + 1L;
        long c2Power = (i % 4 == 0) ? 5_000L : 25_000L; // 每 4 队中有 1 队成员卸装战力不足
        seedCharacter(db, c1, "P" + i + "_A", 10_000L, 5, 0, 1, 25_000L);
        seedCharacter(db, c2, "P" + i + "_B", 10_000L, 5, 0, 1, c2Power);
        requests.add(new L025PartyMazeAtomicStarter.PartyStartRequest(
            8000 + i,
            MAZE_STAGE_ID,
            2,
            List.of(
                new L025PartyMazeAtomicStarter.MemberCandidate(c1, "A", true, null, 2, TEST_DAY),
                new L025PartyMazeAtomicStarter.MemberCandidate(c2, "B", true, null, 2, TEST_DAY))));
      }

      CountDownLatch ready = new CountDownLatch(partyCount);
      CountDownLatch go = new CountDownLatch(1);
      List<Future<L025PartyMazeAtomicStarter.StartOutcome>> futures = new ArrayList<>();
      for (int i = 0; i < partyCount; i++) {
        final int idx = i;
        futures.add(pool.submit(() -> {
          ready.countDown();
          go.await(5, TimeUnit.SECONDS);
          var starter = new L025PartyMazeAtomicStarter(db, new Random(1000L + idx));
          return starter.tryStartAtomic(
              maze, requests.get(idx), L025PartyMazeAtomicStarterTest::readLivePower);
        }));
      }
      check(ready.await(5, TimeUnit.SECONDS), "高并发线程未就绪");
      go.countDown();

      int startedCount = 0;
      int powerDeniedCount = 0;
      for (int i = 0; i < partyCount; i++) {
        var outcome = futures.get(i).get(15, TimeUnit.SECONDS);
        if (i % 4 == 0) {
          check(!outcome.started()
              && L025ParallelMazeEntryGuard.CODE_INSUFFICIENT_POWER.equals(outcome.code()),
              "卸装低战力队伍必须被拒绝，实际=" + outcome.code());
          powerDeniedCount++;
        } else {
          check(outcome.started(), "合法队伍应成功开本且零 SQLITE_BUSY，实际=" + outcome.code());
          startedCount++;
        }
      }
      check(startedCount == 12 && powerDeniedCount == 4,
          "期望 12 成功 / 4 战力拒绝，实际=" + startedCount + "/" + powerDeniedCount);
      check(countRows(db, "l025_party_maze_run_lock") == 12L, "队伍锁表应精确 12 行");
      check(countRows(db, "l025_character_maze_run_lock") == 24L, "角色锁表应精确 24 行");
    } finally {
      pool.shutdownNow();
      deleteTempDb(dbPath);
    }
  }

  /**
   * 场景 4：队员 B 扣费失败时，队员 A 的已扣资源与两张锁表 100% 回滚。
   */
  private static void testPartialDebitFailureRollsBackResourcesAndBothLockTables() throws Exception {
    Path dbPath = Files.createTempFile("l025-partial-rollback-", ".db");
    try {
      Database db = initTestDatabase(dbPath);
      seedCharacter(db, 701L, "RichA", 10_000L, 5, 0, 1, 30_000L);
      seedCharacter(db, 702L, "PoorB", 1_000L, 5, 0, 1, 30_000L);

      var starter = new L025PartyMazeAtomicStarter(db, new Random(77L));
      var req = new L025PartyMazeAtomicStarter.PartyStartRequest(
          9200,
          MAZE_STAGE_ID,
          2,
          List.of(
              new L025PartyMazeAtomicStarter.MemberCandidate(701L, "RichA", true, null, 2, TEST_DAY),
              new L025PartyMazeAtomicStarter.MemberCandidate(702L, "PoorB", true, null, 2, TEST_DAY)));

      var outcome = starter.tryStartAtomic(
          sampleMaze(1, 0), req, L025PartyMazeAtomicStarterTest::readLivePower);
      check(!outcome.started()
          && L025PartyMazeAtomicStarter.CODE_INSUFFICIENT_GOLD.equals(outcome.code()),
          "金币不足必须返回 INSUFFICIENT_GOLD，实际=" + outcome.code());
      assertResources(db, 701L, 10_000L, 5, 0);
      assertResources(db, 702L, 1_000L, 5, 0);
      check(countRows(db, "l025_party_maze_run_lock") == 0L, "回滚后队伍锁表必须为空");
      check(countRows(db, "l025_character_maze_run_lock") == 0L, "回滚后角色锁表必须为空");
    } finally {
      deleteTempDb(dbPath);
    }
  }

  private static long readLivePower(Connection conn, long characterId) throws SQLException {
    String sql = "SELECT live_power FROM test_character_power WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static StageReferences.Maze sampleMaze(int baseClearStep, int bonusSteps) {
    Map<Integer, ParallelMazeRules.Step> levels = new LinkedHashMap<>();
    levels.put(1, new ParallelMazeRules.Step(
        70, 1000, "Boss_1", 10_000L, 1_000L, Map.of(TICKET_ID, 1), Map.of()));
    levels.put(2, new ParallelMazeRules.Step(
        70, 2000, "Boss_2", 15_000L, 2_500L, Map.of(TICKET_ID, 2), Map.of()));
    Map<Integer, ParallelMazeRules.Kind> kinds = Map.of(
        1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 50), 1));
    ParallelMazeRules.Rank normalRank = new ParallelMazeRules.Rank(
        "Normal", 10, 100, new ParallelMazeRules.Range(1, 1), 1.0, "Bundle_1", null, Map.of());
    ParallelMazeRules rules = new ParallelMazeRules(
        levels, kinds, Map.of("Normal", normalRank),
        new ParallelMazeRules.Range(10, 10), new ParallelMazeRules.Range(1, 1),
        5.0, List.of("Buff_Affix_Fire", "Buff_Affix_Ice"), 0.5,
        baseClearStep, bonusSteps, 10, 5, 100);
    StageReferences.Branch branch = new StageReferences.Branch(
        "Stage_Branch_A", "Sector_Boss", List.of("Sector_01", "Sector_02"), Set.of());
    return new StageReferences.Maze(
        MAZE_STAGE_ID, 300, 100, List.of(branch), levels.keySet(), rules);
  }

  private static Database initTestDatabase(Path dbPath) throws SQLException {
    Database db = new Database(dbPath.toString());
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("PRAGMA journal_mode=WAL");
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, gold INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE test_character_power("
              + "character_id INTEGER PRIMARY KEY, live_power INTEGER NOT NULL)");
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
      Database db, long charId, String name, long gold, int tickets,
      int baseSpent, int maxClearStep, long livePower) throws SQLException {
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
          "INSERT INTO test_character_power(character_id,live_power) VALUES(?,?)")) {
        ps.setLong(1, charId);
        ps.setLong(2, livePower);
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
        try (PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO character_inventory(character_id,item_id,equipped,stack_count) VALUES(?,?,0,?)")) {
          ps.setLong(1, charId);
          ps.setString(2, TICKET_ID);
          ps.setInt(3, tickets);
          ps.executeUpdate();
        }
      }
      L025ParallelMazeEntryGuard.recordClearStep(conn, charId, maxClearStep);
    }
  }

  private static void assertResources(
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
      check(spent == expectedBaseSpent, "char=" + charId + " fatigue=" + spent + " expected=" + expectedBaseSpent);
    }
  }

  private static long countRows(Database db, String table) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
      return rs.next() ? rs.getLong(1) : 0L;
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
