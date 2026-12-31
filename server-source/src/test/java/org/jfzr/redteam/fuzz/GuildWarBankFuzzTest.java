// 【模块职责】针对 L072 公会招募 RBAC 防御胶囊执行正反边界断言与确定性对抗模糊测试。
// 【上游入口与下游输出】直接调用 L072_GuildAuthorityGuard，使用隔离的 SQLite 内存库验证权限掩码与白名单契约。
// 【线程模型与不变量】单线程隔离内存库运行，不触碰任何持久化存档或既有业务表；任一断言失败立即抛出 AssertionError。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整公会权限键白名单或掩码语义后运行本测试确认全部正反断言通过。
package org.jfzr.redteam.fuzz;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Random;
import org.jfzr.redteam.guards.L072_GuildAuthorityGuard;

public final class GuildWarBankFuzzTest {
  private static final String DDL_AUTHORITY_TABLE =
      "CREATE TABLE IF NOT EXISTS guild_management_authority ("
          + "guild_id INTEGER NOT NULL, authority_key TEXT NOT NULL, "
          + "granted_mask INTEGER NOT NULL, updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY(guild_id, authority_key))";

  private static final String SQL_UPSERT_AUTHORITY =
      "INSERT INTO guild_management_authority(guild_id, authority_key, granted_mask, updated_at) "
          + "VALUES(?, ?, ?, ?) ON CONFLICT(guild_id, authority_key) "
          + "DO UPDATE SET granted_mask=excluded.granted_mask, updated_at=excluded.updated_at";

  private static final int FUZZ_ITERATIONS = 2048;

  private GuildWarBankFuzzTest() {}

  public static void main(String[] args) throws Exception {
    verifyMissingTableDefaults();
    verifyMissingRowDefaults();
    verifyRevokedManagerBlocked();
    verifyNormalGrantedRecruit();
    verifyGuildAndKeyIsolation();
    verifyConnectionAndInputGuards();
    verifyWhitelistAndMaskBoundaries();
    verifyDeterministicFuzzValidateEntries();
    verifyDeterministicFuzzRecruitMatrix();
    System.out.println("L072_GUILD_AUTHORITY_FUZZ_PASS: 全部正反用例与确定性模糊断言通过");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
  }

  private static Connection openMemorySqlite() throws SQLException {
    return DriverManager.getConnection("jdbc:sqlite::memory:");
  }

  private static void createAuthorityTable(Connection connection) throws SQLException {
    try (Statement stmt = connection.createStatement()) {
      stmt.execute(DDL_AUTHORITY_TABLE);
    }
  }

