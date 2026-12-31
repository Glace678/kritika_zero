// 【模块职责】回归验证 0x7373 带强化/词条/附魔装备挂牌、0x4498 真实过滤与 0x004F 二进制解码还原。
// 【上游入口与下游输出】在独立临时 SQLite 库中调用 Phase9GameplayRouter，校验 MarketProductInfo 线协议字段。
// 【线程模型与不变量】使用 try/finally 清理 EnchantService 默认库引用，不污染正式库或同进程测试。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 AuctionMarket 过滤或 Phase9MarketPayloads 编码后运行本回归类。

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.economy.EnchantService;
import org.jfzr.economy.MailService;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

public final class Phase9AuctionFilterAndMetadataRegression {
  private static final long FIXED_EPOCH_SEC = 1_740_000_000L;
  private static int assertions;

  private record DecodedProduct(
      long id,
      String seller,
      String category,
      String item,
      int level,
      int stock,
      float durability,
      int grade,
      int enhanceLevel,
      String opt0,
      String opt1,
      String opt2,
      Map<Integer, String> enchants,
      long price) {}

  private Phase9AuctionFilterAndMetadataRegression() {}

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static Packet signed(int opcode, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + body.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(opcode);
    for (byte v : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (v & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    body[body.length - 2] = (byte) (crc >>> 8);
    body[body.length - 1] = (byte) crc;
    return new Packet(opcode, body);
  }

  private static Packet wirePacket(int opcode, Object... fields) {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(s -> s.opcode() == opcode)
            .findFirst()
            .orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    return signed(opcode, payload);
  }

  private static String readWide(PacketReader reader) {
    int units = reader.u16();
    check(units >= 1 && units < 512, "valid wide string length: " + units);
    byte[] raw = reader.bytes((units - 1) * 2);
    check(reader.u16() == 0, "wide string null terminator");
    return new String(raw, StandardCharsets.UTF_16LE);
  }

  private static void expectObject(PacketReader reader, String field, String type) {
    check(reader.u16() == OpcodeHash.hash16(field), "object field tag " + field);
    check(reader.u16() == OpcodeHash.hash16("Apple::" + type), "object type tag " + type);
  }

  private static int expectGroup(PacketReader reader, String name, boolean map) {
    check(reader.u16() == OpcodeHash.hash16(name), "group tag " + name);
    int expectedType = map ? 52878 : 14652;
    check(reader.u16() == expectedType, "group type " + name);
    return (int) reader.u32();
  }

  private static List<DecodedProduct> decode004F(Packet reply) {
    check(reply != null && reply.opcode() == 0x004F, "expected 0x004F reply");
    PacketReader reader = new PacketReader(reply.body());
    check(reader.u32() == 0L, "0x004F status must be 0");
    reader.u32(); // TotalPage
    expectObject(reader, "CurrentServerDate", "DateTime");
    reader.u64();
    int count = expectGroup(reader, "Products", false);
    var out = new ArrayList<DecodedProduct>(count);
    for (int i = 0; i < count; i++) {
      out.add(decodeSingleProduct(reader, i));
    }
    check(reader.remaining() == 0, "0x004F payload fully consumed");
    return out;
  }

  private static DecodedProduct decodeSingleProduct(PacketReader reader, int index) {
    expectObject(reader, "item_" + index, "MarketProductInfo");
    long id = reader.u64();
    String seller = readWide(reader);
    String category = readWide(reader);
    String item = readWide(reader);
    int level = (int) reader.u32();
    check((int) reader.u32() == level, "item level repeated");
    check(item.equals(readWide(reader)), "item id repeated");
    int stock = (int) reader.u32();
    float durability = Float.intBitsToFloat((int) reader.u32());
    int grade = (int) reader.u32();
    int enhance = (int) reader.u32();
    String opt0 = readWide(reader);
    String opt1 = readWide(reader);
    String opt2 = readWide(reader);
    int enchantCount = expectGroup(reader, "EnchantIds", true);
    var enchants = new LinkedHashMap<Integer, String>();
    for (int e = 0; e < enchantCount; e++) {
      int slot = (int) reader.u32();
      enchants.put(slot, readWide(reader));
    }
    readWide(reader);
    reader.bytes(5);
    expectObject(reader, "ExpirationTime", "DateTime");
    reader.u64();
    long price = reader.u64();
    expectObject(reader, "ExpireDate", "DateTime");
    reader.u64();
    readWide(reader);
    readWide(reader);
    readWide(reader);
    check(expectGroup(reader, "DyePartColors", true) == 0, "DyePartColors empty");
    reader.u32();
    check(expectGroup(reader, "TalismanStatus", true) == 0, "TalismanStatus empty");
    expectObject(reader, "StarEngraveInfo", "Item::StarEngraveData");
    reader.u32();
    check(expectGroup(reader, "Pieces", true) == 0, "Pieces empty");
    return new DecodedProduct(
        id, seller, category, item, level, stock, durability, grade, enhance,
        opt0, opt1, opt2, Map.copyOf(enchants), price);
  }

  private static void seed(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    Phase9Auction.installSchema(db);
    try (Connection conn = db.open()) {
      EnchantService.ensureSchema(conn);
    }
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES (1,'seller','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES "
            + "(1,1,0,'BladeSmith',1,70,50000)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo ("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, MarketCategory TEXT, ItemLevel INTEGER,"
            + " Grade TEXT, BindType TEXT, InventoryTab TEXT)");
    exec(
        db,
        "INSERT INTO ItemInfo(row_id,Id,MarketCategory,ItemLevel,Grade,BindType,InventoryTab) VALUES "
            + "(10,'Weapon_Blade_01','Weapon',70,'RARE','NONE','EQUIP_TAB'),"
            + "(11,'Weapon_Blade_02','Weapon',65,'HIGH','NONE','EQUIP_TAB'),"
            + "(12,'bot_herb','Material',10,'LOW','NONE','MATERIAL_TAB')");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
            + "item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
            + "grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1,"
            + "equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) VALUES "
            + "(100,1,1,0,70001,0,'Weapon_Blade_01',10,'RARE',87.5,1,0,0,12,'AttackPower=150|CriticalRate=12.5|MaxHp'),"
            + "(101,1,2,1,70002,0,'Weapon_Blade_02',11,'HIGH',60.0,1,0,0,3,'DefensePower=40')");
    exec(
        db,
        "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
            + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,market_product_id,applied_at) VALUES "
            + "(1,100,0,'Enchant_Attack_Rare','Enchant_Attack_Rare','RARE','AttackPower','PLUS',45.0,0.0,0,1740000000),"
            + "(1,100,1,'Enchant_Crit_High','Enchant_Crit_High','HIGH','CriticalRate','PLUS',8.5,0.0,0,1740000000)");
    long epoch = FIXED_EPOCH_SEC / 1800L;
    exec(
        db,
        "INSERT INTO p9_market(oid,epoch,item,price,stock) VALUES "
            + "(201," + epoch + ",'bot_herb',50,5)");
  }

