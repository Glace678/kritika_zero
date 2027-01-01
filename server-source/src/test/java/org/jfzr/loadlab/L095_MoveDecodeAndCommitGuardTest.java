// 【模块职责】验证 L095 移动包一次解码与校验后原子提交防御胶囊的合法单次解码、超速零污染、非有限坐标拦截与连续位移边界。
// 【上游入口与下游输出】直接构造原生移动包并驱动 L095_MoveDecodeAndCommitGuard，断言解码次数、锚点快照与 AOI 广播计数。
// 【线程模型与不变量】单线程确定性纳秒时钟驱动；任何被拒帧必须保持 scenePosition 锚点纹丝不动且 AOI 通知计数 = 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整移动速率或坐标上限时同步核对本单测的合法与越界边界断言。

package org.jfzr.loadlab;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L095_MoveDecodeAndCommitGuard;
import org.jfzr.redteam.guards.L095_MoveDecodeAndCommitGuard.CommitResult;
import org.jfzr.redteam.guards.L095_MoveDecodeAndCommitGuard.DecodedMove;
import org.jfzr.redteam.guards.L095_MoveDecodeAndCommitGuard.MotionLimits;
import org.jfzr.redteam.guards.L095_MoveDecodeAndCommitGuard.Status;

public final class L095_MoveDecodeAndCommitGuardTest {
  private static final int PLAYER_SERIAL = 1001;
  private static final long BASE_NANOS = 1_000_000_000L;
  private static final long STEP_10HZ_NANOS = 100_000_000L;

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static boolean approxEqual(float[] a, float x, float y, float z) {
    return a != null
        && a.length == 3
        && Math.abs(a[0] - x) < 1e-4f
        && Math.abs(a[1] - y) < 1e-4f
        && Math.abs(a[2] - z) < 1e-4f;
  }

  private static void testValidMovementSingleDecodeAndAtomicCommit() {
    var guard = new L095_MoveDecodeAndCommitGuard(MotionLimits.defaults());
    guard.seedAnchor(new float[] {100f, 0f, 100f}, BASE_NANOS);

    AtomicInteger decodeCount = new AtomicInteger(0);
    AtomicInteger aoiNotifyCount = new AtomicInteger(0);
    AtomicReference<float[]> scenePosition = new AtomicReference<>(new float[] {100f, 0f, 100f});

    Packet posPkt = VillagePositionStream.encodePositionSync(
        PLAYER_SERIAL, new float[] {110f, 0f, 100f}, 100);
    CommitResult posRes = guard.validateAndCommit(
        posPkt,
        PLAYER_SERIAL,
        BASE_NANOS + STEP_10HZ_NANOS,
        pkt -> {
          decodeCount.incrementAndGet();
          return L095_MoveDecodeAndCommitGuard.decodeOnce(pkt);
        },
        move -> scenePosition.set(move.positionVector()),
        move -> aoiNotifyCount.incrementAndGet());

    check(posRes.accepted(), "valid 0xA8B2 move must be accepted");
    check(decodeCount.get() == 1, "valid 0xA8B2 frame must decode exactly once");
    check(aoiNotifyCount.get() == 1, "valid 0xA8B2 frame must trigger AOI notify once");
    check(approxEqual(scenePosition.get(), 110f, 0f, 100f), "scenePosition updated to (110, 0, 100)");
    check(approxEqual(guard.lastAcceptedAnchor(), 110f, 0f, 100f), "guard anchor updated");

    Packet dirPkt = VillagePositionStream.encodeDirectionSync(
        PLAYER_SERIAL, new float[] {115f, 0f, 105f}, (short) 1, (short) 0, (short) 1, (short) 0);
    CommitResult dirRes = guard.validateAndCommit(
        dirPkt,
        PLAYER_SERIAL,
        BASE_NANOS + 2 * STEP_10HZ_NANOS,
        pkt -> {
          decodeCount.incrementAndGet();
          return L095_MoveDecodeAndCommitGuard.decodeOnce(pkt);
        },
        move -> scenePosition.set(move.positionVector()),
        move -> aoiNotifyCount.incrementAndGet());

    check(dirRes.accepted(), "valid 0x1379 move must be accepted");
    check(decodeCount.get() == 2, "0x1379 frame must decode exactly once (total 2)");
    check(aoiNotifyCount.get() == 2, "AOI notify count must be 2");
    check(approxEqual(scenePosition.get(), 115f, 0f, 105f), "scenePosition updated after 0x1379");

    var action = new VillagePositionStream.ActionSync(
        PLAYER_SERIAL, 7, 999, Map.of("skill", "dash"),
        120f, 0f, 105f, (short) 1, (short) 0, (short) 1, (short) 0,
        200, 42, 6, 50, false);
    Packet actPkt = VillagePositionStream.encodeActionSync(PLAYER_SERIAL, action);
    CommitResult actRes = guard.validateAndCommit(
        actPkt,
        PLAYER_SERIAL,
        BASE_NANOS + 3 * STEP_10HZ_NANOS,
        pkt -> {
          decodeCount.incrementAndGet();
          return L095_MoveDecodeAndCommitGuard.decodeOnce(pkt);
        },
        move -> scenePosition.set(move.positionVector()),
        move -> aoiNotifyCount.incrementAndGet());

    check(actRes.accepted(), "valid 0x66DC action move must be accepted");
    check(decodeCount.get() == 3, "0x66DC frame must decode exactly once (total 3)");
    check(aoiNotifyCount.get() == 3, "AOI notify count must be 3");
    check(approxEqual(scenePosition.get(), 120f, 0f, 105f), "scenePosition updated after 0x66DC");
  }

