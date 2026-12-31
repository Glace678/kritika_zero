// 【模块职责】定向验证 VillagePositionStream 与 VillageMotionFields 的全量移动校验、截断包保护与副本隔离。
// 【上游入口与下游输出】通过 EmbeddedChannel 构造城镇与副本会话，直接驱动 onMovementUplink 与编解码器并校验送达数与坐标副作用。
// 【线程模型与不变量】单线程控制合成纳秒时钟，断言被拒绝上行零副作用、同副本同组正常送达、不同副本绝对隔离。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整移动速率或坐标上限阈值时同步更新本回归用例的合法与越界边界断言。
package org.jfzr.net.aoi;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.game.VillageReturnSync;
import org.jfzr.net.aoi.VillagePositionStream.ActionSync;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class MovementValidationIsolationTest {
  private static final int MAP_TYPE_TAG = 52878;

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static Session makeSession(
      SessionManager sm, int charId, boolean village, String stage, String sector, float x, float z) {
    var ch = new EmbeddedChannel();
    var s = new Session("s-" + charId, ch, Stage.GAME);
    s.characterId(charId);
    s.playerSerial(100 + charId);
    s.villageEntry(village);
    s.currentStage(stage);
    s.combatSector(sector);
    s.identityFrameSent(true);
    s.villageASent(village);
    s.sceneIdentity(new RoleBusinessFrames.Scene(
        100 + charId, 1, 1, stage, x, 0f, z, 0f, 0f, 1f, 1f, 1f, 1f, charId, false, village));
    sm.add(s);
    return s;
  }

  private static void setStageRoom(Session session, Object room) throws Exception {
    Field actorsField = Session.class.getDeclaredField("actors");
    actorsField.setAccessible(true);
    Object actors = actorsField.get(session);
    Field roomField = actors.getClass().getDeclaredField("stageRoom");
    roomField.setAccessible(true);
    roomField.set(actors, room);
  }

  private static void shareStageRoom(Session host, Session guest) throws Exception {
    setStageRoom(guest, host.stageRoom());
  }

  @SuppressWarnings("unchecked")
  private static SpatialAoiGrid<Session> movementGridOf(VillagePositionStream stream) throws Exception {
    Field gridField = VillagePositionStream.class.getDeclaredField("movementGrid");
    gridField.setAccessible(true);
    return (SpatialAoiGrid<Session>) gridField.get(stream);
  }

  private static ActionSync sampleAction(int serial, float x, float y, float z, int clientTime) {
    return new ActionSync(
        serial, 11, 777, Map.of("k", "v"), x, y, z,
        (short) 1, (short) 0, (short) 0, (short) 1, clientTime, 123, 10, 50, false);
  }

  private static void testDungeonRoomIsolationAndPartySharing() throws Exception {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    var stream = new VillagePositionStream(
        sm, (p, pk) -> rx.computeIfAbsent(p.characterId(), k -> new ArrayList<>()).add(pk), clock::get, 10.0);

    Session soloA = makeSession(sm, 1, false, "Stg_01_01", "Sector_01", 0f, 0f);
    Session soloB = makeSession(sm, 2, false, "Stg_01_01", "Sector_01", 10f, 0f);
    check(soloA.stageRoom() != soloB.stageRoom(), "distinct sessions hold distinct StageRooms");

    Packet posA = VillagePositionStream.encodePositionSync(soloA.playerSerial(), new float[] {5f, 0f, 5f}, 10);
    Packet dirA = VillagePositionStream.encodeDirectionSync(
        soloA.playerSerial(), new float[] {6f, 0f, 6f}, (short) 1, (short) 0, (short) 1, (short) 0);
    Packet actA = VillagePositionStream.encodeActionSync(
        soloA.playerSerial(), sampleAction(soloA.playerSerial(), 7f, 0f, 7f, 10));

    check(stream.onMovementUplink(soloA, posA) == 0, "0xA8B2 isolated across distinct StageRooms");
    check(stream.onMovementUplink(soloA, dirA) == 0, "0x1379 isolated across distinct StageRooms");
    check(stream.onMovementUplink(soloA, actA) == 0, "0x66DC isolated across distinct StageRooms");
    check(rx.isEmpty(), "other dungeon instance received zero packets");

    Session teammate = makeSession(sm, 3, false, "Stg_01_01", "Sector_01", 12f, 0f);
    shareStageRoom(soloA, teammate);
    check(soloA.stageRoom() == teammate.stageRoom(), "party members share StageRoom");

    Packet posParty = VillagePositionStream.encodePositionSync(soloA.playerSerial(), new float[] {8f, 0f, 8f}, 20);
    Packet dirParty = VillagePositionStream.encodeDirectionSync(
        soloA.playerSerial(), new float[] {9f, 0f, 9f}, (short) 1, (short) 0, (short) 1, (short) 0);
    Packet actParty = VillagePositionStream.encodeActionSync(
        soloA.playerSerial(), sampleAction(soloA.playerSerial(), 10f, 0f, 10f, 20));

    check(stream.onMovementUplink(soloA, posParty) == 1, "0xA8B2 delivered to shared StageRoom teammate");
    check(stream.onMovementUplink(soloA, dirParty) == 1, "0x1379 delivered to shared StageRoom teammate");
    check(stream.onMovementUplink(soloA, actParty) == 1, "0x66DC delivered to shared StageRoom teammate");
    check(rx.get(3).size() == 3 && !rx.containsKey(2), "only same-StageRoom teammate received packets");
  }

  private static void testIdentityFrameGuard() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    var stream = new VillagePositionStream(
        sm, (p, pk) -> rx.computeIfAbsent(p.characterId(), k -> new ArrayList<>()).add(pk), clock::get, 10.0);

    Session sender = makeSession(sm, 1, true, "TownA", "S1", 0f, 0f);
    Session receiver = makeSession(sm, 2, true, "TownA", "S1", 10f, 0f);

    sender.identityFrameSent(false);
    Packet pkt1 = VillagePositionStream.encodePositionSync(sender.playerSerial(), new float[] {5f, 0f, 5f}, 10);
    check(stream.onMovementUplink(sender, pkt1) == 0, "sender with identityFrameSent=false rejected");
    check(Arrays.equals(sender.scenePosition(), new float[] {0f, 0f, 0f}), "rejected sender pos unchanged");

    sender.identityFrameSent(true);
    receiver.identityFrameSent(false);
    Packet pkt2 = VillagePositionStream.encodePositionSync(sender.playerSerial(), new float[] {6f, 0f, 6f}, 20);
    check(stream.onMovementUplink(sender, pkt2) == 0, "receiver with identityFrameSent=false excluded");
    check(rx.isEmpty(), "no packet delivered to uninitialized receiver");

    receiver.identityFrameSent(true);
    Packet pkt3 = VillagePositionStream.encodePositionSync(sender.playerSerial(), new float[] {7f, 0f, 7f}, 30);
    check(stream.onMovementUplink(sender, pkt3) == 1, "both identityFrameSent=true delivered");
  }

  private static void testCoordinateBoundsAndTeleportRejection() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    var stream = new VillagePositionStream(sm, (p, pk) -> {}, clock::get, 10.0);

    Session alice = makeSession(sm, 1, true, "TownA", "S1", 0f, 0f);
    makeSession(sm, 2, true, "TownA", "S1", 10f, 0f);
    float[] origin = new float[] {0f, 0f, 0f};

    float[][] badCoords = {
        {Float.NaN, 0f, 0f},
        {Float.POSITIVE_INFINITY, 0f, 0f},
        {Float.NEGATIVE_INFINITY, 0f, 0f},
        {1e30f, 0f, 0f},
        {0f, -1e30f, 0f},
        {50_000f, 0f, 50_000f},
        {0f, 50_000f, 0f},
    };
    int ts = 10;
    for (float[] bad : badCoords) {
      Packet posPkt = VillagePositionStream.encodePositionSync(alice.playerSerial(), bad, ts);
      check(stream.onMovementUplink(alice, posPkt) == 0, "bad 0xA8B2 rejected: " + Arrays.toString(bad));
      check(Arrays.equals(alice.scenePosition(), origin), "scenePosition untouched after bad 0xA8B2");

      Packet dirPkt = VillagePositionStream.encodeDirectionSync(
          alice.playerSerial(), bad, (short) 1, (short) 0, (short) 0, (short) 0);
      check(stream.onMovementUplink(alice, dirPkt) == 0, "bad 0x1379 rejected: " + Arrays.toString(bad));
      check(Arrays.equals(alice.scenePosition(), origin), "scenePosition untouched after bad 0x1379");

      Packet actPkt = VillagePositionStream.encodeActionSync(
          alice.playerSerial(), sampleAction(alice.playerSerial(), bad[0], bad[1], bad[2], ts));
      check(stream.onMovementUplink(alice, actPkt) == 0, "bad 0x66DC rejected: " + Arrays.toString(bad));
      check(Arrays.equals(alice.scenePosition(), origin), "scenePosition untouched after bad 0x66DC");
      ts += 10;
    }
  }

  private static void testTimestampMonotonicity() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    var stream = new VillagePositionStream(sm, (p, pk) -> {}, clock::get, 10.0);

    Session alice = makeSession(sm, 1, true, "TownA", "S1", 0f, 0f);
    makeSession(sm, 2, true, "TownA", "S1", 10f, 0f);

    Packet pos100 = VillagePositionStream.encodePositionSync(alice.playerSerial(), new float[] {2f, 0f, 2f}, 100);
    check(stream.onMovementUplink(alice, pos100) == 1, "initial 0xA8B2 timestamp accepted");

    clock.addAndGet(100_000_000L);
    Packet posEq = VillagePositionStream.encodePositionSync(alice.playerSerial(), new float[] {3f, 0f, 3f}, 100);
    check(stream.onMovementUplink(alice, posEq) == 1, "equal 0xA8B2 timestamp accepted");

    Packet posBack = VillagePositionStream.encodePositionSync(alice.playerSerial(), new float[] {4f, 0f, 4f}, 99);
    check(stream.onMovementUplink(alice, posBack) == 0, "regressing 0xA8B2 timestamp rejected");
    check(Arrays.equals(alice.scenePosition(), new float[] {3f, 0f, 3f}), "pos unchanged after regressing ts");

    Packet act50 = VillagePositionStream.encodeActionSync(
        alice.playerSerial(), sampleAction(alice.playerSerial(), 4f, 0f, 4f, 50));
    check(stream.onMovementUplink(alice, act50) == 1, "valid 0x66DC clientTime accepted independently of 0xA8B2");

    clock.addAndGet(100_000_000L);
    Packet actEq = VillagePositionStream.encodeActionSync(
        alice.playerSerial(), sampleAction(alice.playerSerial(), 5f, 0f, 5f, 50));
    check(stream.onMovementUplink(alice, actEq) == 1, "equal 0x66DC clientTime accepted");

    Packet actBack = VillagePositionStream.encodeActionSync(
        alice.playerSerial(), sampleAction(alice.playerSerial(), 6f, 0f, 6f, 49));
    check(stream.onMovementUplink(alice, actBack) == 0, "regressing 0x66DC clientTime rejected");
    check(Arrays.equals(alice.scenePosition(), new float[] {5f, 0f, 5f}), "pos unchanged after regressing action ts");

    stream.forget(alice);
    Packet posReset = VillagePositionStream.encodePositionSync(
        alice.playerSerial(), new float[] {6f, 0f, 6f}, 0xFFFF_FFFF);
    check(stream.onMovementUplink(alice, posReset) == 1, "forget resets MotionState and accepts 0xFFFF_FFFF baseline");
  }

  private static void testUnsigned32BitTimestampWraparound() {
    String prevInterval = System.setProperty("jfzr.p14.aoi.fanout.minIntervalMs", "0");
    try {
      SessionManager sm = new SessionManager();
      AtomicLong clock = new AtomicLong(1_000_000_000L);
      var stream = new VillagePositionStream(sm, (p, pk) -> {}, clock::get, 10.0);

      Session alice = makeSession(sm, 1, true, "TownA", "S1", 0f, 0f);
      makeSession(sm, 2, true, "TownA", "S1", 10f, 0f);

      int[] highAndWrapStamps = {
          0x8000_0000,
          0x8000_0001,
          0x8000_0010,
      };
      float stepX = 1f;
      for (int stamp : highAndWrapStamps) {
        clock.addAndGet(100_000_000L);
        Packet pos = VillagePositionStream.encodePositionSync(alice.playerSerial(), new float[] {stepX, 0f, 0f}, stamp);
        check(stream.onMovementUplink(alice, pos) == 1, "high-half 0xA8B2 accepted: 0x" + Integer.toHexString(stamp));
        Packet act = VillagePositionStream.encodeActionSync(
            alice.playerSerial(), sampleAction(alice.playerSerial(), stepX, 0f, 0.5f, stamp));
        check(stream.onMovementUplink(alice, act) == 1, "high-half 0x66DC accepted: 0x" + Integer.toHexString(stamp));
        stepX += 1f;
      }

      Packet posHighBack = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {stepX, 0f, 0f}, 0x8000_0005);
      check(stream.onMovementUplink(alice, posHighBack) == 0, "high-half 0xA8B2 regression rejected");
      Packet actHighBack = VillagePositionStream.encodeActionSync(
          alice.playerSerial(), sampleAction(alice.playerSerial(), stepX, 0f, 0.5f, 0x8000_0005));
      check(stream.onMovementUplink(alice, actHighBack) == 0, "high-half 0x66DC regression rejected");
      check(Arrays.equals(alice.scenePosition(), new float[] {3f, 0f, 0.5f}), "pos unchanged after high-half regression");

      int[] wrapSeqPos = {0xFFFF_FFFE, 0xFFFF_FFFF, 0x0000_0000, 0x0000_0001, 0x0000_0005};
      int[] wrapSeqAct = {0xFF7F_FFFE, 0xFF7F_FFFF, 0x0000_0000, 0x0000_0001, 0x0000_0005};
      for (int i = 0; i < wrapSeqPos.length; i++) {
        clock.addAndGet(100_000_000L);
        int posStamp = wrapSeqPos[i];
        int actStamp = wrapSeqAct[i];
        Packet pos = VillagePositionStream.encodePositionSync(alice.playerSerial(), new float[] {stepX, 0f, 0f}, posStamp);
        check(stream.onMovementUplink(alice, pos) == 1, "wraparound 0xA8B2 accepted: 0x" + Integer.toHexString(posStamp));
        Packet act = VillagePositionStream.encodeActionSync(
            alice.playerSerial(), sampleAction(alice.playerSerial(), stepX, 0f, 0.5f, actStamp));
        check(stream.onMovementUplink(alice, act) == 1, "wraparound 0x66DC accepted: 0x" + Integer.toHexString(actStamp));
        stepX += 1f;
      }

      float[] lastAcceptedPos = alice.scenePosition();
      Packet posWrapBack = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {stepX, 0f, 0f}, 0xFFFF_FFFE);
      check(stream.onMovementUplink(alice, posWrapBack) == 0, "cross-wrap 0xA8B2 regression rejected");
      Packet actWrapBack = VillagePositionStream.encodeActionSync(
          alice.playerSerial(), sampleAction(alice.playerSerial(), stepX, 0f, 0.5f, 0xFF7F_FFFE));
      check(stream.onMovementUplink(alice, actWrapBack) == 0, "cross-wrap 0x66DC regression rejected");
      check(Arrays.equals(alice.scenePosition(), lastAcceptedPos), "pos unchanged after cross-wrap regression");
    } finally {
      if (prevInterval == null) {
        System.clearProperty("jfzr.p14.aoi.fanout.minIntervalMs");
      } else {
        System.setProperty("jfzr.p14.aoi.fanout.minIntervalMs", prevInterval);
      }
    }
  }

  private static void assertTruncatedActionRejected(
      VillagePositionStream stream, Session alice, byte[] payload, String label) {
    boolean threwIllegalArg = false;
    try {
      VillagePositionStream.decodeActionSync(payload);
    } catch (IllegalArgumentException expected) {
      threwIllegalArg = true;
    }
    check(threwIllegalArg, "decodeActionSync must throw IllegalArgumentException for " + label);
    int delivered = stream.onMovementUplink(alice, new Packet(VillagePositionStream.OP_ACTION_SYNC, payload));
    check(delivered == 0, "onMovementUplink must return 0 for " + label);
  }

  private static void testTruncatedActionSyncPayloads() {
    SessionManager sm = new SessionManager();
    var stream = new VillagePositionStream(sm, (p, pk) -> {}, System::nanoTime, 10.0);
    Session alice = makeSession(sm, 1, true, "TownA", "S1", 0f, 0f);
    makeSession(sm, 2, true, "TownA", "S1", 10f, 0f);

    assertTruncatedActionRejected(stream, alice, new byte[0], "0-byte payload");
    assertTruncatedActionRejected(stream, alice, new byte[5], "5-byte payload");
    assertTruncatedActionRejected(stream, alice, new byte[12], "12-byte header truncation");

    PacketWriter paramsHeaderTrunc = new PacketWriter();
    paramsHeaderTrunc.u32(alice.playerSerial()).u32(1).u32(2).u8(1).u16(OpcodeHash.hash16("Params"));
    assertTruncatedActionRejected(stream, alice, paramsHeaderTrunc.toByteArray(), "Params header truncation");

    PacketWriter wstringLenTrunc = new PacketWriter();
    wstringLenTrunc.u32(alice.playerSerial()).u32(1).u32(2).u8(1)
        .u16(OpcodeHash.hash16("Params")).u16(MAP_TYPE_TAG).u32(1).u8(0);
    assertTruncatedActionRejected(stream, alice, wstringLenTrunc.toByteArray(), "WString length truncation");

    PacketWriter wstringBodyTrunc = new PacketWriter();
    wstringBodyTrunc.u32(alice.playerSerial()).u32(1).u32(2).u8(1)
        .u16(OpcodeHash.hash16("Params")).u16(MAP_TYPE_TAG).u32(1).u16(4).u16('a');
    assertTruncatedActionRejected(stream, alice, wstringBodyTrunc.toByteArray(), "WString body truncation");

    Packet full = VillagePositionStream.encodeActionSync(
        alice.playerSerial(), sampleAction(alice.playerSerial(), 1f, 0f, 1f, 10));
    byte[] tailTrunc = Arrays.copyOf(full.body(), full.body().length - 1);
    assertTruncatedActionRejected(stream, alice, tailTrunc, "tail 1-byte truncation");
  }

  private static void testLegitimateMovementSprintAndServerTeleport() {
    String prevInterval = System.setProperty("jfzr.p14.aoi.fanout.minIntervalMs", "0");
    try {
      SessionManager sm = new SessionManager();
      AtomicLong clock = new AtomicLong(1_000_000_000L);
      var stream = new VillagePositionStream(sm, (p, pk) -> {}, clock::get, 10.0);

      Session alice = makeSession(sm, 1, true, "TownA", "S1", 0f, 0f);
      Session bob = makeSession(sm, 2, true, "TownA", "S1", 20f, 0f);

      for (int step = 1; step <= 5; step++) {
        clock.addAndGet(100_000_000L);
        float x = step * 15f;
        Packet pkt = VillagePositionStream.encodePositionSync(alice.playerSerial(), new float[] {x, 0f, 0f}, step * 100);
        check(stream.onMovementUplink(alice, pkt) == 1, "normal running step " + step + " accepted");
      }

      clock.addAndGet(100_000_000L);
      Packet sprint = VillagePositionStream.encodePositionSync(alice.playerSerial(), new float[] {220f, 0f, 0f}, 600);
      check(stream.onMovementUplink(alice, sprint) == 1, "short dash/sprint within burst+speed accepted");

      alice.scenePosition(new float[] {5000f, 0f, 5000f});
      stream.syncAuthoritativePosition(alice, new float[] {5000f, 0f, 5000f});
      bob.scenePosition(new float[] {5010f, 0f, 5000f});
      stream.changed(bob);
      Packet postTeleport = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {5005f, 0f, 5005f}, 700);
      check(stream.onMovementUplink(alice, postTeleport) == 1, "post-server-teleport move accepted at 0ms");

      alice.combatSector("S2");
      bob.combatSector("S2");
      stream.changed(bob);
      Packet afterSectorSwitch = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {5008f, 0f, 5008f}, 5);
      check(stream.onMovementUplink(alice, afterSectorSwitch) == 1, "sector switch resets timestamp baseline");
    } finally {
      if (prevInterval == null) {
        System.clearProperty("jfzr.p14.aoi.fanout.minIntervalMs");
      } else {
        System.setProperty("jfzr.p14.aoi.fanout.minIntervalMs", prevInterval);
      }
    }
  }

  private static void testDungeonGridPhysicalIsolationByStageRoom() throws Exception {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    var stream = new VillagePositionStream(
        sm, (p, pk) -> rx.computeIfAbsent(p.characterId(), k -> new ArrayList<>()).add(pk), clock::get, 10.0);
    SpatialAoiGrid<Session> grid = movementGridOf(stream);

    Session roomA1 = makeSession(sm, 1, false, "D01", "S1", 0f, 0f);
    Session roomA2 = makeSession(sm, 2, false, "D01", "S1", 5f, 0f);
    shareStageRoom(roomA1, roomA2);
    Session roomB1 = makeSession(sm, 3, false, "D01", "S1", 2f, 0f);
    Session roomB2 = makeSession(sm, 4, false, "D01", "S1", 6f, 0f);
    shareStageRoom(roomB1, roomB2);
    for (int i = 5; i <= 12; i++) {
      makeSession(sm, i, false, "D01", "S1", i, 0f);
    }

    Packet posA1 = VillagePositionStream.encodePositionSync(roomA1.playerSerial(), new float[] {1f, 0f, 1f}, 10);
    check(stream.onMovementUplink(roomA1, posA1) == 1, "roomA1 fans out only to roomA2");
    check(rx.keySet().equals(java.util.Set.of(2)), "cross-room dungeon peers receive zero packets");

    List<Session> nearA1 = grid.nearby(roomA1, 3);
    check(nearA1.size() == 1 && nearA1.get(0) == roomA2, "roomA1 grid nearby must only contain roomA2");
    List<Session> nearB1 = grid.nearby(roomB1, 3);
    check(nearB1.size() == 1 && nearB1.get(0) == roomB2, "roomB1 grid nearby must only contain roomB2");

    Session solo = sm.byStage(Stage.GAME).stream().filter(s -> s.characterId() == 5).findFirst().orElseThrow();
    check(grid.nearby(solo, 3).isEmpty(), "solo StageRoom must have 0 nearby candidates in same stage/sector");

    stream.forget(roomA2);
    check(!grid.contains(roomA2), "forget must remove dungeon session from movementGrid");
    check(grid.nearby(roomA1, 3).isEmpty(), "forgotten teammate must disappear from nearby candidates");
  }

  private static void testUnboundDungeonSessionAndSectorNormalization() throws Exception {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    var stream = new VillagePositionStream(
        sm, (p, pk) -> rx.computeIfAbsent(p.characterId(), k -> new ArrayList<>()).add(pk), clock::get, 10.0);
    SpatialAoiGrid<Session> grid = movementGridOf(stream);

    Session unboundA = makeSession(sm, 1, false, "D01", "S1", 0f, 0f);
    Session unboundB = makeSession(sm, 2, false, "D01", "S1", 5f, 0f);
    setStageRoom(unboundA, null);
    setStageRoom(unboundB, null);
    stream.changed(unboundA);
    stream.changed(unboundB);
    check(!grid.contains(unboundA) && !grid.contains(unboundB), "stageRoom==null dungeon sessions must not be indexed");

    Packet posUnbound = VillagePositionStream.encodePositionSync(unboundA.playerSerial(), new float[] {1f, 0f, 0f}, 10);
    check(stream.onMovementUplink(unboundA, posUnbound) == 0, "stageRoom==null dungeon session must not fan out");
    check(!grid.contains(unboundA), "uplink must not index stageRoom==null dungeon session");

    Session bound = makeSession(sm, 3, false, "D01", "S1", 10f, 0f);
    stream.changed(bound);
    check(grid.contains(bound), "bound dungeon session should be indexed");
    setStageRoom(bound, null);
    stream.changed(bound);
    check(!grid.contains(bound), "clearing stageRoom must evict dungeon session from movementGrid");

    Session townNull = makeSession(sm, 4, true, "TownA", null, 0f, 0f);
    Session townEmpty = makeSession(sm, 5, true, "TownA", "", 10f, 0f);
    check(townNull.stageRoom() != townEmpty.stageRoom(), "village sessions have distinct StageRooms");
    Packet posTown = VillagePositionStream.encodePositionSync(townNull.playerSerial(), new float[] {2f, 0f, 0f}, 10);
    check(stream.onMovementUplink(townNull, posTown) == 1, "village sessions must ignore stageRoom and normalize null/empty sector");
    check(grid.nearby(townNull, 3).equals(List.of(townEmpty)), "village null/empty sectors must share grid bucket");
  }

  private static void testHighFrequencySpeedAndFlyHackRejected() {
    String prevInterval = System.setProperty("jfzr.p14.aoi.fanout.minIntervalMs", "0");
    try {
      SessionManager sm = new SessionManager();
      AtomicLong clock = new AtomicLong(1_000_000_000L);
      var stream = new VillagePositionStream(sm, (p, pk) -> {}, clock::get, 10.0);

      Session alice = makeSession(sm, 1, true, "TownA", "S1", 0f, 0f);
      makeSession(sm, 2, true, "TownA", "S1", 20f, 0f);

      int acceptedCombined = 0;
      for (int step = 1; step <= 200; step++) {
        clock.addAndGet(5_000_000L);
        float[] cur = alice.scenePosition();
        float[] next = new float[] {cur[0] + 149f, cur[1] + 149f, cur[2]};
        Packet pkt = VillagePositionStream.encodePositionSync(alice.playerSerial(), next, step * 5);
        if (stream.onMovementUplink(alice, pkt) > 0) {
          acceptedCombined++;
        }
      }
      double combinedHoriz = alice.scenePosition()[0] / 10.0;
      double combinedClimb = alice.scenePosition()[1] / 10.0;
      check(acceptedCombined < 200, "INV-2 combined 200pps steps must be blocked: accepted=" + acceptedCombined);
      check(combinedHoriz <= 50.0, "INV-2 1s horizontal displacement <= 50.0m, got " + combinedHoriz);
      check(combinedClimb <= 18.0, "INV-2 1s vertical climb <= 18.0m, got " + combinedClimb);

      Session runner = makeSession(sm, 3, true, "TownA", "S1", 0f, 0f);
      int acceptedHoriz = 0;
      for (int step = 1; step <= 200; step++) {
        clock.addAndGet(5_000_000L);
        float[] cur = runner.scenePosition();
        float[] next = new float[] {cur[0] + 149f, 0f, 0f};
        Packet pkt = VillagePositionStream.encodePositionSync(runner.playerSerial(), next, step * 5);
        if (stream.onMovementUplink(runner, pkt) > 0) {
          acceptedHoriz++;
        }
      }
      double totalHoriz = runner.scenePosition()[0] / 10.0;
      check(acceptedHoriz > 0 && acceptedHoriz <= 4,
          "200pps 14.9m horizontal burst must allow initial burst + conserved refill only, got " + acceptedHoriz);
      check(totalHoriz <= 50.0, "200pps 1s horizontal displacement <= 50.0m, got " + totalHoriz);
    } finally {
      restoreProperty("jfzr.p14.aoi.fanout.minIntervalMs", prevInterval);
    }
  }

  private static void testPureVerticalFlyHackRejected() {
    String prevInterval = System.setProperty("jfzr.p14.aoi.fanout.minIntervalMs", "0");
    try {
      SessionManager sm = new SessionManager();
      AtomicLong clock = new AtomicLong(1_000_000_000L);
      var stream = new VillagePositionStream(sm, (p, pk) -> {}, clock::get, 10.0);

      Session alice = makeSession(sm, 1, true, "TownA", "S1", 0f, 0f);
      makeSession(sm, 2, true, "TownA", "S1", 10f, 0f);

      int accepted = 0;
      for (int step = 1; step <= 20; step++) {
        clock.addAndGet(50_000_000L);
        float[] cur = alice.scenePosition();
        float[] next = new float[] {cur[0], cur[1] + 50f, cur[2]};
        Packet pkt = VillagePositionStream.encodePositionSync(alice.playerSerial(), next, step * 50);
        if (stream.onMovementUplink(alice, pkt) > 0) {
          accepted++;
        }
      }
      double totalClimb = alice.scenePosition()[1] / 10.0;
      check(accepted > 0 && accepted < 20, "pure vertical fly hack excess steps must be rejected, accepted=" + accepted);
      check(totalClimb <= 18.0, "pure vertical 1s climb must be <= 18.0m, got " + totalClimb);
    } finally {
      restoreProperty("jfzr.p14.aoi.fanout.minIntervalMs", prevInterval);
    }
  }

  private static void testLegitimateRunDashKnockbackAndCliffFall() {
    String prevInterval = System.setProperty("jfzr.p14.aoi.fanout.minIntervalMs", "0");
    try {
      SessionManager sm = new SessionManager();
      AtomicLong clock = new AtomicLong(1_000_000_000L);
      var stream = new VillagePositionStream(sm, (p, pk) -> {}, clock::get, 10.0);

      Session alice = makeSession(sm, 1, true, "TownA", "S1", 0f, 0f);
      makeSession(sm, 2, true, "TownA", "S1", 150f, 0f);

      int ts = 0;
      for (int step = 1; step <= 10; step++) {
        clock.addAndGet(100_000_000L);
        ts += 100;
        float[] cur = alice.scenePosition();
        Packet runPkt = VillagePositionStream.encodePositionSync(
            alice.playerSerial(), new float[] {cur[0] + 15f, cur[1], cur[2]}, ts);
        check(stream.onMovementUplink(alice, runPkt) == 1, "15 m/s sustained run step " + step + " accepted");
      }

      float[] beforeBad = alice.scenePosition();
      Packet badTeleport = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {beforeBad[0] + 1000f, beforeBad[1], beforeBad[2]}, ts + 10);
      check(stream.onMovementUplink(alice, badTeleport) == 0, "100m teleport rejected");
      check(Arrays.equals(alice.scenePosition(), beforeBad), "rejected packet leaves position unchanged");

      clock.addAndGet(100_000_000L);
      ts += 100;
      Packet dashPkt = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {beforeBad[0] + 145f, beforeBad[1], beforeBad[2]}, ts);
      check(stream.onMovementUplink(alice, dashPkt) == 1, "100ms 14.5m dash accepted after rejected teleport");

      clock.addAndGet(100_000_000L);
      ts += 100;
      float[] preJump = alice.scenePosition();
      Packet jumpPkt = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {preJump[0], preJump[1] + 40f, preJump[2]}, ts);
      check(stream.onMovementUplink(alice, jumpPkt) == 1, "single 4.0m jump/knockback lift accepted");

      for (int step = 1; step <= 10; step++) {
        clock.addAndGet(100_000_000L);
        ts += 100;
        float[] cur = alice.scenePosition();
        Packet fallPkt = VillagePositionStream.encodePositionSync(
            alice.playerSerial(), new float[] {cur[0], cur[1] - 30f, cur[2]}, ts);
        check(stream.onMovementUplink(alice, fallPkt) == 1, "cliff fall step " + step + " (-3m/100ms) accepted");
      }
      check(Math.abs(alice.scenePosition()[1] - (40f - 300f)) < 1e-3f, "cliff fall net Y matches 4m up - 30m down");
    } finally {
      restoreProperty("jfzr.p14.aoi.fanout.minIntervalMs", prevInterval);
    }
  }

  private static void restoreProperty(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }

  private static void testPreHookOverwriteTeleportRejectionAndRollback() {
    String prevInterval = System.setProperty("jfzr.p14.aoi.fanout.minIntervalMs", "0");
    try {
      SessionManager sm = new SessionManager();
      Map<Integer, List<Packet>> rx = new HashMap<>();
      AtomicLong clock = new AtomicLong(1_000_000_000L);
      var stream = new VillagePositionStream(
          sm, (p, pk) -> rx.computeIfAbsent(p.characterId(), k -> new ArrayList<>()).add(pk), clock::get, 10.0);

      Session alice = makeSession(sm, 1, true, "TownA", "S1", 0f, 0f);
      Session bob = makeSession(sm, 2, true, "TownA", "S1", 10f, 0f);
      float[] origin = new float[] {0f, 0f, 0f};

      // Establish baseline at (0, 0, 0) via legitimate packet
      Packet basePos = VillagePositionStream.encodePositionSync(alice.playerSerial(), origin, 10);
      VillageReturnSync.notePosition(alice, basePos);
      stream.changed(alice);
      check(stream.onMovementUplink(alice, basePos) == 1, "baseline 0xA8B2 at origin accepted");
      rx.clear();

      // 10ms later, spoof 5000m teleport (50000, 50000, 50000) following GameHandler.dispatchTarget order
      float[] spoof = new float[] {50_000f, 50_000f, 50_000f};
      clock.addAndGet(10_000_000L);
      Packet spoofPos = VillagePositionStream.encodePositionSync(alice.playerSerial(), spoof, 20);
      VillageReturnSync.notePosition(alice, spoofPos);
      stream.changed(alice);
      check(stream.onMovementUplink(alice, spoofPos) == 0, "pre-hook spoofed 0xA8B2 teleport rejected");
      check(Arrays.equals(alice.scenePosition(), origin), "scenePosition rolled back after spoofed 0xA8B2");
      check(!rx.containsKey(2), "observer received zero packets for spoofed 0xA8B2");
      check(rx.get(1) != null && rx.get(1).size() == 1, "sender received 1 pullback frame after spoofed 0xA8B2");

      clock.addAndGet(10_000_000L);
      Packet spoofDir = VillagePositionStream.encodeDirectionSync(
          alice.playerSerial(), spoof, (short) 1, (short) 0, (short) 1, (short) 0);
      VillageReturnSync.notePosition(alice, spoofDir);
      stream.changed(alice);
      check(stream.onMovementUplink(alice, spoofDir) == 0, "pre-hook spoofed 0x1379 teleport rejected");
      check(Arrays.equals(alice.scenePosition(), origin), "scenePosition rolled back after spoofed 0x1379");
      check(!rx.containsKey(2), "observer received zero packets for spoofed 0x1379");
      check(rx.get(1).size() == 1, "pullback rate-limited within 200ms after spoofed 0x1379");

      clock.addAndGet(10_000_000L);
      Packet spoofAct = VillagePositionStream.encodeActionSync(
          alice.playerSerial(), sampleAction(alice.playerSerial(), spoof[0], spoof[1], spoof[2], 30));
      VillageReturnSync.notePosition(alice, spoofAct);
      stream.changed(alice);
      check(stream.onMovementUplink(alice, spoofAct) == 0, "pre-hook spoofed 0x66DC teleport rejected");
      check(Arrays.equals(alice.scenePosition(), origin), "scenePosition rolled back after spoofed 0x66DC");
      check(!rx.containsKey(2), "observer received zero packets for spoofed 0x66DC");
      check(rx.get(1).size() == 1, "pullback rate-limited within 200ms after spoofed 0x66DC");

      // Legitimate move to (2, 0, 2) still succeeds after rollback
      clock.addAndGet(50_000_000L);
      float[] nextLegit = new float[] {2f, 0f, 2f};
      Packet legitPos = VillagePositionStream.encodePositionSync(alice.playerSerial(), nextLegit, 40);
      VillageReturnSync.notePosition(alice, legitPos);
      stream.changed(alice);
      check(stream.onMovementUplink(alice, legitPos) == 1, "legitimate move after rollback accepted");
      check(Arrays.equals(alice.scenePosition(), nextLegit), "scenePosition updated to legitimate next pos");
      check(rx.get(2).size() == 1, "observer received legitimate post-rollback move");
    } finally {
      if (prevInterval == null) {
        System.clearProperty("jfzr.p14.aoi.fanout.minIntervalMs");
      } else {
        System.setProperty("jfzr.p14.aoi.fanout.minIntervalMs", prevInterval);
      }
    }
  }

  private static void testIntroducedAnchorRejectsFirstPacketSpoof() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    var stream = new VillagePositionStream(sm, (p, pk) -> {}, clock::get, 10.0);

    Session alice = makeSession(sm, 1, true, "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sm, 2, true, "TownA", "S1", 10f, 0f);
    float[] origin = new float[] {0f, 0f, 0f};

    stream.introduced(bob, alice, alice.sceneIdentity(), alice.scenePosition(), alice.sceneDirection());

    clock.addAndGet(10_000_000L);
    float[] spoof = new float[] {50_000f, 50_000f, 50_000f};
    Packet spoofPos = VillagePositionStream.encodePositionSync(alice.playerSerial(), spoof, 10);
    VillageReturnSync.notePosition(alice, spoofPos);
    stream.changed(alice);
    check(stream.onMovementUplink(alice, spoofPos) == 0, "introduced anchor blocks first-packet spoof");
    check(Arrays.equals(alice.scenePosition(), origin), "introduced anchor rolls back scenePosition");
  }

  @SuppressWarnings("unchecked")
  private static float[] lastAcceptedPosOf(VillagePositionStream stream, Session session) throws Exception {
    Field statesField = VillagePositionStream.class.getDeclaredField("motionStates");
    statesField.setAccessible(true);
    Map<Session, Object> states = (Map<Session, Object>) statesField.get(stream);
    Object state = states.get(session);
    if (state == null) {
      return null;
    }
    Field posField = state.getClass().getDeclaredField("lastAcceptedPos");
    posField.setAccessible(true);
    return (float[]) posField.get(state);
  }

  @SuppressWarnings("unchecked")
  private static Object seatFrameOf(VillagePositionStream stream, Session session) throws Exception {
    Field activeField = VillagePositionStream.class.getDeclaredField("active");
    activeField.setAccessible(true);
    Map<Session, Object> active = (Map<Session, Object>) activeField.get(stream);
    Object seat = active.get(session);
    if (seat == null) {
      return null;
    }
    Field frameField = seat.getClass().getDeclaredField("frame");
    frameField.setAccessible(true);
    return frameField.get(seat);
  }

  private static void forceRawScenePosition(Session session, float[] raw) throws Exception {
    Field villageField = Session.class.getDeclaredField("village");
    villageField.setAccessible(true);
    Object village = villageField.get(session);
    Field posField = village.getClass().getDeclaredField("scenePosition");
    posField.setAccessible(true);
    posField.set(village, raw);
  }

  private static void testFirstPacketWarpAnchoredBySceneIdentityAndLegitStart() throws Exception {
    String prevInterval = System.setProperty("jfzr.p14.aoi.fanout.minIntervalMs", "0");
    try {
      SessionManager sm = new SessionManager();
      Map<Integer, List<Packet>> rx = new HashMap<>();
      AtomicLong clock = new AtomicLong(1_000_000_000L);
      var stream = new VillagePositionStream(
          sm, (p, pk) -> rx.computeIfAbsent(p.characterId(), k -> new ArrayList<>()).add(pk), clock::get, 10.0);

      Session alice = makeSession(sm, 1, true, "TownA", "S1", 0f, 0f);
      Session bob = makeSession(sm, 2, true, "TownA", "S1", 10f, 0f);
      float[] origin = new float[] {0f, 0f, 0f};

      // Fresh arrival without introduced(): pre-hook overwrites scenePosition to 5km (50000 units)
      Packet spoof5km = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {50_000f, 0f, 0f}, 10);
      VillageReturnSync.notePosition(alice, spoof5km);
      stream.changed(alice);
      check(stream.onMovementUplink(alice, spoof5km) == 0,
          "first-packet 5km warp must be rejected using sceneIdentity anchor");
      check(Arrays.equals(alice.scenePosition(), origin),
          "alice scenePosition must roll back to spawn origin");
      check(Arrays.equals(lastAcceptedPosOf(stream, alice), origin),
          "alice lastAcceptedPos must remain at spawn origin");
      check(rx.isEmpty(), "observer must receive zero fanout/3872 packets for 5km first-packet warp");

      // Fresh arrival 10km (100000 units) warp
      Session charlie = makeSession(sm, 3, true, "TownA", "S1", 0f, 0f);
      Packet spoof10km = VillagePositionStream.encodePositionSync(
          charlie.playerSerial(), new float[] {100_000f, 0f, 0f}, 10);
      VillageReturnSync.notePosition(charlie, spoof10km);
      stream.changed(charlie);
      check(stream.onMovementUplink(charlie, spoof10km) == 0,
          "first-packet 10km warp must be rejected using sceneIdentity anchor");
      check(Arrays.equals(charlie.scenePosition(), origin),
          "charlie scenePosition must roll back to spawn origin");
      check(Arrays.equals(lastAcceptedPosOf(stream, charlie), origin),
          "charlie lastAcceptedPos must remain at spawn origin");
      check(rx.isEmpty(), "observer must receive zero packets for 10km first-packet warp");

      // Negative control: normal 1.5m (15 units) first move succeeds and updates anchor
      Session dave = makeSession(sm, 4, true, "TownA", "S1", 0f, 0f);
      float[] step15 = new float[] {15f, 0f, 0f};
      Packet legitFirst = VillagePositionStream.encodePositionSync(dave.playerSerial(), step15, 10);
      VillageReturnSync.notePosition(dave, legitFirst);
      stream.changed(dave);
      int delivered = stream.onMovementUplink(dave, legitFirst);
      check(delivered > 0, "legitimate 1.5m (15-unit) first move must be accepted and fan out");
      check(Arrays.equals(dave.scenePosition(), step15), "dave scenePosition must update to 15 units");
      check(Arrays.equals(lastAcceptedPosOf(stream, dave), step15),
          "dave lastAcceptedPos must update to 15 units");
      check(bob.characterId() == 2 && rx.containsKey(2), "nearby observer bob must receive legit 1.5m move");
    } finally {
      restoreProperty("jfzr.p14.aoi.fanout.minIntervalMs", prevInterval);
    }
  }

  private static void testChangedRejectsUnverifiedAndOutOfBoundsAndNaNCoordinates() throws Exception {
    SessionManager sm = new SessionManager();
    List<Packet> sent = new ArrayList<>();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    Session alice = makeSession(sm, 1, true, "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sm, 2, true, "TownA", "S1", 10f, 0f);
    var stream = new VillagePositionStream(
        sm, (p, pk) -> {
          if (p != alice) {
            sent.add(pk);
          }
        }, clock::get, 10.0);
    ((EmbeddedChannel) alice.channel()).freezeTime();
    ((EmbeddedChannel) bob.channel()).freezeTime();

    stream.introduced(bob, alice, alice.sceneIdentity(), alice.scenePosition(), alice.sceneDirection());
    Object initialFrame = seatFrameOf(stream, alice);
    check(initialFrame != null, "introduced alice must have an initial seat.frame");

    // 1. Pre-hook overwrite to 50000 (5km) must not refresh seat.frame or schedule 3872
    Packet spoof5km = VillagePositionStream.encodePositionSync(
        alice.playerSerial(), new float[] {50_000f, 0f, 0f}, 10);
    VillageReturnSync.notePosition(alice, spoof5km);
    stream.changed(alice);
    check(seatFrameOf(stream, alice) == initialFrame,
        "changed() with 5km unverified overwrite must not refresh seat.frame");

    clock.addAndGet(50_000_000L);
    EmbeddedChannel bobCh = (EmbeddedChannel) bob.channel();
    bobCh.advanceTimeBy(50, java.util.concurrent.TimeUnit.MILLISECONDS);
    bobCh.runScheduledPendingTasks();
    bobCh.runPendingTasks();
    check(sent.isEmpty(), "changed() with 5km unverified overwrite must not wake 3872 push");

    check(stream.onMovementUplink(alice, spoof5km) == 0, "5km uplink after changed() must be rejected");
    check(Arrays.equals(alice.scenePosition(), new float[] {0f, 0f, 0f}),
        "alice position rolled back to origin");
    check(sent.isEmpty(), "rejected 5km uplink must produce zero fanout or 3872 packets");

    // 2. Out-of-bounds (>100000 units) in changed() must not refresh seat.frame or throw
    forceRawScenePosition(alice, new float[] {150_000f, 0f, 0f});
    stream.changed(alice);
    check(seatFrameOf(stream, alice) == initialFrame,
        "changed() with >100000 units must not refresh seat.frame");

    // 3. NaN coordinate in changed() must not refresh seat.frame or crash
    forceRawScenePosition(alice, new float[] {Float.NaN, 0f, 0f});
    stream.changed(alice);
    check(seatFrameOf(stream, alice) == initialFrame,
        "changed() with NaN coordinate must not refresh seat.frame");

    clock.addAndGet(50_000_000L);
    bobCh.advanceTimeBy(50, java.util.concurrent.TimeUnit.MILLISECONDS);
    bobCh.runScheduledPendingTasks();
    bobCh.runPendingTasks();
    check(sent.isEmpty(), "OOB/NaN changed() must not emit 3872 packets");

    // 4. Legitimate 1.5m (15 units) move refreshes seat.frame and emits 3872
    alice.scenePosition(new float[] {15f, 0f, 0f});
    stream.changed(alice);
    check(seatFrameOf(stream, alice) != initialFrame,
        "legitimate 1.5m move must refresh seat.frame");
    clock.addAndGet(50_000_000L);
    bobCh.advanceTimeBy(50, java.util.concurrent.TimeUnit.MILLISECONDS);
    bobCh.runScheduledPendingTasks();
    bobCh.runPendingTasks();
    check(sent.size() == 1 && sent.get(0).opcode() == 3872,
        "legitimate 1.5m move must deliver 3872 update to viewer");
  }

  public static void main(String[] args) throws Exception {
    testDungeonRoomIsolationAndPartySharing();
    testDungeonGridPhysicalIsolationByStageRoom();
    testUnboundDungeonSessionAndSectorNormalization();
    testIdentityFrameGuard();
    testCoordinateBoundsAndTeleportRejection();
    testTimestampMonotonicity();
    testUnsigned32BitTimestampWraparound();
    testTruncatedActionSyncPayloads();
    testLegitimateMovementSprintAndServerTeleport();
    testOversizedActionParamsRejected();
    testLegitimateUnicodeActionParamsRoundTrip();
    testHighFrequencySpeedAndFlyHackRejected();
    testPureVerticalFlyHackRejected();
    testLegitimateRunDashKnockbackAndCliffFall();
    testPreHookOverwriteTeleportRejectionAndRollback();
    testIntroducedAnchorRejectsFirstPacketSpoof();
    testFirstPacketWarpAnchoredBySceneIdentityAndLegitStart();
    testChangedRejectsUnverifiedAndOutOfBoundsAndNaNCoordinates();
    System.out.println("PASS: MovementValidationIsolationTest");
  }

  private static ActionSync actionWithParams(
      int serial, Map<String, String> params, float x, float z, int clientTime) {
    return new ActionSync(
        serial, 12, 888, params, x, 0f, z,
        (short) 1, (short) 0, (short) 0, (short) 1, clientTime, 321, 11, 50, false);
  }

  private static void assertActionRejected(
      VillagePositionStream stream, Session alice, ActionSync action, int[] rxCount, String label) {
    Packet wire = VillagePositionStream.encodeActionSync(alice.playerSerial(), action);
    boolean threw = false;
    try {
      VillagePositionStream.decodeActionSync(wire.body());
    } catch (IllegalArgumentException expected) {
      threw = true;
    }
    check(threw, "decodeActionSync must throw IllegalArgumentException for " + label);
    float[] beforePos = alice.scenePosition();
    check(stream.onMovementUplink(alice, wire) == 0, "onMovementUplink must return 0 for " + label);
    check(stream.broadcastActionSync(alice, action) == 0, "broadcastActionSync must return 0 for " + label);
    check(rxCount[0] == 0, "observers must receive 0 frames for " + label);
    check(Arrays.equals(alice.scenePosition(), beforePos), "sender pos unchanged for " + label);
  }

  private static void testOversizedActionParamsRejected() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    int[] rxCount = new int[1];
    var stream = new VillagePositionStream(sm, (p, pk) -> rxCount[0]++, clock::get, 10.0);

    Session alice = makeSession(sm, 1, true, "TownA", "S1", 0f, 0f);
    for (int i = 2; i <= 21; i++) {
      makeSession(sm, i, true, "TownA", "S1", i * 2f, 0f);
    }

    String huge = "A".repeat(4000);
    ActionSync hugeAction = actionWithParams(
        alice.playerSerial(), Map.of("p1", huge, "p2", huge), 2f, 2f, 10);
    assertActionRejected(stream, alice, hugeAction, rxCount, "4000-char params");

    Map<String, String> overTotal = new java.util.LinkedHashMap<>();
    String chunk = "B".repeat(256);
    for (int i = 0; i < 4; i++) {
      overTotal.put("k" + i + "_" + "C".repeat(253), chunk);
    }
    ActionSync overTotalAction = actionWithParams(alice.playerSerial(), overTotal, 3f, 3f, 20);
    assertActionRejected(stream, alice, overTotalAction, rxCount, ">4096 total bytes params");

    Map<String, String> tooMany = new java.util.LinkedHashMap<>();
    for (int i = 0; i < 129; i++) {
      tooMany.put("k" + i, "v");
    }
    ActionSync tooManyAction = actionWithParams(alice.playerSerial(), tooMany, 4f, 4f, 30);
    assertActionRejected(stream, alice, tooManyAction, rxCount, ">128 param entries");
  }

  private static void testLegitimateUnicodeActionParamsRoundTrip() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Packet> received = new ArrayList<>();
    var stream = new VillagePositionStream(sm, (p, pk) -> received.add(pk), clock::get, 10.0);

    Session alice = makeSession(sm, 1, true, "TownA", "S1", 0f, 0f);
    makeSession(sm, 2, true, "TownA", "S1", 10f, 0f);

    Map<String, String> unicodeParams = new java.util.LinkedHashMap<>();
    unicodeParams.put("技能", "疾风斩_テスト");
    unicodeParams.put("emoji", "⚔️🔥");
    unicodeParams.put("max256", "X".repeat(256));

    ActionSync first = actionWithParams(alice.playerSerial(), unicodeParams, 2f, 3f, 100);
    Packet wire1 = VillagePositionStream.encodeActionSync(alice.playerSerial(), first);
    ActionSync decoded = VillagePositionStream.decodeActionSync(wire1.body());
    check(unicodeParams.equals(decoded.params()), "Unicode ActionSync params must round-trip intact");
    check(stream.onMovementUplink(alice, wire1) == 1, "valid Unicode ActionSync must deliver");

    clock.addAndGet(50_000_000L);
    Map<String, String> exact4096 = new java.util.LinkedHashMap<>();
    for (int i = 0; i < 4; i++) {
      exact4096.put(i + "K".repeat(254), "V".repeat(255));
    }
    ActionSync second = actionWithParams(alice.playerSerial(), exact4096, 4f, 5f, 150);
    Packet wire2 = VillagePositionStream.encodeActionSync(alice.playerSerial(), second);
    check(exact4096.equals(VillagePositionStream.decodeActionSync(wire2.body()).params()),
        "exact 4096-byte Params must decode");
    check(stream.onMovementUplink(alice, wire2) == 1, "action after 50ms must deliver");
    check(received.size() == 2, "observer must receive both legitimate ActionSync packets");
  }
}
