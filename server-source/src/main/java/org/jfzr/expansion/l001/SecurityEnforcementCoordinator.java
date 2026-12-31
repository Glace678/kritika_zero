// 【模块职责】在 expansion.l001 提供规范主体键解析、64 路条带锁幂等封禁、全量踢线与写库失败兜底阻断。
// 【上游入口与下游输出】安全遥测/0xDCE6 调用本协调器；下游复用 FairPlayRiskRegistry、FairPlayBanStore 与 SessionManager。
// 【线程模型与不变量】固定加锁顺序为条带锁→FairPlayBanStore.writeLock(db)，阻断决策必执行断链与有界临时黑名单。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿改存量 FairPlay/Session 文件；改后运行 python3 server-source/build.py 与 L001ConcurrentEnforcementTest。

package org.jfzr.expansion.l001;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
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
  private static final int PRE_LOGIN_MAX_ENTRIES = 10_000;
  private static final long PRE_LOGIN_IDLE_TTL_MS = 60L * 60L * 1000L;
  private static final int MAX_PRE_LOGIN_SIGNALS = 32;
  private static final int MAX_PENDING_RETRIES = 1_024;
  private static final int MAX_RETRY_ATTEMPTS = 4;
  private static final long RETRY_BASE_DELAY_MS = 200L;
  private static final Map<Database, Object[]> DB_STRIPES =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final Map<Database, Object> DB_IP_WRITE_LOCKS =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final Map<Database, LinkedHashMap<String, Long>> DB_TEMP_BLOCKLISTS =
      Collections.synchronizedMap(new WeakHashMap<>());

  private record StampedSignal(long atMs, Signal signal) {}

  private record Identity(String canonical, String account, long characterId, String ip, String sessionId) {}

  private record ActiveBanSummary(long banId, long expiresAt) {}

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
  private final Object ipWriteLock;
  private final LinkedHashMap<String, PreLoginBucket> preLoginBuckets =
      new LinkedHashMap<>(64, 0.75f, true);
  private final ConcurrentHashMap<String, String> sessionPreLoginKeys = new ConcurrentHashMap<>();
  private final LinkedHashMap<String, Long> tempBlocklist;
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
    this.ipWriteLock = DB_IP_WRITE_LOCKS.computeIfAbsent(db, unused -> new Object());
    this.tempBlocklist = tempBlocklistFor(db);
    this.retryExecutor = Executors.newSingleThreadScheduledExecutor(SecurityEnforcementCoordinator::retryThread);
  }

  private static LinkedHashMap<String, Long> tempBlocklistFor(Database db) {
    return DB_TEMP_BLOCKLISTS.computeIfAbsent(db, unused -> new LinkedHashMap<>(64, 0.75f, false));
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

  private void mergePreLoginRisk(Identity id) {
    if (id.sessionId().isEmpty()) {
      return;
    }
    Set<String> keys = new LinkedHashSet<>(2);
    String mapped = sessionPreLoginKeys.remove(id.sessionId());
    if (mapped != null) {
      keys.add(mapped);
    }
    keys.add("session:" + id.sessionId());
    List<PreLoginBucket> matchedBuckets = new ArrayList<>(keys.size());
    synchronized (preLoginBuckets) {
      for (String key : keys) {
        PreLoginBucket bucket = preLoginBuckets.remove(key);
        if (bucket != null) {
          matchedBuckets.add(bucket);
        }
      }
    }
    List<StampedSignal> pending = drainBuckets(matchedBuckets);
    if (pending.isEmpty()) {
      return;
    }
    long scoringOwner = id.characterId() > 0L ? id.characterId() : 1L;
    FairPlayEnforcementEngine engine = FairPlayRiskRegistry.engineFor(db, id.account(), scoringOwner, policy);
    for (StampedSignal stamped : pending) {
      engine.assessMonotonic(scoringOwner, stamped.atMs(), stamped.signal());
    }
    persistRiskSafely(id.account(), scoringOwner, engine);
  }

  private static List<StampedSignal> drainBuckets(List<PreLoginBucket> buckets) {
    List<StampedSignal> pending = new ArrayList<>();
    for (PreLoginBucket bucket : buckets) {
      synchronized (bucket) {
        pending.addAll(bucket.signals);
        bucket.signals.clear();
      }
    }
    return pending;
  }

  private Decision assessSignal(Identity id, Signal signal) {
    long nowMs = System.currentTimeMillis();
    long scoringOwner = id.characterId() > 0L ? id.characterId() : 1L;
    if (!id.account().isEmpty() || id.characterId() > 0L) {
      FairPlayEnforcementEngine engine =
          FairPlayRiskRegistry.engineFor(db, id.account(), scoringOwner, policy);
      Decision raw = engine.assessMonotonic(scoringOwner, nowMs, signal);
      if (!signal.allowedEvent()) {
        persistRiskSafely(id.account(), scoringOwner, engine);
      }
      return projectDecision(raw, id);
    }
    String preLoginKey = !id.sessionId().isEmpty() ? "session:" + id.sessionId() : id.canonical();
    if (!id.sessionId().isEmpty()) {
      sessionPreLoginKeys.put(id.sessionId(), preLoginKey);
    }
    PreLoginBucket bucket = preLoginBucketFor(preLoginKey, nowMs);
    Decision raw;
    synchronized (bucket) {
      if (!signal.allowedEvent()) {
        if (bucket.signals.size() >= MAX_PRE_LOGIN_SIGNALS) {
          bucket.signals.removeFirst();
        }
        bucket.signals.addLast(new StampedSignal(nowMs, signal));
      }
      raw = bucket.engine.assessMonotonic(scoringOwner, nowMs, signal);
    }
    return projectDecision(raw, id);
  }

  private static Decision projectDecision(Decision raw, Identity id) {
    if (raw == null || id.characterId() > 0L || raw.owner() == 0L) {
      return raw;
    }
    return new Decision(raw.at(), 0L, raw.signal(), raw.score(), raw.grade(), raw.accept());
  }

  private void persistRiskSafely(String account, long scoringOwner, FairPlayEnforcementEngine engine) {
    try {
      FairPlayRiskRegistry.persist(db, account, scoringOwner, engine);
    } catch (RuntimeException failure) {
      log.warn("[l001] risk state persist failed account={}: {}", account, failure.getMessage());
    }
  }

  private PreLoginBucket preLoginBucketFor(String key, long nowMs) {
    synchronized (preLoginBuckets) {
      PreLoginBucket existing = preLoginBuckets.get(key);
      if (existing != null && nowMs - existing.lastActiveMs <= PRE_LOGIN_IDLE_TTL_MS) {
        existing.lastActiveMs = nowMs;
        return existing;
      }
      preLoginBuckets.remove(key);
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
      PreLoginBucket created = new PreLoginBucket(new FairPlayEnforcementEngine(policy), nowMs);
      preLoginBuckets.put(key, created);
      return created;
    }
  }

  public EnforcementResult enforceDecision(
      Session session, Decision decision, String account, long characterId, String remoteIp,
      boolean enforceActive) {
    return enforceWithIdentity(
        session, decision, buildIdentity(session, account, characterId, remoteIp), enforceActive);
  }

  private EnforcementResult enforceWithIdentity(
      Session session, Decision rawDecision, Identity id, boolean enforceActive) {
    Decision decision = projectDecision(rawDecision, id);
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
        ActiveBanSummary existing = findRealActiveBan(id);
        boolean needsUpgrade = needsBanUpgrade(decision, existing);
        if (existing != null && !needsUpgrade) {
          banId = existing.banId();
          deduplicated = true;
          SessionObservations.add(db, decision);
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

  private static boolean needsBanUpgrade(Decision decision, ActiveBanSummary existing) {
    return existing != null
        && decision.grade() == Grade.AUTO_SUSPEND
        && existing.expiresAt() > 0L;
  }

  private ActiveBanSummary findRealActiveBan(Identity id) {
    Map<String, Object> existing =
        FairPlayBanStore.activeBan(db, id.account(), id.characterId(), id.ip());
    if (existing == null) {
      return null;
    }
    Object rawId = existing.get("id");
    long banId = rawId instanceof Number num ? num.longValue() : -1L;
    if (banId < 0L || "SYSTEM".equals(existing.get("target_type"))) {
      throw new IllegalStateException("fairplay_store_unavailable");
    }
    Object rawExpires = existing.get("expires_at");
    long expiresAt = rawExpires instanceof Number num ? num.longValue() : 0L;
    return new ActiveBanSummary(banId, expiresAt);
  }

  private long persistNewBan(Decision decision, Identity id) throws Exception {
    Decision enforceDecision = projectDecision(decision, id);
    if (!id.account().isEmpty() || id.characterId() > 0L) {
      return FairPlayBanStore.enforceDecision(
          db, sessions, enforceDecision, id.account(), id.ip(), true);
    }
    if (id.ip().isEmpty()) {
      SessionObservations.add(db, enforceDecision);
      return 0L;
    }
    long duration = enforceDecision.grade() == Grade.AUTO_SUSPEND ? 0L : 1800L;
    String reason = "fairplay:" + enforceDecision.signal().kind().name()
        + " score=" + String.format(Locale.ROOT, "%.1f", enforceDecision.score());
    long banId;
    synchronized (ipWriteLock) {
      try (Connection conn = db.open()) {
        FairPlayBanStore.ensureSchema(conn);
        try (WriteTxn txn = WriteTxn.withFiveSecondWait(conn)) {
          banId = FairPlayBanStore.ban(conn, "IP", id.ip(), duration, reason, "l001-coordinator");
          FairPlayEnforcementEngine.journal(
              nonAutoCommitView(conn), enforceDecision, "", id.ip(), banId);
          txn.commit();
        }
      }
    }
    SessionObservations.add(db, enforceDecision);
    return banId;
  }

  private static Connection nonAutoCommitView(Connection delegate) {
    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
              if ("getAutoCommit".equals(method.getName()) && (args == null || args.length == 0)) {
                return Boolean.FALSE;
              }
              try {
                return method.invoke(delegate, args);
              } catch (InvocationTargetException wrapped) {
                throw wrapped.getCause();
              }
            });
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
    boolean hasAccountOrChar = !id.account().isEmpty() || id.characterId() > 0L;
    if (!id.account().isEmpty()) {
      kicked += FairPlayBanStore.kickMatching(sessions, "ACCOUNT", id.account());
    }
    if (id.characterId() > 0L) {
      kicked += FairPlayBanStore.kickMatching(sessions, "CHARACTER", Long.toString(id.characterId()));
    }
    if (!hasAccountOrChar && !id.ip().isEmpty()) {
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
    recordTempBlockEntries(tempBlocklist, id.account(), id.characterId(), id.ip());
  }

  static void recordSharedTempBlock(Database db, String account, long characterId, String remoteIp) {
    if (db == null) {
      return;
    }
    recordTempBlockEntries(tempBlocklistFor(db), account, characterId, remoteIp);
  }

  private static void recordTempBlockEntries(
      LinkedHashMap<String, Long> blocklist, String account, long characterId, String ip) {
    long nowMs = System.currentTimeMillis();
    long expiresAt = nowMs + TEMP_BLOCK_TTL_MS;
    List<String> keys = tempKeys(account, characterId, ip);
    synchronized (blocklist) {
      var it = blocklist.entrySet().iterator();
      while (it.hasNext()) {
        if (it.next().getValue() <= nowMs || blocklist.size() >= TEMP_BLOCK_MAX_ENTRIES) {
          it.remove();
        } else {
          break;
        }
      }
      for (String key : keys) {
        blocklist.remove(key);
        blocklist.put(key, expiresAt);
      }
    }
  }

  public boolean isTemporarilyBlocked(String account, long characterId, String remoteIp) {
    return isTemporarilyBlockedIn(tempBlocklist, account, characterId, remoteIp);
  }

  public static boolean isTemporarilyBlocked(
      Database db, String account, long characterId, String remoteIp) {
    if (db == null) {
      return false;
    }
    LinkedHashMap<String, Long> blocklist = DB_TEMP_BLOCKLISTS.get(db);
    return blocklist != null && isTemporarilyBlockedIn(blocklist, account, characterId, remoteIp);
  }

  private static boolean isTemporarilyBlockedIn(
      LinkedHashMap<String, Long> blocklist, String account, long characterId, String remoteIp) {
    long nowMs = System.currentTimeMillis();
    List<String> keys = tempKeys(account, characterId, remoteIp);
    synchronized (blocklist) {
      for (String key : keys) {
        Long expiresAt = blocklist.get(key);
        if (expiresAt != null && expiresAt > nowMs) {
          return true;
        }
        if (expiresAt != null) {
          blocklist.remove(key);
        }
      }
      return false;
    }
  }

  public boolean isBlocked(String account, long characterId, String remoteIp) {
    return isTemporarilyBlocked(account, characterId, remoteIp)
        || FairPlayBanStore.isBanned(db, account, characterId, remoteIp);
  }

  public static boolean isBlocked(
      Database db, String account, long characterId, String remoteIp) {
    return isTemporarilyBlocked(db, account, characterId, remoteIp)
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
        ActiveBanSummary existing = findRealActiveBan(id);
        if (existing == null || needsBanUpgrade(decision, existing)) {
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
