// 【模块职责】在委派 P12CombatReports.handle 前执行一次性重生令牌强校验与死亡态地板/觉醒槽拦截。
// 【上游入口与下游输出】GameHandler 的 24 个 P12 上报路由接入本守卫；校验通过后委派 P12CombatReports.handle，拒收时记入审计计数与 FairPlay。
// 【线程模型与不变量】无锁原子计数与线程安全令牌核销；绝不放行无令牌 OP_REBIRTH_POS 进入 150.0F 宽松分支，白名单透传死亡终态与清理包。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 org.jfzr.expansion.L008DeadStateGateTest_PR1008 与 server-source/build.py 验证。

package org.jfzr.expansion.l008;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Server-side guard fronting {@link P12CombatReports#handle} for rebirth token and dead-state checks. */
public final class L008P12ReportGuard_PR1008 {
  private static final Logger log = LoggerFactory.getLogger(L008P12ReportGuard_PR1008.class);
  private static final AtomicLong REJECTED_REBIRTH_COUNT = new AtomicLong(0L);
  private static final AtomicLong REJECTED_DEAD_FLOOR_COUNT = new AtomicLong(0L);
  private static final AtomicLong REJECTED_DEAD_GAUGE_COUNT = new AtomicLong(0L);

  private L008P12ReportGuard_PR1008() {}

  /** Production entry point matching {@link P12CombatReports#handle(GameContext, Session, Packet)}. */
  public static void handle(GameContext ctx, Session session, Packet packet) {
    if (packet == null) {
      return;
    }
    Database db = ctx == null ? null : ctx.database();
    if (!precheck(db, session, packet)) {
      return;
    }
    boolean wasDead = isMarkedDead(session);
    P12CombatReports.handle(ctx, session, packet);
    onPostDelegate(session, packet.opcode(), wasDead);
  }

  /** Headless/testable entry point matching {@link P12CombatReports#handle(Database, Session, Packet, BuffTickScheduler, BiConsumer)}. */
  public static boolean handle(
      Database db,
      Session session,
      Packet packet,
      BuffTickScheduler buffScheduler,
      BiConsumer<Integer, byte[]> emitter) {
    if (packet == null) {
      return false;
    }
    if (!precheck(db, session, packet)) {
      return false;
    }
    boolean wasDead = isMarkedDead(session);
    boolean handled = P12CombatReports.handle(db, session, packet, buffScheduler, emitter);
    onPostDelegate(session, packet.opcode(), wasDead);
    return handled;
  }

  public static long rejectedRebirthCount() {
    return REJECTED_REBIRTH_COUNT.get();
  }

  public static long rejectedDeadFloorCount() {
    return REJECTED_DEAD_FLOOR_COUNT.get();
  }

  public static long rejectedDeadGaugeCount() {
    return REJECTED_DEAD_GAUGE_COUNT.get();
  }

  public static void resetMetrics() {
    REJECTED_REBIRTH_COUNT.set(0L);
    REJECTED_DEAD_FLOOR_COUNT.set(0L);
    REJECTED_DEAD_GAUGE_COUNT.set(0L);
  }

  private static boolean precheck(Database db, Session session, Packet packet) {
    int opcode = packet.opcode();
    if (opcode == P12CombatReports.OP_REBIRTH_POS) {
      return checkRebirthToken(db, session);
    }
    if (opcode == P12CombatReports.OP_ADD_FLOOR || opcode == P12CombatReports.OP_CHANGE_FLOOR) {
      return checkAliveFloorReport(session, opcode);
    }
    if (opcode == P12CombatReports.OP_DEADLY_GAUGE) {
      return checkAliveDeadlyGauge(session);
    }
    return true;
  }

  private static boolean checkRebirthToken(Database db, Session session) {
    if (L008RebirthTokenRegistry_PR1008.consumeIfValid(session)) {
      P12CombatReports.authorizeRebirth(session);
      return true;
    }
    long count = REJECTED_REBIRTH_COUNT.incrementAndGet();
    int characterId = session == null ? -1 : session.characterId();
    log.warn(
        "[l008] Rejected OP_REBIRTH_POS without valid one-time token character={} totalRejected={}",
        characterId,
        count);
    if (session != null) {
      FairPlayReportBridge.recordUnauthorizedRebirth(db, session, session.scenePosition());
    }
    return false;
  }

  private static boolean checkAliveFloorReport(Session session, int opcode) {
    if (L008AliveStateGate_PR1008.isSessionAlive(session)) {
      return true;
    }
    long count = REJECTED_DEAD_FLOOR_COUNT.incrementAndGet();
    int characterId = session == null ? -1 : session.characterId();
    log.warn(
        "[l008] Rejected dead-state floor report opcode={} character={} totalRejected={}",
        opcode,
        characterId,
        count);
    return false;
  }

  private static boolean checkAliveDeadlyGauge(Session session) {
    if (L008AliveStateGate_PR1008.isSessionAlive(session)) {
      return true;
    }
    long count = REJECTED_DEAD_GAUGE_COUNT.incrementAndGet();
    int characterId = session == null ? -1 : session.characterId();
    log.warn(
        "[l008] Rejected dead-state OP_DEADLY_GAUGE character={} totalRejected={}",
        characterId,
        count);
    return false;
  }

  private static boolean isMarkedDead(Session session) {
    return session != null && P12CombatReports.stateOf(session).dead;
  }

  private static void onPostDelegate(Session session, int opcode, boolean wasDead) {
    if (opcode == P12CombatReports.OP_LOCAL_DEAD && !wasDead && isMarkedDead(session)) {
      L008RebirthTokenRegistry_PR1008.recordDeath(session);
    }
  }
}
