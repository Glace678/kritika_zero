/* 【模块职责】验证 InventoryCapacityDao.capacity 默认拒绝返回 0 语义与 InventoryActionDao.consumeInventoryStackInTx 的页签及容量守卫。
 * 【上游入口与下游输出】构造临时 SQLite 测试库，直接调用 InventoryCapacityDao.capacity 与 InventoryActionDao.consumeInventoryStackInTx 并核验 character_inventory 状态。
 * 【线程模型与不变量】每个场景使用独立临时目录 SQLite 库并自动清理；非法页签/越界槽位 100% 拒绝且不扣减库存，合法页签正常消耗与扩容生效。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 InventoryCapacityDao.capacity 或 consumeInventoryStackInTx 后，构建 server.jar 并运行本类验证退出码为 0。
 */

package org.jfzr.hardening;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.FeatureConfig;

public final class L131InventoryCapacityAndConsumeTest {
  private static int checks;

  private L131InventoryCapacityAndConsumeTest() {}

  public static void main(String[] args) throws Exception {
    verifyCapacityFailClosedAndValidTabs();
    verifyConsumeRejectsIllegalTabsAndOutOfCapacitySlots();
    verifyConsumeSucceedsWithinCapacityForPartialAndFullStacks();
    verifyConsumeMinimalFixtureWithoutTabMapTable();
    System.out.println("PASS L131InventoryCapacityAndConsumeTest checks=" + checks);
  }

  private static void verifyCapacityFailClosedAndValidTabs() throws Exception {
    Path dir = Files.createTempDirectory("l131-cap-fail-closed-");
    Path dbFile = dir.resolve("l131_cap.db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
      initFullFixture(conn);

      int[] illegalTabs = {Integer.MIN_VALUE, -1, 12, 13, 77, 78, 79, 999, Integer.MAX_VALUE};
      for (int tab : illegalTabs) {
        int cap = InventoryCapacityDao.capacity(conn, 1001L, tab);
        check(cap == 0, "非法页签 tab=" + tab + " 应返回 0，实际=" + cap);
      }

      for (int tab : new int[] {0, 1, 2, 3}) {
        int baseCap = InventoryCapacityDao.capacity(conn, 1001L, tab);
        check(baseCap == 24, "ROLE 页签 tab=" + tab + " 基础容量应为 24，实际=" + baseCap);
        int expandedCap = InventoryCapacityDao.capacity(conn, 1002L, tab);
        check(expandedCap == 40, "ROLE 页签 tab=" + tab + " 扩容容量应为 40，实际=" + expandedCap);
      }

      for (int tab : new int[] {4, 6, 11}) {
        int nonRoleCap = InventoryCapacityDao.capacity(conn, 1001L, tab);
        check(
            nonRoleCap == FeatureConfig.INVENTORY_CAP,
            "合法非 ROLE 页签 tab=" + tab + " 应返回 " + FeatureConfig.INVENTORY_CAP + "，实际=" + nonRoleCap);
      }
    } finally {
      cleanup(dir, dbFile);
    }
  }

