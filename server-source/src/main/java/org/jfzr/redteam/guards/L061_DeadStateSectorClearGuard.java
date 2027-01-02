// 【模块职责】提供无状态、线程安全的副本死亡态切扇区（0xD753）与通关结算（0x3BBF）防线胶囊，区分 -1.0 未初始化哨兵态并对齐 L056 白名单契约。
// 【上游入口与下游输出】供 StageSectorRouter.onChangeSector 与 StageClearRewards.handle 在解冻后 1 行接入，返回结构化 Decision 并限流记录审计日志。
// 【线程模型与不变量】无会话可变状态、仅只读访问 Session 公开 getter；放行存活态、城镇态、未选角态与 -1.0 哨兵态，支持系统属性紧急回退开关。
// 【安全修改指南（供人类与轻量 AI 阅读）】任何死亡态阈值或白名单契约调整须对照 CombatActionRouter.isBlockedByDeath 与 L056_DeadStateGateGuard，并运行 L061_DeadStateBypassTest 验证。
package org.jfzr.redteam.guards;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Zero-conflict dead-state guard capsule for sector switching ({@code 0xD753}) and dungeon clear
 * settlement ({@code 0x3BBF}) (L061).
 *
 * <p>Aligns with {@code CombatActionRouter.isBlockedByDeath} and {@link L056_DeadStateGateGuard}
 * while explicitly carving out the {@code -1.0} uninitialized HP sentinel written during stage
 * entry before {@code ActorEquipmentStatusSync} publishes {@code MaxHp}.
 */
public final class L061_DeadStateSectorClearGuard {
  private static final Logger log = LoggerFactory.getLogger(L061_DeadStateSectorClearGuard.class);

  public static final String ENABLED_PROPERTY = "jfzr.guard.l061.deadStateSectorClear";
  public static final String AUDIT_WINDOW_MS_PROPERTY = "jfzr.guard.l061.auditWindowMs";
  private static final long DEFAULT_AUDIT_WINDOW_MS = 5000L;
  private static final int MAX_AUDIT_TRACKED_OPCODES = 32;

  public static final double UNINITIALIZED_HP_SENTINEL = -1.0;

  public static final int OP_CHANGE_SECTOR = 0xD753;
  public static final int OP_STAGE_CLEAR = 0x3BBF;
  public static final String ROUTE_CHANGE_SECTOR = "stage.sector";
  public static final String ROUTE_STAGE_CLEAR = "stage.clear";

  public static final String REASON_GUARD_DISABLED = "GUARD_DISABLED";
  public static final String REASON_NO_SESSION = "NO_SESSION";
  public static final String REASON_PRE_CHARACTER = "PRE_CHARACTER";
  public static final String REASON_VILLAGE_STATE = "VILLAGE_STATE";
  public static final String REASON_UNINITIALIZED_HP = "UNINITIALIZED_HP_SENTINEL";
  public static final String REASON_ALIVE = "ALIVE";
  public static final String REASON_DEAD_SECTOR_DENY = "DEAD_STATE_SECTOR_CHANGE_DENY";
  public static final String REASON_DEAD_CLEAR_DENY = "DEAD_STATE_STAGE_CLEAR_DENY";

  private static final AtomicLong BLOCKED_HITS = new AtomicLong();
  private static final AtomicLong SECTOR_BLOCKED_HITS = new AtomicLong();
  private static final AtomicLong CLEAR_BLOCKED_HITS = new AtomicLong();
  private static final ConcurrentHashMap<Integer, AtomicLong> AUDIT_TIMESTAMPS =
      new ConcurrentHashMap<>();

  private L061_DeadStateSectorClearGuard() {}

  /** Structured guard evaluation result for audit logging and caller branching. */
  public record Decision(
      boolean allowed,
      boolean deadStateActive,
      String reasonCode,
      String detail,
      int opcode,
      String routeName) {

    public String opcodeHex() {
      return String.format("0x%04X", opcode & 0xFFFF);
    }
  }

