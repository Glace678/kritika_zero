// 【模块职责】封装 0xBB4E Buff 回显门控、BuffSpec 权威白名单校验、调度器容量封顶与叠层刷新饱和计算。
// 【上游入口与下游输出】供 P12CombatStageService.processBadge 与 BuffTickScheduler 接入，输出不可变 BuffDecision 裁决。
// 【线程模型与不变量】全静态无状态纯函数与不可变记录，天然并发安全；拒绝 0 时长静默永久化与超容洪泛。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改阈值或门控后须重跑 L060_BuffAddAndSchedulerFuzzTest 与 build.py。
package org.jfzr.redteam.guards;

import java.util.Set;

/**
 * 生产级独立 Buff 权威防御胶囊（L060）。
 * 阻断非单人在线 0xBB4E 任意 Buff 原样回显，并约束 BuffTickScheduler 白名单、时长、叠层与容量上限。
 */
public final class L060_BuffAuthorityGuard {
  public static final int BUFF_ADD_WIRE_SIZE = 30;
  public static final long MAX_BUFF_DURATION_MS = 600_000L;
  public static final int MAX_BUFF_STACKS = 99;
  public static final int MAX_BUFF_LEVEL = 100;
  public static final int MAX_BUFFS_PER_ACTOR = 64;
  public static final int MAX_GLOBAL_BUFFS = 4096;
  public static final int MAX_GLOBAL_ACTOR_HPS = 8192;
  public static final int MAX_BUFF_ID_LEN = 128;

  public record SanitizedBuffSpec(
      String buffId, int level, int maxStacks, long durationMs, boolean permanent) {}

  public record BuffDecision(
      boolean allowed, String reasonCode, SanitizedBuffSpec sanitizedSpec) {
    public static BuffDecision allow(String reasonCode, SanitizedBuffSpec spec) {
      return new BuffDecision(true, reasonCode, spec);
    }

    public static BuffDecision deny(String reasonCode) {
      return new BuffDecision(false, reasonCode, null);
    }
  }

  private L060_BuffAuthorityGuard() {}

  /**
   * 判定是否应抑制客户端 0xBB4E 请求的原样回显。
   * 离线编解码测试（isOnlineChannel == false）一律放行；在线会话无论是否开启单人重平衡，
   * 只要目标归属不匹配当前会话角色或未命中服务端白名单，一律返回 true（要求调用方抑制回显）。
   */
  public static boolean shouldSuppressClientBuffEcho(
      boolean isOnlineChannel,
      boolean soloRebalanceEnabled,
      int targetSerial,
      int sessionPlayerSerial,
      int buffHash,
      Set<Integer> allowedBuffHashes) {
    if (!isOnlineChannel) {
      return false;
    }
    if (sessionPlayerSerial <= 0 || targetSerial != sessionPlayerSerial) {
      return true;
    }
    if (allowedBuffHashes == null || allowedBuffHashes.isEmpty()) {
      return true;
    }
    if (!allowedBuffHashes.contains(buffHash)) {
      return true;
    }
    return false;
  }

  /**
   * 校验并规范化 BuffSpec 参数，拒绝空白/超长/非白名单 buffId、0 时长静默永久化与越界时长/叠层/等级。
   */
  public static BuffDecision validateAndSanitizeBuffSpec(
      String buffId,
      int level,
      int maxStacks,
      long durationMs,
      boolean allowPermanent,
      Set<String> allowedBuffIds) {
    if (buffId == null || buffId.isBlank()) {
      return BuffDecision.deny("BUFF_ID_BLANK");
    }
    if (buffId.length() > MAX_BUFF_ID_LEN) {
      return BuffDecision.deny("BUFF_ID_TOO_LONG");
    }
    if (allowedBuffIds == null || allowedBuffIds.isEmpty() || !allowedBuffIds.contains(buffId)) {
      return BuffDecision.deny("BUFF_ID_NOT_WHITELISTED");
    }
    if (durationMs < 0L) {
      return BuffDecision.deny("DURATION_NEGATIVE");
    }
    if (durationMs == 0L && !allowPermanent) {
      return BuffDecision.deny("PERMANENT_BUFF_DISALLOWED");
    }
    if (durationMs > MAX_BUFF_DURATION_MS) {
      return BuffDecision.deny("DURATION_EXCEEDS_LIMIT");
    }
    if (maxStacks < 1 || maxStacks > MAX_BUFF_STACKS) {
      return BuffDecision.deny("MAX_STACKS_OUT_OF_RANGE");
    }
    if (level < 1 || level > MAX_BUFF_LEVEL) {
      return BuffDecision.deny("LEVEL_OUT_OF_RANGE");
    }
    SanitizedBuffSpec sanitized =
        new SanitizedBuffSpec(buffId, level, maxStacks, durationMs, durationMs == 0L);
    return BuffDecision.allow("ALLOWED", sanitized);
  }

