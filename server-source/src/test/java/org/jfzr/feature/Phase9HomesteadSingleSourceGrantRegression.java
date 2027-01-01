// 【模块职责】回归验证家园钓鱼结算与种植收获改走单源发奖接口，消除 p9_goods 双写与满包邮件碰撞。
// 【上游入口与下游输出】在完整 schema 隔离临时库上调用 0x1893/0x4C03 与 Phase9Offline.touchAndSettleOnSessionActive。
// 【线程模型与不变量】不触碰生产库；每个用例独立临时目录并在结束清理。
// 【修改后的验证入口】编译 server.jar 后运行 org.jfzr.feature.Phase9HomesteadSingleSourceGrantRegression。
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
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.QuestCodec;

public final class Phase9HomesteadSingleSourceGrantRegression {
  private static int passed;

  private static final class TestClock extends Clock {
    long sec = 1_740_100_000L;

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

  private static void check(boolean cond, String label) {
    if (!cond) {
      throw new AssertionError("FAIL: " + label);
    }
    passed++;
  }

  private static Packet requestPacket(int op, byte[] payload) {
    byte[] body = java.util.Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + body.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(op);
    for (byte v : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (v & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    body[body.length - 2] = (byte) (crc >>> 8);
    body[body.length - 1] = (byte) crc;
    return new Packet(op, body);
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static ServerPhysicsWorld createWaterWorld(Path dir) throws Exception {
    Path nav = dir.resolve("water_nav.json");
    Files.writeString(
        nav,
        """
        {"version":1,"zones":[{"map":"town","polygon":[[0,0],[10,0],[10,10],[0,10]],
        "surfaceY":1,"limit":1.2,"drag":0.7,"depth":[0.4,0.5,0.6,0.5]}]}""");
    return new ServerPhysicsWorld(
        true, List.of(), WaterZoneInteractionService.load(nav), true, event -> {});
  }

  private static void seedFullSchema(Path dir, Database db, int roleSlotCap) throws Exception {
    Path sdb = Files.createDirectories(dir.resolve("Common/Database"));
    Files.writeString(
        sdb.resolve("PlantInfo_CN.xml"),
        """
        <allm><Objects>
          <item><Id value="Plant_Low_Herb"/><Grade value="LOW"/></item>
          <item><Id value="Plant_Rare_Orchid"/><Grade value="RARE"/></item>
        </Objects></allm>""");
    db.applySchema();
    Phase9Endgame.install(db);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'angler','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
              + " VALUES(1,10,0,'AnglerHero',1,70,5000)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "tab_value INTEGER PRIMARY KEY,scope TEXT NOT NULL,code TEXT NOT NULL,"
              + "name_cn TEXT NOT NULL,evidence TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO inventory_tab_map VALUES"
              + "(1,'ROLE','CONSUME_TAB','消耗','test'),"
              + "(3,'ROLE','MATERIAL_TAB','材料','test')");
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
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0,"
              + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "src_file TEXT,ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER)");
      st.execute(
          "INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1,"
              + roleSlotCap
              + ",0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY,Id TEXT,InventoryTab TEXT,MaxStackCount INTEGER,"
              + "MaxPossessionLimit INTEGER,Grade TEXT,EquipInfo_MaxDurability REAL,"
              + "UsableInfo_Params_key TEXT,UsableInfo_Params_value TEXT)");
      st.execute(
          "INSERT INTO ItemInfo VALUES"
              + "(201,'Material_Fishing_Fish02','MATERIAL_TAB',99,0,'LOW',100.0,NULL,NULL),"
              + "(202,'Material_Fishing_Fish03','MATERIAL_TAB',99,0,'HIGH',100.0,NULL,NULL),"
              + "(203,'CN_Event_1306x_Fishing_Reward_08_Bind','MATERIAL_TAB',99,0,'LEGENDARY',100.0,NULL,NULL),"
              + "(204,'Box_Fishing_Random_Drop01','CONSUME_TAB',99,0,'LEGENDARY',100.0,NULL,NULL),"
              + "(205,'material_Lapisium_Shard','MATERIAL_TAB',99,0,'LOW',100.0,NULL,NULL),"
              + "(206,'CN_Event_1306x_Fishing_Reward_01_Bind','CONSUME_TAB',99,0,'RARE',100.0,NULL,NULL),"
              + "(207,'Consume_Fishing_Bait_01','CONSUME_TAB',99,0,'LOW',100.0,NULL,NULL),"
              + "(208,'Filler_Mat','MATERIAL_TAB',1,0,'LOW',100.0,NULL,NULL),"
              + "(209,'Filler_Con','CONSUME_TAB',1,0,'LOW',100.0,NULL,NULL)");
    }
  }

  private static long findNanosForFish(String root, long castAt, long owner, String targetItemId) {
    for (long candidate = 0L; candidate < 997L; candidate++) {
      long seed = castAt * 31L + owner * 17L + candidate;
      var loot = Phase9HomesteadActivities.pickFishLoot(root, seed);
      if (targetItemId.equals(loot.itemId())) {
        return 5_000_000_000L - (5_000_000_000L % 997L) + candidate;
      }
    }
    throw new AssertionError("Could not find deterministic nanos for " + targetItemId);
  }

