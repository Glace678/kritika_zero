// 【职责】维护功能模块的 SQLite 结构和库存页签列。
// 【上下游】由 FeatureSchema 在原有 SQLite 事务中使用。
// 【不变量】不跨连接提交或改动原职业、数值与玩家资产。
// 【复核】比较空库、重复启动与中间行改变后的结果。
package org.jfzr.feature;

import static org.jfzr.feature.FeatureSchema.log;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.jfzr.economy.TradeModels;

final class FeatureStorageLayout {
  private FeatureStorageLayout() {}

  private static void createInventoryTabMap(Statement statement) throws Exception {
    statement.executeUpdate(
        "CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER PRIMARY KEY,scope TEXT"
            + " NOT NULL,code TEXT NOT NULL,name_cn TEXT NOT NULL,evidence TEXT)");
    statement.executeUpdate(
        "INSERT OR IGNORE INTO inventory_tab_map"
            + " VALUES(0,'ROLE','EQUIPMENT_TAB','\u89d2\u8272-\u88c5\u5907','\u771f\u673a2026-10-30:"
            + " \u7269\u54c1\u843d\u5165\u6b66\u5668\u9875')");
    seedRoleConsumableTab(statement);
    statement.executeUpdate(
        "INSERT OR IGNORE INTO inventory_tab_map"
            + " VALUES(7,'PET','PET_CONSUME_TAB','\u5ba0\u7269-\u6d88\u8017\u54c1','\u771f\u673a2026-10-30:"
            + " \u9996u32=7\u65f6\u843d\u5230\u5ba0\u7269\u6d88\u8017\u54c1\u9875')");
  }

  private static void seedRoleConsumableTab(Statement statement) throws Exception {
    int tab = org.jfzr.util.InventoryTabIndex.of("CONSUME_TAB");
    statement.executeUpdate("""
        INSERT OR IGNORE INTO inventory_tab_map(tab_value,scope,code,name_cn,evidence)
        SELECT %d,'ROLE','CONSUME_TAB','角色-消耗品','InventoryTabIndex: first-party role consumables'
        WHERE NOT EXISTS(SELECT 1 FROM inventory_tab_map WHERE code='CONSUME_TAB')
        """.formatted(tab));
  }

  static void createTables(Connection connection) throws Exception {
    try (Statement statement = connection.createStatement()) {
      createProductStorage(statement);
      createAccountFeatures(statement);
    }
  }

  private static void createProductStorage(Statement statement) throws Exception {
    statement.executeUpdate(
        "CREATE TABLE IF NOT EXISTS cash_product(id INTEGER PRIMARY KEY AUTOINCREMENT,product_id"
            + " TEXT NOT NULL UNIQUE,source TEXT NOT NULL DEFAULT"
            + " 'CashOptionTable',cash_option_id TEXT,item_row_id INTEGER NOT NULL,item_id"
            + " TEXT,category TEXT NOT NULL DEFAULT 'AVATAR',sub_category TEXT NOT NULL DEFAULT"
            + " '',price_point INTEGER NOT NULL DEFAULT 1,on_shelf INTEGER NOT NULL DEFAULT"
            + " 1,purchase_limit INTEGER NOT NULL DEFAULT 0,featured INTEGER NOT NULL DEFAULT"
            + " 0,memo TEXT DEFAULT '',sort INTEGER NOT NULL DEFAULT 0)");
    statement.executeUpdate(
        "CREATE INDEX IF NOT EXISTS idx_cash_product_cat ON cash_product(category, sub_category,"
            + " on_shelf)");
    statement.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_cash_storage(id INTEGER PRIMARY KEY"
            + " AUTOINCREMENT,character_id INTEGER NOT NULL,item_row_id INTEGER NOT NULL,item_id"
            + " TEXT,product_id TEXT,status TEXT NOT NULL DEFAULT 'STORED',purchased_at TEXT"
            + " DEFAULT CURRENT_TIMESTAMP,claimed_at TEXT,tab TEXT NOT NULL DEFAULT"
            + " 'PURCHASE',slot_index INTEGER NOT NULL DEFAULT -1,stack_count INTEGER NOT NULL"
            + " DEFAULT 1)");
    statement.executeUpdate(
        "CREATE INDEX IF NOT EXISTS idx_cash_storage_char ON character_cash_storage(character_id,"
            + " status)");
  }

