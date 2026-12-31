// 【模块职责】回归验证 AuctionMarket.entry 对实例级 is_bound=1 绑定材料的 0x7373 上架拦截与正常材料成交。
// 【上下游】在独立临时 SQLite 库中通过 Phase9GameplayRouter 派发 0x7373/0x3356 报文，核对库存、托管与旧表。
// 【线程模型与不变量】单线程固定时钟临时库测试；受拒上架不得扣减库存或写入挂牌，无 is_bound 列旧表须兼容。
// 【修改后的验证入口】运行 python3 server-source/build.py 后编译并执行 org.jfzr.hardening.L145AuctionBoundItemGuardTest。
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.util.SlotKey;

public final class L145AuctionBoundItemGuardTest {
  private static final long FIXED_EPOCH_SEC = 1_755_000_000L;
  private static int assertions;

  private L145AuctionBoundItemGuardTest() {}

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void exec(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static Packet wirePacket(int opcode, Object... fields) {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(s -> s.opcode() == opcode)
            .findFirst()
            .orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + body.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(opcode);
    for (byte v : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (v & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    body[body.length - 2] = (byte) (crc >>> 8);
    body[body.length - 1] = (byte) crc;
    return new Packet(opcode, body);
  }

  private static long status(Packet reply) {
    check(reply != null, "reply packet must not be null");
    return new PacketReader(reply.body()).u32();
  }

  private static Database openDb(Path dbPath, boolean includeIsBoundColumn) throws Exception {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    Phase9Endgame.install(db);
    try (Connection conn = db.open()) {
      MailService.ensureSchema(conn);
    }
    seedSchema(db, includeIsBoundColumn);
    return db;
  }

  private static void seedSchema(Database db, boolean includeIsBoundColumn) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES (1,'seller',''),(2,'buyer','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES "
              + "(1,1,0,'SellerOne',1,70,10000),(2,2,0,'BuyerOne',2,70,10000)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map ("
              + "tab_value INTEGER PRIMARY KEY, code TEXT, scope TEXT DEFAULT 'ROLE')");
      st.execute(
          "INSERT OR IGNORE INTO inventory_tab_map(tab_value,code,scope) VALUES "
              + "(0,'EQUIPMENT_TAB','ROLE'),(3,'MATERIAL_TAB','ROLE')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion ("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo ("
              + "src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml',1,32,0)");
      st.execute("DROP TABLE IF EXISTS character_inventory");
      String boundCol = includeIsBoundColumn ? ", is_bound INTEGER NOT NULL DEFAULT 0" : "";
      st.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
              + " item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0,"
              + " item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
              + " grade TEXT DEFAULT 'MIDDLE', durability REAL DEFAULT 100.0,"
              + " stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0,"
              + " tab INTEGER NOT NULL DEFAULT 3, enhance_level INTEGER DEFAULT 0,"
              + " option_choice TEXT, expire_time TEXT"
              + boundCol
              + ")");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT,"
              + " MarketCategory TEXT, ItemLevel INTEGER, Grade TEXT, MaxStackCount INTEGER,"
              + " MaxPossessionLimit INTEGER, EquipInfo_MaxDurability REAL)");
      st.execute(
          "INSERT INTO ItemInfo VALUES "
              + "(1001,'Material_Bound_Ore','NONE','MATERIAL_TAB','050200',10,'MIDDLE',99,0,100.0)");
    }
  }

