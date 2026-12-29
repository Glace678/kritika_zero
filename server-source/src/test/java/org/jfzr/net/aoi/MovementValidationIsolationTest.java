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

  private static void shareStageRoom(Session host, Session guest) throws Exception {
    Field actorsField = Session.class.getDeclaredField("actors");
    actorsField.setAccessible(true);
    Object guestActors = actorsField.get(guest);
    Field roomField = guestActors.getClass().getDeclaredField("stageRoom");
    roomField.setAccessible(true);
    roomField.set(guestActors, host.stageRoom());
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

    Packet negPos = VillagePositionStream.encodePositionSync(alice.playerSerial(), new float[] {1f, 0f, 1f}, -5);
    check(stream.onMovementUplink(alice, negPos) == 0, "negative 0xA8B2 timestamp rejected");
    check(Arrays.equals(alice.scenePosition(), new float[] {0f, 0f, 0f}), "pos unchanged after negative ts");

    Packet pos100 = VillagePositionStream.encodePositionSync(alice.playerSerial(), new float[] {2f, 0f, 2f}, 100);
    check(stream.onMovementUplink(alice, pos100) == 1, "positive 0xA8B2 timestamp accepted");

    clock.addAndGet(100_000_000L);
    Packet posEq = VillagePositionStream.encodePositionSync(alice.playerSerial(), new float[] {3f, 0f, 3f}, 100);
    check(stream.onMovementUplink(alice, posEq) == 1, "equal 0xA8B2 timestamp accepted");

    Packet posBack = VillagePositionStream.encodePositionSync(alice.playerSerial(), new float[] {4f, 0f, 4f}, 99);
    check(stream.onMovementUplink(alice, posBack) == 0, "regressing 0xA8B2 timestamp rejected");
    check(Arrays.equals(alice.scenePosition(), new float[] {3f, 0f, 3f}), "pos unchanged after regressing ts");

    Packet negAct = VillagePositionStream.encodeActionSync(
        alice.playerSerial(), sampleAction(alice.playerSerial(), 4f, 0f, 4f, -1));
    check(stream.onMovementUplink(alice, negAct) == 0, "negative 0x66DC clientTime rejected");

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
    Packet posReset = VillagePositionStream.encodePositionSync(alice.playerSerial(), new float[] {6f, 0f, 6f}, 1);
    check(stream.onMovementUplink(alice, posReset) == 1, "forget resets MotionState timestamp baseline");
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

  public static void main(String[] args) throws Exception {
    testDungeonRoomIsolationAndPartySharing();
    testIdentityFrameGuard();
    testCoordinateBoundsAndTeleportRejection();
    testTimestampMonotonicity();
    testTruncatedActionSyncPayloads();
    testOversizedActionParamsRejected();
    testLegitimateUnicodeActionParamsRoundTrip();
    testLegitimateMovementSprintAndServerTeleport();
    System.out.println("PASS: MovementValidationIsolationTest");
  }
}
