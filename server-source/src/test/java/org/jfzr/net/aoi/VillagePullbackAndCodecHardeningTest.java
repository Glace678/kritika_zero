// 【模块职责】定向验证 INV-04 限频拉回纠正与审计、INV-05 ActionSync 字段加固、INV-06 ConditionalMovementMessages 编解码校验。
// 【上游入口与下游输出】驱动 VillagePositionStream、VillageMotionFields 与 P12ConditionalS2cCodec，断言拉回冷却、skipValidation 归零及非法浮点/参数拦截。
// 【线程模型与不变量】单线程合成纳秒时钟，断言违规仅向发送端限频单播 OP_POSITION_SYNC、不向观察者泄漏，非法协议双向均抛出 IllegalArgumentException。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整拉回冷却、世界坐标界限或 Params 上限时同步更新本回归用例。
package org.jfzr.net.aoi;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.net.aoi.VillagePositionStream.ActionSync;
import org.jfzr.net.aoi.VillagePositionStream.PositionSync;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.P12ConditionalS2cCodec.ActionSyncData;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class VillagePullbackAndCodecHardeningTest {
  private static final long MS = 1_000_000L;
  private static final int MAP_TYPE_TAG = 52878;

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void expectIllegalArg(Runnable action, String label) {
    boolean threw = false;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      threw = true;
    }
    check(threw, "expected IllegalArgumentException for " + label);
  }

  private static Session makeSession(
      SessionManager sm, int charId, String stage, String sector, float x, float z) {
    var ch = new EmbeddedChannel();
    var s = new Session("s-" + charId, ch, Stage.GAME);
    s.characterId(charId);
    s.playerSerial(100 + charId);
    s.villageEntry(true);
    s.currentStage(stage);
    s.combatSector(sector);
    s.identityFrameSent(true);
    s.villageASent(true);
    s.sceneIdentity(new RoleBusinessFrames.Scene(
        100 + charId, 1, 1, stage, x, 0f, z, 0f, 0f, 1f, 1f, 1f, 1f, charId, false, true));
    sm.add(s);
    return s;
  }

  private static void testInv04RateLimitedPullbackAndGuards() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    var stream = new VillagePositionStream(
        sm, (p, pk) -> rx.computeIfAbsent(p.characterId(), k -> new ArrayList<>()).add(pk), clock::get, 10.0);

    Session alice = makeSession(sm, 1, "TownA", "S1", 0f, 0f);
    makeSession(sm, 2, "TownA", "S1", 10f, 0f);

    // No lastAcceptedPos yet -> rejected spoof must not send pullback
    Packet earlySpoof = VillagePositionStream.encodePositionSync(
        alice.playerSerial(), new float[] {50_000f, 0f, 0f}, 10);
    check(stream.onMovementUplink(alice, earlySpoof) == 0, "early spoof without anchor rejected");
    check(rx.isEmpty(), "no pullback sent before lastAcceptedPos anchor exists");

    // Establish valid anchor at (10, 0, 20)
    float[] anchor = new float[] {10f, 0f, 20f};
    Packet legit = VillagePositionStream.encodePositionSync(alice.playerSerial(), anchor, 100);
    check(stream.onMovementUplink(alice, legit) == 1, "legitimate anchor move accepted");
    rx.clear();

    // First spoof triggers pullback OP_POSITION_SYNC to sender only
    clock.addAndGet(10 * MS);
    Packet spoof1 = VillagePositionStream.encodePositionSync(
        alice.playerSerial(), new float[] {50_000f, 0f, 0f}, 110);
    check(stream.onMovementUplink(alice, spoof1) == 0, "spoof1 rejected");
    check(!rx.containsKey(2), "observer must receive 0 packets on spoof1");
    check(rx.get(1) != null && rx.get(1).size() == 1, "sender must receive 1 pullback on spoof1");
    Packet pb1 = rx.get(1).get(0);
    check(pb1.opcode() == VillagePositionStream.OP_POSITION_SYNC, "pullback opcode must be 0xA8B2");
    PositionSync decodedPb1 = VillagePositionStream.decodePositionSync(pb1.body());
    check(decodedPb1.serial() == alice.playerSerial(), "pullback serial matches sender");
    check(decodedPb1.x() == anchor[0] && decodedPb1.y() == anchor[1] && decodedPb1.z() == anchor[2],
        "pullback coordinates match lastAcceptedPos");
    check(decodedPb1.timeStamp() == 100, "pullback timestamp matches last accepted timestamp");

    // Rapid spoofs within 200ms cooldown must NOT emit additional pullback frames
    for (int i = 0; i < 5; i++) {
      clock.addAndGet(30 * MS);
      Packet spoof = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {50_000f + i, 0f, 0f}, 120 + i);
      check(stream.onMovementUplink(alice, spoof) == 0, "rapid spoof rejected");
    }
    check(rx.get(1).size() == 1, "pullback must remain rate-limited within 200ms");
    check(!rx.containsKey(2), "observer still receives 0 packets during spoof burst");

    // Advance past 200ms cooldown -> next spoof emits second pullback
    clock.addAndGet(60 * MS);
    Packet spoofAfterCooldown = VillagePositionStream.encodePositionSync(
        alice.playerSerial(), new float[] {60_000f, 0f, 0f}, 200);
    check(stream.onMovementUplink(alice, spoofAfterCooldown) == 0, "post-cooldown spoof rejected");
    check(rx.get(1).size() == 2, "second pullback sent after >= 200ms cooldown");

    // canBroadcast == false must suppress pullback even after cooldown
    clock.addAndGet(300 * MS);
    alice.identityFrameSent(false);
    Packet unreadySpoof = VillagePositionStream.encodePositionSync(
        alice.playerSerial(), new float[] {70_000f, 0f, 0f}, 300);
    check(stream.onMovementUplink(alice, unreadySpoof) == 0, "unready spoof rejected");
    check(rx.get(1).size() == 2, "no pullback sent when canBroadcast(sender) is false");
  }

  @SuppressWarnings("unchecked")
  private static int motionStateCount(VillagePositionStream stream) throws Exception {
    Field statesField = VillagePositionStream.class.getDeclaredField("motionStates");
    statesField.setAccessible(true);
    return ((Map<Session, ?>) statesField.get(stream)).size();
  }

  private static void testPreAnchorBadWireAndTownSwitchSuppressPullback() throws Exception {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    var stream = new VillagePositionStream(
        sm, (p, pk) -> rx.computeIfAbsent(p.characterId(), k -> new ArrayList<>()).add(pk), clock::get, 10.0);

    Session alice = makeSession(sm, 1, "TownA", "S1", 0f, 0f);
    Session bob = makeSession(sm, 2, "TownA", "S1", 10f, 0f);

    // 1. Truncated 3-byte 0x66DC bad_wire before anchor -> 0 frames sent, 0 motionStates allocated
    Packet truncatedAction = new Packet(VillagePositionStream.OP_ACTION_SYNC, new byte[] {1, 2, 3});
    check(stream.onMovementUplink(alice, truncatedAction) == 0, "truncated 0x66DC rejected");
    check(rx.isEmpty(), "bad_wire before anchor must send 0 frames");
    check(motionStateCount(stream) == 0, "bad_wire before anchor must not allocate MotionState");

    // 2. Establish accepted anchor in TownA, then switch to TownB
    Packet legitTownA = VillagePositionStream.encodePositionSync(
        alice.playerSerial(), new float[] {10f, 0f, 10f}, 100);
    check(stream.onMovementUplink(alice, legitTownA) == 1, "TownA anchor move accepted");
    rx.clear();

    float[] townBSpawn = new float[] {30f, 0f, 40f};
    alice.currentStage("TownB");
    alice.sceneIdentity(new RoleBusinessFrames.Scene(
        alice.playerSerial(), 1, 1, "TownB", townBSpawn[0], townBSpawn[1], townBSpawn[2],
        0f, 0f, 1f, 1f, 1f, 1f, alice.characterId(), false, true));
    bob.currentStage("TownB");
    bob.sceneIdentity(new RoleBusinessFrames.Scene(
        bob.playerSerial(), 1, 1, "TownB", 35f, 0f, 40f,
        0f, 0f, 1f, 1f, 1f, 1f, bob.characterId(), false, true));

    // bad_wire in TownB before new anchor -> 0 pullbacks, local position stays at TownB spawn
    alice.scenePosition(new float[] {500f, 0f, 500f});
    check(stream.onMovementUplink(alice, truncatedAction) == 0, "post-switch bad_wire rejected");
    check(rx.isEmpty(), "post-switch bad_wire before new anchor must send 0 pullbacks");
    check(Arrays.equals(alice.scenePosition(), townBSpawn),
        "post-switch bad_wire must locally reset drifted scenePosition to TownB spawn");

    // First-packet teleport in TownB before new anchor -> 0 pullbacks, local position stays at TownB spawn
    Packet townBSpoof = VillagePositionStream.encodePositionSync(
        alice.playerSerial(), new float[] {50_000f, 0f, 40f}, 200);
    check(stream.onMovementUplink(alice, townBSpoof) == 0, "post-switch first-packet teleport rejected");
    check(rx.isEmpty(), "post-switch first-packet teleport before new anchor must send 0 pullbacks");
    check(Arrays.equals(alice.scenePosition(), townBSpawn),
        "post-switch first-packet teleport must keep scenePosition at TownB spawn");

    // Establish new accepted anchor in TownB -> subsequent spoof triggers pullback to TownB anchor
    clock.addAndGet(50 * MS);
    float[] townBAnchor = new float[] {35f, 0f, 42f};
    Packet legitTownB = VillagePositionStream.encodePositionSync(alice.playerSerial(), townBAnchor, 250);
    check(stream.onMovementUplink(alice, legitTownB) == 1, "TownB anchor move accepted");
    rx.clear();

    clock.addAndGet(10 * MS);
    Packet townBSpoof2 = VillagePositionStream.encodePositionSync(
        alice.playerSerial(), new float[] {50_000f, 0f, 42f}, 260);
    check(stream.onMovementUplink(alice, townBSpoof2) == 0, "post-anchor TownB spoof rejected");
    check(rx.get(1) != null && rx.get(1).size() == 1, "post-anchor TownB spoof triggers 1 pullback");
    PositionSync pb = VillagePositionStream.decodePositionSync(rx.get(1).get(0).body());
    check(pb.x() == townBAnchor[0] && pb.y() == townBAnchor[1] && pb.z() == townBAnchor[2]
        && pb.timeStamp() == 250, "pullback carries TownB accepted anchor and timestamp");
  }

  private static void testInv05ActionSyncFiniteTimesAndSkipValidationZeroed() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    var stream = new VillagePositionStream(
        sm, (p, pk) -> rx.computeIfAbsent(p.characterId(), k -> new ArrayList<>()).add(pk), clock::get, 10.0);

    Session alice = makeSession(sm, 1, "TownA", "S1", 0f, 0f);
    makeSession(sm, 2, "TownA", "S1", 10f, 0f);

    int[] nonFiniteBits = {
        Float.floatToRawIntBits(Float.NaN),
        Float.floatToRawIntBits(Float.POSITIVE_INFINITY),
        Float.floatToRawIntBits(Float.NEGATIVE_INFINITY),
        0xFFFF_FFFE,
        0xFFFF_FFFF,
    };
    for (int badBits : nonFiniteBits) {
      ActionSync badClientTime = new ActionSync(
          alice.playerSerial(), 1, 777, Map.of(), 1f, 0f, 1f,
          (short) 1, (short) 0, (short) 0, (short) 1, badBits, 123, 0,
          Float.floatToRawIntBits(0.5f), false);
      Packet wire1 = VillagePositionStream.encodeActionSync(alice.playerSerial(), badClientTime);
      expectIllegalArg(() -> VillagePositionStream.decodeActionSync(wire1.body()),
          "decodeActionSync non-finite clientTime=0x" + Integer.toHexString(badBits));
      check(stream.onMovementUplink(alice, wire1) == 0, "uplink rejects non-finite clientTime");
      check(stream.broadcastActionSync(alice, badClientTime) == 0, "broadcast rejects non-finite clientTime");

      ActionSync badPrevTime = new ActionSync(
          alice.playerSerial(), 2, 777, Map.of(), 1f, 0f, 1f,
          (short) 1, (short) 0, (short) 0, (short) 1,
          Float.floatToRawIntBits(1.0f), 123, 1, badBits, false);
      Packet wire2 = VillagePositionStream.encodeActionSync(alice.playerSerial(), badPrevTime);
      expectIllegalArg(() -> VillagePositionStream.decodeActionSync(wire2.body()),
          "decodeActionSync non-finite prevActionPlayTime=0x" + Integer.toHexString(badBits));
      check(stream.onMovementUplink(alice, wire2) == 0, "uplink rejects non-finite prevActionPlayTime");
      check(stream.broadcastActionSync(alice, badPrevTime) == 0, "broadcast rejects non-finite prevActionPlayTime");
    }
    check(rx.isEmpty(), "no packets delivered for non-finite ActionSync times");

    // encodeActionSync must zero out skipValidation=true
    ActionSync skipTrue = new ActionSync(
        alice.playerSerial(), 3, 777, Map.of("k", "v"), 2f, 0f, 2f,
        (short) 1, (short) 0, (short) 0, (short) 1,
        Float.floatToRawIntBits(2.0f), 456, 2, Float.floatToRawIntBits(0.25f), true);
    Packet encoded = VillagePositionStream.encodeActionSync(alice.playerSerial(), skipTrue);
    ActionSync decodedEncoded = VillagePositionStream.decodeActionSync(encoded.body());
    check(!decodedEncoded.skipValidation(), "encodeActionSync must force skipValidation=false");

    // Simulate raw client wire packet with skipValidation=1 -> forwarded frame must have skipValidation=false
    byte[] rawBody = Arrays.copyOf(encoded.body(), encoded.body().length);
    rawBody[rawBody.length - 1] = 1;
    check(VillagePositionStream.decodeActionSync(rawBody).skipValidation(),
        "raw client wire packet carries skipValidation=true");
    check(stream.onMovementUplink(alice, new Packet(VillagePositionStream.OP_ACTION_SYNC, rawBody)) == 1,
        "valid ActionSync with client skipValidation=1 delivered after sanitization");
    check(rx.get(2) != null && rx.get(2).size() == 1, "observer received 1 sanitized ActionSync");
    ActionSync forwarded = VillagePositionStream.decodeActionSync(rx.get(2).get(0).body());
    check(!forwarded.skipValidation(), "broadcasted ActionSync must clear skipValidation to false");
  }

  private static ActionSyncData validData(
      boolean existParams, Map<String, String> params,
      float x, float y, float z, float absTime, float prevTime) {
    return new ActionSyncData(
        101, 202, 0x1234, existParams, params,
        x, y, z, (short) 1, (short) 0, (short) 0, (short) 1,
        absTime, 777, 201, prevTime, false, 5001, (short) 1, false);
  }

  private static byte[] rawVillageActionWire(float x, float y, float z, float absTime) {
    PacketWriter w = new PacketWriter();
    w.u32(101).u32(202).u32(0x1234).u8(0);
    w.f32(x).f32(y).f32(z);
    w.u16(1).u16(0).u16(0).u16(1);
    w.f32(absTime);
    return w.toByteArray();
  }

  private static byte[] rawActionWire(float x, float y, float z, float absTime, float prevTime) {
    PacketWriter w = new PacketWriter();
    w.bytes(rawVillageActionWire(x, y, z, absTime));
    w.u32(777).u32(201).f32(prevTime).u8(0);
    return w.toByteArray();
  }

  private static byte[] rawPassiveActionParamsWire(Map<String, String> params) {
    PacketWriter w = new PacketWriter();
    w.u32(101).u32(202).u32(0x1234).u8(1);
    w.u16(OpcodeHash.hash16("Params")).u16(MAP_TYPE_TAG).u32(params.size());
    for (var entry : params.entrySet()) {
      w.bytes(RoleListBuilder.wstr(entry.getKey()));
      w.bytes(RoleListBuilder.wstr(entry.getValue()));
    }
    return w.toByteArray();
  }

  private static void testInv06ConditionalMovementMessagesHardening() {
    float[] badCoords = {Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 1e30f, -1e30f, 100_001f};
    for (float bad : badCoords) {
      expectIllegalArg(
          () -> P12ConditionalS2cCodec.encodeActionSync(
              P12ConditionalS2cCodec.OP_VILLAGE_ACTION_SYNC,
              validData(false, Map.of(), bad, 0f, 0f, 1f, 0f)),
          "encode village posX=" + bad);
      expectIllegalArg(
          () -> P12ConditionalS2cCodec.encodeActionSync(
              P12ConditionalS2cCodec.OP_ACTION_SYNC,
              validData(false, Map.of(), 0f, bad, 0f, 1f, 0f)),
          "encode action posY=" + bad);
      expectIllegalArg(
          () -> P12ConditionalS2cCodec.decodeActionSync(
              P12ConditionalS2cCodec.OP_VILLAGE_ACTION_SYNC,
              rawVillageActionWire(0f, 0f, bad, 1f)),
          "decode village posZ=" + bad);
    }

    float[] badTimes = {Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY};
    for (float badTime : badTimes) {
      expectIllegalArg(
          () -> P12ConditionalS2cCodec.encodeActionSync(
              P12ConditionalS2cCodec.OP_VILLAGE_ACTION_SYNC,
              validData(false, Map.of(), 1f, 2f, 3f, badTime, 0f)),
          "encode absTime=" + badTime);
      expectIllegalArg(
          () -> P12ConditionalS2cCodec.decodeActionSync(
              P12ConditionalS2cCodec.OP_VILLAGE_ACTION_SYNC,
              rawVillageActionWire(1f, 2f, 3f, badTime)),
          "decode absTime=" + badTime);
      expectIllegalArg(
          () -> P12ConditionalS2cCodec.encodeActionSync(
              P12ConditionalS2cCodec.OP_ACTION_SYNC,
              validData(false, Map.of(), 1f, 2f, 3f, 1f, badTime)),
          "encode prevTime=" + badTime);
      expectIllegalArg(
          () -> P12ConditionalS2cCodec.decodeActionSync(
              P12ConditionalS2cCodec.OP_ACTION_SYNC,
              rawActionWire(1f, 2f, 3f, 1f, badTime)),
          "decode prevTime=" + badTime);
    }

    // Params > 16 entries rejected on encode & decode
    Map<String, String> tooMany = new LinkedHashMap<>();
    for (int i = 0; i < 17; i++) {
      tooMany.put("k" + i, "v" + i);
    }
    expectIllegalArg(
        () -> P12ConditionalS2cCodec.encodeActionSync(
            P12ConditionalS2cCodec.OP_PASSIVE_ACTION_SYNC,
            validData(true, tooMany, 0f, 0f, 0f, 0f, 0f)),
        "encode Params > 16 entries");
    expectIllegalArg(
        () -> P12ConditionalS2cCodec.decodeActionSync(
            P12ConditionalS2cCodec.OP_PASSIVE_ACTION_SYNC,
            rawPassiveActionParamsWire(tooMany)),
        "decode Params > 16 entries");

    // Params key/value > 128 chars rejected on encode & decode
    Map<String, String> tooLong = Map.of("k", "X".repeat(129));
    expectIllegalArg(
        () -> P12ConditionalS2cCodec.encodeActionSync(
            P12ConditionalS2cCodec.OP_PASSIVE_ACTION_SYNC,
            validData(true, tooLong, 0f, 0f, 0f, 0f, 0f)),
        "encode Params value > 128 chars");
    expectIllegalArg(
        () -> P12ConditionalS2cCodec.decodeActionSync(
            P12ConditionalS2cCodec.OP_PASSIVE_ACTION_SYNC,
            rawPassiveActionParamsWire(tooLong)),
        "decode Params value > 128 chars");

    // Boundary valid: 16 entries, 128-char value (within 4096 total bytes) round-trips cleanly
    Map<String, String> validParams = new LinkedHashMap<>();
    validParams.put("longKey", "Y".repeat(128));
    for (int i = 1; i < 16; i++) {
      validParams.put("k" + i, "v" + i);
    }
    Packet okPkt = P12ConditionalS2cCodec.encodeActionSync(
        P12ConditionalS2cCodec.OP_ACTION_SYNC,
        validData(true, validParams, 99_999f, -50f, 123.5f, 42.5f, 1.25f));
    ActionSyncData okDec = P12ConditionalS2cCodec.decodeActionSync(
        P12ConditionalS2cCodec.OP_ACTION_SYNC, okPkt.body());
    check(validParams.equals(okDec.params()), "valid 16-entry Params must round-trip intact");
    check(okDec.posX() == 99_999f && okDec.clientAbsoluteTime() == 42.5f && okDec.prevActionPlayTime() == 1.25f,
        "valid coordinates and times must round-trip intact");
  }

  public static void main(String[] args) throws Exception {
    testInv04RateLimitedPullbackAndGuards();
    testPreAnchorBadWireAndTownSwitchSuppressPullback();
    testInv05ActionSyncFiniteTimesAndSkipValidationZeroed();
    testInv06ConditionalMovementMessagesHardening();
    System.out.println("PASS: VillagePullbackAndCodecHardeningTest");
  }
}
