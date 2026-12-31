/* 【模块职责】红队渗透测试与隔离单测：复现 L064 V3 附魔槽位越权 4 重叠加、验证 NC3/NC4 阴性对照并验收 L064_EnchantSlotGuard 胶囊。
 * 【上游入口与下游输出】独立运行于临时 SQLite 库（java -ea）；不污染主库、不修改存量源码。
 * 【线程模型与不变量】单线程顺序执行全部探针与断言；验证未接线 V3 复现、NC3/NC4 阴性对照、默认 1 槽回退、SDB 多槽解析及跨槽同源/同属性 100% 拒绝。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L064_EnchantSlotGuard 或接线 EnchantService 后以 java -ea 运行本套件。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.EnchantService;
import org.jfzr.feature.WriteTxn;
import org.jfzr.redteam.guards.L064_EnchantSlotGuard;

/** Red-team V3 exploit probe, NC3/NC4 negative controls, and L064_EnchantSlotGuard unit tests. */
public final class L064_EnhanceEnchantFuzzTest_PR1175 {
  private static final long CHAR_ID = 1001L;
  private static final long NORMAL_WEAPON_INV_ID = 5001L;
  private static final long MULTI_SLOT_WEAPON_INV_ID = 5002L;
  private static final long ATK_SCROLL_INV_ID = 6001L;
  private static final long ATK_ALT_SCROLL_INV_ID = 6002L;
  private static final long CRIT_SCROLL_INV_ID = 6003L;
  private static final long AVATAR_SCROLL_INV_ID = 6004L;

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l064-enchant-fuzz-");
    try {
      runV3LiveExploitReproduction(dir.resolve("v3_repro.db"));
      runNegativeControlsNc3Nc4(dir.resolve("nc3_nc4.db"));
      runGuardCapsuleUnitTests(dir.resolve("guard_unit.db"));
      runGuardTransactionalRollbackCheck(dir.resolve("guard_txn.db"));
      System.out.println("ALL L064_EnhanceEnchantFuzzTest CHECKS PASSED");
    } finally {
      deleteRecursive(dir);
    }
  }

  /** V3: Unpatched EnchantService accepts slots 0..3 with identical ENCH_ATK_50 on a normal weapon. */
  private static void runV3LiveExploitReproduction(Path dbPath) throws Exception {
    try (Database db = openTempDb(dbPath)) {
      seedBaseSchema(db, false);
      EnchantService svc = new EnchantService(db, null);
      Random rng = new Random(6401L);

      for (int forgedSlot = 0; forgedSlot < EnchantService.MAX_ENCHANT_SLOTS; forgedSlot++) {
        EnchantService.SlotApplyResult res =
            svc.applyEnchantAtSlot(CHAR_ID, 0, 0, false, 1, 0, forgedSlot, rng);
        check(
            res.applyResult().entry().slotIndex() == forgedSlot,
            "V3 forged slot write expected slot " + forgedSlot);
      }

      List<EnchantService.EnchantEntry> persisted = svc.queryEnchants(CHAR_ID, NORMAL_WEAPON_INV_ID);
      check(
          persisted.size() == 4,
          "V3 repro must persist 4 stacked enchants on unpatched EnchantService, got "
              + persisted.size());
      float stackedAtk = 0.0f;
      for (EnchantService.EnchantEntry entry : persisted) {
        check("ENCH_ATK_50".equals(entry.enchantId()), "Expected ENCH_ATK_50, got " + entry.enchantId());
        check("AttackPower".equals(entry.statKey()), "Expected AttackPower, got " + entry.statKey());
        stackedAtk += entry.statValue();
      }
      check(
          Math.abs(stackedAtk - 200.0f) < 0.001f,
          "V3 repro must demonstrate 4x AttackPower inflation (200.0), got " + stackedAtk);
      check(
          queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=" + ATK_SCROLL_INV_ID)
              == 6L,
          "V3 repro should consume 4 scrolls (10 -> 6)");
      System.out.println(
          "PASS [V3-REPRO]: Unpatched EnchantService persisted 4x ENCH_ATK_50 (AttackPower=200.0)");
    }
  }

  /** NC3 (slot >= 4 / slot < 0) and NC4 (incompatible avatar/part scroll) must already be rejected. */
  private static void runNegativeControlsNc3Nc4(Path dbPath) throws Exception {
    try (Database db = openTempDb(dbPath)) {
      seedBaseSchema(db, false);
      EnchantService svc = new EnchantService(db, null);
      Random rng = new Random(6402L);

      long atkBefore =
          queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=" + ATK_SCROLL_INV_ID);
      assertThrowsIae(
          () -> svc.applyEnchantAtSlot(CHAR_ID, 0, 0, false, 1, 0, 4, rng),
          "NC3: slot=4 must be rejected by EnchantService");
      assertThrowsIae(
          () -> svc.applyEnchantAtSlot(CHAR_ID, 0, 0, false, 1, 0, -1, rng),
          "NC3: slot=-1 must be rejected by EnchantService");
      check(
          queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=" + ATK_SCROLL_INV_ID)
              == atkBefore,
          "NC3 rejected requests must not consume scrolls");

      long avatarBefore =
          queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=" + AVATAR_SCROLL_INV_ID);
      assertThrowsIae(
          () -> svc.applyEnchantAtSlot(CHAR_ID, 0, 0, false, 1, 3, 0, rng),
          "NC4: avatar enchant scroll on MAIN_WEAPON must be rejected");
      check(
          queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=" + AVATAR_SCROLL_INV_ID)
              == avatarBefore,
          "NC4 rejected request must not consume avatar scroll");
      check(
          svc.queryEnchants(CHAR_ID, NORMAL_WEAPON_INV_ID).isEmpty(),
          "NC3/NC4 must leave character_item_enchants empty");
      System.out.println("PASS [NC3/NC4]: Out-of-range slots (4, -1) and incompatible scroll rejected");
    }
  }

  /** Verifies L064_EnchantSlotGuard slot resolution, bounds enforcement, overwrite, and dedup. */
  private static void runGuardCapsuleUnitTests(Path dbPath) throws Exception {
    try (Database db = openTempDb(dbPath)) {
      seedBaseSchema(db, true);
      EnchantService svc = new EnchantService(db, null);

      try (Connection conn = db.open()) {
        EnchantService.ensureSchema(conn);
        verifyAllowedSlotResolution(conn);
        verifyNormalWeaponSlotBoundsAndOverwrite(conn, svc);
        verifyMultiSlotCrossSlotDedup(conn, svc);
      }
      System.out.println(
          "PASS [GUARD-UNIT]: Default 1-slot, SDB multi-slot, overwrite, and cross-slot dedup verified");
    }
  }

  private static void verifyAllowedSlotResolution(Connection conn) throws Exception {
    int normalSlots =
        L064_EnchantSlotGuard.resolveAllowedEnchantSlots(conn, 1L, "Sword_Normal", "RARE");
    check(normalSlots == 1, "Normal weapon without SDB override must resolve to 1 slot, got " + normalSlots);

    int sdbTwoSlots =
        L064_EnchantSlotGuard.resolveAllowedEnchantSlots(conn, 2L, "Sword_DualSlot", "LEGEND");
    check(sdbTwoSlots == 2, "SDB EnchantSlotCount=2 weapon must resolve to 2 slots, got " + sdbTwoSlots);

    int clampedSlots =
        L064_EnchantSlotGuard.resolveAllowedEnchantSlots(conn, 3L, "Sword_OverCap", "MYTH");
    check(clampedSlots == 4, "SDB EnchantSlotCount=99 must clamp to 4 slots, got " + clampedSlots);

    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE enchant_slot_config(item_id TEXT, grade TEXT, max_slots INT)");
      st.execute("INSERT INTO enchant_slot_config VALUES('Sword_Config3','',3),('*','MYTH',2)");
    }
    int configItemSlots =
        L064_EnchantSlotGuard.resolveAllowedEnchantSlots(conn, 0L, "Sword_Config3", "RARE");
    check(configItemSlots == 3, "enchant_slot_config item override must resolve to 3, got " + configItemSlots);
    int configGradeSlots =
        L064_EnchantSlotGuard.resolveAllowedEnchantSlots(conn, 0L, "Unknown_Myth", "MYTH");
    check(configGradeSlots == 2, "enchant_slot_config grade override must resolve to 2, got " + configGradeSlots);
    int nullConnSlots =
        L064_EnchantSlotGuard.resolveAllowedEnchantSlots(null, 1L, "Sword_Normal", "RARE");
    check(nullConnSlots == 1, "Null connection must conservatively fallback to 1");
  }

  private static void verifyNormalWeaponSlotBoundsAndOverwrite(Connection conn, EnchantService svc)
      throws Exception {
    int allowed = L064_EnchantSlotGuard.resolveAllowedEnchantSlots(conn, 1L, "Sword_Normal", "RARE");
    check(allowed == 1, "Normal weapon allowedSlots must be 1");

    // First apply at slot=0 must be accepted.
    L064_EnchantSlotGuard.validateEnchantSlotAndDedup(
        conn, NORMAL_WEAPON_INV_ID, 0, allowed, "ENCH_ATK_50", "AttackPower");

    // Forged slots 1, 2, 3 (and -1, 4) must be 100% rejected.
    for (int badSlot : new int[] {-1, 1, 2, 3, 4}) {
      assertThrowsIae(
          () ->
              L064_EnchantSlotGuard.validateEnchantSlotAndDedup(
                  conn, NORMAL_WEAPON_INV_ID, badSlot, allowed, "ENCH_ATK_50", "AttackPower"),
          "Normal weapon must reject slot=" + badSlot);
    }

    // Persist slot=0 enchant, then verify same-slot overwrite (same enchantId OR different enchantId) is allowed.
    svc.applyEnchant(CHAR_ID, NORMAL_WEAPON_INV_ID, ATK_SCROLL_INV_ID, 0, new Random(1L));
    L064_EnchantSlotGuard.validateEnchantSlotAndDedup(
        conn, NORMAL_WEAPON_INV_ID, 0, allowed, "ENCH_ATK_50", "AttackPower");
    L064_EnchantSlotGuard.validateEnchantSlotAndDedup(
        conn, NORMAL_WEAPON_INV_ID, 0, allowed, "ENCH_CRIT_30", "CriticalRating");
  }

  private static void verifyMultiSlotCrossSlotDedup(Connection conn, EnchantService svc)
      throws Exception {
    int allowed =
        L064_EnchantSlotGuard.resolveAllowedEnchantSlots(conn, 2L, "Sword_DualSlot", "LEGEND");
    check(allowed == 2, "Dual-slot weapon allowedSlots must be 2");

    // Apply ENCH_ATK_50 (AttackPower) to slot=0.
    svc.applyEnchant(CHAR_ID, MULTI_SLOT_WEAPON_INV_ID, ATK_SCROLL_INV_ID, 0, new Random(2L));

    // Cross-slot duplicate enchant_id at slot=1 must be rejected.
    assertThrowsIae(
        () ->
            L064_EnchantSlotGuard.validateEnchantSlotAndDedup(
                conn, MULTI_SLOT_WEAPON_INV_ID, 1, allowed, "ENCH_ATK_50", "AttackPower"),
        "Cross-slot duplicate ENCH_ATK_50 must be rejected");

    // Cross-slot different enchant_id with same stat_key (case-insensitive) at slot=1 must be rejected.
    assertThrowsIae(
        () ->
            L064_EnchantSlotGuard.validateEnchantSlotAndDedup(
                conn, MULTI_SLOT_WEAPON_INV_ID, 1, allowed, "ENCH_ATK_80", "attackpower"),
        "Cross-slot duplicate stat_key AttackPower must be rejected");

    // Slot=2 on a 2-slot weapon must be rejected.
    assertThrowsIae(
        () ->
            L064_EnchantSlotGuard.validateEnchantSlotAndDedup(
                conn, MULTI_SLOT_WEAPON_INV_ID, 2, allowed, "ENCH_CRIT_30", "CriticalRating"),
        "slot=2 on 2-slot weapon must be rejected");

    // Distinct enchant_id and distinct stat_key at slot=1 must be accepted.
    L064_EnchantSlotGuard.validateEnchantSlotAndDedup(
        conn, MULTI_SLOT_WEAPON_INV_ID, 1, allowed, "ENCH_CRIT_30", "CriticalRating");
  }

  /** Simulates 1-line wiring inside WriteTxn: rejected slot/dedup leaves scrolls & DB untouched. */
  private static void runGuardTransactionalRollbackCheck(Path dbPath) throws Exception {
    try (Database db = openTempDb(dbPath)) {
      seedBaseSchema(db, true);
      EnchantService svc = new EnchantService(db, null);

      // Legitimate slot=0 apply succeeds.
      svc.applyEnchantAtSlot(CHAR_ID, 0, 0, false, 1, 0, 0, new Random(9L));
      long scrollsBefore =
          queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=" + ATK_SCROLL_INV_ID);

      // Guard rejects slot=1 on normal weapon before commit; transaction rolls back cleanly.
      assertThrowsIae(
          () -> {
            try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
              EnchantService.ensureSchema(conn);
              L064_EnchantSlotGuard.guardApplyAtSlot(conn, NORMAL_WEAPON_INV_ID, ATK_SCROLL_INV_ID, 1);
              tx.commit();
            }
          },
          "guardApplyAtSlot must reject slot=1 on normal weapon");

      // On dual-slot weapon, apply slot=0 then verify guardApplyAtSlot rejects cross-slot duplicate ENCH_ATK_80.
      svc.applyEnchantAtSlot(CHAR_ID, 0, 1, false, 1, 0, 0, new Random(10L));
      assertThrowsIae(
          () -> {
            try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
              EnchantService.ensureSchema(conn);
              L064_EnchantSlotGuard.guardApplyAtSlot(
                  conn, MULTI_SLOT_WEAPON_INV_ID, ATK_ALT_SCROLL_INV_ID, 1);
              tx.commit();
            }
          },
          "guardApplyAtSlot must reject cross-slot duplicate stat_key on dual-slot weapon");

      // Distinct stat_key (ENCH_CRIT_30) at slot=1 on dual-slot weapon is allowed.
      try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
        EnchantService.ensureSchema(conn);
        L064_EnchantSlotGuard.guardApplyAtSlot(conn, MULTI_SLOT_WEAPON_INV_ID, CRIT_SCROLL_INV_ID, 1);
        tx.commit();
      }

      check(
          queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=" + ATK_SCROLL_INV_ID)
              == scrollsBefore - 1L,
          "Only the legitimate dual-slot slot=0 apply should consume a scroll");
      check(
          queryLong(db, "SELECT COUNT(*) FROM character_item_enchants WHERE inventory_id=" + NORMAL_WEAPON_INV_ID)
              == 1L,
          "Normal weapon must retain exactly 1 enchant row");
      System.out.println("PASS [GUARD-TXN]: guardApplyAtSlot blocks forged slots & dedup with zero scroll loss");
    }
  }

  private static Database openTempDb(Path dbPath) {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    return new Database(dbPath.toString(), SoloBalance.from(props));
  }

  private static void seedBaseSchema(Database db, boolean withEnchantSlotCol) throws Exception {
    exec(db, "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
    exec(
        db,
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
            + "MaxStackCount INT, Grade TEXT, EquipInfo_MaxDurability REAL, EquipInfo_EquipPart TEXT, "
            + "ItemLevel TEXT, UsableInfo_UseEffect TEXT, "
            + "EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, "
            + "UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT"
            + (withEnchantSlotCol ? ", EnchantSlotCount INT" : "")
            + ")");
    exec(
        db,
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, "
            + "character_id INT, slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, "
            + "item_id TEXT, item_row_id INT, grade TEXT, durability REAL, stack_count INT, "
            + "equipped INT, tab INT, enhance_level INT DEFAULT 0, expire_time TEXT)");
    exec(
        db,
        "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE')");

    String slotCols = withEnchantSlotCol ? ",EnchantSlotCount" : "";
    String sNull = withEnchantSlotCol ? ",NULL" : "";
    String sTwo = withEnchantSlotCol ? ",2" : "";
    String sCap = withEnchantSlotCol ? ",99" : "";
    exec(
        db,
        "INSERT INTO ItemInfo(row_id,Id,InventoryTab,MaxStackCount,Grade,"
            + "EquipInfo_MaxDurability,EquipInfo_EquipPart,ItemLevel,UsableInfo_UseEffect,"
            + "EquipInfo_Status_key,EquipInfo_Status_value,UsableInfo_Params_key,UsableInfo_Params_value"
            + slotCols
            + ") VALUES"
            + "(1,'Sword_Normal','EQUIPMENT_TAB',1,'RARE',100.0,'MAIN_WEAPON','40','',NULL,NULL,NULL,NULL"
            + sNull
            + "),"
            + "(2,'Sword_DualSlot','EQUIPMENT_TAB',1,'LEGEND',100.0,'MAIN_WEAPON','60','',NULL,NULL,NULL,NULL"
            + sTwo
            + "),"
            + "(3,'Sword_OverCap','EQUIPMENT_TAB',1,'MYTH',100.0,'MAIN_WEAPON','70','',NULL,NULL,NULL,NULL"
            + sCap
            + "),"
            + "(10,'ENCH_ATK_50','CONSUME_TAB',20,'RARE',0.0,'','40','ENCHANT',"
            + "'AttackPower','50.0','TargetEquipPart|IncreaseType','MAIN_WEAPON|ADD'"
            + sNull
            + "),"
            + "(11,'ENCH_ATK_80','CONSUME_TAB',20,'LEGEND',0.0,'','60','ENCHANT',"
            + "'AttackPower','80.0','TargetEquipPart|IncreaseType','MAIN_WEAPON|ADD'"
            + sNull
            + "),"
            + "(12,'ENCH_CRIT_30','CONSUME_TAB',20,'RARE',0.0,'','40','ENCHANT',"
            + "'CriticalRating','30.0','TargetEquipPart|IncreaseType','MAIN_WEAPON|ADD'"
            + sNull
            + "),"
            + "(13,'ENCH_AVATAR_10','CONSUME_TAB',20,'RARE',0.0,'','40','ENCHANT_AVATAR',"
            + "'AttackPower','10.0','TargetEquipPart|IncreaseType','AVATAR_WEAPON|ADD'"
            + sNull
            + ")");
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,expire_time) VALUES"
            + "(" + NORMAL_WEAPON_INV_ID + "," + CHAR_ID + ",0,0,100,0,'Sword_Normal',1,'RARE',100.0,1,0,0,0,NULL),"
            + "(" + MULTI_SLOT_WEAPON_INV_ID + "," + CHAR_ID + ",1,1,101,0,'Sword_DualSlot',2,'LEGEND',100.0,1,0,0,0,NULL),"
            + "(" + ATK_SCROLL_INV_ID + "," + CHAR_ID + ",0,0,200,0,'ENCH_ATK_50',10,'RARE',0.0,10,0,1,0,NULL),"
            + "(" + ATK_ALT_SCROLL_INV_ID + "," + CHAR_ID + ",1,1,201,0,'ENCH_ATK_80',11,'LEGEND',0.0,5,0,1,0,NULL),"
            + "(" + CRIT_SCROLL_INV_ID + "," + CHAR_ID + ",2,2,202,0,'ENCH_CRIT_30',12,'RARE',0.0,5,0,1,0,NULL),"
            + "(" + AVATAR_SCROLL_INV_ID + "," + CHAR_ID + ",3,3,203,0,'ENCH_AVATAR_10',13,'RARE',0.0,5,0,1,0,NULL)");
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void assertThrowsIae(ThrowingRunnable action, String msg) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("FAIL (expected IllegalArgumentException): " + msg);
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static void check(boolean ok, String msg) {
    assert ok : msg;
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a))
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (Exception ex) {
                  throw new RuntimeException("Failed to delete temp path: " + p, ex);
                }
              });
    }
  }
}
