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

  public static void main(String[] args) throws Exception {
    testDungeonRoomIsolationAndPartySharing();
    testIdentityFrameGuard();
    testCoordinateBoundsAndTeleportRejection();
    testTimestampMonotonicity();
    testTruncatedActionSyncPayloads();
    testLegitimateMovementSprintAndServerTeleport();
    testHighFrequencySpeedAndFlyHackRejected();
    testPureVerticalFlyHackRejected();
    testLegitimateRunDashKnockbackAndCliffFall();
    System.out.println("PASS: MovementValidationIsolationTest");
  }
}
