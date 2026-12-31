/* 【模块职责】回归验证 QuickSlotDao.set 透传 IllegalArgumentException 并在校验失败时完整回滚事务。
 * 【上游入口与下游输出】在独立临时 SQLite 库中直接调用 QuickSlotDao.set 与 entries，核对三张快捷栏相关表状态。
 * 【线程模型与不变量】每次运行使用独立临时目录并在 finally 中清理；校验失败不得留下任何脏写，底层 SQL 故障仍抛 IllegalStateException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】同时覆盖未学技能、零级技能、未持有/零堆叠/已装备物品、合法写入、清空槽位与缺表 SQL 故障反例。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuickSlotDao;

public final class L130QuickSlotDaoValidationTest {
  private static final long CHAR_ID = 2001L;

  private static void require(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError(label);
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l130-quick-slot-validation-");
    Path dbPath = dir.resolve("quick-slot.sqlite");
    Path brokenDbPath = dir.resolve("broken-quick-slot.sqlite");
    try (Database db = new Database(dbPath.toString());
        Database brokenDb = new Database(brokenDbPath.toString())) {
      seedSchemaAndFixtures(db);
      verifyUnlearnedSkillRejectedAndRolledBack(db);
      verifyInvalidItemRejectedAndRolledBack(db);
      verifyValidAssignmentsAndClear(db);
      verifySqlFailureStillThrowsIllegalState(brokenDb);
    } finally {
      cleanupSqlite(dir, "quick-slot.sqlite");
      cleanupSqlite(dir, "broken-quick-slot.sqlite");
      Files.deleteIfExists(dir);
    }
    System.out.println(
        "PASS L130QuickSlotDaoValidationTest: IllegalArgumentException rethrown with clean rollback,"
            + " valid skill/item/clear operations succeed, and SQL failure still throws IllegalStateException");
  }

  private static void cleanupSqlite(Path dir, String fileName) throws Exception {
    for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
      Files.deleteIfExists(dir.resolve(fileName + suffix));
    }
  }

  private static void seedSchemaAndFixtures(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      sql.execute(
          "CREATE TABLE character_skill("
              + "character_id INTEGER, skill_id TEXT, level INTEGER, source TEXT,"
              + " slot_order INTEGER, created_at TEXT, updated_at TEXT,"
              + " PRIMARY KEY(character_id, skill_id))");
      sql.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1,"
              + " equipped INTEGER NOT NULL DEFAULT 0)");
      sql.execute(
          "CREATE TABLE character_item_quick_slot("
              + "character_id INTEGER NOT NULL, skill_tab INTEGER NOT NULL DEFAULT 0,"
              + " slot INTEGER NOT NULL, item_id TEXT NOT NULL,"
              + " PRIMARY KEY(character_id, skill_tab, slot))");
      sql.execute(
          "CREATE TABLE character_quick_slot_state("
              + "character_id INTEGER PRIMARY KEY,"
              + " manually_changed INTEGER NOT NULL DEFAULT 0)");

      sql.execute(
          "INSERT INTO character_skill(character_id,skill_id,level,source,slot_order) VALUES"
              + "(2001,'LearnedSkillA',3,'init',1),"
              + "(2001,'ZeroLevelSkill',0,'init',NULL)");
      sql.execute(
          "INSERT INTO character_inventory(character_id,item_id,stack_count,equipped) VALUES"
              + "(2001,'HP_POTION_VALID',5,0),"
              + "(2001,'MP_POTION_ZERO',0,0),"
              + "(2001,'EQUIPPED_SWORD',1,1)");
      sql.execute(
          "INSERT INTO character_item_quick_slot(character_id,skill_tab,slot,item_id) VALUES"
              + "(2001,0,2,'HP_POTION_VALID')");
    }
  }

  private static void verifyUnlearnedSkillRejectedAndRolledBack(Database db) throws Exception {
    QuickSlotDao dao = new QuickSlotDao(db);
    assertIllegalArgument(() -> dao.set(CHAR_ID, 1, 0, 1, "UnlearnedSkillX"), "Unlearned quick slot skill");
    assertIllegalArgument(() -> dao.set(CHAR_ID, 2, 0, 1, "ZeroLevelSkill"), "Unlearned quick slot skill");
    assertBaselineStateUntouched(db);
  }

  private static void verifyInvalidItemRejectedAndRolledBack(Database db) throws Exception {
    QuickSlotDao dao = new QuickSlotDao(db);
    assertIllegalArgument(() -> dao.set(CHAR_ID, 2, 0, 0, "NOT_OWNED_POTION"), "Missing quick slot item");
    assertIllegalArgument(() -> dao.set(CHAR_ID, 2, 0, 0, "MP_POTION_ZERO"), "Missing quick slot item");
    assertIllegalArgument(() -> dao.set(CHAR_ID, 2, 0, 0, "EQUIPPED_SWORD"), "Missing quick slot item");
    assertBaselineStateUntouched(db);
  }

  private static void assertBaselineStateUntouched(Database db) throws Exception {
    QuickSlotDao dao = new QuickSlotDao(db);
    Map<Integer, QuickSlotDao.Entry> slots = dao.entries(CHAR_ID);
    require(
        new QuickSlotDao.Entry("SKILL", "LearnedSkillA").equals(slots.get(1)),
        "校验失败后槽位 1 的已学技能不得被修改: " + slots);
    require(
        new QuickSlotDao.Entry("ITEM", "HP_POTION_VALID").equals(slots.get(2)),
        "校验失败后槽位 2 的道具不得被修改: " + slots);
    require(slots.size() == 2, "校验失败后不得新增额外快捷栏项: " + slots);
    require(
        queryInt(db, "SELECT COUNT(*) FROM character_quick_slot_state WHERE character_id=?", CHAR_ID)
            == 0,
        "校验失败后 character_quick_slot_state 不得被写入");
    require(
        queryInt(db, "SELECT COUNT(*) FROM character_item_quick_slot WHERE character_id=?", CHAR_ID)
            == 1,
        "校验失败后 character_item_quick_slot 行数不得变化");
    require(
        queryInt(
                db,
                "SELECT slot_order FROM character_skill WHERE character_id=? AND skill_id='LearnedSkillA'",
                CHAR_ID)
            == 1,
        "校验失败后 character_skill.slot_order 不得变化");
  }

  private static void verifyValidAssignmentsAndClear(Database db) throws Exception {
    QuickSlotDao dao = new QuickSlotDao(db);
    dao.set(CHAR_ID, 3, 0, 1, "LearnedSkillA");
    dao.set(CHAR_ID, 4, 0, 0, "HP_POTION_VALID");

    Map<Integer, QuickSlotDao.Entry> afterSet = dao.entries(CHAR_ID);
    require(
        !afterSet.containsKey(1),
        "技能移动到槽位 3 后原槽位 1 应清空: " + afterSet);
    require(
        new QuickSlotDao.Entry("SKILL", "LearnedSkillA").equals(afterSet.get(3)),
        "合法已学技能应写入槽位 3: " + afterSet);
    require(
        new QuickSlotDao.Entry("ITEM", "HP_POTION_VALID").equals(afterSet.get(4)),
        "合法未装备道具应写入槽位 4: " + afterSet);
    require(
        queryInt(
                db,
                "SELECT manually_changed FROM character_quick_slot_state WHERE character_id=?",
                CHAR_ID)
            == 1,
        "合法写入后 manually_changed 应为 1");

    dao.set(CHAR_ID, 4, 0, -1, "");
    dao.set(CHAR_ID, 3, 0, -1, "");
    Map<Integer, QuickSlotDao.Entry> afterClear = dao.entries(CHAR_ID);
    require(!afterClear.containsKey(3) && !afterClear.containsKey(4), "清空槽位应生效: " + afterClear);
  }

  private static void verifySqlFailureStillThrowsIllegalState(Database brokenDb) {
    QuickSlotDao dao = new QuickSlotDao(brokenDb);
    try {
      dao.set(CHAR_ID, 1, 0, 1, "LearnedSkillA");
      throw new AssertionError("缺失表结构时应抛出 IllegalStateException");
    } catch (IllegalStateException expected) {
      require(
          "Set quick slot failed".equals(expected.getMessage()),
          "底层 SQL 故障消息应保持原契约: " + expected.getMessage());
      require(
          expected.getCause() instanceof SQLException,
          "底层 SQL 故障 cause 应为 SQLException: " + expected.getCause());
    }
  }

  private static void assertIllegalArgument(Runnable action, String expectedMessage) {
    try {
      action.run();
      throw new AssertionError("预期抛出 IllegalArgumentException: " + expectedMessage);
    } catch (IllegalArgumentException expected) {
      require(
          expectedMessage.equals(expected.getMessage()),
          "IllegalArgumentException 消息不匹配，预期=" + expectedMessage + "，实际=" + expected.getMessage());
    }
  }

  private static int queryInt(Database db, String sql, long characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      try (ResultSet rs = stmt.executeQuery()) {
        require(rs.next(), "查询未返回结果: " + sql);
        return rs.getInt(1);
      }
    }
  }
}
