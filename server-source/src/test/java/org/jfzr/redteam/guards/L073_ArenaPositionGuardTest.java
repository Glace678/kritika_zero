// 【模块职责】单元测试 L073_ArenaPositionGuard 的有限性预检、AABB 边界值、回滚联动与零异常不变量。
// 【上游入口与下游输出】独立 main 入口直接驱动 L073_ArenaPositionGuard 各静态方法，通过断言验证全部放行与拒绝路径。
// 【线程模型与不变量】单线程确定性执行，无外部数据库或网络依赖，确保任意非法输入 0 异常抛出。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整默认擂台包围盒或新增拒绝枚举时同步补齐本单测边界用例。

package org.jfzr.redteam.guards;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.Arrays;
import org.jfzr.redteam.guards.L073_ArenaPositionGuard.ArenaBounds;
import org.jfzr.redteam.guards.L073_ArenaPositionGuard.Decision;
import org.jfzr.redteam.guards.L073_ArenaPositionGuard.RejectReason;
import org.jfzr.redteam.guards.L073_ArenaPositionGuard.SyncEvaluation;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L073_ArenaPositionGuardTest {
  private static int checks;

  private static void check(boolean cond, String msg) {
    checks++;
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static Session makeArenaSession(float x, float y, float z) {
    Session session = new Session("guard-test", new EmbeddedChannel(), Stage.GAME);
    session.characterId(1001);
    session.playerSerial(5001);
    session.villageEntry(false);
    session.currentStage("Arena01");
    session.combatSector("Sector_01");
    session.identityFrameSent(true);
    session.scenePosition(new float[] {x, y, z});
    return session;
  }

  private static void testFiniteChecks() {
    check(L073_ArenaPositionGuard.isFinitePosition(0f, 0f, 0f), "原点应为有限坐标");
    check(L073_ArenaPositionGuard.isFinitePosition(-0.0f, 12.5f, -34.25f), "负零与常规浮点应为有限坐标");
    check(
        L073_ArenaPositionGuard.isFinitePosition(Float.MAX_VALUE, -Float.MAX_VALUE, Float.MIN_VALUE),
        "有限极值应通过有限性预检");
    check(!L073_ArenaPositionGuard.isFinitePosition(Float.NaN, 0f, 0f), "X=NaN 必须被拦截");
    check(!L073_ArenaPositionGuard.isFinitePosition(0f, Float.NaN, 0f), "Y=NaN 必须被拦截");
    check(!L073_ArenaPositionGuard.isFinitePosition(0f, 0f, Float.NaN), "Z=NaN 必须被拦截");
    check(
        !L073_ArenaPositionGuard.isFinitePosition(Float.intBitsToFloat(0x7fc01234), 0f, 0f),
        "非标准位模式 NaN 必须被拦截");
    check(!L073_ArenaPositionGuard.isFinitePosition(Float.POSITIVE_INFINITY, 0f, 0f), "+Inf 必须被拦截");
    check(!L073_ArenaPositionGuard.isFinitePosition(0f, Float.NEGATIVE_INFINITY, 0f), "-Inf 必须被拦截");
    check(!L073_ArenaPositionGuard.isFinitePosition(null), "null 数组应返回 false");
    check(!L073_ArenaPositionGuard.isFinitePosition(new float[] {1f, 2f}), "短数组应返回 false");
    check(L073_ArenaPositionGuard.isFinitePosition(new float[] {1f, 2f, 3f}), "三维合法数组应返回 true");
  }

  private static void testArenaBoundsAndConfig() {
    ArenaBounds b = L073_ArenaPositionGuard.DEFAULT_PVP_ARENA_BOUNDS;
    check(b.contains(b.minX(), b.minY(), b.minZ()), "AABB 最小角点应为闭区间内");
    check(b.contains(b.maxX(), b.maxY(), b.maxZ()), "AABB 最大角点应为闭区间内");
    check(!b.contains(Math.nextDown(b.minX()), 0f, 0f), "小于 minX 一个 ulp 应越界");
    check(!b.contains(Math.nextUp(b.maxX()), 0f, 0f), "大于 maxX 一个 ulp 应越界");
    check(!b.contains(0f, Math.nextDown(b.minY()), 0f), "小于 minY 一个 ulp 应越界");
    check(!b.contains(0f, Math.nextUp(b.maxY()), 0f), "大于 maxY 一个 ulp 应越界");
    check(!b.contains(0f, 0f, Math.nextDown(b.minZ())), "小于 minZ 一个 ulp 应越界");
    check(!b.contains(0f, 0f, Math.nextUp(b.maxZ())), "大于 maxZ 一个 ulp 应越界");
    check(!b.contains(Float.NaN, 0f, 0f), "NaN 坐标不得被 contains 接受");

    check(
        L073_ArenaPositionGuard.boundsForStage("Arena01").equals(b),
        "Arena01 应映射到默认 PVP 擂台包围盒");
    check(
        L073_ArenaPositionGuard.boundsForStage("duel_compact")
            .equals(L073_ArenaPositionGuard.COMPACT_DUEL_ARENA_BOUNDS),
        "duel_compact 应映射到紧凑擂台配置");
    check(
        L073_ArenaPositionGuard.boundsForStage("Unknown_Stage_999").equals(b),
        "未知地图应安全回退默认包围盒");
    check(L073_ArenaPositionGuard.boundsForStage(null).equals(b), "null 地图名应安全回退默认包围盒");

    boolean threwInverted = false;
    try {
      new ArenaBounds(10f, -10f, 0f, 10f, 0f, 10f);
    } catch (IllegalArgumentException expected) {
      threwInverted = true;
    }
    check(threwInverted, "min > max 构造 ArenaBounds 应拒绝");

    boolean threwNanBounds = false;
    try {
      new ArenaBounds(Float.NaN, 10f, 0f, 10f, 0f, 10f);
    } catch (IllegalArgumentException expected) {
      threwNanBounds = true;
    }
    check(threwNanBounds, "非有限边界构造 ArenaBounds 应拒绝");

    float[] clamped = b.clamp(1.0e9f, -99999.0f, Float.NaN);
    check(
        clamped[0] == b.maxX() && clamped[1] == b.minY() && Float.isFinite(clamped[2]),
        "clamp 应将越界钳位并将 NaN 回退为有限中点");
  }

  private static void testValidateArenaPositionSync() {
    ArenaBounds b = L073_ArenaPositionGuard.DEFAULT_PVP_ARENA_BOUNDS;
    check(
        L073_ArenaPositionGuard.validateArenaPositionSync(1, 120f, 15f, -80f, b)
            == Decision.ACCEPT,
        "uplinkResult>0 且盒内有限坐标应放行");
    check(
        L073_ArenaPositionGuard.validateArenaPositionSync(0, 120f, 15f, -80f, b)
            == Decision.REJECT_ROLLBACK,
        "uplinkResult==0 时即便坐标在盒内也必须返回 REJECT_ROLLBACK");
    check(
        L073_ArenaPositionGuard.validateArenaPositionSync(-1, 0f, 0f, 0f, b)
            == Decision.REJECT_ROLLBACK,
        "负数 uplinkResult 必须返回 REJECT_ROLLBACK");
    check(
        L073_ArenaPositionGuard.validateArenaPositionSync(1, 1.0e9f, -99999.0f, 1.0e9f, b)
            == Decision.REJECT_ROLLBACK,
        "P3 1e9/-99999 越界瞬移坐标必须返回 REJECT_ROLLBACK");
    check(
        L073_ArenaPositionGuard.validateArenaPositionSync(1, Float.NaN, 0f, 0f, b)
            == Decision.REJECT_ROLLBACK,
        "NaN 坐标必须返回 REJECT_ROLLBACK 且不抛异常");
    check(
        L073_ArenaPositionGuard.validateArenaPositionSync(
                1, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 0f, null)
            == Decision.REJECT_ROLLBACK,
        "bounds 为 null 且含 Infinity 时应优雅返回 REJECT_ROLLBACK");
  }

  private static void testApplyGuardedPositionSyncZeroException() {
    ArenaBounds b = L073_ArenaPositionGuard.DEFAULT_PVP_ARENA_BOUNDS;
    Session session = makeArenaSession(45.0f, 0.0f, -30.0f);

    SyncEvaluation oobEval =
        L073_ArenaPositionGuard.applyGuardedPositionSync(
            session, 0, new float[] {1.0e9f, -99999.0f, 1.0e9f}, 100L, b);
    check(!oobEval.accepted(), "越界与回滚帧必须被拒绝");
    check(oobEval.reason() == RejectReason.UPLINK_REJECTED, "uplinkResult==0 应归因为 UPLINK_REJECTED");
    check(
        Arrays.equals(new float[] {45.0f, 0.0f, -30.0f}, oobEval.safePosition()),
        "回滚坐标必须保持上一次合法坐标");
    check(
        Arrays.equals(new float[] {45.0f, 0.0f, -30.0f}, session.scenePosition()),
        "拒绝后 session.scenePosition 不得被覆盖");

    SyncEvaluation nanEval =
        L073_ArenaPositionGuard.applyGuardedPositionSync(
            session, 1, new float[] {Float.NaN, 0.0f, Float.POSITIVE_INFINITY}, 101L, b);
    check(!nanEval.accepted(), "NaN/Infinity 帧必须被拒绝且 0 异常");
    check(
        nanEval.reason() == RejectReason.NON_FINITE_COORDINATE,
        "非有限坐标应归因为 NON_FINITE_COORDINATE");
    check(
        Arrays.equals(new float[] {45.0f, 0.0f, -30.0f}, session.scenePosition()),
        "NaN 攻击后 session.scenePosition 必须保持不变");

    SyncEvaluation nullEval =
        L073_ArenaPositionGuard.applyGuardedPositionSync(session, 1, null, 102L, b);
    check(
        !nullEval.accepted() && nullEval.reason() == RejectReason.NULL_OR_INVALID_ARRAY,
        "空坐标数组应优雅拒绝且 0 异常");

    SyncEvaluation validEval =
        L073_ArenaPositionGuard.applyGuardedPositionSync(
            session, 1, new float[] {80.0f, 25.0f, -10.0f}, 103L, b);
    check(validEval.accepted() && validEval.reason() == RejectReason.NONE, "合法擂台移动应放行");
    check(
        Arrays.equals(new float[] {80.0f, 25.0f, -10.0f}, session.scenePosition()),
        "放行后 session.scenePosition 应更新为新坐标");
  }

  public static void main(String[] args) {
    testFiniteChecks();
    testArenaBoundsAndConfig();
    testValidateArenaPositionSync();
    testApplyGuardedPositionSyncZeroException();
    System.out.println("L073_ArenaPositionGuardTest PASS (" + checks + " checks)");
  }
}
