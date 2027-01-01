// 【模块职责】验证 L005 公会贡献度排行 0xB263/0xC267 回包、0xBE91 增量通知、周键统一与账号级防刷签到护栏。
// 【上游入口与下游输出】独立创建临时 SQLite 夹具库，联合驱动 L005GuildContributionHandler、L005GuildAttendanceGuard、GuildRankStore 与 SoloGuildProgress。
// 【线程模型与不变量】每个用例使用独立临时目录并在 finally 清理；固定 Instant 时刻避免墙钟抖动。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py。

package org.jfzr.expansion;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l005.L005GuildAttendanceGuard;
import org.jfzr.expansion.l005.L005GuildAttendanceGuard.AttendanceResult;
import org.jfzr.expansion.l005.L005GuildContributionHandler;
import org.jfzr.expansion.l005.L005GuildContributionHandler.ContributionDeltaNotice;
import org.jfzr.expansion.l005.L005GuildContributionHandler.ContributionRankEntry;
import org.jfzr.expansion.l005.L005GuildContributionHandler.ContributionRankSnapshot;
import org.jfzr.expansion.l005.L005GuildContributionHandler.ContributionRecordResult;
import org.jfzr.expansion.l020.L020GuildPushCodec;
import org.jfzr.feature.AppearanceCatalog;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.pvp.GuildCompetitionWire;
import org.jfzr.pvp.GuildRankStore;
import org.jfzr.pvp.GuildRankStore.MemberWarRankRow;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.world.zenithboss.WorldBossQueries;

public final class L005ContribAndAttendanceBoundaryTest {
  // 东八区 2026-12-24（周四）05:59:59 与 06:00:00
  private static final Instant SHANGHAI_THU_0559 = Instant.parse("2026-12-23T21:59:59Z");
  private static final Instant SHANGHAI_THU_0600 = Instant.parse("2026-12-23T22:00:00Z");
  // 东八区 2026-12-25（周五）05:59:59 与 06:00:00
  private static final Instant SHANGHAI_FRI_0559 = Instant.parse("2026-12-24T21:59:59Z");
  private static final Instant SHANGHAI_FRI_0600 = Instant.parse("2026-12-24T22:00:00Z");
  // UTC ISO 周切换边界：2026-W52 末秒 -> 2026-W53 首秒
  private static final Instant UTC_W52_END = Instant.parse("2026-12-27T23:59:59Z");
  private static final Instant UTC_W53_START = Instant.parse("2026-12-28T00:00:00Z");

  private L005ContribAndAttendanceBoundaryTest() {}

  public static void main(String[] args) throws Exception {
    testContributionRankReplyWeekKeyAndNoticeCodec();
    testContributionRankOutOfTop100();
    testNoviceNullContributionAndMinimalSchema();
    testLegacyAttendanceDedupAndSoloDisabledSwitch();
    testLeaveAndRejoinReplayGuard();
    testSameAccountAltDeleteRecreateGuard();
    testShanghaiDayAndUtcIsoWeekBoundaries();
    System.out.println("L005ContribAndAttendanceBoundaryTest: 全部 7 项边界测试通过");
  }

