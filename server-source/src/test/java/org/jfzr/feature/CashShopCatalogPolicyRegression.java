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
import java.util.LinkedHashMap;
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
          "bp_null_sold", 0L, null, 0, null, null);
      require(bpBuy != null, "P12 purchase succeeds with NULL sold_count and limit_product_count=1");
      require(queryInt(db, "SELECT sold_count FROM cash_product WHERE product_id='entitlement_e58d'") == 1,
          "P12 purchase increments NULL sold_count to 1");

      var customStatus = P12EntitlementTransactions.checkBuyableStatus(
          dao, 7, P12EconomyService.OP_CASHSHOP_BUY_CUSTOM, 0L, null);
      require(customStatus.buyable(), "P12 precheck allows NULL limit_product_count and NULL sold_count");
      var customBuy = P12EntitlementTransactions.purchaseEntitlementAtomic(
          dao, 7, P12EconomyService.OP_CASHSHOP_BUY_CUSTOM, 0L,
          "custom_null_limit", 0L, null, 0, null, null);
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
          "CONSUME", 0, 0, "", "", "", "", 0, 0, 0, true, false);
      P12EntitlementCatalogGuard.consumeGlobalStockInTx(c, offer);
    }
    require(queryInt(db, "SELECT sold_count FROM cash_product WHERE product_id='entitlement_legacy'") == 1,
        "consumeGlobalStockInTx handles NULL sold_count without limit_product_count column");
  }

  private static Map<String, Object> dispatchCashShop(
      P12WaveStateDao stateDao, Session session, int opcode, byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    P12CashShop.handleCashShop(
        stateDao, session.characterId(), session, opcode, new Packet(opcode, body), overrides);
    return overrides;
  }

  private static void verifyCancelRebateAndSplitRefund(Path dbPath) throws Exception {
    try (var context = openContext(dbPath, true)) {
      Database db = context.database();
      FeatureDb fdb = new FeatureDb(db);
      P12WaveStateDao stateDao = new P12WaveStateDao(db);
      try (var c = db.open(); Statement sql = c.createStatement()) {
        insertProduct(
            c, "REFUND_CASH_10K", 91001L, "AVATAR", 1, 10000, 0, 0, 1, 0, 0, "", "", "", "", 0, "");
        sql.execute("UPDATE cash_product SET is_refundable=1 WHERE product_id='REFUND_CASH_10K'");
        insertProduct(
            c, "REFUND_SOLO_1K", 91002L, "AVATAR", 1, 1000, 0, 0, 1, 0, 0, "", "", "", "", 0, "");
        sql.execute("UPDATE cash_product SET is_refundable=1 WHERE product_id='REFUND_SOLO_1K'");
        sql.execute("DROP VIEW IF EXISTS " + org.jfzr.balance.SoloCatalogPolicy.VIEW);
        sql.execute(
            "CREATE VIEW " + org.jfzr.balance.SoloCatalogPolicy.VIEW + " AS"
                + " SELECT *, CASE WHEN product_id='REFUND_SOLO_1K' THEN 1 ELSE 0 END AS solo_offer"
                + " FROM cash_product");
      }
      var channel = new EmbeddedChannel();
      Session session = makeSession(channel);
      try {
        // 1. 刷返利阻断: cash_point=10000 -> purchase -> 0x5706 cancel -> 0x1BAD(action=1) claim
        var buy1 = fdb.soloPurchase(1L, 7L, "REFUND_CASH_10K");
        require(buy1.ok() && buy1.cashAfter() == 0, "scenario 1 purchase succeeds and debits 10000");
        int storage1 = queryInt(db, "SELECT MAX(id) FROM character_cash_storage WHERE character_id=7");
        int log1 = queryInt(db, "SELECT purchase_log_id FROM character_cash_storage WHERE id=" + storage1);
        require(log1 > 0, "scenario 1 storage row linked to purchase_log_id");
        require(
            queryInt(db, "SELECT cash_cost FROM cash_purchase_log WHERE id=" + log1) == 10000
                && queryInt(db, "SELECT bound_cost FROM cash_purchase_log WHERE id=" + log1) == 0,
            "scenario 1 purchase log records cash_cost=10000, bound_cost=0");
        require(
            "PENDING".equals(
                queryText(db, "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id=" + log1)),
            "scenario 1 rebate starts PENDING");

        Map<String, Object> cancel1 =
            dispatchCashShop(
                stateDao,
                session,
                P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
                new PacketWriter().u64(storage1).toByteArray());
        require(((Number) cancel1.get("Result")).intValue() == 0, "scenario 1 0x5706 cancel succeeds");
        require(
            "CANCELLED".equals(
                queryText(db, "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id=" + log1)),
            "scenario 1 rebate atomically marked CANCELLED");
        require(
            queryInt(db, "SELECT cancelled_at > 0 FROM p12_cashshop_point_ledger WHERE purchase_log_id=" + log1) == 1,
            "scenario 1 rebate cancelled_at recorded");
        require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == 10000,
            "scenario 1 cancel restores cash_point=10000");

        Map<String, Object> claim1 =
            dispatchCashShop(
                stateDao,
                session,
                P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST,
                new PacketWriter().u32(1L).toByteArray());
        require(((Number) claim1.get("Result")).intValue() == 1,
            "scenario 1 0x1BAD(action=1) fails after cancel");
        require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == 10000,
            "scenario 1 net cash_point delta is 0");
        var snap1 = P12EntitlementTransactions.loadPointRefundSnapshot(stateDao, 7);
        require(snap1.pointRefunds().isEmpty(), "scenario 1 cancelled rebate excluded from refund list");

        // 2. 先领后退拦截: cash_point=10000 -> purchase -> 0x1BAD(action=1) claim 500 -> 0x5706 cancel rejected
        var buy2 = fdb.soloPurchase(1L, 7L, "REFUND_CASH_10K");
        require(buy2.ok() && buy2.cashAfter() == 0, "scenario 2 purchase succeeds");
        int storage2 = queryInt(db, "SELECT MAX(id) FROM character_cash_storage WHERE character_id=7");
        Map<String, Object> claim2 =
            dispatchCashShop(
                stateDao,
                session,
                P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST,
                new PacketWriter().u32(1L).toByteArray());
        require(((Number) claim2.get("Result")).intValue() == 0, "scenario 2 rebate claim succeeds");
        require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == 500,
            "scenario 2 claimed 500 rebate");

        Map<String, Object> cancel2 =
            dispatchCashShop(
                stateDao,
                session,
                P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
                new PacketWriter().u64(storage2).toByteArray());
        require(((Number) cancel2.get("Result")).intValue() == 1,
            "scenario 2 0x5706 cancel rejected after rebate claimed");
        require(
            "STORED".equals(queryText(db, "SELECT status FROM character_cash_storage WHERE id=" + storage2)),
            "scenario 2 storage remains STORED");
        require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == 500,
            "scenario 2 cash_point remains 500");

        // 3. 绑定点券零洗白: (cash=200, bound=800) -> purchase 1000 -> 0x5706 cancel -> (200, 800)
        try (var c = db.open(); Statement sql = c.createStatement()) {
          sql.execute("UPDATE account SET cash_point=200, bound_cash_point=800 WHERE id=1");
        }
        var buy3 = fdb.soloPurchase(1L, 7L, "REFUND_SOLO_1K");
        require(buy3.ok() && buy3.cashAfter() == 0, "scenario 3 mixed purchase succeeds");
        require(queryInt(db, "SELECT bound_cash_point FROM account WHERE id=1") == 0,
            "scenario 3 mixed purchase debits bound_cash_point=800");
        int storage3 = queryInt(db, "SELECT MAX(id) FROM character_cash_storage WHERE character_id=7");
        int log3 = queryInt(db, "SELECT purchase_log_id FROM character_cash_storage WHERE id=" + storage3);
        require(
            queryInt(db, "SELECT cash_cost FROM cash_purchase_log WHERE id=" + log3) == 200
                && queryInt(db, "SELECT bound_cost FROM cash_purchase_log WHERE id=" + log3) == 800,
            "scenario 3 purchase log records cash_cost=200, bound_cost=800");

        Map<String, Object> cancel3 =
            dispatchCashShop(
                stateDao,
                session,
                P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
                new PacketWriter().u64(storage3).toByteArray());
        require(((Number) cancel3.get("Result")).intValue() == 0, "scenario 3 mixed cancel succeeds");
        require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == 200,
            "scenario 3 cash_point restored to 200 without laundering");
        require(queryInt(db, "SELECT bound_cash_point FROM account WHERE id=1") == 800,
            "scenario 3 bound_cash_point restored to 800");
        require(
            "CANCELLED".equals(
                queryText(db, "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id=" + log3)),
            "scenario 3 mixed purchase rebate marked CANCELLED");
        require(
            queryInt(
                    db,
                    "SELECT COUNT(*) FROM economy_cash_double_entry_journal"
                        + " WHERE reason_opcode=22278 AND asset_type='BOUND_CASH'")
                == 2,
            "scenario 3 double-entry journal recorded BOUND_CASH refund pair");

        // 4. 纯绑定点券撤单: (cash=0, bound=1000) -> purchase 1000 -> 0x5706 cancel -> (0, 1000), 0 rebates
        try (var c = db.open(); Statement sql = c.createStatement()) {
          sql.execute("UPDATE account SET cash_point=0, bound_cash_point=1000 WHERE id=1");
        }
        var buy4 = fdb.soloPurchase(1L, 7L, "REFUND_SOLO_1K");
        require(buy4.ok() && buy4.cashAfter() == 0, "scenario 4 pure bound purchase succeeds");
        int storage4 = queryInt(db, "SELECT MAX(id) FROM character_cash_storage WHERE character_id=7");
        int log4 = queryInt(db, "SELECT purchase_log_id FROM character_cash_storage WHERE id=" + storage4);
        require(
            queryInt(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE purchase_log_id=" + log4) == 0,
            "scenario 4 pure bound purchase creates no rebate");

        Map<String, Object> cancel4 =
            dispatchCashShop(
                stateDao,
                session,
                P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
                new PacketWriter().u64(storage4).toByteArray());
        require(((Number) cancel4.get("Result")).intValue() == 0, "scenario 4 pure bound cancel succeeds");
        require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == 0,
            "scenario 4 cash_point remains 0");
        require(queryInt(db, "SELECT bound_cash_point FROM account WHERE id=1") == 1000,
            "scenario 4 bound_cash_point restored to 1000");

        // 5. Fail-closed on legacy unlinked storage row and mismatched split
        try (var c = db.open(); Statement sql = c.createStatement()) {
          sql.execute(
              "INSERT INTO character_cash_storage(id,character_id,item_row_id,item_id,product_id,"
                  + "status,tab,slot_index,stack_count,purchase_log_id)"
                  + " VALUES(9901,7,101,'ITEM_TEST','REFUND_SOLO_1K','STORED','PURCHASE',90,1,0)");
          sql.execute(
              "INSERT INTO cash_purchase_log(id,account_id,character_id,product_id,price_point,"
                  + "cash_cost,bound_cost,cash_point_after,result)"
                  + " VALUES(9902,1,7,'REFUND_SOLO_1K',1000,100,100,0,'OK')");
          sql.execute(
              "INSERT INTO character_cash_storage(id,character_id,item_row_id,item_id,product_id,"
                  + "status,tab,slot_index,stack_count,purchase_log_id)"
                  + " VALUES(9902,7,101,'ITEM_TEST','REFUND_SOLO_1K','STORED','PURCHASE',91,1,9902)");
        }
        Map<String, Object> rejectUnlinked =
            dispatchCashShop(
                stateDao,
                session,
                P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
                new PacketWriter().u64(9901L).toByteArray());
        require(((Number) rejectUnlinked.get("Result")).intValue() == 1,
            "fail-closed rejects unlinked storage row");
        Map<String, Object> rejectMismatch =
            dispatchCashShop(
                stateDao,
                session,
                P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
                new PacketWriter().u64(9902L).toByteArray());
        require(((Number) rejectMismatch.get("Result")).intValue() == 1,
            "fail-closed rejects mismatched cash_cost + bound_cost != price_point");
        require(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == 0
                && queryInt(db, "SELECT bound_cash_point FROM account WHERE id=1") == 1000,
            "fail-closed rejections leave balances unchanged");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path workDir = args.length > 0 ? Path.of(args[0]) : Files.createTempDirectory("cashshop-policy-");
    Files.createDirectories(workDir);
    verifySoloSuite(workDir.resolve("solo.sqlite"));
    verifyVanillaSuite(workDir.resolve("vanilla.sqlite"));
    verifyDirectPurchaseVipGate(workDir.resolve("direct-vip.sqlite"));
    verifyP12SaleWindowDelegation();
    verifyP12NullableGlobalStock(workDir.resolve("p12-null-stock.sqlite"));
    verifyCancelRebateAndSplitRefund(workDir.resolve("cancel-rebate-split.sqlite"));
    System.out.println("PASS cashshop catalog policy, global stock, stack delivery, and strict protocol guards");
  }
}
