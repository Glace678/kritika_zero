// 【模块职责】在调用方传入的 SQLite Connection 上直接执行佩戴称号扫描、SAVEPOINT 过期裁剪与 8002 协议帧构建。
// 【上游入口与下游输出】仅由同包 L014TitleSyncCoordinator 调用；复用外层事务与 :memory: 连接，不另建 Database。
// 【线程模型与不变量】无状态工具类；无过期槽位时不发起任何写操作，有过期槽位时通过 SAVEPOINT 兼容外层 WriteTxn。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 L014TitleSyncAndMetaGuardTest 与 L014TitleLifecycleGuardTest。

package org.jfzr.expansion.l014;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.feature.TitleSelection;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RolePartialNativeCodec;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.protocol.RoleSnapshotProjector;

final class L014TitleConnectionSync {
  private static final String PRUNE_SAVEPOINT = "l014_title_prune";

  record RoleIdentity(String accountId, String playerId, int playerSerial) {}

  record ExpiredSlot(int slot, long oid) {}

  record ActiveSlot(
      int slot,
      String titleId,
      long oid,
      long expiresAt,
      boolean permanent,
      Map<String, Double> baseStatus,
      Map<String, Double> periodStatus) {}

  record ConnectionScan(
      List<ActiveSlot> activeSlots,
      List<ExpiredSlot> expiredSlots,
      List<String> expiredIds,
      Map<String, Double> activeBonuses) {}

  private L014TitleConnectionSync() {}

