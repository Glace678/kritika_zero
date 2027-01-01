// 【模块职责】验证非桥接违规同步直写、60 分钟长窗跨重启与 reset 清空、旧库自动迁移、重启后解封删快照闭环、并发封禁/解封锁事务与策略快照防护。
// 【上游入口与下游输出】独立 main 入口直接驱动 FairPlayRiskRegistry、FairPlayEnforcementEngine、FairPlayBanStore 与 FairPlayReportBridge，在 /tmp 下隔离建库。
// 【线程模型与不变量】包含多线程并发封禁/解封压力测试并在 finally 中彻底清理线程池与临时目录，不污染仓储目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持全部 6 组定向回归断言严格成立；修改风控持久化或解封路径后必须运行本测试。

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.admin.AdminSupport;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.Signal;

public final class L136RiskUnbanClosureTest {
  private static int assertions;

  private L136RiskUnbanClosureTest() {}

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l136-risk-unban-closure-");
    try {
      verifyNonBridgeDirectPersistAndSignalOkZeroWrite(tempDir);
      verifyLongWindowPersistAndReset(tempDir);
      verifyLegacySchemaAutoMigration(tempDir);
      verifyPostRestartUnbanDeletesSnapshotAndResetsRisk(tempDir);
      verifyConcurrentBanEnforceUnbanTransactions(tempDir);
      verifyPolicyFromSnapshotProtection();
      System.out.println("L136RiskUnbanClosureTest PASS assertions=" + assertions);
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyNonBridgeDirectPersistAndSignalOkZeroWrite(Path dir) throws Exception {
    Path dbPath = dir.resolve("non-bridge-direct-persist.db");
    FairPlayEnforcementEngine.Policy policy = FairPlayEnforcementEngine.Policy.standard();
    Signal speedViolation = new Signal(Signal.Kind.SPEED, 15, 1800.0, 600.0, false);
    long baseMs = 1_710_000_000_000L;

    try (Database db1 = new Database(dbPath.toString())) {
      FairPlayEnforcementEngine clean =
          FairPlayRiskRegistry.engineFor(db1, "normal_signal_ok_user", 101L, policy);
      FairPlayEnforcementEngine.Decision okDecision =
          clean.assessMonotonic(101L, baseMs, Signal.OK);
      check(okDecision.accept(), "Signal.OK 放行");
      try (Connection conn = db1.open()) {
        long tableCount =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_fairplay_risk_state'");
        check(tableCount == 0, "Signal.OK 热路径必须保持零建表与零写库");
      }

      FairPlayEnforcementEngine cheater =
          FairPlayRiskRegistry.engineFor(db1, "direct_persist_cheater", 102L, policy);
      FairPlayEnforcementEngine.Decision fifth = null;
      for (int i = 0; i < 5; i++) {
        fifth = cheater.assessMonotonic(102L, baseMs + i * 20_000L, speedViolation);
      }
      check(
          fifth != null && fifth.grade() != FairPlayEnforcementEngine.Grade.QUARANTINE,
          "前 5 次违规尚未触发 QUARANTINE");
    }

    try (Database db2 = new Database(dbPath.toString())) {
      FairPlayEnforcementEngine restored =
          FairPlayRiskRegistry.engineFor(db2, "direct_persist_cheater", 102L, policy);
      FairPlayEnforcementEngine.Decision sixth =
          restored.assessMonotonic(102L, baseMs + 5 * 20_000L, speedViolation);
      check(
          sixth.grade() == FairPlayEnforcementEngine.Grade.QUARANTINE,
          "非桥接入口重启后第 6 次违规应直接触发 QUARANTINE，实际=" + sixth.grade());
    }
  }

  private static void verifyLongWindowPersistAndReset(Path dir) throws Exception {
    Path dbPath = dir.resolve("long-window-persist-reset.db");
    FairPlayEnforcementEngine.Policy policy = FairPlayEnforcementEngine.Policy.standard();
    Signal slowDrip = new Signal(Signal.Kind.SPEED, 45, 1600.0, 600.0, false);
    Signal mildSignal = new Signal(Signal.Kind.SPEED, 35, 1300.0, 600.0, false);
    long baseMs = 1_710_100_000_000L;
    long stepMs = 4L * 60L * 1000L; // 4 分钟步进：15 分钟短窗内最多 4 次，不触发短窗 6 次阈值

    try (Database db1 = new Database(dbPath.toString())) {
      FairPlayEnforcementEngine engine =
          FairPlayRiskRegistry.engineFor(db1, "slow_drip_cheater", 201L, policy);
      FairPlayEnforcementEngine.Decision last = null;
      for (int i = 0; i < 10; i++) {
        last = engine.assessMonotonic(201L, baseMs + i * stepMs, slowDrip);
      }
      check(
          last != null && last.grade() == FairPlayEnforcementEngine.Grade.OBSERVE,
          "10 次 45 权慢滴（总计 450 < 480）应停留在 OBSERVE，实际=" + (last == null ? null : last.grade()));
    }

    try (Database db2 = new Database(dbPath.toString())) {
      FairPlayEnforcementEngine restored =
          FairPlayRiskRegistry.engineFor(db2, "slow_drip_cheater", 201L, policy);
      FairPlayEnforcementEngine.Decision eleventh =
          restored.assessMonotonic(201L, baseMs + 10 * stepMs, slowDrip);
      check(
          eleventh.grade() == FairPlayEnforcementEngine.Grade.QUARANTINE,
          "重启后第 11 次慢滴（长窗 495 >= 480）必须触发 QUARANTINE，实际="
              + eleventh.grade()
              + " score="
              + eleventh.score());

      restored.reset();
      FairPlayEnforcementEngine.Decision afterReset =
          restored.assessMonotonic(201L, baseMs + 11 * stepMs, mildSignal);
      check(
          afterReset.grade() == FairPlayEnforcementEngine.Grade.OBSERVE
              || afterReset.grade() == FairPlayEnforcementEngine.Grade.PASS,
          "engine.reset() 必须清空长窗，单次轻度信号不得残留 QUARANTINE，实际="
              + afterReset.grade()
              + " score="
              + afterReset.score());
    }
  }

  private static void verifyLegacySchemaAutoMigration(Path dir) throws Exception {
    Path dbPath = dir.resolve("legacy-schema-migration.db");
    FairPlayEnforcementEngine.Policy policy = FairPlayEnforcementEngine.Policy.standard();
    Signal speedViolation = new Signal(Signal.Kind.SPEED, 15, 1800.0, 600.0, false);
    long baseMs = 1_710_200_000_000L;

    try (Database legacyDb = new Database(dbPath.toString());
        Connection conn = legacyDb.open()) {
      AdminSupport.update(
          conn,
          "CREATE TABLE p9_fairplay_risk_state("
              + "account_key TEXT PRIMARY KEY,"
              + "score REAL NOT NULL,"
              + "last_at_ms INTEGER NOT NULL,"
              + "violation_window_csv TEXT NOT NULL,"
              + "updated_at INTEGER NOT NULL)");
      String csv =
          (baseMs)
              + ","
              + (baseMs + 10_000L)
              + ","
              + (baseMs + 20_000L)
              + ","
              + (baseMs + 30_000L)
              + ","
              + (baseMs + 40_000L);
      AdminSupport.update(
          conn,
          "INSERT INTO p9_fairplay_risk_state"
              + "(account_key,score,last_at_ms,violation_window_csv,updated_at) VALUES(?,?,?,?,?)",
          "legacy_account",
          42.0,
          baseMs + 40_000L,
          csv,
          baseMs + 40_000L);
    }

    try (Database upgradedDb = new Database(dbPath.toString())) {
      FairPlayEnforcementEngine restored =
          FairPlayRiskRegistry.engineFor(upgradedDb, "legacy_account", 301L, policy);
      FairPlayEnforcementEngine.Decision sixth =
          restored.assessMonotonic(301L, baseMs + 50_000L, speedViolation);
      check(
          sixth.grade() == FairPlayEnforcementEngine.Grade.QUARANTINE,
          "旧库恢复 5 次短窗记录后第 6 次违规应触发 QUARANTINE，实际=" + sixth.grade());

      try (Connection conn = upgradedDb.open()) {
        List<Map<String, Object>> cols =
            AdminSupport.rows(conn, "PRAGMA table_info(p9_fairplay_risk_state)");
        boolean hasLongCol = false;
        for (Map<String, Object> col : cols) {
          if ("long_violation_window_csv".equalsIgnoreCase(String.valueOf(col.get("name")))) {
            hasLongCol = true;
            break;
          }
        }
        check(hasLongCol, "旧库写入新违规后 PRAGMA table_info 必须包含 long_violation_window_csv 列");
      }
    }
  }

  private static void verifyPostRestartUnbanDeletesSnapshotAndResetsRisk(Path dir)
      throws Exception {
    Path dbPath = dir.resolve("post-restart-unban.db");
    FairPlayEnforcementEngine.Policy policy = FairPlayEnforcementEngine.Policy.standard();
    Signal softSig = new Signal(Signal.Kind.SPEED, 30, 12.0, 6.0, false);
    long baseMs = 1_710_300_000_000L;

    long banIdDb;
    long banIdConn;
    try (Database db1 = new Database(dbPath.toString())) {
      FairPlayEnforcementEngine.Decision sixthA = null;
      for (int i = 0; i < 6; i++) {
        FairPlayEnforcementEngine eng =
            FairPlayRiskRegistry.engineFor(db1, "restart_unban_db", 401L, policy);
        sixthA = eng.assessMonotonic(401L, baseMs + i * 30_000L, softSig);
      }
      check(
          sixthA != null && sixthA.grade() == FairPlayEnforcementEngine.Grade.QUARANTINE,
          "账号 A 应达到 QUARANTINE");
      banIdDb =
          FairPlayBanStore.enforceDecision(db1, null, sixthA, "restart_unban_db", "10.1.0.1", true);
      check(banIdDb > 0, "账号 A 应写入封禁记录");

      FairPlayEnforcementEngine.Decision sixthB = null;
      for (int i = 0; i < 6; i++) {
        FairPlayEnforcementEngine eng =
            FairPlayRiskRegistry.engineFor(db1, "restart_unban_conn", 402L, policy);
        sixthB = eng.assessMonotonic(402L, baseMs + i * 30_000L, softSig);
      }
      check(
          sixthB != null && sixthB.grade() == FairPlayEnforcementEngine.Grade.QUARANTINE,
          "账号 B 应达到 QUARANTINE");
      banIdConn =
          FairPlayBanStore.enforceDecision(
              db1, null, sixthB, "restart_unban_conn", "10.1.0.2", true);
      check(banIdConn > 0, "账号 B 应写入封禁记录");
    }

    // 模拟服端重启：新 Database 实例，内存 bucket == null
    try (Database db2 = new Database(dbPath.toString())) {
      check(
          FairPlayBanStore.unban(db2, banIdDb, "gm_restart_db"),
          "重启后 unban(db, banId, actor) 应成功");
      try (Connection conn = db2.open()) {
        check(
            FairPlayBanStore.unban(conn, banIdConn, "gm_restart_conn"),
            "重启后 unban(conn, banId, actor) 应成功");

        long remainA =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM p9_fairplay_risk_state WHERE account_key=?",
                "restart_unban_db");
        long remainB =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM p9_fairplay_risk_state WHERE account_key=?",
                "restart_unban_conn");
        check(remainA == 0, "unban(db) 后 p9_fairplay_risk_state 对应行必须被删除，实际=" + remainA);
        check(remainB == 0, "unban(conn) 后 p9_fairplay_risk_state 对应行必须被删除，实际=" + remainB);
      }

      FairPlayEnforcementEngine reloginA =
          FairPlayRiskRegistry.engineFor(db2, "restart_unban_db", 401L, policy);
      FairPlayEnforcementEngine.Decision afterA =
          reloginA.assessMonotonic(401L, baseMs + 600_000L, softSig);
      check(
          afterA.grade() == FairPlayEnforcementEngine.Grade.OBSERVE,
          "unban(db) 后重登单次轻度信号应为 OBSERVE，实际=" + afterA.grade());

      FairPlayEnforcementEngine reloginB =
          FairPlayRiskRegistry.engineFor(db2, "restart_unban_conn", 402L, policy);
      FairPlayEnforcementEngine.Decision afterB =
          reloginB.assessMonotonic(402L, baseMs + 600_000L, softSig);
      check(
          afterB.grade() == FairPlayEnforcementEngine.Grade.OBSERVE,
          "unban(conn) 后重登单次轻度信号应为 OBSERVE，实际=" + afterB.grade());
    }
  }

  private static void verifyConcurrentBanEnforceUnbanTransactions(Path dir) throws Exception {
    Path dbPath = dir.resolve("concurrent-ban-unban.db");
    Signal hardSig = new Signal(Signal.Kind.DAMAGE, 100, 99999.0, 1000.0, true);
    int threads = 8;
    int iterations = 12;

    try (Database db = new Database(dbPath.toString())) {
      CountDownLatch startGate = new CountDownLatch(1);
      ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      List<Future<?>> futures = new ArrayList<>();
      try {
        for (int t = 0; t < threads; t++) {
          int worker = t;
          futures.add(
              pool.submit(
                  () -> {
                    try {
                      startGate.await(5, TimeUnit.SECONDS);
                      for (int i = 0; i < iterations; i++) {
                        int mod = (worker + i) % 3;
                        if (mod == 0) {
                          try (Connection conn = db.open()) {
                            FairPlayBanStore.ban(
                                conn, "ACCOUNT", "race_closure_user", 1800, "gm_race", "gm");
                          }
                        } else if (mod == 1) {
                          FairPlayEnforcementEngine eng =
                              new FairPlayEnforcementEngine(
                                  FairPlayEnforcementEngine.Policy.standard());
                          FairPlayEnforcementEngine.Decision dec =
                              eng.assess(501L, 1_710_400_000_000L + worker * 100L + i, hardSig);
                          FairPlayBanStore.enforceDecision(
                              db, null, dec, "race_closure_user", "10.2.0.1", true);
                        } else {
                          Map<String, Object> active =
                              FairPlayBanStore.activeBan(db, "race_closure_user", 501L, "");
                          if (active != null && active.get("id") instanceof Number num) {
                            long id = num.longValue();
                            if (id > 0) {
                              if (i % 2 == 0) {
                                FairPlayBanStore.unban(db, id, "gm_unban");
                              } else {
                                try (Connection conn = db.open()) {
                                  FairPlayBanStore.unban(conn, id, "gm_unban_conn");
                                }
                              }
                            }
                          }
                        }
                      }
                    } catch (Throwable failure) {
                      errors.add(failure);
                    }
                  }));
        }
        startGate.countDown();
        for (Future<?> future : futures) {
          future.get(30, TimeUnit.SECONDS);
        }
      } finally {
        pool.shutdownNow();
      }

      check(errors.isEmpty(), "并发 ban/enforceDecision/unban 不得出现 SQLITE_BUSY 或异常: " + errors);
      try (Connection conn = db.open()) {
        long activeCount =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM p9_fairplay_bans "
                    + "WHERE active=1 AND target_type='ACCOUNT' AND LOWER(target_value)='race_closure_user'");
        check(activeCount <= 1, "同目标活跃封禁行不得超过 1 行，实际=" + activeCount);
        check(FairPlayEnforcementEngine.verifyJournal(conn), "并发压测后证据链应保持完整");
      }
    }
  }

  private static void verifyPolicyFromSnapshotProtection() {
    FairPlayEnforcementEngine.Policy standard = FairPlayEnforcementEngine.Policy.standard();

    check(
        standard.equals(FairPlayReportBridge.policyFromSnapshot(null)),
        "null 快照应回退 Policy.standard()");

    Map<String, Double> nonMonotonic = Map.of("observe", 90.0, "correct", 60.0, "quarantine", 85.0, "suspend", 100.0);
    check(
        standard.equals(FairPlayReportBridge.policyFromSnapshot(nonMonotonic)),
        "非单调阈值快照应回退 Policy.standard()");

    Map<String, Double> nanMap = Map.of("observe", Double.NaN, "correct", 60.0, "quarantine", 85.0, "suspend", 100.0);
    check(
        standard.equals(FairPlayReportBridge.policyFromSnapshot(nanMap)),
        "NaN 阈值快照应回退 Policy.standard()");

    Map<String, Double> outOfRange = Map.of("observe", 10.0, "correct", 40.0, "quarantine", 80.0, "suspend", 1500.0);
    check(
        standard.equals(FairPlayReportBridge.policyFromSnapshot(outOfRange)),
        "越界阈值快照应回退 Policy.standard()");

    Map<String, Double> withNullValue = new HashMap<>();
    withNullValue.put("observe", null);
    withNullValue.put("correct", 60.0);
    withNullValue.put("quarantine", 85.0);
    withNullValue.put("suspend", 100.0);
    FairPlayEnforcementEngine.Policy nullValuePolicy =
        FairPlayReportBridge.policyFromSnapshot(withNullValue);
    check(
        nullValuePolicy.watch() == 30.0 && nullValuePolicy.correct() == 60.0,
        "含 null 键值的合法快照应使用默认阈值且不抛异常");

    Map<String, Double> validCustom = Map.of("observe", 20.0, "correct", 50.0, "quarantine", 80.0, "suspend", 95.0);
    FairPlayEnforcementEngine.Policy custom = FairPlayReportBridge.policyFromSnapshot(validCustom);
    check(
        custom.watch() == 20.0
            && custom.correct() == 50.0
            && custom.quarantine() == 80.0
            && custom.suspend() == 95.0,
        "合法自定义阈值快照应生效");
  }

  private static void deleteRecursively(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream
          .sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // 忽略临时目录清理异常
                }
              });
    } catch (Exception ignored) {
      // 忽略临时目录遍历异常
    }
  }
}
