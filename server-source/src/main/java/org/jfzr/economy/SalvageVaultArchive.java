/* 【模块职责】在保险箱工单删除前将快照主行与伴生子表读入内存，并在目标校验通过后原样写回背包与伴生表。
 * 【上游入口与下游输出】由 SalvageRecoveryVault、MerchantRecoveryVault 与 SalvageVaultSnapshot 在同一写事务内调用。
 * 【线程模型与不变量】仅由持 BEGIN IMMEDIATE 锁的连接调用；先删工单后写回，任何失败均由外层事务完整回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】同步维护新旧 character_inventory 列与附魔/宝石孔/保底伴生表，改动后重跑 L134/L136 回归。
 */

package org.jfzr.economy;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.feature.FeatureDb;

final class SalvageVaultArchive {
  private static final String LOAD_SQL = """
      SELECT uid,fee,native_bytes,id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
        item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,created_at,
        option_choice,expire_time,tab
      FROM p14_salvage_recovery WHERE ticket=? AND character_id=?
      """;
  private static final String INSERT_FULL = """
      INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
        item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,created_at,
        option_choice,expire_time,tab)
      VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
      """;
  private static final String INSERT_LEGACY = """
      INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
        item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,created_at,
        option_choice,tab)
      VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
      """;

  record InventoryRow(
      long id, long characterId, long slotKey, int slotIndex, long itemSerial, Object itemSerialHi,
      String itemId, long itemRowId, String grade, Object durability, int stackCount, int equipped,
      int enhanceLevel, String createdAt, String optionChoice, String expireTime, int tab) {}

  record StatusRow(String kind, String statusKey, double value, String source) {}

  record PityRow(Integer oldMisses, Long ledgerUid, Integer ledgerLevel, Integer ledgerMisses) {}

  record EnchantRow(
      int slotIndex, String enchantId, String scrollItemId, String grade, String statKey,
      String increaseType, double statValue, double relativeRate, long marketProductId, long appliedAt) {}

  record SocketRow(
      int socketCount, String primaryShape, String secondaryShape,
      String primaryJewel, String secondaryJewel, long updatedAt) {}

  record Snapshot(
      SalvageVaultSnapshot.Ticket ticket,
      InventoryRow inventory,
      List<StatusRow> statuses,
      PityRow pity,
      List<EnchantRow> enchants,
      SocketRow socket) {}

  private SalvageVaultArchive() {}

  static Snapshot load(Connection connection, long owner, long ticketId) throws SQLException {
    InventoryRow inv;
    SalvageVaultSnapshot.Ticket ticket;
    try (var read = connection.prepareStatement(LOAD_SQL)) {
      read.setLong(1, ticketId);
      read.setLong(2, owner);
      try (var row = read.executeQuery()) {
        if (!row.next()) {
          throw new IllegalArgumentException("No active recovery for this character");
        }
        long id = row.getLong(4);
        int slotIndex = row.getInt(7);
        int tab = row.getInt(20);
        long itemRowId = row.getLong(11);
        String itemId = row.getString(10);
        String optionChoice = row.getString(18);
        var item = new FeatureDb.InvRow(id, slotIndex, tab, itemRowId, itemId, 1, false, optionChoice);
        ticket = new SalvageVaultSnapshot.Ticket(
            ticketId, owner, row.getLong(1), row.getInt(2), item, row.getBytes(3));
        inv = new InventoryRow(
            id, row.getLong(5), row.getLong(6), slotIndex, row.getLong(8), row.getObject(9),
            itemId, itemRowId, row.getString(12), row.getObject(13), row.getInt(14), row.getInt(15),
            row.getInt(16), row.getString(17), optionChoice, row.getString(19), tab);
      }
    }
    return new Snapshot(
        ticket,
        inv,
        loadStatuses(connection, ticketId),
        loadPity(connection, ticketId),
        loadEnchants(connection, ticketId),
        loadSocket(connection, ticketId));
  }

  static void deleteTicket(Connection connection, long owner, long ticketId) throws SQLException {
    SalvageVaultSnapshot.requireOne(EconomyTransaction.change(connection,
        "DELETE FROM p14_salvage_recovery WHERE ticket=? AND character_id=?", ticketId, owner));
  }

