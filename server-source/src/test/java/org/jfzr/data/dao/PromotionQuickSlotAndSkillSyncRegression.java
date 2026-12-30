/* 【模块职责】回归验证转职快捷栏冲突清理、在线 0x1AA5 持久化 OidSkill 一致性与全职业免费被动自动成长规则。
 * 【上游入口与下游输出】在独立临时 SQLite 库中调用 CharacterPromotionDao、QuickSlotDao、ClassPromotionSync、SkillInstanceDao、SkillGrowthMigration 与 SkillGrowthDao。
 * 【线程模型与不变量】每次运行使用独立临时目录并在结束时清理；不读取或修改任何现有玩家存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】同时覆盖非冲突槽保留、无默认槽职业、旧技能卸载降级及 6 类特殊门控排除反例。
 */

package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.SkillGrowthMigration;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.ClassPromotionSync;

public final class PromotionQuickSlotAndSkillSyncRegression {
  private static void require(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError(label);
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("promotion-slot-skill-sync-");
    Path dbPath = dir.resolve("regression.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      verifyPromotionQuickSlotCleanup(db);
      verifyPersistedOidSkillParity(db);
      verifyGeneralizedFreePassiveGrowth(db);
    } finally {
      for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
        Files.deleteIfExists(dir.resolve("regression.sqlite" + suffix));
      }
      Files.deleteIfExists(dir);
    }
    System.out.println(
        "PASS PromotionQuickSlotAndSkillSyncRegression: conflicting item slot cleared,"
            + " non-conflicting preserved, 0x1AA5 OidSkill matches persisted SkillInstanceDao,"
            + " and generalized free auto-learn passives exclude all gated skills");
  }

  private static void createBaseSchema(Statement sql) throws Exception {
    for (String ddl :
        """
        CREATE TABLE game_character(id INTEGER PRIMARY KEY,class_id INTEGER,level INTEGER,exp INTEGER DEFAULT 0,updated_at TEXT);
        CREATE TABLE character_progression(character_id INTEGER PRIMARY KEY,skill_points INTEGER DEFAULT 10,updated_at TEXT);
        CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,Id TEXT,ClassType TEXT,ActionListId TEXT,IsCreateableClass TEXT,DefaultSkills TEXT);
        CREATE TABLE Skill(row_id INTEGER PRIMARY KEY,Id TEXT,Name_cn TEXT,OwnerClassType TEXT,UsableClassTypeList TEXT,SkillType TEXT,SkillDetailInfo_SpToLearn INTEGER,SkillDetailInfo_MinLevelToLearn INTEGER,SkillDetailInfo_LearnInterval INTEGER,SkillDetailInfo_MaxLevel INTEGER,SkillDetailInfo_AutoLearnSkillLevel INTEGER,SkillDetailInfo_LimitedLevel INTEGER,IsCatalapisSkill TEXT,UseEventOptionInPvp TEXT,BeAwakenToLearn TEXT,IsAwakeningSkill TEXT,IsDeadlySkill TEXT,IsOvercome TEXT,SkillDetailInfo_AwakeningPointToLearn INTEGER,SkillDetailInfo_TierAttackPowerToLearn INTEGER);
        CREATE TABLE EventOptionInfo(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,SkillLevelRange TEXT,EventOptionIds TEXT,Id TEXT);
        CREATE TABLE character_skill(character_id INTEGER,skill_id TEXT,level INTEGER,source TEXT,slot_order INTEGER,created_at TEXT,updated_at TEXT,PRIMARY KEY(character_id,skill_id));
        CREATE TABLE character_item_quick_slot(character_id INTEGER NOT NULL,skill_tab INTEGER NOT NULL DEFAULT 0,slot INTEGER NOT NULL,item_id TEXT NOT NULL,PRIMARY KEY(character_id,skill_tab,slot));
        CREATE TABLE character_quick_slot_state(character_id INTEGER PRIMARY KEY,manually_changed INTEGER NOT NULL DEFAULT 0);
        CREATE TABLE character_protocol_skill(oid INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,skill_id TEXT NOT NULL,bonus_point INTEGER NOT NULL DEFAULT 0,bonus_cooldown REAL NOT NULL DEFAULT 0,catalapis_consume_count INTEGER NOT NULL DEFAULT 0,overclock_point INTEGER NOT NULL DEFAULT 0,UNIQUE(character_id,skill_id));
        CREATE TABLE character_skill_event(serial INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,skill_id TEXT NOT NULL,event_id TEXT NOT NULL,UNIQUE(character_id,skill_id,event_id));
        CREATE TABLE promotion_default_quick_slot(class_id TEXT NOT NULL,slot INTEGER NOT NULL,skill_id TEXT NOT NULL,source TEXT NOT NULL,PRIMARY KEY(class_id,slot));
        CREATE TABLE character_promotion_skill_backup(character_id INTEGER,quest_id TEXT,skill_id TEXT,level INTEGER,source TEXT,slot_order INTEGER);
        CREATE TABLE character_promotion_sp_backup(character_id INTEGER,quest_id TEXT,before_sp INTEGER,after_sp INTEGER);
        CREATE TABLE character_class_change(character_id INTEGER,quest_id TEXT,old_class TEXT,new_class TEXT);
        CREATE TABLE quest_rule_definition(quest_id TEXT PRIMARY KEY,category TEXT,level INTEGER,definition_xml TEXT);
        CREATE TABLE character_quest(character_id INTEGER,quest_id TEXT,state TEXT);
        CREATE TABLE SkillPointInfo(row_id INTEGER PRIMARY KEY,Id TEXT);
        CREATE TABLE SkillPointPerLevelInfo(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,LevelRange TEXT,GainSkillPoint INTEGER);
        """
            .split(";")) {
      if (!ddl.isBlank()) {
        sql.execute(ddl);
      }
    }
  }

  private static void verifyPromotionQuickSlotCleanup(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      createBaseSchema(sql);
      sql.execute(
          "INSERT INTO SkillPointInfo VALUES"
              + "(1,'WARRIOR'),(2,'ROGUE'),(3,'WARRIOR_ADV'),(4,'ROGUE_EMPTY')");
      sql.execute(
          "INSERT INTO SkillPointPerLevelInfo VALUES"
              + "(1,'SkillPointInfo','1','(2,70)',1),"
              + "(2,'SkillPointInfo','2','(2,70)',1),"
              + "(3,'SkillPointInfo','3','(2,70)',1),"
              + "(4,'SkillPointInfo','4','(2,70)',1)");
      sql.execute(
          "INSERT INTO ClassInfo VALUES"
              + "(1,'WARRIOR','1','WARRIOR','true','OldBaseSkill'),"
              + "(2,'WARRIOR_ADV','2','WARRIOR','false','AdvDefaultSkill|AdvSecondSkill'),"
              + "(3,'ROGUE','3','ROGUE','true','RogueBaseSkill'),"
              + "(4,'ROGUE_EMPTY','4','ROGUE','false','RogueAdvSkill')");
      sql.execute(
          "INSERT INTO Skill VALUES"
              + "(1,'OldBaseSkill','旧基础技','WARRIOR','','ACTIVE',1,1,1,10,0,0,'false','true','false','false','false','false',0,0),"
              + "(2,'AdvDefaultSkill','新职业默认技','WARRIOR_ADV','','ACTIVE',1,1,1,10,0,0,'false','true','false','false','false','false',0,0),"
              + "(3,'AdvSecondSkill','新职业二号技','WARRIOR_ADV','','ACTIVE',1,1,1,10,0,0,'false','true','false','false','false','false',0,0),"
              + "(4,'RogueBaseSkill','盗贼基础技','ROGUE','','ACTIVE',1,1,1,10,0,0,'false','true','false','false','false','false',0,0),"
              + "(5,'RogueAdvSkill','盗贼转职技','ROGUE_EMPTY','','ACTIVE',1,1,1,10,0,0,'false','true','false','false','false','false',0,0)");
      sql.execute(
          "INSERT INTO promotion_default_quick_slot VALUES('WARRIOR_ADV',1,'AdvDefaultSkill','test')");
      sql.execute("INSERT INTO game_character VALUES(101,1,15,0,''),(102,3,15,0,'')");
      sql.execute("INSERT INTO character_progression VALUES(101,10,''),(102,10,'')");
      sql.execute(
          "INSERT INTO character_skill(character_id,skill_id,level,source,slot_order) VALUES"
              + "(101,'OldBaseSkill',1,'init',1),(102,'RogueBaseSkill',1,'init',1)");
      sql.execute(
          "INSERT INTO character_item_quick_slot VALUES"
              + "(101,0,1,'HP_POTION_SMALL'),(101,0,5,'MP_POTION_SMALL'),"
              + "(102,0,1,'HP_POTION_SMALL')");
      SkillGrowthMigration.apply(db);

      String warriorXml =
          "<item><AcceptCondition><Classes><item value=\"WARRIOR\"/></Classes></AcceptCondition>"
              + "<CompleteReward><ChangeClass value=\"WARRIOR_ADV\"/></CompleteReward></item>";
      String rogueXml =
          "<item><AcceptCondition><Classes><item value=\"ROGUE\"/></Classes></AcceptCondition>"
              + "<CompleteReward><ChangeClass value=\"ROGUE_EMPTY\"/></CompleteReward></item>";
      sql.execute(
          "INSERT INTO quest_rule_definition VALUES"
              + "('Q_WARRIOR','CLASS',15,'" + warriorXml + "'),"
              + "('Q_ROGUE','CLASS',15,'" + rogueXml + "')");

      conn.setAutoCommit(false);
      try {
        CharacterPromotionDao.grant(conn, 101L, QuestRulesDao.find(conn, "Q_WARRIOR"));
        CharacterPromotionDao.grant(conn, 102L, QuestRulesDao.find(conn, "Q_ROGUE"));
        conn.commit();
      } catch (Exception failure) {
        conn.rollback();
        throw failure;
      } finally {
        conn.setAutoCommit(true);
      }
    }

    QuickSlotDao quickSlots = new QuickSlotDao(db);
    Map<Integer, QuickSlotDao.Entry> warriorSlots = quickSlots.entries(101L);
    require(
        new QuickSlotDao.Entry("SKILL", "AdvDefaultSkill").equals(warriorSlots.get(1)),
        "Slot 1 should be new promotion skill after relog, got: " + warriorSlots.get(1));
    require(
        new QuickSlotDao.Entry("ITEM", "MP_POTION_SMALL").equals(warriorSlots.get(5)),
        "Non-conflicting slot 5 potion should be preserved, got: " + warriorSlots.get(5));

    Map<Integer, QuickSlotDao.Entry> rogueSlots = quickSlots.entries(102L);
    require(
        new QuickSlotDao.Entry("ITEM", "HP_POTION_SMALL").equals(rogueSlots.get(1)),
        "Class without default quick slots must not delete existing item slots");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> decodeSingleSkill(byte[] payload) {
    var decoded = ActorInventoryNativeCodec.decode(6821, payload);
    List<Map<String, Object>> skills = (List<Map<String, Object>>) decoded.values().get("Skills");
    require(skills != null && skills.size() == 1, "Expected single skill entry in 0x1AA5");
    return (Map<String, Object>) skills.get(0).get("Value");
  }

  private static void verifyPersistedOidSkillParity(Database db) {
    SkillInstanceDao instanceDao = new SkillInstanceDao(db);
    Map<String, Object> panelOld = instanceDao.value(101L, "OldBaseSkill", 1);
    long expectedOldOid = (Long) panelOld.get("OidSkill");
    require(expectedOldOid > 0L, "Persisted OidSkill for old skill must be non-zero");

    byte[] removePacket = ClassPromotionSync.skillLevel(db, 101L, "OldBaseSkill", 0, 777, 0);
    Map<String, Object> decodedRemove = decodeSingleSkill(removePacket);
    require(
        Long.valueOf(expectedOldOid).equals(decodedRemove.get("OidSkill"))
            && Long.valueOf(0L).equals(decodedRemove.get("Level")),
        "Removed skill 0x1AA5 must carry persisted OidSkill and Level=0");

    byte[] grantedPacket = ClassPromotionSync.skillLevel(db, 101L, "AdvDefaultSkill", 1, 777, 0);
    Map<String, Object> decodedGranted = decodeSingleSkill(grantedPacket);
    Map<String, Object> panelGranted = instanceDao.value(101L, "AdvDefaultSkill", 1);
    long expectedGrantedOid = (Long) panelGranted.get("OidSkill");
    require(
        expectedGrantedOid > 0L
            && Long.valueOf(expectedGrantedOid).equals(decodedGranted.get("OidSkill")),
        "Granted skill 0x1AA5 OidSkill must match RolePanelValues/SkillInstanceDao");

    byte[] missingFallback =
        ClassPromotionSync.skillLevel(db, 101L, "UnseededLegacySkill", 0, 777, 0);
    Map<String, Object> decodedFallback = decodeSingleSkill(missingFallback);
    require(
        Long.valueOf(0L).equals(decodedFallback.get("OidSkill"))
            && Long.valueOf(0L).equals(decodedFallback.get("Level")),
        "Unseeded removed skill should safely degrade to OidSkill=0L");
  }

  private static void verifyGeneralizedFreePassiveGrowth(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      sql.execute(
          "INSERT INTO Skill VALUES"
              + "(10,'WarriorFreePassive','斗志精通','WARRIOR_ADV','','PASSIVE',0,1,2,20,10,0,'false','true','false','false','false','false',0,0),"
              + "(11,'RogueFreePassive','影步精通','ROGUE_EMPTY','','PASSIVE',0,1,3,20,10,0,'false','true','false','false','false','false',0,0),"
              + "(12,'GatedBeAwaken','觉醒门槛被动','WARRIOR_ADV','','PASSIVE',0,1,2,20,10,0,'false','true','true','false','false','false',0,0),"
              + "(13,'GatedAwakening','觉醒技能被动','WARRIOR_ADV','','PASSIVE',0,1,2,20,10,0,'false','true','false','true','false','false',0,0),"
              + "(14,'GatedDeadly','EX被动','WARRIOR_ADV','','PASSIVE',0,1,2,20,10,0,'false','true','false','false','true','false',0,0),"
              + "(15,'GatedOvercome','超越被动','WARRIOR_ADV','','PASSIVE',0,1,2,20,10,0,'false','true','false','false','false','true',0,0),"
              + "(16,'GatedAwakenPt','觉醒点被动','WARRIOR_ADV','','PASSIVE',0,1,2,20,10,0,'false','true','false','false','false','false',1,0),"
              + "(17,'GatedTierPower','阶位战力被动','WARRIOR_ADV','','PASSIVE',0,1,2,20,10,0,'false','true','false','false','false','false',0,50000)");
    }

    SkillGrowthMigration.apply(db);
    SkillGrowthDao growthDao = new SkillGrowthDao(db);
    Map<String, Integer> warriorLearned = growthDao.learned(101L);
    Map<String, Integer> rogueLearned = growthDao.learned(102L);

    require(
        Integer.valueOf(8).equals(warriorLearned.get("WarriorFreePassive")),
        "Warrior free passive should auto-grow to level 8 at char level 15, got: " + warriorLearned);
    require(
        warriorLearned.size() == 1,
        "Gated passives must be excluded from auto-growth rules, got: " + warriorLearned);
    require(
        Integer.valueOf(5).equals(rogueLearned.get("RogueFreePassive")),
        "Rogue free passive should auto-grow to level 5 at char level 15, got: " + rogueLearned);

    byte[] growthPacket = ClassPromotionSync.skillLevel(db, 101L, "WarriorFreePassive", 8, 777, 0);
    Map<String, Object> decodedGrowth = decodeSingleSkill(growthPacket);
    Map<String, Object> panelGrowth = new SkillInstanceDao(db).value(101L, "WarriorFreePassive", 8);
    require(
        ((Long) panelGrowth.get("OidSkill")) > 0L
            && panelGrowth.get("OidSkill").equals(decodedGrowth.get("OidSkill")),
        "SkillGrowthSync 0x1AA5 OidSkill must match persisted SkillInstanceDao");
  }
}
