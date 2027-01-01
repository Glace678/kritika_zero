/* 【模块职责】验证世界领主预创建不误杀、事务内重叠窗拦截、历史过期窗拒绝及单人/小样本百分位首档奖励。
 * 【上游入口与下游输出】独立命令行回归入口，使用临时 SQLite 库调用 WorldBossService 与 WorldBossCatalog。
 * 【线程模型与不变量】单线程隔离临时库并自动清理；任意时间窗至多一个 ACTIVE 实例，第 1 名恒为百分位 1。
 * 【安全修改指南（供人类与轻量 AI 阅读）】全部用例使用显式模拟时钟 now，禁止依赖系统墙钟或修改生产库。
 */

package org.jfzr.world.zenithboss;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;

public final class WorldBossLifecycleRegression {
  private WorldBossLifecycleRegression() {}

  public static void main(String[] args) throws Exception {
    verifyFuturePrecreateDoesNotExpireOrShadow();
    verifyOverlappingWindowRejected();
    verifyExpiredWindowRejected();
    verifySoloAndSmallSamplePercentiles();
    verifyPrecreateDoesNotShadowUnclaimedReward();
    verifyFinishedClaimableWithFuturePrecreate();
    verifyConflictingSameStartWindowRejected();
    System.out.println("PASS WorldBossLifecycleRegression: all 5 cases verified");
  }

