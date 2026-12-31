// 【模块职责】验证 L072 公会搜索防御胶囊在超长输入、SQLite 通配符放大、LIMIT 截断与 65529B 单帧上限下的对抗表现。
// 【上游入口与下游输出】独立 main 入口直接调用 L072_GuildSearchGuard 与 FrameCodec，在临时 SQLite 库上执行真实 SQL 断言。
// 【线程模型与不变量】单线程顺序执行，临时目录与 SQLite 连接在 finally 块内释放清理，不污染仓库文件或线上库。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增用例保持零第三方测试框架依赖，使用 javac + java 直接执行并确保退出码 0。
package org.jfzr.redteam.fuzz;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.redteam.guards.L072_GuildSearchGuard;

public final class GuildWarBankFuzzTest_PR1328 {
  private static final int OVERSIZED_INPUT_LEN = 65536;
  private static final int SIMULATED_GUILD_COUNT = 500;
  private static final int PUBLIC_ROW_FIXED_OVERHEAD = 48;

  private record SimulatedPublicGuild(
      long oidGuild, String guildId, String promotion, String masterId, int memberCount, int level) {
    int estimatedWireBytes() {
      int guildIdBytes = guildId.getBytes(StandardCharsets.UTF_8).length * 2 + 4;
      int promotionBytes = promotion.getBytes(StandardCharsets.UTF_8).length * 2 + 4;
      int masterBytes = masterId.getBytes(StandardCharsets.UTF_8).length * 2 + 4;
      return PUBLIC_ROW_FIXED_OVERHEAD + guildIdBytes + promotionBytes + masterBytes;
    }
  }

  public static void main(String[] args) throws Exception {
    testSanitizeSearchTermBoundaries();
    testSqliteEscapeLikeAndLimit();
    testCapGuildRowsForFrameBudget();
    testCapGuildRowsEdgeCases();
    System.out.println("PASS: GuildWarBankFuzzTest (L072 guild search guard all checks passed)");
  }

  private static void testSanitizeSearchTermBoundaries() {
    requireEqual("", L072_GuildSearchGuard.sanitizeSearchTerm(null), "null 应规整为空串");
    requireEqual("", L072_GuildSearchGuard.sanitizeSearchTerm(""), "空串应保持为空串");

    String hugeAscii = "A".repeat(OVERSIZED_INPUT_LEN);
    String sanitizedHuge = L072_GuildSearchGuard.sanitizeSearchTerm(hugeAscii);
    require(
        sanitizedHuge.codePointCount(0, sanitizedHuge.length())
            <= L072_GuildSearchGuard.MAX_SEARCH_TERM_CODE_POINTS,
        "65536 字符输入裁剪后码点数必须 <= 64");
    requireEqual(64, sanitizedHuge.codePointCount(0, sanitizedHuge.length()), "超长输入应精确截断至 64 码点");

    String withControls = "\u0000\u0007\r\n\t" + "公%会_名\\".repeat(20) + "\u001F\u007F\u0085";
    String sanitizedControl = L072_GuildSearchGuard.sanitizeSearchTerm(withControls);
    requireEqual(64, sanitizedControl.codePointCount(0, sanitizedControl.length()), "过滤控制字符后应保留 64 码点");
    require(
        sanitizedControl.codePoints().noneMatch(cp -> cp == 0 || Character.isISOControl(cp)),
        "输出中不得残留 NUL 或任何 ISO 控制字符");

    String emojiInput = "\uD83D\uDDE1".repeat(80);
    String sanitizedEmoji = L072_GuildSearchGuard.sanitizeSearchTerm(emojiInput);
    requireEqual(64, sanitizedEmoji.codePointCount(0, sanitizedEmoji.length()), "代理对字符应按 64 码点完整截断");
    requireEqual(128, sanitizedEmoji.length(), "64 个非 BMP 码点应占 128 UTF-16 char 且无撕裂");

    String pureControls = "\u0000\u0001\r\n\t\u001F".repeat(1024);
    requireEqual("", L072_GuildSearchGuard.sanitizeSearchTerm(pureControls), "全控制字符应全部剔除");
  }

