/* 【模块职责】专项回归验证符文跨栏同槽消歧（CHECK[B2]）、强化部位白名单归一化与原版费用（CHECK[B3]）及未鉴定装备拦截（CHECK[B4]）。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中直连 EnhanceService 与 EnhanceSync.applyWithRunes；断言返回值与落盘状态。
 * 【线程模型与不变量】单线程顺序执行，每组用例独立临时库；失败拒绝必须保持装备等级、金币与材料零变更。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 RuneEnhancement.readRunes 或 EnhanceService.readTarget/validateEnhanceablePart 后运行本回归。
 */

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.random.RandomGenerator;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.game.EnhanceSync;

public final class EnhanceRuneDisambiguationAndGuardsRegression {
  private static final class FixedRng implements RandomGenerator {
    private final int value;

    FixedRng(int value) {
      this.value = value;
    }

    @Override
    public long nextLong() {
      return value;
    }

    @Override
    public int nextInt(int bound) {
      return Math.min(value, bound - 1);
    }

    @Override
    public double nextDouble() {
      return Math.min(value, 9999) / 10000.0;
    }
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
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

  private static IllegalArgumentException expectIllegalArg(ThrowingRunnable action, String msg) {
    try {
      action.run();
    } catch (IllegalArgumentException ex) {
      return ex;
    } catch (Throwable other) {
      throw new AssertionError("FAIL (" + msg + "): unexpected " + other, other);
    }
    throw new AssertionError("FAIL: expected IllegalArgumentException for " + msg);
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("enhance-rune-guards-reg-");
    try {
      testB2CrossTabSameSlotRuneDisambiguation(tempDir);
      testB3PartWhitelistNormalizationAndVanillaFee(tempDir);
      testB4UnidentifiedEquipmentBlocked(tempDir);
      System.out.println("ALL B2/B3/B4 ENHANCE RUNE DISAMBIGUATION AND GUARDS CHECKS PASSED");
    } finally {
      try (var walk = Files.walk(tempDir)) {
        walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void createBaseSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL)");
    exec(
        db,
        "CREATE TABLE ItemInfo("
            + "row_id INTEGER PRIMARY KEY,"
            + "Id TEXT,"
            + "InventoryTab TEXT,"
            + "Grade TEXT,"
            + "EquipInfo_EquipPart TEXT,"
            + "EnhanceInfo_Enable TEXT,"
            + "ItemLevel TEXT,"
            + "EquipInfo_Identified TEXT)");
    exec(
        db,
        "CREATE TABLE character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INT,"
            + "slot_key INT,"
            + "slot_index INT,"
            + "item_serial INT,"
            + "item_serial_hi INT,"
            + "item_id TEXT,"
            + "item_row_id INT,"
            + "grade TEXT,"
            + "durability REAL,"
            + "stack_count INT,"
            + "equipped INT,"
            + "tab INT,"
            + "enhance_level INT DEFAULT 0,"
            + "option_choice TEXT DEFAULT '')");
    exec(
        db,
        "CREATE TABLE solo_enhance_blessing("
            + "instance_id INT PRIMARY KEY,"
            + "character_id INT,"
            + "misses INT)");
  }

  private static void testB2CrossTabSameSlotRuneDisambiguation(Path tempDir) throws Exception {
    // 1. Both CONSUME_TAB(1) and MATERIAL_TAB(3) have valid lucky runes at slot 1 -> CONSUME_TAB wins
    Path p1 = tempDir.resolve("b2-same-type-lucky.db");
    try (Database db = new Database(p1.toString(), SoloBalance.from(new Properties()))) {
      createBaseSchema(db);
      exec(db, "INSERT INTO game_character VALUES(1, 5000000)");
      exec(
          db,
          "INSERT INTO ItemInfo VALUES"
              + "(1,'Sword_A','EQUIPMENT_TAB','LEGENDARY','MAIN_WEAPON','1','70','1'),"
              + "(5,'Event_Bind_EnhanceStone','CONSUME_TAB','MIDDLE','','','18',''),"
              + "(6,'Event_Bind_GoldRune','CONSUME_TAB','LEGENDARY','','','49',''),"
              + "(7,'Event_Bind_GoldRune','MATERIAL_TAB','LEGENDARY','','','49','')");
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) VALUES"
              + "(10,1,0,0,7001,0,'Sword_A',1,'LEGENDARY',100.0,1,0,0,5,''),"
              + "(14,1,4,4,7005,0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,20,0,1,0,''),"
              + "(15,1,1,1,7006,0,'Event_Bind_GoldRune',6,'LEGENDARY',0.0,5,0,1,0,''),"
              + "(16,1,1,1,7007,0,'Event_Bind_GoldRune',7,'LEGENDARY',0.0,5,0,3,0,'')");
      var res =
          EnhanceSync.applyWithRunes(
              db, 1, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
              Map.of(1, 1), false, new FixedRng(0), List.of());
      check(res.attempt().improved() && res.attempt().level() == 6, "same-slot lucky runes enhance succeeds");
      check(res.consumedRunes().size() == 1 && res.consumedRunes().get(0).tab() == 1,
          "CONSUME_TAB must take priority over MATERIAL_TAB for same-type lucky runes");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=15") == 4,
          "CONSUME_TAB lucky rune stack decremented");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=16") == 5,
          "MATERIAL_TAB lucky rune stack untouched");
    }

    // 2. Mixed categories at slot 1: CONSUME_TAB has lucky rune, MATERIAL_TAB has protection scroll
    Path p2 = tempDir.resolve("b2-mixed-protect-flag.db");
    try (Database db = new Database(p2.toString(), SoloBalance.VANILLA)) {
      createBaseSchema(db);
      exec(db, "INSERT INTO game_character VALUES(1, 5000000)");
      exec(
          db,
          "INSERT INTO ItemInfo VALUES"
              + "(1,'Sword_A','EQUIPMENT_TAB','LEGENDARY','MAIN_WEAPON','1','70','1'),"
              + "(5,'Event_Bind_EnhanceStone','CONSUME_TAB','MIDDLE','','','18',''),"
              + "(6,'Event_Bind_GoldRune','CONSUME_TAB','LEGENDARY','','','49',''),"
              + "(7,'Event_Bind_ProtectScroll','MATERIAL_TAB','RARE','','','40','')");
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) VALUES"
              + "(10,1,0,0,7001,0,'Sword_A',1,'LEGENDARY',100.0,1,0,0,12,''),"
              + "(14,1,4,4,7005,0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,20,0,1,0,''),"
              + "(15,1,1,1,7006,0,'Event_Bind_GoldRune',6,'LEGENDARY',0.0,5,0,1,0,''),"
              + "(16,1,1,1,7007,0,'Event_Bind_ProtectScroll',7,'RARE',0.0,5,0,3,0,'')");
      // protectFlag=true -> picks protection scroll from MATERIAL_TAB and prevents vanilla +12 downgrade
      var protRes =
          EnhanceSync.applyWithRunes(
              db, 1, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
              Map.of(1, 1), true, new FixedRng(9999), List.of());
      check(protRes.protectedApplied() && !protRes.downgraded() && protRes.attempt().level() == 12,
          "protectFlag=true picks MATERIAL_TAB protection scroll and prevents downgrade");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=15") == 5,
          "CONSUME_TAB lucky rune untouched when protectFlag=true selects protection scroll");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=16") == 4,
          "MATERIAL_TAB protection scroll consumed on vanilla >=+10 failure");

      // protectFlag=false -> picks lucky rune from CONSUME_TAB
      var luckyRes =
          EnhanceSync.applyWithRunes(
              db, 1, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
              Map.of(1, 1), false, new FixedRng(0), List.of());
      check(luckyRes.attempt().improved() && luckyRes.bonusBps() == 2500,
          "protectFlag=false picks CONSUME_TAB lucky rune");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=15") == 4,
          "CONSUME_TAB lucky rune consumed");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=16") == 4,
          "MATERIAL_TAB protection scroll untouched when protectFlag=false");
    }

    // 3. Reversed tabs: CONSUME_TAB has protection scroll, MATERIAL_TAB has lucky rune; protectFlag=false -> lucky wins
    Path p3 = tempDir.resolve("b2-reversed-context.db");
    try (Database db = new Database(p3.toString(), SoloBalance.VANILLA)) {
      createBaseSchema(db);
      exec(db, "INSERT INTO game_character VALUES(1, 5000000)");
      exec(
          db,
          "INSERT INTO ItemInfo VALUES"
              + "(1,'Sword_A','EQUIPMENT_TAB','LEGENDARY','MAIN_WEAPON','1','70','1'),"
              + "(5,'Event_Bind_EnhanceStone','CONSUME_TAB','MIDDLE','','','18',''),"
              + "(6,'Event_Bind_ProtectScroll','CONSUME_TAB','RARE','','','40',''),"
              + "(7,'Event_Bind_GoldRune','MATERIAL_TAB','LEGENDARY','','','49',''),"
              + "(8,'Event_Bind_ProtectScroll','MATERIAL_TAB','RARE','','','40','')");
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) VALUES"
              + "(10,1,0,0,7001,0,'Sword_A',1,'LEGENDARY',100.0,1,0,0,11,''),"
              + "(14,1,4,4,7005,0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,20,0,1,0,''),"
              + "(15,1,1,1,7006,0,'Event_Bind_ProtectScroll',6,'RARE',0.0,5,0,1,0,''),"
              + "(16,1,1,1,7007,0,'Event_Bind_GoldRune',7,'LEGENDARY',0.0,5,0,3,0,''),"
              + "(17,1,2,2,7008,0,'Event_Bind_ProtectScroll',6,'RARE',0.0,5,0,1,0,''),"
              + "(18,1,2,2,7009,0,'Event_Bind_ProtectScroll',8,'RARE',0.0,5,0,3,0,'')");
      var luckyRes =
          EnhanceSync.applyWithRunes(
              db, 1, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
              Map.of(1, 1), false, new FixedRng(0), List.of());
      check(luckyRes.bonusBps() == 2500 && luckyRes.consumedRunes().get(0).tab() == 3,
          "protectFlag=false prefers MATERIAL_TAB lucky rune over CONSUME_TAB protection scroll");

      // Multi-slot with protectFlag=true: slot 1 (protect+lucky) + slot 2 (protect+protect) -> slot 1 lucky, slot 2 CONSUME_TAB protect
      Map<Integer, Integer> multi = new LinkedHashMap<>();
      multi.put(1, 1);
      multi.put(2, 1);
      var multiRes =
          EnhanceSync.applyWithRunes(
              db, 1, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
              multi, true, new FixedRng(9999), List.of());
      check(multiRes.protectedApplied() && multiRes.bonusBps() == 2500 && !multiRes.downgraded(),
          "multi-slot disambiguation combines MATERIAL_TAB lucky rune + CONSUME_TAB protection scroll");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=17") == 4,
          "same-type protection scrolls prefer CONSUME_TAB");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=18") == 5,
          "MATERIAL_TAB duplicate protection scroll untouched");
    }
    System.out.println("PASS [B2]: cross-tab same-slot rune disambiguation");
  }

  private static void testB3PartWhitelistNormalizationAndVanillaFee(Path tempDir) throws Exception {
    // Unit-level normalization and fail-closed checks
    EnhanceService.validateEnhanceablePart(" main_weapon ", "1", 0);
    EnhanceService.validateEnhanceablePart("AETHERARTIFACT", "1", 0);
    EnhanceService.validateEnhanceablePart(" aetherArtifact ", "true", 5);
    EnhanceService.validateEnhanceablePart("CATALAPIS", "1", 0);
    EnhanceService.validateEnhanceablePart("talisman", "1", 0);
    EnhanceService.validateEnhanceablePart("PET_WEAPON", "1", 0);
    EnhanceService.validateEnhanceablePart(" pet_armor ", "true", 0);

    expectIllegalArg(
        () -> EnhanceService.validateEnhanceablePart("AETHERARTIFACT", "0", 0),
        "AETHERARTIFACT with EnhanceInfo_Enable=0");
    expectIllegalArg(
        () -> EnhanceService.validateEnhanceablePart("CATALAPIS", "false", 0),
        "CATALAPIS with EnhanceInfo_Enable=false");
    expectIllegalArg(
        () -> EnhanceService.validateEnhanceablePart("TALISMAN", "", 0),
        "TALISMAN with blank EnhanceInfo_Enable");
    expectIllegalArg(
        () -> EnhanceService.validateEnhanceablePart("PET_WEAPON", null, 0),
        "PET_WEAPON with null EnhanceInfo_Enable");
    expectIllegalArg(
        () -> EnhanceService.validateEnhanceablePart("PET_", "1", 0),
        "PET_ empty suffix rejected");
    expectIllegalArg(
        () -> EnhanceService.validateEnhanceablePart("AVATAR_WEAPON", "1", 0),
        "AVATAR_WEAPON rejected");

    // End-to-end DB + vanillaEnhanceFee verification for both EnhanceService and RuneEnhancement
    Path dbPath = tempDir.resolve("b3-special-parts.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      createBaseSchema(db);
      exec(db, "INSERT INTO game_character VALUES(1, 5000000)");
      exec(
          db,
          "INSERT INTO ItemInfo VALUES"
              + "(1,'Art_01','EQUIPMENT_TAB','LEGENDARY',' aetherArtifact ','1','75','1'),"
              + "(2,'Cat_01','EQUIPMENT_TAB','RARE','CATALAPIS','1','75','1'),"
              + "(3,'Tal_01','EQUIPMENT_TAB','HIGH','talisman','1','75','1'),"
              + "(4,'Pet_01','EQUIPMENT_TAB','LEGENDARY','pet_weapon','1','60','1'),"
              + "(5,'Art_Disabled','EQUIPMENT_TAB','LEGENDARY','AETHERARTIFACT','0','75','1'),"
              + "(6,'Pet_Disabled','EQUIPMENT_TAB','LEGENDARY','PET_ARMOR','0','60','1'),"
              + "(10,'Event_Bind_EnhanceStone','CONSUME_TAB','MIDDLE','','','18',''),"
              + "(11,'Event_Bind_GoldRune','CONSUME_TAB','LEGENDARY','','','49','')");
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) VALUES"
              + "(101,1,0,0,8001,0,'Art_01',1,'LEGENDARY',100.0,1,0,0,1,''),"
              + "(102,1,1,1,8002,0,'Cat_01',2,'RARE',100.0,1,0,0,2,''),"
              + "(103,1,2,2,8003,0,'Tal_01',3,'HIGH',100.0,1,0,0,0,''),"
              + "(104,1,3,3,8004,0,'Pet_01',4,'LEGENDARY',100.0,1,0,0,3,''),"
              + "(105,1,4,4,8005,0,'Art_Disabled',5,'LEGENDARY',100.0,1,0,0,0,''),"
              + "(106,1,5,5,8006,0,'Pet_Disabled',6,'LEGENDARY',100.0,1,0,0,0,''),"
              + "(200,1,4,4,8100,0,'Event_Bind_EnhanceStone',10,'MIDDLE',0.0,50,0,1,0,''),"
              + "(201,1,5,5,8101,0,'Event_Bind_GoldRune',11,'LEGENDARY',0.0,10,0,1,0,'')");

      var svc = new EnhanceService(db, new FixedRng(0));

      // Artifact lv=75, LEGENDARY, +1 -> 16000 * 2.5 * 1.2 = 48000
      var artAttempt = svc.apply(1, 0, 0, 1, 4, EnhanceService.MATERIAL);
      check(artAttempt.improved() && artAttempt.level() == 2 && artAttempt.fee() == 48000,
          "AETHERARTIFACT bare enhance hits vanilla artifact fee 48000, got " + artAttempt.fee());

      // Catalapis lv=75, RARE, +2 -> 16000 * 2.0 * 1.4 = 44800 (via rune path!)
      var catRune =
          EnhanceSync.applyWithRunes(
              db, 1, 0, 1, false, 1, 4, EnhanceService.MATERIAL,
              Map.of(5, 1), false, new FixedRng(0), List.of());
      check(catRune.attempt().improved() && catRune.attempt().level() == 3 && catRune.attempt().fee() == 44800,
          "CATALAPIS rune enhance hits vanilla artifact fee 44800, got " + catRune.attempt().fee());

      // Talisman lv=75, HIGH, +0 -> 16000 * 1.5 * 1.0 = 24000
      var talAttempt = svc.apply(1, 0, 2, 1, 4, EnhanceService.MATERIAL);
      check(talAttempt.improved() && talAttempt.level() == 1 && talAttempt.fee() == 24000,
          "TALISMAN bare enhance hits vanilla artifact fee 24000, got " + talAttempt.fee());

      // Pet weapon lv=60, LEGENDARY, +3 -> (8000 + 2000 * 4) * 4.0 = 64000
      var petAttempt = svc.apply(1, 0, 3, 1, 4, EnhanceService.MATERIAL);
      check(petAttempt.improved() && petAttempt.level() == 4 && petAttempt.fee() == 64000,
          "PET_WEAPON bare enhance hits vanilla pet fee 64000, got " + petAttempt.fee());

      // EnhanceInfo_Enable=0 templates must still be rejected with zero mutation
      long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
      long stonesBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=200");
      expectIllegalArg(
          () -> svc.apply(1, 0, 4, 1, 4, EnhanceService.MATERIAL),
          "disabled AETHERARTIFACT rejected");
      expectIllegalArg(
          () ->
              EnhanceSync.applyWithRunes(
                  db, 1, 0, 5, false, 1, 4, EnhanceService.MATERIAL,
                  Map.of(5, 1), false, new FixedRng(0), List.of()),
          "disabled PET_ARMOR rejected in rune enhance");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=200") == stonesBefore,
          "rejected disabled special parts leave gold and stones unchanged");
    }
    System.out.println("PASS [B3]: enhanceable part whitelist, normalization, and vanilla fee");
  }

  private static void testB4UnidentifiedEquipmentBlocked(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("b4-unidentified.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      createBaseSchema(db);
      exec(db, "INSERT INTO game_character VALUES(1, 5000000)");
      exec(
          db,
          "INSERT INTO ItemInfo VALUES"
              + "(1,'Unid_Zero','EQUIPMENT_TAB','LEGENDARY','MAIN_WEAPON','1','70','0'),"
              + "(2,'Unid_False','EQUIPMENT_TAB','LEGENDARY','MAIN_WEAPON','1','70','false'),"
              + "(3,'PreId_One','EQUIPMENT_TAB','LEGENDARY','MAIN_WEAPON','1','70','1'),"
              + "(10,'Event_Bind_EnhanceStone','CONSUME_TAB','MIDDLE','','','18',''),"
              + "(11,'Event_Bind_GoldRune','CONSUME_TAB','LEGENDARY','','','49','')");
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) VALUES"
              + "(101,1,0,0,9001,0,'Unid_Zero',1,'LEGENDARY',100.0,1,0,0,0,''),"
              + "(102,1,1,1,9002,0,'Unid_False',2,'LEGENDARY',100.0,1,0,0,0,NULL),"
              + "(103,1,2,2,9003,0,'Unid_Zero',1,'LEGENDARY',100.0,1,0,0,0,'AttackPower=120'),"
              + "(104,1,3,3,9004,0,'PreId_One',3,'LEGENDARY',100.0,1,0,0,0,''),"
              + "(200,1,4,4,9100,0,'Event_Bind_EnhanceStone',10,'MIDDLE',0.0,20,0,1,0,''),"
              + "(201,1,5,5,9101,0,'Event_Bind_GoldRune',11,'LEGENDARY',0.0,10,0,1,0,'')");

      var svc = new EnhanceService(db, new FixedRng(0));

      // Unidentified (EquipInfo_Identified=0, option_choice='') rejected on bare & rune enhance
      IllegalArgumentException bareEx =
          expectIllegalArg(
              () -> svc.apply(1, 0, 0, 1, 4, EnhanceService.MATERIAL),
              "unidentified gear bare enhance");
      check("Unidentified equipment cannot be enhanced".equals(bareEx.getMessage()),
          "exact error message on bare enhance, got: " + bareEx.getMessage());

      IllegalArgumentException runeEx =
          expectIllegalArg(
              () ->
                  EnhanceSync.applyWithRunes(
                      db, 1, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
                      Map.of(5, 1), false, new FixedRng(0), List.of()),
              "unidentified gear rune enhance");
      check("Unidentified equipment cannot be enhanced".equals(runeEx.getMessage()),
          "exact error message on rune enhance, got: " + runeEx.getMessage());

      // EquipInfo_Identified='false' and option_choice=NULL also rejected
      expectIllegalArg(
          () -> svc.apply(1, 0, 1, 1, 4, EnhanceService.MATERIAL),
          "unidentified gear (false/NULL) rejected");

      check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == 5000000L
          && queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=101") == 0L
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=200") == 20L
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=201") == 10L,
          "unidentified rejection keeps DB completely unchanged");

      // Identified gear (EquipInfo_Identified=0 with non-blank option_choice) succeeds
      var identifiedBare = svc.apply(1, 0, 2, 1, 4, EnhanceService.MATERIAL);
      check(identifiedBare.improved() && identifiedBare.level() == 1,
          "identified gear with option_choice succeeds on bare enhance");
      var identifiedRune =
          EnhanceSync.applyWithRunes(
              db, 1, 0, 2, false, 1, 4, EnhanceService.MATERIAL,
              Map.of(5, 1), false, new FixedRng(0), List.of());
      check(identifiedRune.attempt().improved() && identifiedRune.attempt().level() == 2,
          "identified gear with option_choice succeeds on rune enhance");

      // Pre-identified gear (EquipInfo_Identified=1, blank option_choice) succeeds
      var preId = svc.apply(1, 0, 3, 1, 4, EnhanceService.MATERIAL);
      check(preId.improved() && preId.level() == 1,
          "pre-identified gear (EquipInfo_Identified=1) succeeds");
    }
    System.out.println("PASS [B4]: unidentified equipment blocked with zero DB mutation");
  }
}
