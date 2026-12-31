// 【模块职责】验证 L061 通关最短耗时风控（0ms/500ms/1000ms 边界）、同步游标与竞技场计数一致性及基线漏洞对照。
// 【上游入口与下游输出】直接测试 L061_StageSettlementModeGuard_PR1178，并在临时 SQLite 中对比 StageRankingStore/StageGradedRewardStore/StageG12LifecycleBridge。
// 【线程模型与不变量】单 JVM 隔离临时目录 SQLite，执行完毕自动清理临时文件，不触碰生产数据。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L061_StageSettlementModeGuard_PR1178 判定逻辑或接入桥接层后必须运行本测试。

package org.jfzr.redteam.fuzz;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.StageG12LifecycleBridge;
import org.jfzr.feature.StageGradedRewardStore;
import org.jfzr.feature.StageRankingStore;
import org.jfzr.redteam.guards.L061_StageSettlementModeGuard_PR1178;
import org.jfzr.redteam.guards.L061_StageSettlementModeGuard_PR1178.ClearTimeRejectReason;
import org.jfzr.redteam.guards.L061_StageSettlementModeGuard_PR1178.ClearTimeVerdict;

public final class L061_StageClearLootFuzzTest_PR1178 {
  private static final String ARENA_STAGE_ID = "Stage_Arena_Test01";
  private static int assertions;

