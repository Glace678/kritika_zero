// 【模块职责】为 AdminControlPlane 提供 L014 工单/举报的薄契约适配门面，统一只读开关、RBAC、403 错误映射与 AdminSupport.json 兼容转换。
// 【上游入口与下游输出】上游由 AdminControlPlane.dispatch(HttpExchange) 委托调用；下游调用 L014GmPetitionService 并返回 BridgeResponse(status, Map)。
// 【线程模型与不变量】无共享可变状态，线程安全；拒绝 VIEWER 写操作与越权全服读，只读控制台拒绝一切写操作，鉴权失败一律返回 403 而非 500。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更权限规则或响应字段后，运行 L014WiringContractCompileTest 与 L014GmPetitionWorkbenchTest。

package org.jfzr.expansion.l014;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.expansion.l014.L014GmPetitionService.PagedResult;
import org.jfzr.expansion.l014.L014GmPetitionService.PetitionDto;
import org.jfzr.expansion.l014.L014GmPetitionService.ReportDto;
import org.jfzr.expansion.l014.L014GmPetitionService.ResolutionResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Thin host-contract adapter bridging {@code org.jfzr.admin.AdminControlPlane} to {@link
 * L014GmPetitionService}.
 *
 * <p>Because {@code AdminAuth.Login} and {@code AdminAuth.Role} are package-private in {@code
 * org.jfzr.admin}, this facade accepts role names ({@code user.role().name()}) or {@link
 * AdminRole}, enforces read-only and RBAC guards fail-closed, converts service records into
 * standard {@code Map}/{@code List} structures compatible with {@code AdminSupport.json(...)}, and
 * maps authorization failures to HTTP 403 instead of HTTP 500.
 */
public final class L014AdminBridgeAdapter {
  private static final Logger LOG = LoggerFactory.getLogger(L014AdminBridgeAdapter.class);
  private static final int DEFAULT_LIMIT = 50;
  private static final int DEFAULT_OFFSET = 0;

  /** Mirrors {@code org.jfzr.admin.AdminAuth.Role} without crossing package-private boundaries. */
  public enum AdminRole {
    SUPER_ADMIN,
    GM_OPERATOR,
    VIEWER;

    public static AdminRole parseOrNull(String roleName) {
      if (roleName == null || roleName.isBlank()) {
        return null;
      }
      return switch (roleName.strip().toUpperCase(Locale.ROOT)) {
        case "SUPER_ADMIN" -> SUPER_ADMIN;
        case "GM_OPERATOR" -> GM_OPERATOR;
        case "VIEWER" -> VIEWER;
        default -> null;
      };
    }

    public boolean canReadPrivilegedPetitions() {
      return this == SUPER_ADMIN || this == GM_OPERATOR;
    }

    public boolean canResolvePetitions() {
      return this == SUPER_ADMIN || this == GM_OPERATOR;
    }
  }

  /**
   * Standard HTTP response envelope directly passable to {@code AdminControlPlane.reply(exchange,
   * res.status(), res.body())}.
   */
  public record BridgeResponse(int status, Map<String, Object> body) {
    public static BridgeResponse ok(Map<String, Object> body) {
      return new BridgeResponse(200, body);
    }

    public static BridgeResponse denied(String reason) {
      Map<String, Object> map = new LinkedHashMap<>();
      map.put("error", "access_denied");
      if (reason != null && !reason.isBlank()) {
        map.put("reason", reason);
      }
      return new BridgeResponse(403, map);
    }

    public static BridgeResponse badRequest(String reason) {
      Map<String, Object> map = new LinkedHashMap<>();
      map.put("error", "invalid_request");
      if (reason != null && !reason.isBlank()) {
        map.put("reason", reason);
      }
      return new BridgeResponse(400, map);
    }

    public static BridgeResponse unavailable() {
      return new BridgeResponse(500, Map.of("error", "unavailable"));
    }
  }

  private L014AdminBridgeAdapter() {}

  public static BridgeResponse listPetitions(
      Database db, String roleName, Map<String, String> query) {
    return listPetitions(db, AdminRole.parseOrNull(roleName), query);
  }

  public static BridgeResponse listPetitions(
      Database db, AdminRole role, Map<String, String> query) {
    if (role == null || !role.canReadPrivilegedPetitions()) {
      return BridgeResponse.denied("insufficient_role");
    }
    if (db == null) {
      return BridgeResponse.badRequest("missing_database");
    }
    Map<String, String> safeQuery = query == null ? Map.of() : query;
    try {
      String status = blankToNull(safeQuery.get("status"));
      Long ownerId = parseOptionalLong(safeQuery.get("ownerId"), "ownerId");
      Long accountId = parseOptionalLong(safeQuery.get("accountId"), "accountId");
      int limit = parseIntOrDefault(safeQuery.get("limit"), DEFAULT_LIMIT, "limit");
      int offset = parseIntOrDefault(safeQuery.get("offset"), DEFAULT_OFFSET, "offset");
      PagedResult<PetitionDto> result =
          L014GmPetitionService.listPetitions(db, status, ownerId, accountId, limit, offset);
      return BridgeResponse.ok(toPetitionPageMap(result));
    } catch (SecurityException ex) {
      return BridgeResponse.denied("unauthorized");
    } catch (IllegalArgumentException ex) {
      return BridgeResponse.badRequest(ex.getMessage());
    } catch (Exception ex) {
      LOG.warn("[L014-Admin] listPetitions failed", ex);
      return BridgeResponse.unavailable();
    }
  }

