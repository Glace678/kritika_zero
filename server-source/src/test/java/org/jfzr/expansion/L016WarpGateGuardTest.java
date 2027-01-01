// 【模块职责】独立回归验证 L016 门距拦截、内存踏门节流、切区 FairPlay 基线同步与混沌塔查表契约。
// 【上游入口与下游输出】直接由 main 执行，使用真实 EmbeddedChannel、Session、FairPlayReportBridge 与内存门表桩。
// 【线程模型与不变量】不依赖外部资源目录与 SQLite；每条用例隔离会话并在退出时清理 FairPlay 状态。
// 【安全修改指南】新增或调整 L016 拦截规则时同步补充对应断言并独立编译运行本类。
package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.combat.ChaosTower;
import org.jfzr.expansion.l016.WarpGateGeometryChecker;
import org.jfzr.expansion.l016.WarpGateGeometryChecker.SectorGeometry;
import org.jfzr.expansion.l016.WarpGateGeometryChecker.SectorLookup;
import org.jfzr.expansion.l016.WarpGateGuardConfig;
import org.jfzr.expansion.l016.WarpGateGuardInterceptor;
import org.jfzr.expansion.l016.WarpPresenceMemoryCache;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L016WarpGateGuardTest {

  private static final int OP_STEP_IN_WARP_GATE = 0x75AA;
  private static final int OP_CHANGE_SECTOR = 0xD753;
  private static final int[] CRC16_TABLE = buildCrc16Table();

  public static void main(String[] args) throws Exception {
    testValidStepInAndThrottle();
    testOverlappingGateExitInvariant();
    testOutOfRangeStepInRejected();
    testOutOfRangeChangeSectorRejected();
    testValidChangeSectorClearsCacheAndSyncsFairPlayWarp();
    testStrictRequireStepInAndTtl();
    testChaosTowerSourceLookupContext();
    testDefaultRejectUnavailableGeometryFailClosed();
    testStepOutRemoteRenewalBlockedAndImmediateRevocation();
    testAlternatingGateDoSThrottled();
    System.out.println("L016WarpGateGuardTest: ALL 10 SCENARIOS PASSED");
  }

  private static void testValidStepInAndThrottle() {
    Session session = newSession("s-stepin", 101, "Ep01Stage01", "Sector01", 10.0f, 1.0f, 20.0f);
    try {
      AtomicLong clock = new AtomicLong(1_000L);
      WarpPresenceMemoryCache cache = new WarpPresenceMemoryCache();
      WarpGateGuardInterceptor interceptor =
          new WarpGateGuardInterceptor(defaultStubLookup(), clock::get, cache, WarpGateGuardConfig::defaults);

      AtomicInteger downstreamCalls = new AtomicInteger();
      Packet stepInPacket = buildStepInPacket("HeroA", true, "WarpGate01");

      interceptor.onStepIn(null, session, stepInPacket, downstreamCalls::incrementAndGet);
      check(downstreamCalls.get() == 1, "first valid 0x75AA must forward to downstream");

      clock.addAndGet(100L);
      interceptor.onStepIn(null, session, stepInPacket, downstreamCalls::incrementAndGet);
      check(downstreamCalls.get() == 1, "repeated 0x75AA within throttle window must be absorbed");

      clock.addAndGet(1_000L);
      interceptor.onStepIn(null, session, stepInPacket, downstreamCalls::incrementAndGet);
      check(downstreamCalls.get() == 1, "same stepIn state on same gate must remain absorbed");

      Packet stepOutPacket = buildStepInPacket("HeroA", false, "WarpGate01");
      interceptor.onStepIn(null, session, stepOutPacket, downstreamCalls::incrementAndGet);
      check(downstreamCalls.get() == 2, "state change after throttle window must forward");
      System.out.println("[PASS] testValidStepInAndThrottle");
    } finally {
      cleanup(session);
    }
  }

  private static void testOverlappingGateExitInvariant() {
    Session session = newSession("s-overlap", 102, "Ep01Stage01", "Sector01", 10.0f, 0.0f, 20.0f);
    try {
      AtomicLong clock = new AtomicLong(5_000L);
      WarpPresenceMemoryCache cache = new WarpPresenceMemoryCache();
      WarpGateGuardInterceptor interceptor =
          new WarpGateGuardInterceptor(defaultStubLookup(), clock::get, cache, WarpGateGuardConfig::defaults);

      AtomicInteger calls = new AtomicInteger();
      interceptor.onStepIn(null, session, buildStepInPacket("HeroB", true, "WarpGate01"), calls::incrementAndGet);
      clock.addAndGet(600L);
      session.scenePosition(new float[] {30.0f, 0.0f, 40.0f});
      interceptor.onStepIn(null, session, buildStepInPacket("HeroB", true, "WarpGate02"), calls::incrementAndGet);
      clock.addAndGet(600L);
      interceptor.onStepIn(null, session, buildStepInPacket("HeroB", false, "WarpGate01"), calls::incrementAndGet);

      check(calls.get() == 2, "out-of-range late exit on WarpGate01 must not forward");
      check(
          cache.hasFreshStepIn(session, "Ep01Stage01", "Sector01", "WarpGate02", clock.get(), 15_000L),
          "late exit on WarpGate01 must not erase active WarpGate02");
      System.out.println("[PASS] testOverlappingGateExitInvariant");
    } finally {
      cleanup(session);
    }
  }

  private static void testOutOfRangeStepInRejected() {
    Session session = newSession("s-far-step", 103, "Ep01Stage01", "Sector01", 500.0f, 0.0f, 500.0f);
    try {
      AtomicLong clock = new AtomicLong(10_000L);
      WarpGateGuardInterceptor interceptor =
          new WarpGateGuardInterceptor(
              defaultStubLookup(), clock::get, new WarpPresenceMemoryCache(), WarpGateGuardConfig::defaults);
      AtomicInteger calls = new AtomicInteger();

      interceptor.onStepIn(null, session, buildStepInPacket("HeroFar", true, "WarpGate01"), calls::incrementAndGet);
      check(calls.get() == 0, "planar out-of-range 0x75AA must be rejected");
      check(!FairPlayReportBridge.lastSignal(session).allowedEvent(), "planar rejection must emit FairPlay signal");

      FairPlayReportBridge.clear(session);
      session.scenePosition(new float[] {10.0f, 50.0f, 20.0f});
      interceptor.onStepIn(null, session, buildStepInPacket("HeroFar", true, "WarpGate01"), calls::incrementAndGet);
      check(calls.get() == 0, "vertical out-of-range 0x75AA must be rejected");
      check(!FairPlayReportBridge.lastSignal(session).allowedEvent(), "vertical rejection must emit FairPlay signal");

      Session unpositioned = new Session("s-null-pos", new EmbeddedChannel(), Stage.GAME);
      try {
        unpositioned.account("acc-109");
        unpositioned.characterId(109);
        unpositioned.currentStage("Ep01Stage01");
        unpositioned.combatSector("Sector01");
        interceptor.onStepIn(
            null, unpositioned, buildStepInPacket("HeroFar", true, "WarpGate01"), calls::incrementAndGet);
        check(calls.get() == 0, "null/uninitialized position 0x75AA must be rejected");
        check(
            !FairPlayReportBridge.lastSignal(unpositioned).allowedEvent(),
            "invalid position rejection must emit FairPlay signal");
      } finally {
        cleanup(unpositioned);
      }
      System.out.println("[PASS] testOutOfRangeStepInRejected");
    } finally {
      cleanup(session);
    }
  }

  private static void testOutOfRangeChangeSectorRejected() {
    Session session = newSession("s-far-sec", 104, "Ep01Stage01", "Sector01", 0.0f, 0.0f, 0.0f);
    try {
      AtomicLong clock = new AtomicLong(20_000L);
      WarpGateGuardInterceptor interceptor =
          new WarpGateGuardInterceptor(
              defaultStubLookup(), clock::get, new WarpPresenceMemoryCache(), WarpGateGuardConfig::defaults);
      AtomicInteger downstreamCalls = new AtomicInteger();

      Packet changeSector = buildChangeSectorPacket("WarpGate01");
      interceptor.onChangeSector(null, session, changeSector, downstreamCalls::incrementAndGet);

      check(downstreamCalls.get() == 0, "out-of-range 0xD753 must be blocked before downstream");
      Signal signal = FairPlayReportBridge.lastSignal(session);
      check(!signal.allowedEvent(), "out-of-range 0xD753 must emit non-OK FairPlay protocol signal");
      check(signal.kind() == Signal.Kind.PHASE, "expected PHASE signal, got " + signal.kind());
      System.out.println("[PASS] testOutOfRangeChangeSectorRejected");
    } finally {
      cleanup(session);
    }
  }

  private static void testValidChangeSectorClearsCacheAndSyncsFairPlayWarp() {
    Session synced = newSession("s-sync", 105, "Ep01Stage01", "Sector01", 10.5f, 0.5f, 20.5f);
    Session unsynced = newSession("s-nosync", 106, "Ep01Stage01", "Sector01", 10.5f, 0.5f, 20.5f);
    try {
      Signal initSynced = FairPlayReportBridge.checkPosition(null, synced, new float[] {10.5f, 0.5f, 20.5f}, 1_000L);
      Signal initUnsynced = FairPlayReportBridge.checkPosition(null, unsynced, new float[] {10.5f, 0.5f, 20.5f}, 1_000L);
      check(initSynced.allowedEvent() && initUnsynced.allowedEvent(), "initial positions must be OK");

      AtomicLong clock = new AtomicLong(30_000L);
      WarpPresenceMemoryCache cache = new WarpPresenceMemoryCache();
      WarpGateGuardInterceptor interceptor =
          new WarpGateGuardInterceptor(defaultStubLookup(), clock::get, cache, WarpGateGuardConfig::defaults);

      AtomicInteger calls = new AtomicInteger();
      interceptor.onStepIn(null, synced, buildStepInPacket("HeroSync", true, "WarpGate01"), calls::incrementAndGet);
      check(cache.hasEntry(synced), "step-in cache must be populated before transition");

      float[] remoteSpawn = new float[] {2_500.0f, 1.0f, 2_500.0f};
      Packet changeSector = buildChangeSectorPacket("WarpGate01");
      interceptor.onChangeSector(
          null,
          synced,
          changeSector,
          () -> {
            calls.incrementAndGet();
            synced.stageRoom().combat().enterSectorAfterGate(synced, "Sector02");
            synced.combatSector("Sector02");
            synced.scenePosition(remoteSpawn);
          });

      check(calls.get() == 2, "valid 0xD753 must invoke downstream");
      check(!cache.hasEntry(synced), "memory step-in cache must be cleared after sector transition");

      Signal afterSyncMove =
          FairPlayReportBridge.checkPosition(null, synced, new float[] {2_501.0f, 1.0f, 2_501.0f}, 1_100L);
      check(
          afterSyncMove.allowedEvent(),
          "small move near new spawn after recordWarp must return OK, got " + afterSyncMove);

      unsynced.scenePosition(remoteSpawn);
      Signal withoutWarpMove =
          FairPlayReportBridge.checkPosition(null, unsynced, new float[] {2_501.0f, 1.0f, 2_501.0f}, 1_100L);
      check(
          withoutWarpMove.kind() == Signal.Kind.DISCONTINUITY,
          "control session without recordWarp must trigger DISCONTINUITY, got " + withoutWarpMove);
      System.out.println("[PASS] testValidChangeSectorClearsCacheAndSyncsFairPlayWarp");
    } finally {
      cleanup(synced);
      cleanup(unsynced);
    }
  }

  private static void testStrictRequireStepInAndTtl() {
    Session session = newSession("s-strict", 107, "Ep01Stage01", "Sector01", 10.0f, 0.0f, 20.0f);
    try {
      AtomicLong clock = new AtomicLong(50_000L);
      WarpPresenceMemoryCache cache = new WarpPresenceMemoryCache();
      WarpGateGuardConfig strictConfig =
          new WarpGateGuardConfig(4.5, 6.0, 3.0, false, false, 500L, true, 5_000L);
      WarpGateGuardInterceptor interceptor =
          new WarpGateGuardInterceptor(defaultStubLookup(), clock::get, cache, () -> strictConfig);

      AtomicInteger calls = new AtomicInteger();
      Packet changeSector = buildChangeSectorPacket("WarpGate01");

      interceptor.onChangeSector(null, session, changeSector, calls::incrementAndGet);
      check(calls.get() == 0, "strict mode must reject 0xD753 without prior step-in");
      check(!FairPlayReportBridge.lastSignal(session).allowedEvent(), "strict rejection must emit signal");

      interceptor.onStepIn(null, session, buildStepInPacket("HeroStrict", true, "WarpGate01"), calls::incrementAndGet);
      check(calls.get() == 1, "valid step-in must forward");

      clock.addAndGet(2_000L);
      interceptor.onChangeSector(
          null,
          session,
          changeSector,
          () -> {
            calls.incrementAndGet();
            session.combatSector("Sector02");
            session.scenePosition(new float[] {100.0f, 0.0f, 100.0f});
          });
      check(calls.get() == 2, "0xD753 within step-in TTL must succeed");

      session.combatSector("Sector01");
      session.scenePosition(new float[] {10.0f, 0.0f, 20.0f});
      interceptor.onStepIn(null, session, buildStepInPacket("HeroStrict", true, "WarpGate01"), calls::incrementAndGet);
      clock.addAndGet(6_000L);
      FairPlayReportBridge.clear(session);
      interceptor.onChangeSector(null, session, changeSector, calls::incrementAndGet);
      check(calls.get() == 3, "0xD753 after step-in TTL expiry must be rejected");
      check(!FairPlayReportBridge.lastSignal(session).allowedEvent(), "expired TTL rejection must emit signal");
      System.out.println("[PASS] testStrictRequireStepInAndTtl");
    } finally {
      cleanup(session);
    }
  }

  private static void testChaosTowerSourceLookupContext() throws Exception {
    Session session = newSession("s-tower", 108, ChaosTower.ID, "Floor01", 80.0f, 2.0f, 90.0f);
    try {
      ChaosTower tower = createSyntheticChaosTower("TowerTemplateStage", "TowerTemplateSector");
      session.stageRoom().combat().tower(tower);

      AtomicReference<String> queriedStage = new AtomicReference<>();
      AtomicReference<String> queriedSector = new AtomicReference<>();
      SectorLookup spyLookup =
          (stage, sector) -> {
            queriedStage.set(stage);
            queriedSector.set(sector);
            if ("TowerTemplateStage".equals(stage) && "TowerTemplateSector".equals(sector)) {
              return new SectorGeometry(
                  2.0, Map.of("TowerGate01", new double[] {80.0, 90.0}), Map.of("TowerGate01", 3.5));
            }
            return null;
          };

      WarpGateGeometryChecker.LookupContext ctx = WarpGateGeometryChecker.resolveLookupContext(session);
      check(ctx != null && ctx.tower(), "tower session must resolve as tower context");
      check("TowerTemplateStage".equals(ctx.stageId()), "must resolve tower source stage");
      check("TowerTemplateSector".equals(ctx.sectorId()), "must resolve tower source sector");

      WarpGateGuardInterceptor interceptor =
          new WarpGateGuardInterceptor(
              spyLookup, System::currentTimeMillis, new WarpPresenceMemoryCache(), WarpGateGuardConfig::defaults);
      AtomicInteger calls = new AtomicInteger();
      interceptor.onChangeSector(null, session, buildChangeSectorPacket("TowerGate01"), calls::incrementAndGet);

      check(calls.get() == 1, "in-range ChaosTower 0xD753 must pass using tower source geometry");
      check("TowerTemplateStage".equals(queriedStage.get()), "lookup must query tower source stage");
      check("TowerTemplateSector".equals(queriedSector.get()), "lookup must query tower source sector");
      System.out.println("[PASS] testChaosTowerSourceLookupContext");
    } finally {
      cleanup(session);
    }
  }

  private static void testDefaultRejectUnavailableGeometryFailClosed() {
    check(
        WarpGateGuardConfig.defaults().rejectUnavailableGeometry(),
        "DEFAULT_REJECT_UNAVAILABLE_GEOMETRY must be true (fail-closed)");
    Session session = newSession("s-nogeo", 110, "UnknownStage", "UnknownSector", 10.0f, 0.0f, 20.0f);
    try {
      AtomicLong clock = new AtomicLong(60_000L);
      WarpGateGuardInterceptor interceptor =
          new WarpGateGuardInterceptor(
              defaultStubLookup(), clock::get, new WarpPresenceMemoryCache(), WarpGateGuardConfig::defaults);
      AtomicInteger calls = new AtomicInteger();
      interceptor.onChangeSector(
          null, session, buildChangeSectorPacket("WarpGate01"), calls::incrementAndGet);
      check(calls.get() == 0, "Missing geometry must be rejected by default");
      check(
          !FairPlayReportBridge.lastSignal(session).allowedEvent(),
          "Missing geometry rejection must emit FairPlay signal");
      System.out.println("[PASS] testDefaultRejectUnavailableGeometryFailClosed");
    } finally {
      cleanup(session);
    }
  }

  private static void testStepOutRemoteRenewalBlockedAndImmediateRevocation() {
    Session session = newSession("s-stepout", 111, "Ep01Stage01", "Sector01", 10.0f, 0.0f, 20.0f);
    try {
      AtomicLong clock = new AtomicLong(70_000L);
      WarpPresenceMemoryCache cache = new WarpPresenceMemoryCache();
      WarpGateGuardConfig strictConfig =
          new WarpGateGuardConfig(4.5, 6.0, 3.0, false, true, 500L, true, 5_000L);
      WarpGateGuardInterceptor interceptor =
          new WarpGateGuardInterceptor(defaultStubLookup(), clock::get, cache, () -> strictConfig);
      AtomicInteger calls = new AtomicInteger();

      interceptor.onStepIn(
          null, session, buildStepInPacket("HeroOut", true, "WarpGate01"), calls::incrementAndGet);
      check(calls.get() == 1, "Initial legal step-in must forward");
      check(
          cache.hasFreshStepIn(session, "Ep01Stage01", "Sector01", "WarpGate01", clock.get(), 5_000L),
          "Step-in must be fresh at t=0");

      // Move far away at t=200ms and send stepIn=false every 300ms
      clock.addAndGet(200L);
      session.scenePosition(new float[] {500.0f, 0.0f, 500.0f});
      for (int i = 0; i < 4; i++) {
        interceptor.onStepIn(
            null, session, buildStepInPacket("HeroOut", false, "WarpGate01"), calls::incrementAndGet);
        check(
            !cache.hasFreshStepIn(
                session, "Ep01Stage01", "Sector01", "WarpGate01", clock.get(), 5_000L),
            "stepIn=false must immediately revoke hasFreshStepIn without extending TTL");
        clock.addAndGet(300L);
      }

      // Move back to gate without new stepIn=true: strict 0xD753 must be rejected
      session.scenePosition(new float[] {10.0f, 0.0f, 20.0f});
      int beforeChange = calls.get();
      interceptor.onChangeSector(
          null, session, buildChangeSectorPacket("WarpGate01"), calls::incrementAndGet);
      check(calls.get() == beforeChange, "Strict 0xD753 after stepIn=false must be rejected");

      // Also verify in-range stepIn=false within 500ms throttle window immediately revokes hasFreshStepIn
      clock.addAndGet(600L);
      interceptor.onStepIn(
          null, session, buildStepInPacket("HeroOut", true, "WarpGate01"), calls::incrementAndGet);
      clock.addAndGet(150L);
      interceptor.onStepIn(
          null, session, buildStepInPacket("HeroOut", false, "WarpGate01"), calls::incrementAndGet);
      check(
          !cache.hasFreshStepIn(session, "Ep01Stage01", "Sector01", "WarpGate01", clock.get(), 5_000L),
          "In-range stepIn=false within throttle window must immediately clear hasFreshStepIn");
      System.out.println("[PASS] testStepOutRemoteRenewalBlockedAndImmediateRevocation");
    } finally {
      cleanup(session);
    }
  }

  private static void testAlternatingGateDoSThrottled() {
    Session session = newSession("s-altgate", 112, "Ep01Stage01", "Sector01", 10.0f, 0.0f, 20.0f);
    try {
      WarpPresenceMemoryCache cache = new WarpPresenceMemoryCache();
      long baseMs = 80_000L;
      int forwardCount = 0;
      int throttledCount = 0;
      for (int i = 0; i < 20; i++) {
        String gateId = (i % 2 == 0) ? "WarpGate01" : "WarpGate02";
        var decision =
            cache.evaluateStepInThrottle(
                session, "Ep01Stage01", "Sector01", gateId, true, baseMs + i * 20L, 500L);
        if (decision == WarpPresenceMemoryCache.ThrottleDecision.FORWARD) {
          forwardCount++;
        } else {
          throttledCount++;
        }
      }
      check(forwardCount == 1, "Alternating gateA/gateB 20 times in 500ms must FORWARD strictly 1 time, got " + forwardCount);
      check(throttledCount == 19, "Remaining 19 alternating requests must be THROTTLED, got " + throttledCount);
      System.out.println("[PASS] testAlternatingGateDoSThrottled");
    } finally {
      cleanup(session);
    }
  }

  private static ChaosTower createSyntheticChaosTower(String sourceStage, String sourceSector)
      throws Exception {
    Class<?> roomClass = Class.forName("org.jfzr.combat.ChaosTower$Room");
    Constructor<?> roomCtor = roomClass.getDeclaredConstructors()[0];
    roomCtor.setAccessible(true);
    ChaosTower.Source source = new ChaosTower.Source(sourceStage, sourceSector);
    Object room =
        roomCtor.newInstance(source, List.of(), List.of(), List.of(), new float[] {80.0f, 2.0f, 90.0f});

    List<ChaosTower.Floor> floors = List.of(new ChaosTower.Floor(1.0, 1.0, 1.0, "Reward01"));
    ChaosTower.Plan plan =
        new ChaosTower.Plan(1, List.of(source), Map.of(1, floors), null, Map.of());
    Constructor<ChaosTower> towerCtor =
        ChaosTower.class.getDeclaredConstructor(List.class, List.class, int.class, ChaosTower.Plan.class);
    towerCtor.setAccessible(true);
    return towerCtor.newInstance(floors, List.of(room), 1, plan);
  }

  private static SectorLookup defaultStubLookup() {
    SectorGeometry sector01 =
        new SectorGeometry(
            0.0,
            Map.of(
                "WarpGate01", new double[] {10.0, 20.0},
                "WarpGate02", new double[] {30.0, 40.0}),
            Map.of("WarpGate01", 3.0, "WarpGate02", 3.0));
    return (stage, sector) ->
        "Ep01Stage01".equals(stage) && "Sector01".equals(sector) ? sector01 : null;
  }

  private static Session newSession(
      String id, int charId, String stageId, String sectorId, float x, float y, float z) {
    Session session = new Session(id, new EmbeddedChannel(), Stage.GAME);
    session.account("acc-" + charId);
    session.characterId(charId);
    session.currentStage(stageId);
    session.combatSector(sectorId);
    session.scenePosition(new float[] {x, y, z});
    return session;
  }

  private static void cleanup(Session session) {
    FairPlayReportBridge.clear(session);
    if (session.channel() instanceof EmbeddedChannel ch) {
      ch.finishAndReleaseAll();
    }
  }

  private static Packet buildStepInPacket(String playerName, boolean stepIn, String gateId) {
    byte[] body =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr(playerName))
            .u8(stepIn ? 1 : 0)
            .bytes(RoleListBuilder.wstr(gateId))
            .toByteArray();
    return new Packet(OP_STEP_IN_WARP_GATE, body);
  }

  private static Packet buildChangeSectorPacket(String gateId) {
    byte[] utf16 = gateId.getBytes(StandardCharsets.UTF_16LE);
    int units = gateId.length() + 1;
    int fieldLen = 2 + utf16.length + 2;
    byte[] body = new byte[fieldLen + 3];
    ByteBuffer buf = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
    buf.putShort((short) units);
    buf.put(utf16);
    buf.putShort((short) 0);
    body[fieldLen] = 0;

    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc =
        crcStep(
            crcStep(
                crcStep(
                    crcStep(crcStep(crcStep(0, total), total >>> 8), stream),
                    stream >>> 8),
                OP_CHANGE_SECTOR),
            OP_CHANGE_SECTOR >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(OP_CHANGE_SECTOR, body);
  }

  private static int crcStep(int value, int input) {
    return ((value << 8) & 0xFFFF) ^ CRC16_TABLE[(value >>> 8) ^ (input & 0xFF)];
  }

  private static int[] buildCrc16Table() {
    int[] table = new int[256];
    for (int i = 0; i < table.length; i++) {
      int value = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        int poly = (value & 0x8000) != 0 ? 0x8005 : 0;
        value = ((value << 1) ^ poly) & 0xFFFF;
      }
      table[i] = value;
    }
    return table;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L016WarpGateGuardTest failed: " + message);
    }
  }
}
