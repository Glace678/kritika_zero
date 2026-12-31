// 【模块职责】技能输入、命中、战斗掉落与关卡结算。
// 【上游入口与下游输出】游戏会话分派器调用本域；使用原有消息、服务和存储接口。
// 【线程模型与不变量】按实际命中和原有前摇结算，不能读玩家按键预测。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改行为前用 ZenithDispatchRegression 与对应玩家场景核对。
package org.jfzr.handler;

import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.combat.HitFeedbackValidator;
import org.jfzr.combat.ai.MonsterAiScheduler;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.game.GameContext;
import org.jfzr.game.MonsterExperienceSync;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.game.QuestSceneSync;
import org.jfzr.game.ReviveSync;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import static org.jfzr.handler.GameHandler.log;
import static org.jfzr.handler.OpcodeCatalog.*;

public final class CombatActionRouter {
  @FunctionalInterface
  public interface CombatReportListener {
    void onCombatUplink(GameContext context, Session session, Packet packet);
  }

  private static volatile CombatReportListener combatReportListener;

  public static void setCombatReportListener(CombatReportListener listener) {
    combatReportListener = listener;
  }

  public static CombatReportListener getCombatReportListener() {
    return combatReportListener;
  }

  public static void clearCombatReportListener() {
    combatReportListener = null;
  }

  static void register(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    index.game("combat.report", CombatActionRouter::onCombatReport,
        OP_COMBAT_REPORT_04B1, OP_COMBAT_REPORT_2F74, OP_COMBAT_REPORT_493E, OP_COMBAT_REPORT_8FBC);
    index.game("combat.presentation", CombatActionRouter::onCombatRecordOnly,
        OP_CHANGE_STATUS, OP_START_STATUS_DELTA, OP_COMBAT_PRESENTATION_BF6A, OP_SKILL_ACTION_SYNC);
    index.game("combat.cast", CombatActionRouter::applySkillAndPublishMana, OP_USE_SKILL);
    index.game("combat.revive", (h, s, p) -> ReviveSync.handle(h.ctx, s, p.body()), OP_COMBAT_REVIVE);
    index.game("combat.contact", CombatActionRouter::onProjectileHit, OP_REQUEST_PROJECTILE_HIT);
  }

  private static void onCombatReport(GameHandler game, Session session, Packet packet) {
    GameContext ctx = game == null ? null : game.ctx;
    if (session != null
        && packet != null
        && (packet.opcode() == OP_COMBAT_REPORT_04B1
            || packet.opcode() == OP_COMBAT_REPORT_8FBC)) {
      double authoritativeHp = session.combatPlayerHp();
      double authoritativeMp = session.combatPlayerMp();
      try {
        org.jfzr.feature.P12CombatReports.handle(ctx, session, packet);
      } finally {
        session.combatPlayerHp(authoritativeHp);
        session.combatPlayerMp(authoritativeMp);
      }
    } else {
      org.jfzr.feature.P12CombatReports.handle(ctx, session, packet);
    }
    forwardToReportListener(ctx, session, packet);
  }

  static void applySkillAndPublishMana(GameHandler game, Session clientSession, Packet packet) throws Exception {
    final byte[] payload;
    try {
      payload = org.jfzr.protocol.NativeRequestEnvelope.payload(packet, 18, 2048);
    } catch (IllegalArgumentException malformedFrame) {
      return;
    }
    GameContext ctx = game == null ? null : game.ctx;
    if (clientSession == null) {
      return;
    }
    int skillHash = StageCombatState.readU32Static(payload, 0);
    long cooldownMs = resolveSkillCooldownMs(ctx, skillHash);
    long mpCost = resolveSkillMpCost(ctx, clientSession, skillHash);
    org.jfzr.fairplay.Signal castSignal =
        org.jfzr.fairplay.FairPlayReportBridge.checkSkillCast(
            ctx == null ? null : ctx.database(), clientSession, skillHash, cooldownMs, mpCost);
    if (!castSignal.allowedEvent()
        && org.jfzr.fairplay.FairPlayReportBridge.enforceReportsEnabled()) {
      return;
    }
    if (ctx == null) {
      return;
    }
    double hpBefore = clientSession.combatPlayerHp();
    if (clientSession.stageRoom().combat().useSkill(
        clientSession, payload, ctx.nativeLaunches(), ctx.skillBlessings(),
        change -> ctx.sendPacket(clientSession, change))) {
      double mpAfter = clientSession.combatPlayerMp();
      double hpAfter = clientSession.combatPlayerHp();
      Map<String, Double> resourceSync;
      if (hpBefore != hpAfter && Double.isFinite(hpAfter) && hpAfter >= 0.0) {
        resourceSync = java.util.Map.of("Mp", mpAfter, "Hp", hpAfter);
      } else {
        resourceSync = java.util.Map.of("Mp", mpAfter);
      }
      ctx.sendPacket(
          clientSession,
          new Packet(
              8730,
              org.jfzr.protocol.StatusBundleCodec.build(
                  clientSession.playerSerial(),
                  resourceSync)));
      if (ctx.authoredPractice() != null) {
        clientSession.stageRoom().scheduleAuthoredPractice(ctx.authoredPractice());
      }
    }
  }

