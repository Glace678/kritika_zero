/* 【模块职责】在全新临时库提供库存、角色和目录样本，不接收或读取真实存档。
 * 【上游入口与下游输出】ZenithLedgerRegression 和属性测试调用实际 P12、P9 业务入口及查询主表。
 * 【线程模型与不变量】每实例独占路径，写服务与事后核对使用不同连接，关闭前等待 WAL 刷盘。
 * 【安全修改指南（供人类与轻量 AI 阅读）】扩充目录样本必须标明是测试数据，勿从机主数据库复制账户或背包。
 */

package org.jfzr.economy.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.session.Session;
import org.jfzr.util.SlotKey;

final class LedgerFixture implements AutoCloseable {
  private static final String STOCK = """
      CREATE TABLE character_inventory (
        id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER REFERENCES game_character(id),
        slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,
        item_serial_hi INTEGER NOT NULL DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER,
        grade TEXT NOT NULL DEFAULT 'MIDDLE',durability REAL NOT NULL DEFAULT 80.25,
        stack_count INTEGER NOT NULL,equipped INTEGER NOT NULL DEFAULT 0,tab INTEGER NOT NULL,
        enhance_level INTEGER NOT NULL DEFAULT 0,expire_time TEXT,option_choice TEXT
      )
      """;
  private static final String CATALOG = """
      CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT NOT NULL,InventoryTab TEXT,
        BindType TEXT DEFAULT 'NONE',MarketCategory TEXT DEFAULT '050200',ItemLevel INTEGER DEFAULT 30,
        Grade TEXT DEFAULT 'MIDDLE',MaxStackCount INTEGER DEFAULT 9999,MaxPossessionLimit INTEGER DEFAULT 29997,
        EquipInfo_EquipPart TEXT,EnhanceInfo_Enable TEXT,UsableInfo_CooldownCategory TEXT,
        UsableInfo_UseEffect TEXT,SellPrice INTEGER,CanSellTotheShop TEXT)
      """;
  static final String MATERIAL = "Material_Accessory_01";
  static final String FOOD = "Pet_Consume_Food";
  final Path directory;
  final Database db;
  final SqliteWriteBatchEngine lane;
  final Connection observer;
  final Session alice = session(1, "LedgerAlice");
  final Session bob = session(2, "LedgerBob");
  final Phase9Endgame marketA;
  final Phase9Endgame marketB;
  private int checks;

  LedgerFixture() throws Exception {
    this(false);
  }

  LedgerFixture(boolean batchWriter) throws Exception {
    directory = Files.createTempDirectory("zenith-isolated-");
    db = new Database(directory.resolve("fixture.db").toString(), SoloBalance.from(new Properties()));
    P12ContentCatalogDao.applyContentSchema(db);
    observer = db.open();
    seed();
    Phase9Endgame.install(db);
    lane = batchWriter ? new SqliteWriteBatchEngine(db, 5, 2) : null;
    Clock clock = Clock.fixed(Instant.ofEpochSecond(1_800_000_000), ZoneOffset.UTC);
    marketA = new Phase9Endgame(db, 1, directory.toString(), clock, lane);
    marketB = new Phase9Endgame(db, 2, directory.toString(), clock, lane);
  }

