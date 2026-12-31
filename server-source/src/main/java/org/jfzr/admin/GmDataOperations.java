// 【模块职责】管理自有 SQLite 准备、只读视图、备份及历史结果。
// 【上游入口与下游输出】管理路由在权限校验后调用，数据返回原有查询页。
// 【线程模型与不变量】遵循既有 SQLite 批写与结果读取边界。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对独立快照和事务结果；勿引入额外管理端点。
// Owned SQLite setup, read models, ordinary backup and stored result data. No external entry point is added.
package org.jfzr.admin;

import static org.jfzr.admin.AdminSupport.*;
import java.sql.*;
import java.util.*;
import org.jfzr.data.SaveGuardianService;
import org.jfzr.fairplay.FairPlayBanStore;

final class GmDataOperations {
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(GmDataOperations.class);
  private final GmOperationServices services;
  private final Object backupMutex = new Object();

  GmDataOperations(GmOperationServices services) { this.services = services; }

  record LoadedConfig(
      Map<String, Double> snapshot, int loadedCount, int ignoredUnknown, int rejectedBounds) {}

  static LoadedConfig loadConfigSnapshot(Connection connection) throws SQLException {
    Map<String, Double> candidate = new LinkedHashMap<>(ServerTuning.DEFAULT);
    int loadedCount = 0;
    int ignoredUnknown = 0;
    int rejectedBounds = 0;
    for (var row : rows(connection, "SELECT key,value FROM p9_server_live_config")) {
      String key = String.valueOf(row.get("key"));
      if (!ServerTuning.DEFAULT.containsKey(key)) {
        ignoredUnknown++;
        continue;
      }
      if (!(row.get("value") instanceof Number number)) {
        throw new SQLException("Persisted server setting must be numeric: " + key);
      }
      double value = number.doubleValue();
      if (!isValidSingleSetting(key, value)) {
        rejectedBounds++;
        continue;
      }
      candidate.put(key, value);
      loadedCount++;
    }
    ServerTuning.validateSnapshot(candidate);
    return new LoadedConfig(Map.copyOf(candidate), loadedCount, ignoredUnknown, rejectedBounds);
  }

  private static boolean isValidSingleSetting(String key, double value) {
    try {
      ServerTuning.validateSingleValue(key, value);
      return true;
    } catch (IllegalArgumentException invalidValue) {
      return false;
    }
  }

  private record StartupState(Map<String, Double> snapshot, Map<Long, Long> activeMutes) {}

  void initSchemaAndLoadRates() throws Exception {
    services.sql().write(
        true,
        connection -> {
          ensureSchema(connection);
          FairPlayBanStore.ensureSchema(connection);
          Map<String, Double> snapshot = loadStartupSnapshot(connection);
          Map<Long, Long> activeMutes = loadActiveMutes(connection);
          return new StartupState(snapshot, activeMutes);
        },
        state -> {
          if (state.snapshot() != null) {
            services.tuning().replaceSnapshot(state.snapshot());
          }
          services.tuning().replaceMutes(state.activeMutes());
        });
  }

  private Map<String, Double> loadStartupSnapshot(Connection connection) throws SQLException {
    try {
      LoadedConfig loaded = loadConfigSnapshot(connection);
      if (loaded.rejectedBounds() > 0 || loaded.ignoredUnknown() > 0) {
        log.warn(
            "Ignored {} out-of-range and {} unknown saved server settings; other settings loaded",
            loaded.rejectedBounds(),
            loaded.ignoredUnknown());
      }
      return loaded.snapshot();
    } catch (IllegalArgumentException invalidSnapshot) {
      log.warn(
          "Rejected invalid saved server config snapshot ({}); keeping defaults",
          invalidSnapshot.getMessage());
      return null;
    }
  }

  static Map<Long, Long> loadActiveMutes(Connection connection) throws SQLException {
    Map<Long, Long> activeMutes = new HashMap<>();
    for (var row :
        rows(
            connection,
            "SELECT character_id,mute_until FROM p9_character_mutes WHERE mute_until > ?",
            now())) {
      long charId = ((Number) row.get("character_id")).longValue();
      long muteUntil = ((Number) row.get("mute_until")).longValue();
      activeMutes.put(charId, muteUntil);
    }
    return activeMutes;
  }