  private L061_StageClearLootFuzzTest_PR1178() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l061-clear-time-guard-");
    try {
      verifyClearTimeBoundaries();
      verifyArenaCounterConsistencyTruthTable();
      verifyClearTimeSecConversion();
      verifyBaselineVulnerabilityReproduction(tempDir.resolve("baseline-poc.sqlite"));
      verifyGuardedBridgeEndToEnd(tempDir.resolve("guarded-bridge.sqlite"));
      verifyDeterministicFuzzInvariants();
      System.out.println(
          "PASS L061_StageClearLootFuzzTest_PR1178 assertions=" + assertions);
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyClearTimeBoundaries() {
    check(!L061_StageSettlementModeGuard_PR1178.isValidTimedClearMs(0L, 1000L), "0ms 必须被拦截");
    check(!L061_StageSettlementModeGuard_PR1178.isValidTimedClearMs(0L), "默认阈值下 0ms 必须被拦截");
    ClearTimeVerdict zeroVerdict = L061_StageSettlementModeGuard_PR1178.evaluateClearTime(0L);
    check(zeroVerdict.rejected(), "0ms verdict 应为拒绝");
    check(zeroVerdict.rejectReason() == ClearTimeRejectReason.ZERO_CLEAR_TIME, "0ms 拒绝原因应为 ZERO_CLEAR_TIME");

    check(!L061_StageSettlementModeGuard_PR1178.isValidTimedClearMs(500L, 1000L), "500ms 必须被拦截");
    check(!L061_StageSettlementModeGuard_PR1178.isValidTimedClearMs(1L, 1000L), "1ms 必须被拦截");
    check(!L061_StageSettlementModeGuard_PR1178.isValidTimedClearMs(999L, 1000L), "999ms 必须被拦截");
    ClearTimeVerdict fastVerdict = L061_StageSettlementModeGuard_PR1178.evaluateClearTime(500L, 1000L);
    check(fastVerdict.rejected(), "500ms verdict 应为拒绝");
    check(fastVerdict.rejectReason() == ClearTimeRejectReason.BELOW_MIN_CLEAR_TIME, "500ms 原因应为 BELOW_MIN_CLEAR_TIME");

    check(!L061_StageSettlementModeGuard_PR1178.isValidTimedClearMs(-1L, 1000L), "负数耗时必须被拦截");
    check(!L061_StageSettlementModeGuard_PR1178.isValidTimedClearMs(Long.MIN_VALUE, 1000L), "Long.MIN_VALUE 必须被拦截");
    ClearTimeVerdict negVerdict = L061_StageSettlementModeGuard_PR1178.evaluateClearTime(-50L);
    check(negVerdict.rejectReason() == ClearTimeRejectReason.NEGATIVE_CLEAR_TIME, "负数原因应为 NEGATIVE_CLEAR_TIME");

    long maxMs = L061_StageSettlementModeGuard_PR1178.DEFAULT_MAX_VALID_CLEAR_TIME_MS;
    check(L061_StageSettlementModeGuard_PR1178.isValidTimedClearMs(1000L, 1000L), "1000ms 合法边界必须放行");
    check(L061_StageSettlementModeGuard_PR1178.isValidTimedClearMs(1000L), "默认阈值下 1000ms 必须放行");
    check(L061_StageSettlementModeGuard_PR1178.isValidTimedClearMs(1001L, 1000L), "1001ms 必须放行");
    check(L061_StageSettlementModeGuard_PR1178.isValidTimedClearMs(maxMs, 1000L), "最大合法耗时边界必须放行");
    ClearTimeVerdict okVerdict = L061_StageSettlementModeGuard_PR1178.evaluateClearTime(1000L);
    check(okVerdict.valid(), "1000ms verdict 应为通过");
    check(okVerdict.rejectReason() == ClearTimeRejectReason.NONE, "1000ms 拒绝原因应为 NONE");

    check(!L061_StageSettlementModeGuard_PR1178.isValidTimedClearMs(maxMs + 1L, 1000L), "超出最大耗时必须被拦截");
    check(!L061_StageSettlementModeGuard_PR1178.isValidTimedClearMs(Long.MAX_VALUE, 1000L), "Long.MAX_VALUE 必须被拦截");
    check(!L061_StageSettlementModeGuard_PR1178.isValidTimedClearMs(0L, 0L), "非法阈值 0L 必须 fail-closed");
    check(!L061_StageSettlementModeGuard_PR1178.isValidTimedClearMs(1000L, -1L), "负数阈值必须 fail-closed");
    check(!L061_StageSettlementModeGuard_PR1178.isValidTimedClearMs(1000L, maxMs + 1L), "超上限阈值必须 fail-closed");
  }

  private static void verifyArenaCounterConsistencyTruthTable() {
    check(L061_StageSettlementModeGuard_PR1178.shouldAdvanceArenaCounter(true, true), "榜单接收且游标占位成功时应推进计数");
    check(!L061_StageSettlementModeGuard_PR1178.shouldAdvanceArenaCounter(false, true), "榜单拒收时不得推进计数");
    check(!L061_StageSettlementModeGuard_PR1178.shouldAdvanceArenaCounter(true, false), "重复游标未占位时不得推进计数");
    check(!L061_StageSettlementModeGuard_PR1178.shouldAdvanceArenaCounter(false, false), "双失败时不得推进计数");
  }

  private static void verifyClearTimeSecConversion() {
    check(L061_StageSettlementModeGuard_PR1178.toClearTimeMs(0.0) == 0L, "0.0s 应映射为 0L");
    check(L061_StageSettlementModeGuard_PR1178.toClearTimeMs(-2.5) == 0L, "负秒数应映射为 0L");
    check(L061_StageSettlementModeGuard_PR1178.toClearTimeMs(Double.NaN) == 0L, "NaN 应映射为 0L");
    check(L061_StageSettlementModeGuard_PR1178.toClearTimeMs(Double.POSITIVE_INFINITY) == 0L, "+Inf 应映射为 0L");
    check(L061_StageSettlementModeGuard_PR1178.toClearTimeMs(0.5) == 500L, "0.5s 应映射为 500L");
    check(L061_StageSettlementModeGuard_PR1178.toClearTimeMs(1.0) == 1000L, "1.0s 应映射为 1000L");
    long overflowMs = L061_StageSettlementModeGuard_PR1178.toClearTimeMs(100_000.0);
    check(!L061_StageSettlementModeGuard_PR1178.isValidTimedClearMs(overflowMs), "超大秒数转换结果必须被拦截");
  }

  private static void verifyBaselineVulnerabilityReproduction(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initStageClearTables(db);
      insertClearCommit(db, 1001, "run-zero-ms", ARENA_STAGE_ID, 0.0);
      insertClearCommit(db, 1002, "run-fast-500ms", ARENA_STAGE_ID, 0.5);

      P12WaveStateDao dao = new P12WaveStateDao(db);
      StageG12LifecycleBridge.syncPendingClearsForCharacter(dao, 1001, null);
      StageG12LifecycleBridge.syncPendingClearsForCharacter(dao, 1002, null);

      check(countRankRows(db, 1001) == 1, "基线缺陷复现：0ms 脏记录被放行写入 g12_stage_wave_rank");
      check(countRankRows(db, 1002) == 0, "基线行为：500ms 被 StageRankingStore 拒收");
      check(dao.loadProgressionLevel(1001, "arena_clear_count", 0) == 1, "基线缺陷复现：0ms 误增 arena_clear_count");
      check(dao.loadProgressionLevel(1002, "arena_clear_count", 0) == 1, "基线缺陷复现：500ms 榜单拒收后仍误增 arena_clear_count");
      check(countGradedRows(db, 1002) >= 1, "基线缺陷复现：500ms 仍写入 g12_graded_stage_progress");
    }
  }

