// 【模块职责】验证 L066 回购预览过期过滤与保险库安全回退守卫的边界与模糊回归行为。
// 【上游入口与下游输出】直接调用 L066_RebuyPreviewAndVaultGuard、TownShopSync 与 BuyBackService 校验 SQLite 一致性。
// 【线程模型与不变量】单线程独立临时库，验证过期/畸形时间 fail-closed、满 64 槽与扩展属性回退及防双花约束。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L066 守卫或接入 RebuyWire/MerchantRecoveryVault 后重跑本测试。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.stream.Collectors;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.BuyBackService;
import org.jfzr.game.TownShopSync;
import org.jfzr.redteam.guards.L066_RebuyPreviewAndVaultGuard;

public final class L066_ShopBuyBackSellFuzzTest_PR1148 {
  private static final String VAULT_FLAG = "jfzr.p14.merchantRecoveryVault";
  private static final long OWNER = 1L;
  private static final long OTHER_OWNER = 2L;
  private static final String VENDOR = "Ep01VillageMerchant_Tanguri";
  private static final String OTHER_VENDOR = "Ep01VillageMerchant_Gilbert";
  private static final String GEAR_ID = "EQ_L066_Test_Sword_01";
  private static final String PAST_EXPIRE = "2000-01-01 00:00:00";
  private static final String FUTURE_EXPIRE = "2099-12-31 23:59:59";
  private static final String MALFORMED_EXPIRE = "not-a-timestamp";
  private static final String BLANK_EXPIRE = "   ";

  private L066_ShopBuyBackSellFuzzTest_PR1148() {}

  public static void main(String[] args) throws Exception {
    verifyRebuyPreviewExpiryFilter();
    verifyVaultQualificationAndFallbackRoundtrip();
    verifyVaultFullCapacityFallbackAndAntiDoubleSpend();
    verifyRandomizedFuzzInvariants();
    System.out.println("L066_ShopBuyBackSellFuzzTest PASS");
  }

