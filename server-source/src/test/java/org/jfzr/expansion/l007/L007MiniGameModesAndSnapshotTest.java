// 【模块职责】全面验证 L007 多模式规则、完美冲线彩蛋、统一防刷门控、协议快照往返、UTC 00:00 切日与 SQLite 重启持久化计数。
// 【上游入口与下游输出】独立 main 测试类，直接调用 L007 扩展类并与 SQLite minigame_* 表及原生协议编解码器交叉校验。
// 【线程模型与不变量】单 JVM 临时 SQLite 隔离测试，任何断言失败立即抛出 AssertionError，退出前清理临时库。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译后以 java -ea 运行 org.jfzr.expansion.l007.L007MiniGameModesAndSnapshotTest。
package org.jfzr.expansion.l007;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l007.L007MiniGameEasterEggSettler.AntiFarmContext;
import org.jfzr.expansion.l007.L007MiniGameEasterEggSettler.LiveRankEntry;
import org.jfzr.expansion.l007.L007MiniGameEasterEggSettler.MatchSettlement;
import org.jfzr.expansion.l007.L007MiniGameEasterEggSettler.PlayerRunRecord;
import org.jfzr.expansion.l007.L007MiniGameEasterEggSettler.PlayerSettlement;
import org.jfzr.expansion.l007.L007MiniGameModeCatalog.ModeConfig;
import org.jfzr.expansion.l007.L007MiniGameModeCatalog.ModeKind;
import org.jfzr.expansion.l007.L007MiniGameModeCatalog.TileEventKind;
import org.jfzr.expansion.l007.L007MiniGameModeCatalog.TileStepOutcome;
import org.jfzr.expansion.l007.L007MiniGameProtocolSnapshot.DailyCountLedger;
import org.jfzr.expansion.l007.L007MiniGameProtocolSnapshot.DecodedEndPayload;
import org.jfzr.expansion.l007.L007MiniGameProtocolSnapshot.PlayerEndRewardEntry;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.PartyMiniGameBroadcaster;
import org.jfzr.pvp.PartyMiniGameService;

public final class L007MiniGameModesAndSnapshotTest {
  private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
  private static int assertions;

  private L007MiniGameModesAndSnapshotTest() {}

  public static void main(String[] args) throws Exception {
    testPartySizeThresholdsAndModeDistinctness();
    testCatalogUsesOnlyVerifiedRealItemId();
    testTileEventsAcrossModes();
    testPerfectFinishPositiveAndNegativeCases();
    testAntiFarmGateBlocksGoldAndChests();
    testProtocolSnapshotRoundTrips();
    testUtc0000BoundaryAndNoShanghai0600Drift();
    testSqliteDailyCountsPureStoneAndRestartPersistence();
    System.out.println(
        "PASS: L007MiniGameModesAndSnapshotTest (" + assertions + " assertions passed)");
  }

  private static void testCatalogUsesOnlyVerifiedRealItemId() {
    for (ModeConfig mode : L007MiniGameModeCatalog.allModes()) {
      check(
          L007TileRewardEscrow.ENHANCE_STONE_ITEM_ID.equals(mode.easterEggChestItemId()),
          mode.modeCode() + " uses verified real item Event_Bind_EnhanceStone");
      check(
          !mode.easterEggChestItemId().startsWith("Item_MiniGame_"),
          mode.modeCode() + " does not reference fictional Item_MiniGame_*_Box");
      check(mode.easterEggChestCount() > 0, mode.modeCode() + " has positive reward count");
    }
    ModeConfig obstacle = L007MiniGameModeCatalog.resolveByKind(ModeKind.OBSTACLE_RACE);
    ModeConfig coop = L007MiniGameModeCatalog.resolveByKind(ModeKind.TEAM_COOP);
    ModeConfig sprint = L007MiniGameModeCatalog.resolveByKind(ModeKind.TIME_ATTACK_SPRINT);
    check(
        obstacle.easterEggChestCount() < coop.easterEggChestCount()
            && coop.easterEggChestCount() < sprint.easterEggChestCount(),
        "Verified item counts are differentiated across the 3 modes");
  }

