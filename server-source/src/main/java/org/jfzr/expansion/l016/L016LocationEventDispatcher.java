// 【模块职责】统一调度 0xD67A 位置事件请求：串联会话前置校验、编解码、宽容目录、风控幂等锁、奖励派发与 0x7BCD 回包。
// 【上游入口与下游输出】次日接线后由 FeatureCommandRouter.bindProgression 单点调用；通过 GameContext.sendPacket 下发 0x7BCD。
// 【线程模型与不变量】热路径非阻塞；保留既有 StageWaveRuntime 单人路径不变，Buff 经公开 StageCombatState.statusEffect 施加。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改派发顺序或回包码前同步更新 L016LocationEventEngineTest 与 docs/expansion_wiring/L016_wiring.md。
package org.jfzr.expansion.l016;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.expansion.l016.L016LocationEventSpec.BuffSpec;
import org.jfzr.expansion.l016.L016LocationEventSpec.ZoneRule;
import org.jfzr.expansion.l016.L016LocationFairPlayGuard.GuardDecision;
import org.jfzr.fairplay.Signal;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.UniversalStageCatalog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** L016 位置事件统一调度器，供主路由次日 2 行挂载调用。 */
public final class L016LocationEventDispatcher {
  private static final Logger log = LoggerFactory.getLogger(L016LocationEventDispatcher.class);
  private static volatile L016LenientEventCatalog defaultCatalog = L016LenientEventCatalog.empty();
  private static final L016LocationFairPlayGuard DEFAULT_GUARD = new L016LocationFairPlayGuard();
  private static final LocationEffectBridge UNBOUND_BRIDGE =
      new LocationEffectBridge() {
        @Override
        public int spawnMonsters(
            GameContext ctx, Session triggerSession, L016LocationEventSpec spec) {
          return -1;
        }

        @Override
        public boolean syncWaveLocation(
            GameContext ctx, Session triggerSession, L016LocationEventSpec spec) {
          return false;
        }
      };
  private static volatile LocationEffectBridge effectBridge = UNBOUND_BRIDGE;

  private L016LocationEventDispatcher() {}

  /** 可注入位置事件效果适配层：解耦 0x6D54 刷怪、StageWaveRuntime 同步、同扇区队友解析与增益通知。 */
  public interface LocationEffectBridge {
    int spawnMonsters(GameContext ctx, Session triggerSession, L016LocationEventSpec spec);

    boolean syncWaveLocation(GameContext ctx, Session triggerSession, L016LocationEventSpec spec);

    default List<Session> resolvePartyRecipients(GameContext ctx, Session triggerSession) {
      return defaultResolvePartyRecipients(ctx, triggerSession);
    }

    default void notifyBuffApplied(
        GameContext ctx, Session recipient, L016LocationEventSpec spec, BuffSpec buff) {}
  }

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

  /** 注入全局效果适配层（次日接线挂接刷怪与 StageWaveRuntime 同步回调）；传 null 恢复未绑定只读态。 */
  public static void installEffectBridge(LocationEffectBridge bridge) {
    effectBridge = bridge == null ? UNBOUND_BRIDGE : bridge;
  }

  public static LocationEffectBridge effectBridge() {
    return effectBridge;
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
    return handle(
        ctx, db, fallback, defaultCatalog, DEFAULT_GUARD, effectBridge, session, packet, sender);
  }

  /** 向后兼容的可注入依赖调度入口，复用当前已安装的 LocationEffectBridge。 */
  public static DispatchOutcome handle(
      Database db,
      UniversalStageCatalog fallbackCatalog,
      L016LenientEventCatalog catalog,
      L016LocationFairPlayGuard guard,
      Session session,
      Packet packet,
      Consumer<Packet> replySender) {
    return handle(
        null, db, fallbackCatalog, catalog, guard, effectBridge, session, packet, replySender);
  }

  /** 完整可注入调度入口（支持独立注入 GameContext 与 LocationEffectBridge）。 */
  public static DispatchOutcome handle(
      GameContext ctx,
      Database db,
      UniversalStageCatalog fallbackCatalog,
      L016LenientEventCatalog catalog,
      L016LocationFairPlayGuard guard,
      LocationEffectBridge bridge,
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
    Database effectiveDb = db;
    if (effectiveDb == null && ctx != null) {
      effectiveDb = ctx.database();
    }
    String eventId = L016LocationEventCodec.decodeRequest(packet.body());
    if (eventId == null) {
      Signal sig = guard.reportMalformedPayload(effectiveDb, session);
      return sendAndReturn(
          L016LocationEventCodec.RESULT_INVALID_PAYLOAD, "", false, 0, 0, 0, sig, replySender);
    }
    L016LocationEventSpec spec =
        catalog.find(session.currentStage(), session.combatSector(), eventId, fallbackCatalog);
    GuardDecision decision =
        guard.evaluateAndClaim(effectiveDb, session, eventId, spec, fallbackCatalog);
    if (!decision.claimed()) {
      return sendAndReturn(
          decision.resultCode(), eventId, false, 0, 0, 0, decision.signal(), replySender);
    }
    LocationEffectBridge activeBridge = bridge == null ? UNBOUND_BRIDGE : bridge;
    return applyRewardsAndReply(
        ctx, guard, activeBridge, session, spec, decision.signal(), replySender);
  }

