// 【模块职责】对抗性模糊测试 L072 仓库实例绑定守卫与扩容金币同步触发契约。
// 【上游入口与下游输出】直接调用 L072_BankBoundGuard，在含/不含 is_bound 列的两类 SQLite 内存库中校验守卫行为。
// 【线程模型与不变量】单线程隔离内存库与固定随机种子；系统属性修改在 finally 中严格恢复，无外部副作用。
// 【安全修改指南（供人类与轻量 AI 阅读）】先运行 python3 server-source/build.py，再编译并执行本类核对全部断言。

package org.jfzr.redteam.fuzz;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Random;
import org.jfzr.economy.TradeModels;
import org.jfzr.redteam.guards.L072_BankBoundGuard;

public final class GuildWarBankFuzzTest_PR1335 {
  private static final long CHAR_ID = 7001L;
  private static final int FUZZ_ITERATIONS = 600;
  private static final long FUZZ_SEED = 0x4C303732_CAFEBABEL;

  private static final String[] BIND_TYPES = {
      "NONE",
      "BIND_ON_EQUIP",
      "BIND_ON_PICKUP",
      "CHARACTER_BOUND",
      "ACCOUNT_BOUND",
      " bind_on_equip ",
      " none ",
      "",
      null
  };

  private static final String[] INVENTORY_TABS = {
      "EQUIPMENT_TAB",
      "CONSUMABLE_TAB",
      "MATERIAL_TAB",
      "QUEST_TAB",
      "PENDING",
      " quest_tab ",
      "",
      null
  };

  private GuildWarBankFuzzTest_PR1335() {}

  public static void main(String[] args) throws Exception {
    verifyExtendedSchemaWithIsBoundColumn();
    verifyDefaultSchemaWithoutIsBoundColumn();
    verifyMissingInventoryTableFallback();
    verifyExpandGoldSyncTrigger();
    runAdversarialFuzzMatrix();
    System.out.println("GUILD_WAR_BANK_FUZZ_TEST PASS");
  }

  private static void verifyExtendedSchemaWithIsBoundColumn() throws Exception {
    try (Connection conn = openMemoryDb()) {
      createInventoryTable(conn, true);
      insertSlot(conn, CHAR_ID, 0, 0, 0, 1, 0);
      insertSlot(conn, CHAR_ID, 0, 1, 0, 0, 0);
      insertSlot(conn, CHAR_ID, 0, 2, 0, null, 0);
      insertSlot(conn, CHAR_ID, 0, 3, 1, 1, 0);
      insertSlot(conn, CHAR_ID, 0, 4, 0, 0, 10);

      int boundFlag = L072_BankBoundGuard.readInstanceBoundFlag(conn, CHAR_ID, 0, 0);
      require(boundFlag == 1, "Expected is_bound=1 for slot 0");
      expectReject(
          () -> L072_BankBoundGuard.requireSharedBankAllowed("NONE", "EQUIPMENT_TAB", boundFlag, 0),
          "Instance-bound item (is_bound=1) with NONE bindType must be rejected");
      expectReject(
          () -> L072_BankBoundGuard.requireSharedBankAllowed(
              "BIND_ON_EQUIP", "EQUIPMENT_TAB", boundFlag, 0),
          "Instance-bound BOE item (is_bound=1) must be rejected");

      int unboundFlag = L072_BankBoundGuard.readInstanceBoundFlag(conn, CHAR_ID, 0, 1);
      require(unboundFlag == 0, "Expected is_bound=0 for slot 1");
      L072_BankBoundGuard.requireSharedBankAllowed("NONE", "EQUIPMENT_TAB", unboundFlag, 0);
      L072_BankBoundGuard.requireSharedBankAllowed("BIND_ON_EQUIP", "EQUIPMENT_TAB", unboundFlag, 0);

      int nullFlag = L072_BankBoundGuard.readInstanceBoundFlag(conn, CHAR_ID, 0, 2);
      require(nullFlag == 0, "Expected NULL is_bound to coalesce to 0");

      int equippedFlag = L072_BankBoundGuard.readInstanceBoundFlag(conn, CHAR_ID, 0, 3);
      require(equippedFlag == 0, "Equipped row must not match unequipped bag slot query");

      int missingFlag = L072_BankBoundGuard.readInstanceBoundFlag(conn, CHAR_ID, 0, 99);
      require(missingFlag == 0, "Missing slot must return 0");

      verifyModifiedBoeGuard(conn, 0, 4, 10);
    }
  }