  private static void testPartySizeThresholdsAndModeDistinctness() {
    List<ModeConfig> modes = L007MiniGameModeCatalog.allModes();
    check(modes.size() == 3, "Catalog exposes 3 distinct modes");
    ModeConfig obstacle = L007MiniGameModeCatalog.resolveByKind(ModeKind.OBSTACLE_RACE);
    ModeConfig coop = L007MiniGameModeCatalog.resolveByKind(ModeKind.TEAM_COOP);
    ModeConfig sprint = L007MiniGameModeCatalog.resolveByKind(ModeKind.TIME_ATTACK_SPRINT);

    check(obstacle.modeHash() != coop.modeHash() && coop.modeHash() != sprint.modeHash(),
        "All three modes have distinct mode hashes");
    check(sprint.timeLimitSec() < obstacle.timeLimitSec() && obstacle.timeLimitSec() < coop.timeLimitSec(),
        "Time limits are differentiated per mode");

    for (ModeConfig mode : modes) {
      check(!L007MiniGameModeCatalog.isPartySizeEligible(mode, 1), mode.modeCode() + " rejects 1 player");
      check(L007MiniGameModeCatalog.isPartySizeEligible(mode, 2), mode.modeCode() + " accepts 2 players");
      check(L007MiniGameModeCatalog.isPartySizeEligible(mode, 4), mode.modeCode() + " accepts 4 players");
      check(!L007MiniGameModeCatalog.isPartySizeEligible(mode, 5), mode.modeCode() + " rejects 5 players");
    }

    boolean rejectedSolo = false;
    try {
      L007MiniGameEasterEggSettler.settle(
          obstacle, List.of(makeRun(101, 1001, "Solo", 200, 0, 30_000L, 8, 0, 0, true, validGate(1_780_000_000_000L))), 1_780_000_000_000L);
    } catch (IllegalArgumentException expected) {
      rejectedSolo = true;
    }
    check(rejectedSolo, "Settler rejects ineligible solo party size");
  }

  private static void testTileEventsAcrossModes() {
    ModeConfig obstacle = L007MiniGameModeCatalog.resolveByKind(ModeKind.OBSTACLE_RACE);
    TileStepOutcome hit = L007MiniGameModeCatalog.evaluateStep(obstacle, 1, 3, false, 15_000L);
    check(hit.eventKind() == TileEventKind.OBSTACLE && hit.obstacleHit(), "Obstacle tile triggers hit when not dodged");
    check(hit.newPosition() == 3 && hit.scoreDelta() < 0, "Obstacle hit pushes back 1 tile and penalizes score");

    TileStepOutcome dodged = L007MiniGameModeCatalog.evaluateStep(obstacle, 1, 3, true, 15_000L);
    check(dodged.eventKind() == TileEventKind.OBSTACLE && !dodged.obstacleHit(), "Dodged obstacle avoids collision");
    check(dodged.newPosition() == 4 && dodged.scoreDelta() > 0, "Dodged obstacle awards agility score");

    ModeConfig coop = L007MiniGameModeCatalog.resolveByKind(ModeKind.TEAM_COOP);
    TileStepOutcome switchStep = L007MiniGameModeCatalog.evaluateStep(coop, 2, 3, false, 20_000L);
    check(switchStep.eventKind() == TileEventKind.COOP_SWITCH && switchStep.teamScoreDelta() == 60,
        "Team coop switch tile grants team synergy points");

    ModeConfig sprint = L007MiniGameModeCatalog.resolveByKind(ModeKind.TIME_ATTACK_SPRINT);
    TileStepOutcome turbo = L007MiniGameModeCatalog.evaluateStep(sprint, 0, 2, false, 12_000L);
    check(turbo.eventKind() == TileEventKind.BOOST && turbo.newPosition() == 4 && turbo.scoreDelta() == 50,
        "Time-attack boost advances extra tiles with sprint boost score");

    TileStepOutcome fastGoal = L007MiniGameModeCatalog.evaluateStep(sprint, 22, 3, false, 25_000L);
    TileStepOutcome slowGoal = L007MiniGameModeCatalog.evaluateStep(sprint, 22, 3, false, 40_000L);
    check(fastGoal.reachedGoal() && fastGoal.scoreDelta() > slowGoal.scoreDelta(),
        "Time-attack sprint goal applies multiplier when finishing under sprint threshold");
  }

