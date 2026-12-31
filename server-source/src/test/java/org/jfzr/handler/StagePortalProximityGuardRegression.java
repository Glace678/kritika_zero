// 【模块职责】无头自包含回归测试：验证 StagePortals 门禁距离校验在 0xD753、0x75AA、0x65D5、ChaosTower 与 SQLite 回退下的全链路生效。
// 【上游入口与下游输出】通过临时 SQLite 与可选 Stage XML 目录驱动真实 GameHandler、StageSectorRouter 与 StagePortals。
// 【线程模型与不变量】全部资源与通道隔离在临时目录并在 finally 清理，不依赖外部私有资源包或正式数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整门禁容差、门坐标回退或离门语义时，同步补齐正反例并重跑本类。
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
import org.jfzr.world.stage.StagePortals;

public final class StagePortalProximityGuardRegression {
  private static int checks;

  private StagePortalProximityGuardRegression() {}

  private static void check(boolean ok, String label) {
    checks++;
    if (!ok) {
      throw new AssertionError("StagePortalProximityGuardRegression failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    System.setProperty("jfzr.extraSwitchFrames", "false");
    System.clearProperty(StagePortals.GATE_REACH_TOLERANCE_PROPERTY);
    try {
      testReachToleranceAndPureGeometry();
      testWithStageGraphXml();
      testSqliteFallbackWithoutStageGraphXml();
      System.out.println("PASS StagePortalProximityGuardRegression checks=" + checks);
    } finally {
      System.clearProperty(StagePortals.GATE_REACH_TOLERANCE_PROPERTY);
    }
  }

  private static void testReachToleranceAndPureGeometry() {
    System.clearProperty(StagePortals.GATE_REACH_TOLERANCE_PROPERTY);
    check(StagePortals.reachTolerance() == 6.0, "default tolerance must be 6.0");

    System.setProperty(StagePortals.GATE_REACH_TOLERANCE_PROPERTY, "4.5");
    check(StagePortals.reachTolerance() == 4.5, "custom tolerance must be honored");

    for (String bad : List.of("-0.1", "NaN", "Infinity", "-Infinity", "not-a-number")) {
      System.setProperty(StagePortals.GATE_REACH_TOLERANCE_PROPERTY, bad);
      boolean threw = false;
      try {
        StagePortals.reachTolerance();
      } catch (IllegalArgumentException expected) {
        threw = true;
      }
      check(threw, "invalid tolerance must fail-fast: " + bad);
    }
    System.clearProperty(StagePortals.GATE_REACH_TOLERANCE_PROPERTY);

    check(StagePortals.withinGateReach(10.0, 20.0, 3.0, 10.0, 29.0, 6.0),
        "exact radius + tolerance boundary allowed");
    check(!StagePortals.withinGateReach(10.0, 20.0, 3.0, 10.0, 29.01, 6.0),
        "beyond radius + tolerance rejected");
    check(StagePortals.withinGateReach(0.0, 0.0, null, 8.0, 0.0, 6.0),
        "null radius uses DEFAULT_GATE_RADIUS=2.0");
    check(!StagePortals.withinGateReach(0.0, 0.0, null, 8.01, 0.0, 6.0),
        "beyond DEFAULT_GATE_RADIUS + tolerance rejected");

    SdbSectorReader.Gate originGate = new SdbSectorReader.Gate(0, "OriginGate", "(0,0)", "(0,0,1)", "2.0");
    check(!StagePortals.withinGateReach(originGate, null, 6.0),
        "null scenePosition must be rejected even for gate at (0,0)");
    check(StagePortals.withinGateReach(originGate, new float[] {5.0f, 150.0f, 0.0f}, 6.0),
        "2D planar distance must ignore vertical Y slope/jump offset");
  }

  private static void testWithStageGraphXml() throws Exception {
    Path dir = Files.createTempDirectory("portal-proximity-xml-");
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext ctx = null;
    try {
      seedResources(dir, true);
      var config = buildConfig(dir.resolve("test.db"), dir.toString());
      var db = new Database(config.databasePath(), SoloBalance.VANILLA);
      seedDb(db);
      ctx = constructContext(config, db);
      check(ctx.stageInfos().catalog().stage("Village01") != null, "Village01 StageGraph loaded");
      check(ctx.stageInfos().catalog().stage("Stage01") != null, "Stage01 StageGraph loaded");

      GameHandler handler = new GameHandler(ctx);
      verify0xD753SameStageAndCrossStage(handler, ctx, channel);
      verify0xD753ChaosTower(handler, ctx, channel);
      verify0x75AAStepInAndOut(handler, ctx, channel, db);
      verify0x65D5VillageGate(handler, ctx, channel);
    } finally {
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      }
      deleteTree(dir);
    }
  }

  private static void testSqliteFallbackWithoutStageGraphXml() throws Exception {
    Path dir = Files.createTempDirectory("portal-proximity-sqlite-");
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext ctx = null;
    try {
      seedResources(dir, false);
      var config = buildConfig(dir.resolve("test.db"), dir.toString());
      var db = new Database(config.databasePath(), SoloBalance.VANILLA);
      seedDb(db);
      ctx = constructContext(config, db);
      check(ctx.stageInfos().catalog().stage("Village01") == null, "Village01 StageGraph absent in SQLite fallback");
      check(ctx.stageInfos().catalog().stage("Stage01") == null, "Stage01 StageGraph absent in SQLite fallback");

      GameHandler handler = new GameHandler(ctx);

      // 0x65D5 in SQLite fallback: Village01/Sector01/StageStartWarpGate01 at (10,20) radius=3.0 -> limit=9.0
      Session villageSession = newSession(ctx, channel);
      villageSession.currentStage("Village01");
      villageSession.combatSector("Sector01");
      villageSession.villageEntry(true);
      villageSession.identityFrameSent(true);
      villageSession.scenePosition(new float[] {10.0f, 0.0f, 29.5f}); // dist 9.5 > 9.0
      StageSectorRouter.onEnterPopStageWarpGate(handler, villageSession, build0x65D5("StageStartWarpGate01"));
      check(!villageSession.villageGateEntered() && drainOpcodes(channel).isEmpty(),
          "SQLite fallback 0x65D5 rejects out-of-range coordinate");

      villageSession.scenePosition(new float[] {10.0f, 12.0f, 28.5f}); // dist 8.5 <= 9.0
      StageSectorRouter.onEnterPopStageWarpGate(handler, villageSession, build0x65D5("StageStartWarpGate01"));
      check(villageSession.villageGateEntered() && !drainOpcodes(channel).isEmpty(),
          "SQLite fallback 0x65D5 allows in-range coordinate using SdbSectorReader radius");

      // 0x75AA in SQLite fallback: Stage01/Sector01/WarpGateS2 at (10,20) radius=3.0 -> limit=9.0
      Session stepSession = newSession(ctx, channel);
      stepSession.currentStage("Stage01");
      stepSession.combatSector("Sector01");
      stepSession.villageEntry(false);
      stepSession.scenePosition(new float[] {10.0f, 0.0f, 30.0f}); // dist 10.0 > 9.0
      StageSectorRouter.onStepInWarpGate(handler, stepSession, build0x75AA("HeroProx", true, "WarpGateS2"));
      check(!drainOpcodes(channel).contains(25479)
          && StageSectorRouter.activeWarpGateState(1L, "Stage01", "Sector01") == null,
          "SQLite fallback 0x75AA rejects out-of-range stepIn=true");

      stepSession.scenePosition(new float[] {10.0f, 0.0f, 28.5f}); // dist 8.5 <= 9.0
      StageSectorRouter.onStepInWarpGate(handler, stepSession, build0x75AA("HeroProx", true, "WarpGateS2"));
      check(drainOpcodes(channel).contains(25479)
          && StageSectorRouter.activeWarpGateState(1L, "Stage01", "Sector01") != null,
          "SQLite fallback 0x75AA allows in-range stepIn=true");

      stepSession.scenePosition(new float[] {100.0f, 0.0f, 100.0f});
      StageSectorRouter.onStepInWarpGate(handler, stepSession, build0x75AA("HeroProx", false, "WarpGateS2"));
      check(drainOpcodes(channel).contains(25479)
          && StageSectorRouter.activeWarpGateState(1L, "Stage01", "Sector01") == null,
          "SQLite fallback 0x75AA allows stepIn=false after moving out of range");

      // 0xD753 cross-stage in SQLite fallback: Village01/Sector01/WarpGateCross at (30,40) radius=3.0 -> limit=9.0
      Session warpSession = newSession(ctx, channel);
      warpSession.currentStage("Village01");
      warpSession.combatSector("Sector01");
      warpSession.villageEntry(true);
      warpSession.dungeonDifficulty(1);
      warpSession.scenePosition(new float[] {30.0f, 0.0f, 49.5f}); // dist 9.5 > 9.0
      runInLoop(channel, () -> StageSectorRouter.onChangeSector(handler, warpSession, build0xD753("WarpGateCross")));
      check("Village01".equals(warpSession.currentStage()) && drainOpcodes(channel).isEmpty(),
          "SQLite fallback 0xD753 rejects out-of-range cross-stage warp");

      warpSession.scenePosition(new float[] {30.0f, 0.0f, 48.5f}); // dist 8.5 <= 9.0
      runInLoop(channel, () -> StageSectorRouter.onChangeSector(handler, warpSession, build0xD753("WarpGateCross")));
      check("Stage02".equals(warpSession.currentStage()) && !drainOpcodes(channel).isEmpty(),
          "SQLite fallback 0xD753 allows in-range cross-stage warp");
      StageLifecycleRouter.clearEntryInProgress(warpSession);
    } finally {
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      }
      deleteTree(dir);
    }
  }

