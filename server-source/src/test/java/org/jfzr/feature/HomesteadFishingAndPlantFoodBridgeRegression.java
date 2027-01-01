// 【模块职责】回归验证钓鱼级联清理顺序（PROBE5 窗口）、肥料槽位桥接层过期与精简表适配及植物展示库存校验。
// 【上游入口与下游输出】独立回归入口；通过 Phase9GameplayRouter、Phase9HomesteadActivities、HomesteadInventoryBridge 与 PlantPresentation 驱动 SQLite 事务验证。
// 【线程模型与不变量】使用隔离临时 SQLite 库与可控时钟，不触碰生产数据。
// 【修改后的验证入口】编译并运行 org.jfzr.feature.HomesteadFishingAndPlantFoodBridgeRegression。
package org.jfzr.feature;

import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.physics.*;
import org.jfzr.protocol.*;
import org.jfzr.util.InventoryTabIndex;
import org.jfzr.util.SlotKey;

public final class HomesteadFishingAndPlantFoodBridgeRegression {
  private static int assertions;

  private static final class TestClock extends Clock {
    long sec = 1_750_000_000L; // 2025-06-15T17:46:40Z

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

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("homestead-bridge-reg-");
    try {
      testProbe5FishingCascadeCleanup(dir);
      testPlantFoodExpiryAndClockInjection(dir);
      testMinimalSchemaPlantFoodBridge(dir);
      testPlantPresentationAndSeedExpiryFiltering(dir);
      System.out.println(
          "HomesteadFishingAndPlantFoodBridgeRegression PASS assertions=" + assertions);
    } finally {
      deleteTree(dir);
    }
  }