  static ConnectionScan scanSelected(Connection conn, long characterId, long nowSec)
      throws SQLException {
    boolean hasMeta = hasMetaTable(conn);
    var activeSlots = new ArrayList<ActiveSlot>();
    var expiredSlots = new ArrayList<ExpiredSlot>();
    var expiredIds = new ArrayList<String>();
    var bonuses = new TreeMap<String, Double>();
    String sql =
        "SELECT s.slot, t.title_id, t.oid, d.definition_xml"
            + " FROM p4_selected_title s"
            + " JOIN character_quest_title t ON t.oid = s.oid AND t.character_id = s.character_id"
            + " JOIN quest_title_definition d ON d.title_id = t.title_id"
            + " WHERE s.character_id = ? ORDER BY s.slot";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          collectRow(
              conn, hasMeta, characterId, nowSec, rows, activeSlots, expiredSlots, expiredIds, bonuses);
        }
      }
    }
    return new ConnectionScan(
        List.copyOf(activeSlots),
        List.copyOf(expiredSlots),
        List.copyOf(expiredIds),
        Map.copyOf(bonuses));
  }

  static void deleteExpiredSlotsInSavepoint(
      Connection conn, long characterId, List<ExpiredSlot> expiredSlots) throws SQLException {
    executeStatement(conn, "SAVEPOINT " + PRUNE_SAVEPOINT);
    try {
      String sql =
          "DELETE FROM p4_selected_title WHERE character_id = ? AND slot = ? AND oid = ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        for (ExpiredSlot expired : expiredSlots) {
          ps.setLong(1, characterId);
          ps.setInt(2, expired.slot());
          ps.setLong(3, expired.oid());
          ps.executeUpdate();
        }
      }
      executeStatement(conn, "RELEASE SAVEPOINT " + PRUNE_SAVEPOINT);
    } catch (SQLException | RuntimeException failure) {
      try {
        rollbackSavepoint(conn);
      } catch (SQLException rollbackFailure) {
        failure.addSuppressed(rollbackFailure);
      }
      throw failure;
    }
  }

  static Packet encodeSelectedTitlesPacket(
      String accountId, String playerId, List<Map<String, Object>> selectedValues) {
    String safeAccount = accountId == null ? "" : accountId;
    String safePlayer = playerId == null ? "" : playerId;
    byte[] body =
        RolePartialNativeCodec.encode(
            L014TitleSyncCoordinator.OPCODE_SELECTED_TITLES,
            RoleProtocolDefaults.map(
                "AccountId",
                safeAccount,
                "PlayerId",
                safePlayer,
                "SelectedTitles",
                selectedValues));
    return new Packet(L014TitleSyncCoordinator.OPCODE_SELECTED_TITLES, body);
  }

  static List<Map<String, Object>> buildSelectedTitleValues(List<ActiveSlot> activeSlots) {
    var data = new ArrayList<>(RoleProtocolDefaults.emptySelectedTitles());
    for (ActiveSlot detail : activeSlots) {
      if (detail.slot() < 0 || detail.slot() >= data.size()) {
        continue;
      }
      long expirationMicros =
          detail.permanent()
              ? RoleSnapshotProjector.PERMANENT_TITLE_EXPIRATION_MICROS
              : RoleSnapshotProjector.appleMicrosFromEpochSec(detail.expiresAt());
      long periodExpirationMicros = detail.permanent() ? 0L : expirationMicros;
      data.set(
          detail.slot(),
          RoleProtocolDefaults.map(
              "Value",
              RoleProtocolDefaults.map(
                  "TitleId",
                  detail.titleId(),
                  "OidTitle",
                  detail.oid(),
                  "Status",
                  statusEntries(detail.baseStatus()),
                  "EventOptions",
                  List.of(),
                  "PeriodOption",
                  RoleProtocolDefaults.map(
                      "Status",
                      statusEntries(detail.periodStatus()),
                      "EventOptions",
                      List.of(),
                      "ExpirationTime",
                      periodExpirationMicros),
                  "ExpirationTime",
                  expirationMicros)));
    }
    return data;
  }

  static RoleIdentity resolveIdentity(Connection conn, long characterId) throws SQLException {
    String fallbackName = "char_" + characterId;
    int serial = (int) characterId;
    boolean hasName = hasColumn(conn, "game_character", "name");
    boolean hasAccount = hasColumn(conn, "game_character", "account");
    if (!hasName && !hasAccount) {
      return new RoleIdentity("", fallbackName, serial);
    }
    String accountCol = hasAccount ? "account" : "''";
    String nameCol = hasName ? "name" : "''";
    String sql = "SELECT " + accountCol + "," + nameCol + " FROM game_character WHERE id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new RoleIdentity("", fallbackName, serial);
        }
        String account = rs.getString(1);
        String name = rs.getString(2);
        String safeAccount = account == null ? "" : account;
        String safeName = (name == null || name.isBlank()) ? fallbackName : name;
        return new RoleIdentity(safeAccount, safeName, serial);
      }
    }
  }

  private static void collectRow(
      Connection conn,
      boolean hasMeta,
      long characterId,
      long nowSec,
      ResultSet rows,
      List<ActiveSlot> activeSlots,
      List<ExpiredSlot> expiredSlots,
      List<String> expiredIds,
      Map<String, Double> bonuses)
      throws SQLException {
    int slot = rows.getInt(1);
    String titleId = rows.getString(2);
    long oid = rows.getLong(3);
    Long metaExpiresAt = hasMeta ? readMetaExpiry(conn, characterId, titleId) : null;
    TitleSelection.TitleEvaluation eval =
        TitleSelection.evaluateTitle(rows.getString(4), metaExpiresAt, nowSec);
    if (!eval.active()) {
      expiredSlots.add(new ExpiredSlot(slot, oid));
      expiredIds.add(titleId);
      return;
    }
    activeSlots.add(
        new ActiveSlot(
            slot,
            titleId,
            oid,
            eval.expiresAt(),
            eval.expiresAt() == 0L,
            eval.baseStatus(),
            eval.periodStatus()));
    eval.baseStatus().forEach((key, value) -> bonuses.merge(key, value, Double::sum));
    eval.periodStatus().forEach((key, value) -> bonuses.merge(key, value, Double::sum));
  }

  private static List<Map<String, Object>> statusEntries(Map<String, Double> status) {
    if (status == null || status.isEmpty()) {
      return List.of();
    }
    return new TreeMap<>(status)
        .entrySet().stream()
            .map(entry -> RoleProtocolDefaults.map("Key", entry.getKey(), "Value", entry.getValue()))
            .toList();
  }

  private static void rollbackSavepoint(Connection conn) throws SQLException {
    executeStatement(conn, "ROLLBACK TO SAVEPOINT " + PRUNE_SAVEPOINT);
    executeStatement(conn, "RELEASE SAVEPOINT " + PRUNE_SAVEPOINT);
  }

  private static void executeStatement(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static boolean hasMetaTable(Connection conn) throws SQLException {
    String sql =
        "SELECT 1 FROM sqlite_schema WHERE name = 'character_quest_title_meta' COLLATE NOCASE"
            + " AND type IN ('table', 'view')";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next();
    }
  }

  private static Long readMetaExpiry(Connection conn, long characterId, String titleId)
      throws SQLException {
    String sql =
        "SELECT expires_at FROM character_quest_title_meta"
            + " WHERE character_id = ? AND title_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, titleId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : null;
      }
    }
  }

  private static boolean hasColumn(Connection conn, String table, String column)
      throws SQLException {
    String sql = "SELECT 1 FROM pragma_table_info('" + table + "') WHERE name=? COLLATE NOCASE";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, column);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}
