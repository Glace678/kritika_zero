// 【模块职责】端到端验证 GuildHandler.searchGuilds、GuildDao.searchPublic 与 GuildSync 的 L072 防护接线。
// 【上游入口与下游输出】通过 500+ 公会临时 SQLite 库与真实 EmbeddedChannel 驱动 65315 请求并校验 24556 出站帧。
// 【线程模型与不变量】主线程顺序驱动，测试结束后清理临时目录与上下文，严守 65529B 单帧上限与存活成员口径。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改公会搜索 SQL、预算常量或编码格式后重跑本回归并确保退出码 0。
package org.jfzr.game;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.protocol.GuildCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.redteam.guards.L072_GuildSearchGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L072GuildSearchProdPathRegression {
  private static final int SEED_BULK_GUILDS = 520;
  private static final int WIRE_OVERSIZED_LEN = 4096;
  private static final int DAO_OVERSIZED_LEN = 65536;

  private L072GuildSearchProdPathRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l072-guild-search-prod-");
    var cfg = new ServerConfig("127.0.0.1", 39238, 39236, 39235,
        dir.resolve("prod.db").toString(), dir.toString(), ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "OK", "127.0.0.1", "INFO", false, 0, false, false, "", false, 6, 8, 30, 15,
        false, "", SoloBalance.VANILLA);
    try (var db = new Database(cfg.databasePath())) {
      seedFixture(dir, db);
      try (var ctx = new GameContext(cfg, db, WaveSpawner.prepareResourceRoot(dir.toString()))) {
        var handler = new GuildHandler(ctx);
        var dao = new GuildDao(db);
        Session searcher = onlineSession(ctx, "searcher", 1);

        verifyWildcardEscaping(handler, searcher);
        verifyOversizedAndControlInput(handler, dao, searcher);
        verifyFrameBudgetOn500PlusLongPromotions(handler, searcher);
        verifyLegitimateSearchSortAndAliveMemberCount(handler, searcher);
        System.out.println("PASS: L072GuildSearchProdPathRegression");
      }
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void verifyWildcardEscaping(GuildHandler handler, Session session) {
    List<Map<String, Object>> pctList = searchViaHandler(handler, session, "%", 0, 0, 0, 0);
    requireEqual(List.of("100%_Elite", "Combo\\%_Guild"), guildIds(pctList),
        "搜索 % 仅能命中字面含 % 的公会");

    List<Map<String, Object>> quadPct = searchViaHandler(handler, session, "%%%%", 0, 0, 0, 0);
    require(quadPct.isEmpty(), "搜索 %%%% 不得触发通配符全表扫描");

    List<Map<String, Object>> combo = searchViaHandler(handler, session, "\\%_", 0, 0, 0, 0);
    requireEqual(List.of("Combo\\%_Guild"), guildIds(combo), "搜索 \\%_ 仅能命中字面含 \\%_ 的公会");

    List<Map<String, Object>> under = searchViaHandler(handler, session, "Under_", 0, 0, 0, 0);
    requireEqual(List.of("Under_Score"), guildIds(under), "搜索 Under_ 仅能命中字面含 Under_ 的公会");
  }

  private static void verifyOversizedAndControlInput(
      GuildHandler handler, GuildDao dao, Session session) {
    String hugeWireTerm = "A".repeat(WIRE_OVERSIZED_LEN);
    Packet pkt = searchPacketViaHandler(handler, session, hugeWireTerm, 0, 0, 0, 0);
    require(pkt.body().length <= L072_GuildSearchGuard.SAFE_FRAME_BODY_BUDGET,
        "超长搜索词回包不得超帧预算");
    Map<String, Object> decoded = GuildCodec.decode(24556, pkt.body()).values();
    requireEqual(0L, ((Number) decoded.get("Result")).longValue(), "超长搜索词应返回合法 Result=0");

    String hugeDaoTerm = "B".repeat(DAO_OVERSIZED_LEN);
    List<GuildDao.SearchResult> daoHits = dao.searchPublic(hugeDaoTerm, 0, 0, 0, 0);
    require(daoHits.isEmpty(), "65536 字符搜索词经截断后应安全返回空结果");

    String controlTerm = "\r\n\t100%\r\n";
    List<Map<String, Object>> cleanHits = searchViaHandler(handler, session, controlTerm, 0, 0, 0, 0);
    requireEqual(List.of("100%_Elite"), guildIds(cleanHits), "剔除控制字符后应正常字面匹配 100%");
  }

  private static void verifyFrameBudgetOn500PlusLongPromotions(
      GuildHandler handler, Session session) {
    Packet pkt = searchPacketViaHandler(handler, session, "", 0, 0, 0, 0);
    int bodyLen = pkt.body().length;
    require(bodyLen <= L072_GuildSearchGuard.SAFE_FRAME_BODY_BUDGET,
        "500+ 公会空词搜索响应体必须 <= 60000B，实际=" + bodyLen);
    require(bodyLen < L072_GuildSearchGuard.FRAME_HARD_BODY_LIMIT,
        "响应体必须严格小于 65529B 硬上限，实际=" + bodyLen);

    Map<String, Object> decoded = GuildCodec.decode(24556, pkt.body()).values();
    List<Map<String, Object>> list = extractGuildList(decoded);
    require(!list.isEmpty() && list.size() < L072_GuildSearchGuard.DEFAULT_SEARCH_LIMIT,
        "超长公告公会列表应在 60000B 预算处安全截断，实际条数=" + list.size());
  }

  private static void verifyLegitimateSearchSortAndAliveMemberCount(
      GuildHandler handler, Session session) {
    List<Map<String, Object>> asc = searchViaHandler(handler, session, "SortG_", 0, 0, 0, 6);
    requireEqual(List.of("SortG_Zero", "SortG_OneA", "SortG_OneB", "SortG_Three"), guildIds(asc),
        "按成员数升序排序必须排除软删成员并保持原版语义");

    List<Map<String, Object>> desc = searchViaHandler(handler, session, "SortG_", 0, 0, 0, 7);
    requireEqual(List.of("SortG_Three", "SortG_OneA", "SortG_OneB", "SortG_Zero"), guildIds(desc),
        "按成员数降序排序必须排除软删成员并保持原版语义");

    Map<String, Object> zeroRow = asc.get(0);
    requireEqual(0L, ((Number) zeroRow.get("NumberOfGuildMember")).longValue(),
        "仅含软删成员的公会存活成员数必须为 0");
    requireEqual("", zeroRow.get("GuildMasterId"), "软删会长的公会不得透出已删会长名");

    Map<String, Object> threeRow = desc.get(0);
    requireEqual(3L, ((Number) threeRow.get("NumberOfGuildMember")).longValue(),
        "3 名存活成员的公会成员数必须为 3");
    requireEqual("Alive1", threeRow.get("GuildMasterId"), "存活会长名必须由单查询聚合返回");

    List<Map<String, Object>> byMaster = searchViaHandler(handler, session, "Alive5", 2, 0, 0, 0);
    requireEqual(List.of("SortG_OneA"), guildIds(byMaster), "按会长名搜索应命中存活会长");
    List<Map<String, Object>> byDeletedMaster =
        searchViaHandler(handler, session, "Deleted1", 2, 0, 0, 0);
    require(byDeletedMaster.isEmpty(), "按会长名搜索不得命中软删会长");
  }

  private static Packet searchPacketViaHandler(
      GuildHandler handler, Session session, String word, int type, int minLvl, int maxLvl,
      int align) {
    byte[] encoded = GuildCodec.encode(65315, GuildSync.m(
        "SearchWord", word,
        "SearchType", (long) type,
        "AlignType", (long) align,
        "MinimumLevel", (long) minLvl,
        "MaximumLevel", (long) maxLvl));
    boolean handled = handler.handle(session, 65315, Arrays.copyOf(encoded, encoded.length + 3));
    require(handled, "opcode 65315 must be handled");
    List<Packet> packets = drainFrames(session);
    return packets.stream()
        .filter(p -> p.opcode() == 24556)
        .findFirst()
        .orElseThrow(() -> new AssertionError("missing 24556 response packet"));
  }

  private static List<Map<String, Object>> searchViaHandler(
      GuildHandler handler, Session session, String word, int type, int minLvl, int maxLvl,
      int align) {
    Packet pkt = searchPacketViaHandler(handler, session, word, type, minLvl, maxLvl, align);
    return extractGuildList(GuildCodec.decode(24556, pkt.body()).values());
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> extractGuildList(Map<String, Object> decoded) {
    List<Map<String, Object>> rawList = (List<Map<String, Object>>) decoded.get("GuildList");
    var result = new ArrayList<Map<String, Object>>(rawList.size());
    for (Map<String, Object> item : rawList) {
      result.add((Map<String, Object>) item.get("Value"));
    }
    return result;
  }

  private static List<String> guildIds(List<Map<String, Object>> rows) {
    return rows.stream().map(row -> String.valueOf(row.get("GuildId"))).toList();
  }

  private static Session onlineSession(GameContext ctx, String id, int charId) {
    var session = new Session(id, new EmbeddedChannel(), Stage.GAME);
    session.characterId(charId);
    ctx.sessions().add(session);
    return session;
  }

  private static List<Packet> drainFrames(Session session) {
    var channel = (EmbeddedChannel) session.channel();
    channel.runPendingTasks();
    var packets = new ArrayList<Packet>();
    for (Object out = channel.readOutbound(); out != null; out = channel.readOutbound()) {
      var buf = (ByteBuf) out;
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

  private static void seedFixture(Path dir, Database db) throws Exception {
    var formula = dir.resolve("Common/Script/Formula");
    Files.createDirectories(formula);
    Files.writeString(formula.resolve("PlayerStatus.lua"),
        "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Basis = 100;\n"
            + "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Increment = 10;\n");
    Files.writeString(formula.resolve("UpdateStatus.lua"),
        "local hasFloatStatusList = { \"AttackPower\" }\n"
            + "function CommonStatusInit(actor)\nactor:SetFloat(\"AttackPower\", 100);\nend\n"
            + "function CalculatePlayerStatus(actor)\nactor:SetFloat(\"AttackPower\", 100);\nend\n");
    db.applySchema();
    createGuildTables(db);
    seedCharactersAndSpecialGuilds(db);
    seedBulkLongPromotionGuilds(db);
  }

  private static void createGuildTables(Database db) throws Exception {
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY,guild_id,promotion,"
          + "master_character_id,level,capacity,novice,hidden,notice_title,notice_content,"
          + "notice_writer,notice_time)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,"
          + "guild_id INTEGER,grade TEXT,title TEXT NOT NULL DEFAULT '',"
          + "memo TEXT NOT NULL DEFAULT '',joined_at INTEGER NOT NULL DEFAULT 0,"
          + "contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_novice_guild("
          + "character_id INTEGER PRIMARY KEY,state TEXT,updated_at INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT,source TEXT)");
      st.execute("INSERT OR REPLACE INTO guild_rule VALUES"
          + "('novice_leave_level','20','test'),('novice_join_level','1','test')");
      st.execute("INSERT OR REPLACE INTO account(id,login,password_hash) VALUES(1,'acc1','x')");
    }
  }

  private static void seedCharactersAndSpecialGuilds(Database db) throws Exception {
    try (var conn = db.open(); var st = conn.createStatement()) {
      for (int i = 1; i <= 10; i++) {
        st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,"
            + "exp,gold,dia,delete_at) VALUES(" + i + ",1," + i + ",'Alive" + i
            + "',0,50,0,0,0,NULL)");
      }
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,"
          + "exp,gold,dia,delete_at) VALUES(11,1,11,'Deleted1',0,50,0,0,0,'2026-01-01')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,"
          + "exp,gold,dia,delete_at) VALUES(12,1,12,'Deleted2',0,50,0,0,0,'2026-01-02')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,"
          + "exp,gold,dia,delete_at) VALUES(13,1,13,'Deleted3',0,50,0,0,0,'2026-01-03')");

      st.execute("INSERT INTO game_guild VALUES(101,'SortG_Three','p',1,5,30,0,0,'','','',0)");
      st.execute("INSERT INTO game_guild VALUES(102,'SortG_Zero','p',11,5,30,0,0,'','','',0)");
      st.execute("INSERT INTO game_guild VALUES(103,'SortG_OneB','p',4,5,30,0,0,'','','',0)");
      st.execute("INSERT INTO game_guild VALUES(104,'SortG_OneA','p',5,5,30,0,0,'','','',0)");
      st.execute("INSERT INTO game_guild VALUES(105,'100%_Elite','p',1,8,30,0,0,'','','',0)");
      st.execute("INSERT INTO game_guild VALUES(106,'Under_Score','p',2,8,30,0,0,'','','',0)");
      st.execute("INSERT INTO game_guild VALUES(107,'Combo\\%_Guild','p',3,8,30,0,0,'','','',0)");
      st.execute("INSERT INTO game_guild VALUES(108,'HiddenGuild','p',1,8,30,0,1,'','','',0)");
      st.execute("INSERT INTO game_guild VALUES(109,'NoviceGuild','p',1,1,500,1,0,'','','',0)");

      st.execute("INSERT INTO guild_member(character_id,guild_id,grade) VALUES(1,101,'MASTER')");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade) VALUES(2,101,'MEMBER')");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade) VALUES(3,101,'MEMBER')");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade) VALUES(11,102,'MASTER')");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade) VALUES(12,102,'MEMBER')");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade) VALUES(4,103,'MASTER')");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade) VALUES(13,103,'MEMBER')");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade) VALUES(5,104,'MASTER')");
    }
  }

  private static void seedBulkLongPromotionGuilds(Database db) throws Exception {
    String longPromo = "诚招高战力活跃成员共战公会副本与远征首领！".repeat(50);
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO game_guild(id,guild_id,promotion,master_character_id,level,capacity,"
              + "novice,hidden,notice_title,notice_content,notice_writer,notice_time)"
              + " VALUES(?,?,?,?,10,30,0,0,'','','',0)")) {
        for (int i = 0; i < SEED_BULK_GUILDS; i++) {
          ps.setLong(1, 1000L + i);
          ps.setString(2, String.format("Bulk_%04d", i));
          ps.setString(3, longPromo + "#" + i);
          ps.setLong(4, 1L);
          ps.addBatch();
        }
        ps.executeBatch();
      }
      conn.commit();
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void requireEqual(Object expected, Object actual, String message) {
    if (!java.util.Objects.equals(expected, actual)) {
      throw new AssertionError(
          "FAIL: " + message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }

  private static void deleteRecursive(Path root) {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort cleanup of temp test directory.
        }
      });
    } catch (Exception ignored) {
      // Best-effort cleanup of temp test directory.
    }
  }
}
