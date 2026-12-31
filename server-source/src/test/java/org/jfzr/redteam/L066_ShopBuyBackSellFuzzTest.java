/* 【模块职责】验证 L066 双路由反套利、禁售标志解析、指纹 SQL 一致性与部分堆叠同步的等价性矩阵与模糊测试。
 * 【上游入口与下游输出】独立运行 main 入口，调用 L066_DualRouteShopParityGuard 并使用内存 SQLite 核验 SQL 表达式一致性。
 * 【线程模型与不变量】单线程确定性伪随机（固定种子）+ 内存 SQLite；任意判定分裂或同步数量偏差立即抛出异常失败。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持禁售标志矩阵、合成宠物/宝石套利矩阵、部分堆叠同步及 SQL 指纹四组断言完整。
 */

package org.jfzr.redteam;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Properties;
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.BuyBackService;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.feature.P12TownConvenienceService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L066_DualRouteShopParityGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L066_ShopBuyBackSellFuzzTest {
  private static final long FUZZ_SEED = 0x0660_2026L;

  private L066_ShopBuyBackSellFuzzTest() {}

  public static void main(String[] args) throws Exception {
    int checks = 0;
    checks += verifyUnsellableFlagMatrix();
    checks += verifyCatalogFingerprintSqlParity();
    checks += verifyAntiArbitrageCeilingMatrix();
    checks += verifyPartialStackSyncMatrix();
    checks += verifyDualRouteRandomizedFuzzParity();
    checks += verifyWiredDualRouteEndToEndParity();
    System.out.println("PASS L066_ShopBuyBackSellFuzzTest checks=" + checks);
  }

  private static int verifyUnsellableFlagMatrix() {
    List<String> unsellableCases =
        List.of(
            "false", "FALSE", "False", " false ", "\tfalse\n",
            "no", "NO", "No", " no ", "\tNo\r",
            "n", "N", " n ", " N ", "\tn\n",
            "0", " 0 ", "\t0\r\n");
    int count = 0;
    for (String raw : unsellableCases) {
      boolean routeFa1fSellable = L066_DualRouteShopParityGuard.isSellableFlag(raw);
      boolean routeBe87Sellable = !L066_DualRouteShopParityGuard.isUnsellableFlag(raw);
      need(!routeFa1fSellable, "0xFA1F 必须拒绝禁售标志: [" + raw + "]");
      need(!routeBe87Sellable, "0xBE87 必须拒绝禁售标志: [" + raw + "]");
      need(routeFa1fSellable == routeBe87Sellable, "双路由禁售判定必须等价: [" + raw + "]");
      count++;
    }

    String[] sellableCases = {null, "", "   ", "\t\n", "true", "TRUE", " true ", "yes", "y", "Y", "1", " 1 "};
    for (String raw : sellableCases) {
      boolean routeFa1fSellable = L066_DualRouteShopParityGuard.isSellableFlag(raw);
      boolean routeBe87Sellable = !L066_DualRouteShopParityGuard.isUnsellableFlag(raw);
      need(routeFa1fSellable, "0xFA1F 应放行可售标志: [" + raw + "]");
      need(routeBe87Sellable, "0xBE87 应放行可售标志: [" + raw + "]");
      need(routeFa1fSellable == routeBe87Sellable, "双路由可售判定必须等价: [" + raw + "]");
      count++;
    }
    return count;
  }

  private static int verifyCatalogFingerprintSqlParity() throws Exception {
    String[] samples = {
      null, "", "  ", "true", "yes", "1", "y",
      "false", " false ", "FALSE", "no", " NO ", "n", "N", " n ", " N ", "0", " 0 "
    };
    int expectedSellable = 0;
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:");
        Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, CanSellTotheShop TEXT)");
      try (PreparedStatement insert =
          conn.prepareStatement("INSERT INTO ItemInfo(row_id, CanSellTotheShop) VALUES (?, ?)")) {
        for (int i = 0; i < samples.length; i++) {
          insert.setInt(1, i + 1);
          insert.setString(2, samples[i]);
          insert.executeUpdate();
          if (L066_DualRouteShopParityGuard.isSellableFlag(samples[i])) {
            expectedSellable++;
          }
        }
      }
      String sql = "SELECT " + L066_DualRouteShopParityGuard.CAN_SELL_SQL_SUM_EXPR + " FROM ItemInfo";
      try (ResultSet rs = stmt.executeQuery(sql)) {
        need(rs.next(), "SQLite 指纹汇总查询必须返回结果行");
        int sqlSellable = rs.getInt(1);
        need(
            sqlSellable == expectedSellable,
            "目录指纹 SQL 可售计数(" + sqlSellable + ")必须严格等于 Java 守卫计数(" + expectedSellable + ")");
      }
    }
    return 1;
  }

  private static int verifyAntiArbitrageCeilingMatrix() {
    int count = 0;
    // 合成宠物：<= 500 放行，> 500 双路由一致拒绝
    assertAllowed("P12_Pet_Wolf", 1L, OptionalLong.empty());
    assertAllowed("P12_Pet_Wolf", 500L, OptionalLong.empty());
    assertAllowed("P12_Pet_Wolf", 500L, OptionalLong.of(500L));
    assertRejected("P12_Pet_Wolf", 501L, OptionalLong.empty());
    assertRejected("P12_Pet_Dragon", 9999L, OptionalLong.of(10_000L));
    assertRejected("P12_Pet_Wolf", 400L, OptionalLong.of(300L));
    count += 6;

    // 合成宝石：<= 250 放行，> 250 双路由一致拒绝
    assertAllowed("Jewel_Tier_1", 1L, OptionalLong.empty());
    assertAllowed("Jewel_Tier_3", 250L, OptionalLong.empty());
    assertAllowed("Jewel_Tier_3", 250L, OptionalLong.of(250L));
    assertRejected("Jewel_Tier_1", 251L, OptionalLong.empty());
    assertRejected("Jewel_Tier_5", 5000L, OptionalLong.of(8000L));
    assertRejected("Jewel_Tier_2", 200L, OptionalLong.of(150L));
    count += 6;

    // 普通物品：非正售价与超商店买价底线拒绝
    assertAllowed("Potion_HP_Small", 120L, OptionalLong.of(120L));
    assertAllowed("Potion_HP_Small", 80L, OptionalLong.of(120L));
    assertAllowed("Potion_HP_Small", 999L, OptionalLong.empty());
    assertRejected("Potion_HP_Small", 121L, OptionalLong.of(120L));
    assertRejected("Potion_HP_Small", 0L, OptionalLong.empty());
    assertRejected("Potion_HP_Small", -10L, OptionalLong.of(100L));
    assertRejected(null, 0L, OptionalLong.empty());
    count += 7;
    return count;
  }

  private static int verifyPartialStackSyncMatrix() {
    int count = 0;
    // 核心场景：10 个药水卖 3 个，剩余必须严格为 7（非硬编码 0）
    int remPartial = L066_DualRouteShopParityGuard.safeRemainingStack(10, 3);
    need(remPartial == 7, "10 卖 3 剩余数量必须为 7，实际=" + remPartial);
    InventorySlotSync partialSync = L066_DualRouteShopParityGuard.buildSlotSync(1, 4, 10, 3);
    need(
        partialSync.tab() == 1 && partialSync.slot() == 4 && partialSync.acquiredDelta() == 7,
        "InventorySlotSync 部分堆叠同步必须携带 remaining=7，实际=" + partialSync);
    count += 2;

    // 整组售出：剩余为 0
    int remFull = L066_DualRouteShopParityGuard.safeRemainingStack(10, 10);
    need(remFull == 0, "10 卖 10 剩余数量必须为 0，实际=" + remFull);
    InventorySlotSync fullSync = L066_DualRouteShopParityGuard.buildSlotSync(0, 2, 1, 1);
    need(fullSync.acquiredDelta() == 0, "1 卖 1 同步数量必须为 0");
    count += 2;

    // 非法边界：拒绝负值、0 售出、超堆叠扣减、负槽位坐标
    int[][] invalidStacks = {{0, 1}, {-5, 1}, {10, 0}, {10, -2}, {10, 11}};
    for (int[] pair : invalidStacks) {
      assertStackRejected(pair[0], pair[1]);
      count++;
    }
    assertSlotSyncRejected(-1, 0, 10, 3);
    assertSlotSyncRejected(0, -1, 10, 3);
    count += 2;
    return count;
  }

  private static int verifyDualRouteRandomizedFuzzParity() {
    Random rng = new Random(FUZZ_SEED);
    String[] prefixes = {"P12_Pet_", "Jewel_Tier_", "Mat_Ore_", "Potion_"};
    String[] flags = {null, "", "true", "false", "no", "n", "N", " false ", "0", " 0 ", "1", "yes"};
    int iterations = 200;
    for (int i = 0; i < iterations; i++) {
      String itemId = prefixes[rng.nextInt(prefixes.length)] + rng.nextInt(100);
      String flag = flags[rng.nextInt(flags.length)];
      long unitPrice = rng.nextInt(1200) - 50;
      OptionalLong minBuy = rng.nextBoolean() ? OptionalLong.of(rng.nextInt(1000)) : OptionalLong.empty();
      int beforeStack = 1 + rng.nextInt(99);
      int soldCount = 1 + rng.nextInt(beforeStack);

      boolean be87Allowed = simulateSingleSellRoute(itemId, flag, unitPrice, minBuy);
      boolean fa1fAllowed = simulateBatchSellRoute(itemId, flag, unitPrice, minBuy);
      need(
          be87Allowed == fa1fAllowed,
          "随机模糊样本双路由判定不一致: item=" + itemId + ", flag=" + flag + ", price=" + unitPrice);

      int remaining = L066_DualRouteShopParityGuard.safeRemainingStack(beforeStack, soldCount);
      need(remaining == beforeStack - soldCount, "模糊样本剩余堆叠不一致");
    }
    return iterations;
  }

  private static boolean simulateSingleSellRoute(
      String itemId, String canSellFlag, long unitPrice, OptionalLong minBuy) {
    if (L066_DualRouteShopParityGuard.isUnsellableFlag(canSellFlag)) {
      return false;
    }
    return checkUnifiedPrice(itemId, unitPrice, minBuy);
  }

  private static boolean simulateBatchSellRoute(
      String itemId, String canSellFlag, long unitPrice, OptionalLong minBuy) {
    if (!L066_DualRouteShopParityGuard.isSellableFlag(canSellFlag)) {
      return false;
    }
    return checkUnifiedPrice(itemId, unitPrice, minBuy);
  }

  private static boolean checkUnifiedPrice(
      String itemId, long unitPrice, OptionalLong minBuy) {
    try {
      L066_DualRouteShopParityGuard.enforceUnifiedAntiArbitrage(itemId, unitPrice, minBuy);
      return true;
    } catch (BusinessRejectionException rejected) {
      return false;
    }
  }

  private static void assertAllowed(String itemId, long unitPrice, OptionalLong minBuy) {
    L066_DualRouteShopParityGuard.enforceUnifiedAntiArbitrage(itemId, unitPrice, minBuy);
  }

  private static void assertRejected(String itemId, long unitPrice, OptionalLong minBuy) {
    try {
      L066_DualRouteShopParityGuard.enforceUnifiedAntiArbitrage(itemId, unitPrice, minBuy);
    } catch (BusinessRejectionException expected) {
      return;
    }
    throw new AssertionError("预期拒绝但被放行: item=" + itemId + ", price=" + unitPrice);
  }

  private static void assertStackRejected(int beforeStack, int soldCount) {
    try {
      L066_DualRouteShopParityGuard.safeRemainingStack(beforeStack, soldCount);
    } catch (BusinessRejectionException expected) {
      return;
    }
    throw new AssertionError("预期拒绝非法堆叠扣减: before=" + beforeStack + ", sold=" + soldCount);
  }

  private static void assertSlotSyncRejected(int tab, int slot, int beforeStack, int soldCount) {
    try {
      L066_DualRouteShopParityGuard.buildSlotSync(tab, slot, beforeStack, soldCount);
    } catch (BusinessRejectionException expected) {
      return;
    }
    throw new AssertionError("预期拒绝非法槽位同步: tab=" + tab + ", slot=" + slot);
  }

  private static int verifyWiredDualRouteEndToEndParity() throws Exception {
    int checks = 0;
    String vendor = "Gilbert";
    Path dir = Files.createTempDirectory("l066-dual-route-e2e-");
    Path dbPath = dir.resolve("fixture.db");
    try (var db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedWiredShopFixture(db, vendor);
      var stateDao = new P12WaveStateDao(db);
      var ch = new EmbeddedChannel();
      try (var ctx = openGameContext(dir, db)) {
        // 1. P12_Pet_* > 500, Jewel_Tier_* > 250, CanSellTotheShop='n'/' N ' rejected on BOTH routes
        for (int slot : new int[] {0, 1, 2, 3}) {
          boolean be87Rejected = isTownShopSellRejected(db, vendor, 1, slot, 1);
          var fa1fRes = P12TownConvenienceService.sellInventoryItemsAtomic(
              stateDao, 1, List.of(new P12StockSaveBridge.SellItemRequest(1, slot, 1)), vendor, true);
          need(be87Rejected, "0xBE87 必须拒绝违规槽位 slot=" + slot);
          need(fa1fRes.rejected(), "0xFA1F 必须拒绝违规槽位 slot=" + slot);
          checks += 2;
        }
        need(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 1_000_000L,
            "被拒绝的出售不得修改金币");
        checks++;

        // 2. Boundary-allowed synthetic pet (500) and jewel (250) succeed on both routes (partial 1/2)
        long goldAfterPet = TownShopSync.sell(db, 1L, vendor, 1, 4, 1);
        need(goldAfterPet == 1_000_500L, "0xBE87 合法宠物(500)出售应成功，actual=" + goldAfterPet);
        var fa1fJewel = P12TownConvenienceService.sellInventoryItemsAtomic(
            stateDao, 1, List.of(new P12StockSaveBridge.SellItemRequest(1, 5, 1)), vendor, true);
        need(fa1fJewel.applied() && fa1fJewel.secondaryValue() == 1_000_750L,
            "0xFA1F 合法宝石(250)出售应成功，actual=" + fa1fJewel);
        need(fa1fJewel.syncedSlots().size() == 1 && fa1fJewel.syncedSlots().getFirst().acquiredDelta() == 1,
            "0xFA1F 合法宝石 2 卖 1 的 InventorySlotSync 剩余数量必须为 1，actual=" + fa1fJewel.syncedSlots());
        checks += 3;

        // 3. Online 0xFA1F partial sell (5 potions -> sell 2):
        //    slot sync remaining=3, 60812 StackCount=3, 9317 gold sync, AND 0x1561 RebuyWire.publish!
        Session online = new Session("l066-e2e", ch, Stage.GAME);
        online.account("LedgerAlice");
        ctx.sessions().claimAccountOwnership(online);
        online.accountId(101L);
        online.characterId(1);
        online.playerSerial(501);
        online.villageEntry(true);
        online.combatPlayerHp(100.0);
        online.questNpc(10, vendor);
        drainPackets(ch);

        byte[] batchBody = buildBatchSell(ItemHash.of(vendor), new int[][] {{1, 6, 2}});
        need(
            P12WaveRouter.tryHandle(
                ctx, online, signed(P12InventoryTransformService.OP_SHOP_SELL_ITEMS, batchBody)),
            "在线 0xFA1F 部分出售必须被处理");
        List<Packet> frames = drainPackets(ch);

        need(frames.stream().anyMatch(p -> p.opcode() == 9317), "在线 0xFA1F 必须下发 9317 金币同步");
        List<Packet> invSync = frames.stream().filter(p -> p.opcode() == 60812).toList();
        need(invSync.size() == 1, "在线 0xFA1F 部分出售应下发 1 条 60812 槽位更新");
        Map<String, Object> decoded60812 = ActorInventoryNativeCodec.decode(60812, invSync.getFirst().body()).values();
        @SuppressWarnings("unchecked")
        Map<String, Object> itemInfo = (Map<String, Object>) decoded60812.get("ItemInfo");
        need(((Number) itemInfo.get("StackCount")).longValue() == 3L,
            "60812 部分出售剩余数量必须为 3，actual=" + itemInfo.get("StackCount"));
        need(frames.stream().anyMatch(p -> p.opcode() == 0x1561),
            "在线 0xFA1F 可回购出售提交后必须触发 RebuyWire.publish 下发 0x1561 回购预览");
        need(scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=6") == 3L,
            "数据库药水堆叠应保留 3");
        need(scalar(db, "SELECT count(*) FROM track2_merchant_preview") >= 1L,
            "track2_merchant_preview 必须记录回购预览快照");
        var offers = new BuyBackService(db).list(1L, vendor);
        need(offers.stream().anyMatch(o -> "Potion".equals(o.item()) && o.count() == 2),
            "BuyBackService.list 必须包含刚出售的 2 个药水");
        checks += 7;
        P12WaveRouter.shutdownBatchEngine(db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
        ch.finishAndReleaseAll();
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir.resolve("fixture.db-wal"));
      Files.deleteIfExists(dir.resolve("fixture.db-shm"));
      Files.deleteIfExists(dir);
    }
    return checks;
  }

  private static void seedWiredShopFixture(Database db, String vendor) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      new P12WaveStateDao(db).ensureSchema(conn);
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
          + "tab INTEGER NOT NULL DEFAULT 0, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
          + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
          + "item_row_id INTEGER DEFAULT 0, item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, "
          + "grade TEXT DEFAULT 'COMMON', durability REAL DEFAULT 100.0, enhance_level INTEGER NOT NULL DEFAULT 0, "
          + "equipped INTEGER NOT NULL DEFAULT 0, option_choice TEXT, expire_time TEXT, "
          + "created_at TEXT DEFAULT '2026-01-01')");
      st.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing("
          + "instance_id INTEGER, character_id INTEGER, misses INTEGER DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT)");
      st.execute("INSERT INTO ClassInfo(row_id,ClassType,Id) VALUES (1,1,'F_WARRIOR')");
      st.execute("CREATE TABLE IF NOT EXISTS FixedNpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, Shop_table TEXT, Shop_row_id INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, IsCanonical INTEGER NOT NULL DEFAULT 1)");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
          + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, SellPrice INTEGER, PriceCategory TEXT DEFAULT 'NORMAL', "
          + "Grade TEXT DEFAULT 'COMMON', ItemLevel INTEGER DEFAULT 1, CanSellTotheShop TEXT DEFAULT 'true', "
          + "MaxStackCount INTEGER DEFAULT 99, InventoryTab TEXT DEFAULT 'CONSUME', "
          + "EquipInfo_MaxDurability REAL DEFAULT 100.0, EquipInfo_EquipPart TEXT DEFAULT 'NONE', "
          + "src_file TEXT DEFAULT 'Item.xml', "
          + "EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS SellItem("
          + "row_id INTEGER PRIMARY KEY, RowKind TEXT, Shop_row_id INTEGER, Id TEXT, "
          + "OutputItemId TEXT, Price_Gold INTEGER, OutputItemStackCount INTEGER)");
      st.execute("INSERT INTO ShopInfo(row_id,Id,IsCanonical) VALUES (1,'Shop_Gilbert',1)");
      st.execute("INSERT INTO FixedNpcInfo(row_id,Id,Shop_table,Shop_row_id) VALUES (1,'" + vendor + "','ShopInfo',1)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,SellPrice,CanSellTotheShop) VALUES "
          + "(2,'Potion',250,'true'),"
          + "(101,'P12_Pet_Over',501,'true'),"
          + "(102,'Jewel_Tier_Over',251,'true'),"
          + "(103,'NoSell_Lower_N',100,'n'),"
          + "(104,'NoSell_Upper_N',100,' N '),"
          + "(105,'P12_Pet_Ok',500,'true'),"
          + "(106,'Jewel_Tier_Ok',250,'true')");
      st.execute("INSERT INTO account(id,login,password_hash) VALUES (101,'LedgerAlice','')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia) "
          + "VALUES (1,101,0,'Alice',1,60,1000000,10000)");
      st.execute("INSERT INTO character_inventory("
          + "id,character_id,tab,slot_index,slot_key,item_serial,item_serial_hi,item_row_id,item_id,stack_count,grade,durability,equipped) VALUES "
          + "(1,1,1,0,65536,9501,0,101,'P12_Pet_Over',2,'COMMON',100.0,0),"
          + "(2,1,1,1,65537,9502,0,102,'Jewel_Tier_Over',2,'COMMON',100.0,0),"
          + "(3,1,1,2,65538,9503,0,103,'NoSell_Lower_N',2,'COMMON',100.0,0),"
          + "(4,1,1,3,65539,9504,0,104,'NoSell_Upper_N',2,'COMMON',100.0,0),"
          + "(5,1,1,4,65540,9505,0,105,'P12_Pet_Ok',2,'COMMON',100.0,0),"
          + "(6,1,1,5,65541,9506,0,106,'Jewel_Tier_Ok',2,'COMMON',100.0,0),"
          + "(7,1,1,6,65542,9507,0,2,'Potion',5,'COMMON',100.0,0)");
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static Packet signed(int opcode, byte[] body) {
    byte[] wire = Arrays.copyOf(body, body.length + 3);
    byte[] frame = new PacketWriter().u16(FrameCodec.HEADER_LEN + wire.length)
        .u16(FrameCodec.HASH_NETSTREAM).u16(opcode).bytes(body).u8(0).toByteArray();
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

  private static boolean isTownShopSellRejected(
      Database db, String vendor, int tab, int slot, int count) throws Exception {
    try {
      TownShopSync.sell(db, 1L, vendor, tab, slot, count);
      return false;
    } catch (BusinessRejectionException | IllegalArgumentException expected) {
      return true;
    }
  }

  private static byte[] buildBatchSell(int fixedNpcHash, int[][] entries) {
    var writer = new PacketWriter()
        .u32(Integer.toUnsignedLong(fixedNpcHash))
        .u16(OpcodeHash.hash16("Items"))
        .u16(P12BinaryWireCodec.ARRAY_TYPE_TAG)
        .u32(entries.length);
    int element = OpcodeHash.hash16("Apple::Protocol::ToServer::ShopSystem::SellItems::Item");
    for (int i = 0; i < entries.length; i++) {
      writer.u16(P12BinaryWireCodec.itemTag16(i)).u16(element)
          .u32(entries[i][0]).u32(entries[i][1]).u32(entries[i][2]);
    }
    return writer.toByteArray();
  }

  private static GameContext openGameContext(Path dir, Database db) throws Exception {
    String prevDb = System.getProperty("jfzr.db.path");
    System.setProperty("jfzr.db.path", dir.resolve("fixture.db").toString());
    try {
      ServerConfig config = ServerConfig.load();
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } finally {
      if (prevDb == null) {
        System.clearProperty("jfzr.db.path");
      } else {
        System.setProperty("jfzr.db.path", prevDb);
      }
    }
  }

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    List<Packet> out = new ArrayList<>();
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int pos = 0;
          while (pos + FrameCodec.HEADER_LEN <= raw.length) {
            int len = (raw[pos] & 0xFF) | ((raw[pos + 1] & 0xFF) << 8);
            int op = (raw[pos + 4] & 0xFF) | ((raw[pos + 5] & 0xFF) << 8);
            byte[] body = Arrays.copyOfRange(raw, pos + FrameCodec.HEADER_LEN, pos + len);
            out.add(new Packet(op, body));
            pos += len;
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  private static void need(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