  /** Returns whether the L061 dead-state sector/clear guard is enabled. */
  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty(ENABLED_PROPERTY, "true"));
  }

  /** Returns true only for the exact {@code -1.0} uninitialized combat HP sentinel. */
  public static boolean isUninitializedHpSentinel(double hp) {
    return Double.compare(hp, UNINITIALIZED_HP_SENTINEL) == 0;
  }

  /**
   * Returns true when the session is in an active dungeon dead state (selected character, outside
   * village, HP is {@code 0.0}, non-finite, or corrupted negative value other than {@code -1.0}).
   */
  public static boolean isDeadState(Session session) {
    if (session == null || session.characterId() <= 0 || session.villageEntry()) {
      return false;
    }
    double hp = session.combatPlayerHp();
    if (isUninitializedHpSentinel(hp)) {
      return false;
    }
    return !Double.isFinite(hp) || hp <= 0.0;
  }

  /**
   * Verifies contract alignment with {@link L056_DeadStateGateGuard#whitelistedOpcodes()}:
   * {@code 0xD753} and {@code 0x3BBF} must never be whitelisted, while revive ({@code 0xBF61}) and
   * return-to-village ({@code 0x943F}) remain allowed escape hatches.
   */
  public static boolean isAlignedWithL056Whitelist() {
    Set<Integer> whitelist = L056_DeadStateGateGuard.whitelistedOpcodes();
    return !whitelist.contains(OP_CHANGE_SECTOR)
        && !whitelist.contains(OP_STAGE_CLEAR)
        && whitelist.contains(L056_DeadStateGateGuard.OP_COMBAT_REVIVE)
        && whitelist.contains(L056_DeadStateGateGuard.OP_RETURN_VILLAGE);
  }

  /** Returns true if the opcode is an explicit L056 dead-state escape/lifecycle whitelist entry. */
  public static boolean isAllowedDeadStateEscapeOpcode(int opcode) {
    return L056_DeadStateGateGuard.whitelistedOpcodes().contains(opcode);
  }

  /** Evaluates whether {@code StageSectorRouter.onChangeSector} ({@code 0xD753}) may proceed. */
  public static Decision evaluateSectorChange(Session session) {
    return evaluate(
        session,
        OP_CHANGE_SECTOR,
        ROUTE_CHANGE_SECTOR,
        REASON_DEAD_SECTOR_DENY,
        "sector switch / cross-stage / tower advance blocked in dungeon dead state");
  }

  /** Evaluates whether {@code StageClearRewards.handle} ({@code 0x3BBF}) may proceed. */
  public static Decision evaluateStageClear(Session session) {
    return evaluate(
        session,
        OP_STAGE_CLEAR,
        ROUTE_STAGE_CLEAR,
        REASON_DEAD_CLEAR_DENY,
        "stage clear settlement (0x3BBF) blocked in dungeon dead state");
  }

  /**
   * One-line wiring entrypoint for {@code StageSectorRouter.onChangeSector} (covers normal sector
   * links, cross-stage transfer, and Chaos Tower {@code advanceTower}).
   *
   * @return {@code true} if the request must be rejected immediately, {@code false} to continue.
   */
  public static boolean shouldBlockSectorChange(Session session) {
    Decision decision = evaluateSectorChange(session);
    if (decision.allowed()) {
      return false;
    }
    recordBlockedAudit(session, decision);
    return true;
  }

  /**
   * One-line wiring entrypoint for {@code StageClearRewards.handle} (blocks {@code 0x3BBF} clear
   * settlement and {@code 0x2245} acknowledgement while dead).
   *
   * @return {@code true} if the request must be rejected immediately, {@code false} to continue.
   */
  public static boolean shouldBlockStageClear(Session session) {
    Decision decision = evaluateStageClear(session);
    if (decision.allowed()) {
      return false;
    }
    recordBlockedAudit(session, decision);
    return true;
  }

  /** Total blocked requests across both sector-change and stage-clear guards. */
  public static long blockedHits() {
    return BLOCKED_HITS.get();
  }

  /** Total blocked {@code 0xD753} sector-change / cross-stage requests. */
  public static long sectorChangeBlockedHits() {
    return SECTOR_BLOCKED_HITS.get();
  }

  /** Total blocked {@code 0x3BBF} stage-clear settlement requests. */
  public static long stageClearBlockedHits() {
    return CLEAR_BLOCKED_HITS.get();
  }

  /** Clears counters and audit rate-limiter state for deterministic tests. */
  public static void resetAuditStateForTest() {
    BLOCKED_HITS.set(0L);
    SECTOR_BLOCKED_HITS.set(0L);
    CLEAR_BLOCKED_HITS.set(0L);
    AUDIT_TIMESTAMPS.clear();
  }

  private static Decision evaluate(
      Session session, int opcode, String routeName, String denyReason, String denyDetail) {
    if (!isEnabled()) {
      return allow(REASON_GUARD_DISABLED, "L061 guard disabled via system property", opcode, routeName);
    }
    if (session == null) {
      return allow(REASON_NO_SESSION, "null session", opcode, routeName);
    }
    if (session.characterId() <= 0) {
      return allow(REASON_PRE_CHARACTER, "character not selected", opcode, routeName);
    }
    if (session.villageEntry()) {
      return allow(REASON_VILLAGE_STATE, "session in village", opcode, routeName);
    }
    double hp = session.combatPlayerHp();
    if (isUninitializedHpSentinel(hp)) {
      return allow(REASON_UNINITIALIZED_HP, "uninitialized combatPlayerHp (-1.0) sentinel", opcode, routeName);
    }
    if (!Double.isFinite(hp)) {
      return deny(denyReason, denyDetail + " (non-finite hp=" + hp + ")", opcode, routeName);
    }
    if (hp <= 0.0) {
      return deny(denyReason, denyDetail + " (hp=" + hp + ")", opcode, routeName);
    }
    return allow(REASON_ALIVE, "player alive", opcode, routeName);
  }

  private static void recordBlockedAudit(Session session, Decision decision) {
    long hits = BLOCKED_HITS.incrementAndGet();
    if (decision.opcode() == OP_CHANGE_SECTOR) {
      SECTOR_BLOCKED_HITS.incrementAndGet();
    } else if (decision.opcode() == OP_STAGE_CLEAR) {
      CLEAR_BLOCKED_HITS.incrementAndGet();
    }
    if (!tryAcquireAuditWindow(decision.opcode(), System.currentTimeMillis())) {
      return;
    }
    int charId = session == null ? -1 : session.characterId();
    double hp = session == null ? Double.NaN : session.combatPlayerHp();
    String stage = session == null ? "null" : session.currentStage();
    String sector = session == null ? "null" : session.combatSector();
    log.warn(
        "[L061-DeadStateSectorClear] blocked op={} route={} reason={} detail={} char={} stage={} sector={} hp={} hits={}",
        decision.opcodeHex(),
        decision.routeName(),
        decision.reasonCode(),
        decision.detail(),
        charId,
        stage,
        sector,
        hp,
        hits);
  }

  private static boolean tryAcquireAuditWindow(int opcode, long nowMs) {
    long windowMs = Math.max(0L, Long.getLong(AUDIT_WINDOW_MS_PROPERTY, DEFAULT_AUDIT_WINDOW_MS));
    if (windowMs == 0L) {
      return true;
    }
    if (AUDIT_TIMESTAMPS.size() >= MAX_AUDIT_TRACKED_OPCODES
        && !AUDIT_TIMESTAMPS.containsKey(opcode)) {
      return false;
    }
    AtomicLong slot =
        AUDIT_TIMESTAMPS.computeIfAbsent(opcode, ignored -> new AtomicLong(Long.MIN_VALUE));
    long previous = slot.get();
    if (previous != Long.MIN_VALUE && nowMs - previous < windowMs) {
      return false;
    }
    return slot.compareAndSet(previous, nowMs);
  }

  private static Decision allow(String reasonCode, String detail, int opcode, String routeName) {
    return new Decision(true, false, reasonCode, detail, opcode, routeName);
  }

  private static Decision deny(String reasonCode, String detail, int opcode, String routeName) {
    return new Decision(false, true, reasonCode, detail, opcode, routeName);
  }
}