  private static void verify0xD753SameStageAndCrossStage(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) {
    check("WarpGateS2".equals(StagePortals.requestedGate(build0xD753("WarpGateS2"))),
        "0xD753 packet fixture must decode WarpGateS2");
    // Same-stage sector change: Stage01/Sector01/WarpGateS2 at (10,20) radius=2.0 -> limit=8.0
    Session s1 = newSession(ctx, channel);
    s1.currentStage("Stage01");
    s1.combatSector("Sector01");
    s1.villageEntry(false);
    s1.dungeonRunId("run-same-stage");
    s1.stageRoom().combat().enterSectorAfterGate(s1, "Sector01");
    setCombatPlayerSerial(s1);
    s1.clearedSectors().add("Stage01/Sector01");
    runInLoop(channel, () -> s1.stageRoom().waves().bind(s1, ctx.stageInfos().catalog(), System.nanoTime()));
    runInLoop(channel, () -> {
      var p = s1.stageRoom().waves().passage(s1, s1.stageRoom().combat(), "Stage01", "Sector01");
      check(p == org.jfzr.world.stage.StageWaveRuntime.Passage.READY, "s1 passage ready: " + p);
    });
    s1.scenePosition(null);
    runInLoop(channel, () -> StageSectorRouter.onChangeSector(handler, s1, build0xD753("WarpGateS2")));
    check("Sector01".equals(s1.combatSector()) && drainOpcodes(channel).isEmpty(),
        "0xD753 same-stage rejects null scenePosition");

    s1.scenePosition(new float[] {10.0f, 0.0f, 28.1f}); // dist 8.1 > 8.0
    runInLoop(channel, () -> StageSectorRouter.onChangeSector(handler, s1, build0xD753("WarpGateS2")));
    check("Sector01".equals(s1.combatSector()) && drainOpcodes(channel).isEmpty(),
        "0xD753 same-stage rejects out-of-range position");

    s1.scenePosition(new float[] {10.0f, 42.0f, 28.0f}); // dist 8.0 == 8.0, Y=42 slope
    runInLoop(channel, () -> StageSectorRouter.onChangeSector(handler, s1, build0xD753("WarpGateS2")));
    check("Sector02".equals(s1.combatSector()) && !drainOpcodes(channel).isEmpty(),
        "0xD753 same-stage allows in-range position");

    // Cross-stage transfer: Stage01/Sector01/WarpGateCross at (30,40) radius=2.0 -> limit=8.0
    Session s2 = newSession(ctx, channel);
    s2.currentStage("Stage01");
    s2.combatSector("Sector01");
    s2.villageEntry(false);
    s2.dungeonDifficulty(1);
    s2.dungeonRunId("run-cross-stage");
    s2.stageRoom().combat().enterSectorAfterGate(s2, "Sector01");
    setCombatPlayerSerial(s2);
    s2.clearedSectors().add("Stage01/Sector01");
    runInLoop(channel, () -> s2.stageRoom().waves().bind(s2, ctx.stageInfos().catalog(), System.nanoTime()));
    s2.scenePosition(null);
    runInLoop(channel, () -> StageSectorRouter.onChangeSector(handler, s2, build0xD753("WarpGateCross")));
    check("Stage01".equals(s2.currentStage()) && drainOpcodes(channel).isEmpty(),
        "0xD753 cross-stage rejects null scenePosition");

    s2.scenePosition(new float[] {0.0f, 0.0f, 0.0f});
    runInLoop(channel, () -> StageSectorRouter.onChangeSector(handler, s2, build0xD753("WarpGateCross")));
    check("Stage01".equals(s2.currentStage()) && drainOpcodes(channel).isEmpty(),
        "0xD753 cross-stage rejects out-of-range position");

    s2.scenePosition(new float[] {33.0f, 0.0f, 44.0f}); // dist 5.0 <= 8.0
    runInLoop(channel, () -> StageSectorRouter.onChangeSector(handler, s2, build0xD753("WarpGateCross")));
    check("Stage02".equals(s2.currentStage()) && !drainOpcodes(channel).isEmpty(),
        "0xD753 cross-stage allows in-range position");
    StageLifecycleRouter.clearEntryInProgress(s2);
  }

