/* 【模块职责】回归验证面对面交易槽位规划按角色真实分栏扩容容量分配槽位。
 * 【上下游】直接驱动 P12StockSaveBridge.commitBilateralTradeAtomic 与 SQLite 隔离测试库。
 * 【线程模型与不变量】单线程隔离库；校验扩容槽位落点、满容原子拒绝、UID 守恒及旧库 32 格回退。
 * 【修改指南】配合 server-source/build.py 与 P12DeepeningRegression 运行验证。
 */
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.TradeJournal;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12StockSaveBridge.Outcome;
import org.jfzr.util.SlotKey;

public final class L145StockTradeExpandedBagTest {
  private static final int SENDER_ID = 10;
  private static final int RECIPIENT_ID = 20;

  private L145StockTradeExpandedBagTest() {}

  public static void main(String[] args) throws Exception {
    verifyExpandedTabAcceptsSlot32And33();
    verifyExpandedTabFullAt48RejectsAtomically();
    verifyDefault32CapWhenNoExpansionTable();
    verifyMinimalTabMapWithoutScopeFallsBackTo32InTrade();
    verifyAllocateFreeSlotFallsBackTo32WhenTabMapMissingScope();
    System.out.println("L145StockTradeExpandedBagTest PASS");
  }

  private static void verifyExpandedTabAcceptsSlot32And33() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l145-expanded-ok-");
    Path dbPath = tempDir.resolve("expanded_ok.db");
    Database db = new Database(dbPath.toString());
    try {
      seedBaseSchema(db, true);
      seedExpansionConfig(db, RECIPIENT_ID, 1001);
      seedRecipientSlots(db, RECIPIENT_ID, 0, 32);
      seedItem(db, SENDER_ID, 0, 0, 5001L, "Sword_Trade_1");
      seedItem(db, SENDER_ID, 0, 1, 5002L, "Sword_Trade_2");

      P12WaveStateDao stateDao = new P12WaveStateDao(db);
      Set<Long> offered = new LinkedHashSet<>(List.of(5001L, 5002L));
      Outcome outcome = commitOneWayTrade(stateDao, "trade-l145-expand-ok", offered);
      check(outcome == Outcome.COMMITTED, "扩容至 48 格且 0~31 满包时面对面交易应成功提交");

      int[] slot1 = queryItemOwnerAndSlot(db, 5001L);
      int[] slot2 = queryItemOwnerAndSlot(db, 5002L);
      check(slot1[0] == RECIPIENT_ID && slot1[1] == 32 && slot1[2] == SlotKey.of(32),
          "第 1 件物品应落入接收方 32 号槽位");
      check(slot2[0] == RECIPIENT_ID && slot2[1] == 33 && slot2[2] == SlotKey.of(33),
          "第 2 件物品应落入接收方 33 号槽位");
      check(countCharacterItems(db, SENDER_ID) == 0, "发起方转出后剩余物品数应为 0");
      check(countCharacterItems(db, RECIPIENT_ID) == 34, "接收方接收后物品总数应为 34");
    } finally {
      cleanup(db, dbPath, tempDir);
    }
  }

  private static void verifyExpandedTabFullAt48RejectsAtomically() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l145-expanded-full-");
    Path dbPath = tempDir.resolve("expanded_full.db");
    Database db = new Database(dbPath.toString());
    try {
      seedBaseSchema(db, true);
      seedExpansionConfig(db, RECIPIENT_ID, 1001);
      seedRecipientSlots(db, RECIPIENT_ID, 0, 48);
      seedItem(db, SENDER_ID, 0, 0, 6001L, "Sword_Trade_Full");

      P12WaveStateDao stateDao = new P12WaveStateDao(db);
      Outcome outcome = commitOneWayTrade(stateDao, "trade-l145-expand-full", Set.of(6001L));
      check(outcome == Outcome.REJECTED, "扩容 48 格全部占满时面对面交易应原子拒绝");

      int[] ownerSlot = queryItemOwnerAndSlot(db, 6001L);
      check(ownerSlot[0] == SENDER_ID && ownerSlot[1] == 0,
          "拒绝回滚后物品应保持归属发起方原 0 号槽位");
      check(countCharacterItems(db, SENDER_ID) == 1, "拒绝回滚后发起方物品总数不变");
      check(countCharacterItems(db, RECIPIENT_ID) == 48, "拒绝回滚后接收方物品总数保持 48");
    } finally {
      cleanup(db, dbPath, tempDir);
    }
  }

  private static void verifyDefault32CapWhenNoExpansionTable() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l145-default32-");
    Path dbPath = tempDir.resolve("default32.db");
    Database db = new Database(dbPath.toString());
    try {
      seedBaseSchema(db, false);
      seedRecipientSlots(db, RECIPIENT_ID, 0, 32);
      seedItem(db, SENDER_ID, 0, 0, 7001L, "Sword_Trade_Default32");

      P12WaveStateDao stateDao = new P12WaveStateDao(db);
      Outcome outcome = commitOneWayTrade(stateDao, "trade-l145-default32", Set.of(7001L));
      check(outcome == Outcome.REJECTED, "无扩容表且 0~31 满包时应按默认 32 格上限拒绝");

      int[] ownerSlot = queryItemOwnerAndSlot(db, 7001L);
      check(ownerSlot[0] == SENDER_ID && ownerSlot[1] == 0,
          "默认 32 格拒绝后物品应保持归属发起方原槽位");
    } finally {
      cleanup(db, dbPath, tempDir);
    }
  }

  private static void verifyMinimalTabMapWithoutScopeFallsBackTo32InTrade() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l145-minimal-tabmap-trade-");
    Path dbPath = tempDir.resolve("minimal_tabmap_trade.db");
    Database db = new Database(dbPath.toString());
    try {
      seedBaseSchema(db, false);
      try (Connection connection = db.open();
          Statement statement = connection.createStatement()) {
        statement.execute("CREATE TABLE inventory_tab_map (code TEXT, tab_value INTEGER)");
        statement.execute("INSERT INTO inventory_tab_map VALUES ('EQUIPMENT_TAB', 0)");
      }
      seedRecipientSlots(db, RECIPIENT_ID, 0, 31);
      seedItem(db, SENDER_ID, 0, 0, 8001L, "Sword_Trade_Minimal_Ok");

      P12WaveStateDao stateDao = new P12WaveStateDao(db);
      Outcome okOutcome =
          commitOneWayTrade(stateDao, "trade-l145-minimal-tabmap-ok", Set.of(8001L));
      check(okOutcome == Outcome.COMMITTED,
          "无 scope 列的精简 inventory_tab_map 下未满 32 格应按默认 32 格成功成交");

      int[] okSlot = queryItemOwnerAndSlot(db, 8001L);
      check(okSlot[0] == RECIPIENT_ID && okSlot[1] == 31 && okSlot[2] == SlotKey.of(31),
          "成交物品应落入接收方 31 号槽位");
      check(countCharacterItems(db, SENDER_ID) == 0, "成交后发起方物品数应为 0");
      check(countCharacterItems(db, RECIPIENT_ID) == 32, "成交后接收方物品总数应为 32");

      seedItem(db, SENDER_ID, 0, 0, 8002L, "Sword_Trade_Minimal_Full");
      Outcome fullOutcome =
          commitOneWayTrade(stateDao, "trade-l145-minimal-tabmap-full", Set.of(8002L));
      check(fullOutcome == Outcome.REJECTED,
          "无 scope 列的精简 inventory_tab_map 下 0~31 满包应原子拒绝");

      int[] fullSlot = queryItemOwnerAndSlot(db, 8002L);
      check(fullSlot[0] == SENDER_ID && fullSlot[1] == 0,
          "满包拒绝后物品应保持归属发起方原 0 号槽位");
      check(countCharacterItems(db, SENDER_ID) == 1, "满包拒绝后发起方物品总数保持 1");
      check(countCharacterItems(db, RECIPIENT_ID) == 32, "满包拒绝后接收方物品总数保持 32");
    } finally {
      cleanup(db, dbPath, tempDir);
    }
  }

  private static void verifyAllocateFreeSlotFallsBackTo32WhenTabMapMissingScope()
      throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l145-minimal-tabmap-slot-");
    Path dbPath = tempDir.resolve("minimal_tabmap_slot.db");
    Database db = new Database(dbPath.toString());
    try {
      seedBaseSchema(db, false);
      try (Connection connection = db.open();
          Statement statement = connection.createStatement()) {
        statement.execute("CREATE TABLE inventory_tab_map (code TEXT, tab_value INTEGER)");
        statement.execute("INSERT INTO inventory_tab_map VALUES ('EQUIPMENT_TAB', 0)");
        statement.execute(
            "CREATE TABLE InventoryExtendLevelInfo "
                + "(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
        statement.execute(
            "INSERT INTO InventoryExtendLevelInfo VALUES "
                + "(1, 32, 0, 'GeneralInfo_CN.xml'), (1001, 48, 1, 'GeneralInfo_CN.xml')");
        statement.execute(
            "CREATE TABLE character_inventory_expansion "
                + "(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
        statement.execute(
            "INSERT INTO character_inventory_expansion (character_id, paid_expand_level) "
                + "VALUES (" + RECIPIENT_ID + ", 1001)");
      }
      seedRecipientSlots(db, RECIPIENT_ID, 0, 31);

      try (Connection connection = db.open()) {
        int slot = TradeModels.allocateFreeSlot(connection, RECIPIENT_ID, 0, -1);
        check(slot == 31, "无 scope 列时 allocateFreeSlot 应安全回退 32 格上限并分配 31 号槽位");
      }

      seedItem(db, RECIPIENT_ID, 0, 31, 9031L, "Filler_31");
      try (Connection connection = db.open()) {
        boolean threwFull = false;
        try {
          TradeModels.allocateFreeSlot(connection, RECIPIENT_ID, 0, -1);
        } catch (RewardInventory.Full expected) {
          threwFull = true;
        }
        check(threwFull, "无 scope 列且 0~31 满包时 allocateFreeSlot 应抛 RewardInventory.Full 而非 SQLITE_ERROR");
      }
    } finally {
      cleanup(db, dbPath, tempDir);
    }
  }

  private static Outcome commitOneWayTrade(
      P12WaveStateDao stateDao, String tradeId, Set<Long> itemsA) throws Exception {
    String itemsACsv = TradeJournal.ids(itemsA);
    stateDao.upsertTradeEscrow(
        tradeId, SENDER_ID, RECIPIENT_ID, 0L, 0L, 0L, 0L, itemsACsv, "", "LOCKED");
    P12SocialService.TradeEscrowState beforeCommit =
        new P12SocialService.TradeEscrowState(
            tradeId, SENDER_ID, RECIPIENT_ID, "Recipient", 0L, 0L, 0L, 0L,
            itemsA, Set.of(), "LOCKED");
    P12SocialService.TradeEscrowState afterCommit =
        new P12SocialService.TradeEscrowState(
            tradeId, SENDER_ID, RECIPIENT_ID, "Recipient", 0L, 0L, 0L, 0L,
            Set.of(), itemsA, "COMMITTED");
    return P12StockSaveBridge.commitBilateralTradeAtomic(
        stateDao, beforeCommit, afterCommit, "", itemsACsv);
  }

  private static void seedBaseSchema(Database db, boolean withExpansionTables) throws Exception {
    try (Connection connection = db.open();
        Statement statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER, "
              + "slot_index INTEGER, name TEXT, level INTEGER DEFAULT 1, "
              + "gold INTEGER DEFAULT 0, dia INTEGER DEFAULT 0, "
              + "updated_at TEXT DEFAULT (datetime('now')))");
      statement.execute(
          "CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, "
              + "character_id INTEGER, tab INTEGER NOT NULL DEFAULT 0, slot_key INTEGER, "
              + "slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, "
              + "item_id TEXT, item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'NORMAL', "
              + "durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, "
              + "equipped INTEGER DEFAULT 0, enhance_level INTEGER DEFAULT 0)");
      statement.execute(
          "INSERT INTO game_character (id, account_id, slot_index, name, level, gold, dia) "
              + "VALUES (10, 1, 0, 'Sender', 20, 1000, 0), (20, 2, 0, 'Recipient', 20, 1000, 0)");
      if (withExpansionTables) {
        statement.execute(
            "CREATE TABLE inventory_tab_map (code TEXT, tab_value INTEGER, scope TEXT)");
        statement.execute(
            "CREATE TABLE InventoryExtendLevelInfo "
                + "(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
        statement.execute(
            "CREATE TABLE character_inventory_expansion "
                + "(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
      }
    }
  }

  private static void seedExpansionConfig(Database db, int characterId, int paidExpandLevel)
      throws Exception {
    try (Connection connection = db.open();
        Statement statement = connection.createStatement()) {
      statement.execute("INSERT INTO inventory_tab_map VALUES ('EQUIPMENT_TAB', 0, 'ROLE')");
      statement.execute(
          "INSERT INTO InventoryExtendLevelInfo VALUES "
              + "(1, 32, 0, 'GeneralInfo_CN.xml'), "
              + "(1001, 48, 1, 'GeneralInfo_CN.xml')");
      statement.execute(
          "INSERT INTO character_inventory_expansion (character_id, paid_expand_level) "
              + "VALUES (" + characterId + ", " + paidExpandLevel + ")");
    }
  }

  private static void seedRecipientSlots(Database db, int characterId, int tab, int count)
      throws Exception {
    for (int slot = 0; slot < count; slot++) {
      seedItem(db, characterId, tab, slot, 2000L + slot, "Filler_" + slot);
    }
  }

  private static void seedItem(
      Database db, int characterId, int tab, int slot, long serial, String itemId)
      throws Exception {
    String sql =
        "INSERT INTO character_inventory "
            + "(character_id, tab, slot_key, slot_index, item_serial, item_serial_hi, item_id) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?)";
    try (Connection connection = db.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setInt(2, tab);
      statement.setInt(3, SlotKey.of(slot));
      statement.setInt(4, slot);
      statement.setLong(5, serial & 0xFFFFFFFFL);
      statement.setLong(6, (serial >>> 32) & 0xFFFFFFFFL);
      statement.setString(7, itemId);
      statement.executeUpdate();
    }
  }

  private static int[] queryItemOwnerAndSlot(Database db, long serial) throws Exception {
    String sql =
        "SELECT character_id, slot_index, slot_key FROM character_inventory "
            + "WHERE item_serial = ? AND COALESCE(item_serial_hi, 0) = ?";
    try (Connection connection = db.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, serial & 0xFFFFFFFFL);
      statement.setLong(2, (serial >>> 32) & 0xFFFFFFFFL);
      try (ResultSet rows = statement.executeQuery()) {
        check(rows.next(), "未找到目标物品 UID=" + serial);
        return new int[] {rows.getInt(1), rows.getInt(2), rows.getInt(3)};
      }
    }
  }

  private static int countCharacterItems(Database db, int characterId) throws Exception {
    String sql = "SELECT COUNT(*) FROM character_inventory WHERE character_id = ?";
    try (Connection connection = db.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        check(rows.next(), "无法统计角色物品数量");
        return rows.getInt(1);
      }
    }
  }

  private static void cleanup(Database db, Path dbPath, Path tempDir) throws Exception {
    db.close();
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
    Files.deleteIfExists(tempDir);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