  private static void verifyConsumeRejectsIllegalTabsAndOutOfCapacitySlots() throws Exception {
    Path dir = Files.createTempDirectory("l131-consume-reject-");
    Path dbFile = dir.resolve("l131_reject.db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
      initFullFixture(conn);
      long pendingDirty = insertRow(conn, 1001, 12, 0, "DIRTY_PENDING", 5);
      long unregDirty = insertRow(conn, 1001, 999, 0, "DIRTY_UNREG", 5);
      long blankScopeDirty = insertRow(conn, 1001, 77, 0, "DIRTY_BLANK_SCOPE", 5);
      long roleOverflow = insertRow(conn, 1001, 1, 24, "DIRTY_ROLE_OOB", 5);
      long avatarOverflow = insertRow(conn, 1001, 6, FeatureConfig.INVENTORY_CAP, "DIRTY_AVATAR_OOB", 5);

      expectRejection(
          () -> InventoryActionDao.consumeInventoryStackInTx(conn, 1001, 12, 0, 1),
          "PENDING 页签 tab=12");
      expectRejection(
          () -> InventoryActionDao.consumeInventoryStackInTx(conn, 1001, 999, 0, 1),
          "未注册页签 tab=999");
      expectRejection(
          () -> InventoryActionDao.consumeInventoryStackInTx(conn, 1001, 77, 0, 1),
          "空 scope 页签 tab=77");
      expectRejection(
          () -> InventoryActionDao.consumeInventoryStackInTx(conn, 1001, -1, 0, 1),
          "负数页签 tab=-1");
      expectRejection(
          () -> InventoryActionDao.consumeInventoryStackInTx(conn, 1001, 1, 24, 1),
          "ROLE 页签越界槽位 slot=24");
      expectRejection(
          () -> InventoryActionDao.consumeInventoryStackInTx(
              conn, 1001, 6, FeatureConfig.INVENTORY_CAP, 1),
          "AVATAR 页签越界槽位 slot=" + FeatureConfig.INVENTORY_CAP);
      expectRejection(
          () -> InventoryActionDao.consumeInventoryStackInTx(conn, 9999, 1, 0, 1),
          "未知角色应转译为 BusinessRejectionException");

      assertStackCount(conn, pendingDirty, 5, "PENDING 脏行不可被扣减");
      assertStackCount(conn, unregDirty, 5, "未注册页签脏行不可被扣减");
      assertStackCount(conn, blankScopeDirty, 5, "空 scope 脏行不可被扣减");
      assertStackCount(conn, roleOverflow, 5, "ROLE 越界脏行不可被扣减");
      assertStackCount(conn, avatarOverflow, 5, "AVATAR 越界脏行不可被扣减");
    } finally {
      cleanup(dir, dbFile);
    }
  }

  private static void verifyConsumeSucceedsWithinCapacityForPartialAndFullStacks() throws Exception {
    Path dir = Files.createTempDirectory("l131-consume-valid-");
    Path dbFile = dir.resolve("l131_valid.db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
      initFullFixture(conn);
      long roleRow = insertRow(conn, 1001, 1, 23, "VALID_POTION", 5);
      long avatarRow = insertRow(conn, 1001, 6, FeatureConfig.INVENTORY_CAP - 1, "VALID_AVATAR", 1);

      var partial = InventoryActionDao.consumeInventoryStackInTx(conn, 1001, 1, 23, 2);
      check(partial.rowId() == roleRow && partial.remaining() == 3, "部分消耗应返回剩余 3");
      assertStackCount(conn, roleRow, 3, "部分消耗后数据库数量应为 3");

      var depleted = InventoryActionDao.consumeInventoryStackInTx(conn, 1001, 1, 23, 3);
      check(depleted.rowId() == roleRow && depleted.remaining() == 0, "整堆消耗应返回剩余 0");
      check(rowCount(conn, roleRow) == 0L, "整堆消耗后库存行应删除");

      var avatarConsumed = InventoryActionDao.consumeInventoryStackInTx(
          conn, 1001, 6, FeatureConfig.INVENTORY_CAP - 1, 1);
      check(avatarConsumed.rowId() == avatarRow && avatarConsumed.remaining() == 0,
          "合法非 ROLE 页签末槽应允许正常消耗");
      check(rowCount(conn, avatarRow) == 0L, "合法非 ROLE 页签整堆消耗后库存行应删除");
    } finally {
      cleanup(dir, dbFile);
    }
  }

