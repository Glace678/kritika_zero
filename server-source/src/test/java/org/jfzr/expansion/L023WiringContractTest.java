/* 【模块职责】L023 接线契约与公开风控适配器回归测试，校验编译期/运行期公开 API 调用、降级行为及接线文档签名一致性。
 * 【上游入口与下游输出】独立 main() 入口；验证 L023FairPlayRiskSink、FairPlayRiskRegistry 公开落盘与 docs/expansion_wiring/L023_wiring.md。
 * 【线程模型与不变量】使用临时 SQLite 文件并在测试后清理，不触碰线上存档或共享业务类；全部断言通过后退出码为 0。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L023 公开方法签名或 L023_wiring.md 锚点后必须同步运行本测试。
 */

package org.jfzr.expansion;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.jfzr.balance.RunMetrics;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.SkillCast;
import org.jfzr.data.Database;
import org.jfzr.expansion.l023.L023AuthoritativeStyleTracker;
import org.jfzr.expansion.l023.L023FairPlayRiskSink;
import org.jfzr.expansion.l023.L023StyleAntiCheatGuard;
import org.jfzr.expansion.l023.L023StyleAntiCheatGuard.StyleRank;
import org.jfzr.expansion.l023.L023StyleHitGate.HitAttempt;
import org.jfzr.expansion.l023.L023StyleSettlementBridge;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.session.Session;

public final class L023WiringContractTest {
  private static int checks;

  public static void main(String[] args) throws Exception {
    verifyPublicRiskSinkPersistsToSqlite();
    verifyGracefulDegradationWhenDbNullOrReadOnlyOrClosed();
    verifyUnifiedSharedGuardAndSettlementVerdict();
    verifyWiringDocAnchorsAndNoBrokenReferences();
    verifyDeclaredEntryMethodSignaturesByReflection();
    System.out.println("L023_WIRING_CONTRACT_TEST_PASSED checks=" + checks);
  }

  private static void check(boolean ok, String message) {
    checks++;
    if (!ok) {
      throw new AssertionError("L023WiringContractTest failed: " + message);
    }
  }

