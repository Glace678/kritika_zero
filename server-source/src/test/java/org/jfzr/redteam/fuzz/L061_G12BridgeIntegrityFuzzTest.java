// 【模块职责】红队实弹复现并验证 L061 跨模式隔离、权威扇区计数、短时拒榜短路、非分级禁写及先翻牌账本保真矩阵。
// 【上游入口与下游输出】在隔离临时 SQLite 实测未接线漏洞与 L061_G12BridgeIntegrityGuard 拦截/放行，输出断言汇总。
// 【线程模型与不变量】单 JVM 临时目录隔离，不触碰生产库或存量源码，执行完毕清理临时目录并关闭数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L061_G12BridgeIntegrityGuard 或接线逻辑后必须运行本套件确保全绿。

package org.jfzr.redteam.fuzz;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.jfzr.combat.ChaosTower;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.StageG12LifecycleBridge;
import org.jfzr.feature.StageGradedRewardStore;
import org.jfzr.feature.StageRankingStore;
import org.jfzr.feature.StageRankingStore.RecordOutcome;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.redteam.guards.L061_G12BridgeIntegrityGuard;
import org.jfzr.redteam.guards.L061_G12BridgeIntegrityGuard.AuthorityDecision;
import org.jfzr.redteam.guards.L061_G12BridgeIntegrityGuard.BridgeMode;
import org.jfzr.redteam.guards.L061_G12BridgeIntegrityGuard.BridgePlan;
import org.jfzr.redteam.guards.L061_G12BridgeIntegrityGuard.PostRankDecision;
import org.jfzr.redteam.guards.L061_G12BridgeIntegrityGuard.ScoringBaseline;
import org.jfzr.session.Session;

public final class L061_G12BridgeIntegrityFuzzTest {
  private static int assertions;

  private L061_G12BridgeIntegrityFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l061-g12-bridge-integrity-");
    try {
      matrix1_ChaosTowerCrossModeIsolation(tempDir.resolve("m1.sqlite"));
      matrix2_HeroNineAmplificationVsAuthoritativeSectors(tempDir.resolve("m2.sqlite"));
      matrix3_SubSecondSpeedhackAndRankingShortCircuit(tempDir.resolve("m3.sqlite"));
      matrix4_NonGradedStageWriteRestrictionAndNormalFlow(tempDir.resolve("m4.sqlite"));
      matrix5_CardFirstZeroLedgerScoreFidelity(tempDir.resolve("m5.sqlite"));
      System.out.println(
          "PASS L061_G12BridgeIntegrityFuzzTest assertions=" + assertions);
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void matrix1_ChaosTowerCrossModeIsolation(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initTestSchema(db);
      seedCharacter(db, 101, "TowerExploiter", 1, 70);
      seedCharacter(db, 102, "TowerGuarded", 1, 70);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // Baseline unwired exploit: ChaosTower_Rank + HERO pollutes ARENA_GRADED to tier 9 -> 0x7408 claims 1..9
      insertClearCommit(db, 101, "run-ct-unwired", ChaosTower.ID, "HERO", 25.0, 5000, 3000);
      StageG12LifecycleBridge.syncPendingClearsForCharacter(dao, 101, null);
      int unwiredGraded = readGradedProgress(db, 101, StageGradedRewardStore.DEFAULT_GRADED_STAGE);
      check(unwiredGraded == 9, "基线实证：未接线时 ChaosTower_Rank+HERO 应将 ARENA_GRADED 放大至 9，实际=" + unwiredGraded);
      int unwiredClaimed = claimGradedTiers(dao, 101, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 1, 9);
      check(unwiredClaimed == 9, "基线实证：未接线时 0x7408 应越级领满 9 档，实际=" + unwiredClaimed);

      // Guarded path: ChaosTower_Rank & variants blocked at authority + bridge entry
      String[] variants = {ChaosTower.ID, "chaostower_rank", "  ChaosTower_Rank ", "ChaosTower", "CHAOS_TOWER"};
      for (String variant : variants) {
        AuthorityDecision auth =
            L061_G12BridgeIntegrityGuard.evaluateClearAuthority(true, true, "run-ct-g", variant, 25_000L);
        check(!auth.allowed(), "独立结算模式必须被 hasClearAuthority 拒绝: " + variant);
        check("INDEPENDENT_SETTLEMENT_MODE".equals(auth.reason()), "拒绝原因应为 INDEPENDENT_SETTLEMENT_MODE");
      }

      Session towerSession = sessionWithClearedSectors(102, ChaosTower.ID, "run-ct-guarded", Set.of("ChaosTower_Rank/Floor1"));
      AuthorityDecision guardedAuth =
          L061_G12BridgeIntegrityGuard.evaluateClearAuthority(true, true, "run-ct-guarded", ChaosTower.ID, 25_000L);
      check(!guardedAuth.allowed(), "StageClearRewards.hasClearAuthority 门禁必须阻断 ChaosTower_Rank 写入 stage_clear_commit");
      if (guardedAuth.allowed()) {
        insertClearCommit(db, 102, "run-ct-guarded", ChaosTower.ID, "HERO", 25.0, 5000, 3000);
      }
      boolean applied = executeGuardedBridgeRow(db, dao, 102, "run-ct-guarded", ChaosTower.ID, "HERO", 25.0, 5000, 3000, towerSession);
      check(!applied, "防护胶囊必须拦截 ChaosTower_Rank 进入 G12 桥接");
      check(countRankRows(db, 102, StageRankingStore.BOARD_ARENA) == 0, "ChaosTower_Rank 不得写入 BOARD_ARENA");
      check(countRankRows(db, 102, StageRankingStore.BOARD_CHAOS_TOWER) == 0, "ChaosTower_Rank 不得经普通桥接写入榜单");
      check(readGradedProgress(db, 102, StageGradedRewardStore.DEFAULT_GRADED_STAGE) == 0, "ChaosTower_Rank 不得写入 ARENA_GRADED");
      check(countCursorRows(db, 102) == 0, "被拦截的 ChaosTower_Rank 不得推进 g12_clear_sync_cursor");
      check(dao.loadProgressionLevel(102, "arena_clear_count", 0) == 0, "被拦截时不得累加 arena_clear_count");
      check(claimGradedTiers(dao, 102, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 1, 9) == 0, "0x7408 必须 0 件发奖");
      System.out.println("  [OK] Matrix 1: ChaosTower_Rank 跨模式隔离与 0x7408 零发奖验证通过");
    }
  }

