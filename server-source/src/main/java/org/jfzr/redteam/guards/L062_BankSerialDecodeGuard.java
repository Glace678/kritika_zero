/* 【模块职责】提供银行存取链路 64 位物品序列号解码防线胶囊，拦截列索引重叠与 is_bound 错位读取并统一拼接 item_serial_hi。
 * 【上游入口与下游输出】供 BankItemTransfers.readBagSlot 与 readInventoryItemSerial 次日 1 行接线调用，输出与 InventoryActionDao 对齐的 64 位主键。
 * 【线程模型与不变量】纯静态无状态方法，严格复用调用方已持有的 ResultSet/Connection；强制低 32 位无符号掩码且严禁序列号列与 is_bound 列重叠。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改解码公式或列探测逻辑后须运行 build.py 与 L062_BankSerialDecodeFuzzTest 验证全部断言通过。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;

/**
 * 银行存取 64 位物品序列号解码防线胶囊（L062-R2-1）。
 *
 * <p>与 {@code InventoryActionDao} 保持完全一致的 64 位主键合成口径，并在读取 {@link ResultSet} 时
 * 对列索引重叠与 {@code is_bound} 错位读取执行 fail-closed 拦截，同时兼容缺失 {@code item_serial_hi}
 * 列的旧库表。
 */
public final class L062_BankSerialDecodeGuard {
  private static final long LOW_32_MASK = 0xFFFFFFFFL;

  private record SerialColumns(boolean hasSerial, boolean hasSerialHi) {}

  private L062_BankSerialDecodeGuard() {}

  /**
   * 按与 {@code InventoryActionDao} 一致的无符号低 32 位 + 高 32 位左移口径合成 64 位物品序列号。
   *
   * @param lowSerial 低 32 位 {@code item_serial}
   * @param highSerial 高 32 位 {@code item_serial_hi}
   * @return 合成后的 64 位序列号，低 32 位负数不会因符号扩展污染高 32 位
   */
  public static long compose64BitSerial(int lowSerial, int highSerial) {
    return (lowSerial & LOW_32_MASK) | (((long) highSerial) << 32);
  }

  /**
   * 从背包查询结果集中安全读取 64 位物品序列号。
   *
   * <p>强校验 {@code serialColIndex} 与 {@code serialHiColIndex} 不得重叠，且二者均不得指向
   * {@code is_bound} 列；当 {@code serialHiColIndex == 0} 时按旧查询仅解码无符号低 32 位。
   *
   * @param rows 位于有效行上的 SQLite {@link ResultSet}
   * @param serialColIndex {@code item_serial} 的 1-based 列索引
   * @param serialHiColIndex {@code item_serial_hi} 的 1-based 列索引，无高 32 位列时传 {@code 0}
   * @return 合成后的 64 位物品序列号
   * @throws SQLException 读取结果集或元数据失败时抛出
   * @throws IllegalArgumentException 列索引非法、重叠、越界或误指 {@code is_bound} 列时快速失败
   */
  public static long readBagSlotSerial(
      ResultSet rows, int serialColIndex, int serialHiColIndex) throws SQLException {
    validateColumnIndices(rows, serialColIndex, serialHiColIndex);
    validateColumnMetadata(rows, serialColIndex, serialHiColIndex);
    int lowSerial = (int) rows.getLong(serialColIndex);
    int highSerial = serialHiColIndex > 0 ? (int) rows.getLong(serialHiColIndex) : 0;
    return compose64BitSerial(lowSerial, highSerial);
  }

  /**
   * 带显式 {@code is_bound} 列索引守卫的重载版本，防止调用方把 {@code is_bound} 列误传为序列号列。
   *
   * @param rows 位于有效行上的 SQLite {@link ResultSet}
   * @param isBoundColIndex {@code is_bound} 的 1-based 列索引
   * @param serialColIndex {@code item_serial} 的 1-based 列索引
   * @param serialHiColIndex {@code item_serial_hi} 的 1-based 列索引，无高 32 位列时传 {@code 0}
   * @return 合成后的 64 位物品序列号
   * @throws SQLException 读取结果集或元数据失败时抛出
   */
  public static long readBagSlotSerial(
      ResultSet rows, int isBoundColIndex, int serialColIndex, int serialHiColIndex)
      throws SQLException {
    if (isBoundColIndex <= 0) {
      throw new IllegalArgumentException(
          "isBoundColIndex must be positive, got: " + isBoundColIndex);
    }
    if (serialColIndex == isBoundColIndex || serialHiColIndex == isBoundColIndex) {
      throw new IllegalArgumentException(
          "Serial column index must not overlap is_bound column index " + isBoundColIndex);
    }
    return readBagSlotSerial(rows, serialColIndex, serialHiColIndex);
  }