  static long resolveSkillCooldownMs(GameContext ctx, int skillHash) {
    if (ctx == null || ctx.config() == null) {
      return 0L;
    }
    String root = ctx.config().effectiveResourceRoot();
    if (root == null || root.isBlank()) {
      return 0L;
    }
    return org.jfzr.combat.SkillCast.cooldownMillis(java.nio.file.Path.of(root), skillHash);
  }

  static long resolveSkillMpCost(GameContext ctx, Session clientSession, int skillHash) {
    if (ctx == null || ctx.config() == null) {
      return 0L;
    }
    String root = ctx.config().effectiveResourceRoot();
    if (root == null || root.isBlank()) {
      return 0L;
    }
    double maxMp = clientSession == null
        ? 0d
        : clientSession.actorStatusValues().getOrDefault("MaxMp", 0d);
    return org.jfzr.combat.SkillCast.mpCost(java.nio.file.Path.of(root), skillHash, maxMp);
  }

  private static boolean isBlockedByDeath(Session clientSession) {
    return clientSession == null
        || (!clientSession.villageEntry() && clientSession.combatPlayerHp() == 0.0);
  }

  static void onStageReward(GameHandler game, Session clientSession, Packet packet) {
    if (isBlockedByDeath(clientSession)) {
      return;
    }
    var tower = clientSession.stageRoom().combat().tower();
    if (tower != null) {
      tower.reserveServiceSlot(clientSession);
    }

    game.stageSettlement.claim(clientSession, packet.body());
    if (tower != null) {
      tower.publishService(game.ctx, clientSession);
    }
  }

  static void onRequestAdditionalNpcPop(GameHandler game, Session clientSession, Packet packet) {
    if (isBlockedByDeath(clientSession)) {
      return;
    }
    clientSession.stageRoom().waves().handle(game.ctx, clientSession, packet);
  }

  static CharacterDao.Character charOf(GameHandler game, Session session) {
    int characterId = session.characterId();
    if (characterId <= 0) {
      return null;
    }
    try {
      return game.ctx.characters().findById(characterId);
    } catch (IllegalStateException storageFailure) {
      log.warn("[Game] Selected character {} could not be read", characterId, storageFailure);
      return null;
    }
  }

  static void onDestroyActors(GameHandler game, Session clientSession, Packet packet) {
    if (isBlockedByDeath(clientSession)) {
      return;
    }
    var combat = clientSession.stageRoom().combat();
    int[] numbers = combat.isBossSector(clientSession) && combat.settlementDone()
        ? combat.aliveSerials() : new int[0];
    byte[] destroyActorsReply = CombatHandler.buildDestroyActorsReply(packet.body(), numbers);
    if (numbers.length > 0) {
      combat.markDestroyed(numbers);
      log.info("[Game]   ★领主区剩余小怪 {} 只已并入 BOSS 销毁应答：{}", numbers.length, Arrays.toString(numbers));
    }

    if (destroyActorsReply != null) {
      if (GameHandler.OFFICIAL_ONLY) {
        log.info("[combat] （Phase 1：跳过自加帧 0xF7C0 DestroyActors 应答 {}B）", destroyActorsReply.length);
      } else {
        game.ctx.sendPacket(clientSession, new Packet(63424, destroyActorsReply));
      }
    }

    boolean enabled = notifyDestroyedActors(clientSession, combat, packet.body());
    game.questSync.drainDeaths(clientSession);
    MonsterLootSync.drain(game.ctx, clientSession);
    MonsterExperienceSync.drain(game.ctx, clientSession);
    if (clientSession.monsterDeathOpenedDoor()) {
      clientSession.monsterDeathOpenedDoor(false);
      enabled = true;
    }

    if (enabled) {
      if (combat.isBossSector(clientSession)) {
        log.info("[combat] ★领主区清场 ⇒ 不发送回退门；下发结算（0xBA2A）");
      } else if (GameHandler.OFFICIAL_ONLY) {
        log.info("[combat] （Phase 1：跳过自加帧 0x3D5E SectorClear + 0x43D1 EnableWarpGate）");
      } else {
        sendWarpGateOpen(game, clientSession, "0x8C56");
      }
    }

    sendStageClearSettlement(game, clientSession);
  }

