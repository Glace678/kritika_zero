/* 【模块职责】端到端验证 P12 宝石/星纹/骰子批量读回、NativeItemCodec 线编码、面板重算与缓存失效及托管迁移闭环。
 * 【上游入口与下游输出】直接驱动 JewelSocketService、StarEngraveService、ReforgeDiceService、InventoryItemBusiness、NativeItemCodec 与 PlayerStatusCalculator。
 * 【线程模型与不变量】每次运行使用独占临时 SQLite 库与临时 XML/Formula 目录，结束后恢复全局目录覆盖并清理临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 P12 线编码、面板投影或批量读回接口后以 java -ea 运行本回归。
 */

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeItemCodec;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.P12ItemWireHelper;
import org.jfzr.protocol.PacketReader;

public final class P12ItemClosureRegression {
  private static int assertions;

  private P12ItemClosureRegression() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("P12ItemClosureRegression failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-closure-");
    String prevResourceRoot = System.getProperty("jfzr.resourceRoot");
    try {
      verifyBatchReadOnlyAndMissingTables(tempDir);
      verifyWireEncodingAndBaselineCompatibility(tempDir);
      verifyStatusProjectionAndCacheInvalidation(tempDir);
      System.out.println("{\"p12ItemClosureAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      JewelRuleCatalog.clearTestOverride();
      JewelRuleCatalog.clearCache();
      StarEngraveRuleCatalog.clearTestOverride();
      if (prevResourceRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevResourceRoot);
      }
      deleteRecursively(tempDir);
    }
  }

  private static void verifyBatchReadOnlyAndMissingTables(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("batch.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      // 1. Missing tables: batch read must safely return empty maps and NOT create tables.
      check(JewelSocketService.loadCharacterSocketStates(dao, 101).isEmpty(), "missing jewel table returns empty");
      check(StarEngraveService.loadCharacterStarEngraveData(dao, 101).isEmpty(), "missing star table returns empty");
      check(ReforgeDiceService.loadCharacterDiceEventOptions(dao, 101).isEmpty(), "missing dice table returns empty");
      try (Connection conn = db.open()) {
        check(!TradeModels.tableExists(conn, "p12_item_jewel_sockets"), "read-only jewel load does not create table");
        check(!TradeModels.tableExists(conn, "p12_item_star_engrave"), "read-only star load does not create table");
        check(!TradeModels.tableExists(conn, "p12_dice_reforge_state"), "read-only dice load does not create table");
      }

      // 2. Seed two characters' rows and verify strict character isolation in batch loads.
      seedP12Tables(db);
      exec(db, "INSERT INTO p12_item_jewel_sockets VALUES(101, 1001, 2, 'SHAPE_ROUND', 'SHAPE_HEX', 'Jewel_Atk_1', 'Jewel_Crit_2', 1000)");
      exec(db, "INSERT INTO p12_item_jewel_sockets VALUES(102, 2001, 1, 'SHAPE_ROUND', '', 'Jewel_Hp_1', '', 1000)");
      exec(db, "INSERT INTO p12_item_star_engrave VALUES(101, 1001, 2, 1000)");
      exec(db, "INSERT INTO p12_item_star_engrave_pieces VALUES(101, 1001, 0, 1, 3, 1000), (101, 1001, 1, 0, 1, 1000)");
      exec(db, "INSERT INTO p12_item_star_engrave VALUES(102, 2001, 4, 1000)");
      exec(db, "INSERT INTO p12_dice_reforge_state VALUES(101, 1002, 0, 'EVT_OPT_ATK', 2, 1000), (101, 1002, 1, 'EVT_OPT_HP', 2, 1000)");
      exec(db, "INSERT INTO p12_dice_reforge_state VALUES(102, 2002, 0, 'EVT_OPT_OTHER', 1, 1000)");

      Map<Long, JewelSocketService.ItemSocketState> sockets101 =
          JewelSocketService.loadCharacterSocketStates(dao, 101);
      check(sockets101.size() == 1 && sockets101.containsKey(1001L), "batch jewel load isolated to char 101");
      check("Jewel_Atk_1".equals(sockets101.get(1001L).primaryJewelId()), "batch jewel primary id matches");
      check("SHAPE_HEX".equals(sockets101.get(1001L).secondarySocketShapeId()), "batch jewel secondary shape matches");

      Map<Long, P12ItemWireHelper.StarEngraveData> stars101 =
          StarEngraveService.loadCharacterStarEngraveData(dao, 101);
      check(stars101.size() == 1 && stars101.get(1001L).level() == 2, "batch star load level matches");
      check(stars101.get(1001L).pieces().size() == 2 && stars101.get(1001L).pieces().get(0).active(),
          "batch star load pieces match");

      Map<Long, Map<Integer, String>> dice101 =
          ReforgeDiceService.loadCharacterDiceEventOptions(dao, 101);
      check(dice101.size() == 1 && dice101.get(1002L).size() == 2, "batch dice load isolated to char 101");
      check("EVT_OPT_HP".equals(dice101.get(1002L).get(1)), "batch dice slot 1 matches");
    }
  }

  private static void verifyWireEncodingAndBaselineCompatibility(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("wire.db");
    try (Database db = new Database(dbPath.toString())) {
      seedP12Tables(db);
      exec(db, "INSERT INTO p12_item_jewel_sockets VALUES(301, 5001, 2, 'SHAPE_ROUND', 'SHAPE_STAR', 'Jewel_Ruby_5', 'Jewel_Sapphire_4', 2000)");
      exec(db, "INSERT INTO p12_item_star_engrave VALUES(301, 5001, 3, 2000)");
      exec(db, "INSERT INTO p12_item_star_engrave_pieces VALUES(301, 5001, 0, 1, 2, 2000), (301, 5001, 1, 0, 5, 2000)");

      InventoryItemBusiness.bind(db, new EquipmentDao(db));

      int hash = ItemHash.of("Weapon_Zenith_01");
      EquipmentSnapshot.Item upgradedEquip = new EquipmentSnapshot.Item(
          "MAIN_WEAPON", 10L, 5001L, "Weapon_Zenith_01", 250.0, hash, 90001L, 60,
          "LEGENDARY", 100.0f, 1, Map.of("AttackPower", 250.0f), Map.of(), 100.0f, 12, Map.of());
      InventoryItemBusiness.P12Batch batch = InventoryItemBusiness.loadBatch(301L);
      Map<String, Object> wireMap = InventoryItemBusiness.equipped(upgradedEquip, batch);
      byte[] encoded = NativeItemCodec.encode(wireMap);

      // Decode via P12ItemWireHelper (proven binary reference codec)
      P12ItemWireHelper.ItemData decodedRef = P12ItemWireHelper.readItemBody(new PacketReader(encoded));
      check(decodedRef.computedFlags() == (P12ItemWireHelper.FLAG_EXTEND | P12ItemWireHelper.FLAG_STAR_ENGRAVE),
          "wire flags include 0x0001 | 0x0020");
      check("Jewel_Ruby_5".equals(decodedRef.primaryJewelId()), "wire PrimaryJewelId matches");
      check("Jewel_Sapphire_4".equals(decodedRef.secondaryJewelId()), "wire SecondaryJewelId matches");
      check(decodedRef.extendInfo() != null
          && "SHAPE_ROUND".equals(decodedRef.extendInfo().primaryJewelSocketShapeId())
          && "SHAPE_STAR".equals(decodedRef.extendInfo().secondaryJewelSocketShapeId()),
          "wire ExtendInfo jewel socket shapes match");
      check(decodedRef.starEngraveInfo() != null && decodedRef.starEngraveInfo().level() == 3,
          "wire StarEngraveInfo level matches");
      check(decodedRef.starEngraveInfo().pieces().size() == 2
          && decodedRef.starEngraveInfo().pieces().get(0).active()
          && decodedRef.starEngraveInfo().pieces().get(0).attemptCount() == 2
          && !decodedRef.starEngraveInfo().pieces().get(1).active()
          && decodedRef.starEngraveInfo().pieces().get(1).attemptCount() == 5,
          "wire StarEngraveInfo pieces match");

      // Also verify NativeItemCodec.decode round-trip
      NativeWireCodec.Decoded nativeDecoded = NativeItemCodec.decode(encoded);
      check(((Number) nativeDecoded.values().get("OptionalFlags")).longValue() == 0x0021L,
          "NativeItemCodec.decode preserves OptionalFlags=0x0021");

      // Verify plain item without P12 records is byte-for-byte identical to baseline basic()
      EquipmentSnapshot.Item plainEquip = new EquipmentSnapshot.Item(
          "HEAD", 11L, 5002L, "Helmet_Plain_01", null, ItemHash.of("Helmet_Plain_01"), 90002L, 60,
          "RARE", 80.0f, 1, Map.of("Armor", 50.0f), Map.of(), 80.0f, 0, Map.of());
      Map<String, Object> viaBusiness = InventoryItemBusiness.equipped(plainEquip, batch);
      Map<String, Object> viaBaseline = NativeItemCodec.basic(
          plainEquip.itemHash(), plainEquip.serial(), plainEquip.stackCount(), plainEquip.grade(),
          plainEquip.durability(), plainEquip.maxDurability(), plainEquip.status(),
          ((Number) viaBusiness.get("ItemLockExpirationTime")).longValue(),
          ((Number) viaBusiness.get("ExpirationTime")).longValue(),
          List.of());
      byte[] businessBytes = NativeItemCodec.encode(viaBusiness);
      byte[] baselineBytes = NativeItemCodec.encode(viaBaseline);
      check(Arrays.equals(businessBytes, baselineBytes),
          "plain item without P12 extensions is byte-for-byte identical to baseline");
      check(((Number) viaBusiness.get("OptionalFlags")).longValue() == 0L,
          "plain item OptionalFlags remains 0");
    }
  }

  private static void verifyStatusProjectionAndCacheInvalidation(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("status.db");
    Path resDir = tempDir.resolve("Resource");
    writeMinimalStatusResources(resDir);
    System.setProperty("jfzr.resourceRoot", resDir.toString());

    // Configure JewelRuleCatalog and StarEngraveRuleCatalog with finite bonuses + one invalid/unknown field
    JewelRuleCatalog.JewelSpec ruby = new JewelRuleCatalog.JewelSpec(
        "Jewel_Ruby_Stat", Set.of("SHAPE_ROUND"), Set.of(), 0L,
        Map.of("AttackPower", 120.0f, "UnknownStatKey", 999.0f));
    JewelRuleCatalog.JewelSpec sapphire = new JewelRuleCatalog.JewelSpec(
        "Jewel_Sapphire_Stat", Set.of("SHAPE_STAR"), Set.of(), 0L,
        Map.of("Armor", 45.0f));
    JewelRuleCatalog.setTestOverride(new JewelRuleCatalog.Rules(
        Map.of(), Map.of(), Map.of(ruby.jewelId(), ruby, sapphire.jewelId(), sapphire), Map.of()));

    StarEngraveRuleCatalog.PieceRule pr = new StarEngraveRuleCatalog.PieceRule(1, 0L, List.of(), 1.0, 0.0, 1);
    StarEngraveRuleCatalog.LevelUpRule lur = new StarEngraveRuleCatalog.LevelUpRule(0L, List.of());
    StarEngraveRuleCatalog.RuleSet starRules = new StarEngraveRuleCatalog.RuleSet(
        3,
        Map.of(0, new StarEngraveRuleCatalog.LevelRule(0, pr, lur),
               1, new StarEngraveRuleCatalog.LevelRule(1, pr, lur)),
        Map.of(1, Map.of("AttackPower", 80.0f, "MaxHp", 500.0f),
               2, Map.of("AttackPower", 200.0f, "MaxHp", 1200.0f)));
    StarEngraveRuleCatalog.setTestOverride(starRules);

    try (Database db = new Database(dbPath.toString())) {
      seedStatusSchema(db);
      seedP12Tables(db);
      exec(db, "INSERT INTO game_character(id, account_id, name, class_id, level) VALUES(401, 1, 'StatHero', 1, 10)");

      EquipmentSnapshot.Item weapon = new EquipmentSnapshot.Item(
          "MAIN_WEAPON", 1L, 7001L, "Weapon_Stat_01", null, ItemHash.of("Weapon_Stat_01"), 70001L,
          10, "RARE", 100.0f, 1, Map.of("AttackPower", 100.0f), Map.of(), 100.0f, 0, Map.of());
      EquipmentSnapshot worn = new EquipmentSnapshot(401L, List.of(weapon), "rev-1", Map.of("MAIN_WEAPON", 0));
      EquipmentSnapshot naked = new EquipmentSnapshot(401L, List.of(), "rev-2", Map.of("MAIN_WEAPON", 0));

      PlayerStatusCalculator calc = new PlayerStatusCalculator(db, resDir.toString());
      PlayerStatusCalculator.Result base = calc.calculate("DEFAULT", 10, worn);
      double baseAtk = base.values().getOrDefault("AttackPower", 0.0);
      double baseArmor = base.values().getOrDefault("Armor", 0.0);
      double baseHp = base.values().getOrDefault("MaxHp", 0.0);

      // Persist jewel sockets + star engrave lv1 + dice event option (AttackPower +35 from XML)
      exec(db, "INSERT INTO p12_item_jewel_sockets VALUES(401, 7001, 2, 'SHAPE_ROUND', 'SHAPE_STAR', 'Jewel_Ruby_Stat', 'Jewel_Sapphire_Stat', 3000)");
      exec(db, "INSERT INTO p12_item_star_engrave VALUES(401, 7001, 1, 3000)");
      exec(db, "INSERT INTO p12_dice_reforge_state VALUES(401, 7001, 0, 'EVT_OPT_ATK_35', 1, 3000)");

      PlayerStatusCalculator.Result upgraded = calc.calculate("DEFAULT", 10, worn);
      check(Math.abs(upgraded.values().get("AttackPower") - (baseAtk + 120.0 + 80.0 + 35.0)) < 0.001,
          "AttackPower includes jewel(+120) + star(+80) + dice(+35)");
      check(Math.abs(upgraded.values().get("Armor") - (baseArmor + 45.0)) < 0.001,
          "Armor includes secondary jewel(+45)");
      check(Math.abs(upgraded.values().get("MaxHp") - (baseHp + 500.0)) < 0.001,
          "MaxHp includes star engrave(+500)");
      check(!upgraded.values().containsKey("UnknownStatKey"), "unknown stat key omitted safely");
      check(Double.isFinite(PlayerStatusCalculator.zenithPower(upgraded.values())), "zenithPower remains finite");

      // Upgrade star engrave to lv2 at SAME timestamp (tests cache invalidation even within same ms)
      exec(db, "UPDATE p12_item_star_engrave SET star_level = 2 WHERE character_id = 401 AND item_row_id = 7001");
      PlayerStatusCalculator.Result upgradedLv2 = calc.calculate("DEFAULT", 10, worn);
      check(Math.abs(upgradedLv2.values().get("AttackPower") - (baseAtk + 120.0 + 200.0 + 35.0)) < 0.001,
          "cache invalidated on star level update and reflects lv2 AttackPower(+200)");
      check(Math.abs(upgradedLv2.values().get("MaxHp") - (baseHp + 1200.0)) < 0.001,
          "cache invalidated on star level update and reflects lv2 MaxHp(+1200)");

      // Unequip item: P12 bonuses must drop to zero
      PlayerStatusCalculator.Result unequipped = calc.calculate("DEFAULT", 10, naked);
      check(Math.abs(unequipped.values().get("AttackPower") - (baseAtk - 100.0)) < 0.001,
          "unequipping removes equipment and all P12 AttackPower bonuses");
      check(Math.abs(unequipped.values().get("MaxHp") - baseHp) < 0.001,
          "unequipping removes star engrave MaxHp bonus");
    }
  }

  private static void writeMinimalStatusResources(Path resDir) throws Exception {
    Path formulaDir = resDir.resolve("Common/Script/Formula");
    Files.createDirectories(formulaDir);
    String playerStatusLua = """
        PlayerStatus["DEFAULT"]["AttackPower"].Basis = 100;
        PlayerStatus["DEFAULT"]["AttackPower"].Increment = 10;
        PlayerStatus["DEFAULT"]["Armor"].Basis = 20;
        PlayerStatus["DEFAULT"]["Armor"].Increment = 2;
        PlayerStatus["DEFAULT"]["MaxHp"].Basis = 1000;
        PlayerStatus["DEFAULT"]["MaxHp"].Increment = 100;
        """;
    Files.writeString(formulaDir.resolve("PlayerStatus.lua"), playerStatusLua, StandardCharsets.UTF_8);

    String updateStatusLua = """
        local hasFloatStatusList = { "Armor", "CriticalDamageRate", "DamagePlusRate", "DamagePlus", "DamageMinusRate", "DamageMinus", "TierAttackPower", "CriticalDamageRatePlusToMonster" }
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
    Files.writeString(formulaDir.resolve("UpdateStatus.lua"), updateStatusLua, StandardCharsets.UTF_8);

    Path itemDbDir = resDir.resolve("Common/Database/Item");
    Files.createDirectories(itemDbDir);
    Files.writeString(
        resDir.resolve("Common/Database/EventOptionInfoList.xml"),
        "<EventOptions><Option Id=\"EVT_OPT_ATK_35\"><Status Key=\"AttackPower\" Value=\"35.0\"/></Option></EventOptions>",
        StandardCharsets.UTF_8);
    Files.writeString(
        itemDbDir.resolve("DiceInfo.xml"),
        "<DiceInfos><Dice ItemId=\"Weapon_Stat_01\" OptionSlotCount=\"1\"><Option EventOptionId=\"EVT_OPT_ATK_35\" Weight=\"100\"/></Dice></DiceInfos>",
        StandardCharsets.UTF_8);
  }

  private static void seedStatusSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE IF NOT EXISTS DefaultStatusData (row_id INTEGER PRIMARY KEY AUTOINCREMENT, Key TEXT, StatusType TEXT, Range TEXT)");
    exec(db, "INSERT INTO DefaultStatusData(Key, StatusType, Range) VALUES"
        + "('AttackPower','Int','(0, 9999999)'),"
        + "('Armor','Float','(0, 9999999)'),"
        + "('MaxHp','Int','(1, 9999999)'),"
        + "('CriticalDamageRate','Float','(0, 100)'),"
        + "('DamagePlusRate','Float','(-10, 100)'),"
        + "('DamagePlus','Float','(-999999, 999999)'),"
        + "('DamageMinusRate','Float','(-10, 100)'),"
        + "('DamageMinus','Float','(-999999, 999999)'),"
        + "('TierAttackPower','Float','(0, 9999999)'),"
        + "('CriticalDamageRatePlusToMonster','Float','(0, 100)')");
    exec(db, "CREATE TABLE IF NOT EXISTS game_character (id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, class_id INTEGER, level INTEGER)");
    exec(db, "CREATE TABLE IF NOT EXISTS p3_status_revision (character_id INTEGER PRIMARY KEY, revision INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE IF NOT EXISTS account_vip (account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0, membership_expire TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS vip_effect_status (vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
    exec(db, "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat (character_id INTEGER, status_key TEXT, value INTEGER)");
  }

  private static void seedP12Tables(Database db) throws Exception {
    exec(db, "CREATE TABLE IF NOT EXISTS p12_item_jewel_sockets ("
        + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, socket_count INTEGER NOT NULL DEFAULT 0, "
        + "primary_socket_shape_id TEXT NOT NULL DEFAULT '', secondary_socket_shape_id TEXT NOT NULL DEFAULT '', "
        + "primary_jewel_id TEXT NOT NULL DEFAULT '', secondary_jewel_id TEXT NOT NULL DEFAULT '', "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, item_row_id))");
    exec(db, "CREATE TABLE IF NOT EXISTS p12_item_star_engrave ("
        + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, star_level INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, item_row_id))");
    exec(db, "CREATE TABLE IF NOT EXISTS p12_item_star_engrave_pieces ("
        + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, piece_slot INTEGER NOT NULL, "
        + "active INTEGER NOT NULL DEFAULT 0, attempt_count INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, item_row_id, piece_slot))");
    exec(db, "CREATE TABLE IF NOT EXISTS p12_dice_reforge_state ("
        + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, option_slot INTEGER NOT NULL, "
        + "event_option_id TEXT NOT NULL, reforge_count INTEGER NOT NULL DEFAULT 1, "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, instance_id, option_slot))");
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
  }

  private static void deleteRecursively(Path dir) {
    try {
      if (Files.exists(dir)) {
        try (var stream = Files.walk(dir)) {
          stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
            try {
              Files.deleteIfExists(p);
            } catch (Exception ignored) {
              // best-effort temp cleanup
            }
          });
        }
      }
    } catch (Exception ignored) {
      // best-effort temp cleanup
    }
  }
}
