// 【模块职责】提供存仓装备真实 item_serial 读取、p12_equipment_given_name 迁移守恒校验与取仓防合并保护胶囊。
// 【上游入口与下游输出】供 BankItemTransfers/BankService 在既有 JDBC 事务连接内调用，读写 p12_equipment_given_name 与 p8_bank_item_ext_attr。
// 【线程模型与不变量】所有方法均在调用方事务连接内执行且不提交/回滚；存仓前后命名记录总数严格守恒，兼容无 item_serial 旧表降级为 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改编码或守恒语义后运行 L087_BankDepositSerialBugTest 核对未绑定、已绑定与取仓防合并断言。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Pure transactional guard capsule for L087 bank deposit/withdrawal {@code item_serial} metadata
 * conservation ({@code p12_equipment_given_name} <-> {@code p8_bank_item_ext_attr}).
 */
public final class L087_BankSerialMetadataGuard {
  public static final String GIVEN_NAME_TABLE = "p12_equipment_given_name";
  public static final String BANK_EXT_ATTR_TABLE = "p8_bank_item_ext_attr";
  private static final String INVENTORY_TABLE = "character_inventory";
  private static final String BANK_ITEM_TABLE = "p8_bank_item";

  /** Equipment given-name metadata row keyed by real {@code item_serial}. */
  public record GivenNameRecord(long itemSerial, String givenName, long updatedAt) {}

  /** Conservation snapshot counting given-name rows across equipment table and bank backup table. */
  public record ConservationSnapshot(int equipTableCount, int bankBackupCount) {
    public int totalCount() {
      return Math.addExact(equipTableCount, bankBackupCount);
    }
  }

  private L087_BankSerialMetadataGuard() {}

  /**
   * Reads the real {@code item_serial} for a bag instance. Falls back to {@code 0L} when legacy
   * {@code character_inventory} schemas lack the {@code item_serial} column.
   */
  public static long readRealItemSerial(Connection conn, long characterId, long instanceId)
      throws SQLException {
    requireConnection(conn);
    if (characterId <= 0L || instanceId <= 0L) {
      throw new IllegalArgumentException("Invalid character or inventory instance id");
    }
    if (!hasTableColumn(conn, INVENTORY_TABLE, "item_serial")) {
      return 0L;
    }
    String sql =
        "SELECT COALESCE(item_serial,0) FROM character_inventory WHERE id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  /**
   * Reads the real {@code item_serial} for an unequipped bag slot. Falls back to {@code 0L} on
   * legacy schemas lacking {@code item_serial}.
   */
  public static long readRealItemSerialBySlot(
      Connection conn, long characterId, int tab, int slot) throws SQLException {
    requireConnection(conn);
    if (characterId <= 0L || tab < 0 || slot < 0) {
      throw new IllegalArgumentException("Invalid bag slot coordinates");
    }
    if (!hasTableColumn(conn, INVENTORY_TABLE, "item_serial")) {
      return 0L;
    }
    String sql =
        "SELECT COALESCE(item_serial,0) FROM character_inventory "
            + "WHERE character_id=? AND equipped=0 AND tab=? AND slot_index=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, tab);
      ps.setInt(3, slot);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  /**
   * Reads {@code p12_equipment_given_name} using the item's real {@code item_serial}. Returns
   * {@code null} when the table is absent, {@code item_serial <= 0}, or no given name exists.
   */
  public static GivenNameRecord readGivenNameByRealSerial(
      Connection conn, long characterId, long instanceId) throws SQLException {
    long realSerial = readRealItemSerial(conn, characterId, instanceId);
    return readGivenNameForSerial(conn, characterId, realSerial);
  }

  /**
   * Reads {@code p12_equipment_given_name} directly by {@code (characterId, itemSerial)}. Returns
   * {@code null} when {@code itemSerial <= 0}, table is absent, or no matching row exists.
   */
  public static GivenNameRecord readGivenNameForSerial(
      Connection conn, long characterId, long itemSerial) throws SQLException {
    requireConnection(conn);
    if (characterId <= 0L) {
      throw new IllegalArgumentException("Invalid character id");
    }
    if (itemSerial <= 0L || !tableExists(conn, GIVEN_NAME_TABLE)) {
      return null;
    }
    String sql =
        "SELECT given_name, updated_at FROM p12_equipment_given_name "
            + "WHERE character_id=? AND item_serial=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, itemSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new GivenNameRecord(itemSerial, rs.getString(1), rs.getLong(2));
      }
    }
  }

