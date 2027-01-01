// 【职责】验证主商城直购会员基线与角色贵族契约在移除、过期、多角色取最大值与旧库迁移下的权益守恒。
// 【上游入口与下游输出】在隔离临时 SQLite 库中调用 FeatureStorageLayout、FeatureLedger 与 ContractStore。
// 【线程模型与不变量】契约撤销/过期永不截断未过期的 direct_membership_expire，纯契约账号撤销完毕立即失活。
// 【复核】JDK 21 + server.jar 与 app/lib/*，直接运行 main 并在退出前清理临时库。
package org.jfzr.feature;

import static org.jfzr.feature.ContractAndLuckyService.OP_CONTRACT_EXPIRED;
import static org.jfzr.feature.ContractAndLuckyService.OP_CONTRACT_REMOVE;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import org.jfzr.data.Database;

public final class DirectMembershipRevokeRegression {
  private static final String NOBLE_CONTRACT = "contract_noble_membership";
  private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final long DAY_SEC = 86_400L;

  private DirectMembershipRevokeRegression() {}

  public static void main(String[] args) throws Exception {
    verifyDirectRenewalSurvivesSingleContractRemove();
    verifyDirectRenewalSurvivesSingleContractExpiry();
    verifyMultiCharacterMaxFallbackWithActiveAndExpiredDirect();
    verifyPureContractAccountCompatibility();
    verifyLegacyMissingColumnAndCorruptedTimestamp();
    verifyStartupMigrationAndIdempotentBackfill();
    System.out.println("PASS direct_membership_expire preservation, dual-source sync, legacy compat, and migration");
  }