  private static void testContributionRankReplyWeekKeyAndNoticeCodec() throws Exception {
    Path home = Files.createTempDirectory("l005-contrib-rank-");
    try (Database db = openFixtureDb(home, true)) {
      initSchema(db);
      seedGuild(db, 100L, "StarGuild", 0);
      seedCharacter(db, 1001L, 1L, "Alpha");
      seedCharacter(db, 1002L, 2L, "Beta");
      seedCharacter(db, 1003L, 3L, "Gamma");
      seedCharacter(db, 1004L, 4L, "NoGuildRole");
      seedMember(db, 1001L, 100L, 500L);
      seedMember(db, 1002L, 100L, 200L);
      seedMember(db, 1003L, 100L, 300L);

      // 非法输入：跨账号、零增量、未入会、非法 characterId <= 0 均应显式拒绝
      check(
          !L005GuildContributionHandler.recordContribution(db, 999L, 1001L, 50L, SHANGHAI_THU_0600)
              .accepted(),
          "跨账号冒充记账应被拒绝");
      check(
          !L005GuildContributionHandler.recordContribution(db, 1L, 1001L, 0L, SHANGHAI_THU_0600)
              .accepted(),
          "零或负数贡献增量应被拒绝");
      check(
          !L005GuildContributionHandler.recordContribution(db, 4L, 1004L, 20L, SHANGHAI_THU_0600)
              .accepted(),
          "未入会角色记账应被拒绝");
      check(
          !L005GuildContributionHandler.recordContribution(db, 1L, 0L, 20L, SHANGHAI_THU_0600)
              .accepted(),
          "characterId <= 0 记账应被显式拒绝");
      check(
          L005GuildContributionHandler.queryRank(db, 0L, SHANGHAI_THU_0600).resultCode()
              == L005GuildContributionHandler.RESULT_NO_GUILD,
          "characterId <= 0 查询应返回 RESULT_NO_GUILD");

      // 合法记账：Beta 周贡献 150（总 350），Alpha 周贡献 100（总 600），Gamma 周贡献 100（总 400）
      ContributionRecordResult betaRec =
          L005GuildContributionHandler.recordContribution(db, 2L, 1002L, 150L, SHANGHAI_THU_0600);
      check(betaRec.accepted(), "Beta 记账应成功");
      String expectedWeekKey = RaidInstanceService.weekKey(SHANGHAI_THU_0600);
      check(expectedWeekKey.equals(betaRec.weekKey()), "week_key 应与 RaidInstanceService.weekKey 一致");
      check(
          L005GuildContributionHandler.recordContribution(db, 1L, 1001L, 100L, SHANGHAI_THU_0600)
              .accepted(),
          "Alpha 记账应成功");
      check(
          L005GuildContributionHandler.recordContribution(db, 3L, 1003L, 100L, SHANGHAI_THU_0600)
              .accepted(),
          "Gamma 记账应成功");

      // 存量 GuildRankStore.loadMemberWeeklyWarRanks 必须直接读出 L005 写入的同一周贡献记录
      try (Connection conn = db.open()) {
        List<MemberWarRankRow> storeRows =
            GuildRankStore.loadMemberWeeklyWarRanks(conn, expectedWeekKey, 100L);
        check(storeRows.size() == 3, "GuildRankStore 应直接读出 3 条周贡献记录");
        check(
            storeRows.get(0).characterId() == 1002L && storeRows.get(0).weeklyWarPoint() == 150L,
            "GuildRankStore 第 1 名应为 Beta(150)");
      }

      // 0xB263 回包必须对齐原生 0xC267 (S2C_MEMBER_INFO_CHANGED_BULK_INT)，不再劫持 0xBE91
      Packet reply = L005GuildContributionHandler.handleContributionRank(db, 1001L, SHANGHAI_THU_0600);
      check(
          reply.opcode() == GuildCompetitionWire.S2C_MEMBER_INFO_CHANGED_BULK_INT,
          "0xB263 回包 opcode 应为 0xC267");
      Map<String, Long> bulkMembers = decodeBulkIntReply(reply);
      check(bulkMembers.size() == 3, "0xC267 Members 应含 3 名成员");
      check(
          bulkMembers.getOrDefault("Beta", 0L) == 150L
              && bulkMembers.getOrDefault("Alpha", 0L) == 100L
              && bulkMembers.getOrDefault("Gamma", 0L) == 100L,
          "0xC267 Members 周贡献映射应准确");

      // overrides 契约对齐 GuildCompetitionService.handleContributionRank
      Map<String, Object> overrides = new LinkedHashMap<>();
      ContributionRankSnapshot snap =
          L005GuildContributionHandler.fillContributionRankOverrides(
              db, 1001L, SHANGHAI_THU_0600, overrides);
      check(snap.resultCode() == L005GuildContributionHandler.RESULT_OK, "有公会查询 Result 应为 0");
      check(snap.guildId() == 100L && expectedWeekKey.equals(snap.weekKey()), "公会与周键应匹配");
      check(
          snap.myRank() == 2 && snap.myWeeklyPoint() == 100L && snap.myTotalContribution() == 600L,
          "Alpha 自身排名与贡献统计应准确");
      check(
          overrides.get("Result").equals(0)
              && overrides.get("OidGuild").equals(100L)
              && overrides.get("MyRank").equals(2L)
              && overrides.get("WeeklyContributionWarPoint").equals(100L)
              && overrides.get("RankCount").equals(3),
          "overrides 字段应与 GuildCompetitionService 完全一致");
      Object pushRaw = overrides.get(WorldBossQueries.PUSH_PACKETS_KEY);
      check(pushRaw instanceof List<?> list && list.size() == 1, "PUSH_PACKETS_KEY 应含 1 个 0xC267 包");

      // 0xBE91 仅按 (PlayerId: wstring, DeltaPoint: u32) 编码，与 L020GuildPushCodec 100% 互通
      Packet notice = L005GuildContributionHandler.encodeContributionNotice("Alpha", 100L);
      check(notice.opcode() == L005GuildContributionHandler.OP_NOTICE_GUILD_CONTRIBUTION, "增量通知应为 0xBE91");
      ContributionDeltaNotice decodedLocal =
          L005GuildContributionHandler.decodeContributionNotice(notice);
      L020GuildPushCodec.NoticeGuildContribution decodedL020 =
          L020GuildPushCodec.decodeNoticeGuildContribution(notice);
      check(
          "Alpha".equals(decodedLocal.playerId())
              && decodedLocal.deltaPoint() == 100L
              && "Alpha".equals(decodedL020.playerId())
              && decodedL020.deltaPoint() == 100L,
          "0xBE91 线格式必须与 L020GuildPushCodec 逐字节兼容");

      // 无公会查询返回 RESULT_NO_GUILD 且 0xC267 回包成员表为空
      ContributionRankSnapshot noGuildSnap =
          L005GuildContributionHandler.queryRank(db, 1004L, SHANGHAI_THU_0600);
      check(noGuildSnap.resultCode() == L005GuildContributionHandler.RESULT_NO_GUILD, "无公会应返回 RESULT_NO_GUILD");
      check(noGuildSnap.entries().isEmpty(), "无公会成员列表应为空");
      check(
          decodeBulkIntReply(
                  L005GuildContributionHandler.handleContributionRank(db, 1004L, SHANGHAI_THU_0600))
              .isEmpty(),
          "无公会 0xC267 Members 应为空");
    } finally {
      removeFixture(home);
    }
  }

