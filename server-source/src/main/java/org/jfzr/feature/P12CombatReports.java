// 【模块职责】解码客户端战斗报告并记录观察字段。
// 【上游入口与下游输出】四类战斗上报走结构化解码；实际命中回执由 StageCombatState 的独立入口负责。
// 【线程模型与不变量】报告不生成战果、回复或扣血，也不构成命中授权。
// 【安全修改指南（供人类与轻量 AI 阅读）】补字段只用已证原结构，保留截断及独立命中路径。

package org.jfzr.feature;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.P12ItemWireHelper;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * P12 Wave 1: structured decode of the client combat report uplinks.
 *
 * Symbol table: HP = hit points, MP = mana points, serial = actor instance id,
 * u32/u8/i64/bool = wire field types from protocol_wire_v2_closed.json.
 *
 * Record semantics only. No reply frames are emitted, matching the
 * client-authoritative combat model: the projectile-hit answering lane already
 * exists for 0xA6B8 in StageCombatState, while these four uplinks report
 * already-applied combat results. Decoded fields are written to the audit log
 * so offline captures and the coverage ledger can be correlated later.
 *
 * Rollback: -Djfzr.p12.combatReport=false restores the previous
 * unrouted-input behaviour for these four opcodes.
 */
public final class P12CombatReports {
  private static final Logger log = LoggerFactory.getLogger(P12CombatReports.class);
  public static final boolean ENABLED =
      Boolean.parseBoolean(System.getProperty("jfzr.p12.combatReport", "true"));
  public static final int OP_DAMAGE = 18750;
  public static final int OP_HEAL = 36796;
  public static final int OP_CHANGE_HP_RESULTS = 12148;
  public static final int OP_CHANGE_MP_RESULTS = 1201;
  public static final int OP_REBIRTH_POS = 2408;
  public static final int OP_START_AIR = 26505;
  public static final int OP_RESERVE_AIR = 55910;
  public static final int OP_CANCEL_AIR = 46357;
  public static final int OP_POSITION_SYNC = 43186;
  public static final int OP_VILLAGE_ACTION = 55286;
  public static final int OP_HIT_EVENT_OPT = 13521;
  public static final int OP_EVENT_OPT = 23207;
  public static final int OP_FALLING_ACTORS = 47072;
  public static final int OP_PROJ_BOUND = 63800;
  public static final int OP_DESTROY_PROJ = 56416;
  public static final int OP_LOCAL_DEAD = 3165;
  public static final int OP_RENEW_SECTOR = 27871;
  public static final int OP_STAGE_FAIL = 60248;
  public static final int OP_UPDATE_DPS = 42293;
  public static final int OP_STOP_POPUP_SCORE = 27432;
  public static final int OP_SWITCH_POPUP = 59922;
  public static final int OP_DETACH_ALL = 1345;
  public static final int OP_DETACH_BY_ID = 5544;
  public static final int OP_DETACH = 30711;
  public static final int OP_DETACH_BY_CAT = 61218;
  public static final int OP_REMOVE_FLOOR = 64824;
  public static final int OP_ADD_FLOOR = 48911;
  public static final int OP_CHANGE_FLOOR = 4372;
  public static final int OP_DEADLY_GAUGE = 32596;
  public static final Set<Integer> ALL_STATUS_BUFF_ACTION_OPCODES =
      Set.of(
          OP_REBIRTH_POS, OP_START_AIR, OP_RESERVE_AIR, OP_CANCEL_AIR, OP_POSITION_SYNC,
          OP_VILLAGE_ACTION, OP_HIT_EVENT_OPT, OP_EVENT_OPT, OP_FALLING_ACTORS, OP_PROJ_BOUND,
          OP_DESTROY_PROJ, OP_LOCAL_DEAD, OP_RENEW_SECTOR, OP_STAGE_FAIL, OP_UPDATE_DPS,
          OP_STOP_POPUP_SCORE, OP_SWITCH_POPUP, OP_DETACH_ALL, OP_DETACH_BY_ID, OP_DETACH,
          OP_DETACH_BY_CAT, OP_REMOVE_FLOOR, OP_ADD_FLOOR, OP_CHANGE_FLOOR, OP_DEADLY_GAUGE,
          OP_DAMAGE, OP_HEAL, OP_CHANGE_HP_RESULTS, OP_CHANGE_MP_RESULTS);
  public static final String REBIRTH_REQUIRE_TOKEN_PROP = "jfzr.p12.rebirthRequireToken";
  public static final String RANKING_DPS_WRITE_PROP = "jfzr.ranking.combatDpsWrite";
  private static final int DAMAGE_PREFIX_BYTES = 18;
  private static final int HEAL_PREFIX_BYTES = 13;
  private static final int MAX_GAUGE_STEP = 100;
  private static final int MAX_BATCH_ENTRIES = 256;
  private static final double MAX_REBIRTH_HORIZONTAL_RADIUS = 500.0;
  private static final double MAX_REBIRTH_VERTICAL_DELTA = 300.0;
  private static final float MAX_FLOOR_DURATION_SEC = 600.0F;
  public static final int MAX_ACTIVE_FLOORS_PER_PLAYER = 8;
  private static final int ADD_FLOOR_TAIL_BYTES_EMPTY_POINTS = 77;
  private static final float MAX_LOCAL_REBIRTH_RADIUS = 150.0F;
  private static final ConcurrentHashMap<String, ActorReportState> STATES = new ConcurrentHashMap<>();
  private static volatile BuffTickScheduler defaultBuffScheduler = new BuffTickScheduler(null, null);

