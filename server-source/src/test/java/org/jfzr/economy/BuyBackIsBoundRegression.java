// 【模块职责】验证 BuyBackService 售出回购对 is_bound 的持久化恢复、共享仓库隔离及 Legacy DB 兼容。
// 【上游入口与下游输出】驱动 BuyBackService.remember/list/restore 与 BankService.putItem，校验 SQLite 状态。
// 【线程模型与不变量】独立临时库单线程执行；绑定装备回购后 is_bound 必须保持 1 且不得进入共享仓库，旧库缺列不得崩溃。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 BuyBackService 列迁移或动态 SQL 拼接后重跑本回归。

package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;

public final class BuyBackIsBoundRegression {
  private static final long OWNER = 1L;
  private static final String VENDOR = "Ep01VillageMerchant_Tanguri";
  private static final String BOE_SWORD = "EQ_Boe_Sword_01";

  private BuyBackIsBoundRegression() {}

  public static void main(String[] args) throws Exception {
    verifyModernBoundAndUnboundRoundtrip();
    verifyLegacyHistoricalTicketRestore();
    verifyLegacyColumnMatrix(true, false);
    verifyLegacyColumnMatrix(false, true);
    verifyLegacyColumnMatrix(false, false);
    System.out.println("BuyBackIsBoundRegression PASS");
  }

