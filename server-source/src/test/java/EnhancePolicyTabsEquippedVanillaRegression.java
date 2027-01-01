/* 【模块职责】专项回归验证强化策略统一、跨页签同槽位定位、穿戴装备 0x4BE3 同步与原版模式 0x18AE 回退。
 * 【上游入口与下游输出】独立临时 SQLite 库与 EmbeddedChannel 驱动 EnhanceService/EnhanceSync/RuneEnhancement。
 * 【线程模型与不变量】仅触碰临时目录数据库，测试结束后关闭上下文并清理临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更强化规则、0xE61E 解析或原版费用后全量运行本套回归。
 */

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.EnhanceSync;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class EnhancePolicyTabsEquippedVanillaRegression {
  private static final int OP_ENHANCE_REQ = 0xE61E;
  private static final int OP_ENHANCE_RES = 0x18AE;
  private static final int OP_EQUIP_DELTA = 0x4BE3;
  private static final int OP_ACTOR_STATUS = 0x221A;
  private static final int OP_BAG_SLOT = 60812;

  private static final class FixedRng implements java.util.random.RandomGenerator {
    private final int value;
    FixedRng(int value) { this.value = value; }
    @Override public long nextLong() { return value; }
    @Override public int nextInt(int bound) { return Math.min(value, bound - 1); }
    @Override public double nextDouble() { return Math.min(value, 9999) / 10000.0; }
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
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

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("enhance-policy-reg-");
    try {
      testPlus10BareVsLuckyConsistency(tempDir);
      testProtectionFusePreventsDowngrade(tempDir);
      testCrossTabSameSlotResolution(tempDir);
      testEquippedEnhancePushes4BE3(tempDir);
      testVanillaModeNonSilent18AE(tempDir);
      testActiveTradeEscrowBlocksEnhancement(tempDir);
      testMinimalSchemaWithoutTradeEscrowTableAllowed(tempDir);
      testHighTierMonotonicCurveAndForecast(tempDir);
      testIllegalEnhanceEmits18AEWithoutMutation(tempDir);
      testVanillaPartFeeParity();
      testPityDriftReconciliationAndMissingPityTableFallback(tempDir);
      testTradeSessionsAndEscrowItemsBlockEnhancement(tempDir);
      testOverLimitRuneRequestEmits18AE(tempDir);
      System.out.println("ALL ENHANCE POLICY/TABS/EQUIPPED/VANILLA REGRESSION CHECKS PASSED");
    } finally {
      try (var walk = Files.walk(tempDir)) {
        walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void seedMinimalDb(Database db, int initialEnh, String grade, int itemLevel) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL)");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT, EquipInfo_EquipPart TEXT, EnhanceInfo_Enable TEXT, ItemLevel TEXT)");
    exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, enhance_level INT DEFAULT 0)");
    exec(db, "CREATE TABLE solo_enhance_blessing(instance_id INT PRIMARY KEY, character_id INT, misses INT)");
    exec(db, "INSERT INTO game_character VALUES(1, 5000000)");
    exec(db, "INSERT INTO ItemInfo VALUES"
        + "(1,'Sword_A','" + grade + "','MAIN_WEAPON','true','" + itemLevel + "'),"
        + "(2,'Sword_B','" + grade + "','MAIN_WEAPON','true','" + itemLevel + "'),"
        + "(5,'Event_Bind_EnhanceStone','MIDDLE','','','18'),"
        + "(6,'Event_Bind_GoldRune','LEGENDARY','','','49'),"
        + "(7,'Event_Bind_ProtectScroll','RARE','','','40')");
    exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) VALUES"
        + "(10,1,0,0,7001,0,'Sword_A',1,'" + grade + "',100.0,1,0,0," + initialEnh + "),"
        + "(11,1,1,1,7002,0,'Sword_B',2,'" + grade + "',100.0,1,0,0," + initialEnh + "),"
        + "(14,1,4,4,7005,0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,50,0,1,0),"
        + "(15,1,5,5,7006,0,'Event_Bind_GoldRune',6,'LEGENDARY',0.0,10,0,1,0),"
        + "(16,1,6,6,7007,0,'Event_Bind_ProtectScroll',7,'RARE',0.0,10,0,1,0)");
  }

  private static void testPlus10BareVsLuckyConsistency(Path tempDir) throws Exception {
    // 1a. Solo mode: +10 bare fail vs +10 lucky rune fail must BOTH keep +10 and advance pity to 1
    Path soloPath = tempDir.resolve("solo-plus10.db");
    try (Database soloDb = new Database(soloPath.toString(), SoloBalance.from(new Properties()))) {
      seedMinimalDb(soloDb, 10, "LEGENDARY", 70);
      var bare = new EnhanceService(soloDb, new FixedRng(9999))
          .apply(1, 0, 0, 1, 4, EnhanceService.MATERIAL);
      var rune = EnhanceSync.applyWithRunes(
          soloDb, 1, 0, 1, false, 1, 4, EnhanceService.MATERIAL,
          Map.of(5, 1), false, new FixedRng(9999), List.of());
      check(!bare.improved() && !bare.downgraded() && bare.level() == 10 && bare.losses() == 1,
          "solo +10 bare fail keeps +10 and pity=1");
      check(!rune.attempt().improved() && !rune.downgraded() && rune.attempt().level() == 10
          && rune.attempt().losses() == 1 && rune.bonusBps() == 2500,
          "solo +10 lucky rune fail must match bare fail (no downgrade, pity=1)");
      check(rune.attempt().forecast() != null && bare.forecast() != null,
          "both solo +10 failures emit PRD forecast");
    }

    // 1b. Vanilla mode: +10 bare fail vs +10 lucky rune fail must BOTH downgrade to +9 with losses=0
    Path vanPath = tempDir.resolve("vanilla-plus10.db");
    try (Database vanDb = new Database(vanPath.toString(), SoloBalance.VANILLA)) {
      seedMinimalDb(vanDb, 10, "LEGENDARY", 70);
      var bare = new EnhanceService(vanDb, new FixedRng(9999))
          .apply(1, 0, 0, 1, 4, EnhanceService.MATERIAL);
      var rune = EnhanceSync.applyWithRunes(
          vanDb, 1, 0, 1, false, 1, 4, EnhanceService.MATERIAL,
          Map.of(5, 1), false, new FixedRng(9999), List.of());
      check(!bare.improved() && bare.downgraded() && bare.level() == 9 && bare.losses() == 0,
          "vanilla +10 bare fail downgrades to +9 with losses=0");
      check(!rune.attempt().improved() && rune.downgraded() && rune.attempt().level() == 9
          && rune.attempt().losses() == 0 && rune.bonusBps() == 2500,
          "vanilla +10 lucky rune fail matches bare downgrade semantics");
      check(rune.chanceBps() > 2000, "vanilla lucky rune chance strictly exceeds bare +10 rate (2000 bps)");
    }
    System.out.println("PASS [1/5]: +10 bare vs lucky rune consistency (solo & vanilla)");
  }

  private static void testProtectionFusePreventsDowngrade(Path tempDir) throws Exception {
    for (boolean solo : new boolean[] {true, false}) {
      Path dbPath = tempDir.resolve("protect-" + solo + ".db");
      SoloBalance mode = solo ? SoloBalance.from(new Properties()) : SoloBalance.VANILLA;
      try (Database db = new Database(dbPath.toString(), mode)) {
        seedMinimalDb(db, 15, "LEGENDARY", 70);
        var res = EnhanceSync.applyWithRunes(
            db, 1, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
            Map.of(6, 1), true, new FixedRng(9999), List.of());
        long expectedScrolls = solo ? 10 : 9;
        boolean expectedProtected = !solo;
        check(!res.attempt().improved() && res.protectedApplied() == expectedProtected && !res.downgraded()
            && res.attempt().level() == 15
            && queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=10") == 15
            && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=16") == expectedScrolls,
            "protection fuse prevents downgrade and only consumes/sets protectedApplied in vanilla >= +10 failure (solo=" + solo + ")");
      }
    }
    // Vanilla < +10 safe tier and >= +10 success must NOT waste protection scroll; lucky rune still consumes.
    Path safePath = tempDir.resolve("protect-safe-and-success.db");
    try (Database db = new Database(safePath.toString(), SoloBalance.VANILLA)) {
      seedMinimalDb(db, 9, "LEGENDARY", 70);
      var safeFail = EnhanceSync.applyWithRunes(
          db, 1, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
          Map.of(5, 1, 6, 1), true, new FixedRng(9999), List.of());
      check(!safeFail.attempt().improved() && !safeFail.protectedApplied()
          && !safeFail.downgraded() && safeFail.attempt().level() == 9
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=15") == 9
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=16") == 10,
          "vanilla +9 failure must consume lucky rune, keep protection scroll intact, and report protectedApplied=false");

      exec(db, "UPDATE character_inventory SET enhance_level=10 WHERE id=10");
      var plus10Success = EnhanceSync.applyWithRunes(
          db, 1, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
          Map.of(6, 1), true, new FixedRng(0), List.of());
      check(plus10Success.attempt().improved() && !plus10Success.protectedApplied()
          && plus10Success.attempt().level() == 11
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=16") == 10,
          "vanilla +10 success must not consume protection scroll or report protectedApplied=true");
    }
    System.out.println("PASS [2/6]: protection fuse on-demand consumption (solo/safe/success intact, vanilla >=+10 fail consumes)");
  }

  private static void testCrossTabSameSlotResolution(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("cross-tab.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedMinimalDb(db, 5, "RARE", 40);
      // Add a second stone stack at SAME slot_index=4 in MATERIAL_TAB (tab=3)
      // and a lucky rune at slot_index=8 in MATERIAL_TAB (tab=3).
      exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) VALUES"
          + "(20,1,4,4,7020,0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,7,0,3,0),"
          + "(21,1,8,8,7021,0,'Event_Bind_GoldRune',6,'LEGENDARY',0.0,4,0,3,0)");

      var svc = new EnhanceService(db, new FixedRng(0));
      var tab1Res = svc.apply(1, 0, 0, 1, 4, EnhanceService.MATERIAL);
      check(tab1Res.materialTab() == 1
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14") == 49
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=20") == 7,
          "explicit materialTab=1 consumes only CONSUME_TAB stone");

      var tab3Res = svc.apply(1, 0, 0, 3, 4, EnhanceService.MATERIAL);
      check(tab3Res.materialTab() == 3
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14") == 49
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=20") == 6,
          "explicit materialTab=3 consumes only MATERIAL_TAB stone");

      var runeTab3 = EnhanceSync.applyWithRunes(
          db, 1, 0, 0, false, 3, 4, EnhanceService.MATERIAL,
          Map.of(8, 1), false, new FixedRng(0), List.of());
      check(runeTab3.attempt().materialTab() == 3
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14") == 49
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=20") == 5
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=21") == 3,
          "rune enhance with materialTab=3 and MATERIAL_TAB rune consumes exact tab stacks");

      boolean ambiguousRejected = false;
      try {
        svc.apply(1, 0, 0, -1, 4, EnhanceService.MATERIAL);
      } catch (IllegalArgumentException expected) {
        ambiguousRejected = true;
      }
      check(ambiguousRejected, "unspecified materialTab with duplicate slot stones across tabs must reject");
    }
    System.out.println("PASS [3/5]: cross-tab same-slot stone & MATERIAL_TAB rune resolution");
  }

  private static void seedOnlineDb(Database db, int initialEnh) throws Exception {
    db.applySchema();
    exec(db, "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INT, BaseStatusId TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL, EquipInfo_EquipPart TEXT, ItemLevel TEXT, EnhanceInfo_Enable TEXT, src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, EquipInfo_BaseStatusId TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, item_def_id TEXT, item_level INT, grade TEXT, attack_power REAL, src_file TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER PRIMARY KEY, panel_attack_power REAL)");
    exec(db, "CREATE TABLE IF NOT EXISTS equipment_level_status(level INT, status_key TEXT, factor REAL)");
    exec(db, "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INT, kind TEXT, status_key TEXT, value REAL)");
    exec(db, "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step INT, step_level INT, status_key TEXT, status_value REAL)");
    exec(db, "CREATE TABLE IF NOT EXISTS vip_level_rule(level INT PRIMARY KEY, tier INT, sub INT, min_point INT)");
    exec(db, "CREATE TABLE IF NOT EXISTS account_vip(account_id INT PRIMARY KEY, vip_point INT, membership_expire INT)");
    exec(db, "CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INT, slot INT, oid INT)");
    exec(db, "CREATE TABLE IF NOT EXISTS character_quest_title(character_id INT, oid INT, title_id TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS p4_account_collection(account_id INT, category TEXT, collection_id TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INT, status_key TEXT, value REAL)");
    exec(db, "INSERT INTO equipment_level_status VALUES(70, 'AttackPower', 1.0)");
    exec(db, "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL)");
    exec(db, "INSERT OR REPLACE INTO stage_combat_power_setting VALUES"
        + "('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),('primary_step_bonus',0.03),"
        + "('attack_factor',1.0),('critical_BaseProbability',1.0),('critical_DeltaPerValueDiff',1.0),"
        + "('critical_Min',0.0),('critical_Max',6.0)");
    exec(db, "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INT PRIMARY KEY, required_rating REAL)");
    exec(db, "INSERT OR REPLACE INTO stage_combat_power_critical_requirement VALUES(70, 2000.0)");
    exec(db, "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, enhance_level INT DEFAULT 0, option_choice TEXT, expire_time TEXT DEFAULT '')");
    exec(db, "CREATE TABLE IF NOT EXISTS equipment_slot_map(slot TEXT PRIMARY KEY, equip_tab TEXT, tab_index INT, slot_index INT, enabled INT)");
    exec(db, "CREATE TABLE IF NOT EXISTS character_equipment(character_id INT, slot TEXT, equip_id INT, instance_id INT, PRIMARY KEY(character_id, slot))");
    exec(db, "INSERT OR REPLACE INTO ClassInfo VALUES(1,'WARRIOR',1,'AttackPower')");
    exec(db, "INSERT OR REPLACE INTO equipment_slot_map VALUES('MAIN_WEAPON','BASIC',0,0,1)");
    exec(db, "INSERT OR REPLACE INTO account(id, login, password_hash) VALUES(101, 'TestUser', 'hash')");
    exec(db, "INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, class_id, level, gold) VALUES(1, 101, 0, 'HeroOne', 1, 70, 5000000)");
    exec(db, "INSERT OR REPLACE INTO ItemInfo VALUES"
        + "(1,'Sword_Online','EQUIPMENT_TAB',1,0,'LEGENDARY',100.0,'MAIN_WEAPON','70','true','','AttackPower','1000',''),"
        + "(5,'Event_Bind_EnhanceStone','CONSUME_TAB',99,0,'MIDDLE',0.0,'','18','','','','',''),"
        + "(6,'Event_Bind_GoldRune','CONSUME_TAB',99,0,'LEGENDARY',0.0,'','49','','','','','')");
    exec(db, "INSERT OR REPLACE INTO item_detail VALUES(1,'Sword_Online',70,'LEGENDARY',1000.0,'')");
    exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) VALUES"
        + "(10,1,0,0,8001,0,'Sword_Online',1,'LEGENDARY',100.0,1,1,0," + initialEnh + "),"
        + "(11,1,1,1,8002,0,'Sword_Online',1,'LEGENDARY',100.0,1,0,0," + initialEnh + "),"
        + "(14,1,4,4,8005,0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,20,0,1,0),"
        + "(15,1,5,5,8006,0,'Event_Bind_GoldRune',6,'LEGENDARY',0.0,5,0,3,0)");
    exec(db, "INSERT OR REPLACE INTO character_equipment(character_id, slot, equip_id, instance_id) VALUES(1, 'MAIN_WEAPON', 1, 10)");
  }

  private static void testEquippedEnhancePushes4BE3(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("equipped-online.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedOnlineDb(db, 0);
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(dbPath, db)) {
        Session session = onlineSession(ch);
        // Bare enhance of equipped weapon (+0 -> +1 is 100% in solo mode)
        byte[] bareWornReq = buildEnhancePacket(0, 0, Map.of(), 4, 1, 1, false, EnhanceService.MATERIAL);
        check(EnhanceSync.handle(ctx, session, new Packet(OP_ENHANCE_REQ, bareWornReq)), "handle bare worn 0xE61E");
        List<Packet> barePkts = drainPackets(ch);
        check(hasOpcode(barePkts, OP_EQUIP_DELTA), "bare worn enhance must push 0x4BE3");
        check(hasOpcode(barePkts, OP_ACTOR_STATUS), "0x4BE3 must trigger ActorEquipmentStatusSync 0x221A");
        check(hasOpcode(barePkts, OP_ENHANCE_RES), "bare worn enhance must push 0x18AE");
        check(hasOpcode(barePkts, OP_BAG_SLOT), "bare worn enhance must push 60812 for stone");
        check(queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=10") == 1,
            "equipped weapon upgraded from +0 to +1");

        // Rune enhance of equipped weapon with MATERIAL_TAB rune
        byte[] runeWornReq = buildEnhancePacket(0, 0, Map.of(5, 1), 4, 1, 1, false, EnhanceService.MATERIAL);
        check(EnhanceSync.handle(ctx, session, new Packet(OP_ENHANCE_REQ, runeWornReq)), "handle rune worn 0xE61E");
        List<Packet> runePkts = drainPackets(ch);
        check(hasOpcode(runePkts, OP_EQUIP_DELTA), "rune worn enhance must push 0x4BE3");
        check(hasOpcode(runePkts, OP_ENHANCE_RES), "rune worn enhance must push 0x18AE");
        check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=15") == 4,
            "MATERIAL_TAB rune consumed during worn rune enhance");
        check(session.equipmentSnapshot() != null, "session equipment snapshot refreshed after 0x4BE3");
      } finally {
        ch.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [4/5]: equipped target bare & rune enhance push 0x4BE3 + 0x18AE");
  }

  private static void testVanillaModeNonSilent18AE(Path tempDir) throws Exception {
    // Exact Enhance.lua fee formula verification
    check(EnhanceService.vanillaEnhanceFee(70, "LEGENDARY", 0) == 10108, "Enhance.lua Lv70 LEGENDARY +0 == 10108");
    check(EnhanceService.vanillaEnhanceFee(70, "LEGENDARY", 14) == 564835, "Enhance.lua Lv70 LEGENDARY +14 == 564835");
    check(EnhanceService.vanillaEnhanceFee(40, "RARE", 10) == 42, "Enhance.lua Lv40 RARE +10 == 42");

    Path dbPath = tempDir.resolve("vanilla-online.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedOnlineDb(db, 0);
      long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(dbPath, db)) {
        Session session = onlineSession(ch);
        // Enhance bag weapon (slot=1) at +0 -> +1 (100% vanilla rate)
        byte[] req = buildEnhancePacket(0, 1, Map.of(), 4, 1, 0, false, EnhanceService.MATERIAL);
        check(EnhanceSync.handle(ctx, session, new Packet(OP_ENHANCE_REQ, req)), "vanilla handle 0xE61E");
        List<Packet> pkts = drainPackets(ch);
        check(hasOpcode(pkts, OP_ENHANCE_RES), "vanilla mode must emit 0x18AE and never silently swallow");
        check(hasOpcode(pkts, OP_BAG_SLOT), "vanilla mode must emit 60812 updates");
        long goldAfter = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
        check(goldBefore - goldAfter == 10108,
            "vanilla mode must deduct exact Enhance.lua fee (10108), got " + (goldBefore - goldAfter));
        check(queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=11") == 1,
            "vanilla mode +0 -> +1 upgraded");
        check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14") == 19,
            "vanilla mode consumed 1 enhance stone");
      } finally {
        ch.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [5/6]: vanilla mode Enhance.lua fee + non-silent 0x18AE response");
  }

  private static void testHighTierMonotonicCurveAndForecast(Path tempDir) throws Exception {
    // 6a. +10..+19 在 misses=0 下单调不增，且 +15..+19 首抽严格不高于 +14 且不高于原版 300 bps
    for (boolean usePrd : new boolean[] {true, false}) {
      int prev = Integer.MAX_VALUE;
      for (int level = 10; level <= 19; level++) {
        int chance = EnhanceService.resolveSoloEnhanceChanceBps(level, 0, 0, usePrd);
        check(chance >= 1 && chance <= 10000,
            "chance out of [1,10000] at level=" + level + " usePrd=" + usePrd + " got=" + chance);
        check(chance <= prev,
            "non-monotonic curve at level=" + level + " usePrd=" + usePrd
                + " prev=" + prev + " cur=" + chance);
        if (level >= 15) {
          check(chance <= 300,
              "high-tier first-attempt chance must not exceed vanilla 300 bps at level=" + level
                  + " got=" + chance);
        }
        prev = chance;
      }
      int c14 = EnhanceService.resolveSoloEnhanceChanceBps(14, 0, 0, usePrd);
      int c15 = EnhanceService.resolveSoloEnhanceChanceBps(15, 0, 0, usePrd);
      int c19 = EnhanceService.resolveSoloEnhanceChanceBps(19, 0, 0, usePrd);
      check(c15 <= c14 && c19 <= c15,
          "expected chance(19,0) <= chance(15,0) <= chance(14,0) for usePrd=" + usePrd
              + " got c14=" + c14 + " c15=" + c15 + " c19=" + c19);
    }

    // 6b. 幸运符文加成与保底递增严格钳制在 [1, 10000] bps，且防止整型溢出
    int base15 = EnhanceService.resolveSoloEnhanceChanceBps(15, 0, 0, true);
    int miss15 = EnhanceService.resolveSoloEnhanceChanceBps(15, 5, 0, true);
    int rune15 = EnhanceService.resolveSoloEnhanceChanceBps(15, 0, 2500, true);
    int maxClamp = EnhanceService.resolveSoloEnhanceChanceBps(15, 0, Integer.MAX_VALUE, true);
    check(miss15 > base15, "pity must smoothly increase chance at +15: base=" + base15 + " miss5=" + miss15);
    check(rune15 == Math.min(10000, base15 + 2500),
        "lucky rune bonus must add cleanly at +15: base=" + base15 + " rune=" + rune15);
    check(maxClamp == 10000, "extreme rune bonus must clamp to 10000 bps without overflow");

    // 6c. 单人模式 +15 裸强化与带符文失败均返回一致且有效的连续保底预报，且 +20 仍受上限拦截
    Path solo15Path = tempDir.resolve("solo-plus15-forecast.db");
    try (Database soloDb = new Database(solo15Path.toString(), SoloBalance.from(new Properties()))) {
      seedMinimalDb(soloDb, 15, "LEGENDARY", 70);
      var bare = new EnhanceService(soloDb, new FixedRng(9999))
          .apply(1, 0, 0, 1, 4, EnhanceService.MATERIAL);
      var rune = EnhanceSync.applyWithRunes(
          soloDb, 1, 0, 1, false, 1, 4, EnhanceService.MATERIAL,
          Map.of(5, 1), false, new FixedRng(9999), List.of());
      check(!bare.improved() && !bare.downgraded() && bare.level() == 15 && bare.losses() == 1,
          "solo +15 bare fail keeps +15 and advances pity to 1");
      check(!rune.attempt().improved() && !rune.downgraded()
          && rune.attempt().level() == 15 && rune.attempt().losses() == 1,
          "solo +15 rune fail keeps +15 and advances pity to 1");
      check(bare.forecast() != null && rune.attempt().forecast() != null,
          "solo +15 bare & rune failures must both emit non-null forecast");
      check(bare.forecast().equals(rune.attempt().forecast()),
          "solo +15 bare & rune failures must produce identical forecast: bare="
              + bare.forecast() + " rune=" + rune.attempt().forecast());
      check(bare.forecast().chanceBps() > base15 && bare.forecast().chargeBps() > 0,
          "solo +15 forecast must advance next chance and charge: " + bare.forecast());
      check(rune.chanceBps() == rune15,
          "solo +15 rune chanceBps must match unified resolver: expected=" + rune15
              + " actual=" + rune.chanceBps());
      String bareNotice = EnhanceSync.failureNotice(bare, false);
      String runeNotice = EnhanceSync.failureNotice(rune.attempt(), rune.downgraded());
      check(bareNotice.contains("匠神充能") && bareNotice.equals(runeNotice),
          "solo +15 failure notices must include continuous forecast and match across bare/rune");

      // +20 上限守卫校验
      exec(soloDb, "UPDATE character_inventory SET enhance_level=20 WHERE id=10");
      boolean capRejected = false;
      try {
        new EnhanceService(soloDb, new FixedRng(0)).apply(1, 0, 0, 1, 4, EnhanceService.MATERIAL);
      } catch (IllegalArgumentException expected) {
        capRejected = true;
      }
      check(capRejected, "+20 equipment must still be rejected by cap guard");
    }
    System.out.println("PASS [6/6]: +15..+20 monotonic curve, rune clamping, and continuous forecast");
  }

  private static void seedTradeEscrowSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE p12_trade_escrow("
        + "trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL, partner_id INTEGER NOT NULL,"
        + " gold_a INTEGER NOT NULL, gold_b INTEGER NOT NULL, dia_a INTEGER NOT NULL DEFAULT 0,"
        + " dia_b INTEGER NOT NULL DEFAULT 0, items_a TEXT NOT NULL DEFAULT '',"
        + " items_b TEXT NOT NULL DEFAULT '', state TEXT NOT NULL, updated_at INTEGER NOT NULL)");
    exec(db, "INSERT INTO game_character VALUES(2, 5000000)");
    exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) VALUES"
        + "(210,2,0,0,7201,0,'Sword_A',1,'LEGENDARY',100.0,1,0,0,10),"
        + "(214,2,4,4,7205,0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,50,0,1,0),"
        + "(215,2,5,5,7206,0,'Event_Bind_GoldRune',6,'LEGENDARY',0.0,10,0,1,0),"
        + "(216,2,6,6,7207,0,'Event_Bind_ProtectScroll',7,'RARE',0.0,10,0,1,0)");
  }

  private static boolean throwsIllegalArgument(ThrowingRunnable action) throws Exception {
    try {
      action.run();
      return false;
    } catch (IllegalArgumentException expected) {
      return true;
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void testActiveTradeEscrowBlocksEnhancement(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("trade-escrow-block.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedMinimalDb(db, 10, "LEGENDARY", 70);
      seedTradeEscrowSchema(db);
      exec(db, "INSERT INTO p12_trade_escrow VALUES('tr-1',1,2,0,100000,0,0,'10','','LOCKED',1000)");

      // 用例 1：LOCKED 交易发起方裸强化拦截，禁止降级或扣费扣料
      var svc = new EnhanceService(db, new FixedRng(9999));
      check(throwsIllegalArgument(() -> svc.apply(1, 0, 0, 1, 4, EnhanceService.MATERIAL)),
          "LOCKED trade initiator bare enhance must throw IllegalArgumentException");
      check(queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=10") == 10
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14") == 50
          && queryLong(db, "SELECT gold FROM game_character WHERE id=1") == 5000000,
          "LOCKED trade initiator weapon/stone/gold must remain unchanged");

      // 用例 2：OPEN 交易参与方符文与保护强化拦截
      exec(db, "UPDATE p12_trade_escrow SET state='OPEN' WHERE trade_id='tr-1'");
      check(throwsIllegalArgument(() -> EnhanceSync.applyWithRunes(
          db, 2, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
          Map.of(5, 1, 6, 1), true, new FixedRng(9999), List.of())),
          "OPEN trade partner rune enhance must throw IllegalArgumentException");
      check(queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=210") == 10
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=214") == 50
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=215") == 10
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=216") == 10
          && queryLong(db, "SELECT gold FROM game_character WHERE id=2") == 5000000,
          "OPEN trade partner weapon/stone/runes/gold must remain unchanged");

      // 用例 3：交易终态 COMMITTED 与 ROLLED_BACK 放行
      exec(db, "UPDATE p12_trade_escrow SET state='COMMITTED' WHERE trade_id='tr-1'");
      var bareAfterCommit = new EnhanceService(db, new FixedRng(0))
          .apply(1, 0, 0, 1, 4, EnhanceService.MATERIAL);
      check(bareAfterCommit.improved() && bareAfterCommit.level() == 11
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14") == 49
          && queryLong(db, "SELECT gold FROM game_character WHERE id=1") < 5000000,
          "COMMITTED trade must allow bare enhance");

      exec(db, "UPDATE p12_trade_escrow SET state='ROLLED_BACK' WHERE trade_id='tr-1'");
      var runeAfterRollback = EnhanceSync.applyWithRunes(
          db, 2, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
          Map.of(5, 1), false, new FixedRng(0), List.of());
      check(runeAfterRollback.attempt().improved() && runeAfterRollback.attempt().level() == 11
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=214") == 49
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=215") == 9
          && queryLong(db, "SELECT gold FROM game_character WHERE id=2") < 5000000,
          "ROLLED_BACK trade must allow rune enhance");
    }
    System.out.println("PASS [6/7]: active trade escrow (OPEN/LOCKED) blocks bare & rune enhance; terminal states allow");
  }

  private static void testMinimalSchemaWithoutTradeEscrowTableAllowed(Path tempDir) throws Exception {
    // 用例 4：无 p12_trade_escrow 表的精简库兼容
    Path dbPath = tempDir.resolve("no-trade-table.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedMinimalDb(db, 0, "LEGENDARY", 70);
      var bare = new EnhanceService(db, new FixedRng(0))
          .apply(1, 0, 0, 1, 4, EnhanceService.MATERIAL);
      var rune = EnhanceSync.applyWithRunes(
          db, 1, 0, 1, false, 1, 4, EnhanceService.MATERIAL,
          Map.of(5, 1), false, new FixedRng(0), List.of());
      check(bare.improved() && bare.level() == 1 && rune.attempt().improved() && rune.attempt().level() == 1,
          "minimal schema without p12_trade_escrow must allow bare and rune enhancement");
    }
    System.out.println("PASS [7/7]: minimal schema without p12_trade_escrow table remains compatible");
  }

  private static void testIllegalEnhanceEmits18AEWithoutMutation(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("illegal-reject-18ae.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedOnlineDb(db, 5);
      long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
      long enhBefore = queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=11");
      long stoneBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14");
      long runeBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=15");
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(dbPath, db)) {
        Session session = onlineSession(ch);
        // Submit an illegal stone id to trigger IllegalArgumentException in EnhanceSync.executeRequest.
        byte[] illegalReq = buildEnhancePacket(0, 1, Map.of(5, 1), 4, 1, 0, false, "Not_An_Enhance_Stone");
        check(EnhanceSync.handle(ctx, session, new Packet(OP_ENHANCE_REQ, illegalReq)),
            "handle illegal 0xE61E");
        List<Packet> pkts = drainPackets(ch);
        Packet res18ae = pkts.stream().filter(p -> p.opcode() == OP_ENHANCE_RES).findFirst().orElse(null);
        check(res18ae != null, "illegal enhance rejection must emit 0x18AE failure frame to unlock UI");
        var reader = new org.jfzr.protocol.PacketReader(res18ae.body());
        check(reader.u32() == 1L, "rejection 0x18AE must carry safe FAILED=1 result code");
        check(hasOpcode(pkts, 3695), "illegal enhance rejection must also emit 3695 chat notice");
        check(!hasOpcode(pkts, OP_BAG_SLOT) && !hasOpcode(pkts, OP_EQUIP_DELTA),
            "illegal enhance rejection must not emit bag or equipment mutation packets");
        check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore
            && queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=11") == enhBefore
            && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14") == stoneBefore
            && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=15") == runeBefore,
            "illegal enhance rejection must leave gold, gear level, stone, and rune untouched");
      } finally {
        ch.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [6/6]: illegal enhance emits safe 0x18AE FAILED frame + 3695 with zero mutation");
  }

  private static void testVanillaPartFeeParity() {
    check(EnhanceService.equipPartCode("AETHERARTIFACT") == 15
        && EnhanceService.equipPartCode("ARTIFACT") == 15
        && EnhanceService.equipPartCode("15") == 15,
        "artifact equipPartCode must resolve to 15");
    check(EnhanceService.equipPartCode("PET_WEAPON") == 27
        && EnhanceService.equipPartCode("27") == 27,
        "pet equipPartCode must resolve to 27");
    int artifactFee = EnhanceService.vanillaEnhanceFee(
        70, "LEGENDARY", 10, EnhanceService.equipPartCode("AETHERARTIFACT"));
    int petFee = EnhanceService.vanillaEnhanceFee(
        70, "LEGENDARY", 10, EnhanceService.equipPartCode("PET_WEAPON"));
    check(artifactFee == 104000, "artifact part=15 Lv70 LEGENDARY +10 fee must be 104000, got " + artifactFee);
    check(petFee == 120000, "pet part=27 Lv70 LEGENDARY +10 fee must be 120000, got " + petFee);
    System.out.println("PASS [8/11]: vanilla artifact(15)=104000 and pet(27)=120000 part fee parity");
  }

  private static void testPityDriftReconciliationAndMissingPityTableFallback(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("pity-drift-and-missing-table.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedMinimalDb(db, 10, "LEGENDARY", 70);
      // Seed ledger schema via an initial failed attempt on Sword_A.
      var init = EnhanceSync.applyWithRunes(
          db, 1, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
          Map.of(5, 1), false, new FixedRng(9999), List.of());
      check(!init.attempt().improved() && init.attempt().losses() == 1, "initial rune miss sets pity=1");

      // Simulate upward pity drift: solo_enhance_blessing=3 while economy_enhance_pity=1.
      exec(db, "UPDATE solo_enhance_blessing SET misses=3 WHERE instance_id=10");
      exec(db, "UPDATE economy_enhance_pity SET misses=1 WHERE instance_id=10");
      var reconciled = EnhanceSync.applyWithRunes(
          db, 1, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
          Map.of(5, 1), false, new FixedRng(9999), List.of());
      check(!reconciled.attempt().improved()
          && reconciled.attempt().losses() == 4
          && queryLong(db, "SELECT misses FROM economy_enhance_pity WHERE instance_id=10") == 4
          && queryLong(db, "SELECT misses FROM solo_enhance_blessing WHERE instance_id=10") == 4,
          "rune enhance must reconcile pity drift upward (3 -> 4) instead of throwing Inconsistent pity progress");

      // Simulate missing economy_enhance_pity table when economy_ledger_version already exists.
      exec(db, "DROP TABLE economy_enhance_pity");
      exec(db, "UPDATE character_inventory SET enhance_level=14 WHERE id=10");
      exec(db, "UPDATE solo_enhance_blessing SET misses=2 WHERE instance_id=10");
      var missingPityRune = EnhanceSync.applyWithRunes(
          db, 1, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
          Map.of(5, 1), false, new FixedRng(9999), List.of());
      check(!missingPityRune.attempt().improved()
          && missingPityRune.attempt().losses() == 3
          && queryLong(db, "SELECT misses FROM solo_enhance_blessing WHERE instance_id=10") == 3,
          "rune enhance must safely fall back to legacyMisses when economy_enhance_pity is missing");

      var missingPityBare = new EnhanceService(db, new FixedRng(9999))
          .apply(1, 0, 0, 1, 4, EnhanceService.MATERIAL);
      check(!missingPityBare.improved()
          && missingPityBare.losses() == 4
          && queryLong(db, "SELECT misses FROM solo_enhance_blessing WHERE instance_id=10") == 4,
          "bare enhance must also safely fall back when economy_enhance_pity is missing");

      // Dual-attribute rune (bonusBps > 0 && protection == true) must still be consumed when consumeProtection=false.
      var resolvedClass = Class.forName("org.jfzr.game.RuneEnhancement$ResolvedRune");
      var selectionClass = Class.forName("org.jfzr.game.RuneEnhancement$RuneSelection");
      var resolvedCtor = resolvedClass.getDeclaredConstructor(
          EnhanceSync.ConsumedRune.class, int.class, boolean.class);
      resolvedCtor.setAccessible(true);
      var selectionCtor = selectionClass.getDeclaredConstructor(List.class, int.class, boolean.class);
      selectionCtor.setAccessible(true);
      var consumedMethod = selectionClass.getDeclaredMethod("consumedRunes", boolean.class);
      consumedMethod.setAccessible(true);
      var dualConsumed = new EnhanceSync.ConsumedRune(901L, 1, 8, "Dual_Rune_Protect", 1, 2);
      var pureProtConsumed = new EnhanceSync.ConsumedRune(902L, 1, 9, "Pure_Protect", 1, 2);
      Object selection = selectionCtor.newInstance(
          List.of(
              resolvedCtor.newInstance(dualConsumed, 500, true),
              resolvedCtor.newInstance(pureProtConsumed, 0, true)),
          500, true);
      List<?> whenNoProt = (List<?>) consumedMethod.invoke(selection, false);
      List<?> whenProt = (List<?>) consumedMethod.invoke(selection, true);
      check(whenNoProt.size() == 1 && whenNoProt.get(0).equals(dualConsumed) && whenProt.size() == 2,
          "dual-attribute rune (bonusBps>0 & protection) must be consumed even when consumeProtection=false");
    }
    System.out.println("PASS [9/11]: pity drift upward reconciliation and missing economy_enhance_pity safe fallback");
  }

  private static void testTradeSessionsAndEscrowItemsBlockEnhancement(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("trade-sessions-and-escrow-items.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedMinimalDb(db, 10, "LEGENDARY", 70);
      exec(db, "CREATE TABLE trade_sessions(trade_id TEXT PRIMARY KEY, initiator_id INT, partner_id INT, status TEXT)");
      exec(db, "CREATE TABLE trade_escrow_items(escrow_id INTEGER PRIMARY KEY AUTOINCREMENT, trade_id TEXT, owner_id INT, item_uid INT NOT NULL DEFAULT 0, state TEXT)");

      var svc = new EnhanceService(db, new FixedRng(0));
      for (String activeStatus : List.of("PENDING", "OPEN", "FIRST_CONFIRMED")) {
        exec(db, "DELETE FROM trade_sessions");
        exec(db, "INSERT INTO trade_sessions VALUES('ts-1', 1, 2, '" + activeStatus + "')");
        check(throwsIllegalArgument(() -> svc.apply(1, 0, 0, 1, 4, EnhanceService.MATERIAL)),
            "trade_sessions status=" + activeStatus + " must block bare enhance");
        check(throwsIllegalArgument(() -> EnhanceSync.applyWithRunes(
            db, 1, 0, 1, false, 1, 4, EnhanceService.MATERIAL,
            Map.of(5, 1), false, new FixedRng(0), List.of())),
            "trade_sessions status=" + activeStatus + " must block rune enhance");
      }

      exec(db, "UPDATE trade_sessions SET status='COMMITTED' WHERE trade_id='ts-1'");
      exec(db, "INSERT INTO trade_escrow_items(trade_id, owner_id, state) VALUES('ts-1', 1, 'HELD')");
      check(throwsIllegalArgument(() -> svc.apply(1, 0, 0, 1, 4, EnhanceService.MATERIAL)),
          "trade_escrow_items state=HELD must block bare enhance");
      check(throwsIllegalArgument(() -> EnhanceSync.applyWithRunes(
          db, 1, 0, 1, false, 1, 4, EnhanceService.MATERIAL,
          Map.of(5, 1), false, new FixedRng(0), List.of())),
          "trade_escrow_items state=HELD must block rune enhance");

      exec(db, "UPDATE trade_escrow_items SET state='RELEASED'");
      var allowed = EnhanceSync.applyWithRunes(
          db, 1, 0, 1, false, 1, 4, EnhanceService.MATERIAL,
          Map.of(5, 1), false, new FixedRng(0), List.of());
      check(allowed.attempt().improved() && allowed.attempt().level() == 11,
          "terminal trade_sessions + RELEASED trade_escrow_items must allow enhance");
    }

    // Verify trade_sessions using legacy 'state' column name is also guarded.
    Path stateColPath = tempDir.resolve("trade-sessions-state-col.db");
    try (Database db = new Database(stateColPath.toString(), SoloBalance.VANILLA)) {
      seedMinimalDb(db, 10, "LEGENDARY", 70);
      exec(db, "CREATE TABLE trade_sessions(trade_id TEXT PRIMARY KEY, initiator_id INT, partner_id INT, state TEXT)");
      exec(db, "INSERT INTO trade_sessions VALUES('ts-2', 2, 1, 'OPEN')");
      check(throwsIllegalArgument(() -> new EnhanceService(db, new FixedRng(0))
          .apply(1, 0, 0, 1, 4, EnhanceService.MATERIAL)),
          "trade_sessions state=OPEN must block partner enhance");
    }
    System.out.println("PASS [10/11]: active trade_sessions (status/state) and trade_escrow_items(HELD) block enhance");
  }

  private static void testOverLimitRuneRequestEmits18AE(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("over-limit-rune-18ae.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedOnlineDb(db, 5);
      long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
      long enhBefore = queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=11");
      long stoneBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14");
      long runeBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=15");
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(dbPath, db)) {
        Session session = onlineSession(ch);
        // Exceed MAX_BONUS_RUNES_PER_ATTEMPT (qty=9 > 8) so parseRequest returns null.
        byte[] overLimitReq = buildEnhancePacket(0, 1, Map.of(5, 9), 4, 1, 0, false, EnhanceService.MATERIAL);
        check(EnhanceSync.handle(ctx, session, new Packet(OP_ENHANCE_REQ, overLimitReq)),
            "handle over-limit rune 0xE61E");
        List<Packet> pkts = drainPackets(ch);
        Packet res18ae = pkts.stream().filter(p -> p.opcode() == OP_ENHANCE_RES).findFirst().orElse(null);
        check(res18ae != null, "over-limit rune 0xE61E must emit 0x18AE(1,0,0) unlock frame");
        var reader = new org.jfzr.protocol.PacketReader(res18ae.body());
        check(reader.u32() == 1L, "over-limit 0x18AE resultCode must be 1 (FAILED)");
        // Skip RewardItems (u16 tag + u16 kind + u32 count=0) and BlockExpiration (u16 tag + u16 kind + u64=0).
        reader.u16(); reader.u16(); reader.u32();
        reader.u16(); reader.u16(); reader.u64();
        check(reader.u32() == 0L && reader.u32() == 0L,
            "over-limit 0x18AE must carry losses=0 and level=0");
        check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore
            && queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=11") == enhBefore
            && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14") == stoneBefore
            && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=15") == runeBefore,
            "over-limit rune 0xE61E must leave gold, gear, stone, and rune untouched");
      } finally {
        ch.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [11/11]: over-limit rune 0xE61E emits 0x18AE(1, 0, 0) unlock frame with zero mutation");
  }

  private static byte[] buildEnhancePacket(
      int tab, int slot, Map<Integer, Integer> runes, int stoneSlot, int materialTab,
      int targetScope, boolean protectFlag, String stoneId) {
    var w = new PacketWriter()
        .u32(tab)
        .u32(slot)
        .fieldTag("RuneIndexes")
        .u16(52878)
        .u32(runes.size());
    for (var entry : runes.entrySet()) {
      w.u32(entry.getKey()).u32(entry.getValue());
    }
    return w.u32(stoneSlot)
        .u32(Integer.toUnsignedLong(materialTab))
        .u32(Integer.toUnsignedLong(targetScope))
        .u8(protectFlag ? 1 : 0)
        .bytes(RoleListBuilder.wstr(stoneId))
        .u8(0)
        .toByteArray();
  }

  private static Session onlineSession(EmbeddedChannel ch) {
    Session s = new Session("enhance-online", ch, Stage.GAME);
    s.account("TestUser");
    s.accountId(101L);
    s.characterId(1);
    s.playerSerial(501);
    s.villageEntry(true);
    s.combatPlayerHp(100.0);
    return s;
  }

  private static boolean hasOpcode(List<Packet> packets, int opcode) {
    return packets.stream().anyMatch(p -> p.opcode() == opcode);
  }

  private static GameContext openGameContext(Path dbFile, Database db) throws Exception {
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    System.setProperty("jfzr.db.path", dbFile.toString());
    System.setProperty("jfzr.resource.root", Path.of("resource-minimal").toAbsolutePath().toString());
    try {
      ServerConfig config = ServerConfig.load();
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } finally {
      if (prevDb == null) {
        System.clearProperty("jfzr.db.path");
      } else {
        System.setProperty("jfzr.db.path", prevDb);
      }
      if (prevRes == null) {
        System.clearProperty("jfzr.resource.root");
      } else {
        System.setProperty("jfzr.resource.root", prevRes);
      }
    }
  }

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    List<Packet> out = new ArrayList<>();
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int pos = 0;
          while (pos + FrameCodec.HEADER_LEN <= raw.length) {
            int len = (raw[pos] & 0xFF) | ((raw[pos + 1] & 0xFF) << 8);
            int op = (raw[pos + 4] & 0xFF) | ((raw[pos + 5] & 0xFF) << 8);
            byte[] body = Arrays.copyOfRange(raw, pos + FrameCodec.HEADER_LEN, pos + len);
            out.add(new Packet(op, body));
            pos += len;
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }
}
