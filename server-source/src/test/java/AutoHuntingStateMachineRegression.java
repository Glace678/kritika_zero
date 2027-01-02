/* 【模块职责】验证自动挂机狩猎（0xDA0D/0x7AF6/0xEDBA）的状态机流转、封顶发奖、经验升级、幂等防重领、回滚原子性与动态投影。
 * 【上游入口与下游输出】创建隔离 SQLite 库并通过 P12WaveRouter.dispatch 端到端测试，输出 JSON 断言汇总。
 * 【线程模型与不变量】所有测试使用临时目录隔离库，绝不触碰生产存档；每条协议回包均验证 0 字节未读。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 AutoHuntingService 后独立运行本回归及 P12AllWavesRegression。
 */

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.ZonedDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.AutoHuntingService;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.session.Session;

public final class AutoHuntingStateMachineRegression {
  private static final int OP_ENTER = P12ProgressionMiscService.OP_ENTER_AUTO_HUNTING;
  private static final int OP_REWARD = P12ProgressionMiscService.OP_REWARD_AUTO_HUNTING;
  private static final int OP_CANCEL = P12ProgressionMiscService.OP_CANCEL_AUTO_HUNTING;
  private static final int S2C_ENTER = 0xA55D;
  private static final int S2C_REWARD = 0xA3BE;
  private static final int S2C_CANCEL = 0x07A4;
  private static final int TAG_OID_PLAYERS = 38440;
  private static final byte[] EMPTY = new byte[0];

  private final AtomicInteger assertions = new AtomicInteger();

  public static void main(String[] args) throws Exception {
    AutoHuntingStateMachineRegression runner = new AutoHuntingStateMachineRegression();
    runner.runAll();
    System.out.println(
        "{\"autoHuntingAssertions\":" + runner.assertions.get() + ",\"status\":\"PASS\"}");
  }

  private void runAll() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-auto-hunting-reg-");
    Database db = new Database(tempDir.resolve("hunting.db").toString());
    db.applySchema();
    seedCharacters(db);

