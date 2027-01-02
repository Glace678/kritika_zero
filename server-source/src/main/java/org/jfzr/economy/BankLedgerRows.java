// 【模块职责】读写银行账户、容量与分页物品行。
// 【上游入口与下游输出】BankService 在现有事务中传入连接，按角色、账户及分类查询。
// 【线程模型与不变量】不打开新连接，不独立提交；每次索引都带账户域。
// 【安全修改指南（供人类与轻量 AI 阅读）】改投影后核对个人和共享仓、空槽及扩容。
package org.jfzr.economy;

import java.sql.Connection;
import java.sql.PreparedStatement;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import static org.jfzr.economy.BankService.DEFAULT_CAPACITY;

final class BankLedgerRows {
  private static final Logger log = LoggerFactory.getLogger(BankLedgerRows.class);
  private static final String T_DYE = "p3_dye";
  private static final String T_ENCHANTS = "character_item_enchants";
  private static final String T_JEWEL = "p12_item_jewel_sockets";
  private static final String T_STAR = "p12_item_star_engrave";
  private static final String T_STAR_PIECES = "p12_item_star_engrave_pieces";
  private static final String T_BASE_STATUS = "p12_base_status_state";
  private static final String T_DICE_REFORGE = "p12_dice_reforge_state";
  private static final String T_GIVEN_NAME = "p12_equipment_given_name";

  record ExtAttrRow(String attrTable, int rowSeq, String payloadJson) {}

  record BankItemStatusPreview(
      Map<String, Float> status,
      Map<String, Float> enhanceFactors,
      List<Map<String, Object>> enchants) {
    static final BankItemStatusPreview EMPTY =
        new BankItemStatusPreview(Map.of(), Map.of(), List.of());

    BankItemStatusPreview {
      status = status == null ? Map.of() : status;
      enhanceFactors = enhanceFactors == null ? Map.of() : enhanceFactors;
      enchants = enchants == null ? List.of() : List.copyOf(enchants);
    }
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
    if (bankItemIds == null || bankItemIds.isEmpty()) {
      return Map.of();
    }
    List<Long> uniqueIds = collectPositiveIds(bankItemIds);
    if (uniqueIds.isEmpty()) {
      return Map.of();
    }
    boolean hasStatusTable = TradeModels.tableExists(connection, "p8_bank_item_status");
    boolean hasExtTable = TradeModels.tableExists(connection, "p8_bank_item_ext_attr");
    if (!hasStatusTable && !hasExtTable) {
      return Map.of();
    }
    var statusByItem = new LinkedHashMap<Long, TreeMap<String, Float>>();
    var enhanceByItem = new LinkedHashMap<Long, TreeMap<String, Float>>();
    if (hasStatusTable) {
      String placeholders = String.join(",", Collections.nCopies(uniqueIds.size(), "?"));
      String sql =
          "SELECT bank_item_id,kind,status_key,value FROM p8_bank_item_status "
              + "WHERE bank_item_id IN ("
              + placeholders
              + ") AND kind IN ('STATUS','ENHANCE') ORDER BY bank_item_id,status_key";
      try (var query = connection.prepareStatement(sql)) {
        for (int i = 0; i < uniqueIds.size(); i++) {
          query.setLong(i + 1, uniqueIds.get(i));
        }
        try (var rows = query.executeQuery()) {
          collectStatusRows(rows, statusByItem, enhanceByItem);
        }
      }
    }
    Map<Long, List<Map<String, Object>>> enchantsByItem =
        hasExtTable ? readBankEnchantsMap(connection, uniqueIds) : Map.of();
    return buildStatusPreviews(uniqueIds, statusByItem, enhanceByItem, enchantsByItem);
  }

