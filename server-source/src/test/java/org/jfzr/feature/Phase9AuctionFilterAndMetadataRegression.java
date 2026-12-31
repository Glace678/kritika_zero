// 【模块职责】回归验证 0x7373 带强化/词条/附魔装备挂牌、0x4498 真实过滤与 0x004F 二进制解码还原。
// 【上游入口与下游输出】在独立临时 SQLite 库中调用 Phase9GameplayRouter，校验 MarketProductInfo 线协议字段。
// 【线程模型与不变量】使用 try/finally 清理 EnchantService 默认库引用，不污染正式库或同进程测试。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 AuctionMarket 过滤或 Phase9MarketPayloads 编码后运行本回归类。

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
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
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.EnchantService;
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

  private static List<DecodedProduct> decode930F(Packet reply) {
    check(reply != null && reply.opcode() == 0x930F, "expected 0x930F reply");
    PacketReader reader = new PacketReader(reply.body());
    check(reader.u32() == 0L, "0x930F status must be 0");
    expectObject(reader, "CurrentServerDate", "DateTime");
    reader.u64();
    int count = expectGroup(reader, "Products", false);
    var out = new ArrayList<DecodedProduct>(count);
    for (int i = 0; i < count; i++) {
      out.add(decodeSingleProduct(reader, i));
    }
    check(reader.remaining() == 0, "0x930F payload fully consumed");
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

  private static void verifyDirectPayloadWrite(DecodedProduct enchanted, DecodedProduct bot) {
    var rows =
        List.of(
            new Phase9Auction.Product(
                bot.id(), bot.seller(), bot.category(), bot.item(), bot.level(), bot.grade(),
                bot.price(), bot.stock(), FIXED_EPOCH_SEC + 1800L, 0, 0.0, "", Map.of()),
            new Phase9Auction.Product(
                enchanted.id(), enchanted.seller(), enchanted.category(), enchanted.item(),
                enchanted.level(), enchanted.grade(), enchanted.price(), enchanted.stock(),
                FIXED_EPOCH_SEC + 86400L, enchanted.enhanceLevel(), enchanted.durability(),
                enchanted.opt0() + "|" + enchanted.opt1() + "|" + enchanted.opt2(),
                enchanted.enchants()));
    var view = new Phase9Auction.View(rows, 1, 0L, 0, 0L, 0, 0.0, 0L);
    var shape4498 =
        Phase9Wire.shapes().stream().filter(s -> s.opcode() == 0x4498).findFirst().orElseThrow();
    var w4498 = new PacketWriter().u32(0);
    Phase9MarketPayloads.write(
        w4498, new Phase9Wire.Request(shape4498, List.of()), 0, view, FIXED_EPOCH_SEC);
    List<DecodedProduct> decoded4498 = decode004F(new Packet(0x004F, w4498.toByteArray()));
    check(decoded4498.size() == 2 && decoded4498.get(0).enchants().isEmpty()
            && decoded4498.get(1).enchants().equals(enchanted.enchants()),
        "Phase9MarketPayloads.write 0x4498 preserves enchants without default DB");
    var shape3894 =
        Phase9Wire.shapes().stream().filter(s -> s.opcode() == 0x3894).findFirst().orElseThrow();
    var w3894 = new PacketWriter().u32(0);
    Phase9MarketPayloads.write(
        w3894, new Phase9Wire.Request(shape3894, List.of()), 0, view, FIXED_EPOCH_SEC);
    List<DecodedProduct> decoded3894 = decode930F(new Packet(0x930F, w3894.toByteArray()));
    check(decoded3894.size() == 2 && decoded3894.get(0).enchants().isEmpty()
            && decoded3894.get(1).enchants().equals(enchanted.enchants()),
        "Phase9MarketPayloads.write 0x3894 preserves enchants without default DB");
  }

  private static void verifyMarketRoutesWithoutDefaultDb(
      Phase9Endgame game, DecodedProduct expectedBlade1, DecodedProduct expectedBot, String label)
      throws Exception {
    verifyDirectPayloadWrite(expectedBlade1, expectedBot);
    List<DecodedProduct> res4498 = query(game, 0, Map.of());
    check(res4498.size() == 3, label + ": 0x4498 returns 3 products");
    DecodedProduct b1 =
        res4498.stream().filter(p -> "Weapon_Blade_01".equals(p.item())).findFirst().orElseThrow();
    DecodedProduct bot =
        res4498.stream().filter(p -> "bot_herb".equals(p.item())).findFirst().orElseThrow();
    check(b1.enchants().equals(expectedBlade1.enchants()) && bot.enchants().isEmpty(),
        label + ": 0x4498 decoded EnchantIds matches baseline");

    Packet reply3894 = Phase9GameplayRouter.dispatch(game, wirePacket(0x3894), null, 1, 101L);
    List<DecodedProduct> res3894 = decode930F(reply3894);
    check(res3894.size() == 2, label + ": 0x3894 returns 2 seller products");
    DecodedProduct myBlade1 =
        res3894.stream().filter(p -> "Weapon_Blade_01".equals(p.item())).findFirst().orElseThrow();
    DecodedProduct myBlade2 =
        res3894.stream().filter(p -> "Weapon_Blade_02".equals(p.item())).findFirst().orElseThrow();
    check(myBlade1.enchants().equals(expectedBlade1.enchants()) && myBlade2.enchants().isEmpty(),
        label + ": 0x3894 decoded EnchantIds matches baseline");
  }

  private static void verifyNoEncoderEnchantFallback(
      Phase9Endgame game,
      Path dir,
      Properties props,
      DecodedProduct expectedBlade1,
      DecodedProduct expectedBot)
      throws Exception {
    Path corruptFile = dir.resolve("corrupt-enchant-default.db");
    Files.writeString(corruptFile, "NOT_A_VALID_SQLITE_HEADER", StandardCharsets.UTF_8);
    try (Database corruptDb = Database.readOnlySnapshot(corruptFile, SoloBalance.from(props))) {
      EnchantService.installDefaultDatabase(corruptDb);
      boolean threwOnCorrupt = false;
      try {
        EnchantService.loadMarketEnchantIds(expectedBot.id());
      } catch (IllegalStateException expected) {
        threwOnCorrupt = true;
      }
      check(threwOnCorrupt, "corrupt defaultDatabase triggers IllegalStateException on direct load");
      verifyMarketRoutesWithoutDefaultDb(game, expectedBlade1, expectedBot, "corrupt defaultDb");

      EnchantService.clearDefaultDatabase();
      verifyMarketRoutesWithoutDefaultDb(game, expectedBlade1, expectedBot, "cleared defaultDb");
    } finally {
      EnchantService.clearDefaultDatabase();
    }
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

      // 4. 编码阶段不再依赖 EnchantService 默认库：默认库损坏或清空时仍正常编码并返回附魔数据。
      verifyNoEncoderEnchantFallback(game, dir, props, blade1, botItem);
    } finally {
      EnchantService.clearDefaultDatabase();
    }
    System.out.println("PASS: Phase9AuctionFilterAndMetadataRegression assertions=" + assertions);
  }
}
