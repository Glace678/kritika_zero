// 【模块职责】红队回归验证 L080 售出后 6 张扩展附属表遗漏导致的保险库回购锁死与孤儿行泄漏，含 32 线程并发竞态。
// 【上游入口与下游输出】直接驱动 TownShopSync、P12TownConvenienceService、BuyBackService、MerchantRecoveryVault 与 L080SellAuxCleanupGuard。
// 【线程模型与不变量】每个场景独立临时 SQLite 库；验证未接线基线复现约束冲突、接入胶囊后 100% 恢复成功、零孤儿行且并发精确单次兑现。
// 【安全修改指南】次日完成 1 行接线后，未接线基线用例可转为直通断言，其余护栏与 32 线程并发不变量须永久保留。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.BuyBackService;
import org.jfzr.economy.MerchantRecoveryVault;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12TownConvenienceService;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.redteam.guards.L080SellAuxCleanupGuard;

public final class BuyBackSellConsumeRaceTest {
  private static final String VAULT_FLAG = "jfzr.p14.merchantRecoveryVault";
  private static final String VENDOR = "Gilbert";
  private static final long OWNER = 1L;
  private static final long START_GOLD = 1_000_000L;
  private static final long SWORD_PRICE = 1200L;
  private static final int RACE_THREADS = 32;

  private BuyBackSellConsumeRaceTest() {}

  public static void main(String[] args) throws Exception {
    int checks = 0;
    checks += verifyScenarioEVaultModeBaselineAndGuarded();
    checks += verifyScenarioEClassicModeAndPartialStack();
    checks += verifyScenarioE3BatchSellBaselineAndGuarded();
    checks += verify32ThreadSellCleanupRestoreRace();
    System.out.println("PASS BuyBackSellConsumeRaceTest checks=" + checks);
  }

  private static int verifyScenarioEVaultModeBaselineAndGuarded() throws Exception {
    Path dir = Files.createTempDirectory("l080-scenario-e-vault-");
    String prevFlag = System.getProperty(VAULT_FLAG);
    System.setProperty(VAULT_FLAG, "true");
    try (Database db = openFixtureDb(dir)) {
      long itemA = insertEquip(db, 1001L, 0, 5001L);
      seedEnchantAndSocket(db, OWNER, itemA, "ENC_ATK_A", "JEWEL_RED_A");
      long itemB = insertEquip(db, 1002L, 1, 5002L);
      seedEnchantAndSocket(db, OWNER, itemB, "ENC_ATK_B", "JEWEL_RED_B");

      // 基线复现：未接线 TownShopSync.sell 后遗留附魔/宝石孤儿行，导致回购触发唯一约束锁死。
      long goldAfterA = TownShopSync.sell(db, OWNER, VENDOR, 0, 0, 1);
      require(goldAfterA == START_GOLD + SWORD_PRICE, "vault sell A gold mismatch");
      require(countOrphans(db, itemA) == 2L, "unwired baseline must leave 2 orphans for A");
      long ticketA = latestBuyBackTicket(db, OWNER, VENDOR);
      assertRestoreHitsUniqueConstraint(db, ticketA);

      // 接入 L080SellAuxCleanupGuard 清理后：经 BuyBackService.restore 100% 恢复成功并保留附魔与宝石。
      runGuardCleanup(db, OWNER, itemA);
      require(countOrphans(db, itemA) == 0L, "guarded A orphans must be 0");
      var restoredA = new BuyBackService(db).restore(OWNER, VENDOR, ticketA);
      require(restoredA.instance() == itemA && restoredA.wallet() == START_GOLD, "restored A mismatch");
      assertEnchantAndSocketPreserved(db, OWNER, itemA, "ENC_ATK_A", "JEWEL_RED_A");

      // 第二件装备验证直接经 MerchantRecoveryVault.restore 恢复同样 100% 成功。
      long goldAfterB = TownShopSync.sell(db, OWNER, VENDOR, 0, 1, 1);
      require(goldAfterB == START_GOLD + SWORD_PRICE, "vault sell B gold mismatch");
      runGuardCleanup(db, OWNER, itemB);
      require(countOrphans(db, itemB) == 0L, "guarded B orphans must be 0");
      var vault = new MerchantRecoveryVault(db);
      long vaultTicketB = vault.offers(OWNER).get(0).ticket();
      var restoredB = vault.restore(OWNER, vaultTicketB);
      require(restoredB.instance() == itemB && restoredB.wallet() == START_GOLD, "restored B mismatch");
      assertEnchantAndSocketPreserved(db, OWNER, itemB, "ENC_ATK_B", "JEWEL_RED_B");
      return 10;
    } finally {
      restoreProperty(VAULT_FLAG, prevFlag);
      cleanupDir(dir);
    }
  }