  private static boolean notifyDestroyedActors(
      Session clientSession, StageCombatState combat, byte[] body) {
    if (body == null || body.length < 12) {
      return false;
    }
    int count =
        Math.min(CombatHandler.readU32Static(body, 4), Math.max(0, (body.length - 8 - 8 - 3) / 4));
    boolean enabled = false;
    for (int localIndex = 0; localIndex < count; localIndex++) {
      if (combat.onActorDestroyed(
          clientSession, CombatHandler.readU32Static(body, 8 + localIndex * 4))) {
        enabled = true;
      }
    }
    return enabled;
  }

  public static final int MAX_HITS_PER_PACKET = 32;
  public static final long HIT_DROP_MIN_ATTACK_WINDOWS = 6L;
  public static final long HIT_DROP_MIN_WINDOW_SPAN_MS = 5_000L;
  public static final long HIT_DROP_ALERT_COOLDOWN_MS = 10_000L;
  private static final int PROJECTILE_HIT_MAGIC = 960267203;
  private static final int PROJECTILE_HIT_HEADER_BYTES = 8;
  private static final int PROJECTILE_HIT_ENTRY_BYTES = 109;
  private static final int PROJECTILE_HIT_TAIL_BYTES = 3;
  private static final int PROJECTILE_HIT_MAX_BYTES =
      PROJECTILE_HIT_HEADER_BYTES
          + MAX_HITS_PER_PACKET * PROJECTILE_HIT_ENTRY_BYTES
          + PROJECTILE_HIT_TAIL_BYTES;
  private static final WeakHashMap<Session, HitFeedbackValidator> SESSION_HIT_GUARDS = new WeakHashMap<>();

  public record ProjectileHitCounts(int fromPlayer, int toPlayer) {}

  public record HitDropAuditSnapshot(
      long alertCount, long reportedFromPlayer, long reportedToPlayer, long unreportedAttackWindows) {
    public static final HitDropAuditSnapshot EMPTY = new HitDropAuditSnapshot(0L, 0L, 0L, 0L);
  }

  private static final class IncomingHitAuditState {
    WeakReference<Object> roomRef = new WeakReference<>(null);
    long baselineAttackCount, baselineWindowMs, fromPlayerSinceReset;
    long reportedFromPlayer, reportedToPlayer, alertCount;
    long lastAlertMs = Long.MIN_VALUE;
    boolean hitDropBlocked;
  }

  private static final Map<Session, IncomingHitAuditState> HIT_DROP_AUDITS =
      Collections.synchronizedMap(new WeakHashMap<>());

  public static ProjectileHitCounts parseProjectileHitCounts(byte[] payload, int playerSerial) {
    if (payload == null || payload.length < 12 || playerSerial <= 0
        || StageCombatState.readU32Static(payload, 0) != PROJECTILE_HIT_MAGIC) {
      return new ProjectileHitCounts(0, 0);
    }
    int available = Math.max(0, (payload.length - PROJECTILE_HIT_HEADER_BYTES - PROJECTILE_HIT_TAIL_BYTES)
        / PROJECTILE_HIT_ENTRY_BYTES);
    int hitCount = (int) Math.min(Integer.toUnsignedLong(StageCombatState.readU32Static(payload, 4)), available);
    int fromPlayer = 0;
    int toPlayer = 0;
    for (int i = 0; i < hitCount; i++) {
      int hitOffset = PROJECTILE_HIT_HEADER_BYTES + i * PROJECTILE_HIT_ENTRY_BYTES;
      int targetSerial = StageCombatState.readU32Static(payload, hitOffset + 8);
      int attackerSerial = StageCombatState.readU32Static(payload, hitOffset + 12);
      if (targetSerial != attackerSerial && attackerSerial == playerSerial) {
        fromPlayer++;
      } else if (targetSerial != attackerSerial && targetSerial == playerSerial) {
        toPlayer++;
      }
    }
    return new ProjectileHitCounts(fromPlayer, toPlayer);
  }

  @Deprecated
  public static HitDropAuditSnapshot auditProjectileHit(
      Session clientSession, byte[] payload, MonsterAiScheduler.AttackWindowSnapshot attackWindow) {
    if (clientSession == null) {
      return HitDropAuditSnapshot.EMPTY;
    }
    ProjectileHitCounts counts = parseProjectileHitCounts(payload, clientSession.playerSerial());
    return auditProjectileHitInternal(
        null, clientSession, counts.fromPlayer(), counts.toPlayer(), attackWindow, false);
  }