  /**
   * Captures the total count of given-name records across {@code p12_equipment_given_name} and
   * {@code p8_bank_item_ext_attr} for the given character and bank domain.
   */
  public static ConservationSnapshot captureConservationSnapshot(
      Connection conn, long characterId, long ownerId, int category) throws SQLException {
    requireConnection(conn);
    if (characterId <= 0L || ownerId <= 0L || category < 0 || category > 4) {
      throw new IllegalArgumentException("Invalid bank conservation domain");
    }
    int equipCount = countEquipGivenNames(conn, characterId);
    int bankCount = countBankGivenNameBackups(conn, ownerId, category);
    return new ConservationSnapshot(equipCount, bankCount);
  }

  /**
   * Verifies that the total number of given-name records is strictly conserved across a deposit
   * transaction.
   */
  public static void assertGivenNameConservation(
      ConservationSnapshot before, ConservationSnapshot after) {
    if (before == null || after == null) {
      throw new IllegalArgumentException("Conservation snapshots are required");
    }
    if (before.totalCount() != after.totalCount()) {
      throw new IllegalStateException(
          "Given-name conservation violated: before="
              + before.totalCount()
              + " (equip="
              + before.equipTableCount()
              + ", bank="
              + before.bankBackupCount()
              + "), after="
              + after.totalCount()
              + " (equip="
              + after.equipTableCount()
              + ", bank="
              + after.bankBackupCount()
              + ")");
    }
  }

  /**
   * Atomically migrates an equipment's {@code p12_equipment_given_name} row (resolved by its real
   * {@code item_serial}) into {@code p8_bank_item_ext_attr} for {@code bankItemId}, deletes the
   * source row from {@code p12_equipment_given_name}, and asserts total given-name conservation.
   *
   * @return the migrated {@link GivenNameRecord}, or {@code null} if the item had no given name
   */
  public static GivenNameRecord migrateGivenNameToBankAtomic(
      Connection conn,
      long characterId,
      long instanceId,
      long bankItemId,
      long ownerId,
      int category)
      throws SQLException {
    requireConnection(conn);
    if (bankItemId <= 0L) {
      throw new IllegalArgumentException("Invalid bankItemId");
    }
    ConservationSnapshot before = captureConservationSnapshot(conn, characterId, ownerId, category);
    GivenNameRecord record = readGivenNameByRealSerial(conn, characterId, instanceId);
    if (record == null) {
      ConservationSnapshot after = captureConservationSnapshot(conn, characterId, ownerId, category);
      assertGivenNameConservation(before, after);
      return null;
    }
    writeBankGivenNameBackup(conn, bankItemId, record);
    deleteEquipGivenName(conn, characterId, record.itemSerial());
    ConservationSnapshot after = captureConservationSnapshot(conn, characterId, ownerId, category);
    assertGivenNameConservation(before, after);
    return record;
  }

  /**
   * Returns {@code true} if the specified bag item has a {@code p12_equipment_given_name} record
   * under its real {@code item_serial}.
   */
  public static boolean hasRealEquipmentGivenName(
      Connection conn, long characterId, long instanceId) throws SQLException {
    return readGivenNameByRealSerial(conn, characterId, instanceId) != null;
  }

  /**
   * Withdrawal anti-merge guard for {@code BankItemTransfers.creditBag}: rejects merging a
   * withdrawn bank stack into a bag slot whose real {@code item_serial} owns a given name.
   */
  public static void requireDestinationBagHasNoGivenName(
      Connection conn, long characterId, long instanceId) throws SQLException {
    if (hasRealEquipmentGivenName(conn, characterId, instanceId)) {
      throw new IllegalArgumentException("Destination bag slot occupied");
    }
  }

