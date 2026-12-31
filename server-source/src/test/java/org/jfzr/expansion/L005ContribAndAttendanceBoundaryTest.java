// 【模块职责】验证 L005 公会贡献度排行 0xB263 回包、账号级防刷签到护栏与东八区跨日/跨周边界。
// 【上游入口与下游输出】独立创建临时 SQLite 夹具库，直接驱动 L005GuildContributionHandler 与 L005GuildAttendanceGuard 断言全链路不变量。
// 【线程模型与不变量】每个用例使用独立临时目录并在 finally 清理；固定 Instant 时刻避免墙钟抖动。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Comparator;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l005.L005GuildAttendanceGuard;
import org.jfzr.expansion.l005.L005GuildAttendanceGuard.AttendanceResult;
import org.jfzr.expansion.l005.L005GuildContributionHandler;
import org.jfzr.expansion.l005.L005GuildContributionHandler.ContributionRankEntry;
import org.jfzr.expansion.l005.L005GuildContributionHandler.ContributionRankSnapshot;
import org.jfzr.expansion.l005.L005GuildContributionHandler.ContributionRecordResult;
import org.jfzr.feature.DailyGrants;
import org.jfzr.protocol.Packet;

public final class L005ContribAndAttendanceBoundaryTest {
  // 东八区 2026-12-24（周四）05:59:59 与 06:00:00
  private static final Instant SHANGHAI_THU_0559 = Instant.parse("2026-12-23T21:59:59Z");
  private static final Instant SHANGHAI_THU_0600 = Instant.parse("2026-12-23T22:00:00Z");
  // 东八区 2026-12-25（周五）05:59:59 与 06:00:00
  private static final Instant SHANGHAI_FRI_0559 = Instant.parse("2026-12-24T21:59:59Z");
  private static final Instant SHANGHAI_FRI_0600 = Instant.parse("2026-12-24T22:00:00Z");

  private L005ContribAndAttendanceBoundaryTest() {}

  public static void main(String[] args) throws Exception {
    testContributionRankReplyAndSorting();
    testContributionRankLimitCap();
    testLeaveAndRejoinReplayGuard();
    testSameAccountAltDeleteRecreateGuard();
    testShanghaiDayAndThursdayWeekBoundaries();
    System.out.println("L005ContribAndAttendanceBoundaryTest: 全部 5 项边界测试通过");
  }

