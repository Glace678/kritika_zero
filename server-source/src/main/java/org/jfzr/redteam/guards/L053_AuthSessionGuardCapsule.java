/* 【模块职责】提供 L053 认证劫持与会话安全的聚合防线胶囊（票据一次性消费、GUID 归属、二级密码门禁、Token 池配额与归一化单活屏障）。
 * 【上游入口与下游输出】合并窗口由 GatewayHandler、LoginBusinessFrames、RoleSelection、CharacterLifecycle、GameHandler、LauncherApi 1 行接线调用。
 * 【线程模型与不变量】所有共享注册表线程安全且以 Locale.ROOT 小写账号为唯一键；被顶号会话立即吊销且禁止在途写入。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅使用独立可控时钟与隔离 SQLite 运行 L053_AuthSessionHijackFuzzTest 回归全部五面。
 */

package org.jfzr.redteam.guards;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.jfzr.data.Database;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.session.Session;

public final class L053_AuthSessionGuardCapsule {
  public static final long DEFAULT_TICKET_TTL_MS = 120_000L;
  public static final int DEFAULT_GLOBAL_TOKEN_POOL_LIMIT = 4096;
  public static final int DEFAULT_PER_ACCOUNT_TOKEN_QUOTA = 4;
  public static final int DEFAULT_SECOND_PWD_MAX_FAILURES = 5;
  public static final long DEFAULT_SECOND_PWD_LOCKOUT_MS = 30L * 60_000L;
  public static final int MIN_TOKEN_LENGTH = 32;
  public static final double MIN_SHANNON_BITS_PER_CHAR = 3.5;
  public static final double MIN_TOTAL_ENTROPY_BITS = 128.0;

  private static final int TOKEN_BYTES = 32;
  private static final SecureRandom SECURE_RANDOM = new SecureRandom();
  private static final HexFormat HEX = HexFormat.of();
  private static final L053_AuthSessionGuardCapsule SHARED = new L053_AuthSessionGuardCapsule();

  public record GuardDecision(boolean allowed, String code, String reason) {
    public static GuardDecision allow(String code) {
      return new GuardDecision(true, code, "OK");
    }

    public static GuardDecision deny(String code, String reason) {
      return new GuardDecision(false, code, reason);
    }
  }

  public record SessionClaimResult(boolean accepted, Session displaced, String normalizedAccount) {}

  public record TokenEntropyReport(
      boolean valid, int length, double shannonBitsPerChar, double totalBits) {}

  private record TransferTicket(String channel, String normalizedAccount, long expiresAtMs) {}

  private record SessionToken(String normalizedAccount, long expiresAtMs) {}

  private record BackoffState(int consecutiveFailures, long lockedUntilMs) {}

  private final LongSupplier millisClock;
  private final long ticketTtlMs;
  private final int globalTokenPoolLimit;
  private final int perAccountTokenQuota;
  private final int secondPwdMaxFailures;
  private final long secondPwdLockoutMs;

  private final Object ticketLock = new Object();
  private final Map<String, TransferTicket> transferTickets = new LinkedHashMap<>();

  private final Object tokenLock = new Object();
  private final Map<String, SessionToken> sessionTokens = new LinkedHashMap<>();
  private final Map<String, Deque<String>> accountTokens = new ConcurrentHashMap<>();

  private final ConcurrentHashMap<Long, BackoffState> secondPwdBackoff = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Session> activeByNormalizedAccount =
      new ConcurrentHashMap<>();

  public L053_AuthSessionGuardCapsule() {
    this(
        System::currentTimeMillis,
        DEFAULT_TICKET_TTL_MS,
        DEFAULT_GLOBAL_TOKEN_POOL_LIMIT,
        DEFAULT_PER_ACCOUNT_TOKEN_QUOTA,
        DEFAULT_SECOND_PWD_MAX_FAILURES,
        DEFAULT_SECOND_PWD_LOCKOUT_MS);
  }