  private static void testPerfectFinishPositiveAndNegativeCases() {
    long nowMs = shanghaiMillis(2026, 6, 15, 14, 0, 0);
    AntiFarmContext okGate = validGate(nowMs);

    // 1) OBSTACLE_RACE: player 1 perfect, player 2 hit obstacle, player 3 timed out
    ModeConfig obstacle = L007MiniGameModeCatalog.resolveByKind(ModeKind.OBSTACLE_RACE);
    List<PlayerRunRecord> obstacleRuns =
        List.of(
            makeRun(1, 11, "PerfectRunner", 320, 0, 42_000L, 8, 0, 0, true, okGate),
            makeRun(2, 12, "HitObstacle", 310, 0, 44_000L, 9, 0, 1, true, okGate),
            makeRun(3, 13, "TimedOut", 300, 0, 46_000L, 9, 1, 0, true, okGate));
    List<LiveRankEntry> live = L007MiniGameEasterEggSettler.computeLiveRankings(obstacle, obstacleRuns);
    check(live.size() == 3 && live.getFirst().characterId() == 1, "Live ranking orders highest score first");

    MatchSettlement obstacleRes = L007MiniGameEasterEggSettler.settle(obstacle, obstacleRuns, nowMs);
    PlayerSettlement p1 = obstacleRes.rankings().get(0);
    PlayerSettlement p2 = obstacleRes.rankings().get(1);
    PlayerSettlement p3 = obstacleRes.rankings().get(2);
    check(p1.perfectFinish() && p1.easterEggChests().size() == 1
        && obstacle.easterEggChestItemId().equals(p1.easterEggChests().getFirst().itemId()),
        "Obstacle perfect finish unlocks obstacle easter-egg chest");
    check(!p2.perfectFinish() && p2.easterEggChests().isEmpty(),
        "Obstacle collision blocks perfect-finish easter-egg chest");
    check(!p3.perfectFinish() && p3.easterEggChests().isEmpty(),
        "Turn timeout blocks perfect-finish easter-egg chest");

    // 2) TEAM_COOP: milestone reached vs milestone missed
    ModeConfig coop = L007MiniGameModeCatalog.resolveByKind(ModeKind.TEAM_COOP);
    MatchSettlement coopWin =
        L007MiniGameEasterEggSettler.settle(
            coop,
            List.of(
                makeRun(21, 210, "CoopA", 260, 100, 80_000L, 10, 0, 0, true, okGate),
                makeRun(22, 220, "CoopB", 240, 80, 85_000L, 11, 0, 0, true, okGate)),
            nowMs);
    check(coopWin.teamMilestoneReached() && coopWin.totalTeamScore() >= coop.teamMilestoneScore(),
        "Team coop reaches team milestone");
    check(coopWin.rankings().get(0).perfectFinish()
        && coop.easterEggChestItemId().equals(coopWin.rankings().get(0).easterEggChests().getFirst().itemId()),
        "Team coop milestone + zero faults unlocks coop easter-egg chest");

    MatchSettlement coopLow =
        L007MiniGameEasterEggSettler.settle(
            coop,
            List.of(
                makeRun(21, 210, "CoopA", 120, 20, 80_000L, 10, 0, 0, true, okGate),
                makeRun(22, 220, "CoopB", 110, 20, 85_000L, 11, 0, 0, true, okGate)),
            nowMs);
    check(!coopLow.teamMilestoneReached() && coopLow.rankings().get(0).easterEggChests().isEmpty(),
        "Team coop without milestone does not trigger coop easter-egg chest");

    // 3) TIME_ATTACK_SPRINT: fast finish gets multiplier + chest; over target time gets no chest
    ModeConfig sprint = L007MiniGameModeCatalog.resolveByKind(ModeKind.TIME_ATTACK_SPRINT);
    MatchSettlement sprintRes =
        L007MiniGameEasterEggSettler.settle(
            sprint,
            List.of(
                makeRun(31, 310, "Speedster", 200, 0, 26_000L, 7, 0, 0, true, okGate),
                makeRun(32, 320, "SlowRunner", 200, 0, 52_000L, 7, 0, 0, true, okGate)),
            nowMs);
    check(sprintRes.rankings().get(0).finalScore() == 300 && sprintRes.rankings().get(0).perfectFinish()
        && sprintRes.rankings().get(0).easterEggChests().size() == 1,
        "Time-attack sprint applies 1.5x multiplier and unlocks sprint easter-egg chest");
    check(sprintRes.rankings().get(1).finalScore() == 200
        && !sprintRes.rankings().get(1).perfectFinish()
        && sprintRes.rankings().get(1).easterEggChests().isEmpty(),
        "Time-attack over target finish time does not unlock easter-egg chest");
  }