  static String normalizeGmAccount(String raw) {
    return raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
  }

  private static void migrateGmRolesCaseInsensitive(Connection connection) throws SQLException {
    var tableRows =
        rows(
            connection,
            "SELECT sql FROM sqlite_master WHERE type='table' AND name='p9_gm_roles'");
    if (tableRows.isEmpty()) {
      return;
    }
    String ddl = String.valueOf(tableRows.getFirst().get("sql"));
    boolean hasNocase = ddl.toUpperCase(Locale.ROOT).contains("COLLATE NOCASE");
    long nonCanonical =
        scalar(
            connection,
            "SELECT COUNT(*) FROM p9_gm_roles WHERE account COLLATE BINARY != LOWER(TRIM(account))");
    if (hasNocase && nonCanonical == 0) {
      return;
    }
    update(connection, "DROP TABLE IF EXISTS p9_gm_roles_v2");
    update(
        connection,
        "CREATE TABLE p9_gm_roles_v2("
            + "account TEXT PRIMARY KEY COLLATE NOCASE, "
            + "role TEXT NOT NULL CHECK(role IN ('SUPER_ADMIN','GM_OPERATOR','VIEWER')), "
            + "granted_at INTEGER NOT NULL, granted_by TEXT NOT NULL)");
    Set<String> seen = new HashSet<>();
    for (var row :
        rows(
            connection,
            "SELECT account,role,granted_at,granted_by FROM p9_gm_roles "
                + "ORDER BY granted_at DESC, "
                + "CASE role WHEN 'VIEWER' THEN 0 WHEN 'GM_OPERATOR' THEN 1 "
                + "WHEN 'SUPER_ADMIN' THEN 2 ELSE 3 END ASC, rowid DESC")) {
      String normalized = normalizeGmAccount(row.get("account") == null ? "" : String.valueOf(row.get("account")));
      if (normalized.isEmpty() || !seen.add(normalized)) {
        continue;
      }
      update(
          connection,
          "INSERT INTO p9_gm_roles_v2(account,role,granted_at,granted_by) VALUES(?,?,?,?)",
          normalized,
          row.get("role"),
          row.get("granted_at"),
          row.get("granted_by"));
    }
    update(connection, "DROP TABLE p9_gm_roles");
    update(connection, "ALTER TABLE p9_gm_roles_v2 RENAME TO p9_gm_roles");
  }

