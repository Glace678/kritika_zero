// 【模块职责】读写银行账户、容量与分页物品行。
// 【上游入口与下游输出】BankService 在现有事务中传入连接，按角色、账户及分类查询。
// 【线程模型与不变量】不打开新连接，不独立提交；每次索引都带账户域。
// 【安全修改指南（供人类与轻量 AI 阅读）】改投影后核对个人和共享仓、空槽及扩容。
package org.jfzr.economy;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.economy.BankService.BankItem;
import org.jfzr.economy.BankService.BankState;
import org.jfzr.economy.BankService.GoldTransfer;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import static org.jfzr.economy.BankService.DEFAULT_CAPACITY;

final class BankLedgerRows {
  record BankItemStatusPreview(Map<String, Float> status, Map<String, Float> enhanceFactors) {
    static final BankItemStatusPreview EMPTY = new BankItemStatusPreview(Map.of(), Map.of());
  }

  private BankLedgerRows() {}

  static void ensureSchema(Connection connection) throws SQLException {
    try (var st = connection.createStatement()) {
      st.execute(
          """
                CREATE TABLE IF NOT EXISTS p8_bank_account (
                    owner_id INTEGER NOT NULL,
                    category INTEGER NOT NULL,
                    gold INTEGER NOT NULL DEFAULT 0 CHECK(gold >= 0 AND gold <= 2147483647),
                    capacity INTEGER NOT NULL DEFAULT 48 CHECK(capacity BETWEEN 48 AND 288),
                    PRIMARY KEY (owner_id, category)
                )
                """);
      st.execute(
          """
                CREATE TABLE IF NOT EXISTS p8_bank_item (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    owner_id INTEGER NOT NULL,
                    category INTEGER NOT NULL,
                    page INTEGER NOT NULL CHECK(page >= 0 AND page < 6),
                    slot INTEGER NOT NULL CHECK(slot >= 0 AND slot < 48),
                    item_row_id INTEGER NOT NULL,
                    item_id TEXT NOT NULL,
                    stack_count INTEGER NOT NULL CHECK(stack_count > 0),
                    enhance_level INTEGER NOT NULL DEFAULT 0,
                    grade TEXT NOT NULL DEFAULT '',
                    durability REAL NOT NULL DEFAULT 0,
                    option_choice TEXT NOT NULL DEFAULT '',
                    is_bound INTEGER NOT NULL DEFAULT 0,
                    UNIQUE (owner_id, category, page, slot)
                )
                """);
      st.execute(
          """
                CREATE TABLE IF NOT EXISTS p8_bank_item_status (
                    bank_item_id INTEGER NOT NULL REFERENCES p8_bank_item(id) ON DELETE CASCADE,
                    kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')),
                    status_key TEXT NOT NULL,
                    value REAL NOT NULL,
                    source TEXT NOT NULL,
                    PRIMARY KEY (bank_item_id, kind, status_key)
                )
                """);
      st.execute(
          """
                CREATE TABLE IF NOT EXISTS p8_bank_item_ext_attr (
                    bank_item_id INTEGER NOT NULL REFERENCES p8_bank_item(id) ON DELETE CASCADE,
                    attr_table TEXT NOT NULL,
                    row_seq INTEGER NOT NULL,
                    payload_json TEXT NOT NULL,
                    PRIMARY KEY (bank_item_id, attr_table, row_seq)
                )
                """);
    }
    ensureBankItemBoundColumn(connection);
  }

  private static void ensureBankItemBoundColumn(Connection connection) throws SQLException {
    try (var st = connection.createStatement();
        var rs = st.executeQuery("PRAGMA table_info(p8_bank_item)")) {
      while (rs.next()) {
        if ("is_bound".equalsIgnoreCase(rs.getString(2))) {
          return;
        }
      }
    }
    try (var st = connection.createStatement()) {
      st.execute("ALTER TABLE p8_bank_item ADD COLUMN is_bound INTEGER NOT NULL DEFAULT 0");
    }
  }