  private static void testAntiFarmGateBlocksGoldAndChests() {
    long nowMs = shanghaiMillis(2026, 6, 15, 15, 0, 0);
    ModeConfig obstacle = L007MiniGameModeCatalog.resolveByKind(ModeKind.OBSTACLE_RACE);

    AntiFarmContext shortDur = new AntiFarmContext(9_999L, 0L, 0, nowMs, false);
    AntiFarmContext cooldown = new AntiFarmContext(20_000L, nowMs - 30_000L, 1, nowMs, false);
    AntiFarmContext dailyCap = new AntiFarmContext(20_000L, nowMs - 120_000L, 10, nowMs, false);
    AntiFarmContext sameAcc = new AntiFarmContext(20_000L, 0L, 0, nowMs, true);

    MatchSettlement gated =
        L007MiniGameEasterEggSettler.settle(
            obstacle,
            List.of(
                makeRun(41, 410, "Short", 300, 0, 25_000L, 7, 0, 0, true, shortDur),
                makeRun(42, 420, "Cool", 290, 0, 26_000L, 7, 0, 0, true, cooldown),
                makeRun(43, 430, "Cap", 280, 0, 27_000L, 7, 0, 0, true, dailyCap),
                makeRun(44, 440, "Alt", 270, 0, 28_000L, 7, 0, 0, true, sameAcc)),
            nowMs);
    for (PlayerSettlement row : gated.rankings()) {
      check(row.rewardGated() && row.rewardGold() == 0L && row.activityPoints() == 0
          && row.easterEggChests().isEmpty(),
          "Anti-farm gate blocks all gold, activity points, and chests for " + row.playerName());
    }
  }

