// 【模块职责】回归验证纹章满包同秒合成邮件唯一键与卡牌升星/分解实时 0x221A 面板回推。
// 【上下游】经 Phase9GameplayRouter.handle 驱动 Phase9WireEquipmentCollections 与 Phase9WireCardCollection。
// 【线程模型与不变量】单线程临时 SQLite 隔离执行；绝不修改真实存档，提交后验证材料消耗、邮件送达与 0x221A 回推。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整纹章邮件键或 STATUS_SYNC_OPCODES 后必须重新运行本回归。
package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.protocol.StatusBundleCodec;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.InventoryTabIndex;
import org.jfzr.util.SlotKey;

public final class Phase9CrestMailAndCardSyncRegression {
  private static final int[] CRC16_TABLE = buildCrc16Table();
  private static int assertions;

  public static void main(String[] args) throws Exception {
    Path tmp = Files.createTempDirectory("p9-crest-mail-card-sync-");
    try {
      runSuite(tmp);
      System.out.println("PASS Phase9CrestMailAndCardSyncRegression assertions=" + assertions);
    } finally {
      deleteRecursively(tmp);
    }
  }

  private static void runSuite(Path root) throws Exception {
    writeFixtures(root);
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    ServerConfig cfg = buildConfig(root, solo);
    try (Database db = new Database(cfg.databasePath(), solo)) {
      seedDatabase(db);
      var ctor =
          GameContext.class.getDeclaredConstructor(
              ServerConfig.class, Database.class, WaveSpawner.View.class);
      ctor.setAccessible(true);
      try (GameContext ctx =
          ctor.newInstance(cfg, db, WaveSpawner.prepareResourceRoot(root.toString()))) {
        Session session = onlineSession(ctx);
        verifySameSecondFullBagCrestMail(db, ctx, session);
        verifyCardLevelUpAndDisassembleStatusSync(db, ctx, session);
      }
    }
  }

