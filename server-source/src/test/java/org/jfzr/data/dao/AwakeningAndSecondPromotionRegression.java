/* 【模块职责】隔离 SQLite 回归验证二转职业校验、特殊技能原版 SDB 门槛与进场快照投影。
 * 【上游入口与下游输出】独立运行于临时目录；调用 CharacterPromotionDao、SkillLearningDao、QuestAuxiliaryDao 与 RoleBusinessFrames。
 * 【线程模型与不变量】单线程隔离库；不修改真实存档，不跳过任何事务回滚或协议编解码核验。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更二转、觉醒/超越门控或快照字段后必须执行本回归并保持全部断言通过。
 */

package org.jfzr.data.dao;

import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.feature.SpecialAttackStateService;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.protocol.RoleScenePlayerNativeCodec;
import org.jfzr.protocol.SkillActionCodec;

public final class AwakeningAndSecondPromotionRegression {
  private static int checks = 0;

  private AwakeningAndSecondPromotionRegression() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("jfzr-awakening-second-promo-");
    Path dbPath = root.resolve("regression.db");
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        installSchema(st);
      }
      verifySecondPromotion(db);
      verifySpecialSkillLearningAndQuestRewards(db);
      verifySceneProjection(db);
    }
    System.out.println("AwakeningAndSecondPromotionRegression PASS (" + checks + " checks)");
  }

  private static void verifySecondPromotion(Database db) throws Exception {
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      // 1) Cross-family promotion must fail
      expectIllegalArg(
          () -> CharacterPromotionDao.grant(conn, 10L, QuestRulesDao.find(conn, "Q_CROSS_FAMILY")),
          "cross-family promotion rejected");
      // 2) Reverting to base creatable class must fail
      expectIllegalArg(
          () -> CharacterPromotionDao.grant(conn, 10L, QuestRulesDao.find(conn, "Q_REVERT_BASE")),
          "reversion to base creatable class rejected");
      // 3) Valid second promotion from 1st-promoted class (IsCreateableClass=false) succeeds
      CharacterPromotionDao.Change change =
          CharacterPromotionDao.grant(conn, 10L, QuestRulesDao.find(conn, "Q_SECOND_PROMO"));
      check(change != null, "second promotion returned change");
      check("BERSERKER".equals(change.oldClass()) && "BERSERKER_EX".equals(change.newClass()),
          "second promotion class names");
      check(change.oldType() == 2 && change.newType() == 3, "second promotion class types");
      conn.commit();

      // 4) Same-class replay must fail
      expectIllegalArg(
          () -> CharacterPromotionDao.grant(conn, 10L, QuestRulesDao.find(conn, "Q_REPLAY_SAME")),
          "same-class replay rejected");
      conn.setAutoCommit(true);
    }
  }

  private static void verifySpecialSkillLearningAndQuestRewards(Database db) throws Exception {
    SkillLearningDao skills = new SkillLearningDao(db);

    // Unawakened / low TierAttackPower / non-overcome rejections (result=4, SP untouched)
    expectSkillRejected(skills, 10L, "SK_AWAKEN_REQ", 4, "BeAwakenToLearn rejected before awakening");
    expectSkillRejected(skills, 10L, "SK_AWAKENING", 4, "IsAwakeningSkill rejected before awakening");
    expectSkillRejected(skills, 10L, "SK_OVERCOME", 4, "IsOvercome rejected before overcome");
    expectSkillRejected(skills, 10L, "SK_TIER_REQ", 4, "TierAttackPowerToLearn rejected before tier stat");
    check(readSp(db, 10L) == 20, "rejected special skill attempts do not deduct SP");

    // EX skill (IsDeadlySkill=true) succeeds under normal class/level/SP rules
    SkillLearningDao.Change exChange =
        skills.learn(10L, new SkillActionCodec.Request(0, List.of(target("SK_EX_DEADLY", 1))));
    check(exChange.oldSp() == 20 && exChange.newSp() == 17, "EX skill learned and deducted 3 SP");

    // Commit quest reward granting TierAttackPower, Awakening, Overcome, and AwakeningPoints
    QuestRulesDao.Value reward =
        QuestRulesDao.parse(
            "<CompleteReward><TierAttackPower value=\"2000\"/><Awaken value=\"true\"/>"
                + "<Overcome value=\"true\"/><AwakeningPoint value=\"3\"/></CompleteReward>");
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      QuestAuxiliaryDao.grant(conn, 10L, "Q_AWAKENING_TRIAL", reward);
      conn.commit();
      conn.setAutoCommit(true);
    }
    check(AwakeningProgressionDao.readTierAttackPower(db, 10L) == 2000L, "TierAttackPower persisted");
    AwakeningProgressionDao.State unlocked = AwakeningProgressionDao.read(db, 10L);
    check(unlocked.awakened() && unlocked.overcome() && unlocked.awakeningPoints() == 3,
        "awakening/overcome/points persisted via quest reward");

    // Learn TierAttackPower + BeAwakenToLearn skill
    SkillLearningDao.Change tierAwaken =
        skills.learn(
            10L,
            new SkillActionCodec.Request(0, List.of(target("SK_TIER_REQ", 1), target("SK_AWAKEN_REQ", 1))));
    check(tierAwaken.oldSp() == 17 && tierAwaken.newSp() == 13, "tier and awaken-req skills learned");

    // Learn Awakening skill costing 1 SP + 2 awakening points
    SkillLearningDao.Change awakeningLearn =
        skills.learn(10L, new SkillActionCodec.Request(0, List.of(target("SK_AWAKENING", 1))));
    check(awakeningLearn.oldSp() == 13 && awakeningLearn.newSp() == 12, "awakening skill SP deducted");
    check(AwakeningProgressionDao.read(db, 10L).awakeningPoints() == 1,
        "awakening points deducted from 3 to 1");

    // Insufficient awakening points (needs 2, only 1 left) -> Rejected(1) with full rollback
    expectSkillRejected(skills, 10L, "SK_AWAKENING_2", 1, "insufficient awakening points rejected");
    check(readSp(db, 10L) == 12, "SP untouched after insufficient awakening points rollback");
    check(AwakeningProgressionDao.read(db, 10L).awakeningPoints() == 1,
        "awakening points untouched after rollback");

    // Learn Overcome skill
    SkillLearningDao.Change overcomeLearn =
        skills.learn(10L, new SkillActionCodec.Request(0, List.of(target("SK_OVERCOME", 1))));
    check(overcomeLearn.oldSp() == 12 && overcomeLearn.newSp() == 10, "overcome skill learned");
    check(readSpendingCount(db, 10L) == 5, "all 5 learned skills recorded in character_skill_spending");

    // Verify SpecialAttackStateService Connection overload inside transaction
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      SpecialAttackStateService.setAwakened(conn, 12, true);
      conn.commit();
      conn.setAutoCommit(true);
    }
    check(AwakeningProgressionDao.read(db, 12L).awakened(),
        "SpecialAttackStateService.setAwakened(Connection) persisted");
  }

  @SuppressWarnings("unchecked")
  private static void verifySceneProjection(Database db) throws Exception {
    ServerConfig config = ServerConfig.load();
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    try (GameContext ctx = ctor.newInstance(config, db)) {
      RoleBusinessFrames frames = new RoleBusinessFrames(ctx);
      RoleBusinessFrames.Scene scene =
          new RoleBusinessFrames.Scene(
              1001, 1, 1, "player", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, 42, true, true);

      // Awakened character (id=10)
      Packet awakenedPkt = frames.scenePlayer(snapshotFor(10L, "AwakenedHero", 3, "BERSERKER_EX"), scene);
      NativeWireCodec.Decoded decodedAwakened = RoleScenePlayerNativeCodec.decode(awakenedPkt.body());
      Map<String, Object> playerAwakened = (Map<String, Object>) decodedAwakened.values().get("Player");
      check(Long.valueOf(2000L).equals(playerAwakened.get("TierAttackPower")),
          "scenePlayer TierAttackPower=2000");
      check(Long.valueOf(1L).equals(playerAwakened.get("IsAwaken")), "scenePlayer IsAwaken=1");
      check(Long.valueOf(1L).equals(playerAwakened.get("IsOvercome")), "scenePlayer IsOvercome=1");
      List<Map<String, Object>> pts =
          (List<Map<String, Object>>) playerAwakened.get("AwakeningPoints");
      check(pts != null && !pts.isEmpty() && Long.valueOf(1L).equals(pts.get(0).get("Value")),
          "scenePlayer AwakeningPoints[0]=1");

      // Unawakened character (id=11)
      Packet freshPkt = frames.scenePlayer(snapshotFor(11L, "FreshHero", 1, "WARRIOR"), scene);
      NativeWireCodec.Decoded decodedFresh = RoleScenePlayerNativeCodec.decode(freshPkt.body());
      Map<String, Object> playerFresh = (Map<String, Object>) decodedFresh.values().get("Player");
      check(Long.valueOf(0L).equals(playerFresh.get("TierAttackPower")),
          "unawakened scenePlayer TierAttackPower=0");
      check(Long.valueOf(0L).equals(playerFresh.get("IsAwaken")), "unawakened scenePlayer IsAwaken=0");
      check(Long.valueOf(0L).equals(playerFresh.get("IsOvercome")),
          "unawakened scenePlayer IsOvercome=0");
      List<Map<String, Object>> freshPts =
          (List<Map<String, Object>>) playerFresh.get("AwakeningPoints");
      check(freshPts != null && !freshPts.isEmpty() && Long.valueOf(0L).equals(freshPts.get(0).get("Value")),
          "unawakened scenePlayer AwakeningPoints[0]=0");
    }
  }

  private static RoleBusinessFrames.Snapshot snapshotFor(
      long id, String name, int classId, String classCode) {
    CharacterDao.Character ch =
        new CharacterDao.Character(
            id, 1L, 0, name, classId, 70, 0L, 0L, 0L, new int[0], new int[0]);
    Map<String, Object> dynamic = RoleProtocolDefaults.dynamic();
    Map<String, Object> customizing =
        Map.of("CustomizingPartDatas", List.of(), "SelectedSkinColorIndex", 0L);
    List<Map<String, Object>> emptySkills =
        RoleProtocolDefaults.skillSetKeys().stream()
            .map(k -> Map.<String, Object>of("Key", (long) k, "Value", List.of()))
            .toList();
    return new RoleBusinessFrames.Snapshot(
        "fixture-account",
        ch,
        new EquipmentSnapshot(id, List.of(), ""),
        classCode,
        "WARRIOR",
        "Idle",
        10000L + id,
        Map.of(),
        dynamic,
        customizing,
        Map.of("MaxHp", 1000.0, "MaxMp", 500.0),
        emptySkills,
        List.of(),
        RoleProtocolDefaults.etc(),
        new VipEffectsDao.Active(0, "NONE", false, Map.of()));
  }

  private static SkillActionCodec.Target target(String skillId, int level) {
    return new SkillActionCodec.Target(SkillInstanceDao.hash(skillId), level, 0);
  }

  private static void expectIllegalArg(SqlRunnable action, String label) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      check(true, label);
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + label);
  }

  private static void expectSkillRejected(
      SkillLearningDao dao, long charId, String skillId, int expectedCode, String label) {
    try {
      dao.learn(charId, new SkillActionCodec.Request(0, List.of(target(skillId, 1))));
    } catch (SkillLearningDao.Rejected rejected) {
      check(rejected.result == expectedCode, label + " (got code " + rejected.result + ")");
      return;
    }
    throw new AssertionError("Expected SkillLearningDao.Rejected(" + expectedCode + "): " + label);
  }

  private static int readSp(Database db, long charId) throws Exception {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT skill_points FROM character_progression WHERE character_id=?")) {
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static int readSpendingCount(Database db, long charId) throws Exception {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT COUNT(*) FROM character_skill_spending WHERE character_id=?")) {
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("FAILED: " + label);
    }
    checks++;
  }

  @FunctionalInterface
  private interface SqlRunnable {
    void run() throws Exception;
  }

  private static void installSchema(Statement st) throws Exception {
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
        INSERT INTO SkillPointInfo VALUES(1,'BERSERKER'),(2,'BERSERKER_EX');
        INSERT INTO SkillPointPerLevelInfo VALUES(1,'SkillPointInfo','1','(2, 70)',0),(2,'SkillPointInfo','2','(2, 70)',0);
        CREATE TABLE character_skill(character_id INT,skill_id TEXT,level INT,source TEXT,slot_order INT,created_at TEXT,
          updated_at TEXT,PRIMARY KEY(character_id,skill_id));
        CREATE TABLE character_protocol_skill(oid INTEGER PRIMARY KEY,character_id INT,skill_id TEXT,catalapis_consume_count INT,
          bonus_point INT DEFAULT 0,bonus_cooldown REAL DEFAULT 0,overclock_point INT DEFAULT 0,UNIQUE(character_id,skill_id));
        CREATE TABLE character_skill_spending(character_id INT,skill_id TEXT,old_level INT,new_level INT,sp_cost INT);
        CREATE TABLE character_skill_event(serial INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,
          skill_id TEXT NOT NULL,event_id TEXT NOT NULL,UNIQUE(character_id,skill_id,event_id));
        CREATE TABLE OverrideSkillInfo(row_id INT,_parent_table TEXT,_parent_row_id TEXT,SkillLevelRange TEXT,SpToLearn INT);
        CREATE TABLE PrecedingSkill(row_id INT,_parent_table TEXT,_parent_row_id TEXT,SkillId TEXT,Level INT);
        CREATE TABLE EventOptionInfo(row_id INT,_parent_table TEXT,_parent_row_id TEXT,SkillLevelRange TEXT,EventOptionIds TEXT,Id TEXT);
        CREATE TABLE quest_rule_definition(quest_id TEXT PRIMARY KEY,category TEXT,level INT,definition_xml TEXT);
        CREATE TABLE character_quest(character_id INT,quest_id TEXT,state TEXT);
        CREATE TABLE character_promotion_skill_backup(character_id INT,quest_id TEXT,skill_id TEXT,level INT,source TEXT,slot_order INT);
        CREATE TABLE character_promotion_sp_backup(character_id INT,quest_id TEXT,old_sp INT,new_sp INT);
        CREATE TABLE promotion_default_quick_slot(class_id TEXT,skill_id TEXT,slot INT);
        CREATE TABLE character_item_quick_slot(character_id INTEGER NOT NULL,skill_tab INTEGER NOT NULL DEFAULT 0,slot INTEGER NOT NULL,item_id TEXT NOT NULL,PRIMARY KEY(character_id,skill_tab,slot));
        CREATE TABLE character_class_change(character_id INT,quest_id TEXT,old_class TEXT,new_class TEXT);
        CREATE TABLE character_quest_permanent_stat(character_id INTEGER NOT NULL,status_key TEXT NOT NULL,value INTEGER NOT NULL,PRIMARY KEY(character_id,status_key));
        CREATE TABLE character_quest_title(character_id INTEGER,title_id TEXT,source_quest TEXT,PRIMARY KEY(character_id,title_id));
        CREATE TABLE character_quest_equip_unlock(character_id INTEGER,equip_part TEXT,source_quest TEXT,PRIMARY KEY(character_id,equip_part));
        CREATE TABLE role_protocol_status_type(status_key TEXT PRIMARY KEY,status_type TEXT);
        CREATE TABLE role_protocol_actor_status_default(status_key TEXT PRIMARY KEY,status_type TEXT,value TEXT);
        CREATE TABLE class_actor_status_default(class_id TEXT,status_key TEXT,status_type TEXT,value TEXT);
        CREATE TABLE vip_scene_step_enum(tier TEXT PRIMARY KEY,wire_value INTEGER);
        CREATE TABLE character_title_slot(character_id INTEGER,slot INTEGER,title_id TEXT,PRIMARY KEY(character_id,slot));
        INSERT INTO vip_scene_step_enum VALUES('NONE',0);
        INSERT INTO role_protocol_status_type VALUES('MaxHp','Int64'),('MaxMp','Int64');
        INSERT INTO game_character VALUES(10,70,2,''),(11,15,1,'');
        INSERT INTO character_progression(character_id,skill_points) VALUES(10,20),(11,5);
        INSERT INTO ClassInfo VALUES
          (1,'WARRIOR','1','WARRIOR','true',''),
          (2,'BERSERKER','2','WARRIOR','false',''),
          (3,'BERSERKER_EX','3','WARRIOR','false',''),
          (4,'THIEF_ADV','4','THIEF','false','');
        INSERT INTO Skill(row_id,Id,OwnerClassType,UsableClassTypeList,SkillDetailInfo_MaxLevel,
          SkillDetailInfo_MinLevelToLearn,SkillDetailInfo_LearnInterval,SkillDetailInfo_LimitedLevel,
          SkillDetailInfo_SpToLearn,IncompatibleSkills,BeAwakenToLearn,IsAwakeningSkill,
          IsDeadlySkill,IsOvercome,SkillDetailInfo_AwakeningPointToLearn,SkillDetailInfo_TierAttackPowerToLearn) VALUES
          (1,'SK_EX_DEADLY','BERSERKER_EX','',5,50,2,0,3,'','false','false','true','false',0,0),
          (2,'SK_AWAKEN_REQ','BERSERKER_EX','',5,65,2,0,2,'','true','false','false','false',0,0),
          (3,'SK_AWAKENING','BERSERKER_EX','',5,65,2,0,1,'','false','true','false','false',2,0),
          (4,'SK_AWAKENING_2','BERSERKER_EX','',5,65,2,0,1,'','false','true','false','false',2,0),
          (5,'SK_OVERCOME','BERSERKER_EX','',5,70,2,0,2,'','false','false','false','true',0,0),
          (6,'SK_TIER_REQ','BERSERKER_EX','',5,65,2,0,2,'','false','false','false','false',0,1500);
        INSERT INTO quest_rule_definition VALUES
          ('Q_SECOND_PROMO','CLASS',65,'<item><AcceptCondition><Classes><item value="BERSERKER"/></Classes></AcceptCondition><CompleteReward><ChangeClass value="BERSERKER_EX"/></CompleteReward></item>'),
          ('Q_CROSS_FAMILY','CLASS',65,'<item><AcceptCondition><Classes><item value="BERSERKER"/></Classes></AcceptCondition><CompleteReward><ChangeClass value="THIEF_ADV"/></CompleteReward></item>'),
          ('Q_REVERT_BASE','CLASS',65,'<item><AcceptCondition><Classes><item value="BERSERKER"/></Classes></AcceptCondition><CompleteReward><ChangeClass value="WARRIOR"/></CompleteReward></item>'),
          ('Q_REPLAY_SAME','CLASS',65,'<item><AcceptCondition><Classes><item value="BERSERKER_EX"/></Classes></AcceptCondition><CompleteReward><ChangeClass value="BERSERKER_EX"/></CompleteReward></item>')
        """;
    for (String statement : sql.split(";")) {
      if (!statement.isBlank()) {
        st.execute(statement);
      }
    }
  }
}