  private static void verifyRebuyPreviewExpiryFilter() throws Exception {
    Path dir = Files.createTempDirectory("l066-preview-expiry-");
    try (Database db = new Database(dir.resolve("preview.db").toString(), SoloBalance.VANILLA)) {
      setupSchema(db);
      long tNull = seedSoldItemWithPreview(db, 101L, 0, 5001L, null, VENDOR);
      long tEmpty = seedSoldItemWithPreview(db, 102L, 1, 5002L, "", VENDOR);
      long tFuture = seedSoldItemWithPreview(db, 103L, 2, 5003L, FUTURE_EXPIRE, VENDOR);
      long tExpired = seedSoldItemWithPreview(db, 104L, 3, 5004L, FUTURE_EXPIRE, VENDOR);
      long tMalformed = seedSoldItemWithPreview(db, 105L, 4, 5005L, FUTURE_EXPIRE, VENDOR);
      long tBlank = seedSoldItemWithPreview(db, 106L, 5, 5006L, FUTURE_EXPIRE, VENDOR);
      seedSoldItemWithPreview(db, 107L, 6, 5007L, null, OTHER_VENDOR);

      withDb(
          db,
          c -> {
            updateSaleExpire(c, tExpired, PAST_EXPIRE);
            updateSaleExpire(c, tMalformed, MALFORMED_EXPIRE);
            updateSaleExpire(c, tBlank, BLANK_EXPIRE);
          });

      try (Connection c = db.open()) {
        List<L066_RebuyPreviewAndVaultGuard.PreviewRow> previews =
            L066_RebuyPreviewAndVaultGuard.queryActivePreviews(c, OWNER, VENDOR);
        List<Long> previewTickets =
            previews.stream().map(L066_RebuyPreviewAndVaultGuard.PreviewRow::ticket).toList();
        need(
            previewTickets.equals(List.of(tNull, tEmpty, tFuture)),
            "preview must only return unexpired tickets in ascending order, got: " + previewTickets);

        Set<Long> serviceTickets =
            new BuyBackService(db).list(OWNER, VENDOR).stream()
                .map(BuyBackService.Offer::ticket)
                .collect(Collectors.toSet());
        need(
            serviceTickets.equals(Set.copyOf(previewTickets)),
            "preview tickets must exactly match BuyBackService.list");
        need(
            L066_RebuyPreviewAndVaultGuard.queryActivePreviews(c, OWNER, OTHER_VENDOR).size() == 1,
            "other vendor preview must stay isolated");
      }

      BuyBackService buyBack = new BuyBackService(db);
      expectIllegalArg(() -> buyBack.restore(OWNER, VENDOR, tExpired), "No such sale");
      expectIllegalArg(() -> buyBack.restore(OWNER, VENDOR, tMalformed), "No such sale");
      expectIllegalArg(() -> buyBack.restore(OWNER, VENDOR, tBlank), "No such sale");
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyVaultQualificationAndFallbackRoundtrip() throws Exception {
    Path dir = Files.createTempDirectory("l066-vault-fallback-");
    String previousFlag = System.getProperty(VAULT_FLAG);
    System.setProperty(VAULT_FLAG, "true");
    try (Database db = new Database(dir.resolve("vault.db").toString(), SoloBalance.VANILLA)) {
      setupSchema(db);
      seedQualificationCases(db);
      assertVaultQualificationCases(db);
      assertFallbackRoundtrip(db);
    } finally {
      restoreProperty(VAULT_FLAG, previousFlag);
      deleteTree(dir);
    }
  }

  private static void seedQualificationCases(Database db) throws SQLException {
    withDb(
        db,
        c -> {
          insertGear(c, 201L, 0, 1, 6001L, null);
          insertGear(c, 202L, 0, 2, 6002L, FUTURE_EXPIRE);
          insertGear(c, 203L, 0, 3, 6003L, null);
          insertDye(c, 203L, 0, 0x112233);
          insertGear(c, 204L, 0, 4, 6004L, null);
          insertJewel(c, OWNER, 204L, "Jewel_Atk_01", "");
          insertGear(c, 205L, 0, 5, 6005L, null);
          insertJewel(c, OWNER, 205L, "", "Jewel_Crit_02");
          insertGear(c, 206L, 0, 6, 6006L, null);
          insertStarEngrave(c, 206L);
        });
  }

  private static void assertVaultQualificationCases(Database db) throws SQLException {
    try (Connection c = db.open()) {
      need(L066_RebuyPreviewAndVaultGuard.canCaptureIntoVault(c, OWNER, 201L), "clean gear eligible");
      need(!L066_RebuyPreviewAndVaultGuard.canCaptureIntoVault(c, OWNER, 202L), "expire_time fallback");
      need(!L066_RebuyPreviewAndVaultGuard.canCaptureIntoVault(c, OWNER, 203L), "dye fallback");
      need(!L066_RebuyPreviewAndVaultGuard.canCaptureIntoVault(c, OWNER, 204L), "primary jewel fallback");
      need(!L066_RebuyPreviewAndVaultGuard.canCaptureIntoVault(c, OWNER, 205L), "secondary jewel fallback");
      need(!L066_RebuyPreviewAndVaultGuard.canCaptureIntoVault(c, OWNER, 206L), "star engrave fallback");
    }
  }

  private static void assertFallbackRoundtrip(Database db) throws Exception {
    long startGold = readGold(db);
    TownShopSync.sell(db, OWNER, VENDOR, 0, 2, 1);
    TownShopSync.sell(db, OWNER, VENDOR, 0, 3, 1);
    TownShopSync.sell(db, OWNER, VENDOR, 0, 4, 1);
    need(readGold(db) == startGold + 1500L, "fallback sales must credit exact sell proceeds");

    BuyBackService buyBack = new BuyBackService(db);
    List<BuyBackService.Offer> offers = buyBack.list(OWNER, VENDOR);
    need(offers.size() == 3, "all three fallback-sold gears must appear in BuyBackService");
    for (BuyBackService.Offer offer : offers) {
      need(offer.total() == 500L, "buyback price must match original sell price");
      buyBack.restore(OWNER, VENDOR, offer.ticket());
    }
    need(readGold(db) == startGold, "gold must be conserved after fallback sell + rebuy");

    try (Connection c = db.open()) {
      need(
          FUTURE_EXPIRE.equals(queryString(c, "SELECT expire_time FROM character_inventory WHERE id=202")),
          "future expire_time must survive fallback roundtrip");
      need(
          count(c, "SELECT count(*) FROM p3_dye WHERE instance=203 AND channel=0 AND color=?", 0x112233)
              == 1,
          "dye relation must survive fallback roundtrip");
      need(
          count(c, "SELECT count(*) FROM p12_item_jewel_sockets WHERE item_row_id=204") == 1,
          "jewel socket row must remain intact after fallback roundtrip");
    }
  }

  private static void verifyVaultFullCapacityFallbackAndAntiDoubleSpend() throws Exception {
    Path dir = Files.createTempDirectory("l066-vault-cap64-");
    String previousFlag = System.getProperty(VAULT_FLAG);
    System.setProperty(VAULT_FLAG, "true");
    try (Database db = new Database(dir.resolve("cap64.db").toString(), SoloBalance.VANILLA)) {
      setupSchema(db);
      withDb(db, L066_ShopBuyBackSellFuzzTest_PR1148::seedFullVaultFixture);
      try (Connection c = db.open()) {
        need(!L066_RebuyPreviewAndVaultGuard.canCaptureIntoVault(c, OWNER, 301L), "64-slot full fallback");
        need(L066_RebuyPreviewAndVaultGuard.canCaptureIntoVault(c, OTHER_OWNER, 302L), "other owner ok");
      }
      long startGold = readGold(db);
      TownShopSync.sell(db, OWNER, VENDOR, 0, 1, 1);
      BuyBackService buyBack = new BuyBackService(db);
      long ticket = buyBack.list(OWNER, VENDOR).get(0).ticket();
      buyBack.restore(OWNER, VENDOR, ticket);
      expectIllegalArg(() -> buyBack.restore(OWNER, VENDOR, ticket), "No such sale");
      need(readGold(db) == startGold, "anti-double-spend must preserve gold conservation");

      withDb(db, c -> exec(c, "DELETE FROM p14_salvage_recovery WHERE ticket=1 AND character_id=?", OWNER));
      try (Connection c = db.open()) {
        need(L066_RebuyPreviewAndVaultGuard.canCaptureIntoVault(c, OWNER, 301L), "63-slot vault eligible");
      }
    } finally {
      restoreProperty(VAULT_FLAG, previousFlag);
      deleteTree(dir);
    }
  }

  private static void seedFullVaultFixture(Connection c) throws SQLException {
    createVaultTable(c);
    for (int i = 1; i <= L066_RebuyPreviewAndVaultGuard.VAULT_CAPACITY; i++) {
      insertVaultRow(c, i, OWNER);
    }
    insertGear(c, 301L, 0, 1, 7001L, null);
    insertGearForOwner(c, 302L, OTHER_OWNER, 0, 1, 7002L, null);
  }

  private static void verifyRandomizedFuzzInvariants() throws Exception {
    Path dir = Files.createTempDirectory("l066-fuzz-");
    SplittableRandom rng = new SplittableRandom(0x66L);
    String[] expirePool = {null, "", FUTURE_EXPIRE, PAST_EXPIRE, MALFORMED_EXPIRE, BLANK_EXPIRE};
    try (Database db = new Database(dir.resolve("fuzz.db").toString(), SoloBalance.VANILLA)) {
      setupSchema(db);
      withDb(db, L066_ShopBuyBackSellFuzzTest_PR1148::createVaultTable);
      for (int i = 0; i < 40; i++) {
        runSingleFuzzCase(db, rng, expirePool, i);
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static void runSingleFuzzCase(
      Database db, SplittableRandom rng, String[] expirePool, int iter) throws SQLException {
    long id = 1000L + iter;
    String expire = expirePool[rng.nextInt(expirePool.length)];
    boolean hasDye = rng.nextBoolean();
    boolean hasJewel = rng.nextBoolean();
    boolean vaultFull = iter >= 30;
    withDb(
        db,
        c -> {
          exec(c, "DELETE FROM p14_salvage_recovery");
          if (vaultFull) {
            fillVault(c, OWNER);
          }
          insertGear(c, id, 0, iter % 40, 20000L + iter, expire);
          if (hasDye) {
            insertDye(c, id, rng.nextInt(4), 0x100000 + iter);
          }
          if (hasJewel) {
            insertJewel(c, OWNER, id, "Jewel_Fuzz_" + iter, "");
          }
        });
    boolean expected = (expire == null || expire.isEmpty()) && !hasDye && !hasJewel && !vaultFull;
    try (Connection c = db.open()) {
      boolean actual = L066_RebuyPreviewAndVaultGuard.canCaptureIntoVault(c, OWNER, id);
      need(actual == expected, "fuzz mismatch iter=" + iter + " expected=" + expected + " actual=" + actual);
    }
    withDb(db, c -> exec(c, "DELETE FROM character_inventory WHERE id=?", id));
  }

  private static void fillVault(Connection c, long owner) throws SQLException {
    for (int k = 1; k <= L066_RebuyPreviewAndVaultGuard.VAULT_CAPACITY; k++) {
      insertVaultRow(c, k, owner);
    }
  }

  private static long seedSoldItemWithPreview(
      Database db, long id, int slot, long serial, String expire, String vendor) throws Exception {
    withDb(db, c -> insertGear(c, id, 0, slot, serial, expire));
    TownShopSync.sell(db, OWNER, vendor, 0, slot, 1);
    try (Connection c = db.open()) {
      long ticket =
          count(
              c,
              "SELECT id FROM track2_merchant_sale WHERE owner=? AND vendor=? AND original_instance=?",
              OWNER,
              vendor,
              id);
      exec(
          c,
          "INSERT INTO track2_merchant_preview(sale,item) VALUES(?,?)",
          ticket,
          new byte[] {1, 2, 3, (byte) slot});
      return ticket;
    }
  }

  private static void setupSchema(Database db) throws Exception {
    db.applySchema();
    withDb(
        db,
        c -> {
          try (var st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS character_inventory");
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
                    + "option_choice TEXT,expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
            createSupportTables(st);
            seedFixtures(st);
          }
        });
  }

  private static void createSupportTables(java.sql.Statement st) throws SQLException {
    st.execute(
        "CREATE TABLE IF NOT EXISTS equipment_instance_status("
            + "instance_id INTEGER NOT NULL,"
            + "kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')),"
            + "status_key TEXT NOT NULL,value REAL NOT NULL,source TEXT NOT NULL,"
            + "PRIMARY KEY(instance_id,kind,status_key))");
    st.execute(
        "CREATE TABLE IF NOT EXISTS track2_merchant_preview("
            + "sale INTEGER PRIMARY KEY REFERENCES track2_merchant_sale(id) ON DELETE CASCADE,"
            + "item BLOB NOT NULL)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS p3_dye("
            + "instance INTEGER NOT NULL REFERENCES character_inventory(id) ON DELETE CASCADE,"
            + "channel INTEGER NOT NULL CHECK(channel BETWEEN 0 AND 3),"
            + "color INTEGER NOT NULL, PRIMARY KEY(instance,channel))");
    st.execute(
        "CREATE TABLE IF NOT EXISTS p12_item_jewel_sockets("
            + "character_id INTEGER NOT NULL,item_row_id INTEGER NOT NULL,"
            + "socket_count INTEGER NOT NULL DEFAULT 0,"
            + "primary_socket_shape_id TEXT NOT NULL DEFAULT '',"
            + "secondary_socket_shape_id TEXT NOT NULL DEFAULT '',"
            + "primary_jewel_id TEXT NOT NULL DEFAULT '',"
            + "secondary_jewel_id TEXT NOT NULL DEFAULT '',"
            + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id,item_row_id))");
    st.execute(
        "CREATE TABLE IF NOT EXISTS p12_item_star_engrave("
            + "character_id INTEGER NOT NULL,item_row_id INTEGER NOT NULL PRIMARY KEY)");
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
            + " MaxPossessionLimit INTEGER, MaxStackCount INTEGER)");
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

  private static void seedFixtures(java.sql.Statement st) throws SQLException {
    st.execute("INSERT INTO ClassInfo(row_id,Id,ClassType) VALUES(1,'WARRIOR',1)");
    st.execute("INSERT INTO ShopInfo(row_id,IsCanonical) VALUES(1,1)");
    st.execute(
        "INSERT INTO FixedNpcInfo(row_id,Id,Shop_table,Shop_row_id)"
            + " VALUES(1,'" + VENDOR + "','ShopInfo',1),(2,'" + OTHER_VENDOR + "','ShopInfo',1)");
    st.execute(
        "INSERT INTO ItemInfo(row_id,Id,SellPrice,PriceCategory,Grade,ItemLevel,CanSellTotheShop,"
            + "MaxPossessionLimit,MaxStackCount)"
            + " VALUES(1,'" + GEAR_ID + "',500,'WEAPON','RARE',75,'true',0,1)");
    st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'l066-test','')");
    st.execute(
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia)"
            + " VALUES(1,1,0,'Tester',1,75,100000,0),(2,1,1,'Other',1,75,100000,0)");
  }

  private static void createVaultTable(Connection c) throws SQLException {
    try (var st = c.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p14_salvage_recovery("
              + "ticket INTEGER PRIMARY KEY, character_id INTEGER NOT NULL,"
              + "item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER DEFAULT 0)");
    }
  }

  private static void insertVaultRow(Connection c, int ticket, long owner) throws SQLException {
    exec(
        c,
        "INSERT INTO p14_salvage_recovery(ticket,character_id,item_serial,item_serial_hi)"
            + " VALUES(?,?,?,0)",
        ticket,
        owner,
        90000 + ticket);
  }

  private static void insertGear(
      Connection c, long id, int tab, int slot, long serialLo, String expireTime)
      throws SQLException {
    insertGearForOwner(c, id, OWNER, tab, slot, serialLo, expireTime);
  }

  private static void insertGearForOwner(
      Connection c, long id, long owner, int tab, int slot, long serialLo, String expireTime)
      throws SQLException {
    exec(
        c,
        """
        INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,
          item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,
          enhance_level,expire_time,tab)
        VALUES(?,?,?,?,?,?,?,1,'RARE',100.0,1,0,0,?,?)""",
        id, owner, (tab << 16) | slot, slot, serialLo, 0L, GEAR_ID, expireTime, tab);
  }

  private static void insertDye(Connection c, long id, int channel, int color) throws SQLException {
    exec(c, "INSERT INTO p3_dye(instance,channel,color) VALUES(?,?,?)", id, channel, color);
  }

  private static void insertJewel(
      Connection c, long owner, long id, String primaryJewel, String secondaryJewel)
      throws SQLException {
    exec(
        c,
        "INSERT INTO p12_item_jewel_sockets(character_id,item_row_id,socket_count,"
            + "primary_jewel_id,secondary_jewel_id,updated_at) VALUES(?,?,2,?,?,1)",
        owner, id, primaryJewel, secondaryJewel);
  }

  private static void insertStarEngrave(Connection c, long id) throws SQLException {
    exec(c, "INSERT INTO p12_item_star_engrave(character_id,item_row_id) VALUES(?,?)", OWNER, id);
  }

  private static void updateSaleExpire(Connection c, long ticket, String expire)
      throws SQLException {
    exec(c, "UPDATE track2_merchant_sale SET expire_time=? WHERE id=?", expire, ticket);
  }

  @FunctionalInterface
  private interface SqlWork {
    void run(Connection c) throws SQLException;
  }

  private static void withDb(Database db, SqlWork work) throws SQLException {
    try (Connection c = db.open()) {
      work.run(c);
    }
  }

  private static void exec(Connection c, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private static void expectIllegalArg(Action action, String expectedFragment) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException e) {
      need(
          e.getMessage() != null && e.getMessage().contains(expectedFragment),
          "unexpected message: " + e.getMessage());
      return;
    }
    throw new AssertionError("expected IllegalArgumentException containing: " + expectedFragment);
  }

  private static long readGold(Database db) throws SQLException {
    try (Connection c = db.open()) {
      return count(c, "SELECT gold FROM game_character WHERE id=?", OWNER);
    }
  }

  private static long count(Connection c, String sql, Object... args) throws SQLException {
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

  private static String queryString(Connection c, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        need(rs.next(), "empty string query: " + sql);
        return rs.getString(1);
      }
    }
  }

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    } catch (Exception e) {
      System.err.println("cleanup warning: " + e.getMessage());
    }
  }

  private static void need(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
