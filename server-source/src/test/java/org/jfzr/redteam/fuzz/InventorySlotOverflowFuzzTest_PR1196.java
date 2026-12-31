/* 【模块职责】隔离 SQLite 实弹验证 L062_TradeSlotCapacityGuard 的 24 格与 64 格双边界及多件连续分配。
 * 【上游入口与下游输出】独立 main 入口构建临时 SQLite 库，调用 L062_TradeSlotCapacityGuard 并核对 InventoryCapacityDao 与库存零污染。
 * 【线程模型与不变量】每次运行使用独立临时目录，禁用单机自动扩容干扰；拒绝路径下角色背包行零变更、资产 100% 守恒。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更容量解析或页签校验时，同步核对 24 格满容拒绝、64 格突破 32 格与连续同页签分配。
 */
package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.redteam.guards.L062_TradeSlotCapacityGuard;

public final class InventorySlotOverflowFuzzTest_PR1196 {
  private static final long CHAR_24_SLOT = 1001L;
  private static final long CHAR_64_SLOT = 1002L;
  private static final int ROLE_TAB_EQUIP = 1;
  private static final int ACCOUNT_TAB_CASH = 4;
  private static final int PENDING_TAB = 9;

  private InventorySlotOverflowFuzzTest_PR1196() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l062-trade-slot-cap-");
    Path dbFile = tmpDir.resolve("l062-slot-overflow.sqlite");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "false");
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(props))) {
      seedDatabase(db);
      verify24SlotBoundaryAndAssetConservation(db);
      verify64SlotExpandedBoundaryAndMultiItemPlanning(db);
      verify24SlotMultiItemSameTabBoundary(db);
      verifyTabAndArgumentValidation(db);
      verifyNonRoleAccountTabCapacity(db);
      System.out.println("PASS L062_TradeSlotCapacityGuard 24/64 双边界与多件连续规划测试");
    } finally {
      Files.deleteIfExists(tmpDir.resolve("l062-slot-overflow.sqlite-wal"));
      Files.deleteIfExists(tmpDir.resolve("l062-slot-overflow.sqlite-shm"));
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(tmpDir);
    }
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS character_inventory(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              character_id INTEGER NOT NULL,
              slot_key INTEGER NOT NULL DEFAULT 0,
              slot_index INTEGER NOT NULL DEFAULT 0,
              tab INTEGER NOT NULL DEFAULT 0,
              item_row_id INTEGER NOT NULL DEFAULT 1,
              item_id TEXT NOT NULL,
              stack_count INTEGER NOT NULL DEFAULT 1,
              equipped INTEGER NOT NULL DEFAULT 0
          )
          """);
      st.execute(
          "CREATE TABLE inventory_tab_map("
              + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo("
              + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");

      st.execute("INSERT INTO account(id, login, password_hash) VALUES(1, 'l062_tester', '')");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold) VALUES"
              + "(" + CHAR_24_SLOT + ", 1, 0, 'Base24Role', 1, 5, 1000),"
              + "(" + CHAR_64_SLOT + ", 1, 1, 'Expanded64Role', 1, 5, 1000)");
      st.execute(
          "INSERT INTO character_inventory_expansion(character_id, paid_expand_level) "
              + "VALUES(" + CHAR_64_SLOT + ", 1002)");
      st.execute(
          "INSERT INTO inventory_tab_map(tab_value, scope, code) VALUES"
              + "(" + ROLE_TAB_EQUIP + ", 'ROLE', 'EQUIP_TAB'),"
              + "(" + ACCOUNT_TAB_CASH + ", 'ACCOUNT', 'CASH_TAB'),"
              + "(" + PENDING_TAB + ", 'ROLE', 'PENDING')");
      st.execute(
          "INSERT INTO InventoryExtendLevelInfo(ExpandLevel, SlotSize, CashInventoryNumber, src_file) VALUES"
              + "(1, 24, 0, 'GeneralInfo_CN.xml'),"
              + "(1001, 56, 1, 'GeneralInfo_CN.xml'),"
              + "(1002, 64, 2, 'GeneralInfo_CN.xml')");
    }
  }

  private static void verify24SlotBoundaryAndAssetConservation(Database db) throws Exception {
    try (Connection conn = db.open()) {
      int actualCap = InventoryCapacityDao.capacity(conn, CHAR_24_SLOT, ROLE_TAB_EQUIP);
      require(actualCap == 24, "24 格角色真实容量应为 24，实际为 " + actualCap);

      populateOccupiedSlots(conn, CHAR_24_SLOT, ROLE_TAB_EQUIP, 0, 23);
      Set<Integer> used23 = loadUsedSlots(conn, CHAR_24_SLOT, ROLE_TAB_EQUIP);
      int lastSlot =
          L062_TradeSlotCapacityGuard.nextUnusedSlotWithinUnlockedCapacity(
              conn, CHAR_24_SLOT, ROLE_TAB_EQUIP, used23);
      require(lastSlot == 23, "0..22 已占时应分配最后一个已解锁槽位 23，实际为 " + lastSlot);

      populateOccupiedSlots(conn, CHAR_24_SLOT, ROLE_TAB_EQUIP, 23, 24);
      List<String> snapshotBefore = snapshotInventory(conn, CHAR_24_SLOT, ROLE_TAB_EQUIP);
      Set<Integer> used24 = loadUsedSlots(conn, CHAR_24_SLOT, ROLE_TAB_EQUIP);
      int overflowSlot =
          L062_TradeSlotCapacityGuard.nextUnusedSlotWithinUnlockedCapacity(
              conn, CHAR_24_SLOT, ROLE_TAB_EQUIP, used24);
      require(overflowSlot == -1, "24 格角色 0..23 已满时必须返回 -1（拒绝分配锁定槽位 24），实际为 " + overflowSlot);

      List<String> snapshotAfter = snapshotInventory(conn, CHAR_24_SLOT, ROLE_TAB_EQUIP);
      require(snapshotBefore.equals(snapshotAfter), "拒绝写入锁定槽位 24 后背包资产必须 100% 守恒");
      require(snapshotAfter.size() == 24, "24 格角色背包行数应保持 24，实际为 " + snapshotAfter.size());
    }
  }

  private static void verify64SlotExpandedBoundaryAndMultiItemPlanning(Database db) throws Exception {
    try (Connection conn = db.open()) {
      int actualCap = InventoryCapacityDao.capacity(conn, CHAR_64_SLOT, ROLE_TAB_EQUIP);
      require(actualCap == 64, "64 格扩容角色真实容量应为 64，实际为 " + actualCap);

      populateOccupiedSlots(conn, CHAR_64_SLOT, ROLE_TAB_EQUIP, 0, 32);
      Set<Integer> used = loadUsedSlots(conn, CHAR_64_SLOT, ROLE_TAB_EQUIP);
      int slot32 =
          L062_TradeSlotCapacityGuard.nextUnusedSlotWithinUnlockedCapacity(
              conn, CHAR_64_SLOT, ROLE_TAB_EQUIP, used);
      require(slot32 == 32, "64 格角色 0..31 已满且 32 空闲时必须成功分配 slot=32，实际为 " + slot32);

      // 模拟同一交易连续接收 32 件同页签物品，used 随每件物品动态追加，覆盖 32..63。
      for (int expected = 32; expected < 64; expected++) {
        int planned =
            L062_TradeSlotCapacityGuard.nextUnusedSlotWithinUnlockedCapacity(
                conn, CHAR_64_SLOT, ROLE_TAB_EQUIP, used);
        require(planned == expected, "连续规划第 " + expected + " 格失败，实际返回 " + planned);
        used.add(planned);
      }
      int beyond64 =
          L062_TradeSlotCapacityGuard.nextUnusedSlotWithinUnlockedCapacity(
              conn, CHAR_64_SLOT, ROLE_TAB_EQUIP, used);
      require(beyond64 == -1, "64 格角色 0..63 全满后必须返回 -1，实际为 " + beyond64);
    }
  }

  private static void verify24SlotMultiItemSameTabBoundary(Database db) throws Exception {
    try (Connection conn = db.open()) {
      Set<Integer> used = new HashSet<>();
      for (int i = 0; i < 22; i++) {
        used.add(i);
      }
      int first =
          L062_TradeSlotCapacityGuard.nextUnusedSlotWithinUnlockedCapacity(
              conn, CHAR_24_SLOT, ROLE_TAB_EQUIP, used);
      require(first == 22, "24 格角色第 1 件同页签物品应分配 22，实际为 " + first);
      used.add(first);

      int second =
          L062_TradeSlotCapacityGuard.nextUnusedSlotWithinUnlockedCapacity(
              conn, CHAR_24_SLOT, ROLE_TAB_EQUIP, used);
      require(second == 23, "24 格角色第 2 件同页签物品应分配 23，实际为 " + second);
      used.add(second);

      int third =
          L062_TradeSlotCapacityGuard.nextUnusedSlotWithinUnlockedCapacity(
              conn, CHAR_24_SLOT, ROLE_TAB_EQUIP, used);
      require(third == -1, "24 格角色连续分配满 24 格后第 3 件必须返回 -1，实际为 " + third);
    }
  }

  private static void verifyTabAndArgumentValidation(Database db) throws Exception {
    try (Connection conn = db.open()) {
      Set<Integer> empty = Set.of();
      expectIllegalArgument(
          () -> L062_TradeSlotCapacityGuard.nextUnusedSlotWithinUnlockedCapacity(
              conn, CHAR_24_SLOT, 999, empty),
          "未知页签 999 必须被拒绝");
      expectIllegalArgument(
          () -> L062_TradeSlotCapacityGuard.nextUnusedSlotWithinUnlockedCapacity(
              conn, CHAR_24_SLOT, PENDING_TAB, empty),
          "PENDING 页签必须被拒绝");
      expectIllegalArgument(
          () -> L062_TradeSlotCapacityGuard.nextUnusedSlotWithinUnlockedCapacity(
              conn, CHAR_24_SLOT, -1, empty),
          "负数页签必须被拒绝");
      expectIllegalArgument(
          () -> L062_TradeSlotCapacityGuard.nextUnusedSlotWithinUnlockedCapacity(
              conn, 0L, ROLE_TAB_EQUIP, empty),
          "非法 recipientId=0 必须被拒绝");
      expectIllegalArgument(
          () -> L062_TradeSlotCapacityGuard.nextUnusedSlotWithinUnlockedCapacity(
              conn, CHAR_24_SLOT, ROLE_TAB_EQUIP, null),
          "null used 集合必须被拒绝");
    }
  }

  private static void verifyNonRoleAccountTabCapacity(Database db) throws Exception {
    try (Connection conn = db.open()) {
      int accountCap = FeatureConfig.INVENTORY_CAP;
      Set<Integer> used = new HashSet<>();
      for (int i = 0; i < accountCap - 1; i++) {
        used.add(i);
      }
      int lastSlot =
          L062_TradeSlotCapacityGuard.nextUnusedSlotWithinUnlockedCapacity(
              conn, CHAR_24_SLOT, ACCOUNT_TAB_CASH, used);
      require(
          lastSlot == accountCap - 1,
          "非 ROLE 页签（ACCOUNT）在占满前应返回末尾槽位 " + (accountCap - 1) + "，实际为 " + lastSlot);

      used.add(lastSlot);
      int full =
          L062_TradeSlotCapacityGuard.nextUnusedSlotWithinUnlockedCapacity(
              conn, CHAR_24_SLOT, ACCOUNT_TAB_CASH, used);
      require(full == -1, "非 ROLE 页签占满 FeatureConfig.INVENTORY_CAP 后应返回 -1，实际为 " + full);
    }
  }

  private static void populateOccupiedSlots(
      Connection conn, long characterId, int tab, int startInclusive, int endExclusive)
      throws Exception {
    String sql =
        "INSERT INTO character_inventory(character_id, slot_key, slot_index, tab, item_id) "
            + "VALUES(?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int slot = startInclusive; slot < endExclusive; slot++) {
        ps.setLong(1, characterId);
        ps.setInt(2, slot);
        ps.setInt(3, slot);
        ps.setInt(4, tab);
        ps.setString(5, "L062_Item_" + slot);
        ps.executeUpdate();
      }
    }
  }

  private static Set<Integer> loadUsedSlots(Connection conn, long characterId, int tab)
      throws Exception {
    Set<Integer> used = new HashSet<>();
    String sql =
        "SELECT slot_index FROM character_inventory "
            + "WHERE character_id = ? AND tab = ? AND equipped = 0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, tab);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          used.add(rs.getInt(1));
        }
      }
    }
    return used;
  }

  private static List<String> snapshotInventory(Connection conn, long characterId, int tab)
      throws Exception {
    List<String> rows = new ArrayList<>();
    String sql =
        "SELECT id, slot_index, item_id, stack_count FROM character_inventory "
            + "WHERE character_id = ? AND tab = ? ORDER BY slot_index, id";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, tab);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(rs.getLong(1) + ":" + rs.getInt(2) + ":" + rs.getString(3) + ":" + rs.getInt(4));
        }
      }
    }
    return rows;
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectIllegalArgument(ThrowingRunnable action, String message)
      throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("期望抛出 IllegalArgumentException：" + message);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