  private static void verify0xD753ChaosTower(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) throws Exception {
    ChaosTower tower = buildTwoFloorTower();
    Session session = newSession(ctx, channel);
    session.currentStage(ChaosTower.ID);
    session.combatSector("Sector01");
    session.villageEntry(false);
    session.stageRoom().combat().tower(tower);
    session.stageRoom().combat().enterSectorAfterGate(session, "Sector01");
    markTowerFloorCleared(session);
    check(session.stageRoom().combat().towerMayAdvance(), "tower fixture must allow advancing");

    // Floor 1 source is Stage01/Sector01 with WarpGateS2 at (10,20) radius=2.0 -> limit=8.0
    session.scenePosition(null);
    StageSectorRouter.onChangeSector(handler, session, build0xD753("WarpGateS2"));
    check(tower.number() == 1 && drainOpcodes(channel).isEmpty(),
        "advanceTower rejects null scenePosition without advancing floor");

    session.scenePosition(new float[] {50.0f, 0.0f, 50.0f});
    StageSectorRouter.onChangeSector(handler, session, build0xD753("WarpGateS2"));
    check(tower.number() == 1 && drainOpcodes(channel).isEmpty(),
        "advanceTower rejects out-of-range position without advancing floor");

    session.scenePosition(new float[] {12.0f, 0.0f, 22.0f}); // dist ~2.83 <= 8.0
    StageSectorRouter.onChangeSector(handler, session, build0xD753("WarpGateS2"));
    check(tower.number() == 2 && !drainOpcodes(channel).isEmpty(),
        "advanceTower allows in-range position and advances floor");
  }

