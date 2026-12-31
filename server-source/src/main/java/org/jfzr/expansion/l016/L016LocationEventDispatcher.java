// 【模块职责】统一调度 0xD67A 位置事件请求：串联会话前置校验、编解码、宽容目录、风控幂等锁、奖励派发与 0x7BCD 回包。
// 【上游入口与下游输出】次日接线后由 FeatureCommandRouter.bindProgression 单点调用；通过 GameContext.sendPacket 下发 0x7BCD。
// 【线程模型与不变量】热路径非阻塞；保留既有 StageWaveRuntime 单人路径不变，Buff 经公开 StageCombatState.statusEffect 施加。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改派发顺序或回包码前同步更新 L016LocationEventEngineTest 与 docs/expansion_wiring/L016_wiring.md。
package org.jfzr.expansion.l016;

import java.nio.file.Path;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.expansion.l016.L016LocationEventSpec.BuffSpec;
import org.jfzr.expansion.l016.L016LocationFairPlayGuard.GuardDecision;
import org.jfzr.fairplay.Signal;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.world.stage.UniversalStageCatalog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** L016 位置事件统一调度器，供主路由次日 2 行挂载调用。 */
public final class L016LocationEventDispatcher {
  private static final Logger log = LoggerFactory.getLogger(L016LocationEventDispatcher.class);
  private static volatile L016LenientEventCatalog defaultCatalog = L016LenientEventCatalog.empty();
  private static final L016LocationFairPlayGuard DEFAULT_GUARD = new L016LocationFairPlayGuard();

  private L016LocationEventDispatcher() {}

  /** 调度结果快照，便于路由观测与自动化测试断言。 */
  public record DispatchOutcome(
      int resultCode,
      String eventId,
      boolean triggered,
      int appliedBuffs,
      int pendingSpawns,
      int existingConfirmedLocations,
      Signal fairPlaySignal,
      byte[] responseBody) {}

  /** 启动期预加载宽容版 Stage XML 目录，避免在 Netty EventLoop 热路径执行磁盘扫描。 */
  public static void preloadCatalog(Path resourceRoot) {
    defaultCatalog = L016LenientEventCatalog.loadFromResourceRoot(resourceRoot);
  }

  /** 替换默认宽容目录（供启动注入或测试夹具使用）。 */
  public static void installCatalog(L016LenientEventCatalog catalog) {
    defaultCatalog = catalog == null ? L016LenientEventCatalog.empty() : catalog;
  }

  public static L016LenientEventCatalog defaultCatalog() {
    return defaultCatalog;
  }

  public static L016LocationFairPlayGuard defaultGuard() {
    return DEFAULT_GUARD;
  }

  /** 次日挂载到 FeatureCommandRouter 的公开静态单点入口。 */
  public static DispatchOutcome handle(GameContext ctx, Session session, Packet packet) {
    Database db = ctx == null ? null : ctx.database();
    UniversalStageCatalog fallback =
        ctx != null && ctx.stageInfos() != null ? ctx.stageInfos().catalog() : null;
    Consumer<Packet> sender =
        ctx != null && session != null && session.channel() != null
            ? reply -> ctx.sendPacket(session, reply)
            : null;
    return handle(db, fallback, defaultCatalog, DEFAULT_GUARD, session, packet, sender);
  }

  /** 可注入依赖的调度入口，供隔离单测与预发布演练直接驱动。 */
  public static DispatchOutcome handle(
      Database db,
      UniversalStageCatalog fallbackCatalog,
      L016LenientEventCatalog catalog,
      L016LocationFairPlayGuard guard,
      Session session,
      Packet packet,
      Consumer<Packet> replySender) {
    if (session == null || packet == null) {
      return ignoredOutcome(L016LocationEventCodec.RESULT_INVALID_PAYLOAD, "", Signal.OK);
    }
    if (session.characterId() <= 0) {
      return ignoredOutcome(L016LocationEventCodec.RESULT_CONDITION_NOT_MET, "", Signal.OK);
    }
    if (session.gate() != null && session.gate().isOpen()) {
      return sendAndReturn(
          L016LocationEventCodec.RESULT_CONDITION_NOT_MET, "", false, 0, 0, 0, Signal.OK, replySender);
    }
    String eventId = L016LocationEventCodec.decodeRequest(packet.body());
    if (eventId == null) {
      Signal sig = guard.reportMalformedPayload(db, session);
      return sendAndReturn(
          L016LocationEventCodec.RESULT_INVALID_PAYLOAD, "", false, 0, 0, 0, sig, replySender);
    }
    L016LocationEventSpec spec =
        catalog.find(session.currentStage(), session.combatSector(), eventId, fallbackCatalog);
    GuardDecision decision = guard.evaluateAndClaim(db, session, eventId, spec, fallbackCatalog);
    if (!decision.claimed()) {
      return sendAndReturn(
          decision.resultCode(), eventId, false, 0, 0, 0, decision.signal(), replySender);
    }
    return applyRewardsAndReply(session, spec, decision.signal(), replySender);
  }

  private static DispatchOutcome applyRewardsAndReply(
      Session session,
      L016LocationEventSpec spec,
      Signal signal,
      Consumer<Packet> replySender) {
    int existingConfirmed = session.stageRoom().waves().confirmedLocationCount(session);
    int appliedBuffs = applyBuffs(session, spec);
    int pendingSpawns = spec.createMonsters().size();
    if (pendingSpawns > 0 && existingConfirmed > 0) {
      log.debug(
          "[l016] 协同记录事件={} 待刷怪={} 既有已确认位置事件数={}",
          spec.eventId(),
          pendingSpawns,
          existingConfirmed);
    }
    return sendAndReturn(
        L016LocationEventCodec.RESULT_OK,
        spec.eventId(),
        true,
        appliedBuffs,
        pendingSpawns,
        existingConfirmed,
        signal,
        replySender);
  }

  private static int applyBuffs(Session session, L016LocationEventSpec spec) {
    if (spec.buffs().isEmpty()) {
      return 0;
    }
    int applied = 0;
    long nowNanos = System.nanoTime();
    for (BuffSpec buff : spec.buffs()) {
      String source = "l016:" + spec.eventId() + ":" + buff.buffId();
      long expires = nowNanos + buff.durationNanos();
      session.stageRoom().combat().statusEffect(source, buff.statusDeltas(), expires);
      applied++;
    }
    return applied;
  }

  private static DispatchOutcome sendAndReturn(
      int resultCode,
      String eventId,
      boolean triggered,
      int appliedBuffs,
      int pendingSpawns,
      int existingConfirmed,
      Signal signal,
      Consumer<Packet> replySender) {
    byte[] body = L016LocationEventCodec.encodeResult(resultCode, eventId);
    if (replySender != null) {
      replySender.accept(new Packet(L016LocationEventCodec.OP_LOCATION_CONDITION_RESULT, body));
    }
    return new DispatchOutcome(
        resultCode,
        eventId,
        triggered,
        appliedBuffs,
        pendingSpawns,
        existingConfirmed,
        signal,
        body);
  }

  private static DispatchOutcome ignoredOutcome(int resultCode, String eventId, Signal signal) {
    return new DispatchOutcome(resultCode, eventId, false, 0, 0, 0, signal, new byte[0]);
  }
}
