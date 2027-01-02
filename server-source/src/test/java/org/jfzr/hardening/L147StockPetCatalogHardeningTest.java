/* 【模块职责】验证 StockPetCatalog 在线商店权威优先、禁止内容店绕过与空商店过滤集合受控拒绝。
 * 【上游入口与下游输出】直接调用 StockPetCatalog 解析/领养入口，核对数据库背包、金币与异常类型。
 * 【线程模型与不变量】每组用例使用独立临时 SQLite 库，结束即清理 WAL/SHM 文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 StockPetCatalog 目录优先级或过滤条件后运行本测试。
 */

package org.jfzr.hardening;

import static org.jfzr.testing.SqliteFixture.executeSql;
import static org.jfzr.testing.SqliteFixture.longOrZero;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12StockSaveBridge.StockActionResult;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.ItemHash;

public final class L147StockPetCatalogHardeningTest {
  private static final int CHAR_ID = 1;
  private static final long NOW_MILLIS = 1_760_000_000_000L;

  private L147StockPetCatalogHardeningTest() {}

  public static void main(String[] args) throws Exception {
    verifyOnlineCannotBypassStockShopConstraintsViaContentShop();
    verifyOnlineRejectsContentShopOnlyPet();
    verifyOnlineValidStockPetAdoptionSucceeds();
    verifyCrestPriceUsesTheSpecifiedRoleTab();
    verifyEmptyAndNullAllowedShopFiltersAreRejectedWithoutSqlException();
    verifyOfflineContentShopFallbackAndExplicitShopWhitelist();
    System.out.println("L147StockPetCatalogHardeningTest PASS: 全部在线宠物目录权威与空过滤集合加固断言通过");
  }

