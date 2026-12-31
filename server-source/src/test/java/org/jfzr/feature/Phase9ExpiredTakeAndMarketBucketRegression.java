// 【模块职责】回归验证 Phase9Expansion.take() 时钟感知过期校验、旧表兼容及黑市 0x3356 一秒防重放窗。
// 【上下游】在独立临时 SQLite 库中经 Phase9GameplayRouter 派发 0x4496、0x2267 与 0x3356 并校验库存、魂石与账目。
// 【线程模型与不变量】所有验证均使用独立临时库与可控时钟，过期/非法时间道具不得被扣减或产出，同秒重放必拒且 +1s 可连买。
// 【修改后的验证入口】执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 后编译并运行 org.jfzr.feature.Phase9ExpiredTakeAndMarketBucketRegression。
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
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.economy.MailService;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

public final class Phase9ExpiredTakeAndMarketBucketRegression {
  private static final long BASE_EPOCH_SEC = 1_750_000_000L;
  private static final DateTimeFormatter SQLITE_UTC_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);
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

  private Phase9ExpiredTakeAndMarketBucketRegression() {}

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

  private static Database openTakeTestDb(Path dbPath, boolean withExpireTimeColumn) throws Exception {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    Phase9Endgame.install(db);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES (1,'tester','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
              + "VALUES (1,1,0,'Tester',1,70,10000)");
      String expireCol = withExpireTimeColumn ? ", expire_time TEXT" : "";
      st.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " item_id TEXT NOT NULL, stack_count INTEGER NOT NULL,"
              + " slot_index INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0,"
              + " tab INTEGER NOT NULL DEFAULT 1"
              + expireCol
              + ")");
      st.execute(
          "CREATE TABLE ItemInfo ("
              + "row_id INTEGER PRIMARY KEY AUTOINCREMENT, Id TEXT,"
              + " Grade TEXT, UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT)");
      st.execute(
          "INSERT INTO ItemInfo(Id,Grade,UsableInfo_Params_key,UsableInfo_Params_value) VALUES "
              + "('Item_Soul_Limited','RARE','SoulId','Soul_Alpha')");
      st.execute("CREATE TABLE SoulInfo (Id TEXT PRIMARY KEY, Grade TEXT)");
      st.execute("INSERT INTO SoulInfo(Id,Grade) VALUES ('Soul_Alpha','RARE')");
      st.execute("INSERT INTO p9_traits(owner,k,v) VALUES (1,'crest:Crest_Test',1)");
    }
    return db;
  }

  private static void verifyExpiredAndInvalidTakeRejected(Path dir) throws Exception {
    MutableClock clock = new MutableClock();
    String equalNow = SQLITE_UTC_FMT.format(Instant.ofEpochSecond(clock.sec));
    String future = SQLITE_UTC_FMT.format(Instant.ofEpochSecond(clock.sec + 60L));
    try (Database db = openTakeTestDb(dir.resolve("expired_take.db"), true)) {
      exec(
          db,
          "INSERT INTO character_inventory(character_id,item_id,stack_count,slot_index,tab,expire_time)"
              + " VALUES (1,'Item_Soul_Limited',2,0,1,'2020-01-01 00:00:00'),"
              + " (1,'Item_Soul_Limited',2,1,1,'invalid-date'),"
              + " (1,'Item_Soul_Limited',2,2,1,?),"
              + " (1,'Item_Soul_Limited',2,3,1,?),"
              + " (1,'Item_Soul_Limited',2,4,1,NULL),"
              + " (1,'Item_Soul_Limited',2,5,1,''),"
              + " (1,'Item_Soul_Limited',2,6,1,'   ')",
          equalNow,
          future);
      Phase9Endgame game = new Phase9Endgame(db, 1L, dir.toString(), clock);

      // 过期、非法格式、等于当前时间均必须拒绝
      check(
          status(Phase9GameplayRouter.dispatch(game, wirePacket(0x4496, 0, 1), null, 1, 1L)) == 1L,
          "0x4496 拒绝已过期魂石");
      check(
          status(Phase9GameplayRouter.dispatch(game, wirePacket(0x4496, 1, 1), null, 1, 2L)) == 1L,
          "0x4496 拒绝非法 expire_time 魂石");
      check(
          status(Phase9GameplayRouter.dispatch(game, wirePacket(0x4496, 2, 1), null, 1, 3L)) == 1L,
          "0x4496 拒绝 expire_time==now 的魂石");
      check(scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=1") == 0L, "被拒请求未生成魂魄");
      check(
          scalar(
                  db,
                  "SELECT sum(stack_count) FROM character_inventory WHERE character_id=1 AND slot_index IN (0,1,2)")
              == 6L,
          "被拒槽位堆叠保持不变");

      // 未过期、NULL、空串、纯空白串均正常放行
      for (int slot = 3; slot <= 6; slot++) {
        Packet reply =
            Phase9GameplayRouter.dispatch(game, wirePacket(0x4496, slot, 1), null, 1, 10L + slot);
        check(reply != null && status(reply) == 0L, "0x4496 放行合法/永久槽位 slot=" + slot);
        check(
            scalar(
                    db,
                    "SELECT stack_count FROM character_inventory WHERE character_id=1 AND slot_index=?",
                    slot)
                == 1L,
            "合法槽位堆叠精确减 1 slot=" + slot);
      }
      check(scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=1") == 4L, "合法消耗共生成 4 个魂魄");
    }
  }

  private static void verifyMaterialsProtocolExpireCheck(Path dir) throws Exception {
    MutableClock clock = new MutableClock();
    String future = SQLITE_UTC_FMT.format(Instant.ofEpochSecond(clock.sec + 120L));
    try (Database db = openTakeTestDb(dir.resolve("materials_expire.db"), true)) {
      exec(
          db,
          "INSERT INTO character_inventory(character_id,item_id,stack_count,slot_index,tab,expire_time)"
              + " VALUES (1,'Material_Crest_NormalGrowth',3,10,3,'2020-01-01 00:00:00'),"
              + " (1,'Material_Crest_NormalGrowth',3,11,3,'bad-ts'),"
              + " (1,'Material_Crest_NormalGrowth',3,12,3,?),"
              + " (1,'Material_Crest_NormalGrowth',3,13,3,NULL)",
          future);
      Phase9Endgame game = new Phase9Endgame(db, 1L, dir.toString(), clock);

      List<Phase9Wire.Trace> expiredTrace = List.of(new Phase9Wire.Trace(3, 10, 1));
      check(
          status(
                  Phase9GameplayRouter.dispatch(
                      game, wirePacket(0x2267, expiredTrace, "Crest_Test"), null, 1, 20L))
              == 1L,
          "0x2267 经 materials() 拒绝过期材料");
      List<Phase9Wire.Trace> badTrace = List.of(new Phase9Wire.Trace(3, 11, 1));
      check(
          status(
                  Phase9GameplayRouter.dispatch(
                      game, wirePacket(0x2267, badTrace, "Crest_Test"), null, 1, 21L))
              == 1L,
          "0x2267 经 materials() 拒绝非法 expire_time 材料");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(v),0) FROM p9_traits WHERE owner=1 AND k='enhance:Crest_Test'")
              == 0L,
          "被拒强化未增加纹章强化值");

      List<Phase9Wire.Trace> validTraces =
          List.of(new Phase9Wire.Trace(3, 12, 1), new Phase9Wire.Trace(3, 13, 2));
      check(
          status(
                  Phase9GameplayRouter.dispatch(
                      game, wirePacket(0x2267, validTraces, "Crest_Test"), null, 1, 22L))
              == 0L,
          "0x2267 经 materials() 放行未过期与永久材料");
      check(
          scalar(db, "SELECT v FROM p9_traits WHERE owner=1 AND k='enhance:Crest_Test'") == 3L,
          "合法强化累计精确为 3");
      check(
          scalar(
                  db,
                  "SELECT stack_count FROM character_inventory WHERE character_id=1 AND slot_index=12")
              == 2L,
          "未过期材料堆叠减 1");
      check(
          scalar(
                  db,
                  "SELECT stack_count FROM character_inventory WHERE character_id=1 AND slot_index=13")
              == 1L,
          "永久材料堆叠减 2");
    }
  }

  private static void verifyLegacyTableWithoutExpireTimeColumn(Path dir) throws Exception {
    MutableClock clock = new MutableClock();
    try (Database db = openTakeTestDb(dir.resolve("legacy_no_expire.db"), false)) {
      exec(
          db,
          "INSERT INTO character_inventory(character_id,item_id,stack_count,slot_index,tab)"
              + " VALUES (1,'Item_Soul_Limited',2,0,1)");
      Phase9Endgame game = new Phase9Endgame(db, 1L, dir.toString(), clock);
      Packet reply = Phase9GameplayRouter.dispatch(game, wirePacket(0x4496, 0, 1), null, 1, 30L);
      check(reply != null && status(reply) == 0L, "无 expire_time 列旧表调用 take() 正常成功");
      check(
          scalar(
                  db,
                  "SELECT stack_count FROM character_inventory WHERE character_id=1 AND slot_index=0")
              == 1L,
          "旧表堆叠正常扣减");
      check(scalar(db, "SELECT count(*) FROM p9_souls WHERE owner=1") == 1L, "旧表正常生成魂魄");
    }
  }

  private static Database openMarketDb(Path dbPath) throws Exception {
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
      st.execute("INSERT INTO account(id,login,password_hash) VALUES (1,'buyer','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
              + "VALUES (1,1,0,'Buyer',1,70,1000)");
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
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml', 1, 32, 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INTEGER,"
              + " MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL,"
              + " MarketCategory TEXT, ItemLevel INTEGER, BindType TEXT)");
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,InventoryTab,MaxStackCount,MaxPossessionLimit,Grade,"
              + "EquipInfo_MaxDurability,MarketCategory,ItemLevel,BindType) VALUES "
              + "(1001,'Material_Test_Ore','MATERIAL_TAB',999,0,'MIDDLE',0.0,'050200',10,'NONE')");
    }
    return db;
  }

  private static void verifyMarketOneSecondReplayAndConsecutiveBuy(Path dir) throws Exception {
    check(
        Phase9MarketActivities.ONLINE_IDEMPOTENCY_BUCKET_SECONDS == 1L,
        "黑市在线幂等窗已收窄为 1 秒");
    MutableClock clock = new MutableClock();
    long epoch = clock.sec / 1800L;
    long oid = epoch * 100L + 1L;
    try (Database db = openMarketDb(dir.resolve("market_1s_bucket.db"))) {
      exec(
          db,
          "INSERT INTO p9_market(oid,epoch,item,price,stock) VALUES (?,?,?,?,?)",
          oid,
          epoch,
          "Material_Test_Ore",
          50L,
          10);
      Phase9Endgame buyer = new Phase9Endgame(db, 1L, dir.toString(), clock);

      // 第 1 次购买成功
      Packet buy1 = Phase9GameplayRouter.dispatch(buyer, wirePacket(0x3356, oid, 1), null, 1, 40L);
      check(buy1 != null && buy1.opcode() == 0x5380 && status(buy1) == 0L, "第 1 次购买成功");

      // 同秒内第 2 次重放必须被拒，金币/库存/背包仅扣发 1 次
      Packet buy2 = Phase9GameplayRouter.dispatch(buyer, wirePacket(0x3356, oid, 1), null, 1, 41L);
      check(buy2 != null && buy2.opcode() == 0x5380 && status(buy2) == 1L, "同秒内第 2 次重放被拒");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 950L, "同秒重放未重复扣金币");
      check(scalar(db, "SELECT stock FROM p9_market WHERE oid=?", oid) == 9L, "同秒重放未重复扣库存");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory "
                      + "WHERE character_id=1 AND item_id='Material_Test_Ore'")
              == 1L,
          "同秒重放未重复发货");

      // 时钟推进 +1 秒后，第 3 次连续购买必须成功
      clock.sec += 1L;
      Packet buy3 = Phase9GameplayRouter.dispatch(buyer, wirePacket(0x3356, oid, 1), null, 1, 42L);
      check(buy3 != null && buy3.opcode() == 0x5380 && status(buy3) == 0L, "+1s 后连续购买成功");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 900L, "累计扣款精确为 2 次");
      check(scalar(db, "SELECT stock FROM p9_market WHERE oid=?", oid) == 8L, "累计扣库存精确为 2 次");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory "
                      + "WHERE character_id=1 AND item_id='Material_Test_Ore'")
              == 2L,
          "累计发货精确为 2 件");
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p9-expired-take-market-1s-");
    verifyExpiredAndInvalidTakeRejected(dir);
    verifyMaterialsProtocolExpireCheck(dir);
    verifyLegacyTableWithoutExpireTimeColumn(dir);
    verifyMarketOneSecondReplayAndConsecutiveBuy(dir);
    System.out.println(
        "PASS: Phase9ExpiredTakeAndMarketBucketRegression assertions=" + assertions);
  }
}
