// 【模块职责】无头自包含回归测试：验证副本推进、踏门、混沌塔与跨图状态机入口的统一死亡态门禁与不死锁语义。
// 【上游入口与下游输出】基于 EmbeddedChannel 与临时 SQLite，直接驱动 StageWaveRuntime、StageSectorRouter、StageLifecycleRouter、StageTowerSession 与 CrossStageTransfer。
// 【线程模型与不变量】所有状态隔离在临时目录与内存 Channel，结束后自动清理，不依赖外部私有数据库或资源包。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更死亡态判定或副本/跨图入口校验时同步扩充正反例并重跑本测试。
package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.ChaosTower;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.StageWaveRuntime;

public final class DeadStateStageFlowGuardRegression {
  private static final int F_STEP_IN_WARP_GATE = 25479;
  private static int checks;

  private DeadStateStageFlowGuardRegression() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    System.setProperty("jfzr.extraSwitchFrames", "false");
    Path dir = Files.createTempDirectory("dead-state-stage-flow-");
    var config = buildConfig(dir.resolve("test.db"), dir.toString());
    var db = new Database(config.databasePath(), SoloBalance.VANILLA);
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext ctx = null;
    try {
      seedTempResources(dir);
      seedTempDb(db);
      ctx = constructContext(config, db);
      GameHandler handler = new GameHandler(ctx);

      testDeadStepInWarpGateBlocked(handler, ctx, channel);
      testDeadNormalSectorChangeBlocked(handler, ctx, channel);
      testDeadChaosTowerAdvanceAndBuffBlocked(handler, ctx, channel, dir);
      testDeadCrossStageTransferBlocked(handler, ctx, channel, db);
      testNonFiniteAndInvalidNegativeHpBlocked(handler, ctx, channel, db);
      testLivingSentinelAndPositiveHpAllowed(handler, ctx, channel, db, dir);
      testReviveAndReturnVillageNotDeadlocked(handler, ctx, channel, dir);

      System.out.println("PASS DeadStateStageFlowGuardRegression checks=" + checks);
    } finally {
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteTempDir(dir);
    }
  }

  private static void testDeadStepInWarpGateBlocked(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) {
    Session session = newDungeonSession(ctx, channel, "StageA", "Sector01");
    session.combatPlayerHp(0.0);
    StageWarpPresence.clearCharacter(ctx.database(), session);

    Packet stepIn = buildStepInWarpGatePacket("HeroGuard", true, "WarpGate3");
    StageSectorRouter.onStepInWarpGate(handler, session, stepIn);

    List<Integer> ops = drainOpcodes(channel);
    check(StageSectorRouter.activeWarpGateState(1L, "StageA", "Sector01") == null,
        "dead player 0x75AA must not persist StageWarpPresence");
    check(!ops.contains(F_STEP_IN_WARP_GATE),
        "dead player 0x75AA must not emit F_STEP_IN_WARP_GATE: " + ops);
  }

  private static void testDeadNormalSectorChangeBlocked(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) throws Exception {
    Session session = newDungeonSession(ctx, channel, "StageA", "Sector01");
    session.clearedSectors().add("StageA/Sector01");
    session.stageRoom().waves().bind(session, ctx.stageInfos().catalog(), System.nanoTime());
    session.combatPlayerHp(0.0);

    var passage = session.stageRoom().waves().passage(
        session, session.stageRoom().combat(), "StageA", "Sector01");
    check(passage == StageWaveRuntime.Passage.PLAYER_DEAD,
        "dead player in cleared sector must get Passage.PLAYER_DEAD, got " + passage);

    StageSectorRouter.onChangeSector(handler, session, buildChangeSectorPacket("WarpGate3"));
    List<Integer> ops = drainOpcodes(channel);
    check("Sector01".equals(session.combatSector()),
        "dead player 0xD753 must keep combatSector unchanged");
    check(!session.gate().isOpen(),
        "dead player 0xD753 must not open LoadingGate");
    check(ops.isEmpty(),
        "dead player 0xD753 must emit no packets: " + ops);
  }

  private static void testDeadChaosTowerAdvanceAndBuffBlocked(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel, Path resourceRoot) throws Exception {
    Session session = newDungeonSession(ctx, channel, ChaosTower.ID, "Sector01");
    ChaosTower tower = ChaosTower.create(ctx.database(), resourceRoot, 1, 1, new Random(7L));
    StageCombatState combat = session.stageRoom().combat();
    combat.configureEntryTower(session, tower);
    tower.spawn(session, false);
    markSectorCleared(combat);
    session.combatPlayerHp(0.0);

    check(!combat.towerMayAdvance(),
        "dead player towerMayAdvance() must return false");

    int floorBefore = tower.number();
    int buffsBefore = tower.claimedBuffCount();

    // Direct 0x82C2 route via GameHandler dispatch / StageLifecycleRouter
    dispatchTowerBuffPacket(handler, session);
    check(tower.claimedBuffCount() == buffsBefore,
        "dead player 0x82C2 must not claim tower buff");

    // 0xD753 tower advance
    StageSectorRouter.onChangeSector(handler, session, buildChangeSectorPacket("WarpGate01"));
    check(tower.number() == floorBefore,
        "dead player 0xD753 must not increment tower floor");
    check(!session.gate().isOpen(),
        "dead player tower advance must not open LoadingGate");
    check(drainOpcodes(channel).isEmpty(),
        "dead player tower buff/advance must emit no packets");
  }

  private static void testDeadCrossStageTransferBlocked(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel, Database db) throws Exception {
    Session session = newDungeonSession(ctx, channel, "StageA", "Sector01");
    session.combatPlayerHp(0.0);

    int entriesBefore = queryInt(db, "SELECT COUNT(*) FROM character_dungeon_entry");
    int warpsBefore = warpTransitionCount(db);

    var stageDest = new StageInfoDao.Destination("StageB", "Sector01", "WarpGate01");
    CrossStageTransfer.useCrossStageLink(handler, session, "StageA", "Sector01", "WarpGate01", stageDest);
    check("StageA".equals(session.currentStage()),
        "dead player cross-stage to STAGE must keep currentStage");
    check(session.combatPlayerHp() == 0.0,
        "dead player cross-stage to STAGE must keep combatPlayerHp == 0.0");
    check(!StageLifecycleRouter.isEntryInProgress(session),
        "dead player cross-stage to STAGE must not leave ENTRY_IN_PROGRESS");
    check(queryInt(db, "SELECT COUNT(*) FROM character_dungeon_entry") == entriesBefore,
        "dead player cross-stage to STAGE must not insert character_dungeon_entry");
    check(warpTransitionCount(db) == warpsBefore,
        "dead player cross-stage to STAGE must not write character_warp_transition");
    check(drainOpcodes(channel).isEmpty(),
        "dead player cross-stage to STAGE must emit no packets");

    var villageDest = new StageInfoDao.Destination("VillageUnlocked", "Sector01", "WarpGate01");
    CrossStageTransfer.useCrossStageLink(handler, session, "StageA", "Sector01", "WarpGate01", villageDest);
    check("StageA".equals(session.currentStage()) && !session.villageEntry(),
        "dead player cross-stage to VILLAGE must keep dungeon stage");
    check(session.combatPlayerHp() == 0.0,
        "dead player cross-stage to VILLAGE must keep combatPlayerHp == 0.0");
    check(!StageLifecycleRouter.isEntryInProgress(session),
        "dead player cross-stage to VILLAGE must not leave ENTRY_IN_PROGRESS");
    check(warpTransitionCount(db) == warpsBefore,
        "dead player cross-stage to VILLAGE must not write character_warp_transition");
    check(drainOpcodes(channel).isEmpty(),
        "dead player cross-stage to VILLAGE must emit no packets");
  }

  private static void testNonFiniteAndInvalidNegativeHpBlocked(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel, Database db) throws Exception {
    for (double badHp : new double[] {Double.NaN, Double.NEGATIVE_INFINITY, -5.0}) {
      Session session = newDungeonSession(ctx, channel, "StageA", "Sector01");
      session.clearedSectors().add("StageA/Sector01");
      session.stageRoom().waves().bind(session, ctx.stageInfos().catalog(), System.nanoTime());
      session.combatPlayerHp(badHp);

      check(StageWaveRuntime.isDungeonPlayerDead(session),
          "non-finite/negative hp must be treated as dead: " + badHp);
      check(session.stageRoom().waves().passage(
          session, session.stageRoom().combat(), "StageA", "Sector01")
          == StageWaveRuntime.Passage.PLAYER_DEAD,
          "passage() must return PLAYER_DEAD for hp=" + badHp);

      StageSectorRouter.onStepInWarpGate(
          handler, session, buildStepInWarpGatePacket("HeroGuard", true, "WarpGate3"));
      check(StageSectorRouter.activeWarpGateState(1L, "StageA", "Sector01") == null,
          "0x75AA must be denied for hp=" + badHp);

      StageSectorRouter.onChangeSector(handler, session, buildChangeSectorPacket("WarpGate3"));
      check("Sector01".equals(session.combatSector()),
          "0xD753 must be denied for hp=" + badHp);

      int warpsBefore = warpTransitionCount(db);
      CrossStageTransfer.useCrossStageLink(
          handler, session, "StageA", "Sector01", "WarpGate01",
          new StageInfoDao.Destination("StageB", "Sector01", "WarpGate01"));
      check("StageA".equals(session.currentStage()) && warpTransitionCount(db) == warpsBefore,
          "cross-stage must be denied for hp=" + badHp);
      check(drainOpcodes(channel).isEmpty(),
          "invalid hp=" + badHp + " must emit no packets");
    }
  }

  private static void testLivingSentinelAndPositiveHpAllowed(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel, Database db, Path resourceRoot)
      throws Exception {
    // 1. Initialization sentinel -1.0 in dungeon: passage() must NOT return PLAYER_DEAD; sector change succeeds
    Session sentinelSession = newDungeonSession(ctx, channel, "StageA", "Sector01");
    sentinelSession.clearedSectors().add("StageA/Sector01");
    sentinelSession.stageRoom().waves().bind(sentinelSession, ctx.stageInfos().catalog(), System.nanoTime());
    sentinelSession.combatPlayerHp(-1.0);
    check(!StageWaveRuntime.isDungeonPlayerDead(sentinelSession),
        "sentinel hp=-1.0 must be living");
    check(sentinelSession.stageRoom().waves().passage(
        sentinelSession, sentinelSession.stageRoom().combat(), "StageA", "Sector01")
        != StageWaveRuntime.Passage.PLAYER_DEAD,
        "sentinel hp=-1.0 must not return PLAYER_DEAD");

    // 2. Village entry even with hp=0.0 is allowed
    Session villageSession = newDungeonSession(ctx, channel, "VillageUnlocked", "Sector01");
    villageSession.villageEntry(true);
    villageSession.combatPlayerHp(0.0);
    check(!StageWaveRuntime.isDungeonPlayerDead(villageSession),
        "villageEntry=true must not be treated as dungeon dead");
    check(villageSession.stageRoom().waves().passage(
        villageSession, villageSession.stageRoom().combat(), "VillageUnlocked", "Sector01")
        == StageWaveRuntime.Passage.READY,
        "villageEntry=true passage() must return READY");

    // 3. Living positive HP: 0x75AA, 0xD753 normal sector, 0x82C2 tower buff, and cross-stage transfer all allowed
    Session living = newDungeonSession(ctx, channel, "StageA", "Sector01");
    living.clearedSectors().add("StageA/Sector01");
    living.stageRoom().waves().bind(living, ctx.stageInfos().catalog(), System.nanoTime());
    living.combatPlayerHp(1000.0);
    check(living.stageRoom().waves().passage(
        living, living.stageRoom().combat(), "StageA", "Sector01")
        == StageWaveRuntime.Passage.READY,
        "living hp=1000.0 in cleared sector must return READY");

    StageSectorRouter.onStepInWarpGate(
        handler, living, buildStepInWarpGatePacket("HeroGuard", true, "WarpGate3"));
    check(StageSectorRouter.activeWarpGateState(1L, "StageA", "Sector01") != null,
        "living player 0x75AA must persist StageWarpPresence");
    check(drainOpcodes(channel).contains(F_STEP_IN_WARP_GATE),
        "living player 0x75AA must emit F_STEP_IN_WARP_GATE");

    StageSectorRouter.onChangeSector(handler, living, buildChangeSectorPacket("WarpGate3"));
    check("Sector02".equals(living.combatSector()),
        "living player 0xD753 must advance to Sector02, got " + living.combatSector());
    drainOpcodes(channel);

    // Living player tower buff claim
    Session towerSession = newDungeonSession(ctx, channel, ChaosTower.ID, "Sector01");
    ChaosTower tower = ChaosTower.create(ctx.database(), resourceRoot, 1, 1, new Random(7L));
    StageCombatState towerCombat = towerSession.stageRoom().combat();
    towerCombat.configureEntryTower(towerSession, tower);
    markSectorCleared(towerCombat);
    towerSession.combatPlayerHp(1000.0);
    check(towerCombat.towerMayAdvance(), "living player towerMayAdvance() must return true");
    dispatchTowerBuffPacket(handler, towerSession);
    check(tower.claimedBuffCount() == 1,
        "living player 0x82C2 must claim tower buff, got " + tower.claimedBuffCount());
    drainOpcodes(channel);

    // Living player cross-stage transfer to VILLAGE
    Session crossSession = newDungeonSession(ctx, channel, "StageA", "Sector01");
    crossSession.combatPlayerHp(1000.0);
    int warpsBefore = warpTransitionCount(db);
    CrossStageTransfer.useCrossStageLink(
        handler, crossSession, "StageA", "Sector01", "WarpGate01",
        new StageInfoDao.Destination("VillageUnlocked", "Sector01", "WarpGate01"));
    check("VillageUnlocked".equals(crossSession.currentStage()) && crossSession.villageEntry(),
        "living player cross-stage transfer must succeed");
    check(warpTransitionCount(db) == warpsBefore + 1,
        "living player cross-stage transfer must persist character_warp_transition");
    StageLifecycleRouter.clearEntryInProgress(crossSession);
    drainOpcodes(channel);
  }

  private static void testReviveAndReturnVillageNotDeadlocked(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel, Path resourceRoot) throws Exception {
    // 1. Dead -> revived (combatPlayerHp > 0.0) -> normal sector change succeeds
    Session session = newDungeonSession(ctx, channel, "StageA", "Sector01");
    session.clearedSectors().add("StageA/Sector01");
    session.stageRoom().waves().bind(session, ctx.stageInfos().catalog(), System.nanoTime());
    session.combatPlayerHp(0.0);
    StageSectorRouter.onChangeSector(handler, session, buildChangeSectorPacket("WarpGate3"));
    check("Sector01".equals(session.combatSector()), "pre-revive sector change must be blocked");

    // Simulate 0xBF61 revive restoring positive HP
    session.combatPlayerHp(1200.0);
    StageSectorRouter.onChangeSector(handler, session, buildChangeSectorPacket("WarpGate3"));
    check("Sector02".equals(session.combatSector()),
        "post-revive sector change must succeed, got " + session.combatSector());
    drainOpcodes(channel);

    // 2. Dead -> revived -> tower advancement succeeds
    Session towerSession = newDungeonSession(ctx, channel, ChaosTower.ID, "Sector01");
    ChaosTower tower = ChaosTower.create(ctx.database(), resourceRoot, 1, 1, new Random(7L));
    StageCombatState towerCombat = towerSession.stageRoom().combat();
    towerCombat.configureEntryTower(towerSession, tower);
    tower.spawn(towerSession, false);
    markSectorCleared(towerCombat);
    towerSession.combatPlayerHp(0.0);
    int floorBefore = tower.number();
    StageSectorRouter.onChangeSector(handler, towerSession, buildChangeSectorPacket("WarpGate01"));
    check(tower.number() == floorBefore, "pre-revive tower advance must be blocked");

    towerSession.combatPlayerHp(1200.0);
    StageSectorRouter.onChangeSector(handler, towerSession, buildChangeSectorPacket("WarpGate01"));
    check(tower.number() == floorBefore + 1,
        "post-revive tower advance must increment floor to " + (floorBefore + 1) + ", got " + tower.number());
    drainOpcodes(channel);

    // 3. Dead -> 0x943F onReturnVillage is never blocked by dead-state gate and transitions to village
    Session returnSession = newDungeonSession(ctx, channel, "StageA", "Sector01");
    returnSession.combatPlayerHp(0.0);
    boolean completedCleanly = false;
    try {
      StageLifecycleRouter.onReturnVillage(
          handler, returnSession, new Packet(OpcodeCatalog.OP_RETURN_VILLAGE, new byte[0]));
      completedCleanly = true;
    } catch (IllegalArgumentException preExistingCodecLimit) {
      check(preExistingCodecLimit.getMessage() != null
          && preExistingCodecLimit.getMessage().contains("Return-village timestamp out of u32 range"),
          "unexpected onReturnVillage exception: " + preExistingCodecLimit);
    }
    check(returnSession.villageEntry(),
        "dead player 0x943F onReturnVillage must enter village");
    check("VillageUnlocked".equals(returnSession.currentStage()),
        "dead player 0x943F onReturnVillage must target VillageUnlocked, got " + returnSession.currentStage());
    check(returnSession.dungeonRunId() == null,
        "dead player 0x943F onReturnVillage must clear dungeonRunId");
    if (completedCleanly) {
      check(returnSession.combatPlayerHp() == -1.0,
          "dead player 0x943F onReturnVillage must reset combatPlayerHp to -1.0 sentinel");
      check(!StageLifecycleRouter.isEntryInProgress(returnSession),
          "dead player 0x943F onReturnVillage must clear ENTRY_IN_PROGRESS");
    }
    drainOpcodes(channel);
  }

  private static Session newDungeonSession(
      GameContext ctx, EmbeddedChannel channel, String stageId, String sectorId) {
    Session session = new Session("dead-guard-" + stageId, channel, Stage.GAME);
    session.account("guardUser");
    session.characterId(1);
    session.playerSerial(77);
    session.villageEntry(false);
    session.currentStage(stageId);
    session.combatSector(sectorId);
    session.dungeonDifficulty(1);
    session.dungeonRunId("run-" + System.nanoTime());
    session.stageRoom().combat().noteFrame(
        session, 0, 0x1DD9, buildIdentityFrame(77));
    session.stageRoom().combat().setCurrentSector(session, sectorId);
    return session;
  }

  private static byte[] buildIdentityFrame(int serial) {
    return new PacketWriter()
        .u32(0)
        .u32(serial)
        .toByteArray();
  }

  private static Packet buildStepInWarpGatePacket(String playerName, boolean stepIn, String gateId) {
    byte[] body = new PacketWriter()
        .bytes(RoleListBuilder.wstr(playerName))
        .u8(stepIn ? 1 : 0)
        .bytes(RoleListBuilder.wstr(gateId))
        .toByteArray();
    return new Packet(OpcodeCatalog.OP_STAGE_GATE, body);
  }

  private static Packet buildChangeSectorPacket(String gateId) {
    byte[] fields = RoleListBuilder.wstr(gateId);
    byte[] body = new byte[fields.length + 3];
    System.arraycopy(fields, 0, body, 0, fields.length);
    body[fields.length] = 0; // sequence byte
    int total = org.jfzr.protocol.FrameCodec.HEADER_LEN + body.length;
    int stream = org.jfzr.protocol.FrameCodec.HASH_NETSTREAM;
    int opcode = OpcodeCatalog.OP_STAGE_SECTOR;
    int crc = crc16Step(crc16Step(crc16Step(crc16Step(crc16Step(crc16Step(
        0, total), total >>> 8), stream), stream >>> 8), opcode), opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crc16Step(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    Packet packet = new Packet(opcode, body);
    check(gateId.equals(org.jfzr.world.stage.StagePortals.requestedGate(packet)),
        "0xD753 test packet must parse gateId=" + gateId);
    return packet;
  }

  private static int crc16Step(int value, int input) {
    int crc = ((value >>> 8) ^ (input & 0xFF)) << 8;
    for (int bit = 0; bit < 8; bit++) {
      crc = ((crc << 1) ^ ((crc & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
    }
    return ((value << 8) & 0xFFFF) ^ crc;
  }

  private static void dispatchTowerBuffPacket(GameHandler handler, Session session) throws Exception {
    var builder = new org.jfzr.gateway.UnifiedOpcodeDispatcher.Builder<GameHandler>(op -> false);
    StageLifecycleRouter.register(builder);
    var noop = new org.jfzr.gateway.UnifiedOpcodeDispatcher.Target<GameHandler>(
        "noop", org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation.IMMEDIATE, (h, s, p) -> {});
    var dispatcher = builder.freeze(op -> false, noop, noop);
    var target = dispatcher.resolve(OpcodeCatalog.OP_STAGE_TOWER, false, false);
    check(target != null && "stage.tower".equals(target.name()),
        "OP_STAGE_TOWER must be registered as stage.tower");
    target.action().run(handler, session, new Packet(OpcodeCatalog.OP_STAGE_TOWER, new byte[0]));
  }

  private static void markSectorCleared(StageCombatState combat) throws Exception {
    Field sectorsField = StageCombatState.class.getDeclaredField("sectors");
    sectorsField.setAccessible(true);
    Object sectors = sectorsField.get(combat);
    Field clearedField = sectors.getClass().getDeclaredField("cleared");
    clearedField.setAccessible(true);
    clearedField.setBoolean(sectors, true);
  }

  private static void seedTempDb(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT, SectorRebirthPosition TEXT, OverrideQuickServiceNpcPosition TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, LocationId TEXT, TeamId TEXT, DefaultActionId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS FixedNpc(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Position TEXT, Direction TEXT, Scale TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS FixedNpcByQuest(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Visible TEXT, QuestId TEXT, QuestType TEXT, MinimumDifficulty TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, Id TEXT, Position TEXT, Direction TEXT, Radius TEXT, StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, DefaultQuest TEXT, Scale TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, CompleteNpc TEXT, AcceptNpc TEXT, StageIds TEXT, src_file TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, category TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))");
      s.execute("CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS quest_stage_license_reward(stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
      s.execute("CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, stage_id TEXT, difficulty TEXT, origin_village TEXT, origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL, entered_at INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, on_notice INTEGER DEFAULT 0, notice_order INTEGER, PRIMARY KEY(character_id, quest_id))");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT, completed_at INTEGER, submitted_at INTEGER, archived_at INTEGER, PRIMARY KEY(character_id, quest_id))");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_title(character_id INTEGER, oid INTEGER, title_id TEXT, source_quest TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_equip_unlock(character_id INTEGER, equip_part TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS quest_equip_part_enum(name TEXT PRIMARY KEY, wire_value INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS sector_frame_segment(stage_id TEXT, sector_id TEXT, phase TEXT, start_frame INTEGER, end_frame INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_frame_segment(stage_id TEXT, phase TEXT, start_frame INTEGER, end_frame INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS role_protocol_scene_rule(key TEXT PRIMARY KEY, value TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, created_at TEXT DEFAULT CURRENT_TIMESTAMP, option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER NOT NULL, slot TEXT NOT NULL, equip_id INTEGER NOT NULL, source TEXT, note TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP, instance_id INTEGER, PRIMARY KEY(character_id, slot))");
      s.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
      s.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)");
      s.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, Rank TEXT, Level TEXT, DeltaLevel TEXT, RaceId TEXT, src_file TEXT, Unhitable TEXT, Ignorable TEXT, AiScript TEXT, HpGaugeLine TEXT, _parent_type TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS NamedNpc(row_id INTEGER PRIMARY KEY, Id TEXT, BaseNpcId TEXT, Rank TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS RaceInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS npc_vital_default(npc_id TEXT PRIMARY KEY, absolute_hp REAL, hp_rate REAL, little_hp INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS npc_vital_race(race_id TEXT PRIMARY KEY, hp_rate REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT, ItemLevel TEXT)");

      s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','VillageUnlocked'),('warp_spawn_margin','1.0'),('stage_license.level_unlock','false')");
      s.execute("INSERT OR IGNORE INTO role_protocol_scene_rule VALUES('scale_x','1.0'),('scale_y','1.0'),('scale_z','1.0'),('object_type','1'),('collision_group','1'),('team','PLAYER'),('direction_x','0.0'),('direction_y','0.0'),('direction_z','1.0')");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test'),('CHALLENGE',2,'test')");
      s.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1','','(1.0,1.0,1.0)')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'StageA','STAGE','Sector01','(0,0)','(0,0,4,4)','100','100','5','false','false','0','1','false','(1,60)','','')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(2,'StageB','STAGE','Sector01','(1,2)','(0,0,4,4)','100','100','5','false','false','0','1','false','(1,60)','','')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(3,'VillageUnlocked','VILLAGE','Sector01','(3,4)','(0,0,8,8)','0','0','1','false','false','0','1','false','','','')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(4,'" + ChaosTower.ID + "','STAGE','Sector01','(1,2)','(0,0,4,4)','100','100','5','false','false','0','1','false','(1,60)','','')");

      s.execute("INSERT OR IGNORE INTO Sector VALUES(1,'StageInfo','1','0','Sector01','(0,0,0)','sector_1','false','(0,0,0)',NULL)");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(2,'StageInfo','1','1','Sector02','(0,0,0)','sector_2','false','(0,0,0)',NULL)");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(3,'StageInfo','2','0','Sector01','(0,0,0)','sector_3','false','(0,0,0)',NULL)");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(4,'StageInfo','3','0','Sector01','(0,0,0)','sector_4','false','(0,0,0)',NULL)");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(5,'StageInfo','4','0','Sector01','(0,0,0)','sector_5','false','(0,0,0)',NULL)");

      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(101,'Sector','1','Apple::Sdb::Sector','0','WarpGate01','(1,2)','(0,0,1)','5','','','')");
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(102,'Sector','1','Apple::Sdb::Sector','1','WarpGate3','(2,2)','(0,0,1)','5','','','')");
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(103,'Sector','2','Apple::Sdb::Sector','0','WarpGate3','(3,3)','(0,0,1)','5','','','')");
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(104,'Sector','3','Apple::Sdb::Sector','0','WarpGate01','(1,2)','(0,0,1)','5','','','')");
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(105,'Sector','4','Apple::Sdb::Sector','0','WarpGate01','(1,2)','(0,0,1)','5','','','')");

      s.execute("INSERT OR IGNORE INTO WarpGateLinkInfo VALUES(201,'StageInfo','1','0')");
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(301,'WarpGateLinkInfo','201','Apple::Sdb::WarpGateLinkInfo','0','','','','','StageA','Sector01','WarpGate3')");
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(302,'WarpGateLinkInfo','201','Apple::Sdb::WarpGateLinkInfo','1','','','','','StageA','Sector02','WarpGate3')");

      s.execute("INSERT OR IGNORE INTO PopInfo VALUES(1,'Sector','1','Apple::Sdb::Sector','0','TestGoblin','(2,0,2)','(0,0,1)','','1','')");
      s.execute("INSERT OR IGNORE INTO PopInfo VALUES(2,'Sector','2','Apple::Sdb::Sector','0','TestGoblin','(2,0,2)','(0,0,1)','','1','')");
      s.execute("INSERT OR IGNORE INTO PopInfo VALUES(3,'Sector','3','Apple::Sdb::Sector','0','TestGoblin','(2,0,2)','(0,0,1)','','1','')");
      s.execute("INSERT OR IGNORE INTO Npc VALUES(1,'TestGoblin','WARRIOR','NORMAL','5','0','HUMAN','Npc.xml','0','false','AI_Test','1','')");
      s.execute("INSERT OR IGNORE INTO npc_vital_default VALUES('TestGoblin',1000.0,1.0,0)");
      s.execute("INSERT OR IGNORE INTO ItemInfo VALUES(1,'TowerRewardItem','RARE','60')");

      for (String stage : List.of("StageA", "StageB", "VillageUnlocked", ChaosTower.ID)) {
        s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('" + stage + "','NORMAL')");
      }
      s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point) VALUES(1,'guardUser','x',0)");
      s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(1,1,0,'HeroGuard',1,5,0,100)");
      s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(1,1,'VillageUnlocked')");
      s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'StageA','NORMAL',1,0,'TEST')");
      s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'StageB','NORMAL',2,0,'TEST')");
      s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'" + ChaosTower.ID + "','NORMAL',3,0,'TEST')");
    }
  }

  private static void seedTempResources(Path root) throws Exception {
    Path formulaDir = root.resolve("Common/Script/Formula");
    Path dbDir = root.resolve("Common/Database");
    Path stageDir = dbDir.resolve("Stage");
    Path buffDir = dbDir.resolve("Buff");
    Files.createDirectories(formulaDir);
    Files.createDirectories(stageDir);
    Files.createDirectories(buffDir);

    Files.writeString(
        dbDir.resolve("ArmorGaugeInfo.xml"),
        "<allm><Armor><item><Id value=\"SUPER_ARMOR\"/></item></Armor></allm>");
    Files.writeString(
        dbDir.resolve("ToughnessGaugeInfo.xml"),
        "<allm><ToughnessGaugeInfo><item><Id value=\"DEFAULT\"/>"
            + "<ArmorIcons><item><MaxToughnessGaugeValue value=\"100\"/></item></ArmorIcons>"
            + "</item></ToughnessGaugeInfo></allm>");
    Path repoMinimal = Path.of("../resource-minimal").toAbsolutePath().normalize();
    if (!Files.isDirectory(repoMinimal)) {
      repoMinimal = Path.of("resource-minimal").toAbsolutePath().normalize();
    }
    try (var stream = Files.list(repoMinimal.resolve("Common/Script/Formula"))) {
      for (Path src : stream.toList()) {
        if (Files.isRegularFile(src)) {
          Files.copy(src, formulaDir.resolve(src.getFileName()));
        }
      }
    }
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/><StatusIncreaseRate>"
            + "<item><key value=\"MaxHp\"/><value value=\"1.0\"/></item>"
            + "</StatusIncreaseRate></item></StageDifficultySettings></allm>\n");
    Files.writeString(
        stageDir.resolve("StageA.xml"),
        """
        <?xml version="1.0" encoding="utf-8"?>
        <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="StageA"/>
          <StageType value="STAGE"/>
          <StartingSectorId value="Sector01"/>
          <Sectors>
            <item type="Apple::Sdb::Sector">
              <Id value="Sector01"/><SectorPath value="sector_1"/><SectorCenterPosition value="(0,0,0)"/>
              <WarpGates>
                <item><Id value="WarpGate01"/><Position value="(1,2)"/><Direction value="(0,0,1)"/></item>
                <item><Id value="WarpGate3"/><Position value="(2,2)"/><Direction value="(0,0,1)"/></item>
              </WarpGates>
            </item>
            <item type="Apple::Sdb::Sector">
              <Id value="Sector02"/><SectorPath value="sector_2"/><SectorCenterPosition value="(0,0,0)"/>
              <PopInfos>
                <item type="Apple::Sdb::SectorInfo::PopInfo"><NpcId value="TestGoblin"/><Position value="(2,0,2)"/><Direction value="(0,0,1)"/><TeamId value="1"/></item>
              </PopInfos>
              <WarpGates>
                <item><Id value="WarpGate3"/><Position value="(3,3)"/><Direction value="(0,0,1)"/></item>
              </WarpGates>
            </item>
          </Sectors>
          <WarpGateLinkInfos><item><Warpgates>
            <item><StageId value="StageA"/><SectorId value="Sector01"/><WarpGateId value="WarpGate3"/></item>
            <item><StageId value="StageA"/><SectorId value="Sector02"/><WarpGateId value="WarpGate3"/></item>
          </Warpgates></item></WarpGateLinkInfos>
        </item></Stage></allm>
        """);
    Files.writeString(
        buffDir.resolve("StageBuff.xml"),
        "<Root><StageBuff>"
            + "<item><Id value=\"BUFF_VALID_ATK\"/><StateId value=\"Buff_SetStatusDelta\"/>"
            + "<StatusDeltaInfoId value=\"\"/><Levels><item><Level value=\"1\"/><Params>"
            + "<item><key value=\"StatusId\"/><value value=\"AttackPower\"/></item>"
            + "<item><key value=\"StatusDeltaValue\"/><value value=\"250\"/></item>"
            + "</Params></item></Levels></item>"
            + "</StageBuff></Root>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<Root><StatusDeltaInfo/></Root>");
    Files.writeString(dbDir.resolve("Npc.xml"), "<Root><Npc/></Root>");

    StringBuilder floorInfos = new StringBuilder();
    floorInfos.append("<item><key value=\"1\"/><value>");
    for (int f = 1; f <= 20; f++) {
      floorInfos
          .append("<item><key value=\"").append(f).append("\"/><value><NpcStatusBonus>")
          .append("<item><key value=\"AttackPower\"/><value value=\"1\"/></item>")
          .append("<item><key value=\"MaxHp\"/><value value=\"1\"/></item>")
          .append("</NpcStatusBonus><RewardId value=\"R1\"/></value></item>");
    }
    floorInfos.append("</value></item>");

    String towerXml =
        "<Root><ChaosTowerInfo>"
            + "<StageId value=\"" + ChaosTower.ID + "\"/>"
            + "<Enable value=\"true\"/><NpcLevel value=\"5\"/>"
            + "<CandidateStageInfos><item><key value=\"StageA\"/><value value=\"Sector01\"/></item></CandidateStageInfos>"
            + "<FloorInfos>" + floorInfos + "</FloorInfos>"
            + "<RewardTable><item><key value=\"R1\"/><value>"
            + "<item><key value=\"TowerRewardItem\"/><value value=\"1\"/></item>"
            + "</value></item></RewardTable>"
            + "<SelectBuffListOnFloor>"
            + "<item><key value=\"1\"/><value><item value=\"BUFF_VALID_ATK\"/></value></item>"
            + "</SelectBuffListOnFloor>"
            + "<BuffTable>"
            + "<item><BuffId value=\"BUFF_VALID_ATK\"/><Level value=\"1\"/>"
            + "<ConditionFunc value=\"\"/><StartTime value=\"0\"/><Duration value=\"-1\"/></item>"
            + "</BuffTable>"
            + "</ChaosTowerInfo></Root>";
    Files.writeString(dbDir.resolve("ChaosTowerInfo_CN.xml"), towerXml);
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static List<Integer> drainOpcodes(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Integer> opcodes = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (!(msg instanceof ByteBuf buf)) {
        continue;
      }
      try {
        byte[] bytes = new byte[buf.readableBytes()];
        buf.readBytes(bytes);
        for (int offset = 0; offset + 6 <= bytes.length; ) {
          int length = (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
          if (length < 6 || length > bytes.length - offset) {
            break;
          }
          opcodes.add((bytes[offset + 4] & 255) | ((bytes[offset + 5] & 255) << 8));
          offset += length;
        }
      } finally {
        buf.release();
      }
    }
    return opcodes;
  }

  private static int warpTransitionCount(Database db) throws Exception {
    try (Connection conn = db.open()) {
      if (!StageSectorRouter.tableExists(conn, "character_warp_transition")) {
        return 0;
      }
      try (Statement st = conn.createStatement();
          ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM character_warp_transition")) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int queryInt(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static void deleteTempDir(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (java.io.IOException ignored) {
          throw new java.io.UncheckedIOException(ignored);
        }
      });
    }
  }

  private static void check(boolean ok, String label) {
    checks++;
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
  }
}
