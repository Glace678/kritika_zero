// 【模块职责】在隔离合成 SQLite 中端到端回归点券商城单机与原版双路径策略、限量、发货及协议边界。
// 【上游入口与下游输出】接收尚不存在的临时目录参数，构造独立单机与原版库，验证 FeatureService 与 FeatureHandler。
// 【线程模型与不变量】所有账号、角色与商品均在临时库内合成，不接触真实存档或网络连接。
// 【安全修改指南（供人类与轻量 AI 阅读）】每次新增策略门禁后同步扩充双模式用例，确保返回码与扣款一致。

package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.DayOfWeek;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class CashShopCatalogPolicyRegression {
  private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm");

  private static void require(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
  }

  private static void seedTestActor(Connection connection) throws Exception {
    try (Statement sql = connection.createStatement()) {
      sql.execute(
          "INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point)"
              + " VALUES(1,'shop_tester','',10000,0)");
      sql.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level)"
              + " VALUES(7,1,0,'TesterRole',1,40)");
    }
  }

  private static void insertProduct(
      Connection connection,
      String productId,
      long oid,
      String category,
      int itemCount,
      int pricePoint,
      int discountPrice,
      int usableClass,
      int productType,
      int accountMax,
      int limitCount,
      String saleStart,
      String saleEnd,
      String limitWeek,
      String limitTime,
      int buyableVip,
      String memo)
      throws Exception {
    String sql =
        "INSERT INTO cash_product(product_id,item_row_id,item_id,category,sub_category,price_point,"
            + "discount_price,on_shelf,purchase_limit,oid_product,product_name,item_count,"
            + "usable_class,account_max_quantity,purchase_interval,sale_period_start,"
            + "sale_period_end,is_cash_usable,product_type,limit_product_count,sold_count,"
            + "limit_week,limit_time,is_buyable_vip,memo,sort)"
            + " VALUES(?,101,'ITEM_TEST',?,'',?,?,1,0,?,'TestItem',?,?,?,0,?,?,1,?,?,0,?,?,?,?,0)";
    try (var st = connection.prepareStatement(sql)) {
      st.setString(1, productId);
      st.setString(2, category);
      st.setInt(3, pricePoint);
      st.setInt(4, discountPrice);
      st.setLong(5, oid);
      st.setInt(6, itemCount);
      st.setInt(7, usableClass);
      st.setInt(8, accountMax);
      st.setString(9, saleStart);
      st.setString(10, saleEnd);
      st.setInt(11, productType);
      st.setInt(12, limitCount);
      st.setString(13, limitWeek);
      st.setString(14, limitTime);
      st.setInt(15, buyableVip);
      st.setString(16, memo);
      st.executeUpdate();
    }
  }

  private static int queryInt(Database db, String sql) throws Exception {
    try (var c = db.open(); var s = c.createStatement(); var r = s.executeQuery(sql)) {
      require(r.next(), "expected scalar row: " + sql);
      return r.getInt(1);
    }
  }

  private static String queryText(Database db, String sql) throws Exception {
    try (var c = db.open(); var s = c.createStatement(); var r = s.executeQuery(sql)) {
      return r.next() ? r.getString(1) : null;
    }
  }

  private static byte[] soloPurchaseBody(long oid, String target, int type, long coupon, long desired) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    writeU32(out, oid);
    byte[] utf16 = (target + "\0").getBytes(StandardCharsets.UTF_16LE);
    writeU16(out, target.length() + 1);
    out.writeBytes(utf16);
    writeU32(out, type);
    writeU64(out, coupon);
    writeU32(out, desired);
    return out.toByteArray();
  }

  private static void writeU16(ByteArrayOutputStream out, int v) {
    out.write(v & 0xFF);
    out.write((v >>> 8) & 0xFF);
  }

  private static void writeU32(ByteArrayOutputStream out, long v) {
    out.write((int) (v & 0xFF));
    out.write((int) ((v >>> 8) & 0xFF));
    out.write((int) ((v >>> 16) & 0xFF));
    out.write((int) ((v >>> 24) & 0xFF));
  }

  private static void writeU64(ByteArrayOutputStream out, long v) {
    for (int i = 0; i < 8; i++) {
      out.write((int) ((v >>> (8 * i)) & 0xFF));
    }
  }

  private record OutboundPacket(int opcode, int resultCode, int productType) {}

  private static List<OutboundPacket> drainOutboundPackets(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<OutboundPacket> packets = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      try {
        ByteBuf buf = (ByteBuf) msg;
        byte[] raw = new byte[buf.readableBytes()];
        buf.getBytes(buf.readerIndex(), raw);
        if (raw.length >= 6) {
          int opcode = (raw[4] & 0xFF) | ((raw[5] & 0xFF) << 8);
          int resultCode = -1;
          int productType = -1;
          if (opcode == FeaturePackets.OP_PURCHASE_RESULT && raw.length >= 14) {
            resultCode =
                (raw[6] & 0xFF)
                    | ((raw[7] & 0xFF) << 8)
                    | ((raw[8] & 0xFF) << 16)
                    | ((raw[9] & 0xFF) << 24);
            productType =
                (raw[10] & 0xFF)
                    | ((raw[11] & 0xFF) << 8)
                    | ((raw[12] & 0xFF) << 16)
                    | ((raw[13] & 0xFF) << 24);
          }
          packets.add(new OutboundPacket(opcode, resultCode, productType));
        }
      } finally {
        ReferenceCountUtil.release(msg);
      }
    }
    return packets;
  }

  private static List<Integer> drainPurchaseResults(EmbeddedChannel channel) {
    List<Integer> results = new ArrayList<>();
    for (OutboundPacket pkt : drainOutboundPackets(channel)) {
      if (pkt.opcode() == FeaturePackets.OP_PURCHASE_RESULT) {
        results.add(pkt.resultCode());
      }
    }
    return results;
  }

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] out = new byte[a.length + b.length];
    System.arraycopy(a, 0, out, 0, a.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }

  private static GameContext openContext(Path dbPath, boolean solo) throws Exception {
    Path cfgPath = dbPath.resolveSibling(dbPath.getFileName() + ".properties");
    Properties props = new Properties();
    props.setProperty("db.path", dbPath.toString());
    props.setProperty("singleplayer.rebalance.enabled", Boolean.toString(solo));
    try (var out = Files.newOutputStream(cfgPath)) {
      props.store(out, "cashshop regression");
    }
    String previous = System.getProperty("jfzr.config");
    ServerConfig config;
    try {
      System.setProperty("jfzr.config", cfgPath.toString());
      config = ServerConfig.load();
    } finally {
      if (previous == null) {
        System.clearProperty("jfzr.config");
      } else {
        System.setProperty("jfzr.config", previous);
      }
    }
    Database db =
        new Database(dbPath.toString(), solo ? SoloBalance.from(props) : SoloBalance.VANILLA);
    db.applySchema();
    try (var c = db.open()) {
      try (Statement sql = c.createStatement()) {
        sql.execute(
            "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0,"
                + " item_id TEXT NOT NULL, tab INTEGER NOT NULL DEFAULT 0,"
                + " slot_index INTEGER NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
                + " equipped INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0)");
        sql.execute(
            "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
                + " InventoryTab TEXT, Name_cn TEXT, IconPath TEXT, IconPathByGrade_value TEXT,"
                + " EquipInfo_EquipPart TEXT)");
      }
      FeatureStorageLayout.createTables(c);
      FeatureStorageLayout.addColumns(c);
      seedTestActor(c);
    }
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static Session makeSession(EmbeddedChannel channel) {
    Session session = new Session("cashshop-regression", channel, Stage.GAME);
    session.account("shop_tester");
    session.accountId(1L);
    session.characterId(7);
    return session;
  }

  private static void verifyCatalogGates(Database db, FeatureService service, String mode)
      throws Exception {
    LocalDateTime now = DailyGrants.now();
    DayOfWeek otherDay = now.getDayOfWeek().plus(1);
    LocalTime offStart = now.toLocalTime().plusHours(2);
    LocalTime offEnd = offStart.plusMinutes(5);
    LocalTime onStart = now.toLocalTime().minusMinutes(5);
    LocalTime onEnd = now.toLocalTime().plusMinutes(5);

    try (var c = db.open()) {
      insertProduct(c, "vip_only", 2001, "CONSUME", 1, 100, 0, 0, 1, 0, 0, "", "", "", "", 1, "");
      insertProduct(c, "vip_tier2", 2009, "CONSUME", 1, 100, 0, 0, 1, 0, 0, "", "", "", "", 2, "");
      insertProduct(c, "class_99", 2002, "CONSUME", 1, 100, 0, 99, 1, 0, 0, "", "", "", "", 0, "");
      insertProduct(c, "expired_sale", 2003, "CONSUME", 1, 100, 0, 0, 1, 0, 0,
          "2020-01-01 00:00:00", "2020-01-02 00:00:00", "", "", 0, "");
      insertProduct(c, "bad_sale", 2004, "CONSUME", 1, 100, 0, 0, 1, 0, 0,
          "not-a-date", "", "", "", 0, "");
      insertProduct(c, "other_week", 2005, "CONSUME", 1, 100, 0, 0, 1, 0, 0,
          "", "", Integer.toString(otherDay.getValue()), "", 0, "");
      insertProduct(c, "other_time", 2006, "CONSUME", 1, 100, 0, 0, 1, 0, 0,
          "", "", "", offStart.format(HM) + "-" + offEnd.format(HM), 0, "");
      insertProduct(c, "bad_week", 2007, "CONSUME", 1, 100, 0, 0, 1, 0, 0,
          "", "", "INVALID_DAY", "", 0, "");
      insertProduct(c, "active_window", 2008, "CONSUME", 1, 100, 0, 1, 1, 0, 0,
          now.minusHours(1).format(TS), now.plusHours(1).format(TS),
          Integer.toString(now.getDayOfWeek().getValue()),
          onStart.format(HM) + "-" + onEnd.format(HM), 0, "");
    }

    require(!service.purchase(1, 7, "vip_only").ok(), mode + " vip_only rejected without VIP");
    require(!service.purchase(1, 7, "vip_tier2").ok(), mode + " vip_tier2 rejected without VIP");
    require(!service.purchase(1, 7, "class_99").ok(), mode + " usable_class mismatch rejected");
    require(!service.purchase(1, 7, "expired_sale").ok(), mode + " expired sale_period rejected");
    require(!service.purchase(1, 7, "bad_sale").ok(), mode + " malformed sale_period fail-closed");
    require(!service.purchase(1, 7, "other_week").ok(), mode + " non-current limit_week rejected");
    require(!service.purchase(1, 7, "other_time").ok(), mode + " non-current limit_time rejected");
    require(!service.purchase(1, 7, "bad_week").ok(), mode + " malformed limit_week fail-closed");
    require(service.purchase(1, 7, "active_window").ok(), mode + " active window accepted");

    try (var c = db.open(); var s = c.createStatement()) {
      s.execute("INSERT INTO account_vip(account_id,vip_point,vip_step,membership_expire,noble_ticket_expire)"
          + " VALUES(1,100,2,NULL,NULL)");
    }
    int cashBeforeFreeStep = queryInt(db, "SELECT cash_point FROM account WHERE id=1");
    int storageBeforeFreeStep = queryInt(db, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=7");
    var freeStep1 = service.purchase(1, 7, "vip_only");
    var freeStep2 = service.purchase(1, 7, "vip_tier2");
    require(!freeStep1.ok() && "UNAVAILABLE".equals(freeStep1.code()),
        mode + " vip_only rejected with vip_step=2 and NULL expiries");
    require(!freeStep2.ok() && "UNAVAILABLE".equals(freeStep2.code()),
        mode + " vip_tier2 rejected with vip_step=2 and NULL expiries");
    require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeFreeStep,
        mode + " rejected free vip_step zero debit");
    require(queryInt(db, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=7") == storageBeforeFreeStep,
        mode + " rejected free vip_step zero delivery");
    require(queryInt(db, "SELECT sold_count FROM cash_product WHERE product_id='vip_only'") == 0
            && queryInt(db, "SELECT sold_count FROM cash_product WHERE product_id='vip_tier2'") == 0,
        mode + " rejected free vip_step zero sold_count");

    try (var c = db.open(); var st = c.prepareStatement(
        "UPDATE account_vip SET vip_step=5, membership_expire=?, noble_ticket_expire=NULL WHERE account_id=1")) {
      st.setString(1, DailyGrants.now().minusSeconds(1).format(TS));
      st.executeUpdate();
    }
    var expiredMem = service.purchase(1, 7, "vip_only");
    require(!expiredMem.ok() && "UNAVAILABLE".equals(expiredMem.code()),
        mode + " vip_step=5 with expired membership_expire rejected");
    require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeFreeStep,
        mode + " expired membership zero debit");

    try (var c = db.open(); var st = c.prepareStatement(
        "UPDATE account_vip SET vip_step=1, membership_expire=?, noble_ticket_expire=NULL WHERE account_id=1")) {
      st.setString(1, DailyGrants.now().plusMinutes(5).format(TS));
      st.executeUpdate();
    }
    require(service.purchase(1, 7, "vip_only").ok(), mode + " vip_only accepted with active membership_expire");
    require(service.purchase(1, 7, "vip_tier2").ok(), mode + " vip_tier2 accepted with active membership_expire");
    require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeFreeStep - 200,
        mode + " active membership debited 200");
    require(queryInt(db, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=7")
            == storageBeforeFreeStep + 2,
        mode + " active membership delivered 2 items");

    try (var c = db.open(); var st = c.prepareStatement(
        "UPDATE account_vip SET vip_step=1, membership_expire=NULL, noble_ticket_expire=? WHERE account_id=1")) {
      st.setString(1, DailyGrants.now().plusMinutes(5).format(TS));
      st.executeUpdate();
    }
    require(service.purchase(1, 7, "vip_only").ok(), mode + " vip_only accepted with active noble_ticket_expire");
    require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeFreeStep - 300,
        mode + " active noble_ticket debited 100");

    try (var c = db.open(); var st = c.prepareStatement(
        "UPDATE account_vip SET noble_ticket_expire=? WHERE account_id=1")) {
      st.setString(1, DailyGrants.now().minusSeconds(1).format(TS));
      st.executeUpdate();
    }
    var expiredNoble = service.purchase(1, 7, "vip_only");
    require(!expiredNoble.ok() && "UNAVAILABLE".equals(expiredNoble.code()),
        mode + " expired noble_ticket_expire rejected");

    try (var c = db.open(); var s = c.createStatement()) {
      s.execute("UPDATE account_vip SET noble_ticket_expire='invalid-ts' WHERE account_id=1");
    }
    var malformedNoble = service.purchase(1, 7, "vip_only");
    require(!malformedNoble.ok() && "UNAVAILABLE".equals(malformedNoble.code()),
        mode + " malformed noble_ticket_expire fail-closed");
    require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeFreeStep - 300,
        mode + " rejected noble_ticket cases zero debit");
  }

  private static void verifyGlobalStock(Database db, FeatureService service, String mode)
      throws Exception {
    try (var c = db.open()) {
      insertProduct(c, "limited_one", 3001, "CONSUME", 1, 150, 0, 0, 1, 0, 1, "", "", "", "", 0, "");
    }
    int cashBefore = queryInt(db, "SELECT cash_point FROM account WHERE id=1");
    int storageBefore = queryInt(db, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=7");

    var first = service.purchase(1, 7, "limited_one");
    require(first.ok(), mode + " first limited stock purchase ok");
    require(queryInt(db, "SELECT sold_count FROM cash_product WHERE product_id='limited_one'") == 1,
        mode + " sold_count incremented to 1");

    int cashAfterFirst = queryInt(db, "SELECT cash_point FROM account WHERE id=1");
    int storageAfterFirst = queryInt(db, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=7");
    require(cashAfterFirst == cashBefore - 150 && storageAfterFirst == storageBefore + 1,
        mode + " first limited stock debit and delivery");

    var second = service.purchase(1, 7, "limited_one");
    require(!second.ok() && "LIMIT".equals(second.code()), mode + " second limited stock returns LIMIT");
    require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashAfterFirst,
        mode + " rejected limited stock zero debit");
    require(queryInt(db, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=7") == storageAfterFirst,
        mode + " rejected limited stock zero delivery");
    require(queryInt(db, "SELECT sold_count FROM cash_product WHERE product_id='limited_one'") == 1,
        mode + " sold_count stays 1");
  }

  private static void verifyExpandInventoryVipGuard(GameContext ctx, String mode) throws Exception {
    Database db = ctx.database();
    FeatureHandler handler = ctx.features();
    try (var c = db.open(); var sql = c.createStatement()) {
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INT, updated_at TEXT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS inventory_expansion_product("
              + "expand_level INTEGER PRIMARY KEY, oid_product INT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS direct_purchase_product("
              + "oid_product INTEGER PRIMARY KEY, price INT, discount_price INT,"
              + " product_type INT, enabled INT, is_cash_usable INT, usable_class INT DEFAULT 0,"
              + " sale_period_micros INTEGER DEFAULT 0, limit_week TEXT DEFAULT '',"
              + " limit_time TEXT DEFAULT '', is_buyable_vip INT DEFAULT 0,"
              + " account_max_quantity INT DEFAULT 0, purchase_interval INT DEFAULT 0,"
              + " limit_product_count INT DEFAULT 0, sold_count INT DEFAULT 0)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS inventory_expansion_purchase("
              + "character_id INT, expand_level INT, oid_product INT, cash_price INT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS inventory_expansion_request("
              + "character_id INT, request_key TEXT, expand_level INT,"
              + " PRIMARY KEY(character_id, request_key))");
      sql.execute("DELETE FROM InventoryExtendLevelInfo");
      sql.execute(
          "INSERT INTO InventoryExtendLevelInfo VALUES"
              + "(1,24,0,'GeneralInfo_CN.xml'),"
              + "(1001,56,1,'GeneralInfo_CN.xml'),"
              + "(1002,64,2,'GeneralInfo_CN.xml'),"
              + "(1003,72,3,'GeneralInfo_CN.xml')");
      sql.execute(
          "INSERT OR REPLACE INTO inventory_expansion_product(expand_level, oid_product) VALUES"
              + "(1001,7101),(1002,7102),(1003,7103)");
      sql.execute(
          "INSERT OR REPLACE INTO direct_purchase_product("
              + "oid_product,price,discount_price,product_type,enabled,is_cash_usable,is_buyable_vip)"
              + " VALUES(7101,200,0,5,1,1,1),(7102,200,0,5,1,1,1),(7103,200,0,5,1,1,1)");
    }

    int expectedNextLevel = 1001;
    var channel = new EmbeddedChannel();
    try {
      var session = makeSession(channel);
      int cashBefore = queryInt(db, "SELECT cash_point FROM account WHERE id=1");

      // 1. Expired VIP with vip_step=2 and past membership_expire must be rejected via 0x6309.
      try (var c = db.open();
          var st = c.prepareStatement(
              "UPDATE account_vip SET vip_step=2, membership_expire=?, noble_ticket_expire=NULL"
                  + " WHERE account_id=1")) {
        st.setString(1, DailyGrants.now().minusSeconds(1).format(TS));
        st.executeUpdate();
      }
      handler.onUplink(session, new Packet(25353, new byte[] {1, 2, 3}));
      require(
          drainPurchaseResults(channel).equals(List.of(9)),
          mode + " 0x6309 expired VIP (vip_step=2) rejected with Result=9");
      require(
          queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBefore,
          mode + " 0x6309 expired VIP zero debit");
      require(
          queryInt(db, "SELECT COUNT(*) FROM character_inventory_expansion WHERE character_id=7")
              == 0,
          mode + " 0x6309 expired VIP did not expand inventory");

      // 2. Expired VIP with vip_step=2 and NULL expiries must also be rejected via 0x6309.
      try (var c = db.open(); var s = c.createStatement()) {
        s.execute(
            "UPDATE account_vip SET vip_step=2, membership_expire=NULL, noble_ticket_expire=NULL"
                + " WHERE account_id=1");
      }
      handler.onUplink(session, new Packet(25353, new byte[] {1, 2, 4}));
      require(
          drainPurchaseResults(channel).equals(List.of(9)),
          mode + " 0x6309 NULL-expiry VIP (vip_step=2) rejected with Result=9");
      require(
          queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBefore,
          mode + " 0x6309 NULL-expiry VIP zero debit");

      // 3. Active unexpired VIP succeeds via 0x6309 and debits 200.
      try (var c = db.open();
          var st = c.prepareStatement(
              "UPDATE account_vip SET vip_step=1, membership_expire=?, noble_ticket_expire=NULL"
                  + " WHERE account_id=1")) {
        st.setString(1, DailyGrants.now().plusMinutes(10).format(TS));
        st.executeUpdate();
      }
      handler.onUplink(session, new Packet(25353, new byte[] {1, 2, 5}));
      require(
          drainPurchaseResults(channel).equals(List.of(0)),
          mode + " 0x6309 active VIP accepted with Result=0");
      require(
          queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBefore - 200,
          mode + " 0x6309 active VIP debited 200");
      require(
          queryInt(
                  db,
                  "SELECT paid_expand_level FROM character_inventory_expansion WHERE character_id=7")
              == expectedNextLevel,
          mode + " 0x6309 active VIP upgraded paid_expand_level to " + expectedNextLevel);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifySoloSuite(Path dbPath) throws Exception {
    try (var ctx = openContext(dbPath, true)) {
      var db = ctx.database();
      var handler = ctx.features();
      var service = handler.service();
      try (var c = db.open()) {
        insertProduct(c, "promo_item", 1001, "CONSUME", 1, 500, 300, 0, 1, 0, 0, "", "", "", "", 0, "");
        insertProduct(c, "JFZR_Membership_30D", 9001, "MEMBERSHIP", 1, 100, 0, 0, 0, 1, 0, "", "", "", "", 0, "30");
      }

      var channel = new EmbeddedChannel();
      try {
        var session = makeSession(channel);
        int cash0 = queryInt(db, "SELECT cash_point FROM account WHERE id=1");

        // Case 1 (solo): desired=500 rejected, desired=300 accepted and debits 300.
        handler.onUplink(session, new Packet(FeatureHandler.OP_PURCHASE_PRODUCT,
            soloPurchaseBody(1001, "TesterRole", 1, 0, 500)));
        require(drainPurchaseResults(channel).equals(List.of(1)), "solo desired=500 rejected");
        require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cash0,
            "solo desired=500 zero debit");

        handler.onUplink(session, new Packet(FeatureHandler.OP_PURCHASE_PRODUCT,
            soloPurchaseBody(1001, "TesterRole", 1, 0, 300)));
        require(drainPurchaseResults(channel).equals(List.of(0)), "solo desired=300 accepted");
        require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cash0 - 300,
            "solo desired=300 debited 300");

        // Case 5 (solo): membership invalid tier bytes rejected, valid tier once, second hits account_max_quantity=1.
        int cashBeforeMem = queryInt(db, "SELECT cash_point FROM account WHERE id=1");
        handler.onUplink(session, new Packet(FeatureHandler.OP_UPDATE_MEMBERSHIP, new byte[0]));
        handler.onUplink(session, new Packet(FeatureHandler.OP_UPDATE_MEMBERSHIP, new byte[] {0x00}));
        handler.onUplink(session, new Packet(FeatureHandler.OP_UPDATE_MEMBERSHIP, new byte[] {(byte) 0xFF}));
        drainPurchaseResults(channel);
        require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeMem,
            "invalid membership tier bytes zero debit");
        require(queryText(db, "SELECT membership_expire FROM account_vip WHERE account_id=1") == null,
            "invalid membership tier bytes did not extend membership");

        handler.onUplink(session, new Packet(FeatureHandler.OP_UPDATE_MEMBERSHIP, new byte[] {87}));
        drainPurchaseResults(channel);
        require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeMem - 100,
            "valid 30D membership debited 100");
        String firstExpire = queryText(db, "SELECT membership_expire FROM account_vip WHERE account_id=1");
        require(firstExpire != null && !firstExpire.isBlank(), "membership_expire set after valid purchase");

        handler.onUplink(session, new Packet(FeatureHandler.OP_UPDATE_MEMBERSHIP, new byte[] {87}));
        drainPurchaseResults(channel);
        require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeMem - 100,
            "second membership purchase rejected by account_max_quantity=1");
        require(firstExpire.equals(queryText(db, "SELECT membership_expire FROM account_vip WHERE account_id=1")),
            "membership_expire unchanged on rejected repeat");
      } finally {
        channel.finishAndReleaseAll();
      }

      // Case 2 & Case 3 (solo)
      try (var c = db.open(); var s = c.createStatement()) {
        s.execute("DELETE FROM account_vip");
      }
      verifyCatalogGates(db, service, "solo");
      verifyGlobalStock(db, service, "solo");
      verifyExpandInventoryVipGuard(ctx, "solo");
    }
  }

  private static void verifyVanillaSuite(Path dbPath) throws Exception {
    try (var ctx = openContext(dbPath, false)) {
      var db = ctx.database();
      var handler = ctx.features();
      var service = handler.service();
      try (var c = db.open()) {
        insertProduct(c, "promo_item", 1001, "CONSUME", 1, 500, 300, 0, 1, 0, 0, "", "", "", "", 0, "");
        insertProduct(c, "stack_ten", 1002, "CONSUME", 10, 200, 0, 0, 1, 0, 0, "", "", "", "", 0, "");
        insertProduct(c, "JFZR_Membership_30D", 9001, "MEMBERSHIP", 1, 100, 0, 0, 0, 1, 0, "", "", "", "", 0, "30");
      }

      // Case 1 (vanilla): discount price debits 300.
      int cash0 = queryInt(db, "SELECT cash_point FROM account WHERE id=1");
      var promo = service.purchase(1, 7, "promo_item");
      require(promo.ok() && queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cash0 - 300,
          "vanilla discount price debited 300");

      // Case 4 (vanilla): multi-item delivery stack_count == 10.
      var stack = service.purchase(1, 7, "stack_ten");
      require(stack.ok(), "vanilla stack_ten ok");
      int deliveredStack =
          queryInt(db, "SELECT stack_count FROM character_cash_storage WHERE product_id='stack_ten'");
      require(deliveredStack == 10, "vanilla stack_count expected 10, got " + deliveredStack);

      // Case 6 (vanilla): strict 0xC30D validation and 0x16C3 failure acknowledgements.
      var channel = new EmbeddedChannel();
      try {
        var session = makeSession(channel);
        int cashBeforeSpoof = queryInt(db, "SELECT cash_point FROM account WHERE id=1");
        int storageBeforeSpoof =
            queryInt(db, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=7");
        ByteArrayOutputStream spoof = new ByteArrayOutputStream();
        writeU32(spoof, 999999L);
        spoof.writeBytes("promo_item".getBytes(StandardCharsets.ISO_8859_1));
        spoof.writeBytes("promo_item".getBytes(StandardCharsets.UTF_16LE));
        spoof.writeBytes("MemberShip30".getBytes(StandardCharsets.ISO_8859_1));
        handler.onUplink(session, new Packet(FeatureHandler.OP_PURCHASE_PRODUCT, spoof.toByteArray()));
        require(drainPurchaseResults(channel).equals(List.of(1)),
            "vanilla spoofed oid_product=999999 returns Result=1");
        require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeSpoof,
            "vanilla spoofed packet zero debit");
        require(queryInt(db, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=7")
                == storageBeforeSpoof,
            "vanilla spoofed packet zero delivery");

        // Tampered desired / coupon / target / type / truncated / oversized 0xC30D must reject without debit.
        ByteArrayOutputStream rawOidOnly = new ByteArrayOutputStream();
        writeU32(rawOidOnly, 1001L);
        byte[] validPromoBody = soloPurchaseBody(1001, "TesterRole", 1, 0, 300);
        List<byte[]> invalidBodies = List.of(
            soloPurchaseBody(1001, "TesterRole", 1, 0, 500),
            soloPurchaseBody(1001, "TesterRole", 1, 0, 1),
            soloPurchaseBody(1001, "TesterRole", 1, 99L, 300),
            soloPurchaseBody(1001, "OtherRole", 1, 0, 300),
            soloPurchaseBody(1001, "TesterRole", 2, 0, 300),
            rawOidOnly.toByteArray(),
            new byte[0],
            concat(validPromoBody, new byte[] {1}),
            concat(validPromoBody, new byte[] {1, 2, 3, 4}));
        for (int i = 0; i < invalidBodies.size(); i++) {
          handler.onUplink(session, new Packet(FeatureHandler.OP_PURCHASE_PRODUCT, invalidBodies.get(i)));
          List<OutboundPacket> outs = drainOutboundPackets(channel);
          require(outs.size() == 1
                  && outs.get(0).opcode() == FeaturePackets.OP_PURCHASE_RESULT
                  && outs.get(0).resultCode() == 1,
              "vanilla invalid 0xC30D #" + i + " emits single 0x0591 Result=1");
          require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeSpoof,
              "vanilla invalid 0xC30D #" + i + " zero debit");
        }

        // Valid complete 0xC30D debits effectivePrice=300 and emits 0x0591 (Result=0, type=1) + 0xEF48.
        handler.onUplink(session, new Packet(FeatureHandler.OP_PURCHASE_PRODUCT, validPromoBody));
        List<OutboundPacket> okOuts = drainOutboundPackets(channel);
        require(okOuts.size() == 2
                && okOuts.get(0).opcode() == FeaturePackets.OP_PURCHASE_RESULT
                && okOuts.get(0).resultCode() == 0
                && okOuts.get(0).productType() == 1
                && okOuts.get(1).opcode() == FeaturePackets.OP_CASH_INFO,
            "vanilla valid 0xC30D emits 0x0591(Result=0,type=1) + 0xEF48");
        require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeSpoof - 300,
            "vanilla valid 0xC30D debited 300");

        // Valid complete 0xC30D with empty target and 3-byte trailing padding also succeeds.
        byte[] paddedBody = concat(soloPurchaseBody(1001, "", 1, 0, 300), new byte[] {0, 0, 0});
        handler.onUplink(session, new Packet(FeatureHandler.OP_PURCHASE_PRODUCT, paddedBody));
        List<OutboundPacket> paddedOuts = drainOutboundPackets(channel);
        require(paddedOuts.size() == 2
                && paddedOuts.get(0).opcode() == FeaturePackets.OP_PURCHASE_RESULT
                && paddedOuts.get(0).resultCode() == 0
                && paddedOuts.get(1).opcode() == FeaturePackets.OP_CASH_INFO,
            "vanilla valid padded 0xC30D emits 0x0591 + 0xEF48");
        require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeSpoof - 600,
            "vanilla valid padded 0xC30D debited 300");

        // 0x16C3 failure branches: empty body, invalid tier byte, insufficient cash all emit 0x0591 Result=1.
        int cashBeforeMem = queryInt(db, "SELECT cash_point FROM account WHERE id=1");
        handler.onUplink(session, new Packet(FeatureHandler.OP_UPDATE_MEMBERSHIP, new byte[0]));
        require(drainPurchaseResults(channel).equals(List.of(1)),
            "vanilla 0x16C3 empty body emits 0x0591 Result=1");
        handler.onUplink(session, new Packet(FeatureHandler.OP_UPDATE_MEMBERSHIP, new byte[] {0x00}));
        require(drainPurchaseResults(channel).equals(List.of(1)),
            "vanilla 0x16C3 invalid tier 0x00 emits 0x0591 Result=1");
        handler.onUplink(session, new Packet(FeatureHandler.OP_UPDATE_MEMBERSHIP, new byte[] {(byte) 0xFF}));
        require(drainPurchaseResults(channel).equals(List.of(1)),
            "vanilla 0x16C3 invalid tier 0xFF emits 0x0591 Result=1");
        require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeMem,
            "vanilla 0x16C3 invalid requests zero debit");

        try (var c = db.open(); var s = c.createStatement()) {
          s.execute("UPDATE account SET cash_point=10 WHERE id=1");
        }
        handler.onUplink(session, new Packet(FeatureHandler.OP_UPDATE_MEMBERSHIP, new byte[] {87}));
        require(drainPurchaseResults(channel).equals(List.of(1)),
            "vanilla 0x16C3 insufficient cash emits 0x0591 Result=1");
        require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == 10,
            "vanilla 0x16C3 insufficient cash zero debit");
        try (var c = db.open(); var s = c.createStatement()) {
          s.execute("UPDATE account SET cash_point=" + cashBeforeMem + " WHERE id=1");
        }
      } finally {
        channel.finishAndReleaseAll();
      }

      // Case 2 & Case 3 (vanilla)
      verifyCatalogGates(db, service, "vanilla");
      verifyGlobalStock(db, service, "vanilla");
      verifyExpandInventoryVipGuard(ctx, "vanilla");
    }
  }

  private static void verifyDirectPurchaseVipGate(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (var c = db.open(); var sql = c.createStatement()) {
        sql.execute("CREATE TABLE account(id INTEGER PRIMARY KEY,login TEXT,password_hash TEXT DEFAULT '',"
            + "cash_point INT,bound_cash_point INT DEFAULT 0)");
        sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INT,slot_index INT DEFAULT 0,"
            + "name TEXT DEFAULT 'Hero',class_id INT DEFAULT 1,level INT DEFAULT 5)");
        sql.execute("CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY,"
            + "paid_expand_level INT,updated_at TEXT)");
        sql.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT,SlotSize INT,"
            + "CashInventoryNumber INT,src_file TEXT)");
        sql.execute("CREATE TABLE inventory_expansion_product(expand_level INTEGER PRIMARY KEY,oid_product INT)");
        sql.execute("CREATE TABLE direct_purchase_product(oid_product INTEGER PRIMARY KEY,price INT,"
            + "discount_price INT,product_type INT,enabled INT,is_cash_usable INT,usable_class INT DEFAULT 0,"
            + "sale_period_micros INTEGER DEFAULT 0,limit_week TEXT DEFAULT '',limit_time TEXT DEFAULT '',"
            + "is_buyable_vip INT DEFAULT 0,account_max_quantity INT DEFAULT 0,purchase_interval INT DEFAULT 0,"
            + "limit_product_count INT DEFAULT 0,sold_count INT DEFAULT 0)");
        sql.execute("CREATE TABLE inventory_expansion_purchase(character_id INT,expand_level INT,"
            + "oid_product INT,cash_price INT)");
        sql.execute("CREATE TABLE inventory_expansion_request(character_id INT,request_key TEXT,"
            + "expand_level INT,PRIMARY KEY(character_id,request_key))");
        sql.execute("CREATE TABLE account_dye_point(account_id INTEGER PRIMARY KEY,points INT)");
        sql.execute("CREATE TABLE dye_point_product(oid_product INTEGER PRIMARY KEY,points INT)");
        sql.execute("CREATE TABLE dye_point_purchase(account_id INT,oid_product INT,cash_cost INT,"
            + "points_added INT,old_points INT,new_points INT)");
        sql.execute("CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,vip_step INT,"
            + "membership_expire TEXT,noble_ticket_expire TEXT)");
        sql.execute("INSERT INTO account(id,login,cash_point) VALUES(1,'vip_direct',1000)");
        sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level)"
            + " VALUES(7,1,0,'VipDirectRole',1,5)");
        sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml'),"
            + "(1001,56,1,'GeneralInfo_CN.xml'),(1002,64,2,'GeneralInfo_CN.xml'),"
            + "(1003,72,3,'GeneralInfo_CN.xml')");
        sql.execute("INSERT INTO inventory_expansion_product VALUES(1001,501),(1002,502),(1003,503)");
        sql.execute("INSERT INTO direct_purchase_product(oid_product,price,discount_price,product_type,"
            + "enabled,is_cash_usable,is_buyable_vip) VALUES(501,100,0,5,1,1,1),(502,150,0,6,1,1,1),"
            + "(601,80,0,1,1,1,1)");
        sql.execute("INSERT INTO direct_purchase_product(oid_product,price,discount_price,product_type,"
            + "enabled,is_cash_usable,is_buyable_vip,limit_product_count,sold_count)"
            + " VALUES(503,90,0,7,1,1,0,1,NULL)");
        sql.execute("INSERT INTO dye_point_product VALUES(601,10)");
      }

      var capacity = new InventoryCapacityDao(db);
      var sessionValues = new SessionValuesDao(db);
      String pastTs = LocalDateTime.now().minusMinutes(5).format(TS);
      String futureTs = LocalDateTime.now().plusDays(1).format(TS);

      // Case 1: vip_step=2 with expired membership_expire and NULL noble_ticket_expire must be rejected.
      try (var c = db.open(); var st = c.prepareStatement(
          "INSERT INTO account_vip(account_id,vip_step,membership_expire,noble_ticket_expire)"
              + " VALUES(1,2,?,NULL)")) {
        st.setString(1, pastTs);
        st.executeUpdate();
      }
      var expiredExp = capacity.purchase(7, 1, "vip-step2-expired-exp");
      require(!expiredExp.ok() && "UNAVAILABLE".equals(expiredExp.code()) && !expiredExp.changed(),
          "direct expansion rejected for vip_step=2 with expired membership_expire");
      require(capacity.state(7).slots() == 24, "rejected direct expansion slots unchanged");
      require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == 1000,
          "rejected direct expansion zero debit");

      var expiredDye = sessionValues.buyDye(1, 7, 601);
      require(!expiredDye.success() && expiredDye.after() == 0 && expiredDye.cash() == 1000,
          "direct dye rejected for vip_step=2 with expired membership_expire");
      require(sessionValues.dyePoints(1) == 0, "rejected direct dye points unchanged");
      require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == 1000,
          "rejected direct dye zero debit");

      // Case 2a: vip_step=1 with future membership_expire is allowed.
      try (var c = db.open(); var st = c.prepareStatement(
          "UPDATE account_vip SET vip_step=1, membership_expire=?, noble_ticket_expire=NULL WHERE account_id=1")) {
        st.setString(1, futureTs);
        st.executeUpdate();
      }
      var activeMemExp = capacity.purchase(7, 1, "vip-step1-active-mem-exp");
      require(activeMemExp.ok() && activeMemExp.changed() && activeMemExp.state().slots() == 56
              && activeMemExp.cash() == 900,
          "direct expansion allowed for vip_step=1 with future membership_expire");
      var activeMemDye = sessionValues.buyDye(1, 7, 601);
      require(activeMemDye.success() && activeMemDye.after() == 10 && activeMemDye.cash() == 820,
          "direct dye allowed for vip_step=1 with future membership_expire");

      // Case 2b: vip_step=1 with NULL membership_expire and future noble_ticket_expire is allowed.
      try (var c = db.open(); var st = c.prepareStatement(
          "UPDATE account_vip SET vip_step=1, membership_expire=NULL, noble_ticket_expire=? WHERE account_id=1")) {
        st.setString(1, futureTs);
        st.executeUpdate();
      }
      var activeNobleExp = capacity.purchase(7, 1, "vip-step1-active-noble-exp");
      require(activeNobleExp.ok() && activeNobleExp.changed() && activeNobleExp.state().slots() == 64
              && activeNobleExp.cash() == 670,
          "direct expansion allowed for vip_step=1 with future noble_ticket_expire");
      var activeNobleDye = sessionValues.buyDye(1, 7, 601);
      require(activeNobleDye.success() && activeNobleDye.after() == 20 && activeNobleDye.cash() == 590,
          "direct dye allowed for vip_step=1 with future noble_ticket_expire");

      // Malformed expiry and legacy account_vip without expiry columns fail-closed.
      try (var c = db.open(); var s = c.createStatement()) {
        s.execute("UPDATE account_vip SET vip_step=5, membership_expire='invalid-ts', noble_ticket_expire='' WHERE account_id=1");
      }
      require(!sessionValues.buyDye(1, 7, 601).success(),
          "direct dye fails closed on malformed expiry even with vip_step=5");
      try (var c = db.open(); var s = c.createStatement()) {
        s.execute("DROP TABLE account_vip");
        s.execute("CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,vip_step INT)");
        s.execute("INSERT INTO account_vip VALUES(1,5)");
      }
      require(!sessionValues.buyDye(1, 7, 601).success(),
          "direct dye fails closed when account_vip lacks expiry columns");
      require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == 590,
          "fail-closed direct dye rejections zero debit");

      // Nullable direct_purchase_product.sold_count with limit_product_count=1 must succeed once.
      var nullSoldExp = capacity.purchase(7, 1, "direct-null-sold-count-1");
      require(nullSoldExp.ok() && nullSoldExp.changed() && nullSoldExp.state().slots() == 72
              && nullSoldExp.cash() == 500,
          "direct expansion with NULL sold_count and limit_product_count=1 succeeds");
      require(queryInt(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=503") == 1,
          "direct expansion increments NULL sold_count to 1");
      try (var c = db.open(); var s = c.createStatement()) {
        s.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level)"
            + " VALUES(8,1,1,'VipDirectRole2',1,5)");
        s.execute("INSERT INTO character_inventory_expansion(character_id,paid_expand_level) VALUES(8,1002)");
      }
      var soldOutExp = capacity.purchase(8, 1, "direct-null-sold-count-2");
      require(!soldOutExp.ok() && "UNAVAILABLE".equals(soldOutExp.code()) && !soldOutExp.changed(),
          "direct expansion rejected once limit_product_count=1 is exhausted");
      require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == 500,
          "sold-out direct expansion zero debit");
    }
  }

  private static void verifyP12SaleWindowDelegation() {
    LocalDateTime endMidday = LocalDateTime.of(2026, 6, 1, 12, 0, 0);
    LocalDateTime endLastSec = LocalDateTime.of(2026, 6, 1, 23, 59, 59);
    LocalDateTime afterEnd = LocalDateTime.of(2026, 6, 2, 0, 0, 0);
    require(P12EntitlementCatalogGuard.isWithinSaleWindow("2026-06-01", "2026-06-01", "", "", endMidday),
        "pure-date sale_period_end allows 12:00:00 on end day");
    require(P12EntitlementCatalogGuard.isWithinSaleWindow("2026-06-01", "2026-06-01", "", "", endLastSec),
        "pure-date sale_period_end allows 23:59:59 on end day");
    require(!P12EntitlementCatalogGuard.isWithinSaleWindow("2026-06-01", "2026-06-01", "", "", afterEnd),
        "pure-date sale_period_end rejects after 23:59:59");

    LocalDateTime wedMorning = LocalDateTime.of(2026, 6, 3, 10, 30, 0);
    LocalDateTime wedLate = LocalDateTime.of(2026, 6, 3, 23, 59, 59);
    LocalDateTime wedMid = LocalDateTime.of(2026, 6, 3, 15, 0, 0);
    LocalDateTime satMorning = LocalDateTime.of(2026, 6, 6, 10, 30, 0);
    String multiWindow = "09:00~12:00,22:00-24:00";
    require(P12EntitlementCatalogGuard.isWithinSaleWindow("", "", "MON-FRI", multiWindow, wedMorning),
        "MON-FRI and ~ time window accepted");
    require(P12EntitlementCatalogGuard.isWithinSaleWindow("", "", "MON-FRI", multiWindow, wedLate),
        "MON-FRI and 24:00 upper bound accepted");
    require(!P12EntitlementCatalogGuard.isWithinSaleWindow("", "", "MON-FRI", multiWindow, wedMid),
        "outside multi-window time rejected");
    require(!P12EntitlementCatalogGuard.isWithinSaleWindow("", "", "MON-FRI", multiWindow, satMorning),
        "Saturday rejected for MON-FRI");
    require(!P12EntitlementCatalogGuard.isWithinSaleWindow("", "", "WED,BAD_DAY", "", wedMorning),
        "invalid weekday token fails closed");
    require(!P12EntitlementCatalogGuard.isWithinSaleWindow("", "", "", "09:00-12:00,BAD_TIME", wedMorning),
        "invalid time token fails closed");
  }

  private static void verifyP12NullableGlobalStock(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (var c = db.open(); var sql = c.createStatement()) {
        sql.execute("CREATE TABLE account(id INTEGER PRIMARY KEY,cash_point INTEGER,bound_cash_point INTEGER DEFAULT 0)");
        sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER,"
            + "class_id INTEGER DEFAULT 1,level INTEGER DEFAULT 40,gold INTEGER DEFAULT 0,delete_at TEXT)");
        sql.execute("CREATE TABLE cash_product(product_id TEXT PRIMARY KEY,oid_product INTEGER,"
            + "category TEXT,price_point INTEGER,discount_price INTEGER DEFAULT 0,"
            + "is_cash_usable INTEGER DEFAULT 1,is_gold_usable INTEGER DEFAULT 0,"
            + "on_shelf INTEGER DEFAULT 1,limit_product_count INTEGER,sold_count INTEGER)");
        sql.execute("INSERT INTO account(id,cash_point) VALUES(1,1000)");
        sql.execute("INSERT INTO game_character(id,account_id,class_id,level) VALUES(7,1,1,40)");
        sql.execute("INSERT INTO cash_product(product_id,oid_product,category,price_point,"
            + "limit_product_count,sold_count) VALUES"
            + "('entitlement_e58d',8001,'BATTLE_PASS',100,1,NULL),"
            + "('entitlement_e0e9',8002,'CUSTOM_PACKAGE',120,NULL,NULL)");
      }
      var dao = new P12WaveStateDao(db);
      var bpStatus = P12EntitlementTransactions.checkBuyableStatus(
          dao, 7, P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS, 0L, null);
      require(bpStatus.buyable(), "P12 precheck allows NULL sold_count with limit_product_count=1");
      var bpBuy = P12EntitlementTransactions.purchaseEntitlementAtomic(
          dao, 7, P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS, 0L,
          "bp_null_sold", 0L, null, 0, (P12EntitlementTransactions.QuotaRule) null, null);
      require(bpBuy != null, "P12 purchase succeeds with NULL sold_count and limit_product_count=1");
      require(queryInt(db, "SELECT sold_count FROM cash_product WHERE product_id='entitlement_e58d'") == 1,
          "P12 purchase increments NULL sold_count to 1");

      var customStatus = P12EntitlementTransactions.checkBuyableStatus(
          dao, 7, P12EconomyService.OP_CASHSHOP_BUY_CUSTOM, 0L, null);
      require(customStatus.buyable(), "P12 precheck allows NULL limit_product_count and NULL sold_count");
      var customBuy = P12EntitlementTransactions.purchaseEntitlementAtomic(
          dao, 7, P12EconomyService.OP_CASHSHOP_BUY_CUSTOM, 0L,
          "custom_null_limit", 0L, null, 0, (P12EntitlementTransactions.QuotaRule) null, null);
      require(customBuy != null, "P12 purchase succeeds with NULL limit_product_count");
      require(queryInt(db, "SELECT sold_count FROM cash_product WHERE product_id='entitlement_e0e9'") == 1,
          "P12 purchase increments NULL sold_count when limit_product_count is NULL");

      verifyP12ConsumeSoldCountWithoutLimitColumn(db);
    }
  }

  private static void verifyP12ConsumeSoldCountWithoutLimitColumn(Database db) throws Exception {
    try (var c = db.open(); var sql = c.createStatement()) {
      sql.execute("DROP TABLE cash_product");
      sql.execute("CREATE TABLE cash_product(product_id TEXT PRIMARY KEY,sold_count INTEGER)");
      sql.execute("INSERT INTO cash_product(product_id,sold_count) VALUES('entitlement_legacy',NULL)");
      var offer = new P12EntitlementCatalogGuard.CatalogOffer(
          new P12EntitlementTransactions.EntitlementOffer("entitlement_legacy", 100L, true),
          "CONSUME", 0, 0, 0, 0, "", "", 0L, "", "", 0, 0, 0, 0, true, false, false, 0L);
      P12EntitlementCatalogGuard.consumeGlobalStockInTx(c, offer);
    }
    require(queryInt(db, "SELECT sold_count FROM cash_product WHERE product_id='entitlement_legacy'") == 1,
        "consumeGlobalStockInTx handles NULL sold_count without limit_product_count column");
  }


  private static int dispatchCancel0x5706(Database db, Session session, long storageId) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(
        db,
        session,
        new Packet(
            P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
            new PacketWriter().u64(storageId).toByteArray()),
        sink::add);
    require(!sink.isEmpty(), "0x5706 must emit a reply packet");
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE),
            sink.get(0).body());
    return ((Number) decoded.get("Result")).intValue();
  }

  private static void verifyPurchaseLogIdRefundClosure(Path dbPath) throws Exception {
    try (var ctx = openContext(dbPath, true)) {
      var db = ctx.database();
      var service = ctx.features().service();
      var stateDao = new P12WaveStateDao(db);
      try (var c = db.open(); var s = c.createStatement()) {
        insertProduct(c, "refund_item_a", 4001, "CONSUME", 1, 100, 0, 0, 1, 0, 0, "", "", "", "", 0, "");
        s.execute("UPDATE cash_product SET is_refundable=1 WHERE product_id='refund_item_a'");
        s.execute("UPDATE account SET cash_point=10000, bound_cash_point=0 WHERE id=1");
      }

      var channel = new EmbeddedChannel();
      try {
        var session = makeSession(channel);

        // 1. Price-change arbitrage prevention: buy at 100 (#1), raise price to 500, buy at 500 (#2),
        // cancel #1 -> exact +100, cancel #2 -> exact +500, net refund == 600 == net paid.
        require(service.purchase(1, 7, "refund_item_a").ok(), "promo purchase at 100 ok");
        long storage1 =
            queryInt(db, "SELECT MAX(id) FROM character_cash_storage WHERE character_id=7");
        long log1 =
            queryInt(
                db,
                "SELECT purchase_log_id FROM character_cash_storage WHERE id=" + storage1);
        require(log1 > 0, "storage #1 linked to positive purchase_log_id");

        try (var c = db.open(); var s = c.createStatement()) {
          s.execute("UPDATE cash_product SET price_point=500 WHERE product_id='refund_item_a'");
        }
        require(service.purchase(1, 7, "refund_item_a").ok(), "full-price purchase at 500 ok");
        long storage2 =
            queryInt(db, "SELECT MAX(id) FROM character_cash_storage WHERE character_id=7");
        long log2 =
            queryInt(
                db,
                "SELECT purchase_log_id FROM character_cash_storage WHERE id=" + storage2);
        require(log2 > log1, "storage #2 linked to distinct purchase_log_id");
        require(
            queryInt(db, "SELECT cash_point FROM account WHERE id=1") == 9400,
            "total debited after 100 + 500 purchases is 600");

        require(
            dispatchCancel0x5706(db, session, storage1) == 0,
            "cancel storage #1 (100) returns Result=0");
        require(
            queryInt(db, "SELECT cash_point FROM account WHERE id=1") == 9500,
            "cancelling storage #1 refunds exact 100 (not 500)");

        require(
            dispatchCancel0x5706(db, session, storage2) == 0,
            "cancel storage #2 (500) returns Result=0");
        require(
            queryInt(db, "SELECT cash_point FROM account WHERE id=1") == 10000,
            "cancelling storage #2 refunds exact 500 (total refunded == 600)");

        // 2. Free reward cash-out prevention: buy at 500 and mark CLAIMED, then grant free reward
        // with the same product_id via grantStorageRewardInTx; 0x5706 cancel must be rejected.
        require(service.purchase(1, 7, "refund_item_a").ok(), "paid purchase at 500 before reward ok");
        long paidStorage =
            queryInt(db, "SELECT MAX(id) FROM character_cash_storage WHERE character_id=7");
        try (var c = db.open(); var s = c.createStatement()) {
          s.execute("UPDATE character_cash_storage SET status='CLAIMED' WHERE id=" + paidStorage);
          CashShopStore.grantStorageRewardInTx(c, 7L, 101L, "ITEM_TEST", "refund_item_a", 1);
        }
        long freeStorage =
            queryInt(db, "SELECT MAX(id) FROM character_cash_storage WHERE character_id=7");
        require(
            queryText(
                    db,
                    "SELECT purchase_log_id FROM character_cash_storage WHERE id=" + freeStorage)
                == null,
            "free storage reward persists purchase_log_id IS NULL");
        int cashBeforeFreeCancel = queryInt(db, "SELECT cash_point FROM account WHERE id=1");
        require(cashBeforeFreeCancel == 9500, "cash balance before free reward cancel is 9500");
        require(
            dispatchCancel0x5706(db, session, freeStorage) == 1,
            "0x5706 rejects free reward storage entry with Result=1");
        require(
            !CashShopStore.cancelPurchase(stateDao, 1L, 7, freeStorage),
            "CashShopStore.cancelPurchase rejects free reward storage entry");
        require(
            queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeFreeCancel,
            "rejected free reward cancel leaves cash_point unchanged");
        require(
            "STORED".equals(
                queryText(db, "SELECT status FROM character_cash_storage WHERE id=" + freeStorage)),
            "rejected free reward remains STORED");

        // 3. Legacy unlinked record fail-closed: STORED row with purchase_log_id IS NULL must fail
        // even when an unrefunded OK purchase log exists for the same product.
        try (var c = db.open(); var s = c.createStatement()) {
          s.execute(
              "INSERT INTO character_cash_storage(character_id,item_row_id,item_id,product_id,"
                  + "status,tab,slot_index,stack_count,purchase_log_id)"
                  + " VALUES(7,101,'ITEM_TEST','refund_item_a','STORED','PURCHASE',99,1,NULL)");
        }
        long legacyStorage =
            queryInt(db, "SELECT MAX(id) FROM character_cash_storage WHERE character_id=7");
        require(
            dispatchCancel0x5706(db, session, legacyStorage) == 1,
            "legacy purchase_log_id IS NULL entry rejected fail-closed");
        require(
            queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeFreeCancel,
            "rejected legacy cancel leaves cash_point unchanged");

        // 4. Duplicate refund prevention for the same purchase_log_id: another STORED row pointing
        // to an already-refunded purchase_log_id must be rejected.
        try (var c = db.open(); var s = c.createStatement()) {
          s.execute(
              "INSERT INTO character_cash_storage(character_id,item_row_id,item_id,product_id,"
                  + "status,tab,slot_index,stack_count,purchase_log_id)"
                  + " VALUES(7,101,'ITEM_TEST','refund_item_a','STORED','PURCHASE',100,1,"
                  + log2 + ")");
        }
        long dupLinkStorage =
            queryInt(db, "SELECT MAX(id) FROM character_cash_storage WHERE character_id=7");
        require(
            dispatchCancel0x5706(db, session, dupLinkStorage) == 1,
            "already-refunded purchase_log_id cannot be refunded twice");
        require(
            queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeFreeCancel,
            "duplicate purchase_log_id cancel leaves cash_point unchanged");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void verifyDirectOidRoutingAllSixGroups() {
    long[] contractOids = {104100211L, 104100212L, 104100213L, 105000023L, 105000024L, 105000025L};
    for (long oid : contractOids) {
      require(
          P12EntitlementCatalogGuard.inferOpcodeFromDirectOid(oid)
              == P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND,
          "inferOpcodeFromDirectOid(" + oid + ") == 0x2263");
    }
    long[] stepUpOids = {104100501L, 104100502L, 104100503L, 104100504L, 121002688L};
    for (long oid : stepUpOids) {
      require(
          P12EntitlementCatalogGuard.inferOpcodeFromDirectOid(oid)
              == P12EconomyService.OP_CASHSHOP_VIP_STEP_UP,
          "inferOpcodeFromDirectOid(" + oid + ") == 0xA2CB");
    }
    long[] boostOids = {104100401L, 104100402L, 104100403L};
    for (long oid : boostOids) {
      require(
          P12EntitlementCatalogGuard.inferOpcodeFromDirectOid(oid)
              == P12EconomyService.OP_CASHSHOP_VIP_BOOST,
          "inferOpcodeFromDirectOid(" + oid + ") == 0x4977");
    }
    for (long oid = 104100801L; oid <= 104100810L; oid++) {
      require(
          P12EntitlementCatalogGuard.inferOpcodeFromDirectOid(oid)
              == P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION,
          "inferOpcodeFromDirectOid(" + oid + ") == 0x2184");
    }
    long[] periodOids = {121008436L, 121008440L, 121008446L, 121008689L, 122000401L};
    for (long oid : periodOids) {
      require(
          P12EntitlementCatalogGuard.inferOpcodeFromDirectOid(oid)
              == P12EconomyService.OP_CASHSHOP_PERIOD_PKG,
          "inferOpcodeFromDirectOid(" + oid + ") == 0x0040");
    }
    long[] customOids = {121003953L, 121003956L, 122000932L, 122000933L};
    for (long oid : customOids) {
      require(
          P12EntitlementCatalogGuard.inferOpcodeFromDirectOid(oid)
              == P12EconomyService.OP_CASHSHOP_BUY_CUSTOM,
          "inferOpcodeFromDirectOid(" + oid + ") == 0xE0E9");
    }
    require(
        P12EntitlementCatalogGuard.inferOpcodeFromDirectOid(999999999L) == 0,
        "inferOpcodeFromDirectOid(unknown) == 0");
  }

  private static void verifyCooldownAndLevelParity(Path dbPath) throws Exception {
    try (var ctx = openContext(dbPath, true)) {
      var db = ctx.database();
      var service = ctx.features().service();
      var featureDb = new FeatureDb(db);
      var stateDao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      try {
        try (var c = db.open(); var st = c.createStatement()) {
          st.execute("ALTER TABLE cash_product ADD COLUMN min_level INTEGER NOT NULL DEFAULT 0");
          st.execute("ALTER TABLE cash_product ADD COLUMN max_level INTEGER NOT NULL DEFAULT 0");
          insertProduct(c, "cooldown_1d", 4101, "CONSUME", 1, 100, 0, 0, 1, 0, 0, "", "", "", "", 0, "");
          st.execute("UPDATE cash_product SET purchase_interval=1 WHERE product_id='cooldown_1d'");
          insertProduct(c, "lvl50_item", 4102, "CONSUME", 1, 120, 0, 0, 1, 0, 0, "", "", "", "", 0, "");
          st.execute("UPDATE cash_product SET min_level=50, max_level=60 WHERE product_id='lvl50_item'");
          st.execute("UPDATE game_character SET level=10 WHERE id=7");
        }

        // 1. purchase_interval=1: visible in catalog, allowed before first buy, rejected during cooldown, allowed after cooldown.
        var cooldownProduct = CashCatalogQueries.product(featureDb, "cooldown_1d");
        try (var c = db.open()) {
          require(
              CashShopCatalogPolicy.isCatalogProductVisible(c, cooldownProduct, 1L, 1, DailyGrants.now()),
              "purchase_interval=1 product remains visible in catalog");
          var offer = CashShopCatalogPolicy.loadOffer(featureDb, c, "cooldown_1d");
          require(
              CashShopCatalogPolicy.isOfferAvailable(c, offer, 1L, 7L, 1, 10, true, DailyGrants.now()),
              "purchase_interval=1 offer available before first purchase");
        }
        require(
            P12EntitlementTransactions.checkBuyableStatus(stateDao, 7, 4101L, null).buyable(),
            "0x0353 allows purchase_interval=1 product before first purchase");

        int cashBeforeCooldown = queryInt(db, "SELECT cash_point FROM account WHERE id=1");
        require(service.purchase(1, 7, "cooldown_1d").ok(), "first purchase of purchase_interval=1 succeeds");
        require(
            queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeCooldown - 100,
            "first purchase of purchase_interval=1 debits 100");

        var duringCooldownPrecheck = P12EntitlementTransactions.checkBuyableStatus(stateDao, 7, 4101L, null);
        require(
            !duringCooldownPrecheck.buyable() && duringCooldownPrecheck.remainDays() == 1L,
            "0x0353 rejects purchase_interval=1 during cooldown with remainDays=1");
        try (var c = db.open()) {
          var offer = CashShopCatalogPolicy.loadOffer(featureDb, c, "cooldown_1d");
          require(
              !CashShopCatalogPolicy.isOfferAvailable(c, offer, 1L, 7L, 1, 10, true, DailyGrants.now()),
              "CashShopCatalogPolicy.isOfferAvailable rejects purchase_interval=1 during cooldown");
        }
        var secondDuringCooldown = service.purchase(1, 7, "cooldown_1d");
        require(!secondDuringCooldown.ok(), "CashShopStore rejects repurchase during cooldown");
        require(
            queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeCooldown - 100,
            "rejected cooldown repurchase zero debit");

        // Backdate purchase timestamp by 2 days -> cooldown expired
        String twoDaysAgo = DailyGrants.now().minusDays(2).format(TS);
        try (var c = db.open();
            var ps = c.prepareStatement(
                "UPDATE cash_purchase_log SET at=? WHERE character_id=7 AND product_id='cooldown_1d'")) {
          ps.setString(1, twoDaysAgo);
          ps.executeUpdate();
        }
        require(
            P12EntitlementTransactions.checkBuyableStatus(stateDao, 7, 4101L, null).buyable(),
            "0x0353 allows purchase_interval=1 after cooldown expires");
        try (var c = db.open()) {
          var offer = CashShopCatalogPolicy.loadOffer(featureDb, c, "cooldown_1d");
          require(
              CashShopCatalogPolicy.isOfferAvailable(c, offer, 1L, 7L, 1, 10, true, DailyGrants.now()),
              "CashShopCatalogPolicy.isOfferAvailable allows purchase_interval=1 after cooldown expires");
        }
        require(service.purchase(1, 7, "cooldown_1d").ok(), "CashShopStore allows repurchase after cooldown expires");

        // 2. min_level=50, max_level=60: level 10 character rejected by both 0x0353 and CashShopStore with zero debit.
        int cashBeforeLvl = queryInt(db, "SELECT cash_point FROM account WHERE id=1");
        require(
            !P12EntitlementTransactions.checkBuyableStatus(stateDao, 7, 4102L, null).buyable(),
            "0x0353 rejects min_level=50 product for level 10 character");
        var lowLvlBuy = service.purchase(1, 7, "lvl50_item");
        require(!lowLvlBuy.ok() && "UNAVAILABLE".equals(lowLvlBuy.code()),
            "CashShopStore rejects min_level=50 product for level 10 character");
        require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeLvl,
            "CashShopStore rejected low-level purchase zero debit");

        // Level 70 exceeds max_level=60 -> rejected by both 0x0353 and CashShopStore
        try (var c = db.open(); var st = c.createStatement()) {
          st.execute("UPDATE game_character SET level=70 WHERE id=7");
        }
        require(
            !P12EntitlementTransactions.checkBuyableStatus(stateDao, 7, 4102L, null).buyable(),
            "0x0353 rejects max_level=60 product for level 70 character");
        require(!service.purchase(1, 7, "lvl50_item").ok(),
            "CashShopStore rejects max_level=60 product for level 70 character");
        require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeLvl,
            "CashShopStore rejected over-level purchase zero debit");

        // Level 50 meets range -> accepted by both 0x0353 and CashShopStore
        try (var c = db.open(); var st = c.createStatement()) {
          st.execute("UPDATE game_character SET level=50 WHERE id=7");
        }
        require(
            P12EntitlementTransactions.checkBuyableStatus(stateDao, 7, 4102L, null).buyable(),
            "0x0353 accepts min_level=50 product for level 50 character");
        require(service.purchase(1, 7, "lvl50_item").ok(),
            "CashShopStore accepts min_level=50 product for level 50 character");
        require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeLvl - 120,
            "CashShopStore level 50 purchase debits 120");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyDiscountCouponPolicyAndStockGuard(Path dbPath) throws Exception {
    try (var ctx = openContext(dbPath, true)) {
      var db = ctx.database();
      var stateDao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      long futureMs = System.currentTimeMillis() + 86_400_000L;
      try {
        P12EntitlementTransactions.useDiscountCouponAtomic(stateDao, 7, 1L, 1L, "shop_tester");
        try (var c = db.open(); var st = c.createStatement()) {
          st.execute("ALTER TABLE cash_product ADD COLUMN min_level INTEGER NOT NULL DEFAULT 0");
          st.execute("ALTER TABLE cash_product ADD COLUMN max_level INTEGER NOT NULL DEFAULT 0");
          st.execute(
              "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level)"
                  + " VALUES(8,1,1,'AltRole',1,55)");
          insertProduct(c, "cpn_stock_1", 5101, "CONSUME", 1, 200, 0, 0, 1, 0, 1, "", "", "", "", 0, "");
          insertProduct(c, "cpn_char_lim", 5102, "CONSUME", 1, 100, 0, 0, 1, 0, 0, "", "", "", "", 0, "");
          st.execute("UPDATE cash_product SET purchase_limit=1 WHERE product_id='cpn_char_lim'");
          insertProduct(c, "cpn_acct_lim", 5103, "CONSUME", 1, 100, 0, 0, 1, 1, 0, "", "", "", "", 0, "");
          insertProduct(c, "cpn_cooldown", 5104, "CONSUME", 1, 100, 0, 0, 1, 0, 0, "", "", "", "", 0, "");
          st.execute("UPDATE cash_product SET purchase_interval=1 WHERE product_id='cpn_cooldown'");
          insertProduct(c, "cpn_lvl_gate", 5105, "CONSUME", 1, 100, 0, 0, 1, 0, 0, "", "", "", "", 0, "");
          st.execute("UPDATE cash_product SET min_level=50, max_level=60 WHERE product_id='cpn_lvl_gate'");
          insertProduct(c, "cpn_member", 5106, "MEMBERSHIP", 1, 100, 0, 0, 1, 0, 0, "", "", "", "", 0, "");
          insertProduct(c, "cpn_type2", 5107, "CONSUME", 1, 100, 0, 0, 2, 0, 0, "", "", "", "", 0, "");
          st.execute(
              "INSERT INTO p12_cashshop_coupon(coupon_id,character_id,target_oid_product,"
                  + "discount_rate,expires_at,status) VALUES"
                  + "(9001,7,5101,20," + futureMs + ",'AVAILABLE'),"
                  + "(9002,7,5101,20," + futureMs + ",'AVAILABLE'),"
                  + "(9003,7,5102,20," + futureMs + ",'AVAILABLE'),"
                  + "(9004,7,5102,20," + futureMs + ",'AVAILABLE'),"
                  + "(9005,7,5103,20," + futureMs + ",'AVAILABLE'),"
                  + "(9006,8,5103,20," + futureMs + ",'AVAILABLE'),"
                  + "(9007,7,5104,20," + futureMs + ",'AVAILABLE'),"
                  + "(9008,7,5104,20," + futureMs + ",'AVAILABLE'),"
                  + "(9009,7,5105,20," + futureMs + ",'AVAILABLE'),"
                  + "(9010,7,5106,20," + futureMs + ",'AVAILABLE'),"
                  + "(9011,7,5107,20," + futureMs + ",'AVAILABLE')");
        }

        // 1. Session account mismatch rejected before debit/stock mutation (both via P12CashShop 0xE700 and direct DAO call)
        int cash0 = queryInt(db, "SELECT cash_point FROM account WHERE id=1");
        var couponChannel = new EmbeddedChannel();
        try {
          Session wrongSession = makeSession(couponChannel);
          wrongSession.account("other_acct");
          wrongSession.villageEntry(true);
          List<Packet> sink = new ArrayList<>();
          P12WaveRouter.dispatch(
              db,
              wrongSession,
              new Packet(
                  P12EconomyService.OP_CASHSHOP_USE_COUPON,
                  new PacketWriter().u32(9001).u32(5101).toByteArray()),
              sink::add);
          require(!sink.isEmpty(), "0xE700 mismatch dispatch must emit reply packet");
          Map<String, Object> decoded =
              P12BinaryWireCodec.decodeReply(
                  P12BinaryWireCodec.route(P12EconomyService.OP_CASHSHOP_USE_COUPON),
                  sink.get(0).body());
          require(
              ((Number) decoded.get("Result")).intValue() == 1,
              "0xE700 via P12CashShop rejects mismatched session account");
        } finally {
          couponChannel.finishAndReleaseAll();
        }
        require(
            !P12EntitlementTransactions.useDiscountCouponAtomic(stateDao, 7, 9001L, 5101L, "other_acct"),
            "0xE700 rejects mismatched expectedAccount");
        require(
            queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cash0,
            "0xE700 account mismatch zero debit");
        require(
            "AVAILABLE".equals(queryText(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=9001")),
            "0xE700 account mismatch keeps coupon AVAILABLE");
        require(
            queryInt(db, "SELECT sold_count FROM cash_product WHERE product_id='cpn_stock_1'") == 0,
            "0xE700 account mismatch keeps sold_count unchanged");

        // 2. Global stock limit=1: first succeeds (sold_count=1), second rejected; 0x5706 cancel rejected
        require(
            P12EntitlementTransactions.useDiscountCouponAtomic(stateDao, 7, 9001L, 5101L, "shop_tester"),
            "0xE700 first global-stock coupon purchase succeeds");
        require(
            queryInt(db, "SELECT sold_count FROM cash_product WHERE product_id='cpn_stock_1'") == 1,
            "0xE700 increments sold_count to 1");
        int cashAfterStock1 = queryInt(db, "SELECT cash_point FROM account WHERE id=1");
        require(cashAfterStock1 == cash0 - 160, "0xE700 debits 200 * 80% = 160");
        require(
            !P12EntitlementTransactions.useDiscountCouponAtomic(stateDao, 7, 9002L, 5101L, "shop_tester"),
            "0xE700 rejects sold-out global-stock product");
        require(
            "AVAILABLE".equals(queryText(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=9002")),
            "0xE700 sold-out rejection keeps coupon AVAILABLE");
        require(
            queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashAfterStock1,
            "0xE700 sold-out rejection zero debit");
        long couponStorageId =
            queryInt(
                db,
                "SELECT MAX(id) FROM character_cash_storage WHERE character_id=7 AND product_id='cpn_stock_1'");
        require(
            !CashShopStore.cancelPurchase(stateDao, 1L, 7, couponStorageId),
            "0x5706 cancelPurchase rejects discount-coupon storage record");
        require(
            queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashAfterStock1,
            "rejected 0x5706 on coupon storage leaves cash unchanged");

        // 3. Character purchase limit=1
        require(
            P12EntitlementTransactions.useDiscountCouponAtomic(stateDao, 7, 9003L, 5102L, "shop_tester"),
            "0xE700 first char-limit purchase succeeds");
        int cashAfterCharLim = queryInt(db, "SELECT cash_point FROM account WHERE id=1");
        require(
            !P12EntitlementTransactions.useDiscountCouponAtomic(stateDao, 7, 9004L, 5102L, "shop_tester"),
            "0xE700 rejects exceeding character purchase_limit");
        require(
            queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashAfterCharLim,
            "0xE700 char-limit rejection zero debit");
        require(
            "AVAILABLE".equals(queryText(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=9004")),
            "0xE700 char-limit rejection keeps coupon AVAILABLE");

        // 4. Account purchase limit=1 (alt char 8 on same account 1)
        require(
            P12EntitlementTransactions.useDiscountCouponAtomic(stateDao, 7, 9005L, 5103L, "shop_tester"),
            "0xE700 first account-limit purchase succeeds");
        int cashAfterAcctLim = queryInt(db, "SELECT cash_point FROM account WHERE id=1");
        require(
            !P12EntitlementTransactions.useDiscountCouponAtomic(stateDao, 8, 9006L, 5103L, "shop_tester"),
            "0xE700 rejects exceeding account_max_quantity from alt character");
        require(
            queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashAfterAcctLim,
            "0xE700 account-limit rejection zero debit");
        require(
            "AVAILABLE".equals(queryText(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=9006")),
            "0xE700 account-limit rejection keeps coupon AVAILABLE");

        // 5. Purchase cooldown (purchase_interval=1)
        require(
            P12EntitlementTransactions.useDiscountCouponAtomic(stateDao, 7, 9007L, 5104L, "shop_tester"),
            "0xE700 first cooldown purchase succeeds");
        int cashAfterCooldown = queryInt(db, "SELECT cash_point FROM account WHERE id=1");
        require(
            !P12EntitlementTransactions.useDiscountCouponAtomic(stateDao, 7, 9008L, 5104L, "shop_tester"),
            "0xE700 rejects repurchase during purchase_interval cooldown");
        require(
            queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashAfterCooldown,
            "0xE700 cooldown rejection zero debit");
        require(
            "AVAILABLE".equals(queryText(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=9008")),
            "0xE700 cooldown rejection keeps coupon AVAILABLE");

        // 6. Level range (min_level=50, max_level=60): level 40 (<50) and 70 (>60) rejected, 55 accepted
        int cashBeforeLvl = queryInt(db, "SELECT cash_point FROM account WHERE id=1");
        require(
            !P12EntitlementTransactions.useDiscountCouponAtomic(stateDao, 7, 9009L, 5105L, "shop_tester"),
            "0xE700 rejects character below min_level");
        require(
            queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeLvl,
            "0xE700 below min_level zero debit");
        try (var c = db.open(); var st = c.createStatement()) {
          st.execute("UPDATE game_character SET level=70 WHERE id=7");
        }
        require(
            !P12EntitlementTransactions.useDiscountCouponAtomic(stateDao, 7, 9009L, 5105L, "shop_tester"),
            "0xE700 rejects character above max_level");
        require(
            queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeLvl,
            "0xE700 above max_level zero debit");
        require(
            "AVAILABLE".equals(queryText(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=9009")),
            "0xE700 level rejections keep coupon AVAILABLE");
        try (var c = db.open(); var st = c.createStatement()) {
          st.execute("UPDATE game_character SET level=55 WHERE id=7");
        }
        require(
            P12EntitlementTransactions.useDiscountCouponAtomic(stateDao, 7, 9009L, 5105L, "shop_tester"),
            "0xE700 accepts character within min_level..max_level");

        // 7. Non-storage products: MEMBERSHIP category and product_type != 1 rejected
        int cashBeforeNonStorage = queryInt(db, "SELECT cash_point FROM account WHERE id=1");
        require(
            !P12EntitlementTransactions.useDiscountCouponAtomic(stateDao, 7, 9010L, 5106L, "shop_tester"),
            "0xE700 rejects MEMBERSHIP category product");
        require(
            queryInt(db, "SELECT COUNT(*) FROM character_cash_storage WHERE product_id='cpn_member'") == 0,
            "0xE700 MEMBERSHIP rejection writes zero storage rows");
        require(
            "AVAILABLE".equals(queryText(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=9010")),
            "0xE700 MEMBERSHIP rejection keeps coupon AVAILABLE");
        require(
            !P12EntitlementTransactions.useDiscountCouponAtomic(stateDao, 7, 9011L, 5107L, "shop_tester"),
            "0xE700 rejects product_type != 1 product");
        require(
            queryInt(db, "SELECT COUNT(*) FROM character_cash_storage WHERE product_id='cpn_type2'") == 0,
            "0xE700 product_type != 1 rejection writes zero storage rows");
        require(
            "AVAILABLE".equals(queryText(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=9011")),
            "0xE700 product_type != 1 rejection keeps coupon AVAILABLE");
        require(
            queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBeforeNonStorage,
            "0xE700 non-storage rejections zero debit");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path workDir = args.length > 0 ? Path.of(args[0]) : Files.createTempDirectory("cashshop-policy-");
    Files.createDirectories(workDir);
    verifyDirectOidRoutingAllSixGroups();
    verifySoloSuite(workDir.resolve("solo.sqlite"));
    verifyVanillaSuite(workDir.resolve("vanilla.sqlite"));
    verifyDirectPurchaseVipGate(workDir.resolve("direct-vip.sqlite"));
    verifyP12SaleWindowDelegation();
    verifyP12NullableGlobalStock(workDir.resolve("p12-null-stock.sqlite"));
    verifyCooldownAndLevelParity(workDir.resolve("cooldown-level.sqlite"));
    verifyDiscountCouponPolicyAndStockGuard(workDir.resolve("coupon-policy-stock.sqlite"));
    System.out.println("PASS cashshop catalog policy, global stock, stack delivery, and strict protocol guards");

    verifyPurchaseLogIdRefundClosure(workDir.resolve("refund-log-id.sqlite"));
    System.out.println("PASS cashshop catalog policy, global stock, stack delivery, refund log-id closure, and strict protocol guards");
  }
}
