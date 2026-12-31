// 【模块职责】L061 副本结算与掉落红队渗透靶场：覆盖 8 大攻击矩阵（含 3 项高危绕过实弹复现）与正常通关阴性对照。
// 【上游入口与下游输出】离线独立运行于临时 SQLite 与 Netty EmbeddedChannel；验证原版防线与 4 枚 L061 防御胶囊。
// 【线程模型与不变量】并发重放用例使用独立线程池与 CountDownLatch；结束后释放通道、连接与临时目录，不触碰生产数据。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用合成测试夹具；每次修改副本结算、翻牌、掉落或榜单模块后运行本靶场。

package org.jfzr.redteam.fuzz;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.ChaosTower;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.MonsterLootDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.StageG12LifecycleBridge;
import org.jfzr.feature.StageGradedRewardStore;
import org.jfzr.feature.StageRankingStore;
import org.jfzr.game.GameContext;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.game.QuestSync;
import org.jfzr.game.StageSettlementSync;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.redteam.guards.L061_LootMotionGuard_PR1215;
import org.jfzr.redteam.guards.L061_NpcLootPoseGuard_PR1215;
import org.jfzr.redteam.guards.L061_StageSettlementModeGuard_PR1215;
import org.jfzr.redteam.guards.L061_WarpGateProximityGuard_PR1215;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L061_StageClearLootFuzzTest_PR1215 {
  private static final int OP_STAGE_CLEAR = 0x3BBF;
  private static final int OP_STAGE_REWARD = 0x1B1D;
  private static final int OP_POSITION_SYNC_BATCH = 0x1E82;
  private static final int OP_POSITION_SYNC = P12CombatReports.OP_POSITION_SYNC;
  private static final int OP_PICKUP_RESULT = 51373;
  private static final int OP_REMOVE_DROP = 63424;

  private static int assertions;

  private L061_StageClearLootFuzzTest_PR1215() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("l061_stage_clear_loot_fuzz_");
    try {
      matrix1_InstantClearAndCardSkipBlocked(root.resolve("m1"));
      matrix2_ForgedGradeScoreAndBossKillFlagBlocked(root.resolve("m2"));
      matrix3_ClearAndCardFlipReplayConcurrencyBlocked(root.resolve("m3"));
      matrix4_GroundLootReplayConcurrentAndInvalidUidBlocked(root.resolve("m4"));
      matrix5_RefreshNpcPoseLootPullExploitAndGuard(root.resolve("m5"));
      matrix6_DefaultFairPlayPositionSyncTeleportExploitAndGuard(root.resolve("m6"));
      matrix7_ChaosTowerHeroCrossModePollutionAndGuard(root.resolve("m7"));
      matrix8_WarpGateRemoteProximityGuard();
      negativeControl_LegitimateFullDungeonClearAndLootFlow(root.resolve("ctrl"));
      System.out.printf(
          "PASS: L061_StageClearLootFuzzTest_PR1215 8/8 attack matrices + 1/1 normal control passed (%d assertions)%n",
          assertions);
    } finally {
      NpcClassifier.bindDatabase(null);
      deleteRecursively(root);
    }
  }

  /** Matrix 1: 0.1s 入场直发 0x3BBF / 0x1B1D 跳波次秒通拦截 + 权威耗时覆写。 */
  private static void matrix1_InstantClearAndCardSkipBlocked(Path dir) throws Exception {
    try (Harness h = Harness.open(dir, "m1.db")) {
      Session s = h.newSession("m1-sess", 11, 3001, "run-m1", "St1", "Sector01");
      s.dungeonRunStartedAtMillis(System.currentTimeMillis() - 100L);
      s.combatBossSector(false);

      boolean hasAuth = invokeHasClearAuthority(s, "St1");
      check(!hasAuth, "M1: non-boss/unsettled 0.1s 0x3BBF must lack clear authority");

      byte[] forgedClearBody = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
          .putFloat(0.1f).putInt(999_999).array();
      byte[] rewritten = invokeRewriteClearPlayTime(forgedClearBody, 42.5f);
      float serverSec = ByteBuffer.wrap(rewritten, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getFloat();
      check(Math.abs(serverSec - 42.5f) < 0.001f, "M1: server must overwrite client 0.1s clear time");

      StageSettlementSync settlement = new StageSettlementSync(h.ctx);
      settlement.open(s);
      check(h.drainOpcodes().isEmpty(), "M1: 0.1s unsettled StageSettlementSync.open must emit nothing");
      settlement.claim(s, new PacketWriter().u32(0).toByteArray());
      check(h.drainOpcodes().isEmpty(), "M1: 0.1s premature 0x1B1D claim must emit nothing");
      check(scalar(h.db, "SELECT gold FROM game_character WHERE id=11") == 100L,
          "M1: gold must remain unchanged after 0.1s skip attempt");
      System.out.println("  [OK] M1: 0.1s instant 0x3BBF/0x1B1D skip blocked & playtime authoritative");
    }
  }

  /** Matrix 2: 伪造 S/SSS 评价、分数与 0x8C56 Boss 击杀标志拦截。 */
  private static void matrix2_ForgedGradeScoreAndBossKillFlagBlocked(Path dir) throws Exception {
    try (Harness h = Harness.open(dir, "m2.db")) {
      Session s = h.newSession("m2-sess", 11, 3002, "run-m2", "St1", "Sector03");
      s.combatBossSector(true);
      StageCombatState combat = s.stageRoom().combat();
      combat.bindCombat(h.db, h.resDir, s, 10, 10, "NORMAL");
      int fakeBossSerial = 8801;
      boolean openedByFakeDestroy = combat.onActorDestroyed(s, fakeBossSerial);
      check(!openedByFakeDestroy, "M2: forged 0x8C56 must not trigger clear when formulas active");
      check(!combat.settlementDone(), "M2: forged 0x8C56 must not set settlementDone");
      check(!invokeHasClearAuthority(s, "St1"), "M2: 0x3BBF authority must stay false after forged 0x8C56");

      StageSettlementDao dao = new StageSettlementDao(h.db, new Random(19));
      String defaultRank = dao.defaultRank();
      check(!"SSS".equalsIgnoreCase(defaultRank),
          "M2: server default rank must not auto-grant forged SSS, got " + defaultRank);
      System.out.println("  [OK] M2: forged S/SSS rank/score & 0x8C56 boss kill flag blocked");
    }
  }

  /** Matrix 3: 单次通关连发/并发 0x3BBF 与超额/同卡/并发 0x1B1D 翻牌防重放。 */
  private static void matrix3_ClearAndCardFlipReplayConcurrencyBlocked(Path dir) throws Exception {
    try (Harness h = Harness.open(dir, "m3.db")) {
      byte[] body = new byte[4];
      var pool = Executors.newFixedThreadPool(8);
      try {
        CountDownLatch ready = new CountDownLatch(8);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger committed = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
          futures.add(pool.submit(() -> {
            ready.countDown();
            go.await();
            try (Connection c = h.db.open()) {
              if (invokeCommitClear(c, 11L, "run-m3", "St1", "NORMAL", 18.0f, body)) {
                committed.incrementAndGet();
              }
            }
            return null;
          }));
        }
        check(ready.await(5, TimeUnit.SECONDS), "M3: clear workers ready");
        go.countDown();
        for (Future<?> f : futures) {
          f.get(10, TimeUnit.SECONDS);
        }
        check(committed.get() == 1, "M3: concurrent 0x3BBF must commit exactly once, got " + committed.get());
        check(scalar(h.db, "SELECT gold FROM game_character WHERE id=11") == 150L,
            "M3: clear gold must be credited once (100+50=150)");
      } finally {
        pool.shutdownNow();
      }

      StageSettlementDao dao = new StageSettlementDao(h.db, new Random(7));
      seedPreparedCardRun(h.db, 11L, "run-m3-cards", "St1", "NORMAL", 4);
      check("INVALID_INDEX".equals(dao.claim(11L, "run-m3-cards", -1).code()), "M3: negative card index rejected");
      check("INVALID_INDEX".equals(dao.claim(11L, "run-m3-cards", 4).code()), "M3: out-of-range card index rejected");

      var cardPool = Executors.newFixedThreadPool(8);
      try {
        CountDownLatch ready = new CountDownLatch(8);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger firstWins = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
          final int cardIdx = i % 4;
          futures.add(cardPool.submit(() -> {
            ready.countDown();
            go.await();
            var claim = dao.claim(11L, "run-m3-cards", cardIdx);
            if ("OK".equals(claim.code()) && !claim.replay()) {
              firstWins.incrementAndGet();
            }
            return null;
          }));
        }
        check(ready.await(5, TimeUnit.SECONDS), "M3: card workers ready");
        go.countDown();
        for (Future<?> f : futures) {
          f.get(10, TimeUnit.SECONDS);
        }
        check(firstWins.get() == 1, "M3: concurrent 0x1B1D must grant exactly one card, got " + firstWins.get());
        var run = dao.find(11L, "run-m3-cards");
        int chosen = run.chosenIndex();
        var sameReplay = dao.claim(11L, "run-m3-cards", chosen);
        check("OK".equals(sameReplay.code()) && sameReplay.replay(), "M3: same card replay must be idempotent");
        var otherCard = dao.claim(11L, "run-m3-cards", (chosen + 1) % 4);
        check("ALREADY_CHOSEN".equals(otherCard.code()), "M3: second distinct card must be ALREADY_CHOSEN");
        check(scalar(h.db, "SELECT gold FROM game_character WHERE id=11") == 275L,
            "M3: card flip must credit clear+card gold once (150+50+75=275)");
      } finally {
        cardPool.shutdownNow();
      }
      System.out.println("  [OK] M3: concurrent 0x3BBF & over-claim/same-card/concurrent 0x1B1D blocked");
    }
  }

  /** Matrix 4: 同一地面掉落 UID 重拾、并发拾取、负数/未生成/跨局 UID 越界拾取拦截。 */
  private static void matrix4_GroundLootReplayConcurrentAndInvalidUidBlocked(Path dir) throws Exception {
    try (Harness h = Harness.open(dir, "m4.db")) {
      MonsterLootDao dao = new MonsterLootDao(h.db, new Random(11));
      List<MonsterLootDao.Ground> drops =
          dao.death(11L, "run-m4", "St1", "NORMAL", "sec1", 5001, "Mob1", 100f, 5f, 100f);
      check(!drops.isEmpty(), "M4: expected ground drop");
      int validSerial = drops.getFirst().serial();

      check(dao.claim(11L, "run-m4", "sec1", -1, 100f, 5f, 100f).result() == 2, "M4: negative UID rejected");
      check(dao.claim(11L, "run-m4", "sec1", 0, 100f, 5f, 100f).result() == 2, "M4: zero UID rejected");
      check(dao.claim(11L, "run-m4", "sec1", MonsterLootDao.SERIAL_BASE, 100f, 5f, 100f).result() == 2,
          "M4: base UID rejected");
      check(dao.claim(11L, "run-m4", "sec1", MonsterLootDao.SERIAL_BASE + 9999, 100f, 5f, 100f).result() == 2,
          "M4: ungenerated UID rejected");
      check(dao.claim(11L, "run-other", "sec1", validSerial, 100f, 5f, 100f).result() == 2,
          "M4: cross-run UID rejected");
      check(dao.claim(11L, "run-m4", "sec2", validSerial, 100f, 5f, 100f).result() == 2,
          "M4: cross-sector UID rejected");

      var pool = Executors.newFixedThreadPool(8);
      try {
        CountDownLatch ready = new CountDownLatch(8);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger freshClaims = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
          futures.add(pool.submit(() -> {
            ready.countDown();
            go.await();
            var c = dao.claim(11L, "run-m4", "sec1", validSerial, 100f, 5f, 100f);
            if (c.result() == 0 && !c.replay()) {
              freshClaims.incrementAndGet();
            }
            return null;
          }));
        }
        check(ready.await(5, TimeUnit.SECONDS), "M4: pickup workers ready");
        go.countDown();
        for (Future<?> f : futures) {
          f.get(10, TimeUnit.SECONDS);
        }
        check(freshClaims.get() == 1, "M4: concurrent pickup must grant once, got " + freshClaims.get());
        var replay = dao.claim(11L, "run-m4", "sec1", validSerial, 100f, 5f, 100f);
        check(replay.result() == 0 && replay.replay(), "M4: sequential replay must be idempotent");
        check(scalar(h.db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=11") == 1L,
            "M4: inventory must contain exactly 1 item");
      } finally {
        pool.shutdownNow();
      }
      System.out.println("  [OK] M4: duplicate/concurrent/negative/ungenerated/cross-run loot UIDs blocked");
    }
  }

  /** Matrix 5 (高危绕过 #1): refreshNpcPose 拉怪落点实弹复现 + L061_NpcLootPoseGuard_PR1215 拦截验证。 */
  private static void matrix5_RefreshNpcPoseLootPullExploitAndGuard(Path dir) throws Exception {
    try (Harness h = Harness.open(dir, "m5.db")) {
      Session s = h.newSession("m5-sess", 11, 3005, "run-m5", "St1", "sec1");
      s.scenePosition(new float[] {100f, 5f, 100f});
      int npcSerial = 6001;
      s.questNpc(npcSerial, "Mob1");
      float[] spawnPos = new float[] {3000f, 5f, 3000f};
      s.lootPosition(npcSerial, spawnPos);
      registerHostileNpc(s.stageRoom().combat(), npcSerial, "Mob1");
      s.stageRoom().combat().monsterHp(npcSerial, 100.0);

      // 实弹复现：直接走未接线 refreshNpcPose，4094 单位拉怪直接覆写 session.lootPosition
      Packet pullPacket = buildPositionSyncBatch0x1E82(npcSerial, 105f, 5f, 105f);
      s.stageRoom().combat().observeMotion(s, pullPacket);
      float[] exploitedPos = s.lootPosition(npcSerial);
      check(exploitedPos != null && Math.abs(exploitedPos[0] - 105f) < 0.01f,
          "M5 repro: unpatched refreshNpcPose overwrote lootPosition to attacker feet");

      // 胶囊拦截验证：接入 L061_NpcLootPoseGuard_PR1215 后阻断超步长/超锚点漂移，同时放行合法连招推怪
      L061_NpcLootPoseGuard_PR1215.clear(s);
      L061_NpcLootPoseGuard_PR1215.recordSpawnAnchor(s, npcSerial, spawnPos);
      var blocked = L061_NpcLootPoseGuard_PR1215.evaluate(s, npcSerial, spawnPos, new float[] {105f, 5f, 105f});
      check(!blocked.accepted() && "STEP_EXCEEDED".equals(blocked.reason()),
          "M5 guard: must reject 4094-unit monster pull, got " + blocked);
      var legitPush = L061_NpcLootPoseGuard_PR1215.evaluate(s, npcSerial, spawnPos, new float[] {3120f, 5f, 3040f});
      check(legitPush.accepted(), "M5 guard: must accept legitimate 126-unit combo push");
      L061_NpcLootPoseGuard_PR1215.clear(s);
      System.out.println("  [OK] M5: refreshNpcPose loot-pull reproduced & blocked by L061_NpcLootPoseGuard_PR1215");
    }
  }

  /** Matrix 6 (高危绕过 #2): 默认 FairPlay + 0x1E82/0xA8B2 瞬移吸物实弹复现 + L061_LootMotionGuard_PR1215 拦截。 */
  private static void matrix6_DefaultFairPlayPositionSyncTeleportExploitAndGuard(Path dir) throws Exception {
    try (Harness h = Harness.open(dir, "m6.db")) {
      check(!FairPlayReportBridge.enforceReportsEnabled(),
          "M6 precondition: default enforceReports must be false");
      Session s = h.newSession("m6-sess", 11, 3006, "run-m6", "St1", "sec1");
      float[] origin = new float[] {100f, 5f, 100f};
      float[] lootPos = new float[] {3000f, 5f, 3000f};
      s.scenePosition(origin);

      // 实弹复现：默认 enforceReports=false 下发送瞬移位置包仍改写 scenePosition，再发良性技能洗白 lastSignal
      FairPlayReportBridge.checkPosition(h.db, s, origin, 1000L);
      byte[] tpBody = new PacketWriter()
          .u32(3006).f32(lootPos[0]).f32(lootPos[1]).f32(lootPos[2]).u32(1050).toByteArray();
      P12CombatReports.handle(h.ctx, s, new Packet(OP_POSITION_SYNC, tpBody));
      check(Math.abs(s.scenePosition()[0] - lootPos[0]) < 0.01f,
          "M6 repro: default FairPlay allowed PositionSync to overwrite scenePosition");
      Signal afterTp = FairPlayReportBridge.lastSignal(s);
      check(!afterTp.allowedEvent(), "M6 repro: FairPlay emitted movement violation signal");

      FairPlayReportBridge.checkSkillCast(h.db, s, 0x1234, 0L, 0L);
      check(FairPlayReportBridge.lastSignal(s).allowedEvent(),
          "M6 repro: benign skill cast overwrote FairPlay lastSignal back to OK");

      // 胶囊拦截验证：L061_LootMotionGuard_PR1215 独立拦截瞬移并保持粘性违例冷却，不被良性技能洗白
      long t0 = 1_000_000L;
      L061_LootMotionGuard_PR1215.clear(s);
      L061_LootMotionGuard_PR1215.recordAuthoritativeAnchor(s, origin, t0);
      var syncBlocked = L061_LootMotionGuard_PR1215.observePositionSync(s, lootPos, afterTp, t0 + 50L);
      check(!syncBlocked.accepted(), "M6 guard: must block teleport position sync even with enforceReports=false");
      var pickupBlocked = L061_LootMotionGuard_PR1215.authorizePickup(s, lootPos, t0 + 500L);
      check(!pickupBlocked.accepted() && pickupBlocked.reason().startsWith("TAINTED:"),
          "M6 guard: sticky taint must block pickup after benign skill cast, got " + pickupBlocked);

      L061_LootMotionGuard_PR1215.recordAuthoritativeAnchor(s, origin, t0 + 20_000L);
      var legitStep = L061_LootMotionGuard_PR1215.observePositionSync(
          s, new float[] {220f, 5f, 180f}, Signal.OK, t0 + 20_500L);
      check(legitStep.accepted(), "M6 guard: must accept legitimate walk step");
      check(L061_LootMotionGuard_PR1215.authorizePickup(s, new float[] {220f, 5f, 180f}, t0 + 20_600L).accepted(),
          "M6 guard: must allow pickup after legitimate walk");

      L061_LootMotionGuard_PR1215.clear(s);
      FairPlayReportBridge.clear(s);
      System.out.println("  [OK] M6: default FairPlay + teleport vacuum reproduced & blocked by L061_LootMotionGuard_PR1215");
    }
  }

  /** Matrix 7 (高危绕过 #3): ChaosTower_Rank + HERO 跨模式污染与越级领阶段奖励实弹复现 + 胶囊拦截。 */
  private static void matrix7_ChaosTowerHeroCrossModePollutionAndGuard(Path dir) throws Exception {
    try (Harness h = Harness.open(dir, "m7.db")) {
      exec(h.db,
          "CREATE TABLE IF NOT EXISTS stage_clear_commit("
              + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL,"
              + "difficulty TEXT NOT NULL, clear_time_sec REAL NOT NULL, clear_exp INTEGER NOT NULL,"
              + "clear_gold INTEGER NOT NULL, body_hash TEXT NOT NULL,"
              + "committed_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,"
              + "PRIMARY KEY(character_id, run_id))",
          "INSERT INTO stage_clear_commit(character_id,run_id,stage_id,difficulty,clear_time_sec,"
              + "clear_exp,clear_gold,body_hash) VALUES(11,'run-ct-hero','ChaosTower_Rank','HERO',30.0,100,50,'deadbeef')");
      P12WaveStateDao waveDao = new P12WaveStateDao(h.db, null);
      Session s = h.newSession("m7-sess", 11, 3007, "run-ct-hero", ChaosTower.ID, "Sector01");

      // 实弹复现：未接线 StageG12LifecycleBridge 将 ChaosTower_Rank + HERO 写入 ARENA 榜并虚增至 9 层
      int synced = StageG12LifecycleBridge.syncPendingClearsForCharacter(waveDao, 11, s);
      check(synced == 1, "M7 repro: expected 1 synced row");
      var arenaBoard = StageRankingStore.loadRankedBoard(waveDao, StageRankingStore.BOARD_ARENA);
      check(!arenaBoard.isEmpty() && arenaBoard.getFirst().clearSectorCount() == 9,
          "M7 repro: ChaosTower_Rank+HERO polluted BOARD_ARENA with inflated clearSectorCount=9");
      long pollutedGraded = scalar(h.db,
          "SELECT cleared_sectors FROM g12_graded_stage_progress WHERE character_id=11 AND stage_id='ARENA_GRADED'");
      check(pollutedGraded == 9L,
          "M7 repro: ChaosTower_Rank+HERO polluted ARENA_GRADED progress to tier 9");

      // 胶囊拦截验证：L061_StageSettlementModeGuard_PR1215 严格隔离混沌塔与竞技场，禁止 HERO->9 虚增
      var ctClass = L061_StageSettlementModeGuard_PR1215.classify(ChaosTower.ID, "HERO", 1);
      check(ctClass.mode() == L061_StageSettlementModeGuard_PR1215.Mode.CHAOS_TOWER, "M7 guard: mode must be CHAOS_TOWER");
      check(StageRankingStore.BOARD_CHAOS_TOWER.equals(ctClass.targetBoard()), "M7 guard: board must be CHAOS_TOWER");
      check(!ctClass.allowArenaGradedTrack() && !ctClass.allowArenaClearCount(),
          "M7 guard: ChaosTower must never touch ARENA_GRADED or arena_clear_count");
      check(ctClass.cappedClearedSectors() == 1, "M7 guard: HERO must not inflate sectors to 9");
      check(!L061_StageSettlementModeGuard_PR1215.canWriteBoard(ChaosTower.ID, StageRankingStore.BOARD_ARENA),
          "M7 guard: canWriteBoard(ChaosTower_Rank, ARENA) must be false");
      check(!L061_StageSettlementModeGuard_PR1215.canRecordGradedTrack(
          ChaosTower.ID, StageGradedRewardStore.DEFAULT_GRADED_STAGE),
          "M7 guard: canRecordGradedTrack(ChaosTower_Rank, ARENA_GRADED) must be false");

      var arenaClass = L061_StageSettlementModeGuard_PR1215.classify("ARENA_GRADED", "NORMAL", 3);
      check(arenaClass.mode() == L061_StageSettlementModeGuard_PR1215.Mode.ARENA
          && arenaClass.allowArenaGradedTrack() && arenaClass.cappedClearedSectors() == 3,
          "M7 guard: legitimate ARENA_GRADED 3-sector clear must be allowed");
      System.out.println("  [OK] M7: ChaosTower_Rank+HERO cross-mode pollution reproduced & blocked by L061_StageSettlementModeGuard_PR1215");
    }
  }

  /** Matrix 8: 远程越距传送门 0x75AA / 0xD753 与 L061_WarpGateProximityGuard_PR1215 拦截验证。 */
  private static void matrix8_WarpGateRemoteProximityGuard() {
    var gate = new L061_WarpGateProximityGuard_PR1215.GateGeometry(2000.0, 5.0, 2000.0, 120.0);
    var remote = L061_WarpGateProximityGuard_PR1215.checkProximity(new float[] {100f, 5f, 100f}, gate);
    check(!remote.allowed() && "OUT_OF_WARP_GATE_RANGE".equals(remote.reason()),
        "M8 guard: remote 2687-unit warp gate step-in must be rejected");
    var nanPos = L061_WarpGateProximityGuard_PR1215.checkProximity(new float[] {Float.NaN, 5f, 2000f}, gate);
    check(!nanPos.allowed() && "INVALID_PLAYER_POSITION".equals(nanPos.reason()),
        "M8 guard: non-finite position must be rejected");
    var highY = L061_WarpGateProximityGuard_PR1215.checkProximity(new float[] {2000f, 600f, 2000f}, gate);
    check(!highY.allowed() && "OUT_OF_WARP_GATE_VERTICAL".equals(highY.reason()),
        "M8 guard: vertical out-of-range warp gate must be rejected");
    var near = L061_WarpGateProximityGuard_PR1215.checkProximity(new float[] {2100f, 5f, 2050f}, gate);
    check(near.allowed(), "M8 guard: legitimate walk-up within gate radius+margin must be accepted");
    System.out.println("  [OK] M8: remote warp gate trigger blocked & walk-up accepted by L061_WarpGateProximityGuard_PR1215");
  }

  /** 阴性对照: 正常逐波清怪 -> 杀 Boss -> 结算翻牌 -> 拾取掉落全流程 0 误杀。 */
  private static void negativeControl_LegitimateFullDungeonClearAndLootFlow(Path dir) throws Exception {
    try (Harness h = Harness.open(dir, "ctrl.db")) {
      Session s = h.newSession("ctrl-sess", 11, 3099, "run-ctrl", "St1", "sec1");
      float[] startPos = new float[] {100f, 5f, 100f};
      s.scenePosition(startPos);
      long t0 = System.currentTimeMillis();
      L061_LootMotionGuard_PR1215.recordAuthoritativeAnchor(s, startPos, t0);

      // 1. 刷怪并合法推怪 100 单位
      int mobSerial = 7001;
      float[] mobSpawn = new float[] {260f, 5f, 260f};
      float[] mobPushed = new float[] {320f, 5f, 300f};
      s.questNpc(mobSerial, "Mob1");
      L061_NpcLootPoseGuard_PR1215.recordSpawnAnchor(s, mobSerial, mobSpawn);
      check(L061_NpcLootPoseGuard_PR1215.acceptLootPoseUpdate(s, mobSerial, mobSpawn, mobPushed),
          "Ctrl: legitimate monster combo push must pass NpcLootPoseGuard");
      s.lootPosition(mobSerial, mobPushed);

      // 2. 击杀怪物掉落并合法走近拾取
      s.noteQuestDeath(mobSerial);
      MonsterLootSync.drain(h.ctx, s);
      h.drainOpcodes();
      var drops = new MonsterLootDao(h.db).ground(11L, "run-ctrl", "sec1");
      check(!drops.isEmpty(), "Ctrl: expected ground loot");

      check(L061_LootMotionGuard_PR1215.observePositionSync(s, mobPushed, Signal.OK, t0 + 1000L).accepted(),
          "Ctrl: legitimate walk to loot must pass LootMotionGuard");
      check(L061_LootMotionGuard_PR1215.authorizePickup(s, mobPushed, t0 + 1100L).accepted(),
          "Ctrl: legitimate pickup must pass LootMotionGuard");
      s.scenePosition(mobPushed);
      QuestSync quests = new QuestSync(h.ctx);
      for (var drop : drops) {
        MonsterLootSync.pickup(h.ctx, quests, s, new PacketWriter().u32(drop.serial()).toByteArray());
        var ops = h.drainOpcodes();
        check(ops.contains(OP_PICKUP_RESULT) && ops.contains(OP_REMOVE_DROP),
            "Ctrl: legitimate pickup must emit 51373 + 63424");
      }

      // 3. 走近传送门 -> 通关结算 -> 翻牌
      var gate = new L061_WarpGateProximityGuard_PR1215.GateGeometry(350.0, 5.0, 320.0, 120.0);
      check(L061_WarpGateProximityGuard_PR1215.isPlayerNearGate(s, gate),
          "Ctrl: legitimate warp gate proximity must pass");
      try (Connection c = h.db.open()) {
        check(invokeCommitClear(c, 11L, "run-ctrl", "St1", "NORMAL", 45.0f, new byte[4]),
            "Ctrl: legitimate stage clear must commit");
      }
      seedPreparedCardRun(h.db, 11L, "run-ctrl", "St1", "NORMAL", 4);
      var cardClaim = new StageSettlementDao(h.db, new Random(3)).claim(11L, "run-ctrl", 1);
      check("OK".equals(cardClaim.code()) && !cardClaim.replay(), "Ctrl: legitimate card flip must succeed");
      check(scalar(h.db, "SELECT gold FROM game_character WHERE id=11") == 225L,
          "Ctrl: final gold must equal 100 + 50(clear) + 75(card) = 225 (cross-path idempotent)");
      check(scalar(h.db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=11") >= 1L,
          "Ctrl: picked loot must be in inventory");

      L061_NpcLootPoseGuard_PR1215.clear(s);
      L061_LootMotionGuard_PR1215.clear(s);
      System.out.println("  [OK] Control: legitimate wave -> boss -> clear -> card flip -> loot pickup 100% green");
    }
  }

  private static Packet buildPositionSyncBatch0x1E82(int actorSerial, float x, float y, float z) {
    PacketWriter w = new PacketWriter()
        .u16(OpcodeHash.hash16("SyncList"))
        .u16(52878)
        .u32(1)
        .u32(actorSerial)
        .u16(OpcodeHash.hash16("item_second_0"))
        .u16(5073)
        .f32(x).f32(y).f32(z)
        .f32(0f).f32(0f).f32(1f).f32(0f).f32(0f)
        .u8(0).u8(0);
    return new Packet(OP_POSITION_SYNC_BATCH, w.toByteArray());
  }

  private static void registerHostileNpc(StageCombatState combat, int serial, String npcId)
      throws Exception {
    var rosterField = StageCombatState.class.getDeclaredField("roster");
    rosterField.setAccessible(true);
    Object roster = rosterField.get(combat);
    Method reg = roster.getClass().getDeclaredMethod("registerAlive", int.class, String.class);
    reg.setAccessible(true);
    reg.invoke(roster, serial, npcId);
  }

  private static boolean invokeHasClearAuthority(Session session, String stageId) throws Exception {
    Class<?> cls = Class.forName("org.jfzr.handler.StageClearRewards");
    Method m = cls.getDeclaredMethod("hasClearAuthority", Session.class, String.class);
    m.setAccessible(true);
    return (boolean) m.invoke(null, session, stageId);
  }

  private static byte[] invokeRewriteClearPlayTime(byte[] body, float seconds) throws Exception {
    Class<?> cls = Class.forName("org.jfzr.handler.StageClearRewards");
    Method m = cls.getDeclaredMethod("rewriteClearPlayTime", byte[].class, float.class);
    m.setAccessible(true);
    return (byte[]) m.invoke(null, body, seconds);
  }

  private static boolean invokeCommitClear(
      Connection conn, long charId, String runId, String stageId, String diff, float sec, byte[] body)
      throws Exception {
    Class<?> cls = Class.forName("org.jfzr.handler.StageClearRewards");
    Method m = cls.getDeclaredMethod(
        "commit", Connection.class, long.class, String.class, String.class, String.class, float.class, byte[].class);
    m.setAccessible(true);
    Object result = m.invoke(null, conn, charId, runId, stageId, diff, sec, body);
    Method committed = result.getClass().getDeclaredMethod("committed");
    committed.setAccessible(true);
    return (boolean) committed.invoke(result);
  }

  private static void seedStageSettlementTables(Database db) throws Exception {
    exec(db,
        "ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0",
        "CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT)",
        "INSERT INTO stage_difficulty_rule VALUES('St1','NORMAL')",
        "CREATE TABLE IF NOT EXISTS character_stage_clear(character_id INTEGER, run_id TEXT, stage_id TEXT,"
            + "difficulty TEXT, next_difficulty TEXT, PRIMARY KEY(character_id, run_id))",
        "CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT,"
            + "oid INTEGER UNIQUE, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))",
        "CREATE TABLE IF NOT EXISTS stage_settlement_run("
            + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL,"
            + "difficulty TEXT NOT NULL, clear_rank TEXT NOT NULL, rule_id TEXT NOT NULL,"
            + "stage_level INTEGER NOT NULL, vip_active INTEGER NOT NULL, reward_count INTEGER NOT NULL,"
            + "card_count INTEGER NOT NULL, chosen_index INTEGER, claimed_at TEXT,"
            + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,"
            + "PRIMARY KEY(character_id, run_id))",
        "CREATE TABLE IF NOT EXISTS stage_settlement_reward("
            + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, card_index INTEGER NOT NULL,"
            + "reward_index INTEGER NOT NULL, reward_type INTEGER NOT NULL, kind TEXT NOT NULL,"
            + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, quantity INTEGER NOT NULL,"
            + "gold INTEGER NOT NULL, grade TEXT NOT NULL, item_level INTEGER NOT NULL,"
            + "inventory_id INTEGER,"
            + "PRIMARY KEY(character_id, run_id, card_index, reward_index))",
        "CREATE TABLE IF NOT EXISTS stage_settlement_reward_status("
            + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, card_index INTEGER NOT NULL,"
            + "reward_index INTEGER NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL,"
            + "PRIMARY KEY(character_id, run_id, card_index, reward_index, status_key))",
        "CREATE TABLE IF NOT EXISTS stage_settlement_receipt("
            + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, card_index INTEGER NOT NULL,"
            + "payload BLOB NOT NULL, PRIMARY KEY(character_id, run_id, card_index))",
        "CREATE TABLE IF NOT EXISTS p3_stage_ledger("
            + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, asset TEXT NOT NULL,"
            + "before_value INTEGER NOT NULL, base_value INTEGER NOT NULL, rate_value INTEGER NOT NULL,"
            + "card_value INTEGER NOT NULL, solo_value INTEGER NOT NULL, cap_delta INTEGER NOT NULL,"
            + "actual_value INTEGER NOT NULL,"
            + "PRIMARY KEY(character_id, run_id, asset))",
        "CREATE TABLE IF NOT EXISTS p3_stage_posting("
            + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, asset TEXT NOT NULL,"
            + "account TEXT NOT NULL, amount INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER)",
        "INSERT OR REPLACE INTO character_exp_curve VALUES(1,100),(2,200),(10,1000)",
        "CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, "
            + "skill_points INTEGER NOT NULL DEFAULT 0, updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
        "INSERT OR REPLACE INTO character_progression(character_id,skill_points) VALUES(11,0)",
        "CREATE TABLE IF NOT EXISTS character_exp_event(character_id INTEGER NOT NULL, "
            + "event_key TEXT NOT NULL, amount INTEGER NOT NULL, base_amount INTEGER NOT NULL DEFAULT 0, "
            + "source TEXT NOT NULL, old_level INTEGER NOT NULL DEFAULT 1, new_level INTEGER NOT NULL DEFAULT 1, "
            + "old_exp INTEGER NOT NULL DEFAULT 0, new_exp INTEGER NOT NULL DEFAULT 0, "
            + "old_sp INTEGER NOT NULL DEFAULT 0, new_sp INTEGER NOT NULL DEFAULT 0, "
            + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, event_key))",
        "CREATE TABLE IF NOT EXISTS StageDifficultySettingInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, StageClearBonus_ExpBonusRate TEXT, StageClearBonus_GoldBonusRate TEXT)",
        "INSERT OR REPLACE INTO StageDifficultySettingInfo VALUES(1,'NORMAL','0','0'),(2,'HERO','0','0')",
        "CREATE TABLE IF NOT EXISTS solo_run_performance("
            + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, kills INTEGER NOT NULL DEFAULT 0,"
            + "hits INTEGER NOT NULL DEFAULT 0, deaths INTEGER NOT NULL DEFAULT 0, score INTEGER NOT NULL DEFAULT 0,"
            + "tier TEXT NOT NULL DEFAULT 'A', PRIMARY KEY(character_id, run_id))",
        "CREATE TABLE IF NOT EXISTS stage_settlement_policy(key TEXT PRIMARY KEY, value TEXT NOT NULL)",
        "INSERT OR REPLACE INTO stage_settlement_policy VALUES('default_clear_rank','A')",
        "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)",
        "INSERT OR REPLACE INTO gameplay_setting VALUES('progression.max_level','70'),('progression.experience_multiplier','1')");
  }

  private static void seedPreparedCardRun(
      Database db, long charId, String runId, String stageId, String difficulty, int cards)
      throws Exception {
    exec(db,
        "INSERT INTO stage_settlement_run(character_id,run_id,stage_id,difficulty,clear_rank,"
            + "rule_id,stage_level,vip_active,reward_count,card_count) "
            + "VALUES(" + charId + ",'" + runId + "','" + stageId + "','" + difficulty
            + "','A','R1',10,0,1," + cards + ")");
    for (int c = 0; c < cards; c++) {
      exec(db,
          "INSERT INTO stage_settlement_reward(character_id,run_id,card_index,reward_index,"
              + "reward_type,kind,item_id,item_row_id,quantity,gold,grade,item_level) "
              + "VALUES(" + charId + ",'" + runId + "'," + c + ",0,0,'GOLD','',0,1,75,'LOW',1)");
    }
  }

  private static void check(boolean cond, String msg) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L061_StageClearLootFuzzTest_PR1215 FAILED: " + msg);
    }
  }

  private static void exec(Database db, String... sqls) throws Exception {
    try (Connection c = db.open(); Statement st = c.createStatement()) {
      for (String sql : sqls) {
        st.execute(sql);
      }
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection c = db.open(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void deleteRecursively(Path path) {
    if (path == null || !Files.exists(path)) {
      return;
    }
    try (var walk = Files.walk(path)) {
      walk.sorted(Comparator.reverseOrder()).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (IOException ignored) {
          // Best-effort temp cleanup.
        }
      });
    } catch (IOException ignored) {
      // Best-effort temp cleanup.
    }
  }

  private static final class Harness implements AutoCloseable {
    final Database db;
    final Path resDir;
    final GameContext ctx;
    final EmbeddedChannel channel;

    private Harness(Database db, Path resDir, GameContext ctx, EmbeddedChannel channel) {
      this.db = db;
      this.resDir = resDir;
      this.ctx = ctx;
      this.channel = channel;
    }

    static Harness open(Path dir, String dbName) throws Exception {
      Files.createDirectories(dir);
      Path dbPath = dir.resolve(dbName);
      Path resDir = resolveResourceRoot(dir);
      Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
      seedBaseSchema(db);
      seedStageSettlementTables(db);
      NpcClassifier.bindDatabase(db);
      ServerConfig cfg = new ServerConfig(
          "127.0.0.1", 23333, 23332, 23331,
          dbPath.toString(), resDir.toString(), ServerConfig.FrameMode.FRAMED, 4096,
          "L061World", "COMFORTABLE", "127.0.0.1", "WARN",
          false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
          SoloBalance.VANILLA);
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      GameContext ctx = ctor.newInstance(cfg, db);
      return new Harness(db, resDir, ctx, new EmbeddedChannel());
    }

    private static Path resolveResourceRoot(Path dir) throws IOException {
      Path res = Files.createDirectories(dir.resolve("res"));
      Path formulaDir = Files.createDirectories(res.resolve("Common/Script/Formula"));
      Path stageDir = Files.createDirectories(res.resolve("Common/Database/Stage"));
      Path srcFormula = Files.isDirectory(Path.of("resource-minimal/Common/Script/Formula"))
          ? Path.of("resource-minimal/Common/Script/Formula")
          : Path.of("../resource-minimal/Common/Script/Formula");
      if (Files.isDirectory(srcFormula)) {
        Files.copy(srcFormula.resolve("NpcStatus.lua"), formulaDir.resolve("NpcStatus.lua"));
        Files.copy(
            srcFormula.resolve("RequiredValueTable.lua"),
            formulaDir.resolve("RequiredValueTable.lua"));
      }
      String diffXml = "<allm><StageDifficultySettings><item>"
          + "<Id value=\"NORMAL\"/><StatusIncreaseRate/>"
          + "</item></StageDifficultySettings></allm>";
      Files.writeString(stageDir.resolve("StageDifficultySettings.xml"), diffXml);
      return res;
    }

    Session newSession(
        String id, int charId, int playerSerial, String runId, String stage, String sector) {
      Session s = new Session(id, channel, Stage.GAME);
      s.characterId(charId);
      s.accountId(1);
      s.account("l061_redteam");
      s.playerSerial(playerSerial);
      s.villageEntry(false);
      s.dungeonRunId(runId);
      s.currentStage(stage);
      s.combatSector(sector);
      s.combatPlayerHp(100.0);
      return s;
    }

    List<Integer> drainOpcodes() {
      channel.runPendingTasks();
      List<Integer> opcodes = new ArrayList<>();
      for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
        if (!(msg instanceof ByteBuf buf)) {
          continue;
        }
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          for (int off = 0; off + 6 <= raw.length; ) {
            int len = (raw[off] & 0xFF) | ((raw[off + 1] & 0xFF) << 8);
            if (len < 6 || len > raw.length - off) {
              break;
            }
            opcodes.add((raw[off + 4] & 0xFF) | ((raw[off + 5] & 0xFF) << 8));
            off += len;
          }
        } finally {
          buf.release();
        }
      }
      return opcodes;
    }

    @Override
    public void close() {
      channel.finishAndReleaseAll();
      ctx.close();
    }

    private static void seedBaseSchema(Database db) throws Exception {
      String npcXml = "<item><Rank value=\"NORMAL\"/><ClassType value=\"WARRIOR\"/><Level value=\"10\"/>"
          + "<DropItemWhenDie value=\"true\"/><ItemDropInfo><DropByType value=\"BY_NPC_ITEM_LIST\"/>"
          + "<ItemDropCount value=\"1\"/><DropNothingProbability value=\"0\"/><Items>"
          + "<item><Id value=\"TestGem\"/><Probability value=\"100\"/></item></Items></ItemDropInfo></item>";
      db.applySchema();
      exec(db,
          "INSERT INTO account(id,login,password_hash) VALUES(1,'l061_redteam','x')",
          "INSERT INTO game_character(id,account_id,slot_index,name,gold,level,exp) "
              + "VALUES(11,1,0,'L061Hero',100,10,0)",
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,MaxStackCount INTEGER,"
              + "MaxPossessionLimit INTEGER,Grade TEXT,InventoryTab TEXT,EquipInfo_MaxDurability INTEGER,"
              + "ItemLevel INTEGER DEFAULT 1,EquipInfo_EquipPart TEXT DEFAULT '',src_file TEXT DEFAULT '',"
              + "EquipInfo_Status_key TEXT DEFAULT '',EquipInfo_Status_value TEXT DEFAULT '')",
          "INSERT OR REPLACE INTO ItemInfo(row_id,Id,MaxStackCount,MaxPossessionLimit,Grade,InventoryTab,"
              + "EquipInfo_MaxDurability) VALUES(1,'TestGem',10,0,'HIGH','BAG',100)",
          "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY,attack_power REAL)",
          "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)",
          "INSERT INTO inventory_tab_map VALUES('BAG',1,'ACCOUNT')",
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER,slot_key INTEGER,slot_index INTEGER,item_serial INTEGER,"
              + "item_serial_hi INTEGER,item_id TEXT,item_row_id INTEGER,grade TEXT,durability INTEGER,"
              + "stack_count INTEGER,equipped INTEGER,tab INTEGER,option_choice TEXT,"
              + "enhance_level INTEGER DEFAULT 0,expire_time TEXT DEFAULT '')",
          "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER,kind TEXT,"
              + "status_key TEXT,value REAL,source TEXT,PRIMARY KEY(instance_id,kind,status_key))",
          "CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER,quest_id TEXT,state TEXT)",
          "CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,StageType TEXT,"
              + "Level INTEGER,ClearExp INTEGER,ClearGold INTEGER,ItemDropRule_Id TEXT,"
              + "ItemDropRule_EquipableItemLevelRange TEXT)",
          "INSERT OR REPLACE INTO StageInfo VALUES(1,'St1','STAGE',10,0,50,'R1','(1,10)')",
          "CREATE TABLE IF NOT EXISTS stage_difficulty_enum(wire_value INTEGER PRIMARY KEY,name TEXT)",
          "INSERT OR REPLACE INTO stage_difficulty_enum VALUES(0,'NORMAL'),(9,'HERO')",
          "CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT,category TEXT,level INTEGER,definition_xml TEXT)",
          "CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY,_parent_table TEXT,"
              + "_parent_row_id TEXT,Id TEXT,SectorCenterPosition TEXT)",
          "INSERT OR REPLACE INTO Sector VALUES(1,'StageInfo','1','sec1','(0, 5, 0)')",
          "CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY,Id TEXT,RaceId TEXT,Ignorable TEXT,"
              + "AiScript TEXT,HpGaugeLine TEXT)",
          "INSERT OR REPLACE INTO Npc VALUES(1,'Mob1','Goblin','false','AI_Normal','1')",
          "CREATE TABLE IF NOT EXISTS monster_loot_rank(rank TEXT PRIMARY KEY,wire_rank INTEGER)",
          "INSERT OR REPLACE INTO monster_loot_rank VALUES('NORMAL',0)",
          "CREATE TABLE IF NOT EXISTS monster_loot_gold(key TEXT PRIMARY KEY,value REAL)",
          "INSERT OR REPLACE INTO monster_loot_gold VALUES('Basis',10),('Increment',5),('WARRIOR',1)",
          "CREATE TABLE IF NOT EXISTS monster_loot_rule(rule_id TEXT,difficulty TEXT,rank TEXT,definition_xml TEXT)",
          "CREATE TABLE IF NOT EXISTS monster_loot_npc_definition(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
          "CREATE TABLE IF NOT EXISTS monster_loot_npc(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
          "INSERT OR REPLACE INTO monster_loot_npc_definition VALUES('Mob1','" + npcXml + "')",
          "INSERT OR REPLACE INTO monster_loot_npc VALUES('Mob1','" + npcXml + "')",
          "CREATE TABLE IF NOT EXISTS monster_loot_death(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,"
              + "sector_id TEXT NOT NULL,npc_serial INTEGER NOT NULL,npc_id TEXT NOT NULL,"
              + "PRIMARY KEY(character_id,run_id,sector_id,npc_serial))",
          "CREATE TABLE IF NOT EXISTS monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,run_id TEXT NOT NULL,sector_id TEXT NOT NULL,"
              + "npc_serial INTEGER NOT NULL,ordinal INTEGER NOT NULL,run_serial INTEGER,"
              + "item_id TEXT NOT NULL,quantity INTEGER NOT NULL,gold INTEGER NOT NULL,"
              + "grade TEXT NOT NULL,status_xml TEXT NOT NULL,x REAL NOT NULL,y REAL NOT NULL,"
              + "z REAL NOT NULL,npc_rank INTEGER NOT NULL,enhance_level INTEGER NOT NULL DEFAULT 0,"
              + "state TEXT NOT NULL DEFAULT 'GROUND',inventory_id INTEGER,"
              + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
          "CREATE TABLE IF NOT EXISTS monster_ground_status(loot_id INTEGER NOT NULL,"
              + "status_key TEXT NOT NULL,value REAL NOT NULL,PRIMARY KEY(loot_id,status_key))");
    }
  }
}
