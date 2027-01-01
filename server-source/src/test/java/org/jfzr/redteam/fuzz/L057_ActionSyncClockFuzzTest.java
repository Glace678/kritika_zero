// 【模块职责】验证 L057_ActionSyncClockGuard 双时钟域隔离、异常浮点拦截、强执拉回时间戳保护与 200 轮确定性混合模糊测试。
// 【上游入口与下游输出】构造 Netty EmbeddedChannel 会话、可控单调时钟与 VillagePositionStream，驱动 L057_ActionSyncClockGuard 并断言信号与拉回包。
// 【线程模型与不变量】单线程确定性时钟运行；每次用例结束清理 FairPlayReportBridge、P12CombatReports 与 L057_ActionSyncClockGuard 会话状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整动作时钟域阈值或上下文重置字段后，须在默认模式与 -Djfzr.p9.enforceReports=true 下分别复跑本测试。

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.net.aoi.VillagePositionStream.ActionSync;
import org.jfzr.net.aoi.VillagePositionStream.PositionSync;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L057_ActionSyncClockGuard;
import org.jfzr.redteam.guards.L057_ActionSyncClockGuard.ClockCheckResult;
import org.jfzr.redteam.guards.L057_ActionSyncClockGuard.ClockDomain;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L057_ActionSyncClockFuzzTest {
  private L057_ActionSyncClockFuzzTest() {}

  public static void main(String[] args) {
    testInterleavedPositionAndActionZeroFalsePositive();
    testPureActionSync6100msNoClockAlert();
    testMaliciousActionSpeedhackAndLargeRollback();
    testAbnormalFloatClientTimeSafeInterception();
    testDirectionSyncClockDomainIsolation();
    testEnforceModePullbackUsesLastPositionTimestamp();
    testContextAutoResetAndDeterministic200RoundFuzz();
    System.out.println("PASS: L057_ActionSyncClockFuzzTest");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static Session makeSession(
      SessionManager manager, int charId, float x, float y, float z) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("l057-clk-" + charId + "-" + System.nanoTime(), channel, Stage.GAME);
    session.characterId(charId);
    session.playerSerial(7000 + charId);
    session.identityFrameSent(true);
    session.villageEntry(true);
    session.currentStage("TownL057");
    session.combatSector("Plaza");
    session.scenePosition(new float[] {x, y, z});
    session.sceneDirection(new float[] {0f, 0f, 1f});
    manager.add(session);
    return session;
  }

  private static void cleanup(List<Session> sessions) {
    for (Session session : sessions) {
      L057_ActionSyncClockGuard.clearState(session);
      FairPlayReportBridge.clear(session);
      P12CombatReports.clearState(session);
      if (session.channel() instanceof EmbeddedChannel embedded) {
        embedded.finishAndReleaseAll();
      }
    }
  }

  private static Packet actionPacket(
      int serial, int actionSerial, float x, float y, float z, float clientTimeSec) {
    int bits = Float.floatToRawIntBits(clientTimeSec);
    ActionSync action =
        new ActionSync(
            serial,
            actionSerial,
            0x11223344,
            Map.of(),
            x,
            y,
            z,
            (short) 0,
            (short) 0,
            (short) 0,
            (short) 0,
            bits,
            42,
            Math.max(0, actionSerial - 1),
            Float.floatToRawIntBits(0.1f),
            false);
    return VillagePositionStream.encodeActionSync(serial, action);
  }

  private static Packet positionPacket(int serial, float x, float y, float z, int timeStampMs) {
    return VillagePositionStream.encodePositionSync(serial, new float[] {x, y, z}, timeStampMs);
  }

  private static Packet directionPacket(int serial, float x, float y, float z) {
    return VillagePositionStream.encodeDirectionSync(
        serial, new float[] {x, y, z}, (short) 1, (short) 0, (short) 1, (short) 0);
  }

  /**
   * 用例 1：合法交错序列 0xA8B2(10000ms) -> 0x66DC(10.0f) -> 0xA8B2(10050ms)
   * 断言 actionClockSignal 与 positionSignal 均为 allowedEvent=true（零误杀）。
   */
  private static void testInterleavedPositionAndActionZeroFalsePositive() {
    SessionManager sm = new SessionManager();
    AtomicLong aoiClockNanos = new AtomicLong(1_000_000_000L);
    AtomicLong serverClockMs = new AtomicLong(100_000L);
    VillagePositionStream stream =
        new VillagePositionStream(sm, (peer, pkt) -> {}, aoiClockNanos::get, 10.0);
    List<Session> created = new ArrayList<>();
    try {
      Session player = makeSession(sm, 101, 10.0f, 0.0f, 10.0f);
      created.add(player);
      stream.syncAuthoritativePosition(player, new float[] {10.0f, 0.0f, 10.0f});

      ClockCheckResult r1 =
          L057_ActionSyncClockGuard.evaluateAoiPacket(
              null,
              player,
              positionPacket(player.playerSerial(), 10.2f, 0.0f, 10.0f, 10_000),
              stream,
              null,
              serverClockMs::get);
      check(r1.domain() == ClockDomain.POSITION_MS_U32, "r1 domain 应为 POSITION_MS_U32");
      check(r1.actionClockSignal().allowedEvent(), "r1 actionClockSignal 应放行");
      check(r1.positionSignal().allowedEvent(), "r1 positionSignal 应放行");
      check(r1.dispatched(), "r1 应分发成功");
      check(r1.pullbackTimestampMs() == 10_000L, "r1 应记录合法 lastPositionTsMs=10000");

      aoiClockNanos.addAndGet(25_000_000L);
      serverClockMs.addAndGet(25L);
      ClockCheckResult r2 =
          L057_ActionSyncClockGuard.evaluateAoiPacket(
              null,
              player,
              actionPacket(player.playerSerial(), 1, 10.3f, 0.0f, 10.0f, 10.0f),
              stream,
              null,
              serverClockMs::get);
      check(r2.domain() == ClockDomain.ACTION_SEC_F32, "r2 domain 应为 ACTION_SEC_F32");
      check(r2.actionClockSignal().allowedEvent(), "r2 合法 0x66DC(10.0f) actionClockSignal 不应误杀");
      check(r2.positionSignal().allowedEvent(), "r2 合法 0x66DC(10.0f) positionSignal 不应误杀");
      check(r2.dispatched(), "r2 应分发成功");

      aoiClockNanos.addAndGet(25_000_000L);
      serverClockMs.addAndGet(25L);
      ClockCheckResult r3 =
          L057_ActionSyncClockGuard.evaluateAoiPacket(
              null,
              player,
              positionPacket(player.playerSerial(), 10.5f, 0.0f, 10.0f, 10_050),
              stream,
              null,
              serverClockMs::get);
      check(r3.domain() == ClockDomain.POSITION_MS_U32, "r3 domain 应为 POSITION_MS_U32");
      check(r3.actionClockSignal().allowedEvent(), "r3 actionClockSignal 应放行");
      check(r3.positionSignal().allowedEvent(), "r3 交错后 0xA8B2(10050ms) 不应触发 CLOCK 误杀");
      check(r3.dispatched(), "r3 应分发成功");
      check(r3.pullbackTimestampMs() == 10_050L, "r3 应更新 lastPositionTsMs=10050");
    } finally {
      cleanup(created);
    }
  }

  /**
   * 用例 2：纯 0x66DC 间隔 6.1 秒（10.0f -> 16.1f）断言无 CLOCK 告警。
   */
  private static void testPureActionSync6100msNoClockAlert() {
    SessionManager sm = new SessionManager();
    AtomicLong aoiClockNanos = new AtomicLong(1_000_000_000L);
    AtomicLong serverClockMs = new AtomicLong(200_000L);
    VillagePositionStream stream =
        new VillagePositionStream(sm, (peer, pkt) -> {}, aoiClockNanos::get, 10.0);
    List<Session> created = new ArrayList<>();
    try {
      Session player = makeSession(sm, 102, 10.0f, 0.0f, 10.0f);
      created.add(player);
      stream.syncAuthoritativePosition(player, new float[] {10.0f, 0.0f, 10.0f});

      ClockCheckResult first =
          L057_ActionSyncClockGuard.evaluateAoiPacket(
              null,
              player,
              actionPacket(player.playerSerial(), 1, 10.0f, 0.0f, 10.0f, 10.0f),
              stream,
              null,
              serverClockMs::get);
      check(first.actionClockSignal().allowedEvent(), "首帧 0x66DC(10.0f) 应放行");
      check(first.positionSignal().allowedEvent(), "首帧位置校验应放行");

      aoiClockNanos.addAndGet(6_100_000_000L);
      serverClockMs.addAndGet(6_100L);
      ClockCheckResult second =
          L057_ActionSyncClockGuard.evaluateAoiPacket(
              null,
              player,
              actionPacket(player.playerSerial(), 2, 10.5f, 0.0f, 10.0f, 16.1f),
              stream,
              null,
              serverClockMs::get);
      check(second.domain() == ClockDomain.ACTION_SEC_F32, "domain 应为 ACTION_SEC_F32");
      check(second.actionClockSignal().allowedEvent(), "纯 0x66DC 间隔 6.1s(10.0f->16.1f) 不应触发 CLOCK 告警");
      check(second.positionSignal().allowedEvent(), "纯 0x66DC 位置校验应放行");
      check(second.dispatched(), "纯 0x66DC 合法序列应分发成功");
    } finally {
      cleanup(created);
    }
  }

  /**
   * 用例 3：恶意 0x66DC 变速（6.1s 内 10.0f -> 30.0f）触发 CLOCK(weight=100, hard=true)；
   * 大回退（16.0f -> 10.0f）触发 CLOCK(weight=65)；短乱序（<=150ms）容忍放行。
   */
  private static void testMaliciousActionSpeedhackAndLargeRollback() {
    SessionManager sm = new SessionManager();
    AtomicLong aoiClockNanos = new AtomicLong(1_000_000_000L);
    AtomicLong serverClockMs = new AtomicLong(300_000L);
    VillagePositionStream stream =
        new VillagePositionStream(sm, (peer, pkt) -> {}, aoiClockNanos::get, 10.0);
    List<Session> created = new ArrayList<>();
    try {
      // 3a: 变速（6.1s 内 10.0f -> 30.0f）
      Session speeder = makeSession(sm, 103, 10.0f, 0.0f, 10.0f);
      created.add(speeder);
      stream.syncAuthoritativePosition(speeder, new float[] {10.0f, 0.0f, 10.0f});

      ClockCheckResult base =
          L057_ActionSyncClockGuard.evaluateAoiPacket(
              null,
              speeder,
              actionPacket(speeder.playerSerial(), 1, 10.0f, 0.0f, 10.0f, 10.0f),
              stream,
              null,
              serverClockMs::get);
      check(base.actionClockSignal().allowedEvent(), "变速基线帧应放行");

      aoiClockNanos.addAndGet(6_100_000_000L);
      serverClockMs.addAndGet(6_100L);
      ClockCheckResult speedhack =
          L057_ActionSyncClockGuard.evaluateAoiPacket(
              null,
              speeder,
              actionPacket(speeder.playerSerial(), 2, 10.5f, 0.0f, 10.0f, 30.0f),
              stream,
              null,
              serverClockMs::get);
      Signal speedSig = speedhack.actionClockSignal();
      check(!speedSig.allowedEvent(), "恶意 0x66DC 变速必须触发违规");
      check(speedSig.kind() == Signal.Kind.CLOCK, "变速信号类别应为 CLOCK");
      check(speedSig.weight() == 100, "变速信号权重应为 100，实际=" + speedSig.weight());
      check(speedSig.hard(), "变速信号 hard 应为 true");

      // 3b: 短乱序（<=150ms）容忍 + 大回退（16.0f -> 10.0f）触发 CLOCK(weight=65)
      Session rollbacker = makeSession(sm, 104, 10.0f, 0.0f, 10.0f);
      created.add(rollbacker);
      stream.syncAuthoritativePosition(rollbacker, new float[] {10.0f, 0.0f, 10.0f});

      ClockCheckResult rbBase =
          L057_ActionSyncClockGuard.evaluateAoiPacket(
              null,
              rollbacker,
              actionPacket(rollbacker.playerSerial(), 1, 10.0f, 0.0f, 10.0f, 16.0f),
              stream,
              null,
              serverClockMs::get);
      check(rbBase.actionClockSignal().allowedEvent(), "回退基线帧(16.0f)应放行");

      serverClockMs.addAndGet(50L);
      ClockCheckResult shortReorder =
          L057_ActionSyncClockGuard.evaluateAoiPacket(
              null,
              rollbacker,
              actionPacket(rollbacker.playerSerial(), 2, 10.0f, 0.0f, 10.0f, 15.9f),
              stream,
              null,
              serverClockMs::get);
      check(shortReorder.actionClockSignal().allowedEvent(), "100ms 短乱序应在 150ms 容忍窗口内放行");

      serverClockMs.addAndGet(50L);
      ClockCheckResult largeRollback =
          L057_ActionSyncClockGuard.evaluateAoiPacket(
              null,
              rollbacker,
              actionPacket(rollbacker.playerSerial(), 3, 10.0f, 0.0f, 10.0f, 10.0f),
              stream,
              null,
              serverClockMs::get);
      Signal rbSig = largeRollback.actionClockSignal();
      check(!rbSig.allowedEvent(), "大回退(16.0f->10.0f)必须触发违规");
      check(rbSig.kind() == Signal.Kind.CLOCK, "大回退信号类别应为 CLOCK");
      check(rbSig.weight() == 65, "大回退信号权重应为 65，实际=" + rbSig.weight());
      check(!rbSig.hard(), "大回退信号 hard 应为 false");
    } finally {
      cleanup(created);
    }
  }

  /**
   * 用例 4：0x66DC 异常浮点（-1.0f、1e20f、NaN、+Infinity）断言安全拦截且无 long 溢出或未捕获异常。
   */
  private static void testAbnormalFloatClientTimeSafeInterception() {
    SessionManager sm = new SessionManager();
    AtomicLong aoiClockNanos = new AtomicLong(1_000_000_000L);
    AtomicLong serverClockMs = new AtomicLong(400_000L);
    VillagePositionStream stream =
        new VillagePositionStream(sm, (peer, pkt) -> {}, aoiClockNanos::get, 10.0);
    List<Session> created = new ArrayList<>();
    try {
      Session player = makeSession(sm, 105, 10.0f, 0.0f, 10.0f);
      created.add(player);
      stream.syncAuthoritativePosition(player, new float[] {10.0f, 0.0f, 10.0f});

      float[] badFloats = new float[] {-1.0f, 1.0e20f, Float.NaN, Float.POSITIVE_INFINITY};
      for (int i = 0; i < badFloats.length; i++) {
        float bad = badFloats[i];
        Packet pkt = actionPacket(player.playerSerial(), i + 1, 10.0f, 0.0f, 10.0f, bad);
        ClockCheckResult res =
            L057_ActionSyncClockGuard.evaluateAoiPacket(
                null, player, pkt, stream, null, serverClockMs::get);
        check(!res.dispatched(), "异常浮点 " + bad + " 必须被安全拦截(dispatched=false)");
        check(res.domain() == ClockDomain.ACTION_SEC_F32, "异常浮点 domain 应为 ACTION_SEC_F32");
        if (Float.isFinite(bad)) {
          check(!res.actionClockSignal().allowedEvent(), "有限越界浮点 " + bad + " 应返回 CLOCK 违规信号");
          check(
              res.actionClockSignal().kind() == Signal.Kind.CLOCK,
              "有限越界浮点信号类别应为 CLOCK");
        } else {
          check(
              !res.positionSignal().allowedEvent()
                  && res.positionSignal().kind() == Signal.Kind.GEOMETRY,
              "非有限浮点 " + bad + " 应沿用 Nonfinite 契约触发 GEOMETRY 信号");
        }
      }
    } finally {
      cleanup(created);
    }
  }

  /**
   * 用例 5：0x1379（OP_DIRECTION_SYNC）断言标记为 ClockDomain.DIRECTION_NO_CLOCK，与 0x66DC 不混淆。
   */
  private static void testDirectionSyncClockDomainIsolation() {
    SessionManager sm = new SessionManager();
    AtomicLong aoiClockNanos = new AtomicLong(1_000_000_000L);
    AtomicLong serverClockMs = new AtomicLong(500_000L);
    VillagePositionStream stream =
        new VillagePositionStream(sm, (peer, pkt) -> {}, aoiClockNanos::get, 10.0);
    List<Session> created = new ArrayList<>();
    try {
      Session player = makeSession(sm, 106, 10.0f, 0.0f, 10.0f);
      created.add(player);
      stream.syncAuthoritativePosition(player, new float[] {10.0f, 0.0f, 10.0f});

      ClockCheckResult dirRes =
          L057_ActionSyncClockGuard.evaluateAoiPacket(
              null,
              player,
              directionPacket(player.playerSerial(), 10.1f, 0.0f, 10.0f),
              stream,
              null,
              serverClockMs::get);
      check(
          dirRes.domain() == ClockDomain.DIRECTION_NO_CLOCK,
          "0x1379 必须标记为 DIRECTION_NO_CLOCK，实际=" + dirRes.domain());
      check(dirRes.actionClockSignal().allowedEvent(), "0x1379 不应触发动作时钟告警");
      check(dirRes.positionSignal().allowedEvent(), "合法 0x1379 位置校验应放行");
      check(dirRes.dispatched(), "合法 0x1379 应分发成功");

      ClockCheckResult actRes =
          L057_ActionSyncClockGuard.evaluateAoiPacket(
              null,
              player,
              actionPacket(player.playerSerial(), 1, 10.2f, 0.0f, 10.0f, 10.0f),
              stream,
              null,
              serverClockMs::get);
      check(actRes.domain() == ClockDomain.ACTION_SEC_F32, "0x66DC 必须标记为 ACTION_SEC_F32");
      check(dirRes.domain() != actRes.domain(), "0x1379 与 0x66DC 时钟域枚举不得混淆");
    } finally {
      cleanup(created);
    }
  }

  /**
   * 用例 6：强执模式（-Djfzr.p9.enforceReports=true）下 0x66DC 违规拉回包解码后，
   * timeStamp 等于先前合法 0xA8B2 毫秒值（而非 0x41200000 等浮点位模式）；无先前 0xA8B2 时为 0。
   */
  private static void testEnforceModePullbackUsesLastPositionTimestamp() {
    String prevProp = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
    SessionManager sm = new SessionManager();
    AtomicLong aoiClockNanos = new AtomicLong(1_000_000_000L);
    AtomicLong serverClockMs = new AtomicLong(600_000L);
    VillagePositionStream stream =
        new VillagePositionStream(sm, (peer, pkt) -> {}, aoiClockNanos::get, 10.0);
    List<Session> created = new ArrayList<>();
    try {
      check(FairPlayReportBridge.enforceReportsEnabled(), "用例 6 须在 enforceReports=true 下执行");

      // 6a: 先收到合法 0xA8B2(12345ms)，再发送 0x66DC 违规包 -> 拉回包 timeStamp 必须为 12345
      Session player = makeSession(sm, 107, 10.0f, 0.0f, 10.0f);
      created.add(player);
      stream.syncAuthoritativePosition(player, new float[] {10.0f, 0.0f, 10.0f});
      List<Packet> pullbacks = new ArrayList<>();

      ClockCheckResult posOk =
          L057_ActionSyncClockGuard.evaluateAoiPacket(
              null,
              player,
              positionPacket(player.playerSerial(), 10.2f, 0.0f, 10.0f, 12_345),
              stream,
              (s, pkt) -> pullbacks.add(pkt),
              serverClockMs::get);
      check(posOk.dispatched() && pullbacks.isEmpty(), "合法 0xA8B2 不应触发拉回");

      ClockCheckResult actBase =
          L057_ActionSyncClockGuard.evaluateAoiPacket(
              null,
              player,
              actionPacket(player.playerSerial(), 1, 10.2f, 0.0f, 10.0f, 10.0f),
              stream,
              (s, pkt) -> pullbacks.add(pkt),
              serverClockMs::get);
      check(actBase.dispatched() && pullbacks.isEmpty(), "首帧合法 0x66DC(10.0f) 不应触发拉回");

      serverClockMs.addAndGet(6_100L);
      float maliciousSec = 30.0f;
      int maliciousFloatBits = Float.floatToRawIntBits(maliciousSec);
      ClockCheckResult actBad =
          L057_ActionSyncClockGuard.evaluateAoiPacket(
              null,
              player,
              actionPacket(player.playerSerial(), 2, 10.2f, 0.0f, 10.0f, maliciousSec),
              stream,
              (s, pkt) -> pullbacks.add(pkt),
              serverClockMs::get);
      check(!actBad.dispatched(), "强执模式下 0x66DC 变速必须拦截");
      check(pullbacks.size() == 1, "强执模式下应发送 1 个拉回包，实际=" + pullbacks.size());
      PositionSync decodedPullback =
          VillagePositionStream.decodePositionSync(pullbacks.get(0).body());
      check(
          Integer.toUnsignedLong(decodedPullback.timeStamp()) == 12_345L,
          "拉回包 timeStamp 应等于先前合法 0xA8B2 毫秒值 12345，实际="
              + Integer.toUnsignedLong(decodedPullback.timeStamp()));
      check(
          decodedPullback.timeStamp() != maliciousFloatBits
              && decodedPullback.timeStamp() != Float.floatToRawIntBits(10.0f),
          "拉回包 timeStamp 绝不能包含 0x66DC 浮点位模式");

      // 6b: 尚未收到任何 0xA8B2 即触发 0x66DC 违规 -> 拉回包 timeStamp 安全回退为 0
      Session noPosPlayer = makeSession(sm, 108, 20.0f, 0.0f, 20.0f);
      created.add(noPosPlayer);
      stream.syncAuthoritativePosition(noPosPlayer, new float[] {20.0f, 0.0f, 20.0f});
      List<Packet> zeroPullbacks = new ArrayList<>();

      ClockCheckResult negBad =
          L057_ActionSyncClockGuard.evaluateAoiPacket(
              null,
              noPosPlayer,
              actionPacket(noPosPlayer.playerSerial(), 1, 20.0f, 0.0f, 20.0f, -5.0f),
              stream,
              (s, pkt) -> zeroPullbacks.add(pkt),
              serverClockMs::get);
      check(!negBad.dispatched(), "无先前 0xA8B2 时负浮点 0x66DC 必须拦截");
      check(zeroPullbacks.size() == 1, "强执模式下应发送 1 个拉回包");
      PositionSync decodedZero =
          VillagePositionStream.decodePositionSync(zeroPullbacks.get(0).body());
      check(
          decodedZero.timeStamp() == 0,
          "无先前 0xA8B2 时拉回包 timeStamp 应安全回退为 0，实际=" + decodedZero.timeStamp());
    } finally {
      cleanup(created);
      if (prevProp == null) {
        System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevProp);
      }
    }
  }

  /**
   * 用例 7：换角/切图后独立动作时钟上下文自动重置，以及 200 轮确定性混合 0xA8B2 / 0x66DC / 0x1379 模糊序列
   * 断言合法包零误杀且恶意注入 100% 检出。
   */
  private static void testContextAutoResetAndDeterministic200RoundFuzz() {
    SessionManager sm = new SessionManager();
    AtomicLong aoiClockNanos = new AtomicLong(1_000_000_000L);
    AtomicLong serverClockMs = new AtomicLong(700_000L);
    VillagePositionStream stream =
        new VillagePositionStream(sm, (peer, pkt) -> {}, aoiClockNanos::get, 10.0);
    List<Session> created = new ArrayList<>();
    try {
      // 7a: 换角与切图后动作时钟上下文自动重置
      Session player = makeSession(sm, 109, 10.0f, 0.0f, 10.0f);
      created.add(player);
      stream.syncAuthoritativePosition(player, new float[] {10.0f, 0.0f, 10.0f});

      ClockCheckResult beforeSwitch =
          L057_ActionSyncClockGuard.evaluateAoiPacket(
              null,
              player,
              actionPacket(player.playerSerial(), 1, 10.0f, 0.0f, 10.0f, 500.0f),
              stream,
              null,
              serverClockMs::get);
      check(beforeSwitch.actionClockSignal().allowedEvent(), "切角前 500.0f 基线应放行");

      // 换角（characterId 变更）：新角色从 1.0f 重新开始不应被误判为大回退
      player.characterId(110);
      serverClockMs.addAndGet(100L);
      ClockCheckResult afterCharSwitch =
          L057_ActionSyncClockGuard.evaluateAoiPacket(
              null,
              player,
              actionPacket(player.playerSerial(), 2, 10.0f, 0.0f, 10.0f, 1.0f),
              stream,
              null,
              serverClockMs::get);
      check(
          afterCharSwitch.actionClockSignal().allowedEvent(),
          "换角后动作时钟上下文应自动重置，1.0f 不应触发大回退告警");

      // 切图（currentStage 变更）：从 300.0f 切图后归零到 0.5f 不应触发大回退
      serverClockMs.addAndGet(100L);
      L057_ActionSyncClockGuard.evaluateAoiPacket(
          null,
          player,
          actionPacket(player.playerSerial(), 3, 10.0f, 0.0f, 10.0f, 300.0f),
          stream,
          null,
          serverClockMs::get);
      player.currentStage("DungeonL057");
      player.combatSector("BossRoom");
      serverClockMs.addAndGet(100L);
      ClockCheckResult afterStageSwitch =
          L057_ActionSyncClockGuard.evaluateAoiPacket(
              null,
              player,
              actionPacket(player.playerSerial(), 4, 10.0f, 0.0f, 10.0f, 0.5f),
              stream,
              null,
              serverClockMs::get);
      check(
          afterStageSwitch.actionClockSignal().allowedEvent(),
          "切图后动作时钟上下文应自动重置，0.5f 不应触发大回退告警");

      // 7b: 200 轮确定性混合 0xA8B2 / 0x66DC / 0x1379 模糊序列
      Session fuzzPlayer = makeSession(sm, 200, 10.0f, 0.0f, 10.0f);
      created.add(fuzzPlayer);
      stream.syncAuthoritativePosition(fuzzPlayer, new float[] {10.0f, 0.0f, 10.0f});

      Random rng = new Random(0x0057_66DC_2027L);
      long posTsMs = 50_000L;
      float actionSec = 10.0f;
      float x = 10.0f;
      int actionSerial = 1;
      int legitChecked = 0;

      for (int round = 0; round < 200; round++) {
        long stepMs = 40L + rng.nextInt(40); // 40..79ms
        aoiClockNanos.addAndGet(stepMs * 1_000_000L);
        serverClockMs.addAndGet(stepMs);
        x += 0.05f;
        int kind = rng.nextInt(3);

        if (kind == 0) {
          posTsMs += stepMs;
          ClockCheckResult res =
              L057_ActionSyncClockGuard.evaluateAoiPacket(
                  null,
                  fuzzPlayer,
                  positionPacket(fuzzPlayer.playerSerial(), x, 0.0f, 10.0f, (int) posTsMs),
                  stream,
                  null,
                  serverClockMs::get);
          check(res.domain() == ClockDomain.POSITION_MS_U32, "fuzz round " + round + " 0xA8B2 域错误");
          check(
              res.actionClockSignal().allowedEvent() && res.positionSignal().allowedEvent(),
              "fuzz round " + round + " 合法 0xA8B2 不应误杀");
          legitChecked++;
        } else if (kind == 1) {
          actionSec += stepMs / 1000.0f;
          ClockCheckResult res =
              L057_ActionSyncClockGuard.evaluateAoiPacket(
                  null,
                  fuzzPlayer,
                  actionPacket(fuzzPlayer.playerSerial(), actionSerial++, x, 0.0f, 10.0f, actionSec),
                  stream,
                  null,
                  serverClockMs::get);
          check(res.domain() == ClockDomain.ACTION_SEC_F32, "fuzz round " + round + " 0x66DC 域错误");
          check(
              res.actionClockSignal().allowedEvent() && res.positionSignal().allowedEvent(),
              "fuzz round " + round + " 合法 0x66DC 不应误杀");
          legitChecked++;
        } else {
          ClockCheckResult res =
              L057_ActionSyncClockGuard.evaluateAoiPacket(
                  null,
                  fuzzPlayer,
                  directionPacket(fuzzPlayer.playerSerial(), x, 0.0f, 10.0f),
                  stream,
                  null,
                  serverClockMs::get);
          check(
              res.domain() == ClockDomain.DIRECTION_NO_CLOCK,
              "fuzz round " + round + " 0x1379 域错误");
          check(
              res.actionClockSignal().allowedEvent() && res.positionSignal().allowedEvent(),
              "fuzz round " + round + " 合法 0x1379 不应误杀");
          legitChecked++;
        }
      }
      check(legitChecked == 200, "应完成全部 200 轮合法混合校验");

      // 恶意注入 100% 检出验证（大回退、负值、超大浮点、6.1s 变速）
      int maliciousInjected = 0;
      int maliciousDetected = 0;

      // 注入 1：大回退
      maliciousInjected++;
      ClockCheckResult injRollback =
          L057_ActionSyncClockGuard.evaluateAoiPacket(
              null,
              fuzzPlayer,
              actionPacket(fuzzPlayer.playerSerial(), actionSerial++, x, 0.0f, 10.0f, 1.0f),
              stream,
              null,
              serverClockMs::get);
      if (!injRollback.actionClockSignal().allowedEvent()
          && injRollback.actionClockSignal().kind() == Signal.Kind.CLOCK
          && injRollback.actionClockSignal().weight() == 65) {
        maliciousDetected++;
      }

      // 注入 2：负值
      maliciousInjected++;
      ClockCheckResult injNeg =
          L057_ActionSyncClockGuard.evaluateAoiPacket(
              null,
              fuzzPlayer,
              actionPacket(fuzzPlayer.playerSerial(), actionSerial++, x, 0.0f, 10.0f, -2.0f),
              stream,
              null,
              serverClockMs::get);
      if (!injNeg.dispatched() && !injNeg.actionClockSignal().allowedEvent()) {
        maliciousDetected++;
      }

      // 注入 3：超大秒值
      maliciousInjected++;
      ClockCheckResult injHuge =
          L057_ActionSyncClockGuard.evaluateAoiPacket(
              null,
              fuzzPlayer,
              actionPacket(fuzzPlayer.playerSerial(), actionSerial++, x, 0.0f, 10.0f, 1.0e18f),
              stream,
              null,
              serverClockMs::get);
      if (!injHuge.dispatched() && !injHuge.actionClockSignal().allowedEvent()) {
        maliciousDetected++;
      }

      // 注入 4：6.1 秒窗口恶意 3.5x 变速
      maliciousInjected++;
      serverClockMs.addAndGet(6_100L);
      ClockCheckResult injSpeed =
          L057_ActionSyncClockGuard.evaluateAoiPacket(
              null,
              fuzzPlayer,
              actionPacket(
                  fuzzPlayer.playerSerial(), actionSerial++, x, 0.0f, 10.0f, actionSec + 25.0f),
              stream,
              null,
              serverClockMs::get);
      if (!injSpeed.actionClockSignal().allowedEvent()
          && injSpeed.actionClockSignal().kind() == Signal.Kind.CLOCK
          && injSpeed.actionClockSignal().weight() == 100
          && injSpeed.actionClockSignal().hard()) {
        maliciousDetected++;
      }

      check(
          maliciousDetected == maliciousInjected,
          "恶意注入必须 100% 检出，detected=" + maliciousDetected + "/" + maliciousInjected);
    } finally {
      cleanup(created);
    }
  }
}
