/* 【模块职责】解析原库存高低位序列并核查背包及 6 张外部活跃托管表中的单一有效身份。
 * 【上游入口与下游输出】由交易、挂牌、强化、分解与出售在同一连接内动态校验现存托管表中的活跃 UID 持有数。
 * 【线程模型与不变量】先获得写锁再查；不将行号和非零物品序列混用，重复、缺失或歧义均拒绝，缺必需表抛错。
 * 【安全修改指南（供人类与轻量 AI 阅读）】托管表清单与 InventorySerialAllocator 对齐，改动后复测 L135StockIdentityCustodyTest。
 */

package org.jfzr.economy.zenith;

import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.scalar;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

public final class StockIdentity {
  private record CustodyTable(String name, String predicate) {}

  private static final String SERIAL = """
      COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32) | (item_serial & 4294967295)),0),id)
      """;
  private static final String REQUIRED_TABLE = "character_inventory";
  public static final String SALVAGE_RECOVERY_TABLE = "p14_salvage_recovery";
  public static final String MERCHANT_SALE_TABLE = "track2_merchant_sale";
  public static final Set<String> ARCHIVE_TABLES =
      Set.of(SALVAGE_RECOVERY_TABLE, MERCHANT_SALE_TABLE);
  private static final List<CustodyTable> CUSTODY_TABLES = List.of(
      new CustodyTable(REQUIRED_TABLE, SERIAL + " = ?1"),
      new CustodyTable("economy_auction_escrow", "item_uid = ?1"),
      new CustodyTable("auction_listings", "status = 'ACTIVE' AND item_uid = ?1"),
      new CustodyTable("mail_attachments", "state = 'HELD' AND item_uid = ?1"),
      new CustodyTable("trade_escrow_items", "state = 'HELD' AND item_uid = ?1"),
      new CustodyTable(SALVAGE_RECOVERY_TABLE,
          "((COALESCE(item_serial_hi,0)<<32) | (item_serial & 4294967295)) = ?1"),
      new CustodyTable(MERCHANT_SALE_TABLE,
          "was_full = 1 AND ((COALESCE(serial_hi,0)<<32) | (serial_lo & 4294967295)) = ?1"));
  private static final String EXISTING_TABLES_SQL = """
      SELECT name FROM sqlite_master WHERE type='table' AND name IN (
        'character_inventory','economy_auction_escrow','auction_listings',
        'mail_attachments','trade_escrow_items','p14_salvage_recovery','track2_merchant_sale'
      )
      """;
  private static final String BY_ROW = "SELECT " + SERIAL
      + " FROM character_inventory WHERE id=? AND character_id=?";
  private static final String CHECK_ROW = "SELECT count(*) FROM character_inventory "
      + "WHERE character_id=? AND " + SERIAL + "=? AND stack_count=? AND item_id=?";

  private StockIdentity() {}

  public static long owned(Connection connection, long owner, long rowId) throws SQLException {
    long uid = scalar(connection, BY_ROW, rowId, owner);
    verify(connection, uid, 1);
    return uid;
  }

  public static long countActiveCustody(Connection connection, long uid) throws SQLException {
    return countActiveCustodyExcluding(connection, uid, Set.of());
  }

  public static long countActiveCustodyExcluding(
      Connection connection, long uid, Set<String> excludedArchiveTables) throws SQLException {
    validateExcludedArchiveTables(excludedArchiveTables);
    Set<String> existing = existingCustodyTables(connection);
    if (!existing.contains(REQUIRED_TABLE)) {
      throw new SQLException("Missing required table: " + REQUIRED_TABLE);
    }
    var sql = new StringBuilder("SELECT ");
    boolean first = true;
    for (CustodyTable entry : CUSTODY_TABLES) {
      if (!existing.contains(entry.name()) || excludedArchiveTables.contains(entry.name())) {
        continue;
      }
      if (!first) {
        sql.append(" + ");
      }
      sql.append("(SELECT count(*) FROM ").append(entry.name())
          .append(" WHERE ").append(entry.predicate()).append(')');
      first = false;
    }
    return scalar(connection, sql.toString(), uid);
  }

  public static void verify(Connection connection, long uid, int expected) throws SQLException {
    verifyExcluding(connection, uid, expected, Set.of());
  }

  public static void verifyExcluding(
      Connection connection, long uid, int expected, Set<String> excludedArchiveTables)
      throws SQLException {
    validateExcludedArchiveTables(excludedArchiveTables);
    if (uid == 0 || countActiveCustodyExcluding(connection, uid, excludedArchiveTables) != expected) {
      throw new BusinessRejectionException("Non-unique or absent stock identity");
    }
  }

  private static void validateExcludedArchiveTables(Set<String> excludedArchiveTables) {
    if (excludedArchiveTables == null) {
      throw new IllegalArgumentException("Excluded archive table set must not be null");
    }
    for (String table : excludedArchiveTables) {
      if (table == null || !ARCHIVE_TABLES.contains(table)) {
        throw new IllegalArgumentException("Only archive custody tables may be excluded: " + table);
      }
    }
  }

  private static Set<String> existingCustodyTables(Connection connection) throws SQLException {
    var existing = new HashSet<String>(CUSTODY_TABLES.size());
    try (PreparedStatement statement = connection.prepareStatement(EXISTING_TABLES_SQL);
        ResultSet rows = statement.executeQuery()) {
      while (rows.next()) {
        existing.add(rows.getString(1));
      }
    }
    return existing;
  }

  public static void assertStack(
      Connection connection, long owner, long uid, String item, int remaining) throws SQLException {
    assertBagStack(connection, owner, uid, item, remaining, Set.of());
  }

  public static void assertBagStack(
      Connection connection,
      long owner,
      long uid,
      String item,
      int remaining,
      Set<String> excludedArchiveTables)
      throws SQLException {
    int expected = remaining > 0 ? 1 : 0;
    verifyExcluding(connection, uid, expected, excludedArchiveTables);
    if (remaining < 0 || scalar(connection, CHECK_ROW, owner, uid, remaining, item) != expected) {
      throw new BusinessRejectionException("Stock count or owner diverged");
    }
  }

  public static boolean hasIdentityColumns(Connection connection) throws SQLException {
    return scalar(connection, """
        SELECT count(*) FROM pragma_table_info('character_inventory')
        WHERE name IN ('id','item_serial','item_serial_hi','slot_key','tab')
        """) == 5;
  }

  public static boolean table(Connection connection, String name) throws SQLException {
    return scalar(connection, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name=?", name) == 1;
  }

  public static void assertWallet(Connection connection, long id, long gold, long dia) throws SQLException {
    long count = scalar(connection, """
        SELECT count(*) FROM game_character WHERE id=? AND gold=? AND dia=?
          AND typeof(gold)='integer' AND typeof(dia)='integer'
        """, id, gold, dia);
    if (count != 1) {
      throw new BusinessRejectionException("Wallet postcondition failed");
    }
  }
}