  private static void testProbe5FishingCascadeCleanup(Path dir) throws Exception {
    Path sub = Files.createDirectories(dir.resolve("probe5"));
    try (Database db = openFullDb(sub.resolve("probe5.db"))) {
      ServerPhysicsWorld world = createWaterWorld(sub);
      TestClock clock = new TestClock();
      Phase9Endgame game = new Phase9Endgame(db, 1, sub.toString(), clock);
      int consumeTab = InventoryTabIndex.of("CONSUME_TAB");
      insertInv(db, 1, consumeTab, 0, "Consume_Fishing_Bait_01", 10, 0, null);
      long nanos = 1_000L;
      world.observe(7, "town", new Vec(3, 1, 3), nanos);

      // 场景 A：t0 准备 0x5A69 -> t0+10 确认 0x3C1B -> t0+25（t0+20 < now <= t1+20）再次 0x3C1B
      long t0 = clock.sec;
      Packet prep = Phase9GameplayRouter.dispatch(game, wireReq(0x5A69), world, 7, ++nanos);
      check(prep.opcode() == 0x99D6 && prep.body()[0] == 0, "PROBE5-A t0 0x5A69 成功");
      clock.sec = t0 + 10;
      nanos += 10_000_000_000L;
      world.observe(7, "town", new Vec(3, 1, 3), nanos);
      Packet start1 =
          Phase9GameplayRouter.dispatch(
              game, wireReq(0x3C1B, List.of(0), 0, 0), world, 7, ++nanos);
      check(start1.opcode() == 0x7899 && start1.body()[0] == 0, "PROBE5-A t0+10 0x3C1B 成功");

      clock.sec = t0 + 25;
      nanos += 15_000_000_000L;
      world.observe(7, "town", new Vec(3, 1, 3), nanos);
      Packet start2 =
          Phase9GameplayRouter.dispatch(
              game, wireReq(0x3C1B, List.of(0), 0, 0), world, 7, ++nanos);
      check(start2.opcode() == 0x7899 && start2.body()[0] == 0, "PROBE5-A t0+25 0x3C1B status=0");
      check(scalar(db, "SELECT at FROM p9_fishing WHERE owner=1") == t0 + 25, "p9_fishing 已刷新");
      check(
          scalar(db, "SELECT at FROM p9_fishing_bait WHERE owner=1") == t0 + 25,
          "p9_fishing_bait 无孤儿且时间戳已刷新");

      // 场景 B：t0+25 窗口内 purgeExpiredCast 同时清掉 p9_fishing 与孤儿 p9_fishing_bait
      Phase9HomesteadActivities.cancel(game);
      long tB = clock.sec;
      check(
          Phase9GameplayRouter.dispatch(game, wireReq(0x5A69), world, 7, ++nanos).body()[0] == 0,
          "PROBE5-B 0x5A69 成功");
      clock.sec = tB + 10;
      nanos += 10_000_000_000L;
      world.observe(7, "town", new Vec(3, 1, 3), nanos);
      check(
          Phase9GameplayRouter.dispatch(
                      game, wireReq(0x3C1B, List.of(0), 0, 0), world, 7, ++nanos)
                  .body()[0]
              == 0,
          "PROBE5-B 0x3C1B 成功");
      clock.sec = tB + 25;
      check(Phase9HomesteadActivities.purgeExpiredCast(game), "PROBE5-B purgeExpiredCast 返回 true");
      check(scalar(db, "SELECT count(*) FROM p9_fishing WHERE owner=1") == 0, "p9_fishing 已清空");
      check(
          scalar(db, "SELECT count(*) FROM p9_fishing_bait WHERE owner=1") == 0,
          "purgeExpiredCast 后无孤儿 p9_fishing_bait");

      // 场景 C：t0+25 窗口后发起 0x5A69 再接 0xCB98，必须正常取消且无孤儿鱼饵
      long tC = clock.sec;
      nanos += 15_000_000_000L;
      world.observe(7, "town", new Vec(3, 1, 3), nanos);
      check(
          Phase9GameplayRouter.dispatch(game, wireReq(0x5A69), world, 7, ++nanos).body()[0] == 0,
          "PROBE5-C t0 0x5A69 成功");
      clock.sec = tC + 10;
      nanos += 10_000_000_000L;
      world.observe(7, "town", new Vec(3, 1, 3), nanos);
      check(
          Phase9GameplayRouter.dispatch(
                      game, wireReq(0x3C1B, List.of(0), 0, 0), world, 7, ++nanos)
                  .body()[0]
              == 0,
          "PROBE5-C t0+10 0x3C1B 成功");
      clock.sec = tC + 25;
      nanos += 15_000_000_000L;
      world.observe(7, "town", new Vec(3, 1, 3), nanos);
      Packet prepAfter = Phase9GameplayRouter.dispatch(game, wireReq(0x5A69), world, 7, ++nanos);
      check(prepAfter.opcode() == 0x99D6 && prepAfter.body()[0] == 0, "PROBE5-C t0+25 0x5A69 成功");
      Packet cancelPrep = Phase9GameplayRouter.dispatch(game, wireReq(0xCB98), world, 7, ++nanos);
      check(cancelPrep.opcode() == 0x5D21 && cancelPrep.body()[0] == 0, "PROBE5-C 0xCB98 成功");
      check(
          scalar(db, "SELECT count(*) FROM p9_fishing WHERE owner=1") == 0,
          "PROBE5-C 0x5A69 后接 0xCB98 正常取消 p9_fishing");
      check(
          scalar(db, "SELECT count(*) FROM p9_fishing_bait WHERE owner=1") == 0,
          "PROBE5-C 0xCB98 后无孤儿 p9_fishing_bait");
    }
  }