  static Map<Long, List<Map<String, Object>>> readBankEnchantsMap(
      Connection connection, Collection<Long> bankItemIds) throws SQLException {
    if (bankItemIds == null
        || bankItemIds.isEmpty()
        || !TradeModels.tableExists(connection, "p8_bank_item_ext_attr")) {
      return Map.of();
    }
    List<Long> uniqueIds = collectPositiveIds(bankItemIds);
    if (uniqueIds.isEmpty()) {
      return Map.of();
    }
    String placeholders = String.join(",", Collections.nCopies(uniqueIds.size(), "?"));
    String sql =
        "SELECT bank_item_id,payload_json FROM p8_bank_item_ext_attr "
            + "WHERE attr_table=? AND bank_item_id IN ("
            + placeholders
            + ") ORDER BY bank_item_id,row_seq";
    var grouped = new LinkedHashMap<Long, List<EnchantService.EnchantEntry>>();
    try (var query = connection.prepareStatement(sql)) {
      query.setString(1, T_ENCHANTS);
      for (int i = 0; i < uniqueIds.size(); i++) {
        query.setLong(i + 2, uniqueIds.get(i));
      }
      try (var rows = query.executeQuery()) {
        collectEnchantRows(rows, grouped);
      }
    }
    var wireByItem = new LinkedHashMap<Long, List<Map<String, Object>>>(grouped.size());
    for (var entry : grouped.entrySet()) {
      wireByItem.put(entry.getKey(), EnchantWireQueries.toWireEnchants(entry.getValue()));
    }
    return Collections.unmodifiableMap(wireByItem);
  }

  private static void collectEnchantRows(
      ResultSet rows, Map<Long, List<EnchantService.EnchantEntry>> grouped) throws SQLException {
    while (rows.next()) {
      long bankItemId = rows.getLong(1);
      EnchantService.EnchantEntry entry = parseBankEnchantRow(bankItemId, rows.getString(2));
      if (entry != null) {
        grouped.computeIfAbsent(bankItemId, k -> new ArrayList<>()).add(entry);
      }
    }
  }

  private static EnchantService.EnchantEntry parseBankEnchantRow(
      long bankItemId, String payloadJson) {
    try {
      List<String> v = decodeJsonArray(payloadJson);
      if (v.size() != 10) {
        log.warn("Skipping bank enchant row with unexpected field count {}: bankItemId={}",
            v.size(), bankItemId);
        return null;
      }
      int slotIndex = Integer.parseInt(v.get(0));
      float statValue = (float) Double.parseDouble(v.get(6));
      float relativeRate = (float) Double.parseDouble(v.get(7));
      long appliedAt = Long.parseLong(v.get(9));
      if (!Float.isFinite(statValue) || !Float.isFinite(relativeRate)) {
        log.warn("Skipping bank enchant row with non-finite float: bankItemId={}", bankItemId);
        return null;
      }
      return new EnchantService.EnchantEntry(
          bankItemId, slotIndex, v.get(1), v.get(2), v.get(3),
          v.get(4), v.get(5), statValue, relativeRate, appliedAt);
    } catch (SQLException | NumberFormatException ex) {
      log.warn("Skipping malformed bank enchant JSON row: bankItemId={}", bankItemId, ex);
      return null;
    }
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
      Map<Long, TreeMap<String, Float>> enhanceByItem,
      Map<Long, List<Map<String, Object>>> enchantsByItem) {
    var previews = new LinkedHashMap<Long, BankItemStatusPreview>();
    for (Long id : uniqueIds) {
      TreeMap<String, Float> status = statusByItem.get(id);
      TreeMap<String, Float> enhance = enhanceByItem.get(id);
      List<Map<String, Object>> enchants = enchantsByItem.get(id);
      if (status != null || enhance != null || (enchants != null && !enchants.isEmpty())) {
        Map<String, Float> statusMap =
            status == null ? Map.of() : Collections.unmodifiableMap(status);
        Map<String, Float> enhanceMap =
            enhance == null ? Map.of() : Collections.unmodifiableMap(enhance);
        List<Map<String, Object>> enchantList = enchants == null ? List.of() : enchants;
        previews.put(id, new BankItemStatusPreview(statusMap, enhanceMap, enchantList));
      }
    }
    return Collections.unmodifiableMap(previews);
  }