  private static DispatchOutcome applyRewardsAndReply(
      GameContext ctx,
      L016LocationFairPlayGuard guard,
      LocationEffectBridge bridge,
      Session session,
      L016LocationEventSpec spec,
      Signal signal,
      Consumer<Packet> replySender) {
    int existingConfirmed = confirmedLocationsOf(session);
    boolean hasSpawns = !spec.createMonsters().isEmpty();
    boolean requiresWaveSync = needsWaveLocationSync(spec);
    if ((hasSpawns || requiresWaveSync) && bridge == UNBOUND_BRIDGE) {
      return rollbackAndReject(
          guard, session, spec, 0, existingConfirmed, signal, replySender, "效果适配层未绑定");
    }
    int spawned = 0;
    if (hasSpawns) {
      spawned = executeSpawns(bridge, ctx, session, spec);
      if (spawned < spec.createMonsters().size()) {
        return rollbackAndReject(
            guard, session, spec, 0, existingConfirmed, signal, replySender,
            "刷怪失败 spawned=" + spawned + "/" + spec.createMonsters().size());
      }
    }
    if (requiresWaveSync) {
      boolean synced = executeWaveSync(bridge, ctx, session, spec);
      int afterConfirmed = confirmedLocationsOf(session);
      if (!synced && afterConfirmed <= existingConfirmed) {
        return rollbackAndReject(
            guard, session, spec, spawned, afterConfirmed, signal, replySender,
            "StageWaveRuntime 地点同步失败");
      }
      existingConfirmed = afterConfirmed;
    }
    int appliedBuffs = applyBuffs(ctx, bridge, session, spec);
    return sendAndReturn(
        L016LocationEventCodec.RESULT_OK,
        spec.eventId(),
        true,
        appliedBuffs,
        spawned,
        existingConfirmed,
        signal,
        replySender);
  }

  private static DispatchOutcome rollbackAndReject(
      L016LocationFairPlayGuard guard,
      Session session,
      L016LocationEventSpec spec,
      int spawned,
      int existingConfirmed,
      Signal signal,
      Consumer<Packet> replySender,
      String reason) {
    boolean released =
        guard.releaseClaim(session, session.currentStage(), session.combatSector(), spec.eventId());
    log.warn(
        "[l016] 位置事件派发失败并回滚 CAS 锁: eventId={} stage={} sector={} reason={} released={}",
        spec.eventId(),
        session.currentStage(),
        session.combatSector(),
        reason,
        released);
    return sendAndReturn(
        L016LocationEventCodec.RESULT_CONDITION_NOT_MET,
        spec.eventId(),
        false,
        0,
        spawned,
        existingConfirmed,
        signal,
        replySender);
  }

  private static int executeSpawns(
      LocationEffectBridge bridge, GameContext ctx, Session session, L016LocationEventSpec spec) {
    try {
      return bridge.spawnMonsters(ctx, session, spec);
    } catch (RuntimeException ex) {
      log.warn("[l016] 刷怪桥接抛出异常 eventId={}: {}", spec.eventId(), ex.getMessage());
      return -1;
    }
  }

  private static boolean executeWaveSync(
      LocationEffectBridge bridge, GameContext ctx, Session session, L016LocationEventSpec spec) {
    try {
      return bridge.syncWaveLocation(ctx, session, spec);
    } catch (RuntimeException ex) {
      log.warn("[l016] 波次同步桥接抛出异常 eventId={}: {}", spec.eventId(), ex.getMessage());
      return false;
    }
  }

  private static boolean needsWaveLocationSync(L016LocationEventSpec spec) {
    if (!spec.createMonsters().isEmpty()) {
      return true;
    }
    if (spec.requiredMonsterCount() != 0) {
      return false;
    }
    for (ZoneRule zone : spec.zones()) {
      if (zone.requiredUsers() == 1) {
        return true;
      }
    }
    return false;
  }