  private static void verify0x75AAStepInAndOut(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel, Database db) throws Exception {
    Session session = newSession(ctx, channel);
    session.currentStage("Stage01");
    session.combatSector("Sector01");
    session.villageEntry(false);
    StageWarpPresence.clearCharacter(db, session);

    // 1. Out-of-range stepIn=true rejected
    session.scenePosition(new float[] {90.0f, 0.0f, 90.0f});
    StageSectorRouter.onStepInWarpGate(handler, session, build0x75AA("HeroProx", true, "WarpGateS2"));
    check(!drainOpcodes(channel).contains(25479), "0x75AA out-of-range stepIn=true sends no reply");
    check(StageSectorRouter.activeWarpGateState(1L, "Stage01", "Sector01") == null,
        "0x75AA out-of-range stepIn=true does not set ACTIVE");
    check(presenceRowCount(db) == 0, "0x75AA out-of-range stepIn=true writes 0 DB rows");

    // 2. Cold-start stepIn=false without ACTIVE rejected even when near gate
    session.scenePosition(new float[] {10.0f, 0.0f, 20.0f});
    StageSectorRouter.onStepInWarpGate(handler, session, build0x75AA("HeroProx", false, "WarpGateS2"));
    check(!drainOpcodes(channel).contains(25479), "0x75AA cold-start stepIn=false rejected");
    check(presenceRowCount(db) == 0, "0x75AA cold-start stepIn=false writes 0 DB rows");

    // 3. In-range stepIn=true succeeds and sets ACTIVE
    StageSectorRouter.onStepInWarpGate(handler, session, build0x75AA("HeroProx", true, "WarpGateS2"));
    check(drainOpcodes(channel).contains(25479), "0x75AA in-range stepIn=true sends reply");
    var active = StageSectorRouter.activeWarpGateState(1L, "Stage01", "Sector01");
    check(active != null && "WarpGateS2".equals(active.gateId()) && active.stepIn(),
        "0x75AA in-range stepIn=true records ACTIVE");

    // 4. Move out of gate range and send stepIn=false -> cleans ACTIVE
    session.scenePosition(new float[] {120.0f, 0.0f, 120.0f});
    StageSectorRouter.onStepInWarpGate(handler, session, build0x75AA("HeroProx", false, "WarpGateS2"));
    check(drainOpcodes(channel).contains(25479), "0x75AA out-of-range stepIn=false with matching ACTIVE succeeds");
    check(StageSectorRouter.activeWarpGateState(1L, "Stage01", "Sector01") == null,
        "0x75AA stepIn=false clears ACTIVE");

    // 5. Repeat stepIn=false with no ACTIVE -> rejected
    StageSectorRouter.onStepInWarpGate(handler, session, build0x75AA("HeroProx", false, "WarpGateS2"));
    check(!drainOpcodes(channel).contains(25479), "0x75AA stepIn=false after clear is rejected");
    StageWarpPresence.clearCharacter(db, session);
  }

