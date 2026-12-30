// 【模块职责】在现有管理存储中明确分离脱机只读审计观察。
// 【上游入口与下游输出】observeOnly 使用调用方只读快照和 ReviewFamily.Report，仅返回现有记录数与报告。
// 【线程模型与不变量】该观察方法不做迁移、账号查找、写日志或执行处分。
// 【安全修改指南（供人类与轻量 AI 阅读）】改脱机观察需保留 SELECT 及空表边界，禁止接入处分调用。

package org.jfzr.fairplay;

import static org.jfzr.admin.AdminSupport.*;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.sql.*;
import java.util.*;
import org.jfzr.admin.GmEnforcementGuards;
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

  private static void initOnce(Database db) throws SQLException {
    synchronized (INIT_LOCK) {
      if (INITIALIZED.contains(db)) {
        return;
      }
      try (var connection = db.open()) {
        ensureSchema(connection);
      }
      INITIALIZED.add(db);
      TABLE_PRESENT.add(db);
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
    List<Map<String, Object>> activeRows = findUnexpiredActiveRows(connection, type, val, at);
    if (!activeRows.isEmpty()) {
      return mergeActiveBan(connection, activeRows, type, val, at, expires, why, who);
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

  private static List<Map<String, Object>> findUnexpiredActiveRows(
      Connection connection, String type, String val, long at) throws SQLException {
    if ("ACCOUNT".equals(type)) {
      return rows(
          connection,
          "SELECT id,expires_at,actor FROM p9_fairplay_bans "
              + "WHERE active=1 AND target_type='ACCOUNT' AND LOWER(target_value)=? "
              + "AND (expires_at=0 OR expires_at>?) ORDER BY id DESC",
          val,
          at);
    }
    if ("IP".equals(type)) {
      String altIp = alternateIpCandidate(val);
      return rows(
          connection,
          "SELECT id,expires_at,actor FROM p9_fairplay_bans "
              + "WHERE active=1 AND target_type='IP' "
              + "AND (LOWER(target_value)=? OR LOWER(target_value)=?) "
              + "AND (expires_at=0 OR expires_at>?) ORDER BY id DESC",
          val,
          altIp,
          at);
    }
    return rows(
        connection,
        "SELECT id,expires_at,actor FROM p9_fairplay_bans "
            + "WHERE active=1 AND target_type='CHARACTER' AND target_value=? "
            + "AND (expires_at=0 OR expires_at>?) ORDER BY id DESC",
        val,
        at);
  }

  private static long mergeActiveBan(
      Connection connection,
      List<Map<String, Object>> activeRows,
      String type,
      String val,
      long at,
      long newExpires,
      String why,
      String newActor)
      throws SQLException {
    long existingId = ((Number) activeRows.getFirst().get("id")).longValue();
    long mergedExpires = newExpires;
    String mergedActor = newActor;
    boolean newActorProtected = isProtectedBanActor(newActor);
    for (var row : activeRows) {
      long rowExpires = ((Number) row.get("expires_at")).longValue();
      mergedExpires = mergeExpiry(mergedExpires, rowExpires);
      if (!newActorProtected && !isProtectedBanActor(mergedActor)) {
        String rowActor = row.get("actor") == null ? "" : String.valueOf(row.get("actor")).trim();
        if (isProtectedBanActor(rowActor)) {
          mergedActor = rowActor;
        }
      }
    }
    update(
        connection,
        "UPDATE p9_fairplay_bans SET created_at=?,expires_at=?,target_value=?,reason=?,actor=? "
            + "WHERE id=?",
        at,
        mergedExpires,
        val,
        why,
        mergedActor,
        existingId);
    deactivateOtherActiveRows(connection, type, val, existingId, null, null);
    return existingId;
  }

  private static long mergeExpiry(long a, long b) {
    if (a == 0L || b == 0L) {
      return 0L;
    }
    return Math.max(a, b);
  }

  private static boolean isProtectedBanActor(String actor) {
    if (actor == null || actor.isBlank()) {
      return false;
    }
    String who = actor.trim();
    return "fairplay-engine".equalsIgnoreCase(who)
        || "system".equalsIgnoreCase(who)
        || "admin".equalsIgnoreCase(who);
  }

  private static void deactivateOtherActiveRows(
      Connection connection,
      String type,
      String val,
      long excludeId,
      Long unbannedAt,
      String unbannedBy)
      throws SQLException {
    String setClause =
        unbannedAt == null
            ? "UPDATE p9_fairplay_bans SET active=0 WHERE active=1 AND id<>? AND target_type=?"
            : "UPDATE p9_fairplay_bans SET active=0,unbanned_at=?,unbanned_by=? "
                + "WHERE active=1 AND id<>? AND target_type=?";
    if ("ACCOUNT".equals(type)) {
      String lower = val.trim().toLowerCase(Locale.ROOT);
      if (unbannedAt == null) {
        update(connection, setClause + " AND LOWER(target_value)=?", excludeId, type, lower);
      } else {
        update(
            connection,
            setClause + " AND LOWER(target_value)=?",
            unbannedAt,
            unbannedBy,
            excludeId,
            type,
            lower);
      }
      return;
    }
    if ("IP".equals(type)) {
      String norm = normalizeIp(val);
      String alt = alternateIpCandidate(norm);
      if (unbannedAt == null) {
        update(
            connection,
            setClause + " AND (LOWER(target_value)=? OR LOWER(target_value)=?)",
            excludeId,
            type,
            norm,
            alt);
      } else {
        update(
            connection,
            setClause + " AND (LOWER(target_value)=? OR LOWER(target_value)=?)",
            unbannedAt,
            unbannedBy,
            excludeId,
            type,
            norm,
            alt);
      }
      return;
    }
    if (unbannedAt == null) {
      update(connection, setClause + " AND target_value=?", excludeId, type, val.trim());
    } else {
      update(
          connection,
          setClause + " AND target_value=?",
          unbannedAt,
          unbannedBy,
          excludeId,
          type,
          val.trim());
    }
  }

  public record BanTarget(String targetType, String targetValue, String linkedAccount) {}

  public static BanTarget readActiveBanTarget(Connection connection, long banId)
      throws SQLException {
    ensureSchema(connection);
    var found =
        rows(
            connection,
            "SELECT target_type,target_value,active FROM p9_fairplay_bans WHERE id=?",
            banId);
    if (found.isEmpty()) {
      return null;
    }
    var row = found.getFirst();
    if (((Number) row.get("active")).intValue() != 1) {
      return null;
    }
    String targetType = String.valueOf(row.get("target_type")).trim().toUpperCase(Locale.ROOT);
    String targetValue = String.valueOf(row.get("target_value")).trim();
    String linkedAccount =
        "CHARACTER".equals(targetType) ? lookupCharacterAccount(connection, targetValue) : null;
    return new BanTarget(targetType, targetValue, linkedAccount);
  }

  public static List<String> activeActorsForTarget(
      Connection connection, String targetType, String targetValue) throws SQLException {
    if (targetType == null || targetValue == null || targetValue.isBlank()) {
      return List.of();
    }
    String type = targetType.trim().toUpperCase(Locale.ROOT);
    List<Map<String, Object>> found;
    if ("ACCOUNT".equals(type)) {
      found =
          rows(
              connection,
              "SELECT actor FROM p9_fairplay_bans "
                  + "WHERE active=1 AND target_type='ACCOUNT' AND LOWER(target_value)=? ORDER BY id DESC",
              targetValue.trim().toLowerCase(Locale.ROOT));
    } else if ("IP".equals(type)) {
      String norm = normalizeIp(targetValue);
      String alt = alternateIpCandidate(norm);
      found =
          rows(
              connection,
              "SELECT actor FROM p9_fairplay_bans "
                  + "WHERE active=1 AND target_type='IP' "
                  + "AND (LOWER(target_value)=? OR LOWER(target_value)=?) ORDER BY id DESC",
              norm,
              alt);
    } else {
      found =
          rows(
              connection,
              "SELECT actor FROM p9_fairplay_bans "
                  + "WHERE active=1 AND target_type=? AND target_value=? ORDER BY id DESC",
              type,
              targetValue.trim());
    }
    List<String> actors = new ArrayList<>(found.size());
    for (var row : found) {
      actors.add(row.get("actor") == null ? "" : String.valueOf(row.get("actor")).trim());
    }
    return actors;
  }

  public static void resetRiskForTarget(Database db, BanTarget target) {
    if (db == null || target == null) {
      return;
    }
    if ("ACCOUNT".equals(target.targetType())) {
      FairPlayRiskRegistry.reset(db, target.targetValue(), 0L);
      return;
    }
    if ("CHARACTER".equals(target.targetType())) {
      long charId = parsePositiveLong(target.targetValue());
      if (charId > 0) {
        FairPlayRiskRegistry.reset(db, null, charId);
      }
      if (target.linkedAccount() != null && !target.linkedAccount().isBlank()) {
        FairPlayRiskRegistry.reset(db, target.linkedAccount(), 0L);
      }
    }
  }

  private static String lookupCharacterAccount(Connection connection, String targetValue)
      throws SQLException {
    long charId = parsePositiveLong(targetValue);
    if (charId <= 0) {
      return null;
    }
    long tables =
        scalar(
            connection,
            "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name IN ('game_character','account')");
    if (tables < 2) {
      return null;
    }
    var found =
        rows(
            connection,
            "SELECT a.login FROM game_character gc JOIN account a ON a.id = gc.account_id "
                + "WHERE gc.id = ? LIMIT 1",
            charId);
    if (found.isEmpty() || found.getFirst().get("login") == null) {
      return null;
    }
    return String.valueOf(found.getFirst().get("login")).trim();
  }

  private static long parsePositiveLong(String raw) {
    if (raw == null || raw.isBlank()) {
      return 0L;
    }
    try {
      long parsed = Long.parseLong(raw.trim());
      return parsed > 0 ? parsed : 0L;
    } catch (NumberFormatException ex) {
      return 0L;
    }
  }

  public static boolean unban(Connection connection, long banId, String actor) throws SQLException {
    ensureSchema(connection);
    var found =
        rows(
            connection,
            "SELECT target_type,target_value,active FROM p9_fairplay_bans WHERE id=?",
            banId);
    if (found.isEmpty()) {
      return false;
    }
    var row = found.getFirst();
    if (((Number) row.get("active")).intValue() != 1) {
      return false;
    }
    String who = (actor == null || actor.isBlank()) ? "system" : actor.trim();
    long at = now();
    int updated =
        update(
            connection,
            "UPDATE p9_fairplay_bans SET active=0,unbanned_at=?,unbanned_by=? WHERE id=? AND active=1",
            at,
            who,
            banId);
    if (updated != 1) {
      return false;
    }
    String targetType = String.valueOf(row.get("target_type")).trim().toUpperCase(Locale.ROOT);
    String targetValue = String.valueOf(row.get("target_value")).trim();
    deactivateOtherActiveRows(connection, targetType, targetValue, banId, at, who);
    return true;
  }

  public static boolean unban(Database db, Connection connection, long banId, String actor)
      throws SQLException {
    ensureSchema(connection);
    BanTarget target = readActiveBanTarget(connection, banId);
    if (target == null) {
      return false;
    }
    boolean ok = unban(connection, banId, actor);
    if (ok) {
      resetRiskForTarget(db, target);
    }
    return ok;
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
      String alternateIp = alternateIpCandidate(normalizedIp);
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

  private static String alternateIpCandidate(String normalizedIp) {
    if (isIpv4Literal(normalizedIp)) {
      return "::ffff:" + normalizedIp;
    }
    InetAddress parsed = GmEnforcementGuards.parseIpLiteral(normalizedIp);
    if (parsed != null && parsed.getAddress().length == 16) {
      return parsed.getHostAddress().toLowerCase(Locale.ROOT);
    }
    return normalizedIp;
  }

  static String normalizeIp(String raw) {
    if (raw == null) {
      return "";
    }
    InetAddress parsed = GmEnforcementGuards.parseIpLiteral(raw);
    if (parsed != null) {
      byte[] bytes = parsed.getAddress();
      if (bytes.length == 4) {
        return (bytes[0] & 0xFF)
            + "."
            + (bytes[1] & 0xFF)
            + "."
            + (bytes[2] & 0xFF)
            + "."
            + (bytes[3] & 0xFF);
      }
      if (bytes.length == 16) {
        return formatIpv6Rfc5952(bytes);
      }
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
    return text.toLowerCase(Locale.ROOT);
  }

  private static String formatIpv6Rfc5952(byte[] bytes) {
    int[] groups = new int[8];
    for (int i = 0; i < 8; i++) {
      groups[i] = ((bytes[i * 2] & 0xFF) << 8) | (bytes[i * 2 + 1] & 0xFF);
    }
    int bestStart = -1;
    int bestLen = 0;
    int curStart = -1;
    int curLen = 0;
    for (int i = 0; i < 8; i++) {
      if (groups[i] == 0) {
        if (curStart < 0) {
          curStart = i;
          curLen = 1;
        } else {
          curLen++;
        }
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
      bestLen = 0;
    }
    StringBuilder out = new StringBuilder(39);
    for (int i = 0; i < 8; ) {
      if (i == bestStart) {
        out.append("::");
        i += bestLen;
        continue;
      }
      if (out.length() > 0 && out.charAt(out.length() - 1) != ':') {
        out.append(':');
      }
      out.append(Integer.toHexString(groups[i]));
      i++;
    }
    return out.toString();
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
      try (var connection = db.open();
          var txn = WriteTxn.withFiveSecondWait(connection)) {
        FairPlayEnforcementEngine.journalInTxn(connection, decision);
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
        txn.commit();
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
