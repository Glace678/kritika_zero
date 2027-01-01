// 【模块职责】无头回归测试：验证死亡角色、进场锁与失活通道在 0xD753 切区/爬塔/跨图、CrossStageTransfer 与 0x75AA 踩门入口被拦截。
// 【上游入口与下游输出】基于 EmbeddedChannel 与临时 SQLite 库，通过 GameHandler.onPacket 与反射驱动真实路由链路。
// 【线程模型与不变量】所有状态隔离在临时目录与内存 Channel，验证 -1.0 未扣血存活态与 500.0 存活态正常切图，且死亡角色 0x943F 正常回城。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整切区、跨图或踩门守卫条件后，须同步运行本测试与 L138LoadingGateFullTransferTest。
package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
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
import org.jfzr.handler.GameHandler;
import org.jfzr.handler.StageSectorRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L138DeadPlayerSectorGuardTest {
  private static final int OP_CHANGE_SECTOR = 0xD753;
  private static final int OP_STEP_IN_WARP_GATE = 0x75AA;
  private static final int OP_RETURN_VILLAGE = 0x943F;
  private static final int OP_RETURN_VILLAGE_OK = 0x2B67;
  private static final int OP_START_STAGE = 0x8D99;
  private static final int OP_CLOCK = 0xEB45;
  private static final int F_STEP_IN_WARP_GATE = 25479;
  private static final String GATE_TO_SECTOR02 = "GateToSector02";
  private static final String GATE_TO_STAGE_B = "GateToStageB";

  private static int checks;

  private L138DeadPlayerSectorGuardTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    System.setProperty("jfzr.extraSwitchFrames", "false");
    Path dir = Files.createTempDirectory("l138-dead-sector-guard-");
    var config = buildConfig(dir.resolve("test.db"), dir.toString());
    var db = new Database(config.databasePath(), SoloBalance.VANILLA);
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext ctx = null;
    try {
      seedTempResources(dir);
      seedTempDb(db);
      ctx = constructContext(config, db);
      GameHandler handler = new GameHandler(ctx);

      testDeadPlayerBlockedSameStageSector(handler, ctx, channel);
      testDeadPlayerBlockedChaosTowerAdvance(handler, ctx, channel, dir);
      testDeadPlayerBlockedCrossStageChangeSectorAndDirectCall(handler, ctx, channel);
      testEntryInProgressAndInactiveChannelBlocked(handler, ctx, channel);
      testStepInWarpGateGuards(handler, ctx, channel);
      testAliveUndamagedAndDamagedPlayersCanTransfer(handler, ctx, channel);
      testDeadPlayerCanReturnVillage(handler, ctx, channel);

      System.out.println("PASS L138DeadPlayerSectorGuardTest checks=" + checks);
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

  private static void testDeadPlayerBlockedSameStageSector(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) {
    Session session = newClearedDungeonSession(ctx, channel, "StageA", "Sector01", 0.0);
    List<Integer> ops = dispatch(handler, session, channel, changeSectorPacket(GATE_TO_SECTOR02));
    check(ops.isEmpty(), "dead player 0xD753 same-stage emits zero frames: " + ops);
    check("Sector01".equals(session.combatSector()), "dead player stays in Sector01");
    check(!session.gate().isOpen(), "dead player same-stage does not open LoadingGate");
    check(session.combatPlayerHp() == 0.0, "dead player HP stays 0.0 after blocked same-stage");
  }

  private static void testDeadPlayerBlockedChaosTowerAdvance(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel, Path root) {
    Session session = newSelectedSession(ctx, channel, 1L);
    ChaosTower tower = ChaosTower.create(ctx.database(), root, 1, new Random(42L));
    session.currentStage(ChaosTower.ID);
    session.villageEntry(false);
    session.combatSector(tower.source().sector());
    session.dungeonRunId("run-dead-tower");
    session.stageRoom().combat().configureEntryTower(session, tower);
    session.combatPlayerHp(0.0);
    check(tower.number() == 1, "precondition: ChaosTower starts on floor 1");

    List<Integer> ops = dispatch(handler, session, channel, changeSectorPacket(GATE_TO_SECTOR02));
    check(ops.isEmpty(), "dead player 0xD753 ChaosTower emits zero frames: " + ops);
    check(tower.number() == 1, "dead player ChaosTower floor unchanged");
    check(!session.gate().isOpen(), "dead player ChaosTower does not open LoadingGate");
    check(session.combatPlayerHp() == 0.0, "dead player HP stays 0.0 after blocked ChaosTower");
  }

  private static void testDeadPlayerBlockedCrossStageChangeSectorAndDirectCall(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) throws Exception {
    Session session = newClearedDungeonSession(ctx, channel, "StageA", "Sector01", 0.0);
    List<Integer> ops = dispatch(handler, session, channel, changeSectorPacket(GATE_TO_STAGE_B));
    check(ops.isEmpty(), "dead player 0xD753 cross-stage emits zero frames: " + ops);
    check("StageA".equals(session.currentStage()), "dead player stays in StageA via 0xD753");
    check(!session.gate().isOpen(), "dead player 0xD753 cross-stage keeps LoadingGate closed");
    check(session.combatPlayerHp() == 0.0, "dead player HP stays 0.0 after 0xD753 cross-stage");

    var dest = new StageInfoDao.Destination("StageB", "Sector01", "GateFromStageA");
    List<Integer> directOps =
        invokeCrossStage(handler, session, channel, "StageA", "Sector01", GATE_TO_STAGE_B, dest);
    check(directOps.isEmpty(), "dead player direct useCrossStageLink emits zero frames: " + directOps);
    check(!isEntryInProgress(session), "direct useCrossStageLink rejects before tryAcquireEntry");
    check("StageA".equals(session.currentStage()), "direct useCrossStageLink keeps StageA");
    check(!session.gate().isOpen(), "direct useCrossStageLink keeps LoadingGate closed");
    check(session.combatPlayerHp() == 0.0, "direct useCrossStageLink does not reset HP to -1.0");
  }

  private static void testEntryInProgressAndInactiveChannelBlocked(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) throws Exception {
    Session entrySession = newClearedDungeonSession(ctx, channel, "StageA", "Sector01", -1.0);
    check(tryAcquireEntry(entrySession), "precondition: acquire entry lock");
    try {
      List<Integer> ops =
          dispatch(handler, entrySession, channel, changeSectorPacket(GATE_TO_SECTOR02));
      check(ops.isEmpty(), "ENTRY_IN_PROGRESS blocks 0xD753 with zero frames: " + ops);
      check("Sector01".equals(entrySession.combatSector()), "ENTRY_IN_PROGRESS keeps Sector01");
      check(!entrySession.gate().isOpen(), "ENTRY_IN_PROGRESS keeps LoadingGate closed");
    } finally {
      clearEntryInProgress(entrySession);
    }

    EmbeddedChannel inactiveChannel = new EmbeddedChannel();
    try {
      Session inactiveSession = newClearedDungeonSession(ctx, inactiveChannel, "StageA", "Sector01", -1.0);
      inactiveChannel.close().syncUninterruptibly();
      List<Integer> ops =
          dispatch(handler, inactiveSession, inactiveChannel, changeSectorPacket(GATE_TO_SECTOR02));
      check(ops.isEmpty(), "inactive channel blocks 0xD753 with zero frames: " + ops);
      check("Sector01".equals(inactiveSession.combatSector()), "inactive channel keeps Sector01");
      check(!inactiveSession.gate().isOpen(), "inactive channel keeps LoadingGate closed");
    } finally {
      inactiveChannel.finishAndReleaseAll();
    }
  }

  private static void testStepInWarpGateGuards(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) throws Exception {
    Session dead = newClearedDungeonSession(ctx, channel, "StageA", "Sector01", 0.0);
    List<Integer> deadStepIn =
        dispatch(handler, dead, channel, stepInWarpGatePacket("HeroL138", true, GATE_TO_SECTOR02));
    check(deadStepIn.isEmpty(), "dead player 0x75AA stepIn=true emits zero frames: " + deadStepIn);
    check(StageSectorRouter.activeWarpGateState(1L, "StageA", "Sector01") == null,
        "dead player 0x75AA stepIn=true does not store active warp state");

    Session inEntry = newClearedDungeonSession(ctx, channel, "StageA", "Sector01", -1.0);
    check(tryAcquireEntry(inEntry), "precondition: acquire entry lock for 0x75AA");
    try {
      List<Integer> entryStepIn =
          dispatch(handler, inEntry, channel, stepInWarpGatePacket("HeroL138", true, GATE_TO_SECTOR02));
      check(entryStepIn.isEmpty(), "ENTRY_IN_PROGRESS 0x75AA stepIn=true emits zero frames");
      check(StageSectorRouter.activeWarpGateState(1L, "StageA", "Sector01") == null,
          "ENTRY_IN_PROGRESS 0x75AA stepIn=true does not store active warp state");
    } finally {
      clearEntryInProgress(inEntry);
    }

    Session aliveThenDead = newClearedDungeonSession(ctx, channel, "StageA", "Sector01", 500.0);
    List<Integer> enterOps = dispatch(
        handler, aliveThenDead, channel, stepInWarpGatePacket("HeroL138", true, GATE_TO_SECTOR02));
    check(enterOps.contains(F_STEP_IN_WARP_GATE), "alive player 0x75AA stepIn=true succeeds");
    check(StageSectorRouter.activeWarpGateState(1L, "StageA", "Sector01") != null,
        "alive player active warp state stored");
    aliveThenDead.combatPlayerHp(0.0);
    List<Integer> exitOps = dispatch(
        handler, aliveThenDead, channel, stepInWarpGatePacket("HeroL138", false, GATE_TO_SECTOR02));
    check(exitOps.contains(F_STEP_IN_WARP_GATE), "dead player 0x75AA stepIn=false allowed for cleanup");
    check(StageSectorRouter.activeWarpGateState(1L, "StageA", "Sector01") == null,
        "dead player 0x75AA stepIn=false clears active warp state");
  }

  private static void testAliveUndamagedAndDamagedPlayersCanTransfer(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) {
    Session undamaged = newClearedDungeonSession(ctx, channel, "StageA", "Sector01", -1.0);
    List<Integer> sectorOps =
        dispatch(handler, undamaged, channel, changeSectorPacket(GATE_TO_SECTOR02));
    check(sectorOps.contains(OP_CLOCK), "alive -1.0 HP 0xD753 same-stage emits frames: " + sectorOps);
    check("Sector02".equals(undamaged.combatSector()), "alive -1.0 HP transitions to Sector02");
    check(undamaged.gate().isOpen(), "alive -1.0 HP opens LoadingGate");

    Session damaged = newClearedDungeonSession(ctx, channel, "StageA", "Sector01", 500.0);
    List<Integer> crossOps =
        dispatch(handler, damaged, channel, changeSectorPacket(GATE_TO_STAGE_B));
    check(crossOps.contains(OP_START_STAGE) && crossOps.contains(OP_CLOCK),
        "alive 500.0 HP 0xD753 cross-stage emits StartStage and clock: " + crossOps);
    check("StageB".equals(damaged.currentStage()) && !damaged.villageEntry(),
        "alive 500.0 HP transitions to StageB");
    check(damaged.gate().isOpen(), "alive 500.0 HP opens LoadingGate");
  }

  private static void testDeadPlayerCanReturnVillage(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) {
    Session dead = newClearedDungeonSession(ctx, channel, "StageA", "Sector01", 0.0);
    List<Integer> ops = dispatch(handler, dead, channel, new Packet(OP_RETURN_VILLAGE, new byte[0]));
    check(dead.villageEntry() && "VillageUnlocked".equals(dead.currentStage()),
        "dead player 0x943F transitions back to VillageUnlocked");
    check(dead.dungeonRunId() == null, "dead player 0x943F clears dungeonRunId");
    if (ops.contains(OP_RETURN_VILLAGE_OK)) {
      check(dead.gate().isOpen(), "dead player 0x943F opens LoadingGate when 0x2B67 succeeds");
    }
  }

  private static Session newClearedDungeonSession(
      GameContext ctx, EmbeddedChannel channel, String stageId, String sectorId, double hp) {
    Session session = newSelectedSession(ctx, channel, 1L);
    session.currentStage(stageId);
    session.combatSector(sectorId);
    session.villageEntry(false);
    session.dungeonRunId("run-" + stageId + "-" + hp);
    session.stageRoom().combat().enterSectorAfterGate(session, sectorId);
    session.clearedSectors().add(stageId + "/" + sectorId);
    org.jfzr.world.stage.StageWaveRuntime.Passage[] passage =
        new org.jfzr.world.stage.StageWaveRuntime.Passage[1];
    Throwable[] failed = new Throwable[1];
    channel.eventLoop().execute(() -> {
      try {
        byte[] actor = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0).putInt(session.playerSerial()).array();
        session.stageRoom().combat().noteFrame(session, 0, 0x1DD9, actor);
        session.stageRoom().waves().bind(session, ctx.stageInfos().catalog(), System.nanoTime());
        passage[0] = session.stageRoom().waves().passage(
            session, session.stageRoom().combat(), stageId, sectorId);
      } catch (Throwable ex) {
        failed[0] = ex;
      }
    });
    channel.runPendingTasks();
    if (failed[0] != null) {
      throw new RuntimeException("newClearedDungeonSession bind failed", failed[0]);
    }
    session.combatPlayerHp(hp);
    check(passage[0] == org.jfzr.world.stage.StageWaveRuntime.Passage.READY,
        "precondition: wave passage READY for " + stageId + "/" + sectorId + " got=" + passage[0]
            + " playerSerial=" + session.stageRoom().combat().playerSerial());
    return session;
  }

  private static Session newSelectedSession(GameContext ctx, EmbeddedChannel channel, long charId) {
    Session session = new Session("l138-dead-" + charId, channel, Stage.GAME);
    session.account("l138User");
    session.accountId(1L);
    ctx.sessions().claimAccountOwnership(session);
    var role = ctx.characters().findById(charId);
    check(role != null, "seeded character exists");
    session.selectCharacter(role);
    session.playerSerial(1001);
    session.dungeonDifficulty(1);
    return session;
  }

  private static Packet changeSectorPacket(String gateName) {
    var payload = ByteBuffer.allocate(4 + 2 * gateName.length()).order(ByteOrder.LITTLE_ENDIAN);
    payload.putShort((short) (gateName.length() + 1));
    gateName.chars().forEach(unit -> payload.putShort((short) unit));
    payload.putShort((short) 0);
    return checkedNativePacket(OP_CHANGE_SECTOR, payload.array());
  }

  private static Packet checkedNativePacket(int opcode, byte[] fields) {
    var wire = ByteBuffer.allocate(fields.length + 3).order(ByteOrder.LITTLE_ENDIAN);
    wire.put(fields).put((byte) 40);
    int length = FrameCodec.HEADER_LEN + wire.capacity();
    var prefix = ByteBuffer.allocate(length - 2).order(ByteOrder.LITTLE_ENDIAN);
    prefix.putShort((short) length).putShort((short) FrameCodec.HASH_NETSTREAM).putShort((short) opcode);
    prefix.put(wire.array(), 0, wire.position());
    int checksum = 0;
    for (byte input : prefix.array()) {
      checksum ^= (input & 255) << 8;
      for (int bit = 0; bit < 8; bit++) {
        int polynomial = (checksum & 32768) == 0 ? 0 : 0x8005;
        checksum = ((checksum << 1) ^ polynomial) & 65535;
      }
    }
    wire.put((byte) (checksum >>> 8)).put((byte) checksum);
    return new Packet(opcode, wire.array());
  }

  private static Packet stepInWarpGatePacket(String playerName, boolean stepIn, String gateId) {
    byte[] body = new PacketWriter()
        .bytes(RoleListBuilder.wstr(playerName))
        .u8(stepIn ? 1 : 0)
        .bytes(RoleListBuilder.wstr(gateId))
        .toByteArray();
    return new Packet(OP_STEP_IN_WARP_GATE, body);
  }

  private static List<Integer> invokeCrossStage(
      GameHandler handler, Session session, EmbeddedChannel channel,
      String fromStage, String fromSector, String fromGate, StageInfoDao.Destination dest)
      throws Exception {
    Class<?> crossStage = Class.forName("org.jfzr.handler.CrossStageTransfer");
    Method useLink = crossStage.getDeclaredMethod(
        "useCrossStageLink", GameHandler.class, Session.class,
        String.class, String.class, String.class, StageInfoDao.Destination.class);
    useLink.setAccessible(true);
    Throwable[] thrown = new Throwable[1];
    channel.eventLoop().execute(() -> {
      try {
        useLink.invoke(null, handler, session, fromStage, fromSector, fromGate, dest);
      } catch (Throwable ex) {
        thrown[0] = ex;
      }
    });
    channel.runPendingTasks();
    if (thrown[0] != null) {
      throw new RuntimeException("useCrossStageLink failed", thrown[0]);
    }
    return drainOpcodes(channel);
  }

  private static boolean tryAcquireEntry(Session session) throws Exception {
    Method m = Class.forName("org.jfzr.handler.StageLifecycleRouter")
        .getDeclaredMethod("tryAcquireEntry", Session.class);
    m.setAccessible(true);
    return (boolean) m.invoke(null, session);
  }

  private static boolean isEntryInProgress(Session session) throws Exception {
    Method m = Class.forName("org.jfzr.handler.StageLifecycleRouter")
        .getDeclaredMethod("isEntryInProgress", Session.class);
    m.setAccessible(true);
    return (boolean) m.invoke(null, session);
  }

  private static void clearEntryInProgress(Session session) throws Exception {
    Method m = Class.forName("org.jfzr.handler.StageLifecycleRouter")
        .getDeclaredMethod("clearEntryInProgress", Session.class);
    m.setAccessible(true);
    m.invoke(null, session);
  }

  private static List<Integer> dispatch(
      GameHandler handler, Session session, EmbeddedChannel channel, Packet packet) {
    channel.eventLoop().execute(() -> handler.onPacket(session, packet));
    channel.runPendingTasks();
    return drainOpcodes(channel);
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

  private static void seedTempDb(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorRebirthPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, DefaultActionId TEXT, LocationId TEXT, TeamId TEXT)");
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
      s.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER, slot TEXT, item_id TEXT, equip_id INTEGER DEFAULT 0, instance_id INTEGER DEFAULT 0, enhance INTEGER DEFAULT 0, PRIMARY KEY(character_id, slot))");
      s.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, item_row_id INTEGER, item_serial INTEGER DEFAULT 0, item_serial_hi INTEGER DEFAULT 0, equipped INTEGER DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
      s.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)");
      s.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY, _parent_type TEXT, Id TEXT, ClassType TEXT, Rank TEXT, Level INTEGER, DeltaLevel INTEGER, RaceId TEXT, src_file TEXT, Unhitable TEXT, Ignorable TEXT, AiScript TEXT, HpGaugeLine TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS NamedNpc(row_id INTEGER PRIMARY KEY, Id TEXT, BaseNpcId TEXT, Rank TEXT, Ignorable TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS RaceInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS npc_vital_default(npc_id TEXT PRIMARY KEY, absolute_hp REAL, hp_rate REAL, little_hp INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS npc_vital_race(race_id TEXT PRIMARY KEY, hp_rate REAL)");

      seedStageAndPortalFixtures(s);
    }
  }

  private static void seedStageAndPortalFixtures(Statement s) throws Exception {
    s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','VillageUnlocked'),('warp_spawn_margin','1.0'),('stage_license.level_unlock','false')");
    s.execute("INSERT OR IGNORE INTO role_protocol_scene_rule VALUES('scale_x','1.0'),('scale_y','1.0'),('scale_z','1.0'),('object_type','1'),('collision_group','1'),('team','PLAYER'),('direction_x','0.0'),('direction_y','0.0'),('direction_z','1.0')");
    s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test'),('CHALLENGE',2,'test')");
    s.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1','','(1.0,1.0,1.0)')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'StageA','STAGE','Sector01','(0,0)','(0,0,4,4)','100','100','5','false','false','0','1','false','(1,60)','','')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(2,'StageB','STAGE','Sector01','(1,2)','(0,0,4,4)','100','100','5','false','false','0','1','false','(1,60)','','')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(3,'VillageUnlocked','VILLAGE','Sector01','(3,4)','(0,0,8,8)','0','0','1','false','false','0','1','false','','','')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(1,'StageInfo','1','0','Sector01','(0,0,0)','(0,0,0)','sector_a1','false')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(2,'StageInfo','1','1','Sector02','(10,0,0)','(10,0,0)','sector_a2','true')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(3,'StageInfo','2','0','Sector01','(0,0,0)','(0,0,0)','sector_b1','false')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(4,'StageInfo','3','0','Sector01','(0,0,0)','(0,0,0)','sector_v1','false')");
    s.execute("INSERT OR IGNORE INTO PopInfo VALUES(1,'Sector','1','Apple::Sdb::Sector','0','TestGoblin','(2,0,2)','(0,0,1)','','','1')");
    s.execute("INSERT OR IGNORE INTO PopInfo VALUES(2,'Sector','2','Apple::Sdb::Sector','0','TestGoblin','(12,0,2)','(0,0,1)','','','NPC')");
    s.execute("INSERT OR IGNORE INTO PopInfo VALUES(3,'Sector','3','Apple::Sdb::Sector','0','TestGoblinB','(2,0,2)','(0,0,1)','','','NPC')");
    s.execute("INSERT OR IGNORE INTO Npc VALUES(1,'','TestGoblin','Normal','Normal',10,0,'Goblin','','false','false','GoblinAi','')");
    s.execute("INSERT OR IGNORE INTO npc_vital_default VALUES('TestGoblin',1000.0,1.0,0)");
    // Sector WarpGates (for StagePortals/CrossStageTransfer validation & spawn)
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(1,'Sector','1','Apple::Sdb::Sector','0','GateToSector02','(4,0,0)','(1,0,0)','2.0','','','')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(2,'Sector','2','Apple::Sdb::Sector','0','GateBack01','(8,0,0)','(-1,0,0)','2.0','','','')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(3,'Sector','1','Apple::Sdb::Sector','1','GateToStageB','(0,0,4)','(0,0,1)','2.0','','','')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(4,'Sector','3','Apple::Sdb::Sector','0','GateFromStageA','(1,0,1)','(0,0,1)','2.0','','','')");
    // Same-stage link: StageA/Sector01/GateToSector02 <-> StageA/Sector02/GateBack01
    s.execute("INSERT OR IGNORE INTO WarpGateLinkInfo VALUES(10,'StageInfo','1','0')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(11,'WarpGateLinkInfo','10','','0','','','','','StageA','Sector01','GateToSector02')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(12,'WarpGateLinkInfo','10','','1','','','','','StageA','Sector02','GateBack01')");
    // Cross-stage link: StageA/Sector01/GateToStageB <-> StageB/Sector01/GateFromStageA
    s.execute("INSERT OR IGNORE INTO WarpGateLinkInfo VALUES(20,'StageInfo','1','1')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(21,'WarpGateLinkInfo','20','','0','','','','','StageA','Sector01','GateToStageB')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(22,'WarpGateLinkInfo','20','','1','','','','','StageB','Sector01','GateFromStageA')");

    s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('StageA','NORMAL'),('StageB','NORMAL')");
    s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point) VALUES(1,'l138User','x',0)");
    s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(1,1,0,'HeroL138',1,5,0,100)");
    s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(1,1,'VillageUnlocked')");
    s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'StageA','NORMAL',1,0,'TEST')");
    s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'StageB','NORMAL',2,0,'TEST')");
  }

  private static void seedTempResources(Path root) throws Exception {
    Path formulaDir = Files.createDirectories(root.resolve("Common/Script/Formula"));
    Path stageDir = Files.createDirectories(root.resolve("Common/Database/Stage"));
    Path dbDir = Files.createDirectories(root.resolve("Common/Database"));
    Path buffDir = Files.createDirectories(dbDir.resolve("Buff"));
    StringBuilder npcStatusLua = new StringBuilder();
    for (String stat : List.of(
        "MaxHp", "AttackPower", "Armor", "HitRating", "CriticalRating",
        "EvadeCriticalRating", "DamageFloatingRange", "EvadeRating",
        "Resist_Fire", "Resist_Ice", "Resist_Elec", "Resist_Dark", "Resist_Poison")) {
      npcStatusLua.append("NpcStatus[\"").append(stat).append("\"][1].Basis = 100;\n");
      npcStatusLua.append("NpcStatus[\"").append(stat).append("\"][10].Basis = 100;\n");
      npcStatusLua.append("NpcStatus[\"").append(stat).append("\"].Basis = 100;\n");
      npcStatusLua.append("NpcStatus[\"").append(stat).append("\"].Increment = 1;\n");
      npcStatusLua.append("NpcStatus[\"").append(stat).append("\"].Normal = 1.0;\n");
    }
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), npcStatusLua.toString());
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"), "RequiredArmorList[1] = 10;\n");
    Files.writeString(buffDir.resolve("StageBuff.xml"), "<allm><Buffs/></allm>\n");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<allm><StatusDeltaInfos/></allm>\n");
    Files.writeString(
        stageDir.resolve("StageA.xml"),
        "<allm><Stage><item type=\"Apple::Sdb::StageInfo\">"
            + "<Id value=\"StageA\"/><StageType value=\"STAGE\"/><StartingSectorId value=\"Sector01\"/>"
            + "<Sectors>"
            + "<item type=\"Apple::Sdb::Sector\"><Id value=\"Sector01\"/><SectorPath value=\"sector_a1\"/><SectorCenterPosition value=\"(0,0,0)\"/>"
            + "<WarpGates>"
            + "<item type=\"Apple::Sdb::WarpGate\"><Id value=\"GateToSector02\"/><Position value=\"(4,0)\"/><Direction value=\"(1,0,0)\"/><Radius value=\"2.0\"/></item>"
            + "<item type=\"Apple::Sdb::WarpGate\"><Id value=\"GateToStageB\"/><Position value=\"(0,4)\"/><Direction value=\"(0,0,1)\"/><Radius value=\"2.0\"/></item>"
            + "</WarpGates></item>"
            + "<item type=\"Apple::Sdb::Sector\"><Id value=\"Sector02\"/><SectorPath value=\"sector_a2\"/><SectorCenterPosition value=\"(10,0,0)\"/>"
            + "<PopInfos>"
            + "<item type=\"Apple::Sdb::SectorInfo::PopInfo\"><NpcId value=\"TestGoblin\"/><Position value=\"(12,0,2)\"/><Direction value=\"(0,0,1)\"/><TeamId value=\"NPC\"/></item>"
            + "</PopInfos>"
            + "<WarpGates>"
            + "<item type=\"Apple::Sdb::WarpGate\"><Id value=\"GateBack01\"/><Position value=\"(8,0)\"/><Direction value=\"(-1,0,0)\"/><Radius value=\"2.0\"/></item>"
            + "</WarpGates></item>"
            + "</Sectors>"
            + "<WarpGateLinkInfos><item type=\"Apple::Sdb::WarpGateLinkInfo\"><Warpgates>"
            + "<item type=\"Apple::Sdb::WarpGate\"><StageId value=\"StageA\"/><SectorId value=\"Sector01\"/><WarpGateId value=\"GateToSector02\"/></item>"
            + "<item type=\"Apple::Sdb::WarpGate\"><StageId value=\"StageA\"/><SectorId value=\"Sector02\"/><WarpGateId value=\"GateBack01\"/></item>"
            + "</Warpgates></item></WarpGateLinkInfos>"
            + "</item></Stage></allm>\n");
    Files.writeString(
        stageDir.resolve("StageB.xml"),
        "<allm><Stage><item type=\"Apple::Sdb::StageInfo\">"
            + "<Id value=\"StageB\"/><StageType value=\"STAGE\"/><StartingSectorId value=\"Sector01\"/>"
            + "<Sectors>"
            + "<item type=\"Apple::Sdb::Sector\"><Id value=\"Sector01\"/><SectorPath value=\"sector_b1\"/><SectorCenterPosition value=\"(0,0,0)\"/>"
            + "<PopInfos>"
            + "<item type=\"Apple::Sdb::SectorInfo::PopInfo\"><NpcId value=\"TestGoblinB\"/><Position value=\"(2,0,2)\"/><Direction value=\"(0,0,1)\"/><TeamId value=\"NPC\"/></item>"
            + "</PopInfos>"
            + "<WarpGates>"
            + "<item type=\"Apple::Sdb::WarpGate\"><Id value=\"GateFromStageA\"/><Position value=\"(1,1)\"/><Direction value=\"(0,0,1)\"/><Radius value=\"2.0\"/></item>"
            + "</WarpGates></item>"
            + "</Sectors></item></Stage></allm>\n");
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/><StatusIncreaseRate>"
            + "<item><key value=\"MaxHp\"/><value value=\"1.0\"/></item>"
            + "</StatusIncreaseRate></item></StageDifficultySettings></allm>\n");
    StringBuilder floors = new StringBuilder();
    for (int floor = 1; floor <= 20; floor++) {
      floors.append("<item><key value=\"").append(floor)
          .append("\"/><value><NpcStatusBonus/><RewardId value=\"R1\"/></value></item>");
    }
    Files.writeString(
        dbDir.resolve("ChaosTowerInfo_CN.xml"),
        "<allm><ChaosTowerInfo>"
            + "<StageId value=\"ChaosTower_Rank\"/><Enable value=\"true\"/><NpcLevel value=\"10\"/>"
            + "<CandidateStageInfos>"
            + "<item><key value=\"StageA\"/><value value=\"Sector01\"/></item>"
            + "<item><key value=\"StageA\"/><value value=\"Sector02\"/></item>"
            + "</CandidateStageInfos>"
            + "<FloorInfos><item><key value=\"1\"/><value>" + floors + "</value></item></FloorInfos>"
            + "<RewardTable><item><key value=\"R1\"/><value><item><key value=\"Gold\"/><value value=\"10\"/></item></value></item></RewardTable>"
            + "<SelectBuffListOnFloor/><BuffTable/>"
            + "</ChaosTowerInfo></allm>\n");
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

  private static void deleteTempDir(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (java.io.IOException ex) {
          throw new java.io.UncheckedIOException(ex);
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