  private static void matrix2_HeroNineAmplificationVsAuthoritativeSectors(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initTestSchema(db);
      seedCharacter(db, 201, "HeroUnwired", 2, 70);
      seedCharacter(db, 202, "HeroGuarded1", 2, 70);
      seedCharacter(db, 203, "HeroGuarded3", 2, 70);
      seedCharacter(db, 204, "HeroZeroSector", 2, 70);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // Baseline unwired exploit: 1 sector Arena_Stage01 + HERO -> amplified to 9
      insertClearCommit(db, 201, "run-hero-unwired", "Arena_Stage01", "HERO", 30.0, 4000, 2000);
      StageG12LifecycleBridge.syncPendingClearsForCharacter(dao, 201, null);
      check(readGradedProgress(db, 201, StageGradedRewardStore.DEFAULT_GRADED_STAGE) == 9,
          "基线实证：未接线时 HERO 难度将单扇区放大为 9");

      // Guarded 1 sector on HERO -> strictly 1, not 9
      Session oneSector = sessionWithClearedSectors(
          202, "Arena_Stage01", "run-hero-g1", Set.of("Arena_Stage01/Sector01", "OtherStage/Sector02"));
      check(L061_G12BridgeIntegrityGuard.resolveAuthoritativeClearedSectors(oneSector.clearedSectors(), "Arena_Stage01") == 1,
          "权威扇区数必须只统计当前关卡实清扇区");
      boolean applied1 = executeGuardedBridgeRow(db, dao, 202, "run-hero-g1", "Arena_Stage01", "HERO", 30.0, 4000, 2000, oneSector);
      check(applied1, "合法 1 扇区 Arena_Stage01 应放行");
      check(readRankClearedSectors(db, 202, StageRankingStore.BOARD_ARENA) == 1, "HERO 单扇区榜单层数必须为 1 而非 9");
      check(readGradedProgress(db, 202, StageGradedRewardStore.DEFAULT_GRADED_STAGE) == 1, "分级进度必须为 1");
      check(claimSingleGradedTier(dao, 202, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 1), "1 档应合法放行");
      check(!claimSingleGradedTier(dao, 202, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 2), "2 档必须拒绝");
      check(!claimSingleGradedTier(dao, 202, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 9), "9 档必须拒绝");

      // Guarded 3 sectors on NORMAL -> strictly 3
      Session threeSectors = sessionWithClearedSectors(
          203, "Arena_Stage01", "run-hero-g3",
          Set.of("Arena_Stage01/Sector01", "Arena_Stage01/Sector02", "Arena_Stage01/Sector03"));
      boolean applied3 = executeGuardedBridgeRow(db, dao, 203, "run-hero-g3", "Arena_Stage01", "NORMAL", 45.0, 4000, 2000, threeSectors);
      check(applied3, "合法 3 扇区 Arena_Stage01 应放行");
      check(readRankClearedSectors(db, 203, StageRankingStore.BOARD_ARENA) == 3, "3 扇区榜单层数必须为 3");
      check(claimGradedTiers(dao, 203, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 1, 3) == 3, "1..3 档应全部放行");
      check(!claimSingleGradedTier(dao, 203, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 4), "4 档必须拒绝");

      // Zero cleared sectors -> rejected
      Session zeroSectors = sessionWithClearedSectors(204, "Arena_Stage01", "run-hero-g0", Set.of("OtherStage/Sector01"));
      boolean applied0 = executeGuardedBridgeRow(db, dao, 204, "run-hero-g0", "Arena_Stage01", "HERO", 30.0, 4000, 2000, zeroSectors);
      check(!applied0, "当前关卡 0 清场扇区必须被拒绝");
      check(countRankRows(db, 204, StageRankingStore.BOARD_ARENA) == 0, "0 清场扇区不得入榜");
      System.out.println("  [OK] Matrix 2: HERO->9 难度放大拦截与权威扇区计数验证通过");
    }
  }

  private static void matrix3_SubSecondSpeedhackAndRankingShortCircuit(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initTestSchema(db);
      seedCharacter(db, 301, "SpeedUnwired", 3, 70);
      seedCharacter(db, 302, "SpeedGuarded", 3, 70);
      seedCharacter(db, 303, "ValidRepeat", 3, 70);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // Baseline unwired exploit: 250ms skipped by StageRankingStore, yet bridge still writes graded/cursor/count
      insertClearCommit(db, 301, "run-fast-unwired", "Arena_Stage01", "HERO", 0.25, 3000, 2000);
      StageG12LifecycleBridge.syncPendingClearsForCharacter(dao, 301, null);
      check(countRankRows(db, 301, StageRankingStore.BOARD_ARENA) == 0, "基线实证：250ms 被榜单拒收");
      check(readGradedProgress(db, 301, StageGradedRewardStore.DEFAULT_GRADED_STAGE) > 0, "基线实证：拒榜后仍错误写入分级进度");
      check(dao.loadProgressionLevel(301, "arena_clear_count", 0) == 1, "基线实证：拒榜后仍误增 arena_clear_count");

      // Guarded sub-second & invalid boundary checks + randomized fuzz
      long[] invalidTimes = {Long.MIN_VALUE, -1L, 0L, 1L, 250L, 500L, 999L, 86_400_001L};
      for (long ms : invalidTimes) {
        AuthorityDecision auth =
            L061_G12BridgeIntegrityGuard.evaluateClearAuthority(true, true, "run-t", "Arena_Stage01", ms);
        check(!auth.allowed(), "异常耗时必须被拒绝: " + ms + "ms");
      }
      Random rng = new Random(2026061L);
      for (int i = 0; i < 100; i++) {
        long fastMs = rng.nextInt(1000);
        check(!L061_G12BridgeIntegrityGuard.isValidClearTimeMs(fastMs), "随机 <1000ms 必须拒绝: " + fastMs);
      }

      Session fastSession = sessionWithClearedSectors(302, "Arena_Stage01", "run-fast-g", Set.of("Arena_Stage01/Sector01"));
      boolean fastApplied = executeGuardedBridgeRow(db, dao, 302, "run-fast-g", "Arena_Stage01", "NORMAL", 0.25, 3000, 2000, fastSession);
      check(!fastApplied, "<1000ms 必须被胶囊短路");
      check(countRankRows(db, 302, StageRankingStore.BOARD_ARENA) == 0, "<1000ms 0 脏榜");
      check(readGradedProgress(db, 302, StageGradedRewardStore.DEFAULT_GRADED_STAGE) == 0, "<1000ms 0 分级进度");
      check(countCursorRows(db, 302) == 0, "<1000ms 不推游标");
      check(dao.loadProgressionLevel(302, "arena_clear_count", 0) == 0, "<1000ms 不增计数");

      // Post-ranking short-circuit truth table
      BridgePlan validPlan;
      try (Connection conn = db.open()) {
        validPlan = L061_G12BridgeIntegrityGuard.evaluateBridgeRow(
            conn, 303, "run-ok-1", "Arena_Stage01", "NORMAL", 1.0, 4000, 2000,
            sessionWithClearedSectors(303, "Arena_Stage01", "run-ok-1", Set.of("Arena_Stage01/Sector01")));
      }
      check(validPlan.accepted() && validPlan.clearTimeMs() == 1000L, "1000ms 合法边界必须放行");
      PostRankDecision skippedInvalid = L061_G12BridgeIntegrityGuard.evaluatePostRanking(validPlan, RecordOutcome.SKIPPED_INVALID);
      check(!skippedInvalid.allowGradedWrite() && !skippedInvalid.allowCursorAdvance() && !skippedInvalid.allowArenaClearCount(),
          "SKIPPED_INVALID 必须全面短路");
      PostRankDecision writeFailed = L061_G12BridgeIntegrityGuard.evaluatePostRanking(validPlan, RecordOutcome.WRITE_FAILED);
      check(!writeFailed.allowGradedWrite() && !writeFailed.allowCursorAdvance() && !writeFailed.allowArenaClearCount(),
          "WRITE_FAILED 必须全面短路");
      PostRankDecision notBetter = L061_G12BridgeIntegrityGuard.evaluatePostRanking(validPlan, RecordOutcome.SKIPPED_NOT_BETTER);
      check(notBetter.allowGradedWrite() && notBetter.allowCursorAdvance() && notBetter.allowArenaClearCount(),
          "合法慢速复刷 SKIPPED_NOT_BETTER 应正常推进游标与计数");
      System.out.println("  [OK] Matrix 3: <1000ms 刷榜门禁与 RecordOutcome 拒榜短路验证通过");
    }
  }

  private static void matrix4_NonGradedStageWriteRestrictionAndNormalFlow(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initTestSchema(db);
      seedCharacter(db, 401, "NormalDungeonPlayer", 4, 70);
      seedCharacter(db, 402, "MonsterWavePlayer", 4, 70);
      seedCharacter(db, 403, "SpoofStagePlayer", 4, 70);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // Normal dungeon must never write StageGradedRewardStore
      Session normalSession = sessionWithClearedSectors(401, "Stage01", "run-norm-1", Set.of("Stage01/Sector01"));
      boolean normalApplied = executeGuardedBridgeRow(db, dao, 401, "run-norm-1", "Stage01", "HERO", 40.0, 5000, 3000, normalSession);
      check(normalApplied, "普通副本合法通关应推进游标");
      check(countRankRows(db, 401, StageRankingStore.BOARD_ARENA) == 0, "普通副本不得写入 BOARD_ARENA");
      check(readGradedProgress(db, 401, StageGradedRewardStore.DEFAULT_GRADED_STAGE) == 0, "普通副本不得写入分级进度");
      check(claimGradedTiers(dao, 401, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 1, 9) == 0, "普通副本 0x7408 必须 0 发奖");

      // MonsterWave writes only BOARD_MONSTER_WAVE, zero graded reward
      Session mwSession = sessionWithClearedSectors(
          402, "MonsterWave_Stage01", "run-mw-1",
          Set.of("MonsterWave_Stage01/W1", "MonsterWave_Stage01/W2", "MonsterWave_Stage01/W3", "MonsterWave_Stage01/W4"));
      boolean mwApplied = executeGuardedBridgeRow(db, dao, 402, "run-mw-1", "MonsterWave_Stage01", "NORMAL", 60.0, 6000, 4000, mwSession);
      check(mwApplied, "合法 MonsterWave 应放行");
      check(readRankClearedSectors(db, 402, StageRankingStore.BOARD_MONSTER_WAVE) == 4, "MonsterWave 应写入 BOARD_MONSTER_WAVE=4");
      check(countRankRows(db, 402, StageRankingStore.BOARD_ARENA) == 0, "MonsterWave 不得污染 BOARD_ARENA");
      check(readGradedProgress(db, 402, StageGradedRewardStore.DEFAULT_GRADED_STAGE) == 0, "MonsterWave 不得写入分级进度");
      check(claimGradedTiers(dao, 402, StageGradedRewardStore.DEFAULT_GRADED_STAGE, 1, 9) == 0, "MonsterWave 0x7408 必须 0 发奖");

      // Substring-spoofed stage names must never be classified as graded or arena
      String[] spoofStages = {
        "Event_ChaosTrial", "Tower_Floor99", "Arena_Village01",
        "Graded_FakeStage", "Infinite_Dungeon01", "MonsterWave_Town01"
      };
      for (String spoof : spoofStages) {
        check(!L061_G12BridgeIntegrityGuard.isGradedRewardStage(spoof), "伪装关卡不得进入分级白名单: " + spoof);
        check(L061_G12BridgeIntegrityGuard.classifyMode(spoof) == BridgeMode.STANDARD, "伪装关卡应归类 STANDARD: " + spoof);
      }
      Session spoofSession = sessionWithClearedSectors(403, "Graded_FakeStage", "run-spoof-1", Set.of("Graded_FakeStage/S1"));
      executeGuardedBridgeRow(db, dao, 403, "run-spoof-1", "Graded_FakeStage", "HERO", 20.0, 2000, 1000, spoofSession);
      check(readGradedProgress(db, 403, StageGradedRewardStore.DEFAULT_GRADED_STAGE) == 0, "子串伪装关卡不得写入分级进度");
      System.out.println("  [OK] Matrix 4: 非分级关卡禁写与 MonsterWave/普通副本隔离验证通过");
    }
  }

  private static void matrix5_CardFirstZeroLedgerScoreFidelity(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initTestSchema(db);
      seedStageInfo(db, "Arena_Stage01", 10_000L, 5_000L, "HERO", "0.5", "0.6");
      seedCharacter(db, 501, "SubmitFirst", 5, 70);
      seedCharacter(db, 502, "CardFirstLedger", 5, 70);
      seedCharacter(db, 503, "CardFirstStageInfo", 5, 70);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // Expected net rewards: exp = 10000 * 1.5 = 15000, gold = 5000 * 1.6 = 8000 -> scorePoint = 23000
      Session s1 = sessionWithClearedSectors(501, "Arena_Stage01", "run-order-a", Set.of("Arena_Stage01/S1", "Arena_Stage01/S2"));
      Session s2 = sessionWithClearedSectors(502, "Arena_Stage01", "run-order-b", Set.of("Arena_Stage01/S1", "Arena_Stage01/S2"));
      Session s3 = sessionWithClearedSectors(503, "Arena_Stage01", "run-order-c", Set.of("Arena_Stage01/S1", "Arena_Stage01/S2"));

      // Baseline distortion: clear_exp=0, clear_gold=0 gives score=2000 instead of 23000
      int distortedScore = L061_G12BridgeIntegrityGuard.deriveScorePoint(2, 0L, 0L);
      check(distortedScore == 2000, "基线实证：归零账本导致分数跌至 2000，实际=" + distortedScore);

      // Order A: 0x3BBF first -> commit has (15000, 8000)
      boolean okA = executeGuardedBridgeRow(db, dao, 501, "run-order-a", "Arena_Stage01", "HERO", 35.0, 15_000L, 8_000L, s1);
      check(okA, "先提交后翻牌应放行");

      // Order B: 0x1B1D card flip first -> p3_stage_ledger recorded XP(10000+5000) & GOLD(5000+3000), commit has (0, 0)
      seedCardLedger(db, 502, "run-order-b", 10_000L, 5_000L, 5_000L, 3_000L);
      boolean okB = executeGuardedBridgeRow(db, dao, 502, "run-order-b", "Arena_Stage01", "HERO", 35.0, 0L, 0L, s2);
      check(okB, "先翻牌(p3_stage_ledger)后提交应放行");

      // Order C: card settled without p3_stage_ledger -> StageInfo + StageDifficultySettingInfo fallback
      boolean okC = executeGuardedBridgeRow(db, dao, 503, "run-order-c", "Arena_Stage01", "HERO", 35.0, 0L, 0L, s3);
      check(okC, "先翻牌(StageInfo 回退)后提交应放行");

      int scoreA = readRankScore(db, 501, StageRankingStore.BOARD_ARENA);
      int scoreB = readRankScore(db, 502, StageRankingStore.BOARD_ARENA);
      int scoreC = readRankScore(db, 503, StageRankingStore.BOARD_ARENA);
      check(scoreA == 23_000, "先提交分数应为 23000，实际=" + scoreA);
      check(scoreB == scoreA, "先翻牌(ledger)分数必须与先提交完全一致: " + scoreB + " vs " + scoreA);
      check(scoreC == scoreA, "先翻牌(StageInfo)分数必须与先提交完全一致: " + scoreC + " vs " + scoreA);

      try (Connection conn = db.open()) {
        ScoringBaseline bLedger = L061_G12BridgeIntegrityGuard.resolveScoringBaseline(
            conn, 502, "run-order-b", "Arena_Stage01", "HERO", 0L, 0L);
        ScoringBaseline bStage = L061_G12BridgeIntegrityGuard.resolveScoringBaseline(
            conn, 503, "run-order-c", "Arena_Stage01", "HERO", 0L, 0L);
        check("P3_STAGE_LEDGER".equals(bLedger.source()), "存在 p3_stage_ledger 时应优先回退账本");
        check("STAGE_INFO_FALLBACK".equals(bStage.source()), "无 p3_stage_ledger 时应回退 StageInfo");
      }
      System.out.println("  [OK] Matrix 5: 先翻牌/后翻牌双序榜单评分 100% 一致 (score=" + scoreA + ")");
    }
  }

  private static boolean executeGuardedBridgeRow(
      Database db, P12WaveStateDao dao, int charId, String runId, String stageId,
      String difficulty, double clearTimeSec, long commitExp, long commitGold, Session session)
      throws SQLException {
    BridgePlan plan;
    try (Connection conn = db.open()) {
      plan = L061_G12BridgeIntegrityGuard.evaluateBridgeRow(
          conn, charId, runId, stageId, difficulty, clearTimeSec, commitExp, commitGold, session);
    }
    if (!plan.accepted()) {
      return false;
    }
    RecordOutcome outcome = recordByMode(dao, charId, plan);
    PostRankDecision post = L061_G12BridgeIntegrityGuard.evaluatePostRanking(plan, outcome);
    if (post.allowGradedWrite()) {
      StageGradedRewardStore.recordGradedClear(
          dao, charId, StageGradedRewardStore.DEFAULT_GRADED_STAGE,
          plan.clearedSectors(), 1, plan.clearTimeMs());
    }
    if (!post.allowCursorAdvance()) {
      return false;
    }
    boolean claimed = claimCursor(dao, charId, runId);
    if (claimed && post.allowArenaClearCount()) {
      dao.incrementProgressionLevel(charId, "arena_clear_count", stageId, 1);
    }
    return claimed;
  }

  private static RecordOutcome recordByMode(P12WaveStateDao dao, int charId, BridgePlan plan) {
    if (plan.mode() == BridgeMode.MONSTER_WAVE) {
      return StageRankingStore.recordMonsterWaveClearOutcome(
          dao, charId, "Player" + charId, 1, 70,
          plan.clearedSectors(), plan.scorePoint(), plan.clearTimeMs(), plan.dps(), false);
    }
    if (plan.mode() == BridgeMode.ARENA_GRADED) {
      return StageRankingStore.recordArenaClearOutcome(
          dao, charId, "Player" + charId, 1, 70,
          plan.clearedSectors(), plan.scorePoint(), plan.clearTimeMs(), plan.dps(), false);
    }
    return RecordOutcome.RECORDED;
  }

  private static boolean claimCursor(P12WaveStateDao dao, int charId, String runId) {
    return dao.runAtomic(true, conn -> {
      try (Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS g12_clear_sync_cursor ("
                + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, "
                + "synced_at INTEGER NOT NULL, PRIMARY KEY (character_id, run_id))");
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT OR IGNORE INTO g12_clear_sync_cursor (character_id, run_id, synced_at) VALUES (?, ?, ?)")) {
        ps.setInt(1, charId);
        ps.setString(2, runId);
        ps.setLong(3, System.currentTimeMillis());
        return ps.executeUpdate() == 1;
      }
    });
  }

  private static int claimGradedTiers(P12WaveStateDao dao, int charId, String stageId, int from, int to) {
    int granted = 0;
    for (int tier = from; tier <= to; tier++) {
      if (claimSingleGradedTier(dao, charId, stageId, tier)) {
        granted++;
      }
    }
    return granted;
  }

  private static boolean claimSingleGradedTier(P12WaveStateDao dao, int charId, String stageId, int tier) {
    Session session = new Session("claim-" + charId + "-" + tier, null, null);
    session.characterId(charId);
    session.account("acc_" + charId);
    session.currentStage(stageId);
    byte[] body = new PacketWriter()
        .bytes(RoleListBuilder.wstr(stageId))
        .u32(tier)
        .toByteArray();
    Map<String, Object> overrides = new HashMap<>();
    P12CombatStageService.handleWave1(
        dao, charId, session, "StageSystem",
        new Packet(P12CombatStageService.OP_REQUEST_GRADED_REWARD, body), overrides);
    Object cleared = overrides.get("ClearedSectorCount");
    return cleared instanceof Long count && count == tier;
  }

  private static Session sessionWithClearedSectors(
      int charId, String stageId, String runId, Set<String> cleared) {
    Session session = new Session("sess-" + charId, null, null);
    session.characterId(charId);
    session.account("acc_" + charId);
    session.currentStage(stageId);
    session.dungeonRunId(runId);
    session.clearedSectors().addAll(cleared);
    return session;
  }

  private static void initTestSchema(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER DEFAULT 1, name TEXT NOT NULL, "
              + "class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 1, "
              + "exp INTEGER NOT NULL DEFAULT 0, gold INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_clear_commit ("
              + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL, "
              + "difficulty TEXT NOT NULL, clear_time_sec REAL NOT NULL, clear_exp INTEGER NOT NULL, "
              + "clear_gold INTEGER NOT NULL, body_hash TEXT NOT NULL, "
              + "PRIMARY KEY(character_id, run_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_stage_ledger ("
              + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, asset TEXT NOT NULL, "
              + "before_value INTEGER NOT NULL, stage_base INTEGER NOT NULL, "
              + "difficulty_delta INTEGER NOT NULL, card_delta INTEGER NOT NULL, "
              + "solo_delta INTEGER NOT NULL, cap_delta INTEGER NOT NULL, "
              + "after_value INTEGER NOT NULL, PRIMARY KEY(character_id, run_id, asset))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS StageInfo ("
              + "row_id INTEGER PRIMARY KEY AUTOINCREMENT, Id TEXT NOT NULL, "
              + "StageType TEXT NOT NULL DEFAULT 'STAGE', ClearExp INTEGER DEFAULT 0, ClearGold INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS StageDifficultySettingInfo ("
              + "row_id INTEGER PRIMARY KEY AUTOINCREMENT, Id TEXT NOT NULL, "
              + "StageClearBonus_ExpBonusRate TEXT, StageClearBonus_GoldBonusRate TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_exp_curve ("
              + "level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)");
      for (int lv = 1; lv <= 70; lv++) {
        st.execute("INSERT OR IGNORE INTO character_exp_curve(level, required_exp) VALUES(" + lv + ", 1000000)");
      }
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_progression_grant ("
              + "character_id INTEGER NOT NULL, grant_key TEXT NOT NULL, amount INTEGER NOT NULL, "
              + "source TEXT NOT NULL, created_at TEXT DEFAULT CURRENT_TIMESTAMP, "
              + "PRIMARY KEY(character_id, grant_key))");
      StageRankingStore.ensureSchema(conn);
      StageGradedRewardStore.ensureSchema(conn);
    }
  }

  private static void seedCharacter(Database db, int id, String name, int classId, int level)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO game_character(id, name, class_id, level, exp, gold) VALUES(?,?,?,?,0,0)")) {
      ps.setInt(1, id);
      ps.setString(2, name);
      ps.setInt(3, classId);
      ps.setInt(4, level);
      ps.executeUpdate();
    }
  }

  private static void insertClearCommit(
      Database db, int charId, String runId, String stageId, String difficulty,
      double clearTimeSec, long exp, long gold) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO stage_clear_commit(character_id, run_id, stage_id, difficulty, "
                + "clear_time_sec, clear_exp, clear_gold, body_hash) VALUES(?,?,?,?,?,?,?,?)")) {
      ps.setInt(1, charId);
      ps.setString(2, runId);
      ps.setString(3, stageId);
      ps.setString(4, difficulty);
      ps.setDouble(5, clearTimeSec);
      ps.setLong(6, exp);
      ps.setLong(7, gold);
      ps.setString(8, "test-hash");
      ps.executeUpdate();
    }
  }

  private static void seedCardLedger(
      Database db, int charId, String runId, long baseExp, long diffExp, long baseGold, long diffGold)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO p3_stage_ledger VALUES(?,?,?,?,?,?,?,?,?,?)")) {
      ps.setInt(1, charId);
      ps.setString(2, runId);
      ps.setString(3, "XP");
      ps.setLong(4, 1000L);
      ps.setLong(5, baseExp);
      ps.setLong(6, diffExp);
      ps.setLong(7, 0L);
      ps.setLong(8, 0L);
      ps.setLong(9, 0L);
      ps.setLong(10, 1000L + baseExp + diffExp);
      ps.executeUpdate();

      ps.setInt(1, charId);
      ps.setString(2, runId);
      ps.setString(3, "GOLD");
      ps.setLong(4, 500L);
      ps.setLong(5, baseGold);
      ps.setLong(6, diffGold);
      ps.setLong(7, 200L);
      ps.setLong(8, 0L);
      ps.setLong(9, 0L);
      ps.setLong(10, 500L + baseGold + diffGold + 200L);
      ps.executeUpdate();
    }
  }

  private static void seedStageInfo(
      Database db, String stageId, long baseExp, long baseGold, String diffId, String expRate, String goldRate)
      throws SQLException {
    try (Connection conn = db.open()) {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO StageInfo(Id, StageType, ClearExp, ClearGold) VALUES(?, 'STAGE', ?, ?)")) {
        ps.setString(1, stageId);
        ps.setLong(2, baseExp);
        ps.setLong(3, baseGold);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO StageDifficultySettingInfo(Id, StageClearBonus_ExpBonusRate, StageClearBonus_GoldBonusRate) VALUES(?,?,?)")) {
        ps.setString(1, diffId);
        ps.setString(2, expRate);
        ps.setString(3, goldRate);
        ps.executeUpdate();
      }
    }
  }

  private static int readGradedProgress(Database db, int charId, String stageId) throws SQLException {
    return queryInt(db,
        "SELECT COALESCE(MAX(cleared_sectors), 0) FROM g12_graded_stage_progress WHERE character_id=? AND stage_id=?",
        charId, stageId);
  }

  private static int countRankRows(Database db, int charId, String boardType) throws SQLException {
    return queryInt(db,
        "SELECT COUNT(*) FROM g12_stage_wave_rank WHERE character_id=? AND board_type=?",
        charId, boardType);
  }

  private static int readRankClearedSectors(Database db, int charId, String boardType) throws SQLException {
    return queryInt(db,
        "SELECT COALESCE(MAX(clear_sector_count), 0) FROM g12_stage_wave_rank WHERE character_id=? AND board_type=?",
        charId, boardType);
  }

  private static int readRankScore(Database db, int charId, String boardType) throws SQLException {
    return queryInt(db,
        "SELECT COALESCE(MAX(score_point), 0) FROM g12_stage_wave_rank WHERE character_id=? AND board_type=?",
        charId, boardType);
  }

  private static int countCursorRows(Database db, int charId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='g12_clear_sync_cursor'");
        ResultSet rs = ps.executeQuery()) {
      if (!rs.next() || rs.getInt(1) == 0) {
        return 0;
      }
    }
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM g12_clear_sync_cursor WHERE character_id=?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int queryInt(Database db, String sql, int charId, String key) throws SQLException {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setString(2, key);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("Assertion #" + assertions + " failed: " + message);
    }
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      List<Path> paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
