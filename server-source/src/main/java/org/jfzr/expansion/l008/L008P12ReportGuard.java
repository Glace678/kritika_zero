// 【模块职责】在 P12CombatReports.handle 前置拦截无令牌重生坐标上报及死亡态地板/觉醒能量上报。
// 【上游入口与下游输出】由 GameHandler.bindPhaseCEAndCombatRoutes 路由调用；放行后委派 P12CombatReports.handle 并维护拒绝审计计数。
// 【线程模型与不变量】无锁原子计数与无状态守卫，线程安全；OP_REBIRTH_POS 绝不落入 150.0F 宽松分支，授权标志在 finally 内复位，死亡清理白名单原样透传。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿拦截 OP_LOCAL_DEAD/OP_STAGE_FAIL/OP_DETACH_*/OP_REMOVE_FLOOR；修改后运行 L008DeadStateGateTest。

package org.jfzr.expansion.l008;

import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.data.Database;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Pre-dispatch dead-state and one-time rebirth-token guard wrapping P12CombatReports.handle. */
public final class L008P12ReportGuard {
  private static final Logger log = LoggerFactory.getLogger(L008P12ReportGuard.class);

  public static final Set<Integer> DEAD_BLOCKED_OPCODES =
      Set.of(
          P12CombatReports.OP_ADD_FLOOR,
          P12CombatReports.OP_CHANGE_FLOOR,
          P12CombatReports.OP_DEADLY_GAUGE,
          P12CombatReports.OP_RENEW_SECTOR);

  public static final Set<Integer> DEAD_ALLOWED_PASSTHROUGH_OPCODES =
      Set.of(
          P12CombatReports.OP_LOCAL_DEAD,
          P12CombatReports.OP_STAGE_FAIL,
          P12CombatReports.OP_DETACH_ALL,
          P12CombatReports.OP_DETACH_BY_ID,
          P12CombatReports.OP_DETACH,
          P12CombatReports.OP_DETACH_BY_CAT,
          P12CombatReports.OP_REMOVE_FLOOR);

  private static final AtomicLong UNAUTHORIZED_REBIRTH_REJECTED = new AtomicLong();
  private static final AtomicLong DEAD_COMBAT_REPORT_REJECTED = new AtomicLong();
  private static final AtomicLong INVALID_LOCAL_DEAD_REJECTED = new AtomicLong();

  private L008P12ReportGuard() {}

  /** Production entry point matching GameHandler.bindPhaseCEAndCombatRoutes signature. */
  public static void handle(GameContext ctx, Session session, Packet packet) {
    if (packet == null || !P12CombatReports.supports(packet.opcode())) {
      return;
    }
    int opcode = packet.opcode();
    if (!evaluateAndPrepare(opcode, session)) {
      return;
    }
    if (opcode == P12CombatReports.OP_REBIRTH_POS) {
      try {
        P12CombatReports.handle(ctx, session, packet);
      } finally {
        clearRebirthFlag(session);
      }
      return;
    }
    P12CombatReports.handle(ctx, session, packet);
  }

  /** Headless/test overload mirroring P12CombatReports.handle with explicit scheduler and emitter. */
  public static boolean handle(
      Database db,
      Session session,
      Packet packet,
      BuffTickScheduler buffScheduler,
      BiConsumer<Integer, byte[]> emitter) {
    if (packet == null || !P12CombatReports.supports(packet.opcode())) {
      return false;
    }
    int opcode = packet.opcode();
    if (!evaluateAndPrepare(opcode, session)) {
      return false;
    }
    if (opcode == P12CombatReports.OP_REBIRTH_POS) {
      try {
        return P12CombatReports.handle(db, session, packet, buffScheduler, emitter);
      } finally {
        clearRebirthFlag(session);
      }
    }
    return P12CombatReports.handle(db, session, packet, buffScheduler, emitter);
  }

  /** Convenience headless overload without a Database reference. */
  public static boolean handle(
      Session session,
      Packet packet,
      BuffTickScheduler buffScheduler,
      BiConsumer<Integer, byte[]> emitter) {
    return handle(null, session, packet, buffScheduler, emitter);
  }

  public static long unauthorizedRebirthRejectedCount() {
    return UNAUTHORIZED_REBIRTH_REJECTED.get();
  }

  public static long deadCombatReportRejectedCount() {
    return DEAD_COMBAT_REPORT_REJECTED.get();
  }

  public static long invalidLocalDeadRejectedCount() {
    return INVALID_LOCAL_DEAD_REJECTED.get();
  }

  public static void resetMetricsForTests() {
    UNAUTHORIZED_REBIRTH_REJECTED.set(0L);
    DEAD_COMBAT_REPORT_REJECTED.set(0L);
    INVALID_LOCAL_DEAD_REJECTED.set(0L);
  }

  private static boolean evaluateAndPrepare(int opcode, Session session) {
    if (opcode == P12CombatReports.OP_REBIRTH_POS) {
      return authorizeRebirthPacket(session);
    }
    if (DEAD_BLOCKED_OPCODES.contains(opcode)) {
      return allowCombatMutationReport(opcode, session);
    }
    if (opcode == P12CombatReports.OP_LOCAL_DEAD) {
      return allowAuthoritativeLocalDead(session);
    }
    return true;
  }

  private static boolean authorizeRebirthPacket(Session session) {
    if (!L008RebirthTokenRegistry.consumeIfValid(session)) {
      UNAUTHORIZED_REBIRTH_REJECTED.incrementAndGet();
      int charId = session == null ? -1 : session.characterId();
      log.warn("[l008] Rejected unauthorized OP_REBIRTH_POS without valid token char={}", charId);
      return false;
    }
    P12CombatReports.authorizeRebirth(session);
    return true;
  }

  private static boolean allowCombatMutationReport(int opcode, Session session) {
    if (!L008AliveStateGate.isSessionAlive(session)) {
      DEAD_COMBAT_REPORT_REJECTED.incrementAndGet();
      int charId = session == null ? -1 : session.characterId();
      log.warn("[l008] Rejected dead-state P12 report opcode={} char={}", opcode, charId);
      return false;
    }
    return true;
  }

  private static boolean allowAuthoritativeLocalDead(Session session) {
    if (session == null || session.characterId() <= 0 || session.villageEntry()) {
      INVALID_LOCAL_DEAD_REJECTED.incrementAndGet();
      int charId = session == null ? -1 : session.characterId();
      log.warn("[l008] Rejected OP_LOCAL_DEAD for ineligible session char={}", charId);
      return false;
    }
    double hp = session.combatPlayerHp();
    if (!Double.isFinite(hp) || hp != 0.0) {
      INVALID_LOCAL_DEAD_REJECTED.incrementAndGet();
      log.warn(
          "[l008] Rejected forged OP_LOCAL_DEAD with non-zero/sentinel HP={} char={}",
          hp,
          session.characterId());
      return false;
    }
    L008RebirthTokenRegistry.recordDeath(session);
    return true;
  }

  private static void clearRebirthFlag(Session session) {
    if (session != null) {
      P12CombatReports.stateOf(session).rebirthAuthorized = false;
    }
  }
}