  private static void testTeleportAndOverspeedZeroPollution() {
    var guard = new L095_MoveDecodeAndCommitGuard(MotionLimits.defaults());
    float[] spawnAnchor = new float[] {250f, 0f, 300f};
    guard.seedAnchor(spawnAnchor, BASE_NANOS);

    AtomicInteger commitCount = new AtomicInteger(0);
    AtomicInteger aoiNotifyCount = new AtomicInteger(0);
    AtomicReference<float[]> scenePosition = new AtomicReference<>(spawnAnchor.clone());

    // 500 metres teleport (5000 scene units) in 0.1s far exceeds burst (15m) + 35m/s * 0.1s = 18.5m
    Packet teleportPkt = VillagePositionStream.encodePositionSync(
        PLAYER_SERIAL, new float[] {5250f, 0f, 300f}, 100);
    CommitResult res = guard.validateAndCommit(
        teleportPkt,
        PLAYER_SERIAL,
        BASE_NANOS + STEP_10HZ_NANOS,
        move -> {
          commitCount.incrementAndGet();
          scenePosition.set(move.positionVector());
        },
        move -> aoiNotifyCount.incrementAndGet());

    check(!res.accepted(), "teleport frame must be rejected");
    check(res.status() == Status.REJECTED_SPEED_EXCEEDED, "status must be REJECTED_SPEED_EXCEEDED");
    check(commitCount.get() == 0, "anchor commit callback must NOT fire on rejected teleport");
    check(aoiNotifyCount.get() == 0, "AOI notify count must remain 0 on rejected teleport");
    check(approxEqual(scenePosition.get(), 250f, 0f, 300f), "scenePosition must remain untouched");
    check(approxEqual(res.preservedAnchorCopy(), 250f, 0f, 300f), "preservedAnchor must match spawn");

    // Verify vertical climb hack (> 6m burst + 12m/s * 0.1s = 7.2m -> 200 units = 20m) is also rejected
    Packet flyHackPkt = VillagePositionStream.encodePositionSync(
        PLAYER_SERIAL, new float[] {250f, 200f, 300f}, 200);
    CommitResult flyRes = guard.validateAndCommit(
        flyHackPkt,
        PLAYER_SERIAL,
        BASE_NANOS + 2 * STEP_10HZ_NANOS,
        move -> {
          commitCount.incrementAndGet();
          scenePosition.set(move.positionVector());
        },
        move -> aoiNotifyCount.incrementAndGet());

    check(!flyRes.accepted() && flyRes.status() == Status.REJECTED_SPEED_EXCEEDED,
        "vertical fly hack must be rejected");
    check(commitCount.get() == 0 && aoiNotifyCount.get() == 0, "zero side effects on fly hack");
    check(approxEqual(guard.lastAcceptedAnchor(), 250f, 0f, 300f), "anchor still unpolluted");

    // Subsequent legitimate move from the preserved anchor must succeed
    Packet legalMove = VillagePositionStream.encodePositionSync(
        PLAYER_SERIAL, new float[] {265f, 0f, 300f}, 300);
    CommitResult okRes = guard.validateAndCommit(
        legalMove,
        PLAYER_SERIAL,
        BASE_NANOS + 3 * STEP_10HZ_NANOS,
        move -> {
          commitCount.incrementAndGet();
          scenePosition.set(move.positionVector());
        },
        move -> aoiNotifyCount.incrementAndGet());

    check(okRes.accepted(), "legal move after rejected hack must succeed");
    check(commitCount.get() == 1 && aoiNotifyCount.get() == 1, "exactly one commit and notify");
    check(approxEqual(scenePosition.get(), 265f, 0f, 300f), "anchor advances cleanly from spawn");
  }

