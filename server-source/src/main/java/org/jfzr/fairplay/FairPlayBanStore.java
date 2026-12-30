// 【模块职责】在现有管理存储中明确分离脱机只读审计观察。
// 【上游入口与下游输出】observeOnly 使用调用方只读快照和 ReviewFamily.Report，仅返回现有记录数与报告。
// 【线程模型与不变量】该观察方法不做迁移、账号查找、写日志或执行处分。
// 【安全修改指南（供人类与轻量 AI 阅读）】改脱机观察需保留 SELECT 及空表边界，禁止接入处分调用。

package org.jfzr.fairplay;

import static org.jfzr.admin.AdminSupport.*;
import java.net.InetSocketAddress;
import java.sql.*;
import java.util.*;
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
  private static final String FAIL_CLOSED_PROP = "jfzr.p9.banCheckFailClosed";
  private static final Map<String, Object> STORE_UNAVAILABLE_BAN =
      Map.of(
          "id", -1L,
          "target_type", "SYSTEM",
          "target_value", "",
          "reason", "fairplay_store_unavailable",
          "expires_at", 0L,
          "actor", "system");
  private static final Object INIT_LOCK = new Object();
  private static final Set<Database> INITIALIZED = Collections.newSetFromMap(new WeakHashMap<>());
  private static final Set<Database> TABLE_PRESENT = Collections.newSetFromMap(new WeakHashMap<>());
  private static final Map<Database, Object> WRITE_LOCKS =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final Map<Database, SessionManager> SESSIONS =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final Map<Database, Boolean> JOURNAL_INTEGRITY =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final Map<Database, FairPlayEnforcementEngine.JournalHead> HEAD_ANCHORS =
      Collections.synchronizedMap(new WeakHashMap<>());

  private FairPlayBanStore() {}

  private static Object writeLock(Database db) {
    return WRITE_LOCKS.computeIfAbsent(db, unused -> new Object());
  }

  public static void bindSessions(Database db, SessionManager sessions) {
    if (db == null) {
      return;
    }
    if (sessions == null) {
      SESSIONS.remove(db);
    } else {
      SESSIONS.put(db, sessions);
    }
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

  public static boolean journalIntegrityOk(Database db) {
    return db == null || !Boolean.FALSE.equals(JOURNAL_INTEGRITY.get(db));
  }

  public static boolean verifyJournalIntegrity(Database db) throws SQLException {
    if (db == null) {
      return true;
    }
    synchronized (writeLock(db)) {
      initOnce(db);
      try (var connection = db.open()) {
        verifyJournalInConn(db, connection, false);
      }
      return journalIntegrityOk(db);
    }
  }

  private static void initOnce(Database db) throws SQLException {
    synchronized (INIT_LOCK) {
      if (INITIALIZED.contains(db)) {
        return;
      }
      try (var connection = db.open()) {
        ensureSchema(connection);
        verifyJournalInConn(db, connection, true);
      }
      INITIALIZED.add(db);
      TABLE_PRESENT.add(db);
    }
  }

  private static void verifyJournalInConn(Database db, Connection connection, boolean startup) {
    try {
      if (!startup) {
        verifyAnchorInTxn(db, connection);
      }
      boolean intact = FairPlayEnforcementEngine.verifyJournal(connection);
      if (startup) {
        JOURNAL_INTEGRITY.put(db, intact);
        var head = FairPlayEnforcementEngine.readHead(connection);
        if (head != null) {
          HEAD_ANCHORS.put(db, head);
        }
      } else if (!intact) {
        JOURNAL_INTEGRITY.put(db, Boolean.FALSE);
      }
      if (!intact) {
        log.error("[FairPlay] evidence journal verification FAILED startup={}", startup);
      }
    } catch (Exception failure) {
      JOURNAL_INTEGRITY.put(db, Boolean.FALSE);
      log.error("[FairPlay] evidence journal verification error startup={}", startup, failure);
    }
  }

  private static void verifyAnchorInTxn(Database db, Connection connection) throws SQLException {
    var anchor = HEAD_ANCHORS.get(db);
    if (anchor == null) {
      return;
    }
    var dbHead = FairPlayEnforcementEngine.readHead(connection);
    if (!anchor.isConsistentWith(dbHead)) {
      JOURNAL_INTEGRITY.put(db, Boolean.FALSE);
      log.error(
          "[FairPlay] evidence journal tail truncation/rollback anchorId={} dbHeadId={}",
          anchor.id(),
          dbHead == null ? 0L : dbHead.id());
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

  public static long ban(
      Connection connection,
      String targetType,
      String targetValue,
      long durationSeconds,
      String reason,
      String actor)
      throws SQLException {
    ensureSchema(connection);
    return banInTxn(connection, targetType, targetValue, durationSeconds, reason, actor);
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
    String val = targetValue == null ? "" : targetValue.trim();
    if ("ACCOUNT".equals(type)) {
      val = val.toLowerCase(Locale.ROOT);
    } else if ("IP".equals(type)) {
      val = normalizeIp(val);
    }
    check(!val.isEmpty() && val.length() <= 128, "ban_target_value");
    check(durationSeconds >= 0 && durationSeconds <= 315_360_000L, "ban_duration");
    String why = (reason == null || reason.isBlank()) ? "gm_action" : reason.trim();
    if (why.length() > 200) {
      why = why.substring(0, 200);
    }

    String who = (actor == null || actor.isBlank()) ? "system" : actor.trim();
    long at = now();
    long expires = durationSeconds == 0 ? 0L : at + durationSeconds;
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

  public static boolean unban(Connection connection, long banId, String actor) throws SQLException {
    ensureSchema(connection);
    String who = (actor == null || actor.isBlank()) ? "system" : actor.trim();
    return update(
            connection,
            "UPDATE p9_fairplay_bans SET active=0,unbanned_at=?,unbanned_by=? WHERE id=? AND active=1",
            now(),
            who,
            banId)
        == 1;
  }

  public static Map<String, Object> activeBan(
      Database db, String account, long characterId, String ip) {
    if (db == null) {
      return null;
    }

    try (var connection = db.open()) {
      if (!hasBanTable(db, connection)) {
        return null;
      }
      return queryActiveBan(connection, account, characterId, ip, now());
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

  private static Map<String, Object> queryActiveBan(
      Connection connection, String account, long characterId, String ip, long now)
      throws SQLException {
    if (account != null && !account.isBlank()) {
      var hit =
          rows(
              connection,
              "SELECT id,target_type,target_value,reason,expires_at,actor FROM p9_fairplay_bans "
                  + "WHERE active=1 AND target_type='ACCOUNT' AND LOWER(target_value)=? "
                  + "AND (expires_at=0 OR expires_at>?) ORDER BY id DESC LIMIT 1",
              account.trim().toLowerCase(Locale.ROOT),
              now);
      if (!hit.isEmpty()) {
        return hit.getFirst();
      }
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
      String mappedIp = isIpv4Literal(normalizedIp) ? "::ffff:" + normalizedIp : normalizedIp;
      var hit =
          rows(
              connection,
              "SELECT id,target_type,target_value,reason,expires_at,actor FROM p9_fairplay_bans "
                  + "WHERE active=1 AND target_type='IP' "
                  + "AND (LOWER(target_value)=? OR LOWER(target_value)=?) "
                  + "AND (expires_at=0 OR expires_at>?) ORDER BY id DESC LIMIT 1",
              normalizedIp,
              mappedIp,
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
    if (lower.startsWith("::ffff:")) {
      String suffix = lower.substring(7);
      if (isIpv4Literal(suffix)) {
        return suffix;
      }
    }
    return lower;
  }

  private static boolean isIpv4Literal(String text) {
    if (text == null || text.isEmpty()) {
      return false;
    }
    int parts = 0;
    int start = 0;
    for (int i = 0; i <= text.length(); i++) {
      if (i == text.length() || text.charAt(i) == '.') {
        if (!isValidIpv4Octet(text, start, i)) {
          return false;
        }
        parts++;
        start = i + 1;
      }
    }
    return parts == 4;
  }

  private static boolean isValidIpv4Octet(String text, int start, int end) {
    int len = end - start;
    if (len < 1 || len > 3) {
      return false;
    }
    int value = 0;
    for (int i = start; i < end; i++) {
      char ch = text.charAt(i);
      if (ch < '0' || ch > '9') {
        return false;
      }
      value = value * 10 + (ch - '0');
    }
    return value <= 255;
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
    int kicked = 0;
    for (Session clientSession : sessions.all()) {
      boolean match =
          switch (type) {
            case "ACCOUNT" -> val.equalsIgnoreCase(Objects.toString(clientSession.account(), ""));
            case "CHARACTER" -> Long.toString(clientSession.characterId()).equals(val);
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
    synchronized (writeLock(db)) {
      initOnce(db);
      FairPlayEnforcementEngine.JournalHead committedHead;
      try (var connection = db.open();
          var txn = WriteTxn.withFiveSecondWait(connection)) {
        verifyAnchorInTxn(db, connection);
        if (shouldBan) {
          long duration =
              decision.grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND ? 0L : 1800L;
          String reason =
              "fairplay:"
                  + decision.signal().kind().name()
                  + " score="
                  + String.format(Locale.ROOT, "%.1f", decision.score());
          banId = banInTxn(connection, targetType, targetVal, duration, reason, "fairplay-engine");
        }
        var context =
            new FairPlayEnforcementEngine.EvidenceContext(
                account, normalizeIp(ip), banId, System.currentTimeMillis());
        committedHead = FairPlayEnforcementEngine.journalInTxn(connection, decision, context);
        txn.commit();
      }
      if (committedHead != null) {
        HEAD_ANCHORS.put(db, committedHead);
      }
    }

    SessionObservations.add(db, decision);
    if (shouldBan) {
      SessionManager activeSessions = sessions != null ? sessions : SESSIONS.get(db);
      kickMatching(activeSessions, targetType, targetVal);
      if (decision.owner() > 0 && "ACCOUNT".equals(targetType)) {
        kickMatching(activeSessions, "CHARACTER", Long.toString(decision.owner()));
      }
    }
    return banId;
  }
}