  private static void testContributionRankReplyAndSorting() throws Exception {
    Path home = Files.createTempDirectory("l005-contrib-rank-");
    try (Database db = openFixtureDb(home)) {
      initSchema(db);
      seedGuild(db, 100L, "StarGuild", 0);
      seedCharacter(db, 1001L, 1L, "Alpha");
      seedCharacter(db, 1002L, 2L, "Beta");
      seedCharacter(db, 1003L, 3L, "Gamma");
      seedCharacter(db, 1004L, 4L, "NoGuildRole");
      seedMember(db, 1001L, 100L, 500L);
      seedMember(db, 1002L, 100L, 200L);
      seedMember(db, 1003L, 100L, 300L);

      // 非法记账：账号与角色不匹配、非正数增量、未入会角色均应拒绝
      ContributionRecordResult badAccount =
          L005GuildContributionHandler.recordContribution(db, 999L, 1001L, 50L, SHANGHAI_THU_0600);
      check(!badAccount.accepted(), "跨账号冒充记账应被拒绝");
      ContributionRecordResult badDelta =
          L005GuildContributionHandler.recordContribution(db, 1L, 1001L, 0L, SHANGHAI_THU_0600);
      check(!badDelta.accepted(), "零或负数贡献增量应被拒绝");
      ContributionRecordResult noGuildRec =
          L005GuildContributionHandler.recordContribution(db, 4L, 1004L, 20L, SHANGHAI_THU_0600);
      check(!noGuildRec.accepted(), "未入会角色记账应被拒绝");

      // 合法记账：Beta 周贡献 150（总 350），Alpha 周贡献 100（总 600），Gamma 周贡献 100（总 400）
      check(
          L005GuildContributionHandler.recordContribution(db, 2L, 1002L, 150L, SHANGHAI_THU_0600)
              .accepted(),
          "Beta 记账应成功");
      check(
          L005GuildContributionHandler.recordContribution(db, 1L, 1001L, 100L, SHANGHAI_THU_0600)
              .accepted(),
          "Alpha 记账应成功");
      check(
          L005GuildContributionHandler.recordContribution(db, 3L, 1003L, 100L, SHANGHAI_THU_0600)
              .accepted(),
          "Gamma 记账应成功");

      Packet reply = L005GuildContributionHandler.handleContributionRank(db, 1001L, SHANGHAI_THU_0600);
      check(reply.opcode() == L005GuildContributionHandler.OP_NOTICE_GUILD_CONTRIBUTION, "回包 opcode 应为 0xBE91");
      check(reply.bodyLength() > 0, "0xB263 回包体不可为空");

      ContributionRankSnapshot decoded = L005GuildContributionHandler.decodeReply(reply);
      check(decoded.resultCode() == L005GuildContributionHandler.RESULT_OK, "有公会查询 Result 应为 0");
      check(decoded.guildId() == 100L, "公会 ID 应匹配");
      check(decoded.weekKey().equals("2026-12-24"), "业务周键应为 2026-12-24");
      check(decoded.entries().size() == 3, "应返回全部 3 名成员");
      // 排序：Beta(150,350) -> Alpha(100,600) -> Gamma(100,400)
      ContributionRankEntry r1 = decoded.entries().get(0);
      ContributionRankEntry r2 = decoded.entries().get(1);
      ContributionRankEntry r3 = decoded.entries().get(2);
      check(r1.characterId() == 1002L && r1.rank() == 1 && r1.weeklyPoint() == 150L, "第 1 名应为 Beta");
      check(r2.characterId() == 1001L && r2.rank() == 2 && r2.totalContribution() == 600L, "第 2 名应为 Alpha");
      check(r3.characterId() == 1003L && r3.rank() == 3 && r3.totalContribution() == 400L, "第 3 名应为 Gamma");
      check(decoded.myRank() == 2 && decoded.myWeeklyPoint() == 100L && decoded.myTotalContribution() == 600L,
          "自身排名与贡献统计应准确");

      // 无公会查询返回 RESULT_NO_GUILD 且不抛异常
      ContributionRankSnapshot noGuildSnap =
          L005GuildContributionHandler.decodeReply(
              L005GuildContributionHandler.handleContributionRank(db, 1004L, SHANGHAI_THU_0600));
      check(noGuildSnap.resultCode() == L005GuildContributionHandler.RESULT_NO_GUILD, "无公会应返回 RESULT_NO_GUILD");
      check(noGuildSnap.entries().isEmpty(), "无公会回包成员列表应为空");
    } finally {
      removeFixture(home);
    }
  }

  private static void testContributionRankLimitCap() throws Exception {
    Path home = Files.createTempDirectory("l005-contrib-cap-");
    try (Database db = openFixtureDb(home)) {
      initSchema(db);
      seedGuild(db, 200L, "MegaGuild", 0);
      for (int i = 1; i <= 115; i++) {
        seedCharacter(db, 2000L + i, 2000L + i, "Member" + i);
        seedMember(db, 2000L + i, 200L, i * 10L);
      }
      Packet reply = L005GuildContributionHandler.handleContributionRank(db, 2001L, SHANGHAI_THU_0600);
      ContributionRankSnapshot decoded = L005GuildContributionHandler.decodeReply(reply);
      check(decoded.entries().size() == L005GuildContributionHandler.MAX_RANK_LIMIT, "回包条目应受 100 条安全上限保护");
      check(decoded.entries().get(0).characterId() == 2115L, "最高累计贡献成员应排在首位");
    } finally {
      removeFixture(home);
    }
  }

