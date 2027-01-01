// 【模块职责】专项验证 FeatureShopPurchases 尾随字节强校验、规范化业务防重放键与 printable 限长解码。
// 【上游入口与下游输出】在隔离临时 SQLite 库中通过反射调用 FeatureShopPurchases 入口与辅助方法，校验落库余额与 0x0591 回执。
// 【线程模型与不变量】所有测试数据均在临时目录合成，不接触真实存档；同窗口内篡改无关字节必须命中同一 requestKey 且不得重复扣款。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 FeatureShopPurchases 校验或防重放逻辑后同步运行本测试与 InventoryCreditRegression。
package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeatureHandler;
import org.jfzr.feature.FeaturePackets;
import org.jfzr.feature.FeatureService;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L146FeatureShopReplayGuardTest {
  private static final int OP_EXPAND_INVENTORY = 25353;
  private static final int OP_MEMBERSHIP_PURCHASE = 0x16C3;

  private L146FeatureShopReplayGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l146-shop-replay-guard-");
    try {
      verifyPrintableBoundedAndSafe();
      verifyMembershipTrailingAndReplay(tempDir.resolve("membership.sqlite"));
      verifyPurchaseTrailingAndCanonicalKey(tempDir.resolve("purchase.sqlite"));
      verifyExpandLengthAndCanonicalKey(tempDir.resolve("expand.sqlite"));
      System.out.println("PASS L146FeatureShopReplayGuardTest");
    } finally {
      cleanupDir(tempDir);
    }
  }

  private static void verifyPrintableBoundedAndSafe() throws Exception {
    Method printable = findMethod("org.jfzr.feature.FeatureShopPurchases", "printable", byte[].class);
    require("".equals(printable.invoke(null, new Object[] {null})), "printable(null) must return empty");
    require("".equals(printable.invoke(null, new Object[] {new byte[0]})), "printable(empty) must return empty");

    byte[] asciiAndU16 = concat(
        "SHOPITEM\0\0".getBytes(StandardCharsets.US_ASCII),
        "HELLO123".getBytes(StandardCharsets.UTF_16LE));
    String shortOut = (String) printable.invoke(null, new Object[] {asciiAndU16});
    require(shortOut.contains("SHOPITEM"), "printable must preserve short ASCII run: " + shortOut);
    require(shortOut.contains("U16:HELLO123|"), "printable must preserve short UTF-16LE run: " + shortOut);

    byte[] hugeAscii = new byte[64 * 1024];
    Arrays.fill(hugeAscii, (byte) 'A');
    String hugeAsciiOut = (String) printable.invoke(null, new Object[] {hugeAscii});
    require(hugeAsciiOut.length() == 128,
        "64 KiB ASCII payload must cap at 128 chars, got=" + hugeAsciiOut.length());

    byte[] hugeU16 = new byte[64 * 1024];
    for (int i = 0; i < hugeU16.length; i += 2) {
      hugeU16[i] = (byte) 'B';
      hugeU16[i + 1] = 0;
    }
    String hugeU16Out = (String) printable.invoke(null, new Object[] {hugeU16});
    require(hugeU16Out.equals("U16:" + "B".repeat(64) + "|"),
        "64 KiB UTF-16LE payload must cap at 128 bytes (64 chars), got=" + hugeU16Out.length());
  }

  private static void verifyMembershipTrailingAndReplay(Path dbPath) throws Exception {
    ServerConfig config = loadIsolatedConfig(dbPath);
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      db.applySchema();
      seedShopDb(db);
      try (Fixture fixture = Fixture.open(config, db, 10_000L)) {
        Method onMembership = findMethod(
            "org.jfzr.feature.FeatureShopPurchases", "onMembershipPurchase", Session.class, Packet.class);
        Session session = fixture.newSession("m-sess-1");

        // Empty body and trailing-byte payloads must be rejected without charging.
        for (byte[] bad : new byte[][] {new byte[0], new byte[] {87, 0}, new byte[] {87, 1, 2}}) {
          onMembership.invoke(fixture.purchases, session, new Packet(OP_MEMBERSHIP_PURCHASE, bad));
          List<Packet> sent = drainOutboundPackets(fixture.channel);
          requireResultCode(sent, 1L, "0x16C3 bad length=" + bad.length + " must reject");
          require(cashPoint(db, 7L) == 500, "0x16C3 rejected packet must not charge cash");
        }

        // Valid 1-byte payload succeeds once; duplicate within 3s window hits same key and is blocked.
        onMembership.invoke(fixture.purchases, session, new Packet(OP_MEMBERSHIP_PURCHASE, new byte[] {87}));
        drainOutboundPackets(fixture.channel);
        require(cashPoint(db, 7L) == 400, "first valid 0x16C3 must deduct 100 cash");

        fixture.clockMs.set(11_500L);
        onMembership.invoke(fixture.purchases, session, new Packet(OP_MEMBERSHIP_PURCHASE, new byte[] {87}));
        List<Packet> dupSent = drainOutboundPackets(fixture.channel);
        requireResultCode(dupSent, 1L, "in-window 0x16C3 replay must fail with result=1");
        require(cashPoint(db, 7L) == 400, "in-window 0x16C3 replay must not double-charge");
      }
    }
  }

  private static void verifyPurchaseTrailingAndCanonicalKey(Path dbPath) throws Exception {
    ServerConfig config = loadIsolatedConfig(dbPath);
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      db.applySchema();
      seedShopDb(db);
      try (Fixture fixture = Fixture.open(config, db, 20_000L)) {
        Method onPurchase = findMethod(
            "org.jfzr.feature.FeatureShopPurchases", "onPurchase", Session.class, Packet.class);
        Method resolveCanonical = findMethod(
            "org.jfzr.feature.FeatureShopPurchases",
            "resolveCanonicalRequestKey",
            String.class,
            Session.class,
            String.class);
        Session session = fixture.newSession("p-sess-1");
        byte[] validBase = buildPurchaseBody(9001L, "", 1L, 0L, 100L);

        // Trailing garbage bytes and oversized packets must be rejected without charging.
        byte[] oversized = new byte[64 * 1024];
        System.arraycopy(validBase, 0, oversized, 0, validBase.length);
        byte[][] badPayloads = {
            concat(validBase, new byte[] {0}),
            concat(validBase, new byte[] {0, 0, 1}),
            concat(validBase, new byte[] {1, 2, 3}),
            concat(validBase, new byte[] {0, 0, 0, 0}),
            oversized
        };
        for (int i = 0; i < badPayloads.length; i++) {
          onPurchase.invoke(
              fixture.purchases, session, new Packet(FeatureHandler.OP_PURCHASE_PRODUCT, badPayloads[i]));
          List<Packet> sent = drainOutboundPackets(fixture.channel);
          requireResultCode(sent, 1L, "0xC30D bad payload #" + i + " must reject");
          require(cashPoint(db, 7L) == 500, "0xC30D rejected payload #" + i + " must not charge");
        }

        // Canonical key consistency within 3s window.
        String fp = "9001:JFZR_Membership_30D:1:100:";
        String key1 = (String) resolveCanonical.invoke(fixture.purchases, "shop-c30d", session, fp);
        fixture.clockMs.set(21_000L);
        String key2 = (String) resolveCanonical.invoke(fixture.purchases, "shop-c30d", session, fp);
        require(key1.equals(key2), "same canonical 0xC30D fingerprint within 3s must match");

        // Valid 0-trailing purchase succeeds once; 3-zero-byte legacy variant within 3s hits same key.
        onPurchase.invoke(fixture.purchases, session, new Packet(FeatureHandler.OP_PURCHASE_PRODUCT, validBase));
        List<Packet> okSent = drainOutboundPackets(fixture.channel);
        requireResultCode(okSent, 0L, "first valid 0xC30D must succeed");
        require(cashPoint(db, 7L) == 400, "first valid 0xC30D must deduct 100 cash");

        byte[] validZeroTrail = concat(validBase, new byte[] {0, 0, 0});
        fixture.clockMs.set(22_000L);
        onPurchase.invoke(
            fixture.purchases, session, new Packet(FeatureHandler.OP_PURCHASE_PRODUCT, validZeroTrail));
        List<Packet> replaySent = drainOutboundPackets(fixture.channel);
        requireResultCode(replaySent, 1L, "0xC30D 3-zero-trailing variant within 3s must hit replay guard");
        require(cashPoint(db, 7L) == 400, "0xC30D replay variant must not double-charge");
      }
    }
  }

  private static void verifyExpandLengthAndCanonicalKey(Path dbPath) throws Exception {
    ServerConfig config = loadIsolatedConfig(dbPath);
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      db.applySchema();
      seedShopDb(db);
      try (Fixture fixture = Fixture.open(config, db, 30_000L)) {
        Method onExpand = findMethod(
            "org.jfzr.feature.FeatureShopPurchases", "onExpandInventory", Session.class, Packet.class);
        Method resolveExpand = findMethod(
            "org.jfzr.feature.FeatureShopPurchases", "resolveExpandRequestKey", Session.class, byte[].class);
        Session session = fixture.newSession("e-sess-1");

        // Non-3-byte payloads must be rejected without charging.
        for (byte[] bad : new byte[][] {new byte[0], new byte[] {1, 2}, new byte[] {1, 2, 3, 4}}) {
          onExpand.invoke(fixture.purchases, session, new Packet(OP_EXPAND_INVENTORY, bad));
          List<Packet> sent = drainOutboundPackets(fixture.channel);
          requireResultCode(sent, 9L, "expand length=" + bad.length + " must reject with flag=9");
          require(cashPoint(db, 7L) == 500, "expand rejected packet must not charge cash");
        }

        // Mutating the 3 bytes within the 3s window must produce identical requestKey and deduplicate.
        String k1 = (String) resolveExpand.invoke(fixture.purchases, session, new byte[] {1, 2, 3});
        fixture.clockMs.set(31_000L);
        String k2 = (String) resolveExpand.invoke(fixture.purchases, session, new byte[] {9, 8, 7});
        require(k1.equals(k2), "expand {1,2,3} and {9,8,7} within 3s must share requestKey");

        onExpand.invoke(fixture.purchases, session, new Packet(OP_EXPAND_INVENTORY, new byte[] {1, 2, 3}));
        List<Packet> okSent = drainOutboundPackets(fixture.channel);
        requireResultCode(okSent, 0L, "first expand {1,2,3} must succeed");
        require(cashPoint(db, 7L) == 400, "first expand must deduct 100 cash");

        fixture.clockMs.set(32_000L);
        onExpand.invoke(fixture.purchases, session, new Packet(OP_EXPAND_INVENTORY, new byte[] {9, 8, 7}));
        drainOutboundPackets(fixture.channel);
        require(cashPoint(db, 7L) == 400,
            "mutated expand {9,8,7} within 3s must hit same replay key and not double-charge");
      }
    }
  }

  private static byte[] buildPurchaseBody(
      long oid, String target, long type, long coupon, long desired) {
    return new PacketWriter()
        .u32(oid)
        .bytes(RoleListBuilder.wstr(target))
        .u32(type)
        .u64(coupon)
        .u32(desired)
        .toByteArray();
  }

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] out = new byte[a.length + b.length];
    System.arraycopy(a, 0, out, 0, a.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }

  private static void seedShopDb(Database db) throws Exception {
    try (Connection conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("PRAGMA journal_mode=WAL");
      sql.execute("CREATE TABLE IF NOT EXISTS account(id INTEGER PRIMARY KEY,login TEXT,"
          + "password_hash TEXT DEFAULT '',cash_point INT,bound_cash_point INT DEFAULT 0)");
      sql.execute("CREATE TABLE IF NOT EXISTS game_character(id INTEGER PRIMARY KEY,account_id INT,"
          + "slot_index INT DEFAULT 0,name TEXT DEFAULT 'Hero1',class_id INT DEFAULT 1,level INT DEFAULT 5)");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY)");
      sql.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Name_cn TEXT,"
          + "InventoryTab TEXT,EquipInfo_EquipPart TEXT,IconPath TEXT,IconPathByGrade_value TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY,"
          + "paid_expand_level INT,updated_at TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
          + "ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_expansion_product("
          + "expand_level INTEGER PRIMARY KEY,oid_product INT)");
      sql.execute("CREATE TABLE IF NOT EXISTS direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
          + "price INT,discount_price INT,product_type INT,enabled INT,is_cash_usable INT,"
          + "usable_class INT DEFAULT 0,sale_period_micros INTEGER DEFAULT 0,limit_week TEXT DEFAULT '',"
          + "limit_time TEXT DEFAULT '',is_buyable_vip INT DEFAULT 0,account_max_quantity INT DEFAULT 0,"
          + "purchase_interval INT DEFAULT 0,limit_product_count INT DEFAULT 0,sold_count INT DEFAULT 0)");
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_expansion_purchase("
          + "character_id INT,expand_level INT,oid_product INT,cash_price INT)");
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_expansion_request("
          + "character_id INT,request_key TEXT,expand_level INT,PRIMARY KEY(character_id,request_key))");
      invokeStatic("org.jfzr.feature.FeatureStorageLayout", "createTables", Connection.class, conn);
      invokeStatic("org.jfzr.feature.FeatureStorageLayout", "addColumns", Connection.class, conn);
      sql.execute("INSERT OR REPLACE INTO account(id,login,password_hash,cash_point) VALUES(7,'buyer','',500)");
      sql.execute("INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,class_id,level)"
          + " VALUES(1,7,0,'Hero1',1,5)");
      sql.execute("INSERT OR REPLACE INTO cash_product(id,product_id,item_row_id,item_id,category,"
          + "price_point,on_shelf,memo,oid_product,product_name,item_count,discount_price,product_type,"
          + "is_cash_usable) VALUES(901,'JFZR_Membership_30D',0,'','MEMBERSHIP',100,1,'30',9001,"
          + "'30D Membership',1,0,1,1)");
      sql.execute("DELETE FROM InventoryExtendLevelInfo");
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml'),"
          + "(1001,56,1,'GeneralInfo_CN.xml'),(1002,64,2,'GeneralInfo_CN.xml')");
      sql.execute("INSERT OR REPLACE INTO inventory_expansion_product(expand_level,oid_product)"
          + " VALUES(1001,101),(1002,102)");
      sql.execute("INSERT OR REPLACE INTO direct_purchase_product("
          + "oid_product,price,discount_price,product_type,enabled,is_cash_usable)"
          + " VALUES(101,120,100,5,1,1),(102,150,0,6,1,1)");
    }
  }

  private static int cashPoint(Database db, long accountId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT cash_point FROM account WHERE id=?")) {
      ps.setLong(1, accountId);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "account row missing: " + accountId);
        return rs.getInt(1);
      }
    }
  }

  private static ServerConfig loadIsolatedConfig(Path dbPath) throws Exception {
    Path cfgPath = dbPath.resolveSibling(dbPath.getFileName() + ".properties");
    Properties props = new Properties();
    props.setProperty("db.path", dbPath.toString());
    props.setProperty("singleplayer.rebalance.enabled", "false");
    try (var out = Files.newOutputStream(cfgPath)) {
      props.store(out, "l146 shop replay guard test");
    }
    String previous = System.getProperty("jfzr.config");
    try {
      System.setProperty("jfzr.config", cfgPath.toString());
      return ServerConfig.load();
    } finally {
      if (previous == null) {
        System.clearProperty("jfzr.config");
      } else {
        System.setProperty("jfzr.config", previous);
      }
    }
  }

  private static List<Packet> drainOutboundPackets(EmbeddedChannel channel) {
    List<Packet> packets = new ArrayList<>();
    channel.runPendingTasks();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        require(data.readUnsignedShortLE() == FrameCodec.HASH_NETSTREAM, "native frame signature");
        int opcode = data.readUnsignedShortLE();
        require(length == data.readableBytes() + FrameCodec.HEADER_LEN, "native frame length");
        byte[] body = new byte[data.readableBytes()];
        data.readBytes(body);
        packets.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return packets;
  }

  private static void requireResultCode(List<Packet> sent, long expected, String label) {
    Packet result = sent.stream()
        .filter(p -> p.opcode() == FeaturePackets.OP_PURCHASE_RESULT)
        .findFirst()
        .orElse(null);
    require(result != null, label + " (missing 0x0591)");
    long actual = new PacketReader(result.body()).u32();
    require(actual == expected, label + " (expected=" + expected + ", actual=" + actual + ")");
  }

  private static Method findMethod(String className, String methodName, Class<?>... params)
      throws Exception {
    Method m = Class.forName(className).getDeclaredMethod(methodName, params);
    m.setAccessible(true);
    return m;
  }

  private static void invokeStatic(String className, String methodName, Class<?> paramType, Object arg)
      throws Exception {
    Method m = Class.forName(className).getDeclaredMethod(methodName, paramType);
    m.setAccessible(true);
    m.invoke(null, arg);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }

  private static void cleanupDir(Path dir) {
    try (var walk = Files.walk(dir)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup.
    }
  }

  private static final class Fixture implements AutoCloseable {
    final GameContext ctx;
    final EmbeddedChannel channel;
    final AtomicLong clockMs;
    final Object purchases;

    private Fixture(GameContext ctx, EmbeddedChannel channel, AtomicLong clockMs, Object purchases) {
      this.ctx = ctx;
      this.channel = channel;
      this.clockMs = clockMs;
      this.purchases = purchases;
    }

    static Fixture open(ServerConfig config, Database db, long initialClockMs) throws Exception {
      Constructor<GameContext> ctxCtor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctxCtor.setAccessible(true);
      GameContext ctx = ctxCtor.newInstance(config, db);
      FeatureHandler handler = ctx.features();
      FeatureDb featureDb = handler.db();
      FeatureService service = new FeatureService(featureDb);
      Class<?> catalogClass = Class.forName("org.jfzr.feature.FeatureCatalogRequests");
      Constructor<?> catalogCtor = catalogClass.getDeclaredConstructor(
          GameContext.class, FeatureDb.class, FeatureHandler.class);
      catalogCtor.setAccessible(true);
      Object catalog = catalogCtor.newInstance(ctx, featureDb, handler);
      AtomicLong clockMs = new AtomicLong(initialClockMs);
      Class<?> purchasesClass = Class.forName("org.jfzr.feature.FeatureShopPurchases");
      Constructor<?> purchasesCtor = purchasesClass.getDeclaredConstructor(
          GameContext.class,
          FeatureDb.class,
          FeatureService.class,
          FeatureHandler.class,
          catalogClass,
          LongSupplier.class);
      purchasesCtor.setAccessible(true);
      Object purchases = purchasesCtor.newInstance(
          ctx, featureDb, service, handler, catalog, (LongSupplier) clockMs::get);
      return new Fixture(ctx, new EmbeddedChannel(), clockMs, purchases);
    }

    Session newSession(String id) {
      Session session = new Session(id, this.channel, Stage.GAME);
      session.account("buyer");
      session.accountId(7L);
      session.characterId(1);
      session.playerSerial(12345);
      return session;
    }

    @Override
    public void close() {
      this.channel.finishAndReleaseAll();
      this.ctx.close();
    }
  }
}
