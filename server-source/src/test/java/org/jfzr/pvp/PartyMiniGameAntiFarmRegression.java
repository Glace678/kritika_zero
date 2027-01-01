// 【模块职责】验证组队小游戏同账号互斥、最短计奖时长、60 秒账号冷却、UTC 日上限与既有结算契约。
// 【上游入口与下游输出】在独立临时 SQLite 库中通过 P12WaveRouter 与 PartyMiniGameService 验证落库及回包。
// 【线程模型与不变量】单 JVM 隔离临时库，关闭前释放 P12WaveRouter 批写引擎并清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 PartyMiniGameService 匹配或奖励规则后运行本回归与 PhaseEPvpRaidRegression。
package org.jfzr.pvp;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class PartyMiniGameAntiFarmRegression {
  private static final long UTC_DAY_BASE = 1_735_689_600_000L; // 2025-01-01T00:00:00Z
  private static int assertions;

  private PartyMiniGameAntiFarmRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("minigame-antifarm-");
    Path dbPath = tempDir.resolve("minigame_antifarm.db");
    Database db = new Database(dbPath.toString());
    try {
      initSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      testSameAccountRouterRejection(db, dao);
      testSameAccountSettlementFallback(dao);
      testShortDurationZeroRewardViaRouter(db, dao);
      testCooldownAndRecovery(dao);
      testSameAccountAltSharesCooldownAndDailyCap(dao);
      testIdempotencyAfkTimeoutAndRandomRoll(dao);
      testTileRewardEarlyDisconnectZeroGrant(dao);
      testTileRewardBlockedByAntiFarmCaps(dao);
      testTileRewardNormalSettlementCapSyncAndIdempotency(dao);
      testFullAfkTimeoutAndBroadcastCleanup(dao);
      testFullAfkMaxRoundsZeroReward(dao);
      testMixedManualAndAfkMatch(dao);
      testLobbyReadyTimeoutBroadcastAndCleanup(dao);
      testLegacyRoundLogSchemaUpgrade(tempDir);
      testManualEndStageRoomInventorySyncAndGameContext(dao, tempDir);
      testTimeoutSettlementRoomInventorySyncOnlineAndOffline(dao, tempDir);
      testTileRewardActionOrderNoPrematureAndNoFakeGold(db, dao);
      System.out.println(
          "PASS: PartyMiniGameAntiFarmRegression (" + assertions + " assertions passed)");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      deleteRecursively(tempDir);
    }
  }

  private static void initSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character ("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, "
          + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO game_character(id, account_id, gold, dia) VALUES "
          + "(101, 1001, 0, 0), (102, 1001, 0, 0), (103, 1001, 0, 0), "
          + "(201, 2001, 0, 0), (202, 2002, 0, 0), "
          + "(301, 3001, 0, 0), (302, 3002, 0, 0), "
          + "(401, 4001, 0, 0), (402, 4001, 0, 0), (403, 4002, 0, 0), "
          + "(501, 5001, 0, 0), (502, 5002, 0, 0), (503, 5003, 0, 0), (504, 5004, 0, 0), "
          + "(601, 6001, 0, 0), (602, 6002, 0, 0), (603, 6003, 0, 0), (604, 6004, 0, 0), "
          + "(605, 6005, 0, 0), (606, 6005, 0, 0), (607, 6007, 0, 0), (608, 6008, 0, 0), "
          + "(609, 6009, 0, 0), (610, 6010, 0, 0), "
          + "(701, 7001, 0, 0), (702, 7002, 0, 0), (703, 7003, 0, 0), (704, 7004, 0, 0), "
          + "(705, 7005, 0, 0), (706, 7006, 0, 0), "
          + "(801, 8001, 0, 0), (802, 8002, 0, 0), (803, 8003, 0, 0), (804, 8004, 0, 0), "
          + "(805, 8005, 0, 0), (806, 8006, 0, 0), (807, 8007, 0, 0)");
      st.execute("CREATE TABLE ItemInfo("
          + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL, "
          + "MaxStackCount INTEGER NOT NULL, MaxPossessionLimit INTEGER NOT NULL, "
          + "Grade TEXT NOT NULL, EquipInfo_MaxDurability REAL NOT NULL)");
      st.execute("CREATE TABLE inventory_tab_map("
          + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL DEFAULT 'ACCOUNT')");
      st.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
          + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
          + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL, "
          + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, "
          + "grade TEXT NOT NULL, durability REAL NOT NULL, "
          + "stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL, tab INTEGER NOT NULL, "
          + "option_choice TEXT NOT NULL DEFAULT '')");
      st.execute("INSERT INTO inventory_tab_map(code, tab_value, scope) VALUES('CONSUME', 2, 'ACCOUNT')");
      st.execute("INSERT INTO ItemInfo(row_id, Id, InventoryTab, MaxStackCount, "
          + "MaxPossessionLimit, Grade, EquipInfo_MaxDurability) "
          + "VALUES(7001, 'Event_Bind_EnhanceStone', 'CONSUME', 999, 999, 'COMMON', 0.0)");
    }
  }

  private static void testSameAccountRouterRejection(Database db, P12WaveStateDao dao)
      throws Exception {
    Session sA = makeSession(101, 1001L, "acc1001");
    Session sB = makeSession(102, 1001L, "acc1001");

    Map<String, Object> rA = dispatchPacket(db, sA, PartyMiniGameService.OP_AUTO_MATCHING);
    check(resultCode(rA) == 0, "char 101 autoMatch succeeds via P12WaveRouter");

    Map<String, Object> rB = dispatchPacket(db, sB, PartyMiniGameService.OP_AUTO_MATCHING);
    check(resultCode(rB) == 1, "same-account char 102 autoMatch rejected with Result=1");

    check(queryLong(dao, "SELECT COUNT(*) FROM minigame_player WHERE character_id=101") == 1L,
        "char 101 exists in minigame_player");
    check(queryLong(dao, "SELECT COUNT(*) FROM minigame_player WHERE character_id=102") == 0L,
        "char 102 NOT inserted into minigame_player");
    check(goldOf(dao, 101) == 0L && goldOf(dao, 102) == 0L,
        "same-account rejection grants zero gold");

    // Clean up char 101 lobby via disconnect so subsequent tests stay isolated
    PartyMiniGameService.onDisconnect(dao, 101);
  }

  private static void testSameAccountSettlementFallback(P12WaveStateDao dao) throws Exception {
    long matchId = PartyMiniGameService.autoMatch(dao, 101, "A1", 9);
    check(matchId > 0L, "fallback lobby created");
    // Simulate abnormal bypass inserting same-account char 102 directly into the same match
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO minigame_player(match_id,character_id,player_name,is_ready,updated_at) "
              + "VALUES(?,102,'A2',1,?)")) {
        ps.setLong(1, matchId);
        ps.setLong(2, UTC_DAY_BASE);
        ps.executeUpdate();
      }
      return null;
    });
    check(PartyMiniGameService.setReady(dao, matchId, 101, true), "101 ready");
    long startMs = UTC_DAY_BASE + 10_000L;
    check(PartyMiniGameService.startMatch(dao, matchId, 101, startMs), "fallback match started");
    playToLapGoal(dao, matchId, 101, 102, startMs + 1_000L);
    var res = PartyMiniGameService.endEventStage(dao, matchId, 101, startMs + 20_000L);
    check(res.newlySettled(), "same-account fallback still settles match");
    check("ENDED".equals(matchState(dao, matchId)), "fallback match ENDED");
    check(res.rankings().stream().allMatch(r -> r.rewardGold() == 0L),
        "same-account fallback forces reward_gold=0");
    check(goldOf(dao, 101) == 0L && goldOf(dao, 102) == 0L,
        "same-account fallback credits zero gold");
  }

  private static void testShortDurationZeroRewardViaRouter(Database db, P12WaveStateDao dao)
      throws Exception {
    Session s1 = makeSession(201, 2001L, "acc2001");
    Session s2 = makeSession(202, 2002L, "acc2002");

    check(resultCode(dispatchPacket(db, s1, PartyMiniGameService.OP_AUTO_MATCHING)) == 0,
        "201 matched");
    check(resultCode(dispatchPacket(db, s2, PartyMiniGameService.OP_AUTO_MATCHING)) == 0,
        "202 matched");
    long matchId = queryLong(dao,
        "SELECT match_id FROM minigame_player WHERE character_id=201 ORDER BY match_id DESC LIMIT 1");
    check(PartyMiniGameService.setReady(dao, matchId, 201, true), "201 ready");
    check(PartyMiniGameService.setReady(dao, matchId, 202, true), "202 ready");

    long liveStart = System.currentTimeMillis();
    check(PartyMiniGameService.startMatch(dao, matchId, 201, liveStart), "short match started");
    playToLapGoal(dao, matchId, 201, 202, liveStart + 50L);

    Map<String, Object> endReply = dispatchPacket(db, s1, PartyMiniGameService.OP_END_EVENT_STAGE);
    check(Boolean.TRUE.equals(endReply.get("IsFinalSector")),
        "short match OP_END_EVENT_STAGE emits reply with IsFinalSector=true");
    check("ENDED".equals(matchState(dao, matchId)), "short match state is ENDED");
    check(queryLong(dao,
        "SELECT SUM(reward_gold) FROM minigame_player WHERE match_id=" + matchId) == 0L,
        "short match reward_gold=0 for all players");
    check(goldOf(dao, 201) == 0L && goldOf(dao, 202) == 0L,
        "short match credits zero gold to game_character");

    // Also verify handlePacket overrides Result=0 (no suppression) on short-duration settlement
    long m2 = PartyMiniGameService.autoMatch(dao, 201, "P201", 8);
    check(PartyMiniGameService.autoMatch(dao, 202, "P202", 8) == m2, "second short pair matched");
    check(PartyMiniGameService.setReady(dao, m2, 201, true), "201 ready m2");
    check(PartyMiniGameService.setReady(dao, m2, 202, true), "202 ready m2");
    long start2 = System.currentTimeMillis();
    check(PartyMiniGameService.startMatch(dao, m2, 201, start2), "short match 2 started");
    playToLapGoal(dao, m2, 201, 202, start2 + 50L);
    Map<String, Object> ov = new java.util.LinkedHashMap<>();
    PartyMiniGameService.handlePacket(dao, 201, s1,
        new Packet(PartyMiniGameService.OP_END_EVENT_STAGE, new byte[0]), ov);
    check(Integer.valueOf(0).equals(ov.get("Result"))
        && !Boolean.TRUE.equals(ov.get("zenith.suppressUnresolvedReply")),
        "short match handlePacket returns Result=0 without suppression");
    check("ENDED".equals(matchState(dao, m2)), "short match 2 state is ENDED");
    check(goldOf(dao, 201) == 0L && goldOf(dao, 202) == 0L,
        "short match 2 credits zero gold");
  }

  private static void testCooldownAndRecovery(P12WaveStateDao dao) throws Exception {
    long t1Start = UTC_DAY_BASE + 100_000L;
    long t1End = t1Start + 15_000L;
    var r1 = playAndSettleMatch(dao, 301, 302, 2, t1Start, t1End);
    check(r1.newlySettled(), "match 1 settled");
    long g301After1 = goldOf(dao, 301);
    long g302After1 = goldOf(dao, 302);
    check(g301After1 > 0L && g302After1 > 0L, "match 1 (>=10s) grants normal gold");

    // Match 2 ends 30s after match 1 (< 60s cooldown) -> normal end, 0 gold
    long t2Start = t1End + 10_000L;
    long t2End = t1End + 30_000L;
    var r2 = playAndSettleMatch(dao, 301, 302, 2, t2Start, t2End);
    check(r2.newlySettled(), "match 2 inside cooldown still settles");
    check(r2.rankings().stream().allMatch(row -> row.rewardGold() == 0L),
        "match 2 inside cooldown returns rewardGold=0");
    check(goldOf(dao, 301) == g301After1 && goldOf(dao, 302) == g302After1,
        "match 2 inside cooldown credits 0 gold");

    // Match 3 ends >= 60s after match 1 -> rewards restored
    long t3Start = t1End + 45_000L;
    long t3End = t1End + PartyMiniGameService.MINIGAME_REWARD_COOLDOWN_MS;
    var r3 = playAndSettleMatch(dao, 301, 302, 2, t3Start, t3End);
    check(r3.newlySettled(), "match 3 after cooldown settled");
    check(goldOf(dao, 301) > g301After1 && goldOf(dao, 302) > g302After1,
        "match 3 after >=60s cooldown restores gold rewards");
  }

  private static void testSameAccountAltSharesCooldownAndDailyCap(P12WaveStateDao dao)
      throws Exception {
    long base = UTC_DAY_BASE + 1_000_000L;
    // Match 1 with account 4001 (char 401) vs account 4002 (char 403)
    var first = playAndSettleMatch(dao, 401, 403, 3, base, base + 15_000L);
    check(first.newlySettled() && goldOf(dao, 401) > 0L, "account 4001 match 1 rewarded");
    long firstEnd = base + 15_000L;

    // Switch to alt char 402 (same account 4001) within 60s cooldown -> must be capped to 0
    var altCooldown = playAndSettleMatch(dao, 402, 403, 3, firstEnd + 5_000L, firstEnd + 25_000L);
    check(altCooldown.newlySettled(), "alt cooldown match settled");
    check(goldOf(dao, 402) == 0L, "same-account alt 402 hits shared 60s cooldown");

    // Complete 9 more rewarded matches for account 4001 (alternating 401 and 402, spaced >= 120s)
    long cursor = firstEnd + 120_000L;
    for (int i = 2; i <= PartyMiniGameService.DAILY_REWARD_MATCH_LIMIT; i++) {
      int actor = (i % 2 == 0) ? 402 : 401;
      long prevGold = goldOf(dao, actor);
      var res = playAndSettleMatch(dao, actor, 403, 3, cursor, cursor + 15_000L);
      check(res.newlySettled(), "daily match " + i + " settled");
      check(goldOf(dao, actor) > prevGold, "daily match " + i + " rewarded");
      cursor += 120_000L;
    }

    // 11th match in same UTC day -> settles normally, 0 gold for account 4001 (and 4002)
    long gold401Before11 = goldOf(dao, 401);
    long gold403Before11 = goldOf(dao, 403);
    var match11 = playAndSettleMatch(dao, 401, 403, 3, cursor, cursor + 15_000L);
    check(match11.newlySettled(), "11th daily match still settles");
    check("ENDED".equals(matchState(dao, match11.matchId())), "11th daily match ENDED");
    check(match11.rankings().stream().allMatch(row -> row.rewardGold() == 0L),
        "11th daily match rewardGold=0");
    check(goldOf(dao, 401) == gold401Before11 && goldOf(dao, 403) == gold403Before11,
        "11th daily match credits 0 gold");

    // Next UTC day -> rewards restored
    long nextDayStart = UTC_DAY_BASE + 86_400_000L + 10_000L;
    var nextDay = playAndSettleMatch(dao, 401, 403, 3, nextDayStart, nextDayStart + 15_000L);
    check(nextDay.newlySettled() && goldOf(dao, 401) > gold401Before11,
        "next UTC day restores gold rewards");
  }

  private static void testIdempotencyAfkTimeoutAndRandomRoll(P12WaveStateDao dao) throws Exception {
    // 1) Duplicate settlement idempotency & server-side random roll on requestedRoll=0
    long matchId = PartyMiniGameService.autoMatch(dao, 501, "R1", 4);
    check(PartyMiniGameService.autoMatch(dao, 502, "R2", 4) == matchId, "501/502 matched");
    check(PartyMiniGameService.setReady(dao, matchId, 501, true), "501 ready");
    check(PartyMiniGameService.setReady(dao, matchId, 502, true), "502 ready");
    long startMs = UTC_DAY_BASE + 5_000_000L;
    check(PartyMiniGameService.startMatch(dao, matchId, 501, startMs), "random roll match started");

    var randomAction = PartyMiniGameService.performAction(dao, matchId, 501, 0, startMs + 1_000L);
    check(randomAction.diceRoll() >= 1 && randomAction.diceRoll() <= 6,
        "requestedRoll=0 uses server-side random roll 1..6");
    var end1 = PartyMiniGameService.endEventStage(dao, matchId, 501, startMs + 181_000L);
    long gold501 = goldOf(dao, 501);
    check(end1.newlySettled() && gold501 > 0L, "first end settles and credits gold");
    var end2 = PartyMiniGameService.endEventStage(dao, matchId, 501, startMs + 182_000L);
    check(!end2.newlySettled() && goldOf(dao, 501) == gold501,
        "duplicate endEventStage returns newlySettled=false without re-crediting");

    // 2) Zero-action timeout returns 0 gold
    long afkMatch = PartyMiniGameService.autoMatch(dao, 503, "Z1", 5);
    check(PartyMiniGameService.autoMatch(dao, 504, "Z2", 5) == afkMatch, "503/504 matched");
    check(PartyMiniGameService.setReady(dao, afkMatch, 503, true), "503 ready");
    check(PartyMiniGameService.setReady(dao, afkMatch, 504, true), "504 ready");
    check(PartyMiniGameService.startMatch(dao, afkMatch, 503, startMs), "afk match started");
    var afkEnd = PartyMiniGameService.endEventStage(dao, afkMatch, 503, startMs + 181_000L);
    check(afkEnd.newlySettled(), "zero-action timeout settles");
    check(afkEnd.rankings().stream().allMatch(row -> row.rewardGold() == 0L),
        "zero-action timeout rewardGold=0");
    check(goldOf(dao, 503) == 0L && goldOf(dao, 504) == 0L, "zero-action timeout credits 0 gold");
  }

  private static void testTileRewardEarlyDisconnectZeroGrant(P12WaveStateDao dao) throws Exception {
    long matchId = PartyMiniGameService.autoMatch(dao, 601, "DC1", 6);
    check(PartyMiniGameService.autoMatch(dao, 602, "DC2", 6) == matchId, "601/602 matched");
    check(PartyMiniGameService.setReady(dao, matchId, 601, true), "601 ready");
    check(PartyMiniGameService.setReady(dao, matchId, 602, true), "602 ready");
    long startMs = UTC_DAY_BASE + 6_000_000L;
    check(PartyMiniGameService.startMatch(dao, matchId, 601, startMs), "disconnect match started");

    var action = PartyMiniGameService.performAction(dao, matchId, 601, 6, startMs + 500L);
    check(action.newPos() == 6 && action.syncedSlots().isEmpty(),
        "landing on tile 6 does not immediately sync inventory slots");
    check(stoneCountOf(dao, 601) == 0L,
        "early roll on tile 6 persists 0 Event_Bind_EnhanceStone in character_inventory");
    check(queryLong(dao, "SELECT pending_tile_stones FROM minigame_player "
        + "WHERE match_id=" + matchId + " AND character_id=601") == 1L,
        "pending_tile_stones recorded as 1 before disconnect");

    PartyMiniGameService.onDisconnect(dao, 602);
    check("ENDED".equals(matchState(dao, matchId)), "disconnect closes match as ENDED");
    check(queryLong(dao, "SELECT pending_tile_stones FROM minigame_player "
        + "WHERE match_id=" + matchId + " AND character_id=601") == 0L,
        "disconnect clears remaining player pending_tile_stones");
    check(stoneCountOf(dao, 601) == 0L && stoneCountOf(dao, 602) == 0L,
        "early disconnect yields 0 Event_Bind_EnhanceStone for both players");
  }

  private static void testTileRewardBlockedByAntiFarmCaps(P12WaveStateDao dao) throws Exception {
    long base = UTC_DAY_BASE + 7_000_000L;

    // 1) Short duration (< 10s) with tile 6 landing -> 0 stones
    var shortEnd = playAndSettleMatch(dao, 603, 604, 7, base, base + 5_000L);
    check(shortEnd.newlySettled() && "ENDED".equals(matchState(dao, shortEnd.matchId())),
        "short tile match settled as ENDED");
    check(stoneCountOf(dao, 603) == 0L && stoneCountOf(dao, 604) == 0L,
        "short duration (<10s) blocks Event_Bind_EnhanceStone grant");

    // 2) Same-account injection with tile 6 landing -> 0 stones
    long sameAccMatch = PartyMiniGameService.autoMatch(dao, 605, "SA1", 11);
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO minigame_player(match_id,character_id,player_name,is_ready,updated_at) "
              + "VALUES(?,606,'SA2',1,?)")) {
        ps.setLong(1, sameAccMatch);
        ps.setLong(2, base);
        ps.executeUpdate();
      }
      return null;
    });
    check(PartyMiniGameService.setReady(dao, sameAccMatch, 605, true), "605 ready");
    check(PartyMiniGameService.startMatch(dao, sameAccMatch, 605, base), "same-acc tile match started");
    playToLapGoal(dao, sameAccMatch, 605, 606, base + 1_000L);
    var sameAccEnd = PartyMiniGameService.endEventStage(dao, sameAccMatch, 605, base + 20_000L);
    check(sameAccEnd.newlySettled() && "ENDED".equals(matchState(dao, sameAccMatch)),
        "same-account tile match settled as ENDED");
    check(stoneCountOf(dao, 605) == 0L && stoneCountOf(dao, 606) == 0L,
        "same-account injection blocks Event_Bind_EnhanceStone grant");

    // 3) Cooldown window (< 60s) and 11th UTC daily match -> 0 stones
    long cursor = base + 200_000L;
    var first = playAndSettleMatch(dao, 607, 608, 12, cursor, cursor + 15_000L);
    check(first.newlySettled(), "tile cap match 1 settled");
    long stonesAfter1 = stoneCountOf(dao, 607);
    check(stonesAfter1 == PartyMiniGameService.MAX_TILE_STONES_PER_MATCH,
        "normal match 1 grants capped Event_Bind_EnhanceStone (" + stonesAfter1 + ")");

    long firstEnd = cursor + 15_000L;
    var cooldownRes = playAndSettleMatch(dao, 607, 608, 12, firstEnd + 5_000L, firstEnd + 25_000L);
    check(cooldownRes.newlySettled() && "ENDED".equals(matchState(dao, cooldownRes.matchId())),
        "cooldown tile match settled as ENDED");
    check(stoneCountOf(dao, 607) == stonesAfter1,
        "60s cooldown blocks Event_Bind_EnhanceStone grant");

    cursor = firstEnd + 120_000L;
    for (int i = 2; i <= PartyMiniGameService.DAILY_REWARD_MATCH_LIMIT; i++) {
      long prevStones = stoneCountOf(dao, 607);
      var res = playAndSettleMatch(dao, 607, 608, 12, cursor, cursor + 15_000L);
      check(res.newlySettled() && stoneCountOf(dao, 607) > prevStones,
          "daily tile match " + i + " grants stones");
      cursor += 120_000L;
    }

    long stonesBefore11 = stoneCountOf(dao, 607);
    var match11 = playAndSettleMatch(dao, 607, 608, 12, cursor, cursor + 15_000L);
    check(match11.newlySettled() && "ENDED".equals(matchState(dao, match11.matchId())),
        "11th daily tile match settled as ENDED");
    check(stoneCountOf(dao, 607) == stonesBefore11,
        "11th UTC daily match blocks Event_Bind_EnhanceStone grant");
  }

  private static void testTileRewardNormalSettlementCapSyncAndIdempotency(P12WaveStateDao dao)
      throws Exception {
    long startMs = UTC_DAY_BASE + 12_000_000L;
    long endMs = startMs + 20_000L;
    long matchId = PartyMiniGameService.autoMatch(dao, 609, "OK1", 13);
    check(PartyMiniGameService.autoMatch(dao, 610, "OK2", 13) == matchId, "609/610 matched");
    check(PartyMiniGameService.setReady(dao, matchId, 609, true), "609 ready");
    check(PartyMiniGameService.setReady(dao, matchId, 610, true), "610 ready");
    check(PartyMiniGameService.startMatch(dao, matchId, 609, startMs), "normal tile match started");

    // 609 lands on tiles 6, 12, 18, 0 (4 reward tiles) -> staged count capped at MAX_TILE_STONES_PER_MATCH (2)
    playToLapGoal(dao, matchId, 609, 610, startMs + 1_000L);
    check(stoneCountOf(dao, 609) == 0L,
        "normal match keeps 0 Event_Bind_EnhanceStone in inventory before OP_END_EVENT_STAGE");
    check(queryLong(dao, "SELECT pending_tile_stones FROM minigame_player "
        + "WHERE match_id=" + matchId + " AND character_id=609")
            == PartyMiniGameService.MAX_TILE_STONES_PER_MATCH,
        "pending_tile_stones capped at MAX_TILE_STONES_PER_MATCH");

    Session s609 = makeSession(609, 6009L, "acc6009");
    Map<String, Object> ov = new LinkedHashMap<>();
    PartyMiniGameService.setClock(() -> endMs);
    try {
      PartyMiniGameService.handlePacket(dao, 609, s609,
          new Packet(PartyMiniGameService.OP_END_EVENT_STAGE, new byte[0]), ov);
    } finally {
      PartyMiniGameService.resetClock();
    }
    check(Integer.valueOf(0).equals(ov.get("Result")),
        "normal OP_END_EVENT_STAGE returns Result=0");
    Object syncObj = ov.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY);
    check(syncObj instanceof List<?> list && !list.isEmpty(),
        "normal OP_END_EVENT_STAGE populates STOCK_INVENTORY_SYNC_KEY");
    check(stoneCountOf(dao, 609) == PartyMiniGameService.MAX_TILE_STONES_PER_MATCH,
        "normal settlement grants exact capped Event_Bind_EnhanceStone count");
    check(queryLong(dao, "SELECT pending_tile_stones FROM minigame_player "
        + "WHERE match_id=" + matchId + " AND character_id=609") == 0L,
        "normal settlement clears pending_tile_stones");
    check(queryLong(dao, "SELECT granted_tile_stones FROM minigame_player "
        + "WHERE match_id=" + matchId + " AND character_id=609")
            == PartyMiniGameService.MAX_TILE_STONES_PER_MATCH,
        "normal settlement records granted_tile_stones");

    // Duplicate OP_END_EVENT_STAGE must be idempotent and grant 0 extra stones
    var dupEnd = PartyMiniGameService.endEventStage(dao, matchId, 609, endMs + 1_000L);
    check(!dupEnd.newlySettled()
        && stoneCountOf(dao, 609) == PartyMiniGameService.MAX_TILE_STONES_PER_MATCH,
        "duplicate endEventStage does not grant additional Event_Bind_EnhanceStone");
  }

  private static PartyMiniGameService.EndStageResult playAndSettleMatch(
      P12WaveStateDao dao, int charA, int charB, int modeType, long startMs, long endMs) {
    long matchId = PartyMiniGameService.autoMatch(dao, charA, "P" + charA, modeType);
    long joined = PartyMiniGameService.autoMatch(dao, charB, "P" + charB, modeType);
    check(matchId > 0L && matchId == joined, "cross-account pair matched: " + charA + "/" + charB);
    check(PartyMiniGameService.setReady(dao, matchId, charA, true), "ready " + charA);
    check(PartyMiniGameService.setReady(dao, matchId, charB, true), "ready " + charB);
    check(PartyMiniGameService.startMatch(dao, matchId, charA, startMs), "started " + matchId);
    playToLapGoal(dao, matchId, charA, charB, startMs + 1_000L);
    return PartyMiniGameService.endEventStage(dao, matchId, charA, endMs);
  }

  private static void playToLapGoal(
      P12WaveStateDao dao, long matchId, int hostId, int guestId, long baseTimeMs) {
    int first = Math.min(hostId, guestId);
    int second = Math.max(hostId, guestId);
    PartyMiniGameService.performAction(dao, matchId, first, 6, baseTimeMs);
    PartyMiniGameService.performAction(dao, matchId, second, 1, baseTimeMs + 100L);
    PartyMiniGameService.performAction(dao, matchId, first, 6, baseTimeMs + 200L);
    PartyMiniGameService.performAction(dao, matchId, second, 1, baseTimeMs + 300L);
    PartyMiniGameService.performAction(dao, matchId, first, 6, baseTimeMs + 400L);
    PartyMiniGameService.performAction(dao, matchId, second, 1, baseTimeMs + 500L);
    PartyMiniGameService.performAction(dao, matchId, first, 6, baseTimeMs + 600L);
    PartyMiniGameService.goalEventStage(dao, matchId, first, baseTimeMs + 700L);
  }

  private static Session makeSession(int charId, long accountId, String accountName) {
    Session session = new Session("mg-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.playerSerial(charId);
    session.account(accountName);
    return session;
  }

  private static Map<String, Object> dispatchPacket(Database db, Session session, int opcode) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, new byte[0]), sink::add);
    check(handled, "P12WaveRouter handled op=0x" + Integer.toHexString(opcode));
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    check(schema != null && schema.emitsReply() && sink.size() == 1,
        "single wire reply for op=0x" + Integer.toHexString(opcode));
    if (opcode == PartyMiniGameService.OP_END_EVENT_STAGE) {
      return decodeEndEventStageReply(schema, sink.getFirst().body());
    }
    return P12BinaryWireCodec.decodeReply(schema, sink.getFirst().body());
  }

  private static Map<String, Object> decodeEndEventStageReply(
      P12BinaryWireCodec.RouteSchema schema, byte[] body) {
    PacketReader reader = new PacketReader(body);
    P12BinaryWireCodec.FieldSpec rankSpec = schema.fields().getFirst();
    check(reader.u16() == rankSpec.tag16()
        && reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "Rank array header");
    int count = (int) reader.u32();
    for (int i = 0; i < count; i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i)
          && reader.u16() == PartyMiniGameService.RANK_ENTRY_TYPE16, "Rank item header " + i);
      reader.u32(); // rank
      reader.u32(); // playerSerial
      int units = reader.u16();
      check(units >= 1 && units * 2 <= reader.remaining(), "Rank item name length");
      byte[] rawName = reader.bytes(units * 2);
      check(rawName[rawName.length - 2] == 0 && rawName[rawName.length - 1] == 0,
          "Rank item null-terminated wstring");
      new String(rawName, 0, rawName.length - 2, StandardCharsets.UTF_16LE);
      reader.u32(); // score
      reader.u64(); // lapTimeMs
      reader.u64(); // rewardGold
    }
    int finalFlag = reader.u8();
    check(finalFlag <= 1 && reader.remaining() == 0, "IsFinalSector bool and trailing bytes");
    Map<String, Object> decoded = new LinkedHashMap<>();
    decoded.put("RankCount", count);
    decoded.put("IsFinalSector", finalFlag == 1);
    return decoded;
  }

  private static int resultCode(Map<String, Object> decoded) {
    Object val = decoded.get("Result");
    check(val instanceof Number, "Result field present in wire reply");
    return ((Number) val).intValue();
  }

  private static long goldOf(P12WaveStateDao dao, int characterId) throws Exception {
    return queryLong(dao, "SELECT gold FROM game_character WHERE id=" + characterId);
  }

  private static long stoneCountOf(P12WaveStateDao dao, int characterId) throws Exception {
    return queryLong(dao, "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
        + "WHERE character_id=" + characterId + " AND item_id='Event_Bind_EnhanceStone'");
  }

  private static String matchState(P12WaveStateDao dao, long matchId) throws Exception {
    try (Connection conn = dao.database().open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT state FROM minigame_match WHERE match_id=" + matchId)) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  private static long queryLong(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("PartyMiniGameAntiFarmRegression failed: " + label);
    }
  }

  private static void deleteRecursively(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort cleanup of temp directory
        }
      });
    }
  }

  private static void testFullAfkTimeoutAndBroadcastCleanup(P12WaveStateDao dao) throws Exception {
    long baseMs = UTC_DAY_BASE + 10_000_000L;
    Session s1 = makeSessionWithSerial(601, 6001L, 9601, "AFK601");
    Session s2 = makeSessionWithSerial(602, 6002L, 9602, "AFK602");
    Map<String, List<Packet>> inbox = new LinkedHashMap<>();
    PartyMiniGameService.setClock(() -> baseMs);
    PartyMiniGameService.setPacketSender(
        (sess, pkt) -> inbox.computeIfAbsent(sess.id(), ignored -> new ArrayList<>()).add(pkt));
    try {
      long matchId = startPacketMatch(dao, s1, s2);
      setBoardPosition(dao, matchId, 601, 23);
      inbox.clear();

      long turn1Ms = baseMs + (PartyMiniGameService.DEFAULT_TURN_TIMEOUT_SEC + 1) * 1000L;
      var sweep1 = PartyMiniGameService.processTimeouts(dao, turn1Ms);
      check(sweep1.turnsAdvanced() == 1 && sweep1.matchesSettled() == 0, "turn 1 timeout advanced");
      verifyActionBroadcast(inbox, s1, s2, 9601, 9602, 1, 1);
      check(queryLong(dao, "SELECT laps_completed FROM minigame_player WHERE match_id=" + matchId
          + " AND character_id=601") == 0L, "auto-timeout wrap does not increment laps_completed");
      inbox.clear();

      long turn2Ms = turn1Ms + (PartyMiniGameService.DEFAULT_TURN_TIMEOUT_SEC + 1) * 1000L;
      var sweep2 = PartyMiniGameService.processTimeouts(dao, turn2Ms);
      check(sweep2.turnsAdvanced() == 1 && sweep2.matchesSettled() == 0, "turn 2 timeout advanced");
      verifyActionBroadcast(inbox, s1, s2, 9602, 9601, 2, 1);
      check(queryLong(dao, "SELECT COUNT(*) FROM minigame_round_log WHERE match_id=" + matchId
          + " AND is_auto_timeout=1") == 2L, "auto-timeout rows marked is_auto_timeout=1");
      inbox.clear();

      long endMs = baseMs + (PartyMiniGameService.DEFAULT_TIME_LIMIT_SEC + 5) * 1000L;
      var endSweep = PartyMiniGameService.processTimeouts(dao, endMs);
      check(endSweep.matchesSettled() == 1, "full-AFK match settled on time_limit_sec");
      verifyTimeoutEndBroadcastAndCleanup(dao, matchId, inbox, s1, s2, 9601, 9602);
    } finally {
      PartyMiniGameService.resetPacketSender();
      PartyMiniGameService.resetClock();
    }
  }

  private static void testFullAfkMaxRoundsZeroReward(P12WaveStateDao dao) throws Exception {
    long baseMs = UTC_DAY_BASE + 12_000_000L;
    Session s1 = makeSessionWithSerial(603, 6003L, 9603, "MR603");
    Session s2 = makeSessionWithSerial(604, 6004L, 9604, "MR604");
    Map<String, List<Packet>> inbox = new LinkedHashMap<>();
    PartyMiniGameService.setClock(() -> baseMs);
    PartyMiniGameService.setPacketSender(
        (sess, pkt) -> inbox.computeIfAbsent(sess.id(), ignored -> new ArrayList<>()).add(pkt));
    try {
      long matchId = startPacketMatch(dao, s1, s2);
      dao.runAtomic(true, conn -> {
        try (PreparedStatement ps = conn.prepareStatement(
            "UPDATE minigame_match SET max_rounds=2 WHERE match_id=?")) {
          ps.setLong(1, matchId);
          ps.executeUpdate();
        }
        return null;
      });
      long t1 = baseMs + (PartyMiniGameService.DEFAULT_TURN_TIMEOUT_SEC + 1) * 1000L;
      long t2 = t1 + (PartyMiniGameService.DEFAULT_TURN_TIMEOUT_SEC + 1) * 1000L;
      check(PartyMiniGameService.processTimeouts(dao, t1).turnsAdvanced() == 1, "max_rounds turn 1");
      check(PartyMiniGameService.processTimeouts(dao, t2).turnsAdvanced() == 1, "max_rounds turn 2");
      inbox.clear();

      var settled = PartyMiniGameService.processTimeouts(dao, t2 + 1_000L);
      check(settled.matchesSettled() == 1, "full-AFK match settled on max_rounds");
      verifyTimeoutEndBroadcastAndCleanup(dao, matchId, inbox, s1, s2, 9603, 9604);
    } finally {
      PartyMiniGameService.resetPacketSender();
      PartyMiniGameService.resetClock();
    }
  }

  private static void testMixedManualAndAfkMatch(P12WaveStateDao dao) throws Exception {
    long baseMs = UTC_DAY_BASE + 14_000_000L;
    Session sA = makeSessionWithSerial(705, 7005L, 9705, "MIX705");
    Session sB = makeSessionWithSerial(706, 7006L, 9706, "MIX706");
    PartyMiniGameService.setClock(() -> baseMs);
    try {
      long matchId = startPacketMatch(dao, sA, sB);
      PartyMiniGameService.performAction(dao, matchId, 705, 4, baseMs + 1_000L);
      setBoardPosition(dao, matchId, 706, 23);

      long bTimeoutMs = baseMs + 1_000L + (PartyMiniGameService.DEFAULT_TURN_TIMEOUT_SEC + 1) * 1000L;
      check(PartyMiniGameService.processTimeouts(dao, bTimeoutMs).turnsAdvanced() == 1,
          "mixed match B turn auto-advanced");
      check(queryLong(dao, "SELECT laps_completed FROM minigame_player WHERE match_id=" + matchId
          + " AND character_id=706") == 0L, "mixed match AFK B laps_completed stays 0");

      long endMs = baseMs + (PartyMiniGameService.DEFAULT_TIME_LIMIT_SEC + 5) * 1000L;
      check(PartyMiniGameService.processTimeouts(dao, endMs).matchesSettled() == 1,
          "mixed match settled on timeout");
      check(queryLong(dao, "SELECT COUNT(*) FROM minigame_round_log WHERE match_id=" + matchId
          + " AND character_id=705 AND is_auto_timeout=0") == 1L, "manual A has is_auto_timeout=0");
      check(queryLong(dao, "SELECT COUNT(*) FROM minigame_round_log WHERE match_id=" + matchId
          + " AND character_id=706 AND is_auto_timeout=0") == 0L, "AFK B has 0 manual actions");
      check(queryLong(dao, "SELECT reward_gold FROM minigame_player WHERE match_id=" + matchId
          + " AND character_id=705") > 0L && goldOf(dao, 705) > 0L, "manual A rewarded normally");
      check(queryLong(dao, "SELECT reward_gold FROM minigame_player WHERE match_id=" + matchId
          + " AND character_id=706") == 0L && goldOf(dao, 706) == 0L, "AFK B receives 0 gold");
      check(countActivityRankRows(dao, 705) > 0L && countActivityRankRows(dao, 706) == 0L,
          "activity rank written for A and skipped for AFK B");
    } finally {
      PartyMiniGameService.resetClock();
    }
  }

  private static void testLobbyReadyTimeoutBroadcastAndCleanup(P12WaveStateDao dao)
      throws Exception {
    long baseMs = UTC_DAY_BASE + 16_000_000L;
    Session sReady = makeSessionWithSerial(701, 7001L, 9701, "LOB701");
    Session sUnready = makeSessionWithSerial(702, 7002L, 9702, "LOB702");
    Map<String, List<Packet>> inbox = new LinkedHashMap<>();
    PartyMiniGameService.setClock(() -> baseMs);
    PartyMiniGameService.setPacketSender(
        (sess, pkt) -> inbox.computeIfAbsent(sess.id(), ignored -> new ArrayList<>()).add(pkt));
    try {
      handleOk(dao, sReady, PartyMiniGameService.OP_AUTO_MATCHING);
      handleOk(dao, sUnready, PartyMiniGameService.OP_AUTO_MATCHING);
      long partialLobby = queryLong(dao,
          "SELECT match_id FROM minigame_player WHERE character_id=701 ORDER BY match_id DESC LIMIT 1");
      handleOk(dao, sReady, PartyMiniGameService.OP_READY);
      inbox.clear();

      long expireMs = baseMs + (PartyMiniGameService.DEFAULT_LOBBY_READY_TIMEOUT_SEC + 1) * 1000L;
      var partialSweep = PartyMiniGameService.processTimeouts(dao, expireMs);
      check(partialSweep.lobbiesCleaned() == 1, "partial unready lobby cleaned");
      verifySingleOpcode(inbox, sUnready.id(), PartyMiniGameBroadcaster.S2C_KICK, "evicted kick");
      Packet leavePkt = verifySingleOpcode(
          inbox, sReady.id(), PartyMiniGameBroadcaster.S2C_LEAVE, "remaining ready leave");
      var leaveDec = P12BinaryWireCodec.decodeS2c(PartyMiniGameBroadcaster.S2C_LEAVE, leavePkt.body());
      check(((Number) leaveDec.get("ActorSerial")).intValue() == 9702
          && ((Number) leaveDec.get("NextActorSerial")).intValue() == 0,
          "lobby timeout Leave carries kicked player's real serial");
      check(PartyMiniGameService.roomSessionCount(partialLobby) == 1
          && PartyMiniGameService.resolvePlayerSerial(partialLobby, 702) == 702
          && PartyMiniGameService.resolvePlayerSerial(partialLobby, 701) == 9701,
          "partial lobby evicted session and serial cleaned while ready member retained");
      PartyMiniGameService.onDisconnect(dao, 701);

      // All-unready lobby closes completely
      inbox.clear();
      Session sU3 = makeSessionWithSerial(703, 7003L, 9703, "LOB703");
      Session sU4 = makeSessionWithSerial(704, 7004L, 9704, "LOB704");
      handleOk(dao, sU3, PartyMiniGameService.OP_AUTO_MATCHING);
      handleOk(dao, sU4, PartyMiniGameService.OP_AUTO_MATCHING);
      long emptyLobby = queryLong(dao,
          "SELECT match_id FROM minigame_player WHERE character_id=703 ORDER BY match_id DESC LIMIT 1");
      inbox.clear();

      var allSweep = PartyMiniGameService.processTimeouts(dao, expireMs);
      check(allSweep.lobbiesCleaned() == 1 && "ENDED".equals(matchState(dao, emptyLobby)),
          "all-unready lobby marked ENDED");
      verifySingleOpcode(inbox, sU3.id(), PartyMiniGameBroadcaster.S2C_KICK, "703 kick");
      verifySingleOpcode(inbox, sU4.id(), PartyMiniGameBroadcaster.S2C_KICK, "704 kick");
      check(!PartyMiniGameService.hasRoom(emptyLobby)
          && PartyMiniGameService.roomSessionCount(emptyLobby) == 0
          && PartyMiniGameService.resolvePlayerSerial(emptyLobby, 703) == 703
          && PartyMiniGameService.resolvePlayerSerial(emptyLobby, 704) == 704,
          "closed lobby clears room sessions and MATCH_PLAYER_SERIALS");
    } finally {
      PartyMiniGameService.resetPacketSender();
      PartyMiniGameService.resetClock();
    }
  }

  private static void testLegacyRoundLogSchemaUpgrade(Path tempDir) throws Exception {
    Path legacyDbPath = tempDir.resolve("legacy_minigame.db");
    Database legacyDb = new Database(legacyDbPath.toString());
    try (Connection conn = legacyDb.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE minigame_round_log (log_id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "match_id INTEGER NOT NULL,round_number INTEGER NOT NULL,character_id INTEGER NOT NULL,"
          + "dice_roll INTEGER NOT NULL,prev_position INTEGER NOT NULL,new_position INTEGER NOT NULL,"
          + "delta_score INTEGER NOT NULL,created_at INTEGER NOT NULL)");
      st.execute("INSERT INTO minigame_round_log(match_id,round_number,character_id,dice_roll,"
          + "prev_position,new_position,delta_score,created_at) VALUES(77,1,801,4,0,4,45,1000)");
      PartyMiniGameService.ensureSchema(conn);
      try (ResultSet rs = st.executeQuery(
          "SELECT is_auto_timeout FROM minigame_round_log WHERE match_id=77 AND character_id=801")) {
        check(rs.next() && rs.getInt(1) == 0,
            "legacy minigame_round_log upgraded with is_auto_timeout defaulting to 0");
      }
    } finally {
      legacyDb.close();
    }
  }

  private static long startPacketMatch(P12WaveStateDao dao, Session s1, Session s2)
      throws Exception {
    handleOk(dao, s1, PartyMiniGameService.OP_AUTO_MATCHING);
    handleOk(dao, s2, PartyMiniGameService.OP_AUTO_MATCHING);
    handleOk(dao, s1, PartyMiniGameService.OP_READY);
    handleOk(dao, s2, PartyMiniGameService.OP_READY);
    handleOk(dao, s1, PartyMiniGameService.OP_START);
    return queryLong(dao,
        "SELECT match_id FROM minigame_player WHERE character_id=" + s1.characterId()
            + " ORDER BY match_id DESC LIMIT 1");
  }

  private static void handleOk(P12WaveStateDao dao, Session session, int opcode) {
    Map<String, Object> ov = new LinkedHashMap<>();
    PartyMiniGameService.handlePacket(
        dao, session.characterId(), session, new Packet(opcode, new byte[0]), ov);
    check(Integer.valueOf(0).equals(ov.get("Result")),
        "handlePacket ok for char=" + session.characterId() + " op=0x" + Integer.toHexString(opcode));
  }

  private static void setBoardPosition(P12WaveStateDao dao, long matchId, int charId, int pos) {
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE minigame_player SET board_position=? WHERE match_id=? AND character_id=?")) {
        ps.setInt(1, pos);
        ps.setLong(2, matchId);
        ps.setInt(3, charId);
        ps.executeUpdate();
      }
      return null;
    });
  }

  private static void verifyActionBroadcast(
      Map<String, List<Packet>> inbox, Session s1, Session s2,
      int expectedActorSerial, int expectedNextSerial, int expectedTurn, int expectedTimeOver) {
    for (Session peer : List.of(s1, s2)) {
      Packet pkt = verifySingleOpcode(
          inbox, peer.id(), PartyMiniGameBroadcaster.S2C_ACTION, "timeout action push");
      var dec = P12BinaryWireCodec.decodeS2c(PartyMiniGameBroadcaster.S2C_ACTION, pkt.body());
      check(((Number) dec.get("Result")).intValue() == 0
          && ((Number) dec.get("ActorSerial")).intValue() == expectedActorSerial
          && ((Number) dec.get("NextActorSerial")).intValue() == expectedNextSerial
          && ((Number) dec.get("TotalTurnCount")).intValue() == expectedTurn
          && ((Number) dec.get("TimeOverCount")).intValue() == expectedTimeOver,
          "S2C_ACTION fields match DB and real playerSerials");
    }
  }

  private static void verifyTimeoutEndBroadcastAndCleanup(
      P12WaveStateDao dao, long matchId, Map<String, List<Packet>> inbox,
      Session s1, Session s2, int serial1, int serial2) throws Exception {
    check("ENDED".equals(matchState(dao, matchId)), "timeout match marked ENDED");
    check(queryLong(dao, "SELECT SUM(reward_gold) FROM minigame_player WHERE match_id=" + matchId)
        == 0L, "full-AFK timeout reward_gold=0");
    check(goldOf(dao, s1.characterId()) == 0L && goldOf(dao, s2.characterId()) == 0L,
        "full-AFK timeout game_character.gold=0");
    check(countActivityRankRows(dao, s1.characterId()) == 0L
        && countActivityRankRows(dao, s2.characterId()) == 0L,
        "full-AFK timeout writes 0 p12_activity_rank rows");
    for (Session peer : List.of(s1, s2)) {
      List<Packet> pkts = inbox.getOrDefault(peer.id(), List.of());
      check(pkts.size() == 2
          && pkts.get(0).opcode() == PartyMiniGameBroadcaster.S2C_END_EVENT_STAGE
          && pkts.get(1).opcode() == PartyMiniGameBroadcaster.S2C_END,
          "timeout settlement sends S2C_END_EVENT_STAGE then S2C_END");
      List<Integer> rankSerials = decodeEndStageRankSerials(pkts.get(0).body());
      check(rankSerials.contains(serial1) && rankSerials.contains(serial2),
          "S2C_END_EVENT_STAGE Rank carries real playerSerials");
      var endDec = P12BinaryWireCodec.decodeS2c(
          PartyMiniGameBroadcaster.S2C_END, pkts.get(1).body());
      check(((Number) endDec.get("EndType")).intValue() == PartyMiniGameBroadcaster.END_TYPE_NORMAL,
          "S2C_END carries END_TYPE_NORMAL");
    }
    check(!PartyMiniGameService.hasRoom(matchId)
        && PartyMiniGameService.roomSessionCount(matchId) == 0
        && PartyMiniGameService.resolvePlayerSerial(matchId, s1.characterId()) == s1.characterId()
        && PartyMiniGameService.resolvePlayerSerial(matchId, s2.characterId()) == s2.characterId(),
        "timeout settlement clears ROOM_SESSIONS and MATCH_PLAYER_SERIALS");
  }

  private static List<Integer> decodeEndStageRankSerials(byte[] body) {
    P12BinaryWireCodec.RouteSchema schema =
        P12BinaryWireCodec.route(PartyMiniGameService.OP_END_EVENT_STAGE);
    PacketReader reader = new PacketReader(body);
    P12BinaryWireCodec.FieldSpec rankSpec = schema.fields().getFirst();
    check(reader.u16() == rankSpec.tag16()
        && reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "EndEventStage Rank header");
    int count = (int) reader.u32();
    List<Integer> serials = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i)
          && reader.u16() == PartyMiniGameService.RANK_ENTRY_TYPE16, "Rank item header");
      reader.u32();
      serials.add((int) reader.u32());
      int units = reader.u16();
      reader.bytes(units * 2);
      reader.u32();
      reader.u64();
      check(reader.u64() == 0L, "AFK Rank item rewardGold == 0");
    }
    check(reader.u8() == 1 && reader.remaining() == 0, "EndEventStage IsFinalSector == true");
    return serials;
  }

  private static Packet verifySingleOpcode(
      Map<String, List<Packet>> inbox, String sessionId, int expectedOpcode, String label) {
    List<Packet> pkts = inbox.getOrDefault(sessionId, List.of());
    check(pkts.size() == 1 && pkts.getFirst().opcode() == expectedOpcode, label);
    return pkts.getFirst();
  }

  private static long countActivityRankRows(P12WaveStateDao dao, int characterId) throws Exception {
    try (Connection conn = dao.database().open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='p12_activity_rank'")) {
      if (!rs.next()) {
        return 0L;
      }
    }
    return queryLong(dao,
        "SELECT COUNT(*) FROM p12_activity_rank WHERE activity_id='"
            + PartyMiniGameService.ACTIVITY_RANK_ID + "' AND character_id=" + characterId);
  }

  private static Session makeSessionWithSerial(
      int charId, long accountId, int playerSerial, String accountName) {
    Session session = makeSession(charId, accountId, accountName);
    session.playerSerial(playerSerial);
    return session;
  }

  private static void testManualEndStageRoomInventorySyncAndGameContext(
      P12WaveStateDao dao, Path tempDir) throws Exception {
    long startMs = UTC_DAY_BASE + 20_000_000L;
    long endMs = startMs + 200_000L;
    Session sA = makeSessionWithSerial(801, 8001L, 9801, "InvA");
    Session sB = makeSessionWithSerial(802, 8002L, 9802, "InvB");
    List<String> invEvents = new ArrayList<>();
    PartyMiniGameService.setClock(() -> startMs);
    PartyMiniGameService.setOnlineSessionChecker(cid -> cid == 801 || cid == 802);
    PartyMiniGameService.setRoomInventorySyncHook(
        (mid, cid, slots) -> invEvents.add(mid + ":" + cid + ":" + slots.size()));
    try {
      long matchId = startPacketMatch(dao, sA, sB);
      PartyMiniGameService.performAction(dao, matchId, 801, 6, startMs + 1_000L);
      PartyMiniGameService.performAction(dao, matchId, 802, 6, startMs + 2_000L);

      PartyMiniGameService.setClock(() -> endMs);
      Map<String, Object> ov = new LinkedHashMap<>();
      PartyMiniGameService.handlePacket(
          dao, 801, sA, new Packet(PartyMiniGameService.OP_END_EVENT_STAGE, new byte[0]), ov);
      check(Integer.valueOf(0).equals(ov.get("Result")),
          "manual end stage succeeds when both A and B staged stones");
      Object actorSync = ov.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY);
      check(actorSync instanceof List<?> list && !list.isEmpty(),
          "actor A overrides contains STOCK_INVENTORY_SYNC_KEY");
      check(invEvents.size() == 1 && invEvents.getFirst().startsWith(matchId + ":802:"),
          "roomInventorySyncHook fires once for teammate B only, actual=" + invEvents);
      check(stoneCountOf(dao, 801) == 1L && stoneCountOf(dao, 802) == 1L,
          "both A and B persisted 1 Event_Bind_EnhanceStone");
    } finally {
      PartyMiniGameService.setRoomInventorySyncHook(null);
      PartyMiniGameService.setOnlineSessionChecker(null);
      PartyMiniGameService.resetClock();
    }

    // Real GameContext + bindSessionWalletSync(ctx): teammate B receives 60812 backpack frame
    Path ctxDbPath = tempDir.resolve("manual_inv_sync_ctx.db");
    Path resRoot = Path.of("resource-minimal").toAbsolutePath().normalize();
    SoloBalance solo = new SoloBalance(false, 0, 0, 0, 1, 100, 0);
    EmbeddedChannel chA = new EmbeddedChannel();
    EmbeddedChannel chB = new EmbeddedChannel();
    try (Database ctxDb = new Database(ctxDbPath.toString(), solo)) {
      ctxDb.applySchema();
      seedGameContextStoneTables(ctxDb, "(901, 9001, 0, 'CtxA', 1, 70, 0, 0),(902, 9002, 0, 'CtxB', 1, 70, 0, 0)",
          "(9001,'Acc901',''),(9002,'Acc902','')");
      try (GameContext ctx = openGameContext(ctxDbPath, resRoot, ctxDb, solo)) {
        PartyMiniGameService.bindSessionWalletSync(ctx);
        PartyMiniGameService.bindOnlineSessionChecker(ctx);
        Session ctxA = registerCtxSession(ctx, chA, 901, 9001L, 9901, "CtxA");
        Session ctxB = registerCtxSession(ctx, chB, 902, 9002L, 9902, "CtxB");
        P12WaveStateDao ctxDao = new P12WaveStateDao(ctxDb);
        PartyMiniGameService.setClock(() -> startMs + 500_000L);
        long ctxMatch = startPacketMatch(ctxDao, ctxA, ctxB);
        PartyMiniGameService.performAction(ctxDao, ctxMatch, 901, 6, startMs + 501_000L);
        PartyMiniGameService.performAction(ctxDao, ctxMatch, 902, 6, startMs + 502_000L);
        drainFrameOpcodes(chA);
        drainFrameOpcodes(chB);

        PartyMiniGameService.setClock(() -> startMs + 700_000L);
        Map<String, Object> ctxOv = new LinkedHashMap<>();
        PartyMiniGameService.handlePacket(
            ctxDao, 901, ctxA, new Packet(PartyMiniGameService.OP_END_EVENT_STAGE, new byte[0]), ctxOv);
        check(Integer.valueOf(0).equals(ctxOv.get("Result")), "ctx manual end stage ok");
        check(ctxOv.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY) instanceof List<?> l && !l.isEmpty(),
            "ctx actor A receives STOCK_INVENTORY_SYNC_KEY");
        List<Integer> mateOps = drainFrameOpcodes(chB);
        check(mateOps.contains(60812),
            "ctx teammate B receives 60812 backpack slot sync frame, actual=" + mateOps);
        check(mateOps.contains(9317),
            "ctx teammate B receives 9317 gold sync frame, actual=" + mateOps);
        List<Integer> actorDirectOps = drainFrameOpcodes(chA);
        check(!actorDirectOps.contains(60812),
            "ctx actor A does not receive duplicate 60812 from roomInventorySyncHook, actual="
                + actorDirectOps);
      } finally {
        PartyMiniGameService.bindSessionWalletSync(null);
        PartyMiniGameService.bindOnlineSessionChecker(null);
        PartyMiniGameService.resetClock();
      }
    } finally {
      chA.finishAndReleaseAll();
      chB.finishAndReleaseAll();
    }
  }

  private static void testTimeoutSettlementRoomInventorySyncOnlineAndOffline(
      P12WaveStateDao dao, Path tempDir) throws Exception {
    long startMs = UTC_DAY_BASE + 25_000_000L;
    Session s1 = makeSessionWithSerial(803, 8003L, 9803, "To1");
    Session s2 = makeSessionWithSerial(804, 8004L, 9804, "To2");
    Session s3 = makeSessionWithSerial(805, 8005L, 9805, "To3Off");
    List<Integer> syncedChars = new ArrayList<>();
    PartyMiniGameService.setClock(() -> startMs);
    // 803 and 804 online; 805 offline. Simulate 803 throwing to verify per-session isolation.
    PartyMiniGameService.setOnlineSessionChecker(cid -> cid == 803 || cid == 804);
    PartyMiniGameService.setRoomInventorySyncHook((mid, cid, slots) -> {
      syncedChars.add(cid);
      if (cid == 803) {
        throw new IllegalStateException("simulated session send failure for 803");
      }
    });
    try {
      handleOk(dao, s1, PartyMiniGameService.OP_AUTO_MATCHING);
      handleOk(dao, s2, PartyMiniGameService.OP_AUTO_MATCHING);
      handleOk(dao, s3, PartyMiniGameService.OP_AUTO_MATCHING);
      long matchId = queryLong(dao,
          "SELECT match_id FROM minigame_player WHERE character_id=803 ORDER BY match_id DESC LIMIT 1");
      handleOk(dao, s1, PartyMiniGameService.OP_READY);
      handleOk(dao, s2, PartyMiniGameService.OP_READY);
      handleOk(dao, s3, PartyMiniGameService.OP_READY);
      handleOk(dao, s1, PartyMiniGameService.OP_START);
      PartyMiniGameService.performAction(dao, matchId, 803, 6, startMs + 1_000L);
      PartyMiniGameService.performAction(dao, matchId, 804, 6, startMs + 2_000L);
      PartyMiniGameService.performAction(dao, matchId, 805, 6, startMs + 3_000L);

      long timeoutMs = startMs + (PartyMiniGameService.DEFAULT_TIME_LIMIT_SEC + 5) * 1000L;
      var sweep = PartyMiniGameService.processTimeouts(dao, timeoutMs);
      check(sweep.matchesSettled() == 1, "3-player timeout match settled");
      check(syncedChars.equals(List.of(803, 804)),
          "timeout settlement syncs online members 803 & 804 despite 803 error and skips offline 805, actual="
              + syncedChars);
    } finally {
      PartyMiniGameService.setRoomInventorySyncHook(null);
      PartyMiniGameService.setOnlineSessionChecker(null);
      PartyMiniGameService.resetClock();
    }

    // Real GameContext + bindSessionWalletSync(ctx) timeout settlement: online receive 60812, offline does not
    Path ctxDbPath = tempDir.resolve("timeout_inv_sync_ctx.db");
    Path resRoot = Path.of("resource-minimal").toAbsolutePath().normalize();
    SoloBalance solo = new SoloBalance(false, 0, 0, 0, 1, 100, 0);
    EmbeddedChannel ch1 = new EmbeddedChannel();
    EmbeddedChannel ch2 = new EmbeddedChannel();
    EmbeddedChannel ch3Off = new EmbeddedChannel();
    try (Database ctxDb = new Database(ctxDbPath.toString(), solo)) {
      ctxDb.applySchema();
      seedGameContextStoneTables(ctxDb,
          "(911, 9101, 0, 'ToCtx1', 1, 70, 0, 0),(912, 9102, 0, 'ToCtx2', 1, 70, 0, 0),"
              + "(913, 9103, 0, 'ToCtx3', 1, 70, 0, 0)",
          "(9101,'Acc911',''),(9102,'Acc912',''),(9103,'Acc913','')");
      try (GameContext ctx = openGameContext(ctxDbPath, resRoot, ctxDb, solo)) {
        PartyMiniGameService.bindSessionWalletSync(ctx);
        PartyMiniGameService.bindOnlineSessionChecker(ctx);
        Session ctx1 = registerCtxSession(ctx, ch1, 911, 9101L, 9911, "ToCtx1");
        Session ctx2 = registerCtxSession(ctx, ch2, 912, 9102L, 9912, "ToCtx2");
        Session ctx3Off = new Session("ctx-913-off", ch3Off, Stage.GAME);
        ctx3Off.characterId(913);
        ctx3Off.accountId(9103L);
        ctx3Off.playerSerial(9913);
        ctx3Off.account("ToCtx3");
        // Intentionally NOT added to ctx.sessions() -> treated as offline

        P12WaveStateDao ctxDao = new P12WaveStateDao(ctxDb);
        long t0 = startMs + 1_000_000L;
        PartyMiniGameService.setClock(() -> t0);
        handleOk(ctxDao, ctx1, PartyMiniGameService.OP_AUTO_MATCHING);
        handleOk(ctxDao, ctx2, PartyMiniGameService.OP_AUTO_MATCHING);
        handleOk(ctxDao, ctx3Off, PartyMiniGameService.OP_AUTO_MATCHING);
        long mId = queryLong(ctxDao,
            "SELECT match_id FROM minigame_player WHERE character_id=911 ORDER BY match_id DESC LIMIT 1");
        handleOk(ctxDao, ctx1, PartyMiniGameService.OP_READY);
        handleOk(ctxDao, ctx2, PartyMiniGameService.OP_READY);
        handleOk(ctxDao, ctx3Off, PartyMiniGameService.OP_READY);
        handleOk(ctxDao, ctx1, PartyMiniGameService.OP_START);
        PartyMiniGameService.performAction(ctxDao, mId, 911, 6, t0 + 1_000L);
        PartyMiniGameService.performAction(ctxDao, mId, 912, 6, t0 + 2_000L);
        PartyMiniGameService.performAction(ctxDao, mId, 913, 6, t0 + 3_000L);
        drainFrameOpcodes(ch1);
        drainFrameOpcodes(ch2);
        drainFrameOpcodes(ch3Off);

        long tEnd = t0 + (PartyMiniGameService.DEFAULT_TIME_LIMIT_SEC + 5) * 1000L;
        check(PartyMiniGameService.processTimeouts(ctxDao, tEnd).matchesSettled() == 1,
            "ctx 3-player timeout match settled");
        List<Integer> ops1 = drainFrameOpcodes(ch1);
        List<Integer> ops2 = drainFrameOpcodes(ch2);
        List<Integer> ops3 = drainFrameOpcodes(ch3Off);
        check(ops1.contains(60812) && ops1.contains(9317),
            "ctx timeout online player 911 receives 60812 and 9317, actual=" + ops1);
        check(ops2.contains(60812) && ops2.contains(9317),
            "ctx timeout online player 912 receives 60812 and 9317, actual=" + ops2);
        check(!ops3.contains(60812) && !ops3.contains(9317),
            "ctx timeout offline player 913 receives 0 inventory/gold sync frames, actual=" + ops3);
      } finally {
        PartyMiniGameService.bindSessionWalletSync(null);
        PartyMiniGameService.bindOnlineSessionChecker(null);
        PartyMiniGameService.resetClock();
      }
    } finally {
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
      ch3Off.finishAndReleaseAll();
    }
  }

  private static void testTileRewardActionOrderNoPrematureAndNoFakeGold(
      Database db, P12WaveStateDao dao) throws Exception {
    EmbeddedChannel chA = new EmbeddedChannel();
    EmbeddedChannel chB = new EmbeddedChannel();
    Session sA = new Session("ord-806", chA, Stage.GAME);
    sA.characterId(806);
    sA.accountId(8006L);
    sA.playerSerial(9806);
    sA.account("OrdA");
    Session sB = new Session("ord-807", chB, Stage.GAME);
    sB.characterId(807);
    sB.accountId(8007L);
    sB.playerSerial(9807);
    sB.account("OrdB");

    Map<String, List<Packet>> peerInbox = new LinkedHashMap<>();
    AtomicInteger prematureHookCalls = new AtomicInteger();
    long[] fakeNow = {UTC_DAY_BASE + 30_000_000L};
    PartyMiniGameService.setClock(() -> fakeNow[0]);
    PartyMiniGameService.setPacketSender(
        (sess, pkt) -> peerInbox.computeIfAbsent(sess.id(), ignored -> new ArrayList<>()).add(pkt));
    PartyMiniGameService.setTileRewardPushHook((mid, cid, grant, pkt) -> prematureHookCalls.incrementAndGet());
    try {
      List<Packet> replies = new ArrayList<>();
      check(P12WaveRouter.dispatch(db, sA,
          new Packet(PartyMiniGameService.OP_AUTO_MATCHING, new byte[0]), replies::add), "806 match");
      check(P12WaveRouter.dispatch(db, sB,
          new Packet(PartyMiniGameService.OP_AUTO_MATCHING, new byte[0]), replies::add), "807 match");
      check(P12WaveRouter.dispatch(db, sA,
          new Packet(PartyMiniGameService.OP_READY, new byte[] {1}), replies::add), "806 ready");
      check(P12WaveRouter.dispatch(db, sB,
          new Packet(PartyMiniGameService.OP_READY, new byte[] {1}), replies::add), "807 ready");
      check(P12WaveRouter.dispatch(db, sA,
          new Packet(PartyMiniGameService.OP_START, new byte[0]), replies::add), "806 start");
      replies.clear();
      peerInbox.clear();

      // 1) 806 rolls 6 -> tile 6 (1st stone): strict 55283 -> 30382 (Event_Bind_EnhanceStone) -> 39165
      fakeNow[0] = findTimestampForDice(fakeNow[0] + 1_000L, 806, 6);
      check(P12WaveRouter.dispatch(db, sA,
          new Packet(PartyMiniGameService.OP_ACTION, new byte[0]), replies::add), "806 tile 6 action");
      check(prematureHookCalls.get() == 0, "no premature direct tileRewardPushHook before S2C_ACTION");
      verifyTileRewardActionFrames(replies, peerInbox.getOrDefault(sB.id(), List.of()), 9806, 6);
      replies.clear();
      peerInbox.clear();

      // 2) 807 rolls 3 -> tile 3 (non-stone %3==0): strictly 55283 -> 39165, NO 30382 / NO Gold
      fakeNow[0] = findTimestampForDice(fakeNow[0] + 1_000L, 807, 3);
      check(P12WaveRouter.dispatch(db, sB,
          new Packet(PartyMiniGameService.OP_ACTION, new byte[0]), replies::add), "807 tile 3 action");
      verifyNoTileRewardActionFrames(replies, peerInbox.getOrDefault(sA.id(), List.of()), "tile 3");
      replies.clear();
      peerInbox.clear();

      // 3) 806 rolls 6 -> tile 12 (2nd stone, reaches MAX_TILE_STONES_PER_MATCH=2): 55283 -> 30382 -> 39165
      fakeNow[0] = findTimestampForDice(fakeNow[0] + 1_000L, 806, 6);
      check(P12WaveRouter.dispatch(db, sA,
          new Packet(PartyMiniGameService.OP_ACTION, new byte[0]), replies::add), "806 tile 12 action");
      verifyTileRewardActionFrames(replies, peerInbox.getOrDefault(sB.id(), List.of()), 9806, 12);
      replies.clear();
      peerInbox.clear();

      // 4) 807 rolls 1 (tile 4), then 806 rolls 6 -> tile 18 (over stone cap): NO 30382
      fakeNow[0] = findTimestampForDice(fakeNow[0] + 1_000L, 807, 1);
      check(P12WaveRouter.dispatch(db, sB,
          new Packet(PartyMiniGameService.OP_ACTION, new byte[0]), replies::add), "807 tile 4 action");
      replies.clear();
      peerInbox.clear();

      fakeNow[0] = findTimestampForDice(fakeNow[0] + 1_000L, 806, 6);
      check(P12WaveRouter.dispatch(db, sA,
          new Packet(PartyMiniGameService.OP_ACTION, new byte[0]), replies::add), "806 tile 18 action");
      verifyNoTileRewardActionFrames(replies, peerInbox.getOrDefault(sB.id(), List.of()), "tile 18 over cap");
      PartyMiniGameService.onDisconnect(dao, 806);
    } finally {
      PartyMiniGameService.setTileRewardPushHook(null);
      PartyMiniGameService.resetPacketSender();
      PartyMiniGameService.resetClock();
      chA.finishAndReleaseAll();
      chB.finishAndReleaseAll();
    }
  }

  private static void verifyTileRewardActionFrames(
      List<Packet> actorReplies, List<Packet> matePackets, int expectedSerial, int expectedTile) {
    List<Integer> expectedOps = List.of(
        PartyMiniGameBroadcaster.S2C_ACTION,
        PartyMiniGameBroadcaster.S2C_TILE_REWARD,
        PartyMiniGameBroadcaster.S2C_CHANGED_EVENT_POINT);
    List<Integer> actorOps = actorReplies.stream().map(Packet::opcode).toList();
    List<Integer> mateOps = matePackets.stream().map(Packet::opcode).toList();
    check(actorOps.equals(expectedOps),
        "actor OP_ACTION order 55283->30382->39165 at tile " + expectedTile + ", actual=" + actorOps);
    check(mateOps.equals(expectedOps),
        "mate OP_ACTION order 55283->30382->39165 at tile " + expectedTile + ", actual=" + mateOps);
    for (Packet rewardPkt : List.of(actorReplies.get(1), matePackets.get(1))) {
      Map<String, Object> dec =
          P12BinaryWireCodec.decodeS2c(PartyMiniGameBroadcaster.S2C_TILE_REWARD, rewardPkt.body());
      check("Event_Bind_EnhanceStone".equals(dec.get("ItemId"))
          && !"Gold".equals(dec.get("ItemId"))
          && ((Number) dec.get("ActorSerial")).intValue() == expectedSerial
          && ((Number) dec.get("Count")).longValue() == 1L
          && ((Number) dec.get("TilePosition")).longValue() == expectedTile,
          "30382 carries real Event_Bind_EnhanceStone payload, actual=" + dec);
    }
  }

  private static void verifyNoTileRewardActionFrames(
      List<Packet> actorReplies, List<Packet> matePackets, String label) {
    List<Integer> expectedOps = List.of(
        PartyMiniGameBroadcaster.S2C_ACTION,
        PartyMiniGameBroadcaster.S2C_CHANGED_EVENT_POINT);
    List<Integer> actorOps = actorReplies.stream().map(Packet::opcode).toList();
    List<Integer> mateOps = matePackets.stream().map(Packet::opcode).toList();
    check(actorOps.equals(expectedOps),
        "actor receives no 30382 on " + label + ", actual=" + actorOps);
    check(mateOps.equals(expectedOps),
        "mate receives no 30382 on " + label + ", actual=" + mateOps);
  }

  private static long findTimestampForDice(long baseMillis, int characterId, int desiredDice) {
    for (long candidate = baseMillis; candidate < baseMillis + 100L; candidate++) {
      int dice = 1 + (int) (Math.abs((candidate ^ (characterId * 31L)) % 6L));
      if (dice == desiredDice) {
        return candidate;
      }
    }
    throw new AssertionError("Could not find deterministic timestamp for dice=" + desiredDice);
  }

  private static void seedGameContextStoneTables(
      Database ctxDb, String characterRowsSql, String accountRowsSql) throws Exception {
    try (Connection conn = ctxDb.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT OR IGNORE INTO account(id, login, password_hash) VALUES " + accountRowsSql);
      st.execute("INSERT OR IGNORE INTO game_character(id, account_id, slot_index, name, class_id, "
          + "level, gold, dia) VALUES " + characterRowsSql);
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
          + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL, "
          + "MaxStackCount INTEGER NOT NULL, MaxPossessionLimit INTEGER NOT NULL, "
          + "Grade TEXT NOT NULL, EquipInfo_MaxDurability REAL NOT NULL, "
          + "ItemLevel INTEGER NOT NULL DEFAULT 1, EquipInfo_EquipPart TEXT NOT NULL DEFAULT '', "
          + "src_file TEXT NOT NULL DEFAULT '', EquipInfo_Status_key TEXT NOT NULL DEFAULT '', "
          + "EquipInfo_Status_value TEXT NOT NULL DEFAULT '', "
          + "EquipInfo_BaseStatusId TEXT NOT NULL DEFAULT '')");
      st.execute("CREATE TABLE IF NOT EXISTS item_detail("
          + "equip_id INTEGER PRIMARY KEY, attack_power INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status("
          + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, "
          + "status_key TEXT NOT NULL, value REAL NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map("
          + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL DEFAULT 'ACCOUNT')");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
          + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
          + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL, "
          + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, "
          + "grade TEXT NOT NULL, durability REAL NOT NULL, "
          + "stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL, tab INTEGER NOT NULL, "
          + "enhance_level INTEGER NOT NULL DEFAULT 0, expire_time TEXT NOT NULL DEFAULT '', "
          + "option_choice TEXT NOT NULL DEFAULT '')");
      st.execute("INSERT OR IGNORE INTO inventory_tab_map(code, tab_value, scope) VALUES('CONSUME', 2, 'ACCOUNT')");
      st.execute("INSERT OR IGNORE INTO ItemInfo(row_id, Id, InventoryTab, MaxStackCount, "
          + "MaxPossessionLimit, Grade, EquipInfo_MaxDurability) "
          + "VALUES(7001, 'Event_Bind_EnhanceStone', 'CONSUME', 999, 999, 'COMMON', 0.0)");
    }
  }

  private static GameContext openGameContext(
      Path dbPath, Path resRoot, Database ctxDb, SoloBalance solo) throws Exception {
    ServerConfig cfg = new ServerConfig(
        "127.0.0.1", 39138, 39136, 39135, dbPath.toString(), resRoot.toString(),
        ServerConfig.FrameMode.FRAMED, 4096, "test", "COMFORTABLE", "127.0.0.1", "WARN",
        false, 65389, false, false, "13", false, 1, 1, 1, 60, false, "", solo);
    var ctor = GameContext.class.getDeclaredConstructor(
        ServerConfig.class, Database.class, WaveSpawner.View.class);
    ctor.setAccessible(true);
    return ctor.newInstance(cfg, ctxDb, WaveSpawner.prepareResourceRoot(resRoot.toString()));
  }

  private static Session registerCtxSession(
      GameContext ctx, EmbeddedChannel ch, int charId, long accountId, int serial, String name) {
    Session s = new Session("ctx-" + charId, ch, Stage.GAME);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(serial);
    s.account(name);
    ctx.sessions().add(s);
    return s;
  }

  private static List<Integer> drainFrameOpcodes(EmbeddedChannel channel) {
    List<Integer> opcodes = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] bytes = new byte[buf.readableBytes()];
          buf.readBytes(bytes);
          int off = 0;
          while (off + FrameCodec.HEADER_LEN <= bytes.length) {
            byte[] hdr = new byte[FrameCodec.HEADER_LEN];
            System.arraycopy(bytes, off, hdr, 0, FrameCodec.HEADER_LEN);
            int totalLen = FrameCodec.peekTotalLength(hdr);
            if (totalLen < FrameCodec.HEADER_LEN || off + totalLen > bytes.length) {
              break;
            }
            opcodes.add(FrameCodec.peekOpcode(hdr));
            off += totalLen;
          }
        } finally {
          buf.release();
        }
      }
    }
    return opcodes;
  }
}