  public L053_AuthSessionGuardCapsule(
      LongSupplier millisClock,
      long ticketTtlMs,
      int globalTokenPoolLimit,
      int perAccountTokenQuota,
      int secondPwdMaxFailures,
      long secondPwdLockoutMs) {
    if (ticketTtlMs <= 0L || globalTokenPoolLimit < 1 || perAccountTokenQuota < 1) {
      throw new IllegalArgumentException("Invalid guard capsule capacity or TTL");
    }
    if (secondPwdMaxFailures < 1 || secondPwdLockoutMs <= 0L) {
      throw new IllegalArgumentException("Invalid second-password backoff policy");
    }
    this.millisClock = Objects.requireNonNull(millisClock, "millisClock");
    this.ticketTtlMs = ticketTtlMs;
    this.globalTokenPoolLimit = globalTokenPoolLimit;
    this.perAccountTokenQuota = perAccountTokenQuota;
    this.secondPwdMaxFailures = secondPwdMaxFailures;
    this.secondPwdLockoutMs = secondPwdLockoutMs;
  }

  public static L053_AuthSessionGuardCapsule shared() {
    return SHARED;
  }

  public static String normalizeAccount(String account) {
    if (account == null) {
      return "";
    }
    return account.trim().toLowerCase(Locale.ROOT);
  }

  private static String randomHexToken() {
    byte[] bytes = new byte[TOKEN_BYTES];
    SECURE_RANDOM.nextBytes(bytes);
    return HEX.formatHex(bytes);
  }

  // ==================== Surface 1: Channel-Transfer Ticket Guard ====================

  public String issueTransferTicket(String channel, String account) {
    String normalized = normalizeAccount(account);
    if (channel == null || channel.isBlank() || normalized.isEmpty()) {
      throw new IllegalArgumentException("Channel and account are required for transfer ticket");
    }
    long now = millisClock.getAsLong();
    synchronized (ticketLock) {
      pruneExpiredTicketsLocked(now);
      if (transferTickets.size() >= globalTokenPoolLimit) {
        throw new IllegalStateException("Transfer ticket pool saturated");
      }
      String token = randomHexToken();
      transferTickets.put(token, new TransferTicket(channel, normalized, now + ticketTtlMs));
      return token;
    }
  }

  public GuardDecision consumeTransferTicket(String channel, String account, String ticket) {
    String normalized = normalizeAccount(account);
    if (channel == null || channel.isBlank() || normalized.isEmpty() || ticket == null) {
      return GuardDecision.deny("TICKET_INVALID_ARGS", "Missing channel, account, or ticket");
    }
    long now = millisClock.getAsLong();
    synchronized (ticketLock) {
      pruneExpiredTicketsLocked(now);
      TransferTicket stored = transferTickets.get(ticket);
      if (stored == null) {
        return GuardDecision.deny("TICKET_UNKNOWN_OR_EXPIRED", "Ticket missing, consumed, or expired");
      }
      if (!stored.channel().equals(channel)) {
        return GuardDecision.deny("TICKET_CHANNEL_MISMATCH", "Ticket bound to another channel");
      }
      if (!stored.normalizedAccount().equals(normalized)) {
        return GuardDecision.deny("TICKET_ACCOUNT_MISMATCH", "Ticket bound to another account");
      }
      transferTickets.remove(ticket);
      return GuardDecision.allow("TICKET_CONSUMED");
    }
  }

  private void pruneExpiredTicketsLocked(long nowMs) {
    Iterator<Map.Entry<String, TransferTicket>> it = transferTickets.entrySet().iterator();
    while (it.hasNext()) {
      if (it.next().getValue().expiresAtMs() <= nowMs) {
        it.remove();
      }
    }
  }

  // ==================== Surface 2: Cross-Account GUID Ownership Guard ====================

  public GuardDecision verifyCharacterOwnership(
      Database database, Session session, long characterGuid, String operation) {
    if (database == null || session == null || session.isRevoked() || session.accountId() <= 0L) {
      return GuardDecision.deny("SESSION_UNAUTHENTICATED", "Active authenticated session required");
    }
    if (characterGuid <= 0L) {
      return GuardDecision.deny("INVALID_CHARACTER_GUID", "Character GUID must be positive");
    }
    long ownerId = lookupCharacterOwner(database, characterGuid);
    if (ownerId <= 0L) {
      return GuardDecision.deny("CHARACTER_NOT_FOUND", "Character GUID does not exist");
    }
    if (ownerId != session.accountId()) {
      return GuardDecision.deny(
          "CROSS_ACCOUNT_GUID_HIJACK",
          "Blocked cross-account " + safeOp(operation) + " for guid=" + characterGuid);
    }
    return GuardDecision.allow("OWNERSHIP_VERIFIED");
  }

