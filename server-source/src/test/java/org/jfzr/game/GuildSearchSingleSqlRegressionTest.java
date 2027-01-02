// 【模块职责】回归验证公会搜索 0xFF23 单 SQL 聚合投影、通配符转义、硬上限、单帧字节预算与角色级节流。
// 【上游入口与下游输出】在隔离临时 SQLite 库中驱动 GuildDao.searchPublicSummaries 与 GuildHandler(65315->24556) 并验证 FrameCodec 编解码。
// 【线程模型与不变量】单线程独立临时目录运行，测试结束关闭上下文并清理临时库，不触碰真实玩家存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改公会搜索 SQL、预算或冷却窗口后重跑本测试与 L132GuildSearchBoundsTest。
package org.jfzr.game;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.GuildCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.redteam.guards.L072_GuildSearchGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GuildSearchSingleSqlRegressionTest {
  private static final int OPCODE_SEARCH_REQ = 65315;
  private static final int OPCODE_SEARCH_RSP = 24556;

  private GuildSearchSingleSqlRegressionTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("guild-search-single-sql-");
    try {
      verifyWildcardEscapingAndHardLimit(tempDir.resolve("case1"));
      verifySingleSqlAccuracyPlanAndLatency(tempDir.resolve("case2"));
      verifyFrameBudgetAndPerCharacterThrottle(tempDir.resolve("case3"));
      System.out.println("PASS: GuildSearchSingleSqlRegressionTest all checks passed");
    } finally {
      deleteRecursive(tempDir);
    }
  }

  private static void verifyWildcardEscapingAndHardLimit(Path dir) throws Exception {
    Files.createDirectories(dir);
    try (Database db = openInitializedDb(dir, "case1.db")) {
      seedGuilds(db, 504, false, false);
      GuildDao dao = new GuildDao(db);

      List<GuildDao.PublicSummary> all = dao.searchPublicSummaries("", 0, 0, 0, 0, 50);
      require(all.size() == 50, "空词搜索 504 公会应硬上限返回 50 条，实际=" + all.size());
      require(dao.searchPublicSummaries("%", 0, 0, 0, 0, 50).isEmpty(), "无字面 % 时搜索 % 应返回 0 条");
      require(dao.searchPublicSummaries("_", 0, 0, 0, 0, 50).isEmpty(), "无字面 _ 时搜索 _ 应返回 0 条");

      insertLiteralWildcardGuilds(db);
      List<String> pctIds = dao.searchPublicSummaries("%", 0, 0, 0, 0, 50).stream()
          .map(GuildDao.PublicSummary::id).toList();
      require(List.of("LitPct%01").equals(pctIds), "搜索 % 仅命中字面 % 公会，实际=" + pctIds);
      List<String> underIds = dao.searchPublicSummaries("_", 0, 0, 0, 0, 50).stream()
          .map(GuildDao.PublicSummary::id).toList();
      require(List.of("LitUnder_02").equals(underIds), "搜索 _ 仅命中字面 _ 公会，实际=" + underIds);

      try (GameContext ctx = newContext(dir, dir.resolve("case1.db"), db)) {
        GuildHandler handler = new GuildHandler(ctx);
        List<Map<String, Object>> emptyRows = sendSearch(handler, onlineSession(ctx, "s1", 1), "", 0, 0);
        require(emptyRows.size() == 50, "0xFF23 空词搜索应返回 50 条，实际=" + emptyRows.size());
        List<Map<String, Object>> pctRows = sendSearch(handler, onlineSession(ctx, "s2", 2), "%", 0, 0);
        require(pctRows.size() == 1 && "LitPct%01".equals(guildIdOf(pctRows.get(0))),
            "0xFF23 搜索 % 仅命中 LitPct%01");
        List<Map<String, Object>> underRows = sendSearch(handler, onlineSession(ctx, "s3", 3), "_", 0, 0);
        require(underRows.size() == 1 && "LitUnder_02".equals(guildIdOf(underRows.get(0))),
            "0xFF23 搜索 _ 仅命中 LitUnder_02");
      }
      System.out.println("PASS Case 1: wildcard escaping & 50-row hard limit (504 guilds)");
    }
  }

  private static void verifySingleSqlAccuracyPlanAndLatency(Path dir) throws Exception {
    Files.createDirectories(dir);
    try (Database db = openInitializedDb(dir, "case2.db")) {
      seedGuilds(db, 504, true, false);
      try (Connection conn = db.open()) {
        for (int align : new int[] {0, 6, 7}) {
          String sql = invokeBuildPublicSummarySql(conn, 0, align);
          String plan = explainQueryPlan(conn, sql);
          require(!plan.contains("CORRELATED SCALAR SUBQUERY"),
              "align=" + align + " 不得含 CORRELATED SCALAR SUBQUERY:\n" + plan);
        }
      }

      try (GameContext ctx = newContext(dir, dir.resolve("case2.db"), db)) {
        GuildHandler handler = new GuildHandler(ctx);
        // 预热 delete_at 列探测缓存后，对 504 公会做端到端 0xFF23 实测
        sendSearch(handler, onlineSession(ctx, "w0", 1), "", 0, 0);
        long maxMs = 0L;
        int charId = 2;
        for (int align : new int[] {0, 6, 7}) {
          Session session = onlineSession(ctx, "perf-" + align, charId++);
          long startNs = System.nanoTime();
          List<Map<String, Object>> rows = sendSearch(handler, session, "", 0, align);
          long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
          maxMs = Math.max(maxMs, elapsedMs);
          require(rows.size() == 50, "align=" + align + " 应返回 50 条，实际=" + rows.size());
          verifyAccuracyForAlign(rows, align);
        }
        require(maxMs < 50L, "504 公会单次 0xFF23 搜索耗时应 < 50ms，实际=" + maxMs + "ms");
        System.out.println("PASS Case 2: single-SQL accuracy, no correlated subquery, maxLatencyMs=" + maxMs);
      }
    }
  }

  private static void verifyAccuracyForAlign(List<Map<String, Object>> rows, int align) {
    Map<String, Object> first = valueOf(rows.get(0));
    if (align == 7) {
      require("Guild001".equals(first.get("GuildId")), "align=7 首位应为活跃成员最多的 Guild001");
      require("Master001".equals(first.get("GuildMasterId")), "GuildMasterId 应与数据库一致");
      require(((Number) first.get("NumberOfGuildMember")).longValue() == 3L,
          "Guild001 存活成员数应排除软删除角色且为 3，实际=" + first.get("NumberOfGuildMember"));
    } else if (align == 6) {
      require(((Number) first.get("NumberOfGuildMember")).longValue() == 0L,
          "align=6 首位存活成员数应为 0（排除软删除角色），实际=" + first.get("NumberOfGuildMember"));
    } else {
      require("Guild001".equals(first.get("GuildId")), "align=0 首位应为 Guild001");
      require("Master001".equals(first.get("GuildMasterId")), "align=0 会长名应为 Master001");
      require(((Number) first.get("NumberOfGuildMember")).longValue() == 3L,
          "align=0 Guild001 存活成员数应为 3");
    }
  }

  private static void verifyFrameBudgetAndPerCharacterThrottle(Path dir) throws Exception {
    Files.createDirectories(dir);
    try (Database db = openInitializedDb(dir, "case3.db")) {
      seedGuilds(db, 50, false, true);
      try (GameContext ctx = newContext(dir, dir.resolve("case3.db"), db)) {
        GuildHandler handler = new GuildHandler(ctx);
        Session budgetSession = onlineSession(ctx, "budget", 1);
        Packet firstPacket = sendSearchRawPacket(handler, budgetSession, "", 0, 0);
        int bodyBytes = firstPacket.body().length;
        require(bodyBytes <= L072_GuildSearchGuard.SAFE_FRAME_BODY_BUDGET,
            "24556 帧体字节必须 <= 60000，实际=" + bodyBytes);
        require(bodyBytes < L072_GuildSearchGuard.FRAME_HARD_BODY_LIMIT,
            "24556 帧体字节必须 < 65529，实际=" + bodyBytes);
        byte[] framed = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, OPCODE_SEARCH_RSP, firstPacket.body());
        require(framed.length == bodyBytes + FrameCodec.HEADER_LEN, "FrameCodec 编帧长度异常");
        List<Map<String, Object>> decoded = decodeGuildList(firstPacket);
        require(!decoded.isEmpty() && decoded.size() < 50,
            "超长宣传语 50 公会应安全截断为非空前缀，实际条数=" + decoded.size());

        verifyThrottleSkipsDatabase(db, handler, onlineSession(ctx, "spammer", 2));
        System.out.println("PASS Case 3: frame budget (" + bodyBytes + "B, " + decoded.size()
            + " rows) & 500ms per-character throttle");
      }
    }
  }

  private static void verifyThrottleSkipsDatabase(
      Database db, GuildHandler handler, Session spammer) throws Exception {
    Packet initial = sendSearchRawPacket(handler, spammer, "", 0, 0);
    require(!decodeGuildList(initial).isEmpty(), "首请求应命中数据库并返回非空结果");

    // 临时重命名表以数学证明冷却期内后续 9 次 0xFF23 零数据库查询
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("ALTER TABLE game_guild RENAME TO game_guild_hidden");
      st.execute("ALTER TABLE game_character RENAME TO game_character_hidden");
    }
    try {
      for (int i = 0; i < 9; i++) {
        Packet throttled = sendSearchRawPacket(handler, spammer, "", 0, 0);
        var decoded = GuildCodec.decode(OPCODE_SEARCH_RSP, throttled.body()).values();
        require(((Number) decoded.get("Result")).longValue() == 0L, "节流响应 Result 应为 0");
        require(decodeGuildList(throttled).isEmpty(), "节流期第 " + (i + 2) + " 次请求应返回空列表");
      }
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("ALTER TABLE game_guild_hidden RENAME TO game_guild");
        st.execute("ALTER TABLE game_character_hidden RENAME TO game_character");
      }
    }

    Thread.sleep(550L);
    Packet afterCooldown = sendSearchRawPacket(handler, spammer, "", 0, 0);
    require(!decodeGuildList(afterCooldown).isEmpty(), "冷却期满后应恢复正常查库返回结果");
  }

  private static Database openInitializedDb(Path dir, String fileName) throws Exception {
    var formula = dir.resolve("Common/Script/Formula");
    Files.createDirectories(formula);
    Files.writeString(formula.resolve("PlayerStatus.lua"),
        "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Basis = 100;\nPlayerStatus[\"WARRIOR\"][\"MaxHp\"].Increment = 10;\n");
    Files.writeString(formula.resolve("UpdateStatus.lua"),
        "local hasFloatStatusList = { \"AttackPower\" }\nfunction CommonStatusInit(actor)\n"
            + "actor:SetFloat(\"AttackPower\", 100);\nend\nfunction CalculatePlayerStatus(actor)\n"
            + "actor:SetFloat(\"AttackPower\", 100);\nend\n");
    Database db = new Database(dir.resolve(fileName).toString());
    db.applySchema();
    return db;
  }

  private static GameContext newContext(Path dir, Path dbPath, Database db) {
    ServerConfig cfg = new ServerConfig("127.0.0.1", 39238, 39236, 39235,
        dbPath.toString(), dir.toString(), ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "OK",
        "127.0.0.1", "INFO", false, 0, false, false, "", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
    return new GameContext(cfg, db, WaveSpawner.prepareResourceRoot(dir.toString()));
  }

  private static void seedGuilds(
      Database db, int count, boolean withSoftDeletedMembers, boolean withLongPromotions)
      throws Exception {
    String longPromo = "诚招高战力活跃成员共战公会副本与远征首领！".repeat(45);
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try (Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE IF NOT EXISTS game_guild("
            + "id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL UNIQUE, promotion TEXT NOT NULL DEFAULT '',"
            + " master_character_id INTEGER, level INTEGER NOT NULL DEFAULT 1,"
            + " capacity INTEGER NOT NULL DEFAULT 30, novice INTEGER NOT NULL DEFAULT 0,"
            + " hidden INTEGER NOT NULL DEFAULT 0, notice_title TEXT NOT NULL DEFAULT '',"
            + " notice_content TEXT NOT NULL DEFAULT '', notice_writer TEXT NOT NULL DEFAULT '',"
            + " notice_time INTEGER NOT NULL DEFAULT 0)");
        st.execute("CREATE TABLE IF NOT EXISTS guild_member("
            + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, grade TEXT NOT NULL,"
            + " title TEXT NOT NULL DEFAULT '', memo TEXT NOT NULL DEFAULT '',"
            + " joined_at INTEGER NOT NULL DEFAULT 0, contribution INTEGER NOT NULL DEFAULT 0,"
            + " coin INTEGER NOT NULL DEFAULT 0)");
        st.execute("CREATE INDEX IF NOT EXISTS idx_guild_member_guild ON guild_member(guild_id)");
        st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'tester','x')");
      }
      try (PreparedStatement charPs = conn.prepareStatement(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold,delete_at)"
              + " VALUES(?,1,?,?,1,50,0,100,?)");
          PreparedStatement guildPs = conn.prepareStatement(
              "INSERT INTO game_guild(id,guild_id,promotion,master_character_id,level,capacity,novice,hidden)"
                  + " VALUES(?,?,?,?,?,30,0,0)");
          PreparedStatement memberPs = conn.prepareStatement(
              "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(?,?,?,100)")) {
        for (int i = 1; i <= count; i++) {
          charPs.setLong(1, i);
          charPs.setInt(2, i);
          charPs.setString(3, String.format("Master%03d", i));
          charPs.setString(4, (withSoftDeletedMembers && i == 2) ? "2026-01-01" : null);
          charPs.addBatch();

          guildPs.setLong(1, i);
          guildPs.setString(2, String.format("Guild%03d", i));
          guildPs.setString(3, withLongPromotions ? longPromo + "#" + i : "Promo" + i);
          guildPs.setLong(4, i);
          guildPs.setInt(5, (i % 10) + 1);
          guildPs.addBatch();

          memberPs.setLong(1, i);
          memberPs.setLong(2, i);
          memberPs.setString(3, "MASTER");
          memberPs.addBatch();
        }
        if (withSoftDeletedMembers) {
          seedExtraMembersForGuild1(charPs, memberPs);
        }
        charPs.executeBatch();
        guildPs.executeBatch();
        memberPs.executeBatch();
      }
      conn.commit();
    }
  }

  private static void seedExtraMembersForGuild1(
      PreparedStatement charPs, PreparedStatement memberPs) throws Exception {
    for (int extra = 0; extra < 3; extra++) {
      long cid = 10_000L + extra;
      charPs.setLong(1, cid);
      charPs.setInt(2, (int) cid);
      charPs.setString(3, "Extra" + extra);
      charPs.setString(4, extra == 2 ? "2026-01-02" : null);
      charPs.addBatch();

      memberPs.setLong(1, cid);
      memberPs.setLong(2, 1L);
      memberPs.setString(3, "NORMAL");
      memberPs.addBatch();
    }
  }

  private static void insertLiteralWildcardGuilds(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO game_guild(id,guild_id,promotion,master_character_id,level,capacity,novice,hidden)"
          + " VALUES(9001,'LitPct%01','PromoPct',1,5,30,0,0)");
      st.execute("INSERT INTO game_guild(id,guild_id,promotion,master_character_id,level,capacity,novice,hidden)"
          + " VALUES(9002,'LitUnder_02','PromoUnder',2,5,30,0,0)");
    }
  }

  private static Session onlineSession(GameContext ctx, String id, int characterId) {
    Session session = new Session(id, new EmbeddedChannel(), Stage.GAME);
    session.characterId(characterId);
    ctx.sessions().add(session);
    return session;
  }

  private static List<Map<String, Object>> sendSearch(
      GuildHandler handler, Session session, String word, int searchType, int alignType) {
    return decodeGuildList(sendSearchRawPacket(handler, session, word, searchType, alignType));
  }

  private static Packet sendSearchRawPacket(
      GuildHandler handler, Session session, String word, int searchType, int alignType) {
    byte[] req = GuildCodec.encode(
        OPCODE_SEARCH_REQ,
        GuildSync.m(
            "SearchWord", word,
            "SearchType", (long) searchType,
            "AlignType", (long) alignType,
            "MinimumLevel", 0L,
            "MaximumLevel", 0L));
    require(
        handler.handle(session, OPCODE_SEARCH_REQ, Arrays.copyOf(req, req.length + 3)),
        "GuildHandler 必须处理 65315");
    List<Packet> frames = drainFrames(session);
    return frames.stream()
        .filter(p -> p.opcode() == OPCODE_SEARCH_RSP)
        .findFirst()
        .orElseThrow(() -> new AssertionError("未收到 24556 搜索响应帧"));
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> decodeGuildList(Packet packet) {
    Map<String, Object> values = GuildCodec.decode(OPCODE_SEARCH_RSP, packet.body()).values();
    return (List<Map<String, Object>>) values.get("GuildList");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> valueOf(Map<String, Object> entry) {
    return (Map<String, Object>) entry.get("Value");
  }

  private static String guildIdOf(Map<String, Object> entry) {
    return (String) valueOf(entry).get("GuildId");
  }

  private static List<Packet> drainFrames(Session session) {
    EmbeddedChannel channel = (EmbeddedChannel) session.channel();
    channel.runPendingTasks();
    List<Packet> packets = new ArrayList<>();
    for (Object out = channel.readOutbound(); out != null; out = channel.readOutbound()) {
      ByteBuf buf = (ByteBuf) out;
      try {
        byte[] frame = new byte[buf.readableBytes()];
        buf.readBytes(frame);
        int opcode = (frame[4] & 255) | ((frame[5] & 255) << 8);
        packets.add(new Packet(opcode, Arrays.copyOfRange(frame, 6, frame.length)));
      } finally {
        buf.release();
      }
    }
    return packets;
  }

  private static String invokeBuildPublicSummarySql(Connection conn, int searchIndex, int alignType)
      throws Exception {
    Method m = GuildDao.class.getDeclaredMethod(
        "buildPublicSummarySearchSql", Database.class, Connection.class, int.class, int.class);
    m.setAccessible(true);
    return (String) m.invoke(null, null, conn, searchIndex, alignType);
  }

  private static String explainQueryPlan(Connection conn, String sql) throws Exception {
    List<String> lines = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement("EXPLAIN QUERY PLAN " + sql)) {
      ps.setInt(1, 0);
      ps.setInt(2, 0);
      ps.setInt(3, 0);
      ps.setString(4, "%%");
      ps.setInt(5, 50);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          lines.add(rs.getString("detail"));
        }
      }
    }
    return String.join("\n", lines).toUpperCase(Locale.ROOT);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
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
          // 临时测试目录尽力清理
        }
      });
    }
  }
}