  private static void testLeaveAndRejoinReplayGuard() throws Exception {
    Path home = Files.createTempDirectory("l005-rejoin-guard-");
    try (Database db = openFixtureDb(home)) {
      initSchema(db);
      seedGuild(db, 300L, "GuardGuild", 0);
      seedCharacter(db, 3001L, 30L, "MainChar");
      seedMember(db, 3001L, 300L, 0L);

      AttendanceResult first = L005GuildAttendanceGuard.tryAttend(db, 3001L, SHANGHAI_THU_0600, 25);
      check(first.granted() && first.xpDelta() == 25, "首次签到应成功并加 25 经验");
      check(readGuildXp(db, 300L) == 25, "首次签到后公会经验应为 25");

      // 模拟同角色退会后重新入会
      execSql(db, "DELETE FROM guild_member WHERE character_id = 3001");
      seedMember(db, 3001L, 300L, 0L);

      AttendanceResult replay = L005GuildAttendanceGuard.tryAttend(db, 3001L, SHANGHAI_THU_0600, 25);
      check(!replay.granted() && replay.xpDelta() == 0, "同角色退会重进同日重放应被拦截");
      check(readGuildXp(db, 300L) == 25, "退会重进后公会经验不得重复增长");
    } finally {
      removeFixture(home);
    }
  }

  private static void testSameAccountAltDeleteRecreateGuard() throws Exception {
    Path home = Files.createTempDirectory("l005-alt-farm-guard-");
    try (Database db = openFixtureDb(home)) {
      initSchema(db);
      seedGuild(db, 400L, "AntiFarmGuild", 0);
      seedCharacter(db, 4001L, 40L, "AltOne");
      seedMember(db, 4001L, 400L, 0L);

      AttendanceResult alt1 = L005GuildAttendanceGuard.tryAttend(db, 4001L, SHANGHAI_THU_0600, 30);
      check(alt1.granted() && readGuildXp(db, 400L) == 30, "账号 40 首个小号签到应成功");

      // 攻击者物理删除小号 AltOne（触发旧表 p3_guild_attendance 级联删除）并新建同账号小号 AltTwo 入会
      execSql(db, "DELETE FROM guild_member WHERE character_id = 4001");
      execSql(db, "DELETE FROM game_character WHERE id = 4001");
      seedCharacter(db, 4002L, 40L, "AltTwo");
      seedMember(db, 4002L, 400L, 0L);

      AttendanceResult alt2 = L005GuildAttendanceGuard.tryAttend(db, 4002L, SHANGHAI_THU_0600, 30);
      check(!alt2.granted() && alt2.xpDelta() == 0, "同账号删号重建小号应被账号级护栏拦截");
      check(readGuildXp(db, 400L) == 30, "同账号小号删建后公会经验不得增加");

      // 软删除 AltTwo 并建 AltThree 同样拦截
      execSql(db, "UPDATE game_character SET delete_at = '2026-12-24 07:00:00' WHERE id = 4002");
      seedCharacter(db, 4003L, 40L, "AltThree");
      seedMember(db, 4003L, 400L, 0L);
      AttendanceResult alt3 = L005GuildAttendanceGuard.tryAttend(db, 4003L, SHANGHAI_THU_0600, 30);
      check(!alt3.granted() && readGuildXp(db, 400L) == 30, "软删重建第 3 个小号同样应被拦截");

      // 不同账号 41 的正常角色加入同一公会应可正常签到
      seedCharacter(db, 4101L, 41L, "NormalMember");
      seedMember(db, 4101L, 400L, 0L);
      AttendanceResult otherAccount =
          L005GuildAttendanceGuard.tryAttend(db, 4101L, SHANGHAI_THU_0600, 30);
      check(otherAccount.granted() && readGuildXp(db, 400L) == 60, "不同账号正常成员应可获得当日签到经验");
    } finally {
      removeFixture(home);
    }
  }