  public static HitDropAuditSnapshot auditProjectileHit(
      Database db,
      Session clientSession,
      int fromPlayer,
      int verifiedToPlayer,
      MonsterAiScheduler.AttackWindowSnapshot attackWindow) {
    return auditProjectileHitInternal(
        db, clientSession, fromPlayer, verifiedToPlayer, attackWindow, true);
  }

  private static HitDropAuditSnapshot auditProjectileHitInternal(
      Database db,
      Session clientSession,
      int fromPlayer,
      int toPlayer,
      MonsterAiScheduler.AttackWindowSnapshot attackWindow,
      boolean allowUnblock) {
    if (clientSession == null) {
      return HitDropAuditSnapshot.EMPTY;
    }
    ProjectileHitCounts counts =
        new ProjectileHitCounts(Math.max(0, fromPlayer), Math.max(0, toPlayer));
    var window =
        attackWindow == null ? MonsterAiScheduler.AttackWindowSnapshot.EMPTY : attackWindow;
    IncomingHitAuditState state =
        HIT_DROP_AUDITS.computeIfAbsent(clientSession, ignored -> new IncomingHitAuditState());
    HitDropAuditSnapshot snapshot;
    boolean alerted;
    synchronized (state) {
      long alertsBefore = state.alertCount;
      snapshot = updateHitDropAudit(clientSession, state, counts, window, allowUnblock);
      alerted = snapshot.alertCount() > alertsBefore;
    }
    if (alerted) {
      FairPlayReportBridge.checkProtocolMessage(
          db,
          clientSession,
          EconomyAndProtocolValidator.Scene.STAGE,
          EconomyAndProtocolValidator.Scene.STAGE,
          snapshot.unreportedAttackWindows(),
          HIT_DROP_MIN_ATTACK_WINDOWS - 1L);
    }
    return snapshot;
  }

  public static boolean isHitDropBlocked(Session clientSession) {
    if (clientSession == null) {
      return false;
    }
    IncomingHitAuditState state = HIT_DROP_AUDITS.get(clientSession);
    if (state == null) {
      return false;
    }
    synchronized (state) {
      if (state.roomRef.get() != clientSession.stageRoom()) {
        state.hitDropBlocked = false;
        return false;
      }
      return state.hitDropBlocked;
    }
  }

  public static void clearHitDropAudit(Session clientSession) {
    if (clientSession != null) {
      HIT_DROP_AUDITS.remove(clientSession);
    }
  }

  private static HitDropAuditSnapshot updateHitDropAudit(Session session, IncomingHitAuditState state,
      ProjectileHitCounts counts, MonsterAiScheduler.AttackWindowSnapshot window, boolean allowUnblock) {
    Object room = session.stageRoom();
    if (state.roomRef.get() != room || window.hitWindowCount() < state.baselineAttackCount) {
      state.roomRef = new WeakReference<>(room);
      state.baselineAttackCount = state.baselineWindowMs = state.fromPlayerSinceReset = 0L;
      state.lastAlertMs = Long.MIN_VALUE;
      state.hitDropBlocked = false;
    }
    int effectiveToPlayer = (!allowUnblock && state.hitDropBlocked) ? 0 : counts.toPlayer();
    state.reportedFromPlayer += counts.fromPlayer();
    state.reportedToPlayer += effectiveToPlayer;
    if (effectiveToPlayer > 0) {
      state.baselineAttackCount = window.hitWindowCount();
      state.baselineWindowMs = window.lastWindowMs();
      state.fromPlayerSinceReset = 0L;
      state.lastAlertMs = Long.MIN_VALUE;
      state.hitDropBlocked = false;
      return new HitDropAuditSnapshot(state.alertCount, state.reportedFromPlayer, state.reportedToPlayer, 0L);
    }
    state.fromPlayerSinceReset += counts.fromPlayer();
    long unreported = Math.max(0L, window.hitWindowCount() - state.baselineAttackCount);
    long originMs = state.baselineAttackCount == 0L ? window.firstWindowMs() : state.baselineWindowMs;
    long spanMs = Math.max(0L, window.lastWindowMs() - originMs);
    boolean cooled = state.lastAlertMs == Long.MIN_VALUE
        || window.lastWindowMs() - state.lastAlertMs >= HIT_DROP_ALERT_COOLDOWN_MS;
    if (counts.fromPlayer() > 0 && unreported >= HIT_DROP_MIN_ATTACK_WINDOWS
        && spanMs >= HIT_DROP_MIN_WINDOW_SPAN_MS && cooled) {
      state.alertCount++;
      state.lastAlertMs = window.lastWindowMs();
      if (FairPlayReportBridge.enforceReportsEnabled()) {
        state.hitDropBlocked = true;
      }
      log.warn(
          "[combat][audit] 0xA6B8 疑似受击掉包免伤 session={} charId={} serial={} attackWindows={} "
              + "fromPlayer={} toPlayer={} spanMs={} alerts={}",
          session.id(), session.characterId(), session.playerSerial(), unreported,
          state.fromPlayerSinceReset, state.reportedToPlayer, spanMs, state.alertCount);
    }
    return new HitDropAuditSnapshot(state.alertCount, state.reportedFromPlayer, state.reportedToPlayer, unreported);
  }