  private static void verify0x65D5VillageGate(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) {
    Session session = newSession(ctx, channel);
    session.currentStage("Village01");
    session.combatSector("Sector01");

    // 1. Non-village session rejected
    session.villageEntry(false);
    session.identityFrameSent(true);
    session.scenePosition(new float[] {10.0f, 0.0f, 20.0f});
    StageSectorRouter.onEnterPopStageWarpGate(handler, session, build0x65D5("StageStartWarpGate01"));
    check(session.gateReturnPoint() == null && drainOpcodes(channel).isEmpty(),
        "0x65D5 rejects non-village session");

    // 2. Village session before identityFrameSent rejected
    session.villageEntry(true);
    session.identityFrameSent(false);
    StageSectorRouter.onEnterPopStageWarpGate(handler, session, build0x65D5("StageStartWarpGate01"));
    check(session.gateReturnPoint() == null && drainOpcodes(channel).isEmpty(),
        "0x65D5 rejects unready village session");

    // 3. Forged gate with valid prefix rejected
    session.identityFrameSent(true);
    StageSectorRouter.onEnterPopStageWarpGate(handler, session, build0x65D5("WarpGateForged99"));
    check(!session.villageGateEntered() && drainOpcodes(channel).isEmpty(),
        "0x65D5 rejects forged gate with WarpGate prefix");

    // 4. Null scenePosition rejected
    session.scenePosition(null);
    StageSectorRouter.onEnterPopStageWarpGate(handler, session, build0x65D5("StageStartWarpGate01"));
    check(!session.villageGateEntered() && drainOpcodes(channel).isEmpty(),
        "0x65D5 rejects null scenePosition");

    // 5. Out-of-range village position rejected
    session.scenePosition(new float[] {100.0f, 0.0f, 100.0f});
    StageSectorRouter.onEnterPopStageWarpGate(handler, session, build0x65D5("StageStartWarpGate01"));
    check(!session.villageGateEntered() && drainOpcodes(channel).isEmpty(),
        "0x65D5 rejects out-of-range village position");

    // 6. Valid in-range village gate allowed
    session.scenePosition(new float[] {13.0f, 0.0f, 24.0f}); // dist 5.0 <= 8.0
    StageSectorRouter.onEnterPopStageWarpGate(handler, session, build0x65D5("StageStartWarpGate01"));
    check(session.villageGateEntered() && !drainOpcodes(channel).isEmpty(),
        "0x65D5 allows valid in-range village gate and publishes licenses");
  }

  private static ChaosTower buildTwoFloorTower() throws Exception {
    Class<?> roomClass = Class.forName("org.jfzr.combat.ChaosTower$Room");
    Constructor<?> roomCtor = roomClass.getDeclaredConstructor(
        ChaosTower.Source.class, List.class, List.class, List.class, float[].class);
    roomCtor.setAccessible(true);
    var gate = new SdbSectorReader.Gate(0, "WarpGateS2", "(10,20)", "(0,0,1)", "2.0");
    Object room1 = roomCtor.newInstance(
        new ChaosTower.Source("Stage01", "Sector01"),
        List.of(), List.of(), List.of(gate), new float[] {0.0f, 0.0f, 0.0f});
    Object room2 = roomCtor.newInstance(
        new ChaosTower.Source("Stage02", "Sector01"),
        List.of(), List.of(), List.of(), new float[] {1.0f, 0.0f, 2.0f});
    var floor = new ChaosTower.Floor(1.0, 1.0, 0.0, "");
    var plan = new ChaosTower.Plan(
        1, List.of(), Map.of(1, List.of(floor, floor)), null, Map.of());
    Constructor<ChaosTower> towerCtor = ChaosTower.class.getDeclaredConstructor(
        List.class, List.class, int.class, ChaosTower.Plan.class);
    towerCtor.setAccessible(true);
    ChaosTower tower = towerCtor.newInstance(List.of(floor, floor), List.of(room1, room2), 1, plan);
    Field deliveredField = ChaosTower.class.getDeclaredField("delivered");
    deliveredField.setAccessible(true);
    deliveredField.setBoolean(tower, true);
    return tower;
  }

  private static Session newSession(GameContext ctx, EmbeddedChannel channel) {
    Session session = new Session("prox-test", channel, Stage.GAME);
    session.account("proxUser");
    session.accountId(1L);
    ctx.sessions().claimAccountOwnership(session);
    var role = ctx.characters().findById(1L);
    check(role != null, "seeded character exists");
    session.selectCharacter(role);
    session.playerSerial(1001);
    return session;
  }

  private static Packet build0xD753(String gateName) {
    var payload = ByteBuffer.allocate(4 + 2 * gateName.length()).order(ByteOrder.LITTLE_ENDIAN);
    payload.putShort((short) (gateName.length() + 1));
    gateName.chars().forEach(ch -> payload.putShort((short) ch));
    payload.putShort((short) 0);
    byte[] fields = payload.array();
    var wire = ByteBuffer.allocate(fields.length + 3).order(ByteOrder.LITTLE_ENDIAN);
    wire.put(fields).put((byte) 40);
    int length = FrameCodec.HEADER_LEN + wire.capacity();
    var prefix = ByteBuffer.allocate(length - 2).order(ByteOrder.LITTLE_ENDIAN);
    prefix.putShort((short) length).putShort((short) FrameCodec.HASH_NETSTREAM).putShort((short) 0xD753);
    prefix.put(wire.array(), 0, wire.position());
    int checksum = 0;
    for (byte b : prefix.array()) {
      checksum ^= (b & 255) << 8;
      for (int bit = 0; bit < 8; bit++) {
        int poly = (checksum & 32768) == 0 ? 0 : 0x8005;
        checksum = ((checksum << 1) ^ poly) & 65535;
      }
    }
    wire.put((byte) (checksum >>> 8)).put((byte) checksum);
    return new Packet(0xD753, wire.array());
  }

