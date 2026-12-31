// 【模块职责】验证 L072 公会软删存活判定、孤儿清理、金库分钻拦截与 6 张扩展表级联清理的对抗语义。
// 【上游入口与下游输出】独立 main 入口在临时目录构造合成 SQLite 库调用 L072_GuildLifecycleGuard，不触碰真实存档。
// 【线程模型与不变量】每个场景使用独立临时库并在 finally 清理；全部断言通过时返回退出码 0，否则抛出异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅测试隔离防线类与合成表，不修改既有业务源码或依赖外部测试框架。
package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.jfzr.redteam.guards.L072_GuildLifecycleGuard;

public final class GuildWarBankFuzzTest_PR1317 {
  private GuildWarBankFuzzTest_PR1317() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l072-guild-lifecycle-fuzz-");
    try {
      verifySoftDeletedMasterAndOrphanPrune(workDir.resolve("soft-delete-master.db"));
      verifyDemotedMasterGradeRejected(workDir.resolve("demoted-master.db"));
      verifyTreasuryDistributionAliveCheck(workDir.resolve("treasury-alive.db"));
      verifyExtendedTablesCascadePurge(workDir.resolve("extended-purge.db"));
      verifyPartialAndFallbackExtendedTables(workDir.resolve("extended-fallback.db"));
      verifyLegacySchemaWithoutDeleteAt(workDir.resolve("legacy-no-delete-at.db"));
      verifyBoundaryAndInvalidInputs(workDir.resolve("boundary-inputs.db"));
      System.out.println(
          "L072_GUILD_LIFECYCLE_GUARD_OK: soft-deleted-master, orphan-prune, grade-check, "
              + "treasury-alive, extended-6-tables-purge, legacy-compat, boundary");
    } finally {
      cleanupDirectory(workDir);
    }
  }

  private static void verifySoftDeletedMasterAndOrphanPrune(Path dbPath) throws Exception {
    try (Connection conn = openSqlite(dbPath)) {
      createCoreTablesWithDeleteAt(conn);
      try (Statement st = conn.createStatement()) {
        st.execute("INSERT INTO game_character(id, name, delete_at) VALUES (1, 'DeadMasterNum', 1700000000)");
        st.execute("INSERT INTO game_character(id, name, delete_at) VALUES (2, 'AliveManager', 0)");
        st.execute("INSERT INTO game_character(id, name, delete_at) VALUES (3, 'DeadMemberIso', '2026-12-31T10:00:00')");
        st.execute("INSERT INTO game_character(id, name, delete_at) VALUES (4, 'AliveMemberNull', NULL)");
        st.execute("INSERT INTO game_character(id, name, delete_at) VALUES (5, 'DeadApplicant', 1700000123)");
        st.execute("INSERT INTO game_character(id, name, delete_at) VALUES (6, 'AliveApplicantBlank', '')");
        st.execute("INSERT INTO game_character(id, name, delete_at) VALUES (7, 'OtherGuildDead', 1700000999)");
        st.execute("INSERT INTO game_character(id, name, delete_at) VALUES (8, 'DeadMasterIso', '2026-12-30T08:00:00')");
        st.execute("INSERT INTO game_character(id, name, delete_at) VALUES (9, 'AliveInviteeTwo', NULL)");

        st.execute("INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES (1, 10, 'MASTER', 100)");
        st.execute("INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES (2, 10, 'MANAGER', 110)");
        st.execute("INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES (3, 10, 'NORMAL', 120)");
        st.execute("INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES (4, 10, 'NORMAL', 130)");
        st.execute("INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES (999, 10, 'NORMAL', 140)");
        st.execute("INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES (7, 20, 'NORMAL', 150)");
        st.execute("INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES (8, 30, 'MASTER', 160)");

        st.execute("INSERT INTO guild_application(guild_id, character_id, created_at) VALUES (10, 5, 200)");
        st.execute("INSERT INTO guild_application(guild_id, character_id, created_at) VALUES (10, 6, 201)");
        st.execute("INSERT INTO guild_application(guild_id, character_id, created_at) VALUES (10, 998, 202)");

        st.execute("INSERT INTO guild_invitation(guild_id, character_id, inviter_id, created_at) VALUES (10, 6, 1, 300)");
        st.execute("INSERT INTO guild_invitation(guild_id, character_id, inviter_id, created_at) VALUES (10, 5, 2, 301)");
        st.execute("INSERT INTO guild_invitation(guild_id, character_id, inviter_id, created_at) VALUES (10, 9, 2, 302)");
      }

      require(!L072_GuildLifecycleGuard.hasAliveMaster(conn, 10L, 1L), "数值软删会长必须判定失效");
      require(!L072_GuildLifecycleGuard.hasAliveMaster(conn, 30L, 8L), "ISO 文本软删会长必须判定失效");

      L072_GuildLifecycleGuard.pruneDeadOrphanRows(conn, 10L);

      require(countRows(conn, "SELECT COUNT(*) FROM guild_member WHERE guild_id = 10") == 2, "公会 10 仅应保留 2 名存活成员");
      require(countRows(conn, "SELECT COUNT(*) FROM guild_member WHERE guild_id = 10 AND character_id IN (2, 4)") == 2, "存活副会长与存活成员应被保留");
      require(countRows(conn, "SELECT COUNT(*) FROM guild_member WHERE guild_id = 20 AND character_id = 7") == 1, "其他公会记录不得受影响");
      require(countRows(conn, "SELECT COUNT(*) FROM guild_application WHERE guild_id = 10") == 1, "申请表仅应保留存活申请人");
      require(countRows(conn, "SELECT COUNT(*) FROM guild_invitation WHERE guild_id = 10") == 1, "邀请表应清除软删邀请人或被邀请人");

      try (Statement st = conn.createStatement()) {
        st.execute("UPDATE guild_member SET grade = 'MASTER' WHERE guild_id = 10 AND character_id = 2");
      }
      require(L072_GuildLifecycleGuard.hasAliveMaster(conn, 10L, 2L), "晋升后的存活继任会长必须判定有效");
    }
  }

  private static void verifyDemotedMasterGradeRejected(Path dbPath) throws Exception {
    try (Connection conn = openSqlite(dbPath)) {
      createCoreTablesWithDeleteAt(conn);
      try (Statement st = conn.createStatement()) {
        st.execute("INSERT INTO game_character(id, name, delete_at) VALUES (11, 'DemotedNormal', 0)");
        st.execute("INSERT INTO game_character(id, name, delete_at) VALUES (12, 'DemotedManager', NULL)");
        st.execute("INSERT INTO game_character(id, name, delete_at) VALUES (13, 'TrueMaster', '')");
        st.execute("INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES (11, 50, 'NORMAL', 100)");
        st.execute("INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES (12, 50, 'MANAGER', 101)");
        st.execute("INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES (13, 50, 'MASTER', 102)");
      }
      require(!L072_GuildLifecycleGuard.hasAliveMaster(conn, 50L, 11L), "降级为 NORMAL 的旧会长必须被拒绝");
      require(!L072_GuildLifecycleGuard.hasAliveMaster(conn, 50L, 12L), "MANAGER 职级不得通过 MASTER 校验");
      require(L072_GuildLifecycleGuard.hasAliveMaster(conn, 50L, 13L), "存活的 MASTER 职级应通过校验");
    }
  }

  private static void verifyTreasuryDistributionAliveCheck(Path dbPath) throws Exception {
    try (Connection conn = openSqlite(dbPath)) {
      createCoreTablesWithDeleteAt(conn);
      try (Statement st = conn.createStatement()) {
        st.execute("INSERT INTO game_character(id, name, delete_at) VALUES (21, 'AliveZero', 0)");
        st.execute("INSERT INTO game_character(id, name, delete_at) VALUES (22, 'AliveNull', NULL)");
        st.execute("INSERT INTO game_character(id, name, delete_at) VALUES (23, 'AliveBlank', '')");
        st.execute("INSERT INTO game_character(id, name, delete_at) VALUES (24, 'SoftDeletedNum', 1700005555)");
        st.execute("INSERT INTO game_character(id, name, delete_at) VALUES (25, 'SoftDeletedIso', '2026-12-31T23:59:59')");
        st.execute("INSERT INTO game_character(id, name, delete_at) VALUES (26, 'OtherGuildAlive', 0)");

        st.execute("INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES (21, 70, 'NORMAL', 10)");
        st.execute("INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES (22, 70, 'NORMAL', 11)");
        st.execute("INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES (23, 70, 'NORMAL', 12)");
        st.execute("INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES (24, 70, 'NORMAL', 13)");
        st.execute("INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES (25, 70, 'NORMAL', 14)");
        st.execute("INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES (26, 71, 'NORMAL', 15)");
      }
      require(L072_GuildLifecycleGuard.isAliveGuildMember(conn, 70, 21), "delete_at=0 成员应允许分钻");
      require(L072_GuildLifecycleGuard.isAliveGuildMember(conn, 70, 22), "delete_at=NULL 成员应允许分钻");
      require(L072_GuildLifecycleGuard.isAliveGuildMember(conn, 70, 23), "delete_at='' 成员应允许分钻");
      require(!L072_GuildLifecycleGuard.isAliveGuildMember(conn, 70, 24), "数值软删成员必须拦截分钻");
      require(!L072_GuildLifecycleGuard.isAliveGuildMember(conn, 70, 25), "ISO 软删成员必须拦截分钻");
      require(!L072_GuildLifecycleGuard.isAliveGuildMember(conn, 70, 26), "他会存活成员不得通过本会分钻校验");
      require(!L072_GuildLifecycleGuard.isAliveGuildMember(conn, 70, 9999), "不存在角色不得通过分钻校验");
    }
  }

  private static void verifyExtendedTablesCascadePurge(Path dbPath) throws Exception {
    try (Connection conn = openSqlite(dbPath)) {
      createExtendedGuildTables(conn, true);
      try (Statement st = conn.createStatement()) {
        st.execute("INSERT INTO guild_management_authority(guild_id, authority_key, granted_mask, updated_at) VALUES (100, 'DISTRIBUTE_DIA', 1, 1)");
        st.execute("INSERT INTO guild_management_authority(guild_id, authority_key, granted_mask, updated_at) VALUES (200, 'DISTRIBUTE_DIA', 1, 1)");
        st.execute("INSERT INTO guild_treasury_dia(guild_id, balance, updated_at) VALUES (100, 5000, 1)");
        st.execute("INSERT INTO guild_treasury_dia(guild_id, balance, updated_at) VALUES (200, 9000, 1)");
        st.execute("INSERT INTO guild_siege_zone(zone_id, owner_guild_id, occupied_at, state) VALUES (1, 100, 1, 'OCCUPIED')");
        st.execute("INSERT INTO guild_siege_zone(zone_id, owner_guild_id, occupied_at, state) VALUES (2, 200, 1, 'OCCUPIED')");
        st.execute("INSERT INTO guild_siege_stats(guild_id, point) VALUES (100, 300)");
        st.execute("INSERT INTO guild_siege_stats(guild_id, point) VALUES (200, 400)");
        st.execute("INSERT INTO guild_siege_bid(cycle_key, zone_id, guild_id, bid_point, updated_at) VALUES ('2026W52', 1, 100, 50, 1)");
        st.execute("INSERT INTO guild_siege_bid(cycle_key, zone_id, guild_id, bid_point, updated_at) VALUES ('2026W52', 1, 200, 80, 1)");
        st.execute("INSERT INTO guild_boss_spawn(guild_id, stage_level) VALUES (100, 2)");
        st.execute("INSERT INTO guild_boss_spawn(guild_id, stage_level) VALUES (200, 3)");
      }

      L072_GuildLifecycleGuard.purgeExtendedGuildTables(conn, 100L);

      List<String[]> checks =
          List.of(
              new String[] {"guild_management_authority", "guild_id"},
              new String[] {"guild_treasury_dia", "guild_id"},
              new String[] {"guild_siege_zone", "owner_guild_id"},
              new String[] {"guild_siege_stats", "guild_id"},
              new String[] {"guild_siege_bid", "guild_id"},
              new String[] {"guild_boss_spawn", "guild_id"});
      for (String[] pair : checks) {
        int targetCount = countRows(conn, "SELECT COUNT(*) FROM " + pair[0] + " WHERE " + pair[1] + " = 100");
        int otherCount = countRows(conn, "SELECT COUNT(*) FROM " + pair[0] + " WHERE " + pair[1] + " = 200");
        require(targetCount == 0, "解散清理后目标公会行必须归零: " + pair[0]);
        require(otherCount == 1, "解散清理不得误删其他公会行: " + pair[0]);
      }
    }
  }

  private static void verifyPartialAndFallbackExtendedTables(Path dbPath) throws Exception {
    try (Connection conn = openSqlite(dbPath)) {
      try (Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE guild_treasury_dia(guild_id INTEGER PRIMARY KEY, balance INTEGER NOT NULL, updated_at INTEGER NOT NULL)");
        st.execute("CREATE TABLE guild_siege_zone(zone_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL)");
        st.execute("INSERT INTO guild_treasury_dia(guild_id, balance, updated_at) VALUES (300, 100, 1)");
        st.execute("INSERT INTO guild_siege_zone(zone_id, guild_id) VALUES (9, 300)");
      }
      L072_GuildLifecycleGuard.purgeExtendedGuildTables(conn, 300L);
      require(countRows(conn, "SELECT COUNT(*) FROM guild_treasury_dia WHERE guild_id = 300") == 0, "部分建表场景应正常清理已存在表");
      require(countRows(conn, "SELECT COUNT(*) FROM guild_siege_zone WHERE guild_id = 300") == 0, "guild_siege_zone 使用 guild_id 列时也应兼容清理");
    }
  }

  private static void verifyLegacySchemaWithoutDeleteAt(Path dbPath) throws Exception {
    try (Connection conn = openSqlite(dbPath)) {
      try (Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT NOT NULL)");
        st.execute("CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, grade TEXT NOT NULL, joined_at INTEGER NOT NULL)");
        st.execute("INSERT INTO game_character(id, name) VALUES (1, 'LegacyMaster')");
        st.execute("INSERT INTO game_character(id, name) VALUES (2, 'LegacyMember')");
        st.execute("INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES (1, 80, 'MASTER', 10)");
        st.execute("INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES (2, 80, 'NORMAL', 11)");
        st.execute("INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES (999, 80, 'NORMAL', 12)");
      }
      require(L072_GuildLifecycleGuard.hasAliveMaster(conn, 80L, 1L), "无 delete_at 旧库应兼容判定有效会长");
      require(!L072_GuildLifecycleGuard.hasAliveMaster(conn, 80L, 2L), "无 delete_at 旧库仍须校验 MASTER 职级");
      require(L072_GuildLifecycleGuard.isAliveGuildMember(conn, 80, 2), "无 delete_at 旧库应兼容判定成员存活");
      require(!L072_GuildLifecycleGuard.isAliveGuildMember(conn, 80, 999), "无 delete_at 旧库应拒绝不存在角色");
      L072_GuildLifecycleGuard.pruneDeadOrphanRows(conn, 80L);
      require(countRows(conn, "SELECT COUNT(*) FROM guild_member WHERE guild_id = 80") == 2, "无 delete_at 旧库应仅回收物理不存在孤儿行");
    }
  }

  private static void verifyBoundaryAndInvalidInputs(Path dbPath) throws Exception {
    require(!L072_GuildLifecycleGuard.hasAliveMaster(null, 1L, 1L), "空连接应返回 false");
    require(!L072_GuildLifecycleGuard.isAliveGuildMember(null, 1, 1), "空连接应返回 false");
    L072_GuildLifecycleGuard.pruneDeadOrphanRows(null, 1L);
    L072_GuildLifecycleGuard.purgeExtendedGuildTables(null, 1L);

    try (Connection conn = openSqlite(dbPath)) {
      require(!L072_GuildLifecycleGuard.hasAliveMaster(conn, 0L, 1L), "非法 guildId 应返回 false");
      require(!L072_GuildLifecycleGuard.hasAliveMaster(conn, 1L, 0L), "非法 masterId 应返回 false");
      require(!L072_GuildLifecycleGuard.isAliveGuildMember(conn, 0, 1), "非法 guildId 应返回 false");
      require(!L072_GuildLifecycleGuard.isAliveGuildMember(conn, 1, -5), "非法 targetCharacterId 应返回 false");
      L072_GuildLifecycleGuard.pruneDeadOrphanRows(conn, 1L);
      L072_GuildLifecycleGuard.purgeExtendedGuildTables(conn, 1L);
    }
  }

  private static void createCoreTablesWithDeleteAt(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT NOT NULL, delete_at)");
      st.execute("CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, grade TEXT NOT NULL, joined_at INTEGER NOT NULL)");
      st.execute("CREATE TABLE guild_application(guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY(guild_id, character_id))");
      st.execute("CREATE TABLE guild_invitation(guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, inviter_id INTEGER NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY(guild_id, character_id))");
    }
  }

  private static void createExtendedGuildTables(Connection conn, boolean useOwnerGuildId)
      throws SQLException {
    String zoneColumn = useOwnerGuildId ? "owner_guild_id" : "guild_id";
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE guild_management_authority(guild_id INTEGER NOT NULL, authority_key TEXT NOT NULL, granted_mask INTEGER NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(guild_id, authority_key))");
      st.execute("CREATE TABLE guild_treasury_dia(guild_id INTEGER PRIMARY KEY, balance INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL)");
      st.execute("CREATE TABLE guild_siege_zone(zone_id INTEGER PRIMARY KEY, " + zoneColumn + " INTEGER NOT NULL, occupied_at INTEGER NOT NULL, state TEXT NOT NULL)");
      st.execute("CREATE TABLE guild_siege_stats(guild_id INTEGER PRIMARY KEY, point INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE guild_siege_bid(cycle_key TEXT NOT NULL, zone_id INTEGER NOT NULL, guild_id INTEGER NOT NULL, bid_point INTEGER NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(cycle_key, zone_id, guild_id))");
      st.execute("CREATE TABLE guild_boss_spawn(guild_id INTEGER PRIMARY KEY, stage_level INTEGER NOT NULL DEFAULT 1)");
    }
  }

  private static Connection openSqlite(Path dbPath) throws SQLException {
    return DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
  }

  private static int countRows(Connection conn, String sql) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
  }

  private static void cleanupDirectory(Path dir) {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream
          .sorted((a, b) -> b.compareTo(a))
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  throw new IllegalStateException("清理临时目录失败: " + path, ignored);
                }
              });
    } catch (Exception failure) {
      throw new IllegalStateException("遍历临时目录失败: " + dir, failure);
    }
  }
}
