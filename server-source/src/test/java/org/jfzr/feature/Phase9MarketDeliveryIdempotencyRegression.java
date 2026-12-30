// 【模块职责】回归验证市场购买真实背包/邮件发货、确定性幂等防重放、价格溢出守卫与旧库回退封堵。
// 【上下游】在独立临时 SQLite 库中调用 Phase9GameplayRouter、Phase9MarketActivities 与 MailService 并校验账目与库存。
// 【线程模型与不变量】所有购买与邮件回退均在同一事务内原子提交，p9_goods 增量必须为 0，不触碰外部存档。
// 【修改后的验证入口】运行 python3 server-source/build.py 后编译并执行 org.jfzr.feature.Phase9MarketDeliveryIdempotencyRegression。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.economy.MailService;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.util.SlotKey;

public final class Phase9MarketDeliveryIdempotencyRegression {
  private static final long BASE_EPOCH_SEC = 1_750_000_000L;
  private static int assertions;

  private static final class MutableClock extends Clock {
    long sec = BASE_EPOCH_SEC;

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(instant(), zone);
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochSecond(sec);
    }
  }

  private Phase9MarketDeliveryIdempotencyRegression() {}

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
    return new PacketReader(reply.body()).u32();
  }

  private static Database openFullDb(Path dbPath) throws Exception {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    EquipmentMigration.apply(db);
    try (Connection conn = db.open()) {
      MailService.ensureSchema(conn);
    }
    Phase9Endgame.install(db);
    seedCatalogAndCharacters(db);
    return db;
  }

  private static void seedCatalogAndCharacters(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO account(id,login,password_hash) VALUES (1,'buyer1',''),(2,'buyer2','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES "
              + "(1,1,0,'BuyerOne',1,70,1000),(2,2,0,'BuyerTwo',2,70,1000)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map ("
              + "tab_value INTEGER PRIMARY KEY, code TEXT, scope TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO inventory_tab_map VALUES "
              + "(0,'EQUIPMENT_TAB','ROLE'),(1,'CONSUME_TAB','ROLE'),(2,'QUEST_TAB','ROLE'),"
              + "(3,'MATERIAL_TAB','ROLE'),(4,'AVATAR_TAB','ROLE')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion ("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo ("
              + "src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)");
      st.execute(
          "INSERT INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml', 1, 32, 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INTEGER, "
              + "MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL, "
              + "MarketCategory TEXT, ItemLevel INTEGER, BindType TEXT)");
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,InventoryTab,MaxStackCount,MaxPossessionLimit,Grade,"
              + "EquipInfo_MaxDurability,MarketCategory,ItemLevel,BindType) VALUES "
              + "(1001,'Material_Test_Ore','MATERIAL_TAB',999,0,'MIDDLE',0.0,'050200',10,'NONE'),"
              + "(1002,'Material_Filler','MATERIAL_TAB',1,0,'LOW',0.0,'050200',1,'NONE')");
    }
  }

  private static void testProbe3RealInventoryDelivery(Path dir) throws Exception {
    MutableClock clock = new MutableClock();
    long epoch = clock.sec / 1800L;
    long oid = epoch * 100L + 1L;
    try (Database db = openFullDb(dir.resolve("probe3.db"))) {
      exec(
          db,
          "INSERT INTO p9_market(oid,epoch,item,price,stock) VALUES (?,?,?,?,?)",
          oid,
          epoch,
          "Material_Test_Ore",
          51L,
          10);
      Phase9Endgame buyer = new Phase9Endgame(db, 1L, dir.toString(), clock);
      long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=1");
      Packet reply = Phase9GameplayRouter.dispatch(buyer, wirePacket(0x3356, oid, 1), null, 1, 1L);
      check(reply != null && reply.opcode() == 0x5380 && status(reply) == 0L, "PROBE3 buy ok");
      long goldAfter = scalar(db, "SELECT gold FROM game_character WHERE id=1");
      check(goldAfter - goldBefore == -51L, "PROBE3 goldDelta == -51");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory "
                      + "WHERE character_id=1 AND item_id='Material_Test_Ore'")
              == 1L,
          "PROBE3 character_inventory received Material_Test_Ore x1");
      check(
          scalar(db, "SELECT count(*) FROM p9_goods WHERE owner=1 AND item='Material_Test_Ore'")
              == 0L,
          "PROBE3 p9_goods delta == 0");
      check(scalar(db, "SELECT stock FROM p9_market WHERE oid=?", oid) == 9L, "PROBE3 stock -1");
    }
  }

  private static void testFullBagFallbackToMailAndClaim(Path dir) throws Exception {
    MutableClock clock = new MutableClock();
    long epoch = clock.sec / 1800L;
    long oid = epoch * 100L + 2L;
    try (Database db = openFullDb(dir.resolve("fullbag.db"))) {
      exec(
          db,
          "INSERT INTO p9_market(oid,epoch,item,price,stock) VALUES (?,?,?,?,?)",
          oid,
          epoch,
          "Material_Test_Ore",
          51L,
          5);
      int cap;
      try (Connection conn = db.open()) {
        cap = InventoryCapacityDao.capacity(conn, 1L, 3);
      }
      for (int slot = 0; slot < cap; slot++) {
        exec(
            db,
            "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
                + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
                + "VALUES (?,?,?,?,0,'Material_Filler',1002,'LOW',0.0,1,0,3)",
            1L,
            SlotKey.of(slot),
            slot,
            50_000L + slot);
      }
      Phase9Endgame buyer = new Phase9Endgame(db, 1L, dir.toString(), clock);
      Packet reply = Phase9GameplayRouter.dispatch(buyer, wirePacket(0x3356, oid, 1), null, 1, 2L);
      check(reply != null && status(reply) == 0L, "full-bag buy succeeds via mail fallback");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 949L, "full-bag gold -51");
      check(scalar(db, "SELECT count(*) FROM p9_goods WHERE owner=1") == 0L, "full-bag p9_goods=0");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM character_inventory "
                      + "WHERE character_id=1 AND item_id='Material_Test_Ore'")
              == 0L,
          "full-bag inventory unchanged before mail claim");
      long mailId =
          scalar(
              db,
              "SELECT id FROM track2_mail WHERE owner=1 AND item='Material_Test_Ore' AND quantity=1");
      check(mailId > 0L, "full-bag created system mail");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM mail_attachments "
                      + "WHERE mail_id=? AND item_id='Material_Test_Ore' AND stack_count=1 AND state='HELD'",
                  mailId)
              == 1L,
          "full-bag mail attachment HELD");

      exec(
          db,
          "DELETE FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=0");
      new MailService(db).claim(1L, mailId);
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory "
                      + "WHERE character_id=1 AND item_id='Material_Test_Ore'")
              == 1L,
          "claimed mail delivered Material_Test_Ore x1 to inventory");
      check(
          scalar(db, "SELECT count(*) FROM mail_attachments WHERE mail_id=? AND state='CLAIMED'", mailId)
              == 1L,
          "mail attachment marked CLAIMED");
    }
  }

  private static void testDeterministicIdempotencyAndReplayProtection(Path dir) throws Exception {
    MutableClock clock = new MutableClock();
    long epoch = clock.sec / 1800L;
    long oid = epoch * 100L + 3L;
    try (Database db = openFullDb(dir.resolve("idempotency.db"))) {
      exec(
          db,
          "INSERT INTO p9_market(oid,epoch,item,price,stock) VALUES (?,?,?,?,?)",
          oid,
          epoch,
          "Material_Test_Ore",
          51L,
          10);
      Phase9Endgame buyer1 = new Phase9Endgame(db, 1L, dir.toString(), clock);
      Phase9Endgame buyer2 = new Phase9Endgame(db, 2L, dir.toString(), clock);

      Packet first = Phase9GameplayRouter.dispatch(buyer1, wirePacket(0x3356, oid, 1), null, 1, 3L);
      check(first != null && status(first) == 0L, "first buy succeeds");

      // Immediate retry in same bucket must be rejected without double debit
      Packet retry = Phase9GameplayRouter.dispatch(buyer1, wirePacket(0x3356, oid, 1), null, 1, 4L);
      check(retry != null && status(retry) == 1L, "duplicate buy in same bucket rejected");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 949L, "no double gold debit");
      check(scalar(db, "SELECT stock FROM p9_market WHERE oid=?", oid) == 9L, "no double stock cut");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory "
                      + "WHERE character_id=1 AND item_id='Material_Test_Ore'")
              == 1L,
          "no double inventory delivery");

      // Different character in same bucket succeeds
      Packet other = Phase9GameplayRouter.dispatch(buyer2, wirePacket(0x3356, oid, 1), null, 2, 5L);
      check(other != null && status(other) == 0L, "other character buy succeeds in same bucket");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 949L, "buyer2 debited once");

      // Same character after idempotency bucket advances succeeds
      clock.sec += Phase9MarketActivities.ONLINE_IDEMPOTENCY_BUCKET_SECONDS;
      Packet nextWindow =
          Phase9GameplayRouter.dispatch(buyer1, wirePacket(0x3356, oid, 1), null, 1, 6L);
      check(nextWindow != null && status(nextWindow) == 0L, "buy succeeds after bucket advances");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 898L, "second window debit");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory "
                      + "WHERE character_id=1 AND item_id='Material_Test_Ore'")
              == 2L,
          "inventory now has 2 units");
    }
  }

  private static void testPriceAndQtyOverflowGuards(Path dir) throws Exception {
    MutableClock clock = new MutableClock();
    long epoch = clock.sec / 1800L;
    long overflowOid = epoch * 100L + 4L;
    try (Database db = openFullDb(dir.resolve("guards.db"))) {
      exec(
          db,
          "INSERT INTO p9_market(oid,epoch,item,price,stock) VALUES (?,?,?,?,?)",
          overflowOid,
          epoch,
          "Material_Test_Ore",
          1_500_000_000L,
          10);
      Phase9Endgame buyer = new Phase9Endgame(db, 1L, dir.toString(), clock);
      check(
          status(Phase9GameplayRouter.dispatch(buyer, wirePacket(0x3356, overflowOid, 0), null, 1, 7L))
              == 1L,
          "qty == 0 rejected");
      check(
          status(Phase9GameplayRouter.dispatch(buyer, wirePacket(0x3356, overflowOid, 2), null, 1, 8L))
              == 1L,
          "unitPrice * qty overflow rejected");
      check(
          status(Phase9GameplayRouter.dispatch(buyer, wirePacket(0x3356, overflowOid, 13), null, 1, 9L))
              == 1L,
          "qty > 12 rejected");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 1000L, "gold untouched");
      check(scalar(db, "SELECT stock FROM p9_market WHERE oid=?", overflowOid) == 10L, "stock untouched");
    }
  }

  private static void testLegacyFallbackNoP9GoodsSink(Path dir) throws Exception {
    MutableClock clock = new MutableClock();
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dir.resolve("legacy.db").toString(), SoloBalance.from(props))) {
      db.applySchema();
      Phase9Endgame.install(db);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("INSERT INTO account(id,login,password_hash) VALUES (1,'s',''),(2,'b','')");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES "
                + "(1,1,0,'Seller',1,70,1000),(2,2,0,'Buyer',2,70,1000)");
        // Legacy character_inventory without item_serial_hi / slot_key / item_row_id -> usesStock() == false
        st.execute(
            "CREATE TABLE character_inventory("
                + "id INTEGER PRIMARY KEY, character_id INTEGER, item_id TEXT, stack_count INTEGER, "
                + "slot_index INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER DEFAULT 3, "
                + "enhance_level INTEGER DEFAULT 0, expire_time TEXT, option_choice TEXT)");
        st.execute(
            "CREATE TABLE ItemInfo("
                + "row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, "
                + "MarketCategory TEXT, ItemLevel INTEGER, Grade TEXT)");
        st.execute(
            "INSERT INTO ItemInfo VALUES (1,'Material_Test_Ore','NONE','MATERIAL_TAB','050200',10,'MIDDLE')");
        st.execute(
            "INSERT INTO character_inventory(id,character_id,item_id,stack_count,slot_index,tab) "
                + "VALUES (1,1,'Material_Test_Ore',5,0,3)");
      }
      Phase9Endgame seller = new Phase9Endgame(db, 1L, dir.toString(), clock);
      Phase9Endgame buyer = new Phase9Endgame(db, 2L, dir.toString(), clock);

      // Register 3 units on legacy p9_trades
      Packet reg =
          Phase9GameplayRouter.dispatch(
              seller, wirePacket(0x7373, "Ore", 3, 0, 50L, 0, 3), null, 1, 10L);
      check(reg != null && status(reg) == 0L, "legacy register ok");
      long oid = scalar(db, "SELECT oid FROM p9_trades WHERE owner=1");

      // Buy 2 units via legacy fallback
      Packet buy =
          Phase9GameplayRouter.dispatch(buyer, wirePacket(0x3356, -oid, 2), null, 2, 11L);
      check(buy != null && status(buy) == 0L, "legacy buy ok");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory "
                      + "WHERE character_id=2 AND item_id='Material_Test_Ore'")
              == 2L,
          "legacy buy delivered to buyer character_inventory");
      check(scalar(db, "SELECT count(*) FROM p9_goods") == 0L, "legacy buy p9_goods == 0");

      // Cancel remaining 1 unit via legacy fallback
      Packet cancel =
          Phase9GameplayRouter.dispatch(seller, wirePacket(0x9E6C, -oid), null, 1, 12L);
      check(cancel != null && status(cancel) == 0L, "legacy cancel ok");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory "
                      + "WHERE character_id=1 AND item_id='Material_Test_Ore'")
              == 3L,
          "legacy cancel returned to seller character_inventory");
      check(scalar(db, "SELECT count(*) FROM p9_goods") == 0L, "legacy cancel p9_goods == 0");
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p9-market-delivery-idem-");
    testProbe3RealInventoryDelivery(dir);
    testFullBagFallbackToMailAndClaim(dir);
    testDeterministicIdempotencyAndReplayProtection(dir);
    testPriceAndQtyOverflowGuards(dir);
    testLegacyFallbackNoP9GoodsSink(dir);
    System.out.println(
        "PASS: Phase9MarketDeliveryIdempotencyRegression assertions=" + assertions);
  }
}
