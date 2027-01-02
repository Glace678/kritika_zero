// 【模块职责】20,000 角色浸泡与契约回归套件，验证单实例 Database 下 WeakHashMap 内层表基线滞留、L100_WeakDbCacheLeakGuard 有界/TTL 淘汰、断线精准清理及 SQLite 峰值持久化保留。
// 【上游入口与下游输出】独立 main 入口驱动 FairPlayReportBridge、P12CombatStageService 与 L100_WeakDbCacheLeakGuard，使用临时 SQLite 数据库隔离执行。
// 【线程模型与不变量】单进程强引用 Database 复现生产持有模型；每阶段执行 3 次 System.gc() 验证滞留与收敛；退出前清理全部临时数据库文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 javac --release 21 编译并执行本类 main，确认 20,000 角色断线后残余为 0 且 SQLite 历史峰值完整保留。

package org.jfzr.loadlab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.redteam.guards.L100_WeakDbCacheLeakGuard;
import org.jfzr.redteam.guards.L100_WeakDbCacheLeakGuard.PurgeReport;
import org.jfzr.redteam.guards.L100_WeakDbCacheLeakGuard.ResidualSnapshot;
import org.jfzr.session.Session;

/**
 * L100 浸泡与契约验证：复现 20,000 角色 WeakHashMap 内层滞留并验证胶囊有界淘汰、
 * 断线全量清理（残余 = 0）、SQLite 持久化峰值保留与多库隔离。
 */
public final class L100_WeakDbCacheLeakSoakTest {
  private static final int SOAK_CHARACTERS = 20_000;
  private static final int SAMPLE_CHAR_ID = 42;
  private static final long SAMPLE_PEAK_DPS = 12_345L;
  private static final int OTHER_CHAR_ID = 99;
  private static final long OTHER_PEAK_DPS = 67_890L;

  private L100_WeakDbCacheLeakSoakTest() {}

  public static void main(String[] args) throws Exception {
    long startMs = System.currentTimeMillis();
    verifyBaselineRetentionAndBoundedEviction();
    verifyDisconnectCleanupAndSqlitePersistence();
    verifyBoundaryInputsAndMultiDbIsolation();
    long elapsedMs = System.currentTimeMillis() - startMs;
    System.out.printf(
        "PASS L100_WeakDbCacheLeakSoakTest chars=%d elapsed_ms=%d%n",
        SOAK_CHARACTERS, elapsedMs);
  }

  private static void verifyBaselineRetentionAndBoundedEviction() throws Exception {
    Path dir = Files.createTempDirectory("l100-weak-db-soak-cap-");
    try {
      Database db = new Database(dir.resolve("cap.db").toString());
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedPersistedVillageDpsBatch(db, dao, 1, SOAK_CHARACTERS, 5_000L);

      for (int charId = 1; charId <= SOAK_CHARACTERS; charId++) {
        FairPlayReportBridge.auditCurrencyDelta(
            db, charId, EconomyAndProtocolValidator.Source.MARKET, 10_000L, 100L, 10_100L);
        P12CombatStageService.peakVillageDps(dao, charId);
      }

      forceGcRounds(3);
      ResidualSnapshot baseline = L100_WeakDbCacheLeakGuard.snapshotResidual(db);
      require(
          baseline.economyEntries() == SOAK_CHARACTERS,
          "baseline economy entries expected 20000, got " + baseline.economyEntries());
      require(
          baseline.villageDpsEntries() == SOAK_CHARACTERS,
          "baseline village DPS entries expected 20000, got " + baseline.villageDpsEntries());

      int evictedEconCap =
          L100_WeakDbCacheLeakGuard.evictStaleEconomyStates(
              db,
              System.currentTimeMillis(),
              L100_WeakDbCacheLeakGuard.DEFAULT_ECONOMY_IDLE_TTL_MS,
              L100_WeakDbCacheLeakGuard.DEFAULT_MAX_ECONOMY_ENTRIES);
      int evictedDpsCap =
          L100_WeakDbCacheLeakGuard.evictVillageDpsCacheIfOverCap(
              db, L100_WeakDbCacheLeakGuard.DEFAULT_MAX_VILLAGE_DPS_ENTRIES);

      forceGcRounds(3);
      ResidualSnapshot afterCap = L100_WeakDbCacheLeakGuard.snapshotResidual(db);
      require(
          evictedEconCap == SOAK_CHARACTERS - L100_WeakDbCacheLeakGuard.DEFAULT_MAX_ECONOMY_ENTRIES,
          "unexpected economy cap eviction count=" + evictedEconCap);
      require(
          afterCap.economyEntries() <= L100_WeakDbCacheLeakGuard.DEFAULT_MAX_ECONOMY_ENTRIES,
          "economy entries exceeded cap: " + afterCap.economyEntries());
      require(
          evictedDpsCap == SOAK_CHARACTERS - L100_WeakDbCacheLeakGuard.DEFAULT_MAX_VILLAGE_DPS_ENTRIES,
          "unexpected village DPS cap eviction count=" + evictedDpsCap);
      require(
          afterCap.villageDpsEntries() <= L100_WeakDbCacheLeakGuard.DEFAULT_MAX_VILLAGE_DPS_ENTRIES,
          "village DPS entries exceeded cap: " + afterCap.villageDpsEntries());

      verifyEconomyTtlRetainsActiveCohort(db);
      System.out.printf(
          "  [1/3] baseline=(%d,%d) afterCap=(%d,%d) evicted=(%d,%d)%n",
          baseline.economyEntries(),
          baseline.villageDpsEntries(),
          afterCap.economyEntries(),
          afterCap.villageDpsEntries(),
          evictedEconCap,
          evictedDpsCap);
    } finally {
      deleteDirectory(dir);
    }
  }

