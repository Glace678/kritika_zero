/* 【模块职责】验证 L003PostCommitSync 的技能/道具快捷槽清空帧与新职业默认快捷槽绑定帧顺序及旧构造器兼容。
 * 【上游入口与下游输出】串联 L003SkillMigrationEngine.Result 与 L003PostCommitSync.afterCommit，解析本机下发的 0x187B 二进制帧。
 * 【线程模型与不变量】在独立临时 SQLite 与 EmbeddedChannel 上运行，校验先发 SKILL 清空帧、再发 ITEM 清空帧、最后发新职业 SKILL 绑定帧。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改快捷槽下发逻辑或 SyncRequest 构造器后必须运行本测试。
 */

package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.SkillActionsMigration;
import org.jfzr.data.dao.AwakeningProgressionDao;
import org.jfzr.data.dao.SkillGrowthDao;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.expansion.l003.L003PostCommitSync;
import org.jfzr.expansion.l003.L003SkillMigrationEngine;
import org.jfzr.expansion.l003.L003SkillMigrationEngine.Request;
import org.jfzr.expansion.l003.L003SkillMigrationEngine.Result;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.QuickSlotBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L003PostCommitSyncTest {
  private static int checks = 0;

  private record DecodedQuickSlot(int slot, String type, String target) {}

  private L003PostCommitSyncTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l003-post-commit-sync-");
    Path dbFile = dir.resolve("l003-sync.db");
    Path resDir =
        Files.isDirectory(Path.of("resource-minimal"))
            ? Path.of("resource-minimal")
            : Path.of("../resource-minimal");
    ServerConfig config = buildConfig(dbFile, resDir);
    try (Database db = new Database(dbFile.toString(), config.soloBalance())) {
      db.applySchema();
      seedMinimalCatalogAndCharacter(db);

      var engine = new L003SkillMigrationEngine(db);
      Result migrated = engine.migrate(new Request(101L, 2, 3, 7100L, "sync-voucher-101"));
      check(migrated.clearedSkillSlots().equals(List.of(1, 3)),
          "Migration propagated cleared skill slots [1, 3]");
      check(migrated.clearedItemSlots().equals(List.of(1, 5)),
          "Migration propagated cleared item slots [1, 5]");
      check(migrated.defaultQuickSlots().equals(Map.of(1, "SD_DEFAULT_SLASH", 2, "SD_PROMO_CORE")),
          "Migration propagated default quick slots");

      try (GameContext ctx = createGameContext(config, db)) {
        verifyEndToEndQuickSlotFrames(ctx, migrated);
        verifyLegacyConstructorCompatibility(ctx);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(dir);
    }
    System.out.println("L003PostCommitSyncTest PASS (" + checks + " checks)");
  }

  private static void verifyEndToEndQuickSlotFrames(GameContext ctx, Result migrated) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("l003-sync-main", channel, Stage.GAME);
      session.account("acc_sync");
      session.characterId((int) migrated.characterId());
      session.playerSerial(6001);
      session.villageEntry(true);

      var req =
          new L003PostCommitSync.SyncRequest(
              migrated.oldClassCode(),
              migrated.newClassCode(),
              migrated.spBefore(),
              migrated.spAfter(),
              migrated.removedSkills(),
              migrated.grantedSkills(),
              migrated.clearedSkillSlots(),
              migrated.clearedItemSlots(),
              migrated.defaultQuickSlots(),
              0,
              null,
              false,
              null,
              null,
              null,
              null,
              1_700_000_000_000L);

      L003PostCommitSync.afterCommit(ctx, session, req);

      List<DecodedQuickSlot> quickSlots = drainQuickSlots(channel);
      List<DecodedQuickSlot> expected =
          List.of(
              new DecodedQuickSlot(1, QuickSlotBuilder.TYPE_SKILL, ""),
              new DecodedQuickSlot(3, QuickSlotBuilder.TYPE_SKILL, ""),
              new DecodedQuickSlot(1, QuickSlotBuilder.TYPE_ITEM, ""),
              new DecodedQuickSlot(5, QuickSlotBuilder.TYPE_ITEM, ""),
              new DecodedQuickSlot(1, QuickSlotBuilder.TYPE_SKILL, "SD_DEFAULT_SLASH"),
              new DecodedQuickSlot(2, QuickSlotBuilder.TYPE_SKILL, "SD_PROMO_CORE"));
      check(quickSlots.equals(expected),
          "Quick slot frames must match exact order SKILL clear -> ITEM clear -> SKILL bind, got: "
              + quickSlots);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyLegacyConstructorCompatibility(GameContext ctx) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("l003-sync-legacy", channel, Stage.GAME);
      session.account("acc_sync");
      session.characterId(101);
      session.playerSerial(6002);
      session.villageEntry(true);

      Map<Integer, String> defaults = new LinkedHashMap<>();
      defaults.put(1, "SD_DEFAULT_SLASH");
      var req =
          new L003PostCommitSync.SyncRequest(
              "BERSERKER",
              "SWORD_DEMON",
              20,
              30,
              List.of("BK_DEFAULT_RAGE"),
              List.of("SD_DEFAULT_SLASH"),
              List.of(1),
              defaults,
              0,
              null,
              false,
              null,
              null,
              null,
              null,
              1_700_000_000_000L);
      check(req.clearedItemQuickSlots().isEmpty(),
          "Legacy 16-arg SyncRequest defaults clearedItemQuickSlots to empty");

      L003PostCommitSync.afterCommit(ctx, session, req);

      List<DecodedQuickSlot> quickSlots = drainQuickSlots(channel);
      List<DecodedQuickSlot> expected =
          List.of(
              new DecodedQuickSlot(1, QuickSlotBuilder.TYPE_SKILL, ""),
              new DecodedQuickSlot(1, QuickSlotBuilder.TYPE_SKILL, "SD_DEFAULT_SLASH"));
      check(quickSlots.equals(expected),
          "Legacy constructor emits only SKILL clear and bind frames, got: " + quickSlots);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void seedMinimalCatalogAndCharacter(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      String ddlAndSeed = """
          CREATE TABLE IF NOT EXISTS ClassInfo(row_id INT,Id TEXT,ClassType TEXT,ActionListId TEXT,
            IsCreateableClass TEXT,DefaultSkills TEXT,InitialSkills TEXT,BaseStatusId TEXT DEFAULT '');
          CREATE TABLE IF NOT EXISTS Skill(row_id INT,Id TEXT,OwnerClassType TEXT,UsableClassTypeList TEXT,
            SkillDetailInfo_MaxLevel INT,SkillDetailInfo_MinLevelToLearn INT,SkillDetailInfo_LearnInterval INT,
            SkillDetailInfo_LimitedLevel INT,SkillDetailInfo_SpToLearn INT,IncompatibleSkills TEXT,
            BeAwakenToLearn TEXT,IsAwakeningSkill TEXT,IsDeadlySkill TEXT,IsOvercome TEXT,
            SkillDetailInfo_AwakeningPointToLearn INT,SkillDetailInfo_TierAttackPowerToLearn INT,
            IsCatalapisSkill TEXT,UseEventOptionInPvp TEXT,SkillDetailInfo_AutoLearnSkillLevel INT,SkillType TEXT);
          CREATE TABLE IF NOT EXISTS EventOptionInfo(row_id INT,_parent_table TEXT,_parent_row_id TEXT,
            SkillLevelRange TEXT,EventOptionIds TEXT,Id TEXT);
          CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,EquipPosition TEXT,
            InventoryTab TEXT,Grade TEXT,LimitLevel INTEGER DEFAULT 1,ClassType TEXT DEFAULT '',
            src_file TEXT DEFAULT '',EquipInfo_Status_key TEXT DEFAULT NULL,
            EquipInfo_Status_value TEXT DEFAULT NULL,EquipInfo_BaseStatusId TEXT DEFAULT NULL,
            EquipInfo_MaxDurability REAL DEFAULT 100.0,EquipInfo_EquipCategory TEXT DEFAULT 'WEAPON',
            EquipInfo_LimitLevel INTEGER DEFAULT 1);
          CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL,
            kind TEXT NOT NULL,status_key TEXT NOT NULL,value REAL NOT NULL,source TEXT NOT NULL,
            PRIMARY KEY(instance_id,kind,status_key));
          CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER NOT NULL,status_key TEXT NOT NULL,
            factor REAL NOT NULL,source TEXT NOT NULL,PRIMARY KEY(level,status_key));
          CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER PRIMARY KEY,attack_power REAL);
          CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER PRIMARY KEY,
            panel_attack_power REAL NOT NULL,source TEXT NOT NULL,updated_at TEXT DEFAULT CURRENT_TIMESTAMP);
          CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY,Key TEXT,
            StatusType TEXT,Range TEXT);
          CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER NOT NULL,
            slot TEXT NOT NULL,equip_id INTEGER NOT NULL,source TEXT,note TEXT,
            updated_at TEXT DEFAULT CURRENT_TIMESTAMP,instance_id INTEGER,
            PRIMARY KEY(character_id,slot));
          CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY,
            item_def_id TEXT NOT NULL,name_key TEXT,name_cn TEXT,icon_path TEXT,mesh_path TEXT,
            item_level INTEGER,grade TEXT,equip_category TEXT,equip_part TEXT,base_status_id TEXT,
            drop_model_category TEXT,attack_power REAL,uid_lo INTEGER,uid_mid INTEGER,uid_hi INTEGER,
            src_file TEXT,note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP);
          CREATE TABLE IF NOT EXISTS character_equipment_visibility(character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL,hidden INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(character_id,slot_key));
          CREATE TABLE IF NOT EXISTS role_protocol_status_type(status_key TEXT PRIMARY KEY,status_type TEXT);
          INSERT OR REPLACE INTO role_protocol_status_type VALUES
            ('MaxHp','Int64'),('MaxMp','Int64'),('AttackPower','Float'),('AttackSpeed','Float');
          CREATE TABLE IF NOT EXISTS role_protocol_actor_status_default(status_key TEXT PRIMARY KEY,
            status_type TEXT,value TEXT);
          INSERT OR REPLACE INTO role_protocol_actor_status_default VALUES
            ('MaxHp','Int64','1000'),('MaxMp','Int64','500'),('AttackPower','Float','120.0');
          CREATE TABLE IF NOT EXISTS class_actor_status_default(class_id TEXT,status_key TEXT,
            status_type TEXT,value TEXT);
          INSERT OR REPLACE INTO class_actor_status_default VALUES
            ('BERSERKER','AttackPower','Float','180.0'),('SWORD_DEMON','AttackPower','Float','180.0');
          CREATE TABLE IF NOT EXISTS vip_scene_step_enum(tier TEXT PRIMARY KEY,wire_value INTEGER);
          INSERT OR REPLACE INTO vip_scene_step_enum VALUES
            ('NONE',0),('BRONZE',1),('SILVER',2),('GOLD',3),('PLATINUM',4),('DIAMOND',5);
          CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY,tier TEXT,sub INTEGER,min_point INTEGER);
          CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT,step_level INTEGER,status_key TEXT,status_value REAL);
          CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY,vip_point INTEGER DEFAULT 0,membership_expire TEXT);
          CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER,title_id TEXT,source_quest TEXT,expire_at INTEGER DEFAULT 0);
          CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY,definition_xml TEXT);
          CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL,slot INTEGER NOT NULL,
            oid INTEGER NOT NULL,PRIMARY KEY(character_id,slot));
          CREATE TABLE IF NOT EXISTS p3_worn(character_id INTEGER NOT NULL,tab INTEGER NOT NULL,
            slot INTEGER NOT NULL,instance INTEGER NOT NULL DEFAULT 0,visible INTEGER NOT NULL DEFAULT 1,
            PRIMARY KEY(character_id,tab,slot));
          CREATE TABLE IF NOT EXISTS p3_dye(instance INTEGER NOT NULL,channel INTEGER NOT NULL,
            color INTEGER NOT NULL,PRIMARY KEY(instance,channel));
          CREATE TABLE IF NOT EXISTS p3_status_revision(character_id INTEGER PRIMARY KEY,
            revision INTEGER NOT NULL DEFAULT 0);
          CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY,value REAL NOT NULL);
          INSERT OR REPLACE INTO stage_combat_power_setting VALUES
            ('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),
            ('primary_step_bonus',0.03),('attack_factor',1.0),('critical_BaseProbability',1.0),
            ('critical_DeltaPerValueDiff',1.0),('critical_Min',0.0),('critical_Max',6.0);
          CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER NOT NULL,
            status_key TEXT NOT NULL,value INTEGER NOT NULL,PRIMARY KEY(character_id,status_key));
          CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY,
            required_rating REAL NOT NULL);
          INSERT OR REPLACE INTO stage_combat_power_critical_requirement VALUES(1,100.0),(70,100.0);
          CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT PRIMARY KEY,enabled INT);
          CREATE TABLE IF NOT EXISTS character_skill_growth_event(character_id INT,skill_id TEXT,
            old_level INT,new_level INT);
          CREATE TABLE IF NOT EXISTS character_protocol_skill(oid INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INT,skill_id TEXT,bonus_point INT DEFAULT 0,bonus_cooldown REAL DEFAULT 0,
            catalapis_consume_count INT DEFAULT 0,overclock_point INT DEFAULT 0,
            UNIQUE(character_id,skill_id));
          CREATE TABLE IF NOT EXISTS character_class_change(character_id INT NOT NULL,quest_id TEXT NOT NULL,
            old_class TEXT NOT NULL,new_class TEXT NOT NULL,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
            PRIMARY KEY(character_id,quest_id));
          CREATE TABLE IF NOT EXISTS promotion_default_skill(class_id TEXT NOT NULL,skill_id TEXT NOT NULL);
          CREATE TABLE IF NOT EXISTS promotion_default_quick_slot(class_id TEXT NOT NULL,slot INT NOT NULL,
            skill_id TEXT NOT NULL,PRIMARY KEY(class_id,slot));
          CREATE TABLE IF NOT EXISTS p12_special_attack_session(character_id INTEGER PRIMARY KEY,
            state TEXT NOT NULL DEFAULT 'IDLE',target_serial INTEGER NOT NULL DEFAULT 0,
            gauge_value INTEGER NOT NULL DEFAULT 0,activated_at_ms INTEGER NOT NULL DEFAULT 0,
            expires_at_ms INTEGER NOT NULL DEFAULT 0,cooldown_until_ms INTEGER NOT NULL DEFAULT 0,
            trigger_count INTEGER NOT NULL DEFAULT 0,updated_at INTEGER NOT NULL DEFAULT 0);
          INSERT INTO ClassInfo VALUES
            (2,'BERSERKER','2','WARRIOR','false','BK_DEFAULT_RAGE','',''),
            (3,'SWORD_DEMON','3','WARRIOR','false','SD_DEFAULT_SLASH','SD_INITIAL_STANCE','');
          INSERT INTO promotion_default_skill VALUES('SWORD_DEMON','SD_PROMO_CORE');
          INSERT INTO promotion_default_quick_slot VALUES
            ('SWORD_DEMON',1,'SD_DEFAULT_SLASH'),
            ('SWORD_DEMON',2,'SD_PROMO_CORE');
          INSERT INTO Skill VALUES
            (1,'BK_DEFAULT_RAGE','BERSERKER','',5,1,1,0,1,'','false','false','false','false',0,0,'false','false',0,'ACTIVE'),
            (2,'BK_ACTIVE_SLASH','BERSERKER','',10,1,1,0,2,'','false','false','false','false',0,0,'false','false',0,'ACTIVE'),
            (5,'SD_DEFAULT_SLASH','SWORD_DEMON','',10,1,1,0,2,'','false','false','false','false',0,0,'false','false',0,'ACTIVE'),
            (6,'SD_INITIAL_STANCE','SWORD_DEMON','',5,1,1,0,1,'','false','false','false','false',0,0,'false','false',0,'PASSIVE'),
            (7,'SD_PROMO_CORE','SWORD_DEMON','',5,1,1,0,1,'','false','false','false','false',0,0,'false','false',0,'ACTIVE');
          CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY,
            skill_points INT,updated_at TEXT);
          CREATE TABLE IF NOT EXISTS character_skill(character_id INT,skill_id TEXT,level INT,
            source TEXT,slot_order INT,created_at TEXT,updated_at TEXT,
            PRIMARY KEY(character_id,skill_id));
          CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,
            item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,
            item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,
            stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,
            enhance_level INTEGER NOT NULL DEFAULT 0,created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            option_choice TEXT,expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0);
          INSERT OR IGNORE INTO account(id,login,password_hash) VALUES(1,'acc_sync','hash');
          INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level) VALUES(101,1,0,'SyncHero',2,70);
          INSERT OR REPLACE INTO character_progression(character_id,skill_points) VALUES(101,30);
          INSERT INTO character_skill(character_id,skill_id,level,source,slot_order) VALUES
            (101,'RoleSkill_Dash',1,'system',NULL),
            (101,'BK_DEFAULT_RAGE',1,'initial',1),
            (101,'BK_ACTIVE_SLASH',2,'learned',3);
          INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab) VALUES
            (7100,101,1,1,7100,'ITEM_CLASS_VOUCHER',102,1,0,1),
            (7101,101,2,2,7101,'ITEM_POTION',103,5,0,1);
          """;
      for (String sql : ddlAndSeed.split(";")) {
        if (!sql.isBlank()) {
          st.execute(sql);
        }
      }
    }
    SkillActionsMigration.apply(db);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO character_item_quick_slot(character_id,skill_tab,slot,item_id) VALUES"
              + " (101,0,1,'ITEM_POTION'),(101,0,5,'ITEM_CLASS_VOUCHER'),(101,0,9,'ITEM_POTION')");
      AwakeningProgressionDao.setAwakened(conn, 101L, true);
      AwakeningProgressionDao.setAwakeningPoints(conn, 101L, 10);
      SkillGrowthDao.synchronize(conn, 101L);
      SkillInstanceDao.value(conn, 101L, "BK_DEFAULT_RAGE", 1);
    }
  }

  private static ServerConfig buildConfig(Path dbPath, Path resDir) {
    ServerConfig base = ServerConfig.load();
    return new ServerConfig(
        base.bindAddress(), base.worldStatusPort(), base.gatewayPort(), base.gamePort(),
        dbPath.toString(), resDir.toAbsolutePath().toString(), base.frameMode(),
        base.frameDumpLimit(), base.worldName(), base.worldStatusText(), base.advertiseHost(),
        base.logLevel(), base.worldStatusReplyEnabled(), base.worldStatusReplyOp(),
        base.handshakeReplyEnabled(), base.loginBatchReplayEnabled(), base.loginBatchReplyIndices(),
        base.autoAdvanceEnabled(), base.autoAdvanceSec(), base.roleListFrom(), base.roleListTo(),
        base.keepAliveSec(), base.keepAliveEnabled(), base.worldStatusPushHex(), base.soloBalance());
  }

  private static GameContext createGameContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static List<DecodedQuickSlot> drainQuickSlots(EmbeddedChannel channel) {
    var out = new ArrayList<DecodedQuickSlot>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int opcode = data.readUnsignedShortLE();
        byte[] body = new byte[Math.max(0, length - 6)];
        data.readBytes(body);
        if (opcode == L003PostCommitSync.OP_QUICK_SLOT) {
          out.add(decodeQuickSlot(body));
        }
      } finally {
        data.release();
      }
    }
    return out;
  }

  private static DecodedQuickSlot decodeQuickSlot(byte[] body) {
    ByteBuffer buf = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
    int slot = buf.getInt();
    int tag = buf.getInt();
    check(tag == 1418910766, "QuickSlot frame tag matches QuickSlotBuilder.TAG_ENTRY");
    String type = readWStr(buf);
    String target = readWStr(buf);
    return new DecodedQuickSlot(slot, type, target);
  }

  private static String readWStr(ByteBuffer buf) {
    int charCount = Short.toUnsignedInt(buf.getShort());
    byte[] raw = new byte[charCount * 2];
    buf.get(raw);
    String decoded = new String(raw, StandardCharsets.UTF_16LE);
    return decoded.endsWith("\u0000") ? decoded.substring(0, decoded.length() - 1) : decoded;
  }

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("FAILED: " + label);
    }
    checks++;
  }
}
