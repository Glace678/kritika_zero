/* 【模块职责】管理人物契约从有效、到期，到最终移除的状态流转。
 * 【上游入口与下游输出】向契约面板提供新建、变更与列表，回执始终返回真实持久状态。
 * 【线程模型与不变量】更新与回执在同一 SQLite 写事务完成；重放不改变上次变更时间。
 * 【安全修改指南】重新授权才开启新周期；保留先到期后移除，以及移除后的迟到通知回归。 */
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.ContractAndLuckyService.ActionResult;
import org.jfzr.feature.ContractAndLuckyService.ContractRow;
import static org.jfzr.feature.ContractAndLuckyService.OP_CONTRACT_EXPIRED;
import static org.jfzr.feature.ContractAndLuckyService.OP_CONTRACT_REMOVE;
import static org.jfzr.feature.ContractAndLuckyService.OP_ITEM_PERIOD_EXPIRED;
import static org.jfzr.feature.ContractAndLuckyService.OP_ITEM_PERIOD_REMOVE;
import static org.jfzr.feature.ContractAndLuckyService.ensureSchema;
import static org.jfzr.feature.ContractAndLuckyService.exec;
import static org.jfzr.feature.ContractAndLuckyService.requireWrite;

final class ContractStore {
  private static final String CONTRACT_KIND_CLAUSE = "UPPER(kind) <> 'ITEM_PERIOD'";
  private static final String ITEM_PERIOD_KIND_CLAUSE = "UPPER(kind) IN ('ITEM_PERIOD', 'EVENT')";
  private static final String NOBLE_MEMBERSHIP_CONTRACT_ID = "contract_noble_membership";
  private static final DateTimeFormatter VIP_EXPIRE_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  private record StoredContract(String status, String kind, long expiresAt, long changedAt) {}

  private ContractStore() {}

