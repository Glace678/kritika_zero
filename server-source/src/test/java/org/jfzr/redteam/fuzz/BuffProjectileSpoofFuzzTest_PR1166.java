// 【模块职责】L060 实弹渗透与压测套件，验证 Buff 自净化四元组拦截、合法令牌放行与 0x7E42 房间广播隔离。
// 【上下游】直接驱动 L060_BuffDetachAndScopeGuard、BuffTickScheduler 与真实 P12ConditionalS2cCodec 编解码器。
// 【线程模型与不变量】单进程独立 main 入口，测试结束释放 EmbeddedChannel 并重置守卫静态状态。
// 【安全修改指南】保持全部 4 类红队断言独立可复现，编译运行退出码必须为 0。
package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L060_BuffDetachAndScopeGuard;
import org.jfzr.redteam.guards.L060_BuffDetachAndScopeGuard.DetachDecision;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class BuffProjectileSpoofFuzzTest_PR1166 {
  private static final long BASE_NOW_MS = 1_700_000_000_000L;
  private static final int PLAYER_SERIAL = 1001;

  private BuffProjectileSpoofFuzzTest_PR1166() {}

  public static void main(String[] args) {
    testC4BossCurseDetachAllBlocked();
    testC4EndToEndP12CombatReportsHandleBlocked();
    testQuadrupleBypassAttemptsBlocked();
    testAuthorizedCleanseWhitelistAndCrossPlayerRejection();
    testScopedBuffPacketRoomIsolation();
    System.out.println("[L060] ALL 5 REDTEAM ASSERTION SUITES PASS");
  }

  private static void testC4BossCurseDetachAllBlocked() {
    L060_BuffDetachAndScopeGuard.resetStateForTests();
    AtomicInteger emittedCount = new AtomicInteger();
    EmbeddedChannel channel = new EmbeddedChannel();
    try (BuffTickScheduler scheduler =
        new BuffTickScheduler(pkt -> emittedCount.incrementAndGet(), null)) {
      Session session = createOnlineGameSession("c4-attacker", channel, 101, PLAYER_SERIAL, "room-boss");
      BuffTickScheduler.BuffSpec bossCurse = bossCurseSpec();
      L060_BuffDetachAndScopeGuard.registerBuffSpec(bossCurse);
      scheduler.applyBuff(PLAYER_SERIAL, 9999, bossCurse, BASE_NOW_MS);
      emittedCount.set(0);

      DetachDecision decision =
          L060_BuffDetachAndScopeGuard.guardedDetachAll(
              session, scheduler, PLAYER_SERIAL, true, BASE_NOW_MS + 100L);
      int afterCount = scheduler.activeBuffs(PLAYER_SERIAL, BASE_NOW_MS + 100L).size();
      int emitted = emittedCount.get();

      require(!decision.allowed(), "C4 guardedDetachAll must deny BOSS_CURSE_DOT self-cleanse");
      require(decision.removedCount() == 0, "C4 removedCount must be 0");
      require(afterCount == 1, "C4 BOSS_CURSE_DOT must remain alive (after == 1)");
      require(emitted == 0, "C4 must emit 0 0x7E42 packets when blocked");
      System.out.println(
          "[L060][CASE1-C4] BOSS_CURSE_DOT detachAll(global=true) blocked: after="
              + afterCount
              + ", emitted="
              + emitted
              + ", reason="
              + decision.reason()
              + " -> PASS");
    } finally {
      channel.finishAndReleaseAll();
      L060_BuffDetachAndScopeGuard.resetStateForTests();
    }
  }

  private static void testC4EndToEndP12CombatReportsHandleBlocked() {
    L060_BuffDetachAndScopeGuard.resetStateForTests();
    AtomicInteger emittedCount = new AtomicInteger();
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = createOnlineGameSession("c4-e2e-attacker", channel, 105, PLAYER_SERIAL, "room-boss");
    try (BuffTickScheduler scheduler =
        new BuffTickScheduler(pkt -> emittedCount.incrementAndGet(), null)) {
      P12CombatReports.clearState(session);
      BuffTickScheduler.BuffSpec bossCurse = bossCurseSpec();
      L060_BuffDetachAndScopeGuard.registerBuffSpec(bossCurse);
      BuffTickScheduler.BuffSnapshot curseSnap =
          scheduler.applyBuff(PLAYER_SERIAL, 9999, bossCurse, System.currentTimeMillis());
      emittedCount.set(0);

      byte[] detachAllGlobal = new PacketWriter().u32(PLAYER_SERIAL).u8(1).toByteArray();
      sendQuadrupleCurseDetachAttempts(session, scheduler, detachAllGlobal, curseSnap.buffSerial());

      require(
          scheduler.activeBuffs(PLAYER_SERIAL, System.currentTimeMillis()).size() == 1,
          "E2E C4 BOSS_CURSE_DOT must remain alive after P12CombatReports.handle");
      require(emittedCount.get() == 0, "E2E C4 must emit 0 broadcasts when blocked");
      require(P12CombatReports.stateOf(session).buffDetachCount == 0, "E2E C4 buffDetachCount must remain 0");

      BuffTickScheduler.BuffSpec selfToggle =
          new BuffTickScheduler.BuffSpec(
              "SELF_SPEED_AURA", "BUFF_SELF_TOGGLE", 1, 1, 30_000L, 0L, 0.0, 0.0, Map.of(), true, false);
      scheduler.applyBuff(PLAYER_SERIAL, PLAYER_SERIAL, selfToggle, System.currentTimeMillis());
      emittedCount.set(0);
      P12CombatReports.handle(
          session, new Packet(P12CombatReports.OP_DETACH_ALL, detachAllGlobal), scheduler, null);
      List<BuffTickScheduler.BuffSnapshot> remaining =
          scheduler.activeBuffs(PLAYER_SERIAL, System.currentTimeMillis());
      require(remaining.size() == 1 && "BOSS_CURSE_DOT".equals(remaining.get(0).buffId()),
          "E2E C4 whitelist toggle detached while BOSS_CURSE_DOT survives");
      require(P12CombatReports.stateOf(session).buffDetachCount == 1,
          "E2E C4 buffDetachCount must reflect whitelist detach");
      require(emittedCount.get() == 1, "E2E C4 whitelist detach must emit 1 change packet");
      System.out.println(
          "[L060][CASE5-C4-E2E] P12CombatReports.handle OP_DETACH_ALL(global=1) blocked: remaining="
              + remaining.size()
              + ", blocked_broadcasts=0, whitelist_removed=1 -> PASS");
    } finally {
      P12CombatReports.clearState(session);
      channel.finishAndReleaseAll();
      L060_BuffDetachAndScopeGuard.resetStateForTests();
    }
  }

  private static void sendQuadrupleCurseDetachAttempts(
      Session session, BuffTickScheduler scheduler, byte[] detachAllGlobal, int curseSerial) {
    P12CombatReports.handle(
        session, new Packet(P12CombatReports.OP_DETACH_ALL, detachAllGlobal), scheduler, null);
    P12CombatReports.handle(
        session,
        new Packet(P12CombatReports.OP_DETACH_BY_ID, writeDetachByIdBody(PLAYER_SERIAL, "BOSS_CURSE_DOT", 1)),
        scheduler,
        null);
    P12CombatReports.handle(
        session,
        new Packet(
            P12CombatReports.OP_DETACH,
            new PacketWriter().u32(PLAYER_SERIAL).u32(curseSerial).toByteArray()),
        scheduler,
        null);
    P12CombatReports.handle(
        session,
        new Packet(P12CombatReports.OP_DETACH_BY_CAT, writeDetachByCatBody(PLAYER_SERIAL, "CURSE")),
        scheduler,
        null);
  }

  private static void testQuadrupleBypassAttemptsBlocked() {
    L060_BuffDetachAndScopeGuard.resetStateForTests();
    AtomicInteger emittedCount = new AtomicInteger();
    EmbeddedChannel channel = new EmbeddedChannel();
    try (BuffTickScheduler scheduler =
        new BuffTickScheduler(pkt -> emittedCount.incrementAndGet(), null)) {
      Session session = createOnlineGameSession("quad-attacker", channel, 102, PLAYER_SERIAL, "room-boss");
      BuffTickScheduler.BuffSpec bossCurse = bossCurseSpec();
      L060_BuffDetachAndScopeGuard.registerBuffSpec(bossCurse);
      BuffTickScheduler.BuffSnapshot snap =
          scheduler.applyBuff(PLAYER_SERIAL, 9999, bossCurse, BASE_NOW_MS);
      emittedCount.set(0);

      long t = BASE_NOW_MS + 200L;
      DetachDecision byId =
          L060_BuffDetachAndScopeGuard.guardedDetachById(
              session, scheduler, PLAYER_SERIAL, "BOSS_CURSE_DOT", 1, t);
      DetachDecision bySerial =
          L060_BuffDetachAndScopeGuard.guardedDetachBySerial(
              session, scheduler, PLAYER_SERIAL, snap.buffSerial(), t);
      DetachDecision byCat =
          L060_BuffDetachAndScopeGuard.guardedDetachByCategory(
              session, scheduler, PLAYER_SERIAL, "CURSE", t);
      String oversized = "A".repeat(L060_BuffDetachAndScopeGuard.MAX_BUFF_ID_OR_CAT_CHARS + 1);
      DetachDecision byOversized =
          L060_BuffDetachAndScopeGuard.guardedDetachById(
              session, scheduler, PLAYER_SERIAL, oversized, 1, t);

      int afterCount = scheduler.activeBuffs(PLAYER_SERIAL, t).size();
      require(!byId.allowed() && byId.removedCount() == 0, "guardedDetachById must reject BOSS_CURSE_DOT");
      require(!bySerial.allowed() && bySerial.removedCount() == 0, "guardedDetachBySerial must reject BOSS_CURSE_DOT");
      require(!byCat.allowed() && byCat.removedCount() == 0, "guardedDetachByCategory must reject CURSE");
      require(!byOversized.allowed() && "DENY_INVALID_ARGUMENT".equals(byOversized.reason()),
          "oversized buffId (>128) must be rejected");
      require(afterCount == 1, "BOSS_CURSE_DOT must survive all quadruple bypass attempts");
      require(emittedCount.get() == 0, "zero 0x7E42 packets emitted during blocked quadruple attempts");
      System.out.println(
          "[L060][CASE2-QUAD] detachById/BySerial/ByCategory/Oversized all blocked: after="
              + afterCount
              + ", emitted="
              + emittedCount.get()
              + " -> PASS");
    } finally {
      channel.finishAndReleaseAll();
      L060_BuffDetachAndScopeGuard.resetStateForTests();
    }
  }

  private static void testAuthorizedCleanseWhitelistAndCrossPlayerRejection() {
    L060_BuffDetachAndScopeGuard.resetStateForTests();
    EmbeddedChannel ownerCh = new EmbeddedChannel();
    EmbeddedChannel otherCh = new EmbeddedChannel();
    try (BuffTickScheduler scheduler = new BuffTickScheduler(null, null)) {
      Session owner = createOnlineGameSession("owner", ownerCh, 201, PLAYER_SERIAL, "room-A");
      Session intruder = createOnlineGameSession("intruder", otherCh, 202, 2002, "room-A");

      BuffTickScheduler.BuffSpec bossCurse = bossCurseSpec();
      BuffTickScheduler.BuffSpec selfToggle =
          new BuffTickScheduler.BuffSpec(
              "SELF_SPEED_AURA", "BUFF_SELF_TOGGLE", 1, 1, 30_000L, 0L, 0.0, 0.0, Map.of(), true, false);
      BuffTickScheduler.BuffSpec poisonDebuff =
          new BuffTickScheduler.BuffSpec(
              "POISON_DOT", "DEBUFF", 1, 1, 15_000L, 1_000L, 50.0, 0.0, Map.of(), true, false);

      L060_BuffDetachAndScopeGuard.registerBuffSpec(bossCurse);
      L060_BuffDetachAndScopeGuard.registerBuffSpec(poisonDebuff);
      scheduler.applyBuff(PLAYER_SERIAL, 9999, bossCurse, BASE_NOW_MS);
      scheduler.applyBuff(PLAYER_SERIAL, PLAYER_SERIAL, selfToggle, BASE_NOW_MS);
      scheduler.applyBuff(PLAYER_SERIAL, 9999, poisonDebuff, BASE_NOW_MS);

      long t1 = BASE_NOW_MS + 100L;
      DetachDecision whitelistDetach =
          L060_BuffDetachAndScopeGuard.guardedDetachAll(owner, scheduler, PLAYER_SERIAL, true, t1);
      require(whitelistDetach.allowed() && whitelistDetach.removedCount() == 1,
          "BUFF_SELF_TOGGLE must be cancelable without token");
      require(scheduler.activeBuffs(PLAYER_SERIAL, t1).size() == 2,
          "BOSS_CURSE_DOT and POISON_DOT must remain after whitelist detach");

      L060_BuffDetachAndScopeGuard.authorizeCleanseToken(
          PLAYER_SERIAL, t1, L060_BuffDetachAndScopeGuard.CLEANSE_TOKEN_TTL_MS);
      DetachDecision crossPlayer =
          L060_BuffDetachAndScopeGuard.guardedDetachAll(intruder, scheduler, PLAYER_SERIAL, false, t1 + 10L);
      require(!crossPlayer.allowed() && crossPlayer.removedCount() == 0,
          "cross-player targetSerial != session.playerSerial() must be rejected");

      DetachDecision tokenCleanse =
          L060_BuffDetachAndScopeGuard.guardedDetachAll(owner, scheduler, PLAYER_SERIAL, true, t1 + 20L);
      require(tokenCleanse.allowed() && tokenCleanse.removedCount() == 1,
          "cleanse token must allow detaching non-global POISON_DOT while keeping global BOSS_CURSE_DOT");
      require(scheduler.activeBuffs(PLAYER_SERIAL, t1 + 20L).size() == 1,
          "global BOSS_CURSE_DOT must still survive even with cleanse token and global=true");

      DetachDecision replayAfterConsume =
          L060_BuffDetachAndScopeGuard.guardedDetachById(
              owner, scheduler, PLAYER_SERIAL, "BOSS_CURSE_DOT", 1, t1 + 30L);
      require(!replayAfterConsume.allowed(), "cleanse token must be one-shot and never strip global curse");
      System.out.println(
          "[L060][CASE3-AUTH] whitelist=1, cleanseToken=1(non-global), crossPlayer=DENY, globalCurseSurvived=1 -> PASS");
    } finally {
      ownerCh.finishAndReleaseAll();
      otherCh.finishAndReleaseAll();
      L060_BuffDetachAndScopeGuard.resetStateForTests();
    }
  }

  private static void testScopedBuffPacketRoomIsolation() {
    L060_BuffDetachAndScopeGuard.resetStateForTests();
    SessionManager sessions = new SessionManager();
    EmbeddedChannel chA1 = new EmbeddedChannel();
    EmbeddedChannel chA2 = new EmbeddedChannel();
    EmbeddedChannel chB3 = new EmbeddedChannel();
    try {
      Session roomAMember1 = createOnlineGameSession("roomA-m1", chA1, 301, 3001, "dungeon-room-A");
      Session roomAMember2 = createOnlineGameSession("roomA-m2", chA2, 302, 3002, "dungeon-room-A");
      Session roomBBystander = createOnlineGameSession("roomB-b3", chB3, 303, 3003, "dungeon-room-B");
      sessions.add(roomAMember1);
      sessions.add(roomAMember2);
      sessions.add(roomBBystander);

      Map<String, List<Packet>> delivered = new ConcurrentHashMap<>();
      var emitter =
          L060_BuffDetachAndScopeGuard.createScopedEmitter(
              sessions,
              (session, pkt) ->
                  delivered.computeIfAbsent(session.id(), ignored -> new ArrayList<>()).add(pkt));

      Packet realPacket =
          P12ConditionalS2cCodec.encodeChangeBuffDuration(
              new P12ConditionalS2cCodec.ChangeBuffDurationData(
                  3001,
                  List.of(
                      new P12ConditionalS2cCodec.BuffDurationEntry(
                          1000, 0x12345678, 1, 10.0F, 10.0F))));
      int decodedSerial = L060_BuffDetachAndScopeGuard.extractActorSerialFromBuffPacket(realPacket);
      require(decodedSerial == 3001, "0x7E42 actorSerial decode must match real codec offset");

      emitter.accept(realPacket);
      int recvA1 = delivered.getOrDefault(roomAMember1.id(), List.of()).size();
      int recvA2 = delivered.getOrDefault(roomAMember2.id(), List.of()).size();
      int recvB3 = delivered.getOrDefault(roomBBystander.id(), List.of()).size();

      require(recvA1 == 1, "room A member 1 must receive 1 0x7E42 packet");
      require(recvA2 == 1, "room A member 2 must receive 1 0x7E42 packet");
      require(recvB3 == 0, "room B bystander must receive 0 0x7E42 packets");
      System.out.println(
          "[L060][CASE4-SCOPE] 0x7E42 room isolation: roomA_m1="
              + recvA1
              + ", roomA_m2="
              + recvA2
              + ", roomB_bystander="
              + recvB3
              + " -> PASS");
    } finally {
      chA1.finishAndReleaseAll();
      chA2.finishAndReleaseAll();
      chB3.finishAndReleaseAll();
      L060_BuffDetachAndScopeGuard.resetStateForTests();
    }
  }

  private static BuffTickScheduler.BuffSpec bossCurseSpec() {
    return new BuffTickScheduler.BuffSpec(
        "BOSS_CURSE_DOT", "CURSE", 1, 1, 30_000L, 1_000L, 500.0, 0.0, Map.of(), true, true);
  }

  private static Session createOnlineGameSession(
      String id, EmbeddedChannel channel, int characterId, int playerSerial, String dungeonRunId) {
    Session session = new Session(id, channel, Stage.GAME);
    session.characterId(characterId);
    session.playerSerial(playerSerial);
    session.dungeonRunId(dungeonRunId);
    return session;
  }

  private static byte[] writeDetachByIdBody(int targetSerial, String buffId, int count) {
    PacketWriter writer = new PacketWriter().u32(targetSerial);
    writeWstr(writer, buffId);
    return writer.u16(count).toByteArray();
  }

  private static byte[] writeDetachByCatBody(int targetSerial, String category) {
    PacketWriter writer = new PacketWriter().u32(targetSerial);
    writeWstr(writer, category);
    return writer.toByteArray();
  }

  private static void writeWstr(PacketWriter writer, String text) {
    byte[] utf16 = text.getBytes(StandardCharsets.UTF_16LE);
    writer.u16(text.length()).bytes(utf16);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L060 assertion failed: " + message);
    }
  }
}