  private static void verifyEconomyTtlRetainsActiveCohort(Database db) throws InterruptedException {
    Thread.sleep(35L);
    int hotStart = SOAK_CHARACTERS + 1;
    int hotCount = 25;
    for (int i = 0; i < hotCount; i++) {
      FairPlayReportBridge.auditCurrencyDelta(
          db, hotStart + i, EconomyAndProtocolValidator.Source.LOOT, 500L, 10L, 510L);
    }
    long nowAfterHot = System.currentTimeMillis();
    int evictedByTtl =
        L100_WeakDbCacheLeakGuard.evictStaleEconomyStates(
            db, nowAfterHot, 15L, L100_WeakDbCacheLeakGuard.DEFAULT_MAX_ECONOMY_ENTRIES);
    ResidualSnapshot afterTtl = L100_WeakDbCacheLeakGuard.snapshotResidual(db);
    require(evictedByTtl >= L100_WeakDbCacheLeakGuard.DEFAULT_MAX_ECONOMY_ENTRIES,
        "TTL sweep must evict stale cohort, evicted=" + evictedByTtl);
    require(afterTtl.economyEntries() == hotCount,
        "active cohort must be retained after TTL sweep, remaining=" + afterTtl.economyEntries());
  }

  private static void verifyDisconnectCleanupAndSqlitePersistence() throws Exception {
    Path dir = Files.createTempDirectory("l100-weak-db-soak-disconnect-");
    try {
      Database db = new Database(dir.resolve("disconnect.db").toString());
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedPersistedVillageDpsBatch(db, dao, 1, SOAK_CHARACTERS, 8_000L);
      dao.upsertProgressionState(
          SAMPLE_CHAR_ID,
          StageLobbyStateStore.KEY_VILLAGE_DPS_PEAK,
          Long.toString(SAMPLE_PEAK_DPS),
          (int) SAMPLE_PEAK_DPS);
      dao.upsertProgressionState(
          OTHER_CHAR_ID,
          StageLobbyStateStore.KEY_VILLAGE_DPS_PEAK,
          Long.toString(OTHER_PEAK_DPS),
          (int) OTHER_PEAK_DPS);

      for (int charId = 1; charId <= SOAK_CHARACTERS; charId++) {
        FairPlayReportBridge.auditCurrencyDelta(
            db, charId, EconomyAndProtocolValidator.Source.SHOP, 3_000L, -50L, 2_950L);
        long peak = P12CombatStageService.peakVillageDps(dao, charId);
        require(peak > 0L, "expected persisted peak > 0 for charId=" + charId);
        PurgeReport report = purgeViaEitherOverload(db, charId);
        require(report.economyRemoved() && report.villageDpsRemoved(),
            "disconnect purge must remove both entries for charId=" + charId);
      }

      forceGcRounds(3);
      ResidualSnapshot afterPurge = L100_WeakDbCacheLeakGuard.snapshotResidual(db);
      require(afterPurge.total() == 0,
          "residual after 20k disconnect purges must be 0, got " + afterPurge);

      PurgeReport repeat = L100_WeakDbCacheLeakGuard.purgeCharacterOnDisconnect(db, SAMPLE_CHAR_ID);
      require(repeat.removedCount() == 0, "repeat purge must be idempotent");
      require(L100_WeakDbCacheLeakGuard.snapshotResidual(db).total() == 0,
          "residual must stay 0 after repeat purge");

      long reloadedSample = P12CombatStageService.peakVillageDps(dao, SAMPLE_CHAR_ID);
      require(reloadedSample == SAMPLE_PEAK_DPS,
          "reloaded SQLite peak mismatch: expected=" + SAMPLE_PEAK_DPS + " got=" + reloadedSample);
      require(L100_WeakDbCacheLeakGuard.snapshotResidual(db).villageDpsEntries() == 1,
          "reloading one character must only repopulate one cache entry");
      long reloadedOther = P12CombatStageService.peakVillageDps(dao, OTHER_CHAR_ID);
      require(reloadedOther == OTHER_PEAK_DPS,
          "other character SQLite peak must remain isolated: got=" + reloadedOther);
      System.out.printf(
          "  [2/3] after20kPurge=(%d,%d) reloadedSample=%d reloadedOther=%d%n",
          afterPurge.economyEntries(),
          afterPurge.villageDpsEntries(),
          reloadedSample,
          reloadedOther);
    } finally {
      deleteDirectory(dir);
    }
  }

