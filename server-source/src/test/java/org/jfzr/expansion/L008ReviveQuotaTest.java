// 【职责】验证 L008 团本复活配额账本并发守恒、分阶段配额、冷却与 BlockExpiration、无石回滚、自动团灭及非团本兼容。
// 【上下游】使用隔离 SQLite 库覆盖 L008RaidReviveStore、L008RaidReviveCoordinator、L008ReviveCodecExt 与 ReviveDao/P12CombatReports 联动。
// 【不变量】8 并发抢 1 配额仅 1 人成功且 7 人复活石零误扣；冷却窗口内 instant 无法绕过；无石必回滚配额；团灭后阻断后续复活。
// 【复核】通过 javac/java 独立执行本类全部 6 组用例并断言 EXIT=0。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l008.L008RaidReviveCoordinator;
import org.jfzr.expansion.l008.L008RaidReviveCoordinator.ReviveDecision;
import org.jfzr.expansion.l008.L008RaidReviveCoordinator.Status;
import org.jfzr.expansion.l008.L008RaidRevivePolicy;
import org.jfzr.expansion.l008.L008RaidReviveStore.QuotaSnapshot;
import org.jfzr.expansion.l008.L008ReviveCodecExt;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.protocol.ReviveCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L008ReviveQuotaTest {
  private static void expect(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void seedReviveTables(Database db, int memberCount, int initialStones)
      throws Exception {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute("PRAGMA journal_mode=WAL");
      stmt.execute("PRAGMA busy_timeout=5000");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, "
              + "revive_stone INTEGER NOT NULL DEFAULT 0, "
              + "revive_stone_daily INTEGER NOT NULL DEFAULT 0)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS solo_revive_history ("
              + "character_id INTEGER NOT NULL, "
              + "run_id TEXT NOT NULL, "
              + "death_ordinal INTEGER NOT NULL, "
              + "source TEXT NOT NULL, "
              + "PRIMARY KEY (character_id, run_id, death_ordinal))");
      for (int id = 1; id <= memberCount; id++) {
        try (PreparedStatement ps = conn.prepareStatement(
            "INSERT OR REPLACE INTO game_character(id, revive_stone, revive_stone_daily) "
                + "VALUES(?, ?, 0)")) {
          ps.setInt(1, id);
          ps.setInt(2, initialStones);
          ps.executeUpdate();
        }
      }
    }
  }

  private static int readReviveStones(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT revive_stone FROM game_character WHERE id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        expect(rs.next(), "character row missing for id=" + characterId);
        return rs.getInt(1);
      }
    }
  }

  /** 用例 1：8 线程并发抢占 raid_limit=1, phase_limit=1，恰好 1 人成功、7 人 QUOTA_EXHAUSTED 且复活石零误扣。 */
  private static void testConcurrentQuotaConservation(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("case1_concurrent.db");
    AtomicLong clock = new AtomicLong(1_700_000_000_000L);
    try (Database db = new Database(dbPath.toString())) {
      seedReviveTables(db, 8, 3);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L008RaidReviveCoordinator coord =
          new L008RaidReviveCoordinator(db, dao, L008RaidRevivePolicy.defaults(), clock::get);
      coord.initializeRaidPhase(101, 1, 1, 1);

      ExecutorService pool = Executors.newFixedThreadPool(8);
      CountDownLatch ready = new CountDownLatch(8);
      CountDownLatch start = new CountDownLatch(1);
      List<Future<ReviveDecision>> futures = new ArrayList<>();
      try {
        for (int i = 1; i <= 8; i++) {
          final int charId = i;
          futures.add(pool.submit(() -> {
            ready.countDown();
            start.await();
            return coord.tryClaimRevive(
                101, 1, charId, "Hero" + charId, "raid-run-101", 1L, false, null);
          }));
        }
        ready.await();
        start.countDown();

        int succeeded = 0;
        int exhausted = 0;
        int winnerId = -1;
        for (int i = 0; i < 8; i++) {
          ReviveDecision d = futures.get(i).get();
          if (d.status() == Status.SUCCESS) {
            succeeded++;
            winnerId = i + 1;
          } else if (d.status() == Status.QUOTA_EXHAUSTED) {
            exhausted++;
          } else {
            throw new AssertionError("Unexpected status in Case 1: " + d.status());
          }
        }
        expect(succeeded == 1, "Expected exactly 1 winner, got " + succeeded);
        expect(exhausted == 7, "Expected exactly 7 QUOTA_EXHAUSTED, got " + exhausted);

        QuotaSnapshot snap = coord.store().readQuotaSnapshot(101, 1);
        expect(snap != null && snap.raidUsed() == 1 && snap.phaseUsed() == 1,
            "SQLite raid_used/phase_used should both be 1, got " + snap);

        for (int id = 1; id <= 8; id++) {
          int stones = readReviveStones(db, id);
          int expected = (id == winnerId) ? 2 : 3;
          expect(stones == expected,
              "Character " + id + " stones mismatch: expected " + expected + ", got " + stones);
        }
      } finally {
        pool.shutdownNow();
      }
    }
  }

  /** 用例 2：分阶段配额独立约束（raid_limit=6, phase_limit=2），Phase 1 第 3 次拒绝，Phase 2/3 继续至 raid_used==6。 */
  private static void testPerPhaseQuotaConstraint(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("case2_phases.db");
    AtomicLong clock = new AtomicLong(1_700_000_100_000L);
    try (Database db = new Database(dbPath.toString())) {
      seedReviveTables(db, 8, 5);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L008RaidReviveCoordinator coord =
          new L008RaidReviveCoordinator(db, dao, L008RaidRevivePolicy.defaults(), clock::get);

      coord.initializeRaidPhase(202, 1, 6, 2);
      expect(coord.tryClaimRevive(202, 1, 1, "P1", "run-202", 1L, false, null).succeeded(),
          "Phase 1 revive #1 should succeed");
      expect(coord.tryClaimRevive(202, 1, 2, "P2", "run-202", 1L, false, null).succeeded(),
          "Phase 1 revive #2 should succeed");
      ReviveDecision thirdP1 = coord.tryClaimRevive(202, 1, 3, "P3", "run-202", 1L, false, null);
      expect(thirdP1.status() == Status.PHASE_QUOTA_EXHAUSTED,
          "Phase 1 revive #3 should be PHASE_QUOTA_EXHAUSTED, got " + thirdP1.status());

      coord.initializeRaidPhase(202, 2, 6, 2);
      expect(coord.tryClaimRevive(202, 2, 3, "P3", "run-202", 1L, false, null).succeeded(),
          "Phase 2 revive #1 should succeed");
      expect(coord.tryClaimRevive(202, 2, 4, "P4", "run-202", 1L, false, null).succeeded(),
          "Phase 2 revive #2 should succeed");
      expect(coord.tryClaimRevive(202, 2, 5, "P5", "run-202", 1L, false, null).status()
              == Status.PHASE_QUOTA_EXHAUSTED,
          "Phase 2 revive #3 should be PHASE_QUOTA_EXHAUSTED");

      coord.initializeRaidPhase(202, 3, 6, 2);
      expect(coord.tryClaimRevive(202, 3, 5, "P5", "run-202", 1L, false, null).succeeded(),
          "Phase 3 revive #1 should succeed");
      expect(coord.tryClaimRevive(202, 3, 6, "P6", "run-202", 1L, false, null).succeeded(),
          "Phase 3 revive #2 should succeed");

      QuotaSnapshot snap3 = coord.store().readQuotaSnapshot(202, 3);
      expect(snap3 != null && snap3.raidUsed() == 6,
          "Expected raid_used == 6 after 3 phases, got " + snap3);
      ReviveDecision seventh = coord.tryClaimRevive(202, 3, 7, "P7", "run-202", 1L, false, null);
      expect(seventh.status() == Status.QUOTA_EXHAUSTED,
          "7th revive across raid should be QUOTA_EXHAUSTED, got " + seventh.status());
    }
  }

  /** 用例 3：冷却窗口拦截（含 instant=true/false）、真实 BlockExpiration 解析与 rebirthAuthorized 置 true。 */
  private static void testCooldownBlockExpirationAndRebirthToken(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("case3_cooldown.db");
    AtomicLong clock = new AtomicLong(1_700_000_200_000L);
    L008RaidRevivePolicy policy =
        new L008RaidRevivePolicy(6, 2, 3_000L, 1_500L, 10_000L, true, 3_000L);
    try (Database db = new Database(dbPath.toString())) {
      seedReviveTables(db, 2, 5);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L008RaidReviveCoordinator coord =
          new L008RaidReviveCoordinator(db, dao, policy, clock::get);
      coord.initializeRaidPhase(303, 1, 6, 2);

      Session session = new Session("l008-session-303", null, Stage.GAME);
      session.characterId(1);
      P12CombatReports.clearState(session);

      coord.recordPlayerDeath(1);
      clock.addAndGet(500L);
      expect(coord.tryClaimRevive(303, 1, 1, "Hero1", "run-303", 1L, false, session).status()
              == Status.COOLDOWN_ACTIVE,
          "Normal revive within death delay must be COOLDOWN_ACTIVE");
      expect(coord.tryClaimRevive(303, 1, 1, "Hero1", "run-303", 1L, true, session).status()
              == Status.COOLDOWN_ACTIVE,
          "Instant revive within instantMinDelayMs must also be COOLDOWN_ACTIVE");

      clock.addAndGet(2_500L);
      long expectedExpiration = clock.get() + policy.reviveCooldownMs();
      ReviveDecision ok =
          coord.tryClaimRevive(303, 1, 1, "Hero1", "run-303", 1L, false, session);
      expect(ok.succeeded(), "Revive after death delay should succeed, got " + ok.status());
      expect(ok.blockExpirationMs() == expectedExpiration,
          "blockExpirationMs mismatch: expected " + expectedExpiration + ", got " + ok.blockExpirationMs());
      long decodedBlockExp = L008ReviveCodecExt.readBlockExpiration(ok.responsePayload());
      expect(decodedBlockExp == expectedExpiration && decodedBlockExp > 0L,
          "Decoded 0x4B14 BlockExpiration mismatch: " + decodedBlockExp);
      expect(P12CombatReports.stateOf(session).rebirthAuthorized,
          "P12CombatReports.stateOf(session).rebirthAuthorized must be true after revive");

      byte[] legacy = ReviveCodec.success("Hero1", "Hero1", 4);
      expect(ok.responsePayload().length == legacy.length,
          "0x4B14 extended payload length must match ReviveCodec.success");

      clock.addAndGet(5_000L);
      expect(coord.tryClaimRevive(303, 1, 1, "Hero1", "run-303", 2L, true, session).status()
              == Status.COOLDOWN_ACTIVE,
          "Revive within post-revive cooldown window must be COOLDOWN_ACTIVE even with instant=true");
      expect(coord.tryClaimRevive(303, 1, 1, "Hero1", "run-303", 2L, false, session).status()
              == Status.COOLDOWN_ACTIVE,
          "Revive within post-revive cooldown window must be COOLDOWN_ACTIVE with instant=false");
      P12CombatReports.clearState(session);
    }
  }

  /** 用例 4：个人免费次数与复活石均为 0 时拒绝复活并原子回滚团本配额（raid_used 保持 0）。 */
  private static void testPersonalShortageRollback(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("case4_rollback.db");
    AtomicLong clock = new AtomicLong(1_700_000_300_000L);
    try (Database db = new Database(dbPath.toString())) {
      seedReviveTables(db, 2, 0);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L008RaidReviveCoordinator coord =
          new L008RaidReviveCoordinator(db, dao, L008RaidRevivePolicy.defaults(), clock::get);
      coord.initializeRaidPhase(404, 1, 2, 2);

      ReviveDecision denied =
          coord.tryClaimRevive(404, 1, 1, "BrokeHero", "run-404", 1L, false, null);
      expect(denied.status() == Status.NO_PERSONAL_RESOURCE,
          "Expected NO_PERSONAL_RESOURCE, got " + denied.status());

      QuotaSnapshot snap = coord.store().readQuotaSnapshot(404, 1);
      expect(snap != null && snap.raidUsed() == 0 && snap.phaseUsed() == 0,
          "Quota must be rolled back to 0 on personal claim failure, got " + snap);
    }
  }

  /** 用例 5：配额用尽且最后一名存活成员阵亡触发自动团灭，后续复活一律返回 RAID_WIPED；同时验证 fatalPlayerDeaths。 */
  private static void testAutoWipeOnQuotaDepletionAndFatalDeaths(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("case5_wipe.db");
    AtomicLong clock = new AtomicLong(1_700_000_400_000L);
    try (Database db = new Database(dbPath.toString())) {
      seedReviveTables(db, 4, 5);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L008RaidReviveCoordinator coord =
          new L008RaidReviveCoordinator(db, dao, L008RaidRevivePolicy.defaults(), clock::get);
      AtomicInteger wipedRaidSerial = new AtomicInteger(0);
      coord.setWipeNotifier(wipedRaidSerial::set);

      coord.initializeRaidPhase(505, 1, 1, 1);
      expect(coord.tryClaimRevive(505, 1, 1, "Hero1", "run-505", 1L, false, null).succeeded(),
          "Initial revive should succeed and deplete raid quota");

      boolean wiped = coord.onPlayerDeath(505, 1, 2, 0, 2L, 0);
      expect(wiped, "Expected auto-wipe when quota depleted and alive members == 0");
      expect(wipedRaidSerial.get() == 505, "Wipe notifier should receive raidSerial 505");

      QuotaSnapshot snap = coord.store().readQuotaSnapshot(505, 1);
      expect(snap != null && snap.wipeTriggered(), "SQLite wipe_triggered must be 1");

      ReviveDecision blocked =
          coord.tryClaimRevive(505, 1, 2, "Hero2", "run-505", 1L, false, null);
      expect(blocked.status() == Status.RAID_WIPED,
          "Revive after wipe must return RAID_WIPED, got " + blocked.status());

      // 验证 StageGraph.fatalPlayerDeaths 触发团灭（即使仍有剩余团本配额）
      coord.initializeRaidPhase(506, 1, 6, 2);
      boolean fatalWipe = coord.onPlayerDeath(506, 1, 3, 2, 3L, 3);
      expect(fatalWipe, "Expected auto-wipe when totalStageDeaths >= fatalPlayerDeaths");
      expect(coord.tryClaimRevive(506, 1, 3, "Hero3", "run-506", 1L, false, null).status()
              == Status.RAID_WIPED,
          "Revive after fatalPlayerDeaths wipe must return RAID_WIPED");
    }
  }

  /** 用例 6：非团本（raidSerial=0）兼容路径与 PartyDungeonSync 联动校验。 */
  private static void testNonRaidCompatibility(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("case6_nonraid.db");
    AtomicLong clock = new AtomicLong(1_700_000_500_000L);
    try (Database db = new Database(dbPath.toString())) {
      seedReviveTables(db, 1, 2);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L008RaidReviveCoordinator coord =
          new L008RaidReviveCoordinator(db, dao, L008RaidRevivePolicy.defaults(), clock::get);
      coord.bindPartyDungeonSync(new PartyDungeonSync());

      Session session = new Session("l008-solo-606", null, Stage.GAME);
      session.characterId(1);
      P12CombatReports.clearState(session);

      ReviveDecision ok =
          coord.tryClaimRevive(0, 0, 1, "SoloHero", "solo-run-1", 1L, false, session);
      expect(ok.succeeded(), "Non-raid revive should succeed without raid quota row");
      expect(P12CombatReports.stateOf(session).rebirthAuthorized,
          "Non-raid revive should still authorize rebirth token");
      expect(L008ReviveCodecExt.encodeRaidFailPacket().opcode() == 10862,
          "S2C_RAID_FAIL packet opcode should be 10862");
      P12CombatReports.clearState(session);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l008-revive-quota-test-");
    try {
      testConcurrentQuotaConservation(tempDir);
      testPerPhaseQuotaConstraint(tempDir);
      testCooldownBlockExpirationAndRebirthToken(tempDir);
      testPersonalShortageRollback(tempDir);
      testAutoWipeOnQuotaDepletionAndFatalDeaths(tempDir);
      testNonRaidCompatibility(tempDir);
      System.out.println("L008ReviveQuotaTest PASSED (6/6 cases)");
    } finally {
      try (var stream = Files.walk(tempDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }
}
