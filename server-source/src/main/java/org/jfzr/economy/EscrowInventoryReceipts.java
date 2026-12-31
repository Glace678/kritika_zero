// 【职责】在现有普通交易、邮件、拍卖的托管事务中校验真实库存与UID序列落盘。
// 【上下游】TradeModels 已检查业务规则并执行写入，此处核对确定的持久化结果。
// 【不变量】不修改资格、身份判断、数量、价格或槽位规则；不一致即让原事务回滚。
// 【修改指南】运行普通存放/扣除/恢复及交易邮件拍卖的实际合成账本。
package org.jfzr.economy;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.util.SlotKey;

final class EscrowInventoryReceipts {
  private EscrowInventoryReceipts() {}

  static void requireSequence(Connection connection, long next) throws SQLException {
    String sql = "SELECT 1 FROM economy_uid_seq WHERE id=1 AND typeof(next_uid)='integer' AND next_uid=?";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, next);
      try (var row = query.executeQuery()) {
        if (!row.next()) {
          throw new SQLException("Escrow split sequence did not persist");
        }
      }
    }
  }

  static void requireRemoved(Connection connection, long rowId, long uid) throws SQLException {
    String sql = """
        SELECT 1 FROM character_inventory WHERE id=? OR
          COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32)|(item_serial&4294967295)),0),id)=? LIMIT 1
        """;
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, rowId);
      query.setLong(2, uid);
      try (var rows = query.executeQuery()) {
        if (rows.next()) {
          throw new SQLException("Escrow item removal left an inventory row");
        }
      }
    }
  }

  static void requireRestored(Connection connection, long owner, int slot, EscrowedItemSpec item)
      throws SQLException {
    String sql = """
        SELECT COUNT(*), SUM(CASE WHEN character_id=? AND slot_key=? AND slot_index=?
          AND item_id=? AND item_row_id=? AND grade IS ? AND durability=? AND stack_count=?
          AND equipped=0 AND tab=? AND enhance_level=? AND option_choice IS ? THEN 1 ELSE 0 END)
        FROM character_inventory WHERE item_serial=? AND item_serial_hi=?
        """;
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, owner);
      query.setInt(2, SlotKey.of(slot));
      query.setInt(3, slot);
      query.setString(4, item.itemId());
      query.setLong(5, item.itemRowId());
      query.setString(6, item.grade());
      query.setDouble(7, item.durability());
      query.setInt(8, item.stackCount());
      query.setInt(9, item.tab());
      query.setInt(10, item.enhanceLevel());
      query.setString(11, item.optionChoice());
      query.setLong(12, item.itemUid() & 0xFFFFFFFFL);
      query.setLong(13, item.itemUid() >>> 32);
      try (var rows = query.executeQuery()) {
        if (!rows.next() || rows.getLong(1) != 1L || rows.getLong(2) != 1L) {
          throw new SQLException("Escrow restoration did not preserve the exact item");
        }
      }
    }
  }
}