  private static void testOnlineFishingSingleSourceNoRedeemDuplication() throws Exception {
    Path dir = Files.createTempDirectory("p9-fish-single-source-");
    var clock = new TestClock();
    try (var db = new Database(dir.resolve("fish.sqlite").toString(), SoloBalance.from(new Properties()))) {
      seedFullSchema(dir, db, 16);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO character_inventory"
                + "(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
                + "grade,durability,stack_count,equipped,tab) VALUES"
                + "(1,1,0,9001,0,'Consume_Fishing_Bait_01',207,'LOW',100.0,5,0,1)");
      }
      var game = new Phase9Endgame(db, 1, dir.toString(), clock);
      var world = createWaterWorld(dir);
      world.observe(7, "town", new Vec(3, 1, 3), 100L);

      long castAt = clock.sec;
      Packet prep = Phase9GameplayRouter.dispatch(game, requestPacket(0x5A69, new byte[0]), world, 7, 101L);
      check(prep.opcode() == 0x99D6 && prep.body()[0] == 0, "0x5A69 prepare succeeds");

      clock.sec += 4L;
      long catchNanos = findNanosForFish(dir.toString(), castAt, 1L, "Material_Fishing_Fish02");
      world.observe(7, "town", new Vec(3, 1, 3), catchNanos - 10L);
      Packet reply =
          Phase9GameplayRouter.dispatch(game, requestPacket(0x1893, new byte[0]), world, 7, catchNanos);
      PacketReader reader = new PacketReader(reply.body());
      check(reply.opcode() == 0x92AD, "0x1893 returns 0x92AD");
      check(reader.u32() == 0, "0x92AD status=0");
      reader.u32(); // feverPoint
      String rewardItem = QuestCodec.readString(reader);
      check("Material_Fishing_Fish02".equals(rewardItem), "deterministic catch is Material_Fishing_Fish02");
      check(reader.u8() == 0, "0x92AD inventoryFull=0");

      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                      + " WHERE character_id=1 AND item_id='Material_Fishing_Fish02'")
              == 1L,
          "character_inventory holds exactly 1 Material_Fishing_Fish02");
      check(game.count("Material_Fishing_Fish02") == 0L, "p9_goods holds 0 Material_Fishing_Fish02");
      check(game.count("P9_Essence") == 1L, "P9_Essence credited once in p9_goods");

      var settled = Phase9Offline.touchAndSettleOnSessionActive(game);
      check(settled.redeemedGoodsCount() == 0, "redeemLegacyGoods redeems 0 after fishing");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                      + " WHERE character_id=1 AND item_id='Material_Fishing_Fish02'")
              == 1L,
          "character_inventory still holds 1 Material_Fishing_Fish02 after redeemLegacyGoods");
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void testFullBagSameSecondFishingDeliversTwoMails() throws Exception {
    Path dir = Files.createTempDirectory("p9-fish-fullbag-mail-");
    var clock = new TestClock();
    try (var db = new Database(dir.resolve("fullbag.sqlite").toString(), SoloBalance.from(new Properties()))) {
      seedFullSchema(dir, db, 2);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        // Fill MATERIAL_TAB (cap=2) and CONSUME_TAB (cap=2, keeping bait in slot 0 with stack=5).
        st.execute(
            "INSERT INTO character_inventory"
                + "(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
                + "grade,durability,stack_count,equipped,tab) VALUES"
                + "(1,1,0,9101,0,'Filler_Mat',208,'LOW',100.0,1,0,3),"
                + "(1,2,1,9102,0,'Filler_Mat',208,'LOW',100.0,1,0,3),"
                + "(1,1,0,9103,0,'Consume_Fishing_Bait_01',207,'LOW',100.0,5,0,1),"
                + "(1,2,1,9104,0,'Filler_Con',209,'LOW',100.0,1,0,1)");
      }
      var game = new Phase9Endgame(db, 1, dir.toString(), clock);
      var world = createWaterWorld(dir);
      long baseCastSec = clock.sec;
      long settleSec = baseCastSec + 4L;
      long catchNanos = findNanosForFish(dir.toString(), baseCastSec, 1L, "Material_Fishing_Fish02");

      // Catch 1 at settleSec
      clock.sec = baseCastSec;
      world.observe(7, "town", new Vec(3, 1, 3), 100L);
      Packet prep1 = Phase9GameplayRouter.dispatch(game, requestPacket(0x5A69, new byte[0]), world, 7, 101L);
      check(prep1.opcode() == 0x99D6 && prep1.body()[0] == 0, "full-bag catch 1 prepare succeeds");
      clock.sec = settleSec;
      world.observe(7, "town", new Vec(3, 1, 3), catchNanos - 10L);
      Packet reply1 =
          Phase9GameplayRouter.dispatch(game, requestPacket(0x1893, new byte[0]), world, 7, catchNanos);
      PacketReader r1 = new PacketReader(reply1.body());
      check(r1.u32() == 0, "full-bag catch 1 status=0");
      r1.u32();
      check("Material_Fishing_Fish02".equals(QuestCodec.readString(r1)), "full-bag catch 1 fish id");
      check(r1.u8() == 0, "full-bag catch 1 inventoryFull=0 (delivered via mail)");

      // Catch 2 at the EXACT same settleSec and same loot.itemId()
      long catchNanos2 = catchNanos + 997L;
      clock.sec = baseCastSec;
      world.observe(7, "town", new Vec(3, 1, 3), catchNanos + 10L);
      Packet prep2 =
          Phase9GameplayRouter.dispatch(game, requestPacket(0x5A69, new byte[0]), world, 7, catchNanos + 11L);
      check(prep2.opcode() == 0x99D6 && prep2.body()[0] == 0, "full-bag catch 2 prepare succeeds");
      clock.sec = settleSec;
      world.observe(7, "town", new Vec(3, 1, 3), catchNanos2 - 10L);
      Packet reply2 =
          Phase9GameplayRouter.dispatch(game, requestPacket(0x1893, new byte[0]), world, 7, catchNanos2);
      PacketReader r2 = new PacketReader(reply2.body());
      check(r2.u32() == 0, "full-bag catch 2 status=0");
      r2.u32();
      check("Material_Fishing_Fish02".equals(QuestCodec.readString(r2)), "full-bag catch 2 fish id");
      check(r2.u8() == 0, "full-bag catch 2 inventoryFull=0 (delivered via mail)");

      check(
          scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=1") == 2L,
          "track2_mail receives 2 mails for same-second full-bag catches");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM p4_mail_delivery"
                      + " WHERE owner=1 AND source_key LIKE 'fishing_catch:1:"
                      + settleSec
                      + ":Material_Fishing_Fish02:%'")
              == 2L,
          "p4_mail_delivery records 2 unique same-second fishing_catch keys");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM mail_attachments"
                      + " WHERE item_id='Material_Fishing_Fish02' AND state='HELD'")
              == 2L,
          "mail_attachments holds 2 Material_Fishing_Fish02 items");
      check(game.count("Material_Fishing_Fish02") == 0L, "full-bag catches do not write p9_goods");
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void testGardenHarvestNoLegacyGoodsSkipRetention() throws Exception {
    Path dir = Files.createTempDirectory("p9-garden-single-source-");
    var clock = new TestClock();
    try (var db = new Database(dir.resolve("garden.sqlite").toString(), SoloBalance.from(new Properties()))) {
      seedFullSchema(dir, db, 16);
      var game = new Phase9Endgame(db, 1, dir.toString(), clock);

      // Online 0x4C03 harvest on slot 0 + offline harvest on slot 1
      game.sow("Plant_Low_Herb", 0);
      game.sow("Plant_Rare_Orchid", 1);
      clock.sec += 605L;

      Packet harvestReply =
          Phase9GameplayRouter.dispatch(
              game, requestPacket(0x4C03, new PacketWriter().u32(0).toByteArray()), null, 0, 0L);
      PacketReader hr = new PacketReader(harvestReply.body());
      check(harvestReply.opcode() == 0x044B && hr.u32() == 0, "0x4C03 online harvest succeeds");

      // Offline CLI harvest entrypoint reuses harvestReturningFirst
      game.harvest(1);

      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                      + " WHERE character_id=1 AND item_id='Plant_Harvest_Plant_Low_Herb'")
              == 1L,
          "online harvest writes single Plant_Harvest_Plant_Low_Herb to character_inventory");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                      + " WHERE character_id=1 AND item_id='Plant_Harvest_Plant_Rare_Orchid'")
              == 1L,
          "offline harvest writes single Plant_Harvest_Plant_Rare_Orchid to character_inventory");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM p9_goods WHERE owner=1 AND item LIKE 'Plant_Harvest_%'")
              == 0L,
          "p9_goods contains no Plant_Harvest_* entries");
      check(game.count("P9_Essence") == 4L, "P9_Essence credited (1 + 3 = 4)");

      var settled = Phase9Offline.touchAndSettleOnSessionActive(game);
      check(settled.redeemedGoodsCount() == 0, "redeemLegacyGoods redeems 0 after garden harvest");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM p9_goods WHERE owner=1 AND item NOT LIKE 'P9_%' AND n>0")
              == 0L,
          "no non-P9_ rows left in p9_goods to trigger SKIP loop");
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void deleteRecursive(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted(java.util.Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                }
              });
    } catch (Exception ignored) {
    }
  }

  public static void main(String[] args) throws Exception {
    testOnlineFishingSingleSourceNoRedeemDuplication();
    testFullBagSameSecondFishingDeliversTwoMails();
    testGardenHarvestNoLegacyGoodsSkipRetention();
    System.out.println("PASS Phase9HomesteadSingleSourceGrantRegression (" + passed + " checks)");
  }
}
