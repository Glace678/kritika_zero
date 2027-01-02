/* 【模块职责】验证 0xFA1F 批量出售在追踪/聚合双路径下的回购预览捕获、0x1561 推送、0xBF00 赎回与 16 槽淘汰同步。
 * 【上游入口与下游输出】隔离临时 SQLite + EmbeddedChannel 经 P12WaveRouter/EconomyPacketRouter 验证全链路闭环。
 * 【线程模型与不变量】单 JVM 临时目录隔离执行，确保 track2_merchant_preview 与 track2_merchant_sale 1:1 匹配且金币物品守恒。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 P12TownConvenienceService、P12InventoryTransformService 或 P12StockSyncSender 后复跑本测试。
 */

package org.jfzr.economy.zenith;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.BuyBackService;
import org.jfzr.economy.EconomyPacketRouter;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12TownConvenienceService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.WriteTxn;
import org.jfzr.game.GameContext;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeItemCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class P12BatchSellRebuyPreviewSyncTest {
  private static final String VENDOR = "Gilbert";
  private static final int OP_REBUY_LIST = 0x1561;
  private static final int OP_REBUY_RESTORE = 0xBF00;
  private static final int OP_SLOT_SYNC = 60812;
  private static final int OP_GOLD_SYNC = 9317;
  private static final int OP_BATCH_SELL = P12InventoryTransformService.OP_SHOP_SELL_ITEMS;

  private P12BatchSellRebuyPreviewSyncTest() {}

  public static void main(String[] args) throws Exception {
    int total = 0;
    total += verifyTrackedPathBatchSellPreviewPublishAndRebuy();
    total += verifyAggregatePathBatchSellPreviewCapture();
    total += verifyMixedSingleAndBatchEvictionSync16Limit();
    total += verifyVanillaAndMinimalSchemaCompatibility();
    System.out.println("PASS P12BatchSellRebuyPreviewSyncTest checks=" + total);
  }

  private static int verifyTrackedPathBatchSellPreviewPublishAndRebuy() throws Exception {
    try (var fx = new LedgerFixture()) {
      prepareFullBuyBackSchema(fx);
      fx.insert(1, 1, 1, 9101L, 2, 5);
      byte[] body = buildBatchSell(ItemHash.of(VENDOR), new int[][] {{1, 1, 2}});
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(fx.directory, fx.db)) {
        Session online = makeRegisteredSession(ctx, "tracked-1", ch, 1);
        drainPackets(ch);
        fx.check(
            P12WaveRouter.tryHandle(ctx, online, LedgerFixture.signed(OP_BATCH_SELL, body)),
            "tracked online 0xFA1F handled");
        List<Packet> frames = drainPackets(ch);
        assertPostCommitOrder(fx, frames);
        List<Long> prices = decodeRebuyPrices(requireOpcode(frames, OP_REBUY_LIST));
        fx.check(prices.size() == 1 && prices.get(0) == 500L, "0x1561 advertises batch sale price 500");
        fx.check(
            fx.value("SELECT count(*) FROM track2_merchant_preview WHERE length(item) > 0") == 1,
            "tracked path captured non-empty preview blob");
        fx.check(
            fx.value(
                    "SELECT count(*) FROM track2_merchant_sale s JOIN track2_merchant_preview p ON p.sale=s.id")
                == 1,
            "sale and preview rows 1:1 joined");

        sendRebuy(ctx, online, 0L);
        List<Packet> rebuyFrames = drainPackets(ch);
        assertRebuySucceeded(fx, rebuyFrames, 0L);
        fx.wallet(1, 1_000_000L, 10_000L);
        fx.check(
            fx.value("SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=1 AND item_id='Potion'")
                == 5,
            "potion count conserved after 0xBF00 restore");
        fx.check(fx.value("SELECT count(*) FROM track2_merchant_sale") == 0, "sale row cleared");
        fx.check(fx.value("SELECT count(*) FROM track2_merchant_preview") == 0, "preview row cleared");
        P12WaveRouter.shutdownBatchEngine(fx.db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(fx.db);
        ch.finishAndReleaseAll();
      }
      return fx.checks();
    }
  }

  private static int verifyAggregatePathBatchSellPreviewCapture() throws Exception {
    Path dir = Files.createTempDirectory("p12-agg-rebuy-");
    try (Database db =
        new Database(dir.resolve("fixture.db").toString(), SoloBalance.from(new Properties()))) {
      seedAggregateSchemaWithoutSlotKey(db);
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(dir, db)) {
        Session online = makeRegisteredSession(ctx, "agg-1", ch, 1);
        drainPackets(ch);
        byte[] body = buildBatchSell(ItemHash.of(VENDOR), new int[][] {{1, 1, 2}});
        check(
            P12WaveRouter.tryHandle(ctx, online, LedgerFixture.signed(OP_BATCH_SELL, body)),
            "aggregate online 0xFA1F handled");
        List<Packet> frames = drainPackets(ch);
        List<Long> prices = decodeRebuyPrices(requireOpcode(frames, OP_REBUY_LIST));
        check(prices.size() == 1 && prices.get(0) == 500L, "aggregate 0x1561 advertises price 500");
        try (Connection c = db.open()) {
          check(
              UnifiedGameLedgerRepository.scalar(
                      c, "SELECT count(*) FROM track2_merchant_preview WHERE length(item) > 0")
                  == 1,
              "aggregate path captured preview blob");
          check(
              UnifiedGameLedgerRepository.scalar(
                      c, "SELECT count(*) FROM track2_merchant_sale")
                  == 1,
              "aggregate path wrote sale row");
          check(
              UnifiedGameLedgerRepository.scalar(c, "SELECT gold FROM game_character WHERE id=1")
                  == 1_000_500L,
              "aggregate path credited gold");
        }
        P12WaveRouter.shutdownBatchEngine(db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
        ch.finishAndReleaseAll();
      }
      return 5;
    } finally {
      deleteTree(dir);
    }
  }

  private static int verifyMixedSingleAndBatchEvictionSync16Limit() throws Exception {
    try (var fx = new LedgerFixture()) {
      prepareFullBuyBackSchema(fx);
      fx.insert(1, 1, 1, 9201L, 2, 100);
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(fx.directory, fx.db)) {
        Session online = makeRegisteredSession(ctx, "evict-1", ch, 1);
        for (int i = 0; i < 3; i++) {
          TownShopSync.sell(fx.db, 1L, VENDOR, 1, 1, 1);
        }
        List<Packet> lastFrames = List.of();
        for (int i = 1; i <= 15; i++) {
          drainPackets(ch);
          int qty = (i % 3) + 1;
          byte[] body = buildBatchSell(ItemHash.of(VENDOR), new int[][] {{1, 1, qty}});
          fx.check(
              P12WaveRouter.tryHandle(ctx, online, LedgerFixture.signed(OP_BATCH_SELL, body)),
              "batch sell #" + i + " handled");
          lastFrames = drainPackets(ch);
        }
        fx.check(
            fx.value("SELECT count(*) FROM track2_merchant_sale WHERE owner=1") == BuyBackService.LIMIT,
            "sale table retains exact 16 rows");
        fx.check(
            fx.value("SELECT count(*) FROM track2_merchant_preview") == BuyBackService.LIMIT,
            "preview table retains exact 16 rows via cascade");
        fx.check(
            fx.value(
                    "SELECT count(*) FROM track2_merchant_sale s JOIN track2_merchant_preview p ON p.sale=s.id")
                == BuyBackService.LIMIT,
            "all 16 retained rows have matching previews");
        List<Long> wirePrices = decodeRebuyPrices(requireOpcode(lastFrames, OP_REBUY_LIST));
        List<BuyBackService.Offer> dbOffers = new BuyBackService(fx.db).list(1L, VENDOR);
        fx.check(wirePrices.size() == BuyBackService.LIMIT, "latest 0x1561 has 16 offers");
        fx.check(dbOffers.size() == BuyBackService.LIMIT, "BuyBackService.list has 16 offers");
        for (int i = 0; i < BuyBackService.LIMIT; i++) {
          long expectedPrice = dbOffers.get(BuyBackService.LIMIT - 1 - i).total();
          fx.check(
              wirePrices.get(i) == expectedPrice,
              "0x1561 price at index " + i + " matches BuyBackService.list");
        }
        sendRebuy(ctx, online, 0L);
        assertRebuySucceeded(fx, drainPackets(ch), 0L);
        fx.check(
            fx.value("SELECT count(*) FROM track2_merchant_sale") == BuyBackService.LIMIT - 1,
            "0xBF00 redeemed oldest retained offer");
        P12WaveRouter.shutdownBatchEngine(fx.db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(fx.db);
        ch.finishAndReleaseAll();
      }
      return fx.checks();
    }
  }

  private static int verifyVanillaAndMinimalSchemaCompatibility() throws Exception {
    int checks = 0;
    Path vanillaDir = Files.createTempDirectory("p12-vanilla-rebuy-");
    try (Database db = new Database(vanillaDir.resolve("fixture.db").toString(), SoloBalance.VANILLA)) {
      seedVanillaWithBuyBackTables(db);
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(vanillaDir, db)) {
        Session online = makeRegisteredSession(ctx, "vanilla-1", ch, 1);
        drainPackets(ch);
        byte[] body = buildBatchSell(ItemHash.of(VENDOR), new int[][] {{1, 1, 2}});
        check(
            P12WaveRouter.tryHandle(ctx, online, LedgerFixture.signed(OP_BATCH_SELL, body)),
            "vanilla online 0xFA1F handled");
        List<Packet> frames = drainPackets(ch);
        check(
            frames.stream().noneMatch(p -> p.opcode() == OP_REBUY_LIST),
            "vanilla mode does not emit 0x1561");
        try (Connection c = db.open()) {
          check(
              UnifiedGameLedgerRepository.scalar(c, "SELECT count(*) FROM track2_merchant_sale") == 1,
              "vanilla mode still records buyback sale");
          check(
              UnifiedGameLedgerRepository.scalar(
                      c, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='track2_merchant_preview'")
                  == 0,
              "vanilla mode does not create preview table");
        }
        checks += 4;
        P12WaveRouter.shutdownBatchEngine(db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
        ch.finishAndReleaseAll();
      }
    } finally {
      deleteTree(vanillaDir);
    }

    Path minDir = Files.createTempDirectory("p12-min-rebuy-");
    try (Database db =
        new Database(minDir.resolve("minimal.db").toString(), SoloBalance.from(new Properties()))) {
      try (Connection c = db.open(); Statement st = c.createStatement()) {
        st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL, dia INTEGER NOT NULL, updated_at TEXT)");
        st.execute("INSERT INTO game_character(id,gold,dia) VALUES (1,1000,0)");
        st.execute(
            "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, tab INTEGER NOT NULL DEFAULT 0, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0)");
        st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, SellPrice INTEGER, CanSellTotheShop TEXT)");
        st.execute("INSERT INTO ItemInfo(row_id,Id,SellPrice,CanSellTotheShop) VALUES (10,'Potion',250,'true')");
        st.execute("INSERT INTO character_inventory(character_id,tab,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,stack_count,equipped) VALUES (1,1,0,0,9001,0,'Potion',10,5,0)");
      }
      var res =
          P12TownConvenienceService.sellInventoryItemsAtomic(
              new P12WaveStateDao(db), 1, List.of(new P12StockSaveBridge.SellItemRequest(1, 0, 2)), VENDOR, true);
      check(res.applied() && res.primaryId() == 500L && res.secondaryValue() == 1500L, "minimal schema commits");
      checks += 1;
    } finally {
      deleteTree(minDir);
    }
    return checks;
  }

  private static void assertPostCommitOrder(LedgerFixture fx, List<Packet> frames) {
    int slotIdx = firstIndex(frames, OP_SLOT_SYNC);
    int goldIdx = firstIndex(frames, OP_GOLD_SYNC);
    int rebuyIdx = firstIndex(frames, OP_REBUY_LIST);
    fx.check(slotIdx >= 0, "60812 emitted");
    fx.check(goldIdx > slotIdx, "9317 emitted after 60812");
    fx.check(rebuyIdx > goldIdx, "0x1561 emitted after 9317");
  }

  private static int firstIndex(List<Packet> frames, int opcode) {
    for (int i = 0; i < frames.size(); i++) {
      if (frames.get(i).opcode() == opcode) {
        return i;
      }
    }
    return -1;
  }

  private static void sendRebuy(GameContext ctx, Session session, long index) {
    byte[] body = new PacketWriter().u32(index).u32(0).toByteArray();
    check(
        EconomyPacketRouter.tryHandle(ctx, session, LedgerFixture.signed(OP_REBUY_RESTORE, body)),
        "0xBF00 handled");
  }

  private static void assertRebuySucceeded(LedgerFixture fx, List<Packet> replies, long index) {
    PacketReader reader = new PacketReader(requireOpcode(replies, OP_REBUY_RESTORE).body());
    long gotIdx = reader.u32();
    long gotRes = reader.u32();
    fx.check(
        gotIdx == index && gotRes == 0L,
        "0xBF00 result=0 (got idx=" + gotIdx + ", res=" + gotRes + ", replies=" + replies.size() + ")");
  }

  private static Packet requireOpcode(List<Packet> packets, int opcode) {
    return packets.stream()
        .filter(p -> p.opcode() == opcode)
        .findFirst()
        .orElseThrow(() -> new AssertionError("Missing opcode 0x" + Integer.toHexString(opcode)));
  }

  private static List<Long> decodeRebuyPrices(Packet packet) {
    byte[] body = packet.body();
    PacketReader reader = new PacketReader(body);
    reader.bytes(reader.u16() * 2);
    reader.bytes(reader.u16() * 2);
    check(reader.u16() == OpcodeHash.hash16("RebuyItems") && reader.u16() == 14652, "RebuyItems header");
    int count = Math.toIntExact(reader.u32());
    List<Long> prices = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      check(reader.u16() == OpcodeHash.hash16("item_" + i), "item tag");
      check(reader.u16() == OpcodeHash.hash16("Apple::PlayerInfo::RebuyInfo"), "RebuyInfo tag");
      check(reader.u16() == OpcodeHash.hash16("Item"), "Item tag");
      var decoded = NativeItemCodec.decodePrefix(body, reader.position());
      reader = new PacketReader(body, decoded.end());
      prices.add(reader.u32());
    }
    check(reader.remaining() == 0, "0x1561 exact length");
    return prices;
  }

  private static void seedCommonCatalogAndNpc(Statement st) throws Exception {
    st.execute("INSERT OR IGNORE INTO account(id,login,password_hash) VALUES (101,'LedgerAlice','test')");
    st.execute("INSERT INTO game_character(id,name,account_id,gold,dia,level,class_id,slot_index) VALUES (1,'LedgerAlice',101,1000000,10000,60,1,0)");
    st.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT, Grade TEXT DEFAULT 'MIDDLE', ItemLevel INTEGER DEFAULT 1, MaxStackCount INTEGER DEFAULT 9999, EquipInfo_EquipPart TEXT, EquipInfo_MaxDurability REAL DEFAULT 100.0, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, src_file TEXT DEFAULT 'Item.xml', SellPrice INTEGER, CanSellTotheShop TEXT)");
    st.execute("INSERT INTO ItemInfo(row_id,Id,InventoryTab,SellPrice,CanSellTotheShop) VALUES (2,'Potion','CONSUME_TAB',250,'true')");
    st.execute("CREATE TABLE IF NOT EXISTS FixedNpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, Shop_table TEXT, Shop_row_id INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, IsCanonical INTEGER NOT NULL DEFAULT 1)");
    st.execute("INSERT INTO ShopInfo(row_id,Id,IsCanonical) VALUES (1,'Shop_Gilbert',1)");
    st.execute("INSERT INTO FixedNpcInfo(row_id,Id,Shop_table,Shop_row_id) VALUES (1,'Gilbert','ShopInfo',1)");
    st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL DEFAULT 0)");
  }

  private static void seedAggregateSchemaWithoutSlotKey(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement st = c.createStatement()) {
      new P12WaveStateDao(db).ensureSchema(c);
      st.execute("DROP TABLE IF EXISTS character_inventory");
      st.execute(
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 2, grade TEXT NOT NULL DEFAULT 'MIDDLE', durability REAL NOT NULL DEFAULT 100.0, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, expire_time TEXT, option_choice TEXT, created_at TEXT DEFAULT '2026-01-01')");
      seedCommonCatalogAndNpc(st);
      st.execute("INSERT INTO character_inventory(character_id,tab,slot_index,item_serial,item_serial_hi,item_id,item_row_id,stack_count) VALUES (1,1,1,9301,0,'Potion',2,5)");
    }
  }

  private static void seedVanillaWithBuyBackTables(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement st = c.createStatement()) {
      new P12WaveStateDao(db).ensureSchema(c);
      try (var tx = new WriteTxn(c)) {
        LedgerSchema.install(c);
        tx.commit();
      }
      seedCommonCatalogAndNpc(st);
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 2, grade TEXT NOT NULL DEFAULT 'MIDDLE', durability REAL NOT NULL DEFAULT 100.0, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, expire_time TEXT, option_choice TEXT, created_at TEXT DEFAULT '2026-01-01')");
      st.execute("INSERT INTO character_inventory(character_id,tab,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,stack_count) VALUES (1,1,65537,1,9401,0,'Potion',2,5)");
    }
  }

  private static void prepareFullBuyBackSchema(LedgerFixture fx) throws Exception {
    fx.db.applySchema();
    new P12WaveStateDao(fx.db).ensureSchema(fx.observer);
    try (var tx = new WriteTxn(fx.observer)) {
      LedgerSchema.install(fx.observer);
      tx.commit();
    }
    for (String col : List.of(
        "class_id", "level", "exp", "slot_index",
        "part_head", "part_upper", "part_lower", "part_hand", "part_foot", "part_face", "part_eye",
        "color_head", "color_upper", "color_lower", "color_hand", "color_foot", "color_face", "color_eye")) {
      fx.exec("ALTER TABLE game_character ADD COLUMN " + col + " INTEGER DEFAULT 0");
    }
    fx.exec("INSERT OR IGNORE INTO account(id,login,password_hash) VALUES (101,'LedgerAlice','test')");
    fx.exec("UPDATE game_character SET level=60, class_id=1 WHERE id=1");
    fx.exec("ALTER TABLE character_inventory ADD COLUMN created_at TEXT DEFAULT '2026-01-01'");
    fx.exec("ALTER TABLE ItemInfo ADD COLUMN EquipInfo_MaxDurability REAL DEFAULT 100.0");
    fx.exec("ALTER TABLE ItemInfo ADD COLUMN src_file TEXT DEFAULT 'Item.xml'");
    fx.exec("ALTER TABLE ItemInfo ADD COLUMN EquipInfo_Status_key TEXT");
    fx.exec("ALTER TABLE ItemInfo ADD COLUMN EquipInfo_Status_value TEXT");
    fx.exec("ALTER TABLE ItemInfo ADD COLUMN PriceCategory TEXT DEFAULT 'MATERIAL'");
    fx.exec("UPDATE ItemInfo SET SellPrice=250, CanSellTotheShop='true' WHERE row_id=2");
    fx.exec("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL DEFAULT 0)");
    fx.exec("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
    fx.exec("CREATE TABLE IF NOT EXISTS p3_dye(instance INTEGER NOT NULL REFERENCES character_inventory(id) ON DELETE CASCADE, channel INTEGER NOT NULL, color INTEGER NOT NULL, PRIMARY KEY(instance,channel))");
    fx.exec("CREATE TABLE IF NOT EXISTS economy_enhance_pity(instance_id INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL, level INTEGER NOT NULL, misses INTEGER NOT NULL)");
    fx.exec("CREATE TABLE IF NOT EXISTS FixedNpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, Shop_table TEXT, Shop_row_id INTEGER)");
    fx.exec("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, IsCanonical INTEGER NOT NULL DEFAULT 1)");
    fx.exec("CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER PRIMARY KEY, code TEXT NOT NULL, scope TEXT NOT NULL)");
    fx.exec("INSERT INTO inventory_tab_map(tab_value,code,scope) VALUES (0,'EQUIPMENT_TAB','ROLE'),(1,'CONSUME_TAB','ROLE')");
    fx.exec("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
    fx.exec("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    fx.exec("INSERT INTO InventoryExtendLevelInfo(ExpandLevel,SlotSize,CashInventoryNumber,src_file) VALUES (1,32,0,'GeneralInfo_CN.xml')");
    fx.exec("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INTEGER)");
    fx.exec("INSERT OR REPLACE INTO ClassInfo(row_id,Id,ClassType) VALUES (1,'WARRIOR',1)");
    fx.exec("INSERT INTO ShopInfo(row_id,Id,IsCanonical) VALUES (1,'Shop_Gilbert',1)");
    fx.exec("INSERT INTO FixedNpcInfo(row_id,Id,Shop_table,Shop_row_id) VALUES (1,'Gilbert','ShopInfo',1)");
  }

  private static Session makeRegisteredSession(
      GameContext ctx, String id, EmbeddedChannel ch, int characterId) {
    Session online = new Session(id, ch, Stage.GAME);
    online.account("LedgerAlice");
    online.accountId(101L);
    online.characterId(characterId);
    online.playerSerial(501);
    online.villageEntry(true);
    online.combatPlayerHp(100.0);
    online.questNpc(10, VENDOR);
    ctx.sessions().add(online);
    ctx.sessions().claimAccountOwnership(online);
    return online;
  }

  private static byte[] buildBatchSell(int fixedNpcHash, int[][] entries) {
    var writer = new PacketWriter()
        .u32(Integer.toUnsignedLong(fixedNpcHash))
        .u16(OpcodeHash.hash16("Items"))
        .u16(P12BinaryWireCodec.ARRAY_TYPE_TAG)
        .u32(entries.length);
    int element = OpcodeHash.hash16("Apple::Protocol::ToServer::ShopSystem::SellItems::Item");
    for (int i = 0; i < entries.length; i++) {
      writer.u16(P12BinaryWireCodec.itemTag16(i)).u16(element)
          .u32(entries[i][0]).u32(entries[i][1]).u32(entries[i][2]);
    }
    return writer.toByteArray();
  }

  private static GameContext openGameContext(Path dir, Database db) throws Exception {
    String prevDb = System.getProperty("jfzr.db.path");
    System.setProperty("jfzr.db.path", dir.resolve("fixture.db").toString());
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

  private static void check(boolean ok, String detail) {
    if (!ok) {
      throw new AssertionError(detail);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
