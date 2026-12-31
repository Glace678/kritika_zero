// 【职责】验证 L008 团本复活配额账本并发守恒、分阶段配额、冷却与 BlockExpiration、无石回滚、自动团灭及非团本兼容。
// 【上下游】使用隔离 SQLite 库覆盖 L008RaidReviveStore、L008RaidReviveCoordinator、L008ReviveCodecExt 与 ReviveDao/P12CombatReports 联动。
// 【不变量】8 并发抢 1 配额仅 1 人成功且 7 人复活石零误扣；冷却窗口内 instant 无法绕过；无石必回滚配额；团灭后阻断后续复活。
// 【复核】通过 javac/java 独立执行本类全部 6 组用例并断言 EXIT=0。

package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l008.L008P12ReportGuard;
import org.jfzr.expansion.l008.L008RaidReviveCoordinator;
import org.jfzr.expansion.l008.L008RaidReviveCoordinator.ReviveDecision;
import org.jfzr.expansion.l008.L008RaidReviveCoordinator.Status;
import org.jfzr.expansion.l008.L008RaidRevivePolicy;
import org.jfzr.expansion.l008.L008RaidReviveStore;
import org.jfzr.expansion.l008.L008RaidReviveStore.QuotaSnapshot;
import org.jfzr.expansion.l008.L008RebirthTokenRegistry;
import org.jfzr.expansion.l008.L008ReviveCodecExt;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.game.GameContext;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyModels;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.ReviveCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.UniversalStageCatalog;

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

  /** 用例 7：前置守卫校验（stageRoom==null、settlementDone==true、stageFailed==true 均拒绝且零扣费）。 */
  private static void testPreGuardsNullRoomSettlementAndStageFailed(Path tempDir) throws Exception {
    Path caseDir = tempDir.resolve("case7_guards");
    Files.createDirectories(caseDir);
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext ctx = null;
    Session session = null;
    try {
      ctx = createMinimalGameContext(caseDir);
      P12WaveStateDao dao = new P12WaveStateDao(ctx.database());
      L008RaidReviveCoordinator coord = new L008RaidReviveCoordinator(ctx.database(), dao);
      byte[] revivePayload = buildReviveRequestPayload("HeroL008", false);

      // 1) stageRoom == null（通过反射将 SessionEncounterActors.stageRoom 置空模拟边界态）
      Session noRoomSession = new Session("l008-noroom", channel, Stage.GAME);
      noRoomSession.characterId(1);
      noRoomSession.playerSerial(3001);
      noRoomSession.dungeonRunId("run-c7-noroom");
      noRoomSession.villageEntry(false);
      noRoomSession.combatPlayerHp(0.0);
      Field actorsField = Session.class.getDeclaredField("actors");
      actorsField.setAccessible(true);
      Object actors = actorsField.get(noRoomSession);
      Field stageRoomField = actors.getClass().getDeclaredField("stageRoom");
      stageRoomField.setAccessible(true);
      stageRoomField.set(actors, null);
      expect(noRoomSession.stageRoom() == null, "stageRoom must be null for guard test");
      ReviveDecision nullRoomDecision = coord.handlePacket(ctx, noRoomSession, revivePayload, 0);
      expect(
          nullRoomDecision.status() == Status.INVALID_REQUEST,
          "null stageRoom must return INVALID_REQUEST, got " + nullRoomDecision.status());
      expect(readReviveStones(ctx.database(), 1) == 5, "null stageRoom must not deduct stones");

      // 2) settlementDone == true
      session = createDeadCombatSession(ctx, channel, "run-c7-settled");
      markSettlementDone(session.stageRoom().combat(), channel);
      ReviveDecision settledDecision = coord.handlePacket(ctx, session, revivePayload, 0);
      expect(
          settledDecision.status() == Status.INVALID_REQUEST,
          "settlementDone must return INVALID_REQUEST, got " + settledDecision.status());
      expect(readReviveStones(ctx.database(), 1) == 5, "settlementDone must not deduct stones");

      // 3) stageFailed == true
      Session failedSession = createDeadCombatSession(ctx, channel, "run-c7-failed");
      P12CombatReports.clearState(failedSession);
      P12CombatReports.stateOf(failedSession).stageFailed = true;
      try {
        ReviveDecision failedDecision = coord.handlePacket(ctx, failedSession, revivePayload, 0);
        expect(
            failedDecision.status() == Status.INVALID_REQUEST,
            "stageFailed must return INVALID_REQUEST, got " + failedDecision.status());
        expect(readReviveStones(ctx.database(), 1) == 5, "stageFailed must not deduct stones");
      } finally {
        P12CombatReports.clearState(failedSession);
      }
    } finally {
      if (session != null) {
        P12CombatReports.clearState(session);
      }
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      }
    }
  }

  /** 用例 8：fatalPlayerDeaths 前置团灭拦截，在扣减配额与复活石之前触发团灭。 */
  private static void testPreReviveFatalPlayerDeathsTriggersWipeWithoutDebit(Path tempDir)
      throws Exception {
    Path caseDir = tempDir.resolve("case8_fatal");
    Files.createDirectories(caseDir);
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext ctx = null;
    Session session = null;
    try {
      ctx = createMinimalGameContext(caseDir);
      injectFatalStageGraph(ctx, "L008FatalStage", 2);
      P12WaveStateDao dao = new P12WaveStateDao(ctx.database());
      int raidSerial =
          RaidInstanceService.createRaid(dao, 1, 100L, "HeroL008", "FatalRaid", "REG", 2);
      expect(raidSerial > 0, "raid created");
      expect(RaidInstanceService.startRaid(dao, raidSerial, 1, "2026-W52"), "raid started");

      L008RaidReviveCoordinator coord = new L008RaidReviveCoordinator(ctx.database(), dao);
      AtomicInteger wipedRaid = new AtomicInteger(0);
      coord.setWipeNotifier(wipedRaid::set);
      coord.initializeRaidPhase(raidSerial, 0, 6, 2);

      session = createDeadCombatSession(ctx, channel, "run-c8-fatal");
      session.currentStage("L008FatalStage");
      session.stageRoom().metrics().hitTaken(true);
      session.stageRoom().metrics().hitTaken(true);
      expect(session.stageRoom().metrics().deathCount() == 2L, "deathCount should be 2");

      byte[] revivePayload = buildReviveRequestPayload("HeroL008", false);
      ReviveDecision decision = coord.handlePacket(ctx, session, revivePayload, 0);
      expect(
          decision.status() == Status.RAID_WIPED,
          "Expected RAID_WIPED before debit, got " + decision.status());
      expect(wipedRaid.get() == raidSerial, "wipeNotifier must receive raidSerial");
      expect(readReviveStones(ctx.database(), 1) == 5, "fatal wipe must deduct zero revive stones");
      QuotaSnapshot snap = coord.store().readQuotaSnapshot(raidSerial, 0);
      expect(
          snap != null && snap.raidUsed() == 0 && snap.phaseUsed() == 0 && snap.wipeTriggered(),
          "fatal wipe must leave raidUsed/phaseUsed at 0 with wipeTriggered=true, got " + snap);
    } finally {
      if (session != null) {
        P12CombatReports.clearState(session);
      }
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      }
    }
  }

  /** 用例 9：绑定 partySerialResolver + PartyDungeonSync 后，handlePacket(..., 0) 自动解析真实 partySerial 并刷新队血。 */
  private static void testPartySerialResolutionAndVitalsSync(Path tempDir) throws Exception {
    Path caseDir = tempDir.resolve("case9_party_sync");
    Files.createDirectories(caseDir);
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext ctx = null;
    Session session = null;
    try {
      ctx = createMinimalGameContext(caseDir);
      P12WaveStateDao dao = new P12WaveStateDao(ctx.database());
      L008RaidReviveCoordinator coord = new L008RaidReviveCoordinator(ctx.database(), dao);

      PartyDungeonSync sync = new PartyDungeonSync();
      PartyModels.MemberSnapshot deadHero =
          new PartyModels.MemberSnapshot(
              1, 3001, "HeroL008", 1, 10, 0L, 1200L, 0, 300, "V1", true, false, "", 0, 0, 0);
      PartyModels.PartySnapshot party =
          new PartyModels.PartySnapshot(
              77, "R77", "L008Party", "REG", 1, "L008Stage", 1, 4, false, true,
              PartyModels.LootRule.ROUND_ROBIN, 1, "HeroL008", false, 0, List.of(deadHero));
      sync.beginRun(party, "L008Stage", "S1", 1, 0);

      coord.bindPartyDungeonSync(sync);
      coord.bindPartySerialResolver(charId -> charId == 1 ? 77 : 0);

      session = createDeadCombatSession(ctx, channel, "run-c9-party");
      session.stageRoom().metrics().hitTaken(true);
      byte[] revivePayload = buildReviveRequestPayload("HeroL008", false);
      ReviveDecision decision = coord.handlePacket(ctx, session, revivePayload, 0);
      expect(decision.succeeded(), "Revive with resolved partySerial should succeed, got " + decision.status());

      PartyDungeonSync.MemberVitals vitals = sync.snapshot(77).memberVitals().get(1);
      expect(
          vitals != null && vitals.hp() > 0L && vitals.hp() == vitals.maxHp(),
          "PartyDungeonSync MemberVitals must be refreshed to full HP, got " + vitals);
    } finally {
      if (session != null) {
        P12CombatReports.clearState(session);
        L008RebirthTokenRegistry.clear(session);
      }
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      }
    }
  }

  /** 用例 10：复活成功后自动颁发 L008RebirthTokenRegistry 令牌，与 L008P12ReportGuard 联调单次放行/二次拒绝。 */
  private static void testRebirthTokenIssuedAndConsumedByReportGuard(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("case10_token_guard.db");
    AtomicLong clock = new AtomicLong(1_700_000_600_000L);
    L008RebirthTokenRegistry.resetForTests();
    L008P12ReportGuard.resetMetricsForTests();
    Session session = new Session("l008-c10", null, Stage.GAME);
    session.characterId(1);
    session.playerSerial(4001);
    session.dungeonRunId("run-c10");
    session.combatPlayerHp(0.0);
    session.scenePosition(new float[] {100.0F, 0.0F, 100.0F});
    try (Database db = new Database(dbPath.toString());
        BuffTickScheduler buffs = new BuffTickScheduler(null, null)) {
      seedReviveTables(db, 1, 3);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L008RaidReviveCoordinator coord =
          new L008RaidReviveCoordinator(db, dao, L008RaidRevivePolicy.defaults(), clock::get);
      P12CombatReports.clearState(session);

      // 真实死亡：经由 L008P12ReportGuard 推进 deathOrdinal
      boolean deadAccepted =
          L008P12ReportGuard.handle(
              session, new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]), buffs, null);
      expect(deadAccepted && P12CombatReports.stateOf(session).dead, "OP_LOCAL_DEAD must mark dead");

      // 权威复活成功：自动颁发令牌
      ReviveDecision ok =
          coord.tryClaimRevive(0, 0, 1, "Hero1", "run-c10", 1L, false, session);
      expect(ok.succeeded(), "Revive must succeed");

      Packet rebirthPos =
          new Packet(P12CombatReports.OP_REBIRTH_POS, buildRebirthPosPayload(4001, 110.0F, 0.0F, 100.0F));
      expect(
          L008P12ReportGuard.handle(session, rebirthPos, buffs, null),
          "First OP_REBIRTH_POS after coordinator revive must be accepted");
      expect(!P12CombatReports.stateOf(session).dead, "state.dead must be cleared after rebirth");

      Packet replayPos =
          new Packet(P12CombatReports.OP_REBIRTH_POS, buildRebirthPosPayload(4001, 200.0F, 0.0F, 200.0F));
      expect(
          !L008P12ReportGuard.handle(session, replayPos, buffs, null),
          "Second replayed OP_REBIRTH_POS must be rejected");
    } finally {
      P12CombatReports.clearState(session);
      L008RebirthTokenRegistry.resetForTests();
    }
  }

  /** 用例 11：跨事务 RESERVED 残留幂等自愈对账（含 solo_revive_history 已存在晋升 COMMITTED 与不存在回滚释放配额）。 */
  private static void testStaleReservationReconciliation(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("case11_reconcile.db");
    AtomicLong clock = new AtomicLong(1_700_000_700_000L);
    try (Database db = new Database(dbPath.toString())) {
      seedReviveTables(db, 3, 5);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L008RaidReviveCoordinator coord =
          new L008RaidReviveCoordinator(db, dao, L008RaidRevivePolicy.defaults(), clock::get);
      coord.initializeRaidPhase(901, 1, 2, 2);

      // 场景 A：玩家 1 预占配额且 ReviveDao.claim 已写入 solo_revive_history，但 commitReservation 中断残留 RESERVED
      expect(
          coord.store().reserveQuota(901, 1, 1, "run-901", 1L, clock.get())
              == L008RaidReviveStore.ReserveOutcome.RESERVED,
          "Player 1 initial reserve should succeed");
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(
              "INSERT INTO solo_revive_history(character_id, run_id, death_ordinal, source) VALUES(1, 'run-901', 1, 'OWNED')")) {
        ps.executeUpdate();
      }
      // 场景 B：玩家 2 预占配额但未写入 solo_revive_history，模拟进程崩溃残留 RESERVED，此时配额 2/2 耗尽
      expect(
          coord.store().reserveQuota(901, 1, 2, "run-901", 1L, clock.get())
              == L008RaidReviveStore.ReserveOutcome.RESERVED,
          "Player 2 initial reserve should succeed");
      QuotaSnapshot fullSnap = coord.store().readQuotaSnapshot(901, 1);
      expect(fullSnap != null && fullSnap.raidUsed() == 2 && fullSnap.phaseUsed() == 2,
          "Quota should be 2/2 before reconciliation");

      // 推进时钟超过 DEFAULT_RESERVATION_TTL_MS，玩家 1 重试应因 solo_revive_history 见证晋升为 COMMITTED 而返回 DUPLICATE_CLAIM（防双扣）
      clock.addAndGet(L008RaidReviveStore.DEFAULT_RESERVATION_TTL_MS + 1_000L);
      ReviveDecision dupRetry =
          coord.tryClaimRevive(901, 1, 1, "Hero1", "run-901", 1L, false, null);
      expect(
          dupRetry.status() == Status.DUPLICATE_CLAIM,
          "Witnessed RESERVED claim must promote to COMMITTED and return DUPLICATE_CLAIM, got "
              + dupRetry.status());
      expect(readReviveStones(db, 1) == 5, "Witnessed duplicate retry must not double-debit player 1");

      // 同时玩家 2 的无见证超时 RESERVED 已被自动回滚释放配额，raidUsed 从 2 降为 1
      QuotaSnapshot healedSnap = coord.store().readQuotaSnapshot(901, 1);
      expect(healedSnap != null && healedSnap.raidUsed() == 1 && healedSnap.phaseUsed() == 1,
          "Unwitnessed expired RESERVED must be rolled back freeing quota to 1, got " + healedSnap);
      expect(
          coord.store().latestCooldownUntilMs(901, 1) > 0L,
          "Promoted player 1 claim must persist cooldown_until_ms");

      // 玩家 3 现在可以正常消耗释放出的第 2 个配额成功复活
      ReviveDecision p3Ok =
          coord.tryClaimRevive(901, 1, 3, "Hero3", "run-901", 1L, false, null);
      expect(p3Ok.succeeded(), "Player 3 must succeed using reconciled quota, got " + p3Ok.status());
      expect(readReviveStones(db, 3) == 4, "Player 3 should spend exactly 1 stone");
    }
  }

  private static byte[] buildReviveRequestPayload(String targetName, boolean instant) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(targetName))
        .u8(instant ? 1 : 0)
        .u8(0)
        .u8(0)
        .toByteArray();
  }

  private static byte[] buildRebirthPosPayload(int serial, float px, float py, float pz) {
    return new PacketWriter()
        .u32(serial)
        .u32(Float.floatToRawIntBits(px))
        .u32(Float.floatToRawIntBits(py))
        .u32(Float.floatToRawIntBits(pz))
        .u32(Float.floatToRawIntBits(0.0F))
        .u32(Float.floatToRawIntBits(0.0F))
        .u32(Float.floatToRawIntBits(1.0F))
        .toByteArray();
  }

  private static GameContext createMinimalGameContext(Path root) throws Exception {
    Path resources = root.resolve("res");
    Path dbPath = root.resolve("revive.db");
    Path dbDir = resources.resolve("Common/Database");
    Files.createDirectories(dbDir.resolve("DailyTodo"));
    Files.createDirectories(resources.resolve("Common/Script/Formula"));
    Files.writeString(
        resources.resolve("Common/Script/Formula/ScoreFomula.lua"),
        "function CalculateScore(a, b) return a * 10 + b * 5 end\n");
    Files.writeString(
        resources.resolve("Common/Script/Formula/PlayerStatus.lua"),
        "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Basis = 1000;\n"
            + "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Increment = 20;\n"
            + "PlayerStatus[\"WARRIOR\"][\"MaxMp\"].Basis = 300;\n"
            + "PlayerStatus[\"WARRIOR\"][\"MaxMp\"].Increment = 10;\n");
    Files.writeString(
        resources.resolve("Common/Script/Formula/UpdateStatus.lua"),
        "local hasFloatStatusList = { \"AttackPower\" }\n"
            + "function CommonStatusInit(actor)\n"
            + "actor:SetFloat(\"AttackPower\", 100);\n"
            + "end\n"
            + "function CalculatePlayerStatus(actor)\n"
            + "actor:SetFloat(\"AttackPower\", 100);\n"
            + "end\n");
    Files.writeString(dbDir.resolve("DailyTodo/DailyTodoInfo.xml"), "<allm><DailyTodoInfo/></allm>");
    Files.writeString(dbDir.resolve("DailyTodo/DailyTodoInfo_CN.xml"), "<allm><DailyTodoInfo/></allm>");

    SoloBalance solo = new SoloBalance(false, 0, 0, 0, 1, 150, 0);
    Database db = new Database(dbPath.toString(), solo);
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      for (String sql : List.of(
          "ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0",
          "ALTER TABLE game_character ADD COLUMN revive_stone INTEGER NOT NULL DEFAULT 5",
          "ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER NOT NULL DEFAULT 0",
          "ALTER TABLE game_character ADD COLUMN revive_daily_date TEXT",
          "ALTER TABLE game_character ADD COLUMN revive_stone_pccafe INTEGER NOT NULL DEFAULT 0",
          "ALTER TABLE game_character ADD COLUMN daily_time TEXT",
          "ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT",
          "CREATE TABLE IF NOT EXISTS solo_revive_history(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, death_ordinal INTEGER NOT NULL, source TEXT NOT NULL, PRIMARY KEY(character_id, run_id, death_ordinal))",
          "CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER NOT NULL, slot TEXT NOT NULL, equip_id INTEGER NOT NULL, instance_id INTEGER, PRIMARY KEY(character_id, slot))",
          "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value INTEGER)",
          "CREATE TABLE IF NOT EXISTS vip_effect_status(status_key TEXT, status_value REAL, vip_step TEXT, step_level INTEGER)",
          "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER, min_point INTEGER, tier TEXT, sub INTEGER)",
          "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)",
          "CREATE TABLE IF NOT EXISTS account_login_card(account_id INTEGER, card_id TEXT, count INTEGER, level INTEGER DEFAULT 0, PRIMARY KEY(account_id, card_id))",
          "CREATE TABLE IF NOT EXISTS RandomCardInfo(Id TEXT, Grade TEXT)",
          "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER DEFAULT 0, membership_expire TEXT)",
          "CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, RecommandLevel TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, StageClearRewardRule_EquipableItemLevelRange TEXT, StageClearRewardRule_VipAdditionalRewardId TEXT, LinkedStageId TEXT, QuickServiceNpcPosition TEXT)",
          "CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT, OverrideQuickServiceNpcPosition TEXT)",
          "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)",
          "CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)",
          "CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))",
          "CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))",
          "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT)",
          "CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)",
          "CREATE TABLE IF NOT EXISTS quest_stage_license_reward(stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)",
          "CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT)",
          "CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, PRIMARY KEY(character_id, quest_id))",
          "CREATE TABLE IF NOT EXISTS character_stage_clear(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, next_difficulty TEXT, cleared_at TEXT DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, run_id))",
          "CREATE TABLE IF NOT EXISTS p4_daily_mission(owner INTEGER NOT NULL, mission TEXT NOT NULL, period TEXT NOT NULL, accepted_at INTEGER NOT NULL, claimed_at INTEGER, points INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(owner, mission, period))",
          "CREATE TABLE IF NOT EXISTS p4_daily_counter(owner INTEGER NOT NULL, mission TEXT NOT NULL, period TEXT NOT NULL, target TEXT NOT NULL, count INTEGER NOT NULL, PRIMARY KEY(owner, mission, period, target))",
          "CREATE TABLE IF NOT EXISTS p4_daily_evidence(owner INTEGER NOT NULL, event_id TEXT NOT NULL, PRIMARY KEY(owner, event_id))",
          "CREATE TABLE IF NOT EXISTS StageRewardGoldElement(row_id INTEGER PRIMARY KEY, StageLevel INTEGER, ClearRank TEXT, GoldRange TEXT)",
          "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)",
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)",
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, created_at TEXT DEFAULT CURRENT_TIMESTAMP, option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)",
          "CREATE TABLE IF NOT EXISTS character_exp_event(character_id INTEGER NOT NULL, event_key TEXT NOT NULL, amount INTEGER NOT NULL, base_amount INTEGER NOT NULL DEFAULT 0, source TEXT NOT NULL, old_level INTEGER NOT NULL DEFAULT 1, new_level INTEGER NOT NULL DEFAULT 1, old_exp INTEGER NOT NULL DEFAULT 0, new_exp INTEGER NOT NULL DEFAULT 0, old_sp INTEGER NOT NULL DEFAULT 0, new_sp INTEGER NOT NULL DEFAULT 0, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, event_key))",
          "CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)",
          "CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL CHECK(skill_points>=0), updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
          "CREATE TABLE IF NOT EXISTS StageDifficultySettingInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageClearBonus_ExpBonusRate TEXT, StageClearBonus_GoldBonusRate TEXT)",
          "CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1, source TEXT NOT NULL)")) {
        s.execute(sql);
      }
      s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','Ep01Village01'),('stage_license.level_unlock','false'),('progression.max_level','150'),('progression.experience_multiplier','1')");
      s.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1')");
      s.execute("INSERT OR IGNORE INTO DefaultStatusData VALUES(1,'AttackPower','Float',''),(2,'MaxHp','Int64',''),(3,'MaxMp','Int64','')");
      s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(1,'l008User','x',0,0)");
      s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold,revive_stone,revive_stone_daily) VALUES(1,1,0,'HeroL008',1,10,0,100,5,0)");
      s.execute("INSERT OR IGNORE INTO character_progression(character_id,skill_points) VALUES(1,0)");
      s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(1,1,'Ep01Village01')");
    }
    ServerConfig config =
        new ServerConfig(
            "127.0.0.1", 23333, 23332, 23331,
            dbPath.toString(), resources.toString(), ServerConfig.FrameMode.FRAMED, 4096,
            "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
            false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "", solo);
    NpcClassifier.bindSources(resources.toString(), db);
    WaveSpawner.bindResourceRoot(resources.toString());
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static Session createDeadCombatSession(
      GameContext ctx, EmbeddedChannel channel, String runId) {
    Session session = new Session("l008-" + runId, channel, Stage.GAME);
    session.account("l008User");
    session.accountId(1L);
    var role = ctx.characters().findById(1L);
    expect(role != null, "seeded character missing");
    session.selectCharacter(role);
    session.playerSerial(3001);
    session.villageEntry(false);
    session.dungeonRunId(runId);
    session.combatPlayerHp(0.0);
    return session;
  }

  private static void markSettlementDone(StageCombatState combat, EmbeddedChannel channel) {
    channel.eventLoop().execute(() -> {
      try {
        combat.setBossSerial(9901);
        Field f = StageCombatState.class.getDeclaredField("settlement");
        f.setAccessible(true);
        Object settlement = f.get(combat);
        var markDead = settlement.getClass().getDeclaredMethod("markDead", int.class);
        markDead.setAccessible(true);
        markDead.invoke(settlement, 9901);
        var publish = settlement.getClass().getDeclaredMethod("publish");
        publish.setAccessible(true);
        publish.invoke(settlement);
      } catch (Exception ex) {
        throw new AssertionError("Unable to mark settlement done", ex);
      }
    });
    channel.runPendingTasks();
  }

  private static void injectFatalStageGraph(GameContext ctx, String stageId, int fatalDeaths)
      throws Exception {
    StageGraph graph =
        new StageGraph(
            "test-fatal.xml",
            stageId,
            "STAGE",
            "",
            10,
            "Sector01",
            0,
            -1,
            0,
            0.0,
            fatalDeaths,
            Set.of(),
            Map.of(),
            Map.of(),
            Set.of("NORMAL"),
            Map.of(),
            List.of());
    UniversalStageCatalog catalog = ctx.stageInfos().catalog();
    Field uniqueField = UniversalStageCatalog.class.getDeclaredField("unique");
    uniqueField.setAccessible(true);
    uniqueField.set(catalog, Map.of(stageId, graph));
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
      testPreGuardsNullRoomSettlementAndStageFailed(tempDir);
      testPreReviveFatalPlayerDeathsTriggersWipeWithoutDebit(tempDir);
      testPartySerialResolutionAndVitalsSync(tempDir);
      testRebirthTokenIssuedAndConsumedByReportGuard(tempDir);
      testStaleReservationReconciliation(tempDir);
      System.out.println("L008ReviveQuotaTest PASSED (11/11 cases)");
    } finally {
      try (var stream = Files.walk(tempDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }
}
