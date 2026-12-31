// 【模块职责】回归验证入侵刷新跨日预检归零与角色槽账号级配额聚合。
// 【上游入口与下游输出】在隔离临时 SQLite 上分发 0x0353/0x279C/0x2184/0xE2C7 并核对预检、实买与扣费一致。
// 【线程模型与不变量】单测独占临时库，验证跨日归零、同日拦截、跨角色累计回包、存量超限非负余量与永久配额不归零。
// 【安全修改指南】编译 server.jar 后以 java -ea org.jfzr.feature.P12CashShopPrecheckAndSlotScopeRegression 执行。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class P12CashShopPrecheckAndSlotScopeRegression {
  private static final long OID_INTRUSION_FREE = 104100801L;
  private static final long OID_PLAYER_SLOT = 104100301L;
  private static final long PLAYER_SLOT_PRICE = 1500L;
  private static int assertions;

  private P12CashShopPrecheckAndSlotScopeRegression() {}

  private record ConstraintEntry(
      long oidProduct, int reasonCode, int remainQuantity, long remainDays, boolean buyable) {}

  private record ConstraintReply(int result, List<ConstraintEntry> entries) {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-precheck-slot-scope-");
    Path dbPath = tempDir.resolve("cashshop_scope.db");
    Database db = new Database(dbPath.toString());
    try {
      seedSchemaAndCatalog(db);
      verifyIntrusionSameDayAndCrossDayPrecheck(db);
      verifyPlayerSlotCapAcrossCharacters(db);
      verifyPlayerSlotCrossCharacterAccumulation(db);
      verifyLegacyOverCapAndPermanentQuota(db);
      System.out.println(
          "{\"p12CashShopPrecheckAndSlotScopeAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  private static void verifyIntrusionSameDayAndCrossDayPrecheck(Database db) throws Exception {
    Session rich = makeSession(201, 1L, "RichAcct");
    for (int round = 1; round <= 10; round++) {
      Map<String, Object> reply =
          dispatch(db, rich, P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0]);
      check(((Number) reply.get("Result")).intValue() == 0, "0x2184 round #" + round + " succeeds");
    }
    long cashAtCap = queryLong(db, "SELECT cash_point FROM account WHERE id = 1");
    Map<String, Object> sameDayBuyable = checkBuyable(db, rich, OID_INTRUSION_FREE);
    check(
        ((Number) sameDayBuyable.get("Result")).intValue() == 1,
        "同日用满10次后 0x0353(104100801) 拒绝购买");
    ConstraintEntry sameDayConstraint = checkSingleConstraint(db, rich, OID_INTRUSION_FREE);
    check(!sameDayConstraint.buyable(), "同日用满10次后 0x279C 返回 buyable=false");
    check(
        sameDayConstraint.reasonCode() == P12EntitlementTransactions.CONSTRAINT_LIMIT_REACHED,
        "同日用满10次后 0x279C 返回 CONSTRAINT_LIMIT_REACHED");
    check(sameDayConstraint.remainQuantity() == 0, "同日用满10次后 0x279C 余量为 0");
    Map<String, Object> eleventh =
        dispatch(db, rich, P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0]);
    check(((Number) eleventh.get("Result")).intValue() == 1, "同日第11次 0x2184 实买被拒");
    check(
        queryLong(db, "SELECT cash_point FROM account WHERE id = 1") == cashAtCap,
        "同日第11次被拒扣费为 0");

    long expiredAt = System.currentTimeMillis() - 60_000L;
    exec(
        db,
        "UPDATE p12_cashshop_quota SET expires_at = "
            + expiredAt
            + " WHERE character_id = 201 AND quota_key = 'intrusion_shop_renew'");
    Map<String, Object> nextDayBuyable = checkBuyable(db, rich, OID_INTRUSION_FREE);
    check(
        ((Number) nextDayBuyable.get("Result")).intValue() == 0,
        "跨日后 0x0353(104100801) 返回可买 Result=0");
    ConstraintEntry nextDayConstraint = checkSingleConstraint(db, rich, OID_INTRUSION_FREE);
    check(nextDayConstraint.buyable(), "跨日后 0x279C 返回 buyable=true");
    check(
        nextDayConstraint.reasonCode() == P12EntitlementTransactions.CONSTRAINT_OK,
        "跨日后 0x279C 返回 CONSTRAINT_OK");
    check(nextDayConstraint.remainQuantity() == 10, "跨日后 0x279C 返回余量 10");
    Map<String, Object> nextDayRenew =
        dispatch(db, rich, P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0]);
    check(((Number) nextDayRenew.get("Result")).intValue() == 0, "跨日后 0x2184 实买放行");
    check(
        ((Number) nextDayRenew.get("RenewalCount")).intValue() == 1,
        "跨日后首次 0x2184 计数归零为 1");
    check(
        queryLong(db, "SELECT cash_point FROM account WHERE id = 1") == cashAtCap,
        "跨日后首次免费 0x2184 扣费为 0");
  }

  private static void verifyPlayerSlotCapAcrossCharacters(Database db) throws Exception {
    Session charA = makeSession(301, 2L, "SlotCapAcct");
    Session charB = makeSession(302, 2L, "SlotCapAcct");
    for (int i = 1; i <= 8; i++) {
      Map<String, Object> buyReply =
          dispatch(db, charA, P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT, new byte[0]);
      check(((Number) buyReply.get("Result")).intValue() == 0, "角色A第" + i + "次扩槽成功");
      check(
          ((Number) buyReply.get("PremiumPlayerSlot")).longValue() == i,
          "角色A第" + i + "次回包 PremiumPlayerSlot=" + i);
    }
    long cashAfterCap = queryLong(db, "SELECT cash_point FROM account WHERE id = 2");
    Map<String, Object> charBBuyable = checkBuyable(db, charB, OID_PLAYER_SLOT);
    check(
        ((Number) charBBuyable.get("Result")).intValue() == 1,
        "角色A买满8次后角色B 0x0353 返回上限拒买");
    ConstraintEntry charBConstraint = checkSingleConstraint(db, charB, OID_PLAYER_SLOT);
    check(!charBConstraint.buyable(), "角色A买满8次后角色B 0x279C 返回 buyable=false");
    check(
        charBConstraint.reasonCode() == P12EntitlementTransactions.CONSTRAINT_LIMIT_REACHED,
        "角色A买满8次后角色B 0x279C 返回 CONSTRAINT_LIMIT_REACHED");
    check(charBConstraint.remainQuantity() == 0, "角色A买满8次后角色B 0x279C 余量为 0");
    Map<String, Object> charBReply =
        dispatch(db, charB, P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT, new byte[0]);
    check(((Number) charBReply.get("Result")).intValue() == 1, "角色A买满8次后角色B 0xE2C7 被拒");
    check(
        queryLong(db, "SELECT cash_point FROM account WHERE id = 2") == cashAfterCap,
        "角色B被拒后账号点券扣费为 0");
  }

  private static void verifyPlayerSlotCrossCharacterAccumulation(Database db) throws Exception {
    Session charC = makeSession(401, 3L, "SlotShareAcct");
    Session charD = makeSession(402, 3L, "SlotShareAcct");
    for (int i = 1; i <= 3; i++) {
      Map<String, Object> buyReply =
          dispatch(db, charC, P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT, new byte[0]);
      check(((Number) buyReply.get("Result")).intValue() == 0, "角色C第" + i + "次扩槽成功");
      check(
          ((Number) buyReply.get("PremiumPlayerSlot")).longValue() == i,
          "角色C第" + i + "次回包 PremiumPlayerSlot=" + i);
    }
    ConstraintEntry charDBefore = checkSingleConstraint(db, charD, OID_PLAYER_SLOT);
    check(charDBefore.buyable(), "角色C买3次后角色D 0x279C 返回可买");
    check(charDBefore.remainQuantity() == 5, "角色C买3次后角色D 0x279C 余量为 5");

    for (int i = 4; i <= 8; i++) {
      Map<String, Object> buyReply =
          dispatch(db, charD, P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT, new byte[0]);
      check(((Number) buyReply.get("Result")).intValue() == 0, "角色D扩槽至账号第" + i + "次成功");
      check(
          ((Number) buyReply.get("PremiumPlayerSlot")).longValue() == i,
          "角色D购买回包 PremiumPlayerSlot 累计为 " + i);
    }
    long cashAtEight = queryLong(db, "SELECT cash_point FROM account WHERE id = 3");
    Map<String, Object> ninthByD =
        dispatch(db, charD, P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT, new byte[0]);
    check(((Number) ninthByD.get("Result")).intValue() == 1, "累计8次后角色D第9次扩槽被拒");
    Map<String, Object> ninthByC =
        dispatch(db, charC, P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT, new byte[0]);
    check(((Number) ninthByC.get("Result")).intValue() == 1, "累计8次后角色C第9次扩槽被拒");
    check(
        queryLong(db, "SELECT cash_point FROM account WHERE id = 3") == cashAtEight,
        "第9次扩槽被拒后扣费为 0");
  }

  private static void verifyLegacyOverCapAndPermanentQuota(Database db) throws Exception {
    Session charE = makeSession(501, 4L, "LegacyOverCapAcct");
    Session charF = makeSession(502, 4L, "LegacyOverCapAcct");
    long now = System.currentTimeMillis();
    exec(
        db,
        "INSERT INTO p12_cashshop_quota(character_id, quota_key, used_count, max_count,"
            + " last_purchased_at, expires_at, updated_at) VALUES"
            + "(501, 'premium_player_slot', 6, 8, "
            + now
            + ", 0, "
            + now
            + "),"
            + "(502, 'premium_player_slot', 5, 8, "
            + now
            + ", 0, "
            + now
            + ")");
    long cashBefore = queryLong(db, "SELECT cash_point FROM account WHERE id = 4");
    ConstraintEntry overCap = checkSingleConstraint(db, charF, OID_PLAYER_SLOT);
    check(!overCap.buyable(), "存量超买账号 0x279C 返回 buyable=false");
    check(
        overCap.reasonCode() == P12EntitlementTransactions.CONSTRAINT_LIMIT_REACHED,
        "存量超买账号 0x279C 返回 CONSTRAINT_LIMIT_REACHED");
    check(overCap.remainQuantity() == 0, "存量超买账号 0x279C 余量为 0 而非负数");
    Map<String, Object> blocked =
        dispatch(db, charE, P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT, new byte[0]);
    check(((Number) blocked.get("Result")).intValue() == 1, "存量超买账号 0xE2C7 禁止继续购买");
    check(
        queryLong(db, "SELECT cash_point FROM account WHERE id = 4") == cashBefore,
        "存量超买账号被拒扣费为 0");
    check(
        queryLong(
                db,
                "SELECT used_count FROM p12_cashshop_quota"
                    + " WHERE character_id = 501 AND quota_key = 'premium_player_slot'")
            == 6L,
        "永久配额 expires_at=0 的历史记录保持可读且不被误清零");
  }

  private static void seedSchemaAndCatalog(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
            + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,"
            + " vip_step INTEGER NOT NULL DEFAULT 0, membership_expire TEXT DEFAULT '')");
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
            + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 60,"
            + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
            + " delete_at TEXT, updated_at TEXT)");
    exec(
        db,
        "CREATE TABLE cash_product(product_id TEXT PRIMARY KEY, oid_product INTEGER,"
            + " category TEXT DEFAULT '', price_point INTEGER, discount_price INTEGER DEFAULT 0,"
            + " on_shelf INTEGER, is_cash_usable INTEGER, is_gold_usable INTEGER DEFAULT 0,"
            + " usable_class INTEGER DEFAULT 0, is_buyable_vip INTEGER DEFAULT 0,"
            + " sale_period_start TEXT DEFAULT '', sale_period_end TEXT DEFAULT '',"
            + " limit_week TEXT DEFAULT '', limit_time TEXT DEFAULT '',"
            + " purchase_limit INTEGER DEFAULT 0, account_max_quantity INTEGER DEFAULT 0,"
            + " sold_count INTEGER DEFAULT 0, limit_product_count INTEGER DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
            + " price_point INTEGER, cash_point_after INTEGER, result TEXT)");
    exec(
        db,
        "CREATE TABLE direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
            + " product_id TEXT NOT NULL, product_name TEXT NOT NULL,"
            + " usable_class INTEGER NOT NULL DEFAULT 0, price INTEGER NOT NULL,"
            + " discount_price INTEGER NOT NULL, is_cash_usable INTEGER NOT NULL DEFAULT 1,"
            + " account_max_quantity INTEGER NOT NULL DEFAULT 0,"
            + " purchase_interval INTEGER NOT NULL DEFAULT 0,"
            + " limit_week TEXT NOT NULL DEFAULT '', limit_time TEXT NOT NULL DEFAULT '',"
            + " is_buyable_vip INTEGER NOT NULL DEFAULT 0, enabled INTEGER NOT NULL DEFAULT 1)");
    seedAccountsAndCharacters(db);
    seedProducts(db);
  }

  private static void seedAccountsAndCharacters(Database db) throws Exception {
    exec(
        db,
        "INSERT INTO account VALUES"
            + "(1,'RichAcct',50000,0),"
            + "(2,'SlotCapAcct',50000,0),"
            + "(3,'SlotShareAcct',50000,0),"
            + "(4,'LegacyOverCapAcct',50000,0)");
    exec(
        db,
        "INSERT INTO game_character VALUES"
            + "(201,1,'RichOne',1,60,5000,0,NULL,'now'),"
            + "(301,2,'SlotCharA',1,60,5000,0,NULL,'now'),"
            + "(302,2,'SlotCharB',1,60,5000,0,NULL,'now'),"
            + "(401,3,'SlotCharC',1,60,5000,0,NULL,'now'),"
            + "(402,3,'SlotCharD',1,60,5000,0,NULL,'now'),"
            + "(501,4,'LegacyCharE',1,60,5000,0,NULL,'now'),"
            + "(502,4,'LegacyCharF',1,60,5000,0,NULL,'now')");
  }

  private static void seedProducts(Database db) throws Exception {
    int[] tierPrices = {0, 100, 200, 200, 300, 300, 400, 400, 500, 500};
    for (int i = 0; i < tierPrices.length; i++) {
      long oid = OID_INTRUSION_FREE + i;
      int price = tierPrices[i];
      exec(
          db,
          "INSERT INTO direct_purchase_product(oid_product, product_id, product_name, price,"
              + " discount_price, is_cash_usable, enabled) VALUES("
              + oid
              + ", '#direct#', '刷新列表（第"
              + (i + 1)
              + "次）', "
              + price
              + ", "
              + price
              + ", 1, 1)");
    }
    exec(
        db,
        "INSERT INTO direct_purchase_product(oid_product, product_id, product_name, price,"
            + " discount_price, is_cash_usable, enabled) VALUES("
            + OID_PLAYER_SLOT
            + ", '#direct#', '角色栏扩展券', "
            + PLAYER_SLOT_PRICE
            + ", "
            + PLAYER_SLOT_PRICE
            + ", 1, 1)");
    for (int i = 1; i <= 10; i++) {
      exec(
          db,
          "INSERT INTO cash_product(product_id, oid_product, category, price_point,"
              + " on_shelf, is_cash_usable) VALUES('intrusion_item_"
              + i
              + "', "
              + (200000 + i)
              + ", 'GENERAL', "
              + (100 * i)
              + ", 1, 1)");
    }
  }

  private static Map<String, Object> checkBuyable(Database db, Session actor, long oidProduct) {
    byte[] body = new PacketWriter().u32((int) oidProduct).toByteArray();
    return dispatch(db, actor, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, body);
  }

  private static ConstraintEntry checkSingleConstraint(
      Database db, Session actor, long oidProduct) {
    PacketWriter writer =
        new PacketWriter().u16(48233).u16(P12BinaryWireCodec.ARRAY_TYPE_TAG).u32(1).u32(oidProduct);
    Packet reply =
        dispatchRaw(
            db, actor, P12EconomyService.OP_CASHSHOP_CHECK_CONSTRAINT, writer.toByteArray());
    ConstraintReply decoded = decodeConstraintReply(reply);
    check(decoded.result() == 0, "0x279C 返回 Result=0");
    check(decoded.entries().size() == 1, "0x279C 返回单条结果");
    return decoded.entries().get(0);
  }

  private static ConstraintReply decodeConstraintReply(Packet packet) {
    check(packet != null && packet.opcode() == 0x9F6B, "0x279C 应答操作码为 0x9F6B");
    PacketReader reader = new PacketReader(packet.body());
    int result = (int) reader.u32();
    int tag16 = reader.u16();
    int type16 = reader.u16();
    check(tag16 == 48233 && type16 == P12BinaryWireCodec.ARRAY_TYPE_TAG, "0x9F6B 数组头匹配");
    int count = (int) reader.u32();
    List<ConstraintEntry> entries = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      int itemTag = reader.u16();
      int elemType = reader.u16();
      check(itemTag == P12BinaryWireCodec.itemTag16(i), "0x9F6B 元素索引标签匹配");
      check(elemType == P12EconomyService.CASHSHOP_CONSTRAINT_ENTRY_TYPE16, "0x9F6B 元素类型匹配");
      long oid = reader.u32();
      int reason = (int) reader.u32();
      int remainQty = (int) reader.u32();
      long remainDays = reader.u32();
      boolean buyable = reader.u8() != 0;
      entries.add(new ConstraintEntry(oid, reason, remainQty, remainDays, buyable));
    }
    check(reader.remaining() == 0, "0x9F6B 无多余尾字节");
    return new ConstraintReply(result, entries);
  }

  private static Session makeSession(int charId, long accountId, String accountLogin) {
    Session session = new Session("p12-scope-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.playerSerial(charId * 10);
    session.account(accountLogin);
    return session;
  }

  private static Map<String, Object> dispatch(
      Database db, Session actor, int opcode, byte[] body) {
    Packet reply = dispatchRaw(db, actor, opcode, body);
    if (reply == null) {
      return Map.of();
    }
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), reply.body());
  }

  private static Packet dispatchRaw(Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    return sink.isEmpty() ? null : sink.get(0);
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("P12CashShopPrecheckAndSlotScopeRegression failed: " + label);
    }
  }
}
