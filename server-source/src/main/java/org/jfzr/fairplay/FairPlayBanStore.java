// 【模块职责】在现有管理存储中明确分离脱机只读审计观察。
// 【上游入口与下游输出】observeOnly 使用调用方只读快照和 ReviewFamily.Report，仅返回现有记录数与报告。
// 【线程模型与不变量】该观察方法不做迁移、账号查找、写日志或执行处分。
// 【安全修改指南（供人类与轻量 AI 阅读）】改脱机观察需保留 SELECT 及空表边界，禁止接入处分调用。

package org.jfzr.fairplay;

import static org.jfzr.admin.AdminSupport.*;
import java.lang.ref.WeakReference;
import java.net.InetSocketAddress;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.fairplay.telemetry.ReviewFamily;
import org.jfzr.feature.WriteTxn;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Persistent ban ledger and optional live enforcement bridge for self-hosted community servers.
 * Enforces ACCOUNT / CHARACTER / IP suspensions cleanly at login and during live sessions.
 */
public final class FairPlayBanStore {
  private static final Logger log = LoggerFactory.getLogger(FairPlayBanStore.class);
  private static final Set<String> VALID_TYPES = Set.of("ACCOUNT", "CHARACTER", "IP");
  private static final String TABLE_PRESENCE_SQL =
      "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_fairplay_bans'";
  private static final String TABLE_EXISTS_SQL =
      "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?";
  private static final String FAIL_CLOSED_PROP = "jfzr.p9.banCheckFailClosed";
  private static final String LIVE_RECHECK_MS_PROP = "jfzr.p9.liveBanRecheckMs";
  private static final long DEFAULT_LIVE_RECHECK_MS = 30_000L;
  private static final Map<String, Object> STORE_UNAVAILABLE_BAN =
      Map.of(
          "id", -1L,
          "target_type", "SYSTEM",
          "target_value", "",
          "reason", "fairplay_store_unavailable",
          "expires_at", 0L,
          "actor", "system");
  private static final Object INIT_LOCK = new Object();
  private static final Object SESSIONS_LOCK = new Object();
  private static final Set<Database> INITIALIZED = Collections.newSetFromMap(new WeakHashMap<>());
  private static final Set<Database> TABLE_PRESENT = Collections.newSetFromMap(new WeakHashMap<>());
  private static final Map<Database, Object> WRITE_LOCKS =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final Map<Database, Set<SessionManager>> SESSIONS = new WeakHashMap<>();
  private static final Map<String, WeakReference<Database>> DB_BY_URL = new ConcurrentHashMap<>();
  private static final Set<Database> REGISTERED_URLS =
      Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
  private static final CopyOnWriteArrayList<Consumer<String>> ACCOUNT_BAN_LISTENERS =
      new CopyOnWriteArrayList<>();
  private static final AtomicLong GLOBAL_BAN_EPOCH = new AtomicLong(0L);
  private static final AtomicLong LIVE_RECHECK_DB_LOOKUPS = new AtomicLong(0L);
  private static final Map<Database, AtomicLong> BAN_EPOCHS = new WeakHashMap<>();
  private static final ConcurrentHashMap<Session, LiveBanRecheckState> LIVE_RECHECK_STATES =
      new ConcurrentHashMap<>();

  private static final class LiveBanRecheckState {
    volatile long lastEpoch = -1L;
    volatile long lastCheckMs = 0L;
  }

  private FairPlayBanStore() {}

  public static void addAccountBanListener(Consumer<String> listener) {
    if (listener != null) {
      ACCOUNT_BAN_LISTENERS.addIfAbsent(listener);
    }
  }

  public static void removeAccountBanListener(Consumer<String> listener) {
    if (listener != null) {
      ACCOUNT_BAN_LISTENERS.remove(listener);
    }
  }

  private static void notifyAccountBanned(String targetType, String targetValue) {
    if (targetType == null || targetValue == null || !"ACCOUNT".equalsIgnoreCase(targetType.trim())) {
      return;
    }
    String normalized = targetValue.trim().toLowerCase(Locale.ROOT);
    if (normalized.isEmpty()) {
      return;
    }
    for (Consumer<String> listener : ACCOUNT_BAN_LISTENERS) {
      try {
        listener.accept(normalized);
      } catch (Exception failure) {
        log.warn("[FairPlay] account ban listener failed account={}", normalized, failure);
      }
    }
  }

  static void registerDatabase(Database db) {
    if (db == null || db.file() == null) {
      return;
    }
    putDatabaseUrl("jdbc:sqlite:" + db.file(), db);
  }

  private static void registerDatabase(Database db, Connection connection) {
    if (db == null || connection == null) {
      return;
    }
    registerDatabase(db);
    if (!REGISTERED_URLS.add(db)) {
      return;
    }
    String url = connectionUrl(connection);
    if (url != null) {
      putDatabaseUrl(url, db);
    }
  }

  private static void putDatabaseUrl(String url, Database db) {
    if (url == null || url.isBlank()) {
      return;
    }
    if (DB_BY_URL.size() > 64) {
      DB_BY_URL.entrySet().removeIf(entry -> entry.getValue().get() == null);
    }
    DB_BY_URL.put(url, new WeakReference<>(db));
  }

  private static String connectionUrl(Connection connection) {
    try {
      DatabaseMetaData meta = connection.getMetaData();
      return meta == null ? null : meta.getURL();
    } catch (SQLException failure) {
      log.debug("[FairPlay] failed to inspect connection URL for risk reset", failure);
      return null;
    }
  }

  private static Database databaseFor(Connection connection) {
    String url = connectionUrl(connection);
    if (url == null || url.isBlank()) {
      return null;
    }
    WeakReference<Database> ref = DB_BY_URL.get(url);
    return ref == null ? null : ref.get();
  }
  private static Object writeLock(Database db) {
    return WRITE_LOCKS.computeIfAbsent(db, unused -> new Object());
  }

