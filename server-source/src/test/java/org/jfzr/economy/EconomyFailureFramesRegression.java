// 【模块职责】验证 0x2845 旧费用严格拒收及 0x2845/0xD1E1/0xBF00 失败路径的原生 S2C 错误帧。
// 【上游入口与下游输出】独立临时 SQLite + 最小资源夹具 + EmbeddedChannel -> EconomyPacketRouter。
// 【线程模型与不变量】单 JVM 隔离夹具，拒收时不扣金币、不改耐久与词条，截断帧不抛二次异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更鉴定/修理/回购失败回包或入参校验后须重跑本回归。
package org.jfzr.economy;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class EconomyFailureFramesRegression {
  private static final int OP_IDENTIFY = 0x2845;
  private static final int OP_IDENTIFY_RESULT = 0x9B5E;
  private static final int OP_REPAIR = 0xD1E1;
  private static final int OP_REPAIR_RESULT = 0x176E;
  private static final int OP_REBUY = 0xBF00;
  private static final int OP_NOTICE = 3695;
  private static final int BLOCK_EXP_TAG = OpcodeHash.hash16("BlockExpiration");
  private static final String REJECT = "本地交易未执行，请检查物品、条件及背包空间。";

  private EconomyFailureFramesRegression() {}

  public static void main(String[] args) throws Exception {
    Path work =
        args.length > 0
            ? Path.of(args[0]).toAbsolutePath().normalize()
            : Files.createTempDirectory("economy-failure-frames-");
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
      CharacterDao.Character actor = seedActorAndItems(ctx.database());
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session session = createSession(ctx, channel, actor);
        verifyIdentifyOldCostRejected(ctx, channel, session, actor.id());
        verifyIdentifyInsufficientGoldAndSuccess(ctx, channel, session, actor.id());
        verifyRepairFailureFrames(ctx, channel, session, actor.id());
        verifyRebuyFailureAndTruncatedFrames(ctx, channel, session, actor.id());
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("ECONOMY_FAILURE_FRAMES PASS");
  }

  private static void verifyIdentifyOldCostRejected(
      GameContext ctx, EmbeddedChannel channel, Session session, long charId) throws Exception {
    setGold(ctx.database(), charId, 1000L);
    byte[] req = new PacketWriter().u32(0).u16(0).u8(1).toByteArray();
    require(EconomyPacketRouter.tryHandle(ctx, session, new Packet(OP_IDENTIFY, req)), "0x2845 handled");
    List<Packet> replies = drain(channel);
    assertIdentifyFailureReplies(replies);
    require(queryGold(ctx.database(), charId) == 1000L, "old=1 reject must not deduct gold");
    require(countIdentifyStats(ctx.database(), 6101L) == 0, "old=1 reject must not identify item");
  }

  private static void verifyIdentifyInsufficientGoldAndSuccess(
      GameContext ctx, EmbeddedChannel channel, Session session, long charId) throws Exception {
    setGold(ctx.database(), charId, 50L);
    byte[] req = new PacketWriter().u32(0).u16(0).u8(0).toByteArray();
    require(EconomyPacketRouter.tryHandle(ctx, session, new Packet(OP_IDENTIFY, req)), "0x2845 handled");
    List<Packet> replies = drain(channel);
    assertIdentifyFailureReplies(replies);
    require(queryGold(ctx.database(), charId) == 50L, "insufficient gold must not deduct gold");
    require(countIdentifyStats(ctx.database(), 6101L) == 0, "insufficient gold must not identify item");

    setGold(ctx.database(), charId, 500L);
    require(EconomyPacketRouter.tryHandle(ctx, session, new Packet(OP_IDENTIFY, req)), "0x2845 handled");
    List<Packet> okReplies = drain(channel);
    Packet result = findOpcode(okReplies, OP_IDENTIFY_RESULT);
    require(result != null, "valid 0x2845 must emit 0x9B5E");
    assertIdentifyResultBody(result.body(), 0L);
    require(queryGold(ctx.database(), charId) == 300L, "valid 0x2845 must deduct 200 gold");
    require(countIdentifyStats(ctx.database(), 6101L) > 0, "valid 0x2845 must roll stats");
  }

  private static void verifyRepairFailureFrames(
      GameContext ctx, EmbeddedChannel channel, Session session, long charId) throws Exception {
    setGold(ctx.database(), charId, 5L);
    require(
        EconomyPacketRouter.tryHandle(ctx, session, new Packet(OP_REPAIR, new byte[] {2})),
        "invalid 0xD1E1 handled");
    assertRepairFailureReplies(drain(channel));

    require(
        EconomyPacketRouter.tryHandle(ctx, session, new Packet(OP_REPAIR, new byte[] {1})),
        "insufficient-gold 0xD1E1 handled");
    assertRepairFailureReplies(drain(channel));
    require(queryGold(ctx.database(), charId) == 5L, "failed repair must not deduct gold");
  }

  private static void verifyRebuyFailureAndTruncatedFrames(
      GameContext ctx, EmbeddedChannel channel, Session session, long charId) throws Exception {
    long goldBefore = queryGold(ctx.database(), charId);
    byte[] badIdx = new PacketWriter().u32(7).u32(0).toByteArray();
    require(EconomyPacketRouter.tryHandle(ctx, session, new Packet(OP_REBUY, badIdx)), "0xBF00 handled");
    assertRebuyFailureReplies(drain(channel), 7L);

    require(
        EconomyPacketRouter.tryHandle(ctx, session, new Packet(OP_REBUY, new byte[0])),
        "empty 0xBF00 handled");
    assertRebuyFailureReplies(drain(channel), 0L);

    require(
        EconomyPacketRouter.tryHandle(ctx, session, new Packet(OP_REBUY, new byte[] {1, 2})),
        "short 0xBF00 handled");
    assertRebuyFailureReplies(drain(channel), 0L);
    require(channel.isOpen() && channel.isActive(), "channel must stay open after truncated 0xBF00");
    require(queryGold(ctx.database(), charId) == goldBefore, "failed rebuy must not alter gold");
  }

  private static void assertIdentifyFailureReplies(List<Packet> replies) {
    require(replies.size() == 2, "expected 0x9B5E + 3695 for failed 0x2845, got " + replies.size());
    require(replies.get(0).opcode() == OP_IDENTIFY_RESULT, "expected 0x9B5E first");
    assertIdentifyResultBody(replies.get(0).body(), 1L);
    assertRejectNotice(replies.get(1));
  }

  private static void assertIdentifyResultBody(byte[] body, long expectedResult) {
    require(body.length == 16, "0x9B5E payload must be 16 bytes, got " + body.length);
    PacketReader reader = new PacketReader(body);
    require(reader.u32() == expectedResult, "unexpected 0x9B5E Result");
    require(reader.u16() == BLOCK_EXP_TAG, "unexpected 0x9B5E BlockExpiration field tag");
    require(reader.u16() == 30425, "unexpected 0x9B5E DateTime type tag");
    require(reader.u64() == 0L, "unexpected 0x9B5E DateTime ticks");
    require(reader.remaining() == 0, "unexpected trailing bytes in 0x9B5E");
  }

  private static void assertRepairFailureReplies(List<Packet> replies) {
    require(replies.size() == 2, "expected 0x176E + 3695 for failed 0xD1E1, got " + replies.size());
    require(replies.get(0).opcode() == OP_REPAIR_RESULT, "expected 0x176E first");
    require(replies.get(0).body().length == 4, "0x176E payload must be 4 bytes");
    require(new PacketReader(replies.get(0).body()).u32() == 1L, "expected 0x176E Result=1");
    assertRejectNotice(replies.get(1));
  }

  private static void assertRebuyFailureReplies(List<Packet> replies, long expectedIndex) {
    require(replies.size() == 2, "expected 0xBF00 + 3695 for failed 0xBF00, got " + replies.size());
    require(replies.get(0).opcode() == OP_REBUY, "expected 0xBF00 first");
    require(replies.get(0).body().length == 8, "0xBF00 payload must be 8 bytes");
    PacketReader reader = new PacketReader(replies.get(0).body());
    require(reader.u32() == expectedIndex, "unexpected 0xBF00 index");
    require(reader.u32() == 1L, "expected 0xBF00 Result=1");
    assertRejectNotice(replies.get(1));
  }

  private static void assertRejectNotice(Packet packet) {
    require(packet.opcode() == OP_NOTICE, "expected 3695 notice");
    require(Arrays.equals(packet.body(), RoleListBuilder.wstr(REJECT)), "unexpected 3695 body");
  }

  private static Packet findOpcode(List<Packet> packets, int opcode) {
    for (Packet packet : packets) {
      if (packet.opcode() == opcode) {
        return packet;
      }
    }
    return null;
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

  private static CharacterDao.Character seedActorAndItems(Database db) throws Exception {
    var account = new AccountDao(db).findOrCreate("econ_fail_acct", "");
    CharacterDao.Character actor = new CharacterDao(db).create(account.id(), 0, "EconFailHero", 1);
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      if (!TradeModels.columnExists(conn, "character_inventory", "expire_time")) {
        st.execute("ALTER TABLE character_inventory ADD COLUMN expire_time TEXT DEFAULT ''");
      }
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
      st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER, instance_id INTEGER, slot TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_instance_status("
              + "instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER, attack_power REAL)");
      st.execute(
          "INSERT INTO ItemInfo VALUES"
              + "(201,'Weapon_Unid_01','EQUIPMENT_TAB','MAIN_WEAPON','45',100.0,'false',NULL,NULL,'','','','','','','','RARE',1,0,'',''),"
              + "(202,'Weapon_Worn_01','EQUIPMENT_TAB','MAIN_WEAPON','45',100.0,'true',NULL,NULL,'','','','','','','','RARE',1,0,'','')");
      st.execute(
          "INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice) VALUES"
              + "(6101," + actor.id() + ",0,96101,201,'Weapon_Unid_01',0,0,1,0,0,'RARE',100.0,''),"
              + "(6102," + actor.id() + ",1,96102,202,'Weapon_Worn_01',0,1,1,1,0,'RARE',10.0,'')");
      st.execute(
          "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id) VALUES("
              + actor.id() + ",'MAIN_WEAPON',202,6102)");
    }
    return actor;
  }

  private static Session createSession(
      GameContext ctx, EmbeddedChannel channel, CharacterDao.Character actor) {
    Session session = new Session("econ-fail-session", channel, Stage.GAME);
    session.account("econ_fail_acct");
    session.accountId(actor.accountId());
    session.selectCharacter(actor);
    session.playerSerial(Math.toIntExact(actor.id()));
    session.currentStage("Ep01Village01");
    session.combatSector("Sector01");
    session.villageEntry(true);
    session.combatPlayerHp(100);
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
        "<root><item><RepairFeeRateOfEquipmentPrice value=\"0.5\"/>"
            + "<WeaponDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<ArmorDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<AccessoryDurabilityDecreasePerHit value=\"0.1\"/></item></root>",
        StandardCharsets.UTF_8);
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
        "<root><item><IdentifyCost><item>"
            + "<CostType value=\"IDENTIFY\"/><Grade value=\"RARE\"/>"
            + "<LevelRange value=\"(1, 100)\"/><Gold value=\"200\"/><Materials/>"
            + "</item></IdentifyCost></item></root>",
        StandardCharsets.UTF_8);
    Files.writeString(luaDir.resolve("PriceTable.lua"), "PriceTable = {}\n", StandardCharsets.UTF_8);
    Files.writeString(
        luaDir.resolve("GetPrice.lua"),
        "function GetSellPrice(l,g) return 1000 end\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        luaDir.resolve("GetDisassembleFee.lua"),
        "function GetDisassembleFee(l,g) return 10 end\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        luaDir.resolve("GetDisassembleOutputId.lua"),
        "function GetDisassembleOutputId(l,g) return 'Mat' end\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        luaDir.resolve("ScoreFomula.lua"),
        "function CalculateScore(a,b) return a + b end\n",
        StandardCharsets.ISO_8859_1);
    return res;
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
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "character missing");
        return rs.getLong(1);
      }
    }
  }

  private static int countIdentifyStats(Database db, long instanceId) throws Exception {
    try (Connection conn = db.open();
        var ps =
            conn.prepareStatement(
                "SELECT count(*) FROM equipment_instance_status "
                    + "WHERE instance_id=? AND source='p3:SDB-identify'")) {
      ps.setLong(1, instanceId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    var result = new ArrayList<Packet>();
    channel.runPendingTasks();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        require(data.readUnsignedShortLE() == FrameCodec.HASH_NETSTREAM, "native frame signature");
        int opcode = data.readUnsignedShortLE();
        require(length == data.readableBytes() + FrameCodec.HEADER_LEN, "native frame length");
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