  private static void verifyPublicRiskSinkPersistsToSqlite() throws Exception {
    Path tempDir = Files.createTempDirectory("l023-risk-sink-");
    Path dbPath = tempDir.resolve("fairplay.sqlite");
    List<FairPlayEnforcementEngine.Decision> decisions = new ArrayList<>();
    try (Database db = new Database(dbPath.toString())) {
      L023FairPlayRiskSink sink =
          L023FairPlayRiskSink.forDatabase(
              db,
              FairPlayEnforcementEngine.Policy.standard(),
              charId -> "l023_account_" + charId,
              decisions::add);
      L023StyleAntiCheatGuard guard = new L023StyleAntiCheatGuard(sink);

      long charId = 7001L;
      String runId = "run-l023-persist";
      guard.recordAuthoritativeHit(
          charId, runId, new HitAttempt(10, 20, 500.0, false, false, 100.0, 1, 0L, 1000L, 1L, 0, true), 1000L);
      // Fake combo / SSS divergence
      guard.reconcileClientReport(charId, runId, 999, StyleRank.SSS, 1200L, 1200L);
      // Clock rollback anomaly
      guard.reconcileClientReport(charId, runId, 1, StyleRank.D, 900L, 1300L);

      check(sink.acceptedCount() == 2L, "expected 2 accepted risk records, got " + sink.acceptedCount());
      check(sink.persistedCount() == 2L, "expected 2 persisted risk records, got " + sink.persistedCount());
      check(sink.degradedCount() == 0L, "expected 0 degraded records, got " + sink.degradedCount());
      check(decisions.size() == 2 && decisions.get(1).score() > 0.0, "expected engine risk score > 0");
      check(FairPlayRiskRegistry.size(db) >= 1, "FairPlayRiskRegistry should hold persisted account entry");

      String expectedKey = FairPlayRiskRegistry.identityKey("l023_account_" + charId, charId);
      check(hasPersistedRiskRow(db, expectedKey), "p9_fairplay_risk_state must contain persisted row");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyGracefulDegradationWhenDbNullOrReadOnlyOrClosed() throws Exception {
    // 1. db == null
    L023FairPlayRiskSink nullSink = L023FairPlayRiskSink.forDatabase(null);
    L023StyleAntiCheatGuard nullGuard = new L023StyleAntiCheatGuard(nullSink);
    nullGuard.reconcileClientReport(8001L, "run-null-db", 999, StyleRank.SSS, 2000L, 2000L);
    check(nullSink.acceptedCount() == 1L, "null db should still count accepted risk record");
    check(nullSink.persistedCount() == 0L, "null db must not report persisted");
    check(nullSink.degradedCount() == 1L, "null db must degrade gracefully");
    check(nullSink.degradedRecords().size() == 1, "null db must retain degraded record in memory");

    // 2. read-only snapshot db (table absent)
    Path tempDir = Files.createTempDirectory("l023-ro-sink-");
    Path dbPath = tempDir.resolve("readonly.sqlite");
    try {
      try (Database initDb = new Database(dbPath.toString())) {
        check(initDb.file() != null, "temp sqlite file created");
      }
      try (Database roDb = Database.readOnlySnapshot(dbPath, SoloBalance.VANILLA)) {
        L023FairPlayRiskSink roSink = L023FairPlayRiskSink.forDatabase(roDb);
        L023StyleAntiCheatGuard roGuard = new L023StyleAntiCheatGuard(roSink);
        roGuard.reconcileClientReport(8002L, "run-ro-db", 999, StyleRank.SSS, 3000L, 3000L);
        check(roSink.persistedCount() == 0L, "read-only db must not report persisted");
        check(roSink.degradedCount() == 1L, "read-only db must degrade gracefully");
      }

      // 3. closed db (throws RuntimeException on access)
      Database closedDb = new Database(dbPath.toString());
      closedDb.close();
      L023FairPlayRiskSink closedSink = L023FairPlayRiskSink.forDatabase(closedDb);
      L023StyleAntiCheatGuard closedGuard = new L023StyleAntiCheatGuard(closedSink);
      closedGuard.reconcileClientReport(8003L, "run-closed-db", 999, StyleRank.SSS, 4000L, 4000L);
      check(closedSink.acceptedCount() == 1L, "closed db should not throw uncaught exception");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyUnifiedSharedGuardAndSettlementVerdict() throws Exception {
    Path tempDir = Files.createTempDirectory("l023-shared-");
    Path dbPath = tempDir.resolve("shared.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      L023StyleAntiCheatGuard guard = L023FairPlayRiskSink.sharedGuard(db);
      check(guard == L023FairPlayRiskSink.sharedGuard(), "sharedGuard must return single unified facade");
      check(L023FairPlayRiskSink.shared().database() == db, "shared sink must bind active database");
      guard.onStageLeaveOrTransfer(9001L, "run-shared");
    } finally {
      L023FairPlayRiskSink.shared().bindDatabase(null);
      deleteRecursively(tempDir);
    }

    var metrics = new RunMetrics.Snapshot(12L, 0L, 0L, 120L, "S", "S");
    var verdict =
        L023StyleSettlementBridge.shared().arbitrate(9002L, "run-verdict-only", false, metrics, System.nanoTime());
    check(verdict.validRun(), "settlement verdict should be valid");
    check(verdict.wireGrade() != null && !verdict.wireGrade().isBlank(), "wireGrade must be non-blank");
    L023StyleSettlementBridge.shared().clearCharacterVerdicts(9002L);
  }

  private static void verifyWiringDocAnchorsAndNoBrokenReferences() throws Exception {
    Path docPath = resolveWiringDoc();
    String content = Files.readString(docPath, StandardCharsets.UTF_8);

    check(!content.contains("recordReadOnlyRiskSignal("), "wiring doc must not call private recordReadOnlyRiskSignal");
    check(!content.contains("authoritativeStyleRank"), "wiring doc must not reference non-existent authoritativeStyleRank");
    check(!content.contains("Merged from PR"), "wiring doc must not contain raw PR merge markers");
    check(!content.contains("back, false, now"), "wiring doc must pass real exHit instead of hardcoded false");

    String[] requiredTokens = {
      "StageProjectileContact.java:L694,L717,L727",
      "exHit, now",
      "StageSettlementSync.java:L55-L58",
      "P12CombatReports.java:L387,L436,L447,L828",
      "StageRoom.java:L177",
      "FairPlayRiskRegistry.java:L78",
      "FairPlayRiskRegistry.java:L263",
      "FairPlayReportBridge.java:L712",
      "L023FairPlayRiskSink.sharedGuard(db)",
      "L023FairPlayRiskSink.forDatabase",
      "L023AuthoritativeStyleTracker.shared().recordSessionHit",
      "L023AuthoritativeStyleTracker.shared().recordSessionDamaged",
      "L023StyleSettlementBridge.shared().arbitrate"
    };
    for (String token : requiredTokens) {
      check(content.contains(token), "wiring doc missing required anchor/token: " + token);
    }
  }

  private static void verifyDeclaredEntryMethodSignaturesByReflection() throws Exception {
    assertPublicMethod(
        FairPlayRiskRegistry.class,
        "engineFor",
        Database.class,
        String.class,
        long.class,
        FairPlayEnforcementEngine.Policy.class);
    assertPublicMethod(
        FairPlayRiskRegistry.class,
        "persist",
        Database.class,
        String.class,
        long.class,
        FairPlayEnforcementEngine.class);
    assertPublicMethod(
        FairPlayReportBridge.class,
        "checkProtocolMessage",
        Database.class,
        Session.class,
        EconomyAndProtocolValidator.Scene.class,
        EconomyAndProtocolValidator.Scene.class,
        long.class,
        long.class);
    assertPublicMethod(L023FairPlayRiskSink.class, "forDatabase", Database.class);
    assertPublicMethod(L023FairPlayRiskSink.class, "forDatabase", Database.class, Function.class);
    assertPublicMethod(L023FairPlayRiskSink.class, "forSession", Database.class, Session.class);
    assertPublicMethod(L023FairPlayRiskSink.class, "sharedGuard");
    assertPublicMethod(L023FairPlayRiskSink.class, "sharedGuard", Database.class);
    assertPublicMethod(
        L023AuthoritativeStyleTracker.class,
        "recordSessionHit",
        Session.class,
        SkillCast.Contact.class,
        double.class,
        boolean.class,
        boolean.class,
        boolean.class,
        boolean.class,
        boolean.class,
        long.class);
    assertPublicMethod(
        L023AuthoritativeStyleTracker.class, "recordSessionDamaged", Session.class, double.class, long.class);
    assertPublicMethod(L023AuthoritativeStyleTracker.class, "resetRun", long.class, String.class);
    assertPublicMethod(L023AuthoritativeStyleTracker.class, "resetSession", Session.class);
    assertPublicMethod(
        L023StyleSettlementBridge.class,
        "arbitrate",
        Session.class,
        RunMetrics.Snapshot.class,
        long.class);
    assertPublicMethod(L023StyleSettlementBridge.class, "clearCharacterVerdicts", long.class);
    assertPublicMethod(
        L023StyleAntiCheatGuard.class,
        "reconcileClientReport",
        long.class,
        String.class,
        int.class,
        StyleRank.class,
        long.class,
        long.class);
    assertPublicMethod(L023StyleAntiCheatGuard.class, "onStageLeaveOrTransfer", long.class, String.class);
    assertPublicMethod(L023StyleAntiCheatGuard.class, "onStageLeaveOrTransfer", long.class);
  }

  private static void assertPublicMethod(Class<?> owner, String name, Class<?>... params)
      throws Exception {
    Method method = owner.getMethod(name, params);
    check(Modifier.isPublic(method.getModifiers()), owner.getSimpleName() + "." + name + " must be public");
  }

  private static boolean hasPersistedRiskRow(Database db, String accountKey) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT score FROM p9_fairplay_risk_state WHERE account_key = ?")) {
      ps.setString(1, accountKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getDouble(1) > 0.0;
      }
    }
  }

  private static Path resolveWiringDoc() {
    Path direct = Path.of("docs/expansion_wiring/L023_wiring.md");
    if (Files.isRegularFile(direct)) {
      return direct;
    }
    Path parent = Path.of("../docs/expansion_wiring/L023_wiring.md");
    if (Files.isRegularFile(parent)) {
      return parent;
    }
    throw new AssertionError("Cannot locate docs/expansion_wiring/L023_wiring.md");
  }

  private static void deleteRecursively(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      for (Path p : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