  private static Packet build0x75AA(String playerName, boolean stepIn, String gateName) {
    byte[] body = new PacketWriter()
        .bytes(RoleListBuilder.wstr(playerName))
        .u8(stepIn ? 1 : 0)
        .bytes(RoleListBuilder.wstr(gateName))
        .toByteArray();
    return new Packet(0x75AA, body);
  }

  private static Packet build0x65D5(String gateName) {
    byte[] text = (gateName + "\0").getBytes(StandardCharsets.UTF_16LE);
    ByteBuffer buf = ByteBuffer.allocate(2 + text.length).order(ByteOrder.LITTLE_ENDIAN);
    buf.putShort((short) (gateName.length() + 1));
    buf.put(text);
    return new Packet(0x65D5, buf.array());
  }

  private static int presenceRowCount(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      if (!StageSectorRouter.tableExists(conn, "character_location_effect_state")) {
        return 0;
      }
      try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM character_location_effect_state WHERE character_id=1")) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void seedResources(Path dir, boolean includeStageXml) throws Exception {
    Path formula = dir.resolve("Common/Script/Formula");
    Files.createDirectories(formula);
    Path repoFormula = Path.of("resource-minimal/Common/Script/Formula");
    if (Files.isDirectory(repoFormula)) {
      try (var stream = Files.list(repoFormula)) {
        for (Path src : stream.toList()) {
          if (Files.isRegularFile(src)) {
            Files.copy(src, formula.resolve(src.getFileName()));
          }
        }
      }
    } else {
      Files.writeString(formula.resolve("formula.lua"), "-- minimal formula\n");
    }
    Path dbDir = Files.createDirectories(dir.resolve("Common/Database"));
    Path stageDir = Files.createDirectories(dbDir.resolve("Stage"));
    Files.writeString(stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/>"
            + "<StatusIncreaseRate><item><key value=\"MaxHp\"/><value value=\"1.0\"/></item></StatusIncreaseRate>"
            + "</item></StageDifficultySettings></allm>");
    Files.writeString(dbDir.resolve("FontConfig_zh-Hans.txt"), "TEST_KEY\t测试\n");
    Files.writeString(dbDir.resolve("GeneralInfo.xml"), "<allm><GeneralInfo><DefaultLicenses/></GeneralInfo></allm>");
    Files.writeString(dbDir.resolve("NpcGaugeUnitValueByLevelInfo.xml"),
        "<allm><Levels><item><key value=\"10\"/><value value=\"100\"/></item></Levels></allm>");
    Files.writeString(dbDir.resolve("ArmorGaugeInfo.xml"), "<allm><Armor><item><Id value=\"SUPER_ARMOR\"/></item></Armor></allm>");
    Files.writeString(dbDir.resolve("ToughnessGaugeInfo.xml"),
        "<allm><ToughnessGaugeInfo><item><Id value=\"DEFAULT\"/>"
            + "<ArmorIcons><item><MaxToughnessGaugeValue value=\"100\"/></item></ArmorIcons>"
            + "</item></ToughnessGaugeInfo></allm>");
    Path buffDir = Files.createDirectories(dbDir.resolve("Buff"));
    Files.writeString(buffDir.resolve("StageBuff.xml"), "<allm><Buffs/></allm>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<allm><StatusDeltaInfos/></allm>");
    if (!includeStageXml) {
      return;
    }
    Files.writeString(stageDir.resolve("Village01.xml"), village01Xml(), StandardCharsets.UTF_8);
    Files.writeString(stageDir.resolve("Stage01.xml"), stage01Xml(), StandardCharsets.UTF_8);
    Files.writeString(stageDir.resolve("Stage02.xml"), stage02Xml(), StandardCharsets.UTF_8);
  }

  private static String village01Xml() {
    return """
        <?xml version="1.0" encoding="utf-8"?>
        <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="Village01"/>
          <StageType value="VILLAGE"/>
          <StartingSectorId value="Sector01"/>
          <Sectors>
            <item type="Apple::Sdb::Sector">
              <Id value="Sector01"/>
              <SectorPath value="village01_s1"/>
              <IsBossSector value="false"/>
              <SectorCenterPosition value="(10,0,20)"/>
              <WarpGates>
                <item>
                  <Id value="StageStartWarpGate01"/>
                  <Position value="(10,20)"/>
                  <Direction value="(0,0,1)"/>
                  <Radius value="2.0"/>
                </item>
              </WarpGates>
            </item>
          </Sectors>
        </item></Stage></allm>
        """;
  }

