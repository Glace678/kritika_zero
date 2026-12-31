// 【模块职责】确定性红队回归测试：验证 L007 格子道具托管结算、0x63BE 抗刷盾、started_at<=0 守卫与 SecureRandom 掷骰分布。
// 【上游入口与下游输出】在独立临时 SQLite 库与 SqliteWriteBatchEngine 上驱动 L007TileRewardEscrow 与 L007ActionAntiCheatShield。
// 【线程模型与不变量】单 JVM 隔离临时库；验证拒包与无房洪泛写事务计数严格为 0，违规对局强化石入包严格为 0，退出前清理资源。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L007 托管或抗刷盾规则后以 java -ea org.jfzr.expansion.l007.L007MiniGameAntiCheatTest 运行全部用例。
package org.jfzr.expansion.l007;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l007.L007ActionAntiCheatShield.RejectReason;
import org.jfzr.expansion.l007.L007ActionAntiCheatShield.ShieldDecision;
import org.jfzr.expansion.l007.L007TileRewardEscrow.SettlementOutcome;
import org.jfzr.expansion.l007.L007TileRewardEscrow.StageResult;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.PartyMiniGameBroadcaster;
import org.jfzr.pvp.PartyMiniGameService;

public final class L007MiniGameAntiCheatTest {
  private static final long UTC_DAY_BASE = 1_735_689_600_000L; // 2025-01-01T00:00:00Z
  private static final String STONE = L007TileRewardEscrow.ENHANCE_STONE_ITEM_ID;
  private static int assertions;

