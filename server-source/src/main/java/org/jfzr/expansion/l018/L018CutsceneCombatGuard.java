// 【模块职责】在过场无敌锁期间阻断技能释放、弹道命中与伤害上报包，并生成 CombatConsistencyValidator 兼容风控信号。
// 【上游入口与下游输出】CombatActionRouter 战斗入口调用本守卫；读取 L018CutsceneLockManager 权威状态并输出 org.jfzr.fairplay.Signal 告警。
// 【线程模型与不变量】无锁原子计数搭配并发告警表，线程安全；非战斗协议不拦截，超时自动释放后立即恢复放行。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 L018CutsceneLockTest 与 server-source/build.py，保持操作码常量与 OpcodeCatalog 一致。

package org.jfzr.expansion.l018;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import org.jfzr.fairplay.CombatConsistencyValidator;
import org.jfzr.fairplay.Signal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L018CutsceneCombatGuard {
  private static final Logger log = LoggerFactory.getLogger(L018CutsceneCombatGuard.class);

  public static final int OP_USE_SKILL = 43422;
  public static final int OP_REQUEST_PROJECTILE_HIT = 42680;
  public static final int OP_COMBAT_REPORT_04B1 = 0x04B1;
  public static final int OP_COMBAT_REPORT_2F74 = 0x2F74;
  public static final int OP_COMBAT_REPORT_493E = 0x493E;
  public static final int OP_COMBAT_REPORT_8FBC = 0x8FBC;
  public static final int CUTSCENE_COMBAT_ALERT_WEIGHT = 85;

  private static final L018CutsceneCombatGuard SHARED =
      new L018CutsceneCombatGuard(L018CutsceneLockManager.shared());

  private final L018CutsceneLockManager lockManager;
  private final BiConsumer<Long, Signal> alertSink;
  private final ConcurrentHashMap<Long, AtomicLong> blockedByCharacter = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Long, Signal> lastAlertByCharacter = new ConcurrentHashMap<>();
  private final AtomicLong totalBlocked = new AtomicLong();

  public L018CutsceneCombatGuard() {
    this(L018CutsceneLockManager.shared(), null);
  }

  public L018CutsceneCombatGuard(L018CutsceneLockManager lockManager) {
    this(lockManager, null);
  }

  public L018CutsceneCombatGuard(
      L018CutsceneLockManager lockManager, BiConsumer<Long, Signal> alertSink) {
    this.lockManager = Objects.requireNonNull(lockManager, "lockManager");
    this.alertSink = alertSink;
  }

  public static L018CutsceneCombatGuard shared() {
    return SHARED;
  }

  public static boolean isGuardedCombatOpcode(int opcode) {
    return switch (opcode) {
      case OP_USE_SKILL,
          OP_REQUEST_PROJECTILE_HIT,
          OP_COMBAT_REPORT_04B1,
          OP_COMBAT_REPORT_2F74,
          OP_COMBAT_REPORT_493E,
          OP_COMBAT_REPORT_8FBC -> true;
      default -> false;
    };
  }

  public boolean allowCombatPacket(long characterId, int opcode, long nowMs) {
    if (characterId <= 0L || !isGuardedCombatOpcode(opcode)) {
      return true;
    }
    if (!lockManager.isInvincible(characterId, nowMs)) {
      return true;
    }
    Signal alert = new Signal(Signal.Kind.PHASE, CUTSCENE_COMBAT_ALERT_WEIGHT, opcode, 0.0, false);
    blockedByCharacter.computeIfAbsent(characterId, ignored -> new AtomicLong()).incrementAndGet();
    lastAlertByCharacter.put(characterId, alert);
    totalBlocked.incrementAndGet();
    emitAlert(characterId, opcode, alert);
    return false;
  }

  public Signal verifyInvincibilityWindow(long characterId, long nowMs) {
    Optional<L018CutsceneLockManager.CutsceneLock> active =
        lockManager.activeLock(characterId, nowMs);
    if (active.isEmpty()) {
      return Signal.OK;
    }
    long deadline = active.get().hardDeadlineMs();
    return CombatConsistencyValidator.health(
        100L, 100L, 0L, 0L, deadline, nowMs, L018CutsceneLockManager.MAX_HARD_TIMEOUT_MS);
  }

  public long blockedCount(long characterId) {
    AtomicLong counter = blockedByCharacter.get(characterId);
    return counter == null ? 0L : counter.get();
  }

  public long totalBlockedCount() {
    return totalBlocked.get();
  }

  public Optional<Signal> lastAlert(long characterId) {
    return Optional.ofNullable(lastAlertByCharacter.get(characterId));
  }

  public void clearAlerts(long characterId) {
    blockedByCharacter.remove(characterId);
    lastAlertByCharacter.remove(characterId);
  }

  private void emitAlert(long characterId, int opcode, Signal alert) {
    log.warn(
        "[l018][fairplay] Blocked combat packet during cutscene lock charId={} opcode=0x{} signal={}",
        characterId,
        Integer.toHexString(opcode).toUpperCase(),
        alert);
    if (alertSink != null) {
      alertSink.accept(characterId, alert);
    }
  }
}