  public static void bindSessions(Database db, SessionManager sessions) {
    if (db == null || sessions == null) {
      return;
    }
    synchronized (SESSIONS_LOCK) {
      SESSIONS
          .computeIfAbsent(db, unused -> Collections.newSetFromMap(new WeakHashMap<>()))
          .add(sessions);
    }
  }

  public static void unbindSessions(Database db, SessionManager sessions) {
    if (db == null || sessions == null) {
      return;
    }
    synchronized (SESSIONS_LOCK) {
      Set<SessionManager> bound = SESSIONS.get(db);
      if (bound != null) {
        bound.remove(sessions);
        if (bound.isEmpty()) {
          SESSIONS.remove(db);
        }
      }
    }
  }

  private static List<SessionManager> boundSessions(Database db) {
    if (db == null) {
      return List.of();
    }
    synchronized (SESSIONS_LOCK) {
      Set<SessionManager> bound = SESSIONS.get(db);
      if (bound == null || bound.isEmpty()) {
        return List.of();
      }
      return List.copyOf(bound);
    }
  }

  static Session findOnlineSession(Database db, long characterId) {
    if (db == null || characterId <= 0L) {
      return null;
    }
    for (SessionManager manager : boundSessions(db)) {
      for (Session session : manager.all()) {
        if (session != null && !session.isRevoked() && session.characterId() == characterId) {
          return session;
        }
      }
    }
    return null;
  }

  private static AtomicLong dbEpochCounter(Database db) {
    synchronized (SESSIONS_LOCK) {
      return BAN_EPOCHS.computeIfAbsent(db, unused -> new AtomicLong(0L));
    }
  }

  public static long banEpoch(Database db) {
    long global = GLOBAL_BAN_EPOCH.get();
    if (db == null) {
      return global;
    }
    return global + dbEpochCounter(db).get();
  }

  private static void bumpBanEpoch(Database db) {
    if (db == null) {
      GLOBAL_BAN_EPOCH.incrementAndGet();
    } else {
      dbEpochCounter(db).incrementAndGet();
    }
  }

  public static Map<String, Object> checkLiveSessionBan(Database db, Session session) {
    if (db == null || session == null) {
      return null;
    }
    String account = session.account();
    long accountId = Math.max(0L, session.accountId());
    long characterId = Math.max(0L, session.characterId());
    if ((account == null || account.isBlank()) && accountId <= 0L && characterId <= 0L) {
      return null;
    }
    LiveBanRecheckState state =
        LIVE_RECHECK_STATES.computeIfAbsent(session, unused -> new LiveBanRecheckState());
    long currentEpoch = banEpoch(db);
    long nowMs = System.currentTimeMillis();
    long intervalMs = Long.getLong(LIVE_RECHECK_MS_PROP, DEFAULT_LIVE_RECHECK_MS);
    if (state.lastEpoch == currentEpoch
        && (intervalMs <= 0L || (nowMs - state.lastCheckMs) < intervalMs)) {
      return null;
    }
    String remoteIp = extractSessionIp(session);
    LIVE_RECHECK_DB_LOOKUPS.incrementAndGet();
    Map<String, Object> active = activeBan(db, account, accountId, characterId, remoteIp);
    state.lastEpoch = currentEpoch;
    state.lastCheckMs = nowMs;
    if (active != null) {
      LIVE_RECHECK_STATES.remove(session, state);
    }
    return active;
  }

  public static long liveBanRecheckDbLookups() {
    return LIVE_RECHECK_DB_LOOKUPS.get();
  }

  public static void clearSessionRecheck(Session session) {
    if (session != null) {
      LIVE_RECHECK_STATES.remove(session);
    }
  }

  private static String extractSessionIp(Session clientSession) {
    if (clientSession == null
        || clientSession.channel() == null
        || !(clientSession.channel().remoteAddress() instanceof InetSocketAddress isa)) {
      return "";
    }
    return isa.getAddress() != null ? isa.getAddress().getHostAddress() : isa.getHostString();
  }

  /**
   * Context for detached audits only. No migration, account lookup, journal write or enforcement.
   */
  public record ObservationSummary(ReviewFamily.Report telemetry, long existingRows) {}

  public static ObservationSummary observeOnly(Connection snapshot, ReviewFamily.Report report)
      throws SQLException {
    Objects.requireNonNull(report);
    long rows = 0;
    if (scalar(snapshot, TABLE_PRESENCE_SQL) > 0) {
      rows = scalar(snapshot, "SELECT COUNT(*) FROM p9_fairplay_bans");
    }
    return new ObservationSummary(report, rows);
  }