  private static void verifyFuturePrecreateDoesNotExpireOrShadow() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-lifecycle-precreate-");
    try (Database db = openTempDb(tmpDir)) {
      Instant t0 = Instant.parse("2026-12-22T10:00:00Z");
      Instant tNow = t0.plusSeconds(15 * 60L);
      var instA = WorldBossService.spawnInstance(
          db, 0, 1, "StageA", "NpcA", 1000L, t0, t0.plusSeconds(30 * 60L), t0);
      var idempotentA = WorldBossService.spawnInstance(
          db, 0, 1, "StageA", "NpcA", 1000L, t0, t0.plusSeconds(30 * 60L), tNow);
      check(idempotentA.instanceId() == instA.instanceId(), "same window idempotent re-entry");

      var instB = WorldBossService.spawnInstance(
          db, 0, 1, "StageB", "NpcB", 1000L,
          t0.plusSeconds(60 * 60L), t0.plusSeconds(90 * 60L), tNow);
      check(instB.instanceId() != instA.instanceId(), "non-overlapping future instance created");

      try (Connection conn = db.open()) {
        var reloadedA = WorldBossService.findById(conn, instA.instanceId()).orElseThrow();
        check("ACTIVE".equals(reloadedA.status()), "active battle A must not be expired by precreate B");
        var latest = WorldBossService.latestInstance(conn, tNow).orElseThrow();
        check(latest.instanceId() == instA.instanceId(),
            "latestInstance at t0+15min must return running battle A, not future B");
      }

      var dmg = WorldBossService.recordDamage(
          db, instA.instanceId(), 101L, "HeroA", 0L, 1, 200L, tNow);
      check(dmg.applied() && "ACTIVE".equals(dmg.status()) && dmg.remainingHp() == 800L,
          "running battle A accepts damage after future precreate");
      System.out.println("Case 1 (future precreate preserves active & no shadowing): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyOverlappingWindowRejected() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-lifecycle-overlap-");
    try (Database db = openTempDb(tmpDir)) {
      Instant t0 = Instant.parse("2026-12-22T10:00:00Z");
      Instant tEnd = t0.plusSeconds(30 * 60L);
      Instant tNow = t0.plusSeconds(10 * 60L);
      WorldBossService.spawnInstance(db, 0, 1, "StageA", "NpcA", 1000L, t0, tEnd, t0);

      expectIllegalState(() -> WorldBossService.spawnInstance(
          db, 1, 1, "StageDiffBoss", "NpcB", 1000L, t0, tEnd, tNow),
          "different bossIndex on same active window must fail");
      expectIllegalState(() -> WorldBossService.spawnInstance(
          db, 0, 1, "StageShifted", "NpcA", 1000L,
          t0.plusSeconds(1L), t0.plusSeconds(31 * 60L), tNow),
          "1s shifted overlapping window must fail");

      try (Connection conn = db.open();
          var st = conn.createStatement();
          var rs = st.executeQuery("SELECT count(*) FROM wb_instances WHERE status='ACTIVE'")) {
        check(rs.next() && rs.getInt(1) == 1, "only 1 ACTIVE instance must exist");
      }

      // Also verify spawnForWindow rejects different bossIndex in same scheduled active window.
      WorldBossCatalog schedCatalog = buildPercentileCatalog(
          "<item><ConditionRange value='(0,100)'/><RewardId value='Pct100'/></item>");
      Instant satNow = Instant.parse("2026-12-26T13:46:00Z"); // Saturday 21:46 +08:00
      var winInst = WorldBossService.spawnForWindow(db, schedCatalog, satNow, 0, 1).orElseThrow();
      var winSame = WorldBossService.spawnForWindow(db, schedCatalog, satNow, 0, 1).orElseThrow();
      check(winSame.instanceId() == winInst.instanceId(), "spawnForWindow idempotent re-entry");
      expectIllegalState(() -> WorldBossService.spawnForWindow(db, schedCatalog, satNow, 1, 1),
          "spawnForWindow different bossIndex on same active window must fail");
      System.out.println("Case 2 (overlapping active window rejected): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyExpiredWindowRejected() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-lifecycle-expired-");
    try (Database db = openTempDb(tmpDir)) {
      Instant t0 = Instant.parse("2026-12-22T10:00:00Z");
      Instant tEnd = t0.plusSeconds(30 * 60L);
      expectIllegalArgument(() -> WorldBossService.spawnInstance(
          db, 0, 1, "StagePast", "NpcPast", 1000L, t0, tEnd, t0.plusSeconds(40 * 60L)),
          "expired historical window (now > ends) must be rejected");
      expectIllegalArgument(() -> WorldBossService.spawnInstance(
          db, 0, 1, "StageEq", "NpcEq", 1000L, t0, tEnd, tEnd),
          "boundary window (now == ends) must be rejected");
      try (Connection conn = db.open()) {
        check(!WorldBossService.hasSchema(conn), "rejected spawn must not write schema or rows");
      }
      System.out.println("Case 3 (expired historical window rejected): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifySoloAndSmallSamplePercentiles() throws Exception {
    WorldBossCatalog threeBandCatalog = buildPercentileCatalog(
        "<item><ConditionRange value='(0,10)'/><RewardId value='Pct10'/></item>"
            + "<item><ConditionRange value='(11,50)'/><RewardId value='Pct50'/></item>"
            + "<item><ConditionRange value='(51,100)'/><RewardId value='Pct100'/></item>");
    WorldBossCatalog twoBandCatalog = buildPercentileCatalog(
        "<item><ConditionRange value='(0,50)'/><RewardId value='Pct50'/></item>"
            + "<item><ConditionRange value='(51,100)'/><RewardId value='Pct100'/></item>");

    Path tmpDir = Files.createTempDirectory("wb-lifecycle-pct-");
    try (Database db = openTempDb(tmpDir)) {
      seedRewardInventoryCatalog(db);
      Instant t0 = Instant.parse("2026-12-22T10:00:00Z");

      // N=1, rank=1 -> percentile=1 -> hits (0,10)
      var solo = WorldBossService.spawnInstance(db, 0, 1, "S1", "N1", 1000L, t0, t0.plusSeconds(300), t0);
      WorldBossService.recordDamage(db, solo.instanceId(), 101L, "Solo", 0L, 1, 1000L, t0.plusSeconds(10));
      var soloClaim = WorldBossService.claimReward(db, solo.instanceId(), 101L, threeBandCatalog, t0.plusSeconds(20));
      check(soloClaim.claimed() && hasItem(soloClaim.items(), "Item_Pct10")
          && !hasItem(soloClaim.items(), "Item_Pct100"),
          "N=1 rank=1 must hit (0,10) top tier, got: " + soloClaim.items());

      // N=5, rank=1 -> percentile=1 -> hits (0,10)
      Instant t1 = t0.plusSeconds(600);
      var five = WorldBossService.spawnInstance(db, 0, 1, "S5", "N5", 1000L, t1, t1.plusSeconds(300), t1);
      WorldBossService.recordDamage(db, five.instanceId(), 201L, "P1", 0L, 1, 500L, t1.plusSeconds(10));
      WorldBossService.recordDamage(db, five.instanceId(), 202L, "P2", 0L, 1, 200L, t1.plusSeconds(11));
      WorldBossService.recordDamage(db, five.instanceId(), 203L, "P3", 0L, 1, 150L, t1.plusSeconds(12));
      WorldBossService.recordDamage(db, five.instanceId(), 204L, "P4", 0L, 1, 100L, t1.plusSeconds(13));
      WorldBossService.recordDamage(db, five.instanceId(), 205L, "P5", 0L, 1, 50L, t1.plusSeconds(14));
      var topFiveClaim = WorldBossService.claimReward(db, five.instanceId(), 201L, threeBandCatalog, t1.plusSeconds(20));
      check(topFiveClaim.claimed() && topFiveClaim.rank() == 1 && hasItem(topFiveClaim.items(), "Item_Pct10"),
          "N=5 rank=1 must hit (0,10) top tier, got: " + topFiveClaim.items());

      // N=2: rank=1 -> 1 -> (0,50); rank=2 -> 51 -> (51,100)
      Instant t2 = t0.plusSeconds(1200);
      var duo = WorldBossService.spawnInstance(db, 0, 1, "S2", "N2", 1000L, t2, t2.plusSeconds(300), t2);
      WorldBossService.recordDamage(db, duo.instanceId(), 301L, "D1", 0L, 1, 600L, t2.plusSeconds(10));
      WorldBossService.recordDamage(db, duo.instanceId(), 302L, "D2", 0L, 1, 400L, t2.plusSeconds(11));
      var duoRank1 = WorldBossService.claimReward(db, duo.instanceId(), 301L, twoBandCatalog, t2.plusSeconds(20));
      var duoRank2 = WorldBossService.claimReward(db, duo.instanceId(), 302L, twoBandCatalog, t2.plusSeconds(20));
      check(duoRank1.claimed() && hasItem(duoRank1.items(), "Item_Pct50")
          && !hasItem(duoRank1.items(), "Item_Pct100"),
          "N=2 rank=1 must hit (0,50), got: " + duoRank1.items());
      check(duoRank2.claimed() && hasItem(duoRank2.items(), "Item_Pct100")
          && !hasItem(duoRank2.items(), "Item_Pct50"),
          "N=2 rank=2 must hit (51,100), got: " + duoRank2.items());

      System.out.println("Case 4 (solo and small-sample percentile tiers): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private record RewardView(
      int result, long bossHp, int bossLevel, int points, int receivable, int claimed) {}

  private static RewardView decodeReward(Packet packet) {
    check(packet.opcode() == 0x9ED3 && packet.body().length == 18,
        "unexpected reward packet opcode/length");
    ByteBuffer buf = ByteBuffer.wrap(packet.body()).order(ByteOrder.LITTLE_ENDIAN);
    return new RewardView(
        buf.getInt(),
        Integer.toUnsignedLong(buf.getInt()),
        buf.getInt(),
        buf.getInt(),
        Byte.toUnsignedInt(buf.get()),
        Byte.toUnsignedInt(buf.get()));
  }

  private static void verifyPrecreateDoesNotShadowUnclaimedReward() throws Exception {
    WorldBossCatalog catalog = buildPercentileCatalog(
        "<item><ConditionRange value='(0,100)'/><RewardId value='Pct100'/></item>");
    verifyKilledUnclaimedSurvivesPrecreate(catalog);
    verifyOverdueActiveUnclaimedSurvivesPrecreate(catalog);
    System.out.println("Case 5 (precreate does not shadow unclaimed reward): PASS");
  }

  private static void verifyKilledUnclaimedSurvivesPrecreate(WorldBossCatalog catalog)
      throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-lifecycle-unclaimed-killed-");
    try (Database db = openTempDb(tmpDir)) {
      Instant t0 = Instant.parse("2026-12-22T10:00:00Z");
      RewardView empty = decodeReward(WorldBossQueries.rewardPacket(db, 101L, t0));
      check(empty.bossHp() == 0L && empty.points() == 0 && empty.receivable() == 0 && empty.claimed() == 0,
          "empty DB rewardPacket must return empty view, got: " + empty);
      try (Connection conn = db.open()) {
        check(!WorldBossService.hasSchema(conn), "empty DB rewardPacket must not create schema");
      }
      seedRewardInventoryCatalog(db);
      Instant tKill = t0.plusSeconds(60L);
      Instant tQuery = t0.plusSeconds(120L);
      var inst1 = WorldBossService.spawnInstance(
          db, 0, 1, "Stage1", "Npc1", 1000L, t0, t0.plusSeconds(1800L), t0);
      var kill = WorldBossService.recordDamage(
          db, inst1.instanceId(), 101L, "Solo", 0L, 1, 1000L, tKill);
      check(kill.killedNow(), "instance 1 must be killed");

      var inst2 = WorldBossService.spawnInstance(
          db, 0, 1, "Stage2", "Npc2", 1000L,
          t0.plusSeconds(3600L), t0.plusSeconds(5400L), tQuery);
      check(inst2.instanceId() > inst1.instanceId(), "future instance 2 created");

      RewardView beforeClaim = decodeReward(WorldBossQueries.rewardPacket(db, 101L, tQuery));
      check(beforeClaim.result() == 0 && beforeClaim.bossHp() == 0L && beforeClaim.points() == 1000
          && beforeClaim.receivable() == 1 && beforeClaim.claimed() == 0,
          "killed unclaimed reward must not be shadowed by future precreate, got: " + beforeClaim);

      RewardView bystander = decodeReward(WorldBossQueries.rewardPacket(db, 201L, tQuery));
      check(bystander.bossHp() == 0L && bystander.points() == 0
          && bystander.receivable() == 0 && bystander.claimed() == 0,
          "non-participant before inst2.windowStart sees finished inst1, got: " + bystander);

      RewardView zeroChar = decodeReward(WorldBossQueries.rewardPacket(db, 0L, tQuery));
      check(zeroChar.bossHp() == 0L && zeroChar.points() == 0
          && zeroChar.receivable() == 0 && zeroChar.claimed() == 0,
          "characterId=0 before inst2.windowStart falls back to finished inst1, got: " + zeroChar);

      var claim = WorldBossService.claimReward(db, inst1.instanceId(), 101L, catalog, tQuery);
      check(claim.claimed(), "instance 1 reward claim must succeed");

      RewardView afterClaim = decodeReward(WorldBossQueries.rewardPacket(db, 101L, tQuery));
      check(afterClaim.bossHp() == 0L && afterClaim.points() == 1000
          && afterClaim.receivable() == 0 && afterClaim.claimed() == 1,
          "after claim before inst2.windowStart, rewardPacket reflects claimed inst1, got: "
              + afterClaim);
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyOverdueActiveUnclaimedSurvivesPrecreate(WorldBossCatalog catalog)
      throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-lifecycle-unclaimed-overdue-");
    try (Database db = openTempDb(tmpDir)) {
      seedRewardInventoryCatalog(db);
      Instant t0 = Instant.parse("2026-12-22T10:00:00Z");
      Instant tHit = t0.plusSeconds(300L);
      Instant tPrecreate = t0.plusSeconds(600L);
      Instant tAfterEnd = t0.plusSeconds(2100L);
      var inst1 = WorldBossService.spawnInstance(
          db, 0, 1, "Stage1", "Npc1", 1000L, t0, t0.plusSeconds(1800L), t0);
      var hit = WorldBossService.recordDamage(
          db, inst1.instanceId(), 101L, "Solo", 0L, 1, 300L, tHit);
      check(hit.applied() && "ACTIVE".equals(hit.status()), "partial damage keeps instance 1 ACTIVE");

      WorldBossService.spawnInstance(
          db, 0, 1, "Stage2", "Npc2", 1000L,
          t0.plusSeconds(3600L), t0.plusSeconds(5400L), tPrecreate);

      try (Connection conn = db.open()) {
        var reloaded = WorldBossService.findById(conn, inst1.instanceId()).orElseThrow();
        check("ACTIVE".equals(reloaded.status()),
            "instance 1 must still be ACTIVE in DB before overdue query");
      }

      RewardView overdue = decodeReward(WorldBossQueries.rewardPacket(db, 101L, tAfterEnd));
      check(overdue.bossHp() == 7_000L && overdue.points() == 500
          && overdue.receivable() == 1 && overdue.claimed() == 0,
          "overdue ACTIVE unclaimed reward must be surfaced with basis-point BossHp, got: "
              + overdue);

      var claim = WorldBossService.claimReward(db, inst1.instanceId(), 101L, catalog, tAfterEnd);
      check(claim.claimed(), "overdue ACTIVE instance 1 reward claim must succeed");

      RewardView afterClaim = decodeReward(WorldBossQueries.rewardPacket(db, 101L, tAfterEnd));
      check(afterClaim.bossHp() == 7_000L && afterClaim.points() == 500
          && afterClaim.receivable() == 0 && afterClaim.claimed() == 1,
          "after claiming overdue inst1 before inst2.windowStart, rewardPacket reflects claimed inst1, got: "
              + afterClaim);
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyFinishedClaimableWithFuturePrecreate() throws Exception {
    WorldBossCatalog catalog = buildPercentileCatalog(
        "<item><ConditionRange value='(0,100)'/><RewardId value='Pct100'/></item>");
    Path tmpDir = Files.createTempDirectory("wb-lifecycle-future-claim-");
    try (Database db = openTempDb(tmpDir)) {
      seedRewardInventoryCatalog(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Instant t0 = Instant.parse("2026-12-23T10:00:00Z");
      Instant aEnd = t0.plusSeconds(300);
      Instant bStart = t0.plusSeconds(3600);
      Instant bEnd = bStart.plusSeconds(300);

      // Period A killed by 101, contributor 201 also dealt damage.
      var instA = WorldBossService.spawnInstance(db, 0, 1, "StageA", "NpcA", 1000L, t0, aEnd, t0);
      WorldBossService.recordDamage(db, instA.instanceId(), 101L, "Solo", 0L, 1, 600L, t0.plusSeconds(10));
      WorldBossService.recordDamage(db, instA.instanceId(), 201L, "P1", 0L, 1, 400L, t0.plusSeconds(20));

      // Pre-create future Period B while now is still before B.windowStart.
      Instant beforeB = t0.plusSeconds(60);
      var instB = WorldBossService.spawnInstance(db, 0, 1, "StageB", "NpcB", 1000L, bStart, bEnd, beforeB);
      check(instB.effectiveStatus(beforeB).equals("SCHEDULED") && !instB.claimableAt(beforeB),
          "future instance B must report effectiveStatus=SCHEDULED and claimableAt=false");

      try (Connection conn = db.open()) {
        var latestBefore = WorldBossService.latestInstance(conn, beforeB).orElseThrow();
        check(latestBefore.instanceId() == instA.instanceId(),
            "before B.windowStart, latestInstance must return finished A, not future B");
      }

      Packet rewBefore = WorldBossQueries.rewardPacket(db, 101L, beforeB);
      check(rewBefore.body()[16] == 1 && rewBefore.body()[17] == 0,
          "0x4BB9 before B.windowStart must report IsReceivable=1 for period A");

      Map<String, Object> claimOv = new LinkedHashMap<>();
      Packet claimReq = new Packet(WorldBossQueries.OP_WB_DMG_REWARD, new byte[0]);
      WorldBossQueries.handleRankSystemPacket(dao, 101, null, claimReq, claimOv, catalog, beforeB);
      check(Integer.valueOf(WorldBossQueries.RESULT_OK).equals(claimOv.get("Result")),
          "0x7C2B before B.windowStart must succeed with Result=0, got " + claimOv);

      // Advance clock to B.windowStart: latestInstance switches to B and unclaimed A is superseded.
      try (Connection conn = db.open()) {
        var latestAtB = WorldBossService.latestInstance(conn, bStart).orElseThrow();
        check(latestAtB.instanceId() == instB.instanceId(),
            "at B.windowStart, latestInstance must switch to active B");
      }
      var lateClaimA = WorldBossService.claimReward(db, instA.instanceId(), 201L, catalog, bStart);
      check(!lateClaimA.claimed() && "window_superseded".equals(lateClaimA.reason()),
          "direct claim on A at B.windowStart must return window_superseded, got " + lateClaimA);

      Map<String, Object> lateOv = new LinkedHashMap<>();
      WorldBossQueries.handleRankSystemPacket(dao, 201, null, claimReq, lateOv, catalog, bStart);
      check(Integer.valueOf(WorldBossQueries.ERR_WINDOW_SUPERSEDED).equals(lateOv.get("Result")),
          "0x7C2B at B.windowStart for unclaimed A must return ERR_WINDOW_SUPERSEDED, got " + lateOv);

      // Also verify nearest future window wins when only future windows exist.
      Path futureOnlyDir = Files.createTempDirectory("wb-lifecycle-future-order-");
      try (Database fdb = openTempDb(futureOnlyDir)) {
        Instant fNow = Instant.parse("2026-12-24T10:00:00Z");
        var far = WorldBossService.spawnInstance(
            fdb, 0, 1, "Far", "NpcFar", 1000L, fNow.plusSeconds(7200), fNow.plusSeconds(7500), fNow);
        var near = WorldBossService.spawnInstance(
            fdb, 0, 1, "Near", "NpcNear", 1000L, fNow.plusSeconds(3600), fNow.plusSeconds(3900), fNow);
        try (Connection conn = fdb.open()) {
          var latestFuture = WorldBossService.latestInstance(conn, fNow).orElseThrow();
          check(latestFuture.instanceId() == near.instanceId() && near.instanceId() != far.instanceId(),
              "when only future windows exist, nearest window_start must win");
        }
      } finally {
        deleteTree(futureOnlyDir);
      }
      System.out.println("Case 5 (finished A claimable before future B, superseded at B.windowStart): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyConflictingSameStartWindowRejected() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-lifecycle-conflict-end-");
    try (Database db = openTempDb(tmpDir)) {
      Instant t0 = Instant.parse("2026-12-22T10:00:00Z");
      Instant tEnd = t0.plusSeconds(30 * 60L);
      Instant tExtended = tEnd.plusSeconds(900L);
      Instant tNow = t0.plusSeconds(5 * 60L);

      var inst1 = WorldBossService.spawnInstance(
          db, 0, 1, "StageA", "NpcA", 1000L, t0, tEnd, t0);
      expectIllegalState(() -> WorldBossService.spawnInstance(
          db, 0, 1, "StageA", "NpcA", 1000L, t0, tExtended, tNow),
          "same start with different windowEnd on ACTIVE instance must fail");

      var kill = WorldBossService.recordDamage(
          db, inst1.instanceId(), 101L, "Killer", 0L, 1, 1000L, tNow);
      check(kill.applied() && kill.killedNow() && "KILLED".equals(kill.status()),
          "instance 1 must transition to KILLED");

      expectIllegalState(() -> WorldBossService.spawnInstance(
          db, 0, 1, "StageA", "NpcA", 1000L, t0, tExtended, tNow),
          "same start with different windowEnd after KILLED must fail");
      var idemKilled = WorldBossService.spawnInstance(
          db, 0, 1, "StageA", "NpcA", 1000L, t0, tEnd, tNow);
      check(idemKilled.instanceId() == inst1.instanceId() && "KILLED".equals(idemKilled.status()),
          "same (bossIndex, t0, tEnd) idempotent re-entry after KILLED must return inst1");

      Instant t2 = t0.plusSeconds(3 * 3600L);
      Instant t2End = t2.plusSeconds(30 * 60L);
      Instant t2Ext = t2End.plusSeconds(900L);
      var inst2 = WorldBossService.spawnInstance(
          db, 0, 1, "StageB", "NpcB", 1000L, t2, t2End, t2);
      expectIllegalState(() -> WorldBossService.spawnInstance(
          db, 0, 1, "StageB", "NpcB", 1000L, t2, t2Ext, t2End.plusSeconds(60L)),
          "same start with extended windowEnd when overdue in same txn must fail");
      WorldBossService.expireOverdue(db, t2End.plusSeconds(60L));
      expectIllegalState(() -> WorldBossService.spawnInstance(
          db, 0, 1, "StageB", "NpcB", 1000L, t2, t2Ext, t2End.plusSeconds(120L)),
          "same start with different windowEnd after EXPIRED must fail");

      try (Connection conn = db.open();
          var st = conn.createStatement();
          var rs = st.executeQuery("SELECT count(*) FROM wb_instances")) {
        check(rs.next() && rs.getInt(1) == 2, "only original 2 instances must exist");
        var r1 = WorldBossService.findById(conn, inst1.instanceId()).orElseThrow();
        var r2 = WorldBossService.findById(conn, inst2.instanceId()).orElseThrow();
        check(r1.windowEndEpoch() == tEnd.getEpochSecond() && "KILLED".equals(r1.status()),
            "inst1 window_end and KILLED status must remain unchanged");
        check(r2.windowEndEpoch() == t2End.getEpochSecond() && "EXPIRED".equals(r2.status()),
            "inst2 window_end and EXPIRED status must remain unchanged");
      }
      System.out.println("Case 5 (conflicting same-start windowEnd rejected): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static WorldBossCatalog buildPercentileCatalog(String percentBandsXml) {
    String xml = """
        <allm><WorldBossInfo>
          <Enable value='true'/>
          <Schedules>
            <item><key value='Monday'/><value/></item><item><key value='Tuesday'/><value/></item>
            <item><key value='Wednesday'/><value/></item><item><key value='Thursday'/><value/></item>
            <item><key value='Friday'/><value/></item><item><key value='Sunday'/><value/></item>
            <item><key value='Saturday'/><value><item><StartHourMinute value='(21,45)'/>
              <PlayTime value='300'/><NeedMembers value='1'/></item></value></item>
          </Schedules>
          <BossList>
            <item><key value='0'/><value>
              <Name value='s'/><Cautions value='s'/><StageId value='S'/><NpcId value='N'/>
              <BackImagePath value=''/><BossImagePath value=''/>
            </value></item>
            <item><key value='1'/><value>
              <Name value='s2'/><Cautions value='s2'/><StageId value='S2'/><NpcId value='N2'/>
              <BackImagePath value=''/><BossImagePath value=''/>
            </value></item>
          </BossList>
          <HpPerLevel><item><key value='1'/><value value='1000'/></item></HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='1'/><PhysicalBonusRate value='1'/>
          <UpdateInterval value='1'/>
          <RewardPerLevel><item>
            <Range value='(1,1)'/><FinishRewardId value='FinishR'/>
            <DamageRewards><item><key value='0'/><value value='FinishR'/></item></DamageRewards>
            <GuildRankRewards><item><key value='1'/><value value='FinishR'/></item></GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='FinishR'/></item></PlayerRankRewards>
            <PlayerRankPercentRewards>
              %s
            </PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='FinishR'/><value><key value='Item_Finish'/><value value='1'/></value></item>
            <item><key value='Pct10'/><value><key value='Item_Pct10'/><value value='5'/></value></item>
            <item><key value='Pct50'/><value><key value='Item_Pct50'/><value value='3'/></value></item>
            <item><key value='Pct100'/><value><key value='Item_Pct100'/><value value='1'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """.formatted(percentBandsXml);
    return WorldBossXml.read(xml.getBytes(StandardCharsets.UTF_8));
  }

  private static boolean hasItem(List<WorldBossCatalog.Item> items, String itemId) {
    return items.stream().anyMatch(item -> itemId.equals(item.id()));
  }

  private static void seedRewardInventoryCatalog(Database db) throws Exception {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL DEFAULT 1,"
          + " name TEXT NOT NULL DEFAULT 'Hero', level INTEGER NOT NULL DEFAULT 60)");
      st.execute("INSERT OR IGNORE INTO game_character(id,account_id,name,level) VALUES"
          + "(101,1,'Solo',60),(201,2,'P1',60),(202,3,'P2',60),(203,4,'P3',60),(204,5,'P4',60),(205,6,'P5',60),"
          + "(301,7,'B1',60),(302,8,'B2',60)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL DEFAULT 0,"
          + " item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
          + " item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0,"
          + " grade TEXT DEFAULT 'LOW', durability REAL NOT NULL DEFAULT 100,"
          + " stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0,"
          + " tab INTEGER NOT NULL DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
          + " InventoryTab TEXT, MaxStackCount INTEGER, MaxPossessionLimit INTEGER,"
          + " Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute("INSERT INTO ItemInfo VALUES"
          + "(1,'Item_Finish','CONSUME_TAB',99,0,'HIGH',100.0),"
          + "(2,'Item_Pct10','CONSUME_TAB',99,0,'HIGH',100.0),"
          + "(3,'Item_Pct50','CONSUME_TAB',99,0,'HIGH',100.0),"
          + "(4,'Item_Pct100','CONSUME_TAB',99,0,'HIGH',100.0)");
    }
  }

  private static Database openTempDb(Path tmpDir) throws Exception {
    return new Database(
        tmpDir.resolve("wb.db").toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0));
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectIllegalState(ThrowingRunnable action, String msg) throws Exception {
    try {
      action.run();
      throw new AssertionError("FAIL (expected IllegalStateException): " + msg);
    } catch (IllegalStateException expected) {
      // expected
    }
  }

  private static void expectIllegalArgument(ThrowingRunnable action, String msg) throws Exception {
    try {
      action.run();
      throw new AssertionError("FAIL (expected IllegalArgumentException): " + msg);
    } catch (IllegalArgumentException expected) {
      // expected
    }
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    }
  }
}
