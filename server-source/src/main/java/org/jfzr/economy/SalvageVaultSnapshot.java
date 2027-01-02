// 【模块职责】保存已验证的可逆分解快照，禁止以预览字节充当持久化授权。
// 【上游入口与下游输出】事务内冻结装备行、属性、强化保底与生产原生编码；同一背包槽原样回填。
// 【线程模型与不变量】仅由持 SQLite 即时写锁的调用方执行；未知列、关系或序列冲突时拒绝。
// 【安全修改指南】只对已核实的未镶宝独立装备开放；新增原生词条或宝石必须先验证真实存储关系。
package org.jfzr.economy;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeItemCodec;

final class SalvageVaultSnapshot {
  static final int CAPACITY = 64;
  private static final int MAX_NATIVE_BYTES = 16384;
  private static final LocalDateTime EPOCH = LocalDateTime.of(1400, 1, 1, 0, 0);
  private static final long LEGACY_NO_LOCK =
      ChronoUnit.MICROS.between(EPOCH, LocalDateTime.of(1900, 1, 1, 0, 0));
  private static final long LEGACY_NO_EXPIRATION =
      ChronoUnit.MICROS.between(EPOCH, LocalDateTime.of(9999, 12, 31, 0, 0));
  private static final String BASE_FIELDS = "id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
      + "item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,"
      + "created_at,option_choice,tab";
  private static final String SNAPSHOT_FIELDS = BASE_FIELDS + ",expire_time,is_bound";
  private static final Set<String> BASE_COLUMNS = Set.of(BASE_FIELDS.split(","));
  private static final Set<String> KNOWN_CASCADE =
      Set.of("solo_enhance_blessing", "economy_enhance_pity", "p3_worn", "p3_dye");
  private static final List<TableRef> UNSUPPORTED_EXTENSION_TABLES = List.of(
      new TableRef("p12_item_star_engrave", "item_row_id"),
      new TableRef("p12_item_star_engrave_pieces", "item_row_id"),
      new TableRef("p12_base_status_state", "instance_id"),
      new TableRef("p12_dice_reforge_state", "instance_id"),
      new TableRef("pending_reidentify_options", "instance_id"));

  private record TableRef(String table, String idColumn) {}
  record Ticket(long id, long owner, long uid, int fee, FeatureDb.InvRow item, byte[] nativeBytes) {}

  private SalvageVaultSnapshot() {}

