// 【模块职责】验证组队小游戏同账号互斥、最短计奖时长、60 秒账号冷却、UTC 日上限与既有结算契约。
// 【上游入口与下游输出】在独立临时 SQLite 库中通过 P12WaveRouter 与 PartyMiniGameService 验证落库及回包。
// 【线程模型与不变量】单 JVM 隔离临时库，关闭前释放 P12WaveRouter 批写引擎并清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 PartyMiniGameService 匹配或奖励规则后运行本回归与 PhaseEPvpRaidRegression。
package org.jfzr.pvp;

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
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;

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
          + "(609, 6009, 0, 0), (610, 6010, 0, 0)");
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
}
