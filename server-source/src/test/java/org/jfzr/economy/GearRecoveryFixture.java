// 【模块职责】商人赎回与分解找回共用的附魔、宝石槽和装备封包夹具。
// 【输入输出】只向调用方的临时 SQLite 写入断言样本；读取排序后的扩展行、原生物品字节。
// 【不变量】两套业务流程仍各自建库、调用真实服务并校验，业务预期不挪入夹具。
// 【修改指南】字段或顺序改动时同时运行 MerchantRecoveryEnchantSocketRegression 和 SalvageVaultEnchantSocketRegression。
package org.jfzr.economy;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.NativeItemCodec;

final class GearRecoveryFixture {
  private GearRecoveryFixture() {}

  static final String GEAR = "EQ_BlueSpring_75_01_Sword_00";

  @FunctionalInterface
  interface ThrowingRun {
    void run() throws Exception;
  }

  static void seedEnchantsAndSocket(Database db, long targetId, long siblingId) throws SQLException {
    exec(db, """
        INSERT INTO character_item_enchants(
          character_id,inventory_id,slot_index,enchant_id,scroll_item_id,grade,stat_key,
          increase_type,stat_value,relative_rate,market_product_id,applied_at)
        VALUES
          (1,%d,0,'ENC_ATK_01','Scroll_Atk_01','RARE','AttackPower','PLUS',42.5,0.0,0,1700000001),
          (1,%d,1,'ENC_CRIT_02','Scroll_Crit_02','LEGENDARY','Critical','RATE',0.0,3.25,77,1700000002),
          (1,%d,0,'ENC_SIB_01','Scroll_Atk_01','RARE','AttackPower','PLUS',10.0,0.0,0,1700000003)
        """.formatted(targetId, targetId, siblingId));
    exec(db, """
        INSERT INTO p12_item_jewel_sockets(
          character_id,item_row_id,socket_count,primary_socket_shape_id,
          secondary_socket_shape_id,primary_jewel_id,secondary_jewel_id,updated_at)
        VALUES
          (1,%d,2,'SHAPE_RED','SHAPE_BLUE','','',1700000100),
          (1,%d,1,'SHAPE_GREEN','','','',1700000101)
        """.formatted(targetId, siblingId));
  }

  static List<String> readEnchants(Database db, long inventoryId) throws SQLException {
    var rows = new ArrayList<String>();
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("""
            SELECT slot_index,enchant_id,scroll_item_id,grade,stat_key,increase_type,
              stat_value,relative_rate,market_product_id,applied_at
            FROM character_item_enchants WHERE character_id=1 AND inventory_id=? ORDER BY slot_index
            """)) {
      ps.setLong(1, inventoryId);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(rs.getInt(1) + "|" + rs.getString(2) + "|" + rs.getString(3) + "|"
              + rs.getString(4) + "|" + rs.getString(5) + "|" + rs.getString(6) + "|"
              + rs.getDouble(7) + "|" + rs.getDouble(8) + "|" + rs.getLong(9) + "|" + rs.getLong(10));
        }
      }
    }
    return rows;
  }

  static String readSocket(Database db, long itemRowId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("""
            SELECT socket_count,primary_socket_shape_id,secondary_socket_shape_id,
              primary_jewel_id,secondary_jewel_id,updated_at
            FROM p12_item_jewel_sockets WHERE character_id=1 AND item_row_id=?
            """)) {
      ps.setLong(1, itemRowId);
      try (var rs = ps.executeQuery()) {
        if (!rs.next()) {
          return "";
        }
        return rs.getInt(1) + "|" + rs.getString(2) + "|" + rs.getString(3) + "|"
            + rs.getString(4) + "|" + rs.getString(5) + "|" + rs.getLong(6);
      }
    }
  }

  static byte[] encodeGearAt(Database db, int tab, int slot) throws Exception {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT id,item_row_id,option_choice FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=?")) {
      ps.setInt(1, tab);
      ps.setInt(2, slot);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "missing gear at tab=" + tab + " slot=" + slot);
        var row = new FeatureDb.InvRow(rs.getLong(1), slot, tab, rs.getLong(2), GEAR, 1, false, rs.getString(3));
        return NativeItemCodec.encode(InventoryItemBusiness.inventory(conn, row, 1));
      }
    }
  }

  static long itemIdAt(Database db, int tab, int slot) throws SQLException {
    return scalar(db,
        "SELECT id FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=?", tab, slot);
  }

  static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  static long scalar(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open()) {
      return SalvageVaultSnapshot.count(conn, sql, args);
    }
  }

  static void requireRestoreRollback(Database db, long id, ThrowingRun restore) throws Exception {
    long wallet = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    exec(db, """
        CREATE TRIGGER fail_recovery_cutover AFTER DELETE ON p14_salvage_recovery
        BEGIN SELECT RAISE(ABORT, 'test snapshot cutover write error'); END
        """);
    try {
      restore.run();
      throw new AssertionError("restore succeeded despite the failed database write");
    } catch (SQLException failure) {
      require(failure.getMessage().contains("test snapshot cutover write error"), "unexpected SQL error: " + failure);
    } finally {
      exec(db, "DROP TRIGGER fail_recovery_cutover");
    }
    require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == wallet, "wallet did not roll back");
    require(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", id) == 0, "bag restore was partial");
    require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery WHERE id=?", id) == 1, "lost recovery ticket");
    require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery_enchant") == 2, "lost saved enchants");
    require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery_socket") == 1, "lost saved sockets");
  }

  static void expectRejected(ThrowingRun action, String expectedSubstring) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage() != null && expected.getMessage().contains(expectedSubstring),
          "unexpected rejection message: " + expected.getMessage());
      return;
    }
    throw new AssertionError("expected IllegalArgumentException containing: " + expectedSubstring);
  }

  static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