  private static int verifyScenarioEClassicModeAndPartialStack() throws Exception {
    Path dir = Files.createTempDirectory("l080-scenario-e-classic-");
    String prevFlag = System.getProperty(VAULT_FLAG);
    System.setProperty(VAULT_FLAG, "false");
    try (Database db = openFixtureDb(dir)) {
      long fullItem = insertEquip(db, 2001L, 0, 6001L);
      seedAllSixAuxTables(db, OWNER, fullItem);
      long stackItem = insertStackPotion(db, 2002L, 1, 6002L, 5);
      seedEnchantAndSocket(db, OWNER, stackItem, "ENC_STACK", "JEWEL_STACK");

      // 经典模式整格售出：未接线遗漏 6 张扩展表孤儿行。
      TownShopSync.sell(db, OWNER, VENDOR, 0, 0, 1);
      require(countOrphans(db, fullItem) == 6L, "classic unwired leaves 6 orphans");
      runGuardCleanup(db, OWNER, fullItem);
      require(countOrphans(db, fullItem) == 0L, "classic guarded clears all 6 orphans");

      // 部分堆叠售出（count < stack_count）不应触发整格附属行删除。
      TownShopSync.sell(db, OWNER, VENDOR, 1, 1, 2);
      require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=?", stackItem) == 3L,
          "partial stack reduced to 3");
      require(countOrphans(db, stackItem) == 2L, "partial stack aux rows must remain intact");
      return 4;
    } finally {
      restoreProperty(VAULT_FLAG, prevFlag);
      cleanupDir(dir);
    }
  }

  private static int verifyScenarioE3BatchSellBaselineAndGuarded() throws Exception {
    Path dir = Files.createTempDirectory("l080-scenario-e3-batch-");
    String prevFlag = System.getProperty(VAULT_FLAG);
    System.setProperty(VAULT_FLAG, "false");
    try (Database db = openFixtureDb(dir)) {
      long batchItem = insertEquip(db, 3001L, 0, 7001L);
      seedEnchantAndSocket(db, OWNER, batchItem, "ENC_BATCH", "JEWEL_BATCH");

      var stateDao = new P12WaveStateDao(db);
      var req = List.of(new P12StockSaveBridge.SellItemRequest(0, 0, 1));
      var res = P12TownConvenienceService.sellInventoryItemsAtomic(stateDao, (int) OWNER, req, VENDOR, true);
      require(res.applied() && res.primaryId() == SWORD_PRICE, "batch sell must apply");
      require(countOrphans(db, batchItem) == 2L, "unwired E3 batch sell leaves 2 orphans");

      runGuardCleanup(db, OWNER, batchItem);
      require(countOrphans(db, batchItem) == 0L, "guarded E3 batch sell orphans must be 0");
      long ticket = latestBuyBackTicket(db, OWNER, VENDOR);
      var restored = new BuyBackService(db).restore(OWNER, VENDOR, ticket);
      require(restored.instance() == batchItem && restored.wallet() == START_GOLD, "E3 restore failed");
      return 4;
    } finally {
      restoreProperty(VAULT_FLAG, prevFlag);
      cleanupDir(dir);
    }
  }

  private static int verify32ThreadSellCleanupRestoreRace() throws Exception {
    Path dir = Files.createTempDirectory("l080-race-32t-");
    String prevFlag = System.getProperty(VAULT_FLAG);
    System.setProperty(VAULT_FLAG, "true");
    ExecutorService pool = Executors.newFixedThreadPool(RACE_THREADS);
    try (Database db = openFixtureDb(dir)) {
      long[] instances = new long[RACE_THREADS];
      long[] tickets = new long[RACE_THREADS];
      for (int i = 0; i < RACE_THREADS; i++) {
        instances[i] = insertEquip(db, 4000L + i, i, 8000L + i);
        seedEnchantAndSocket(db, OWNER, instances[i], "ENC_RACE_" + i, "JEWEL_RACE_" + i);
        TownShopSync.sell(db, OWNER, VENDOR, 0, i, 1);
        runGuardCleanup(db, OWNER, instances[i]);
        require(countOrphans(db, instances[i]) == 0L, "pre-race orphan check slot=" + i);
        tickets[i] = vaultTicketByInstance(db, instances[i]);
      }

      // 32 线程同时竞争：每个票据由 2 个通道（偶数用 MerchantRecoveryVault，奇数也冲撞同一票据）并发赎回。
      CountDownLatch ready = new CountDownLatch(RACE_THREADS);
      CountDownLatch start = new CountDownLatch(1);
      AtomicInteger restoredCount = new AtomicInteger();
      AtomicInteger uniqueErrors = new AtomicInteger();
      AtomicInteger unexpectedErrors = new AtomicInteger();
      for (int t = 0; t < RACE_THREADS; t++) {
        int workerId = t;
        int pairIndex = workerId / 2;
        pool.submit(() -> runRestoreWorker(
            db, tickets[pairIndex], workerId, ready, start, restoredCount, uniqueErrors, unexpectedErrors));
      }
      require(ready.await(15, TimeUnit.SECONDS), "32 workers ready timeout");
      start.countDown();
      pool.shutdown();
      require(pool.awaitTermination(30, TimeUnit.SECONDS), "32 workers finish timeout");

      require(uniqueErrors.get() == 0, "unique constraint errors must be 0, got " + uniqueErrors.get());
      require(unexpectedErrors.get() == 0, "unexpected errors must be 0, got " + unexpectedErrors.get());
      require(restoredCount.get() == RACE_THREADS / 2,
          "exact-once restore for 16 contested tickets, got " + restoredCount.get());
      long expectedGold = START_GOLD + (RACE_THREADS / 2L) * SWORD_PRICE;
      require(scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == expectedGold,
          "gold conservation mismatch after 32-thread race");
      return 6;
    } finally {
      pool.shutdownNow();
      restoreProperty(VAULT_FLAG, prevFlag);
      cleanupDir(dir);
    }
  }

  private static void runRestoreWorker(
      Database db,
      long vaultTicket,
      int workerId,
      CountDownLatch ready,
      CountDownLatch start,
      AtomicInteger restoredCount,
      AtomicInteger uniqueErrors,
      AtomicInteger unexpectedErrors) {
    ready.countDown();
    try {
      start.await();
      new MerchantRecoveryVault(db).restore(OWNER, vaultTicket);
      restoredCount.incrementAndGet();
    } catch (IllegalArgumentException rejected) {
      // 另一线程已成功兑现同一票据，业务层拒绝属预期行为。
    } catch (SQLException sqlEx) {
      String msg = sqlEx.getMessage() == null ? "" : sqlEx.getMessage();
      if (msg.contains("SQLITE_CONSTRAINT_UNIQUE") || msg.contains("SQLITE_CONSTRAINT_PRIMARYKEY")) {
        uniqueErrors.incrementAndGet();
      } else {
        unexpectedErrors.incrementAndGet();
      }
    } catch (Exception other) {
      unexpectedErrors.incrementAndGet();
    }
  }

  private static void assertRestoreHitsUniqueConstraint(Database db, long ticket) throws Exception {
    try {
      new BuyBackService(db).restore(OWNER, VENDOR, ticket);
    } catch (SQLException expected) {
      String msg = expected.getMessage() == null ? "" : expected.getMessage();
      require(msg.contains("SQLITE_CONSTRAINT_UNIQUE") || msg.contains("SQLITE_CONSTRAINT_PRIMARYKEY"),
          "expected SQLITE_CONSTRAINT_UNIQUE/PRIMARYKEY, got: " + msg);
      return;
    }
    throw new AssertionError("Expected unwired vault restore to fail with SQLITE_CONSTRAINT_UNIQUE");
  }

  private static void assertEnchantAndSocketPreserved(
      Database db, long owner, long instanceId, String enchantId, String jewelId) throws SQLException {
    require(scalar(db,
        "SELECT COUNT(*) FROM character_item_enchants WHERE character_id=? AND inventory_id=? AND enchant_id=?",
        owner, instanceId, enchantId) == 1L, "enchant not preserved: " + enchantId);
    require(scalar(db,
        "SELECT COUNT(*) FROM p12_item_jewel_sockets WHERE character_id=? AND item_row_id=? AND primary_jewel_id=?",
        owner, instanceId, jewelId) == 1L, "jewel socket not preserved: " + jewelId);
  }

  private static void runGuardCleanup(Database db, long owner, long instanceId) throws SQLException {
    try (Connection conn = db.open(); Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      L080SellAuxCleanupGuard.cleanupExtendedAuxRowsInTx(conn, owner, instanceId);
      tx.execute("COMMIT");
    }
  }

  private static long countOrphans(Database db, long instanceId) throws SQLException {
    try (Connection conn = db.open()) {
      return L080SellAuxCleanupGuard.countOrphanAuxRows(conn, instanceId);
    }
  }

  private static Database openFixtureDb(Path dir) throws Exception {
    Database db = new Database(dir.resolve("l080-race.db").toString(), SoloBalance.from(new Properties()));
    db.applySchema();
    P12ContentCatalogDao.applyContentSchema(db);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      new P12WaveStateDao(db).ensureSchema(conn);
      st.execute("BEGIN IMMEDIATE");
      setupCoreFixtureTables(st);
      setupExtendedAuxTables(st);
      st.execute("COMMIT");
    }
    InventoryItemBusiness.bind(db, new EquipmentDao(db, dir.toString()));
    return db;
  }

  private static void setupCoreFixtureTables(Statement st) throws SQLException {
    st.execute("INSERT INTO account(id,login,password_hash) VALUES (101,'l080-alice','')");
    st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia)"
        + " VALUES (1,101,0,'L080Alice',1,75," + START_GOLD + ",0)");
    st.execute("CREATE TABLE IF NOT EXISTS character_inventory ("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
        + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
        + " item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
        + " item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL,"
        + " grade TEXT NOT NULL DEFAULT 'RARE', durability REAL NOT NULL DEFAULT 100.0,"
        + " stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0,"
        + " enhance_level INTEGER NOT NULL DEFAULT 0, created_at TEXT DEFAULT '2026-01-01',"
        + " option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
    st.execute("CREATE TABLE IF NOT EXISTS character_equipment ("
        + "character_id INTEGER NOT NULL, slot TEXT NOT NULL, instance_id INTEGER NOT NULL,"
        + " PRIMARY KEY(character_id, slot))");
    st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status ("
        + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL,"
        + " value REAL NOT NULL, source TEXT NOT NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INTEGER)");
    st.execute("INSERT INTO ClassInfo(row_id,Id,ClassType) VALUES (1,'Warrior',1)");
    st.execute("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY, Id TEXT, IsCanonical INTEGER)");
    st.execute("INSERT INTO ShopInfo(row_id,Id,IsCanonical) VALUES (1,'Shop_Gilbert',1)");
    st.execute("CREATE TABLE IF NOT EXISTS FixedNpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Shop_table TEXT, Shop_row_id INTEGER)");
    st.execute("INSERT INTO FixedNpcInfo(row_id,Id,Shop_table,Shop_row_id) VALUES (1,'Gilbert','ShopInfo',1)");
    st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL DEFAULT 0)");
    st.execute("CREATE TABLE IF NOT EXISTS equipment_level_status("
        + "level INTEGER NOT NULL, status_key TEXT NOT NULL, factor REAL NOT NULL,"
        + " source TEXT NOT NULL, PRIMARY KEY(level, status_key))");
    st.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER PRIMARY KEY, attack_power REAL)");
    st.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT,"
        + " SellPrice INTEGER, PriceCategory TEXT, Grade TEXT, ItemLevel INTEGER, CanSellTotheShop TEXT,"
        + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, EquipInfo_MaxDurability REAL,"
        + " EquipInfo_EquipPart TEXT DEFAULT 'MAIN_WEAPON', src_file TEXT DEFAULT 'Item.xml',"
        + " EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)");
    st.execute("INSERT INTO ItemInfo(row_id,Id,InventoryTab,SellPrice,PriceCategory,Grade,ItemLevel,"
        + "CanSellTotheShop,MaxStackCount,MaxPossessionLimit,EquipInfo_MaxDurability) VALUES"
        + " (1,'L080_Sword','EQUIPMENT_TAB'," + SWORD_PRICE + ",'WEAPON','RARE',75,'true',1,0,100.0),"
        + " (2,'L080_Potion','CONSUME_TAB',100,'CONSUME','LOW',1,'true',99,0,0.0)");
    st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER PRIMARY KEY, code TEXT, scope TEXT)");
    st.execute("INSERT INTO inventory_tab_map VALUES (0,'EQUIPMENT_TAB','ROLE'),(1,'CONSUME_TAB','ROLE')");
    st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
    st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    st.execute("INSERT INTO InventoryExtendLevelInfo VALUES (1,64,0,'GeneralInfo_CN.xml')");
    st.execute("CREATE TABLE IF NOT EXISTS economy_enhance_pity(instance_id INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL, level INTEGER NOT NULL, misses INTEGER NOT NULL)");
  }

  private static void setupExtendedAuxTables(Statement st) throws SQLException {
    st.execute("CREATE TABLE IF NOT EXISTS character_item_enchants ("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, inventory_id INTEGER NOT NULL,"
        + " slot_index INTEGER NOT NULL, enchant_id TEXT NOT NULL, scroll_item_id TEXT NOT NULL,"
        + " grade TEXT NOT NULL DEFAULT '', stat_key TEXT NOT NULL DEFAULT '',"
        + " increase_type TEXT NOT NULL DEFAULT 'PLUS', stat_value REAL NOT NULL DEFAULT 0.0,"
        + " relative_rate REAL NOT NULL DEFAULT 0.0, market_product_id INTEGER NOT NULL DEFAULT 0,"
        + " applied_at INTEGER NOT NULL, UNIQUE(inventory_id, slot_index))");
    st.execute("CREATE TABLE IF NOT EXISTS p12_item_jewel_sockets ("
        + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, socket_count INTEGER NOT NULL DEFAULT 0,"
        + " primary_socket_shape_id TEXT NOT NULL DEFAULT '', secondary_socket_shape_id TEXT NOT NULL DEFAULT '',"
        + " primary_jewel_id TEXT NOT NULL DEFAULT '', secondary_jewel_id TEXT NOT NULL DEFAULT '',"
        + " updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, item_row_id))");
    st.execute("CREATE TABLE IF NOT EXISTS p12_item_star_engrave ("
        + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, star_level INTEGER NOT NULL DEFAULT 0,"
        + " updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, item_row_id))");
    st.execute("CREATE TABLE IF NOT EXISTS p12_item_star_engrave_pieces ("
        + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, piece_slot INTEGER NOT NULL,"
        + " active INTEGER NOT NULL DEFAULT 0, attempt_count INTEGER NOT NULL DEFAULT 0,"
        + " updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, item_row_id, piece_slot))");
    st.execute("CREATE TABLE IF NOT EXISTS p12_base_status_state ("
        + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, base_status_id TEXT NOT NULL,"
        + " current_value REAL NOT NULL DEFAULT 0, increase_steps INTEGER NOT NULL DEFAULT 0,"
        + " override_count INTEGER NOT NULL DEFAULT 0, block_expiration_ms INTEGER NOT NULL DEFAULT 0,"
        + " updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, instance_id))");
    st.execute("CREATE TABLE IF NOT EXISTS p12_dice_reforge_state ("
        + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, option_slot INTEGER NOT NULL,"
        + " event_option_id TEXT NOT NULL, reforge_count INTEGER NOT NULL DEFAULT 1,"
        + " updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, instance_id, option_slot))");
  }

  private static long insertEquip(Database db, long id, int slot, long serialLow) throws SQLException {
    exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,created_at,tab)"
        + " VALUES (?,?,?,?,?,1,'L080_Sword',1,'RARE',100.0,1,0,10,'2026-01-01',0)",
        id, OWNER, slot, slot, serialLow);
    return id;
  }

  private static long insertStackPotion(Database db, long id, int slot, long serialLow, int count)
      throws SQLException {
    exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,created_at,tab)"
        + " VALUES (?,?,?,?,?,1,'L080_Potion',2,'LOW',0.0,?,0,0,'2026-01-01',1)",
        id, OWNER, (1 << 16) | slot, slot, serialLow, count);
    return id;
  }

  private static void seedEnchantAndSocket(
      Database db, long owner, long instanceId, String enchantId, String jewelId) throws SQLException {
    exec(db, "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
        + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,market_product_id,applied_at)"
        + " VALUES (?,?,0,?,'SCROLL_L080','RARE','ATK','PLUS',55.0,0.0,0,1700000)",
        owner, instanceId, enchantId);
    exec(db, "INSERT INTO p12_item_jewel_sockets(character_id,item_row_id,socket_count,"
        + "primary_socket_shape_id,secondary_socket_shape_id,primary_jewel_id,secondary_jewel_id,updated_at)"
        + " VALUES (?,?,1,'CIRCLE','',?,'',1700000)", owner, instanceId, jewelId);
  }

  private static void seedAllSixAuxTables(Database db, long owner, long instanceId) throws SQLException {
    seedEnchantAndSocket(db, owner, instanceId, "ENC_CLASSIC", "JEWEL_CLASSIC");
    exec(db, "INSERT INTO p12_item_star_engrave VALUES (?,?,2,1700000)", owner, instanceId);
    exec(db, "INSERT INTO p12_item_star_engrave_pieces VALUES (?,?,0,1,1,1700000)", owner, instanceId);
    exec(db, "INSERT INTO p12_base_status_state VALUES (?,?, 'BS_ATK', 99.0, 1, 0, 0, 1700000)",
        owner, instanceId);
    exec(db, "INSERT INTO p12_dice_reforge_state VALUES (?,?,0,'DICE_ATK',1,1700000)", owner, instanceId);
  }

  private static long latestBuyBackTicket(Database db, long owner, String vendor) throws SQLException {
    return scalar(db, "SELECT MAX(id) FROM track2_merchant_sale WHERE owner=? AND vendor=?", owner, vendor);
  }

  private static long vaultTicketByInstance(Database db, long instanceId) throws SQLException {
    return scalar(db, "SELECT ticket FROM p14_salvage_recovery WHERE id=?", instanceId);
  }

  private static void exec(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static long scalar(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "empty scalar query: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private static void restoreProperty(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }

  private static void cleanupDir(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.list(dir)) {
      for (Path p : stream.toList()) {
        Files.deleteIfExists(p);
      }
    }
    Files.deleteIfExists(dir);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