  private P12CombatReports() {}

  /** Wire: TargetSerial, AttackerSerial, ChangeHpInfoHash, CallType, CallSerial, ShowUi. */
  public record DamageReport(
      int targetSerial,
      int attackerSerial,
      int changeHpInfoHash,
      int callType,
      int callSerial,
      boolean showUi,
      int tailBytes) {}

  /** Wire: Serial, DeltaHp, ShowUi. */
  public record HealReport(long serial, long deltaHp, boolean showUi, int tailBytes) {}

  /** Mutable server-side state updated by the 29 Action/Stage/Buff/Deadly/Status uplinks. */
  public static final class ActorReportState {
    public volatile boolean dead;
    public volatile boolean rebirthAuthorized;
    public volatile float[] deathPosition;
    public volatile boolean airActive;
    public volatile boolean airReserved;
    public volatile boolean stageFailed;
    public volatile String activeDungeonRunId;
    public volatile boolean popupScoreActive = true;
    public volatile boolean popupSwitchOn;
    public volatile int sectorRenewals;
    public volatile int dpsUpdates;
    public volatile int deadlyGauge;
    public volatile int rejectedGaugeSpikes;
    public volatile int villageActionCount;
    public volatile int hitEventOptionCount;
    public volatile int eventOptionCount;
    public volatile int fallingActorCount;
    public volatile int lastPositionTimestamp;
    public volatile int damageReportCount;
    public volatile int healReportCount;
    public volatile int hpBatchCount;
    public volatile int mpBatchCount;
    public volatile int buffDetachCount;
    public volatile int floorOpCount;
    public volatile float[] lastPosition = new float[3];
    public volatile float[] lastDirection = new float[3];
    public final Set<Integer> activeProjectiles = ConcurrentHashMap.newKeySet();
  }

  public static void bindDefaultBuffScheduler(BuffTickScheduler scheduler) {
    defaultBuffScheduler = scheduler != null ? scheduler : new BuffTickScheduler(null, null);
  }

  public static ActorReportState stateOf(Session session) {
    String key = sessionKey(session);
    return STATES.computeIfAbsent(key, ignored -> new ActorReportState());
  }

  public static void authorizeRebirth(Session session) {
    ActorReportState state = stateOf(session);
    state.rebirthAuthorized = true;
    state.dead = false;
    float[] anchor = session != null ? session.scenePosition() : null;
    if (CombatReportValues.isFiniteVec3(anchor)) {
      state.deathPosition = anchor.clone();
    } else if (state.deathPosition == null && CombatReportValues.isFiniteVec3(state.lastPosition)) {
      state.deathPosition = state.lastPosition.clone();
    }
  }

  public static void recordVerifiedPositionSync(Session session, float[] pos, long clientTs) {
    if (!ENABLED || pos == null || pos.length < 3) {
      return;
    }
    ActorReportState state = stateOf(session);
    state.lastPosition = pos;
    state.lastPositionTimestamp = (int) clientTs;
    if (session != null) {
      session.scenePosition(pos);
    }
  }

  public static void clearState(Session session) {
    STATES.remove(sessionKey(session));
    FairPlayReportBridge.clear(session);
    if (session != null && session.playerSerial() > 0) {
      defaultBuffScheduler.removeActor(session.playerSerial());
    }
  }

  public static boolean supports(int opcode) {
    return ALL_STATUS_BUFF_ACTION_OPCODES.contains(opcode);
  }

  /**
   * 编码单件地面掉落表现帧（{@code 0x927A}），写入真实世界坐标与朝向并对齐
   * {@code GroundLootCodec.drops} 契约（空 {@code actorId}、{@code objectType=4}、
   * {@code team="UNKNOWN"}、{@code collisionGroup=214780095}）。
   *
   * <p>{@code item == null} 时保留合法空掉落分支（{@code itemExists=false}）。
   *
   * @throws IllegalArgumentException 当任意坐标或朝向分量为非有限值（NaN/Infinity）时抛出
   */
  public static Packet encodeDropItemPacket(
      int dropSerial,
      int ownerSerial,
      P12ItemWireHelper.ItemData item,
      int npcRankType,
      float posX,
      float posY,
      float posZ,
      float dirX,
      float dirY,
      float dirZ) {
    if (!Float.isFinite(posX)
        || !Float.isFinite(posY)
        || !Float.isFinite(posZ)
        || !Float.isFinite(dirX)
        || !Float.isFinite(dirY)
        || !Float.isFinite(dirZ)) {
      throw new IllegalArgumentException(
          "Drop item position and direction components must be finite");
    }
    P12ConditionalS2cCodec.ActorData actor =
        new P12ConditionalS2cCodec.ActorData(
            dropSerial,
            "",
            "",
            posX,
            posY,
            posZ,
            dirX,
            dirY,
            dirZ,
            1.0F,
            1.0F,
            1.0F,
            4,
            List.of(),
            0,
            "",
            0,
            "UNKNOWN",
            1,
            214780095,
            false,
            0L,
            0L,
            false,
            0,
            0);
    return P12ConditionalS2cCodec.encodeDropItem(
        new P12ConditionalS2cCodec.DropItemData(
            actor, item != null, ownerSerial, item, npcRankType));
  }