  private static String stage01Xml() {
    return """
        <?xml version="1.0" encoding="utf-8"?>
        <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="Stage01"/>
          <StageType value="STAGE"/>
          <StartingSectorId value="Sector01"/>
          <Sectors>
            <item type="Apple::Sdb::Sector">
              <Id value="Sector01"/>
              <SectorPath value="stage01_s1"/>
              <IsBossSector value="false"/>
              <SectorCenterPosition value="(0,0,0)"/>
              <WarpGates>
                <item>
                  <Id value="WarpGateS2"/>
                  <Position value="(10,20)"/>
                  <Direction value="(0,0,1)"/>
                  <Radius value="2.0"/>
                </item>
                <item>
                  <Id value="WarpGateCross"/>
                  <Position value="(30,40)"/>
                  <Direction value="(0,0,1)"/>
                  <Radius value="2.0"/>
                </item>
              </WarpGates>
            </item>
            <item type="Apple::Sdb::Sector">
              <Id value="Sector02"/>
              <SectorPath value="stage01_s2"/>
              <IsBossSector value="true"/>
              <SectorCenterPosition value="(0,0,0)"/>
              <WarpGates>
                <item>
                  <Id value="WarpGateS1"/>
                  <Position value="(0,0)"/>
                  <Direction value="(0,0,1)"/>
                  <Radius value="2.0"/>
                </item>
              </WarpGates>
              <PopInfos>
                <item type="Apple::Sdb::SectorInfo::PopInfo">
                  <NpcId value="TestGoblin"/>
                  <Position value="(2,2)"/>
                  <Direction value="(0,0,1)"/>
                  <TeamId value="NPC"/>
                </item>
              </PopInfos>
            </item>
          </Sectors>
          <WarpGateLinkInfos>
            <item>
              <Warpgates>
                <item><StageId value="Stage01"/><SectorId value="Sector01"/><WarpGateId value="WarpGateS2"/></item>
                <item><StageId value="Stage01"/><SectorId value="Sector02"/><WarpGateId value="WarpGateS1"/></item>
              </Warpgates>
            </item>
          </WarpGateLinkInfos>
        </item></Stage></allm>
        """;
  }

  private static String stage02Xml() {
    return """
        <?xml version="1.0" encoding="utf-8"?>
        <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="Stage02"/>
          <StageType value="STAGE"/>
          <StartingSectorId value="Sector01"/>
          <Sectors>
            <item type="Apple::Sdb::Sector">
              <Id value="Sector01"/>
              <SectorPath value="stage02_s1"/>
              <IsBossSector value="true"/>
              <SectorCenterPosition value="(0,0,0)"/>
              <WarpGates>
                <item>
                  <Id value="WarpGateIn"/>
                  <Position value="(0,0)"/>
                  <Direction value="(0,0,1)"/>
                  <Radius value="2.0"/>
                </item>
              </WarpGates>
              <PopInfos>
                <item type="Apple::Sdb::SectorInfo::PopInfo">
                  <NpcId value="TestGoblin"/>
                  <Position value="(2,2)"/>
                  <Direction value="(0,0,1)"/>
                  <TeamId value="NPC"/>
                </item>
              </PopInfos>
            </item>
          </Sectors>
        </item></Stage></allm>
        """;
  }