  /** Category 0 = Personal character bank; Category 1 (or >0) = Shared account bank. */
  static long ownerKey(Connection connection, long characterId, int category)
      throws SQLException {
    if (category < 0 || category > 4) {
      throw new IllegalArgumentException("Invalid BankCategory: " + category);
    }

    try (var findGameCharacter =
        connection.prepareStatement(
            "SELECT account_id FROM game_character WHERE id=? AND delete_at IS NULL")) {
      findGameCharacter.setLong(1, characterId);
      try (var rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown character");
        }

        return category == 0 ? characterId : rows.getLong(1);
      }
    }
  }

  static BankState loadOrInit(Connection connection, long ownerId, int category)
      throws SQLException {
    EconomyTransaction.change(
        connection,
        "INSERT INTO p8_bank_account(owner_id,category,gold,capacity) VALUES(?,?,0,?) ON CONFLICT(owner_id,category) DO NOTHING",
        ownerId,
        category,
        DEFAULT_CAPACITY);
    String summary = """
        SELECT a.gold, a.capacity,
               (SELECT COUNT(*) FROM p8_bank_item i
                WHERE i.owner_id=a.owner_id AND i.category=a.category)
        FROM p8_bank_account a WHERE a.owner_id=? AND a.category=?
        """;
    try (var query = connection.prepareStatement(summary)) {
      query.setLong(1, ownerId);
      query.setInt(2, category);
      try (var account = query.executeQuery()) {
        if (!account.next()) {
          throw new SQLException("Bank account initialization did not persist");
        }
        return new BankState(category, account.getLong(1), account.getInt(2), account.getInt(3));
      }
    }
  }

  static void storeGold(Connection connection, long owner, int category, long gold) throws SQLException {
    int changed = EconomyTransaction.change(connection,
        "UPDATE p8_bank_account SET gold=? WHERE owner_id=? AND category=?", gold, owner, category);
    if (changed != 1) {
      throw new SQLException("Bank gold was not stored");
    }
  }

  static void storeCapacity(Connection connection, long owner, int category, int capacity)
      throws SQLException {
    int changed = EconomyTransaction.change(connection,
        "UPDATE p8_bank_account SET capacity=? WHERE owner_id=? AND category=?", capacity, owner, category);
    if (changed != 1) {
      throw new SQLException("Bank capacity was not stored");
    }
  }

  static List<BankItem> readPage(
      Connection connection, long ownerId, int category, int page) throws SQLException {
    var out = new ArrayList<BankItem>();
    try (var findP =
        connection.prepareStatement(
            "SELECT id,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice,COALESCE(is_bound,0) "
                + "FROM p8_bank_item WHERE owner_id=? AND category=? AND page=? ORDER BY slot")) {
      findP.setLong(1, ownerId);
      findP.setInt(2, category);
      findP.setInt(3, page);
      try (var rows = findP.executeQuery()) {
        while (rows.next()) {
          out.add(row(rows));
        }
      }
    }
    return List.copyOf(out);
  }

  static BankItem findSlot(
      Connection connection, long ownerId, int category, int page, int slot) throws SQLException {
    try (var findP =
        connection.prepareStatement(
            "SELECT id,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice,COALESCE(is_bound,0) "
                + "FROM p8_bank_item WHERE owner_id=? AND category=? AND page=? AND slot=?")) {
      findP.setLong(1, ownerId);
      findP.setInt(2, category);
      findP.setInt(3, page);
      findP.setInt(4, slot);
      try (var rows = findP.executeQuery()) {
        return rows.next() ? row(rows) : null;
      }
    }
  }

  static BankItem row(java.sql.ResultSet rows) throws SQLException {
    return new BankItem(
        rows.getLong(1),
        rows.getInt(2),
        rows.getInt(3),
        rows.getLong(4),
        rows.getString(5),
        rows.getInt(6),
        rows.getInt(7),
        rows.getString(8),
        rows.getDouble(9),
        rows.getString(10),
        rows.getInt(11));
  }

  static void compactSlot(Connection connection, long owner, int category, BankItem item, int nextSlot)
      throws SQLException {
    int moved = EconomyTransaction.change(
        connection,
        "UPDATE p8_bank_item SET slot=? WHERE id=? AND owner_id=? AND category=? AND page=? AND slot=?",
        nextSlot, item.id(), owner, category, item.page(), item.slot());
    if (moved != 1) {
      throw new SQLException("Warehouse rearrangement did not move exactly one item");
    }
  }

  static Map<Long, BankItemStatusPreview> readBankStatusMap(
      Connection connection, Collection<Long> bankItemIds) throws SQLException {
    if (bankItemIds == null
        || bankItemIds.isEmpty()
        || !TradeModels.tableExists(connection, "p8_bank_item_status")) {
      return Map.of();
    }
    List<Long> uniqueIds = collectPositiveIds(bankItemIds);
    if (uniqueIds.isEmpty()) {
      return Map.of();
    }
    String placeholders = String.join(",", Collections.nCopies(uniqueIds.size(), "?"));
    String sql =
        "SELECT bank_item_id,kind,status_key,value FROM p8_bank_item_status "
            + "WHERE bank_item_id IN ("
            + placeholders
            + ") AND kind IN ('STATUS','ENHANCE') ORDER BY bank_item_id,status_key";
    var statusByItem = new LinkedHashMap<Long, TreeMap<String, Float>>();
    var enhanceByItem = new LinkedHashMap<Long, TreeMap<String, Float>>();
    try (var query = connection.prepareStatement(sql)) {
      for (int i = 0; i < uniqueIds.size(); i++) {
        query.setLong(i + 1, uniqueIds.get(i));
      }
      try (var rows = query.executeQuery()) {
        collectStatusRows(rows, statusByItem, enhanceByItem);
      }
    }
    return buildStatusPreviews(uniqueIds, statusByItem, enhanceByItem);
  }

  private static List<Long> collectPositiveIds(Collection<Long> ids) {
    var uniqueIds = new ArrayList<Long>();
    var seen = new HashSet<Long>();
    for (Long id : ids) {
      if (id != null && id > 0L && seen.add(id)) {
        uniqueIds.add(id);
      }
    }
    return uniqueIds;
  }

  private static void collectStatusRows(
      ResultSet rows,
      Map<Long, TreeMap<String, Float>> statusByItem,
      Map<Long, TreeMap<String, Float>> enhanceByItem)
      throws SQLException {
    while (rows.next()) {
      long id = rows.getLong(1);
      String kind = rows.getString(2);
      String key = rows.getString(3);
      float value = (float) rows.getDouble(4);
      if ("STATUS".equals(kind)) {
        statusByItem.computeIfAbsent(id, k -> new TreeMap<>()).put(key, value);
      } else if ("ENHANCE".equals(kind)) {
        enhanceByItem.computeIfAbsent(id, k -> new TreeMap<>()).put(key, value);
      }
    }
  }

  private static Map<Long, BankItemStatusPreview> buildStatusPreviews(
      List<Long> uniqueIds,
      Map<Long, TreeMap<String, Float>> statusByItem,
      Map<Long, TreeMap<String, Float>> enhanceByItem) {
    var previews = new LinkedHashMap<Long, BankItemStatusPreview>();
    for (Long id : uniqueIds) {
      TreeMap<String, Float> status = statusByItem.get(id);
      TreeMap<String, Float> enhance = enhanceByItem.get(id);
      if (status != null || enhance != null) {
        Map<String, Float> statusMap =
            status == null ? Map.of() : Collections.unmodifiableMap(status);
        Map<String, Float> enhanceMap =
            enhance == null ? Map.of() : Collections.unmodifiableMap(enhance);
        previews.put(id, new BankItemStatusPreview(statusMap, enhanceMap));
      }
    }
    return Collections.unmodifiableMap(previews);
  }

  record StatusRow(String kind, String key, double value, String source) {}

  static boolean hasEquipmentStatus(Connection connection, long instanceId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "equipment_instance_status")) {
      return false;
    }
    try (var query = connection.prepareStatement(
        "SELECT 1 FROM equipment_instance_status WHERE instance_id=? LIMIT 1")) {
      query.setLong(1, instanceId);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  static boolean hasBankStatus(Connection connection, long bankItemId) throws SQLException {
    try (var query = connection.prepareStatement(
        "SELECT 1 FROM p8_bank_item_status WHERE bank_item_id=? LIMIT 1")) {
      query.setLong(1, bankItemId);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  static void copyEquipmentStatusToBank(
      Connection connection, long instanceId, long bankItemId) throws SQLException {
    EconomyTransaction.change(
        connection,
        "INSERT INTO p8_bank_item_status(bank_item_id,kind,status_key,value,source) "
            + "SELECT ?,kind,status_key,value,source FROM equipment_instance_status WHERE instance_id=?",
        bankItemId,
        instanceId);
  }

  static void restoreBankStatusToEquipment(
      Connection connection, long bankItemId, long instanceId) throws SQLException {
    if (!TradeModels.tableExists(connection, "equipment_instance_status")) {
      return;
    }
    EconomyTransaction.change(
        connection,
        "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) "
            + "SELECT ?,kind,status_key,value,source FROM p8_bank_item_status WHERE bank_item_id=?",
        instanceId,
        bankItemId);
  }

  static List<StatusRow> readBankStatus(Connection connection, long bankItemId)
      throws SQLException {
    var out = new ArrayList<StatusRow>();
    try (var query = connection.prepareStatement(
        "SELECT kind,status_key,value,source FROM p8_bank_item_status WHERE bank_item_id=?")) {
      query.setLong(1, bankItemId);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          out.add(new StatusRow(
              rows.getString(1), rows.getString(2), rows.getDouble(3), rows.getString(4)));
        }
      }
    }
    return out;
  }

  static void writeBankStatus(
      Connection connection, long bankItemId, List<StatusRow> rows) throws SQLException {
    if (rows.isEmpty()) {
      return;
    }
    String sql =
        "INSERT INTO p8_bank_item_status(bank_item_id,kind,status_key,value,source) VALUES(?,?,?,?,?)";
    try (var insert = connection.prepareStatement(sql)) {
      for (StatusRow row : rows) {
        insert.setLong(1, bankItemId);
        insert.setString(2, row.kind());
        insert.setString(3, row.key());
        insert.setDouble(4, row.value());
        insert.setString(5, row.source());
        insert.addBatch();
      }
      insert.executeBatch();
    }
  }

  static List<Long> itemIds(List<BankItem> items) {
    return items.stream().map(BankItem::id).toList();
  }

  static BankItemStatusPreview readItemStatus(Connection connection, BankItem item)
      throws SQLException {
    if (item == null) {
      return BankItemStatusPreview.EMPTY;
    }
    return readBankStatusMap(connection, List.of(item.id()))
        .getOrDefault(item.id(), BankItemStatusPreview.EMPTY);
  }

  static void postBankGold(
      Connection connection, long character, long owner, int category, long amount,
      GoldTransfer balances, boolean deposit) throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled() || amount <= 0) {
      return;
    }
    String wallet = UnifiedGameLedgerRepository.player(character);
    String bank = "bank:" + (category == 0 ? "character:" : "account:") + owner + ":" + category;
    var ledger = new UnifiedGameLedgerRepository(connection, deposit ? 0xA1F5 : 0xBD4D, null);
    String source = deposit ? wallet : bank;
    String sink = deposit ? bank : wallet;
    long sourceFinal = deposit ? balances.walletGold() : balances.bankGold();
    long sinkFinal = deposit ? balances.bankGold() : balances.walletGold();
    long remaining = amount;
    while (remaining > 0) {
      long units = Math.min(remaining, Integer.MAX_VALUE);
      remaining -= units;
      ledger.transfer(source, sink, "GOLD", 0, units, sourceFinal + remaining, sinkFinal - remaining);
    }
  }
}