  private static void verifySameSecondFullBagCrestMail(
      Database db, GameContext ctx, Session session) throws Exception {
    Clock fixedClock = Clock.fixed(Instant.ofEpochSecond(1_700_000_000L), ZoneOffset.UTC);
    List<Packet> firstOut =
        sendOnline(ctx, session, fixedClock, 0xB7E4, "MATERIAL_TAB", 0, "MATERIAL_TAB", 1);
    List<Packet> secondOut =
        sendOnline(ctx, session, fixedClock, 0xB7E4, "MATERIAL_TAB", 0, "MATERIAL_TAB", 1);

    check(firstStatus(firstOut, 0x2F0B) == 0, "首次满包 0xB7E4 合成返回 status=0");
    check(firstStatus(secondOut, 0x2F0B) == 0, "同秒二次满包 0xB7E4 合成返回 status=0");
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND"
                    + " slot_index=0")
            == 3,
        "普通纹章成长材料应消耗 2（剩余 3）");
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND"
                    + " slot_index=1")
            == 3,
        "高级纹章成长材料应消耗 2（剩余 3）");
    check(
        scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=1") == 2,
        "满包同秒连续合成应送达 2 封系统邮件");
    check(
        scalar(
                db,
                "SELECT count(DISTINCT source_key) FROM p4_mail_delivery WHERE owner=1 AND"
                    + " source_key LIKE 'crest_make:1:1700000000:CrestMaker_AAA_Bind:%'")
            == 2,
        "2 封纹章兜底邮件应具有不同单调序号 source_key");

    List<Packet> invalidTabOut =
        sendOnline(ctx, session, fixedClock, 0xB7E4, "INVALID_TAB", 0, "MATERIAL_TAB", 1);
    check(firstStatus(invalidTabOut, 0x2F0B) == 1, "非法页签 0xB7E4 返回 status=1");
    check(
        scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=1") == 2,
        "非法页签 0xB7E4 不得新增邮件");
  }

  private static void verifyCardLevelUpAndDisassembleStatusSync(
      Database db, GameContext ctx, Session session) throws Exception {
    org.jfzr.protocol.ActorEquipmentStatusSync.publish(ctx, session);
    List<Packet> baseline = drainFrames(session);
    check(countStatusBundles(baseline) == 1, "基线面板发布 0x221A");

    long revBeforeLevelUp = revision(db, 1L);
    session.actorStatusPublishedRevision(null);
    List<Packet> levelUpOut = sendOnline(ctx, session, Clock.systemUTC(), 0x544F, "Card_A", 1);
    check(firstStatus(levelUpOut, 0xEFE9) == 0, "0x544F 卡牌升星成功返回 status=0");
    check(revision(db, 1L) > revBeforeLevelUp, "0x544F 刷新卡组汇总并递增 p3_status_revision");
    check(countStatusBundles(levelUpOut) == 1, "0x544F 响应帧列表包含 0x221A 面板同步包");

    long revBeforeDisassemble = revision(db, 1L);
    session.actorStatusPublishedRevision(null);
    List<Packet> disassembleOut = sendOnline(ctx, session, Clock.systemUTC(), 0x9510, "Card_A", 1);
    check(firstStatus(disassembleOut, 0x7D12) == 0, "0x9510 分解卡牌成功返回 status=0");
    check(revision(db, 1L) > revBeforeDisassemble, "0x9510 刷新卡组汇总并递增 p3_status_revision");
    check(countStatusBundles(disassembleOut) == 1, "0x9510 响应帧列表包含 0x221A 面板同步包");

    session.actorStatusPublishedRevision(null);
    List<Packet> badLevelUpOut = sendOnline(ctx, session, Clock.systemUTC(), 0x544F, "Card_A", 99);
    check(firstStatus(badLevelUpOut, 0xEFE9) == 1, "0x544F 失败返回 status=1");
    check(countStatusBundles(badLevelUpOut) == 0, "0x544F 失败不误推 0x221A");
    check(session.actorStatusPublishedRevision() == null, "0x544F 失败未调用 publish");

    session.actorStatusPublishedRevision(null);
    List<Packet> badDisassembleOut =
        sendOnline(ctx, session, Clock.systemUTC(), 0x9510, "Card_A", 99);
    check(firstStatus(badDisassembleOut, 0x7D12) == 1, "0x9510 失败返回 status=1");
    check(countStatusBundles(badDisassembleOut) == 0, "0x9510 失败不误推 0x221A");
    check(session.actorStatusPublishedRevision() == null, "0x9510 失败未调用 publish");
  }

  private static ServerConfig buildConfig(Path root, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1",
        39138,
        39136,
        39135,
        root.resolve("crest-card-sync.db").toString(),
        root.toString(),
        ServerConfig.FrameMode.FRAMED,
        4096,
        "TestWorld",
        "OK",
        "127.0.0.1",
        "INFO",
        false,
        0,
        false,
        false,
        "",
        false,
        6,
        8,
        30,
        15,
        false,
        "",
        solo);
  }

  private static void writeFixtures(Path root) throws Exception {
    Path formula = Files.createDirectories(root.resolve("Common/Script/Formula"));
    Files.writeString(
        formula.resolve("PlayerStatus.lua"),
        "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Basis = 100;\n"
            + "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Increment = 10;\n"
            + "PlayerStatus[\"WARRIOR\"][\"AttackPower\"].Basis = 100;\n"
            + "PlayerStatus[\"WARRIOR\"][\"AttackPower\"].Increment = 0;\n");
    Files.writeString(
        formula.resolve("UpdateStatus.lua"),
        "local hasFloatStatusList = { \"AttackPower\" }\n"
            + "function CommonStatusInit(actor)\n"
            + "actor:SetFloat(\"AttackPower\", 100);\n"
            + "end\n"
            + "function CalculatePlayerStatus(actor)\n"
            + "actor:SetFloat(\"AttackPower\", 100);\n"
            + "end\n");
    Files.createDirectories(root.resolve("Common/Database"));
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    for (String sql : baseSchemaStatements()) {
      execSql(db, sql);
    }
    Phase9Endgame.install(db);
    try (Connection conn = db.open()) {
      CardDeckSupport.ensureSchema(conn);
    }
    for (String sql : seedDataStatements()) {
      execSql(db, sql);
    }
  }

  private static List<String> baseSchemaStatements() {
    return List.of(
        "CREATE TABLE IF NOT EXISTS p3_status_revision(character_id INTEGER PRIMARY KEY,"
            + "revision INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS p4_account_collection(account_id INTEGER NOT NULL,"
            + "category TEXT NOT NULL,collection_id TEXT NOT NULL,"
            + "PRIMARY KEY(account_id,category,collection_id))",
        "CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY,"
            + "character_id INTEGER,title_id TEXT,expire_time TEXT)",
        "CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY,"
            + "definition_xml TEXT)",
        "CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL,"
            + "slot INTEGER NOT NULL,oid INTEGER NOT NULL,PRIMARY KEY(character_id,slot))",
        "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,ClassType INTEGER,"
            + "Id TEXT,BaseStatusId TEXT)",
        "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY,Key TEXT,"
            + "StatusType TEXT,Range TEXT)",
        "CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY,"
            + "paid_expand_level INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(src_file TEXT,ExpandLevel INTEGER,"
            + "SlotSize INTEGER,CashInventoryNumber INTEGER)",
        "CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER PRIMARY KEY,code TEXT,"
            + "scope TEXT)",
        "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT NOT NULL,"
            + "Grade TEXT,InventoryTab TEXT,MaxStackCount TEXT,MaxPossessionLimit INTEGER DEFAULT 0,"
            + "EquipInfo_MaxDurability REAL DEFAULT 100,UsableInfo_UseEffect TEXT,"
            + "UsableInfo_Params_key TEXT,UsableInfo_Params_value TEXT)",
        "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL DEFAULT 0,"
            + "slot_index INTEGER NOT NULL DEFAULT 0,item_serial INTEGER NOT NULL DEFAULT 0,"
            + "item_serial_hi INTEGER NOT NULL DEFAULT 0,item_id TEXT NOT NULL,"
            + "item_row_id INTEGER NOT NULL DEFAULT 0,grade TEXT DEFAULT '',"
            + "durability REAL DEFAULT 100,stack_count INTEGER NOT NULL DEFAULT 1,"
            + "equipped INTEGER NOT NULL DEFAULT 0,tab INTEGER NOT NULL DEFAULT 0,"
            + "enhance_level INTEGER NOT NULL DEFAULT 0,expire_time TEXT DEFAULT '',"
            + "option_choice TEXT)",
        "CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER,slot TEXT,"
            + "equip_id INTEGER,instance_id INTEGER)",
        "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER,"
            + "status_key TEXT,value INTEGER)",
        "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER,membership_expire TEXT,"
            + "vip_point INTEGER)",
        "CREATE TABLE IF NOT EXISTS vip_effect_status(status_key TEXT,status_value REAL,"
            + "vip_step TEXT,step_level INTEGER)",
        "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER,min_point INTEGER,tier TEXT,"
            + "sub INTEGER)",
        "CREATE TABLE IF NOT EXISTS account_login_card(account_id INTEGER,card_id TEXT,"
            + "count INTEGER,level INTEGER DEFAULT 0,win_count INTEGER DEFAULT 0,"
            + "draw_count INTEGER DEFAULT 0,lose_count INTEGER DEFAULT 0,"
            + "PRIMARY KEY(account_id,card_id))",
        "CREATE TABLE IF NOT EXISTS RandomCardInfo(Id TEXT,Grade TEXT)",
        "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY,value REAL)",
        "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INT PRIMARY KEY,"
            + "required_rating REAL)");
  }

  private static List<String> seedDataStatements() {
    int consumeTab = InventoryTabIndex.of("CONSUME_TAB");
    int materialTab = InventoryTabIndex.of("MATERIAL_TAB");
    return List.of(
        "INSERT OR REPLACE INTO stage_combat_power_setting VALUES"
            + "('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),"
            + "('primary_step_bonus',0.03),('attack_factor',1.0),('critical_BaseProbability',1.0),"
            + "('critical_DeltaPerValueDiff',1.0),('critical_Min',0.0),('critical_Max',6.0)",
        "INSERT OR REPLACE INTO stage_combat_power_critical_requirement VALUES(60,1800.0)",
        "INSERT INTO ClassInfo VALUES(1,1,'WARRIOR','')",
        "INSERT INTO DefaultStatusData VALUES(1,'AttackPower','Float',''),(2,'MaxHp','Int64','')",
        "INSERT INTO account(id,login,password_hash) VALUES(1,'crest_card_user','x')",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold)"
            + " VALUES(1,1,0,'CrestHero',1,60,0,500000)",
        "INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1,2,0)",
        "INSERT INTO inventory_tab_map VALUES(1,'CONSUME_TAB','ROLE'),(3,'MATERIAL_TAB','SHARED')",
        "INSERT INTO ItemInfo VALUES"
            + "(101,'CrestMaker_AAA_Bind','HIGH','CONSUME_TAB','10',0,100,"
            + "'REGISTER_CREST','CrestId','Crest_Alpha'),"
            + "(201,'Material_Crest_NormalGrowth_N','NORMAL','MATERIAL_TAB','999',0,100,'','',''),"
            + "(202,'Material_Crest_AdvancedGrowth_N','NORMAL','MATERIAL_TAB','999',0,100,"
            + "'','',''),"
            + "(301,'Consume_Filler_Potion','NORMAL','CONSUME_TAB','99',0,100,'','','')",
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,"
            + "item_row_id,grade,stack_count,equipped,tab) VALUES"
            + "(1," + SlotKey.of(0) + ",0,1001,'Consume_Filler_Potion',301,'NORMAL',1,0,"
            + consumeTab + "),"
            + "(1," + SlotKey.of(1) + ",1,1002,'Consume_Filler_Potion',301,'NORMAL',1,0,"
            + consumeTab + "),"
            + "(1," + SlotKey.of(0) + ",0,2001,'Material_Crest_NormalGrowth_N',201,'NORMAL',5,0,"
            + materialTab + "),"
            + "(1," + SlotKey.of(1) + ",1,2002,'Material_Crest_AdvancedGrowth_N',202,'NORMAL',5,0,"
            + materialTab + ")",
        "INSERT INTO RandomCardInfo VALUES('Card_A','LOW')",
        "INSERT INTO account_login_card(account_id,card_id,count,level) VALUES(1,'Card_A',5,0)",
        "INSERT INTO p9_card_deck_slot(account_id,slot_index,card_id,updated_at)"
            + " VALUES(1,0,'Card_A',0)");
  }

  private static Session onlineSession(GameContext ctx) {
    Session session = new Session("crest-card-1", new EmbeddedChannel(), Stage.GAME);
    session.account("crest_card_user");
    session.characterId(1);
    session.playerSerial(1001);
    session.villageEntry(true);
    session.equipmentSnapshot(new EquipmentSnapshot(1L, List.of(), "equip-0", Map.of()));
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static List<Packet> sendOnline(
      GameContext ctx, Session session, Clock clock, int opcode, Object... fields) {
    var shape =
        Phase9Wire.shapes().stream().filter(s -> s.opcode() == opcode).findFirst().orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    Packet packet = wrapNativePacket(opcode, payload);
    boolean handled = Phase9GameplayRouter.handle(ctx, session, packet, null, clock);
    check(handled, "Phase9GameplayRouter.handle 受理 0x" + Integer.toHexString(opcode));
    return drainFrames(session);
  }

  private static List<Packet> drainFrames(Session session) {
    var channel = (EmbeddedChannel) session.channel();
    channel.runPendingTasks();
    List<Packet> packets = new ArrayList<>();
    for (Object out = channel.readOutbound(); out != null; out = channel.readOutbound()) {
      ByteBuf buf = (ByteBuf) out;
      try {
        byte[] frame = new byte[buf.readableBytes()];
        buf.readBytes(frame);
        int opcode = (frame[4] & 255) | ((frame[5] & 255) << 8);
        packets.add(new Packet(opcode, Arrays.copyOfRange(frame, 6, frame.length)));
      } finally {
        buf.release();
      }
    }
    return packets;
  }

  private static Packet wrapNativePacket(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc =
        crcStep(
            crcStep(
                crcStep(
                    crcStep(crcStep(crcStep(0, total), total >>> 8), stream), stream >>> 8),
                opcode),
            opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static int crcStep(int value, int input) {
    return ((value << 8) & 0xFFFF) ^ CRC16_TABLE[(value >>> 8) ^ (input & 0xFF)];
  }

  private static int[] buildCrc16Table() {
    int[] table = new int[256];
    for (int i = 0; i < table.length; i++) {
      int value = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        int poly = (value & 0x8000) != 0 ? 0x8005 : 0;
        value = ((value << 1) ^ poly) & 0xFFFF;
      }
      table[i] = value;
    }
    return table;
  }

  private static int countStatusBundles(List<Packet> packets) {
    return (int) packets.stream().filter(p -> p.opcode() == StatusBundleCodec.OPCODE).count();
  }

  private static int firstStatus(List<Packet> packets, int replyOpcode) {
    Packet reply =
        packets.stream().filter(p -> p.opcode() == replyOpcode).findFirst().orElseThrow();
    return ByteBuffer.wrap(reply.body(), 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
  }

  private static long revision(Database db, long characterId) throws Exception {
    return scalar(
        db,
        "SELECT coalesce((SELECT revision FROM p3_status_revision WHERE character_id="
            + characterId
            + "),0)");
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "scalar row exists: " + sql);
      return rs.getLong(1);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    }
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }
}