  public static byte[] capProjectileHitBody(byte[] body) {
    if (body == null || body.length < 12 || StageCombatState.readU32Static(body, 0) != PROJECTILE_HIT_MAGIC) {
      return body;
    }
    long claimedHits = Integer.toUnsignedLong(StageCombatState.readU32Static(body, 4));
    int availableHits = Math.max(0, (body.length - PROJECTILE_HIT_HEADER_BYTES - PROJECTILE_HIT_TAIL_BYTES) / PROJECTILE_HIT_ENTRY_BYTES);
    int inspectHits = (int) Math.min(Math.min(claimedHits, MAX_HITS_PER_PACKET), availableHits);
    if (inspectHits > 1) {
      byte[] deduped = dedupProjectileHitEntries(body, claimedHits, availableHits, inspectHits);
      if (deduped != null) {
        return deduped;
      }
    }
    if (claimedHits <= MAX_HITS_PER_PACKET && availableHits <= MAX_HITS_PER_PACKET) {
      return body;
    }
    int cappedHits = (int) Math.min(claimedHits, MAX_HITS_PER_PACKET);
    int cappedLength = Math.min(body.length, PROJECTILE_HIT_MAX_BYTES);
    log.warn("[combat] 0xA6B8 单包命中条数超限 claimed={} available={} max={} len={} → 裁剪至 {} 条/{}B",
        new Object[] {claimedHits, availableHits, MAX_HITS_PER_PACKET, body.length, cappedHits, cappedLength});
    byte[] trimmed = Arrays.copyOf(body, cappedLength);
    writeU32(trimmed, 4, cappedHits);
    return trimmed;
  }

  public static byte[] filterProjectileHitRate(Session session, byte[] body, long nowNanos) {
    if (session == null || body == null || body.length < 12
        || StageCombatState.readU32Static(body, 0) != PROJECTILE_HIT_MAGIC) {
      return body;
    }
    long claimedHits = Integer.toUnsignedLong(StageCombatState.readU32Static(body, 4));
    int availableHits = Math.max(0, (body.length - PROJECTILE_HIT_HEADER_BYTES - PROJECTILE_HIT_TAIL_BYTES) / PROJECTILE_HIT_ENTRY_BYTES);
    int inspectHits = (int) Math.min(Math.min(claimedHits, MAX_HITS_PER_PACKET), availableHits);
    if (inspectHits <= 0) {
      return body;
    }
    HitFeedbackValidator guard;
    synchronized (SESSION_HIT_GUARDS) {
      guard = SESSION_HIT_GUARDS.computeIfAbsent(session, ignored -> new HitFeedbackValidator());
    }
    int playerSerial = session.playerSerial();
    var room = session.stageRoom();
    StageCombatState combat = room == null ? null : room.combat();
    boolean hasRoomEntities = combat != null && combat.hasAnyKnownCombatEntity();
    boolean[] keep = new boolean[inspectHits];
    int keptHits = 0;
    for (int i = 0; i < inspectHits; i++) {
      int hitOffset = PROJECTILE_HIT_HEADER_BYTES + i * PROJECTILE_HIT_ENTRY_BYTES;
      int targetSerial = StageCombatState.readU32Static(body, hitOffset + 8);
      int attackerSerial = StageCombatState.readU32Static(body, hitOffset + 12);
      if (isEligibleProjectileHitPair(combat, hasRoomEntities, playerSerial, attackerSerial, targetSerial)
          && guard.claimPair(attackerSerial, targetSerial, nowNanos)) {
        keep[i] = true;
        keptHits++;
      }
    }
    if (keptHits == inspectHits) {
      return body;
    }
    log.warn("[combat] 0xA6B8 会话同目标高频命中过滤 hits={} → 保留 {} 条", new Object[] {inspectHits, keptHits});
    return repackProjectileHits(body, inspectHits, keep, keptHits);
  }

