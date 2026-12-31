// 【模块职责】回归验证 GuildDao.search 的显式列清单、硬上限 LIMIT、LEFT JOIN 成员聚合与过滤语义。
// 【上游入口与下游输出】在隔离临时 SQLite 库中驱动 GuildDao.search / GuildDao.find 并检查 EXPLAIN QUERY PLAN。
// 【线程模型与不变量】单线程独立临时目录运行，测试结束清理临时库，不触碰任何真实玩家存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 GuildDao.search SQL 或上限常量后必须重跑本回归测试。
package org.jfzr.hardening;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;

public final class L132GuildSearchBoundsTest {
  private L132GuildSearchBoundsTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l132-guild-search-");
    try {
      verifyDefaultBoundsAndNoticeProjection(tempDir);
      verifyLimitClamping(tempDir);
      verifyMemberCountSortAndSoftDelete(tempDir);
      verifyExplainQueryPlanAndSqlShape(tempDir);
      verifyFilterSemantics(tempDir);
      System.out.println("L132GuildSearchBoundsTest PASSED");
    } finally {
      deleteRecursive(tempDir);
    }
  }

  private static void verifyDefaultBoundsAndNoticeProjection(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("bounds-default.db");
    try (Database db = new Database(dbPath.toString())) {
      createSchema(db);
      long noticeGuildOid = seedGuildBatch(db, 150);
      GuildDao dao = new GuildDao(db);

      List<GuildDao.Guild> results = dao.search("", 0, 0, 0, 0);
      require(results.size() == 100, "Expected 5-arg search size 100, got " + results.size());

      for (GuildDao.Guild g : results) {
        require(!g.hidden(), "Hidden guild must be filtered: " + g.id());
        require(!g.novice(), "Novice guild must be filtered: " + g.id());
        require("".equals(g.noticeTitle()), "Search noticeTitle must be empty: " + g.id());
        require("".equals(g.noticeContent()), "Search noticeContent must be empty: " + g.id());
        require("".equals(g.noticeWriter()), "Search noticeWriter must be empty: " + g.id());
        require(g.noticeTime() == 0L, "Search noticeTime must be 0L: " + g.id());
      }

      GuildDao.Guild found = dao.find(noticeGuildOid, "");
      require(found != null, "GuildDao.find must locate seeded notice guild");
      require("NoticeTitle-001".equals(found.noticeTitle()), "find must preserve noticeTitle");
      require(found.noticeContent().length() > 100, "find must preserve long noticeContent");
      require("Writer001".equals(found.noticeWriter()), "find must preserve noticeWriter");
      require(found.noticeTime() == 1700000001L, "find must preserve noticeTime");
    }
  }

  private static void verifyLimitClamping(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("bounds-clamp.db");
    try (Database db = new Database(dbPath.toString())) {
      createSchema(db);
      seedGuildBatch(db, 220);
      GuildDao dao = new GuildDao(db);

      int defaultLimit = readStaticInt("DEFAULT_SEARCH_LIMIT");
      int maxLimit = readStaticInt("MAX_SEARCH_LIMIT");
      require(defaultLimit == 100, "DEFAULT_SEARCH_LIMIT must be 100");
      require(maxLimit == 200, "MAX_SEARCH_LIMIT must be 200");

      List<GuildDao.Guild> overMax = invokeBoundedSearch(dao, "", 0, 0, 0, 0, 999);
      require(overMax.size() == maxLimit, "limit=999 must clamp to 200, got " + overMax.size());

      List<GuildDao.Guild> zero = invokeBoundedSearch(dao, "", 0, 0, 0, 0, 0);
      require(zero.size() == 1, "limit=0 must clamp to 1, got " + zero.size());

      List<GuildDao.Guild> negative = invokeBoundedSearch(dao, "", 0, 0, 0, 0, -42);
      require(negative.size() == 1, "limit=-42 must clamp to 1, got " + negative.size());

      List<GuildDao.Guild> explicit = invokeBoundedSearch(dao, "", 0, 0, 0, 0, 15);
      require(explicit.size() == 15, "limit=15 must return 15, got " + explicit.size());
    }
  }

  private static void verifyMemberCountSortAndSoftDelete(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("member-sort.db");
    try (Database db = new Database(dbPath.toString())) {
      createSchema(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        // Alive characters 1..10, soft-deleted characters 11..13
        for (int i = 1; i <= 10; i++) {
          st.execute("INSERT INTO game_character(id,name,delete_at) VALUES(" + i + ",'Alive" + i + "',NULL)");
        }
        st.execute("INSERT INTO game_character(id,name,delete_at) VALUES(11,'Deleted1','2026-01-01')");
        st.execute("INSERT INTO game_character(id,name,delete_at) VALUES(12,'Deleted2','2026-01-02')");
        st.execute("INSERT INTO game_character(id,name,delete_at) VALUES(13,'Deleted3','2026-01-03')");

        // 4 guilds: Zero (0 alive + 2 deleted), OneA (1 alive), OneB (1 alive + 1 deleted), Three (3 alive)
        st.execute("INSERT INTO game_guild(id,guild_id,promotion,master_character_id,level,capacity,novice,hidden) "
            + "VALUES(101,'SortG_Three','p',1,5,30,0,0)");
        st.execute("INSERT INTO game_guild(id,guild_id,promotion,master_character_id,level,capacity,novice,hidden) "
            + "VALUES(102,'SortG_Zero','p',11,5,30,0,0)");
        st.execute("INSERT INTO game_guild(id,guild_id,promotion,master_character_id,level,capacity,novice,hidden) "
            + "VALUES(103,'SortG_OneB','p',4,5,30,0,0)");
        st.execute("INSERT INTO game_guild(id,guild_id,promotion,master_character_id,level,capacity,novice,hidden) "
            + "VALUES(104,'SortG_OneA','p',5,5,30,0,0)");

        // SortG_Three: 3 alive members
        st.execute("INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(1,101,'MASTER',1)");
        st.execute("INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(2,101,'MEMBER',2)");
        st.execute("INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(3,101,'MEMBER',3)");
        // SortG_Zero: 0 alive + 2 soft-deleted
        st.execute("INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(11,102,'MASTER',1)");
        st.execute("INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(12,102,'MEMBER',2)");
        // SortG_OneB: 1 alive + 1 soft-deleted
        st.execute("INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(4,103,'MASTER',1)");
        st.execute("INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(13,103,'MEMBER',2)");
        // SortG_OneA: 1 alive
        st.execute("INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(5,104,'MASTER',1)");
      }

      GuildDao dao = new GuildDao(db);
      List<String> asc = dao.search("SortG_", 0, 0, 0, 6).stream().map(GuildDao.Guild::id).toList();
      List<String> expectedAsc = List.of("SortG_Zero", "SortG_OneA", "SortG_OneB", "SortG_Three");
      require(expectedAsc.equals(asc), "alignType=6 order mismatch: " + asc);

      List<String> desc = dao.search("SortG_", 0, 0, 0, 7).stream().map(GuildDao.Guild::id).toList();
      List<String> expectedDesc = List.of("SortG_Three", "SortG_OneA", "SortG_OneB", "SortG_Zero");
      require(expectedDesc.equals(desc), "alignType=7 order mismatch: " + desc);
    }
  }

  private static void verifyExplainQueryPlanAndSqlShape(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("explain-plan.db");
    try (Database db = new Database(dbPath.toString())) {
      createSchema(db);
      try (Connection conn = db.open()) {
        String sqlDefault = invokeBuildSearchSql(conn, 0, 0);
        assertExplicitColumnsNoNotice(sqlDefault);
        require(!sqlDefault.contains("GROUP BY gm.guild_id"),
            "Non-member-count sort must not attach member aggregation join: " + sqlDefault);
        require(sqlDefault.endsWith("LIMIT ?"), "SQL must end with LIMIT ?: " + sqlDefault);

        for (int alignType : new int[] {6, 7}) {
          String sql = invokeBuildSearchSql(conn, 0, alignType);
          assertExplicitColumnsNoNotice(sql);
          require(sql.contains("LEFT JOIN (SELECT gm.guild_id, COUNT(*) AS member_count"),
              "alignType=" + alignType + " must use LEFT JOIN member aggregation: " + sql);
          require(sql.endsWith("LIMIT ?"), "SQL must end with LIMIT ?: " + sql);

          List<String> planLines = explainQueryPlan(conn, sql);
          String joinedPlan = String.join("\n", planLines).toUpperCase(Locale.ROOT);
          require(!joinedPlan.contains("CORRELATED SCALAR SUBQUERY"),
              "EXPLAIN QUERY PLAN for alignType=" + alignType
                  + " must not contain CORRELATED SCALAR SUBQUERY:\n" + joinedPlan);
          require(joinedPlan.contains("MATERIALIZE") || joinedPlan.contains("CO-ROUTINE")
                  || joinedPlan.contains("SUBQUERY") || joinedPlan.contains("MC"),
              "EXPLAIN QUERY PLAN for alignType=" + alignType
                  + " must show LEFT JOIN aggregation subquery:\n" + joinedPlan);
        }
      }
    }
  }

  private static void verifyFilterSemantics(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("filter-semantics.db");
    try (Database db = new Database(dbPath.toString())) {
      createSchema(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("INSERT INTO game_character(id,name,delete_at) VALUES(1,'MasterAlpha',NULL)");
        st.execute("INSERT INTO game_character(id,name,delete_at) VALUES(2,'MasterDeleted','2026-01-01')");
        st.execute("INSERT INTO game_guild(id,guild_id,promotion,master_character_id,level,capacity,novice,hidden) "
            + "VALUES(1,'AlphaGuild','JoinAlpha',1,10,30,0,0)");
        st.execute("INSERT INTO game_guild(id,guild_id,promotion,master_character_id,level,capacity,novice,hidden) "
            + "VALUES(2,'BetaGuild','JoinBeta',2,25,30,0,0)");
      }
      GuildDao dao = new GuildDao(db);
      require(dao.search("JoinAlpha", 1, 0, 0, 0).size() == 1, "searchIndex=1 must match promotion");
      require(dao.search("MasterAlpha", 2, 0, 0, 0).size() == 1, "searchIndex=2 must match alive master");
      require(dao.search("MasterDeleted", 2, 0, 0, 0).isEmpty(),
          "searchIndex=2 must not match soft-deleted master");
      require(dao.search("", 0, 15, 30, 0).size() == 1, "Level range [15, 30] must filter accurately");
    }
  }

  private static void assertExplicitColumnsNoNotice(String sql) {
    String lower = sql.toLowerCase(Locale.ROOT);
    require(!lower.contains("select g.*"), "SQL must not use SELECT g.*: " + sql);
    require(!lower.contains("notice_title"), "SQL must not read notice_title: " + sql);
    require(!lower.contains("notice_content"), "SQL must not read notice_content: " + sql);
    require(!lower.contains("notice_writer"), "SQL must not read notice_writer: " + sql);
    require(!lower.contains("notice_time"), "SQL must not read notice_time: " + sql);
  }

  private static List<String> explainQueryPlan(Connection conn, String sql) throws Exception {
    var lines = new ArrayList<String>();
    try (PreparedStatement ps = conn.prepareStatement("EXPLAIN QUERY PLAN " + sql)) {
      ps.setInt(1, 0);
      ps.setInt(2, 0);
      ps.setInt(3, 0);
      ps.setString(4, "%%");
      ps.setInt(5, 100);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          lines.add(rs.getString("detail"));
        }
      }
    }
    return lines;
  }

  private static void createSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character("
          + "id INTEGER PRIMARY KEY, name TEXT NOT NULL, delete_at TEXT)");
      st.execute("CREATE TABLE game_guild("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, guild_id TEXT NOT NULL UNIQUE,"
          + " promotion TEXT NOT NULL DEFAULT '', master_character_id INTEGER,"
          + " level INTEGER NOT NULL DEFAULT 1, capacity INTEGER NOT NULL DEFAULT 30,"
          + " novice INTEGER NOT NULL DEFAULT 0, hidden INTEGER NOT NULL DEFAULT 0,"
          + " notice_title TEXT NOT NULL DEFAULT '', notice_content TEXT NOT NULL DEFAULT '',"
          + " notice_writer TEXT NOT NULL DEFAULT '', notice_time INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE guild_member("
          + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL,"
          + " grade TEXT NOT NULL, joined_at INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE INDEX idx_guild_member_guild ON guild_member(guild_id)");
    }
  }

  private static long seedGuildBatch(Database db, int visibleCount) throws Exception {
    long firstNoticeGuildOid = -1L;
    String longNotice = "LongNoticeBody-".repeat(20);
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO game_guild(guild_id,promotion,master_character_id,level,capacity,novice,hidden,"
              + "notice_title,notice_content,notice_writer,notice_time) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
          Statement.RETURN_GENERATED_KEYS)) {
        for (int i = 1; i <= visibleCount; i++) {
          ps.setString(1, String.format("Guild_%03d", i));
          ps.setString(2, "Promo-" + i);
          ps.setLong(3, 0L);
          ps.setInt(4, (i % 10) + 1);
          ps.setInt(5, 30);
          ps.setInt(6, 0);
          ps.setInt(7, 0);
          ps.setString(8, i == 1 ? "NoticeTitle-001" : "Title-" + i);
          ps.setString(9, i == 1 ? longNotice : "Body-" + i);
          ps.setString(10, i == 1 ? "Writer001" : "W" + i);
          ps.setLong(11, 1700000000L + i);
          ps.executeUpdate();
          if (i == 1) {
            try (ResultSet keys = ps.getGeneratedKeys()) {
              require(keys.next(), "missing generated key");
              firstNoticeGuildOid = keys.getLong(1);
            }
          }
        }
        // Hidden guild
        ps.setString(1, "Guild_Hidden");
        ps.setString(2, "HiddenPromo");
        ps.setLong(3, 0L);
        ps.setInt(4, 5);
        ps.setInt(5, 30);
        ps.setInt(6, 0);
        ps.setInt(7, 1);
        ps.setString(8, "HiddenNotice");
        ps.setString(9, longNotice);
        ps.setString(10, "HiddenWriter");
        ps.setLong(11, 1700009998L);
        ps.executeUpdate();

        // Novice guild
        ps.setString(1, "Guild_Novice");
        ps.setString(2, "NovicePromo");
        ps.setLong(3, 0L);
        ps.setInt(4, 1);
        ps.setInt(5, 500);
        ps.setInt(6, 1);
        ps.setInt(7, 0);
        ps.setString(8, "NoviceNotice");
        ps.setString(9, longNotice);
        ps.setString(10, "NoviceWriter");
        ps.setLong(11, 1700009999L);
        ps.executeUpdate();
      }
      conn.commit();
    }
    return firstNoticeGuildOid;
  }

  @SuppressWarnings("unchecked")
  private static List<GuildDao.Guild> invokeBoundedSearch(
      GuildDao dao, String key, int mode, int minLvl, int maxLvl, int align, int limit)
      throws Exception {
    Method m = GuildDao.class.getDeclaredMethod(
        "search", String.class, int.class, int.class, int.class, int.class, int.class);
    m.setAccessible(true);
    return (List<GuildDao.Guild>) m.invoke(dao, key, mode, minLvl, maxLvl, align, limit);
  }

  private static String invokeBuildSearchSql(Connection conn, int searchIndex, int searchIndex2)
      throws Exception {
    Method m = GuildDao.class.getDeclaredMethod(
        "buildSearchSql", Connection.class, int.class, int.class);
    m.setAccessible(true);
    return (String) m.invoke(null, conn, searchIndex, searchIndex2);
  }

  private static int readStaticInt(String fieldName) throws Exception {
    Field f = GuildDao.class.getDeclaredField(fieldName);
    f.setAccessible(true);
    return f.getInt(null);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    }
  }
}