  /** Encodes a given-name row to match {@code BankLedgerRows.encodeJsonArray(name, updatedAt)}. */
  public static String encodeGivenNamePayload(String givenName, long updatedAt) {
    if (givenName == null) {
      throw new IllegalArgumentException("givenName must not be null");
    }
    var sb = new StringBuilder("[");
    appendJsonString(sb, givenName);
    sb.append(',').append(updatedAt).append(']');
    return sb.toString();
  }

  private static void writeBankGivenNameBackup(
      Connection conn, long bankItemId, GivenNameRecord record) throws SQLException {
    if (!tableExists(conn, BANK_EXT_ATTR_TABLE)) {
      throw new SQLException("Missing required table: " + BANK_EXT_ATTR_TABLE);
    }
    String payload = encodeGivenNamePayload(record.givenName(), record.updatedAt());
    String sql =
        "INSERT INTO p8_bank_item_ext_attr(bank_item_id, attr_table, row_seq, payload_json) "
            + "VALUES(?, ?, 0, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, bankItemId);
      ps.setString(2, GIVEN_NAME_TABLE);
      ps.setString(3, payload);
      int affected = ps.executeUpdate();
      if (affected != 1) {
        throw new SQLException("Failed to write given-name backup for bankItemId=" + bankItemId);
      }
    }
  }

  private static void deleteEquipGivenName(Connection conn, long characterId, long itemSerial)
      throws SQLException {
    String sql =
        "DELETE FROM p12_equipment_given_name WHERE character_id=? AND item_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, itemSerial);
      int affected = ps.executeUpdate();
      if (affected != 1) {
        throw new SQLException(
            "Expected 1 deleted given-name row for itemSerial=" + itemSerial + ", got " + affected);
      }
    }
  }

  private static int countEquipGivenNames(Connection conn, long characterId) throws SQLException {
    if (!tableExists(conn, GIVEN_NAME_TABLE)) {
      return 0;
    }
    String sql = "SELECT COUNT(*) FROM p12_equipment_given_name WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countBankGivenNameBackups(Connection conn, long ownerId, int category)
      throws SQLException {
    if (!tableExists(conn, BANK_ITEM_TABLE) || !tableExists(conn, BANK_EXT_ATTR_TABLE)) {
      return 0;
    }
    String sql =
        "SELECT COUNT(*) FROM p8_bank_item_ext_attr e "
            + "INNER JOIN p8_bank_item b ON b.id = e.bank_item_id "
            + "WHERE b.owner_id=? AND b.category=? AND e.attr_table=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ownerId);
      ps.setInt(2, category);
      ps.setString(3, GIVEN_NAME_TABLE);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void requireConnection(Connection conn) {
    if (conn == null) {
      throw new IllegalArgumentException("JDBC connection is required");
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasTableColumn(Connection conn, String tableName, String columnName)
      throws SQLException {
    if (!tableExists(conn, tableName)) {
      return false;
    }
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString(2))) {
          return true;
        }
      }
      return false;
    }
  }

  private static void appendJsonString(StringBuilder sb, String text) {
    sb.append('"');
    for (int i = 0; i < text.length(); i++) {
      char ch = text.charAt(i);
      appendJsonChar(sb, ch);
    }
    sb.append('"');
  }

  private static void appendJsonChar(StringBuilder sb, char ch) {
    switch (ch) {
      case '"' -> sb.append("\\\"");
      case '\\' -> sb.append("\\\\");
      case '\b' -> sb.append("\\b");
      case '\f' -> sb.append("\\f");
      case '\n' -> sb.append("\\n");
      case '\r' -> sb.append("\\r");
      case '\t' -> sb.append("\\t");
      default -> {
        if (ch < 0x20) {
          sb.append(String.format("\\u%04x", (int) ch));
        } else {
          sb.append(ch);
        }
      }
    }
  }
}