  /**
   * 校验 BuffTickScheduler 的单角色 Buff、全局 Buff 与全局 actorHps 容量上限。
   * 已有同 buffId 叠层刷新时跳过新增容量检查，避免阻塞正常续期。
   */
  public static BuffDecision checkSchedulerCapacity(
      int currentActorBuffCount,
      int currentGlobalBuffCount,
      int currentGlobalActorHpCount,
      boolean isExistingBuffRefresh) {
    if (currentActorBuffCount < 0
        || currentGlobalBuffCount < 0
        || currentGlobalActorHpCount < 0) {
      return BuffDecision.deny("INVALID_CAPACITY_COUNT");
    }
    if (isExistingBuffRefresh) {
      return BuffDecision.allow("REFRESH_EXISTING_ALLOWED", null);
    }
    if (currentActorBuffCount >= MAX_BUFFS_PER_ACTOR) {
      return BuffDecision.deny("ACTOR_BUFF_CAPACITY_EXCEEDED");
    }
    if (currentGlobalBuffCount >= MAX_GLOBAL_BUFFS) {
      return BuffDecision.deny("GLOBAL_BUFF_CAPACITY_EXCEEDED");
    }
    if (currentGlobalActorHpCount >= MAX_GLOBAL_ACTOR_HPS) {
      return BuffDecision.deny("GLOBAL_ACTOR_HP_CAPACITY_EXCEEDED");
    }
    return BuffDecision.allow("ALLOWED", null);
  }

  /**
   * 叠层刷新到期时间计算：统一基于既有 existing.spec.durationMs() 并采用饱和加法，避免 long 溢出回绕。
   * 当 refreshOnStack 为 false 或 existingSpecDurationMs <= 0L 时返回 -1L，拒绝刷新并保持原有 endTimeMs 不变。
   */
  public static long resolveRefreshEndTimeMs(
      long nowMs, long existingSpecDurationMs, boolean refreshOnStack) {
    if (!refreshOnStack || existingSpecDurationMs <= 0L) {
      return -1L;
    }
    long boundedDuration = Math.min(existingSpecDurationMs, MAX_BUFF_DURATION_MS);
    return saturatingAdd(nowMs, boundedDuration);
  }

  private static long saturatingAdd(long base, long delta) {
    long sum = base + delta;
    if (((base ^ sum) & (delta ^ sum)) < 0L) {
      return delta >= 0L ? Long.MAX_VALUE : Long.MIN_VALUE;
    }
    return sum;
  }

  /** 自检入口：覆盖全部边界与异常输入，任一契约破坏则抛出 AssertionError。 */
  public static void runSelfTest() {
    assertEchoSelfTests();
    assertSpecSelfTests();
    assertCapacitySelfTests();
    assertRefreshSelfTests();
  }

  private static void assertEchoSelfTests() {
    Set<Integer> allowed = Set.of(0x11223344);
    check(
        !shouldSuppressClientBuffEcho(false, false, 999, 100, 0xDEADBEEF, Set.of()),
        "offline channel must pass through for codec tests");
    check(
        shouldSuppressClientBuffEcho(true, false, 100, 100, 0xDEADBEEF, allowed),
        "non-whitelisted online buff must be suppressed when solo disabled");
    check(
        shouldSuppressClientBuffEcho(true, true, 100, 100, 0xDEADBEEF, allowed),
        "non-whitelisted online buff must be suppressed when solo enabled");
    check(
        shouldSuppressClientBuffEcho(true, false, 200, 100, 0x11223344, allowed),
        "cross-actor targetSerial must be suppressed");
    check(
        shouldSuppressClientBuffEcho(true, false, 0, 0, 0x11223344, allowed),
        "non-positive sessionPlayerSerial must be suppressed");
    check(
        shouldSuppressClientBuffEcho(true, false, 100, 100, 0x11223344, null),
        "null whitelist must suppress");
    check(
        !shouldSuppressClientBuffEcho(true, false, 100, 100, 0x11223344, allowed),
        "whitelisted self buff must be allowed");
  }