  /**
   * 旧 4 参原点占位掉落编码接口，仅保留用于二进制兼容。
   *
   * @deprecated 固定使用原点 {@code (0, 0, 0)} 与默认朝向 {@code (0, 0, 1)}，禁止新业务调用；
   *     请改用携带真实世界坐标与朝向的 10 参 {@link #encodeDropItemPacket(int, int,
   *     P12ItemWireHelper.ItemData, int, float, float, float, float, float, float)}。
   */
  @Deprecated
  public static Packet encodeDropItemPacket(
      int dropSerial, int ownerSerial, P12ItemWireHelper.ItemData item, int npcRankType) {
    return encodeDropItemPacket(
        dropSerial, ownerSerial, item, npcRankType, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 1.0F);
  }

  public static Packet encodeActionSyncPacket(P12ConditionalS2cCodec.ActionSyncData sync) {
    return P12ConditionalS2cCodec.encodeActionSync(P12ConditionalS2cCodec.OP_ACTION_SYNC, sync);
  }

  /**
   * 编码 {@code 0xCC65 ProjectileHit} 私服自定义 22 字节测试载荷。
   *
   * <p><b>隔离警示：</b>底层委托 {@link P12ConditionalS2cCodec#encodeProjectileHit}（22 字节私服自定义
   * {@code HitInfoEntry}，非原版 109 字节 {@code Apple::Serializable::HitInfo}），<b>严禁直接向原版客户端发送</b>，
   * 否则会导致客户端反序列化错位。生产热路径 {@code StageProjectileContact.java:L678-L686}
   * 已默认阻断 22 字节下发，仅在显式开启 {@code -Djfzr.combat.allowLegacy22bProjectileHit=true}
   * 时用于私服回环测试兼容。
   *
   * <p><b>跨边界协作契约：</b>须由协议编解码组修改 {@code StageCombatWire.java:L21}、
   * {@code P12ConditionalS2cCodec.java:L292} 与 {@code ConditionalEffectMessages.java:L61-L80}
   * 实现原版 109 字节 {@code Apple::Serializable::HitInfo} 线格式后，再于
   * {@code StageProjectileContact.java:L678-L686} 切换为 109 字节接口并移除 22 字节门控，
   * 方可解除本方法隔离。
   *
   * @deprecated 仅限 22 字节私服回环测试边界，生产热路径已默认阻断，严禁向原版客户端下发。
   */
  @Deprecated
  public static Packet encodeProjectileHitPacket(P12ConditionalS2cCodec.ProjectileHitData data) {
    return P12ConditionalS2cCodec.encodeProjectileHit(data);
  }

  public static DamageReport decodeDamage(byte[] body) {
    if (body == null || body.length < DAMAGE_PREFIX_BYTES) {
      return null;
    }
    PacketReader reader = new PacketReader(body);
    int targetSerial = (int) reader.u32();
    int attackerSerial = (int) reader.u32();
    int changeHpInfoHash = (int) reader.u32();
    int callType = reader.u8();
    int callSerial = (int) reader.u32();
    boolean showUi = reader.u8() != 0;
    return new DamageReport(
        targetSerial,
        attackerSerial,
        changeHpInfoHash,
        callType,
        callSerial,
        showUi,
        reader.remaining());
  }

  public static HealReport decodeHeal(byte[] body) {
    if (body == null || body.length < HEAL_PREFIX_BYTES) {
      return null;
    }
    PacketReader reader = new PacketReader(body);
    long serial = reader.u32();
    long deltaHp = reader.u64();
    boolean showUi = reader.u8() != 0;
    return new HealReport(serial, deltaHp, showUi, reader.remaining());
  }

  /** Entry point wired from the GameHandler opcode switch; never throws. */
  public static void handle(GameContext context, Session session, Packet packet) {
    try {
      Database db = context == null ? null : context.database();
      BiConsumer<Integer, byte[]> emitter =
          context == null || session == null
              ? null
              : (op, body) -> context.sendPacket(session, new Packet(op, body));
      handle(db, session, packet, defaultBuffScheduler, emitter);
    } catch (RuntimeException ex) {
      log.warn("[combat] P12CombatReports.handle failed: {}", ex.getMessage());
    }
  }

  /** Headless/integrator overload with explicit BuffTickScheduler and packet emitter. */
  public static boolean handle(
      Session session,
      Packet packet,
      BuffTickScheduler buffScheduler,
      BiConsumer<Integer, byte[]> emitter) {
    return handle(null, session, packet, buffScheduler, emitter);
  }

  /** Overload accepting optional Database for FairPlay observation/enforcement persistence. */
  public static boolean handle(
      Database db,
      Session session,
      Packet packet,
      BuffTickScheduler buffScheduler,
      BiConsumer<Integer, byte[]> emitter) {
    if (!ENABLED || packet == null || !supports(packet.opcode())) {
      return false;
    }
    ActorReportState state = stateOf(session);
    BuffTickScheduler buffs = buffScheduler != null ? buffScheduler : defaultBuffScheduler;
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    long nowMs = System.currentTimeMillis();
    int opcode = packet.opcode();
    if (handleActionUplink(db, opcode, body, session, state, emitter)) {
      return true;
    }
    if (handleStageUplink(db, opcode, body, session, state, buffs, nowMs)) {
      return true;
    }
    if (handleBuffUplink(opcode, body, session, state, buffs, nowMs)) {
      return true;
    }
    return handleStatusAndGaugeUplink(db, opcode, body, session, state, emitter);
  }