  private static void verifyModernBoundAndUnboundRoundtrip() throws Exception {
    Path dir = Files.createTempDirectory("buyback-is-bound-modern-");
    try (Database db = openSoloDb(dir.resolve("modern.db"))) {
      setupSchema(db, true, true);
      EconomyTransaction.write(
          db,
          c -> {
            insertGear(c, 101L, 0, 1, 5001L, 5, 1, true, true);
            insertGear(c, 102L, 0, 2, 5002L, 0, 0, true, true);
            return null;
          });

      long goldStart = readGold(db);
      sellThroughBuyBack(db, 101L, 500L);
      sellThroughBuyBack(db, 102L, 500L);

      BuyBackService buyBack = new BuyBackService(db);
      List<BuyBackService.Offer> offers = buyBack.list(OWNER, VENDOR);
      need(offers.size() == 2, "expected 2 buyback offers");
      for (BuyBackService.Offer offer : offers) {
        buyBack.restore(OWNER, VENDOR, offer.ticket());
      }
      need(readGold(db) == goldStart, "gold must be conserved after roundtrip");

      try (Connection c = db.open()) {
        need(scalar(c, "SELECT is_bound FROM character_inventory WHERE id=101") == 1L,
            "bound gear must preserve is_bound=1 after buyback");
        need(scalar(c, "SELECT enhance_level FROM character_inventory WHERE id=101") == 5L,
            "bound gear must preserve enhance_level=5 after buyback");
        need(scalar(c, "SELECT is_bound FROM character_inventory WHERE id=102") == 0L,
            "unbound gear must preserve is_bound=0 after buyback");
      }

      BankService bank = new BankService(db);
      expectIllegalArg(
          () -> bank.putItem(OWNER, 0, 1, 1, 1, 0, 0),
          "bound item after buyback must be rejected by shared bank");
      var deposited = bank.putItem(OWNER, 0, 2, 1, 1, 0, 0);
      need(deposited.bankAfter() != null && deposited.bagAfter() == null,
          "unbound item after buyback must be allowed into shared bank");
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyLegacyHistoricalTicketRestore() throws Exception {
    Path dir = Files.createTempDirectory("buyback-is-bound-history-");
    try (Database db = openSoloDb(dir.resolve("history.db"))) {
      setupSchema(db, true, true);
      EconomyTransaction.write(
          db,
          c -> {
            need(
                scalar(
                        c,
                        "SELECT count(*) FROM pragma_table_info('track2_merchant_sale') "
                            + "WHERE name='is_bound'")
                    == 0L,
                "fresh schema fixture should simulate pre-migration track2_merchant_sale");
            EconomyTransaction.change(
                c,
                """
                INSERT INTO track2_merchant_sale(owner,vendor,sold_for,original_instance,was_full,
                  original_tab,original_slot,item_id,item_row_id,serial_lo,serial_hi,grade,
                  durability,enhance_level,amount,option_choice,expire_time,created_at,misses)
                VALUES(?,?,500,201,1,0,3,?,1,6001,0,'RARE',100.0,0,1,'','','2026-01-01 00:00:00',0)""",
                OWNER, VENDOR, BOE_SWORD);
            return null;
          });

      BuyBackService buyBack = new BuyBackService(db);
      long ticket = buyBack.list(OWNER, VENDOR).get(0).ticket();
      BuyBackService.Restored restored = buyBack.restore(OWNER, VENDOR, ticket);
      need(restored.instance() == 201L && restored.slot() == 3, "historical ticket restore failed");

      try (Connection c = db.open()) {
        need(scalar(c, "SELECT is_bound FROM character_inventory WHERE id=201") == 0L,
            "historical ticket without is_bound must default to 0");
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyLegacyColumnMatrix(boolean hasExpire, boolean hasBound)
      throws Exception {
    Path dir = Files.createTempDirectory("buyback-is-bound-matrix-");
    try (Database db = openSoloDb(dir.resolve("matrix.db"))) {
      setupSchema(db, hasExpire, hasBound);
      EconomyTransaction.write(
          db,
          c -> {
            insertGear(c, 301L, 0, 1, 7001L, 3, 1, hasExpire, hasBound);
            return null;
          });

      long goldStart = readGold(db);
      sellThroughBuyBack(db, 301L, 500L);
      BuyBackService buyBack = new BuyBackService(db);
      List<BuyBackService.Offer> offers = buyBack.list(OWNER, VENDOR);
      need(offers.size() == 1, "legacy matrix ticket must be listed");
      BuyBackService.Restored restored = buyBack.restore(OWNER, VENDOR, offers.get(0).ticket());
      need(restored.instance() == 301L && restored.slot() == 1, "legacy matrix restore failed");
      need(readGold(db) == goldStart, "legacy matrix gold must be conserved");

      if (hasBound) {
        try (Connection c = db.open()) {
          need(scalar(c, "SELECT is_bound FROM character_inventory WHERE id=301") == 1L,
              "hasBound=true without expire_time must still preserve is_bound=1");
        }
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static void sellThroughBuyBack(Database db, long instanceId, long unitPrice)
      throws Exception {
    EconomyTransaction.write(
        db,
        c -> {
          BuyBackService.remember(c, OWNER, VENDOR, instanceId, 1, unitPrice);
          int removed =
              EconomyTransaction.change(
                  c, "DELETE FROM character_inventory WHERE character_id=? AND id=?", OWNER, instanceId);
          need(removed == 1, "sold inventory row must be removed");
          EconomyTransaction.gold(c, OWNER, unitPrice);
          return null;
        });
  }

  private static Database openSoloDb(Path dbPath) {
    return new Database(dbPath.toString(), SoloBalance.VANILLA);
  }

  private static void setupSchema(Database db, boolean withExpire, boolean withBound)
      throws Exception {
    db.applySchema();
    EconomyTransaction.write(
        db,
        c -> {
          try (Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS character_inventory");
            String expireCol = withExpire ? "expire_time TEXT," : "";
            String boundCol = withBound ? "is_bound INTEGER NOT NULL DEFAULT 0," : "";
            st.execute(
                "CREATE TABLE character_inventory("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
                    + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
                    + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,"
                    + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
                    + "grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,"
                    + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,"
                    + "enhance_level INTEGER NOT NULL DEFAULT 0,"
                    + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,"
                    + "option_choice TEXT,"
                    + expireCol
                    + boundCol
                    + "tab INTEGER NOT NULL DEFAULT 0)");
            createSupportTables(st);
            seedFixtures(st);
          }
          return null;
        });
  }

  private static void createSupportTables(Statement st) throws SQLException {
    st.execute(
        "CREATE TABLE IF NOT EXISTS equipment_instance_status("
            + "instance_id INTEGER NOT NULL,"
            + "kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')),"
            + "status_key TEXT NOT NULL,value REAL NOT NULL,source TEXT NOT NULL,"
            + "PRIMARY KEY(instance_id,kind,status_key))");
    st.execute(
        "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INTEGER)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY, IsCanonical INTEGER)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS FixedNpcInfo"
            + "(row_id INTEGER PRIMARY KEY, Id TEXT, Shop_table TEXT, Shop_row_id INTEGER)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS ItemInfo"
            + "(row_id INTEGER PRIMARY KEY, Id TEXT, SellPrice INTEGER, PriceCategory TEXT,"
            + " Grade TEXT, ItemLevel INTEGER, CanSellTotheShop TEXT,"
            + " MaxPossessionLimit INTEGER, MaxStackCount INTEGER,"
            + " BindType TEXT, InventoryTab TEXT)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS character_inventory_expansion"
            + "(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
    st.execute("INSERT INTO inventory_tab_map(code,tab_value,scope) VALUES('EQUIPMENT_TAB',0,'ROLE')");
    st.execute(
        "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo"
            + "(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    st.execute(
        "INSERT INTO InventoryExtendLevelInfo(ExpandLevel,SlotSize,CashInventoryNumber,src_file)"
            + " VALUES(1,48,0,'GeneralInfo_CN.xml')");
  }

  private static void seedFixtures(Statement st) throws SQLException {
    st.execute("INSERT INTO ClassInfo(row_id,Id,ClassType) VALUES(1,'WARRIOR',1)");
    st.execute("INSERT INTO ShopInfo(row_id,IsCanonical) VALUES(1,1)");
    st.execute(
        "INSERT INTO FixedNpcInfo(row_id,Id,Shop_table,Shop_row_id)"
            + " VALUES(1,'" + VENDOR + "','ShopInfo',1)");
    st.execute(
        "INSERT INTO ItemInfo(row_id,Id,SellPrice,PriceCategory,Grade,ItemLevel,CanSellTotheShop,"
            + "MaxPossessionLimit,MaxStackCount,BindType,InventoryTab)"
            + " VALUES(1,'" + BOE_SWORD + "',500,'WEAPON','RARE',75,'true',0,1,"
            + "'BIND_ON_EQUIP','EQUIPMENT_TAB')");
    st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'buyback-bound-test','')");
    st.execute(
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia)"
            + " VALUES(1,1,0,'Tester',1,75,100000,0)");
  }

  private static void insertGear(
      Connection c,
      long id,
      int tab,
      int slot,
      long serialLo,
      int enhanceLevel,
      int isBound,
      boolean withExpire,
      boolean withBound)
      throws SQLException {
    StringBuilder cols = new StringBuilder();
    StringBuilder vals = new StringBuilder();
    if (withExpire) {
      cols.append(",expire_time");
      vals.append(",NULL");
    }
    if (withBound) {
      cols.append(",is_bound");
      vals.append(",").append(isBound);
    }
    String sql =
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,"
            + "enhance_level,tab"
            + cols
            + ") VALUES(?,?,?,?,?,?,?,1,'RARE',100.0,1,0,?,?"
            + vals
            + ")";
    EconomyTransaction.change(
        c, sql, id, OWNER, (tab << 16) | slot, slot, serialLo, 0L, BOE_SWORD, enhanceLevel, tab);
  }

  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private static void expectIllegalArg(Action action, String message) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + message);
  }

  private static long readGold(Database db) throws SQLException {
    try (Connection c = db.open()) {
      return scalar(c, "SELECT gold FROM game_character WHERE id=?", OWNER);
    }
  }

  private static long scalar(Connection c, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        need(rs.next(), "empty scalar query: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    } catch (Exception ignored) {
    }
  }

  private static void need(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
