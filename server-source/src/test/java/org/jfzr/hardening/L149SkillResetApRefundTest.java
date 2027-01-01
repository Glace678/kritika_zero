/* 【模块职责】验证 SkillResetSync 洗点事务内原子返还觉醒点数（AP）、守恒校验、防重放、异常回滚与极简表兼容。
 * 【上游入口与下游输出】在独立临时 SQLite 库中反射调用 SkillResetSync.applyIfReset，核对 AwakeningProgressionDao 与 L089 卫士状态。
 * 【线程模型与不变量】单线程隔离临时库执行；同一 WriteTxn 内 SP、AP、技能、游标与洗点石全成功或全回滚，AP 严格守恒且不双倍返还。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 SkillResetSync 或 L089_AwakeningPointConservationGuard 后重新运行本测试。
 */

package org.jfzr.hardening;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Comparator;
import org.jfzr.data.dao.AwakeningProgressionDao;
import org.jfzr.protocol.ConsumableUseCodec;
import org.jfzr.redteam.guards.L089_AwakeningPointConservationGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L149SkillResetApRefundTest {
  private static final int CHAR_ID = 71;
  private static final String AWAKEN_SKILL = "AwakenMeteor";
  private static final ConsumableUseCodec.Request RESET_SLOT =
      new ConsumableUseCodec.Request(1, 3);
  private static int assertions;

  private L149SkillResetApRefundTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l149-skill-reset-ap-refund-");
    try {
      verifyNormalApRefundAndConservation(work.resolve("normal-ap-refund.sqlite"));
      verifyReplayAndDuplicateWatermarkRejected(work.resolve("replay-rejected.sqlite"));
      verifyRollbackRestoresApAndStoneOnFailure(work.resolve("rollback-on-failure.sqlite"));
      verifyMinimalSchemaWithoutApColumnCompatible(work.resolve("minimal-schema.sqlite"));
      System.out.println("PASS L149SkillResetApRefundTest assertions=" + assertions);
    } finally {
      deleteTree(work);
    }
  }

  private static void verifyNormalApRefundAndConservation(Path dbPath) throws Exception {
    var channel = new EmbeddedChannel();
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
      seedFullAwakeningSchema(conn);
      require(AwakeningProgressionDao.read(conn, CHAR_ID).awakeningPoints() == 10,
          "initial available AP must be 10");
      require(L089_AwakeningPointConservationGuard.computeActiveSpentAp(conn, CHAR_ID) == 10,
          "initial active spent AP must be 10");

      Object result = invokeApplyIfReset(conn, townSession(channel), RESET_SLOT);
      require(result != null, "reset stone must be applied");
      require(AwakeningProgressionDao.read(conn, CHAR_ID).awakeningPoints() == 20,
          "available AP must be refunded from 10 to 20");
      require(L089_AwakeningPointConservationGuard.computeActiveSpentAp(conn, CHAR_ID) == 0,
          "active spent AP must drop to 0 after reset");
      require(queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=71") == 26,
          "SP must be refunded from 20 to 26 (2+4)");
      require(queryInt(conn, "SELECT COUNT(*) FROM character_skill WHERE character_id=71 AND skill_id='"
          + AWAKEN_SKILL + "'") == 0, "awakening skill row must be removed on reset");
      require(queryInt(conn, "SELECT last_id FROM character_skill_reset_mark WHERE character_id=71") == 2,
          "SP reset mark must advance to 2");
      require(queryInt(conn, "SELECT last_refunded_id FROM l089_skill_ap_reset_cursor WHERE character_id=71") == 2,
          "L089 AP reset cursor must advance to 2");
      require(queryInt(conn, "SELECT stack_count FROM character_inventory WHERE id=501") == 1,
          "reset stone stack must decrement 2 -> 1");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyReplayAndDuplicateWatermarkRejected(Path dbPath) throws Exception {
    var channel = new EmbeddedChannel();
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
      seedFullAwakeningSchema(conn);
      Session role = townSession(channel);
      invokeApplyIfReset(conn, role, RESET_SLOT);
      require(AwakeningProgressionDao.read(conn, CHAR_ID).awakeningPoints() == 20,
          "first reset must restore AP to 20");

      assertIllegalArgument(conn, role, "No purchased levels to reset");
      require(AwakeningProgressionDao.read(conn, CHAR_ID).awakeningPoints() == 20,
          "repeat reset must not double-refund AP");
      require(queryInt(conn, "SELECT stack_count FROM character_inventory WHERE id=501") == 1,
          "repeat reset must not consume extra stone");

      // Simulate tampered SP cursor rollback while L089 AP cursor stays at watermark 2.
      try (var st = conn.createStatement()) {
        st.execute("DELETE FROM character_skill_reset_mark WHERE character_id=71");
        st.execute("INSERT INTO character_skill(character_id,skill_id,level,slot_order,source)"
            + " VALUES(71,'" + AWAKEN_SKILL + "',2,1,'paid')");
      }
      assertIllegalArgumentContains(conn, role, "Duplicate or empty AP reset watermark");
      require(AwakeningProgressionDao.read(conn, CHAR_ID).awakeningPoints() == 20,
          "tampered watermark replay must keep AP at 20");
      require(queryInt(conn, "SELECT stack_count FROM character_inventory WHERE id=501") == 1,
          "tampered watermark replay must not consume stone");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyRollbackRestoresApAndStoneOnFailure(Path dbPath) throws Exception {
    var channel = new EmbeddedChannel();
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
      seedFullAwakeningSchema(conn);
      try (var st = conn.createStatement()) {
        st.execute("CREATE TRIGGER fail_stone_debit BEFORE UPDATE ON character_inventory"
            + " BEGIN SELECT RAISE(ABORT,'simulated stone debit failure'); END");
      }
      boolean failedWithSql = false;
      try {
        invokeApplyIfReset(conn, townSession(channel), RESET_SLOT);
      } catch (SQLException expected) {
        failedWithSql = true;
      }
      require(failedWithSql, "stone debit trigger must fail with SQLException");
      require(AwakeningProgressionDao.read(conn, CHAR_ID).awakeningPoints() == 10,
          "AP refund must roll back to 10 on transaction failure");
      require(L089_AwakeningPointConservationGuard.computeActiveSpentAp(conn, CHAR_ID) == 10,
          "active spent AP must remain 10 after rollback");
      require(queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=71") == 20,
          "SP must roll back to 20 on transaction failure");
      require(queryInt(conn, "SELECT COUNT(*) FROM character_skill_reset_mark WHERE character_id=71") == 0,
          "SP reset mark must remain absent after rollback");
      require(queryInt(conn, "SELECT stack_count FROM character_inventory WHERE id=501") == 2,
          "reset stone stack must remain 2 after rollback");
      require(queryInt(conn, "SELECT level FROM character_skill WHERE character_id=71 AND skill_id='"
          + AWAKEN_SKILL + "'") == 2, "skill level must remain 2 after rollback");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyMinimalSchemaWithoutApColumnCompatible(Path dbPath) throws Exception {
    var channel = new EmbeddedChannel();
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
      seedMinimalSchemaWithoutApColumn(conn);
      Object result = invokeApplyIfReset(conn, townSession(channel), RESET_SLOT);
      require(result != null, "minimal schema reset must succeed");
      require(queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=71") == 25,
          "minimal schema SP must refund 20 -> 25");
      require(queryInt(conn, "SELECT stack_count FROM character_inventory WHERE id=501") == 1,
          "minimal schema reset stone must decrement 2 -> 1");
      require(queryInt(conn, "SELECT last_id FROM character_skill_reset_mark WHERE character_id=71") == 1,
          "minimal schema reset mark must advance to 1");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void seedFullAwakeningSchema(Connection conn) throws SQLException {
    try (var st = conn.createStatement()) {
      seedCommonTables(st);
      st.execute("""
          CREATE TABLE Skill(row_id INTEGER PRIMARY KEY,Id TEXT,OwnerClassType TEXT,
            UsableClassTypeList TEXT,SkillType TEXT,SkillDetailInfo_SpToLearn INTEGER,
            SkillDetailInfo_MinLevelToLearn INTEGER,SkillDetailInfo_LearnInterval INTEGER,
            SkillDetailInfo_MaxLevel INTEGER,SkillDetailInfo_AutoLearnSkillLevel INTEGER,
            SkillDetailInfo_LimitedLevel INTEGER,
            SkillDetailInfo_AwakeningPointToLearn INTEGER DEFAULT 0)
          """);
      st.execute("""
          INSERT INTO Skill VALUES
            (1,'AwakenMeteor','Warrior','','ACTIVE',2,60,1,5,0,0,5)
          """);
      st.execute("""
          INSERT INTO character_skill(character_id,skill_id,level,slot_order,source)
            VALUES(71,'AwakenMeteor',2,1,'paid')
          """);
      st.execute("""
          INSERT INTO character_skill_spending VALUES
            (1,71,'AwakenMeteor',0,1,2),
            (2,71,'AwakenMeteor',1,2,4)
          """);
    }
    AwakeningProgressionDao.setAwakened(conn, CHAR_ID, true);
    AwakeningProgressionDao.setAwakeningPoints(conn, CHAR_ID, 10);
  }

  private static void seedMinimalSchemaWithoutApColumn(Connection conn) throws SQLException {
    try (var st = conn.createStatement()) {
      seedCommonTables(st);
      st.execute("""
          CREATE TABLE Skill(Id TEXT PRIMARY KEY,OwnerClassType TEXT,UsableClassTypeList TEXT,
            SkillType TEXT,SkillDetailInfo_SpToLearn INTEGER,SkillDetailInfo_MinLevelToLearn INTEGER,
            SkillDetailInfo_LearnInterval INTEGER,SkillDetailInfo_MaxLevel INTEGER,
            SkillDetailInfo_AutoLearnSkillLevel INTEGER,SkillDetailInfo_LimitedLevel INTEGER)
          """);
      st.execute("INSERT INTO Skill VALUES('BasicSlash','Warrior','','ACTIVE',5,1,1,10,0,0)");
      st.execute("""
          INSERT INTO character_skill(character_id,skill_id,level,slot_order,source)
            VALUES(71,'BasicSlash',1,1,'paid')
          """);
      st.execute("INSERT INTO character_skill_spending VALUES(1,71,'BasicSlash',0,1,5)");
    }
  }

  private static void seedCommonTables(java.sql.Statement st) throws SQLException {
    st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INTEGER,exp INTEGER,class_id INTEGER)");
    st.execute("CREATE TABLE ClassInfo(Id TEXT,ClassType INTEGER)");
    st.execute("CREATE TABLE skill_level_growth_rule(skill_id TEXT PRIMARY KEY,enabled INTEGER)");
    st.execute("""
        CREATE TABLE character_skill(character_id INTEGER,skill_id TEXT,level INTEGER,slot_order INTEGER,
          source TEXT,created_at TEXT,updated_at TEXT,PRIMARY KEY(character_id,skill_id))
        """);
    st.execute("""
        CREATE TABLE character_skill_growth_event(character_id INTEGER,skill_id TEXT,
          old_level INTEGER,new_level INTEGER)
        """);
    st.execute("CREATE TABLE character_progression(character_id INTEGER PRIMARY KEY,skill_points INTEGER)");
    st.execute("CREATE TABLE character_skill_reset_mark(character_id INTEGER PRIMARY KEY,last_id INTEGER)");
    st.execute("""
        CREATE TABLE character_skill_spending(id INTEGER PRIMARY KEY,character_id INTEGER,skill_id TEXT,
          old_level INTEGER,new_level INTEGER,sp_cost INTEGER)
        """);
    st.execute("""
        CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,item_row_id INTEGER,
          item_id TEXT,stack_count INTEGER,option_choice TEXT,expire_time TEXT,tab INTEGER,
          slot_index INTEGER,equipped INTEGER)
        """);
    st.execute("CREATE TABLE ItemInfo(row_id INTEGER,Id TEXT,InventoryTab TEXT,UsableInfo_UseEffect TEXT)");
    st.execute("CREATE TABLE inventory_tab_map(tab_value INTEGER,code TEXT,scope TEXT)");
    st.execute("CREATE TABLE consumable_item_definition(item_id TEXT,definition_xml TEXT)");
    st.execute("CREATE TABLE character_inventory_expansion(character_id INTEGER,paid_expand_level INTEGER)");
    st.execute("""
        CREATE TABLE InventoryExtendLevelInfo(src_file TEXT,ExpandLevel INTEGER,
          SlotSize INTEGER,CashInventoryNumber INTEGER)
        """);
    st.execute("INSERT INTO game_character VALUES(71,65,0,3)");
    st.execute("INSERT INTO ClassInfo VALUES('Warrior',3)");
    st.execute("INSERT INTO character_progression VALUES(71,20)");
    st.execute("INSERT INTO inventory_tab_map VALUES(1,'OWNED_CONSUMABLES','ROLE')");
    st.execute("INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1,16,0)");
    st.execute("INSERT INTO ItemInfo VALUES(101,'own-reset','OWNED_CONSUMABLES','RESET_SKILLS')");
    st.execute("INSERT INTO character_inventory VALUES(501,71,101,'own-reset',2,'','0',1,3,0)");
    st.execute("""
        INSERT INTO consumable_item_definition VALUES('own-reset',
          '<item><UsableInfo><UseEffect value="RESET_SKILLS"/></UsableInfo></item>')
        """);
  }

  private static Session townSession(EmbeddedChannel channel) {
    Session role = new Session("l149-ap-reset", channel, Stage.GAME);
    role.characterId(CHAR_ID);
    role.villageEntry(true);
    role.combatPlayerHp(500.0);
    return role;
  }

  private static Object invokeApplyIfReset(
      Connection conn, Session role, ConsumableUseCodec.Request req) throws Exception {
    Class<?> syncClass = Class.forName("org.jfzr.feature.SkillResetSync");
    Method method =
        syncClass.getDeclaredMethod(
            "applyIfReset", Connection.class, Session.class, ConsumableUseCodec.Request.class);
    method.setAccessible(true);
    try {
      return method.invoke(null, conn, role, req);
    } catch (InvocationTargetException wrapped) {
      if (wrapped.getCause() instanceof Exception cause) {
        throw cause;
      }
      throw wrapped;
    }
  }

  private static void assertIllegalArgument(
      Connection conn, Session role, String expectedMessage) throws Exception {
    try {
      invokeApplyIfReset(conn, role, RESET_SLOT);
      throw new AssertionError("Expected IllegalArgumentException: " + expectedMessage);
    } catch (IllegalArgumentException actual) {
      require(expectedMessage.equals(actual.getMessage()),
          "Expected '" + expectedMessage + "', got '" + actual.getMessage() + "'");
    }
  }

  private static void assertIllegalArgumentContains(
      Connection conn, Session role, String expectedSubstring) throws Exception {
    try {
      invokeApplyIfReset(conn, role, RESET_SLOT);
      throw new AssertionError("Expected IllegalArgumentException containing: " + expectedSubstring);
    } catch (IllegalArgumentException actual) {
      require(actual.getMessage() != null && actual.getMessage().contains(expectedSubstring),
          "Expected message containing '" + expectedSubstring + "', got '" + actual.getMessage() + "'");
    }
  }

  private static int queryInt(Connection conn, String sql) throws SQLException {
    try (var st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      require(rs.next(), "Query returned no rows: " + sql);
      return rs.getInt(1);
    }
  }

  private static void require(boolean ok, String why) {
    if (!ok) {
      throw new AssertionError("FAIL: " + why);
    }
    assertions++;
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var paths = Files.walk(root)) {
      paths.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // best-effort temp cleanup
        }
      });
    }
  }
}