  private static boolean isEligibleProjectileHitPair(
      StageCombatState combat, boolean hasRoomEntities, int playerSerial, int attackerSerial, int targetSerial) {
    if (attackerSerial <= 0 || targetSerial <= 0 || attackerSerial == targetSerial) {
      return false;
    }
    if (playerSerial > 0) {
      boolean fromPlayer = attackerSerial == playerSerial;
      boolean toPlayer = targetSerial == playerSerial;
      if (fromPlayer == toPlayer) {
        return false;
      }
      int peerSerial = fromPlayer ? targetSerial : attackerSerial;
      return !hasRoomEntities || combat.hasKnownCombatEntity(peerSerial);
    }
    return !hasRoomEntities
        || combat.hasKnownCombatEntity(attackerSerial)
        || combat.hasKnownCombatEntity(targetSerial);
  }

  private static byte[] dedupProjectileHitEntries(byte[] body, long claimedHits, int availableHits, int inspectHits) {
    long[] seenPairs = new long[inspectHits];
    boolean[] keep = new boolean[inspectHits];
    int seenCount = 0;
    int keptHits = 0;
    for (int i = 0; i < inspectHits; i++) {
      int hitOffset = PROJECTILE_HIT_HEADER_BYTES + i * PROJECTILE_HIT_ENTRY_BYTES;
      int targetSerial = StageCombatState.readU32Static(body, hitOffset + 8);
      int attackerSerial = StageCombatState.readU32Static(body, hitOffset + 12);
      if (targetSerial == 0 && attackerSerial == 0) {
        keep[i] = true;
        keptHits++;
        continue;
      }
      long pairKey = (((long) attackerSerial) << 32) | (targetSerial & 0xFFFFFFFFL);
      if (!containsLong(seenPairs, seenCount, pairKey)) {
        seenPairs[seenCount++] = pairKey;
        keep[i] = true;
        keptHits++;
      }
    }
    if (keptHits == inspectHits) {
      return null;
    }
    byte[] repacked = repackProjectileHits(body, inspectHits, keep, keptHits);
    log.warn("[combat] 0xA6B8 单包同目标去重 claimed={} available={} → 保留 {} 条/{}B",
        new Object[] {claimedHits, availableHits, keptHits, repacked.length});
    return repacked;
  }

  private static boolean containsLong(long[] values, int count, long target) {
    for (int i = 0; i < count; i++) {
      if (values[i] == target) {
        return true;
      }
    }
    return false;
  }

  private static byte[] repackProjectileHits(byte[] body, int inspectHits, boolean[] keep, int keptHits) {
    byte[] out = new byte[PROJECTILE_HIT_HEADER_BYTES + keptHits * PROJECTILE_HIT_ENTRY_BYTES + PROJECTILE_HIT_TAIL_BYTES];
    System.arraycopy(body, 0, out, 0, 4);
    writeU32(out, 4, keptHits);
    int dstOffset = PROJECTILE_HIT_HEADER_BYTES;
    for (int i = 0; i < inspectHits; i++) {
      if (keep[i]) {
        System.arraycopy(body, PROJECTILE_HIT_HEADER_BYTES + i * PROJECTILE_HIT_ENTRY_BYTES, out, dstOffset, PROJECTILE_HIT_ENTRY_BYTES);
        dstOffset += PROJECTILE_HIT_ENTRY_BYTES;
      }
    }
    System.arraycopy(body, body.length - PROJECTILE_HIT_TAIL_BYTES, out, dstOffset, PROJECTILE_HIT_TAIL_BYTES);
    return out;
  }

  private static void writeU32(byte[] out, int offset, int value) {
    out[offset] = (byte) (value & 0xFF);
    out[offset + 1] = (byte) ((value >>> 8) & 0xFF);
    out[offset + 2] = (byte) ((value >>> 16) & 0xFF);
    out[offset + 3] = (byte) ((value >>> 24) & 0xFF);
  }

  public static byte[] stripFromPlayerHits(byte[] payload, int playerSerial) {
    if (payload == null || payload.length < 12 || playerSerial <= 0
        || StageCombatState.readU32Static(payload, 0) != PROJECTILE_HIT_MAGIC) {
      return payload;
    }
    long claimedHits = Integer.toUnsignedLong(StageCombatState.readU32Static(payload, 4));
    int availableHits = Math.max(0,
        (payload.length - PROJECTILE_HIT_HEADER_BYTES - PROJECTILE_HIT_TAIL_BYTES)
            / PROJECTILE_HIT_ENTRY_BYTES);
    int inspectHits = (int) Math.min(Math.min(claimedHits, MAX_HITS_PER_PACKET), availableHits);
    if (inspectHits <= 0) {
      return payload;
    }
    boolean[] keep = new boolean[inspectHits];
    int keptHits = 0;
    for (int i = 0; i < inspectHits; i++) {
      int hitOffset = PROJECTILE_HIT_HEADER_BYTES + i * PROJECTILE_HIT_ENTRY_BYTES;
      int targetSerial = StageCombatState.readU32Static(payload, hitOffset + 8);
      int attackerSerial = StageCombatState.readU32Static(payload, hitOffset + 12);
      if (targetSerial != attackerSerial && targetSerial == playerSerial) {
        keep[i] = true;
        keptHits++;
      }
    }
    if (keptHits == inspectHits && claimedHits == inspectHits) {
      return payload;
    }
    return repackProjectileHits(payload, inspectHits, keep, keptHits);
  }