  private static void testProtocolSnapshotRoundTrips() {
    long nowMs = shanghaiMillis(2026, 6, 15, 16, 0, 0);
    ModeConfig obstacle = L007MiniGameModeCatalog.resolveByKind(ModeKind.OBSTACLE_RACE);
    ModeConfig coop = L007MiniGameModeCatalog.resolveByKind(ModeKind.TEAM_COOP);
    ModeConfig sprint = L007MiniGameModeCatalog.resolveByKind(ModeKind.TIME_ATTACK_SPRINT);

    // 1) PartyMiniGameCountInfoList wire round-trip
    Map<Integer, Integer> counts = new LinkedHashMap<>();
    counts.put(obstacle.modeHash(), 3);
    counts.put(coop.modeHash(), 2);
    counts.put(sprint.modeHash(), 1);
    byte[] encodedCounts = L007MiniGameProtocolSnapshot.encodePartyMiniGameCountInfoList(counts);
    Map<Integer, Integer> decodedCounts =
        L007MiniGameProtocolSnapshot.decodePartyMiniGameCountInfoList(encodedCounts);
    check(counts.equals(decodedCounts), "PartyMiniGameCountInfoList wire round-trip preserves exact map");
    check(L007MiniGameProtocolSnapshot.toDynamicSnapshotEntries(counts).size() == 3,
        "Dynamic snapshot entries contain all 3 played mode hashes");

    // 2) 0x52B8 End packet defaults to native-safe empty array matching PartyMiniGameBroadcaster
    AntiFarmContext okGate = validGate(nowMs);
    MatchSettlement settlement =
        L007MiniGameEasterEggSettler.settle(
            obstacle,
            List.of(
                makeRun(101, 1001, "Alice", 350, 0, 38_000L, 8, 0, 0, true, okGate),
                makeRun(102, 1002, "Bob", 240, 0, 50_000L, 9, 0, 1, true, okGate)),
            nowMs);
    Packet defaultEndPacket =
        L007MiniGameProtocolSnapshot.encodeEndPacket(
            PartyMiniGameBroadcaster.END_TYPE_NORMAL, settlement);
    Packet stockEndPacket =
        PartyMiniGameBroadcaster.encodeEnd(PartyMiniGameBroadcaster.END_TYPE_NORMAL);
    check(defaultEndPacket.opcode() == 0x52B8, "Default End packet opcode is 0x52B8");
    check(
        Arrays.equals(stockEndPacket.body(), defaultEndPacket.body()),
        "Default encodeEndPacket matches PartyMiniGameBroadcaster.encodeEnd byte-for-byte");
    DecodedEndPayload decodedDefaultEnd =
        L007MiniGameProtocolSnapshot.decodeEndPacket(defaultEndPacket);
    check(
        decodedDefaultEnd.endType() == PartyMiniGameBroadcaster.END_TYPE_NORMAL
            && decodedDefaultEnd.rewards().isEmpty(),
        "Default 0x52B8 End packet emits native-safe count=0 empty PlayerEndRewardInfoList");

    // 2b) Explicit experimental flag still preserves 9-field PlayerEndRewardInfoList round-trip
    Packet expEndPacket =
        L007MiniGameProtocolSnapshot.encodeEndPacket(
            PartyMiniGameBroadcaster.END_TYPE_NORMAL, settlement, true);
    DecodedEndPayload decodedEnd = L007MiniGameProtocolSnapshot.decodeEndPacket(expEndPacket);
    check(decodedEnd.endType() == PartyMiniGameBroadcaster.END_TYPE_NORMAL, "EndType round-trips");
    check(decodedEnd.rewards().size() == 2, "Experimental PlayerEndRewardInfoList has 2 entries");

    PlayerEndRewardEntry first = decodedEnd.rewards().get(0);
    PlayerEndRewardEntry second = decodedEnd.rewards().get(1);
    check(first.rank() == 1 && first.actorSerial() == 1001 && "Alice".equals(first.playerName())
        && first.perfectFinish()
        && L007TileRewardEscrow.ENHANCE_STONE_ITEM_ID.equals(first.easterEggChestItemId())
        && first.easterEggChestCount() == obstacle.easterEggChestCount() && first.rewardGold() > 0L,
        "Experimental 0x52B8 first reward entry preserves verified item and gold");
    check(second.rank() == 2 && second.actorSerial() == 1002 && "Bob".equals(second.playerName())
        && !second.perfectFinish() && "".equals(second.easterEggChestItemId())
        && second.easterEggChestCount() == 0,
        "Experimental 0x52B8 second reward entry preserves non-perfect empty item");

    // 3) 0xE230 Reset packet round-trip via NativeStructuredCodec
    List<Integer> allHashes = L007MiniGameModeCatalog.allModeHashes();
    Packet resetPacket = L007MiniGameProtocolSnapshot.encodeResetPacket(allHashes);
    check(resetPacket.opcode() == 0xE230, "Reset packet opcode is 0xE230");
    List<Integer> decodedHashes = L007MiniGameProtocolSnapshot.decodeResetPacket(resetPacket);
    check(allHashes.equals(decodedHashes), "0xE230 Reset MiniGameHashes round-trip matches native_structured_schema.xml");
  }

