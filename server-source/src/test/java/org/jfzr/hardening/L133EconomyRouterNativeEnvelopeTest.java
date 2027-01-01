// 【模块职责】验证四类经济交易（0xE4E4/0xD1E1/0x2845/0xBF00）严格走 NativeRequestEnvelope CRC16 校验。
// 【上游入口与下游输出】独立临时 SQLite + 最小资源夹具 + EmbeddedChannel -> EconomyPacketRouter。
// 【线程模型与不变量】默认非 legacyUplinks 模式下，真实 CRC16 通过；坏校验、伪造 0x55aa、无尾裸包与夹带尾字节均拒收且不改账。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 EconomyPacketRouter 解包边界或原生信封校验后须重跑本回归。
package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.economy.BuyBackService;
import org.jfzr.economy.EconomyPacketRouter;
import org.jfzr.economy.RebuyWire;
import org.jfzr.economy.TradeModels;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L133EconomyRouterNativeEnvelopeTest {
  private static final int OP_CRAFT = 0xE4E4;
  private static final int OP_REPAIR = 0xD1E1;
  private static final int OP_REPAIR_RESULT = 0x176E;
  private static final int OP_IDENTIFY = 0x2845;
  private static final int OP_IDENTIFY_RESULT = 0x9B5E;
  private static final int OP_REBUY = 0xBF00;
  private static final int OP_STAGE_ENTER = 0xD20F;
  private static final int OP_STAGE_ENTER_MID = 0x67EE;
  private static final int OP_NOTICE = 3695;
  private static final int BLOCK_EXP_TAG = OpcodeHash.hash16("BlockExpiration");
  private static final String VENDOR = "Ep01CraftMerchant";
  private static final String REJECT = "本地交易未执行，请检查物品、条件及背包空间。";
  private static final int[] CRC_TABLE = buildCrcTable();

  private L133EconomyRouterNativeEnvelopeTest() {}

  public static void main(String[] args) throws Exception {
    require(!Boolean.getBoolean("jfzr.test.legacyUplinks"), "必须在默认非 legacyUplinks 模式下运行");
    Path work =
        args.length > 0
            ? Path.of(args[0]).toAbsolutePath().normalize()
            : Files.createTempDirectory("l133-econ-envelope-");
    Files.createDirectories(work);
    Path dbPath = work.resolve("fixture.sqlite");
    Files.deleteIfExists(dbPath);
    Path resRoot = seedResources(work.resolve("resources"));

    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", resRoot.toString());
    System.setProperty("jfzr.resourceRoot", resRoot.toString());
    System.setProperty("jfzr.frame.mode", "framed");
    System.setProperty("singleplayer.rebalance.enabled", "true");

    ServerConfig config = ServerConfig.load();
    try (GameContext ctx = openContext(config)) {
      InventoryItemBusiness.bind(ctx.database(), ctx.equipment());
      CharacterDao.Character actor = seedActorAndWorld(ctx.database());
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session session = createSession(ctx, channel, actor);
        verifyCraftEnvelope(ctx, channel, session, actor.id());
        verifyRepairEnvelope(ctx, channel, session, actor.id());
        verifyIdentifyEnvelope(ctx, channel, session, actor.id());
        verifyRebuyEnvelope(ctx, channel, session, actor.id());
        verifyStageOpcodeZeroSideEffectAndNullGuard(ctx, channel, session);
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("L133_ECONOMY_ROUTER_NATIVE_ENVELOPE PASS");
  }

  private static void verifyCraftEnvelope(
      GameContext ctx, EmbeddedChannel channel, Session session, long charId) throws Exception {
    setGold(ctx.database(), charId, 500L);
    byte[] payload =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr(VENDOR))
            .bytes(RoleListBuilder.wstr("1"))
            .u32(1)
            .toByteArray();
    byte[] extraPayload = new PacketWriter().bytes(payload).u8(0x7F).toByteArray();

    for (Packet bad :
        List.of(
            badCrcPacket(OP_CRAFT, payload),
            forged55aaPacket(OP_CRAFT, payload),
            new Packet(OP_CRAFT, payload),
            nativePacket(OP_CRAFT, extraPayload))) {
      require(EconomyPacketRouter.tryHandle(ctx, session, bad), "0xE4E4 应被路由");
      assertCraftRejected(drain(channel));
      require(queryGold(ctx.database(), charId) == 500L, "非法 0xE4E4 不得扣减金币");
      require(countItem(ctx.database(), charId, "Craft_Out") == 0, "非法 0xE4E4 不得产出物品");
    }

    require(EconomyPacketRouter.tryHandle(ctx, session, nativePacket(OP_CRAFT, payload)), "合法 0xE4E4 应被路由");
    List<Packet> ok = drain(channel);
    require(findOpcode(ok, OP_NOTICE) == null, "合法真实 CRC16 的 0xE4E4 不得返回 3695 拒绝");
    require(queryGold(ctx.database(), charId) == 350L, "合法 0xE4E4 应扣除 150 金币");
    require(countItem(ctx.database(), charId, "Craft_Out") == 1, "合法 0xE4E4 应产出 1 个 Craft_Out");
  }

  private static void verifyRepairEnvelope(
      GameContext ctx, EmbeddedChannel channel, Session session, long charId) throws Exception {
    setGold(ctx.database(), charId, 1000L);
    byte[] payload = new byte[] {1};

    for (Packet bad :
        List.of(
            badCrcPacket(OP_REPAIR, payload),
            forged55aaPacket(OP_REPAIR, payload),
            new Packet(OP_REPAIR, payload))) {
      require(EconomyPacketRouter.tryHandle(ctx, session, bad), "0xD1E1 应被路由");
      assertRepairFailure(drain(channel));
      require(queryGold(ctx.database(), charId) == 1000L, "非法 0xD1E1 不得扣减金币");
      require(queryDurability(ctx.database(), 6102L) == 10.0, "非法 0xD1E1 不得修改耐久");
    }

    require(EconomyPacketRouter.tryHandle(ctx, session, nativePacket(OP_REPAIR, payload)), "合法 0xD1E1 应被路由");
    List<Packet> ok = drain(channel);
    require(findOpcode(ok, OP_NOTICE) == null, "合法真实 CRC16 的 0xD1E1 不得返回 3695 拒绝");
    Packet result = findOpcode(ok, OP_REPAIR_RESULT);
    require(result != null && new PacketReader(result.body()).u32() == 0L, "合法 0xD1E1 应返回 0x176E(0)");
    require(queryGold(ctx.database(), charId) < 1000L, "合法 0xD1E1 应扣减修理费用");
    require(queryDurability(ctx.database(), 6102L) == 100.0, "合法 0xD1E1 应恢复满耐久");
  }

  private static void verifyIdentifyEnvelope(
      GameContext ctx, EmbeddedChannel channel, Session session, long charId) throws Exception {
    setGold(ctx.database(), charId, 500L);
    byte[] payload = new PacketWriter().u32(0).u16(0).u8(0).toByteArray();

    for (Packet bad :
        List.of(
            badCrcPacket(OP_IDENTIFY, payload),
            forged55aaPacket(OP_IDENTIFY, payload),
            new Packet(OP_IDENTIFY, payload))) {
      require(EconomyPacketRouter.tryHandle(ctx, session, bad), "0x2845 应被路由");
      assertIdentifyFailure(drain(channel));
      require(queryGold(ctx.database(), charId) == 500L, "非法 0x2845 不得扣减金币");
      require(countIdentifyStats(ctx.database(), 6101L) == 0, "非法 0x2845 不得写入鉴定词条");
    }

    require(EconomyPacketRouter.tryHandle(ctx, session, nativePacket(OP_IDENTIFY, payload)), "合法 0x2845 应被路由");
    List<Packet> ok = drain(channel);
    require(findOpcode(ok, OP_NOTICE) == null, "合法真实 CRC16 的 0x2845 不得返回 3695 拒绝");
    Packet result = findOpcode(ok, OP_IDENTIFY_RESULT);
    require(result != null, "合法 0x2845 应返回 0x9B5E");
    assertIdentifyResultBody(result.body(), 0L);
    require(queryGold(ctx.database(), charId) == 300L, "合法 0x2845 应扣除 200 金币");
    require(countIdentifyStats(ctx.database(), 6101L) > 0, "合法 0x2845 应生成鉴定词条");
  }

  private static void verifyRebuyEnvelope(
      GameContext ctx, EmbeddedChannel channel, Session session, long charId) throws Exception {
    seedAdvertisedSale(ctx, session, charId);
    drain(channel);
    setGold(ctx.database(), charId, 500L);
    byte[] payload = new PacketWriter().u32(0).u32(0).toByteArray();

    for (Packet bad :
        List.of(
            badCrcPacket(OP_REBUY, payload),
            forged55aaPacket(OP_REBUY, payload),
            new Packet(OP_REBUY, payload))) {
      require(EconomyPacketRouter.tryHandle(ctx, session, bad), "0xBF00 应被路由");
      assertRebuyFailure(drain(channel), 0L);
      require(queryGold(ctx.database(), charId) == 500L, "非法 0xBF00 不得扣减金币");
      require(countItem(ctx.database(), charId, "Sold_Item_01") == 0, "非法 0xBF00 不得恢复物品");
    }

    for (byte[] truncated : List.of(new byte[0], new byte[] {1, 2})) {
      require(EconomyPacketRouter.tryHandle(ctx, session, new Packet(OP_REBUY, truncated)), "截断 0xBF00 应被路由");
      assertRebuyFailure(drain(channel), 0L);
      require(channel.isOpen() && channel.isActive(), "截断 0xBF00 后连接必须保持存活");
    }

    for (int stageOp : List.of(OP_STAGE_ENTER, OP_STAGE_ENTER_MID)) {
      require(
          !EconomyPacketRouter.tryHandle(ctx, session, new Packet(stageOp, new byte[0])),
          "未注册切图操作码 0x" + Integer.toHexString(stageOp).toUpperCase() + " 应返回 false");
      require(drain(channel).isEmpty(), "未注册切图操作码不得产生回包");
    }

    require(EconomyPacketRouter.tryHandle(ctx, session, nativePacket(OP_REBUY, payload)), "合法 0xBF00 应被路由");
    List<Packet> ok = drain(channel);
    require(findOpcode(ok, OP_NOTICE) == null, "合法真实 CRC16 的 0xBF00 不得返回 3695 拒绝");
    Packet ack = findOpcode(ok, OP_REBUY);
    require(ack != null && Arrays.equals(ack.body(), new byte[8]), "合法 0xBF00 应返回 (0, 0)");
    require(queryGold(ctx.database(), charId) == 400L, "合法 0xBF00 应扣除 100 金币");
    require(countItem(ctx.database(), charId, "Sold_Item_01") == 1, "合法 0xBF00 应恢复已售物品");
  }

  private static void verifyStageOpcodeZeroSideEffectAndNullGuard(
      GameContext ctx, EmbeddedChannel channel, Session session) throws Exception {
    RebuyWire.publish(ctx, session, VENDOR);
    drain(channel);
    require(hasRebuyView(session), "publish 后应建立 RebuyWire 回购视图");

    for (int stageOp : List.of(OP_STAGE_ENTER, OP_STAGE_ENTER_MID)) {
      require(
          !EconomyPacketRouter.tryHandle(ctx, session, new Packet(stageOp, new byte[0])),
          "正常选角会话发送 0x" + Integer.toHexString(stageOp).toUpperCase() + " 应返回 false");
      require(hasRebuyView(session), "正常选角会话发送未注册切图包后 RebuyWire 视图不得被清空");
      require(drain(channel).isEmpty(), "正常选角会话发送未注册切图包不得产生回包");
    }

    session.revoke();
    require(hasRebuyView(session), "撤销会话前 RebuyWire 视图应保持存在");
    for (int stageOp : List.of(OP_STAGE_ENTER, OP_STAGE_ENTER_MID)) {
      require(
          !EconomyPacketRouter.tryHandle(ctx, session, new Packet(stageOp, new byte[0])),
          "已撤销会话发送 0x" + Integer.toHexString(stageOp).toUpperCase() + " 应返回 false");
      require(hasRebuyView(session), "已撤销会话发送未注册切图包后 RebuyWire 视图不得被清空");
    }

    Packet probePacket = new Packet(OP_STAGE_ENTER, new byte[0]);
    require(!EconomyPacketRouter.tryHandle(null, session, probePacket), "ctx == null 应返回 false");
    require(!EconomyPacketRouter.tryHandle(ctx, null, probePacket), "clientSession == null 应返回 false");
    require(!EconomyPacketRouter.tryHandle(ctx, session, null), "packet == null 应返回 false");
  }

  private static boolean hasRebuyView(Session session) throws Exception {
    Field viewField = RebuyWire.class.getDeclaredField("VIEW");
    viewField.setAccessible(true);
    Map<?, ?> view = (Map<?, ?>) viewField.get(null);
    return view.containsKey(session);
  }

  private static void seedAdvertisedSale(GameContext ctx, Session session, long charId)
      throws Exception {
    try (Connection conn = ctx.database().open()) {
      long ticket = BuyBackService.remember(conn, charId, VENDOR, 6104L, 1, 100L);
      RebuyWire.capture(conn, ticket, charId, 6104L, 1);
      try (var ps = conn.prepareStatement("DELETE FROM character_inventory WHERE id=?")) {
        ps.setLong(1, 6104L);
        ps.executeUpdate();
      }
    }
    RebuyWire.publish(ctx, session, VENDOR);
  }

  private static Packet nativePacket(int opcode, byte[] payload) {
    for (int seq = 1; seq <= 255; seq++) {
      byte[] body = Arrays.copyOf(payload, payload.length + 3);
      body[payload.length] = (byte) seq;
      int crc = computeCrc(opcode, body);
      byte hi = (byte) ((crc >>> 8) & 0xFF);
      byte lo = (byte) (crc & 0xFF);
      if (hi == (byte) 0xAA && lo == 0x55) {
        continue;
      }
      body[payload.length + 1] = hi;
      body[payload.length + 2] = lo;
      return new Packet(opcode, body);
    }
    throw new AssertionError("无法构造非 0x55aa 的真实 CRC16 尾部");
  }

  private static Packet badCrcPacket(int opcode, byte[] payload) {
    Packet good = nativePacket(opcode, payload);
    byte[] body = good.body();
    body[body.length - 1] ^= 0x01;
    return new Packet(opcode, body);
  }

  private static Packet forged55aaPacket(int opcode, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = 0x01;
    body[payload.length + 1] = (byte) 0xAA;
    body[payload.length + 2] = 0x55;
    return new Packet(opcode, body);
  }

  private static int computeCrc(int opcode, byte[] body) {
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int value = step(0, total);
    value = step(value, total >>> 8);
    value = step(value, stream);
    value = step(value, stream >>> 8);
    value = step(value, opcode);
    value = step(value, opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      value = step(value, body[i]);
    }
    return value;
  }

  private static int step(int value, int input) {
    return ((value << 8) & 0xFFFF) ^ CRC_TABLE[(value >>> 8) ^ (input & 0xFF)];
  }

  private static int[] buildCrcTable() {
    int[] table = new int[256];
    for (int i = 0; i < table.length; i++) {
      int value = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        value = ((value << 1) ^ ((value & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = value;
    }
    return table;
  }

  private static void assertCraftRejected(List<Packet> replies) {
    require(replies.size() == 1, "失败 0xE4E4 应仅返回 1 条 3695 提示，实际=" + replies.size());
    assertRejectNotice(replies.get(0));
  }

  private static void assertRepairFailure(List<Packet> replies) {
    require(replies.size() == 2, "失败 0xD1E1 应返回 0x176E + 3695，实际=" + replies.size());
    require(replies.get(0).opcode() == OP_REPAIR_RESULT, "首包应为 0x176E");
    require(new PacketReader(replies.get(0).body()).u32() == 1L, "失败 0x176E Result 应为 1");
    assertRejectNotice(replies.get(1));
  }

  private static void assertIdentifyFailure(List<Packet> replies) {
    require(replies.size() == 2, "失败 0x2845 应返回 0x9B5E + 3695，实际=" + replies.size());
    require(replies.get(0).opcode() == OP_IDENTIFY_RESULT, "首包应为 0x9B5E");
    assertIdentifyResultBody(replies.get(0).body(), 1L);
    assertRejectNotice(replies.get(1));
  }

  private static void assertIdentifyResultBody(byte[] body, long expectedResult) {
    require(body.length == 16, "0x9B5E 载荷应为 16 字节");
    PacketReader reader = new PacketReader(body);
    require(reader.u32() == expectedResult, "0x9B5E Result 不符");
    require(reader.u16() == BLOCK_EXP_TAG, "0x9B5E BlockExpiration 标签不符");
    require(reader.u16() == 30425 && reader.u64() == 0L, "0x9B5E DateTime 不符");
    require(reader.remaining() == 0, "0x9B5E 不得有多余字节");
  }

  private static void assertRebuyFailure(List<Packet> replies, long expectedIndex) {
    require(replies.size() == 2, "失败 0xBF00 应返回 0xBF00 + 3695，实际=" + replies.size());
    require(replies.get(0).opcode() == OP_REBUY, "首包应为 0xBF00");
    require(replies.get(0).body().length == 8, "0xBF00 失败回包应为 8 字节");
    PacketReader reader = new PacketReader(replies.get(0).body());
    require(reader.u32() == expectedIndex && reader.u32() == 1L, "0xBF00 失败回包字段不符");
    assertRejectNotice(replies.get(1));
  }

  private static void assertRejectNotice(Packet packet) {
    require(packet.opcode() == OP_NOTICE, "应返回 3695 提示帧");
    require(Arrays.equals(packet.body(), RoleListBuilder.wstr(REJECT)), "3695 拒绝文案不符");
  }

  private static GameContext openContext(ServerConfig config) throws Exception {
    Database db = new Database(config.databasePath(), config.soloBalance());
    try {
      db.applySchema();
      org.jfzr.data.EquipmentMigration.apply(db);
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } catch (Exception failure) {
      db.close();
      throw failure;
    }
  }

  private static CharacterDao.Character seedActorAndWorld(Database db) throws Exception {
    var account = new AccountDao(db).findOrCreate("l133_env_acct", "");
    CharacterDao.Character actor = new CharacterDao(db).create(account.id(), 0, "L133Hero", 1);
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      if (!TradeModels.columnExists(conn, "character_inventory", "expire_time")) {
        st.execute("ALTER TABLE character_inventory ADD COLUMN expire_time TEXT DEFAULT ''");
      }
      seedSchemaTables(st);
      seedItemsAndNpc(st, actor.id());
    }
    return actor;
  }

  private static void seedSchemaTables(java.sql.Statement st) throws Exception {
    st.execute("DROP TABLE IF EXISTS ItemInfo");
    st.execute(
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
            + "EquipInfo_EquipPart TEXT, ItemLevel TEXT, EquipInfo_MaxDurability REAL, "
            + "EquipInfo_Identified TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, "
            + "EquipInfo_SpecificIdentifyTableId TEXT, UsableInfo_UseEffect TEXT, "
            + "UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT, "
            + "UsableInfo_TargetLimitGrade TEXT, UsableInfo_TargetLimitItemLevel TEXT, "
            + "UsableInfo_LimitLevel TEXT, Grade TEXT, MaxStackCount INTEGER DEFAULT 1, "
            + "MaxPossessionLimit INTEGER DEFAULT 0, src_file TEXT DEFAULT '', "
            + "EquipInfo_BaseStatusId TEXT DEFAULT '')");
    st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT PRIMARY KEY, tab_value INTEGER, scope TEXT)");
    st.execute("INSERT OR REPLACE INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUMABLE_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')");
    st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0, updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 48, 0, 'GeneralInfo_CN.xml')");
    st.execute("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY, Id TEXT, IsCanonical INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS FixedNpcInfo(Id TEXT, Shop_table TEXT, Shop_row_id INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL)");
    st.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER, instance_id INTEGER, slot TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
    st.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER, attack_power REAL)");
  }

  private static void seedItemsAndNpc(java.sql.Statement st, long charId) throws Exception {
    st.execute("INSERT INTO ShopInfo VALUES(1, 'Shop_L133', 1)");
    st.execute("INSERT INTO FixedNpcInfo VALUES('" + VENDOR + "', 'ShopInfo', 1)");
    st.execute(
        "INSERT INTO ItemInfo VALUES"
            + "(201,'Weapon_Unid_01','EQUIPMENT_TAB','MAIN_WEAPON','45',100.0,'false',NULL,NULL,'','','','','','','','RARE',1,0,'',''),"
            + "(202,'Weapon_Worn_01','EQUIPMENT_TAB','MAIN_WEAPON','45',100.0,'true',NULL,NULL,'','','','','','','','RARE',1,0,'',''),"
            + "(203,'Craft_Mat','MATERIAL_TAB','','1',0.0,'true',NULL,NULL,'','','','','','','','COMMON',99,0,'',''),"
            + "(204,'Craft_Out','CONSUMABLE_TAB','','1',0.0,'true',NULL,NULL,'','','','','','','','COMMON',99,0,'',''),"
            + "(205,'Sold_Item_01','CONSUMABLE_TAB','','1',0.0,'true',NULL,NULL,'','','','','','','','COMMON',99,0,'','')");
    st.execute(
        "INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice) VALUES"
            + "(6101," + charId + ",0,96101,201,'Weapon_Unid_01',0,0,1,0,0,'RARE',100.0,''),"
            + "(6102," + charId + ",1,96102,202,'Weapon_Worn_01',0,1,1,1,0,'RARE',10.0,''),"
            + "(6103," + charId + ",100,96103,203,'Craft_Mat',3,0,10,0,0,'COMMON',0.0,''),"
            + "(6104," + charId + ",200,96104,205,'Sold_Item_01',1,0,1,0,0,'COMMON',0.0,'')");
    st.execute(
        "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id) VALUES("
            + charId + ",'MAIN_WEAPON',202,6102)");
  }

  private static Session createSession(
      GameContext ctx, EmbeddedChannel channel, CharacterDao.Character actor) {
    Session session = new Session("l133-env-session", channel, Stage.GAME);
    session.account("l133_env_acct");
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
    Path itemDir = dbDir.resolve("Item");
    Path luaDir = res.resolve("Common/Script/Formula");
    Files.createDirectories(itemDir);
    Files.createDirectories(luaDir);
    Files.writeString(
        dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><MaxCraftAndBuyCount value=\"10\"/>"
            + "<RepairFeeRateOfEquipmentPrice value=\"0.5\"/>"
            + "<WeaponDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<ArmorDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<AccessoryDurabilityDecreasePerHit value=\"0.1\"/></item></root>",
        StandardCharsets.UTF_8);
    Files.writeString(
        dbDir.resolve("ShopInfoList.xml"),
        "<root><item><item value=\"/Database/ShopTest.xml\"/></item></root>",
        StandardCharsets.UTF_8);
    Files.writeString(
        dbDir.resolve("ShopTest.xml"),
        "<root><item><item><Id value=\"Shop_L133\"/><CraftItems><item>"
            + "<key value=\"1\"/><value type=\"Apple::Sdb::ShopInfo::CraftItem\">"
            + "<OutputItemId value=\"Craft_Out\"/><OutputItemStackCount value=\"1\"/>"
            + "<Order value=\"1\"/><RequiredGold value=\"150\"/>"
            + "<RequiredLevelRange value=\"(1, 100)\"/>"
            + "<RequiredTierAttackPowerRange value=\"(0, 999999)\"/>"
            + "<RequiredItems><item><key value=\"Craft_Mat\"/><value value=\"2\"/></item></RequiredItems>"
            + "</value></item></CraftItems></item></item></root>",
        StandardCharsets.UTF_8);
    seedIdentifyAndLua(dbDir, itemDir, luaDir);
    return res;
  }

  private static void seedIdentifyAndLua(Path dbDir, Path itemDir, Path luaDir) throws Exception {
    Files.writeString(
        dbDir.resolve("IdentifyOptionList.xml"),
        "<root><item><item value=\"/Database/IdentifyTest.xml\"/></item></root>",
        StandardCharsets.UTF_8);
    Files.writeString(
        dbDir.resolve("IdentifyTest.xml"),
        "<root><item><item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"RARE\"/>"
            + "<EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<EventOptionCountRange value=\"(0, 0)\"/><MasteryStatusCountRange value=\"(0, 0)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"CriticalRating\"/>"
            + "<ValueRange value=\"(15, 15)\"/><Probability value=\"1.0\"/></item></Statuses>"
            + "</item></OptionDetails><GoodOptionDetails/></item></item></root>",
        StandardCharsets.UTF_8);
    Files.writeString(
        itemDir.resolve("IdentifyUnsealCostInfo.xml"),
        "<root><item><IdentifyCost><item><CostType value=\"IDENTIFY\"/><Grade value=\"RARE\"/>"
            + "<LevelRange value=\"(1, 100)\"/><Gold value=\"200\"/><Materials/>"
            + "</item></IdentifyCost></item></root>",
        StandardCharsets.UTF_8);
    Files.writeString(luaDir.resolve("PriceTable.lua"), "PriceTable = {}\n", StandardCharsets.UTF_8);
    Files.writeString(luaDir.resolve("GetPrice.lua"), "function GetSellPrice(l,g) return 1000 end\n", StandardCharsets.UTF_8);
    Files.writeString(luaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l,g) return 10 end\n", StandardCharsets.UTF_8);
    Files.writeString(luaDir.resolve("GetDisassembleOutputId.lua"), "function GetDisassembleOutputId(l,g) return 'Mat' end\n", StandardCharsets.UTF_8);
    Files.writeString(luaDir.resolve("ScoreFomula.lua"), "function CalculateScore(a,b) return a + b end\n", StandardCharsets.ISO_8859_1);
  }

  private static void setGold(Database db, long charId, long gold) throws Exception {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
      ps.setLong(1, gold);
      ps.setLong(2, charId);
      ps.executeUpdate();
    }
  }

  private static long queryGold(Database db, long charId) throws Exception {
    return queryLong(db, "SELECT gold FROM game_character WHERE id=" + charId);
  }

  private static long countItem(Database db, long charId, String itemId) throws Exception {
    return queryLong(
        db,
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory WHERE character_id="
            + charId
            + " AND item_id='"
            + itemId
            + "'");
  }

  private static double queryDurability(Database db, long instanceId) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement();
        var rs = st.executeQuery("SELECT durability FROM character_inventory WHERE id=" + instanceId)) {
      require(rs.next(), "装备实例不存在");
      return rs.getDouble(1);
    }
  }

  private static long countIdentifyStats(Database db, long instanceId) throws Exception {
    return queryLong(
        db,
        "SELECT count(*) FROM equipment_instance_status WHERE instance_id="
            + instanceId
            + " AND source='p3:SDB-identify'");
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      require(rs.next(), "查询无结果: " + sql);
      return rs.getLong(1);
    }
  }

  private static Packet findOpcode(List<Packet> packets, int opcode) {
    for (Packet packet : packets) {
      if (packet.opcode() == opcode) {
        return packet;
      }
    }
    return null;
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    var result = new ArrayList<Packet>();
    channel.runPendingTasks();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        require(data.readUnsignedShortLE() == FrameCodec.HASH_NETSTREAM, "原生帧签名不符");
        int opcode = data.readUnsignedShortLE();
        require(length == data.readableBytes() + FrameCodec.HEADER_LEN, "原生帧长度不符");
        byte[] body = new byte[data.readableBytes()];
        data.readBytes(body);
        result.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return result;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