  private static boolean isEmptyProjectileHitPayload(byte[] payload) {
    return payload == null
        || payload.length < PROJECTILE_HIT_HEADER_BYTES
        || StageCombatState.readU32Static(payload, 0) != PROJECTILE_HIT_MAGIC
        || StageCombatState.readU32Static(payload, 4) == 0;
  }

  private static double effectivePlayerHp(Session clientSession) {
    double hp = clientSession.combatPlayerHp();
    if (hp >= 0.0) {
      return hp;
    }
    double maxHp = clientSession.actorStatusValues().getOrDefault("MaxHp", -1.0);
    return Double.isFinite(maxHp) && maxHp > 0.0 ? maxHp : hp;
  }

  private static boolean isPlayerDamageFrame(int opcode, byte[] out, int playerSerial) {
    return opcode == 59254
        && playerSerial > 0
        && out != null
        && out.length >= 4
        && StageCombatState.readU32Static(out, 0) == playerSerial;
  }

  static void onProjectileHit(GameHandler game, Session clientSession, Packet packet) {
    byte[] payload = filterProjectileHitRate(clientSession, capProjectileHitBody(packet.body()), System.nanoTime());
    if (payload != null && payload.length >= PROJECTILE_HIT_HEADER_BYTES
        && StageCombatState.readU32Static(payload, 0) == PROJECTILE_HIT_MAGIC
        && StageCombatState.readU32Static(payload, 4) == 0) {
      return;
    }
    int playerSerial = clientSession.playerSerial();
    ProjectileHitCounts rawCounts = parseProjectileHitCounts(payload, playerSerial);
    if (FairPlayReportBridge.enforceReportsEnabled() && isHitDropBlocked(clientSession)) {
      payload = stripFromPlayerHits(payload, playerSerial);
      if (isEmptyProjectileHitPayload(payload)) {
        return;
      }
    }
    double hpBefore = effectivePlayerHp(clientSession);
    double[] observedHp = {hpBefore};
    int[] verifiedFrames = {0};
    org.jfzr.combat.CombatFeedbackSync.start(game.ctx, clientSession);
    int onHitReport =
        CombatHandler.onHitReport(
            clientSession,
            payload,
            (number, out) -> {
              if (isPlayerDamageFrame(number, out, playerSerial)) {
                double currentHp = clientSession.combatPlayerHp();
                if (Double.isFinite(observedHp[0])
                    && Double.isFinite(currentHp)
                    && currentHp < observedHp[0]) {
                  verifiedFrames[0]++;
                  observedHp[0] = currentHp;
                }
              }
              game.ctx.sendPacket(clientSession, new Packet(number, out));
            });
    double hpAfter = effectivePlayerHp(clientSession);
    int verifiedToPlayer = verifiedFrames[0];
    if (verifiedToPlayer == 0
        && Double.isFinite(hpBefore)
        && Double.isFinite(hpAfter)
        && hpAfter < hpBefore) {
      verifiedToPlayer = 1;
    }
    auditProjectileHit(
        game.ctx.database(),
        clientSession,
        rawCounts.fromPlayer(),
        verifiedToPlayer,
        MonsterAiScheduler.latestAttackWindowSnapshot(playerSerial));
    org.jfzr.combat.CombatFeedbackSync.flush(game.ctx, clientSession);
    game.questSync.drainDeaths(clientSession);
    MonsterLootSync.drain(game.ctx, clientSession);
    MonsterExperienceSync.drain(game.ctx, clientSession);
    clientSession.combatHits(clientSession.combatHits() + onHitReport);
    log.info(
        "[combat] 0xA6B8 命中上报 len={} → 下发 0xE776 {} 次（累计 {}）",
        new Object[] {packet.bodyLength(), onHitReport, clientSession.combatHits()});
    if (clientSession.monsterDeathOpenedDoor()) {
      clientSession.monsterDeathOpenedDoor(false);
      sendWarpGateOpen(game, clientSession, "0xE776 HP\u5f52\u96f6");
    }

    if (clientSession.stageRoom().combat().towerWaveDue()) {
      for (Packet mob : clientSession.stageRoom().combat().tower().spawn(clientSession, true)) {
        game.ctx.sendPacket(clientSession, mob);
      }
    }
    sendStageClearSettlement(game, clientSession);
  }

