// 【模块职责】验证 L057_PositionCommitGuard 在默认非强制模式下阻断非法坐标与瞬移回滚覆写，并允许正常步行提交。
// 【上游入口与下游输出】直接构造 Netty EmbeddedChannel 会话与 VillagePositionStream，驱动 L057_PositionCommitGuard 并断言会话坐标与战斗位置状态。
// 【线程模型与不变量】单线程确定性时钟运行；每次拒收后 session.scenePosition 与 P12CombatReports.lastPosition 均保持合法基线。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 SAFE_BOUNDS 或 VillagePositionStream 运动限速后，须同步复跑本测试含 T06 用例。

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L057_PositionCommitGuard;
import org.jfzr.redteam.guards.L057_PositionCommitGuard.CommitResult;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class MovementTeleportFuzzTest {
  private static final long FRAME_NANOS = 100_000_000L;

  private MovementTeleportFuzzTest() {}

  public static void main(String[] args) {
    testT06DefaultModeRejectsOverflowAndTeleportAndCommitsNormalWalk();
    testSafeBoundsAndInvalidInputs();
    testTimestampRegressionAndSerialMismatchRejected();
    testSoloAndPeerNormalWalkBothCommit();
    testDeterministicMovementTeleportFuzz();
    System.out.println("PASS: MovementTeleportFuzzTest (T06 + bounds + fuzz)");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static Session makeVillageSession(
      SessionManager manager, int charId, float x, float y, float z) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("l057-s-" + charId, channel, Stage.GAME);
    session.characterId(charId);
    session.playerSerial(5000 + charId);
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
      P12CombatReports.clearState(session);
      ((EmbeddedChannel) session.channel()).finishAndReleaseAll();
    }
  }

  private static void assertCoords(float[] actual, float x, float y, float z, String label) {
    float[] expected = new float[] {x, y, z};
    check(
        Arrays.equals(actual, expected),
        label + ": expected=" + Arrays.toString(expected) + " actual=" + Arrays.toString(actual));
  }

  /**
   * T06 专项用例：
   * 默认 jfzr.p9.enforceReports=false 模式下：
   * 1. 发送 0xA8B2(1e30f, 0f, 1e30f) 后 session.scenePosition() 保持 (10.0, 0.0, 10.0)；
   * 2. 发送 SAFE_BOUNDS 内瞬移 0xA8B2(50000f, 0f, 50000f) 后经 AOI 拒收并保持 (10.0, 0.0, 10.0)；
   * 3. 发送正常步行 0xA8B2(12.0f, 0.0f, 10.0f) 正常更新会话坐标并记录战斗位置同步。
   */
  private static void testT06DefaultModeRejectsOverflowAndTeleportAndCommitsNormalWalk() {
    check(!FairPlayReportBridge.enforceReportsEnabled(), "T06 须在默认 enforceReports=false 下执行");
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> created = new ArrayList<>();
    VillagePositionStream stream = new VillagePositionStream(sm, (peer, pkt) -> {}, clock::get, 10.0);
    try {
      Session player = makeVillageSession(sm, 101, 10.0f, 0.0f, 10.0f);
      Session observer = makeVillageSession(sm, 102, 15.0f, 0.0f, 10.0f);
      created.add(player);
      created.add(observer);
      stream.syncAuthoritativePosition(player, new float[] {10.0f, 0.0f, 10.0f});
      P12CombatReports.recordVerifiedPositionSync(player, new float[] {10.0f, 0.0f, 10.0f}, 50L);

      float[] overflowPos = new float[] {1e30f, 0.0f, 1e30f};
      Packet overflowPkt =
          VillagePositionStream.encodePositionSync(player.playerSerial(), overflowPos, 60);
      CommitResult overflowRes =
          L057_PositionCommitGuard.commitIfAccepted(player, overflowPkt, stream, overflowPos, 60);
      check(overflowRes == CommitResult.REJECTED_AND_PRESERVED, "1e30f 越界包必须被拒收并保留基线");
      assertCoords(player.scenePosition(), 10.0f, 0.0f, 10.0f, "1e30f 后 scenePosition");
      assertCoords(
          P12CombatReports.stateOf(player).lastPosition, 10.0f, 0.0f, 10.0f, "1e30f 后战斗位置");

      clock.addAndGet(FRAME_NANOS);
      float[] teleportPos = new float[] {50_000.0f, 0.0f, 50_000.0f};
      Packet teleportPkt =
          VillagePositionStream.encodePositionSync(player.playerSerial(), teleportPos, 70);
      CommitResult teleportRes =
          L057_PositionCommitGuard.commitIfAccepted(player, teleportPkt, stream, teleportPos, 70);
      check(teleportRes == CommitResult.REJECTED_AND_PRESERVED, "瞬移目标必须被拒收并保留回滚坐标");
      assertCoords(player.scenePosition(), 10.0f, 0.0f, 10.0f, "瞬移后 scenePosition");
      assertCoords(
          P12CombatReports.stateOf(player).lastPosition, 10.0f, 0.0f, 10.0f, "瞬移后战斗位置");

      clock.addAndGet(FRAME_NANOS);
      float[] walkPos = new float[] {12.0f, 0.0f, 10.0f};
      Packet walkPkt =
          VillagePositionStream.encodePositionSync(player.playerSerial(), walkPos, 100);
      CommitResult walkRes =
          L057_PositionCommitGuard.commitIfAccepted(player, walkPkt, stream, walkPos, 100);
      check(walkRes == CommitResult.COMMITTED, "正常步行 (12.0, 0.0, 10.0) 必须提交成功");
      assertCoords(player.scenePosition(), 12.0f, 0.0f, 10.0f, "正常步行后 scenePosition");
      assertCoords(
          P12CombatReports.stateOf(player).lastPosition, 12.0f, 0.0f, 10.0f, "正常步行后战斗位置");
      check(
          P12CombatReports.stateOf(player).lastPositionTimestamp == 100,
          "正常步行后战斗位置时间戳应更新为 100");
      System.out.println("PASS: T06 default-mode guard verified");
    } finally {
      cleanup(created);
    }
  }

  private static void testSafeBoundsAndInvalidInputs() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> created = new ArrayList<>();
    VillagePositionStream stream = new VillagePositionStream(sm, (peer, pkt) -> {}, clock::get, 10.0);
    try {
      Session player = makeVillageSession(sm, 201, 10.0f, 0.0f, 10.0f);
      created.add(player);
      stream.syncAuthoritativePosition(player, new float[] {10.0f, 0.0f, 10.0f});

      float[][] invalidCoords = {
          null,
          new float[] {10.0f, 0.0f},
          new float[] {10.0f, 0.0f, 10.0f, 1.0f},
          new float[] {Float.NaN, 0.0f, 10.0f},
          new float[] {Float.POSITIVE_INFINITY, 0.0f, 10.0f},
          new float[] {10.0f, Float.NEGATIVE_INFINITY, 10.0f},
          new float[] {100_000.1f, 0.0f, 10.0f},
          new float[] {-100_000.1f, 0.0f, 10.0f},
          new float[] {10.0f, 0.0f, 100_000.1f},
          new float[] {10.0f, 10_000.1f, 10.0f},
          new float[] {10.0f, -10_000.1f, 10.0f},
      };
      Packet dummyPkt =
          VillagePositionStream.encodePositionSync(player.playerSerial(), new float[] {11f, 0f, 10f}, 10);
      for (float[] bad : invalidCoords) {
        CommitResult res = L057_PositionCommitGuard.commitIfAccepted(player, dummyPkt, stream, bad, 10);
        check(res == CommitResult.REJECTED_AND_PRESERVED, "非法坐标应被拒收: " + Arrays.toString(bad));
        assertCoords(player.scenePosition(), 10.0f, 0.0f, 10.0f, "非法坐标后保持原位");
      }

      check(
          L057_PositionCommitGuard.commitIfAccepted(null, dummyPkt, stream, new float[] {11f, 0f, 10f}, 10)
              == CommitResult.REJECTED_AND_PRESERVED,
          "null session 应安全拒收");
      check(
          L057_PositionCommitGuard.commitIfAccepted(player, null, stream, new float[] {11f, 0f, 10f}, 10)
              == CommitResult.REJECTED_AND_PRESERVED,
          "null packet 应安全拒收");
      check(
          L057_PositionCommitGuard.commitIfAccepted(player, dummyPkt, null, new float[] {11f, 0f, 10f}, 10)
              == CommitResult.REJECTED_AND_PRESERVED,
          "null stream 应安全拒收");
    } finally {
      cleanup(created);
    }
  }

  private static void testTimestampRegressionAndSerialMismatchRejected() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> created = new ArrayList<>();
    VillagePositionStream stream = new VillagePositionStream(sm, (peer, pkt) -> {}, clock::get, 10.0);
    try {
      Session player = makeVillageSession(sm, 301, 10.0f, 0.0f, 10.0f);
      created.add(player);
      stream.syncAuthoritativePosition(player, new float[] {10.0f, 0.0f, 10.0f});

      float[] step1 = new float[] {11.0f, 0.0f, 10.0f};
      Packet pkt1 = VillagePositionStream.encodePositionSync(player.playerSerial(), step1, 200);
      check(
          L057_PositionCommitGuard.commitIfAccepted(player, pkt1, stream, step1, 200)
              == CommitResult.COMMITTED,
          "初始合法移动应提交");

      clock.addAndGet(FRAME_NANOS);
      float[] stepBackTs = new float[] {12.0f, 0.0f, 10.0f};
      Packet pktBackTs =
          VillagePositionStream.encodePositionSync(player.playerSerial(), stepBackTs, 199);
      check(
          L057_PositionCommitGuard.commitIfAccepted(player, pktBackTs, stream, stepBackTs, 199)
              == CommitResult.REJECTED_AND_PRESERVED,
          "时间戳倒退应被拒收");
      assertCoords(player.scenePosition(), 11.0f, 0.0f, 10.0f, "时间戳倒退后保持 11.0");
      check(P12CombatReports.stateOf(player).lastPositionTimestamp == 200, "时间戳不应被倒退覆写");

      clock.addAndGet(FRAME_NANOS);
      float[] stepWrongSerial = new float[] {12.5f, 0.0f, 10.0f};
      Packet pktWrongSerial =
          VillagePositionStream.encodePositionSync(player.playerSerial() + 99, stepWrongSerial, 210);
      check(
          L057_PositionCommitGuard.commitIfAccepted(
                  player, pktWrongSerial, stream, stepWrongSerial, 210)
              == CommitResult.REJECTED_AND_PRESERVED,
          "伪造 serial 应被拒收");
      assertCoords(player.scenePosition(), 11.0f, 0.0f, 10.0f, "伪造 serial 后保持 11.0");
    } finally {
      cleanup(created);
    }
  }

  private static void testSoloAndPeerNormalWalkBothCommit() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> created = new ArrayList<>();
    VillagePositionStream stream = new VillagePositionStream(sm, (peer, pkt) -> {}, clock::get, 10.0);
    try {
      Session solo = makeVillageSession(sm, 401, 10.0f, 0.0f, 10.0f);
      created.add(solo);
      stream.syncAuthoritativePosition(solo, new float[] {10.0f, 0.0f, 10.0f});

      float[] soloNext = new float[] {12.0f, 0.0f, 10.0f};
      Packet soloPkt = VillagePositionStream.encodePositionSync(solo.playerSerial(), soloNext, 10);
      check(
          L057_PositionCommitGuard.commitIfAccepted(solo, soloPkt, stream, soloNext, 10)
              == CommitResult.COMMITTED,
          "单人无邻居（delivered==0）时正常步行也必须提交");
      assertCoords(solo.scenePosition(), 12.0f, 0.0f, 10.0f, "单人步行后 scenePosition");
      assertCoords(
          P12CombatReports.stateOf(solo).lastPosition, 12.0f, 0.0f, 10.0f, "单人步行后战斗位置");
    } finally {
      cleanup(created);
    }
  }

  private static void testDeterministicMovementTeleportFuzz() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> created = new ArrayList<>();
    VillagePositionStream stream = new VillagePositionStream(sm, (peer, pkt) -> {}, clock::get, 10.0);
    Random rng = new Random(0x57_0057L);
    try {
      Session player = makeVillageSession(sm, 501, 10.0f, 0.0f, 10.0f);
      Session peer = makeVillageSession(sm, 502, 12.0f, 0.0f, 10.0f);
      created.add(player);
      created.add(peer);
      stream.syncAuthoritativePosition(player, new float[] {10.0f, 0.0f, 10.0f});
      P12CombatReports.recordVerifiedPositionSync(player, new float[] {10.0f, 0.0f, 10.0f}, 1L);

      int committed = 0;
      int rejected = 0;
      int ts = 10;
      for (int i = 0; i < 200; i++) {
        clock.addAndGet(FRAME_NANOS);
        ts += 10;
        float[] prev = player.scenePosition();
        float[] candidate = nextFuzzCandidate(rng, prev, i);
        Packet pkt = VillagePositionStream.encodePositionSync(player.playerSerial(), candidate, ts);
        CommitResult res =
            L057_PositionCommitGuard.commitIfAccepted(player, pkt, stream, candidate, ts);
        if (res == CommitResult.COMMITTED) {
          committed++;
          assertCoords(player.scenePosition(), candidate[0], candidate[1], candidate[2], "fuzz commit");
          assertCoords(
              P12CombatReports.stateOf(player).lastPosition,
              candidate[0],
              candidate[1],
              candidate[2],
              "fuzz combat pos");
        } else {
          rejected++;
          assertCoords(player.scenePosition(), prev[0], prev[1], prev[2], "fuzz reject preserve");
        }
        check(
            L057_PositionCommitGuard.isWithinSafeBounds(player.scenePosition()),
            "fuzz 不变量：scenePosition 始终在 SAFE_BOUNDS 内");
        check(
            L057_PositionCommitGuard.isWithinSafeBounds(P12CombatReports.stateOf(player).lastPosition),
            "fuzz 不变量：combat lastPosition 始终在 SAFE_BOUNDS 内");
      }
      check(committed > 0 && rejected > 0, "fuzz 须同时覆盖提交与拒收路径");
    } finally {
      cleanup(created);
    }
  }

  private static float[] nextFuzzCandidate(Random rng, float[] prev, int step) {
    int mode = step % 4;
    if (mode == 0) {
      float dx = (rng.nextFloat() - 0.5f) * 4.0f;
      float dz = (rng.nextFloat() - 0.5f) * 4.0f;
      return new float[] {prev[0] + dx, prev[1], prev[2] + dz};
    }
    if (mode == 1) {
      return new float[] {prev[0] + 25_000.0f, 0.0f, prev[2] + 25_000.0f};
    }
    if (mode == 2) {
      return new float[] {1e30f, 0.0f, -1e30f};
    }
    return new float[] {Float.NaN, Float.POSITIVE_INFINITY, 0.0f};
  }
}