  private static void assertSpecSelfTests() {
    Set<String> whitelist = Set.of("BUFF_HASTE", "BUFF_AURA_PERM");
    check(
        !validateAndSanitizeBuffSpec(null, 1, 1, 10_000L, false, whitelist).allowed(),
        "null buffId must be rejected");
    check(
        !validateAndSanitizeBuffSpec("   ", 1, 1, 10_000L, false, whitelist).allowed(),
        "blank buffId must be rejected");
    String overLen = "B".repeat(MAX_BUFF_ID_LEN + 1);
    check(
        !validateAndSanitizeBuffSpec(overLen, 1, 1, 10_000L, false, Set.of(overLen)).allowed(),
        "overlong buffId must be rejected");
    check(
        !validateAndSanitizeBuffSpec("GM_GOD_MODE", 1, 1, 10_000L, false, whitelist).allowed(),
        "non-whitelisted buffId must be rejected");
    check(
        !validateAndSanitizeBuffSpec("BUFF_HASTE", 1, 1, 0L, false, whitelist).allowed(),
        "zero duration without allowPermanent must be rejected");
    check(
        validateAndSanitizeBuffSpec("BUFF_AURA_PERM", 1, 1, 0L, true, whitelist).allowed(),
        "explicit permanent buff in whitelist must be allowed");
    check(
        !validateAndSanitizeBuffSpec("BUFF_HASTE", 1, 1, MAX_BUFF_DURATION_MS + 1L, false, whitelist)
            .allowed(),
        "duration exceeding 600_000ms must be rejected");
    check(
        !validateAndSanitizeBuffSpec("BUFF_HASTE", 1, MAX_BUFF_STACKS + 1, 10_000L, false, whitelist)
            .allowed(),
        "maxStacks exceeding 99 must be rejected");
    check(
        !validateAndSanitizeBuffSpec("BUFF_HASTE", MAX_BUFF_LEVEL + 1, 1, 10_000L, false, whitelist)
            .allowed(),
        "level exceeding 100 must be rejected");
    BuffDecision ok =
        validateAndSanitizeBuffSpec(
            "BUFF_HASTE", MAX_BUFF_LEVEL, MAX_BUFF_STACKS, MAX_BUFF_DURATION_MS, false, whitelist);
    check(ok.allowed() && ok.sanitizedSpec() != null, "boundary valid spec must be allowed");
  }

  private static void assertCapacitySelfTests() {
    check(
        !checkSchedulerCapacity(-1, 0, 0, false).allowed(),
        "negative capacity count must be rejected");
    check(
        checkSchedulerCapacity(63, 4095, 8191, false).allowed(),
        "below all caps must be allowed");
    check(
        !checkSchedulerCapacity(64, 100, 100, false).allowed(),
        "actor cap 64 must reject new buff");
    check(
        !checkSchedulerCapacity(1, 4096, 100, false).allowed(),
        "global cap 4096 must reject new buff");
    check(
        !checkSchedulerCapacity(1, 100, 8192, false).allowed(),
        "actorHps cap 8192 must reject new entry");
    check(
        checkSchedulerCapacity(64, 4096, 8192, true).allowed(),
        "existing buff refresh must bypass new-entry cap");
  }

  private static void assertRefreshSelfTests() {
    check(
        resolveRefreshEndTimeMs(10_000L, 15_000L, false) == -1L,
        "refreshOnStack=false must return -1L");
    check(
        resolveRefreshEndTimeMs(10_000L, 15_000L, true) == 25_000L,
        "normal refresh must add existing spec duration");
    check(
        resolveRefreshEndTimeMs(Long.MAX_VALUE - 100L, 5_000L, true) == Long.MAX_VALUE,
        "near Long.MAX_VALUE refresh must saturate without overflow");
    check(
        resolveRefreshEndTimeMs(10_000L, 0L, true) == -1L,
        "zero duration refresh must return -1L and never Long.MAX_VALUE");
    check(
        resolveRefreshEndTimeMs(10_000L, -5_000L, true) == -1L,
        "negative duration refresh must return -1L and never Long.MAX_VALUE");
    check(
        resolveRefreshEndTimeMs(10_000L, Long.MIN_VALUE, true) == -1L,
        "extreme negative duration refresh must return -1L");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L060_BuffAuthorityGuard self-test failed: " + message);
    }
  }
}
