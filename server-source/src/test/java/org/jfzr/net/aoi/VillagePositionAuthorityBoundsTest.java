// 【模块职责】对抗回归测试：验证 INV-01 首包锚点投毒、INV-02 非 AOI 包 0x1E82 绕过、INV-03 1e30f AOI 隐身与 INV-10 回城落点污染。
// 【上游入口与下游输出】通过 EmbeddedChannel 与内存会话驱动 VillageReturnSync、VillagePositionStream、SessionVillagePose 与 SpatialAoiGrid.Scenes。
// 【线程模型与不变量】纯内存单线程顺序执行，断言非法坐标与超距瞬移零副作用且合法小步移动与回城点记录保持可用。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整世界坐标上限或辅助位置包位移阈值时同步更新本回归断言。
package org.jfzr.net.aoi;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.game.VillageReturnSync;
import org.jfzr.net.aoi.VillagePositionStream.ActionSync;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class VillagePositionAuthorityBoundsTest {
  private static final int OP_SYNC_LIST = 0x1E82;
  private static final int OP_AUX_SIMPLE = 2408;
  private static final int OP_AUX_EXT_SHORT = 63650;
  private static final int OP_AUX_EXT_LONG = 16108;

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static Session makeVillageSession(
      SessionManager sm, int charId, float x, float y, float z) {
    var ch = new EmbeddedChannel();
    var s = new Session("s-" + charId, ch, Stage.GAME);
    s.characterId(charId);
    s.playerSerial(100 + charId);
    s.villageEntry(true);
    s.currentStage("TownA");
    s.combatSector("Sector1");
    s.identityFrameSent(true);
    s.villageASent(true);
    s.sceneIdentity(new RoleBusinessFrames.Scene(
        100 + charId, 1, 1, "TownA", x, y, z, 0f, 0f, 1f, 1f, 1f, 1f, charId, false, true));
    sm.add(s);
    return s;
  }

  private static Packet encode0x1E82(int serial, float[]... points) {
    PacketWriter w = new PacketWriter();
    w.u16(OpcodeHash.hash16("SyncList")).u16(52878).u32(points.length);
    for (int i = 0; i < points.length; i++) {
      float[] p = points[i];
      w.u32(serial)
          .u16(OpcodeHash.hash16("item_second_" + i))
          .u16(5073)
          .f32(p[0]).f32(p[1]).f32(p[2])
          .f32(0f).f32(0f).f32(0f).f32(0f).f32(0f)
          .u8(0).u8(0);
    }
    return new Packet(OP_SYNC_LIST, w.toByteArray());
  }

  private static Packet encodeAux2408(int serial, float x, float y, float z) {
    PacketWriter w = new PacketWriter();
    w.u32(serial).f32(x).f32(y).f32(z).f32(0f).f32(0f).f32(0f);
    return new Packet(OP_AUX_SIMPLE, w.toByteArray());
  }

  private static Packet encodeAux63650(int serial, float x, float y, float z) {
    PacketWriter w = new PacketWriter();
    w.u32(serial).u32(0).u32(0).u8(0)
        .f32(x).f32(y).f32(z)
        .u16(0).u16(0).u16(0).u16(0)
        .f32(0f);
    return new Packet(OP_AUX_EXT_SHORT, w.toByteArray());
  }

  private static Packet encodeAux16108(int serial, float x, float y, float z) {
    PacketWriter w = new PacketWriter();
    w.u32(serial).u32(0).u32(0).u8(0)
        .f32(x).f32(y).f32(z)
        .u16(0).u16(0).u16(0).u16(0)
        .f32(0f)
        .u32(0).u32(0).f32(0f).u8(0)
        .u32(0).u16(0).u8(0);
    return new Packet(OP_AUX_EXT_LONG, w.toByteArray());
  }

  private static ActionSync sampleAction(int serial, float x, float y, float z, int clientTime) {
    return new ActionSync(
        serial, 1, 777, Map.of(), x, y, z,
        (short) 1, (short) 0, (short) 0, (short) 1, clientTime, 1, 0, 0, false);
  }

  private static void testInv01FirstPacketAnchorPoisoningBlocked() {
    SessionManager sm = new SessionManager();
    List<Packet> delivered = new ArrayList<>();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    // Brand-new session without prior introduced() or prior movement uplink
    Session alice = makeVillageSession(sm, 1, 0f, 0f, 0f);
    Session bob = makeVillageSession(sm, 2, 10f, 0f, 0f);
    var stream = new VillagePositionStream(
        sm,
        (p, pk) -> {
          if (p == bob) {
            delivered.add(pk);
          }
        },
        clock::get,
        10.0);
    float[] origin = new float[] {0f, 0f, 0f};
    float[] spoof = new float[] {50_000f, 0f, 50_000f};

    // Simulate GameHandler order: VillageReturnSync.notePosition -> changed -> onMovementUplink
    Packet spoofPos = VillagePositionStream.encodePositionSync(alice.playerSerial(), spoof, 10);
    VillageReturnSync.notePosition(alice, spoofPos);
    check(Arrays.equals(alice.scenePosition(), origin),
        "INV-01: notePosition must not overwrite scenePosition on 0xA8B2");
    stream.changed(alice);
    check(stream.onMovementUplink(alice, spoofPos) == 0,
        "INV-01: first-packet 0xA8B2 teleport must be rejected");
    check(Arrays.equals(alice.scenePosition(), origin),
        "INV-01: scenePosition remains at spawn origin after 0xA8B2 spoof");

    Packet spoofDir = VillagePositionStream.encodeDirectionSync(
        alice.playerSerial(), spoof, (short) 1, (short) 0, (short) 0, (short) 0);
    VillageReturnSync.notePosition(alice, spoofDir);
    stream.changed(alice);
    check(stream.onMovementUplink(alice, spoofDir) == 0,
        "INV-01: first-packet 0x1379 teleport must be rejected");
    check(Arrays.equals(alice.scenePosition(), origin),
        "INV-01: scenePosition remains at spawn origin after 0x1379 spoof");

    Packet spoofAct = VillagePositionStream.encodeActionSync(
        alice.playerSerial(), sampleAction(alice.playerSerial(), spoof[0], spoof[1], spoof[2], 10));
    VillageReturnSync.notePosition(alice, spoofAct);
    stream.changed(alice);
    check(stream.onMovementUplink(alice, spoofAct) == 0,
        "INV-01: first-packet 0x66DC teleport must be rejected");
    check(Arrays.equals(alice.scenePosition(), origin),
        "INV-01: scenePosition remains at spawn origin after 0x66DC spoof");
    check(delivered.isEmpty(), "INV-01: observer receives 0 spoofed frames");

    // Legitimate AOI moves must update scenePosition AND record ReturnPoint for gate departure
    clock.addAndGet(100_000_000L);
    float[] step1 = new float[] {10f, 0f, 5f};
    Packet legit1 = VillagePositionStream.encodePositionSync(alice.playerSerial(), step1, 100);
    VillageReturnSync.notePosition(alice, legit1);
    check(stream.onMovementUplink(alice, legit1) == 1, "legitimate 0xA8B2 step1 accepted");

    clock.addAndGet(100_000_000L);
    float[] step2 = new float[] {20f, 0f, 10f};
    Packet legit2 = VillagePositionStream.encodePositionSync(alice.playerSerial(), step2, 200);
    VillageReturnSync.notePosition(alice, legit2);
    check(stream.onMovementUplink(alice, legit2) == 1, "legitimate 0xA8B2 step2 accepted");

    VillageReturnSync.enterGate(alice);
    StageLicenseDao.ReturnPoint gateDep = VillageReturnSync.departure(alice);
    check(gateDep != null && Arrays.equals(gateDep.position(), step1),
        "AOI movement must sync village ReturnPoint so gate departure returns previous valid position");
  }

  private static void testInv02AuxiliaryPacketsEnforceDisplacementAndAllowSmallSteps() {
    SessionManager sm = new SessionManager();
    Session alice = makeVillageSession(sm, 10, 100f, 0f, 100f);
    float[] start = new float[] {100f, 0f, 100f};

    // Teleport via 0x1E82 (500m = 5000 units) must be rejected
    VillageReturnSync.notePosition(alice, encode0x1E82(alice.playerSerial(), new float[] {5100f, 0f, 100f}));
    check(Arrays.equals(alice.scenePosition(), start), "INV-02: 0x1E82 horizontal teleport rejected");

    // Vertical climb hack via 0x1E82 (+100 units = 10m > 6m climb burst) must be rejected
    VillageReturnSync.notePosition(alice, encode0x1E82(alice.playerSerial(), new float[] {100f, 100f, 100f}));
    check(Arrays.equals(alice.scenePosition(), start), "INV-02: 0x1E82 vertical fly hack rejected");

    // Multi-entry chaining inside single 0x1E82 packet cannot exceed burst from initial anchor
    VillageReturnSync.notePosition(
        alice,
        encode0x1E82(
            alice.playerSerial(),
            new float[] {200f, 0f, 100f},
            new float[] {300f, 0f, 100f},
            new float[] {400f, 0f, 100f}));
    check(Arrays.equals(alice.scenePosition(), new float[] {200f, 0f, 100f}),
        "INV-02: chained 0x1E82 entries beyond burst from initial anchor must be rejected");

    // Other 3 auxiliary opcodes (2408, 63650, 16108) must also reject teleport
    float[] cur = alice.scenePosition();
    VillageReturnSync.notePosition(alice, encodeAux2408(alice.playerSerial(), 5000f, 0f, 5000f));
    VillageReturnSync.notePosition(alice, encodeAux63650(alice.playerSerial(), 5000f, 0f, 5000f));
    VillageReturnSync.notePosition(alice, encodeAux16108(alice.playerSerial(), 5000f, 0f, 5000f));
    check(Arrays.equals(alice.scenePosition(), cur),
        "INV-02: auxiliary opcodes 2408/63650/16108 teleport must be rejected");

    // Legitimate small-step 0x1E82 movement must succeed
    float[] smallStep = new float[] {215f, 0f, 110f};
    VillageReturnSync.notePosition(alice, encode0x1E82(alice.playerSerial(), smallStep));
    check(Arrays.equals(alice.scenePosition(), smallStep),
        "INV-02: legitimate small-step 0x1E82 movement must be accepted");

    // Uninitialized anchor (scenePosition == null) must reject auxiliary packet
    alice.scenePosition(null);
    VillageReturnSync.notePosition(alice, encode0x1E82(alice.playerSerial(), new float[] {10f, 0f, 10f}));
    check(alice.scenePosition() == null,
        "INV-02: auxiliary packet must not establish position when anchor is null");
  }

  private static void testInv03ExtremeCoordsBlockedAndAoiVisibilityPreserved() {
    SessionManager sm = new SessionManager();
    var scenes = new SpatialAoiGrid.Scenes();
    var stream = new VillagePositionStream(sm, (p, pk) -> {}, System::nanoTime, 10.0);

    Session alice = makeVillageSession(sm, 20, 0f, 0f, 0f);
    Session bob = makeVillageSession(sm, 21, 50f, 0f, 0f);
    scenes.update(alice);
    scenes.update(bob);
    check(scenes.candidates(bob, sm).contains(alice), "alice initially visible in SpatialAoiGrid");

    // SessionVillagePose must reject 1e30f for both scenePosition and sceneDirection
    boolean posRejected = false;
    try {
      alice.scenePosition(new float[] {1e30f, 0f, 0f});
    } catch (IllegalArgumentException expected) {
      posRejected = true;
    }
    check(posRejected, "INV-03: SessionVillagePose.scenePosition must reject 1e30f");

    boolean dirRejected = false;
    try {
      alice.sceneDirection(new float[] {1e30f, 0f, 0f});
    } catch (IllegalArgumentException expected) {
      dirRejected = true;
    }
    check(dirRejected, "INV-03: SessionVillagePose.sceneDirection must reject 1e30f");

    // Auxiliary 0x1E82 carrying 1e30f must be dropped without evicting alice from AOI
    VillageReturnSync.notePosition(alice, encode0x1E82(alice.playerSerial(), new float[] {1e30f, 0f, 0f}));
    scenes.update(alice);
    Collection<Session> visibleAfterAux = scenes.candidates(bob, sm);
    check(visibleAfterAux.contains(alice),
        "INV-03: 1e30f via 0x1E82 must not evict actor from SpatialAoiGrid (no invisibility)");

    // AOI movement uplink carrying 1e30f must be rejected without evicting alice
    Packet extremePos = VillagePositionStream.encodePositionSync(
        alice.playerSerial(), new float[] {1e30f, 0f, 0f}, 10);
    VillageReturnSync.notePosition(alice, extremePos);
    check(stream.onMovementUplink(alice, extremePos) == 0,
        "INV-03: 1e30f via 0xA8B2 must be rejected");
    scenes.update(alice);
    check(scenes.candidates(bob, sm).contains(alice),
        "INV-03: alice remains visible in SpatialAoiGrid after 1e30f 0xA8B2");
    check(VillageMotionFields.isWithinWorldBounds(100_000f, -100_000f, 0f),
        "boundary +-100_000f is within world bounds");
    check(!VillageMotionFields.isWithinWorldBounds(100_001f, 0f, 0f),
        "100_001f exceeds world bounds");
    check(!VillageMotionFields.isWithinWorldBounds(1e30f, 0f, 0f),
        "1e30f exceeds world bounds");
  }

  private static void testInv10ReturnDestinationAndDepartureBoundsHardened() {
    SessionManager sm = new SessionManager();
    Session alice = makeVillageSession(sm, 30, 50f, 0f, 50f);

    // Polluted pendingVillageReturn (e.g., from legacy DB) with 1e30f must be rejected
    alice.pendingVillageReturn(
        new StageLicenseDao.ReturnPoint(30L, "TownA", "Sector1", 1e30f, 0f, 0f));
    check(VillageReturnSync.destination(alice, 30L) == null,
        "INV-10: VillageReturnSync.destination must return null for 1e30f ReturnPoint");

    // Valid pendingVillageReturn must succeed
    alice.pendingVillageReturn(
        new StageLicenseDao.ReturnPoint(30L, "TownA", "Sector1", 120f, 0f, 240f));
    check(Arrays.equals(VillageReturnSync.destination(alice, 30L), new float[] {120f, 0f, 240f}),
        "INV-10: VillageReturnSync.destination must return valid coordinates");

    // Polluted gateReturnPoint with 1e30f must be rejected by departure()
    alice.recordVillagePosition(
        new StageLicenseDao.ReturnPoint(30L, "TownA", "Sector1", 1e30f, 0f, 0f));
    alice.recordVillagePosition(
        new StageLicenseDao.ReturnPoint(30L, "TownA", "Sector1", 55f, 0f, 55f));
    VillageReturnSync.enterGate(alice);
    check(VillageReturnSync.departure(alice) == null,
        "INV-10: VillageReturnSync.departure must return null for polluted 1e30f gateReturnPoint");
  }

  private static void testAuxiliaryBurstRateLimitBlocks100FrameChainTeleport() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(10_000_000_000L);

    // 100 consecutive 0x1E82 frames with +149 world-unit step at fixed clock
    Session alice = makeVillageSession(sm, 40, 0f, 0f, 0f);
    for (int i = 1; i <= 100; i++) {
      VillageReturnSync.notePosition(
          alice, encode0x1E82(alice.playerSerial(), new float[] {i * 149f, 0f, 0f}), clock::get);
    }
    float[] posAfter1E82 = alice.scenePosition();
    check(posAfter1E82 != null && posAfter1E82[0] <= 150f && posAfter1E82[0] >= 0f,
        "0x1E82 100-frame burst must cap total displacement <= 150 units, got x="
            + (posAfter1E82 == null ? "null" : posAfter1E82[0]));
    StageLicenseDao.ReturnPoint dep1E82 = VillageReturnSync.departure(alice);
    check(dep1E82 != null && dep1E82.x() <= 150f,
        "0x1E82 100-frame burst must not pollute VillageReturnSync.departure, got x="
            + (dep1E82 == null ? "null" : dep1E82.x()));

    // Advance clock by 1s and verify legitimate small-step movement is accepted again
    clock.addAndGet(1_000_000_000L);
    float[] recovered1E82 = new float[] {posAfter1E82[0] + 25f, 0f, 10f};
    VillageReturnSync.notePosition(
        alice, encode0x1E82(alice.playerSerial(), recovered1E82), clock::get);
    check(Arrays.equals(alice.scenePosition(), recovered1E82),
        "0x1E82 legitimate small-step movement must succeed after 1s clock advance");

    // 100 consecutive 2408 frames with +149 world-unit step at fixed clock
    Session bob = makeVillageSession(sm, 41, 0f, 0f, 0f);
    for (int i = 1; i <= 100; i++) {
      VillageReturnSync.notePosition(
          bob, encodeAux2408(bob.playerSerial(), i * 149f, 0f, 0f), clock::get);
    }
    float[] posAfter2408 = bob.scenePosition();
    check(posAfter2408 != null && posAfter2408[0] <= 150f && posAfter2408[0] >= 0f,
        "2408 100-frame burst must cap total displacement <= 150 units, got x="
            + (posAfter2408 == null ? "null" : posAfter2408[0]));
    StageLicenseDao.ReturnPoint dep2408 = VillageReturnSync.departure(bob);
    check(dep2408 != null && dep2408.x() <= 150f,
        "2408 100-frame burst must not pollute VillageReturnSync.departure, got x="
            + (dep2408 == null ? "null" : dep2408.x()));

    // Advance clock by 1s and verify legitimate small-step 2408 movement is accepted again
    clock.addAndGet(1_000_000_000L);
    float[] recovered2408 = new float[] {posAfter2408[0] + 25f, 0f, 10f};
    VillageReturnSync.notePosition(
        bob, encodeAux2408(bob.playerSerial(), recovered2408[0], recovered2408[1], recovered2408[2]),
        clock::get);
    check(Arrays.equals(bob.scenePosition(), recovered2408),
        "2408 legitimate small-step movement must succeed after 1s clock advance");

    // 100 consecutive small-step (+20 world-unit) 0x1E82 frames at fixed clock must also stop at <= 150
    Session carol = makeVillageSession(sm, 42, 0f, 0f, 0f);
    for (int i = 1; i <= 100; i++) {
      VillageReturnSync.notePosition(
          carol, encode0x1E82(carol.playerSerial(), new float[] {i * 20f, 0f, 0f}), clock::get);
    }
    float[] posCarol = carol.scenePosition();
    check(posCarol != null && posCarol[0] <= 150f && posCarol[0] >= 140f,
        "0x1E82 small-step 100-frame burst must cap cumulative displacement <= 150 units, got x="
            + (posCarol == null ? "null" : posCarol[0]));
    VillageReturnSync.enterGate(carol);
    StageLicenseDao.ReturnPoint gateDepCarol = VillageReturnSync.departure(carol);
    check(gateDepCarol != null && gateDepCarol.x() <= 150f,
        "0x1E82 small-step burst must not pollute gate departure, got x="
            + (gateDepCarol == null ? "null" : gateDepCarol.x()));
  }

  public static void main(String[] args) {
    testInv01FirstPacketAnchorPoisoningBlocked();
    testInv02AuxiliaryPacketsEnforceDisplacementAndAllowSmallSteps();
    testInv03ExtremeCoordsBlockedAndAoiVisibilityPreserved();
    testInv10ReturnDestinationAndDepartureBoundsHardened();
    testAuxiliaryBurstRateLimitBlocks100FrameChainTeleport();
    System.out.println("PASS: VillagePositionAuthorityBoundsTest (INV-01, INV-02, INV-03, INV-10, AUX-RATE)");
  }
}
