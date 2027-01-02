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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l007.L007ActionAntiCheatShield.RejectReason;
import org.jfzr.expansion.l007.L007ActionAntiCheatShield.ShieldDecision;
import org.jfzr.expansion.l007.L007TileRewardEscrow.SettlementOutcome;
import org.jfzr.expansion.l007.L007TileRewardEscrow.StageResult;
import org.jfzr.feature.P12SocialService;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.PartyMiniGameBroadcaster;
import org.jfzr.pvp.PartyMiniGameService;
import org.jfzr.session.Session;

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
      testCase6EndToEndNoRoomAndMalformedPacketsZeroWrites(dao, engine);
      testCase7EndToEndInRoomRateLimitAndSingleWriteTxn(dao, engine);
      testCase8HandlePacketDiceDecoupledFromPredictableFormula(dao);
      testCase9ActiveMatchIndexLifecycleAndSelfHealing(dao, engine);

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

    // Seed an active match for char 501 (not 599) before capturing write commit baseline
    long activeMatchId = PartyMiniGameService.autoMatch(dao, 501, "P501", 1);
    check(activeMatchId > 0L, "Case3: seeded active match for char 501");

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

  // Case 6: 端到端无房角色与畸形包（经 PartyAndRankActivity 与 PartyMiniGameService.handlePacket）严格 0 写
  private static void testCase6EndToEndNoRoomAndMalformedPacketsZeroWrites(
      P12WaveStateDao dao, SqliteWriteBatchEngine engine) {
    int noRoomChar = 599;
    PartyMiniGameService.resetAntiCheatState(noRoomChar);
    Session noRoomSession = makeSession(noRoomChar, 5099L, "acc5099");
    Session invalidSession = makeSession(0, 0L, "guest");
    AtomicLong clock = new AtomicLong(UTC_DAY_BASE + 20_000_000L);
    PartyMiniGameService.setClock(clock::get);
    try {
      long commitsBefore = engine.commits();

      int[] nonMatchOps = {
          PartyMiniGameService.OP_START,
          PartyMiniGameService.OP_READY,
          PartyMiniGameService.OP_SELECT_MODE,
          PartyMiniGameService.OP_ACTION,
          PartyMiniGameService.OP_GOAL_EVENT_STAGE,
          PartyMiniGameService.OP_END_EVENT_STAGE
      };

      // 6a. characterId <= 0 rejected immediately at PartyAndRankActivity route
      for (int badCharId : new int[] {0, -1}) {
        for (int op : nonMatchOps) {
          Map<String, Object> ov = new LinkedHashMap<>();
          P12SocialService.handleWave3(
              dao, badCharId, invalidSession, "PartyMiniGameSystem", new Packet(op, new byte[0]), ov);
          check(Integer.valueOf(1).equals(ov.get("Result")),
              "Case6: badCharId=" + badCharId + " op=0x" + Integer.toHexString(op) + " must return Result=1");
        }
        Map<String, Object> ovAuto = new LinkedHashMap<>();
        P12SocialService.handleWave3(
            dao, badCharId, invalidSession, "PartyMiniGameSystem",
            new Packet(PartyMiniGameService.OP_AUTO_MATCHING, new byte[0]), ovAuto);
        check(Integer.valueOf(1).equals(ovAuto.get("Result")),
            "Case6: badCharId=" + badCharId + " OP_AUTO_MATCHING must return Result=1");
      }

      // 6b. Malformed payloads across all 6 non-matching opcodes
      Object[][] malformedCases = {
          {PartyMiniGameService.OP_START, new byte[] {1, 2}},
          {PartyMiniGameService.OP_START, new PacketWriter().u32(-1).toByteArray()},
          {PartyMiniGameService.OP_READY, new byte[] {1, 2}},
          {PartyMiniGameService.OP_READY, new byte[] {2}},
          {PartyMiniGameService.OP_SELECT_MODE, new byte[] {1, 2}},
          {PartyMiniGameService.OP_SELECT_MODE, new PacketWriter().u32(0).toByteArray()},
          {PartyMiniGameService.OP_SELECT_MODE, new PacketWriter().u32(1001).toByteArray()},
          {PartyMiniGameService.OP_ACTION, new byte[] {1, 2}},
          {PartyMiniGameService.OP_ACTION, new PacketWriter().u32(-1).toByteArray()},
          {PartyMiniGameService.OP_ACTION, new PacketWriter().u32(2).toByteArray()},
          {PartyMiniGameService.OP_ACTION, new PacketWriter().u32(999).toByteArray()},
          {PartyMiniGameService.OP_GOAL_EVENT_STAGE, new byte[] {1, 2}},
          {PartyMiniGameService.OP_GOAL_EVENT_STAGE,
              new PacketWriter().u32(Float.floatToRawIntBits(-1.5f)).toByteArray()},
          {PartyMiniGameService.OP_GOAL_EVENT_STAGE,
              new PacketWriter().u32(Float.floatToRawIntBits(Float.NaN)).toByteArray()},
          {PartyMiniGameService.OP_END_EVENT_STAGE, new byte[] {1, 2}},
          {PartyMiniGameService.OP_END_EVENT_STAGE, new byte[] {2}}
      };
      for (Object[] mc : malformedCases) {
        int op = (Integer) mc[0];
        byte[] body = (byte[]) mc[1];
        clock.addAndGet(500L);
        Map<String, Object> ov = new LinkedHashMap<>();
        PartyMiniGameService.handlePacket(dao, noRoomChar, noRoomSession, new Packet(op, body), ov);
        check(Integer.valueOf(1).equals(ov.get("Result")),
            "Case6: malformed op=0x" + Integer.toHexString(op) + " must return Result=1");
        if (op == PartyMiniGameService.OP_GOAL_EVENT_STAGE
            || op == PartyMiniGameService.OP_END_EVENT_STAGE) {
          check(Boolean.TRUE.equals(ov.get("zenith.suppressUnresolvedReply")),
              "Case6: malformed op=0x" + Integer.toHexString(op) + " preserves suppressUnresolvedReply");
        }
      }

      // 6c. Valid empty payloads for all 6 non-matching opcodes from no-room character
      for (int op : nonMatchOps) {
        clock.addAndGet(500L);
        Map<String, Object> ov = new LinkedHashMap<>();
        P12SocialService.handleWave3(
            dao, noRoomChar, noRoomSession, "PartyMiniGameSystem", new Packet(op, new byte[0]), ov);
        check(Integer.valueOf(1).equals(ov.get("Result")),
            "Case6: no-room valid empty op=0x" + Integer.toHexString(op) + " must return Result=1");
        if (op == PartyMiniGameService.OP_GOAL_EVENT_STAGE
            || op == PartyMiniGameService.OP_END_EVENT_STAGE) {
          check(Boolean.TRUE.equals(ov.get("zenith.suppressUnresolvedReply")),
              "Case6: no-room op=0x" + Integer.toHexString(op) + " preserves suppressUnresolvedReply");
        }
      }

      long commitsAfter = engine.commits();
      check(commitsAfter == commitsBefore,
          "Case6: all no-room/malformed/invalid-char packets must trigger strictly 0 SQLite writes"
              + " (before=" + commitsBefore + ", after=" + commitsAfter + ")");
    } finally {
      PartyMiniGameService.resetClock();
      PartyMiniGameService.resetAntiCheatState(noRoomChar);
    }
  }

  // Case 7: 房内冷却/频控拦截 0 写，合法 SelectMode/Action/Goal/End 每包最多 1 次写事务
  private static void testCase7EndToEndInRoomRateLimitAndSingleWriteTxn(
      P12WaveStateDao dao, SqliteWriteBatchEngine engine) {
    int c1 = 701;
    int c2 = 702;
    PartyMiniGameService.resetAntiCheatState(c1);
    PartyMiniGameService.resetAntiCheatState(c2);
    Session s1 = makeSession(c1, 7001L, "acc7001");
    Session s2 = makeSession(c2, 7002L, "acc7002");
    AtomicLong clock = new AtomicLong(UTC_DAY_BASE + 30_000_000L);
    PartyMiniGameService.setClock(clock::get);
    try {
      long matchId = PartyMiniGameService.autoMatch(dao, c1, "P701", 7);
      check(PartyMiniGameService.autoMatch(dao, c2, "P702", 7) == matchId,
          "Case7: 701 and 702 matched into same lobby");

      // SelectMode <= 1 write commit
      long cBefore = engine.commits();
      Map<String, Object> ovSel = new LinkedHashMap<>();
      PartyMiniGameService.handlePacket(
          dao, c1, s1,
          new Packet(PartyMiniGameService.OP_SELECT_MODE, new PacketWriter().u32(2).toByteArray()),
          ovSel);
      check(Integer.valueOf(0).equals(ovSel.get("Result")), "Case7: OP_SELECT_MODE succeeded");
      check(engine.commits() - cBefore <= 1L,
          "Case7: OP_SELECT_MODE must trigger <= 1 write commit, got=" + (engine.commits() - cBefore));

      // Ready & Start <= 1 write commit each
      for (Session s : new Session[] {s1, s2}) {
        long rb = engine.commits();
        Map<String, Object> ovR = new LinkedHashMap<>();
        PartyMiniGameService.handlePacket(
            dao, s.characterId(), s,
            new Packet(PartyMiniGameService.OP_READY, new byte[] {1}), ovR);
        check(Integer.valueOf(0).equals(ovR.get("Result")), "Case7: OP_READY succeeded");
        check(engine.commits() - rb <= 1L, "Case7: OP_READY <= 1 write commit");
      }
      long sb = engine.commits();
      Map<String, Object> ovStart = new LinkedHashMap<>();
      PartyMiniGameService.handlePacket(
          dao, c1, s1, new Packet(PartyMiniGameService.OP_START, new byte[0]), ovStart);
      check(Integer.valueOf(0).equals(ovStart.get("Result")), "Case7: OP_START succeeded");
      check(engine.commits() - sb <= 1L, "Case7: OP_START <= 1 write commit");

      // Valid OP_ACTION <= 1 write commit (even with publishChangedEventPoints -> loadMatchScores)
      clock.addAndGet(500L);
      long ab = engine.commits();
      Map<String, Object> ovAct = new LinkedHashMap<>();
      PartyMiniGameService.handlePacket(
          dao, c1, s1,
          new Packet(PartyMiniGameService.OP_ACTION, new PacketWriter().u32(0).toByteArray()),
          ovAct);
      check(Integer.valueOf(0).equals(ovAct.get("Result")), "Case7: first OP_ACTION succeeded");
      check(engine.commits() - ab <= 1L,
          "Case7: OP_ACTION must trigger <= 1 write commit, got=" + (engine.commits() - ab));

      // Rapid-fire OP_ACTION within 400ms -> blocked with Result=1 and 0 writes
      clock.addAndGet(100L);
      long rapidBefore = engine.commits();
      Map<String, Object> ovRapid = new LinkedHashMap<>();
      PartyMiniGameService.handlePacket(
          dao, c1, s1,
          new Packet(PartyMiniGameService.OP_ACTION, new PacketWriter().u32(0).toByteArray()),
          ovRapid);
      check(Integer.valueOf(1).equals(ovRapid.get("Result")),
          "Case7: rapid OP_ACTION within 400ms rejected with Result=1");
      check(engine.commits() == rapidBefore,
          "Case7: rapid OP_ACTION blocked with strictly 0 write commits");

      // Sliding-window burst (>10 guarded requests in 10s window) -> 11th blocked with 0 writes
      // c1 already used 1 slot in the 10s window (the first OP_ACTION above); send 9 more spaced 500ms apart
      for (int i = 0; i < 9; i++) {
        clock.addAndGet(500L);
        Map<String, Object> ovFill = new LinkedHashMap<>();
        PartyMiniGameService.handlePacket(
            dao, c1, s1, new Packet(PartyMiniGameService.OP_GOAL_EVENT_STAGE, new byte[0]), ovFill);
      }
      clock.addAndGet(500L);
      long burstBefore = engine.commits();
      Map<String, Object> ovBurst = new LinkedHashMap<>();
      PartyMiniGameService.handlePacket(
          dao, c1, s1,
          new Packet(PartyMiniGameService.OP_ACTION, new PacketWriter().u32(0).toByteArray()),
          ovBurst);
      check(Integer.valueOf(1).equals(ovBurst.get("Result")),
          "Case7: 11th guarded packet in 10s window rejected with Result=1");
      check(engine.commits() == burstBefore,
          "Case7: rate-limited burst packet blocked with strictly 0 write commits");

      // Reset bucket and advance to lap completion, then test OP_GOAL_EVENT_STAGE and OP_END_EVENT_STAGE <= 1 write
      PartyMiniGameService.resetAntiCheatState(c1);
      PartyMiniGameService.resetAntiCheatState(c2);
      // After c1's first action, it is c2's turn; alternate deterministic moves until c1 completes a lap
      PartyMiniGameService.performAction(dao, matchId, c2, 6, clock.addAndGet(100L));
      for (int i = 0; i < 4; i++) {
        PartyMiniGameService.performAction(dao, matchId, c1, 6, clock.addAndGet(100L));
        PartyMiniGameService.performAction(dao, matchId, c2, 6, clock.addAndGet(100L));
      }

      long gb = engine.commits();
      Map<String, Object> ovGoal = new LinkedHashMap<>();
      PartyMiniGameService.handlePacket(
          dao, c1, s1, new Packet(PartyMiniGameService.OP_GOAL_EVENT_STAGE, new byte[0]), ovGoal);
      check(Integer.valueOf(0).equals(ovGoal.get("Result")), "Case7: OP_GOAL_EVENT_STAGE succeeded");
      check(engine.commits() - gb <= 1L,
          "Case7: OP_GOAL_EVENT_STAGE must trigger <= 1 write commit, got=" + (engine.commits() - gb));

      // Short match (<10s from start) settles with 0 reward gold -> strictly 1 write commit
      long eb = engine.commits();
      Map<String, Object> ovEnd = new LinkedHashMap<>();
      PartyMiniGameService.handlePacket(
          dao, c1, s1, new Packet(PartyMiniGameService.OP_END_EVENT_STAGE, new byte[0]), ovEnd);
      check(Integer.valueOf(0).equals(ovEnd.get("Result")), "Case7: OP_END_EVENT_STAGE succeeded");
      check(engine.commits() - eb <= 1L,
          "Case7: OP_END_EVENT_STAGE must trigger <= 1 write commit, got=" + (engine.commits() - eb));

      // Subsequent OP_END_EVENT_STAGE after settlement rejected at read-only layer with 0 writes
      long dupBefore = engine.commits();
      Map<String, Object> ovDup = new LinkedHashMap<>();
      PartyMiniGameService.handlePacket(
          dao, c1, s1, new Packet(PartyMiniGameService.OP_END_EVENT_STAGE, new byte[0]), ovDup);
      check(Integer.valueOf(1).equals(ovDup.get("Result"))
          && Boolean.TRUE.equals(ovDup.get("zenith.suppressUnresolvedReply")),
          "Case7: post-settlement OP_END_EVENT_STAGE rejected with Result=1 + suppressUnresolvedReply");
      check(engine.commits() == dupBefore,
          "Case7: post-settlement OP_END_EVENT_STAGE triggers strictly 0 write commits");
    } finally {
      PartyMiniGameService.resetClock();
      PartyMiniGameService.resetAntiCheatState(c1);
      PartyMiniGameService.resetAntiCheatState(c2);
    }
  }

  // Case 8: handlePacket OP_ACTION 掷骰来自 SecureRandom，与时间戳异或公式解耦；直接单测仍保留 1..6 确定性
  private static void testCase8HandlePacketDiceDecoupledFromPredictableFormula(P12WaveStateDao dao) {
    int c1 = 703;
    int c2 = 704;
    Session s1 = makeSession(c1, 7003L, "acc7003");
    Session s2 = makeSession(c2, 7004L, "acc7004");
    long fixedNow = UTC_DAY_BASE + 40_000_000L;
    PartyMiniGameService.setClock(() -> fixedNow);
    try {
      int predictableC1 = 1 + (int) (Math.abs((fixedNow ^ (c1 * 31L)) % 6L));
      int predictableC2 = 1 + (int) (Math.abs((fixedNow ^ (c2 * 31L)) % 6L));
      int deviations = 0;
      int samples = 0;

      for (int m = 0; m < 4; m++) {
        PartyMiniGameService.resetAntiCheatState(c1);
        PartyMiniGameService.resetAntiCheatState(c2);
        long matchId = PartyMiniGameService.autoMatch(dao, c1, "P703", 3);
        check(PartyMiniGameService.autoMatch(dao, c2, "P704", 3) == matchId, "Case8: pair matched");
        check(PartyMiniGameService.setReady(dao, matchId, c1, true), "Case8: c1 ready");
        check(PartyMiniGameService.setReady(dao, matchId, c2, true), "Case8: c2 ready");
        check(PartyMiniGameService.startMatch(dao, matchId, c1, fixedNow), "Case8: started");

        for (int turn = 0; turn < 4; turn++) {
          PartyMiniGameService.resetAntiCheatState(c1);
          Map<String, Object> ov1 = new LinkedHashMap<>();
          PartyMiniGameService.handlePacket(
              dao, c1, s1, new Packet(PartyMiniGameService.OP_ACTION, new byte[0]), ov1);
          check(Integer.valueOf(0).equals(ov1.get("Result")), "Case8: c1 action ok");
          int roll1 = ((Number) ov1.get("DiceNumber")).intValue();
          check(roll1 >= 1 && roll1 <= 6, "Case8: c1 roll in [1,6]");
          if (roll1 != predictableC1) {
            deviations++;
          }
          samples++;

          PartyMiniGameService.resetAntiCheatState(c2);
          Map<String, Object> ov2 = new LinkedHashMap<>();
          PartyMiniGameService.handlePacket(
              dao, c2, s2, new Packet(PartyMiniGameService.OP_ACTION, new byte[0]), ov2);
          check(Integer.valueOf(0).equals(ov2.get("Result")), "Case8: c2 action ok");
          int roll2 = ((Number) ov2.get("DiceNumber")).intValue();
          check(roll2 >= 1 && roll2 <= 6, "Case8: c2 roll in [1,6]");
          if (roll2 != predictableC2) {
            deviations++;
          }
          samples++;
        }

        // Verify direct performAction with explicit 1..6 preserves deterministic test roll
        var det = PartyMiniGameService.performAction(dao, matchId, c1, 4, fixedNow);
        check(det.diceRoll() == 4, "Case8: explicit requestedRoll=4 stays deterministic");
        PartyMiniGameService.onDisconnect(dao, c1);
        PartyMiniGameService.onDisconnect(dao, c2);
      }

      check(samples == 32 && deviations > 0,
          "Case8: SecureRandom handlePacket rolls must decouple from predictable formula (deviations="
              + deviations + "/" + samples + ")");
    } finally {
      PartyMiniGameService.resetClock();
      PartyMiniGameService.resetAntiCheatState(c1);
      PartyMiniGameService.resetAntiCheatState(c2);
    }
  }

  // Case 9: activeMatchIndex 在断线、踢人、结算、超时清理、启动清理与外部改库陈旧缓存下保持一致
  private static void testCase9ActiveMatchIndexLifecycleAndSelfHealing(
      P12WaveStateDao dao, SqliteWriteBatchEngine engine) {
    int c1 = 705;
    int c2 = 706;
    Session s1 = makeSession(c1, 7005L, "acc7005");
    L007ActionAntiCheatShield shield = L007ActionAntiCheatShield.shared();
    long t0 = UTC_DAY_BASE + 50_000_000L;
    PartyMiniGameService.setClock(() -> t0);
    try {
      PartyMiniGameService.resetAntiCheatState(c1);
      PartyMiniGameService.resetAntiCheatState(c2);

      // 9a. Disconnect (partial then early close)
      long mDc = PartyMiniGameService.autoMatch(dao, c1, "P705", 4);
      check(PartyMiniGameService.autoMatch(dao, c2, "P706", 4) == mDc, "Case9a: matched");
      check(shield.resolveActiveMatchReadOnly(null, c1) == mDc
          && shield.resolveActiveMatchReadOnly(null, c2) == mDc,
          "Case9a: autoMatch populates activeMatchIndex");
      PartyMiniGameService.onDisconnect(dao, c1);
      check(shield.resolveActiveMatchReadOnly(null, c1) == 0L
          && shield.resolveActiveMatchReadOnly(null, c2) == mDc,
          "Case9a: non-closing disconnect clears only departed player");
      PartyMiniGameService.onDisconnect(dao, c2);
      check(shield.resolveActiveMatchReadOnly(null, c2) == 0L,
          "Case9a: closing disconnect clears match index");

      // 9b. Kick player (closing playing match clears both players)
      long mKick = PartyMiniGameService.autoMatch(dao, c1, "P705", 4);
      check(PartyMiniGameService.autoMatch(dao, c2, "P706", 4) == mKick, "Case9b: matched");
      check(PartyMiniGameService.setReady(dao, mKick, c1, true), "Case9b: c1 ready");
      check(PartyMiniGameService.setReady(dao, mKick, c2, true), "Case9b: c2 ready");
      check(PartyMiniGameService.startMatch(dao, mKick, c1, t0), "Case9b: started");
      check(PartyMiniGameService.kickPlayer(dao, mKick, c2), "Case9b: kicked c2");
      check(shield.resolveActiveMatchReadOnly(null, c1) == 0L
          && shield.resolveActiveMatchReadOnly(null, c2) == 0L,
          "Case9b: early-close kick clears all players in match");

      // 9c. Timeout cleanup (lobby unready kick + playing match timeout settlement)
      long mLobbyTo = PartyMiniGameService.autoMatch(dao, c1, "P705", 4);
      check(PartyMiniGameService.autoMatch(dao, c2, "P706", 4) == mLobbyTo, "Case9c: lobby matched");
      check(PartyMiniGameService.setReady(dao, mLobbyTo, c1, true), "Case9c: c1 ready only");
      PartyMiniGameService.processTimeouts(dao, t0 + 70_000L);
      check(shield.resolveActiveMatchReadOnly(null, c2) == 0L
          && shield.resolveActiveMatchReadOnly(null, c1) == mLobbyTo,
          "Case9c: lobby timeout unregisters kicked unready member c2, keeps ready c1");
      PartyMiniGameService.onDisconnect(dao, c1);
      check(shield.resolveActiveMatchReadOnly(null, c1) == 0L, "Case9c: c1 cleaned");

      long mPlayTo = PartyMiniGameService.autoMatch(dao, c1, "P705", 4);
      check(PartyMiniGameService.autoMatch(dao, c2, "P706", 4) == mPlayTo, "Case9c: play matched");
      check(PartyMiniGameService.setReady(dao, mPlayTo, c1, true), "Case9c: c1 ready");
      check(PartyMiniGameService.setReady(dao, mPlayTo, c2, true), "Case9c: c2 ready");
      check(PartyMiniGameService.startMatch(dao, mPlayTo, c1, t0), "Case9c: play started");
      PartyMiniGameService.processTimeouts(dao, t0 + 200_000L);
      check(shield.resolveActiveMatchReadOnly(null, c1) == 0L
          && shield.resolveActiveMatchReadOnly(null, c2) == 0L,
          "Case9c: playing timeout settlement clears match index");

      // 9d. Startup stale match cleanup + immediate rematch
      long mStartup = PartyMiniGameService.autoMatch(dao, c1, "P705", 4);
      check(shield.resolveActiveMatchReadOnly(null, c1) == mStartup, "Case9d: indexed before startup");
      check(PartyMiniGameService.cleanupStaleMatchesOnStartup(dao, t0 + 210_000L) >= 1,
          "Case9d: startup cleaned stale match");
      check(shield.resolveActiveMatchReadOnly(null, c1) == 0L,
          "Case9d: startup cleanup clears activeMatchIndex");
      long mRematch = PartyMiniGameService.autoMatch(dao, c1, "P705", 4);
      check(mRematch > mStartup && shield.resolveActiveMatchReadOnly(null, c1) == mRematch,
          "Case9d: seamless rematch updates activeMatchIndex to new matchId");

      // 9e. Stale-cache self-healing when DB is externally marked ENDED
      dao.runAtomic(true, conn -> {
        try (PreparedStatement up = conn.prepareStatement(
            "UPDATE minigame_match SET state='ENDED', reward_granted=1 WHERE match_id=?")) {
          up.setLong(1, mRematch);
          up.executeUpdate();
        }
        return null;
      });
      check(shield.resolveActiveMatchReadOnly(null, c1) == mRematch,
          "Case9e: simulated stale cache still points to externally ended match");
      Map<String, Object> ovStale = new LinkedHashMap<>();
      PartyMiniGameService.handlePacket(
          dao, c1, s1, new Packet(PartyMiniGameService.OP_ACTION, new byte[0]), ovStale);
      check(Integer.valueOf(1).equals(ovStale.get("Result")),
          "Case9e: stale-cache OP_ACTION rejected with Result=1");
      check(shield.resolveActiveMatchReadOnly(null, c1) == 0L,
          "Case9e: write-txn rejection self-heals stale activeMatchIndex");

      PartyMiniGameService.setClock(() -> t0 + 1_000L);
      long commitsBefore = engine.commits();
      Map<String, Object> ovAfterHeal = new LinkedHashMap<>();
      PartyMiniGameService.handlePacket(
          dao, c1, s1, new Packet(PartyMiniGameService.OP_ACTION, new byte[0]), ovAfterHeal);
      check(Integer.valueOf(1).equals(ovAfterHeal.get("Result")),
          "Case9e: subsequent OP_ACTION rejected at read-only layer");
      check(engine.commits() == commitsBefore,
          "Case9e: after self-healing, subsequent OP_ACTION triggers 0 writes");
    } finally {
      PartyMiniGameService.resetClock();
      PartyMiniGameService.resetAntiCheatState(c1);
      PartyMiniGameService.resetAntiCheatState(c2);
    }
  }

  private static Session makeSession(int charId, long accountId, String accountName) {
    Session session = new Session("l007-mg-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.playerSerial(charId);
    session.account(accountName);
    return session;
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
          + "(701, 7001, 0, 0), (702, 7002, 0, 0), (703, 7003, 0, 0), "
          + "(704, 7004, 0, 0), (705, 7005, 0, 0), (706, 7006, 0, 0)");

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
