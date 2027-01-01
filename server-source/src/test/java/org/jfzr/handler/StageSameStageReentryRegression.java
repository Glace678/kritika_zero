// 【模块职责】无头验证普通副本同关重入与难度切换的运行态重置、扇区代次刷新及 Boss 门禁阻断。
// 【上游入口与下游输出】通过 EmbeddedChannel 驱动真实 StageLifecycleRouter 与 StageSectorRouter；使用独立临时 SQLite 与最小 XML。
// 【线程模型与不变量】主线程在 EmbeddedChannel 事件循环内顺序执行；不触碰正式数据库或外部私有资源目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持 4 组边界用例完整，覆盖低难切高难、踏门阻断、同难起始扇区重入与常规/主城路径。
package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.combat.SkillBlessings;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.StageG12LifecycleBridge;
import org.jfzr.game.DungeonEntry;
import org.jfzr.game.GameContext;
import org.jfzr.game.VerifiedPracticeEntry;
import org.jfzr.protocol.ActorEquipmentStatusSync;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;
import org.jfzr.world.stage.StageWaveRuntime;

public final class StageSameStageReentryRegression {
  private static final String VILLAGE = "Ep01Village01";
  private static final String STAGE = "ReentryStage01";
  private static final String START_SECTOR = "Sector01";
  private static final String BOSS_SECTOR = "Sector02";
  private static final String BOSS_GATE = "WarpGate01";
  private static final int DIFF_NORMAL = 1;
  private static final int DIFF_CHALLENGE = 2;