  private static PurgeReport purgeViaEitherOverload(Database db, int charId) {
    if (charId % 200 == 0) {
      Session session = new Session("soak-sess-" + charId, null, null);
      session.characterId(charId);
      return L100_WeakDbCacheLeakGuard.purgeCharacterOnDisconnect(db, session);
    }
    return L100_WeakDbCacheLeakGuard.purgeCharacterOnDisconnect(db, charId);
  }

  private static void verifyBoundaryInputsAndMultiDbIsolation() throws Exception {
    require(L100_WeakDbCacheLeakGuard.snapshotResidual(null).total() == 0, "null db snapshot");
    require(L100_WeakDbCacheLeakGuard.purgeCharacterOnDisconnect(null, 100L).removedCount() == 0,
        "null db purge");
    require(L100_WeakDbCacheLeakGuard.evictStaleEconomyStates(null, 1L, -10L, -5) == 0,
        "null db negative args");
    require(L100_WeakDbCacheLeakGuard.evictVillageDpsCacheIfOverCap(null, -1) == 0,
        "null db negative maxEntries");

    Path dir = Files.createTempDirectory("l100-weak-db-soak-iso-");
    try {
      Database dbA = new Database(dir.resolve("dbA.db").toString());
      Database dbB = new Database(dir.resolve("dbB.db").toString());
      P12WaveStateDao daoA = new P12WaveStateDao(dbA);
      P12WaveStateDao daoB = new P12WaveStateDao(dbB);

      Session emptySession = new Session("soak-empty", null, null);
      require(L100_WeakDbCacheLeakGuard.purgeCharacterOnDisconnect(dbA, 0L).removedCount() == 0,
          "charId=0 must be no-op");
      require(L100_WeakDbCacheLeakGuard.purgeCharacterOnDisconnect(dbA, -9L).removedCount() == 0,
          "charId<0 must be no-op");
      require(L100_WeakDbCacheLeakGuard.purgeCharacterOnDisconnect(dbA, emptySession).removedCount() == 0,
          "unbound session must be no-op");
      require(L100_WeakDbCacheLeakGuard.purgeCharacterOnDisconnect(dbA, (Session) null).removedCount() == 0,
          "null session must be no-op");

      for (int id = 1; id <= 50; id++) {
        FairPlayReportBridge.auditCurrencyDelta(
            dbA, id, EconomyAndProtocolValidator.Source.QUEST, 100L, 10L, 110L);
        FairPlayReportBridge.auditCurrencyDelta(
            dbB, id, EconomyAndProtocolValidator.Source.QUEST, 200L, 20L, 220L);
        daoA.upsertProgressionState(id, StageLobbyStateStore.KEY_VILLAGE_DPS_PEAK, "1111", 1111);
        daoB.upsertProgressionState(id, StageLobbyStateStore.KEY_VILLAGE_DPS_PEAK, "2222", 2222);
        P12CombatStageService.peakVillageDps(daoA, id);
        P12CombatStageService.peakVillageDps(daoB, id);
      }

      L100_WeakDbCacheLeakGuard.evictStaleEconomyStates(dbA, System.currentTimeMillis() + 1_000L, -100L, -5);
      L100_WeakDbCacheLeakGuard.evictVillageDpsCacheIfOverCap(dbA, 0);

      ResidualSnapshot snapA = L100_WeakDbCacheLeakGuard.snapshotResidual(dbA);
      ResidualSnapshot snapB = L100_WeakDbCacheLeakGuard.snapshotResidual(dbB);
      require(snapA.total() == 0, "dbA must be completely evicted, got " + snapA);
      require(snapB.economyEntries() == 50 && snapB.villageDpsEntries() == 50,
          "dbB must remain isolated from dbA eviction, got " + snapB);

      PurgeReport purgeB1 = L100_WeakDbCacheLeakGuard.purgeCharacterOnDisconnect(dbB, 1L);
      require(purgeB1.economyRemoved() && purgeB1.villageDpsRemoved(), "dbB char 1 purge");
      ResidualSnapshot snapBAfter = L100_WeakDbCacheLeakGuard.snapshotResidual(dbB);
      require(snapBAfter.economyEntries() == 49 && snapBAfter.villageDpsEntries() == 49,
          "dbB must have 49 remaining after single purge, got " + snapBAfter);
      System.out.printf(
          "  [3/3] isolation dbA=(%d,%d) dbB=(%d,%d)%n",
          snapA.economyEntries(),
          snapA.villageDpsEntries(),
          snapBAfter.economyEntries(),
          snapBAfter.villageDpsEntries());
    } finally {
      deleteDirectory(dir);
    }
  }

