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
import org.jfzr.economy.EnchantService;
import org.jfzr.economy.RepairAndOptionService;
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
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL, EquipInfo_EquipPart TEXT, ItemLevel TEXT, UsableInfo_UseEffect TEXT, EquipInfo_InitialEnhanceLevel TEXT, EnhanceInfo_InitialEnhanceLevel TEXT)");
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
    exec(db, "INSERT INTO ItemInfo VALUES"
        + "(1,'Sword_Test','EQUIPMENT_TAB',1,0,'RARE',100.0,'MAIN_WEAPON','40','','0','0'),"
        + "(2,'Enchant_Attack_Rare','CONSUME_TAB',10,0,'RARE',0.0,'','40','ENCHANT','0','0'),"
        + "(3,'Enchant_Critical_High','CONSUME_TAB',10,0,'HIGH',0.0,'','40','ENCHANT','0','0'),"
        + "(4,'Avatar_Enchant_01','CONSUME_TAB',10,0,'HIGH',0.0,'','40','ENCHANT_AVATAR','0','0'),"
        + "(5,'Event_Bind_EnhanceStone','CONSUME_TAB',99,0,'MIDDLE',0.0,'','18','','0','0'),"
        + "(6,'Event_Bind_GoldRune','CONSUME_TAB',99,0,'LEGENDARY',0.0,'','49','','0','0'),"
        + "(7,'Event_Bind_ProtectScroll','CONSUME_TAB',99,0,'RARE',0.0,'','40','','0','0'),"
        + "(8,'Material_Ore','MATERIAL_TAB',99,0,'LOW',0.0,'','10','','0','0')");
    exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) VALUES"
        + "(10,1,0,0,5001,0,'Sword_Test',1,'RARE',100.0,1,0,0,11),"
        + "(11,1,1,1,5002,0,'Enchant_Attack_Rare',2,'RARE',0.0,2,0,1,0),"
        + "(12,1,2,2,5003,0,'Enchant_Critical_High',3,'HIGH',0.0,1,0,1,0),"
        + "(13,1,3,3,5004,0,'Avatar_Enchant_01',4,'HIGH',0.0,1,0,1,0),"
        + "(14,1,4,4,5005,0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,20,0,1,0),"
        + "(15,1,5,5,5006,0,'Event_Bind_GoldRune',6,'LEGENDARY',0.0,2,0,1,0),"
        + "(16,1,6,6,5007,0,'Event_Bind_ProtectScroll',7,'RARE',0.0,1,0,1,0),"
        + "(17,1,0,0,5008,0,'Material_Ore',8,'LOW',0.0,5,0,3,0)");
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
    var replaced = svc.replaceEnchant(1, 10, 12, 0, new Random(9));
    check("Enchant_Attack_Rare".equals(replaced.replacedEnchantId()) && replaced.remainingScrolls() == 0,
        "replace enchant");
    check(svc.removeEnchant(1, 10, 0) && svc.queryEnchants(1, 10).isEmpty(), "remove enchant");
    EnchantService.clearDefaultDatabase();
    System.out.println("PASS enchant apply/replace/remove + NativeItemCodec round-trip + market lookup");
  }

  private static void testEnhanceRunes(Database db) throws Exception {
    RuneUpgradeWritingRegression.check(db);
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
        && !protectedFail.downgraded() && protectedFail.attempt().level() == 11,
        "protection scroll must prevent downgrade on +11 failure");
    check(EnhanceSync.failureNotice(protectedFail.attempt(), protectedFail.downgraded())
        .contains("装备和原等级保留"), "protected failure must report that the level was kept");
    var runeRes = EnhanceSync.applyWithRunes(
        db, 1, 0, 0, 4, "Event_Bind_EnhanceStone", Map.of(5, 1), false, new FixedRng(0), List.of());
    check(runeRes.bonusBps() == 2500 && runeRes.attempt().improved() && runeRes.attempt().level() == 12,
        "gold rune adds +2500 bps and upgrades +11->+12");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=15") == 1, "gold rune consumed");
    var unprotFail = EnhanceSync.applyWithRunes(
        db, 1, 0, 0, 4, "Event_Bind_EnhanceStone", Map.of(5, 1), false, new FixedRng(9999), List.of());
    check(unprotFail.downgraded() && unprotFail.attempt().level() == 11,
        "unprotected +12 failure downgrades to +11");
    String notice = EnhanceSync.failureNotice(unprotFail.attempt(), unprotFail.downgraded());
    long savedLevel = queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id="
        + unprotFail.attempt().item());
    check(savedLevel == 11 && unprotFail.consumedRunes().size() == 1
        && notice.contains("降至 +" + savedLevel) && !notice.contains("原等级保留"),
        "failed golden-rune attempt must show the level actually saved");
    System.out.println("PASS enhance protection scroll, gold rune bonus, downgrade prevention, atomic reject");
  }

  private static final class FixedRng implements java.util.random.RandomGenerator {
    private final int value;
    FixedRng(int value) { this.value = value; }
    @Override public long nextLong() { return value; }
    @Override public int nextInt(int bound) { return Math.min(value, bound - 1); }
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
    System.out.println("PASS crafting bind tracking, rollback on shortage, and atomic commit");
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
    check(ext.containsKey("UnlockImprintingSlots") && ext.containsKey("ItemsToGiveMail")
        && ext.containsKey("BuffsToGive") && ext.containsKey("RewarsdByCompleteCount"),
        "extended >12 reward keys persisted");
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
    Map<String, Object> ov1 = new java.util.LinkedHashMap<>();
    Map<String, Object> ov2 = new java.util.LinkedHashMap<>();
    P12ProgressionMiscService.handleWave4(stateDao, 1, session, "DailyTodoSystem", bpPkt, ov1);
    P12ProgressionMiscService.handleWave4(stateDao, 1, session, "DailyTodoSystem", bpPkt, ov2);
    check(Boolean.TRUE.equals(ov1.get("RewardGranted")) && Boolean.FALSE.equals(ov2.get("RewardGranted"))
        && Boolean.TRUE.equals(ov2.get("DuplicateClaim")), "battle-pass grants real reward once and blocks dup");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") > goldBefore, "gold increased from real grants");
    System.out.println("PASS real level/daily/point/battle-pass item & gold grants + duplicate prevention");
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

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("phase-d-reg-");
    if (runStorageCase(args, tempDir)) {
      return;
    }
    Path dbPath = tempDir.resolve("test.db");
    Database db = new Database(dbPath.toString());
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
      testCrafting(db, tempDir);
      ProgressionGiftBoxesRegression.verify(db);
      testQuestExtensions(db);
      testTitleGroupSnapshot(db);
      testRewardsAndBattlePass(db);
      testReforgeCatalystJournal(tempDir);
      org.jfzr.feature.ProgressionReaderRegression.walletFailureAndRetry(db);
      System.out.println("ALL PHASE D1 REGRESSION CHECKS PASSED");
    } finally {
      db.close();
      EnchantService.clearDefaultDatabase();
      Files.deleteIfExists(dbPath);
    }
  }
}
