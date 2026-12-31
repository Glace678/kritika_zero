// 【职责】Loop G05 全套回归测试：外观目录、外发字节边界、染色扣点回滚、套装属性去重与角色外观聚合/预设/AOI快照。
// 【输入输出】独立临时目录与 SQLite 库，验证 AppearanceCatalog、AppearanceWireCheck、DyePointService、WardrobeStatusBonuses 与 CharacterAppearanceService。
// 【不变量】每个用例隔离临时库与临时 XML，不污染生产配置；异常路径必须原子回滚且不修改原状态。
// 【修改指南】新增外观规则或协议字段时同步补充边界、降级与回滚断言。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.RoleOtherPlayerNativeCodec;
import org.jfzr.protocol.RolePartialNativeCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class CharacterAppearanceRegression {
  private static int checks;

  private CharacterAppearanceRegression() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("g05-appearance-reg-");
    try {
      Path xmlRoot = writeValidXmlCatalog(work.resolve("res-ok"));
      AppearanceCatalog catalog = AppearanceCatalog.load(xmlRoot);
      testAppearanceCatalog(work, catalog);
      testWardrobeStatusBonuses(work.resolve("wardrobe.db"));
      testDyePointServiceAndRollback(work.resolve("dye.db"), catalog);
      testDyeExpireTimeFiltering(work.resolve("dye-expire.db"), catalog);
      testDyePointServiceEntryGuard(work, catalog);

      testWearSyncSelectedActiveGuard(work.resolve("wear-sync.db"));
      testCharacterAppearanceServiceAndWire(work.resolve("service.db"), catalog);
      testPresetPersistenceAndAtomicRestore(work, catalog);
      System.out.println("PASS CharacterAppearanceRegression checks=" + checks);
    } finally {
      deleteTree(work);
    }
  }

  private static void testAppearanceCatalog(Path work, AppearanceCatalog catalog) throws Exception {
    require(AppearanceCatalog.avatarSlotParts().size() == 15, "15 canonical avatar slots");
    require("FACE".equals(AppearanceCatalog.partForSlot(1, 0)), "slot 0 FACE");
    require("HEAD".equals(AppearanceCatalog.partForSlot(1, 1)), "slot 1 HEAD");
    require("EVENT".equals(AppearanceCatalog.partForSlot(1, 9)), "slot 9 EVENT");
    require("EVENT".equals(AppearanceCatalog.partForSlot(2, 12)), "slot 12 EVENT on tab 2");
    require("FOOTPRINT".equals(AppearanceCatalog.partForSlot(1, 14)), "slot 14 FOOTPRINT");
    require("PET".equals(AppearanceCatalog.partForSlot(3, 0)), "tab 3 slot 0 PET");
    require(!AppearanceCatalog.isValidWearSlot(1, -1), "negative avatar slot rejected");
    require(!AppearanceCatalog.isValidWearSlot(1, 15), "slot 15 rejected");
    require(!AppearanceCatalog.isValidWearSlot(3, 1), "pet slot 1 rejected");
    require(!AppearanceCatalog.isValidWearSlot(0, 0), "basic tab rejected as wear slot");
    require(AppearanceCatalog.isKnownEquipPart("UPPER") && AppearanceCatalog.isKnownEquipPart("PET"),
        "known equip parts");
    require(!AppearanceCatalog.isKnownEquipPart("UNKNOWN_PART"), "unknown equip part");
    require(AppearanceCatalog.isValidChannel(0) && AppearanceCatalog.isValidChannel(3), "valid channels");
    require(!AppearanceCatalog.isValidChannel(-1) && !AppearanceCatalog.isValidChannel(4), "invalid channels");

    require(catalog.hasColor(0) && catalog.hasColor(1) && !catalog.hasColor(999), "color lookup");
    require(catalog.resolveColor(999).equals(catalog.colors.get(0)), "missing color degrades to base 0");
    require(catalog.isDyeable("NormalHat", "RARE", "HEAD", true), "dyeable normal item");
    require(catalog.isDyeable("NormalHat", null, "HEAD", true), "null grade does not throw NPE");
    require(catalog.isDyeable("NormalHat", "RARE", null, true), "null equipPart does not throw NPE");
    require(!catalog.isDyeable("BannedHat", null, null, true), "limited item blocked with null grade/part");
    require(!catalog.isDyeable("BannedHat", "RARE", "HEAD", true), "limited item blocked");
    require(!catalog.isDyeable("NormalHat", "BANNED_GRADE", "HEAD", true), "limited grade blocked");
    require(!catalog.isDyeable("NormalHat", "RARE", "FOOTPRINT", true), "limited part blocked");
    require(!catalog.isDyeable("NormalHat", "RARE", "HEAD", false), "non-dyeable flag blocked");

    // Optional limit lists omitted should degrade to empty sets
    Path minimalRoot = writeMinimalXmlWithoutLimits(work.resolve("res-nolimits"));
    AppearanceCatalog minimal = AppearanceCatalog.load(minimalRoot);
    require(minimal.parts.isEmpty() && minimal.grades.isEmpty() && minimal.items.isEmpty(),
        "omitted limit lists degrade to empty sets");

    // Malformed RGBA must throw IllegalArgumentException (not StringIndexOutOfBoundsException)
    Path badRoot = writeBadRgbaXml(work.resolve("res-bad"));
    expectThrows(IllegalArgumentException.class, () -> AppearanceCatalog.load(badRoot), "malformed RGBA");

    // Missing config degradation via loadOrFallback
    AppearanceCatalog fallbackMissing = AppearanceCatalog.loadOrFallback(work.resolve("nonexistent"));
    require(fallbackMissing.hasColor(0) && fallbackMissing.resolveColor(42).equals(AppearanceCatalog.DEFAULT_RGBA),
        "missing catalog degrades cleanly");
    AppearanceCatalog fallbackNull = AppearanceCatalog.loadOrFallback(null);
    require(fallbackNull.resolveColor(1).equals(AppearanceCatalog.DEFAULT_RGBA), "null root degrades cleanly");

    // Decoupled fallback: valid AvatarDyeColorInfo.xml without GuildInfo.xml preserves dye colors
    Path dyeOnlyRoot = writeValidXmlCatalog(work.resolve("res-dye-only"));
    Files.delete(dyeOnlyRoot.resolve("Common/Database/GuildInfo.xml"));
    AppearanceCatalog dyeOnly = AppearanceCatalog.loadOrFallback(dyeOnlyRoot);
    require(dyeOnly.hasColor(1) && dyeOnly.resolveColor(1).equals(catalog.resolveColor(1)),
        "missing GuildInfo.xml preserves valid dye color 1");
    require(dyeOnly.thresholds.equals(List.of(0))
            && dyeOnly.loginXp == 0
            && dyeOnly.fatigueXp == 0
            && dyeOnly.spPerLevel == 0
            && "".equals(dyeOnly.soloPassive),
        "missing GuildInfo.xml degrades guild fields safely");

    // Decoupled fallback: broken AvatarDyeColorInfo.xml with valid GuildInfo.xml preserves guild config
    AppearanceCatalog badDyeGoodGuild = AppearanceCatalog.loadOrFallback(badRoot);
    require(badDyeGoodGuild.hasColor(0)
            && !badDyeGoodGuild.hasColor(1)
            && badDyeGoodGuild.resolveColor(0).equals(AppearanceCatalog.DEFAULT_RGBA),
        "broken dye XML degrades dye catalog only");
    require(badDyeGoodGuild.thresholds.equals(List.of(0))
            && badDyeGoodGuild.loginXp == 5
            && badDyeGoodGuild.fatigueXp == 1
            && badDyeGoodGuild.spPerLevel == 1
            && "G1".equals(badDyeGoodGuild.soloPassive),
        "broken dye XML preserves valid guild config");
  }

  private static void testWardrobeStatusBonuses(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedWardrobeSchema(db);
      var wear = List.of(
          new Phase3Gear.Worn(1, 1, 1001L, 1L, "AvHead", "RARE", 100f, 1001L, 0, true, "",
              "SET_A", "ATK|HP", "10|100"),
          new Phase3Gear.Worn(1, 9, 1002L, 2L, "AvEv1", "RARE", 100f, 1002L, 0, true, "",
              "SET_A", "ATK", "5"),
          // Second EVENT slot (slot 10) for same SET_A: deduplicated to 1 EVENT part!
          new Phase3Gear.Worn(1, 10, 1003L, 3L, "AvEv2", "RARE", 100f, 1003L, 0, true, "",
              "SET_A", "DEF", "3"),
          // Duplicate slot (1,1) should be ignored (no double stacking)
          new Phase3Gear.Worn(1, 1, 1004L, 1L, "AvHeadDup", "RARE", 100f, 1004L, 0, true, "",
              "SET_A", "ATK", "999"),
          // Cosmetic AVATAR_LOOK (tab 2) must NEVER contribute item stats or set counts
          new Phase3Gear.Worn(2, 4, 2001L, 4L, "LookUpper", "RARE", 100f, 2001L, 0, true, "",
              "SET_A", "ATK", "500"),
          new Phase3Gear.Worn(2, 7, 2002L, 5L, "LookLower", "RARE", 100f, 2002L, 0, true, "",
              "SET_A", "HP", "500"),
          // Combat BASIC tab (tab 0) must be ignored by WardrobeStatusBonuses
          new Phase3Gear.Worn(0, 0, 3001L, 6L, "BasicSword", "RARE", 100f, 3001L, 0, true, "",
              "", "ATK", "777"),
          // Pet tab (tab 3) contributes item stats only
          new Phase3Gear.Worn(3, 0, 4001L, 7L, "Pet1", "RARE", 100f, 4001L, 0, true, "PET_01",
              "", "CRIT", "7"));

      try (var conn = db.open()) {
        var breakdown = WardrobeStatusBonuses.breakdown(conn, wear);
        require(breakdown.skippedLookCount() == 2, "two AVATAR_LOOK items skipped");
        require(Double.compare(breakdown.itemBonuses().get("ATK"), 15.0) == 0, "item ATK = 10 + 5");
        require(Double.compare(breakdown.itemBonuses().get("HP"), 100.0) == 0, "item HP = 100");
        require(Double.compare(breakdown.itemBonuses().get("DEF"), 3.0) == 0, "item DEF = 3");
        require(Double.compare(breakdown.itemBonuses().get("CRIT"), 7.0) == 0, "pet CRIT = 7");
        // SET_A has HEAD + EVENT (2 unique parts, NOT 3!). 2-piece ADD triggers (+20 ATK), 3-piece does NOT!
        require(breakdown.setDetails().size() == 1, "only 2-piece ADD tier triggers");
        var detail = breakdown.setDetails().get(0);
        require("SET_A".equals(detail.setId())
            && detail.matchedPieces() == 2
            && detail.matchedParts().equals(Set.of("EVENT", "HEAD"))
            && detail.minEquippedCount() == 2
            && "ATK".equals(detail.statId())
            && Double.compare(detail.value(), 20.0) == 0,
            "exact deduplicated set breakdown");
        require(Double.compare(breakdown.totalBonuses().get("ATK"), 35.0) == 0, "total ATK = 15 + 20");
        require(WardrobeStatusBonuses.bonuses(conn, wear).equals(breakdown.totalBonuses()),
            "bonuses() matches breakdown().totalBonuses()");
        verifyWardrobeThresholdAndDedupEdgeCases(db, conn);
      }
    }
  }

  private static void verifyWardrobeThresholdAndDedupEdgeCases(
      Database db, java.sql.Connection conn) throws Exception {
    sql(db,
        "INSERT INTO EquipmentSetInfo VALUES(2,'SET_INVALID','UPPER','Item/EquipmentSetAvatarInfo_CN.xml')",
        "INSERT INTO EquipEffectInfo VALUES"
            + "(20,'EquipmentSetInfo','2',0),"
            + "(21,'EquipmentSetInfo','2',-1),"
            + "(22,'EquipmentSetInfo','1',1)",
        "INSERT INTO IncreaseStatus VALUES"
            + "(200,'EquipEffectInfo','20','ATK','ADD',333.0),"
            + "(201,'EquipEffectInfo','21','HP','ADD',444.0),"
            + "(202,'EquipEffectInfo','22','','ADD',555.0),"
            + "(203,'EquipEffectInfo','22','   ','ADD',666.0),"
            + "(204,'EquipEffectInfo','22',NULL,'ADD',777.0)");

    // Wearing HEAD of SET_INVALID yields 0 eligible parts (only UPPER allowed),
    // and SET_A has blank/null statId rows; none of these invalid rows may trigger.
    var invalidSetWear = List.of(
        new Phase3Gear.Worn(1, 1, 5001L, 1L, "AvHeadInvalid", "RARE", 100f, 5001L, 0, true, "",
            "SET_INVALID", "ATK", "4"),
        new Phase3Gear.Worn(1, 4, 5002L, 2L, "AvUpperA", "RARE", 100f, 5002L, 0, true, "",
            "SET_A", "HP", "12"));
    var invalidSetBreakdown = WardrobeStatusBonuses.breakdown(conn, invalidSetWear);
    require(invalidSetBreakdown.setBonuses().isEmpty() && invalidSetBreakdown.setDetails().isEmpty(),
        "non-positive MinEquipedCount and blank/null statId must produce no set bonuses");
    require(Double.compare(invalidSetBreakdown.totalBonuses().get("ATK"), 4.0) == 0
        && Double.compare(invalidSetBreakdown.totalBonuses().get("HP"), 12.0) == 0,
        "only legitimate item stats remain when invalid set rows are filtered");

    // Duplicate instanceId (6001L) placed in new slot (1,4) must be rejected without polluting
    // slot (1,4), so subsequent valid instance (6002L) in slot (1,4) is still counted.
    var dupInstanceWear = List.of(
        new Phase3Gear.Worn(1, 1, 6001L, 1L, "AvHead1", "RARE", 100f, 6001L, 0, true, "",
            "", "ATK", "10"),
        new Phase3Gear.Worn(1, 4, 6001L, 2L, "AvUpperDupInst", "RARE", 100f, 6001L, 0, true, "",
            "", "ATK", "999"),
        new Phase3Gear.Worn(1, 4, 6002L, 2L, "AvUpperLegit", "RARE", 100f, 6002L, 0, true, "",
            "", "HP", "50"),
        // Non-positive instanceId still deduplicates by tab:slot only
        new Phase3Gear.Worn(1, 7, 0L, 3L, "AvLowerTemplate1", "RARE", 100f, 0L, 0, true, "",
            "", "DEF", "6"),
        new Phase3Gear.Worn(1, 8, 0L, 4L, "AvShoesTemplate", "RARE", 100f, 0L, 0, true, "",
            "", "DEF", "4"),
        new Phase3Gear.Worn(1, 7, 0L, 3L, "AvLowerTemplateDupSlot", "RARE", 100f, 0L, 0, true, "",
            "", "DEF", "888"));
    var dedupBreakdown = WardrobeStatusBonuses.breakdown(conn, dupInstanceWear);
    require(Double.compare(dedupBreakdown.itemBonuses().get("ATK"), 10.0) == 0,
        "duplicate instanceId on new slot rejected");
    require(Double.compare(dedupBreakdown.itemBonuses().get("HP"), 50.0) == 0,
        "subsequent valid instance on same slot still counted");
    require(Double.compare(dedupBreakdown.itemBonuses().get("DEF"), 10.0) == 0,
        "non-positive instanceId deduplicates by tab:slot only");
  }

  private static void testDyePointServiceAndRollback(Path dbPath, AppearanceCatalog catalog)
      throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedAppearanceDb(db, catalog);
      require(DyePointService.balance(db, 1L) == 25, "account 1 dye balance = 25");
      require(DyePointService.balance(db, 999L) == 0, "missing account dye balance = 0");
      require(DyePointService.balanceForCharacter(db, 1L) == 25, "character 1 dye balance = 25");
      expectThrows(IllegalArgumentException.class, () -> DyePointService.balance(db, 0L), "invalid accountId");
      expectThrows(IllegalArgumentException.class,
          () -> DyePointService.balanceForCharacter(db, 999L), "unknown character balance");
      sql(db, "INSERT INTO game_character VALUES(2,1,'DeletedHero','2026-01-01T00:00:00Z')");
      expectThrows(IllegalArgumentException.class,
          () -> DyePointService.balanceForCharacter(db, 2L), "soft-deleted character balance");

      // Multi-channel atomic dye: ch0 -> color 1 (cost 7), ch1 -> color 2 (cost 11) => total 18, balance 25 -> 7
      var change = new AvatarDyes.Change(1, 1, Map.of(0, 1, 1, 2));
      var receipt = DyePointService.applyChanges(db, 1L, List.of(change));
      require(receipt.beforePoints() == 25 && receipt.afterPoints() == 7 && receipt.cost() == 18,
          "multi-channel dye charge 25 -> 7");
      require(receipt.palettes().get(501L).equals(Map.of(0, 1, 1, 2)), "persisted 2 channels");
      require(DyePointService.balanceForCharacter(db, 1L) == 7, "balance updated to 7");

      // Replaying same colors costs 0
      var replay = DyePointService.applyChanges(db, 1L, List.of(change));
      require(replay.cost() == 0 && replay.afterPoints() == 7, "replay costs 0");

      // Insufficient balance rollback: ch2 -> color 1 (7) + ch3 -> color 2 (11) = 18 > 7
      var tooExpensive = new AvatarDyes.Change(1, 1, Map.of(2, 1, 3, 2));
      expectThrows(IllegalArgumentException.class,
          () -> DyePointService.applyChanges(db, 1L, List.of(tooExpensive)), "insufficient points");
      require(DyePointService.balanceForCharacter(db, 1L) == 7, "balance rolled back after insufficient points");
      require(AvatarDyes.palette(db, 501L).equals(Map.of(0, 1, 1, 2)),
          "all dye channels rolled back on insufficient points");

      // Invalid channel & unknown color rejection
      expectThrows(IllegalArgumentException.class,
          () -> DyePointService.applyChanges(db, 1L, List.of(new AvatarDyes.Change(1, 1, Map.of(4, 1)))),
          "invalid channel 4 rejected");
      expectThrows(IllegalArgumentException.class,
          () -> DyePointService.applyChanges(db, 1L, List.of(new AvatarDyes.Change(1, 1, Map.of(0, 999)))),
          "unknown color 999 rejected");
      // Non-dyeable item (slot 4, Dyeable=false)
      expectThrows(IllegalArgumentException.class,
          () -> DyePointService.applyChanges(db, 1L, List.of(new AvatarDyes.Change(1, 4, Map.of(0, 1)))),
          "non-dyeable item rejected");
      require(DyePointService.balanceForCharacter(db, 1L) == 7, "balance untouched after rejected dyes");

      verifyNullMetadataDyeSafety(db);
      verifySoftDeletedCharacterDyeBlocked(db);
    }
  }

  private static void testDyeExpireTimeFiltering(Path dbPath, AppearanceCatalog catalog)
      throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedAppearanceDb(db, catalog);
      sql(db,
          "ALTER TABLE character_inventory ADD COLUMN expire_time TEXT",
          "UPDATE account_dye_point SET points=100 WHERE account_id=1",
          "INSERT INTO ItemInfo VALUES"
              + "(10,'DyePermNull','RARE','true','HEAD','','','',''),"
              + "(11,'DyePermEmpty','RARE','true','HAIR','','','',''),"
              + "(12,'DyePermBlank','RARE','true','UPPER','','','',''),"
              + "(13,'DyeFutureSpace','RARE','true','LOWER','','','',''),"
              + "(14,'DyeFutureIso','RARE','true','SHOES','','','',''),"
              + "(15,'DyeExpSpace','RARE','true','GLOVE','','','',''),"
              + "(16,'DyeExpIso','RARE','true','EYE','','','',''),"
              + "(17,'DyeCorrupt','RARE','true','MOUTH','','','','')",
          "INSERT INTO character_inventory"
              + "(id,character_id,slot_key,slot_index,item_serial,item_row_id,item_id,tab,equipped,expire_time) VALUES"
              + "(610,1,0,-1,610,10,'DyePermNull',4,1,NULL),"
              + "(611,1,0,-1,611,11,'DyePermEmpty',4,1,''),"
              + "(612,1,0,-1,612,12,'DyePermBlank',4,1,' \t\n '),"
              + "(613,1,0,-1,613,13,'DyeFutureSpace',4,1,'2099-12-31 23:59:59'),"
              + "(614,1,0,-1,614,14,'DyeFutureIso',4,1,'2099-12-31T23:59:59Z'),"
              + "(615,1,0,-1,615,15,'DyeExpSpace',4,1,'2020-01-01 00:00:00'),"
              + "(616,1,0,-1,616,16,'DyeExpIso',4,1,'2020-01-01T00:00:00Z'),"
              + "(617,1,0,-1,617,17,'DyeCorrupt',4,1,'not-a-date')",
          "DELETE FROM p3_worn WHERE character_id=1",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(1,1,1,610,1),(1,1,2,611,1),(1,1,4,612,1),(1,1,7,613,1),(1,1,8,614,1),"
              + "(1,1,5,615,1),(1,1,3,616,1),(1,1,6,617,1)");

      // Expired (space-separated, ISO-8601) and corrupt expire_time must fail closed with zero mutations
      for (int slot : new int[] {5, 3, 6}) {
        expectThrows(IllegalArgumentException.class,
            () -> DyePointService.applyChanges(db, 1L, List.of(new AvatarDyes.Change(1, slot, Map.of(0, 1)))),
            "expired/corrupt slot " + slot + " rejected");
      }
      require(DyePointService.balanceForCharacter(db, 1L) == 100, "balance untouched after expired/corrupt dye");
      require(AvatarDyes.palette(db, 615L).isEmpty()
          && AvatarDyes.palette(db, 616L).isEmpty()
          && AvatarDyes.palette(db, 617L).isEmpty(), "expired/corrupt items have empty p3_dye");

      // Mixed batch (valid + expired in both orders) must roll back atomically with zero point loss
      var validChange = new AvatarDyes.Change(1, 1, Map.of(0, 1));
      var expiredChange = new AvatarDyes.Change(1, 5, Map.of(0, 1));
      expectThrows(IllegalArgumentException.class,
          () -> DyePointService.applyChanges(db, 1L, List.of(validChange, expiredChange)),
          "mixed batch valid-then-expired rejected");
      expectThrows(IllegalArgumentException.class,
          () -> DyePointService.applyChanges(db, 1L, List.of(expiredChange, validChange)),
          "mixed batch expired-then-valid rejected");
      require(DyePointService.balanceForCharacter(db, 1L) == 100, "balance untouched after mixed batch rollback");
      require(AvatarDyes.palette(db, 610L).isEmpty() && AvatarDyes.palette(db, 615L).isEmpty(),
          "mixed batch rollback leaves both items unchanged in p3_dye");

      // Permanent (NULL, empty, whitespace-only) and future unexpired items succeed normally
      var validReceipt = DyePointService.applyChanges(db, 1L, List.of(
          new AvatarDyes.Change(1, 1, Map.of(0, 1)),
          new AvatarDyes.Change(1, 2, Map.of(0, 1)),
          new AvatarDyes.Change(1, 4, Map.of(0, 1)),
          new AvatarDyes.Change(1, 7, Map.of(0, 1)),
          new AvatarDyes.Change(1, 8, Map.of(0, 1))));
      require(validReceipt.beforePoints() == 100 && validReceipt.afterPoints() == 65 && validReceipt.cost() == 35,
          "5 valid permanent/unexpired items charged 5 * 7 = 35");
      for (long id : new long[] {610L, 611L, 612L, 613L, 614L}) {
        require(AvatarDyes.palette(db, id).equals(Map.of(0, 1)), "valid item " + id + " persisted in p3_dye");
      }
    }
  }

  private static void testDyePointServiceEntryGuard(Path work, AppearanceCatalog catalog)
      throws Exception {
    try (var db = new Database(work.resolve("dye-entry-guard.db").toString(), SoloBalance.VANILLA)) {
      seedAppearanceDb(db, catalog);
      sql(db,
          "ALTER TABLE character_inventory ADD COLUMN expire_time TEXT",
          "UPDATE account_dye_point SET points=100 WHERE account_id=1",
          "INSERT INTO game_character VALUES(2,1,'DeletedEntryHero','2026-01-01T00:00:00Z')",
          "INSERT INTO ItemInfo VALUES"
              + "(20,'GuardPerm','RARE','true','HEAD','','','',''),"
              + "(21,'GuardFuture','RARE','true','HAIR','','','',''),"
              + "(22,'GuardExpired','RARE','true','UPPER','','','',''),"
              + "(23,'GuardCorrupt','RARE','true','LOWER','','','','')",
          "INSERT INTO character_inventory"
              + "(id,character_id,slot_key,slot_index,item_serial,item_row_id,item_id,tab,equipped,expire_time) VALUES"
              + "(720,1,0,-1,720,20,'GuardPerm',4,1,NULL),"
              + "(721,1,0,-1,721,21,'GuardFuture',4,1,'2099-12-31T23:59:59Z'),"
              + "(722,1,0,-1,722,22,'GuardExpired',4,1,'2020-01-01 00:00:00'),"
              + "(723,1,0,-1,723,23,'GuardCorrupt',4,1,'bad-timestamp'),"
              + "(724,2,0,-1,724,20,'GuardPerm',4,1,NULL)",
          "DELETE FROM p3_worn WHERE character_id=1",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(1,1,1,720,1),(1,1,2,721,1),(1,1,4,722,1),(1,1,7,723,1),(2,1,1,724,1)");

      // 1. Expired costume rejected at DyePointService entry guard; balance & p3_dye unchanged
      expectThrowsMessage(
          IllegalArgumentException.class,
          "Expired or unavailable dye target",
          () -> DyePointService.applyChanges(db, 1L, List.of(new AvatarDyes.Change(1, 4, Map.of(0, 1)))),
          "entry guard blocks expired costume");
      expectThrowsMessage(
          IllegalArgumentException.class,
          "Expired or unavailable dye target",
          () -> DyePointService.applyChanges(
              db, 1L, List.of(new AvatarDyes.Change(1, 1, Map.of(0, 1)), new AvatarDyes.Change(1, 4, Map.of(0, 1)))),
          "entry guard blocks mixed batch with expired costume");

      // 2. Corrupt expire_time rejected at DyePointService entry guard; balance & p3_dye unchanged
      expectThrowsMessage(
          IllegalArgumentException.class,
          "Expired or unavailable dye target",
          () -> DyePointService.applyChanges(db, 1L, List.of(new AvatarDyes.Change(1, 7, Map.of(0, 1)))),
          "entry guard blocks corrupt expire_time costume");

      // 3. Soft-deleted character rejected at DyePointService entry guard; account shared points unchanged
      expectThrowsMessage(
          IllegalArgumentException.class,
          "Unknown or deleted character",
          () -> DyePointService.applyChanges(db, 2L, List.of(new AvatarDyes.Change(1, 1, Map.of(0, 1)))),
          "entry guard blocks soft-deleted character");
      require(DyePointService.balance(db, 1L) == 100, "entry guard leaves account dye balance untouched");
      require(AvatarDyes.palette(db, 720L).isEmpty()
          && AvatarDyes.palette(db, 722L).isEmpty()
          && AvatarDyes.palette(db, 723L).isEmpty()
          && AvatarDyes.palette(db, 724L).isEmpty(),
          "entry guard leaves p3_dye untouched after rejections");

      // 4a. Permanent & unexpired future costumes succeed normally
      var okReceipt = DyePointService.applyChanges(
          db, 1L, List.of(new AvatarDyes.Change(1, 1, Map.of(0, 1)), new AvatarDyes.Change(1, 2, Map.of(0, 2))));
      require(okReceipt.beforePoints() == 100 && okReceipt.afterPoints() == 82 && okReceipt.cost() == 18,
          "permanent and future unexpired costumes charge 7 + 11 = 18");
      require(AvatarDyes.palette(db, 720L).equals(Map.of(0, 1))
          && AvatarDyes.palette(db, 721L).equals(Map.of(0, 2)),
          "permanent and future unexpired costumes persisted in p3_dye");
    }

    // 4b. Legacy DB without expire_time column still enforces delete_at IS NULL and dyes valid items
    try (var legacyDb = new Database(work.resolve("dye-entry-legacy.db").toString(), SoloBalance.VANILLA)) {
      seedAppearanceDb(legacyDb, catalog);
      sql(legacyDb,
          "INSERT INTO game_character VALUES(2,1,'DeletedLegacyHero','2026-01-01T00:00:00Z')",
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_row_id,item_id,tab,equipped)"
              + " VALUES(730,2,0,-1,730,1,'AvHead',4,1)",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES(2,1,1,730,1)");
      expectThrowsMessage(
          IllegalArgumentException.class,
          "Unknown or deleted character",
          () -> DyePointService.applyChanges(legacyDb, 2L, List.of(new AvatarDyes.Change(1, 1, Map.of(0, 1)))),
          "legacy DB without expire_time still blocks soft-deleted character");
      require(DyePointService.balance(legacyDb, 1L) == 25 && AvatarDyes.palette(legacyDb, 730L).isEmpty(),
          "legacy DB soft-deleted rejection leaves points and p3_dye untouched");

      var legacyReceipt = DyePointService.applyChanges(
          legacyDb, 1L, List.of(new AvatarDyes.Change(1, 1, Map.of(0, 1))));
      require(legacyReceipt.beforePoints() == 25 && legacyReceipt.afterPoints() == 18 && legacyReceipt.cost() == 7,
          "legacy DB without expire_time dyes active character normally");
      require(AvatarDyes.palette(legacyDb, 501L).equals(Map.of(0, 1)),
          "legacy DB without expire_time persists p3_dye");
    }
  }

  private static void verifyNullMetadataDyeSafety(Database db) throws Exception {
    sql(db,
        "UPDATE account_dye_point SET points=50 WHERE account_id=1",
        "INSERT INTO ItemInfo VALUES"
            + "(11,'NullMetaHat',NULL,'true',NULL,'','','',''),"
            + "(12,'BannedHat',NULL,'true',NULL,'','','',''),"
            + "(13,'   ',NULL,'true',NULL,'','','','')",
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_row_id,item_id,tab,equipped)"
            + " VALUES(511,1,0,-1,511,11,'NullMetaHat',4,1),"
            + "(512,1,0,-1,512,12,'BannedHat',4,1),"
            + "(513,1,0,-1,513,13,'   ',4,1)",
        "INSERT INTO p3_worn(character_id,tab,slot,instance,visible)"
            + " VALUES(1,1,2,511,1),(1,1,3,512,1),(1,1,5,513,1)");

    // 空 Grade 与空 EquipInfo_EquipPart 的可染色时装应安全完成染色，不抛 NPE
    var receipt = DyePointService.applyChanges(db, 1L, List.of(new AvatarDyes.Change(1, 2, Map.of(0, 1))));
    require(receipt.beforePoints() == 50 && receipt.afterPoints() == 43 && receipt.cost() == 7,
        "null metadata item dyed via DyePointService without NPE");
    require(receipt.palettes().get(511L).equals(Map.of(0, 1)), "null metadata channel 0 persisted");

    var wallet = AvatarDyes.dye(db, 1L, List.of(new AvatarDyes.Change(1, 2, Map.of(1, 2))));
    require(wallet.oldPoints() == 43 && wallet.newPoints() == 32,
        "null metadata item dyed via AvatarDyes without NPE");
    require(AvatarDyes.palette(db, 511L).equals(Map.of(0, 1, 1, 2)), "null metadata channel 1 persisted");

    // 命中限染名单或空白 Id 且元数据为 NULL 时，应抛 IllegalArgumentException 而非 NPE
    expectThrows(IllegalArgumentException.class,
        () -> DyePointService.applyChanges(db, 1L, List.of(new AvatarDyes.Change(1, 3, Map.of(0, 1)))),
        "limited item with null grade/part rejected by DyePointService");
    expectThrows(IllegalArgumentException.class,
        () -> AvatarDyes.dye(db, 1L, List.of(new AvatarDyes.Change(1, 3, Map.of(0, 1)))),
        "limited item with null grade/part rejected by AvatarDyes");
    expectThrows(IllegalArgumentException.class,
        () -> AvatarDyes.dye(db, 1L, List.of(new AvatarDyes.Change(1, 5, Map.of(0, 1)))),
        "blank item id with null grade/part rejected by AvatarDyes");
    require(DyePointService.balanceForCharacter(db, 1L) == 32, "balance untouched after null-meta rejections");
    require(AvatarDyes.palette(db, 512L).isEmpty() && AvatarDyes.palette(db, 513L).isEmpty(),
        "rejected null-meta items have no persisted dye rows");
  }

  private static void verifySoftDeletedCharacterDyeBlocked(Database db) throws Exception {
    sql(db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_row_id,item_id,tab,equipped)"
            + " VALUES(521,2,0,-1,521,1,'AvHead',4,1)",
        "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES(2,1,1,521,1)");
    int pointsBefore = DyePointService.balance(db, 1L);
    var deletedChange = List.of(new AvatarDyes.Change(1, 1, Map.of(0, 1)));

    expectThrows(IllegalArgumentException.class,
        () -> AvatarDyes.dye(db, 2L, deletedChange),
        "soft-deleted character blocked by AvatarDyes.dye");
    expectThrows(IllegalArgumentException.class,
        () -> DyePointService.applyChanges(db, 2L, deletedChange),
        "soft-deleted character blocked by DyePointService.applyChanges");
    require(DyePointService.balance(db, 1L) == pointsBefore,
        "soft-deleted character dye leaves account dye points untouched");
    require(AvatarDyes.palette(db, 521L).isEmpty(),
        "soft-deleted character dye writes zero p3_dye rows");
  }

  private static void testWearSyncSelectedActiveGuard(Path dbPath) throws Exception {
    Path resRoot = Files.isDirectory(Path.of("resource-minimal"))
        ? Path.of("resource-minimal").toAbsolutePath()
        : Path.of("../resource-minimal").toAbsolutePath();
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", resRoot.toString());
    System.setProperty("jfzr.keepalive.enabled", "false");
    ServerConfig config = ServerConfig.load();
    try (var db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      bootstrapMinimalContextTables(db);
      try (GameContext ctx = openTestContext(config, db)) {
        try {
          var accounts = new AccountDao(db);
          var accActive = accounts.findOrCreate("wear_sync_active_acc", "");
          var accOther = accounts.findOrCreate("wear_sync_other_acc", "");
          var dao = ctx.characters();
          var activeRole = dao.create(accActive.id(), 0, "WearActiveHero", 11);
          var deletedRole = dao.create(accActive.id(), 1, "WearDeletedHero", 11);
          var oldSameName = dao.create(accActive.id(), 2, "WearSameNameHero", 11);
          var otherRole = dao.create(accOther.id(), 0, "WearOtherHero", 11);
          require(dao.markDeleted("wear_sync_active_acc", "WearDeletedHero"), "mark WearDeletedHero deleted");
          require(dao.markDeleted("wear_sync_active_acc", "WearSameNameHero"), "mark old WearSameNameHero deleted");
          var newSameName = dao.create(accActive.id(), 3, "WearSameNameHero", 11);
          require(newSameName != null && newSameName.id() != oldSameName.id(), "recreated active same-name hero");

          Session session = new Session("wear-sync-test", null, Stage.GAME);
          session.account("wear_sync_active_acc");
          session.characterId((int) activeRole.id());
          require(WearSync.selected(ctx, session), "active owned character selected returns true");

          session.characterId((int) deletedRole.id());
          require(!WearSync.selected(ctx, session), "soft-deleted character selected returns false");

          session.characterId((int) otherRole.id());
          require(!WearSync.selected(ctx, session), "other account character selected returns false");

          session.characterId((int) oldSameName.id());
          require(!WearSync.selected(ctx, session), "soft-deleted same-name old character returns false");
          session.characterId((int) newSameName.id());
          require(WearSync.selected(ctx, session), "active same-name new character returns true");

          require(dao.findById(deletedRole.id()) != null
                  && dao.findByName("wear_sync_active_acc", "WearDeletedHero") != null,
              "CharacterDao.findById and findByName preserve soft-deleted lookup contract");
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
        }
      }
    }
  }


  private static void bootstrapMinimalContextTables(Database db) throws Exception {
    sql(db,
        "CREATE TABLE IF NOT EXISTS ClassInfo("
            + "row_id INTEGER PRIMARY KEY, ClassType TEXT, Id TEXT, DefaultStage TEXT)",
        "INSERT INTO ClassInfo(ClassType, Id, DefaultStage) VALUES ('11', 'WARRIOR', 'FixtureStage')",
        "CREATE TABLE IF NOT EXISTS StageInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, StageType TEXT,"
            + " DefaultSector TEXT, ClearExp INTEGER, ClearGold INTEGER)",
        "CREATE TABLE IF NOT EXISTS Quest("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, src_file TEXT)",
        "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)",
        "INSERT OR IGNORE INTO gameplay_setting(key, value) VALUES ('default_village', 'FixtureVillage')",
        "CREATE TABLE IF NOT EXISTS class_skill("
            + "class_code TEXT, skill_id TEXT, source TEXT, sort_idx INTEGER)");
  }

  private static GameContext openTestContext(ServerConfig config, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void testCharacterAppearanceServiceAndWire(Path dbPath, AppearanceCatalog catalog)
      throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedAppearanceDb(db, catalog);
      DyePointService.applyChanges(db, 1L, List.of(new AvatarDyes.Change(1, 1, Map.of(0, 1, 1, 2))));
      Phase3Gear.visibility(db, 1L, Map.of(1, Map.of(1, true, 4, false)));
      WearPreferences.setHidden(db, 1L, Map.of(0, true, 2, false));

      var service = new CharacterAppearanceService();
      var snap = service.snapshot(db, 1L);
      require("HeroOne".equals(snap.actorId()), "resolved actor name");
      require(snap.displayedParts().size() == 3, "avatar head, avatar upper, and look head");
      var head = snap.displayedParts().get(0);
      require(head.tab() == 1 && head.slot() == 1 && "HEAD".equals(head.equipPart()) && head.visible(),
          "head part visible");
      require(head.channelColors().size() == 2
          && Float.compare(head.channelColors().get(0).r(), 0.25f) == 0
          && Float.compare(head.channelColors().get(1).g(), 0.5f) == 0,
          "resolved RGBA dye channels");
      require(snap.wardrobeBonuses().skippedLookCount() == 1, "look item excluded from bonuses");
      require(Double.compare(snap.wardrobeBonuses().totalBonuses().get("ATK"), 10.0) == 0,
          "snapshot wardrobe bonus matches");

      // Snapshot immutability checks
      expectThrows(UnsupportedOperationException.class, () -> snap.displayedParts().clear(), "immutable parts");
      expectThrows(UnsupportedOperationException.class, () -> snap.hiddenEquipments().put(9, true), "immutable hidden");

      // Quick preset save -> mutate -> applyPreset -> restore
      var preset0 = service.savePreset(db, 1L, 0, "TownStyle");
      require(preset0.presetId() == 0 && "TownStyle".equals(preset0.name()), "preset saved");
      require(service.listPresets(db, 1L).size() == 1 && service.listPresets(db, 2L).isEmpty(),
          "character isolated presets");

      Phase3Gear.visibility(db, 1L, Map.of(1, Map.of(1, false, 4, true)));
      WearPreferences.setHidden(db, 1L, Map.of(0, false, 2, true));
      var mutated = service.snapshot(db, 1L);
      require(!mutated.displayedParts().get(0).visible() && mutated.displayedParts().get(1).visible(),
          "visibility mutated before preset switch");

      var restored = service.applyPreset(db, 1L, 0);
      require(restored.displayedParts().get(0).visible() && !restored.displayedParts().get(1).visible(),
          "preset restored avatar visibility");
      require(Boolean.TRUE.equals(restored.hiddenEquipments().get(0))
          && Boolean.FALSE.equals(restored.hiddenEquipments().get(2)),
          "preset restored hidden equipments");
      require(service.deletePreset(db, 1L, 0) && service.listPresets(db, 1L).isEmpty(), "preset deleted");
      expectThrows(IllegalArgumentException.class, () -> service.applyPreset(db, 1L, 0), "missing preset rejected");
      expectThrows(IllegalArgumentException.class, () -> service.savePreset(db, 1L, 8, "Bad"), "preset >= 8 rejected");
      expectThrows(IllegalArgumentException.class, () -> service.savePreset(db, 1L, 0, null), "null preset name rejected");

      // Town AOI / Other-player observer snapshot + AppearanceWireCheck byte-boundary verification
      var observer = service.observerSnapshot(db, 1L, "HeroOne");
      byte[] otherWire = RoleOtherPlayerNativeCodec.encode(minimalOtherPlayerMap(observer));
      var verifiedOther = AppearanceWireCheck.verifyOtherPlayerPacket(otherWire);
      require(((List<?>) verifiedOther.get("MinimumEquipRenderInfos")).size() == 3,
          "observer render infos round-trip byte-for-byte");

      // Trailing garbage byte must fail AppearanceWireCheck
      byte[] trailing = Arrays.copyOf(otherWire, otherWire.length + 1);
      expectThrows(RuntimeException.class, () -> AppearanceWireCheck.verifyOtherPlayerPacket(trailing),
          "trailing byte rejected");

      // Duplicate (Tab, Slot) in render infos must fail AppearanceWireCheck
      var dupMap = minimalOtherPlayerMap(observer);
      var dupList = new java.util.ArrayList<>(observer.toMinimumEquipRenderInfos());
      dupList.add(dupList.get(0));
      dupMap.put("MinimumEquipRenderInfos", dupList);
      byte[] dupWire = RoleOtherPlayerNativeCodec.encode(dupMap);
      expectThrows(AssertionError.class, () -> AppearanceWireCheck.verifyOtherPlayerPacket(dupWire),
          "duplicate render slot rejected");

      // Valid HiddenEquipments entries pass verifyOtherPlayerPacket
      var validHiddenMap = minimalOtherPlayerMap(observer);
      validHiddenMap.put("HiddenEquipments", List.of(Map.of("Key", 0, "Value", 1), Map.of("Key", 31, "Value", 0)));
      byte[] validHiddenWire = RoleOtherPlayerNativeCodec.encode(validHiddenMap);
      AppearanceWireCheck.verifyOtherPlayerPacket(validHiddenWire);

      // Out-of-bounds selector, invalid flag, or duplicate selector in HiddenEquipments must fail
      var negHiddenMap = minimalOtherPlayerMap(observer);
      negHiddenMap.put("HiddenEquipments", List.of(Map.of("Key", -1, "Value", 1)));
      byte[] negHiddenWire = RoleOtherPlayerNativeCodec.encode(negHiddenMap);
      expectThrows(AssertionError.class, () -> AppearanceWireCheck.verifyOtherPlayerPacket(negHiddenWire),
          "negative HiddenEquipments selector rejected");

      var highHiddenMap = minimalOtherPlayerMap(observer);
      highHiddenMap.put("HiddenEquipments", List.of(Map.of("Key", 32, "Value", 1)));
      byte[] highHiddenWire = RoleOtherPlayerNativeCodec.encode(highHiddenMap);
      expectThrows(AssertionError.class, () -> AppearanceWireCheck.verifyOtherPlayerPacket(highHiddenWire),
          "selector > 31 HiddenEquipments rejected");

      var badFlagHiddenMap = minimalOtherPlayerMap(observer);
      badFlagHiddenMap.put("HiddenEquipments", List.of(Map.of("Key", 0, "Value", 2)));
      byte[] badFlagHiddenWire = RoleOtherPlayerNativeCodec.encode(badFlagHiddenMap);
      expectThrows(AssertionError.class, () -> AppearanceWireCheck.verifyOtherPlayerPacket(badFlagHiddenWire),
          "non-boolean HiddenEquipments flag rejected");

      var dupHiddenMap = minimalOtherPlayerMap(observer);
      dupHiddenMap.put("HiddenEquipments", List.of(Map.of("Key", 3, "Value", 1), Map.of("Key", 3, "Value", 0)));
      byte[] dupHiddenWire = RoleOtherPlayerNativeCodec.encode(dupHiddenMap);
      expectThrows(AssertionError.class, () -> AppearanceWireCheck.verifyOtherPlayerPacket(dupHiddenWire),
          "duplicate HiddenEquipments selector rejected");
      // actorId contract: 2-arg & null override resolve game_character.name; non-null override wins
      var snapNullOverride = service.snapshot(db, 1L, null);
      require("HeroOne".equals(snapNullOverride.actorId()), "null actorIdOverride resolves name");
      var snapCustomActor = service.snapshot(db, 1L, "CustomActor");
      require("CustomActor".equals(snapCustomActor.actorId()), "explicit actorIdOverride wins");
      require(Boolean.TRUE.equals(snap.avatarVisibility().get(2).get(1)),
          "worn slot without p4_avatar_visibility row falls back to p3_worn.visible");

      // Unknown character must be rejected on both 2-arg and 3-arg snapshot
      expectThrows(IllegalArgumentException.class, () -> service.snapshot(db, 999L),
          "unknown character 2-arg snapshot rejected");
      expectThrows(IllegalArgumentException.class, () -> service.snapshot(db, 999L, "CustomActor"),
          "unknown character 3-arg snapshot rejected");

      // Soft-deleted character must be rejected
      sql(db, "INSERT INTO game_character VALUES(2,1,'DeletedHero',NULL)");
      require("DeletedHero".equals(service.snapshot(db, 2L).actorId()), "active character 2 snapshot");
      sql(db, "UPDATE game_character SET delete_at='2026-01-01T00:00:00Z' WHERE id=2");
      expectThrows(IllegalArgumentException.class, () -> service.snapshot(db, 2L),
          "soft-deleted character 2-arg snapshot rejected");
      expectThrows(IllegalArgumentException.class, () -> service.snapshot(db, 2L, "CustomActor"),
          "soft-deleted character 3-arg snapshot rejected");
      expectThrows(IllegalArgumentException.class, () -> service.observerSnapshot(db, 2L, "DeletedHero"),
          "soft-deleted character observerSnapshot rejected");

      // VisibleAvatar packet check (16326)
      byte[] visWire = RolePartialNativeCodec.encode(16326, minimalVisibleAvatarMap(db, 1L));
      AppearanceWireCheck.verifyVisibleAvatarPacket(visWire);
      byte[] visTrailing = Arrays.copyOf(visWire, visWire.length + 2);
      expectThrows(RuntimeException.class, () -> AppearanceWireCheck.verifyVisibleAvatarPacket(visTrailing),
          "visible avatar trailing bytes rejected");

      // Duplicate tab in VisibleAvatar must fail AppearanceWireCheck
      var dupTabMap = minimalVisibleAvatarMap(db, 1L);
      dupTabMap.put(
          "VisibleAvatar",
          List.of(
              Map.of("Key", 1, "Value", List.of(Map.of("Key", 1, "Value", 1))),
              Map.of("Key", 1, "Value", List.of(Map.of("Key", 4, "Value", 0)))));
      byte[] dupTabWire = RolePartialNativeCodec.encode(16326, dupTabMap);
      expectThrows(AssertionError.class, () -> AppearanceWireCheck.verifyVisibleAvatarPacket(dupTabWire),
          "duplicate VisibleAvatar tab rejected");
    }
  }

  private static void testPresetPersistenceAndAtomicRestore(Path work, AppearanceCatalog catalog)
      throws Exception {
    Path dbPath = work.resolve("preset-persist.db");

    // 1. Seed DB without p5_appearance_preset and verify read-only snapshot safety before table exists
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedAppearanceDb(db, catalog);
      sql(db,
          "INSERT INTO game_character VALUES(2,1,'DeletedHero','2026-01-01T00:00:00Z')",
          "INSERT INTO ItemInfo VALUES(4,'PetBuddy','RARE','false','PET','PET_01','','','')",
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_row_id,item_id,tab,equipped)"
              + " VALUES(504,1,0,-1,504,4,'PetBuddy',4,1)",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES(1,3,0,504,0)");
    }
    try (var roDb = Database.readOnlySnapshot(dbPath, SoloBalance.VANILLA)) {
      var roService = new CharacterAppearanceService();
      require(roService.listPresets(roDb, 1L).isEmpty(), "read-only snapshot before table creation returns empty");
    }

    // 2. Argument validation, default empty-preference preset save, mutation, and cross-instance restore
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      var service1 = new CharacterAppearanceService();
      expectThrows(IllegalArgumentException.class, () -> service1.savePreset(db, 1L, 0, null),
          "null preset name throws IllegalArgumentException");
      expectThrows(IllegalArgumentException.class, () -> service1.savePreset(db, 1L, 0, "   "),
          "blank preset name throws IllegalArgumentException");
      expectThrows(IllegalArgumentException.class,
          () -> service1.savePreset(db, 1L, 0, "a".repeat(33)),
          "overlong preset name throws IllegalArgumentException");
      expectThrows(IllegalArgumentException.class, () -> service1.savePreset(db, 2L, 0, "Ghost"),
          "soft-deleted character rejected on savePreset");
      try (var conn = db.open();
          var ps =
              conn.prepareStatement(
                  "SELECT 1 FROM sqlite_master WHERE type='table' AND name='p5_appearance_preset'");
          var rows = ps.executeQuery()) {
        require(!rows.next(),
            "soft-deleted character savePreset must not create p5_appearance_preset table");
      }
      require(service1.listPresets(db, 2L).isEmpty(),
          "soft-deleted character has no persisted presets after rejected savePreset");
      expectThrows(IllegalArgumentException.class, () -> service1.applyPreset(db, 2L, 0),
          "soft-deleted character rejected on applyPreset");

      // Save preset 0 in default no-hidden state
      var defaultSnap = service1.snapshot(db, 1L);
      require(defaultSnap.hiddenEquipments().isEmpty(), "default hidden equipments empty");
      var saved = service1.savePreset(db, 1L, 0, " DefaultClean ");
      require("DefaultClean".equals(saved.name()), "preset name trimmed");
      require(saved.capturedParts().equals(defaultSnap.displayedParts()),
          "savePreset capturedParts matches snapshot displayedParts");
      require(saved.avatarVisibility().equals(defaultSnap.avatarVisibility()),
          "savePreset avatarVisibility matches snapshot");
      require(saved.hiddenEquipments().equals(defaultSnap.hiddenEquipments()),
          "savePreset hiddenEquipments matches snapshot");

      // Mutate avatar visibility and hidden equipment
      Phase3Gear.visibility(db, 1L, Map.of(1, Map.of(1, false, 4, false), 2, Map.of(1, false)));
      WearPreferences.setHidden(db, 1L, Map.of(0, true, 3, true));
      var dirty = service1.snapshot(db, 1L);
      require(!dirty.displayedParts().get(0).visible() && Boolean.TRUE.equals(dirty.hiddenEquipments().get(0)),
          "dirty state applied before cross-instance restore");

      // Destroy service1, recreate service2, list & apply preset 0
      var service2 = new CharacterAppearanceService();
      var listed = service2.listPresets(db, 1L);
      require(listed.size() == 1 && listed.get(0).presetId() == 0
          && "DefaultClean".equals(listed.get(0).name())
          && listed.get(0).avatarVisibility().equals(saved.avatarVisibility())
          && listed.get(0).hiddenEquipments().equals(saved.hiddenEquipments())
          && listed.get(0).capturedParts().isEmpty(),
          "cross-instance listPresets reads from SQLite matching saved preset with empty capturedParts");

      var restored = service2.applyPreset(db, 1L, 0);
      require(restored.hiddenEquipments().isEmpty(), "empty hiddenEquipments fully restored");
      require(restored.avatarVisibility().equals(defaultSnap.avatarVisibility()),
          "avatarVisibility matches saved default");
      for (var part : restored.displayedParts()) {
        if (part.tab() == 1 || part.tab() == 2) {
          require(part.visible(), "avatar/look slot restored visible tab=" + part.tab() + " slot=" + part.slot());
        } else if (part.tab() == 3) {
          require(!part.visible(), "pet slot visibility untouched");
        }
      }

      // Also verify an explicit empty-spec preset clears p4_avatar_visibility and resets p3_worn.visible (tab 1,2 only)
      sql(db,
          "INSERT INTO p5_appearance_preset(character_id,preset_id,name,avatar_visibility_spec,hidden_equipments_spec)"
              + " VALUES(1,1,'PureEmpty','','')");
      Phase3Gear.visibility(db, 1L, Map.of(1, Map.of(1, false)));
      WearPreferences.setHidden(db, 1L, Map.of(0, true));
      var restoredEmpty = service2.applyPreset(db, 1L, 1);
      require(restoredEmpty.hiddenEquipments().isEmpty(), "pure empty preset clears hiddenEquipments");
      for (var part : restoredEmpty.displayedParts()) {
        if (part.tab() == 1 || part.tab() == 2) {
          require(part.visible(), "pure empty preset resets avatar/look p3_worn.visible to true");
        } else if (part.tab() == 3) {
          require(!part.visible(), "pure empty preset leaves pet slot untouched");
        }
      }
    }

    // 3. Read-only snapshot safety after presets exist
    try (var roDb = Database.readOnlySnapshot(dbPath, SoloBalance.VANILLA)) {
      var roService = new CharacterAppearanceService();
      var roList = roService.listPresets(roDb, 1L);
      require(roList.size() == 2 && roList.get(0).presetId() == 0 && roList.get(1).presetId() == 1,
          "read-only snapshot reads persisted presets without DDL error");
    }

    // 4. Deletion consistency and clearPresets
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      var service3 = new CharacterAppearanceService();
      require(service3.deletePreset(db, 1L, 0), "deletePreset removes preset 0");
      require(!service3.deletePreset(db, 1L, 0), "second deletePreset returns false");
      expectThrows(IllegalArgumentException.class, () -> service3.applyPreset(db, 1L, 0),
          "deleted preset cannot be applied");
      require(service3.listPresets(db, 1L).size() == 1, "preset 1 still remains");
      service3.clearPresets(db, 1L);
      require(service3.listPresets(db, 1L).isEmpty(), "clearPresets removes all character presets");
    }
  }

  private static Map<String, Object> minimalOtherPlayerMap(
      CharacterAppearanceService.ObserverSnapshot observer) {
    var player = new LinkedHashMap<String, Object>();
    player.put("Serial", 1001L);
    player.put("ActorId", observer.actorId());
    player.put("Position", Map.of("X", 0f, "Y", 0f, "Z", 0f));
    player.put("Direction", Map.of("X", 0f, "Z", 1f));
    player.put("ObjectType", 1L);
    player.put("Level", 10L);
    player.put("MaxHp", 1000L);
    player.put("MaxMp", 500L);
    player.put("ClassType", "WARRIOR");
    player.put("OidPlayer", 1L);
    player.put("PetSerials", List.of());
    player.put("VehicleHash", 0L);
    player.put("VehicleSerial", 0L);
    player.put("CustomizingData", Map.of("CustomizingPartDatas", List.of(), "SelectedSkinColorIndex", 0L));
    player.put("SelectedTitleIds", List.of());
    player.put("IsOvercome", 0L);
    player.put("TransformNpcHash", 0L);
    var root = new LinkedHashMap<String, Object>();
    root.put("Player", player);
    root.put("Status", List.of());
    root.put("MinimumEquipRenderInfos", observer.toMinimumEquipRenderInfos());
    root.put("BenefitType", 0L);
    root.put("IsMembership", 0L);
    root.put("DisableWeaponInVillage", 0L);
    root.put("HiddenEquipments", List.of());
    root.put("SubAvatarSlots", List.of());
    root.put("NameDecoboard", 0L);
    root.put("SpeechBubble", 0L);
    root.put("AvatarSetVisualEffectInfos", List.of());
    root.put("VipStep", 0L);
    root.put("GraduateMentorName", "");
    return root;
  }

  private static Map<String, Object> minimalVisibleAvatarMap(Database db, long cid) {
    var root = new LinkedHashMap<String, Object>();
    root.put("AccountId", "acc1");
    root.put("PlayerId", "HeroOne");
    root.put("TitleSubGroupRewardStatus", List.of());
    root.put("TitleSubGroupStepReward", List.of());
    root.put("TitleSubGroupStepRewardEventOption", List.of());
    root.put("Tutorials", List.of());
    root.put("SecondCharacterXpBonusLimitLevel", 0L);
    root.put("EnableSecondCharacterXpBonus", 0L);
    root.put("CustomizingData", Map.of("CustomizingPartDatas", List.of(), "SelectedSkinColorIndex", 0L));
    root.put("SubAvatarSlots", List.of());
    root.put("StageLimits", List.of());
    root.put("VolatileEventInfo", Map.of("OnTimeEventIds", List.of(), "EffectiveEventIds", List.of()));
    root.put("MarketAccountUsage", 0L);
    root.put("MarketCharacterUsage", 0L);
    root.put("CashExchangeAccountUsage", 0L);
    root.put("CashExchangeCharacterUsage", 0L);
    root.put("MailAccountUsage", 0L);
    root.put("MailCharacterUsage", 0L);
    root.put("RecoveredFatigues", List.of());
    root.put("GoldTradeAccountUsage", 0L);
    root.put("GoldTradeCharacterUsage", 0L);
    root.put("PersonalTradeUsage", 0L);
    root.put("VisibleAvatar", WearPreferences.avatar(db, cid));
    root.put("DailyItemUseCounts", List.of());
    root.put("PlayerBankItemLockInfos", List.of());
    root.put("AvatarBankItemLockInfos", List.of());
    root.put("StashItemLockInfos", List.of());
    root.put("ItemLockCount", 0L);
    root.put("IsExistOldSkills", 0L);
    return root;
  }

  private static void seedWardrobeSchema(Database db) throws Exception {
    sql(db,
        "CREATE TABLE EquipmentSetInfo(row_id INTEGER PRIMARY KEY,Id TEXT,EquipParts TEXT,src_file TEXT)",
        "CREATE TABLE EquipEffectInfo(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,MinEquipedCount INTEGER)",
        "CREATE TABLE IncreaseStatus(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,Id TEXT,IncreaseType TEXT,Value REAL)",
        "INSERT INTO EquipmentSetInfo VALUES(1,'SET_A','HEAD|EVENT|UPPER','Item/EquipmentSetAvatarInfo_CN.xml')",
        "INSERT INTO EquipEffectInfo VALUES(10,'EquipmentSetInfo','1',2),(11,'EquipmentSetInfo','1',3)",
        "INSERT INTO IncreaseStatus VALUES(100,'EquipEffectInfo','10','ATK','ADD',20.0),"
            + "(101,'EquipEffectInfo','10','ATK','MULTIPLY',99.0),"
            + "(102,'EquipEffectInfo','11','ATK','ADD',50.0)");
  }

  private static void seedAppearanceDb(Database db, AppearanceCatalog catalog) throws Exception {
    seedWardrobeSchema(db);
    sql(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER,name TEXT,delete_at TEXT)",
        "CREATE TABLE account_dye_point(account_id INTEGER PRIMARY KEY,points INTEGER)",
        "CREATE TABLE AvatarDyePaletteInfo(IsNormal TEXT,PaletteColorTable TEXT,RequiredDyePoint INTEGER)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Grade TEXT,Dyeable TEXT,"
            + "EquipInfo_EquipPart TEXT,EquipInfo_PetInfoId TEXT,EquipInfo_EquipmentSetInfoId TEXT,"
            + "EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,slot_key INTEGER,"
            + "slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER DEFAULT 0,item_row_id INTEGER,"
            + "item_id TEXT,tab INTEGER,equipped INTEGER,grade TEXT DEFAULT 'RARE',durability REAL DEFAULT 100.0,"
            + "enhance_level INTEGER DEFAULT 0)",
        "CREATE TABLE track2_mail(id INTEGER PRIMARY KEY)",
        "CREATE TABLE game_guild(id INTEGER PRIMARY KEY,novice INTEGER,level INTEGER)",
        "CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER)",
        "CREATE TABLE character_fatigue(character_id INTEGER,business_day TEXT,base_spent INTEGER,membership_spent INTEGER)",
        "INSERT INTO game_character VALUES(1,1,'HeroOne',NULL)",
        "INSERT INTO account_dye_point VALUES(1,25)",
        "INSERT INTO AvatarDyePaletteInfo VALUES('true','1',7),('true','2',11)",
        "INSERT INTO ItemInfo VALUES(1,'AvHead','RARE','true','HEAD','','','ATK','10'),"
            + "(2,'AvUpper','RARE','false','UPPER','','','',''),"
            + "(3,'LookHead','RARE','true','HEAD','','','ATK','500')",
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_row_id,item_id,tab,equipped)"
            + " VALUES(501,1,0,-1,501,1,'AvHead',4,1),(502,1,0,-1,502,2,'AvUpper',4,1),(503,1,0,-1,503,3,'LookHead',4,1)");
    try (var conn = db.open()) {
      GearRevisionSchema.schema(conn);
      WearPreferences.schema(conn);
      SoloGuildProgress.schema(conn);
    }
    SoloGuildProgress.configure(db, catalog);
    sql(db,
        "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES(1,1,1,501,1),(1,1,4,502,1),(1,2,1,503,1)");
  }

  private static Path writeValidXmlCatalog(Path root) throws Exception {
    Path itemDir = root.resolve("Common/Database/Item");
    Files.createDirectories(itemDir);
    Files.writeString(itemDir.resolve("AvatarDyeColorInfo.xml"), """
        <Root><AvatarDyeColorInfo>
          <ColorInfoList>
            <item><key value="0"/><value value="(1.0, 1.0, 1.0, 1.0)"/></item>
            <item><key value="1"/><value value="(0.25, 0.75, 0.5, 1.0)"/></item>
            <item><key value="2"/><value value="(0.1, 0.5, 0.9, 1.0)"/></item>
          </ColorInfoList>
          <LimitedEquipPartList><item value="FOOTPRINT"/></LimitedEquipPartList>
          <LimitedGradeList><item value="BANNED_GRADE"/></LimitedGradeList>
          <LimitedItemList><item value="BannedHat"/></LimitedItemList>
        </AvatarDyeColorInfo></Root>
        """);
    Files.writeString(root.resolve("Common/Database/GuildInfo.xml"), """
        <Root><GuildInfo>
          <MaxLevel value="2"/>
          <XpTable><item value="0"/><item value="100"/></XpTable>
          <ConnectionGainGuildXp value="10"/>
          <SpentFatigueGainGuildXp value="2"/>
          <SpGainPerLevelUp value="1"/>
          <Skills><item><Id value="GUILD_PASSIVE_01"/></item></Skills>
        </GuildInfo></Root>
        """);
    return root;
  }

  private static Path writeMinimalXmlWithoutLimits(Path root) throws Exception {
    Path itemDir = root.resolve("Common/Database/Item");
    Files.createDirectories(itemDir);
    Files.writeString(itemDir.resolve("AvatarDyeColorInfo.xml"), """
        <Root><AvatarDyeColorInfo>
          <ColorInfoList><item><key value="0"/><value value="(1.0,1.0,1.0,1.0)"/></item></ColorInfoList>
        </AvatarDyeColorInfo></Root>
        """);
    Files.writeString(root.resolve("Common/Database/GuildInfo.xml"), """
        <Root><GuildInfo>
          <MaxLevel value="1"/><XpTable><item value="0"/></XpTable>
          <ConnectionGainGuildXp value="5"/><SpentFatigueGainGuildXp value="1"/>
          <SpGainPerLevelUp value="1"/><Skills><item><Id value="G1"/></item></Skills>
        </GuildInfo></Root>
        """);
    return root;
  }

  private static Path writeBadRgbaXml(Path root) throws Exception {
    Path itemDir = root.resolve("Common/Database/Item");
    Files.createDirectories(itemDir);
    Files.writeString(itemDir.resolve("AvatarDyeColorInfo.xml"), """
        <Root><AvatarDyeColorInfo>
          <ColorInfoList><item><key value="0"/><value value="X"/></item></ColorInfoList>
        </AvatarDyeColorInfo></Root>
        """);
    Files.writeString(root.resolve("Common/Database/GuildInfo.xml"), """
        <Root><GuildInfo>
          <MaxLevel value="1"/><XpTable><item value="0"/></XpTable>
          <ConnectionGainGuildXp value="5"/><SpentFatigueGainGuildXp value="1"/>
          <SpGainPerLevelUp value="1"/><Skills><item><Id value="G1"/></item></Skills>
        </GuildInfo></Root>
        """);
    return root;
  }

  private static void sql(Database db, String... statements) throws Exception {
    try (var conn = db.open(); var st = conn.createStatement()) {
      for (String s : statements) {
        st.execute(s);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectThrows(
      Class<? extends Throwable> expected, ThrowingRunnable action, String label) {
    checks++;
    try {
      action.run();
    } catch (Throwable caught) {
      if (expected.isInstance(caught)) {
        return;
      }
      throw new AssertionError("FAIL " + label + ": unexpected " + caught, caught);
    }
    throw new AssertionError("FAIL " + label + ": expected " + expected.getSimpleName());
  }

  private static void expectThrowsMessage(
      Class<? extends Throwable> expected, String expectedMessage, ThrowingRunnable action, String label) {
    checks++;
    try {
      action.run();
    } catch (Throwable caught) {
      if (expected.isInstance(caught) && expectedMessage.equals(caught.getMessage())) {
        return;
      }
      throw new AssertionError(
          "FAIL " + label + ": expected " + expected.getSimpleName() + "(" + expectedMessage + "), got " + caught,
          caught);
    }
    throw new AssertionError(
        "FAIL " + label + ": expected " + expected.getSimpleName() + "(" + expectedMessage + ")");
  }

  private static void require(boolean ok, String label) {
    checks++;
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    }
  }
}