  private static void createAccountFeatures(Statement statement) throws Exception {
    statement.executeUpdate(
        "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY,vip_point INTEGER"
            + " NOT NULL DEFAULT 0,vip_step INTEGER NOT NULL DEFAULT 1,last_daily_grant"
            + " TEXT,membership_expire TEXT,direct_membership_expire TEXT,updated_at TEXT DEFAULT"
            + " CURRENT_TIMESTAMP)");
    statement.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_vip_reward(character_id INTEGER NOT NULL,step"
            + " INTEGER NOT NULL,granted_at TEXT DEFAULT CURRENT_TIMESTAMP,PRIMARY"
            + " KEY(character_id, step))");
    statement.executeUpdate(
        "CREATE TABLE IF NOT EXISTS cash_purchase_log(id INTEGER PRIMARY KEY"
            + " AUTOINCREMENT,account_id INTEGER, character_id INTEGER,product_id TEXT,"
            + " price_point INTEGER, cash_point_after INTEGER,result TEXT, at TEXT DEFAULT"
            + " CURRENT_TIMESTAMP)");
    statement.executeUpdate(
        "CREATE INDEX IF NOT EXISTS idx_receipt_role_product ON"
            + " cash_purchase_log(character_id,product_id,result)");
    statement.executeUpdate(
        "CREATE INDEX IF NOT EXISTS idx_receipt_account_product ON"
            + " cash_purchase_log(account_id,product_id,result)");
    statement.executeUpdate(
        "CREATE TABLE IF NOT EXISTS feature_state(k TEXT PRIMARY KEY, v TEXT)");
    statement.executeUpdate(
        "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, tier TEXT NOT NULL,"
            + " sub INTEGER NOT NULL,min_point INTEGER NOT NULL)");
    statement.executeUpdate(
        "CREATE TABLE IF NOT EXISTS cash_point_reset(account_id INTEGER PRIMARY KEY, old_point"
            + " INTEGER,at TEXT DEFAULT CURRENT_TIMESTAMP)");
    createInventoryTabMap(statement);
  }

  static void addColumns(Connection connection) throws Exception {
    try (var ddl = connection.createStatement()) {
      addMissing(ddl, "account",
          "bound_cash_point INTEGER NOT NULL DEFAULT 0",
          "daily_time TEXT");
      addMissing(ddl, "character_inventory",
          "option_choice TEXT",
          "expire_time TEXT",
          "tab INTEGER NOT NULL DEFAULT 0");
      addMissing(ddl, "account_vip",
          "noble_ticket_expire TEXT",
          "direct_membership_expire TEXT");
      backfillDirectMembershipExpire(connection);
      addMissing(ddl, "game_character",
          "daily_time TEXT",
          "revive_stone INTEGER NOT NULL DEFAULT 0",
          "revive_stone_daily INTEGER NOT NULL DEFAULT 0",
          "revive_daily_date TEXT",
          "revive_stone_pccafe INTEGER NOT NULL DEFAULT 0");
      addMissing(ddl, "character_cash_storage",
          "tab TEXT NOT NULL DEFAULT 'PURCHASE'",
          "slot_index INTEGER NOT NULL DEFAULT -1",
          "stack_count INTEGER NOT NULL DEFAULT 1");
      // Old installations acquire tab and slot above; never index a missing historical column.
      ddl.executeUpdate("CREATE INDEX IF NOT EXISTS idx_cash_storage_order"
          + " ON character_cash_storage(character_id,status,tab,slot_index)");
      ddl.executeUpdate("CREATE INDEX IF NOT EXISTS idx_cash_storage_slots"
          + " ON character_cash_storage(character_id,status,slot_index,tab)");
      addProductColumns(ddl);
    }
  }

  private static void addProductColumns(Statement ddl) throws Exception {
    addMissing(ddl, "cash_product",
          "oid_product INTEGER NOT NULL DEFAULT 0",
          "product_name TEXT DEFAULT ''",
          "item_count INTEGER NOT NULL DEFAULT 1",
          "usable_class INTEGER NOT NULL DEFAULT 0",
          "discount_price INTEGER NOT NULL DEFAULT 0",
          "category_id INTEGER NOT NULL DEFAULT 0",
          "expire_product INTEGER NOT NULL DEFAULT 0",
          "kpoint_limit INTEGER NOT NULL DEFAULT 0",
          "account_max_quantity INTEGER NOT NULL DEFAULT 0",
          "purchase_interval INTEGER NOT NULL DEFAULT 0",
          "sale_period_start TEXT DEFAULT ''",
          "sale_period_end TEXT DEFAULT ''",
          "is_refundable INTEGER NOT NULL DEFAULT 0",
          "is_presentable INTEGER NOT NULL DEFAULT 0",
          "is_cash_usable INTEGER NOT NULL DEFAULT 1",
          "is_kpoint_usable INTEGER NOT NULL DEFAULT 1",
          "is_mileage_usable INTEGER NOT NULL DEFAULT 0",
          "is_gold_usable INTEGER NOT NULL DEFAULT 0",
          "is_relation_sort_desc INTEGER NOT NULL DEFAULT 0",
          "product_type INTEGER NOT NULL DEFAULT 0",
          "product_tag INTEGER NOT NULL DEFAULT 0",
          "limit_product_count INTEGER NOT NULL DEFAULT 0",
          "sold_count INTEGER NOT NULL DEFAULT 0",
          "order_category INTEGER NOT NULL DEFAULT 0",
          "limit_week TEXT DEFAULT ''",
          "limit_time TEXT DEFAULT ''",
          "is_buyable_vip INTEGER NOT NULL DEFAULT 0",
          "is_new INTEGER NOT NULL DEFAULT 0");
  }

