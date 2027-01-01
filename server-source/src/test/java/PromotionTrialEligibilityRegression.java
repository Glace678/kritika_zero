/* 【模块职责】用隔离 SQLite 库与 EmbeddedChannel 验证转职试炼召唤入口的角色职业与任务资格门控。
 * 【上游入口与下游输出】调用 CharacterPromotionDao.canSummonTrialTrainer、grant 与 PromotionTrialSync.createNpc。
 * 【线程模型与不变量】所有夹具数据写入临时目录 SQLite；不读写仓库内玩家存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】增减门控条件时同步核对 6 类放行/拦截场景与 0x6D54 帧输出。
 */

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.PromotionTrialSync;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class PromotionTrialEligibilityRegression {
  private static final String STAGE = "FixtureTrial";
  private static final String MENTOR = "FixtureMentor";
  private static final String TRAINER = "FixtureTrainer";
  private static final String QUEST = "FixturePromotion";
  private static final String PRIOR_QUEST = "FixturePriorQuest";
  private static final int MENTOR_SERIAL = 2001;
  private static final int OPCODE_CREATE_NPC = 27988;

  private static final String RULE_XML = """
      <item><AcceptNpc value="FixtureTrainer"/><CompleteNpc value="FixtureTrainer"/>
        <AcceptCondition>
          <Classes><item value="FixtureBase"/></Classes>
          <PrecedingQuests><item value="FixturePriorQuest"/></PrecedingQuests>
        </AcceptCondition>
        <StageIds><item value="FixtureTrial"/></StageIds>
        <CompleteReward><ChangeClass value="FixtureAdvanced"/></CompleteReward>
      </item>
      """;

  public static void main(String[] args) throws Exception {
    Path base = args.length > 0 ? Path.of(args[0]) : Path.of(System.getProperty("java.io.tmpdir"));
    Path workDir = Files.createTempDirectory(base.toRealPath(), "promotion-trial-gate-");
    Path dbPath = workDir.resolve("trial-gate.sqlite");
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.frame.mode", "framed");
    System.setProperty("singleplayer.rebalance.enabled", "true");

    Database db = openFixtureDb(dbPath);
    ServerConfig config = ServerConfig.load();
    try (GameContext ctx = newGameContext(config, db)) {
      var dao = new CharacterPromotionDao(db);
      verifyEligibleBaseClass(ctx, db, dao);
      verifyPromotedCharacterRejected(ctx, db, dao);
      verifyCrossClassFamilyRejected(ctx, dao);
      verifyUnderLevelRejected(ctx, dao);
      verifyCompletedQuestRejected(ctx, db, dao);
      verifyNonTrialMentorRejected(ctx);
      System.out.println("PASS PromotionTrialEligibilityRegression: 6/6 scenarios verified");
    } finally {
      db.close();
    }
  }

  private static void verifyEligibleBaseClass(
      GameContext ctx, Database db, CharacterPromotionDao dao) throws Exception {
    // 1a. 无 character_quest 记录但前置任务未完成 -> 拒绝
    check(!dao.canSummonTrialTrainer(101, STAGE, MENTOR, TRAINER),
        "missing preceding quest must be rejected");
    assertSummonRejected(ctx, 101, true, "missing preceding quest 0x3BB9");

    // 1b. 无 character_quest 记录且前置任务已完成（AcceptNpc=FixtureTrainer）-> 放行
    exec(db, "INSERT INTO character_quest_history(character_id,quest_id) VALUES(101,'" + PRIOR_QUEST + "')");
    check(dao.canSummonTrialTrainer(101, STAGE, MENTOR, TRAINER),
        "unaccepted quest with completed preceding quest must pass");
    assertSummonAllowed(ctx, 101, "unaccepted quest with completed preceding quest");

    // 1c. character_quest 为 AVAILABLE / ACCEPTED / COMPLETABLE -> 均放行
    exec(db, "INSERT INTO character_quest(character_id,quest_id,state) VALUES(101,'" + QUEST + "','AVAILABLE')");
    check(dao.canSummonTrialTrainer(101, STAGE, MENTOR, TRAINER), "AVAILABLE quest must pass");

    exec(db, "UPDATE character_quest SET state='ACCEPTED' WHERE character_id=101 AND quest_id='" + QUEST + "'");
    check(dao.canSummonTrialTrainer(101, STAGE, MENTOR, TRAINER), "ACCEPTED quest must pass");
    assertSummonAllowed(ctx, 101, "ACCEPTED quest");

    exec(db, "UPDATE character_quest SET state='COMPLETABLE' WHERE character_id=101 AND quest_id='" + QUEST + "'");
    check(dao.canSummonTrialTrainer(101, STAGE, MENTOR, TRAINER), "COMPLETABLE quest must pass");

    // 1d. 非有效状态（例如 COMPLETED 残留）-> 拒绝
    exec(db, "UPDATE character_quest SET state='COMPLETED' WHERE character_id=101 AND quest_id='" + QUEST + "'");
    check(!dao.canSummonTrialTrainer(101, STAGE, MENTOR, TRAINER), "non-active quest state must be rejected");
    exec(db, "UPDATE character_quest SET state='ACCEPTED' WHERE character_id=101 AND quest_id='" + QUEST + "'");
  }

  private static void verifyPromotedCharacterRejected(
      GameContext ctx, Database db, CharacterPromotionDao dao) throws Exception {
    try (Connection connection = db.open()) {
      connection.setAutoCommit(false);
      try {
        var change = CharacterPromotionDao.grant(connection, 101, QuestRulesDao.find(connection, QUEST));
        check(change != null && "FixtureAdvanced".equals(change.newClass()), "promotion grant succeeded");
        connection.commit();
      } catch (Exception failure) {
        connection.rollback();
        throw failure;
      } finally {
        connection.setAutoCommit(true);
      }
    }
    check(!dao.canSummonTrialTrainer(101, STAGE, MENTOR, TRAINER),
        "promoted character must be rejected");
    assertSummonRejected(ctx, 101, true, "promoted character 0x3BB9");
  }

  private static void verifyCrossClassFamilyRejected(GameContext ctx, CharacterPromotionDao dao) {
    check(!dao.canSummonTrialTrainer(102, STAGE, MENTOR, TRAINER),
        "other base class family must be rejected");
    assertSummonRejected(ctx, 102, true, "cross-class family 0x3BB9");
  }

  private static void verifyUnderLevelRejected(GameContext ctx, CharacterPromotionDao dao) {
    check(!dao.canSummonTrialTrainer(103, STAGE, MENTOR, TRAINER),
        "under-level base class must be rejected");
    assertSummonRejected(ctx, 103, true, "under-level 0x3BB9");
  }

  private static void verifyCompletedQuestRejected(
      GameContext ctx, Database db, CharacterPromotionDao dao) throws Exception {
    check(dao.canSummonTrialTrainer(104, STAGE, MENTOR, TRAINER),
        "eligible character 104 passes before completion");
    exec(db, "INSERT INTO character_quest_history(character_id,quest_id) VALUES(104,'" + QUEST + "')");
    check(!dao.canSummonTrialTrainer(104, STAGE, MENTOR, TRAINER),
        "completed promotion quest must be rejected");
    assertSummonRejected(ctx, 104, true, "completed quest 0x3BB9");
  }

  private static void verifyNonTrialMentorRejected(GameContext ctx) {
    // 角色 105 完全符合基础职业与任务资格，但 master 未标记为 trialMentor -> 必须拒绝
    assertSummonRejected(ctx, 105, false, "non-trial mentor master");
    // 角色 ID 非法（<= 0）-> 必须拒绝
    assertSummonRejected(ctx, 0, true, "invalid characterId");
    // 标记为试炼导师后 -> 正常放行
    assertSummonAllowed(ctx, 105, "marked trial mentor for eligible character 105");
  }

  private static void assertSummonAllowed(GameContext ctx, int characterId, String label) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = trialSession(ctx, channel, characterId, true);
      PromotionTrialSync.createNpc(ctx, session, summonPayload(MENTOR_SERIAL, 1, TRAINER));
      check(session.hasQuestNpc(TRAINER), label + ": trainer must be registered in questNpcs");
      ByteBuf frame = channel.readOutbound();
      check(frame != null, label + ": expected 0x6D54 packet");
      try {
        check(readOpcode(frame) == OPCODE_CREATE_NPC, label + ": expected opcode 0x6D54");
      } finally {
        frame.release();
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void assertSummonRejected(
      GameContext ctx, int characterId, boolean markMentor, String label) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = trialSession(ctx, channel, characterId, markMentor);
      PromotionTrialSync.createNpc(ctx, session, summonPayload(MENTOR_SERIAL, 1, TRAINER));
      check(!session.hasQuestNpc(TRAINER), label + ": trainer must NOT be registered in questNpcs");
      ByteBuf frame = channel.readOutbound();
      if (frame != null) {
        frame.release();
        throw new AssertionError(label + ": unexpected outbound packet");
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static Session trialSession(
      GameContext ctx, EmbeddedChannel channel, int characterId, boolean markMentor) {
    Session session = new Session("trial-gate-" + characterId, channel, Stage.GAME);
    if (characterId > 0) {
      var role = ctx.characters().findByLoginAndName("trial_tester", "Char" + characterId);
      check(role != null && role.id() == characterId, "fixture character missing: " + characterId);
      session.account("trial_tester");
      session.accountId(10L);
      session.selectCharacter(role);
    }
    session.playerSerial(characterId > 0 ? characterId : 999);
    session.currentStage(STAGE);
    session.villageEntry(false);
    session.questNpc(MENTOR_SERIAL, MENTOR);
    if (markMentor) {
      session.trialMentor(MENTOR_SERIAL);
    }
    return session;
  }

  private static byte[] summonPayload(int master, int request, String npc) {
    return new PacketWriter()
        .u32(master)
        .u32(request)
        .bytes(RoleListBuilder.wstr(npc))
        .u32(Float.floatToRawIntBits(1.0F))
        .u32(Float.floatToRawIntBits(0.0F))
        .u32(Float.floatToRawIntBits(2.0F))
        .u32(Float.floatToRawIntBits(0.0F))
        .u32(Float.floatToRawIntBits(0.0F))
        .u32(Float.floatToRawIntBits(1.0F))
        .bytes(RoleListBuilder.wstr("PLAYER"))
        .u8(0)
        .u8(0)
        .u8(0)
        .u8(0)
        .u8(0)
        .bytes(RoleListBuilder.wstr("Stand"))
        .u32(1)
        .bytes(new byte[3])
        .toByteArray();
  }

  private static int readOpcode(ByteBuf frame) {
    check(frame.readableBytes() >= 6, "frame too short");
    return frame.getUnsignedShortLE(4);
  }

  private static Database openFixtureDb(Path dbPath) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    try (Connection connection = db.open();
        Statement sql = connection.createStatement()) {
      installPromotionTables(sql);
      seedFixtureData(connection, sql);
    }
    return db;
  }

  private static void installPromotionTables(Statement sql) throws Exception {
    String ddl = """
        CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY,
          skill_points INT DEFAULT 0,updated_at TEXT DEFAULT CURRENT_TIMESTAMP);
        CREATE TABLE IF NOT EXISTS character_skill(character_id INT,skill_id TEXT,level INT,source TEXT,
          slot_order INT,created_at TEXT,updated_at TEXT,PRIMARY KEY(character_id,skill_id));
        CREATE TABLE IF NOT EXISTS ClassInfo(row_id INT,Id TEXT,ClassType TEXT,ActionListId TEXT,
          IsCreateableClass TEXT,DefaultSkills TEXT);
        CREATE TABLE IF NOT EXISTS Skill(row_id INT,Id TEXT,OwnerClassType TEXT,UsableClassTypeList TEXT,
          SkillDetailInfo_MaxLevel INT,SkillDetailInfo_MinLevelToLearn INT,SkillDetailInfo_LearnInterval INT,
          SkillDetailInfo_LimitedLevel INT,SkillDetailInfo_SpToLearn INT,SkillDetailInfo_AutoLearnSkillLevel INT,
          SkillType TEXT);
        CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT,enabled INT);
        CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY,category TEXT,level INT,definition_xml TEXT);
        CREATE TABLE IF NOT EXISTS character_promotion_skill_backup(character_id INT,quest_id TEXT,skill_id TEXT,level INT,source TEXT,slot_order INT);
        CREATE TABLE IF NOT EXISTS character_promotion_sp_backup(character_id INT,quest_id TEXT,old_sp INT,new_sp INT);
        CREATE TABLE IF NOT EXISTS promotion_default_quick_slot(class_id TEXT,skill_id TEXT,slot INT);
        CREATE TABLE IF NOT EXISTS character_item_quick_slot(character_id INTEGER NOT NULL,
          skill_tab INTEGER NOT NULL DEFAULT 0,slot INTEGER NOT NULL,item_id TEXT NOT NULL,
          PRIMARY KEY(character_id,skill_tab,slot));
        CREATE TABLE IF NOT EXISTS character_class_change(character_id INT,quest_id TEXT,old_class TEXT,new_class TEXT);
        CREATE TABLE IF NOT EXISTS promotion_local_npc(quest_id TEXT,stage_id TEXT,npc_id TEXT,source TEXT);
        CREATE TABLE IF NOT EXISTS promotion_trial_mentor(stage_id TEXT,npc_id TEXT,trainer_id TEXT,source TEXT);
        CREATE TABLE IF NOT EXISTS Npc(row_id INT,Id TEXT,_parent_type TEXT,RaceId TEXT,ClassType TEXT,
          Rank TEXT,Ignorable TEXT,DeltaLevel INT,Level INT,AiScript TEXT,HpGaugeLine TEXT);
        CREATE TABLE IF NOT EXISTS npc_vital_default(npc_id TEXT,hit_counter INT,absolute_hp INT,
          hp_rate REAL,little_hp REAL);
        CREATE TABLE IF NOT EXISTS SkillPointInfo(row_id INT,Id TEXT);
        CREATE TABLE IF NOT EXISTS SkillPointPerLevelInfo(row_id INT,_parent_table TEXT,
          _parent_row_id TEXT,LevelRange TEXT,GainSkillPoint INT)
        """;
    for (String stmt : ddl.split(";")) {
      if (!stmt.isBlank()) {
        sql.execute(stmt);
      }
    }
  }

  private static void seedFixtureData(Connection connection, Statement sql) throws Exception {
    String inserts = """
        INSERT INTO account(id,login,password_hash) VALUES(10,'trial_tester','');
        INSERT INTO ClassInfo VALUES
          (1,'FixtureBase','1','FixtureBase','true',''),
          (2,'FixtureAdvanced','2','FixtureBase','false','FixtureSkill'),
          (3,'FixtureOtherBase','3','FixtureOtherBase','true','');
        INSERT INTO Skill(row_id,Id,OwnerClassType,SkillDetailInfo_MaxLevel,SkillDetailInfo_MinLevelToLearn,
          SkillDetailInfo_LearnInterval,SkillDetailInfo_SpToLearn) VALUES(1,'FixtureSkill','FixtureBase',8,1,0,1);
        INSERT INTO SkillPointInfo VALUES(1,'FixtureBase'),(2,'FixtureAdvanced');
        INSERT INTO SkillPointPerLevelInfo VALUES
          (1,'SkillPointInfo','1','(1, 70)',2),
          (2,'SkillPointInfo','2','(1, 70)',2);
        INSERT INTO promotion_trial_mentor VALUES('FixtureTrial','FixtureMentor','FixtureTrainer','test');
        INSERT INTO promotion_local_npc VALUES('FixturePromotion','FixtureTrial','FixtureTrainer','test');
        INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES
          (101,10,0,'Char101',1,15,0),
          (102,10,1,'Char102',3,15,0),
          (103,10,2,'Char103',1,14,0),
          (104,10,3,'Char104',1,15,0),
          (105,10,4,'Char105',1,15,0);
        INSERT INTO character_progression(character_id,skill_points) VALUES
          (101,5),(102,5),(103,5),(104,5),(105,5);
        INSERT INTO character_quest(character_id,quest_id,state) VALUES
          (102,'FixturePromotion','ACCEPTED'),
          (103,'FixturePromotion','ACCEPTED'),
          (104,'FixturePromotion','ACCEPTED'),
          (105,'FixturePromotion','ACCEPTED')
        """;
    for (String stmt : inserts.split(";")) {
      if (!stmt.isBlank()) {
        sql.execute(stmt);
      }
    }
    try (var ps = connection.prepareStatement("INSERT INTO quest_rule_definition VALUES(?,?,?,?)")) {
      ps.setString(1, QUEST);
      ps.setString(2, "CLASS");
      ps.setInt(3, 15);
      ps.setString(4, RULE_XML);
      ps.executeUpdate();
    }
  }

  private static GameContext newGameContext(ServerConfig config, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void exec(Database db, String statement) throws Exception {
    try (Connection connection = db.open();
        Statement sql = connection.createStatement()) {
      sql.execute(statement);
    }
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
