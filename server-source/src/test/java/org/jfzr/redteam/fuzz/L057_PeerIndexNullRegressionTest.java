// 【模块职责】实弹回归验证 L057_PeerIndexSafetyGuard 在空坐标、短数组、NaN、外部污染越界与跨线程瞬态竞态下的零 NPE 与回退/移除语义。
// 【上游入口与下游输出】构造可广播 Netty EmbeddedChannel 会话，复现 N02 裸读 NPE 并驱动 L057_PeerIndexSafetyGuard 与 SpatialAoiGrid 断言结果。
// 【线程模型与不变量】覆盖单线程确定性用例与跨 EventLoop 瞬态初始化场景；绝不向非法坐标解引用，且瞬态 null 不断开合法连接。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 L057_PeerIndexSafetyGuard 容差或边界后，须复跑本回归测试。

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.redteam.guards.L057_PeerIndexSafetyGuard;
import org.jfzr.redteam.guards.L057_PeerIndexSafetyGuard.IndexAction;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L057_PeerIndexNullRegressionTest {
  private static final double UNITS_PER_METRE = 10.0;
  private static final float MAX_ANCHOR_DELTA = L057_PeerIndexSafetyGuard.DEFAULT_MAX_ANCHOR_DELTA;
  private static final String STAGE_TOWN = "TownL057";
  private static final String ROOM_PLAZA = "Plaza";

  private L057_PeerIndexNullRegressionTest() {}

  public static void main(String[] args) {
    testN02BaselineReproducesNullPointerInVillagePositionStream();
    testNullShortNonFiniteAndOutOfBoundsFallbackAndRemove();
    testAnchorToleranceRejectsPollutedTeleportAndAcceptsNormalMove();
    testCrossEventLoopTransientNullSkipsWithoutDisconnecting();
    testLegitimateAnchoredPlayerIndexesNormallyIntoGrid();
    testDefensiveCopyAndInvalidToleranceFailClosed();
    testDeterministicFuzzZeroNpeInvariant();
    System.out.println("PASS: L057_PeerIndexNullRegressionTest (all N02 regression & fuzz cases)");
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

  private static Session makeBroadcastableSession(
      SessionManager manager, int charId, float[] initialPosition) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("l057-n02-" + charId, channel, Stage.GAME);
    session.characterId(charId);
    session.playerSerial(7000 + charId);
    session.identityFrameSent(true);
    session.villageEntry(true);
    session.currentStage(STAGE_TOWN);
    session.combatSector(ROOM_PLAZA);
    session.scenePosition(initialPosition);
    session.sceneDirection(new float[] {0f, 0f, 1f});
    if (manager != null) {
      manager.add(session);
    }
    return session;
  }

  private static boolean canBroadcastMirror(Session s) {
    return s != null
        && s.stage() == Stage.GAME
        && s.identityFrameSent()
        && s.characterId() > 0
        && s.playerSerial() != 0
        && s.currentStage() != null
        && !s.currentStage().isBlank()
        && s.channel().isActive();
  }

  private static void cleanup(List<Session> sessions) {
    for (Session session : sessions) {
      ((EmbeddedChannel) session.channel()).finishAndReleaseAll();
    }
  }

  private static IndexAction applyGuardedIndex(
      SpatialAoiGrid<Session> grid, Session session, float[] lastAcceptedPos, float maxDelta) {
    float[] resolved =
        L057_PeerIndexSafetyGuard.resolveIndexablePosition(session, lastAcceptedPos, maxDelta);
    return applyResolvedIndex(grid, session, resolved);
  }

  private static IndexAction applyGuardedCandidate(
      SpatialAoiGrid<Session> grid,
      Session session,
      float[] candidatePos,
      float[] lastAcceptedPos,
      float maxDelta) {
    float[] resolved =
        L057_PeerIndexSafetyGuard.resolveIndexablePosition(candidatePos, lastAcceptedPos, maxDelta);
    return applyResolvedIndex(grid, session, resolved);
  }

  private static IndexAction applyResolvedIndex(
      SpatialAoiGrid<Session> grid, Session session, float[] resolved) {
    IndexAction action =
        L057_PeerIndexSafetyGuard.decideIndexAction(grid.contains(session), resolved);
    if (action == IndexAction.INDEX) {
      grid.put(
          session,
          session.currentStage(),
          ROOM_PLAZA,
          resolved[0] / UNITS_PER_METRE,
          resolved[2] / UNITS_PER_METRE);
    } else if (action == IndexAction.REMOVE_FROM_GRID) {
      grid.remove(session);
    }
    return action;
  }

  /**
   * N02 基线复现：确认未接线前的 VillagePositionStream.changed() 在 canBroadcast==true 且
   * scenePosition==null 时确实在 indexMovementPeer 抛出 NullPointerException。
   */
  private static void testN02BaselineReproducesNullPointerInVillagePositionStream() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> created = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(sm, (peer, pkt) -> {}, clock::get, UNITS_PER_METRE);
    try {
      Session peer = makeBroadcastableSession(sm, 101, null);
      created.add(peer);
      check(canBroadcastMirror(peer), "N02 基线会话必须满足 canBroadcast(session)==true");
      check(peer.scenePosition() == null, "N02 基线会话 scenePosition 必须为 null");

      boolean reproducedNpe = false;
      try {
        stream.changed(peer);
      } catch (NullPointerException expected) {
        reproducedNpe = true;
      }
      check(reproducedNpe, "未接线基线应在 VillagePositionStream.indexMovementPeer 复现 NPE");
      System.out.println("PASS: N02 baseline NPE reproduced on unpatched VillagePositionStream");
    } finally {
      cleanup(created);
    }
  }

  /**
   * 构造 canBroadcast(session)==true 且 scenePosition 为 null，以及长度不足、NaN/Infinity 与超 ±100_000 的越界坐标：
   * 1) 有合法 lastAcceptedPos 时 0 NPE 且回退至 lastAcceptedPos；
   * 2) 无合法 lastAcceptedPos 时 0 NPE 且返回 null 触发从 movementGrid 安全移除。
   */
  private static void testNullShortNonFiniteAndOutOfBoundsFallbackAndRemove() {
    List<Session> created = new ArrayList<>();
    SpatialAoiGrid<Session> grid = new SpatialAoiGrid<>(30.0);
    try {
      float[] validAnchor = new float[] {120.0f, 5.0f, 240.0f};
      Session peer = makeBroadcastableSession(null, 201, null);
      created.add(peer);
      check(canBroadcastMirror(peer), "测试会话应满足 canBroadcast==true");
      check(peer.scenePosition() == null, "实弹会话 scenePosition==null");

      // 实弹会话 scenePosition==null 经 Session 重载验证回退与移除
      float[] nullFallback =
          L057_PeerIndexSafetyGuard.resolveIndexablePosition(peer, validAnchor, MAX_ANCHOR_DELTA);
      assertCoords(nullFallback, 120.0f, 5.0f, 240.0f, "session.scenePosition()==null 应回退至合法锚点");
      check(
          applyGuardedIndex(grid, peer, validAnchor, MAX_ANCHOR_DELTA) == IndexAction.INDEX,
          "session null + 合法锚点应安全入网");
      check(grid.contains(peer), "锚点回退后会话应在 movementGrid 中");
      check(
          applyGuardedIndex(grid, peer, null, MAX_ANCHOR_DELTA) == IndexAction.REMOVE_FROM_GRID,
          "已入网会话变为 null 且无锚点时应安全移除");
      check(!grid.contains(peer), "移除后不应残留于 movementGrid");

      float[][] malformedInputs = {
          null,
          new float[0],
          new float[] {10.0f},
          new float[] {10.0f, 0.0f},
          new float[] {Float.NaN, 0.0f, 10.0f},
          new float[] {10.0f, Float.NaN, 10.0f},
          new float[] {10.0f, 0.0f, Float.NaN},
          new float[] {Float.POSITIVE_INFINITY, 0.0f, 10.0f},
          new float[] {10.0f, Float.NEGATIVE_INFINITY, 10.0f},
          new float[] {100_000.1f, 0.0f, 10.0f},
          new float[] {-100_000.1f, 0.0f, 10.0f},
          new float[] {10.0f, 100_000.1f, 10.0f},
          new float[] {10.0f, 0.0f, -100_000.1f},
          new float[] {1e30f, 0.0f, 1e30f},
      };

      for (float[] bad : malformedInputs) {
        float[] fallback =
            L057_PeerIndexSafetyGuard.resolveIndexablePosition(bad, validAnchor, MAX_ANCHOR_DELTA);
        assertCoords(fallback, 120.0f, 5.0f, 240.0f, "非法坐标应回退至合法锚点: " + Arrays.toString(bad));

        IndexAction indexed = applyGuardedCandidate(grid, peer, bad, validAnchor, MAX_ANCHOR_DELTA);
        check(indexed == IndexAction.INDEX, "有合法锚点回退时应安全保留在网格中");
        check(grid.contains(peer), "锚点回退后会话应在 movementGrid 中");

        float[] noAnchor =
            L057_PeerIndexSafetyGuard.resolveIndexablePosition(bad, null, MAX_ANCHOR_DELTA);
        check(noAnchor == null, "无合法锚点且候选非法时必须返回 null: " + Arrays.toString(bad));

        IndexAction removed = applyGuardedCandidate(grid, peer, bad, null, MAX_ANCHOR_DELTA);
        check(removed == IndexAction.REMOVE_FROM_GRID, "已入网且无合法锚点时必须从网格安全移除");
        check(!grid.contains(peer), "执行 REMOVE_FROM_GRID 后不应残留于 movementGrid");
        check(peer.channel().isActive(), "网格移除不得断开玩家连接");
      }
      System.out.println("PASS: null/short/NaN/out-of-bounds fallback & safe grid removal verified");
    } finally {
      cleanup(created);
    }
  }

  /**
   * 外部污染坐标在世界极值内但偏离 lastAcceptedPos 超过容差时回退至锚点；
   * 容差边界内正常位移被接受。
   */
  private static void testAnchorToleranceRejectsPollutedTeleportAndAcceptsNormalMove() {
    float[] anchor = new float[] {100.0f, 0.0f, 100.0f};

    float[] pollutedHoriz = new float[] {5000.0f, 0.0f, 5000.0f};
    float[] resolvedHoriz =
        L057_PeerIndexSafetyGuard.resolveIndexablePosition(pollutedHoriz, anchor, MAX_ANCHOR_DELTA);
    assertCoords(resolvedHoriz, 100.0f, 0.0f, 100.0f, "水平瞬移污染坐标应回退至锚点");

    float[] pollutedVert = new float[] {100.0f, 500.0f, 100.0f};
    float[] resolvedVert =
        L057_PeerIndexSafetyGuard.resolveIndexablePosition(pollutedVert, anchor, MAX_ANCHOR_DELTA);
    assertCoords(resolvedVert, 100.0f, 0.0f, 100.0f, "垂直超容差污染坐标应回退至锚点");

    float[] boundaryValid = new float[] {250.0f, 0.0f, 100.0f};
    float[] resolvedBoundary =
        L057_PeerIndexSafetyGuard.resolveIndexablePosition(boundaryValid, anchor, MAX_ANCHOR_DELTA);
    assertCoords(resolvedBoundary, 250.0f, 0.0f, 100.0f, "恰好位于容差边界的合法移动应被接受");

    float[] slightlyOver = new float[] {250.1f, 0.0f, 100.0f};
    float[] resolvedOver =
        L057_PeerIndexSafetyGuard.resolveIndexablePosition(slightlyOver, anchor, MAX_ANCHOR_DELTA);
    assertCoords(resolvedOver, 100.0f, 0.0f, 100.0f, "略超容差边界的偏移应回退至锚点");
    System.out.println("PASS: anchor tolerance boundary & polluted teleport fallback verified");
  }

  /**
   * 边界场景：跨 EventLoop 线程刚设置 identityFrameSent(true) 但 scenePosition 仍为 null 的瞬态竞态，
   * 必须安全跳过（SKIP_TRANSIENT）而非移除合法连接；随后 scenePosition 就绪后正常入网。
   */
  private static void testCrossEventLoopTransientNullSkipsWithoutDisconnecting() {
    List<Session> created = new ArrayList<>();
    SpatialAoiGrid<Session> grid = new SpatialAoiGrid<>(30.0);
    try {
      Session joiningPeer = makeBroadcastableSession(null, 301, null);
      created.add(joiningPeer);
      check(canBroadcastMirror(joiningPeer), "瞬态竞态会话满足 canBroadcast==true");
      check(!grid.contains(joiningPeer), "初始未入网");

      IndexAction first = applyGuardedIndex(grid, joiningPeer, null, MAX_ANCHOR_DELTA);
      check(first == IndexAction.SKIP_TRANSIENT, "刚设 identityFrameSent 且 pos==null 应安全跳过");
      check(!grid.contains(joiningPeer), "跳过后不应写入脏网格项");
      check(joiningPeer.channel().isActive(), "瞬态跳过绝不能断开合法连接");
      check(joiningPeer.identityFrameSent(), "瞬态跳过不应破坏会话身份状态");

      float[] spawnPos = new float[] {320.0f, 0.0f, 180.0f};
      joiningPeer.scenePosition(spawnPos);
      IndexAction second = applyGuardedIndex(grid, joiningPeer, spawnPos, MAX_ANCHOR_DELTA);
      check(second == IndexAction.INDEX, "scenePosition 就绪后应正常入网");
      check(
          grid.matchesSpace(joiningPeer, STAGE_TOWN, ROOM_PLAZA),
          "就绪后应准确索引至对应城镇空间");
      System.out.println("PASS: cross-EventLoop transient null skipped safely then indexed");
    } finally {
      cleanup(created);
    }
  }

  /**
   * 验证合法已锚定玩家在容差内连续移动可正常入网并随单元格切换更新空间索引。
   */
  private static void testLegitimateAnchoredPlayerIndexesNormallyIntoGrid() {
    List<Session> created = new ArrayList<>();
    SpatialAoiGrid<Session> grid = new SpatialAoiGrid<>(30.0);
    try {
      float[] anchor = new float[] {10.0f, 0.0f, 10.0f};
      Session player = makeBroadcastableSession(null, 401, anchor);
      created.add(player);

      float[][] steps = {
          new float[] {25.0f, 0.0f, 15.0f},
          new float[] {120.0f, 2.0f, 40.0f},
          new float[] {220.0f, 0.0f, 80.0f},
          new float[] {350.0f, 0.0f, 120.0f},
      };
      for (float[] next : steps) {
        player.scenePosition(next);
        float[] resolved =
            L057_PeerIndexSafetyGuard.resolveIndexablePosition(player, anchor, MAX_ANCHOR_DELTA);
        assertCoords(resolved, next[0], next[1], next[2], "合法步进应解析为目标坐标");
        IndexAction action = applyGuardedIndex(grid, player, anchor, MAX_ANCHOR_DELTA);
        check(action == IndexAction.INDEX, "合法步进应正常入网");
        check(grid.matchesSpace(player, STAGE_TOWN, ROOM_PLAZA), "玩家应保持在目标城镇网格内");
        anchor = resolved;
      }
      System.out.println("PASS: legitimate anchored player indexed normally across grid steps");
    } finally {
      cleanup(created);
    }
  }

  /**
   * 验证防御性拷贝（外部修改输入/输出数组不污染彼此）及非法容差参数的 fail-closed 行为。
   */
  private static void testDefensiveCopyAndInvalidToleranceFailClosed() {
    float[] candidate = new float[] {50.0f, 1.0f, 60.0f};
    float[] anchor = new float[] {40.0f, 1.0f, 55.0f};
    float[] resolved =
        L057_PeerIndexSafetyGuard.resolveIndexablePosition(candidate, anchor, MAX_ANCHOR_DELTA);
    check(resolved != candidate && resolved != anchor, "返回值必须为防御性新数组");
    candidate[0] = Float.NaN;
    assertCoords(resolved, 50.0f, 1.0f, 60.0f, "外部污染输入数组不应影响已解析副本");

    float[] negTol =
        L057_PeerIndexSafetyGuard.resolveIndexablePosition(
            new float[] {41.0f, 1.0f, 55.0f}, anchor, -1.0f);
    assertCoords(negTol, 40.0f, 1.0f, 55.0f, "负容差应 fail-closed 回退至锚点");

    float[] nanTol =
        L057_PeerIndexSafetyGuard.resolveIndexablePosition(
            new float[] {41.0f, 1.0f, 55.0f}, anchor, Float.NaN);
    assertCoords(nanTol, 40.0f, 1.0f, 55.0f, "NaN 容差应 fail-closed 回退至锚点");

    check(
        L057_PeerIndexSafetyGuard.resolveIndexablePosition((Session) null, null, MAX_ANCHOR_DELTA)
            == null,
        "null session 且无锚点应安全返回 null");
    System.out.println("PASS: defensive copy & fail-closed tolerance verified");
  }

  /**
   * 确定性模糊测试：500 轮随机组合 null / 短数组 / NaN / 越界 / 瞬移 / 合法点，验证 0 NPE 且输出恒满足不变量。
   */
  private static void testDeterministicFuzzZeroNpeInvariant() {
    Random rng = new Random(0x0057_0002L);
    for (int i = 0; i < 500; i++) {
      float[] candidate = randomPoint(rng);
      float[] anchor = randomPoint(rng);
      float delta = (i % 10 == 0) ? -5.0f : (rng.nextFloat() * 300.0f);
      float[] resolved =
          L057_PeerIndexSafetyGuard.resolveIndexablePosition(candidate, anchor, delta);
      if (resolved != null) {
        check(resolved.length == 3, "非空返回值长度必为 3");
        check(L057_PeerIndexSafetyGuard.isValidPosition(resolved), "非空返回值必满足世界边界与有限性");
      } else {
        check(!L057_PeerIndexSafetyGuard.isValidPosition(anchor), "仅当锚点亦非法时才允许返回 null");
      }
    }
    System.out.println("PASS: 500-round deterministic fuzz zero-NPE invariant verified");
  }

  private static float[] randomPoint(Random rng) {
    int mode = rng.nextInt(8);
    if (mode == 0) {
      return null;
    }
    if (mode == 1) {
      return new float[] {rng.nextFloat() * 100f};
    }
    if (mode == 2) {
      return new float[] {Float.NaN, 0f, 0f};
    }
    if (mode == 3) {
      return new float[] {Float.POSITIVE_INFINITY, 0f, 0f};
    }
    if (mode == 4) {
      return new float[] {250_000f * (rng.nextBoolean() ? 1 : -1), 0f, 0f};
    }
    return new float[] {
        (rng.nextFloat() - 0.5f) * 2000f,
        (rng.nextFloat() - 0.5f) * 200f,
        (rng.nextFloat() - 0.5f) * 2000f
    };
  }
}
