// 【职责】核验购买技能的真实 SP 退款、快捷栏、自动被动技能、游标和洗点石同事务。
// 【上下游】通过现役 applyIfReset 进入真实 DAO，所有行只创建在新测试库里。
// 【不变量】只退本角色已登记花费，不按等级估算；无历史、游标或扣石失败均不可多退。
// 【复核】缺少退款游标、最后一步异常、普通重试、重复使用、其他角色和未购被动技能。
package org.jfzr.feature;

import static org.jfzr.feature.SkillGrowthGrantRegression.number;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;
import org.jfzr.protocol.ConsumableUseCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class SkillRefundLedgerRegression {
  private static final ConsumableUseCodec.Request SLOT = new ConsumableUseCodec.Request(1, 3);

  private static void require(boolean ok, String why) {
    if (!ok) {
      throw new AssertionError(why);
    }
  }

  private static void schema(Connection db) throws SQLException {
    SkillGrowthGrantRegression.schema(db);
    try (var sql = db.createStatement()) {
      sql.execute("CREATE TABLE character_progression(character_id INTEGER PRIMARY KEY,skill_points INTEGER)");
      sql.execute("CREATE TABLE character_skill_reset_mark(character_id INTEGER PRIMARY KEY,last_id INTEGER)");
      sql.execute("""
          CREATE TABLE character_skill_spending(id INTEGER PRIMARY KEY,character_id INTEGER,skill_id TEXT,
            old_level INTEGER,new_level INTEGER,sp_cost INTEGER)
          """);
      sql.execute("""
          CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,item_row_id INTEGER,
            item_id TEXT,stack_count INTEGER,option_choice TEXT,expire_time TEXT,tab INTEGER,
            slot_index INTEGER,equipped INTEGER)
          """);
      sql.execute("CREATE TABLE ItemInfo(row_id INTEGER,Id TEXT,InventoryTab TEXT,UsableInfo_UseEffect TEXT)");
      sql.execute("CREATE TABLE inventory_tab_map(tab_value INTEGER,code TEXT,scope TEXT)");
      sql.execute("CREATE TABLE consumable_item_definition(item_id TEXT,definition_xml TEXT)");
      sql.execute("CREATE TABLE character_inventory_expansion(character_id INTEGER,paid_expand_level INTEGER)");
      sql.execute("""
          CREATE TABLE InventoryExtendLevelInfo(src_file TEXT,ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER)
          """);
    }
  }

  private static void seed(Connection db) throws SQLException {
    try (var sql = db.createStatement()) {
      sql.execute("INSERT INTO character_progression VALUES(71,20),(73,16)");
      sql.execute("INSERT INTO inventory_tab_map VALUES(1,'OWNED_CONSUMABLES','ROLE')");
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1,16,0)");
      sql.execute("INSERT INTO ItemInfo VALUES(101,'own-reset','OWNED_CONSUMABLES','RESET_SKILLS')");
      sql.execute("INSERT INTO character_inventory VALUES(501,71,101,'own-reset',2,'','0',1,3,0)");
      sql.execute("""
          INSERT INTO consumable_item_definition VALUES('own-reset',
            '<item><UsableInfo><UseEffect value="RESET_SKILLS"/></UsableInfo></item>')
          """);
      sql.execute("""
          INSERT INTO character_skill(character_id,skill_id,level,slot_order,source) VALUES
            (71,'PaidBase',4,5,'paid'),(71,'PaidNew',1,8,'paid'),(73,'PaidNew',8,3,'unrelated')
          """);
      sql.execute("""
          INSERT INTO character_skill_spending VALUES(1,71,'PaidBase',2,3,2),
            (2,71,'PaidBase',3,4,3),(3,71,'PaidNew',0,1,4),(4,73,'PaidNew',7,8,88)
          """);
      sql.execute("INSERT INTO Skill VALUES('AutoPassive','Warrior','','PASSIVE',0,1,0,1,1,NULL)");
      sql.execute("INSERT INTO skill_level_growth_rule VALUES('AutoPassive',1)");
    }
  }

  private static int points(Connection db) throws SQLException {
    return number(db, "SELECT skill_points FROM character_progression WHERE character_id=71");
  }

  private static int stack(Connection db) throws SQLException {
    return number(db, "SELECT stack_count FROM character_inventory WHERE id=501");
  }

  private static void unchanged(Connection db) throws SQLException {
    require(points(db) == 20 && stack(db) == 2, "SP or stone escaped transaction");
    require(number(db, "SELECT count(*) FROM character_skill_reset_mark") == 0, "cursor escaped");
    require(number(db, "SELECT count(*) FROM character_skill_growth_event") == 0, "automatic growth escaped");
    require(number(db, "SELECT level FROM character_skill WHERE character_id=71 AND skill_id='PaidBase'") == 4,
        "paid level changed despite failed reset");
    require(number(db, "SELECT level FROM character_skill WHERE character_id=71 AND skill_id='PaidNew'") == 1,
        "new skill disappeared despite failed reset");
  }

  private static void broken(Connection db, Session role, String trigger) throws Exception {
    try (var sql = db.createStatement()) {
      sql.execute("CREATE TRIGGER fail_reset " + trigger);
      boolean failed = false;
      try {
        SkillResetSync.applyIfReset(db, role, SLOT);
      } catch (SQLException expected) {
        failed = true;
      }
      require(failed, "incorrect success on failed storage write");
      unchanged(db);
      sql.execute("DROP TRIGGER fail_reset");
    }
  }

  private static void rejectedState(Connection db, Session role, boolean village, double hp)
      throws Exception {
    boolean prevVillage = role.villageEntry();
    double prevHp = role.combatPlayerHp();
    role.villageEntry(village);
    role.combatPlayerHp(hp);
    boolean rejected = false;
    try {
      SkillResetSync.applyIfReset(db, role, SLOT);
    } catch (IllegalArgumentException expected) {
      rejected = true;
    } finally {
      role.villageEntry(prevVillage);
      role.combatPlayerHp(prevHp);
    }
    require(rejected, "reset must be rejected for village=" + village + " hp=" + hp);
    unchanged(db);
  }

  private static void run(Connection db, Session role) throws Exception {
    require(SkillResetSync.applyIfReset(db, role, new ConsumableUseCodec.Request(1, 6)) == null,
        "an unrelated slot was claimed");
    rejectedState(db, role, false, 100);
    rejectedState(db, role, true, 0);
    rejectedState(db, role, true, -5);
    rejectedState(db, role, true, Double.NaN);
    broken(db, role, "BEFORE INSERT ON character_skill_reset_mark BEGIN SELECT RAISE(IGNORE); END");
    broken(db, role, "BEFORE UPDATE ON character_inventory BEGIN SELECT RAISE(ABORT,'own debit offline'); END");
    var reset = SkillResetSync.applyIfReset(db, role, SLOT);
    require(reset.oldSp() == 20 && reset.newSp() == 29, "refund does not equal recorded 2+3+4");
    require(reset.levels().equals(Map.of("PaidBase", 2, "PaidNew", 0)), "wrong published levels");
    require(reset.cleared().equals(Set.of(8)), "wrong shortcut cleared");
    require(points(db) == 29 && stack(db) == 1, "refund or stone not stored");
    require(number(db, "SELECT last_id FROM character_skill_reset_mark WHERE character_id=71") == 3,
        "cursor crossed another role's expense");
    require(number(db, "SELECT count(*) FROM character_skill_growth_event") == 1, "automatic ability not reconciled");
    require(number(db, "SELECT level FROM character_skill WHERE character_id=73 AND skill_id='PaidNew'") == 8,
        "changed another role");
    boolean noPurchase = false;
    try {
      SkillResetSync.applyIfReset(db, role, SLOT);
    } catch (IllegalArgumentException expected) {
      noPurchase = expected.getMessage().equals("No purchased levels to reset");
    }
    require(noPurchase && points(db) == 29 && stack(db) == 1, "repeat charged a stone or minted SP");
  }

  private static String rewrittenReceipt(String mode) {
    return switch (mode) {
      case "points" -> "AFTER UPDATE OF skill_points ON character_progression"
          + " WHEN new.character_id=71 BEGIN UPDATE character_progression SET skill_points=old.skill_points"
          + " WHERE character_id=71; END";
      case "cursor" -> "AFTER INSERT ON character_skill_reset_mark"
          + " WHEN new.character_id=71 BEGIN UPDATE character_skill_reset_mark SET last_id=0"
          + " WHERE character_id=71; END";
      case "stone" -> "AFTER UPDATE OF stack_count ON character_inventory"
          + " WHEN new.id=501 BEGIN UPDATE character_inventory SET stack_count=old.stack_count"
          + " WHERE id=501; END";
      default -> throw new IllegalArgumentException(mode);
    };
  }

  public static void main(String[] args) throws Exception {
    Path file = Path.of(args[0]).toAbsolutePath();
    require(!Files.exists(file), "new disposable DB required");
    var channel = new EmbeddedChannel();
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + file)) {
      schema(db);
      seed(db);
      var role = new Session("owned-paid-reset", channel, Stage.GAME);
      role.characterId(71);
      role.villageEntry(true);
      role.combatPlayerHp(100);
      if (args.length == 2) {
        broken(db, role, rewrittenReceipt(args[1]));
      }
      run(db, role);
    } finally {
      channel.finishAndReleaseAll();
    }
    System.out.println("PASS real paid SP refund, automatic skill, slot and stone;" +
        " two rollbacks, retry, safe second use");
  }
}