  public static void ensureSchema(Connection connection) throws SQLException {
    update(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_fairplay_bans("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "created_at INTEGER NOT NULL,"
            + "expires_at INTEGER NOT NULL,"
            + "target_type TEXT NOT NULL,"
            + "target_value TEXT NOT NULL,"
            + "reason TEXT NOT NULL,"
            + "actor TEXT NOT NULL,"
            + "active INTEGER NOT NULL DEFAULT 1,"
            + "unbanned_at INTEGER,"
            + "unbanned_by TEXT)");
    update(
        connection,
        "CREATE INDEX IF NOT EXISTS idx_p9_fp_bans_lookup "
            + "ON p9_fairplay_bans(active, target_type, target_value)");
    FairPlayEnforcementEngine.createJournal(connection);
  }

  private static void initOnce(Database db) throws SQLException {
    synchronized (INIT_LOCK) {
      if (INITIALIZED.contains(db)) {
        return;
      }
      try (var connection = db.open()) {
        registerDatabase(db, connection);
        ensureSchema(connection);
        verifyJournalOnInit(connection);
      }
      INITIALIZED.add(db);
      TABLE_PRESENT.add(db);
    }
  }

  private static void verifyJournalOnInit(Connection connection) {
    try {
      if (!FairPlayEnforcementEngine.verifyJournal(connection)) {
        log.error("[FairPlay] evidence journal integrity check FAILED during store init");
      }
    } catch (Exception failure) {
      log.error("[FairPlay] evidence journal self-check error during store init", failure);
    }
  }

  public static boolean verifyJournal(Database db) throws Exception {
    Objects.requireNonNull(db, "db");
    try (var connection = db.open()) {
      ensureSchema(connection);
      return FairPlayEnforcementEngine.verifyJournal(connection);
    }
  }

  private static boolean hasBanTable(Database db, Connection connection) throws SQLException {
    synchronized (INIT_LOCK) {
      if (TABLE_PRESENT.contains(db)) {
        return true;
      }
    }
    if (scalar(connection, TABLE_PRESENCE_SQL) == 0) {
      return false;
    }
    synchronized (INIT_LOCK) {
      TABLE_PRESENT.add(db);
    }
    return true;
  }

  private static boolean isFailClosed() {
    return !"false".equalsIgnoreCase(System.getProperty(FAIL_CLOSED_PROP, "true").trim());
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    return connection != null && scalar(connection, TABLE_EXISTS_SQL, tableName) > 0;
  }

  private static long parsePositiveLong(String raw) {
    if (raw == null) {
      return -1L;
    }
    String trimmed = raw.trim();
    if (trimmed.isEmpty()) {
      return -1L;
    }
    try {
      long value = Long.parseLong(trimmed);
      return value > 0L ? value : -1L;
    } catch (NumberFormatException ex) {
      return -1L;
    }
  }

  private static String lookupAccountLoginById(Connection connection, long accountId)
      throws SQLException {
    if (accountId <= 0L || !tableExists(connection, "account")) {
      return null;
    }
    var found = rows(connection, "SELECT login FROM account WHERE id=? LIMIT 1", accountId);
    if (found.isEmpty()) {
      return null;
    }
    Object rawLogin = found.getFirst().get("login");
    if (rawLogin == null) {
      return null;
    }
    String normalized = String.valueOf(rawLogin).trim().toLowerCase(Locale.ROOT);
    return normalized.isEmpty() ? null : normalized;
  }

  private static long lookupAccountIdByLogin(Connection connection, String normalizedLogin)
      throws SQLException {
    if (normalizedLogin == null
        || normalizedLogin.isEmpty()
        || !tableExists(connection, "account")) {
      return -1L;
    }
    var found =
        rows(
            connection,
            "SELECT id FROM account WHERE LOWER(login)=? LIMIT 1",
            normalizedLogin);
    if (found.isEmpty()) {
      return -1L;
    }
    Object rawId = found.getFirst().get("id");
    if (rawId instanceof Number num) {
      long id = num.longValue();
      return id > 0L ? id : -1L;
    }
    return rawId == null ? -1L : parsePositiveLong(String.valueOf(rawId));
  }

  public static String canonicalizeTargetValue(
      Connection connection, String targetType, String targetValue) throws SQLException {
    String type = targetType == null ? "" : targetType.trim().toUpperCase(Locale.ROOT);
    String raw = targetValue == null ? "" : targetValue.trim();
    if ("CHARACTER".equals(type)) {
      long charId = parsePositiveLong(raw);
      check(charId > 0L, "ban_target_value");
      return Long.toString(charId);
    }
    if ("IP".equals(type)) {
      return normalizeIp(raw);
    }
    if (!"ACCOUNT".equals(type)) {
      return raw;
    }
    String normalized = raw.toLowerCase(Locale.ROOT);
    if (normalized.isEmpty() || !tableExists(connection, "account")) {
      return normalized;
    }
    if (scalar(connection, "SELECT COUNT(*) FROM account WHERE LOWER(login)=?", normalized) > 0) {
      return normalized;
    }
    long accountId = parsePositiveLong(normalized);
    if (accountId <= 0L) {
      return normalized;
    }
    String resolvedLogin = lookupAccountLoginById(connection, accountId);
    return resolvedLogin != null ? resolvedLogin : normalized;
  }

  public static long ban(
      Connection connection,
      String targetType,
      String targetValue,
      long durationSeconds,
      String reason,
      String actor)
      throws SQLException {
    ensureSchema(connection);
    String type = targetType == null ? "" : targetType.trim().toUpperCase(Locale.ROOT);
    check(VALID_TYPES.contains(type), "ban_target_type");
    String canonicalValue = canonicalizeTargetValue(connection, type, targetValue);
    long banId = banInTxn(connection, type, canonicalValue, durationSeconds, reason, actor);
    notifyAccountBanned(type, canonicalValue);
    bumpBanEpoch(null);
    return banId;
  }

  private static long banInTxn(
      Connection connection,
      String targetType,
      String targetValue,
      long durationSeconds,
      String reason,
      String actor)
      throws SQLException {
    String type = targetType == null ? "" : targetType.trim().toUpperCase(Locale.ROOT);
    check(VALID_TYPES.contains(type), "ban_target_type");
    String val = canonicalizeTargetValue(connection, type, targetValue);
    check(!val.isEmpty() && val.length() <= 128, "ban_target_value");
    check(durationSeconds >= 0 && durationSeconds <= 315_360_000L, "ban_duration");
    String why = (reason == null || reason.isBlank()) ? "gm_action" : reason.trim();
    if (why.length() > 200) {
      why = why.substring(0, 200);
    }

    String who = (actor == null || actor.isBlank()) ? "system" : actor.trim();
    long at = now();
    long expires = durationSeconds == 0 ? 0L : at + durationSeconds;
    Map<String, Object> existing = findActiveTargetBan(connection, type, val, at);
    if (existing != null) {
      long existingId = ((Number) existing.get("id")).longValue();
      long existingExpires = ((Number) existing.get("expires_at")).longValue();
      if (isStricterExpiry(existingExpires, expires)) {
        update(
            connection,
            "UPDATE p9_fairplay_bans SET expires_at=?,reason=?,actor=? WHERE id=? AND active=1",
            expires,
            why,
            who,
            existingId);
      }
      return existingId;
    }
    update(
        connection,
        "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active)"
            + " VALUES(?,?,?,?,?,?,1)",
        at,
        expires,
        type,
        val,
        why,
        who);
    return scalar(connection, "SELECT last_insert_rowid()");
  }

  private static Map<String, Object> findActiveTargetBan(
      Connection connection, String type, String normalizedVal, long now) throws SQLException {
    String canonical = canonicalizeTargetValue(connection, type, normalizedVal);
    if ("IP".equals(type)) {
      String altIp = alternateIpForm(canonical);
      var hit =
          rows(
              connection,
              "SELECT id,expires_at FROM p9_fairplay_bans "
                  + "WHERE active=1 AND target_type='IP' "
                  + "AND (LOWER(target_value)=? OR LOWER(target_value)=?) "
                  + "AND (expires_at=0 OR expires_at>?) ORDER BY id DESC LIMIT 1",
              canonical,
              altIp,
              now);
      return hit.isEmpty() ? null : hit.getFirst();
    }
    var hit =
        rows(
            connection,
            "SELECT id,expires_at FROM p9_fairplay_bans "
                + "WHERE active=1 AND target_type=? AND LOWER(target_value)=? "
                + "AND (expires_at=0 OR expires_at>?) ORDER BY id DESC LIMIT 1",
            type,
            canonical.toLowerCase(Locale.ROOT),
            now);
    return hit.isEmpty() ? null : hit.getFirst();
  }

  private static boolean isStricterExpiry(long existingExpires, long newExpires) {
    if (existingExpires == 0L) {
      return false;
    }
    return newExpires == 0L || newExpires > existingExpires;
  }

  public static boolean unban(Connection connection, long banId, String actor) throws SQLException {
    return unbanInternal(null, connection, banId, actor);
  }

  public static boolean unban(Database db, Connection connection, long banId, String actor)
      throws SQLException {
    return unbanInternal(db, connection, banId, actor);
  }

  public static boolean unban(Database db, long banId, String actor) throws SQLException {
    Objects.requireNonNull(db, "db");
    try (var connection = db.open()) {
      return unbanInternal(db, connection, banId, actor);
    }
  }

  private static boolean unbanInternal(Database db, Connection connection, long banId, String actor)
      throws SQLException {
    ensureSchema(connection);
    var targetRows =
        rows(
            connection,
            "SELECT target_type,target_value FROM p9_fairplay_bans WHERE id=? AND active=1",
            banId);
    if (targetRows.isEmpty()) {
      return false;
    }
    String targetType = Objects.toString(targetRows.getFirst().get("target_type"), "");
    String targetValue = Objects.toString(targetRows.getFirst().get("target_value"), "");
    String who = (actor == null || actor.isBlank()) ? "system" : actor.trim();
    long unbannedAt = now();
    int updated =
        update(
            connection,
            "UPDATE p9_fairplay_bans SET active=0,unbanned_at=?,unbanned_by=? WHERE id=? AND active=1",
            unbannedAt,
            who,
            banId);
    if (updated != 1) {
      return false;
    }
    deactivateDuplicateActiveBans(connection, targetType, targetValue, unbannedAt, who);
    Set<String> resetTargets = collectUnbanRiskTargets(connection, targetType, targetValue);
    Database resolvedDb = db != null ? db : databaseFor(connection);
    for (String resetTarget : resetTargets) {
      if (resolvedDb != null) {
        FairPlayRiskRegistry.resetTarget(resolvedDb, targetType, resetTarget);
        FairPlayRiskRegistry.resetByTarget(resolvedDb, targetType, resetTarget);
      } else {
        FairPlayRiskRegistry.resetTargetForConnection(connection, targetType, resetTarget);
      }
    }
    bumpBanEpoch(resolvedDb);
    return true;
  }

  private static Set<String> collectUnbanRiskTargets(
      Connection connection, String targetType, String targetValue) throws SQLException {
    Set<String> targets = new LinkedHashSet<>();
    String trimmed = targetValue == null ? "" : targetValue.trim();
    if (!trimmed.isEmpty()) {
      targets.add(trimmed);
    }
    String type = targetType == null ? "" : targetType.trim().toUpperCase(Locale.ROOT);
    if ("ACCOUNT".equals(type)) {
      targets.addAll(resolveAccountAliases(connection, trimmed));
    } else if ("CHARACTER".equals(type)) {
      long charId = parsePositiveLong(trimmed);
      if (charId > 0L) {
        targets.add(Long.toString(charId));
      }
    }
    return targets;
  }

  private static Set<String> resolveAccountAliases(Connection connection, String rawTarget)
      throws SQLException {
    Set<String> aliases = new LinkedHashSet<>();
    String normalized = rawTarget == null ? "" : rawTarget.trim().toLowerCase(Locale.ROOT);
    if (normalized.isEmpty()) {
      return aliases;
    }
    aliases.add(normalized);
    String canonical = canonicalizeTargetValue(connection, "ACCOUNT", normalized);
    if (!canonical.isEmpty()) {
      aliases.add(canonical);
    }
    long parsedId = parsePositiveLong(normalized);
    if (parsedId > 0L) {
      aliases.add(Long.toString(parsedId));
      String byId = lookupAccountLoginById(connection, parsedId);
      if (byId != null) {
        aliases.add(byId);
      }
    }
    long idForCanonical = lookupAccountIdByLogin(connection, canonical);
    if (idForCanonical > 0L) {
      aliases.add(Long.toString(idForCanonical));
    }
    if (!canonical.equals(normalized)) {
      long idForRaw = lookupAccountIdByLogin(connection, normalized);
      if (idForRaw > 0L) {
        aliases.add(Long.toString(idForRaw));
      }
    }
    return aliases;
  }

  private static void deactivateDuplicateActiveBans(
      Connection connection, String targetType, String targetValue, long unbannedAt, String actor)
      throws SQLException {
    String type = targetType.trim().toUpperCase(Locale.ROOT);
    String val = targetValue.trim();
    if (val.isEmpty()) {
      return;
    }
    if ("IP".equals(type)) {
      String norm = canonicalizeTargetValue(connection, "IP", val);
      String alt = alternateIpForm(norm);
      update(
          connection,
          "UPDATE p9_fairplay_bans SET active=0,unbanned_at=?,unbanned_by=? "
              + "WHERE active=1 AND target_type='IP' "
              + "AND (LOWER(target_value)=? OR LOWER(target_value)=? OR LOWER(target_value)=?)",
          unbannedAt,
          actor,
          norm,
          alt,
          val.toLowerCase(Locale.ROOT));
      return;
    }
    if ("ACCOUNT".equals(type)) {
      for (String alias : resolveAccountAliases(connection, val)) {
        update(
            connection,
            "UPDATE p9_fairplay_bans SET active=0,unbanned_at=?,unbanned_by=? "
                + "WHERE active=1 AND target_type='ACCOUNT' AND LOWER(target_value)=?",
            unbannedAt,
            actor,
            alias);
      }
      return;
    }
    if ("CHARACTER".equals(type)) {
      Set<String> charTargets = new LinkedHashSet<>();
      charTargets.add(val.toLowerCase(Locale.ROOT));
      long charId = parsePositiveLong(val);
      if (charId > 0L) {
        charTargets.add(Long.toString(charId));
      }
      for (String charTarget : charTargets) {
        update(
            connection,
            "UPDATE p9_fairplay_bans SET active=0,unbanned_at=?,unbanned_by=? "
                + "WHERE active=1 AND target_type='CHARACTER' AND LOWER(target_value)=?",
            unbannedAt,
            actor,
            charTarget);
      }
      return;
    }
    update(
        connection,
        "UPDATE p9_fairplay_bans SET active=0,unbanned_at=?,unbanned_by=? "
            + "WHERE active=1 AND target_type=? AND LOWER(target_value)=?",
        unbannedAt,
        actor,
        type,
        val.toLowerCase(Locale.ROOT));
  }

  public static Map<String, Object> activeBan(
      Database db, String account, long characterId, String ip) {
    return activeBan(db, account, 0L, characterId, ip);
  }

  private static Map<String, Object> activeBan(
      Database db, String account, long accountId, long characterId, String ip) {
    if (db == null) {
      return null;
    }

    try (var connection = db.open()) {
      registerDatabase(db, connection);
      if (!hasBanTable(db, connection)) {
        return null;
      }
      return queryActiveBan(connection, account, accountId, characterId, ip, now());
    } catch (Exception failure) {
      boolean failClosed = isFailClosed();
      log.error(
          "[FairPlay] activeBan lookup failed account={} characterId={} ip={} failClosed={}",
          account,
          characterId,
          ip,
          failClosed,
          failure);
      return failClosed ? STORE_UNAVAILABLE_BAN : null;
    }
  }

  private static Map<String, Object> queryActiveAccountBanByValue(
      Connection connection, String normalizedTarget, long now) throws SQLException {
    if (normalizedTarget == null || normalizedTarget.isEmpty()) {
      return null;
    }
    var hit =
        rows(
            connection,
            "SELECT id,target_type,target_value,reason,expires_at,actor FROM p9_fairplay_bans "
                + "WHERE active=1 AND target_type='ACCOUNT' AND LOWER(target_value)=? "
                + "AND (expires_at=0 OR expires_at>?) ORDER BY id DESC LIMIT 1",
            normalizedTarget,
            now);
    return hit.isEmpty() ? null : hit.getFirst();
  }

  private static Map<String, Object> queryFirstMatchingAccountBan(
      Connection connection, Set<String> candidates, long now) throws SQLException {
    for (String candidate : candidates) {
      Map<String, Object> hit = queryActiveAccountBanByValue(connection, candidate, now);
      if (hit != null) {
        return hit;
      }
    }
    return null;
  }

  private static Map<String, Object> queryActiveAccountBan(
      Connection connection, String account, long accountId, long now) throws SQLException {
    String normalized = account == null ? "" : account.trim().toLowerCase(Locale.ROOT);
    Map<String, Object> direct = queryActiveAccountBanByValue(connection, normalized, now);
    if (direct != null) {
      return direct;
    }
    Set<String> fallbacks = new LinkedHashSet<>();
    if (accountId > 0L) {
      fallbacks.add(Long.toString(accountId));
    }
    long parsedId = parsePositiveLong(normalized);
    if (parsedId > 0L) {
      fallbacks.add(Long.toString(parsedId));
      String byParsedId = lookupAccountLoginById(connection, parsedId);
      if (byParsedId != null) {
        fallbacks.add(byParsedId);
      }
    }
    long idByLogin = lookupAccountIdByLogin(connection, normalized);
    if (idByLogin > 0L) {
      fallbacks.add(Long.toString(idByLogin));
    }
    if (accountId > 0L) {
      String bySessionId = lookupAccountLoginById(connection, accountId);
      if (bySessionId != null) {
        fallbacks.add(bySessionId);
      }
    }
    fallbacks.remove(normalized);
    return queryFirstMatchingAccountBan(connection, fallbacks, now);
  }

  private static Map<String, Object> queryActiveBan(
      Connection connection, String account, long accountId, long characterId, String ip, long now)
      throws SQLException {
    Map<String, Object> accountBan = queryActiveAccountBan(connection, account, accountId, now);
    if (accountBan != null) {
      return accountBan;
    }
    if (characterId > 0) {
      var hit =
          rows(
              connection,
              "SELECT id,target_type,target_value,reason,expires_at,actor FROM p9_fairplay_bans "
                  + "WHERE active=1 AND target_type='CHARACTER' AND target_value=? "
                  + "AND (expires_at=0 OR expires_at>?) ORDER BY id DESC LIMIT 1",
              Long.toString(characterId),
              now);
      if (!hit.isEmpty()) {
        return hit.getFirst();
      }
    }
    String normalizedIp = normalizeIp(ip);
    if (!normalizedIp.isEmpty()) {
      String alternateIp = alternateIpForm(normalizedIp);
      var hit =
          rows(
              connection,
              "SELECT id,target_type,target_value,reason,expires_at,actor FROM p9_fairplay_bans "
                  + "WHERE active=1 AND target_type='IP' "
                  + "AND (LOWER(target_value)=? OR LOWER(target_value)=?) "
                  + "AND (expires_at=0 OR expires_at>?) ORDER BY id DESC LIMIT 1",
              normalizedIp,
              alternateIp,
              now);
      if (!hit.isEmpty()) {
        return hit.getFirst();
      }
    }
    return null;
  }

  static String normalizeIp(String raw) {
    if (raw == null) {
      return "";
    }
    String text = raw.trim();
    if (text.startsWith("[") && text.endsWith("]") && text.length() >= 2) {
      text = text.substring(1, text.length() - 1).trim();
    }
    int zoneIndex = text.indexOf('%');
    if (zoneIndex >= 0) {
      text = text.substring(0, zoneIndex).trim();
    }
    if (text.isEmpty()) {
      return "";
    }
    String lower = text.toLowerCase(Locale.ROOT);
    if (lower.indexOf(':') >= 0) {
      int[] groups = parseIpv6Literal(lower);
      if (groups != null) {
        if (isIpv4MappedIpv6(groups)) {
          return formatMappedIpv4(groups);
        }
        return formatCompressedIpv6(groups);
      }
    }
    return text.toLowerCase(Locale.ROOT);
  }

  private static int[] parseIpv6Hextets(String text) {
    int doubleColon = text.indexOf("::");
    if (doubleColon >= 0 && text.indexOf("::", doubleColon + 2) >= 0) {
      return null;
    }
    List<Integer> left = new ArrayList<>(8);
    List<Integer> right = new ArrayList<>(8);
    if (doubleColon < 0) {
      if (!parseIpv6Segment(text, true, left) || left.size() != 8) {
        return null;
      }
      return toHextetArray(left, right);
    }
    String leftStr = text.substring(0, doubleColon);
    String rightStr = text.substring(doubleColon + 2);
    if (leftStr.startsWith(":") || leftStr.endsWith(":") || rightStr.startsWith(":") || rightStr.endsWith(":")) {
      return null;
    }
    if (!leftStr.isEmpty() && !parseIpv6Segment(leftStr, false, left)) {
      return null;
    }
    if (!rightStr.isEmpty() && !parseIpv6Segment(rightStr, true, right)) {
      return null;
    }
    return (left.size() + right.size() < 8) ? toHextetArray(left, right) : null;
  }

  private static boolean parseIpv6Segment(String segment, boolean allowIpv4Tail, List<Integer> out) {
    String[] parts = segment.split(":", -1);
    for (int i = 0; i < parts.length; i++) {
      String part = parts[i];
      if (part.isEmpty()) {
        return false;
      }
      if (part.indexOf('.') >= 0) {
        if (!allowIpv4Tail || i != parts.length - 1 || !appendIpv4AsHextets(part, out)) {
          return false;
        }
        continue;
      }
      int value = parseHexGroup(part);
      if (value < 0) {
        return false;
      }
      out.add(value);
    }
    return true;
  }

  private static int parseHexGroup(String part) {
    if (part.length() > 4) {
      return -1;
    }
    int value = 0;
    for (int i = 0; i < part.length(); i++) {
      int digit = Character.digit(part.charAt(i), 16);
      if (digit < 0) {
        return -1;
      }
      value = (value << 4) | digit;
    }
    return value;
  }

  private static boolean appendIpv4AsHextets(String ipv4, List<Integer> out) {
    if (!isIpv4Literal(ipv4)) {
      return false;
    }
    String[] octets = ipv4.split("\\.", -1);
    int b0 = Integer.parseInt(octets[0]);
    int b1 = Integer.parseInt(octets[1]);
    int b2 = Integer.parseInt(octets[2]);
    int b3 = Integer.parseInt(octets[3]);
    out.add((b0 << 8) | b1);
    out.add((b2 << 8) | b3);
    return true;
  }

  private static int[] toHextetArray(List<Integer> left, List<Integer> right) {
    int[] groups = new int[8];
    for (int i = 0; i < left.size(); i++) {
      groups[i] = left.get(i);
    }
    int rightStart = 8 - right.size();
    for (int i = 0; i < right.size(); i++) {
      groups[rightStart + i] = right.get(i);
    }
    return groups;
  }

  private static String formatRfc5952(int[] groups) {
    if (groups[0] == 0
        && groups[1] == 0
        && groups[2] == 0
        && groups[3] == 0
        && groups[4] == 0
        && groups[5] == 0xffff) {
      return ((groups[6] >> 8) & 0xff)
          + "."
          + (groups[6] & 0xff)
          + "."
          + ((groups[7] >> 8) & 0xff)
          + "."
          + (groups[7] & 0xff);
    }
    int bestStart = -1;
    int bestLen = 0;
    int curStart = -1;
    int curLen = 0;
    for (int i = 0; i < 8; i++) {
      if (groups[i] == 0) {
        if (curStart < 0) {
          curStart = i;
        }
        curLen++;
        if (curLen > bestLen) {
          bestStart = curStart;
          bestLen = curLen;
        }
      } else {
        curStart = -1;
        curLen = 0;
      }
    }
    if (bestLen < 2) {
      bestStart = -1;
    }
    StringBuilder sb = new StringBuilder(39);
    for (int i = 0; i < 8; ) {
      if (i == bestStart) {
        sb.append("::");
        i += bestLen;
        continue;
      }
      if (sb.length() > 0 && sb.charAt(sb.length() - 1) != ':') {
        sb.append(':');
      }
      sb.append(Integer.toHexString(groups[i]));
      i++;
    }
    return sb.toString();
  }

  private static String alternateIpForm(String normalizedIp) {
    if (isIpv4Literal(normalizedIp)) {
      return "::ffff:" + normalizedIp;
    }
    if (normalizedIp.indexOf(':') >= 0) {
      int[] groups = parseIpv6Literal(normalizedIp);
      if (groups != null) {
        return formatExpandedIpv6(groups);
      }
    }
    return normalizedIp;
  }

  private static boolean isIpv4MappedIpv6(int[] groups) {
    return groups[0] == 0
        && groups[1] == 0
        && groups[2] == 0
        && groups[3] == 0
        && groups[4] == 0
        && groups[5] == 0xffff;
  }

  private static String formatMappedIpv4(int[] groups) {
    return (groups[6] >>> 8)
        + "."
        + (groups[6] & 0xff)
        + "."
        + (groups[7] >>> 8)
        + "."
        + (groups[7] & 0xff);
  }

  private static String formatExpandedIpv6(int[] groups) {
    StringBuilder out = new StringBuilder(39);
    for (int i = 0; i < 8; i++) {
      if (i > 0) {
        out.append(':');
      }
      out.append(Integer.toHexString(groups[i]));
    }
    return out.toString();
  }

  private static String formatCompressedIpv6(int[] groups) {
    int bestStart = -1;
    int bestLen = 0;
    int runStart = -1;
    for (int i = 0; i <= 8; i++) {
      if (i < 8 && groups[i] == 0) {
        if (runStart < 0) {
          runStart = i;
        }
      } else if (runStart >= 0) {
        int runLen = i - runStart;
        if (runLen >= 2 && runLen > bestLen) {
          bestStart = runStart;
          bestLen = runLen;
        }
        runStart = -1;
      }
    }
    StringBuilder out = new StringBuilder(39);
    for (int i = 0; i < 8; i++) {
      if (i == bestStart) {
        out.append("::");
        i += bestLen - 1;
        continue;
      }
      if (i > 0 && i != bestStart + bestLen) {
        out.append(':');
      }
      out.append(Integer.toHexString(groups[i]));
    }
    return out.toString();
  }

  private static int[] parseIpv6Literal(String text) {
    int doubleColon = text.indexOf("::");
    if (doubleColon >= 0 && text.indexOf("::", doubleColon + 2) >= 0) {
      return null;
    }
    int[] groups = new int[8];
    if (doubleColon < 0) {
      return parseIpv6Part(text, groups, true) == 8 ? groups : null;
    }
    String left = text.substring(0, doubleColon);
    String right = text.substring(doubleColon + 2);
    int leftCount = left.isEmpty() ? 0 : parseIpv6Part(left, groups, false);
    if (leftCount < 0) {
      return null;
    }
    int[] rightGroups = new int[8];
    int rightCount = right.isEmpty() ? 0 : parseIpv6Part(right, rightGroups, true);
    if (rightCount < 0 || leftCount + rightCount >= 8) {
      return null;
    }
    System.arraycopy(rightGroups, 0, groups, 8 - rightCount, rightCount);
    return groups;
  }

  private static int parseIpv6Part(String part, int[] dest, boolean allowIpv4Tail) {
    if (part.isEmpty() || part.charAt(0) == ':' || part.charAt(part.length() - 1) == ':') {
      return -1;
    }
    int count = 0;
    int start = 0;
    for (int i = 0; i <= part.length(); i++) {
      if (i != part.length() && part.charAt(i) != ':') {
        continue;
      }
      if (i == start) {
        return -1;
      }
      boolean isLast = i == part.length();
      if (part.indexOf('.', start) >= 0 && part.indexOf('.', start) < i) {
        if (!allowIpv4Tail || !isLast || count > 6) {
          return -1;
        }
        int[] octets = parseIpv4Octets(part, start, i);
        if (octets == null) {
          return -1;
        }
        dest[count++] = (octets[0] << 8) | octets[1];
        dest[count++] = (octets[2] << 8) | octets[3];
      } else {
        if (count >= 8) {
          return -1;
        }
        int hextet = parseHexHextet(part, start, i);
        if (hextet < 0) {
          return -1;
        }
        dest[count++] = hextet;
      }
      start = i + 1;
    }
    return count;
  }

  private static int parseHexHextet(String text, int start, int end) {
    int len = end - start;
    if (len < 1 || len > 4) {
      return -1;
    }
    int value = 0;
    for (int i = start; i < end; i++) {
      int digit = Character.digit(text.charAt(i), 16);
      if (digit < 0) {
        return -1;
      }
      value = (value << 4) | digit;
    }
    return value;
  }

  private static int[] parseIpv4Octets(String text, int start, int end) {
    int[] octets = new int[4];
    int parts = 0;
    int segStart = start;
    for (int i = start; i <= end; i++) {
      if (i != end && text.charAt(i) != '.') {
        continue;
      }
      int octet = parseIpv4Octet(text, segStart, i);
      if (octet < 0 || parts >= 4) {
        return null;
      }
      octets[parts++] = octet;
      segStart = i + 1;
    }
    return parts == 4 ? octets : null;
  }

  private static int parseIpv4Octet(String text, int start, int end) {
    int len = end - start;
    if (len < 1 || len > 3) {
      return -1;
    }
    int value = 0;
    for (int i = start; i < end; i++) {
      char ch = text.charAt(i);
      if (ch < '0' || ch > '9') {
        return -1;
      }
      value = value * 10 + (ch - '0');
    }
    return value <= 255 ? value : -1;
  }

  private static boolean isIpv4Literal(String text) {
    return text != null && !text.isEmpty() && parseIpv4Octets(text, 0, text.length()) != null;
  }

  public static boolean isBanned(Database db, String account, long characterId, String ip) {
    return activeBan(db, account, characterId, ip) != null;
  }

  public static List<Map<String, Object>> list(Connection connection, boolean activeOnly)
      throws SQLException {
    if (scalar(connection, TABLE_PRESENCE_SQL) == 0) {
      return List.of();
    }
    long t = now();
    if (activeOnly) {
      return rows(
          connection,
          "SELECT id,created_at,expires_at,target_type,target_value,reason,actor,active "
              + "FROM p9_fairplay_bans WHERE active=1 AND (expires_at=0 OR expires_at>?) "
              + "ORDER BY id DESC LIMIT 200",
          t);
    }
    return rows(
        connection,
        "SELECT id,created_at,expires_at,target_type,target_value,reason,actor,active,"
            + "unbanned_at,unbanned_by FROM p9_fairplay_bans ORDER BY id DESC LIMIT 200");
  }

  public static int kickMatching(SessionManager sessions, String targetType, String targetValue) {
    if (sessions == null || targetType == null || targetValue == null) {
      return 0;
    }

    String type = targetType.trim().toUpperCase(Locale.ROOT);
    String val = "IP".equals(type) ? normalizeIp(targetValue) : targetValue.trim();
    if (val.isEmpty()) {
      return 0;
    }
    long targetNumericId = parsePositiveLong(val);
    if ("CHARACTER".equals(type) && targetNumericId <= 0L) {
      return 0;
    }
    int kicked = 0;
    for (Session clientSession : sessions.all()) {
      if (clientSession == null) {
        continue;
      }
      boolean match =
          switch (type) {
            case "ACCOUNT" ->
                val.equalsIgnoreCase(Objects.toString(clientSession.account(), ""))
                    || (targetNumericId > 0L && clientSession.accountId() == targetNumericId);
            case "CHARACTER" -> clientSession.characterId() == targetNumericId;
            case "IP" -> matchesSessionIp(clientSession, val);
            default -> false;
          };
      if (match) {
        clientSession.revoke();
        if (clientSession.channel() != null) {
          clientSession.channel().close();
        }
        kicked++;
      }
    }
    return kicked;
  }

  private static boolean matchesSessionIp(Session clientSession, String normalizedTargetIp) {
    if (clientSession.channel() == null
        || !(clientSession.channel().remoteAddress() instanceof InetSocketAddress isa)) {
      return false;
    }
    String rawIp = isa.getAddress() != null ? isa.getAddress().getHostAddress() : isa.getHostString();
    return normalizedTargetIp.equals(normalizeIp(rawIp));
  }

  /**
   * Records evidence to the append-only journal and, when enforcement is enabled, disconnects
   * quarantined/suspended actors and persists a timed/permanent ban.
   */
  public static long enforceDecision(
      Database db,
      SessionManager sessions,
      FairPlayEnforcementEngine.Decision decision,
      String account,
      String ip,
      boolean enforceActive)
      throws Exception {
    if (decision == null || decision.signal().allowedEvent()) {
      return 0;
    }

    Objects.requireNonNull(db, "db");
    boolean shouldBan =
        enforceActive
            && (decision.grade() == FairPlayEnforcementEngine.Grade.QUARANTINE
                || decision.grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND);
    String targetType = (account != null && !account.isBlank()) ? "ACCOUNT" : "CHARACTER";
    String targetVal =
        (account != null && !account.isBlank())
            ? account.trim()
            : Long.toString(decision.owner());
    long banId = 0;
    String canonicalTargetVal = targetVal;
    String normalizedIp = normalizeIp(ip);
    synchronized (writeLock(db)) {
      initOnce(db);
      try (var connection = db.open();
          var txn = WriteTxn.withFiveSecondWait(connection)) {
        if (shouldBan) {
          canonicalTargetVal = canonicalizeTargetValue(connection, targetType, targetVal);
          long duration =
              decision.grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND ? 0L : 1800L;
          String reason =
              "fairplay:"
                  + decision.signal().kind().name()
                  + " score="
                  + String.format(Locale.ROOT, "%.1f", decision.score())
                  + (normalizedIp.isEmpty() ? "" : " ip=" + normalizedIp);
          banId =
              banInTxn(
                  connection, targetType, canonicalTargetVal, duration, reason, "fairplay-engine");
        }
        FairPlayEnforcementEngine.journalInTxn(connection, decision, account, normalizedIp, banId);
        txn.commit();
      }
    }

    SessionObservations.add(db, decision);
    if (shouldBan) {
      notifyAccountBanned(targetType, canonicalTargetVal);
      bumpBanEpoch(db);
      Set<SessionManager> targets = new LinkedHashSet<>(boundSessions(db));
      if (sessions != null) {
        targets.add(sessions);
      }
      for (SessionManager activeSessions : targets) {
        kickMatching(activeSessions, targetType, canonicalTargetVal);
        if (decision.owner() > 0 && "ACCOUNT".equals(targetType)) {
          kickMatching(activeSessions, "CHARACTER", Long.toString(decision.owner()));
        }
      }
    }
    return banId;
  }
}