  private static void testContributionRankOutOfTop100() throws Exception {
    Path home = Files.createTempDirectory("l005-contrib-cap-");
    try (Database db = openFixtureDb(home, true)) {
      initSchema(db);
      seedGuild(db, 200L, "MegaGuild", 0);
      // 105 名成员：cid=2001..2105，总贡献依次 10..1050；2105 为第 1 名，2006 为第 100 名，2005 为第 101 名
      for (int i = 1; i <= 105; i++) {
        seedCharacter(db, 2000L + i, 2000L + i, "Member" + i);
        seedMember(db, 2000L + i, 200L, i * 10L);
      }
      // 给第 101 名（2005）记 5 点周贡献、前 100 名（2006..2105）每人记 20 点周贡献，验证周+总双维度排名
      for (int i = 6; i <= 105; i++) {
        check(
            L005GuildContributionHandler.recordContribution(
                    db, 2000L + i, 2000L + i, 20L, SHANGHAI_THU_0600)
                .accepted(),
            "前 100 名记账应成功");
      }
      check(
          L005GuildContributionHandler.recordContribution(db, 2005L, 2005L, 5L, SHANGHAI_THU_0600)
              .accepted(),
          "第 101 名记账应成功");

      ContributionRankSnapshot rank101 =
          L005GuildContributionHandler.queryRank(db, 2005L, SHANGHAI_THU_0600);
      check(rank101.entries().size() == L005GuildContributionHandler.MAX_RANK_LIMIT, "列表应受 100 条上限保护");
      check(rank101.entries().get(0).characterId() == 2105L, "最高贡献成员应排在第 1 位");
      check(rank101.myRank() == 101, "105 人公会中第 101 名 myRank 应为 101，实际=" + rank101.myRank());
      check(rank101.myWeeklyPoint() == 5L, "第 101 名真实周贡献应为 5");
      check(rank101.myTotalContribution() == 55L, "第 101 名真实总贡献应为 55");

      ContributionRankSnapshot rank105 =
          L005GuildContributionHandler.queryRank(db, 2001L, SHANGHAI_THU_0600);
      check(rank105.myRank() == 105, "第 105 名 myRank 应为 105，实际=" + rank105.myRank());
      check(rank105.myWeeklyPoint() == 0L && rank105.myTotalContribution() == 10L, "第 105 名统计应准确");

      Packet reply = L005GuildContributionHandler.handleContributionRank(db, 2005L, SHANGHAI_THU_0600);
      check(decodeBulkIntReply(reply).size() == 100, "0xC267 回包条目上限应为 100");
    } finally {
      removeFixture(home);
    }
  }

