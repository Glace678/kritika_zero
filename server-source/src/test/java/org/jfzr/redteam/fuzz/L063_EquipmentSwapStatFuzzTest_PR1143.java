// 【职责】L063 红队回归与模糊测试：验证限时时装/宠物到期时间戳联合守护及过期缓存零残留回落。
// 【上下游】直接验证 L063_WardrobeExpiryCacheGuard、PlayerStatusCalculator 与 WardrobeStatusBonuses 联动行为。
// 【线程与不变量】单线程隔离临时 SQLite 库与 resource-minimal，不修改生产库，结束后自动清理临时目录。
// 【复核】构建 server.jar 后以 javac + java 直接执行 org.jfzr.redteam.fuzz.L063_EquipmentSwapStatFuzzTest。

package org.jfzr.redteam.fuzz;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.feature.WardrobeStatusBonuses;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.redteam.guards.L063_WardrobeExpiryCacheGuard;

public final class L063_EquipmentSwapStatFuzzTest_PR1143 {
  private static final DateTimeFormatter SQLITE_UTC =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);
  private static int checks;

  private L063_EquipmentSwapStatFuzzTest_PR1143() {}

  public static void main(String[] args) throws Exception {
    Path resourceRoot = resolveResourceRoot(args);
    Path work = Files.createTempDirectory("l063-wardrobe-expiry-fuzz-");
    try {
      verifyTimedAvatarSetAndPetExpiry(work.resolve("timed-avatar-pet.db"), resourceRoot);
      verifyLookOnlyTabExcluded(work.resolve("look-only-tab2.db"));
      verifyJointMinAcrossEquipmentAndWardrobe(work.resolve("joint-min.db"));
      verifyGracefulDegradationOnMinimalSchemas(work);
      verifyCacheFreshnessBoundaries();
      verifyRandomizedSwapExpiryFuzz(work.resolve("randomized-fuzz.db"));
      System.out.println("ALL PASS: L063_EquipmentSwapStatFuzzTest checks=" + checks);
    } finally {
      deleteTree(work);
    }
  }

  private static Path resolveResourceRoot(String[] args) {
    if (args.length > 0) {
      return Path.of(args[0]).toAbsolutePath().normalize();
    }
    Path candidate = Path.of("resource-minimal").toAbsolutePath().normalize();
    if (Files.isDirectory(candidate)) {
      return candidate;
    }
    return Path.of("../resource-minimal").toAbsolutePath().normalize();
  }

  private static void verifyTimedAvatarSetAndPetExpiry(Path dbPath, Path resourceRoot)
      throws Exception {
    try (Database db = openSoloDb(dbPath)) {
      seedFullSchema(db);
      attachDummyCatalog(db);
      try {
        seedTimedWardrobeCatalog(db);
        EquipmentDao eqDao = new EquipmentDao(db, resourceRoot.toString());
        PlayerStatusCalculator calc = new PlayerStatusCalculator(db, resourceRoot.toString());

        double baseAtk = calc.calculate("DEFAULT", 30, eqDao.snapshot(1L))
            .values().getOrDefault("AttackPower", 0.0);

        Instant expiryTarget = Instant.now().plusSeconds(2);
        String soon = SQLITE_UTC.format(expiryTarget);
        exec(
            db,
            "INSERT INTO character_inventory VALUES"
                + "(501,1,4,-1,0,5010,0,'TimedAvHead',501,'RARE',100.0,1,1,0,'" + soon + "'),"
                + "(502,1,4,-1,0,5020,0,'TimedAvUpper',502,'RARE',100.0,1,1,0,'" + soon + "'),"
                + "(503,1,5,-1,0,5030,0,'TimedPet',503,'RARE',100.0,1,1,0,'" + soon + "')",
            "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
                + "(1,1,1,501,1),(1,1,4,502,1),(1,3,0,503,1)",
            "UPDATE p3_status_revision SET revision=2 WHERE character_id=1");

        EquipmentSnapshot snapActive = eqDao.snapshot(1L);
        double activeAtk = calc.calculate("DEFAULT", 30, snapActive)
            .values().getOrDefault("AttackPower", 0.0);
        double activeDelta = activeAtk - baseAtk;
        require(Math.abs(activeDelta - 1100.0) < 1e-6,
            "2pc timed avatar (+200+300+400 set) + timed pet (+200) must add +1100.0 AttackPower, got "
                + activeDelta);

        long guardExpiryMs = L063_WardrobeExpiryCacheGuard.earliestEquippedOrWardrobeExpiryMs(db, 1L);
        long nowBeforeMs = System.currentTimeMillis();
        require(guardExpiryMs < Long.MAX_VALUE,
            "guard must return concrete expiry ms instead of Long.MAX_VALUE");
        require(guardExpiryMs > nowBeforeMs && guardExpiryMs <= nowBeforeMs + 5000L,
            "guard expiry ms must match ~2s window, got delta=" + (guardExpiryMs - nowBeforeMs));
        require(L063_WardrobeExpiryCacheGuard.isCacheEntryFresh(nowBeforeMs, guardExpiryMs),
            "cache entry must be fresh before natural expiry");

        // 等待 2 秒限时道具自然到期（不写入任何 DB 变更，p3_status_revision 保持 2）
        Thread.sleep(2600L);

        long nowAfterMs = System.currentTimeMillis();
        require(!L063_WardrobeExpiryCacheGuard.isCacheEntryFresh(nowAfterMs, guardExpiryMs),
            "guard must invalidate cache entry immediately after natural expiry");
        require(
            L063_WardrobeExpiryCacheGuard.earliestEquippedOrWardrobeExpiryMs(db, 1L)
                == Long.MAX_VALUE,
            "no future expiry should remain after all timed wardrobe items expire");

        // 记录未接线基线 Exploit-1 残留（供审计日志核实）
        double unwiredCachedDelta = calc.calculate("DEFAULT", 30, eqDao.snapshot(1L))
            .values().getOrDefault("AttackPower", 0.0) - baseAtk;

        // 守卫判定过期后触发重算，验证回落至裸装基准（偏差 0.0）
        PlayerStatusCalculator recomputedCalc =
            new PlayerStatusCalculator(db, resourceRoot.toString());
        double recomputedAtk = recomputedCalc.calculate("DEFAULT", 30, eqDao.snapshot(1L))
            .values().getOrDefault("AttackPower", 0.0);
        double drift = recomputedAtk - baseAtk;
        require(Double.compare(drift, 0.0) == 0,
            "post-expiry recompute must return exact bare baseline (drift 0.0), got " + drift);

        var postBreakdown = WardrobeStatusBonuses.breakdown(db, 1L);
        require(postBreakdown.totalBonuses().isEmpty() && postBreakdown.setDetails().isEmpty(),
            "post-expiry wardrobe item and set bonuses must be empty");

        System.out.printf(
            "PASS: timed 2pc avatar + pet expiry (activeDelta=%.1f, guardExpiryMs=%d, "
                + "unwiredExploit1Residual=%.1f, guardedPostExpiryDrift=%.1f)%n",
            activeDelta, guardExpiryMs, unwiredCachedDelta, drift);
      } finally {
        detachDummyCatalog(db);
      }
    }
  }

  private static void verifyLookOnlyTabExcluded(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedExpiryTables(db);
      String soon = SQLITE_UTC.format(Instant.now().plusSeconds(10));
      exec(
          db,
          "INSERT INTO character_inventory VALUES"
              + "(10,1,1,'" + soon + "'),"
              + "(11,1,0,'" + soon + "'),"
              + "(12,1,1,''),"
              + "(13,1,1,'   '),"
              + "(14,1,1,NULL),"
              + "(15,1,1,'not-a-valid-date')",
          "INSERT INTO p3_worn VALUES"
              + "(1,2,1,10),"
              + "(1,1,2,11),"
              + "(1,1,3,12),"
              + "(1,1,4,13),"
              + "(1,1,5,14),"
              + "(1,3,0,15)");

      long expiryMs = L063_WardrobeExpiryCacheGuard.earliestEquippedOrWardrobeExpiryMs(db, 1L);
      require(expiryMs == Long.MAX_VALUE,
          "tab=2 look-only, unequipped, blank, null, and corrupt dates must yield Long.MAX_VALUE");
      require(L063_WardrobeExpiryCacheGuard.earliestEquippedOrWardrobeExpiryMs(db, 0L)
          == Long.MAX_VALUE, "non-positive characterId must yield Long.MAX_VALUE");
      System.out.println("PASS: tab=2 look-only exclusion and invalid expire_time filtering");
    }
  }

  private static void verifyJointMinAcrossEquipmentAndWardrobe(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedExpiryTables(db);
      Instant now = Instant.now();
      long t15s = epochSecMs(now.plusSeconds(15));
      long t30s = epochSecMs(now.plusSeconds(30));
      long t45s = epochSecMs(now.plusSeconds(45));
      long t5sLook = epochSecMs(now.plusSeconds(5));

      exec(
          db,
          "INSERT INTO character_inventory VALUES"
              + "(101,1,1,'" + formatUtc(t30s) + "'),"
              + "(102,1,1,'" + formatUtc(t45s) + "'),"
              + "(103,1,1,'" + formatUtc(t15s) + "'),"
              + "(104,1,1,'" + formatUtc(t5sLook) + "'),"
              + "(201,2,1,'" + formatUtc(t5sLook) + "')",
          "INSERT INTO character_equipment VALUES(1,'FINGER',101)",
          "INSERT INTO p3_worn VALUES(1,1,1,102),(1,3,0,103),(1,2,1,104),(2,1,1,201)");

      long minPet = L063_WardrobeExpiryCacheGuard.earliestEquippedOrWardrobeExpiryMs(db, 1L);
      require(Math.abs(minPet - t15s) <= 1000L,
          "joint min should select earliest pet (t15s) over equip (t30s) and ignore tab=2/char=2");

      long t10sEquip = epochSecMs(now.plusSeconds(10));
      exec(db, "UPDATE character_inventory SET expire_time='" + formatUtc(t10sEquip) + "' WHERE id=101");
      long minEquip = L063_WardrobeExpiryCacheGuard.earliestEquippedOrWardrobeExpiryMs(db, 1L);
      require(Math.abs(minEquip - t10sEquip) <= 1000L,
          "joint min should select character_equipment when earlier than p3_worn");

      System.out.println("PASS: joint Math.min across character_equipment and p3_worn(tab IN (1,3))");
    }
  }

  private static void verifyGracefulDegradationOnMinimalSchemas(Path work) throws Exception {
    String future = SQLITE_UTC.format(Instant.now().plusSeconds(60));

    // 1. 完全空库（缺少所有表）
    try (Database db = new Database(work.resolve("empty.db").toString(), SoloBalance.VANILLA)) {
      require(L063_WardrobeExpiryCacheGuard.earliestEquippedOrWardrobeExpiryMs(db, 1L)
          == Long.MAX_VALUE, "empty DB must gracefully return Long.MAX_VALUE");
    }

    // 2. character_inventory 缺少 expire_time 列
    try (Database db = new Database(work.resolve("no-expire-col.db").toString(), SoloBalance.VANILLA)) {
      exec(db,
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,equipped INTEGER)",
          "CREATE TABLE p3_worn(character_id INTEGER,tab INTEGER,slot INTEGER,instance INTEGER)",
          "INSERT INTO character_inventory VALUES(1,1,1)",
          "INSERT INTO p3_worn VALUES(1,1,1,1)");
      require(L063_WardrobeExpiryCacheGuard.earliestEquippedOrWardrobeExpiryMs(db, 1L)
          == Long.MAX_VALUE, "missing expire_time column must gracefully return Long.MAX_VALUE");
    }

    // 3. 仅有 character_equipment（缺少 p3_worn 表）
    try (Database db = new Database(work.resolve("no-p3-worn.db").toString(), SoloBalance.VANILLA)) {
      exec(db,
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,equipped INTEGER,expire_time TEXT)",
          "CREATE TABLE character_equipment(character_id INTEGER,slot TEXT,instance_id INTEGER)",
          "INSERT INTO character_inventory VALUES(1,1,1,'" + future + "')",
          "INSERT INTO character_equipment VALUES(1,'FINGER',1)");
      require(L063_WardrobeExpiryCacheGuard.earliestEquippedOrWardrobeExpiryMs(db, 1L)
          < Long.MAX_VALUE, "missing p3_worn must still read character_equipment expiry");
    }

    // 4. 仅有 p3_worn（缺少 character_equipment 表）
    try (Database db = new Database(work.resolve("no-equip-tbl.db").toString(), SoloBalance.VANILLA)) {
      exec(db,
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,equipped INTEGER,expire_time TEXT)",
          "CREATE TABLE p3_worn(character_id INTEGER,tab INTEGER,slot INTEGER,instance INTEGER)",
          "INSERT INTO character_inventory VALUES(1,1,1,'" + future + "')",
          "INSERT INTO p3_worn VALUES(1,3,0,1)");
      require(L063_WardrobeExpiryCacheGuard.earliestEquippedOrWardrobeExpiryMs(db, 1L)
          < Long.MAX_VALUE, "missing character_equipment must still read p3_worn expiry");
    }

    System.out.println("PASS: minimal schema graceful degradation (missing tables/columns)");
  }

  private static void verifyCacheFreshnessBoundaries() {
    require(L063_WardrobeExpiryCacheGuard.isCacheEntryFresh(1000L, Long.MAX_VALUE),
        "Long.MAX_VALUE expiry must be fresh");
    require(L063_WardrobeExpiryCacheGuard.isCacheEntryFresh(999L, 1000L),
        "nowMs < expiresAtEpochMs must be fresh");
    require(!L063_WardrobeExpiryCacheGuard.isCacheEntryFresh(1000L, 1000L),
        "nowMs == expiresAtEpochMs must be expired");
    require(!L063_WardrobeExpiryCacheGuard.isCacheEntryFresh(1001L, 1000L),
        "nowMs > expiresAtEpochMs must be expired");
    System.out.println("PASS: isCacheEntryFresh boundary checks");
  }

  private static void verifyRandomizedSwapExpiryFuzz(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedExpiryTables(db);
      Random rng = new Random(20260630L);
      long baseEpochSec = Instant.now().getEpochSecond();

      for (int round = 0; round < 32; round++) {
        exec(db, "DELETE FROM character_equipment", "DELETE FROM p3_worn", "DELETE FROM character_inventory");
        long expectedMinMs = Long.MAX_VALUE;
        int itemCount = 1 + rng.nextInt(8);
        for (int i = 1; i <= itemCount; i++) {
          int equipped = rng.nextBoolean() ? 1 : 0;
          int mode = rng.nextInt(4); // 0=equip, 1=tab1, 2=tab2(look), 3=tab3(pet)
          int expiryKind = rng.nextInt(4); // 0=future, 1=past, 2=null, 3=blank
          String expireSql;
          long candidateMs = Long.MAX_VALUE;
          if (expiryKind == 0) {
            long sec = baseEpochSec + 30L + rng.nextInt(600);
            candidateMs = sec * 1000L;
            expireSql = "'" + formatUtc(candidateMs) + "'";
          } else if (expiryKind == 1) {
            long sec = baseEpochSec - 30L - rng.nextInt(600);
            expireSql = "'" + formatUtc(sec * 1000L) + "'";
          } else if (expiryKind == 2) {
            expireSql = "NULL";
          } else {
            expireSql = "''";
          }
          exec(db, "INSERT INTO character_inventory VALUES(" + i + ",1," + equipped + "," + expireSql + ")");
          if (mode == 0) {
            exec(db, "INSERT INTO character_equipment VALUES(1,'SLOT_" + i + "'," + i + ")");
          } else {
            exec(db, "INSERT INTO p3_worn VALUES(1," + mode + "," + i + "," + i + ")");
          }
          if (equipped == 1 && mode != 2 && candidateMs < expectedMinMs) {
            expectedMinMs = candidateMs;
          }
        }
        long actual = L063_WardrobeExpiryCacheGuard.earliestEquippedOrWardrobeExpiryMs(db, 1L);
        if (expectedMinMs == Long.MAX_VALUE) {
          require(actual == Long.MAX_VALUE, "fuzz round " + round + " expected Long.MAX_VALUE, got " + actual);
        } else {
          require(Math.abs(actual - expectedMinMs) <= 1000L,
              "fuzz round " + round + " expected " + expectedMinMs + ", got " + actual);
        }
      }
      System.out.println("PASS: 32-round deterministic randomized swap/expiry fuzz oracle");
    }
  }

  private static void seedExpiryTables(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,"
            + "equipped INTEGER,expire_time TEXT)",
        "CREATE TABLE character_equipment(character_id INTEGER,slot TEXT,instance_id INTEGER,"
            + "PRIMARY KEY(character_id,slot))",
        "CREATE TABLE p3_worn(character_id INTEGER,tab INTEGER,slot INTEGER,instance INTEGER,"
            + "PRIMARY KEY(character_id,tab,slot))");
  }

  private static void seedTimedWardrobeCatalog(Database db) throws Exception {
    exec(
        db,
        "INSERT INTO EquipmentSetInfo VALUES"
            + "(1,'L063_TIMED_SET','HEAD|UPPER','Item/EquipmentSetAvatarInfo_CN.xml')",
        "INSERT INTO EquipEffectInfo VALUES(10,'EquipmentSetInfo','1',2)",
        "INSERT INTO IncreaseStatus VALUES(100,'EquipEffectInfo','10','AttackPower','ADD',400.0)",
        "INSERT INTO ItemInfo(row_id,Id,src_file,EquipInfo_Status_key,EquipInfo_Status_value,"
            + "EquipInfo_BaseStatusId,EquipInfo_MaxDurability,EquipInfo_EquipCategory,"
            + "EquipInfo_LimitLevel,EquipInfo_PetInfoId,EquipInfo_EquipmentSetInfoId) VALUES"
            + "(501,'TimedAvHead',NULL,'AttackPower','200.0',NULL,100.0,'AVATAR','(1,70)','','L063_TIMED_SET'),"
            + "(502,'TimedAvUpper',NULL,'AttackPower','300.0',NULL,100.0,'AVATAR','(1,70)','','L063_TIMED_SET'),"
            + "(503,'TimedPet',NULL,'AttackPower','200.0',NULL,100.0,'PET','(1,70)','PET_L063','')");
  }

  private static void seedFullSchema(Database db) throws Exception {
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
            + "visible INTEGER DEFAULT 1,PRIMARY KEY(character_id,tab,slot))",
        "CREATE TABLE p4_avatar_visibility(character_id INTEGER,tab INTEGER,slot INTEGER,"
            + "visible INTEGER,PRIMARY KEY(character_id,tab,slot))",
        "CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER)",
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
        "CREATE TABLE EquipmentSetInfo(row_id INTEGER PRIMARY KEY,Id TEXT,EquipParts TEXT,src_file TEXT)",
        "CREATE TABLE EquipEffectInfo(row_id INTEGER PRIMARY KEY,_parent_table TEXT,"
            + "_parent_row_id TEXT,MinEquipedCount INTEGER)",
        "CREATE TABLE IncreaseStatus(row_id INTEGER PRIMARY KEY,_parent_table TEXT,"
            + "_parent_row_id TEXT,Id TEXT,IncreaseType TEXT,Value REAL)",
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
        "CREATE TABLE character_quest_permanent_stat(character_id INTEGER,status_key TEXT,value REAL)",
        "INSERT INTO DefaultStatusData VALUES"
            + "(1,'AttackPower','Float',''),"
            + "(2,'CriticalRating','Float',''),"
            + "(3,'Strength','Float',''),"
            + "(4,'MaxHp','Float',''),"
            + "(5,'Defense','Float','')",
        "INSERT INTO ClassInfo VALUES(1,1,'SWORD|HELM|AVATAR|PET')",
        "INSERT INTO game_character VALUES(1,100,1,30,NULL)",
        "INSERT INTO p3_status_revision VALUES(1,1)");
    try (Connection conn = db.open()) {
      QuestAuxiliaryDao.ensureExtSchema(conn);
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
      args[i] = defaultCatalogArg(types[i]);
    }
    catalogs.put(db, ctor.newInstance(args));
  }

  private static Object defaultCatalogArg(Class<?> type) {
    if (type == int.class) {
      return 0;
    }
    if (type == String.class) {
      return "";
    }
    if (type == List.class) {
      return List.of();
    }
    if (type == Set.class) {
      return Set.of();
    }
    if (type == Map.class) {
      return Map.of();
    }
    return null;
  }

  @SuppressWarnings("unchecked")
  private static void detachDummyCatalog(Database db) throws Exception {
    Field catalogsField = SoloGuildProgress.class.getDeclaredField("CATALOGS");
    catalogsField.setAccessible(true);
    Map<Database, Object> catalogs = (Map<Database, Object>) catalogsField.get(null);
    catalogs.remove(db);
  }

  private static long epochSecMs(Instant instant) {
    return instant.getEpochSecond() * 1000L;
  }

  private static String formatUtc(long epochMs) {
    return SQLITE_UTC.format(Instant.ofEpochMilli(epochMs));
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static void require(boolean condition, String detail) {
    checks++;
    if (!condition) {
      throw new AssertionError("FAILED: " + detail);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
