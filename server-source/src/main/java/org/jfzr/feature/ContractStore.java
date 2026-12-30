/* 【模块职责】管理人物契约从有效、到期，到最终移除的状态流转。
 * 【上游入口与下游输出】向契约面板提供新建、变更与列表，回执始终返回真实持久状态。
 * 【线程模型与不变量】更新与回执在同一 SQLite 写事务完成；重放不改变上次变更时间。
 * 【安全修改指南】重新授权才开启新周期；保留先到期后移除，以及移除后的迟到通知回归。 */
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.feature.ContractAndLuckyService.ActionResult;
import org.jfzr.feature.ContractAndLuckyService.ContractRow;
import static org.jfzr.feature.ContractAndLuckyService.OP_CONTRACT_EXPIRED;
import static org.jfzr.feature.ContractAndLuckyService.OP_CONTRACT_REMOVE;
import static org.jfzr.feature.ContractAndLuckyService.OP_ITEM_PERIOD_EXPIRED;
import static org.jfzr.feature.ContractAndLuckyService.OP_ITEM_PERIOD_REMOVE;
import static org.jfzr.feature.ContractAndLuckyService.ensureSchema;
import static org.jfzr.feature.ContractAndLuckyService.requireWrite;
import static org.jfzr.feature.ContractAndLuckyService.tableExists;

final class ContractStore {
  private ContractStore() {}

  static boolean create(Database db, long characterId, String contractId,
      String kind, long expiresAt, long nowEpoch) throws SQLException {
    if (characterId <= 0L || contractId == null || contractId.isBlank() || expiresAt <= nowEpoch) {
      return false;
    }
    String safeKind = kind == null || kind.isBlank() ? "CONTRACT" : kind;
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      ensureSchema(conn);
      requireWrite(conn, "create contract",
          "INSERT INTO e2_contracts(character_id,contract_id,kind,status,expires_at,updated_at)"
              + " VALUES(?,?,?,'ACTIVE',?,?) ON CONFLICT(character_id,contract_id) DO UPDATE SET"
              + " kind=excluded.kind,status='ACTIVE',expires_at=excluded.expires_at,"
              + "updated_at=excluded.updated_at",
          characterId, contractId, safeKind, expiresAt, nowEpoch);
      verifyStored(conn, characterId, contractId,
          new StoredContract(safeKind, "ACTIVE", expiresAt, nowEpoch));
      tx.commit();
      return true;
    }
  }

  static ActionResult transition(Database db, long characterId, int opcode, String contractId, long nowEpoch)
      throws SQLException {
    if (characterId <= 0L || contractId == null || contractId.isBlank()) {
      return new ActionResult(false, "invalid_contract", Map.of());
    }
    String requested = switch (opcode) {
      case OP_CONTRACT_EXPIRED, OP_ITEM_PERIOD_EXPIRED -> "EXPIRED";
      case OP_CONTRACT_REMOVE, OP_ITEM_PERIOD_REMOVE -> "REMOVED";
      default -> "";
    };
    if (requested.isEmpty()) {
      return new ActionResult(false, "unsupported", Map.of());
    }
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      ensureSchema(conn);
      var previous = stored(conn, characterId, contractId);
      if (previous == null) {
        tx.commit();
        return new ActionResult(false, "not_found", Map.of("ContractId", contractId));
      }
      String actual = previous.status();
      if (canTransition(actual, requested)) {
        requireWrite(conn, "transition contract",
            "UPDATE e2_contracts SET status=?,updated_at=? WHERE character_id=? AND contract_id=? AND status=?",
            requested, nowEpoch, characterId, contractId, actual);
        verifyStored(conn, characterId, contractId,
            new StoredContract(previous.kind(), requested, previous.expiry(), nowEpoch));
        actual = requested;
      }
      tx.commit();
      return new ActionResult(true, actual, Map.of("ContractId", contractId, "Status", actual));
    }
  }

  private static boolean canTransition(String actual, String requested) {
    return "ACTIVE".equals(actual) || ("EXPIRED".equals(actual) && "REMOVED".equals(requested));
  }

  private record StoredContract(String kind, String status, long expiry, long changedAt) {}

  private static StoredContract stored(Connection conn, long characterId, String contractId) throws SQLException {
    try (var query = conn.prepareStatement(
        "SELECT kind,status,expires_at,updated_at FROM e2_contracts WHERE character_id=? AND contract_id=?")) {
      query.setLong(1, characterId);
      query.setString(2, contractId);
      try (var rows = query.executeQuery()) {
        return rows.next()
            ? new StoredContract(rows.getString(1), rows.getString(2), rows.getLong(3), rows.getLong(4))
            : null;
      }
    }
  }

  private static void verifyStored(Connection conn, long characterId, String contractId,
      StoredContract expected) throws SQLException {
    if (!expected.equals(stored(conn, characterId, contractId))) {
      throw new SQLException("Contract was not saved exactly: " + contractId);
    }
  }

  static List<ContractRow> list(Database db, long characterId, long nowEpoch)
      throws SQLException {
    try (Connection conn = db.open()) {
      if (!tableExists(conn, "e2_contracts")) {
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
