// 【职责】固化 L065 Probe 6 三项修饰符重鉴定绕过复现场景与 L065_ReidentifyModifierGuard 守卫单测矩阵。
// 【上下游】调用 L065_ReidentifyModifierGuard 与 EconomyPacketRouter 0xD73C/0xDAFF/0x9F4C/0x328C，校验 SQLite 与回包结果。
// 【线程/不变量】独立临时目录与临时 SQLite 库，不改真实存档与存量生产代码，退出前清理资源与系统属性。
// 【验证入口】编译 server-source 后直接运行 java -cp ... org.jfzr.redteam.fuzz.JewelImprintCraftFuzzTest。
package org.jfzr.redteam.fuzz;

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
import org.jfzr.data.EquipmentMigration;
import org.jfzr.economy.EconomyPacketRouter;
import org.jfzr.economy.TradeModels;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.redteam.guards.L065_ReidentifyModifierGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class JewelImprintCraftFuzzTest_PR1161 {
  private static final int[] CRC_TABLE = crcTable();

  public static void main(String[] args) throws Exception {
    verifyGuardPoolModeMatrix();
    verifyGuardTargetItemTypeMatrix();
    verifyGuardProtectorCancelMatrix();
    runProbe6LiveRangeSuite();
    System.out.println("ALL L065 JEWEL IMPRINT CRAFT FUZZ & GUARD CHECKS PASSED (7/7)!");
  }

  private static void verifyGuardPoolModeMatrix() {
    req(L065_ReidentifyModifierGuard.resolveGoodPool("REIDENTIFY_ALL_GOOD"), "ALL_GOOD -> true");
    req(L065_ReidentifyModifierGuard.resolveGoodPool("REIDENTIFY_ALL_IN_ONE"), "ALL_IN_ONE -> true");
    req(L065_ReidentifyModifierGuard.resolveGoodPool("  reidentify_good  "), "GOOD -> true");
    req(!L065_ReidentifyModifierGuard.resolveGoodPool("REIDENTIFY_ALL"), "ALL -> false");
    req(!L065_ReidentifyModifierGuard.resolveGoodPool("reidentify"), "REIDENTIFY -> false");
    expectIllegalArg(() -> L065_ReidentifyModifierGuard.resolveGoodPool(null), "null useEffect");
    expectIllegalArg(() -> L065_ReidentifyModifierGuard.resolveGoodPool(""), "blank useEffect");
    expectIllegalArg(() -> L065_ReidentifyModifierGuard.resolveGoodPool("REIDENTIFY_PROTECT"), "protector");
    expectIllegalArg(() -> L065_ReidentifyModifierGuard.resolveGoodPool("UNKNOWN_EFFECT"), "unknown");
    System.out.println("PASS [1/7]: L065_ReidentifyModifierGuard.resolveGoodPool matrix");
  }

  private static void verifyGuardTargetItemTypeMatrix() {
    expectIllegalArg(() -> L065_ReidentifyModifierGuard.assertTargetItemTypeMatches("TargetItemType", "PET", "MAIN_WEAPON", ""), "PET on MAIN_WEAPON");
    expectIllegalArg(() -> L065_ReidentifyModifierGuard.assertTargetItemTypeMatches("TargetItemType", "ARMOR", "MAIN_WEAPON", ""), "ARMOR on MAIN_WEAPON");
    expectIllegalArg(() -> L065_ReidentifyModifierGuard.assertTargetItemTypeMatches("TargetItemType", "WEAPON", "HEAD", ""), "WEAPON on HEAD");
    expectIllegalArg(() -> L065_ReidentifyModifierGuard.assertTargetItemTypeMatches("TargetItemType", "ACCESSORY", "MAIN_WEAPON", ""), "ACCESSORY on MAIN_WEAPON");
    expectIllegalArg(() -> L065_ReidentifyModifierGuard.assertTargetItemTypeMatches("TargetItemType", "AVATAR", "MAIN_WEAPON", ""), "AVATAR on MAIN_WEAPON");
    expectIllegalArg(() -> L065_ReidentifyModifierGuard.assertTargetItemTypeMatches("TargetItemType", "", "MAIN_WEAPON", ""), "empty paramValues");
    expectIllegalArg(() -> L065_ReidentifyModifierGuard.assertTargetItemTypeMatches("Other|TargetItemType", "1", "MAIN_WEAPON", ""), "pipe mismatch");
    verifyValidTargetItemTypes();
    System.out.println("PASS [2/7]: L065_ReidentifyModifierGuard.assertTargetItemTypeMatches matrix");
  }

  private static void verifyValidTargetItemTypes() {
    L065_ReidentifyModifierGuard.assertTargetItemTypeMatches("TargetItemType", "ALL", "MAIN_WEAPON", "");
    L065_ReidentifyModifierGuard.assertTargetItemTypeMatches("TargetItemType", "WEAPON", "MAIN_WEAPON", "");
    L065_ReidentifyModifierGuard.assertTargetItemTypeMatches("TargetItemType", "WEAPON", "SUB_WEAPON", "");
    L065_ReidentifyModifierGuard.assertTargetItemTypeMatches("TargetItemType", "ARMOR", "HEAD", "");
    L065_ReidentifyModifierGuard.assertTargetItemTypeMatches("TargetItemType", "ACCESSORY", "RING", "");
    L065_ReidentifyModifierGuard.assertTargetItemTypeMatches("TargetItemType", "AVATAR", "AVATAR_HEAD", "");
    L065_ReidentifyModifierGuard.assertTargetItemTypeMatches("TargetItemType", "AVATAR", "WING", "");
    L065_ReidentifyModifierGuard.assertTargetItemTypeMatches("TargetItemType", "PET", "PET", "");
    L065_ReidentifyModifierGuard.assertTargetItemTypeMatches("TargetItemType", "PET", "SUB_WEAPON", "PET");
    L065_ReidentifyModifierGuard.assertTargetItemTypeMatches("Extra|TargetItemType", "0|ARMOR,WEAPON", "MAIN_WEAPON", "");
    L065_ReidentifyModifierGuard.assertTargetItemTypeMatches("", "", "MAIN_WEAPON", "");
    L065_ReidentifyModifierGuard.assertTargetItemTypeMatches(null, null, "MAIN_WEAPON", "");
    L065_ReidentifyModifierGuard.assertTargetItemTypeMatches("OtherParam", "100", "MAIN_WEAPON", "");
  }

  private static void verifyGuardProtectorCancelMatrix() {
    expectIllegalArg(() -> L065_ReidentifyModifierGuard.assertCancelPermitted(null), "null protector");
    expectIllegalArg(() -> L065_ReidentifyModifierGuard.assertCancelPermitted(""), "empty protector");
    expectIllegalArg(() -> L065_ReidentifyModifierGuard.assertCancelPermitted("   "), "blank protector");
    expectIllegalArg(() -> L065_ReidentifyModifierGuard.assertConfirmActionPermitted(false, ""), "confirm=false no protector");
    L065_ReidentifyModifierGuard.assertCancelPermitted("Reidentify_Protect_01");
    L065_ReidentifyModifierGuard.assertConfirmActionPermitted(false, "Reidentify_Protect_01");
    L065_ReidentifyModifierGuard.assertConfirmActionPermitted(true, "");
    L065_ReidentifyModifierGuard.assertConfirmActionPermitted(true, null);
    System.out.println("PASS [3/7]: L065_ReidentifyModifierGuard.assertCancelPermitted matrix");
  }

  private static void runProbe6LiveRangeSuite() throws Exception {
    Path tmpDir = Files.createTempDirectory("l065-probe6-range-");
    Path dbPath = tmpDir.resolve("probe6.db");
    Path resDir = seedResources(tmpDir.resolve("res"));
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    System.setProperty("jfzr.resourceRoot", resDir.toString());
    try {
      try (Database db = openDb(dbPath)) {
        db.applySchema();
        EquipmentMigration.apply(db);
        seedDb(db);
      }
      verifyProbe6aNormalCatalystPoolBoundary(dbPath);
      verifyProbe6bPetCatalystOnWeaponBoundary(dbPath);
      verifyProbe6cNoProtectorCancelBoundary(dbPath);
      verifyProbe6dLegitimateGoodCatalystAndProtectorFlow(dbPath);
    } finally {
      if (prevRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevRoot);
      }
    }
  }

  private static void verifyProbe6aNormalCatalystPoolBoundary(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath); GameContext ctx = newContext(db)) {
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        var normalReplies = dispatchAndDrain(ctx, session, channel,
            nativePacket(0xDAFF, buildReidentifyPayload("Reidentify_All_Normal_01", "", 0L, 0, "", List.of())));
        req(findReidentifyResult(normalReplies) == 0, "0xDAFF normal path must succeed");
        req(queryStats(db, 6101L).contains("NormalStat=10.0;"), "0xDAFF normal REIDENTIFY_ALL must roll OptionDetails");

        var exploitReplies = dispatchAndDrain(ctx, session, channel,
            nativePacket(0xD73C, buildReidentifyPayload("Reidentify_All_Normal_01", "", 0L, 0, "", List.of())));
        req(findReidentifyResult(exploitReplies) == 0, "unwired 0xD73C baseline reproduces staging");
        String candidateJson = queryPendingJson(db, 101L, 6101L);
        req(candidateJson.contains("\"GoodHighStat\":999.0"), "Probe 6a reproduces REIDENTIFY_ALL hitting GoodOptionDetails");
        req(!L065_ReidentifyModifierGuard.resolveGoodPool("REIDENTIFY_ALL"), "guard resolves REIDENTIFY_ALL to goodPool=false");
        dispatchAndDrain(ctx, session, channel, nativePacket(0x9F4C, new byte[] {0}));
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [4/7]: Probe 6a normal REIDENTIFY_ALL pool boundary & guard interception");
  }

  private static void verifyProbe6bPetCatalystOnWeaponBoundary(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath); GameContext ctx = newContext(db)) {
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        var normalReject = dispatchAndDrain(ctx, session, channel,
            nativePacket(0xDAFF, buildReidentifyPayload("Reidentify_Pet_Catalyst_01", "", 0L, 0, "", List.of())));
        req(findReidentifyResult(normalReject) == 1, "0xDAFF normal path must reject TargetItemType=PET on MAIN_WEAPON");
        req(stackCount(db, 6103L) == 5, "rejected normal path must not consume PET catalyst");

        var exploitReplies = dispatchAndDrain(ctx, session, channel,
            nativePacket(0xD73C, buildReidentifyPayload("Reidentify_Pet_Catalyst_01", "", 0L, 0, "", List.of())));
        req(findReidentifyResult(exploitReplies) == 0, "Probe 6b reproduces unwired 0xD73C accepting PET catalyst");
        expectIllegalArg(
            () -> L065_ReidentifyModifierGuard.assertTargetItemTypeMatches("TargetItemType", "PET", "MAIN_WEAPON", ""),
            "guard must reject PET catalyst on MAIN_WEAPON");
        dispatchAndDrain(ctx, session, channel, nativePacket(0x9F4C, new byte[] {0}));
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [5/7]: Probe 6b TargetItemType=PET on MAIN_WEAPON & guard rejection");
  }

  private static void verifyProbe6cNoProtectorCancelBoundary(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath); GameContext ctx = newContext(db)) {
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        String beforeStats = queryStats(db, 6101L);
        var stagedReplies = dispatchAndDrain(ctx, session, channel,
            nativePacket(0xD73C, buildReidentifyPayload("Reidentify_AllGood_01", "", 0L, 0, "", List.of())));
        req(findReidentifyResult(stagedReplies) == 0, "0xD73C without protector stages candidate");
        String pendingProtector = queryString(
            db, "SELECT protector_item_id FROM pending_reidentify_options WHERE character_id=101 AND instance_id=6101");
        req(pendingProtector.isEmpty(), "staged pending row records empty protector_item_id");
        expectIllegalArg(
            () -> L065_ReidentifyModifierGuard.assertCancelPermitted(pendingProtector),
            "guard must reject confirm=false when protector_item_id is empty");
        L065_ReidentifyModifierGuard.assertConfirmActionPermitted(true, pendingProtector);

        dispatchAndDrain(ctx, session, channel, nativePacket(0x9F4C, new byte[] {0}));
        req(beforeStats.equals(queryStats(db, 6101L)), "Probe 6c reproduces unwired confirm=false without protector");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [6/7]: Probe 6c no-protector confirm=false boundary & guard rejection");
  }

  private static void verifyProbe6dLegitimateGoodCatalystAndProtectorFlow(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath); GameContext ctx = newContext(db)) {
      var channel = new EmbeddedChannel();
      try {
        Session session = loginSession(ctx, channel);
        req(L065_ReidentifyModifierGuard.resolveGoodPool("REIDENTIFY_ALL_GOOD"), "good catalyst -> true");
        L065_ReidentifyModifierGuard.assertTargetItemTypeMatches("TargetItemType", "ALL", "MAIN_WEAPON", "");
        L065_ReidentifyModifierGuard.assertCancelPermitted("Reidentify_Protect_01");

        String originalStats = queryStats(db, 6101L);
        var stagedCancel = dispatchAndDrain(ctx, session, channel,
            nativePacket(0xDAFF, buildReidentifyPayload(
                "Reidentify_AllGood_01", "Reidentify_Protect_01", 0L, 0, "", List.of(Map.entry(0L, "AttackPower")))));
        req(findReidentifyResult(stagedCancel) == 0, "legitimate protected 0xDAFF must succeed");
        dispatchAndDrain(ctx, session, channel, nativePacket(0x9F4C, new byte[] {0}));
        req(originalStats.equals(queryStats(db, 6101L)), "legitimate protector cancel preserves original stats");

        var stagedConfirm = dispatchAndDrain(ctx, session, channel,
            nativePacket(0xD73C, buildReidentifyPayload("Reidentify_AllGood_01", "Reidentify_Protect_01", 0L, 0, "", List.of())));
        req(findReidentifyResult(stagedConfirm) == 0, "legitimate protected 0xD73C must succeed");
        dispatchAndDrain(ctx, session, channel, nativePacket(0x328C, new byte[] {1}));
        req(queryStats(db, 6101L).contains("GoodHighStat=999.0;"), "legitimate confirm=true persists GoodOptionDetails");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    System.out.println("PASS [7/7]: Legitimate good catalyst + protector reidentify flow 100% pass");
  }

  private static void req(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void expectIllegalArg(Runnable action, String desc) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("FAIL: expected IllegalArgumentException for " + desc);
  }

  private static int[] crcTable() {
    int[] numbers = new int[256];
    for (int i = 0; i < 256; i++) {
      int v = i << 8;
      for (int b = 0; b < 8; b++) {
        v = ((v << 1) ^ ((v & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      numbers[i] = v;
    }
    return numbers;
  }

  private static int crcStep(int v, int b) {
    return ((v << 8) & 0xFFFF) ^ CRC_TABLE[(v >>> 8) ^ (b & 0xFF)];
  }

  private static Packet nativePacket(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = crcStep(crcStep(crcStep(crcStep(crcStep(crcStep(0, total), total >>> 8), stream), stream >>> 8), opcode), opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static byte[] buildReidentifyPayload(
      String itemId, String protectorId, long tab, int slot, String evalId,
      List<Map.Entry<Long, String>> changeOptions) {
    var pw = new PacketWriter()
        .bytes(RoleListBuilder.wstr(itemId)).bytes(RoleListBuilder.wstr(protectorId))
        .u32(tab).u16(slot).bytes(RoleListBuilder.wstr(evalId))
        .fieldTag("ChangeOptions").u16(Phase8EconomyCodec.MAP_TAG).u32(changeOptions.size());
    for (var entry : changeOptions) {
      pw.u32(entry.getKey()).bytes(RoleListBuilder.wstr(entry.getValue()));
    }
    return pw.toByteArray();
  }

  private static Database openDb(Path dbPath) throws Exception {
    var props = new Properties();
    props.setProperty("solo.balance.enabled", "true");
    return new Database(dbPath.toString(), SoloBalance.from(props));
  }

  private static GameContext newContext(Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(ServerConfig.load(), db);
  }

  private static Session loginSession(GameContext ctx, EmbeddedChannel channel) {
    var session = new Session("l065-probe6", channel, Stage.GAME);
    session.account("probe6_tester");
    session.accountId(10L);
    session.selectCharacter(ctx.characters().findById(101));
    session.playerSerial(101);
    session.villageEntry(true);
    session.combatPlayerHp(1000);
    ctx.sessions().claimAccountOwnership(session);
    return session;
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
      if (p.opcode() == 0x3234) {
        return (int) new PacketReader(p.body()).u32();
      }
    }
    return -1;
  }

  private static long stackCount(Database db, long id) throws Exception {
    try (Connection conn = db.open(); var st = conn.createStatement();
        var rs = st.executeQuery("SELECT COALESCE((SELECT stack_count FROM character_inventory WHERE id=" + id + "), 0)")) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static String queryPendingJson(Database db, long charId, long instanceId) throws Exception {
    return queryString(db,
        "SELECT candidate_options_json FROM pending_reidentify_options WHERE character_id=" + charId + " AND instance_id=" + instanceId);
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); var st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  private static String queryStats(Database db, long instanceId) throws Exception {
    var sb = new StringBuilder();
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT status_key, value FROM equipment_instance_status WHERE instance_id=? AND kind='STATUS' AND source='p3:SDB-identify' ORDER BY status_key")) {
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
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      if (!TradeModels.columnExists(conn, "character_inventory", "expire_time")) {
        st.execute("ALTER TABLE character_inventory ADD COLUMN expire_time TEXT DEFAULT ''");
      }
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'probe6_tester','')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES(101,10,0,'ProbeHero',1,60,50000)");
      st.execute("DROP TABLE IF EXISTS ItemInfo");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, EquipInfo_EquipPart TEXT, ItemLevel TEXT,"
              + " EquipInfo_MaxDurability REAL, EquipInfo_Identified TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT,"
              + " EquipInfo_SpecificIdentifyTableId TEXT, UsableInfo_UseEffect TEXT, UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT,"
              + " UsableInfo_TargetLimitGrade TEXT, UsableInfo_TargetLimitItemLevel TEXT, UsableInfo_LimitLevel TEXT, Grade TEXT,"
              + " MaxStackCount INTEGER DEFAULT 1, MaxPossessionLimit INTEGER DEFAULT 0, src_file TEXT DEFAULT '', EquipInfo_BaseStatusId TEXT DEFAULT '')");
      st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER, attack_power REAL)");
      st.execute(
          "INSERT INTO ItemInfo VALUES"
              + "(201,'Weapon_Probe_01','EQUIPMENT_TAB','MAIN_WEAPON','60',100.0,'true',NULL,NULL,'','','','','','','','RARE',1,0,'',''),"
              + "(202,'Reidentify_All_Normal_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL','TargetItemType','ALL','(0,0)','(0,0)','(0,0)','RARE',99,0,'',''),"
              + "(203,'Reidentify_Pet_Catalyst_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','PET','(0,0)','(0,0)','(0,0)','RARE',99,0,'',''),"
              + "(204,'Reidentify_AllGood_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','ALL','(0,0)','(0,0)','(0,0)','RARE',99,0,'',''),"
              + "(205,'Reidentify_Protect_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_PROTECT','','','(0,0)','(0,0)','(0,0)','RARE',99,0,'',''),"
              + "(206,'Reidentify_Lock_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_LOCK','','','(0,0)','(0,0)','(0,0)','RARE',99,0,'','')");
      st.execute(
          "INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice) VALUES"
              + "(6101,101,0,96101,201,'Weapon_Probe_01',0,0,1,0,0,'RARE',100.0,'p3:SDB-identify'),"
              + "(6102,101,0,96102,202,'Reidentify_All_Normal_01',1,0,5,0,0,'RARE',0,''),"
              + "(6103,101,1,96103,203,'Reidentify_Pet_Catalyst_01',1,1,5,0,0,'RARE',0,''),"
              + "(6104,101,2,96104,204,'Reidentify_AllGood_01',1,2,5,0,0,'RARE',0,''),"
              + "(6105,101,3,96105,205,'Reidentify_Protect_01',1,3,5,0,0,'RARE',0,''),"
              + "(6106,101,4,96106,206,'Reidentify_Lock_01',1,4,5,0,0,'RARE',0,'')");
      st.execute(
          "INSERT INTO equipment_instance_status VALUES"
              + "(6101,'STATUS','AttackPower',123.5,'p3:SDB-identify'),"
              + "(6101,'STATUS','CriticalRating',45.0,'p3:SDB-identify')");
    }
  }

  private static Path seedResources(Path res) throws Exception {
    Path dbDir = res.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Path luaDir = res.resolve("Common/Script/Formula");
    Files.createDirectories(itemDir);
    Files.createDirectories(luaDir);
    Files.writeString(dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><RepairFeeRateOfEquipmentPrice value=\"0.1\"/><WeaponDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<ArmorDurabilityDecreasePerHit value=\"0.1\"/><AccessoryDurabilityDecreasePerHit value=\"0.1\"/></item></root>");
    Files.writeString(dbDir.resolve("IdentifyOptionList.xml"),
        "<root><item><item value=\"/Database/IdentifyProbe6.xml\"/></item></root>");
    Files.writeString(dbDir.resolve("IdentifyProbe6.xml"),
        "<root><item><item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"RARE\"/><EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(2, 2)\"/>"
            + "<EventOptionCountRange value=\"(0, 0)\"/><MasteryStatusCountRange value=\"(0, 0)\"/><Statuses>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"AttackPower\"/><ValueRange value=\"(10, 10)\"/><Probability value=\"1.0\"/></item>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"NormalStat\"/><ValueRange value=\"(10, 10)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses></item></OptionDetails>"
            + "<GoodOptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(2, 2)\"/>"
            + "<EventOptionCountRange value=\"(0, 0)\"/><MasteryStatusCountRange value=\"(0, 0)\"/><Statuses>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"AttackPower\"/><ValueRange value=\"(999, 999)\"/><Probability value=\"1.0\"/></item>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"GoodHighStat\"/><ValueRange value=\"(999, 999)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses></item></GoodOptionDetails></item></item></root>");
    Files.writeString(itemDir.resolve("IdentifyUnsealCostInfo.xml"), "<root><item><IdentifyCost/></item></root>");
    Files.writeString(luaDir.resolve("PriceTable.lua"), "PriceTable = {}\n");
    Files.writeString(luaDir.resolve("GetPrice.lua"), "function GetSellPrice(l,g) return 100 end\n");
    Files.writeString(luaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l,g) return 10 end\n");
    Files.writeString(luaDir.resolve("GetDisassembleOutputId.lua"), "function GetDisassembleOutputId(l,g) return 'Mat' end\n");
    return res;
  }
}
