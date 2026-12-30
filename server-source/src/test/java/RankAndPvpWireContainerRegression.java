// 【模块职责】逐字节校验 RankSystem 全部含列表路由与 PvP 0x6897 榜的实库非空容器及空库零容器契约。
// 【上游入口与下游输出】经 P12WaveRouter.dispatch 发送真实 C2S 包，使用隔离临时 SQLite 库验证 S2C 二进制流。
// 【线程模型与不变量】单线程串行断言每条路由 reader.remaining()==0、计数与数组长度严格一致、空库零假值。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 RankSystem 或 PvP 0x6897 编码后必须运行本回归。

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.FieldSpec;
import org.jfzr.protocol.P12BinaryWireCodec.RouteSchema;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.pvp.RankingWireEncoder;
import org.jfzr.session.Session;

public final class RankAndPvpWireContainerRegression {
  private static final int[] RANK_LIST_OPCODES = {
    RankingPersistenceService.OP_MY_DPS,
    RankingPersistenceService.OP_WB_INDIV_RANK,
    RankingPersistenceService.OP_WB_GUILD_RANK,
    RankingPersistenceService.OP_WB_INDIV_MY,
    RankingPersistenceService.OP_MY_DPS_STAGE,
    RankingPersistenceService.OP_MENTOR_TOP100,
    RankingPersistenceService.OP_TOP100_DPS_STAGE,
    RankingPersistenceService.OP_VIP_RANK,
    RankingPersistenceService.OP_GUILD_COMP_RANK,
    RankingPersistenceService.OP_CHAOS_TOP100,
    RankingPersistenceService.OP_MENTOR_MY,
    RankingPersistenceService.OP_CHAOS_MY,
    RankingPersistenceService.OP_WB_CONTRIB,
    RankingPersistenceService.OP_KIRENOS_TOP100,
    RankingPersistenceService.OP_KIRENOS_MY,
    RankingPersistenceService.OP_KIRENOS_PAST,
    RankingPersistenceService.OP_GUILD_BOSS_RANK,
    RankingPersistenceService.OP_TOP100_DPS,
    RankingPersistenceService.OP_PAST_DPS
  };

  private static int assertions;

  private RankAndPvpWireContainerRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("RankAndPvpWireContainerRegression failed: " + label);
    }
  }

  private static Session makeSession(int charId, String name) {
    Session s = new Session("rank-wire-" + charId, null, null);
    s.characterId(charId);
    s.accountId(charId);
    s.playerSerial(charId + 80000);
    s.account(name);
    return s;
  }

  private static Packet dispatchSingle(Database db, Session session, int opcode) {
    List<Packet> sink = new ArrayList<>();
    check(P12WaveRouter.dispatch(db, session, new Packet(opcode, new byte[0]), sink::add),
        "dispatched 0x" + Integer.toHexString(opcode));
    P12WaveRouter.flushBatchEngine(db);
    check(sink.size() == 1, "single reply for 0x" + Integer.toHexString(opcode));
    return sink.get(0);
  }

  private static Map<String, Object> decodeRouteByteByByte(int c2sOp, byte[] body) {
    RouteSchema schema = P12BinaryWireCodec.route(c2sOp);
    check(schema != null && schema.emitsReply(), "schema exists for 0x" + Integer.toHexString(c2sOp));
    PacketReader reader = new PacketReader(body);
    Map<String, Object> decoded = new LinkedHashMap<>();
    for (FieldSpec field : schema.fields()) {
      Object val = switch (field.type()) {
        case "bool" -> reader.u8() != 0;
        case "u8", "i8" -> reader.u8();
        case "u16", "i16" -> reader.u16();
        case "u32", "i32" -> reader.u32();
        case "u64", "i64" -> reader.u64();
        case "wstring" -> readWstr(reader);
        case "struct_hdr" -> {
          check(reader.u16() == field.tag16() && reader.u16() == field.type16(),
              "struct_hdr " + field.name());
          yield field.tag16() + ":" + field.type16();
        }
        case "date_time" -> {
          check(reader.u16() == field.tag16()
              && reader.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG, "date_time " + field.name());
          yield reader.u64();
        }
        case "array" -> decodeArray(c2sOp, field, reader);
        case "map" -> decodeMap(c2sOp, field, reader);
        default -> throw new IllegalArgumentException("Unsupported type: " + field.type());
      };
      String key = decoded.containsKey(field.name()) ? field.indexedKey() : field.name();
      decoded.put(key, val);
    }
    check(reader.remaining() == 0,
        "reader.remaining()==0 for 0x" + Integer.toHexString(c2sOp) + " rem=" + reader.remaining());
    return decoded;
  }

  private static List<Map<String, Object>> decodeArray(
      int c2sOp, FieldSpec field, PacketReader reader) {
    check(reader.u16() == field.tag16(), "array tag " + field.name());
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "array type " + field.name());
    int count = (int) reader.u32();
    List<Map<String, Object>> items = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i), "item tag " + i);
      int elemType = reader.u16();
      items.add(decodeElement(c2sOp, field.name(), elemType, reader));
    }
    return items;
  }

  private static Map<String, Object> decodeElement(
      int c2sOp, String fieldName, int elemType, PacketReader reader) {
    Map<String, Object> item = new LinkedHashMap<>();
    if (c2sOp == PvpMatchService.OP_RANK_LIST) {
      check(elemType == RankingWireEncoder.PVP_RANK_TYPE16, "pvp elemType16");
      item.put("RankNumber", reader.u32());
      item.put("OidPlayer", reader.u64());
      item.put("PlayerId", readWstr(reader));
      item.put("BattlePoint", reader.u32());
      item.put("PvpGradeNumber", reader.u32());
      item.put("WinCount", reader.u32());
      item.put("LoseCount", reader.u32());
      item.put("DrawCount", reader.u32());
      item.put("WinningStreak", reader.u32());
      return item;
    }
    if (elemType == RankingWireEncoder.DPS_RANK_TYPE16) {
      item.put("RankNumber", reader.u32());
      item.put("OidPlayer", reader.u64());
      item.put("PlayerId", readWstr(reader));
      item.put("Level", reader.u32());
      item.put("ClassType", reader.u32());
      item.put("Dps", reader.u64());
      item.put("GuildName", readWstr(reader));
      int dtTag = reader.u16();
      check(dtTag == RankingWireEncoder.CREATED_DATE_TAG16
          || dtTag == RankingWireEncoder.DPS_UPDATED_DATE_TAG16, "dps date tag");
      check(reader.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG, "dps date type");
      item.put("DateTime", reader.u64());
      item.put("IsOvercome", reader.u8() != 0);
      return item;
    }
    if (elemType == RankingWireEncoder.DPS_STAGE_RANK_TYPE16) {
      item.put("RankNumber", reader.u32());
      item.put("OidPlayer", reader.u64());
      item.put("PlayerId", readWstr(reader));
      item.put("Level", reader.u32());
      item.put("StageGroupId", readWstr(reader));
      item.put("ClassType", reader.u32());
      item.put("DpsInStage", reader.u64());
      item.put("IsOvercome", reader.u8() != 0);
      return item;
    }
    if (elemType == RankingWireEncoder.GUILD_COMP_RANK_TYPE16) {
      item.put("Rank", reader.u32());
      item.put("GuildLevel", reader.u32());
      item.put("GuildName", readWstr(reader));
      item.put("GuildMasterName", readWstr(reader));
      item.put("RatingPoint", reader.u32());
      item.put("WarPoint", reader.u32());
      return item;
    }
    if (elemType == RankingWireEncoder.VIP_RANK_TYPE16) {
      item.put("RankNumber", reader.u32());
      item.put("PlayerName", readWstr(reader));
      item.put("UseCashAmount", reader.u32());
      return item;
    }
    if (elemType == RankingWireEncoder.WB_RANK_TYPE16) {
      boolean isGuild = c2sOp == RankingPersistenceService.OP_WB_GUILD_RANK
          || "GuildRank".equals(fieldName);
      item.put("Rank", reader.u32());
      item.put("Id", reader.u64());
      item.put("Name", readWstr(reader));
      if (!isGuild) {
        item.put("ClassType", reader.u32());
      }
      item.put("Damage", reader.u64());
      return item;
    }
    if (elemType == RankingWireEncoder.MENTOR_RANK_TYPE16) {
      item.put("Rank", reader.u32());
      item.put("OidPlayer", reader.u64());
      item.put("PlayerName", readWstr(reader));
      item.put("Points", reader.u32());
      return item;
    }
    if (elemType == RankingWireEncoder.CHAOS_RANK_TYPE16) {
      item.put("Rank", reader.u32());
      item.put("OidPlayer", reader.u64());
      item.put("PlayerId", readWstr(reader));
      item.put("Level", reader.u32());
      item.put("ClassType", reader.u32());
      item.put("Dps", reader.u64());
      item.put("ClearTimeMs", reader.u64());
      item.put("IsOvercome", reader.u8() != 0);
      return item;
    }
    throw new AssertionError("Unexpected elemType16=" + elemType + " op=0x" + Integer.toHexString(c2sOp));
  }

  private static Map<Long, List<Long>> decodeMap(
      int c2sOp, FieldSpec field, PacketReader reader) {
    check(reader.u16() == field.tag16(), "map tag " + field.name());
    check(reader.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "map type " + field.name());
    int count = (int) reader.u32();
    Map<Long, List<Long>> map = new LinkedHashMap<>();
    for (int i = 0; i < count; i++) {
      long key = reader.u32();
      check(reader.u16() == P12BinaryWireCodec.mapValueTag16(i), "map val tag " + i);
      check(reader.u16() == RankingWireEncoder.PVP_RECORD_VALUE_TYPE16, "map val type16");
      long wins = reader.u32();
      long losses = reader.u32();
      map.put(key, List.of(wins, losses));
    }
    return map;
  }

  private static String readWstr(PacketReader reader) {
    int units = reader.u16();
    check(units >= 1 && units * 2 <= reader.remaining(), "valid wstring units=" + units);
    byte[] raw = reader.bytes(units * 2);
    check(raw[raw.length - 1] == 0 && raw[raw.length - 2] == 0, "null-terminated wstring");
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> asList(Map<String, Object> decoded, String key) {
    return (List<Map<String, Object>>) decoded.get(key);
  }

  private static long asLong(Map<String, Object> decoded, String key) {
    return ((Number) decoded.get(key)).longValue();
  }

  private static void verifyEmptyDbContract(Database db) {
    Session session = makeSession(1001, "EmptyHero");
    for (int op : RANK_LIST_OPCODES) {
      Packet reply = dispatchSingle(db, session, op);
      Map<String, Object> decoded = decodeRouteByteByByte(op, reply.body());
      for (FieldSpec f : P12BinaryWireCodec.route(op).fields()) {
        if ("array".equals(f.type())) {
          check(asList(decoded, f.name()).isEmpty(), "empty db array empty op=0x" + Integer.toHexString(op));
        }
      }
      if (op == RankingPersistenceService.OP_GUILD_COMP_RANK) {
        check(asLong(decoded, "RankListCount") == 0L, "empty 0x5D80 RankListCount==0");
      }
    }
    Packet pvpReply = dispatchSingle(db, session, PvpMatchService.OP_RANK_LIST);
    check(pvpReply.opcode() == 0x180A, "0x6897 replies 0x180A");
    Map<String, Object> pvp = decodeRouteByteByByte(PvpMatchService.OP_RANK_LIST, pvpReply.body());
    check(asList(pvp, "TopRankList").isEmpty(), "empty 0x6897 TopRankList empty");
    check(asList(pvp, "MyRankList").isEmpty(), "empty 0x6897 MyRankList empty");
    check(((Map<?, ?>) pvp.get("PvpRecordInfos")).isEmpty(), "empty 0x6897 PvpRecordInfos empty");
    check(asLong(pvp, "ListCount") == 0L, "empty 0x6897 ListCount==0");
    check(asLong(pvp, "PvpRankUpdataTime") > 0L, "empty 0x6897 PvpRankUpdataTime > 0");
  }

  private static void seedAllTables(Database db, P12WaveStateDao dao) throws Exception {
    RankingPersistenceService.recordDps(dao, 1001, "Alpha", 1, 70, "GLOBAL", "SkyGuild", 500000L, 12000L, true);
    RankingPersistenceService.recordDps(dao, 1002, "Beta", 2, 68, "GLOBAL", "IronGuild", 320000L, 15000L, false);
    RankingPersistenceService.recordDps(dao, 1001, "Alpha", 1, 70, "KIRENOS", "SkyGuild", 410000L, 18000L, true);
    RankingPersistenceService.recordDps(dao, 1001, "Alpha", 1, 70, "CHAOS_TOWER", "SkyGuild", 290000L, 21000L, false);

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character (id INTEGER PRIMARY KEY, name TEXT)");
      st.execute("INSERT INTO game_character(id, name) VALUES (1001, 'Alpha'), (1002, 'Beta')");
      st.execute("CREATE TABLE IF NOT EXISTS game_guild "
          + "(id INTEGER PRIMARY KEY, guild_id TEXT, level INTEGER, notice_writer TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member (character_id INTEGER PRIMARY KEY, guild_id INTEGER)");
      st.execute("INSERT INTO game_guild VALUES (1, 'SkyGuild', 15, 'Alpha'), (2, 'IronGuild', 12, 'Beta')");
      st.execute("INSERT INTO guild_member VALUES (1001, 1), (1002, 2)");
      st.execute("CREATE TABLE IF NOT EXISTS character_vip (character_id INTEGER PRIMARY KEY, vip_point INTEGER)");
      st.execute("INSERT INTO character_vip VALUES (1001, 8800), (1002, 4200)");
      st.execute("CREATE TABLE IF NOT EXISTS wb_damage_log ("
          + "instance_id INTEGER NOT NULL, character_id INTEGER NOT NULL, player_name TEXT NOT NULL, "
          + "guild_id INTEGER NOT NULL, class_type INTEGER NOT NULL, total_damage INTEGER NOT NULL, "
          + "hit_count INTEGER NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(instance_id, character_id))");
      st.execute("INSERT INTO wb_damage_log VALUES "
          + "(1, 1001, 'Alpha', 1, 1, 900000, 10, 1), (1, 1002, 'Beta', 2, 2, 600000, 8, 1)");
      st.execute("CREATE TABLE IF NOT EXISTS p12_mentor_registration ("
          + "id INTEGER PRIMARY KEY, character_id INTEGER, actor_name TEXT, active INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS p12_mentor_binding ("
          + "id INTEGER PRIMARY KEY, mentor_id INTEGER, apprentice_id INTEGER, milestone_points INTEGER)");
      st.execute("INSERT INTO p12_mentor_registration VALUES (1, 1001, 'Alpha', 1)");
      st.execute("INSERT INTO p12_mentor_binding VALUES (1, 1001, 1002, 350)");
    }
    dao.upsertGuildCompetition(1001, RankingPersistenceService.MODE_GUILD_COMPETITION, 1200, 5);
    dao.upsertGuildCompetition(1002, RankingPersistenceService.MODE_GUILD_COMPETITION, 800, 3);
    dao.upsertGuildCompetition(1001, RankingPersistenceService.MODE_GUILD_BOSS, 2500, 4);

    var q1 = PvpMatchService.enqueue(dao, 1001, "Alpha", "RANKED_1V1");
    var q2 = PvpMatchService.enqueue(dao, 1002, "Beta", "RANKED_1V1");
    check(!q1.matched() && q2.matched(), "pvp pair matched");
    PvpMatchService.settleMatch(dao, q2.roomSerial(), 1001, 1002, false);
  }

  private static void verifyPopulatedDbContract(Database db) {
    Session alpha = makeSession(1001, "Alpha");
    for (int op : RANK_LIST_OPCODES) {
      Packet reply = dispatchSingle(db, alpha, op);
      Map<String, Object> decoded = decodeRouteByteByByte(op, reply.body());
      for (FieldSpec f : P12BinaryWireCodec.route(op).fields()) {
        if ("array".equals(f.type())) {
          List<Map<String, Object>> list = asList(decoded, f.name());
          check(!list.isEmpty(), "populated db array non-empty op=0x"
              + Integer.toHexString(op) + " field=" + f.name());
        }
      }
      if (op == RankingPersistenceService.OP_GUILD_COMP_RANK) {
        int infoSize = asList(decoded, "Infos").size();
        check(infoSize == 2 && asLong(decoded, "RankListCount") == infoSize,
            "0x5D80 RankListCount==" + infoSize);
      }
    }

    Packet pvpReply = dispatchSingle(db, alpha, PvpMatchService.OP_RANK_LIST);
    check(pvpReply.opcode() == 0x180A, "populated 0x6897 replies 0x180A");
    Map<String, Object> pvp = decodeRouteByteByByte(PvpMatchService.OP_RANK_LIST, pvpReply.body());
    List<Map<String, Object>> top = asList(pvp, "TopRankList");
    List<Map<String, Object>> mine = asList(pvp, "MyRankList");
    @SuppressWarnings("unchecked")
    Map<Long, List<Long>> records = (Map<Long, List<Long>>) pvp.get("PvpRecordInfos");
    check(top.size() == 2, "0x6897 TopRankList size==2");
    check(asLong(pvp, "ListCount") == top.size(), "0x6897 ListCount==TopRankList.size()");
    check("Alpha".equals(top.get(0).get("PlayerId")), "0x6897 #1 is Alpha");
    check(mine.size() == 1 && "Alpha".equals(mine.get(0).get("PlayerId")), "0x6897 MyRankList has Alpha");
    check(records.size() == 1 && records.get(1L).equals(List.of(1L, 0L)), "0x6897 PvpRecordInfos 1W 0L");
    check(asLong(pvp, "PvpRankUpdataTime") > 0L, "0x6897 PvpRankUpdataTime > 0");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("rank-pvp-wire-");
    Path dbPath = dir.resolve("rank_pvp_wire.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      verifyEmptyDbContract(db);
      seedAllTables(db, dao);
      verifyPopulatedDbContract(db);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: RankAndPvpWireContainerRegression (" + assertions + " assertions)");
  }
}