  private static void testNoviceNullContributionAndMinimalSchema() throws Exception {
    Path home = Files.createTempDirectory("l005-edge-schema-");
    try (Database db = openFixtureDb(home, true)) {
      initSchema(db);
      // 1) 新手公会：不可查询贡献榜、不可记账、不可签到
      seedGuild(db, 600L, "NoviceGuild", 1);
      seedCharacter(db, 6001L, 60L, "Newbie");
      seedMember(db, 6001L, 600L, 100L);
      ContributionRankSnapshot noviceSnap =
          L005GuildContributionHandler.queryRank(db, 6001L, SHANGHAI_THU_0600);
      check(noviceSnap.resultCode() == L005GuildContributionHandler.RESULT_NO_GUILD, "新手公会应拒绝贡献榜查询");
      check(
          !L005GuildContributionHandler.recordContribution(db, 60L, 6001L, 10L, SHANGHAI_THU_0600)
              .accepted(),
          "新手公会应拒绝贡献记账");
      check(
          !L005GuildAttendanceGuard.tryAttend(db, 6001L, SHANGHAI_THU_0600, 10).granted(),
          "新手公会应拒绝签到");
    } finally {
      removeFixture(home);
    }

    // 2) 精简库：无 game_character.delete_at 列，且 guild_member.contribution 为 NULL
    Path minHome = Files.createTempDirectory("l005-minimal-schema-");
    try (Database db = openFixtureDb(minHome, true)) {
      try (Connection conn = db.open();
          Statement stmt = conn.createStatement()) {
        stmt.execute(
            "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL)");
        stmt.execute(
            "CREATE TABLE game_guild(id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL UNIQUE, "
                + "level INTEGER NOT NULL DEFAULT 1, novice INTEGER NOT NULL DEFAULT 0)");
        stmt.execute(
            "CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, "
                + "grade TEXT NOT NULL DEFAULT 'NORMAL', contribution INTEGER, joined_at INTEGER NOT NULL DEFAULT 0)");
        stmt.execute("CREATE TABLE p3_guild_xp(gid INTEGER PRIMARY KEY, xp INTEGER NOT NULL DEFAULT 0)");
        stmt.execute("INSERT INTO game_guild(id, guild_id, level, novice) VALUES(700, 'MinGuild', 2, 0)");
        stmt.execute("INSERT INTO game_character(id, account_id, name) VALUES(7001, 70, 'MinHero')");
        stmt.execute("INSERT INTO guild_member(character_id, guild_id, contribution) VALUES(7001, 700, NULL)");
      }
      ContributionRecordResult nullRec =
          L005GuildContributionHandler.recordContribution(db, 70L, 7001L, 75L, SHANGHAI_THU_0600);
      check(
          nullRec.accepted() && nullRec.newTotalContribution() == 75L && nullRec.newWeeklyPoint() == 75L,
          "contribution=NULL 行累加应通过 COALESCE 正常得到 75，且无 delete_at 列不抛 SQLException");
      ContributionRankSnapshot minSnap =
          L005GuildContributionHandler.queryRank(db, 7001L, SHANGHAI_THU_0600);
      check(
          minSnap.resultCode() == L005GuildContributionHandler.RESULT_OK
              && minSnap.myRank() == 1
              && minSnap.myTotalContribution() == 75L,
          "无 delete_at 列精简库查询贡献榜应成功");
      AttendanceResult minAttend =
          L005GuildAttendanceGuard.tryAttend(db, 7001L, SHANGHAI_THU_0600, 15);
      check(minAttend.granted() && readGuildXp(db, 700L) == 15, "无 delete_at 列精简库签到应成功");
    } finally {
      removeFixture(minHome);
    }
  }

