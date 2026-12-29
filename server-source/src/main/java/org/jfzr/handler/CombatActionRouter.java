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
import org.jfzr.combat.ai.MonsterAiScheduler;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.game.MonsterExperienceSync;
import org.jfzr.game.MonsterLootSync;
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
    double mpBefore = clientSession.combatPlayerMp();
    if (clientSession.stageRoom().combat().useSkill(
        clientSession, payload, game.ctx.nativeLaunches(), game.ctx.skillBlessings(),
        change -> game.ctx.sendPacket(clientSession, change))) {
      int skillHash = StageCombatState.readU32Static(payload, 0);
      double mpAfter = clientSession.combatPlayerMp();
      long spentMp = mpBefore > 0.0 && mpAfter >= 0.0 && mpBefore >= mpAfter
          ? Math.round(mpBefore - mpAfter) : 0L;
      long cooldownMs = resolveSkillCooldownMs(game.ctx, skillHash);
      org.jfzr.fairplay.FairPlayReportBridge.checkSkillCast(
          game.ctx.database(), clientSession, skillHash, cooldownMs, spentMp);
      game.ctx.sendPacket(
          clientSession,
          new Packet(
              8730,
              org.jfzr.protocol.StatusBundleCodec.build(
                  clientSession.playerSerial(),
                  java.util.Map.of("Mp", clientSession.combatPlayerMp()))));
      if (game.ctx.authoredPractice() != null) {
        clientSession.stageRoom().scheduleAuthoredPractice(game.ctx.authoredPractice());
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

  static void onStageReward(GameHandler game, Session clientSession, Packet packet) {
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

  public static HitDropAuditSnapshot auditProjectileHit(
      Session clientSession, byte[] payload, MonsterAiScheduler.AttackWindowSnapshot attackWindow) {
    if (clientSession == null) {
      return HitDropAuditSnapshot.EMPTY;
    }
    ProjectileHitCounts counts = parseProjectileHitCounts(payload, clientSession.playerSerial());
    var window = attackWindow == null ? MonsterAiScheduler.AttackWindowSnapshot.EMPTY : attackWindow;
    IncomingHitAuditState state =
        HIT_DROP_AUDITS.computeIfAbsent(clientSession, ignored -> new IncomingHitAuditState());
    synchronized (state) {
      return updateHitDropAudit(clientSession, state, counts, window);
    }
  }

  public static void clearHitDropAudit(Session clientSession) {
    if (clientSession != null) {
      HIT_DROP_AUDITS.remove(clientSession);
    }
  }

  private static HitDropAuditSnapshot updateHitDropAudit(Session session, IncomingHitAuditState state,
      ProjectileHitCounts counts, MonsterAiScheduler.AttackWindowSnapshot window) {
    Object room = session.stageRoom();
    if (state.roomRef.get() != room || window.hitWindowCount() < state.baselineAttackCount) {
      state.roomRef = new WeakReference<>(room);
      state.baselineAttackCount = state.baselineWindowMs = state.fromPlayerSinceReset = 0L;
      state.lastAlertMs = Long.MIN_VALUE;
    }
    state.reportedFromPlayer += counts.fromPlayer();
    state.reportedToPlayer += counts.toPlayer();
    if (counts.toPlayer() > 0) {
      state.baselineAttackCount = window.hitWindowCount();
      state.baselineWindowMs = window.lastWindowMs();
      state.fromPlayerSinceReset = 0L;
      state.lastAlertMs = Long.MIN_VALUE;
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
      log.warn(
          "[combat][audit] 0xA6B8 疑似受击掉包免伤 session={} charId={} serial={} attackWindows={} "
              + "fromPlayer={} toPlayer={} spanMs={} alerts={}",
          session.id(), session.characterId(), session.playerSerial(), unreported,
          state.fromPlayerSinceReset, state.reportedToPlayer, spanMs, state.alertCount);
    }
    return new HitDropAuditSnapshot(state.alertCount, state.reportedFromPlayer, state.reportedToPlayer, unreported);
  }

  public static byte[] capProjectileHitBody(byte[] body) {
    if (body == null || body.length < 12) {
      return body;
    }
    if (StageCombatState.readU32Static(body, 0) != PROJECTILE_HIT_MAGIC) {
      return body;
    }
    long claimedHits = Integer.toUnsignedLong(StageCombatState.readU32Static(body, 4));
    int availableHits =
        Math.max(
            0,
            (body.length - PROJECTILE_HIT_HEADER_BYTES - PROJECTILE_HIT_TAIL_BYTES)
                / PROJECTILE_HIT_ENTRY_BYTES);
    if (claimedHits <= MAX_HITS_PER_PACKET && availableHits <= MAX_HITS_PER_PACKET) {
      return body;
    }
    int cappedHits = (int) Math.min(claimedHits, MAX_HITS_PER_PACKET);
    int cappedLength = Math.min(body.length, PROJECTILE_HIT_MAX_BYTES);
    log.warn(
        "[combat] 0xA6B8 单包命中条数超限 claimed={} available={} max={} len={} → 裁剪至 {} 条/{}B",
        new Object[] {
          claimedHits, availableHits, MAX_HITS_PER_PACKET, body.length, cappedHits, cappedLength
        });
    byte[] trimmed = Arrays.copyOf(body, cappedLength);
    trimmed[4] = (byte) (cappedHits & 0xFF);
    trimmed[5] = (byte) ((cappedHits >>> 8) & 0xFF);
    trimmed[6] = (byte) ((cappedHits >>> 16) & 0xFF);
    trimmed[7] = (byte) ((cappedHits >>> 24) & 0xFF);
    return trimmed;
  }

  static void onProjectileHit(GameHandler game, Session clientSession, Packet packet) {
    org.jfzr.combat.CombatFeedbackSync.start(game.ctx, clientSession);
    byte[] payload = capProjectileHitBody(packet.body());
    auditProjectileHit(
        clientSession,
        payload,
        MonsterAiScheduler.latestAttackWindowSnapshot(clientSession.playerSerial()));
    int onHitReport =
        clientSession
            .stageRoom()
            .combat()
            .onHitReport(
                clientSession,
                payload,
                (number, out) ->
                    game.ctx.sendPacket(clientSession, new Packet(number, out)));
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
    if (GameHandler.OFFICIAL_ONLY) {
      log.info(
          "[Game] \uff08Phase 1\uff1a\u8df3\u8fc7\u81ea\u52a0\u5e27"
              + " 0x3D5E/0x43D1\uff0c\u89e6\u53d1={}\uff09",
          trigger);
      return;
    }

    game.ctx.sendPacket(
        clientSession, new Packet(15710, CombatHandler.buildSectorClear(0, "", false)));
    game.ctx.sendPacket(
        clientSession,
        new Packet(17361, CombatHandler.buildEnableWarpGate(CombatHandler.WARP_GATE_RESULT)));
    String currentStage = clientSession.currentStage();
    List<String> sectors =
        currentStage == null ? List.of() : game.ctx.stageInfos().sectors(currentStage);
    if (!sectors.isEmpty()
        && sectors.stream()
            .allMatch(
                sectorId ->
                    clientSession
                        .clearedSectors()
                        .contains(currentStage + "/" + sectorId))) {
      game.questSync.stageEvent(clientSession, true, true);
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