  private static void testUtc0000BoundaryAndNoShanghai0600Drift() {
    DailyCountLedger ledger = new DailyCountLedger();
    int obstacleHash = L007MiniGameModeCatalog.resolveByKind(ModeKind.OBSTACLE_RACE).modeHash();
    int coopHash = L007MiniGameModeCatalog.resolveByKind(ModeKind.TEAM_COOP).modeHash();

    long utc235959 = Instant.parse("2026-06-14T23:59:59Z").toEpochMilli();
    long utc000001 = Instant.parse("2026-06-15T00:00:01Z").toEpochMilli();
    long utc023000 = Instant.parse("2026-06-15T02:30:00Z").toEpochMilli();
    long shanghai055959 = shanghaiMillis(2026, 6, 15, 5, 59, 59); // 2026-06-14T21:59:59Z
    long shanghai060001 = shanghaiMillis(2026, 6, 15, 6, 0, 1); // 2026-06-14T22:00:01Z

    long expectedDayStart = utc023000 - Math.floorMod(utc023000, 86_400_000L);
    check(
        L007MiniGameProtocolSnapshot.dayStartMillis(utc023000) == expectedDayStart,
        "dayStartMillis matches PartyMiniGameService UTC 00:00 formula");
    check(
        L007MiniGameProtocolSnapshot.businessDayOf(utc235959).equals(LocalDate.of(2026, 6, 14)),
        "UTC 23:59:59 belongs to 2026-06-14");
    check(
        L007MiniGameProtocolSnapshot.businessDayOf(utc000001).equals(LocalDate.of(2026, 6, 15)),
        "UTC 00:00:01 switches to 2026-06-15");
    check(
        "2026-06-15".equals(L007EscapePenaltyLedger.businessDayKey(utc000001))
            && "2026-06-14".equals(L007EscapePenaltyLedger.businessDayKey(shanghai060001)),
        "L007EscapePenaltyLedger aligns with UTC 00:00 without Asia/Shanghai 06:00 drift");

    ledger.recordPlay(5001, obstacleHash, utc235959);
    check(ledger.queryTotalPlays(5001, utc235959) == 1, "Count visible before UTC 00:00");

    Optional<Packet> resetAtUtc0000 = ledger.pollCrossDayReset(utc235959, utc000001);
    check(
        resetAtUtc0000.isPresent() && resetAtUtc0000.get().opcode() == 0xE230,
        "Crossing UTC 23:59:59 -> 00:00:01 emits 0xE230 Reset packet");
    check(
        L007MiniGameProtocolSnapshot.decodeResetPacket(resetAtUtc0000.get())
            .equals(L007MiniGameModeCatalog.allModeHashes()),
        "UTC 00:00 Reset packet includes all mode hashes");
    check(ledger.queryCounts(5001, utc000001).isEmpty(), "Counts reset at UTC 00:00:01");

    // Asia/Shanghai 05:59:59 -> 06:00:01 (UTC 21:59:59 -> 22:00:01) must NOT trigger a reset
    ledger.recordPlay(5001, coopHash, shanghai055959);
    check(
        !L007MiniGameProtocolSnapshot.crossedBusinessDay(shanghai055959, shanghai060001),
        "Asia/Shanghai 05:59:59 -> 06:00:01 stays on same UTC day");
    check(
        ledger.pollCrossDayReset(shanghai055959, shanghai060001).isEmpty(),
        "No false 0xE230 Reset emitted at Asia/Shanghai 06:00:01");
    check(
        ledger.queryCounts(5001, shanghai060001).getOrDefault(coopHash, 0) == 1,
        "Daily count persists across Asia/Shanghai 06:00:01");
  }

