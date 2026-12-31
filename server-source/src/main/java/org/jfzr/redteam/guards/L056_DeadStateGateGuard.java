// 【模块职责】提供无状态、线程安全的副本死亡态中心门禁胶囊，按默认拒绝加显式白名单阻断死亡态越权协议与位置预处理。
// 【上游入口与下游输出】供 GameHandler.dispatchTarget() 在进入 Preparation.POSITION 与子路由前调用，返回结构化 Decision 并限流记录审计日志。
// 【线程模型与不变量】无会话可变状态、仅读 Session 公开 getter；死亡态严格禁止 Preparation.POSITION，支持系统属性级紧急回退开关。
// 【安全修改指南（供人类与轻量 AI 阅读）】任何白名单增删须逐条对照原版复活/放弃副本时序，改动后运行 L056_DeadStateSmuggleTest 验证 727 全表矩阵。
package org.jfzr.redteam.guards;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Zero-conflict dead-state center gate guard capsule (L056).
 *
 * <p>When a session has selected a character ({@code characterId > 0}), is outside village ({@code
 * !villageEntry}), and is in dead state ({@code combatPlayerHp <= 0.0} or non-finite), only
 * explicitly registered Kritika dead-state lifecycle/revive/chat/heartbeat opcodes are permitted,
 * and {@link Preparation#POSITION} preprocessing is always forbidden.
 */
public final class L056_DeadStateGateGuard {
  private static final Logger log = LoggerFactory.getLogger(L056_DeadStateGateGuard.class);

  public static final String ENABLED_PROPERTY = "jfzr.guard.l056.deadStateGate";
  public static final String AUDIT_WINDOW_MS_PROPERTY = "jfzr.guard.l056.auditWindowMs";
  private static final long DEFAULT_AUDIT_WINDOW_MS = 5000L;
  private static final int MAX_AUDIT_TRACKED_OPCODES = 256;

  // Heartbeat / clock sync & clean disconnect
  public static final int OP_REQUEST_SERVER_TIME = 0xAA5B;
  public static final int OP_LOGOFF = 0x7B9C;

  // Revive & native death-state acknowledgement sequence
  public static final int OP_COMBAT_REVIVE = 0xBF61;
  public static final int OP_PVP_REQUEST_REVIVE = 0x73F9;
  public static final int OP_LOCAL_PLAYER_DEAD = 0x0C5D;
  public static final int OP_STAGE_FAIL = 0xEB58;

  // Abandon dungeon / return to village
  public static final int OP_RETURN_VILLAGE = 0x943F;

  // Party & channel/input control frames (read-only info, safe leave, input command reset)
  public static final int OP_PARTY_REQUEST_MY_INFO = 0x4063;
  public static final int OP_PARTY_REQUEST_INFO = 0xC3A1;
  public static final int OP_PARTY_LEAVE = 0xF0B6;
  public static final int OP_GATEWAY_COMMAND_RESET = 0x97DB;

  public static final String REASON_GUARD_DISABLED = "GUARD_DISABLED";
  public static final String REASON_NO_SESSION = "NO_SESSION";
  public static final String REASON_PRE_CHARACTER = "PRE_CHARACTER";
  public static final String REASON_VILLAGE_STATE = "VILLAGE_STATE";
  public static final String REASON_ALIVE = "ALIVE";
  public static final String REASON_DEAD_WHITELIST_ALLOW = "DEAD_STATE_WHITELIST_ALLOW";
  public static final String REASON_DEAD_POSITION_FORBIDDEN = "DEAD_STATE_POSITION_PREP_FORBIDDEN";
  public static final String REASON_DEAD_DENY = "DEAD_STATE_DEFAULT_DENY";

  private static final Map<Integer, String> WHITELIST_REASONS = buildWhitelistReasons();
  private static final Set<Integer> WHITELIST_OPCODES =
      Collections.unmodifiableSet(WHITELIST_REASONS.keySet());

  private static final AtomicLong BLOCKED_HITS = new AtomicLong();
  private static final ConcurrentHashMap<Integer, AtomicLong> AUDIT_TIMESTAMPS =
      new ConcurrentHashMap<>();

  private L056_DeadStateGateGuard() {}

  /** Structured gate evaluation result for audit logging and caller branching. */
  public record Decision(
      boolean allowed,
      boolean deadStateActive,
      boolean positionPreparationAllowed,
      String reasonCode,
      String detail,
      int opcode,
      String routeName) {

    public String opcodeHex() {
      return String.format("0x%04X", opcode & 0xFFFF);
    }
  }

  /** Returns whether the L056 guard is enabled (supports live property-based emergency rollback). */
  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty(ENABLED_PROPERTY, "true"));
  }

  /** Returns true when the session is in dungeon dead state requiring strict whitelist gating. */
  public static boolean isDeadState(Session session) {
    if (session == null || session.characterId() <= 0 || session.villageEntry()) {
      return false;
    }
    double hp = session.combatPlayerHp();
    return !(hp > 0.0);
  }

  /** Returns the immutable set of explicitly whitelisted dead-state C2S opcodes. */
  public static Set<Integer> whitelistedOpcodes() {
    return WHITELIST_OPCODES;
  }

  /** Returns the immutable map of whitelisted opcodes to their protocol-sequence justifications. */
  public static Map<Integer, String> whitelistReasons() {
    return WHITELIST_REASONS;
  }

  /** Evaluates whether a packet is allowed without knowing the route's Preparation stage. */
  public static Decision evaluate(Session session, int opcode, String routeName) {
    return evaluate(session, opcode, routeName, null);
  }

  /**
   * Evaluates whether a packet is allowed, explicitly forbidding {@link Preparation#POSITION}
   * preprocessing while the session is in dead state.
   */
  public static Decision evaluate(
      Session session, int opcode, String routeName, Preparation preparation) {
    String safeRoute = normalizeRoute(routeName);
    if (!isEnabled()) {
      return allow(false, true, REASON_GUARD_DISABLED, "L056 guard disabled via system property",
          opcode, safeRoute);
    }
    if (session == null) {
      return allow(false, true, REASON_NO_SESSION, "null session", opcode, safeRoute);
    }
    if (session.characterId() <= 0) {
      return allow(false, true, REASON_PRE_CHARACTER, "character not selected", opcode, safeRoute);
    }
    if (session.villageEntry()) {
      return allow(false, true, REASON_VILLAGE_STATE, "session in village", opcode, safeRoute);
    }
    if (session.combatPlayerHp() > 0.0) {
      return allow(false, true, REASON_ALIVE, "player alive", opcode, safeRoute);
    }
    return evaluateDeadState(opcode, safeRoute, preparation);
  }

  /**
   * One-line wiring entrypoint for {@code GameHandler.dispatchTarget()} before L543.
   *
   * @return {@code true} if the packet must be dropped immediately (before {@code
   *     Preparation.POSITION} and any child router), {@code false} if dispatch may continue.
   */
  public static boolean shouldBlockAndAudit(
      Session session, int opcode, String routeName, Preparation preparation) {
    Decision decision = evaluate(session, opcode, routeName, preparation);
    if (decision.allowed()) {
      return false;
    }
    recordBlockedAudit(session, decision);
    return true;
  }

  /** Total blocked packets recorded by {@link #shouldBlockAndAudit} in this JVM lifetime. */
  public static long blockedHits() {
    return BLOCKED_HITS.get();
  }

  /** Clears audit rate-limiter timestamps (intended for deterministic unit tests). */
  public static void resetAuditStateForTest() {
    BLOCKED_HITS.set(0L);
    AUDIT_TIMESTAMPS.clear();
  }

  private static Decision evaluateDeadState(
      int opcode, String safeRoute, Preparation preparation) {
    if (preparation == Preparation.POSITION) {
      return deny(
          REASON_DEAD_POSITION_FORBIDDEN,
          "Preparation.POSITION preprocessing is forbidden in dead state",
          opcode,
          safeRoute);
    }
    String whitelistDetail = WHITELIST_REASONS.get(opcode);
    if (whitelistDetail != null) {
      return allow(
          true,
          false,
          REASON_DEAD_WHITELIST_ALLOW,
          whitelistDetail,
          opcode,
          safeRoute);
    }
    return deny(
        REASON_DEAD_DENY,
        "non-whitelisted C2S opcode blocked while combatPlayerHp <= 0.0",
        opcode,
        safeRoute);
  }

  private static void recordBlockedAudit(Session session, Decision decision) {
    long hits = BLOCKED_HITS.incrementAndGet();
    if (!tryAcquireAuditWindow(decision.opcode(), System.currentTimeMillis())) {
      return;
    }
    log.warn(
        "[L056-DeadStateGate] blocked op={} route={} reason={} detail={} char={} hp={} hits={}",
        decision.opcodeHex(),
        decision.routeName(),
        decision.reasonCode(),
        decision.detail(),
        session == null ? -1 : session.characterId(),
        session == null ? Double.NaN : session.combatPlayerHp(),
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
    AtomicLong slot = AUDIT_TIMESTAMPS.computeIfAbsent(opcode, ignored -> new AtomicLong(Long.MIN_VALUE));
    long previous = slot.get();
    if (previous != Long.MIN_VALUE && nowMs - previous < windowMs) {
      return false;
    }
    return slot.compareAndSet(previous, nowMs);
  }

  private static Decision allow(
      boolean deadStateActive,
      boolean positionPrepAllowed,
      String reasonCode,
      String detail,
      int opcode,
      String routeName) {
    return new Decision(
        true, deadStateActive, positionPrepAllowed, reasonCode, detail, opcode, routeName);
  }

  private static Decision deny(String reasonCode, String detail, int opcode, String routeName) {
    return new Decision(false, true, false, reasonCode, detail, opcode, routeName);
  }

  private static String normalizeRoute(String routeName) {
    if (routeName == null || routeName.isBlank()) {
      return "unknown";
    }
    return routeName;
  }

  private static Map<Integer, String> buildWhitelistReasons() {
    Map<Integer, String> map = new LinkedHashMap<>();
    map.put(OP_REQUEST_SERVER_TIME, "heartbeat/clock sync (ToServer::SessionSystem::RequestServerTime)");
    map.put(OP_LOGOFF, "clean disconnect/logoff (ToServer::SessionSystem::LogOff)");
    map.put(OP_COMBAT_REVIVE, "dungeon revive via free/daily/stone (ReviveSync 0xBF61->0x4B14)");
    map.put(OP_PVP_REQUEST_REVIVE, "PvP arena revive (ToServer::PvpSystem::RequestRevive)");
    map.put(OP_LOCAL_PLAYER_DEAD, "native dead-state confirmation & buff/awakening clear (LocalPlayerDead)");
    map.put(OP_STAGE_FAIL, "native dungeon fail/abandon acknowledgement (StageSystem::StageFail)");
    map.put(OP_RETURN_VILLAGE, "abandon dungeon & return to village (StageLifecycleRouter::onReturnVillage)");
    map.put(OP_PARTY_REQUEST_MY_INFO, "read-only party member status query (PartySystem::RequestMyPartyInfo)");
    map.put(OP_PARTY_REQUEST_INFO, "read-only party detail query (PartySystem::RequestPartyInfo)");
    map.put(OP_PARTY_LEAVE, "leave party while downed (PartySystem::Leave)");
    map.put(OP_GATEWAY_COMMAND_RESET, "channel/input command reset control frame (ClearInputCommandReset)");
    return Collections.unmodifiableMap(map);
  }
}
