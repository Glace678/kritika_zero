// 【模块职责】回归周期礼包过期复购的日程清理、最新购买批次隔离与单周期补领契约。
// 【上游入口与下游输出】在独立临时 SQLite 上调用 P12CashShop 0x0040 与 0x3287，核对返回码、日程表与点券仓库。
// 【线程模型与不变量】单测独占临时库；复购不得复活旧周期未领日程，历史已领审计记录必须保留，有效期内补领不受影响。
// 【安全修改指南】以 java -ea org.jfzr.feature.P12PeriodPackageRebuyRegression 运行，不修改生产表结构或定价配置。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class P12PeriodPackageRebuyRegression {
  private static final long OID_HEAVEN_MEMORY = 121008446L;
  private static final long OID_PET_FINANCE = 121008689L;
  private static int assertions;

  private P12PeriodPackageRebuyRegression() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("P12PeriodPackageRebuyRegression failed: " + label);
    }
  }

  private static Session makeSession(int charId, long accountId, String login) {
    Session s = new Session("period-rebuy-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(login);
    return s;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static String queryString(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static int buyPeriodPackage(P12WaveStateDao dao, Session actor, long oidProduct) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    byte[] body = new PacketWriter().u32((int) oidProduct).toByteArray();
    P12CashShop.handleCashShop(
        dao,
        actor.characterId(),
        actor,
        P12EconomyService.OP_CASHSHOP_PERIOD_PKG,
        new Packet(P12EconomyService.OP_CASHSHOP_PERIOD_PKG, body),
        overrides);
    return ((Number) overrides.getOrDefault("Result", -1)).intValue();
  }

  private static int claimPeriodPackage(P12WaveStateDao dao, Session actor, long oidProduct) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    byte[] body = oidProduct > 0L ? new PacketWriter().u32((int) oidProduct).toByteArray() : new byte[0];
    P12CashShop.handleCashShop(
        dao,
        actor.characterId(),
        actor,
        P12EconomyService.OP_CASHSHOP_PERIOD_PKG_REWARD,
        new Packet(P12EconomyService.OP_CASHSHOP_PERIOD_PKG_REWARD, body),
        overrides);
    return ((Number) overrides.getOrDefault("Result", -1)).intValue();
  }

  private static void seedSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, gold INTEGER NOT NULL DEFAULT 0,"
        + " dia INTEGER NOT NULL DEFAULT 0, delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE cash_product(product_id TEXT PRIMARY KEY, oid_product INTEGER,"
        + " price_point INTEGER, discount_price INTEGER DEFAULT 0, on_shelf INTEGER,"
        + " is_cash_usable INTEGER, is_gold_usable INTEGER DEFAULT 0, usable_class INTEGER DEFAULT 0,"
        + " is_buyable_vip INTEGER DEFAULT 0, sale_period_start TEXT DEFAULT '',"
        + " sale_period_end TEXT DEFAULT '', limit_week TEXT DEFAULT '', limit_time TEXT DEFAULT '',"
        + " purchase_limit INTEGER DEFAULT 0, account_max_quantity INTEGER DEFAULT 0,"
        + " sold_count INTEGER DEFAULT 0, limit_product_count INTEGER DEFAULT 0)");
    exec(db, "CREATE TABLE direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
        + " product_id TEXT NOT NULL, product_name TEXT NOT NULL, item_count INTEGER NOT NULL DEFAULT 1,"
        + " price INTEGER NOT NULL, discount_price INTEGER NOT NULL DEFAULT 0,"
        + " category INTEGER NOT NULL DEFAULT 0, expire_product INTEGER NOT NULL DEFAULT 0,"
        + " usable_class INTEGER NOT NULL DEFAULT 0, is_cash_usable INTEGER NOT NULL DEFAULT 1,"
        + " is_gold_usable INTEGER NOT NULL DEFAULT 0, is_buyable_vip INTEGER NOT NULL DEFAULT 0,"
        + " account_max_quantity INTEGER NOT NULL DEFAULT 0, purchase_interval INTEGER NOT NULL DEFAULT 0,"
        + " limit_week TEXT NOT NULL DEFAULT '', limit_time TEXT NOT NULL DEFAULT '',"
        + " sale_period_start TEXT NOT NULL DEFAULT '', sale_period_end TEXT NOT NULL DEFAULT '',"
        + " limit_product_count INTEGER NOT NULL DEFAULT 0, sold_count INTEGER NOT NULL DEFAULT 0,"
        + " enabled INTEGER NOT NULL DEFAULT 1)");
    exec(db, "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
        + " price_point INTEGER, cash_point_after INTEGER, result TEXT)");
    exec(db, "CREATE TABLE character_cash_storage(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, item_id TEXT,"
        + " product_id TEXT, status TEXT NOT NULL DEFAULT 'STORED',"
        + " purchased_at TEXT DEFAULT CURRENT_TIMESTAMP, claimed_at TEXT,"
        + " tab TEXT NOT NULL DEFAULT 'PURCHASE', slot_index INTEGER NOT NULL DEFAULT -1,"
        + " stack_count INTEGER NOT NULL DEFAULT 1)");
    exec(db, "INSERT INTO account VALUES(1,'Alice',200000,0),(2,'Bob',200000,0),"
        + "(3,'Carol',200000,0),(4,'Dave',200000,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(101,1,'Alice',1,10000,500,NULL,'now'),"
        + "(102,2,'Bob',1,10000,500,NULL,'now'),"
        + "(103,3,'Carol',1,10000,500,NULL,'now'),"
        + "(104,4,'Dave',1,10000,500,NULL,'now')");
    exec(db, "INSERT INTO direct_purchase_product(oid_product,product_id,product_name,price,"
        + "discount_price,expire_product) VALUES"
        + "(121008446,'#direct#','HeavenMemory7d',11600,5800,0),"
        + "(121008689,'#direct#','PetFinance14d',18800,6800,0)");
  }

  private static void verifyRebuyDoesNotReviveExpiredCycle(Database db, P12WaveStateDao dao)
      throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    check(buyPeriodPackage(dao, alice, OID_HEAVEN_MEMORY) == 0,
        "S1: cycle 1 purchase of 121008446 succeeds");
    String cycle1Id = queryString(db,
        "SELECT purchase_id FROM p12_period_package_schedule"
            + " WHERE character_id=101 AND oid_product=121008446 LIMIT 1");
    check(claimPeriodPackage(dao, alice, OID_HEAVEN_MEMORY) == P12EntitlementTransactions.CLAIM_OK,
        "S1: cycle 1 day 1 claim returns CLAIM_OK");

    String pastDay = DailyGrants.businessDay().minusDays(10).toString();
    exec(db, "UPDATE p12_period_package_schedule SET unlock_day='" + pastDay + "'"
        + " WHERE purchase_id='" + cycle1Id + "'");
    exec(db, "UPDATE p12_cashshop_entitlement SET expires_at=1"
        + " WHERE character_id=101 AND product_key='period_package:121008446'");
    exec(db, "UPDATE p12_cashshop_quota SET expires_at=1"
        + " WHERE character_id=101 AND quota_key='period_package:121008446'");

    check(buyPeriodPackage(dao, alice, OID_HEAVEN_MEMORY) == 0,
        "S1: cycle 2 repurchase of 121008446 succeeds after expiry");
    check(claimPeriodPackage(dao, alice, OID_HEAVEN_MEMORY) == P12EntitlementTransactions.CLAIM_OK,
        "S1: cycle 2 day 1 first claim returns CLAIM_OK");
    for (int attempt = 2; attempt <= 8; attempt++) {
      int res = claimPeriodPackage(dao, alice, OID_HEAVEN_MEMORY);
      check(res == P12EntitlementTransactions.CLAIM_ERR_NO_PENDING_PERIOD,
          "S1: cycle 2 day 1 attempt #" + attempt + " returns CLAIM_ERR_NO_PENDING_PERIOD");
    }
    check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage"
            + " WHERE character_id=101 AND item_id='period_pkg_heaven_memory'") == 2L,
        "S1: total rewards granted is exactly 2 (cycle 1 day 1 + cycle 2 day 1)");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule"
            + " WHERE purchase_id=? AND period_index=1 AND claimed_at > 0", cycle1Id) == 1L,
        "S1: cycle 1 claimed day 1 audit row is preserved");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule"
            + " WHERE purchase_id=? AND claimed_at IS NULL", cycle1Id) == 0L,
        "S1: cycle 1 has zero remaining unclaimed rows");
  }

  private static void verifyLegacyDirtyDataIsolated(Database db, P12WaveStateDao dao)
      throws Exception {
    Session bob = makeSession(102, 2L, "Bob");
    P12EntitlementTransactions.ensureQuotaSchema(dao);
    LocalDate today = DailyGrants.businessDay();
    long now = System.currentTimeMillis();
    long futureExp = now + 7L * 86_400_000L;
    exec(db, "INSERT OR REPLACE INTO p12_cashshop_entitlement"
        + "(character_id,product_key,quantity,expires_at,updated_at)"
        + " VALUES(102,'period_package:121008446',2," + futureExp + "," + now + ")");
    exec(db, "INSERT INTO p12_period_package_schedule(purchase_id,account_id,character_id,"
        + "oid_product,period_index,unlock_day,reward_spec,claimed_at,created_at) VALUES"
        + "('legacy_old_batch',2,102,121008446,2,'" + today.minusDays(5) + "',"
        + "'CASH_STORAGE:period_pkg_heaven_memory:1',NULL,1000),"
        + "('legacy_old_batch',2,102,121008446,3,'" + today.minusDays(4) + "',"
        + "'CASH_STORAGE:period_pkg_heaven_memory:1',NULL,1000),"
        + "('legacy_new_batch',2,102,121008446,1,'" + today + "',"
        + "'CASH_STORAGE:period_pkg_heaven_memory:1',NULL,2000),"
        + "('legacy_new_batch',2,102,121008446,2,'" + today.plusDays(1) + "',"
        + "'CASH_STORAGE:period_pkg_heaven_memory:1',NULL,2000)");

    check(claimPeriodPackage(dao, bob, OID_HEAVEN_MEMORY) == P12EntitlementTransactions.CLAIM_OK,
        "S2: legacy dirty data claims unlocked day 1 of latest batch");
    check(claimPeriodPackage(dao, bob, OID_HEAVEN_MEMORY)
            == P12EntitlementTransactions.CLAIM_ERR_NO_PENDING_PERIOD,
        "S2: second claim rejects and does not revive legacy_old_batch rows");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule"
            + " WHERE purchase_id='legacy_new_batch' AND period_index=1 AND claimed_at > 0") == 1L,
        "S2: legacy_new_batch period 1 was claimed");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule"
            + " WHERE purchase_id='legacy_old_batch' AND claimed_at IS NULL") == 2L,
        "S2: legacy_old_batch unclaimed rows remain untouched and unclaimable");
  }

  private static void verifyMultiProductWildcardClaimIsolation(Database db, P12WaveStateDao dao)
      throws Exception {
    Session carol = makeSession(103, 3L, "Carol");
    check(buyPeriodPackage(dao, carol, OID_HEAVEN_MEMORY) == 0,
        "S3: Carol purchases 121008446");
    check(buyPeriodPackage(dao, carol, OID_PET_FINANCE) == 0,
        "S3: Carol purchases 121008689");

    String oldHeavenId = queryString(db,
        "SELECT purchase_id FROM p12_period_package_schedule"
            + " WHERE character_id=103 AND oid_product=121008446 LIMIT 1");
    exec(db, "UPDATE p12_period_package_schedule SET unlock_day='"
        + DailyGrants.businessDay().minusDays(8) + "' WHERE purchase_id='" + oldHeavenId + "'");
    exec(db, "UPDATE p12_cashshop_entitlement SET expires_at=1"
        + " WHERE character_id=103 AND product_key='period_package:121008446'");
    exec(db, "UPDATE p12_cashshop_quota SET expires_at=1"
        + " WHERE character_id=103 AND quota_key='period_package:121008446'");
    check(buyPeriodPackage(dao, carol, OID_HEAVEN_MEMORY) == 0,
        "S3: Carol repurchases 121008446 without affecting 121008689");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_period_package_schedule"
            + " WHERE character_id=103 AND oid_product=121008689 AND claimed_at IS NULL") == 14L,
        "S3: repurchasing 121008446 preserves all 14 unclaimed rows of 121008689");

    check(claimPeriodPackage(dao, carol, 0L) == P12EntitlementTransactions.CLAIM_OK,
        "S3: wildcard oidProduct=0 claim #1 succeeds");
    check(claimPeriodPackage(dao, carol, 0L) == P12EntitlementTransactions.CLAIM_OK,
        "S3: wildcard oidProduct=0 claim #2 succeeds");
    check(claimPeriodPackage(dao, carol, 0L)
            == P12EntitlementTransactions.CLAIM_ERR_NO_PENDING_PERIOD,
        "S3: wildcard oidProduct=0 claim #3 returns CLAIM_ERR_NO_PENDING_PERIOD");
    check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage"
            + " WHERE character_id=103 AND item_id='period_pkg_heaven_memory'") == 1L,
        "S3: exactly 1 heaven_memory reward delivered from latest batch");
    check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage"
            + " WHERE character_id=103 AND item_id='period_pkg_pet_finance'") == 1L,
        "S3: exactly 1 pet_finance reward delivered from its own batch");
  }

  private static void verifyActiveCycleCatchUpClaimStillWorks(Database db, P12WaveStateDao dao)
      throws Exception {
    Session dave = makeSession(104, 4L, "Dave");
    check(buyPeriodPackage(dao, dave, OID_HEAVEN_MEMORY) == 0,
        "S4: Dave purchases 121008446");
    LocalDate today = DailyGrants.businessDay();
    exec(db, "UPDATE p12_period_package_schedule SET unlock_day='" + today.minusDays(1) + "'"
        + " WHERE character_id=104 AND oid_product=121008446 AND period_index=1");
    exec(db, "UPDATE p12_period_package_schedule SET unlock_day='" + today + "'"
        + " WHERE character_id=104 AND oid_product=121008446 AND period_index=2");

    check(claimPeriodPackage(dao, dave, OID_HEAVEN_MEMORY) == P12EntitlementTransactions.CLAIM_OK,
        "S4: catch-up claim for yesterday's period 1 returns CLAIM_OK");
    check(claimPeriodPackage(dao, dave, OID_HEAVEN_MEMORY) == P12EntitlementTransactions.CLAIM_OK,
        "S4: next-day claim for today's period 2 returns CLAIM_OK");
    check(claimPeriodPackage(dao, dave, OID_HEAVEN_MEMORY)
            == P12EntitlementTransactions.CLAIM_ERR_NO_PENDING_PERIOD,
        "S4: period 3 (future unlock_day) returns CLAIM_ERR_NO_PENDING_PERIOD");
    check(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage"
            + " WHERE character_id=104 AND item_id='period_pkg_heaven_memory'") == 2L,
        "S4: catch-up + today claims delivered exactly 2 rewards");
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-period-pkg-rebuy-");
    Path dbPath = tempDir.resolve("rebuy.db");
    Database db = new Database(dbPath.toString());
    try {
      seedSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      verifyRebuyDoesNotReviveExpiredCycle(db, dao);
      verifyLegacyDirtyDataIsolated(db, dao);
      verifyMultiProductWildcardClaimIsolation(db, dao);
      verifyActiveCycleCatchUpClaimStillWorks(db, dao);
      System.out.println("P12PeriodPackageRebuyRegression PASSED (" + assertions + " assertions)");
    } finally {
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
  }
}