  private static void verifyDirectRenewalSurvivesSingleContractRemove() throws Exception {
    withTempDb(db -> {
      long accountId = 1001L;
      long charA = 2001L;
      LocalDateTime now = LocalDateTime.of(2027, 1, 10, 12, 0, 0);
      long nowEpoch = toEpoch(now);
      seedFullTables(db, accountId, charA);

      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        FeatureLedger.extend(conn, accountId, 30, now);
        tx.commit();
      }
      ContractStore.extend(db, charA, NOBLE_CONTRACT, "NOBLE_MEMBERSHIP", 10L * DAY_SEC, nowEpoch);

      String expectedDirect = now.plusDays(30).format(FMT);
      var removed = ContractStore.transition(db, charA, OP_CONTRACT_REMOVE, NOBLE_CONTRACT, nowEpoch + 60L);
      require(removed.accepted() && "REMOVED".equals(removed.fields().get("Status")), "0xDC79 removes charA");

      assertVipColumns(db, accountId, expectedDirect, expectedDirect);
      assertHasActiveVip(db, accountId, now.plusMinutes(1), true, "active VIP after 0xDC79");
    });
  }

  private static void verifyDirectRenewalSurvivesSingleContractExpiry() throws Exception {
    withTempDb(db -> {
      long accountId = 1002L;
      long charA = 2002L;
      LocalDateTime now = LocalDateTime.of(2027, 1, 10, 12, 0, 0);
      long nowEpoch = toEpoch(now);
      seedFullTables(db, accountId, charA);

      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        FeatureLedger.extend(conn, accountId, 30, now);
        tx.commit();
      }
      long contractExp = ContractStore.extend(db, charA, NOBLE_CONTRACT, "NOBLE_MEMBERSHIP", 10L * DAY_SEC, nowEpoch);

      String expectedDirect = now.plusDays(30).format(FMT);
      var expired = ContractStore.transition(db, charA, OP_CONTRACT_EXPIRED, NOBLE_CONTRACT, contractExp + 5L);
      require(expired.accepted() && "EXPIRED".equals(expired.fields().get("Status")), "0x29DA expires charA");

      assertVipColumns(db, accountId, expectedDirect, expectedDirect);
      assertHasActiveVip(db, accountId, now.plusDays(10).plusSeconds(5), true, "active VIP after 0x29DA");
    });
  }

  private static void verifyMultiCharacterMaxFallbackWithActiveAndExpiredDirect() throws Exception {
    withTempDb(db -> {
      long accountId = 1003L;
      long charA = 2003L;
      long charB = 2004L;
      LocalDateTime now = LocalDateTime.of(2027, 1, 10, 12, 0, 0);
      long nowEpoch = toEpoch(now);
      seedFullTables(db, accountId, charA, charB);

      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        FeatureLedger.extend(conn, accountId, 15, now);
        tx.commit();
      }
      long expA = ContractStore.extend(db, charA, NOBLE_CONTRACT, "NOBLE_MEMBERSHIP", 30L * DAY_SEC, nowEpoch);
      long expB = ContractStore.extend(db, charB, NOBLE_CONTRACT, "NOBLE_MEMBERSHIP", 10L * DAY_SEC, nowEpoch);
      setMembershipExpire(db, accountId, formatEpoch(expA));

      String expectedDirect15 = now.plusDays(15).format(FMT);
      var removedA = ContractStore.transition(db, charA, OP_CONTRACT_REMOVE, NOBLE_CONTRACT, nowEpoch + 10L);
      require(removedA.accepted(), "remove charA when direct 15d > charB 10d");
      assertVipColumns(db, accountId, expectedDirect15, expectedDirect15);

      // Re-grant charA 30d and charB 10d, then mark direct baseline expired before nowEpoch.
      long expA2 = ContractStore.extend(db, charA, NOBLE_CONTRACT, "NOBLE_MEMBERSHIP", 30L * DAY_SEC, nowEpoch + 20L);
      long expB2 = ContractStore.extend(db, charB, NOBLE_CONTRACT, "NOBLE_MEMBERSHIP", 10L * DAY_SEC, nowEpoch + 20L);
      String expiredDirect = now.minusDays(1).format(FMT);
      setVipColumns(db, accountId, formatEpoch(expA2), expiredDirect);

      var removedA2 = ContractStore.transition(db, charA, OP_CONTRACT_REMOVE, NOBLE_CONTRACT, nowEpoch + 30L);
      require(removedA2.accepted(), "remove charA when direct expired");
      assertVipColumns(db, accountId, formatEpoch(expB2), expiredDirect);

      var removedB2 = ContractStore.transition(db, charB, OP_CONTRACT_REMOVE, NOBLE_CONTRACT, nowEpoch + 40L);
      require(removedB2.accepted(), "remove charB when direct expired");
      assertVipColumns(db, accountId, "", expiredDirect);
      assertHasActiveVip(db, accountId, now.plusSeconds(40), false, "VIP inactive after all contracts removed and direct expired");
    });
  }

  private static void verifyPureContractAccountCompatibility() throws Exception {
    withTempDb(db -> {
      long accountId = 1004L;
      long charA = 2005L;
      long charB = 2006L;
      LocalDateTime now = LocalDateTime.of(2027, 1, 10, 12, 0, 0);
      long nowEpoch = toEpoch(now);
      seedFullTables(db, accountId, charA, charB);

      long expA = ContractStore.extend(db, charA, NOBLE_CONTRACT, "NOBLE_MEMBERSHIP", 30L * DAY_SEC, nowEpoch);
      long expB = ContractStore.extend(db, charB, NOBLE_CONTRACT, "NOBLE_MEMBERSHIP", 10L * DAY_SEC, nowEpoch);
      setVipColumns(db, accountId, formatEpoch(expA), null);

      var removedA = ContractStore.transition(db, charA, OP_CONTRACT_REMOVE, NOBLE_CONTRACT, nowEpoch + 10L);
      require(removedA.accepted(), "pure contract remove charA");
      assertVipColumns(db, accountId, formatEpoch(expB), null);
      assertHasActiveVip(db, accountId, now.plusSeconds(10), true, "pure contract charB still active");

      var removedB = ContractStore.transition(db, charB, OP_CONTRACT_REMOVE, NOBLE_CONTRACT, nowEpoch + 20L);
      require(removedB.accepted(), "pure contract remove charB");
      assertVipColumns(db, accountId, "", null);
      assertHasActiveVip(db, accountId, now.plusSeconds(20), false, "pure contract inactive after last remove");
    });
  }

  private static void verifyLegacyMissingColumnAndCorruptedTimestamp() throws Exception {
    // Part A: legacy account_vip without direct_membership_expire column (and without updated_at)
    withTempDb(db -> {
      long accountId = 1005L;
      long charA = 2007L;
      LocalDateTime now = LocalDateTime.of(2027, 1, 10, 12, 0, 0);
      long nowEpoch = toEpoch(now);
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, delete_at TEXT)");
        st.execute("CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY, vip_step INTEGER NOT NULL DEFAULT 1,"
            + " membership_expire TEXT DEFAULT '', noble_ticket_expire TEXT DEFAULT '')");
        st.execute("INSERT INTO game_character(id, account_id, delete_at) VALUES(" + charA + "," + accountId + ",NULL)");
      }
      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        FeatureLedger.extend(conn, accountId, 30, now);
        tx.commit();
      }
      ContractStore.extend(db, charA, NOBLE_CONTRACT, "NOBLE_MEMBERSHIP", 10L * DAY_SEC, nowEpoch);
      var removed = ContractStore.transition(db, charA, OP_CONTRACT_REMOVE, NOBLE_CONTRACT, nowEpoch + 10L);
      require(removed.accepted(), "legacy schema transition succeeds without SQLException");
      assertMembershipOnly(db, accountId, "");
    });

    // Part B: corrupted direct_membership_expire ('invalid-ts') treated as inactive 0L
    withTempDb(db -> {
      long accountId = 1006L;
      long charA = 2008L;
      long charB = 2009L;
      LocalDateTime now = LocalDateTime.of(2027, 1, 10, 12, 0, 0);
      long nowEpoch = toEpoch(now);
      seedFullTables(db, accountId, charA, charB);

      long expA = ContractStore.extend(db, charA, NOBLE_CONTRACT, "NOBLE_MEMBERSHIP", 30L * DAY_SEC, nowEpoch);
      long expB = ContractStore.extend(db, charB, NOBLE_CONTRACT, "NOBLE_MEMBERSHIP", 10L * DAY_SEC, nowEpoch);
      setVipColumns(db, accountId, formatEpoch(expA), "invalid-ts");

      var removedA = ContractStore.transition(db, charA, OP_CONTRACT_REMOVE, NOBLE_CONTRACT, nowEpoch + 10L);
      require(removedA.accepted(), "corrupted direct timestamp does not block revoke");
      assertVipColumns(db, accountId, formatEpoch(expB), "invalid-ts");

      var removedB = ContractStore.transition(db, charB, OP_CONTRACT_REMOVE, NOBLE_CONTRACT, nowEpoch + 20L);
      require(removedB.accepted(), "corrupted direct timestamp clears membership when no contract left");
      assertVipColumns(db, accountId, "", "invalid-ts");
    });
  }

  private static void verifyStartupMigrationAndIdempotentBackfill() throws Exception {
    // Case 1: e2_contracts and game_character exist -> distinguish direct vs contract-covered rows
    withTempDb(db -> {
      LocalDateTime now = LocalDateTime.of(2027, 1, 10, 12, 0, 0);
      long nowEpoch = toEpoch(now);
      String directExpire = now.plusDays(30).format(FMT);
      String contractExpire = now.plusDays(15).format(FMT);
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        seedMinimalLegacyTablesForMigration(st);
        ContractAndLuckyService.ensureSchema(conn);
        st.execute("INSERT INTO game_character(id, account_id, delete_at) VALUES(3001, 2001, NULL),(3002, 2002, NULL)");
        st.execute("INSERT INTO account_vip(account_id, membership_expire) VALUES"
            + "(2001,'" + directExpire + "'),(2002,'" + contractExpire + "')");
        st.execute("INSERT INTO e2_contracts(character_id, contract_id, kind, status, expires_at, updated_at)"
            + " VALUES(3002,'" + NOBLE_CONTRACT + "','NOBLE_MEMBERSHIP','ACTIVE',"
            + toEpoch(now.plusDays(15)) + "," + nowEpoch + ")");
        FeatureStorageLayout.addColumns(conn);
        // Second call must be idempotent
        FeatureStorageLayout.addColumns(conn);
      }
      assertVipColumns(db, 2001L, directExpire, directExpire);
      assertVipColumns(db, 2002L, contractExpire, null);
    });

    // Case 2: e2_contracts missing -> backfill non-empty membership_expire directly
    withTempDb(db -> {
      String directExpire = LocalDateTime.of(2027, 2, 10, 12, 0, 0).format(FMT);
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        seedMinimalLegacyTablesForMigration(st);
        st.execute("INSERT INTO account_vip(account_id, membership_expire) VALUES(2003,'" + directExpire + "'),(2004,'')");
        FeatureStorageLayout.addColumns(conn);
      }
      assertVipColumns(db, 2003L, directExpire, directExpire);
      assertVipColumns(db, 2004L, "", null);
    });
  }

  private static void seedMinimalLegacyTablesForMigration(java.sql.Statement st) throws SQLException {
    st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY)");
    st.execute("CREATE TABLE character_inventory(id INTEGER PRIMARY KEY)");
    st.execute("CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0,"
        + " vip_step INTEGER NOT NULL DEFAULT 1, last_daily_grant TEXT, membership_expire TEXT,"
        + " updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, delete_at TEXT)");
    st.execute("CREATE TABLE character_cash_storage(id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL,"
        + " status TEXT NOT NULL DEFAULT 'STORED')");
    st.execute("CREATE TABLE cash_product(id INTEGER PRIMARY KEY)");
  }

  private static void seedFullTables(Database db, long accountId, long... charIds) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, delete_at TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS account_vip("
          + "account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0,"
          + " vip_step INTEGER NOT NULL DEFAULT 1, last_daily_grant TEXT,"
          + " membership_expire TEXT DEFAULT '', direct_membership_expire TEXT,"
          + " noble_ticket_expire TEXT DEFAULT '', updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      for (long charId : charIds) {
        st.execute("INSERT OR REPLACE INTO game_character(id, account_id, delete_at) VALUES("
            + charId + "," + accountId + ",NULL)");
      }
    }
  }

  private static void setMembershipExpire(Database db, long accountId, String membershipExpire) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("UPDATE account_vip SET membership_expire=? WHERE account_id=?")) {
      ps.setString(1, membershipExpire);
      ps.setLong(2, accountId);
      ps.executeUpdate();
    }
  }

  private static void setVipColumns(
      Database db, long accountId, String membershipExpire, String directExpire) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "INSERT INTO account_vip(account_id, membership_expire, direct_membership_expire)"
                + " VALUES(?,?,?) ON CONFLICT(account_id) DO UPDATE SET"
                + " membership_expire=excluded.membership_expire,"
                + " direct_membership_expire=excluded.direct_membership_expire")) {
      ps.setLong(1, accountId);
      ps.setString(2, membershipExpire);
      ps.setString(3, directExpire);
      ps.executeUpdate();
    }
  }

  private static void assertVipColumns(
      Database db, long accountId, String expectedMembership, String expectedDirect) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT membership_expire, direct_membership_expire FROM account_vip WHERE account_id=?")) {
      ps.setLong(1, accountId);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "account_vip row exists for " + accountId);
        String actualMembership = rs.getString(1);
        String actualDirect = rs.getString(2);
        require(java.util.Objects.equals(expectedMembership, actualMembership),
            "membership_expire expected=" + expectedMembership + " actual=" + actualMembership);
        require(java.util.Objects.equals(expectedDirect, actualDirect),
            "direct_membership_expire expected=" + expectedDirect + " actual=" + actualDirect);
      }
    }
  }

  private static void assertMembershipOnly(Database db, long accountId, String expectedMembership)
      throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT membership_expire FROM account_vip WHERE account_id=?")) {
      ps.setLong(1, accountId);
      try (var rs = ps.executeQuery()) {
        require(rs.next() && java.util.Objects.equals(expectedMembership, rs.getString(1)),
            "legacy membership_expire expected=" + expectedMembership + " actual=" + rs.getString(1));
      }
    }
  }

  private static void assertHasActiveVip(
      Database db, long accountId, LocalDateTime at, boolean expected, String label) throws SQLException {
    try (Connection conn = db.open()) {
      boolean actual = CashShopCatalogPolicy.hasActiveVip(conn, accountId, at);
      require(actual == expected, label + " expected=" + expected + " actual=" + actual);
    }
  }

  private static long toEpoch(LocalDateTime dt) {
    return dt.atZone(DailyGrants.ZONE).toEpochSecond();
  }

  private static String formatEpoch(long epochSec) {
    return Instant.ofEpochSecond(epochSec).atZone(DailyGrants.ZONE).toLocalDateTime().format(FMT);
  }

  @FunctionalInterface
  private interface DbCase {
    void run(Database db) throws Exception;
  }

  private static void withTempDb(DbCase testCase) throws Exception {
    Path file = Files.createTempFile("direct-membership-revoke-", ".db");
    try (var db = new Database(file.toString())) {
      testCase.run(db);
    } finally {
      Files.deleteIfExists(file);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
