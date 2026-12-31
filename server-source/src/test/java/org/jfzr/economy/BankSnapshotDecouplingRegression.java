// 【模块职责】回归验证 BankService 纯领域写入解耦、InventoryItemBusiness 未绑定异常语义及历史空 grade 安全提交。
// 【上游入口与下游输出】直接调用 InventoryItemBusiness、BankService 与 BankSync.handle，在独立临时 SQLite 库核对资产守恒。
// 【线程模型与不变量】先在未绑定态验证三参重载抛 IllegalStateException 与离线存取，再在绑定态验证空 grade 不回滚且正常行保持 3 帧回包。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 server-source/build.py 后编译并执行本类，确保全部断言通过。

package org.jfzr.economy;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.SlotKey;

public final class BankSnapshotDecouplingRegression {
  private static final int CHAR_ID = 101;
  private static final int ACCOUNT_ID = 10;
  private static final int TAB = 3;
  private static final int CAT = 0;
  private static final int OP_PUT_ITEM_C2S = 0x8D61;
  private static final int OP_PUT_ITEM_S2C = 0x7ACE;
  private static final int OP_TAKE_ITEM_C2S = 0x6258;
  private static final int OP_TAKE_ITEM_S2C = 0x6E24;
  private static final int OP_SET_ITEM = 0x7167;
  private static final int OP_BACKPACK_SET = 60812;