  private static void verifyDefaultSchemaWithoutIsBoundColumn() throws Exception {
    try (Connection conn = openMemoryDb()) {
      createInventoryTable(conn, false);
      insertSlotWithoutBoundCol(conn, CHAR_ID, 0, 0, 0, 12);
      insertSlotWithoutBoundCol(conn, CHAR_ID, 0, 1, 0, 0);

      int flag0 = L072_BankBoundGuard.readInstanceBoundFlag(conn, CHAR_ID, 0, 0);
      int flag1 = L072_BankBoundGuard.readInstanceBoundFlag(conn, CHAR_ID, 0, 1);
      require(flag0 == 0 && flag1 == 0, "Default schema without is_bound must safely return 0");

      L072_BankBoundGuard.requireSharedBankAllowed("NONE", "CONSUMABLE_TAB", flag1, 0);
      expectReject(
          () -> L072_BankBoundGuard.requireSharedBankAllowed("BIND_ON_PICKUP", "EQUIPMENT_TAB", flag1, 0),
          "BIND_ON_PICKUP must be rejected on default schema");
      expectReject(
          () -> L072_BankBoundGuard.requireSharedBankAllowed("NONE", "QUEST_TAB", flag1, 0),
          "QUEST_TAB must be rejected on default schema");

      verifyModifiedBoeGuard(conn, 0, 0, 12);
    }
  }

  private static void verifyModifiedBoeGuard(Connection conn, int tab, int slot, int enhanceLevel)
      throws Exception {
    String prevProp = System.getProperty(TradeModels.REJECT_MODIFIED_BOE_PROP);
    try {
      System.setProperty(TradeModels.REJECT_MODIFIED_BOE_PROP, "true");
      int flag = L072_BankBoundGuard.readInstanceBoundFlag(conn, CHAR_ID, tab, slot);
      expectReject(
          () -> L072_BankBoundGuard.requireSharedBankAllowed(
              "BIND_ON_EQUIP", "EQUIPMENT_TAB", flag, enhanceLevel),
          "Enhanced BOE must be rejected when rejectModifiedBoe=true");

      System.setProperty(TradeModels.REJECT_MODIFIED_BOE_PROP, "false");
      L072_BankBoundGuard.requireSharedBankAllowed(
          "BIND_ON_EQUIP", "EQUIPMENT_TAB", flag, enhanceLevel);
    } finally {
      restoreProperty(TradeModels.REJECT_MODIFIED_BOE_PROP, prevProp);
    }
  }

  private static void verifyMissingInventoryTableFallback() throws Exception {
    try (Connection conn = openMemoryDb()) {
      int flag = L072_BankBoundGuard.readInstanceBoundFlag(conn, CHAR_ID, 0, 0);
      require(flag == 0, "Missing character_inventory table must safely return 0");
      int invalidCoords = L072_BankBoundGuard.readInstanceBoundFlag(conn, 0L, -1, -1);
      require(invalidCoords == 0, "Invalid coordinates must safely return 0");
    }
  }

  private static void verifyExpandGoldSyncTrigger() {
    require(
        L072_BankBoundGuard.shouldPushGoldSyncAfterExpand(96, 48),
        "48 -> 96 expansion must trigger gold sync");
    require(
        L072_BankBoundGuard.shouldPushGoldSyncAfterExpand(288, 240),
        "240 -> 288 expansion must trigger gold sync");
    require(
        !L072_BankBoundGuard.shouldPushGoldSyncAfterExpand(48, 48),
        "Unchanged capacity must not trigger gold sync");
    require(
        !L072_BankBoundGuard.shouldPushGoldSyncAfterExpand(288, 288),
        "Max capacity no-op must not trigger gold sync");
    require(
        !L072_BankBoundGuard.shouldPushGoldSyncAfterExpand(48, 96),
        "Shrunk capacity must not trigger gold sync");
    require(
        !L072_BankBoundGuard.shouldPushGoldSyncAfterExpand(48, -1),
        "Negative previous capacity must not trigger gold sync");
  }

  private static void runAdversarialFuzzMatrix() throws Exception {
    Random rng = new Random(FUZZ_SEED);
    String prevProp = System.getProperty(TradeModels.REJECT_MODIFIED_BOE_PROP);
    try (Connection extConn = openMemoryDb();
        Connection defConn = openMemoryDb()) {
      createInventoryTable(extConn, true);
      createInventoryTable(defConn, false);
      for (int i = 0; i < FUZZ_ITERATIONS; i++) {
        fuzzSingleIteration(rng, extConn, defConn, i);
      }
    } finally {
      restoreProperty(TradeModels.REJECT_MODIFIED_BOE_PROP, prevProp);
    }
  }