  private static int confirmedLocationsOf(Session session) {
    if (session.stageRoom() == null || session.stageRoom().waves() == null) {
      return 0;
    }
    return session.stageRoom().waves().confirmedLocationCount(session);
  }

  private static int applyBuffs(
      GameContext ctx, LocationEffectBridge bridge, Session session, L016LocationEventSpec spec) {
    if (spec.buffs().isEmpty()) {
      return 0;
    }
    List<Session> recipients = safeResolveRecipients(bridge, ctx, session);
    int applied = 0;
    long nowNanos = System.nanoTime();
    for (BuffSpec buff : spec.buffs()) {
      if (!buff.hasEffectiveDeltas()) {
        log.warn(
            "[l016] 跳过无有效属性增量的 Buff: eventId={} buffId={}",
            spec.eventId(),
            buff.buffId());
        continue;
      }
      String source = "l016:" + spec.eventId() + ":" + buff.buffId();
      long expires = nowNanos + buff.durationNanos();
      applied += applyBuffToRecipients(ctx, bridge, recipients, spec, buff, source, expires);
    }
    return applied;
  }

  private static int applyBuffToRecipients(
      GameContext ctx,
      LocationEffectBridge bridge,
      List<Session> recipients,
      L016LocationEventSpec spec,
      BuffSpec buff,
      String source,
      long expires) {
    int applied = 0;
    for (Session recipient : recipients) {
      if (recipient == null
          || recipient.isRevoked()
          || recipient.stageRoom() == null
          || recipient.stageRoom().combat() == null) {
        continue;
      }
      dispatchBuffToSession(ctx, bridge, recipient, spec, buff, source, expires);
      applied++;
    }
    return applied;
  }

  private static void dispatchBuffToSession(
      GameContext ctx,
      LocationEffectBridge bridge,
      Session recipient,
      L016LocationEventSpec spec,
      BuffSpec buff,
      String source,
      long expires) {
    var channel = recipient.channel();
    if (channel != null && channel.isRegistered() && !channel.eventLoop().inEventLoop()) {
      recipient
          .stageRoom()
          .runOnOwner(() -> commitBuff(ctx, bridge, recipient, spec, buff, source, expires));
      return;
    }
    commitBuff(ctx, bridge, recipient, spec, buff, source, expires);
  }

  private static void commitBuff(
      GameContext ctx,
      LocationEffectBridge bridge,
      Session recipient,
      L016LocationEventSpec spec,
      BuffSpec buff,
      String source,
      long expires) {
    recipient.stageRoom().combat().statusEffect(source, buff.statusDeltas(), expires);
    try {
      bridge.notifyBuffApplied(ctx, recipient, spec, buff);
    } catch (RuntimeException ex) {
      log.warn("[l016] Buff 应用通知回调异常 eventId={}: {}", spec.eventId(), ex.getMessage());
    }
  }

  private static List<Session> safeResolveRecipients(
      LocationEffectBridge bridge, GameContext ctx, Session triggerSession) {
    try {
      List<Session> resolved = bridge.resolvePartyRecipients(ctx, triggerSession);
      if (resolved != null && !resolved.isEmpty()) {
        return resolved;
      }
    } catch (RuntimeException ex) {
      log.warn("[l016] 解析同扇区队友失败，回退触发者本人: {}", ex.getMessage());
    }
    return triggerSession.isRevoked() ? List.of() : List.of(triggerSession);
  }

  static List<Session> defaultResolvePartyRecipients(GameContext ctx, Session triggerSession) {
    if (triggerSession == null || triggerSession.isRevoked()) {
      return List.of();
    }
    String runId = triggerSession.dungeonRunId();
    if (ctx == null || ctx.sessions() == null || runId == null || runId.isBlank()) {
      return List.of(triggerSession);
    }
    String stageId = triggerSession.currentStage();
    String sectorId = triggerSession.combatSector();
    List<Session> recipients = new ArrayList<>();
    boolean triggerIncluded = false;
    for (Session candidate : ctx.sessions().byStage(Stage.GAME)) {
      if (isSameSectorTeammate(candidate, runId, stageId, sectorId)) {
        recipients.add(candidate);
        if (candidate == triggerSession) {
          triggerIncluded = true;
        }
      }
    }
    if (!triggerIncluded) {
      recipients.add(triggerSession);
    }
    return List.copyOf(recipients);
  }

  private static boolean isSameSectorTeammate(
      Session candidate, String runId, String stageId, String sectorId) {
    if (candidate == null || candidate.isRevoked() || candidate.villageEntry()) {
      return false;
    }
    return Objects.equals(runId, candidate.dungeonRunId())
        && Objects.equals(stageId, candidate.currentStage())
        && Objects.equals(sectorId, candidate.combatSector());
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