  private BankSnapshotDecouplingRegression() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("bank-snapshot-decoupling-");
    try {
      verifyUnboundThreeArgThrowsIllegalState(work.resolve("unbound-3arg.db"));
      verifyOfflineDomainPutTakeWithoutBinding(work.resolve("offline-domain.db"));
      verifyLegacyBlankGradeCommitsAndConserves(work.resolve("legacy-blank-grade.db"));
      System.out.println("PASS: BankSnapshotDecouplingRegression");
    } finally {
      try (var walk = Files.walk(work)) {
        for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
          Files.deleteIfExists(p);
        }
      }
    }
  }

  private static void verifyUnboundThreeArgThrowsIllegalState(Path dbPath) throws Exception {
    try (var db = openIsolatedDb(dbPath);
        var conn = db.open()) {
      var row = new FeatureDb.InvRow(1L, 0, TAB, 7561L, "Mat_Ore_01", 5, false, "");
      boolean threwIllegalState = false;
      try {
        InventoryItemBusiness.inventory(conn, row, 5);
      } catch (IllegalStateException expected) {
        threwIllegalState =
            "InventoryItemBusiness database provider is not bound".equals(expected.getMessage());
      }
      require(
          threwIllegalState,
          "3-arg InventoryItemBusiness.inventory must throw IllegalStateException when unbound");
      System.out.println("PASS [1/3]: unbound 3-arg InventoryItemBusiness throws IllegalStateException");
    }
  }

  private static void verifyOfflineDomainPutTakeWithoutBinding(Path dbPath) throws Exception {
    try (var db = openIsolatedDb(dbPath)) {
      var bank = new BankService(db);
      bank.initialize(CHAR_ID, CAT);
      seedCatalog(db);
      exec(
          db,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_row_id,item_id,tab,stack_count,equipped,enhance_level,grade,durability,option_choice) "
              + "VALUES(101," + SlotKey.of(0) + ",0,1001,0,7561,'Mat_Ore_01',3,10,0,0,'RARE',0,'')");

      var dep = bank.putItem(CHAR_ID, TAB, 0, 4, CAT, 0, 0);
      require(dep.bagDefinition() == null, "putItem must not build bagDefinition");
      require(dep.bagAfter() != null && dep.bagAfter().count() == 6, "bag count after putItem");
      require(dep.bankAfter() != null && dep.bankAfter().stackCount() == 4, "bank count after putItem");

      var wd = bank.takeItem(CHAR_ID, CAT, 0, 0, 3, TAB, 0);
      require(wd.bagDefinition() == null, "takeItem must not build bagDefinition");
      require(wd.bagAfter() != null && wd.bagAfter().count() == 9, "bag count after takeItem");
      require(wd.bankAfter() != null && wd.bankAfter().stackCount() == 1, "bank count after takeItem");
      System.out.println("PASS [2/3]: offline putItem/takeItem succeed without InventoryItemBusiness binding");
    }
  }

  private static void verifyLegacyBlankGradeCommitsAndConserves(Path dbPath) throws Exception {
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.frame.mode", "framed");
    System.setProperty("singleplayer.rebalance.enabled", "true");
    var config = ServerConfig.load();
    var db = openIsolatedDb(dbPath);
    try (var ctx = newGameContext(config, db)) {
      var bank = new BankService(db);
      bank.initialize(CHAR_ID, CAT);
      seedCatalog(db);
      // Slot 0: normal RARE row; Slot 8: legacy blank-grade row.
      exec(
          db,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_row_id,item_id,tab,stack_count,equipped,enhance_level,grade,durability,option_choice) "
              + "VALUES(101," + SlotKey.of(0) + ",0,1001,0,7561,'Mat_Ore_01',3,6,0,0,'RARE',0,'')");
      exec(
          db,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_row_id,item_id,tab,stack_count,equipped,enhance_level,grade,durability,option_choice) "
              + "VALUES(101," + SlotKey.of(8) + ",8,1002,0,7561,'Mat_Ore_01',3,5,0,0,'',0,'')");

      var channel = new EmbeddedChannel();
      try {
        var session = bindSession(ctx, channel);

        // Normal partial deposit & withdraw keep full 3-frame reply contract.
        byte[] normalPut =
            new PacketWriter().u32(TAB).u32(0).u32(2).u32(CAT).u32(0).u32(0).u8(0).toByteArray();
        require(BankSync.handle(ctx, session, checkedPacket(OP_PUT_ITEM_C2S, normalPut, 1)), "normal put");
        assertThreeFrameSuccess(drainPackets(channel), OP_PUT_ITEM_S2C, "normal put");

        byte[] normalTake =
            new PacketWriter().u32(CAT).u32(0).u32(0).u32(1).u32(TAB).u32(0).toByteArray();
        require(BankSync.handle(ctx, session, checkedPacket(OP_TAKE_ITEM_C2S, normalTake, 2)), "normal take");
        assertThreeFrameSuccess(drainPackets(channel), OP_TAKE_ITEM_S2C, "normal take");

        // Legacy blank-grade partial deposit via putItemForSync: commits & conserves (5 -> bag 3, bank 2).
        var putRes = bank.putItemForSync(CHAR_ID, TAB, 8, 2, CAT, 0, 10);
        require(putRes.bagDefinition() == null, "blank-grade putItemForSync should degrade bagDefinition");
        require(readBagCount(db, TAB, 8) == 3 && readBankCount(db, 0, 10) == 2, "putItemForSync conservation");

        // Legacy blank-grade partial deposit via BankSync: commits & conserves (bag 3->1, bank 2->4).
        byte[] legacyPut =
            new PacketWriter().u32(TAB).u32(8).u32(2).u32(CAT).u32(0).u32(10).u8(0).toByteArray();
        require(BankSync.handle(ctx, session, checkedPacket(OP_PUT_ITEM_C2S, legacyPut, 3)), "legacy put");
        assertDegradedSuccess(drainPackets(channel), OP_PUT_ITEM_S2C, "legacy put");
        require(readBagCount(db, TAB, 8) == 1 && readBankCount(db, 0, 10) == 4, "BankSync legacy put conservation");

        // Legacy blank-grade withdraw merge via takeItemForSync: commits & conserves (bank 4->3, bag 1->2).
        var takeRes = bank.takeItemForSync(CHAR_ID, CAT, 0, 10, 1, TAB, 8);
        require(takeRes.bagDefinition() == null, "blank-grade takeItemForSync should degrade bagDefinition");
        require(readBagCount(db, TAB, 8) == 2 && readBankCount(db, 0, 10) == 3, "takeItemForSync conservation");

        // Legacy blank-grade withdraw merge via BankSync: commits & conserves (bank 3->1, bag 2->4).
        byte[] legacyTake =
            new PacketWriter().u32(CAT).u32(0).u32(10).u32(2).u32(TAB).u32(8).toByteArray();
        require(BankSync.handle(ctx, session, checkedPacket(OP_TAKE_ITEM_C2S, legacyTake, 4)), "legacy take");
        assertDegradedSuccess(drainPackets(channel), OP_TAKE_ITEM_S2C, "legacy take");
        require(readBagCount(db, TAB, 8) == 4 && readBankCount(db, 0, 10) == 1, "BankSync legacy take conservation");
      } finally {
        channel.finishAndReleaseAll();
      }
      System.out.println("PASS [3/3]: legacy blank-grade partial deposit and withdraw merge commit and conserve");
    }
  }

  private static void assertThreeFrameSuccess(List<Packet> replies, int resultOpcode, String label) {
    require(replies.size() == 3, label + " expected 3 frames, got " + replies.size());
    require(replies.get(0).opcode() == OP_BACKPACK_SET, label + " frame 0 must be 60812");
    require(replies.get(1).opcode() == OP_SET_ITEM, label + " frame 1 must be OP_SET_ITEM");
    require(replies.get(2).opcode() == resultOpcode, label + " frame 2 opcode mismatch");
    require(new PacketReader(replies.get(2).body()).u32() == 0, label + " expected result=0");
  }

  private static void assertDegradedSuccess(List<Packet> replies, int resultOpcode, String label) {
    require(replies.size() == 2, label + " expected 2 frames (OP_SET_ITEM + result), got " + replies.size());
    require(replies.get(0).opcode() == OP_SET_ITEM, label + " frame 0 must be OP_SET_ITEM");
    require(replies.get(1).opcode() == resultOpcode, label + " frame 1 opcode mismatch");
    require(new PacketReader(replies.get(1).body()).u32() == 0, label + " expected result=0");
  }

  private static void seedCatalog(Database db) throws Exception {
    exec(
        db,
        "INSERT INTO ItemInfo(row_id,Id,Grade,BindType,InventoryTab,MaxStackCount,EquipInfo_MaxDurability) "
            + "VALUES(7561,'Mat_Ore_01','RARE','NONE','MATERIAL_TAB',999,'0')");
  }

  private static int readBagCount(Database db, int tab, int slot) throws Exception {
    try (var conn = db.open();
        var ps =
            conn.prepareStatement(
                "SELECT stack_count FROM character_inventory WHERE character_id=? AND tab=? AND slot_index=?")) {
      ps.setInt(1, CHAR_ID);
      ps.setInt(2, tab);
      ps.setInt(3, slot);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int readBankCount(Database db, int page, int slot) throws Exception {
    try (var conn = db.open();
        var ps =
            conn.prepareStatement(
                "SELECT stack_count FROM p8_bank_item WHERE owner_id=? AND category=? AND page=? AND slot=?")) {
      ps.setInt(1, CHAR_ID);
      ps.setInt(2, CAT);
      ps.setInt(3, page);
      ps.setInt(4, slot);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static Database openIsolatedDb(Path dbPath) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    var db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS character_inventory(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL,
            slot_index INTEGER NOT NULL,
            item_serial INTEGER NOT NULL,
            item_serial_hi INTEGER DEFAULT 0,
            item_id TEXT NOT NULL,
            item_row_id INTEGER DEFAULT 0,
            grade TEXT DEFAULT 'LOW',
            durability REAL DEFAULT 100,
            stack_count INTEGER DEFAULT 1,
            equipped INTEGER DEFAULT 0,
            enhance_level INTEGER NOT NULL DEFAULT 0,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            option_choice TEXT,
            expire_time TEXT,
            tab INTEGER NOT NULL DEFAULT 0
        )
        """);
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT, BindType TEXT DEFAULT 'NONE', "
            + "InventoryTab TEXT DEFAULT 'MATERIAL_TAB', MaxStackCount INTEGER DEFAULT 999, "
            + "ItemLevel INTEGER DEFAULT 1, EquipInfo_EquipPart TEXT DEFAULT 'NONE', "
            + "src_file TEXT DEFAULT '', EquipInfo_Status_key TEXT DEFAULT '', "
            + "EquipInfo_Status_value TEXT DEFAULT '', EquipInfo_MaxDurability TEXT DEFAULT '0')");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS item_detail("
            + "equip_id INTEGER PRIMARY KEY, item_def_id TEXT, item_level INTEGER, grade TEXT, "
            + "equip_category TEXT, equip_part TEXT, base_status_id TEXT, attack_power REAL, src_file TEXT)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS equipment_instance_status("
            + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
            + "value REAL NOT NULL, source TEXT NOT NULL DEFAULT '', "
            + "PRIMARY KEY(instance_id, kind, status_key))");
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(10,'bank_tester','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
            + "VALUES(101,10,0,'BankTester',1,60,50000)");
    return db;
  }

  private static GameContext newGameContext(ServerConfig config, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static Session bindSession(GameContext ctx, EmbeddedChannel channel) {
    var role = ctx.characters().findByLoginAndName("bank_tester", "BankTester");
    require(role != null && role.id() == CHAR_ID, "test character lookup failed");
    var session = new Session("bank-snapshot-decoupling", channel, Stage.GAME);
    session.account("bank_tester");
    session.accountId(ACCOUNT_ID);
    session.selectCharacter(role);
    session.playerSerial(CHAR_ID);
    session.currentStage("Ep01Village");
    session.villageEntry(true);
    session.combatPlayerHp(100);
    return session;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static Packet checkedPacket(int opcode, byte[] payload, int sequence) {
    var body = ByteBuffer.allocate(payload.length + 3).order(ByteOrder.LITTLE_ENDIAN);
    body.put(payload).put((byte) sequence);
    int length = FrameCodec.HEADER_LEN + body.capacity();
    var input = ByteBuffer.allocate(length - 2).order(ByteOrder.LITTLE_ENDIAN);
    input.putShort((short) length).putShort((short) FrameCodec.HASH_NETSTREAM).putShort((short) opcode);
    input.put(body.array(), 0, body.position());
    int crc = 0;
    for (byte value : input.array()) {
      crc = crcStep(crc, value);
    }
    body.put((byte) (crc >>> 8)).put((byte) crc);
    return new Packet(opcode, body.array());
  }

  private static int crcStep(int crc, byte value) {
    int next = crc ^ ((value & 255) << 8);
    for (int i = 0; i < 8; i++) {
      int poly = (next & 32768) == 0 ? 0 : 0x8005;
      next = ((next << 1) ^ poly) & 65535;
    }
    return next;
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    var result = new ArrayList<Packet>();
    channel.runPendingTasks();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        require(data.readUnsignedShortLE() == FrameCodec.HASH_NETSTREAM, "frame signature");
        int opcode = data.readUnsignedShortLE();
        require(length == data.readableBytes() + FrameCodec.HEADER_LEN, "frame length");
        byte[] body = new byte[data.readableBytes()];
        data.readBytes(body);
        result.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return result;
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