  private L007MiniGameAntiCheatTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l007-minigame-anticheat-");
    Path dbPath = tempDir.resolve("l007_anticheat.db");
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 2)) {
      initStockAndCharacterSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, engine);
      // Warm up P12 schema before measuring write commit deltas in Case 3.
      dao.runAtomic(true, conn -> {
        PartyMiniGameService.ensureSchema(conn);
        L007TileRewardEscrow.ensureSchema(conn);
        return null;
      });

      testCase1DisconnectAndShortMatchVoidEscrow(dao);
      testCase2CompliantSettlementRedeemAndTruthfulPacket(dao);
      testCase3ShieldBlocksMalformedRapidAndNoRoomWithZeroWrites(dao, engine);
      testCase4StartedAtZeroOrNegativeStrictlyRejectsReward(dao);
      testCase5SecureRandomDistributionAndDeterminism();
      testCase6PerMatchCapFiveTilesAndMainlineDedup(dao);
      testCase7AfkPlayerGetsZeroStones(dao);
      testCase8StaleCacheEvictedAndOpcodesCooldown(dao, engine);
      testCase9RateBucketsCapacityAndTtlEviction(dao);

      check(engine.errors() == 0L, "WAL batch engine must report 0 errors");
      System.out.println(
          "PASS: L007MiniGameAntiCheatTest (" + assertions + " assertions passed)");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  // Case 1: 踩中道具格后立即拔线或 <10s 结算，强化石兑现数为 0
  private static void testCase1DisconnectAndShortMatchVoidEscrow(P12WaveStateDao dao)
      throws Exception {
    long t0 = UTC_DAY_BASE + 10_000L;
    long matchDisconnect = 1001L;
    StageResult s6 = L007TileRewardEscrow.stageTileReward(
        dao, matchDisconnect, 101, 5101, 6, false, t0 + 500L);
    StageResult s12 = L007TileRewardEscrow.stageTileReward(
        dao, matchDisconnect, 101, 5101, 12, false, t0 + 1_000L);
    check(s6.staged() && s12.staged(), "Case1: tiles 6 and 12 staged into escrow");
    check(countInventoryItem(dao, 101, STONE) == 0,
        "Case1: staging tile reward must NOT immediately write EnhanceStone into inventory");

    // Red-team disconnects immediately after grabbing tile 6 & 12
    int voided = L007TileRewardEscrow.voidForPlayer(dao, matchDisconnect, 101, t0 + 1_200L);
    check(voided == 2, "Case1: disconnect voids both pending escrow entries");
    SettlementOutcome afterDc = L007TileRewardEscrow.settleAndRedeem(
        dao, matchDisconnect, List.of(101, 102), t0, t0 + 20_000L);
    check(afterDc.redeemedEntries() == 0, "Case1: settled match redeems 0 after disconnect");
    check(countInventoryItem(dao, 101, STONE) == 0,
        "Case1: disconnected player receives strictly 0 EnhanceStone");

    // Short match (<10s) with tile 18 staged -> must void all pending items
    long matchShort = 1002L;
    StageResult s18 = L007TileRewardEscrow.stageTileReward(
        dao, matchShort, 101, 5101, 18, false, t0 + 500L);
    check(s18.staged(), "Case1: tile 18 staged for short match");
    SettlementOutcome shortOut = L007TileRewardEscrow.settleAndRedeem(
        dao, matchShort, List.of(101, 102), t0, t0 + 9_999L);
    check(!shortOut.eligibleDuration() && shortOut.matchDurationMs() == 9_999L,
        "Case1: 9999ms match must fail 10s duration gate");
    check(shortOut.redeemedEntries() == 0 && shortOut.voidedEntries() == 1,
        "Case1: <10s settlement voids pending escrow entry");
    check(countInventoryItem(dao, 101, STONE) == 0,
        "Case1: <10s match grants strictly 0 EnhanceStone");
  }

  // Case 2: 完整合规对局结算后强化石精确兑现且 0x76AE 物品名与入包一致（含冷却/日上限/同账号/零虚假 Gold）
  private static void testCase2CompliantSettlementRedeemAndTruthfulPacket(P12WaveStateDao dao)
      throws Exception {
    long tStart = UTC_DAY_BASE + 100_000L;
    long matchOk = 2001L;

    // Non-reward tile % 3 == 0 (tile 3, 9, 15) must NOT emit fake "Gold"
    StageResult tile3 = L007TileRewardEscrow.stageTileReward(
        dao, matchOk, 201, 5201, 3, false, tStart + 1_000L);
    check(!tile3.staged() && tile3.tileRewardPacket() == null,
        "Case2: non-reward tile 3 must emit no 0x76AE packet and zero fake Gold");

    // Valid reward tiles 6 and 12 emit truthful 0x76AE with Event_Bind_EnhanceStone
    StageResult tile6 = L007TileRewardEscrow.stageTileReward(
        dao, matchOk, 201, 5201, 6, false, tStart + 2_000L);
    StageResult tile12 = L007TileRewardEscrow.stageTileReward(
        dao, matchOk, 201, 5201, 12, false, tStart + 4_000L);
    check(tile6.staged() && tile6.tileRewardPacket() != null,
        "Case2: tile 6 stages escrow and builds 0x76AE packet");
    check(tile12.staged() && tile12.tileRewardPacket() != null,
        "Case2: tile 12 stages escrow and builds 0x76AE packet");

    Packet pkt6 = tile6.tileRewardPacket();
    check(pkt6.opcode() == PartyMiniGameBroadcaster.S2C_TILE_REWARD,
        "Case2: packet opcode must be 0x76AE (30382)");
    Map<String, Object> decoded6 = P12BinaryWireCodec.decodeS2c(
        PartyMiniGameBroadcaster.S2C_TILE_REWARD, pkt6.body());
    check(STONE.equals(decoded6.get("ItemId")),
        "Case2: 0x76AE ItemId must equal Event_Bind_EnhanceStone, got=" + decoded6.get("ItemId"));
    check(!"Gold".equals(decoded6.get("ItemId")),
        "Case2: 0x76AE must never broadcast fake Gold");
    check(Long.valueOf(1L).equals(toLong(decoded6.get("Count"))),
        "Case2: 0x76AE Count must equal 1");
    check(Long.valueOf(6L).equals(toLong(decoded6.get("TilePosition"))),
        "Case2: 0x76AE TilePosition must equal 6");

    // Before settlement, inventory still holds 0 stones
    check(countInventoryItem(dao, 201, STONE) == 0,
        "Case2: inventory must remain 0 before EndEventStage settlement");

    // Compliant settlement after 15s -> exact 2 stones redeemed
    long tEnd = tStart + 15_000L;
    SettlementOutcome settled = L007TileRewardEscrow.settleAndRedeem(
        dao, matchOk, List.of(201, 202), tStart, tEnd);
    check(settled.eligibleDuration() && settled.redeemedEntries() == 2 && settled.voidedEntries() == 0,
        "Case2: compliant settlement redeems both staged entries");
    check(settled.redeemedItems().size() == 1
        && STONE.equals(settled.redeemedItems().getFirst().itemId())
        && settled.redeemedItems().getFirst().count() == 2,
        "Case2: redeemed item name and count match 0x76AE broadcast");
    check(!settled.syncedSlots().isEmpty(),
        "Case2: redeemed items produce inventory slot sync records");
    check(countInventoryItem(dao, 201, STONE) == 2,
        "Case2: character 201 inventory holds exact 2 EnhanceStones");

    // Idempotent re-settlement must not double-grant
    SettlementOutcome replay = L007TileRewardEscrow.settleAndRedeem(
        dao, matchOk, List.of(201, 202), tStart, tEnd + 1_000L);
    check(replay.redeemedEntries() == 0 && countInventoryItem(dao, 201, STONE) == 2,
        "Case2: duplicate settlement is strictly idempotent");

    // Cooldown gate (<60s after previous redeemed match) must void new escrow
    long matchCooldown = 2002L;
    L007TileRewardEscrow.stageTileReward(dao, matchCooldown, 201, 5201, 6, false, tEnd + 5_000L);
    SettlementOutcome cdOut = L007TileRewardEscrow.settleAndRedeem(
        dao, matchCooldown, List.of(201, 202), tEnd + 2_000L, tEnd + 30_000L);
    check(cdOut.redeemedEntries() == 0 && cdOut.voidedEntries() == 1,
        "Case2: settlement within 60s cooldown voids escrow");
    check(countInventoryItem(dao, 201, STONE) == 2,
        "Case2: cooldown-rejected match adds 0 EnhanceStones");

    // Same-account players in same match must void escrow
    long matchSameAcc = 2003L;
    L007TileRewardEscrow.stageTileReward(dao, matchSameAcc, 401, 5401, 6, false, tStart + 1_000L);
    SettlementOutcome sameAccOut = L007TileRewardEscrow.settleAndRedeem(
        dao, matchSameAcc, List.of(401, 402), tStart, tStart + 15_000L);
    check(sameAccOut.redeemedEntries() == 0 && sameAccOut.voidedEntries() == 1,
        "Case2: same-account match voids escrow");
    check(countInventoryItem(dao, 401, STONE) == 0,
        "Case2: same-account player gets 0 EnhanceStones");

    // Daily cap gate (10 matches/UTC day): 11th match must void escrow
    long cursor = UTC_DAY_BASE + 500_000L;
    for (int i = 0; i < L007TileRewardEscrow.DAILY_REWARD_MATCH_LIMIT; i++) {
      long mId = 2100L + i;
      L007TileRewardEscrow.stageTileReward(dao, mId, 301, 5301, 6, false, cursor + 1_000L);
      SettlementOutcome out = L007TileRewardEscrow.settleAndRedeem(
          dao, mId, List.of(301, 302), cursor, cursor + 15_000L);
      check(out.redeemedEntries() == 1, "Case2: daily match #" + (i + 1) + " redeems 1 stone");
      cursor += 120_000L;
    }
    check(countInventoryItem(dao, 301, STONE) == 10,
        "Case2: character 301 holds 10 EnhanceStones after 10 daily matches");
    long match11 = 2199L;
    L007TileRewardEscrow.stageTileReward(dao, match11, 301, 5301, 6, false, cursor + 1_000L);
    SettlementOutcome capOut = L007TileRewardEscrow.settleAndRedeem(
        dao, match11, List.of(301, 302), cursor, cursor + 15_000L);
    check(capOut.redeemedEntries() == 0 && capOut.voidedEntries() == 1,
        "Case2: 11th daily match voids escrow");
    check(countInventoryItem(dao, 301, STONE) == 10,
        "Case2: 11th daily match grants 0 extra EnhanceStones");
  }

  // Case 3: 负动作码、越界动作码、400ms 内连发与无房洪泛包 100% 在只读层拦截且写事务计数为 0
  private static void testCase3ShieldBlocksMalformedRapidAndNoRoomWithZeroWrites(
      P12WaveStateDao dao, SqliteWriteBatchEngine engine) {
    L007ActionAntiCheatShield shield = new L007ActionAntiCheatShield(
        new Random(42L), 400L, 10_000L, 10);

    // Seed an active PLAYING match for char 501 (not 599) before capturing write commit baseline
    long activeMatchId = PartyMiniGameService.autoMatch(dao, 501, "P501", 1);
    check(activeMatchId > 0L, "Case3: seeded active match for char 501");
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE minigame_match SET state='PLAYING', started_at=? WHERE match_id=?")) {
        ps.setLong(1, UTC_DAY_BASE + 8_900_000L);
        ps.setLong(2, activeMatchId);
        ps.executeUpdate();
      }
      return null;
    });

    long commitsBefore = engine.commits();
    long now = UTC_DAY_BASE + 9_000_000L;

    // 3a. Negative action code (-1) -> rejected in memory, 0 writes
    byte[] negAction = new PacketWriter().u32(-1).toByteArray();
    ShieldDecision dNeg = shield.guardPacket(dao, 501, L007ActionAntiCheatShield.OP_ACTION, negAction, now);
    check(!dNeg.allowed() && dNeg.reason() == RejectReason.INVALID_ACTION_CODE,
        "Case3: negative action code -1 rejected");

    // 3b. Out-of-range action codes (2, 999) -> rejected in memory, 0 writes
    byte[] oobAction2 = new PacketWriter().u32(2).toByteArray();
    byte[] oobAction999 = new PacketWriter().u32(999).toByteArray();
    ShieldDecision dOob2 = shield.guardPacket(dao, 501, L007ActionAntiCheatShield.OP_ACTION, oobAction2, now + 10L);
    ShieldDecision dOob999 = shield.guardPacket(dao, 501, L007ActionAntiCheatShield.OP_ACTION, oobAction999, now + 20L);
    check(!dOob2.allowed() && dOob2.reason() == RejectReason.INVALID_ACTION_CODE,
        "Case3: out-of-range action code 2 rejected");
    check(!dOob999.allowed() && dOob999.reason() == RejectReason.INVALID_ACTION_CODE,
        "Case3: out-of-range action code 999 rejected");

    // 3c. Invalid payload lengths on 0x63BE / 0x7391 / 0xB86D -> rejected in memory, 0 writes
    ShieldDecision dBadLen = shield.guardPacket(
        dao, 501, L007ActionAntiCheatShield.OP_ACTION, new byte[] {1, 2}, now + 30L);
    ShieldDecision dBadGoal = shield.guardPacket(
        dao, 501, L007ActionAntiCheatShield.OP_GOAL_EVENT_STAGE,
        new PacketWriter().u32(Float.floatToRawIntBits(-1.5f)).toByteArray(), now + 40L);
    ShieldDecision dBadEnd = shield.guardPacket(
        dao, 501, L007ActionAntiCheatShield.OP_END_EVENT_STAGE, new byte[] {2}, now + 50L);
    check(!dBadLen.allowed() && dBadLen.reason() == RejectReason.INVALID_PAYLOAD_LENGTH,
        "Case3: invalid 0x63BE payload length rejected");
    check(!dBadGoal.allowed() && dBadGoal.reason() == RejectReason.INVALID_PAYLOAD_VALUE,
        "Case3: negative 0x7391 lap time rejected");
    check(!dBadEnd.allowed() && dBadEnd.reason() == RejectReason.INVALID_PAYLOAD_VALUE,
        "Case3: invalid 0xB86D bool byte rejected");

    // 3d. Valid first 0x63BE resolves activeMatchId via runRead (0 writes!), then rapid-fire <400ms rejected
    byte[] validAction = new PacketWriter().u32(0).toByteArray();
    ShieldDecision dFirst = shield.guardPacket(
        dao, 501, L007ActionAntiCheatShield.OP_ACTION, validAction, now + 1_000L);
    check(dFirst.allowed() && dFirst.matchId() == activeMatchId
        && dFirst.authoritativeDice() >= 1 && dFirst.authoritativeDice() <= 6,
        "Case3: valid 0x63BE allowed via read-only lookup with authoritative dice 1..6");

    ShieldDecision dRapid = shield.guardPacket(
        dao, 501, L007ActionAntiCheatShield.OP_ACTION, validAction, now + 1_150L);
    check(!dRapid.allowed() && dRapid.reason() == RejectReason.ACTION_COOLDOWN,
        "Case3: rapid-fire 0x63BE within 400ms rejected with ACTION_COOLDOWN");

    ShieldDecision dAfterCd = shield.guardPacket(
        dao, 501, L007ActionAntiCheatShield.OP_ACTION, validAction, now + 1_400L);
    check(dAfterCd.allowed(), "Case3: 0x63BE at +400ms allowed");

    // 3e. No-room flood (char 599 has no active match): 100% rejected at read-only layer, 0 writes
    for (int i = 0; i < 8; i++) {
      ShieldDecision dNoRoom = shield.guardPacket(
          dao, 599, L007ActionAntiCheatShield.OP_ACTION, validAction, now + 2_000L + i * 500L);
      check(!dNoRoom.allowed() && dNoRoom.reason() == RejectReason.NO_ACTIVE_MATCH,
          "Case3: no-room flood packet #" + i + " rejected with NO_ACTIVE_MATCH");
    }

    // 3f. Sliding-window burst cap (10 req / 10s) blocks 11th request for char 501
    for (int i = 0; i < 8; i++) {
      ShieldDecision d = shield.guardPacket(
          dao, 501, L007ActionAntiCheatShield.OP_ACTION, validAction, now + 2_000L + i * 450L);
      check(d.allowed(), "Case3: within 10s window request allowed #" + i);
    }
    ShieldDecision dBurst = shield.guardPacket(
        dao, 501, L007ActionAntiCheatShield.OP_ACTION, validAction, now + 6_000L);
    check(!dBurst.allowed() && dBurst.reason() == RejectReason.RATE_LIMIT_EXCEEDED,
        "Case3: 11th request within 10s window rejected with RATE_LIMIT_EXCEEDED");

    long commitsAfter = engine.commits();
    check(commitsAfter == commitsBefore,
        "Case3: ALL shield checks and rejections must trigger strictly 0 SQLite write transactions"
            + " (before=" + commitsBefore + ", after=" + commitsAfter + ")");
  }

  // Case 4: started_at == 0 (及负数) 严格拒绝发奖
  private static void testCase4StartedAtZeroOrNegativeStrictlyRejectsReward(P12WaveStateDao dao)
      throws Exception {
    long now = UTC_DAY_BASE + 2_000_000L;
    check(L007TileRewardEscrow.computeMatchDurationMs(0L, now) == 0L,
        "Case4: started_at==0 must compute matchDurationMs=0");
    check(!L007TileRewardEscrow.isDurationEligible(0L, now),
        "Case4: started_at==0 must not be duration-eligible");
    check(L007TileRewardEscrow.computeMatchDurationMs(-500L, now) == 0L,
        "Case4: started_at<0 must compute matchDurationMs=0");

    long matchZeroStart = 4001L;
    L007TileRewardEscrow.stageTileReward(dao, matchZeroStart, 502, 5502, 6, false, now - 5_000L);
    SettlementOutcome zeroStartOut = L007TileRewardEscrow.settleAndRedeem(
        dao, matchZeroStart, List.of(502, 503), 0L, now);
    check(!zeroStartOut.eligibleDuration() && zeroStartOut.matchDurationMs() == 0L,
        "Case4: settlement with started_at==0 reports eligibleDuration=false, duration=0");
    check(zeroStartOut.redeemedEntries() == 0 && zeroStartOut.voidedEntries() == 1,
        "Case4: settlement with started_at==0 voids pending escrow");
    check(countInventoryItem(dao, 502, STONE) == 0,
        "Case4: started_at==0 grants strictly 0 EnhanceStone");
  }

  // Case 5: SecureRandom 分布无负数溢出，且测试支持确定性种子注入
  private static void testCase5SecureRandomDistributionAndDeterminism() {
    L007ActionAntiCheatShield prodShield = new L007ActionAntiCheatShield(
        new SecureRandom(), 400L, 10_000L, 10);
    int[] counts = new int[7];
    int samples = 6_000;
    for (int i = 0; i < samples; i++) {
      int roll = prodShield.rollAuthoritativeDice();
      check(roll >= 1 && roll <= 6, "Case5: SecureRandom roll must be in [1,6], got=" + roll);
      counts[roll]++;
    }
    for (int face = 1; face <= 6; face++) {
      check(counts[face] >= 800 && counts[face] <= 1200,
          "Case5: face " + face + " count should be roughly uniform around 1000, got=" + counts[face]);
    }

    // Deterministic seeded RNG injection yields reproducible sequence
    L007ActionAntiCheatShield seededA = new L007ActionAntiCheatShield(
        new Random(123456L), 400L, 10_000L, 10);
    L007ActionAntiCheatShield seededB = new L007ActionAntiCheatShield(
        new Random(123456L), 400L, 10_000L, 10);
    for (int i = 0; i < 32; i++) {
      int a = seededA.rollAuthoritativeDice();
      int b = seededB.rollAuthoritativeDice();
      check(a == b && a >= 1 && a <= 6, "Case5: deterministic seeded dice must match");
    }
  }

  // Case 6: 单局踩格 5 次仍封顶 2 颗；主线已发 2 颗（或 1 颗）后托管去重防双发
  private static void testCase6PerMatchCapFiveTilesAndMainlineDedup(P12WaveStateDao dao)
      throws Exception {
    long tStart = UTC_DAY_BASE + 3_000_000L;
    long matchFiveTiles = 6001L;
    int[] rewardTiles = {0, 6, 12, 18, 6};
    int stagedCount = 0;
    for (int i = 0; i < rewardTiles.length; i++) {
      StageResult res = L007TileRewardEscrow.stageTileReward(
          dao, matchFiveTiles, 601, 5601, rewardTiles[i], false, tStart + (i + 1) * 1_000L);
      if (res.staged()) {
        stagedCount++;
      }
    }
    check(stagedCount == L007TileRewardEscrow.MAX_TILE_STONES_PER_MATCH,
        "Case6: landing on 5 reward tiles must cap staged entries at 2, got=" + stagedCount);
    SettlementOutcome fiveOut = L007TileRewardEscrow.settleAndRedeem(
        dao, matchFiveTiles, List.of(601, 602), tStart, tStart + 20_000L);
    check(fiveOut.redeemedEntries() == 2 && countInventoryItem(dao, 601, STONE) == 2,
        "Case6: 5 tile hits grant strictly 2 EnhanceStones");

    // Mainline already granted 2 stones -> escrow grants 0 extra stones and clears pending rows
    long matchMainlineTwo = 6002L;
    seedMainlinePlayerAndAction(dao, matchMainlineTwo, 603, 2, true, tStart);
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO l007_minigame_tile_escrow "
              + "(match_id, character_id, tile_pos, item_id, count, status, created_at, resolved_at) "
              + "VALUES (?, ?, 6, ?, 1, 'PENDING', ?, 0), (?, ?, 12, ?, 1, 'PENDING', ?, 0)")) {
        ps.setLong(1, matchMainlineTwo);
        ps.setInt(2, 603);
        ps.setString(3, STONE);
        ps.setLong(4, tStart + 1_000L);
        ps.setLong(5, matchMainlineTwo);
        ps.setInt(6, 603);
        ps.setString(7, STONE);
        ps.setLong(8, tStart + 2_000L);
        ps.executeUpdate();
      }
      return null;
    });
    SettlementOutcome dedupOut = L007TileRewardEscrow.settleAndRedeem(
        dao, matchMainlineTwo, List.of(603, 604), tStart, tStart + 20_000L);
    check(dedupOut.redeemedEntries() == 0 && dedupOut.voidedEntries() == 2,
        "Case6: mainline granted 2 -> escrow redeems 0 and clears 2 pending rows");
    check(countInventoryItem(dao, 603, STONE) == 0,
        "Case6: mainline granted 2 -> escrow adds strictly 0 stones to inventory");

    // Mainline already granted 1 stone + 2 pending in escrow -> escrow tops up only 1 (total <= 2)
    long matchMainlineOne = 6003L;
    seedMainlinePlayerAndAction(dao, matchMainlineOne, 604, 1, true, tStart + 100_000L);
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO l007_minigame_tile_escrow "
              + "(match_id, character_id, tile_pos, item_id, count, status, created_at, resolved_at) "
              + "VALUES (?, ?, 6, ?, 1, 'PENDING', ?, 0), (?, ?, 12, ?, 1, 'PENDING', ?, 0)")) {
        ps.setLong(1, matchMainlineOne);
        ps.setInt(2, 604);
        ps.setString(3, STONE);
        ps.setLong(4, tStart + 101_000L);
        ps.setLong(5, matchMainlineOne);
        ps.setInt(6, 604);
        ps.setString(7, STONE);
        ps.setLong(8, tStart + 102_000L);
        ps.executeUpdate();
      }
      return null;
    });
    SettlementOutcome partialOut = L007TileRewardEscrow.settleAndRedeem(
        dao, matchMainlineOne, List.of(604, 602), tStart + 100_000L, tStart + 120_000L);
    check(partialOut.redeemedEntries() == 1 && partialOut.voidedEntries() == 1,
        "Case6: mainline granted 1 + 2 pending -> escrow redeems 1 and voids 1");
    check(countInventoryItem(dao, 604, STONE) == 1,
        "Case6: partial dedup adds exactly 1 stone so total stays <= 2");
  }

  // Case 7: 全程挂机（is_auto_timeout=1，无手动操作）玩家 0 强化石
  private static void testCase7AfkPlayerGetsZeroStones(P12WaveStateDao dao) throws Exception {
    long tStart = UTC_DAY_BASE + 4_000_000L;
    long matchAfk = 7001L;
    seedMainlinePlayerAndAction(dao, matchAfk, 605, 0, false, tStart);
    L007TileRewardEscrow.stageTileReward(dao, matchAfk, 605, 5605, 6, false, tStart + 1_000L);
    L007TileRewardEscrow.stageTileReward(dao, matchAfk, 605, 5605, 12, false, tStart + 2_000L);

    SettlementOutcome afkOut = L007TileRewardEscrow.settleAndRedeem(
        dao, matchAfk, List.of(605, 606), tStart, tStart + 20_000L);
    check(afkOut.redeemedEntries() == 0 && afkOut.voidedEntries() == 2,
        "Case7: AFK player with 0 manual actions voids all pending escrow entries");
    check(countInventoryItem(dao, 605, STONE) == 0,
        "Case7: AFK player receives strictly 0 EnhanceStone");
  }

  // Case 8: 未清缓存终局被拦截（并支持换房回查）+ 0x7391/0xB86D 1ms 突发连发被 400ms 冷却拦截
  private static void testCase8StaleCacheEvictedAndOpcodesCooldown(
      P12WaveStateDao dao, SqliteWriteBatchEngine engine) {
    L007ActionAntiCheatShield shield = new L007ActionAntiCheatShield(
        new Random(99L), 400L, 10_000L, 10);
    long now = UTC_DAY_BASE + 12_000_000L;
    long matchId = PartyMiniGameService.autoMatch(dao, 606, "P606", 1);
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE minigame_match SET state='PLAYING', started_at=? WHERE match_id=?")) {
        ps.setLong(1, now - 5_000L);
        ps.setLong(2, matchId);
        ps.executeUpdate();
      }
      return null;
    });

    // Populate activeMatchIndex cache with PLAYING match
    byte[] validGoal = new PacketWriter().u32(Float.floatToRawIntBits(12.5f)).toByteArray();
    byte[] validEnd = new byte[] {1};
    ShieldDecision firstGoal = shield.guardPacket(
        dao, 606, L007ActionAntiCheatShield.OP_GOAL_EVENT_STAGE, validGoal, now);
    check(firstGoal.allowed() && firstGoal.matchId() == matchId,
        "Case8: first 0x7391 allowed and caches active PLAYING match");

    // 1ms rapid-fire 0x7391 and 0xB86D must be blocked by 400ms cooldown
    long commitsBefore = engine.commits();
    for (int i = 1; i <= 5; i++) {
      ShieldDecision burstGoal = shield.guardPacket(
          dao, 606, L007ActionAntiCheatShield.OP_GOAL_EVENT_STAGE, validGoal, now + i);
      check(!burstGoal.allowed() && burstGoal.reason() == RejectReason.ACTION_COOLDOWN,
          "Case8: 0x7391 1ms burst #" + i + " rejected with ACTION_COOLDOWN");
    }
    ShieldDecision firstEnd = shield.guardPacket(
        dao, 606, L007ActionAntiCheatShield.OP_END_EVENT_STAGE, validEnd, now + 450L);
    check(firstEnd.allowed() && firstEnd.matchId() == matchId,
        "Case8: 0xB86D allowed after 400ms cooldown");
    for (int i = 1; i <= 5; i++) {
      ShieldDecision burstEnd = shield.guardPacket(
          dao, 606, L007ActionAntiCheatShield.OP_END_EVENT_STAGE, validEnd, now + 450L + i);
      check(!burstEnd.allowed() && burstEnd.reason() == RejectReason.ACTION_COOLDOWN,
          "Case8: 0xB86D 1ms burst #" + i + " rejected with ACTION_COOLDOWN");
    }
    check(engine.commits() == commitsBefore,
        "Case8: cooldown rejections must trigger 0 SQLite writes");

    // End the match in DB WITHOUT clearing activeMatchIndex cache
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE minigame_match SET state='ENDED', ended_at=? WHERE match_id=?")) {
        ps.setLong(1, now + 900L);
        ps.setLong(2, matchId);
        ps.executeUpdate();
      }
      return null;
    });
    long commitsAfterEnd = engine.commits();
    ShieldDecision staleHit = shield.guardPacket(
        dao, 606, L007ActionAntiCheatShield.OP_ACTION, new PacketWriter().u32(0).toByteArray(),
        now + 1_000L);
    check(!staleHit.allowed() && staleHit.reason() == RejectReason.NO_ACTIVE_MATCH,
        "Case8: ended match with uncleared cache must be evicted and rejected with NO_ACTIVE_MATCH");
    check(engine.commits() == commitsAfterEnd,
        "Case8: stale cache revalidation and eviction must trigger 0 SQLite writes");

    // Re-register stale ended matchId, then start a new PLAYING match for char 606 -> shield switches to new matchId
    shield.registerActiveMatch(606, matchId);
    long newMatchId = PartyMiniGameService.autoMatch(dao, 606, "P606", 1);
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE minigame_match SET state='PLAYING', started_at=? WHERE match_id=?")) {
        ps.setLong(1, now + 1_100L);
        ps.setLong(2, newMatchId);
        ps.executeUpdate();
      }
      return null;
    });
    long commitsBeforeSwitch = engine.commits();
    ShieldDecision switched = shield.guardPacket(
        dao, 606, L007ActionAntiCheatShield.OP_ACTION, new PacketWriter().u32(0).toByteArray(),
        now + 1_500L);
    check(switched.allowed() && switched.matchId() == newMatchId && newMatchId != matchId,
        "Case8: stale cache on room switch must evict old matchId and resolve new PLAYING matchId");
    check(engine.commits() == commitsBeforeSwitch,
        "Case8: room-switch cache refresh must trigger 0 SQLite writes");
  }

  // Case 9: rateBuckets 超过容量上限与空闲 TTL 时自动淘汰，规模严格有界
  private static void testCase9RateBucketsCapacityAndTtlEviction(P12WaveStateDao dao) {
    int maxBuckets = 16;
    long idleTtlMs = 5_000L;
    L007ActionAntiCheatShield shield = new L007ActionAntiCheatShield(
        new Random(7L), 400L, 10_000L, 10, maxBuckets, idleTtlMs);
    long now = UTC_DAY_BASE + 20_000_000L;
    byte[] validAction = new PacketWriter().u32(0).toByteArray();

    // Flood 50 distinct characters within TTL -> capacity eviction keeps size <= maxBuckets
    for (int i = 0; i < 50; i++) {
      shield.guardPacket(dao, 9000 + i, L007ActionAntiCheatShield.OP_ACTION, validAction, now + i);
      check(shield.rateBucketSize() <= maxBuckets,
          "Case9: rateBuckets size must stay <= " + maxBuckets + ", got=" + shield.rateBucketSize());
    }
    check(shield.rateBucketSize() > 0 && shield.rateBucketSize() <= maxBuckets,
        "Case9: rateBuckets bounded after distinct-character flood");

    // Advance clock past idleTtlMs -> lazy sweep evicts all expired buckets leaving only the new one
    shield.guardPacket(dao, 9999, L007ActionAntiCheatShield.OP_ACTION, validAction, now + idleTtlMs + 1_000L);
    check(shield.rateBucketSize() == 1,
        "Case9: idle buckets must be evicted after TTL, remaining=" + shield.rateBucketSize());
  }

  private static void seedMainlinePlayerAndAction(
      P12WaveStateDao dao, long matchId, int charId, int grantedStones,
      boolean hasManualAction, long nowMillis) {
    dao.runAtomic(true, conn -> {
      try (PreparedStatement pm = conn.prepareStatement(
          "INSERT OR REPLACE INTO minigame_match "
              + "(match_id, party_id, mode_type, board_index, state, host_id, started_at, created_at) "
              + "VALUES (?, 'P_TEST', 1, 1, 'PLAYING', ?, ?, ?)")) {
        pm.setLong(1, matchId);
        pm.setInt(2, charId);
        pm.setLong(3, nowMillis);
        pm.setLong(4, nowMillis);
        pm.executeUpdate();
      }
      try (PreparedStatement pp = conn.prepareStatement(
          "INSERT OR REPLACE INTO minigame_player "
              + "(match_id, character_id, player_name, granted_tile_stones, updated_at) "
              + "VALUES (?, ?, ?, ?, ?)")) {
        pp.setLong(1, matchId);
        pp.setInt(2, charId);
        pp.setString(3, "P" + charId);
        pp.setInt(4, grantedStones);
        pp.setLong(5, nowMillis);
        pp.executeUpdate();
      }
      try (PreparedStatement pr = conn.prepareStatement(
          "INSERT INTO minigame_round_log "
              + "(match_id, round_number, character_id, dice_roll, prev_position, new_position, "
              + "delta_score, is_auto_timeout, created_at) VALUES (?, 1, ?, 3, 0, 3, 10, ?, ?)")) {
        pr.setLong(1, matchId);
        pr.setInt(2, charId);
        pr.setInt(3, hasManualAction ? 0 : 1);
        pr.setLong(4, nowMillis + 1_000L);
        pr.executeUpdate();
      }
      return null;
    });
  }

  private static void initStockAndCharacterSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character ("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, "
          + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO game_character(id, account_id, gold, dia) VALUES "
          + "(101, 1001, 0, 0), (102, 1002, 0, 0), "
          + "(201, 2001, 0, 0), (202, 2002, 0, 0), "
          + "(301, 3001, 0, 0), (302, 3002, 0, 0), "
          + "(401, 4001, 0, 0), (402, 4001, 0, 0), "
          + "(501, 5001, 0, 0), (502, 5002, 0, 0), (503, 5003, 0, 0), (599, 5099, 0, 0), "
          + "(601, 6001, 0, 0), (602, 6002, 0, 0), (603, 6003, 0, 0), "
          + "(604, 6004, 0, 0), (605, 6005, 0, 0), (606, 6006, 0, 0)");

      st.execute("CREATE TABLE inventory_tab_map ("
          + "tab_value INTEGER PRIMARY KEY, code TEXT NOT NULL, scope TEXT NOT NULL DEFAULT 'CHAR')");
      st.execute("INSERT INTO inventory_tab_map(tab_value, code, scope) VALUES (1, 'MATERIAL', 'CHAR')");

      st.execute("CREATE TABLE character_inventory_expansion ("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");

      st.execute("CREATE TABLE ItemInfo ("
          + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, BindType TEXT DEFAULT 'BIND', "
          + "InventoryTab TEXT NOT NULL, MarketCategory TEXT DEFAULT '', "
          + "ItemLevel INTEGER DEFAULT 1, Grade TEXT DEFAULT 'RARE', "
          + "MaxStackCount INTEGER DEFAULT 999, MaxPossessionLimit INTEGER DEFAULT 0, "
          + "EquipInfo_MaxDurability REAL DEFAULT 0)");
      st.execute("INSERT INTO ItemInfo(row_id, Id, InventoryTab, Grade, MaxStackCount) "
          + "VALUES (1, 'Event_Bind_EnhanceStone', 'MATERIAL', 'RARE', 999)");

      st.execute("CREATE TABLE character_inventory ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
          + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
          + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, "
          + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, "
          + "grade TEXT DEFAULT '', durability REAL DEFAULT 0, "
          + "stack_count INTEGER NOT NULL, equipped INTEGER DEFAULT 0, "
          + "tab INTEGER NOT NULL, enhance_level INTEGER DEFAULT 0, "
          + "option_choice TEXT DEFAULT '', expire_time TEXT DEFAULT '')");
    }
  }

  private static int countInventoryItem(P12WaveStateDao dao, int characterId, String itemId) {
    return dao.runRead(conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
              + "WHERE character_id=? AND item_id=?")) {
        ps.setInt(1, characterId);
        ps.setString(2, itemId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getInt(1) : 0;
        }
      }
    });
  }

  private static Long toLong(Object value) {
    if (value instanceof Number n) {
      return n.longValue();
    }
    return null;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
    assertions++;
  }

  private static void deleteRecursively(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // Best-effort temp cleanup
        }
      });
    }
  }
}