  /**
   * 按实例 ID 解析背包物品的 64 位序列号，安全兼容缺少 {@code item_serial_hi} 列的旧库表。
   *
   * @param connection 调用方当前持有的 SQLite 连接
   * @param instanceId {@code character_inventory.id}
   * @return 64 位序列号；若记录不存在或表缺少 {@code item_serial} 列则返回 {@code 0L}
   * @throws SQLException 数据库查询失败时抛出
   */
  public static long resolveInventoryItemSerial(Connection connection, long instanceId)
      throws SQLException {
    return queryInventorySerial(connection, null, instanceId);
  }

  /**
   * 按角色 ID 与实例 ID 解析背包物品的 64 位序列号，安全兼容缺少 {@code item_serial_hi} 列的旧库表。
   *
   * @param connection 调用方当前持有的 SQLite 连接
   * @param characterId 角色 ID
   * @param instanceId {@code character_inventory.id}
   * @return 64 位序列号；若记录不存在或表缺少 {@code item_serial} 列则返回 {@code 0L}
   * @throws SQLException 数据库查询失败时抛出
   */
  public static long resolveInventoryItemSerial(
      Connection connection, long characterId, long instanceId) throws SQLException {
    if (characterId <= 0L) {
      throw new IllegalArgumentException("characterId must be positive, got: " + characterId);
    }
    return queryInventorySerial(connection, characterId, instanceId);
  }

  private static long queryInventorySerial(
      Connection connection, Long characterId, long instanceId) throws SQLException {
    if (connection == null) {
      throw new IllegalArgumentException("SQLite connection must not be null");
    }
    if (instanceId <= 0L) {
      return 0L;
    }
    SerialColumns cols = probeSerialColumns(connection);
    if (!cols.hasSerial()) {
      return 0L;
    }
    String selectExpr =
        cols.hasSerialHi()
            ? "COALESCE(item_serial,0), COALESCE(item_serial_hi,0)"
            : "COALESCE(item_serial,0), 0";
    String whereClause = characterId == null ? "id=?" : "id=? AND character_id=?";
    String sql = "SELECT " + selectExpr + " FROM character_inventory WHERE " + whereClause + " LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, instanceId);
      if (characterId != null) {
        query.setLong(2, characterId);
      }
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return 0L;
        }
        return compose64BitSerial((int) rows.getLong(1), (int) rows.getLong(2));
      }
    }
  }

  private static void validateColumnIndices(
      ResultSet rows, int serialColIndex, int serialHiColIndex) {
    if (rows == null) {
      throw new IllegalArgumentException("ResultSet must not be null");
    }
    if (serialColIndex <= 0) {
      throw new IllegalArgumentException(
          "serialColIndex must be positive, got: " + serialColIndex);
    }
    if (serialHiColIndex < 0) {
      throw new IllegalArgumentException(
          "serialHiColIndex must be >= 0, got: " + serialHiColIndex);
    }
    if (serialColIndex == serialHiColIndex) {
      throw new IllegalArgumentException(
          "serialColIndex and serialHiColIndex must not overlap: " + serialColIndex);
    }
  }

  private static void validateColumnMetadata(
      ResultSet rows, int serialColIndex, int serialHiColIndex) throws SQLException {
    ResultSetMetaData meta = rows.getMetaData();
    if (meta == null) {
      return;
    }
    int colCount = meta.getColumnCount();
    if (serialColIndex > colCount) {
      throw new IllegalArgumentException(
          "serialColIndex " + serialColIndex + " exceeds columnCount " + colCount);
    }
    if (serialHiColIndex > colCount) {
      throw new IllegalArgumentException(
          "serialHiColIndex " + serialHiColIndex + " exceeds columnCount " + colCount);
    }
    if (isBoundColumn(meta, serialColIndex)) {
      throw new IllegalArgumentException(
          "serialColIndex " + serialColIndex + " must not reference is_bound column");
    }
    if (serialHiColIndex > 0 && isBoundColumn(meta, serialHiColIndex)) {
      throw new IllegalArgumentException(
          "serialHiColIndex " + serialHiColIndex + " must not reference is_bound column");
    }
  }

  private static boolean isBoundColumn(ResultSetMetaData meta, int colIndex) throws SQLException {
    String label = meta.getColumnLabel(colIndex);
    if (label != null && label.toLowerCase(Locale.ROOT).contains("is_bound")) {
      return true;
    }
    String name = meta.getColumnName(colIndex);
    return name != null && name.toLowerCase(Locale.ROOT).contains("is_bound");
  }

  private static SerialColumns probeSerialColumns(Connection connection) throws SQLException {
    boolean hasSerial = false;
    boolean hasSerialHi = false;
    try (Statement st = connection.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(character_inventory)")) {
      while (rs.next()) {
        String colName = rs.getString(2);
        if ("item_serial".equalsIgnoreCase(colName)) {
          hasSerial = true;
        } else if ("item_serial_hi".equalsIgnoreCase(colName)) {
          hasSerialHi = true;
        }
      }
    }
    return new SerialColumns(hasSerial, hasSerialHi);
  }
}
