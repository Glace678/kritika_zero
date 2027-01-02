// 【模块职责】在独立 SQLite 上双路径对照验证非单机与会员直购越级买穿漏洞及 L078_FeatureLedgerLevelGuard 封堵效果。
// 【上游入口与下游输出】独立临时库运行，不触碰正式存档；验证 0xC30D 非单机商品与 0x16C3 会员商品的等级及角色冷却防线。
// 【线程模型与不变量】存量路径必现 1 级买穿；胶囊路径 100% 拒绝 1 级与超上限角色且零扣点券、放行 65 级与无限制商品并拦截冷却期重购。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 python3 server-source/build.py，再以 javac/java -ea 执行本回归。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeatureService;
import org.jfzr.redteam.guards.L078_FeatureLedgerLevelGuard;

public final class L078_FeatureLedgerLevelBypassTest {
  private static final ZoneId SERVER_ZONE = ZoneId.of("Asia/Shanghai");
  private static final DateTimeFormatter TS_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  private static final long ACCT_LV1 = 1001L;
  private static final long CHAR_LV1 = 2001L;
  private static final long ACCT_LV65 = 1002L;
  private static final long CHAR_LV65 = 2002L;
  private static final long ACCT_LV75 = 1003L;
  private static final long CHAR_LV75 = 2003L;
  private static final int INITIAL_CASH = 10_000;

  private static final String PID_HIGH_ITEM = "HIGH_LVL_ITEM";
  private static final String PID_HIGH_VIP = "HIGH_LVL_VIP";
  private static final String PID_COOLDOWN_ITEM = "COOLDOWN_ITEM";
  private static final String PID_COOLDOWN_CHAR_ONLY = "COOLDOWN_CHAR_ONLY";
  private static final String PID_UNRESTRICTED = "UNRESTRICTED_ITEM";

  private L078_FeatureLedgerLevelBypassTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l078-level-bypass-");
    verifyBaselineBypass(workDir.resolve("baseline.db"));
    verifyGuardedLevelAndUnrestricted(workDir.resolve("guarded_level.db"));
    verifyGuardedCharacterCooldown(workDir.resolve("guarded_cooldown.db"));
    System.out.println(
        "PASS L078_FeatureLedgerLevelBypassTest"
            + " (baseline_bypass=reproduced, lv1_blocked=100%, lv65_allowed=ok, cooldown_enforced=ok)");
  }

  /** 对照 1：验证存量 FeatureLedger.purchase 确实允许 1 级角色买穿 min_level=60 的普通商品与会员商品。 */
  private static void verifyBaselineBypass(Path dbPath) throws Exception {
    try (Database db = openVanillaDb(dbPath)) {
      FeatureService service = new FeatureService(new FeatureDb(db));

      FeatureService.Result itemRes = service.purchase(ACCT_LV1, CHAR_LV1, PID_HIGH_ITEM);
      require(
          itemRes.ok() && "OK".equals(itemRes.code()),
          "存量 0xC30D 非单机路径应复现 1 级买穿 HIGH_LVL_ITEM，实际: " + itemRes);

      FeatureService.Result vipRes = service.purchase(ACCT_LV1, CHAR_LV1, PID_HIGH_VIP);
      require(
          vipRes.ok() && "OK".equals(vipRes.code()),
          "存量 0x16C3 会员路径应复现 1 级买穿 HIGH_LVL_VIP，实际: " + vipRes);

      int cashAfter = queryInt(db, "SELECT cash_point FROM account WHERE id = ?", ACCT_LV1);
      require(
          cashAfter == INITIAL_CASH - 100 - 200,
          "存量复现扣款应为 300，实际余额: " + cashAfter);
      System.out.println(
          "[BASELINE] 1级越级复现 CONFIRMED: HIGH_LVL_ITEM=OK, HIGH_LVL_VIP=OK, cashAfter="
              + cashAfter);
    }
  }

  /** 对照 2：验证防线胶囊 100% 拒绝 1 级与超上限角色（零扣点券）、正常放行 65 级与无限制商品。 */
  private static void verifyGuardedLevelAndUnrestricted(Path dbPath) throws Exception {
    try (Database db = openVanillaDb(dbPath)) {
      FeatureService service = new FeatureService(new FeatureDb(db));
      assertLevelRejections(db, service);
      assertLevelAllowances(db, service);
    }
  }

  private static void assertLevelRejections(Database db, FeatureService service) throws Exception {
    FeatureService.Result lv1Item =
        L078_FeatureLedgerLevelGuard.guardedPurchase(service, ACCT_LV1, CHAR_LV1, PID_HIGH_ITEM);
    require(
        !lv1Item.ok() && "UNAVAILABLE".equals(lv1Item.code()),
        "胶囊应拒绝 1 级购买 HIGH_LVL_ITEM，实际: " + lv1Item);

    FeatureService.Result lv1Vip =
        L078_FeatureLedgerLevelGuard.guardedPurchase(service, ACCT_LV1, CHAR_LV1, PID_HIGH_VIP);
    require(
        !lv1Vip.ok() && "UNAVAILABLE".equals(lv1Vip.code()),
        "胶囊应拒绝 1 级购买 HIGH_LVL_VIP，实际: " + lv1Vip);

    FeatureService.Result zeroRoleVip =
        L078_FeatureLedgerLevelGuard.guardedPurchase(service, ACCT_LV1, 0L, PID_HIGH_VIP);
    require(
        !zeroRoleVip.ok() && "UNAVAILABLE".equals(zeroRoleVip.code()),
        "胶囊应拒绝 role=0 绕过购买限级会员 HIGH_LVL_VIP，实际: " + zeroRoleVip);

    require(
        queryInt(db, "SELECT cash_point FROM account WHERE id = ?", ACCT_LV1) == INITIAL_CASH,
        "1 级被拒后点券必须零扣除");
    require(
        queryInt(db, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id = ?", CHAR_LV1)
            == 0,
        "1 级被拒后保存箱不得发货");
    require(
        queryText(db, "SELECT membership_expire FROM account_vip WHERE account_id = ?", ACCT_LV1)
            == null,
        "1 级被拒后会员到期时间不得变更");

    FeatureService.Result lv75Item =
        L078_FeatureLedgerLevelGuard.guardedPurchase(service, ACCT_LV75, CHAR_LV75, PID_HIGH_ITEM);
    require(
        !lv75Item.ok() && "UNAVAILABLE".equals(lv75Item.code()),
        "胶囊应拒绝 75 级超 max_level=70 购买 HIGH_LVL_ITEM，实际: " + lv75Item);
    require(
        queryInt(db, "SELECT cash_point FROM account WHERE id = ?", ACCT_LV75) == INITIAL_CASH,
        "75 级被拒后点券必须零扣除");
  }

  private static void assertLevelAllowances(Database db, FeatureService service) throws Exception {
    FeatureService.Result lv65Item =
        L078_FeatureLedgerLevelGuard.guardedPurchase(service, ACCT_LV65, CHAR_LV65, PID_HIGH_ITEM);
    require(
        lv65Item.ok() && "OK".equals(lv65Item.code()),
        "胶囊应放行 65 级购买 HIGH_LVL_ITEM，实际: " + lv65Item);

    FeatureService.Result lv65Vip =
        L078_FeatureLedgerLevelGuard.guardedPurchase(service, ACCT_LV65, CHAR_LV65, PID_HIGH_VIP);
    require(
        lv65Vip.ok() && "OK".equals(lv65Vip.code()),
        "胶囊应放行 65 级购买 HIGH_LVL_VIP，实际: " + lv65Vip);

    int lv65Cash = queryInt(db, "SELECT cash_point FROM account WHERE id = ?", ACCT_LV65);
    require(lv65Cash == INITIAL_CASH - 100 - 200, "65 级正常购买后余额应为 9700，实际: " + lv65Cash);

    FeatureService.Result lv1Unrestricted =
        L078_FeatureLedgerLevelGuard.guardedPurchase(
            service, ACCT_LV1, CHAR_LV1, PID_UNRESTRICTED);
    require(
        lv1Unrestricted.ok() && "OK".equals(lv1Unrestricted.code()),
        "无等级限制商品（min_level=0, max_level=0）应对 1 级保持放行，实际: " + lv1Unrestricted);

    System.out.println(
        "[GUARDED-LEVEL] PASS: lv1_rejected=2/2(cash=10000), lv75_rejected=1/1,"
            + " lv65_allowed=2/2(cash=" + lv65Cash + "), unrestricted_lv1=OK");
  }

  /** 对照 3：验证按真实 characterId 的购买冷却拦截、冷却到期放行及不与 characterId=0 串扰。 */
  private static void verifyGuardedCharacterCooldown(Path dbPath) throws Exception {
    try (Database db = openVanillaDb(dbPath)) {
      FeatureDb featureDb = new FeatureDb(db);
      FeatureService service = new FeatureService(featureDb);
      LocalDateTime now = LocalDateTime.now(SERVER_ZONE);

      FeatureService.Result first =
          L078_FeatureLedgerLevelGuard.guardedPurchase(
              service, ACCT_LV65, CHAR_LV65, PID_COOLDOWN_ITEM, now);
      require(first.ok() && "OK".equals(first.code()), "65 级首次购买冷却商品应成功，实际: " + first);

      int cashAfterFirst = queryInt(db, "SELECT cash_point FROM account WHERE id = ?", ACCT_LV65);
      require(
          cashAfterFirst == INITIAL_CASH - 150,
          "首次购买冷却商品后余额应为 9850，实际: " + cashAfterFirst);

      FeatureService.Result secondInCooldown =
          L078_FeatureLedgerLevelGuard.guardedPurchase(
              service, ACCT_LV65, CHAR_LV65, PID_COOLDOWN_ITEM, now);
      require(
          !secondInCooldown.ok() && "UNAVAILABLE".equals(secondInCooldown.code()),
          "冷却期内二次购买必须被拦截，实际: " + secondInCooldown);
      require(
          queryInt(db, "SELECT cash_point FROM account WHERE id = ?", ACCT_LV65) == cashAfterFirst,
          "冷却期拦截不得扣除点券");

      try (Connection conn = db.open()) {
        FeatureService.Result afterCooldown =
            L078_FeatureLedgerLevelGuard.validatePurchaseInTx(
                conn,
                featureDb,
                ACCT_LV65,
                CHAR_LV65,
                PID_COOLDOWN_ITEM,
                cashAfterFirst,
                now.plusDays(8));
        require(afterCooldown == null, "冷却期满（+8天）后应恢复放行，实际: " + afterCooldown);

        // 注入一条仅按 character_id=CHAR_LV65 匹配（不同 account_id）的近期日志，验证真实 characterId 生效
        insertPurchaseLog(conn, 9999L, CHAR_LV65, PID_COOLDOWN_CHAR_ONLY, now.format(TS_FMT));
        FeatureService.Result charScopedBlocked =
            L078_FeatureLedgerLevelGuard.validatePurchaseInTx(
                conn,
                featureDb,
                ACCT_LV65,
                CHAR_LV65,
                PID_COOLDOWN_CHAR_ONLY,
                cashAfterFirst,
                now);
        require(
            charScopedBlocked != null && "UNAVAILABLE".equals(charScopedBlocked.code()),
            "真实 characterId 应命中角色维度冷却记录，实际: " + charScopedBlocked);

        // 注入一条其他账号 character_id=0 的日志，验证不会像旧 5 参 characterId=0L 那样误伤真实角色
        insertPurchaseLog(conn, 8888L, 0L, PID_UNRESTRICTED, now.format(TS_FMT));
        FeatureService.Result noFalsePositive =
            L078_FeatureLedgerLevelGuard.validatePurchaseInTx(
                conn,
                featureDb,
                ACCT_LV65,
                CHAR_LV65,
                PID_UNRESTRICTED,
                cashAfterFirst,
                now);
        require(noFalsePositive == null, "其他账号 character_id=0 记录不应误伤真实角色，实际: " + noFalsePositive);
      }

      System.out.println(
          "[GUARDED-COOLDOWN] PASS: first=OK, in_cooldown=BLOCKED(cash="
              + cashAfterFirst
              + "), after_8d=ALLOWED, char_id_scoped=BLOCKED");
    }
  }

  private static Database openVanillaDb(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      createCashShopTables(conn, st);
      seedActors(st);
      seedProduct(conn, PID_HIGH_ITEM, 7801L, "CONSUME", 101L, "ITEM_HIGH_60", 100, 60, 70, 0, "");
      seedProduct(conn, PID_HIGH_VIP, 7802L, "MEMBERSHIP", 102L, "VIP_HIGH_60", 200, 60, 70, 0, "30");
      seedProduct(conn, PID_COOLDOWN_ITEM, 7803L, "CONSUME", 103L, "ITEM_CD_7D", 150, 60, 70, 7, "");
      seedProduct(
          conn, PID_COOLDOWN_CHAR_ONLY, 7804L, "CONSUME", 104L, "ITEM_CD_CHAR", 150, 60, 70, 7, "");
      seedProduct(conn, PID_UNRESTRICTED, 7805L, "CONSUME", 105L, "ITEM_ALL_LVL", 50, 0, 0, 0, "");
    }
    return db;
  }

  private static void createCashShopTables(Connection conn, Statement st) throws Exception {
    addColumnIfMissing(conn, st, "account", "bound_cash_point", "INTEGER NOT NULL DEFAULT 0");
    st.executeUpdate(
        "CREATE TABLE IF NOT EXISTS cash_product("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, product_id TEXT NOT NULL UNIQUE,"
            + " item_row_id INTEGER NOT NULL, item_id TEXT, category TEXT NOT NULL DEFAULT 'CONSUME',"
            + " sub_category TEXT NOT NULL DEFAULT '', price_point INTEGER NOT NULL DEFAULT 1,"
            + " discount_price INTEGER NOT NULL DEFAULT 0, on_shelf INTEGER NOT NULL DEFAULT 1,"
            + " purchase_limit INTEGER NOT NULL DEFAULT 0, oid_product INTEGER NOT NULL DEFAULT 0,"
            + " product_name TEXT DEFAULT '', item_count INTEGER NOT NULL DEFAULT 1,"
            + " usable_class INTEGER NOT NULL DEFAULT 0, account_max_quantity INTEGER NOT NULL DEFAULT 0,"
            + " purchase_interval INTEGER NOT NULL DEFAULT 0, sale_period_start TEXT DEFAULT '',"
            + " sale_period_end TEXT DEFAULT '', is_cash_usable INTEGER NOT NULL DEFAULT 1,"
            + " product_type INTEGER NOT NULL DEFAULT 1, limit_product_count INTEGER NOT NULL DEFAULT 0,"
            + " sold_count INTEGER NOT NULL DEFAULT 0, limit_week TEXT DEFAULT '',"
            + " limit_time TEXT DEFAULT '', is_buyable_vip INTEGER NOT NULL DEFAULT 0,"
            + " memo TEXT DEFAULT '', sort INTEGER NOT NULL DEFAULT 0,"
            + " min_level INTEGER NOT NULL DEFAULT 0, max_level INTEGER NOT NULL DEFAULT 0)");
    st.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_cash_storage("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + " item_row_id INTEGER NOT NULL, item_id TEXT, product_id TEXT,"
            + " status TEXT NOT NULL DEFAULT 'STORED', purchased_at TEXT DEFAULT CURRENT_TIMESTAMP,"
            + " claimed_at TEXT, tab TEXT NOT NULL DEFAULT 'PURCHASE',"
            + " slot_index INTEGER NOT NULL DEFAULT -1, stack_count INTEGER NOT NULL DEFAULT 1)");
    st.executeUpdate(
        "CREATE TABLE IF NOT EXISTS account_vip("
            + "account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0,"
            + " vip_step INTEGER NOT NULL DEFAULT 1, last_daily_grant TEXT,"
            + " membership_expire TEXT, noble_ticket_expire TEXT,"
            + " updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    st.executeUpdate(
        "CREATE TABLE IF NOT EXISTS cash_purchase_log("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER, character_id INTEGER,"
            + " product_id TEXT, price_point INTEGER, cash_point_after INTEGER,"
            + " result TEXT, at TEXT DEFAULT CURRENT_TIMESTAMP)");
  }

  private static void seedActors(Statement st) throws Exception {
    st.executeUpdate(
        "INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES"
            + "(" + ACCT_LV1 + ",'l078_lv1',''," + INITIAL_CASH + ",0),"
            + "(" + ACCT_LV65 + ",'l078_lv65',''," + INITIAL_CASH + ",0),"
            + "(" + ACCT_LV75 + ",'l078_lv75',''," + INITIAL_CASH + ",0)");
    st.executeUpdate(
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) VALUES"
            + "(" + CHAR_LV1 + "," + ACCT_LV1 + ",0,'RoleLv1',1,1),"
            + "(" + CHAR_LV65 + "," + ACCT_LV65 + ",0,'RoleLv65',1,65),"
            + "(" + CHAR_LV75 + "," + ACCT_LV75 + ",0,'RoleLv75',1,75)");
  }

  private static void seedProduct(
      Connection conn,
      String productId,
      long oid,
      String category,
      long itemRowId,
      String itemId,
      int price,
      int minLevel,
      int maxLevel,
      int purchaseInterval,
      String memo)
      throws Exception {
    String sql =
        "INSERT INTO cash_product(product_id,item_row_id,item_id,category,sub_category,"
            + "price_point,discount_price,on_shelf,purchase_limit,oid_product,product_name,"
            + "item_count,usable_class,account_max_quantity,purchase_interval,sale_period_start,"
            + "sale_period_end,is_cash_usable,product_type,limit_product_count,sold_count,"
            + "limit_week,limit_time,is_buyable_vip,memo,sort,min_level,max_level)"
            + " VALUES(?,?,?,?,'',?,0,1,0,?, ?,1,0,0,?,'','',1,1,0,0,'','',0,?,0,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, productId);
      ps.setLong(2, itemRowId);
      ps.setString(3, itemId);
      ps.setString(4, category);
      ps.setInt(5, price);
      ps.setLong(6, oid);
      ps.setString(7, productId);
      ps.setInt(8, purchaseInterval);
      ps.setString(9, memo);
      ps.setInt(10, minLevel);
      ps.setInt(11, maxLevel);
      ps.executeUpdate();
    }
  }

  private static void insertPurchaseLog(
      Connection conn, long accountId, long characterId, String productId, String at)
      throws Exception {
    String sql =
        "INSERT INTO cash_purchase_log(account_id,character_id,product_id,price_point,"
            + "cash_point_after,result,at) VALUES(?,?,?,150,9000,'OK',?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setLong(2, characterId);
      ps.setString(3, productId);
      ps.setString(4, at);
      ps.executeUpdate();
    }
  }

  private static void addColumnIfMissing(
      Connection conn, Statement st, String table, String column, String definition)
      throws Exception {
    try (ResultSet rows = st.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rows.next()) {
        if (column.equalsIgnoreCase(rows.getString("name"))) {
          return;
        }
      }
    }
    st.executeUpdate("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
  }

  private static int queryInt(Database db, String sql, long param) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps = c.prepareStatement(sql)) {
      ps.setLong(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "Expected scalar row: " + sql);
        return rs.getInt(1);
      }
    }
  }

  private static String queryText(Database db, String sql, long param) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps = c.prepareStatement(sql)) {
      ps.setLong(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