  public static BridgeResponse listReports(
      Database db, String roleName, Map<String, String> query) {
    return listReports(db, AdminRole.parseOrNull(roleName), query);
  }

  public static BridgeResponse listReports(
      Database db, AdminRole role, Map<String, String> query) {
    if (role == null || !role.canReadPrivilegedPetitions()) {
      return BridgeResponse.denied("insufficient_role");
    }
    if (db == null) {
      return BridgeResponse.badRequest("missing_database");
    }
    Map<String, String> safeQuery = query == null ? Map.of() : query;
    try {
      Integer category = parseOptionalInt(safeQuery.get("category"), "category");
      Long reporterId = parseOptionalLong(safeQuery.get("reporterId"), "reporterId");
      int limit = parseIntOrDefault(safeQuery.get("limit"), DEFAULT_LIMIT, "limit");
      int offset = parseIntOrDefault(safeQuery.get("offset"), DEFAULT_OFFSET, "offset");
      PagedResult<ReportDto> result =
          L014GmPetitionService.listReports(db, category, reporterId, limit, offset);
      return BridgeResponse.ok(toReportPageMap(result));
    } catch (SecurityException ex) {
      return BridgeResponse.denied("unauthorized");
    } catch (IllegalArgumentException ex) {
      return BridgeResponse.badRequest(ex.getMessage());
    } catch (Exception ex) {
      LOG.warn("[L014-Admin] listReports failed", ex);
      return BridgeResponse.unavailable();
    }
  }

  /**
   * Resolves a petition using the authenticated console actor login ({@code user.user()}), role
   * name ({@code user.role().name()}), and write-mode flag ({@code gm != null}).
   */
  public static BridgeResponse resolvePetition(
      Database db,
      String actorLogin,
      String roleName,
      boolean writesEnabled,
      Map<String, String> body) {
    return resolvePetition(db, actorLogin, AdminRole.parseOrNull(roleName), writesEnabled, body);
  }

  public static BridgeResponse resolvePetition(
      Database db,
      String actorLogin,
      AdminRole role,
      boolean writesEnabled,
      Map<String, String> body) {
    if (!writesEnabled) {
      return BridgeResponse.denied("read_only_console");
    }
    if (role == null || !role.canResolvePetitions()) {
      return BridgeResponse.denied("insufficient_role");
    }
    if (db == null) {
      return BridgeResponse.badRequest("missing_database");
    }
    Map<String, String> safeBody = body == null ? Map.of() : body;
    try {
      long gmAccountId = resolveGmAccountId(db, actorLogin, safeBody);
      if (gmAccountId <= 0L) {
        return BridgeResponse.denied("gm_account_not_found");
      }
      return resolvePetitionWithVerifiedGate(db, gmAccountId, safeBody);
    } catch (SecurityException ex) {
      return BridgeResponse.denied("gm_authority_denied");
    } catch (IllegalArgumentException ex) {
      return BridgeResponse.badRequest(ex.getMessage());
    } catch (Exception ex) {
      LOG.warn("[L014-Admin] resolvePetition failed actor={}", actorLogin, ex);
      return BridgeResponse.unavailable();
    }
  }

  /** Overload when the caller has already resolved a numeric GM account ID. */
  public static BridgeResponse resolvePetition(
      Database db,
      long gmAccountId,
      AdminRole role,
      boolean writesEnabled,
      Map<String, String> body) {
    if (!writesEnabled) {
      return BridgeResponse.denied("read_only_console");
    }
    if (role == null || !role.canResolvePetitions()) {
      return BridgeResponse.denied("insufficient_role");
    }
    if (db == null) {
      return BridgeResponse.badRequest("missing_database");
    }
    if (gmAccountId <= 0L) {
      return BridgeResponse.denied("gm_account_not_found");
    }
    try {
      return resolvePetitionWithVerifiedGate(db, gmAccountId, body == null ? Map.of() : body);
    } catch (SecurityException ex) {
      return BridgeResponse.denied("gm_authority_denied");
    } catch (IllegalArgumentException ex) {
      return BridgeResponse.badRequest(ex.getMessage());
    } catch (Exception ex) {
      LOG.warn("[L014-Admin] resolvePetition failed gmAccountId={}", gmAccountId, ex);
      return BridgeResponse.unavailable();
    }
  }

