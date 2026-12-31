// 【模块职责】验证 RebuyWire.publish 的未过期过滤、16 槽上限、缺列兼容及 1..999 堆叠回购无套利与重复回购拦截。
// 【上游入口与下游输出】隔离临时 SQLite + 最小资源夹具 + EmbeddedChannel -> TownShopSync / RebuyWire / EconomyPacketRouter。
// 【线程模型与不变量】单 JVM 临时目录隔离执行，确保 0x1561 与 VIEW 缓存同 BuyBackService.list 100% 一致，金币与库存守恒。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 RebuyWire.publish、BuyBackService 过期口径或 0xBF00 路由后重跑本回归。
package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.economy.BuyBackService;
import org.jfzr.economy.EconomyPacketRouter;
import org.jfzr.economy.RebuyWire;
import org.jfzr.feature.FeatureDb;
import org.jfzr.game.GameContext;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeItemCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L134RebuyWireExpiryTest {
  private static final String VENDOR = "Ep01VillageMerchant_Tanguri";
  private static final String GEAR_ID = "EQ_L134_Sword_01";
  private static final String STACK_ID = "MAT_L134_Stack_01";
  private static final String PAST_EXPIRE = "2000-01-01 00:00:00";
  private static final String FUTURE_EXPIRE = "2099-12-31 23:59:59";
  private static final String MALFORMED_EXPIRE = "not-a-timestamp";
  private static final int OP_REBUY_LIST = 0x1561;
  private static final int OP_REBUY_RESTORE = 0xBF00;
  private static final int OP_NOTICE = 3695;

  private record WireOffer(long price) {}

  private L134RebuyWireExpiryTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l134-rebuy-wire-expiry-");
    try {
      runModernSuite(work.resolve("modern"));
      runLegacyMissingExpireColumnCheck(work.resolve("legacy"));
      System.out.println("L134RebuyWireExpiryTest PASS");
    } finally {
      deleteTree(work);
    }
  }

  private static void runModernSuite(Path work) throws Exception {
    Files.createDirectories(work);
    ServerConfig config = loadConfig(work.resolve("modern.sqlite"), seedResources(work.resolve("res")));
    try (GameContext ctx = openContext(config)) {
      CharacterDao.Character actor = seedActorAndSchema(ctx, true);
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session session = createSession(ctx, channel, actor);
        verifyMixedExpiryFilteringAndTransition(ctx, channel, session, actor.id());
        verifySixteenSlotLimitAndOrder(ctx, channel, session, actor.id());
        verifyStackRangeArbitrageAndDuplicateReject(ctx, channel, session, actor.id());
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void runLegacyMissingExpireColumnCheck(Path work) throws Exception {
    Files.createDirectories(work);
    ServerConfig config = loadConfig(work.resolve("legacy.sqlite"), seedResources(work.resolve("res")));
    try (GameContext ctx = openContext(config)) {
      CharacterDao.Character actor = seedActorAndSchema(ctx, false);
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session session = createSession(ctx, channel, actor);
        byte[] samplePreview = encodeSamplePreview(ctx.database(), actor.id());
        seedLegacyTicketsWithoutExpireCol(ctx.database(), actor.id(), samplePreview, 18);
        RebuyWire.publish(ctx, session, VENDOR);
        List<WireOffer> offers = decodeRebuyList(requireOpcode(drain(channel), OP_REBUY_LIST));
        require(offers.size() == BuyBackService.LIMIT, "缺列兼容模式仍应受 16 槽上限约束");
        require(offers.get(0).price() == 2003L && offers.get(15).price() == 2018L, "缺列兼容模式应保留最新 16 笔升序");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void verifyMixedExpiryFilteringAndTransition(
      GameContext ctx, EmbeddedChannel channel, Session session, long owner) throws Exception {
    Database db = ctx.database();
    try (Connection c = db.open()) {
      insertGear(c, 1001L, owner, 0, 1, 10001L, null);
      insertGear(c, 1002L, owner, 0, 2, 10002L, "");
      insertGear(c, 1003L, owner, 0, 3, 10003L, FUTURE_EXPIRE);
      insertGear(c, 1004L, owner, 0, 4, 10004L, FUTURE_EXPIRE);
      insertGear(c, 1005L, owner, 0, 5, 10005L, FUTURE_EXPIRE);
    }
    for (int slot = 1; slot <= 5; slot++) {
      TownShopSync.sell(db, owner, VENDOR, 0, slot, 1);
    }
    long expiredTicket = findTicketByOriginal(db, 1004L);
    long malformedTicket = findTicketByOriginal(db, 1005L);
    long futureTicket = findTicketByOriginal(db, 1003L);
    try (Connection c = db.open()) {
      exec(c, "UPDATE track2_merchant_sale SET expire_time=? WHERE id=?", PAST_EXPIRE, expiredTicket);
      exec(c, "UPDATE track2_merchant_sale SET expire_time=? WHERE id=?", MALFORMED_EXPIRE, malformedTicket);
    }

    RebuyWire.publish(ctx, session, VENDOR);
    List<WireOffer> offers = decodeRebuyList(requireOpcode(drain(channel), OP_REBUY_LIST));
    List<BuyBackService.Offer> serviceOffers = new BuyBackService(db).list(owner, VENDOR);
    List<Long> viewTickets = inspectViewTickets(session);
    Set<Long> serviceIds = new HashSet<>();
    for (BuyBackService.Offer o : serviceOffers) {
      serviceIds.add(o.ticket());
    }
    require(offers.size() == 3 && serviceOffers.size() == 3, "0x1561 与 BuyBackService 均应仅返回 3 笔有效票据");
    require(viewTickets.size() == 3 && new HashSet<>(viewTickets).equals(serviceIds), "VIEW 必须与 BuyBackService.list 100% 一致");
    require(!viewTickets.contains(expiredTicket) && !viewTickets.contains(malformedTicket), "VIEW 不得包含过期或畸形票据");

    sendRebuy(ctx, session, 3L);
    assertRebuyRejected(drain(channel), 3L);

    int futureIdx = viewTickets.indexOf(futureTicket);
    require(futureIdx >= 0, "未过期限时物品应在 VIEW 中");
    sendRebuy(ctx, session, futureIdx);
    assertRebuySucceeded(drain(channel), futureIdx);

    TownShopSync.sell(db, owner, VENDOR, 0, 3, 1);
    long expiringAgain = findTicketByOriginal(db, 1003L);
    try (Connection c = db.open()) {
      exec(c, "UPDATE track2_merchant_sale SET expire_time=? WHERE id=?", PAST_EXPIRE, expiringAgain);
    }
    RebuyWire.publish(ctx, session, VENDOR);
    List<WireOffer> afterExpiry = decodeRebuyList(requireOpcode(drain(channel), OP_REBUY_LIST));
    List<Long> viewAfterExpiry = inspectViewTickets(session);
    require(afterExpiry.size() == 2 && !viewAfterExpiry.contains(expiringAgain), "到期后再次打开商铺应立即消失");
    sendRebuy(ctx, session, 2L);
    assertRebuyRejected(drain(channel), 2L);
    clearMerchantTables(db, owner);
  }

  private static void verifySixteenSlotLimitAndOrder(
      GameContext ctx, EmbeddedChannel channel, Session session, long owner) throws Exception {
    Database db = ctx.database();
    byte[] preview = encodeSamplePreview(db, owner);
    try (Connection c = db.open()) {
      for (int i = 1; i <= 20; i++) {
        exec(
            c,
            """
            INSERT INTO track2_merchant_sale(owner,vendor,sold_for,original_instance,was_full,
              original_tab,original_slot,item_id,item_row_id,serial_lo,serial_hi,grade,
              durability,enhance_level,amount,option_choice,expire_time,created_at,misses)
            VALUES(?,?,?,?,1,0,?,?,1,?,0,'RARE',100.0,0,1,'',?,'',0)""",
            owner, VENDOR, 1000L + i, 2000L + i, i, GEAR_ID, 20000L + i, FUTURE_EXPIRE);
        exec(c, "INSERT INTO track2_merchant_preview(sale,item) VALUES(?,?)", lastId(c), preview);
      }
    }

    RebuyWire.publish(ctx, session, VENDOR);
    List<WireOffer> offers = decodeRebuyList(requireOpcode(drain(channel), OP_REBUY_LIST));
    List<Long> viewTickets = inspectViewTickets(session);
    require(offers.size() == BuyBackService.LIMIT && viewTickets.size() == BuyBackService.LIMIT, "超过 16 笔时上限必须严格 <= 16");
    for (int i = 0; i < BuyBackService.LIMIT; i++) {
      require(offers.get(i).price() == 1005L + i, "应按最新 16 笔升序展示，槽位 " + i);
    }
    sendRebuy(ctx, session, 16L);
    assertRebuyRejected(drain(channel), 16L);
    clearMerchantTables(db, owner);
  }

  private static void verifyStackRangeArbitrageAndDuplicateReject(
      GameContext ctx, EmbeddedChannel channel, Session session, long owner) throws Exception {
    Database db = ctx.database();
    long maxNetProfit = Long.MIN_VALUE;
    int duplicateAttempts = 0;
    int duplicateRejects = 0;
    for (int qty : buildStackSampleRange()) {
      try (Connection c = db.open()) {
        exec(c, "DELETE FROM character_inventory WHERE character_id=?", owner);
        exec(
            c,
            """
            INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,
              item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,
              enhance_level,expire_time,tab)
            VALUES(?,?,?,?,?,?,?,2,'COMMON',100.0,?,0,0,'',1)""",
            50000L + qty, owner, (1 << 16), 0, 80000L + qty, 0L, STACK_ID, qty);
      }
      long goldBefore = queryGold(db, owner);
      TownShopSync.sell(db, owner, VENDOR, 1, 0, qty);
      RebuyWire.publish(ctx, session, VENDOR);
      drain(channel);

      sendRebuy(ctx, session, 0L);
      assertRebuySucceeded(drain(channel), 0L);
      maxNetProfit = Math.max(maxNetProfit, queryGold(db, owner) - goldBefore);

      duplicateAttempts++;
      long goldBeforeDup = queryGold(db, owner);
      sendRebuy(ctx, session, 0L);
      assertRebuyRejected(drain(channel), 0L);
      require(queryGold(db, owner) == goldBeforeDup, "重复 0xBF00 被拒后金币不得变化");
      duplicateRejects++;
    }
    require(maxNetProfit <= 0L, "1..999 堆叠整批卖出原价回购最大净收益必须 <= 0，实际=" + maxNetProfit);
    require(duplicateRejects == duplicateAttempts && duplicateAttempts > 0, "重复 0xBF00 必须 100% 被拒");
  }

  private static int[] buildStackSampleRange() {
    List<Integer> values = new ArrayList<>();
    for (int q = 1; q <= 999; q++) {
      if (q <= 20 || q >= 990 || q % 37 == 0) {
        values.add(q);
      }
    }
    return values.stream().mapToInt(Integer::intValue).toArray();
  }

  private static void sendRebuy(GameContext ctx, Session session, long index) {
    byte[] body = new PacketWriter().u32(index).u32(0).toByteArray();
    require(EconomyPacketRouter.tryHandle(ctx, session, new Packet(OP_REBUY_RESTORE, body)), "0xBF00 未被路由处理");
  }

  private static void assertRebuySucceeded(List<Packet> replies, long index) {
    PacketReader reader = new PacketReader(requireOpcode(replies, OP_REBUY_RESTORE).body());
    require(reader.u32() == index && reader.u32() == 0L, "期望 0xBF00 成功回执");
  }

  private static void assertRebuyRejected(List<Packet> replies, long index) {
    PacketReader reader = new PacketReader(requireOpcode(replies, OP_REBUY_RESTORE).body());
    require(reader.u32() == index && reader.u32() == 1L, "期望 0xBF00 拒绝回执 Result=1");
    requireOpcode(replies, OP_NOTICE);
  }

  private static List<WireOffer> decodeRebuyList(Packet packet) {
    byte[] body = packet.body();
    PacketReader reader = new PacketReader(body);
    reader.bytes(reader.u16() * 2);
    reader.bytes(reader.u16() * 2);
    require(reader.u16() == OpcodeHash.hash16("RebuyItems") && reader.u16() == 14652, "RebuyItems 头不匹配");
    int count = Math.toIntExact(reader.u32());
    List<WireOffer> offers = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      require(reader.u16() == OpcodeHash.hash16("item_" + i), "item_" + i + " 标签不匹配");
      require(reader.u16() == OpcodeHash.hash16("Apple::PlayerInfo::RebuyInfo"), "RebuyInfo 标签不匹配");
      require(reader.u16() == OpcodeHash.hash16("Item"), "Item 标签不匹配");
      var decoded = NativeItemCodec.decodePrefix(body, reader.position());
      reader = new PacketReader(body, decoded.end());
      offers.add(new WireOffer(reader.u32()));
    }
    require(reader.remaining() == 0, "0x1561 尾部存在未解析字节");
    return offers;
  }

  @SuppressWarnings("unchecked")
  private static List<Long> inspectViewTickets(Session session) throws Exception {
    Field viewField = RebuyWire.class.getDeclaredField("VIEW");
    viewField.setAccessible(true);
    Object shown = ((Map<Session, Object>) viewField.get(null)).get(session);
    require(shown != null, "RebuyWire.VIEW 缺少当前会话快照");
    Method ticketsMethod = shown.getClass().getDeclaredMethod("tickets");
    ticketsMethod.setAccessible(true);
    return (List<Long>) ticketsMethod.invoke(shown);
  }

  private static void seedLegacyTicketsWithoutExpireCol(
      Database db, long owner, byte[] preview, int count) throws Exception {
    try (Connection c = db.open(); var st = c.createStatement()) {
      st.execute("DROP TABLE IF EXISTS track2_merchant_preview");
      st.execute("DROP TABLE IF EXISTS track2_merchant_sale");
      st.execute("CREATE TABLE track2_merchant_sale(id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, vendor TEXT NOT NULL, sold_for INTEGER NOT NULL)");
      st.execute("CREATE TABLE track2_merchant_preview(sale INTEGER PRIMARY KEY REFERENCES track2_merchant_sale(id) ON DELETE CASCADE, item BLOB NOT NULL)");
      for (int i = 1; i <= count; i++) {
        exec(c, "INSERT INTO track2_merchant_sale(owner,vendor,sold_for) VALUES(?,?,?)", owner, VENDOR, 2000L + i);
        exec(c, "INSERT INTO track2_merchant_preview(sale,item) VALUES(?,?)", lastId(c), preview);
      }
    }
  }

  private static CharacterDao.Character seedActorAndSchema(GameContext ctx, boolean withExpire)
      throws Exception {
    Database db = ctx.database();
    var account = new AccountDao(db).findOrCreate("l134_rebuy_acct", "");
    CharacterDao.Character actor = new CharacterDao(db).create(account.id(), 0, "L134Hero", 1);
    try (Connection c = db.open(); var st = c.createStatement()) {
      st.execute("UPDATE game_character SET gold=5000000 WHERE id=" + actor.id());
      if (withExpire && !hasColumn(c, "character_inventory", "expire_time")) {
        st.execute("ALTER TABLE character_inventory ADD COLUMN expire_time TEXT DEFAULT ''");
      }
      if (!hasColumn(c, "character_inventory", "option_choice")) {
        st.execute("ALTER TABLE character_inventory ADD COLUMN option_choice TEXT DEFAULT ''");
      }
      if (!hasColumn(c, "character_inventory", "tab")) {
        st.execute("ALTER TABLE character_inventory ADD COLUMN tab INTEGER NOT NULL DEFAULT 0");
      }
      seedSupportTables(st);
    }
    InventoryItemBusiness.bind(db, ctx.equipment());
    return actor;
  }

  private static void seedSupportTables(java.sql.Statement st) throws SQLException {
    st.execute("DROP TABLE IF EXISTS ItemInfo");
    st.execute(
        """
        CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, SellPrice INTEGER,
          PriceCategory TEXT, Grade TEXT, ItemLevel INTEGER, CanSellTotheShop TEXT,
          MaxPossessionLimit INTEGER, MaxStackCount INTEGER, InventoryTab TEXT,
          EquipInfo_EquipPart TEXT, EquipInfo_MaxDurability REAL, EquipInfo_Identified TEXT,
          EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT,
          EquipInfo_BaseStatusId TEXT DEFAULT '', src_file TEXT DEFAULT '')""");
    st.execute(
        "INSERT INTO ItemInfo VALUES"
            + "(1,'" + GEAR_ID + "',500,'WEAPON','RARE',75,'true',0,1,'EQUIPMENT_TAB','MAIN_WEAPON',100.0,'true',NULL,NULL,'',''),"
            + "(2,'" + STACK_ID + "',37,'MATERIAL','COMMON',1,'true',0,999,'CONSUME_TAB','',100.0,'true',NULL,NULL,'','')");
    st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL)");
    st.execute("CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
    st.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER, attack_power REAL)");
    st.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INTEGER)");
    st.execute("INSERT OR REPLACE INTO ClassInfo(row_id,Id,ClassType) VALUES(1,'WARRIOR',1)");
    st.execute("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY, IsCanonical INTEGER)");
    st.execute("INSERT OR REPLACE INTO ShopInfo(row_id,IsCanonical) VALUES(1,1)");
    st.execute("CREATE TABLE IF NOT EXISTS FixedNpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Shop_table TEXT, Shop_row_id INTEGER)");
    st.execute("INSERT OR REPLACE INTO FixedNpcInfo VALUES(1,'" + VENDOR + "','ShopInfo',1)");
    st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
    st.execute("DELETE FROM inventory_tab_map");
    st.execute("INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE')");
    st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    st.execute("DELETE FROM InventoryExtendLevelInfo");
    st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,48,0,'GeneralInfo_CN.xml')");
    st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id,kind,status_key))");
    st.execute("CREATE TABLE IF NOT EXISTS track2_merchant_preview(sale INTEGER PRIMARY KEY REFERENCES track2_merchant_sale(id) ON DELETE CASCADE, item BLOB NOT NULL)");
  }

  private static void insertGear(
      Connection c, long id, long owner, int tab, int slot, long serialLo, String expireTime)
      throws SQLException {
    exec(
        c,
        """
        INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,
          item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,
          enhance_level,expire_time,tab)
        VALUES(?,?,?,?,?,?,?,1,'RARE',100.0,1,0,0,?,?)""",
        id, owner, (tab << 16) | slot, slot, serialLo, 0L, GEAR_ID, expireTime, tab);
  }

  private static byte[] encodeSamplePreview(Database db, long owner) throws SQLException {
    try (Connection c = db.open()) {
      exec(
          c,
          """
          INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,
            item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,
            enhance_level,tab)
          VALUES(99999,?,0,0,99999,0,?,1,'RARE',100.0,1,0,0,0)""",
          owner, GEAR_ID);
      try {
        var row = new FeatureDb.InvRow(99999L, 0, 0, 1L, GEAR_ID, 1, false, "");
        return NativeItemCodec.encode(InventoryItemBusiness.inventory(c, row, 1));
      } finally {
        exec(c, "DELETE FROM character_inventory WHERE id=99999");
      }
    }
  }

  private static long findTicketByOriginal(Database db, long originalInstance) throws SQLException {
    try (Connection c = db.open();
        PreparedStatement ps = c.prepareStatement("SELECT id FROM track2_merchant_sale WHERE original_instance=? ORDER BY id DESC LIMIT 1")) {
      ps.setLong(1, originalInstance);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "缺少对应出售票据: " + originalInstance);
        return rs.getLong(1);
      }
    }
  }

  private static void clearMerchantTables(Database db, long owner) throws SQLException {
    try (Connection c = db.open()) {
      exec(c, "DELETE FROM track2_merchant_sale WHERE owner=?", owner);
    }
  }

  private static long queryGold(Database db, long owner) throws SQLException {
    try (Connection c = db.open();
        PreparedStatement ps = c.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "角色不存在");
        return rs.getLong(1);
      }
    }
  }

  private static void exec(Connection c, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static long lastId(Connection c) throws SQLException {
    try (var st = c.createStatement(); var rs = st.executeQuery("SELECT last_insert_rowid()")) {
      require(rs.next(), "缺少自增主键");
      return rs.getLong(1);
    }
  }

  private static boolean hasColumn(Connection c, String table, String col) throws SQLException {
    try (var st = c.createStatement(); var rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (col.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static ServerConfig loadConfig(Path dbPath, Path resRoot) {
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", resRoot.toString());
    System.setProperty("jfzr.resourceRoot", resRoot.toString());
    System.setProperty("jfzr.frame.mode", "framed");
    System.setProperty("singleplayer.rebalance.enabled", "true");
    return ServerConfig.load();
  }

  private static GameContext openContext(ServerConfig config) throws Exception {
    Database db = new Database(config.databasePath(), config.soloBalance());
    try {
      db.applySchema();
      EquipmentMigration.apply(db);
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } catch (Exception failure) {
      db.close();
      throw failure;
    }
  }

  private static Session createSession(
      GameContext ctx, EmbeddedChannel channel, CharacterDao.Character actor) {
    Session session = new Session("l134-rebuy-session", channel, Stage.GAME);
    session.account("l134_rebuy_acct");
    session.accountId(actor.accountId());
    session.selectCharacter(actor);
    session.playerSerial(Math.toIntExact(actor.id()));
    session.currentStage("Ep01Village01");
    session.combatSector("Sector01");
    session.villageEntry(true);
    session.combatPlayerHp(100);
    session.questNpc(ItemHash.of(VENDOR), VENDOR);
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static Path seedResources(Path res) throws Exception {
    Path dbDir = res.resolve("Common/Database");
    Path luaDir = res.resolve("Common/Script/Formula");
    Files.createDirectories(dbDir);
    Files.createDirectories(luaDir);
    Files.writeString(dbDir.resolve("GeneralInfo_CN.xml"), "<root><item/></root>", StandardCharsets.UTF_8);
    Files.writeString(luaDir.resolve("PriceTable.lua"), "PriceTable = {}\n", StandardCharsets.UTF_8);
    Files.writeString(luaDir.resolve("GetPrice.lua"), "function GetSellPrice(l,g) return 500 end\n", StandardCharsets.UTF_8);
    Files.writeString(luaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l,g) return 10 end\n", StandardCharsets.UTF_8);
    Files.writeString(luaDir.resolve("GetDisassembleOutputId.lua"), "function GetDisassembleOutputId(l,g) return 'Mat' end\n", StandardCharsets.UTF_8);
    Files.writeString(luaDir.resolve("ScoreFomula.lua"), "function CalculateScore(a,b) return a + b end\n", StandardCharsets.ISO_8859_1);
    return res;
  }

  private static Packet requireOpcode(List<Packet> packets, int opcode) {
    for (Packet packet : packets) {
      if (packet.opcode() == opcode) {
        return packet;
      }
    }
    throw new AssertionError("缺少期望报文 opcode=0x" + Integer.toHexString(opcode));
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    var result = new ArrayList<Packet>();
    channel.runPendingTasks();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        require(data.readUnsignedShortLE() == FrameCodec.HASH_NETSTREAM, "帧头签名错误");
        int opcode = data.readUnsignedShortLE();
        require(length == data.readableBytes() + FrameCodec.HEADER_LEN, "帧长校验失败");
        byte[] body = new byte[data.readableBytes()];
        data.readBytes(body);
        result.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return result;
  }

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    } catch (Exception ignored) {
      System.err.println("cleanup skipped: " + ignored.getMessage());
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