  private static void testShanghaiDayAndThursdayWeekBoundaries() throws Exception {
    Path home = Files.createTempDirectory("l005-clock-boundary-");
    try (Database db = openFixtureDb(home)) {
      initSchema(db);
      seedGuild(db, 500L, "ClockGuild", 0);
      seedCharacter(db, 5001L, 50L, "OnlineHero");
      seedMember(db, 5001L, 500L, 0L);

      // 1) 校验周四 05:59:59 -> 06:00:00 业务日与业务周键与 DailyGrants 100% 一致
      LocalDate expectedDayBefore = DailyGrants.businessDay(SHANGHAI_THU_0559);
      LocalDate expectedDayAfter = DailyGrants.businessDay(SHANGHAI_THU_0600);
      LocalDate expectedWeekBefore = DailyGrants.businessWeek(SHANGHAI_THU_0559);
      LocalDate expectedWeekAfter = DailyGrants.businessWeek(SHANGHAI_THU_0600);
      check(expectedDayBefore.toString().equals("2026-12-23"), "周四 05:59 业务日应为 2026-12-23");
      check(expectedDayAfter.toString().equals("2026-12-24"), "周四 06:00 业务日应切至 2026-12-24");
      check(expectedWeekBefore.toString().equals("2026-12-17"), "周四 05:59 业务周应为 2026-12-17");
      check(expectedWeekAfter.toString().equals("2026-12-24"), "周四 06:00 业务周应切至 2026-12-24");
      check(
          L005GuildAttendanceGuard.businessWeekKey(SHANGHAI_THU_0559)
              .equals(expectedWeekBefore.toString()),
          "周四 05:59 周键必须与 DailyGrants.businessWeek 一致");
      check(
          L005GuildAttendanceGuard.businessWeekKey(SHANGHAI_THU_0600)
              .equals(expectedWeekAfter.toString()),
          "周四 06:00 周键必须与 DailyGrants.businessWeek 一致");
      check(L005GuildAttendanceGuard.isNewBusinessDay(SHANGHAI_THU_0559, SHANGHAI_THU_0600), "应识别跨日边界");
      check(L005GuildAttendanceGuard.isNewBusinessWeek(SHANGHAI_THU_0559, SHANGHAI_THU_0600), "应识别周四跨周边界");

      // 2) 在线会话在周四 05:59 签到，跨过 06:00 再次交互自动触发新日签到
      AttendanceResult day1 = L005GuildAttendanceGuard.tryAttend(db, 5001L, SHANGHAI_THU_0559, 20);
      check(day1.granted() && day1.businessDay().equals("2026-12-23"), "周四 05:59 应计入前一日签到");
      AttendanceResult day2 = L005GuildAttendanceGuard.tryAttend(db, 5001L, SHANGHAI_THU_0600, 20);
      check(day2.granted() && day2.businessDay().equals("2026-12-24"), "跨过 06:00 再次交互应自动触发新业务日签到");
      check(readGuildXp(db, 500L) == 40, "跨日两次签到后公会经验应为 40");

      // 周五 05:59 仍属周四业务日，重复交互不加经验；周五 06:00 切入新业务日但仍属同一业务周
      AttendanceResult friBefore = L005GuildAttendanceGuard.tryAttend(db, 5001L, SHANGHAI_FRI_0559, 20);
      check(!friBefore.granted(), "周五 05:59 仍属 2026-12-24 业务日，不得重复签到");
      AttendanceResult friAfter = L005GuildAttendanceGuard.tryAttend(db, 5001L, SHANGHAI_FRI_0600, 20);
      check(friAfter.granted() && friAfter.businessDay().equals("2026-12-25"), "周五 06:00 应触发新业务日签到");
      check(!L005GuildAttendanceGuard.isNewBusinessWeek(SHANGHAI_THU_0600, SHANGHAI_FRI_0600), "周五 06:00 不应切周");

      // 3) 跨周验证：周四 05:59 记入上周贡献 80，跨过周四 06:00 后 0xB263 周贡献归零而累计贡献保留 80
      check(
          L005GuildContributionHandler.recordContribution(db, 50L, 5001L, 80L, SHANGHAI_THU_0559)
              .accepted(),
          "周四 05:59 记入上周贡献应成功");
      ContributionRankSnapshot beforeCut =
          L005GuildContributionHandler.queryRank(db, 5001L, SHANGHAI_THU_0559);
      check(beforeCut.weekKey().equals("2026-12-17") && beforeCut.myWeeklyPoint() == 80L, "切周前周贡献应为 80");
      ContributionRankSnapshot afterCut =
          L005GuildContributionHandler.queryRank(db, 5001L, SHANGHAI_THU_0600);
      check(afterCut.weekKey().equals("2026-12-24") && afterCut.myWeeklyPoint() == 0L, "切周后本周贡献应重置为 0");
      check(afterCut.myTotalContribution() == 80L, "切周后累计贡献应保留 80");
    } finally {
      removeFixture(home);
    }
  }

