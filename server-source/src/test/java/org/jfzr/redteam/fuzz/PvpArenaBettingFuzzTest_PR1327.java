// 【模块职责】复现 P3 实弹越界覆写与 NaN 异常漏洞，并对 L073_ArenaPositionGuard 执行高强度边界 Fuzz 与合法擂台位移回归。
// 【上游入口与下游输出】构造双人共享 StageRoom 的 PVP 擂台会话与真实 VillagePositionStream，验证未接线漏洞基线与守卫拦截效果。
// 【线程模型与不变量】单线程确定性随机种子（SplittableRandom）驱动 12,000+ 次 Fuzz，断言 0 未捕获异常与 100% 合法位移放行。
// 【安全修改指南（供人类与轻量 AI 阅读）】次日完成 GameHandler 与 P12CombatReports 单行接线后，保留 P3 守卫断言并更新基线对照用例。

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.handler.GameHandler;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.redteam.guards.L073_ArenaPositionGuard;
import org.jfzr.redteam.guards.L073_ArenaPositionGuard.ArenaBounds;
import org.jfzr.redteam.guards.L073_ArenaPositionGuard.Decision;
import org.jfzr.redteam.guards.L073_ArenaPositionGuard.SyncEvaluation;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class PvpArenaBettingFuzzTest_PR1327 {
  private static final long FUZZ_SEED = 0x1073_2026L;
  private static final int FUZZ_ITERATIONS = 12_000;
  private static int checks;

  private static void check(boolean cond, String msg) {
    checks++;
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static Session makeArenaFighter(
      SessionManager sm, int charId, float x, float y, float z) {
    Session s = new Session("pvp-" + charId, new EmbeddedChannel(), Stage.GAME);
    s.characterId(charId);
    s.playerSerial(2000 + charId);
    s.villageEntry(false);
    s.currentStage("Arena01");
    s.combatSector("Arena_Sector_01");
    s.identityFrameSent(true);
    s.sceneIdentity(
        new RoleBusinessFrames.Scene(
            2000 + charId, 1, 1, "Arena01", x, y, z, 0f, 0f, 1f, 1f, 1f, 1f, charId, false, false));
    s.scenePosition(new float[] {x, y, z});
    sm.add(s);
    return s;
  }

  private static void shareStageRoom(Session host, Session guest) throws Exception {
    Field actorsField = Session.class.getDeclaredField("actors");
    actorsField.setAccessible(true);
    Object guestActors = actorsField.get(guest);
    Field roomField = guestActors.getClass().getDeclaredField("stageRoom");
    roomField.setAccessible(true);
    roomField.set(guestActors, host.stageRoom());
  }

  /**
   * 实弹复现 P3_OOB_POSITION_OVERWRITE_AND_NAN_THROW 未接线基线：
   * 1) GameHandler 忽略 onMovementUplink 返回 0，仍将坐标覆写为 (1e9, -99999, 1e9)；
   * 2) P12CombatReports.recordVerifiedPositionSync 收到 NaN 坐标抛出未捕获 IllegalArgumentException。
   */
  private static void testP3BaselineReproduction() throws Exception {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    VillagePositionStream stream =
        new VillagePositionStream(
            sm,
            (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
            clock::get,
            10.0);

    Session attacker = makeArenaFighter(sm, 1, 10.0f, 0.0f, 10.0f);
    Session opponent = makeArenaFighter(sm, 2, 20.0f, 0.0f, 10.0f);
    shareStageRoom(attacker, opponent);

    float[] oobAttack = new float[] {1.0e9f, -99999.0f, 1.0e9f};
    Packet oobPkt =
        VillagePositionStream.encodePositionSync(attacker.playerSerial(), oobAttack, 100);
    GameHandler.checkAndDispatchAoiMovement(null, attacker, oobPkt, stream, null);
    float[] poisoned = attacker.scenePosition();
    check(
        poisoned != null && poisoned[0] == 1.0e9f && poisoned[1] == -99999.0f && poisoned[2] == 1.0e9f,
        "基线 7762519c 应复现 P3 越界坐标覆写: " + Arrays.toString(poisoned));

    boolean baselineNanThrew = false;
    try {
      P12CombatReports.recordVerifiedPositionSync(
          attacker, new float[] {Float.NaN, 0.0f, 0.0f}, 101L);
    } catch (IllegalArgumentException ex) {
      baselineNanThrew = ex.getMessage() != null && ex.getMessage().contains("Nonfinite");
    }
    check(baselineNanThrew, "基线 P12CombatReports 收到 NaN 应复现 Nonfinite IllegalArgumentException");
  }

  /** 验证 L073_ArenaPositionGuard 对 P3 越界与 NaN/±Infinity 攻击 100% 优雅拒绝且 0 异常。 */
  private static void testP3GuardMitigation() throws Exception {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    VillagePositionStream stream =
        new VillagePositionStream(
            sm,
            (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
            clock::get,
            10.0);

    Session attacker = makeArenaFighter(sm, 3, 10.0f, 0.0f, 10.0f);
    Session opponent = makeArenaFighter(sm, 4, 20.0f, 0.0f, 10.0f);
    shareStageRoom(attacker, opponent);

    float[] oobAttack = new float[] {1.0e9f, -99999.0f, 1.0e9f};
    Packet oobPkt =
        VillagePositionStream.encodePositionSync(attacker.playerSerial(), oobAttack, 100);
    int uplinkRes = stream.onMovementUplink(attacker, oobPkt);
    check(uplinkRes == 0, "VillagePositionStream 必须拒绝 1e9 瞬移并返回 0");

    ArenaBounds bounds = L073_ArenaPositionGuard.boundsForStage(attacker.currentStage());
    SyncEvaluation guardedOob =
        L073_ArenaPositionGuard.applyGuardedPositionSync(
            attacker, uplinkRes, oobAttack, 100L, bounds);
    check(!guardedOob.accepted(), "L073 守卫必须拒绝 P3 越界攻击帧");
    check(
        Arrays.equals(new float[] {10.0f, 0.0f, 10.0f}, attacker.scenePosition()),
        "守卫拒绝后 attacker 坐标必须保持为 (10, 0, 10)");
    check(
        Arrays.equals(new float[] {10.0f, 0.0f, 10.0f}, guardedOob.safePosition()),
        "守卫应返回安全回滚坐标 (10, 0, 10)");

    float[][] nonFiniteVectors = {
      new float[] {Float.NaN, 0.0f, 0.0f},
      new float[] {0.0f, Float.NaN, 0.0f},
      new float[] {0.0f, 0.0f, Float.POSITIVE_INFINITY},
      new float[] {Float.NEGATIVE_INFINITY, -99999.0f, Float.NaN}
    };
    for (float[] vec : nonFiniteVectors) {
      SyncEvaluation eval =
          L073_ArenaPositionGuard.applyGuardedPositionSync(attacker, 1, vec, 102L, bounds);
      check(!eval.accepted(), "非有限浮点必须 100% 拒绝: " + Arrays.toString(vec));
      check(
          Arrays.equals(new float[] {10.0f, 0.0f, 10.0f}, attacker.scenePosition()),
          "非有限攻击不得破坏会话坐标");
    }
  }

  /** 高强度确定性 Fuzz：覆盖 NaN 位模式、±Infinity、极大值、边界 ±ulp 与 uplinkResult 组合。 */
  private static void testDeterministicFuzz() {
    SplittableRandom rng = new SplittableRandom(FUZZ_SEED);
    ArenaBounds bounds = L073_ArenaPositionGuard.DEFAULT_PVP_ARENA_BOUNDS;
    float[] anchor = new float[] {0.0f, 0.0f, 0.0f};
    int[] uplinkChoices = {Integer.MIN_VALUE, -5, -1, 0, 1, 2, 20};
    int acceptedCount = 0;
    int rejectedCount = 0;

    for (int i = 0; i < FUZZ_ITERATIONS; i++) {
      float x = pickFuzzAxis(rng, bounds.minX(), bounds.maxX());
      float y = pickFuzzAxis(rng, bounds.minY(), bounds.maxY());
      float z = pickFuzzAxis(rng, bounds.minZ(), bounds.maxZ());
      int uplink = uplinkChoices[rng.nextInt(uplinkChoices.length)];

      Decision decision =
          L073_ArenaPositionGuard.validateArenaPositionSync(uplink, x, y, z, bounds);
      SyncEvaluation eval =
          L073_ArenaPositionGuard.evaluatePositionSync(uplink, x, y, z, anchor, bounds);
      check(decision == eval.decision(), "validate 与 evaluate 裁决必须完全一致");

      boolean expectedAccept =
          uplink > 0
              && Float.isFinite(x)
              && Float.isFinite(y)
              && Float.isFinite(z)
              && x >= bounds.minX()
              && x <= bounds.maxX()
              && y >= bounds.minY()
              && y <= bounds.maxY()
              && z >= bounds.minZ()
              && z <= bounds.maxZ();

      check(
          eval.accepted() == expectedAccept,
          "Fuzz 裁决偏离预期: uplink=" + uplink + " pos=(" + x + "," + y + "," + z + ")");
      check(
          L073_ArenaPositionGuard.isFinitePosition(eval.safePosition()),
          "safePosition 必须恒为有限三维坐标");
      if (eval.accepted()) {
        acceptedCount++;
      } else {
        rejectedCount++;
      }
    }
    check(acceptedCount > 500 && rejectedCount > 5000, "Fuzz 应充分覆盖放行与拒绝双分支");
  }

  private static float pickFuzzAxis(SplittableRandom rng, float min, float max) {
    int mode = rng.nextInt(12);
    return switch (mode) {
      case 0 -> Float.NaN;
      case 1 -> Float.intBitsToFloat(0x7fc00001 + rng.nextInt(0x1ffff));
      case 2 -> rng.nextBoolean() ? Float.POSITIVE_INFINITY : Float.NEGATIVE_INFINITY;
      case 3 -> rng.nextBoolean() ? 1.0e9f : -99999.0f;
      case 4 -> rng.nextBoolean() ? Float.MAX_VALUE : -Float.MAX_VALUE;
      case 5 -> rng.nextBoolean() ? Math.nextDown(min) : Math.nextUp(max);
      case 6 -> rng.nextBoolean() ? min : max;
      default -> min + (float) (rng.nextDouble() * (max - min));
    };
  }

  /** 合法擂台位移回归：冲刺、浮空连招与受击击退 100% 放行并广播至同房对手。 */
  private static void testLegitimateArenaCombatMovement() throws Exception {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clock = new AtomicLong(2_000_000_000L);
    VillagePositionStream stream =
        new VillagePositionStream(
            sm,
            (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
            clock::get,
            10.0);

    Session fighter = makeArenaFighter(sm, 10, 0.0f, 0.0f, 0.0f);
    Session rival = makeArenaFighter(sm, 11, 50.0f, 0.0f, 0.0f);
    shareStageRoom(fighter, rival);
    ArenaBounds bounds = L073_ArenaPositionGuard.boundsForStage(fighter.currentStage());

    // 模拟：常规走位 -> 冲刺 -> 浮空连招起跳 -> 空中连击 -> 落地受击击退
    float[][] validTrajectory = {
      new float[] {25.0f, 0.0f, 10.0f},
      new float[] {65.0f, 0.0f, 20.0f},
      new float[] {80.0f, 35.0f, 25.0f},
      new float[] {90.0f, 55.0f, 30.0f},
      new float[] {60.0f, 0.0f, 15.0f}
    };

    int ts = 100;
    for (float[] step : validTrajectory) {
      clock.addAndGet(200_000_000L); // 200ms 正常帧间隔
      ts += 200;
      Packet pkt = VillagePositionStream.encodePositionSync(fighter.playerSerial(), step, ts);
      int delivered = stream.onMovementUplink(fighter, pkt);
      check(delivered == 1, "合法擂台位移应被移动流放行并广播给对手: " + Arrays.toString(step));
      SyncEvaluation eval =
          L073_ArenaPositionGuard.applyGuardedPositionSync(fighter, delivered, step, ts, bounds);
      check(eval.accepted(), "L073 守卫必须 100% 放行合法擂台位移: " + Arrays.toString(step));
      check(
          Arrays.equals(step, fighter.scenePosition()),
          "放行后会话坐标应与当前轨迹帧一致: " + Arrays.toString(step));
    }
    check(
        rx.getOrDefault(11, List.of()).size() == validTrajectory.length,
        "同房对手应完整收到全部合法位移同步帧");
  }

  public static void main(String[] args) throws Exception {
    testP3BaselineReproduction();
    testP3GuardMitigation();
    testDeterministicFuzz();
    testLegitimateArenaCombatMovement();
    System.out.println("PvpArenaBettingFuzzTest PASS (" + checks + " checks)");
  }
}