  private static void testLegacyAttendanceDedupAndSoloDisabledSwitch() throws Exception {
    // 1) 先调 SoloGuildProgress.attend 再调 L005GuildAttendanceGuard.tryAttend，当日总计仅加 1 次公会 XP
    Path home = Files.createTempDirectory("l005-legacy-dedup-");
    try (Database db = openFixtureDb(home, true)) {
      initSchema(db);
      configureSoloGuildCatalog(db, home, 10);
      seedGuild(db, 800L, "DualPathGuild", 0);
      seedCharacter(db, 8001L, 80L, "MainHero");
      seedCharacter(db, 8002L, 80L, "AltHero");
      seedMember(db, 8001L, 800L, 0L);
      seedMember(db, 8002L, 800L, 0L);

      LocalDate day = L005GuildAttendanceGuard.businessDay(SHANGHAI_THU_0600);
      SoloGuildProgress.attend(db, 8001L, day);
      check(readGuildXp(db, 800L) == 10, "旧路径 SoloGuildProgress.attend 应发放 10 XP");

      AttendanceResult second =
          L005GuildAttendanceGuard.tryAttend(db, 8001L, SHANGHAI_THU_0600, 10);
      check(!second.granted() && second.xpDelta() == 0, "旧路径已签后 L005 护栏不得重复发 XP");
      check(readGuildXp(db, 800L) == 10, "双路径并存同日公会 XP 总计必须仅为 10");
      check(
          L005GuildAttendanceGuard.hasAttended(db, 80L, 800L, SHANGHAI_THU_0600),
          "旧路径已签时应同步补录 l005_guild_account_attendance");

      AttendanceResult altAttempt =
          L005GuildAttendanceGuard.tryAttend(db, 8002L, SHANGHAI_THU_0600, 10);
      check(!altAttempt.granted() && readGuildXp(db, 800L) == 10, "补录账号表后同账号小号也应被拦截");
    } finally {
      removeFixture(home);
    }

    // 2) database.solo().enabled() == false 时，无论是否加载 catalog 均发放 0 XP
    Path offHome = Files.createTempDirectory("l005-solo-disabled-");
    try (Database db = openFixtureDb(offHome, false)) {
      initSchema(db);
      seedGuild(db, 810L, "SoloOffGuild", 0);
      seedCharacter(db, 8101L, 81L, "OffHero");
      seedMember(db, 8101L, 810L, 0L);

      AttendanceResult noCatalogOff =
          L005GuildAttendanceGuard.tryAttend(db, 8101L, SHANGHAI_THU_0600, 25);
      check(!noCatalogOff.granted() && noCatalogOff.xpDelta() == 0, "solo 关闭且无 catalog 时应发放 0 XP");
      check(readGuildXp(db, 810L) == 0, "solo 关闭时公会 XP 应为 0");

      configureSoloGuildCatalog(db, offHome, 25);
      AttendanceResult withCatalogOff =
          L005GuildAttendanceGuard.tryAttend(db, 8101L, SHANGHAI_THU_0600, 25);
      check(!withCatalogOff.granted() && withCatalogOff.xpDelta() == 0, "solo 关闭且有 catalog 时应发放 0 XP");
      check(readGuildXp(db, 810L) == 0, "solo 关闭加载 catalog 后公会 XP 仍应为 0");
    } finally {
      removeFixture(offHome);
    }
  }