  private static void testSqliteDailyCountsPureStoneAndRestartPersistence() throws Exception {
    Path tempDir = Files.createTempDirectory("l007-snapshot-db-");
    Path dbPath = tempDir.resolve("l007_snapshot.db");
    int obstacleHash = L007MiniGameModeCatalog.resolveByKind(ModeKind.OBSTACLE_RACE).modeHash();
    int coopHash = L007MiniGameModeCatalog.resolveByKind(ModeKind.TEAM_COOP).modeHash();
    int sprintHash = L007MiniGameModeCatalog.resolveByKind(ModeKind.TIME_ATTACK_SPRINT).modeHash();

    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      initMiniGameTestDb(dao);

      long utcDayStart = Instant.parse("2026-06-15T00:00:00Z").toEpochMilli();
      long queryNow = Instant.parse("2026-06-15T03:00:00Z").toEpochMilli(); // inside 00:00~06:00
      long yesterdayEnd = utcDayStart - 1_000L;

      // Seed: 1 yesterday match (excluded), 1 gold match (mode 1), 1 pure stone match (mode 2),
      // 1 zero-reward match (mode 3, excluded)
      seedEndedMatch(dao, 9001L, 1, 701, 500L, 0, yesterdayEnd);
      seedEndedMatch(dao, 9002L, 1, 701, 400L, 0, utcDayStart + 10_000L);
      seedEndedMatch(dao, 9003L, 2, 701, 0L, 2, utcDayStart + 120_000L);
      seedEndedMatch(dao, 9004L, 3, 701, 0L, 0, utcDayStart + 240_000L);

      DailyCountLedger beforeRestart = new DailyCountLedger(dao);
      Map<Integer, Integer> countsBefore = beforeRestart.queryCounts(701, queryNow);
      check(countsBefore.getOrDefault(obstacleHash, 0) == 1, "DB counts gold match in mode 1");
      check(
          countsBefore.getOrDefault(coopHash, 0) == 1,
          "DB counts pure enhance-stone match (reward_gold=0, granted_tile_stones>0) in mode 2");
      check(!countsBefore.containsKey(sprintHash), "Zero-reward match is not counted");
      check(beforeRestart.queryTotalPlays(701, queryNow) == 2, "Total DB plays equals 2");

      // Simulate server restart by constructing a brand-new DailyCountLedger instance
      DailyCountLedger afterRestart = new DailyCountLedger(dao);
      check(
          afterRestart.queryCounts(701, queryNow).equals(countsBefore)
              && afterRestart.queryTotalPlays(701, queryNow) == 2,
          "Fresh DailyCountLedger instance after restart preserves SQLite daily counts");

      // L007EscapePenaltyLedger also counts both gold and pure enhance-stone matches on UTC day
      check(
          L007EscapePenaltyLedger.countDailyConsumedMatches(dao, 701, queryNow) == 2,
          "L007EscapePenaltyLedger counts pure enhance-stone match on UTC 00:00 day");

      // L007EscrowGateQueries counts pure enhance-stone matches toward the 10-match daily cap
      for (int i = 0; i < 8; i++) {
        seedEndedMatch(dao, 9100L + i, 2, 701, 0L, 1, utcDayStart + 300_000L + i * 120_000L);
      }
      boolean eligibleAtCap =
          dao.runRead(
              conn -> L007EscrowGateQueries.isPlayerGateEligible(
                  conn, 701, 9999L, utcDayStart + 2_000_000L));
      check(
          !eligibleAtCap,
          "L007EscrowGateQueries blocks 11th match when pure enhance-stone matches reach daily cap");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void initMiniGameTestDb(P12WaveStateDao dao) {
    dao.runAtomic(
        true,
        conn -> {
          PartyMiniGameService.ensureSchema(conn);
          L007TileRewardEscrow.ensureSchema(conn);
          try (Statement st = conn.createStatement()) {
            st.execute(
                "CREATE TABLE IF NOT EXISTS game_character ("
                    + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, "
                    + "gold INTEGER NOT NULL DEFAULT 0)");
            st.execute("INSERT OR IGNORE INTO game_character(id, account_id, gold) VALUES (701, 7001, 0)");
          }
          return null;
        });
    L007EscapePenaltyLedger.ensureSchema(dao);
  }

  private static void seedEndedMatch(
      P12WaveStateDao dao,
      long matchId,
      int modeType,
      int charId,
      long rewardGold,
      int grantedTileStones,
      long endedAt) {
    dao.runAtomic(
        true,
        conn -> {
          try (PreparedStatement pm =
              conn.prepareStatement(
                  "INSERT INTO minigame_match("
                      + "match_id, party_id, mode_type, board_index, state, started_at, ended_at, reward_granted) "
                      + "VALUES(?,?,?,?, 'ENDED', ?, ?, 1)")) {
            pm.setLong(1, matchId);
            pm.setString(2, "party-" + matchId);
            pm.setInt(3, modeType);
            pm.setInt(4, modeType);
            pm.setLong(5, endedAt - 20_000L);
            pm.setLong(6, endedAt);
            pm.executeUpdate();
          }
          try (PreparedStatement pp =
              conn.prepareStatement(
                  "INSERT INTO minigame_player("
                      + "match_id, character_id, player_name, reward_gold, granted_tile_stones, updated_at) "
                      + "VALUES(?,?,?, ?, ?, ?)")) {
            pp.setLong(1, matchId);
            pp.setInt(2, charId);
            pp.setString(3, "Char" + charId);
            pp.setLong(4, rewardGold);
            pp.setInt(5, grantedTileStones);
            pp.setLong(6, endedAt);
            pp.executeUpdate();
          }
          return null;
        });
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // Best-effort temp cleanup
                }
              });
    } catch (Exception ignored) {
      // Best-effort temp cleanup
    }
  }

  private static AntiFarmContext validGate(long nowMs) {
    return new AntiFarmContext(25_000L, nowMs - 120_000L, 1, nowMs, false);
  }

  private static PlayerRunRecord makeRun(
      int charId,
      int serial,
      String name,
      int rawScore,
      int teamBonus,
      long finishMs,
      int steps,
      int timeouts,
      int obstacleHits,
      boolean reachedGoal,
      AntiFarmContext gate) {
    return new PlayerRunRecord(
        charId,
        serial,
        name,
        rawScore,
        teamBonus,
        finishMs,
        steps,
        timeouts,
        obstacleHits,
        reachedGoal,
        gate);
  }

  private static long shanghaiMillis(int year, int month, int day, int hour, int min, int sec) {
    return ZonedDateTime.of(year, month, day, hour, min, sec, 0, SHANGHAI)
        .toInstant()
        .toEpochMilli();
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }
}
