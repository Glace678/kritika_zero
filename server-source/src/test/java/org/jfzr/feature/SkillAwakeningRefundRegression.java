// 【职责】隔离 SQLite 回归验证觉醒点消费账本记账、洗点原子退还、异常回滚、旧表迁移兼容与转职退还。
// 【上下游】驱动 SkillActionsMigration、SkillLearningDao、SkillResetSync、CharacterPromotionDao 与 AwakeningProgressionDao。
// 【线程模型与不变量】单线程临时库；SP 与觉醒点退还、游标推进和洗点石扣减必须同事务提交或回滚，严禁双退。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整技能消费账本、洗点石或转职清技后须重新编译运行本回归。

package org.jfzr.feature;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.SkillActionsMigration;
import org.jfzr.data.dao.AwakeningProgressionDao;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.data.dao.SkillLearningDao;
import org.jfzr.protocol.ConsumableUseCodec;
import org.jfzr.protocol.SkillActionCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class SkillAwakeningRefundRegression {
  private static final ConsumableUseCodec.Request RESET_SLOT = new ConsumableUseCodec.Request(1, 3);
  private static int checks = 0;

  private SkillAwakeningRefundRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-awakening-refund-");
    verifyNormalAndRollbackPaths(dir.resolve("normal.db"));
    verifyLegacySchemaMigrationPath(dir.resolve("legacy.db"));
    verifyPromotionRefundPath(dir.resolve("promotion.db"));
    System.out.println("SkillAwakeningRefundRegression PASS (" + checks + " checks)");
  }

  private static void verifyNormalAndRollbackPaths(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      installBaseSchema(db, true);
      SkillActionsMigration.apply(db);
      seedAwakeningCharacter(db, 10L, 10, 3, 2);

      SkillLearningDao learning = new SkillLearningDao(db);
      SkillLearningDao.Change learned =
          learning.learn(10L, new SkillActionCodec.Request(0, List.of(target("SK_AWAKENING", 1))));
      check(learned.oldSp() == 10 && learned.newSp() == 9, "learn deducted 1 SP");
      check(AwakeningProgressionDao.read(db, 10L).awakeningPoints() == 1, "learn deducted 2 AP");
      check(
          queryInt(db, "SELECT awakening_point_cost FROM character_skill_spending WHERE character_id=10")
              == 2,
          "ledger recorded awakening_point_cost=2");

      verifyRollbackOnTrigger(
          db,
          10L,
          "BEFORE UPDATE ON character_inventory BEGIN SELECT RAISE(ABORT,'stone-fail'); END");
      verifyRollbackOnTrigger(
          db,
          10L,
          "AFTER UPDATE OF level_value ON p12_progression_state"
              + " WHEN new.character_id=10 AND new.state_key='awakening_points'"
              + " BEGIN UPDATE p12_progression_state SET level_value=old.level_value"
              + " WHERE character_id=10 AND state_key='awakening_points'; END");

      var channel = new EmbeddedChannel();
      try (Connection conn = db.open()) {
        Session role = townSession(channel, 10L);
        var reset = SkillResetSync.applyIfReset(conn, role, RESET_SLOT);
        check(reset.oldSp() == 9 && reset.newSp() == 10, "reset restored SP 9->10");
        check(AwakeningProgressionDao.read(conn, 10L).awakeningPoints() == 3, "reset restored AP 1->3");
        check(queryInt(conn, "SELECT count(*) FROM character_skill WHERE character_id=10") == 0,
            "awakening skill removed on reset");
        check(
            queryInt(conn, "SELECT last_id FROM character_skill_reset_mark WHERE character_id=10")
                == 1,
            "reset cursor advanced to 1");
        check(queryInt(conn, "SELECT stack_count FROM character_inventory WHERE id=501") == 1,
            "reset consumed 1 stone");
        expectNoPurchasedReset(conn, role, 10L, 10, 3, 1);
      } finally {
        channel.finishAndReleaseAll();
      }

      SkillLearningDao.Change relearned =
          learning.learn(10L, new SkillActionCodec.Request(0, List.of(target("SK_AWAKENING", 1))));
      check(relearned.newSp() == 9 && AwakeningProgressionDao.read(db, 10L).awakeningPoints() == 1,
          "re-learn succeeds with refunded SP and AP");
    }
  }

  private static void verifyRollbackOnTrigger(Database db, long charId, String triggerBody)
      throws Exception {
    var channel = new EmbeddedChannel();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TRIGGER fail_ap_reset " + triggerBody);
      Session role = townSession(channel, charId);
      boolean failed = false;
      try {
        SkillResetSync.applyIfReset(conn, role, RESET_SLOT);
      } catch (SQLException expected) {
        failed = true;
      } finally {
        st.execute("DROP TRIGGER fail_ap_reset");
      }
      check(failed, "trigger failure aborted reset transaction");
      check(queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=10") == 9,
          "SP preserved after rollback");
      check(AwakeningProgressionDao.read(conn, charId).awakeningPoints() == 1,
          "AP preserved after rollback");
      check(
          queryInt(conn, "SELECT level FROM character_skill WHERE character_id=10 AND skill_id='SK_AWAKENING'")
              == 1,
          "skill level preserved after rollback");
      check(queryInt(conn, "SELECT stack_count FROM character_inventory WHERE id=501") == 2,
          "reset stone stack preserved after rollback");
      check(queryInt(conn, "SELECT count(*) FROM character_skill_reset_mark WHERE character_id=10") == 0,
          "reset cursor preserved after rollback");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyLegacySchemaMigrationPath(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      installBaseSchema(db, false);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE character_skill_spending(id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "character_id INTEGER NOT NULL,skill_id TEXT NOT NULL,old_level INTEGER NOT NULL,"
                + "new_level INTEGER NOT NULL,sp_cost INTEGER NOT NULL,"
                + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
        st.execute(
            "INSERT INTO character_skill_spending(character_id,skill_id,old_level,new_level,sp_cost)"
                + " VALUES(10,'SK_NORMAL',0,1,2)");
        st.execute(
            "INSERT INTO character_skill(character_id,skill_id,level,source,slot_order)"
                + " VALUES(10,'SK_NORMAL',1,'legacy',NULL)");
      }
      seedAwakeningCharacter(db, 10L, 10, 3, 2);

      SkillActionsMigration.apply(db);
      SkillActionsMigration.apply(db);
      check(
          queryInt(db, "SELECT awakening_point_cost FROM character_skill_spending WHERE skill_id='SK_NORMAL'")
              == 0,
          "legacy row defaults awakening_point_cost to 0");

      SkillLearningDao learning = new SkillLearningDao(db);
      learning.learn(10L, new SkillActionCodec.Request(0, List.of(target("SK_AWAKENING", 1))));
      check(AwakeningProgressionDao.read(db, 10L).awakeningPoints() == 1,
          "legacy migrated DB deducts AP on learn");

      var channel = new EmbeddedChannel();
      try (Connection conn = db.open()) {
        Session role = townSession(channel, 10L);
        var reset = SkillResetSync.applyIfReset(conn, role, RESET_SLOT);
        check(reset.oldSp() == 9 && reset.newSp() == 12, "legacy + new SP refunded (9+2+1=12)");
        check(AwakeningProgressionDao.read(conn, 10L).awakeningPoints() == 3,
            "new awakening skill AP refunded on migrated legacy DB");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void verifyPromotionRefundPath(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      installBaseSchema(db, true);
      SkillActionsMigration.apply(db);
      seedAwakeningCharacter(db, 10L, 10, 3, 2);

      SkillLearningDao learning = new SkillLearningDao(db);
      learning.learn(10L, new SkillActionCodec.Request(0, List.of(target("SK_AWAKENING", 1))));
      check(AwakeningProgressionDao.read(db, 10L).awakeningPoints() == 1,
          "pre-promotion AP deducted to 1");

      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        CharacterPromotionDao.Change change =
            CharacterPromotionDao.grant(conn, 10L, QuestRulesDao.find(conn, "Q_SECOND_PROMO"));
        check(change != null && "BERSERKER_EX".equals(change.newClass()),
            "second promotion succeeded");
        conn.commit();
        conn.setAutoCommit(true);
      }

      check(AwakeningProgressionDao.read(db, 10L).awakeningPoints() == 3,
          "promotion atomically refunded 2 AP (1->3)");
      check(
          queryInt(db, "SELECT count(*) FROM character_skill WHERE character_id=10 AND skill_id='SK_AWAKENING'")
              == 0,
          "promotion cleared non-RoleSkill awakening skill");
      check(
          queryInt(db, "SELECT last_id FROM character_skill_reset_mark WHERE character_id=10") == 1,
          "promotion trigger advanced reset cursor to 1");

      var channel = new EmbeddedChannel();
      try (Connection conn = db.open()) {
        Session role = townSession(channel, 10L);
        int spAfterPromo =
            queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=10");
        expectNoPurchasedReset(conn, role, 10L, spAfterPromo, 3, 2);
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void expectNoPurchasedReset(
      Connection conn, Session role, long charId, int expectedSp, int expectedAp, int expectedStones)
      throws Exception {
    boolean rejected = false;
    try {
      SkillResetSync.applyIfReset(conn, role, RESET_SLOT);
    } catch (IllegalArgumentException expected) {
      rejected = "No purchased levels to reset".equals(expected.getMessage());
    }
    check(rejected, "repeat/post-promotion reset rejected");
    check(
        queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=" + charId)
            == expectedSp,
        "SP unchanged on rejected repeat reset");
    check(AwakeningProgressionDao.read(conn, charId).awakeningPoints() == expectedAp,
        "AP unchanged on rejected repeat reset");
    check(queryInt(conn, "SELECT stack_count FROM character_inventory WHERE id=501") == expectedStones,
        "stone unchanged on rejected repeat reset");
  }

  private static Session townSession(EmbeddedChannel channel, long charId) {
    Session role = new Session("ap-refund-test", channel, Stage.GAME);
    role.characterId(Math.toIntExact(charId));
    role.villageEntry(true);
    role.combatPlayerHp(100);
    return role;
  }

  private static SkillActionCodec.Target target(String skillId, int level) {
    return new SkillActionCodec.Target(SkillInstanceDao.hash(skillId), level, 0);
  }

  private static void seedAwakeningCharacter(
      Database db, long charId, int sp, int ap, int stoneCount) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      conn.setAutoCommit(false);
      st.execute("INSERT INTO game_character VALUES(" + charId + ",70,2,'')");
      st.execute("INSERT INTO character_progression(character_id,skill_points) VALUES(" + charId + "," + sp + ")");
      st.execute("INSERT INTO character_inventory VALUES(501," + charId + ",101,'own-reset',"
          + stoneCount + ",'','0',1,3,0)");
      AwakeningProgressionDao.setAwakened(conn, charId, true);
      AwakeningProgressionDao.setAwakeningPoints(conn, charId, ap);
      conn.commit();
      conn.setAutoCommit(true);
    }
  }

  private static void installBaseSchema(Database db, boolean includePromotionTables) throws Exception {
    String sql = """
        CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INT,class_id INT,updated_at TEXT);
        CREATE TABLE character_progression(character_id INTEGER PRIMARY KEY,exp INT DEFAULT 0,skill_points INT,updated_at TEXT);
        CREATE TABLE ClassInfo(row_id INT,Id TEXT,ClassType TEXT,ActionListId TEXT,IsCreateableClass TEXT,DefaultSkills TEXT);
        CREATE TABLE Skill(row_id INT,Id TEXT,OwnerClassType TEXT,UsableClassTypeList TEXT,SkillDetailInfo_MaxLevel INT,
          SkillDetailInfo_MinLevelToLearn INT,SkillDetailInfo_LearnInterval INT,SkillDetailInfo_LimitedLevel INT,
          SkillDetailInfo_SpToLearn INT,IncompatibleSkills TEXT,BeAwakenToLearn TEXT,IsAwakeningSkill TEXT,
          IsDeadlySkill TEXT,IsOvercome TEXT,SkillDetailInfo_AwakeningPointToLearn INT,SkillDetailInfo_TierAttackPowerToLearn INT,
          IsCatalapisSkill TEXT,UseEventOptionInPvp TEXT,SkillDetailInfo_AutoLearnSkillLevel INT,SkillType TEXT);
        CREATE TABLE SkillPointInfo(row_id INT,Id TEXT);
        CREATE TABLE SkillPointPerLevelInfo(row_id INT,_parent_table TEXT,_parent_row_id TEXT,LevelRange TEXT,GainSkillPoint INT);
        CREATE TABLE skill_level_growth_rule(skill_id TEXT,enabled INT);
        CREATE TABLE character_skill_growth_event(character_id INTEGER,skill_id TEXT,old_level INTEGER,new_level INTEGER,created_at TEXT);
        CREATE TABLE character_skill(character_id INT,skill_id TEXT,level INT,source TEXT,slot_order INT,created_at TEXT,
          updated_at TEXT,PRIMARY KEY(character_id,skill_id));
        CREATE TABLE character_protocol_skill(oid INTEGER PRIMARY KEY,character_id INT,skill_id TEXT,catalapis_consume_count INT,
          bonus_point INT DEFAULT 0,bonus_cooldown REAL DEFAULT 0,overclock_point INT DEFAULT 0,UNIQUE(character_id,skill_id));
        CREATE TABLE OverrideSkillInfo(row_id INT,_parent_table TEXT,_parent_row_id TEXT,SkillLevelRange TEXT,SpToLearn INT);
        CREATE TABLE PrecedingSkill(row_id INT,_parent_table TEXT,_parent_row_id TEXT,SkillId TEXT,Level INT);
        CREATE TABLE EventOptionInfo(row_id INT,_parent_table TEXT,_parent_row_id TEXT,SkillLevelRange TEXT,EventOptionIds TEXT,Id TEXT);
        CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,item_row_id INTEGER,
          item_id TEXT,stack_count INTEGER,option_choice TEXT,expire_time TEXT,tab INTEGER,slot_index INTEGER,equipped INTEGER);
        CREATE TABLE ItemInfo(row_id INTEGER,Id TEXT,InventoryTab TEXT,UsableInfo_UseEffect TEXT);
        CREATE TABLE inventory_tab_map(tab_value INTEGER,code TEXT,scope TEXT);
        CREATE TABLE consumable_item_definition(item_id TEXT,definition_xml TEXT);
        CREATE TABLE character_inventory_expansion(character_id INTEGER,paid_expand_level INTEGER);
        CREATE TABLE InventoryExtendLevelInfo(src_file TEXT,ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER);
        CREATE TABLE character_class_change(character_id INT,quest_id TEXT,old_class TEXT,new_class TEXT,created_at TEXT DEFAULT CURRENT_TIMESTAMP);
        CREATE TABLE quest_rule_definition(quest_id TEXT PRIMARY KEY,category TEXT,level INT,definition_xml TEXT);
        CREATE TABLE character_quest(character_id INT,quest_id TEXT,state TEXT);
        CREATE TABLE character_promotion_skill_backup(character_id INT,quest_id TEXT,skill_id TEXT,level INT,source TEXT,slot_order INT);
        CREATE TABLE character_promotion_sp_backup(character_id INT,quest_id TEXT,old_sp INT,new_sp INT);
        CREATE TABLE promotion_default_quick_slot(class_id TEXT,skill_id TEXT,slot INT);
        INSERT INTO inventory_tab_map VALUES(1,'OWNED_CONSUMABLES','ROLE');
        INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1,16,0);
        INSERT INTO ItemInfo VALUES(101,'own-reset','OWNED_CONSUMABLES','RESET_SKILLS');
        INSERT INTO consumable_item_definition VALUES('own-reset',
          '<item><UsableInfo><UseEffect value="RESET_SKILLS"/></UsableInfo></item>');
        INSERT INTO ClassInfo VALUES
          (1,'WARRIOR','1','WARRIOR','true',''),
          (2,'BERSERKER','2','WARRIOR','false',''),
          (3,'BERSERKER_EX','3','WARRIOR','false','');
        INSERT INTO SkillPointInfo VALUES(1,'BERSERKER'),(2,'BERSERKER_EX');
        INSERT INTO SkillPointPerLevelInfo VALUES(1,'SkillPointInfo','1','(2, 70)',0),(2,'SkillPointInfo','2','(2, 70)',0);
        INSERT INTO Skill(row_id,Id,OwnerClassType,UsableClassTypeList,SkillDetailInfo_MaxLevel,
          SkillDetailInfo_MinLevelToLearn,SkillDetailInfo_LearnInterval,SkillDetailInfo_LimitedLevel,
          SkillDetailInfo_SpToLearn,IncompatibleSkills,BeAwakenToLearn,IsAwakeningSkill,
          IsDeadlySkill,IsOvercome,SkillDetailInfo_AwakeningPointToLearn,SkillDetailInfo_TierAttackPowerToLearn) VALUES
          (1,'SK_NORMAL','BERSERKER','BERSERKER_EX',5,1,0,0,2,'','false','false','false','false',0,0),
          (2,'SK_AWAKENING','BERSERKER','BERSERKER_EX',5,65,2,0,1,'','false','true','false','false',2,0);
        INSERT INTO quest_rule_definition VALUES
          ('Q_SECOND_PROMO','CLASS',65,'<item><AcceptCondition><Classes><item value="BERSERKER"/></Classes></AcceptCondition><CompleteReward><ChangeClass value="BERSERKER_EX"/></CompleteReward></item>')
        """;
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String stmt : sql.split(";")) {
        if (!stmt.isBlank()) {
          st.execute(stmt);
        }
      }
      if (!includePromotionTables) {
        st.execute("DELETE FROM quest_rule_definition");
      }
    }
  }

  private static int queryInt(Database db, String sql) throws SQLException {
    try (Connection conn = db.open()) {
      return queryInt(conn, sql);
    }
  }

  private static int queryInt(Connection conn, String sql) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("FAILED: " + label);
    }
    checks++;
  }
}