  private static void testLeaveAndRejoinReplayGuard() throws Exception {
    Path home = Files.createTempDirectory("l005-rejoin-guard-");
    try (Database db = openFixtureDb(home, true)) {
      initSchema(db);
      seedGuild(db, 300L, "GuardGuild", 0);
      seedCharacter(db, 3001L, 30L, "MainChar");
      seedMember(db, 3001L, 300L, 0L);

      AttendanceResult first = L005GuildAttendanceGuard.tryAttend(db, 3001L, SHANGHAI_THU_0600, 25);
      check(first.granted() && first.xpDelta() == 25, "首次签到应成功并加 25 经验");
      check(readGuildXp(db, 300L) == 25, "首次签到后公会经验应为 25");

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
    try (Database db = openFixtureDb(home, true)) {
      initSchema(db);
      seedGuild(db, 400L, "AntiFarmGuild", 0);
      seedCharacter(db, 4001L, 40L, "AltOne");
      seedMember(db, 4001L, 400L, 0L);

      AttendanceResult alt1 = L005GuildAttendanceGuard.tryAttend(db, 4001L, SHANGHAI_THU_0600, 30);
      check(alt1.granted() && readGuildXp(db, 400L) == 30, "账号 40 首个小号签到应成功");

      execSql(db, "DELETE FROM guild_member WHERE character_id = 4001");
      execSql(db, "DELETE FROM game_character WHERE id = 4001");
      seedCharacter(db, 4002L, 40L, "AltTwo");
      seedMember(db, 4002L, 400L, 0L);

      AttendanceResult alt2 = L005GuildAttendanceGuard.tryAttend(db, 4002L, SHANGHAI_THU_0600, 30);
      check(!alt2.granted() && alt2.xpDelta() == 0, "同账号删号重建小号应被账号级护栏拦截");
      check(readGuildXp(db, 400L) == 30, "同账号小号删建后公会经验不得增加");

      execSql(db, "UPDATE game_character SET delete_at = '2026-12-24 07:00:00' WHERE id = 4002");
      seedCharacter(db, 4003L, 40L, "AltThree");
      seedMember(db, 4003L, 400L, 0L);
      AttendanceResult alt3 = L005GuildAttendanceGuard.tryAttend(db, 4003L, SHANGHAI_THU_0600, 30);
      check(!alt3.granted() && readGuildXp(db, 400L) == 30, "软删重建第 3 个小号同样应被拦截");

      seedCharacter(db, 4101L, 41L, "NormalMember");
      seedMember(db, 4101L, 400L, 0L);
      AttendanceResult otherAccount =
          L005GuildAttendanceGuard.tryAttend(db, 4101L, SHANGHAI_THU_0600, 30);
      check(otherAccount.granted() && readGuildXp(db, 400L) == 60, "不同账号正常成员应可获得当日签到经验");
    } finally {
      removeFixture(home);
    }
  }

  private static void testShanghaiDayAndUtcIsoWeekBoundaries() throws Exception {
    Path home = Files.createTempDirectory("l005-clock-boundary-");
    try (Database db = openFixtureDb(home, true)) {
      initSchema(db);
      seedGuild(db, 500L, "ClockGuild", 0);
      seedCharacter(db, 5001L, 50L, "OnlineHero");
      seedMember(db, 5001L, 500L, 0L);

      // 1) 业务日/周判定保持与 DailyGrants 100% 一致
      LocalDate expectedDayBefore = DailyGrants.businessDay(SHANGHAI_THU_0559);
      LocalDate expectedDayAfter = DailyGrants.businessDay(SHANGHAI_THU_0600);
      LocalDate expectedWeekBefore = DailyGrants.businessWeek(SHANGHAI_THU_0559);
      LocalDate expectedWeekAfter = DailyGrants.businessWeek(SHANGHAI_THU_0600);
      check(expectedDayBefore.toString().equals("2026-12-23"), "周四 05:59 业务日应为 2026-12-23");
      check(expectedDayAfter.toString().equals("2026-12-24"), "周四 06:00 业务日应切至 2026-12-24");
      check(
          L005GuildAttendanceGuard.businessWeekKey(SHANGHAI_THU_0559)
              .equals(expectedWeekBefore.toString()),
          "业务周键应与 DailyGrants.businessWeek 一致");
      check(
          L005GuildAttendanceGuard.businessWeekKey(SHANGHAI_THU_0600)
              .equals(expectedWeekAfter.toString()),
          "周四 06:00 业务周键应与 DailyGrants.businessWeek 一致");
      check(L005GuildAttendanceGuard.isNewBusinessDay(SHANGHAI_THU_0559, SHANGHAI_THU_0600), "应识别跨日边界");
      check(L005GuildAttendanceGuard.isNewBusinessWeek(SHANGHAI_THU_0559, SHANGHAI_THU_0600), "应识别周四跨周边界");

      // 2) 在线跨日签到边界
      AttendanceResult day1 = L005GuildAttendanceGuard.tryAttend(db, 5001L, SHANGHAI_THU_0559, 20);
      check(day1.granted() && day1.businessDay().equals("2026-12-23"), "周四 05:59 应计入前一日签到");
      AttendanceResult day2 = L005GuildAttendanceGuard.tryAttend(db, 5001L, SHANGHAI_THU_0600, 20);
      check(day2.granted() && day2.businessDay().equals("2026-12-24"), "跨过 06:00 应触发新业务日签到");
      check(readGuildXp(db, 500L) == 40, "跨日两次签到后公会经验应为 40");
      check(!L005GuildAttendanceGuard.tryAttend(db, 5001L, SHANGHAI_FRI_0559, 20).granted(), "周五 05:59 不得重复签到");
      AttendanceResult friAfter = L005GuildAttendanceGuard.tryAttend(db, 5001L, SHANGHAI_FRI_0600, 20);
      check(friAfter.granted() && friAfter.businessDay().equals("2026-12-25"), "周五 06:00 应触发新业务日签到");

      // 3) 周贡献表 UTC ISO 周切换验证（与 RaidInstanceService.weekKey / GuildRankStore 一致）
      check(
          L005GuildContributionHandler.recordContribution(db, 50L, 5001L, 80L, UTC_W52_END)
              .accepted(),
          "W52 末秒记入周贡献应成功");
      ContributionRankSnapshot beforeCut =
          L005GuildContributionHandler.queryRank(db, 5001L, UTC_W52_END);
      check(
          beforeCut.weekKey().equals(RaidInstanceService.weekKey(UTC_W52_END))
              && beforeCut.myWeeklyPoint() == 80L,
          "W52 切周前周贡献应为 80");
      ContributionRankSnapshot afterCut =
          L005GuildContributionHandler.queryRank(db, 5001L, UTC_W53_START);
      check(
          afterCut.weekKey().equals(RaidInstanceService.weekKey(UTC_W53_START))
              && afterCut.myWeeklyPoint() == 0L,
          "进入 W53 后本周贡献应重置为 0");
      check(afterCut.myTotalContribution() == 80L, "切周后累计贡献应保留 80");
    } finally {
      removeFixture(home);
    }
  }

  private static Map<String, Long> decodeBulkIntReply(Packet reply) {
    check(reply.opcode() == GuildCompetitionWire.S2C_MEMBER_INFO_CHANGED_BULK_INT, "应为 0xC267 opcode");
    PacketReader r = new PacketReader(reply.body());
    long changeName = r.u32();
    check(changeName == GuildCompetitionWire.CHANGE_WEEKLY_CONTRIBUTION_WAR_POINT, "ChangeName 应为 1");
    check(r.u16() == 27739 && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "Members map 头应匹配");
    long count = r.u32();
    Map<String, Long> members = new LinkedHashMap<>();
    for (int i = 0; i < count; i++) {
      int codeUnits = r.u16();
      byte[] raw = r.bytes(codeUnits * 2);
      String name = new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
      members.put(name, r.u32());
    }
    check(r.remaining() == 0, "0xC267 回包不得有未消费字节");
    return members;
  }

  private static void configureSoloGuildCatalog(Database db, Path root, int loginXp) throws Exception {
    Path itemDir = root.resolve("Common/Database/Item");
    Files.createDirectories(itemDir);
    Files.writeString(
        itemDir.resolve("AvatarDyeColorInfo.xml"),
        "<Root><AvatarDyeColorInfo>"
            + "<ColorInfoList><item><key value=\"0\"/><value value=\"(1.0,1.0,1.0,1.0)\"/></item></ColorInfoList>"
            + "</AvatarDyeColorInfo></Root>");
    Files.writeString(
        root.resolve("Common/Database/GuildInfo.xml"),
        "<Root><GuildInfo>"
            + "<MaxLevel value=\"2\"/><XpTable><item value=\"0\"/><item value=\"100\"/></XpTable>"
            + "<ConnectionGainGuildXp value=\""
            + loginXp
            + "\"/><SpentFatigueGainGuildXp value=\"2\"/>"
            + "<SpGainPerLevelUp value=\"1\"/><Skills><item><Id value=\"GUILD_PASSIVE_01\"/></item></Skills>"
            + "</GuildInfo></Root>");
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS p3_guild_rule(id INTEGER PRIMARY KEY CHECK(id=1),"
              + "fatigue INTEGER NOT NULL,sp INTEGER NOT NULL,skill TEXT NOT NULL)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS p3_guild_level(level INTEGER PRIMARY KEY,"
              + "threshold INTEGER NOT NULL UNIQUE)");
    }
    AppearanceCatalog catalog = AppearanceCatalog.load(root);
    Method configure =
        SoloGuildProgress.class.getDeclaredMethod("configure", Database.class, AppearanceCatalog.class);
    configure.setAccessible(true);
    configure.invoke(null, db, catalog);
  }

  private static Database openFixtureDb(Path home, boolean soloEnabled) throws Exception {
    return new Database(
        home.resolve("l005-fixture.db").toString(),
        new SoloBalance(soloEnabled, 0, 0, 0, 1, 150, 0));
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
