// 【模块职责】隔离验证银行取出补齐非空列、SQLException 错误回包与 10 处单行 DML 写校验。
// 【上游入口与下游输出】直接驱动 BankService 与 BankSync.handle，核对真实 character_inventory 约束与事务回滚。
// 【线程模型与不变量】每次运行使用独立临时 SQLite 库，所有失败路径必须完整回滚且不留脏数据。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改银行存取或同步逻辑后运行本类并确认全部 10 处触发器回滚通过。

package org.jfzr.economy;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.SlotKey;

public final class BankWithdrawAndDmlRegression {
  private static final int CHAR_ID = 101;
  private static final int ACCOUNT_ID = 10;
  private static final int TAB = 3;
  private static final int CAT = 0;

  private interface SqlAction {
    void run() throws Exception;
  }

  private BankWithdrawAndDmlRegression() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("bank-withdraw-dml-regression-");
    Path dbPath = work.resolve("bank-regression.db");
    try {
      verifyWithdrawColumns(dbPath);
      verifyBankSyncSqlErrorReply(work.resolve("bank-sync-error.db"));
      verifyAllTenDmlChecks(work.resolve("bank-dml-10.db"));
      verifyWithdrawDoesNotCollideWithEscrowOrSalvage(work.resolve("bank-serial-collision.db"));
      verifyBankExpandGoldSync(work.resolve("bank-expand-gold.db"));
      System.out.println(
          "PASS: BankWithdrawAndDmlRegression (columns + BankSync 0x6E24 + 10 DMLs + 0xE060 gold sync)");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(work.resolve("bank-sync-error.db"));
      Files.deleteIfExists(work.resolve("bank-dml-10.db"));
      Files.deleteIfExists(work.resolve("bank-serial-collision.db"));
      Files.deleteIfExists(work.resolve("bank-expand-gold.db"));
      Files.deleteIfExists(work);
    }
  }

  private static void verifyWithdrawColumns(Path dbPath) throws Exception {
    try (var db = openIsolatedDb(dbPath)) {
      var bank = new BankService(db);
      bank.initialize(CHAR_ID, CAT);
      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
              + "enhance_level,grade,durability,option_choice) "
              + "VALUES(101,0,0,0,7560,'EQ_Sword_01',5,7,'RARE',82.5,'optA')");
      var first = bank.takeItem(CHAR_ID, CAT, 0, 0, 2, TAB, 4);
      require(first.bagAfter().slot() == 4 && first.bagAfter().count() == 2, "first withdraw bag");
      require(first.bankAfter() != null && first.bankAfter().stackCount() == 3, "first withdraw bank");
      long serial1 = assertInventoryRow(db, first.bagAfter().id(), 4, 2, 7, "RARE", 82.5, "optA");
      require(serial1 > 0L, "item_serial must be positive");

      var second = bank.takeItem(CHAR_ID, CAT, 0, 0, 3, TAB, 7);
      require(second.bankAfter() == null && second.bagAfter().count() == 3, "second withdraw full");
      long serial2 = assertInventoryRow(db, second.bagAfter().id(), 7, 3, 7, "RARE", 82.5, "optA");
      require(serial2 == serial1 + 1, "item_serial must increment strictly");
      System.out.printf("PASS [1/4]: withdraw columns verified serial1=%d serial2=%d%n", serial1, serial2);
    }
  }

  private static long assertInventoryRow(
      Database db, long id, int slot, int count, int enh, String grade, double dur, String opt)
      throws Exception {
    try (var conn = db.open();
        var ps =
            conn.prepareStatement(
                "SELECT slot_key,slot_index,item_serial,item_serial_hi,stack_count,enhance_level,"
                    + "grade,durability,option_choice FROM character_inventory WHERE id=?")) {
      ps.setLong(1, id);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "withdrawn character_inventory row missing");
        require(rs.getInt(1) == SlotKey.of(slot), "slot_key mismatch");
        require(rs.getInt(2) == slot, "slot_index mismatch");
        long serial = rs.getLong(3);
        require(rs.getLong(4) == 0L, "item_serial_hi must be 0");
        require(rs.getInt(5) == count && rs.getInt(6) == enh, "count or enhance mismatch");
        require(grade.equals(rs.getString(7)) && rs.getDouble(8) == dur, "grade or dur mismatch");
        require(opt.equals(rs.getString(9)), "option_choice mismatch");
        return serial;
      }
    }
  }

  private static void verifyBankSyncSqlErrorReply(Path dbPath) throws Exception {
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.frame.mode", "framed");
    System.setProperty("singleplayer.rebalance.enabled", "true");
    var config = ServerConfig.load();
    var db = openIsolatedDb(dbPath);
    try (var ctx = newGameContext(config, db)) {
      var bank = new BankService(db);
      bank.initialize(CHAR_ID, CAT);
      exec(
          db,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
              + "enhance_level,grade,durability,option_choice) "
              + "VALUES(101,0,0,0,99,'Event_Bind_EnhanceStone',4,0,'RARE',100,'')");
      var before = snapshot(db);
      exec(db, "CREATE TRIGGER block_withdraw BEFORE INSERT ON character_inventory BEGIN SELECT RAISE(IGNORE); END");

      var channel = new EmbeddedChannel();
      try {
        var session = bindSession(ctx, channel);
        byte[] payload = new PacketWriter().u32(CAT).u32(0).u32(0).u32(2).u32(TAB).u32(5).toByteArray();
        boolean handled = BankSync.handle(ctx, session, checkedPacket(0x6258, payload, 1));
        require(handled, "BankSync.handle must return true on SQLException");
        var packets = drainPackets(channel);
        require(packets.size() == 1 && packets.getFirst().opcode() == 0x6E24, "expected single 0x6E24 error reply");
        var reader = new PacketReader(packets.getFirst().body());
        require(reader.u32() == 1, "expected 0x6E24 error result code 1");
        require(snapshot(db).equals(before), "SQLException in BankSync.handle must roll back DB");
      } finally {
        channel.finishAndReleaseAll();
      }
      System.out.println("PASS [2/4]: BankSync.handle SQLException emits 0x6E24 result=1 and rolls back");
    }
  }

  private static void verifyAllTenDmlChecks(Path dbPath) throws Exception {
    try (var db = openIsolatedDb(dbPath)) {
      var bank = new BankService(db);
      bank.initialize(CHAR_ID, CAT);
      seedDmlFixtures(db);

      assertTriggerRollback(db, "BEFORE INSERT ON p8_bank_item",
          () -> bank.putItem(CHAR_ID, TAB, 1, 2, CAT, 0, 5), "1/10 depositIntoSlot INSERT");
      assertTriggerRollback(db, "BEFORE UPDATE OF stack_count ON p8_bank_item",
          () -> bank.putItem(CHAR_ID, TAB, 1, 2, CAT, 0, 0), "2/10 depositIntoSlot UPDATE");
      assertTriggerRollback(db, "BEFORE DELETE ON character_inventory",
          () -> bank.putItem(CHAR_ID, TAB, 1, 10, CAT, 0, 5), "3/10 debitBag DELETE");
      assertTriggerRollback(db, "BEFORE UPDATE OF stack_count ON character_inventory",
          () -> bank.putItem(CHAR_ID, TAB, 1, 3, CAT, 0, 5), "4/10 debitBag UPDATE");
      assertTriggerRollback(db, "BEFORE UPDATE OF stack_count ON character_inventory",
          () -> bank.takeItem(CHAR_ID, CAT, 0, 0, 2, TAB, 1), "5/10 creditBag UPDATE");
      assertTriggerRollback(db, "BEFORE INSERT ON character_inventory",
          () -> bank.takeItem(CHAR_ID, CAT, 0, 0, 2, TAB, 6), "6/10 insertWithdrawnItem INSERT");
      assertTriggerRollback(db, "BEFORE DELETE ON p8_bank_item",
          () -> bank.takeItem(CHAR_ID, CAT, 0, 0, 6, TAB, 6), "7/10 takeItem DELETE");
      assertTriggerRollback(db, "BEFORE UPDATE OF stack_count ON p8_bank_item",
          () -> bank.takeItem(CHAR_ID, CAT, 0, 0, 2, TAB, 6), "8/10 takeItem UPDATE");
      assertTriggerRollback(db, "BEFORE DELETE ON p8_bank_item",
          () -> bank.removeItem(CHAR_ID, CAT, 0, 0, 6), "9/10 removeItem DELETE");
      assertTriggerRollback(db, "BEFORE UPDATE OF stack_count ON p8_bank_item",
          () -> bank.removeItem(CHAR_ID, CAT, 0, 0, 2), "10/10 removeItem UPDATE");
      System.out.println("PASS [3/4]: all 10 single-row DML sites throw SQLException and roll back");
    }
  }

  private static void verifyBankExpandGoldSync(Path dbPath) throws Exception {
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.frame.mode", "framed");
    System.setProperty("singleplayer.rebalance.enabled", "true");
    var config = ServerConfig.load();
    var db = openIsolatedDb(dbPath);
    try (var ctx = newGameContext(config, db)) {
      var channel = new EmbeddedChannel();
      try {
        var session = bindSession(ctx, channel);
        byte[] payload = new PacketWriter().u32(CAT).toByteArray();
        require(BankSync.handle(ctx, session, checkedPacket(0xE060, payload, 1)), "0xE060 handled");
        var packets = drainPackets(channel);
        require(packets.size() == 3, "expected gold + capacity + expand result packets");
        require(packets.get(0).opcode() == 9317, "expected GoldSender opcode 9317");
        long dbWallet = queryWalletGold(db);
        require(dbWallet == 40000L, "expected DB wallet gold 40000 after 10000 deduction");
        var goldFields = NativeScalarCodec.decode(packets.get(0));
        require(String.valueOf(dbWallet).equals(goldFields.get("Value")), "gold sync value mismatch");
        require(packets.get(1).opcode() == 0x91BA, "expected setBankCapacity opcode 0x91BA");
        var capReader = new PacketReader(packets.get(1).body());
        require(capReader.u32() == CAT && capReader.u32() == 96 && capReader.u32() == 0, "capacity");
        require(packets.get(2).opcode() == 0x5863, "expected OP_EXPAND_S2C opcode 0x5863");
        var resReader = new PacketReader(packets.get(2).body());
        require(resReader.u32() == 0 && resReader.u32() == CAT, "expand result code 0");

        exec(db, "UPDATE game_character SET gold=5000 WHERE id=" + CHAR_ID);
        assertExpandRejected(ctx, session, channel, payload, 2, db, 5000L);
        exec(db, "UPDATE game_character SET gold=50000 WHERE id=" + CHAR_ID);
        exec(db, "UPDATE p8_bank_account SET capacity=" + BankService.MAX_CAPACITY);
        assertExpandRejected(ctx, session, channel, payload, 3, db, 50000L);
      } finally {
        channel.finishAndReleaseAll();
      }
      System.out.println("PASS [4/4]: BankSync 0xE060 emits GoldSender(9317) + 0x91BA + 0x5863 and guards failures");
    }
  }

  private static void assertExpandRejected(
      GameContext ctx,
      Session session,
      EmbeddedChannel channel,
      byte[] payload,
      int seq,
      Database db,
      long expectedGold)
      throws Exception {
    require(BankSync.handle(ctx, session, checkedPacket(0xE060, payload, seq)), "rejected 0xE060");
    var packets = drainPackets(channel);
    require(packets.size() == 1 && packets.getFirst().opcode() == 0x5863, "only error 0x5863");
    require(new PacketReader(packets.getFirst().body()).u32() == 1, "expected error result=1");
    require(queryWalletGold(db) == expectedGold, "wallet gold must stay unchanged on failure");
  }

  private static long queryWalletGold(Database db) throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setInt(1, CHAR_ID);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "character gold row missing");
        return rs.getLong(1);
      }
    }
  }

  private static void verifyWithdrawDoesNotCollideWithEscrowOrSalvage(Path dbPath)
      throws Exception {
    try (var db = openIsolatedDb(dbPath)) {
      var bank = new BankService(db);
      bank.initialize(CHAR_ID, CAT);
      seedEscrowAndSalvageFixtures(db);

      var first = bank.takeItem(CHAR_ID, CAT, 0, 0, 1, TAB, 5);
      long serial1 = assertInventoryRow(db, first.bagAfter().id(), 5, 1, 7, "RARE", 82.5, "optA");
      require(serial1 > 250000L, "withdraw must exceed salvage max serial 250000, got " + serial1);

      exec(db, "INSERT INTO economy_auction_escrow(oid,item_uid) VALUES(2,300000)");
      var second = bank.takeItem(CHAR_ID, CAT, 0, 0, 1, TAB, 6);
      long serial2 = assertInventoryRow(db, second.bagAfter().id(), 6, 1, 7, "RARE", 82.5, "optA");
      require(serial2 > 300000L, "withdraw must exceed escrow max serial 300000, got " + serial2);

      try (var conn = db.open()) {
        StockIdentity.verify(conn, 200000L, 1);
        StockIdentity.verify(conn, 300000L, 1);
        var stored = SalvageVaultSnapshot.stored(conn, CHAR_ID, 1L);
        SalvageVaultSnapshot.checkDestination(conn, stored);
      }
      System.out.printf(
          "PASS [4/4]: withdraw avoids escrow/salvage UID collision serial1=%d serial2=%d%n",
          serial1, serial2);
    }
  }

  private static void seedEscrowAndSalvageFixtures(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT DEFAULT 'NONE', "
            + "InventoryTab TEXT DEFAULT 'MATERIAL_TAB', MaxStackCount INTEGER DEFAULT 999, "
            + "MaxPossessionLimit INTEGER DEFAULT 0)");
    exec(
        db,
        "INSERT OR IGNORE INTO ItemInfo(row_id,Id,BindType,InventoryTab,MaxStackCount,MaxPossessionLimit) "
            + "VALUES(7560,'EQ_Sword_01','NONE','MATERIAL_TAB',999,0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS inventory_tab_map("
            + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL)");
    exec(
        db,
        "INSERT OR REPLACE INTO inventory_tab_map VALUES"
            + "(0,'ROLE','EQUIPMENT_TAB'),(3,'ROLE','MATERIAL_TAB')");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
            + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
            + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    exec(db, "INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_equipment("
            + "character_id INTEGER NOT NULL, equip_slot INTEGER NOT NULL, instance_id INTEGER NOT NULL)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS economy_auction_escrow("
            + "oid INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL UNIQUE)");
    exec(db, "INSERT INTO economy_auction_escrow(oid,item_uid) VALUES(1,200000)");
    try (var conn = db.open()) {
      SalvageVaultSnapshot.makeTables(conn);
    }
    exec(
        db,
        "INSERT INTO p14_salvage_recovery(ticket,uid,fee,native_bytes,id,character_id,slot_key,"
            + "slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,"
            + "stack_count,equipped,enhance_level,created_at,option_choice,expire_time,tab) "
            + "VALUES(1,250000,100,X'01',9001,101," + SlotKey.of(2) + ",2,250000,0,'EQ_Sword_01',"
            + "7560,'RARE',100.0,1,0,7,'2026-01-01','optA',NULL,0)");
    exec(
        db,
        "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
            + "enhance_level,grade,durability,option_choice) "
            + "VALUES(101,0,0,0,7560,'EQ_Sword_01',2,7,'RARE',82.5,'optA')");
  }

  private static void seedDmlFixtures(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT DEFAULT 'NONE', "
            + "InventoryTab TEXT DEFAULT 'MATERIAL_TAB', MaxStackCount INTEGER DEFAULT 999)");
    exec(
        db,
        "INSERT OR IGNORE INTO ItemInfo(row_id,Id,BindType,InventoryTab,MaxStackCount) "
            + "VALUES(99,'Event_Bind_EnhanceStone','NONE','MATERIAL_TAB',999)");
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_row_id,item_id,tab,stack_count,equipped,enhance_level,grade,durability,option_choice) "
            + "VALUES(101," + SlotKey.of(1) + ",1,100001,0,99,'Event_Bind_EnhanceStone',3,10,0,0,'RARE',100,'')");
    exec(
        db,
        "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
            + "enhance_level,grade,durability,option_choice) "
            + "VALUES(101,0,0,0,99,'Event_Bind_EnhanceStone',6,0,'RARE',100,'')");
  }

  private static void assertTriggerRollback(
      Database db, String triggerEvent, SqlAction action, String label) throws Exception {
    var before = snapshot(db);
    exec(db, "CREATE TRIGGER skip_dml " + triggerEvent + " BEGIN SELECT RAISE(IGNORE); END");
    boolean threwSql = false;
    try {
      action.run();
    } catch (SQLException expected) {
      threwSql = true;
    } finally {
      exec(db, "DROP TRIGGER IF EXISTS skip_dml");
    }
    require(threwSql, label + " did not throw SQLException");
    require(snapshot(db).equals(before), label + " failed to roll back transaction");
  }

  private static Database openIsolatedDb(Path dbPath) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    var db = new Database(dbPath.toString(), org.jfzr.balance.SoloBalance.from(props));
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
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(10,'bank_tester','')");
    exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES(101,10,0,'BankTester',1,60,50000)");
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
    var session = new Session("bank-sync-test", channel, Stage.GAME);
    session.account("bank_tester");
    session.accountId(ACCOUNT_ID);
    session.selectCharacter(role);
    session.playerSerial(CHAR_ID);
    session.currentStage("Ep01Village");
    session.villageEntry(true);
    session.combatPlayerHp(100);
    return session;
  }

  private static List<String> snapshot(Database db) throws Exception {
    var out = new ArrayList<String>();
    try (var conn = db.open(); var st = conn.createStatement()) {
      appendTableRows(st, "character_inventory", out);
      appendTableRows(st, "p8_bank_item", out);
    }
    return out;
  }

  private static void appendTableRows(java.sql.Statement st, String table, List<String> out)
      throws Exception {
    out.add("#" + table);
    try (var rs = st.executeQuery("SELECT * FROM " + table + " ORDER BY id")) {
      int cols = rs.getMetaData().getColumnCount();
      while (rs.next()) {
        out.add(formatRow(rs, cols));
      }
    }
  }

  private static String formatRow(java.sql.ResultSet rs, int cols) throws Exception {
    var row = new StringBuilder();
    for (int c = 1; c <= cols; c++) {
      row.append(rs.getString(c)).append('|');
    }
    return row.toString();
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
