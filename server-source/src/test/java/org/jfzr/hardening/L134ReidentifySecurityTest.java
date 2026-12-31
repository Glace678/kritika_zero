// 【职责】验证 L134 修饰符重鉴定（0xD73C/0xDAFF）的催化剂池分流、部位/区间校验与保护石待定门禁。
// 【上下游】驱动 EconomyPacketRouter 与 RepairAndOptionService，核对 equipment_instance_status 与 pending_reidentify_options。
// 【不变量】仅使用临时 SQLite 与临时 XML，不触碰真实存档；失败请求整笔回滚，无保护石不得写入待定表。
// 【修改指南】每次变更重鉴定催化剂校验或待定暂存逻辑后必须运行本测试验证。
package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.economy.EconomyPacketRouter;
import org.jfzr.economy.RepairAndOptionService;
import org.jfzr.economy.TradeModels;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L134ReidentifySecurityTest {
  private static final int[] CRC_TABLE = buildCrcTable();

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l134-reidentify-sec-");
    Path resDir = seedResources(tmpDir.resolve("res"));
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    System.setProperty("jfzr.resourceRoot", resDir.toString());
    try {
      verifyNormalCatalystAndNoProtectorDirectApply(tmpDir.resolve("normal.db"));
      verifyPetCatalystRejectedAndRolledBack(tmpDir.resolve("pet.db"), resDir);
      verifyRangedGoodCatalystAcceptedAndOutOfRangeRejected(tmpDir.resolve("range.db"));
      verifyProtectorPendingCancelConfirmAndStaleCleanup(tmpDir.resolve("protector.db"));
      System.out.println("ALL L134 REIDENTIFY SECURITY CHECKS PASSED (4/4)!");
    } finally {
      if (prevRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevRoot);
      }
    }
  }

  private static void verifyNormalCatalystAndNoProtectorDirectApply(Path dbPath) throws Exception {
    try (Database db = openAndSeedDb(dbPath);
        GameContext ctx = newContext(db)) {
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        var replies =
            dispatchAndDrain(
                ctx,
                session,
                channel,
                nativePacket(
                    0xD73C,
                    buildReidentifyPayload("Cat_Normal_All", "", 0L, 0, "", List.of())));
        req(findReidentifyResult(replies) == 0, "REIDENTIFY_ALL 0xD73C must succeed");
        String stats = queryStats(db, 5101L);
        req(stats.contains("NormalOpt=12.0") && !stats.contains("GoodOpt"),
            "REIDENTIFY_ALL must roll only OptionDetails normal pool, got: " + stats);
        req(pendingCount(db, 101L, 5101L) == 0,
            "no-protector 0xD73C must NOT write pending_reidentify_options");
        req(stackCount(db, 5201L) == 4, "normal catalyst decremented by 1");

        // Attempting 0x9F4C cancel without protector must NOT roll back applied stats.
        var cancelReplies =
            dispatchAndDrain(ctx, session, channel, nativePacket(0x9F4C, new byte[] {0}));
        req(cancelReplies.stream().anyMatch(p -> p.opcode() == 3695),
            "0x9F4C cancel without pending must reject with notice packet 3695");
        req(queryStats(db, 5101L).equals(stats),
            "rejected cancel must keep directly applied stats intact");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [1/4]: 0xD73C REIDENTIFY_ALL 仅抽普通池且无保护石直接生效不可反悔");
  }

  private static void verifyPetCatalystRejectedAndRolledBack(Path dbPath, Path resDir)
      throws Exception {
    try (Database db = openAndSeedDb(dbPath);
        GameContext ctx = newContext(db)) {
      String statsBefore = queryStats(db, 5101L);
      var svc = new RepairAndOptionService(db, resDir);
      var mods =
          new RepairAndOptionService.ReidentifyModifiers(
              "Protector_01", "", Map.of(0, "LockStone_01"));
      expectReject(
          () -> svc.reidentifyWithModifiers(101L, 0, 0, "Cat_Pet_Only", mods, 99L),
          "TargetItemType=PET on MAIN_WEAPON must throw");
      req(stackCount(db, 5202L) == 3, "PET catalyst stack unchanged after service rejection");
      req(stackCount(db, 5204L) == 3, "protector stack unchanged after service rejection");
      req(stackCount(db, 5205L) == 3, "lock stone stack unchanged after service rejection");
      req(queryStats(db, 5101L).equals(statsBefore), "weapon stats unchanged after rejection");
      req(pendingCount(db, 101L, 5101L) == 0, "no pending row after PET catalyst rejection");

      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        var replies =
            dispatchAndDrain(
                ctx,
                session,
                channel,
                nativePacket(
                    0xD73C,
                    buildReidentifyPayload(
                        "Cat_Pet_Only",
                        "Protector_01",
                        0L,
                        0,
                        "",
                        List.of(Map.entry(0L, "LockStone_01")))));
        req(findReidentifyResult(replies) == 1, "0xD73C with PET catalyst must return result=1");
        req(stackCount(db, 5202L) == 3, "PET catalyst stack unchanged after packet rejection");
        req(stackCount(db, 5204L) == 3, "protector stack unchanged after packet rejection");
        req(stackCount(db, 5205L) == 3, "lock stone stack unchanged after packet rejection");
        req(pendingCount(db, 101L, 5101L) == 0, "no pending row after packet rejection");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [2/4]: TargetItemType='PET' 催化剂对武器重鉴定抛错并原子回滚");
  }

  private static void verifyRangedGoodCatalystAcceptedAndOutOfRangeRejected(Path dbPath)
      throws Exception {
    try (Database db = openAndSeedDb(dbPath);
        GameContext ctx = newContext(db)) {
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        // Legal Lv60 RARE weapon with (50,70) advanced catalyst -> succeeds and rolls GoodOptionDetails.
        var okReplies =
            dispatchAndDrain(
                ctx,
                session,
                channel,
                nativePacket(
                    0xD73C,
                    buildReidentifyPayload("Cat_Good_Range50_70", "", 0L, 0, "", List.of())));
        req(findReidentifyResult(okReplies) == 0,
            "ranged (50,70) advanced catalyst must succeed on Lv60 RARE weapon");
        String stats = queryStats(db, 5101L);
        req(stats.contains("GoodOpt=88.0") && !stats.contains("NormalOpt"),
            "REIDENTIFY_ALL_GOOD must roll GoodOptionDetails, got: " + stats);
        req(stackCount(db, 5203L) == 2, "ranged catalyst decremented by 1");
        req(pendingCount(db, 101L, 5101L) == 0, "no protector -> direct apply, pending empty");

        // Lv40 RARE weapon (slot 1) is outside (50,70) -> rejected and catalyst intact.
        var failReplies =
            dispatchAndDrain(
                ctx,
                session,
                channel,
                nativePacket(
                    0xD73C,
                    buildReidentifyPayload("Cat_Good_Range50_70", "", 0L, 1, "", List.of())));
        req(findReidentifyResult(failReplies) == 1,
            "Lv40 weapon must be rejected by (50,70) catalyst");
        req(stackCount(db, 5203L) == 2, "catalyst stack untouched on out-of-range rejection");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [3/4]: 合法区间 (50,70) 高级催化剂放行抽高级池，越界等级拒绝回滚");
  }

  private static void verifyProtectorPendingCancelConfirmAndStaleCleanup(Path dbPath)
      throws Exception {
    try (Database db = openAndSeedDb(dbPath);
        GameContext ctx = newContext(db)) {
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        String originalStats = queryStats(db, 5101L);

        // 1. Protector-backed 0xD73C writes pending without altering active stats; 0x9F4C cancel restores.
        var staged1 =
            dispatchAndDrain(
                ctx,
                session,
                channel,
                nativePacket(
                    0xD73C,
                    buildReidentifyPayload(
                        "Cat_Good_Range50_70",
                        "Protector_01",
                        0L,
                        0,
                        "",
                        List.of(Map.entry(0L, "AttackPower")))));
        req(findReidentifyResult(staged1) == 0, "protector-backed 0xD73C must succeed");
        req(pendingCount(db, 101L, 5101L) == 1, "protector-backed 0xD73C must write pending row");
        req(queryStats(db, 5101L).equals(originalStats),
            "active stats must remain unchanged while pending");
        req(stackCount(db, 5204L) == 2, "protector decremented by 1");
        req(stackCount(db, 5205L) == 2, "lock stone decremented by 1");

        var cancel = dispatchAndDrain(ctx, session, channel, nativePacket(0x9F4C, new byte[] {0}));
        req(cancel.stream().anyMatch(p -> p.opcode() == 60812), "0x9F4C cancel pushes bag update");
        req(pendingCount(db, 101L, 5101L) == 0, "0x9F4C cancel clears pending row");
        req(queryStats(db, 5101L).equals(originalStats), "0x9F4C cancel keeps original stats");

        // 2. Protector-backed 0xD73C followed by 0x328C confirm applies locked + GoodOpt.
        var staged2 =
            dispatchAndDrain(
                ctx,
                session,
                channel,
                nativePacket(
                    0xD73C,
                    buildReidentifyPayload(
                        "Cat_Good_Range50_70",
                        "Protector_01",
                        0L,
                        0,
                        "",
                        List.of(Map.entry(0L, "AttackPower")))));
        req(findReidentifyResult(staged2) == 0, "second protector-backed 0xD73C must succeed");
        req(pendingCount(db, 101L, 5101L) == 1, "pending row persisted before 0x328C confirm");
        var confirm = dispatchAndDrain(ctx, session, channel, nativePacket(0x328C, new byte[] {1}));
        req(confirm.stream().anyMatch(p -> p.opcode() == 60812), "0x328C confirm pushes bag update");
        req(pendingCount(db, 101L, 5101L) == 0, "0x328C confirm clears pending row");
        req(queryStats(db, 5101L).equals("AttackPower=123.5;GoodOpt=88.0;"),
            "0x328C confirm applies locked AttackPower + GoodOpt, got: " + queryStats(db, 5101L));

        // 3. Stale pending row is cleared when a subsequent no-protector 0xD73C executes.
        var staged3 =
            dispatchAndDrain(
                ctx,
                session,
                channel,
                nativePacket(
                    0xD73C,
                    buildReidentifyPayload("Cat_Good_Range50_70", "Protector_01", 0L, 0, "", List.of())));
        req(findReidentifyResult(staged3) == 0 && pendingCount(db, 101L, 5101L) == 1,
            "third protector-backed 0xD73C stages pending row");
        var direct =
            dispatchAndDrain(
                ctx,
                session,
                channel,
                nativePacket(
                    0xD73C,
                    buildReidentifyPayload("Cat_Normal_All", "", 0L, 0, "", List.of())));
        req(findReidentifyResult(direct) == 0, "no-protector 0xD73C succeeds over stale pending");
        req(pendingCount(db, 101L, 5101L) == 0,
            "no-protector 0xD73C must clear stale pending_reidentify_options");
        req(queryStats(db, 5101L).contains("NormalOpt=12.0"),
            "no-protector 0xD73C immediately applies normal pool option");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [4/4]: 有保护石 0xD73C 写入待定支持取消/确认，无保护石清理残留待定");
  }

  private static Database openAndSeedDb(Path dbPath) throws Exception {
    var props = new Properties();
    props.setProperty("solo.balance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    org.jfzr.data.EquipmentMigration.apply(db);
    seedDb(db);
    return db;
  }

  private static void seedDb(Database db) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      if (!TradeModels.columnExists(conn, "character_inventory", "expire_time")) {
        st.execute("ALTER TABLE character_inventory ADD COLUMN expire_time TEXT DEFAULT ''");
      }
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'l134_tester','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
              + "VALUES(101,10,0,'L134Hero',1,65,50000)");
      st.execute("DROP TABLE IF EXISTS ItemInfo");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
              + "EquipInfo_EquipPart TEXT, EquipInfo_EquipCategory TEXT DEFAULT '', ItemLevel TEXT, "
              + "EquipInfo_MaxDurability REAL, EquipInfo_Identified TEXT, EquipInfo_Status_key TEXT, "
              + "EquipInfo_Status_value TEXT, EquipInfo_SpecificIdentifyTableId TEXT, "
              + "UsableInfo_UseEffect TEXT, UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT, "
              + "UsableInfo_TargetLimitGrade TEXT, UsableInfo_TargetLimitItemLevel TEXT, "
              + "UsableInfo_LimitLevel TEXT, Grade TEXT, MaxStackCount INTEGER DEFAULT 1, "
              + "MaxPossessionLimit INTEGER DEFAULT 0, src_file TEXT DEFAULT '', "
              + "EquipInfo_BaseStatusId TEXT DEFAULT '')");
      st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER, attack_power REAL)");
      st.execute(
          "INSERT INTO ItemInfo VALUES"
              + "(101,'Weapon_60','EQUIPMENT_TAB','MAIN_WEAPON','','60',100.0,'true',NULL,NULL,'','','','','','','','RARE',1,0,'',''),"
              + "(102,'Weapon_40','EQUIPMENT_TAB','MAIN_WEAPON','','40',100.0,'true',NULL,NULL,'','','','','','','','RARE',1,0,'',''),"
              + "(201,'Cat_Normal_All','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL','TargetItemType','ALL','(0,0)','(0,0)','(0,0)','RARE',99,0,'',''),"
              + "(202,'Cat_Pet_Only','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','PET','(0,0)','(0,0)','(0,0)','RARE',99,0,'',''),"
              + "(203,'Cat_Good_Range50_70','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','WEAPON','(1,5)','(50,70)','(60,75)','RARE',99,0,'',''),"
              + "(204,'Protector_01','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_PROTECT','','','(0,0)','(0,0)','(0,0)','RARE',99,0,'',''),"
              + "(205,'LockStone_01','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_LOCK','','','(0,0)','(0,0)','(0,0)','RARE',99,0,'','')");
      st.execute(
          "INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_serial_hi,item_row_id,"
              + "item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time) VALUES"
              + "(5101,101,0,95101,1,101,'Weapon_60',0,0,1,0,0,'RARE',100.0,'p3:SDB-identify',NULL),"
              + "(5102,101,1,95102,1,102,'Weapon_40',0,1,1,0,0,'RARE',100.0,'p3:SDB-identify',NULL),"
              + "(5201,101,0,95201,1,201,'Cat_Normal_All',1,0,5,0,0,'RARE',0,'','2099-01-01 00:00:00'),"
              + "(5202,101,1,95202,1,202,'Cat_Pet_Only',1,1,3,0,0,'RARE',0,'','2099-01-01 00:00:00'),"
              + "(5203,101,2,95203,1,203,'Cat_Good_Range50_70',1,2,3,0,0,'RARE',0,'','2099-01-01 00:00:00'),"
              + "(5204,101,3,95204,1,204,'Protector_01',1,3,3,0,0,'RARE',0,'','2099-01-01 00:00:00'),"
              + "(5205,101,4,95205,1,205,'LockStone_01',1,4,3,0,0,'RARE',0,'','2099-01-01 00:00:00')");
      st.execute(
          "INSERT INTO equipment_instance_status VALUES"
              + "(5101,'STATUS','AttackPower',123.5,'p3:SDB-identify'),"
              + "(5101,'STATUS','CriticalRating',45.0,'p3:SDB-identify'),"
              + "(5102,'STATUS','AttackPower',50.0,'p3:SDB-identify')");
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
            + "<AccessoryDurabilityDecreasePerHit value=\"0.1\"/></item></root>");
    Files.writeString(
        dbDir.resolve("IdentifyOptionList.xml"),
        "<root><item><item value=\"/Database/IdentifyPools.xml\"/></item></root>");
    Files.writeString(
        dbDir.resolve("IdentifyPools.xml"),
        "<root><item><item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"RARE\"/><EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"NormalOpt\"/><ValueRange value=\"(12, 12)\"/><Probability value=\"1.0\"/></item></Statuses></item></OptionDetails>"
            + "<GoodOptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(2, 2)\"/>"
            + "<Statuses>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"GoodOpt\"/><ValueRange value=\"(88, 88)\"/><Probability value=\"1.0\"/></item>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"AttackPower\"/><ValueRange value=\"(66, 66)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses></item></GoodOptionDetails></item></item></root>");
    Files.writeString(
        itemDir.resolve("IdentifyUnsealCostInfo.xml"),
        "<root><item><IdentifyCost><item><CostType value=\"IDENTIFY\"/><Grade value=\"RARE\"/>"
            + "<LevelRange value=\"(1, 100)\"/><Gold value=\"100\"/><Materials/></item></IdentifyCost></item></root>");
    Files.writeString(luaDir.resolve("PriceTable.lua"), "PriceTable = {}\n");
    Files.writeString(luaDir.resolve("GetPrice.lua"), "function GetSellPrice(l,g) return 100 end\n");
    Files.writeString(luaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l,g) return 10 end\n");
    Files.writeString(luaDir.resolve("GetDisassembleOutputId.lua"), "function GetDisassembleOutputId(l,g) return 'Mat' end\n");
    return res;
  }

  private static GameContext newContext(Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(ServerConfig.load(), db);
  }

  private static Session loginSession(GameContext ctx, EmbeddedChannel channel) {
    var session = new Session("l134-sec", channel, Stage.GAME);
    session.account("l134_tester");
    session.accountId(10L);
    session.selectCharacter(ctx.characters().findById(101));
    session.playerSerial(101);
    session.villageEntry(true);
    session.combatPlayerHp(1000);
    return session;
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
            .fieldTag("ChangeOptions")
            .u16(Phase8EconomyCodec.MAP_TAG)
            .u32(changeOptions.size());
    for (var entry : changeOptions) {
      pw.u32(entry.getKey()).bytes(RoleListBuilder.wstr(entry.getValue()));
    }
    return pw.toByteArray();
  }

  private static Packet nativePacket(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc =
        crcStep(
            crcStep(
                crcStep(crcStep(crcStep(crcStep(0, total), total >>> 8), stream), stream >>> 8),
                opcode),
            opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static int[] buildCrcTable() {
    int[] table = new int[256];
    for (int i = 0; i < 256; i++) {
      int v = i << 8;
      for (int b = 0; b < 8; b++) {
        v = ((v << 1) ^ ((v & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = v;
    }
    return table;
  }

  private static int crcStep(int v, int b) {
    return ((v << 8) & 0xFFFF) ^ CRC_TABLE[(v >>> 8) ^ (b & 0xFF)];
  }

  private static List<Packet> dispatchAndDrain(
      GameContext ctx, Session session, EmbeddedChannel channel, Packet uplink) {
    req(EconomyPacketRouter.tryHandle(ctx, session, uplink),
        "EconomyPacketRouter must handle 0x" + Integer.toHexString(uplink.opcode()));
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

  private static int findReidentifyResult(List<Packet> packets) {
    for (Packet p : packets) {
      if (p.opcode() == 0x3234 || p.opcode() == 0xE45E) {
        return (int) new PacketReader(p.body()).u32();
      }
    }
    return -1;
  }

  private static long stackCount(Database db, long id) throws Exception {
    return queryLong(
        db, "SELECT COALESCE((SELECT stack_count FROM character_inventory WHERE id=" + id + "), 0)");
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
            + charId + " AND instance_id=" + instanceId);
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

  @FunctionalInterface
  private interface ThrowingRun {
    void run() throws Exception;
  }

  private static void expectReject(ThrowingRun action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (Exception other) {
      throw new AssertionError("Expected IllegalArgumentException for " + label, other);
    }
    throw new AssertionError("Expected rejection for " + label);
  }

  private static void req(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }
}
