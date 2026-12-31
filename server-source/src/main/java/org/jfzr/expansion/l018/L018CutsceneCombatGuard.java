// 【模块职责】在过场无敌锁期间阻断技能释放、弹道命中与伤害上报包，并生成 CombatConsistencyValidator 兼容风控信号。
// 【上游入口与下游输出】CombatActionRouter 战斗入口调用本守卫；读取 L018CutsceneLockManager_PR869 权威状态并输出 org.jfzr.fairplay.Signal 告警。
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
import org.jfzr.feature.P12CombatReports;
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
  public static final int OP_STAGE_DESTROY = 0x8C56;
  public static final int OP_CHANGE_STATUS = 2522;
  public static final int OP_START_STATUS_DELTA = 29041;
  public static final int OP_COMBAT_PRESENTATION_BF6A = 0xBF6A;
  public static final int OP_SKILL_ACTION_SYNC = 16108;
  public static final int OP_COMBAT_REVIVE = 0xBF61;
  public static final int CUTSCENE_COMBAT_ALERT_WEIGHT = 85;

  private static final L018CutsceneCombatGuard SHARED =
      new L018CutsceneCombatGuard(L018CutsceneLockManager_PR869.shared());

  private final L018CutsceneLockManager_PR869 lockManager;
  private final BiConsumer<Long, Signal> alertSink;
  private final ConcurrentHashMap<Long, AtomicLong> blockedByCharacter = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Long, Signal> lastAlertByCharacter = new ConcurrentHashMap<>();
  private final AtomicLong totalBlocked = new AtomicLong();

  public L018CutsceneCombatGuard(L018CutsceneLockManager_PR869 lockManager) {
    this(lockManager, null);
  }

  public L018CutsceneCombatGuard(
      L018CutsceneLockManager_PR869 lockManager, BiConsumer<Long, Signal> alertSink) {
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
          OP_COMBAT_REPORT_8FBC,
          OP_STAGE_DESTROY,
          OP_CHANGE_STATUS,
          OP_START_STATUS_DELTA,
          OP_COMBAT_PRESENTATION_BF6A,
          OP_SKILL_ACTION_SYNC,
          OP_COMBAT_REVIVE,
          P12CombatReports.OP_REBIRTH_POS,
          P12CombatReports.OP_START_AIR,
          P12CombatReports.OP_RESERVE_AIR,
          P12CombatReports.OP_CANCEL_AIR,
          P12CombatReports.OP_VILLAGE_ACTION,
          P12CombatReports.OP_HIT_EVENT_OPT,
          P12CombatReports.OP_EVENT_OPT,
          P12CombatReports.OP_FALLING_ACTORS,
          P12CombatReports.OP_PROJ_BOUND,
          P12CombatReports.OP_DESTROY_PROJ,
          P12CombatReports.OP_LOCAL_DEAD,
          P12CombatReports.OP_RENEW_SECTOR,
          P12CombatReports.OP_STAGE_FAIL,
          P12CombatReports.OP_UPDATE_DPS,
          P12CombatReports.OP_STOP_POPUP_SCORE,
          P12CombatReports.OP_SWITCH_POPUP,
          P12CombatReports.OP_DETACH_ALL,
          P12CombatReports.OP_DETACH_BY_ID,
          P12CombatReports.OP_DETACH,
          P12CombatReports.OP_DETACH_BY_CAT,
          P12CombatReports.OP_REMOVE_FLOOR,
          P12CombatReports.OP_ADD_FLOOR,
          P12CombatReports.OP_CHANGE_FLOOR,
          P12CombatReports.OP_DEADLY_GAUGE -> true;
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

  /**
   * 仅校验无敌时间窗是否仍在硬超时上限内，不校验血量/护盾/伤害；
   * 拥有真实战斗生命数据时请调用 {@link #verifyInvincibilityWindow(long, long, long, long, long, long)}。
   */
  public Signal verifyInvincibilityWindow(long characterId, long nowMs) {
    if (nowMs < 0L) {
      return new Signal(Signal.Kind.HP, CUTSCENE_COMBAT_ALERT_WEIGHT, -1.0, 0.0, false);
    }
    Optional<L018CutsceneLockManager_PR869.CutsceneLock> active =
        lockManager.activeLock(characterId, nowMs);
    if (active.isEmpty()) {
      return Signal.OK;
    }
    long remain = active.get().hardDeadlineMs() - nowMs;
    if (remain > L018CutsceneLockManager_PR869.MAX_HARD_TIMEOUT_MS) {
      return new Signal(
          Signal.Kind.HP,
          CUTSCENE_COMBAT_ALERT_WEIGHT,
          remain,
          L018CutsceneLockManager_PR869.MAX_HARD_TIMEOUT_MS,
          false);
    }
    return Signal.OK;
  }

  public Signal verifyInvincibilityWindow(
      long characterId, long nowMs, long currentHp, long maxHp, long shield, long damage) {
    if (maxHp < 0L || (currentHp >= 0L && currentHp > maxHp)) {
      return new Signal(Signal.Kind.HP, CUTSCENE_COMBAT_ALERT_WEIGHT, currentHp, maxHp, false);
    }
    Optional<L018CutsceneLockManager_PR869.CutsceneLock> active =
        lockManager.activeLock(characterId, nowMs);
    long deadline =
        active.map(L018CutsceneLockManager_PR869.CutsceneLock::hardDeadlineMs).orElse(0L);
    return CombatConsistencyValidator.health(
        currentHp,
        currentHp,
        damage,
        shield,
        deadline,
        nowMs,
        L018CutsceneLockManager_PR869.MAX_HARD_TIMEOUT_MS);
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
