// 【模块职责】验证 L057 辅助坐标单调时钟速率预算守卫对 0ms 连发 0xF8A2 的拦截、正常步进放行及内存清理。
// 【上游入口与下游输出】构造 LootPositionCodec.readExtendedActorPosition 真实 0xF8A2 线格式报文驱动 VillageReturnSync 与 L057_AuxiliaryStepBudgetGuard。
// 【线程模型与不变量】单线程确定性单调时钟推进；每个用例独立构造会话并在 finally 关闭通道与清理状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持真实 0xF8A2 线协议编码与 <= 150u 突发上限断言，改后复跑 build.py 与本测试。

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.fairplay.Signal;
import org.jfzr.game.VillageReturnSync;
import org.jfzr.protocol.LootPositionCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.redteam.guards.L057_AuxiliaryStepBudgetGuard;
import org.jfzr.redteam.guards.L057_AuxiliaryStepBudgetGuard.Decision;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L057_AuxiliaryOpcodeSteppingTest {
  private static final int OP_AUX_F8A2 = 0xF8A2;
  private static final long MS_TO_NANOS = 1_000_000L;

  public static void main(String[] args) {
    testBaselineN01UnguardedPushesTo2800();
    testGuarded0msBurst20PacketsBlockedWithin150u();
    testGuarded0msMicroSteppingBlockedWithin150u();
    testNormalSpacedSteppingAllowed();
    testOneSecondWindowHardCap();
    testClockRollbackGrantsZeroRefill();
    testClimbBurstAndRateGuard();
    testDisconnectAndSceneTransitionCleanup();
    testInvalidBoundsRejectedWithGeometrySignal();
    System.out.println("ALL L057_AuxiliaryOpcodeSteppingTest CASES PASSED");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  /**
   * 基线复现 N01：未接入守卫时，0ms 内连发 20 包 0xF8A2（每步 140u）会将 scenePosition 推至 (2800, 0, 0)。
   */
  private static void testBaselineN01UnguardedPushesTo2800() {
    SessionManager sm = new SessionManager();
    List<Session> opened = new ArrayList<>();
    try {
      Session attacker = makeVillageSession(sm, opened, 1001, 0f, 0f, 0f);
      for (int i = 1; i <= 20; i++) {
        Packet pkt = encodeExtendedF8A2(attacker.playerSerial(), i * 140f, 0f, 0f);
        List<LootPositionCodec.Position> decoded = LootPositionCodec.read(OP_AUX_F8A2, pkt.body());
        require(decoded.size() == 1, "0xF8A2 wire format must decode to 1 position");
        VillageReturnSync.notePosition(attacker, pkt);
      }
      float[] pos = attacker.scenePosition();
      require(Math.abs(pos[0] - 2800f) < 1e-3f, "N01 baseline expected x=2800.0, got " + pos[0]);
      System.out.println("PASS [N01-Baseline]: unguarded 20x 0xF8A2 in 0ms reached (" + pos[0] + ", 0, 0)");
    } finally {
      cleanup(opened);
    }
  }

  /**
   * 实弹拦截 N01：0ms 内连发 20 包 0xF8A2（每步 140u），经守卫拦截后累计位移 <= 150u，且返回 RATE 风险事件。
   */
  private static void testGuarded0msBurst20PacketsBlockedWithin150u() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(10_000L * MS_TO_NANOS);
    L057_AuxiliaryStepBudgetGuard guard = new L057_AuxiliaryStepBudgetGuard(clock::get);
    List<Session> opened = new ArrayList<>();
    try {
      Session attacker = makeVillageSession(sm, opened, 1002, 0f, 0f, 0f);
      int allowedCount = 0;
      int rejectedCount = 0;
      boolean sawSevereSignal = false;

      for (int i = 1; i <= 20; i++) {
        float targetX = attacker.scenePosition()[0] + 140f;
        Packet pkt = encodeExtendedF8A2(attacker.playerSerial(), targetX, 0f, 0f);
        float[] before = attacker.scenePosition();
        Decision decision = guard.applyAuxiliaryPacket(attacker, pkt);
        if (decision.allowed()) {
          allowedCount++;
          require(decision.signal().allowedEvent(), "allowed packet must emit Signal.OK");
        } else {
          rejectedCount++;
          require(decision.signal().kind() == Signal.Kind.RATE, "rejected burst must emit Signal.Kind.RATE");
          require(attacker.scenePosition()[0] == before[0], "rejected packet must not mutate scenePosition");
          if (decision.signal().hard()) {
            sawSevereSignal = true;
          }
        }
      }

      float finalX = attacker.scenePosition()[0];
      require(allowedCount == 1, "expected exactly 1 packet allowed within 150u burst, got " + allowedCount);
      require(rejectedCount == 19, "expected 19 burst packets rejected, got " + rejectedCount);
      require(finalX <= 150.0f, "cumulative displacement must be <= 150u, got " + finalX);
      require(sawSevereSignal, "repeated 0ms burst rejections must escalate to hard FairPlay signal");
      System.out.println("PASS [N01-Guarded]: 20x 0xF8A2 in 0ms capped at x=" + finalX + "u (19/20 blocked)");
    } finally {
      cleanup(opened);
    }
  }

  /**
   * 0ms 内拆分微小步长（30 包 × 15u = 450u）同样必须被突发上限封顶在 <= 150u。
   */
  private static void testGuarded0msMicroSteppingBlockedWithin150u() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(20_000L * MS_TO_NANOS);
    L057_AuxiliaryStepBudgetGuard guard = new L057_AuxiliaryStepBudgetGuard(clock::get);
    List<Session> opened = new ArrayList<>();
    try {
      Session attacker = makeVillageSession(sm, opened, 1003, 0f, 0f, 0f);
      int rejected = 0;
      for (int i = 1; i <= 30; i++) {
        float targetX = attacker.scenePosition()[0] + 15f;
        Packet pkt = encodeExtendedF8A2(attacker.playerSerial(), targetX, 0f, 0f);
        Decision d = guard.applyAuxiliaryPacket(attacker, pkt);
        if (!d.allowed()) {
          rejected++;
          require(d.signal().kind() == Signal.Kind.RATE, "micro-step overflow must emit RATE signal");
        }
      }
      float finalX = attacker.scenePosition()[0];
      require(finalX <= 150.001f, "0ms micro-stepping must stay <= 150u, got " + finalX);
      require(rejected == 20, "expected 20 rejected micro-steps out of 30, got " + rejected);
      System.out.println("PASS [0ms-MicroStep]: 30x 15u in 0ms capped at x=" + finalX + "u");
    } finally {
      cleanup(opened);
    }
  }

  /**
   * 正常时间间隔下的单步同步（每 120ms 移动 100u，速率 833 u/s <= 1280 u/s）应 100% 放行。
   */
  private static void testNormalSpacedSteppingAllowed() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(30_000L * MS_TO_NANOS);
    L057_AuxiliaryStepBudgetGuard guard = new L057_AuxiliaryStepBudgetGuard(clock::get);
    List<Session> opened = new ArrayList<>();
    try {
      Session player = makeVillageSession(sm, opened, 1004, 0f, 0f, 0f);
      for (int step = 1; step <= 10; step++) {
        if (step > 1) {
          clock.addAndGet(120L * MS_TO_NANOS);
        }
        float nextX = step * 100f;
        Packet pkt = encodeExtendedF8A2(player.playerSerial(), nextX, 0f, 0f);
        Decision decision = guard.applyAuxiliaryPacket(player, pkt);
        require(decision.allowed(), "normal step " + step + " must be allowed, got " + decision.reason());
        require(decision.signal().allowedEvent(), "normal step must emit Signal.OK");
        require(Math.abs(player.scenePosition()[0] - nextX) < 1e-3f, "normal step must update scenePosition");
      }
      System.out.println("PASS [Normal-Spaced]: 10 steps @ 100u/120ms (833 u/s) 100% allowed");
    } finally {
      cleanup(opened);
    }
  }

  /**
   * 1 秒窗口内累计位移不得突破 1280u 硬顶，跨入下一秒窗口后恢复正常通行。
   */
  private static void testOneSecondWindowHardCap() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(40_000L * MS_TO_NANOS);
    L057_AuxiliaryStepBudgetGuard guard = new L057_AuxiliaryStepBudgetGuard(clock::get);
    List<Session> opened = new ArrayList<>();
    try {
      Session player = makeVillageSession(sm, opened, 1005, 0f, 0f, 0f);
      int rejected = 0;
      for (int step = 1; step <= 10; step++) {
        if (step > 1) {
          clock.addAndGet(105L * MS_TO_NANOS);
        }
        float targetX = player.scenePosition()[0] + 135f;
        Packet pkt = encodeExtendedF8A2(player.playerSerial(), targetX, 0f, 0f);
        Decision d = guard.applyAuxiliaryPacket(player, pkt);
        if (!d.allowed()) {
          rejected++;
          require("WINDOW_HORIZ_CAP_EXCEEDED".equals(d.reason()), "expected window cap reason, got " + d.reason());
        }
      }
      require(player.scenePosition()[0] <= 1280.0f, "1s window displacement must be <= 1280u");
      require(rejected >= 1, "at least 1 packet must hit 1s window cap");

      clock.addAndGet(1000L * MS_TO_NANOS);
      Packet nextWindowPkt = encodeExtendedF8A2(
          player.playerSerial(), player.scenePosition()[0] + 100f, 0f, 0f);
      require(guard.applyAuxiliaryPacket(player, nextWindowPkt).allowed(),
          "next 1s window must allow normal step");
      System.out.println("PASS [Window-Cap]: 1s cumulative displacement strictly capped <= 1280u");
    } finally {
      cleanup(opened);
    }
  }

  /**
   * 时钟倒退（nowNanos < lastNanos）不得补充任何令牌，且不回退高水位时间戳。
   */
  private static void testClockRollbackGrantsZeroRefill() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(50_000L * MS_TO_NANOS);
    L057_AuxiliaryStepBudgetGuard guard = new L057_AuxiliaryStepBudgetGuard(clock::get);
    List<Session> opened = new ArrayList<>();
    try {
      Session player = makeVillageSession(sm, opened, 1006, 0f, 0f, 0f);
      Packet first = encodeExtendedF8A2(player.playerSerial(), 140f, 0f, 0f);
      require(guard.applyAuxiliaryPacket(player, first).allowed(), "initial 140u burst must pass");

      clock.addAndGet(-5_000L * MS_TO_NANOS);
      Packet afterRollback = encodeExtendedF8A2(player.playerSerial(), 280f, 0f, 0f);
      Decision rejected = guard.applyAuxiliaryPacket(player, afterRollback);
      require(!rejected.allowed(), "clock rollback must not grant refill");
      require(rejected.signal().kind() == Signal.Kind.RATE, "clock rollback overflow must emit RATE");
      require(Math.abs(player.scenePosition()[0] - 140f) < 1e-3f, "scenePosition must remain 140.0");
      System.out.println("PASS [Clock-Rollback]: negative dt granted 0 refill and preserved position");
    } finally {
      cleanup(opened);
    }
  }

  /**
   * 垂直上升 0ms 连发超过 60u 突发上限应立即拦截。
   */
  private static void testClimbBurstAndRateGuard() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(60_000L * MS_TO_NANOS);
    L057_AuxiliaryStepBudgetGuard guard = new L057_AuxiliaryStepBudgetGuard(clock::get);
    List<Session> opened = new ArrayList<>();
    try {
      Session player = makeVillageSession(sm, opened, 1007, 0f, 0f, 0f);
      Packet step1 = encodeExtendedF8A2(player.playerSerial(), 0f, 55f, 0f);
      require(guard.applyAuxiliaryPacket(player, step1).allowed(), "first 55u climb must pass");
      Packet step2 = encodeExtendedF8A2(player.playerSerial(), 0f, 110f, 0f);
      Decision d2 = guard.applyAuxiliaryPacket(player, step2);
      require(!d2.allowed(), "second 0ms 55u climb must be rejected");
      require("CLIMB_BUDGET_EXCEEDED".equals(d2.reason()), "expected CLIMB_BUDGET_EXCEEDED, got " + d2.reason());
      require(Math.abs(player.scenePosition()[1] - 55f) < 1e-3f, "vertical pos must stay at 55.0");
      System.out.println("PASS [Climb-Budget]: 0ms vertical climb burst capped <= 60u");
    } finally {
      cleanup(opened);
    }
  }

  /**
   * 断线 clearSession 与切图 onSceneTransition / 上下文切换均正确释放/重置令牌桶防内存泄漏。
   */
  private static void testDisconnectAndSceneTransitionCleanup() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(70_000L * MS_TO_NANOS);
    L057_AuxiliaryStepBudgetGuard guard = new L057_AuxiliaryStepBudgetGuard(clock::get);
    List<Session> opened = new ArrayList<>();
    try {
      Session player = makeVillageSession(sm, opened, 1008, 0f, 0f, 0f);
      require(guard.applyAuxiliaryPacket(player, encodeExtendedF8A2(player.playerSerial(), 140f, 0f, 0f)).allowed(),
          "first step before transition must pass");
      require(guard.trackedSessionCount() == 1, "tracked session count should be 1");

      // 切图场景上下文变化：自动重置令牌桶
      player.currentStage("Village_Next");
      player.scenePosition(new float[] {0f, 0f, 0f});
      require(guard.applyAuxiliaryPacket(player, encodeExtendedF8A2(player.playerSerial(), 140f, 0f, 0f)).allowed(),
          "stage change must reset token bucket");

      // 显式切图/断线清理防泄漏
      guard.onSceneTransition(player);
      require(guard.trackedSessionCount() == 0, "onSceneTransition must remove bucket");
      guard.applyAuxiliaryPacket(player, encodeExtendedF8A2(player.playerSerial(), 10f, 0f, 0f));
      guard.clearSession(player);
      require(guard.trackedSessionCount() == 0, "clearSession must remove bucket");
      System.out.println("PASS [Cleanup]: disconnect & scene transition cleanly release per-session buckets");
    } finally {
      cleanup(opened);
    }
  }

  private static void testInvalidBoundsRejectedWithGeometrySignal() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(80_000L * MS_TO_NANOS);
    L057_AuxiliaryStepBudgetGuard guard = new L057_AuxiliaryStepBudgetGuard(clock::get);
    List<Session> opened = new ArrayList<>();
    try {
      Session player = makeVillageSession(sm, opened, 1009, 10f, 0f, 10f);
      Decision nanDecision = guard.evaluateCoordinates(player, OP_AUX_F8A2, player.scenePosition(), Float.NaN, 0f, 0f);
      require(!nanDecision.allowed(), "NaN must be rejected");
      require(nanDecision.signal().kind() == Signal.Kind.GEOMETRY, "NaN must emit GEOMETRY signal");
      Decision hugeStep = guard.evaluateCoordinates(player, OP_AUX_F8A2, player.scenePosition(), 500f, 0f, 10f);
      require(!hugeStep.allowed(), "single step > 150u must be rejected");
      require("SINGLE_STEP_EXCEEDED".equals(hugeStep.reason()), "expected SINGLE_STEP_EXCEEDED");
      System.out.println("PASS [Geometry-Bounds]: NaN and >150u single step rejected with GEOMETRY signal");
    } finally {
      cleanup(opened);
    }
  }

  /**
   * 按 LootPositionCodec.readExtendedActorPosition(0xF8A2) 真实线格式编码：
   * u32 serial, u32 unk1, u32 unk2, u8 hasParams(0), f32 x, f32 y, f32 z, u16*4, f32 tail。
   */
  private static Packet encodeExtendedF8A2(int actorSerial, float x, float y, float z) {
    PacketWriter writer = new PacketWriter();
    writer.u32(actorSerial).u32(0).u32(0).u8(0);
    writer.f32(x).f32(y).f32(z);
    writer.u16(0).u16(0).u16(0).u16(0);
    writer.f32(0f);
    return new Packet(OP_AUX_F8A2, writer.toByteArray());
  }

  private static Session makeVillageSession(
      SessionManager sm, List<Session> opened, int characterId, float x, float y, float z) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("l057-aux-" + characterId, channel, Stage.GAME);
    sm.add(session);
    opened.add(session);
    session.account("l057_aux_" + characterId);
    session.characterId(characterId);
    session.playerSerial(10_000 + characterId);
    session.villageEntry(true);
    session.identityFrameSent(true);
    session.currentStage("Village_01");
    session.combatSector("Sector_01");
    session.sceneIdentity(
        new RoleBusinessFrames.Scene(
            session.playerSerial(), 1, 1, "PLAYER", x, y, z, 0f, 0f, 1f, 1f, 1f, 1f, 1, false, true));
    session.scenePosition(new float[] {x, y, z});
    session.sceneDirection(new float[] {0f, 0f, 1f});
    return session;
  }

  private static void cleanup(List<Session> opened) {
    for (Session session : opened) {
      if (session != null && session.channel() instanceof EmbeddedChannel embedded) {
        embedded.finishAndReleaseAll();
      }
    }
  }
}