  private static void insertMaterial(
      Database db, long owner, int slot, long serial, int qty, int equipped, String expire, int bound)
      throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,"
            + "tab,enhance_level,option_choice,expire_time,is_bound) "
            + "VALUES (?,?,?,?,0,'Material_Bound_Ore',1001,'MIDDLE',100.0,?,?,3,0,NULL,?,?)",
        owner, SlotKey.of(slot), slot, serial, qty, equipped, expire, bound);
  }

  private static void verifyEscrowPath(Path dir, Clock clock) throws Exception {
    try (Database db = openDb(dir.resolve("escrow.db"), true)) {
      insertMaterial(db, 1L, 0, 81001L, 5, 0, null, 1);
      insertMaterial(db, 1L, 1, 81002L, 5, 0, null, 0);
      insertMaterial(db, 1L, 2, 81003L, 3, 1, null, 0);
      insertMaterial(db, 1L, 3, 81004L, 3, 0, "2099-01-01 00:00:00", 0);

      Phase9Endgame seller = new Phase9Endgame(db, 1L, dir.toString(), clock);
      Phase9Endgame buyer = new Phase9Endgame(db, 2L, dir.toString(), clock);

      // is_bound=1 material must be rejected without inventory deduction or listing creation
      Packet rBound =
          Phase9GameplayRouter.dispatch(
              seller, wirePacket(0x7373, "Material_Bound_Ore", 3, 0, 200L, 0, 2), null, 1, 1L);
      check(rBound.opcode() == 0x2887 && status(rBound) != 0L, "escrow rejects is_bound=1 material");
      check(
          scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND slot_index=0")
              == 5L,
          "escrow is_bound=1 inventory unchanged");
      check(scalar(db, "SELECT count(*) FROM p9_trades") == 0L, "escrow is_bound=1 no p9_trades row");

      // equipped=1 and expire_time!=NULL remain rejected
      Packet rEquipped =
          Phase9GameplayRouter.dispatch(
              seller, wirePacket(0x7373, "Material_Bound_Ore", 3, 2, 200L, 0, 1), null, 1, 2L);
      check(status(rEquipped) != 0L, "escrow rejects equipped=1 material");
      Packet rTimed =
          Phase9GameplayRouter.dispatch(
              seller, wirePacket(0x7373, "Material_Bound_Ore", 3, 3, 200L, 0, 1), null, 1, 3L);
      check(status(rTimed) != 0L, "escrow rejects expire_time!=NULL material");

      // is_bound=0 normal material can be listed and bought
      Packet rOk =
          Phase9GameplayRouter.dispatch(
              seller, wirePacket(0x7373, "Material_Bound_Ore", 3, 1, 200L, 0, 2), null, 1, 4L);
      check(rOk.opcode() == 0x2887 && status(rOk) == 0L, "escrow allows is_bound=0 material");
      check(
          scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND slot_index=1")
              == 3L,
          "escrow deducts listed is_bound=0 quantity");
      long oid = scalar(db, "SELECT oid FROM p9_trades WHERE owner=1");
      check(oid > 0L, "escrow created p9_trades listing");

      Packet rBuy =
          Phase9GameplayRouter.dispatch(buyer, wirePacket(0x3356, -oid, 2), null, 2, 5L);
      check(rBuy.opcode() == 0x5380 && status(rBuy) == 0L, "escrow buyer purchases normal material");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory "
                      + "WHERE character_id=2 AND item_id='Material_Bound_Ore'")
              == 2L,
          "escrow buyer receives purchased material");
    }
  }

  private static void verifyLegacyPath(Path dir, Clock clock) throws Exception {
    String prev = System.getProperty("jfzr.ledger.legacyFallback");
    System.setProperty("jfzr.ledger.legacyFallback", "true");
    try (Database db = openDb(dir.resolve("legacy.db"), true)) {
      insertMaterial(db, 1L, 0, 82001L, 4, 0, null, 1);
      insertMaterial(db, 1L, 1, 82002L, 4, 0, null, 0);

      Phase9Endgame seller = new Phase9Endgame(db, 1L, dir.toString(), clock);
      Phase9Endgame buyer = new Phase9Endgame(db, 2L, dir.toString(), clock);

      Packet rBound =
          Phase9GameplayRouter.dispatch(
              seller, wirePacket(0x7373, "Material_Bound_Ore", 3, 0, 150L, 0, 2), null, 1, 10L);
      check(rBound.opcode() == 0x2887 && status(rBound) != 0L, "legacy rejects is_bound=1 material");
      check(
          scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND slot_index=0")
              == 4L,
          "legacy is_bound=1 inventory unchanged");
      check(scalar(db, "SELECT count(*) FROM p9_trades") == 0L, "legacy is_bound=1 no p9_trades row");

      Packet rOk =
          Phase9GameplayRouter.dispatch(
              seller, wirePacket(0x7373, "Material_Bound_Ore", 3, 1, 150L, 0, 2), null, 1, 11L);
      check(rOk.opcode() == 0x2887 && status(rOk) == 0L, "legacy allows is_bound=0 material");
      long oid = scalar(db, "SELECT oid FROM p9_trades WHERE owner=1");
      check(oid > 0L, "legacy created p9_trades listing");

      Packet rBuy =
          Phase9GameplayRouter.dispatch(buyer, wirePacket(0x3356, -oid, 2), null, 2, 12L);
      check(rBuy.opcode() == 0x5380 && status(rBuy) == 0L, "legacy buyer purchases normal material");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory "
                      + "WHERE character_id=2 AND item_id='Material_Bound_Ore'")
              == 2L,
          "legacy buyer receives purchased material");
    } finally {
      if (prev == null) {
        System.clearProperty("jfzr.ledger.legacyFallback");
      } else {
        System.setProperty("jfzr.ledger.legacyFallback", prev);
      }
    }
  }

  private static void verifyMissingIsBoundColumnCompat(Path dir, Clock clock) throws Exception {
    try (Database db = openDb(dir.resolve("no-bound-col.db"), false)) {
      exec(
          db,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,"
              + "tab,enhance_level,option_choice,expire_time) "
              + "VALUES (1,?,0,83001,0,'Material_Bound_Ore',1001,'MIDDLE',100.0,3,0,3,0,NULL,NULL)",
          SlotKey.of(0));
      Phase9Endgame seller = new Phase9Endgame(db, 1L, dir.toString(), clock);
      Packet rOk =
          Phase9GameplayRouter.dispatch(
              seller, wirePacket(0x7373, "Material_Bound_Ore", 3, 0, 100L, 0, 1), null, 1, 20L);
      check(
          rOk.opcode() == 0x2887 && status(rOk) == 0L,
          "minimal schema without is_bound column still lists material");
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l145-auction-bound-guard-");
    Clock clock = Clock.fixed(Instant.ofEpochSecond(FIXED_EPOCH_SEC), ZoneOffset.UTC);
    verifyEscrowPath(dir, clock);
    verifyLegacyPath(dir, clock);
    verifyMissingIsBoundColumnCompat(dir, clock);
    System.out.println("PASS L145AuctionBoundItemGuardTest assertions=" + assertions);
  }
}