  private static void verifyConsumeMinimalFixtureWithoutTabMapTable() throws Exception {
    Path dir = Files.createTempDirectory("l131-consume-minimal-");
    Path dbFile = dir.resolve("l131_minimal.db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
      try (Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE character_inventory("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
                + "tab INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_id TEXT NOT NULL, "
                + "stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0)");
      }
      long rowId = insertRow(conn, 1, 1, 9, "MINIMAL_SCROLL", 2);
      var consumed = InventoryActionDao.consumeInventoryStackInTx(conn, 1, 1, 9, 1);
      check(consumed.rowId() == rowId && consumed.remaining() == 1,
          "无 inventory_tab_map 的极简测试库应保持兼容");
      assertStackCount(conn, rowId, 1, "极简测试库扣减后剩余应为 1");
    } finally {
      cleanup(dir, dbFile);
    }
  }

  private static void initFullFixture(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INTEGER)");
      st.execute(
          "CREATE TABLE character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER, updated_at TEXT)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo("
              + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("CREATE TABLE inventory_tab_map(tab_value INTEGER, code TEXT, scope TEXT)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "tab INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_id TEXT NOT NULL, "
              + "stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0)");

      st.execute("INSERT INTO game_character(id, level) VALUES(1001, 1), (1002, 20)");
      st.execute("INSERT INTO character_inventory_expansion VALUES(1002, 1001, '2026-01-01')");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 24, 0, 'GeneralInfo_CN.xml')");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(10, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 40, 1, 'GeneralInfo_CN.xml')");

      st.execute("INSERT INTO inventory_tab_map VALUES(0, 'EQUIPMENT_TAB', 'ROLE')");
      st.execute("INSERT INTO inventory_tab_map VALUES(1, 'CONSUME_TAB', 'ROLE')");
      st.execute("INSERT INTO inventory_tab_map VALUES(2, 'JEWEL_TAB', 'ROLE')");
      st.execute("INSERT INTO inventory_tab_map VALUES(3, 'MATERIAL_TAB', 'ROLE')");
      st.execute("INSERT INTO inventory_tab_map VALUES(4, 'QUEST_TAB', 'QUEST')");
      st.execute("INSERT INTO inventory_tab_map VALUES(6, 'AVATAR_TAB', 'AVATAR')");
      st.execute("INSERT INTO inventory_tab_map VALUES(11, 'PET_TAB', 'PET')");
      st.execute("INSERT INTO inventory_tab_map VALUES(12, 'PENDING', 'PENDING')");
      st.execute("INSERT INTO inventory_tab_map VALUES(-1, 'CORRUPT_NEG', 'ROLE')");
      st.execute("INSERT INTO inventory_tab_map VALUES(77, 'BLANK_SCOPE', '   ')");
      st.execute("INSERT INTO inventory_tab_map VALUES(78, '   ', 'ROLE')");
      st.execute("INSERT INTO inventory_tab_map VALUES(79, ' pending ', 'ROLE')");
    }
  }

  private static long insertRow(
      Connection conn, int characterId, int tab, int slot, String itemId, int count)
      throws SQLException {
    String sql =
        "INSERT INTO character_inventory(character_id, tab, slot_index, item_id, stack_count, equipped)"
            + " VALUES (?, ?, ?, ?, ?, 0) RETURNING id";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, tab);
      ps.setInt(3, slot);
      ps.setString(4, itemId);
      ps.setInt(5, count);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static void assertStackCount(Connection conn, long rowId, int expected, String label)
      throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT stack_count FROM character_inventory WHERE id = ?")) {
      ps.setLong(1, rowId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next() && rs.getInt(1) == expected, label + "，预期=" + expected);
      }
    }
  }

  private static long rowCount(Connection conn, long rowId) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT COUNT(*) FROM character_inventory WHERE id = ?")) {
      ps.setLong(1, rowId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectRejection(ThrowingAction action, String label) throws Exception {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      checks++;
      return;
    }
    throw new AssertionError("预期抛出 BusinessRejectionException: " + label);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L131InventoryCapacityAndConsumeTest FAIL: " + message);
    }
    checks++;
  }

  private static void cleanup(Path dir, Path dbFile) throws IOException {
    Files.deleteIfExists(dbFile);
    Files.deleteIfExists(dir);
  }
}