  static void restoreRows(Connection connection, Snapshot snapshot, boolean hasExpireTime) throws SQLException {
    insertInventory(connection, snapshot.inventory(), hasExpireTime);
    restoreStatuses(connection, snapshot.ticket().item().id(), snapshot.statuses());
    restorePity(connection, snapshot.ticket(), snapshot.pity());
    restoreEnchants(connection, snapshot.ticket(), snapshot.enchants());
    restoreSocket(connection, snapshot.ticket(), snapshot.socket());
  }

  private static List<StatusRow> loadStatuses(Connection connection, long ticketId) throws SQLException {
    var out = new ArrayList<StatusRow>();
    String sql = "SELECT kind,status_key,value,source FROM p14_salvage_recovery_status WHERE ticket=?";
    try (var read = connection.prepareStatement(sql)) {
      read.setLong(1, ticketId);
      try (var rows = read.executeQuery()) {
        while (rows.next()) {
          out.add(new StatusRow(rows.getString(1), rows.getString(2), rows.getDouble(3), rows.getString(4)));
        }
      }
    }
    return List.copyOf(out);
  }

  private static PityRow loadPity(Connection connection, long ticketId) throws SQLException {
    String sql = "SELECT old_misses,ledger_uid,ledger_level,ledger_misses FROM p14_salvage_recovery_pity WHERE ticket=?";
    try (var read = connection.prepareStatement(sql)) {
      read.setLong(1, ticketId);
      try (var row = read.executeQuery()) {
        if (!row.next()) {
          return null;
        }
        return new PityRow(
            nullableInt(row.getObject(1)),
            nullableLong(row.getObject(2)),
            nullableInt(row.getObject(3)),
            nullableInt(row.getObject(4)));
      }
    }
  }

  private static List<EnchantRow> loadEnchants(Connection connection, long ticketId) throws SQLException {
    if (!TradeModels.tableExists(connection, "p14_salvage_recovery_enchant")) {
      return List.of();
    }
    var out = new ArrayList<EnchantRow>();
    String sql = """
        SELECT slot_index,enchant_id,scroll_item_id,grade,stat_key,increase_type,
          stat_value,relative_rate,market_product_id,applied_at
        FROM p14_salvage_recovery_enchant WHERE ticket=? ORDER BY slot_index
        """;
    try (var read = connection.prepareStatement(sql)) {
      read.setLong(1, ticketId);
      try (var rows = read.executeQuery()) {
        while (rows.next()) {
          out.add(new EnchantRow(
              rows.getInt(1), rows.getString(2), rows.getString(3), rows.getString(4),
              rows.getString(5), rows.getString(6), rows.getDouble(7), rows.getDouble(8),
              rows.getLong(9), rows.getLong(10)));
        }
      }
    }
    return List.copyOf(out);
  }

  private static SocketRow loadSocket(Connection connection, long ticketId) throws SQLException {
    if (!TradeModels.tableExists(connection, "p14_salvage_recovery_socket")) {
      return null;
    }
    String sql = """
        SELECT socket_count,primary_socket_shape_id,secondary_socket_shape_id,
          primary_jewel_id,secondary_jewel_id,updated_at
        FROM p14_salvage_recovery_socket WHERE ticket=?
        """;
    try (var read = connection.prepareStatement(sql)) {
      read.setLong(1, ticketId);
      try (var row = read.executeQuery()) {
        if (!row.next()) {
          return null;
        }
        return new SocketRow(
            row.getInt(1), row.getString(2), row.getString(3),
            row.getString(4), row.getString(5), row.getLong(6));
      }
    }
  }

  private static void insertInventory(Connection connection, InventoryRow row, boolean hasExpireTime)
      throws SQLException {
    if (hasExpireTime) {
      SalvageVaultSnapshot.requireOne(EconomyTransaction.change(connection, INSERT_FULL,
          row.id(), row.characterId(), row.slotKey(), row.slotIndex(), row.itemSerial(), row.itemSerialHi(),
          row.itemId(), row.itemRowId(), row.grade(), row.durability(), row.stackCount(), row.equipped(),
          row.enhanceLevel(), row.createdAt(), row.optionChoice(), row.expireTime(), row.tab()));
      return;
    }
    SalvageVaultSnapshot.requireOne(EconomyTransaction.change(connection, INSERT_LEGACY,
        row.id(), row.characterId(), row.slotKey(), row.slotIndex(), row.itemSerial(), row.itemSerialHi(),
        row.itemId(), row.itemRowId(), row.grade(), row.durability(), row.stackCount(), row.equipped(),
        row.enhanceLevel(), row.createdAt(), row.optionChoice(), row.tab()));
  }