  private void seed() throws SQLException {
    exec("""
        CREATE TABLE game_character(id INTEGER PRIMARY KEY,name TEXT,account_id INTEGER NOT NULL,
          gold INTEGER NOT NULL,dia INTEGER NOT NULL,updated_at TEXT)
        """);
    exec("""
        INSERT INTO game_character(id,name,account_id,gold,dia) VALUES
          (1,'LedgerAlice',101,1000000,10000),(2,'LedgerBob',102,1000000,10000),(3,'Other',103,0,0)
        """);
    exec(STOCK);
    exec("CREATE UNIQUE INDEX occupied ON character_inventory(character_id,tab,slot_index) WHERE equipped=0");
    exec("""
        CREATE TABLE solo_enhance_blessing(instance_id INTEGER PRIMARY KEY
          REFERENCES character_inventory(id) ON DELETE CASCADE,character_id INTEGER NOT NULL,
          misses INTEGER NOT NULL CHECK(misses BETWEEN 0 AND 10))
        """);
    exec(CATALOG);
    exec("""
        INSERT INTO ItemInfo(row_id,Id,InventoryTab) VALUES
          (1,'Material_Accessory_01','MATERIAL_TAB'),(2,'Potion','CONSUME_TAB'),
          (3,'Blade','EQUIPMENT_TAB'),(4,'Event_Bind_EnhanceStone','MATERIAL_TAB'),
          (5,'Pet_Consume_Food','PET_CONSUME_TAB')
        """);
    exec("UPDATE ItemInfo SET EquipInfo_EquipPart='MAIN_WEAPON',EnhanceInfo_Enable='true' WHERE row_id=3");
    exec("""
        UPDATE ItemInfo SET UsableInfo_CooldownCategory='PET_Food',UsableInfo_UseEffect='RESTORE_DURABILITY'
        WHERE row_id=5
        """);
    exec("""
        INSERT INTO p12_content_item_price(item_id,source_xml,grade,item_level,sell_price,buy_price,can_sell)
        VALUES ('Potion','fixture.xml','LOW',1,250,1000,1)
        """);
    exec("""
        INSERT INTO p12_content_shop_item(shop_entry_id,shop_id,output_item_id,category,price,stack_count,source_xml)
        VALUES ('local:1','fixture','Potion','ITEM',1000,1,'fixture.xml'),
               ('pet:47','fixture','P12_Pet_47','PET',500,1,'fixture.xml')
        """);
  }

  long insert(int owner, int tab, int slot, long uid, int catalog, int qty) throws SQLException {
    return value("""
        INSERT INTO character_inventory(character_id,tab,slot_index,slot_key,item_serial,item_serial_hi,
          item_id,item_row_id,stack_count)
        SELECT ?,?,?,?,?,?,Id,row_id,? FROM ItemInfo WHERE row_id=? RETURNING id
        """, owner, tab, slot, SlotKey.of(slot), uid & 0xFFFFFFFFL, uid >>> 32, qty, catalog);
  }

  void exec(String sql, Object... parameters) throws SQLException {
    UnifiedGameLedgerRepository.update(observer, sql, parameters);
  }

  long value(String sql, Object... parameters) throws SQLException {
    return UnifiedGameLedgerRepository.scalar(observer, sql, parameters);
  }

  void check(boolean ok, String detail) {
    if (!ok) {
      throw new AssertionError(detail);
    }
    checks++;
  }

  int checks() {
    return checks;
  }

  void wallet(int owner, long gold, long dia) throws SQLException {
    check(value("SELECT count(*) FROM game_character WHERE id=? AND gold=? AND dia=?", owner, gold, dia) == 1,
        "wallet " + owner + " expected gold=" + gold + " dia=" + dia);
  }

  private static Session session(int id, String name) {
    Session session = new Session("ledger-" + id, null, null);
    session.account(name);
    session.characterId(id);
    session.playerSerial(id + 500);
    return session;
  }