  static boolean create(Database db, long characterId, String contractId,
      String kind, long expiresAt, long nowEpoch) throws SQLException {
    if (characterId <= 0L || contractId == null || contractId.isBlank() || expiresAt <= nowEpoch) {
      return false;
    }
    String normalizedId = contractId.trim();
    String safeKind = kind == null || kind.isBlank() ? "CONTRACT" : kind.trim();
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      ensureSchema(conn);
      StoredContract previous = loadContract(conn, characterId, normalizedId);
      boolean renewal = previous != null && "ACTIVE".equals(previous.status());
      String storedKind = renewal ? previous.kind() : safeKind;
      long expiry = renewal ? Math.max(previous.expiresAt(), expiresAt) : expiresAt;
      requireWrite(conn, "create contract",
          "INSERT INTO e2_contracts(character_id,contract_id,kind,status,expires_at,updated_at)"
              + " VALUES(?,?,?,'ACTIVE',?,?) ON CONFLICT(character_id,contract_id) DO UPDATE SET"
              + " kind=excluded.kind,status='ACTIVE',expires_at=excluded.expires_at,updated_at=excluded.updated_at",
          characterId, normalizedId, storedKind, expiry, nowEpoch);
      verifyStored(conn, characterId, normalizedId, new StoredContract("ACTIVE", storedKind, expiry, nowEpoch));
      tx.commit();
      return true;
    }
  }

  static long extend(Database db, long characterId, String contractId,
      String kind, long durationSec, long nowEpoch) throws SQLException {
    if (db == null || characterId <= 0L || contractId == null || contractId.isBlank() || durationSec <= 0L) {
      return 0L;
    }
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      long expiresAt = extendInTx(conn, characterId, contractId, kind, durationSec, nowEpoch);
      if (expiresAt <= 0L) {
        return 0L;
      }
      tx.commit();
      return expiresAt;
    }
  }

  static long extendInTx(Connection conn, long characterId, String contractId,
      String kind, long durationSec, long nowEpoch) throws SQLException {
    if (conn == null || characterId <= 0L || contractId == null || contractId.isBlank() || durationSec <= 0L) {
      return 0L;
    }
    ensureSchema(conn);
    long baseEpoch = readActiveBaseEpoch(conn, characterId, contractId, nowEpoch);
    long newExpiresAt = Math.addExact(baseEpoch, durationSec);
    String safeKind = kind == null || kind.isBlank() ? "CONTRACT" : kind;
    requireWrite(conn, "extend contract", "INSERT INTO e2_contracts(character_id,contract_id,kind,status,expires_at,updated_at)"
        + " VALUES(?,?,?,'ACTIVE',?,?) ON CONFLICT(character_id,contract_id) DO UPDATE SET"
        + " kind=excluded.kind,status='ACTIVE',expires_at=excluded.expires_at,updated_at=excluded.updated_at",
        characterId, contractId, safeKind, newExpiresAt, nowEpoch);
    verifyStored(conn, characterId, contractId, new StoredContract("ACTIVE", safeKind, newExpiresAt, nowEpoch));
    return newExpiresAt;
  }

  private static long readActiveBaseEpoch(
      Connection conn, long characterId, String contractId, long nowEpoch) throws SQLException {
    String sql = "SELECT status, expires_at FROM e2_contracts WHERE character_id=? AND contract_id=?";
    try (var query = conn.prepareStatement(sql)) {
      query.setLong(1, characterId);
      query.setString(2, contractId);
      try (var rows = query.executeQuery()) {
        if (rows.next() && "ACTIVE".equals(rows.getString(1))) {
          long existing = rows.getLong(2);
          if (existing > nowEpoch) {
            return existing;
          }
        }
      }
    }
    return nowEpoch;
  }

  static ActionResult transition(Database db, long characterId, int opcode, String contractId, long nowEpoch)
      throws SQLException {
    if (characterId <= 0L || contractId == null || contractId.isBlank()) {
      return new ActionResult(false, "invalid_contract", Map.of());
    }
    String normalizedId = contractId.trim();
    String requested = switch (opcode) {
      case OP_CONTRACT_EXPIRED, OP_ITEM_PERIOD_EXPIRED -> "EXPIRED";
      case OP_CONTRACT_REMOVE, OP_ITEM_PERIOD_REMOVE -> "REMOVED";
      default -> "";
    };
    if (requested.isEmpty()) {
      return new ActionResult(false, "unsupported", Map.of());
    }
    boolean itemPeriodOp = opcode == OP_ITEM_PERIOD_EXPIRED || opcode == OP_ITEM_PERIOD_REMOVE;
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      ensureSchema(conn);
      StoredContract previous = loadContract(conn, characterId, normalizedId);
      if (!isTransitionDue(previous, itemPeriodOp, requested, nowEpoch)) {
        return resolveNoOp(previous, itemPeriodOp, requested, normalizedId, nowEpoch);
      }
      if (applyTransition(conn, characterId, normalizedId, requested, itemPeriodOp, nowEpoch) != 1) {
        throw new SQLException("Contract transition was not persisted");
      }
      verifyStored(conn, characterId, normalizedId,
          new StoredContract(requested, previous.kind(), previous.expiresAt(), nowEpoch));
      revokeShopEntitlementsInTx(conn, characterId, normalizedId, nowEpoch);
      tx.commit();
      return new ActionResult(true, requested, Map.of("ContractId", normalizedId, "Status", requested));
    }
  }

  private static boolean isTransitionDue(StoredContract previous, boolean itemPeriodOp, String requested, long now) {
    if (previous == null || !isKindCompatible(itemPeriodOp, previous.kind())) {
      return false;
    }
    if ("EXPIRED".equals(requested)) {
      return "ACTIVE".equals(previous.status()) && previous.expiresAt() <= now;
    }
    return "ACTIVE".equals(previous.status()) || "EXPIRED".equals(previous.status());
  }

  private static int applyTransition(Connection conn, long characterId, String contractId,
      String requested, boolean itemPeriodOp, long nowEpoch) throws SQLException {
    String kindClause = itemPeriodOp ? ITEM_PERIOD_KIND_CLAUSE : CONTRACT_KIND_CLAUSE;
    if ("EXPIRED".equals(requested)) {
      String sql = "UPDATE e2_contracts SET status='EXPIRED',updated_at=? WHERE character_id=? AND contract_id=?"
          + " AND status='ACTIVE' AND expires_at<=? AND " + kindClause;
      return exec(conn, sql, nowEpoch, characterId, contractId, nowEpoch);
    }
    String sql = "UPDATE e2_contracts SET status='REMOVED',updated_at=? WHERE character_id=? AND contract_id=?"
        + " AND status IN ('ACTIVE','EXPIRED') AND " + kindClause;
    return exec(conn, sql, nowEpoch, characterId, contractId);
  }

  private static void revokeShopEntitlementsInTx(
      Connection conn, long characterId, String contractId, long nowEpoch) throws SQLException {
    long nowMs = Math.multiplyExact(nowEpoch, 1000L);
    if (TradeModels.tableExists(conn, "p12_cashshop_entitlement")) {
      String sql = "UPDATE p12_cashshop_entitlement SET expires_at = MIN(expires_at, ?), updated_at = ?"
          + " WHERE character_id = ? AND product_key = ?";
      exec(conn, sql, nowMs, nowMs, characterId, contractId);
    }
    if (TradeModels.tableExists(conn, "p12_cashshop_quota")) {
      String sql = "UPDATE p12_cashshop_quota SET expires_at = MIN(expires_at, ?), updated_at = ?"
          + " WHERE character_id = ? AND quota_key = ?";
      exec(conn, sql, nowMs, nowMs, characterId, contractId);
    }
    if (NOBLE_MEMBERSHIP_CONTRACT_ID.equals(contractId)) {
      syncAccountVipMembershipAfterRevokeInTx(conn, characterId, nowEpoch);
    }
  }

  private static void syncAccountVipMembershipAfterRevokeInTx(
      Connection conn, long characterId, long nowEpoch) throws SQLException {
    if (!TradeModels.tableExists(conn, "game_character")
        || !TradeModels.tableExists(conn, "account_vip")) {
      return;
    }
    if (!P12EntitlementCatalogGuard.loadColumns(conn, "account_vip").contains("membership_expire")) {
      return;
    }
    long accountId = queryAccountIdForCharacter(conn, characterId);
    if (accountId <= 0L) {
      return;
    }
    long maxRemainingSec = queryMaxActiveNobleMembershipExpireSec(conn, accountId, nowEpoch);
    String nextExpire = maxRemainingSec > 0L
        ? Instant.ofEpochSecond(maxRemainingSec)
            .atZone(DailyGrants.ZONE)
            .toLocalDateTime()
            .format(VIP_EXPIRE_FMT)
        : "";
    exec(conn, "UPDATE account_vip SET membership_expire = ? WHERE account_id = ?", nextExpire, accountId);
  }

  private static long queryAccountIdForCharacter(Connection conn, long characterId) throws SQLException {
    String sql = "SELECT account_id FROM game_character WHERE id = ? LIMIT 1";
    try (var query = conn.prepareStatement(sql)) {
      query.setLong(1, characterId);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static long queryMaxActiveNobleMembershipExpireSec(
      Connection conn, long accountId, long nowEpoch) throws SQLException {
    Set<String> charCols = P12EntitlementCatalogGuard.loadColumns(conn, "game_character");
    String deleteClause = charCols.contains("delete_at") ? " AND gc.delete_at IS NULL" : "";
    String sql = "SELECT MAX(c.expires_at) FROM e2_contracts c"
        + " JOIN game_character gc ON gc.id = c.character_id"
        + " WHERE gc.account_id = ? AND c.contract_id = ? AND c.status = 'ACTIVE' AND c.expires_at > ?"
        + deleteClause;
    try (var query = conn.prepareStatement(sql)) {
      query.setLong(1, accountId);
      query.setString(2, NOBLE_MEMBERSHIP_CONTRACT_ID);
      query.setLong(3, nowEpoch);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static ActionResult resolveNoOp(StoredContract stored, boolean itemPeriodOp,
      String requested, String contractId, long nowEpoch) {
    if (stored == null) {
      return new ActionResult(false, "not_found", Map.of("ContractId", contractId));
    }
    if (!isKindCompatible(itemPeriodOp, stored.kind())) {
      return new ActionResult(false, "kind_mismatch", Map.of("ContractId", contractId, "Kind", stored.kind()));
    }
    if ("EXPIRED".equals(requested) && "ACTIVE".equals(stored.status()) && stored.expiresAt() > nowEpoch) {
      return new ActionResult(false, "not_expired",
          Map.of("ContractId", contractId, "Status", stored.status(), "ExpiresAt", stored.expiresAt()));
    }
    return new ActionResult(true, stored.status(), Map.of("ContractId", contractId, "Status", stored.status()));
  }

  private static boolean isKindCompatible(boolean itemPeriodOp, String storedKind) {
    String upper = storedKind == null ? "" : storedKind.toUpperCase(Locale.ROOT);
    if (itemPeriodOp) {
      return "ITEM_PERIOD".equals(upper) || "EVENT".equals(upper);
    }
    return !"ITEM_PERIOD".equals(upper);
  }

  private static StoredContract loadContract(Connection conn, long characterId, String contractId) throws SQLException {
    String sql = "SELECT status,kind,expires_at,updated_at FROM e2_contracts WHERE character_id=? AND contract_id=?";
    try (var query = conn.prepareStatement(sql)) {
      query.setLong(1, characterId);
      query.setString(2, contractId);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new StoredContract(rows.getString(1), rows.getString(2), rows.getLong(3), rows.getLong(4));
      }
    }
  }

  private static void verifyStored(Connection conn, long characterId, String contractId,
      StoredContract expected) throws SQLException {
    if (!expected.equals(loadContract(conn, characterId, contractId))) {
      throw new SQLException("Contract was not saved exactly: " + contractId);
    }
  }

  static List<ContractRow> list(Database db, long characterId, long nowEpoch)
      throws SQLException {
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "e2_contracts")) {
        return List.of();
      }
      String sql = "SELECT contract_id,kind,status,expires_at FROM e2_contracts"
          + " WHERE character_id=? ORDER BY expires_at ASC, contract_id ASC";
      try (var query = conn.prepareStatement(sql)) {
        query.setLong(1, characterId);
        return readRows(query, nowEpoch);
      }
    }
  }

  private static List<ContractRow> readRows(PreparedStatement query, long nowEpoch) throws SQLException {
    var contracts = new ArrayList<ContractRow>();
    try (var rows = query.executeQuery()) {
      while (rows.next()) {
        String status = rows.getString(3);
        long expiry = rows.getLong(4);
        if ("ACTIVE".equals(status) && expiry <= nowEpoch) {
          status = "EXPIRED";
        }
        contracts.add(new ContractRow(rows.getString(1), rows.getString(2), status, expiry));
      }
    }
    return List.copyOf(contracts);
  }
}