  private static void testNonFiniteAndOutOfBoundsInterception() {
    var guard = new L095_MoveDecodeAndCommitGuard(MotionLimits.defaults());
    float[] anchor = new float[] {50f, 5f, 50f};
    guard.seedAnchor(anchor, BASE_NANOS);

    AtomicInteger commitCount = new AtomicInteger(0);
    AtomicInteger aoiNotifyCount = new AtomicInteger(0);

    // 1. Wire-encoded NaN packet rejected during single-pass decode
    PacketWriter nanWriter = new PacketWriter();
    nanWriter
        .u32(PLAYER_SERIAL)
        .u32(Float.floatToRawIntBits(Float.NaN) & 0xFFFFFFFFL)
        .f32(0f)
        .f32(50f)
        .u32(100);
    Packet nanWirePkt = new Packet(VillagePositionStream.OP_POSITION_SYNC, nanWriter.toByteArray());
    CommitResult wireRes = guard.validateAndCommit(
        nanWirePkt, PLAYER_SERIAL, BASE_NANOS + STEP_10HZ_NANOS,
        m -> commitCount.incrementAndGet(),
        m -> aoiNotifyCount.incrementAndGet());
    check(!wireRes.accepted() && wireRes.status() == Status.REJECTED_DECODE_ERROR,
        "wire NaN packet must be rejected at decode");

    // 2. Direct DecodedMove with NaN, +Infinity, -Infinity
    float[][] badPoints = new float[][] {
        {Float.NaN, 0f, 0f},
        {0f, Float.POSITIVE_INFINITY, 0f},
        {0f, 0f, Float.NEGATIVE_INFINITY}
    };
    for (int i = 0; i < badPoints.length; i++) {
      float[] pt = badPoints[i];
      DecodedMove badMove = DecodedMove.ofPosition(PLAYER_SERIAL, pt[0], pt[1], pt[2], 200 + i);
      CommitResult res = guard.validateAndCommitDecoded(
          badMove, PLAYER_SERIAL, BASE_NANOS + (2L + i) * STEP_10HZ_NANOS,
          m -> commitCount.incrementAndGet(),
          m -> aoiNotifyCount.incrementAndGet());
      check(!res.accepted() && res.status() == Status.REJECTED_NON_FINITE,
          "non-finite DecodedMove must be rejected with REJECTED_NON_FINITE");
    }

    // 3. Out-of-bounds world coordinate (> 100_000 scene units)
    DecodedMove oobMove = DecodedMove.ofPosition(PLAYER_SERIAL, 150_000f, 0f, 50f, 300);
    CommitResult oobRes = guard.validateAndCommitDecoded(
        oobMove, PLAYER_SERIAL, BASE_NANOS + 6 * STEP_10HZ_NANOS,
        m -> commitCount.incrementAndGet(),
        m -> aoiNotifyCount.incrementAndGet());
    check(!oobRes.accepted() && oobRes.status() == Status.REJECTED_OUT_OF_BOUNDS,
        "out-of-bounds coordinates must be rejected with REJECTED_OUT_OF_BOUNDS");

    // 4. Serial mismatch
    DecodedMove spoofedMove = DecodedMove.ofPosition(PLAYER_SERIAL + 99, 55f, 5f, 50f, 400);
    CommitResult spoofRes = guard.validateAndCommitDecoded(
        spoofedMove, PLAYER_SERIAL, BASE_NANOS + 7 * STEP_10HZ_NANOS,
        m -> commitCount.incrementAndGet(),
        m -> aoiNotifyCount.incrementAndGet());
    check(!spoofRes.accepted() && spoofRes.status() == Status.REJECTED_SERIAL_MISMATCH,
        "spoofed actor serial must be rejected");

    check(commitCount.get() == 0, "zero commits across all invalid frames");
    check(aoiNotifyCount.get() == 0, "zero AOI notifications across all invalid frames");
    check(approxEqual(guard.lastAcceptedAnchor(), 50f, 5f, 50f), "anchor completely unpolluted");
  }