  static void sendStageClearSettlement(GameHandler game, Session clientSession) {
    var room = clientSession.stageRoom();
    var combat = room.combat();
    long epoch = combat.settlementEpoch();
    room.runOnOwner(() -> settleOnOwner(game, clientSession, combat, epoch));
  }

  static void settleOnOwner(
      GameHandler game, Session clientSession, org.jfzr.protocol.StageCombatState state, long epoch) {
    long claim = state.reserveSettlement(epoch);
    if (claim < 0) {
      return;
    }

    var tower = state.tower();
    if (tower != null) {
      try {
        tower.prepareSettlement(game.ctx, clientSession);
      } catch (RuntimeException ex) {
        state.retrySettlement(claim);
        log.warn("[tower] reward preparation deferred; current settlement remains pending", ex);
        return;
      }
    }
    game.questSync.stageEvent(clientSession, true, allSectorsCleared(game, clientSession));
    game.stageSettlement.open(clientSession);
  }

  private static boolean allSectorsCleared(GameHandler game, Session clientSession) {
    String currentStage = clientSession.currentStage();
    if (currentStage == null || currentStage.isBlank()) {
      return false;
    }
    List<String> sectors = game.ctx.stageInfos().sectors(currentStage);
    String currentSector = clientSession.combatSector();
    return !sectors.isEmpty()
        && sectors.stream()
            .allMatch(
                sectorId ->
                    sectorId.equals(currentSector)
                        || clientSession.clearedSectors().contains(currentStage + "/" + sectorId));
  }

  static void sendWarpGateOpen(GameHandler game, Session clientSession, String trigger) {
    sendWarpGateOpen(game, clientSession, trigger, true);
  }

  static void sendWarpGateOpen(
      GameHandler game, Session clientSession, String trigger, boolean freshClear) {
    if (GameHandler.OFFICIAL_ONLY) {
      log.info(
          "[Game] \uff08Phase 1\uff1a\u8df3\u8fc7\u81ea\u52a0\u5e27"
              + " 0x3D5E/0x43D1\uff0c\u89e6\u53d1={}\uff09",
          trigger);
      return;
    }

    String moviePath = QuestSceneSync.sectorClearMoviePath(game.ctx, clientSession, freshClear);
    game.ctx.sendPacket(
        clientSession, new Packet(15710, CombatHandler.buildSectorClear(0, moviePath, false)));
    game.ctx.sendPacket(
        clientSession,
        new Packet(17361, CombatHandler.buildEnableWarpGate(CombatHandler.WARP_GATE_RESULT)));
    if (freshClear) {
      String currentStage = clientSession.currentStage();
      List<String> sectors =
          currentStage == null ? List.of() : game.ctx.stageInfos().sectors(currentStage);
      boolean allCleared =
          !sectors.isEmpty()
              && sectors.stream()
                  .allMatch(
                      sectorId ->
                          clientSession
                              .clearedSectors()
                              .contains(currentStage + "/" + sectorId));
      if (allCleared) {
        game.questSync.stageEvent(clientSession, true, true);
      } else {
        game.questSync.dispatchSectorCinematic(clientSession, true);
      }
    }

    log.info(
        "[Game] ★★★已下发 0x3D5E SectorClear + 0x43D1 EnableWarpGate（开门，触发={}）",
        trigger);
  }

  static void onCombatRecordOnly(GameHandler game, Session clientSession, Packet packet) {
    log.info(
        "[combat] 0x{} uplink len={}",
        Integer.toHexString(packet.opcode()).toUpperCase(),
        packet.bodyLength());
    forwardToReportListener(game.ctx, clientSession, packet);
  }

  private static void forwardToReportListener(GameContext ctx, Session session, Packet packet) {
    CombatReportListener listener = combatReportListener;
    if (listener == null) {
      return;
    }
    try {
      listener.onCombatUplink(ctx, session, packet);
    } catch (RuntimeException ex) {
      log.warn(
          "[combat] report listener failed for 0x{}: {}",
          Integer.toHexString(packet.opcode()).toUpperCase(),
          ex.getMessage());
    }
  }

  static void onPlayerStatusDelta(GameHandler game, Session clientSession, Packet packet) {
    clientSession
        .stageRoom()
        .combat()
        .onPlayerStatusDelta(
            clientSession,
            "0x" + Integer.toHexString(packet.opcode()).toUpperCase(),
            (number, payload) -> game.ctx.sendPacket(clientSession, new Packet(number, payload)));
  }
}