  static void ensureSchema(Connection connection) throws SQLException {
    update(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_server_live_config("
            + "key TEXT PRIMARY KEY, value REAL NOT NULL, updated_at INTEGER NOT NULL, updated_by TEXT NOT NULL)");
    update(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_admin_audit_log("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "at INTEGER NOT NULL, actor TEXT NOT NULL, role TEXT NOT NULL,"
            + "action TEXT NOT NULL, target TEXT NOT NULL,"
            + "before_json TEXT NOT NULL, after_json TEXT NOT NULL,"
            + "rollback_token TEXT, previous TEXT NOT NULL, digest TEXT UNIQUE NOT NULL)");
    for (String op : List.of("UPDATE", "DELETE")) {
      update(
          connection,
          "CREATE TRIGGER IF NOT EXISTS p9_gm_audit_no_"
              + op
              + " BEFORE "
              + op
              + " ON p9_admin_audit_log BEGIN SELECT RAISE(ABORT,'append-only audit'); END");
    }
    update(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_admin_announcements("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, at INTEGER NOT NULL, actor TEXT NOT NULL, "
            + "message TEXT NOT NULL)");
    update(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_gm_roles("
            + "account TEXT PRIMARY KEY COLLATE NOCASE, "
            + "role TEXT NOT NULL CHECK(role IN ('SUPER_ADMIN','GM_OPERATOR','VIEWER')), "
            + "granted_at INTEGER NOT NULL, granted_by TEXT NOT NULL)");
    migrateGmRolesCaseInsensitive(connection);
    update(
        connection,
        "CREATE UNIQUE INDEX IF NOT EXISTS idx_p9_gm_roles_account_lower "
            + "ON p9_gm_roles(LOWER(account))");
    update(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_gm_mail_dispatches("
            + "mail_id INTEGER PRIMARY KEY, owner INTEGER NOT NULL, actor TEXT NOT NULL, "
            + "batch_milestone INTEGER NOT NULL, sent_at INTEGER NOT NULL, recalled_at INTEGER)");
    update(
        connection,
        "CREATE INDEX IF NOT EXISTS idx_p9_gm_mail_dispatches_actor_sent "
            + "ON p9_gm_mail_dispatches(lower(actor), sent_at)");
    normalizeLegacyMailDispatchActors(connection);
    update(
        connection,
        "CREATE INDEX IF NOT EXISTS idx_p9_gm_mail_dispatches_actor_sent_exact "
            + "ON p9_gm_mail_dispatches(actor, sent_at)");
    update(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_character_mutes("
            + "character_id INTEGER PRIMARY KEY, "
            + "mute_until INTEGER NOT NULL, "
            + "updated_at INTEGER NOT NULL, "
            + "updated_by TEXT NOT NULL)");
    update(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_rollback_consumptions("
            + "rollback_token TEXT PRIMARY KEY, "
            + "source_audit_id INTEGER NOT NULL, "
            + "rolled_back_at INTEGER NOT NULL, "
            + "rolled_back_by TEXT NOT NULL)");
    update(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_gm_mail_idempotency("
            + "idempotency_key TEXT NOT NULL, "
            + "actor TEXT NOT NULL, "
            + "payload_hash TEXT NOT NULL, "
            + "batch_id TEXT NOT NULL, "
            + "batch_milestone INTEGER NOT NULL, "
            + "audit_id INTEGER NOT NULL, "
            + "sent_count INTEGER NOT NULL, "
            + "created_at INTEGER NOT NULL, "
            + "PRIMARY KEY (actor, idempotency_key))");
    migrateGmMailIdempotencyCompositePk(connection);
    update(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_super_admin_ips("
            + "ip TEXT PRIMARY KEY, "
            + "account TEXT NOT NULL, "
            + "last_seen_at INTEGER NOT NULL)");
  }

  private static boolean hasCompositeMailIdempotencyPk(Connection connection) throws SQLException {
    int actorPk = 0;
    int keyPk = 0;
    int totalPkCols = 0;
    for (var col : rows(connection, "PRAGMA table_info(p9_gm_mail_idempotency)")) {
      int pkOrder = ((Number) col.get("pk")).intValue();
      if (pkOrder <= 0) {
        continue;
      }
      totalPkCols++;
      String name = String.valueOf(col.get("name"));
      if ("actor".equals(name)) {
        actorPk = pkOrder;
      } else if ("idempotency_key".equals(name)) {
        keyPk = pkOrder;
      }
    }
    return totalPkCols == 2 && actorPk == 1 && keyPk == 2;
  }

  private static boolean hasNonCanonicalMailIdempotencyActors(Connection connection)
      throws SQLException {
    for (var row : rows(connection, "SELECT DISTINCT actor FROM p9_gm_mail_idempotency")) {
      Object raw = row.get("actor");
      if (raw == null) {
        return true;
      }
      String actor = String.valueOf(raw);
      String normalized = normalizeAccountKey(actor);
      if (normalized.isEmpty() || !actor.equals(normalized)) {
        return true;
      }
    }
    return false;
  }

  private static void copyNormalizedMailIdempotencyRows(Connection connection) throws SQLException {
    Set<String> seen = new HashSet<>();
    for (var row :
        rows(
            connection,
            "SELECT idempotency_key, actor, payload_hash, batch_id, batch_milestone, "
                + "audit_id, sent_count, created_at FROM p9_gm_mail_idempotency "
                + "ORDER BY created_at DESC, rowid DESC")) {
      Object rawKey = row.get("idempotency_key");
      if (rawKey == null) {
        continue;
      }
      String key = String.valueOf(rawKey);
      Object rawActor = row.get("actor");
      String normalizedActor =
          rawActor == null ? "" : normalizeAccountKey(String.valueOf(rawActor));
      if (normalizedActor.isEmpty()) {
        normalizedActor = "unknown";
      }
      if (!seen.add(normalizedActor + "\0" + key)) {
        continue;
      }
      update(
          connection,
          "INSERT INTO p9_gm_mail_idempotency_v2("
              + "idempotency_key, actor, payload_hash, batch_id, batch_milestone, "
              + "audit_id, sent_count, created_at) VALUES(?,?,?,?,?,?,?,?)",
          key,
          normalizedActor,
          row.get("payload_hash"),
          row.get("batch_id"),
          row.get("batch_milestone"),
          row.get("audit_id"),
          row.get("sent_count"),
          row.get("created_at"));
    }
  }

  private static void migrateGmMailIdempotencyCompositePk(Connection connection)
      throws SQLException {
    if (hasCompositeMailIdempotencyPk(connection)
        && !hasNonCanonicalMailIdempotencyActors(connection)) {
      return;
    }
    update(connection, "SAVEPOINT p9_gm_mail_idempotency_migrate");
    try {
      update(connection, "DROP TABLE IF EXISTS p9_gm_mail_idempotency_v2");
      update(
          connection,
          "CREATE TABLE p9_gm_mail_idempotency_v2("
              + "idempotency_key TEXT NOT NULL, "
              + "actor TEXT NOT NULL, "
              + "payload_hash TEXT NOT NULL, "
              + "batch_id TEXT NOT NULL, "
              + "batch_milestone INTEGER NOT NULL, "
              + "audit_id INTEGER NOT NULL, "
              + "sent_count INTEGER NOT NULL, "
              + "created_at INTEGER NOT NULL, "
              + "PRIMARY KEY (actor, idempotency_key))");
      copyNormalizedMailIdempotencyRows(connection);
      update(connection, "DROP TABLE p9_gm_mail_idempotency");
      update(connection, "ALTER TABLE p9_gm_mail_idempotency_v2 RENAME TO p9_gm_mail_idempotency");
      update(connection, "RELEASE SAVEPOINT p9_gm_mail_idempotency_migrate");
    } catch (SQLException err) {
      try {
        update(connection, "ROLLBACK TO SAVEPOINT p9_gm_mail_idempotency_migrate");
        update(connection, "RELEASE SAVEPOINT p9_gm_mail_idempotency_migrate");
      } catch (SQLException rollbackErr) {
        err.addSuppressed(rollbackErr);
      }
      throw err;
    }
  }

  static void recordSuperAdminIp(Connection connection, String ip, String account)
      throws SQLException {
    String canonicalIp = GmEnforcementGuards.canonicalIpLiteral(ip);
    if (canonicalIp == null) {
      return;
    }
    String safeAccount =
        (account == null || account.isBlank()) ? "admin" : account.trim().toLowerCase(Locale.ROOT);
    update(
        connection,
        "INSERT INTO p9_super_admin_ips(ip,account,last_seen_at) VALUES(?,?,?) "
            + "ON CONFLICT(ip) DO UPDATE SET account=excluded.account,"
            + "last_seen_at=excluded.last_seen_at",
        canonicalIp,
        safeAccount,
        now());
  }

  private static int legacyRoleOrder(String role) {
    return switch (role) {
      case "VIEWER" -> 0;
      case "GM_OPERATOR" -> 1;
      case "SUPER_ADMIN" -> 2;
      default -> 3;
    };
  }

  private static int compareLegacyRoleRow(Map<String, Object> left, Map<String, Object> right) {
    int grantedCmp =
        Long.compare(
            ((Number) right.get("granted_at")).longValue(),
            ((Number) left.get("granted_at")).longValue());
    if (grantedCmp != 0) {
      return grantedCmp;
    }
    int roleCmp =
        Integer.compare(
            legacyRoleOrder(String.valueOf(left.get("role"))),
            legacyRoleOrder(String.valueOf(right.get("role"))));
    if (roleCmp != 0) {
      return roleCmp;
    }
    return Long.compare(
        ((Number) right.get("rowid")).longValue(),
        ((Number) left.get("rowid")).longValue());
  }

  private static void normalizeLegacyGmRoles(Connection connection) throws SQLException {
    var allRows =
        rows(connection, "SELECT rowid, account, role, granted_at, granted_by FROM p9_gm_roles");
    if (allRows.isEmpty()) {
      return;
    }
    Map<String, List<Map<String, Object>>> grouped = new LinkedHashMap<>();
    for (var row : allRows) {
      Object rawAccount = row.get("account");
      String key = rawAccount == null ? "" : normalizeAccountKey(String.valueOf(rawAccount));
      if (!key.isEmpty()) {
        grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(row);
      }
    }
    for (var entry : grouped.entrySet()) {
      String normalizedAccount = entry.getKey();
      List<Map<String, Object>> group = entry.getValue();
      if (group.size() == 1 && normalizedAccount.equals(String.valueOf(group.getFirst().get("account")))) {
        continue;
      }
      group.sort(GmDataOperations::compareLegacyRoleRow);
      var winner = group.getFirst();
      for (var row : group) {
        String rawAccount = String.valueOf(row.get("account"));
        if (!normalizedAccount.equals(rawAccount)) {
          update(connection, "DELETE FROM p9_gm_roles WHERE account = ?", rawAccount);
        }
      }
      update(
          connection,
          "INSERT INTO p9_gm_roles(account,role,granted_at,granted_by) VALUES(?,?,?,?) "
              + "ON CONFLICT(account) DO UPDATE SET role=excluded.role,"
              + "granted_at=excluded.granted_at,granted_by=excluded.granted_by",
          normalizedAccount,
          String.valueOf(winner.get("role")),
          ((Number) winner.get("granted_at")).longValue(),
          String.valueOf(winner.get("granted_by")));
    }
  }

  private static void normalizeLegacyMailDispatchActors(Connection connection) throws SQLException {
    for (var row : rows(connection, "SELECT DISTINCT actor FROM p9_gm_mail_dispatches")) {
      Object raw = row.get("actor");
      if (raw == null) {
        continue;
      }
      String actor = String.valueOf(raw);
      String normalized = normalizeAccountKey(actor);
      if (normalized.isEmpty()) {
        normalized = "unknown";
      }
      if (!actor.equals(normalized)) {
        update(
            connection,
            "UPDATE p9_gm_mail_dispatches SET actor = ? WHERE actor = ?",
            normalized,
            actor);
      }
    }
  }

  private static final String RECENT_AUDIT_COLUMNS =
      "SELECT id,at AS time,actor,role,action AS event,target,rollback_token,digest,previous "
          + "FROM p9_admin_audit_log ";
  private static final String RECENT_AUDIT_COLUMNS_REDACTED =
      "SELECT id,at AS time,actor,role,action AS event,target,'' AS rollback_token,digest,previous "
          + "FROM p9_admin_audit_log ";
  private static final int RECENT_AUDIT_REAL_QUOTA = 180;
  private static final int RECENT_AUDIT_DENIED_QUOTA = 20;
  private static final int RECENT_AUDIT_LIMIT = 200;

  private static final List<String> VIEW_QUERY_ALLOWLIST =
      List.of("character_id", "account_id", "id", "owner", "q", "active", "limit", "manifest");

  static String sanitizeActor(String raw) {
    if (raw == null) {
      return "anonymous";
    }
    String stripped = raw.strip();
    if (stripped.isEmpty()) {
      return "anonymous";
    }
    StringBuilder out = new StringBuilder(Math.min(stripped.length(), 24));
    for (int i = 0; i < stripped.length() && out.length() < 24; i++) {
      char c = stripped.charAt(i);
      if (Character.isISOControl(c)) {
        continue;
      }
      boolean safe =
          (c >= 'a' && c <= 'z')
              || (c >= 'A' && c <= 'Z')
              || (c >= '0' && c <= '9')
              || c == '_'
              || c == '-'
              || c == '.';
      out.append(safe ? c : '_');
    }
    return out.isEmpty() ? "anonymous" : out.toString();
  }

  static String sanitizeLabel(String raw, int maxLen) {
    if (raw == null) {
      return "";
    }
    String stripped = raw.strip();
    StringBuilder out = new StringBuilder(Math.min(stripped.length(), maxLen));
    for (int i = 0; i < stripped.length() && out.length() < maxLen; i++) {
      char c = stripped.charAt(i);
      if (!Character.isISOControl(c)) {
        out.append(c);
      }
    }
    return out.toString();
  }

  static String summarizeViewTarget(String key, Map<String, String> query) {
    String safeKey = sanitizeLabel(key, 32);
    if (query == null || query.isEmpty()) {
      return safeKey;
    }
    StringJoiner params = new StringJoiner("&");
    for (String param : VIEW_QUERY_ALLOWLIST) {
      String rawVal = query.get(param);
      if (rawVal == null || rawVal.isBlank()) {
        continue;
      }
      String safeVal = sanitizeLabel(rawVal, 48);
      if (!safeVal.isEmpty()) {
        params.add(param + "=" + safeVal);
      }
    }
    return params.length() == 0 ? safeKey : safeKey + "?" + params;
  }

  static final class ViewAuditDeduplicator {
    private static final long WINDOW_NS = 5_000_000_000L;
    private static final int MAX_SESSIONS = 1024;
    private final Map<String, Long> lastRecorded =
        new LinkedHashMap<>(64, 0.75f, true) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > MAX_SESSIONS;
          }
        };

    synchronized boolean shouldRecord(String sessionKey, long nowNs) {
      Long prev = lastRecorded.get(sessionKey);
      if (prev != null && nowNs - prev < WINDOW_NS) {
        return false;
      }
      lastRecorded.put(sessionKey, nowNs);
      return true;
    }
  }

  enum DenialTier {
    UNAUTH,
    AUTH_RBAC
  }

  static String unauthCategory(String safeAction) {
    if (safeAction == null) {
      return "unauth_path";
    }
    return switch (safeAction) {
      case "cidr_denied", "origin_or_host", "login" -> safeAction;
      default -> "unauth_path";
    };
  }

  static String denialThrottleKey(
      DenialTier tier, String safeIp, String safeActor, String safeAction, int status) {
    if (tier == DenialTier.AUTH_RBAC) {
      return safeActor + ":" + safeAction + ":" + status;
    }
    return safeIp + ":" + unauthCategory(safeAction) + ":" + status;
  }

  static final class DeniedAuditThrottle {
    private static final long WINDOW_NS = 60_000_000_000L;
    private static final int DEFAULT_PER_KEY_LIMIT = 3;
    private static final int DEFAULT_GLOBAL_LIMIT = 30;
    private static final int MAX_KEYS = 4096;

    private static final class SubjectWindow {
      final ArrayDeque<Long> times;
      long suppressed;

      SubjectWindow(int capacity) {
        this.times = new ArrayDeque<>(capacity);
      }
    }

    private final int perKeyLimit;
    private final int globalLimit;
    private final Object lock = new Object();
    private final ArrayDeque<Long> globalTimes;
    private final Map<String, SubjectWindow> bySubject =
        new LinkedHashMap<>(64, 0.75f, true) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<String, SubjectWindow> eldest) {
            return size() > MAX_KEYS;
          }
        };

    DeniedAuditThrottle() {
      this(DEFAULT_PER_KEY_LIMIT, DEFAULT_GLOBAL_LIMIT);
    }

    DeniedAuditThrottle(int perKeyLimit, int globalLimit) {
      if (perKeyLimit <= 0 || globalLimit <= 0) {
        throw new IllegalArgumentException("throttle_limits_must_be_positive");
      }
      this.perKeyLimit = perKeyLimit;
      this.globalLimit = globalLimit;
      this.globalTimes = new ArrayDeque<>(globalLimit);
    }

    long acquire(String subjectKey, long nowNs) {
      synchronized (lock) {
        pruneExpired(globalTimes, nowNs);
        SubjectWindow window =
            bySubject.computeIfAbsent(subjectKey, ignored -> new SubjectWindow(perKeyLimit));
        pruneExpired(window.times, nowNs);
        if (window.times.size() >= perKeyLimit || globalTimes.size() >= globalLimit) {
          window.suppressed++;
          return -1L;
        }
        window.times.addLast(nowNs);
        globalTimes.addLast(nowNs);
        long suppressed = window.suppressed;
        window.suppressed = 0L;
        return suppressed;
      }
    }

    private static void pruneExpired(ArrayDeque<Long> timestamps, long nowNs) {
      while (!timestamps.isEmpty() && nowNs - timestamps.peekFirst() >= WINDOW_NS) {
        timestamps.removeFirst();
      }
    }
  }

  List<Map<String, Object>> recentAudit() throws Exception {
    return recentAudit(false);
  }

  List<Map<String, Object>> recentAudit(boolean includeRollbackToken) throws Exception {
    String columns = includeRollbackToken ? RECENT_AUDIT_COLUMNS : RECENT_AUDIT_COLUMNS_REDACTED;
    return services.sql().read(
        connection -> {
          if (scalar(
                  connection,
                  "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_admin_audit_log'")
              == 0) {
            return List.of();
          }
          List<Map<String, Object>> realOps =
              rows(
                  connection,
                  RECENT_AUDIT_COLUMNS
                      + "WHERE action NOT LIKE '%\\_denied' ESCAPE '\\' "
                      + "ORDER BY id DESC LIMIT ?",
                  RECENT_AUDIT_REAL_QUOTA);
          List<Map<String, Object>> deniedOps =
              rows(
                  connection,
                  RECENT_AUDIT_COLUMNS
                      + "WHERE action LIKE '%\\_denied' ESCAPE '\\' "
                      + "ORDER BY id DESC LIMIT ?",
                  RECENT_AUDIT_DENIED_QUOTA);
          List<Map<String, Object>> merged = new ArrayList<>(realOps.size() + deniedOps.size());
          merged.addAll(realOps);
          merged.addAll(deniedOps);
          merged.sort(
              Comparator.comparingLong(
                      (Map<String, Object> row) -> ((Number) row.get("id")).longValue())
                  .reversed());
          if (merged.size() > RECENT_AUDIT_LIMIT) {
            return new ArrayList<>(merged.subList(0, RECENT_AUDIT_LIMIT));
          }
          return merged;
        });
  }

  List<Map<String, Object>> bans(boolean activeOnly) throws Exception {
    return services.sql().read(connection -> FairPlayBanStore.list(connection, activeOnly));
  }

  static Map<String, Object> rollbackResponse(
      String act, Map<String, String> flat, long auditId) {
    return Map.of(
        "ok",
        true,
        "action",
        "rollback",
        "rolledBackAction",
        act,
        "restored",
        flat,
        "auditId",
        auditId);
  }

  static Map<String, Object> auditRecord(Connection connection, String token)
      throws Exception {
    var hit =
        rows(
            connection,
            "SELECT id,action,target,before_json FROM p9_admin_audit_log "
                + "WHERE rollback_token=? ORDER BY id DESC LIMIT 1",
            token);
    check(!hit.isEmpty(), "rollback_token_not_found");
    long consumed =
        scalar(
            connection,
            "SELECT COUNT(*) FROM p9_rollback_consumptions WHERE rollback_token=?",
            token);
    long legacyRolledBack =
        scalar(
            connection,
            "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action='rollback' AND target=?",
            token);
    check(consumed == 0 && legacyRolledBack == 0, "rollback_token_already_used");
    return hit.getFirst();
  }

  Map<String, Object> triggerBackup(AdminAuth.Login user) throws Exception {
    int keep = Integer.getInteger("jfzr.p9.keep", 5);
    SaveGuardianService shared = services.sharedGuardian();
    String mode = shared != null ? "shared" : "ephemeral";
    String requestId = UUID.randomUUID().toString();
    long startAuditId =
        services.sql().write(
            true,
            connection -> {
              ensureSchema(connection);
              return services.audit().append(
                  connection,
                  user,
                  "backup_requested",
                  "guardian:" + mode,
                  Map.of(),
                  Map.of("requestId", requestId, "mode", mode, "keep", keep),
                  null);
            });
    String manifest;
    String channel;
    try {
      if (shared != null) {
        manifest = shared.snapshot().getFileName().toString();
        channel = "shared";
      } else {
        var result = GmManualBackupStore.runBackup(services.db().file());
        manifest = result.manifest();
        channel = result.channel();
      }
    } catch (Exception err) {
      recordBackupFailedAudit(user, mode, requestId, startAuditId, err);
      throw err;
    }
    long auditId =
        services.sql().write(
            true,
            connection -> {
              ensureSchema(connection);
              return services.audit().append(
                  connection,
                  user,
                  "backup",
                  manifest,
                  Map.of(),
                  Map.of(
                      "manifest", manifest,
                      "channel", channel,
                      "requestId", requestId,
                      "startAuditId", startAuditId),
                  null);
            });
    return Map.of("ok", true, "action", "backup", "manifest", manifest, "auditId", auditId);
  }

  private String executeBackupSnapshot(SaveGuardianService shared, int keep) throws Exception {
    if (shared != null) {
      return shared.snapshot().getFileName().toString();
    }
    synchronized (backupMutex) {
      try (var guard = new SaveGuardianService(services.db().file(), keep)) {
        return guard.snapshot().getFileName().toString();
      }
    }
  }

  private void recordBackupFailedAudit(
      AdminAuth.Login user, String mode, String requestId, long startAuditId, Exception err) {
    String rawType = err.getClass().getSimpleName();
    String errorType = sanitizeLabel(rawType, 64);
    if (errorType.isEmpty()) {
      errorType = "Exception";
    }
    String finalErrorType = errorType;
    try {
      services.sql().write(
          true,
          connection -> {
            ensureSchema(connection);
            return services.audit().append(
                connection,
                user,
                "backup_failed",
                "guardian:" + mode,
                Map.of(),
                Map.of(
                    "requestId", requestId,
                    "startAuditId", startAuditId,
                    "errorType", finalErrorType),
                null);
          });
    } catch (Exception auditErr) {
      log.warn("Failed to persist backup_failed audit requestId={}", requestId, auditErr);
    }
  }

  /** Parses our own flat JSON object strings emitted by AdminSupport.json(Map). */
  static Map<String, String> parseSimpleFlatJson(String simpleFlatJsonKey) {
    var out = new LinkedHashMap<String, String>();
    if (simpleFlatJsonKey == null) {
      return out;
    }

    String trimmed = simpleFlatJsonKey.trim();
    if (trimmed.length() < 2
        || trimmed.charAt(0) != '{'
        || trimmed.charAt(trimmed.length() - 1) != '}') {
      return out;
    }
    String inner = trimmed.substring(1, trimmed.length() - 1);
    int i = 0, n = inner.length();
    while (i < n) {
      while (i < n && (inner.charAt(i) == ' ' || inner.charAt(i) == ',')) {
        i++;
      }

      if (i >= n || inner.charAt(i) != '"') {
        break;
      }

      int kStart = ++i;
      while (i < n && inner.charAt(i) != '"') {
        if (inner.charAt(i) == '\\') {
          i++;
        }
        i++;
      }
      String key = inner.substring(kStart, i++);
      while (i < n && inner.charAt(i) != ':') {
        i++;
      }

      i++;
      while (i < n && inner.charAt(i) == ' ') {
        i++;
      }

      if (i < n && inner.charAt(i) == '"') {
        int vStart = ++i;
        while (i < n && inner.charAt(i) != '"') {
          if (inner.charAt(i) == '\\') {
            i++;
          }
          i++;
        }
        out.put(key, inner.substring(vStart, i++));
      } else {
        int vStart = i;
        while (i < n && inner.charAt(i) != ',' && inner.charAt(i) != '}') {
          i++;
        }

        out.put(key, inner.substring(vStart, i).trim());
      }
    }
    return out;
  }
}
