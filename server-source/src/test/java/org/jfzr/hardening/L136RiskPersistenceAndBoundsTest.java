// 【模块职责】验证 FairPlayRiskRegistry 跨重启 SQLite 快照恢复、高危优先 LRU 淘汰、FairPlayReportBridge 有界 STATES 与高危优先遥测复核。
// 【上游入口与下游输出】独立 main 入口直接驱动 FairPlayRiskRegistry、FairPlayEnforcementEngine 与 FairPlayReportBridge，并在 /tmp 下隔离建库。
// 【线程模型与不变量】单进程串行执行各场景并在 finally 中清理会话与临时目录，不污染仓储目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持 PROBE_4、INV_4、INV_5 与 >2000 流高危优先断言严格成立。

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.admin.AdminSupport;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.Signal;
import org.jfzr.fairplay.telemetry.MotionFilter;
import org.jfzr.fairplay.telemetry.ObservationStream;
import org.jfzr.fairplay.telemetry.ReviewFamily;
import org.jfzr.fairplay.telemetry.SequentialMonitor;
import org.jfzr.physics.Vec;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L136RiskPersistenceAndBoundsTest {
  private L136RiskPersistenceAndBoundsTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l136-risk-persistence-");
    try {
      verifyProbe4ReconnectLaunderingBlocked(tempDir);
      verifyInv5HighRiskSurvivesLruFlood(tempDir);
      verifyInv4StatesBounded();
      verifyTelemetryReviewPrioritizesHighRiskStreams();
      verifyLongWindowPersistenceResetAndLegacyCompat(tempDir);
      verifyStageProjectileContactPersistsAcrossRestart(tempDir);
      System.out.println("PROBE_4_RECONNECT_LAUNDERING_BLOCKED=true");
      System.out.println("INV_5_HIGH_RISK_SURVIVES_LRU_FLOOD=true");
      System.out.println("INV_4_STATES_BOUNDED=true");
      System.out.println("LONG_WINDOW_PERSIST_AND_RESET_OK=true");
      System.out.println("COMBAT_VIOLATION_PERSIST_ACROSS_RESTART_OK=true");
      System.out.println("L136RiskPersistenceAndBoundsTest: ALL PASSED");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyProbe4ReconnectLaunderingBlocked(Path dir) throws Exception {
    Path dbPath = dir.resolve("probe4-reconnect.db");
    FairPlayEnforcementEngine.Policy policy = FairPlayEnforcementEngine.Policy.standard();
    Signal speedViolation = new Signal(Signal.Kind.SPEED, 15, 1800.0, 600.0, false);
    long baseMs = System.currentTimeMillis();

    try (Database db1 = new Database(dbPath.toString())) {
      FairPlayEnforcementEngine cleanEngine =
          FairPlayRiskRegistry.engineFor(db1, "clean_normal_player", 100L, policy);
      FairPlayEnforcementEngine.Decision okDecision =
          cleanEngine.assessMonotonic(100L, baseMs, Signal.OK);
      check(okDecision.accept(), "正常玩家 Signal.OK 应放行");
      try (Connection conn = db1.open()) {
        long tableCount =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_fairplay_risk_state'");
        check(tableCount == 0, "正常玩家 Signal.OK 评估不得触发建表或写库");
      }

      FairPlayEnforcementEngine cheater =
          FairPlayRiskRegistry.engineFor(db1, "Cheater_Probe4", 1001L, policy);
      FairPlayEnforcementEngine.Decision fifth = null;
      for (int i = 0; i < 5; i++) {
        fifth = cheater.assessMonotonic(1001L, baseMs + i * 20_000L, speedViolation);
        FairPlayRiskRegistry.persist(db1, "Cheater_Probe4", 1001L, cheater);
      }
      check(
          fifth != null && fifth.grade() != FairPlayEnforcementEngine.Grade.QUARANTINE,
          "前 5 次 SPEED 违规尚不应触发 QUARANTINE");
    }

    try (Database db2 = new Database(dbPath.toString())) {
      FairPlayEnforcementEngine restored =
          FairPlayRiskRegistry.engineFor(db2, "cheater_probe4", 1001L, policy);
      FairPlayEnforcementEngine.Decision sixth =
          restored.assessMonotonic(1001L, baseMs + 5 * 20_000L, speedViolation);
      check(
          sixth.grade() == FairPlayEnforcementEngine.Grade.QUARANTINE,
          "PROBE_4: 重启/新库实例后第 6 次违规应立即触发 QUARANTINE，实际=" + sixth.grade());
      FairPlayRiskRegistry.persist(db2, "cheater_probe4", 1001L, restored);

      FairPlayRiskRegistry.reset(db2, "cheater_probe4", 1001L);
    }

    try (Database db3 = new Database(dbPath.toString())) {
      FairPlayEnforcementEngine afterReset =
          FairPlayRiskRegistry.engineFor(db3, "cheater_probe4", 1001L, policy);
      FairPlayEnforcementEngine.Decision firstAfterReset =
          afterReset.assessMonotonic(1001L, baseMs + 6 * 20_000L, speedViolation);
      check(
          firstAfterReset.grade() == FairPlayEnforcementEngine.Grade.PASS,
          "解封 reset 后跨重启应恢复为干净状态，实际=" + firstAfterReset.grade());
    }
  }

  private static void verifyInv5HighRiskSurvivesLruFlood(Path dir) throws Exception {
    Path dbPath = dir.resolve("inv5-flood.db");
    FairPlayEnforcementEngine.Policy policy = FairPlayEnforcementEngine.Policy.standard();
    Signal speedViolation = new Signal(Signal.Kind.SPEED, 15, 1800.0, 600.0, false);
    long baseMs = System.currentTimeMillis();

    try (Database db = new Database(dbPath.toString())) {
      FairPlayEnforcementEngine highRisk =
          FairPlayRiskRegistry.engineFor(db, "high_risk_main", 2001L, policy);
      for (int i = 0; i < 5; i++) {
        highRisk.assessMonotonic(2001L, baseMs + i * 15_000L, speedViolation);
      }
      FairPlayRiskRegistry.persist(db, "high_risk_main", 2001L, highRisk);

      for (int i = 0; i < 10_005; i++) {
        FairPlayEnforcementEngine clean =
            FairPlayRiskRegistry.engineFor(db, "clean_flood_" + i, 10_000L + i, policy);
        clean.assessMonotonic(10_000L + i, baseMs + 100_000L, Signal.OK);
      }

      int registrySize = FairPlayRiskRegistry.size(db);
      check(
          registrySize <= 10_000,
          "INV_5: 10,005 干净账号洪泛后注册表容量应有界(<=10000)，实际=" + registrySize);

      FairPlayEnforcementEngine survived =
          FairPlayRiskRegistry.engineFor(db, "high_risk_main", 2001L, policy);
      check(survived == highRisk, "INV_5: 高危账号应在内存 LRU 洪泛中受到保护而不被驱逐");
      FairPlayEnforcementEngine.Decision sixth =
          survived.assessMonotonic(2001L, baseMs + 120_000L, speedViolation);
      check(
          sixth.grade() == FairPlayEnforcementEngine.Grade.QUARANTINE,
          "INV_5: 洪泛后高危账号第 6 次违规应立即触发 QUARANTINE，实际=" + sixth.grade());
    }
  }

  private static void verifyInv4StatesBounded() {
    List<Session> leakedSessions = new ArrayList<>(12_000);
    try {
      for (int i = 0; i < 12_000; i++) {
        Session session = new Session("l136-inv4-session-" + i, null, Stage.GAME);
        session.account("inv4_user_" + i);
        session.characterId(30_000 + i);
        leakedSessions.add(session);
        FairPlayReportBridge.checkPosition(null, session, new float[] {0f, 0f, 0f}, 1000L);
      }
      int activeStates = FairPlayReportBridge.activeStateCount();
      check(
          activeStates <= FairPlayReportBridge.MAX_STATES,
          "INV_4: 12,000 个未清理会话后 STATES 应有界(<=10000)，实际=" + activeStates);
    } finally {
      for (Session session : leakedSessions) {
        FairPlayReportBridge.clear(session);
      }
    }
  }

  private static void verifyTelemetryReviewPrioritizesHighRiskStreams() {
    int benignCount = SequentialMonitor.MAX_PLAYERS + 50;
    int anomalousCount = 10;
    List<Session> sessions = new ArrayList<>(benignCount + anomalousCount);
    try {
      long baseNanos = 1_000_000_000L;
      for (int i = 0; i < benignCount; i++) {
        Session benign = new Session("l136-tele-benign-" + i, null, Stage.GAME);
        sessions.add(benign);
        MotionFilter.Frame frame =
            new MotionFilter.Frame(1L, baseNanos, baseNanos, 20.0, Vec.ZERO, Vec.ZERO);
        ObservationStream.Window normalWindow = new ObservationStream.Window(1.0, 1000.0, 200.0);
        FairPlayReportBridge.recordTelemetrySample(benign, frame, normalWindow);
      }

      for (int i = 0; i < anomalousCount; i++) {
        Session cheater = new Session("l136-tele-cheat-" + i, null, Stage.GAME);
        sessions.add(cheater);
        for (int step = 1; step <= 12; step++) {
          long eventNanos = baseNanos + step * 16_666_667L;
          MotionFilter.Frame frame =
              new MotionFilter.Frame(
                  step,
                  eventNanos,
                  eventNanos,
                  20.0,
                  new Vec(step * 5000.0, 0.0, 0.0),
                  Vec.ZERO);
          ObservationStream.Window extremeWindow =
              new ObservationStream.Window(0.0001, 999_999.0, 999_999.0);
          FairPlayReportBridge.recordTelemetrySample(cheater, frame, extremeWindow);
        }
      }

      ReviewFamily.Report report = FairPlayReportBridge.reviewActiveTelemetry();
      check(
          report.streams() == SequentialMonitor.MAX_PLAYERS,
          "超过 2000 活跃流时应截取至 MAX_PLAYERS(2000)，实际=" + report.streams());
      check(
          report.reviewStreams() >= anomalousCount,
          "高危异常遥测流应按异常得分优先入选，期望>="
              + anomalousCount
              + "，实际="
              + report.reviewStreams());
    } finally {
      for (Session session : sessions) {
        FairPlayReportBridge.clear(session);
      }
    }
  }

  private static void verifyLongWindowPersistenceResetAndLegacyCompat(Path dir) throws Exception {
    Path dbPath = dir.resolve("long-window-persist.db");
    FairPlayEnforcementEngine.Policy policy = FairPlayEnforcementEngine.Policy.standard();
    Signal soft34 = new Signal(Signal.Kind.SPEED, 34, 1200.0, 600.0, false);
    long baseMs = System.currentTimeMillis() - 50L * 60L * 1000L;

    try (Database db1 = new Database(dbPath.toString())) {
      FairPlayEnforcementEngine engine =
          FairPlayRiskRegistry.engineFor(db1, "long_window_user", 5001L, policy);
      // 3 batches spaced >15m apart: 5 + 5 + 4 = 14 violations (longWeightSum = 476 < 480)
      long[] offsetsMinutes = {0, 1, 2, 3, 4, 20, 21, 22, 23, 24, 40, 41, 42, 43};
      FairPlayEnforcementEngine.Decision last = null;
      for (long min : offsetsMinutes) {
        last = engine.assessMonotonic(5001L, baseMs + min * 60_000L, soft34);
      }
      check(
          last != null && last.grade() != FairPlayEnforcementEngine.Grade.QUARANTINE,
          "累计 14 次 weight=34 (476<480) 尚不应触发长窗 QUARANTINE，实际="
              + (last == null ? "null" : last.grade()));
      FairPlayRiskRegistry.persist(db1, "long_window_user", 5001L, engine);
    }

    try (Database db2 = new Database(dbPath.toString())) {
      FairPlayEnforcementEngine restored =
          FairPlayRiskRegistry.engineFor(db2, "long_window_user", 5001L, policy);
      // 15th violation at +44m: short window has 5 (<6), long window sum = 510 >= 480 -> QUARANTINE
      FairPlayEnforcementEngine.Decision fifteenth =
          restored.assessMonotonic(5001L, baseMs + 44L * 60_000L, soft34);
      check(
          fifteenth.grade() == FairPlayEnforcementEngine.Grade.QUARANTINE,
          "跨重启后第 15 次违规应由持久化长窗触发 QUARANTINE，实际=" + fifteenth.grade());

      // reset() must clear longViolationWindow so a single weight=34 grades OBSERVE, not QUARANTINE
      restored.reset();
      FairPlayEnforcementEngine.Decision afterReset =
          restored.assessMonotonic(5001L, baseMs + 45L * 60_000L, soft34);
      check(
          afterReset.grade() == FairPlayEnforcementEngine.Grade.OBSERVE,
          "reset() 后单次 weight=34 应保持 OBSERVE 而非被残留长窗抬升，实际="
              + afterReset.grade());
    }

    // Legacy table without long_window_csv must restore without throwing no such column
    Path legacyPath = dir.resolve("legacy-risk-schema.db");
    try (Database legacyDb = new Database(legacyPath.toString())) {
      try (Connection conn = legacyDb.open()) {
        AdminSupport.update(
            conn,
            "CREATE TABLE p9_fairplay_risk_state("
                + "account_key TEXT PRIMARY KEY,"
                + "score REAL NOT NULL,"
                + "last_at_ms INTEGER NOT NULL,"
                + "violation_window_csv TEXT NOT NULL,"
                + "updated_at INTEGER NOT NULL)");
        AdminSupport.update(
            conn,
            "INSERT INTO p9_fairplay_risk_state(account_key,score,last_at_ms,violation_window_csv,updated_at) "
                + "VALUES(?,?,?,?,?)",
            "legacy_user",
            45.0,
            baseMs + 40L * 60_000L,
            String.valueOf(baseMs + 40L * 60_000L),
            baseMs + 40L * 60_000L);
      }
      FairPlayEnforcementEngine legacyEngine =
          FairPlayRiskRegistry.engineFor(legacyDb, "legacy_user", 5002L, policy);
      FairPlayEnforcementEngine.Decision legacyDec =
          legacyEngine.assessMonotonic(5002L, baseMs + 40L * 60_000L + 1000L, soft34);
      check(
          legacyDec.score() >= 70.0,
          "旧表（无 long_window_csv 列）应正常恢复短窗与分数，实际 score=" + legacyDec.score());
      FairPlayRiskRegistry.persist(legacyDb, "legacy_user", 5002L, legacyEngine);
    }
  }

  private static void verifyStageProjectileContactPersistsAcrossRestart(Path dir) throws Exception {
    Path dbPath = dir.resolve("combat-violation-persist.db");
    FairPlayEnforcementEngine.Policy policy = FairPlayEnforcementEngine.Policy.standard();
    Session session = new Session("l136-combat-persist", null, Stage.GAME);
    session.account("combat_cheater");
    session.characterId(6001);

    try (Database db1 = new Database(dbPath.toString())) {
      StageCombatState room = new StageCombatState();
      var dbField = StageCombatState.class.getDeclaredField("combatDb");
      dbField.setAccessible(true);
      dbField.set(room, db1);

      boolean accepted =
          room.validateClientDamageClaim(
              session, 1, 2, 50_000.0, false, 1_000.0, (op, payload) -> {});
      check(!accepted, "异常高伤声明应被 StageProjectileContact 拦截");

      try (Connection conn = db1.open()) {
        long rows =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM p9_fairplay_risk_state WHERE account_key=?",
                "combat_cheater");
        check(rows == 1L, "StageProjectileContact 战斗违规后应立即落库 p9_fairplay_risk_state");
      }
    }

    try (Database db2 = new Database(dbPath.toString())) {
      FairPlayEnforcementEngine restored =
          FairPlayRiskRegistry.engineFor(db2, "combat_cheater", 6001L, policy);
      FairPlayEnforcementEngine.Decision next =
          restored.assessMonotonic(
              6001L,
              System.currentTimeMillis() + 1000L,
              new Signal(Signal.Kind.SPEED, 5, 650.0, 600.0, false));
      check(
          next.score() >= 80.0,
          "StageProjectileContact 战斗违规跨重启后应保留风险分与窗口，实际 score=" + next.score());
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) {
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
                } catch (Exception ignored) {
                  // 临时目录清理失败不影响测试结果
                }
              });
    } catch (Exception ignored) {
      // 忽略临时目录遍历异常
    }
  }
}