  private static void verifyGuardedBridgeEndToEnd(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initStageClearTables(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      boolean zeroAdvanced = applyGuardedArenaClear(dao, 2001, "run-0ms", ARENA_STAGE_ID, 0.0);
      boolean fastAdvanced = applyGuardedArenaClear(dao, 2002, "run-500ms", ARENA_STAGE_ID, 0.5);
      boolean validFirst = applyGuardedArenaClear(dao, 2003, "run-1000ms", ARENA_STAGE_ID, 1.0);
      boolean validReplay = applyGuardedArenaClear(dao, 2003, "run-1000ms", ARENA_STAGE_ID, 1.0);
      boolean validSecond = applyGuardedArenaClear(dao, 2003, "run-12500ms", ARENA_STAGE_ID, 12.5);

      check(!zeroAdvanced, "受控链路：0ms 不得推进计数");
      check(!fastAdvanced, "受控链路：500ms 不得推进计数");
      check(validFirst, "受控链路：1000ms 首次合法通关必须入榜并推进计数");
      check(!validReplay, "受控链路：重复 runId 游标已占位，不得重复递增计数");
      check(validSecond, "受控链路：新 runId 12500ms 合法通关必须正常推进计数");

      check(countRankRows(db, 2001) == 0, "受控链路：0ms 产生 0 条脏榜");
      check(countRankRows(db, 2002) == 0, "受控链路：500ms 产生 0 条脏榜");
      check(countGradedRows(db, 2001) == 0, "受控链路：0ms 不得解锁阶段奖励");
      check(countGradedRows(db, 2002) == 0, "受控链路：500ms 不得解锁阶段奖励");
      check(dao.loadProgressionLevel(2001, "arena_clear_count", 0) == 0, "受控链路：0ms arena_clear_count 为 0");
      check(dao.loadProgressionLevel(2002, "arena_clear_count", 0) == 0, "受控链路：500ms arena_clear_count 为 0");

      check(countRankRows(db, 2003) == 1, "受控链路：合法角色 2003 正常上榜");
      check(countGradedRows(db, 2003) >= 1, "受控链路：合法角色 2003 正常写入阶段进度");
      check(dao.loadProgressionLevel(2003, "arena_clear_count", 0) == 2, "受控链路：角色 2003 两次不同合法通关计数为 2");
    }
  }

  private static boolean applyGuardedArenaClear(
      P12WaveStateDao dao, int characterId, String runId, String stageId, double clearTimeSec) {
    long clearTimeMs = L061_StageSettlementModeGuard_PR1178.toClearTimeMs(clearTimeSec);
    ClearTimeVerdict verdict =
        L061_StageSettlementModeGuard_PR1178.auditAndEvaluateBridgeClear(
            characterId, runId, stageId, clearTimeMs);
    if (verdict.rejected()) {
      return false;
    }
    boolean rankingAccepted =
        StageRankingStore.recordArenaClear(
            dao, characterId, "Hero" + characterId, 1, 70, 3, 5000, clearTimeMs, 2500L, false);
    if (!rankingAccepted) {
      StageRankingStore.StageRankPage page =
          StageRankingStore.queryPage(dao, StageRankingStore.BOARD_ARENA, characterId, 1, 1);
      rankingAccepted = page.targetEntry() != null;
    }
    if (!rankingAccepted) {
      return false;
    }
    StageGradedRewardStore.recordGradedClear(
        dao, characterId, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 3, 1, clearTimeMs);
    StageGradedRewardStore.recordGradedClear(dao, characterId, stageId, 3, 1, clearTimeMs);
    boolean cursorClaimed = claimTestCursor(dao, characterId, runId);
    if (L061_StageSettlementModeGuard_PR1178.shouldAdvanceArenaCounter(rankingAccepted, cursorClaimed)) {
      dao.incrementProgressionLevel(characterId, "arena_clear_count", stageId, 1);
      return true;
    }
    return false;
  }

