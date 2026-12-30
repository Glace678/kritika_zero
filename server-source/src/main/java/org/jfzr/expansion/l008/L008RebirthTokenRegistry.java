// 【模块职责】管理以 (characterId, dungeonRunId, deathOrdinal) 绑定的一次性服务端重生令牌与 TTL 过期校验。
// 【上游入口与下游输出】权威复活流程调用 issueToken 颁发令牌；L008P12ReportGuard 在 OP_REBIRTH_POS 前调用 consumeIfValid 原子消费。
// 【线程模型与不变量】基于 ConcurrentHashMap 与 AtomicInteger 实现无锁并发安全；单令牌至多成功消费一次，新死亡序号自动作废旧序号令牌。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止将 consumeIfValid 改为非原子读后删；修改后运行 L008DeadStateGateTest 验证防重放与 TTL。

package org.jfzr.expansion.l008;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import org.jfzr.session.Session;

/** One-time server-issued rebirth token registry bound to (characterId, dungeonRunId, deathOrdinal). */
public final class L008RebirthTokenRegistry {
  public static final long DEFAULT_TTL_MS = 10_000L;

  private record RunKey(int characterId, String dungeonRunId) {}

  private record TokenKey(int characterId, String dungeonRunId, int deathOrdinal) {}

  private record TokenRecord(String tokenId, long expiresAtMs) {}

  private static final ConcurrentHashMap<RunKey, AtomicInteger> DEATH_ORDINALS =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<TokenKey, TokenRecord> TOKENS =
      new ConcurrentHashMap<>();
  private static volatile LongSupplier clockMs = System::currentTimeMillis;

  private L008RebirthTokenRegistry() {}

  /** Records a new death transition for the session, advancing deathOrdinal and purging stale tokens. */
  public static int recordDeath(Session session) {
    RunKey runKey = runKeyOf(session);
    if (runKey == null) {
      return 0;
    }
    AtomicInteger counter = DEATH_ORDINALS.computeIfAbsent(runKey, ignored -> new AtomicInteger(0));
    int previous = counter.get();
    int next = counter.incrementAndGet();
    TOKENS.remove(new TokenKey(runKey.characterId(), runKey.dungeonRunId(), previous));
    return next;
  }

  /** Returns the current death ordinal for the session's (characterId, dungeonRunId). */
  public static int currentDeathOrdinal(Session session) {
    RunKey runKey = runKeyOf(session);
    if (runKey == null) {
      return 0;
    }
    AtomicInteger counter = DEATH_ORDINALS.get(runKey);
    return counter == null ? 0 : counter.get();
  }

  /** Issues a one-time rebirth token with the default 10-second TTL for the session. */
  public static String issueToken(Session session) {
    return issueToken(session, DEFAULT_TTL_MS);
  }

  /** Issues a one-time rebirth token with an explicit positive TTL in milliseconds. */
  public static String issueToken(Session session, long ttlMs) {
    RunKey runKey = runKeyOf(session);
    if (runKey == null || ttlMs <= 0L) {
      return null;
    }
    int ordinal = currentDeathOrdinal(session);
    long now = clockMs.getAsLong();
    long expiresAt = now > Long.MAX_VALUE - ttlMs ? Long.MAX_VALUE : now + ttlMs;
    String tokenId = UUID.randomUUID().toString();
    TokenKey key = new TokenKey(runKey.characterId(), runKey.dungeonRunId(), ordinal);
    TOKENS.put(key, new TokenRecord(tokenId, expiresAt));
    return tokenId;
  }

  /**
   * Atomically consumes and validates the one-time rebirth token for the session. Returns true iff
   * an unexpired token existed for the session's current (characterId, dungeonRunId, deathOrdinal).
   */
  public static boolean consumeIfValid(Session session) {
    RunKey runKey = runKeyOf(session);
    if (runKey == null) {
      return false;
    }
    int ordinal = currentDeathOrdinal(session);
    TokenKey key = new TokenKey(runKey.characterId(), runKey.dungeonRunId(), ordinal);
    TokenRecord record = TOKENS.remove(key);
    if (record == null) {
      return false;
    }
    return clockMs.getAsLong() <= record.expiresAtMs();
  }

  /** Clears all tokens and death ordinals associated with the given session's characterId. */
  public static void clear(Session session) {
    if (session == null || session.characterId() <= 0) {
      return;
    }
    int charId = session.characterId();
    TOKENS.keySet().removeIf(k -> k.characterId() == charId);
    DEATH_ORDINALS.keySet().removeIf(k -> k.characterId() == charId);
  }

  /** Resets all registry state and restores the system clock; intended for unit tests only. */
  public static void resetForTests() {
    TOKENS.clear();
    DEATH_ORDINALS.clear();
    clockMs = System::currentTimeMillis;
  }

  /** Overrides the wall-clock supplier for deterministic TTL expiration tests. */
  public static void setClockForTests(LongSupplier customClockMs) {
    clockMs = customClockMs != null ? customClockMs : System::currentTimeMillis;
  }

  private static RunKey runKeyOf(Session session) {
    if (session == null || session.characterId() <= 0) {
      return null;
    }
    String runId = session.dungeonRunId();
    return new RunKey(session.characterId(), runId == null ? "" : runId);
  }
}
