// 【模块职责】无头回归测试：验证 StageSectorRouter 主入口门距校验、离门放行、混沌塔源扇区校验、空坐标拒放与静态门回退。
// 【上游入口与下游输出】直接驱动 StageSectorRouter、StagePortals 与隔离临时 SQLite/StageGraph 资源目录。
// 【线程模型与不变量】全部临时资源目录、数据库与 EmbeddedChannel 隔离在 /tmp 下并在 finally 清理。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整门距容差、踏门前置开关或混沌塔切层守卫时同步更新并运行本测试。

package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.ChaosTower;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StagePortals;
import org.jfzr.world.stage.WaveDependencies;

public final class StagePortalReachGuardRegression {
  private static int checks;

  private StagePortalReachGuardRegression() {}

  private static void check(boolean ok, String label) {
    checks++;
    if (!ok) {
      throw new AssertionError("StagePortalReachGuardRegression failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.extraSwitchFrames", "false");
    Path tempDir = Files.createTempDirectory("stage-portal-reach-guard-");
    Path resDir = tempDir.resolve("resource");
    Path dbPath = tempDir.resolve("test.db");
    writeStageFixtures(resDir);
    ServerConfig config = buildConfig(dbPath, resDir.toString());
    Database db = new Database(config.databasePath(), SoloBalance.VANILLA);
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext ctx = null;
    try {
      seedDatabase(db);
      ctx = constructContext(config, db);
      GameHandler handler = new GameHandler(ctx);
      Session session = newSession(ctx, channel);
      testHasGatePositionPrimitive();
      testStepInReachAndOutOfReach(ctx, handler, session, channel, db);
      testStepOutAllowedBeyondReach(handler, session, channel, db);
      testChangeSectorReachAndPresenceGuard(ctx, handler, session, channel, db);
      testChaosTowerSourceReachGuard(handler, session, channel, db);
      testNullPositionFailClosedAndStaticGateFallback(ctx, handler, session, channel, db);
      System.out.println("PASS StagePortalReachGuardRegression checks=" + checks);
    } finally {
      System.clearProperty("jfzr.stage.requireWarpPresence");
      System.clearProperty("jfzr.stage.portalReachTolerance");
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteTree(tempDir);
    }
  }

  private static void testHasGatePositionPrimitive() {
    var validGate = new StageGraph.Gate("G1", new StageGraph.Point(10.0, 20.0), new StageGraph.Vector(0, 0, 1), 2.0);
    var nullPosGate = new StageGraph.Gate("GNull", null, new StageGraph.Vector(0, 0, 1), 2.0);
    var nanPosGate = new StageGraph.Gate("GNaN", new StageGraph.Point(Double.NaN, 0.0), new StageGraph.Vector(0, 0, 1), 2.0);
    var sector = new StageGraph.Sector("S1", "Map1", false, 0.0, null,
        Map.of("G1", validGate, "GNull", nullPosGate, "GNaN", nanPosGate),
        List.of(), Map.of(), new WaveDependencies(List.of(), List.of(), Set.of(), Set.of(), Set.of()));
    var graph = new StageGraph("fixture", "S", "STAGE", "", 1, "S1", 0, -1, 0, 0.0, 0,
        Set.of(), Map.of(), Map.of(), Set.of("normal"), Map.of("S1", sector), List.of());
    check(StagePortals.hasGatePosition(graph, "S1", "G1"), "finite gate position returns true");
    check(!StagePortals.hasGatePosition(graph, "S1", "GNull"), "null gate position returns false");
    check(!StagePortals.hasGatePosition(graph, "S1", "GNaN"), "NaN gate position returns false");
    check(!StagePortals.hasGatePosition(graph, "S1", "Missing"), "missing gate returns false");
    check(!StagePortals.hasGatePosition(null, "S1", "G1"), "null graph returns false");
  }

  private static void testStepInReachAndOutOfReach(
      GameContext ctx, GameHandler handler, Session session, EmbeddedChannel channel, Database db)
      throws Exception {
    prepareDungeonSector(ctx, session, channel, "ReachStage", "S1");
    StageWarpPresence.clearCharacter(db, session);

    session.scenePosition(new float[] {10.0f, 0.0f, 24.6f});
    runOnLoop(channel, () -> StageSectorRouter.onStepInWarpGate(handler, session, stepInPacket("HeroReach", true, "Gate1")));
    check(!drainOpcodes(channel).contains(25479), "out-of-reach 0x75AA(stepIn=true) emits no 25479");
    check(StageSectorRouter.activeWarpGateState(1L, "ReachStage", "S1") == null,
        "out-of-reach 0x75AA(stepIn=true) does not activate warp state");
    check(countWarpRows(db, 1L) == 0,
        "out-of-reach 0x75AA(stepIn=true) writes no DB rows");

    session.scenePosition(new float[] {10.0f, 0.0f, 24.5f});
    runOnLoop(channel, () -> StageSectorRouter.onStepInWarpGate(handler, session, stepInPacket("HeroReach", true, "Gate1")));
    check(drainOpcodes(channel).contains(25479), "in-reach boundary 0x75AA(stepIn=true) emits 25479");
    var active = StageSectorRouter.activeWarpGateState(1L, "ReachStage", "S1");
    check(active != null && active.stepIn() && "Gate1".equals(active.gateId()),
        "in-reach 0x75AA(stepIn=true) updates activeWarpGateState");
    check(queryInt(db, "SELECT step_in FROM character_location_effect_state WHERE character_id=1 AND gate_id='Gate1'") == 1,
        "in-reach 0x75AA(stepIn=true) persists step_in=1");

    session.scenePosition(new float[] {100.0f, 0.0f, 100.0f});
    runOnLoop(channel, () -> StageSectorRouter.onStepInWarpGate(handler, session, stepInPacket("HeroReach", true, "Gate1")));
    check(!drainOpcodes(channel).contains(25479), "far-away 0x75AA(stepIn=true) rejected even after prior step-in");
  }

  private static void testStepOutAllowedBeyondReach(
      GameHandler handler, Session session, EmbeddedChannel channel, Database db) throws Exception {
    session.scenePosition(new float[] {80.0f, 0.0f, 80.0f});
    runOnLoop(channel, () -> StageSectorRouter.onStepInWarpGate(handler, session, stepInPacket("HeroReach", false, "Gate1")));
    check(drainOpcodes(channel).contains(25479), "step-out beyond gate reach still emits 25479");
    check(StageSectorRouter.activeWarpGateState(1L, "ReachStage", "S1") == null,
        "step-out beyond gate reach clears activeWarpGateState");
    check(queryInt(db, "SELECT step_in FROM character_location_effect_state WHERE character_id=1 AND gate_id='Gate1'") == 0,
        "step-out beyond gate reach persists step_in=0");
  }

  private static void testChangeSectorReachAndPresenceGuard(
      GameContext ctx, GameHandler handler, Session session, EmbeddedChannel channel, Database db)
      throws Exception {
    prepareDungeonSector(ctx, session, channel, "ReachStage", "S1");
    StageWarpPresence.clearCharacter(db, session);

    session.scenePosition(new float[] {90.0f, 0.0f, 90.0f});
    runOnLoop(channel, () -> StageSectorRouter.onChangeSector(handler, session, changeSectorPacket("Gate1")));
    check("S1".equals(session.combatSector()), "out-of-reach 0xD753 does not switch sector");
    check(drainOpcodes(channel).isEmpty(), "out-of-reach 0xD753 sends no transition packets");

    System.setProperty("jfzr.stage.requireWarpPresence", "true");
    try {
      session.scenePosition(new float[] {10.5f, 0.0f, 20.5f});
      runOnLoop(channel, () -> StageSectorRouter.onChangeSector(handler, session, changeSectorPacket("Gate1")));
      check("S1".equals(session.combatSector()),
          "strict warp presence blocks 0xD753 without active 0x75AA");
      check(drainOpcodes(channel).isEmpty(), "strict warp presence block sends no packets");

      runOnLoop(channel, () -> StageSectorRouter.onStepInWarpGate(handler, session, stepInPacket("HeroReach", true, "Gate1")));
      check(drainOpcodes(channel).contains(25479), "in-reach 0x75AA prepares strict warp presence");

      Packet movePkt = changeSectorPacket("Gate1");
      check("Gate1".equals(StagePortals.requestedGate(movePkt)),
          "0xD753 packet decodes Gate1, got=" + StagePortals.requestedGate(movePkt));
      Object[] passageBox = new Object[1];
      runOnLoop(channel, () -> passageBox[0] = session.stageRoom().waves().passage(
          session, session.stageRoom().combat(), "ReachStage", "S1"));
      check(passageBox[0] == org.jfzr.world.stage.StageWaveRuntime.Passage.READY,
          "waves passage must be READY, got=" + passageBox[0]);
      check(ctx.stageInfos().destination("ReachStage", "S1", "Gate1", null) != null,
          "stageInfos destination S1/Gate1 must exist");
      runOnLoop(channel, () -> StageSectorRouter.onChangeSector(handler, session, movePkt));
      List<Integer> ops = drainOpcodes(channel);
      check("S2".equals(session.combatSector()), "in-reach 0xD753 with active presence switches to S2");
      check(!ops.isEmpty(), "successful 0xD753 emits transition packets");
      check(StageSectorRouter.activeWarpGateState(1L, "ReachStage", "S1") == null,
          "successful 0xD753 clears prior warp presence");
    } finally {
      System.clearProperty("jfzr.stage.requireWarpPresence");
    }

    finishSectorLoad(session);
    session.clearedSectors().add("ReachStage/S2");
    markSectorCleared(session.stageRoom().combat());
    session.scenePosition(new float[] {0.5f, 0.0f, 0.5f});
    runOnLoop(channel, () -> StageSectorRouter.onChangeSector(handler, session, changeSectorPacket("Gate2")));
    drainOpcodes(channel);
    check("S1".equals(session.combatSector()),
        "default mode allows direct in-reach 0xD753 without prior 0x75AA");
    finishSectorLoad(session);
  }

  private static void testChaosTowerSourceReachGuard(
      GameHandler handler, Session session, EmbeddedChannel channel, Database db) throws Exception {
    StageWarpPresence.clearCharacter(db, session);
    ChaosTower tower = buildTwoFloorTower();
    session.villageEntry(false);
    session.currentStage(ChaosTower.ID);
    session.combatSector("S1");
    finishSectorLoad(session);
    var room = session.stageRoom().combat();
    room.tower(tower);
    room.enterSectorAfterGate(session, "S1");
    markSectorCleared(room);
    check(room.hasTower() && room.towerMayAdvance(), "tower fixture ready to advance");
    check(tower.number() == 1, "tower starts on floor 1");

    session.scenePosition(new float[] {90.0f, 0.0f, 90.0f});
    runOnLoop(channel, () -> StageSectorRouter.onStepInWarpGate(handler, session, stepInPacket("HeroReach", true, "Gate1")));
    check(!drainOpcodes(channel).contains(25479), "tower out-of-reach 0x75AA rejected using source stage");
    runOnLoop(channel, () -> StageSectorRouter.onChangeSector(handler, session, changeSectorPacket("Gate1")));
    check(tower.number() == 1, "tower out-of-reach 0xD753 does not advance floor");
    check(drainOpcodes(channel).isEmpty(), "tower out-of-reach 0xD753 emits no packets");

    session.scenePosition(new float[] {10.5f, 0.0f, 20.5f});
    runOnLoop(channel, () -> StageSectorRouter.onStepInWarpGate(handler, session, stepInPacket("HeroReach", true, "Gate1")));
    check(drainOpcodes(channel).contains(25479), "tower in-reach 0x75AA accepted using source stage");
    check(StageSectorRouter.activeWarpGateState(1L, ChaosTower.ID, "S1") != null,
        "tower 0x75AA activates warp state under ChaosTower_Rank");

    runOnLoop(channel, () -> StageSectorRouter.onChangeSector(handler, session, changeSectorPacket("Gate1")));
    List<Integer> ops = drainOpcodes(channel);
    check(tower.number() == 2, "tower in-reach 0xD753 advances to floor 2");
    check("S2".equals(session.combatSector()), "tower advance updates combatSector to floor 2 source");
    check(ops.contains(39432), "tower advance emits geometry packet 39432: " + ops);
    check(StageSectorRouter.activeWarpGateState(1L, ChaosTower.ID, "S1") == null,
        "tower advance clears prior warp presence");
    room.tower(null);
    finishSectorLoad(session);
  }

  private static void testNullPositionFailClosedAndStaticGateFallback(
      GameContext ctx, GameHandler handler, Session session, EmbeddedChannel channel, Database db)
      throws Exception {
    prepareDungeonSector(ctx, session, channel, "ReachStage", "S1");
    StageWarpPresence.clearCharacter(db, session);
    session.scenePosition(null);

    runOnLoop(channel, () -> StageSectorRouter.onStepInWarpGate(handler, session, stepInPacket("HeroReach", true, "Gate1")));
    check(!drainOpcodes(channel).contains(25479), "null scenePosition rejects 0x75AA(stepIn=true) for StageGraph gate");
    runOnLoop(channel, () -> StageSectorRouter.onChangeSector(handler, session, changeSectorPacket("Gate1")));
    check("S1".equals(session.combatSector()), "null scenePosition rejects 0xD753 for StageGraph gate");
    check(drainOpcodes(channel).isEmpty(), "null scenePosition 0xD753 emits no packets");

    session.currentStage("StaticTown");
    session.combatSector("Sector01");
    session.villageEntry(true);
    session.scenePosition(null);
    finishSectorLoad(session);
    markSectorCleared(session.stageRoom().combat());

    runOnLoop(channel, () -> StageSectorRouter.onStepInWarpGate(handler, session, stepInPacket("HeroReach", true, "StaticGate01")));
    check(drainOpcodes(channel).contains(25479),
        "static SQLite gate without StageGraph coords still allows 0x75AA(stepIn=true)");
    check(StageSectorRouter.activeWarpGateState(1L, "StaticTown", "Sector01") != null,
        "static SQLite gate activates warp state");

    runOnLoop(channel, () -> StageSectorRouter.onChangeSector(handler, session, changeSectorPacket("StaticGate01")));
    List<Integer> ops = drainOpcodes(channel);
    check("StaticTown2".equals(session.currentStage()) && session.villageEntry(),
        "static SQLite cross-stage gate transitions to StaticTown2 without StageGraph coords");
    check(ops.contains(42021), "static cross-stage gate emits JoinVillage: " + ops);
    check(StageSectorRouter.activeWarpGateState(1L, "StaticTown", "Sector01") == null,
        "static cross-stage gate clears warp presence after transfer");
  }

  private static void runOnLoop(EmbeddedChannel channel, Runnable action) {
    Throwable[] failure = new Throwable[1];
    channel.eventLoop().execute(() -> {
      try {
        action.run();
      } catch (Throwable ex) {
        failure[0] = ex;
      }
    });
    channel.runPendingTasks();
    if (failure[0] != null) {
      throw new RuntimeException("Event loop action failed", failure[0]);
    }
  }

  private static void finishSectorLoad(Session session) {
    session.pendingSectorName(null);
    session.pendingSectorTail(null);
    if (session.gate() != null) {
      session.gate().discard("test");
    }
  }

  private static void prepareDungeonSector(
      GameContext ctx, Session session, EmbeddedChannel channel, String stageId, String sectorId)
      throws Exception {
    session.villageEntry(false);
    session.currentStage(stageId);
    session.combatSector(sectorId);
    session.dungeonRunId("reach-run-1");
    finishSectorLoad(session);
    var room = session.stageRoom().combat();
    Field serialField = room.getClass().getDeclaredField("playerSerial");
    serialField.setAccessible(true);
    serialField.setInt(room, session.playerSerial());
    room.tower(null);
    room.enterSectorAfterGate(session, sectorId);
    runOnLoop(channel, () -> session.stageRoom().waves().bind(session, ctx.stageInfos().catalog(), System.nanoTime()));
    session.clearedSectors().add(stageId + "/" + sectorId);
    markSectorCleared(room);
  }

  private static void markSectorCleared(org.jfzr.protocol.StageCombatState room) throws Exception {
    Field sectorsField = room.getClass().getDeclaredField("sectors");
    sectorsField.setAccessible(true);
    Object sectors = sectorsField.get(room);
    Field clearedField = sectors.getClass().getDeclaredField("cleared");
    clearedField.setAccessible(true);
    clearedField.setBoolean(sectors, true);
  }

  private static ChaosTower buildTwoFloorTower() throws Exception {
    Class<?> roomClass = Class.forName("org.jfzr.combat.ChaosTower$Room");
    Constructor<?> roomCtor = roomClass.getDeclaredConstructor(
        ChaosTower.Source.class, List.class, List.class, List.class, float[].class);
    roomCtor.setAccessible(true);
    Object room1 = roomCtor.newInstance(
        new ChaosTower.Source("ReachStage", "S1"),
        List.of(),
        List.of(),
        List.of(new SdbSectorReader.Gate(0, "Gate1", "(10,20)", "(0,0,1)", "2.0")),
        new float[] {0.0f, 0.0f, 0.0f});
    Object room2 = roomCtor.newInstance(
        new ChaosTower.Source("ReachStage", "S2"),
        List.of(),
        List.of(),
        List.of(new SdbSectorReader.Gate(0, "Gate2", "(0,0)", "(0,0,1)", "2.0")),
        new float[] {0.0f, 0.0f, 0.0f});
    var f1 = new ChaosTower.Floor(1.0, 1.0, 0.0, "R1");
    var f2 = new ChaosTower.Floor(1.0, 1.0, 0.0, "R2");
    Class<?> buffsClass = Class.forName("org.jfzr.combat.TowerBuffs");
    Constructor<ChaosTower.Plan> planCtor = ChaosTower.Plan.class.getDeclaredConstructor(
        int.class, List.class, Map.class, buffsClass, Map.class);
    planCtor.setAccessible(true);
    ChaosTower.Plan plan = planCtor.newInstance(1, List.of(), Map.of(1, List.of(f1, f2)), null, Map.of());
    Constructor<ChaosTower> towerCtor = ChaosTower.class.getDeclaredConstructor(
        List.class, List.class, int.class, ChaosTower.Plan.class);
    towerCtor.setAccessible(true);
    ChaosTower tower = towerCtor.newInstance(List.of(f1, f2), List.of(room1, room2), 1, plan);
    Field delivered = ChaosTower.class.getDeclaredField("delivered");
    delivered.setAccessible(true);
    delivered.setBoolean(tower, true);
    return tower;
  }

  private static Packet stepInPacket(String playerName, boolean stepIn, String gateId) {
    byte[] body = new PacketWriter()
        .bytes(RoleListBuilder.wstr(playerName))
        .u8(stepIn ? 1 : 0)
        .bytes(RoleListBuilder.wstr(gateId))
        .toByteArray();
    return new Packet(0x75AA, body);
  }

  private static Packet changeSectorPacket(String gateId) {
    byte[] payload = RoleListBuilder.wstr(gateId);
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int opcode = 0xD753;
    int crc = 0;
    for (int b : new int[] {total & 0xFF, (total >>> 8) & 0xFF, stream & 0xFF, (stream >>> 8) & 0xFF,
        opcode & 0xFF, (opcode >>> 8) & 0xFF}) {
      crc = crcStep(crc, b);
    }
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i] & 0xFF);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static int crcStep(int crc, int input) {
    int value = ((crc >>> 8) ^ (input & 0xFF)) << 8;
    for (int bit = 0; bit < 8; bit++) {
      value = ((value << 1) ^ ((value & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
    }
    return ((crc << 8) & 0xFFFF) ^ value;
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

  private static Session newSession(GameContext ctx, EmbeddedChannel channel) {
    Session session = new Session("reach-guard-test", channel, Stage.GAME);
    session.account("reachuser");
    session.accountId(1L);
    ctx.sessions().claimAccountOwnership(session);
    var role = ctx.characters().findById(1L);
    check(role != null, "seeded character exists");
    session.selectCharacter(role);
    session.playerSerial(1001);
    return session;
  }

  private static void writeStageFixtures(Path resDir) throws Exception {
    Path stageDir = resDir.resolve("Common/Database/Stage");
    Files.createDirectories(stageDir);
    String xml = """
        <?xml version="1.0" encoding="utf-8"?>
        <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="ReachStage"/>
          <StageType value="STAGE"/>
          <StartingSectorId value="S1"/>
          <Sectors>
            <item type="Apple::Sdb::Sector">
              <Id value="S1"/><SectorPath value="Map1"/><SectorCenterPosition value="(0,0,0)"/>
              <WarpGates><item><Id value="Gate1"/><Position value="(10,20)"/><Direction value="(0,0,1)"/><Radius value="2.0"/></item></WarpGates>
              <PopInfos><item type="Apple::Sdb::SectorInfo::PopInfo"><NpcId value="TestMob"/><Position value="(1,0)"/><Direction value="(0,0,1)"/><TeamId value="NPC"/></item></PopInfos>
            </item>
            <item type="Apple::Sdb::Sector">
              <Id value="S2"/><SectorPath value="Map2"/><SectorCenterPosition value="(0,0,0)"/>
              <WarpGates><item><Id value="Gate2"/><Position value="(0,0)"/><Direction value="(0,0,1)"/><Radius value="2.0"/></item></WarpGates>
              <PopInfos><item type="Apple::Sdb::SectorInfo::PopInfo"><NpcId value="TestMob"/><Position value="(1,0)"/><Direction value="(0,0,1)"/><TeamId value="NPC"/></item></PopInfos>
            </item>
          </Sectors>
          <WarpGateLinkInfos><item><Warpgates>
            <item><StageId value="ReachStage"/><SectorId value="S1"/><WarpGateId value="Gate1"/></item>
            <item><StageId value="ReachStage"/><SectorId value="S2"/><WarpGateId value="Gate2"/></item>
          </Warpgates></item></WarpGateLinkInfos>
        </item></Stage></allm>
        """;
    Files.writeString(stageDir.resolve("ReachStage.xml"), xml, StandardCharsets.UTF_8);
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

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0");
      for (String col : List.of("revive_stone INTEGER NOT NULL DEFAULT 0",
          "revive_stone_daily INTEGER NOT NULL DEFAULT 0", "revive_daily_date TEXT",
          "revive_stone_pccafe INTEGER NOT NULL DEFAULT 0", "daily_time TEXT")) {
        s.execute("ALTER TABLE game_character ADD COLUMN " + col);
      }
      s.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Position TEXT, Direction TEXT, StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS SectorSpecificEventInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Condition_SpecificConditionType TEXT, Condition_MonsterCount TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, BaseClass TEXT, BaseStatusId TEXT, EquipCategories TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))");
      s.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
      s.execute("CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS quest_stage_license_reward(stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL, source TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, LocationId TEXT, TeamId TEXT, DefaultActionId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER, slot INTEGER, equip_id TEXT, instance_id INTEGER, PRIMARY KEY(character_id, slot))");
      s.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER, item_id TEXT, item_row_id INTEGER DEFAULT 0, equipped INTEGER DEFAULT 0, item_serial INTEGER DEFAULT 0, item_serial_hi INTEGER DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id TEXT PRIMARY KEY, item_id TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id TEXT PRIMARY KEY)");
      s.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, on_notice INTEGER DEFAULT 0, notice_order INTEGER, PRIMARY KEY(character_id, quest_id))");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT, completed_at INTEGER, submitted_at INTEGER, archived_at INTEGER, PRIMARY KEY(character_id, quest_id))");
      s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','StaticTown'),('warp_spawn_margin','1.0'),('stage_license.level_unlock','false')");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test')");
      s.execute("INSERT OR IGNORE INTO ClassInfo(row_id, Id, ClassType, BaseClass) VALUES(1,'WARRIOR','1','')");
      s.execute("INSERT OR IGNORE INTO character_exp_curve VALUES(1,1000,'test')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'ReachStage','STAGE','S1','(0,0)','(0,0,4,4)','0','0','1','false','false','0','1','false','','','')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(2,'StaticTown','VILLAGE','Sector01','(1,2)','(0,0,4,4)','0','0','1','false','false','0','1','false','','','')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(3,'StaticTown2','VILLAGE','Sector01','(5,6)','(0,0,8,8)','0','0','1','false','false','0','1','false','','','')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(1,'StageInfo','1','0','S1','(0,0,0)','Map1','false')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(2,'StageInfo','1','1','S2','(0,0,0)','Map2','false')");
      s.execute("INSERT OR IGNORE INTO PopInfo VALUES(1,'Sector','1','Apple::Sdb::Sector','0','TestMob','(1,0)','(0,0,1)','','NPC','')");
      s.execute("INSERT OR IGNORE INTO PopInfo VALUES(2,'Sector','2','Apple::Sdb::Sector','0','TestMob','(1,0)','(0,0,1)','','NPC','')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(3,'StageInfo','2','0','Sector01','(1,0,2)','town1','false')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(4,'StageInfo','3','0','Sector01','(5,0,6)','town2','false')");
      s.execute("INSERT OR IGNORE INTO WarpGateLinkInfo VALUES(1,'StageInfo','2','0')");
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(1,'WarpGateLinkInfo','1','0','StaticGate01','(1,2)','(0,0,1)','StaticTown','Sector01','StaticGate01')");
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(2,'WarpGateLinkInfo','1','1','StaticGate01','(5,6)','(0,0,1)','StaticTown2','Sector01','StaticGate01')");
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(3,'Sector','4','0','StaticGate01','(5,6)','(0,0,1)','StaticTown2','Sector01','StaticGate01')");
      s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(1,'reachuser','x',0,0)");
      s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(1,1,0,'HeroReach',1,1,0,0)");
      s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(1,1,'StaticTown')");
    }
  }

  private static int countWarpRows(Database db, long characterId) throws Exception {
    try (Connection conn = db.open()) {
      if (!StageSectorRouter.tableExists(conn, "character_location_effect_state")) {
        return 0;
      }
      try (Statement st = conn.createStatement();
          ResultSet rs = st.executeQuery(
              "SELECT COUNT(*) FROM character_location_effect_state WHERE character_id=" + characterId)) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int queryInt(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