  private static void testPlantFoodExpiryAndClockInjection(Path dir) throws Exception {
    Path sub = Files.createDirectories(dir.resolve("plantfood"));
    writePlantCatalog(sub);
    try (Database db = openFullDb(sub.resolve("plantfood.db"))) {
      ServerPhysicsWorld world = createWaterWorld(sub);
      TestClock clock = new TestClock();
      Phase9Endgame game = new Phase9Endgame(db, 1, sub.toString(), clock);
      int consumeTab = InventoryTabIndex.of("CONSUME_TAB");
      game.sow("Plant_Low_Herb", 0);
      long readyBefore = scalar(db, "SELECT ready FROM p9_garden WHERE owner=1 AND slot=0");

      // 过期肥料（2020-01-01）触发 0xB4D4 必须返回失败且作物成熟时间与库存均不变
      String exactNowUtc =
          java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
              .withZone(ZoneOffset.UTC)
              .format(Instant.ofEpochSecond(clock.sec));
      insertInv(db, 1, consumeTab, 0, "CN_ACBindCash_Plant_Food_01", 3, 0, "2020-01-01");
      insertInv(db, 1, consumeTab, 1, "CN_ACBindCash_Plant_Food_02", 2, 0, exactNowUtc);
      insertInv(db, 1, consumeTab, 2, "CN_ACBindCash_Plant_Food_03", 2, 0, "2099-01-01 00:00:00");
      insertInv(db, 1, consumeTab, 3, "CN_ACBindCash_Plant_Food_04", 2, 0, "2030-01-01 00:00:00");

      Packet expiredReply =
          Phase9GameplayRouter.dispatch(
              game,
              wireReq(0xB4D4, List.of(new Phase9Wire.Trace(consumeTab, 0, 1)), 0),
              world,
              7,
              10L);
      check(expiredReply.opcode() == 0xAC03 && expiredReply.body()[0] == 1, "过期肥料 0xB4D4 返回失败");
      check(
          scalar(db, "SELECT ready FROM p9_garden WHERE owner=1 AND slot=0") == readyBefore,
          "过期肥料 0xB4D4 失败后作物成熟时间不变");
      check(
          scalar(
                  db,
                  "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=0",
                  consumeTab)
              == 3,
          "过期肥料库存未被扣减");

      // 恰好等于 ctx.now() 的肥料也视为已过期（边界校验），验证 accelerateGrowth 走 ctx.now()
      rejects(
          () -> Phase9HomesteadActivities.accelerateGrowth(game, 0, "CN_ACBindCash_Plant_Food_02", 1),
          "accelerateGrowth 拒绝 expire_time == ctx.now() 的过期肥料");

      // 时钟注入校验：将 ctx.now() 拨到 2033 年，2030 年过期肥料相对系统时钟未过期但相对 ctx.now() 已过期，必须被拒
      long savedClock = clock.sec;
      clock.sec = 2_000_000_000L; // 2033-05-18T03:33:20Z
      try {
        Packet driftReply =
            Phase9GameplayRouter.dispatch(
                game,
                wireReq(0xB4D4, List.of(new Phase9Wire.Trace(consumeTab, 3, 1)), 0),
                world,
                7,
                10L);
        check(driftReply.opcode() == 0xAC03 && driftReply.body()[0] == 1, "注入时钟超前时 0xB4D4 拒绝相对 ctx.now() 已过期的肥料");
        rejects(
            () ->
                Phase9HomesteadActivities.accelerateGrowth(
                    game, 0, "CN_ACBindCash_Plant_Food_04", 1),
            "accelerateGrowth 按 ctx.now() 而非系统时钟拒绝已过期肥料");
      } finally {
        clock.sec = savedClock;
      }

      // 未过期肥料 0xB4D4 成功并缩短 15 秒
      Packet validReply =
          Phase9GameplayRouter.dispatch(
              game,
              wireReq(0xB4D4, List.of(new Phase9Wire.Trace(consumeTab, 2, 1)), 0),
              world,
              7,
              11L);
      check(validReply.opcode() == 0xAC03 && validReply.body()[0] == 0, "未过期肥料 0xB4D4 成功");
      check(
          scalar(db, "SELECT ready FROM p9_garden WHERE owner=1 AND slot=0")
              == readyBefore - Phase9HomesteadActivities.PLANT_FOOD_ACCELERATE_SECONDS,
          "未过期肥料缩短 15 秒");
      check(
          scalar(
                  db,
                  "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=2",
                  consumeTab)
              == 1,
          "未过期肥料扣减 1 份");
    }
  }

