// 【模块职责】回归验证 TitleLifecycle 饱和到期秒数封顶防毫秒溢出、历史超限行自愈、状态缓存命中及死代码清理。
// 【上游入口与下游输出】独立运行于临时 SQLite 库，验证 TitleLifecycle、TitleSelection、RoleSnapshotProjector 与 PlayerStatusCalculator。
// 【线程模型与不变量】单线程隔离临时库，不修改生产存档；所有饱和到期秒数换算毫秒必须严格为正且不溢出。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后以 javac + java 直接执行，全项 PASS 方可交付。

package org.jfzr.hardening;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.feature.TitleLifecycle;
import org.jfzr.feature.TitleSelection;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.protocol.RoleSnapshotProjector;

public final class L149TitleSaturationAndCleanupTest {
  private static final long SAFE_CAP = TitleLifecycle.MAX_SAFE_EXPIRES_AT_SEC;
  private static final String XML_TIMED_TITLE =
      "<Title>"
          + "<Status><AttackPower>120.0</AttackPower></Status>"
          + "<PeriodOption><Days>7</Days></PeriodOption>"
          + "</Title>";

  private static void check(boolean condition, String detail) {
    if (!condition) {
      throw new AssertionError("FAILED: " + detail);
    }
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      check(rs.next(), "查询必须返回至少一行: " + sql);
      return rs.getLong(1);
    }
  }

  private static Database openSoloDb(Path dbPath) {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.phase4.enabled", "true");
    return new Database(dbPath.toString(), SoloBalance.from(props));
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
      } else if (types[i] == java.util.Set.class) {
        args[i] = java.util.Set.of();
      } else if (types[i] == Map.class) {
        args[i] = Map.of();
      }
    }
    catalogs.put(db, ctor.newInstance(args));
  }

  private static void seedFullSchema(Database db) throws Exception {
    seedCoreTables(db);
    seedEquipmentAndTitleTables(db);
    try (Connection conn = db.open()) {
      QuestAuxiliaryDao.ensureExtSchema(conn);
    }
  }

  private static void seedCoreTables(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER,class_id INTEGER,"
            + "level INTEGER,delete_at TEXT)",
        "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,ClassType INTEGER,EquipCategories TEXT)",
        "CREATE TABLE DefaultStatusData(row_id INTEGER PRIMARY KEY,Key TEXT,StatusType TEXT,Range TEXT)",
        "CREATE TABLE vip_effect_status(vip_step TEXT,step_level INTEGER,status_key TEXT,status_value REAL)",
        "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,vip_point INTEGER,membership_expire TEXT)",
        "CREATE TABLE vip_level_rule(level INTEGER PRIMARY KEY,min_point INTEGER,tier TEXT,sub INTEGER)",
        "CREATE TABLE p3_status_revision(character_id INTEGER PRIMARY KEY,revision INTEGER NOT NULL)",
        "CREATE TABLE p3_worn(character_id INTEGER,tab INTEGER,slot INTEGER,instance INTEGER,"
            + "visible INTEGER DEFAULT 1,pet TEXT DEFAULT '')",
        "CREATE TABLE p4_avatar_visibility(character_id INTEGER,tab INTEGER,slot INTEGER,"
            + "visible INTEGER,PRIMARY KEY(character_id,tab,slot))",
        "CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER)",
        "CREATE TABLE character_quest_permanent_stat(character_id INTEGER,status_key TEXT,value REAL)",
        "INSERT INTO DefaultStatusData VALUES"
            + "(1,'AttackPower','Float',''),"
            + "(2,'CriticalRating','Float',''),"
            + "(3,'Strength','Float',''),"
            + "(4,'MaxHp','Float',''),"
            + "(5,'Defense','Float','')",
        "INSERT INTO ClassInfo VALUES(1,1,'SWORD|HELM|BELT_CAT|RING_CAT')",
        "INSERT INTO game_character VALUES(1,100,1,30,NULL)",
        "INSERT INTO p3_status_revision VALUES(1,1)");
  }

  private static void seedEquipmentAndTitleTables(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE equipment_slot_map(slot TEXT PRIMARY KEY,equip_tab TEXT,tab_index INTEGER,"
            + "slot_index INTEGER,inventory_tab TEXT,enabled INTEGER,required_unlock TEXT)",
        "CREATE TABLE character_quest_equip_unlock(character_id INTEGER,equip_part TEXT,"
            + "PRIMARY KEY(character_id,equip_part))",
        "CREATE TABLE equipment_level_status(level INTEGER,status_key TEXT,factor REAL)",
        "CREATE TABLE item_status_by_level(level INTEGER PRIMARY KEY,attack_power REAL)",
        "CREATE TABLE weapon_display_config(equip_id INTEGER PRIMARY KEY,panel_attack_power REAL)",
        "CREATE TABLE equipment_instance_status(instance_id INTEGER,kind TEXT,status_key TEXT,"
            + "value REAL,source TEXT)",
        "CREATE TABLE item_detail(equip_id INTEGER PRIMARY KEY,item_def_id TEXT,item_level INTEGER,"
            + "grade TEXT,attack_power REAL,src_file TEXT)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,"
            + "EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT,EquipInfo_BaseStatusId TEXT,"
            + "EquipInfo_MaxDurability REAL,EquipInfo_EquipCategory TEXT,EquipInfo_LimitLevel TEXT,"
            + "EquipInfo_PetInfoId TEXT DEFAULT '',EquipInfo_EquipmentSetInfoId TEXT DEFAULT '')",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,tab INTEGER,"
            + "slot_index INTEGER,slot_key INTEGER,item_serial INTEGER,item_serial_hi INTEGER,"
            + "item_id TEXT,item_row_id INTEGER,grade TEXT,durability REAL,stack_count INTEGER,"
            + "equipped INTEGER,enhance_level INTEGER,expire_time TEXT)",
        "CREATE TABLE character_equipment(character_id INTEGER,slot TEXT,equip_id INTEGER,"
            + "instance_id INTEGER,source TEXT,PRIMARY KEY(character_id,slot))",
        "CREATE TABLE quest_title_definition(title_id TEXT PRIMARY KEY,definition_xml TEXT NOT NULL)",
        "CREATE TABLE character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,title_id TEXT NOT NULL,source_quest TEXT NOT NULL,"
            + "UNIQUE(character_id,title_id))",
        "CREATE TABLE p4_selected_title(character_id INTEGER NOT NULL,slot INTEGER NOT NULL,"
            + "oid INTEGER NOT NULL,PRIMARY KEY(character_id,slot))",
        "CREATE TABLE TitleSubGroupInfo(row_id INTEGER PRIMARY KEY,Id TEXT,TitleList TEXT,src_file TEXT)",
        "CREATE TABLE TitleGroupInfo(row_id INTEGER PRIMARY KEY,Id TEXT,TitleSubGroupList TEXT,src_file TEXT)",
        "INSERT INTO quest_title_definition VALUES('Title_Timed','" + XML_TIMED_TITLE + "')",
        "INSERT INTO character_quest_title(character_id,title_id,source_quest)"
            + " VALUES(1,'Title_Timed','Q_TEST')");
  }

  private static void verifyStackedExpirySaturation() {
    check(SAFE_CAP == Long.MAX_VALUE / 1000L, "MAX_SAFE_EXPIRES_AT_SEC 必须等于 Long.MAX_VALUE / 1000L");
    check(SAFE_CAP * 1000L > 0L, "MAX_SAFE_EXPIRES_AT_SEC * 1000L 必须严格为正且不溢出");

    long now = Instant.now().getEpochSecond();
    long hugeDuration = TitleLifecycle.stackedExpiry(now + 3600L, Long.MAX_VALUE, now);
    check(hugeDuration == SAFE_CAP, "超大续期时长必须饱和封顶至 MAX_SAFE_EXPIRES_AT_SEC");
    check(hugeDuration * 1000L > 0L, "饱和结果换算毫秒必须严格为正");

    long fromLegacyMax = TitleLifecycle.stackedExpiry(Long.MAX_VALUE, 3600L, now);
    check(fromLegacyMax == SAFE_CAP, "已有 Long.MAX_VALUE 续期后必须收敛至 MAX_SAFE_EXPIRES_AT_SEC");

    long nearCap = TitleLifecycle.stackedExpiry(SAFE_CAP - 10L, 100L, now);
    check(nearCap == SAFE_CAP, "逼近封顶边界累加溢出必须收敛至 MAX_SAFE_EXPIRES_AT_SEC");

    long normal = TitleLifecycle.stackedExpiry(now + 100L, 600L, now);
    check(normal == now + 700L, "正常续期叠加不应被误封顶");

    check(TitleLifecycle.stackedExpiry(0L, Long.MAX_VALUE, now) == 0L, "永久称号 0L 续期必须保持 0L");
    check(TitleLifecycle.stackedExpiry(now + 100L, 0L, now) == 0L, "duration=0 升级永久必须返回 0L");
    System.out.println("PASS stackedExpiry 饱和封顶与毫秒不溢出校验");
  }

  private static void verifyUpsertMetaClampAndGuard(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("upsert-clamp.db");
    try (Database db = openSoloDb(dbPath)) {
      seedFullSchema(db);
      try (Connection conn = db.open()) {
        boolean rejected = false;
        try {
          TitleLifecycle.upsertMeta(conn, 1L, "Title_Timed", List.of(), -1L);
        } catch (IllegalArgumentException expected) {
          rejected = true;
        }
        check(rejected, "upsertMeta 必须继续拒绝负值 expiresAt");

        TitleLifecycle.upsertMeta(conn, 1L, "Title_Timed", List.of("E1"), Long.MAX_VALUE);
      }
      long persisted =
          queryLong(
              db,
              "SELECT expires_at FROM character_quest_title_meta"
                  + " WHERE character_id=1 AND title_id='Title_Timed'");
      check(persisted == SAFE_CAP, "upsertMeta 写入 Long.MAX_VALUE 时必须封顶落库为 MAX_SAFE_EXPIRES_AT_SEC");
    }
    System.out.println("PASS upsertMeta 写边界封顶与负值拒绝校验");
  }

  private static void verifyCalculatorCacheHitAfterSaturatedRenew(
      Path tempDir, Path resourceRoot) throws Exception {
    Path dbPath = tempDir.resolve("calc-cache-renew.db");
    long now = Instant.now().getEpochSecond();
    try (Database db = openSoloDb(dbPath)) {
      seedFullSchema(db);
      attachDummyCatalog(db);
      exec(
          db,
          "INSERT INTO character_quest_title_meta(character_id,title_id,event_options,expires_at)"
              + " VALUES(1,'Title_Timed','Rare_Drop_05',"
              + (now + 3600L)
              + ")");

      long saturated = TitleSelection.renewAt(db, 1L, "Title_Timed", Long.MAX_VALUE, now);
      check(saturated == SAFE_CAP, "TitleSelection.renewAt 超大续期必须返回 MAX_SAFE_EXPIRES_AT_SEC");
      TitleSelection.setAt(db, 1L, 0, "Title_Timed", now);

      var selected = TitleSelection.selectedDetailsAt(db, 1L, now);
      check(selected.size() == 1 && selected.get(0).expiresAt() == SAFE_CAP,
          "佩戴饱和称号后 selectedDetailsAt 必须返回 MAX_SAFE_EXPIRES_AT_SEC");
      check(selected.get(0).expiresAt() * 1000L > 0L, "selectedDetailsAt 毫秒换算必须严格为正");

      var selectedWire = RoleSnapshotProjector.selectedTitleValuesAt(db, 1L, now);
      @SuppressWarnings("unchecked")
      Map<String, Object> slot0 = (Map<String, Object>) selectedWire.get(0).get("Value");
      check(
          Long.valueOf(RoleSnapshotProjector.PERMANENT_TITLE_EXPIRATION_MICROS)
              .equals(slot0.get("ExpirationTime")),
          "饱和称号 8002 投影仍应安全钳制为永久微秒上限");

      EquipmentDao eqDao = new EquipmentDao(db, resourceRoot.toString());
      PlayerStatusCalculator calc = new PlayerStatusCalculator(db, resourceRoot.toString());
      EquipmentSnapshot snap = eqDao.snapshot(1L);
      PlayerStatusCalculator.Result first = calc.calculate("DEFAULT", 30, snap);
      PlayerStatusCalculator.Result second = calc.calculate("DEFAULT", 30, snap);
      check(first == second, "佩戴饱和到期称号时 PlayerStatusCalculator 必须正常命中缓存");
      check(first.values().getOrDefault("AttackPower", 0.0) >= 120.0,
          "饱和到期称号属性加成必须正常生效");
    }
    System.out.println("PASS 饱和续期称号 PlayerStatusCalculator 缓存命中与协议投影校验");
  }

  private static void verifyLegacyMaxValueRowSelfHeals(
      Path tempDir, Path resourceRoot) throws Exception {
    Path dbPath = tempDir.resolve("legacy-max-self-heal.db");
    long now = Instant.now().getEpochSecond();
    try (Database db = openSoloDb(dbPath)) {
      seedFullSchema(db);
      attachDummyCatalog(db);
      exec(
          db,
          "INSERT INTO character_quest_title_meta(character_id,title_id,event_options,expires_at)"
              + " VALUES(1,'Title_Timed','',"
              + Long.MAX_VALUE
              + ")");
      TitleSelection.setAt(db, 1L, 0, "Title_Timed", now);

      var selected = TitleSelection.selectedDetailsAt(db, 1L, now);
      check(
          selected.size() == 1 && selected.get(0).expiresAt() == SAFE_CAP,
          "历史 Long.MAX_VALUE 记录经 resolveExpiresAt 必须自动钳制为 MAX_SAFE_EXPIRES_AT_SEC");
      check(selected.get(0).expiresAt() * 1000L > 0L, "历史脏行自愈后毫秒换算必须严格为正");

      EquipmentDao eqDao = new EquipmentDao(db, resourceRoot.toString());
      PlayerStatusCalculator calc = new PlayerStatusCalculator(db, resourceRoot.toString());
      EquipmentSnapshot snap = eqDao.snapshot(1L);
      PlayerStatusCalculator.Result first = calc.calculate("DEFAULT", 30, snap);
      PlayerStatusCalculator.Result second = calc.calculate("DEFAULT", 30, snap);
      check(first == second, "历史 Long.MAX_VALUE 脏行自愈后 PlayerStatusCalculator 必须正常命中缓存");
    }
    System.out.println("PASS 历史 Long.MAX_VALUE 存量行自愈与缓存命中校验");
  }

  private static void verifyCombatFloorEffectsRemoved() {
    boolean missing = false;
    try {
      Class.forName("org.jfzr.feature.CombatFloorEffects");
    } catch (ClassNotFoundException expected) {
      missing = true;
    }
    check(missing, "零引用死代码类 org.jfzr.feature.CombatFloorEffects 必须已从产物中彻底移除");
    System.out.println("PASS CombatFloorEffects 死代码类已移除校验");
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path resourceRoot =
        args.length > 0
            ? Path.of(args[0]).toAbsolutePath().normalize()
            : Path.of("resource-minimal").toAbsolutePath().normalize();
    Path tempDir = Files.createTempDirectory("l149-title-saturation-");
    try {
      verifyStackedExpirySaturation();
      verifyUpsertMetaClampAndGuard(tempDir);
      verifyCalculatorCacheHitAfterSaturatedRenew(tempDir, resourceRoot);
      verifyLegacyMaxValueRowSelfHeals(tempDir, resourceRoot);
      verifyCombatFloorEffectsRemoved();
      System.out.println("ALL PASS: L149TitleSaturationAndCleanupTest");
    } finally {
      deleteRecursively(tempDir);
    }
  }
}
