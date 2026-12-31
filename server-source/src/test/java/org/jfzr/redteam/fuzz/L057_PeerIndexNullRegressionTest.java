// 【模块职责】实弹回归验证 L057 同场网格索引空值、短数组、非有限值、越界坐标、锚点容差与跨 EventLoop 瞬态竞态守卫。
// 【上游入口与下游输出】构造真实 Session/EmbeddedChannel、SpatialAoiGrid 与 VillagePositionStream，验证基线 N02 NPE 复现及 L057_PeerIndexSafetyGuard 0 NPE 防护。
// 【线程模型与不变量】覆盖单线程确定性用例与跨线程瞬态竞态；任何非法输入均不抛 NPE，合法会话不被误删，合法已锚定玩家正常入网。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 L057_PeerIndexSafetyGuard 边界或容差语义后，须复跑本回归测试与 server-source/build.py。

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.redteam.guards.L057_PeerIndexSafetyGuard;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L057_PeerIndexNullRegressionTest {
  private static final double UNITS_PER_METRE = 10.0;
  private static final float MAX_ANCHOR_DELTA = L057_PeerIndexSafetyGuard.DEFAULT_MAX_ANCHOR_DELTA;
  private static final String STAGE = "TownL057";
  private static final String ROOM_KEY = "Village:Plaza";

  private L057_PeerIndexNullRegressionTest() {}

  public static void main(String[] args) throws Exception {
    testBaselineN02ReproducesNpeOnUnpatchedStream();
    testNullAndTransientIdentityRaceSafelySkippedWithoutDroppingSession();
    testCrossThreadIdentityFrameSentBeforeScenePositionRace();
    testShortArrayNonFiniteAndOutOfBoundsFallbackOrRemove();
    testAnchorToleranceExceededFallsBackToAnchor();
    testValidAnchoredPlayerIndexesNormallyIntoGrid();
    testDeterministicFuzzMatrix();
    System.out.println("PASS: L057_PeerIndexNullRegressionTest (N02 + race + bounds + fuzz)");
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
      SessionManager manager, int charId, float[] initialPos) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("l057-n02-" + charId, channel, Stage.GAME);
    session.characterId(charId);
    session.playerSerial(6000 + charId);
    session.identityFrameSent(true);
    session.villageEntry(true);
    session.currentStage(STAGE);
    session.combatSector("Plaza");
    session.scenePosition(initialPos);
    session.sceneDirection(new float[] {0f, 0f, 1f});
    manager.add(session);
    return session;
  }

  private static boolean isBroadcastable(Session session) {
    return session != null
        && session.stage() == Stage.GAME
        && session.identityFrameSent()
        && session.characterId() > 0
        && session.playerSerial() != 0
        && session.currentStage() != null
        && !session.currentStage().isBlank()
        && session.channel().isActive();
  }

  private static boolean guardedIndexCandidateIntoGrid(
      SpatialAoiGrid<Session> grid,
      Session session,
      float[] candidatePos,
      float[] lastAcceptedPos,
      float maxDelta) {
    if (session == null) {
      return false;
    }
    float[] pos =
        L057_PeerIndexSafetyGuard.resolveIndexablePosition(candidatePos, lastAcceptedPos, maxDelta);
    if (pos == null || !isBroadcastable(session)) {
      grid.remove(session);
      return false;
    }
    grid.put(
        session,
        session.currentStage(),
        ROOM_KEY,
        pos[0] / UNITS_PER_METRE,
        pos[2] / UNITS_PER_METRE);
    return true;
  }

  private static boolean guardedIndexIntoGrid(
      SpatialAoiGrid<Session> grid, Session session, float[] lastAcceptedPos, float maxDelta) {
    if (session == null) {
      return false;
    }
    return guardedIndexCandidateIntoGrid(
        grid, session, session.scenePosition(), lastAcceptedPos, maxDelta);
  }

  private static void cleanup(List<Session> sessions) {
    for (Session session : sessions) {
      ((EmbeddedChannel) session.channel()).finishAndReleaseAll();
    }
  }

  /**
   * N02 基线复现：未接线前 canBroadcast(session)==true 且 scenePosition==null 时，
   * VillagePositionStream.changed(session) 在 indexMovementPeer 裸读 pos[0] 触发 NullPointerException。
   */
  private static void testBaselineN02ReproducesNpeOnUnpatchedStream() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    VillagePositionStream stream = new VillagePositionStream(sm, (peer, pkt) -> {}, clock::get, 10.0);
    List<Session> created = new ArrayList<>();
    try {
      Session session = makeBroadcastableSession(sm, 201, null);
      created.add(session);
      check(isBroadcastable(session), "N02 基线会话必须满足 canBroadcast(session)==true");
      check(session.scenePosition() == null, "N02 基线会话 scenePosition 必须为 null");

      boolean npeCaught = false;
      try {
        stream.changed(session);
      } catch (NullPointerException expected) {
        npeCaught = true;
      }
      check(npeCaught, "未接线基线应复现 N02 NullPointerException");
    } finally {
      cleanup(created);
    }
  }

  /**
   * 瞬态竞态：刚设置 identityFrameSent(true) 但 scenePosition 仍为 null 且尚无锚点时，
   * 胶囊应 0 NPE 返回 null，安全跳过入网并保留合法活跃连接。
   */
  private static void testNullAndTransientIdentityRaceSafelySkippedWithoutDroppingSession() {
    SessionManager sm = new SessionManager();
    SpatialAoiGrid<Session> grid = new SpatialAoiGrid<>(16.0);
    List<Session> created = new ArrayList<>();
    try {
      Session session = makeBroadcastableSession(sm, 202, null);
      created.add(session);
      check(isBroadcastable(session), "瞬态竞态会话满足 canBroadcast==true");

      float[] resolved =
          L057_PeerIndexSafetyGuard.resolveIndexablePosition(
              session.scenePosition(), null, MAX_ANCHOR_DELTA);
      check(resolved == null, "null 坐标且无锚点时必须返回 null");

      boolean indexed = guardedIndexIntoGrid(grid, session, null, MAX_ANCHOR_DELTA);
      check(!indexed && !grid.contains(session), "null 坐标且无锚点时不得入网");
      check(session.channel().isActive(), "瞬态 null 坐标跳过入网不得关闭合法连接");
      check(sm.get(session.id()) == session, "瞬态 null 坐标跳过入网不得移除 SessionManager 中的合法会话");

      // 随后业务线程补全合法 scenePosition，再次索引应无缝入网
      session.scenePosition(new float[] {20f, 0f, 30f});
      boolean promoted = guardedIndexIntoGrid(grid, session, null, MAX_ANCHOR_DELTA);
      check(promoted && grid.contains(session), "补全合法坐标后会话应正常晋升入网");
    } finally {
      cleanup(created);
    }
  }

  /**
   * 跨 EventLoop 线程竞态仿真：写线程先置 identityFrameSent(true) 再延迟发布 scenePosition，
   * 读线程高频索引期间 0 NPE、0 非法入网，且发布后稳定入网。
   */
  private static void testCrossThreadIdentityFrameSentBeforeScenePositionRace() throws Exception {
    SessionManager sm = new SessionManager();
    SpatialAoiGrid<Session> grid = new SpatialAoiGrid<>(16.0);
    List<Session> created = new ArrayList<>();
    try {
      Session session = makeBroadcastableSession(sm, 203, null);
      session.identityFrameSent(false);
      created.add(session);

      CountDownLatch start = new CountDownLatch(1);
      CountDownLatch writerDone = new CountDownLatch(1);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      AtomicInteger skippedCount = new AtomicInteger();

      Thread writer =
          new Thread(
              () -> {
                try {
                  start.await();
                  session.identityFrameSent(true);
                  for (int i = 0; i < 200; i++) {
                    Thread.yield();
                  }
                  session.scenePosition(new float[] {40f, 1f, 50f});
                } catch (Throwable t) {
                  failure.compareAndSet(null, t);
                } finally {
                  writerDone.countDown();
                }
              },
              "l057-race-writer");

      Thread reader =
          new Thread(
              () -> {
                try {
                  start.await();
                  while (writerDone.getCount() > 0) {
                    if (!guardedIndexIntoGrid(grid, session, null, MAX_ANCHOR_DELTA)) {
                      skippedCount.incrementAndGet();
                    }
                  }
                  guardedIndexIntoGrid(grid, session, null, MAX_ANCHOR_DELTA);
                } catch (Throwable t) {
                  failure.compareAndSet(null, t);
                }
              },
              "l057-race-reader");

      writer.start();
      reader.start();
      start.countDown();
      check(writerDone.await(5, TimeUnit.SECONDS), "竞态写线程超时");
      writer.join(5000);
      reader.join(5000);

      check(failure.get() == null, "跨线程竞态不应抛出异常: " + failure.get());
      check(session.channel().isActive(), "跨线程竞态后连接必须保持活跃");
      check(grid.contains(session), "发布合法坐标后玩家必须已成功入网");
      check(skippedCount.get() >= 0, "跳过计数合法");
    } finally {
      cleanup(created);
    }
  }

  /**
   * 覆盖 null、长度不足（0/1/2）、NaN、±Infinity 及超 ±100_000 外部污染坐标：
   * 有合法锚点时回退并保留在网格，无合法锚点时返回 null 并从网格安全移除。
   */
  private static void testShortArrayNonFiniteAndOutOfBoundsFallbackOrRemove() {
    SessionManager sm = new SessionManager();
    SpatialAoiGrid<Session> grid = new SpatialAoiGrid<>(16.0);
    List<Session> created = new ArrayList<>();
    float[] anchor = new float[] {10f, 2f, 15f};
    float[][] malformedInputs =
        new float[][] {
          null,
          new float[0],
          new float[] {1f},
          new float[] {1f, 2f},
          new float[] {Float.NaN, 0f, 0f},
          new float[] {0f, Float.NaN, 0f},
          new float[] {0f, 0f, Float.NaN},
          new float[] {Float.POSITIVE_INFINITY, 0f, 0f},
          new float[] {0f, Float.NEGATIVE_INFINITY, 0f},
          new float[] {100_001f, 0f, 0f},
          new float[] {0f, -100_001f, 0f},
          new float[] {0f, 0f, 1e30f},
          new float[] {-1e30f, 0f, -1e30f}
        };

    try {
      Session session = makeBroadcastableSession(sm, 204, anchor.clone());
      created.add(session);
      check(guardedIndexIntoGrid(grid, session, anchor, MAX_ANCHOR_DELTA), "初始合法锚点入网失败");

      for (float[] bad : malformedInputs) {
        float[] withAnchor =
            L057_PeerIndexSafetyGuard.resolveIndexablePosition(bad, anchor, MAX_ANCHOR_DELTA);
        assertCoords(withAnchor, 10f, 2f, 15f, "非法输入有锚点应回退至 lastAcceptedPos");
        check(withAnchor != anchor, "回退结果必须为防御性拷贝");

        float[] withoutAnchor =
            L057_PeerIndexSafetyGuard.resolveIndexablePosition(bad, null, MAX_ANCHOR_DELTA);
        check(withoutAnchor == null, "非法输入无锚点应返回 null");

        check(
            guardedIndexCandidateIntoGrid(grid, session, bad, anchor, MAX_ANCHOR_DELTA),
            "有锚点回退应保留在网格");
        check(grid.contains(session), "有锚点回退后网格应包含该会话");
        check(
            !guardedIndexCandidateIntoGrid(grid, session, bad, null, MAX_ANCHOR_DELTA),
            "无锚点非法输入应从网格移除");
        check(!grid.contains(session), "无锚点移除后网格不应再包含该会话");
        check(session.channel().isActive(), "从网格移除不得关闭会话连接");

        if (bad == null) {
          session.scenePosition(null);
          check(guardedIndexIntoGrid(grid, session, anchor, MAX_ANCHOR_DELTA), "会话级 null 有锚点回退应保留在网格");
          check(!guardedIndexIntoGrid(grid, session, null, MAX_ANCHOR_DELTA), "会话级 null 无锚点应从网格移除");
        }
      }

      // 锚点自身也被污染时，不得回退到非法锚点
      float[] corruptedAnchor = new float[] {Float.NaN, 0f, 0f};
      check(
          L057_PeerIndexSafetyGuard.resolveIndexablePosition(null, corruptedAnchor, MAX_ANCHOR_DELTA)
              == null,
          "候选与锚点同时非法时应返回 null");
      float[] validCandidate = new float[] {12f, 0f, 18f};
      assertCoords(
          L057_PeerIndexSafetyGuard.resolveIndexablePosition(
              validCandidate, corruptedAnchor, MAX_ANCHOR_DELTA),
          12f,
          0f,
          18f,
          "锚点非法但候选合法时应采纳合法候选");
    } finally {
      cleanup(created);
    }
  }

  /**
   * 覆盖外部污染的合法范围内超距瞬移坐标与非法容差参数。
   */
  private static void testAnchorToleranceExceededFallsBackToAnchor() {
    float[] anchor = new float[] {10f, 0f, 10f};

    float[] teleportPolluted = new float[] {50_000f, 0f, 50_000f};
    assertCoords(
        L057_PeerIndexSafetyGuard.resolveIndexablePosition(
            teleportPolluted, anchor, MAX_ANCHOR_DELTA),
        10f,
        0f,
        10f,
        "超容差瞬移坐标必须回退至锚点");

    float[] justOutside = new float[] {10f + MAX_ANCHOR_DELTA + 0.1f, 0f, 10f};
    assertCoords(
        L057_PeerIndexSafetyGuard.resolveIndexablePosition(justOutside, anchor, MAX_ANCHOR_DELTA),
        10f,
        0f,
        10f,
        "刚超出容差边界必须回退至锚点");

    float[] exactBoundary = new float[] {10f + MAX_ANCHOR_DELTA, 0f, 10f};
    assertCoords(
        L057_PeerIndexSafetyGuard.resolveIndexablePosition(exactBoundary, anchor, MAX_ANCHOR_DELTA),
        10f + MAX_ANCHOR_DELTA,
        0f,
        10f,
        "恰好位于容差边界的合法坐标应放行");

    float[] smallMove = new float[] {12f, 0f, 10f};
    assertCoords(
        L057_PeerIndexSafetyGuard.resolveIndexablePosition(smallMove, anchor, -1f),
        10f,
        0f,
        10f,
        "负数容差须按故障闭合回退至锚点");
    assertCoords(
        L057_PeerIndexSafetyGuard.resolveIndexablePosition(smallMove, anchor, Float.NaN),
        10f,
        0f,
        10f,
        "NaN 容差须按故障闭合回退至锚点");
  }

  /**
   * 阴性回归：合法已锚定玩家在容差内移动，正常入网并可被同场邻居发现。
   */
  private static void testValidAnchoredPlayerIndexesNormallyIntoGrid() {
    SessionManager sm = new SessionManager();
    SpatialAoiGrid<Session> grid = new SpatialAoiGrid<>(16.0);
    List<Session> created = new ArrayList<>();
    try {
      float[] anchorA = new float[] {100f, 0f, 100f};
      float[] moveA = new float[] {115f, 1f, 105f};
      Session playerA = makeBroadcastableSession(sm, 205, moveA);
      Session playerB = makeBroadcastableSession(sm, 206, new float[] {120f, 0f, 108f});
      created.add(playerA);
      created.add(playerB);

      float[] resolvedA =
          L057_PeerIndexSafetyGuard.resolveIndexablePosition(
              playerA.scenePosition(), anchorA, MAX_ANCHOR_DELTA);
      assertCoords(resolvedA, 115f, 1f, 105f, "合法已锚定玩家应返回当前位置");
      check(resolvedA != moveA, "合法返回应为防御性拷贝");

      check(guardedIndexIntoGrid(grid, playerA, anchorA, MAX_ANCHOR_DELTA), "玩家 A 应正常入网");
      check(
          guardedIndexIntoGrid(grid, playerB, new float[] {118f, 0f, 106f}, MAX_ANCHOR_DELTA),
          "玩家 B 应正常入网");
      check(grid.contains(playerA) && grid.contains(playerB), "两位合法玩家均应在网格中");
      check(grid.nearby(playerA).contains(playerB), "同场合法邻近玩家应可互相发现");

      // 精确边界 ±100_000f 无锚点时也应正常放行
      float[] worldEdge = new float[] {100_000f, -100_000f, 100_000f};
      assertCoords(
          L057_PeerIndexSafetyGuard.resolveIndexablePosition(worldEdge, null, MAX_ANCHOR_DELTA),
          100_000f,
          -100_000f,
          100_000f,
          "世界精确边界坐标应放行");
    } finally {
      cleanup(created);
    }
  }

  private static void testDeterministicFuzzMatrix() {
    Random rng = new Random(0x5700_0057L);
    for (int i = 0; i < 500; i++) {
      float[] candidate = randomPoint(rng);
      float[] anchor = randomPoint(rng);
      float delta = randomDelta(rng);

      float[] res = L057_PeerIndexSafetyGuard.resolveIndexablePosition(candidate, anchor, delta);
      if (res != null) {
        check(res.length == 3, "返回值长度必须恒为 3");
        check(L057_PeerIndexSafetyGuard.isValidPoint(res), "非空返回值必须满足 isValidPoint");
      } else {
        check(
            !L057_PeerIndexSafetyGuard.isValidPoint(candidate)
                && !L057_PeerIndexSafetyGuard.isValidPoint(anchor),
            "仅当候选与锚点均非法时才可返回 null");
      }
    }
  }

  private static float[] randomPoint(Random rng) {
    int mode = rng.nextInt(7);
    if (mode == 0) {
      return null;
    }
    if (mode == 1) {
      return new float[rng.nextInt(3)];
    }
    if (mode == 2) {
      return new float[] {Float.NaN, rng.nextFloat() * 100f, 0f};
    }
    if (mode == 3) {
      return new float[] {0f, Float.POSITIVE_INFINITY, 0f};
    }
    if (mode == 4) {
      float big = (rng.nextBoolean() ? 1f : -1f) * (100_001f + rng.nextFloat() * 1_000_000f);
      return new float[] {big, 0f, big};
    }
    float x = (rng.nextFloat() * 2f - 1f) * 500f;
    float y = (rng.nextFloat() * 2f - 1f) * 100f;
    float z = (rng.nextFloat() * 2f - 1f) * 500f;
    return new float[] {x, y, z};
  }

  private static float randomDelta(Random rng) {
    int mode = rng.nextInt(5);
    if (mode == 0) {
      return -10f;
    }
    if (mode == 1) {
      return Float.NaN;
    }
    if (mode == 2) {
      return 0f;
    }
    return rng.nextFloat() * 300f;
  }
}