  private static void seedPersistedVillageDpsBatch(
      Database db, P12WaveStateDao dao, int startCharId, int endCharId, long basePeak)
      throws Exception {
    long firstPeak = basePeak + startCharId;
    dao.upsertProgressionState(
        startCharId,
        StageLobbyStateStore.KEY_VILLAGE_DPS_PEAK,
        Long.toString(firstPeak),
        (int) firstPeak);
    long nowMs = System.currentTimeMillis();
    String sql =
        "INSERT INTO p12_progression_state "
            + "(character_id, state_key, state_value, level_value, updated_at) "
            + "VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, state_key) DO UPDATE SET "
            + "state_value = excluded.state_value, level_value = excluded.level_value, "
            + "updated_at = excluded.updated_at";
    try (Connection conn = db.open()) {
      boolean prevAutoCommit = conn.getAutoCommit();
      conn.setAutoCommit(false);
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        for (int charId = startCharId; charId <= endCharId; charId++) {
          long peak = basePeak + charId;
          ps.setInt(1, charId);
          ps.setString(2, StageLobbyStateStore.KEY_VILLAGE_DPS_PEAK);
          ps.setString(3, Long.toString(peak));
          ps.setInt(4, (int) peak);
          ps.setLong(5, nowMs);
          ps.addBatch();
        }
        ps.executeBatch();
        conn.commit();
      } finally {
        conn.setAutoCommit(prevAutoCommit);
      }
    }
  }

  private static void forceGcRounds(int rounds) {
    for (int i = 0; i < rounds; i++) {
      System.gc();
      try {
        Thread.sleep(20L);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        break;
      }
    }
  }

  private static void deleteDirectory(Path dir) {
    if (dir == null) {
      return;
    }
    try (var stream = Files.list(dir)) {
      for (Path child : stream.toList()) {
        Files.deleteIfExists(child);
      }
      Files.deleteIfExists(dir);
    } catch (Exception failure) {
      System.err.println("[L100_WeakDbCacheLeakSoakTest] cleanup warning: " + failure.getMessage());
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L100_WeakDbCacheLeakSoakTest failed: " + message);
    }
  }
}