  private static void addMissing(Statement ddl, String table, String... definitions) throws Exception {
    var existing = new java.util.TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
    try (var rows = ddl.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rows.next()) {
        existing.add(rows.getString("name"));
      }
    }
    for (String definition : definitions) {
      String column = definition.substring(0, definition.indexOf(' '));
      if (existing.add(column)) {
        ddl.executeUpdate("ALTER TABLE " + table + " ADD COLUMN " + definition);
        log.info("[feature] {}.{} 已新增", table, column);
      }
    }
  }

  private record LegacyVipRow(long accountId, String membershipExpire) {}

  private static void backfillDirectMembershipExpire(Connection connection) throws SQLException {
    if (!TradeModels.tableExists(connection, "account_vip")) {
      return;
    }
    Set<String> vipCols = P12EntitlementCatalogGuard.loadColumns(connection, "account_vip");
    if (!vipCols.contains("membership_expire") || !vipCols.contains("direct_membership_expire")) {
      return;
    }
    if (!TradeModels.tableExists(connection, "e2_contracts")
        || !TradeModels.tableExists(connection, "game_character")) {
      try (Statement st = connection.createStatement()) {
        st.executeUpdate(
            "UPDATE account_vip SET direct_membership_expire = membership_expire"
                + " WHERE direct_membership_expire IS NULL"
                + " AND membership_expire IS NOT NULL"
                + " AND TRIM(membership_expire) <> ''");
      }
      return;
    }
    List<LegacyVipRow> candidates = loadUnbackfilledVipRows(connection);
    if (!candidates.isEmpty()) {
      backfillUncoveredVipRows(connection, candidates);
    }
  }

  private static void backfillUncoveredVipRows(
      Connection connection, List<LegacyVipRow> candidates) throws SQLException {
    boolean hasDeleteAt =
        P12EntitlementCatalogGuard.loadColumns(connection, "game_character").contains("delete_at");
    String contractSql =
        "SELECT MAX(c.expires_at) FROM e2_contracts c"
            + " JOIN game_character gc ON gc.id = c.character_id"
            + " WHERE gc.account_id = ? AND c.contract_id = 'contract_noble_membership'"
            + " AND c.status = 'ACTIVE'"
            + (hasDeleteAt ? " AND gc.delete_at IS NULL" : "");
    String updateSql =
        "UPDATE account_vip SET direct_membership_expire = ?"
            + " WHERE account_id = ? AND direct_membership_expire IS NULL";
    try (var contractQuery = connection.prepareStatement(contractSql);
        var update = connection.prepareStatement(updateSql)) {
      for (LegacyVipRow row : candidates) {
        long expireEpoch = parseVipExpireEpoch(row.membershipExpire());
        if (expireEpoch > 0L && queryMaxActiveContractSec(contractQuery, row.accountId()) < expireEpoch) {
          update.setString(1, row.membershipExpire());
          update.setLong(2, row.accountId());
          update.executeUpdate();
        }
      }
    }
  }

  private static List<LegacyVipRow> loadUnbackfilledVipRows(Connection connection)
      throws SQLException {
    var rows = new ArrayList<LegacyVipRow>();
    String sql =
        "SELECT account_id, membership_expire FROM account_vip"
            + " WHERE direct_membership_expire IS NULL"
            + " AND membership_expire IS NOT NULL"
            + " AND TRIM(membership_expire) <> ''";
    try (var st = connection.prepareStatement(sql);
        var rs = st.executeQuery()) {
      while (rs.next()) {
        rows.add(new LegacyVipRow(rs.getLong(1), rs.getString(2)));
      }
    }
    return rows;
  }

  private static long queryMaxActiveContractSec(
      java.sql.PreparedStatement contractQuery, long accountId) throws SQLException {
    contractQuery.setLong(1, accountId);
    try (var rs = contractQuery.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static long parseVipExpireEpoch(String raw) {
    try {
      LocalDateTime parsed = FeaturePackets.parseExpire(raw);
      return parsed == null ? 0L : parsed.atZone(DailyGrants.ZONE).toEpochSecond();
    } catch (DateTimeException invalidLegacyDate) {
      return 0L;
    }
  }
}
