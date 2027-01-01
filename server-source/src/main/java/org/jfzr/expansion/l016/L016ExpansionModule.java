// 【模块职责】L016 密室彩蛋引擎的唯一对外只读/调度门面与路由注册入口。
// 【上游入口与下游输出】GameHandler.buildRoutes() 调用 register 完成一键挂载；运行期各钩子转发至 L016SecretRoomEngine。
// 【线程模型与不变量】内部引擎引用使用 volatile 保证可见性，默认初始化离线夹具并在绑定数据库后无缝加载只读规则表。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿在此处抢占既有已注册 opcode 避免 UnifiedOpcodeDispatcher 冲突；变更后跑全量构建与 L016 测试。

package org.jfzr.expansion.l016;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.expansion.l016.L016LocationEventDispatcher.DispatchOutcome;
import org.jfzr.expansion.l016.L016SecretRoomEngine.EngineResult;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.world.stage.UniversalStageCatalog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Single public registration and runtime hook facade for the L016 secret room engine. */
public final class L016ExpansionModule {
  private static final Logger log = LoggerFactory.getLogger(L016ExpansionModule.class);
  private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);
  private static volatile L016SecretRoomEngine ENGINE = L016SecretRoomEngine.createOffline();

  /** Single authoritative routing branch taken by {@link #handleLocationCondition}. */
  public enum LocationRouteBranch {
    IGNORED_NON_COMBAT,
    BLOCKED_BY_WALLCLIP_GATE,
    SECRET_PLATE_HINT_REJECTED,
    LENIENT_LOCATION_EVENT
  }

  /** Unified result returned by the single authoritative {@code 0xD67A} entrypoint. */
  public record LocationConditionOutcome(
      LocationRouteBranch branch,
      boolean allowed,
      EngineResult secretRoomResult,
      DispatchOutcome locationEventOutcome) {}

  private L016ExpansionModule() {}

  /**
   * Initializes and verifies the authoritative L016 module during {@code
   * GameHandler.buildRoutes()}.
   *
   * <p>Existing C2S opcodes {@code 0xD67A} and {@code 0x2997} remain owned by {@code
   * FeatureCommandRouter} and {@code StageVisitRequests} so no duplicate-owner conflict occurs;
   * runtime events are forwarded via the static hooks on this facade.
   */
  public static void register(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    register(index, null);
  }

  /**
   * Initializes the authoritative L016 module and optionally binds a cross-package warp-gate opener
   * callback without claiming existing opcodes on {@code index}.
   */
  public static void register(
      UnifiedOpcodeDispatcher.Builder<GameHandler> index,
      BiConsumer<Session, String> warpGateOpener) {
    Objects.requireNonNull(index, "index");
    ensureEngineReady();
    if (warpGateOpener != null) {
      L016WiringCallbacks.registerWarpGateOpener(warpGateOpener);
    }
    REGISTERED.set(true);
  }

  public static boolean isRegistered() {
    return REGISTERED.get();
  }

  public static boolean isReady() {
    L016SecretRoomEngine current = ENGINE;
    return REGISTERED.get()
        && current != null
        && current.catalog() != null
        && current.runState() != null
        && L016MovementAndLocationGate.defaultGate() != null;
  }

  public static void bindDatabaseCatalog(Database db) {
    L016StageEasterEggCatalog catalog = L016StageEasterEggCatalog.load(db);
    ENGINE = new L016SecretRoomEngine(catalog, new L016SharedRunState(), new L016ChestLootLedger());
  }

  public static L016SecretRoomEngine engine() {
    return ensureEngineReady();
  }

  /**
   * Single pre-dispatch movement gate for {@code GameHandler.dispatchTarget} before {@code
   * TownServiceRouter.notePosition}. Returns {@code true} to allow normal dispatch, or {@code
   * false} when the movement packet was blocked and must be consumed via {@code return true;}.
   */
  public static boolean preCheckMovementPacket(Database db, Session session, Packet packet) {
    if (session == null || packet == null || session.villageEntry()) {
      return true;
    }
    try {
      return L016MovementAndLocationGate.preCheckPacket(db, session, packet);
    } catch (RuntimeException failure) {
      log.warn("[l016] preCheckMovementPacket error: {}", failure.getMessage());
      return true;
    }
  }

  /**
   * Single authoritative {@code 0xD67A} entrypoint: enforces wallclip/locked-room gate first, then
   * routes secret-room pressure-plate events strictly to server-authoritative {@link
   * L016SecretRoomEngine#onLocationConditionHint} and legitimate lenient location events to {@link
   * L016LocationEventDispatcher#handle}.
   */
  public static LocationConditionOutcome handleLocationCondition(
      GameContext ctx, Session session, Packet packet) {
    Database db = ctx == null ? null : ctx.database();
    UniversalStageCatalog fallback =
        ctx != null && ctx.stageInfos() != null ? ctx.stageInfos().catalog() : null;
    Consumer<Packet> sender =
        ctx != null && session != null && session.channel() != null
            ? reply -> ctx.sendPacket(session, reply)
            : null;
    return handleLocationCondition(
        db,
        session,
        packet,
        fallback,
        L016LocationEventDispatcher.defaultCatalog(),
        L016LocationEventDispatcher.defaultGuard(),
        sender);
  }

  /** Injectable overload of {@link #handleLocationCondition(GameContext, Session, Packet)}. */
  public static LocationConditionOutcome handleLocationCondition(
      Database db,
      Session session,
      Packet packet,
      UniversalStageCatalog fallbackCatalog,
      L016LenientEventCatalog lenientCatalog,
      L016LocationFairPlayGuard fairPlayGuard,
      Consumer<Packet> replySender) {
    if (session == null || packet == null || session.villageEntry()) {
      return new LocationConditionOutcome(
          LocationRouteBranch.IGNORED_NON_COMBAT, true, null, null);
    }
    try {
      if (!L016MovementAndLocationGate.allowLocationTrigger(db, session, packet)) {
        return new LocationConditionOutcome(
            LocationRouteBranch.BLOCKED_BY_WALLCLIP_GATE,
            false,
            EngineResult.rejected("BLOCKED_BY_WALLCLIP_GATE"),
            null);
      }
      String stageId = session.currentStage();
      String sectorId = resolveSector(session);
      String eventId = L016LocationEventCodec.decodeRequest(packet.body());
      L016SecretRoomEngine activeEngine = ensureEngineReady();
      if (eventId != null && activeEngine.isPressurePlateEvent(stageId, sectorId, eventId)) {
        String runKey = L016SharedRunState.resolveRunKey(null, session);
        EngineResult hintResult =
            activeEngine.onLocationConditionHint(
                db, session, runKey, stageId, sectorId, sectorId, eventId);
        return new LocationConditionOutcome(
            LocationRouteBranch.SECRET_PLATE_HINT_REJECTED,
            hintResult.accepted(),
            hintResult,
            null);
      }
      L016LenientEventCatalog effectiveCatalog =
          lenientCatalog == null ? L016LocationEventDispatcher.defaultCatalog() : lenientCatalog;
      L016LocationFairPlayGuard effectiveGuard =
          fairPlayGuard == null ? L016LocationEventDispatcher.defaultGuard() : fairPlayGuard;
      DispatchOutcome outcome =
          L016LocationEventDispatcher.handle(
              db, fallbackCatalog, effectiveCatalog, effectiveGuard, session, packet, replySender);
      return new LocationConditionOutcome(
          LocationRouteBranch.LENIENT_LOCATION_EVENT, outcome.triggered(), null, outcome);
    } catch (RuntimeException failure) {
      log.warn("[l016] handleLocationCondition error: {}", failure.getMessage());
      return new LocationConditionOutcome(
          LocationRouteBranch.BLOCKED_BY_WALLCLIP_GATE,
          false,
          EngineResult.rejected("FACADE_ERROR_ISOLATED"),
          null);
    }
  }

  private static L016SecretRoomEngine ensureEngineReady() {
    L016SecretRoomEngine current = ENGINE;
    if (current == null) {
      current = L016SecretRoomEngine.createOffline();
      ENGINE = current;
    }
    L016MovementAndLocationGate.defaultGate();
    return current;
  }

  private static String resolveSector(Session session) {
    String combatSector = session.combatSector();
    if (combatSector != null && !combatSector.isBlank()) {
      return combatSector;
    }
    return session.entrySector();
  }

  public static EngineResult onVerifiedPosition(
      Database db,
      Session session,
      String partySharedRunId,
      String stageId,
      String sectorId,
      float fromX,
      float fromY,
      float fromZ,
      float toX,
      float toY,
      float toZ) {
    return ENGINE.onVerifiedPosition(
        db, session, partySharedRunId, stageId, sectorId, fromX, fromY, fromZ, toX, toY, toZ);
  }

  public static EngineResult onLocationConditionHint(
      Database db,
      Session session,
      String partySharedRunId,
      String stageId,
      String actualSectorId,
      String claimedSectorId,
      String claimedEventId) {
    return ENGINE.onLocationConditionHint(
        db, session, partySharedRunId, stageId, actualSectorId, claimedSectorId, claimedEventId);
  }

  public static EngineResult spawnSectorStatues(
      String partySharedRunId, Session session, String stageId, String sectorId) {
    return ENGINE.spawnSectorStatues(partySharedRunId, session, stageId, sectorId);
  }

  public static EngineResult onStatueDestroyed(
      Database db,
      Session session,
      String partySharedRunId,
      String stageId,
      String sectorId,
      int statueSerial) {
    return ENGINE.onStatueDestroyed(db, session, partySharedRunId, stageId, sectorId, statueSerial);
  }

  public static EngineResult onSectorChangeAttempt(
      Database db,
      Session session,
      String partySharedRunId,
      String stageId,
      String targetSectorId) {
    return ENGINE.onSectorChangeAttempt(db, session, partySharedRunId, stageId, targetSectorId);
  }

  public static EngineResult onIntrusionRequest(
      Database db,
      Session session,
      String partySharedRunId,
      String stageId,
      String sectorId,
      String requestedId) {
    return ENGINE.onIntrusionRequest(db, session, partySharedRunId, stageId, sectorId, requestedId);
  }

  public static EngineResult onIntrusionNpcKilled(
      Database db,
      Session session,
      String partySharedRunId,
      String stageId,
      String sectorId,
      int npcSerial,
      float x,
      float y,
      float z) {
    return ENGINE.onIntrusionNpcKilled(
        db, session, partySharedRunId, stageId, sectorId, npcSerial, x, y, z);
  }

  public static EngineResult onChestOpen(
      Database db,
      Session session,
      String partySharedRunId,
      String stageId,
      String sectorId,
      String chestId,
      float playerX,
      float playerY,
      float playerZ) {
    return ENGINE.onChestOpen(
        db, session, partySharedRunId, stageId, sectorId, chestId, playerX, playerY, playerZ);
  }

  public static void onRunEnded(String sharedRunId) {
    ENGINE.runState().clearRun(sharedRunId);
  }
}
