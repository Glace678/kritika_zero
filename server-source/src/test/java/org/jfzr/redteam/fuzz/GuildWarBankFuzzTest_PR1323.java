// 【模块职责】离线对抗模糊测试，验证 L072 公会榜换会归属冻结、竞赛开局拦截与技能续期防溢出/门控不变量。
// 【上游入口与下游输出】直接调用 L072_GuildRankingCompGuard 与内存 SQLite，输出校验结果并在断言失败时抛出 AssertionError。
// 【线程模型与不变量】单线程确定性种子模糊测试，零外部文件写入，不修改既有业务表或源码。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L072_GuildRankingCompGuard 后编译并运行本类 main 方法确认全部用例通过。
package org.jfzr.redteam.fuzz;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import org.jfzr.redteam.guards.L072_GuildRankingCompGuard;

public final class GuildWarBankFuzzTest_PR1323 {
  private static final long SEED = 0x1072_2026L;
  private static final Set<String> ALLOWED_STAGES = Set.of(
      "STAGE_COMP_01", "STAGE_COMP_02", "STAGE_COMP_03", "STAGE_BOSS_FINAL");

  private GuildWarBankFuzzTest_PR1323() {}

  public static void main(String[] args) throws Exception {
    verifyWorldBossGuildTransferFreeze();
    verifyCompetitionGuildTransferFreeze();
    verifyGuildTransferFuzzConservation();
    verifyCompetitionAttemptBoundaryAndFuzz();
    verifySkillExtensionOverflowAndFuzz();
    verifySkillOperationGate();
    System.out.println("L072 GuildWarBankFuzzTest PASSED: all adversarial assertions verified.");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L072 assertion failed: " + message);
    }
  }

  private static void verifyWorldBossGuildTransferFreeze() throws SQLException {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      initWbSchema(conn);
      // Player 101 dealt 500_000 damage while in Guild A (10), then moved to Guild B (20).
      // Player 102 is a legacy row (d.guild_id = 0) currently in Guild B (20).
      try (Statement st = conn.createStatement()) {
        st.execute("INSERT INTO game_guild VALUES (10, 'GuildA', 5), (20, 'GuildB', 5)");
        st.execute("INSERT INTO guild_member VALUES (101, 20), (102, 20)");
        st.execute("INSERT INTO wb_damage_log VALUES (1, 101, 10, 500000), (1, 102, 0, 120000)");
      }
      Map<Long, Long> totals = queryWbTotals(conn, 1L, true);
      check(totals.getOrDefault(10L, 0L) == 500_000L,
          "Guild A must retain historical 500_000 damage after player transfer");
      check(totals.getOrDefault(20L, 0L) == 120_000L,
          "Guild B must only receive legacy fallback row, never transferred damage");

      Map<Long, Long> noMemberTotals = queryWbTotals(conn, 1L, false);
      check(noMemberTotals.getOrDefault(10L, 0L) == 500_000L,
          "hasMembers=false must still attribute historical d.guild_id=10");
      check(!noMemberTotals.containsKey(20L),
          "hasMembers=false must not attribute d.guild_id=0 rows to Guild B");
    }
  }

  private static void verifyCompetitionGuildTransferFreeze() throws SQLException {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      try (Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE guild_member (character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL)");
        st.execute("CREATE TABLE p12_guild_competition ("
            + "character_id INTEGER NOT NULL, guild_id INTEGER NOT NULL DEFAULT 0, "
            + "mode TEXT NOT NULL, score INTEGER NOT NULL, season_key TEXT NOT NULL)");
        // Player 201 scored 1200 in Guild A (10) then transferred to Guild B (20).
        // Player 202 scored 300 in Guild A (10) then left all guilds (absent from guild_member).
        st.execute("INSERT INTO guild_member VALUES (201, 20)");
        st.execute("INSERT INTO p12_guild_competition VALUES "
            + "(201, 10, 'GUILD_WAR_POINT', 1200, 'S1'), "
            + "(202, 10, 'GUILD_WAR_POINT', 300, 'S1')");
      }
      String expr = L072_GuildRankingCompGuard.resolveCompGuildGroupExpr(true);
      String sql = "SELECT " + expr + " AS gid, SUM(c.score) FROM p12_guild_competition c "
          + "LEFT JOIN guild_member gm ON gm.character_id = c.character_id "
          + "WHERE c.mode='GUILD_WAR_POINT' AND c.season_key='S1' AND " + expr + " > 0 "
          + "GROUP BY gid";
      Map<Long, Long> scores = readPairMap(conn, sql);
      check(scores.getOrDefault(10L, 0L) == 1500L,
          "Guild A must keep 1500 historical competition points after transfer/leave");
      check(scores.getOrDefault(20L, 0L) == 0L,
          "Guild B must receive 0 transferred points");

      String legacyExpr = L072_GuildRankingCompGuard.resolveCompGuildGroupExpr(false);
      check("gm.guild_id".equals(legacyExpr), "Legacy schema fallback must be gm.guild_id");
    }
  }

  private static void verifyGuildTransferFuzzConservation() throws SQLException {
    SplittableRandom rng = new SplittableRandom(SEED ^ 0x1111L);
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      initWbSchema(conn);
      long expectedGuildA = 0L;
      long expectedGuildB = 0L;
      try (PreparedStatement insMem = conn.prepareStatement("INSERT INTO guild_member VALUES (?, ?)");
           PreparedStatement insDmg = conn.prepareStatement("INSERT INTO wb_damage_log VALUES (1, ?, ?, ?)")) {
        for (int charId = 1; charId <= 200; charId++) {
          long originalGuild = rng.nextBoolean() ? 10L : 20L;
          long currentGuild = rng.nextBoolean() ? 10L : 20L;
          long dmg = rng.nextLong(1L, 100_000L);
          if (originalGuild == 10L) {
            expectedGuildA += dmg;
          } else {
            expectedGuildB += dmg;
          }
          insMem.setInt(1, charId);
          insMem.setLong(2, currentGuild);
          insMem.executeUpdate();

          insDmg.setInt(1, charId);
          insDmg.setLong(2, originalGuild);
          insDmg.setLong(3, dmg);
          insDmg.executeUpdate();
        }
      }
      Map<Long, Long> totals = queryWbTotals(conn, 1L, true);
      check(totals.getOrDefault(10L, 0L) == expectedGuildA, "Fuzz Guild A damage mismatch");
      check(totals.getOrDefault(20L, 0L) == expectedGuildB, "Fuzz Guild B damage mismatch");
    }
  }

  private static void verifyCompetitionAttemptBoundaryAndFuzz() {
    for (int attempt = 0; attempt < 3; attempt++) {
      check(L072_GuildRankingCompGuard.validateCompetitionAttempt(
          attempt, 3, 1, 1, 16, "STAGE_COMP_01", ALLOWED_STAGES),
          "Valid attempt " + attempt + " must pass");
    }
    check(!L072_GuildRankingCompGuard.validateCompetitionAttempt(
        3, 3, 1, 1, 16, "STAGE_COMP_01", ALLOWED_STAGES), "4th attempt must be rejected");
    check(!L072_GuildRankingCompGuard.validateCompetitionAttempt(
        -1, 3, 1, 1, 16, "STAGE_COMP_01", ALLOWED_STAGES), "Negative attempt must be rejected");
    check(!L072_GuildRankingCompGuard.validateCompetitionAttempt(
        0, 3, 0, 1, 16, "STAGE_COMP_01", ALLOWED_STAGES), "roundNo=0 must be rejected");
    check(!L072_GuildRankingCompGuard.validateCompetitionAttempt(
        0, 3, -5, 1, 16, "STAGE_COMP_01", ALLOWED_STAGES), "Negative roundNo must be rejected");
    check(!L072_GuildRankingCompGuard.validateCompetitionAttempt(
        0, 3, 99999, 1, 16, "STAGE_COMP_01", ALLOWED_STAGES), "Oversized roundNo must be rejected");
    check(!L072_GuildRankingCompGuard.validateCompetitionAttempt(
        0, 3, 1, 1, 16, "", ALLOWED_STAGES), "Empty stageId must be rejected");
    check(!L072_GuildRankingCompGuard.validateCompetitionAttempt(
        0, 3, 1, 1, 16, "   ", ALLOWED_STAGES), "Blank stageId must be rejected");
    check(!L072_GuildRankingCompGuard.validateCompetitionAttempt(
        0, 3, 1, 1, 16, " STAGE_COMP_01 ", ALLOWED_STAGES), "Padded stageId must be rejected");
    check(!L072_GuildRankingCompGuard.validateCompetitionAttempt(
        0, 3, 1, 1, 16, "A".repeat(256), ALLOWED_STAGES), "Oversized garbage stageId must be rejected");
    check(!L072_GuildRankingCompGuard.validateCompetitionAttempt(
        0, 3, 1, 1, 16, "STAGE_COMP_01", Set.of()), "Empty whitelist must fail closed");

    SplittableRandom rng = new SplittableRandom(SEED ^ 0x2222L);
    for (int i = 0; i < 1000; i++) {
      int attempts = rng.nextInt(-5, 20);
      int roundNo = rng.nextInt(-100, 100);
      String stageId = randomAdversarialStage(rng);
      boolean ok = L072_GuildRankingCompGuard.validateCompetitionAttempt(
          attempts, 3, roundNo, 1, 16, stageId, ALLOWED_STAGES);
      boolean expected = attempts >= 0 && attempts < 3
          && roundNo >= 1 && roundNo <= 16
          && stageId != null && ALLOWED_STAGES.contains(stageId);
      check(ok == expected, "Fuzz mismatch at iter=" + i);
    }
  }

  private static void verifySkillExtensionOverflowAndFuzz() {
    long now = 1_700_000_000_000L;
    long extend = 86_400_000L;
    long horizon = 30L * 86_400_000L;

    long nearMax = L072_GuildRankingCompGuard.computeBoundedSkillExtension(
        now, Long.MAX_VALUE - 10L, extend, horizon);
    check(nearMax > 0L && nearMax == now + horizon,
        "Long.MAX_VALUE - 10 expiration must not wrap and must cap at now + horizon");

    long nearMaxNow = L072_GuildRankingCompGuard.computeBoundedSkillExtension(
        Long.MAX_VALUE - 5L, Long.MAX_VALUE - 1L, extend, horizon);
    check(nearMaxNow == Long.MAX_VALUE,
        "nowMs near Long.MAX_VALUE must saturate at Long.MAX_VALUE without overflow");

    long cur = 0L;
    for (int i = 0; i < 500; i++) {
      long next = L072_GuildRankingCompGuard.computeBoundedSkillExtension(now, cur, extend, horizon);
      check(next >= cur, "Repeated extension must be monotonic");
      check(next <= now + horizon, "Repeated extension must never exceed horizon");
      cur = next;
    }
    check(cur == now + horizon, "Repeated extension should converge to horizon cap");

    expectIllegalArg(() -> L072_GuildRankingCompGuard.computeBoundedSkillExtension(now, now, 0L, horizon));
    expectIllegalArg(() -> L072_GuildRankingCompGuard.computeBoundedSkillExtension(now, now, -1L, horizon));
    expectIllegalArg(() -> L072_GuildRankingCompGuard.computeBoundedSkillExtension(now, now, extend, 0L));
    expectIllegalArg(() -> L072_GuildRankingCompGuard.computeBoundedSkillExtension(-1L, now, extend, horizon));

    SplittableRandom rng = new SplittableRandom(SEED ^ 0x3333L);
    for (int i = 0; i < 1000; i++) {
      long rNow = rng.nextLong(0L, Long.MAX_VALUE);
      long rCur = rng.nextLong();
      long rExt = rng.nextLong(1L, Long.MAX_VALUE);
      long rHor = rng.nextLong(1L, Long.MAX_VALUE);
      long out = L072_GuildRankingCompGuard.computeBoundedSkillExtension(rNow, rCur, rExt, rHor);
      long cap = (rNow > Long.MAX_VALUE - rHor) ? Long.MAX_VALUE : (rNow + rHor);
      check(out >= rNow && out <= cap, "Fuzz skill extension violated bounds at iter=" + i);
    }
  }

  private static void verifySkillOperationGate() {
    check(L072_GuildRankingCompGuard.canAffordSkillOperation(500L, 500L, 10_000L, 0L, 60_000L),
        "First operation with exact resource must pass");
    check(!L072_GuildRankingCompGuard.canAffordSkillOperation(499L, 500L, 10_000L, 0L, 60_000L),
        "Insufficient resource must be rejected");
    check(!L072_GuildRankingCompGuard.canAffordSkillOperation(1000L, 100L, 50_000L, 10_000L, 60_000L),
        "Operation within cooldown must be rejected");
    check(L072_GuildRankingCompGuard.canAffordSkillOperation(1000L, 100L, 70_000L, 10_000L, 60_000L),
        "Operation at cooldown boundary must pass");
    check(!L072_GuildRankingCompGuard.canAffordSkillOperation(1000L, 100L, 10_000L, 20_000L, 0L),
        "Future lastOpMs must fail closed");
    check(!L072_GuildRankingCompGuard.canAffordSkillOperation(-1L, 0L, 10_000L, 0L, 0L),
        "Negative resource must fail closed");
  }

  private static void initWbSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_guild (id INTEGER PRIMARY KEY, guild_id TEXT, level INTEGER)");
      st.execute("CREATE TABLE guild_member (character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL)");
      st.execute("CREATE TABLE wb_damage_log ("
          + "instance_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
          + "guild_id INTEGER NOT NULL DEFAULT 0, total_damage INTEGER NOT NULL)");
    }
  }

  private static Map<Long, Long> queryWbTotals(
      Connection conn, long instanceId, boolean hasMembers) throws SQLException {
    String guildExpr = L072_GuildRankingCompGuard.resolveHistoricalWbGuildExpr(hasMembers);
    String join = hasMembers ? "LEFT JOIN guild_member gm ON gm.character_id = d.character_id " : "";
    String sql = "SELECT " + guildExpr + " AS gid, SUM(d.total_damage) "
        + "FROM wb_damage_log d " + join
        + "WHERE d.instance_id=" + instanceId + " AND d.total_damage>0 AND " + guildExpr + ">0 "
        + "GROUP BY gid";
    return readPairMap(conn, sql);
  }

  private static Map<Long, Long> readPairMap(Connection conn, String sql) throws SQLException {
    Map<Long, Long> out = new HashMap<>();
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        out.put(rs.getLong(1), rs.getLong(2));
      }
    }
    return out;
  }

  private static String randomAdversarialStage(SplittableRandom rng) {
    int mode = rng.nextInt(5);
    if (mode == 0) {
      return "STAGE_COMP_01";
    }
    if (mode == 1) {
      return "";
    }
    if (mode == 2) {
      return "FAKE_STAGE_" + rng.nextInt(10000);
    }
    if (mode == 3) {
      return "G".repeat(rng.nextInt(129, 300));
    }
    return null;
  }

  private static void expectIllegalArg(Runnable action) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException was not thrown");
  }
}