  private static void fuzzSingleIteration(
      Random rng, Connection extConn, Connection defConn, int index) throws SQLException {
    boolean useExtended = rng.nextBoolean();
    boolean rejectModifiedBoe = rng.nextBoolean();
    System.setProperty(TradeModels.REJECT_MODIFIED_BOE_PROP, Boolean.toString(rejectModifiedBoe));

    String bindType = BIND_TYPES[rng.nextInt(BIND_TYPES.length)];
    String inventoryTab = INVENTORY_TABS[rng.nextInt(INVENTORY_TABS.length)];
    int enhanceLevel = rng.nextInt(16);
    Integer dbBoundVal = pickBoundValue(rng);

    Connection activeConn = useExtended ? extConn : defConn;
    if (useExtended) {
      insertSlot(extConn, CHAR_ID, 1, index, 0, dbBoundVal, enhanceLevel);
    } else {
      insertSlotWithoutBoundCol(defConn, CHAR_ID, 1, index, 0, enhanceLevel);
    }

    int readFlag = L072_BankBoundGuard.readInstanceBoundFlag(activeConn, CHAR_ID, 1, index);
    int expectedFlag = (useExtended && dbBoundVal != null) ? dbBoundVal : 0;
    require(readFlag == expectedFlag, "Fuzz bound flag mismatch at iter " + index);

    boolean expectedAllowed =
        oracleAllowed(bindType, inventoryTab, expectedFlag, enhanceLevel, rejectModifiedBoe);
    boolean actualAllowed =
        L072_BankBoundGuard.isSharedBankAllowed(bindType, inventoryTab, readFlag, enhanceLevel);
    require(actualAllowed == expectedAllowed, "Fuzz allow predicate mismatch at iter " + index);

    if (expectedAllowed) {
      L072_BankBoundGuard.requireSharedBankAllowed(bindType, inventoryTab, readFlag, enhanceLevel);
    } else {
      expectReject(
          () -> L072_BankBoundGuard.requireSharedBankAllowed(
              bindType, inventoryTab, readFlag, enhanceLevel),
          "Fuzz guard failed to reject forbidden item at iter " + index);
    }

    int prevCap = rng.nextInt(400) - 50;
    int newCap = rng.nextInt(400) - 50;
    boolean expectedSync = prevCap >= 0 && newCap > prevCap;
    require(
        L072_BankBoundGuard.shouldPushGoldSyncAfterExpand(newCap, prevCap) == expectedSync,
        "Fuzz expand sync mismatch at iter " + index);
  }

  private static Integer pickBoundValue(Random rng) {
    int pick = rng.nextInt(5);
    return switch (pick) {
      case 0 -> 0;
      case 1 -> 1;
      case 2 -> 2;
      case 3 -> -1;
      default -> null;
    };
  }

  private static boolean oracleAllowed(
      String bindType,
      String inventoryTab,
      int isBound,
      int enhanceLevel,
      boolean rejectModifiedBoe) {
    if (isBound != 0 || bindType == null || bindType.isBlank()) {
      return false;
    }
    if (inventoryTab == null || inventoryTab.isBlank()) {
      return false;
    }
    String normTab = inventoryTab.trim().toUpperCase(Locale.ROOT);
    if ("QUEST_TAB".equals(normTab) || "PENDING".equals(normTab)) {
      return false;
    }
    String normBind = bindType.trim().toUpperCase(Locale.ROOT);
    if ("BIND_ON_EQUIP".equals(normBind) && enhanceLevel > 0 && rejectModifiedBoe) {
      return false;
    }
    return "NONE".equals(normBind) || "BIND_ON_EQUIP".equals(normBind);
  }

  private static Connection openMemoryDb() throws SQLException {
    return DriverManager.getConnection("jdbc:sqlite::memory:");
  }

  private static void createInventoryTable(Connection conn, boolean withIsBound)
      throws SQLException {
    String boundCol = withIsBound ? ", is_bound INTEGER" : "";
    String ddl =
        "CREATE TABLE character_inventory ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
            + "character_id INTEGER NOT NULL, "
            + "tab INTEGER NOT NULL, "
            + "slot_index INTEGER NOT NULL, "
            + "equipped INTEGER NOT NULL DEFAULT 0, "
            + "enhance_level INTEGER NOT NULL DEFAULT 0"
            + boundCol
            + ")";
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(ddl);
    }
  }

  private static void insertSlot(
      Connection conn,
      long characterId,
      int tab,
      int slotIndex,
      int equipped,
      Integer isBound,
      int enhanceLevel)
      throws SQLException {
    String sql =
        "INSERT INTO character_inventory(character_id,tab,slot_index,equipped,is_bound,enhance_level)"
            + " VALUES(?,?,?,?,?,?)";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      stmt.setInt(2, tab);
      stmt.setInt(3, slotIndex);
      stmt.setInt(4, equipped);
      if (isBound == null) {
        stmt.setNull(5, java.sql.Types.INTEGER);
      } else {
        stmt.setInt(5, isBound);
      }
      stmt.setInt(6, enhanceLevel);
      stmt.executeUpdate();
    }
  }

  private static void insertSlotWithoutBoundCol(
      Connection conn,
      long characterId,
      int tab,
      int slotIndex,
      int equipped,
      int enhanceLevel)
      throws SQLException {
    String sql =
        "INSERT INTO character_inventory(character_id,tab,slot_index,equipped,enhance_level)"
            + " VALUES(?,?,?,?,?)";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      stmt.setInt(2, tab);
      stmt.setInt(3, slotIndex);
      stmt.setInt(4, equipped);
      stmt.setInt(5, enhanceLevel);
      stmt.executeUpdate();
    }
  }

  private static void restoreProperty(String key, String previousValue) {
    if (previousValue == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previousValue);
    }
  }

  private static void expectReject(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError(message);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
