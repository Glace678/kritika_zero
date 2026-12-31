// 【模块职责】提供 GM 工单与举报的只读分页筛选、防注入 CSV/JSON 导出及原子审理结单服务。
// 【上游入口与下游输出】供管理控制面路由及测试调用；读取 p9_tickets/p9_petition_status/e2_user_reports，写入审计与玩家回执表。
// 【线程模型与不变量】读路径零写入；写路径经 WriteTxn.withFiveSecondWait 保证权限校验、状态变更、审计与回执原子提交与幂等。
// 【修改后的验证入口】运行 org.jfzr.expansion.L014GmPetitionWorkbenchTest 验证筛选、鉴权、并发幂等与导出转义。

package org.jfzr.expansion.l014;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;

/** GM petition/report read-only query workbench and atomic petition resolution service. */
public final class L014GmPetitionService {
  public static final int MAX_PAGE_LIMIT = 200;
  private static final Set<String> VALID_QUERY_STATUSES = Set.of("OPEN", "IN_REVIEW", "CLOSED");
  private static final Set<String> VALID_RESOLVE_STATUSES = Set.of("IN_REVIEW", "CLOSED");

  public record PetitionDto(
      long ticketId,
      long ownerCharacterId,
      long accountId,
      String ownerName,
      long createdAt,
      String title,
      String content,
      int category,
      String status,
      String resolution,
      long updatedAt) {}

  public record ReportDto(
      long reportId,
      long reporterId,
      String targetName,
      int category,
      String reason,
      String status,
      long createdAt) {}

  /**
   * Paginated query result with lazy on-demand CSV/JSON export view generation so pagination calls
   * do not eagerly serialize both formats on every page fetch.
   */
  public static final class PagedResult<T> {
    private final List<T> items;
    private final int totalCount;
    private final int limit;
    private final int offset;
    private final Supplier<String> csvSupplier;
    private final Supplier<String> jsonSupplier;
    private volatile String cachedCsv;
    private volatile String cachedJson;

    public PagedResult(
        List<T> items, int totalCount, int limit, int offset, String csvExport, String jsonExport) {
      this.items = items == null ? List.of() : List.copyOf(items);
      this.totalCount = totalCount;
      this.limit = limit;
      this.offset = offset;
      this.csvSupplier = null;
      this.jsonSupplier = null;
      this.cachedCsv = csvExport;
      this.cachedJson = jsonExport;
    }

    PagedResult(
        List<T> items,
        int totalCount,
        int limit,
        int offset,
        Supplier<String> csvSupplier,
        Supplier<String> jsonSupplier) {
      this.items = items == null ? List.of() : List.copyOf(items);
      this.totalCount = totalCount;
      this.limit = limit;
      this.offset = offset;
      this.csvSupplier = csvSupplier;
      this.jsonSupplier = jsonSupplier;
    }

    public List<T> items() {
      return items;
    }

    public int totalCount() {
      return totalCount;
    }

    public int limit() {
      return limit;
    }

    public int offset() {
      return offset;
    }

    public String csvExport() {
      String value = cachedCsv;
      if (value == null && csvSupplier != null) {
        synchronized (this) {
          value = cachedCsv;
          if (value == null) {
            value = csvSupplier.get();
            cachedCsv = value;
          }
        }
      }
      return value;
    }

    public String jsonExport() {
      String value = cachedJson;
      if (value == null && jsonSupplier != null) {
        synchronized (this) {
          value = cachedJson;
          if (value == null) {
            value = jsonSupplier.get();
            cachedJson = value;
          }
        }
      }
      return value;
    }

    public boolean isCsvMaterialized() {
      return cachedCsv != null;
    }

    public boolean isJsonMaterialized() {
      return cachedJson != null;
    }

    @Override
    public boolean equals(Object obj) {
      if (this == obj) {
        return true;
      }
      if (!(obj instanceof PagedResult<?> other)) {
        return false;
      }
      return totalCount == other.totalCount
          && limit == other.limit
          && offset == other.offset
          && Objects.equals(items, other.items);
    }

    @Override
    public int hashCode() {
      return Objects.hash(items, totalCount, limit, offset);
    }

    @Override
    public String toString() {
      return "PagedResult[items=" + items.size() + ", totalCount=" + totalCount
          + ", limit=" + limit + ", offset=" + offset + "]";
    }
  }

  public record ResolutionResult(
      long ticketId,
      long characterId,
      long gmAccountId,
      String previousStatus,
      String newStatus,
      String resolutionNote,
      long resolvedAt,
      long auditId,
      boolean alreadyResolved) {}

  private record TicketState(
      long ticketId, long ownerCharacterId, String status, String resolution, long updatedAt) {}

  private L014GmPetitionService() {}

  public static void ensureSchema(Connection conn) throws SQLException {
    L014PetitionStoreSupport.ensureSchema(conn);
  }

