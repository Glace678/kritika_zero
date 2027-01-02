// 【模块职责】L15 专项回归测试：验证 PlayerStatusCalculator 对公会技能状态指纹失效与限时到期自动失效全链路。
// 【上游入口与下游输出】独立临时 SQLite 库与最小公式目录，直测 PlayerStatusCalculator 与 StatusItemProjection 缓存一致性。
// 【线程模型与不变量】单线程隔离临时库；p3_status_revision 不变时，公会技能激活/升级/续期/洗点/停用/删行/自然到期均必须准确失效缓存。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后以 javac --release 21 + java 运行，全项 PASS 方可交付。

package org.jfzr.hardening;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.game.PlayerStatusCalculator;

public final class L15GuildSkillStatusCacheTest {
  private static int checks;

  private L15GuildSkillStatusCacheTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l15-guild-skill-cache-");
    try {
      Path resDir = work.resolve("res");
      writeMinimalResources(resDir);
      testActivationUpgradeAndRenewal(work.resolve("activation-upgrade-renew.db"), resDir);
      testNaturalExpiryAutoInvalidation(work.resolve("natural-expiry.db"), resDir);
      testResetSweeperAndDeleteInvalidation(work.resolve("reset-sweep-delete.db"), resDir);
      testPermanentMissingTablesGuildlessAndIsolation(work, resDir);
      System.out.println("PASS L15GuildSkillStatusCacheTest checks=" + checks);
    } finally {
      deleteTree(work);
    }
  }

  private static void testActivationUpgradeAndRenewal(Path dbPath, Path resDir) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedStatusAndGuildSchema(db, true);
      attachDummyCatalog(db);
      PlayerStatusCalculator calc = new PlayerStatusCalculator(db, resDir.toString());
      EquipmentSnapshot snap = emptySnapshot(101L);

      PlayerStatusCalculator.Result base1 = calc.calculate("DEFAULT", 1, snap);
      PlayerStatusCalculator.Result base2 = calc.calculate("DEFAULT", 1, snap);
      require(base1 == base2, "baseline calculation hits cache");
      requireStat(base1, "AttackPower", 46.0, "baseline AttackPower is 46.0");

      long now = System.currentTimeMillis();
      exec(db, "INSERT INTO guild_skill_state(guild_id,skill_id,level,sp_cost,"
          + "expiration_time_ms,buff_active,updated_at) "
          + "VALUES(10,'GUILD_ATK_01',1,1," + (now + 60_000L) + ",1," + now + ")");

      PlayerStatusCalculator.Result activated = calc.calculate("DEFAULT", 1, snap);
      require(activated != base1, "activation invalidates cache without p3_status_revision bump");
      requireStat(activated, "AttackPower", 1046.0, "lv1 guild skill adds +1000 AttackPower");
      require(calc.calculate("DEFAULT", 1, snap) == activated, "activated state re-caches cleanly");

      exec(db, "UPDATE guild_skill_state SET level=2 WHERE guild_id=10 AND skill_id='GUILD_ATK_01'");
      PlayerStatusCalculator.Result upgraded = calc.calculate("DEFAULT", 1, snap);
      require(upgraded != activated, "level upgrade invalidates cache at same updated_at");
      requireStat(upgraded, "AttackPower", 2546.0, "lv2 guild skill updates bonus to +2500");

      long shortExp = System.currentTimeMillis() + 500L;
      exec(db, "UPDATE guild_skill_state SET expiration_time_ms=" + shortExp
          + ", updated_at=" + (now + 10L)
          + " WHERE guild_id=10 AND skill_id='GUILD_ATK_01'");
      PlayerStatusCalculator.Result renewed = calc.calculate("DEFAULT", 1, snap);
      require(renewed != upgraded, "expiration/updated_at change invalidates cache");
      requireStat(renewed, "AttackPower", 2546.0, "renewed lv2 skill preserves +2500 AttackPower");

      Thread.sleep(650L);
      PlayerStatusCalculator.Result afterShortExp = calc.calculate("DEFAULT", 1, snap);
      require(afterShortExp != renewed, "updated short expiration triggers automatic expiry");
      requireStat(afterShortExp, "AttackPower", 46.0, "expired renewed skill drops back to 46.0");
    }
  }

  private static void testNaturalExpiryAutoInvalidation(Path dbPath, Path resDir) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedStatusAndGuildSchema(db, true);
      attachDummyCatalog(db);
      long now = System.currentTimeMillis();
      exec(db, "INSERT INTO guild_skill_state(guild_id,skill_id,level,sp_cost,"
          + "expiration_time_ms,buff_active,updated_at) "
          + "VALUES(10,'GUILD_ATK_01',1,1," + (now + 500L) + ",1," + now + ")");

      PlayerStatusCalculator calc = new PlayerStatusCalculator(db, resDir.toString());
      EquipmentSnapshot snap = emptySnapshot(101L);

      PlayerStatusCalculator.Result active1 = calc.calculate("DEFAULT", 1, snap);
      PlayerStatusCalculator.Result active2 = calc.calculate("DEFAULT", 1, snap);
      require(active1 == active2, "timed guild skill hits cache before expiry");
      requireStat(active1, "AttackPower", 1046.0, "timed guild skill grants +1000 before expiry");

      Thread.sleep(650L);
      PlayerStatusCalculator.Result expired = calc.calculate("DEFAULT", 1, snap);
      require(expired != active1, "natural expiry invalidates cache without any DB writes");
      requireStat(expired, "AttackPower", 46.0, "expired guild skill drops back to 46.0");
    }
  }

  private static void testResetSweeperAndDeleteInvalidation(Path dbPath, Path resDir)
      throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedStatusAndGuildSchema(db, true);
      attachDummyCatalog(db);
      PlayerStatusCalculator calc = new PlayerStatusCalculator(db, resDir.toString());
      EquipmentSnapshot snap = emptySnapshot(101L);
      long future = System.currentTimeMillis() + 60_000L;

      exec(db, "INSERT INTO guild_skill_state(guild_id,skill_id,level,sp_cost,"
          + "expiration_time_ms,buff_active,updated_at) "
          + "VALUES(10,'GUILD_ATK_01',1,1," + future + ",1," + (future - 60_000L) + ")");
      PlayerStatusCalculator.Result active = calc.calculate("DEFAULT", 1, snap);
      requireStat(active, "AttackPower", 1046.0, "active skill cached before reset");

      exec(db, "UPDATE guild_skill_state SET level=0, buff_active=0, expiration_time_ms=0 "
          + "WHERE guild_id=10 AND skill_id='GUILD_ATK_01'");
      PlayerStatusCalculator.Result afterReset = calc.calculate("DEFAULT", 1, snap);
      require(afterReset != active, "skill reset invalidates cache immediately");
      requireStat(afterReset, "AttackPower", 46.0, "reset drops AttackPower back to 46.0");

      exec(db, "UPDATE guild_skill_state SET level=1, buff_active=1, expiration_time_ms=" + future
          + " WHERE guild_id=10 AND skill_id='GUILD_ATK_01'");
      requireStat(calc.calculate("DEFAULT", 1, snap), "AttackPower", 1046.0,
          "re-enabled skill restores +1000");

      exec(db, "UPDATE guild_skill_state SET buff_active=0 "
          + "WHERE guild_id=10 AND skill_id='GUILD_ATK_01'");
      requireStat(calc.calculate("DEFAULT", 1, snap), "AttackPower", 46.0,
          "sweeper buff_active=0 invalidates cache immediately");

      exec(db, "UPDATE guild_skill_state SET buff_active=1 "
          + "WHERE guild_id=10 AND skill_id='GUILD_ATK_01'");
      requireStat(calc.calculate("DEFAULT", 1, snap), "AttackPower", 1046.0,
          "re-activated skill before delete");

      exec(db, "DELETE FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'");
      requireStat(calc.calculate("DEFAULT", 1, snap), "AttackPower", 46.0,
          "deleting guild_skill_state row invalidates cache immediately");
    }
  }

  private static void testPermanentMissingTablesGuildlessAndIsolation(Path work, Path resDir)
      throws Exception {
    try (Database db = new Database(work.resolve("perm-and-isolation.db").toString())) {
      seedStatusAndGuildSchema(db, true);
      attachDummyCatalog(db);
      long now = System.currentTimeMillis();
      exec(db, "INSERT INTO guild_skill_state(guild_id,skill_id,level,sp_cost,"
          + "expiration_time_ms,buff_active,updated_at) "
          + "VALUES(10,'GUILD_ATK_01',1,1,0,1," + now + ")");

      PlayerStatusCalculator calc = new PlayerStatusCalculator(db, resDir.toString());
      EquipmentSnapshot guildASnap = emptySnapshot(101L);
      EquipmentSnapshot guildBSnap = emptySnapshot(102L);
      EquipmentSnapshot guildlessSnap = emptySnapshot(103L);
      EquipmentSnapshot invalidCharSnap = emptySnapshot(0L);

      PlayerStatusCalculator.Result perm1 = calc.calculate("DEFAULT", 1, guildASnap);
      Thread.sleep(50L);
      PlayerStatusCalculator.Result perm2 = calc.calculate("DEFAULT", 1, guildASnap);
      require(perm1 == perm2, "permanent skill (expiration_time_ms=0) keeps cache hit");
      requireStat(perm1, "AttackPower", 1046.0, "permanent skill adds +1000 AttackPower");

      PlayerStatusCalculator.Result guildless1 = calc.calculate("DEFAULT", 1, guildlessSnap);
      PlayerStatusCalculator.Result guildless2 = calc.calculate("DEFAULT", 1, guildlessSnap);
      require(guildless1 == guildless2, "guildless character caches normally");
      requireStat(guildless1, "AttackPower", 46.0, "guildless character has baseline AttackPower");

      PlayerStatusCalculator.Result invalidChar = calc.calculate("DEFAULT", 1, invalidCharSnap);
      requireStat(invalidChar, "AttackPower", 46.0, "invalid characterId <= 0 falls back safely");

      exec(db, "INSERT INTO guild_skill_state(guild_id,skill_id,level,sp_cost,"
          + "expiration_time_ms,buff_active,updated_at) "
          + "VALUES(20,'GUILD_ATK_01',1,1," + (now + 60_000L) + ",1," + now + ")");
      PlayerStatusCalculator.Result guildAAfterBChange = calc.calculate("DEFAULT", 1, guildASnap);
      require(guildAAfterBChange == perm1,
          "guild B skill change must not invalidate guild A cache");
      requireStat(calc.calculate("DEFAULT", 1, guildBSnap), "AttackPower", 1046.0,
          "guild B member receives guild B skill bonus");
    }

    try (Database legacyDb = new Database(work.resolve("no-guild-skill-table.db").toString())) {
      seedStatusAndGuildSchema(legacyDb, false);
      attachDummyCatalog(legacyDb);
      PlayerStatusCalculator calc = new PlayerStatusCalculator(legacyDb, resDir.toString());
      EquipmentSnapshot snap = emptySnapshot(101L);
      PlayerStatusCalculator.Result first = calc.calculate("DEFAULT", 1, snap);
      PlayerStatusCalculator.Result second = calc.calculate("DEFAULT", 1, snap);
      require(first == second, "legacy DB without guild_skill_state caches without error");
      requireStat(first, "AttackPower", 46.0, "legacy DB returns baseline AttackPower");
    }
  }

  private static EquipmentSnapshot emptySnapshot(long characterId) {
    return new EquipmentSnapshot(characterId, List.of(), "eq-rev-1", Map.of());
  }

  private static void seedStatusAndGuildSchema(Database db, boolean createGuildSkillTable)
      throws Exception {
    exec(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, class_id INTEGER,"
            + " level INTEGER, delete_at TEXT)",
        "CREATE TABLE DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT,"
            + " Range TEXT)",
        "CREATE TABLE vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT,"
            + " status_value REAL)",
        "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER,"
            + " membership_expire TEXT)",
        "CREATE TABLE vip_level_rule(level INTEGER PRIMARY KEY, min_point INTEGER, tier TEXT,"
            + " sub INTEGER)",
        "CREATE TABLE p3_status_revision(character_id INTEGER PRIMARY KEY, revision INTEGER NOT NULL)",
        "CREATE TABLE p3_worn(character_id INTEGER, tab INTEGER, slot INTEGER, instance INTEGER,"
            + " visible INTEGER DEFAULT 1, pet TEXT DEFAULT '')",
        "CREATE TABLE p4_avatar_visibility(character_id INTEGER, tab INTEGER, slot INTEGER,"
            + " visible INTEGER, PRIMARY KEY(character_id, tab, slot))",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT,"
            + " EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, EquipInfo_BaseStatusId TEXT,"
            + " EquipInfo_MaxDurability REAL, EquipInfo_EquipCategory TEXT, EquipInfo_LimitLevel TEXT,"
            + " EquipInfo_PetInfoId TEXT DEFAULT '', EquipInfo_EquipmentSetInfoId TEXT DEFAULT '')",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER,"
            + " slot_key INTEGER, slot_index INTEGER, item_serial INTEGER,"
            + " item_serial_hi INTEGER DEFAULT 0, item_row_id INTEGER, item_id TEXT,"
            + " tab INTEGER, equipped INTEGER, grade TEXT DEFAULT 'RARE',"
            + " durability REAL DEFAULT 100.0, enhance_level INTEGER DEFAULT 0, expire_time TEXT)",
        "CREATE TABLE character_equipment(character_id INTEGER, slot TEXT, equip_id INTEGER,"
            + " instance_id INTEGER, source TEXT, PRIMARY KEY(character_id, slot))",
        "CREATE TABLE quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)",
        "CREATE TABLE character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " character_id INTEGER NOT NULL, title_id TEXT NOT NULL, source_quest TEXT NOT NULL,"
            + " UNIQUE(character_id, title_id))",
        "CREATE TABLE p4_selected_title(character_id INTEGER NOT NULL, slot INTEGER NOT NULL,"
            + " oid INTEGER NOT NULL, PRIMARY KEY(character_id, slot))",
        "CREATE TABLE TitleSubGroupInfo(row_id INTEGER PRIMARY KEY, Id TEXT, TitleList TEXT,"
            + " src_file TEXT)",
        "CREATE TABLE TitleGroupInfo(row_id INTEGER PRIMARY KEY, Id TEXT, TitleSubGroupList TEXT,"
            + " src_file TEXT)",
        "CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL)",
        "CREATE TABLE character_quest_permanent_stat(character_id INTEGER, status_key TEXT,"
            + " value REAL)",
        "CREATE TABLE Skill(row_id INTEGER PRIMARY KEY, src_file TEXT, Id TEXT,"
            + " SkillDetailInfo_MaxLevel INTEGER, SkillDetailInfo_SpToLearn INTEGER,"
            + " SkillDetailInfo_MinLevelToLearn INTEGER, SkillDetailInfo_LearnInterval INTEGER)",
        "CREATE TABLE IncreaseStatusInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
            + " _parent_row_id TEXT, SkillLevelRange TEXT)",
        "CREATE TABLE IncreaseStatus(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
            + " _parent_row_id TEXT, Id TEXT, IncreaseType TEXT, Value REAL)",
        "INSERT INTO DefaultStatusData VALUES"
            + "(1,'AttackPower','Float',''),"
            + "(2,'MaxHp','Float',''),"
            + "(3,'CriticalDamageRate','Float',''),"
            + "(4,'DamagePlusRate','Float',''),"
            + "(5,'DamagePlus','Float',''),"
            + "(6,'DamageMinusRate','Float',''),"
            + "(7,'DamageMinus','Float',''),"
            + "(8,'TierAttackPower','Float',''),"
            + "(9,'CriticalDamageRatePlusToMonster','Float','')",
        "INSERT INTO game_character VALUES(101,1,1,1,NULL),(102,2,1,1,NULL),(103,3,1,1,NULL)",
        "INSERT INTO p3_status_revision VALUES(101,1),(102,1),(103,1)",
        "INSERT INTO guild_member VALUES(101,10),(102,20)",
        "INSERT INTO Skill VALUES(1,'Skill/Guild.xml','GUILD_ATK_01',2,1,2,1)",
        "INSERT INTO IncreaseStatusInfo VALUES(10,'Skill','1','(1,1)'),(11,'Skill','1','(2,2)')",
        "INSERT INTO IncreaseStatus VALUES"
            + "(100,'IncreaseStatusInfo','10','AttackPower','ADD',1000.0),"
            + "(101,'IncreaseStatusInfo','11','AttackPower','ADD',2500.0)");
    try (Connection conn = db.open()) {
      QuestAuxiliaryDao.ensureExtSchema(conn);
      if (createGuildSkillTable) {
        GuildDao.ensureLifecycleSchema(conn);
      }
    }
  }

  private static void writeMinimalResources(Path resDir) throws Exception {
    Path formulaDir = resDir.resolve("Common/Script/Formula");
    Files.createDirectories(formulaDir);
    String playerStatusLua = """
        PlayerStatus["DEFAULT"]["AttackPower"].Basis = 46;
        PlayerStatus["DEFAULT"]["AttackPower"].Increment = 10;
        PlayerStatus["DEFAULT"]["MaxHp"].Basis = 1000;
        PlayerStatus["DEFAULT"]["MaxHp"].Increment = 100;
        """;
    Files.writeString(
        formulaDir.resolve("PlayerStatus.lua"), playerStatusLua, StandardCharsets.UTF_8);

    String updateStatusLua = """
        local hasFloatStatusList = { "CriticalDamageRate", "DamagePlusRate", "DamagePlus", "DamageMinusRate", "DamageMinus", "TierAttackPower", "CriticalDamageRatePlusToMonster" }
        function CommonStatusInit(actor)
          actor:SetFloat("CriticalDamageRate", 1.5);
          actor:SetFloat("DamagePlusRate", 0.0);
          actor:SetFloat("DamagePlus", 0.0);
          actor:SetFloat("DamageMinusRate", 0.0);
          actor:SetFloat("DamageMinus", 0.0);
          actor:SetFloat("TierAttackPower", 0.0);
          actor:SetFloat("CriticalDamageRatePlusToMonster", 0.0);
        end
        function CalculatePlayerStatus(actor)
        end
        """;
    Files.writeString(
        formulaDir.resolve("UpdateStatus.lua"), updateStatusLua, StandardCharsets.UTF_8);
  }

  @SuppressWarnings("unchecked")
  private static void attachDummyCatalog(Database db) throws Exception {
    Field catalogsField = SoloGuildProgress.class.getDeclaredField("CATALOGS");
    catalogsField.setAccessible(true);
    Map<Database, Object> catalogs = (Map<Database, Object>) catalogsField.get(null);
    Class<?> catalogClass = Class.forName("org.jfzr.feature.AppearanceCatalog");
    var ctor = catalogClass.getDeclaredConstructors()[0];
    ctor.setAccessible(true);
    Object[] args = new Object[ctor.getParameterCount()];
    Class<?>[] types = ctor.getParameterTypes();
    for (int i = 0; i < types.length; i++) {
      if (types[i] == int.class) {
        args[i] = 0;
      } else if (types[i] == String.class) {
        args[i] = "";
      } else if (types[i] == List.class) {
        args[i] = List.of();
      } else if (types[i] == Set.class) {
        args[i] = Set.of();
      } else if (types[i] == Map.class) {
        args[i] = Map.of();
      }
    }
    catalogs.put(db, ctor.newInstance(args));
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static void requireStat(
      PlayerStatusCalculator.Result res, String key, double expected, String message) {
    Double actual = res.values().get(key);
    require(actual != null && Math.abs(actual - expected) < 1e-6,
        message + " (expected=" + expected + ", actual=" + actual + ")");
  }

  private static void require(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path p : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