  static void makeTables(Connection connection) throws SQLException {
    try (var sql = connection.createStatement()) {
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p14_salvage_recovery (
            ticket INTEGER PRIMARY KEY AUTOINCREMENT, uid INTEGER NOT NULL UNIQUE,
            fee INTEGER NOT NULL CHECK(fee>=0), native_bytes BLOB NOT NULL
              CHECK(length(native_bytes) BETWEEN 1 AND 16384),
            id INTEGER NOT NULL UNIQUE, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL,
            slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER,
            item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, grade TEXT, durability REAL,
            stack_count INTEGER NOT NULL CHECK(stack_count=1), equipped INTEGER NOT NULL CHECK(equipped=0),
            enhance_level INTEGER NOT NULL, created_at TEXT, option_choice TEXT, expire_time TEXT,
            tab INTEGER NOT NULL, is_bound INTEGER NOT NULL DEFAULT 0
          ) STRICT
          """);
      ensureRecoveryBoundColumn(connection, sql);
      sql.execute("""
          CREATE INDEX IF NOT EXISTS p14_salvage_recovery_owner
          ON p14_salvage_recovery(character_id,ticket)
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p14_salvage_recovery_status (
            ticket INTEGER NOT NULL REFERENCES p14_salvage_recovery(ticket) ON DELETE CASCADE,
            kind TEXT NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL,
            PRIMARY KEY(ticket,kind,status_key)
          ) STRICT, WITHOUT ROWID
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p14_salvage_recovery_pity (
            ticket INTEGER PRIMARY KEY REFERENCES p14_salvage_recovery(ticket) ON DELETE CASCADE,
            old_misses INTEGER, ledger_uid INTEGER, ledger_level INTEGER, ledger_misses INTEGER
          ) STRICT
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p14_salvage_recovery_return (
            ticket INTEGER NOT NULL REFERENCES p14_salvage_recovery(ticket) ON DELETE CASCADE,
            item_id TEXT NOT NULL, qty INTEGER NOT NULL CHECK(qty BETWEEN 1 AND 1000000),
            PRIMARY KEY(ticket,item_id)
          ) STRICT, WITHOUT ROWID
          """);
      makeExtendedTables(sql);
    }
  }

  private static void makeExtendedTables(java.sql.Statement sql) throws SQLException {
    sql.execute("""
        CREATE TABLE IF NOT EXISTS p14_salvage_recovery_enchant (
          ticket INTEGER NOT NULL REFERENCES p14_salvage_recovery(ticket) ON DELETE CASCADE,
          slot_index INTEGER NOT NULL,
          enchant_id TEXT NOT NULL,
          scroll_item_id TEXT NOT NULL,
          grade TEXT NOT NULL,
          stat_key TEXT NOT NULL,
          increase_type TEXT NOT NULL,
          stat_value REAL NOT NULL,
          relative_rate REAL NOT NULL,
          market_product_id INTEGER NOT NULL,
          applied_at INTEGER NOT NULL,
          PRIMARY KEY(ticket,slot_index)
        ) STRICT, WITHOUT ROWID
        """);
    sql.execute("""
        CREATE TABLE IF NOT EXISTS p14_salvage_recovery_socket (
          ticket INTEGER PRIMARY KEY REFERENCES p14_salvage_recovery(ticket) ON DELETE CASCADE,
          socket_count INTEGER NOT NULL CHECK(socket_count BETWEEN 0 AND 2),
          primary_socket_shape_id TEXT NOT NULL,
          secondary_socket_shape_id TEXT NOT NULL,
          primary_jewel_id TEXT NOT NULL,
          secondary_jewel_id TEXT NOT NULL,
          updated_at INTEGER NOT NULL
        ) STRICT
        """);
  }

  static void verifySchema(Connection connection) throws SQLException {
    if (count(connection, "SELECT foreign_keys FROM pragma_foreign_keys") != 1) {
      throw new SQLException("Salvage recovery needs foreign keys");
    }
    var columns = new HashSet<String>();
    try (var sql = connection.createStatement();
        var rows = sql.executeQuery("PRAGMA table_xinfo(character_inventory)")) {
      while (rows.next()) {
        if (rows.getInt("hidden") != 0 || !columns.add(rows.getString("name"))) {
          throw new IllegalArgumentException("Unsupported inventory fields");
        }
      }
    }
    Set<String> expectedColumns = expectedColumns(hasExpireTime(connection), hasIsBound(connection));
    if (!expectedColumns.equals(columns)) {
      throw new IllegalArgumentException("Inventory fields not yet certified for recovery");
    }
    String links = """
        SELECT DISTINCT s.name FROM sqlite_schema s, pragma_foreign_key_list(s.name) fk
        WHERE s.type='table' AND lower(fk."table")='character_inventory'
        """;
    try (var sql = connection.createStatement(); var rows = sql.executeQuery(links)) {
      while (rows.next()) {
        if (!KNOWN_CASCADE.contains(rows.getString(1))) {
          throw new IllegalArgumentException("Unknown inventory reference, no destructive action allowed");
        }
      }
    }
  }

  static void ensureCapacity(Connection connection, long owner, int next) throws SQLException {
    long existing = count(connection, "SELECT count(*) FROM p14_salvage_recovery WHERE character_id=?", owner);
    if (next <= 0 || existing + next > CAPACITY) {
      throw new IllegalArgumentException("Full salvage recovery vault");
    }
  }

  static long capture(Connection connection, long owner, long instance, int fee) throws SQLException {
    boolean hasExpireTime = hasExpireTime(connection);
    boolean hasIsBound = hasIsBound(connection);
    FeatureDb.InvRow item = inventoryRow(connection, owner, instance, hasExpireTime);
    long uid = StockIdentity.owned(connection, owner, instance);
    byte[] nativeBytes = nativeEncoding(connection, item, hasExpireTime);
    rejectReferenced(connection, instance, uid);
    String selectFields = captureSelectFields(hasExpireTime, hasIsBound);
    String insert = "INSERT INTO p14_salvage_recovery(uid,fee,native_bytes," + SNAPSHOT_FIELDS
        + ") SELECT ?,?,?," + selectFields + " FROM character_inventory WHERE id=? AND character_id=? AND "
        + "((COALESCE(item_serial_hi,0)<<32) | (item_serial & 4294967295))=?";
    requireOne(EconomyTransaction.change(connection, insert, uid, fee, nativeBytes, instance, owner, uid));
    long ticket = EconomyTransaction.lastId(connection);
    saveAttributes(connection, ticket, owner, instance, uid);
    return ticket;
  }

  private static void rejectReferenced(Connection connection, long id, long uid) throws SQLException {
    if (count(connection, "SELECT count(*) FROM character_equipment WHERE instance_id=?", id) != 0
        || inMerchantEscrow(connection, uid)) {
      throw new IllegalArgumentException("Item is not available for a single-owner recovery snapshot");
    }
    for (String related : List.of("p3_worn", "p3_dye")) {
      String reference = "SELECT count(*) FROM " + related + " WHERE instance=?";
      if (StockIdentity.table(connection, related) && count(connection, reference, id) != 0) {
        throw new IllegalArgumentException("Dye or wear relations are not recoverable yet");
      }
    }
    for (TableRef ref : UNSUPPORTED_EXTENSION_TABLES) {
      String reference = "SELECT count(*) FROM " + ref.table() + " WHERE " + ref.idColumn() + "=?";
      if (StockIdentity.table(connection, ref.table()) && count(connection, reference, id) != 0) {
        throw new IllegalArgumentException(
            "Extended progression state (" + ref.table() + ") is not recoverable yet");
      }
    }
  }

  private static boolean inMerchantEscrow(Connection connection, long uid) throws SQLException {
    return StockIdentity.table(connection, "track2_merchant_sale") && count(connection, """
        SELECT count(*) FROM track2_merchant_sale
        WHERE was_full=1 AND ((serial_hi<<32) | (serial_lo & 4294967295))=?
        """, uid) != 0;
  }

  private static void saveAttributes(Connection connection, long ticket, long owner, long instance, long uid)
      throws SQLException {
    String wrongOwner = "SELECT count(*) FROM solo_enhance_blessing WHERE instance_id=? AND character_id<>?";
    String wrongUid = "SELECT count(*) FROM economy_enhance_pity WHERE instance_id=? AND item_uid<>?";
    if (count(connection, wrongOwner, instance, owner) != 0 || count(connection, wrongUid, instance, uid) != 0) {
      throw new IllegalArgumentException("Unknown blessing identity");
    }
    EconomyTransaction.change(connection, """
        INSERT INTO p14_salvage_recovery_status(ticket,kind,status_key,value,source)
        SELECT ?,kind,status_key,value,source FROM equipment_instance_status WHERE instance_id=?
        """, ticket, instance);
    requireOne(EconomyTransaction.change(connection, """
        INSERT INTO p14_salvage_recovery_pity(ticket,old_misses,ledger_uid,ledger_level,ledger_misses)
        SELECT ?,(SELECT misses FROM solo_enhance_blessing
                  WHERE instance_id=c.id AND character_id=c.character_id),p.item_uid,p.level,p.misses
        FROM character_inventory c LEFT JOIN economy_enhance_pity p ON c.id=p.instance_id
        WHERE c.id=? AND c.character_id=?
        """, ticket, instance, owner));
    saveEnchants(connection, ticket, owner, instance);
    saveSockets(connection, ticket, owner, instance);
  }

  private static void saveEnchants(Connection connection, long ticket, long owner, long instance)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "character_item_enchants")) {
      return;
    }
    String wrongOwner =
        "SELECT count(*) FROM character_item_enchants WHERE inventory_id=? AND character_id<>?";
    if (count(connection, wrongOwner, instance, owner) != 0) {
      throw new IllegalArgumentException("Unknown enchant identity");
    }
    EconomyTransaction.change(connection, """
        INSERT INTO p14_salvage_recovery_enchant(
          ticket,slot_index,enchant_id,scroll_item_id,grade,stat_key,
          increase_type,stat_value,relative_rate,market_product_id,applied_at)
        SELECT ?,slot_index,enchant_id,scroll_item_id,grade,stat_key,
          increase_type,stat_value,relative_rate,market_product_id,applied_at
        FROM character_item_enchants WHERE inventory_id=? AND character_id=?
        """, ticket, instance, owner);
  }

  private static void saveSockets(Connection connection, long ticket, long owner, long instance)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_item_jewel_sockets")) {
      return;
    }
    String wrongOwner =
        "SELECT count(*) FROM p12_item_jewel_sockets WHERE item_row_id=? AND character_id<>?";
    if (count(connection, wrongOwner, instance, owner) != 0) {
      throw new IllegalArgumentException("Unknown jewel socket identity");
    }
    EconomyTransaction.change(connection, """
        INSERT INTO p14_salvage_recovery_socket(
          ticket,socket_count,primary_socket_shape_id,secondary_socket_shape_id,
          primary_jewel_id,secondary_jewel_id,updated_at)
        SELECT ?,socket_count,primary_socket_shape_id,secondary_socket_shape_id,
          primary_jewel_id,secondary_jewel_id,updated_at
        FROM p12_item_jewel_sockets WHERE item_row_id=? AND character_id=?
        """, ticket, instance, owner);
  }

  static void purgeSnapshottedAttributes(Connection connection, long owner, long instance)
      throws SQLException {
    if (TradeModels.tableExists(connection, "character_item_enchants")) {
      EconomyTransaction.change(connection,
          "DELETE FROM character_item_enchants WHERE inventory_id=? AND character_id=?",
          instance, owner);
    }
    if (TradeModels.tableExists(connection, "p12_item_jewel_sockets")) {
      EconomyTransaction.change(connection,
          "DELETE FROM p12_item_jewel_sockets WHERE item_row_id=? AND character_id=?",
          instance, owner);
    }
  }

  static Ticket stored(Connection connection, long owner, long ticket) throws SQLException {
    String sql = "SELECT uid,fee,id,slot_index,tab,item_row_id,item_id,option_choice,native_bytes "
        + "FROM p14_salvage_recovery WHERE ticket=? AND character_id=?";
    try (var read = connection.prepareStatement(sql)) {
      read.setLong(1, ticket);
      read.setLong(2, owner);
      try (var row = read.executeQuery()) {
        if (!row.next()) {
          throw new IllegalArgumentException("No active recovery for this character");
        }
        var item = new FeatureDb.InvRow(row.getLong(3), row.getInt(4), row.getInt(5),
            row.getLong(6), row.getString(7), 1, false, row.getString(8));
        return new Ticket(ticket, owner, row.getLong(1), row.getInt(2), item, row.getBytes(9));
      }
    }
  }

  static void checkDestination(Connection connection, Ticket stored) throws Exception {
    var item = stored.item();
    StockIdentity.verify(connection, stored.uid(), 0);
    rejectReferenced(connection, item.id(), stored.uid());
    if (item.slot() < 0 || item.slot() >= InventoryCapacityDao.capacity(connection, stored.owner(), item.tab())
        || count(connection, "SELECT count(*) FROM character_inventory WHERE id=?", item.id()) != 0
        || count(connection, """
            SELECT count(*) FROM character_inventory WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0
            """, stored.owner(), item.tab(), item.slot()) != 0) {
      throw new IllegalArgumentException("Original bag slot or identity is no longer free");
    }
    if (count(connection, """
        SELECT count(*) FROM ItemInfo i WHERE i.row_id=? AND i.Id=?
          AND (COALESCE(CAST(i.MaxPossessionLimit AS INTEGER),0)<=0 OR
            (SELECT COALESCE(SUM(v.stack_count),0) FROM character_inventory v
             WHERE v.character_id=? AND v.item_id=i.Id)<CAST(i.MaxPossessionLimit AS INTEGER))
        """, item.itemRowId(), item.itemId(), stored.owner()) != 1) {
      throw new IllegalArgumentException("Original item definition is no longer exact");
    }
  }

  static void restore(Connection connection, Ticket stored) throws SQLException {
    boolean hasExpireTime = hasExpireTime(connection);
    boolean hasIsBound = hasIsBound(connection);
    boolean snapshotHasIsBound = hasIsBound && hasColumn(connection, "p14_salvage_recovery", "is_bound");
    String targetFields = restoreTargetFields(hasExpireTime, hasIsBound);
    String selectFields = restoreSelectFields(hasExpireTime, hasIsBound, snapshotHasIsBound);
    String insert = "INSERT INTO character_inventory(" + targetFields + ") SELECT " + selectFields
        + " FROM p14_salvage_recovery WHERE ticket=? AND character_id=?";
    requireOne(EconomyTransaction.change(connection, insert, stored.id(), stored.owner()));
    EconomyTransaction.change(connection, """
        INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source)
        SELECT ?,kind,status_key,value,source FROM p14_salvage_recovery_status WHERE ticket=?
        """, stored.item().id(), stored.id());
    restorePity(connection, stored);
    restoreEnchants(connection, stored);
    restoreSockets(connection, stored);
    StockIdentity.assertStack(connection, stored.owner(), stored.uid(), stored.item().itemId(), 1);
    if (!Arrays.equals(stored.nativeBytes(), nativeEncoding(connection, stored.item(), hasExpireTime))) {
      throw new IllegalArgumentException("Native inventory encoding changed; restore rolled back");
    }
  }

  private static void restoreEnchants(Connection connection, Ticket stored) throws SQLException {
    if (!TradeModels.tableExists(connection, "p14_salvage_recovery_enchant")) {
      return;
    }
    long expected = count(connection,
        "SELECT count(*) FROM p14_salvage_recovery_enchant WHERE ticket=?", stored.id());
    if (expected == 0) {
      return;
    }
    if (!TradeModels.tableExists(connection, "character_item_enchants")) {
      throw new SQLException("Missing character_item_enchants table for recovery");
    }
    EconomyTransaction.change(connection,
        "DELETE FROM character_item_enchants WHERE inventory_id=?", stored.item().id());
    int restored = EconomyTransaction.change(connection, """
        INSERT INTO character_item_enchants(
          character_id,inventory_id,slot_index,enchant_id,scroll_item_id,grade,stat_key,
          increase_type,stat_value,relative_rate,market_product_id,applied_at)
        SELECT ?,?,slot_index,enchant_id,scroll_item_id,grade,stat_key,
          increase_type,stat_value,relative_rate,market_product_id,applied_at
        FROM p14_salvage_recovery_enchant WHERE ticket=?
        """, stored.owner(), stored.item().id(), stored.id());
    if (restored != expected) {
      throw new SQLException("Recovery enchant record not restored completely");
    }
  }

  private static void restoreSockets(Connection connection, Ticket stored) throws SQLException {
    if (!TradeModels.tableExists(connection, "p14_salvage_recovery_socket")) {
      return;
    }
    long expected = count(connection,
        "SELECT count(*) FROM p14_salvage_recovery_socket WHERE ticket=?", stored.id());
    if (expected == 0) {
      return;
    }
    if (!TradeModels.tableExists(connection, "p12_item_jewel_sockets")) {
      throw new SQLException("Missing p12_item_jewel_sockets table for recovery");
    }
    EconomyTransaction.change(connection,
        "DELETE FROM p12_item_jewel_sockets WHERE character_id=? AND item_row_id=?",
        stored.owner(), stored.item().id());
    int restored = EconomyTransaction.change(connection, """
        INSERT INTO p12_item_jewel_sockets(
          character_id,item_row_id,socket_count,primary_socket_shape_id,
          secondary_socket_shape_id,primary_jewel_id,secondary_jewel_id,updated_at)
        SELECT ?,?,socket_count,primary_socket_shape_id,
          secondary_socket_shape_id,primary_jewel_id,secondary_jewel_id,updated_at
        FROM p14_salvage_recovery_socket WHERE ticket=?
        """, stored.owner(), stored.item().id(), stored.id());
    if (restored != expected) {
      throw new SQLException("Recovery socket record not restored completely");
    }
  }

  private static void restorePity(Connection connection, Ticket stored) throws SQLException {
    long ticket = stored.id();
    long row = stored.item().id();
    String archived = "SELECT count(*) FROM p14_salvage_recovery_pity WHERE ticket=?";
    if (count(connection, archived, ticket) != 1) {
      throw new SQLException("Missing recovery pity record");
    }
    int legacy = EconomyTransaction.change(connection, """
        INSERT INTO solo_enhance_blessing(instance_id,character_id,misses)
        SELECT ?,?,old_misses FROM p14_salvage_recovery_pity WHERE ticket=? AND old_misses IS NOT NULL
        """, row, stored.owner(), ticket);
    int unified = EconomyTransaction.change(connection, """
        INSERT INTO economy_enhance_pity(instance_id,item_uid,level,misses)
        SELECT ?,ledger_uid,ledger_level,ledger_misses FROM p14_salvage_recovery_pity
        WHERE ticket=? AND ledger_misses IS NOT NULL AND ledger_uid=?
        """, row, ticket, stored.uid());
    if (legacy != count(connection, archived + " AND old_misses IS NOT NULL", ticket)
        || unified != count(connection, archived + " AND ledger_misses IS NOT NULL", ticket)) {
      throw new SQLException("Recovery pity record not restored completely");
    }
  }

  private static FeatureDb.InvRow inventoryRow(
      Connection connection, long owner, long id, boolean hasExpireTime) throws SQLException {
    StringBuilder sql = new StringBuilder("""
        SELECT v.slot_index,v.tab,v.item_row_id,v.item_id,v.option_choice
        FROM character_inventory v JOIN ItemInfo info ON v.item_row_id=info.row_id AND v.item_id=info.Id
        WHERE v.id=? AND v.character_id=? AND v.stack_count=1 AND v.equipped=0 AND v.slot_index>=0""");
    if (hasExpireTime) {
      sql.append(" AND (v.expire_time IS NULL OR v.expire_time='')");
    }
    try (var read = connection.prepareStatement(sql.toString())) {
      read.setLong(1, id);
      read.setLong(2, owner);
      try (var row = read.executeQuery()) {
        if (!row.next()) {
          throw new IllegalArgumentException("Item is not eligible for disassembly recovery");
        }
        return new FeatureDb.InvRow(id, row.getInt(1), row.getInt(2), row.getLong(3), row.getString(4),
            1, false, row.getString(5));
      }
    }
  }

  private static byte[] nativeEncoding(
      Connection connection, FeatureDb.InvRow row, boolean hasExpireTime) throws SQLException {
    var props = hasExpireTime
        ? InventoryItemBusiness.inventory(connection, row, 1)
        : legacyInventoryProps(connection, row);
    if (!"".equals(props.get("PrimaryJewelId")) || !"".equals(props.get("SecondaryJewelId"))
        || !List.of().equals(props.get("IdentifiedOptions"))) {
      throw new IllegalArgumentException("Uncertified native jewel/identify payload");
    }
    byte[] bytes = NativeItemCodec.encode(props);
    if (bytes.length == 0 || bytes.length > MAX_NATIVE_BYTES) {
      throw new IllegalArgumentException("Invalid recovery wire witness");
    }
    return bytes;
  }

  private static Map<String, Object> legacyInventoryProps(
      Connection connection, FeatureDb.InvRow row) throws SQLException {
    String sql = """
        SELECT v.character_id,v.item_id,v.tab,v.grade,v.durability,v.enhance_level,
               i.EquipInfo_MaxDurability
        FROM character_inventory v
        LEFT JOIN ItemInfo i ON i.row_id=(SELECT MIN(j.row_id) FROM ItemInfo j WHERE j.Id=v.item_id)
        WHERE v.id=?""";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, row.id());
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing legacy inventory row: " + row.id());
        }
        if (!row.itemId().equals(rows.getString("item_id")) || row.tab() != rows.getInt("tab")) {
          throw new IllegalStateException("Inventory identity changed: " + row.id());
        }
        String grade = rows.getString("grade");
        if (grade == null || grade.isBlank()) {
          throw new IllegalStateException("Missing persisted inventory grade: " + row.id());
        }
        float durability = rows.getFloat("durability");
        float maxDurability = parseMaxDurability(rows.getString("EquipInfo_MaxDurability"), durability);
        long characterId = rows.getLong("character_id");
        Map<String, Float> status = readInstanceValues(connection, row.id(), "STATUS");
        Map<String, Float> enhance = readInstanceValues(connection, row.id(), "ENHANCE");
        var enchants = EnchantService.loadWireEnchants(connection, characterId, row.id());
        var props = NativeItemCodec.basic(
            ItemHash.of(row.itemId()), row.id(), 1, grade, durability, maxDurability,
            status, LEGACY_NO_LOCK, LEGACY_NO_EXPIRATION, enchants);
        props.put("EnhanceLevel", (long) rows.getInt("enhance_level"));
        props.put("EnhanceFactors", enhance.entrySet().stream()
            .map(e -> Map.<String, Object>of("Key", e.getKey(), "Value", e.getValue()))
            .toList());
        return props;
      }
    }
  }

  private static float parseMaxDurability(String value, float fallback) {
    float parsed = value != null && !value.isBlank() ? Float.parseFloat(value) : fallback;
    if (!Float.isFinite(parsed) || parsed < 0.0F) {
      throw new IllegalArgumentException("Invalid database maximum durability");
    }
    return parsed;
  }

  private static Map<String, Float> readInstanceValues(
      Connection connection, long instance, String kind) throws SQLException {
    var values = new TreeMap<String, Float>();
    String sql = "SELECT status_key,value FROM equipment_instance_status "
        + "WHERE instance_id=? AND kind=? ORDER BY status_key";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, instance);
      query.setString(2, kind);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          values.put(rows.getString(1), rows.getFloat(2));
        }
      }
    }
    return values;
  }

  private static void ensureRecoveryBoundColumn(Connection connection, java.sql.Statement sql)
      throws SQLException {
    if (!hasColumn(connection, "p14_salvage_recovery", "is_bound")) {
      sql.execute("ALTER TABLE p14_salvage_recovery ADD COLUMN is_bound INTEGER NOT NULL DEFAULT 0");
    }
  }

  private static Set<String> expectedColumns(boolean hasExpireTime, boolean hasIsBound) {
    var expected = new HashSet<String>(BASE_COLUMNS);
    if (hasExpireTime) {
      expected.add("expire_time");
    }
    if (hasIsBound) {
      expected.add("is_bound");
    }
    return expected;
  }

  private static String captureSelectFields(boolean hasExpireTime, boolean hasIsBound) {
    StringBuilder fields = new StringBuilder(BASE_FIELDS);
    fields.append(hasExpireTime ? ",expire_time" : ",''");
    fields.append(hasIsBound ? ",COALESCE(is_bound,0)" : ",0");
    return fields.toString();
  }

  private static String restoreTargetFields(boolean hasExpireTime, boolean hasIsBound) {
    StringBuilder fields = new StringBuilder(BASE_FIELDS);
    if (hasExpireTime) {
      fields.append(",expire_time");
    }
    if (hasIsBound) {
      fields.append(",is_bound");
    }
    return fields.toString();
  }

  private static String restoreSelectFields(
      boolean hasExpireTime, boolean hasIsBound, boolean snapshotHasIsBound) {
    StringBuilder fields = new StringBuilder(BASE_FIELDS);
    if (hasExpireTime) {
      fields.append(",expire_time");
    }
    if (hasIsBound) {
      fields.append(snapshotHasIsBound ? ",is_bound" : ",0");
    }
    return fields.toString();
  }

  static boolean hasExpireTime(Connection connection) throws SQLException {
    return hasColumn(connection, "character_inventory", "expire_time");
  }

  static boolean hasIsBound(Connection connection) throws SQLException {
    return hasColumn(connection, "character_inventory", "is_bound");
  }

  private static boolean hasColumn(Connection connection, String table, String column)
      throws SQLException {
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rows.next()) {
        if (column.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  static long count(Connection connection, String sql, Object... args) throws SQLException {
    try (var prepared = connection.prepareStatement(sql)) {
      for (int index = 0; index < args.length; index++) {
        prepared.setObject(index + 1, args[index]);
      }
      try (var row = prepared.executeQuery()) {
        if (!row.next()) {
          throw new SQLException("Missing recovery snapshot result");
        }
        return row.getLong(1);
      }
    }
  }

  static void requireOne(int changes) throws SQLException {
    if (changes != 1) {
      throw new SQLException("Expected a single complete recovery record");
    }
  }
}