  public static PagedResult<PetitionDto> listPetitions(
      Database db, String status, Long ownerId, Long accountId, int limit, int offset)
      throws SQLException {
    validatePagination(db, limit, offset);
    String normalizedStatus = normalizeQueryStatus(status);
    validateOptionalPositiveId(ownerId, "ownerId");
    validateOptionalPositiveId(accountId, "accountId");
    try (Connection conn = db.open()) {
      if (!L014PetitionStoreSupport.tableExists(conn, "p9_tickets")) {
        return emptyPetitionPage(limit, offset);
      }
      boolean hasStatus = L014PetitionStoreSupport.tableExists(conn, "p9_petition_status");
      boolean hasChar = L014PetitionStoreSupport.tableExists(conn, "game_character");
      if (accountId != null && !hasChar) {
        return emptyPetitionPage(limit, offset);
      }
      return queryPetitions(conn, normalizedStatus, ownerId, accountId, limit, offset, hasStatus, hasChar);
    }
  }

  public static PagedResult<ReportDto> listReports(
      Database db, Integer category, Long reporterId, int limit, int offset) throws SQLException {
    validatePagination(db, limit, offset);
    if (category != null && category < 0) {
      throw new IllegalArgumentException("Invalid report category");
    }
    validateOptionalPositiveId(reporterId, "reporterId");
    try (Connection conn = db.open()) {
      if (!L014PetitionStoreSupport.tableExists(conn, "e2_user_reports")) {
        return emptyReportPage(limit, offset);
      }
      return queryReports(conn, category, reporterId, limit, offset);
    }
  }

  public static ResolutionResult resolvePetition(
      Database db, long gmAccountId, long ticketId, String newStatus, String resolutionNote)
      throws SQLException {
    if (db == null || gmAccountId <= 0 || ticketId <= 0) {
      throw new IllegalArgumentException("Invalid petition resolution arguments");
    }
    String targetStatus = normalizeResolveStatus(newStatus);
    String cleanNote =
        L014InputSanitizer.validateResolutionNote(
            resolutionNote, L014InputSanitizer.MAX_RESOLUTION_NOTE_LENGTH);
    L014PetitionStoreSupport.ensureSchemaOnce(db);
    long now = Instant.now().getEpochSecond();
    try (Connection conn = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      L014PetitionStoreSupport.verifyGmAuthority(conn, gmAccountId);
      TicketState current = loadTicketState(conn, ticketId);
      if ("CLOSED".equals(current.status())) {
        return alreadyClosedResult(current, gmAccountId);
      }
      int updated = upsertPetitionStatus(conn, ticketId, targetStatus, cleanNote, now);
      if (updated == 0) {
        return alreadyClosedResult(loadTicketState(conn, ticketId), gmAccountId);
      }
      long auditId = insertAudit(conn, ticketId, gmAccountId, current.status(), targetStatus, cleanNote, now);
      upsertReceipt(conn, ticketId, current.ownerCharacterId(), cleanNote, now);
      tx.commit();
      return new ResolutionResult(
          ticketId, current.ownerCharacterId(), gmAccountId, current.status(),
          targetStatus, cleanNote, now, auditId, false);
    }
  }

  public static String exportPetitionsCsv(List<PetitionDto> items) {
    return L014PetitionExportView.petitionsCsv(items);
  }

  public static String exportPetitionsJson(List<PetitionDto> items, int total, int limit, int offset) {
    return L014PetitionExportView.petitionsJson(items, total, limit, offset);
  }

  public static String exportReportsCsv(List<ReportDto> items) {
    return L014PetitionExportView.reportsCsv(items);
  }

  public static String exportReportsJson(List<ReportDto> items, int total, int limit, int offset) {
    return L014PetitionExportView.reportsJson(items, total, limit, offset);
  }

  private static PagedResult<PetitionDto> queryPetitions(
      Connection conn,
      String status,
      Long ownerId,
      Long accountId,
      int limit,
      int offset,
      boolean hasStatus,
      boolean hasChar)
      throws SQLException {
    String statusExpr = hasStatus ? "COALESCE(s.status,'OPEN')" : "'OPEN'";
    String resExpr = hasStatus ? "COALESCE(s.resolution,'')" : "''";
    String updExpr = hasStatus ? "COALESCE(s.updated_at,t.created)" : "t.created";
    String accExpr = hasChar ? "COALESCE(c.account_id,0)" : "0";
    String nameExpr = hasChar ? "COALESCE(c.name,'')" : "''";
    String joins =
        (hasStatus ? " LEFT JOIN p9_petition_status s ON s.ticket_id=t.id" : "")
            + (hasChar ? " LEFT JOIN game_character c ON c.id=t.owner" : "");
    List<Object> params = new ArrayList<>();
    String where = buildPetitionWhere(status, ownerId, accountId, statusExpr, params);
    int total = queryCount(conn, "SELECT COUNT(*) FROM p9_tickets t" + joins + where, params);
    String sql =
        "SELECT t.id,t.owner," + accExpr + "," + nameExpr + ",t.created,t.title,t.content,"
            + "t.category," + statusExpr + "," + resExpr + "," + updExpr
            + " FROM p9_tickets t" + joins + where + " ORDER BY t.id DESC LIMIT ? OFFSET ?";
    List<PetitionDto> items = fetchPetitionRows(conn, sql, params, limit, offset);
    return new PagedResult<>(
        items,
        total,
        limit,
        offset,
        () -> exportPetitionsCsv(items),
        () -> exportPetitionsJson(items, total, limit, offset));
  }