  private static boolean handleActionUplink(
      Database db,
      int opcode,
      byte[] body,
      Session session,
      ActorReportState state,
      BiConsumer<Integer, byte[]> emitter) {
    switch (opcode) {
      case OP_REBIRTH_POS -> applyRebirthPose(db, body, session, state);
      case OP_START_AIR -> state.airActive = true;
      case OP_RESERVE_AIR -> state.airReserved = true;
      case OP_CANCEL_AIR -> {
        state.airActive = false;
        state.airReserved = false;
      }
      case OP_POSITION_SYNC -> applyPositionSync(db, body, session, state, emitter);
      case OP_VILLAGE_ACTION -> state.villageActionCount++;
      case OP_HIT_EVENT_OPT -> state.hitEventOptionCount++;
      case OP_EVENT_OPT -> state.eventOptionCount++;
      case OP_FALLING_ACTORS -> state.fallingActorCount++;
      case OP_PROJ_BOUND -> trackProjectileSerials(body, state, true);
      case OP_DESTROY_PROJ -> trackProjectileSerials(body, state, false);
      default -> {
        return false;
      }
    }
    return true;
  }

  private static boolean handleStageUplink(
      Database db,
      int opcode,
      byte[] body,
      Session session,
      ActorReportState state,
      BuffTickScheduler buffs,
      long nowMs) {
    switch (opcode) {
      case OP_LOCAL_DEAD -> {
        if (session == null || session.villageEntry() || !(session.combatPlayerHp() <= 0.0)) {
          return true;
        }
        state.dead = true;
        float[] currentPos = session.scenePosition();
        if (CombatReportValues.isFiniteVec3(currentPos)) {
          state.deathPosition = currentPos.clone();
        } else if (CombatReportValues.isFiniteVec3(state.lastPosition)) {
          state.deathPosition = state.lastPosition.clone();
        }
        if (session.playerSerial() > 0) {
          buffs.detachAll(session.playerSerial(), false, nowMs);
          buffs.removeFloorsByOwner(session.playerSerial());
        }
        clearAwakeningAndSpecialAttack(db, session, nowMs);
      }
      case OP_RENEW_SECTOR -> {
        state.sectorRenewals++;
        state.activeProjectiles.clear();
        if (session != null && session.playerSerial() > 0) {
          buffs.removeFloorsByOwner(session.playerSerial());
        }
        if (db != null) {
          StageG12LifecycleBridge.onSectorRenewed(db, session, state.sectorRenewals);
        }
        clearAwakeningAndSpecialAttack(db, session, nowMs);
      }
      case OP_STAGE_FAIL -> {
        state.stageFailed = true;
        if (session != null && session.playerSerial() > 0) {
          buffs.detachAll(session.playerSerial(), false, nowMs);
          buffs.removeFloorsByOwner(session.playerSerial());
        }
        if (db != null) {
          StageG12LifecycleBridge.onStageEnded(db, session);
        }
        clearAwakeningAndSpecialAttack(db, session, nowMs);
      }
      case OP_UPDATE_DPS -> state.dpsUpdates++;

      case OP_STOP_POPUP_SCORE -> state.popupScoreActive = false;
      case OP_SWITCH_POPUP -> state.popupSwitchOn = true;
      default -> {
        return false;
      }
    }
    return true;
  }

  static void clearSessionBuffsAndFloors(Session session, long nowMs) {
    if (session == null || session.playerSerial() <= 0) {
      return;
    }
    BuffTickScheduler buffs = defaultBuffScheduler;
    if (buffs == null) {
      return;
    }
    buffs.removeActor(session.playerSerial());
    clearOwnerFloors(session, buffs, nowMs);
  }

  private static boolean isOwnedBySession(Session session, int targetSerial) {
    return session != null && session.playerSerial() > 0 && targetSerial == session.playerSerial();
  }

  private static boolean isInActiveDungeon(Session session) {
    return session != null
        && !session.villageEntry()
        && session.dungeonRunId() != null
        && !session.dungeonRunId().isBlank();
  }

  private static boolean isAuthoritativelyDead(Session session) {
    return session != null && !session.villageEntry() && session.combatPlayerHp() == 0.0;
  }

  private static void syncDungeonRunState(Session session, ActorReportState state) {
    String runId = session.dungeonRunId();
    if (state.activeDungeonRunId != null && !state.activeDungeonRunId.equals(runId)) {
      state.stageFailed = false;
    }
    state.activeDungeonRunId = runId;
  }

  private static void applyRenewSector(
      Database db, Session session, ActorReportState state, BuffTickScheduler buffs, long nowMs) {
    if (!isInActiveDungeon(session)) {
      return;
    }
    syncDungeonRunState(session, state);
    if (isAuthoritativelyDead(session) || state.stageFailed) {
      return;
    }
    state.sectorRenewals++;
    state.activeProjectiles.clear();
    clearOwnerFloors(session, buffs, nowMs);
    if (db != null) {
      StageG12LifecycleBridge.onSectorRenewed(db, session, state.sectorRenewals);
    }
    clearAwakeningAndSpecialAttack(db, session, nowMs);
  }

  private static void applyStageFail(
      Database db, Session session, ActorReportState state, long nowMs) {
    if (!isInActiveDungeon(session)) {
      return;
    }
    syncDungeonRunState(session, state);
    if (state.stageFailed) {
      return;
    }
    state.stageFailed = true;
    if (db != null) {
      StageG12LifecycleBridge.onStageEnded(db, session);
    }
    clearAwakeningAndSpecialAttack(db, session, nowMs);
  }

