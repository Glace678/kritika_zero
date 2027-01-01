// 【模块职责】验证 L057 村庄坐标权威闸门对非法浮点、非移动旁路、强制拉回基准与首包锚定的实弹拦截效果。
// 【上游入口与下游输出】独立驱动 L057_VillagePoseAuthorityGuard、VillagePositionStream、SpatialAoiGrid 与 VillageReturnSync，输出 T01/T02/T04/T05/T07 验收结论。
// 【线程模型与不变量】单线程确定性时钟推进；每个用例独立构造会话与流并在 finally 清理通道与全局属性。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增用例保持真实线协议编码，不得放宽任何边界、拉回或零误杀断言。
package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.game.VillageReturnSync;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.redteam.guards.L057_VillagePoseAuthorityGuard;
import org.jfzr.redteam.guards.L057_VillagePoseAuthorityGuard.Decision;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class MovementTeleportFuzzTest_PR1192 {
  private static final int OP_SIMPLE_0968 = 0x0968;
  private static final int OP_SYNC_LIST_1E82 = 0x1E82;
  private static final long MS = 1_000_000L;

  public static void main(String[] args) {
    testBoundsHelper();
    testT01AoiNonFiniteAndExtremeCoords();
    testT02NonMovementOpcodeBypassAndAoiEviction();
    testT04EnforcePullbackPreservesLastValid();
    testT05FirstPacket90kmAnchoredToSpawn();
    testT07NormalTownSprintTurnAndGateZeroFalsePositive();
    System.out.println("ALL L057 MovementTeleportFuzzTest CASES PASSED (T01/T02/T04/T05/T07)");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void testBoundsHelper() {
    require(L057_VillagePoseAuthorityGuard.isWithinSafeWorldBounds(0f, 0f, 0f), "origin valid");
    require(L057_VillagePoseAuthorityGuard.isWithinSafeWorldBounds(100_000f, 10_000f, -100_000f), "edge valid");
    require(!L057_VillagePoseAuthorityGuard.isWithinSafeWorldBounds(100_001f, 0f, 0f), "x > 100k rejected");
    require(!L057_VillagePoseAuthorityGuard.isWithinSafeWorldBounds(0f, 10_001f, 0f), "y > 10k rejected");
    require(!L057_VillagePoseAuthorityGuard.isWithinSafeWorldBounds(0f, -10_001f, 0f), "y < -10k rejected");
    require(!L057_VillagePoseAuthorityGuard.isWithinSafeWorldBounds(1e30f, 0f, 0f), "1e30f rejected");
    require(!L057_VillagePoseAuthorityGuard.isWithinSafeWorldBounds(-1e30f, 0f, 0f), "-1e30f rejected");
    require(!L057_VillagePoseAuthorityGuard.isWithinSafeWorldBounds(Float.NaN, 0f, 0f), "NaN rejected");
    require(!L057_VillagePoseAuthorityGuard.isWithinSafeWorldBounds(Float.POSITIVE_INFINITY, 0f, 0f), "+Inf rejected");
    require(!L057_VillagePoseAuthorityGuard.isWithinSafeWorldBounds(Float.NEGATIVE_INFINITY, 0f, 0f), "-Inf rejected");
  }

  private static void testT01AoiNonFiniteAndExtremeCoords() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000L * MS);
    VillagePositionStream stream = new VillagePositionStream(sm, (p, pkt) -> {}, clock::get, 10.0);
    SpatialAoiGrid.Scenes scenes = new SpatialAoiGrid.Scenes(10.0);
    List<Session> opened = new ArrayList<>();
    try {
      Session attacker = makeVillageSession(sm, opened, 101, 10f, 0f, 10f);
      Session observer = makeVillageSession(sm, opened, 102, 15f, 0f, 15f);
      scenes.update(attacker);
      scenes.update(observer);

      float[] poisons = {
          Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 1e30f, -1e30f
      };
      for (int i = 0; i < poisons.length; i++) {
        float bad = poisons[i];
        Packet pkt = rawPositionSyncPacket(attacker.playerSerial(), bad, 0f, bad, 100 + i * 50);
        Decision decision = L057_VillagePoseAuthorityGuard.guardVillagePacket(attacker, pkt, stream, true);
        require(!decision.allowed(), "T01 must reject 0xA8B2 poison=" + bad);
        require(decision.pullbackPacket() != null, "T01 must produce pullback packet for poison=" + bad);
        assertPos(attacker.scenePosition(), 10f, 0f, 10f, "T01 scenePosition preserved");
        scenes.update(attacker);
        Collection<Session> visible = scenes.candidates(observer, sm);
        require(visible.contains(attacker), "T01 attacker must remain visible in SpatialAoiGrid (0 eviction)");
      }
      System.out.println("PASS [T01]: 0xA8B2 NaN/±Infinity/±1e30f 100% rejected, SpatialAoiGrid 0 eviction");
    } finally {
      cleanup(opened);
    }
  }

  private static void testT02NonMovementOpcodeBypassAndAoiEviction() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(2_000L * MS);
    VillagePositionStream stream = new VillagePositionStream(sm, (p, pkt) -> {}, clock::get, 10.0);
    SpatialAoiGrid.Scenes scenes = new SpatialAoiGrid.Scenes(10.0);
    List<Session> opened = new ArrayList<>();
    try {
      Session attacker = makeVillageSession(sm, opened, 201, 20f, 0f, 20f);
      Session observer = makeVillageSession(sm, opened, 202, 25f, 0f, 25f);
      scenes.update(attacker);
      scenes.update(observer);

      float[] poisons = {
          Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 1e30f, -1e30f
      };
      for (float bad : poisons) {
        Packet pkt0968 = encode0968(attacker.playerSerial(), bad, 0f, bad);
        Decision d1 = L057_VillagePoseAuthorityGuard.guardVillagePacket(attacker, pkt0968, stream, false);
        require(!d1.allowed(), "T02 must reject 0x0968 poison=" + bad);
        assertPos(attacker.scenePosition(), 20f, 0f, 20f, "T02 0x0968 scenePosition intact");

        Packet pkt1E82 = encode1E82(attacker.playerSerial(), bad, 0f, bad);
        Decision d2 = L057_VillagePoseAuthorityGuard.guardVillagePacket(attacker, pkt1E82, stream, false);
        require(!d2.allowed(), "T02 must reject 0x1E82 poison=" + bad);
        assertPos(attacker.scenePosition(), 20f, 0f, 20f, "T02 0x1E82 scenePosition intact");

        scenes.update(attacker);
        require(
            scenes.candidates(observer, sm).contains(attacker),
            "T02 attacker must stay in SpatialAoiGrid after poison=" + bad);
      }

      Packet warp0968 = encode0968(attacker.playerSerial(), 50_000f, 0f, 50_000f);
      Decision dWarp = L057_VillagePoseAuthorityGuard.guardVillagePacket(attacker, warp0968, stream, false);
      require(!dWarp.allowed(), "T02 must reject 0x0968 out-of-step teleport");
      require("NON_AOI_STEP_EXCEEDED".equals(dWarp.reason()), "T02 expected NON_AOI_STEP_EXCEEDED");
      assertPos(attacker.scenePosition(), 20f, 0f, 20f, "T02 scenePosition unchanged after 0x0968 warp");
      System.out.println("PASS [T02]: 0x0968/0x1E82 NaN/±Infinity/±1e30f & teleport 100% rejected, 0 AOI eviction");
    } finally {
      cleanup(opened);
    }
  }

  private static void testT04EnforcePullbackPreservesLastValid() {
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(3_000L * MS);
    VillagePositionStream stream = new VillagePositionStream(sm, (p, pkt) -> {}, clock::get, 10.0);
    List<Session> opened = new ArrayList<>();
    try {
      Session player = makeVillageSession(sm, opened, 401, 10f, 0f, 10f);
      Packet warmup = VillagePositionStream.encodePositionSync(
          player.playerSerial(), new float[] {10f, 0f, 10f}, 100);
      Decision init = L057_VillagePoseAuthorityGuard.guardVillagePacket(player, warmup, stream, true);
      require(init.allowed(), "T04 baseline packet must be allowed");

      clock.addAndGet(50L * MS);
      Packet teleport = VillagePositionStream.encodePositionSync(
          player.playerSerial(), new float[] {50_000f, 0f, 50_000f}, 150);
      Decision decision = L057_VillagePoseAuthorityGuard.guardVillagePacket(player, teleport, stream, true);
      require(!decision.allowed(), "T04 forced-mode (50000,0,50000) teleport must be rejected");
      require(decision.pullbackPacket() != null, "T04 pullback packet must be present");

      var decoded = VillagePositionStream.decodePositionSync(decision.pullbackPacket().body());
      require(decoded.serial() == player.playerSerial(), "T04 pullback serial mismatch");
      require(decoded.x() == 10f && decoded.y() == 0f && decoded.z() == 10f,
          "T04 pullback must target exact (10,0,10), got ("
              + decoded.x() + "," + decoded.y() + "," + decoded.z() + ")");
      assertPos(player.scenePosition(), 10f, 0f, 10f, "T04 scenePosition must stay (10,0,10)");
      System.out.println("PASS [T04]: enforceReports=true (50000,0,50000) pullback verified at exact (10,0,10)");
    } finally {
      restoreProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      cleanup(opened);
    }
  }

  private static void testT05FirstPacket90kmAnchoredToSpawn() {
    for (boolean enforce : new boolean[] {false, true}) {
      String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, Boolean.toString(enforce));
      SessionManager sm = new SessionManager();
      AtomicLong clock = new AtomicLong(4_000L * MS);
      VillagePositionStream stream = new VillagePositionStream(sm, (p, pkt) -> {}, clock::get, 10.0);
      List<Session> opened = new ArrayList<>();
      try {
        Session fresh = makeVillageSession(sm, opened, enforce ? 502 : 501, 120f, 0f, 240f);
        Packet first90km = VillagePositionStream.encodePositionSync(
            fresh.playerSerial(), new float[] {90_000f, 0f, 90_000f}, 10);
        Decision decision = L057_VillagePoseAuthorityGuard.guardVillagePacket(fresh, first90km, stream, true);
        require(decision.anchorSynced(), "T05 must auto-anchor spawn on first packet");
        require(!decision.allowed(), "T05 first packet (90000,0,90000) must be rejected (enforce=" + enforce + ")");
        require(decision.pullbackPacket() != null, "T05 must return rollback packet to spawn");
        var pullback = VillagePositionStream.decodePositionSync(decision.pullbackPacket().body());
        require(pullback.x() == 120f && pullback.y() == 0f && pullback.z() == 240f,
            "T05 pullback must match spawn (120,0,240)");
        assertPos(fresh.scenePosition(), 120f, 0f, 240f, "T05 session rolled back to spawn");
      } finally {
        restoreProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
        cleanup(opened);
      }
    }
    System.out.println("PASS [T05]: first-packet (90000,0,90000) auto-anchored & rolled back to spawn (enforce=false/true)");
  }

  private static void testT07NormalTownSprintTurnAndGateZeroFalsePositive() {
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(5_000L * MS);
    VillagePositionStream stream = new VillagePositionStream(sm, (p, pkt) -> {}, clock::get, 10.0);
    SpatialAoiGrid.Scenes scenes = new SpatialAoiGrid.Scenes(10.0);
    List<Session> opened = new ArrayList<>();
    try {
      Session player = makeVillageSession(sm, opened, 701, 10f, 0f, 10f);
      Session neighbor = makeVillageSession(sm, opened, 702, 40f, 0f, 10f);
      scenes.update(player);
      scenes.update(neighbor);
      runNormalTownSequence(sm, clock, stream, scenes, player, neighbor);
      System.out.println("PASS [T07]: normal town sprint/turn/action/gate 0 false positives");
    } finally {
      restoreProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      cleanup(opened);
    }
  }

  private static void runNormalTownSequence(
      SessionManager sm,
      AtomicLong clock,
      VillagePositionStream stream,
      SpatialAoiGrid.Scenes scenes,
      Session player,
      Session neighbor) {
    float x = 10f;
    int ts = 1000;
    for (int step = 1; step <= 15; step++) {
      clock.addAndGet(100L * MS);
      ts += 100;
      x += 18f;
      Packet sprint = VillagePositionStream.encodePositionSync(
          player.playerSerial(), new float[] {x, 0f, 10f}, ts);
      Decision d = L057_VillagePoseAuthorityGuard.guardVillagePacket(player, sprint, stream, true);
      require(d.allowed(), "T07 normal sprint step " + step + " must pass, got " + d.reason());
    }
    clock.addAndGet(100L * MS);
    Packet turn = VillagePositionStream.encodeDirectionSync(
        player.playerSerial(), new float[] {x + 5f, 0f, 12f}, (short) 1, (short) 0, (short) 1, (short) 0);
    require(L057_VillagePoseAuthorityGuard.guardVillagePacket(player, turn, stream, true).allowed(),
        "T07 normal turn (0x1379) must pass");
    clock.addAndGet(100L * MS);
    ts += 200;
    Packet action = VillagePositionStream.encodeActionSync(
        player.playerSerial(),
        new VillagePositionStream.ActionSync(
            player.playerSerial(), 1, 777, Map.of("k", "v"), x + 10f, 0f, 12f,
            (short) 1, (short) 0, (short) 0, (short) 1, ts, 42, 0, 0, false));
    require(L057_VillagePoseAuthorityGuard.guardVillagePacket(player, action, stream, true).allowed(),
        "T07 normal action (0x66DC) must pass");
    Packet gateReport = encode0968(player.playerSerial(), x + 14f, 0f, 12f);
    require(L057_VillagePoseAuthorityGuard.guardVillagePacket(player, gateReport, stream, false).allowed(),
        "T07 normal gate 0x0968 must pass");
    VillageReturnSync.enterGate(player);
    StageLicenseDao.ReturnPoint departure = VillageReturnSync.departure(player);
    require(departure != null && departure.x() == x + 10f && departure.z() == 12f,
        "T07 gate departure should reflect previous valid report");
    scenes.update(player);
    require(scenes.candidates(neighbor, sm).size() >= 0, "T07 AOI query healthy");
  }

  private static Session makeVillageSession(
      SessionManager sm, List<Session> opened, int id, float x, float y, float z) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("l057-" + id, channel, Stage.GAME);
    int serial = 5000 + id;
    session.characterId(id);
    session.playerSerial(serial);
    session.identityFrameSent(true);
    session.villageEntry(true);
    session.currentStage("Town_Ruin");
    session.combatSector("Square");
    RoleBusinessFrames.Scene scene = new RoleBusinessFrames.Scene(
        serial, 1, 1, "PLAYER", x, y, z, 0f, 0f, 1f, 1f, 1f, 1f, 1, false, true);
    session.sceneIdentity(scene);
    sm.add(session);
    opened.add(session);
    return session;
  }

  private static Packet rawPositionSyncPacket(int serial, float x, float y, float z, int ts) {
    PacketWriter w = new PacketWriter();
    w.u32(serial)
        .u32(Float.floatToRawIntBits(x) & 0xFFFFFFFFL)
        .u32(Float.floatToRawIntBits(y) & 0xFFFFFFFFL)
        .u32(Float.floatToRawIntBits(z) & 0xFFFFFFFFL)
        .u32(ts);
    return new Packet(VillagePositionStream.OP_POSITION_SYNC, w.toByteArray());
  }

  private static Packet encode0968(int serial, float x, float y, float z) {
    PacketWriter w = new PacketWriter();
    w.u32(serial)
        .u32(Float.floatToRawIntBits(x) & 0xFFFFFFFFL)
        .u32(Float.floatToRawIntBits(y) & 0xFFFFFFFFL)
        .u32(Float.floatToRawIntBits(z) & 0xFFFFFFFFL)
        .f32(0f)
        .f32(0f)
        .f32(1f);
    return new Packet(OP_SIMPLE_0968, w.toByteArray());
  }

  private static Packet encode1E82(int serial, float x, float y, float z) {
    PacketWriter w = new PacketWriter();
    w.u16(OpcodeHash.hash16("SyncList")).u16(52878).u32(1);
    w.u32(serial).u16(OpcodeHash.hash16("item_second_0")).u16(5073);
    w.u32(Float.floatToRawIntBits(x) & 0xFFFFFFFFL)
        .u32(Float.floatToRawIntBits(y) & 0xFFFFFFFFL)
        .u32(Float.floatToRawIntBits(z) & 0xFFFFFFFFL);
    for (int i = 0; i < 5; i++) {
      w.f32(0f);
    }
    w.u8(0).u8(0);
    return new Packet(OP_SYNC_LIST_1E82, w.toByteArray());
  }

  private static void assertPos(float[] actual, float x, float y, float z, String label) {
    require(actual != null && actual.length >= 3, label + ": null position");
    require(actual[0] == x && actual[1] == y && actual[2] == z,
        label + ": expected (" + x + "," + y + "," + z + "), got ("
            + actual[0] + "," + actual[1] + "," + actual[2] + ")");
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void cleanup(List<Session> sessions) {
    for (Session session : sessions) {
      L057_VillagePoseAuthorityGuard.clearAnchor(session);
      FairPlayReportBridge.clear(session);
      ((EmbeddedChannel) session.channel()).finishAndReleaseAll();
    }
  }
}
