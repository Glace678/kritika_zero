// 【模块职责】管理绑定 (characterId, dungeonRunId, deathOrdinal) 与默认 10 秒 TTL 的服务端一次性重生令牌。
// 【上游入口与下游输出】权威复活协调器调用 issueToken 颁发令牌，L008P12ReportGuard_PR1008 在 OP_REBIRTH_POS 时原子调用 consumeIfValid 核销。
// 【线程模型与不变量】基于 ConcurrentHashMap 原子 compute 核销，保证并发下同一令牌至多消费一次且跨局/跨死亡序号/过期自动失效。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 org.jfzr.expansion.L008DeadStateGateTest_PR1008 验证一次性防重放与 TTL 过期。

package org.jfzr.expansion.l008;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.session.Session;

/** One-time server-side rebirth token registry bound to character, dungeon run, and death ordinal. */
public final class L008RebirthTokenRegistry_PR1008 {
  public static final long DEFAULT_TTL_MS = 10_000L;

  public record RebirthToken(
      String tokenId,
      int characterId,
      String dungeonRunId,
      long deathOrdinal,
      long expiresAtMs) {}

  private static final ConcurrentHashMap<Integer, RebirthToken> TOKENS = new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<String, AtomicLong> DEATH_ORDINALS =
      new ConcurrentHashMap<>();

  private L008RebirthTokenRegistry_PR1008() {}

  /** Records a new death occurrence for the session, advancing its death ordinal and dropping stale tokens. */
  public static long recordDeath(Session session) {
    if (session == null || session.characterId() <= 0) {
      return 0L;
    }
    int characterId = session.characterId();
    TOKENS.remove(characterId);
    String ordinalKey = ordinalKey(characterId, normalizeRunId(session));
    return DEATH_ORDINALS
        .computeIfAbsent(ordinalKey, ignored -> new AtomicLong(0L))
        .incrementAndGet();
  }

  /** Returns the current death ordinal for the session's active character and dungeon run. */
  public static long currentDeathOrdinal(Session session) {
    if (session == null || session.characterId() <= 0) {
      return 0L;
    }
    AtomicLong counter =
        DEATH_ORDINALS.get(ordinalKey(session.characterId(), normalizeRunId(session)));
    return counter == null ? 0L : counter.get();
  }

  /** Issues a one-time rebirth token with the default 10-second TTL. */
  public static RebirthToken issueToken(Session session) {
    return issueToken(session, DEFAULT_TTL_MS, System.currentTimeMillis());
  }

  /** Issues a one-time rebirth token with a custom positive TTL in milliseconds. */
  public static RebirthToken issueToken(Session session, long ttlMs) {
    return issueToken(session, ttlMs, System.currentTimeMillis());
  }

  /** Issues a one-time rebirth token using an explicit timestamp for deterministic testing. */
  public static RebirthToken issueToken(Session session, long ttlMs, long nowMs) {
    if (session == null || session.characterId() <= 0) {
      throw new IllegalArgumentException("Cannot issue rebirth token without a valid character session");
    }
    long effectiveTtl = ttlMs > 0L ? ttlMs : DEFAULT_TTL_MS;
    int characterId = session.characterId();
    String runId = normalizeRunId(session);
    long deathOrdinal = currentDeathOrdinal(session);
    long expiresAt = nowMs > Long.MAX_VALUE - effectiveTtl ? Long.MAX_VALUE : nowMs + effectiveTtl;
    RebirthToken token =
        new RebirthToken(UUID.randomUUID().toString(), characterId, runId, deathOrdinal, expiresAt);
    TOKENS.put(characterId, token);
    return token;
  }

  /** Atomically validates and consumes the session's one-time rebirth token if unexpired and matching. */
  public static boolean consumeIfValid(Session session) {
    return consumeIfValid(session, System.currentTimeMillis());
  }

  /** Atomically validates and consumes the session's token against an explicit clock timestamp. */
  public static boolean consumeIfValid(Session session, long nowMs) {
    if (session == null || session.characterId() <= 0) {
      return false;
    }
    int characterId = session.characterId();
    String expectedRunId = normalizeRunId(session);
    long expectedDeathOrdinal = currentDeathOrdinal(session);
    AtomicBoolean consumed = new AtomicBoolean(false);
    TOKENS.compute(
        characterId,
        (key, existing) -> {
          if (existing == null) {
            return null;
          }
          boolean valid =
              existing.characterId() == characterId
                  && existing.dungeonRunId().equals(expectedRunId)
                  && existing.deathOrdinal() == expectedDeathOrdinal
                  && nowMs <= existing.expiresAtMs();
          consumed.set(valid);
          return null;
        });
    return consumed.get();
  }

  /** Clears any active token and death ordinal state for the given session. */
  public static void clear(Session session) {
    if (session == null || session.characterId() <= 0) {
      return;
    }
    int characterId = session.characterId();
    TOKENS.remove(characterId);
    DEATH_ORDINALS.remove(ordinalKey(characterId, normalizeRunId(session)));
  }

  /** Clears all tokens and death ordinals (intended for unit test isolation). */
  public static void clearAll() {
    TOKENS.clear();
    DEATH_ORDINALS.clear();
  }

  private static String normalizeRunId(Session session) {
    String runId = session.dungeonRunId();
    return runId == null ? "" : runId;
  }

  private static String ordinalKey(int characterId, String runId) {
    return characterId + ":" + runId;
  }
}