  private static void testMinimalSchemaPlantFoodBridge(Path dir) throws Exception {
    Path sub = Files.createDirectories(dir.resolve("minimal"));
    writePlantCatalog(sub);
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(sub.resolve("minimal.db").toString(), SoloBalance.from(props))) {
      Phase9Endgame.install(db);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER NOT NULL,"
                + "name TEXT,level INTEGER DEFAULT 60,gold INTEGER DEFAULT 1000)");
        st.execute(
            "CREATE TABLE character_inventory("
                + "character_id INTEGER NOT NULL,item_id TEXT NOT NULL,stack_count INTEGER NOT NULL)");
        st.execute("INSERT INTO game_character(id,account_id,name,level,gold) VALUES(1,10,'Min',60,1000)");
        st.execute("INSERT INTO character_inventory VALUES(1,'Consume_HP_Potion',5)");
        st.execute("INSERT INTO character_inventory VALUES(1,'CN_ACBindCash_Plant_Food_01',2)");
      }
      ServerPhysicsWorld world = createWaterWorld(sub);
      TestClock clock = new TestClock();
      Phase9Endgame game = new Phase9Endgame(db, 1, sub.toString(), clock);
      game.sow("Plant_Low_Herb", 0);
      long readyBefore = scalar(db, "SELECT ready FROM p9_garden WHERE owner=1 AND slot=0");

      Packet reply =
          Phase9GameplayRouter.dispatch(
              game, wireReq(0xB4D4, List.of(new Phase9Wire.Trace(3, 0, 1)), 0), world, 7, 20L);
      check(reply.opcode() == 0xAC03 && reply.body()[0] == 0, "精简表结构下 0xB4D4 不抛 no such column: tab 且成功");
      check(
          scalar(db, "SELECT ready FROM p9_garden WHERE owner=1 AND slot=0")
              == readyBefore - Phase9HomesteadActivities.PLANT_FOOD_ACCELERATE_SECONDS,
          "精简表结构下成熟时间正常缩短");
      check(
          scalar(
                  db,
                  "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_id='CN_ACBindCash_Plant_Food_01'")
              == 1,
          "精简表结构下肥料正常扣减");
    }
  }

  private static void testPlantPresentationAndSeedExpiryFiltering(Path dir) throws Exception {
    Path sub = Files.createDirectories(dir.resolve("presentation"));
    writePlantCatalog(sub);
    try (Database db = openFullDb(sub.resolve("presentation.db"))) {
      TestClock clock = new TestClock();
      Phase9Endgame game = new Phase9Endgame(db, 1, sub.toString(), clock);
      int matTab = InventoryTabIndex.of("MATERIAL_TAB");

      // spec.seedItem() 仅有已过期与已装备行；spec.id() 为有效未装备未过期行
      insertInv(db, 1, matTab, 0, "Plant_Seed_Plant_Low_Herb", 2, 0, "2020-01-01");
      insertInv(db, 1, matTab, 1, "Plant_Seed_Plant_Low_Herb", 2, 1, "2099-01-01 00:00:00");
      insertInv(db, 1, matTab, 2, "Plant_Low_Herb", 2, 0, "2099-01-01 00:00:00");

      try (Connection conn = db.open()) {
        check(
            !HomesteadInventoryBridge.hasConsumableItem(
                conn, 1, "Plant_Seed_Plant_Low_Herb", clock.sec),
            "过期与已装备种子均不可视为可用库存");
        check(
            HomesteadInventoryBridge.hasConsumableItem(conn, 1, "Plant_Low_Herb", clock.sec),
            "未装备未过期种子视为可用库存");
      }

      // summonOrSow 必须跳过过期/已装备的 Plant_Seed_Plant_Low_Herb，消费有效的 Plant_Low_Herb
      int shown = PlantPresentation.summonOrSow(game, "Plant_Low_Herb");
      check(shown > 0, "PlantPresentation.summonOrSow 使用有效种子成功种植并展示");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM p9_garden WHERE owner=1 AND slot=0 AND kind='Plant_Low_Herb'")
              == 1,
          "PlantPresentation.summonOrSow 在 0 号槽种下 Plant_Low_Herb");
      check(
          scalar(
                  db,
                  "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=2",
                  matTab)
              == 1,
          "消费有效的 Plant_Low_Herb (2 -> 1)");
      check(
          scalar(
                  db,
                  "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=0",
                  matTab)
              == 2,
          "过期种子未被误扣");
      check(
          scalar(
                  db,
                  "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=1",
                  matTab)
              == 2,
          "已装备种子未被误扣");

      // consumeAnySeed 按注入时钟校验过期
      try (Connection conn = db.open()) {
        check(
            HomesteadInventoryBridge.consumeAnySeed(
                conn, 1, "Plant_Low_Herb", "Plant_Seed_Plant_Low_Herb", clock.sec),
            "consumeAnySeed 跳过过期/已装备种子并消费剩余有效种子");
        check(
            !HomesteadInventoryBridge.consumeAnySeed(
                conn, 1, "Plant_Low_Herb", "Plant_Seed_Plant_Low_Herb", clock.sec),
            "无有效种子时 consumeAnySeed 返回 false");
      }

      // sowWithSeed 拒绝过期种子
      rejects(
          () -> Phase9HomesteadActivities.sowWithSeed(game, "Plant_Low_Herb", 1, "Plant_Seed_Plant_Low_Herb"),
          "sowWithSeed 按 ctx.now() 拒绝过期与已装备种子");
    }
  }

  private static Database openFullDb(Path dbPath) throws Exception {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    Phase9Endgame.install(db);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
              + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,"
              + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
              + "grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,"
              + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,"
              + "enhance_level INTEGER NOT NULL DEFAULT 0,"
              + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,"
              + "expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'homestead','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
              + " VALUES(1,10,0,'Tester',1,70,5000)");
    }
    return db;
  }

  private static void writePlantCatalog(Path dir) throws Exception {
    Path sdb = Files.createDirectories(dir.resolve("Common/Database"));
    Files.writeString(
        sdb.resolve("PlantInfo_CN.xml"),
        """
        <allm><Objects>
          <item><Id value="Plant_Low_Herb"/><Grade value="LOW"/></item>
        </Objects></allm>""");
  }

  private static ServerPhysicsWorld createWaterWorld(Path dir) throws Exception {
    Path nav = dir.resolve("water_zones_nav.json");
    Files.writeString(
        nav,
        """
        {"version":1,"zones":[{"map":"town","polygon":[[0,0],[10,0],[10,10],[0,10]],
        "surfaceY":1,"limit":1.2,"drag":0.7,"depth":[0.4,0.5,0.6,0.5]}]}""");
    return new ServerPhysicsWorld(
        true, List.of(), WaterZoneInteractionService.load(nav), true, e -> {});
  }

  private static Packet wireReq(int opcode, Object... fields) {
    var shape =
        Phase9Wire.shapes().stream().filter(s -> s.opcode() == opcode).findFirst().orElseThrow();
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

  private static void insertInv(
      Database db,
      long charId,
      int tab,
      int slot,
      String itemId,
      int count,
      int equipped,
      String expireTime)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
                    + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,"
                    + "expire_time,tab) VALUES(?,?,?,?,0,?,0,'LOW',100,?,?,?,?)")) {
      ps.setLong(1, charId);
      ps.setLong(2, SlotKey.of(slot));
      ps.setInt(3, slot);
      ps.setLong(4, 10_000L + tab * 100L + slot);
      ps.setString(5, itemId);
      ps.setInt(6, count);
      ps.setInt(7, equipped);
      ps.setString(8, expireTime);
      ps.setInt(9, tab);
      ps.executeUpdate();
    }
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "scalar returned row: " + sql);
        return rs.getLong(1);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingOp {
    void run() throws Exception;
  }

  private static void rejects(ThrowingOp op, String label) throws Exception {
    try {
      op.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("Expected rejection: " + label);
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (Exception ignored) {
                }
              });
    }
  }
}