  private static void seedDb(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, Id TEXT, Position TEXT, Direction TEXT, Radius TEXT, StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, DefaultActionId TEXT, LocationId TEXT, TeamId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, DefaultQuest TEXT)");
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
      s.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER NOT NULL,slot TEXT NOT NULL,equip_id INTEGER NOT NULL,source TEXT,note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP,instance_id INTEGER,PRIMARY KEY(character_id,slot))");
      s.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY,item_def_id TEXT NOT NULL,name_key TEXT,name_cn TEXT,icon_path TEXT,mesh_path TEXT,item_level INTEGER,grade TEXT,equip_category TEXT,equip_part TEXT,base_status_id TEXT,drop_model_category TEXT,attack_power REAL,uid_lo INTEGER,uid_mid INTEGER,uid_hi INTEGER,src_file TEXT,note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      s.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
      s.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)");
      s.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");

      s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','Village01'),('warp_spawn_margin','1.0'),('stage_license.level_unlock','false')");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test')");
      s.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1','')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'Village01','VILLAGE','Sector01','(10,20)','(0,0,4,4)','0','0','1','false','false','0','1','false','','','')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(2,'Stage01','STAGE','Sector01','(0,0)','(0,0,4,4)','100','100','5','false','false','0','1','false','(1,60)','','')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(3,'Stage02','STAGE','Sector01','(0,0)','(0,0,4,4)','100','100','5','false','false','0','1','false','(1,60)','','')");

      s.execute("INSERT OR IGNORE INTO Sector VALUES(1,'StageInfo','1','0','Sector01','(10,0,20)','village01_s1','false')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(2,'StageInfo','2','0','Sector01','(0,0,0)','stage01_s1','false')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(3,'StageInfo','2','1','Sector02','(0,0,0)','stage01_s2','true')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(4,'StageInfo','3','0','Sector01','(0,0,0)','stage02_s1','true')");

      // SDB-format WarpGate rows with _parent_type='Apple::Sdb::Sector' and Radius='3.0'
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(101,'Sector','1','Apple::Sdb::Sector','0','StageStartWarpGate01','(10,20)','(0,0,1)','3.0','','','')");
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(106,'Sector','1','Apple::Sdb::Sector','1','WarpGateCross','(30,40)','(0,0,1)','3.0','','','')");
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(102,'Sector','2','Apple::Sdb::Sector','0','WarpGateS2','(10,20)','(0,0,1)','3.0','','','')");
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(103,'Sector','2','Apple::Sdb::Sector','1','WarpGateCross','(30,40)','(0,0,1)','3.0','','','')");
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(104,'Sector','3','Apple::Sdb::Sector','0','WarpGateS1','(0,0)','(0,0,1)','3.0','','','')");
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(105,'Sector','4','Apple::Sdb::Sector','0','WarpGateIn','(0,0)','(0,0,1)','3.0','','','')");

      // Cross-stage links: Stage01/Sector01/WarpGateCross & Village01/Sector01/WarpGateCross -> Stage02/Sector01/WarpGateIn
      s.execute("INSERT OR IGNORE INTO WarpGateLinkInfo VALUES(201,'StageInfo','2','0')");
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(301,'WarpGateLinkInfo','201','Apple::Sdb::WarpGateLinkInfo','0','','','','','Stage01','Sector01','WarpGateCross')");
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(302,'WarpGateLinkInfo','201','Apple::Sdb::WarpGateLinkInfo','1','','','','','Stage02','Sector01','WarpGateIn')");
      s.execute("INSERT OR IGNORE INTO WarpGateLinkInfo VALUES(202,'StageInfo','1','0')");
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(303,'WarpGateLinkInfo','202','Apple::Sdb::WarpGateLinkInfo','0','','','','','Village01','Sector01','WarpGateCross')");
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(304,'WarpGateLinkInfo','202','Apple::Sdb::WarpGateLinkInfo','1','','','','','Stage02','Sector01','WarpGateIn')");

      s.execute("INSERT OR IGNORE INTO PopInfo VALUES(1,'Sector','3','Apple::Sdb::Sector','0','TestGoblin','(2,2)','(0,0,1)','','','NPC')");
      s.execute("INSERT OR IGNORE INTO PopInfo VALUES(2,'Sector','4','Apple::Sdb::Sector','0','TestGoblin','(2,2)','(0,0,1)','','','NPC')");

      s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('Stage01','NORMAL'),('Stage02','NORMAL')");
      s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point) VALUES(1,'proxUser','x',0)");
      s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(1,1,0,'HeroProx',1,5,0,100)");
      s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(1,1,'Village01')");
      s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'Stage01','NORMAL',1,0,'TEST'),(1,'Stage02','NORMAL',2,0,'TEST')");
    }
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

  private static void markTowerFloorCleared(Session session) {
    try {
      Field sectorsField = org.jfzr.protocol.StageCombatState.class.getDeclaredField("sectors");
      sectorsField.setAccessible(true);
      Object sectors = sectorsField.get(session.stageRoom().combat());
      Field clearedField = sectors.getClass().getDeclaredField("cleared");
      clearedField.setAccessible(true);
      clearedField.setBoolean(sectors, true);
    } catch (Exception ex) {
      throw new AssertionError("failed to mark tower floor cleared", ex);
    }
  }

  private static void setCombatPlayerSerial(Session session) {
    try {
      Field f = org.jfzr.protocol.StageCombatState.class.getDeclaredField("playerSerial");
      f.setAccessible(true);
      f.setInt(session.stageRoom().combat(), session.playerSerial());
    } catch (Exception ex) {
      throw new AssertionError("failed to set combat playerSerial", ex);
    }
  }

  private static void runInLoop(EmbeddedChannel channel, Runnable action) {
    channel.eventLoop().execute(action);
    channel.runPendingTasks();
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

  private static void deleteTree(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
        }
      });
    }
  }
}