  private static void verifyDeterministicFuzzInvariants() {
    Random rng = new Random(20260061L);
    long maxMs = L061_StageSettlementModeGuard_PR1178.DEFAULT_MAX_VALID_CLEAR_TIME_MS;
    for (int i = 0; i < 200; i++) {
      long sampleMs = nextFuzzClearTime(rng, i, maxMs);
      boolean expectedValid = sampleMs >= 1000L && sampleMs <= maxMs;
      boolean actualValid = L061_StageSettlementModeGuard_PR1178.isValidTimedClearMs(sampleMs, 1000L);
      check(actualValid == expectedValid, "Fuzz 耗时不变量失配: sampleMs=" + sampleMs);

      boolean rankingAccepted = rng.nextBoolean();
      boolean cursorClaimed = rng.nextBoolean();
      boolean counterOk =
          L061_StageSettlementModeGuard_PR1178.shouldAdvanceArenaCounter(rankingAccepted, cursorClaimed);
      check(counterOk == (rankingAccepted && cursorClaimed), "Fuzz 计数推进不变量失配");
    }
  }

  private static long nextFuzzClearTime(Random rng, int index, long maxMs) {
    int bucket = index % 5;
    if (bucket == 0) {
      return -1L - rng.nextInt(10_000);
    }
    if (bucket == 1) {
      return 0L;
    }
    if (bucket == 2) {
      return 1L + rng.nextInt(999);
    }
    if (bucket == 3) {
      return 1000L + rng.nextInt(3_600_000);
    }
    return maxMs + 1L + rng.nextInt(100_000);
  }

  private static void initStageClearTables(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, name TEXT, class_id INTEGER, level INTEGER)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS stage_clear_commit ("
              + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL, "
              + "difficulty TEXT NOT NULL, clear_time_sec REAL NOT NULL, "
              + "clear_exp INTEGER NOT NULL, clear_gold INTEGER NOT NULL)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS g12_clear_sync_cursor ("
              + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, synced_at INTEGER NOT NULL, "
              + "PRIMARY KEY (character_id, run_id))");
    }
  }

  private static void insertClearCommit(
      Database db, int characterId, String runId, String stageId, double clearTimeSec)
      throws SQLException {
    try (Connection conn = db.open()) {
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT OR REPLACE INTO game_character (id, name, class_id, level) VALUES (?, ?, 1, 70)")) {
        ps.setInt(1, characterId);
        ps.setString(2, "Tester" + characterId);
        ps.executeUpdate();
      }
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT INTO stage_clear_commit "
                  + "(character_id, run_id, stage_id, difficulty, clear_time_sec, clear_exp, clear_gold) "
                  + "VALUES (?, ?, ?, 'HARD', ?, 5000, 1000)")) {
        ps.setInt(1, characterId);
        ps.setString(2, runId);
        ps.setString(3, stageId);
        ps.setDouble(4, clearTimeSec);
        ps.executeUpdate();
      }
    }
  }

  private static boolean claimTestCursor(P12WaveStateDao dao, int characterId, String runId) {
    return dao.runAtomic(
        true,
        conn -> {
          String sql =
              "INSERT OR IGNORE INTO g12_clear_sync_cursor (character_id, run_id, synced_at) "
                  + "VALUES (?, ?, ?)";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, characterId);
            ps.setString(2, runId);
            ps.setLong(3, System.currentTimeMillis());
            return ps.executeUpdate() == 1;
          }
        });
  }

  private static int countRankRows(Database db, int characterId) throws SQLException {
    return queryCount(
        db,
        "SELECT COUNT(*) FROM g12_stage_wave_rank WHERE character_id = ?",
        characterId);
  }

  private static int countGradedRows(Database db, int characterId) throws SQLException {
    return queryCount(
        db,
        "SELECT COUNT(*) FROM g12_graded_stage_progress WHERE character_id = ?",
        characterId);
  }

  private static int queryCount(Database db, String sql, int characterId) throws SQLException {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    } catch (SQLException failure) {
      if (failure.getMessage() != null && failure.getMessage().contains("no such table")) {
        return 0;
      }
      throw failure;
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L061_StageClearLootFuzzTest_PR1178 failed: " + label);
    }
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream
          .sorted((a, b) -> b.compareTo(a))
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (IOException ignored) {
                  // 临时目录清理由进程退出兜底
                }
              });
    }
  }
}
