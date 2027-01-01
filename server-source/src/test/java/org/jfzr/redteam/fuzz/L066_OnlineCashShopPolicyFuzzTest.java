// 【模块职责】L066 在线商城角色等级门槛绕过与 character_id=0 跨账号冷却污染基线复现及守卫靶场测试。
// 【上游入口与下游输出】在临时隔离 SQLite（soloEnabled=false）中实弹驱动 FeatureService.purchase 与 L066_OnlineCashShopPolicyGuard。
// 【线程模型与不变量】单线程确定性种子（0x4C303636L）验证基线漏洞存在且守卫 100% 拦截等级越界并消除跨账号冷却污染。
// 【安全修改指南（供人类与轻量 AI 阅读）】扩充边界用例时保持临时库隔离、确定性种子及正反双侧断言。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeatureService;
import org.jfzr.redteam.guards.L066_OnlineCashShopPolicyGuard;
import org.jfzr.redteam.guards.L066_OnlineCashShopPolicyGuard.CooldownDecision;
import org.jfzr.redteam.guards.L066_OnlineCashShopPolicyGuard.PolicyCheckResult;
import org.jfzr.redteam.guards.L066_OnlineCashShopPolicyGuard.RoleIdentity;

public final class L066_OnlineCashShopPolicyFuzzTest {
  private static final long FUZZ_SEED = 0x4C303636L;
  private static final int LEVEL_FUZZ_CASES = 600;
  private static final int COOLDOWN_FUZZ_CASES = 400;
  private static final DateTimeFormatter SQL_TS =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  private L066_OnlineCashShopPolicyFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path root =
        args.length > 0
            ? Files.createDirectories(Path.of(args[0]))
            : Files.createTempDirectory("l066-online-cashshop-");
    verifyLevelGateBypassAndGuard(root.resolve("level-gate.sqlite"));
    verifyZeroRoleCooldownPollutionAndGuard(root.resolve("cooldown-isolation.sqlite"));
    verifyEdgeCasesAndLegacySchema(root.resolve("edge-legacy.sqlite"));
    fuzzLevelAndCooldownOracles(root.resolve("fuzz-oracle.sqlite"));
    System.out.println(
        "PASS L066_OnlineCashShopPolicyFuzzTest (level bypass + char0 cooldown isolation + fuzz)");
  }

  private static void verifyLevelGateBypassAndGuard(Path dbPath) throws Exception {
    try (Database db = openOnlineDatabase(dbPath)) {
      FeatureDb featureDb = new FeatureDb(db);
      require(!featureDb.soloEnabled(), "must run in online mode (soloEnabled=false)");
      FeatureService service = new FeatureService(featureDb);

      try (Connection conn = db.open()) {
        seedAccount(conn, 1001L, "lvl_attacker", 10_000);
        seedRole(conn, 11L, 1001L, 0, "LowRole", 1, 10);
        seedRole(conn, 12L, 1001L, 1, "MidRole", 1, 35);
        seedRole(conn, 13L, 1001L, 2, "HighRole", 1, 70);
        seedRole(conn, 14L, 1001L, 3, "MinEdgeRole", 1, 30);
        seedRole(conn, 15L, 1001L, 4, "MaxEdgeRole", 1, 50);
        seedItemProduct(conn, "P_LVL_30_50", 9001L, 100, 1, 30, 50, 0);
      }

      // Baseline exploit: unpatched FeatureLedger.purchase skips level check (checkLevel=false).
      FeatureService.Result lowBypass = service.purchase(1001L, 11L, "P_LVL_30_50");
      FeatureService.Result highBypass = service.purchase(1001L, 13L, "P_LVL_30_50");
      require(lowBypass.ok(), "baseline low-level bypass expected to succeed on unpatched ledger");
      require(highBypass.ok(), "baseline high-level bypass expected to succeed on unpatched ledger");

      // Guard capsule: blocks out-of-range roles 100% while allowing in-range & boundary roles.
      LocalDateTime now = LocalDateTime.of(2026, 6, 1, 12, 0, 0);
      try (Connection conn = db.open()) {
        PolicyCheckResult lowGuard =
            L066_OnlineCashShopPolicyGuard.validateOnlineProductById(
                conn, 1001L, 11L, "P_LVL_30_50", now);
        PolicyCheckResult highGuard =
            L066_OnlineCashShopPolicyGuard.validateOnlineProductById(
                conn, 1001L, 13L, "P_LVL_30_50", now);
        PolicyCheckResult midGuard =
            L066_OnlineCashShopPolicyGuard.validateOnlineProductById(
                conn, 1001L, 12L, "P_LVL_30_50", now);
        PolicyCheckResult minGuard =
            L066_OnlineCashShopPolicyGuard.validateOnlineProductById(
                conn, 1001L, 14L, "P_LVL_30_50", now);
        PolicyCheckResult maxGuard =
            L066_OnlineCashShopPolicyGuard.validateOnlineProductById(
                conn, 1001L, 15L, "P_LVL_30_50", now);

        require(!lowGuard.allowed() && "LEVEL_LIMIT".equals(lowGuard.code()), "low level blocked");
        require(!highGuard.allowed() && "LEVEL_LIMIT".equals(highGuard.code()), "high level blocked");
        require(midGuard.allowed() && midGuard.checkLevel(), "mid level allowed");
        require(minGuard.allowed() && minGuard.roleLevel() == 30, "min boundary allowed");
        require(maxGuard.allowed() && maxGuard.roleLevel() == 50, "max boundary allowed");
      }
    }
  }

  private static void verifyZeroRoleCooldownPollutionAndGuard(Path dbPath) throws Exception {
    try (Database db = openOnlineDatabase(dbPath)) {
      FeatureDb featureDb = new FeatureDb(db);
      FeatureService service = new FeatureService(featureDb);

      try (Connection conn = db.open()) {
        seedAccount(conn, 2001L, "acct_alpha", 10_000);
        seedAccount(conn, 2002L, "acct_beta", 10_000);
        seedRole(conn, 22L, 2002L, 0, "BetaHero", 1, 45);
        seedMembershipProduct(conn, "JFZR_Membership_30D", 9101L, 500, 7, "30");
      }

      // Account A buys membership with unselected character (character_id=0, 0x16C3 path).
      FeatureService.Result alphaBuy = service.purchase(2001L, 0L, "JFZR_Membership_30D");
      require(alphaBuy.ok(), "account A unselected-role membership purchase should succeed");
      try (Connection conn = db.open()) {
        require(
            countPurchaseLogs(conn, 2001L, 0L, "JFZR_Membership_30D") == 1,
            "account A purchase must record character_id=0 log row");
      }

      // Baseline exploit: Account B is falsely blocked by Account A's character_id=0 cooldown row.
      FeatureService.Result betaUnselected = service.purchase(2002L, 0L, "JFZR_Membership_30D");
      FeatureService.Result betaWithRole = service.purchase(2002L, 22L, "JFZR_Membership_30D");
      require(
          !betaUnselected.ok() && "UNAVAILABLE".equals(betaUnselected.code()),
          "baseline pollution must block account B (role=0)");
      require(
          !betaWithRole.ok() && "UNAVAILABLE".equals(betaWithRole.code()),
          "baseline pollution must also block account B (role=22) via 5-arg characterId=0L");

      // Guard capsule: Account A is on cooldown; Account B is completely isolated and allowed.
      LocalDateTime now = LocalDateTime.now().plusMinutes(1);
      try (Connection conn = db.open()) {
        CooldownDecision alphaCd =
            L066_OnlineCashShopPolicyGuard.evaluateCooldownSafe(
                conn, 2001L, 0L, "JFZR_Membership_30D", 7, now);
        CooldownDecision betaZeroCd =
            L066_OnlineCashShopPolicyGuard.evaluateCooldownSafe(
                conn, 2002L, 0L, "JFZR_Membership_30D", 7, now);
        CooldownDecision betaRoleCd =
            L066_OnlineCashShopPolicyGuard.evaluateCooldownSafe(
                conn, 2002L, 22L, "JFZR_Membership_30D", 7, now);
        CooldownDecision alphaExpired =
            L066_OnlineCashShopPolicyGuard.evaluateCooldownSafe(
                conn, 2001L, 0L, "JFZR_Membership_30D", 7, now.plusDays(8));

        require(!alphaCd.allowed() && alphaCd.remainDays() >= 1L, "account A remains on cooldown");
        require(betaZeroCd.allowed() && betaZeroCd.remainDays() == 0L, "account B (role=0) isolated");
        require(betaRoleCd.allowed() && betaRoleCd.remainDays() == 0L, "account B (role=22) isolated");
        require(alphaExpired.allowed(), "account A allowed after cooldown expires");

        PolicyCheckResult betaPolicy =
            L066_OnlineCashShopPolicyGuard.validateOnlineProductById(
                conn, 2002L, 0L, "JFZR_Membership_30D", now);
        require(betaPolicy.allowed() && !betaPolicy.checkLevel(), "account B membership allowed");
      }
    }
  }

  private static void verifyEdgeCasesAndLegacySchema(Path dbPath) throws Exception {
    try (Database db = openOnlineDatabase(dbPath)) {
      LocalDateTime now = LocalDateTime.of(2026, 6, 1, 12, 0, 0);
      try (Connection conn = db.open()) {
        seedAccount(conn, 3001L, "edge_user", 10_000);
        seedRole(conn, 31L, 3001L, 0, "EdgeRole", 2, 15);
        seedItemProduct(conn, "P_NO_LEVEL_GATE", 9201L, 100, 0, 0, 0, 0);
        seedItemProduct(conn, "P_GATED_ITEM", 9202L, 100, 0, 20, 60, 0);
        seedMembershipProduct(conn, "P_VIP_NO_CD", 9203L, 300, 0, "30");

        // Unselected role buying MEMBERSHIP without any role row is permitted.
        PolicyCheckResult vipNoRole =
            L066_OnlineCashShopPolicyGuard.validateOnlineProductById(
                conn, 3001L, 0L, "P_VIP_NO_CD", now);
        require(vipNoRole.allowed(), "role=0 membership purchase without role row must pass");

        // Unselected role buying non-membership item must be rejected.
        PolicyCheckResult itemNoRole =
            L066_OnlineCashShopPolicyGuard.validateOnlineProductById(
                conn, 3001L, 0L, "P_NO_LEVEL_GATE", now);
        require(!itemNoRole.allowed(), "role=0 non-membership purchase must reject");

        // min_level == 0 && max_level == 0 allows all valid roles.
        PolicyCheckResult ungated =
            L066_OnlineCashShopPolicyGuard.validateOnlineProductById(
                conn, 3001L, 31L, "P_NO_LEVEL_GATE", now);
        require(ungated.allowed(), "min=0 max=0 must allow all valid roles");
      }
    }

    // Legacy game_character schema without `level` column degrades safely.
    Path legacyPath = dbPath.resolveSibling("legacy-no-level.sqlite");
    try (Database legacyDb = new Database(legacyPath.toString(), SoloBalance.VANILLA);
        Connection conn = legacyDb.open()) {
      try (Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, class_id INTEGER)");
        st.execute("INSERT INTO game_character(id, account_id, class_id) VALUES(501, 4001, 3)");
      }
      RoleIdentity id = L066_OnlineCashShopPolicyGuard.loadRoleClassAndLevel(conn, 4001L, 501L);
      require(id != null && id.classId() == 3 && !id.hasLevelColumn(), "legacy fallback failed");
      require(
          L066_OnlineCashShopPolicyGuard.withinLevelRange(id.level(), id.hasLevelColumn(), 0, 0),
          "legacy table must allow ungated products");
      require(
          !L066_OnlineCashShopPolicyGuard.withinLevelRange(id.level(), id.hasLevelColumn(), 10, 0),
          "legacy table must fail-closed when minLevel > 0");
    }
  }

  private static void fuzzLevelAndCooldownOracles(Path dbPath) throws Exception {
    Random rng = new Random(FUZZ_SEED);
    for (int i = 0; i < LEVEL_FUZZ_CASES; i++) {
      int roleLevel = rng.nextInt(120);
      int minLevel = rng.nextInt(4) == 0 ? 0 : rng.nextInt(100);
      int maxLevel = rng.nextInt(4) == 0 ? 0 : rng.nextInt(100);
      boolean hasCol = rng.nextInt(5) != 0;
      boolean expected =
          (minLevel <= 0 || (hasCol && roleLevel >= minLevel))
              && (maxLevel <= 0 || (hasCol && roleLevel <= maxLevel));
      boolean actual =
          L066_OnlineCashShopPolicyGuard.withinLevelRange(roleLevel, hasCol, minLevel, maxLevel);
      require(actual == expected, "level oracle mismatch at iter " + i);
    }

    try (Database db = openOnlineDatabase(dbPath);
        Connection conn = db.open()) {
      LocalDateTime base = LocalDateTime.of(2026, 7, 1, 10, 0, 0);
      for (int i = 0; i < COOLDOWN_FUZZ_CASES; i++) {
        String pid = "FUZZ_CD_" + i;
        long buyerAccount = 5000L + (i * 2L);
        long otherAccount = buyerAccount + 1L;
        int intervalDays = 1 + rng.nextInt(14);
        int elapsedDays = rng.nextInt(20);
        String purchasedAt = base.format(SQL_TS);
        insertLogRow(conn, buyerAccount, 0L, pid, purchasedAt);

        LocalDateTime probeTime = base.plusDays(elapsedDays);
        CooldownDecision buyerDecision =
            L066_OnlineCashShopPolicyGuard.evaluateCooldownSafe(
                conn, buyerAccount, 0L, pid, intervalDays, probeTime);
        CooldownDecision otherZeroDecision =
            L066_OnlineCashShopPolicyGuard.evaluateCooldownSafe(
                conn, otherAccount, 0L, pid, intervalDays, probeTime);
        CooldownDecision otherRoleDecision =
            L066_OnlineCashShopPolicyGuard.evaluateCooldownSafe(
                conn, otherAccount, 9000L + i, pid, intervalDays, probeTime);

        boolean expectedBuyerAllowed = elapsedDays >= intervalDays;
        require(buyerDecision.allowed() == expectedBuyerAllowed, "buyer cooldown mismatch at " + i);
        require(otherZeroDecision.allowed(), "other account (role=0) polluted at iter " + i);
        require(otherRoleDecision.allowed(), "other account (role>0) polluted at iter " + i);
      }
    }
  }

  private static Database openOnlineDatabase(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      ensureColumn(conn, st, "account", "bound_cash_point", "INTEGER NOT NULL DEFAULT 0");
      st.executeUpdate(
          "CREATE TABLE IF NOT EXISTS cash_product("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, product_id TEXT NOT NULL UNIQUE,"
              + " item_row_id INTEGER NOT NULL DEFAULT 0, item_id TEXT DEFAULT '',"
              + " category TEXT NOT NULL DEFAULT 'AVATAR', sub_category TEXT NOT NULL DEFAULT '',"
              + " price_point INTEGER NOT NULL DEFAULT 1, discount_price INTEGER NOT NULL DEFAULT 0,"
              + " on_shelf INTEGER NOT NULL DEFAULT 1, purchase_limit INTEGER NOT NULL DEFAULT 0,"
              + " oid_product INTEGER NOT NULL DEFAULT 0, product_name TEXT DEFAULT '',"
              + " item_count INTEGER NOT NULL DEFAULT 1, usable_class INTEGER NOT NULL DEFAULT 0,"
              + " account_max_quantity INTEGER NOT NULL DEFAULT 0,"
              + " purchase_interval INTEGER NOT NULL DEFAULT 0,"
              + " sale_period_start TEXT DEFAULT '', sale_period_end TEXT DEFAULT '',"
              + " is_cash_usable INTEGER NOT NULL DEFAULT 1, product_type INTEGER NOT NULL DEFAULT 0,"
              + " limit_product_count INTEGER NOT NULL DEFAULT 0, sold_count INTEGER NOT NULL DEFAULT 0,"
              + " limit_week TEXT DEFAULT '', limit_time TEXT DEFAULT '',"
              + " is_buyable_vip INTEGER NOT NULL DEFAULT 0, memo TEXT DEFAULT '',"
              + " sort INTEGER NOT NULL DEFAULT 0,"
              + " min_level INTEGER NOT NULL DEFAULT 0, max_level INTEGER NOT NULL DEFAULT 0)");
      st.executeUpdate(
          "CREATE TABLE IF NOT EXISTS character_cash_storage("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " item_row_id INTEGER NOT NULL, item_id TEXT, product_id TEXT,"
              + " status TEXT NOT NULL DEFAULT 'STORED', purchased_at TEXT DEFAULT CURRENT_TIMESTAMP,"
              + " claimed_at TEXT, tab TEXT NOT NULL DEFAULT 'PURCHASE',"
              + " slot_index INTEGER NOT NULL DEFAULT -1, stack_count INTEGER NOT NULL DEFAULT 1)");
      st.executeUpdate(
          "CREATE TABLE IF NOT EXISTS cash_purchase_log("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER, character_id INTEGER,"
              + " product_id TEXT, price_point INTEGER, cash_point_after INTEGER, result TEXT,"
              + " at TEXT DEFAULT CURRENT_TIMESTAMP)");
      st.executeUpdate(
          "CREATE TABLE IF NOT EXISTS account_vip("
              + "account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0,"
              + " vip_step INTEGER NOT NULL DEFAULT 1, last_daily_grant TEXT,"
              + " membership_expire TEXT, noble_ticket_expire TEXT,"
              + " updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    }
    return db;
  }

  private static void ensureColumn(
      Connection conn, Statement st, String table, String col, String spec) throws Exception {
    try (ResultSet rows = st.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rows.next()) {
        if (col.equalsIgnoreCase(rows.getString("name"))) {
          return;
        }
      }
    }
    st.executeUpdate("ALTER TABLE " + table + " ADD COLUMN " + col + " " + spec);
  }

  private static void seedAccount(Connection conn, long id, String login, int cashPoint)
      throws Exception {
    String sql =
        "INSERT INTO account(id, login, password_hash, cash_point, bound_cash_point)"
            + " VALUES(?, ?, '', ?, 0)";
    try (PreparedStatement st = conn.prepareStatement(sql)) {
      st.setLong(1, id);
      st.setString(2, login);
      st.setInt(3, cashPoint);
      st.executeUpdate();
    }
  }

  private static void seedRole(
      Connection conn, long id, long accountId, int slot, String name, int classId, int level)
      throws Exception {
    String sql =
        "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level)"
            + " VALUES(?, ?, ?, ?, ?, ?)";
    try (PreparedStatement st = conn.prepareStatement(sql)) {
      st.setLong(1, id);
      st.setLong(2, accountId);
      st.setInt(3, slot);
      st.setString(4, name);
      st.setInt(5, classId);
      st.setInt(6, level);
      st.executeUpdate();
    }
  }

  private static void seedItemProduct(
      Connection conn,
      String productId,
      long oid,
      int price,
      int usableClass,
      int minLevel,
      int maxLevel,
      int intervalDays)
      throws Exception {
    String sql =
        "INSERT INTO cash_product(product_id, item_row_id, item_id, category, sub_category,"
            + " price_point, discount_price, on_shelf, purchase_limit, oid_product, product_name,"
            + " item_count, usable_class, account_max_quantity, purchase_interval,"
            + " is_cash_usable, product_type, limit_product_count, sold_count, is_buyable_vip,"
            + " memo, sort, min_level, max_level)"
            + " VALUES(?, 101, 'ITEM_ONLINE', 'AVATAR', '', ?, 0, 1, 0, ?, 'OnlineItem', 1,"
            + " ?, 0, ?, 1, 1, 0, 0, 0, '', 0, ?, ?)";
    try (PreparedStatement st = conn.prepareStatement(sql)) {
      st.setString(1, productId);
      st.setInt(2, price);
      st.setLong(3, oid);
      st.setInt(4, usableClass);
      st.setInt(5, intervalDays);
      st.setInt(6, minLevel);
      st.setInt(7, maxLevel);
      st.executeUpdate();
    }
  }

  private static void seedMembershipProduct(
      Connection conn, String productId, long oid, int price, int intervalDays, String memo)
      throws Exception {
    String sql =
        "INSERT INTO cash_product(product_id, item_row_id, item_id, category, sub_category,"
            + " price_point, discount_price, on_shelf, purchase_limit, oid_product, product_name,"
            + " item_count, usable_class, account_max_quantity, purchase_interval,"
            + " is_cash_usable, product_type, limit_product_count, sold_count, is_buyable_vip,"
            + " memo, sort, min_level, max_level)"
            + " VALUES(?, 0, '', 'MEMBERSHIP', '', ?, 0, 1, 0, ?, 'Membership', 1,"
            + " 0, 0, ?, 1, 0, 0, 0, 0, ?, 0, 0, 0)";
    try (PreparedStatement st = conn.prepareStatement(sql)) {
      st.setString(1, productId);
      st.setInt(2, price);
      st.setLong(3, oid);
      st.setInt(4, intervalDays);
      st.setString(5, memo);
      st.executeUpdate();
    }
  }

  private static void insertLogRow(
      Connection conn, long accountId, long characterId, String productId, String at)
      throws Exception {
    String sql =
        "INSERT INTO cash_purchase_log(account_id, character_id, product_id, price_point,"
            + " cash_point_after, result, at) VALUES(?, ?, ?, 100, 9900, 'OK', ?)";
    try (PreparedStatement st = conn.prepareStatement(sql)) {
      st.setLong(1, accountId);
      st.setLong(2, characterId);
      st.setString(3, productId);
      st.setString(4, at);
      st.executeUpdate();
    }
  }

  private static int countPurchaseLogs(
      Connection conn, long accountId, long characterId, String productId) throws Exception {
    String sql =
        "SELECT COUNT(*) FROM cash_purchase_log"
            + " WHERE account_id = ? AND character_id = ? AND product_id = ? AND result = 'OK'";
    try (PreparedStatement st = conn.prepareStatement(sql)) {
      st.setLong(1, accountId);
      st.setLong(2, characterId);
      st.setString(3, productId);
      try (ResultSet rs = st.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
