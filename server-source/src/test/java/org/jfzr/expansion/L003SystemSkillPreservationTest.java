/* 【模块职责】隔离 SQLite 端到端验证 L003 切职完整保留全部跨职业系统技能、精确剥离非系统技能、账本零虚假退点及 0x1AA5 帧对齐。
 * 【上游入口与下游输出】独立运行于临时目录；驱动 L003SkillMigrationEngine 与 L003PostCommitSync 并解码 0x1AA5 下发帧。
 * 【线程模型与不变量】单线程隔离库；不触碰真实存档，测试结束释放 EmbeddedChannel 并关闭 P12 批量写引擎。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L003 技能剥离、账本反算或提交后同步逻辑后必须运行本回归测试。
 */

package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.SkillActionsMigration;
import org.jfzr.data.dao.AwakeningProgressionDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.ClassSkillDao;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.expansion.l003.L003PostCommitSync;
import org.jfzr.expansion.l003.L003SkillMigrationEngine;
import org.jfzr.expansion.l003.L003SkillMigrationEngine.Request;
import org.jfzr.expansion.l003.L003SkillMigrationEngine.Result;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L003SystemSkillPreservationTest {
  private static final int CLASS_BERSERKER = 2;
  private static final int CLASS_SWORD_DEMON = 3;
  private static final List<String> SYSTEM_SKILLS =
      List.of("RoleSkill_Dash", "BurstCharge", "NormalAtkMastery", "NonOvercomeMastery");
  private static final List<String> REMOVED_NON_SYSTEM_SKILLS =
      List.of("BK_ACTIVE_SLASH", "BK_AWAKEN_FURY", "RoleSkillXFake");

  private static int checks = 0;

  private L003SystemSkillPreservationTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l003-sys-skill-");
    Path dbPath = tempDir.resolve("l003-sys.db");
    Path resDir =
        Files.isDirectory(Path.of("resource-minimal"))
            ? Path.of("resource-minimal")
            : Path.of("../resource-minimal");
    ServerConfig config = buildConfig(dbPath, resDir);

    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      installStaticTablesAndSeed(db);
      SkillActionsMigration.apply(db);

      try (GameContext ctx = createGameContext(config, db)) {
        long accountId = ctx.accounts().findOrCreate("l003_sys_acc", "").id();
        CharacterDao.Character character =
            ctx.characters().create(accountId, 0, "SysSkillHero", CLASS_BERSERKER);
        long cid = character.id();

        Map<String, Integer> expectedSystemLevels =
            Map.of(
                "RoleSkill_Dash", 1,
                "BurstCharge", 3,
                "NormalAtkMastery", 5,
                "NonOvercomeMastery", 2);
        Map<String, Long> systemOidsBefore = seedCharacterSkillsAndLedger(db, cid, expectedSystemLevels);

        Result result =
            new L003SkillMigrationEngine(db)
                .migrate(new Request(cid, CLASS_BERSERKER, CLASS_SWORD_DEMON, 6100L, "sys-uid-1"));

        verifySystemSkillsPreserved(db, cid, expectedSystemLevels, systemOidsBefore, result);
        verifyNonSystemSkillsStripped(db, cid, result);
        verifyLedgerRefundAndWatermark(db, cid, result);
        verifyPostCommitSkillLevelFrames(ctx, character, result);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }

    System.out.println(
        "[PASS] 4 system skills preserved across 3 tables & excluded from removedSkills: "
            + SYSTEM_SKILLS);
    System.out.println(
        "[PASS] Non-system & RoleSkillXFake stripped across 3 tables & listed in removedSkills: "
            + REMOVED_NON_SYSTEM_SKILLS);
    System.out.println(
        "[PASS] Ledger SP/AP refund excludes system skills (no spurious refund) & advances watermark");
    System.out.println(
        "[PASS] L003PostCommitSync emitted zero 0x1AA5 level=0 frames for system skills");
    System.out.println("L003SystemSkillPreservationTest PASS (" + checks + " checks)");
  }

  private static void verifySystemSkillsPreserved(
      Database db,
      long cid,
      Map<String, Integer> expectedLevels,
      Map<String, Long> oidsBefore,
      Result result)
      throws SQLException {
    for (String skillId : SYSTEM_SKILLS) {
      check(ClassSkillDao.isSystemSkill(skillId), "ClassSkillDao.isSystemSkill true for " + skillId);
      check(
          readSkillLevel(db, cid, skillId) == expectedLevels.get(skillId),
          "character_skill preserved with exact level for " + skillId);
      long oidAfter = readProtocolOid(db, cid, skillId);
      check(
          oidAfter == oidsBefore.get(skillId) && oidAfter > 0L,
          "character_protocol_skill preserved with unchanged OID for " + skillId);
      check(
          countRows(
                  db,
                  "SELECT COUNT(*) FROM character_skill_event WHERE character_id=? AND skill_id=?",
                  cid,
                  skillId)
              == 1,
          "character_skill_event preserved for " + skillId);
      check(
          !result.removedSkills().contains(skillId),
          "Result.removedSkills() excludes system skill " + skillId);
    }
  }

  private static void verifyNonSystemSkillsStripped(Database db, long cid, Result result)
      throws SQLException {
    for (String skillId : REMOVED_NON_SYSTEM_SKILLS) {
      check(
          !ClassSkillDao.isSystemSkill(skillId),
          "ClassSkillDao.isSystemSkill false for " + skillId);
      check(
          countRows(
                  db,
                  "SELECT COUNT(*) FROM character_skill WHERE character_id=? AND skill_id=?",
                  cid,
                  skillId)
              == 0,
          "character_skill stripped for " + skillId);
      check(
          countRows(
                  db,
                  "SELECT COUNT(*) FROM character_protocol_skill WHERE character_id=? AND skill_id=?",
                  cid,
                  skillId)
              == 0,
          "character_protocol_skill stripped for " + skillId);
      check(
          countRows(
                  db,
                  "SELECT COUNT(*) FROM character_skill_event WHERE character_id=? AND skill_id=?",
                  cid,
                  skillId)
              == 0,
          "character_skill_event stripped for " + skillId);
      check(
          result.removedSkills().contains(skillId),
          "Result.removedSkills() contains non-system skill " + skillId);
    }
  }

  private static void verifyLedgerRefundAndWatermark(Database db, long cid, Result result)
      throws Exception {
    // Non-system spending after watermark (id > 1):
    // BK_ACTIVE_SLASH: 6 SP, 0 AP
    // BK_AWAKEN_FURY: 3 SP, 3 * 2 = 6 AP
    // RoleSkillXFake: 2 SP, 0 AP
    // System spending (BurstCharge 5 SP, NormalAtkMastery 4 SP, NonOvercomeMastery 3 SP, RoleSkill_Dash 2 SP)
    // must NOT be refunded.
    check(
        result.spBefore() == 20 && result.spRefunded() == 11 && result.spAfter() == 31,
        "SP refund excludes system skills (20 + 11 = 31), got "
            + result.spBefore()
            + "+"
            + result.spRefunded()
            + "="
            + result.spAfter());
    check(
        result.apBefore() == 4 && result.apRefunded() == 6 && result.apAfter() == 10,
        "AP refund excludes system skills (4 + 6 = 10), got "
            + result.apBefore()
            + "+"
            + result.apRefunded()
            + "="
            + result.apAfter());
    check(readSp(db, cid) == 31, "Persisted SP equals 31");
    check(AwakeningProgressionDao.read(db, cid).awakeningPoints() == 10, "Persisted AP equals 10");
    long maxSpendingId = readMaxSpendingId(db, cid);
    check(
        result.resetMarkLastId() == maxSpendingId && maxSpendingId > 1L,
        "Watermark advanced to max spending id including system skill rows");
  }

  @SuppressWarnings("unchecked")
  private static void verifyPostCommitSkillLevelFrames(
      GameContext ctx, CharacterDao.Character character, Result migrationResult) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("l003-sys-post", channel, Stage.GAME);
      session.account("l003_sys_acc");
      session.selectCharacter(character);
      session.playerSerial(7001);
      session.villageEntry(true);
      session.combatPlayerHp(1000.0);

      L003PostCommitSync.SyncRequest req =
          new L003PostCommitSync.SyncRequest(
              migrationResult.oldClassCode(),
              migrationResult.newClassCode(),
              migrationResult.spBefore(),
              migrationResult.spAfter(),
              migrationResult.removedSkills(),
              migrationResult.grantedSkills(),
              List.of(),
              Map.of(),
              0,
              null,
              false,
              null,
              null,
              null,
              null,
              System.currentTimeMillis());

      L003PostCommitSync.afterCommit(ctx, session, req);

      List<Packet> packets = drain(channel);
      Set<String> levelZeroSkills = new LinkedHashSet<>();
      for (Packet pkt : packets) {
        if (pkt.opcode() != L003PostCommitSync.OP_SKILL_LEVEL) {
          continue;
        }
        NativeWireCodec.Decoded decoded =
            ActorInventoryNativeCodec.decode(L003PostCommitSync.OP_SKILL_LEVEL, pkt.body());
        List<Map<String, Object>> skills = (List<Map<String, Object>>) decoded.values().get("Skills");
        for (Map<String, Object> entry : skills) {
          Map<String, Object> value = (Map<String, Object>) entry.get("Value");
          String skillId = (String) value.get("Id");
          long level = ((Number) value.get("Level")).longValue();
          if (level == 0L) {
            levelZeroSkills.add(skillId);
          }
        }
      }

      for (String sysSkill : SYSTEM_SKILLS) {
        check(
            !levelZeroSkills.contains(sysSkill),
            "0x1AA5 level=0 NOT emitted for system skill " + sysSkill);
      }
      for (String oldSkill : REMOVED_NON_SYSTEM_SKILLS) {
        check(
            levelZeroSkills.contains(oldSkill),
            "0x1AA5 level=0 emitted for stripped non-system skill " + oldSkill);
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static Map<String, Long> seedCharacterSkillsAndLedger(
      Database db, long cid, Map<String, Integer> systemLevels) throws Exception {
    var systemOids = new LinkedHashMap<String, Long>();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("UPDATE game_character SET level=70, class_id=" + CLASS_BERSERKER + " WHERE id=" + cid);
      st.execute(
          "INSERT OR REPLACE INTO character_progression(character_id,skill_points) VALUES("
              + cid
              + ",20)");
      st.execute(
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab)"
              + " VALUES(6100,"
              + cid
              + ",0,1,96100,'ITEM_CLASS_VOUCHER',102,1,0,1)");

      for (Map.Entry<String, Integer> entry : systemLevels.entrySet()) {
        st.execute(
            "INSERT INTO character_skill(character_id,skill_id,level,source,slot_order,created_at,updated_at)"
                + " VALUES("
                + cid
                + ",'"
                + entry.getKey()
                + "',"
                + entry.getValue()
                + ",'system',NULL,'2026-01-01','2026-01-01')");
      }
      st.execute(
          "INSERT INTO character_skill(character_id,skill_id,level,source,slot_order,created_at,updated_at) VALUES"
              + "(" + cid + ",'BK_ACTIVE_SLASH',3,'learn',1,'2026-01-01','2026-01-01'),"
              + "(" + cid + ",'BK_AWAKEN_FURY',3,'learn',2,'2026-01-01','2026-01-01'),"
              + "(" + cid + ",'RoleSkillXFake',2,'learn',3,'2026-01-01','2026-01-01')");

      // Seed protocol OIDs and skill events for all 4 system skills and all 3 non-system skills
      for (Map.Entry<String, Integer> entry : systemLevels.entrySet()) {
        Map<String, Object> inst = SkillInstanceDao.value(conn, cid, entry.getKey(), entry.getValue());
        systemOids.put(entry.getKey(), (Long) inst.get("OidSkill"));
        st.execute(
            "INSERT OR REPLACE INTO character_skill_event(character_id,skill_id,event_id,serial)"
                + " VALUES(" + cid + ",'" + entry.getKey() + "','EV_" + entry.getKey() + "'," + (1000 + systemOids.size()) + ")");
      }
      SkillInstanceDao.value(conn, cid, "BK_ACTIVE_SLASH", 3);
      SkillInstanceDao.value(conn, cid, "BK_AWAKEN_FURY", 3);
      SkillInstanceDao.value(conn, cid, "RoleSkillXFake", 2);
      st.execute(
          "INSERT OR REPLACE INTO character_skill_event(character_id,skill_id,event_id,serial) VALUES"
              + "(" + cid + ",'BK_ACTIVE_SLASH','EV_BK_SLASH',2001),"
              + "(" + cid + ",'BK_AWAKEN_FURY','EV_BK_FURY',2002),"
              + "(" + cid + ",'RoleSkillXFake','EV_FAKE',2003)");

      // Historical spending before watermark (id=1) + post-watermark spending (id=2..8)
      st.execute(
          "INSERT INTO character_skill_spending(id,character_id,skill_id,old_level,new_level,sp_cost) VALUES"
              + "(1," + cid + ",'BK_ACTIVE_SLASH',0,1,99),"
              + "(2," + cid + ",'BK_ACTIVE_SLASH',0,3,6),"
              + "(3," + cid + ",'BK_AWAKEN_FURY',0,3,3),"
              + "(4," + cid + ",'RoleSkillXFake',0,2,2),"
              + "(5," + cid + ",'BurstCharge',0,3,5),"
              + "(6," + cid + ",'NormalAtkMastery',0,5,4),"
              + "(7," + cid + ",'NonOvercomeMastery',0,2,3),"
              + "(8," + cid + ",'RoleSkill_Dash',0,1,2)");
      st.execute(
          "INSERT OR REPLACE INTO character_skill_reset_mark(character_id,last_id) VALUES("
              + cid
              + ",1)");

      AwakeningProgressionDao.setAwakened(conn, cid, true);
      AwakeningProgressionDao.setAwakeningPoints(conn, cid, 4);
    }
    return systemOids;
  }

  private static void installStaticTablesAndSeed(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      String ddl = """
          CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY,
            skill_points INT,updated_at TEXT);
          CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL DEFAULT 0,
            slot_index INTEGER NOT NULL DEFAULT 0,item_serial INTEGER NOT NULL DEFAULT 0,
            item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,
            grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,
            equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,
            tab INTEGER NOT NULL DEFAULT 0);
          CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER NOT NULL,slot TEXT NOT NULL,
            equip_id INTEGER NOT NULL,source TEXT,note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP,
            instance_id INTEGER,PRIMARY KEY(character_id,slot));
          CREATE TABLE IF NOT EXISTS character_class_change(character_id INT NOT NULL,quest_id TEXT NOT NULL,
            old_class TEXT NOT NULL,new_class TEXT NOT NULL,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
            PRIMARY KEY(character_id,quest_id));
          CREATE TABLE IF NOT EXISTS character_skill(character_id INT,skill_id TEXT,level INT,source TEXT,
            slot_order INT,created_at TEXT,updated_at TEXT,PRIMARY KEY(character_id,skill_id));
          CREATE TABLE IF NOT EXISTS character_skill_growth_event(character_id INT,skill_id TEXT,
            old_level INT,new_level INT);
          CREATE TABLE IF NOT EXISTS character_protocol_skill(oid INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INT,skill_id TEXT,bonus_point INT DEFAULT 0,bonus_cooldown REAL DEFAULT 0,
            catalapis_consume_count INT DEFAULT 0,overclock_point INT DEFAULT 0,UNIQUE(character_id,skill_id));
          CREATE TABLE IF NOT EXISTS ClassInfo(row_id INT,Id TEXT,ClassType TEXT,ActionListId TEXT,
            IsCreateableClass TEXT,DefaultSkills TEXT,InitialSkills TEXT,EquipCategories TEXT DEFAULT 'WEAPON',
            BaseStatusId TEXT DEFAULT '');
          CREATE TABLE IF NOT EXISTS Skill(row_id INT,Id TEXT,OwnerClassType TEXT,UsableClassTypeList TEXT,
            SkillDetailInfo_MaxLevel INT,SkillDetailInfo_MinLevelToLearn INT,SkillDetailInfo_LearnInterval INT,
            SkillDetailInfo_LimitedLevel INT,SkillDetailInfo_SpToLearn INT,IncompatibleSkills TEXT,
            BeAwakenToLearn TEXT,IsAwakeningSkill TEXT,IsDeadlySkill TEXT,IsOvercome TEXT,
            SkillDetailInfo_AwakeningPointToLearn INT,SkillDetailInfo_TierAttackPowerToLearn INT,
            IsCatalapisSkill TEXT,UseEventOptionInPvp TEXT,SkillDetailInfo_AutoLearnSkillLevel INT,SkillType TEXT);
          CREATE TABLE IF NOT EXISTS EventOptionInfo(row_id INT,_parent_table TEXT,_parent_row_id TEXT,
            SkillLevelRange TEXT,EventOptionIds TEXT,Id TEXT);
          CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT PRIMARY KEY,enabled INT);
          CREATE TABLE IF NOT EXISTS promotion_default_skill(class_id TEXT NOT NULL,skill_id TEXT NOT NULL);
          CREATE TABLE IF NOT EXISTS promotion_default_quick_slot(class_id TEXT NOT NULL,slot INT NOT NULL,
            skill_id TEXT NOT NULL,PRIMARY KEY(class_id,slot));
          CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY,Key TEXT,StatusType TEXT,Range TEXT);
          CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY,item_def_id TEXT NOT NULL,
            name_key TEXT,name_cn TEXT,icon_path TEXT,mesh_path TEXT,item_level INTEGER,grade TEXT,
            equip_category TEXT,equip_part TEXT,base_status_id TEXT,drop_model_category TEXT,
            attack_power REAL,uid_lo INTEGER,uid_mid INTEGER,uid_hi INTEGER,src_file TEXT,
            note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP);
          CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL,kind TEXT NOT NULL,
            status_key TEXT NOT NULL,value REAL NOT NULL,source TEXT NOT NULL,PRIMARY KEY(instance_id,kind,status_key));
          CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER NOT NULL,status_key TEXT NOT NULL,
            factor REAL NOT NULL,source TEXT NOT NULL,PRIMARY KEY(level,status_key));
          CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER PRIMARY KEY,attack_power REAL);
          CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER PRIMARY KEY,
            panel_attack_power REAL NOT NULL,source TEXT NOT NULL,updated_at TEXT DEFAULT CURRENT_TIMESTAMP);
          CREATE TABLE IF NOT EXISTS character_equipment_visibility(character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL,hidden INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(character_id,slot_key));
          CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,EquipPosition TEXT,
            InventoryTab TEXT,Grade TEXT,LimitLevel INTEGER DEFAULT 1,ClassType TEXT DEFAULT '',
            src_file TEXT DEFAULT '',EquipInfo_Status_key TEXT DEFAULT NULL,
            EquipInfo_Status_value TEXT DEFAULT NULL,EquipInfo_BaseStatusId TEXT DEFAULT NULL,
            EquipInfo_MaxDurability REAL DEFAULT 100.0,EquipInfo_EquipCategory TEXT DEFAULT 'WEAPON',
            EquipInfo_LimitLevel INTEGER DEFAULT 1);
          CREATE TABLE IF NOT EXISTS p12_special_attack_session(character_id INTEGER PRIMARY KEY,
            state TEXT NOT NULL DEFAULT 'IDLE',target_serial INTEGER NOT NULL DEFAULT 0,
            gauge_value INTEGER NOT NULL DEFAULT 0,activated_at_ms INTEGER NOT NULL DEFAULT 0,
            expires_at_ms INTEGER NOT NULL DEFAULT 0,cooldown_until_ms INTEGER NOT NULL DEFAULT 0,
            trigger_count INTEGER NOT NULL DEFAULT 0,updated_at INTEGER NOT NULL DEFAULT 0);
          CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL,slot INTEGER NOT NULL,
            oid INTEGER NOT NULL,PRIMARY KEY(character_id,slot));
          CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER,title_id TEXT,source_quest TEXT,expire_at INTEGER DEFAULT 0);
          CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY,definition_xml TEXT);
          CREATE TABLE IF NOT EXISTS role_protocol_status_type(status_key TEXT PRIMARY KEY,status_type TEXT);
          CREATE TABLE IF NOT EXISTS role_protocol_actor_status_default(status_key TEXT PRIMARY KEY,
            status_type TEXT,value TEXT);
          CREATE TABLE IF NOT EXISTS class_actor_status_default(class_id TEXT,status_key TEXT,
            status_type TEXT,value TEXT);
          CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY,tier TEXT,sub INTEGER,min_point INTEGER);
          CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT,step_level INTEGER,status_key TEXT,
            status_value REAL);
          CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY,vip_point INTEGER DEFAULT 0,
            membership_expire TEXT);
          CREATE TABLE IF NOT EXISTS p3_worn(character_id INTEGER NOT NULL,tab INTEGER NOT NULL,
            slot INTEGER NOT NULL,instance INTEGER NOT NULL DEFAULT 0,visible INTEGER NOT NULL DEFAULT 1,
            PRIMARY KEY(character_id,tab,slot));
          CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER NOT NULL,
            status_key TEXT NOT NULL,value INTEGER NOT NULL,PRIMARY KEY(character_id,status_key));
          CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY,value REAL NOT NULL);
          CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY,
            required_rating REAL NOT NULL);
          CREATE TABLE IF NOT EXISTS p3_status_revision(character_id INTEGER PRIMARY KEY,
            revision INTEGER NOT NULL DEFAULT 0);
          """;
      for (String sql : ddl.split(";")) {
        if (!sql.isBlank()) {
          st.execute(sql);
        }
      }
      String seed = """
          INSERT OR REPLACE INTO role_protocol_status_type VALUES
            ('MaxHp','Int64'),('MaxMp','Int64'),('AttackPower','Float'),('AttackSpeed','Float');
          INSERT OR REPLACE INTO role_protocol_actor_status_default VALUES
            ('MaxHp','Int64','1000'),('MaxMp','Int64','500'),('AttackPower','Float','120.0');
          INSERT OR REPLACE INTO stage_combat_power_setting VALUES
            ('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),
            ('primary_step_bonus',0.03),('attack_factor',1.0),('critical_BaseProbability',1.0),
            ('critical_DeltaPerValueDiff',1.0),('critical_Min',0.0),('critical_Max',6.0);
          INSERT OR REPLACE INTO stage_combat_power_critical_requirement VALUES(70,100.0);
          INSERT INTO ClassInfo(row_id,Id,ClassType,ActionListId,IsCreateableClass,DefaultSkills,InitialSkills) VALUES
            (2,'BERSERKER','2','WARRIOR','false','BK_ACTIVE_SLASH',''),
            (3,'SWORD_DEMON','3','WARRIOR','false','SD_DEFAULT_SLASH','');
          INSERT INTO Skill VALUES
            (1,'RoleSkill_Dash','COMMON','',5,1,1,0,0,'','false','false','false','false',0,0,'false','false',0,'ACTIVE'),
            (2,'BurstCharge','COMMON','',5,1,1,0,0,'','false','false','false','false',0,0,'false','false',0,'ACTIVE'),
            (3,'NormalAtkMastery','COMMON','',5,1,1,0,0,'','false','false','false','false',0,0,'false','false',0,'PASSIVE'),
            (4,'NonOvercomeMastery','COMMON','',5,1,1,0,0,'','false','false','false','false',0,0,'false','false',0,'PASSIVE'),
            (5,'BK_ACTIVE_SLASH','BERSERKER','',10,1,1,0,2,'','false','false','false','false',0,0,'false','false',0,'ACTIVE'),
            (6,'BK_AWAKEN_FURY','BERSERKER','',5,65,1,0,1,'','true','true','false','false',2,0,'true','false',0,'ACTIVE'),
            (7,'RoleSkillXFake','BERSERKER','',5,1,1,0,1,'','false','false','false','false',0,0,'false','false',0,'ACTIVE'),
            (8,'SD_DEFAULT_SLASH','SWORD_DEMON','',10,1,1,0,2,'','false','false','false','false',0,0,'false','false',0,'ACTIVE');
          """;
      for (String sql : seed.split(";")) {
        if (!sql.isBlank()) {
          st.execute(sql);
        }
      }
    }
  }

  private static ServerConfig buildConfig(Path dbPath, Path resDir) {
    ServerConfig base = ServerConfig.load();
    return new ServerConfig(
        base.bindAddress(),
        base.worldStatusPort(),
        base.gatewayPort(),
        base.gamePort(),
        dbPath.toString(),
        resDir.toAbsolutePath().toString(),
        base.frameMode(),
        base.frameDumpLimit(),
        base.worldName(),
        base.worldStatusText(),
        base.advertiseHost(),
        base.logLevel(),
        base.worldStatusReplyEnabled(),
        base.worldStatusReplyOp(),
        base.handshakeReplyEnabled(),
        base.loginBatchReplayEnabled(),
        base.loginBatchReplyIndices(),
        base.autoAdvanceEnabled(),
        base.autoAdvanceSec(),
        base.roleListFrom(),
        base.roleListTo(),
        base.keepAliveSec(),
        base.keepAliveEnabled(),
        base.worldStatusPushHex(),
        base.soloBalance());
  }

  private static GameContext createGameContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    List<Packet> frames = new ArrayList<>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int opcode = data.readUnsignedShortLE();
        check(length == data.readableBytes() + 6, "Frame length matches payload");
        byte[] body = new byte[length - 6];
        data.readBytes(body);
        frames.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return frames;
  }

  private static int readSp(Database db, long cid) throws Exception {
    try (Connection conn = db.open()) {
      return CharacterProgressionDao.state(conn, cid).skillPoints();
    }
  }

  private static int readSkillLevel(Database db, long cid, String skillId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT level FROM character_skill WHERE character_id=? AND skill_id=?")) {
      ps.setLong(1, cid);
      ps.setString(2, skillId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long readProtocolOid(Database db, long cid, String skillId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT oid FROM character_protocol_skill WHERE character_id=? AND skill_id=?")) {
      ps.setLong(1, cid);
      ps.setString(2, skillId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long readMaxSpendingId(Database db, long cid) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COALESCE(MAX(id),0) FROM character_skill_spending WHERE character_id=?")) {
      ps.setLong(1, cid);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int countRows(Database db, String sql, long cid, String skillId)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, cid);
      ps.setString(2, skillId);
      try (ResultSet rs = ps.executeQuery()) {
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
}