  static boolean hasBankExtAttrs(Connection connection, long bankItemId) throws SQLException {
    try (var query = connection.prepareStatement(
        "SELECT 1 FROM p8_bank_item_ext_attr WHERE bank_item_id=? LIMIT 1")) {
      query.setLong(1, bankItemId);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  static List<ExtAttrRow> readBankExtAttrs(Connection connection, long bankItemId)
      throws SQLException {
    var out = new ArrayList<ExtAttrRow>();
    String sql =
        "SELECT attr_table,row_seq,payload_json FROM p8_bank_item_ext_attr "
            + "WHERE bank_item_id=? ORDER BY attr_table,row_seq";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, bankItemId);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          out.add(new ExtAttrRow(rows.getString(1), rows.getInt(2), rows.getString(3)));
        }
      }
    }
    return out;
  }

  static void writeBankExtAttrs(
      Connection connection, long bankItemId, List<ExtAttrRow> rows) throws SQLException {
    if (rows.isEmpty()) {
      return;
    }
    String sql =
        "INSERT INTO p8_bank_item_ext_attr(bank_item_id,attr_table,row_seq,payload_json) "
            + "VALUES(?,?,?,?)";
    try (var insert = connection.prepareStatement(sql)) {
      for (ExtAttrRow row : rows) {
        insert.setLong(1, bankItemId);
        insert.setString(2, row.attrTable());
        insert.setInt(3, row.rowSeq());
        insert.setString(4, row.payloadJson());
        insert.addBatch();
      }
      insert.executeBatch();
    }
  }

  static List<ExtAttrRow> readEquipmentExtAttrs(
      Connection connection, long characterId, long instanceId, long itemSerial)
      throws SQLException {
    var out = new ArrayList<ExtAttrRow>();
    collectExtRows(connection, T_DYE,
        "SELECT channel,color FROM p3_dye WHERE instance=? ORDER BY channel",
        out, instanceId, null, rs -> encodeJsonArray(rs.getInt(1), rs.getInt(2)));
    collectExtRows(connection, T_ENCHANTS,
        "SELECT slot_index,enchant_id,scroll_item_id,grade,stat_key,increase_type,"
            + "stat_value,relative_rate,market_product_id,applied_at "
            + "FROM character_item_enchants WHERE inventory_id=? ORDER BY slot_index",
        out, instanceId, null, rs -> encodeJsonArray(
            rs.getInt(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
            rs.getString(6), rs.getDouble(7), rs.getDouble(8), rs.getLong(9), rs.getLong(10)));
    collectExtRows(connection, T_JEWEL,
        "SELECT socket_count,primary_socket_shape_id,secondary_socket_shape_id,"
            + "primary_jewel_id,secondary_jewel_id,updated_at "
            + "FROM p12_item_jewel_sockets WHERE character_id=? AND item_row_id=?",
        out, characterId, instanceId, rs -> encodeJsonArray(
            rs.getInt(1), rs.getString(2), rs.getString(3),
            rs.getString(4), rs.getString(5), rs.getLong(6)));
    collectExtRows(connection, T_STAR,
        "SELECT star_level,updated_at FROM p12_item_star_engrave "
            + "WHERE character_id=? AND item_row_id=?",
        out, characterId, instanceId, rs -> encodeJsonArray(rs.getInt(1), rs.getLong(2)));
    collectExtRows(connection, T_STAR_PIECES,
        "SELECT piece_slot,active,attempt_count,updated_at FROM p12_item_star_engrave_pieces "
            + "WHERE character_id=? AND item_row_id=? ORDER BY piece_slot",
        out, characterId, instanceId, rs -> encodeJsonArray(
            rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getLong(4)));
    collectExtRows(connection, T_BASE_STATUS,
        "SELECT base_status_id,current_value,increase_steps,override_count,"
            + "block_expiration_ms,updated_at FROM p12_base_status_state "
            + "WHERE character_id=? AND instance_id=?",
        out, characterId, instanceId, rs -> encodeJsonArray(
            rs.getString(1), rs.getDouble(2), rs.getInt(3),
            rs.getInt(4), rs.getLong(5), rs.getLong(6)));
    collectExtRows(connection, T_DICE_REFORGE,
        "SELECT option_slot,event_option_id,reforge_count,updated_at "
            + "FROM p12_dice_reforge_state WHERE character_id=? AND instance_id=? ORDER BY option_slot",
        out, characterId, instanceId, rs -> encodeJsonArray(
            rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getLong(4)));
    if (itemSerial > 0L) {
      collectExtRows(connection, T_GIVEN_NAME,
          "SELECT given_name,updated_at FROM p12_equipment_given_name "
              + "WHERE character_id=? AND item_serial=?",
          out, characterId, itemSerial, rs -> encodeJsonArray(rs.getString(1), rs.getLong(2)));
    }
    return out;
  }

  @FunctionalInterface
  private interface RowEncoder {
    String encode(ResultSet rows) throws SQLException;
  }

  private static void collectExtRows(
      Connection connection,
      String table,
      String sql,
      List<ExtAttrRow> out,
      long firstKey,
      Long secondKey,
      RowEncoder encoder)
      throws SQLException {
    if (!TradeModels.tableExists(connection, table)) {
      return;
    }
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, firstKey);
      if (secondKey != null) {
        query.setLong(2, secondKey);
      }
      int seq = 0;
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          out.add(new ExtAttrRow(table, seq++, encoder.encode(rows)));
        }
      }
    }
  }

  static void deleteEquipmentExtAttrs(
      Connection connection, long characterId, long instanceId, long itemSerial)
      throws SQLException {
    deleteIfExists(connection, T_DYE, "DELETE FROM p3_dye WHERE instance=?", instanceId);
    deleteIfExists(
        connection, T_ENCHANTS, "DELETE FROM character_item_enchants WHERE inventory_id=?", instanceId);
    deleteIfExists(
        connection, T_JEWEL,
        "DELETE FROM p12_item_jewel_sockets WHERE character_id=? AND item_row_id=?",
        characterId, instanceId);
    deleteIfExists(
        connection, T_STAR,
        "DELETE FROM p12_item_star_engrave WHERE character_id=? AND item_row_id=?",
        characterId, instanceId);
    deleteIfExists(
        connection, T_STAR_PIECES,
        "DELETE FROM p12_item_star_engrave_pieces WHERE character_id=? AND item_row_id=?",
        characterId, instanceId);
    deleteIfExists(
        connection, T_BASE_STATUS,
        "DELETE FROM p12_base_status_state WHERE character_id=? AND instance_id=?",
        characterId, instanceId);
    deleteIfExists(
        connection, T_DICE_REFORGE,
        "DELETE FROM p12_dice_reforge_state WHERE character_id=? AND instance_id=?",
        characterId, instanceId);
    if (itemSerial > 0L) {
      deleteIfExists(
          connection, T_GIVEN_NAME,
          "DELETE FROM p12_equipment_given_name WHERE character_id=? AND item_serial=?",
          characterId, itemSerial);
    }
  }

  private static void deleteIfExists(
      Connection connection, String table, String sql, Object... args) throws SQLException {
    if (TradeModels.tableExists(connection, table)) {
      EconomyTransaction.change(connection, sql, args);
    }
  }

  static void restoreBankExtAttrsToEquipment(
      Connection connection, long bankItemId, long characterId, long instanceId, long itemSerial)
      throws SQLException {
    List<ExtAttrRow> rows = readBankExtAttrs(connection, bankItemId);
    for (ExtAttrRow row : rows) {
      if (!TradeModels.tableExists(connection, row.attrTable())) {
        continue;
      }
      List<String> v = decodeJsonArray(row.payloadJson());
      restoreExtAttrRow(connection, row.attrTable(), characterId, instanceId, itemSerial, v);
    }
  }

  private static void restoreExtAttrRow(
      Connection connection,
      String table,
      long characterId,
      long instanceId,
      long itemSerial,
      List<String> v)
      throws SQLException {
    try {
      switch (table) {
        case T_DYE -> {
          requireFields(table, v, 2);
          EconomyTransaction.change(connection,
              "INSERT INTO p3_dye(instance,channel,color) VALUES(?,?,?)",
              instanceId, Integer.parseInt(v.get(0)), Integer.parseInt(v.get(1)));
        }
        case T_ENCHANTS -> {
          requireFields(table, v, 10);
          EconomyTransaction.change(connection,
              "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,"
                  + "enchant_id,scroll_item_id,grade,stat_key,increase_type,stat_value,"
                  + "relative_rate,market_product_id,applied_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
              characterId, instanceId, Integer.parseInt(v.get(0)), v.get(1), v.get(2),
              v.get(3), v.get(4), v.get(5), Double.parseDouble(v.get(6)),
              Double.parseDouble(v.get(7)), Long.parseLong(v.get(8)), Long.parseLong(v.get(9)));
        }
        case T_JEWEL -> {
          requireFields(table, v, 6);
          EconomyTransaction.change(connection,
              "INSERT INTO p12_item_jewel_sockets(character_id,item_row_id,socket_count,"
                  + "primary_socket_shape_id,secondary_socket_shape_id,primary_jewel_id,"
                  + "secondary_jewel_id,updated_at) VALUES(?,?,?,?,?,?,?,?)",
              characterId, instanceId, Integer.parseInt(v.get(0)), v.get(1), v.get(2),
              v.get(3), v.get(4), Long.parseLong(v.get(5)));
        }
        case T_STAR -> {
          requireFields(table, v, 2);
          EconomyTransaction.change(connection,
              "INSERT INTO p12_item_star_engrave(character_id,item_row_id,star_level,updated_at) "
                  + "VALUES(?,?,?,?)",
              characterId, instanceId, Integer.parseInt(v.get(0)), Long.parseLong(v.get(1)));
        }
        case T_STAR_PIECES -> {
          requireFields(table, v, 4);
          EconomyTransaction.change(connection,
              "INSERT INTO p12_item_star_engrave_pieces(character_id,item_row_id,piece_slot,"
                  + "active,attempt_count,updated_at) VALUES(?,?,?,?,?,?)",
              characterId, instanceId, Integer.parseInt(v.get(0)), Integer.parseInt(v.get(1)),
              Integer.parseInt(v.get(2)), Long.parseLong(v.get(3)));
        }
        case T_BASE_STATUS -> {
          requireFields(table, v, 6);
          EconomyTransaction.change(connection,
              "INSERT INTO p12_base_status_state(character_id,instance_id,base_status_id,"
                  + "current_value,increase_steps,override_count,block_expiration_ms,updated_at) "
                  + "VALUES(?,?,?,?,?,?,?,?)",
              characterId, instanceId, v.get(0), Double.parseDouble(v.get(1)),
              Integer.parseInt(v.get(2)), Integer.parseInt(v.get(3)),
              Long.parseLong(v.get(4)), Long.parseLong(v.get(5)));
        }
        case T_DICE_REFORGE -> {
          requireFields(table, v, 4);
          EconomyTransaction.change(connection,
              "INSERT INTO p12_dice_reforge_state(character_id,instance_id,option_slot,"
                  + "event_option_id,reforge_count,updated_at) VALUES(?,?,?,?,?,?)",
              characterId, instanceId, Integer.parseInt(v.get(0)), v.get(1),
              Integer.parseInt(v.get(2)), Long.parseLong(v.get(3)));
        }
        case T_GIVEN_NAME -> {
          requireFields(table, v, 2);
          long updatedAt = Long.parseLong(v.get(1));
          if (itemSerial > 0L) {
            EconomyTransaction.change(connection,
                "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) "
                    + "VALUES(?,?,?,?) ON CONFLICT(character_id,item_serial) DO UPDATE SET "
                    + "given_name=excluded.given_name, updated_at=excluded.updated_at",
                characterId, itemSerial, v.get(0), updatedAt);
          }
        }
        default -> throw new SQLException("Unknown bank extended attribute table: " + table);
      }
    } catch (NumberFormatException ex) {
      throw new SQLException("Malformed numeric field in bank extended attribute: " + table, ex);
    }
  }

  private static void requireFields(String table, List<String> values, int expected)
      throws SQLException {
    if (values.size() != expected) {
      throw new SQLException(
          "Unexpected field count for " + table + ": " + values.size() + " != " + expected);
    }
  }

  private static String encodeJsonArray(Object... values) {
    var sb = new StringBuilder("[");
    for (int i = 0; i < values.length; i++) {
      if (i > 0) {
        sb.append(',');
      }
      Object val = values[i];
      if (val instanceof String text) {
        appendJsonString(sb, text);
      } else {
        sb.append(val);
      }
    }
    return sb.append(']').toString();
  }

  private static void appendJsonString(StringBuilder sb, String text) {
    sb.append('"');
    for (int i = 0; i < text.length(); i++) {
      char ch = text.charAt(i);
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
    sb.append('"');
  }

  private static List<String> decodeJsonArray(String json) throws SQLException {
    if (json == null || json.length() < 2 || json.charAt(0) != '[') {
      throw new SQLException("Malformed bank extended attribute payload");
    }
    var out = new ArrayList<String>();
    int idx = 1;
    int len = json.length();
    while (idx < len && json.charAt(idx) != ']') {
      while (idx < len && Character.isWhitespace(json.charAt(idx))) {
        idx++;
      }
      if (idx >= len) {
        throw new SQLException("Unterminated bank extended attribute payload");
      }
      if (json.charAt(idx) == '"') {
        idx = readJsonString(json, idx + 1, out);
      } else {
        idx = readJsonNumber(json, idx, out);
      }
      while (idx < len && Character.isWhitespace(json.charAt(idx))) {
        idx++;
      }
      if (idx < len && json.charAt(idx) == ',') {
        idx++;
      } else if (idx >= len || json.charAt(idx) != ']') {
        throw new SQLException("Expected delimiter in bank extended attribute payload");
      }
    }
    return out;
  }

  private static int readJsonString(String json, int start, List<String> out) throws SQLException {
    var sb = new StringBuilder();
    int i = start;
    while (i < json.length()) {
      char ch = json.charAt(i++);
      if (ch == '"') {
        out.add(sb.toString());
        return i;
      }
      if (ch != '\\') {
        sb.append(ch);
        continue;
      }
      if (i >= json.length()) {
        throw new SQLException("Unterminated escape in bank extended attribute payload");
      }
      char esc = json.charAt(i++);
      switch (esc) {
        case '"', '\\', '/' -> sb.append(esc);
        case 'b' -> sb.append('\b');
        case 'f' -> sb.append('\f');
        case 'n' -> sb.append('\n');
        case 'r' -> sb.append('\r');
        case 't' -> sb.append('\t');
        case 'u' -> {
          if (i + 4 > json.length()) {
            throw new SQLException("Truncated unicode escape in bank extended attribute payload");
          }
          sb.append((char) Integer.parseInt(json.substring(i, i + 4), 16));
          i += 4;
        }
        default -> throw new SQLException("Invalid escape in bank extended attribute payload: " + esc);
      }
    }
    throw new SQLException("Unterminated string in bank extended attribute payload");
  }

  private static int readJsonNumber(String json, int start, List<String> out) throws SQLException {
    int i = start;
    while (i < json.length()) {
      char ch = json.charAt(i);
      if (ch == ',' || ch == ']' || Character.isWhitespace(ch)) {
        break;
      }
      i++;
    }
    if (i == start) {
      throw new SQLException("Empty token in bank extended attribute payload");
    }
    out.add(json.substring(start, i));
    return i;
  }
}
