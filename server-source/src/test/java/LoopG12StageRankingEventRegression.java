// 【模块职责】验证 Loop G12 真实波次/竞技场排位、分级领奖前置与防重领、账号限次、观战及大厅状态机。
// 【上游入口与下游输出】在独立临时 SQLite 库中通过 P12WaveRouter 派发真实报文并校验落库与解包字段。
// 【线程模型与不变量】单 JVM 隔离临时库，测试结束恢复时钟并清理临时文件，不触碰玩家存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 G12 排位、领奖、限次或大厅状态机后运行本回归与 P12AllWavesRegression。

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.feature.StageRankingStore;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class LoopG12StageRankingEventRegression {
  private static int assertions;

  private LoopG12StageRankingEventRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("Loop G12 regression failed: " + label);
    }
  }

  private static Session makeSession(int charId, long accountId, int serial, String accountName) {
    Session session = new Session("g12-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.playerSerial(serial);
    session.account(accountName);
    return session;
  }

  private static Map<String, Object> dispatchAndDecode(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled, "dispatched op=0x" + Integer.toHexString(opcode));
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    if (!schema.emitsReply()) {
      return Map.of();
    }
    check(sink.size() == 1, "single reply for op=0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(schema, sink.get(0).body());
  }

  private static long asLong(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).longValue();
  }

  private static int asInt(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).intValue();
  }

  private static void verifyStageAndWaveRanking(Database db, P12WaveStateDao dao) {
    Session unranked = makeSession(999, 999L, 9990, "UnrankedHero");
    Map<String, Object> emptyArena =
        dispatchAndDecode(db, unranked, P12CombatStageService.OP_REQUEST_ARENA_RANK, new byte[0]);
    check(asLong(emptyArena, "RankNumber") == 0L, "empty arena RankNumber=0");
    check(asLong(emptyArena, "TotalRankCount") == 0L, "empty arena TotalRankCount=0");
    check(asLong(emptyArena, "PageIndex") == 0L && asLong(emptyArena, "PageCount") == 0L, "empty arena pages=0");
    check(Boolean.FALSE.equals(emptyArena.get("IsMyRank")), "empty arena IsMyRank=false");

    Map<String, Object> emptyInfo =
        dispatchAndDecode(db, unranked, P12CombatStageService.OP_REQUEST_ARENA_INFO, new byte[0]);
    check(asLong(emptyInfo, "ClearFloorNumber") == 0L && asLong(emptyInfo, "LastSectorClearTime") == 0L,
        "empty arena info zeroed without fake 45L/1L");
    Map<String, Object> emptyClearCnt =
        dispatchAndDecode(db, unranked, P12CombatStageService.OP_REQUEST_ARENA_CLEAR_COUNT, new byte[0]);
    check(asLong(emptyClearCnt, "ClearCount") == 0L, "empty arena clear count=0");

    // Seed Arena: 101 and 102 tie for rank 1; 103 is slower so rank 3; 104 lower floor so rank 4
    check(StageRankingStore.recordArenaClear(dao, 101, "Alpha", 1, 70, 12, 9000, 30000L, 50000L, true), "rec 101");
    check(StageRankingStore.recordArenaClear(dao, 102, "Beta", 2, 70, 12, 9000, 30000L, 50000L, true), "rec 102 tie");
    check(StageRankingStore.recordArenaClear(dao, 103, "Gamma", 3, 68, 12, 9000, 35000L, 60000L, false), "rec 103 slower");
    check(StageRankingStore.recordArenaClear(dao, 104, "Delta", 4, 65, 10, 8000, 25000L, 70000L, false), "rec 104 floor10");
    // Worse record must NOT overwrite 101
    check(!StageRankingStore.recordArenaClear(dao, 101, "Alpha", 1, 70, 8, 5000, 20000L, 90000L, false), "worse ignored");

    StageRankingStore.StageRankPage page1 =
        StageRankingStore.queryPage(dao, StageRankingStore.BOARD_ARENA, 102, 1, 2);
    check(page1.totalRankCount() == 4 && page1.pageIndex() == 1 && page1.pageCount() == 2, "arena pagination p1");
    check(page1.entries().size() == 2 && page1.entries().get(0).rank() == 1 && page1.entries().get(1).rank() == 1,
        "arena tie rank 1,1");
    StageRankingStore.StageRankPage page2 =
        StageRankingStore.queryPage(dao, StageRankingStore.BOARD_ARENA, 103, 2, 2);
    check(page2.entries().size() == 2 && page2.entries().get(0).rank() == 3 && page2.entries().get(1).rank() == 4,
        "arena competition rank 3,4 after tie");

    Session s103 = makeSession(103, 103L, 1030, "Gamma");
    Map<String, Object> list103 = dispatchAndDecode(
        db, s103, P12CombatStageService.OP_REQUEST_ARENA_RANK, new PacketWriter().u32(2).u32(2).toByteArray());
    check(asLong(list103, "RankNumber") == 3L && asLong(list103, "ClearSectorCount") == 12L, "103 wire rank=3");
    check(asLong(list103, "PageIndex") == 2L && asLong(list103, "PageCount") == 2L, "103 wire page 2/2");
    check(Boolean.TRUE.equals(list103.get("IsMyRank")), "103 IsMyRank=true");

    Map<String, Object> searchBeta = dispatchAndDecode(
        db, s103, P12CombatStageService.OP_SEARCH_ARENA_RANK, RoleListBuilder.wstr("Beta"));
    check(asLong(searchBeta, "RankNumber") == 1L && "Beta".equals(searchBeta.get("PlayerId")), "search Beta tie rank=1");
    check(Boolean.FALSE.equals(searchBeta.get("IsMyRank")), "searching other player IsMyRank=false");

    Map<String, Object> unrankedArena =
        dispatchAndDecode(db, unranked, P12CombatStageService.OP_REQUEST_ARENA_RANK, new byte[0]);
    check(asLong(unrankedArena, "RankNumber") == 0L && asLong(unrankedArena, "TotalRankCount") == 4L,
        "unranked player returns RankNumber=0 on populated board");
    Map<String, Object> missingSearch = dispatchAndDecode(
        db, unranked, P12CombatStageService.OP_SEARCH_ARENA_RANK, RoleListBuilder.wstr("GhostPlayer"));
    check(asLong(missingSearch, "RankNumber") == 0L && asInt(missingSearch, "Result") == 1,
        "missing player search returns RankNumber=0 Result=1");

    // Monster Wave board (isolated from Arena)
    check(StageRankingStore.recordMonsterWaveClear(dao, 201, "WaveA", 5, 70, 20, 15000, 90000L, 40000L, true), "mw 201");
    check(StageRankingStore.recordMonsterWaveClear(dao, 202, "WaveB", 6, 70, 20, 15000, 85000L, 38000L, true), "mw 202 faster");
    Session s201 = makeSession(201, 201L, 2010, "WaveA");
    Map<String, Object> mwList =
        dispatchAndDecode(db, s201, P12CombatStageService.OP_MONSTER_WAVE_RANK, new byte[0]);
    check(asLong(mwList, "RankNumber") == 2L && asLong(mwList, "Point") == 15000L, "WaveA ranked 2 behind faster WaveB");
    Map<String, Object> mwSearch = dispatchAndDecode(
        db, s201, P12CombatStageService.OP_SEARCH_MONSTER_WAVE_RANK, RoleListBuilder.wstr("WaveB"));
    check(asLong(mwSearch, "RankNumber") == 1L && "WaveB".equals(mwSearch.get("PlayerId")), "mw search WaveB rank=1");
    Map<String, Object> mwUnranked =
        dispatchAndDecode(db, unranked, P12CombatStageService.OP_MONSTER_WAVE_RANK, new byte[0]);
    check(asLong(mwUnranked, "RankNumber") == 0L, "unranked monster wave returns 0");
  }

  private static void verifyGradedRewardPrerequisiteAndIdempotency(Database db, P12WaveStateDao dao) {
    Session hero = makeSession(301, 301L, 3010, "GradedHero");
    // Without clear -> rejected, no floor increment
    Map<String, Object> noClear =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new byte[0]);
    check(asLong(noClear, "ClearedSectorCount") == 0L && "".equals(noClear.get("MvpPlayerId")),
        "graded reward blocked without clear");
    check(dao.loadProgressionLevel(301, "arena_clear_floor", 0) == 0, "no fake arena_clear_floor increment");
    check(dao.loadProgressionLevel(301, "arena_clear_count", 0) == 0, "no fake arena_clear_count increment");

    // Record authoritative graded clear of 5 sectors
    StageEventLimitStore.recordGradedClear(dao, 301, StageEventLimitStore.DEFAULT_GRADED_STAGE, 5, 3, 42000L);

    // Request tier 6 (> 5) -> rejected
    Map<String, Object> overTier = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(6).toByteArray());
    check(asLong(overTier, "ClearedSectorCount") == 0L, "tier above cleared floor rejected");

    // Request tier 3 -> granted once
    Map<String, Object> tier3 = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(3).toByteArray());
    check(asLong(tier3, "ClearedSectorCount") == 3L && "GradedHero".equals(tier3.get("MvpPlayerId"))
        && asInt(tier3, "MvpPlayerClass") == 3, "tier 3 granted once");

    // Re-request tier 3 -> rejected (one-time claim)
    Map<String, Object> tier3Dup = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(3).toByteArray());
    check(asLong(tier3Dup, "ClearedSectorCount") == 0L, "duplicate tier 3 claim rejected");

    // Request tier 5 -> granted once, then duplicate rejected
    Map<String, Object> tier5 = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(5).toByteArray());
    check(asLong(tier5, "ClearedSectorCount") == 5L, "tier 5 granted once");
    Map<String, Object> tier5Dup = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(5).toByteArray());
    check(asLong(tier5Dup, "ClearedSectorCount") == 0L, "duplicate tier 5 rejected");
    check(dao.loadProgressionLevel(301, "arena_clear_floor", 0) == 0, "graded reward never increments arena_clear_floor");
  }

  private static void verifyAccountLimitsEventAdmissionAndHuntingEnd(Database db, P12WaveStateDao dao)
      throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character (id INTEGER PRIMARY KEY, account_id INTEGER, level INTEGER)");
      st.execute("INSERT OR REPLACE INTO game_character VALUES (401, 9001, 50), (402, 9001, 50), (403, 9002, 5)");
    }
    StageEventLimitStore.configureStageLimitRule(dao, "Event_GoldVault", 2, 3, true, 10);
    StageEventLimitStore.useClock(Clock.fixed(Instant.parse("2026-12-28T10:00:00Z"), ZoneOffset.UTC));
    try {
      Session altA = makeSession(401, 9001L, 4010, "SharedAcct");
      Session altB = makeSession(402, 9001L, 4020, "SharedAcct");
      Session lowLvl = makeSession(403, 9002L, 4030, "Newbie");

      Map<String, Object> initList =
          dispatchAndDecode(db, altA, P12CombatStageService.OP_LIST_ACCOUNT_STAGE_LIMIT, new byte[0]);
      check(asLong(initList, "Index") == 0L, "fresh account stage limit Index=0");

      // Empty event stage rejected
      Map<String, Object> emptyStart =
          dispatchAndDecode(db, altA, P12CombatStageService.OP_START_EVENT_STAGE, new byte[0]);
      check(Boolean.FALSE.equals(emptyStart.get("IsValidationPass")), "empty event stage rejected");

      // Under-level character rejected
      byte[] vaultBody = RoleListBuilder.wstr("Event_GoldVault");
      Map<String, Object> lowStart =
          dispatchAndDecode(db, lowLvl, P12CombatStageService.OP_START_EVENT_STAGE, vaultBody);
      check(Boolean.FALSE.equals(lowStart.get("IsValidationPass")), "under-level character rejected");

      // Hunting end without active session rejected
      Map<String, Object> earlyEnd =
          dispatchAndDecode(db, altA, P12CombatStageService.OP_NPC_HUNTING_END, new byte[0]);
      check(asInt(earlyEnd, "EndType") == 1 && dao.loadProgressionLevel(401, "npc_hunting_clears", 0) == 0,
          "hunting end without active run rejected");

      // Shared account quota across altA and altB on Day 1 (dailyLimit=2, weeklyLimit=3)
      check(Boolean.TRUE.equals(
          dispatchAndDecode(db, altA, P12CombatStageService.OP_START_EVENT_STAGE, vaultBody).get("IsValidationPass")),
          "day1 altA entry 1/2");
      check(Boolean.TRUE.equals(
          dispatchAndDecode(db, altB, P12CombatStageService.OP_START_EVENT_STAGE, vaultBody).get("IsValidationPass")),
          "day1 altB entry 2/2");
      check(Boolean.FALSE.equals(
          dispatchAndDecode(db, altA, P12CombatStageService.OP_START_EVENT_STAGE, vaultBody).get("IsValidationPass")),
          "day1 3rd entry blocked by shared daily limit");

      Map<String, Object> afterDay1 =
          dispatchAndDecode(db, altB, P12CombatStageService.OP_LIST_ACCOUNT_STAGE_LIMIT, new byte[0]);
      check(asLong(afterDay1, "Index") == 1L, "account limit list Index=1 after consuming 1 stage");
      StageEventLimitStore.AccountStageLimitSnapshot snapDay1 =
          StageEventLimitStore.listAccountLimits(dao, 9001L, Instant.parse("2026-12-28T10:00:00Z"));
      check(Integer.valueOf(2).equals(snapDay1.dailyUsed().get("Event_GoldVault"))
          && Integer.valueOf(2).equals(snapDay1.weeklyUsed().get("Event_GoldVault")),
          "account daily=2 weekly=2 persisted");

      // Valid hunting end once, duplicate rejected
      Map<String, Object> goodEnd =
          dispatchAndDecode(db, altA, P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(0).toByteArray());
      check(asInt(goodEnd, "EndType") == 0 && dao.loadProgressionLevel(401, "npc_hunting_clears", 0) == 1,
          "active hunting end counted once");
      Map<String, Object> dupEnd =
          dispatchAndDecode(db, altA, P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(0).toByteArray());
      check(asInt(dupEnd, "EndType") == 1 && dao.loadProgressionLevel(401, "npc_hunting_clears", 0) == 1,
          "duplicate hunting end rejected");
      // Aborted end (EndType=2) closes altB without incrementing clears
      Map<String, Object> abortEnd =
          dispatchAndDecode(db, altB, P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(2).toByteArray());
      check(asInt(abortEnd, "EndType") == 2 && dao.loadProgressionLevel(402, "npc_hunting_clears", 0) == 0,
          "aborted hunting end does not increment clear count");

      // Day 2 (same week): 1 entry passes (weekly 3/3), next blocked by weekly limit
      StageEventLimitStore.useClock(Clock.fixed(Instant.parse("2026-12-29T10:00:00Z"), ZoneOffset.UTC));
      check(Boolean.TRUE.equals(
          dispatchAndDecode(db, altA, P12CombatStageService.OP_START_EVENT_STAGE, vaultBody).get("IsValidationPass")),
          "day2 entry 1/2 weekly 3/3 passes");
      check(Boolean.FALSE.equals(
          dispatchAndDecode(db, altB, P12CombatStageService.OP_START_EVENT_STAGE, vaultBody).get("IsValidationPass")),
          "day2 2nd entry blocked by weekly limit 3/3");

      // Next ISO week resets both daily and weekly limits
      StageEventLimitStore.useClock(Clock.fixed(Instant.parse("2027-01-04T10:00:00Z"), ZoneOffset.UTC));
      check(Boolean.TRUE.equals(
          dispatchAndDecode(db, altB, P12CombatStageService.OP_START_EVENT_STAGE, vaultBody).get("IsValidationPass")),
          "next week resets weekly quota");
    } finally {
      StageEventLimitStore.resetClock();
    }
  }

  private static void verifyLobbySpectateCombatChaosDiceAndDps(Database db, P12WaveStateDao dao) {
    Session host = makeSession(501, 501L, 5010, "HostPlayer");
    Session watcher = makeSession(502, 502L, 5020, "Spectator");

    // Watch stage: missing room rejected, self-watch rejected, active room succeeds, closed rejected
    Map<String, Object> missingWatch = dispatchAndDecode(
        db, watcher, P12CombatStageService.OP_WATCH_STAGE, new PacketWriter().u32(77).toByteArray());
    check(asLong(missingWatch, "RoomNumber") == 0L && asInt(missingWatch, "StageHash") == 0,
        "missing watch room returns 0");
    StageLobbyStateStore.registerWatchableRoom(dao, 77L, 501, 0x1234, "BossSector03", 4, 2, false);
    Map<String, Object> selfWatch = dispatchAndDecode(
        db, host, P12CombatStageService.OP_WATCH_STAGE, new PacketWriter().u32(77).toByteArray());
    check(asLong(selfWatch, "RoomNumber") == 0L, "host cannot watch own room");
    Map<String, Object> okWatch = dispatchAndDecode(
        db, watcher, P12CombatStageService.OP_WATCH_STAGE, new PacketWriter().u32(77).toByteArray());
    check(asLong(okWatch, "RoomNumber") == 77L && "BossSector03".equals(okWatch.get("SectorId"))
        && asInt(okWatch, "Difficulty") == 4 && asInt(okWatch, "StageHash") == 0x1234,
        "valid watch returns real room metadata");
    StageLobbyStateStore.closeWatchableRoom(dao, 77L);
    Map<String, Object> closedWatch = dispatchAndDecode(
        db, watcher, P12CombatStageService.OP_WATCH_STAGE, new PacketWriter().u32(77).toByteArray());
    check(asLong(closedWatch, "RoomNumber") == 0L, "closed room cannot be watched");

    // Role combat select & cancel state machine
    Map<String, Object> badSelect = dispatchAndDecode(
        db, host, P12CombatStageService.OP_ROLE_COMBAT_SELECT, new byte[0]);
    check(asInt(badSelect, "Result") == 1, "empty role combat select rejected");
    byte[] badDiffBody = new PacketWriter().bytes(RoleListBuilder.wstr("Ep02Stage01")).u32(999).toByteArray();
    Map<String, Object> badDiff = dispatchAndDecode(
        db, host, P12CombatStageService.OP_ROLE_COMBAT_SELECT, badDiffBody);
    check(asInt(badDiff, "Result") == 1, "invalid stage difficulty rejected");
    Map<String, Object> earlyCancel = dispatchAndDecode(
        db, host, P12CombatStageService.OP_ROLE_COMBAT_CANCEL, new byte[0]);
    check(asInt(earlyCancel, "Result") == 1, "cancel without active selection rejected");

    byte[] validSelectBody = new PacketWriter().bytes(RoleListBuilder.wstr("Ep02Stage01")).u32(3).toByteArray();
    Map<String, Object> okSelect = dispatchAndDecode(
        db, host, P12CombatStageService.OP_ROLE_COMBAT_SELECT, validSelectBody);
    check(asInt(okSelect, "Result") == 0 && "Ep02Stage01".equals(okSelect.get("StageId"))
        && asInt(okSelect, "DifficultyType") == 3, "valid role combat select accepted");
    dispatchAndDecode(db, host, P12CombatStageService.OP_ROLE_CHANGE_READY, new byte[] {1});
    Map<String, Object> lockedSelect = dispatchAndDecode(
        db, host, P12CombatStageService.OP_ROLE_COMBAT_SELECT, validSelectBody);
    check(asInt(lockedSelect, "Result") == 1, "role combat select rejected while ready-locked");
    Map<String, Object> okCancel = dispatchAndDecode(
        db, host, P12CombatStageService.OP_ROLE_COMBAT_CANCEL, new byte[0]);
    check(asInt(okCancel, "Result") == 0 && dao.loadProgressionLevel(501, "role_change_ready", 1) == 0,
        "cancel clears stage and ready state");

    // Chaos Tower difficulty validation
    dao.upsertProgressionState(501, "chaos_tower_max_difficulty", "5", 5);
    dispatchAndDecode(db, host, P12CombatStageService.OP_SELECT_CHAOS_DIFFICULTY, new PacketWriter().u32(-1).toByteArray());
    dispatchAndDecode(db, host, P12CombatStageService.OP_SELECT_CHAOS_DIFFICULTY, new PacketWriter().u32(8).toByteArray());
    check(dao.loadProgressionLevel(501, "chaos_tower_difficulty", 0) == 0, "invalid/locked chaos difficulty ignored");
    dispatchAndDecode(db, host, P12CombatStageService.OP_SELECT_CHAOS_DIFFICULTY, new PacketWriter().u32(4).toByteArray());
    check(dao.loadProgressionLevel(501, "chaos_tower_difficulty", 0) == 4, "valid chaos difficulty persisted");

    // Dice roll range & anti-reroll per round
    Map<String, Object> roll1 = dispatchAndDecode(
        db, host, P12CombatStageService.OP_ROLL_DICE, new PacketWriter().u32(900).toByteArray());
    int rolledVal = asInt(roll1, "RandomNumber");
    check(asInt(roll1, "Result") == 0 && rolledVal >= 1 && rolledVal <= 100, "round dice roll in [1,100]");
    Map<String, Object> rollDup = dispatchAndDecode(
        db, host, P12CombatStageService.OP_ROLL_DICE, new PacketWriter().u32(900).toByteArray());
    check(asInt(rollDup, "Result") == 1 && asInt(rollDup, "RandomNumber") == rolledVal,
        "duplicate round dice roll rejected with original value");

    // Village DPS monotonic persistence & boundary guards
    dispatchAndDecode(db, host, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u32(123).toByteArray());
    dispatchAndDecode(db, host, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(-1L).toByteArray());
    dispatchAndDecode(db, host, P12CombatStageService.OP_CHANGE_VILLAGE_DPS,
        new PacketWriter().u64(StageLobbyStateStore.MAX_VALID_VILLAGE_DPS + 1L).toByteArray());
    check(P12CombatStageService.peakVillageDps(dao, 501) == 0L, "invalid/overflow village DPS rejected");

    host.currentStage("Ep01Village01");
    dispatchAndDecode(db, host, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(50000L).toByteArray());
    dispatchAndDecode(db, host, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(30000L).toByteArray());
    check(P12CombatStageService.peakVillageDps(dao, 501) == 50000L, "lower village DPS preserves peak");
    host.currentStage("Ep01Stage01");
    dispatchAndDecode(db, host, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(99999L).toByteArray());
    check(P12CombatStageService.peakVillageDps(dao, 501) == 50000L, "combat dungeon cannot update village DPS");
    host.currentStage("Ep01Village01");
    dispatchAndDecode(db, host, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(95000L).toByteArray());
    check(P12CombatStageService.peakVillageDps(dao, 501) == 95000L, "higher village DPS updates peak");
  }

  private static void verifyDiceRoundAndVillageDpsGuards(Database db, P12WaveStateDao dao)
      throws Exception {
    Session diceHero = makeSession(601, 601L, 6010, "DiceGuardHero");
    // 0x4214: empty body (roundId=0), explicit roundId=0, and negative roundId must all be rejected
    Map<String, Object> emptyRoll =
        dispatchAndDecode(db, diceHero, P12CombatStageService.OP_ROLL_DICE, new byte[0]);
    check(asInt(emptyRoll, "Result") == 1 && asInt(emptyRoll, "RandomNumber") == 0,
        "empty 0x4214 rejected with Result=1 RandomNumber=0");
    Map<String, Object> zeroRoll1 = dispatchAndDecode(
        db, diceHero, P12CombatStageService.OP_ROLL_DICE, new PacketWriter().u32(0).toByteArray());
    Map<String, Object> zeroRoll2 = dispatchAndDecode(
        db, diceHero, P12CombatStageService.OP_ROLL_DICE, new PacketWriter().u32(0).toByteArray());
    check(asInt(zeroRoll1, "Result") == 1 && asInt(zeroRoll1, "RandomNumber") == 0
        && asInt(zeroRoll2, "Result") == 1 && asInt(zeroRoll2, "RandomNumber") == 0,
        "repeated roundId=0 never rolls random number");
    Map<String, Object> negRoll = dispatchAndDecode(
        db, diceHero, P12CombatStageService.OP_ROLL_DICE, new PacketWriter().u32(-7).toByteArray());
    check(asInt(negRoll, "Result") == 1 && asInt(negRoll, "RandomNumber") == 0,
        "negative roundId rejected with Result=1 RandomNumber=0");
    check("".equals(dao.getPreference(601, "last_dice_roll", "")),
        "rejected roundId<=0 does not write last_dice_roll");

    // Valid roundId > 0 succeeds once, then duplicate returns original roll with Result=1
    Map<String, Object> validRoll = dispatchAndDecode(
        db, diceHero, P12CombatStageService.OP_ROLL_DICE, new PacketWriter().u32(1001).toByteArray());
    int rolled = asInt(validRoll, "RandomNumber");
    check(asInt(validRoll, "Result") == 0 && rolled >= 1 && rolled <= 100,
        "positive roundId succeeds with roll in [1,100]");
    Map<String, Object> dupRoll = dispatchAndDecode(
        db, diceHero, P12CombatStageService.OP_ROLL_DICE, new PacketWriter().u32(1001).toByteArray());
    check(asInt(dupRoll, "Result") == 1 && asInt(dupRoll, "RandomNumber") == rolled,
        "duplicate positive roundId returns original roll");
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM g12_dice_roll_log WHERE character_id = ? AND round_id <= 0")) {
      ps.setInt(1, 601);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next() && rs.getInt(1) == 0, "no round_id<=0 persisted in g12_dice_roll_log");
      }
    }

    // 0x140C: online session (channel != null) requires valid town stage
    EmbeddedChannel onlineChannel = new EmbeddedChannel();
    try {
      Session online = new Session("g12-online-602", onlineChannel, null);
      online.characterId(602);
      online.accountId(602L);
      online.playerSerial(6020);
      online.account("OnlineDpsHero");

      // Null and blank currentStage rejected for online session
      Map<String, Object> nullStageReply = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(40000L).toByteArray());
      check(asLong(nullStageReply, "Value") == 0L && P12CombatStageService.peakVillageDps(dao, 602) == 0L,
          "online null currentStage rejected");
      online.currentStage("   ");
      Map<String, Object> blankStageReply = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(45000L).toByteArray());
      check(asLong(blankStageReply, "Value") == 0L && P12CombatStageService.peakVillageDps(dao, 602) == 0L,
          "online blank currentStage rejected");

      // Combat dungeon stages rejected for online session
      online.currentStage("Ep01Stage01");
      Map<String, Object> dungeonReply = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(50000L).toByteArray());
      check(asLong(dungeonReply, "Value") == 0L && P12CombatStageService.peakVillageDps(dao, 602) == 0L,
          "online combat dungeon rejected");
      online.currentStage("Ep01VillageStage01");
      Map<String, Object> hybridDungeonReply = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(55000L).toByteArray());
      check(asLong(hybridDungeonReply, "Value") == 0L && P12CombatStageService.peakVillageDps(dao, 602) == 0L,
          "online village-named stage dungeon rejected");

      // Valid town scenes accepted monotonically for online session
      online.currentStage("Ep01Village01");
      Map<String, Object> villageReply = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(60000L).toByteArray());
      check(asLong(villageReply, "Value") == 60000L && P12CombatStageService.peakVillageDps(dao, 602) == 60000L,
          "online Ep01Village01 updates peak");
      online.currentStage("TownA");
      Map<String, Object> townReply = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(70000L).toByteArray());
      check(asLong(townReply, "Value") == 70000L && P12CombatStageService.peakVillageDps(dao, 602) == 70000L,
          "online TownA updates peak");
      online.currentStage("Lobby01");
      Map<String, Object> lobbyReply = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(80000L).toByteArray());
      check(asLong(lobbyReply, "Value") == 80000L && P12CombatStageService.peakVillageDps(dao, 602) == 80000L,
          "online Lobby01 updates peak");

      // Leaving town to empty stage or dungeon returns existing peak without overwriting
      online.currentStage("");
      Map<String, Object> leftTownReply = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(99999L).toByteArray());
      check(asLong(leftTownReply, "Value") == 80000L && P12CombatStageService.peakVillageDps(dao, 602) == 80000L,
          "online empty stage preserves existing peak");
    } finally {
      onlineChannel.finishAndReleaseAll();
    }

    // 0x140C: offline session (channel == null) preserves compatibility with unset currentStage
    Session offline = makeSession(603, 603L, 6030, "OfflineDpsHero");
    Map<String, Object> offlineNoStage = dispatchAndDecode(
        db, offline, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(42000L).toByteArray());
    check(asLong(offlineNoStage, "Value") == 42000L && P12CombatStageService.peakVillageDps(dao, 603) == 42000L,
        "offline channel==null without currentStage remains compatible");
    offline.currentStage("Ep01Stage01");
    Map<String, Object> offlineDungeon = dispatchAndDecode(
        db, offline, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(99000L).toByteArray());
    check(asLong(offlineDungeon, "Value") == 42000L && P12CombatStageService.peakVillageDps(dao, 603) == 42000L,
        "offline combat dungeon still rejected");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-loop-g12-");
    Path dbPath = dir.resolve("g12.db");
    Database db = new Database(dbPath.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      verifyStageAndWaveRanking(db, dao);
      verifyGradedRewardPrerequisiteAndIdempotency(db, dao);
      verifyAccountLimitsEventAdmissionAndHuntingEnd(db, dao);
      verifyLobbySpectateCombatChaosDiceAndDps(db, dao);
      verifyDiceRoundAndVillageDpsGuards(db, dao);
      System.out.println("{\"loopG12Assertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }
}
