// 【模块职责】实弹回归验证 L057_DefaultModeCommitGuard 在默认非强制模式下阻断 50km 瞬移 P12 覆写、保护 SpatialAoiGrid 并放行合法移动与首包锚定。
// 【上游入口与下游输出】直接驱动 GameHandler.checkAndDispatchAoiMovement 基线与 L057_DefaultModeCommitGuard 守卫路径，断言会话坐标、P12 状态与 AOI 网格一致性。
// 【线程模型与不变量】单线程确定性时钟执行；所有测试会话在 finally 中清理 P12 状态与 Netty EmbeddedChannel，不产生残留状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 L057_DefaultModeCommitGuard 或 VillagePositionStream 限速策略后，须复跑本实弹回归靶场。

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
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

  public static void main(String[] args) throws Exception {
    testT06BaselineReproducesBugAndGuardBlocks50kmTeleport();
    testLegitimateWalkAndSprintPass100Percent();
    testNullAndOutOfBoundsNeverPolluteStateOrThrow();
    testLegitimateFirstPacketAnchorSyncsP12();
    testCommitIfAcceptedDirectContract();
    System.out.println("PASS: L057_DefaultModeP12OverwriteTest (T06 + walk/sprint + bounds + anchor)");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static Session makeVillageSession(
      SessionManager manager, int charId, float[] initialPos) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("l057-dm-" + charId, channel, Stage.GAME);
    session.characterId(charId);
    session.playerSerial(6000 + charId);
    session.identityFrameSent(true);
    session.villageEntry(true);
    session.currentStage("TownL057Default");
    session.combatSector("Plaza");
    if (initialPos != null) {
      session.scenePosition(initialPos.clone());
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

  private static void assertCoords(float[] actual, float x, float y, float z, String label) {
    float[] expected = new float[] {x, y, z};
    check(
        Arrays.equals(actual, expected),
        label + ": expected=" + Arrays.toString(expected) + " actual=" + Arrays.toString(actual));
  }

  @SuppressWarnings("unchecked")
  private static SpatialAoiGrid<Session> movementGridOf(VillagePositionStream stream)
      throws Exception {
    Field field = VillagePositionStream.class.getDeclaredField("movementGrid");
    field.setAccessible(true);
    return (SpatialAoiGrid<Session>) field.get(stream);
  }

  /**
   * T06 实弹对照：
   * 1. 在默认 enforceReports=false 下，基线 GameHandler.checkAndDispatchAoiMovement 注入 (50000,0,50000)
   *    会复现 P12 无条件覆写 session.scenePosition=(50000,0,50000) 的缺陷；
   * 2. 经由 L057_DefaultModeCommitGuard 仲裁后，50km 瞬移 100% 跳过 P12 覆写，
   *    session.scenePosition 与 P12 lastPosition 保持 (10,0,10)，SpatialAoiGrid 0 驱逐 0 污染。
   */
  private static void testT06BaselineReproducesBugAndGuardBlocks50kmTeleport() throws Exception {
    check(!FairPlayReportBridge.enforceReportsEnabled(), "T06 须在默认 enforceReports=false 下执行");
    L057_DefaultModeCommitGuard.resetCountersForTest();

    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> created = new ArrayList<>();
    VillagePositionStream stream = new VillagePositionStream(sm, (peer, pkt) -> {}, clock::get, 10.0);
    try {
      Session baselinePlayer = makeVillageSession(sm, 101, new float[] {10f, 0f, 10f});
      Session guardedPlayer = makeVillageSession(sm, 102, new float[] {10f, 0f, 10f});
      Session observer = makeVillageSession(sm, 103, new float[] {12f, 0f, 10f});
      created.add(baselinePlayer);
      created.add(guardedPlayer);
      created.add(observer);

      stream.syncAuthoritativePosition(baselinePlayer, new float[] {10f, 0f, 10f});
      stream.syncAuthoritativePosition(guardedPlayer, new float[] {10f, 0f, 10f});
      stream.syncAuthoritativePosition(observer, new float[] {12f, 0f, 10f});
      P12CombatReports.recordVerifiedPositionSync(baselinePlayer, new float[] {10f, 0f, 10f}, 100L);
      P12CombatReports.recordVerifiedPositionSync(guardedPlayer, new float[] {10f, 0f, 10f}, 100L);

      clock.addAndGet(FRAME_NANOS);
      float[] teleportPos = new float[] {50_000f, 0f, 50_000f};
      Packet baselinePkt =
          VillagePositionStream.encodePositionSync(baselinePlayer.playerSerial(), teleportPos, 200);
      GameHandler.checkAndDispatchAoiMovement(null, baselinePlayer, baselinePkt, stream, (s, p) -> {});
      assertCoords(
          baselinePlayer.scenePosition(),
          50_000f,
          0f,
          50_000f,
          "基线未接线路径应复现 T06 50km 坐标覆写缺陷");

      Packet guardedPkt =
          VillagePositionStream.encodePositionSync(guardedPlayer.playerSerial(), teleportPos, 200);
      AtomicInteger syncCalls = new AtomicInteger();
      boolean committed =
          L057_DefaultModeCommitGuard.dispatchAndCommit(
              guardedPlayer,
              guardedPkt,
              stream,
              teleportPos,
              200L,
              () -> {
                syncCalls.incrementAndGet();
                P12CombatReports.recordVerifiedPositionSync(guardedPlayer, teleportPos, 200L);
              });

      check(!committed, "守卫胶囊必须拒收 50km 瞬移并跳过 P12 同步");
      check(syncCalls.get() == 0, "拒收后 P12 同步回调执行次数必须为 0");
      check(L057_DefaultModeCommitGuard.blockedCount() == 1L, "阻断计数应精确递增为 1");
      assertCoords(guardedPlayer.scenePosition(), 10f, 0f, 10f, "守卫拦截后 scenePosition 须保持锚点");
      assertCoords(
          P12CombatReports.stateOf(guardedPlayer).lastPosition,
          10f,
          0f,
          10f,
          "守卫拦截后 P12 lastPosition 须保持锚点");
      check(
          P12CombatReports.stateOf(guardedPlayer).lastPositionTimestamp == 100,
          "守卫拦截后 P12 时间戳不得被覆写");

      SpatialAoiGrid<Session> grid = movementGridOf(stream);
      check(grid.contains(guardedPlayer), "拒收瞬移后 SpatialAoiGrid 不得驱逐合法玩家");
      check(
          grid.nearby(observer, 3).contains(guardedPlayer),
          "拒收瞬移后玩家仍须留在原锚点邻域内，SpatialAoiGrid 0 污染");
    } finally {
      cleanup(created);
    }
  }

  private static void testLegitimateWalkAndSprintPass100Percent() {
    L057_DefaultModeCommitGuard.resetCountersForTest();
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> created = new ArrayList<>();
    VillagePositionStream stream = new VillagePositionStream(sm, (peer, pkt) -> {}, clock::get, 10.0);
    try {
      Session player = makeVillageSession(sm, 201, new float[] {10f, 0f, 10f});
      Session observer = makeVillageSession(sm, 202, new float[] {15f, 0f, 10f});
      created.add(player);
      created.add(observer);
      stream.syncAuthoritativePosition(player, new float[] {10f, 0f, 10f});
      stream.syncAuthoritativePosition(observer, new float[] {15f, 0f, 10f});

      float[][] steps = {
          {12f, 0f, 10f},
          {15f, 0f, 10f},
          {19f, 0f, 12f},
          {24f, 0f, 15f},
          {30f, 0f, 18f},
      };
      long ts = 100L;
      for (float[] step : steps) {
        clock.addAndGet(FRAME_NANOS);
        ts += 100L;
        long currentTs = ts;
        Packet pkt =
            VillagePositionStream.encodePositionSync(player.playerSerial(), step, (int) currentTs);
        boolean committed =
            L057_DefaultModeCommitGuard.dispatchAndCommit(
                player,
                pkt,
                stream,
                step,
                currentTs,
                () -> P12CombatReports.recordVerifiedPositionSync(player, step.clone(), currentTs));
        check(committed, "合法步行/疾跑步进必须 100% 放行: " + Arrays.toString(step));
        assertCoords(player.scenePosition(), step[0], step[1], step[2], "合法移动后 scenePosition");
        assertCoords(
            P12CombatReports.stateOf(player).lastPosition,
            step[0],
            step[1],
            step[2],
            "合法移动后 P12 lastPosition");
        check(
            P12CombatReports.stateOf(player).lastPositionTimestamp == (int) currentTs,
            "合法移动后 P12 时间戳须同步更新");
      }
      check(
          L057_DefaultModeCommitGuard.committedCount() == steps.length,
          "所有合法步行/疾跑步进提交计数应等于步数");
      check(L057_DefaultModeCommitGuard.blockedCount() == 0L, "合法步行/疾跑应保持 0 误杀");
    } finally {
      cleanup(created);
    }
  }

  private static void testNullAndOutOfBoundsNeverPolluteStateOrThrow() throws Exception {
    L057_DefaultModeCommitGuard.resetCountersForTest();
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> created = new ArrayList<>();
    VillagePositionStream stream = new VillagePositionStream(sm, (peer, pkt) -> {}, clock::get, 10.0);
    try {
      Session player = makeVillageSession(sm, 301, new float[] {10f, 0f, 10f});
      created.add(player);
      stream.syncAuthoritativePosition(player, new float[] {10f, 0f, 10f});
      P12CombatReports.recordVerifiedPositionSync(player, new float[] {10f, 0f, 10f}, 50L);

      float[][] invalidCoords = {
          null,
          new float[] {10f, 0f},
          new float[] {10f, 0f, 10f, 1f},
          new float[] {Float.NaN, 0f, 10f},
          new float[] {Float.POSITIVE_INFINITY, 0f, 10f},
          new float[] {10f, Float.NEGATIVE_INFINITY, 10f},
          new float[] {100_000.1f, 0f, 10f},
          new float[] {-100_000.1f, 0f, 10f},
          new float[] {10f, 0f, 100_000.1f},
          new float[] {1e30f, 0f, 1e30f},
          new float[] {10f, 10_000.1f, 10f},
          new float[] {10f, -10_000.1f, 10f},
      };

      Packet placeholderPkt =
          VillagePositionStream.encodePositionSync(player.playerSerial(), new float[] {11f, 0f, 10f}, 60);
      AtomicInteger syncCalls = new AtomicInteger();
      for (float[] bad : invalidCoords) {
        boolean resDirect =
            L057_DefaultModeCommitGuard.commitIfAccepted(
                true,
                player,
                bad,
                60L,
                () -> {
                  syncCalls.incrementAndGet();
                  P12CombatReports.recordVerifiedPositionSync(player, bad, 60L);
                });
        check(!resDirect, "commitIfAccepted 必须阻断非法坐标: " + Arrays.toString(bad));

        boolean resDispatch =
            L057_DefaultModeCommitGuard.dispatchAndCommit(
                player,
                placeholderPkt,
                stream,
                bad,
                60L,
                () -> {
                  syncCalls.incrementAndGet();
                  P12CombatReports.recordVerifiedPositionSync(player, bad, 60L);
                });
        check(!resDispatch, "dispatchAndCommit 必须阻断非法坐标: " + Arrays.toString(bad));
        assertCoords(player.scenePosition(), 10f, 0f, 10f, "非法坐标后 scenePosition 不可被污染");
        assertCoords(
            P12CombatReports.stateOf(player).lastPosition,
            10f,
            0f,
            10f,
            "非法坐标后 P12 lastPosition 不可被污染");
      }
      check(syncCalls.get() == 0, "非法坐标场景下 P12 同步回调必须 0 执行");
      check(
          L057_DefaultModeCommitGuard.blockedCount() == invalidCoords.length * 2L,
          "阻断计数应精确匹配非法坐标拦截次数");
      check(movementGridOf(stream).contains(player), "超界输入后 SpatialAoiGrid 不可驱逐玩家");
    } finally {
      cleanup(created);
    }
  }

  private static void testLegitimateFirstPacketAnchorSyncsP12() {
    L057_DefaultModeCommitGuard.resetCountersForTest();
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> created = new ArrayList<>();
    VillagePositionStream stream = new VillagePositionStream(sm, (peer, pkt) -> {}, clock::get, 10.0);
    try {
      Session freshNullPos = makeVillageSession(sm, 401, null);
      Session spawnSamePos = makeVillageSession(sm, 402, new float[] {10f, 0f, 10f});
      created.add(freshNullPos);
      created.add(spawnSamePos);

      float[] firstPos = new float[] {10f, 0f, 10f};
      Packet pktNull =
          VillagePositionStream.encodePositionSync(freshNullPos.playerSerial(), firstPos, 10);
      boolean resNull =
          L057_DefaultModeCommitGuard.dispatchAndCommit(
              freshNullPos,
              pktNull,
              stream,
              firstPos,
              10L,
              () -> P12CombatReports.recordVerifiedPositionSync(freshNullPos, firstPos.clone(), 10L));
      check(resNull, "scenePosition 为 null 时的合法首包锚定必须正常执行 P12 同步");
      assertCoords(freshNullPos.scenePosition(), 10f, 0f, 10f, "首包锚定后 scenePosition");
      assertCoords(
          P12CombatReports.stateOf(freshNullPos).lastPosition, 10f, 0f, 10f, "首包锚定后 P12 lastPosition");

      Packet pktSame =
          VillagePositionStream.encodePositionSync(spawnSamePos.playerSerial(), firstPos, 20);
      boolean resSame =
          L057_DefaultModeCommitGuard.dispatchAndCommit(
              spawnSamePos,
              pktSame,
              stream,
              firstPos,
              20L,
              () -> P12CombatReports.recordVerifiedPositionSync(spawnSamePos, firstPos.clone(), 20L));
      check(resSame, "单人无邻居且首包与出生点同坐标时必须正常完成首次 P12 锚定同步");
      assertCoords(
          P12CombatReports.stateOf(spawnSamePos).lastPosition,
          10f,
          0f,
          10f,
          "同坐标首包锚定后 P12 lastPosition");
      check(
          P12CombatReports.stateOf(spawnSamePos).lastPositionTimestamp == 20,
          "同坐标首包锚定后 P12 时间戳应更新为 20");
    } finally {
      cleanup(created);
    }
  }

  private static void testCommitIfAcceptedDirectContract() {
    L057_DefaultModeCommitGuard.resetCountersForTest();
    SessionManager sm = new SessionManager();
    List<Session> created = new ArrayList<>();
    try {
      Session player = makeVillageSession(sm, 501, new float[] {10f, 0f, 10f});
      created.add(player);
      AtomicInteger calls = new AtomicInteger();

      boolean rejected =
          L057_DefaultModeCommitGuard.commitIfAccepted(
              false, player, new float[] {12f, 0f, 10f}, 300L, calls::incrementAndGet);
      check(!rejected && calls.get() == 0, "movementAccepted=false 必须阻断并跳过 p12Sync");

      boolean nullCallback =
          L057_DefaultModeCommitGuard.commitIfAccepted(
              true, player, new float[] {12f, 0f, 10f}, 300L, null);
      check(!nullCallback, "p12Sync=null 必须安全阻断");

      boolean nullSession =
          L057_DefaultModeCommitGuard.commitIfAccepted(
              true, null, new float[] {12f, 0f, 10f}, 300L, calls::incrementAndGet);
      check(!nullSession && calls.get() == 0, "session=null 必须安全阻断");

      boolean accepted =
          L057_DefaultModeCommitGuard.commitIfAccepted(
              true, player, new float[] {12f, 0f, 10f}, 300L, calls::incrementAndGet);
      check(accepted && calls.get() == 1, "movementAccepted=true 且坐标合法必须执行 p12Sync 一次");
      check(L057_DefaultModeCommitGuard.blockedCount() == 3L, "直接契约阻断计数应为 3");
      check(L057_DefaultModeCommitGuard.committedCount() == 1L, "直接契约提交计数应为 1");
    } finally {
      cleanup(created);
    }
  }
}
