// 【模块职责】回归验证银行取出 grade 归一化、事务内背包 60812 快照回滚与 BankSync IllegalStateException 回执。
// 【上游入口与下游输出】直接调用 BankService 与 BankSync.handle，使用独立临时 SQLite 库与 EmbeddedChannel 校验。
// 【线程模型与不变量】单 JVM 隔离临时库；快照构造失败必须触发事务完整回滚，且 BankSync.handle 不得吞包或上抛 IllegalStateException。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 server-source/build.py 后编译并执行本类，确保全部 4 组一致性断言通过。

package org.jfzr.hardening;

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
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.economy.BankService;
import org.jfzr.economy.BankSync;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.SlotKey;

public final class L133BankSyncConsistencyTest {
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

  private L133BankSyncConsistencyTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l133-bank-sync-consistency-");
    try {
      verifyUnboundSnapshotFailureRollsBack(work.resolve("unbound.db"));
      verifyEmptyGradeNormalizationAndSyncSnapshot(work.resolve("grade-norm.db"));
      verifyEmptyGradeFallbackWithoutGradeColumn(work.resolve("no-grade-col.db"));
      verifySyncSuccessAndIllegalStateRollback(work.resolve("sync-illegal-state.db"));
      System.out.println("PASS: L133BankSyncConsistencyTest");
    } finally {
      try (var walk = Files.walk(work)) {
        for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
          Files.deleteIfExists(p);
        }
      }
    }
  }

  private static void verifyUnboundSnapshotFailureRollsBack(Path dbPath) throws Exception {
    try (var db = openIsolatedDb(dbPath, true)) {
      var bank = new BankService(db);
      bank.initialize(CHAR_ID, CAT);
      exec(
          db,
          "INSERT INTO ItemInfo(row_id,Id,Grade,BindType,InventoryTab,MaxStackCount,EquipInfo_MaxDurability) "
              + "VALUES(7561,'Mat_Ore_01','RARE','NONE','MATERIAL_TAB',999,'0')");
      exec(
          db,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_row_id,item_id,tab,stack_count,equipped,enhance_level,grade,durability,option_choice) "
              + "VALUES(101," + SlotKey.of(0) + ",0,2001,0,7561,'Mat_Ore_01',3,5,0,0,'RARE',0,'')");
      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
              + "enhance_level,grade,durability,option_choice) "
              + "VALUES(101,0,0,0,7560,'EQ_Sword_01',1,0,'',100,'')");
      var before = snapshot(db);

      boolean takeSyncThrew = false;
      try {
        bank.takeItemForSync(CHAR_ID, CAT, 0, 0, 1, TAB, 1);
      } catch (RuntimeException expected) {
        takeSyncThrew = true;
      }
      require(takeSyncThrew, "takeItemForSync must fail when InventoryItemBusiness is unbound");
      require(snapshot(db).equals(before), "unbound takeItemForSync failure must roll back DB");

      boolean putSyncThrew = false;
      try {
        bank.putItemForSync(CHAR_ID, TAB, 0, 2, CAT, 0, 1);
      } catch (RuntimeException expected) {
        putSyncThrew = true;
      }
      require(putSyncThrew, "putItemForSync (partial) must fail when InventoryItemBusiness is unbound");
      require(snapshot(db).equals(before), "unbound putItemForSync failure must roll back DB");

      var partialPut = bank.putItem(CHAR_ID, TAB, 0, 2, CAT, 0, 1);
      require(partialPut.bagAfter() != null && partialPut.bagAfter().count() == 3, "unbound plain partial putItem");
      require(partialPut.bagDefinition() == null, "plain partial putItem must leave bagDefinition null");

      var fullPut = bank.putItem(CHAR_ID, TAB, 0, 3, CAT, 0, 2);
      require(fullPut.bagAfter() == null, "unbound plain full putItem");
      require(fullPut.bagDefinition() == null, "plain full putItem must leave bagDefinition null");

      var plainTake = bank.takeItem(CHAR_ID, CAT, 0, 0, 1, 0, 0);
      require(plainTake.bagAfter() != null, "unbound plain takeItem");
      require(plainTake.bagDefinition() == null, "plain takeItem must leave bagDefinition null");
      System.out.println("PASS [1/4]: unbound sync rolls back and plain putItem/takeItem succeed");
    }
  }

  private static void verifyEmptyGradeNormalizationAndSyncSnapshot(Path dbPath) throws Exception {
    try (var db = openIsolatedDb(dbPath, true)) {
      InventoryItemBusiness.bind(db, new EquipmentDao(db));
      var bank = new BankService(db);
      bank.initialize(CHAR_ID, CAT);
      exec(
          db,
          "INSERT INTO ItemInfo(row_id,Id,Grade,BindType,InventoryTab,MaxStackCount,EquipInfo_MaxDurability) "
              + "VALUES(7560,'EQ_Sword_01','EPIC','NONE','EQUIP_TAB',1,'100')");
      exec(
          db,
          "INSERT INTO ItemInfo(row_id,Id,Grade,BindType,InventoryTab,MaxStackCount,EquipInfo_MaxDurability) "
              + "VALUES(7561,'Mat_Ore_01','RARE','NONE','MATERIAL_TAB',999,'0')");
      exec(
          db,
          "INSERT INTO ItemInfo(row_id,Id,Grade,BindType,InventoryTab,MaxStackCount,EquipInfo_MaxDurability) "
              + "VALUES(7562,'Mat_NoGrade_01','','NONE','MATERIAL_TAB',999,'0')");

      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
              + "enhance_level,grade,durability,option_choice) "
              + "VALUES(101,0,0,0,7560,'EQ_Sword_01',1,3,'',95,'')");
      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
              + "enhance_level,grade,durability,option_choice) "
              + "VALUES(101,0,0,1,0,'Mat_Ore_01',4,0,'   ',0,'')");
      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
              + "enhance_level,grade,durability,option_choice) "
              + "VALUES(101,0,0,2,7562,'Mat_NoGrade_01',2,0,'',0,'')");
      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
              + "enhance_level,grade,durability,option_choice) "
              + "VALUES(101,0,0,3,9999,'Unknown_Item',1,0,'',0,'')");

      var w1 = bank.takeItem(CHAR_ID, CAT, 0, 0, 1, 0, 0);
      require("EPIC".equals(readGrade(db, w1.bagAfter().id())), "row_id catalog grade expected EPIC");
      require(w1.bagDefinition() == null, "plain takeItem must leave bagDefinition null");
      require(InventoryItemBusiness.inventory(w1.bagAfter(), w1.bagAfter().count()) != null, "w1 read");

      var w2 = bank.takeItemForSync(CHAR_ID, CAT, 0, 1, 4, TAB, 1);
      require("RARE".equals(readGrade(db, w2.bagAfter().id())), "Id catalog grade expected RARE");
      require(w2.bagDefinition() != null && w2.bagDefinition().length > 0, "w2 bagDefinition missing");
      require(InventoryItemBusiness.inventory(w2.bagAfter(), w2.bagAfter().count()) != null, "w2 read");

      var w3 = bank.takeItemForSync(CHAR_ID, CAT, 0, 2, 2, TAB, 2);
      require("LOW".equals(readGrade(db, w3.bagAfter().id())), "blank catalog grade expected LOW");
      require(w3.bagDefinition() != null && w3.bagDefinition().length > 0, "w3 bagDefinition missing");

      var w4 = bank.takeItemForSync(CHAR_ID, CAT, 0, 3, 1, TAB, 3);
      require("LOW".equals(readGrade(db, w4.bagAfter().id())), "unknown item grade expected LOW");
      require(w4.bagDefinition() != null && w4.bagDefinition().length > 0, "w4 bagDefinition missing");
      System.out.println("PASS [2/4]: empty grade normalized (row_id, Id, LOW) and snapshot built");
    }
  }

  private static void verifyEmptyGradeFallbackWithoutGradeColumn(Path dbPath) throws Exception {
    try (var db = openIsolatedDb(dbPath, false)) {
      var bank = new BankService(db);
      bank.initialize(CHAR_ID, CAT);
      exec(
          db,
          "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MaxStackCount) "
              + "VALUES(88,'Plain_Mat','NONE','MATERIAL_TAB',99)");
      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
              + "enhance_level,grade,durability,option_choice) "
              + "VALUES(101,0,0,0,88,'Plain_Mat',3,0,'',0,'')");
      var wd = bank.takeItem(CHAR_ID, CAT, 0, 0, 3, TAB, 0);
      require("LOW".equals(readGrade(db, wd.bagAfter().id())), "missing Grade column must fall back to LOW");
      System.out.println("PASS [3/4]: schema without ItemInfo.Grade falls back to LOW");
    }
  }

  private static void verifySyncSuccessAndIllegalStateRollback(Path dbPath) throws Exception {
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.frame.mode", "framed");
    System.setProperty("singleplayer.rebalance.enabled", "true");
    var config = ServerConfig.load();
    var db = openIsolatedDb(dbPath, true);
    try (var ctx = newGameContext(config, db)) {
      var bank = new BankService(db);
      bank.initialize(CHAR_ID, CAT);
      exec(
          db,
          "INSERT INTO ItemInfo(row_id,Id,Grade,BindType,InventoryTab,MaxStackCount,EquipInfo_MaxDurability) "
              + "VALUES(7561,'Mat_Ore_01','RARE','NONE','MATERIAL_TAB',999,'0')");
      exec(
          db,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_row_id,item_id,tab,stack_count,equipped,enhance_level,grade,durability,option_choice) "
              + "VALUES(101," + SlotKey.of(0) + ",0,1001,0,7561,'Mat_Ore_01',3,6,0,0,'RARE',0,'')");
      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
              + "enhance_level,grade,durability,option_choice) "
              + "VALUES(101,0,0,2,7561,'Mat_Ore_01',2,0,'',0,'')");

      var channel = new EmbeddedChannel();
      try {
        var session = bindSession(ctx, channel);

        // 1. Happy-path partial deposit (stack 6 -> 4 in bag, 2 in bank) via BankSync.handle.
        byte[] partialPut =
            new PacketWriter().u32(TAB).u32(0).u32(2).u32(CAT).u32(0).u32(0).u8(0).toByteArray();
        require(BankSync.handle(ctx, session, checkedPacket(OP_PUT_ITEM_C2S, partialPut, 1)), "partial put");
        assertSuccessFrames(drainPackets(channel), OP_PUT_ITEM_S2C, "partial put");

        // 2. Happy-path full deposit (remaining 4 -> 0 in bag) via BankSync.handle.
        byte[] fullPut =
            new PacketWriter().u32(TAB).u32(0).u32(4).u32(CAT).u32(0).u32(1).u8(0).toByteArray();
        require(BankSync.handle(ctx, session, checkedPacket(OP_PUT_ITEM_C2S, fullPut, 2)), "full put");
        assertSuccessFrames(drainPackets(channel), OP_PUT_ITEM_S2C, "full put");

        // 3. Happy-path withdraw of blank-grade bank item via BankSync.handle.
        byte[] blankWithdraw =
            new PacketWriter().u32(CAT).u32(0).u32(2).u32(2).u32(TAB).u32(4).toByteArray();
        require(BankSync.handle(ctx, session, checkedPacket(OP_TAKE_ITEM_C2S, blankWithdraw, 3)), "blank take");
        assertSuccessFrames(drainPackets(channel), OP_TAKE_ITEM_S2C, "blank take");

        // 4. Corrupt bag row with grade='' -> partial deposit triggers IllegalStateException inside tx.
        exec(
            db,
            "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
                + "item_row_id,item_id,tab,stack_count,equipped,enhance_level,grade,durability,option_choice) "
                + "VALUES(101," + SlotKey.of(8) + ",8,1002,0,7561,'Mat_Ore_01',3,5,0,0,'',0,'')");
        var beforeBadPut = snapshot(db);
        boolean threwPutIse = false;
        try {
          bank.putItemForSync(CHAR_ID, TAB, 8, 2, CAT, 0, 10);
        } catch (IllegalStateException expected) {
          threwPutIse = true;
        }
        require(threwPutIse, "putItemForSync on blank-grade bag row must throw IllegalStateException");
        require(snapshot(db).equals(beforeBadPut), "putItemForSync IllegalStateException must roll back DB");

        byte[] badPutReq =
            new PacketWriter().u32(TAB).u32(8).u32(2).u32(CAT).u32(0).u32(10).u8(0).toByteArray();
        require(BankSync.handle(ctx, session, checkedPacket(OP_PUT_ITEM_C2S, badPutReq, 4)), "bad put handled");
        assertErrorFrame(drainPackets(channel), OP_PUT_ITEM_S2C, "bad put");
        require(snapshot(db).equals(beforeBadPut), "BankSync bad put must leave DB rolled back");

        // 5. Withdraw merge onto corrupted blank-grade bag row triggers IllegalStateException inside tx.
        exec(
            db,
            "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
                + "enhance_level,grade,durability,option_choice) "
                + "VALUES(101,0,0,11,7561,'Mat_Ore_01',3,0,'',0,'')");
        var beforeBadTake = snapshot(db);
        boolean threwTakeIse = false;
        try {
          bank.takeItemForSync(CHAR_ID, CAT, 0, 11, 2, TAB, 8);
        } catch (IllegalStateException expected) {
          threwTakeIse = true;
        }
        require(threwTakeIse, "takeItemForSync merge onto blank-grade bag row must throw IllegalStateException");
        require(snapshot(db).equals(beforeBadTake), "takeItemForSync IllegalStateException must roll back DB");

        byte[] badTakeReq =
            new PacketWriter().u32(CAT).u32(0).u32(11).u32(2).u32(TAB).u32(8).toByteArray();
        require(BankSync.handle(ctx, session, checkedPacket(OP_TAKE_ITEM_C2S, badTakeReq, 5)), "bad take handled");
        assertErrorFrame(drainPackets(channel), OP_TAKE_ITEM_S2C, "bad take");
        require(snapshot(db).equals(beforeBadTake), "BankSync bad take must leave DB rolled back");
      } finally {
        channel.finishAndReleaseAll();
      }
      System.out.println("PASS [4/4]: BankSync IllegalStateException rolled back and replied with result=1");
    }
  }

  private static void assertSuccessFrames(List<Packet> replies, int resultOpcode, String label) {
    require(replies.size() == 3, label + " expected 3 frames, got " + replies.size());
    require(replies.get(0).opcode() == OP_BACKPACK_SET, label + " frame 0 must be 60812");
    require(replies.get(1).opcode() == OP_SET_ITEM, label + " frame 1 must be OP_SET_ITEM");
    require(replies.get(2).opcode() == resultOpcode, label + " frame 2 opcode mismatch");
    require(new PacketReader(replies.get(2).body()).u32() == 0, label + " expected result=0");
  }

  private static void assertErrorFrame(List<Packet> replies, int expectedOpcode, String label) {
    require(replies.size() == 1, label + " expected single error frame, got " + replies.size());
    require(replies.getFirst().opcode() == expectedOpcode, label + " error opcode mismatch");
    require(new PacketReader(replies.getFirst().body()).u32() == 1, label + " expected result=1");
  }

  private static Database openIsolatedDb(Path dbPath, boolean withItemGradeCol) throws Exception {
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
    if (withItemGradeCol) {
      exec(
          db,
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT, BindType TEXT DEFAULT 'NONE', "
              + "InventoryTab TEXT DEFAULT 'MATERIAL_TAB', MaxStackCount INTEGER DEFAULT 999, "
              + "ItemLevel INTEGER DEFAULT 1, EquipInfo_EquipPart TEXT DEFAULT 'NONE', "
              + "src_file TEXT DEFAULT '', EquipInfo_Status_key TEXT DEFAULT '', "
              + "EquipInfo_Status_value TEXT DEFAULT '', EquipInfo_MaxDurability TEXT DEFAULT '0')");
    } else {
      exec(
          db,
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT DEFAULT 'NONE', "
              + "InventoryTab TEXT DEFAULT 'MATERIAL_TAB', MaxStackCount INTEGER DEFAULT 999)");
    }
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
    var session = new Session("l133-bank-sync-test", channel, Stage.GAME);
    session.account("bank_tester");
    session.accountId(ACCOUNT_ID);
    session.selectCharacter(role);
    session.playerSerial(CHAR_ID);
    session.currentStage("Ep01Village");
    session.villageEntry(true);
    session.combatPlayerHp(100);
    return session;
  }

  private static String readGrade(Database db, long invId) throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement("SELECT grade FROM character_inventory WHERE id=?")) {
      ps.setLong(1, invId);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "inventory row missing: " + invId);
        return rs.getString(1);
      }
    }
  }

  private static List<String> snapshot(Database db) throws Exception {
    var out = new ArrayList<String>();
    try (var conn = db.open(); var st = conn.createStatement()) {
      for (String table : List.of("character_inventory", "p8_bank_item")) {
        out.add("#" + table);
        try (var rs = st.executeQuery("SELECT * FROM " + table + " ORDER BY id")) {
          int cols = rs.getMetaData().getColumnCount();
          while (rs.next()) {
            var row = new StringBuilder();
            for (int c = 1; c <= cols; c++) {
              row.append(rs.getString(c)).append('|');
            }
            out.add(row.toString());
          }
        }
      }
    }
    return out;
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