    verifyNormalLifecycle(db);
    verifyUnenteredAndDuplicateReward(db);
    verifyAdmissionAndCancelFlow(db);
    verifyDurationCapAndClockRollback(db);
    verifyDdlPrecommitSurvivesRollback(tempDir);
    verifySceneAndRegionWhitelist(db);
    verifyStoneThresholdAndRewardCooldown(db);
    verifyDailyQuotaAndBusinessDayReset(db);
    verifyLegacyTableMigration(tempDir);
    verifyStageWhitelistAndItemSyncAndProjection(tempDir);
    verifyLevelUpAndRollbackAtomicity(tempDir);
  }

  private void seedCharacters(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO account(id, login) VALUES "
              + "(1, 'HunterA'), (2, 'HunterB'), (3, 'HunterC'), "
              + "(4, 'HunterD'), (5, 'HunterE'), (6, 'HunterF')");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, level, gold) VALUES "
              + "(101, 1, 0, 'BladeOne', 50, 1000),"
              + "(102, 2, 0, 'BladeTwo', 3, 2000),"
              + "(103, 3, 0, 'BladeThree', 60, 500),"
              + "(104, 4, 0, 'BladeFour', 50, 1000),"
              + "(105, 5, 0, 'BladeFive', 50, 1000),"
              + "(106, 6, 0, 'BladeSix', 50, 1000)");
    }
  }

  private void verifyNormalLifecycle(Database db) throws Exception {
    Session hunter = offlineSession(101, 1L, "HunterA");
    byte[] enterBody = encodeEnter("Region_Forest", 5);
    List<Packet> enterFrames = dispatch(db, hunter, OP_ENTER, enterBody);
    check(enterFrames.size() == 1, "enter emits single S2C frame");
    Packet enterReply = enterFrames.get(0);
    check(enterReply.opcode() == S2C_ENTER, "enter S2C opcode is 0xA55D");
    decodeEnterSuccess(enterReply.body(), 101L);

    try (Connection conn = db.open()) {
      AutoHuntingService.AutoHuntingSnapshot snap = AutoHuntingService.loadSnapshot(conn, 101);
      check(AutoHuntingService.STATUS_ACTIVE.equals(snap.status()), "snapshot status ACTIVE");
      check("Region_Forest".equals(snap.regionId()), "snapshot regionId matches");
      check(snap.stepLevel() == 5, "snapshot stepLevel matches");
      check(snap.startedAt() > 0L, "snapshot startedAt set");
      check(snap.isTodayAutoHunting(), "snapshot isTodayAutoHunting true");
    }
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    check("ACTIVE".equals(dao.loadProgressionValue(101, "auto_hunting", "")), "progression ACTIVE");

    shiftStartedAt(db, 101, -30L * 60L);
    List<Packet> rewardFrames = dispatch(db, hunter, OP_REWARD, EMPTY);
    check(rewardFrames.size() == 1, "reward emits single S2C frame");
    Packet rewardReply = rewardFrames.get(0);
    check(rewardReply.opcode() == S2C_REWARD, "reward S2C opcode is 0xA3BE");
    List<byte[]> items =
        P12BinaryWireCodec.decodeFixedArrayS2c(S2C_REWARD, rewardReply.body(), 4, false);
    check(items.size() == 1, "Results array has 1 element");
    check(new PacketReader(items.get(0)).u32() == 0L, "Results[0] == 0");

    long expectedGold = 1000L + 30L * (AutoHuntingService.GOLD_PER_MINUTE_BASE
        + 5L * AutoHuntingService.GOLD_PER_MINUTE_STEP);
    long expectedExp = AutoHuntingService.computeExpReward(30, 5);
    check(readGold(db, 101) == expectedGold, "gold credited accurately for 30 min");
    check(readExp(db, 101) == expectedExp, "exp credited accurately for 30 min");
    check("REWARDED".equals(dao.loadProgressionValue(101, "auto_hunting", "")), "progression REWARDED");
    try (Connection conn = db.open()) {
      AutoHuntingService.AutoHuntingSnapshot snap = AutoHuntingService.loadSnapshot(conn, 101);
      check(AutoHuntingService.STATUS_REWARDED.equals(snap.status()), "snapshot status REWARDED");
      check(snap.huntingTimeMin() == 30, "hunting_time_min recorded as 30");
      check(snap.settledAt() > 0L, "settled_at recorded");
    }
  }

  private void verifyUnenteredAndDuplicateReward(Database db) throws Exception {
    Session fresh = offlineSession(102, 2L, "HunterB");
    long goldBefore = readGold(db, 102);
    List<Packet> offlineReject = dispatch(db, fresh, OP_REWARD, EMPTY);
    check(offlineReject.size() == 1, "offline probe emits empty Results frame");
    Map<String, Object> decodedEmpty =
        P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(OP_REWARD), offlineReject.get(0).body());
    check(((Number) decodedEmpty.get("Results")).longValue() == 0L, "unentered reward Results count=0");
    check(readGold(db, 102) == goldBefore, "unentered reward does not change gold");

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session online = new Session("live-102", channel, null);
      online.characterId(102);
      online.accountId(2L);
      online.account("HunterB");
      byte[] wrapped = wrapNativeEnvelope(OP_REWARD, EMPTY);
      List<Packet> onlineReject = new ArrayList<>();
      boolean onlineHandled =
          P12WaveRouter.dispatch(
              db,
              P12WaveRouter.batchEngineFor(db),
              online,
              new Packet(OP_REWARD, wrapped),
              onlineReject::add);
      check(onlineHandled, "online unentered reward route handled");
      check(onlineReject.isEmpty(), "online unentered reward suppressed by zenith.suppressUnresolvedReply");
      check(readGold(db, 102) == goldBefore, "online unentered reward does not change gold");
    } finally {
      channel.finishAndReleaseAll();
    }

    Session rewarded = offlineSession(101, 1L, "HunterA");
    long goldAfterFirst = readGold(db, 101);
    List<Packet> dupFrames = dispatch(db, rewarded, OP_REWARD, EMPTY);
    check(dupFrames.size() == 1, "duplicate reward offline returns empty Results");
    Map<String, Object> dupDecoded =
        P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(OP_REWARD), dupFrames.get(0).body());
    check(((Number) dupDecoded.get("Results")).longValue() == 0L, "duplicate reward Results count=0");
    check(readGold(db, 101) == goldAfterFirst, "duplicate reward must not re-grant gold");
  }

  private void verifyAdmissionAndCancelFlow(Database db) throws Exception {
    Session lowLevel = offlineSession(102, 2L, "HunterB");
    Map<String, Object> emptyEnter = decodeReply(db, lowLevel, OP_ENTER, EMPTY);
    check(((Number) emptyEnter.get("Result")).intValue() == 1, "empty enter rejected");
    check(((Number) emptyEnter.get("OidPlayers")).longValue() == 0L, "rejected enter OidPlayers empty");

    Map<String, Object> tooHighStep = decodeReply(db, lowLevel, OP_ENTER, encodeEnter("Region_High", 10));
    check(((Number) tooHighStep.get("Result")).intValue() == 1, "step > character level rejected");

    Map<String, Object> cancelIdle = decodeReply(db, lowLevel, OP_CANCEL, EMPTY);
    check(((Number) cancelIdle.get("Result")).intValue() == 1, "cancel without active session returns Result=1");

    List<Packet> enterOk = dispatch(db, lowLevel, OP_ENTER, encodeEnter("Region_Low", 2));
    check(enterOk.size() == 1, "valid enter succeeds");
    decodeEnterSuccess(enterOk.get(0).body(), 102L);

    Map<String, Object> dupEnter = decodeReply(db, lowLevel, OP_ENTER, encodeEnter("Region_Other", 2));
    check(((Number) dupEnter.get("Result")).intValue() == 1, "duplicate enter while ACTIVE rejected");

    Map<String, Object> cancelOk = decodeReply(db, lowLevel, OP_CANCEL, EMPTY);
    check(((Number) cancelOk.get("Result")).intValue() == 0, "cancel ACTIVE returns Result=0");
    check(((Number) cancelOk.get("OidPlayer")).longValue() == 102L, "cancel returns OidPlayer=102");

    long goldAfterCancel = readGold(db, 102);
    List<Packet> rewardAfterCancel = dispatch(db, lowLevel, OP_REWARD, EMPTY);
    Map<String, Object> decAfterCancel =
        P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(OP_REWARD), rewardAfterCancel.get(0).body());
    check(((Number) decAfterCancel.get("Results")).longValue() == 0L, "reward after CANCELLED rejected");
    check(readGold(db, 102) == goldAfterCancel, "reward after CANCELLED grants 0 gold");

    Map<String, Object> blockedCooldown = decodeReply(db, lowLevel, OP_ENTER, encodeEnter("Region_Low", 1));
    check(((Number) blockedCooldown.get("Result")).intValue() == 1, "re-enter during cancel cooldown rejected");
    expireCooldown(db, 102);

    List<Packet> reEnter = dispatch(db, lowLevel, OP_ENTER, encodeEnter("Region_Low", 1));
    decodeEnterSuccess(reEnter.get(0).body(), 102L);
  }

  private void verifyDurationCapAndClockRollback(Database db) throws Exception {
    Session hunter = offlineSession(103, 3L, "HunterC");
    List<Packet> enterFrames = dispatch(db, hunter, OP_ENTER, encodeEnter("Region_Cap", 4));
    decodeEnterSuccess(enterFrames.get(0).body(), 103L);

    long goldBefore = readGold(db, 103);
    shiftStartedAt(db, 103, 600L);
    List<Packet> rollbackFrames = dispatch(db, hunter, OP_REWARD, EMPTY);
    Map<String, Object> rollbackDec =
        P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(OP_REWARD), rollbackFrames.get(0).body());
    check(((Number) rollbackDec.get("Results")).longValue() == 0L, "clock rollback rejected");
    check(readGold(db, 103) == goldBefore, "clock rollback produces no gold change");

    shiftStartedAt(db, 103, -610L);
    List<Packet> zeroMinFrames = dispatch(db, hunter, OP_REWARD, EMPTY);
    Map<String, Object> zeroMinDec =
        P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(OP_REWARD), zeroMinFrames.get(0).body());
    check(((Number) zeroMinDec.get("Results")).longValue() == 0L, "sub-minute duration rejected");
    check(readGold(db, 103) == goldBefore, "sub-minute duration produces no gold change");

    shiftStartedAt(db, 103, -1440L * 60L);
    List<Packet> capFrames = dispatch(db, hunter, OP_REWARD, EMPTY);
    List<byte[]> capItems =
        P12BinaryWireCodec.decodeFixedArrayS2c(S2C_REWARD, capFrames.get(0).body(), 4, false);
    check(capItems.size() == 1 && new PacketReader(capItems.get(0)).u32() == 0L, "capped reward succeeds");

    long expectedCappedGold =
        goldBefore
            + (long) AutoHuntingService.MAX_SESSION_MINUTES
                * (AutoHuntingService.GOLD_PER_MINUTE_BASE
                    + 4L * AutoHuntingService.GOLD_PER_MINUTE_STEP);
    long expectedCappedExp =
        AutoHuntingService.computeExpReward(AutoHuntingService.MAX_SESSION_MINUTES, 4);
    check(readGold(db, 103) == expectedCappedGold, "reward gold strictly capped at MAX_SESSION_MINUTES");
    check(readExp(db, 103) == expectedCappedExp, "reward exp strictly capped at MAX_SESSION_MINUTES");
    try (Connection conn = db.open()) {
      AutoHuntingService.AutoHuntingSnapshot snap = AutoHuntingService.loadSnapshot(conn, 103);
      check(snap.huntingTimeMin() == AutoHuntingService.MAX_SESSION_MINUTES, "recorded minutes capped");
    }
  }

  private void verifyDdlPrecommitSurvivesRollback(Path tempDir) throws Exception {
    Database bareDb = new Database(tempDir.resolve("bare-ddl.db").toString());
    Session actor = offlineSession(201, 20L, "NoTableUser");
    Map<String, Object> rejected = decodeReply(bareDb, actor, OP_ENTER, encodeEnter("Region_X", 1));
    check(((Number) rejected.get("Result")).intValue() == 1, "missing game_character safely rejected");
    try (Connection conn = bareDb.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='p12_auto_hunting_session'");
        ResultSet rs = ps.executeQuery()) {
      check(rs.next(), "p12_auto_hunting_session DDL survived business rollback");
    }
  }

  private void verifySceneAndRegionWhitelist(Database db) throws Exception {
    Session hunter = offlineSession(104, 4L, "HunterD");

    // Empty/null stage rejected on enter
    hunter.currentStage(null);
    check(((Number) decodeReply(db, hunter, OP_ENTER, encodeEnter("Region_Forest", 1)).get("Result")).intValue() == 1,
        "null stage enter rejected");
    hunter.currentStage("   ");
    check(((Number) decodeReply(db, hunter, OP_ENTER, encodeEnter("Region_Forest", 1)).get("Result")).intValue() == 1,
        "blank stage enter rejected");

    // Town / village / lobby / villageEntry rejected on enter
    for (String townStage : List.of("Ep01Village01", "Town_Main", "Lobby_01")) {
      hunter.currentStage(townStage);
      check(((Number) decodeReply(db, hunter, OP_ENTER, encodeEnter("Region_Forest", 1)).get("Result")).intValue() == 1,
          "town stage enter rejected: " + townStage);
    }
    hunter.currentStage("Stage_Hunting_Field");
    hunter.villageEntry(true);
    check(((Number) decodeReply(db, hunter, OP_ENTER, encodeEnter("Region_Forest", 1)).get("Result")).intValue() == 1,
        "villageEntry=true enter rejected");
    hunter.villageEntry(false);

    // Illegal dungeon scenes rejected on enter
    for (String illegalStage : List.of("PvP_Arena_01", "Tutorial_01", "Raid_Boss_01", "RandomZone")) {
      hunter.currentStage(illegalStage);
      check(((Number) decodeReply(db, hunter, OP_ENTER, encodeEnter("Region_Forest", 1)).get("Result")).intValue() == 1,
          "illegal dungeon enter rejected: " + illegalStage);
    }

    // Unbound playerSerial rejected on enter
    hunter.currentStage("Stage_Hunting_Field");
    hunter.playerSerial(0);
    check(((Number) decodeReply(db, hunter, OP_ENTER, encodeEnter("Region_Forest", 1)).get("Result")).intValue() == 1,
        "unbound playerSerial enter rejected");
    hunter.playerSerial(604);

    // Forged / unregistered regionId rejected on enter
    for (String forgedRegion : List.of("Region_Fake_Hack", "Town_01", "../etc/passwd", "Region Forest")) {
      check(((Number) decodeReply(db, hunter, OP_ENTER, encodeEnter(forgedRegion, 1)).get("Result")).intValue() == 1,
          "forged regionId rejected: " + forgedRegion);
    }

    // Configurable whitelist works
    AutoHuntingService.configureAllowedRegions(Set.of("Region_Custom_Test"));
    try {
      check(((Number) decodeReply(db, hunter, OP_ENTER, encodeEnter("Region_Forest", 1)).get("Result")).intValue() == 1,
          "region outside custom whitelist rejected");
    } finally {
      AutoHuntingService.resetAllowedRegions();
    }

    // Enter legally, then verify reward & cancel reject town / empty stage / unbound serial
    List<Packet> okEnter = dispatch(db, hunter, OP_ENTER, encodeEnter("Region_Forest", 1));
    decodeEnterSuccess(okEnter.get(0).body(), 104L);
    shiftStartedAt(db, 104, -120L);

    hunter.currentStage("Ep01Village01");
    check(((Number) decodeReply(db, hunter, OP_REWARD, EMPTY).get("Results")).longValue() == 0L,
        "reward in town rejected");
    check(((Number) decodeReply(db, hunter, OP_CANCEL, EMPTY).get("Result")).intValue() == 1,
        "cancel in town rejected");

    hunter.currentStage(null);
    check(((Number) decodeReply(db, hunter, OP_REWARD, EMPTY).get("Results")).longValue() == 0L,
        "reward in null stage rejected");
    check(((Number) decodeReply(db, hunter, OP_CANCEL, EMPTY).get("Result")).intValue() == 1,
        "cancel in null stage rejected");

    hunter.currentStage("Stage_Hunting_Field");
    hunter.playerSerial(0);
    check(((Number) decodeReply(db, hunter, OP_REWARD, EMPTY).get("Results")).longValue() == 0L,
        "reward with unbound serial rejected");
    check(((Number) decodeReply(db, hunter, OP_CANCEL, EMPTY).get("Result")).intValue() == 1,
        "cancel with unbound serial rejected");

    hunter.playerSerial(604);
    check(((Number) decodeReply(db, hunter, OP_CANCEL, EMPTY).get("Result")).intValue() == 0,
        "cancel in valid stage succeeds");
    expireCooldown(db, 104);
  }

  private void verifyStoneThresholdAndRewardCooldown(Database db) throws Exception {
    seedEnhanceStoneCatalog(db);
    Session hunter = offlineSession(104, 4L, "HunterD");

    // 60 seconds (1 min) -> gold credited, 0 enhance stones
    long goldBefore = readGold(db, 104);
    decodeEnterSuccess(dispatch(db, hunter, OP_ENTER, encodeEnter("Region_Forest", 2)).get(0).body(), 104L);
    shiftStartedAt(db, 104, -60L);
    List<Packet> reward1m = dispatch(db, hunter, OP_REWARD, EMPTY);
    List<byte[]> items1m = P12BinaryWireCodec.decodeFixedArrayS2c(S2C_REWARD, reward1m.get(0).body(), 4, false);
    check(items1m.size() == 1 && new PacketReader(items1m.get(0)).u32() == 0L, "1m reward succeeds");
    long expected1mGold = goldBefore + (AutoHuntingService.GOLD_PER_MINUTE_BASE + 2L * AutoHuntingService.GOLD_PER_MINUTE_STEP);
    check(readGold(db, 104) == expected1mGold, "1m reward credits 1 min gold");
    check(countEnhanceStones(db, 104) == 0L, "60s settlement grants 0 enhance stones");

    // Immediate re-enter after reward rejected by cooldown
    check(((Number) decodeReply(db, hunter, OP_ENTER, encodeEnter("Region_Forest", 2)).get("Result")).intValue() == 1,
        "re-enter during reward cooldown rejected");

    // 29 minutes -> still 0 enhance stones
    expireCooldown(db, 104);
    decodeEnterSuccess(dispatch(db, hunter, OP_ENTER, encodeEnter("Region_Forest", 2)).get(0).body(), 104L);
    shiftStartedAt(db, 104, -29L * 60L);
    List<Packet> reward29m = dispatch(db, hunter, OP_REWARD, EMPTY);
    List<byte[]> items29m = P12BinaryWireCodec.decodeFixedArrayS2c(S2C_REWARD, reward29m.get(0).body(), 4, false);
    check(items29m.size() == 1 && new PacketReader(items29m.get(0)).u32() == 0L, "29m reward succeeds");
    check(countEnhanceStones(db, 104) == 0L, "29m settlement grants 0 enhance stones");

    // 30 minutes -> grants exactly 1 enhance stone
    expireCooldown(db, 104);
    decodeEnterSuccess(dispatch(db, hunter, OP_ENTER, encodeEnter("Region_Forest", 2)).get(0).body(), 104L);
    shiftStartedAt(db, 104, -30L * 60L);
    List<Packet> reward30m = dispatch(db, hunter, OP_REWARD, EMPTY);
    List<byte[]> items30m = P12BinaryWireCodec.decodeFixedArrayS2c(S2C_REWARD, reward30m.get(0).body(), 4, false);
    check(items30m.size() == 1 && new PacketReader(items30m.get(0)).u32() == 0L, "30m reward succeeds");
    check(countEnhanceStones(db, 104) == 1L, "30m settlement grants 1 enhance stone");

    // 360 minutes -> capped at 10 enhance stones (total 11)
    expireCooldown(db, 104);
    decodeEnterSuccess(dispatch(db, hunter, OP_ENTER, encodeEnter("Region_Forest", 2)).get(0).body(), 104L);
    shiftStartedAt(db, 104, -360L * 60L);
    List<Packet> reward360m = dispatch(db, hunter, OP_REWARD, EMPTY);
    List<byte[]> items360m = P12BinaryWireCodec.decodeFixedArrayS2c(S2C_REWARD, reward360m.get(0).body(), 4, false);
    check(items360m.size() == 1 && new PacketReader(items360m.get(0)).u32() == 0L, "360m reward succeeds");
    check(countEnhanceStones(db, 104) == 11L, "360m settlement capped at 10 stones (total 11)");
  }

  private void verifyDailyQuotaAndBusinessDayReset(Database db) throws Exception {
    // 1. Asia/Shanghai 06:00 business day cutoff verification
    ZoneId shanghai = ZoneId.of("Asia/Shanghai");
    long beforeCut = ZonedDateTime.of(2026, 5, 10, 5, 59, 59, 0, shanghai).toEpochSecond();
    long atCut = ZonedDateTime.of(2026, 5, 10, 6, 0, 0, 0, shanghai).toEpochSecond();
    check("2026-05-09".equals(AutoHuntingService.businessDayKey(beforeCut)), "05:59:59+08 belongs to previous business day");
    check("2026-05-10".equals(AutoHuntingService.businessDayKey(atCut)), "06:00:00+08 starts new business day");

    // 2. Daily cumulative minutes cap (480 min)
    Session hunterMin = offlineSession(105, 5L, "HunterE");
    long goldStart = readGold(db, 105);
    decodeEnterSuccess(dispatch(db, hunterMin, OP_ENTER, encodeEnter("Region_Forest", 1)).get(0).body(), 105L);
    shiftStartedAt(db, 105, -300L * 60L);
    List<Packet> r1 = dispatch(db, hunterMin, OP_REWARD, EMPTY);
    check(P12BinaryWireCodec.decodeFixedArrayS2c(S2C_REWARD, r1.get(0).body(), 4, false).size() == 1, "first 300m reward ok");

    expireCooldown(db, 105);
    decodeEnterSuccess(dispatch(db, hunterMin, OP_ENTER, encodeEnter("Region_Forest", 1)).get(0).body(), 105L);
    shiftStartedAt(db, 105, -200L * 60L);
    List<Packet> r2 = dispatch(db, hunterMin, OP_REWARD, EMPTY);
    check(P12BinaryWireCodec.decodeFixedArrayS2c(S2C_REWARD, r2.get(0).body(), 4, false).size() == 1, "second reward capped to remaining 180m");
    long expected480Gold = goldStart + 480L * (AutoHuntingService.GOLD_PER_MINUTE_BASE + AutoHuntingService.GOLD_PER_MINUTE_STEP);
    check(readGold(db, 105) == expected480Gold, "cumulative daily gold strictly capped at 480 minutes");

    expireCooldown(db, 105);
    check(((Number) decodeReply(db, hunterMin, OP_ENTER, encodeEnter("Region_Forest", 1)).get("Result")).intValue() == 1,
        "enter rejected when daily minutes exhausted");

    // Crossing 06:00 business day resets daily minutes quota
    setDailyDayKey(db, 105, "2020-01-01");
    decodeEnterSuccess(dispatch(db, hunterMin, OP_ENTER, encodeEnter("Region_Forest", 1)).get(0).body(), 105L);

    // 3. Daily reward count cap (MAX_DAILY_REWARDS)
    Session hunterCnt = offlineSession(106, 6L, "HunterF");
    for (int i = 0; i < AutoHuntingService.MAX_DAILY_REWARDS; i++) {
      decodeEnterSuccess(dispatch(db, hunterCnt, OP_ENTER, encodeEnter("Region_Forest", 1)).get(0).body(), 106L);
      shiftStartedAt(db, 106, -(60L + i * 5L));
      List<Packet> rr = dispatch(db, hunterCnt, OP_REWARD, EMPTY);
      check(P12BinaryWireCodec.decodeFixedArrayS2c(S2C_REWARD, rr.get(0).body(), 4, false).size() == 1,
          "daily reward #" + (i + 1) + " ok");
      expireCooldown(db, 106);
    }
    check(((Number) decodeReply(db, hunterCnt, OP_ENTER, encodeEnter("Region_Forest", 1)).get("Result")).intValue() == 1,
        "enter rejected when daily reward count limit reached");

    // Crossing 06:00 business day resets daily reward count quota
    setDailyDayKey(db, 106, "2020-01-01");
    decodeEnterSuccess(dispatch(db, hunterCnt, OP_ENTER, encodeEnter("Region_Forest", 1)).get(0).body(), 106L);
  }

  private void verifyLegacyTableMigration(Path tempDir) throws Exception {
    Database legacyDb = new Database(tempDir.resolve("legacy-migration.db").toString());
    legacyDb.applySchema();
    try (Connection conn = legacyDb.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id, login) VALUES (1, 'LegacyUser')");
      st.execute("INSERT INTO game_character(id, account_id, slot_index, name, level, gold) VALUES (301, 1, 0, 'OldHero', 50, 100)");
      st.execute(
          "CREATE TABLE p12_auto_hunting_session ("
              + "character_id INTEGER PRIMARY KEY, region_id TEXT NOT NULL DEFAULT '',"
              + "step_level INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL DEFAULT 'IDLE',"
              + "started_at INTEGER NOT NULL DEFAULT 0, settled_at INTEGER NOT NULL DEFAULT 0,"
              + "hunting_time_min INTEGER NOT NULL DEFAULT 0, last_claim_key TEXT NOT NULL DEFAULT '',"
              + "daily_day_key TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL DEFAULT 0)");
    }
    Session legacy = offlineSession(301, 1L, "LegacyUser");
    List<Packet> frames = dispatch(legacyDb, legacy, OP_ENTER, encodeEnter("Region_Forest", 1));
    decodeEnterSuccess(frames.get(0).body(), 301L);
  }

  private void verifyStageWhitelistAndItemSyncAndProjection(Path tempDir) throws Exception {
    Database wlDb = new Database(tempDir.resolve("whitelist-sync.db").toString());
    try {
      wlDb.applySchema();
      try (Connection conn = wlDb.open();
          Statement st = conn.createStatement()) {
        st.execute("INSERT INTO account(id, login) VALUES (10, 'SyncHunter')");
        st.execute(
            "INSERT INTO game_character(id, account_id, slot_index, name, level, gold) VALUES "
                + "(301, 10, 0, 'SyncBlade', 50, 1000)");
        st.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
        st.execute("INSERT INTO StageInfo(row_id, Id) VALUES (1, 'Ep01Stage01')");
        st.execute(
            "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, "
                + "InventoryTab TEXT, MaxStackCount INTEGER, MaxPossessionLimit INTEGER, "
                + "Grade TEXT, EquipInfo_MaxDurability REAL)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS inventory_tab_map("
                + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL, "
                + "name_cn TEXT NOT NULL, evidence TEXT)");
        st.execute(
            "INSERT OR REPLACE INTO inventory_tab_map(tab_value, scope, code, name_cn, evidence) "
                + "VALUES (2, 'BAG', 'CONSUME', '消耗', 'test')");
        st.execute(
            "CREATE TABLE IF NOT EXISTS character_inventory("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
                + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
                + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0,"
                + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
                + "grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100,"
                + "stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0,"
                + "enhance_level INTEGER NOT NULL DEFAULT 0,"
                + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,"
                + "option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
        st.execute(
            "INSERT OR REPLACE INTO ItemInfo VALUES "
                + "(5001, 'Event_Bind_EnhanceStone', 'CONSUME', 999, 9999, 'RARE', 0.0)");
      }

      Session hunter = offlineSession(301, 10L, "SyncHunter");
      Map<String, Object> forged = decodeReply(wlDb, hunter, OP_ENTER, encodeEnter("Forged_Region_999", 5));
      check(((Number) forged.get("Result")).intValue() == 1, "forged regionId rejected when StageInfo exists");
      try (Connection conn = wlDb.open();
          Statement st = conn.createStatement();
          ResultSet rs = st.executeQuery(
              "SELECT COUNT(*) FROM p12_auto_hunting_session WHERE character_id=301")) {
        check(rs.next() && rs.getInt(1) == 0, "forged regionId must not write session row");
      }

      Map<String, Object> badChars = decodeReply(wlDb, hunter, OP_ENTER, encodeEnter("Ep01 Stage!", 5));
      check(((Number) badChars.get("Result")).intValue() == 1, "invalid char regionId rejected");

      List<Packet> validEnter = dispatch(wlDb, hunter, OP_ENTER, encodeEnter("Ep01Stage01", 5));
      decodeEnterSuccess(validEnter.get(0).body(), 301L);

      try (Connection conn = wlDb.open()) {
        AutoHuntingService.AutoHuntingSnapshot activeSnap = AutoHuntingService.loadSnapshot(conn, 301);
        Map<String, Object> dyn = AutoHuntingService.toDynamicAutoHunting(activeSnap);
        check("Ep01Stage01".equals(dyn.get("RegionId")), "dynamic RegionId matches");
        check(Long.valueOf(5L).equals(dyn.get("StepLevel")), "dynamic StepLevel matches");
        check(((Number) dyn.get("StartTime")).longValue() > 0L, "dynamic StartTime > 0");
        check(AutoHuntingService.toIsTodayAutoHuntingFlag(activeSnap) == 1L, "isToday flag == 1");
        check(AutoHuntingService.toIsTodayAutoHuntingFlag(null) == 0L, "null snapshot isToday == 0");

        Map<String, Object> dynamicMap = RoleProtocolDefaults.dynamic();
        AutoHuntingService.applyDynamicProjection(conn, 301, dynamicMap);
        Object autoObj = dynamicMap.get("AutoHunting");
        check(autoObj instanceof Map<?, ?>, "applyDynamicProjection writes AutoHunting map");
        Map<?, ?> autoMap = (Map<?, ?>) autoObj;
        check("Ep01Stage01".equals(autoMap.get("RegionId")), "projected RegionId matches");
        check(Long.valueOf(5L).equals(autoMap.get("StepLevel")), "projected StepLevel matches");
        check(((Number) autoMap.get("StartTime")).longValue() > 0L, "projected StartTime > 0");
        Object prevObj = dynamicMap.get("CurrentPreventLeaving");
        check(prevObj instanceof Map<?, ?>, "CurrentPreventLeaving remains a map");
        check(
            Long.valueOf(1L).equals(((Map<?, ?>) prevObj).get("IsTodayAutoHunting")),
            "CurrentPreventLeaving.IsTodayAutoHunting == 1L");
        check(
            !dynamicMap.containsKey("IsTodayAutoHunting"),
            "IsTodayAutoHunting must not be written to top-level dynamic map");
      }

      shiftStartedAt(wlDb, 301, -90L * 60L);
      P12WaveStateDao dao = new P12WaveStateDao(wlDb, P12WaveRouter.batchEngineFor(wlDb));
      Map<String, Object> overrides = new LinkedHashMap<>();
      AutoHuntingService.reward(dao, 301, hunter, new Packet(OP_REWARD, EMPTY), overrides);
      check(Boolean.TRUE.equals(overrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
          "reward sets STOCK_GOLD_SYNC_KEY=true");
      Object rawItems = overrides.get(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY);
      check(rawItems instanceof List<?> list && !list.isEmpty(),
          "reward sets non-empty STOCK_ITEMS_SYNC_KEY");
      List<?> syncList = (List<?>) rawItems;
      check(syncList.get(0) instanceof FeatureDb.InventoryChange change
          && "Event_Bind_EnhanceStone".equals(change.item().itemId())
          && change.added() == 3,
          "STOCK_ITEMS_SYNC_KEY contains real Event_Bind_EnhanceStone InventoryChange");
      Object rawProg = overrides.get(P12StockSaveBridge.PROGRESSION_SYNC_KEY);
      long expectedSyncExp = AutoHuntingService.computeExpReward(90, 5);
      check(
          rawProg instanceof CharacterProgressionDao.Change prog
              && prog.applied()
              && prog.amount() == expectedSyncExp
              && prog.after().exp() == expectedSyncExp,
          "PROGRESSION_SYNC_KEY contains applied CharacterProgressionDao.Change");
      check(readExp(wlDb, 301) == expectedSyncExp, "game_character.exp matches 90 min reward");
    } finally {
      P12WaveRouter.shutdownBatchEngine(wlDb);
      wlDb.close();
    }
  }

  private void verifyLevelUpAndRollbackAtomicity(Path tempDir) throws Exception {
    Database expDb = new Database(tempDir.resolve("exp-levelup-rollback.db").toString());
    try {
      expDb.applySchema();
      try (Connection conn = expDb.open();
          Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE RegionInfo(Id TEXT PRIMARY KEY)");
        st.execute("INSERT INTO RegionInfo(Id) VALUES "
            + "('AutoHunting_Gold_01_60'),('AutoHunting_EnhanceStone_01_60')");
        st.execute("INSERT INTO account(id, login) VALUES (30, 'ExpHunter'), (31, 'RollbackHunter')");
        st.execute(
            "INSERT INTO game_character(id, account_id, slot_index, name, level, exp, gold) VALUES "
                + "(401, 30, 0, 'LevelBlade', 10, 900, 500),"
                + "(402, 31, 0, 'CapGoldBlade', 10, 900, " + (Integer.MAX_VALUE - 10L) + ")");
        st.execute(
            "CREATE TABLE IF NOT EXISTS character_exp_curve("
                + "level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)");
        st.execute(
            "INSERT INTO character_exp_curve(level, required_exp) VALUES "
                + "(10, 1000), (11, 2000), (12, 3000)");
      }

      // 临界经验跨级升级与重复领奖幂等校验
      Session levelHunter = offlineSession(401, 30L, "ExpHunter");
      decodeEnterSuccess(
          dispatch(expDb, levelHunter, OP_ENTER, encodeEnter("AutoHunting_Gold_01_60", 5)).get(0).body(),
          401L);
      shiftStartedAt(expDb, 401, -30L * 60L);
      P12WaveStateDao dao = new P12WaveStateDao(expDb, P12WaveRouter.batchEngineFor(expDb));
      Map<String, Object> overrides = new LinkedHashMap<>();
      AutoHuntingService.reward(dao, 401, levelHunter, new Packet(OP_REWARD, EMPTY), overrides);

      long expReward = AutoHuntingService.computeExpReward(30, 5);
      // 初始 10 级 900 经验 + 2100 = 3000 -> 升 11 级(耗 1000)剩 2000 -> 升 12 级(耗 2000)剩 0
      check(expReward == 2100L, "30 min step 5 expReward == 2100");
      check(readLevel(expDb, 401) == 12, "level advanced from 10 to 12");
      check(readExp(expDb, 401) == 0L, "remainder exp after multi-level up is 0");
      Object progObj = overrides.get(P12StockSaveBridge.PROGRESSION_SYNC_KEY);
      check(
          progObj instanceof CharacterProgressionDao.Change ch
              && ch.applied()
              && ch.before().level() == 10
              && ch.before().exp() == 900L
              && ch.after().level() == 12
              && ch.after().exp() == 0L
              && ch.amount() == expReward,
          "level-up PROGRESSION_SYNC_KEY Change accurately reflects before/after state");

      long goldAfterLevelUp = readGold(expDb, 401);
      List<Packet> dupFrames = dispatch(expDb, levelHunter, OP_REWARD, EMPTY);
      Map<String, Object> dupDec =
          P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(OP_REWARD), dupFrames.get(0).body());
      check(((Number) dupDec.get("Results")).longValue() == 0L, "duplicate reward after level-up rejected");
      check(readLevel(expDb, 401) == 12, "duplicate reward must not change level");
      check(readExp(expDb, 401) == 0L, "duplicate reward must not change exp");
      check(readGold(expDb, 401) == goldAfterLevelUp, "duplicate reward must not change gold");

      // 金币上限溢出触发整笔写事务回滚：exp、level、gold 与会话状态均无残留写入
      Session rbHunter = offlineSession(402, 31L, "RollbackHunter");
      decodeEnterSuccess(
          dispatch(expDb, rbHunter, OP_ENTER, encodeEnter("AutoHunting_EnhanceStone_01_60", 5)).get(0).body(),
          402L);
      shiftStartedAt(expDb, 402, -30L * 60L);
      long goldBeforeRb = readGold(expDb, 402);
      List<Packet> rbFrames = dispatch(expDb, rbHunter, OP_REWARD, EMPTY);
      Map<String, Object> rbDec =
          P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(OP_REWARD), rbFrames.get(0).body());
      check(((Number) rbDec.get("Results")).longValue() == 0L, "gold cap overflow rejects reward");
      check(readLevel(expDb, 402) == 10, "rollback restores game_character.level");
      check(readExp(expDb, 402) == 900L, "rollback restores game_character.exp");
      check(readGold(expDb, 402) == goldBeforeRb, "rollback restores game_character.gold");
      try (Connection conn = expDb.open()) {
        AutoHuntingService.AutoHuntingSnapshot snap = AutoHuntingService.loadSnapshot(conn, 402);
        check(AutoHuntingService.STATUS_ACTIVE.equals(snap.status()), "rollback keeps session ACTIVE");
      }
    } finally {
      P12WaveRouter.shutdownBatchEngine(expDb);
      expDb.close();
    }
  }

  private void decodeEnterSuccess(byte[] body, long expectedOid) {
    PacketReader reader = new PacketReader(body);
    check(reader.u16() == TAG_OID_PLAYERS, "OidPlayers tag16 == 38440");
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "OidPlayers array type16 == 14652");
    check(reader.u32() == 1L, "OidPlayers count == 1");
    check(reader.u64() == expectedOid, "OidPlayers[0] == characterId");
    check(reader.u32() == 0L, "EnterAutoHuntingResult Result == 0");
    check(reader.remaining() == 0, "EnterAutoHuntingResult 0 unread bytes");
  }

  private byte[] encodeEnter(String regionId, int stepLevel) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(regionId))
        .u32(stepLevel)
        .toByteArray();
  }

  private byte[] wrapNativeEnvelope(int opcode, byte[] payload) {
    int totalLen = 6 + payload.length;
    return new PacketWriter()
        .u16(totalLen)
        .u16(opcode)
        .u16(0)
        .bytes(payload)
        .toByteArray();
  }

  private Session offlineSession(int characterId, long accountId, String account) {
    Session session = new Session("offline-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(accountId);
    session.account(account);
    session.playerSerial(characterId + 500);
    session.currentStage("Stage_Hunting_Field");
    return session;
  }

  private List<Packet> dispatch(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled, "route handled for op=0x" + Integer.toHexString(opcode));
    return sink;
  }

  private Map<String, Object> decodeReply(Database db, Session session, int opcode, byte[] body) {
    List<Packet> frames = dispatch(db, session, opcode, body);
    check(frames.size() == 1, "expected 1 reply frame for op=0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), frames.get(0).body());
  }

  private void shiftStartedAt(Database db, int characterId, long deltaSeconds) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    dao.runAtomic(
        true,
        conn -> {
          try (PreparedStatement ps =
              conn.prepareStatement(
                  "UPDATE p12_auto_hunting_session SET started_at = started_at + ? WHERE character_id = ?")) {
            ps.setLong(1, deltaSeconds);
            ps.setInt(2, characterId);
            ps.executeUpdate();
          }
          return null;
        });
  }

  private void expireCooldown(Database db, int characterId) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    dao.runAtomic(
        true,
        conn -> {
          try (PreparedStatement ps =
              conn.prepareStatement(
                  "UPDATE p12_auto_hunting_session SET cooldown_until = 0 WHERE character_id = ?")) {
            ps.setInt(1, characterId);
            ps.executeUpdate();
          }
          return null;
        });
  }

  private void setDailyDayKey(Database db, int characterId, String dayKey) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    dao.runAtomic(
        true,
        conn -> {
          try (PreparedStatement ps =
              conn.prepareStatement(
                  "UPDATE p12_auto_hunting_session SET daily_day_key = ? WHERE character_id = ?")) {
            ps.setString(1, dayKey);
            ps.setInt(2, characterId);
            ps.executeUpdate();
          }
          return null;
        });
  }

  private void seedEnhanceStoneCatalog(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    dao.runAtomic(
        true,
        conn -> {
          try (Statement st = conn.createStatement()) {
            st.execute(
                "CREATE TABLE IF NOT EXISTS character_inventory("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
                    + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
                    + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, "
                    + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, "
                    + "grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, "
                    + "stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, "
                    + "enhance_level INTEGER NOT NULL DEFAULT 0, "
                    + "created_at TEXT DEFAULT CURRENT_TIMESTAMP, option_choice TEXT, "
                    + "expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
                    + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0, "
                    + "updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
                    + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
            st.execute(
                "INSERT INTO InventoryExtendLevelInfo VALUES (1, 30, 0, 'GeneralInfo_CN.xml')");
            st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER, code TEXT, scope TEXT)");
            st.execute(
                "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
                    + "MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)");
            st.execute("INSERT INTO inventory_tab_map(tab_value, code, scope) VALUES (2, 'MATERIAL_TAB', 'ROLE')");
            st.execute(
                "INSERT INTO ItemInfo(row_id, Id, InventoryTab, MaxStackCount, MaxPossessionLimit, Grade, EquipInfo_MaxDurability) "
                    + "VALUES (9001, 'Event_Bind_EnhanceStone', 'MATERIAL_TAB', 999, 0, 'RARE', 0.0)");
          }
          return null;
        });
  }

  private long countEnhanceStones(Database db, int characterId) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    dao.flush();
    try (Connection conn = db.open()) {
      return RewardInventory.count(conn, characterId, "Event_Bind_EnhanceStone");
    }
  }

  private long readGold(Database db, int characterId) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    dao.flush();
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "character exists for gold read");
        return rs.getLong(1);
      }
    }
  }

  private long readExp(Database db, int characterId) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    dao.flush();
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT exp FROM game_character WHERE id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "character exists for exp read");
        return rs.getLong(1);
      }
    }
  }

  private int readLevel(Database db, int characterId) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    dao.flush();
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT level FROM game_character WHERE id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "character exists for level read");
        return rs.getInt(1);
      }
    }
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    assertions.incrementAndGet();
  }
}