  private static void upsertAuthority(
      Connection connection, long guildId, String authorityKey, int grantedMask)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(SQL_UPSERT_AUTHORITY)) {
      ps.setLong(1, guildId);
      ps.setString(2, authorityKey);
      ps.setInt(3, grantedMask);
      ps.setLong(4, 1700000000000L);
      ps.executeUpdate();
    }
  }

  private static void verifyMissingTableDefaults() throws SQLException {
    try (Connection conn = openMemorySqlite()) {
      assertBoth(conn, 101L, "MASTER", true, "无表时 MASTER 应恒放行");
      assertBoth(conn, 101L, "MANAGER", true, "无表时 MANAGER 应沿用 defaultManagerAllowed=true");
      assertBoth(conn, 101L, "NORMAL", false, "无表时 NORMAL 不应具备招募与查看权限");
      assertBoth(conn, 101L, "GUEST", false, "无表时未知职级应被拒绝");
      assertBoth(conn, 101L, "", false, "无表时空职级应被拒绝");
      assertBoth(conn, 101L, null, false, "无表时 null 职级应被拒绝");
    }
  }

  private static void verifyMissingRowDefaults() throws SQLException {
    try (Connection conn = openMemorySqlite()) {
      createAuthorityTable(conn);
      assertBoth(conn, 201L, "MASTER", true, "无配置行时 MASTER 应恒放行");
      assertBoth(conn, 201L, "MANAGER", true, "无配置行时 MANAGER 应默认获准招募");
      assertBoth(conn, 201L, "NORMAL", false, "无配置行时 NORMAL 应被拒绝");
    }
  }

  private static void verifyRevokedManagerBlocked() throws SQLException {
    try (Connection conn = openMemorySqlite()) {
      createAuthorityTable(conn);
      upsertAuthority(conn, 301L, "RECRUIT", 0);
      assertBoth(conn, 301L, "MASTER", true, "granted_mask=0 时 MASTER 仍恒放行");
      assertBoth(conn, 301L, "MANAGER", false, "撤销副会长 RECRUIT 掩码(0)后应同时拦截招募与申请人查看");
      assertBoth(conn, 301L, "NORMAL", false, "granted_mask=0 时 NORMAL 应被拒绝");

      upsertAuthority(conn, 301L, "RECRUIT", L072_GuildAuthorityGuard.AUTH_MASK_MASTER);
      assertBoth(conn, 301L, "MASTER", true, "仅保留 MASTER 位(1)时 MASTER 放行");
      assertBoth(conn, 301L, "MANAGER", false, "仅保留 MASTER 位(1)时副会长应被拦截");
      assertBoth(conn, 301L, "NORMAL", false, "仅保留 MASTER 位(1)时普通成员应被拦截");
    }
  }

  private static void verifyNormalGrantedRecruit() throws SQLException {
    try (Connection conn = openMemorySqlite()) {
      createAuthorityTable(conn);
      upsertAuthority(conn, 401L, "RECRUIT", 6);
      assertBoth(conn, 401L, "MASTER", true, "granted_mask=6 时 MASTER 放行");
      assertBoth(conn, 401L, "MANAGER", true, "granted_mask=6 时 MANAGER 放行");
      assertBoth(conn, 401L, "NORMAL", true, "granted_mask=6 时 NORMAL 应同时获准招募与查看申请人");

      upsertAuthority(conn, 401L, "RECRUIT", L072_GuildAuthorityGuard.AUTH_MASK_NORMAL);
      assertBoth(conn, 401L, "MASTER", true, "granted_mask=4 时 MASTER 放行");
      assertBoth(conn, 401L, "MANAGER", false, "granted_mask=4 时未勾选 MANAGER 位应拦截副会长");
      assertBoth(conn, 401L, "NORMAL", true, "granted_mask=4 时 NORMAL 应获准招募与查看申请人");
    }
  }

  private static void verifyGuildAndKeyIsolation() throws SQLException {
    try (Connection conn = openMemorySqlite()) {
      createAuthorityTable(conn);
      upsertAuthority(conn, 501L, "RECRUIT", 0);
      upsertAuthority(conn, 502L, "KICK", 0);

      assertBoth(conn, 501L, "MANAGER", false, "公会 501 撤销 RECRUIT 后副会长应被拒");
      assertBoth(conn, 502L, "MANAGER", true, "公会 502 仅配置 KICK=0 不应影响 RECRUIT 默认放行");
      assertBoth(conn, 502L, "NORMAL", false, "公会 502 无 RECRUIT 行时 NORMAL 仍应被拒");
    }
  }

  private static void verifyConnectionAndInputGuards() throws SQLException {
    check(L072_GuildAuthorityGuard.canRecruit(null, 1L, "MASTER"), "MASTER 应恒放行");
    check(!L072_GuildAuthorityGuard.canRecruit(null, 1L, "MANAGER"), "空连接不应放行 MANAGER");
    check(!L072_GuildAuthorityGuard.canViewApplicants(null, 1L, "NORMAL"), "空连接不应放行 NORMAL");
    try (Connection conn = openMemorySqlite()) {
      createAuthorityTable(conn);
      assertBoth(conn, 0L, "MANAGER", false, "guildId=0 应拒绝非 MASTER");
      assertBoth(conn, -7L, "MANAGER", false, "负数 guildId 应拒绝非 MASTER");
    }
  }

  private static void verifyWhitelistAndMaskBoundaries() {
    int[] invalidKeys = {0, -1, -999, Integer.MIN_VALUE, 8, 9, 99999, Integer.MAX_VALUE};
    for (int badKey : invalidKeys) {
      check(
          !L072_GuildAuthorityGuard.validateAuthorityEntry(badKey, 2),
          "非法 keyId=" + badKey + " 必须被拒绝");
    }

    int[] unrestrictedKeys = {
      L072_GuildAuthorityGuard.AUTH_KEY_KICK,
      L072_GuildAuthorityGuard.AUTH_KEY_NOTICE,
      L072_GuildAuthorityGuard.AUTH_KEY_PROMOTION,
      L072_GuildAuthorityGuard.AUTH_KEY_RECRUIT,
      L072_GuildAuthorityGuard.AUTH_KEY_MEMO
    };
    for (int key : unrestrictedKeys) {
      for (int mask = 0; mask <= 7; mask++) {
        check(
            L072_GuildAuthorityGuard.validateAuthorityEntry(key, mask),
            "合法白名单键 keyId=" + key + ", mask=" + mask + " 应放行");
      }
    }

    int[] normalRestrictedKeys = {
      L072_GuildAuthorityGuard.AUTH_KEY_SIEGE,
      L072_GuildAuthorityGuard.AUTH_KEY_DISTRIBUTE_DIA
    };
    for (int key : normalRestrictedKeys) {
      for (int mask = 0; mask <= 3; mask++) {
        check(
            L072_GuildAuthorityGuard.validateAuthorityEntry(key, mask),
            "受限键 keyId=" + key + " 不含 NORMAL 位 mask=" + mask + " 应放行");
      }
      for (int mask = 4; mask <= 7; mask++) {
        check(
            !L072_GuildAuthorityGuard.validateAuthorityEntry(key, mask),
            "受限键 keyId=" + key + " 携带 NORMAL 位 mask=" + mask + " 必须被拒绝");
      }
    }

    int[] invalidMasks = {-1, -4, Integer.MIN_VALUE, 8, 15, 16, 0xFF, Integer.MAX_VALUE};
    for (int key = 1; key <= 7; key++) {
      for (int badMask : invalidMasks) {
        check(
            !L072_GuildAuthorityGuard.validateAuthorityEntry(key, badMask),
            "非法掩码 keyId=" + key + ", mask=" + badMask + " 必须被拒绝");
      }
    }
  }

  private static void verifyDeterministicFuzzValidateEntries() {
    Random rng = new Random(0x4C303732L);
    for (int i = 0; i < FUZZ_ITERATIONS; i++) {
      int keyId = pickFuzzInt(rng, -4, 16);
      int mask = pickFuzzInt(rng, -4, 32);
      boolean actual = L072_GuildAuthorityGuard.validateAuthorityEntry(keyId, mask);
      boolean expected = expectedValidate(keyId, mask);
      check(
          actual == expected,
          "模糊校验不一致 keyId=" + keyId + ", mask=" + mask + ", expected=" + expected);
    }
  }

  private static void verifyDeterministicFuzzRecruitMatrix() throws SQLException {
    Random rng = new Random(0x4C303733L);
    String[] grades = {"MASTER", "MANAGER", "NORMAL", "UNKNOWN"};
    try (Connection conn = openMemorySqlite()) {
      createAuthorityTable(conn);
      for (int i = 0; i < 256; i++) {
        long guildId = 1000L + (i % 16);
        int mask = rng.nextInt(8);
        upsertAuthority(conn, guildId, "RECRUIT", mask);
        for (String grade : grades) {
          boolean expected = expectedRecruit(grade, mask);
          assertBoth(
              conn,
              guildId,
              grade,
              expected,
              "模糊矩阵断言失败 guild=" + guildId + ", grade=" + grade + ", mask=" + mask);
        }
      }
    }
  }

  private static void assertBoth(
      Connection conn, long guildId, String grade, boolean expected, String message)
      throws SQLException {
    boolean recruit = L072_GuildAuthorityGuard.canRecruit(conn, guildId, grade);
    boolean view = L072_GuildAuthorityGuard.canViewApplicants(conn, guildId, grade);
    check(recruit == expected, message + " (canRecruit=" + recruit + ")");
    check(view == expected, message + " (canViewApplicants=" + view + ")");
  }

  private static int pickFuzzInt(Random rng, int minBound, int maxBound) {
    int mode = rng.nextInt(5);
    if (mode == 0) {
      return Integer.MIN_VALUE;
    }
    if (mode == 1) {
      return Integer.MAX_VALUE;
    }
    if (mode == 2) {
      return rng.nextInt();
    }
    return minBound + rng.nextInt(maxBound - minBound + 1);
  }

  private static boolean expectedValidate(int keyId, int mask) {
    if (keyId < 1 || keyId > 7) {
      return false;
    }
    if (mask < 0 || mask > 7) {
      return false;
    }
    if ((keyId == 5 || keyId == 6) && (mask & 4) != 0) {
      return false;
    }
    return true;
  }

  private static boolean expectedRecruit(String grade, int mask) {
    if ("MASTER".equals(grade)) {
      return true;
    }
    if ("MANAGER".equals(grade)) {
      return (mask & 2) != 0;
    }
    if ("NORMAL".equals(grade)) {
      return (mask & 4) != 0;
    }
    return false;
  }
}