  private static List<DecodedProduct> query(
      Phase9Endgame game, int minEnhance, Map<String, Float> optionList) throws Exception {
    Packet req = wirePacket(0x4498, 12, 1, "", 0, 0, 0, minEnhance, 0, "", 0, optionList, 0);
    Packet reply = Phase9GameplayRouter.dispatch(game, req, null, 1, 100L);
    return decode004F(reply);
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p9-auction-filter-meta-");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Clock clock = Clock.fixed(Instant.ofEpochSecond(FIXED_EPOCH_SEC), ZoneOffset.UTC);
    try (Database db = new Database(dir.resolve("reg.db").toString(), SoloBalance.from(props))) {
      seed(db);
      EnchantService.installDefaultDatabase(db);
      Phase9Endgame game = new Phase9Endgame(db, 1L, dir.toString(), clock);

      // Register both weapons via 0x7373 (full auction listings).
      Packet reg1 = Phase9GameplayRouter.dispatch(
          game, wirePacket(0x7373, "Weapon_Blade_01", 0, 0, 50000L, 0, 1), null, 1, 1L);
      check(reg1 != null && reg1.opcode() == 0x2887 && new PacketReader(reg1.body()).u32() == 0L,
          "0x7373 registers enchanted +12 weapon");
      Packet reg2 = Phase9GameplayRouter.dispatch(
          game, wirePacket(0x7373, "Weapon_Blade_02", 0, 1, 10000L, 0, 1), null, 1, 2L);
      check(reg2 != null && reg2.opcode() == 0x2887 && new PacketReader(reg2.body()).u32() == 0L,
          "0x7373 registers unenchanted +3 weapon");

      // 1. Unfiltered 0x4498 returns all items with accurate decoded metadata & graceful bot fallback.
      List<DecodedProduct> all = query(game, 0, Map.of());
      check(all.size() == 3, "unfiltered 0x4498 returns 3 products, got " + all.size());
      DecodedProduct blade1 =
          all.stream().filter(p -> "Weapon_Blade_01".equals(p.item())).findFirst().orElseThrow();
      check(blade1.enhanceLevel() == 12, "decoded enhanceLevel == 12");
      check(Math.abs(blade1.durability() - 87.5f) < 0.001f, "decoded durability == 87.5");
      check("AttackPower=150".equals(blade1.opt0()), "decoded option slot 0");
      check("CriticalRate=12.5".equals(blade1.opt1()), "decoded option slot 1");
      check("MaxHp".equals(blade1.opt2()), "decoded option slot 2");
      check(blade1.enchants().size() == 2
              && "Enchant_Attack_Rare".equals(blade1.enchants().get(0))
              && "Enchant_Crit_High".equals(blade1.enchants().get(1)),
          "decoded EnchantIds matches bound enchants");
      check(EnchantService.loadMarketEnchantIds(blade1.id()).equals(blade1.enchants()),
          "EnchantService.loadMarketEnchantIds returns bound escrowed enchants");

      DecodedProduct botItem =
          all.stream().filter(p -> "bot_herb".equals(p.item())).findFirst().orElseThrow();
      check(botItem.enhanceLevel() == 0 && botItem.durability() == 0.0f
              && botItem.opt0().isEmpty() && botItem.opt1().isEmpty() && botItem.opt2().isEmpty()
              && botItem.enchants().isEmpty(),
          "bot market item gracefully degrades to 0/empty metadata");

      // 2. Field 6 enhance_level filtering.
      List<DecodedProduct> enh10 = query(game, 10, Map.of());
      check(enh10.size() == 1 && "Weapon_Blade_01".equals(enh10.getFirst().item()),
          "minEnhance=10 matches only +12 weapon");
      check(query(game, 13, Map.of()).isEmpty(), "minEnhance=13 returns empty");

      // 3. Field 10 OptionList filtering (numeric threshold, plain option, enchant ID, combined).
      List<DecodedProduct> byAtkOk = query(game, 0, Map.of("AttackPower", 120.0f));
      check(byAtkOk.size() == 1 && "Weapon_Blade_01".equals(byAtkOk.getFirst().item()),
          "OptionList AttackPower>=120 matches Weapon_Blade_01");
      check(query(game, 0, Map.of("AttackPower", 200.0f)).isEmpty(),
          "OptionList AttackPower>=200 filters out 150");
      List<DecodedProduct> byPlainOpt = query(game, 0, Map.of("MaxHp", 0.0f));
      check(byPlainOpt.size() == 1 && "Weapon_Blade_01".equals(byPlainOpt.getFirst().item()),
          "OptionList plain token MaxHp matches Weapon_Blade_01");
      List<DecodedProduct> byEnchant = query(game, 0, Map.of("Enchant_Crit_High", 1.0f));
      check(byEnchant.size() == 1 && "Weapon_Blade_01".equals(byEnchant.getFirst().item()),
          "OptionList enchant ID matches Weapon_Blade_01");
      List<DecodedProduct> combined =
          query(game, 12, Map.of("CriticalRate", 10.0f, "Enchant_Attack_Rare", 0.0f));
      check(combined.size() == 1 && "Weapon_Blade_01".equals(combined.getFirst().item()),
          "combined enhance + option + enchant filter matches Weapon_Blade_01");
      check(query(game, 12, Map.of("DefensePower", 10.0f)).isEmpty(),
          "mismatched option returns empty");
    } finally {
      EnchantService.clearDefaultDatabase();
    }
    verifyAuctionEnchantUnbindAndConservation();
    System.out.println("PASS: Phase9AuctionFilterAndMetadataRegression assertions=" + assertions);
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "expected scalar result for: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private static void seedUnbindScenarioDb(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    Phase9Auction.installSchema(db);
    try (Connection conn = db.open()) {
      EnchantService.ensureSchema(conn);
      WearPreferences.schema(conn);
      MailService.ensureSchema(conn);
    }
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES (1,'seller',''),(2,'buyer','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES "
            + "(1,1,0,'SellerChar',1,70,50000),(2,2,0,'BuyerChar',1,70,50000)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo ("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, MarketCategory TEXT, ItemLevel INTEGER,"
            + " Grade TEXT, BindType TEXT, InventoryTab TEXT, EquipInfo_EquipPart TEXT,"
            + " UsableInfo_UseEffect TEXT, UsableInfo_Params_key TEXT,"
            + " UsableInfo_Params_value TEXT)");
    exec(
        db,
        "INSERT INTO ItemInfo(row_id,Id,MarketCategory,ItemLevel,Grade,BindType,InventoryTab,"
            + "EquipInfo_EquipPart,UsableInfo_UseEffect,UsableInfo_Params_key,"
            + "UsableInfo_Params_value) VALUES "
            + "(10,'Weapon_Blade_01','Weapon',70,'RARE','NONE','EQUIPMENT_TAB','MAIN_WEAPON','','',''),"
            + "(20,'Scroll_Atk_02','Consume',1,'RARE','NONE','CONSUME_TAB','','ENCHANT','EnchantId','Enchant_Atk_02')");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS EnchantInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, AvailableEquipPartInfos TEXT)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS IncreaseStatus("
            + "row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
            + " _ordinal TEXT, Id TEXT, IncreaseType TEXT, Value TEXT)");
    exec(db, "INSERT INTO EnchantInfo VALUES(1,'Enchant_Atk_02','MAIN_WEAPON')");
    exec(
        db,
        "INSERT INTO IncreaseStatus VALUES(1,'EnchantInfo','1','0','AttackPower','PLUS','80')");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
            + "item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
            + "grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1,"
            + "equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
            + "enhance_level) VALUES "
            + "(900,1,900,0,90001,0,'Scroll_Atk_02',20,'RARE',0.0,10,0,1,0),"
            + "(901,2,901,0,90002,0,'Scroll_Atk_02',20,'RARE',0.0,10,0,1,0)");
  }

  private static long insertEnchantedWeapon(Database db, long itemId, long serial, int slot)
      throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
            + "enhance_level) VALUES ("
            + itemId + ",1," + (1000 + slot) + "," + slot + "," + serial
            + ",0,'Weapon_Blade_01',10,'RARE',100.0,1,0,0,10)");
    exec(
        db,
        "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
            + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,"
            + "market_product_id,applied_at) VALUES ("
            + "1," + itemId + ",0,'Enchant_Atk_01','Scroll_Atk_01','RARE','AttackPower',"
            + "'PLUS',45.0,0.0,0," + FIXED_EPOCH_SEC + ")");
    return itemId;
  }

  private static long registerEnchantedListing(
      Database db, Phase9Endgame sellerGame, int slot, long price, long seq) throws Exception {
    Packet reg =
        Phase9GameplayRouter.dispatch(
            sellerGame, wirePacket(0x7373, "Weapon_Blade_01", 0, slot, price, 0, 1), null, 1, seq);
    check(
        reg != null && reg.opcode() == 0x2887 && new PacketReader(reg.body()).u32() == 0L,
        "0x7373 register enchanted weapon succeeded");
    long listingId = queryLong(db, "SELECT max(listing_id) FROM auction_listings");
    long displayedId = -AuctionMarket.FULL_LISTING_OFFSET - listingId;
    check(
        Map.of(0, "Enchant_Atk_01").equals(EnchantService.loadMarketEnchantIds(displayedId)),
        "active listing exposes bound enchant via loadMarketEnchantIds");
    return listingId;
  }

  private static void assertEditableEnchantsAfterRestore(
      Database db, EnchantService svc, long ownerId, long invId, long scrollId, String label)
      throws Exception {
    long boundId =
        queryLong(
            db,
            "SELECT market_product_id FROM character_item_enchants "
                + "WHERE character_id=? AND inventory_id=? AND slot_index=0",
            ownerId, invId);
    check(boundId == 0L, label + ": restored market_product_id must be 0, got " + boundId);
    var replaced = svc.replaceEnchant(ownerId, invId, scrollId, 0, new Random(17));
    check(
        "Enchant_Atk_02".equals(replaced.entry().enchantId()),
        label + ": replaceEnchant must overwrite restored enchant");
    check(
        svc.removeEnchant(ownerId, invId, 0),
        label + ": removeEnchant must return true after restore");
    check(
        svc.queryEnchants(ownerId, invId).isEmpty(),
        label + ": enchant row must be deleted after removeEnchant");
  }

  private static void verifyAuctionEnchantUnbindAndConservation() throws Exception {
    Path dir = Files.createTempDirectory("p9-auction-enchant-unbind-");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Clock clock = Clock.fixed(Instant.ofEpochSecond(FIXED_EPOCH_SEC), ZoneOffset.UTC);
    try (Database db = new Database(dir.resolve("unbind.db").toString(), SoloBalance.from(props))) {
      seedUnbindScenarioDb(db);
      EnchantService.installDefaultDatabase(db);
      EnchantService enchantSvc = new EnchantService(db);
      MailService mailSvc = new MailService(db);
      Phase9Endgame sellerGame = new Phase9Endgame(db, 1L, dir.toString(), clock);

      verifyDirectBuyoutUnbind(db, sellerGame, enchantSvc);
      verifyFullBagCancelMailUnbind(db, sellerGame, enchantSvc, mailSvc);
      verifyUnbidExpiryMailUnbind(db, sellerGame, enchantSvc, mailSvc);
      verifyWonExpiryMailUnbind(db, sellerGame, enchantSvc, mailSvc);
      verifyDirectMarketBindGuard(db, enchantSvc);
    } finally {
      EnchantService.clearDefaultDatabase();
    }
  }

  private static void verifyDirectMarketBindGuard(Database db, EnchantService enchantSvc)
      throws Exception {
    insertEnchantedWeapon(db, 1004L, 80005L, 2);
    try (Connection conn = db.open()) {
      int bound = EnchantService.bindMarketProductEnchants(conn, 1L, -88L, 1004L);
      check(bound == 1, "Scenario C: direct market bind returns 1");
    }
    check(
        Map.of(0, "Enchant_Atk_01").equals(EnchantService.loadMarketEnchantIds(-88L)),
        "Scenario C: loadMarketEnchantIds(-88L) returns bound enchant");
    check(
        !enchantSvc.removeEnchant(1L, 1004L, 0),
        "Scenario C: removeEnchant must return false for market_product_id=-88");
    long scrollBefore =
        queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=900");
    boolean rejected = false;
    try {
      enchantSvc.replaceEnchant(1L, 1004L, 900L, 0, new Random(19));
    } catch (IllegalStateException | java.sql.SQLException expected) {
      rejected = true;
    }
    check(
        rejected
            && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=900")
                == scrollBefore,
        "Scenario C: replaceEnchant must reject market_product_id=-88 without consuming scroll");
  }

  private static void verifyDirectBuyoutUnbind(
      Database db, Phase9Endgame sellerGame, EnchantService enchantSvc) throws Exception {
    insertEnchantedWeapon(db, 1000L, 80001L, 0);
    long listingId = registerEnchantedListing(db, sellerGame, 0, 10_000L, 101L);
    long displayedId = -AuctionMarket.FULL_LISTING_OFFSET - listingId;
    long goldBefore =
        queryLong(db, "SELECT sum(gold) FROM game_character WHERE id IN (1,2)");

    var settlement = Phase9Auction.buyout(db, 2L, listingId, FIXED_EPOCH_SEC + 10L);
    long sellerGold = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
    long buyerGold = queryLong(db, "SELECT gold FROM game_character WHERE id=2");
    long conservationDelta = (sellerGold + buyerGold + settlement.fee()) - goldBefore;
    check(settlement.fee() == 500L && conservationDelta == 0L,
        "Scenario A: buyout gold + 500 fee conserved");
    check(
        queryLong(db, "SELECT count(*) FROM character_inventory WHERE item_id='Weapon_Blade_01'")
            == 1L,
        "Scenario A: unique weapon instance without duplication");
    check(
        EnchantService.loadMarketEnchantIds(displayedId).isEmpty(),
        "Scenario A: loadMarketEnchantIds empty after buyout");
    long buyerItemId =
        queryLong(
            db,
            "SELECT id FROM character_inventory WHERE character_id=2 AND item_id='Weapon_Blade_01'");
    assertEditableEnchantsAfterRestore(db, enchantSvc, 2L, buyerItemId, 901L, "Scenario A");
    exec(db, "DELETE FROM character_inventory WHERE id=" + buyerItemId);
  }

  private static void verifyFullBagCancelMailUnbind(
      Database db, Phase9Endgame sellerGame, EnchantService enchantSvc, MailService mailSvc)
      throws Exception {
    insertEnchantedWeapon(db, 1001L, 80002L, 0);
    long listingId = registerEnchantedListing(db, sellerGame, 0, 10_000L, 102L);
    long displayedId = -AuctionMarket.FULL_LISTING_OFFSET - listingId;
    long itemUid = queryLong(db, "SELECT item_uid FROM auction_listings WHERE listing_id=?", listingId);
    for (int s = 0; s < InventoryDao.SLOT_COUNT; s++) {
      exec(
          db,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
              + "VALUES (1," + (2000 + s) + "," + s + "," + (85000 + s)
              + ",0,'Weapon_Blade_01',10,'RARE',100.0,1,0,0)");
    }

    Phase9Auction.cancelListing(db, 1L, listingId, FIXED_EPOCH_SEC + 20L);
    check(
        EnchantService.loadMarketEnchantIds(displayedId).isEmpty(),
        "Scenario B1: loadMarketEnchantIds empty immediately while in cancel mail");
    check(
        queryLong(
                db,
                "SELECT market_product_id FROM economy_escrow_enchants WHERE item_uid=? AND slot_index=0",
                itemUid)
            == 0L,
        "Scenario B1: escrowed enchant market_product_id unbound to 0 in mail window");

    exec(db, "DELETE FROM character_inventory WHERE character_id=1 AND tab=0 AND slot_index=0");
    long mailId =
        queryLong(db, "SELECT mail_id FROM mail_attachments WHERE item_uid=? AND state='HELD'", itemUid);
    mailSvc.claim(1L, mailId);
    long sellerItemId =
        queryLong(
            db, "SELECT id FROM character_inventory WHERE character_id=1 AND tab=0 AND slot_index=0");
    assertEditableEnchantsAfterRestore(db, enchantSvc, 1L, sellerItemId, 900L, "Scenario B1");
    exec(db, "DELETE FROM character_inventory WHERE character_id=1 AND tab=0");
  }

  private static void verifyUnbidExpiryMailUnbind(
      Database db, Phase9Endgame sellerGame, EnchantService enchantSvc, MailService mailSvc)
      throws Exception {
    insertEnchantedWeapon(db, 1002L, 80003L, 0);
    long listingId = registerEnchantedListing(db, sellerGame, 0, 10_000L, 103L);
    long displayedId = -AuctionMarket.FULL_LISTING_OFFSET - listingId;
    long itemUid = queryLong(db, "SELECT item_uid FROM auction_listings WHERE listing_id=?", listingId);

    var report = Phase9Auction.settleExpiredListings(db, FIXED_EPOCH_SEC + 90_000L);
    check(report.expiredReturned() == 1, "Scenario B2: unbid listing expired and returned");
    check(
        EnchantService.loadMarketEnchantIds(displayedId).isEmpty(),
        "Scenario B2: loadMarketEnchantIds empty while in expiry mail");
    check(
        queryLong(
                db,
                "SELECT market_product_id FROM economy_escrow_enchants WHERE item_uid=? AND slot_index=0",
                itemUid)
            == 0L,
        "Scenario B2: escrowed enchant market_product_id unbound to 0");

    long mailId =
        queryLong(db, "SELECT mail_id FROM mail_attachments WHERE item_uid=? AND state='HELD'", itemUid);
    mailSvc.claim(1L, mailId);
    long sellerItemId =
        queryLong(
            db, "SELECT id FROM character_inventory WHERE character_id=1 AND item_id='Weapon_Blade_01'");
    assertEditableEnchantsAfterRestore(db, enchantSvc, 1L, sellerItemId, 900L, "Scenario B2");
    exec(db, "DELETE FROM character_inventory WHERE id=" + sellerItemId);
  }

  private static void verifyWonExpiryMailUnbind(
      Database db, Phase9Endgame sellerGame, EnchantService enchantSvc, MailService mailSvc)
      throws Exception {
    insertEnchantedWeapon(db, 1003L, 80004L, 0);
    long listingId = registerEnchantedListing(db, sellerGame, 0, 10_000L, 104L);
    long displayedId = -AuctionMarket.FULL_LISTING_OFFSET - listingId;
    long itemUid = queryLong(db, "SELECT item_uid FROM auction_listings WHERE listing_id=?", listingId);
    long goldBefore =
        queryLong(db, "SELECT sum(gold) FROM game_character WHERE id IN (1,2)");

    Phase9Auction.placeBid(db, 2L, listingId, 8_000L, FIXED_EPOCH_SEC + 30L);
    var report = Phase9Auction.settleExpiredListings(db, FIXED_EPOCH_SEC + 90_000L);
    check(report.wonSettled() == 1 && report.totalFees() == 400L,
        "Scenario B3: bid-won listing settled with 400 fee");
    check(
        EnchantService.loadMarketEnchantIds(displayedId).isEmpty(),
        "Scenario B3: loadMarketEnchantIds empty while in winner mail");
    check(
        queryLong(
                db,
                "SELECT market_product_id FROM economy_escrow_enchants WHERE item_uid=? AND slot_index=0",
                itemUid)
            == 0L,
        "Scenario B3: escrowed enchant market_product_id unbound to 0");

    long winnerMailId =
        queryLong(db, "SELECT mail_id FROM mail_attachments WHERE item_uid=? AND state='HELD'", itemUid);
    long proceedsMailId =
        queryLong(
            db,
            "SELECT mail_id FROM p4_mail_delivery WHERE owner=1 AND source_key=?",
            "auction:proceeds:" + listingId);
    mailSvc.claim(2L, winnerMailId);
    mailSvc.claim(1L, proceedsMailId);
    long goldAfter =
        queryLong(db, "SELECT sum(gold) FROM game_character WHERE id IN (1,2)");
    check((goldAfter + report.totalFees()) - goldBefore == 0L,
        "Scenario B3: bid-win gold + fee conserved");
    long buyerItemId =
        queryLong(
            db, "SELECT id FROM character_inventory WHERE character_id=2 AND item_id='Weapon_Blade_01'");
    assertEditableEnchantsAfterRestore(db, enchantSvc, 2L, buyerItemId, 901L, "Scenario B3");
  }
}
