// 【模块职责】回归验证市场购买在超过 ItemInfo.MaxPossessionLimit 时直接拒绝且不转邮，同时保留满包无上限商品转邮。
// 【上下游】在独立临时 SQLite 库中调用 Phase9MarketActivities.buyOnline、Phase9GameplayRouter 与 MailService 并校验账目、库存与邮件。
// 【线程模型与不变量】所有超限购买必须整事务回滚（金币、市场库存、订单与邮件均零变更）；满包未超限仍走托管邮件。
// 【修改后的验证入口】运行 python3 server-source/build.py 后编译并执行 org.jfzr.feature.Phase9MarketMaxPossessionLimitRegression。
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

public final class Phase9MarketMaxPossessionLimitRegression {
  private static final long BASE_EPOCH_SEC = 1_760_000_000L;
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

  private Phase9MarketMaxPossessionLimitRegression() {}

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

  private static Database openTestDb(Path dbPath) throws Exception {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    EquipmentMigration.apply(db);
    try (Connection conn = db.open()) {
      MailService.ensureSchema(conn);
    }
    Phase9Endgame.install(db);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES (1,'buyer1','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
              + "VALUES (1,1,0,'BuyerOne',1,70,5000)");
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
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml', 1, 4, 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INTEGER, "
              + "MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL, "
              + "MarketCategory TEXT, ItemLevel INTEGER, BindType TEXT)");
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,InventoryTab,MaxStackCount,MaxPossessionLimit,Grade,"
              + "EquipInfo_MaxDurability,MarketCategory,ItemLevel,BindType) VALUES "
              + "(2001,'Material_Unique_Relic','MATERIAL_TAB',1,1,'RARE',0.0,'050200',70,'NONE'),"
              + "(2002,'Material_Pair_Relic','MATERIAL_TAB',1,2,'RARE',0.0,'050200',70,'NONE'),"
              + "(2003,'Material_Unlimited_Ore','MATERIAL_TAB',999,0,'MIDDLE',0.0,'050200',10,'NONE'),"
              + "(2004,'Material_Filler','MATERIAL_TAB',1,0,'LOW',0.0,'050200',1,'NONE')");
    }
    return db;
  }

  private static void fillMaterialTab(Database db, long owner) throws Exception {
    int cap;
    try (Connection conn = db.open()) {
      cap = InventoryCapacityDao.capacity(conn, owner, 3);
    }
    for (int slot = 0; slot < cap; slot++) {
      exec(
          db,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
              + "VALUES (?,?,?,?,0,'Material_Filler',2004,'LOW',0.0,1,0,3)",
          owner,
          SlotKey.of(slot),
          slot,
          80_000L + slot);
    }
  }

  private static void testLimitOneSecondBuyRejectedNoMail(Path dir) throws Exception {
    MutableClock clock = new MutableClock();
    long epoch = clock.sec / 1800L;
    long oid = epoch * 100L + 11L;
    try (Database db = openTestDb(dir.resolve("limit-one.db"))) {
      exec(
          db,
          "INSERT INTO p9_market(oid,epoch,item,price,stock) VALUES (?,?,?,?,?)",
          oid,
          epoch,
          "Material_Unique_Relic",
          120L,
          5);
      Phase9Endgame buyer = new Phase9Endgame(db, 1L, dir.toString(), clock);

      // First purchase succeeds directly into character_inventory
      Phase9MarketActivities.buyOnline(buyer, oid, 1);
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 4880L, "1st buy gold -120");
      check(scalar(db, "SELECT stock FROM p9_market WHERE oid=?", oid) == 4L, "1st buy stock -1");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory "
                      + "WHERE character_id=1 AND item_id='Material_Unique_Relic'")
              == 1L,
          "1st buy delivered to inventory");
      check(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=1") == 0L, "1st buy 0 mails");

      // Advance idempotency window; second purchase must be rejected without gold/stock/mail change
      clock.sec += Phase9MarketActivities.ONLINE_IDEMPOTENCY_BUCKET_SECONDS;
      long ordersBefore = scalar(db, "SELECT count(*) FROM p9_orders WHERE owner=1");
      boolean rejected = false;
      try {
        Phase9MarketActivities.buyOnline(buyer, oid, 1);
      } catch (IllegalArgumentException expected) {
        rejected = expected.getMessage() != null
            && expected.getMessage().contains("MAX_POSSESSION_LIMIT_EXCEEDED");
      }
      check(rejected, "2nd buyOnline rejected with MAX_POSSESSION_LIMIT_EXCEEDED");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 4880L, "2nd buy gold unchanged");
      check(scalar(db, "SELECT stock FROM p9_market WHERE oid=?", oid) == 4L, "2nd buy stock unchanged");
      check(
          scalar(db, "SELECT count(*) FROM p9_orders WHERE owner=1") == ordersBefore,
          "2nd buy p9_orders rolled back");
      check(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=1") == 0L, "2nd buy 0 mails");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory "
                      + "WHERE character_id=1 AND item_id='Material_Unique_Relic'")
              == 1L,
          "inventory still holds exactly 1 Material_Unique_Relic");

      // Wire 0x3356 dispatch also rejects cleanly with status=1 and no side effects
      clock.sec += Phase9MarketActivities.ONLINE_IDEMPOTENCY_BUCKET_SECONDS;
      Packet reply = Phase9GameplayRouter.dispatch(buyer, wirePacket(0x3356, oid, 1), null, 1, 1L);
      check(reply != null && reply.opcode() == 0x5380 && status(reply) == 1L, "wire 0x3356 returns status=1");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 4880L, "wire reject gold unchanged");
      check(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=1") == 0L, "wire reject 0 mails");
    }
  }

  private static void testSingleOrderOverLimitRejected(Path dir) throws Exception {
    MutableClock clock = new MutableClock();
    long epoch = clock.sec / 1800L;
    long oid = epoch * 100L + 12L;
    try (Database db = openTestDb(dir.resolve("single-over-limit.db"))) {
      exec(
          db,
          "INSERT INTO p9_market(oid,epoch,item,price,stock) VALUES (?,?,?,?,?)",
          oid,
          epoch,
          "Material_Unique_Relic",
          120L,
          5);
      Phase9Endgame buyer = new Phase9Endgame(db, 1L, dir.toString(), clock);
      boolean rejected = false;
      try {
        Phase9MarketActivities.buyOnline(buyer, oid, 2);
      } catch (IllegalArgumentException expected) {
        rejected = expected.getMessage() != null
            && expected.getMessage().contains("MAX_POSSESSION_LIMIT_EXCEEDED");
      }
      check(rejected, "buying qty=2 for MaxPossessionLimit=1 rejected");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 5000L, "gold untouched");
      check(scalar(db, "SELECT stock FROM p9_market WHERE oid=?", oid) == 5L, "stock untouched");
      check(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=1") == 0L, "0 mails created");
    }
  }

  private static void testFullBagDoubleMailBypassBlocked(Path dir) throws Exception {
    MutableClock clock = new MutableClock();
    long epoch = clock.sec / 1800L;
    long oid = epoch * 100L + 13L;
    try (Database db = openTestDb(dir.resolve("fullbag-double-mail.db"))) {
      exec(
          db,
          "INSERT INTO p9_market(oid,epoch,item,price,stock) VALUES (?,?,?,?,?)",
          oid,
          epoch,
          "Material_Unique_Relic",
          120L,
          5);
      fillMaterialTab(db, 1L);
      Phase9Endgame buyer = new Phase9Endgame(db, 1L, dir.toString(), clock);

      // owned=0, bag full, limit=1 -> 1st purchase legitimately falls back to mail
      Phase9MarketActivities.buyOnline(buyer, oid, 1);
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 4880L, "full-bag 1st buy gold -120");
      check(scalar(db, "SELECT stock FROM p9_market WHERE oid=?", oid) == 4L, "full-bag 1st buy stock -1");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(a.stack_count),0) FROM mail_attachments a "
                      + "JOIN track2_mail m ON m.id=a.mail_id "
                      + "WHERE m.owner=1 AND a.item_id='Material_Unique_Relic' AND a.state='HELD'")
              == 1L,
          "full-bag 1st buy delivered 1 HELD mail");

      // Advance idempotency window; 2nd purchase MUST be rejected because 1 is already pending in mail
      clock.sec += Phase9MarketActivities.ONLINE_IDEMPOTENCY_BUCKET_SECONDS;
      boolean rejected = false;
      try {
        Phase9MarketActivities.buyOnline(buyer, oid, 1);
      } catch (IllegalArgumentException expected) {
        rejected = expected.getMessage() != null
            && expected.getMessage().contains("MAX_POSSESSION_LIMIT_EXCEEDED");
      }
      check(rejected, "full-bag 2nd buy blocked due to unclaimed mail holding 1");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 4880L, "gold unchanged on 2nd buy");
      check(scalar(db, "SELECT stock FROM p9_market WHERE oid=?", oid) == 4L, "stock unchanged on 2nd buy");
      check(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=1") == 1L, "still only 1 mail");
    }
  }

  private static void testCombinedInventoryAndMailLimit(Path dir) throws Exception {
    MutableClock clock = new MutableClock();
    long epoch = clock.sec / 1800L;
    long oid = epoch * 100L + 14L;
    try (Database db = openTestDb(dir.resolve("combined-limit.db"))) {
      exec(
          db,
          "INSERT INTO p9_market(oid,epoch,item,price,stock) VALUES (?,?,?,?,?)",
          oid,
          epoch,
          "Material_Pair_Relic",
          100L,
          5);
      Phase9Endgame buyer = new Phase9Endgame(db, 1L, dir.toString(), clock);

      // 1st buy goes into inventory (1/2)
      Phase9MarketActivities.buyOnline(buyer, oid, 1);
      // Fill remaining 3 slots so bag is now full (4/4)
      for (int slot = 1; slot < 4; slot++) {
        exec(
            db,
            "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
                + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
                + "VALUES (?,?,?,?,0,'Material_Filler',2004,'LOW',0.0,1,0,3)",
            1L,
            SlotKey.of(slot),
            slot,
            90_000L + slot);
      }

      // 2nd buy (owned=1, limit=2, bag full) falls back to mail -> 1 in bag + 1 in mail = 2
      clock.sec += Phase9MarketActivities.ONLINE_IDEMPOTENCY_BUCKET_SECONDS;
      Phase9MarketActivities.buyOnline(buyer, oid, 1);
      check(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=1") == 1L, "2nd buy sent 1 mail");

      // 3rd buy must be rejected (1 in bag + 1 in mail + 1 > 2)
      clock.sec += Phase9MarketActivities.ONLINE_IDEMPOTENCY_BUCKET_SECONDS;
      boolean rejected = false;
      try {
        Phase9MarketActivities.buyOnline(buyer, oid, 1);
      } catch (IllegalArgumentException expected) {
        rejected = expected.getMessage() != null
            && expected.getMessage().contains("MAX_POSSESSION_LIMIT_EXCEEDED");
      }
      check(rejected, "3rd buy blocked when bag(1) + mail(1) == limit(2)");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 4800L, "gold stays 4800");
      check(scalar(db, "SELECT stock FROM p9_market WHERE oid=?", oid) == 3L, "stock stays 3");
      check(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=1") == 1L, "mail count stays 1");
    }
  }

  private static void testUnlimitedItemFullBagStillFallsBackToMail(Path dir) throws Exception {
    MutableClock clock = new MutableClock();
    long epoch = clock.sec / 1800L;
    long oid = epoch * 100L + 15L;
    try (Database db = openTestDb(dir.resolve("unlimited-fullbag.db"))) {
      exec(
          db,
          "INSERT INTO p9_market(oid,epoch,item,price,stock) VALUES (?,?,?,?,?)",
          oid,
          epoch,
          "Material_Unlimited_Ore",
          50L,
          10);
      fillMaterialTab(db, 1L);
      Phase9Endgame buyer = new Phase9Endgame(db, 1L, dir.toString(), clock);

      Phase9MarketActivities.buyOnline(buyer, oid, 2);
      clock.sec += Phase9MarketActivities.ONLINE_IDEMPOTENCY_BUCKET_SECONDS;
      Phase9MarketActivities.buyOnline(buyer, oid, 3);

      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 4750L, "unlimited gold -250");
      check(scalar(db, "SELECT stock FROM p9_market WHERE oid=?", oid) == 5L, "unlimited stock -5");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(a.stack_count),0) FROM mail_attachments a "
                      + "JOIN track2_mail m ON m.id=a.mail_id "
                      + "WHERE m.owner=1 AND a.item_id='Material_Unlimited_Ore' AND a.state='HELD'")
              == 5L,
          "unlimited full-bag purchases both delivered via mail");
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p9-market-max-possession-");
    testLimitOneSecondBuyRejectedNoMail(dir);
    testSingleOrderOverLimitRejected(dir);
    testFullBagDoubleMailBypassBlocked(dir);
    testCombinedInventoryAndMailLimit(dir);
    testUnlimitedItemFullBagStillFallsBackToMail(dir);
    System.out.println(
        "PASS: Phase9MarketMaxPossessionLimitRegression assertions=" + assertions);
  }
}