  Map<String, Object> dispatch(Session session, int opcode, byte[] body) {
    List<Packet> responses = new ArrayList<>();
    if (!P12WaveRouter.dispatch(db, session, new Packet(opcode, body), responses::add)) {
      throw new AssertionError("P12 route inactive " + opcode);
    }
    if (responses.isEmpty()) {
      return Map.of();
    }
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), responses.getFirst().body());
  }

  int result(Session session, int opcode, byte[] body) {
    var response = dispatch(session, opcode, body);
    return ((Number) response.get("Result")).intValue();
  }

  static byte[] ints(int... values) {
    var writer = new PacketWriter();
    for (int value : values) {
      writer.u32(value);
    }
    return writer.toByteArray();
  }

  static byte[] sale(int tab, int slot, int quantity, int repeats) {
    var writer = new PacketWriter().u32(0x12345678)
        .u16(OpcodeHash.hash16("Items")).u16(P12BinaryWireCodec.ARRAY_TYPE_TAG).u32(repeats);
    int element = OpcodeHash.hash16("Apple::Protocol::ToServer::ShopSystem::SellItems::Item");
    for (int i = 0; i < repeats; i++) {
      writer.u16(P12BinaryWireCodec.itemTag16(i)).u16(element).u32(tab).u32(slot).u32(quantity);
    }
    return writer.toByteArray();
  }

  private static final java.util.concurrent.atomic.AtomicInteger NEXT_SEQ =
      new java.util.concurrent.atomic.AtomicInteger(1);

  static Packet signed(int opcode, byte[] body) {
    return signed(opcode, body, NEXT_SEQ.getAndIncrement() & 0xFF);
  }

  static Packet signed(int opcode, byte[] body, int seq) {
    int seqByte = seq & 0xFF;
    byte[] wire = Arrays.copyOf(body, body.length + 3);
    wire[body.length] = (byte) seqByte;
    byte[] frame = new PacketWriter().u16(FrameCodec.HEADER_LEN + wire.length)
        .u16(FrameCodec.HASH_NETSTREAM).u16(opcode).bytes(body).u8(seqByte).toByteArray();
    int crc = 0;
    for (byte part : frame) {
      crc ^= (part & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = (crc << 1 ^ ((crc & 32768) == 0 ? 0 : 0x8005)) & 65535;
      }
    }
    wire[wire.length - 2] = (byte) (crc >>> 8);
    wire[wire.length - 1] = (byte) crc;
    return new Packet(opcode, wire);
  }

  int market(Phase9Endgame actor, int opcode, Object... args) throws Exception {
    var shape = Phase9Wire.shapes().stream().filter(entry -> entry.opcode() == opcode).findFirst().orElseThrow();
    var payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(args)));
    Packet reply = Phase9GameplayRouter.dispatch(actor, signed(opcode, payload), null, 1, System.nanoTime());
    if (reply == null || reply.opcode() != shape.response()) {
      throw new AssertionError("P9 response mismatch");
    }
    return reply.body()[0];
  }

  void audit() throws SQLException {
    check(value("""
        SELECT count(*) FROM (
          SELECT tx_id,pair_no FROM economy_double_entry_journal GROUP BY tx_id,pair_no
          HAVING count(*)<>2 OR sum(delta_amount)<>0 OR count(DISTINCT asset_type)<>1
            OR count(DISTINCT item_uid)<>1 OR count(DISTINCT source_account)<>1
            OR count(DISTINCT sink_account)<>1 OR sum(side)<>0
        )
        """) == 0, "unbalanced journal");
    check(value("SELECT count(*) FROM pragma_foreign_key_check") == 0, "foreign keys");
    check(value("""
        SELECT count(*) FROM (
          SELECT uid FROM (
            SELECT coalesce(nullif((item_serial_hi<<32) | (item_serial & 4294967295),0),id) uid
            FROM character_inventory UNION ALL SELECT item_uid FROM economy_auction_escrow
          ) GROUP BY uid HAVING count(*)<>1 OR uid=0
        )
        """) == 0, "UID multiplicity");
    check(value("SELECT count(*) FROM character_inventory WHERE slot_index<0 OR stack_count<1") == 0,
        "reserved slots leaked");
    check(value("""
        SELECT count(*) FROM economy_ledger_tx t
        WHERE NOT EXISTS(SELECT 1 FROM economy_double_entry_journal j WHERE j.tx_id=t.tx_id)
        """) == 0, "empty settlement");
    check(value("""
        SELECT count(*) FROM economy_cash_escrow e
        LEFT JOIN p12_cash_exchange_order o ON e.order_id=o.order_id AND e.seller=o.character_id
        WHERE o.order_id IS NULL OR o.status!='LISTED' OR e.gold!=o.gold_amount
        """) == 0, "unbacked exchange order");
  }

  @Override
  public void close() throws Exception {
    P12WaveRouter.shutdownBatchEngine(db);
    P12EconomyService.clearArbitrageCache(db);
    if (lane != null) {
      lane.close();
    }
    observer.close();
    db.close();
  }
}