  private static void recordDpsRankingFromUplink(
      Database db, byte[] body, Session session, long nowMs) {
    if (!Boolean.parseBoolean(System.getProperty(RANKING_DPS_WRITE_PROP, "true"))
        || db == null
        || session == null
        || session.characterId() <= 0
        || body == null
        || body.length < 4) {
      return;
    }
    long[] parsed = parseDpsPayload(body);
    long dps = parsed[0];
    long clearTimeMs = parsed[1];
    if (dps <= 0L) {
      return;
    }
    String rawStage = session.currentStage() == null ? "" : session.currentStage().trim();
    boolean overcome = session.dungeonDifficulty() >= 4;
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      if (isKirenosStage(rawStage)) {
        RankingPersistenceService.recordDpsFromCombatReport(
            dao, session, session.characterId(), RankingPersistenceService.STAGE_GROUP_KIRENOS,
            dps, clearTimeMs, overcome, nowMs,
            RankingPersistenceService.DEFAULT_COMBAT_REPORT_THROTTLE_MS);
        return;
      }
      RankingPersistenceService.recordDpsFromCombatReport(
          dao, session, session.characterId(), RankingPersistenceService.STAGE_GROUP_GLOBAL,
          dps, clearTimeMs, overcome, nowMs,
          RankingPersistenceService.DEFAULT_COMBAT_REPORT_THROTTLE_MS);
      if (isSingleStageRankingTarget(rawStage)) {
        RankingPersistenceService.recordDpsFromCombatReport(
            dao, session, session.characterId(), rawStage, dps, clearTimeMs, overcome, nowMs,
            RankingPersistenceService.DEFAULT_COMBAT_REPORT_THROTTLE_MS);
      }
    } catch (RuntimeException failure) {
      log.warn(
          "[combat] OP_UPDATE_DPS ranking write failed char={}: {}",
          session.characterId(),
          failure.getMessage());
    }
  }

  private static long[] parseDpsPayload(byte[] body) {
    PacketReader reader = new PacketReader(body);
    if (body.length >= 12) {
      long totalDamage = reader.u64();
      float seconds = Float.intBitsToFloat((int) reader.u32());
      if (Float.isFinite(seconds) && seconds > 0.0F) {
        long dps = Math.round(totalDamage / (double) seconds);
        long clearTimeMs = Math.max(1L, Math.round(seconds * 1000.0));
        return new long[] {dps, clearTimeMs};
      }
      return new long[] {totalDamage, 0L};
    }
    if (body.length >= 8) {
      return new long[] {reader.u64(), 0L};
    }
    return new long[] {reader.u32(), 0L};
  }

  private static boolean isKirenosStage(String stageId) {
    if (stageId == null || stageId.isEmpty()) {
      return false;
    }
    String upper = stageId.toUpperCase(Locale.ROOT);
    return upper.contains("KIRENOS") || upper.contains("KNIGHT");
  }

  private static boolean isSingleStageRankingTarget(String stageId) {
    if (stageId == null || stageId.isEmpty()) {
      return false;
    }
    String upper = stageId.toUpperCase(Locale.ROOT);
    return !upper.equals(RankingPersistenceService.STAGE_GROUP_GLOBAL)
        && !upper.equals(RankingPersistenceService.STAGE_GROUP_KIRENOS)
        && !upper.contains("VILLAGE")
        && !upper.contains("TOWN");

  }

  private static void clearOwnerFloors(Session session, BuffTickScheduler buffs, long nowMs) {
    if (session == null || session.playerSerial() <= 0) {
      return;
    }
    int ownerSerial = session.playerSerial();
    for (BuffTickScheduler.FloorEffect floor : buffs.activeFloors(nowMs)) {
      if (floor.ownerSerial() == ownerSerial) {
        buffs.removeFloor(ownerSerial, floor.floorSerial());
      }
    }
  }

  private static boolean isBuffUplink(int opcode) {
    return opcode == OP_DETACH_ALL
        || opcode == OP_DETACH_BY_ID
        || opcode == OP_DETACH
        || opcode == OP_DETACH_BY_CAT
        || opcode == OP_REMOVE_FLOOR
        || opcode == OP_ADD_FLOOR
        || opcode == OP_CHANGE_FLOOR;
  }

  private static boolean handleBuffUplink(
      int opcode,
      byte[] body,
      Session session,
      ActorReportState state,
      BuffTickScheduler buffs,
      long nowMs) {
    if (!isBuffUplink(opcode)) {
      return false;
    }
    if (session == null || session.playerSerial() <= 0) {
      warnOwnershipMismatch(opcode, 0, -1);
      return true;
    }
    PacketReader reader = new PacketReader(body);
    switch (opcode) {
      case OP_DETACH_ALL -> applyDetachAll(reader, session, state, buffs, nowMs);
      case OP_DETACH_BY_ID -> applyDetachById(reader, session, state, buffs, nowMs);
      case OP_DETACH -> applyDetachBySerial(reader, session, state, buffs, nowMs);
      case OP_DETACH_BY_CAT -> applyDetachByCategory(reader, session, state, buffs, nowMs);
      case OP_REMOVE_FLOOR -> applyRemoveFloor(reader, session, state, buffs);
      case OP_ADD_FLOOR -> applyAddFloor(reader, session, state, buffs, nowMs);
      case OP_CHANGE_FLOOR -> applyChangeFloor(reader, session, state, buffs);
      default -> {
        return false;
      }
    }
    return true;
  }

  private static void warnOwnershipMismatch(int opcode, int expected, int got) {
    log.warn("[combat] Rejected buff/floor uplink 0x{}: expected owner={} got={}",
        Integer.toHexString(opcode), expected, got);
  }

  private static void applyDetachAll(
      PacketReader reader,
      Session session,
      ActorReportState state,
      BuffTickScheduler buffs,
      long nowMs) {
    if (reader.remaining() < 5) {
      return;
    }
    int targetSerial = (int) reader.u32();
    boolean detachGlobal = reader.u8() != 0;
    if (isOwnedBySession(session, targetSerial)) {
      state.buffDetachCount += buffs.detachAll(targetSerial, detachGlobal, nowMs);
    } else {
      warnOwnershipMismatch(OP_DETACH_ALL, session.playerSerial(), targetSerial);
    }
  }

  private static void applyDetachById(
      PacketReader reader,
      Session session,
      ActorReportState state,
      BuffTickScheduler buffs,
      long nowMs) {
    if (reader.remaining() < 6) {
      return;
    }
    int targetSerial = (int) reader.u32();
    if (!isOwnedBySession(session, targetSerial)) {
      warnOwnershipMismatch(OP_DETACH_BY_ID, session.playerSerial(), targetSerial);
      return;
    }
    String buffId = CombatReportValues.readWstrStrict(reader);
    if (buffId == null) {
      return;
    }
    int count = reader.remaining() >= 2 ? reader.u16() : 1;
    state.buffDetachCount += buffs.detachById(targetSerial, buffId, Math.max(1, count), nowMs);
  }

  private static void applyDetachBySerial(
      PacketReader reader, Session session, ActorReportState state, BuffTickScheduler buffs, long nowMs) {
    if (reader.remaining() < 8) {
      return;
    }
    int targetSerial = (int) reader.u32();
    int buffSerial = (int) reader.u32();
    if (!isOwnedBySession(session, targetSerial)) {
      warnOwnershipMismatch(OP_DETACH, session.playerSerial(), targetSerial);
      return;
    }
    if (buffs.detachBySerial(targetSerial, buffSerial, nowMs)) {
      state.buffDetachCount++;
    }
  }

  private static void applyDetachByCategory(
      PacketReader reader, Session session, ActorReportState state, BuffTickScheduler buffs, long nowMs) {
    if (reader.remaining() < 6) {
      return;
    }
    int targetSerial = (int) reader.u32();
    if (!isOwnedBySession(session, targetSerial)) {
      warnOwnershipMismatch(OP_DETACH_BY_CAT, session.playerSerial(), targetSerial);
      return;
    }
    String category = CombatReportValues.readWstrStrict(reader);
    if (category != null) {
      state.buffDetachCount += buffs.detachByCategory(targetSerial, category, nowMs);
    }
  }

  private static void applyRemoveFloor(
      PacketReader reader, Session session, ActorReportState state, BuffTickScheduler buffs) {
    if (reader.remaining() < 12) {
      return;
    }
    reader.u32();
    int creator = (int) reader.u32();
    int serial = (int) reader.u32();
    if (isOwnedBySession(session, creator) && buffs.removeFloor(creator, serial)) {
      state.floorOpCount++;
    } else if (!isOwnedBySession(session, creator)) {
      warnOwnershipMismatch(OP_REMOVE_FLOOR, session.playerSerial(), creator);
    }
  }

  private static void applyChangeFloor(
      PacketReader reader, Session session, ActorReportState state, BuffTickScheduler buffs) {
    if (reader.remaining() < 36) {
      return;
    }
    reader.u32();
    int creator = (int) reader.u32();
    int serial = (int) reader.u32();
    if (!isOwnedBySession(session, creator)) {
      warnOwnershipMismatch(OP_CHANGE_FLOOR, session.playerSerial(), creator);
      return;
    }
    float[] pos = readVec3(reader);
    float[] dir = readVec3(reader);
    if (CombatReportValues.isFiniteVec3(pos) && CombatReportValues.isFiniteVec3(dir)
        && buffs.updateFloor(creator, serial, pos[0], pos[1], pos[2], dir[0], dir[1], dir[2])) {
      state.floorOpCount++;
    }
  }

  private static void applyAddFloor(
      PacketReader reader, Session session, ActorReportState state, BuffTickScheduler buffs, long nowMs) {
    if (reader.remaining() < 18) {
      return;
    }
    reader.u32();
    int creator = (int) reader.u32();
    int serial = (int) reader.u32();
    if (!isOwnedBySession(session, creator)) {
      warnOwnershipMismatch(OP_ADD_FLOOR, session.playerSerial(), creator);
      return;
    }
    reader.u32();
    String infoId = CombatReportValues.readWstrStrict(reader);
    if (infoId == null || reader.remaining() < ADD_FLOOR_TAIL_BYTES_EMPTY_POINTS) {
      return;
    }
    reader.u32();
    reader.u32();
    long floorPointCount = reader.u32();
    if (floorPointCount != 0L) {
      return;
    }
    reader.bytes(24);
    float[] pos = readVec3(reader);
    float[] dir = readVec3(reader);
    reader.bytes(13);
    float dur = CombatReportValues.readFiniteF32(reader);
    if (!CombatReportValues.isFiniteVec3(pos) || !CombatReportValues.isFiniteVec3(dir)
        || !Float.isFinite(dur) || dur <= 0.0F) {
      return;
    }
    float clampedDur = Math.min(dur, MAX_FLOOR_DURATION_SEC);
    long durMs = Math.max(1L, Math.round(clampedDur * 1000.0D));
    long endMs = nowMs > Long.MAX_VALUE - durMs ? Long.MAX_VALUE - 1L : nowMs + durMs;
    if (buffs.tryAddFloor(new BuffTickScheduler.FloorEffect(
        creator, serial, infoId, pos[0], pos[1], pos[2], dir[0], dir[1], dir[2], endMs, true))) {
      state.floorOpCount++;
    }
  }

  static float[] readVec3(PacketReader reader) {
    return new float[] {
      CombatReportValues.readF32(reader),
      CombatReportValues.readF32(reader),
      CombatReportValues.readF32(reader)
    };
  }
  private static boolean handleStatusAndGaugeUplink(
      Database db, int opcode, byte[] body, Session session, ActorReportState state,
      BiConsumer<Integer, byte[]> emitter) {
    if (opcode == OP_DEADLY_GAUGE) {
      applyDeadlyGauge(body, session, state);
      return true;
    }
    if (opcode == OP_DAMAGE) {
      DamageReport report = decodeDamage(body);
      if (report != null && report.targetSerial() != report.attackerSerial()) {
        state.damageReportCount++;
      }
      return true;
    }
    if (opcode == OP_HEAL) {
      applyHeal(db, decodeHeal(body), session, state, emitter);
      return true;
    }
    if (opcode == OP_CHANGE_HP_RESULTS) {
      state.hpBatchCount += Math.min(MAX_BATCH_ENTRIES, CombatReportValues.readTrailingCount(body));
      return true;
    }
    if (opcode == OP_CHANGE_MP_RESULTS) {
      applyMpBatch(db, body, session, state);
      return true;
    }
    return false;
  }

  private static void applyDeadlyGauge(byte[] body, Session session, ActorReportState state) {
    if (body.length < 12) {
      return;
    }
    PacketReader reader = new PacketReader(body);
    int serial = (int) reader.u32();
    if (session != null && session.playerSerial() > 0 && serial != session.playerSerial()) {
      return;
    }
    long oldGauge = reader.u32();
    long newGauge = reader.u32();
    if (session != null && session.characterId() > 0) {
      long accepted =
          Phase8GameplayRouter.applyAuthoritativeDeadlyGaugeReport(
              session.characterId(), oldGauge, newGauge, MAX_GAUGE_STEP);
      if (accepted < 0L) {
        state.rejectedGaugeSpikes++;
        return;
      }
      state.deadlyGauge = (int) accepted;
      return;
    }
    long serverCurrent = Math.max(0L, state.deadlyGauge);
    if (newGauge < 0L
        || newGauge > Phase8GameplayRouter.SERVER_MAX_AWAKENING_GAUGE
        || newGauge - serverCurrent > MAX_GAUGE_STEP) {
      state.rejectedGaugeSpikes++;
      return;
    }
    state.deadlyGauge = (int) newGauge;
  }

  private static void clearAwakeningAndSpecialAttack(Database db, Session session, long nowMs) {
    if (session == null || session.characterId() <= 0) {
      return;
    }
    int charId = session.characterId();
    Phase8GameplayRouter.clearAwakeningState(charId);
    if (db != null) {
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      SpecialAttackStateService.resetActiveSession(dao, charId, nowMs);
    }
  }

  private static void applyHeal(
      Database db, HealReport report, Session session, ActorReportState state,
      BiConsumer<Integer, byte[]> emitter) {
    if (report == null) {
      return;
    }
    if (report.deltaHp() > 0L && state.dead) {
      FairPlayReportBridge.checkHeal(db, session, report.serial(), report.deltaHp(), true);
      return;
    }
    if (report.deltaHp() <= 0L) {
      return;
    }
    state.healReportCount++;
    if (session == null || report.serial() != (session.playerSerial() & 0xFFFFFFFFL)) {
      return;
    }
    Signal signal = FairPlayReportBridge.checkHeal(db, session, report.serial(), report.deltaHp(), false);
    if (!signal.allowedEvent() && FairPlayReportBridge.enforceReportsEnabled()) {
      return;
    }
    double maxHp = session.actorStatusValues().getOrDefault("MaxHp", 0.0);
    double curHp = session.combatPlayerHp();
    if (maxHp > 0.0 && curHp > 0.0) {
      session.combatPlayerHp(Math.min(maxHp, curHp + report.deltaHp()));
    }
  }

  private static void applyRebirthPose(
      Database db, byte[] body, Session session, ActorReportState state) {
    if (body.length < 28) {
      return;
    }
    PacketReader r = new PacketReader(body);
    int actorSerial = (int) r.u32();
    float[] pos = readVec3(r);
    float[] dir = readVec3(r);
    if (!CombatReportValues.isFiniteVec3(pos) || !CombatReportValues.isFiniteVec3(dir)) {
      FairPlayReportBridge.recordGeometryViolation(db, session);
      return;
    }
    if (!state.rebirthAuthorized) {
      FairPlayReportBridge.recordUnauthorizedRebirth(db, session, pos);
      return;
    }
    if (!FairPlayReportBridge.isWithinBounds(pos)) {
      FairPlayReportBridge.recordGeometryViolation(db, session);
      return;
    }
    if (session == null || session.playerSerial() <= 0 || actorSerial != session.playerSerial()) {
      FairPlayReportBridge.recordUnauthorizedRebirth(db, session, pos);
      return;
    }
    float[] anchor = resolveRebirthAnchor(session, state);
    if (anchor == null || !isWithinRebirthRadius(anchor, pos)) {
      FairPlayReportBridge.recordUnauthorizedRebirth(db, session, pos);
      return;
    }
    state.lastPosition = pos;
    state.lastDirection = dir;
    state.dead = false;
    state.rebirthAuthorized = false;
    state.deathPosition = null;
    session.scenePosition(pos);
    session.sceneDirection(dir);
    FairPlayReportBridge.recordWarp(session, pos);
  }

  private static float[] resolveRebirthAnchor(Session session, ActorReportState state) {
    if (CombatReportValues.isFiniteVec3(state.deathPosition)) {
      return state.deathPosition;
    }
    float[] scenePos = session.scenePosition();
    return CombatReportValues.isFiniteVec3(scenePos) ? scenePos : null;
  }

  private static boolean isWithinRebirthRadius(float[] anchor, float[] target) {
    double dx = (double) target[0] - anchor[0];
    double dy = Math.abs((double) target[1] - anchor[1]);
    double dz = (double) target[2] - anchor[2];
    return Math.hypot(dx, dz) <= MAX_REBIRTH_HORIZONTAL_RADIUS
        && dy <= MAX_REBIRTH_VERTICAL_DELTA;
  }

  private static void applyPositionSync(
      Database db,
      byte[] body,
      Session session,
      ActorReportState state,
      BiConsumer<Integer, byte[]> emitter) {
    if (body.length < 20) {
      return;
    }
    PacketReader r = new PacketReader(body);
    int serial = (int) r.u32();
    if (session != null && session.playerSerial() > 0 && serial != session.playerSerial()) {
      return;
    }
    float[] pos = new float[] {
        CombatReportValues.readF32(r), CombatReportValues.readF32(r), CombatReportValues.readF32(r)};
    long clientTs = r.u32();
    if (!CombatReportValues.isFiniteVec3(pos) || !FairPlayReportBridge.isWithinBounds(pos)) {
      FairPlayReportBridge.recordGeometryViolation(db, session);
      return;
    }
    Signal signal = FairPlayReportBridge.checkPosition(db, session, pos, clientTs);
    if (!signal.allowedEvent()) {
      maybeSendPositionPullback(session, signal, pos, clientTs, emitter);
      return;
    }
    state.lastPosition = pos;
    state.lastPositionTimestamp = (int) clientTs;
    if (session != null) {
      session.scenePosition(pos);
    }
  }

  private static void maybeSendPositionPullback(
      Session session,
      Signal signal,
      float[] rejectedPos,
      long clientTs,
      BiConsumer<Integer, byte[]> emitter) {
    if (session == null || session.playerSerial() <= 0) {
      return;
    }
    if (!FairPlayReportBridge.enforceReportsEnabled()
        && !FairPlayReportBridge.fairplayEnforceEnabled()) {
      return;
    }
    float[] anchor = FairPlayReportBridge.tryClaimPullbackAnchor(session, signal, rejectedPos);
    if (anchor == null) {
      return;
    }
    Packet pullback =
        org.jfzr.net.aoi.VillagePositionStream.encodePositionSync(
            session.playerSerial(), anchor, (int) Math.max(0L, clientTs));
    if (emitter != null) {
      emitter.accept(pullback.opcode(), pullback.body());
      return;
    }
    if (session.channel() != null && session.channel().isOpen()) {
      session.channel().writeAndFlush(pullback);
    }
  }

  private static void trackProjectileSerials(byte[] body, ActorReportState state, boolean add) {
    if (body.length < 8) {
      return;
    }
    PacketReader r = new PacketReader(body);
    r.u32(); // tag+type header
    int count = (int) Math.min(MAX_BATCH_ENTRIES, r.u32());
    for (int i = 0; i < count && r.remaining() >= 4; i++) {
      int serial = (int) r.u32();
      if (add) {
        state.activeProjectiles.add(serial);
      } else {
        state.activeProjectiles.remove(serial);
      }
    }
  }

  private static void applyMpBatch(
      Database db, byte[] body, Session session, ActorReportState state) {
    if (body.length < 8) {
      return;
    }
    PacketReader r = new PacketReader(body);
    r.u32();
    long rawCount = r.u32();
    if (rawCount <= 0L || rawCount > MAX_BATCH_ENTRIES || rawCount > r.remaining() / 8L) {
      return;
    }
    int count = (int) rawCount;
    state.mpBatchCount += count;
    if (session == null) {
      return;
    }
    boolean enforce = FairPlayReportBridge.enforceReportsEnabled();
    long totalPlayerDelta = 0L;
    long totalPlayerPositiveDelta = 0L;
    boolean hasPlayerEntry = false;
    int playerSerial = session.playerSerial();
    for (int i = 0; i < count; i++) {
      int serial = (int) r.u32();
      int deltaMp = (int) r.u32();
      if (serial == playerSerial) {
        totalPlayerDelta += deltaMp;
        if (deltaMp > 0) {
          totalPlayerPositiveDelta += deltaMp;
        }
        hasPlayerEntry = true;
      }
    }
    if (totalPlayerPositiveDelta > 0L) {
      int checkedDelta = (int) Math.min(Integer.MAX_VALUE, totalPlayerPositiveDelta);
      Signal signal = FairPlayReportBridge.checkMpDelta(db, session, playerSerial, checkedDelta);
      if (!signal.allowedEvent() && enforce) {
        return;
      }
    }
    double maxMp = session.actorStatusValues().getOrDefault("MaxMp", 0.0);
    double curMp = session.combatPlayerMp();
    if (hasPlayerEntry && maxMp > 0.0 && curMp >= 0.0) {
      session.combatPlayerMp(Math.clamp(curMp + totalPlayerDelta, 0.0, maxMp));
    }
  }

  private static String sessionKey(Session session) {
    return session == null ? "anonymous" : session.id();
  }
}