  private static Database openFixtureDb(Path home) throws Exception {
    return new Database(
        home.resolve("l005-fixture.db").toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0));
  }

  private static void initSchema(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute("PRAGMA foreign_keys = ON");
      stmt.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, "
              + "name TEXT NOT NULL, delete_at TEXT)");
      stmt.execute(
          "CREATE TABLE game_guild("
              + "id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL UNIQUE, "
              + "level INTEGER NOT NULL DEFAULT 1, novice INTEGER NOT NULL DEFAULT 0)");
      stmt.execute(
          "CREATE TABLE guild_member("
              + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, "
              + "grade TEXT NOT NULL DEFAULT 'NORMAL', contribution INTEGER NOT NULL DEFAULT 0, "
              + "joined_at INTEGER NOT NULL DEFAULT 0)");
      stmt.execute(
          "CREATE TABLE p3_guild_xp("
              + "gid INTEGER PRIMARY KEY REFERENCES game_guild(id) ON DELETE CASCADE, "
              + "xp INTEGER NOT NULL DEFAULT 0)");
      stmt.execute(
          "CREATE TABLE p3_guild_attendance("
              + "cid INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE, "
              + "day TEXT NOT NULL, PRIMARY KEY(cid, day))");
    }
  }

  private static void seedGuild(Database db, long id, String name, int novice) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO game_guild(id, guild_id, level, novice) VALUES(?, ?, 2, ?)")) {
      ps.setLong(1, id);
      ps.setString(2, name);
      ps.setInt(3, novice);
      ps.executeUpdate();
    }
  }

  private static void seedCharacter(Database db, long cid, long accountId, String name)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO game_character(id, account_id, name, delete_at) VALUES(?, ?, ?, NULL)")) {
      ps.setLong(1, cid);
      ps.setLong(2, accountId);
      ps.setString(3, name);
      ps.executeUpdate();
    }
  }

  private static void seedMember(Database db, long cid, long guildId, long contribution)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO guild_member(character_id, guild_id, grade, contribution, joined_at) "
                    + "VALUES(?, ?, 'NORMAL', ?, 1)")) {
      ps.setLong(1, cid);
      ps.setLong(2, guildId);
      ps.setLong(3, contribution);
      ps.executeUpdate();
    }
  }

  private static int readGuildXp(Database db, long guildId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT xp FROM p3_guild_xp WHERE gid = ?")) {
      ps.setLong(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute("PRAGMA foreign_keys = ON");
      stmt.execute(sql);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
  }

  private static void removeFixture(Path home) throws Exception {
    try (var paths = Files.walk(home)) {
      for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
