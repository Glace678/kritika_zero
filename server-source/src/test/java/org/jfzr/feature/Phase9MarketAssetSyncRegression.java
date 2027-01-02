// 【模块职责】端到端回归验证 Phase 9 在线市场 0x7373/0x9E6C/0x3356 提交后的 9317 金币、0xED8C 背包与 0xC154 邮件同步。
// 【上游入口与下游输出】在独立临时 SQLite 库构建 GameContext 与 EmbeddedChannel，经 Phase9GameplayRouter.handle 派发二进制帧并校验下行包。
// 【线程模型与不变量】仅使用临时库与固定时钟；单线程验证成功分支同步与失败分支零误推，不修改正式存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 Phase9GameplayRouter 市场同步后运行 python3 server-source/build.py 并执行本回归类。

package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.economy.MailService;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class Phase9MarketAssetSyncRegression {
  private static final long FIXED_EPOCH_SEC = 1_745_000_000L;
  private static final int OP_GOLD_SYNC = 9317;
  private static final int OP_INV_DEF = 0xED8C;
  private static final int OP_MAIL_ARRIVED = 49492;
  private static final long FULL_LISTING_ID = 3_000_000_001L;
  private static final long FULL_LISTING_OID = -AuctionMarket.FULL_LISTING_OFFSET - FULL_LISTING_ID;
  private static int assertions;

  private Phase9MarketAssetSyncRegression() {}

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static Packet wirePacket(int opcode, Object... fields) {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(s -> s.opcode() == opcode)
            .findFirst()
            .orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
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

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    List<Packet> packets = new ArrayList<>();
    Object raw;
    while ((raw = ch.readOutbound()) != null) {
      if (raw instanceof ByteBuf buf) {
        try {
          if (buf.readableBytes() >= FrameCodec.HEADER_LEN) {
            int len = buf.readUnsignedShortLE();
            buf.readUnsignedShortLE();
            int opcode = buf.readUnsignedShortLE();
            int bodyLen = Math.min(buf.readableBytes(), Math.max(0, len - FrameCodec.HEADER_LEN));
            byte[] body = new byte[bodyLen];
            buf.readBytes(body);
            packets.add(new Packet(opcode, body));
          }
        } finally {
          buf.release();
        }
      }
    }
    return packets;
  }

  private static Path resolveResourceRoot() {
    for (Path candidate :
        List.of(
            Path.of("resource-minimal").toAbsolutePath().normalize(),
            Path.of("../resource-minimal").toAbsolutePath().normalize())) {
      if (Files.isDirectory(candidate)) {
        return candidate;
      }
    }
    return Path.of("resource-minimal").toAbsolutePath().normalize();
  }

  private static ServerConfig testConfig(Path dbPath, Path resourceRoot, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1",
        39138,
        39136,
        39135,
        dbPath.toString(),
        resourceRoot.toString(),
        ServerConfig.FrameMode.FRAMED,
        4096,
        "test",
        "COMFORTABLE",
        "127.0.0.1",
        "WARN",
        false,
        65389,
        false,
        false,
        "13",
        false,
        1,
        1,
        1,
        60,
        false,
        "",
        solo);
  }

  private static GameContext openTestGameContext(
      ServerConfig config, Database db, Path resourceRoot) throws Exception {
    var ctor =
        GameContext.class.getDeclaredConstructor(
            ServerConfig.class, Database.class, WaveSpawner.View.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db, WaveSpawner.prepareResourceRoot(resourceRoot.toString()));
  }

  private static Database openSeededDb(Path dbPath) throws Exception {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    EquipmentMigration.apply(db);
    Phase9Endgame.install(db);
    try (Connection conn = db.open()) {
      AuctionListingStore.ensureSchema(conn);
      MailService.ensureSchema(conn);
    }
    seedCatalogAndTables(db);
    seedActorsAndItems(db);
    return db;
  }

  private static void seedCatalogAndTables(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT DEFAULT 'NONE', "
            + "SellPrice INTEGER DEFAULT 10, PriceCategory TEXT DEFAULT 'GOLD', "
            + "Grade TEXT DEFAULT 'MIDDLE', ItemLevel INTEGER DEFAULT 10, "
            + "CanSellTotheShop TEXT DEFAULT 'YES', MaxStackCount INTEGER DEFAULT 10, "
            + "InventoryTab TEXT DEFAULT 'MATERIAL_TAB', MarketCategory TEXT DEFAULT '050200', "
            + "MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100.0, "
            + "EquipInfo_EquipPart TEXT DEFAULT '', src_file TEXT DEFAULT '', "
            + "EquipInfo_Status_key TEXT DEFAULT '', EquipInfo_Status_value REAL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS item_detail("
            + "equip_id INTEGER PRIMARY KEY, attack_power REAL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
            + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    exec(db, "INSERT INTO InventoryExtendLevelInfo VALUES(1,2,0,'GeneralInfo_CN.xml')");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
            + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0, "
            + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
            + "item_row_id INTEGER DEFAULT 0, item_id TEXT NOT NULL, tab INTEGER NOT NULL DEFAULT 3, "
            + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
            + "item_serial_hi INTEGER DEFAULT 0, stack_count INTEGER DEFAULT 1, "
            + "grade TEXT DEFAULT 'MIDDLE', durability REAL DEFAULT 100.0, "
            + "enhance_level INTEGER DEFAULT 0, equipped INTEGER NOT NULL DEFAULT 0, "
            + "option_choice TEXT, expire_time TEXT, created_at INTEGER DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS inventory_tab_map("
            + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL, "
            + "name_cn TEXT NOT NULL, evidence TEXT)");
    exec(
        db,
        "INSERT OR IGNORE INTO inventory_tab_map VALUES "
            + "(0,'ROLE','EQUIPMENT_TAB','装备',''),"
            + "(3,'ROLE','MATERIAL_TAB','材料',''),"
            + "(4,'ROLE','AVATAR_TAB','时装','')");
    exec(db, "CREATE TABLE IF NOT EXISTS locale_text (key TEXT PRIMARY KEY, zh TEXT)");
    exec(db, "INSERT OR IGNORE INTO locale_text(key, zh) VALUES ('test_key', 'test_zh')");
    exec(
        db,
        "INSERT OR IGNORE INTO ItemInfo(row_id,Id,BindType,Grade,ItemLevel,MaxStackCount,"
            + "InventoryTab,MarketCategory,EquipInfo_MaxDurability) VALUES "
            + "(1,'Material_Ore','NONE','MIDDLE',10,10,'MATERIAL_TAB','050200',100.0),"
            + "(2,'Material_Blocker','NONE','MIDDLE',10,1,'MATERIAL_TAB','050200',100.0),"
            + "(3,'Avatar_Coat','NONE','RARE',20,1,'AVATAR_TAB','060100',100.0)");
  }

  private static void seedActorsAndItems(Database db) throws Exception {
    exec(
        db,
        "INSERT INTO account(id,login,password_hash) VALUES "
            + "(1,'seller',''),(2,'buyer',''),(3,'poor','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES "
            + "(1,1,0,'SellerOne',1,70,5000),"
            + "(2,2,0,'BuyerOne',2,70,5000),"
            + "(3,3,0,'PoorOne',2,70,5)");
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES "
            + "(1,0,0,5001,0,'Material_Ore',1,'MIDDLE',100.0,10,0,3)");
    long expires = FIXED_EPOCH_SEC + 3600L;
    exec(
        db,
        "INSERT INTO auction_listings("
            + "listing_id,seller_id,item_uid,origin_uid,item_id,item_row_id,category,grade,"
            + "durability,item_level,stack_count,enhance_level,tab,origin_slot,buyout_price,"
            + "start_bid,current_bid,current_bidder_id,status,created_at,expires_at) VALUES ("
            + FULL_LISTING_ID
            + ",1,90001,90001,'Avatar_Coat',3,'060100','RARE',100.0,20,1,0,4,0,888,0,0,0,'ACTIVE',"
            + FIXED_EPOCH_SEC
            + ","
            + expires
            + ")");
  }

  private static Session makeTownSession(
      GameContext ctx, String id, EmbeddedChannel ch, long accountId, String account, int charId) {
    Session s = new Session(id, ch, Stage.GAME);
    s.accountId(accountId);
    s.account(account);
    s.characterId(charId);
    s.playerSerial(charId * 10);
    s.villageEntry(true);
    ctx.sessions().claimAccountOwnership(s);
    return s;
  }

  private static List<Packet> byOpcode(List<Packet> frames, int opcode) {
    return frames.stream().filter(p -> p.opcode() == opcode).toList();
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> decodeInvItem(Packet invPacket) {
    Map<String, Object> values =
        ActorInventoryNativeCodec.decode(OP_INV_DEF, invPacket.body()).values();
    return (Map<String, Object>) values.get("ItemInfo");
  }

  private static long invLong(Packet invPacket, String key) {
    Map<String, Object> values =
        ActorInventoryNativeCodec.decode(OP_INV_DEF, invPacket.body()).values();
    return ((Number) values.get(key)).longValue();
  }

  private static long itemHash(String itemId) {
    return Integer.toUnsignedLong(ItemHash.of(itemId));
  }

  private static boolean matchesInvItem(Packet invPacket, String itemId, int expectedStack) {
    Map<String, Object> item = decodeInvItem(invPacket);
    long actualHash = ((Number) item.get("ItemHash")).longValue();
    int actualStack = ((Number) item.get("StackCount")).intValue();
    return actualHash == itemHash(itemId) && actualStack == expectedStack;
  }

  private static void verifyRegisterAndCancelSync(
      GameContext ctx, Database db, Session seller, EmbeddedChannel sellerCh, Clock clock)
      throws Exception {
    // 1. 0x7373 部分上架（10 -> 6）
    check(
        Phase9GameplayRouter.handle(ctx, seller, wirePacket(0x7373, "", 3, 0, 100L, 0, 4), null, clock),
        "0x7373 partial register handled");
    List<Packet> partialFrames = drainPackets(sellerCh);
    List<Packet> regReplies = byOpcode(partialFrames, 0x2887);
    check(regReplies.size() == 1 && new PacketReader(regReplies.getFirst().body()).u32() == 0L,
        "0x7373 partial register returns 0x2887 status=0");
    check(byOpcode(partialFrames, OP_GOLD_SYNC).isEmpty(), "0x7373 partial register emits 0 gold sync");
    check(byOpcode(partialFrames, OP_MAIL_ARRIVED).isEmpty(), "0x7373 partial register emits 0 mail sync");
    List<Packet> partialInv = byOpcode(partialFrames, OP_INV_DEF);
    check(partialInv.size() == 1, "0x7373 partial register emits 1 0xED8C packet");
    check(invLong(partialInv.getFirst(), "TabIndex") == 3L && invLong(partialInv.getFirst(), "SlotIndex") == 0L,
        "0x7373 partial 0xED8C targets tab=3 slot=0");
    check(matchesInvItem(partialInv.getFirst(), "Material_Ore", 6),
        "0x7373 partial 0xED8C reflects remaining stack_count=6");

    // 2. 0x7373 整格清空上架（6 -> 0）
    check(
        Phase9GameplayRouter.handle(ctx, seller, wirePacket(0x7373, "", 3, 0, 120L, 0, 6), null, clock),
        "0x7373 full-stack register handled");
    List<Packet> emptyFrames = drainPackets(sellerCh);
    List<Packet> emptyReplies = byOpcode(emptyFrames, 0x2887);
    check(emptyReplies.size() == 1 && new PacketReader(emptyReplies.getFirst().body()).u32() == 0L,
        "0x7373 full-stack register returns 0x2887 status=0");
    check(byOpcode(emptyFrames, OP_GOLD_SYNC).isEmpty(), "0x7373 full-stack emits 0 gold sync");
    List<Packet> emptyInv = byOpcode(emptyFrames, OP_INV_DEF);
    check(emptyInv.size() == 1, "0x7373 full-stack register emits 1 0xED8C empty packet");
    check(invLong(emptyInv.getFirst(), "TabIndex") == 3L && invLong(emptyInv.getFirst(), "SlotIndex") == 0L,
        "0x7373 full-stack 0xED8C targets tab=3 slot=0");
    check(invLong(emptyInv.getFirst(), "DeltaStackCount") == -1L,
        "0x7373 full-stack 0xED8C uses buildEmpty DeltaStackCount=-1");
    check(((Number) decodeInvItem(emptyInv.getFirst()).get("ItemHash")).longValue() == 0L,
        "0x7373 full-stack 0xED8C clears ItemInfo.ItemHash to 0");

    // 3. 0x9E6C 撤单回包（退回第一笔 4 个 Material_Ore）
    long firstOid = scalar(db, "SELECT MIN(oid) FROM p9_trades WHERE owner=1");
    check(firstOid > 0L, "first p9_trades oid exists");
    check(
        Phase9GameplayRouter.handle(ctx, seller, wirePacket(0x9E6C, -firstOid), null, clock),
        "0x9E6C cancel handled");
    List<Packet> cancelFrames = drainPackets(sellerCh);
    List<Packet> cancelReplies = byOpcode(cancelFrames, 0xE8AD);
    check(cancelReplies.size() == 1 && new PacketReader(cancelReplies.getFirst().body()).u32() == 0L,
        "0x9E6C cancel returns 0xE8AD status=0");
    check(byOpcode(cancelFrames, OP_GOLD_SYNC).isEmpty(), "0x9E6C cancel emits 0 gold sync");
    check(byOpcode(cancelFrames, OP_MAIL_ARRIVED).isEmpty(), "0x9E6C cancel-to-bag emits 0 mail sync");
    List<Packet> cancelInv = byOpcode(cancelFrames, OP_INV_DEF);
    check(cancelInv.size() == 1, "0x9E6C cancel-to-bag emits 1 0xED8C packet");
    check(matchesInvItem(cancelInv.getFirst(), "Material_Ore", 4),
        "0x9E6C cancel 0xED8C reflects returned stack_count=4");
  }

  private static void verifyBuySync(
      GameContext ctx, Database db, Session buyer, EmbeddedChannel buyerCh, Clock clock)
      throws Exception {
    Phase9Endgame buyerGame = new Phase9Endgame(db, 2L, resolveResourceRoot().toString(), clock);
    var botOffer =
        buyerGame.market().stream()
            .filter(o -> "Material_Ore".equals(o.item()))
            .findFirst()
            .orElseThrow();

    // 4. 0x3356 黑市购买（正 OID）
    check(
        Phase9GameplayRouter.handle(ctx, buyer, wirePacket(0x3356, botOffer.id(), 2), null, clock),
        "0x3356 bot buy handled");
    List<Packet> botFrames = drainPackets(buyerCh);
    List<Packet> botReplies = byOpcode(botFrames, 0x5380);
    check(botReplies.size() == 1 && new PacketReader(botReplies.getFirst().body()).u32() == 0L,
        "0x3356 bot buy returns 0x5380 status=0");
    long goldAfterBot = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    List<Packet> botGold = byOpcode(botFrames, OP_GOLD_SYNC);
    check(botGold.size() == 1, "0x3356 bot buy emits 1 9317 gold sync");
    check(String.valueOf(goldAfterBot).equals(NativeScalarCodec.decode(botGold.getFirst()).get("Value")),
        "0x3356 bot buy 9317 gold matches DB");
    List<Packet> botInv = byOpcode(botFrames, OP_INV_DEF);
    check(botInv.size() == 1, "0x3356 bot buy emits 1 0xED8C packet");
    check(matchesInvItem(botInv.getFirst(), "Material_Ore", 2),
        "0x3356 bot buy 0xED8C reflects acquired stack_count=2");
    check(byOpcode(botFrames, OP_MAIL_ARRIVED).isEmpty(), "0x3356 bot buy to bag emits 0 mail sync");

    // 5. 0x3356 拍卖行材料购买（负 OID）
    long tradeOid = scalar(db, "SELECT MIN(oid) FROM p9_trades WHERE owner=1 AND qty>=2");
    check(tradeOid > 0L, "active player trade oid exists");
    check(
        Phase9GameplayRouter.handle(ctx, buyer, wirePacket(0x3356, -tradeOid, 2), null, clock),
        "0x3356 player auction material buy handled");
    List<Packet> aucFrames = drainPackets(buyerCh);
    check(byOpcode(aucFrames, 0x5380).size() == 1
            && new PacketReader(byOpcode(aucFrames, 0x5380).getFirst().body()).u32() == 0L,
        "0x3356 auction material buy returns 0x5380 status=0");
    long goldAfterAuc = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    List<Packet> aucGold = byOpcode(aucFrames, OP_GOLD_SYNC);
    check(aucGold.size() == 1
            && String.valueOf(goldAfterAuc).equals(NativeScalarCodec.decode(aucGold.getFirst()).get("Value")),
        "0x3356 auction material buy emits matching 9317 gold sync");
    List<Packet> aucInv = byOpcode(aucFrames, OP_INV_DEF);
    check(aucInv.size() == 1, "0x3356 auction material buy emits 1 0xED8C packet");

    // 6. 0x3356 拍卖行完整物品买断（大负 OID）
    check(
        Phase9GameplayRouter.handle(ctx, buyer, wirePacket(0x3356, FULL_LISTING_OID, 1), null, clock),
        "0x3356 full auction buyout handled");
    List<Packet> fullFrames = drainPackets(buyerCh);
    check(byOpcode(fullFrames, 0x5380).size() == 1
            && new PacketReader(byOpcode(fullFrames, 0x5380).getFirst().body()).u32() == 0L,
        "0x3356 full buyout returns 0x5380 status=0");
    long goldAfterFull = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    List<Packet> fullGold = byOpcode(fullFrames, OP_GOLD_SYNC);
    check(fullGold.size() == 1
            && String.valueOf(goldAfterFull).equals(NativeScalarCodec.decode(fullGold.getFirst()).get("Value")),
        "0x3356 full buyout emits matching 9317 gold sync");
    List<Packet> fullInv = byOpcode(fullFrames, OP_INV_DEF);
    check(fullInv.size() == 1, "0x3356 full buyout emits 1 0xED8C packet");
    check(invLong(fullInv.getFirst(), "TabIndex") == 4L
            && matchesInvItem(fullInv.getFirst(), "Avatar_Coat", 1),
        "0x3356 full buyout 0xED8C syncs Avatar_Coat into AVATAR_TAB");
  }

  private static void verifyFullBagMailFallbackSync(
      GameContext ctx, Database db, Session seller, EmbeddedChannel sellerCh,
      Session buyer, EmbeddedChannel buyerCh, Clock clock) throws Exception {
    // 买家材料页签填满（容量 2 格：把已占格以外再塞满阻挡物）
    exec(
        db,
        "DELETE FROM character_inventory WHERE character_id=2 AND tab=3");
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES "
            + "(2,0,0,7001,0,'Material_Ore',1,'MIDDLE',100.0,2,0,3),"
            + "(2,1,1,7002,0,'Material_Blocker',2,'MIDDLE',100.0,1,0,3)");
    Phase9Endgame buyerGame = new Phase9Endgame(db, 2L, resolveResourceRoot().toString(), clock);
    var botOffer =
        buyerGame.market().stream()
            .filter(o -> "Material_Ore".equals(o.item()))
            .findFirst()
            .orElseThrow();

    // 7. 0x3356 满包购买 9 个 Material_Ore -> 转系统邮件
    check(
        Phase9GameplayRouter.handle(ctx, buyer, wirePacket(0x3356, botOffer.id(), 9), null, clock),
        "0x3356 full-bag mail fallback handled");
    List<Packet> mailBuyFrames = drainPackets(buyerCh);
    check(byOpcode(mailBuyFrames, 0x5380).size() == 1
            && new PacketReader(byOpcode(mailBuyFrames, 0x5380).getFirst().body()).u32() == 0L,
        "0x3356 full-bag mail fallback returns 0x5380 status=0");
    long goldAfterMailBuy = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    List<Packet> mailBuyGold = byOpcode(mailBuyFrames, OP_GOLD_SYNC);
    check(mailBuyGold.size() == 1
            && String.valueOf(goldAfterMailBuy).equals(NativeScalarCodec.decode(mailBuyGold.getFirst()).get("Value")),
        "0x3356 full-bag mail fallback emits 9317 gold sync");
    check(byOpcode(mailBuyFrames, OP_INV_DEF).isEmpty(),
        "0x3356 full-bag mail fallback emits 0 0xED8C packets");
    check(byOpcode(mailBuyFrames, OP_MAIL_ARRIVED).size() == 1,
        "0x3356 full-bag mail fallback emits 1 0xC154 mail arrival notification");

    // 8. 0x9E6C 满包撤单（完整挂牌 auction_listings） -> 转系统邮件
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES "
            + "(1,1,1,7102,0,'Material_Blocker',2,'MIDDLE',100.0,1,0,3)");
    long fullCancelListingId = FULL_LISTING_ID + 1L;
    long fullCancelOid = -AuctionMarket.FULL_LISTING_OFFSET - fullCancelListingId;
    long expires = FIXED_EPOCH_SEC + 3600L;
    exec(
        db,
        "INSERT INTO auction_listings("
            + "listing_id,seller_id,item_uid,origin_uid,item_id,item_row_id,category,grade,"
            + "durability,item_level,stack_count,enhance_level,tab,origin_slot,buyout_price,"
            + "start_bid,current_bid,current_bidder_id,status,created_at,expires_at) VALUES ("
            + fullCancelListingId
            + ",1,90002,90002,'Material_Ore',1,'050200','MIDDLE',100.0,10,9,0,3,0,500,0,0,0,'ACTIVE',"
            + FIXED_EPOCH_SEC
            + ","
            + expires
            + ")");
    check(
        Phase9GameplayRouter.handle(ctx, seller, wirePacket(0x9E6C, fullCancelOid), null, clock),
        "0x9E6C full-bag mail fallback handled");
    List<Packet> mailCancelFrames = drainPackets(sellerCh);
    check(byOpcode(mailCancelFrames, 0xE8AD).size() == 1
            && new PacketReader(byOpcode(mailCancelFrames, 0xE8AD).getFirst().body()).u32() == 0L,
        "0x9E6C full-bag cancel returns 0xE8AD status=0");
    check(byOpcode(mailCancelFrames, OP_GOLD_SYNC).isEmpty(),
        "0x9E6C full-bag cancel emits 0 9317 packets");
    check(byOpcode(mailCancelFrames, OP_INV_DEF).isEmpty(),
        "0x9E6C full-bag cancel emits 0 0xED8C packets");
    check(byOpcode(mailCancelFrames, OP_MAIL_ARRIVED).size() == 1,
        "0x9E6C full-bag cancel emits 1 0xC154 mail arrival notification");
  }

  private static void verifyFailureBranchesEmitZeroSync(
      GameContext ctx, Database db, Session poor, EmbeddedChannel poorCh, Clock clock)
      throws Exception {
    Phase9Endgame poorGame = new Phase9Endgame(db, 3L, resolveResourceRoot().toString(), clock);
    var botOffer =
        poorGame.market().stream()
            .filter(o -> "Material_Ore".equals(o.item()))
            .findFirst()
            .orElseThrow();

    // 余额不足购买 0x3356
    check(
        Phase9GameplayRouter.handle(ctx, poor, wirePacket(0x3356, botOffer.id(), 1), null, clock),
        "insufficient-gold 0x3356 handled");
    assertFailedOnly(drainPackets(poorCh), 0x5380, "0x3356 insufficient gold");

    // 无效 OID 购买 0x3356
    check(
        Phase9GameplayRouter.handle(ctx, poor, wirePacket(0x3356, 999_999_999L, 1), null, clock),
        "invalid-oid 0x3356 handled");
    assertFailedOnly(drainPackets(poorCh), 0x5380, "0x3356 invalid OID");

    // 无效槽位上架 0x7373
    check(
        Phase9GameplayRouter.handle(ctx, poor, wirePacket(0x7373, "", 3, 0, 100L, 0, 1), null, clock),
        "invalid-slot 0x7373 handled");
    assertFailedOnly(drainPackets(poorCh), 0x2887, "0x7373 empty slot");

    // 无效 OID 撤单 0x9E6C
    check(
        Phase9GameplayRouter.handle(ctx, poor, wirePacket(0x9E6C, -999_999L), null, clock),
        "invalid-oid 0x9E6C handled");
    assertFailedOnly(drainPackets(poorCh), 0xE8AD, "0x9E6C invalid OID");
  }

  private static void assertFailedOnly(List<Packet> frames, int replyOp, String label) {
    List<Packet> replies = byOpcode(frames, replyOp);
    check(replies.size() == 1 && new PacketReader(replies.getFirst().body()).u32() == 1L,
        label + " returns status=1");
    check(byOpcode(frames, OP_GOLD_SYNC).isEmpty(), label + " emits 0 9317 packets");
    check(byOpcode(frames, OP_INV_DEF).isEmpty(), label + " emits 0 0xED8C packets");
    check(byOpcode(frames, OP_MAIL_ARRIVED).isEmpty(), label + " emits 0 0xC154 packets");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p9-market-asset-sync-");
    Path dbPath = dir.resolve("market-sync.db");
    Path resourceRoot = resolveResourceRoot();
    Clock clock = Clock.fixed(Instant.ofEpochSecond(FIXED_EPOCH_SEC), ZoneOffset.UTC);
    try (Database db = openSeededDb(dbPath)) {
      ServerConfig config = testConfig(dbPath, resourceRoot, db.solo());
      try (GameContext ctx = openTestGameContext(config, db, resourceRoot)) {
        EmbeddedChannel sellerCh = new EmbeddedChannel();
        EmbeddedChannel buyerCh = new EmbeddedChannel();
        EmbeddedChannel poorCh = new EmbeddedChannel();
        try {
          Session seller = makeTownSession(ctx, "p9-seller", sellerCh, 1L, "seller", 1);
          Session buyer = makeTownSession(ctx, "p9-buyer", buyerCh, 2L, "buyer", 2);
          Session poor = makeTownSession(ctx, "p9-poor", poorCh, 3L, "poor", 3);
          verifyRegisterAndCancelSync(ctx, db, seller, sellerCh, clock);
          verifyBuySync(ctx, db, buyer, buyerCh, clock);
          verifyFullBagMailFallbackSync(ctx, db, seller, sellerCh, buyer, buyerCh, clock);
          verifyFailureBranchesEmitZeroSync(ctx, db, poor, poorCh, clock);
        } finally {
          sellerCh.finishAndReleaseAll();
          buyerCh.finishAndReleaseAll();
          poorCh.finishAndReleaseAll();
        }
      }
    } finally {
      try (var walk = Files.walk(dir)) {
        walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
    System.out.println("PASS: Phase9MarketAssetSyncRegression (" + assertions + " assertions)");
  }
}