  private StageSameStageReentryRegression() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path root = Files.createTempDirectory("same-stage-reentry-");
    Path resources = root.resolve("res");
    Path dbPath = root.resolve("test.db");
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext ctx = null;
    Database db = null;
    try {
      writeMinimalResources(resources);
      db = new Database(dbPath.toString(), SoloBalance.VANILLA);
      seedMinimalDb(db);
      ServerConfig config = buildConfig(dbPath, resources.toString());
      NpcClassifier.bindSources(resources.toString(), db);
      WaveSpawner.bindResourceRoot(resources.toString());
      ctx = constructContext(config, db);
      GameHandler handler = new GameHandler(ctx);
      Session session = createSession(ctx, channel);

      verifyLowToHighDifficultyReentryAndBossGateBlock(ctx, handler, session, channel, db);
      verifySameDifficultyStartingSectorReentry(ctx, handler, session, channel);
      verifyNormalRestartAndVillagePaths(ctx, handler, session, channel);
      verifyLoadingGateDiscardedOnReentryAndReturnVillage(ctx, handler, session, channel);
      verifyCombatAndPracticeStateIsolatedOnReentry(ctx, handler, session, channel);
      verifyVillageEntryViaD20FClearsRunIdAndGroundLoot(handler, session, channel, db);
      runDeadHpAndHitsResetScenarios(resources);
      verifyDeathHpResetAndTownSelfHealBoundaries(ctx, handler, session, channel, db);
      verifyReturnVillageFullCleanupAndTutorialGateIsolation(ctx, handler, session, channel, db);
      verifyConsecutiveRestartIsolationAndFirstSectorCombat(ctx, handler, session, channel);
      verifyDuplicateStageLoadedIdempotencyAndLoadRequestGate(ctx, handler, session, channel);
      verifyLoadingPeriodDuplicateD20FBlocked(handler, session, channel, db);
      verifyOutOfOrderFirstRoundLoadGated(ctx, handler, session, channel);
      verifyOutOfOrderSectorChangeLoadGated(ctx, handler, session, channel);
      verifyVillageStageLoadedIdempotency(handler, session, channel);
      verifyReturnVillageGateAndUnifiedExitCleanup(ctx, handler, session, channel, db);
      System.out.println("PASS StageSameStageReentryRegression all 19 scenarios verified");
    } finally {
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
      deleteRecursively(root);
    }
  }

  private static void verifyLowToHighDifficultyReentryAndBossGateBlock(
      GameContext ctx, GameHandler handler, Session session, EmbeddedChannel channel, Database db)
      throws Exception {
    // Enter stage at low difficulty from village first.
    session.villageEntry(true);
    session.currentStage(VILLAGE);
    dispatch(handler, session, channel, startStage(STAGE, DIFF_NORMAL, true, false));
    completeStageLoad(handler, session, channel);
    String lowRunId = session.dungeonRunId();
    require(lowRunId != null && !lowRunId.isBlank(), "initial dungeonRunId missing");
    require(session.dungeonDifficulty() == DIFF_NORMAL, "initial difficulty should be NORMAL");

    // Simulate clearing Sector01 at low difficulty and recording a confirmed transfer + wave binding.
    StageRoom oldRoom = session.stageRoom();
    session.clearedSectors().add(STAGE + "/" + START_SECTOR);
    session.clearedSectors().add(STAGE + "/" + BOSS_SECTOR);
    session.stageRoom().waves().bind(session, ctx.stageInfos().catalog(), System.nanoTime());
    session.pendingSectorName(START_SECTOR);
    session.stageRoom().transfers().begin(
        session, START_SECTOR, BOSS_GATE, new StageInfoDao.Destination(STAGE, START_SECTOR, BOSS_GATE));
    session.pendingSectorTail(null);
    session.pendingSectorName(null);
    session.stageRoom().transfers().tailSent(session);
    session.stageRoom().transfers().actorsLoaded(session);
    require(session.stageRoom().transfers().confirmedTarget(session) != null, "transfer should be confirmed");

    long entriesBefore = countDungeonEntries(db, 1L, STAGE, "CHALLENGE");

    // Scenario 1: In-dungeon same-stage high-difficulty 0xD20F (firstEntry=false, restart=false).
    dispatch(handler, session, channel, startStage(STAGE, DIFF_CHALLENGE, false, false));
    completeStageLoad(handler, session, channel);

    require(session.stageRoom() != oldRoom, "high-diff re-entry must rebuild StageRoom");
    StageCombatState combat = session.stageRoom().combat();
    require(session.clearedSectors().isEmpty(), "clearedSectors must be empty after high-diff re-entry");
    require(session.dungeonRunId() != null && !lowRunId.equals(session.dungeonRunId()),
        "dungeonRunId must change after high-diff re-entry");
    require(session.dungeonDifficulty() == DIFF_CHALLENGE, "dungeonDifficulty must update to CHALLENGE");
    require(combat.sectorEntryGeneration() > 0, "new room entryGeneration must be > 0");
    require(!isSectorCleared(combat), "new room cleared must be false");
    require(!combat.settlementDone(), "new room settlementDone must be false");
    require(session.stageRoom().transfers().confirmedTarget(session) == null,
        "transfer history must be reset");
    require(!session.stageRoom().waves().isBound(session), "wave runtime must be reset");
    require(session.stageRoom().waves().needsClearCheck(session),
        "unbound dungeon room must fail-closed on needsClearCheck");
    require(session.stageRoom().waves().blocksClear(session, Map.of()),
        "unbound dungeon room must fail-closed on blocksClear");
    require(countDungeonEntries(db, 1L, STAGE, "CHALLENGE") == entriesBefore + 1,
        "recordEntry must record high-difficulty re-entry");

    // Scenario 2: Bind new run wave runtime with an active monster and try to warp to Boss sector.
    session.stageRoom().waves().bind(session, ctx.stageInfos().catalog(), System.nanoTime());
    markAliveActor(combat, 9001);
    StageWaveRuntime.Passage passage =
        session.stageRoom().waves().passage(session, combat, STAGE, START_SECTOR);
    require(passage != StageWaveRuntime.Passage.READY,
        "uncleared starting sector must block passage, got " + passage);

    dispatch(handler, session, channel, changeSector(BOSS_GATE));
    require(START_SECTOR.equals(session.combatSector()),
        "player must remain in Sector01 when attempting to skip to Boss");
    require(session.pendingSectorName() == null, "pendingSectorName must remain null when blocked");
    require(session.pendingReopenGate() == null, "pendingReopenGate must not be set for uncleared Boss");
  }

  private static void verifySameDifficultyStartingSectorReentry(
      GameContext ctx, GameHandler handler, Session session, EmbeddedChannel channel)
      throws Exception {
    // Scenario 3: Already in Sector01 with cleared=true and settlementDone=true; re-enter same stage & difficulty.
    StageRoom oldRoom = session.stageRoom();
    StageCombatState oldCombat = oldRoom.combat();
    require(START_SECTOR.equals(session.combatSector()), "precondition: must be in starting sector");
    setSectorCleared(oldCombat, true);
    markSettlementDone(oldCombat, channel);
    session.clearedSectors().add(STAGE + "/" + START_SECTOR);
    require(isSectorCleared(oldCombat), "precondition: cleared should be true");
    require(oldCombat.settlementDone(), "precondition: settlementDone should be true");

    String runBefore = session.dungeonRunId();
    int diffBefore = session.dungeonDifficulty();

    dispatch(handler, session, channel, startStage(STAGE, diffBefore, false, false));
    completeStageLoad(handler, session, channel);

    require(session.stageRoom() != oldRoom, "same-difficulty re-entry must rebuild StageRoom");
    StageCombatState combat = session.stageRoom().combat();
    require(!isSectorCleared(combat), "cleared must be false after same-difficulty re-entry");
    require(!combat.settlementDone(), "settlementDone must be false after same-difficulty re-entry");
    require(combat.sectorEntryGeneration() > 0, "new room entryGeneration must be > 0");
    require(session.clearedSectors().isEmpty(), "clearedSectors must be empty");
    require(session.dungeonRunId() != null && !runBefore.equals(session.dungeonRunId()),
        "dungeonRunId must change on same-difficulty re-entry");

    // Verify new run can bind waves and spawn the first wave cleanly via 0x59CB.
    setField(combat, "playerSerial", session.playerSerial());
    session.stageRoom().waves().bind(session, ctx.stageInfos().catalog(), System.nanoTime());
    require(session.stageRoom().waves().needsClearCheck(session),
        "new run wave runtime must bind cleanly for first wave");
    int spawnedBefore = combat.waveSpawnedCount();
    dispatch(handler, session, channel,
        nativePacket(0x59CB, new PacketWriter().u32(0).u32(0).toByteArray()));
    require(combat.waveSpawnedCount() > spawnedBefore,
        "new run first wave must spawn cleanly after same-difficulty re-entry");
  }

  private static void verifyNormalRestartAndVillagePaths(
      GameContext ctx, GameHandler handler, Session session, EmbeddedChannel channel)
      throws Exception {
    // Scenario 4a: Standard restart=true inside dungeon.
    StageRoom roomBeforeRestart = session.stageRoom();
    session.clearedSectors().add(STAGE + "/" + START_SECTOR);
    String runBeforeRestart = session.dungeonRunId();
    dispatch(handler, session, channel, startStage(STAGE, DIFF_NORMAL, false, true));
    completeStageLoad(handler, session, channel);
    require(session.stageRoom() != roomBeforeRestart, "restart=true must rebuild StageRoom");
    StageCombatState combatAfterRestart = session.stageRoom().combat();
    require(session.clearedSectors().isEmpty(), "restart=true must clear clearedSectors");
    require(!runBeforeRestart.equals(session.dungeonRunId()), "restart=true must rotate dungeonRunId");
    require(combatAfterRestart.sectorEntryGeneration() > 0, "restart=true must initialize new entryGeneration");
    require(!isSectorCleared(combatAfterRestart), "restart=true must reset cleared");
    require(!combatAfterRestart.settlementDone(), "restart=true must reset settlementDone");

    // Scenario 4b: Village -> Village 0xD20F preserves village behavior without dungeon run side effects.
    session.villageEntry(true);
    session.currentStage(VILLAGE);
    session.sectorResetStage(VILLAGE);
    session.dungeonRunId(null);
    StageRoom villageRoom = session.stageRoom();
    long genVillageBefore = villageRoom.combat().sectorEntryGeneration();
    dispatch(handler, session, channel, startStage(VILLAGE, DIFF_NORMAL, false, false));
    completeStageLoad(handler, session, channel);
    require(session.villageEntry(), "village entry must keep villageEntry=true");
    require(session.dungeonRunId() == null, "village re-entry must not assign dungeonRunId");
    require(session.stageRoom() == villageRoom, "same-village re-entry must not rebuild StageRoom");
    require(session.stageRoom().combat().sectorEntryGeneration() == genVillageBefore,
        "same-village re-entry must not force dungeon sector reset");

    // Scenario 4c: Village -> Dungeon firstEntry=true positive path.
    dispatch(handler, session, channel, startStage(STAGE, DIFF_NORMAL, true, false));
    completeStageLoad(handler, session, channel);
    require(session.stageRoom() != villageRoom, "village->dungeon must rebuild StageRoom");
    require(!session.villageEntry(), "village->dungeon must set villageEntry=false");
    require(STAGE.equals(session.currentStage()), "village->dungeon must set currentStage");
    require(START_SECTOR.equals(session.combatSector()), "village->dungeon must enter Sector01");
    require(session.dungeonRunId() != null && !session.dungeonRunId().isBlank(),
        "village->dungeon must assign dungeonRunId");
    require(session.stageRoom().combat().sectorEntryGeneration() > 0,
        "village->dungeon must initialize new entryGeneration");
  }

  private static void verifyLoadingGateDiscardedOnReentryAndReturnVillage(
      GameContext ctx, GameHandler handler, Session session, EmbeddedChannel channel) {
    // Scenario 5a: Open LoadingGate with suspended 0xF704 frame, then 0xD20F restart.
    require(session.gate().open("test-sector"), "LoadingGate must open");
    require(session.gate().intercept(0xF704, new byte[] {1, 2, 3, 4}), "0xF704 must be intercepted");
    dispatch(handler, session, channel, startStage(STAGE, DIFF_NORMAL, false, true));
    require(!session.gate().isOpen(), "0xD20F restart must discard LoadingGate");
    List<Integer> restartLoadOps = dispatchAndCollectOpcodes(handler, session, channel, new Packet(0xFE97, new byte[0]));
    restartLoadOps.addAll(dispatchAndCollectOpcodes(handler, session, channel, new Packet(0x9033, new byte[0])));
    require(!restartLoadOps.contains(0xF704), "0xD20F restart must not replay gated 0xF704: " + restartLoadOps);
    session.stageRoom().waves().bind(session, ctx.stageInfos().catalog(), System.nanoTime());
    StageWaveRuntime.Passage passageAfterRestart =
        session.stageRoom().waves().passage(session, session.stageRoom().combat(), STAGE, START_SECTOR);
    require(passageAfterRestart != StageWaveRuntime.Passage.LOAD_IN_PROGRESS,
        "new run passage must not report LOAD_IN_PROGRESS after restart");

    // Scenario 5b: Open LoadingGate with suspended 0xF704 frame, then 0xD20F difficulty switch.
    require(session.gate().open("test-sector-diff"), "LoadingGate must open before diff switch");
    require(session.gate().intercept(0xF704, new byte[] {5, 6, 7, 8}), "0xF704 must be intercepted");
    dispatch(handler, session, channel, startStage(STAGE, DIFF_CHALLENGE, false, false));
    require(!session.gate().isOpen(), "0xD20F difficulty switch must discard LoadingGate");
    List<Integer> diffLoadOps = dispatchAndCollectOpcodes(handler, session, channel, new Packet(0xFE97, new byte[0]));
    diffLoadOps.addAll(dispatchAndCollectOpcodes(handler, session, channel, new Packet(0x9033, new byte[0])));
    require(!diffLoadOps.contains(0xF704), "0xD20F difficulty switch must not replay gated 0xF704: " + diffLoadOps);

    // Scenario 5c: Open LoadingGate with suspended 0xF704 frame, then 0x943F ReturnVillage must be rejected.
    require(session.gate().open("test-sector-return"), "LoadingGate must open before return village");
    require(session.gate().intercept(0xF704, new byte[] {9, 10, 11, 12}), "0xF704 must be intercepted");
    List<Integer> blockedReturnOps =
        dispatchAndCollectOpcodes(handler, session, channel, new Packet(0x943F, new byte[0]));
    require(blockedReturnOps.contains(3695) && !blockedReturnOps.contains(0x2B67),
        "0x943F during open LoadingGate must reject with 3695 and no 0x2B67: " + blockedReturnOps);
    require(session.gate().isOpen(), "rejected 0x943F must keep LoadingGate open");
    require(!session.villageEntry(), "rejected 0x943F must keep session in dungeon");
    session.gate().discard("cleanup-before-legal-return");
    List<Integer> legalReturnOps =
        dispatchAndCollectOpcodes(handler, session, channel, new Packet(0x943F, new byte[0]));
    require(legalReturnOps.contains(0x2B67), "legal 0x943F after gate closed must emit 0x2B67: " + legalReturnOps);
    require(session.gate().isOpen(), "legal 0x943F must open LoadingGate for village transition");
    List<Integer> returnLoadOps = dispatchAndCollectOpcodes(handler, session, channel, new Packet(0xFE97, new byte[0]));
    returnLoadOps.addAll(dispatchAndCollectOpcodes(handler, session, channel, new Packet(0x9033, new byte[0])));
    require(!session.gate().isOpen(), "0xFE97/0x9033 must close LoadingGate after legal 0x943F");
    require(!returnLoadOps.contains(0xF704), "0x943F return village must not replay stale 0xF704: " + returnLoadOps);
  }

  private static void verifyCombatAndPracticeStateIsolatedOnReentry(
      GameContext ctx, GameHandler handler, Session session, EmbeddedChannel channel)
      throws Exception {
    // Enter dungeon freshly first.
    dispatch(handler, session, channel, startStage(STAGE, DIFF_NORMAL, true, false));
    completeStageLoad(handler, session, channel);
    StageRoom oldRoom = session.stageRoom();
    SkillBlessings oldBlessings = populateDirtyRoomState(oldRoom, session);

    // Scenario 6a: Same-stage restart must isolate combat and practice state.
    dispatch(handler, session, channel, startStage(STAGE, DIFF_NORMAL, false, true));
    completeStageLoad(handler, session, channel);
    assertCleanRoomState(session, oldRoom, oldBlessings, "restart=true");

    // Scenario 6b: Difficulty switch must also isolate combat and practice state and allow 0x59CB wave spawn.
    StageRoom roomBeforeDiff = session.stageRoom();
    SkillBlessings blessingsBeforeDiff = populateDirtyRoomState(roomBeforeDiff, session);
    dispatch(handler, session, channel, startStage(STAGE, DIFF_CHALLENGE, false, false));
    completeStageLoad(handler, session, channel);
    assertCleanRoomState(session, roomBeforeDiff, blessingsBeforeDiff, "difficulty switch");

    StageCombatState freshCombat = session.stageRoom().combat();
    setField(freshCombat, "playerSerial", session.playerSerial());
    session.stageRoom().waves().bind(session, ctx.stageInfos().catalog(), System.nanoTime());
    int spawnedBefore = freshCombat.waveSpawnedCount();
    dispatch(handler, session, channel,
        nativePacket(0x59CB, new PacketWriter().u32(0).u32(0).toByteArray()));
    require(freshCombat.waveSpawnedCount() > spawnedBefore,
        "0x59CB first wave must spawn cleanly after combat/practice isolation");
  }

  private static void verifyVillageEntryViaD20FClearsRunIdAndGroundLoot(
      GameHandler handler, Session session, EmbeddedChannel channel, Database db)
      throws Exception {
    // Scenario 7: Session carrying non-null dungeonRunId & ground loot enters village via 0xD20F (targetVillage=true, reset=true).
    String previousRunId = session.dungeonRunId();
    require(previousRunId != null && !previousRunId.isBlank(), "precondition: active dungeonRunId required");
    require(session.dungeonRunStartedAtMillis() > 0L, "precondition: dungeonRunStartedAtMillis > 0");
    session.villageEntry(true);
    try (Connection c = db.open();
        var ps = c.prepareStatement(
            "INSERT INTO monster_ground_loot(character_id,run_id,sector_id,npc_serial,ordinal,"
                + "item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,state) "
                + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
      ps.setLong(1, 1L);
      ps.setString(2, previousRunId);
      ps.setString(3, START_SECTOR);
      ps.setInt(4, 9101);
      ps.setInt(5, 0);
      ps.setString(6, "TestItem");
      ps.setInt(7, 1);
      ps.setLong(8, 0L);
      ps.setString(9, "NORMAL");
      ps.setString(10, "");
      ps.setFloat(11, 1.0F);
      ps.setFloat(12, 0.0F);
      ps.setFloat(13, 1.0F);
      ps.setInt(14, 0);
      ps.setString(15, "GROUND");
      ps.executeUpdate();
    }
    require(countGroundLootRows(db, 1L, previousRunId) == 1L, "precondition: 1 ground loot row seeded");

    dispatch(handler, session, channel, startStage(VILLAGE, DIFF_NORMAL, false, false));
    completeStageLoad(handler, session, channel);

    require(session.villageEntry(), "0xD20F village entry must set villageEntry=true");
    require(session.dungeonRunId() == null, "0xD20F village entry must clear dungeonRunId to null");
    require(session.dungeonRunStartedAtMillis() == 0L,
        "0xD20F village entry must clear dungeonRunStartedAtMillis to 0L");
    require(countGroundLootRows(db, 1L, previousRunId) == 0L,
        "0xD20F village entry must purge monster_ground_loot for previousRunId");
  }

  private static void runDeadHpAndHitsResetScenarios(Path resources) throws Exception {
    Path dbPath = resources.getParent().resolve("dead-hp-reset.db");
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext ctx = null;
    Database db = null;
    try {
      db = new Database(dbPath.toString(), SoloBalance.VANILLA);
      seedMinimalDb(db);
      seedStatusSyncTables(db, resources.toString());
      ServerConfig config = buildConfig(dbPath, resources.toString());
      ctx = constructContext(config, db);
      GameHandler handler = new GameHandler(ctx);
      Session session = createSession(ctx, channel);
      verifyDeadHpAndHitsResetOnRestart(handler, session, channel);
      verifyDeadHpAndHitsResetOnReturnVillage(handler, session, channel);
      verifyRejectedReturnVillagePreservesDeadHpAndHits(handler, session, channel, db);
    } finally {
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
    }
  }

  private static void seedStatusSyncTables(Database db, String resourceRoot) throws Exception {
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("DROP TABLE IF EXISTS character_equipment");
      s.execute("CREATE TABLE character_equipment(character_id INTEGER, slot TEXT, equip_id INTEGER, instance_id INTEGER, PRIMARY KEY(character_id, slot))");
      s.execute("DROP TABLE IF EXISTS ClassInfo");
      s.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, Scale TEXT, BaseStatusId TEXT, ActionListId TEXT, StageDefaultActionId TEXT, VillageDefaultActionId TEXT, DefaultCustomizing_SelectedSkinColorIndex INTEGER DEFAULT 0, DefaultQuest TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Skill(row_id INTEGER PRIMARY KEY, Id TEXT, IsCatalapisSkill TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT, SkillDetailInfo_MinLevelToLearn TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT PRIMARY KEY, enabled INTEGER DEFAULT 1)");
      s.execute("CREATE TABLE IF NOT EXISTS promotion_trial_mentor(stage_id TEXT, npc_id TEXT, trainer_id TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS equipment_slot_map(slot TEXT PRIMARY KEY, equip_tab TEXT, tab_index INTEGER, slot_index INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS class_actor_status_default(class_id TEXT, status_key TEXT, status_type TEXT, value TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER, equipped INTEGER, item_row_id INTEGER, item_serial INTEGER, item_serial_hi INTEGER, grade INTEGER, durability INTEGER, stack_count INTEGER, enhance_level INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER, item_def_id TEXT, item_level INTEGER, grade INTEGER, attack_power INTEGER, src_file TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER, panel_attack_power INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, EquipInfo_BaseStatusId TEXT, EquipInfo_MaxDurability TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT, value TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER, required_rating REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(status_key TEXT, status_value REAL, vip_step TEXT, step_level INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER, min_point INTEGER, tier TEXT, sub INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS vip_scene_step_enum(tier TEXT PRIMARY KEY, wire_value INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER, membership_expire INTEGER, vip_point INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS p3_guild_rule(id INTEGER PRIMARY KEY, fatigue INTEGER, sp INTEGER, skill TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS p3_guild_level(level INTEGER PRIMARY KEY, threshold INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS p3_guild_xp(gid INTEGER PRIMARY KEY, xp INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY, value TEXT, source TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT, guild_id TEXT, promotion TEXT, master_character_id INTEGER, capacity INTEGER, level INTEGER DEFAULT 1, exp INTEGER DEFAULT 0, hidden INTEGER DEFAULT 0, novice INTEGER DEFAULT 0, notice_title TEXT, notice_content TEXT, notice_time TEXT, notice_writer TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER, grade TEXT, title TEXT, memo TEXT, joined_at INTEGER, contribution INTEGER DEFAULT 0, attendance_day TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY KEY, state TEXT, updated_at INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER, source TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS vip_fatigue_rule(vip_step TEXT, step_level INTEGER, bonus INTEGER, source TEXT, PRIMARY KEY(vip_step, step_level))");
      s.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT, base_spent INTEGER DEFAULT 0, membership_spent INTEGER DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(row_id INTEGER PRIMARY KEY, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_index INTEGER PRIMARY KEY, tab_name TEXT, base_slots INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER DEFAULT 0, updated_at TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS tutorial_progress_marker(tutorial_id TEXT PRIMARY KEY, enabled INTEGER DEFAULT 1)");
      s.execute("CREATE TABLE IF NOT EXISTS character_tutorial_state(character_id INTEGER, tutorial_id TEXT, PRIMARY KEY(character_id, tutorial_id))");
      s.execute("CREATE TABLE IF NOT EXISTS ui_tutorial_notice_policy(tutorial_id TEXT PRIMARY KEY, suppress_notice INTEGER DEFAULT 0)");
      s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('promotion.skill_tab_index','0')");
      s.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1','(1,1,1)','','WARRIOR_ACTION','Stand','Stand',0,'')");
      s.execute("INSERT OR IGNORE INTO stage_combat_power_critical_requirement VALUES(10,100.0)");
      s.execute("INSERT OR IGNORE INTO stage_combat_power_setting VALUES('percent','100'),('attack_factor','1'),('primary_step','1'),('primary_step_bonus','0'),('primary_linear','0'),('critical_BaseProbability','0'),('critical_DeltaPerValueDiff','0'),('critical_Min','0'),('critical_Max','1')");
      s.execute("INSERT OR IGNORE INTO guild_rule VALUES('novice_leave_level','1','test'),('novice_join_level','1','test')");
      s.execute("INSERT OR IGNORE INTO character_novice_guild VALUES(1,'LEFT',0)");
      s.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1,100)");
      s.execute("INSERT OR IGNORE INTO vip_scene_step_enum VALUES('NONE',0),('BRONZE',0),('',0)");
      s.execute("INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES(1,1,32,0,'GeneralInfo_CN.xml')");
      s.execute("INSERT OR IGNORE INTO character_progression(character_id,skill_points) VALUES(1,0)");
      s.execute("DROP TABLE IF EXISTS role_protocol_scene_rule");
    }
    org.jfzr.data.RoleProtocolMigration.apply(db, resourceRoot);
  }

  private static void verifyDeadHpAndHitsResetOnRestart(
      GameHandler handler, Session session, EmbeddedChannel channel) {
    // 场景 A（死亡重开恢复）：进本后模拟死亡，重开 0xD20F 先归位 -1.0 / 0，装备状态同步后回填 MaxHp。
    dispatch(handler, session, channel, startStage(STAGE, DIFF_NORMAL, true, false));
    completeStageLoad(handler, session, channel);
    require(!session.villageEntry(), "场景 A 前置：需处于副本态");
    session.combatPlayerHp(0.0);
    session.combatHits(5);

    dispatch(handler, session, channel, startStage(STAGE, DIFF_NORMAL, false, true));
    require(session.combatPlayerHp() == -1.0,
        "场景 A：0xD20F 重开后 combatPlayerHp 应重置为 -1.0，实际=" + session.combatPlayerHp());
    require(session.combatHits() == 0,
        "场景 A：0xD20F 重开后 combatHits 应归零，实际=" + session.combatHits());

    dispatch(handler, session, channel, new Packet(0xFE97, new byte[0]));
    Double maxHp = session.actorStatusValues().get("MaxHp");
    require(maxHp != null && maxHp > 0.0,
        "场景 A：装备状态同步后应发布有效 MaxHp，实际=" + maxHp);
    require(Double.compare(session.combatPlayerHp(), maxHp) == 0,
        "场景 A：装备状态同步后 combatPlayerHp 应回填为 MaxHp=" + maxHp + "，实际=" + session.combatPlayerHp());
  }

  private static void verifyDeadHpAndHitsResetOnReturnVillage(
      GameHandler handler, Session session, EmbeddedChannel channel) {
    // 场景 B（死亡回城恢复）：进本后模拟死亡，发送合法 0x943F 回城并入城同步，血量先归位 -1.0 再回填 MaxHp。
    dispatch(handler, session, channel, startStage(STAGE, DIFF_NORMAL, true, false));
    require(!session.villageEntry() && session.dungeonRunId() != null, "场景 B 前置：需处于活跃副本态");
    session.combatPlayerHp(0.0);
    session.combatHits(3);

    List<Integer> returnOps = dispatchAndCollectOpcodes(handler, session, channel, new Packet(0x943F, new byte[0]));
    require(returnOps.contains(0x2B67), "场景 B：合法回城应下发 0x2B67，实际=" + returnOps);
    require(session.villageEntry(), "场景 B：回城成功后 villageEntry 应为 true");
    require(session.dungeonRunId() == null, "场景 B：回城成功后 dungeonRunId 应为 null");
    require(session.combatPlayerHp() == -1.0,
        "场景 B：回城成功后 combatPlayerHp 应重置为 -1.0，实际=" + session.combatPlayerHp());
    require(session.combatHits() == 0,
        "场景 B：回城成功后 combatHits 应归零，实际=" + session.combatHits());

    dispatch(handler, session, channel, new Packet(0xFE97, new byte[0]));
    Double maxHp = session.actorStatusValues().get("MaxHp");
    require(maxHp != null && maxHp > 0.0,
        "场景 B：入城装备状态同步后应发布有效 MaxHp，实际=" + maxHp);
    require(Double.compare(session.combatPlayerHp(), maxHp) == 0,
        "场景 B：入城装备状态同步后 combatPlayerHp 应回填为 MaxHp=" + maxHp + "，实际=" + session.combatPlayerHp());
  }

  private static void verifyRejectedReturnVillagePreservesDeadHpAndHits(
      GameHandler handler, Session session, EmbeddedChannel channel, Database db) throws Exception {
    // 场景 C（被拒回城不白嫖复活）：未完成教程关时死亡尝试 0x943F 回城，回城被拒且血量与连击保持不变。
    dispatch(handler, session, channel, startStage(STAGE, DIFF_NORMAL, true, false));
    completeStageLoad(handler, session, channel);
    require(!session.villageEntry(), "场景 C 前置：需处于副本态");
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("UPDATE character_progress SET tutorial_done=0, tutorial_stage='" + STAGE + "' WHERE character_id=1");
    }
    try {
      session.combatPlayerHp(0.0);
      session.combatHits(4);
      List<Integer> ops = dispatchAndCollectOpcodes(handler, session, channel, new Packet(0x943F, new byte[0]));
      require(!ops.contains(0x2B67), "场景 C：被教程门禁拒绝时不应下发 0x2B67，实际=" + ops);
      require(ops.contains(3695), "场景 C：被教程门禁拒绝时应下发拒绝提示帧 3695，实际=" + ops);
      require(!session.villageEntry(), "场景 C：被拒回城后应仍处于非城镇态");
      require(session.combatPlayerHp() == 0.0,
          "场景 C：被拒回城后 combatPlayerHp 应保持 0.0，实际=" + session.combatPlayerHp());
      require(session.combatHits() == 4,
          "场景 C：被拒回城后 combatHits 应保持 4，实际=" + session.combatHits());
    } finally {
      try (Connection c = db.open(); Statement s = c.createStatement()) {
        s.execute("UPDATE character_progress SET tutorial_done=1, tutorial_stage=NULL WHERE character_id=1");
      }
    }
  }

  private static void verifyDeathHpResetAndTownSelfHealBoundaries(
      GameContext ctx, GameHandler handler, Session session, EmbeddedChannel channel, Database db)
      throws Exception {
    session.equipmentSnapshot(new EquipmentSnapshot(1L, List.of(), "rev-death-hp-test"));

    // Enter dungeon first and simulate player death (combatPlayerHp == 0.0, combatHits > 0).
    dispatch(handler, session, channel, startStage(STAGE, DIFF_NORMAL, true, false));
    completeStageLoad(handler, session, channel);
    require(!session.villageEntry(), "precondition: must be in dungeon");
    session.combatPlayerHp(0.0);
    session.combatHits(17);

    // Scenario 8a: In-dungeon 0.0 HP must NOT be healed to MaxHp by ActorEquipmentStatusSync.publish.
    session.actorStatusPublishedRevision(null);
    ActorEquipmentStatusSync.publish(ctx, session);
    Double expectedMaxHp = session.actorStatusValues().get("MaxHp");
    require(expectedMaxHp != null && Double.isFinite(expectedMaxHp) && expectedMaxHp > 0.0,
        "ActorEquipmentStatusSync.publish must compute positive MaxHp, got " + expectedMaxHp);
    require(session.combatPlayerHp() == 0.0,
        "in-dungeon 0.0 HP must remain 0.0 after ActorEquipmentStatusSync.publish, got "
            + session.combatPlayerHp());

    // Scenario 8b: Death restart (0xD20F restart=true) resets HP to -1.0 & hits to 0, then publish refills MaxHp.
    dispatch(handler, session, channel, startStage(STAGE, DIFF_NORMAL, false, true));
    completeStageLoad(handler, session, channel);
    require(session.combatPlayerHp() == -1.0,
        "death restart must reset combatPlayerHp to -1.0, got " + session.combatPlayerHp());
    require(session.combatHits() == 0,
        "death restart must reset combatHits to 0, got " + session.combatHits());
    session.actorStatusPublishedRevision(null);
    ActorEquipmentStatusSync.publish(ctx, session);
    require(session.combatPlayerHp() == expectedMaxHp,
        "publish after death restart must refill MaxHp=" + expectedMaxHp + ", got " + session.combatPlayerHp());

    // Scenario 8c: Rejected ReturnVillage (0x943F) must preserve 0.0 HP and combatHits.
    session.combatPlayerHp(0.0);
    session.combatHits(13);
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("UPDATE character_progress SET tutorial_done=0, tutorial_stage='" + STAGE + "' WHERE character_id=1");
    }
    try {
      List<Integer> rejectedOps =
          dispatchAndCollectOpcodes(handler, session, channel, new Packet(0x943F, new byte[0]));
      require(rejectedOps.contains(3695), "rejected ReturnVillage must emit notice 3695: " + rejectedOps);
      require(!rejectedOps.contains(11111), "rejected ReturnVillage must not emit 0x2B67 ack: " + rejectedOps);
      require(!session.villageEntry(), "rejected ReturnVillage must keep villageEntry=false");
      require(session.combatPlayerHp() == 0.0,
          "rejected ReturnVillage must keep combatPlayerHp=0.0, got " + session.combatPlayerHp());
      require(session.combatHits() == 13,
          "rejected ReturnVillage must keep combatHits=13, got " + session.combatHits());
    } finally {
      try (Connection c = db.open(); Statement s = c.createStatement()) {
        s.execute("UPDATE character_progress SET tutorial_done=1, tutorial_stage=NULL WHERE character_id=1");
      }
    }

    // Scenario 8d: Allowed ReturnVillage (0x943F) resets HP to -1.0 & hits to 0; legacy village 0.0 HP self-heals.
    List<Integer> allowedOps =
        dispatchAndCollectOpcodes(handler, session, channel, new Packet(0x943F, new byte[0]));
    require(allowedOps.contains(11111), "allowed ReturnVillage must emit 0x2B67 ack: " + allowedOps);
    require(session.villageEntry(), "allowed ReturnVillage must set villageEntry=true");
    require(session.combatPlayerHp() == -1.0,
        "allowed ReturnVillage must reset combatPlayerHp to -1.0, got " + session.combatPlayerHp());
    require(session.combatHits() == 0,
        "allowed ReturnVillage must reset combatHits to 0, got " + session.combatHits());
    session.actorStatusPublishedRevision(null);
    ActorEquipmentStatusSync.publish(ctx, session);
    require(session.combatPlayerHp() == expectedMaxHp,
        "publish after death return-village must refill MaxHp=" + expectedMaxHp + ", got " + session.combatPlayerHp());

    session.combatPlayerHp(0.0);
    session.actorStatusPublishedRevision(null);
    ActorEquipmentStatusSync.publish(ctx, session);
    require(session.combatPlayerHp() == expectedMaxHp,
        "village 0.0 HP must self-heal to MaxHp=" + expectedMaxHp + ", got " + session.combatPlayerHp());
    completeStageLoad(handler, session, channel);
  }

  private static void verifyReturnVillageFullCleanupAndTutorialGateIsolation(
      GameContext ctx, GameHandler handler, Session session, EmbeddedChannel channel, Database db)
      throws Exception {
    // 场景 A：构造 7 项会话进度脏状态、RECEIPTS、StageWarpPresence 与挂起 deferEntryTail 定时器后验证回城全量清理。
    session.villageEntry(true);
    session.currentStage(VILLAGE);
    dispatch(handler, session, channel, startStage(STAGE, DIFF_NORMAL, true, false));
    completeStageLoad(handler, session, channel);
    require(!session.villageEntry() && session.dungeonRunId() != null, "precondition: in dungeon");

    StageRoom dirtyRoom = session.stageRoom();
    AtomicBoolean staleTimerFired = new AtomicBoolean(false);
    channel.eventLoop().execute(() ->
        dirtyRoom.transfers().deferEntryTail(session, 500L, () -> staleTimerFired.set(true)));
    channel.runPendingTasks();

    session.monsterDeathOpenedDoor(true);
    session.pendingSpawnBodies(List.of(new byte[] {1, 2, 3}));
    session.loadRound(2);
    session.tutorialASent(true);
    session.round1TailSent(true);
    session.postEnterSent(true);
    session.nextStageEntry(true);

    boolean storedWarp = StageWarpPresence.store(
        db, session, new StageSectorRouter.WarpGateState(
            session.characterId(), STAGE, START_SECTOR, BOSS_GATE, true, "FX_WARP", 1000L));
    require(storedWarp, "precondition: warp presence stored");
    require(StageWarpPresence.active(session.characterId(), STAGE, START_SECTOR) != null,
        "precondition: warp presence active");
    require(hasReceipt(session), "precondition: DungeonEntry.RECEIPTS populated");

    // 先验证被教程门禁拒绝的 0x943F 不会误清任何副本状态。
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("UPDATE ClassInfo SET DefaultStage='" + STAGE + "' WHERE ClassType='1'");
      s.execute("CREATE TABLE IF NOT EXISTS tutorial_progress_marker(tutorial_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1)");
      s.execute("INSERT OR REPLACE INTO tutorial_progress_marker(tutorial_id, enabled) VALUES('" + STAGE + "', 1)");
      s.execute("CREATE TABLE IF NOT EXISTS character_tutorial_state(character_id INTEGER NOT NULL, tutorial_id TEXT NOT NULL, PRIMARY KEY(character_id, tutorial_id))");
      s.execute("CREATE TABLE IF NOT EXISTS character_stage_clear(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, next_difficulty TEXT, PRIMARY KEY(character_id, run_id))");
      s.execute("UPDATE character_progress SET tutorial_done=0 WHERE character_id=1");
    }
    dispatch(handler, session, channel, new Packet(0x943F, new byte[0]));
    require(!session.villageEntry() && session.stageRoom() == dirtyRoom,
        "rejected 0x943F must keep session in dungeon room");
    require(session.monsterDeathOpenedDoor() && session.pendingSpawnBodies() != null
        && session.loadRound() == 2 && session.tutorialASent()
        && session.round1TailSent() && session.postEnterSent() && session.nextStageEntry(),
        "rejected 0x943F must not clear any of the 7 progress fields");
    require(hasReceipt(session), "rejected 0x943F must not clear DungeonEntry.RECEIPTS");
    require(StageWarpPresence.active(session.characterId(), STAGE, START_SECTOR) != null,
        "rejected 0x943F must not clear StageWarpPresence");

    // 恢复教程完成态后发送合法 0x943F 回城。
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("UPDATE character_progress SET tutorial_done=1 WHERE character_id=1");
    }
    dispatch(handler, session, channel, new Packet(0x943F, new byte[0]));
    require(session.villageEntry() && session.dungeonRunId() == null,
        "legal 0x943F must return to village and clear dungeonRunId");
    require(!session.monsterDeathOpenedDoor(), "0x943F must reset monsterDeathOpenedDoor");
    require(session.pendingSpawnBodies() == null, "0x943F must clear pendingSpawnBodies");
    require(session.loadRound() == 0, "0x943F must reset loadRound");
    require(!session.tutorialASent(), "0x943F must reset tutorialASent");
    require(!session.round1TailSent(), "0x943F must reset round1TailSent");
    require(!session.postEnterSent(), "0x943F must reset postEnterSent");
    require(!session.nextStageEntry(), "0x943F must reset nextStageEntry");
    require(!hasReceipt(session), "0x943F must clear DungeonEntry.RECEIPTS");
    require(StageWarpPresence.active(session.characterId(), STAGE, START_SECTOR) == null,
        "0x943F must clear active StageWarpPresence");
    require(countWarpPresenceRows(db, session.characterId()) == 0L,
        "0x943F must clear persisted character_location_effect_state rows");

    channel.advanceTimeBy(1, TimeUnit.SECONDS);
    channel.runScheduledPendingTasks();
    require(!staleTimerFired.get(), "0x943F must cancel old StageRoom pending deferEntryTail timer");
    completeStageLoad(handler, session, channel);
  }

  private static void verifyConsecutiveRestartIsolationAndFirstSectorCombat(
      GameContext ctx, GameHandler handler, Session session, EmbeddedChannel channel)
      throws Exception {
    // 场景 B：连续触发同关重开 0xD20F，验证 runId 刷新、旧房间波次与定时器隔离、首扇区加载正常进入战斗。
    session.villageEntry(true);
    session.currentStage(VILLAGE);
    dispatch(handler, session, channel, startStage(STAGE, DIFF_NORMAL, true, false));
    String run1 = session.dungeonRunId();
    StageRoom room1 = session.stageRoom();
    AtomicBoolean room1TimerFired = new AtomicBoolean(false);
    channel.eventLoop().execute(() ->
        room1.transfers().deferEntryTail(session, 500L, () -> room1TimerFired.set(true)));
    channel.runPendingTasks();
    session.monsterDeathOpenedDoor(true);
    session.pendingSpawnBodies(List.of(new byte[] {9, 9}));

    StageLifecycleRouter.clearEntryInProgress(session);
    dispatch(handler, session, channel, startStage(STAGE, DIFF_NORMAL, false, true));
    String run2 = session.dungeonRunId();
    StageRoom room2 = session.stageRoom();
    require(run2 != null && !run1.equals(run2) && room2 != room1,
        "first 0xD20F restart must rotate runId and StageRoom");
    require(!session.monsterDeathOpenedDoor() && session.pendingSpawnBodies() == null,
        "first 0xD20F restart must clear monsterDeathOpenedDoor and pendingSpawnBodies");

    AtomicBoolean room2TimerFired = new AtomicBoolean(false);
    channel.eventLoop().execute(() ->
        room2.transfers().deferEntryTail(session, 500L, () -> room2TimerFired.set(true)));
    channel.runPendingTasks();
    StageLifecycleRouter.clearEntryInProgress(session);
    dispatch(handler, session, channel, startStage(STAGE, DIFF_NORMAL, false, true));
    String run3 = session.dungeonRunId();
    StageRoom room3 = session.stageRoom();
    require(run3 != null && !run2.equals(run3) && room3 != room2,
        "second consecutive 0xD20F restart must rotate runId and StageRoom");

    channel.advanceTimeBy(1, TimeUnit.SECONDS);
    channel.runScheduledPendingTasks();
    require(!room1TimerFired.get() && !room2TimerFired.get(),
        "consecutive 0xD20F restarts must isolate old room pending timers");

    // 验证重开后首扇区加载（0xFE97 + 0x9033）与首波刷怪（0x59CB）完全正常。
    dispatch(handler, session, channel, new Packet(0xFE97, new byte[0]));
    dispatch(handler, session, channel, new Packet(0x9033, new byte[0]));
    channel.advanceTimeBy(100, TimeUnit.MILLISECONDS);
    List<Integer> loadOps = drainScheduledOpcodes(channel);
    require(countOpcode(loadOps, 0x15F7) == 1,
        "first sector after consecutive restart must emit 0x15F7 once, got " + loadOps);

    StageCombatState combat = session.stageRoom().combat();
    setField(combat, "playerSerial", session.playerSerial());
    session.stageRoom().waves().bind(session, ctx.stageInfos().catalog(), System.nanoTime());
    int spawnedBefore = combat.waveSpawnedCount();
    dispatch(handler, session, channel,
        nativePacket(0x59CB, new PacketWriter().u32(0).u32(0).toByteArray()));
    require(combat.waveSpawnedCount() > spawnedBefore,
        "first sector after consecutive restart must spawn first wave cleanly");
  }

  private static void verifyDuplicateStageLoadedIdempotencyAndLoadRequestGate(
      GameContext ctx, GameHandler handler, Session session, EmbeddedChannel channel)
      throws Exception {
    // 场景 C：同扇区重复 0x9033/0x8D5C 仅发 1 次 0x15F7；切扇区代次递增后正常放行；非预期 0xFE97 不提前关闭 LoadingGate。
    session.villageEntry(true);
    session.currentStage(VILLAGE);
    dispatch(handler, session, channel, startStage(STAGE, DIFF_NORMAL, true, false));
    dispatch(handler, session, channel, new Packet(0xFE97, new byte[0]));
    require(session.loadRound() == 1, "precondition: loadRound should be 1 after first 0xFE97");

    // 在无待发尾帧且非首轮加载时打开 LoadingGate，发送多余 0xFE97，断言 LoadingGate 不被提前关闭。
    require(session.gate().open("guard-extra-fe97"), "precondition: LoadingGate must open");
    dispatch(handler, session, channel, new Packet(0xFE97, new byte[0]));
    require(session.gate().isOpen(),
        "unexpected 0xFE97 without pending tail must not prematurely close LoadingGate");

    // 同扇区连续发送两次 0x9033 与一次 0x8D5C，断言仅发出 1 次 0x15F7 AllLoadEnd。
    dispatch(handler, session, channel, new Packet(0x9033, new byte[0]));
    require(!session.gate().isOpen(), "first valid 0x9033 should close LoadingGate");
    channel.advanceTimeBy(100, TimeUnit.MILLISECONDS);
    List<Integer> firstSectorOps = drainScheduledOpcodes(channel);
    require(countOpcode(firstSectorOps, 0x15F7) == 1,
        "first 0x9033 must emit 0x15F7 once, got " + firstSectorOps);

    require(session.gate().open("guard-dup-9033"), "precondition: open gate before duplicate 0x9033");
    dispatch(handler, session, channel, new Packet(0x9033, new byte[0]));
    dispatch(handler, session, channel, new Packet(0x8D5C, new byte[0]));
    channel.advanceTimeBy(100, TimeUnit.MILLISECONDS);
    List<Integer> dupSectorOps = drainScheduledOpcodes(channel);
    require(countOpcode(dupSectorOps, 0x15F7) == 0,
        "duplicate 0x9033/0x8D5C in same sector generation must not re-emit 0x15F7, got " + dupSectorOps);
    require(session.gate().isOpen(),
        "duplicate 0x9033/0x8D5C must skip redundant gate().close()");
    session.gate().discard("cleanup before sector change");

    // 切入下一扇区（sectorEntryGeneration 递增）后发送 0x9033，正常放行 1 次 0x15F7。
    long genBefore = session.stageRoom().combat().sectorEntryGeneration();
    session.stageRoom().combat().enterSectorAfterGate(session, BOSS_SECTOR);
    require(session.stageRoom().combat().sectorEntryGeneration() > genBefore,
        "sectorEntryGeneration must increment on sector transition");
    dispatch(handler, session, channel, new Packet(0x9033, new byte[0]));
    channel.advanceTimeBy(100, TimeUnit.MILLISECONDS);
    List<Integer> nextSectorOps = drainScheduledOpcodes(channel);
    require(countOpcode(nextSectorOps, 0x15F7) == 1,
        "new sector generation 0x9033 must emit 0x15F7 once, got " + nextSectorOps);
  }

  private static boolean hasReceipt(Session session) throws Exception {
    Field receiptsField = DungeonEntry.class.getDeclaredField("RECEIPTS");
    receiptsField.setAccessible(true);
    Map<?, ?> receipts = (Map<?, ?>) receiptsField.get(null);
    return receipts.containsKey(session);
  }

  private static long countWarpPresenceRows(Database db, long charId) throws Exception {
    try (Connection c = db.open();
        var ps = c.prepareStatement(
            "SELECT count(*) FROM character_location_effect_state WHERE character_id=?")) {
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static List<Integer> drainScheduledOpcodes(EmbeddedChannel channel) {
    channel.runScheduledPendingTasks();
    channel.runPendingTasks();
    List<Integer> opcodes = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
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
    }
    return opcodes;
  }

  private static int countOpcode(List<Integer> opcodes, int target) {
    int count = 0;
    for (int op : opcodes) {
      if (op == target) {
        count++;
      }
    }
    return count;
  }

  private static void verifyLoadingPeriodDuplicateD20FBlocked(
      GameHandler handler, Session session, EmbeddedChannel channel, Database db) throws Exception {
    // Scenario 8: Duplicate 0xD20F (normal entry and restart=true) before 0xFE97/0x9033 must be rejected with 1293.
    session.villageEntry(true);
    session.currentStage(VILLAGE);
    long entriesBefore = countDungeonEntries(db, 1L, STAGE, "NORMAL");
    long fatigueBefore = readFatigueSpent(db, 1L);

    List<Integer> firstOps =
        dispatchAndCollectOpcodes(handler, session, channel, startStage(STAGE, DIFF_NORMAL, true, false));
    require(!firstOps.contains(1293), "first 0xD20F must not be rejected: " + firstOps);
    StageRoom firstRoom = session.stageRoom();
    String firstRunId = session.dungeonRunId();
    require(firstRunId != null && !firstRunId.isBlank(), "first 0xD20F must assign dungeonRunId");

    List<Integer> dupOps =
        dispatchAndCollectOpcodes(handler, session, channel, startStage(STAGE, DIFF_NORMAL, true, false));
    require(dupOps.contains(1293), "duplicate normal 0xD20F during load must emit 1293: " + dupOps);
    require(session.stageRoom() == firstRoom, "duplicate normal 0xD20F must not overwrite StageRoom");
    require(firstRunId.equals(session.dungeonRunId()), "duplicate normal 0xD20F must not overwrite dungeonRunId");
    require(countDungeonEntries(db, 1L, STAGE, "NORMAL") == entriesBefore + 1,
        "duplicate normal 0xD20F must only record 1 entry");
    require(readFatigueSpent(db, 1L) == fatigueBefore + 1,
        "duplicate normal 0xD20F must only deduct 1 fatigue");

    // Complete load, then fire restart=true twice before load completes.
    completeStageLoad(handler, session, channel);
    List<Integer> restart1Ops =
        dispatchAndCollectOpcodes(handler, session, channel, startStage(STAGE, DIFF_NORMAL, false, true));
    require(!restart1Ops.contains(1293), "first restart=true after load must succeed: " + restart1Ops);
    StageRoom restartRoom = session.stageRoom();
    String restartRunId = session.dungeonRunId();
    require(restartRoom != firstRoom && !firstRunId.equals(restartRunId),
        "first restart=true must create new room and runId");

    List<Integer> restart2Ops =
        dispatchAndCollectOpcodes(handler, session, channel, startStage(STAGE, DIFF_NORMAL, false, true));
    require(restart2Ops.contains(1293), "duplicate restart=true during load must emit 1293: " + restart2Ops);
    require(session.stageRoom() == restartRoom, "duplicate restart=true must not overwrite StageRoom");
    require(restartRunId.equals(session.dungeonRunId()), "duplicate restart=true must not overwrite dungeonRunId");
    require(countDungeonEntries(db, 1L, STAGE, "NORMAL") == entriesBefore + 2,
        "duplicate restart=true must only record 1 additional entry");
    require(readFatigueSpent(db, 1L) == fatigueBefore + 2,
        "duplicate restart=true must only deduct 1 additional fatigue");
    completeStageLoad(handler, session, channel);
  }

  private static void verifyOutOfOrderFirstRoundLoadGated(
      GameContext ctx, GameHandler handler, Session session, EmbeddedChannel channel)
      throws Exception {
    // 场景 16：首轮进本乱序 0x9033/0x8D5C 先于 0xFE97 到达时被忽略，不写 LOADED_MARKS/不关 gate/不释放 ENTRY_IN_PROGRESS；
    // 随后正常 0xFE97 -> 0x9033 放行 1 次 0x15F7 并启动 StageObjectTimeline。
    session.villageEntry(true);
    session.currentStage(VILLAGE);
    dispatch(handler, session, channel, startStage(STAGE, DIFF_NORMAL, true, false));
    require(session.loadRound() == 0, "precondition: loadRound must be 0 before 0xFE97");
    require(isEntryInProgress(session), "precondition: ENTRY_IN_PROGRESS must be held before 0xFE97");
    require(!hasLoadedMark(session), "precondition: LOADED_MARKS must be empty after 0xD20F");

    require(session.gate().open("guard-early-round0-9033"), "precondition: LoadingGate must open");
    dispatch(handler, session, channel, new Packet(0x9033, new byte[0]));
    dispatch(handler, session, channel, new Packet(0x8D5C, new byte[0]));
    channel.advanceTimeBy(100, TimeUnit.MILLISECONDS);
    List<Integer> earlyOps = drainScheduledOpcodes(channel);
    require(countOpcode(earlyOps, 0x15F7) == 0,
        "out-of-order round-0 0x9033/0x8D5C must not emit 0x15F7, got " + earlyOps);
    require(session.gate().isOpen(),
        "out-of-order round-0 0x9033/0x8D5C must not close LoadingGate");
    require(!hasLoadedMark(session),
        "out-of-order round-0 0x9033/0x8D5C must not write LOADED_MARKS");
    require(isEntryInProgress(session),
        "out-of-order round-0 0x9033/0x8D5C must not clear ENTRY_IN_PROGRESS");

    // 正常补发 0xFE97（推进 loadRound=1 并注册脚本时间线）后再发 0x9033。
    session.identityFrameSent(true);
    session.equipmentSnapshot(new EquipmentSnapshot(1L, List.of(), "rev-order-test"));
    setField(session.stageRoom().combat(), "playerSerial", session.playerSerial());
    dispatch(handler, session, channel, new Packet(0xFE97, new byte[0]));
    require(session.loadRound() == 1, "0xFE97 must advance loadRound to 1");
    require(!isEntryInProgress(session), "0xFE97 round 1 must clear ENTRY_IN_PROGRESS");
    Object timelineBeforeLoaded = readField(session.stageRoom().waves(), "objects");
    require(timelineBeforeLoaded != null,
        "0xFE97 must register StageObjectTimeline via StageBaseRoster");
    require(!((boolean) readField(timelineBeforeLoaded, "loaded")),
        "StageObjectTimeline must not be marked loaded before valid 0x9033");

    dispatch(handler, session, channel, new Packet(0x9033, new byte[0]));
    channel.advanceTimeBy(100, TimeUnit.MILLISECONDS);
    List<Integer> validOps = drainScheduledOpcodes(channel);
    require(countOpcode(validOps, 0x15F7) == 1,
        "valid 0xFE97 -> 0x9033 after early packet must emit 0x15F7 once, got " + validOps);
    require(hasLoadedMark(session), "valid 0x9033 must record LOADED_MARKS");
    require((boolean) readField(timelineBeforeLoaded, "loaded"),
        "valid 0x9033 must trigger StageObjectTimeline.loaded()");
  }

  private static void verifyOutOfOrderSectorChangeLoadGated(
      GameContext ctx, GameHandler handler, Session session, EmbeddedChannel channel)
      throws Exception {
    // 场景 17：换区后 pendingSectorTail != null 时先发 0x9033 被忽略且不消费 pendingSectorName/LoadingGate/LOADED_MARKS；
    // 随后 0xFE97 消费 pendingSectorTail 并注册新扇区脚本时间线，再发 0x9033 放行 1 次 0x15F7 且启动时间线；
    // 同代次再次重复发 0x9033/0x8D5C 被去重丢弃。
    session.villageEntry(true);
    session.currentStage(VILLAGE);
    dispatch(handler, session, channel, startStage(STAGE, DIFF_NORMAL, true, false));
    completeStageLoad(handler, session, channel);
    channel.advanceTimeBy(100, TimeUnit.MILLISECONDS);
    drainScheduledOpcodes(channel);

    Object markBeforeSectorChange = readLoadedMark(session);
    require(markBeforeSectorChange != null, "precondition: Sector01 LOADED_MARKS must exist");

    // 模拟合法换区（进入 Sector02，挂起 pendingSectorTail 与 pendingSectorName，打开 LoadingGate）。
    setField(session.stageRoom().combat(), "playerSerial", session.playerSerial());
    session.stageRoom().combat().enterSectorAfterGate(session, BOSS_SECTOR);
    channel.eventLoop().execute(() -> {
      session.stageRoom().waves().reset(session);
      session.stageRoom().waves().bind(session, ctx.stageInfos().catalog(), System.nanoTime());
    });
    channel.runPendingTasks();
    session.pendingSectorName(BOSS_SECTOR);
    session.pendingSectorTail(new int[] {0, 0, 0, 0, 1, -1});
    require(session.gate().open("guard-early-sector-9033"),
        "precondition: LoadingGate must open before sector-change 0xFE97");

    // 在 0xFE97 到达前乱序发送 0x9033/0x8D5C。
    dispatch(handler, session, channel, new Packet(0x9033, new byte[0]));
    dispatch(handler, session, channel, new Packet(0x8D5C, new byte[0]));
    channel.advanceTimeBy(100, TimeUnit.MILLISECONDS);
    List<Integer> earlySectorOps = drainScheduledOpcodes(channel);
    require(countOpcode(earlySectorOps, 0x15F7) == 0,
        "out-of-order sector-change 0x9033/0x8D5C must not emit 0x15F7, got " + earlySectorOps);
    require(BOSS_SECTOR.equals(session.pendingSectorName()),
        "out-of-order sector-change 0x9033 must not consume pendingSectorName");
    require(session.pendingSectorTail() != null,
        "out-of-order sector-change 0x9033 must not consume pendingSectorTail");
    require(session.gate().isOpen(),
        "out-of-order sector-change 0x9033 must not close LoadingGate");
    require(markBeforeSectorChange.equals(readLoadedMark(session)),
        "out-of-order sector-change 0x9033 must not overwrite LOADED_MARKS");

    // 正常发送 0xFE97 消费 pendingSectorTail 并注册新扇区脚本时间线。
    dispatch(handler, session, channel, new Packet(0xFE97, new byte[0]));
    require(session.pendingSectorTail() == null,
        "0xFE97 must consume pendingSectorTail");
    require(BOSS_SECTOR.equals(session.pendingSectorName()),
        "0xFE97 must preserve pendingSectorName until 0x9033");
    Object sectorTimeline = readField(session.stageRoom().waves(), "objects");
    require(sectorTimeline != null,
        "sector-change 0xFE97 must register new StageObjectTimeline");
    require(!((boolean) readField(sectorTimeline, "loaded")),
        "new sector StageObjectTimeline must wait for 0x9033");

    // 正常发送 0x9033，断言 0x15F7 下发 1 次且新扇区时间线启动。
    dispatch(handler, session, channel, new Packet(0x9033, new byte[0]));
    channel.advanceTimeBy(100, TimeUnit.MILLISECONDS);
    List<Integer> validSectorOps = drainScheduledOpcodes(channel);
    require(countOpcode(validSectorOps, 0x15F7) == 1,
        "sector-change 0xFE97 -> 0x9033 must emit 0x15F7 once, got " + validSectorOps);
    require(session.pendingSectorName() == null,
        "valid sector-change 0x9033 must clear pendingSectorName");
    require((boolean) readField(sectorTimeline, "loaded"),
        "valid sector-change 0x9033 must trigger StageObjectTimeline.loaded()");

    // 同代次再次重复发送 0x9033/0x8D5C，断言被去重丢弃。
    require(session.gate().open("guard-dup-sector-9033"),
        "precondition: open gate before duplicate sector 0x9033");
    dispatch(handler, session, channel, new Packet(0x9033, new byte[0]));
    dispatch(handler, session, channel, new Packet(0x8D5C, new byte[0]));
    channel.advanceTimeBy(100, TimeUnit.MILLISECONDS);
    List<Integer> dupSectorOps = drainScheduledOpcodes(channel);
    require(countOpcode(dupSectorOps, 0x15F7) == 0,
        "duplicate sector-change 0x9033/0x8D5C must be dropped, got " + dupSectorOps);
    require(session.gate().isOpen(),
        "duplicate sector-change 0x9033/0x8D5C must not close LoadingGate");
    session.gate().discard("cleanup after sector-change dup test");
  }

  private static void verifyVillageStageLoadedIdempotency(
      GameHandler handler, Session session, EmbeddedChannel channel) throws Exception {
    // 场景 18：主城状态下首次 0x9033 正常发 0x305A VillageLoadEnd 并置 villageCSent=true；
    // 后续重复 0x9033/0x8D5C 零帧下发、不关闭 LoadingGate、不触发任务扫描/恢复；
    // 重新回城复位 villageCSent=false 后首次 0x9033 再次正常下发 0x305A。
    session.villageEntry(true);
    session.currentStage(VILLAGE);
    session.combatSector(START_SECTOR);
    session.villageASent(false);
    session.villageCSent(false);

    require(session.gate().open("guard-village-first-9033"),
        "precondition: LoadingGate must open before first village 0x9033");
    List<Integer> firstVillageOps =
        dispatchAndCollectOpcodes(handler, session, channel, new Packet(0x9033, new byte[0]));
    require(countOpcode(firstVillageOps, 0x305A) == 1,
        "first village 0x9033 must emit 0x305A VillageLoadEnd once, got " + firstVillageOps);
    require(session.villageCSent(), "first village 0x9033 must set villageCSent=true");
    require(!session.gate().isOpen(), "first village 0x9033 must close LoadingGate");

    // 重复发送多次 0x9033 与 0x8D5C，校验零帧下发、LoadingGate 未关闭、任务扫描未触发。
    require(session.gate().open("guard-village-dup-9033"),
        "precondition: open gate before duplicate village 0x9033");
    session.availableAllScanned(false);
    List<Integer> dupVillageOps = new ArrayList<>();
    dupVillageOps.addAll(
        dispatchAndCollectOpcodes(handler, session, channel, new Packet(0x9033, new byte[0])));
    dupVillageOps.addAll(
        dispatchAndCollectOpcodes(handler, session, channel, new Packet(0x8D5C, new byte[0])));
    dupVillageOps.addAll(
        dispatchAndCollectOpcodes(handler, session, channel, new Packet(0x9033, new byte[0])));
    require(dupVillageOps.isEmpty(),
        "duplicate village 0x9033/0x8D5C must emit zero frames, got " + dupVillageOps);
    require(session.gate().isOpen(),
        "duplicate village 0x9033/0x8D5C must not close LoadingGate");
    require(!session.availableAllScanned(),
        "duplicate village 0x9033/0x8D5C must not invoke registerAvailableQuests");
    session.availableAllScanned(true);
    session.gate().discard("cleanup after duplicate village 0x9033");

    // 进本再回城（0x943F 复位 villageCSent=false），再次首包 0x9033 应正常下发 0x305A。
    dispatch(handler, session, channel, startStage(STAGE, DIFF_NORMAL, true, false));
    completeStageLoad(handler, session, channel);
    dispatch(handler, session, channel, new Packet(0x943F, new byte[0]));
    require(session.villageEntry() && !session.villageCSent(),
        "0x943F ReturnVillage must restore villageEntry=true and reset villageCSent=false");
    List<Integer> returnVillageOps =
        dispatchAndCollectOpcodes(handler, session, channel, new Packet(0x9033, new byte[0]));
    require(countOpcode(returnVillageOps, 0x305A) == 1,
        "first 0x9033 after ReturnVillage must emit 0x305A VillageLoadEnd once, got " + returnVillageOps);
    require(session.villageCSent(), "0x9033 after ReturnVillage must set villageCSent=true");
  }

  private static void verifyReturnVillageGateAndUnifiedExitCleanup(
      GameContext ctx, GameHandler handler, Session session, EmbeddedChannel channel, Database db)
      throws Exception {
    // Precondition: session is in village with LoadingGate closed and ENTRY_IN_PROGRESS free.
    require(session.villageEntry() && session.dungeonRunId() == null,
        "precondition: session must be in village before in-village 0x943F check");
    require(!session.gate().isOpen() && !isEntryInProgress(session),
        "precondition: LoadingGate closed and ENTRY_IN_PROGRESS free");

    // 1. Already in village -> 0x943F rejected with 3695, no 0x2B67, enter_count unchanged.
    long enterCountBeforeTown = queryLong(db, "SELECT enter_count FROM character_progress WHERE character_id=1");
    List<Integer> townRejectOps =
        dispatchAndCollectOpcodes(handler, session, channel, new Packet(0x943F, new byte[0]));
    require(townRejectOps.contains(3695) && !townRejectOps.contains(0x2B67),
        "in-village 0x943F must reject with 3695 and no 0x2B67: " + townRejectOps);
    require(queryLong(db, "SELECT enter_count FROM character_progress WHERE character_id=1") == enterCountBeforeTown,
        "in-village 0x943F must not increment character_progress.enter_count");
    require(!isEntryInProgress(session), "in-village rejected 0x943F must not leak ENTRY_IN_PROGRESS");

    // Enter dungeon cleanly.
    dispatch(handler, session, channel, startStage(STAGE, DIFF_NORMAL, true, false));
    completeStageLoad(handler, session, channel);
    String runId = session.dungeonRunId();
    require(!session.villageEntry() && runId != null && !runId.isBlank(),
        "precondition: must be in loaded dungeon");
    long enterCountInDungeon = queryLong(db, "SELECT enter_count FROM character_progress WHERE character_id=1");

    // 2. ENTRY_IN_PROGRESS already held -> 0x943F rejected with 3695, lock NOT released, enter_count unchanged.
    require(StageLifecycleRouter.tryAcquireEntry(session), "precondition: acquire ENTRY_IN_PROGRESS");
    List<Integer> lockRejectOps =
        dispatchAndCollectOpcodes(handler, session, channel, new Packet(0x943F, new byte[0]));
    require(lockRejectOps.contains(3695) && !lockRejectOps.contains(0x2B67),
        "0x943F while ENTRY_IN_PROGRESS must reject with 3695 and no 0x2B67: " + lockRejectOps);
    require(isEntryInProgress(session), "rejected 0x943F must NOT release another transition's ENTRY_IN_PROGRESS");
    require(!session.villageEntry() && runId.equals(session.dungeonRunId()),
        "rejected 0x943F while ENTRY_IN_PROGRESS must preserve dungeon state");
    require(queryLong(db, "SELECT enter_count FROM character_progress WHERE character_id=1") == enterCountInDungeon,
        "rejected 0x943F while ENTRY_IN_PROGRESS must not increment enter_count");
    StageLifecycleRouter.clearEntryInProgress(session);

    // 3. LoadingGate open with buffered frame -> 0x943F rejected with 3695, buffered frame NOT discarded, enter_count unchanged.
    require(session.gate().open("in-flight-sector-change"), "precondition: open LoadingGate");
    require(session.gate().intercept(0xF704, new byte[] {42, 43, 44, 45}),
        "precondition: intercept 0xF704 in LoadingGate");
    List<Integer> gateRejectOps =
        dispatchAndCollectOpcodes(handler, session, channel, new Packet(0x943F, new byte[0]));
    require(gateRejectOps.contains(3695) && !gateRejectOps.contains(0x2B67),
        "0x943F while LoadingGate open must reject with 3695 and no 0x2B67: " + gateRejectOps);
    require(session.gate().isOpen() && session.gate().bufferedFrames() == 1,
        "rejected 0x943F must preserve open LoadingGate and its buffered frame");
    require(!isEntryInProgress(session), "gate-rejected 0x943F must release its own ENTRY_IN_PROGRESS");
    require(queryLong(db, "SELECT enter_count FROM character_progress WHERE character_id=1") == enterCountInDungeon,
        "gate-rejected 0x943F must not increment enter_count");
    session.gate().discard("cleanup-test-gate");

    // 4. Legal ReturnVillage: lock held until 0xFE97 + full MP/entrySector/RUN_START_NANOS/Buff/Floor/G12 cleanup.
    BuffTickScheduler buffs = new BuffTickScheduler(null, null);
    P12CombatReports.bindDefaultBuffScheduler(buffs);
    long nowMs = System.currentTimeMillis();
    buffs.applyBuff(
        session.playerSerial(),
        session.playerSerial(),
        new BuffTickScheduler.BuffSpec(
            "TEST_RETURN_BUFF", "GENERAL", 1, 1, 60_000L, 1_000L, 0.0, 0.0, Map.of(), true, false),
        nowMs);
    buffs.addFloor(
        new BuffTickScheduler.FloorEffect(
            session.playerSerial(), 9001, "TEST_RETURN_FLOOR",
            1.0F, 0.0F, 1.0F, 0.0F, 0.0F, 1.0F, nowMs + 60_000L, true));
    session.combatPlayerMp(123.5);
    session.entrySector(START_SECTOR);
    StageG12LifecycleBridge.onSectorRenewed(db, session, 1);
    long roomNumber = StageG12LifecycleBridge.resolveWatchableRoomNumber(session, session.characterId());
    require("ACTIVE".equals(queryString(db, "SELECT state FROM g12_watchable_stage_room WHERE room_number=" + roomNumber)),
        "precondition: G12 watchable room must be ACTIVE");
    require(StageLifecycleRouter.runStartNanos(session, runId) != null,
        "precondition: RUN_START_NANOS must be present before ReturnVillage");
    require(!buffs.activeBuffs(session.playerSerial(), nowMs).isEmpty(),
        "precondition: player must have active buff before ReturnVillage");
    require(buffs.activeFloors(nowMs).stream().anyMatch(f -> f.ownerSerial() == session.playerSerial()),
        "precondition: player must have active floor before ReturnVillage");

    List<Integer> legalOps =
        dispatchAndCollectOpcodes(handler, session, channel, new Packet(0x943F, new byte[0]));
    require(legalOps.contains(0x2B67), "legal 0x943F must emit 0x2B67: " + legalOps);
    require(session.villageEntry() && session.dungeonRunId() == null,
        "legal 0x943F must transition to village and clear dungeonRunId");
    require(isEntryInProgress(session),
        "legal 0x943F must keep ENTRY_IN_PROGRESS held until 0xFE97/0x9033");
    require(session.combatPlayerMp() == -1.0,
        "legal 0x943F must reset combatPlayerMp to -1.0, got " + session.combatPlayerMp());
    require(session.entrySector() == null,
        "legal 0x943F must clear entrySector to null, got " + session.entrySector());
    require(StageLifecycleRouter.runStartNanos(session, runId) == null,
        "legal 0x943F must clear RUN_START_NANOS");
    require(buffs.activeBuffs(session.playerSerial(), nowMs).isEmpty(),
        "legal 0x943F must clear player's active buffs");
    require(buffs.activeFloors(nowMs).stream().noneMatch(f -> f.ownerSerial() == session.playerSerial()),
        "legal 0x943F must clear player's active floors");
    require("CLOSED".equals(queryString(db, "SELECT state FROM g12_watchable_stage_room WHERE room_number=" + roomNumber)),
        "legal 0x943F must close G12 watchable room");

    // Duplicate 0x943F before 0xFE97 must be rejected without releasing ENTRY_IN_PROGRESS or incrementing enter_count.
    long enterCountAfterReturn = queryLong(db, "SELECT enter_count FROM character_progress WHERE character_id=1");
    List<Integer> dupOps =
        dispatchAndCollectOpcodes(handler, session, channel, new Packet(0x943F, new byte[0]));
    require(dupOps.contains(3695) && !dupOps.contains(0x2B67),
        "duplicate 0x943F before 0xFE97 must reject with 3695 and no 0x2B67: " + dupOps);
    require(isEntryInProgress(session), "duplicate 0x943F must not release ENTRY_IN_PROGRESS");
    require(queryLong(db, "SELECT enter_count FROM character_progress WHERE character_id=1") == enterCountAfterReturn,
        "duplicate 0x943F must not increment enter_count");

    // Client sends 0xFE97 -> ENTRY_IN_PROGRESS released.
    dispatch(handler, session, channel, new Packet(0xFE97, new byte[0]));
    require(!isEntryInProgress(session), "0xFE97 after ReturnVillage must release ENTRY_IN_PROGRESS");
    dispatch(handler, session, channel, new Packet(0x9033, new byte[0]));
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection c = db.open(); Statement s = c.createStatement(); var rs = s.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection c = db.open(); Statement s = c.createStatement(); var rs = s.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private static boolean hasLoadedMark(Session session) throws Exception {
    return readLoadedMark(session) != null;
  }

  private static Object readLoadedMark(Session session) throws Exception {
    Field marksField = StageLoadRouter.class.getDeclaredField("LOADED_MARKS");
    marksField.setAccessible(true);
    Map<?, ?> marks = (Map<?, ?>) marksField.get(null);
    return marks.get(session);
  }

  private static boolean isEntryInProgress(Session session) throws Exception {
    Field entryField = StageLifecycleRouter.class.getDeclaredField("ENTRY_IN_PROGRESS");
    entryField.setAccessible(true);
    java.util.Set<?> inProgress = (java.util.Set<?>) entryField.get(null);
    return inProgress.contains(session);
  }

  private static void completeStageLoad(
      GameHandler handler, Session session, EmbeddedChannel channel) {
    dispatch(handler, session, channel, new Packet(0xFE97, new byte[0]));
    dispatch(handler, session, channel, new Packet(0x9033, new byte[0]));
  }

  @SuppressWarnings("unchecked")
  private static SkillBlessings populateDirtyRoomState(StageRoom room, Session session)
      throws Exception {
    StageCombatState combat = room.combat();
    combat.statusEffect("stale-buff", Map.of("Atk", 99.0), System.currentTimeMillis() + 60_000L);
    require(combat.verifySkillCooldown(session.playerSerial(), 0x12345678, 1_000L, 15_000L),
        "skill cooldown should record");
    SkillBlessings dirtyBlessings = new SkillBlessings(combat, session);
    setField(dirtyBlessings, "applied", true);
    setField(combat, "blessings", dirtyBlessings);
    var tamper = (Map<Integer, Long>) readField(combat, "rejectedTamperCount");
    tamper.put(9001, 4L);
    Constructor<VerifiedPracticeEntry.RoomProof> proofCtor =
        VerifiedPracticeEntry.RoomProof.class.getDeclaredConstructor(Session.class, VerifiedPracticeEntry.Pose.class);
    proofCtor.setAccessible(true);
    setField(room, "practice", proofCtor.newInstance(session, null));
    return dirtyBlessings;
  }

  private static void assertCleanRoomState(
      Session session, StageRoom oldRoom, SkillBlessings oldBlessings, String label)
      throws Exception {
    StageRoom newRoom = session.stageRoom();
    require(newRoom != oldRoom, label + " must replace StageRoom");
    StageCombatState combat = newRoom.combat();
    Object modifiers = readField(combat, "modifiers");
    var effects = (Map<?, ?>) readField(modifiers, "effects");
    require(effects.isEmpty(), label + " must not inherit modifiers");
    var cooldowns = (Map<?, ?>) readField(combat, "skillCooldownReadyMs");
    require(cooldowns.isEmpty(), label + " must not inherit skillCooldownReadyMs");
    Object newBlessings = readField(combat, "blessings");
    require(newBlessings != oldBlessings, label + " must not inherit old blessings instance");
    if (newBlessings != null) {
      require(readField(newBlessings, "current") == null && !(boolean) readField(newBlessings, "applied"),
          label + " new blessings must start clean");
    }
    require(combat.rejectedTamperCount(9001) == 0L, label + " must not inherit rejectedTamperCount");
    require(readField(newRoom, "practice") == null && newRoom.practice() == null,
        label + " must not inherit StageRoom.practice");
  }

  private static void dispatch(
      GameHandler handler, Session session, EmbeddedChannel channel, Packet packet) {
    dispatchAndCollectOpcodes(handler, session, channel, packet);
  }

  private static List<Integer> dispatchAndCollectOpcodes(
      GameHandler handler, Session session, EmbeddedChannel channel, Packet packet) {
    channel.eventLoop().execute(() -> handler.onPacket(session, packet));
    channel.runPendingTasks();
    List<Integer> opcodes = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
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
    }
    return opcodes;
  }

  private static Packet startStage(
      String stageId, int difficulty, boolean firstEntry, boolean restart) {
    return new Packet(
        0xD20F,
        new PacketWriter()
            .u32(ItemHash.of(stageId))
            .u32(difficulty)
            .u8(firstEntry ? 1 : 0)
            .bytes(RoleListBuilder.wstr(""))
            .u8(restart ? 1 : 0)
            .u8(0)
            .u8(0)
            .u8(0)
            .u32(0)
            .u32(0)
            .toByteArray());
  }

  private static Packet changeSector(String gateName) {
    return new Packet(0xD753, RoleListBuilder.wstr(gateName));
  }

  private static Packet nativePacket(int opcode, byte[] payload) {
    byte[] body = java.util.Arrays.copyOf(payload, payload.length + 3);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = crcStep(crcStep(crcStep(crcStep(crcStep(crcStep(0, total), total >>> 8),
        stream), stream >>> 8), opcode), opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) (crc >>> 8);
    body[body.length - 1] = (byte) crc;
    return new Packet(opcode, body);
  }

  private static int crcStep(int value, int input) {
    int c = (value ^ ((input & 255) << 8)) & 0xFFFF;
    for (int bit = 0; bit < 8; bit++) {
      c = ((c << 1) ^ ((c & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
    }
    return c;
  }

  private static Session createSession(GameContext ctx, EmbeddedChannel channel) {
    Session session = new Session("reentry-test", channel, Stage.GAME);
    session.account("reentryUser");
    session.accountId(1L);
    ctx.sessions().claimAccountOwnership(session);
    session.playerSerial(1001);
    var role = ctx.characters().findById(1L);
    require(role != null, "seeded test character missing");
    session.selectCharacter(role);
    return session;
  }

  private static void writeMinimalResources(Path resources) throws Exception {
    Path dbDir = resources.resolve("Common/Database");
    Files.createDirectories(dbDir.resolve("Stage"));
    Files.createDirectories(dbDir.resolve("NpcList"));
    Files.writeString(dbDir.resolve("Stage/ReentryStage01.xml"), stageXml());
    Files.writeString(dbDir.resolve("Stage/StageDifficultySettings.xml"), difficultyXml());
    Files.writeString(
        dbDir.resolve("StageList.xml"),
        "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/ReentryStage01.xml\"/>"
            + "</StageList></allm>");
    Files.writeString(
        dbDir.resolve("NpcList/TestMob.xml"),
        "<allm><Npc><item><Id value=\"TestMob\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/>"
            + "</item></Npc></allm>");
    Path formulaSrc = Path.of("resource-minimal/Common/Script/Formula");
    if (!Files.isDirectory(formulaSrc)) {
      formulaSrc = Path.of("../resource-minimal/Common/Script/Formula");
    }
    if (Files.isDirectory(formulaSrc)) {
      Path formulaDst = resources.resolve("Common/Script/Formula");
      Files.createDirectories(formulaDst);
      try (var files = Files.list(formulaSrc)) {
        for (Path src : files.toList()) {
          if (Files.isRegularFile(src)) {
            Files.copy(src, formulaDst.resolve(src.getFileName()));
          }
        }
      }
    }
  }

  private static String difficultyXml() {
    return """
        <allm><StageDifficultySettings>
          <item><Id value="NORMAL"/><StatusIncreaseRate>
            <item><key value="MaxHp"/><value value="1.0"/></item>
          </StatusIncreaseRate></item>
          <item><Id value="CHALLENGE"/><StatusIncreaseRate>
            <item><key value="MaxHp"/><value value="1.5"/></item>
          </StatusIncreaseRate></item>
        </StageDifficultySettings></allm>
        """;
  }

  private static String stageXml() {
    return """
        <allm><Stage><item type="Apple::Sdb::StageInfo">
        <Id value="ReentryStage01"/><StageType value="Normal"/><StartingSectorId value="Sector01"/>
        <StartingPosition value="(0,0)"/><Level value="1"/>
        <Sectors>
          <item type="Apple::Sdb::Sector">
            <Id value="Sector01"/><SectorPath value="/Test/S1"/><SectorCenterPosition value="(0,0,0)"/>
            <WarpGates>
              <item><Id value="WarpGate01"/><Position value="(5,0)"/><Direction value="(0,0,1)"/></item>
            </WarpGates>
            <PopInfos>
              <item type="Apple::Sdb::SectorInfo::PopInfo">
                <NpcId value="TestMob"/><Position value="(10,0)"/><Direction value="(0,0,1)"/>
              </item>
            </PopInfos>
            <AdditionalNpcPopInfos>
              <item type="Apple::Sdb::SectorInfo::AdditionalNpcPopInfo">
                <Condition><MaxNpcCount value="0"/><ActivateDelay value="0"/><MinSectorTime value="0"/></Condition>
                <PopGroupInfos><item><RateValue value="1"/><PopInfos>
                  <item type="Apple::Sdb::SectorInfo::PopInfo">
                    <NpcId value="TestMob"/><Position value="(12,0)"/><Direction value="(0,0,1)"/>
                  </item>
                </PopInfos></item></PopGroupInfos>
              </item>
            </AdditionalNpcPopInfos>
          </item>
          <item type="Apple::Sdb::Sector">
            <Id value="Sector02"/><SectorPath value="/Test/S2"/><SectorCenterPosition value="(20,0,0)"/>
            <IsBossSector value="true"/>
            <WarpGates>
              <item><Id value="WarpGate01"/><Position value="(18,0)"/><Direction value="(0,0,1)"/></item>
            </WarpGates>
            <PopInfos>
              <item type="Apple::Sdb::SectorInfo::PopInfo">
                <NpcId value="TestMob"/><Position value="(22,0)"/><Direction value="(0,0,1)"/>
              </item>
            </PopInfos>
          </item>
        </Sectors>
        <WarpGateLinkInfos>
          <item><Warpgates>
            <item><StageId value="ReentryStage01"/><SectorId value="Sector01"/><WarpGateId value="WarpGate01"/></item>
            <item><StageId value="ReentryStage01"/><SectorId value="Sector02"/><WarpGateId value="WarpGate01"/></item>
          </Warpgates></item>
        </WarpGateLinkInfos>
        </item></Stage></allm>
        """;
  }

  private static void seedMinimalDb(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      seedSchemaTables(s);
      seedDataRows(s);
    }
  }

  private static void seedSchemaTables(Statement s) throws Exception {
    s.execute("ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0");
    for (String col : List.of(
        "revive_stone INTEGER NOT NULL DEFAULT 0",
        "revive_stone_daily INTEGER NOT NULL DEFAULT 0",
        "revive_daily_date TEXT",
        "revive_stone_pccafe INTEGER NOT NULL DEFAULT 0",
        "daily_time TEXT")) {
      s.execute("ALTER TABLE game_character ADD COLUMN " + col);
    }
    s.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
    s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, LocationId TEXT, TeamId TEXT, DefaultActionId TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS AdditionalNpcPopInfosType(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS AdditionalNpcPopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS PopGroupInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Position TEXT, Direction TEXT, StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))");
    s.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
    s.execute("CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, origin_village TEXT, origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL, entered_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    s.execute("CREATE TABLE IF NOT EXISTS stage_frame_segment(stage_id TEXT, kind TEXT, lo INTEGER, hi INTEGER, PRIMARY KEY(stage_id, kind))");
    s.execute("CREATE TABLE IF NOT EXISTS sector_frame_segment(stage_id TEXT, sector_id TEXT, kind TEXT, lo INTEGER, hi INTEGER, PRIMARY KEY(stage_id, sector_id, kind))");
    s.execute("CREATE TABLE IF NOT EXISTS protocol_frame_sequence(name TEXT, ordinal INTEGER, frame_index INTEGER, PRIMARY KEY(name, ordinal))");
    s.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER, slot TEXT, item_id TEXT, enhance INTEGER DEFAULT 0, PRIMARY KEY(character_id, slot))");
    s.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, BaseStatusId TEXT, DefaultStage TEXT, DefaultQuest TEXT, Scale TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS role_protocol_scene_rule(key TEXT PRIMARY KEY, value TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS quest_stage_license_reward(stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, PRIMARY KEY(character_id, quest_id))");
    s.execute("CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, CompleteNpc TEXT, AcceptNpc TEXT, StageIds TEXT, src_file TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, category TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS FixedNpc(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, NpcId TEXT, Position TEXT, Direction TEXT, Scale TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS FixedNpcByQuest(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Visible TEXT, QuestId TEXT, QuestType TEXT, MinimumDifficulty TEXT, NpcId TEXT, Position TEXT, Direction TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY, _parent_type TEXT, Id TEXT, RaceId TEXT, ClassType TEXT, Rank TEXT, Ignorable TEXT, DeltaLevel TEXT, Level TEXT, AiScript TEXT, HpGaugeLine TEXT, src_file TEXT, Unhitable TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS NamedNpc(Id TEXT, BaseNpcId TEXT, Rank TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS RaceInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS npc_vital_race(race_id TEXT PRIMARY KEY, hp_rate REAL)");
    s.execute("CREATE TABLE IF NOT EXISTS npc_vital_default(npc_id TEXT PRIMARY KEY, hit_counter INTEGER, absolute_hp INTEGER, hp_rate REAL, little_hp REAL)");
    s.execute("CREATE TABLE IF NOT EXISTS monster_loot_death(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, sector_id TEXT NOT NULL, npc_serial INTEGER NOT NULL, npc_id TEXT NOT NULL, PRIMARY KEY(character_id, run_id, sector_id, npc_serial))");
    s.execute("CREATE TABLE IF NOT EXISTS monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, run_id TEXT NOT NULL, sector_id TEXT NOT NULL, npc_serial INTEGER NOT NULL, ordinal INTEGER NOT NULL, run_serial INTEGER, item_id TEXT NOT NULL, quantity INTEGER NOT NULL, gold INTEGER NOT NULL, grade TEXT NOT NULL, status_xml TEXT NOT NULL, x REAL NOT NULL, y REAL NOT NULL, z REAL NOT NULL, npc_rank INTEGER NOT NULL, state TEXT NOT NULL DEFAULT 'GROUND', inventory_id INTEGER, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    s.execute("CREATE TABLE IF NOT EXISTS monster_ground_status(loot_id INTEGER NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL, PRIMARY KEY(loot_id, status_key))");
    s.execute("CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
    s.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER, min_point INTEGER, tier TEXT, sub INTEGER)");
    s.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, membership_expire TEXT, vip_point INTEGER)");
    s.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value REAL)");
    s.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
    s.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)");
    s.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
    s.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL)");
    s.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)");
    s.execute("CREATE TABLE IF NOT EXISTS promotion_trial_mentor(stage_id TEXT, npc_id TEXT, trainer_id TEXT)");
  }

  private static void seedDataRows(Statement s) throws Exception {
    s.execute("INSERT OR IGNORE INTO stage_combat_power_setting(key, value) VALUES('percent',100.0),('attack_factor',1.0),('primary_step',20.0),('primary_step_bonus',0.03),('primary_linear',0.0005),('critical_BaseProbability',1.0),('critical_DeltaPerValueDiff',1.0),('critical_Min',0.0),('critical_Max',6.0)");
    s.execute("INSERT OR IGNORE INTO stage_combat_power_critical_requirement(level, required_rating) VALUES(1,1000.0),(10,1120.8)");
    s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','Ep01Village01'),('capture_stage','ReentryStage01'),('warp_spawn_margin','1.0'),('stage_license.level_unlock','false')");
    s.execute("INSERT OR IGNORE INTO protocol_frame_sequence VALUES('village.data',0,345)");
    s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test'),('CHALLENGE',2,'test')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'Ep01Village01','VILLAGE','Sector01','(1,2)','(0,0,4,4)','0','0','1','false','false','0','1','false','','','')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(2,'ReentryStage01','STAGE','Sector01','(0,0)','(0,0,4,4)','100','200','1','false','false','0','1','false','','','')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(1,'StageInfo','1','0','Sector01','(1,0,2)','/Test/V1','false')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(2,'StageInfo','2','0','Sector01','(0,0,0)','/Test/S1','false')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(3,'StageInfo','2','1','Sector02','(20,0,0)','/Test/S2','true')");
    s.execute("INSERT OR IGNORE INTO PopInfo VALUES(1,'Sector','2','Apple::Sdb::Sector','0','TestMob','(10,0)','(0,0,1)','','NPC','')");
    s.execute("INSERT OR IGNORE INTO PopInfo VALUES(2,'Sector','3','Apple::Sdb::Sector','0','TestMob','(22,0)','(0,0,1)','','NPC','')");
    s.execute("INSERT OR IGNORE INTO WarpGateLinkInfo VALUES(1,'StageInfo','2','0')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(1,'WarpGateLinkInfo','1','0','WarpGate01','(5,0)','(0,0,1)','ReentryStage01','Sector01','WarpGate01')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(2,'WarpGateLinkInfo','1','1','WarpGate01','(18,0)','(0,0,1)','ReentryStage01','Sector02','WarpGate01')");
    s.execute("INSERT OR IGNORE INTO ClassInfo(row_id, Id, ClassType, BaseStatusId, DefaultStage, DefaultQuest, Scale) VALUES(1,'WARRIOR','1','','','','(1,1,1)')");
    s.execute("INSERT OR IGNORE INTO role_protocol_scene_rule VALUES('scale_x','1.0'),('scale_y','1.0'),('scale_z','1.0'),('object_type','1'),('collision_group','1'),('team','PLAYER'),('direction_x','0.0'),('direction_y','0.0'),('direction_z','1.0')");
    s.execute("INSERT OR IGNORE INTO Npc VALUES(1,'','TestMob','MONSTER','WARRIOR','NORMAL','false','0','1','AI_Mob','','','false')");
    s.execute("INSERT OR IGNORE INTO npc_vital_default VALUES('TestMob',0,100,1.0,0.0)");
    s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('ReentryStage01','NORMAL'),('ReentryStage01','CHALLENGE')");
    s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(1,'reentryUser','x',0,0)");
    s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(1,1,0,'HeroReentry',1,10,0,100)");
    s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(1,1,'Ep01Village01')");
    s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'ReentryStage01','NORMAL',1,0,'TEST'),(1,'ReentryStage01','CHALLENGE',2,0,'TEST')");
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
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static long countDungeonEntries(
      Database db, long charId, String stageId, String difficulty) throws Exception {
    try (Connection c = db.open();
        var ps = c.prepareStatement(
            "SELECT count(*) FROM character_dungeon_entry WHERE character_id=? AND stage_id=? AND difficulty=?")) {
      ps.setLong(1, charId);
      ps.setString(2, stageId);
      ps.setString(3, difficulty);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long countGroundLootRows(Database db, long charId, String runId) throws Exception {
    try (Connection c = db.open();
        var ps = c.prepareStatement(
            "SELECT count(*) FROM monster_ground_loot WHERE character_id=? AND run_id=?")) {
      ps.setLong(1, charId);
      ps.setString(2, runId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long readFatigueSpent(Database db, long charId) throws Exception {
    try (Connection c = db.open();
        var ps = c.prepareStatement("SELECT base_spent FROM character_fatigue WHERE character_id=?")) {
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static void markAliveActor(StageCombatState combat, int serial) throws Exception {
    Object sectors = readField(combat, "sectors");
    var alive = (java.util.Map<Integer, Boolean>) readField(sectors, "alive");
    alive.put(serial, Boolean.TRUE);
  }

  private static boolean isSectorCleared(StageCombatState combat) throws Exception {
    Object sectors = readField(combat, "sectors");
    return (boolean) readField(sectors, "cleared");
  }

  private static void setSectorCleared(StageCombatState combat, boolean value) throws Exception {
    Object sectors = readField(combat, "sectors");
    Field field = sectors.getClass().getDeclaredField("cleared");
    field.setAccessible(true);
    field.setBoolean(sectors, value);
  }

  private static void markSettlementDone(StageCombatState combat, EmbeddedChannel channel) {
    channel.eventLoop().execute(() -> {
      try {
        combat.setBossSerial(9901);
        Object settlement = readField(combat, "settlement");
        var markDead = settlement.getClass().getDeclaredMethod("markDead", int.class);
        markDead.setAccessible(true);
        markDead.invoke(settlement, 9901);
        var publish = settlement.getClass().getDeclaredMethod("publish");
        publish.setAccessible(true);
        publish.invoke(settlement);
      } catch (Exception failure) {
        throw new AssertionError("Unable to mark settlement done in fixture", failure);
      }
    });
    channel.runPendingTasks();
  }

  private static void setField(Object target, String name, Object value) throws Exception {
    Field field = target.getClass().getDeclaredField(name);
    field.setAccessible(true);
    field.set(target, value);
  }

  private static Object readField(Object target, String name) throws Exception {
    Field field = target.getClass().getDeclaredField(name);
    field.setAccessible(true);
    return field.get(target);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void deleteRecursively(Path root) {
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup in test teardown.
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup in test teardown.
    }
  }
}
