// 【模块职责】在 expansion.l001 提供规范主体键解析、64 路条带锁幂等封禁、全量踢线与写库失败兜底阻断。
// 【上游入口与下游输出】安全遥测/0xDCE6 调用本协调器；下游复用 FairPlayRiskRegistry、FairPlayBanStore 与 SessionManager。
// 【线程模型与不变量】固定加锁顺序为条带锁→FairPlayBanStore.writeLock(db)，阻断决策必执行断链与有界临时黑名单。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿改存量 FairPlay/Session 文件；改后运行 python3 server-source/build.py 与 L001ConcurrentEnforcementTest。

package org.jfzr.expansion.l001;

import java.net.InetSocketAddress;
import java.sql.Connection;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayEnforcementEngine.*;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.SessionObservations;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.WriteTxn;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Conflict-free concurrent idempotent enforcement coordinator for L001 security signals. */
public final class SecurityEnforcementCoordinator implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(SecurityEnforcementCoordinator.class);
  public static final int OPCODE_BEING_DEBUGGED = 0xDCE6;
  public static final int STRIPE_COUNT = 64;
  public static final long TEMP_BLOCK_TTL_MS = 30L * 60L * 1000L;
  public static final int TEMP_BLOCK_MAX_ENTRIES = 10_000;
  public static final int PRE_LOGIN_MAX_ENTRIES = 10_000;
  public static final long PRE_LOGIN_IDLE_TTL_MS = 60L * 60L * 1000L;
  private static final int MAX_PRE_LOGIN_SIGNALS = 32;
  private static final int MAX_PENDING_RETRIES = 1_024;
  private static final int MAX_RETRY_ATTEMPTS = 4;
  private static final long RETRY_BASE_DELAY_MS = 200L;
  private static final Map<Database, Object[]> DB_STRIPES =
      Collections.synchronizedMap(new WeakHashMap<>());

  private record StampedSignal(long atMs, Signal signal) {}

  private record Identity(String canonical, String account, long characterId, String ip, String sessionId) {}

  private record PreLoginSessionLink(String canonicalKey, long lastActiveMs) {}

  private static final class PreLoginBucket {
    final FairPlayEnforcementEngine engine;
    final ArrayDeque<StampedSignal> signals = new ArrayDeque<>();
    long lastActiveMs;

    PreLoginBucket(FairPlayEnforcementEngine engine, long nowMs) {
      this.engine = engine;
      this.lastActiveMs = nowMs;
    }
  }

  public record EnforcementResult(
      String canonicalIdentity, Decision decision, long banId,
      boolean deduplicated, boolean enforced, boolean fallbackBlocked, int kickedCount) {}

  private final Database db;
  private final SessionManager sessions;
  private final Policy policy;
  private final Object[] stripes;
  private final LinkedHashMap<String, PreLoginBucket> preLoginBuckets =
      new LinkedHashMap<>(64, 0.75f, true);
  private final LinkedHashMap<String, PreLoginSessionLink> sessionPreLoginKeys =
      new LinkedHashMap<>(64, 0.75f, true);
  private final LinkedHashMap<String, Long> tempBlocklist = new LinkedHashMap<>(64, 0.75f, false);
  private final ScheduledExecutorService retryExecutor;
  private final AtomicInteger pendingRetries = new AtomicInteger();
  private final AtomicBoolean closed = new AtomicBoolean();

  public SecurityEnforcementCoordinator(Database db, SessionManager sessions) {
    this(db, sessions, Policy.standard());
  }

  public SecurityEnforcementCoordinator(Database db, SessionManager sessions, Policy policy) {
    this.db = Objects.requireNonNull(db, "db");
    this.sessions = sessions;
    this.policy = Objects.requireNonNull(policy, "policy");
    this.stripes = DB_STRIPES.computeIfAbsent(db, unused -> createStripes());
    this.retryExecutor = Executors.newSingleThreadScheduledExecutor(SecurityEnforcementCoordinator::retryThread);
  }

  private static Object[] createStripes() {
    Object[] locks = new Object[STRIPE_COUNT];
    Arrays.setAll(locks, i -> new Object());
    return locks;
  }

  private static Thread retryThread(Runnable task) {
    Thread thread = new Thread(task, "l001-ban-retry");
    thread.setDaemon(true);
    return thread;
  }

  public static Signal beingDebuggedSignal() {
    return new Signal(Signal.Kind.PHASE, 100, OPCODE_BEING_DEBUGGED, 0.0, true);
  }

  public static String extractRemoteIp(Session session) {
    if (session == null || session.channel() == null
        || !(session.channel().remoteAddress() instanceof InetSocketAddress isa)) {
      return "";
    }
    String raw = isa.getAddress() != null ? isa.getAddress().getHostAddress() : isa.getHostString();
    return normalizeIp(raw);
  }

  public static String normalizeIp(String raw) {
    if (raw == null) {
      return "";
    }
    String text = raw.trim();
    if (text.startsWith("[") && text.endsWith("]") && text.length() >= 2) {
      text = text.substring(1, text.length() - 1).trim();
    }
    int zone = text.indexOf('%');
    if (zone >= 0) {
      text = text.substring(0, zone).trim();
    }
    String lower = text.toLowerCase(Locale.ROOT);
    if (lower.startsWith("::ffff:") && isIpv4Literal(lower.substring(7))) {
      return lower.substring(7);
    }
    return lower;
  }

  private static boolean isIpv4Literal(String text) {
    String[] octets = text.split("\\.", -1);
    if (octets.length != 4) {
      return false;
    }
    for (String part : octets) {
      if (part.isEmpty() || part.length() > 3 || !part.chars().allMatch(Character::isDigit)
          || Integer.parseInt(part) > 255) {
        return false;
      }
    }
    return true;
  }

  public static String resolveCanonicalIdentity(Session session, String remoteIp) {
    return buildIdentity(session, session == null ? "" : session.account(),
        session == null ? 0L : session.characterId(), remoteIp).canonical();
  }

  public static String resolveCanonicalIdentity(
      String account, long characterId, String remoteIp, String sessionId) {
    if (account != null && !account.isBlank()) {
      return account.trim().toLowerCase(Locale.ROOT);
    }
    if (characterId > 0L) {
      return "char:" + characterId;
    }
    String normalizedIp = normalizeIp(remoteIp);
    if (!normalizedIp.isEmpty()) {
      return "ip:" + normalizedIp;
    }
    return (sessionId != null && !sessionId.isBlank()) ? "session:" + sessionId.trim() : "anon:unknown";
  }

  private static Identity buildIdentity(
      Session session, String account, long characterId, String remoteIp) {
    String normAccount = account == null ? "" : account.trim().toLowerCase(Locale.ROOT);
    long safeCharId = Math.max(0L, characterId);
    String ip = (remoteIp != null && !remoteIp.isBlank()) ? normalizeIp(remoteIp) : extractRemoteIp(session);
    String sessionId = session == null || session.id() == null ? "" : session.id().trim();
    return new Identity(
        resolveCanonicalIdentity(normAccount, safeCharId, ip, sessionId),
        normAccount, safeCharId, ip, sessionId);
  }

  public EnforcementResult handleBeingDebugged(Session session, boolean enforceActive) {
    return recordAndEnforce(session, beingDebuggedSignal(), enforceActive);
  }

  public EnforcementResult recordAndEnforce(Session session, Signal signal, boolean enforceActive) {
    Objects.requireNonNull(signal, "signal");
    String acc = session == null ? "" : session.account();
    long charId = session == null ? 0L : session.characterId();
    Identity id = buildIdentity(session, acc, charId, null);
    if (!id.account().isEmpty()) {
      mergePreLoginRisk(id);
    }
    return enforceWithIdentity(session, assessSignal(id, signal), id, enforceActive);
  }

  public void mergePreLoginRisk(Session session) {
    if (session != null && session.account() != null && !session.account().isBlank()) {
      mergePreLoginRisk(buildIdentity(session, session.account(), session.characterId(), null));
    }
  }

  public void clearSession(Session session) {
    if (session != null) {
      clearSession(session.id());
    }
  }

  public void clearSession(String sessionId) {
    if (sessionId == null || sessionId.isBlank()) {
      return;
    }
    String trimmed = sessionId.trim();
    synchronized (preLoginBuckets) {
      sessionPreLoginKeys.remove(trimmed);
      preLoginBuckets.remove("session:" + trimmed);
    }
  }

  public int trackedPreLoginSessionCount() {
    synchronized (preLoginBuckets) {
      return sessionPreLoginKeys.size();
    }
  }

  public int trackedPreLoginBucketCount() {
    synchronized (preLoginBuckets) {
      return preLoginBuckets.size();
    }
  }

  private void mergePreLoginRisk(Identity id) {
    Set<String> keys = new LinkedHashSet<>();
    if (!id.ip().isEmpty()) {
      keys.add("ip:" + id.ip());
    }
    List<StampedSignal> pending = new ArrayList<>();
    synchronized (preLoginBuckets) {
      if (!id.sessionId().isEmpty()) {
        PreLoginSessionLink mapped = sessionPreLoginKeys.remove(id.sessionId());
        if (mapped != null) {
          keys.add(mapped.canonicalKey());
        }
        keys.add("session:" + id.sessionId());
      }
      for (String key : keys) {
        PreLoginBucket bucket = preLoginBuckets.remove(key);
        if (bucket != null) {
          pending.addAll(bucket.signals);
        }
      }
    }
    if (pending.isEmpty()) {
      return;
    }
    long owner = id.characterId() > 0L ? id.characterId() : 1L;
    FairPlayEnforcementEngine engine = FairPlayRiskRegistry.engineFor(db, id.account(), owner, policy);
    for (StampedSignal stamped : pending) {
      engine.assessMonotonic(owner, stamped.atMs(), stamped.signal());
    }
  }

  private Decision assessSignal(Identity id, Signal signal) {
    long nowMs = System.currentTimeMillis();
    long owner = id.characterId() > 0L ? id.characterId() : 1L;
    if (!id.account().isEmpty() || id.characterId() > 0L) {
      return FairPlayRiskRegistry.engineFor(db, id.account(), id.characterId(), policy)
          .assessMonotonic(owner, nowMs, signal);
    }
    PreLoginBucket bucket = preLoginBucketFor(id.canonical(), id.sessionId(), nowMs);
    synchronized (bucket) {
      if (!signal.allowedEvent()) {
        if (bucket.signals.size() >= MAX_PRE_LOGIN_SIGNALS) {
          bucket.signals.removeFirst();
        }
        bucket.signals.addLast(new StampedSignal(nowMs, signal));
      }
      return bucket.engine.assessMonotonic(owner, nowMs, signal);
    }
  }

  private PreLoginBucket preLoginBucketFor(String key, String sessionId, long nowMs) {
    synchronized (preLoginBuckets) {
      if (!sessionId.isEmpty()) {
        trackPreLoginSessionLocked(sessionId, key, nowMs);
      }
      PreLoginBucket existing = preLoginBuckets.get(key);
      if (existing != null && nowMs - existing.lastActiveMs <= PRE_LOGIN_IDLE_TTL_MS) {
        existing.lastActiveMs = nowMs;
        return existing;
      }
      preLoginBuckets.remove(key);
      evictPreLoginBucketsLocked(nowMs);
      PreLoginBucket created = new PreLoginBucket(new FairPlayEnforcementEngine(policy), nowMs);
      preLoginBuckets.put(key, created);
      return created;
    }
  }

  private void trackPreLoginSessionLocked(String sessionId, String canonicalKey, long nowMs) {
    sessionPreLoginKeys.remove(sessionId);
    var it = sessionPreLoginKeys.entrySet().iterator();
    while (it.hasNext()) {
      PreLoginSessionLink eldest = it.next().getValue();
      if (nowMs - eldest.lastActiveMs() > PRE_LOGIN_IDLE_TTL_MS
          || sessionPreLoginKeys.size() >= PRE_LOGIN_MAX_ENTRIES) {
        it.remove();
      } else {
        break;
      }
    }
    sessionPreLoginKeys.put(sessionId, new PreLoginSessionLink(canonicalKey, nowMs));
  }

  private void evictPreLoginBucketsLocked(long nowMs) {
    var it = preLoginBuckets.entrySet().iterator();
    while (it.hasNext()) {
      PreLoginBucket eldest = it.next().getValue();
      if (nowMs - eldest.lastActiveMs > PRE_LOGIN_IDLE_TTL_MS
          || preLoginBuckets.size() >= PRE_LOGIN_MAX_ENTRIES) {
        it.remove();
      } else {
        break;
      }
    }
  }

  public EnforcementResult enforceDecision(
      Session session, Decision decision, String account, long characterId, String remoteIp,
      boolean enforceActive) {
    return enforceWithIdentity(
        session, decision, buildIdentity(session, account, characterId, remoteIp), enforceActive);
  }

  private EnforcementResult enforceWithIdentity(
      Session session, Decision decision, Identity id, boolean enforceActive) {
    if (decision == null || decision.signal().allowedEvent()) {
      return new EnforcementResult(id.canonical(), decision, 0L, false, false, false, 0);
    }
    boolean shouldBlock =
        enforceActive
            && (decision.grade() == Grade.QUARANTINE || decision.grade() == Grade.AUTO_SUSPEND);
    if (!shouldBlock) {
      try {
        FairPlayBanStore.enforceDecision(db, sessions, decision, id.account(), id.ip(), false);
      } catch (Exception failure) {
        log.warn("[l001] observation write failed, fallback to memory: {}", failure.getMessage());
        SessionObservations.add(db, decision);
      }
      return new EnforcementResult(id.canonical(), decision, 0L, false, false, false, 0);
    }
    return enforceBlockingDecision(session, decision, id);
  }

  private EnforcementResult enforceBlockingDecision(Session session, Decision decision, Identity id) {
    long banId = 0L;
    boolean deduplicated = false;
    boolean fallbackBlocked = false;
    synchronized (stripes[id.canonical().hashCode() & (STRIPE_COUNT - 1)]) {
      try {
        long existingId = findRealActiveBanId(id);
        if (existingId > 0L) {
          banId = existingId;
          deduplicated = true;
          log.info("[l001] deduplicated active ban id={} identity={}", banId, id.canonical());
        } else {
          banId = persistNewBan(decision, id);
        }
      } catch (Exception failure) {
        fallbackBlocked = true;
        log.warn("[l001] fail-closed fallback identity={} err={}", id.canonical(), failure.getMessage());
        SessionObservations.add(db, decision);
        recordTempBlock(id);
        scheduleRetry(decision, id, 1);
      }
    }
    int kicked = kickAllDimensions(session, id);
    return new EnforcementResult(
        id.canonical(), decision, banId, deduplicated, true, fallbackBlocked, kicked);
  }

  private long findRealActiveBanId(Identity id) {
    Map<String, Object> existing =
        FairPlayBanStore.activeBan(db, id.account(), id.characterId(), id.ip());
    if (existing == null) {
      return 0L;
    }
    Object rawId = existing.get("id");
    long banId = rawId instanceof Number num ? num.longValue() : -1L;
    if (banId < 0L || "SYSTEM".equals(existing.get("target_type"))) {
      throw new IllegalStateException("fairplay_store_unavailable");
    }
    return banId;
  }

  private long persistNewBan(Decision decision, Identity id) throws Exception {
    if (!id.account().isEmpty() || id.characterId() > 0L) {
      return FairPlayBanStore.enforceDecision(db, sessions, decision, id.account(), id.ip(), true);
    }
    if (id.ip().isEmpty()) {
      SessionObservations.add(db, decision);
      return 0L;
    }
    long duration = decision.grade() == Grade.AUTO_SUSPEND ? 0L : 1800L;
    String reason = "fairplay:" + decision.signal().kind().name()
        + " score=" + String.format(Locale.ROOT, "%.1f", decision.score());
    long banId;
    try (Connection conn = db.open()) {
      FairPlayBanStore.ensureSchema(conn);
      FairPlayEnforcementEngine.journal(conn, decision);
      try (WriteTxn txn = WriteTxn.withFiveSecondWait(conn)) {
        banId = FairPlayBanStore.ban(conn, "IP", id.ip(), duration, reason, "l001-coordinator");
        txn.commit();
      }
    }
    SessionObservations.add(db, decision);
    return banId;
  }

  private int kickAllDimensions(Session session, Identity id) {
    int kicked = 0;
    if (session != null) {
      session.revoke();
      if (session.channel() != null) {
        session.channel().close();
      }
      kicked++;
    }
    if (sessions == null) {
      return kicked;
    }
    if (!id.account().isEmpty()) {
      kicked += FairPlayBanStore.kickMatching(sessions, "ACCOUNT", id.account());
    }
    if (id.characterId() > 0L) {
      kicked += FairPlayBanStore.kickMatching(sessions, "CHARACTER", Long.toString(id.characterId()));
    }
    if (!id.ip().isEmpty()) {
      kicked += FairPlayBanStore.kickMatching(sessions, "IP", id.ip());
    }
    return kicked;
  }

  private static List<String> tempKeys(String account, long characterId, String ip) {
    List<String> keys = new ArrayList<>(3);
    String normAccount = account == null ? "" : account.trim().toLowerCase(Locale.ROOT);
    String normIp = normalizeIp(ip);
    if (!normAccount.isEmpty()) {
      keys.add("acc:" + normAccount);
    }
    if (characterId > 0L) {
      keys.add("char:" + characterId);
    }
    if (!normIp.isEmpty()) {
      keys.add("ip:" + normIp);
    }
    return keys;
  }

  private void recordTempBlock(Identity id) {
    long nowMs = System.currentTimeMillis();
    long expiresAt = nowMs + TEMP_BLOCK_TTL_MS;
    List<String> keys = tempKeys(id.account(), id.characterId(), id.ip());
    synchronized (tempBlocklist) {
      var it = tempBlocklist.entrySet().iterator();
      while (it.hasNext()) {
        if (it.next().getValue() <= nowMs || tempBlocklist.size() >= TEMP_BLOCK_MAX_ENTRIES) {
          it.remove();
        } else {
          break;
        }
      }
      for (String key : keys) {
        tempBlocklist.remove(key);
        tempBlocklist.put(key, expiresAt);
      }
    }
  }

  public boolean isTemporarilyBlocked(String account, long characterId, String remoteIp) {
    long nowMs = System.currentTimeMillis();
    List<String> keys = tempKeys(account, characterId, remoteIp);
    synchronized (tempBlocklist) {
      for (String key : keys) {
        Long expiresAt = tempBlocklist.get(key);
        if (expiresAt != null && expiresAt > nowMs) {
          return true;
        }
        if (expiresAt != null) {
          tempBlocklist.remove(key);
        }
      }
      return false;
    }
  }

  public boolean isBlocked(String account, long characterId, String remoteIp) {
    return isTemporarilyBlocked(account, characterId, remoteIp)
        || FairPlayBanStore.isBanned(db, account, characterId, remoteIp);
  }

  private void scheduleRetry(Decision decision, Identity id, int attempt) {
    if (closed.get() || attempt > MAX_RETRY_ATTEMPTS) {
      return;
    }
    if (pendingRetries.incrementAndGet() > MAX_PENDING_RETRIES) {
      pendingRetries.decrementAndGet();
      return;
    }
    long delayMs = RETRY_BASE_DELAY_MS * (1L << (attempt - 1));
    try {
      retryExecutor.schedule(() -> runRetry(decision, id, attempt), delayMs, TimeUnit.MILLISECONDS);
    } catch (RuntimeException rejected) {
      pendingRetries.decrementAndGet();
      log.warn("[l001] retry rejected identity={}: {}", id.canonical(), rejected.getMessage());
    }
  }

  private void runRetry(Decision decision, Identity id, int attempt) {
    pendingRetries.decrementAndGet();
    if (closed.get()) {
      return;
    }
    synchronized (stripes[id.canonical().hashCode() & (STRIPE_COUNT - 1)]) {
      try {
        if (findRealActiveBanId(id) == 0L) {
          persistNewBan(decision, id);
        }
        return;
      } catch (Exception failure) {
        log.warn("[l001] retry {} failed identity={}: {}", attempt, id.canonical(), failure.getMessage());
      }
    }
    scheduleRetry(decision, id, attempt + 1);
  }

  @Override
  public void close() {
    if (closed.compareAndSet(false, true)) {
      retryExecutor.shutdownNow();
    }
  }
}