  private static void testSqliteEscapeLikeAndLimit() throws Exception {
    requireEqual("%\\%\\%\\%\\%%", L072_GuildSearchGuard.escapeLikePattern("%%%%"), "全 % 必须逐个转义");
    requireEqual("%\\_\\_\\_\\_%", L072_GuildSearchGuard.escapeLikePattern("____"), "全 _ 必须逐个转义");
    requireEqual("%\\\\\\%\\_%", L072_GuildSearchGuard.escapeLikePattern("\\%_"), "\\ % _ 顺序转义必须准确");
    requireEqual("%%", L072_GuildSearchGuard.escapeLikePattern(null), "null 转义应返回空匹配模式");

    Path tempDir = Files.createTempDirectory("l072-guild-search-fuzz-");
    Path dbPath = tempDir.resolve("guild_fuzz.db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath())) {
      seedGuildTable(conn);

      List<String> percentHits = queryGuildNames(conn, "%", L072_GuildSearchGuard.DEFAULT_SEARCH_LIMIT);
      requireEqual(List.of("100%_Elite", "Combo\\%_Guild"), percentHits, "搜索 % 仅能命中字面包含 % 的公会");

      List<String> underscoreHits = queryGuildNames(conn, "_", L072_GuildSearchGuard.DEFAULT_SEARCH_LIMIT);
      requireEqual(
          List.of("100%_Elite", "Combo\\%_Guild", "Under_Score"),
          underscoreHits,
          "搜索 _ 仅能命中字面包含 _ 的公会");

      List<String> comboHits = queryGuildNames(conn, "\\%_", L072_GuildSearchGuard.DEFAULT_SEARCH_LIMIT);
      requireEqual(List.of("Combo\\%_Guild"), comboHits, "搜索 \\%_ 仅能命中字面包含 \\%_ 的公会");

      List<String> quadPercentHits = queryGuildNames(conn, "%%%%", L072_GuildSearchGuard.DEFAULT_SEARCH_LIMIT);
      requireEqual(List.of(), quadPercentHits, "搜索 %%%% 不得触发全表通配符匹配");

      List<String> quadUnderHits = queryGuildNames(conn, "____", L072_GuildSearchGuard.DEFAULT_SEARCH_LIMIT);
      requireEqual(List.of(), quadUnderHits, "搜索 ____ 不得触发四字符通配符匹配");

      List<String> limitedHits = queryGuildNames(conn, "BatchGuild", L072_GuildSearchGuard.DEFAULT_SEARCH_LIMIT);
      requireEqual(
          L072_GuildSearchGuard.DEFAULT_SEARCH_LIMIT,
          limitedHits.size(),
          "80 条命中在 LIMIT 50 下必须严格截断为 50 条");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
  }

  private static void seedGuildTable(Connection conn) throws Exception {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE game_guild ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "guild_id TEXT NOT NULL,"
              + "promotion TEXT NOT NULL,"
              + "hidden INTEGER NOT NULL DEFAULT 0,"
              + "novice INTEGER NOT NULL DEFAULT 0,"
              + "level INTEGER NOT NULL DEFAULT 1)");
    }
    String insertSql = "INSERT INTO game_guild(guild_id, promotion, hidden, novice, level) VALUES(?, ?, 0, 0, 5)";
    try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
      String[] specialNames = {
        "AlphaGuild", "BetaGuild", "GammaGuild", "100%_Elite", "Under_Score", "Combo\\%_Guild", "Back\\Slash"
      };
      for (String name : specialNames) {
        ps.setString(1, name);
        ps.setString(2, "Welcome to " + name);
        ps.addBatch();
      }
      for (int i = 0; i < 80; i++) {
        ps.setString(1, String.format("BatchGuild-%03d", i));
        ps.setString(2, "Regular recruitment banner " + i);
        ps.addBatch();
      }
      ps.executeBatch();
    }
  }

  private static List<String> queryGuildNames(Connection conn, String rawTerm, int limit)
      throws Exception {
    String sanitized = L072_GuildSearchGuard.sanitizeSearchTerm(rawTerm);
    String pattern = L072_GuildSearchGuard.escapeLikePattern(sanitized);
    String sql =
        "SELECT guild_id FROM game_guild "
            + "WHERE hidden=0 AND novice=0 AND guild_id LIKE ? ESCAPE '\\' "
            + "ORDER BY guild_id ASC LIMIT ?";
    List<String> results = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, pattern);
      ps.setInt(2, limit);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          results.add(rs.getString(1));
        }
      }
    }
    return results;
  }

  private static List<SimulatedPublicGuild> buildSimulatedGuildRows() {
    List<SimulatedPublicGuild> rows = new ArrayList<>(SIMULATED_GUILD_COUNT);
    String longPromotion = "诚招高战力活跃成员共战公会副本与远征首领！".repeat(25);
    for (int i = 0; i < SIMULATED_GUILD_COUNT; i++) {
      rows.add(
          new SimulatedPublicGuild(
              1000L + i,
              String.format("LongPromoGuild_%03d", i),
              longPromotion + "#" + i,
              String.format("Master_%03d", i),
              45,
              10));
    }
    return rows;
  }

  private static void testCapGuildRowsForFrameBudget() {
    List<SimulatedPublicGuild> rows = buildSimulatedGuildRows();
    int uncappedBytes = rows.stream().mapToInt(SimulatedPublicGuild::estimatedWireBytes).sum();
    require(uncappedBytes > L072_GuildSearchGuard.FRAME_HARD_BODY_LIMIT, "未截断 500 条公会体必须超过 65529B");

    List<SimulatedPublicGuild> capped =
        L072_GuildSearchGuard.capGuildRowsForFrame(
            rows, SimulatedPublicGuild::estimatedWireBytes, L072_GuildSearchGuard.SAFE_FRAME_BODY_BUDGET);
    int cappedBytes = capped.stream().mapToInt(SimulatedPublicGuild::estimatedWireBytes).sum();
    require(!capped.isEmpty() && capped.size() < SIMULATED_GUILD_COUNT, "应保留安全前缀并截断超预算尾部");
    require(
        cappedBytes <= L072_GuildSearchGuard.SAFE_FRAME_BODY_BUDGET,
        "截断后估算总字节必须 <= 60000B，实际=" + cappedBytes);
    require(
        cappedBytes < L072_GuildSearchGuard.FRAME_HARD_BODY_LIMIT,
        "截断后估算总字节必须严格低于 FrameCodec 65529B 硬上限");
    requireEqual(1000L, capped.get(0).oidGuild(), "截断必须保持原排序前缀");

    byte[] safeFrame =
        FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 24556, new byte[cappedBytes]);
    requireEqual(cappedBytes + FrameCodec.HEADER_LEN, safeFrame.length, "预算内 24556 帧组装不得抛异常");

    boolean overflowThrown = false;
    try {
      FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 24556, new byte[uncappedBytes]);
    } catch (IllegalArgumentException expected) {
      overflowThrown = true;
    }
    require(overflowThrown, "超过 65529B 的未截断载荷应被 FrameCodec.packetBuffer 拒绝");
  }

  private static void testCapGuildRowsEdgeCases() {
    List<SimulatedPublicGuild> rows = buildSimulatedGuildRows();
    List<SimulatedPublicGuild> oversizedBudgetCapped =
        L072_GuildSearchGuard.capGuildRowsForFrame(
            rows, SimulatedPublicGuild::estimatedWireBytes, 200000);
    int clampedBytes =
        oversizedBudgetCapped.stream().mapToInt(SimulatedPublicGuild::estimatedWireBytes).sum();
    require(
        clampedBytes <= L072_GuildSearchGuard.SAFE_FRAME_BODY_BUDGET,
        "即使调用方传入超额 budgetBytes 也必须封顶在 60000B 内");

    requireEqual(
        List.of(),
        L072_GuildSearchGuard.capGuildRowsForFrame(rows, r -> Integer.MAX_VALUE, 60000),
        "极大估算值不得发生整型溢出");
    requireEqual(
        List.of(),
        L072_GuildSearchGuard.capGuildRowsForFrame(rows, SimulatedPublicGuild::estimatedWireBytes, 0),
        "0 预算应返回空列表");
    requireEqual(
        List.of(),
        L072_GuildSearchGuard.capGuildRowsForFrame(null, SimulatedPublicGuild::estimatedWireBytes, 60000),
        "null 列表应安全返回空列表");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
  }

  private static void requireEqual(Object expected, Object actual, String message) {
    if (!java.util.Objects.equals(expected, actual)) {
      throw new AssertionError(
          "断言失败: " + message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }
}
