// 【模块职责】验证 0xD73C（ReidentifyAllInOne）立即生效路径统一推送 60812 背包定义、回发 0xE45E 并记录 0xD73C 账本操作码。
// 【上游入口与下游输出】独立临时 SQLite + 最小资源夹具 + EmbeddedChannel -> EconomyPacketRouter(0xD73C/0xDAFF)。
// 【线程模型与不变量】无修饰/带锁无保护石 0xD73C 均立生效且推目标装备 60812 与 0xE45E；带保护石 0xD73C 保持暂存契约；0xDAFF 保持 0x3234 与 60812。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 EconomyPacketRouter.handleReidentify 或 publishAppliedReidentify 后须重跑本回归。
package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.economy.EconomyPacketRouter;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureDb;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L133ReidentifyAllInOneSyncTest {
  private static final int OP_REIDENTIFY = 0xDAFF;
  private static final int OP_REIDENTIFY_ALL_IN_ONE = 0xD73C;
  private static final int OP_REIDENTIFY_RESULT = 0x3234;
  private static final int OP_REIDENTIFY_ALL_IN_ONE_RESULT =
      P12ConditionalS2cCodec.OP_REIDENTIFY_ALL_IN_ONE;
  private static final int OP_BACKPACK_DEF = 60812;
  private static final int[] CRC_TABLE = buildCrcTable();

  private L133ReidentifyAllInOneSyncTest() {}

  public static void main(String[] args) throws Exception {
    Path work =
        args.length > 0
            ? Path.of(args[0]).toAbsolutePath().normalize()
            : Files.createTempDirectory("l133-reidentify-d73c-sync-");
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
    try (Database db = new Database(config.databasePath(), config.soloBalance())) {
      db.applySchema();
      EquipmentMigration.apply(db);
      seedDb(db);
      try (GameContext ctx = newContext(config, db)) {
        InventoryItemBusiness.bind(ctx.database(), ctx.equipment());
        EmbeddedChannel channel = new EmbeddedChannel();
        try {
          Session session = loginSession(ctx, channel);
          verifyUnmodifiedD73c(db, ctx, session, channel);
          verifyLockedWithoutProtectorD73c(db, ctx, session, channel);
          verifyProtectedStagedD73c(db, ctx, session, channel);
          verifyTraditionalDaff(db, ctx, session, channel);
        } finally {
          channel.finishAndReleaseAll();
        }
      }
    }
    System.out.println("L133_REIDENTIFY_ALL_IN_ONE_SYNC PASS");
  }

  private static void verifyUnmodifiedD73c(
      Database db, GameContext ctx, Session session, EmbeddedChannel channel) throws Exception {
    resetFixture(db);
    long d73cBefore = ledgerCount(db, OP_REIDENTIFY_ALL_IN_ONE);
    long daffBefore = ledgerCount(db, OP_REIDENTIFY);
    var replies =
        dispatchAndDrain(
            ctx,
            session,
            channel,
            nativePacket(
                OP_REIDENTIFY_ALL_IN_ONE,
                buildReidentifyPayload("Reidentify_AllGood_01", "", 0L, 0, "", List.of())));

    require(
        findOpcodeResult(replies, OP_REIDENTIFY_RESULT) == -1,
        "无修饰 0xD73C 不得回发旧 0x3234");
    var allInOne = findReidentifyAllInOneResult(replies);
    require(
        allInOne != null && allInOne.result() == 0,
        "无修饰 0xD73C 必须回发 0xE45E result=0");
    require(
        allInOne.item().serial() == 5101L,
        "无修饰 0xD73C 回包 0xE45E 必须携带目标装备 serial 5101");
    require(
        pendingCount(db, 101L, 5101L) == 0,
        "无修饰 0xD73C 必须立即生效而不创建暂存记录");
    String stats = queryStats(db, 5101L);
    require(
        "AttackPower=10.0;CriticalDamage=88.0;".equals(stats),
        "无修饰 0xD73C 必须立即写入 GoodOptionDetails 词条，实际: " + stats);
    require(
        countOpcode(replies, OP_BACKPACK_DEF) >= 2,
        "无修饰 0xD73C 必须推送消耗品与目标装备 60812 同步包");
    require(
        containsUpdatedEquipmentPacket(ctx, replies, 101, 5101L),
        "无修饰 0xD73C 必须推送更新后目标装备 5101 的 60812 背包定义包");
    require(
        ledgerCount(db, OP_REIDENTIFY_ALL_IN_ONE) == d73cBefore + 1,
        "无修饰 0xD73C 必须在 economy_ledger_tx 记录 1 条 reason_opcode=0xD73C");
    require(
        ledgerCount(db, OP_REIDENTIFY) == daffBefore,
        "无修饰 0xD73C 不得误记 reason_opcode=0xDAFF");
  }

  private static void verifyLockedWithoutProtectorD73c(
      Database db, GameContext ctx, Session session, EmbeddedChannel channel) throws Exception {
    resetFixture(db);
    long d73cBefore = ledgerCount(db, OP_REIDENTIFY_ALL_IN_ONE);
    long daffBefore = ledgerCount(db, OP_REIDENTIFY);
    var replies =
        dispatchAndDrain(
            ctx,
            session,
            channel,
            nativePacket(
                OP_REIDENTIFY_ALL_IN_ONE,
                buildReidentifyPayload(
                    "Reidentify_All_01",
                    "",
                    0L,
                    0,
                    "",
                    List.of(Map.entry(0L, "AttackPower")))));

    require(
        findOpcodeResult(replies, OP_REIDENTIFY_RESULT) == -1,
        "带锁无保护石 0xD73C 不得回发 0x3234");
    var allInOne = findReidentifyAllInOneResult(replies);
    require(
        allInOne != null && allInOne.result() == 0,
        "带锁无保护石 0xD73C 必须回发 0xE45E result=0");
    require(
        allInOne.item().serial() == 5101L,
        "带锁无保护石 0xD73C 回包 0xE45E 必须携带目标装备 serial 5101");
    require(
        pendingCount(db, 101L, 5101L) == 0,
        "带锁无保护石 0xD73C 必须立即生效而不创建暂存记录");
    String stats = queryStats(db, 5101L);
    require(
        "AttackPower=123.5;MaxHp=50.0;".equals(stats),
        "带锁无保护石 0xD73C 必须保留锁定词条并写入新词条，实际: " + stats);
    require(
        countOpcode(replies, OP_BACKPACK_DEF) >= 3,
        "带锁无保护石 0xD73C 必须推送催化石、锁词条石与更新后目标装备共至少 3 个 60812 包");
    require(
        containsUpdatedEquipmentPacket(ctx, replies, 101, 5101L),
        "带锁无保护石 0xD73C 必须推送更新后目标装备 5101 的 60812 背包定义包");
    require(
        ledgerCount(db, OP_REIDENTIFY_ALL_IN_ONE) == d73cBefore + 1,
        "带锁无保护石 0xD73C 必须在 economy_ledger_tx 记录 1 条 reason_opcode=0xD73C");
    require(
        ledgerCount(db, OP_REIDENTIFY) == daffBefore,
        "带锁无保护石 0xD73C 不得误记 reason_opcode=0xDAFF");
  }

  private static void verifyProtectedStagedD73c(
      Database db, GameContext ctx, Session session, EmbeddedChannel channel) throws Exception {
    resetFixture(db);
    var replies =
        dispatchAndDrain(
            ctx,
            session,
            channel,
            nativePacket(
                OP_REIDENTIFY_ALL_IN_ONE,
                buildReidentifyPayload(
                    "Reidentify_AllGood_01", "Reidentify_Protect_01", 0L, 0, "", List.of())));

    require(
        findOpcodeResult(replies, OP_REIDENTIFY_RESULT) == -1,
        "带保护石 0xD73C 不得回发 0x3234");
    var allInOne = findReidentifyAllInOneResult(replies);
    require(
        allInOne != null && allInOne.result() == 0 && allInOne.item().serial() == 5101L,
        "带保护石 0xD73C 必须保持回发 0xE45E 预览结果");
    require(
        pendingCount(db, 101L, 5101L) == 1,
        "带保护石 0xD73C 必须保持暂存 pending 记录");
    require(
        "AttackPower=123.5;CriticalRating=45.0;".equals(queryStats(db, 5101L)),
        "带保护石 0xD73C 暂存阶段不得改写现役词条");
    require(
        countOpcode(replies, OP_BACKPACK_DEF) == 2,
        "带保护石 0xD73C 暂存阶段仅应推送 2 个消耗品 60812，不应推送目标装备 60812");
    require(
        !containsUpdatedEquipmentPacket(ctx, replies, 101, 5101L),
        "带保护石 0xD73C 暂存阶段不得推送目标装备 60812");
  }

  private static void verifyTraditionalDaff(
      Database db, GameContext ctx, Session session, EmbeddedChannel channel) throws Exception {
    resetFixture(db);
    var plainReplies =
        dispatchAndDrain(
            ctx,
            session,
            channel,
            nativePacket(
                OP_REIDENTIFY,
                buildReidentifyPayload("Reidentify_AllGood_01", "", 0L, 0, "", List.of())));

    require(
        findOpcodeResult(plainReplies, OP_REIDENTIFY_RESULT) == 0,
        "传统无修饰 0xDAFF 必须继续回发 0x3234 result=0");
    require(
        findReidentifyAllInOneResult(plainReplies) == null,
        "传统无修饰 0xDAFF 不得回发 0xE45E");
    require(
        containsUpdatedEquipmentPacket(ctx, plainReplies, 101, 5101L),
        "传统无修饰 0xDAFF 必须推送更新后目标装备 60812");

    resetFixture(db);
    var lockedReplies =
        dispatchAndDrain(
            ctx,
            session,
            channel,
            nativePacket(
                OP_REIDENTIFY,
                buildReidentifyPayload(
                    "Reidentify_All_01",
                    "",
                    0L,
                    0,
                    "",
                    List.of(Map.entry(0L, "AttackPower")))));

    require(
        findOpcodeResult(lockedReplies, OP_REIDENTIFY_RESULT) == 0,
        "传统带锁无保护石 0xDAFF 必须继续回发 0x3234 result=0");
    require(
        findReidentifyAllInOneResult(lockedReplies) == null,
        "传统带锁无保护石 0xDAFF 不得回发 0xE45E");
    require(
        containsUpdatedEquipmentPacket(ctx, lockedReplies, 101, 5101L),
        "传统带锁无保护石 0xDAFF 必须推送更新后目标装备 60812");
  }

  private static boolean containsUpdatedEquipmentPacket(
      GameContext ctx, List<Packet> replies, int owner, long instanceId) {
    FeatureDb.InvRow updated =
        new FeatureDb(ctx.database()).inventory(owner).stream()
            .filter(row -> row.id() == instanceId && !row.equipped())
            .findFirst()
            .orElseThrow();
    byte[] expected = BackpackSender.buildDefinition(updated, updated.count());
    return replies.stream()
        .anyMatch(p -> p.opcode() == OP_BACKPACK_DEF && Arrays.equals(p.body(), expected));
  }

  private static long countOpcode(List<Packet> packets, int opcode) {
    return packets.stream().filter(p -> p.opcode() == opcode).count();
  }

  private static int findOpcodeResult(List<Packet> packets, int opcode) {
    for (Packet p : packets) {
      if (p.opcode() == opcode) {
        return (int) new PacketReader(p.body()).u32();
      }
    }
    return -1;
  }

  private static P12ConditionalS2cCodec.ItemResultData findReidentifyAllInOneResult(
      List<Packet> packets) {
    for (Packet p : packets) {
      if (p.opcode() == OP_REIDENTIFY_ALL_IN_ONE_RESULT) {
        return P12ConditionalS2cCodec.decodeItemResult(OP_REIDENTIFY_ALL_IN_ONE_RESULT, p.body());
      }
    }
    return null;
  }

  private static byte[] buildReidentifyPayload(
      String itemId,
      String protectorId,
      long tab,
      int slot,
      String evalId,
      List<Map.Entry<Long, String>> changeOptions) {
    var pw =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr(itemId))
            .bytes(RoleListBuilder.wstr(protectorId))
            .u32(tab)
            .u16(slot)
            .bytes(RoleListBuilder.wstr(evalId))
            .u16(OpcodeHash.hash16("ChangeOptions"))
            .u16(Phase8EconomyCodec.MAP_TAG)
            .u32(changeOptions.size());
    for (var entry : changeOptions) {
      pw.u32(entry.getKey()).bytes(RoleListBuilder.wstr(entry.getValue()));
    }
    return pw.toByteArray();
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
    throw new AssertionError("无法构造真实 CRC16 尾部");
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

  private static List<Packet> dispatchAndDrain(
      GameContext ctx, Session session, EmbeddedChannel channel, Packet uplink) {
    require(
        EconomyPacketRouter.tryHandle(ctx, session, uplink),
        "EconomyPacketRouter 必须处理 0x" + Integer.toHexString(uplink.opcode()));
    var out = new ArrayList<Packet>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int len = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int op = data.readUnsignedShortLE();
        byte[] body = new byte[len - FrameCodec.HEADER_LEN];
        data.readBytes(body);
        out.add(new Packet(op, body));
      } finally {
        data.release();
      }
    }
    return out;
  }

  private static GameContext newContext(ServerConfig config, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static Session loginSession(GameContext ctx, EmbeddedChannel channel) {
    var session = new Session("l133-d73c-sync", channel, Stage.GAME);
    session.account("reid_sync_tester");
    session.accountId(10L);
    session.selectCharacter(ctx.characters().findById(101));
    session.playerSerial(101);
    session.villageEntry(true);
    session.combatPlayerHp(1000);
    return session;
  }

  private static void resetFixture(Database db) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      if (TradeModels.tableExists(conn, "pending_reidentify_options")) {
        st.execute("DELETE FROM pending_reidentify_options");
      }
      st.execute("DELETE FROM equipment_instance_status WHERE instance_id=5101");
      st.execute(
          "INSERT INTO equipment_instance_status VALUES"
              + "(5101,'STATUS','AttackPower',123.5,'p3:SDB-identify'),"
              + "(5101,'STATUS','CriticalRating',45.0,'p3:SDB-identify')");
      st.execute("UPDATE character_inventory SET stack_count=20 WHERE id IN (5102,5103,5104,5106)");
    }
  }

  private static long pendingCount(Database db, long charId, long instanceId) throws Exception {
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "pending_reidentify_options")) {
        return 0L;
      }
    }
    return queryLong(
        db,
        "SELECT count(*) FROM pending_reidentify_options WHERE character_id="
            + charId
            + " AND instance_id="
            + instanceId);
  }

  private static long ledgerCount(Database db, int opcode) throws Exception {
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "economy_ledger_tx")) {
        return 0L;
      }
    }
    return queryLong(
        db, "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=" + opcode);
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static String queryStats(Database db, long instanceId) throws Exception {
    var sb = new StringBuilder();
    try (Connection conn = db.open();
        var ps =
            conn.prepareStatement(
                "SELECT status_key, value FROM equipment_instance_status "
                    + "WHERE instance_id=? AND kind='STATUS' AND source='p3:SDB-identify' "
                    + "ORDER BY status_key")) {
      ps.setLong(1, instanceId);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          sb.append(rs.getString(1)).append('=').append(rs.getDouble(2)).append(';');
        }
      }
    }
    return sb.toString();
  }

  private static void seedDb(Database db) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      if (!TradeModels.columnExists(conn, "character_inventory", "expire_time")) {
        st.execute("ALTER TABLE character_inventory ADD COLUMN expire_time TEXT DEFAULT ''");
      }
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'reid_sync_tester','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
              + "VALUES(101,10,0,'ReidSyncHero',1,60,50000)");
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
              + "EquipInfo_BaseStatusId TEXT DEFAULT '', Disassemblable TEXT DEFAULT 'true')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER, attack_power REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, scope TEXT, tab_value INTEGER)");
      st.execute("DELETE FROM inventory_tab_map");
      st.execute(
          "INSERT INTO inventory_tab_map VALUES"
              + "('EQUIPMENT_TAB','ROLE',0),('CONSUME_TAB','ROLE',1),('MATERIAL_TAB','ROLE',2)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("DELETE FROM InventoryExtendLevelInfo");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 48, 0, 'GeneralInfo_CN.xml')");
      st.execute(
          "INSERT INTO ItemInfo VALUES"
              + "(101,'Weapon_Reid_01','EQUIPMENT_TAB','MAIN_WEAPON','60',100.0,'true',NULL,NULL,'','','','','','','','RARE',1,0,'','','true'),"
              + "(102,'Reidentify_AllGood_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','ALL','(0,0)','(0,0)','(0,0)','RARE',99,0,'','','true'),"
              + "(103,'Reidentify_Lock_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_LOCK','','','(0,0)','(0,0)','(0,0)','RARE',99,0,'','','true'),"
              + "(104,'Reidentify_Protect_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_PROTECT','','','(0,0)','(0,0)','(0,0)','RARE',99,0,'','','true'),"
              + "(106,'Reidentify_All_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL','TargetItemType','ALL','(0,0)','(0,0)','(0,0)','RARE',99,0,'','','true')");
      st.execute(
          "INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice) VALUES"
              + "(5101,101,0,95101,101,'Weapon_Reid_01',0,0,1,0,0,'RARE',100.0,'p3:SDB-identify'),"
              + "(5102,101,0,95102,102,'Reidentify_AllGood_01',1,0,20,0,0,'RARE',0,''),"
              + "(5103,101,1,95103,103,'Reidentify_Lock_01',1,1,20,0,0,'RARE',0,''),"
              + "(5104,101,2,95104,104,'Reidentify_Protect_01',1,2,20,0,0,'RARE',0,''),"
              + "(5106,101,4,95106,106,'Reidentify_All_01',1,4,20,0,0,'RARE',0,'')");
    }
  }

  private static Path seedResources(Path res) throws Exception {
    Path dbDir = res.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Path luaDir = res.resolve("Common/Script/Formula");
    Files.createDirectories(itemDir);
    Files.createDirectories(luaDir);
    Files.writeString(
        dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><RepairFeeRateOfEquipmentPrice value=\"0.1\"/>"
            + "<WeaponDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<ArmorDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<AccessoryDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<MaxCraftAndBuyCount value=\"10\"/></item></root>");
    Files.writeString(
        dbDir.resolve("IdentifyOptionList.xml"),
        "<root><item><item value=\"/Database/IdentifyTest.xml\"/></item></root>");
    Files.writeString(
        dbDir.resolve("IdentifyTest.xml"),
        "<root><item><item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"RARE\"/>"
            + "<EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails><item>"
            + "<LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(2, 2)\"/>"
            + "<EventOptionCountRange value=\"(0, 0)\"/><MasteryStatusCountRange value=\"(0, 0)\"/>"
            + "<Statuses>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"AttackPower\"/>"
            + "<ValueRange value=\"(10, 10)\"/><Probability value=\"1.0\"/></item>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"MaxHp\"/>"
            + "<ValueRange value=\"(50, 50)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses>"
            + "</item></OptionDetails><GoodOptionDetails><item>"
            + "<LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(2, 2)\"/>"
            + "<EventOptionCountRange value=\"(0, 0)\"/><MasteryStatusCountRange value=\"(0, 0)\"/>"
            + "<Statuses>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"AttackPower\"/>"
            + "<ValueRange value=\"(10, 10)\"/><Probability value=\"1.0\"/></item>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"CriticalDamage\"/>"
            + "<ValueRange value=\"(88, 88)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses>"
            + "</item></GoodOptionDetails></item></item></root>");
    Files.writeString(
        itemDir.resolve("IdentifyUnsealCostInfo.xml"),
        "<root><item><IdentifyCost/></item></root>");
    Files.writeString(luaDir.resolve("PriceTable.lua"), "PriceTable = {}\n");
    Files.writeString(luaDir.resolve("GetPrice.lua"), "function GetSellPrice(l,g) return 100 end\n");
    Files.writeString(
        luaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l,g) return 10 end\n");
    Files.writeString(
        luaDir.resolve("GetDisassembleOutputId.lua"),
        "function GetDisassembleOutputId(l,g) return 'Mat' end\n");
    return res;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
