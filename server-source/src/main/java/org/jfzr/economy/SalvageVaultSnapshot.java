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
  private static final String LEGACY_FIELDS = "id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
      + "item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,"
      + "created_at,option_choice,tab";
  private static final String LEGACY_SELECT_FIELDS = "id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
      + "item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,"
      + "created_at,option_choice,'',tab";
  private static final String FIELDS = "id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
      + "item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,"
      + "created_at,option_choice,expire_time,tab";
  private static final Set<String> COLUMNS = Set.of(FIELDS.split(","));
  private static final Set<String> LEGACY_COLUMNS = Set.of(LEGACY_FIELDS.split(","));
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

  private record RowData(
      long id, long characterId, int slotKey, int slotIndex, long itemSerial, Long itemSerialHi,
      String itemId, long itemRowId, String grade, Double durability, int stackCount, int equipped,
      int enhanceLevel, String createdAt, String optionChoice, String expireTime, int tab) {}

  private record StatusRow(String kind, String statusKey, double value, String source) {}

  private record PityRow(Integer oldMisses, Long ledgerUid, Integer ledgerLevel, Integer ledgerMisses) {}

  private record EnchantRow(
      int slotIndex, String enchantId, String scrollItemId, String grade, String statKey,
      String increaseType, double statValue, double relativeRate, long marketProductId, long appliedAt) {}

  private record SocketRow(
      int socketCount, String primarySocketShapeId, String secondarySocketShapeId,
      String primaryJewelId, String secondaryJewelId, long updatedAt) {}

  record StagedSnapshot(
      long uid, int fee, byte[] nativeBytes, RowData row, List<StatusRow> statuses,
      PityRow pity, List<EnchantRow> enchants, SocketRow socket) {}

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
            tab INTEGER NOT NULL
          ) STRICT
          """);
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
    Set<String> expectedColumns = hasExpireTime(connection) ? COLUMNS : LEGACY_COLUMNS;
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

  /**
   * 为分解恢复预留至多 {@code min(requested, CAPACITY)} 个槽位：
   * 超出上限时同事务按 {@code ticket ASC} 优先淘汰本角色最旧的纯分解票据（不动商人恢复票据），
   * 返回实际可用槽位数（若全部被商人票据占满则返回 0，供调用方平滑降级普通分解）。
   */
  static int prepareSalvageCapacity(Connection connection, long owner, int requested)
      throws SQLException {
    if (requested <= 0) {
      return 0;
    }
    int desired = Math.min(requested, CAPACITY);
    long existing = count(connection, "SELECT count(*) FROM p14_salvage_recovery WHERE character_id=?", owner);
    long freeSlots = Math.max(0L, CAPACITY - existing);
    if (freeSlots < desired) {
      evictOldestSalvageTickets(connection, owner, (int) (desired - freeSlots));
      existing = count(connection, "SELECT count(*) FROM p14_salvage_recovery WHERE character_id=?", owner);
    }
    return (int) Math.max(0L, Math.min(desired, CAPACITY - existing));
  }

  private static void evictOldestSalvageTickets(Connection connection, long owner, int limit)
      throws SQLException {
    if (limit <= 0) {
      return;
    }
    String merchantGuard = MerchantRecoveryVault.exists(connection)
        ? " AND NOT EXISTS(SELECT 1 FROM p14_merchant_recovery m WHERE m.ticket=v.ticket)"
        : "";
    String selectSql = "SELECT v.ticket FROM p14_salvage_recovery v"
        + " WHERE v.character_id=?" + merchantGuard + " ORDER BY v.ticket ASC LIMIT ?";
    var tickets = new java.util.ArrayList<Long>(limit);
    try (var read = connection.prepareStatement(selectSql)) {
      read.setLong(1, owner);
      read.setInt(2, limit);
      try (var rows = read.executeQuery()) {
        while (rows.next()) {
          tickets.add(rows.getLong(1));
        }
      }
    }
    for (long ticket : tickets) {
      requireOne(EconomyTransaction.change(connection,
          "DELETE FROM p14_salvage_recovery WHERE ticket=? AND character_id=?", ticket, owner));
    }
  }

  /**
   * 只读判定单件装备是否满足分解恢复快照全部前置条件，不修改任何数据库状态。
   */
  static boolean isRecoverable(Connection connection, long owner, long instance) throws SQLException {
    boolean hasExpireTime = hasExpireTime(connection);
    FeatureDb.InvRow item = findInventoryRow(connection, owner, instance, hasExpireTime);
    if (item == null) {
      return false;
    }
    long rawSerial = readRawSerial(connection, owner, instance);
    if (rawSerial == 0L || StockIdentity.countActiveCustody(connection, rawSerial) != 1L) {
      return false;
    }
    if (hasUnsupportedRelation(connection, instance, rawSerial)
        || hasAttributeOwnerMismatch(connection, owner, instance, rawSerial)) {
      return false;
    }
    try {
      nativeEncoding(connection, item, hasExpireTime);
      return true;
    } catch (IllegalArgumentException | IllegalStateException unsupported) {
      return false;
    }
  }

  private static long readRawSerial(Connection connection, long owner, long instance) throws SQLException {
    String sql = "SELECT ((COALESCE(item_serial_hi,0)<<32) | (item_serial & 4294967295))"
        + " FROM character_inventory WHERE id=? AND character_id=?";
    try (var read = connection.prepareStatement(sql)) {
      read.setLong(1, instance);
      read.setLong(2, owner);
      try (var row = read.executeQuery()) {
        return row.next() ? row.getLong(1) : 0L;
      }
    }
  }

  private static boolean hasUnsupportedRelation(Connection connection, long id, long uid)
      throws SQLException {
    if (TradeModels.tableExists(connection, "character_equipment")
        && count(connection, "SELECT count(*) FROM character_equipment WHERE instance_id=?", id) != 0) {
      return true;
    }
    if (inMerchantEscrow(connection, uid)) {
      return true;
    }
    for (String related : List.of("p3_worn", "p3_dye")) {
      String reference = "SELECT count(*) FROM " + related + " WHERE instance=?";
      if (StockIdentity.table(connection, related) && count(connection, reference, id) != 0) {
        return true;
      }
    }
    for (TableRef ref : UNSUPPORTED_EXTENSION_TABLES) {
      String reference = "SELECT count(*) FROM " + ref.table() + " WHERE " + ref.idColumn() + "=?";
      if (StockIdentity.table(connection, ref.table()) && count(connection, reference, id) != 0) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasAttributeOwnerMismatch(
      Connection connection, long owner, long instance, long uid) throws SQLException {
    if (TradeModels.tableExists(connection, "solo_enhance_blessing")
        && count(connection,
            "SELECT count(*) FROM solo_enhance_blessing WHERE instance_id=? AND character_id<>?",
            instance, owner) != 0) {
      return true;
    }
    if (TradeModels.tableExists(connection, "economy_enhance_pity")
        && count(connection,
            "SELECT count(*) FROM economy_enhance_pity WHERE instance_id=? AND item_uid<>?",
            instance, uid) != 0) {
      return true;
    }
    if (TradeModels.tableExists(connection, "character_item_enchants")
        && count(connection,
            "SELECT count(*) FROM character_item_enchants WHERE inventory_id=? AND character_id<>?",
            instance, owner) != 0) {
      return true;
    }
    return TradeModels.tableExists(connection, "p12_item_jewel_sockets")
        && count(connection,
            "SELECT count(*) FROM p12_item_jewel_sockets WHERE item_row_id=? AND character_id<>?",
            instance, owner) != 0;
  }

  static long capture(Connection connection, long owner, long instance, int fee) throws SQLException {
    return persist(connection, stage(connection, owner, instance, fee));
  }

  static StagedSnapshot stage(Connection connection, long owner, long instance, int fee)
      throws SQLException {
    boolean hasExpireTime = hasExpireTime(connection);
    FeatureDb.InvRow item = inventoryRow(connection, owner, instance, hasExpireTime);
    long uid = StockIdentity.owned(connection, owner, instance);
    byte[] nativeBytes = nativeEncoding(connection, item, hasExpireTime);
    rejectReferenced(connection, instance, uid);
    RowData row = readRowData(connection, owner, instance, uid, hasExpireTime);
    List<StatusRow> statuses = readStatuses(connection, instance);
    PityRow pity = readPity(connection, owner, instance, uid);
    List<EnchantRow> enchants = readEnchants(connection, owner, instance);
    SocketRow socket = readSocket(connection, owner, instance);
    return new StagedSnapshot(uid, fee, nativeBytes, row, statuses, pity, enchants, socket);
  }

  static long persist(Connection connection, StagedSnapshot staged) throws SQLException {
    RowData row = staged.row();
    String insert = "INSERT INTO p14_salvage_recovery(uid,fee,native_bytes," + FIELDS
        + ") VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
    requireOne(EconomyTransaction.change(connection, insert,
        staged.uid(), staged.fee(), staged.nativeBytes(),
        row.id(), row.characterId(), row.slotKey(), row.slotIndex(),
        row.itemSerial(), row.itemSerialHi(), row.itemId(), row.itemRowId(),
        row.grade(), row.durability(), row.stackCount(), row.equipped(),
        row.enhanceLevel(), row.createdAt(), row.optionChoice(), row.expireTime(), row.tab()));
    long ticket = EconomyTransaction.lastId(connection);
    for (StatusRow status : staged.statuses()) {
      requireOne(EconomyTransaction.change(connection, """
          INSERT INTO p14_salvage_recovery_status(ticket,kind,status_key,value,source)
          VALUES(?,?,?,?,?)
          """, ticket, status.kind(), status.statusKey(), status.value(), status.source()));
    }
    PityRow pity = staged.pity();
    requireOne(EconomyTransaction.change(connection, """
        INSERT INTO p14_salvage_recovery_pity(ticket,old_misses,ledger_uid,ledger_level,ledger_misses)
        VALUES(?,?,?,?,?)
        """, ticket, pity.oldMisses(), pity.ledgerUid(), pity.ledgerLevel(), pity.ledgerMisses()));
    for (EnchantRow enchant : staged.enchants()) {
      requireOne(EconomyTransaction.change(connection, """
          INSERT INTO p14_salvage_recovery_enchant(
            ticket,slot_index,enchant_id,scroll_item_id,grade,stat_key,
            increase_type,stat_value,relative_rate,market_product_id,applied_at)
          VALUES(?,?,?,?,?,?,?,?,?,?,?)
          """, ticket, enchant.slotIndex(), enchant.enchantId(), enchant.scrollItemId(),
          enchant.grade(), enchant.statKey(), enchant.increaseType(), enchant.statValue(),
          enchant.relativeRate(), enchant.marketProductId(), enchant.appliedAt()));
    }
    SocketRow socket = staged.socket();
    if (socket != null) {
      requireOne(EconomyTransaction.change(connection, """
          INSERT INTO p14_salvage_recovery_socket(
            ticket,socket_count,primary_socket_shape_id,secondary_socket_shape_id,
            primary_jewel_id,secondary_jewel_id,updated_at)
          VALUES(?,?,?,?,?,?,?)
          """, ticket, socket.socketCount(), socket.primarySocketShapeId(),
          socket.secondarySocketShapeId(), socket.primaryJewelId(), socket.secondaryJewelId(),
          socket.updatedAt()));
    }
    return ticket;
  }

  private static RowData readRowData(
      Connection connection, long owner, long instance, long uid, boolean hasExpireTime)
      throws SQLException {
    String selectFields = hasExpireTime ? FIELDS : LEGACY_SELECT_FIELDS;
    String sql = "SELECT " + selectFields + " FROM character_inventory WHERE id=? AND character_id=?"
        + " AND ((COALESCE(item_serial_hi,0)<<32) | (item_serial & 4294967295))=?";
    try (var read = connection.prepareStatement(sql)) {
      read.setLong(1, instance);
      read.setLong(2, owner);
      read.setLong(3, uid);
      try (var rs = read.executeQuery()) {
        if (!rs.next()) {
          throw new SQLException("Expected a single complete recovery record");
        }
        Number hiObj = (Number) rs.getObject(6);
        Number durObj = (Number) rs.getObject(10);
        return new RowData(
            rs.getLong(1), rs.getLong(2), rs.getInt(3), rs.getInt(4),
            rs.getLong(5), hiObj == null ? null : hiObj.longValue(),
            rs.getString(7), rs.getLong(8), rs.getString(9),
            durObj == null ? null : durObj.doubleValue(),
            rs.getInt(11), rs.getInt(12), rs.getInt(13),
            rs.getString(14), rs.getString(15), rs.getString(16), rs.getInt(17));
      }
    }
  }

  private static List<StatusRow> readStatuses(Connection connection, long instance) throws SQLException {
    var out = new java.util.ArrayList<StatusRow>();
    try (var read = connection.prepareStatement(
        "SELECT kind,status_key,value,source FROM equipment_instance_status WHERE instance_id=?")) {
      read.setLong(1, instance);
      try (var rs = read.executeQuery()) {
        while (rs.next()) {
          out.add(new StatusRow(rs.getString(1), rs.getString(2), rs.getDouble(3), rs.getString(4)));
        }
      }
    }
    return List.copyOf(out);
  }

  private static PityRow readPity(Connection connection, long owner, long instance, long uid)
      throws SQLException {
    String wrongOwner = "SELECT count(*) FROM solo_enhance_blessing WHERE instance_id=? AND character_id<>?";
    String wrongUid = "SELECT count(*) FROM economy_enhance_pity WHERE instance_id=? AND item_uid<>?";
    if (count(connection, wrongOwner, instance, owner) != 0
        || count(connection, wrongUid, instance, uid) != 0) {
      throw new IllegalArgumentException("Unknown blessing identity");
    }
    try (var read = connection.prepareStatement("""
        SELECT (SELECT misses FROM solo_enhance_blessing WHERE instance_id=c.id AND character_id=c.character_id),
               p.item_uid,p.level,p.misses
        FROM character_inventory c LEFT JOIN economy_enhance_pity p ON c.id=p.instance_id
        WHERE c.id=? AND c.character_id=?
        """)) {
      read.setLong(1, instance);
      read.setLong(2, owner);
      try (var rs = read.executeQuery()) {
        if (!rs.next()) {
          throw new SQLException("Expected a single complete recovery record");
        }
        Number oldMisses = (Number) rs.getObject(1);
        Number ledgerUid = (Number) rs.getObject(2);
        Number ledgerLevel = (Number) rs.getObject(3);
        Number ledgerMisses = (Number) rs.getObject(4);
        return new PityRow(
            oldMisses == null ? null : oldMisses.intValue(),
            ledgerUid == null ? null : ledgerUid.longValue(),
            ledgerLevel == null ? null : ledgerLevel.intValue(),
            ledgerMisses == null ? null : ledgerMisses.intValue());
      }
    }
  }

  private static List<EnchantRow> readEnchants(Connection connection, long owner, long instance)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "character_item_enchants")) {
      return List.of();
    }
    String wrongOwner =
        "SELECT count(*) FROM character_item_enchants WHERE inventory_id=? AND character_id<>?";
    if (count(connection, wrongOwner, instance, owner) != 0) {
      throw new IllegalArgumentException("Unknown enchant identity");
    }
    var out = new java.util.ArrayList<EnchantRow>();
    try (var read = connection.prepareStatement("""
        SELECT slot_index,enchant_id,scroll_item_id,grade,stat_key,
               increase_type,stat_value,relative_rate,market_product_id,applied_at
        FROM character_item_enchants WHERE inventory_id=? AND character_id=?
        """)) {
      read.setLong(1, instance);
      read.setLong(2, owner);
      try (var rs = read.executeQuery()) {
        while (rs.next()) {
          out.add(new EnchantRow(
              rs.getInt(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
              rs.getString(6), rs.getDouble(7), rs.getDouble(8), rs.getLong(9), rs.getLong(10)));
        }
      }
    }
    return List.copyOf(out);
  }

  private static SocketRow readSocket(Connection connection, long owner, long instance)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_item_jewel_sockets")) {
      return null;
    }
    String wrongOwner =
        "SELECT count(*) FROM p12_item_jewel_sockets WHERE item_row_id=? AND character_id<>?";
    if (count(connection, wrongOwner, instance, owner) != 0) {
      throw new IllegalArgumentException("Unknown jewel socket identity");
    }
    try (var read = connection.prepareStatement("""
        SELECT socket_count,primary_socket_shape_id,secondary_socket_shape_id,
               primary_jewel_id,secondary_jewel_id,updated_at
        FROM p12_item_jewel_sockets WHERE item_row_id=? AND character_id=?
        """)) {
      read.setLong(1, instance);
      read.setLong(2, owner);
      try (var rs = read.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new SocketRow(
            rs.getInt(1), rs.getString(2), rs.getString(3),
            rs.getString(4), rs.getString(5), rs.getLong(6));
      }
    }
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
    if (count(connection,
        "SELECT count(*) FROM p14_salvage_recovery WHERE ticket=? AND character_id=? AND uid=?",
        stored.id(), stored.owner(), stored.uid()) != 1) {
      throw new IllegalArgumentException("No active recovery for this character");
    }
    StockIdentity.verify(connection, stored.uid(), 1);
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
    String restoreFields = hasExpireTime ? FIELDS : LEGACY_FIELDS;
    String insert = "INSERT INTO character_inventory(" + restoreFields + ") SELECT " + restoreFields
        + " FROM p14_salvage_recovery WHERE ticket=? AND character_id=?";
    requireOne(EconomyTransaction.change(connection, insert, stored.id(), stored.owner()));
    EconomyTransaction.change(connection, """
        INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source)
        SELECT ?,kind,status_key,value,source FROM p14_salvage_recovery_status WHERE ticket=?
        """, stored.item().id(), stored.id());
    restorePity(connection, stored);
    restoreEnchants(connection, stored);
    restoreSockets(connection, stored);
    // 此时 p14_salvage_recovery 仍保留本条票据（由调用方随后删除），故 7 表活跃托管数为 2。
    StockIdentity.verify(connection, stored.uid(), 2);
    if (count(connection, """
        SELECT count(*) FROM character_inventory
        WHERE character_id=? AND id=? AND item_id=? AND stack_count=1
          AND ((COALESCE(item_serial_hi,0)<<32) | (item_serial & 4294967295))=?
        """, stored.owner(), stored.item().id(), stored.item().itemId(), stored.uid()) != 1) {
      throw new IllegalArgumentException("Restored stack identity diverged");
    }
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
    FeatureDb.InvRow found = findInventoryRow(connection, owner, id, hasExpireTime);
    if (found == null) {
      throw new IllegalArgumentException("Item is not eligible for disassembly recovery");
    }
    return found;
  }

  private static FeatureDb.InvRow findInventoryRow(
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
          return null;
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

  static boolean hasExpireTime(Connection connection) throws SQLException {
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery("PRAGMA table_info(character_inventory)")) {
      while (rows.next()) {
        if ("expire_time".equalsIgnoreCase(rows.getString("name"))) {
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
