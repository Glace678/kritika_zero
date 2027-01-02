/* 【模块职责】验证 L003 切职事务内清理持久化冷却与战斗蓝量、缺表防御、回滚零脏写、无 stageRoom 提交后同步及跨职施法延迟水合。
 * 【上游入口与下游输出】独立 main 入口运行于临时 SQLite 与 EmbeddedChannel，覆盖 L003SkillMigrationEngine、L003PostCommitSync 与 SkillCast。
 * 【线程模型与不变量】单线程隔离临时库与临时 XML 资源目录，不修改现网数据库，结束后清理批量写引擎与临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L003 切职清表逻辑或提交后战斗态清理顺序后须全量运行本测试与 L003SafeZoneAndAoiTest。
 */

package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.combat.SkillCast;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.SkillActionsMigration;
import org.jfzr.data.dao.AwakeningProgressionDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.expansion.l003.L003PostCommitSync;
import org.jfzr.expansion.l003.L003SkillMigrationEngine;
import org.jfzr.expansion.l003.L003SkillMigrationEngine.Request;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L003CombatStateResidueTest {
  private static final int CLASS_BERSERKER = 2;
  private static final int CLASS_SWORD_DEMON = 3;
  private static final String SHARED_SKILL = "SHARED_BURST";
  private static int assertions = 0;

  private L003CombatStateResidueTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l003-combat-residue-");
    try {
      verifyPersistedTablesClearedAndControlPreserved(tempDir);
      verifyMissingTablesSkipSafely(tempDir);
      verifyRollbackPreservesPersistedCombatState(tempDir);
      verifyTownPostCommitAndCrossClassSkillCast(tempDir);
      System.out.println("L003_COMBAT_STATE_RESIDUE_OK assertions=" + assertions);
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyPersistedTablesClearedAndControlPreserved(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("with-tables.db");
    long nowMs = System.currentTimeMillis();
    try (Database db = new Database(dbPath.toString())) {
      installMigrationSchema(db, true);
      seedCharacter(db, 100L, CLASS_BERSERKER, 5100L);
      seedCharacter(db, 199L, CLASS_BERSERKER, 5199L);
      seedPersistedCombatState(db, 100L, nowMs + 60_000L, 0.0, 300.0, nowMs);
      seedPersistedCombatState(db, 199L, nowMs + 60_000L, 42.0, 300.0, nowMs);

      new L003SkillMigrationEngine(db)
          .migrate(new Request(100L, CLASS_BERSERKER, CLASS_SWORD_DEMON, 5100L, "v-clear-100"));

      check(countRows(db, "SELECT COUNT(*) FROM character_skill_cooldown WHERE character_id=?", 100L) == 0,
          "目标角色 character_skill_cooldown 必须清零");
      check(countRows(db, "SELECT COUNT(*) FROM character_combat_mp WHERE character_id=?", 100L) == 0,
          "目标角色 character_combat_mp 必须清零");
      check(countRows(db, "SELECT COUNT(*) FROM character_skill_cooldown WHERE character_id=?", 199L) == 2,
          "对照角色 character_skill_cooldown 必须完整保留");
      check(countRows(db, "SELECT COUNT(*) FROM character_combat_mp WHERE character_id=?", 199L) == 1,
          "对照角色 character_combat_mp 必须完整保留");
      check(countRows(db, "SELECT COUNT(*) FROM character_skill WHERE character_id=? AND skill_id='RoleSkill_Dash'", 100L) == 1,
          "character_skill 中 RoleSkill_% 系统技能必须保留");
    }
  }

  private static void verifyMissingTablesSkipSafely(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("missing-tables.db");
    try (Database db = new Database(dbPath.toString())) {
      installMigrationSchema(db, false);
      seedCharacter(db, 200L, CLASS_BERSERKER, 5200L);
      check(!tableExists(db, "character_skill_cooldown"), "前置条件: 缺少 character_skill_cooldown 表");
      check(!tableExists(db, "character_combat_mp"), "前置条件: 缺少 character_combat_mp 表");

      var result =
          new L003SkillMigrationEngine(db)
              .migrate(new Request(200L, CLASS_BERSERKER, CLASS_SWORD_DEMON, 5200L, "v-miss-200"));
      check(result.newClassId() == CLASS_SWORD_DEMON, "缺表环境下切职必须正常提交");
      check(!tableExists(db, "character_skill_cooldown"), "切职事务不得触发延迟建表 character_skill_cooldown");
      check(!tableExists(db, "character_combat_mp"), "切职事务不得触发延迟建表 character_combat_mp");
    }
  }

  private static void verifyRollbackPreservesPersistedCombatState(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("rollback.db");
    long nowMs = System.currentTimeMillis();
    try (Database db = new Database(dbPath.toString())) {
      installMigrationSchema(db, true);
      seedCharacter(db, 300L, CLASS_BERSERKER, 5300L);
      seedPersistedCombatState(db, 300L, nowMs + 60_000L, 12.5, 300.0, nowMs);
      execSql(
          db,
          "CREATE TRIGGER l003_abort_change BEFORE INSERT ON character_class_change "
              + "WHEN NEW.character_id=300 BEGIN SELECT RAISE(ABORT, 'inject rollback'); END");

      boolean failed = false;
      try {
        new L003SkillMigrationEngine(db)
            .migrate(new Request(300L, CLASS_BERSERKER, CLASS_SWORD_DEMON, 5300L, "v-rb-300"));
      } catch (IllegalStateException expected) {
        failed = true;
      } finally {
        execSql(db, "DROP TRIGGER IF EXISTS l003_abort_change");
      }

      check(failed, "注入事务中段异常必须触发切职回滚");
      check(countRows(db, "SELECT COUNT(*) FROM character_skill_cooldown WHERE character_id=?", 300L) == 2,
          "回滚后 character_skill_cooldown 记录必须原样保留");
      check(countRows(db, "SELECT COUNT(*) FROM character_combat_mp WHERE character_id=?", 300L) == 1,
          "回滚后 character_combat_mp 记录必须原样保留");
      check(Double.compare(readDouble(db, "SELECT mp FROM character_combat_mp WHERE character_id=?", 300L), 12.5) == 0,
          "回滚后 character_combat_mp.mp 数值不得被篡改");
    }
  }

  private static void verifyTownPostCommitAndCrossClassSkillCast(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("post-commit-cast.db");
    Path xmlRoot = writeSkillXmlFixture(tempDir);
    Path resDir =
        Files.isDirectory(Path.of("resource-minimal"))
            ? Path.of("resource-minimal")
            : Path.of("../resource-minimal");
    ServerConfig config = buildConfig(dbPath, resDir);
    long nowMs = System.currentTimeMillis();

    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      installPostCommitCatalog(db);
      try (GameContext ctx = createGameContext(config, db)) {
        long accId = ctx.accounts().findOrCreate("l003_hero", "").id();
        CharacterDao.Character hero = ctx.characters().create(accId, 0, "HeroResidue", CLASS_BERSERKER);
        int cid = Math.toIntExact(hero.id());
        seedPostCommitCharacter(db, cid, nowMs);

        new L003SkillMigrationEngine(db)
            .migrate(new Request(cid, CLASS_BERSERKER, CLASS_SWORD_DEMON, 6100L, "v-e2e-" + cid));

        EmbeddedChannel ch = new EmbeddedChannel();
        try {
          Session session = buildTownSession(ch, accId, hero, 6001);
          List<Packet> buffPackets = new ArrayList<>();
          BuffTickScheduler scheduler = new BuffTickScheduler(buffPackets::add, null);
          scheduler.setActorHp(6001, 800.0, 1200.0);
          scheduler.applyBuff(
              6001,
              6001,
              new BuffTickScheduler.BuffSpec("OLD_BUFF", "COMBAT", 1, 1, 30_000L, 0L, 0.0, 0.0, Map.of(), true, false),
              nowMs);
          scheduler.addFloor(
              new BuffTickScheduler.FloorEffect(6001, 701, "OLD_FLOOR", 0f, 0f, 0f, 0f, 0f, 1f, nowMs + 10_000L, true));
          buffPackets.clear();

          L003PostCommitSync.SyncResult sync =
              L003PostCommitSync.afterCommit(
                  ctx,
                  session,
                  new L003PostCommitSync.SyncRequest(
                      "BERSERKER", "SWORD_DEMON", 20, 30, List.of("BK_DEFAULT_RAGE"),
                      List.of(SHARED_SKILL), List.of(), Map.of(), 0, null, false, null,
                      scheduler, null, null, nowMs));

          check(Double.compare(session.combatPlayerMp(), -1.0) == 0,
              "提交后同步必须无条件重置 combatPlayerMp 为哨兵 -1.0");
          check(Double.compare(scheduler.actorHp(6001), -1.0) == 0,
              "提交后同步必须调用 removeActor 清除 actorHps");
          check(sync.detachedBuffs() == 1, "detachAll 必须先于 removeActor 执行并统计移除数");
          check(sync.removedFloors() == 1, "clearOwnerFloors 必须先于 removeActor 执行并统计地面效果数");
          check(!buffPackets.isEmpty(), "detachAll 必须发出 Buff 移除通知包");

          verifyNullStageRoomClearCombatState(ctx, ch, accId, hero, nowMs);
          verifyCrossClassSkillCastHydratesCleanly(db, xmlRoot, session);
        } finally {
          ch.finishAndReleaseAll();
        }
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyCrossClassSkillCastHydratesCleanly(
      Database db, Path xmlRoot, Session session) throws SQLException {
    session.villageEntry(false);
    session.combatPlayerHp(1000.0);
    session.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 600.0));
    SkillCast skillCast = new SkillCast();
    long t0 = System.nanoTime();

    boolean accepted = skillCast.start(db, xmlRoot, session, castBody(SHARED_SKILL), t0);
    check(accepted, "切职后新职业首次施放共享技能不得被旧职业冷却拒绝");
    check(Double.compare(session.combatPlayerMp(), 560.0) == 0,
        "首次施法必须按新职业 MaxMp(600) 水合满蓝并扣除 40 蓝耗，实际=" + session.combatPlayerMp());

    boolean blockedByNewCd = skillCast.start(db, xmlRoot, session, castBody(SHARED_SKILL), t0 + 600_000_000L);
    check(!blockedByNewCd, "新职业施放后应写入新冷却并阻止立刻重复施法");
    check(Double.compare(readDouble(db, "SELECT mp FROM character_combat_mp WHERE character_id=?", session.characterId()), 560.0) == 0,
        "新职业施法后持久化蓝量应反映新职业扣蓝结果 560.0");
  }

  private static void verifyNullStageRoomClearCombatState(
      GameContext ctx, EmbeddedChannel ch, long accId, CharacterDao.Character hero, long nowMs)
      throws Exception {
    Session nullRoomSession = buildTownSession(ch, accId, hero, 6002);
    var actorsField = Session.class.getDeclaredField("actors");
    actorsField.setAccessible(true);
    Object actors = actorsField.get(nullRoomSession);
    var roomField = actors.getClass().getDeclaredField("stageRoom");
    roomField.setAccessible(true);
    roomField.set(actors, null);
    check(nullRoomSession.stageRoom() == null, "前置条件: stageRoom 必须为 null");

    List<Packet> packets = new ArrayList<>();
    BuffTickScheduler scheduler = new BuffTickScheduler(packets::add, null);
    scheduler.setActorHp(6002, 500.0, 1000.0);
    scheduler.applyBuff(
        6002,
        6002,
        new BuffTickScheduler.BuffSpec("OLD_BUFF_NULL_ROOM", "COMBAT", 1, 1, 30_000L, 0L, 0.0, 0.0, Map.of(), true, false),
        nowMs);
    scheduler.addFloor(
        new BuffTickScheduler.FloorEffect(6002, 702, "OLD_FLOOR_NULL_ROOM", 0f, 0f, 0f, 0f, 0f, 1f, nowMs + 10_000L, true));
    packets.clear();

    var clearMethod =
        L003PostCommitSync.class.getDeclaredMethod(
            "clearCombatState", GameContext.class, Session.class, int.class, BuffTickScheduler.class, long.class);
    clearMethod.setAccessible(true);
    clearMethod.invoke(null, ctx, nullRoomSession, Math.toIntExact(hero.id()), scheduler, nowMs);

    check(Double.compare(nullRoomSession.combatPlayerMp(), -1.0) == 0,
        "stageRoom == null 时仍必须无条件重置 combatPlayerMp 为 -1.0");
    check(Double.compare(scheduler.actorHp(6002), -1.0) == 0,
        "stageRoom == null 时仍必须调用 removeActor 清除 actorHps");
    check(!packets.isEmpty(), "stageRoom == null 时仍必须下发 Buff 移除包");
  }

  private static Session buildTownSession(
      EmbeddedChannel ch, long accId, CharacterDao.Character hero, int serial) {
    Session s = new Session("l003-town-" + serial, ch, Stage.GAME);
    s.accountId(accId);
    s.account("l003_hero");
    s.selectCharacter(hero);
    s.leaveStageRoom();
    s.playerSerial(serial);
    s.villageEntry(true);
    s.combatPlayerHp(800.0);
    s.combatPlayerMp(15.0);
    return s;
  }

  private static void installMigrationSchema(Database db, boolean includeCombatTables)
      throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      String ddl = """
          CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INTEGER, exp INTEGER, class_id INTEGER, updated_at TEXT);
          CREATE TABLE character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER, updated_at TEXT);
          CREATE TABLE character_skill(character_id INTEGER, skill_id TEXT, level INTEGER, source TEXT, slot_order INTEGER, created_at TEXT, updated_at TEXT, PRIMARY KEY(character_id, skill_id));
          CREATE TABLE character_protocol_skill(oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, skill_id TEXT, catalapis_consume_count INTEGER DEFAULT 0, bonus_point INTEGER DEFAULT 0, bonus_cooldown REAL DEFAULT 0, overclock_point INTEGER DEFAULT 0, UNIQUE(character_id, skill_id));
          CREATE TABLE character_class_change(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, quest_id TEXT, old_class TEXT, new_class TEXT, created_at TEXT DEFAULT CURRENT_TIMESTAMP);
          CREATE TABLE ClassInfo(row_id INTEGER, Id TEXT, ClassType TEXT, ActionListId TEXT, IsSideCharacter TEXT, DefaultSkills TEXT, InitialSkills TEXT);
          CREATE TABLE promotion_default_skill(class_id TEXT, skill_id TEXT);
          CREATE TABLE promotion_default_quick_slot(class_id TEXT, slot INTEGER, skill_id TEXT);
          CREATE TABLE Skill(row_id INT,Id TEXT,OwnerClassType TEXT,UsableClassTypeList TEXT,SkillDetailInfo_MaxLevel INT,SkillDetailInfo_MinLevelToLearn INT,SkillDetailInfo_LearnInterval INT,SkillDetailInfo_LimitedLevel INT,SkillDetailInfo_SpToLearn INT,IncompatibleSkills TEXT,BeAwakenToLearn TEXT,IsAwakeningSkill TEXT,IsDeadlySkill TEXT,IsOvercome TEXT,SkillDetailInfo_AwakeningPointToLearn INT,SkillDetailInfo_TierAttackPowerToLearn INT,IsCatalapisSkill TEXT,UseEventOptionInPvp TEXT,SkillDetailInfo_AutoLearnSkillLevel INT,SkillType TEXT);
          CREATE TABLE skill_level_growth_rule(skill_id TEXT PRIMARY KEY,enabled INT);
          CREATE TABLE EventOptionInfo(row_id INTEGER, _parent_table TEXT, _parent_row_id TEXT, SkillLevelRange TEXT, EventOptionIds TEXT, Id TEXT);
          CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER, item_row_id INTEGER, item_id TEXT, stack_count INTEGER, option_choice TEXT, expire_time TEXT, tab INTEGER, slot_index INTEGER, equipped INTEGER);
          """;
      for (String sql : ddl.split(";")) {
        if (!sql.isBlank()) {
          st.execute(sql);
        }
      }
      if (includeCombatTables) {
        st.execute("CREATE TABLE character_skill_cooldown(character_id INTEGER NOT NULL, skill_id TEXT NOT NULL, expires_ms INTEGER NOT NULL, PRIMARY KEY(character_id, skill_id))");
        st.execute("CREATE TABLE character_combat_mp(character_id INTEGER PRIMARY KEY, mp REAL NOT NULL, max_mp REAL NOT NULL, updated_ms INTEGER NOT NULL)");
      }
    }
    SkillActionsMigration.apply(db);
    seedCatalogRows(db);
  }

  private static void installPostCommitCatalog(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER DEFAULT 0, updated_at TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_skill(character_id INTEGER, skill_id TEXT, level INTEGER, source TEXT, slot_order INTEGER, created_at TEXT, updated_at TEXT, PRIMARY KEY(character_id, skill_id))");
      st.execute("CREATE TABLE IF NOT EXISTS character_class_change(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, quest_id TEXT, old_class TEXT, new_class TEXT, created_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL DEFAULT 0, item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, created_at TEXT DEFAULT CURRENT_TIMESTAMP, option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER, Id TEXT, ClassType TEXT, ActionListId TEXT, IsSideCharacter TEXT, DefaultSkills TEXT, InitialSkills TEXT, BaseStatusId TEXT DEFAULT '')");
      st.execute("CREATE TABLE IF NOT EXISTS promotion_default_skill(class_id TEXT, skill_id TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS promotion_default_quick_slot(class_id TEXT, slot INTEGER, skill_id TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS Skill(row_id INT,Id TEXT,OwnerClassType TEXT,UsableClassTypeList TEXT,SkillDetailInfo_MaxLevel INT,SkillDetailInfo_MinLevelToLearn INT,SkillDetailInfo_LearnInterval INT,SkillDetailInfo_LimitedLevel INT,SkillDetailInfo_SpToLearn INT,IncompatibleSkills TEXT,BeAwakenToLearn TEXT,IsAwakeningSkill TEXT,IsDeadlySkill TEXT,IsOvercome TEXT,SkillDetailInfo_AwakeningPointToLearn INT,SkillDetailInfo_TierAttackPowerToLearn INT,IsCatalapisSkill TEXT,UseEventOptionInPvp TEXT,SkillDetailInfo_AutoLearnSkillLevel INT,SkillType TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT PRIMARY KEY,enabled INT)");
      st.execute("CREATE TABLE IF NOT EXISTS EventOptionInfo(row_id INTEGER, _parent_table TEXT, _parent_row_id TEXT, SkillLevelRange TEXT, EventOptionIds TEXT, Id TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_protocol_skill(oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, skill_id TEXT, catalapis_consume_count INTEGER DEFAULT 0, bonus_point INTEGER DEFAULT 0, bonus_cooldown REAL DEFAULT 0, overclock_point INTEGER DEFAULT 0, UNIQUE(character_id, skill_id))");
      st.execute("CREATE TABLE IF NOT EXISTS character_skill_cooldown(character_id INTEGER NOT NULL, skill_id TEXT NOT NULL, expires_ms INTEGER NOT NULL, PRIMARY KEY(character_id, skill_id))");
      st.execute("CREATE TABLE IF NOT EXISTS character_combat_mp(character_id INTEGER PRIMARY KEY, mp REAL NOT NULL, max_mp REAL NOT NULL, updated_ms INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS p12_special_attack_session(character_id INTEGER PRIMARY KEY, state TEXT NOT NULL DEFAULT 'IDLE', target_serial INTEGER NOT NULL DEFAULT 0, gauge_value INTEGER NOT NULL DEFAULT 0, activated_at_ms INTEGER NOT NULL DEFAULT 0, expires_at_ms INTEGER NOT NULL DEFAULT 0, cooldown_until_ms INTEGER NOT NULL DEFAULT 0, trigger_count INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL DEFAULT 0)");
      installEquipmentTables(st);
    }
    SkillActionsMigration.apply(db);
    seedCatalogRows(db);
  }

  private static void installEquipmentTables(Statement st) throws SQLException {
    st.execute("CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER NOT NULL, slot TEXT NOT NULL, equip_id INTEGER NOT NULL, source TEXT, note TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP, instance_id INTEGER, PRIMARY KEY(character_id, slot))");
    st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, item_def_id TEXT NOT NULL, name_key TEXT, name_cn TEXT, icon_path TEXT, mesh_path TEXT, item_level INTEGER, grade TEXT, equip_category TEXT, equip_part TEXT, base_status_id TEXT, drop_model_category TEXT, attack_power REAL, uid_lo INTEGER, uid_mid INTEGER, uid_hi INTEGER, src_file TEXT, note TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id, kind, status_key))");
    st.execute("CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER NOT NULL, status_key TEXT NOT NULL, factor REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(level, status_key))");
    st.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER PRIMARY KEY, attack_power REAL)");
    st.execute("CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER PRIMARY KEY, panel_attack_power REAL NOT NULL, source TEXT NOT NULL, updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    st.execute("CREATE TABLE IF NOT EXISTS character_equipment_visibility(character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL, hidden INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, slot_key))");
    st.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, EquipPosition TEXT, InventoryTab TEXT, Grade TEXT, LimitLevel INTEGER DEFAULT 1, ClassType TEXT DEFAULT '', src_file TEXT DEFAULT '', EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, EquipInfo_BaseStatusId TEXT, EquipInfo_MaxDurability REAL DEFAULT 100.0, EquipInfo_EquipCategory TEXT DEFAULT 'WEAPON', EquipInfo_LimitLevel INTEGER DEFAULT 1)");
    st.execute("CREATE TABLE IF NOT EXISTS role_protocol_status_type(status_key TEXT PRIMARY KEY, status_type TEXT NOT NULL)");
    st.execute("INSERT OR REPLACE INTO role_protocol_status_type VALUES ('MaxHp','Int64'),('MaxMp','Int64'),('AttackPower','Float')");
    st.execute("CREATE TABLE IF NOT EXISTS role_protocol_actor_status_default(status_key TEXT PRIMARY KEY, status_type TEXT, value TEXT)");
    st.execute("INSERT OR REPLACE INTO role_protocol_actor_status_default VALUES ('MaxHp','Int64','1000'),('MaxMp','Int64','600'),('AttackPower','Float','120.0')");
    st.execute("CREATE TABLE IF NOT EXISTS class_actor_status_default(class_id TEXT, status_key TEXT, status_type TEXT, value TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL)");
    st.execute("INSERT OR REPLACE INTO stage_combat_power_setting VALUES ('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),('primary_step_bonus',0.03),('attack_factor',1.0),('critical_BaseProbability',1.0),('critical_DeltaPerValueDiff',1.0),('critical_Min',0.0),('critical_Max',6.0)");
    st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)");
    st.execute("INSERT OR REPLACE INTO stage_combat_power_critical_requirement VALUES (1, 100.0), (60, 100.0)");
    st.execute("CREATE TABLE IF NOT EXISTS p3_status_revision(character_id INTEGER PRIMARY KEY, revision INTEGER NOT NULL DEFAULT 0)");
    st.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER NOT NULL, status_key TEXT NOT NULL, value INTEGER NOT NULL, PRIMARY KEY(character_id, status_key))");
    st.execute("CREATE TABLE IF NOT EXISTS p3_worn(character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL, instance INTEGER NOT NULL DEFAULT 0, visible INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(character_id, tab, slot))");
    st.execute("CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL, slot INTEGER NOT NULL, oid INTEGER NOT NULL, PRIMARY KEY(character_id, slot))");
    st.execute("CREATE TABLE IF NOT EXISTS character_title_slot(character_id INTEGER, slot INTEGER, title_id TEXT, PRIMARY KEY(character_id, slot))");
    st.execute("CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, title_id TEXT, source_quest TEXT, expire_at INTEGER DEFAULT 0)");
    st.execute("CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, tier TEXT, sub INTEGER, min_point INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
    st.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER DEFAULT 0, membership_expire TEXT)");
  }

  private static void seedCatalogRows(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT OR REPLACE INTO ClassInfo(row_id,Id,ClassType,ActionListId,IsSideCharacter,DefaultSkills,InitialSkills) VALUES (2,'BERSERKER','2','WARRIOR','false','BK_DEFAULT_RAGE',''),(3,'SWORD_DEMON','3','WARRIOR','false','SD_DEFAULT_SLASH','" + SHARED_SKILL + "')");
      st.execute("INSERT OR REPLACE INTO Skill VALUES (1,'BK_DEFAULT_RAGE','BERSERKER','',5,1,1,0,1,'','false','false','false','false',0,0,'false','false',0,'ACTIVE')");
      st.execute("INSERT OR REPLACE INTO Skill VALUES (2,'SD_DEFAULT_SLASH','SWORD_DEMON','',5,1,1,0,1,'','false','false','false','false',0,0,'false','false',0,'ACTIVE')");
      st.execute("INSERT OR REPLACE INTO Skill VALUES (3,'" + SHARED_SKILL + "','WARRIOR','BERSERKER|SWORD_DEMON',5,1,1,0,1,'','false','false','false','false',0,0,'false','false',0,'ACTIVE')");
    }
  }

  private static void seedCharacter(Database db, long cid, int classId, long voucherId)
      throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO game_character VALUES(" + cid + ",60,0," + classId + ",'2026-01-01 00:00:00')");
      st.execute("INSERT INTO character_progression VALUES(" + cid + ",20,'2026-01-01 00:00:00')");
      st.execute("INSERT INTO character_skill VALUES(" + cid + ",'RoleSkill_Dash',1,'system',NULL,'2026-01-01','2026-01-01')");
      st.execute("INSERT INTO character_skill VALUES(" + cid + ",'BK_DEFAULT_RAGE',1,'initial',1,'2026-01-01','2026-01-01')");
      st.execute("INSERT INTO character_skill VALUES(" + cid + ",'" + SHARED_SKILL + "',1,'initial',2,'2026-01-01','2026-01-01')");
      st.execute("INSERT INTO character_inventory VALUES(" + voucherId + "," + cid + ",102,'ITEM_CLASS_VOUCHER',1,'','0',1,1,0)");
      AwakeningProgressionDao.setAwakeningPoints(conn, cid, 5);
    }
  }

  private static void seedPostCommitCharacter(Database db, int cid, long nowMs) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("UPDATE game_character SET level=60 WHERE id=" + cid);
      st.execute("INSERT OR REPLACE INTO character_progression(character_id,skill_points) VALUES(" + cid + ",20)");
      st.execute("INSERT OR REPLACE INTO character_skill(character_id,skill_id,level,source) VALUES(" + cid + ",'RoleSkill_Dash',1,'system')");
      st.execute("INSERT OR REPLACE INTO character_skill(character_id,skill_id,level,source) VALUES(" + cid + ",'BK_DEFAULT_RAGE',1,'initial')");
      st.execute("INSERT OR REPLACE INTO character_skill(character_id,skill_id,level,source) VALUES(" + cid + ",'" + SHARED_SKILL + "',1,'initial')");
      st.execute("INSERT OR REPLACE INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab) VALUES(6100," + cid + ",0,0,91001,'ITEM_CLASS_VOUCHER',102,1,0,1)");
      AwakeningProgressionDao.setAwakeningPoints(conn, cid, 5);
    }
    seedPersistedCombatState(db, cid, nowMs + 60_000L, 0.0, 300.0, nowMs);
  }

  private static void seedPersistedCombatState(
      Database db, long cid, long expiresMs, double mp, double maxMp, long updatedMs)
      throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT OR REPLACE INTO character_skill_cooldown(character_id,skill_id,expires_ms) VALUES(" + cid + ",'" + SHARED_SKILL + "'," + expiresMs + ")");
      st.execute("INSERT OR REPLACE INTO character_skill_cooldown(character_id,skill_id,expires_ms) VALUES(" + cid + ",'RoleSkill_Dash'," + expiresMs + ")");
      st.execute("INSERT OR REPLACE INTO character_combat_mp(character_id,mp,max_mp,updated_ms) VALUES(" + cid + "," + mp + "," + maxMp + "," + updatedMs + ")");
    }
  }

  private static Path writeSkillXmlFixture(Path tempDir) throws IOException {
    Path root = tempDir.resolve("skill-res");
    Path skillDir = Files.createDirectories(root.resolve("Common/Database/Skill"));
    Files.writeString(
        skillDir.resolveSibling("SkillList.xml"),
        "<allm><SkillList type='array'><item type='resource' value='/Database/Skill/L003.xml'/></SkillList></allm>");
    Files.writeString(
        skillDir.resolve("L003.xml"),
        "<allm><Skills><item><Id value='" + SHARED_SKILL + "'/><SkillType value='ACTIVE'/>"
            + "<UsableClassTypeList><item value='BERSERKER'/><item value='SWORD_DEMON'/></UsableClassTypeList>"
            + "<SkillDetailInfo><AttackNum value='1'/><MaxLevel value='5'/><MinLevelToLearn value='1'/>"
            + "<LearnInterval value='1'/><AttackPowerRate value='150'/><AttackPowerRatePerLevel value='20'/>"
            + "<ConsumeMp value='40'/><Cooldown value='60.0'/></SkillDetailInfo></item></Skills></allm>");
    Path projDir = Files.createDirectories(root.resolve("Common/Database/Projectile"));
    Files.writeString(
        projDir.resolveSibling("ProjectileList.xml"),
        "<allm><ProjectileList type='array'><item type='resource' value='/Database/Projectile/L003.xml'/></ProjectileList></allm>");
    Files.writeString(
        projDir.resolve("L003.xml"),
        "<allm><item type='Example::Projectile'><Id value='P_SHARED'/><SkillIds value='" + SHARED_SKILL + "'/><AttackPowerRate value='100'/></item></allm>");
    return root;
  }

  private static byte[] castBody(String skillId) {
    return new PacketWriter()
        .u32(ItemHash.of(skillId))
        .fieldTag("Param")
        .u16(Phase8EconomyCodec.MAP_TAG)
        .u32(0)
        .u16(0)
        .f32(0.016f)
        .toByteArray();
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

  private static boolean tableExists(Database db, String table) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT 1 FROM sqlite_schema WHERE type='table' AND name=? COLLATE NOCASE")) {
      ps.setString(1, table);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int countRows(Database db, String sql, long param) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static double readDouble(Database db, String sql, long param) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "Expected row for " + sql);
        return rs.getDouble(1);
      }
    }
  }

  private static void execSql(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
    assertions++;
  }
}