  private static void restoreStatuses(Connection connection, long instanceId, List<StatusRow> statuses)
      throws SQLException {
    for (StatusRow status : statuses) {
      SalvageVaultSnapshot.requireOne(EconomyTransaction.change(connection, """
          INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source)
          VALUES(?,?,?,?,?)
          """, instanceId, status.kind(), status.statusKey(), status.value(), status.source()));
    }
  }

  private static void restorePity(Connection connection, SalvageVaultSnapshot.Ticket ticket, PityRow pity)
      throws SQLException {
    if (pity == null) {
      throw new SQLException("Missing recovery pity record");
    }
    long rowId = ticket.item().id();
    if (pity.oldMisses() != null) {
      SalvageVaultSnapshot.requireOne(EconomyTransaction.change(connection,
          "INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(?,?,?)",
          rowId, ticket.owner(), pity.oldMisses()));
    }
    if (pity.ledgerMisses() != null) {
      if (pity.ledgerUid() == null || pity.ledgerUid().longValue() != ticket.uid()
          || pity.ledgerLevel() == null) {
        throw new SQLException("Recovery pity record not restored completely");
      }
      SalvageVaultSnapshot.requireOne(EconomyTransaction.change(connection,
          "INSERT INTO economy_enhance_pity(instance_id,item_uid,level,misses) VALUES(?,?,?,?)",
          rowId, pity.ledgerUid(), pity.ledgerLevel(), pity.ledgerMisses()));
    }
  }

  private static void restoreEnchants(
      Connection connection, SalvageVaultSnapshot.Ticket ticket, List<EnchantRow> enchants)
      throws SQLException {
    if (enchants.isEmpty()) {
      return;
    }
    if (!TradeModels.tableExists(connection, "character_item_enchants")) {
      throw new SQLException("Missing character_item_enchants table for recovery");
    }
    EconomyTransaction.change(connection,
        "DELETE FROM character_item_enchants WHERE inventory_id=?", ticket.item().id());
    for (EnchantRow enchant : enchants) {
      SalvageVaultSnapshot.requireOne(EconomyTransaction.change(connection, """
          INSERT INTO character_item_enchants(
            character_id,inventory_id,slot_index,enchant_id,scroll_item_id,grade,stat_key,
            increase_type,stat_value,relative_rate,market_product_id,applied_at)
          VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
          """, ticket.owner(), ticket.item().id(), enchant.slotIndex(), enchant.enchantId(),
          enchant.scrollItemId(), enchant.grade(), enchant.statKey(), enchant.increaseType(),
          enchant.statValue(), enchant.relativeRate(), enchant.marketProductId(), enchant.appliedAt()));
    }
  }

  private static void restoreSocket(
      Connection connection, SalvageVaultSnapshot.Ticket ticket, SocketRow socket) throws SQLException {
    if (socket == null) {
      return;
    }
    if (!TradeModels.tableExists(connection, "p12_item_jewel_sockets")) {
      throw new SQLException("Missing p12_item_jewel_sockets table for recovery");
    }
    EconomyTransaction.change(connection,
        "DELETE FROM p12_item_jewel_sockets WHERE character_id=? AND item_row_id=?",
        ticket.owner(), ticket.item().id());
    SalvageVaultSnapshot.requireOne(EconomyTransaction.change(connection, """
        INSERT INTO p12_item_jewel_sockets(
          character_id,item_row_id,socket_count,primary_socket_shape_id,
          secondary_socket_shape_id,primary_jewel_id,secondary_jewel_id,updated_at)
        VALUES(?,?,?,?,?,?,?,?)
        """, ticket.owner(), ticket.item().id(), socket.socketCount(), socket.primaryShape(),
        socket.secondaryShape(), socket.primaryJewel(), socket.secondaryJewel(), socket.updatedAt()));
  }

  private static Integer nullableInt(Object value) {
    return value == null ? null : ((Number) value).intValue();
  }

  private static Long nullableLong(Object value) {
    return value == null ? null : ((Number) value).longValue();
  }
}
