// 【模块职责】复现 HEAD c76e293b7 默认模式 T06 50km 瞬移覆写链路，并验证 L057_DefaultModeCommitGuard 的阻断与合法放行契约。
// 【上游入口与下游输出】构造 EmbeddedChannel 会话、VillagePositionStream 与 SpatialAoiGrid.Scenes，驱动 GameHandler 基线与守卫胶囊并断言状态不变量。
// 【线程模型与不变量】单线程确定性时钟运行；守卫拒收后 session.scenePosition、P12CombatReports.lastPosition 与 SpatialAoiGrid 均保持零污染。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L057_DefaultModeCommitGuard 或 VillagePositionStream 运动限速后，须在默认 enforceReports=false 下复跑本测试。

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.handler.GameHandler;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L057_DefaultModeCommitGuard;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L057_DefaultModeP12OverwriteTest {
  private static final long FRAME_NANOS = 100_000_000L;

  private L057_DefaultModeP12OverwriteTest() {}

  public static void main(String[] args) {
    check(!FairPlayReportBridge.enforceReportsEnabled(), "必须在默认 jfzr.p9.enforceReports=false 下执行");
    testBaselineT06OverwriteWithoutGuard();
    testGuardedT06BlocksTeleportAndPreservesAoiGrid();
    testLegitimateWalkAndSprintCommitNormally();
    testFirstPacketAnchoringCommitsP12Sync();
    testNullAndOutOfBoundsPreventStatePollution();
    System.out.println("PASS: L057_DefaultModeP12OverwriteTest (T06 repro + guard + walk/sprint + edge cases)");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void assertCoords(float[] actual, float x, float y, float z, String label) {
    float[] expected = new float[] {x, y, z};
    check(
        Arrays.equals(actual, expected),
        label + ": expected=" + Arrays.toString(expected) + " actual=" + Arrays.toString(actual));
  }

  private static Session makeVillageSession(
      SessionManager manager, int charId, float[] initialPos) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("l057-default-" + charId, channel, Stage.GAME);
    session.characterId(charId);
    session.playerSerial(6000 + charId);
    session.identityFrameSent(true);
    session.villageEntry(true);
    session.currentStage("TownL057");
    session.combatSector("Plaza");
    if (initialPos != null) {
      session.scenePosition(initialPos);
    }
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

  /**
   * 基线复现（T06）：验证未接线时 GameHandler.checkAndDispatchAoiMovement 在默认
   * enforceReports=false 下会被 P12CombatReports.recordVerifiedPositionSync 覆写为 (50000,0,50000)。
   */
  private static void testBaselineT06OverwriteWithoutGuard() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> created = new ArrayList<>();
    List<Packet> pullbacks = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(sm, (peer, pkt) -> pullbacks.add(pkt), clock::get, 10.0);
    try {
      Session player = makeVillageSession(sm, 101, new float[] {10f, 0f, 10f});
      created.add(player);
      stream.syncAuthoritativePosition(player, new float[] {10f, 0f, 10f});
      P12CombatReports.recordVerifiedPositionSync(player, new float[] {10f, 0f, 10f}, 100L);

      clock.addAndGet(FRAME_NANOS);
      float[] teleportPos = new float[] {50_000f, 0f, 50_000f};
      Packet teleportPkt =
          VillagePositionStream.encodePositionSync(player.playerSerial(), teleportPos, 110);
      GameHandler.checkAndDispatchAoiMovement(null, player, teleportPkt, stream, (s, p) -> {});

      check(!pullbacks.isEmpty(), "基线 T06：VillagePositionStream 应已触发回滚拉回包");
      assertCoords(
          player.scenePosition(), 50_000f, 0f, 50_000f, "基线 T06 未守卫时 scenePosition 被覆写");
      System.out.println("PASS [T06-Baseline]: reproduced enforceReports=false P12 overwrite to (50000,0,50000)");
    } finally {
      cleanup(created);
    }
  }

  /**
   * 守卫验证（T06）：经由 L057_DefaultModeCommitGuard 仲裁后，50km 瞬移 100% 跳过 P12 同步，
   * session.scenePosition、P12CombatReports.lastPosition 与 SpatialAoiGrid 保持零污染。
   */
  private static void testGuardedT06BlocksTeleportAndPreservesAoiGrid() {
    L057_DefaultModeCommitGuard.resetCounters();
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> created = new ArrayList<>();
    VillagePositionStream stream = new VillagePositionStream(sm, (peer, pkt) -> {}, clock::get, 10.0);
    SpatialAoiGrid.Scenes scenes = new SpatialAoiGrid.Scenes(10.0);
    try {
      Session player = makeVillageSession(sm, 201, new float[] {10f, 0f, 10f});
      Session observer = makeVillageSession(sm, 202, new float[] {15f, 0f, 10f});
      created.add(player);
      created.add(observer);
      stream.syncAuthoritativePosition(player, new float[] {10f, 0f, 10f});
      P12CombatReports.recordVerifiedPositionSync(player, new float[] {10f, 0f, 10f}, 100L);
      scenes.update(player);
      scenes.update(observer);

      clock.addAndGet(FRAME_NANOS);
      float[] teleportPos = new float[] {50_000f, 0f, 50_000f};
      Packet teleportPkt =
          VillagePositionStream.encodePositionSync(player.playerSerial(), teleportPos, 110);

      float[] before = player.scenePosition();
      int delivered = stream.onMovementUplink(player, teleportPkt);
      boolean accepted =
          L057_DefaultModeCommitGuard.wasMovementAccepted(
              before, player.scenePosition(), teleportPos, delivered);
      AtomicBoolean p12Invoked = new AtomicBoolean(false);
      boolean committed =
          L057_DefaultModeCommitGuard.commitIfAccepted(
              accepted,
              player,
              teleportPos,
              110L,
              () -> {
                p12Invoked.set(true);
                P12CombatReports.recordVerifiedPositionSync(player, teleportPos, 110L);
              });

      check(!accepted, "50km 瞬移必须被 VillagePositionStream 拒收");
      check(!committed, "守卫胶囊必须阻断 P12 提交");
      check(!p12Invoked.get(), "拒收后绝不能执行 p12Sync 回调");
      check(L057_DefaultModeCommitGuard.blockedCount() == 1L, "阻断计数应递增为 1");
      assertCoords(player.scenePosition(), 10f, 0f, 10f, "守卫后 scenePosition 保持锚点");
      assertCoords(
          P12CombatReports.stateOf(player).lastPosition, 10f, 0f, 10f, "守卫后战斗位置保持锚点");

      Collection<Session> nearby = scenes.candidates(observer, sm);
      check(nearby.contains(player), "SpatialAoiGrid 应继续保留玩家于合法邻域内（0 污染/0 驱逐）");

      clock.addAndGet(FRAME_NANOS);
      boolean dispatchCommitted =
          L057_DefaultModeCommitGuard.dispatchAndCommit(
              player, teleportPkt, stream, teleportPos, 120L, true);
      check(!dispatchCommitted, "dispatchAndCommit 1-line 入口同样必须阻断瞬移");
      check(L057_DefaultModeCommitGuard.blockedCount() == 2L, "阻断计数应递增为 2");
      assertCoords(player.scenePosition(), 10f, 0f, 10f, "dispatchAndCommit 后 scenePosition 保持锚点");
      System.out.println("PASS [T06-Guarded]: 50km teleport 100% blocked, anchor (10,0,10) & AOI preserved");
    } finally {
      cleanup(created);
    }
  }

  /**
   * 合法移动验证：正常步行与疾跑坐标 100% 放行并同步 P12 状态。
   */
  private static void testLegitimateWalkAndSprintCommitNormally() {
    L057_DefaultModeCommitGuard.resetCounters();
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> created = new ArrayList<>();
    VillagePositionStream stream = new VillagePositionStream(sm, (peer, pkt) -> {}, clock::get, 10.0);
    try {
      Session player = makeVillageSession(sm, 301, new float[] {10f, 0f, 10f});
      created.add(player);
      stream.syncAuthoritativePosition(player, new float[] {10f, 0f, 10f});
      P12CombatReports.recordVerifiedPositionSync(player, new float[] {10f, 0f, 10f}, 100L);

      clock.addAndGet(FRAME_NANOS);
      float[] walkPos = new float[] {12f, 0f, 10f};
      Packet walkPkt =
          VillagePositionStream.encodePositionSync(player.playerSerial(), walkPos, 200);
      boolean walkCommitted =
          L057_DefaultModeCommitGuard.dispatchAndCommit(
              player, walkPkt, stream, walkPos, 200L, true);
      check(walkCommitted, "合法步行 (12,0,10) 必须放行");
      assertCoords(player.scenePosition(), 12f, 0f, 10f, "步行后 scenePosition");
      assertCoords(P12CombatReports.stateOf(player).lastPosition, 12f, 0f, 10f, "步行后 P12 坐标");
      check(P12CombatReports.stateOf(player).lastPositionTimestamp == 200, "步行后时间戳应更新为 200");

      clock.addAndGet(FRAME_NANOS);
      float[] sprintPos = new float[] {25f, 0f, 10f};
      Packet sprintPkt =
          VillagePositionStream.encodePositionSync(player.playerSerial(), sprintPos, 300);
      boolean sprintCommitted =
          L057_DefaultModeCommitGuard.dispatchAndCommit(
              player, sprintPkt, stream, sprintPos, 300L, true);
      check(sprintCommitted, "合法疾跑 (25,0,10) 必须放行");
      assertCoords(player.scenePosition(), 25f, 0f, 10f, "疾跑后 scenePosition");
      assertCoords(P12CombatReports.stateOf(player).lastPosition, 25f, 0f, 10f, "疾跑后 P12 坐标");
      check(P12CombatReports.stateOf(player).lastPositionTimestamp == 300, "疾跑后时间戳应更新为 300");
      check(L057_DefaultModeCommitGuard.committedCount() == 2L, "正常提交计数应为 2");
      check(L057_DefaultModeCommitGuard.blockedCount() == 0L, "正常移动不应产生阻断计数");
      System.out.println("PASS [Walk/Sprint]: legitimate walk & sprint 100% committed");
    } finally {
      cleanup(created);
    }
  }

  /**
   * 边界用例：合法首包锚定成功时，P12 状态应正常同步。
   */
  private static void testFirstPacketAnchoringCommitsP12Sync() {
    L057_DefaultModeCommitGuard.resetCounters();
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> created = new ArrayList<>();
    VillagePositionStream stream = new VillagePositionStream(sm, (peer, pkt) -> {}, clock::get, 10.0);
    try {
      Session freshPlayer = makeVillageSession(sm, 401, null);
      created.add(freshPlayer);
      float[] firstPos = new float[] {10f, 0f, 10f};
      Packet firstPkt =
          VillagePositionStream.encodePositionSync(freshPlayer.playerSerial(), firstPos, 50);

      boolean committed =
          L057_DefaultModeCommitGuard.dispatchAndCommit(
              freshPlayer, firstPkt, stream, firstPos, 50L, true);
      check(committed, "合法首包锚定必须提交 P12 状态同步");
      assertCoords(freshPlayer.scenePosition(), 10f, 0f, 10f, "首包锚定后 scenePosition");
      assertCoords(
          P12CombatReports.stateOf(freshPlayer).lastPosition, 10f, 0f, 10f, "首包锚定后 P12 坐标");
      check(
          P12CombatReports.stateOf(freshPlayer).lastPositionTimestamp == 50,
          "首包锚定后时间戳应更新为 50");
      System.out.println("PASS [FirstPacket]: first-packet anchoring P12 sync verified");
    } finally {
      cleanup(created);
    }
  }

  /**
   * 边界用例：pos == null、维度非法、NaN/Infinity 与超 ±100_000 坐标须在调用 P12 前拦截，
   * 防止 P12CombatReports 先污染 state.lastPosition 再触发 Session.scenePosition 异常。
   */
  private static void testNullAndOutOfBoundsPreventStatePollution() {
    L057_DefaultModeCommitGuard.resetCounters();
    SessionManager sm = new SessionManager();
    List<Session> created = new ArrayList<>();
    try {
      Session player = makeVillageSession(sm, 501, new float[] {10f, 0f, 10f});
      created.add(player);
      P12CombatReports.recordVerifiedPositionSync(player, new float[] {10f, 0f, 10f}, 80L);

      float[][] invalidPositions = {
          null,
          new float[] {10f, 0f},
          new float[] {10f, 0f, 10f, 1f},
          new float[] {Float.NaN, 0f, 10f},
          new float[] {Float.POSITIVE_INFINITY, 0f, 10f},
          new float[] {10f, Float.NEGATIVE_INFINITY, 10f},
          new float[] {100_000.1f, 0f, 10f},
          new float[] {-100_000.1f, 0f, 10f},
          new float[] {10f, 100_000.1f, 10f},
          new float[] {10f, 0f, -100_000.1f},
          new float[] {1e30f, 0f, 1e30f},
      };

      for (float[] bad : invalidPositions) {
        AtomicBoolean invoked = new AtomicBoolean(false);
        boolean res =
            L057_DefaultModeCommitGuard.commitIfAccepted(
                true,
                player,
                bad,
                90L,
                () -> {
                  invoked.set(true);
                  P12CombatReports.recordVerifiedPositionSync(player, bad, 90L);
                });
        check(!res, "非法坐标应被守卫拒收: " + Arrays.toString(bad));
        check(!invoked.get(), "非法坐标不应进入 P12 同步回调: " + Arrays.toString(bad));
        assertCoords(player.scenePosition(), 10f, 0f, 10f, "非法坐标后 scenePosition 保持原值");
        assertCoords(
            P12CombatReports.stateOf(player).lastPosition,
            10f,
            0f,
            10f,
            "非法坐标后 state.lastPosition 不被提前污染");
      }

      check(
          !L057_DefaultModeCommitGuard.commitIfAccepted(
              true, null, new float[] {11f, 0f, 10f}, 95L, () -> {}),
          "null session 必须安全拒收");
      check(
          !L057_DefaultModeCommitGuard.commitIfAccepted(
              true, player, new float[] {11f, 0f, 10f}, 95L, null),
          "null p12Sync 必须安全拒收");
      check(
          L057_DefaultModeCommitGuard.blockedCount() == invalidPositions.length + 2L,
          "所有边界拦截均应准确计入 blockedCount");
      System.out.println("PASS [EdgeCases]: null / non-finite / >100_000 coords blocked with 0 state pollution");
    } finally {
      cleanup(created);
    }
  }
}