  /** Converts {@link PagedResult} of petitions into an {@code AdminSupport.json}-safe Map. */
  public static Map<String, Object> toPetitionPageMap(PagedResult<PetitionDto> result) {
    List<Map<String, Object>> items = new ArrayList<>(result.items().size());
    for (PetitionDto dto : result.items()) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("ticketId", dto.ticketId());
      row.put("ownerCharacterId", dto.ownerCharacterId());
      row.put("accountId", dto.accountId());
      row.put("ownerName", dto.ownerName());
      row.put("createdAt", dto.createdAt());
      row.put("title", dto.title());
      row.put("content", dto.content());
      row.put("category", dto.category());
      row.put("status", dto.status());
      row.put("resolution", dto.resolution());
      row.put("updatedAt", dto.updatedAt());
      items.add(row);
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("items", items);
    out.put("totalCount", result.totalCount());
    out.put("limit", result.limit());
    out.put("offset", result.offset());
    out.put("csvExport", result.csvExport());
    return out;
  }

  /** Converts {@link PagedResult} of reports into an {@code AdminSupport.json}-safe Map. */
  public static Map<String, Object> toReportPageMap(PagedResult<ReportDto> result) {
    List<Map<String, Object>> items = new ArrayList<>(result.items().size());
    for (ReportDto dto : result.items()) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("reportId", dto.reportId());
      row.put("reporterId", dto.reporterId());
      row.put("targetName", dto.targetName());
      row.put("category", dto.category());
      row.put("reason", dto.reason());
      row.put("status", dto.status());
      row.put("createdAt", dto.createdAt());
      items.add(row);
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("items", items);
    out.put("totalCount", result.totalCount());
    out.put("limit", result.limit());
    out.put("offset", result.offset());
    out.put("csvExport", result.csvExport());
    return out;
  }

  /** Converts {@link ResolutionResult} into an {@code AdminSupport.json}-safe Map. */
  public static Map<String, Object> toResolutionMap(ResolutionResult result) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("ticketId", result.ticketId());
    out.put("characterId", result.characterId());
    out.put("gmAccountId", result.gmAccountId());
    out.put("previousStatus", result.previousStatus());
    out.put("newStatus", result.newStatus());
    out.put("resolutionNote", result.resolutionNote());
    out.put("resolvedAt", result.resolvedAt());
    out.put("auditId", result.auditId());
    out.put("alreadyResolved", result.alreadyResolved());
    return out;
  }

  private static BridgeResponse resolvePetitionWithVerifiedGate(
      Database db, long gmAccountId, Map<String, String> body) throws SQLException {
    long ticketId = parseRequiredPositiveLong(body.get("ticketId"), "ticketId");
    String newStatus = body.get("newStatus");
    String resolutionNote = body.get("resolutionNote");
    ResolutionResult resolved =
        L014GmPetitionService.resolvePetition(db, gmAccountId, ticketId, newStatus, resolutionNote);
    return BridgeResponse.ok(toResolutionMap(resolved));
  }

  private static long resolveGmAccountId(
      Database db, String actorLogin, Map<String, String> body) throws SQLException {
    if (actorLogin != null && !actorLogin.isBlank()) {
      long byLogin = lookupActiveAccountId(db, actorLogin.strip());
      if (byLogin > 0L) {
        return byLogin;
      }
    }
    Long fromBody = parseOptionalLong(body.get("gmAccountId"), "gmAccountId");
    return fromBody != null && fromBody > 0L ? fromBody : 0L;
  }

  private static long lookupActiveAccountId(Database db, String login) throws SQLException {
    try (Connection conn = db.open()) {
      if (!L014PetitionStoreSupport.tableExists(conn, "account")) {
        return 0L;
      }
      try (PreparedStatement ps =
          conn.prepareStatement(
              "SELECT id FROM account WHERE LOWER(login)=LOWER(?) AND banned=0 LIMIT 1")) {
        ps.setString(1, login);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getLong(1) : 0L;
        }
      }
    }
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value.strip();
  }

  private static Long parseOptionalLong(String raw, String field) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    try {
      return Long.parseLong(raw.strip());
    } catch (NumberFormatException ex) {
      throw new IllegalArgumentException("Invalid integer field: " + field);
    }
  }

  private static Integer parseOptionalInt(String raw, String field) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    try {
      return Integer.parseInt(raw.strip());
    } catch (NumberFormatException ex) {
      throw new IllegalArgumentException("Invalid integer field: " + field);
    }
  }

  private static int parseIntOrDefault(String raw, int fallback, String field) {
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      return Integer.parseInt(raw.strip());
    } catch (NumberFormatException ex) {
      throw new IllegalArgumentException("Invalid integer field: " + field);
    }
  }

  private static long parseRequiredPositiveLong(String raw, String field) {
    Long parsed = parseOptionalLong(raw, field);
    if (parsed == null || parsed <= 0L) {
      throw new IllegalArgumentException("Missing or non-positive field: " + field);
    }
    return parsed;
  }
}
