// 【模块职责】提供账号+角色双维度防洪工单与玩家举报安全网关，统一建表、限流与落库。
// 【上下游】由外部服务或后续 Phase9WireTown 委托调用；只读查询 game_character，原子写入工单/举报及限流表。
// 【线程模型与不变量】所有写操作在 WriteTxn.withFiveSecondWait 内串行化；全量使用 PreparedStatement，删角重建不可绕过配额。
// 【验证入口】执行 server-source/src/test/java/org/jfzr/expansion/L014PetitionFloodAndInjectionTest.java。

package org.jfzr.expansion.l014;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Locale;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;

/** Unified account+character dual-dimension anti-flood gateway for petitions and player reports. */
public final class L014PetitionGuardService {
  public static final long PETITION_COOLDOWN_SECONDS = 60L;
  public static final int PETITION_MAX_OPEN_PER_ACCOUNT = 20;
  public static final int PETITION_MAX_DAILY_PER_ACCOUNT = 50;
  public static final int PETITION_MIN_CATEGORY = 0;
  public static final int PETITION_MAX_CATEGORY = 100;

  public static final long REPORT_COOLDOWN_SECONDS = 30L;
  public static final int REPORT_MAX_DAILY_PER_ACCOUNT = 30;
  public static final int REPORT_MIN_CATEGORY = 1;
  public static final int REPORT_MAX_CATEGORY = 8;
  public static final long DAILY_WINDOW_SECONDS = 86_400L;

  public record PetitionRecord(
      long ticketId, long ownerCharacterId, long accountId, long createdAt,
      String title, String content, int category, String status, String resolution) {}

  public record ReportRecord(
      long reportId, long reporterCharacterId, long accountId, String targetName,
      int category, String reason, String status, long createdAt) {}

  private record AccountQuotaState(
      long lastSubmitAt, long dailyWindowStart, int dailyCount, int openCount) {}

  private record ReportRateState(long lastReportAt, long dailyWindowStart, int dailyCount) {}

  private static final WeakHashMap<Database, DatabaseSchemaGate> DB_SCHEMA_GATES =
      new WeakHashMap<>();
  private static final WeakHashMap<Connection, ConnectionSchemaGate> CONN_SCHEMA_GATES =
      new WeakHashMap<>();

  private static final class DatabaseSchemaGate {
    private volatile boolean initialized;

    void ensure(Database db) throws SQLException {
      if (initialized || db.isReadOnlySnapshot()) {
        return;
      }
      synchronized (this) {
        if (initialized) {
          return;
        }
        try (Connection conn = db.open();
            WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
          executeSchemaDdl(conn);
          tx.commit();
        }
        initialized = true;
      }
    }
  }

  private static final class ConnectionSchemaGate {
    private volatile boolean initialized;

    void ensure(Connection conn) throws SQLException {
      if (initialized) {
        return;
      }
      synchronized (this) {
        if (initialized) {
          return;
        }
        executeSchemaDdl(conn);
        initialized = true;
      }
    }

    void markInitialized() {
      initialized = true;
    }
  }

  private L014PetitionGuardService() {}

  /** Idempotently initializes schema once per Database instance using SchemaGate. */
  public static void ensureSchemaOnce(Database db) throws SQLException {
    requireDb(db);
    DatabaseSchemaGate gate;
    synchronized (DB_SCHEMA_GATES) {
      gate = DB_SCHEMA_GATES.computeIfAbsent(db, ignored -> new DatabaseSchemaGate());
    }
    gate.ensure(db);
  }

  /** Idempotently creates petition status, indexes, and account-level quota guard tables (cached per Connection). */
  public static void ensureSchema(Connection conn) throws SQLException {
    if (conn == null) {
      throw new IllegalArgumentException("Connection must not be null");
    }
    ConnectionSchemaGate gate;
    synchronized (CONN_SCHEMA_GATES) {
      gate = CONN_SCHEMA_GATES.computeIfAbsent(conn, ignored -> new ConnectionSchemaGate());
    }
    gate.ensure(conn);
  }

  private static void markConnectionSchemaReady(Connection conn) {
    ConnectionSchemaGate gate;
    synchronized (CONN_SCHEMA_GATES) {
      gate = CONN_SCHEMA_GATES.computeIfAbsent(conn, ignored -> new ConnectionSchemaGate());
    }
    gate.markInitialized();
  }

