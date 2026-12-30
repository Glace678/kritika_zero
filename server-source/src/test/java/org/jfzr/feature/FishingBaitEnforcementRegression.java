// 【模块职责】验证 0x5A69/0x3C1B/0x1893 钓鱼全链路鱼饵权威校验、原子扣减与反白嫖闭环。
// 【上游入口与下游输出】独立回归入口；通过 Phase9GameplayRouter 与 Phase9HomesteadActivities 驱动 SQLite 事务验证。
// 【线程模型与不变量】包含单线程边界校验与 8 线程并发收杆验证，使用隔离临时库，不污染生产数据。
// 【修改后的验证入口】编译并运行 org.jfzr.feature.FishingBaitEnforcementRegression。
package org.jfzr.feature;

import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.physics.*;
import org.jfzr.protocol.*;
import org.jfzr.util.InventoryTabIndex;
import org.jfzr.util.SlotKey;

public final class FishingBaitEnforcementRegression {
  private static int assertions;

  private static final class TestClock extends Clock {
    long sec = 1_750_000_000L;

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
    Path dir = Files.createTempDirectory("fishing-bait-enforce-");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db =
        new Database(
            dir.resolve("fishing.db").toString(), org.jfzr.balance.SoloBalance.from(props))) {
      db.applySchema();
      Phase9Endgame.install(db);
      initFixture(db);
      ServerPhysicsWorld world = createWaterWorld(dir);
      TestClock clock = new TestClock();
      Phase9Endgame game = new Phase9Endgame(db, 1, dir.toString(), clock);

      testZeroBaitBlocked(db, game, world, clock);
      testInvalidExpiredAndNegativeRejected(db, game, world, clock);
      testDefaultOrderPrematureAndConcurrentCatch(db, game, world, clock);
      testStartFishingStandaloneAndNoDoubleCharge(db, game, world, clock);
      testTamperedCastWithoutValidBaitRejected(db, game, world, clock);

      System.out.println("FishingBaitEnforcementRegression PASS assertions=" + assertions);
    } finally {
      deleteTree(dir);
    }
  }

  private static void testZeroBaitBlocked(
      Database db, Phase9Endgame game, ServerPhysicsWorld world, TestClock clock) throws Exception {
    clearFishingAndInventory(db);
    world.observe(7, "town", new Vec(3, 1, 3), 100L);
    long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=1");

    Packet prep = Phase9GameplayRouter.dispatch(game, request(0x5A69, new byte[0]), world, 7, 101L);
    check(prep.opcode() == 0x99D6 && prep.body()[0] == 1, "0 鱼饵 0x5A69 必须拒绝");
    check(scalar(db, "SELECT count(*) FROM p9_fishing WHERE owner=1") == 0, "0 鱼饵不写入 p9_fishing");

    Packet startEmpty =
        Phase9GameplayRouter.dispatch(game, startFishingPacket(List.of(), 0, 0), world, 7, 102L);
    check(startEmpty.opcode() == 0x7899 && startEmpty.body()[0] == 1, "0 鱼饵空列表 0x3C1B 必须拒绝");

    Packet startSlot =
        Phase9GameplayRouter.dispatch(game, startFishingPacket(List.of(0), 1, 0), world, 7, 103L);
    check(startSlot.opcode() == 0x7899 && startSlot.body()[0] == 1, "0 鱼饵指定槽位 0x3C1B 必须拒绝");

    clock.sec += 5;
    world.observe(7, "town", new Vec(3, 1, 3), 5_000_000_100L);
    Packet catchReply =
        Phase9GameplayRouter.dispatch(game, request(0x1893, new byte[0]), world, 7, 5_000_000_105L);
    check(catchReply.opcode() == 0x92AD && catchReply.body()[0] == 1, "0 鱼饵强行 0x1893 必须失败");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore,
        "0 鱼饵强行 0x1893 金币增量为 0");
    check(game.count("P9_Essence") == 0, "0 鱼饵强行 0x1893 无精华产出");
    check(
        scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1") == 0,
        "0 鱼饵强行 0x1893 无渔获入包");
  }

  private static void testInvalidExpiredAndNegativeRejected(
      Database db, Phase9Endgame game, ServerPhysicsWorld world, TestClock clock) throws Exception {
    clearFishingAndInventory(db);
    int consumeTab = InventoryTabIndex.of("CONSUME_TAB");
    int equipTab = InventoryTabIndex.of("EQUIPMENT_TAB");
    insertInv(db, 1, consumeTab, 0, "Consume_HP_Potion", 3, null);
    insertInv(db, 1, consumeTab, 1, "Consume_Fishing_Bait_01", 2, "2020-01-01 00:00:00");
    insertInv(db, 1, equipTab, 2, "Equip_Bait_Charm", 1, null);
    world.observe(7, "town", new Vec(3, 1, 3), 10_000_000_000L);

    Packet prep =
        Phase9GameplayRouter.dispatch(
            game, request(0x5A69, new byte[0]), world, 7, 10_000_000_010L);
    check(prep.opcode() == 0x99D6 && prep.body()[0] == 1, "仅有非鱼饵/过期鱼饵/装备栏伪饵时 0x5A69 被拒");

    Packet nonBaitStart =
        Phase9GameplayRouter.dispatch(
            game, startFishingPacket(List.of(0), 1, 0), world, 7, 10_000_000_020L);
    check(nonBaitStart.body()[0] == 1, "0x3C1B 传入非鱼饵槽位被拒");

    Packet expiredStart =
        Phase9GameplayRouter.dispatch(
            game, startFishingPacket(List.of(1), 1, 0), world, 7, 10_000_000_030L);
    check(expiredStart.body()[0] == 1, "0x3C1B 传入已过期鱼饵槽位被拒");

    Packet negCountStart =
        Phase9GameplayRouter.dispatch(
            game, startFishingPacket(List.of(1), -1, 0), world, 7, 10_000_000_040L);
    check(negCountStart.body()[0] == 1, "0x3C1B 传入负数参数被拒");

    rejects(
        () -> game.prepareWithBaitItem(world, 7, 10_000_000_050L, "Consume_HP_Potion"),
        "prepareWithBaitItem 拒绝非鱼饵模板 ID");
    rejects(
        () -> game.prepareWithBaitItem(world, 7, 10_000_000_060L, "Consume_Fishing_Bait_01"),
        "prepareWithBaitItem 拒绝已过期鱼饵");
    rejects(
        () -> {
          try (Connection conn = db.open()) {
            HomesteadInventoryBridge.consumeBaitById(conn, 1, "Consume_Fishing_Bait_01", -1, clock.sec);
          }
        },
        "负数扣减数量被拒");

    check(scalar(db, "SELECT count(*) FROM p9_fishing WHERE owner=1") == 0, "非法请求后 p9_fishing 无脏写入");
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=1",
                consumeTab)
            == 2,
        "过期鱼饵数量未被扣减");
  }

  private static void testDefaultOrderPrematureAndConcurrentCatch(
      Database db, Phase9Endgame game, ServerPhysicsWorld world, TestClock clock) throws Exception {
    clearFishingAndInventory(db);
    int consumeTab = InventoryTabIndex.of("CONSUME_TAB");
    insertInv(db, 1, consumeTab, 0, "Consume_Fishing_Bait_02", 2, null);
    insertInv(db, 1, consumeTab, 1, "Consume_Fishing_Bait_01", 2, "2099-01-01 00:00:00");
    world.observe(7, "town", new Vec(3, 1, 3), 20_000_000_000L);

    Packet prep =
        Phase9GameplayRouter.dispatch(
            game, request(0x5A69, new byte[0]), world, 7, 20_000_000_010L);
    check(prep.opcode() == 0x99D6 && prep.body()[0] == 0, "持有效鱼饵 0x5A69 成功");
    check(
        "Consume_Fishing_Bait_01".equals(textScalar(db, "SELECT bait_item_id FROM p9_fishing WHERE owner=1")),
        "按默认鱼饵顺序优先选用 Consume_Fishing_Bait_01 并持久化");
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_id='Consume_Fishing_Bait_01'")
            == 1,
        "Consume_Fishing_Bait_01 原子扣减 1 份");
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_id='Consume_Fishing_Bait_02'")
            == 2,
        "Consume_Fishing_Bait_02 未被误扣");

    // 未到期 0 秒秒收（C3_PREMATURE_FISH_CATCH_0S）必须拦截且保留准备态
    Packet premature =
        Phase9GameplayRouter.dispatch(
            game, request(0x1893, new byte[0]), world, 7, 20_000_000_020L);
    check(premature.opcode() == 0x92AD && premature.body()[0] == 1, "0 秒未到期 0x1893 拦截");
    check(scalar(db, "SELECT count(*) FROM p9_fishing WHERE owner=1") == 1, "未到期拦截后准备态保留");

    // 到期后 8 线程并发 0x1893，仅允许 1 次领奖
    clock.sec += 4;
    world.observe(7, "town", new Vec(3, 1, 3), 24_000_000_000L);
    long essenceBefore = game.count("P9_Essence");
    int threads = 8;
    CyclicBarrier barrier = new CyclicBarrier(threads);
    AtomicInteger ok = new AtomicInteger();
    AtomicInteger fail = new AtomicInteger();
    try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        long nanos = 24_000_000_010L + i;
        futures.add(
            pool.submit(
                () -> {
                  try {
                    barrier.await();
                    Packet reply =
                        Phase9GameplayRouter.dispatch(
                            game, request(0x1893, new byte[0]), world, 7, nanos);
                    if (reply.opcode() == 0x92AD && reply.body()[0] == 0) {
                      ok.incrementAndGet();
                    } else {
                      fail.incrementAndGet();
                    }
                  } catch (Exception ex) {
                    throw new RuntimeException(ex);
                  }
                }));
      }
      for (Future<?> f : futures) {
        f.get();
      }
    }
    check(ok.get() == 1 && fail.get() == threads - 1, "并发 0x1893 严格单次成功");
    check(game.count("P9_Essence") == essenceBefore + 1, "并发 0x1893 仅发放 1 次奖励");
    check(scalar(db, "SELECT count(*) FROM p9_fishing WHERE owner=1") == 0, "收杆后清空准备态");
  }

  private static void testStartFishingStandaloneAndNoDoubleCharge(
      Database db, Phase9Endgame game, ServerPhysicsWorld world, TestClock clock) throws Exception {
    clearFishingAndInventory(db);
    int consumeTab = InventoryTabIndex.of("CONSUME_TAB");
    insertInv(db, 1, consumeTab, 3, "Consume_Fishing_Bait_02", 3, null);
    insertInv(db, 1, consumeTab, 4, "Consume_HP_Potion", 1, null);
    world.observe(7, "town", new Vec(3, 1, 3), 30_000_000_000L);

    // 1. 直接发送 0x3C1B([3]) 开钓，原子扣减 1 份鱼饵并可正常收杆
    Packet start =
        Phase9GameplayRouter.dispatch(
            game, startFishingPacket(List.of(3), 1, 0), world, 7, 30_000_000_010L);
    check(start.opcode() == 0x7899 && start.body()[0] == 0, "0x3C1B 显式有效鱼饵槽位开钓成功");
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=3",
                consumeTab)
            == 2,
        "0x3C1B 原子扣减 1 份鱼饵");
    clock.sec += 4;
    world.observe(7, "town", new Vec(3, 1, 3), 34_000_000_000L);
    Packet catch1 =
        Phase9GameplayRouter.dispatch(
            game, request(0x1893, new byte[0]), world, 7, 34_000_000_010L);
    check(catch1.opcode() == 0x92AD && catch1.body()[0] == 0, "0x3C1B 开钓到期后 0x1893 正常领奖");

    // 2. 0x5A69 -> 0x3C1B([]) 组合仅扣减 1 份鱼饵，不重复扣费
    Packet prep =
        Phase9GameplayRouter.dispatch(
            game, request(0x5A69, new byte[0]), world, 7, 34_000_000_020L);
    check(prep.body()[0] == 0, "0x5A69 开钓成功");
    Packet confirm =
        Phase9GameplayRouter.dispatch(
            game, startFishingPacket(List.of(), 0, 0), world, 7, 34_000_000_030L);
    check(confirm.body()[0] == 0, "0x5A69 后紧接 0x3C1B([]) 确认成功");
    Packet badConfirm =
        Phase9GameplayRouter.dispatch(
            game, startFishingPacket(List.of(4), 0, 0), world, 7, 34_000_000_040L);
    check(badConfirm.body()[0] == 1, "0x5A69 后 0x3C1B 指向非鱼饵槽位被拒");
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=3",
                consumeTab)
            == 1,
        "0x5A69 + 0x3C1B 组合仅扣减 1 份鱼饵");
    clock.sec += 4;
    world.observe(7, "town", new Vec(3, 1, 3), 38_000_000_000L);
    Packet catch2 =
        Phase9GameplayRouter.dispatch(
            game, request(0x1893, new byte[0]), world, 7, 38_000_000_010L);
    check(catch2.opcode() == 0x92AD && catch2.body()[0] == 0, "0x5A69 + 0x3C1B 到期后 0x1893 成功");
  }

  private static void testTamperedCastWithoutValidBaitRejected(
      Database db, Phase9Endgame game, ServerPhysicsWorld world, TestClock clock) throws Exception {
    clearFishingAndInventory(db);
    long now = clock.sec;
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO p9_fishing(owner,at,actor,bait_item_id) VALUES(1,?,7,'')")) {
      ps.setLong(1, now);
      ps.executeUpdate();
    }
    clock.sec += 5;
    world.observe(7, "town", new Vec(3, 1, 3), 45_000_000_000L);
    Packet reply =
        Phase9GameplayRouter.dispatch(
            game, request(0x1893, new byte[0]), world, 7, 45_000_000_010L);
    check(reply.opcode() == 0x92AD && reply.body()[0] == 1, "缺失有效鱼饵凭证的 p9_fishing 行在 0x1893 被拒");
  }

  private static Packet request(int opcode, byte[] payload) {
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

  private static Packet startFishingPacket(List<Integer> slots, int countParam, int flag) {
    PacketWriter w = new PacketWriter();
    w.u16(OpcodeHash.hash16("BaitSlotIndex"));
    w.u16(Phase8EconomyCodec.ARRAY_TAG);
    w.u32(slots.size());
    for (int slot : slots) {
      w.u32(slot);
    }
    w.u32(countParam);
    w.u8(flag);
    return request(0x3C1B, w.toByteArray());
  }

  private static void initFixture(Database db) throws Exception {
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
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'angler','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
              + " VALUES(1,10,0,'Angler1',1,60,1000)");
    }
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

  private static void clearFishingAndInventory(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.executeUpdate("DELETE FROM p9_fishing WHERE owner=1");
      st.executeUpdate("DELETE FROM character_inventory WHERE character_id=1");
    }
  }

  private static void insertInv(
      Database db, long charId, int tab, int slot, String itemId, int count, String expireTime)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
                    + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,"
                    + "expire_time,tab) VALUES(?,?,?,?,0,?,0,'LOW',100,?,0,?,?)")) {
      ps.setLong(1, charId);
      ps.setLong(2, SlotKey.of(slot));
      ps.setInt(3, slot);
      ps.setLong(4, 10_000L + tab * 100L + slot);
      ps.setString(5, itemId);
      ps.setInt(6, count);
      ps.setString(7, expireTime);
      ps.setInt(8, tab);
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
        check(rs.next(), "scalar query returned row: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private static String textScalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "textScalar query returned row: " + sql);
      return rs.getString(1);
    }
  }

  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private static void rejects(Action action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    } catch (Exception other) {
      throw new AssertionError("Expected IllegalArgumentException for: " + message, other);
    }
    throw new AssertionError("Expected rejection but succeeded: " + message);
  }

  private static void check(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError("Assertion failed: " + message);
    }
    assertions++;
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