  private static void testLegitimateContinuous10HzMovementBoundary() {
    var guard = new L095_MoveDecodeAndCommitGuard(MotionLimits.defaults());
    guard.seedAnchor(new float[] {0f, 0f, 0f}, BASE_NANOS);

    AtomicInteger decodeCount = new AtomicInteger(0);
    AtomicInteger aoiNotifyCount = new AtomicInteger(0);
    AtomicReference<float[]> scenePosition = new AtomicReference<>(new float[] {0f, 0f, 0f});

    // 20 frames at 10Hz, moving 3.0 metres (30 scene units) per frame = 30 m/s (< 35 m/s limit)
    for (int step = 1; step <= 20; step++) {
      float nextX = step * 30f;
      long nowNanos = BASE_NANOS + step * STEP_10HZ_NANOS;
      Packet pkt = VillagePositionStream.encodePositionSync(
          PLAYER_SERIAL, new float[] {nextX, 0f, 0f}, step * 100);
      CommitResult res = guard.validateAndCommit(
          pkt,
          PLAYER_SERIAL,
          nowNanos,
          p -> {
            decodeCount.incrementAndGet();
            return L095_MoveDecodeAndCommitGuard.decodeOnce(p);
          },
          m -> scenePosition.set(m.positionVector()),
          m -> aoiNotifyCount.incrementAndGet());
      check(res.accepted(), "10Hz continuous frame #" + step + " must be accepted");
    }

    check(decodeCount.get() == 20, "20 frames must decode exactly 20 times (1x each)");
    check(aoiNotifyCount.get() == 20, "20 frames must trigger 20 AOI notifications");
    check(approxEqual(scenePosition.get(), 600f, 0f, 0f), "final position must reach (600, 0, 0)");

    // Regressed client timestamp must be rejected without mutating anchor
    Packet regressedPkt = VillagePositionStream.encodePositionSync(
        PLAYER_SERIAL, new float[] {610f, 0f, 0f}, 1900);
    CommitResult regRes = guard.validateAndCommit(
        regressedPkt,
        PLAYER_SERIAL,
        BASE_NANOS + 21 * STEP_10HZ_NANOS,
        m -> scenePosition.set(m.positionVector()),
        m -> aoiNotifyCount.incrementAndGet());
    check(!regRes.accepted() && regRes.status() == Status.REJECTED_TIMESTAMP_REGRESSION,
        "regressed timestamp must be rejected");
    check(aoiNotifyCount.get() == 20, "AOI notify count unchanged on timestamp regression");
    check(approxEqual(scenePosition.get(), 600f, 0f, 0f), "anchor unchanged on timestamp regression");
  }

  public static void main(String[] args) {
    testValidMovementSingleDecodeAndAtomicCommit();
    testTeleportAndOverspeedZeroPollution();
    testNonFiniteAndOutOfBoundsInterception();
    testLegitimateContinuous10HzMovementBoundary();
    System.out.println("L095_MoveDecodeAndCommitGuardTest OK (4/4 scenarios passed)");
  }
}
