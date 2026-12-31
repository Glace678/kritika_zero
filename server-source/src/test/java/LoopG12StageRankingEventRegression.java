// 【模块职责】验证 Loop G12 真实波次/竞技场排位、分级领奖前置与防重领、账号限次、观战及大厅状态机。
// 【上游入口与下游输出】在独立临时 SQLite 库中通过 P12WaveRouter 派发真实报文并校验落库与解包字段。
// 【线程模型与不变量】单 JVM 隔离临时库，测试结束恢复时钟并清理临时文件，不触碰玩家存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 G12 排位、领奖、限次或大厅状态机后运行本回归与 P12AllWavesRegression。

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveHandlers;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.feature.StageG12LifecycleBridge;
import org.jfzr.feature.StageGradedRewardStore;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.feature.StageRankingStore;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.UniversalStageCatalog;

public final class LoopG12StageRankingEventRegression {
  private static int assertions;

  private LoopG12StageRankingEventRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("Loop G12 regression failed: " + label);
    }
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload, int sequence) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = (byte) sequence;
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    int checksum = 0;
    for (int offset = 0; offset < frame.length - 2; offset++) {
      checksum ^= Byte.toUnsignedInt(frame[offset]) << 8;
      for (int bit = 0; bit < Byte.SIZE; bit++) {
        int poly = (checksum & 0x8000) == 0 ? 0 : 0x8005;
        checksum = ((checksum << 1) ^ poly) & 0xFFFF;
      }
    }
    body[payload.length + 1] = (byte) (checksum >>> 8);
    body[payload.length + 2] = (byte) checksum;
    return body;
  }

  private static Session makeSession(int charId, long accountId, int serial, String accountName) {
    Session session = new Session("g12-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.playerSerial(serial);
    session.account(accountName);
    return session;
  }

  private static Map<String, Object> dispatchAndDecode(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled, "dispatched op=0x" + Integer.toHexString(opcode));
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    if (!schema.emitsReply()) {
      return Map.of();
    }
    if (opcode == P12CombatStageService.OP_WATCH_STAGE
        && session.channel() != null
        && session.channel().isActive()) {
      check(sink.size() == 2, "online watch emits WatchStage + WatchLoadEnd");
      check(sink.get(0).opcode() == 65164
          && sink.get(1).opcode() == StageLobbyStateStore.S2C_WATCH_LOAD_END,
          "online watch emits 65164 then 27408");
      Map<String, Object> loadEnd =
          P12BinaryWireCodec.decodeS2c(StageLobbyStateStore.S2C_WATCH_LOAD_END, sink.get(1).body());
      check(loadEnd.get("StartPosition") instanceof List<?> pos && pos.size() == 3
          && loadEnd.get("StartDirection") instanceof List<?> dir && dir.size() == 3,
          "WatchLoadEnd encodes StartPosition and StartDirection vec3f");
    } else {
      check(sink.size() == 1, "single reply for op=0x" + Integer.toHexString(opcode));
    }
    byte[] replyBody = sink.get(0).body();
    if (isContainerBearingStageOp(opcode)) {
      return decodeContainerReply(opcode, schema, replyBody);
    }
    return P12BinaryWireCodec.decodeReply(schema, replyBody);
  }

  private static boolean isContainerBearingStageOp(int opcode) {
    return StageRankingStore.supportsStageRank(opcode)
        || opcode == P12CombatStageService.OP_LIST_ACCOUNT_STAGE_LIMIT
        || opcode == P12CombatStageService.OP_REQUEST_GRADED_REWARD
        || opcode == P12CombatStageService.OP_WATCH_STAGE;
  }

  private static Map<String, Object> decodeContainerReply(
      int opcode, P12BinaryWireCodec.RouteSchema schema, byte[] body) {
    PacketReader reader = new PacketReader(body);
    LinkedHashMap<String, Object> decoded = new LinkedHashMap<>();
    boolean hasNonEmptyContainer = false;
    for (P12BinaryWireCodec.FieldSpec field : schema.fields()) {
      Object value = readFieldWithContainers(opcode, field, reader);
      if (value instanceof List<?> list && !list.isEmpty()) {
        hasNonEmptyContainer = true;
      } else if (value instanceof Map<?, ?> map && !map.isEmpty()) {
        hasNonEmptyContainer = true;
      }
      decoded.put(field.name(), value);
    }
    check(reader.remaining() == 0, "no trailing bytes for op=0x" + Integer.toHexString(opcode));
    if (!hasNonEmptyContainer) {
      P12BinaryWireCodec.decodeReply(schema, body);
    }
    return decoded;
  }

  private static Object readFieldWithContainers(
      int opcode, P12BinaryWireCodec.FieldSpec field, PacketReader reader) {
    return switch (field.type()) {
      case "bool" -> reader.u8() != 0;
      case "u8", "i8" -> reader.u8();
      case "u16", "i16" -> reader.u16();
      case "u32", "i32" -> reader.u32();
      case "u64", "i64" -> reader.u64();
      case "wstring" -> readWideString(reader);
      case "date_time" -> {
        check(reader.u16() == field.tag16(), "date_time tag " + field.name());
        check(reader.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG, "date_time type " + field.name());
        yield reader.u64();
      }
      case "struct_hdr" -> {
        check(reader.u16() == field.tag16(), "struct tag " + field.name());
        check(reader.u16() == field.type16(), "struct type " + field.name());
        yield field.tag16() + ":" + field.type16();
      }
      case "array" -> readArrayField(opcode, field, reader);
      case "map" -> readMapField(field, reader);
      default -> throw new IllegalArgumentException("Unsupported test wire type: " + field.type());
    };
  }

  private static List<Object> readArrayField(
      int opcode, P12BinaryWireCodec.FieldSpec field, PacketReader reader) {
    check(reader.u16() == field.tag16(), "array tag " + field.name());
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "array type " + field.name());
    int count = (int) reader.u32();
    List<Object> items = new ArrayList<>(count);
    if ("Classes".equals(field.name())) {
      for (int i = 0; i < count; i++) {
        items.add((int) reader.u32());
      }
      return items;
    }
    boolean isMonsterWave =
        opcode == P12CombatStageService.OP_MONSTER_WAVE_RANK
            || opcode == P12CombatStageService.OP_SEARCH_MONSTER_WAVE_RANK;
    int expectedType16 = isMonsterWave
        ? StageRankingStore.MONSTER_WAVE_RANK_ELEM_TYPE16
        : StageRankingStore.ARENA_RANK_ELEM_TYPE16;
    for (int i = 0; i < count; i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i), "rank item tag " + i);
      check(reader.u16() == expectedType16, "rank item type16 " + i);
      items.add(readRankEntryMap(reader, isMonsterWave));
    }
    return items;
  }

  private static Map<String, Object> readRankEntryMap(PacketReader reader, boolean isMonsterWave) {
    LinkedHashMap<String, Object> entry = new LinkedHashMap<>();
    entry.put("RankNumber", reader.u32());
    entry.put("OidPlayer", reader.u64());
    entry.put("PlayerId", readWideString(reader));
    entry.put("Level", reader.u32());
    entry.put("AttackPowerForSecond", reader.u64());
    entry.put("Point", reader.u32());
    if (!isMonsterWave) {
      entry.put("ClearSectorCount", reader.u32());
      entry.put("TotalCount", reader.u32());
    }
    entry.put("IsOvercome", reader.u8() != 0);
    return entry;
  }

  private static Map<String, Long> readMapField(
      P12BinaryWireCodec.FieldSpec field, PacketReader reader) {
    check(reader.u16() == field.tag16(), "map tag " + field.name());
    check(reader.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "map type " + field.name());
    int count = (int) reader.u32();
    LinkedHashMap<String, Long> map = new LinkedHashMap<>(count * 2);
    for (int i = 0; i < count; i++) {
      String key = readWideString(reader);
      long val = reader.u32();
      map.put(key, val);
    }
    return map;
  }

  private static String readWideString(PacketReader reader) {
    int codeUnits = reader.u16();
    check(codeUnits >= 1 && codeUnits * 2 <= reader.remaining(), "valid wstring len");
    byte[] raw = reader.bytes(codeUnits * 2);
    check(raw[raw.length - 1] == 0 && raw[raw.length - 2] == 0, "null terminated wstring");
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> asRankList(Map<String, Object> map, String key) {
    return (List<Map<String, Object>>) map.get(key);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Long> asLongMap(Map<String, Object> map, String key) {
    return (Map<String, Long>) map.get(key);
  }

  @SuppressWarnings("unchecked")
  private static List<Integer> asIntList(Map<String, Object> map, String key) {
    return (List<Integer>) map.get(key);
  }

  private static long asLong(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).longValue();
  }

  private static int asInt(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).intValue();
  }

  private static void verifyStageAndWaveRanking(Database db, P12WaveStateDao dao) {
    Session unranked = makeSession(999, 999L, 9990, "UnrankedHero");
    Map<String, Object> emptyArena =
        dispatchAndDecode(db, unranked, P12CombatStageService.OP_REQUEST_ARENA_RANK, new byte[0]);
    check(asLong(emptyArena, "RankNumber") == 0L, "empty arena RankNumber=0");
    check(asLong(emptyArena, "TotalRankCount") == 0L, "empty arena TotalRankCount=0");
    check(asLong(emptyArena, "PageIndex") == 0L && asLong(emptyArena, "PageCount") == 0L, "empty arena pages=0");
    check(Boolean.FALSE.equals(emptyArena.get("IsMyRank")), "empty arena IsMyRank=false");

    Map<String, Object> emptyInfo =
        dispatchAndDecode(db, unranked, P12CombatStageService.OP_REQUEST_ARENA_INFO, new byte[0]);
    check(asLong(emptyInfo, "ClearFloorNumber") == 0L && asLong(emptyInfo, "LastSectorClearTime") == 0L,
        "empty arena info zeroed without fake 45L/1L");
    Map<String, Object> emptyClearCnt =
        dispatchAndDecode(db, unranked, P12CombatStageService.OP_REQUEST_ARENA_CLEAR_COUNT, new byte[0]);
    check(asLong(emptyClearCnt, "ClearCount") == 0L, "empty arena clear count=0");

    // Seed Arena: 101 and 102 tie for rank 1; 103 is slower so rank 3; 104 lower floor so rank 4
    check(StageRankingStore.recordArenaClear(dao, 101, "Alpha", 1, 70, 12, 9000, 30000L, 50000L, true), "rec 101");
    check(StageRankingStore.recordArenaClear(dao, 102, "Beta", 2, 70, 12, 9000, 30000L, 50000L, true), "rec 102 tie");
    check(StageRankingStore.recordArenaClear(dao, 103, "Gamma", 3, 68, 12, 9000, 35000L, 60000L, false), "rec 103 slower");
    check(StageRankingStore.recordArenaClear(dao, 104, "Delta", 4, 65, 10, 8000, 25000L, 70000L, false), "rec 104 floor10");
    // Worse record must NOT overwrite 101
    check(!StageRankingStore.recordArenaClear(dao, 101, "Alpha", 1, 70, 8, 5000, 20000L, 90000L, false), "worse ignored");

    StageRankingStore.StageRankPage page1 =
        StageRankingStore.queryPage(dao, StageRankingStore.BOARD_ARENA, 102, 1, 2);
    check(page1.totalRankCount() == 4 && page1.pageIndex() == 1 && page1.pageCount() == 2, "arena pagination p1");
    check(page1.entries().size() == 2 && page1.entries().get(0).rank() == 1 && page1.entries().get(1).rank() == 1,
        "arena tie rank 1,1");
    StageRankingStore.StageRankPage page2 =
        StageRankingStore.queryPage(dao, StageRankingStore.BOARD_ARENA, 103, 2, 2);
    check(page2.entries().size() == 2 && page2.entries().get(0).rank() == 3 && page2.entries().get(1).rank() == 4,
        "arena competition rank 3,4 after tie");

    Session s103 = makeSession(103, 103L, 1030, "Gamma");
    Map<String, Object> list103 = dispatchAndDecode(
        db, s103, P12CombatStageService.OP_REQUEST_ARENA_RANK, new PacketWriter().u32(2).u32(2).toByteArray());
    check(asLong(list103, "RankNumber") == 3L && asLong(list103, "ClearSectorCount") == 12L, "103 wire rank=3");
    check(asLong(list103, "PageIndex") == 2L && asLong(list103, "PageCount") == 2L, "103 wire page 2/2");
    check(Boolean.TRUE.equals(list103.get("IsMyRank")), "103 IsMyRank=true");
    List<Map<String, Object>> arenaPage2Entries = asRankList(list103, "Top100RankList");
    check(arenaPage2Entries.size() == 2, "0xF27F Top100RankList page 2 has 2 entries");
    check(asLong(arenaPage2Entries.get(0), "RankNumber") == 3L
        && asLong(arenaPage2Entries.get(0), "OidPlayer") == 103L
        && "Gamma".equals(arenaPage2Entries.get(0).get("PlayerId"))
        && asLong(arenaPage2Entries.get(0), "Level") == 68L
        && asLong(arenaPage2Entries.get(0), "AttackPowerForSecond") == 60000L
        && asLong(arenaPage2Entries.get(0), "Point") == 9000L
        && asLong(arenaPage2Entries.get(0), "ClearSectorCount") == 12L
        && asLong(arenaPage2Entries.get(0), "TotalCount") == 4L
        && Boolean.FALSE.equals(arenaPage2Entries.get(0).get("IsOvercome")),
        "0xF27F entry[0] matches Gamma");
    check(asLong(arenaPage2Entries.get(1), "RankNumber") == 4L
        && "Delta".equals(arenaPage2Entries.get(1).get("PlayerId"))
        && asLong(arenaPage2Entries.get(1), "ClearSectorCount") == 10L,
        "0xF27F entry[1] matches Delta");

    Map<String, Object> searchBeta = dispatchAndDecode(
        db, s103, P12CombatStageService.OP_SEARCH_ARENA_RANK, RoleListBuilder.wstr("Beta"));
    check(asLong(searchBeta, "RankNumber") == 1L && "Beta".equals(searchBeta.get("PlayerId")), "search Beta tie rank=1");
    check(Boolean.FALSE.equals(searchBeta.get("IsMyRank")), "searching other player IsMyRank=false");
    List<Map<String, Object>> searchArenaEntries = asRankList(searchBeta, "Top100RankList");
    check(searchArenaEntries.size() == 4
        && "Alpha".equals(searchArenaEntries.get(0).get("PlayerId"))
        && "Beta".equals(searchArenaEntries.get(1).get("PlayerId"))
        && Boolean.TRUE.equals(searchArenaEntries.get(1).get("IsOvercome")),
        "0x17F1 Top100RankList contains full matched page");

    Map<String, Object> unrankedArena =
        dispatchAndDecode(db, unranked, P12CombatStageService.OP_REQUEST_ARENA_RANK, new byte[0]);
    check(asLong(unrankedArena, "RankNumber") == 0L && asLong(unrankedArena, "TotalRankCount") == 4L,
        "unranked player returns RankNumber=0 on populated board");
    check(asRankList(unrankedArena, "Top100RankList").size() == 4,
        "unranked player still receives populated Top100RankList");
    Map<String, Object> missingSearch = dispatchAndDecode(
        db, unranked, P12CombatStageService.OP_SEARCH_ARENA_RANK, RoleListBuilder.wstr("GhostPlayer"));
    check(asLong(missingSearch, "RankNumber") == 0L && asInt(missingSearch, "Result") == 1,
        "missing player search returns RankNumber=0 Result=1");
    check(asRankList(missingSearch, "Top100RankList").isEmpty(), "missing search Top100RankList empty");

    // Monster Wave board (isolated from Arena)
    check(StageRankingStore.recordMonsterWaveClear(dao, 201, "WaveA", 5, 70, 20, 15000, 90000L, 40000L, true), "mw 201");
    check(StageRankingStore.recordMonsterWaveClear(dao, 202, "WaveB", 6, 70, 20, 15000, 85000L, 38000L, true), "mw 202 faster");
    Session s201 = makeSession(201, 201L, 2010, "WaveA");
    Map<String, Object> mwList =
        dispatchAndDecode(db, s201, P12CombatStageService.OP_MONSTER_WAVE_RANK, new byte[0]);
    check(asLong(mwList, "RankNumber") == 2L && asLong(mwList, "Point") == 15000L, "WaveA ranked 2 behind faster WaveB");
    List<Map<String, Object>> mwEntries = asRankList(mwList, "Top100RankList");
    check(mwEntries.size() == 2
        && asLong(mwEntries.get(0), "RankNumber") == 1L
        && asLong(mwEntries.get(0), "OidPlayer") == 202L
        && "WaveB".equals(mwEntries.get(0).get("PlayerId"))
        && asLong(mwEntries.get(0), "AttackPowerForSecond") == 38000L
        && asLong(mwEntries.get(1), "RankNumber") == 2L
        && "WaveA".equals(mwEntries.get(1).get("PlayerId")),
        "0xC215 MonsterWave Top100RankList decodes WaveB then WaveA");
    Map<String, Object> mwSearch = dispatchAndDecode(
        db, s201, P12CombatStageService.OP_SEARCH_MONSTER_WAVE_RANK, RoleListBuilder.wstr("WaveB"));
    check(asLong(mwSearch, "RankNumber") == 1L && "WaveB".equals(mwSearch.get("PlayerId")), "mw search WaveB rank=1");
    List<Map<String, Object>> mwSearchEntries = asRankList(mwSearch, "Top100RankList");
    check(mwSearchEntries.size() == 2 && "WaveB".equals(mwSearchEntries.get(0).get("PlayerId")),
        "0xE252 MonsterWave search Top100RankList populated");
    Map<String, Object> mwUnranked =
        dispatchAndDecode(db, unranked, P12CombatStageService.OP_MONSTER_WAVE_RANK, new byte[0]);
    check(asLong(mwUnranked, "RankNumber") == 0L, "unranked monster wave returns 0");
  }

  private static void verifyGradedRewardPrerequisiteAndIdempotency(Database db, P12WaveStateDao dao)
      throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, level INTEGER, exp INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT OR REPLACE INTO game_character(id, account_id, level, exp) VALUES (301, 301, 50, 100)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INT, paid_expand_level INT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
              + "MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, "
              + "slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
              + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, "
              + "option_choice TEXT, UNIQUE(character_id, tab, slot_index))");
      st.execute("INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute(
          "INSERT OR REPLACE INTO ItemInfo VALUES(3001, 'Arena_RewardBox_T3', 'CONSUME_TAB', 99, 0, 'MIDDLE', 0.0)");
      st.execute(
          "INSERT OR REPLACE INTO ItemInfo VALUES(3002, 'Arena_RewardBox_T5', 'CONSUME_TAB', 99, 0, 'HIGH', 0.0)");
    }
    StageGradedRewardStore.configureTierReward(
        dao, StageEventLimitStore.DEFAULT_GRADED_STAGE, 3, "Arena_RewardBox_T3", 3,
        StageGradedRewardStore.BASE_TIER_EXP * 3L);
    StageGradedRewardStore.configureTierReward(
        dao, StageEventLimitStore.DEFAULT_GRADED_STAGE, 5, "Arena_RewardBox_T5", 5,
        StageGradedRewardStore.BASE_TIER_EXP * 5L);
    Session hero = makeSession(301, 301L, 3010, "GradedHero");
    // Without clear -> rejected, no floor increment
    Map<String, Object> noClear =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new byte[0]);
    check(asLong(noClear, "ClearedSectorCount") == 0L && "".equals(noClear.get("MvpPlayerId")),
        "graded reward blocked without clear");
    check(asLongMap(noClear, "Exps").isEmpty() && asLongMap(noClear, "SectorRewardItems").isEmpty(),
        "rejected graded reward emits 0-length Exps and SectorRewardItems");
    check(dao.loadProgressionLevel(301, "arena_clear_floor", 0) == 0, "no fake arena_clear_floor increment");
    check(dao.loadProgressionLevel(301, "arena_clear_count", 0) == 0, "no fake arena_clear_count increment");

    // Record authoritative graded clear of 5 sectors
    StageEventLimitStore.recordGradedClear(dao, 301, StageEventLimitStore.DEFAULT_GRADED_STAGE, 5, 3, 42000L);

    // Request tier 6 (> 5) -> rejected
    Map<String, Object> overTier = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(6).toByteArray());
    check(asLong(overTier, "ClearedSectorCount") == 0L, "tier above cleared floor rejected");

    // Request tier 3 -> granted once
    Map<String, Object> tier3 = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(3).toByteArray());
    check(asLong(tier3, "ClearedSectorCount") == 3L && "GradedHero".equals(tier3.get("MvpPlayerId"))
        && asInt(tier3, "MvpPlayerClass") == 3, "tier 3 granted once");
    long expectedExp3 = StageGradedRewardStore.BASE_TIER_EXP * 3L;
    check(Long.valueOf(expectedExp3).equals(asLongMap(tier3, "Exps").get("GradedHero")),
        "0x7408 tier 3 Exps map encodes granted exp");
    check(Long.valueOf(3L).equals(asLongMap(tier3, "SectorRewardItems").get("Arena_RewardBox_T3")),
        "0x7408 tier 3 SectorRewardItems map encodes real ItemInfo item");
    check(readCharacterExp(db, 301) == 100L + expectedExp3, "0x7408 tier 3 atomically updates game_character.exp");
    check(countGradedLedgerRows(db, 301) == 1, "0x7408 tier 3 inserts 1 reward ledger row");

    // Re-request tier 3 -> rejected (one-time claim)
    Map<String, Object> tier3Dup = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(3).toByteArray());
    check(asLong(tier3Dup, "ClearedSectorCount") == 0L, "duplicate tier 3 claim rejected");
    check(asLongMap(tier3Dup, "Exps").isEmpty() && asLongMap(tier3Dup, "SectorRewardItems").isEmpty(),
        "duplicate tier 3 emits empty reward maps");
    check(readCharacterExp(db, 301) == 100L + expectedExp3, "duplicate tier 3 does not double-grant exp");
    check(countGradedLedgerRows(db, 301) == 1, "duplicate tier 3 does not insert extra ledger row");

    // Request tier 5 -> granted once, then duplicate rejected
    Map<String, Object> tier5 = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(5).toByteArray());
    check(asLong(tier5, "ClearedSectorCount") == 5L, "tier 5 granted once");
    long expectedExp5 = StageGradedRewardStore.BASE_TIER_EXP * 5L;
    check(Long.valueOf(expectedExp5).equals(asLongMap(tier5, "Exps").get("GradedHero")),
        "0x7408 tier 5 Exps map encodes granted exp");
    check(Long.valueOf(5L).equals(asLongMap(tier5, "SectorRewardItems").get("Arena_RewardBox_T5")),
        "0x7408 tier 5 SectorRewardItems map encodes real ItemInfo item");
    check(readCharacterExp(db, 301) == 100L + expectedExp3 + expectedExp5,
        "0x7408 tier 5 accumulates game_character.exp");
    check(countGradedLedgerRows(db, 301) == 2, "0x7408 tier 5 inserts 2nd ledger row");
    Map<String, Object> tier5Dup = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(5).toByteArray());
    check(asLong(tier5Dup, "ClearedSectorCount") == 0L, "duplicate tier 5 rejected");
    check(dao.loadProgressionLevel(301, "arena_clear_floor", 0) == 0, "graded reward never increments arena_clear_floor");
  }

  private static long readCharacterExp(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT exp FROM game_character WHERE id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int countGradedLedgerRows(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT COUNT(*) FROM g12_graded_reward_ledger WHERE character_id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void verifyAccountLimitsEventAdmissionAndHuntingEnd(Database db, P12WaveStateDao dao)
      throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, level INTEGER, exp INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "INSERT OR REPLACE INTO game_character(id, account_id, level) "
              + "VALUES (401, 9001, 50), (402, 9001, 50), (403, 9002, 5)");
    }
    StageEventLimitStore.configureStageLimitRule(dao, "Event_GoldVault", 2, 3, true, 10);
    StageEventLimitStore.useClock(Clock.fixed(Instant.parse("2026-12-28T10:00:00Z"), ZoneOffset.UTC));
    try {
      Session altA = makeSession(401, 9001L, 4010, "SharedAcct");
      Session altB = makeSession(402, 9001L, 4020, "SharedAcct");
      Session lowLvl = makeSession(403, 9002L, 4030, "Newbie");

      Map<String, Object> initList =
          dispatchAndDecode(db, altA, P12CombatStageService.OP_LIST_ACCOUNT_STAGE_LIMIT, new byte[0]);
      check(asLong(initList, "Index") == 0L, "fresh account stage limit Index=0");
      check(asLongMap(initList, "DailyList").isEmpty() && asLongMap(initList, "WeeklyList").isEmpty(),
          "fresh account stage limit DailyList/WeeklyList empty");

      // Empty event stage rejected
      Map<String, Object> emptyStart =
          dispatchAndDecode(db, altA, P12CombatStageService.OP_START_EVENT_STAGE, new byte[0]);
      check(Boolean.FALSE.equals(emptyStart.get("IsValidationPass")), "empty event stage rejected");

      // Under-level character rejected
      byte[] vaultBody = RoleListBuilder.wstr("Event_GoldVault");
      Map<String, Object> lowStart =
          dispatchAndDecode(db, lowLvl, P12CombatStageService.OP_START_EVENT_STAGE, vaultBody);
      check(Boolean.FALSE.equals(lowStart.get("IsValidationPass")), "under-level character rejected");

      // Hunting end without active session rejected
      Map<String, Object> earlyEnd =
          dispatchAndDecode(db, altA, P12CombatStageService.OP_NPC_HUNTING_END, new byte[0]);
      check(asInt(earlyEnd, "EndType") == 1 && dao.loadProgressionLevel(401, "npc_hunting_clears", 0) == 0,
          "hunting end without active run rejected");

      // Shared account quota across altA and altB on Day 1 (dailyLimit=2, weeklyLimit=3)
      check(Boolean.TRUE.equals(
          dispatchAndDecode(db, altA, P12CombatStageService.OP_START_EVENT_STAGE, vaultBody).get("IsValidationPass")),
          "day1 altA entry 1/2");
      check(Boolean.TRUE.equals(
          dispatchAndDecode(db, altB, P12CombatStageService.OP_START_EVENT_STAGE, vaultBody).get("IsValidationPass")),
          "day1 altB entry 2/2");
      check(Boolean.FALSE.equals(
          dispatchAndDecode(db, altA, P12CombatStageService.OP_START_EVENT_STAGE, vaultBody).get("IsValidationPass")),
          "day1 3rd entry blocked by shared daily limit");

      Map<String, Object> afterDay1 =
          dispatchAndDecode(db, altB, P12CombatStageService.OP_LIST_ACCOUNT_STAGE_LIMIT, new byte[0]);
      check(asLong(afterDay1, "Index") == 1L, "account limit list Index=1 after consuming 1 stage");
      check(Long.valueOf(2L).equals(asLongMap(afterDay1, "DailyList").get("Event_GoldVault"))
          && Long.valueOf(2L).equals(asLongMap(afterDay1, "WeeklyList").get("Event_GoldVault")),
          "0xD9DC wire DailyList and WeeklyList contain Event_GoldVault=2");
      StageEventLimitStore.AccountStageLimitSnapshot snapDay1 =
          StageEventLimitStore.listAccountLimits(dao, 9001L, Instant.parse("2026-12-28T10:00:00Z"));
      check(Integer.valueOf(2).equals(snapDay1.dailyUsed().get("Event_GoldVault"))
          && Integer.valueOf(2).equals(snapDay1.weeklyUsed().get("Event_GoldVault")),
          "account daily=2 weekly=2 persisted");

      // Valid hunting end once after minimum clear duration, duplicate rejected
      StageEventLimitStore.useClock(Clock.fixed(Instant.parse("2026-12-28T10:00:06Z"), ZoneOffset.UTC));
      Map<String, Object> goodEnd =
          dispatchAndDecode(db, altA, P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(0).toByteArray());
      check(asInt(goodEnd, "EndType") == 0 && dao.loadProgressionLevel(401, "npc_hunting_clears", 0) == 1,
          "active hunting end counted once");
      Map<String, Object> dupEnd =
          dispatchAndDecode(db, altA, P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(0).toByteArray());
      check(asInt(dupEnd, "EndType") == 1 && dao.loadProgressionLevel(401, "npc_hunting_clears", 0) == 1,
          "duplicate hunting end rejected");
      // Aborted end (EndType=2) closes altB without incrementing clears
      Map<String, Object> abortEnd =
          dispatchAndDecode(db, altB, P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(2).toByteArray());
      check(asInt(abortEnd, "EndType") == 2 && dao.loadProgressionLevel(402, "npc_hunting_clears", 0) == 0,
          "aborted hunting end does not increment clear count");

      // Day 2 (same week): 1 entry passes (weekly 3/3), next blocked by weekly limit
      StageEventLimitStore.useClock(Clock.fixed(Instant.parse("2026-12-29T10:00:00Z"), ZoneOffset.UTC));
      check(Boolean.TRUE.equals(
          dispatchAndDecode(db, altA, P12CombatStageService.OP_START_EVENT_STAGE, vaultBody).get("IsValidationPass")),
          "day2 entry 1/2 weekly 3/3 passes");
      check(Boolean.FALSE.equals(
          dispatchAndDecode(db, altB, P12CombatStageService.OP_START_EVENT_STAGE, vaultBody).get("IsValidationPass")),
          "day2 2nd entry blocked by weekly limit 3/3");

      // Next business week resets both daily and weekly limits
      dispatchAndDecode(db, altA, P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(2).toByteArray());
      StageEventLimitStore.useClock(Clock.fixed(Instant.parse("2027-01-04T10:00:00Z"), ZoneOffset.UTC));
      check(Boolean.TRUE.equals(
          dispatchAndDecode(db, altB, P12CombatStageService.OP_START_EVENT_STAGE, vaultBody).get("IsValidationPass")),
          "next week resets weekly quota");
      dispatchAndDecode(db, altB, P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(2).toByteArray());

      // Asia/Shanghai 06:00 daily boundary (UTC 21:59:59 vs 22:00:00) & UTC midnight non-reset
      check("2026-12-28".equals(StageEventLimitStore.dayKey(Instant.parse("2026-12-28T21:59:59Z"))),
          "05:59:59 CST belongs to previous business day");
      check("2026-12-29".equals(StageEventLimitStore.dayKey(Instant.parse("2026-12-28T22:00:00Z"))),
          "06:00:00 CST switches to new business day");
      check("2026-12-29".equals(StageEventLimitStore.dayKey(Instant.parse("2026-12-29T00:00:01Z"))),
          "UTC midnight stays in same Asia/Shanghai business day");
      // Thursday 06:00 CST weekly boundary: 2026-12-31 is Thursday
      check("2026-12-24".equals(StageEventLimitStore.weekKey(Instant.parse("2026-12-30T21:59:59Z"))),
          "Thursday 05:59:59 CST stays in previous business week");
      check("2026-12-31".equals(StageEventLimitStore.weekKey(Instant.parse("2026-12-30T22:00:00Z"))),
          "Thursday 06:00:00 CST switches to new business week");

      StageEventLimitStore.configureStageLimitRule(dao, "Event_CstBoundary", 1, 5, true, 10);
      byte[] cstBody = RoleListBuilder.wstr("Event_CstBoundary");
      StageEventLimitStore.useClock(Clock.fixed(Instant.parse("2026-12-28T21:59:59Z"), ZoneOffset.UTC));
      check(Boolean.TRUE.equals(
          dispatchAndDecode(db, altA, P12CombatStageService.OP_START_EVENT_STAGE, cstBody).get("IsValidationPass")),
          "05:59:59 CST entry 1/1 passes");
      dispatchAndDecode(db, altA, P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(2).toByteArray());
      check(Boolean.FALSE.equals(
          dispatchAndDecode(db, altB, P12CombatStageService.OP_START_EVENT_STAGE, cstBody).get("IsValidationPass")),
          "05:59:59 CST entry 2/1 blocked");

      StageEventLimitStore.useClock(Clock.fixed(Instant.parse("2026-12-28T22:00:00Z"), ZoneOffset.UTC));
      check(Boolean.TRUE.equals(
          dispatchAndDecode(db, altA, P12CombatStageService.OP_START_EVENT_STAGE, cstBody).get("IsValidationPass")),
          "06:00:00 CST resets daily limit");

      StageEventLimitStore.useClock(Clock.fixed(Instant.parse("2026-12-29T00:00:01Z"), ZoneOffset.UTC));
      check(Boolean.FALSE.equals(
          dispatchAndDecode(db, altB, P12CombatStageService.OP_START_EVENT_STAGE, cstBody).get("IsValidationPass")),
          "UTC midnight 00:00:01Z does not reset daily limit early");
    } finally {
      StageEventLimitStore.resetClock();
    }
  }

  private static void verifyStageEventLimitHardening(Database db, P12WaveStateDao dao)
      throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT OR REPLACE INTO game_character(id, account_id, level) VALUES (410, 9010, 50)");
    }
    StageEventLimitStore.configureStageLimitRule(dao, "Event_Hardening", 2, 5, true, 1);
    StageEventLimitStore.configureStageLimitRule(dao, "Event_LevelGate", 3, 5, true, 20);
    StageEventLimitStore.configureStageLimitRule(dao, "Event_OpenLevel", 3, 5, true, 1);
    Instant fixedNow = Instant.parse("2026-12-28T12:00:00Z");
    StageEventLimitStore.useClock(Clock.fixed(fixedNow, ZoneOffset.UTC));
    try {
      byte[] hardeningBody = RoleListBuilder.wstr("Event_Hardening");
      byte[] levelGateBody = RoleListBuilder.wstr("Event_LevelGate");
      byte[] openLevelBody = RoleListBuilder.wstr("Event_OpenLevel");

      // 1a. Missing account with game_character table present must NOT collide with real accountId
      Session realOwner = makeSession(410, 9010L, 4100, "RealOwner");
      check(Boolean.TRUE.equals(
          dispatchAndDecode(db, realOwner, P12CombatStageService.OP_START_EVENT_STAGE, hardeningBody)
              .get("IsValidationPass")),
          "real account 9010 entry 1/2 succeeds");
      Session unboundCollider = makeSession(9010, -1L, 90100, "UnboundCollider");
      check(Boolean.FALSE.equals(
          dispatchAndDecode(db, unboundCollider, P12CombatStageService.OP_START_EVENT_STAGE, hardeningBody)
              .get("IsValidationPass")),
          "unbound character matching real accountId rejected when game_character exists");
      Map<String, Object> unboundList =
          dispatchAndDecode(db, unboundCollider, P12CombatStageService.OP_LIST_ACCOUNT_STAGE_LIMIT, new byte[0]);
      check(asLong(unboundList, "Index") == 0L,
          "unbound character cannot read real account 9010 limit list");
      StageEventLimitStore.AccountStageLimitSnapshot ownerSnap =
          StageEventLimitStore.listAccountLimits(dao, 9010L, fixedNow);
      check(Integer.valueOf(1).equals(ownerSnap.dailyUsed().get("Event_Hardening"))
          && Integer.valueOf(1).equals(ownerSnap.weeklyUsed().get("Event_Hardening")),
          "real account 9010 quota untouched by unbound character");

      // 2. Missing row in game_character must fail-closed when minLevel > 1, allow when minLevel <= 1
      Session ghost = makeSession(499, 9099L, 4990, "GhostChar");
      check(Boolean.FALSE.equals(
          dispatchAndDecode(db, ghost, P12CombatStageService.OP_START_EVENT_STAGE, levelGateBody)
              .get("IsValidationPass")),
          "missing game_character row rejected for minLevel > 1");
      check(StageEventLimitStore.listAccountLimits(dao, 9099L, fixedNow).dailyUsed().isEmpty(),
          "rejected missing character does not consume quota");
      check(Boolean.TRUE.equals(
          dispatchAndDecode(db, ghost, P12CombatStageService.OP_START_EVENT_STAGE, openLevelBody)
              .get("IsValidationPass")),
          "missing game_character row allowed for minLevel <= 1");
      StageEventLimitStore.useClock(
          Clock.fixed(fixedNow.plusMillis(StageEventLimitStore.MIN_NPC_HUNTING_CLEAR_MS), ZoneOffset.UTC));
      Map<String, Object> ghostEnd =
          dispatchAndDecode(db, ghost, P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(0).toByteArray());
      check(asInt(ghostEnd, "EndType") == 0, "ghost closes active session cleanly");
      StageEventLimitStore.useClock(Clock.fixed(fixedNow, ZoneOffset.UTC));

      // 3. Duplicate 0x81A0 while ACTIVE hunting session exists must be rejected without consuming quota
      check(Boolean.FALSE.equals(
          dispatchAndDecode(db, realOwner, P12CombatStageService.OP_START_EVENT_STAGE, hardeningBody)
              .get("IsValidationPass")),
          "duplicate 0x81A0 rejected while ACTIVE hunting session exists");
      check(Boolean.FALSE.equals(
          dispatchAndDecode(db, realOwner, P12CombatStageService.OP_START_EVENT_STAGE, openLevelBody)
              .get("IsValidationPass")),
          "cross-stage 0x81A0 rejected while ACTIVE hunting session exists");
      StageEventLimitStore.AccountStageLimitSnapshot afterDup =
          StageEventLimitStore.listAccountLimits(dao, 9010L, fixedNow);
      check(Integer.valueOf(1).equals(afterDup.dailyUsed().get("Event_Hardening"))
          && Integer.valueOf(1).equals(afterDup.weeklyUsed().get("Event_Hardening"))
          && !afterDup.dailyUsed().containsKey("Event_OpenLevel"),
          "active-session rejection does not deduct daily/weekly quota");

      // 4. 0xEB76 EndType validation & online (channel != null) NativeRequestEnvelope + explicit replies
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session onlineOwner = new Session("g12-live-410", channel, null);
        onlineOwner.characterId(410);
        onlineOwner.accountId(9010L);
        onlineOwner.playerSerial(4100);
        onlineOwner.account("RealOwner");

        // Bare unwrapped packets on live channel must be rejected
        Map<String, Object> bareEnd = dispatchAndDecode(
            db, onlineOwner, P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(0).toByteArray());
        check(asInt(bareEnd, "EndType") == 1 && dao.loadProgressionLevel(410, "npc_hunting_clears", 0) == 0,
            "online bare 0xEB76 without NativeRequestEnvelope rejected");

        Map<String, Object> negEnd = dispatchAndDecode(
            db,
            onlineOwner,
            P12CombatStageService.OP_NPC_HUNTING_END,
            wrapNativeEnvelope(
                P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(-1).toByteArray(), 1));
        check(asInt(negEnd, "EndType") == 1 && dao.loadProgressionLevel(410, "npc_hunting_clears", 0) == 0,
            "online negative EndType rejected with explicit reply");

        Map<String, Object> hugeEnd = dispatchAndDecode(
            db,
            onlineOwner,
            P12CombatStageService.OP_NPC_HUNTING_END,
            wrapNativeEnvelope(
                P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(99).toByteArray(), 2));
        check(asInt(hugeEnd, "EndType") == 1 && dao.loadProgressionLevel(410, "npc_hunting_clears", 0) == 0,
            "online out-of-range EndType rejected with explicit reply");

        // Active session must remain intact after invalid EndType attempts
        try (Connection conn = db.open();
            PreparedStatement ps = conn.prepareStatement(
                "SELECT stage_key, state FROM g12_npc_hunting_session WHERE character_id = ?")) {
          ps.setInt(1, 410);
          try (ResultSet rs = ps.executeQuery()) {
            check(rs.next() && "Event_Hardening".equals(rs.getString(1)) && "ACTIVE".equals(rs.getString(2)),
                "invalid EndType keeps ACTIVE hunting session intact");
          }
        }

        // Instant online EndType=0 without combat stage / min duration must be rejected
        Map<String, Object> instantOnlineEnd = dispatchAndDecode(
            db,
            onlineOwner,
            P12CombatStageService.OP_NPC_HUNTING_END,
            wrapNativeEnvelope(
                P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(0).toByteArray(), 3));
        check(asInt(instantOnlineEnd, "EndType") == 1 && dao.loadProgressionLevel(410, "npc_hunting_clears", 0) == 0,
            "online instant EndType=0 without combat stage/duration rejected");

        // Valid EndType=0 closes active session on online connection once in combat stage & >= min duration
        onlineOwner.currentStage("Event_Hardening");
        StageEventLimitStore.useClock(
            Clock.fixed(fixedNow.plusMillis(StageEventLimitStore.MIN_NPC_HUNTING_CLEAR_MS), ZoneOffset.UTC));
        Map<String, Object> validEnd = dispatchAndDecode(
            db,
            onlineOwner,
            P12CombatStageService.OP_NPC_HUNTING_END,
            wrapNativeEnvelope(
                P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(0).toByteArray(), 4));
        check(asInt(validEnd, "EndType") == 0 && dao.loadProgressionLevel(410, "npc_hunting_clears", 0) == 1,
            "online valid EndType=0 closes active session and increments clears");

        // No active session on online connection must STILL emit explicit reply (EndType=1)
        Map<String, Object> noActiveOnline = dispatchAndDecode(
            db,
            onlineOwner,
            P12CombatStageService.OP_NPC_HUNTING_END,
            wrapNativeEnvelope(
                P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(0).toByteArray(), 5));
        check(asInt(noActiveOnline, "EndType") == 1 && dao.loadProgressionLevel(410, "npc_hunting_clears", 0) == 1,
            "online 0xEB76 without active session emits explicit EndType=1 reply");

        // Bare 0x81A0 on live channel must be rejected without consuming quota
        check(Boolean.FALSE.equals(
            dispatchAndDecode(db, onlineOwner, P12CombatStageService.OP_START_EVENT_STAGE, hardeningBody)
                .get("IsValidationPass")),
            "online bare 0x81A0 without NativeRequestEnvelope rejected");

        // After closing active session, enveloped char 410 can re-enter Event_Hardening (2/2)
        check(Boolean.TRUE.equals(
            dispatchAndDecode(
                    db,
                    onlineOwner,
                    P12CombatStageService.OP_START_EVENT_STAGE,
                    wrapNativeEnvelope(P12CombatStageService.OP_START_EVENT_STAGE, hardeningBody, 6))
                .get("IsValidationPass")),
            "char 410 can re-enter after closing previous active session");
      } finally {
        channel.finishAndReleaseAll();
      }

      // 1b & 1c. Isolated offline DB without game_character (negative namespace) + SQL error fail-closed
      verifyOfflineAndSqlFailureAccountIsolation(fixedNow);
      verifyStageEventLimitStrictWhitelistDurationAndConcurrency(db, dao);
    } finally {
      StageEventLimitStore.resetClock();
    }
  }

  private static void verifyStageEventLimitStrictWhitelistDurationAndConcurrency(
      Database db, P12WaveStateDao dao) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "INSERT OR REPLACE INTO game_character(id, account_id, level) VALUES "
              + "(421, 9021, 50), (422, 9021, 50), (423, 9022, 50)");
      for (int i = 0; i < 8; i++) {
        st.execute(
            "INSERT OR REPLACE INTO game_character(id, account_id, level) VALUES ("
                + (430 + i) + ", 9031, 50)");
      }
    }
    StageEventLimitStore.configureStageLimitRule(dao, "Event_CaseShare", 2, 5, true, 10);
    StageEventLimitStore.configureStageLimitRule(dao, "Event_RaceSlot", 1, 1, true, 1);

    Instant t0 = Instant.parse("2026-12-28T14:00:00Z");
    StageEventLimitStore.useClock(Clock.fixed(t0, ZoneOffset.UTC));

    Session char421 = makeSession(421, 9021L, 4210, "CaseAcct");
    Session char422 = makeSession(422, 9021L, 4220, "CaseAcct");
    Session char423 = makeSession(423, 9022L, 4230, "DurationAcct");

    // 1. Unregistered stageKey variants must fail-closed and write zero usage rows
    check(Boolean.FALSE.equals(
        dispatchAndDecode(
                db, char421, P12CombatStageService.OP_START_EVENT_STAGE, RoleListBuilder.wstr("Event_GoldVault_99"))
            .get("IsValidationPass")),
        "unregistered suffix stageKey rejected");
    check(Boolean.FALSE.equals(
        dispatchAndDecode(
                db, char421, P12CombatStageService.OP_START_EVENT_STAGE, RoleListBuilder.wstr("FakeStage_ABC"))
            .get("IsValidationPass")),
        "unregistered arbitrary stageKey rejected");
    check(Boolean.FALSE.equals(
        dispatchAndDecode(
                db, char421, P12CombatStageService.OP_START_EVENT_STAGE, new PacketWriter().u32(12345).toByteArray())
            .get("IsValidationPass")),
        "unregistered numeric EVENT_hash stageKey rejected");
    check(StageEventLimitStore.listAccountLimits(dao, 9021L, t0).dailyUsed().isEmpty(),
        "unregistered stageKeys do not write g12_account_stage_limit_usage");
    check(dao.loadProgressionLevel(421, "event_stage_runs", 0) == 0,
        "unregistered stageKeys do not increment event_stage_runs");

    // 2. Case variants share the same canonical quota
    check(Boolean.TRUE.equals(
        dispatchAndDecode(
                db, char421, P12CombatStageService.OP_START_EVENT_STAGE, RoleListBuilder.wstr("event_caseshare"))
            .get("IsValidationPass")),
        "lowercase variant matches canonical rule 1/2");
    dispatchAndDecode(db, char421, P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(2).toByteArray());

    check(Boolean.TRUE.equals(
        dispatchAndDecode(
                db, char422, P12CombatStageService.OP_START_EVENT_STAGE, RoleListBuilder.wstr("EVENT_CASESHARE"))
            .get("IsValidationPass")),
        "uppercase variant matches canonical rule 2/2");
    dispatchAndDecode(db, char422, P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(2).toByteArray());

    check(Boolean.FALSE.equals(
        dispatchAndDecode(
                db, char421, P12CombatStageService.OP_START_EVENT_STAGE, RoleListBuilder.wstr("Event_CaseShare"))
            .get("IsValidationPass")),
        "canonical key blocked after case variants exhausted daily limit 2/2");
    StageEventLimitStore.AccountStageLimitSnapshot caseSnap =
        StageEventLimitStore.listAccountLimits(dao, 9021L, t0);
    check(caseSnap.dailyUsed().size() == 1
        && Integer.valueOf(2).equals(caseSnap.dailyUsed().get("Event_CaseShare"))
        && Integer.valueOf(2).equals(caseSnap.weeklyUsed().get("Event_CaseShare")),
        "case variants consolidated under single canonical stage_key");
    check(dao.loadProgressionLevel(421, "event_stage_runs", 0) == 1
        && dao.loadProgressionLevel(422, "event_stage_runs", 0) == 1,
        "event_stage_runs incremented atomically per accepted entry");

    // 3. Zero-duration, sub-threshold, and empty-body NpcHuntingEnd(0) rejected; valid duration succeeds
    check(Boolean.TRUE.equals(
        dispatchAndDecode(
                db, char423, P12CombatStageService.OP_START_EVENT_STAGE, RoleListBuilder.wstr("Event_CaseShare"))
            .get("IsValidationPass")),
        "char423 starts Event_CaseShare at t0");

    Map<String, Object> instantClear = dispatchAndDecode(
        db, char423, P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(0).toByteArray());
    check(asInt(instantClear, "EndType") == 1 && dao.loadProgressionLevel(423, "npc_hunting_clears", 0) == 0,
        "zero-duration NpcHuntingEnd(0) rejected without incrementing clears");

    StageEventLimitStore.useClock(
        Clock.fixed(t0.plusMillis(StageEventLimitStore.MIN_NPC_HUNTING_CLEAR_MS - 1L), ZoneOffset.UTC));
    Map<String, Object> tooFastClear = dispatchAndDecode(
        db, char423, P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(0).toByteArray());
    check(asInt(tooFastClear, "EndType") == 1 && dao.loadProgressionLevel(423, "npc_hunting_clears", 0) == 0,
        "sub-threshold (4999ms) NpcHuntingEnd(0) rejected without incrementing clears");

    StageEventLimitStore.useClock(
        Clock.fixed(t0.plusMillis(StageEventLimitStore.MIN_NPC_HUNTING_CLEAR_MS), ZoneOffset.UTC));
    Map<String, Object> emptyBodyEnd =
        dispatchAndDecode(db, char423, P12CombatStageService.OP_NPC_HUNTING_END, new byte[0]);
    check(asInt(emptyBodyEnd, "EndType") == 1 && dao.loadProgressionLevel(423, "npc_hunting_clears", 0) == 0,
        "empty-body NpcHuntingEnd no longer defaults to END_TYPE_CLEAR");

    // 4. Cross-character and forged-account requests rejected without closing active session
    Map<String, Object> crossStart = new LinkedHashMap<>();
    P12CombatStageService.handleWave1(
        dao,
        423,
        char422,
        "StageSystem",
        new Packet(P12CombatStageService.OP_START_EVENT_STAGE, RoleListBuilder.wstr("Event_CaseShare")),
        crossStart);
    check(Boolean.FALSE.equals(crossStart.get("IsValidationPass")),
        "cross-character handleStartEventStage rejected");

    Map<String, Object> crossEnd = new LinkedHashMap<>();
    P12CombatStageService.handleWave1(
        dao,
        423,
        char422,
        "StageSystem",
        new Packet(P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(0).toByteArray()),
        crossEnd);
    check(Integer.valueOf(1).equals(crossEnd.get("EndType"))
        && dao.loadProgressionLevel(423, "npc_hunting_clears", 0) == 0,
        "cross-character handleNpcHuntingEnd rejected without closing session");

    Session forgedAccount = makeSession(423, 9999L, 4230, "ForgedAcct");
    check(Boolean.FALSE.equals(
        dispatchAndDecode(
                db, forgedAccount, P12CombatStageService.OP_START_EVENT_STAGE, RoleListBuilder.wstr("Event_CaseShare"))
            .get("IsValidationPass")),
        "forged session.accountId() mismatching game_character.account_id rejected on 0x81A0");
    Map<String, Object> forgedList =
        dispatchAndDecode(db, forgedAccount, P12CombatStageService.OP_LIST_ACCOUNT_STAGE_LIMIT, new byte[0]);
    check(asLong(forgedList, "Index") == 0L,
        "forged session.accountId() rejected on 0xD9DC");
    Map<String, Object> forgedEnd = dispatchAndDecode(
        db, forgedAccount, P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(0).toByteArray());
    check(asInt(forgedEnd, "EndType") == 1 && dao.loadProgressionLevel(423, "npc_hunting_clears", 0) == 0,
        "forged session.accountId() rejected on 0xEB76 without closing active session");

    // Legitimate owner after >= MIN_NPC_HUNTING_CLEAR_MS succeeds and increments npc_hunting_clears
    Map<String, Object> validClear = dispatchAndDecode(
        db, char423, P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(0).toByteArray());
    check(asInt(validClear, "EndType") == 0 && dao.loadProgressionLevel(423, "npc_hunting_clears", 0) == 1,
        "NpcHuntingEnd(0) succeeds after minimum duration and atomically increments clears");

    // 5. Multi-threaded race for last 1 quota slot across 8 characters on same account
    int threads = 8;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger passed = new AtomicInteger();
    byte[] raceBody = RoleListBuilder.wstr("Event_RaceSlot");
    try {
      List<Future<?>> futures = new ArrayList<>(threads);
      for (int i = 0; i < threads; i++) {
        final int charId = 430 + i;
        futures.add(pool.submit(() -> {
          Session racer = makeSession(charId, 9031L, charId * 10, "RaceAcct");
          ready.countDown();
          try {
            start.await();
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return;
          }
          Map<String, Object> reply =
              dispatchAndDecode(db, racer, P12CombatStageService.OP_START_EVENT_STAGE, raceBody);
          if (Boolean.TRUE.equals(reply.get("IsValidationPass"))) {
            passed.incrementAndGet();
          }
        }));
      }
      ready.await();
      start.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    check(passed.get() == 1, "concurrent 8-thread race for last 1 quota slot allows exactly 1 entry");
    StageEventLimitStore.AccountStageLimitSnapshot raceSnap =
        StageEventLimitStore.listAccountLimits(dao, 9031L, t0);
    check(Integer.valueOf(1).equals(raceSnap.dailyUsed().get("Event_RaceSlot"))
        && Integer.valueOf(1).equals(raceSnap.weeklyUsed().get("Event_RaceSlot")),
        "concurrent race persists exact daily=1 weekly=1 usage");
    int totalRaceRuns = 0;
    for (int i = 0; i < threads; i++) {
      totalRaceRuns += dao.loadProgressionLevel(430 + i, "event_stage_runs", 0);
    }
    check(totalRaceRuns == 1, "concurrent race increments event_stage_runs exactly once");
  }

  private static void verifyOfflineAndSqlFailureAccountIsolation(Instant fixedNow) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-loop-g12-iso-");
    Path offlinePath = dir.resolve("offline.db");
    Path brokenPath = dir.resolve("broken.db");
    Database offlineDb = new Database(offlinePath.toString());
    Database brokenDb = new Database(brokenPath.toString());
    try {
      P12WaveStateDao offlineDao = new P12WaveStateDao(offlineDb);
      StageEventLimitStore.configureStageLimitRule(offlineDao, "Event_Offline", 1, 2, true, 1);
      byte[] offlineBody = RoleListBuilder.wstr("Event_Offline");

      Session realAcct = makeSession(1, 9020L, 10, "Real9020");
      check(Boolean.TRUE.equals(
          dispatchAndDecode(offlineDb, realAcct, P12CombatStageService.OP_START_EVENT_STAGE, offlineBody)
              .get("IsValidationPass")),
          "offline real account 9020 consumes 1/1 daily quota");

      Session unboundOffline = makeSession(9020, -1L, 90200, "Unbound9020");
      check(Boolean.TRUE.equals(
          dispatchAndDecode(offlineDb, unboundOffline, P12CombatStageService.OP_START_EVENT_STAGE, offlineBody)
              .get("IsValidationPass")),
          "offline unbound char 9020 uses negative namespace without colliding with account 9020");
      StageEventLimitStore.AccountStageLimitSnapshot realSnap =
          StageEventLimitStore.listAccountLimits(offlineDao, 9020L, fixedNow);
      check(Integer.valueOf(1).equals(realSnap.dailyUsed().get("Event_Offline")),
          "offline real account 9020 quota remains 1");
      Map<String, Object> unboundOfflineList =
          dispatchAndDecode(offlineDb, unboundOffline, P12CombatStageService.OP_LIST_ACCOUNT_STAGE_LIMIT, new byte[0]);
      check(asLong(unboundOfflineList, "Index") == 1L,
          "offline unbound char 9020 sees its own negative-namespace usage");

      // Malformed game_character table (missing account_id column) triggers SQLException -> fail-closed
      try (Connection conn = brokenDb.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY)");
      }
      Session brokenSession = makeSession(9030, -1L, 90300, "BrokenSchemaChar");
      check(Boolean.FALSE.equals(
          dispatchAndDecode(brokenDb, brokenSession, P12CombatStageService.OP_START_EVENT_STAGE, offlineBody)
              .get("IsValidationPass")),
          "SQLException in account resolution rejects 0x81A0 instead of falling back to characterId");
      Map<String, Object> brokenList =
          dispatchAndDecode(brokenDb, brokenSession, P12CombatStageService.OP_LIST_ACCOUNT_STAGE_LIMIT, new byte[0]);
      check(asLong(brokenList, "Index") == 0L,
          "SQLException in read-only account resolution returns Index=0");
    } finally {
      P12WaveRouter.shutdownBatchEngine(offlineDb);
      P12WaveRouter.shutdownBatchEngine(brokenDb);
      offlineDb.close();
      brokenDb.close();
      Files.deleteIfExists(offlinePath);
      Files.deleteIfExists(Path.of(offlinePath + "-wal"));
      Files.deleteIfExists(Path.of(offlinePath + "-shm"));
      Files.deleteIfExists(brokenPath);
      Files.deleteIfExists(Path.of(brokenPath + "-wal"));
      Files.deleteIfExists(Path.of(brokenPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void verifyLobbySpectateCombatChaosDiceAndDps(Database db, P12WaveStateDao dao)
      throws Exception {
    Session host = makeSession(501, 501L, 5010, "HostPlayer");
    Session watcher = makeSession(502, 502L, 5020, "Spectator");

    // Watch stage: legacy table without classes_csv migrates idempotently via ALTER TABLE
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS g12_watchable_stage_room ("
              + "room_number INTEGER PRIMARY KEY, host_character_id INTEGER NOT NULL, "
              + "stage_hash INTEGER NOT NULL, sector_id TEXT NOT NULL, difficulty INTEGER NOT NULL, "
              + "route_index INTEGER NOT NULL DEFAULT 0, is_pvp INTEGER NOT NULL DEFAULT 0, "
              + "state TEXT NOT NULL DEFAULT 'ACTIVE', updated_at INTEGER NOT NULL)");
    }
    // Watch stage: missing room rejected, self-watch rejected, active room succeeds, closed rejected
    Map<String, Object> missingWatch = dispatchAndDecode(
        db, watcher, P12CombatStageService.OP_WATCH_STAGE, new PacketWriter().u32(77).toByteArray());
    check(asLong(missingWatch, "RoomNumber") == 0L && asInt(missingWatch, "StageHash") == 0,
        "missing watch room returns 0");
    check(asIntList(missingWatch, "Classes").isEmpty(), "missing watch room Classes empty");
    StageLobbyStateStore.registerWatchableRoom(
        dao, 77L, 501, 0x1234, "BossSector03", 4, 2, false, List.of(1, 3, 5));
    Map<String, Object> selfWatch = dispatchAndDecode(
        db, host, P12CombatStageService.OP_WATCH_STAGE, new PacketWriter().u32(77).toByteArray());
    check(asLong(selfWatch, "RoomNumber") == 0L, "host cannot watch own room");
    Map<String, Object> okWatch = dispatchAndDecode(
        db, watcher, P12CombatStageService.OP_WATCH_STAGE, new PacketWriter().u32(77).toByteArray());
    check(asLong(okWatch, "RoomNumber") == 77L && "BossSector03".equals(okWatch.get("SectorId"))
        && asInt(okWatch, "Difficulty") == 4 && asInt(okWatch, "StageHash") == 0x1234,
        "valid watch returns real room metadata");
    check(List.of(1, 3, 5).equals(asIntList(okWatch, "Classes")),
        "0xB88A wire Classes array decodes [1, 3, 5]");
    StageLobbyStateStore.closeWatchableRoom(dao, 77L);
    Map<String, Object> closedWatch = dispatchAndDecode(
        db, watcher, P12CombatStageService.OP_WATCH_STAGE, new PacketWriter().u32(77).toByteArray());
    check(asLong(closedWatch, "RoomNumber") == 0L, "closed room cannot be watched");
    check(asIntList(closedWatch, "Classes").isEmpty(), "closed watch room Classes empty");

    // Role combat select & cancel state machine
    Map<String, Object> badSelect = dispatchAndDecode(
        db, host, P12CombatStageService.OP_ROLE_COMBAT_SELECT, new byte[0]);
    check(asInt(badSelect, "Result") == 1, "empty role combat select rejected");
    byte[] badDiffBody = new PacketWriter().bytes(RoleListBuilder.wstr("Ep02Stage01")).u32(999).toByteArray();
    Map<String, Object> badDiff = dispatchAndDecode(
        db, host, P12CombatStageService.OP_ROLE_COMBAT_SELECT, badDiffBody);
    check(asInt(badDiff, "Result") == 1, "invalid stage difficulty rejected");
    Map<String, Object> earlyCancel = dispatchAndDecode(
        db, host, P12CombatStageService.OP_ROLE_COMBAT_CANCEL, new byte[0]);
    check(asInt(earlyCancel, "Result") == 1, "cancel without active selection rejected");

    byte[] validSelectBody = new PacketWriter().bytes(RoleListBuilder.wstr("Ep02Stage01")).u32(3).toByteArray();
    Map<String, Object> okSelect = dispatchAndDecode(
        db, host, P12CombatStageService.OP_ROLE_COMBAT_SELECT, validSelectBody);
    check(asInt(okSelect, "Result") == 0 && "Ep02Stage01".equals(okSelect.get("StageId"))
        && asInt(okSelect, "DifficultyType") == 3, "valid role combat select accepted");
    dispatchAndDecode(db, host, P12CombatStageService.OP_ROLE_CHANGE_READY, new byte[] {1});
    Map<String, Object> lockedSelect = dispatchAndDecode(
        db, host, P12CombatStageService.OP_ROLE_COMBAT_SELECT, validSelectBody);
    check(asInt(lockedSelect, "Result") == 1, "role combat select rejected while ready-locked");
    Map<String, Object> okCancel = dispatchAndDecode(
        db, host, P12CombatStageService.OP_ROLE_COMBAT_CANCEL, new byte[0]);
    check(asInt(okCancel, "Result") == 0 && dao.loadProgressionLevel(501, "role_change_ready", 1) == 0,
        "cancel clears stage and ready state");

    // Chaos Tower difficulty validation
    dao.upsertProgressionState(501, "chaos_tower_max_difficulty", "5", 5);
    dispatchAndDecode(db, host, P12CombatStageService.OP_SELECT_CHAOS_DIFFICULTY, new PacketWriter().u32(-1).toByteArray());
    dispatchAndDecode(db, host, P12CombatStageService.OP_SELECT_CHAOS_DIFFICULTY, new PacketWriter().u32(8).toByteArray());
    check(dao.loadProgressionLevel(501, "chaos_tower_difficulty", 0) == 0, "invalid/locked chaos difficulty ignored");
    dispatchAndDecode(db, host, P12CombatStageService.OP_SELECT_CHAOS_DIFFICULTY, new PacketWriter().u32(4).toByteArray());
    check(dao.loadProgressionLevel(501, "chaos_tower_difficulty", 0) == 4, "valid chaos difficulty persisted");

    // Dice roll range & anti-reroll per round
    Map<String, Object> roll1 = dispatchAndDecode(
        db, host, P12CombatStageService.OP_ROLL_DICE, new PacketWriter().u32(900).toByteArray());
    int rolledVal = asInt(roll1, "RandomNumber");
    check(asInt(roll1, "Result") == 0 && rolledVal >= 1 && rolledVal <= 100, "round dice roll in [1,100]");
    Map<String, Object> rollDup = dispatchAndDecode(
        db, host, P12CombatStageService.OP_ROLL_DICE, new PacketWriter().u32(900).toByteArray());
    check(asInt(rollDup, "Result") == 1 && asInt(rollDup, "RandomNumber") == rolledVal,
        "duplicate round dice roll rejected with original value");

    // Village DPS monotonic persistence & boundary guards
    dispatchAndDecode(db, host, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u32(123).toByteArray());
    dispatchAndDecode(db, host, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(-1L).toByteArray());
    dispatchAndDecode(db, host, P12CombatStageService.OP_CHANGE_VILLAGE_DPS,
        new PacketWriter().u64(StageLobbyStateStore.MAX_VALID_VILLAGE_DPS + 1L).toByteArray());
    check(P12CombatStageService.peakVillageDps(dao, 501) == 0L, "invalid/overflow village DPS rejected");

    host.currentStage("Ep01Village01");
    dao.upsertProgressionState(501, "village_dps_peak", "50000", 50000);
    dispatchAndDecode(db, host, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(30000L).toByteArray());
    check(P12CombatStageService.peakVillageDps(dao, 501) == 50000L, "lower/spoofed village DPS preserves peak");
    host.currentStage("Ep01Stage01");
    dispatchAndDecode(db, host, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(99999L).toByteArray());
    check(P12CombatStageService.peakVillageDps(dao, 501) == 50000L, "combat dungeon cannot update village DPS");
    host.currentStage("Ep01Village01");
    dispatchAndDecode(db, host, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(95000L).toByteArray());
    check(P12CombatStageService.peakVillageDps(dao, 501) == 50000L,
        "client-reported higher village DPS ignored when authoritative status unavailable");
  }

  private static void verifyLifecycleBridgeEndToEnd() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-loop-g12-bridge-");
    Path dbPath = dir.resolve("g12-bridge.db");
    Database bridgeDb = new Database(dbPath.toString());
    try {
      try (Connection conn = bridgeDb.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS game_character ("
                + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, class_id INTEGER, level INTEGER)");
        st.execute(
            "INSERT INTO game_character VALUES "
                + "(701, 9701, 'SyncAlpha', 2, 70), "
                + "(702, 9702, 'SyncBeta', 4, 65), "
                + "(703, 9703, 'LowbieEvt', 1, 20)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS stage_clear_commit("
                + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL, "
                + "difficulty TEXT NOT NULL, clear_time_sec REAL NOT NULL, clear_exp INTEGER NOT NULL, "
                + "clear_gold INTEGER NOT NULL, body_hash TEXT NOT NULL, "
                + "committed_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, "
                + "PRIMARY KEY(character_id, run_id))");
        st.execute(
            "INSERT INTO stage_clear_commit "
                + "(character_id, run_id, stage_id, difficulty, clear_time_sec, clear_exp, clear_gold, body_hash) VALUES "
                + "(701, 'run-a1', 'Arena_Stage01', 'INFINITE_5', 24.5, 4000, 3000, 'h1'), "
                + "(702, 'run-a2', 'Arena_Stage01', 'MASTER', 31.0, 2000, 1500, 'h2'), "
                + "(701, 'run-mw1', 'MonsterWave_Stage01', 'INFINITE_8', 48.0, 6000, 5000, 'h3'), "
                + "(702, 'run-mw2', 'MonsterWave_Stage01', 'INFINITE_8', 42.0, 6000, 5000, 'h4'), "
                + "(701, 'run-n1', 'Ep01Stage01', 'HERO', 18.0, 1200, 800, 'h5')");
      }

      Session alpha = makeSession(701, 9701L, 7010, "SyncAlpha");
      Session beta = makeSession(702, 9702L, 7020, "SyncBeta");
      Session lowbie = makeSession(703, 9703L, 7030, "LowbieEvt");

      // Multi-character arena & monster wave sync via packet queries only (no direct Store write calls)
      Map<String, Object> alphaArenaRank =
          dispatchAndDecode(bridgeDb, alpha, P12CombatStageService.OP_REQUEST_ARENA_RANK, new byte[0]);
      check(asLong(alphaArenaRank, "RankNumber") == 1L && asLong(alphaArenaRank, "TotalRankCount") == 2L
          && asLong(alphaArenaRank, "ClearSectorCount") == 5L,
          "bridge arena rank synced for SyncAlpha rank=1");
      Map<String, Object> betaArenaRank =
          dispatchAndDecode(bridgeDb, beta, P12CombatStageService.OP_REQUEST_ARENA_RANK, new byte[0]);
      check(asLong(betaArenaRank, "RankNumber") == 2L && asLong(betaArenaRank, "ClearSectorCount") == 3L,
          "bridge arena rank synced for SyncBeta rank=2");

      Map<String, Object> alphaArenaInfo =
          dispatchAndDecode(bridgeDb, alpha, P12CombatStageService.OP_REQUEST_ARENA_INFO, new byte[0]);
      check(asLong(alphaArenaInfo, "ClearFloorNumber") == 5L && asLong(alphaArenaInfo, "LastSectorClearTime") == 24L,
          "bridge arena info reflects synced clear floor and time");

      Map<String, Object> alphaClearCnt1 =
          dispatchAndDecode(bridgeDb, alpha, P12CombatStageService.OP_REQUEST_ARENA_CLEAR_COUNT, new byte[0]);
      Map<String, Object> alphaClearCnt2 =
          dispatchAndDecode(bridgeDb, alpha, P12CombatStageService.OP_REQUEST_ARENA_CLEAR_COUNT, new byte[0]);
      check(asLong(alphaClearCnt1, "ClearCount") == 1L && asLong(alphaClearCnt2, "ClearCount") == 1L,
          "bridge arena_clear_count increments once and repeated query does not double count");

      Map<String, Object> alphaWaveRank =
          dispatchAndDecode(bridgeDb, alpha, P12CombatStageService.OP_MONSTER_WAVE_RANK, new byte[0]);
      check(asLong(alphaWaveRank, "RankNumber") == 2L && asLong(alphaWaveRank, "TotalRankCount") == 2L,
          "bridge monster wave rank synced with faster SyncBeta ahead");
      Map<String, Object> betaWaveSearch = dispatchAndDecode(
          bridgeDb, alpha, P12CombatStageService.OP_SEARCH_MONSTER_WAVE_RANK, RoleListBuilder.wstr("SyncBeta"));
      check(asLong(betaWaveSearch, "RankNumber") == 1L && "SyncBeta".equals(betaWaveSearch.get("PlayerId")),
          "bridge monster wave search finds SyncBeta at rank 1");

      // Forged sub-second clear_time_sec (0.0001 -> 1ms) must not enter either board or displace rank 1
      try (Connection conn = bridgeDb.open(); Statement st = conn.createStatement()) {
        st.execute("INSERT INTO game_character VALUES (704, 9704, 'SpeedCheater', 3, 70)");
        st.execute(
            "INSERT INTO stage_clear_commit "
                + "(character_id, run_id, stage_id, difficulty, clear_time_sec, clear_exp, clear_gold, body_hash) VALUES "
                + "(704, 'run-a-cheat', 'Arena_Stage01', 'INFINITE_5', 0.0001, 4000, 3000, 'h-cheat-a'), "
                + "(704, 'run-mw-cheat', 'MonsterWave_Stage01', 'INFINITE_8', 0.0001, 6000, 5000, 'h-cheat-mw')");
      }
      Map<String, Object> alphaArenaAfterCheat =
          dispatchAndDecode(bridgeDb, alpha, P12CombatStageService.OP_REQUEST_ARENA_RANK, new byte[0]);
      check(asLong(alphaArenaAfterCheat, "RankNumber") == 1L
          && asLong(alphaArenaAfterCheat, "TotalRankCount") == 2L,
          "bridge arena rank 1 and total count unaffected by 0.0001s forged clear");
      Map<String, Object> cheaterArenaSearch = dispatchAndDecode(
          bridgeDb, alpha, P12CombatStageService.OP_SEARCH_ARENA_RANK, RoleListBuilder.wstr("SpeedCheater"));
      check(asInt(cheaterArenaSearch, "Result") == 1 && asLong(cheaterArenaSearch, "RankNumber") == 0L,
          "bridge forged 0.0001s arena clear excluded from arena ranking");

      Map<String, Object> betaWaveAfterCheat =
          dispatchAndDecode(bridgeDb, beta, P12CombatStageService.OP_MONSTER_WAVE_RANK, new byte[0]);
      check(asLong(betaWaveAfterCheat, "RankNumber") == 1L
          && asLong(betaWaveAfterCheat, "TotalRankCount") == 2L,
          "bridge monster wave rank 1 and total count unaffected by 0.0001s forged clear");
      Map<String, Object> cheaterWaveSearch = dispatchAndDecode(
          bridgeDb, alpha, P12CombatStageService.OP_SEARCH_MONSTER_WAVE_RANK, RoleListBuilder.wstr("SpeedCheater"));
      check(asInt(cheaterWaveSearch, "Result") == 1 && asLong(cheaterWaveSearch, "RankNumber") == 0L,
          "bridge forged 0.0001s monster wave clear excluded from monster wave ranking");

      // Graded reward unlocked by synced clear, then duplicate blocked
      // Graded reward unlocked by synced clear, then duplicate, alias double-dip, and normal stage blocked
      Map<String, Object> gradedClaim = dispatchAndDecode(
          bridgeDb, alpha, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(5).toByteArray());
      check(asLong(gradedClaim, "ClearedSectorCount") == 5L && asInt(gradedClaim, "MvpPlayerClass") == 2,
          "bridge graded reward tier 5 unlocked from stage_clear_commit");
      Map<String, Object> gradedDup = dispatchAndDecode(
          bridgeDb, alpha, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new PacketWriter().u32(5).toByteArray());
      check(asLong(gradedDup, "ClearedSectorCount") == 0L, "bridge graded reward duplicate rejected");
      Map<String, Object> gradedAliasDup = dispatchAndDecode(
          bridgeDb, alpha, P12CombatStageService.OP_REQUEST_GRADED_REWARD,
          new PacketWriter().bytes(RoleListBuilder.wstr("Arena_Stage01")).u32(5).toByteArray());
      check(asLong(gradedAliasDup, "ClearedSectorCount") == 0L,
          "bridge graded reward Arena_Stage01 alias double-dip rejected");
      Map<String, Object> gradedNormalStage = dispatchAndDecode(
          bridgeDb, alpha, P12CombatStageService.OP_REQUEST_GRADED_REWARD,
          new PacketWriter().bytes(RoleListBuilder.wstr("Ep01Stage01")).u32(9).toByteArray());
      check(asLong(gradedNormalStage, "ClearedSectorCount") == 0L,
          "bridge graded reward Ep01Stage01 normal stage rejected");
      check(countGradedLedgerRows(bridgeDb, 701) == 1,
          "bridge graded reward ledger keeps only 1 legitimate grant for SyncAlpha");
      try (Connection conn = bridgeDb.open();
          PreparedStatement ps = conn.prepareStatement(
              "SELECT COUNT(*) FROM g12_graded_stage_progress "
                  + "WHERE character_id = 701 AND stage_id IN ('Arena_Stage01', 'Ep01Stage01')")) {
        try (ResultSet rs = ps.executeQuery()) {
          check(rs.next() && rs.getInt(1) == 0,
              "g12_graded_stage_progress contains no Arena_Stage01 or Ep01Stage01 dirty keys");
        }
      }

      // Watchable room auto-registration on OP_RENEW_SECTOR and auto-close on OP_STAGE_FAIL & town return
      alpha.currentStage("Ep03Stage02");
      alpha.combatSector("Sector02");
      alpha.dungeonDifficulty(4);
      long hostRoom = StageG12LifecycleBridge.resolveWatchableRoomNumber(alpha, 701);
      byte[] watchBody = new PacketWriter().u32((int) hostRoom).toByteArray();
      check(P12CombatReports.handle(bridgeDb, alpha, new Packet(P12CombatReports.OP_RENEW_SECTOR, new byte[0]), null, null),
          "OP_RENEW_SECTOR handled with db");
      Map<String, Object> watchOpen =
          dispatchAndDecode(bridgeDb, beta, P12CombatStageService.OP_WATCH_STAGE, watchBody);
      check(asLong(watchOpen, "RoomNumber") == hostRoom && "Sector02".equals(watchOpen.get("SectorId"))
          && asInt(watchOpen, "Difficulty") == 4
          && List.of(2).equals(asIntList(watchOpen, "Classes")),
          "spectator joins auto-registered watchable room with host class from game_character");
      check(StageLobbyStateStore.spectatorsForRoom(hostRoom).contains(702),
          "spectator session index records active watcher");
      check(P12CombatReports.handle(bridgeDb, alpha, new Packet(P12CombatReports.OP_STAGE_FAIL, new byte[0]), null, null),
          "OP_STAGE_FAIL handled with db");
      check(StageLobbyStateStore.spectatorsForRoom(hostRoom).isEmpty(),
          "closing watchable room clears spectator session index");
      Map<String, Object> watchAfterFail =
          dispatchAndDecode(bridgeDb, beta, P12CombatStageService.OP_WATCH_STAGE, watchBody);
      check(asLong(watchAfterFail, "RoomNumber") == 0L, "OP_STAGE_FAIL closes watchable room");

      // Re-register and verify unauthorized OP_JOIN_TEST_VILLAGE does NOT close watchable room,
      // while authorized OP_JOIN_TEST_VILLAGE closes it
      P12CombatReports.handle(bridgeDb, alpha, new Packet(P12CombatReports.OP_RENEW_SECTOR, new byte[0]), null, null);
      Map<String, Object> watchReopened =
          dispatchAndDecode(bridgeDb, beta, P12CombatStageService.OP_WATCH_STAGE, watchBody);
      check(asLong(watchReopened, "RoomNumber") == hostRoom, "watchable room reopened on next sector renew");
      dispatchAndDecode(bridgeDb, alpha, P12CombatStageService.OP_JOIN_TEST_VILLAGE, RoleListBuilder.wstr("Ep01Village01"));
      Map<String, Object> watchAfterDeniedTown =
          dispatchAndDecode(bridgeDb, beta, P12CombatStageService.OP_WATCH_STAGE, watchBody);
      check(asLong(watchAfterDeniedTown, "RoomNumber") == hostRoom,
          "unauthorized OP_JOIN_TEST_VILLAGE must not close watchable room");
      System.setProperty("jfzr.stage.allowTestCommands", "true");
      try {
        dispatchAndDecode(bridgeDb, alpha, P12CombatStageService.OP_JOIN_TEST_VILLAGE, RoleListBuilder.wstr("Ep01Village01"));
      } finally {
        System.clearProperty("jfzr.stage.allowTestCommands");
      }
      Map<String, Object> watchAfterTown =
          dispatchAndDecode(bridgeDb, beta, P12CombatStageService.OP_WATCH_STAGE, watchBody);
      check(asLong(watchAfterTown, "RoomNumber") == 0L, "authorized return to village closes watchable room");

      // Default event stage rules auto-loaded without manual configureStageLimitRule:
      // Event_ChaosTrial has dailyLimit=1, weeklyLimit=3, minLevel=60
      byte[] chaosTrialBody = RoleListBuilder.wstr("Event_ChaosTrial");
      Map<String, Object> lowbieChaos =
          dispatchAndDecode(bridgeDb, lowbie, P12CombatStageService.OP_START_EVENT_STAGE, chaosTrialBody);
      check(Boolean.FALSE.equals(lowbieChaos.get("IsValidationPass")),
          "default event rule rejects under-level character for Event_ChaosTrial");
      Map<String, Object> alphaChaos1 =
          dispatchAndDecode(bridgeDb, alpha, P12CombatStageService.OP_START_EVENT_STAGE, chaosTrialBody);
      Map<String, Object> alphaChaos2 =
          dispatchAndDecode(bridgeDb, alpha, P12CombatStageService.OP_START_EVENT_STAGE, chaosTrialBody);
      check(Boolean.TRUE.equals(alphaChaos1.get("IsValidationPass"))
          && Boolean.FALSE.equals(alphaChaos2.get("IsValidationPass")),
          "default event rule enforces dailyLimit=1 for Event_ChaosTrial");
    } finally {
      P12CombatReports.clearState(makeSession(701, 9701L, 7010, "SyncAlpha"));
      P12WaveRouter.shutdownBatchEngine(bridgeDb);
      bridgeDb.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void verifyDiceRoundAndVillageDpsGuards(Database db, P12WaveStateDao dao)
      throws Exception {
    Session diceHero = makeSession(601, 601L, 6010, "DiceGuardHero");
    // 0x4214: empty body (roundId=0), explicit roundId=0, and negative roundId must all be rejected
    Map<String, Object> emptyRoll =
        dispatchAndDecode(db, diceHero, P12CombatStageService.OP_ROLL_DICE, new byte[0]);
    check(asInt(emptyRoll, "Result") == 1 && asInt(emptyRoll, "RandomNumber") == 0,
        "empty 0x4214 rejected with Result=1 RandomNumber=0");
    Map<String, Object> zeroRoll1 = dispatchAndDecode(
        db, diceHero, P12CombatStageService.OP_ROLL_DICE, new PacketWriter().u32(0).toByteArray());
    Map<String, Object> zeroRoll2 = dispatchAndDecode(
        db, diceHero, P12CombatStageService.OP_ROLL_DICE, new PacketWriter().u32(0).toByteArray());
    check(asInt(zeroRoll1, "Result") == 1 && asInt(zeroRoll1, "RandomNumber") == 0
        && asInt(zeroRoll2, "Result") == 1 && asInt(zeroRoll2, "RandomNumber") == 0,
        "repeated roundId=0 never rolls random number");
    Map<String, Object> negRoll = dispatchAndDecode(
        db, diceHero, P12CombatStageService.OP_ROLL_DICE, new PacketWriter().u32(-7).toByteArray());
    check(asInt(negRoll, "Result") == 1 && asInt(negRoll, "RandomNumber") == 0,
        "negative roundId rejected with Result=1 RandomNumber=0");
    check("".equals(dao.getPreference(601, "last_dice_roll", "")),
        "rejected roundId<=0 does not write last_dice_roll");

    // Valid roundId > 0 succeeds once, then duplicate returns original roll with Result=1
    Map<String, Object> validRoll = dispatchAndDecode(
        db, diceHero, P12CombatStageService.OP_ROLL_DICE, new PacketWriter().u32(1001).toByteArray());
    int rolled = asInt(validRoll, "RandomNumber");
    check(asInt(validRoll, "Result") == 0 && rolled >= 1 && rolled <= 100,
        "positive roundId succeeds with roll in [1,100]");
    Map<String, Object> dupRoll = dispatchAndDecode(
        db, diceHero, P12CombatStageService.OP_ROLL_DICE, new PacketWriter().u32(1001).toByteArray());
    check(asInt(dupRoll, "Result") == 1 && asInt(dupRoll, "RandomNumber") == rolled,
        "duplicate positive roundId returns original roll");
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM g12_dice_roll_log WHERE character_id = ? AND round_id <= 0")) {
      ps.setInt(1, 601);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next() && rs.getInt(1) == 0, "no round_id<=0 persisted in g12_dice_roll_log");
      }
    }

    // 0x140C: online session (channel != null) requires valid town stage
    EmbeddedChannel onlineChannel = new EmbeddedChannel();
    try {
      Session online = new Session("g12-online-602", onlineChannel, null);
      online.characterId(602);
      online.accountId(602L);
      online.playerSerial(6020);
      online.account("OnlineDpsHero");

      // Bare unwrapped packet rejected on online channel
      online.currentStage("Ep01Village01");
      Map<String, Object> bareOnlineReply = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(59000L).toByteArray());
      check(asLong(bareOnlineReply, "Value") == 0L && P12CombatStageService.peakVillageDps(dao, 602) == 0L,
          "online bare OP_CHANGE_VILLAGE_DPS rejected");
      online.currentStage(null);

      // Null and blank currentStage rejected for online session
      Map<String, Object> nullStageReply = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS,
          wrapNativeEnvelope(P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(40000L).toByteArray(), 1));
      check(asLong(nullStageReply, "Value") == 0L && P12CombatStageService.peakVillageDps(dao, 602) == 0L,
          "online null currentStage rejected");
      online.currentStage("   ");
      Map<String, Object> blankStageReply = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS,
          wrapNativeEnvelope(P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(45000L).toByteArray(), 2));
      check(asLong(blankStageReply, "Value") == 0L && P12CombatStageService.peakVillageDps(dao, 602) == 0L,
          "online blank currentStage rejected");

      // Combat dungeon stages rejected for online session
      online.currentStage("Ep01Stage01");
      Map<String, Object> dungeonReply = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS,
          wrapNativeEnvelope(P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(50000L).toByteArray(), 3));
      check(asLong(dungeonReply, "Value") == 0L && P12CombatStageService.peakVillageDps(dao, 602) == 0L,
          "online combat dungeon rejected");
      online.currentStage("Ep01VillageStage01");
      Map<String, Object> hybridDungeonReply = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS,
          wrapNativeEnvelope(P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(55000L).toByteArray(), 4));
      check(asLong(hybridDungeonReply, "Value") == 0L && P12CombatStageService.peakVillageDps(dao, 602) == 0L,
          "online village-named stage dungeon rejected");

      // Valid town scenes ignore untrusted client-reported values and preserve existing peak
      dao.upsertProgressionState(602, "village_dps_peak", "60000", 60000);
      online.currentStage("Ep01Village01");
      Map<String, Object> villageReply = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS,
          wrapNativeEnvelope(P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(999999L).toByteArray(), 5));
      check(asLong(villageReply, "Value") == 60000L && P12CombatStageService.peakVillageDps(dao, 602) == 60000L,
          "online Ep01Village01 ignores client spoof and preserves peak");
      online.currentStage("TownA");
      Map<String, Object> townReply = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS,
          wrapNativeEnvelope(P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(70000L).toByteArray(), 6));
      check(asLong(townReply, "Value") == 60000L && P12CombatStageService.peakVillageDps(dao, 602) == 60000L,
          "online TownA ignores client spoof and preserves peak");
      online.currentStage("Lobby01");
      Map<String, Object> lobbyReply = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS,
          wrapNativeEnvelope(P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(80000L).toByteArray(), 7));
      check(asLong(lobbyReply, "Value") == 60000L && P12CombatStageService.peakVillageDps(dao, 602) == 60000L,
          "online Lobby01 ignores client spoof and preserves peak");

      // Leaving town to empty stage or dungeon returns existing peak without overwriting
      online.currentStage("");
      Map<String, Object> leftTownReply = dispatchAndDecode(
          db, online, P12CombatStageService.OP_CHANGE_VILLAGE_DPS,
          wrapNativeEnvelope(P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(99999L).toByteArray(), 8));
      check(asLong(leftTownReply, "Value") == 60000L && P12CombatStageService.peakVillageDps(dao, 602) == 60000L,
          "online empty stage preserves existing peak");
    } finally {
      onlineChannel.finishAndReleaseAll();
    }

    // 0x140C: offline session (channel == null) also rejects untrusted client-reported values
    Session offline = makeSession(603, 603L, 6030, "OfflineDpsHero");
    dao.upsertProgressionState(603, "village_dps_peak", "42000", 42000);
    Map<String, Object> offlineNoStage = dispatchAndDecode(
        db, offline, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(99000L).toByteArray());
    check(asLong(offlineNoStage, "Value") == 42000L && P12CombatStageService.peakVillageDps(dao, 603) == 42000L,
        "offline channel==null preserves peak without accepting spoofed DPS");
    offline.currentStage("Ep01Stage01");
    Map<String, Object> offlineDungeon = dispatchAndDecode(
        db, offline, P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(99000L).toByteArray());
    check(asLong(offlineDungeon, "Value") == 42000L && P12CombatStageService.peakVillageDps(dao, 603) == 42000L,
        "offline combat dungeon still rejected");
  }

  private static void verifyTransformRechallengeAndLobbyReady(Database db, P12WaveStateDao dao) {
    Session hero = makeSession(601, 601L, 6010, "LobbyHero");

    // 0xD509: empty, village, and invalid NpcId rejected; active dungeon + valid NpcId persisted
    Map<String, Object> emptyTransform =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, new byte[0]);
    check(Boolean.FALSE.equals(emptyTransform.get("IsValiationPass"))
        && "".equals(emptyTransform.get("NpcId")), "empty 0xD509 rejected");
    hero.currentStage("Ep01Village01");
    byte[] goblinMoveBody =
        new PacketWriter().bytes(RoleListBuilder.wstr("Boss_Goblin01")).u8(1).toByteArray();
    Map<String, Object> villageTransform =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, goblinMoveBody);
    check(Boolean.FALSE.equals(villageTransform.get("IsValiationPass"))
        && "".equals(dao.loadProgressionValue(601, "active_transform_monster", "")),
        "0xD509 rejected in village");

    hero.currentStage("Ep01Stage01");
    Map<String, Object> badIdTransform = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, RoleListBuilder.wstr("Bad Npc;drop"));
    check(Boolean.FALSE.equals(badIdTransform.get("IsValiationPass"))
        && "".equals(dao.loadProgressionValue(601, "active_transform_monster", "")),
        "0xD509 rejects unsafe NpcId");

    Map<String, Object> okTransform =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, goblinMoveBody);
    check(Boolean.TRUE.equals(okTransform.get("IsValiationPass"))
        && Boolean.TRUE.equals(okTransform.get("IsMovePosition"))
        && "Boss_Goblin01".equals(okTransform.get("NpcId"))
        && "Boss_Goblin01".equals(dao.loadProgressionValue(601, "active_transform_monster", ""))
        && dao.loadProgressionLevel(601, "active_transform_monster", 0) == 1,
        "valid 0xD509 persists active_transform_monster with move flag");

    Map<String, Object> noMoveTransform = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, RoleListBuilder.wstr("Mob_Wolf02"));
    check(Boolean.TRUE.equals(noMoveTransform.get("IsValiationPass"))
        && Boolean.FALSE.equals(noMoveTransform.get("IsMovePosition"))
        && "Mob_Wolf02".equals(noMoveTransform.get("NpcId"))
        && "Mob_Wolf02".equals(dao.loadProgressionValue(601, "active_transform_monster", "")),
        "valid 0xD509 without move flag updates state");

    Map<String, Object> emptyAfterValid =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_TRANSFORM_MONSTER, new byte[0]);
    check(Boolean.FALSE.equals(emptyAfterValid.get("IsValiationPass"))
        && "Mob_Wolf02".equals(dao.loadProgressionValue(601, "active_transform_monster", "")),
        "invalid 0xD509 does not overwrite persisted transform");

    // 0x1825, 0x1B9D, 0x2A96, 0x749E and 0xBDD4 vs 0x23BE
    hero.currentStage("");
    Map<String, Object> noStageStart =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_AVAILABLE_START_STAGE, new byte[0]);
    check(asInt(noStageStart, "Result") == 1 && "LobbyHero".equals(noStageStart.get("PlayerId")),
        "0x1825 rejected without selected or active stage");

    Map<String, Object> noStageReady =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_ROLE_CHANGE_READY, new byte[] {1});
    check(asInt(noStageReady, "Result") == 1 && Boolean.FALSE.equals(noStageReady.get("IsReady"))
        && dao.loadProgressionLevel(601, "role_change_ready", 0) == 0,
        "0x1B9D(true) rejected without selected stage");

    Map<String, Object> noStageRestart = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_STAGE_RESTART_READY, new PacketWriter().u32(1).toByteArray());
    check(asInt(noStageRestart, "Result") == 1 && asInt(noStageRestart, "ReadyState") == 0,
        "0x2A96 rejected without stage context");

    Map<String, Object> badRole0 = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_REQUEST_ROLE_SELECT, new PacketWriter().u32(0).toByteArray());
    Map<String, Object> badRoleNeg = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_REQUEST_ROLE_SELECT, new PacketWriter().u32(-5).toByteArray());
    Map<String, Object> badRoleEmpty =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_REQUEST_ROLE_SELECT, new byte[0]);
    check(asInt(badRole0, "Result") == 1 && asInt(badRoleNeg, "Result") == 1
        && asInt(badRoleEmpty, "Result") == 1
        && dao.loadProgressionLevel(601, "selected_role_type", 0) == 0,
        "0x749E rejects empty and roleType <= 0");

    Map<String, Object> okRole2 = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_REQUEST_ROLE_SELECT, new PacketWriter().u32(2).toByteArray());
    check(asInt(okRole2, "Result") == 0 && asInt(okRole2, "RoleType") == 2
        && dao.loadProgressionLevel(601, "selected_role_type", 0) == 2,
        "0x749E accepts valid roleType=2");

    // 0x23BE uses independent teleport_guide_popups; 0xBDD4 rejected without stage context
    Map<String, Object> guidePopup =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_TELEPORT_GUIDE_POPUP, new byte[0]);
    check(asInt(guidePopup, "Result") == 0
        && dao.loadProgressionLevel(601, "teleport_guide_popups", 0) == 1
        && dao.loadProgressionLevel(601, "stage_rechallenges", 0) == 0,
        "0x23BE increments teleport_guide_popups without touching stage_rechallenges");

    Map<String, Object> noCtxRechallenge =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_REQUEST_RECHALLENGE, new byte[0]);
    check(asInt(noCtxRechallenge, "Result") == 1
        && dao.loadProgressionLevel(601, "stage_rechallenges", 0) == 0,
        "0xBDD4 rejected without stage context");

    // Select stage -> 0x1825, 0x2A96, 0x1B9D lock/unlock, 0x749E lock guard, 0xBDD4
    byte[] stageSel = new PacketWriter().bytes(RoleListBuilder.wstr("Ep03Stage02")).u32(4).toByteArray();
    check(asInt(dispatchAndDecode(db, hero, P12CombatStageService.OP_ROLE_COMBAT_SELECT, stageSel), "Result") == 0,
        "select Ep03Stage02");

    Map<String, Object> okStart =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_AVAILABLE_START_STAGE, new byte[0]);
    check(asInt(okStart, "Result") == 0, "0x1825 accepted after stage select");

    Map<String, Object> badRestartRange = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_STAGE_RESTART_READY, new PacketWriter().u32(3).toByteArray());
    Map<String, Object> emptyRestart =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_STAGE_RESTART_READY, new byte[0]);
    check(asInt(badRestartRange, "Result") == 1 && asInt(emptyRestart, "Result") == 1,
        "0x2A96 rejects out-of-range and empty body");
    Map<String, Object> okRestart1 = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_STAGE_RESTART_READY, new PacketWriter().u32(1).toByteArray());
    check(asInt(okRestart1, "Result") == 0 && asInt(okRestart1, "ReadyState") == 1
        && dao.loadProgressionLevel(601, "stage_restart_ready", 0) == 1,
        "0x2A96 accepts state=1 with stage context");

    Map<String, Object> lockReady =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_ROLE_CHANGE_READY, new byte[] {1});
    check(asInt(lockReady, "Result") == 0 && Boolean.TRUE.equals(lockReady.get("IsReady"))
        && dao.loadProgressionLevel(601, "role_change_ready", 0) == 1,
        "0x1B9D(true) locks ready after stage select");

    Map<String, Object> lockedRole = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_REQUEST_ROLE_SELECT, new PacketWriter().u32(3).toByteArray());
    check(asInt(lockedRole, "Result") == 1 && asInt(lockedRole, "RoleType") == 2
        && dao.loadProgressionLevel(601, "selected_role_type", 0) == 2,
        "0x749E rejected while ready-locked");

    Map<String, Object> lockedRechallenge =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_REQUEST_RECHALLENGE, new byte[0]);
    check(asInt(lockedRechallenge, "Result") == 1
        && dao.loadProgressionLevel(601, "stage_rechallenges", 0) == 0,
        "0xBDD4 rejected while ready-locked");

    // Unlock via 0x1B9D(false) -> allows 0x749E, 0x4D2F, and 0xBDD4
    Map<String, Object> unlockReady =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_ROLE_CHANGE_READY, new byte[] {0});
    check(asInt(unlockReady, "Result") == 0 && Boolean.FALSE.equals(unlockReady.get("IsReady"))
        && dao.loadProgressionLevel(601, "role_change_ready", 1) == 0,
        "0x1B9D(false) unlocks ready state");

    Map<String, Object> okRole3 = dispatchAndDecode(
        db, hero, P12CombatStageService.OP_REQUEST_ROLE_SELECT, new PacketWriter().u32(3).toByteArray());
    check(asInt(okRole3, "Result") == 0 && asInt(okRole3, "RoleType") == 3
        && dao.loadProgressionLevel(601, "selected_role_type", 0) == 3,
        "0x749E succeeds after 0x1B9D(false) unlock");

    byte[] stageSel2 = new PacketWriter().bytes(RoleListBuilder.wstr("Ep03Stage03")).u32(2).toByteArray();
    check(asInt(dispatchAndDecode(db, hero, P12CombatStageService.OP_ROLE_COMBAT_SELECT, stageSel2), "Result") == 0,
        "0x4D2F re-select succeeds after 0x1B9D(false) unlock");

    Map<String, Object> okRechallenge1 =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_REQUEST_RECHALLENGE, new byte[0]);
    check(asInt(okRechallenge1, "Result") == 0
        && dao.loadProgressionLevel(601, "stage_rechallenges", 0) == 1
        && dao.loadProgressionLevel(601, "teleport_guide_popups", 0) == 1,
        "0xBDD4 succeeds with selected stage and does not touch teleport_guide_popups");

    hero.currentStage("Ep03Stage03");
    Map<String, Object> okRechallenge2 =
        dispatchAndDecode(db, hero, P12CombatStageService.OP_REQUEST_RECHALLENGE, new byte[0]);
    check(asInt(okRechallenge2, "Result") == 0
        && dao.loadProgressionLevel(601, "stage_rechallenges", 0) == 2,
        "0xBDD4 increments stage_rechallenges in active dungeon");
  }

  private static void verifyConcurrentLobbyReadyAndDpsAtomicity(Database db, P12WaveStateDao dao)
      throws Exception {
    Session racer = makeSession(8101, 8101L, 81010, "AtomicRacer");
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      byte[] selectA = new PacketWriter().bytes(RoleListBuilder.wstr("Ep04Stage01")).u32(2).toByteArray();
      byte[] selectB = new PacketWriter().bytes(RoleListBuilder.wstr("Ep04Stage02")).u32(3).toByteArray();
      byte[] rolePick = new PacketWriter().u32(4).toByteArray();

      for (int round = 0; round < 40; round++) {
        dispatchAndDecode(db, racer, P12CombatStageService.OP_ROLE_CHANGE_READY, new byte[] {0});
        dispatchAndDecode(db, racer, P12CombatStageService.OP_ROLE_COMBAT_SELECT, selectA);

        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = List.of(
            pool.submit(() -> {
              awaitLatch(start);
              P12WaveRouter.dispatch(
                  db, racer, new Packet(P12CombatStageService.OP_ROLE_CHANGE_READY, new byte[] {1}), p -> {});
            }),
            pool.submit(() -> {
              awaitLatch(start);
              P12WaveRouter.dispatch(
                  db, racer, new Packet(P12CombatStageService.OP_ROLE_COMBAT_CANCEL, new byte[0]), p -> {});
            }),
            pool.submit(() -> {
              awaitLatch(start);
              P12WaveRouter.dispatch(
                  db, racer, new Packet(P12CombatStageService.OP_ROLE_COMBAT_SELECT, selectB), p -> {});
            }),
            pool.submit(() -> {
              awaitLatch(start);
              P12WaveRouter.dispatch(
                  db, racer, new Packet(P12CombatStageService.OP_REQUEST_ROLE_SELECT, rolePick), p -> {});
            }));
        start.countDown();
        for (Future<?> f : futures) {
          f.get();
        }
        dao.flush();
        int ready = dao.loadProgressionLevel(8101, "role_change_ready", 0);
        String stage = dao.loadProgressionValue(8101, "role_combat_stage", "");
        check(!(ready != 0 && (stage == null || stage.isBlank())),
            "atomic invariant holds on round " + round + " (ready=" + ready + ", stage='" + stage + "')");
      }

      // Concurrent DPS updates must preserve monotonic maximum across DB and peakCache
      Session dpsRacer = makeSession(8102, 8102L, 81020, "AtomicDpsRacer");
      dpsRacer.currentStage("Ep01Village01");
      dao.upsertProgressionState(8102, "village_dps_peak", "50000", 50000);
      long[] reports = {12000L, 950000L, 45000L, 880000L, 15000L, 999999L, 22000L, 500000L};
      CountDownLatch dpsStart = new CountDownLatch(1);
      List<Future<?>> dpsFutures = new ArrayList<>();
      for (long value : reports) {
        dpsFutures.add(pool.submit(() -> {
          awaitLatch(dpsStart);
          P12WaveRouter.dispatch(
              db,
              dpsRacer,
              new Packet(
                  P12CombatStageService.OP_CHANGE_VILLAGE_DPS,
                  new PacketWriter().u64(value).toByteArray()),
              p -> {});
        }));
      }
      dpsStart.countDown();
      for (Future<?> f : dpsFutures) {
        f.get();
      }
      dao.flush();
      long persistedPeak = Long.parseLong(dao.loadProgressionValue(8102, "village_dps_peak", "0"));
      check(persistedPeak == 50000L, "concurrent spoofed DPS preserves authoritative DB peak=50000");
      check(P12CombatStageService.peakVillageDps(dao, 8102) == 50000L, "concurrent DPS synced peak equals 50000");
    } finally {
      pool.shutdownNow();
    }
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static void verifyTestCommandPermissionAndInputSanitization(Database db, P12WaveStateDao dao) {
    Session normal = makeSession(8201, 8201L, 82010, "NormalPlayer");
    Session watcher = makeSession(8202, 8202L, 82020, "RoomWatcher");
    long roomId = StageG12LifecycleBridge.resolveWatchableRoomNumber(normal, 8201);
    StageLobbyStateStore.registerWatchableRoom(dao, roomId, 8201, 0x2222, "BossSec01", 3, 0, false);

    // 1. Unprivileged OP_JOIN_TEST_VILLAGE and OP_JOIN_TEST_STAGE must be hard-rejected
    dispatchAndDecode(db, normal, P12CombatStageService.OP_JOIN_TEST_VILLAGE, RoleListBuilder.wstr("Ep01Village01"));
    byte[] validTestStage = new PacketWriter().u32(101).bytes(RoleListBuilder.wstr("Sector02")).u32(2).toByteArray();
    dispatchAndDecode(db, normal, P12CombatStageService.OP_JOIN_TEST_STAGE, validTestStage);
    check("".equals(dao.loadProgressionValue(8201, "last_test_village", "")),
        "unprivileged OP_JOIN_TEST_VILLAGE does not persist");
    check("".equals(dao.loadProgressionValue(8201, "last_test_stage", "")),
        "unprivileged OP_JOIN_TEST_STAGE does not persist");
    Map<String, Object> stillOpen = dispatchAndDecode(
        db, watcher, P12CombatStageService.OP_WATCH_STAGE, new PacketWriter().u32((int) roomId).toByteArray());
    check(asLong(stillOpen, "RoomNumber") == roomId,
        "unprivileged OP_JOIN_TEST_VILLAGE does not close watchable room");

    // 2. Even with explicit test permission flag, invalid/empty/oversized/control-char fields are rejected
    String oversized = "A".repeat(65);
    System.setProperty("jfzr.stage.allowTestCommands", "true");
    try {
      dispatchAndDecode(db, normal, P12CombatStageService.OP_JOIN_TEST_VILLAGE, new byte[0]);
      dispatchAndDecode(db, normal, P12CombatStageService.OP_JOIN_TEST_VILLAGE, RoleListBuilder.wstr(oversized));
      dispatchAndDecode(db, normal, P12CombatStageService.OP_JOIN_TEST_VILLAGE, RoleListBuilder.wstr("Vil\n01"));
      check("".equals(dao.loadProgressionValue(8201, "last_test_village", "")),
          "invalid OP_JOIN_TEST_VILLAGE target rejected");
      Map<String, Object> stillOpenAfterBadTarget = dispatchAndDecode(
          db, watcher, P12CombatStageService.OP_WATCH_STAGE, new PacketWriter().u32((int) roomId).toByteArray());
      check(asLong(stillOpenAfterBadTarget, "RoomNumber") == roomId,
          "invalid OP_JOIN_TEST_VILLAGE target does not close watchable room");

      byte[] emptySector = new PacketWriter().u32(101).toByteArray();
      byte[] oversizedSector = new PacketWriter().u32(101).bytes(RoleListBuilder.wstr(oversized)).u32(2).toByteArray();
      byte[] ctrlSector = new PacketWriter().u32(101).bytes(RoleListBuilder.wstr("Sec\r\n01")).u32(2).toByteArray();
      byte[] badDiffStage = new PacketWriter().u32(101).bytes(RoleListBuilder.wstr("Sector02")).u32(999).toByteArray();
      dispatchAndDecode(db, normal, P12CombatStageService.OP_JOIN_TEST_STAGE, emptySector);
      dispatchAndDecode(db, normal, P12CombatStageService.OP_JOIN_TEST_STAGE, oversizedSector);
      dispatchAndDecode(db, normal, P12CombatStageService.OP_JOIN_TEST_STAGE, ctrlSector);
      dispatchAndDecode(db, normal, P12CombatStageService.OP_JOIN_TEST_STAGE, badDiffStage);
      check("".equals(dao.loadProgressionValue(8201, "last_test_stage", "")),
          "invalid OP_JOIN_TEST_STAGE sectorId/difficulty rejected");

      // Valid authorized test commands succeed
      dispatchAndDecode(db, normal, P12CombatStageService.OP_JOIN_TEST_STAGE, validTestStage);
      check("Sector02".equals(dao.loadProgressionValue(8201, "last_test_stage", ""))
          && dao.loadProgressionLevel(8201, "last_test_stage", 0) == 2,
          "authorized valid OP_JOIN_TEST_STAGE persists");
      dispatchAndDecode(db, normal, P12CombatStageService.OP_JOIN_TEST_VILLAGE, RoleListBuilder.wstr("Ep01Village01"));
      check("Ep01Village01".equals(dao.loadProgressionValue(8201, "last_test_village", "")),
          "authorized valid OP_JOIN_TEST_VILLAGE persists");
      Map<String, Object> closedAfterAuth = dispatchAndDecode(
          db, watcher, P12CombatStageService.OP_WATCH_STAGE, new PacketWriter().u32((int) roomId).toByteArray());
      check(asLong(closedAfterAuth, "RoomNumber") == 0L,
          "authorized valid OP_JOIN_TEST_VILLAGE closes watchable room");
    } finally {
      System.clearProperty("jfzr.stage.allowTestCommands");
    }

    // 3. OP_ADD_ACTION_COMMAND rejects oversized and control-char commands
    Map<String, Object> okCmd = dispatchAndDecode(
        db, normal, P12CombatStageService.OP_ADD_ACTION_COMMAND, RoleListBuilder.wstr("CMD_WAVE_01"));
    check("CMD_WAVE_01".equals(okCmd.get("CommandId")), "valid OP_ADD_ACTION_COMMAND accepted");
    Map<String, Object> longCmd = dispatchAndDecode(
        db, normal, P12CombatStageService.OP_ADD_ACTION_COMMAND, RoleListBuilder.wstr(oversized));
    check("".equals(longCmd.get("CommandId")), "oversized OP_ADD_ACTION_COMMAND rejected");
    Map<String, Object> newlineCmd = dispatchAndDecode(
        db, normal, P12CombatStageService.OP_ADD_ACTION_COMMAND, RoleListBuilder.wstr("CMD\nINJECT"));
    check("".equals(newlineCmd.get("CommandId")), "newline OP_ADD_ACTION_COMMAND rejected");
  }

  private static void verifyRateLimitingAndOnlineEnvelopeGuards(Database db, P12WaveStateDao dao) {
    Session spammer = makeSession(8301, 8301L, 83010, "RateLimitHero");
    spammer.currentStage("Ep01Village01");

    // 1. OP_TELEPORT_GUIDE_POPUP burst throttled after 3 (idempotent DB level=1)
    int guideOk = 0;
    int guideRejected = 0;
    for (int i = 0; i < 10; i++) {
      Map<String, Object> rep =
          dispatchAndDecode(db, spammer, P12CombatStageService.OP_TELEPORT_GUIDE_POPUP, new byte[0]);
      if (asInt(rep, "Result") == 0) {
        guideOk++;
      } else {
        guideRejected++;
      }
    }
    check(guideOk == 3 && guideRejected == 7
        && dao.loadProgressionLevel(8301, "teleport_guide_popups", 0) == 1,
        "OP_TELEPORT_GUIDE_POPUP throttled after 3 per window");

    // 2. OP_REQUEST_RECHALLENGE burst throttled after 4
    byte[] stageSel = new PacketWriter().bytes(RoleListBuilder.wstr("Ep05Stage01")).u32(2).toByteArray();
    dispatchAndDecode(db, spammer, P12CombatStageService.OP_ROLE_COMBAT_SELECT, stageSel);
    int rechallengeOk = 0;
    int rechallengeRejected = 0;
    for (int i = 0; i < 10; i++) {
      Map<String, Object> rep =
          dispatchAndDecode(db, spammer, P12CombatStageService.OP_REQUEST_RECHALLENGE, new byte[0]);
      if (asInt(rep, "Result") == 0) {
        rechallengeOk++;
      } else {
        rechallengeRejected++;
      }
    }
    check(rechallengeOk == 4 && rechallengeRejected == 6
        && dao.loadProgressionLevel(8301, "stage_rechallenges", 0) == 4,
        "OP_REQUEST_RECHALLENGE throttled after 4 per window");

    // 3. Online OP_RENEW_NPC_SUMMON burst throttled after 3 without writing fake progression rows
    // 4. Online channel NativeRequestEnvelope unwrapping & session binding checks
    spammer.currentStage("Ep05Stage01");
    StageLobbyStateStore.registerWatchableRoom(dao, 888L, 8301, 0x3333, "WatchSec01", 2, 0, false);
    EmbeddedChannel onlineChannel = new EmbeddedChannel();
    try {
      Session onlineWatcher = new Session("g12-online-8302", onlineChannel, null);
      onlineWatcher.characterId(8302);
      onlineWatcher.accountId(8302L);
      onlineWatcher.playerSerial(83020);
      onlineWatcher.account("OnlineWatcher");

      int summonReplies = 0;
      for (int i = 0; i < 8; i++) {
        List<Packet> sink = new ArrayList<>();
        P12WaveRouter.dispatch(
            db,
            onlineWatcher,
            new Packet(
                P12CombatStageService.OP_RENEW_NPC_SUMMON,
                wrapNativeEnvelope(P12CombatStageService.OP_RENEW_NPC_SUMMON, new byte[0], 10 + i)),
            sink::add);
        summonReplies += sink.size();
      }
      check(summonReplies == 3
          && dao.loadProgressionLevel(8302, "stage_event_3b4c", 0) == 0,
          "online OP_RENEW_NPC_SUMMON throttled after 3 per window without fake counter row");

      // Unbound online session (blank account) rejected without writing state
      onlineWatcher.account("");
      List<Packet> unboundWatchSink = new ArrayList<>();
      P12WaveRouter.dispatch(
          db,
          onlineWatcher,
          new Packet(P12CombatStageService.OP_WATCH_STAGE, new PacketWriter().u32(888).toByteArray()),
          unboundWatchSink::add);
      check(unboundWatchSink.isEmpty() && "".equals(dao.loadProgressionValue(8302, "watching_room_number", "")),
          "online unbound OP_WATCH_STAGE suppressed without writing state");
      Map<String, Object> unboundSelect =
          dispatchAndDecode(db, onlineWatcher, P12CombatStageService.OP_ROLE_COMBAT_SELECT, stageSel);
      check(asInt(unboundSelect, "Result") == 1, "online unbound OP_ROLE_COMBAT_SELECT rejected");

      // Bound online session with NativeRequestEnvelope unwrapped and accepted
      onlineWatcher.account("OnlineWatcher");
      byte[] wrappedWatch = wrapNativeEnvelope(
          P12CombatStageService.OP_WATCH_STAGE, new PacketWriter().u32(888).toByteArray(), 1);
      Map<String, Object> envWatch =
          dispatchAndDecode(db, onlineWatcher, P12CombatStageService.OP_WATCH_STAGE, wrappedWatch);
      check(asLong(envWatch, "RoomNumber") == 888L && "WatchSec01".equals(envWatch.get("SectorId")),
          "online enveloped OP_WATCH_STAGE accepted");

      Map<String, Object> envSelect = dispatchAndDecode(
          db,
          onlineWatcher,
          P12CombatStageService.OP_ROLE_COMBAT_SELECT,
          wrapNativeEnvelope(P12CombatStageService.OP_ROLE_COMBAT_SELECT, stageSel, 2));
      check(asInt(envSelect, "Result") == 0, "online enveloped OP_ROLE_COMBAT_SELECT accepted");

      List<Packet> badCmdSink = new ArrayList<>();
      P12WaveRouter.dispatch(
          db,
          onlineWatcher,
          new Packet(
              P12CombatStageService.OP_ADD_ACTION_COMMAND,
              wrapNativeEnvelope(
                  P12CombatStageService.OP_ADD_ACTION_COMMAND, RoleListBuilder.wstr("BAD\nCMD"), 3)),
          badCmdSink::add);
      check(badCmdSink.isEmpty(), "online control-char OP_ADD_ACTION_COMMAND reply suppressed");
    } finally {
      onlineChannel.finishAndReleaseAll();
    }
  }

  private static void verifyHuntingSessionTtlWhitelistAndAuthoritativeRewards() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-loop-g12-hunt-");
    Path dbPath = dir.resolve("hunt.db");
    Database huntDb = new Database(dbPath.toString());
    Instant baseTime = Instant.parse("2026-12-28T15:00:00Z");
    StageEventLimitStore.useClock(Clock.fixed(baseTime, ZoneOffset.UTC));
    EmbeddedChannel onlineChannel = new EmbeddedChannel();
    try {
      P12WaveStateDao huntDao = new P12WaveStateDao(huntDb);
      try (Connection conn = huntDb.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS game_character ("
                + "id INTEGER PRIMARY KEY, account_id INTEGER, level INTEGER, "
                + "exp INTEGER NOT NULL DEFAULT 0, gold INTEGER NOT NULL DEFAULT 0)");
        st.execute(
            "INSERT OR REPLACE INTO game_character(id, account_id, level, exp, gold) "
                + "VALUES (801, 9801, 60, 1000, 2000), (802, 9802, 60, 500, 500)");
        st.execute("CREATE TABLE IF NOT EXISTS StageInfo (Id TEXT PRIMARY KEY, StageType TEXT)");
        st.execute(
            "INSERT OR REPLACE INTO StageInfo(Id, StageType) "
                + "VALUES ('Ep04Stage01', 'STAGE'), ('Ep01Village99', 'VILLAGE')");
      }
      StageEventLimitStore.configureStageLimitRule(huntDao, "Event_RewardTrial", 5, 10, true, 25);

      Session onlineHero = new Session("g12-hunt-801", onlineChannel, null);
      onlineHero.characterId(801);
      onlineHero.accountId(9801L);
      onlineHero.playerSerial(8010);
      onlineHero.account("HuntOnline");

      // 1. Whitelist: unconfigured fabricated stageKey and StageInfo VILLAGE rejected; real StageInfo STAGE allowed
      byte[] fakeBody = RoleListBuilder.wstr("Event_Fabricated_999");
      check(Boolean.FALSE.equals(
          dispatchAndDecode(
                  huntDb,
                  onlineHero,
                  P12CombatStageService.OP_START_EVENT_STAGE,
                  wrapNativeEnvelope(P12CombatStageService.OP_START_EVENT_STAGE, fakeBody, 1))
              .get("IsValidationPass")),
          "unconfigured fabricated stageKey rejected");
      check(StageEventLimitStore.listAccountLimits(huntDao, 9801L, baseTime).dailyUsed().isEmpty(),
          "rejected fabricated stageKey consumes no quota");

      byte[] villageBody = RoleListBuilder.wstr("Ep01Village99");
      check(Boolean.FALSE.equals(
          dispatchAndDecode(
                  huntDb,
                  onlineHero,
                  P12CombatStageService.OP_START_EVENT_STAGE,
                  wrapNativeEnvelope(P12CombatStageService.OP_START_EVENT_STAGE, villageBody, 2))
              .get("IsValidationPass")),
          "StageInfo VILLAGE rejected for event stage admission");

      byte[] realStageBody = RoleListBuilder.wstr("Ep04Stage01");
      check(Boolean.TRUE.equals(
          dispatchAndDecode(
                  huntDb,
                  onlineHero,
                  P12CombatStageService.OP_START_EVENT_STAGE,
                  wrapNativeEnvelope(P12CombatStageService.OP_START_EVENT_STAGE, realStageBody, 3))
              .get("IsValidationPass")),
          "real StageInfo STAGE admitted");
      dispatchAndDecode(
          huntDb,
          onlineHero,
          P12CombatStageService.OP_NPC_HUNTING_END,
          wrapNativeEnvelope(
              P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(2).toByteArray(), 4));

      // 2. Online instant 0xEB76(0) right after 0x81A0 and from town both rejected; legitimate clear grants real rewards
      byte[] rewardBody = RoleListBuilder.wstr("Event_RewardTrial");
      check(Boolean.TRUE.equals(
          dispatchAndDecode(
                  huntDb,
                  onlineHero,
                  P12CombatStageService.OP_START_EVENT_STAGE,
                  wrapNativeEnvelope(P12CombatStageService.OP_START_EVENT_STAGE, rewardBody, 5))
              .get("IsValidationPass")),
          "online hero starts Event_RewardTrial");

      onlineHero.currentStage("Event_RewardTrial");
      Map<String, Object> instantClear = dispatchAndDecode(
          huntDb,
          onlineHero,
          P12CombatStageService.OP_NPC_HUNTING_END,
          wrapNativeEnvelope(
              P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(0).toByteArray(), 6));
      check(asInt(instantClear, "EndType") == 1
          && huntDao.loadProgressionLevel(801, "npc_hunting_clears", 0) == 0,
          "online instant 0xEB76(0) at 0ms elapsed rejected");

      StageEventLimitStore.useClock(Clock.fixed(baseTime.plusSeconds(10), ZoneOffset.UTC));
      onlineHero.currentStage("Ep01Village01");
      Map<String, Object> townClear = dispatchAndDecode(
          huntDb,
          onlineHero,
          P12CombatStageService.OP_NPC_HUNTING_END,
          wrapNativeEnvelope(
              P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(0).toByteArray(), 7));
      check(asInt(townClear, "EndType") == 1
          && huntDao.loadProgressionLevel(801, "npc_hunting_clears", 0) == 0,
          "online 0xEB76(0) from town rejected");

      onlineHero.currentStage("Event_RewardTrial");
      Map<String, Object> validClear = dispatchAndDecode(
          huntDb,
          onlineHero,
          P12CombatStageService.OP_NPC_HUNTING_END,
          wrapNativeEnvelope(
              P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(0).toByteArray(), 8));
      check(asInt(validClear, "EndType") == 0
          && huntDao.loadProgressionLevel(801, "npc_hunting_clears", 0) == 1,
          "legitimate online 0xEB76(0) succeeds");

      // minLevel=25 -> tier 3 -> exp=6000, gold=15000
      long expectedExp = 1000L + StageEventLimitStore.BASE_HUNTING_CLEAR_EXP * 3L;
      long expectedGold = 2000L + StageEventLimitStore.BASE_HUNTING_CLEAR_GOLD * 3L;
      check(readCharacterLongColumn(huntDb, 801, "exp") == expectedExp
          && readCharacterLongColumn(huntDb, 801, "gold") == expectedGold,
          "legitimate hunting clear grants real exp and gold");
      check(countHuntingRewardLedgerRows(huntDb, 801) == 1,
          "legitimate hunting clear writes 1 idempotent ledger row");

      Map<String, Object> dupClear = dispatchAndDecode(
          huntDb,
          onlineHero,
          P12CombatStageService.OP_NPC_HUNTING_END,
          wrapNativeEnvelope(
              P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(0).toByteArray(), 9));
      check(asInt(dupClear, "EndType") == 1
          && readCharacterLongColumn(huntDb, 801, "exp") == expectedExp
          && readCharacterLongColumn(huntDb, 801, "gold") == expectedGold
          && countHuntingRewardLedgerRows(huntDb, 801) == 1,
          "duplicate 0xEB76(0) rejected without duplicate reward");

      // 3. Active hunting session TTL auto-expiration unlocks re-entry & blocks stale 0xEB76(0)
      Session ttlHero = makeSession(802, 9802L, 8020, "TtlHero");
      StageEventLimitStore.useClock(Clock.fixed(baseTime, ZoneOffset.UTC));
      check(Boolean.TRUE.equals(
          dispatchAndDecode(huntDb, ttlHero, P12CombatStageService.OP_START_EVENT_STAGE, rewardBody)
              .get("IsValidationPass")),
          "ttlHero starts Event_RewardTrial");
      StageEventLimitStore.useClock(Clock.fixed(baseTime.plusSeconds(600), ZoneOffset.UTC));
      check(Boolean.FALSE.equals(
          dispatchAndDecode(huntDb, ttlHero, P12CombatStageService.OP_START_EVENT_STAGE, rewardBody)
              .get("IsValidationPass")),
          "re-entry still blocked before 30m TTL");

      // Past 30m TTL: 0xEB76(0) expires session to EXPIRED and grants no reward
      StageEventLimitStore.useClock(
          Clock.fixed(baseTime.plusMillis(StageEventLimitStore.HUNTING_SESSION_TTL_MS), ZoneOffset.UTC));
      Map<String, Object> expiredEnd = dispatchAndDecode(
          huntDb, ttlHero, P12CombatStageService.OP_NPC_HUNTING_END, new PacketWriter().u32(0).toByteArray());
      check(asInt(expiredEnd, "EndType") == 1
          && "EXPIRED".equals(readHuntingSessionState(huntDb, 802))
          && countHuntingRewardLedgerRows(huntDb, 802) == 0,
          "TTL-expired session archived as EXPIRED on 0xEB76 without reward");

      // Re-open and test direct 0x81A0 auto-reclaim after 30m TTL
      Instant secondStart = baseTime.plusMillis(StageEventLimitStore.HUNTING_SESSION_TTL_MS + 1_000L);
      StageEventLimitStore.useClock(Clock.fixed(secondStart, ZoneOffset.UTC));
      check(Boolean.TRUE.equals(
          dispatchAndDecode(huntDb, ttlHero, P12CombatStageService.OP_START_EVENT_STAGE, rewardBody)
              .get("IsValidationPass")),
          "ttlHero re-enters after EXPIRED");
      StageEventLimitStore.useClock(
          Clock.fixed(secondStart.plusMillis(StageEventLimitStore.HUNTING_SESSION_TTL_MS), ZoneOffset.UTC));
      check(Boolean.TRUE.equals(
          dispatchAndDecode(huntDb, ttlHero, P12CombatStageService.OP_START_EVENT_STAGE, rewardBody)
              .get("IsValidationPass")),
          "0x81A0 auto-expires stale ACTIVE session past TTL and unlocks re-entry");

      // 4. Switching back to town auto-reclaims orphaned ACTIVE session on next 0x81A0
      ttlHero.currentStage("Ep01Village01");
      check(Boolean.TRUE.equals(
          dispatchAndDecode(huntDb, ttlHero, P12CombatStageService.OP_START_EVENT_STAGE, rewardBody)
              .get("IsValidationPass")),
          "returning to town auto-expires orphaned ACTIVE session on next 0x81A0");
    } finally {
      StageEventLimitStore.resetClock();
      StageLobbyStateStore.forgetSession(801);
      onlineChannel.finishAndReleaseAll();
      P12WaveRouter.shutdownBatchEngine(huntDb);
      huntDb.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static long readCharacterLongColumn(Database db, int characterId, String column)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT " + column + " FROM game_character WHERE id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int countHuntingRewardLedgerRows(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM g12_npc_hunting_reward_ledger WHERE character_id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static String readHuntingSessionState(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT state FROM g12_npc_hunting_session WHERE character_id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static void checkOnlineWatchRejected(
      Database db, Session watcher, byte[] watchBody, String label) {
    List<Packet> sink = new ArrayList<>();
    boolean handled =
        P12WaveRouter.dispatch(
            db, watcher, new Packet(P12CombatStageService.OP_WATCH_STAGE, watchBody), sink::add);
    check(handled && sink.isEmpty(), label);
  }

  private static void verifyRechallengeFatigueResetWatchCleanupAndGuidePopup() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-loop-g12-rechallenge-");
    Path dbPath = dir.resolve("rechallenge.db");
    Database rdb = new Database(dbPath.toString());
    EmbeddedChannel hostChannel = new EmbeddedChannel();
    EmbeddedChannel watchChannel = new EmbeddedChannel();
    try {
      try (Connection conn = rdb.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE game_character ("
                + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, class_id INTEGER, level INTEGER)");
        st.execute(
            "INSERT INTO game_character VALUES "
                + "(801, 9801, 'RechHost', 7, 70), "
                + "(802, 9802, 'RechWatcher', 3, 65)");
        st.execute(
            "CREATE TABLE fatigue_rule ("
                + "id INTEGER PRIMARY KEY CHECK(id=1), base_max INTEGER NOT NULL, source TEXT NOT NULL)");
        st.execute("INSERT INTO fatigue_rule VALUES (1, 10, 'TEST')");
        st.execute(
            "CREATE TABLE character_fatigue ("
                + "character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, "
                + "base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
        st.execute(
            "CREATE TABLE gameplay_setting (key TEXT PRIMARY KEY, value TEXT NOT NULL)");
        st.execute(
            "INSERT INTO gameplay_setting VALUES ('stage.fatigue_cost.Ep05Stage01', '4')");
      }
      P12WaveStateDao rdao = new P12WaveStateDao(rdb);
      Session host = new Session("g12-rech-host", hostChannel, null);
      host.characterId(801);
      host.accountId(9801L);
      host.playerSerial(8010);
      host.account("RechHost");
      host.currentStage("Ep05Stage01");
      host.combatSector("Sector01");
      host.dungeonDifficulty(3);

      Session watcher = new Session("g12-rech-watch", watchChannel, null);
      watcher.characterId(802);
      watcher.accountId(9802L);
      watcher.playerSerial(8020);
      watcher.account("RechWatcher");

      // 1. Register watchable room via 8-arg overload -> resolves host class_id=7
      long roomNo = StageG12LifecycleBridge.resolveWatchableRoomNumber(host, 801);
      byte[] watchBody = new PacketWriter().u32((int) roomNo).toByteArray();
      Instant t0 = Instant.parse("2026-12-29T08:00:00Z");
      StageLobbyStateStore.useClock(Clock.fixed(t0, ZoneOffset.UTC));
      StageLobbyStateStore.observeSession(host);
      StageLobbyStateStore.registerWatchableRoom(
          rdao, roomNo, 801, 0x55AA, "Sector01", 3, 0, false);

      Map<String, Object> watchInit =
          dispatchAndDecode(rdb, watcher, P12CombatStageService.OP_WATCH_STAGE, watchBody);
      check(asLong(watchInit, "RoomNumber") == roomNo
          && List.of(7).equals(asIntList(watchInit, "Classes")),
          "8-arg registerWatchableRoom populates host class_id=7 in 0xB88A Classes");
      check(StageLobbyStateStore.spectatorsForRoom(roomNo).contains(802)
          && StageLobbyStateStore.spectatorSessionsForRoom(roomNo).contains(watcher),
          "0xB88A registers spectator character and session in room index");

      // 2. 0x2A96 CANCEL (state=0) must NOT close active watchable room
      Map<String, Object> cancelRestart = dispatchAndDecode(
          rdb, host, P12CombatStageService.OP_STAGE_RESTART_READY, new PacketWriter().u32(0).toByteArray());
      check(asInt(cancelRestart, "Result") == 0 && asInt(cancelRestart, "ReadyState") == 0,
          "0x2A96 CANCEL returns Result=0 ReadyState=0");
      Map<String, Object> watchAfterCancel =
          dispatchAndDecode(rdb, watcher, P12CombatStageService.OP_WATCH_STAGE, watchBody);
      check(asLong(watchAfterCancel, "RoomNumber") == roomNo,
          "0x2A96 CANCEL preserves active watchable room");

      // 3. 0x2A96 READY (state=1) closes active watchable room
      Map<String, Object> readyRestart = dispatchAndDecode(
          rdb, host, P12CombatStageService.OP_STAGE_RESTART_READY, new PacketWriter().u32(1).toByteArray());
      check(asInt(readyRestart, "Result") == 0 && asInt(readyRestart, "ReadyState") == 1,
          "0x2A96 READY returns Result=0 ReadyState=1");
      checkOnlineWatchRejected(rdb, watcher, watchBody, "0x2A96 READY closes watchable room");
      check(StageLobbyStateStore.spectatorsForRoom(roomNo).isEmpty(),
          "0x2A96 READY clears spectators");

      // 4. Rechallenge (0xBDD4): insufficient fatigue rejected without resetting room or closing watch room
      StageLobbyStateStore.registerWatchableRoom(
          rdao, roomNo, 801, 0x55AA, "Sector01", 3, 0, false);
      String today = org.jfzr.feature.DailyGrants.businessDay().toString();
      try (Connection conn = rdb.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT OR REPLACE INTO character_fatigue(character_id, business_day, base_spent, membership_spent) "
                + "VALUES (801, '" + today + "', 8, 0)");
      }
      host.combatMonsterHp(9001, 1234.0);
      host.waveAckCount(1, 3);
      host.clearedSectors().add("Sector01");
      host.stageRoom().combat().statusEffect("temp_buff", Map.of("Atk", 500.0), Long.MAX_VALUE);
      check(host.stageRoom().combat().verifySkillCooldown(8010, 777, 1000L, 5000L),
          "seed skill cooldown at t=1000ms");
      check(!host.stageRoom().combat().verifySkillCooldown(8010, 777, 2000L, 5000L),
          "skill cooldown active before rechallenge");
      var oldRoom = host.stageRoom();

      Map<String, Object> lowFatigueRech =
          dispatchAndDecode(rdb, host, P12CombatStageService.OP_REQUEST_RECHALLENGE, new byte[0]);
      check(asInt(lowFatigueRech, "Result") == 1
          && rdao.loadProgressionLevel(801, "stage_rechallenges", 0) == 0
          && host.stageRoom() == oldRoom
          && host.combatMonsterHp(9001) == 1234.0
          && !host.stageRoom().combat().verifySkillCooldown(8010, 777, 2500L, 5000L),
          "0xBDD4 rejects when fatigue < stage cost without resetting combat state");
      Map<String, Object> watchStillOpen =
          dispatchAndDecode(rdb, watcher, P12CombatStageService.OP_WATCH_STAGE, watchBody);
      check(asLong(watchStillOpen, "RoomNumber") == roomNo,
          "rejected 0xBDD4 keeps watchable room open");

      // 5. Rechallenge (0xBDD4): sufficient fatigue deducts cost, resets room/CD/buff/ready, closes watch room
      try (Connection conn = rdb.open(); Statement st = conn.createStatement()) {
        st.execute(
            "UPDATE character_fatigue SET base_spent = 2 WHERE character_id = 801");
      }
      Map<String, Object> okRech =
          dispatchAndDecode(rdb, host, P12CombatStageService.OP_REQUEST_RECHALLENGE, new byte[0]);
      check(asInt(okRech, "Result") == 0
          && rdao.loadProgressionLevel(801, "stage_rechallenges", 0) == 1
          && rdao.loadProgressionLevel(801, "stage_restart_ready", 1) == 0,
          "0xBDD4 succeeds with sufficient fatigue and resets stage_restart_ready");
      try (Connection conn = rdb.open();
          PreparedStatement ps = conn.prepareStatement(
              "SELECT base_spent FROM character_fatigue WHERE character_id = 801");
          ResultSet rs = ps.executeQuery()) {
        check(rs.next() && rs.getInt(1) == 6, "0xBDD4 deducts 4 fatigue (2 -> 6)");
      }
      check(host.stageRoom() != oldRoom
          && host.combatMonsterHp(9001) < 0.0
          && host.waveAckCount(1) == 0
          && host.clearedSectors().isEmpty()
          && host.stageRoom().combat().verifySkillCooldown(8010, 777, 2500L, 5000L),
          "0xBDD4 resets StageRoom, monster HP, wave acks, cleared sectors, buffs and skill cooldowns");
      checkOnlineWatchRejected(rdb, watcher, watchBody, "successful 0xBDD4 closes old watchable room");

      // 6. Zombie room cleanup: TTL expiration (>30 min), host returned to town, and host offline
      StageLobbyStateStore.registerWatchableRoom(
          rdao, roomNo, 801, 0x55AA, "Sector01", 3, 0, false);
      StageLobbyStateStore.useClock(
          Clock.fixed(t0.plusMillis(StageLobbyStateStore.WATCHABLE_ROOM_TTL_MS + 1000L), ZoneOffset.UTC));
      checkOnlineWatchRejected(
          rdb, watcher, watchBody, "expired watchable room (>30m TTL) is auto-purged on 0xB88A");
      try (Connection conn = rdb.open();
          PreparedStatement ps = conn.prepareStatement(
              "SELECT state FROM g12_watchable_stage_room WHERE room_number = ?")) {
        ps.setLong(1, roomNo);
        try (ResultSet rs = ps.executeQuery()) {
          check(rs.next() && "CLOSED".equals(rs.getString(1)),
              "expired zombie room transitioned to CLOSED in DB");
        }
      }

      // Host returns to town -> zombie room closed automatically on 0xB88A
      StageLobbyStateStore.registerWatchableRoom(
          rdao, roomNo, 801, 0x55AA, "Sector01", 3, 0, false);
      host.currentStage("Ep01Village01");
      checkOnlineWatchRejected(
          rdb, watcher, watchBody, "zombie room auto-closed when host returned to town");

      // Host disconnects -> zombie room closed automatically on 0xB88A
      host.currentStage("Ep05Stage01");
      StageLobbyStateStore.registerWatchableRoom(
          rdao, roomNo, 801, 0x55AA, "Sector01", 3, 0, false);
      hostChannel.close().syncUninterruptibly();
      checkOnlineWatchRejected(
          rdb, watcher, watchBody, "zombie room auto-closed when host channel disconnected");

      // 7. 0x23BE TeleportGuidePopup: rejects combat dungeon/offline/ready-lock, idempotent in town
      watcher.currentStage("Ep05Stage01");
      Map<String, Object> popupInDungeon =
          dispatchAndDecode(rdb, watcher, P12CombatStageService.OP_TELEPORT_GUIDE_POPUP, new byte[0]);
      check(asInt(popupInDungeon, "Result") == 1
          && rdao.loadProgressionLevel(802, "teleport_guide_popups", 0) == 0,
          "0x23BE rejected in active combat dungeon");
      Map<String, Object> popupDisconnected =
          dispatchAndDecode(rdb, host, P12CombatStageService.OP_TELEPORT_GUIDE_POPUP, new byte[0]);
      check(asInt(popupDisconnected, "Result") == 1,
          "0x23BE rejected on disconnected online session");

      watcher.currentStage("Ep01Village01");
      Map<String, Object> popupTown1 =
          dispatchAndDecode(rdb, watcher, P12CombatStageService.OP_TELEPORT_GUIDE_POPUP, new byte[0]);
      Map<String, Object> popupTown2 =
          dispatchAndDecode(rdb, watcher, P12CombatStageService.OP_TELEPORT_GUIDE_POPUP, new byte[0]);
      check(asInt(popupTown1, "Result") == 0 && asInt(popupTown2, "Result") == 0
          && rdao.loadProgressionLevel(802, "teleport_guide_popups", 0) == 1
          && "Ep01Village01".equals(rdao.loadProgressionValue(802, "teleport_guide_popups", "")),
          "0x23BE records validated town context idempotently without fake counter increment");
    } finally {
      StageLobbyStateStore.resetClock();
      StageLobbyStateStore.forgetSession(801);
      StageLobbyStateStore.forgetSession(802);
      hostChannel.finishAndReleaseAll();
      watchChannel.finishAndReleaseAll();
      P12WaveRouter.shutdownBatchEngine(rdb);
      rdb.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static List<Packet> drainChannelPackets(EmbeddedChannel channel) {
    List<Packet> out = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      byte[] raw;
      if (msg instanceof ByteBuf buf) {
        try {
          raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
        } finally {
          buf.release();
        }
      } else if (msg instanceof byte[] bytes) {
        raw = bytes;
      } else {
        continue;
      }
      if (raw.length < FrameCodec.HEADER_LEN) {
        continue;
      }
      ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
      int len = bb.getShort(0) & 0xFFFF;
      int op = bb.getShort(4) & 0xFFFF;
      int bodyLen = Math.max(0, Math.min(len, raw.length) - FrameCodec.HEADER_LEN);
      byte[] body = new byte[bodyLen];
      System.arraycopy(raw, FrameCodec.HEADER_LEN, body, 0, bodyLen);
      out.add(new Packet(op, body));
    }
    return out;
  }

  private static String readWatchRoomState(Database db, long roomNumber) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT state FROM g12_watchable_stage_room WHERE room_number = ?")) {
      ps.setLong(1, roomNumber);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static void bindBossClearAuthority(Session session, String stageId, String runId, int bossSerial)
      throws Exception {
    session.currentStage(stageId);
    session.dungeonRunId(runId);
    session.dungeonRunStartedAtMillis(System.currentTimeMillis() - 15_000L);
    var combat = session.stageRoom().combat();
    combat.resetSectorClear();
    session.combatSector("SectorBoss");
    session.combatBossSector(true);
    Path xmlRoot = Files.createTempDirectory("jfzr-watch-clear-xml-");
    try {
      Path dbDir = xmlRoot.resolve("Common/Database");
      Path stageDir = dbDir.resolve("Stage");
      Files.createDirectories(stageDir);
      Files.writeString(
          stageDir.resolve(stageId + ".xml"),
          "<allm><Stage><item type=\"Apple::Sdb::StageInfo\">"
              + "<Id value=\"" + stageId + "\"/><StageType value=\"Normal\"/>"
              + "<StartingSectorId value=\"SectorBoss\"/><StartingPosition value=\"(0,0)\"/>"
              + "<Level value=\"1\"/><Sectors><item type=\"Apple::Sdb::Sector\">"
              + "<Id value=\"SectorBoss\"/><SectorPath value=\"/Test/SB\"/>"
              + "<SectorCenterPosition value=\"(0,0,0)\"/><IsBossSector value=\"true\"/>"
              + "</item></Sectors></item></Stage></allm>");
      Files.writeString(
          dbDir.resolve("StageList.xml"),
          "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/"
              + stageId + ".xml\"/></StageList></allm>");
      UniversalStageCatalog catalog = UniversalStageCatalog.load(xmlRoot);
      session.stageRoom().waves().bind(session, catalog, System.nanoTime());
    } finally {
      try (var walk = Files.walk(xmlRoot)) {
        walk.sorted(Comparator.reverseOrder()).forEach(path -> {
          try {
            Files.deleteIfExists(path);
          } catch (Exception ignored) {
          }
        });
      }
    }
    synchronized (combat) {
      combat.setBossSerial(bossSerial);
      check(combat.onMonsterDeath(session, bossSerial) && combat.settlementDone(),
          "boss death publishes settlementDone for watch clear test");
    }
  }

  private static void verifyWatchLifecycleAdmissionAndLoadEnd() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-loop-g12-watch-lifecycle-");
    Path dbPath = dir.resolve("watch_lifecycle.db");
    Path resDir = Files.isDirectory(Path.of("resource-minimal"))
        ? Path.of("resource-minimal").toAbsolutePath()
        : Path.of("../resource-minimal").toAbsolutePath();
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    EmbeddedChannel hostChannel = new EmbeddedChannel();
    EmbeddedChannel watcherChannel = new EmbeddedChannel();
    EmbeddedChannel combatWatcherChannel = new EmbeddedChannel();
    EmbeddedChannel watcher2Channel = new EmbeddedChannel();
    int hostCharId = 0;
    int watcherCharId = 0;
    int combatWatcherCharId = 0;
    int watcher2CharId = 0;
    try {
      System.setProperty("jfzr.db.path", dbPath.toString());
      System.setProperty("jfzr.resource.root", resDir.toString());
      ServerConfig config = ServerConfig.load();
      try (Database wdb = new Database(
          dbPath.toString(), new org.jfzr.balance.SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        wdb.applySchema();
        try (Connection conn = wdb.open(); Statement st = conn.createStatement()) {
          st.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, ClearExp INTEGER, ClearGold INTEGER)");
          st.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER)");
          st.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT)");
          st.execute("CREATE TABLE IF NOT EXISTS character_stage_clear(character_id INTEGER, run_id TEXT, stage_id TEXT, difficulty TEXT, next_difficulty TEXT, PRIMARY KEY(character_id, run_id))");
          st.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER UNIQUE, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
          st.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL', 1), ('MASTER', 3)");
          st.execute("INSERT OR IGNORE INTO StageInfo VALUES(1, 'Ep05Stage01', 'STAGE', 0, 25)");
        }
        Constructor<GameContext> ctor =
            GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
        ctor.setAccessible(true);
        try (GameContext context = ctor.newInstance(config, wdb)) {
          GameHandler handler = new GameHandler(context);
          long hostAcct = context.accounts().findOrCreate("watch_host_acct", "").id();
          long watcherAcct = context.accounts().findOrCreate("watch_spectator_acct", "").id();
          long combatAcct = context.accounts().findOrCreate("watch_combat_acct", "").id();
          long watcher2Acct = context.accounts().findOrCreate("watch_spectator2_acct", "").id();
          var hostRole = context.characters().create(hostAcct, 0, "WatchHost", 1);
          var watcherRole = context.characters().create(watcherAcct, 0, "WatchTown", 2);
          var combatRole = context.characters().create(combatAcct, 0, "WatchCombat", 3);
          var watcher2Role = context.characters().create(watcher2Acct, 0, "WatchTownTwo", 4);
          hostCharId = Math.toIntExact(hostRole.id());
          watcherCharId = Math.toIntExact(watcherRole.id());
          combatWatcherCharId = Math.toIntExact(combatRole.id());
          watcher2CharId = Math.toIntExact(watcher2Role.id());

          Session host = new Session("watch-host", hostChannel, Stage.GAME);
          host.account("watch_host_acct");
          host.accountId(hostAcct);
          context.sessions().claimAccountOwnership(host);
          host.selectCharacter(hostRole);
          host.playerSerial(9101);
          host.villageEntry(false);
          host.currentStage("Ep05Stage01");
          host.combatSector("Sector01");
          host.dungeonDifficulty(3);
          host.scenePosition(new float[] {12.5F, 3.0F, -4.25F});
          host.sceneDirection(new float[] {0.0F, 1.0F, 0.0F});

          Session watcher = new Session("watch-town", watcherChannel, Stage.GAME);
          watcher.account("watch_spectator_acct");
          watcher.accountId(watcherAcct);
          context.sessions().claimAccountOwnership(watcher);
          watcher.selectCharacter(watcherRole);
          watcher.playerSerial(9102);
          watcher.villageEntry(true);
          watcher.currentStage("Ep01Village01");

          Session combatWatcher = new Session("watch-combat", combatWatcherChannel, Stage.GAME);
          combatWatcher.account("watch_combat_acct");
          combatWatcher.accountId(combatAcct);
          context.sessions().claimAccountOwnership(combatWatcher);
          combatWatcher.selectCharacter(combatRole);
          combatWatcher.playerSerial(9103);
          combatWatcher.villageEntry(false);
          combatWatcher.currentStage("Ep05Stage01");

          Session watcher2 = new Session("watch-town-2", watcher2Channel, Stage.GAME);
          watcher2.account("watch_spectator2_acct");
          watcher2.accountId(watcher2Acct);
          context.sessions().claimAccountOwnership(watcher2);
          watcher2.selectCharacter(watcher2Role);
          watcher2.playerSerial(9104);
          watcher2.villageEntry(true);
          watcher2.currentStage("Ep01Village01");

          // 1. OP_RENEW_SECTOR auto-tracks host and opens watchable room; online watch receives 65164 + 27408
          long hostRoom = StageG12LifecycleBridge.resolveWatchableRoomNumber(host, hostCharId);
          byte[] watchHostBody = new PacketWriter().u32((int) hostRoom).toByteArray();
          check(P12CombatReports.handle(wdb, host, new Packet(P12CombatReports.OP_RENEW_SECTOR, new byte[0]), null, null),
              "OP_RENEW_SECTOR opens watchable room and tracks host");
          check(StageLobbyStateStore.isHostSessionTracked(hostCharId),
              "onSectorRenewed tracks host session in TRACKED_HOST_SESSIONS");
          check(P12WaveRouter.tryHandle(context, watcher, new Packet(P12CombatStageService.OP_WATCH_STAGE, watchHostBody)),
              "online WatchStage tryHandle returns true");
          List<Packet> watchFrames = drainChannelPackets(watcherChannel);
          check(watchFrames.size() == 2
              && watchFrames.get(0).opcode() == 65164
              && watchFrames.get(1).opcode() == StageLobbyStateStore.S2C_WATCH_LOAD_END,
              "online WatchStage pushes WatchStage(65164) followed by WatchLoadEnd(27408)");
          check(watchFrames.get(1).body().length == 24, "WatchLoadEnd body is 24 bytes (two vec3f)");
          Map<String, Object> loadEndDecoded =
              P12BinaryWireCodec.decodeS2c(StageLobbyStateStore.S2C_WATCH_LOAD_END, watchFrames.get(1).body());
          check(List.of(12.5F, 3.0F, -4.25F).equals(loadEndDecoded.get("StartPosition"))
              && List.of(0.0F, 1.0F, 0.0F).equals(loadEndDecoded.get("StartDirection")),
              "WatchLoadEnd carries host StartPosition and StartDirection vec3f");

          // Sector transition broadcasts ChangeSectorLoadEnd (31622) to active spectator
          host.combatSector("Sector02");
          host.scenePosition(new float[] {25.0F, 0.0F, 8.0F});
          check(P12CombatReports.handle(wdb, host, new Packet(P12CombatReports.OP_RENEW_SECTOR, new byte[0]), null, null),
              "second OP_RENEW_SECTOR updates watchable room");
          List<Packet> sectorPush = drainChannelPackets(watcherChannel);
          check(sectorPush.size() == 1
              && sectorPush.get(0).opcode() == StageLobbyStateStore.S2C_CHANGE_SECTOR_LOAD_END,
              "sector renewal broadcasts ChangeSectorLoadEnd(31622) to spectator");

          // 2. Strict admission: untracked DB leftover room auto-closed; combat dungeon initiator rejected
          P12WaveStateDao wdao = new P12WaveStateDao(wdb);
          StageLobbyStateStore.registerWatchableRoom(
              wdao, 99991L, 99991, 0x7777, "GhostSector", 2, 0, false, List.of(1));
          byte[] ghostWatchBody = new PacketWriter().u32(99991).toByteArray();
          check(P12WaveRouter.tryHandle(context, watcher, new Packet(P12CombatStageService.OP_WATCH_STAGE, ghostWatchBody)),
              "ghost room watch handled with rejection");
          check(drainChannelPackets(watcherChannel).isEmpty(),
              "online watcher receives no reply for untracked leftover host room");
          check("CLOSED".equals(readWatchRoomState(wdb, 99991L)),
              "untracked leftover host room auto-closed in DB on online watch");

          check(P12WaveRouter.tryHandle(context, combatWatcher, new Packet(P12CombatStageService.OP_WATCH_STAGE, watchHostBody)),
              "combat dungeon watcher request handled with rejection");
          check(drainChannelPackets(combatWatcherChannel).isEmpty(),
              "combat dungeon character rejected from watching");
          check(!StageLobbyStateStore.spectatorsForRoom(hostRoom).contains(combatWatcherCharId),
              "rejected combat dungeon character not written to ROOM_SPECTATORS");

          // 3. Normal stage clear (0x3BBF -> StageClearRewards) immediately closes watchable room
          bindBossClearAuthority(host, "Ep05Stage01", "watch-clear-run-1", 7001);
          byte[] clearBody = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
              .putFloat(15.0F).putInt(1).array();
          handler.onPacket(host, new Packet(0x3BBF, clearBody));
          drainChannelPackets(hostChannel);
          check("CLOSED".equals(readWatchRoomState(wdb, hostRoom)),
              "normal StageClear(0x3BBF) immediately closes watchable room");
          check(StageLobbyStateStore.spectatorsForRoom(hostRoom).isEmpty()
              && StageLobbyStateStore.spectatorSessionsForRoom(hostRoom).isEmpty(),
              "normal StageClear clears room spectators");
          List<Packet> clearClosePush = drainChannelPackets(watcherChannel);
          check(clearClosePush.size() == 1
              && clearClosePush.get(0).opcode() == StageLobbyStateStore.S2C_STAGE_MOVE_FINISHED,
              "normal StageClear broadcasts StageMoveFinished(19661) to active spectators");
          check(P12WaveRouter.tryHandle(context, watcher, new Packet(P12CombatStageService.OP_WATCH_STAGE, watchHostBody)),
              "watch after normal clear handled with rejection");
          check(drainChannelPackets(watcherChannel).isEmpty(),
              "subsequent 0xB88A after normal StageClear is rejected");

          // 4. Disconnect cleanup via GameHandler.onDisconnect -> cleanupOnlineModesOnDisconnect
          host.combatSector("Sector01");
          check(P12CombatReports.handle(wdb, host, new Packet(P12CombatReports.OP_RENEW_SECTOR, new byte[0]), null, null),
              "re-open watchable room before disconnect test");
          check(P12WaveRouter.tryHandle(context, watcher, new Packet(P12CombatStageService.OP_WATCH_STAGE, watchHostBody)),
              "watcher re-joins room");
          drainChannelPackets(watcherChannel);
          check(P12WaveRouter.tryHandle(context, watcher2, new Packet(P12CombatStageService.OP_WATCH_STAGE, watchHostBody)),
              "watcher2 joins room");
          drainChannelPackets(watcher2Channel);
          check(StageLobbyStateStore.spectatorsForRoom(hostRoom).contains(watcherCharId)
              && StageLobbyStateStore.spectatorsForRoom(hostRoom).contains(watcher2CharId),
              "both spectators tracked before disconnect");

          handler.onDisconnect(watcher);
          check(!StageLobbyStateStore.spectatorsForRoom(hostRoom).contains(watcherCharId)
              && !StageLobbyStateStore.isHostSessionTracked(watcherCharId)
              && StageLobbyStateStore.spectatorsForRoom(hostRoom).contains(watcher2CharId),
              "spectator disconnect removes only disconnected spectator from static maps");

          handler.onDisconnect(host);
          check("CLOSED".equals(readWatchRoomState(wdb, hostRoom)),
              "host disconnect transitions g12_watchable_stage_room to CLOSED");
          check(StageLobbyStateStore.spectatorsForRoom(hostRoom).isEmpty()
              && StageLobbyStateStore.spectatorSessionsForRoom(hostRoom).isEmpty()
              && !StageLobbyStateStore.isHostSessionTracked(hostCharId),
              "host disconnect clears ROOM_SPECTATORS, SPECTATOR_SESSIONS, and TRACKED_HOST_SESSIONS");
          List<Packet> disconnectClosePush = drainChannelPackets(watcher2Channel);
          check(disconnectClosePush.size() == 1
              && disconnectClosePush.get(0).opcode() == StageLobbyStateStore.S2C_STAGE_MOVE_FINISHED,
              "host disconnect notifies remaining spectators via StageMoveFinished(19661)");
        } finally {
          P12WaveRouter.shutdownBatchEngine(wdb);
        }
      }
    } finally {
      StageLobbyStateStore.forgetSession(hostCharId);
      StageLobbyStateStore.forgetSession(watcherCharId);
      StageLobbyStateStore.forgetSession(combatWatcherCharId);
      StageLobbyStateStore.forgetSession(watcher2CharId);
      hostChannel.finishAndReleaseAll();
      watcherChannel.finishAndReleaseAll();
      combatWatcherChannel.finishAndReleaseAll();
      watcher2Channel.finishAndReleaseAll();
      if (prevDb == null) {
        System.clearProperty("jfzr.db.path");
      } else {
        System.setProperty("jfzr.db.path", prevDb);
      }
      if (prevRes == null) {
        System.clearProperty("jfzr.resource.root");
      } else {
        System.setProperty("jfzr.resource.root", prevRes);
      }
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void verifyHuntingClearAuthorityProgressionSyncAndConditionalRoomClose()
      throws Exception {
    Path dir = Files.createTempDirectory("jfzr-loop-g12-hunt-verify-");
    Path dbPath = dir.resolve("hunt-verify.db");
    Database db = new Database(dbPath.toString());
    Instant baseTime = Instant.parse("2026-12-28T16:00:00Z");
    StageEventLimitStore.useClock(Clock.fixed(baseTime, ZoneOffset.UTC));
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE game_character("
                + "id INTEGER PRIMARY KEY, account_id INTEGER, class_id INTEGER, "
                + "level INTEGER NOT NULL, exp INTEGER NOT NULL DEFAULT 0, "
                + "gold INTEGER NOT NULL DEFAULT 0, updated_at TEXT)");
        st.execute(
            "CREATE TABLE character_progression("
                + "character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL DEFAULT 0, "
                + "updated_at TEXT)");
        st.execute(
            "CREATE TABLE character_exp_event("
                + "character_id INTEGER NOT NULL, event_key TEXT NOT NULL, amount INTEGER NOT NULL, "
                + "source TEXT NOT NULL, old_level INTEGER NOT NULL, new_level INTEGER NOT NULL, "
                + "old_exp INTEGER NOT NULL, new_exp INTEGER NOT NULL, old_sp INTEGER NOT NULL, "
                + "new_sp INTEGER NOT NULL, base_amount INTEGER, multiplier INTEGER NOT NULL DEFAULT 1, "
                + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, "
                + "PRIMARY KEY(character_id, event_key))");
        st.execute("CREATE TABLE gameplay_setting(key TEXT PRIMARY KEY, value TEXT NOT NULL)");
        st.execute(
            "CREATE TABLE character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)");
        st.execute("CREATE TABLE skill_level_growth_rule(skill_id TEXT, enabled INTEGER)");
        st.execute(
            "CREATE TABLE Skill(Id TEXT, OwnerClassType INT, UsableClassTypeList TEXT, SkillType TEXT, "
                + "SkillDetailInfo_MinLevelToLearn INT, SkillDetailInfo_LearnInterval INT, "
                + "SkillDetailInfo_MaxLevel INT, SkillDetailInfo_AutoLearnSkillLevel INT, "
                + "SkillDetailInfo_LimitedLevel INT, SkillDetailInfo_SpToLearn INT)");
        st.execute("CREATE TABLE ClassInfo(Id TEXT, ClassType INT)");
        st.execute("CREATE TABLE SkillPointInfo(row_id INT, Id TEXT)");
        st.execute(
            "CREATE TABLE SkillPointPerLevelInfo("
                + "row_id INT, LevelRange TEXT, GainSkillPoint INT, _parent_table TEXT, _parent_row_id TEXT)");
        st.execute("CREATE TABLE StageInfo(Id TEXT PRIMARY KEY, StageType TEXT)");
        st.execute(
            "INSERT INTO gameplay_setting VALUES"
                + "('progression.max_level', '70'), ('progression.experience_multiplier', '1')");
        for (int lv = 1; lv <= 70; lv++) {
          st.execute("INSERT INTO character_exp_curve VALUES(" + lv + ", 2500)");
        }
        st.execute("INSERT INTO ClassInfo VALUES('HuntFixtureClass', 1)");
        st.execute("INSERT INTO SkillPointInfo VALUES(1, 'HuntFixtureClass')");
        st.execute("INSERT INTO SkillPointPerLevelInfo VALUES(1, '(2, 70)', 3, 'SkillPointInfo', '1')");
        st.execute("INSERT INTO StageInfo VALUES('Ep04Stage01', 'STAGE')");
        st.execute("INSERT INTO game_character VALUES(901, 9901, 1, 25, 500, 1000, NULL)");
        st.execute("INSERT INTO character_progression VALUES(901, 10, NULL)");
      }
      StageEventLimitStore.configureStageLimitRule(dao, "Event_RewardTrial", 10, 20, true, 25);

      Session hero = new Session("g12-hunt-verify-901", channel, null);
      hero.characterId(901);
      hero.accountId(9901L);
      hero.playerSerial(9010);
      hero.account("HuntVerifyOnline");
      long hostRoom = StageG12LifecycleBridge.resolveWatchableRoomNumber(hero, 901);

      byte[] rewardBody = RoleListBuilder.wstr("Event_RewardTrial");
      byte[] clearBody = new PacketWriter().u32(0).toByteArray();
      byte[] abortBody = new PacketWriter().u32(2).toByteArray();
      int seq = 1;

      // 0. Empty / 2-byte truncated 0xEB76 packets return EndType=1 and keep active session + watchable room OPEN
      check(Boolean.TRUE.equals(
          dispatchAndDecode(
                  db,
                  hero,
                  P12CombatStageService.OP_START_EVENT_STAGE,
                  wrapNativeEnvelope(P12CombatStageService.OP_START_EVENT_STAGE, rewardBody, seq++))
              .get("IsValidationPass")),
          "hero registers Event_RewardTrial for truncated packet & room-guard test");
      StageLobbyStateStore.registerWatchableRoom(
          dao, hostRoom, 901, 0x1111, "Sector01", 1, 0, false, List.of(1));
      hero.currentStage("Event_RewardTrial");
      StageEventLimitStore.useClock(Clock.fixed(baseTime.plusSeconds(10), ZoneOffset.UTC));

      Map<String, Object> emptyEnd = dispatchAndDecode(
          db,
          hero,
          P12CombatStageService.OP_NPC_HUNTING_END,
          wrapNativeEnvelope(P12CombatStageService.OP_NPC_HUNTING_END, new byte[0], seq++));
      check(asInt(emptyEnd, "EndType") == 1
          && "ACTIVE".equals(readHuntingSessionState(db, 901))
          && "ACTIVE".equals(readWatchRoomState(db, hostRoom))
          && countHuntingRewardLedgerRows(db, 901) == 0,
          "empty 0xEB76 returns EndType=1 and preserves ACTIVE hunting session and ACTIVE watchable room");

      Map<String, Object> shortEnd = dispatchAndDecode(
          db,
          hero,
          P12CombatStageService.OP_NPC_HUNTING_END,
          wrapNativeEnvelope(P12CombatStageService.OP_NPC_HUNTING_END, new byte[] {0, 0}, seq++));
      check(asInt(shortEnd, "EndType") == 1
          && "ACTIVE".equals(readHuntingSessionState(db, 901))
          && "ACTIVE".equals(readWatchRoomState(db, hostRoom))
          && countHuntingRewardLedgerRows(db, 901) == 0,
          "2-byte truncated 0xEB76 returns EndType=1 and preserves ACTIVE hunting session and ACTIVE watchable room");

      // 1. Cross-stage exploit interception: switch to Ep04Stage01 -> rejected, watchable room stays ACTIVE
      hero.currentStage("Ep04Stage01");
      Map<String, Object> crossStageEnd = dispatchAndDecode(
          db,
          hero,
          P12CombatStageService.OP_NPC_HUNTING_END,
          wrapNativeEnvelope(P12CombatStageService.OP_NPC_HUNTING_END, clearBody, seq++));
      check(asInt(crossStageEnd, "EndType") == 1
          && readCharacterLongColumn(db, 901, "exp") == 500L
          && readCharacterLongColumn(db, 901, "gold") == 1000L
          && countHuntingRewardLedgerRows(db, 901) == 0
          && "FAILED".equals(readHuntingSessionState(db, 901))
          && "ACTIVE".equals(readWatchRoomState(db, hostRoom)),
          "cross-stage 0xEB76(0) rejected without rewards and does not close host watchable room");

      // Switching back to Event_RewardTrial after cross-stage cheat must still be rejected without closing room
      hero.currentStage("Event_RewardTrial");
      Map<String, Object> retryAfterCrossCheat = dispatchAndDecode(
          db,
          hero,
          P12CombatStageService.OP_NPC_HUNTING_END,
          wrapNativeEnvelope(P12CombatStageService.OP_NPC_HUNTING_END, clearBody, seq++));
      check(asInt(retryAfterCrossCheat, "EndType") == 1
          && countHuntingRewardLedgerRows(db, 901) == 0
          && "ACTIVE".equals(readWatchRoomState(db, hostRoom)),
          "retry after cross-stage cheat rejected and keeps watchable room ACTIVE");

      // 2. Un-cleared monster interception & soft-reject cap (watchable room stays ACTIVE on all rejects)
      Instant run2Start = baseTime.plusSeconds(20);
      StageEventLimitStore.useClock(Clock.fixed(run2Start, ZoneOffset.UTC));
      check(Boolean.TRUE.equals(
          dispatchAndDecode(
                  db,
                  hero,
                  P12CombatStageService.OP_START_EVENT_STAGE,
                  wrapNativeEnvelope(P12CombatStageService.OP_START_EVENT_STAGE, rewardBody, seq++))
              .get("IsValidationPass")),
          "hero re-registers Event_RewardTrial for un-cleared monster test");
      hero.currentStage("Event_RewardTrial");
      hero.dungeonRunId("run-hunt-uncleared-901");
      hero.combatSector("Sector01");
      hero.combatBossSector(true);
      hero.stageRoom().combat().resetSectorClear();
      hero.stageRoom().combat().noteFrame(
          hero, 0, 0x1DD9, new PacketWriter().u32(0).u32(9010).toByteArray());
      WaveSpawner.WaveNpc aliveMob =
          new WaveSpawner.WaveNpc(
              "GoblinFrontier_Soldier", 1, 0, 0, 0, 1, 1, "", 1, 1, 1, 10_000L);
      hero.stageRoom().combat().noteFrame(
          hero, 1, 0x6D54, WaveSpawner.buildCreateNpc(aliveMob, 5501, 9010));
      hero.stageRoom().combat().setBossSerial(5501);
      check((hero.stageRoom().combat().aliveSerials().length > 0
              || hero.stageRoom().combat().pendingAliveCount() > 0)
          && hero.stageRoom().combat().monsterSerials().containsKey(5501)
          && !hero.stageRoom().combat().settlementDone(),
          "combat room has alive monster and is not settled");

      StageEventLimitStore.useClock(Clock.fixed(run2Start.plusSeconds(10), ZoneOffset.UTC));
      for (int attempt = 1; attempt <= StageEventLimitStore.MAX_ONLINE_SOFT_REJECTS; attempt++) {
        Map<String, Object> blocked = dispatchAndDecode(
            db,
            hero,
            P12CombatStageService.OP_NPC_HUNTING_END,
            wrapNativeEnvelope(P12CombatStageService.OP_NPC_HUNTING_END, clearBody, seq++));
        check(asInt(blocked, "EndType") == 1
            && readCharacterLongColumn(db, 901, "exp") == 500L
            && readCharacterLongColumn(db, 901, "gold") == 1000L
            && countHuntingRewardLedgerRows(db, 901) == 0
            && "ACTIVE".equals(readHuntingSessionState(db, 901))
            && "ACTIVE".equals(readWatchRoomState(db, hostRoom)),
            "un-cleared combat room soft-rejected on attempt " + attempt + " without closing watchable room");
      }
      Map<String, Object> exceededCap = dispatchAndDecode(
          db,
          hero,
          P12CombatStageService.OP_NPC_HUNTING_END,
          wrapNativeEnvelope(P12CombatStageService.OP_NPC_HUNTING_END, clearBody, seq++));
      check(asInt(exceededCap, "EndType") == 1
          && "FAILED".equals(readHuntingSessionState(db, 901))
          && "ACTIVE".equals(readWatchRoomState(db, hostRoom))
          && countHuntingRewardLedgerRows(db, 901) == 0,
          "exceeding soft-reject cap archives hunting session as FAILED without closing watchable room");

      // 3. Legitimate clear with settlementDone() == true -> progression curve level-up, SP, sync keys, and closes room
      UniversalStageCatalog minimalCatalog = buildMinimalHuntingCatalog(dir, "Event_RewardTrial", "Sector01");
      Instant run3Start = baseTime.plusSeconds(40);
      StageEventLimitStore.useClock(Clock.fixed(run3Start, ZoneOffset.UTC));
      check(Boolean.TRUE.equals(
          dispatchAndDecode(
                  db,
                  hero,
                  P12CombatStageService.OP_START_EVENT_STAGE,
                  wrapNativeEnvelope(P12CombatStageService.OP_START_EVENT_STAGE, rewardBody, seq++))
              .get("IsValidationPass")),
          "hero starts Event_RewardTrial for settled clear test");
      hero.currentStage("Event_RewardTrial");
      hero.dungeonRunId("run-hunt-settled-901");
      hero.stageRoom().combat().resetSectorClear();
      hero.combatSector("Sector01");
      hero.combatBossSector(true);
      hero.stageRoom().waves().bind(hero, minimalCatalog, System.nanoTime());
      hero.stageRoom().combat().setBossSerial(5502);
      check(hero.stageRoom().combat().onMonsterDeath(hero, 5502)
          && hero.stageRoom().combat().settlementDone(),
          "boss defeat marks combat room settlementDone");

      StageEventLimitStore.useClock(Clock.fixed(run3Start.plusSeconds(10), ZoneOffset.UTC));
      P12BinaryWireCodec.RouteSchema huntingEndSchema =
          P12BinaryWireCodec.route(P12CombatStageService.OP_NPC_HUNTING_END);
      Map<String, Object> syncOverrides = P12WaveHandlers.applyBusinessLogic(
          dao,
          hero,
          huntingEndSchema,
          new Packet(
              P12CombatStageService.OP_NPC_HUNTING_END,
              wrapNativeEnvelope(P12CombatStageService.OP_NPC_HUNTING_END, clearBody, seq++)));
      // minLevel=25 -> tier 3 -> exp=6000, gold=15000. Starting lv=25 exp=500 -> +6000 = 6500:
      // lv25->26 (-2500 -> 4000), lv26->27 (-2500 -> 1500): level=27, exp=1500, sp=10 + 2*3 = 16
      check(Integer.valueOf(0).equals(syncOverrides.get("EndType")),
          "settled online hunting clear returns EndType=0");
      check(Boolean.TRUE.equals(syncOverrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
          "settled hunting clear injects STOCK_GOLD_SYNC_KEY=true");
      Object rawProg = syncOverrides.get(P12StockSaveBridge.PROGRESSION_SYNC_KEY);
      check(rawProg instanceof CharacterProgressionDao.Change prog
          && prog.applied()
          && prog.before().level() == 25
          && prog.after().level() == 27
          && prog.after().exp() == 1500L
          && prog.after().skillPoints() == 16,
          "settled hunting clear injects applied PROGRESSION_SYNC_KEY with level-up & SP");
      check(readCharacterLongColumn(db, 901, "level") == 27L
          && readCharacterLongColumn(db, 901, "exp") == 1500L
          && readCharacterLongColumn(db, 901, "gold") == 16000L
          && countHuntingRewardLedgerRows(db, 901) == 1,
          "DB game_character level/exp/gold and ledger updated atomically");
      check("CLOSED".equals(readWatchRoomState(db, hostRoom)),
          "settled hunting clear closes host watchable room");
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(
              "SELECT skill_points FROM character_progression WHERE character_id = 901");
          ResultSet rs = ps.executeQuery()) {
        check(rs.next() && rs.getInt(1) == 16,
            "character_progression.skill_points incremented along curve");
      }

      // 4. Duplicate 0xEB76 with no active session does not close a newly registered ACTIVE watchable room
      StageLobbyStateStore.registerWatchableRoom(
          dao, hostRoom, 901, 0x2222, "Sector01", 1, 0, false, List.of(1));
      Map<String, Object> dupNoActive = dispatchAndDecode(
          db,
          hero,
          P12CombatStageService.OP_NPC_HUNTING_END,
          wrapNativeEnvelope(P12CombatStageService.OP_NPC_HUNTING_END, clearBody, seq++));
      check(asInt(dupNoActive, "EndType") == 1
          && "ACTIVE".equals(readWatchRoomState(db, hostRoom)),
          "duplicate 0xEB76 without active hunting session returns EndType=1 and keeps new room ACTIVE");

      // 5. Legitimate clear via clearedSectors + zero alive + combatHits > 0 closes watchable room
      Instant run4Start = baseTime.plusSeconds(60);
      StageEventLimitStore.useClock(Clock.fixed(run4Start, ZoneOffset.UTC));
      check(Boolean.TRUE.equals(
          dispatchAndDecode(
                  db,
                  hero,
                  P12CombatStageService.OP_START_EVENT_STAGE,
                  wrapNativeEnvelope(P12CombatStageService.OP_START_EVENT_STAGE, rewardBody, seq++))
              .get("IsValidationPass")),
          "hero starts Event_RewardTrial for clearedSectors + combatHits proof test");
      hero.currentStage("Event_RewardTrial");
      hero.dungeonRunId("run-hunt-hits-901");
      hero.stageRoom().combat().resetSectorClear();
      hero.clearedSectors().clear();
      hero.clearedSectors().add("Sector01");
      hero.combatHits(5);
      StageEventLimitStore.useClock(Clock.fixed(run4Start.plusSeconds(10), ZoneOffset.UTC));
      Map<String, Object> hitsClear = dispatchAndDecode(
          db,
          hero,
          P12CombatStageService.OP_NPC_HUNTING_END,
          wrapNativeEnvelope(P12CombatStageService.OP_NPC_HUNTING_END, clearBody, seq++));
      check(asInt(hitsClear, "EndType") == 0
          && countHuntingRewardLedgerRows(db, 901) == 2
          && "CLOSED".equals(readWatchRoomState(db, hostRoom)),
          "clearedSectors + zero alive + combatHits > 0 authorizes clear and closes watchable room");

      // 6. Valid 0xEB76(ABORT) closes active hunting session and closes watchable room
      Instant run5Start = baseTime.plusSeconds(80);
      StageEventLimitStore.useClock(Clock.fixed(run5Start, ZoneOffset.UTC));
      check(Boolean.TRUE.equals(
          dispatchAndDecode(
                  db,
                  hero,
                  P12CombatStageService.OP_START_EVENT_STAGE,
                  wrapNativeEnvelope(P12CombatStageService.OP_START_EVENT_STAGE, rewardBody, seq++))
              .get("IsValidationPass")),
          "hero starts Event_RewardTrial for abort room-close test");
      StageLobbyStateStore.registerWatchableRoom(
          dao, hostRoom, 901, 0x3333, "Sector01", 1, 0, false, List.of(1));
      Map<String, Object> abortRes = dispatchAndDecode(
          db,
          hero,
          P12CombatStageService.OP_NPC_HUNTING_END,
          wrapNativeEnvelope(P12CombatStageService.OP_NPC_HUNTING_END, abortBody, seq++));
      check(asInt(abortRes, "EndType") == 2
          && "ENDED".equals(readHuntingSessionState(db, 901))
          && "CLOSED".equals(readWatchRoomState(db, hostRoom)),
          "valid 0xEB76(ABORT) closes active hunting session and watchable room");
    } finally {
      StageEventLimitStore.resetClock();
      StageLobbyStateStore.forgetSession(901);
      channel.finishAndReleaseAll();
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      try (var walk = Files.walk(dir)) {
        walk.sorted(Comparator.reverseOrder()).forEach(path -> {
          try {
            Files.deleteIfExists(path);
          } catch (Exception ignored) {
          }
        });
      }
    }
  }

  private static UniversalStageCatalog buildMinimalHuntingCatalog(
      Path root, String stageId, String sectorId) throws Exception {
    Path catalogRoot = root.resolve("catalog");
    Path dbDir = catalogRoot.resolve("Common/Database");
    Files.createDirectories(dbDir.resolve("Stage"));
    Files.writeString(
        dbDir.resolve("Stage/" + stageId + ".xml"),
        "<allm><Stage><item type=\"Apple::Sdb::StageInfo\">"
            + "<Id value=\"" + stageId + "\"/><StageType value=\"Normal\"/>"
            + "<StartingSectorId value=\"" + sectorId + "\"/><StartingPosition value=\"(0,0)\"/>"
            + "<Level value=\"1\"/><Sectors><item type=\"Apple::Sdb::Sector\">"
            + "<Id value=\"" + sectorId + "\"/><SectorPath value=\"/Test/S1\"/>"
            + "<SectorCenterPosition value=\"(0,0,0)\"/><IsBossSector value=\"true\"/>"
            + "</item></Sectors></item></Stage></allm>");
    Files.writeString(
        dbDir.resolve("StageList.xml"),
        "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/"
            + stageId + ".xml\"/></StageList></allm>");
    return UniversalStageCatalog.load(catalogRoot);
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-loop-g12-");
    Path dbPath = dir.resolve("g12.db");
    Database db = new Database(dbPath.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      verifyStageAndWaveRanking(db, dao);
      verifyGradedRewardPrerequisiteAndIdempotency(db, dao);
      verifyAccountLimitsEventAdmissionAndHuntingEnd(db, dao);
      verifyStageEventLimitHardening(db, dao);
      verifyLobbySpectateCombatChaosDiceAndDps(db, dao);
      verifyLifecycleBridgeEndToEnd();
      verifyDiceRoundAndVillageDpsGuards(db, dao);
      verifyTransformRechallengeAndLobbyReady(db, dao);
      verifyConcurrentLobbyReadyAndDpsAtomicity(db, dao);
      verifyTestCommandPermissionAndInputSanitization(db, dao);
      verifyRateLimitingAndOnlineEnvelopeGuards(db, dao);
      verifyHuntingSessionTtlWhitelistAndAuthoritativeRewards();
      verifyHuntingClearAuthorityProgressionSyncAndConditionalRoomClose();
      verifyRechallengeFatigueResetWatchCleanupAndGuidePopup();
      verifyWatchLifecycleAdmissionAndLoadEnd();
      System.out.println("{\"loopG12Assertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }
}
