// 【模块职责】解码客户端战斗报告并记录观察字段。
// 【上游入口与下游输出】四类战斗上报走结构化解码；实际命中回执由 StageCombatState 的独立入口负责。
// 【线程模型与不变量】报告不生成战果、回复或扣血，也不构成命中授权。
// 【安全修改指南（供人类与轻量 AI 阅读）】补字段只用已证原结构，保留截断及独立命中路径。

package org.jfzr.feature;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.P12ItemWireHelper;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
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
  private static final int DAMAGE_PREFIX_BYTES = 18;
  private static final int HEAL_PREFIX_BYTES = 13;
  private static final int MAX_GAUGE_STEP = 100;
  private static final int MAX_BATCH_ENTRIES = 256;
  private static final int FLOOR_KEY_TAG = 12769;
  private static final int FLOOR_KEY_TYPE = 54659;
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
    stateOf(session).rebirthAuthorized = true;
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
  }

  public static boolean supports(int opcode) {
    return ALL_STATUS_BUFF_ACTION_OPCODES.contains(opcode);
  }

  public static Packet encodeDropItemPacket(
      int dropSerial, int ownerSerial, P12ItemWireHelper.ItemData item, int npcRankType) {
    P12ConditionalS2cCodec.ActorData actor =
        P12ConditionalS2cCodec.ActorData.minimal(dropSerial, "DropActor", 4);
    return P12ConditionalS2cCodec.encodeDropItem(
        new P12ConditionalS2cCodec.DropItemData(actor, item != null, ownerSerial, item, npcRankType));
  }

  public static Packet encodeActionSyncPacket(P12ConditionalS2cCodec.ActionSyncData sync) {
    return P12ConditionalS2cCodec.encodeActionSync(P12ConditionalS2cCodec.OP_ACTION_SYNC, sync);
  }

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
    if (handleActionUplink(db, opcode, body, session, state)) {
      return true;
    }
    if (handleStageUplink(db, opcode, session, state, buffs, nowMs)) {
      return true;
    }
    if (handleBuffUplink(opcode, body, session, state, buffs, nowMs)) {
      return true;
    }
    return handleStatusAndGaugeUplink(db, opcode, body, session, state, emitter);
  }

  private static boolean handleActionUplink(
      Database db, int opcode, byte[] body, Session session, ActorReportState state) {
    switch (opcode) {
      case OP_REBIRTH_POS -> applyRebirthPose(db, body, session, state);
      case OP_START_AIR -> state.airActive = true;
      case OP_RESERVE_AIR -> state.airReserved = true;
      case OP_CANCEL_AIR -> {
        state.airActive = false;
        state.airReserved = false;
      }
      case OP_POSITION_SYNC -> applyPositionSync(db, body, session, state);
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
      Session session,
      ActorReportState state,
      BuffTickScheduler buffs,
      long nowMs) {
    switch (opcode) {
      case OP_LOCAL_DEAD -> handleLocalDead(session, state, buffs, nowMs);
      case OP_RENEW_SECTOR -> {
        state.sectorRenewals++;
        state.activeProjectiles.clear();
        clearOwnerFloors(session, buffs, nowMs);
        if (db != null) {
          StageG12LifecycleBridge.onSectorRenewed(db, session, state.sectorRenewals);
        }
      }
      case OP_STAGE_FAIL -> {
        state.stageFailed = true;
        if (db != null) {
          StageG12LifecycleBridge.onStageEnded(db, session);
        }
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

  private static void handleLocalDead(
      Session session, ActorReportState state, BuffTickScheduler buffs, long nowMs) {
    if (session == null || session.combatPlayerHp() > 0.0 || Double.isNaN(session.combatPlayerHp())) {
      return;
    }
    state.dead = true;
    float[] currentPos = session.scenePosition();
    if (currentPos != null && currentPos.length >= 3) {
      state.deathPosition = currentPos.clone();
    } else if (state.lastPosition != null && state.lastPosition.length >= 3) {
      state.deathPosition = state.lastPosition.clone();
    }
    if (session.playerSerial() > 0) {
      buffs.detachAll(session.playerSerial(), false, nowMs);
    }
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

  private static boolean handleBuffUplink(
      int opcode,
      byte[] body,
      Session session,
      ActorReportState state,
      BuffTickScheduler buffs,
      long nowMs) {
    int playerSerial = session == null ? 0 : session.playerSerial();
    PacketReader reader = new PacketReader(body);
    switch (opcode) {
      case OP_DETACH_ALL -> {
        if (playerSerial > 0 && reader.remaining() >= 5 && (int) reader.u32() == playerSerial) {
          state.buffDetachCount += buffs.detachAll(playerSerial, reader.u8() != 0, nowMs);
        }
      }
      case OP_DETACH_BY_ID -> {
        if (playerSerial > 0
            && reader.remaining() >= 6
            && (int) reader.u32() == playerSerial
            && CombatReportValues.readWstrStrict(reader) != null) {
          CombatFloorEffects.applyDetachById(new PacketReader(body), state, buffs, nowMs);
        }
      }
      case OP_DETACH -> {
        if (playerSerial > 0
            && reader.remaining() >= 8
            && (int) reader.u32() == playerSerial
            && buffs.detachBySerial(playerSerial, (int) reader.u32(), nowMs)) {
          state.buffDetachCount++;
        }
      }
      case OP_DETACH_BY_CAT -> {
        if (playerSerial > 0
            && reader.remaining() >= 6
            && (int) reader.u32() == playerSerial
            && CombatReportValues.readWstrStrict(reader) != null) {
          CombatFloorEffects.applyDetachByCategory(new PacketReader(body), state, buffs, nowMs);
        }
      }
      case OP_REMOVE_FLOOR -> handleRemoveFloor(body, reader, playerSerial, state, buffs);
      case OP_ADD_FLOOR -> handleAddFloorIsolated(reader, playerSerial);
      case OP_CHANGE_FLOOR -> handleChangeFloor(body, reader, playerSerial, state, buffs);
      default -> {
        return false;
      }
    }
    return true;
  }

  private static boolean consumeFloorKeyHeader(PacketReader reader) {
    return reader.remaining() >= 4
        && reader.u16() == FLOOR_KEY_TAG
        && reader.u16() == FLOOR_KEY_TYPE;
  }

  private static void handleRemoveFloor(
      byte[] body, PacketReader reader, int playerSerial, ActorReportState state, BuffTickScheduler buffs) {
    if (playerSerial <= 0 || !consumeFloorKeyHeader(reader) || reader.remaining() < 8) {
      return;
    }
    int alignedOffset = reader.position();
    if ((int) reader.u32() == playerSerial) {
      CombatFloorEffects.applyRemoveFloor(new PacketReader(body, alignedOffset), state, buffs);
    }
  }

  private static void handleAddFloorIsolated(PacketReader reader, int playerSerial) {
    if (playerSerial <= 0 || !consumeFloorKeyHeader(reader) || reader.remaining() < 8) {
      return;
    }
    int creator = (int) reader.u32();
    int serial = (int) reader.u32();
    if (creator != playerSerial) {
      log.warn("[combat] Rejected cross-owner OP_ADD_FLOOR creator={} player={}", creator, playerSerial);
      return;
    }
    log.debug(
        "[combat] Temporarily ignoring OP_ADD_FLOOR creator={} serial={} pending CombatFloorEffects fix",
        creator,
        serial);
  }

  private static void handleChangeFloor(
      byte[] body, PacketReader reader, int playerSerial, ActorReportState state, BuffTickScheduler buffs) {
    if (playerSerial <= 0 || !consumeFloorKeyHeader(reader) || reader.remaining() < 32) {
      return;
    }
    int alignedOffset = reader.position();
    if ((int) reader.u32() != playerSerial) {
      return;
    }
    reader.u32();
    for (int i = 0; i < 6; i++) {
      if (!Float.isFinite(CombatReportValues.readF32(reader))) {
        return;
      }
    }
    CombatFloorEffects.applyChangeFloor(new PacketReader(body, alignedOffset), state, buffs);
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
    if (body.length < 12 || session == null || session.playerSerial() <= 0) {
      return;
    }
    PacketReader reader = new PacketReader(body);
    if ((int) reader.u32() != session.playerSerial()) {
      return;
    }
    reader.u32();
    int newGauge = (int) reader.u32();
    long delta = (long) newGauge - (long) state.deadlyGauge;
    if (newGauge < 0 || delta > MAX_GAUGE_STEP) {
      state.rejectedGaugeSpikes++;
      return;
    }
    state.deadlyGauge = Math.min(SpecialAttackStateService.MAX_GAUGE, newGauge);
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
    if (body.length < 28 || session == null || session.playerSerial() <= 0) {
      return;
    }
    PacketReader r = new PacketReader(body);
    if ((int) r.u32() != session.playerSerial()) {
      return;
    }
    float[] pos = new float[] {
        CombatReportValues.readF32(r), CombatReportValues.readF32(r), CombatReportValues.readF32(r)};
    float[] dir = new float[] {
        CombatReportValues.readF32(r), CombatReportValues.readF32(r), CombatReportValues.readF32(r)};
    if (!Float.isFinite(pos[0]) || !Float.isFinite(pos[1]) || !Float.isFinite(pos[2])
        || !Float.isFinite(dir[0]) || !Float.isFinite(dir[1]) || !Float.isFinite(dir[2])) {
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
    state.lastPosition = pos;
    state.lastDirection = dir;
    state.dead = false;
    state.rebirthAuthorized = false;
    state.deathPosition = null;
    session.scenePosition(pos);
    session.sceneDirection(dir);
    FairPlayReportBridge.recordWarp(session, pos);
  }

  private static void applyPositionSync(
      Database db, byte[] body, Session session, ActorReportState state) {
    if (body.length < 20) {
      return;
    }
    PacketReader r = new PacketReader(body);
    r.u32();
    float[] pos = new float[] {
        CombatReportValues.readF32(r), CombatReportValues.readF32(r), CombatReportValues.readF32(r)};
    long clientTs = r.u32();
    Signal signal = FairPlayReportBridge.checkPosition(db, session, pos, clientTs);
    if (!signal.allowedEvent() && FairPlayReportBridge.enforceReportsEnabled()) {
      return;
    }
    state.lastPosition = pos;
    state.lastPositionTimestamp = (int) clientTs;
    if (session != null) {
      session.scenePosition(pos);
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
    boolean hasPlayerEntry = false;
    for (int i = 0; i < count; i++) {
      int serial = (int) r.u32();
      int deltaMp = (int) r.u32();
      Signal signal = FairPlayReportBridge.checkMpDelta(db, session, serial, deltaMp);
      if (!signal.allowedEvent() && enforce) {
        return;
      }
      if (serial == session.playerSerial()) {
        totalPlayerDelta += deltaMp;
        hasPlayerEntry = true;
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