  private static void executeSchemaDdl(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p9_tickets ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, "
              + "created INTEGER NOT NULL, title TEXT NOT NULL, content TEXT NOT NULL, "
              + "category INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p9_petition_status ("
              + "ticket_id INTEGER PRIMARY KEY, "
              + "status TEXT NOT NULL DEFAULT 'OPEN' CHECK(status IN ('OPEN','IN_REVIEW','CLOSED')), "
              + "resolution TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL)");
      st.execute(
          "CREATE INDEX IF NOT EXISTS idx_p9_tickets_owner_created ON p9_tickets(owner, created)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS l014_petition_account_quota ("
              + "account_id INTEGER PRIMARY KEY, last_submit_at INTEGER NOT NULL DEFAULT 0, "
              + "daily_window_start INTEGER NOT NULL DEFAULT 0, "
              + "daily_count INTEGER NOT NULL DEFAULT 0 CHECK(daily_count >= 0), "
              + "open_count INTEGER NOT NULL DEFAULT 0 CHECK(open_count >= 0))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS e2_user_reports ("
              + "report_id INTEGER PRIMARY KEY AUTOINCREMENT, reporter_id INTEGER NOT NULL, "
              + "target_name TEXT NOT NULL, category INTEGER NOT NULL, reason TEXT NOT NULL, "
              + "status TEXT NOT NULL, created_at INTEGER NOT NULL, "
              + "UNIQUE(reporter_id, target_name, category))");
      st.execute(
          "CREATE INDEX IF NOT EXISTS idx_e2_user_reports_reporter_created "
              + "ON e2_user_reports(reporter_id, created_at)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS l014_report_rate_guard ("
              + "account_id INTEGER PRIMARY KEY, last_report_at INTEGER NOT NULL DEFAULT 0, "
              + "daily_window_start INTEGER NOT NULL DEFAULT 0, "
              + "daily_count INTEGER NOT NULL DEFAULT 0 CHECK(daily_count >= 0))");
    }
  }

  public static PetitionRecord submitPetition(
      Database db, long ownerCharacterId, String title, String content, int category)
      throws SQLException {
    return submitPetition(
        db, ownerCharacterId, title, content, category, Instant.now().getEpochSecond());
  }

  public static PetitionRecord submitPetition(
      Database db, long ownerCharacterId, String title, String content, int category, long now)
      throws SQLException {
    ensureSchemaOnce(db);
    try (Connection conn = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      markConnectionSchemaReady(conn);
      PetitionRecord record =
          submitPetitionInTxn(conn, ownerCharacterId, title, content, category, now);
      tx.commit();
      return record;
    }
  }

  /** Submits a petition inside an already-open write transaction (e.g. Phase9WireTown). */
  public static PetitionRecord submitPetitionInTxn(
      Connection conn, long ownerCharacterId, String title, String content, int category, long now)
      throws SQLException {
    if (conn == null || ownerCharacterId <= 0 || now < 0
        || category < PETITION_MIN_CATEGORY || category > PETITION_MAX_CATEGORY) {
      throw new IllegalArgumentException("Invalid petition arguments");
    }
    String cleanTitle = L014InputSanitizer.sanitizeTitle(title);
    String cleanContent = L014InputSanitizer.sanitizeContent(content);
    ensureSchema(conn);

    long accountId = resolveAccountId(conn, ownerCharacterId);
    AccountQuotaState nextQuota = checkAndAdvancePetitionQuota(conn, accountId, now);
    long ticketId = insertTicket(conn, ownerCharacterId, now, cleanTitle, cleanContent, category);
    insertTicketStatus(conn, ticketId, now);
    upsertPetitionQuota(conn, accountId, nextQuota);
    return new PetitionRecord(
        ticketId, ownerCharacterId, accountId, now, cleanTitle, cleanContent, category, "OPEN", "");
  }

  public static PetitionRecord closePetition(
      Database db, long requesterId, long ticketId, String resolution, boolean isGm)
      throws SQLException {
    return closePetition(
        db, requesterId, ticketId, resolution, isGm, Instant.now().getEpochSecond());
  }

  public static PetitionRecord closePetition(
      Database db, long requesterId, long ticketId, String resolution, boolean isGm, long now)
      throws SQLException {
    ensureSchemaOnce(db);
    try (Connection conn = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      markConnectionSchemaReady(conn);
      PetitionRecord closed =
          closePetitionInTxn(conn, requesterId, ticketId, resolution, isGm, now);
      tx.commit();
      return closed;
    }
  }

  /**
   * Closes a petition inside an existing write transaction and decrements account open count.
   *
   * <p>When {@code isGm} is {@code true}, {@code requesterId} is verified against real GM
   * privileges via {@link L014PetitionStoreSupport#verifyGmAuthority(Connection, long)} instead of
   * trusting the boolean flag alone.
   */
  public static PetitionRecord closePetitionInTxn(
      Connection conn, long requesterId, long ticketId, String resolution, boolean isGm, long now)
      throws SQLException {
    if (conn == null || ticketId <= 0 || requesterId <= 0 || now < 0) {
      throw new IllegalArgumentException("Invalid petition close arguments");
    }
    String cleanResolution = L014InputSanitizer.sanitizeOptionalResolution(resolution);
    ensureSchema(conn);
    if (isGm) {
      L014PetitionStoreSupport.verifyGmAuthority(conn, requesterId);
    }

    PetitionRecord existing = loadAuthorizedTicket(conn, requesterId, ticketId, isGm);
    if ("CLOSED".equals(existing.status())) {
      return existing;
    }
    if (markTicketClosed(conn, ticketId, cleanResolution, now) > 0 && existing.accountId() > 0) {
      decrementOpenCount(conn, existing.accountId());
    }
    return new PetitionRecord(
        existing.ticketId(), existing.ownerCharacterId(), existing.accountId(),
        existing.createdAt(), existing.title(), existing.content(), existing.category(),
        "CLOSED", cleanResolution);
  }

  public static ReportRecord submitReport(
      Database db, long reporterCharacterId, String targetName, int category, String reason)
      throws SQLException {
    return submitReport(
        db, reporterCharacterId, targetName, category, reason, Instant.now().getEpochSecond());
  }

  public static ReportRecord submitReport(
      Database db, long reporterCharacterId, String targetName, int category, String reason,
      long now) throws SQLException {
    ensureSchemaOnce(db);
    try (Connection conn = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      markConnectionSchemaReady(conn);
      ReportRecord record =
          submitReportInTxn(conn, reporterCharacterId, targetName, category, reason, now);
      tx.commit();
      return record;
    }
  }

  /** Submits a player report inside an existing write transaction with account-level rate guard and NFKC dedup. */
  public static ReportRecord submitReportInTxn(
      Connection conn, long reporterCharacterId, String targetName, int category, String reason,
      long now) throws SQLException {
    if (conn == null || reporterCharacterId <= 0 || now < 0
        || category < REPORT_MIN_CATEGORY || category > REPORT_MAX_CATEGORY) {
      throw new IllegalArgumentException("Invalid report arguments");
    }
    String cleanTarget = L014InputSanitizer.normalizeReportTargetName(targetName);
    String cleanReason = L014InputSanitizer.sanitizeReason(reason);
    ensureSchema(conn);

    long accountId = resolveAccountId(conn, reporterCharacterId);
    ReportRateState nextRate = checkAndAdvanceReportRate(conn, accountId, now);
    long reportId =
        insertReport(conn, accountId, reporterCharacterId, cleanTarget, category, cleanReason, now);
    upsertReportRate(conn, accountId, nextRate);
    return new ReportRecord(
        reportId, reporterCharacterId, accountId, cleanTarget, category, cleanReason, "OPEN", now);
  }

  private static void requireDb(Database db) {
    if (db == null) {
      throw new IllegalArgumentException("Database must not be null");
    }
  }

  private static long resolveAccountId(Connection conn, long characterId) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT account_id FROM game_character WHERE id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Unknown character: " + characterId);
        }
        long accountId = rs.getLong(1);
        if (accountId <= 0) {
          throw new IllegalArgumentException("Invalid account_id for character: " + characterId);
        }
        return accountId;
      }
    }
  }

  private static AccountQuotaState checkAndAdvancePetitionQuota(
      Connection conn, long accountId, long now) throws SQLException {
    AccountQuotaState stored = loadPetitionQuota(conn, accountId);
    long liveLast =
        queryLong(
            conn,
            "SELECT COALESCE(MAX(t.created),0) FROM p9_tickets t "
                + "JOIN game_character c ON c.id=t.owner WHERE c.account_id=?",
            accountId);
    long effectiveLast = Math.max(stored.lastSubmitAt(), liveLast);
    if (effectiveLast > 0 && now - effectiveLast < PETITION_COOLDOWN_SECONDS) {
      throw new IllegalStateException("Petition cooldown active for account " + accountId);
    }

    int liveOpen =
        (int)
            queryLong(
                conn,
                "SELECT COUNT(*) FROM p9_tickets t JOIN game_character c ON c.id=t.owner "
                    + "LEFT JOIN p9_petition_status s ON s.ticket_id=t.id "
                    + "WHERE c.account_id=? AND COALESCE(s.status,'OPEN') IN ('OPEN','IN_REVIEW')",
                accountId);
    int effectiveOpen = Math.max(stored.openCount(), liveOpen);
    if (effectiveOpen >= PETITION_MAX_OPEN_PER_ACCOUNT) {
      throw new IllegalStateException("Too many open petitions for account " + accountId);
    }

    boolean windowExpired =
        stored.dailyWindowStart() <= 0 || now - stored.dailyWindowStart() >= DAILY_WINDOW_SECONDS;
    long windowStart = windowExpired ? now : stored.dailyWindowStart();
    int windowCount = windowExpired ? 0 : stored.dailyCount();
    int liveDaily =
        (int)
            queryLong(
                conn,
                "SELECT COUNT(*) FROM p9_tickets t JOIN game_character c ON c.id=t.owner "
                    + "WHERE c.account_id=? AND t.created>?",
                accountId,
                now - DAILY_WINDOW_SECONDS);
    int effectiveDaily = Math.max(windowCount, liveDaily);
    if (effectiveDaily >= PETITION_MAX_DAILY_PER_ACCOUNT) {
      throw new IllegalStateException("Daily petition limit exceeded for account " + accountId);
    }
    return new AccountQuotaState(now, windowStart, effectiveDaily + 1, effectiveOpen + 1);
  }

  private static ReportRateState checkAndAdvanceReportRate(
      Connection conn, long accountId, long now) throws SQLException {
    ReportRateState stored = loadReportRate(conn, accountId);
    long liveLast =
        queryLong(
            conn,
            "SELECT COALESCE(MAX(r.created_at),0) FROM e2_user_reports r "
                + "JOIN game_character c ON c.id=r.reporter_id WHERE c.account_id=?",
            accountId);
    long effectiveLast = Math.max(stored.lastReportAt(), liveLast);
    if (effectiveLast > 0 && now - effectiveLast < REPORT_COOLDOWN_SECONDS) {
      throw new IllegalStateException("Report cooldown active for account " + accountId);
    }

    boolean windowExpired =
        stored.dailyWindowStart() <= 0 || now - stored.dailyWindowStart() >= DAILY_WINDOW_SECONDS;
    long windowStart = windowExpired ? now : stored.dailyWindowStart();
    int windowCount = windowExpired ? 0 : stored.dailyCount();
    int liveDaily =
        (int)
            queryLong(
                conn,
                "SELECT COUNT(*) FROM e2_user_reports r JOIN game_character c ON c.id=r.reporter_id "
                    + "WHERE c.account_id=? AND r.created_at>?",
                accountId,
                now - DAILY_WINDOW_SECONDS);
    int effectiveDaily = Math.max(windowCount, liveDaily);
    if (effectiveDaily >= REPORT_MAX_DAILY_PER_ACCOUNT) {
      throw new IllegalStateException("Daily report limit exceeded for account " + accountId);
    }
    return new ReportRateState(now, windowStart, effectiveDaily + 1);
  }

  private static AccountQuotaState loadPetitionQuota(Connection conn, long accountId)
      throws SQLException {
    String sql =
        "SELECT last_submit_at,daily_window_start,daily_count,open_count "
            + "FROM l014_petition_account_quota WHERE account_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return new AccountQuotaState(rs.getLong(1), rs.getLong(2), rs.getInt(3), rs.getInt(4));
        }
        return new AccountQuotaState(0L, 0L, 0, 0);
      }
    }
  }

  private static ReportRateState loadReportRate(Connection conn, long accountId)
      throws SQLException {
    String sql =
        "SELECT last_report_at,daily_window_start,daily_count "
            + "FROM l014_report_rate_guard WHERE account_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return new ReportRateState(rs.getLong(1), rs.getLong(2), rs.getInt(3));
        }
        return new ReportRateState(0L, 0L, 0);
      }
    }
  }

  private static long insertTicket(
      Connection conn, long owner, long now, String title, String content, int category)
      throws SQLException {
    execUpdate(
        conn,
        "INSERT INTO p9_tickets(owner,created,title,content,category) VALUES(?,?,?,?,?)",
        owner, now, title, content, category);
    return queryLong(conn, "SELECT last_insert_rowid()");
  }

  private static void insertTicketStatus(Connection conn, long ticketId, long now)
      throws SQLException {
    execUpdate(
        conn,
        "INSERT INTO p9_petition_status(ticket_id,status,resolution,updated_at) VALUES(?,'OPEN','',?)",
        ticketId, now);
  }

  private static void upsertPetitionQuota(
      Connection conn, long accountId, AccountQuotaState state) throws SQLException {
    execUpdate(
        conn,
        "INSERT INTO l014_petition_account_quota"
            + "(account_id,last_submit_at,daily_window_start,daily_count,open_count) "
            + "VALUES(?,?,?,?,?) ON CONFLICT(account_id) DO UPDATE SET "
            + "last_submit_at=excluded.last_submit_at,daily_window_start=excluded.daily_window_start,"
            + "daily_count=excluded.daily_count,open_count=excluded.open_count",
        accountId, state.lastSubmitAt(), state.dailyWindowStart(), state.dailyCount(), state.openCount());
  }

  private static long insertReport(
      Connection conn,
      long accountId,
      long reporter,
      String target,
      int category,
      String reason,
      long now)
      throws SQLException {
    String normalizedTarget = L014InputSanitizer.normalizeReportTargetName(target);
    String lowerTarget = normalizedTarget.toLowerCase(Locale.ROOT);
    if (hasDuplicateAccountReport(conn, accountId, reporter, lowerTarget, category)) {
      throw new IllegalStateException("Duplicate report for target " + normalizedTarget);
    }
    int inserted =
        execUpdate(
            conn,
            "INSERT OR IGNORE INTO e2_user_reports"
                + "(reporter_id,target_name,category,reason,status,created_at) VALUES(?,?,?,?,'OPEN',?)",
            reporter, normalizedTarget, category, reason, now);
    if (inserted == 0) {
      throw new IllegalStateException("Duplicate report for target " + normalizedTarget);
    }
    return queryLong(conn, "SELECT last_insert_rowid()");
  }

  private static boolean hasDuplicateAccountReport(
      Connection conn, long accountId, long reporter, String lowerTarget, int category)
      throws SQLException {
    String sql =
        "SELECT 1 FROM e2_user_reports r "
            + "LEFT JOIN game_character c ON c.id=r.reporter_id "
            + "WHERE (r.reporter_id=? OR c.account_id=?) AND LOWER(r.target_name)=? AND r.category=? "
            + "LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, reporter);
      ps.setLong(2, accountId);
      ps.setString(3, lowerTarget);
      ps.setInt(4, category);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void upsertReportRate(Connection conn, long accountId, ReportRateState state)
      throws SQLException {
    execUpdate(
        conn,
        "INSERT INTO l014_report_rate_guard"
            + "(account_id,last_report_at,daily_window_start,daily_count) VALUES(?,?,?,?) "
            + "ON CONFLICT(account_id) DO UPDATE SET last_report_at=excluded.last_report_at,"
            + "daily_window_start=excluded.daily_window_start,daily_count=excluded.daily_count",
        accountId, state.lastReportAt(), state.dailyWindowStart(), state.dailyCount());
  }

  private static PetitionRecord loadAuthorizedTicket(
      Connection conn, long requesterId, long ticketId, boolean isGm) throws SQLException {
    String sql =
        "SELECT t.id,t.owner,COALESCE(c.account_id,0),t.created,t.title,t.content,"
            + "t.category,COALESCE(s.status,'OPEN'),COALESCE(s.resolution,'') "
            + "FROM p9_tickets t LEFT JOIN game_character c ON c.id=t.owner "
            + "LEFT JOIN p9_petition_status s ON s.ticket_id=t.id WHERE t.id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ticketId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Petition not found: " + ticketId);
        }
        long owner = rs.getLong(2);
        if (!isGm && owner != requesterId) {
          throw new IllegalArgumentException("Petition access denied");
        }
        return new PetitionRecord(
            rs.getLong(1), owner, rs.getLong(3), rs.getLong(4),
            rs.getString(5), rs.getString(6), rs.getInt(7), rs.getString(8), rs.getString(9));
      }
    }
  }

  private static int markTicketClosed(
      Connection conn, long ticketId, String resolution, long now) throws SQLException {
    return execUpdate(
        conn,
        "INSERT INTO p9_petition_status(ticket_id,status,resolution,updated_at) "
            + "VALUES(?,'CLOSED',?,?) ON CONFLICT(ticket_id) DO UPDATE SET "
            + "status='CLOSED',resolution=excluded.resolution,updated_at=excluded.updated_at "
            + "WHERE p9_petition_status.status!='CLOSED'",
        ticketId, resolution, now);
  }

  private static void decrementOpenCount(Connection conn, long accountId) throws SQLException {
    execUpdate(
        conn,
        "UPDATE l014_petition_account_quota SET open_count=MAX(0,open_count-1) WHERE account_id=?",
        accountId);
  }

  private static int execUpdate(Connection conn, String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      return ps.executeUpdate();
    }
  }

  private static long queryLong(Connection conn, String sql, long... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setLong(i + 1, params[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }
}
