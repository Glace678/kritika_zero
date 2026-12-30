/* 【模块职责】定向回归验证 0xC82A/0xE1A6/0x1926/0x5018 四条库存协议的 fail-closed 拦截、字段回填与畸形包容错。
 * 【上游入口与下游输出】使用独立临时 SQLite 库经 P12WaveRouter 派发请求，校验回包字段、零库存扣减与零假计数落库。
 * 【线程模型与不变量】测试绝不触碰真实存档库；每次运行校验共享 WAL batchEngine.errors()==0 并在结束时清理临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改包裹箱、经验支援或召唤 NPC 协议分支后运行本类 main 与 P12AllWavesRegression。
 */

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class P12ParcelExpSummonGuardRegression {
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private P12ParcelExpSummonGuardRegression() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "query returned no rows: " + sql);
      return rs.getLong(1);
    }
  }

  private static Session makeSession(int charId, String account) {
    Session session = new Session("p12-guard-test-" + charId, null, null);
    session.characterId(charId);
    session.account(account);
    session.accountId(charId + 1000L);
    session.playerSerial(charId + 5000);
    return session;
  }

  private static Map<String, Object> dispatchReplyAndDecode(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled, "route must be handled for 0x" + Integer.toHexString(opcode));
    check(sink.size() == 1, "expected 1 reply for 0x" + Integer.toHexString(opcode));
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    check(
        sink.get(0).opcode() == schema.s2cOpcode(),
        "S2C opcode matches schema for 0x" + Integer.toHexString(opcode));
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(schema, sink.get(0).body());
    check(decoded != null, "reply decoded for 0x" + Integer.toHexString(opcode));
    return decoded;
  }

  private static void seedRealInventoryDb(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INT, gold INT)");
    exec(
        db,
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, "
            + "slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
            + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, "
            + "option_choice TEXT, UNIQUE(character_id, tab, slot_index))");
    exec(db, "INSERT INTO game_character VALUES(101, 60, 50000)");
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
            + "option_choice) VALUES"
            + "(101, 1, 7, 9001, 0, 'ITEM_SUMMON_NPC_SCROLL', 1001, 'MIDDLE', 0.0, 5, 0, 2, ''),"
            + "(101, 2, 0, 9002, 0, 'ITEM_PARCEL_BOX', 1002, 'MIDDLE', 0.0, 3, 0, 1, '')");
  }

  private static void testFailClosedAndZeroMutation(Database db) throws Exception {
    seedRealInventoryDb(db);
    Session hero = makeSession(101, "GuardHero");

    long rowsBefore =
        queryLong(db, "SELECT count(*) FROM character_inventory WHERE character_id=101");
    long stackBefore =
        queryLong(
            db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=101");
    check(rowsBefore == 2 && stackBefore == 8, "initial inventory seeded (2 rows, 8 stack)");

    // 1) 0xC82A -> 0x4185 SendParcelBox (explicit target and empty fallback).
    byte[] parcelWithTarget =
        new PacketWriter().bytes(RoleListBuilder.wstr("ReceiverHero")).toByteArray();
    Map<String, Object> parcelTargetReply =
        dispatchReplyAndDecode(
            db, hero, P12InventoryTransformService.OP_SEND_PARCEL_BOX, parcelWithTarget);
    check(
        ((Number) parcelTargetReply.get("Result")).intValue() == 1,
        "0xC82A fail-closed Result==1");
    check(
        "ReceiverHero".equals(parcelTargetReply.get("PlayerId")),
        "0xC82A echoes decoded target PlayerId");

    Map<String, Object> parcelEmptyReply =
        dispatchReplyAndDecode(
            db, hero, P12InventoryTransformService.OP_SEND_PARCEL_BOX, new byte[0]);
    check(
        ((Number) parcelEmptyReply.get("Result")).intValue() == 1,
        "0xC82A empty fail-closed Result==1");
    check(
        "GuardHero".equals(parcelEmptyReply.get("PlayerId")),
        "0xC82A empty falls back to session account");

    // 2) 0xE1A6 -> 0xA0EA RequestExpSupportItem.
    Map<String, Object> expReply =
        dispatchReplyAndDecode(
            db, hero, P12InventoryTransformService.OP_EXP_SUPPORT_ITEM, new byte[0]);
    check(((Number) expReply.get("Result")).intValue() == 1, "0xE1A6 fail-closed Result==1");
    check(
        ((Number) expReply.get("RewardReceivedCount")).intValue() == 0,
        "0xE1A6 RewardReceivedCount==0");
    check(
        ((Number) expReply.get("RewardReceivableCount")).intValue() == 0,
        "0xE1A6 RewardReceivableCount==0 (no hardcoded cap 10)");

    // 3) 0x1926 -> 0xA1CB SummonNpcPrepareByItem with TabIndex=2, SlotIndex=7.
    byte[] prepareBody = new PacketWriter().u32(2).u16(7).toByteArray();
    Map<String, Object> prepareReply =
        dispatchReplyAndDecode(
            db, hero, P12InventoryTransformService.OP_SUMMON_NPC_PREPARE, prepareBody);
    check(((Number) prepareReply.get("Result")).intValue() == 1, "0x1926 fail-closed Result==1");
    check("GuardHero".equals(prepareReply.get("PlayerId")), "0x1926 echoes session PlayerId");
    check(((Number) prepareReply.get("TabIndex")).intValue() == 2, "0x1926 echoes TabIndex==2");
    check(((Number) prepareReply.get("SlotIndex")).intValue() == 7, "0x1926 echoes SlotIndex==7");

    // 4) 0x5018 SummonNpcByItem (stateful_ack: no reply emitted, no inventory_op_5018 written).
    List<Packet> summonSink = new ArrayList<>();
    byte[] summonBody = new PacketWriter().u32(2).u16(7).toByteArray();
    boolean summonHandled =
        P12WaveRouter.dispatch(
            db,
            hero,
            new Packet(P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM, summonBody),
            summonSink::add);
    check(summonHandled, "0x5018 handled==true");
    check(summonSink.isEmpty(), "0x5018 stateful_ack emits no S2C reply");

    P12WaveRouter.flushBatchEngine(db);

    // Case 2: Zero inventory mutation & zero fake progression writes, verified after relogin.
    long rowsAfter =
        queryLong(db, "SELECT count(*) FROM character_inventory WHERE character_id=101");
    long stackAfter =
        queryLong(
            db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=101");
    check(rowsAfter == rowsBefore, "character_inventory row count unchanged");
    check(stackAfter == stackBefore, "character_inventory stack_count sum unchanged");

    long fakeExpRows =
        queryLong(
            db,
            "SELECT count(*) FROM p12_progression_state "
                + "WHERE character_id=101 AND state_key='exp_support_claims'");
    long fakeSummonRows =
        queryLong(
            db,
            "SELECT count(*) FROM p12_progression_state "
                + "WHERE character_id=101 AND state_key='inventory_op_5018'");
    check(fakeExpRows == 0, "no exp_support_claims written to p12_progression_state");
    check(fakeSummonRows == 0, "no inventory_op_5018 written to p12_progression_state");

    // Simulate relogin with a fresh DAO and re-read inventory + progression state.
    P12WaveStateDao freshDao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    check(
        freshDao.loadProgressionLevel(101, "exp_support_claims", 0) == 0,
        "relogin confirms exp_support_claims absent");
    check(
        freshDao.loadProgressionLevel(101, "inventory_op_5018", 0) == 0,
        "relogin confirms inventory_op_5018 absent");
    check(
        queryLong(
                db,
                "SELECT stack_count FROM character_inventory "
                    + "WHERE character_id=101 AND tab=2 AND slot_index=7")
            == 5,
        "relogin confirms summon scroll stack_count still 5");
    check(
        queryLong(
                db,
                "SELECT stack_count FROM character_inventory "
                    + "WHERE character_id=101 AND tab=1 AND slot_index=0")
            == 3,
        "relogin confirms parcel box stack_count still 3");
  }

  private static void testTruncatedAndMalformedPayloads(Database db) throws Exception {
    Session hero = makeSession(101, "GuardHero");
    int[] replyOpcodes = {
      P12InventoryTransformService.OP_SEND_PARCEL_BOX,
      P12InventoryTransformService.OP_EXP_SUPPORT_ITEM,
      P12InventoryTransformService.OP_SUMMON_NPC_PREPARE,
    };
    byte[][] payloads = {
      new byte[0],
      new byte[] {(byte) 0xFF},
      new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF},
      new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF},
      new byte[] {
        (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF,
        (byte) 0xFF
      },
    };

    for (byte[] body : payloads) {
      for (int opcode : replyOpcodes) {
        Map<String, Object> decoded = dispatchReplyAndDecode(db, hero, opcode, body);
        check(
            ((Number) decoded.get("Result")).intValue() == 1,
            "malformed len=" + body.length + " op=0x" + Integer.toHexString(opcode) + " Result==1");
        if (opcode == P12InventoryTransformService.OP_SUMMON_NPC_PREPARE && body.length < 4) {
          check(
              ((Number) decoded.get("TabIndex")).intValue() == 0
                  && ((Number) decoded.get("SlotIndex")).intValue() == 0,
              "short 0x1926 len=" + body.length + " defaults TabIndex/SlotIndex to 0");
        }
      }
      List<Packet> sink = new ArrayList<>();
      boolean handled =
          P12WaveRouter.dispatch(
              db,
              hero,
              new Packet(P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM, body),
              sink::add);
      check(handled, "malformed 0x5018 len=" + body.length + " handled==true");
      check(sink.isEmpty(), "malformed 0x5018 len=" + body.length + " emits no reply");
    }

    P12WaveRouter.flushBatchEngine(db);
    SqliteWriteBatchEngine engine = P12WaveRouter.batchEngineFor(db);
    check(engine != null && engine.errors() == 0L, "shared WAL engine errors()==0L");
    check(
        queryLong(
                db,
                "SELECT count(*) FROM p12_progression_state "
                    + "WHERE state_key IN ('exp_support_claims', 'inventory_op_5018')")
            == 0,
        "no fake progression keys created under malformed fuzz");
  }

  private static void deleteTempDb(Path dir, Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
    Files.deleteIfExists(dir);
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("p12-parcel-exp-summon-");
    Path dbPath = tempDir.resolve("guard.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        testFailClosedAndZeroMutation(db);
        testTruncatedAndMalformedPayloads(db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteTempDb(tempDir, dbPath);
    }
    System.out.println(
        "{\"p12ParcelExpSummonGuardAssertions\":" + CHECKS.get() + ",\"status\":\"PASS\"}");
  }
}