  private static void verifyOnlineCannotBypassStockShopConstraintsViaContentShop() throws Exception {
    Path dbPath = Files.createTempFile("l147-online-no-bypass-", ".db");
    try (Database db = openStockShopDatabase(dbPath, 50, 1)) {
      int petHash = ItemHash.of("Pet_Strict");
      seedContentShopPet(db, "pet:strict", "Pet_Strict", 500);
      seedStockShopPet(db, 201, "Pet_Strict", 10, 800, "(60,70)", "(1000,9999)", "WARRIOR");

      assertBusinessRejection(
          () -> invokeResolvePetOffer(db, CHAR_ID, petHash, List.of(10), 2000L, true),
          "在线低等级角色不得借 p12_content_shop_item 绕过 RequiredLevelRange");

      executeSql(db, "UPDATE game_character SET level = 65, class_id = 2 WHERE id = 1");
      assertBusinessRejection(
          () -> invokeResolvePetOffer(db, CHAR_ID, petHash, List.of(10), 2000L, true),
          "在线不匹配职业不得借 p12_content_shop_item 绕过 VisibleClassType");

      // 3. Match class (WARRIOR=1), but low tierAttackPower (500 < 1000) must be rejected
      executeSql(db, "UPDATE game_character SET class_id = 1 WHERE id = 1");
      assertBusinessRejection(
          () -> invokeResolvePetOffer(db, CHAR_ID, petHash, List.of(10), 500L, true),
          "在线低战力角色不得借 p12_content_shop_item 绕过 RequiredTierAttackPowerRange");

      // 4. Non-visible NPC shop (allowedShopRowIds = [99] != 10) must be rejected
      assertBusinessRejection(
          () -> invokeResolvePetOffer(db, CHAR_ID, petHash, List.of(99), 2000L, true),
          "在线非可见商店 NPC 不得借 p12_content_shop_item 绕过 allowedShopRowIds");

      require(longOrZero(db, "SELECT gold FROM game_character WHERE id = 1") == 1_000_000L, "拒绝后金币不变");
      require(longOrZero(db, "SELECT count(*) FROM character_inventory WHERE character_id = 1") == 0L, "拒绝后背包不变");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyCrestPriceUsesTheSpecifiedRoleTab() throws Exception {
    Path file = Files.createTempFile("pet-crest-shop-", ".db");
    try (Database db = openStockShopDatabase(file, 65, 1)) {
      seedStockShopPet(db, 202, "Pet_Quoted", 10, 0, "(1,150)", "(0,9999)", "");
      executeSql(db, "INSERT INTO inventory_tab_map VALUES(3,'MATERIAL_TAB','ROLE')");
      executeSql(db, "INSERT INTO ItemInfo(row_id,Id,InventoryTab) VALUES(404,'Insignia','MATERIAL_TAB')");
      executeSql(db, "CREATE TABLE CrestInfo_(row_id INTEGER,_parent_table TEXT,_parent_row_id TEXT,"
          + "_ordinal TEXT,Id TEXT,Count TEXT)");
      executeSql(db, "INSERT INTO CrestInfo_ VALUES(1,'SellItem','1202','0','Insignia','30')");
      executeSql(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,stack_count,tab)"
          + " VALUES(1,91,1,901,'Insignia',14,3),(1,92,2,902,'Insignia',25,3),(1,93,3,903,'Insignia',90,1)");
      int pet = ItemHash.of("Pet_Quoted");
      for (String column : List.of("Price_FriendPoint", "RequiredKirenosLevel")) {
        executeSql(db, "UPDATE SellItem SET " + column + "='not-a-number' WHERE row_id=1202");
        assertBusinessRejection(() -> invokeAdoptPet(db, CHAR_ID, pet, List.of(10), 0, true),
            "不能把不明的货币或等级条件当作零：" + column);
        executeSql(db, "UPDATE SellItem SET " + column + "=NULL WHERE row_id=1202");
      }
      StockActionResult sale = invokeAdoptPet(db, CHAR_ID, pet, List.of(10), 0, true);
      require(sale.applied() && sale.syncedSlots().size() == 3, "两格材料与宠物格均应刷新");
      require(longOrZero(db, "SELECT SUM(stack_count) FROM character_inventory WHERE tab=3") == 9,
          "按报价跨格扣除 14+16 个徽记");
      require(longOrZero(db, "SELECT stack_count FROM character_inventory WHERE item_serial=903") == 90
              && longOrZero(db, "SELECT gold FROM game_character WHERE id=1") == 1_000_000L,
          "其他物品栏及金币保持不变");
      assertBusinessRejection(() -> invokeAdoptPet(db, CHAR_ID, pet, List.of(10), 0, true),
          "其余材料不足不能扣除错误栏的同名物品");
      require(longOrZero(db, "SELECT COUNT(*) FROM p19_pet_instance") == 1
              && longOrZero(db, "SELECT COUNT(*) FROM economy_double_entry_journal WHERE reason_opcode=0xAFE6") == 6,
          "未完成的再次购买不能多发宠物或多写分录");
    } finally {
      deleteDbFiles(file);
    }
  }

  private static void verifyOnlineRejectsContentShopOnlyPet() throws Exception {
    Path dbPath = Files.createTempFile("l147-online-content-only-", ".db");
    try (Database db = openStockShopDatabase(dbPath, 65, 1)) {
      int contentOnlyHash = ItemHash.of("Pet_ContentOnly");
      seedContentShopPet(db, "pet:only", "Pet_ContentOnly", 500);
      assertBusinessRejection(
          () -> invokeResolvePetOffer(db, CHAR_ID, contentOnlyHash, List.of(10), 2000L, true),
          "在线模式下仅存在于 p12_content_shop_item 的商品必须被拒绝");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyOnlineValidStockPetAdoptionSucceeds() throws Exception {
    Path dbPath = Files.createTempFile("l147-online-valid-", ".db");
    try (Database db = openStockShopDatabase(dbPath, 65, 1)) {
      int petHash = ItemHash.of("Pet_ValidOnline");
      seedContentShopPet(db, "pet:valid", "Pet_ValidOnline", 100);
      seedStockShopPet(db, 202, "Pet_ValidOnline", 10, 800, "(60,70)", "(1000,9999)", "WARRIOR|ROGUE");

      StockActionResult result = invokeAdoptPet(db, CHAR_ID, petHash, List.of(10), 2000L, true);
      require(result.applied(), "符合全部在线约束的正规宠物领养应成功");
      require(longOrZero(db, "SELECT gold FROM game_character WHERE id = 1") == 999_200L,
          "在线领养必须按 SellItem 权威价 800 扣款，而非内容店 100");
      require(
          longOrZero(db, "SELECT count(*) FROM character_inventory WHERE character_id = 1 AND item_id = 'Pet_ValidOnline' AND tab = 6")
              == 1L,
          "正规宠物应落入 PET_TAB=6");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyEmptyAndNullAllowedShopFiltersAreRejectedWithoutSqlException() throws Exception {
    Path dbPath = Files.createTempFile("l147-empty-filter-", ".db");
    try (Database db = openStockShopDatabase(dbPath, 65, 1)) {
      int petHash = ItemHash.of("Pet_ValidOnline");
      seedContentShopPet(db, "pet:valid", "Pet_ValidOnline", 500);
      seedStockShopPet(db, 202, "Pet_ValidOnline", 10, 800, "(1,70)", "(0,9999)", "WARRIOR");

      assertBusinessRejection(
          () -> invokeResolvePetOffer(db, CHAR_ID, petHash, List.of(), 2000L, true),
          "online=true 且 allowedShopRowIds 为空列表时必须抛出 BusinessRejectionException");
      assertBusinessRejection(
          () -> invokeResolvePetOffer(db, CHAR_ID, petHash, List.of(), 2000L, false),
          "online=false 且 allowedShopRowIds 为空列表时必须抛出 BusinessRejectionException");
      assertBusinessRejection(
          () -> invokeResolvePetOffer(db, CHAR_ID, petHash, null, 2000L, true),
          "online=true 且 allowedShopRowIds 为 null 时必须抛出 BusinessRejectionException");

      String emptyClause = invokeBuildShopFilterClause(List.of());
      require("AND 1 = 0 ".equals(emptyClause), "buildShopFilterClause(List.of()) 必须返回 AND 1 = 0 防呆子句");
      Object stockResult = invokeFindInStockShop(db, CHAR_ID, petHash, List.of(), 2000L, true);
      require(stockResult == null, "findInStockShop 收到空列表时必须短路返回 null");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyOfflineContentShopFallbackAndExplicitShopWhitelist() throws Exception {
    Path offlineDbPath = Files.createTempFile("l147-offline-fallback-", ".db");
    try (Database db = openMinimalOfflineDatabase(offlineDbPath)) {
      seedContentShopPet(db, "pet:47", "P12_Pet_47", 500);
      StockActionResult result = invokeAdoptPet(db, CHAR_ID, 47, null, 0L, false);
      require(result.applied(), "online=false 且 allowedShopRowIds=null 且无静态商店表时应回退内容店并领养成功");
      require(longOrZero(db, "SELECT gold FROM game_character WHERE id = 1") == 999_500L, "离线内容店回退应扣款 500");
      require(
          longOrZero(db, "SELECT count(*) FROM character_inventory WHERE character_id = 1 AND item_id = 'P12_Pet_47' AND tab = 6")
              == 1L,
          "离线内容店回退应发放 P12_Pet_47 至 PET_TAB=6");
    } finally {
      deleteDbFiles(offlineDbPath);
    }

    Path restrictedDbPath = Files.createTempFile("l147-offline-restricted-", ".db");
    try (Database db = openStockShopDatabase(restrictedDbPath, 65, 1)) {
      int petHash = ItemHash.of("Pet_Strict");
      seedContentShopPet(db, "pet:strict", "Pet_Strict", 500);
      seedStockShopPet(db, 203, "Pet_Strict", 10, 800, "(1,70)", "", "WARRIOR");
      assertBusinessRejection(
          () -> invokeResolvePetOffer(db, CHAR_ID, petHash, List.of(99), 0L, false),
          "online=false 但显式传入受限 allowedShopRowIds 未命中时不得静默降级至内容店");
    } finally {
      deleteDbFiles(restrictedDbPath);
    }
  }

  private static Object invokeResolvePetOffer(
      Database db,
      int characterId,
      int itemHash,
      List<Integer> allowedShopRowIds,
      long tierAttackPower,
      boolean online)
      throws Exception {
    Class<?> catalog = Class.forName("org.jfzr.feature.StockPetCatalog");
    Method method =
        catalog.getDeclaredMethod(
            "resolvePetOfferInTx",
            Connection.class,
            int.class,
            int.class,
            List.class,
            long.class,
            boolean.class);
    method.setAccessible(true);
    try (Connection conn = db.open()) {
      return method.invoke(null, conn, characterId, itemHash, allowedShopRowIds, tierAttackPower, online);
    } catch (InvocationTargetException ex) {
      Throwable cause = ex.getCause();
      if (cause instanceof Exception e) {
        throw e;
      }
      if (cause instanceof Error err) {
        throw err;
      }
      throw ex;
    }
  }

  private static Object invokeFindInStockShop(
      Database db,
      int characterId,
      int itemHash,
      List<Integer> allowedShopRowIds,
      long tierAttackPower,
      boolean online)
      throws Exception {
    Class<?> catalog = Class.forName("org.jfzr.feature.StockPetCatalog");
    Method method =
        catalog.getDeclaredMethod(
            "findInStockShop",
            Connection.class,
            int.class,
            int.class,
            List.class,
            long.class,
            boolean.class);
    method.setAccessible(true);
    try (Connection conn = db.open()) {
      return method.invoke(null, conn, characterId, itemHash, allowedShopRowIds, tierAttackPower, online);
    } catch (InvocationTargetException ex) {
      Throwable cause = ex.getCause();
      if (cause instanceof Exception e) {
        throw e;
      }
      throw ex;
    }
  }

  private static String invokeBuildShopFilterClause(List<Integer> allowedShopRowIds) throws Exception {
    Class<?> catalog = Class.forName("org.jfzr.feature.StockPetCatalog");
    Method method = catalog.getDeclaredMethod("buildShopFilterClause", List.class);
    method.setAccessible(true);
    return (String) method.invoke(null, allowedShopRowIds);
  }

  private static StockActionResult invokeAdoptPet(
      Database db,
      int characterId,
      int itemHash,
      List<Integer> allowedShopRowIds,
      long tierAttackPower,
      boolean online)
      throws Exception {
    Class<?> catalog = Class.forName("org.jfzr.feature.StockPetCatalog");
    Method method =
        catalog.getDeclaredMethod(
            "adoptPetInTx",
            Connection.class,
            int.class,
            int.class,
            long.class,
            List.class,
            long.class,
            boolean.class);
    method.setAccessible(true);
    try (Connection conn = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      StockActionResult result =
          (StockActionResult)
              method.invoke(
                  null,
                  conn,
                  characterId,
                  itemHash,
                  NOW_MILLIS,
                  allowedShopRowIds,
                  tierAttackPower,
                  online);
      tx.commit();
      return result;
    } catch (InvocationTargetException ex) {
      Throwable cause = ex.getCause();
      if (cause instanceof Exception e) {
        throw e;
      }
      throw ex;
    }
  }

  private static Database openMinimalOfflineDatabase(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    P12ContentCatalogDao.applyContentSchema(db);
    executeSql(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT, account_id INTEGER NOT NULL, "
            + "level INTEGER NOT NULL DEFAULT 60, class_id INTEGER NOT NULL DEFAULT 1, "
            + "gold INTEGER NOT NULL, dia INTEGER NOT NULL, updated_at TEXT, delete_at TEXT)");
    executeSql(
        db,
        "INSERT INTO game_character(id, name, account_id, level, class_id, gold, dia) "
            + "VALUES (1, 'OfflineAlice', 101, 60, 1, 1000000, 10000)");
    executeSql(
        db,
        "CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY, "
            + "paid_expand_level INTEGER NOT NULL DEFAULT 0)");
    executeSql(
        db,
        "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, "
            + "CashInventoryNumber INTEGER, src_file TEXT)");
    executeSql(
        db,
        "INSERT INTO InventoryExtendLevelInfo(ExpandLevel, SlotSize, CashInventoryNumber, src_file) "
            + "VALUES (1, 32, 0, 'GeneralInfo_CN.xml')");
    executeSql(
        db,
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
            + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
            + "item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, "
            + "grade TEXT NOT NULL DEFAULT 'RARE', durability REAL NOT NULL DEFAULT 100.0, "
            + "stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, "
            + "tab INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0)");
    executeSql(db, "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, code TEXT NOT NULL, scope TEXT NOT NULL)");
    executeSql(db, "INSERT INTO inventory_tab_map(tab_value, code, scope) VALUES (6, 'PET_TAB', 'ROLE')");
    return db;
  }

  private static Database openStockShopDatabase(Path dbPath, int level, int classId) throws Exception {
    Database db = openMinimalOfflineDatabase(dbPath);
    executeSql(db, "UPDATE game_character SET level = " + level + ", class_id = " + classId + " WHERE id = 1");
    executeSql(db, "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT)");
    executeSql(db, "INSERT INTO ClassInfo(row_id, ClassType, Id) VALUES (1, 1, 'WARRIOR'), (2, 2, 'ROGUE')");
    executeSql(db, "CREATE TABLE ShopInfo(row_id INTEGER PRIMARY KEY, Id TEXT, IsCanonical INTEGER)");
    executeSql(db, "INSERT INTO ShopInfo(row_id, Id, IsCanonical) VALUES (10, 'CanonPetShop', 1), (99, 'OtherShop', 1)");
    executeSql(
        db,
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT, "
            + "Grade TEXT, MaxStackCount INTEGER, MaxPossessionLimit INTEGER)");
    executeSql(
        db,
        "CREATE TABLE SellItem("
            + "row_id INTEGER PRIMARY KEY, Shop_row_id INTEGER, RowKind TEXT, SellItemRef_row_id INTEGER, "
            + "OutputItemId TEXT, Price_Gold TEXT, RegisterTime TEXT, UnRegisterTime TEXT, "
            + "RequiredGuildLevelRange TEXT, RequiredKirenosLevel TEXT, RequiredLevelRange TEXT, "
            + "RequiredTierAttackPowerRange TEXT, VisibleClassType TEXT, Price_FriendPoint TEXT, "
            + "Price_GuildCoin TEXT, Price_ImprintingCoin TEXT, Price_WarPoint TEXT, "
            + "Price_MemberSiegeCoin TEXT, Price_DestinyPoint TEXT, Price_MentorPoint TEXT, "
            + "Price_MenteePoint TEXT, Price_Mileage TEXT)");
    return db;
  }

  private static void seedContentShopPet(Database db, String entryId, String itemId, long price)
      throws Exception {
    executeSql(
        db,
        "INSERT INTO p12_content_shop_item(shop_entry_id, shop_id, output_item_id, category, price, stack_count, source_xml) "
            + "VALUES ('"
            + entryId
            + "', 'fixture', '"
            + itemId
            + "', 'PET', "
            + price
            + ", 1, 'test.xml')");
  }

  private static void seedStockShopPet(
      Database db,
      int itemRowId,
      String itemId,
      int shopRowId,
      int priceGold,
      String levelRange,
      String tierRange,
      String visibleClasses)
      throws Exception {
    try (var connection = db.open();
        var item = connection.prepareStatement(
            "INSERT INTO ItemInfo(row_id,Id,InventoryTab,Grade,MaxStackCount,MaxPossessionLimit) "
                + "VALUES(?,?,'PET_TAB','EPIC',1,0)");
        var sale = connection.prepareStatement(
            "INSERT INTO SellItem(row_id,Shop_row_id,RowKind,OutputItemId,Price_Gold,RequiredLevelRange,"
                + "RequiredTierAttackPowerRange,VisibleClassType) VALUES(?,?,'GOODS',?,?,?,?,?)")) {
      item.setInt(1, itemRowId);
      item.setString(2, itemId);
      item.executeUpdate();
      sale.setInt(1, 1000 + itemRowId);
      sale.setInt(2, shopRowId);
      sale.setString(3, itemId);
      sale.setInt(4, priceGold);
      sale.setString(5, levelRange);
      sale.setString(6, tierRange);
      sale.setString(7, visibleClasses);
      sale.executeUpdate();
    }
  }

  @FunctionalInterface
  private interface ThrowingSupplier {
    Object get() throws Exception;
  }

  private static void assertBusinessRejection(ThrowingSupplier action, String message) {
    try {
      action.get();
    } catch (BusinessRejectionException expected) {
      return;
    } catch (SQLException sqlEx) {
      throw new AssertionError("预期抛出 BusinessRejectionException 却抛出 SQLException: " + message, sqlEx);
    } catch (Exception other) {
      throw new AssertionError(
          "预期抛出 BusinessRejectionException 却抛出 " + other.getClass().getName() + ": " + message, other);
    }
    throw new AssertionError("预期抛出 BusinessRejectionException 但未抛出: " + message);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }
}
