// 【模块职责】回归验证银行金币上限对齐 Integer.MAX_VALUE、新表 CHECK 上界、SetBankGold 有符号 i32 钳制与历史超限账户安全取款。
// 【上游入口与下游输出】直接驱动 BankService 与 BankSync，检查 SQLite 账本余额、协议线字节与事务回滚。
// 【线程模型与不变量】每个用例使用独立临时 SQLite 文件；任何超限存入必须零余额漂移，线编码有符号 i32 永不为负。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 BankService、BankLedgerRows 或 BankSync 金币逻辑后运行本回归类。

package org.jfzr.hardening;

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
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.economy.BankService;
import org.jfzr.economy.BankSync;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L133BankGoldCapTest {
  private static final int ACCOUNT_ID = 20;
  private static final int CHAR_ID = 201;
  private static final int PERSONAL_CAT = 0;
  private static final int SHARED_CAT = 1;
  private static final int OP_PUT_GOLD_C2S = 0xA1F5;
  private static final int OP_PUT_GOLD_S2C = 0x36F4;
  private static final int OP_SET_GOLD = 0x9566;

  private L133BankGoldCapTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l133-bank-gold-cap-");
    try {
      verifyBoundaryDeposits(work.resolve("personal-cap.db"), PERSONAL_CAT);
      verifyBoundaryDeposits(work.resolve("shared-cap.db"), SHARED_CAT);
      verifyWireSetBankGoldClamping();
      verifyNewSchemaUpperBoundCheck(work.resolve("schema-check.db"));
      verifyLegacyOverCapWithdraw(work.resolve("legacy-overcap.db"));
      verifyBankSyncOverCapRejectsCleanly(work.resolve("banksync-overcap.db"));
      System.out.println("PASS: L133BankGoldCapTest (cap + schema + i32 clamp + legacy withdraw)");
    } finally {
      deleteTree(work);
    }
  }

  private static void verifyBoundaryDeposits(Path dbPath, int category) throws Exception {
    require(BankService.MAX_BANK_GOLD == Integer.MAX_VALUE, "MAX_BANK_GOLD must equal Integer.MAX_VALUE");
    try (var db = openIsolatedDb(dbPath, 1_500_000_000L)) {
      var bank = new BankService(db);
      bank.initialize(CHAR_ID, category);

      var first = bank.putGold(CHAR_ID, category, 1_500_000_000L);
      require(first.walletGold() == 0L, "wallet after first deposit");
      require(first.bankGold() == 1_500_000_000L, "bank after first deposit");

      long remainingToCap = BankService.MAX_BANK_GOLD - 1_500_000_000L;
      setWalletGold(db, CHAR_ID, remainingToCap + 100L);

      var exactCap = bank.putGold(CHAR_ID, category, remainingToCap);
      require(exactCap.bankGold() == Integer.MAX_VALUE, "exact cap bank gold");
      require(exactCap.walletGold() == 100L, "exact cap wallet gold");

      assertPutGoldRejected(bank, db, CHAR_ID, category, 1L, 100L, Integer.MAX_VALUE);
      System.out.printf("PASS: boundary deposit cap verified for category=%d%n", category);
    }
  }

  private static void verifyWireSetBankGoldClamping() {
    assertWireSignedI32(PERSONAL_CAT, 0L, 0);
    assertWireSignedI32(PERSONAL_CAT, 12_345L, 12_345);
    assertWireSignedI32(PERSONAL_CAT, Integer.MAX_VALUE, Integer.MAX_VALUE);
    assertWireSignedI32(SHARED_CAT, 2_500_000_000L, Integer.MAX_VALUE);
    assertWireSignedI32(SHARED_CAT, 4_500_000_000L, Integer.MAX_VALUE);
    assertWireSignedI32(PERSONAL_CAT, -1L, 0);
    System.out.println("PASS: SetBankGold signed i32 wire clamping verified");
  }

  private static void assertWireSignedI32(int category, long inputGold, int expectedSignedI32) {
    Packet pkt = BankSync.setBankGold(category, inputGold);
    require(pkt.opcode() == OP_SET_GOLD, "expected OP_SET_GOLD 0x9566");
    require(pkt.body().length == 8, "expected 8-byte SetBankGold payload");
    ByteBuffer buf = ByteBuffer.wrap(pkt.body()).order(ByteOrder.LITTLE_ENDIAN);
    int wireCategory = buf.getInt(0);
    int wireSignedGold = buf.getInt(4);
    require(wireCategory == category, "wire category mismatch");
    require(wireSignedGold >= 0, "wire signed i32 gold must never be negative: " + wireSignedGold);
    require(
        wireSignedGold == expectedSignedI32,
        "wire signed i32 mismatch for input=" + inputGold + ": got=" + wireSignedGold);
  }

  private static void verifyNewSchemaUpperBoundCheck(Path dbPath) throws Exception {
    try (var db = openIsolatedDb(dbPath, 1_000L)) {
      var bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      boolean rejected = false;
      try {
        exec(db, "UPDATE p8_bank_account SET gold = 2147483648 WHERE owner_id = " + CHAR_ID);
      } catch (SQLException expected) {
        rejected = true;
      }
      require(rejected, "new p8_bank_account schema must reject gold > 2147483647");
      System.out.println("PASS: new p8_bank_account CHECK upper bound verified");
    }
  }

  private static void verifyLegacyOverCapWithdraw(Path dbPath) throws Exception {
    try (var db = openIsolatedDb(dbPath, 50_000L)) {
      exec(
          db,
          """
          CREATE TABLE p8_bank_account (
              owner_id INTEGER NOT NULL,
              category INTEGER NOT NULL,
              gold INTEGER NOT NULL DEFAULT 0 CHECK(gold >= 0),
              capacity INTEGER NOT NULL DEFAULT 48 CHECK(capacity BETWEEN 48 AND 288),
              PRIMARY KEY (owner_id, category)
          )
          """);
      exec(
          db,
          "INSERT INTO p8_bank_account(owner_id,category,gold,capacity) VALUES("
              + ACCOUNT_ID
              + ",1,2500000000,48)");

      var bank = new BankService(db);
      var state = bank.initialize(CHAR_ID, SHARED_CAT);
      require(state.gold() == 2_500_000_000L, "legacy over-cap balance preserved on init");

      assertPutGoldRejected(bank, db, CHAR_ID, SHARED_CAT, 1L, 50_000L, 2_500_000_000L);

      var batch1 = bank.takeGold(CHAR_ID, SHARED_CAT, 200_000_000L);
      require(batch1.bankGold() == 2_300_000_000L, "legacy withdraw batch1 bank");
      require(batch1.walletGold() == 200_050_000L, "legacy withdraw batch1 wallet");
      assertWireSignedI32(SHARED_CAT, batch1.bankGold(), Integer.MAX_VALUE);

      var batch2 = bank.takeGold(CHAR_ID, SHARED_CAT, 200_000_000L);
      require(batch2.bankGold() == 2_100_000_000L, "legacy withdraw batch2 bank");
      require(batch2.walletGold() == 400_050_000L, "legacy withdraw batch2 wallet");
      assertWireSignedI32(SHARED_CAT, batch2.bankGold(), 2_100_000_000);

      long toCap = BankService.MAX_BANK_GOLD - batch2.bankGold();
      var refill = bank.putGold(CHAR_ID, SHARED_CAT, toCap);
      require(refill.bankGold() == Integer.MAX_VALUE, "refill up to cap succeeds after drain");
      assertPutGoldRejected(bank, db, CHAR_ID, SHARED_CAT, 1L, refill.walletGold(), Integer.MAX_VALUE);
      System.out.println("PASS: legacy over-cap account batch withdrawal verified");
    }
  }

  private static void verifyBankSyncOverCapRejectsCleanly(Path dbPath) throws Exception {
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.frame.mode", "framed");
    System.setProperty("singleplayer.rebalance.enabled", "true");
    var config = ServerConfig.load();
    var db = openIsolatedDb(dbPath, 1_500_000_000L);
    try (var ctx = newGameContext(config, db)) {
      var bank = new BankService(db);
      bank.putGold(CHAR_ID, PERSONAL_CAT, 1_500_000_000L);
      setWalletGold(db, CHAR_ID, 700_000_000L);

      var channel = new EmbeddedChannel();
      try {
        var session = bindSession(ctx, channel);
        byte[] payload = new PacketWriter().u32(PERSONAL_CAT).u32(700_000_000L).toByteArray();
        boolean handled = BankSync.handle(ctx, session, checkedPacket(OP_PUT_GOLD_C2S, payload, 1));
        require(handled, "BankSync.handle must handle OP_PUT_GOLD_C2S");
        var packets = drainPackets(channel);
        require(packets.size() == 1 && packets.getFirst().opcode() == OP_PUT_GOLD_S2C,
            "expected single OP_PUT_GOLD_S2C error packet");
        require(new PacketReader(packets.getFirst().body()).u32() == 1L, "expected error result=1");
        require(readWalletGold(db, CHAR_ID) == 700_000_000L, "wallet unchanged after sync reject");
        require(readBankGold(db, CHAR_ID, PERSONAL_CAT) == 1_500_000_000L, "bank unchanged after sync reject");
      } finally {
        channel.finishAndReleaseAll();
      }
      System.out.println("PASS: BankSync over-cap deposit emits error reply and rolls back");
    }
  }

  private static void assertPutGoldRejected(
      BankService bank,
      Database db,
      long charId,
      int category,
      long amount,
      long expectedWallet,
      long expectedBank)
      throws Exception {
    boolean threw = false;
    try {
      bank.putGold(charId, category, amount);
    } catch (IllegalArgumentException expected) {
      threw = "Bank gold limit exceeded".equals(expected.getMessage());
    }
    require(threw, "expected IllegalArgumentException(Bank gold limit exceeded)");
    require(readWalletGold(db, charId) == expectedWallet, "wallet must not change on rejected deposit");
    long owner = category == 0 ? charId : ACCOUNT_ID;
    require(readBankGold(db, owner, category) == expectedBank, "bank must not change on rejected deposit");
  }

  private static Database openIsolatedDb(Path dbPath, long initialWalletGold) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    var db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(" + ACCOUNT_ID + ",'cap_tester','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES("
            + CHAR_ID
            + ","
            + ACCOUNT_ID
            + ",0,'CapTester',1,60,"
            + initialWalletGold
            + ")");
    return db;
  }

  private static void setWalletGold(Database db, long charId, long gold) throws Exception {
    exec(db, "UPDATE game_character SET gold=" + gold + " WHERE id=" + charId);
  }

  private static long readWalletGold(Database db, long charId) throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "missing game_character row");
        return rs.getLong(1);
      }
    }
  }

  private static long readBankGold(Database db, long ownerId, int category) throws Exception {
    try (var conn = db.open();
        var ps =
            conn.prepareStatement(
                "SELECT gold FROM p8_bank_account WHERE owner_id=? AND category=?")) {
      ps.setLong(1, ownerId);
      ps.setInt(2, category);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "missing p8_bank_account row");
        return rs.getLong(1);
      }
    }
  }

  private static GameContext newGameContext(ServerConfig config, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static Session bindSession(GameContext ctx, EmbeddedChannel channel) {
    var role = ctx.characters().findByLoginAndName("cap_tester", "CapTester");
    require(role != null && role.id() == CHAR_ID, "test character lookup failed");
    var session = new Session("l133-bank-cap-test", channel, Stage.GAME);
    session.account("cap_tester");
    session.accountId(ACCOUNT_ID);
    session.selectCharacter(role);
    session.playerSerial(CHAR_ID);
    session.currentStage("Ep01Village");
    session.villageEntry(true);
    session.combatPlayerHp(100);
    return session;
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

  private static void exec(Database db, String sql) throws Exception {
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void deleteTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    }
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