  private static String buildPetitionWhere(
      String status, Long ownerId, Long accountId, String statusExpr, List<Object> params) {
    List<String> clauses = new ArrayList<>();
    if (status != null) {
      clauses.add(statusExpr + "=?");
      params.add(status);
    }
    if (ownerId != null) {
      clauses.add("t.owner=?");
      params.add(ownerId);
    }
    if (accountId != null) {
      clauses.add("c.account_id=?");
      params.add(accountId);
    }
    return clauses.isEmpty() ? "" : " WHERE " + String.join(" AND ", clauses);
  }

  private static List<PetitionDto> fetchPetitionRows(
      Connection conn, String sql, List<Object> params, int limit, int offset) throws SQLException {
    List<PetitionDto> items = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      bindParams(ps, params);
      ps.setInt(params.size() + 1, limit);
      ps.setInt(params.size() + 2, offset);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          items.add(readPetitionDto(rs));
        }
      }
    }
    return List.copyOf(items);
  }

  private static PetitionDto readPetitionDto(ResultSet rs) throws SQLException {
    return new PetitionDto(
        rs.getLong(1),
        rs.getLong(2),
        rs.getLong(3),
        L014InputSanitizer.sanitizeText(rs.getString(4), 120),
        rs.getLong(5),
        L014InputSanitizer.sanitizeText(rs.getString(6), 120),
        L014InputSanitizer.sanitizeText(rs.getString(7), L014InputSanitizer.MAX_DISPLAY_TEXT_LENGTH),
        rs.getInt(8),
        L014InputSanitizer.sanitizeText(rs.getString(9), 32),
        L014InputSanitizer.sanitizeText(rs.getString(10), L014InputSanitizer.MAX_RESOLUTION_NOTE_LENGTH),
        rs.getLong(11));
  }

  private static PagedResult<ReportDto> queryReports(
      Connection conn, Integer category, Long reporterId, int limit, int offset) throws SQLException {
    List<Object> params = new ArrayList<>();
    List<String> clauses = new ArrayList<>();
    if (category != null) {
      clauses.add("category=?");
      params.add(category);
    }
    if (reporterId != null) {
      clauses.add("reporter_id=?");
      params.add(reporterId);
    }
    String where = clauses.isEmpty() ? "" : " WHERE " + String.join(" AND ", clauses);
    int total = queryCount(conn, "SELECT COUNT(*) FROM e2_user_reports" + where, params);
    String sql =
        "SELECT report_id,reporter_id,target_name,category,reason,status,created_at "
            + "FROM e2_user_reports" + where + " ORDER BY report_id DESC LIMIT ? OFFSET ?";
    List<ReportDto> items = fetchReportRows(conn, sql, params, limit, offset);
    return new PagedResult<>(
        items,
        total,
        limit,
        offset,
        () -> exportReportsCsv(items),
        () -> exportReportsJson(items, total, limit, offset));
  }

  private static List<ReportDto> fetchReportRows(
      Connection conn, String sql, List<Object> params, int limit, int offset) throws SQLException {
    List<ReportDto> items = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      bindParams(ps, params);
      ps.setInt(params.size() + 1, limit);
      ps.setInt(params.size() + 2, offset);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          items.add(readReportDto(rs));
        }
      }
    }
    return List.copyOf(items);
  }

  private static ReportDto readReportDto(ResultSet rs) throws SQLException {
    return new ReportDto(
        rs.getLong(1),
        rs.getLong(2),
        L014InputSanitizer.sanitizeText(rs.getString(3), 120),
        rs.getInt(4),
        L014InputSanitizer.sanitizeText(rs.getString(5), L014InputSanitizer.MAX_DISPLAY_TEXT_LENGTH),
        L014InputSanitizer.sanitizeText(rs.getString(6), 32),
        rs.getLong(7));
  }

  private static TicketState loadTicketState(Connection conn, long ticketId) throws SQLException {
    if (!L014PetitionStoreSupport.tableExists(conn, "p9_tickets")) {
      throw new IllegalArgumentException("Petition not found: " + ticketId);
    }
    String sql =
        "SELECT t.id, t.owner, COALESCE(s.status,'OPEN'), COALESCE(s.resolution,''), "
            + "COALESCE(s.updated_at, t.created) "
            + "FROM p9_tickets t LEFT JOIN p9_petition_status s ON s.ticket_id=t.id WHERE t.id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ticketId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Petition not found: " + ticketId);
        }
        return new TicketState(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getLong(5));
      }
    }
  }

  private static int upsertPetitionStatus(
      Connection conn, long ticketId, String newStatus, String note, long now) throws SQLException {
    String sql =
        "INSERT INTO p9_petition_status(ticket_id,status,resolution,updated_at) VALUES(?,?,?,?) "
            + "ON CONFLICT(ticket_id) DO UPDATE SET status=excluded.status,"
            + "resolution=excluded.resolution,updated_at=excluded.updated_at "
            + "WHERE p9_petition_status.status!='CLOSED'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ticketId);
      ps.setString(2, newStatus);
      ps.setString(3, note);
      ps.setLong(4, now);
      return ps.executeUpdate();
    }
  }

  private static long insertAudit(
      Connection conn,
      long ticketId,
      long gmAccountId,
      String prevStatus,
      String newStatus,
      String note,
      long now)
      throws SQLException {
    String sql =
        "INSERT INTO l014_gm_petition_audit"
            + "(ticket_id,gm_account_id,previous_status,new_status,resolution_note,resolved_at) "
            + "VALUES(?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ticketId);
      ps.setLong(2, gmAccountId);
      ps.setString(3, prevStatus);
      ps.setString(4, newStatus);
      ps.setString(5, note);
      ps.setLong(6, now);
      ps.executeUpdate();
    }
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void upsertReceipt(
      Connection conn, long ticketId, long characterId, String note, long now) throws SQLException {
    String sql =
        "INSERT INTO l014_petition_receipt(ticket_id,character_id,gm_note,resolved_at,delivered_at) "
            + "VALUES(?,?,?,?,NULL) "
            + "ON CONFLICT(ticket_id) DO UPDATE SET gm_note=excluded.gm_note,"
            + "resolved_at=excluded.resolved_at,delivered_at=NULL "
            + "WHERE l014_petition_receipt.delivered_at IS NULL";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ticketId);
      ps.setLong(2, characterId);
      ps.setString(3, note);
      ps.setLong(4, now);
      ps.executeUpdate();
    }
  }

  private static ResolutionResult alreadyClosedResult(TicketState state, long gmAccountId) {
    return new ResolutionResult(
        state.ticketId(), state.ownerCharacterId(), gmAccountId, "CLOSED",
        "CLOSED", state.resolution(), state.updatedAt(), 0L, true);
  }

  private static PagedResult<PetitionDto> emptyPetitionPage(int limit, int offset) {
    return new PagedResult<>(
        List.of(),
        0,
        limit,
        offset,
        () -> exportPetitionsCsv(List.of()),
        () -> exportPetitionsJson(List.of(), 0, limit, offset));
  }

  private static PagedResult<ReportDto> emptyReportPage(int limit, int offset) {
    return new PagedResult<>(
        List.of(),
        0,
        limit,
        offset,
        () -> exportReportsCsv(List.of()),
        () -> exportReportsJson(List.of(), 0, limit, offset));
  }

  private static void validatePagination(Database db, int limit, int offset) {
    if (db == null || limit <= 0 || limit > MAX_PAGE_LIMIT || offset < 0) {
      throw new IllegalArgumentException("Invalid pagination parameters");
    }
  }

  private static void validateOptionalPositiveId(Long id, String fieldName) {
    if (id != null && id <= 0) {
      throw new IllegalArgumentException("Invalid " + fieldName);
    }
  }

  private static String normalizeQueryStatus(String status) {
    if (status == null || status.isBlank()) {
      return null;
    }
    String normalized = status.trim().toUpperCase(Locale.ROOT);
    if (!VALID_QUERY_STATUSES.contains(normalized)) {
      throw new IllegalArgumentException("Invalid petition status filter: " + status);
    }
    return normalized;
  }

  private static String normalizeResolveStatus(String status) {
    if (status == null || status.isBlank()) {
      throw new IllegalArgumentException("Target status is required");
    }
    String normalized = status.trim().toUpperCase(Locale.ROOT);
    if (!VALID_RESOLVE_STATUSES.contains(normalized)) {
      throw new IllegalArgumentException("Invalid resolution status: " + status);
    }
    return normalized;
  }

  private static int queryCount(Connection conn, String sql, List<Object> params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      bindParams(ps, params);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void bindParams(PreparedStatement ps, List<Object> params) throws SQLException {
    for (int i = 0; i < params.size(); i++) {
      ps.setObject(i + 1, params.get(i));
    }
  }
}
