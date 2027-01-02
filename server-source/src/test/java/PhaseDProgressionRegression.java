/* 【模块职责】回归验证 Phase D1 附魔、符文强化、制作、礼包、任务扩展奖励与战令/等级真实发奖。
 * 【上游入口与下游输出】使用临时 SQLite 库独立运行，覆盖原子提交、回滚、编解码往返及防重领。
 * 【线程模型与不变量】测试绝不触碰真实存档 ser/data/jfzr.db；每个用例结束清理临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增 D1 规则时在此补充正反例断言并复跑隔离构建。
 */

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.economy.CraftingService;
import org.jfzr.economy.DisassembleService;
import org.jfzr.economy.EnchantService;
import org.jfzr.economy.RepairAndOptionService;
import org.jfzr.economy.SalvageFormulas;
import org.jfzr.economy.zenith.ReforgeCatalystJournal;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.ProgressionRewardGrantor;
import org.jfzr.game.EnhanceSync;
import org.jfzr.protocol.NativeItemCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class PhaseDProgressionRegression {
  static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  static void exec(Database db, String sql) throws Exception {
    try (Connection connection = db.open(); Statement st = connection.createStatement()) {
      st.execute(sql);
    }
  }

  static long queryLong(Database db, String sql) throws Exception {
    try (Connection connection = db.open();
        Statement st = connection.createStatement();
        var rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  static void seedBaseSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, class_id INT, level INT, gold INT)");
    exec(db, "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INT)");
    exec(db, "CREATE TABLE character_inventory_expansion(character_id INT, paid_expand_level INT)");
    exec(db, "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
    exec(db, "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL, EquipInfo_EquipPart TEXT, ItemLevel TEXT, UsableInfo_UseEffect TEXT, EquipInfo_InitialEnhanceLevel TEXT, EnhanceInfo_InitialEnhanceLevel TEXT, EnhanceInfo_Enable TEXT)");
    exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, enhance_level INT DEFAULT 0, option_choice TEXT, UNIQUE(character_id, tab, slot_index))");
    exec(db, "CREATE TABLE solo_enhance_blessing(instance_id INT PRIMARY KEY, character_id INT, misses INT)");
    exec(db, "CREATE TABLE gameplay_setting(key TEXT, value TEXT)");
    exec(db, "CREATE TABLE consumable_item_definition(item_id TEXT PRIMARY KEY, definition_xml TEXT)");
    exec(db, "CREATE TABLE consumable_package_definition(package_id TEXT PRIMARY KEY, definition_xml TEXT)");
    exec(db, "CREATE TABLE character_item_cooldown(character_id INT, category TEXT, expires_ms INT)");
    exec(db, "CREATE TABLE character_item_use_event(event_id TEXT, character_id INT, item_id TEXT, inventory_id INT, effect TEXT, result_detail TEXT)");
    exec(db, "INSERT INTO game_character VALUES(1,1,40,50000)");
    exec(db, "INSERT INTO ClassInfo VALUES(1,'WARRIOR',1)");
    exec(db, "INSERT INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml')");
    exec(db, "INSERT INTO gameplay_setting VALUES('consumable.max_package_open','10')");
    exec(db, "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')");
  }

  static void seedItemsAndInventory(Database db) throws Exception {
    exec(db, "CREATE TABLE IF NOT EXISTS EnchantInfo(row_id INTEGER PRIMARY KEY, Id TEXT, AvailableEquipPartInfos TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS IncreaseStatus(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, IncreaseType TEXT, Value TEXT)");
    exec(db, "INSERT INTO EnchantInfo VALUES(1,'Enchant_Attack_Rare','MAIN_WEAPON'),(2,'Enchant_Critical_High','MAIN_WEAPON'),(3,'Avatar_Enchant_01','HEAD')");
    exec(db, "INSERT INTO IncreaseStatus VALUES(1,'EnchantInfo','1','0','AttackPower','ADD','120.0'),(2,'EnchantInfo','2','0','CriticalRating','ADD','45.0'),(3,'EnchantInfo','3','0','AttackPower','ADD','50.0')");
    exec(db, "INSERT INTO ItemInfo VALUES"
        + "(1,'Sword_Test','EQUIPMENT_TAB',1,0,'RARE',100.0,'MAIN_WEAPON','40','','0','0','true'),"
        + "(2,'Enchant_Attack_Rare','CONSUME_TAB',10,0,'RARE',0.0,'','40','ENCHANT','0','0',''),"
        + "(3,'Enchant_Critical_High','CONSUME_TAB',10,0,'HIGH',0.0,'','40','ENCHANT','0','0',''),"
        + "(4,'Avatar_Enchant_01','CONSUME_TAB',10,0,'HIGH',0.0,'','40','ENCHANT_AVATAR','0','0',''),"
        + "(5,'Event_Bind_EnhanceStone','CONSUME_TAB',99,0,'MIDDLE',0.0,'','18','','0','0',''),"
        + "(6,'Event_Bind_GoldRune','CONSUME_TAB',99,0,'LEGENDARY',0.0,'','49','','0','0',''),"
        + "(7,'Event_Bind_ProtectScroll','CONSUME_TAB',99,0,'RARE',0.0,'','40','','0','0',''),"
        + "(8,'Material_Ore','MATERIAL_TAB',99,0,'LOW',0.0,'','10','','0','0',''),"
        + "(9,'Sword_NoEnhance','EQUIPMENT_TAB',1,0,'RARE',100.0,'MAIN_WEAPON','40','','0','0','false'),"
        + "(10,'Cheap_Potion','CONSUME_TAB',99,0,'LOW',0.0,'','1','','0','0',''),"
        + "(12,'Cash_Enhance_DestroyShiled_Rune','CONSUME_TAB',99,0,'RARE',0.0,'','40','','0','0',''),"
        + "(13,'GoldRune','CONSUME_TAB',99,0,'LEGENDARY',0.0,'','49','','0','0',''),"
        + "(14,'WhiteRune','CONSUME_TAB',99,0,'LOW',0.0,'','49','','0','0','')");
    exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) VALUES"
        + "(10,1,0,0,5001,0,'Sword_Test',1,'RARE',100.0,1,0,0,11),"
        + "(11,1,1,1,5002,0,'Enchant_Attack_Rare',2,'RARE',0.0,2,0,1,0),"
        + "(12,1,2,2,5003,0,'Enchant_Critical_High',3,'HIGH',0.0,1,0,1,0),"
        + "(13,1,3,3,5004,0,'Avatar_Enchant_01',4,'HIGH',0.0,1,0,1,0),"
        + "(14,1,4,4,5005,0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,20,0,1,0),"
        + "(15,1,5,5,5006,0,'Event_Bind_GoldRune',6,'LEGENDARY',0.0,2,0,1,0),"
        + "(16,1,6,6,5007,0,'Event_Bind_ProtectScroll',7,'RARE',0.0,1,0,1,0),"
        + "(17,1,0,0,5008,0,'Material_Ore',8,'LOW',0.0,5,0,3,0),"
        + "(18,1,1,1,5009,0,'Sword_NoEnhance',9,'RARE',100.0,1,0,0,0),"
        + "(19,1,7,7,5010,0,'Cheap_Potion',10,'LOW',0.0,5,0,1,0)");
  }

  private static void testEnchantAndCodec(Database db) throws Exception {
    EnchantService.installDefaultDatabase(db);
    EnchantService svc = new EnchantService(db);
    boolean rejected = false;
    try {
      svc.applyEnchant(1, 10, 13, 0, new Random(7));
    } catch (IllegalArgumentException expected) {
      rejected = true;
    }
    check(rejected && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=13") == 1,
        "incompatible avatar scroll must be rejected without consuming");
    var applied = svc.applyEnchant(1, 10, 11, 0, new Random(42));
    check(applied.remainingScrolls() == 1 && applied.entry().statValue() > 0f, "apply enchant");
    var emptyWire = NativeItemCodec.basic(1234, 9999L, 1, "RARE", 100f, 100f, Map.of(), 0L, 0L);
    var emptyDecoded = NativeItemCodec.decode(NativeItemCodec.encode(emptyWire));
    check(((List<?>) emptyDecoded.values().get("Enchants")).isEmpty(), "empty enchants preserved");
    var liveWire = NativeItemCodec.basic(1234, 5001L, 1, "RARE", 100f, 100f, Map.of("Atk", 10f), 0L, 0L);
    byte[] bytes = NativeItemCodec.encode(liveWire);
    var decoded = NativeItemCodec.decode(bytes);
    List<?> enchants = (List<?>) decoded.values().get("Enchants");
    check(enchants.size() == 1, "live persisted enchant encoded and decoded");
    try (Connection connection = db.open()) {
      EnchantService.bindMarketProductEnchants(connection, -77L, 10L);
    }
    check("Enchant_Attack_Rare".equals(EnchantService.loadMarketEnchantIds(-77L).get(0)),
        "market enchant live lookup");
    exec(db, "UPDATE character_item_enchants SET market_product_id=0 WHERE inventory_id=10");
    var replaced = svc.replaceEnchant(1, 10, 12, 0, new Random(9));
    check("Enchant_Attack_Rare".equals(replaced.replacedEnchantId()) && replaced.remainingScrolls() == 0,
        "replace enchant");
    check(svc.removeEnchant(1, 10, 0) && svc.queryEnchants(1, 10).isEmpty(), "remove enchant");
    EnchantService.clearDefaultDatabase();
    System.out.println("PASS enchant apply/replace/remove + NativeItemCodec round-trip + market lookup");
  }

  private static void assertRuneEnhanceRejected(
      Database db, int tab, int slot, int stoneSlot, String stoneId,
      long targetInvId, long stoneInvId, String reason) throws Exception {
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
    long enhBefore = queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=" + targetInvId);
    long stoneBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=" + stoneInvId);
    long runeBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=15");
    boolean rejected = false;
    try {
      EnhanceSync.applyWithRunes(db, 1, tab, slot, stoneSlot, stoneId,
          Map.of(5, 1), false, new FixedRng(0), List.of());
    } catch (IllegalArgumentException expected) {
      rejected = true;
    }
    check(rejected
        && queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore
        && queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=" + targetInvId) == enhBefore
        && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=" + stoneInvId) == stoneBefore
        && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=15") == runeBefore,
        reason);
  }

  private static void testEnhanceRunes(Database db) throws Exception {
    RuneUpgradeWritingRegression.check(db);
    assertRuneEnhanceRejected(db, 0, 0, 7, "Cheap_Potion", 10, 19,
        "non-Event_Bind_EnhanceStone material must be rejected atomically");
    assertRuneEnhanceRejected(db, 1, 3, 4, "Event_Bind_EnhanceStone", 13, 14,
        "single-stack non-equipment target must be rejected atomically");
    assertRuneEnhanceRejected(db, 0, 1, 4, "Event_Bind_EnhanceStone", 18, 14,
        "equipment with EnhanceInfo_Enable=false must be rejected atomically");
    boolean fakeProtectRejected = false;
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
    try {
      EnhanceSync.applyWithRunes(db, 1, 0, 0, 4, "Event_Bind_EnhanceStone", Map.of(), true,
          new Random(1), List.of());
    } catch (IllegalArgumentException expected) {
      fakeProtectRejected = true;
    }
    check(fakeProtectRejected && queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore,
        "protect flag without scroll must reject atomically");
    var protectedFail = EnhanceSync.applyWithRunes(
        db, 1, 0, 0, 4, "Event_Bind_EnhanceStone", Map.of(6, 1), true, new FixedRng(9999), List.of());
    check(!protectedFail.attempt().improved() && protectedFail.protectedApplied()
        && !protectedFail.downgraded() && protectedFail.attempt().level() == 11
        && protectedFail.attempt().forecast() != null,
        "protection scroll must prevent downgrade on +11 failure and emit PRD forecast");
    String protectedNotice = EnhanceSync.failureNotice(protectedFail.attempt(), protectedFail.downgraded());
    check(protectedNotice.contains("装备和原等级保留") && protectedNotice.contains("匠神充能"),
        "protected failure must report kept level and pity charge");
    RuneUpgradeWritingRegression.checkLedgerRollback(db);
    var runeRes = EnhanceSync.applyWithRunes(
        db, 1, 0, 0, 4, "Event_Bind_EnhanceStone", Map.of(5, 1), false, new FixedRng(0), List.of());
    check(runeRes.bonusBps() == 2500 && runeRes.attempt().improved() && runeRes.attempt().level() == 12,
        "gold rune adds +2500 bps and upgrades +11->+12");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=15") == 1, "gold rune consumed");
    var unprotFail = EnhanceSync.applyWithRunes(
        db, 1, 0, 0, 4, "Event_Bind_EnhanceStone", Map.of(5, 1), false, new FixedRng(9999), List.of());
    check(!unprotFail.downgraded() && unprotFail.attempt().level() == 12
        && unprotFail.attempt().losses() == 1 && unprotFail.attempt().forecast() != null,
        "solo unprotected +12 rune failure must match bare enhance (no downgrade, accumulate pity)");
    check(queryLong(db, "SELECT misses FROM solo_enhance_blessing WHERE instance_id=10") == 1
        && queryLong(db, "SELECT misses FROM economy_enhance_pity WHERE instance_id=10 AND level=12") == 1,
        "solo unprotected rune failure must advance both pity tables to (level=12, misses=1)");
    String notice = EnhanceSync.failureNotice(unprotFail.attempt(), unprotFail.downgraded());
    long savedLevel = queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id="
        + unprotFail.attempt().item());
    check(savedLevel == 12 && unprotFail.consumedRunes().size() == 1
        && notice.contains("装备和原等级保留") && notice.contains("匠神充能"),
        "solo failed golden-rune attempt must keep level and report pity charge");
    testEnhanceWhitelistClassification();
    testEnhanceTabAndSlotSafety(db);
    testRuneCapAndProtectLimit(db);
    System.out.println("PASS enhance protection scroll, gold rune bonus, downgrade prevention, atomic reject");
  }

  private static void testEnhanceWhitelistClassification() {
    check(EnhanceSync.isProtectionItem("Cash_Enhance_DestroyShiled_Rune"),
        "official destroy-shield fuse with original spelling must be recognized");
    check(EnhanceSync.runeBonusBps("Cash_Enhance_DestroyShiled_Rune") == 0,
        "official destroy-shield fuse must not grant rune probability bonus");
    check(!EnhanceSync.isProtectionItem("Item_Avatar_Shield"),
        "avatar shield must not be classified as protection item");
    check(!EnhanceSync.isProtectionItem("Reidentify_Lock_Protect_Stone"),
        "reidentify lock stone must not be classified as protection item");
    check(EnhanceSync.runeBonusBps("Event_WhiteRune_GiftBox") == 0,
        "gift box containing rune substring must not grant rune bonus");
    check(EnhanceSync.runeBonusBps(null) == 0 && !EnhanceSync.isProtectionItem(null),
        "null item id must safely return no bonus and no protection");
    expectIllegalArg(() -> org.jfzr.balance.EnhanceService.validateEnhanceablePart("MAIN_WEAPON", " false ", 0),
        "trimmed false EnhanceInfo_Enable must be rejected");
    expectIllegalArg(() -> org.jfzr.balance.EnhanceService.validateEnhanceablePart("MAIN_WEAPON", " 0 ", 0),
        "trimmed 0 EnhanceInfo_Enable must be rejected");
    org.jfzr.balance.EnhanceService.validateEnhanceablePart("MAIN_WEAPON", null, 0);
    org.jfzr.balance.EnhanceService.validateEnhanceablePart("MAIN_WEAPON", "", 0);
    org.jfzr.balance.EnhanceService.validateEnhanceablePart("MAIN_WEAPON", "   ", 0);
  }

  private static void expectIllegalArg(Runnable action, String message) {
    boolean rejected = false;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      rejected = true;
    }
    check(rejected, message);
  }

  private static void testEnhanceTabAndSlotSafety(Database db) throws Exception {
    exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) VALUES"
        + "(118,1,7,7,5021,0,'Event_Bind_GoldRune',6,'LEGENDARY',0.0,3,0,3,0),"
        + "(119,1,8,8,5022,0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,5,0,3,0),"
        + "(120,1,9,9,5023,0,'Cash_Enhance_DestroyShiled_Rune',12,'RARE',0.0,2,0,1,0),"
        + "(121,1,9,9,5024,0,'Material_Ore',8,'LOW',0.0,4,0,3,0),"
        + "(122,1,10,10,5025,0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,5,0,4,0),"
        + "(123,1,11,11,5026,0,'Event_Bind_GoldRune',6,'LEGENDARY',0.0,2,0,4,0)");

    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
    long stonesBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14");
    expectIllegalArg(() -> applyUnchecked(db, 4, "Event_Bind_EnhanceStone", Map.of(11, 1), false),
        "rune lookup must not match items outside consume/material tabs");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=123") == 2,
        "quest-tab rune decoy must remain untouched");
    var materialTabRune = EnhanceSync.applyWithRunes(
        db, 1, 0, 0, 4, "Event_Bind_EnhanceStone", Map.of(7, 1), false, new FixedRng(9999), List.of());
    check(!materialTabRune.attempt().improved() && materialTabRune.bonusBps() == 2500
        && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=118") == 2,
        "rune in MATERIAL_TAB (tab=3) must be found and consumed");
    stonesBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14");
    expectIllegalArg(() -> applyUnchecked(db, 10, "Event_Bind_EnhanceStone", Map.of(), false),
        "stone lookup must not match items outside consume/material tabs");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=122") == 5,
        "quest-tab stone decoy must remain untouched");
    var materialTabStone = EnhanceSync.applyWithRunes(
        db, 1, 0, 0, 8, "Event_Bind_EnhanceStone", Map.of(9, 1), true, new FixedRng(9999), List.of());
    check(!materialTabStone.attempt().improved() && materialTabStone.protectedApplied()
        && materialTabStone.attempt().materialTab() == 3
        && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=119") == 4
        && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=120") == 2,
        "stone in MATERIAL_TAB (tab=3) must work in rune enhance consistently with EnhanceService (solo keeps protection scroll)");
    exec(db, "UPDATE character_inventory SET stack_count=2 WHERE id=120");
    goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
    expectIllegalArg(() -> applyUnchecked(db, 4, "Event_Bind_EnhanceStone", Map.of(4, 1), false),
        "stone and rune pointing to same slot must throw IllegalArgumentException");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14") == stonesBefore
        && queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore,
        "stone/rune slot collision must roll back stone stack and gold");
    expectIllegalArg(() -> applyUnchecked(db, 9, "Cash_Enhance_DestroyShiled_Rune", Map.of(9, 1), true),
        "whitelisted rune used as both stone and rune must throw IllegalArgumentException");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=120") == 2
        && queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore,
        "same-row rune/stone collision must roll back stack and gold");
    var officialFuse = EnhanceSync.applyWithRunes(
        db, 1, 0, 0, 4, "Event_Bind_EnhanceStone", Map.of(9, 1), true, new FixedRng(9999), List.of());
    check(!officialFuse.attempt().improved() && officialFuse.protectedApplied()
        && !officialFuse.downgraded() && officialFuse.bonusBps() == 0
        && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=120") == 2
        && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=121") == 4,
        "official Cash_Enhance_DestroyShiled_Rune in tab=1 protects without touching tab=3 same slot or wasting scroll in solo mode");
    testAvatarAndQuestStoneAndStackBounds(db);
    exec(db, "DELETE FROM character_inventory WHERE id IN (118,119,120,121,122,123)");
  }

  private static void testAvatarAndQuestStoneAndStackBounds(Database db) throws Exception {
    exec(db, "INSERT INTO ItemInfo VALUES"
        + "(11,'Avatar_Helm_Test','AVATAR_TAB',1,0,'RARE',100.0,'HEAD','40','','0','0','')");
    exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) VALUES"
        + "(133,1,0,0,5026,0,'Avatar_Helm_Test',11,'RARE',100.0,1,0,6,0),"
        + "(124,1,12,12,5027,0,'Avatar_Helm_Test',11,'RARE',100.0,1,0,0,0),"
        + "(126,1,13,13,5029,0,'Sword_Test',1,'RARE',100.0,1,0,0,0)");
    var normalSvc = new org.jfzr.balance.EnhanceService(db, new FixedRng(0));
    try {
      long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
      long stoneBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14");
      long runeBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=15");
      // (1) AVATAR_TAB fashion with EquipInfo_EquipPart='HEAD' and empty EnhanceInfo_Enable rejected in both paths.
      expectIllegalArg(() -> applyNormalUnchecked(normalSvc, 6, 0, 4),
          "normal enhance must reject AVATAR_TAB fashion item in tab=6");
      expectIllegalArg(() -> applyNormalUnchecked(normalSvc, 0, 12, 4),
          "normal enhance must reject AVATAR_TAB catalog item even in tab=0");
      expectIllegalArg(() -> applyRuneTargetUnchecked(db, 6, 0, 4, Map.of(5, 1)),
          "rune enhance must reject AVATAR_TAB fashion item in tab=6");
      expectIllegalArg(() -> applyRuneTargetUnchecked(db, 0, 12, 4, Map.of(5, 1)),
          "rune enhance must reject AVATAR_TAB catalog item even in tab=0");
      check(queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=133") == 0
          && queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=124") == 0
          && queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14") == stoneBefore
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=15") == runeBefore,
          "rejected AVATAR_TAB enhancement must leave enhance_level, gold, stones, and runes untouched");

      // (2) Normal enhance must reject stone located only in QUEST_TAB (tab=4, slot=10, id=122).
      expectIllegalArg(() -> applyNormalUnchecked(normalSvc, 0, 13, 10),
          "normal enhance must reject stone located only in QUEST_TAB");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=122") == 5
          && queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=126") == 0
          && queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore,
          "rejected QUEST_TAB stone attempt must leave quest stone, gear, and gold untouched");

      // (3) Same slot_index in QUEST_TAB (tab=4) and MATERIAL_TAB (tab=3): normal enhance hits MATERIAL_TAB.
      exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) VALUES"
          + "(125,1,10,10,5028,0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,5,0,3,0)");
      var matHit = normalSvc.apply(1, 0, 13, 10, org.jfzr.balance.EnhanceService.MATERIAL);
      check(matHit.improved() && matHit.level() == 1 && matHit.materialTab() == 3
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=125") == 4
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=122") == 5,
          "same-slot QUEST_TAB + MATERIAL_TAB stones must hit MATERIAL_TAB and leave QUEST_TAB untouched");

      // (4) EnhanceInventoryWrites.decrementStack must reject used <= 0 or used > stack.
      var decrementStack = Class.forName("org.jfzr.game.EnhanceInventoryWrites")
          .getDeclaredMethod("decrementStack", Connection.class, long.class, long.class, int.class, int.class);
      decrementStack.setAccessible(true);
      long stackBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14");
      try (Connection conn = db.open()) {
        for (int[] pair : new int[][] {{(int) stackBefore, 0}, {(int) stackBefore, -1},
            {(int) stackBefore, (int) stackBefore + 1}, {0, 1}}) {
          boolean rejected = false;
          try {
            decrementStack.invoke(null, conn, 1L, 14L, pair[0], pair[1]);
          } catch (java.lang.reflect.InvocationTargetException expected) {
            rejected = expected.getCause() instanceof IllegalArgumentException;
          }
          check(rejected, "decrementStack must throw IllegalArgumentException for stack="
              + pair[0] + ", used=" + pair[1]);
        }
      }
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14") == stackBefore,
          "rejected decrementStack calls must not alter stack_count");
    } finally {
      exec(db, "DELETE FROM solo_enhance_blessing WHERE instance_id=126");
      exec(db, "DELETE FROM character_inventory WHERE id IN (133,124,125,126)");
      exec(db, "DELETE FROM ItemInfo WHERE row_id=11");
    }
  }

  private static void applyNormalUnchecked(org.jfzr.balance.EnhanceService svc, int tab, int slot, int stoneSlot) {
    try {
      svc.apply(1, tab, slot, stoneSlot, org.jfzr.balance.EnhanceService.MATERIAL);
    } catch (java.sql.SQLException ex) {
      throw new AssertionError("Unexpected SQLException: " + ex.getMessage(), ex);
    }
  }

  private static void applyRuneTargetUnchecked(
      Database db, int tab, int slot, int stoneSlot, Map<Integer, Integer> runes) {
    try {
      EnhanceSync.applyWithRunes(db, 1, tab, slot, stoneSlot, org.jfzr.balance.EnhanceService.MATERIAL,
          runes, false, new FixedRng(0), List.of());
    } catch (java.sql.SQLException ex) {
      throw new AssertionError("Unexpected SQLException: " + ex.getMessage(), ex);
    }
  }

  private static void testRuneCapAndProtectLimit(Database db) throws Exception {
    exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) VALUES"
        + "(201,1,20,20,5101,0,'GoldRune',13,'LEGENDARY',0.0,10,0,1,0),"
        + "(202,1,21,21,5102,0,'WhiteRune',14,'LOW',0.0,12,0,1,0),"
        + "(203,1,22,22,5103,0,'Event_Bind_ProtectScroll',7,'RARE',0.0,5,0,1,0),"
        + "(204,1,23,23,5104,0,'Cash_Enhance_DestroyShiled_Rune',12,'RARE',0.0,2,0,1,0),"
        + "(205,1,24,24,5105,0,'GoldRune',13,'LEGENDARY',0.0,2147483647,0,1,0)");
    long prevLevel = queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=10");
    exec(db, "UPDATE character_inventory SET enhance_level=19 WHERE id=10");
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
    long stonesBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14");

    expectIllegalArg(() -> applyUnchecked(db, 4, "Event_Bind_EnhanceStone", Map.of(20, 4), false),
        "4x GoldRune exceeding MAX_RUNE_BONUS_BPS must be rejected");
    expectIllegalArg(() -> applyUnchecked(db, 4, "Event_Bind_EnhanceStone", Map.of(20, 1, 21, 1), false),
        "GoldRune + WhiteRune (2800 bps) exceeding cap must be rejected");
    expectIllegalArg(() -> applyUnchecked(db, 4, "Event_Bind_EnhanceStone", Map.of(21, 9), false),
        "9x WhiteRune exceeding MAX_BONUS_RUNES_PER_ATTEMPT must be rejected");
    expectIllegalArg(() -> applyUnchecked(db, 4, "Event_Bind_EnhanceStone", Map.of(24, Integer.MAX_VALUE), false),
        "overflowing rune quantity must throw IllegalArgumentException");
    expectIllegalArg(() -> applyUnchecked(db, 4, "Event_Bind_EnhanceStone", Map.of(22, 5), true),
        "protection scroll qty=5 must be rejected");
    expectIllegalArg(() -> applyUnchecked(db, 4, "Event_Bind_EnhanceStone", Map.of(22, 1, 23, 1), true),
        "dual-slot protection scrolls must be rejected");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore
        && queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=10") == 19
        && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14") == stonesBefore
        && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=201") == 10
        && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=202") == 12
        && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=203") == 5
        && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=204") == 2,
        "all over-cap rune and protection rejections must leave gold, level, stones, and runes untouched");

    var validCombined = EnhanceSync.applyWithRunes(
        db, 1, 0, 0, 4, "Event_Bind_EnhanceStone", Map.of(20, 1, 22, 1), true, new FixedRng(9999), List.of());
    check(!validCombined.attempt().improved()
        && validCombined.bonusBps() == 2500
        && validCombined.protectedApplied()
        && !validCombined.downgraded()
        && validCombined.attempt().level() == 19
        && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=201") == 9
        && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=203") == 5,
        "1x GoldRune + 1x ProtectScroll in solo mode consumes GoldRune and preserves ProtectScroll");

    exec(db, "UPDATE character_inventory SET enhance_level=" + prevLevel + " WHERE id=10");
    exec(db, "DELETE FROM character_inventory WHERE id IN (201,202,203,204,205)");
    System.out.println("PASS rune bonus/count caps, protection scroll limit=1, and valid 1+1 combination");
  }

  private static void applyUnchecked(
      Database db, int stoneSlot, String stoneId, Map<Integer, Integer> runes, boolean protect) {
    try {
      EnhanceSync.applyWithRunes(db, 1, 0, 0, stoneSlot, stoneId, runes, protect, new FixedRng(0), List.of());
    } catch (java.sql.SQLException ex) {
      throw new AssertionError("Unexpected SQLException: " + ex.getMessage(), ex);
    }
  }

  private static final class FixedRng implements java.util.random.RandomGenerator {
    private final int value;
    FixedRng(int value) { this.value = value; }
    @Override public long nextLong() { return value; }
    @Override public int nextInt(int bound) { return Math.min(value, bound - 1); }
    @Override public double nextDouble() { return Math.min(value, 9999) / 10000.0; }
  }

  private static void testAlternatingEnhanceAndLedger(Path tempDir) throws Exception {
    Path altPath = tempDir.resolve("alt-enhance-ledger.db");
    Database altDb = new Database(altPath.toString(),
        org.jfzr.balance.SoloBalance.from(new java.util.Properties()));
    try {
      seedAlternatingSchema(altDb);
      var normalFailSvc = new org.jfzr.balance.EnhanceService(altDb, new FixedRng(9999));
      RuneUpgradeWritingRegression.checkNormalBlessingRollback(altDb, normalFailSvc, "INSERT ON solo_enhance_blessing");
      var n1 = normalFailSvc.apply(1, 0, 0, 4, org.jfzr.balance.EnhanceService.MATERIAL);
      check(!n1.improved() && n1.level() == 11 && n1.losses() == 1, "first normal +11 fail");
      RuneUpgradeWritingRegression.checkNormalBlessingRollback(altDb, normalFailSvc, "UPDATE ON solo_enhance_blessing");
      exec(altDb, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,stack_count,equipped,tab,enhance_level) "
          + "VALUES(98,1,2,2,7098,0,'Spoofed_Sword',1,1,0,0,0)");
      try {
        expectIllegalArg(() -> {
          try {
            normalFailSvc.apply(1, 0, 2, 4, org.jfzr.balance.EnhanceService.MATERIAL);
          } catch (java.sql.SQLException ex) {
            throw new AssertionError("Unexpected SQLException: " + ex.getMessage(), ex);
          }
        }, "EnhanceService must reject item_row_id/item_id mismatch");
        expectIllegalArg(() -> {
          try {
            EnhanceSync.applyWithRunes(altDb, 1, 0, 2, 4, org.jfzr.balance.EnhanceService.MATERIAL,
                Map.of(), false, new FixedRng(0), List.of());
          } catch (java.sql.SQLException ex) {
            throw new AssertionError("Unexpected SQLException: " + ex.getMessage(), ex);
          }
        }, "RuneEnhancement must reject item_row_id/item_id mismatch");
      } finally {
        exec(altDb, "DELETE FROM character_inventory WHERE id=98");
      }
      var r1 = EnhanceSync.applyWithRunes(
          altDb, 1, 0, 0, 4, org.jfzr.balance.EnhanceService.MATERIAL,
          Map.of(6, 1), true, new FixedRng(9999), List.of());
      check(!r1.attempt().improved() && !r1.downgraded() && r1.attempt().level() == 11
          && r1.attempt().losses() == 2 && r1.attempt().forecast() != null,
          "protected rune +11 fail advances pity to 2");
      check(queryLong(altDb, "SELECT misses FROM solo_enhance_blessing WHERE instance_id=10") == 2
          && queryLong(altDb, "SELECT misses FROM economy_enhance_pity WHERE instance_id=10 AND level=11") == 2,
          "both pity tables stay at 2 after normal -> rune fail");
      var n2 = normalFailSvc.apply(1, 0, 0, 4, org.jfzr.balance.EnhanceService.MATERIAL);
      check(!n2.improved() && n2.level() == 11 && n2.losses() == 3,
          "subsequent normal enhance does not lock and advances pity to 3");

      // Upgrade to +12, fail once normally, then unprotected rune fail keeps +12 and advances pity in solo mode.
      var up = EnhanceSync.applyWithRunes(
          altDb, 1, 0, 0, 4, org.jfzr.balance.EnhanceService.MATERIAL,
          Map.of(5, 1), false, new FixedRng(0), List.of());
      check(up.attempt().improved() && up.attempt().level() == 12, "rune upgrade to +12");
      var n12 = normalFailSvc.apply(1, 0, 0, 4, org.jfzr.balance.EnhanceService.MATERIAL);
      check(!n12.improved() && n12.level() == 12 && n12.losses() == 1, "normal +12 fail");
      var runeKeep = EnhanceSync.applyWithRunes(
          altDb, 1, 0, 0, 4, org.jfzr.balance.EnhanceService.MATERIAL,
          Map.of(5, 1), false, new FixedRng(9999), List.of());
      check(!runeKeep.downgraded() && runeKeep.attempt().level() == 12 && runeKeep.attempt().losses() == 2,
          "solo unprotected +12 rune fail keeps +12 and advances pity to 2");
      check(queryLong(altDb, "SELECT misses FROM solo_enhance_blessing WHERE instance_id=10") == 2
          && queryLong(altDb, "SELECT misses FROM economy_enhance_pity WHERE instance_id=10 AND level=12") == 2,
          "both pity tables stay at (12,2) on solo rune fail");
      var afterRune = normalFailSvc.apply(1, 0, 0, 4, org.jfzr.balance.EnhanceService.MATERIAL);
      check(!afterRune.improved() && afterRune.level() == 12 && afterRune.losses() == 3,
          "normal enhance seamlessly continues pity to 3");

      // High-pity (>10 failures) at +14 alternating normal and protected rune enhancements.
      exec(altDb, "UPDATE character_inventory SET enhance_level=14 WHERE id=10");
      exec(altDb, "UPDATE solo_enhance_blessing SET misses=0 WHERE instance_id=10");
      exec(altDb, "UPDATE economy_enhance_pity SET level=14, misses=0 WHERE instance_id=10");
      for (int i = 1; i <= 10; i++) {
        var step = normalFailSvc.apply(1, 0, 0, 4, org.jfzr.balance.EnhanceService.MATERIAL);
        check(!step.improved() && step.losses() == i, "normal +14 fail #" + i);
      }
      var r11 = EnhanceSync.applyWithRunes(
          altDb, 1, 0, 0, 4, org.jfzr.balance.EnhanceService.MATERIAL,
          Map.of(6, 1), true, new FixedRng(9999), List.of());
      check(!r11.attempt().improved() && r11.attempt().losses() == 11 && r11.attempt().forecast() != null,
          "protected rune +14 fail #11 exceeds legacy cap of 10");
      check(queryLong(altDb, "SELECT misses FROM solo_enhance_blessing WHERE instance_id=10") == 10
          && queryLong(altDb, "SELECT misses FROM economy_enhance_pity WHERE instance_id=10 AND level=14") == 11,
          "legacy table caps at 10 while economy_enhance_pity records 11");
      var n14 = normalFailSvc.apply(1, 0, 0, 4, org.jfzr.balance.EnhanceService.MATERIAL);
      check(!n14.improved() && n14.losses() == 12, "normal +14 fail #12 seamlessly continues");

      verifyAlternatingLedgerAudit(altDb);
      verifyDuplicateUidRejected(altDb);
    } finally {
      altDb.close();
      Files.deleteIfExists(altPath);
    }
    testRuneLegacyFallback(tempDir);
    System.out.println("PASS alternating normal/rune enhance, downgrade reset, >10 pity, ledger conservation, legacy fallback");
  }

  private static void seedAlternatingSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL)");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, EquipInfo_EquipPart TEXT, EnhanceInfo_Enable TEXT, ItemLevel TEXT)");
    exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, stack_count INT, equipped INT, tab INT, enhance_level INT DEFAULT 0)");
    exec(db, "CREATE TABLE solo_enhance_blessing(instance_id INT PRIMARY KEY, character_id INT, misses INT)");
    exec(db, "INSERT INTO game_character VALUES(1, 5000000), (2, 1000)");
    exec(db, "INSERT INTO ItemInfo VALUES"
        + "(1,'Sword_Test','EQUIPMENT_TAB','MAIN_WEAPON','true','40'),"
        + "(5,'Event_Bind_EnhanceStone','CONSUME_TAB','','','18'),"
        + "(6,'Event_Bind_GoldRune','CONSUME_TAB','','','49'),"
        + "(7,'Event_Bind_ProtectScroll','CONSUME_TAB','','','40')");
    exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,stack_count,equipped,tab,enhance_level) VALUES"
        + "(10,1,0,0,7001,0,'Sword_Test',1,1,0,0,11),"
        + "(14,1,4,4,7005,0,'Event_Bind_EnhanceStone',5,50,0,1,0),"
        + "(15,1,5,5,7006,0,'Event_Bind_GoldRune',6,5,0,1,0),"
        + "(16,1,6,6,7007,0,'Event_Bind_ProtectScroll',7,5,0,1,0)");
  }

  private static void verifyAlternatingLedgerAudit(Database db) throws Exception {
    check(queryLong(db, """
        SELECT COUNT(*) FROM (
          SELECT tx_id,pair_no FROM economy_double_entry_journal GROUP BY tx_id,pair_no
          HAVING COUNT(*)<>2 OR SUM(delta_amount)<>0 OR SUM(side)<>0
        )
        """) == 0, "all double-entry pairs balanced");
    long actualGold = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
    long ledgerGold = queryLong(db, """
        SELECT balance_after FROM economy_double_entry_journal
        WHERE asset_type='GOLD' AND side=-1 ORDER BY tx_id DESC, pair_no DESC LIMIT 1
        """);
    check(actualGold == ledgerGold, "GOLD balance_after matches game_character.gold");
    long actualStones = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14");
    long ledgerStones = queryLong(db, """
        SELECT balance_after FROM economy_double_entry_journal
        WHERE asset_type='ITEM:Event_Bind_EnhanceStone' AND side=-1 ORDER BY tx_id DESC, pair_no DESC LIMIT 1
        """);
    check(actualStones == ledgerStones, "enhance stone balance_after matches stack_count");
    long actualRunes = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=15");
    long ledgerRunes = queryLong(db, """
        SELECT balance_after FROM economy_double_entry_journal
        WHERE asset_type='ITEM:Event_Bind_GoldRune' AND side=-1 ORDER BY tx_id DESC, pair_no DESC LIMIT 1
        """);
    check(actualRunes == ledgerRunes, "gold rune balance_after matches stack_count");
    long actualProt = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=16");
    long protJournalRows = queryLong(db, """
        SELECT COUNT(*) FROM economy_double_entry_journal
        WHERE asset_type='ITEM:Event_Bind_ProtectScroll'
        """);
    check(actualProt == 5 && protJournalRows == 0,
        "solo mode must neither deduct protect scroll nor record a protect scroll journal debit");
  }

  private static void verifyDuplicateUidRejected(Database db) throws Exception {
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
    long journalBefore = queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal");
    exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,stack_count,equipped,tab,enhance_level) "
        + "VALUES(99,2,0,0,7006,0,'Event_Bind_GoldRune',6,1,0,1,0)");
    boolean rejected = false;
    try {
      EnhanceSync.applyWithRunes(
          db, 1, 0, 0, 4, org.jfzr.balance.EnhanceService.MATERIAL,
          Map.of(5, 1), false, new FixedRng(0), List.of());
    } catch (IllegalArgumentException expected) {
      rejected = expected.getCause() instanceof P12WaveStateDao.BusinessRejectionException;
    } finally {
      exec(db, "DELETE FROM character_inventory WHERE id=99");
    }
    check(rejected
        && queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore
        && queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal") == journalBefore,
        "BusinessRejectionException must map to IllegalArgumentException and roll back atomically");
  }

  private static void testRuneLegacyFallback(Path tempDir) throws Exception {
    Path legacyPath = tempDir.resolve("legacy-rune.db");
    Path vanillaPath = tempDir.resolve("vanilla-rune.db");
    Database vanillaDb = new Database(vanillaPath.toString());
    try {
      seedAlternatingSchema(vanillaDb);
      long goldBefore = queryLong(vanillaDb, "SELECT gold FROM game_character WHERE id=1");
      var prot = EnhanceSync.applyWithRunes(
          vanillaDb, 1, 0, 0, 4, org.jfzr.balance.EnhanceService.MATERIAL,
          Map.of(6, 1), true, new FixedRng(9999), List.of());
      int expectedFee = org.jfzr.balance.EnhanceService.vanillaEnhanceFee(40, "LOW", 11);
      check(!prot.attempt().improved() && prot.protectedApplied() && !prot.downgraded()
          && prot.attempt().level() == 11 && prot.attempt().fee() == expectedFee
          && prot.attempt().forecast() == null
          && queryLong(vanillaDb, "SELECT gold FROM game_character WHERE id=1") == goldBefore - expectedFee
          && queryLong(vanillaDb, "SELECT stack_count FROM character_inventory WHERE id=16") == 4,
          "vanilla mode protected rune fail keeps +11, charges Enhance.lua fee, and consumes scroll");
      var unprot = EnhanceSync.applyWithRunes(
          vanillaDb, 1, 0, 0, 4, org.jfzr.balance.EnhanceService.MATERIAL,
          Map.of(5, 1), false, new FixedRng(9999), List.of());
      check(!unprot.attempt().improved() && unprot.downgraded() && unprot.attempt().level() == 10
          && unprot.attempt().losses() == 0 && unprot.attempt().forecast() == null,
          "vanilla mode unprotected +11 fail downgrades to +10 with zero pity");
    } finally {
      vanillaDb.close();
      Files.deleteIfExists(vanillaPath);
    }
    Database legacyDb = new Database(legacyPath.toString(), SoloBalance.from(new Properties()));
    seedAlternatingSchema(legacyDb);
    System.setProperty("jfzr.ledger.legacyFallback", "true");
    try {
      var res = EnhanceSync.applyWithRunes(
          legacyDb, 1, 0, 0, 4, org.jfzr.balance.EnhanceService.MATERIAL,
          Map.of(6, 1), true, new FixedRng(9999), List.of());
      check(!res.attempt().improved() && res.attempt().forecast() == null
          && queryLong(legacyDb, "SELECT misses FROM solo_enhance_blessing WHERE instance_id=10") == 1,
          "legacy fallback preserves solo_enhance_blessing without forecast");
      try (Connection conn = legacyDb.open()) {
        check(!org.jfzr.economy.zenith.StockIdentity.table(conn, "economy_double_entry_journal")
            && !org.jfzr.economy.zenith.StockIdentity.table(conn, "economy_enhance_pity"),
            "legacy fallback must not create unified ledger tables");
      }
    } finally {
      System.clearProperty("jfzr.ledger.legacyFallback");
      legacyDb.close();
      Files.deleteIfExists(legacyPath);
    }
  }

  private static void testCrafting(Database db, Path tempDir) throws Exception {
    exec(db, "CREATE TABLE FixedNpcInfo(Id TEXT, Shop_table TEXT, Shop_row_id INT)");
    exec(db, "CREATE TABLE ShopInfo(row_id INT, Id TEXT, IsCanonical INT)");
    exec(db, "INSERT INTO FixedNpcInfo VALUES('NPC_Smith','ShopInfo',1)");
    exec(db, "INSERT INTO ShopInfo VALUES(1,'SHOP_TEST',1)");
    Path res = tempDir.resolve("res");
    Path dbDir = res.resolve("Common/Database");
    Files.createDirectories(dbDir);
    Files.writeString(dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><MaxCraftAndBuyCount value=\"10\"/></item></root>");
    Files.writeString(dbDir.resolve("ShopInfoList.xml"),
        "<root><list><item value=\"/Database/ShopTest.xml\"/></list></root>");
    Files.writeString(dbDir.resolve("ShopTest.xml"),
        "<root><list><item><Id type=\"wstring\" value=\"SHOP_TEST\"/><CraftItems type=\"array\">"
            + "<item><key type=\"int\" value=\"1\"/><value type=\"Apple::Sdb::ShopInfo::CraftItem\">"
            + "<OutputItemId value=\"Event_Bind_EnhanceStone\"/><OutputItemStackCount value=\"2\"/>"
            + "<RequiredGold value=\"500\"/><RequiredLevelRange value=\"(0, 100)\"/>"
            + "<RequiredTierAttackPowerRange value=\"(0, 1000)\"/>"
            + "<RequiredItems type=\"associative_array\"><item>"
            + "<key value=\"Material_Ore\"/><value value=\"2\"/></item></RequiredItems>"
            + "</value></item>"
            + "<item><key type=\"int\" value=\"2\"/><value type=\"Apple::Sdb::ShopInfo::CraftItem\">"
            + "<OutputItemId value=\"Sword_Test\"/><OutputItemStackCount value=\"1\"/>"
            + "<RequiredGold value=\"500\"/><RequiredLevelRange value=\"(0, 100)\"/>"
            + "<RequiredTierAttackPowerRange value=\"(0, 1000)\"/>"
            + "<RequiredItems type=\"associative_array\"><item>"
            + "<key value=\"Material_Ore\"/><value value=\"1\"/></item></RequiredItems>"
            + "</value></item></CraftItems></item></list></root>");
    CraftingService crafting = new CraftingService(db, res);
    check("ShopTest.xml".equals(crafting.sourcePathOf(new CraftingService.Key("SHOP_TEST", 1))),
        "craft bind tracked");
    long matsBefore = queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE item_id='Material_Ore'");
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
    boolean rollbackOk = false;
    try {
      crafting.craft(1, "NPC_Smith", 1, 3, 0.0); // needs 6 ore, only 5 owned
    } catch (IllegalArgumentException expected) {
      rollbackOk = true;
    }
    check(rollbackOk && queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore
        && queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE item_id='Material_Ore'") == matsBefore,
        "craft rollback preserves gold and materials");
    var resCraft = crafting.craft(1, "NPC_Smith", 1, 1, 0.0);
    check(resCraft.wallet() == goldBefore - 500 && resCraft.fee() == 500
        && queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE item_id='Material_Ore'") == 3,
        "craft commits gold fee, material deduction, and output grant");
    long equipGoldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
    long equipMatsBefore = queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE item_id='Material_Ore'");
    long swordsBefore = queryLong(db, "SELECT COUNT(*) FROM character_inventory WHERE item_id='Sword_Test'");
    exec(db, "CREATE TRIGGER pause_craft_init BEFORE UPDATE OF enhance_level ON character_inventory BEGIN SELECT RAISE(IGNORE); END");
    boolean initRollbackOk = false;
    try {
      crafting.craft(1, "NPC_Smith", 2, 1, 0.0);
    } catch (java.sql.SQLException expected) {
      initRollbackOk = expected.getMessage().contains("Crafted equipment initialization failed");
    } finally {
      exec(db, "DROP TRIGGER pause_craft_init");
    }
    check(initRollbackOk
        && queryLong(db, "SELECT gold FROM game_character WHERE id=1") == equipGoldBefore
        && queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE item_id='Material_Ore'") == equipMatsBefore
        && queryLong(db, "SELECT COUNT(*) FROM character_inventory WHERE item_id='Sword_Test'") == swordsBefore,
        "craft equipment initialization failure must roll back gold, materials, and granted gear");
    var equipCraft = crafting.craft(1, "NPC_Smith", 2, 1, 0.0);
    check(equipCraft.wallet() == equipGoldBefore - 500
        && queryLong(db, "SELECT COUNT(*) FROM character_inventory WHERE item_id='Sword_Test'") == swordsBefore + 1,
        "craft equipment succeeds cleanly once initialization write is unblocked");
    System.out.println("PASS crafting bind tracking, rollback on shortage/init-write-failure, and atomic commit");
  }

  private static void testQuestExtensions(Database db) throws Exception {
    exec(db, "CREATE TABLE quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT)");
    exec(db, "CREATE TABLE character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, title_id TEXT, source_quest TEXT, UNIQUE(character_id, title_id))");
    exec(db, "CREATE TABLE character_quest_permanent_stat(character_id INT, status_key TEXT, value INT, PRIMARY KEY(character_id, status_key))");
    exec(db, "CREATE TABLE quest_equip_part_enum(name TEXT PRIMARY KEY, wire_value INT)");
    exec(db, "CREATE TABLE character_quest_equip_unlock(character_id INT, equip_part TEXT, source_quest TEXT, PRIMARY KEY(character_id, equip_part))");
    exec(db, "INSERT INTO quest_equip_part_enum VALUES('DICE',19),('BELT',20)");
    exec(db, "INSERT INTO quest_title_definition VALUES('Title_EventTimed',"
        + "'<item><EventOptionList type=\"array\">"
        + "<item type=\"wstring\" value=\"Rare_Drop_05\"/></EventOptionList>"
        + "<PeriodOption><Days value=\"3\"/></PeriodOption>"
        + "<Status type=\"associative_array\"/></item>')");
    String rewardXml = "<item>"
        + "<Title value=\"Title_EventTimed\"/>"
        + "<UnlockBasicEquipSlots type=\"array\">"
        + "<item type=\"wstring\" value=\"IMPRINTING\"/></UnlockBasicEquipSlots>"
        + "<UnlockImprintingSlots type=\"array\">"
        + "<item type=\"wstring\" value=\"SMALL_1\"/></UnlockImprintingSlots>"
        + "<ItemsToGiveMail type=\"associative_array\"><item><key value=\"Material_Ore\"/>"
        + "<value value=\"1\"/></item></ItemsToGiveMail>"
        + "<BuffsToGive type=\"associative_array\"><item><key value=\"Buff_A\"/>"
        + "<value value=\"1\"/></item></BuffsToGive>"
        + "<RewarsdByCompleteCount type=\"array\"><item><CountRange value=\"(0, 0)\"/>"
        + "</item></RewarsdByCompleteCount>"
        + "</item>";
    try (Connection connection = db.open()) {
      QuestAuxiliaryDao.grant(connection, 1L, "Q_EXT_01", QuestRulesDao.parse(rewardXml));
    }
    QuestAuxiliaryDao aux = new QuestAuxiliaryDao(db);
    var meta = aux.titleMeta(1L, "Title_EventTimed");
    long now = System.currentTimeMillis() / 1000L;
    check(meta.eventOptions().equals(List.of("Rare_Drop_05")) && meta.activeAt(now)
            && !meta.activeAt(now + 4L * 86400L),
        "event/timed title metadata persisted and expiry enforced");
    check(Integer.valueOf(17).equals(aux.unlocked(1L).get("IMPRINTING")),
        "extended equip slot unlocked without UOE");
    var ext = aux.extendedRewards(1L, "Q_EXT_01");
    var buffs = aux.activeBuffs(1L);
    check(ext.containsKey("UnlockImprintingSlots") && ext.containsKey("RewarsdByCompleteCount")
        && !ext.containsKey("ItemsToGiveMail") && !ext.containsKey("BuffsToGive")
        && buffs.size() == 1 && "Buff_A".equals(buffs.getFirst().buffId()),
        "extended >12 reward keys persisted and BuffsToGive stored in character_quest_buff");
    System.out.println("PASS extended quest rewards (>12 keys), event/timed titles, extended equip slots (0 UOE)");
  }

  private static void testRewardsAndBattlePass(Database db) throws Exception {
    exec(db, "CREATE TABLE DailyRewardInfo(row_id INT, Level TEXT, MailExpirePeriod TEXT, Classes TEXT)");
    exec(db, "CREATE TABLE LevelUpItemRewardInfo(row_id INT, _parent_row_id INT, ItemId TEXT, Count TEXT)");
    exec(db, "INSERT INTO DailyRewardInfo VALUES(1,'15','7',NULL)");
    exec(db, "INSERT INTO LevelUpItemRewardInfo VALUES(1,1,'Material_Ore','3')");
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
    var lv1 = ProgressionRewardGrantor.grantLevelReward(db, 1, 15);
    var lvDup = ProgressionRewardGrantor.grantLevelReward(db, 1, 15);
    check(lv1.newlyClaimed() && lv1.goldGranted() == 15000L && !lv1.items().isEmpty()
        && !lvDup.newlyClaimed() && lvDup.goldGranted() == 0L && lvDup.items().isEmpty(),
        "level reward grants real items/gold and blocks duplicate claim");
    boolean unLeveledDailyRejected = false;
    try {
      ProgressionRewardGrantor.grantDailyLevelUpReward(db, 1, "2026-12-22");
    } catch (IllegalArgumentException expected) {
      unLeveledDailyRejected = true;
    }
    boolean unLeveledPointRejected = false;
    try {
      ProgressionRewardGrantor.grantLevelPointReward(db, 1, 30);
    } catch (IllegalArgumentException expected) {
      unLeveledPointRejected = true;
    }
    check(unLeveledDailyRejected && unLeveledPointRejected,
        "daily and point rewards reject un-leveled character");
    try (Connection conn = db.open()) {
      ProgressionRewardGrantor.recordLevelUp(conn, 1, 3, java.time.LocalDate.of(2026, 12, 22));
    }
    var daily1 = ProgressionRewardGrantor.grantDailyLevelUpReward(db, 1, "2026-12-22");
    var dailyDup = ProgressionRewardGrantor.grantDailyLevelUpReward(db, 1, "2026-12-22");
    var pt1 = ProgressionRewardGrantor.grantLevelPointReward(db, 1, 30);
    check(daily1.newlyClaimed() && !dailyDup.newlyClaimed() && pt1.newlyClaimed(),
        "daily and point rewards idempotent");
    check(ProgressionRewardGrantor.claimedLevelRewards(db, 1).equals(List.of(15)), "claimed level list");
    P12WaveStateDao stateDao = new P12WaveStateDao(db);
    Session session = new Session("bp-test", null, Stage.GAME);
    session.playerSerial(101);
    byte[] bpBody = new PacketWriter().u32(2).u32(5).toByteArray();
    Packet bpPkt = new Packet(P12ProgressionMiscService.OP_REWARD_BATTLE_PASS, bpBody);
    Map<String, Object> ovDenied = new java.util.LinkedHashMap<>();
    P12ProgressionMiscService.handleWave4(stateDao, 1, session, "DailyTodoSystem", bpPkt, ovDenied);
    check(Boolean.FALSE.equals(ovDenied.get("RewardGranted"))
        && Integer.valueOf(org.jfzr.feature.BattlePassRewardService.RESULT_GRADE_LOCKED)
            .equals(ovDenied.get("Result"))
        && !ovDenied.containsKey(org.jfzr.feature.P12StockSaveBridge.STOCK_GOLD_SYNC_KEY),
        "battle-pass rejects unlocked grade before server entitlement");
    stateDao.grantEntitlement(1, "battle_pass:S1:phase_d", 1, System.currentTimeMillis() + 3_600_000L);
    org.jfzr.feature.BattlePassRewardService.unlockGrade(
        stateDao, 1, org.jfzr.feature.BattlePassRewardService.DEFAULT_SEASON, 2, true);
    org.jfzr.feature.BattlePassRewardService.advanceProgress(
        stateDao, 1, org.jfzr.feature.BattlePassRewardService.DEFAULT_SEASON, 5);
    Map<String, Object> ov1 = new java.util.LinkedHashMap<>();
    Map<String, Object> ov2 = new java.util.LinkedHashMap<>();
    P12ProgressionMiscService.handleWave4(stateDao, 1, session, "DailyTodoSystem", bpPkt, ov1);
    P12ProgressionMiscService.handleWave4(stateDao, 1, session, "DailyTodoSystem", bpPkt, ov2);
    check(Boolean.TRUE.equals(ov1.get("RewardGranted"))
        && Integer.valueOf(0).equals(ov1.get("Result"))
        && Boolean.TRUE.equals(ov1.get(org.jfzr.feature.P12StockSaveBridge.STOCK_GOLD_SYNC_KEY))
        && Boolean.FALSE.equals(ov2.get("RewardGranted"))
        && Boolean.TRUE.equals(ov2.get("DuplicateClaim"))
        && Integer.valueOf(org.jfzr.feature.BattlePassRewardService.RESULT_ALREADY_CLAIMED)
            .equals(ov2.get("Result"))
        && !ov2.containsKey(org.jfzr.feature.P12StockSaveBridge.STOCK_GOLD_SYNC_KEY),
        "battle-pass grants real reward once with sync key and blocks dup");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") > goldBefore, "gold increased from real grants");
    verifyBattlePassCrossSeasonAndPurchaseGating(db, stateDao, session, bpPkt);
    System.out.println("PASS real level/daily/point/battle-pass item & gold grants + duplicate prevention");
  }

  private static void verifyBattlePassCrossSeasonAndPurchaseGating(
      Database db, P12WaveStateDao stateDao, Session session, Packet bpPkt) throws Exception {
    exec(db, "CREATE TABLE IF NOT EXISTS account("
        + "id INTEGER PRIMARY KEY, login TEXT, cash_point INTEGER NOT NULL DEFAULT 0)");
    exec(db, "ALTER TABLE game_character ADD COLUMN account_id INTEGER NOT NULL DEFAULT 1");
    exec(db, "ALTER TABLE game_character ADD COLUMN delete_at INTEGER");
    exec(db, "CREATE TABLE IF NOT EXISTS cash_product("
        + "product_id TEXT PRIMARY KEY, oid_product INTEGER NOT NULL DEFAULT 0,"
        + " category TEXT NOT NULL DEFAULT '', price_point INTEGER NOT NULL DEFAULT 0,"
        + " discount_price INTEGER NOT NULL DEFAULT 0, on_shelf INTEGER NOT NULL DEFAULT 1,"
        + " is_cash_usable INTEGER NOT NULL DEFAULT 1, is_gold_usable INTEGER NOT NULL DEFAULT 0,"
        + " purchase_limit INTEGER NOT NULL DEFAULT 0, account_max_quantity INTEGER NOT NULL DEFAULT 0,"
        + " limit_product_count INTEGER NOT NULL DEFAULT 0, sold_count INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE IF NOT EXISTS cash_purchase_log("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER,"
        + " character_id INTEGER, product_id TEXT, price_point INTEGER,"
        + " cash_point_after INTEGER, result TEXT)");
    exec(db, "INSERT OR REPLACE INTO account(id,login,cash_point) VALUES(1,'phase_d_user',2000)");
    exec(db, "INSERT OR REPLACE INTO cash_product("
        + "product_id,oid_product,category,price_point,on_shelf,is_cash_usable) "
        + "VALUES('bp_phase_d_9101',9101,'BATTLE_PASS',500,1,1)");
    org.jfzr.feature.BattlePassRewardService.configureSeason(stateDao, "S1", true, 50, 2);
    byte[] buyBody = new PacketWriter().u32(9101).toByteArray();
    Packet buyPkt = new Packet(org.jfzr.feature.P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS, buyBody);
    Map<String, Object> buyS1 = new java.util.LinkedHashMap<>();
    org.jfzr.feature.P12EconomyService.handleWave2(stateDao, 1, session, "CashShopSystem", buyPkt, buyS1);
    check(Integer.valueOf(9101).equals(buyS1.get("OidProduct"))
        && queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 1500L,
        "S1 0xE58D purchase succeeds and deducts 500");

    org.jfzr.feature.BattlePassRewardService.configureSeason(stateDao, "S1", false, 50, 2);
    org.jfzr.feature.BattlePassRewardService.configureSeason(stateDao, "S2", true, 50, 2);
    org.jfzr.feature.BattlePassRewardService.advanceProgress(stateDao, 1, "S2", 5);
    Packet royalPkt = new Packet(P12ProgressionMiscService.OP_SELECT_BP_ROYAL, new byte[0]);
    Map<String, Object> s2RoyalDenied = new java.util.LinkedHashMap<>();
    P12ProgressionMiscService.handleWave4(stateDao, 1, session, "DailyTodoSystem", royalPkt, s2RoyalDenied);
    Map<String, Object> s2ClaimDenied = new java.util.LinkedHashMap<>();
    P12ProgressionMiscService.handleWave4(stateDao, 1, session, "DailyTodoSystem", bpPkt, s2ClaimDenied);
    check(Integer.valueOf(1).equals(s2RoyalDenied.get("Result"))
        && queryLong(db, "SELECT royal_unlocked FROM battle_pass_progress WHERE character_id=1 AND season_id='S2'") == 0L
        && Integer.valueOf(org.jfzr.feature.BattlePassRewardService.RESULT_GRADE_LOCKED)
            .equals(s2ClaimDenied.get("Result")),
        "S1 battle pass entitlement must not unlock S2 royal or paid claims");

    long beforeS2Buy = System.currentTimeMillis();
    Map<String, Object> buyS2 = new java.util.LinkedHashMap<>();
    org.jfzr.feature.P12EconomyService.handleWave2(stateDao, 1, session, "CashShopSystem", buyPkt, buyS2);
    Map<String, Object> s2ClaimOk = new java.util.LinkedHashMap<>();
    P12ProgressionMiscService.handleWave4(stateDao, 1, session, "DailyTodoSystem", bpPkt, s2ClaimOk);
    check(Integer.valueOf(9101).equals(buyS2.get("OidProduct"))
        && queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 1000L
        && queryLong(db, "SELECT expires_at FROM p12_cashshop_entitlement "
            + "WHERE character_id=1 AND product_key='battle_pass:S2:9101'") > beforeS2Buy
        && Integer.valueOf(0).equals(s2ClaimOk.get("Result"))
        && Boolean.TRUE.equals(s2ClaimOk.get("RewardGranted")),
        "S2 repurchase with same productId succeeds and unlocks S2 paid claim");

    exec(db, "UPDATE p12_cashshop_entitlement SET expires_at=" + (System.currentTimeMillis() - 60_000L)
        + " WHERE character_id=1 AND product_key='battle_pass:S2:9101'");
    org.jfzr.feature.BattlePassRewardService.advanceProgress(stateDao, 1, "S2", 6);
    Map<String, Object> s2RoyalExpired = new java.util.LinkedHashMap<>();
    P12ProgressionMiscService.handleWave4(stateDao, 1, session, "DailyTodoSystem", royalPkt, s2RoyalExpired);
    Packet bpStep6Pkt = new Packet(
        P12ProgressionMiscService.OP_REWARD_BATTLE_PASS, new PacketWriter().u32(2).u32(6).toByteArray());
    Map<String, Object> s2ClaimExpired = new java.util.LinkedHashMap<>();
    P12ProgressionMiscService.handleWave4(stateDao, 1, session, "DailyTodoSystem", bpStep6Pkt, s2ClaimExpired);
    check(Integer.valueOf(1).equals(s2RoyalExpired.get("Result"))
        && Integer.valueOf(org.jfzr.feature.BattlePassRewardService.RESULT_GRADE_LOCKED)
            .equals(s2ClaimExpired.get("Result")),
        "expired S2 entitlement rejects 0xF250 and 0x9ECF paid claim");

    org.jfzr.feature.BattlePassRewardService.configureSeason(stateDao, "S2", false, 50, 2);
    Map<String, Object> buyInactive = new java.util.LinkedHashMap<>();
    org.jfzr.feature.P12EconomyService.handleWave2(stateDao, 1, session, "CashShopSystem", buyPkt, buyInactive);
    check(Integer.valueOf(1).equals(buyInactive.get("Result"))
        && queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 1000L,
        "0xE58D rejected with zero debit when no active season exists");
    org.jfzr.feature.BattlePassRewardService.configureSeason(stateDao, "S1", true, 50, 2);
  }

  private static void verifyWaveStorage(Path folder, boolean batched) throws Exception {
    Path path = folder.resolve(batched ? "batch.db" : "standalone.db");
    try (Database database = new Database(path.toString());
        var engine = batched ? new org.jfzr.admin.SqliteWriteBatchEngine(database, 5, 2) : null) {
      var states = new P12WaveStateDao(database, engine);
      boolean rejected = false;
      try {
        states.upsertProgressionState(17, null, "declined fixture", 1);
      } catch (IllegalStateException failure) {
        Throwable cause = failure.getCause();
        rejected = cause instanceof java.sql.SQLException && cause.getMessage().contains("NOT NULL");
      }
      check(rejected, "fresh store must reject a missing progression key");
      check(states.incrementEventProgress(17, "event", 1) == 1, "normal event after first rejection");
      check(states.loadEventProgress(17, "event") == 1, "event must be visible to readers");
      verifyCounterReceipts(states, batched);
      check(queryLong(database, "SELECT quantity FROM p12_cashshop_entitlement WHERE character_id=17")
          == 144, "gift total equals committed increments");
    } finally {
      Files.deleteIfExists(path);
    }
  }

  private static void verifyCounterReceipts(P12WaveStateDao states, boolean batched) throws Exception {
    int threads = 6;
    int rounds = 24;
    var gate = new java.util.concurrent.CountDownLatch(1);
    var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
    var futures = new java.util.ArrayList<java.util.concurrent.Future<int[][]>>();
    try {
      for (int worker = 0; worker < threads; worker++) {
        futures.add(pool.submit(() -> {
          gate.await();
          int[][] receipts = new int[3][rounds];
          for (int round = 0; round < rounds; round++) {
            receipts[0][round] = states.incrementProgressionLevel(17, "rank", "ready", 1);
            receipts[1][round] = states.incrementEventProgress(17, "daily", 1);
            receipts[2][round] = states.grantEntitlement(17, "gift", 1, 0);
          }
          return receipts;
        }));
      }
      gate.countDown();
      var progression = new java.util.HashSet<Integer>();
      var event = new java.util.HashSet<Integer>();
      var gifts = new java.util.HashSet<Integer>();
      for (var future : futures) {
        int[][] receipt = future.get(45, java.util.concurrent.TimeUnit.SECONDS);
        for (int level : receipt[0]) {
          progression.add(level);
        }
        for (int total : receipt[1]) {
          event.add(total);
        }
        for (int quantity : receipt[2]) {
          gifts.add(quantity);
        }
      }
      int total = threads * rounds;
      System.out.println("WAVE_RECEIPTS batched=" + batched + " levels=" + progression.size()
          + " events=" + event.size() + " gifts=" + gifts.size() + " writesPerCounter=" + total);
      for (int ordinal = 1; ordinal <= total; ordinal++) {
        check(progression.contains(ordinal) && event.contains(ordinal) && gifts.contains(ordinal),
            "each writer gets its own count");
      }
      check(states.loadProgressionLevel(17, "rank", 0) == total
          && states.loadEventProgress(17, "daily") == total, "final counters equal committed increments");
    } finally {
      pool.shutdownNow();
      check(pool.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS), "counter workers stopped");
    }
  }

  private static void testTitleGroupSnapshot(Database db) throws Exception {
    QuestAuxiliaryDao titles = new QuestAuxiliaryDao(db);
    check(titles.titles(99, "").isEmpty(), "empty award list does not need membership tables");
    exec(db, "CREATE TABLE TitleSubGroupInfo(row_id INT,Id TEXT,TitleList TEXT,src_file TEXT)");
    exec(db, "CREATE TABLE TitleGroupInfo(row_id INT,Id TEXT,TitleSubGroupList TEXT,src_file TEXT)");
    exec(db, "INSERT INTO TitleSubGroupInfo VALUES(3,'S','Title_EventTimed|Twin','Title/TitleSubGroupInfo_CN.xml')");
    exec(db, "INSERT INTO TitleGroupInfo VALUES(1,'fallback','S','default'),(4,'G','S','Title/TitleGroupInfo_CN.xml')");
    exec(db, "INSERT INTO quest_title_definition SELECT 'Twin',definition_xml FROM quest_title_definition");
    exec(db, "INSERT INTO character_quest_title(character_id,title_id,source_quest) VALUES(1,'Twin','Q_SECOND')");
    var both = titles.titles(1, "");
    check(both.size() == 2 && both.get(0).oid() < both.get(1).oid(), "preserve title award order");
    for (var title : both) {
      check(title.group().equals("G") && title.subgroup().equals("S"), "prefer specific localized group");
    }
    exec(db, "UPDATE TitleGroupInfo SET Id='Moved' WHERE Id='G'");
    var fresh = titles.titles(1, "Q_SECOND");
    check(fresh.size() == 1 && fresh.get(0).id().equals("Twin")
        && fresh.get(0).group().equals("Moved"), "next request sees changed membership and quest filter");
  }

  private static boolean runStorageCase(String[] args, Path tempDir) throws Exception {
    boolean wave = args.length == 1 && List.of("--wave-batch", "--wave-standalone").contains(args[0]);
    boolean close = args.length == 1 && args[0].equals("--batch-close-interrupted");
    boolean enchant = args.length == 2 && args[0].equals("--enchant-write");
    if (!wave && !close && !enchant) {
      return false;
    }
    try {
      if (wave) {
        verifyWaveStorage(tempDir, args[0].equals("--wave-batch"));
      } else if (close) {
        org.jfzr.admin.SqliteBatchCloseRegression.check(tempDir);
      } else {
        if (!List.of("apply", "replace").contains(args[1])) {
          throw new IllegalArgumentException("Choose apply or replace");
        }
        EnchantWriteReceiptCases.check(tempDir, args[1].equals("replace"));
      }
    } finally {
      Files.deleteIfExists(tempDir);
    }
    return true;
  }

  private static Path writeReforgeFixtureResources(Path tempDir) throws Exception {
    Path res = tempDir.resolve("reforge-res");
    Path formulaDir = res.resolve("Common/Script/Formula");
    Path dbDir = res.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Files.createDirectories(formulaDir);
    Files.createDirectories(itemDir);
    Files.writeString(formulaDir.resolve("PriceTable.lua"), "-- empty\n");
    Files.writeString(formulaDir.resolve("GetPrice.lua"), "function GetSellPrice(l, g) return 100 end\n");
    Files.writeString(formulaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l, g) return 0 end\n");
    Files.writeString(formulaDir.resolve("GetDisassembleOutputId.lua"), "function GetDisassembleOutputId(l, g) return '' end\n");
    Files.writeString(dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><RepairFeeRateOfEquipmentPrice value=\"0.1\"/>"
            + "<WeaponDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<ArmorDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<AccessoryDurabilityDecreasePerHit value=\"0.1\"/></item></root>");
    Files.writeString(dbDir.resolve("IdentifyOptionList.xml"),
        "<root><list><item value=\"/Database/IdentifyOptionTest.xml\"/></list></root>");
    Files.writeString(dbDir.resolve("IdentifyOptionTest.xml"),
        "<root><list><item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"RARE\"/>"
            + "<EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails type=\"array\"><item><LevelRange value=\"(1, 100)\"/>"
            + "<StatusCountRange value=\"(1, 1)\"/><EventOptionCountRange value=\"(0, 0)\"/>"
            + "<MasteryStatusCountRange value=\"(0, 0)\"/><Statuses type=\"array\">"
            + "<item><Id value=\"AttackPower\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(10, 50)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses></item></OptionDetails>"
            + "<GoodOptionDetails type=\"array\"><item><LevelRange value=\"(1, 100)\"/>"
            + "<StatusCountRange value=\"(1, 1)\"/><EventOptionCountRange value=\"(0, 0)\"/>"
            + "<MasteryStatusCountRange value=\"(0, 0)\"/><Statuses type=\"array\">"
            + "<item><Id value=\"AttackPower\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(20, 80)\"/><Probability value=\"1.0\"/></item>"
            + "<item><Id value=\"Critical\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(5, 25)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses></item></GoodOptionDetails></item></list></root>");
    Files.writeString(itemDir.resolve("IdentifyUnsealCostInfo.xml"),
        "<root><item><IdentifyCost type=\"array\"><item><CostType value=\"IDENTIFY\"/>"
            + "<Grade value=\"RARE\"/><LevelRange value=\"(1, 100)\"/><Gold value=\"100\"/>"
            + "<Materials type=\"associative_array\"/></item></IdentifyCost></item></root>");
    return res;
  }

  private static String queryEquipmentStatusSnapshot(Database db, long instanceId) throws Exception {
    try (Connection connection = db.open();
        Statement st = connection.createStatement();
        var rs = st.executeQuery(
            "SELECT COALESCE(group_concat(status_key || '=' || printf('%.6f', value), ','), '') "
                + "FROM (SELECT status_key, value FROM equipment_instance_status "
                + "WHERE instance_id=" + instanceId + " AND kind='STATUS' AND source='p3:SDB-identify' "
                + "ORDER BY status_key)")) {
      rs.next();
      return rs.getString(1);
    }
  }

  private static void assertReforgeRejected(
      Database db,
      RepairAndOptionService service,
      long catalystId,
      long seed,
      long expectedStack,
      long expectedTxCount,
      String expectedStats,
      String label)
      throws Exception {
    boolean rejected = false;
    try {
      service.identify(1L, 10L, catalystId, seed);
    } catch (IllegalArgumentException expected) {
      rejected = true;
    }
    check(rejected, label + " must throw IllegalArgumentException");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=" + catalystId) == expectedStack,
        label + " must roll back catalyst stock");
    check(queryLong(db, "SELECT count(*) FROM economy_ledger_tx") == expectedTxCount,
        label + " must roll back ledger tx");
    check(expectedStats.equals(queryEquipmentStatusSnapshot(db, 10L)),
        label + " must preserve equipment options");
  }

  private static void testReforgeCatalystJournal(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("reforge-solo.db");
    Path res = writeReforgeFixtureResources(tempDir);
    SoloBalance solo = SoloBalance.from(new Properties());
    check(solo.enabled(), "SoloBalance default must be enabled for reforge journal test");
    try (Database db = new Database(dbPath.toString(), solo)) {
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INT)");
      exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
          + "EquipInfo_EquipPart TEXT, ItemLevel TEXT, EquipInfo_MaxDurability REAL, "
          + "EquipInfo_Identified TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, "
          + "EquipInfo_SpecificIdentifyTableId TEXT, UsableInfo_UseEffect TEXT, "
          + "UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT, "
          + "UsableInfo_TargetLimitGrade TEXT, UsableInfo_TargetLimitItemLevel TEXT, UsableInfo_LimitLevel TEXT)");
      exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, "
          + "slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
          + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, option_choice TEXT)");
      exec(db, "CREATE TABLE character_equipment(character_id INT, slot TEXT, instance_id INT)");
      exec(db, "CREATE TABLE item_detail(equip_id INT, attack_power REAL)");
      exec(db, "CREATE TABLE equipment_instance_status(instance_id INT, kind TEXT, status_key TEXT, value REAL, source TEXT)");
      exec(db, "CREATE TABLE equipment_level_status(level INT, status_key TEXT, factor REAL)");
      exec(db, "INSERT INTO equipment_level_status VALUES(40,'AttackPower',1.0),(40,'Critical',1.0)");
      exec(db, "INSERT INTO game_character VALUES(1, 50000)");
      exec(db, "INSERT INTO ItemInfo VALUES"
          + "(1,'Sword_Reforge','EQUIPMENT_TAB','MAIN_WEAPON','40',100.0,'true',NULL,NULL,'','','','','','',''),"
          + "(2,'Catalyst_Reforge','CONSUME_TAB','','40',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','ALL','(0,0)','(0,0)','(0,0)')");
      exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
          + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice) VALUES"
          + "(10,1,0,0,6001,1,'Sword_Reforge',1,'RARE',100.0,1,0,0,'p3:SDB-identify'),"
          + "(20,1,1,0,7001,1,'Catalyst_Reforge',2,'RARE',0.0,3,0,1,NULL),"
          + "(21,1,2,1,0,0,'Catalyst_Reforge',2,'RARE',0.0,2,0,1,NULL),"
          + "(22,1,3,2,7002,1,'Catalyst_Reforge',2,'RARE',0.0,2,0,1,NULL),"
          + "(23,1,4,3,7003,1,'Catalyst_Spoof',2,'RARE',0.0,2,0,1,NULL)");
      exec(db, "INSERT INTO equipment_instance_status VALUES(10,'STATUS','AttackPower',15.0,'p3:SDB-identify')");

      var service = new RepairAndOptionService(db, res);
      long goodUid = (1L << 32) | 7001L;
      service.identify(1L, 10L, 20L, 101L);
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=20") == 2,
          "0xDAFF reforge must decrement catalyst stack by 1");
      check(queryLong(db, "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=" + 0xDAFF) == 1,
          "0xDAFF reforge must record reason_opcode=0xDAFF in economy_ledger_tx");
      check(queryLong(db, "SELECT count(*) FROM economy_double_entry_journal WHERE reason_opcode=" + 0xDAFF
          + " AND asset_type='ITEM:Catalyst_Reforge' AND item_uid=" + goodUid) == 2,
          "0xDAFF reforge must write double-entry journal rows with reason_opcode=0xDAFF");
      check(queryLong(db, "SELECT balance_after FROM economy_double_entry_journal WHERE reason_opcode=" + 0xDAFF
          + " AND side=-1") == 2, "0xDAFF debit entry must record remaining stack=2");

      service.reassignNative(1L, 10L, 20L, 202L);
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=20") == 1,
          "0xCA0C reassignNative must decrement catalyst stack by 1");
      check(queryLong(db, "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=" + 0xCA0C) == 1,
          "0xCA0C reassignNative must record reason_opcode=0xCA0C in economy_ledger_tx");
      check(queryLong(db, "SELECT count(*) FROM economy_double_entry_journal WHERE reason_opcode=" + 0xCA0C
          + " AND asset_type='ITEM:Catalyst_Reforge' AND item_uid=" + goodUid) == 2,
          "0xCA0C reassignNative must write double-entry journal rows with reason_opcode=0xCA0C");

      long txCountBefore = queryLong(db, "SELECT count(*) FROM economy_ledger_tx");
      String statsBefore = queryEquipmentStatusSnapshot(db, 10L);
      assertReforgeRejected(db, service, 21L, 303L, 2, txCountBefore, statsBefore, "zero item_serial catalyst");

      long escrowUid = (1L << 32) | 7002L;
      exec(db, "INSERT INTO economy_auction_escrow VALUES(1,1," + escrowUid
          + ",'Catalyst_Reforge',1,100,999999999,2,'RARE',0.0," + escrowUid + ",1,2)");
      assertReforgeRejected(db, service, 22L, 404L, 2, txCountBefore, statsBefore, "auction escrow conflict catalyst");
      assertReforgeRejected(db, service, 23L, 505L, 2, txCountBefore, statsBefore, "item_row_id/item_id mismatch catalyst");
      System.out.println("PASS 0xDAFF/0xCA0C ReforgeCatalystJournal double-entry & invalid serial/escrow/mismatch rollback");
    } finally {
      Files.deleteIfExists(dbPath);
    }
  }

  private static void testProgressionExpiryAndDisassembleHardening(Path tempDir) throws Exception {
    testEnhanceExpiryGuards(tempDir);
    testDisassembleHardening(tempDir);
    testCraftingExpiryAndOrphanCleanup(tempDir);
    testRepairCatalystAndIdentifyMaterialExpiry(tempDir);
    System.out.println("PASS progression expire_time enforcement & disassemble/craft hardening");
  }

  private static void testEnhanceExpiryGuards(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("enhance-expiry.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INT)");
      exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, EquipInfo_EquipPart TEXT, EnhanceInfo_Enable TEXT, ItemLevel TEXT)");
      exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, stack_count INT, equipped INT, tab INT, enhance_level INT DEFAULT 0, expire_time TEXT)");
      exec(db, "CREATE TABLE solo_enhance_blessing(instance_id INT PRIMARY KEY, character_id INT, misses INT)");
      exec(db, "INSERT INTO game_character VALUES(1, 500000)");
      exec(db, "INSERT INTO ItemInfo VALUES"
          + "(1,'Sword_Perm','EQUIPMENT_TAB','MAIN_WEAPON','true','40'),"
          + "(2,'Sword_Timed','EQUIPMENT_TAB','MAIN_WEAPON','true','40'),"
          + "(5,'Event_Bind_EnhanceStone','CONSUME_TAB','','','18'),"
          + "(7,'Enhance_DestroyShiled_All_7Days_Bind','CONSUME_TAB','','','40')");
      exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,stack_count,equipped,tab,enhance_level,expire_time) VALUES"
          + "(10,1,0,0,8001,0,'Sword_Perm',1,1,0,0,12,NULL),"
          + "(11,1,1,1,8002,0,'Sword_Timed',2,1,0,0,12,'2020-01-01 00:00:00'),"
          + "(12,1,2,2,8003,0,'Sword_Timed',2,1,0,0,1,'2099-01-01 00:00:00'),"
          + "(14,1,4,4,8004,0,'Event_Bind_EnhanceStone',5,10,0,1,0,NULL),"
          + "(15,1,5,5,8005,0,'Event_Bind_EnhanceStone',5,10,0,1,0,'2020-01-01 00:00:00'),"
          + "(16,1,6,6,8006,0,'Event_Bind_EnhanceStone',5,10,0,1,0,'2099-01-01 00:00:00'),"
          + "(17,1,7,7,8007,0,'Enhance_DestroyShiled_All_7Days_Bind',7,2,0,1,0,'2020-01-01 00:00:00'),"
          + "(18,1,8,8,8008,0,'Enhance_DestroyShiled_All_7Days_Bind',7,2,0,1,0,'2099-01-01 00:00:00')");
      var svc = new org.jfzr.balance.EnhanceService(db, new FixedRng(0));
      long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
      expectIllegalArg(() -> {
        try { svc.apply(1, 0, 1, 4, org.jfzr.balance.EnhanceService.MATERIAL); }
        catch (java.sql.SQLException ex) { throw new AssertionError(ex); }
      }, "expired weapon rejected in EnhanceService");
      expectIllegalArg(() -> {
        try { svc.apply(1, 0, 0, 5, org.jfzr.balance.EnhanceService.MATERIAL); }
        catch (java.sql.SQLException ex) { throw new AssertionError(ex); }
      }, "expired stone rejected in EnhanceService");
      expectIllegalArg(() -> {
        try {
          EnhanceSync.applyWithRunes(db, 1, 0, 1, 4, org.jfzr.balance.EnhanceService.MATERIAL,
              Map.of(), false, new FixedRng(0), List.of());
        } catch (java.sql.SQLException ex) { throw new AssertionError(ex); }
      }, "expired weapon rejected in RuneEnhancement");
      expectIllegalArg(() -> {
        try {
          EnhanceSync.applyWithRunes(db, 1, 0, 0, 5, org.jfzr.balance.EnhanceService.MATERIAL,
              Map.of(), false, new FixedRng(0), List.of());
        } catch (java.sql.SQLException ex) { throw new AssertionError(ex); }
      }, "expired stone rejected in RuneEnhancement");
      expectIllegalArg(() -> {
        try {
          EnhanceSync.applyWithRunes(db, 1, 0, 0, 4, org.jfzr.balance.EnhanceService.MATERIAL,
              Map.of(7, 1), true, new FixedRng(9999), List.of());
        } catch (java.sql.SQLException ex) { throw new AssertionError(ex); }
      }, "expired 7-day protection scroll must be rejected atomically");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore
          && queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=10") == 12
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14") == 10
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=17") == 2,
          "rejected expired enhance attempts must roll back gold, stone, scroll, and level");
      var validProt = EnhanceSync.applyWithRunes(
          db, 1, 0, 0, 4, org.jfzr.balance.EnhanceService.MATERIAL,
          Map.of(8, 1), true, new FixedRng(9999), List.of());
      check(!validProt.attempt().improved() && validProt.protectedApplied() && !validProt.downgraded()
          && validProt.attempt().level() == 12
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=18") == 2,
          "unexpired 7-day protection scroll is accepted without wasting stack in solo mode");
      var validTimed = svc.apply(1, 0, 2, 6, org.jfzr.balance.EnhanceService.MATERIAL);
      check(validTimed.improved() && validTimed.level() == 2
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=16") == 9,
          "unexpired timed weapon and stone must enhance normally");
    } finally {
      Files.deleteIfExists(dbPath);
    }
  }

  private static void testDisassembleHardening(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("disassemble-hardening.db");
    Path res = tempDir.resolve("disasm-res");
    Path formulaDir = res.resolve("Common/Script/Formula");
    Files.createDirectories(formulaDir);
    Files.writeString(formulaDir.resolve("PriceTable.lua"), "-- empty\n");
    Files.writeString(formulaDir.resolve("GetPrice.lua"), "function GetSellPrice(l, g) return 100 end\n");
    Files.writeString(formulaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l, g) return 100 end\n");
    Files.writeString(formulaDir.resolve("GetDisassembleOutputId.lua"), "function GetDisassembleOutputId(l, g) return 'Break_Test' end\n");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INT, gold INT)");
      exec(db, "CREATE TABLE character_inventory_expansion(character_id INT, paid_expand_level INT)");
      exec(db, "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
      exec(db, "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
      exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL, EquipInfo_EquipPart TEXT, ItemLevel TEXT, Disassemblable TEXT)");
      exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, enhance_level INT DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      exec(db, "CREATE TABLE character_equipment(character_id INT, slot TEXT, instance_id INT)");
      exec(db, "CREATE TABLE p3_worn(character_id INT, tab INT, slot INT, instance INT)");
      exec(db, "CREATE TABLE equipment_instance_status(instance_id INT, kind TEXT, status_key TEXT, value REAL, source TEXT)");
      exec(db, "CREATE TABLE solo_enhance_blessing(instance_id INT PRIMARY KEY, character_id INT, misses INT)");
      exec(db, "CREATE TABLE character_item_enchants(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, inventory_id INT, slot_index INT, enchant_id TEXT)");
      exec(db, "CREATE TABLE p12_item_jewel_sockets(character_id INT, item_row_id INT, socket_count INT, PRIMARY KEY(character_id, item_row_id))");
      exec(db, "CREATE TABLE ItemDisassemblyInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
      exec(db, "CREATE TABLE DisassemblyOutput(row_id INTEGER PRIMARY KEY, _parent_row_id INT, _parent_table TEXT, _ordinal INT, ItemId TEXT, QuantityRange TEXT)");
      exec(db, "INSERT INTO game_character VALUES(1, 40, 50000)");
      exec(db, "INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      exec(db, "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')");
      exec(db, "INSERT INTO ItemInfo VALUES"
          + "(1,'Sword_Disasm','EQUIPMENT_TAB',1,0,'RARE',100.0,'MAIN_WEAPON','40','true'),"
          + "(2,'Material_Ore','MATERIAL_TAB',99,0,'LOW',0.0,'','10','false'),"
          + "(3,'Event_Bind_EnhanceStone','CONSUME_TAB',99,0,'MIDDLE',0.0,'','18','false')");
      exec(db, "INSERT INTO ItemDisassemblyInfo VALUES(1,'Break_Test')");
      exec(db, "INSERT INTO DisassemblyOutput VALUES(1,1,'ItemDisassemblyInfo',1,'Material_Ore','(2,2)')");
      exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,expire_time) VALUES"
          + "(101,1,0,0,9001,0,'Sword_Disasm',1,'RARE',100.0,1,0,0,0,'2020-01-01 00:00:00'),"
          + "(102,1,1,1,9002,0,'Sword_Disasm',1,'RARE',100.0,1,0,1,0,NULL),"
          + "(103,1,2,2,9003,0,'Sword_Disasm',1,'RARE',100.0,1,0,0,0,NULL),"
          + "(104,1,3,3,9004,0,'Sword_Disasm',1,'RARE',100.0,1,0,0,0,NULL),"
          + "(105,1,4,4,9005,0,'Sword_Disasm',1,'RARE',100.0,1,0,0,0,'2099-01-01 00:00:00')");
      exec(db, "INSERT INTO p3_worn VALUES(1, 0, 1, 103)");
      exec(db, "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id) VALUES(1,104,0,'Enchant_Attack_Rare')");
      exec(db, "INSERT INTO p12_item_jewel_sockets VALUES(1,104,2)");
      var svc = new DisassembleService(db, new SalvageFormulas(res), new Random(1));
      long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
      expectIllegalArg(() -> {
        try { svc.execute(1L, List.of(new DisassembleService.Slot(0, 0))); }
        catch (IllegalArgumentException ex) { throw ex; }
        catch (Exception ex) { throw new AssertionError(ex); }
      }, "expired equipment must be rejected by DisassembleService");
      expectIllegalArg(() -> {
        try { svc.execute(1L, List.of(new DisassembleService.Slot(1, 1))); }
        catch (IllegalArgumentException ex) { throw ex; }
        catch (Exception ex) { throw new AssertionError(ex); }
      }, "cross-tab misplaced equipment must be rejected by DisassembleService");
      expectIllegalArg(() -> {
        try { svc.execute(1L, List.of(new DisassembleService.Slot(0, 2))); }
        catch (IllegalArgumentException ex) { throw ex; }
        catch (Exception ex) { throw new AssertionError(ex); }
      }, "p3_worn referenced equipment must be rejected by DisassembleService");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore
          && queryLong(db, "SELECT count(*) FROM character_inventory WHERE id IN (101,102,103)") == 3,
          "rejected disassemble calls must preserve gold and equipment");
      svc.execute(1L, List.of(new DisassembleService.Slot(0, 3), new DisassembleService.Slot(0, 4)));
      check(queryLong(db, "SELECT count(*) FROM character_inventory WHERE id IN (104,105)") == 0
          && queryLong(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=104") == 0
          && queryLong(db, "SELECT count(*) FROM p12_item_jewel_sockets WHERE character_id=1 AND item_row_id=104") == 0
          && queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE item_id='Material_Ore'") == 4,
          "normal and unexpired disassemble must grant outputs and delete enchant/jewel orphans");
    } finally {
      Files.deleteIfExists(dbPath);
    }
  }

  private static void testCraftingExpiryAndOrphanCleanup(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("craft-expiry.db");
    Path res = tempDir.resolve("craft-expiry-res");
    Path dbDir = res.resolve("Common/Database");
    Files.createDirectories(dbDir);
    Files.writeString(dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><MaxCraftAndBuyCount value=\"10\"/></item></root>");
    Files.writeString(dbDir.resolve("ShopInfoList.xml"),
        "<root><list><item value=\"/Database/ShopExpiry.xml\"/></list></root>");
    Files.writeString(dbDir.resolve("ShopExpiry.xml"),
        "<root><list><item><Id type=\"wstring\" value=\"SHOP_EXPIRY\"/><CraftItems type=\"array\">"
            + "<item><key type=\"int\" value=\"1\"/><value type=\"Apple::Sdb::ShopInfo::CraftItem\">"
            + "<OutputItemId value=\"Event_Bind_EnhanceStone\"/><OutputItemStackCount value=\"1\"/>"
            + "<RequiredGold value=\"100\"/><RequiredLevelRange value=\"(0, 100)\"/>"
            + "<RequiredTierAttackPowerRange value=\"(0, 1000)\"/>"
            + "<RequiredItems type=\"associative_array\"><item>"
            + "<key value=\"Material_Ore\"/><value value=\"2\"/></item></RequiredItems>"
            + "</value></item>"
            + "<item><key type=\"int\" value=\"2\"/><value type=\"Apple::Sdb::ShopInfo::CraftItem\">"
            + "<OutputItemId value=\"Event_Bind_EnhanceStone\"/><OutputItemStackCount value=\"1\"/>"
            + "<RequiredGold value=\"100\"/><RequiredLevelRange value=\"(0, 100)\"/>"
            + "<RequiredTierAttackPowerRange value=\"(0, 1000)\"/>"
            + "<RequiredItems type=\"associative_array\"><item>"
            + "<key value=\"Sword_CraftIn\"/><value value=\"1\"/></item></RequiredItems>"
            + "</value></item></CraftItems></item></list></root>");
    try (Database db = new Database(dbPath.toString())) {
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INT, gold INT)");
      exec(db, "CREATE TABLE character_inventory_expansion(character_id INT, paid_expand_level INT)");
      exec(db, "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
      exec(db, "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
      exec(db, "CREATE TABLE FixedNpcInfo(Id TEXT, Shop_table TEXT, Shop_row_id INT)");
      exec(db, "CREATE TABLE ShopInfo(row_id INT, Id TEXT, IsCanonical INT)");
      exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL)");
      exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, enhance_level INT DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      exec(db, "CREATE TABLE equipment_instance_status(instance_id INT)");
      exec(db, "CREATE TABLE solo_enhance_blessing(instance_id INT PRIMARY KEY, character_id INT, misses INT)");
      exec(db, "CREATE TABLE character_item_enchants(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, inventory_id INT, slot_index INT, enchant_id TEXT)");
      exec(db, "CREATE TABLE p12_item_jewel_sockets(character_id INT, item_row_id INT, socket_count INT, PRIMARY KEY(character_id, item_row_id))");
      exec(db, "CREATE TABLE p12_item_star_engrave(character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, star_level INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, item_row_id))");
      exec(db, "CREATE TABLE p12_item_star_engrave_pieces(character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, piece_slot INTEGER NOT NULL, active INTEGER NOT NULL DEFAULT 0, attempt_count INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, item_row_id, piece_slot))");
      exec(db, "CREATE TABLE p12_base_status_state(character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, base_status_id TEXT NOT NULL, current_value REAL NOT NULL DEFAULT 0, increase_steps INTEGER NOT NULL DEFAULT 0, override_count INTEGER NOT NULL DEFAULT 0, block_expiration_ms INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, instance_id))");
      exec(db, "CREATE TABLE p12_dice_reforge_state(character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, option_slot INTEGER NOT NULL, event_option_id TEXT NOT NULL, reforge_count INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, instance_id, option_slot))");
      exec(db, "INSERT INTO game_character VALUES(1, 40, 50000)");
      exec(db, "INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      exec(db, "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')");
      exec(db, "INSERT INTO FixedNpcInfo VALUES('NPC_Smith','ShopInfo',1)");
      exec(db, "INSERT INTO ShopInfo VALUES(1,'SHOP_EXPIRY',1)");
      exec(db, "INSERT INTO ItemInfo VALUES"
          + "(1,'Sword_CraftIn','EQUIPMENT_TAB',1,0,'RARE',100.0),"
          + "(2,'Material_Ore','MATERIAL_TAB',99,0,'LOW',0.0),"
          + "(3,'Event_Bind_EnhanceStone','CONSUME_TAB',99,0,'MIDDLE',0.0)");
      exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,expire_time) VALUES"
          + "(201,1,0,0,9101,0,'Material_Ore',2,'LOW',0.0,5,0,3,'2020-01-01 00:00:00'),"
          + "(202,1,0,0,9102,0,'Sword_CraftIn',1,'RARE',100.0,1,0,0,NULL),"
          + "(204,1,1,1,9104,0,'Sword_CraftIn',1,'RARE',100.0,1,0,0,NULL)");
      exec(db, "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id) VALUES(1,202,0,'Enchant_Attack_Rare'),(1,204,0,'Enchant_Attack_Sibling')");
      exec(db, "INSERT INTO p12_item_jewel_sockets VALUES(1,202,1),(1,204,2)");
      exec(db, "INSERT INTO p12_item_star_engrave VALUES(1,202,4,1700000200),(1,204,5,1700000200)");
      exec(db, "INSERT INTO p12_item_star_engrave_pieces VALUES(1,202,0,1,3,1700000201),(1,204,0,1,2,1700000201)");
      exec(db, "INSERT INTO p12_base_status_state VALUES(1,202,'BASE_ATK',88.5,2,1,0,1700000202),(1,204,'BASE_ATK',99.0,3,1,0,1700000202)");
      exec(db, "INSERT INTO p12_dice_reforge_state VALUES(1,202,0,'DICE_OPT_1',2,1700000203),(1,204,0,'DICE_OPT_2',1,1700000203)");
      CraftingService crafting = new CraftingService(db, res);
      long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
      expectIllegalArg(() -> {
        try { crafting.craft(1, "NPC_Smith", 1, 1, 0.0); }
        catch (IllegalArgumentException ex) { throw ex; }
        catch (Exception ex) { throw new AssertionError(ex); }
      }, "expired crafting material must be rejected");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=201") == 5,
          "expired material craft rejection must roll back gold and stack");
      exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,expire_time) VALUES"
          + "(203,1,1,1,9103,0,'Material_Ore',2,'LOW',0.0,2,0,3,'2099-01-01 00:00:00')");
      crafting.craft(1, "NPC_Smith", 1, 1, 0.0);
      check(queryLong(db, "SELECT count(*) FROM character_inventory WHERE id=203") == 0
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=201") == 5,
          "craft must consume unexpired material and leave expired stack untouched");
      crafting.craft(1, "NPC_Smith", 2, 1, 0.0);
      check(queryLong(db, "SELECT count(*) FROM character_inventory WHERE id=202") == 0
          && queryLong(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=202") == 0
          && queryLong(db, "SELECT count(*) FROM p12_item_jewel_sockets WHERE character_id=1 AND item_row_id=202") == 0
          && queryLong(db, "SELECT count(*) FROM p12_item_star_engrave WHERE character_id=1 AND item_row_id=202") == 0
          && queryLong(db, "SELECT count(*) FROM p12_item_star_engrave_pieces WHERE character_id=1 AND item_row_id=202") == 0
          && queryLong(db, "SELECT count(*) FROM p12_base_status_state WHERE character_id=1 AND instance_id=202") == 0
          && queryLong(db, "SELECT count(*) FROM p12_dice_reforge_state WHERE character_id=1 AND instance_id=202") == 0,
          "合成消耗装备后必须清理附魔及全部五张 P12 扩展表孤儿记录");
      check(queryLong(db, "SELECT count(*) FROM character_inventory WHERE id=204") == 1
          && queryLong(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=204") == 1
          && queryLong(db, "SELECT count(*) FROM p12_item_jewel_sockets WHERE character_id=1 AND item_row_id=204") == 1
          && queryLong(db, "SELECT count(*) FROM p12_item_star_engrave WHERE character_id=1 AND item_row_id=204") == 1
          && queryLong(db, "SELECT count(*) FROM p12_item_star_engrave_pieces WHERE character_id=1 AND item_row_id=204") == 1
          && queryLong(db, "SELECT count(*) FROM p12_base_status_state WHERE character_id=1 AND instance_id=204") == 1
          && queryLong(db, "SELECT count(*) FROM p12_dice_reforge_state WHERE character_id=1 AND instance_id=204") == 1,
          "合成清理不得误删同角色未消耗伴生装备的附魔及 P12 扩展表记录");
    } finally {
      Files.deleteIfExists(dbPath);
    }
  }

  private static void testRepairCatalystAndIdentifyMaterialExpiry(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("reforge-expiry.db");
    Path res = writeReforgeFixtureResources(tempDir);
    Files.writeString(res.resolve("Common/Database/Item/IdentifyUnsealCostInfo.xml"),
        "<root><item><IdentifyCost type=\"array\"><item><CostType value=\"IDENTIFY\"/>"
            + "<Grade value=\"RARE\"/><LevelRange value=\"(1, 100)\"/><Gold value=\"100\"/>"
            + "<Materials type=\"associative_array\"><item><key value=\"Material_Ore\"/><value value=\"1\"/></item></Materials>"
            + "</item></IdentifyCost></item></root>");
    try (Database db = new Database(dbPath.toString())) {
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INT)");
      exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
          + "EquipInfo_EquipPart TEXT, ItemLevel TEXT, EquipInfo_MaxDurability REAL, "
          + "EquipInfo_Identified TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, "
          + "EquipInfo_SpecificIdentifyTableId TEXT, UsableInfo_UseEffect TEXT, "
          + "UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT, "
          + "UsableInfo_TargetLimitGrade TEXT, UsableInfo_TargetLimitItemLevel TEXT, UsableInfo_LimitLevel TEXT)");
      exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, "
          + "slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
          + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, option_choice TEXT, expire_time TEXT)");
      exec(db, "CREATE TABLE character_equipment(character_id INT, slot TEXT, instance_id INT)");
      exec(db, "CREATE TABLE item_detail(equip_id INT, attack_power REAL)");
      exec(db, "CREATE TABLE equipment_instance_status(instance_id INT, kind TEXT, status_key TEXT, value REAL, source TEXT)");
      exec(db, "CREATE TABLE equipment_level_status(level INT, status_key TEXT, factor REAL)");
      exec(db, "INSERT INTO equipment_level_status VALUES(40,'AttackPower',1.0),(40,'Critical',1.0)");
      exec(db, "INSERT INTO game_character VALUES(1, 50000)");
      exec(db, "INSERT INTO ItemInfo VALUES"
          + "(1,'Sword_Reforge','EQUIPMENT_TAB','MAIN_WEAPON','40',100.0,'true',NULL,NULL,'','','','','','',''),"
          + "(2,'Catalyst_Reforge','CONSUME_TAB','','40',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','ALL','(0,0)','(0,0)','(0,0)'),"
          + "(3,'Sword_Unid','EQUIPMENT_TAB','MAIN_WEAPON','40',100.0,'false',NULL,NULL,'','','','','','',''),"
          + "(4,'Material_Ore','MATERIAL_TAB','','10',0.0,'',NULL,NULL,'','','','','','','')");
      exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
          + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,expire_time) VALUES"
          + "(10,1,0,0,6101,1,'Sword_Reforge',1,'RARE',100.0,1,0,0,'p3:SDB-identify',NULL),"
          + "(11,1,1,1,6102,1,'Sword_Unid',3,'RARE',100.0,1,0,0,NULL,NULL),"
          + "(12,1,2,2,6103,1,'Sword_Unid',3,'RARE',50.0,1,0,0,NULL,'2020-01-01 00:00:00'),"
          + "(13,1,3,3,6104,1,'Sword_Reforge',1,'RARE',50.0,1,0,0,'p3:SDB-identify','2099-01-01 00:00:00'),"
          + "(20,1,0,0,7101,1,'Catalyst_Reforge',2,'RARE',0.0,2,0,1,NULL,'2020-01-01 00:00:00'),"
          + "(21,1,1,1,7102,1,'Catalyst_Reforge',2,'RARE',0.0,2,0,1,NULL,'2099-01-01 00:00:00'),"
          + "(30,1,0,0,7103,1,'Material_Ore',4,'LOW',0.0,3,0,3,NULL,'2020-01-01 00:00:00')");
      exec(db, "INSERT INTO equipment_instance_status VALUES(10,'STATUS','AttackPower',15.0,'p3:SDB-identify')");
      var service = new RepairAndOptionService(db, res);
      String statsBefore = queryEquipmentStatusSnapshot(db, 10L);
      expectIllegalArg(() -> {
        try { service.identify(1L, 10L, 20L, 101L); }
        catch (IllegalArgumentException ex) { throw ex; }
        catch (Exception ex) { throw new AssertionError(ex); }
      }, "expired reforge catalyst must be rejected");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=20") == 2
          && statsBefore.equals(queryEquipmentStatusSnapshot(db, 10L)),
          "expired catalyst rejection must preserve stack and options");
      service.identify(1L, 10L, 21L, 102L);
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=21") == 1,
          "unexpired reforge catalyst must succeed");
      expectIllegalArg(() -> {
        try { service.identifyBag(1L, 0, 1, 103L); }
        catch (IllegalArgumentException ex) { throw ex; }
        catch (Exception ex) { throw new AssertionError(ex); }
      }, "expired identify material must be rejected");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=30") == 3,
          "expired identify material rejection must preserve stack");
      exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
          + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,expire_time) VALUES"
          + "(31,1,1,1,7104,1,'Material_Ore',4,'LOW',0.0,1,0,3,NULL,'2099-01-01 00:00:00')");
      service.identifyBag(1L, 0, 1, 104L);
      check(queryLong(db, "SELECT count(*) FROM character_inventory WHERE id=31") == 0
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=30") == 3,
          "unexpired identify material must be consumed while expired stack stays untouched");
      long goldBeforeRepair = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
      expectIllegalArg(() -> {
        try { service.repair(1L, 12L); }
        catch (IllegalArgumentException ex) { throw ex; }
        catch (Exception ex) { throw new AssertionError(ex); }
      }, "expired damaged equipment must be rejected by repair");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBeforeRepair
          && queryLong(db, "SELECT CAST(durability AS INTEGER) FROM character_inventory WHERE id=12") == 50,
          "rejected expired repair must preserve gold and durability");
      var mixedRepair = service.repairAll(1L);
      check(mixedRepair.repaired().size() == 1 && mixedRepair.repaired().get(0).id() == 13L
          && queryLong(db, "SELECT CAST(durability AS INTEGER) FROM character_inventory WHERE id=13") == 100
          && queryLong(db, "SELECT CAST(durability AS INTEGER) FROM character_inventory WHERE id=12") == 50,
          "repairAll must repair unexpired damaged gear and skip expired gear");
      long goldAfterMixed = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
      var onlyExpiredRepair = service.repairAll(1L);
      check(onlyExpiredRepair.repaired().isEmpty() && onlyExpiredRepair.fee() == 0
          && queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldAfterMixed
          && queryLong(db, "SELECT CAST(durability AS INTEGER) FROM character_inventory WHERE id=12") == 50,
          "repairAll with only expired damaged gear must charge 0 gold and leave durability unchanged");
      exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
          + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,expire_time) VALUES"
          + "(32,1,2,2,7105,1,'Material_Ore',4,'LOW',0.0,1,0,3,NULL,'2099-01-01 00:00:00')");
      expectIllegalArg(() -> {
        try { service.identifyBag(1L, 0, 2, 105L); }
        catch (IllegalArgumentException ex) { throw ex; }
        catch (Exception ex) { throw new AssertionError(ex); }
      }, "expired equipment must be rejected by identifyBag");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=32") == 1,
          "expired identifyBag rejection must preserve valid identify material");
    } finally {
      Files.deleteIfExists(dbPath);
    }
  }

  private static void assertJournalRejected(
      Database db, FeatureDb.InvRow row, String label) throws Exception {
    boolean rejected = false;
    try (Connection conn = db.open()) {
      ReforgeCatalystJournal.begin(conn, 1L, row, 0xDAFF);
    } catch (IllegalArgumentException | P12WaveStateDao.BusinessRejectionException expected) {
      rejected = true;
    }
    check(rejected, label + " 必须被 ReforgeCatalystJournal 拒绝");
  }

  private static void testReforgeBagTxAndConsumeTabGuards(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("reforge-bag-tx-guards.db");
    Path res = writeReforgeFixtureResources(tempDir);
    SoloBalance solo = SoloBalance.from(new Properties());
    try (Database db = new Database(dbPath.toString(), solo)) {
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INT)");
      exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
          + "EquipInfo_EquipPart TEXT, ItemLevel TEXT, EquipInfo_MaxDurability REAL, "
          + "EquipInfo_Identified TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, "
          + "EquipInfo_SpecificIdentifyTableId TEXT, UsableInfo_UseEffect TEXT, "
          + "UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT, "
          + "UsableInfo_TargetLimitGrade TEXT, UsableInfo_TargetLimitItemLevel TEXT, UsableInfo_LimitLevel TEXT)");
      exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, "
          + "slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
          + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, "
          + "option_choice TEXT, expire_time TEXT)");
      exec(db, "CREATE TABLE character_equipment(character_id INT, slot TEXT, instance_id INT)");
      exec(db, "CREATE TABLE item_detail(equip_id INT, attack_power REAL)");
      exec(db, "CREATE TABLE equipment_instance_status(instance_id INT, kind TEXT, status_key TEXT, value REAL, source TEXT)");
      exec(db, "CREATE TABLE equipment_level_status(level INT, status_key TEXT, factor REAL)");
      exec(db, "INSERT INTO equipment_level_status VALUES(40,'AttackPower',1.0),(40,'Critical',1.0)");
      exec(db, "INSERT INTO game_character VALUES(1, 50000)");
      exec(db, "INSERT INTO ItemInfo VALUES"
          + "(1,'Sword_Reforge','EQUIPMENT_TAB','MAIN_WEAPON','40',100.0,'true',NULL,NULL,'','','','','','',''),"
          + "(2,'Catalyst_Reforge','CONSUME_TAB','','40',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','ALL','(0,0)','(0,0)','(0,0)')");
      exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
          + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,expire_time) VALUES"
          + "(10,1,0,0,6201,1,'Sword_Reforge',1,'RARE',100.0,1,0,0,'p3:SDB-identify',NULL),"
          + "(12,1,1,-1,6202,1,'Sword_Reforge',1,'RARE',100.0,1,1,0,'p3:SDB-identify',NULL),"
          + "(20,1,2,2,7201,1,'Catalyst_Reforge',2,'RARE',0.0,2,0,0,NULL,'2099-01-01 00:00:00'),"
          + "(21,1,3,0,7202,1,'Catalyst_Reforge',2,'RARE',0.0,2,0,1,NULL,'2020-01-01 00:00:00'),"
          + "(22,1,4,1,7203,1,'Catalyst_Reforge',2,'RARE',0.0,2,0,1,NULL,'2099-01-01 00:00:00')");
      exec(db, "INSERT INTO character_equipment VALUES(1,'MAIN_WEAPON',12)");
      exec(db, "INSERT INTO equipment_instance_status VALUES"
          + "(10,'STATUS','AttackPower',15.0,'p3:SDB-identify'),"
          + "(12,'STATUS','AttackPower',18.0,'p3:SDB-identify')");

      var service = new RepairAndOptionService(db, res);
      String stats10Before = queryEquipmentStatusSnapshot(db, 10L);
      String stats12Before = queryEquipmentStatusSnapshot(db, 12L);

      // 1. 非消耗页签(tab=0)催化剂必须被洗练与重铸账本同时拒绝
      expectIllegalArg(() -> {
        try { service.identify(1L, 10L, 20L, 11L); }
        catch (IllegalArgumentException ex) { throw ex; }
        catch (Exception ex) { throw new AssertionError(ex); }
      }, "tab=0 催化剂显式洗练必须被拒绝");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=20") == 2
          && stats10Before.equals(queryEquipmentStatusSnapshot(db, 10L))
          && queryLong(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='economy_ledger_tx'") == 0,
          "tab=0 催化剂拒绝后数量、词条与账本必须完整回滚");
      assertJournalRejected(db,
          new FeatureDb.InvRow(20L, 2, 0, 2L, "Catalyst_Reforge", 2, false, null),
          "tab=0 催化剂");
      assertJournalRejected(db,
          new FeatureDb.InvRow(21L, 0, 1, 2L, "Catalyst_Reforge", 2, false, null),
          "已过期催化剂");

      // 2. 按物品标识洗练跳过更早过期行(slot=0)与非消耗页签行(tab=0)，命中合法消耗页签行(slot=1)
      var reid = service.reidentifyBag(1L, 0, 0, null, "Catalyst_Reforge", 12L);
      check(reid.instance() == 10L
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=20") == 2
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=21") == 2
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=22") == 1
          && queryLong(db, "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=" + 0xDAFF) == 1,
          "按 itemId 洗练必须跳过过期行与非消耗页签行并扣减合法消耗页签催化剂");

      // 按消耗页签槽位重洗固有属性成功
      var reassign = service.reassignNativeBag(1L, 0, 0, 1, null, 13L);
      check(reassign.instance() == 10L
          && queryLong(db, "SELECT count(*) FROM character_inventory WHERE id=22") == 0
          && queryLong(db, "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=" + 0xCA0C) == 1,
          "按消耗页签槽位重洗必须扣光最后一枚催化剂并记录 0xCA0C 账本");

      // 3. 已穿戴装备与槽位变更装备必须被事务拒绝且不扣料、不改词条
      exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
          + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,expire_time) VALUES"
          + "(23,1,5,2,7204,1,'Catalyst_Reforge',2,'RARE',0.0,2,0,1,NULL,'2099-01-01 00:00:00')");
      String stats10AfterReforge = queryEquipmentStatusSnapshot(db, 10L);
      long txBeforeRejects = queryLong(db, "SELECT count(*) FROM economy_ledger_tx");

      expectIllegalArg(() -> {
        try { service.identify(1L, 12L, 23L, 14L); }
        catch (IllegalArgumentException ex) { throw ex; }
        catch (Exception ex) { throw new AssertionError(ex); }
      }, "已穿戴装备显式洗练必须被拒绝");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=23") == 2
          && stats12Before.equals(queryEquipmentStatusSnapshot(db, 12L))
          && queryLong(db, "SELECT count(*) FROM economy_ledger_tx") == txBeforeRejects,
          "已穿戴装备拒绝后必须保持催化剂与词条不变");

      exec(db, "UPDATE character_inventory SET slot_index=5 WHERE id=10");
      expectIllegalArg(() -> {
        try { service.reidentifyBag(1L, 0, 0, null, "Catalyst_Reforge", 15L); }
        catch (IllegalArgumentException ex) { throw ex; }
        catch (Exception ex) { throw new AssertionError(ex); }
      }, "槽位已变更目标发起洗练必须被拒绝");

      exec(db, "UPDATE character_inventory SET equipped=1 WHERE id=10");
      exec(db, "INSERT INTO character_equipment VALUES(1,'SUB_WEAPON',10)");
      expectIllegalArg(() -> {
        try { service.reidentifyBag(1L, 0, 5, null, "Catalyst_Reforge", 16L); }
        catch (IllegalArgumentException ex) { throw ex; }
        catch (Exception ex) { throw new AssertionError(ex); }
      }, "并发穿戴后按原槽位洗练必须被拒绝");
      expectIllegalArg(() -> {
        try { service.reassignNativeBag(1L, 0, 5, 2, null, 17L); }
        catch (IllegalArgumentException ex) { throw ex; }
        catch (Exception ex) { throw new AssertionError(ex); }
      }, "并发穿戴后按原槽位重洗必须被拒绝");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=23") == 2
          && stats10AfterReforge.equals(queryEquipmentStatusSnapshot(db, 10L))
          && queryLong(db, "SELECT count(*) FROM economy_ledger_tx") == txBeforeRejects,
          "移位/穿戴拒绝后必须完整回滚，催化剂与装备词条不变");
      System.out.println("PASS reforge bag atomic tx, worn/moved target rejection, expired skip & consume-tab guards");
    } finally {
      Files.deleteIfExists(dbPath);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("phase-d-reg-");
    if (runStorageCase(args, tempDir)) {
      return;
    }
    Path dbPath = tempDir.resolve("test.db");
    Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
    try {
      if (args.length == 1 && args[0].equals("--enchant-ordinary")) {
        seedBaseSchema(db);
        seedItemsAndInventory(db);
        testEnchantAndCodec(db);
        return;
      }
      org.jfzr.admin.SqliteBatchCloseRegression.check(tempDir);
      EnchantWriteReceiptCases.check(tempDir, false);
      EnchantWriteReceiptCases.check(tempDir, true);
      verifyWaveStorage(tempDir, true);
      verifyWaveStorage(tempDir, false);
      seedBaseSchema(db);
      seedItemsAndInventory(db);
      org.jfzr.feature.ProgressionReaderRegression.emptyReads(db);
      testEnchantAndCodec(db);
      testEnhanceRunes(db);
      testAlternatingEnhanceAndLedger(tempDir);
      testCrafting(db, tempDir);
      ProgressionGiftBoxesRegression.verify(db);
      testQuestExtensions(db);
      testTitleGroupSnapshot(db);
      testRewardsAndBattlePass(db);
      testReforgeCatalystJournal(tempDir);
      testProgressionExpiryAndDisassembleHardening(tempDir);
      testReforgeBagTxAndConsumeTabGuards(tempDir);
      testTradeEscrowBlocksCraftingAndDisassembly(tempDir);
      org.jfzr.feature.ProgressionReaderRegression.verifyImprintingExpiryGuards(tempDir);
      org.jfzr.feature.ProgressionReaderRegression.walletFailureAndRetry(db);
      System.out.println("ALL PHASE D1 REGRESSION CHECKS PASSED");
    } finally {
      db.close();
      EnchantService.clearDefaultDatabase();
      Files.deleteIfExists(dbPath);
    }
  }

  private static void testSoftDeletedCharacterProgressionBlocked(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("soft-delete-progression.db");
    Path res = writeReforgeFixtureResources(tempDir.resolve("soft-delete-res"));
    Path dbDir = res.resolve("Common/Database");
    Files.writeString(dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><MaxCraftAndBuyCount value=\"10\"/>"
            + "<RepairFeeRateOfEquipmentPrice value=\"0.1\"/>"
            + "<WeaponDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<ArmorDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<AccessoryDurabilityDecreasePerHit value=\"0.1\"/></item></root>");
    Files.writeString(dbDir.resolve("ShopInfoList.xml"),
        "<root><list><item value=\"/Database/ShopSoftDelete.xml\"/></list></root>");
    Files.writeString(dbDir.resolve("ShopSoftDelete.xml"),
        "<root><list><item><Id type=\"wstring\" value=\"SHOP_SD\"/><CraftItems type=\"array\">"
            + "<item><key type=\"int\" value=\"1\"/><value type=\"Apple::Sdb::ShopInfo::CraftItem\">"
            + "<OutputItemId value=\"Event_Bind_EnhanceStone\"/><OutputItemStackCount value=\"1\"/>"
            + "<RequiredGold value=\"500\"/><RequiredLevelRange value=\"(0, 100)\"/>"
            + "<RequiredTierAttackPowerRange value=\"(0, 1000)\"/>"
            + "<RequiredItems type=\"associative_array\"><item><key value=\"Material_Ore\"/><value value=\"1\"/></item></RequiredItems>"
            + "</value></item></CraftItems></item></list></root>");
    Files.writeString(dbDir.resolve("Item/IdentifyUnsealCostInfo.xml"),
        "<root><item><IdentifyCost type=\"array\"><item><CostType value=\"IDENTIFY\"/>"
            + "<Grade value=\"RARE\"/><LevelRange value=\"(1, 100)\"/><Gold value=\"100\"/>"
            + "<Materials type=\"associative_array\"><item><key value=\"Material_Ore\"/><value value=\"1\"/></item></Materials>"
            + "</item></IdentifyCost></item></root>");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INT, gold INT, delete_at TEXT)");
      exec(db, "CREATE TABLE character_inventory_expansion(character_id INT, paid_expand_level INT)");
      exec(db, "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
      exec(db, "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
      exec(db, "CREATE TABLE FixedNpcInfo(Id TEXT, Shop_table TEXT, Shop_row_id INT)");
      exec(db, "CREATE TABLE ShopInfo(row_id INT, Id TEXT, IsCanonical INT)");
      exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
          + "MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL, "
          + "EquipInfo_EquipPart TEXT, ItemLevel TEXT, UsableInfo_UseEffect TEXT, "
          + "EquipInfo_InitialEnhanceLevel TEXT, EnhanceInfo_InitialEnhanceLevel TEXT, "
          + "EnhanceInfo_Enable TEXT, EquipInfo_Identified TEXT, EquipInfo_Status_key TEXT, "
          + "EquipInfo_Status_value TEXT, EquipInfo_SpecificIdentifyTableId TEXT, "
          + "UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT, "
          + "UsableInfo_TargetLimitGrade TEXT, UsableInfo_TargetLimitItemLevel TEXT, UsableInfo_LimitLevel TEXT)");
      exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, "
          + "slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
          + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, "
          + "enhance_level INT DEFAULT 0, option_choice TEXT)");
      exec(db, "CREATE TABLE character_equipment(character_id INT, slot TEXT, instance_id INT)");
      exec(db, "CREATE TABLE solo_enhance_blessing(instance_id INT PRIMARY KEY, character_id INT, misses INT)");
      exec(db, "CREATE TABLE item_detail(equip_id INT, attack_power REAL)");
      exec(db, "CREATE TABLE equipment_instance_status(instance_id INT, kind TEXT, status_key TEXT, value REAL, source TEXT)");
      exec(db, "CREATE TABLE equipment_level_status(level INT, status_key TEXT, factor REAL)");
      exec(db, "CREATE TABLE EnchantInfo(row_id INTEGER PRIMARY KEY, Id TEXT, AvailableEquipPartInfos TEXT)");
      exec(db, "CREATE TABLE IncreaseStatus(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, IncreaseType TEXT, Value TEXT)");
      exec(db, "INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      exec(db, "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')");
      exec(db, "INSERT INTO FixedNpcInfo VALUES('NPC_Smith','ShopInfo',1)");
      exec(db, "INSERT INTO ShopInfo VALUES(1,'SHOP_SD',1)");
      exec(db, "INSERT INTO equipment_level_status VALUES(40,'AttackPower',1.0),(40,'Critical',1.0)");
      exec(db, "INSERT INTO EnchantInfo VALUES(1,'Enchant_Attack_Rare','MAIN_WEAPON')");
      exec(db, "INSERT INTO IncreaseStatus VALUES(1,'EnchantInfo','1','0','AttackPower','ADD','120.0')");
      exec(db, "INSERT INTO game_character VALUES(1, 40, 50000, NULL), (2, 40, 50000, '2026-01-01 00:00:00')");
      exec(db, "INSERT INTO ItemInfo VALUES"
          + "(1,'Sword_Test','EQUIPMENT_TAB',1,0,'RARE',100.0,'MAIN_WEAPON','40','','0','0','true','false',NULL,NULL,'',NULL,NULL,'','',''),"
          + "(2,'Event_Bind_EnhanceStone','CONSUME_TAB',99,0,'MIDDLE',0.0,'','18','','0','0','','',NULL,NULL,'',NULL,NULL,'','',''),"
          + "(3,'Event_Bind_GoldRune','CONSUME_TAB',99,0,'LEGENDARY',0.0,'','49','','0','0','','',NULL,NULL,'',NULL,NULL,'','',''),"
          + "(4,'Material_Ore','MATERIAL_TAB',99,0,'LOW',0.0,'','10','','0','0','','',NULL,NULL,'',NULL,NULL,'','',''),"
          + "(5,'Enchant_Attack_Rare','CONSUME_TAB',10,0,'RARE',0.0,'','40','ENCHANT','0','0','','',NULL,NULL,'',NULL,NULL,'','','')");
      exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) VALUES"
          + "(10,1,0,0,8001,0,'Sword_Test',1,'RARE',50.0,1,0,0,0,NULL),"
          + "(11,1,1,1,8002,0,'Event_Bind_EnhanceStone',2,'MIDDLE',0.0,5,0,1,0,NULL),"
          + "(12,1,0,0,8003,0,'Material_Ore',4,'LOW',0.0,5,0,3,0,NULL),"
          + "(13,1,2,2,8004,0,'Enchant_Attack_Rare',5,'RARE',0.0,2,0,1,0,NULL),"
          + "(20,2,0,0,8101,0,'Sword_Test',1,'RARE',50.0,1,0,0,5,NULL),"
          + "(21,2,1,1,8102,0,'Event_Bind_EnhanceStone',2,'MIDDLE',0.0,5,0,1,0,NULL),"
          + "(22,2,2,2,8103,0,'Event_Bind_GoldRune',3,'LEGENDARY',0.0,2,0,1,0,NULL),"
          + "(23,2,0,0,8104,0,'Material_Ore',4,'LOW',0.0,5,0,3,0,NULL),"
          + "(24,2,3,3,8105,0,'Enchant_Attack_Rare',5,'RARE',0.0,2,0,1,0,NULL)");
      EnchantService enchantSvc = new EnchantService(db);
      try (Connection conn = db.open()) {
        EnchantService.ensureSchema(conn);
      }
      exec(db, "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,applied_at) "
          + "VALUES(2,20,0,'Enchant_Attack_Rare','Enchant_Attack_Rare','RARE','AttackPower','ADD',120.0,0.0,1)");

      var enhanceSvc = new org.jfzr.balance.EnhanceService(db, new FixedRng(0));
      var repairSvc = new RepairAndOptionService(db, res);
      var craftSvc = new CraftingService(db, res);

      expectIllegalArg(() -> {
        try { enhanceSvc.apply(2L, 0, 0, 1, org.jfzr.balance.EnhanceService.MATERIAL); }
        catch (IllegalArgumentException ex) { throw ex; }
        catch (Exception ex) { throw new AssertionError(ex); }
      }, "soft-deleted character must be rejected by EnhanceService.apply");
      expectIllegalArg(() -> {
        try {
          EnhanceSync.applyWithRunes(db, 2L, 0, 0, 1, org.jfzr.balance.EnhanceService.MATERIAL,
              Map.of(2, 1), false, new FixedRng(0), List.of());
        } catch (IllegalArgumentException ex) { throw ex; }
        catch (Exception ex) { throw new AssertionError(ex); }
      }, "soft-deleted character must be rejected by EnhanceSync.applyWithRunes");
      expectIllegalArg(() -> {
        try { repairSvc.repairAll(2L); }
        catch (IllegalArgumentException ex) { throw ex; }
        catch (Exception ex) { throw new AssertionError(ex); }
      }, "soft-deleted character must be rejected by RepairAndOptionService.repairAll");
      expectIllegalArg(() -> {
        try { repairSvc.identify(2L, 20L, (Long) null, 77L); }
        catch (IllegalArgumentException ex) { throw ex; }
        catch (Exception ex) { throw new AssertionError(ex); }
      }, "soft-deleted character must be rejected by RepairAndOptionService.identify");
      expectIllegalArg(() -> {
        try { craftSvc.craft(2L, "NPC_Smith", 1, 1, 0.0); }
        catch (IllegalArgumentException ex) { throw ex; }
        catch (Exception ex) { throw new AssertionError(ex); }
      }, "soft-deleted character must be rejected by CraftingService.craft");
      expectIllegalArg(() -> {
        try { enchantSvc.applyEnchant(2L, 20L, 24L, 1, new Random(7)); }
        catch (IllegalArgumentException ex) { throw ex; }
        catch (Exception ex) { throw new AssertionError(ex); }
      }, "soft-deleted character must be rejected by EnchantService.applyEnchant");
      expectIllegalArg(() -> {
        try { enchantSvc.removeEnchant(2L, 20L, 0); }
        catch (IllegalArgumentException ex) { throw ex; }
        catch (Exception ex) { throw new AssertionError(ex); }
      }, "soft-deleted character must be rejected by EnchantService.removeEnchant");

      check(queryLong(db, "SELECT gold FROM game_character WHERE id=2") == 50000
          && queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=20") == 5
          && queryLong(db, "SELECT CAST(durability AS INTEGER) FROM character_inventory WHERE id=20") == 50
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=21") == 5
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=22") == 2
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=23") == 5
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=24") == 2
          && queryLong(db, "SELECT count(*) FROM character_item_enchants WHERE character_id=2 AND inventory_id=20") == 1,
          "soft-deleted character rejection must leave gold, enhance_level, durability, materials, and enchants untouched");

      // Active character (delete_at IS NULL) must still succeed across progression services.
      var activeEnh = enhanceSvc.apply(1L, 0, 0, 1, org.jfzr.balance.EnhanceService.MATERIAL);
      check(activeEnh.improved() && activeEnh.level() == 1, "active character enhance must succeed");
      var activeRepair = repairSvc.repairAll(1L);
      check(activeRepair.repaired().size() == 1, "active character repairAll must succeed");
      var activeCraft = craftSvc.craft(1L, "NPC_Smith", 1, 1, 0.0);
      check(activeCraft.fee() == 500, "active character craft must succeed");
      var activeEnchant = enchantSvc.applyEnchant(1L, 10L, 13L, 0, new Random(11));
      check(activeEnchant.remainingScrolls() == 1, "active character enchant must succeed");
      verifyEconomySessionBlocksSoftDeleted(tempDir);
      System.out.println("PASS soft-deleted character blocked across enhance/rune/repair/identify/craft/enchant/session");
    } finally {
      Files.deleteIfExists(dbPath);
    }
  }

  private static void verifyEconomySessionBlocksSoftDeleted(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("soft-delete-session.db");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(props))) {
      db.applySchema();
      exec(db, "INSERT INTO account(id,login,password_hash) VALUES(1,'sd_user','')");
      exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,delete_at) "
          + "VALUES(101,1,0,'ActiveHero',1,40,1000,NULL),"
          + "(102,1,1,'DeletedHero',1,40,1000,'2026-01-01 00:00:00')");
      var ctor = org.jfzr.game.GameContext.class.getDeclaredConstructor(
          org.jfzr.config.ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      var ownerMethod = Class.forName("org.jfzr.economy.EconomySession")
          .getDeclaredMethod("owner", org.jfzr.game.GameContext.class, Session.class, boolean.class, boolean.class);
      ownerMethod.setAccessible(true);
      var channel = new io.netty.channel.embedded.EmbeddedChannel();
      try (var ctx = ctor.newInstance(org.jfzr.config.ServerConfig.load(), db)) {
        Session session = new Session("sd-1", channel, Stage.GAME);
        session.account("sd_user");
        session.accountId(1L);
        session.selectCharacter(ctx.characters().findById(101));
        session.villageEntry(true);
        session.combatPlayerHp(100);
        check(Integer.valueOf(101).equals(ownerMethod.invoke(null, ctx, session, true, true)),
            "EconomySession.owner must accept active character");
        session.selectCharacter(ctx.characters().findById(102));
        session.villageEntry(true);
        session.combatPlayerHp(100);
        boolean rejected = false;
        try {
          ownerMethod.invoke(null, ctx, session, true, true);
        } catch (java.lang.reflect.InvocationTargetException expected) {
          rejected = expected.getCause() instanceof IllegalArgumentException;
        }
        check(rejected, "EconomySession.owner must reject soft-deleted character");
      } finally {
        channel.finishAndReleaseAll();
      }
    } finally {
      Files.deleteIfExists(dbPath);
    }
  }

  private static void expectEscrowBlocked(
      ThrowingRunnable action, String expectedAction, String context) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      check(expected.getMessage() != null
              && expected.getMessage().contains("Active trade escrow blocks " + expectedAction),
          context + " unexpected message: " + expected.getMessage());
      return;
    }
    throw new AssertionError("FAIL: expected active trade escrow block for " + context);
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void testTradeEscrowBlocksCraftingAndDisassembly(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("trade-escrow-craft-disasm.db");
    Path res = tempDir.resolve("trade-escrow-res");
    Path dbDir = res.resolve("Common/Database");
    Path formulaDir = res.resolve("Common/Script/Formula");
    Files.createDirectories(dbDir);
    Files.createDirectories(formulaDir);
    Files.writeString(dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><MaxCraftAndBuyCount value=\"10\"/></item></root>");
    Files.writeString(dbDir.resolve("ShopInfoList.xml"),
        "<root><list><item value=\"/Database/ShopEscrow.xml\"/></list></root>");
    Files.writeString(dbDir.resolve("ShopEscrow.xml"),
        "<root><list><item><Id type=\"wstring\" value=\"SHOP_ESCROW\"/><CraftItems type=\"array\">"
            + "<item><key type=\"int\" value=\"1\"/><value type=\"Apple::Sdb::ShopInfo::CraftItem\">"
            + "<OutputItemId value=\"Event_Bind_EnhanceStone\"/><OutputItemStackCount value=\"1\"/>"
            + "<RequiredGold value=\"500\"/><RequiredLevelRange value=\"(0, 100)\"/>"
            + "<RequiredTierAttackPowerRange value=\"(0, 1000)\"/>"
            + "<RequiredItems type=\"associative_array\"><item><key value=\"Material_Ore\"/><value value=\"1\"/></item></RequiredItems>"
            + "</value></item></CraftItems></item></list></root>");
    Files.writeString(formulaDir.resolve("PriceTable.lua"), "-- empty\n");
    Files.writeString(formulaDir.resolve("GetPrice.lua"), "function GetSellPrice(l, g) return 100 end\n");
    Files.writeString(formulaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l, g) return 100 end\n");
    Files.writeString(formulaDir.resolve("GetDisassembleOutputId.lua"), "function GetDisassembleOutputId(l, g) return 'Break_Escrow' end\n");

    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    String prevPetFlag = System.getProperty("jfzr.p14.nativePetDisassembly");
    System.setProperty("jfzr.p14.nativePetDisassembly", "true");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(props))) {
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INT, gold INT)");
      exec(db, "CREATE TABLE character_inventory_expansion(character_id INT, paid_expand_level INT)");
      exec(db, "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
      exec(db, "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
      exec(db, "CREATE TABLE FixedNpcInfo(Id TEXT, Shop_table TEXT, Shop_row_id INT)");
      exec(db, "CREATE TABLE ShopInfo(row_id INTEGER PRIMARY KEY, Id TEXT, IsCanonical INT)");
      exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL, EquipInfo_EquipPart TEXT, ItemLevel TEXT, Disassemblable TEXT)");
      exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, enhance_level INT DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      exec(db, "CREATE TABLE character_equipment(character_id INT, slot TEXT, instance_id INT)");
      exec(db, "CREATE TABLE equipment_instance_status(instance_id INT, kind TEXT, status_key TEXT, value REAL, source TEXT)");
      exec(db, "CREATE TABLE solo_enhance_blessing(instance_id INT PRIMARY KEY, character_id INT, misses INT)");
      exec(db, "CREATE TABLE ItemDisassemblyInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
      exec(db, "CREATE TABLE DisassemblyOutput(row_id INTEGER PRIMARY KEY, _parent_row_id INT, _parent_table TEXT, _ordinal INT, ItemId TEXT, QuantityRange TEXT)");
      exec(db, "CREATE TABLE p12_trade_escrow(trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL, partner_id INTEGER NOT NULL, gold_a INTEGER NOT NULL DEFAULT 0, gold_b INTEGER NOT NULL DEFAULT 0, dia_a INTEGER NOT NULL DEFAULT 0, dia_b INTEGER NOT NULL DEFAULT 0, items_a TEXT NOT NULL DEFAULT '', items_b TEXT NOT NULL DEFAULT '', state TEXT NOT NULL, updated_at INTEGER NOT NULL)");
      exec(db, "INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      exec(db, "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')");
      exec(db, "INSERT INTO FixedNpcInfo VALUES('NPC_Escrow','ShopInfo',1)");
      exec(db, "INSERT INTO ShopInfo VALUES(1,'SHOP_ESCROW',1)");
      exec(db, "INSERT INTO ItemInfo VALUES"
          + "(1,'Sword_Escrow','EQUIPMENT_TAB',1,0,'RARE',100.0,'MAIN_WEAPON','40','true'),"
          + "(2,'Material_Ore','MATERIAL_TAB',99,0,'LOW',0.0,'','10','false'),"
          + "(3,'Event_Bind_EnhanceStone','CONSUME_TAB',99,0,'MIDDLE',0.0,'','18','false')");
      exec(db, "INSERT INTO ItemDisassemblyInfo VALUES(1,'Break_Escrow')");
      exec(db, "INSERT INTO DisassemblyOutput VALUES(1,1,'ItemDisassemblyInfo',1,'Material_Ore','(2,2)')");
      // Role 1 = initiator, Role 2 = partner, Role 3 = bystander
      exec(db, "INSERT INTO game_character VALUES(1,40,10000),(2,40,10000),(3,40,10000)");
      exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) VALUES"
          + "(101,1,0,0,7001,0,'Sword_Escrow',1,'RARE',100.0,1,0,0,0),"
          + "(102,1,1,1,7002,0,'Sword_Escrow',1,'RARE',100.0,1,0,0,0),"
          + "(103,1,2,2,7003,0,'Sword_Escrow',1,'RARE',100.0,1,0,0,0),"
          + "(104,1,0,0,7004,0,'Material_Ore',2,'LOW',0.0,10,0,3,0),"
          + "(201,2,0,0,7101,0,'Sword_Escrow',1,'RARE',100.0,1,0,0,0),"
          + "(202,2,1,1,7102,0,'Sword_Escrow',1,'RARE',100.0,1,0,0,0),"
          + "(203,2,0,0,7103,0,'Material_Ore',2,'LOW',0.0,10,0,3,0),"
          + "(301,3,0,0,7201,0,'Sword_Escrow',1,'RARE',100.0,1,0,0,0),"
          + "(302,3,0,0,7202,0,'Material_Ore',2,'LOW',0.0,10,0,3,0)");

      CraftingService craftSvc = new CraftingService(db, res);
      DisassembleService disasmSvc = new DisassembleService(db, new SalvageFormulas(res), new Random(1));
      var executePetMethod = DisassembleService.class.getDeclaredMethod("executePet", long.class, List.class);
      executePetMethod.setAccessible(true);
      ThrowingRunnable invokePetRole1 = () -> {
        try {
          executePetMethod.invoke(disasmSvc, 1L, List.of(new DisassembleService.Slot(0, 0)));
        } catch (java.lang.reflect.InvocationTargetException ite) {
          if (ite.getCause() instanceof Exception ex) {
            throw ex;
          }
          throw ite;
        }
      };
      ThrowingRunnable invokePetRole2 = () -> {
        try {
          executePetMethod.invoke(disasmSvc, 2L, List.of(new DisassembleService.Slot(0, 0)));
        } catch (java.lang.reflect.InvocationTargetException ite) {
          if (ite.getCause() instanceof Exception ex) {
            throw ex;
          }
          throw ite;
        }
      };

      // 1. OPEN state blocks initiator (role 1) and partner (role 2), while EnhanceService delegation preserves message.
      exec(db, "INSERT INTO p12_trade_escrow(trade_id,initiator_id,partner_id,state,updated_at) VALUES('t-1',1,2,'OPEN',1)");
      expectEscrowBlocked(() -> craftSvc.craft(1L, "NPC_Escrow", 1, 1, 0.0), "crafting", "OPEN initiator craft");
      expectEscrowBlocked(() -> disasmSvc.execute(1L, List.of(new DisassembleService.Slot(0, 0))), "disassembly", "OPEN initiator disassemble");
      expectEscrowBlocked(invokePetRole1, "disassembly", "OPEN initiator executePet");
      try (Connection conn = db.open()) {
        expectEscrowBlocked(() -> org.jfzr.balance.EnhanceService.assertNoActiveTradeEscrow(conn, 1L),
            "enhancement", "OPEN initiator EnhanceService delegation");
      }

      // 2. LOCKED state blocks partner (role 2) and initiator (role 1).
      exec(db, "UPDATE p12_trade_escrow SET state='LOCKED' WHERE trade_id='t-1'");
      expectEscrowBlocked(() -> craftSvc.craft(2L, "NPC_Escrow", 1, 1, 0.0), "crafting", "LOCKED partner craft");
      expectEscrowBlocked(() -> disasmSvc.execute(2L, List.of(new DisassembleService.Slot(0, 0))), "disassembly", "LOCKED partner disassemble");
      expectEscrowBlocked(invokePetRole2, "disassembly", "LOCKED partner executePet");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == 10000
          && queryLong(db, "SELECT gold FROM game_character WHERE id=2") == 10000
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=104") == 10
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=203") == 10
          && queryLong(db, "SELECT count(*) FROM character_inventory WHERE id IN (101,201)") == 2
          && queryLong(db, "SELECT count(*) FROM character_inventory WHERE character_id IN (1,2) AND item_id='Event_Bind_EnhanceStone'") == 0,
          "OPEN/LOCKED escrow rejections must leave gold, materials, equipment, and outputs untouched");

      // 3. Bystander role 3 is unaffected by active trade between role 1 and role 2.
      craftSvc.craft(3L, "NPC_Escrow", 1, 1, 0.0);
      disasmSvc.execute(3L, List.of(new DisassembleService.Slot(0, 0)));
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=3") == 9400
          && queryLong(db, "SELECT count(*) FROM character_inventory WHERE id=301") == 0,
          "unrelated bystander must craft and disassemble normally during active trade");

      // 4. PENDING, COMMITTED, ROLLED_BACK allow crafting and disassembly.
      exec(db, "UPDATE p12_trade_escrow SET state='PENDING' WHERE trade_id='t-1'");
      craftSvc.craft(1L, "NPC_Escrow", 1, 1, 0.0);
      disasmSvc.execute(1L, List.of(new DisassembleService.Slot(0, 0)));
      exec(db, "UPDATE p12_trade_escrow SET state='COMMITTED' WHERE trade_id='t-1'");
      craftSvc.craft(2L, "NPC_Escrow", 1, 1, 0.0);
      disasmSvc.execute(2L, List.of(new DisassembleService.Slot(0, 0)));
      exec(db, "UPDATE p12_trade_escrow SET state='ROLLED_BACK' WHERE trade_id='t-1'");
      craftSvc.craft(1L, "NPC_Escrow", 1, 1, 0.0);
      disasmSvc.execute(1L, List.of(new DisassembleService.Slot(0, 1)));
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == 8800
          && queryLong(db, "SELECT gold FROM game_character WHERE id=2") == 9400
          && queryLong(db, "SELECT count(*) FROM character_inventory WHERE id IN (101,102,201)") == 0,
          "PENDING/COMMITTED/ROLLED_BACK states must permit crafting and disassembly");

      // 5. Legacy DB without p12_trade_escrow table must allow crafting and disassembly without error.
      exec(db, "DROP TABLE p12_trade_escrow");
      craftSvc.craft(1L, "NPC_Escrow", 1, 1, 0.0);
      disasmSvc.execute(1L, List.of(new DisassembleService.Slot(0, 2)));
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == 8200
          && queryLong(db, "SELECT count(*) FROM character_inventory WHERE id=103") == 0,
          "missing p12_trade_escrow table must remain backward compatible");
      System.out.println("PASS trade escrow guard blocks crafting and disassembly (OPEN/LOCKED) and allows non-active/legacy DB");
    } finally {
      if (prevPetFlag == null) {
        System.clearProperty("jfzr.p14.nativePetDisassembly");
      } else {
        System.setProperty("jfzr.p14.nativePetDisassembly", prevPetFlag);
      }
      Files.deleteIfExists(dbPath);
    }
  }
}