  private static long lookupCharacterOwner(Database database, long characterGuid) {
    String sql = "SELECT account_id FROM game_character WHERE id = ?";
    try (Connection conn = database.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterGuid);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to verify character ownership", failure);
    }
  }

  // ==================== Surface 3: Second-Password Gate & Backoff ====================

  public GuardDecision requireSecondPassword(
      Database database, Session session, String operation) {
    if (database == null || session == null || session.isRevoked() || session.accountId() <= 0L) {
      return GuardDecision.deny("SESSION_UNAUTHENTICATED", "Active authenticated session required");
    }
    int state = new SessionValuesDao(database).secondPasswordState(session.accountId());
    if (state == SessionValuesDao.SECOND_PASSWORD_STATE_CONFIGURED
        && !session.secondPasswordAuthenticated()) {
      return GuardDecision.deny(
          "SECOND_PASSWORD_REQUIRED",
          "Blocked " + safeOp(operation) + " before 0x9E2C second-password auth");
    }
    return GuardDecision.allow("SECOND_PASSWORD_GATE_PASSED");
  }

  public GuardDecision verifySecondPasswordWithBackoff(
      Database database, Session session, String candidatePassword) {
    if (database == null || session == null || session.isRevoked() || session.accountId() <= 0L) {
      return GuardDecision.deny("SESSION_UNAUTHENTICATED", "Active authenticated session required");
    }
    long accountId = session.accountId();
    long now = millisClock.getAsLong();
    BackoffState state = secondPwdBackoff.get(accountId);
    if (state != null && state.lockedUntilMs() > now) {
      return GuardDecision.deny("SECOND_PASSWORD_LOCKED_OUT", "Account in brute-force lockout");
    }
    SessionValuesDao.SecondPasswordOutcome outcome =
        authenticateSecondPasswordInDb(database, accountId, candidatePassword, now);
    if (outcome.success()) {
      secondPwdBackoff.remove(accountId);
      session.secondPasswordAuthenticated(true);
      return GuardDecision.allow("SECOND_PASSWORD_AUTHENTICATED");
    }
    return recordSecondPasswordFailure(accountId, now);
  }

  private SessionValuesDao.SecondPasswordOutcome authenticateSecondPasswordInDb(
      Database database, long accountId, String candidatePassword, long nowMs) {
    try (Connection conn = database.open()) {
      return SessionValuesDao.authenticateSecondPassword(conn, accountId, candidatePassword, nowMs);
    } catch (SQLException failure) {
      throw new IllegalStateException("Second-password authentication query failed", failure);
    }
  }

  private GuardDecision recordSecondPasswordFailure(long accountId, long nowMs) {
    BackoffState updated =
        secondPwdBackoff.compute(
            accountId,
            (key, prev) -> {
              int base = 0;
              if (prev != null && (prev.lockedUntilMs() == 0L || prev.lockedUntilMs() > nowMs)) {
                base = prev.consecutiveFailures();
              }
              int nextCount = base + 1;
              long lockUntil = nextCount >= secondPwdMaxFailures ? nowMs + secondPwdLockoutMs : 0L;
              return new BackoffState(nextCount, lockUntil);
            });
    if (updated.lockedUntilMs() > nowMs) {
      return GuardDecision.deny(
          "SECOND_PASSWORD_LOCKED_OUT",
          "Exceeded " + secondPwdMaxFailures + " failures; backoff lockout active");
    }
    return GuardDecision.deny(
        "SECOND_PASSWORD_MISMATCH",
        "Invalid second password (failures=" + updated.consecutiveFailures() + ")");
  }

  // ==================== Surface 4: Token Entropy & 4,096 Pool Quota ====================

  public String issueSessionToken(String account, long ttlMs) {
    String normalized = normalizeAccount(account);
    if (normalized.isEmpty() || ttlMs <= 0L) {
      throw new IllegalArgumentException("Valid account and positive TTL required");
    }
    long now = millisClock.getAsLong();
    synchronized (tokenLock) {
      pruneExpiredTokensLocked(now);
      Deque<String> queue = accountTokens.computeIfAbsent(normalized, k -> new ArrayDeque<>());
      while (queue.size() >= perAccountTokenQuota) {
        String evicted = queue.pollFirst();
        if (evicted != null) {
          sessionTokens.remove(evicted);
        }
      }
      if (sessionTokens.size() >= globalTokenPoolLimit) {
        throw new IllegalStateException("Global session token pool saturated");
      }
      String token = randomHexToken();
      sessionTokens.put(token, new SessionToken(normalized, now + ttlMs));
      queue.addLast(token);
      return token;
    }
  }

  public boolean isSessionTokenActive(String token) {
    if (token == null || token.isEmpty()) {
      return false;
    }
    long now = millisClock.getAsLong();
    synchronized (tokenLock) {
      pruneExpiredTokensLocked(now);
      return sessionTokens.containsKey(token);
    }
  }

  public int activeSessionTokenCount() {
    long now = millisClock.getAsLong();
    synchronized (tokenLock) {
      pruneExpiredTokensLocked(now);
      return sessionTokens.size();
    }
  }

  public int activeSessionTokenCountFor(String account) {
    String normalized = normalizeAccount(account);
    long now = millisClock.getAsLong();
    synchronized (tokenLock) {
      pruneExpiredTokensLocked(now);
      Deque<String> queue = accountTokens.get(normalized);
      return queue == null ? 0 : queue.size();
    }
  }

  private void pruneExpiredTokensLocked(long nowMs) {
    Iterator<Map.Entry<String, SessionToken>> it = sessionTokens.entrySet().iterator();
    while (it.hasNext()) {
      Map.Entry<String, SessionToken> entry = it.next();
      if (entry.getValue().expiresAtMs() <= nowMs) {
        it.remove();
        Deque<String> queue = accountTokens.get(entry.getValue().normalizedAccount());
        if (queue != null) {
          queue.remove(entry.getKey());
        }
      }
    }
  }

  public static TokenEntropyReport validateTokenEntropy(String token) {
    if (token == null || token.isEmpty()) {
      return new TokenEntropyReport(false, 0, 0.0, 0.0);
    }
    int[] counts = new int[128];
    int len = token.length();
    for (int i = 0; i < len; i++) {
      char ch = token.charAt(i);
      if (ch >= 128) {
        return new TokenEntropyReport(false, len, 0.0, 0.0);
      }
      counts[ch]++;
    }
    double shannon = 0.0;
    for (int count : counts) {
      if (count > 0) {
        double p = (double) count / len;
        shannon -= p * (Math.log(p) / Math.log(2.0));
      }
    }
    double totalBits = shannon * len;
    boolean valid =
        len >= MIN_TOKEN_LENGTH
            && shannon >= MIN_SHANNON_BITS_PER_CHAR
            && totalBits >= MIN_TOTAL_ENTROPY_BITS;
    return new TokenEntropyReport(valid, len, shannon, totalBits);
  }

  // ==================== Surface 5: Case-Normalized Single-Active & Write Barrier ====================

  public SessionClaimResult claimSingleActiveSession(Session incoming) {
    if (incoming == null || incoming.isRevoked()) {
      return new SessionClaimResult(false, null, "");
    }
    String normalized = normalizeAccount(incoming.account());
    if (normalized.isEmpty()) {
      return new SessionClaimResult(false, null, "");
    }
    Session[] displacedHolder = new Session[1];
    activeByNormalizedAccount.compute(
        normalized,
        (key, existing) -> {
          if (existing != null && existing != incoming) {
            existing.revoke();
            displacedHolder[0] = existing;
          }
          return incoming;
        });
    return new SessionClaimResult(true, displacedHolder[0], normalized);
  }

  public boolean guardInflightWrite(Session session) {
    if (session == null || session.isRevoked()) {
      return false;
    }
    String normalized = normalizeAccount(session.account());
    if (normalized.isEmpty()) {
      return false;
    }
    return activeByNormalizedAccount.get(normalized) == session;
  }

  public Session activeSessionFor(String account) {
    String normalized = normalizeAccount(account);
    if (normalized.isEmpty()) {
      return null;
    }
    return activeByNormalizedAccount.get(normalized);
  }

  public boolean releaseSession(Session closing) {
    if (closing == null) {
      return false;
    }
    String normalized = normalizeAccount(closing.account());
    if (normalized.isEmpty()) {
      return false;
    }
    return activeByNormalizedAccount.remove(normalized, closing);
  }

  private static String safeOp(String operation) {
    return operation == null || operation.isBlank() ? "SENSITIVE_OP" : operation;
  }
}
