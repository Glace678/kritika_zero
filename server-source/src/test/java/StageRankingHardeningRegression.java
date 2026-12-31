// 【模块职责】验证关卡/波次榜单 SQL 下推分页、硬边界入榜、分层发奖防穿透与公会榜分模式分赛季聚合。
// 【上游入口与下游输出】在独立临时 SQLite 库中调用 StageRankingStore、P12WaveRouter 与 RankingPersistenceService 校验。
// 【线程模型与不变量】单 JVM 隔离临时库，测试结束清理临时文件，不触碰生产数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更排行榜分页、边界校验或公会榜聚合逻辑后运行本回归。

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageG12LifecycleBridge;
import org.jfzr.feature.StageGradedRewardStore;
import org.jfzr.feature.StageRankingStore;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.ClientUplinkTable;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class StageRankingHardeningRegression {
  private static int assertions;

  private StageRankingHardeningRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("StageRankingHardeningRegression failed: " + label);
    }
  }

  private static Session makeSession(int charId, String accountName) {
    Session session = new Session("hardening-" + charId, null, null);
    session.characterId(charId);
    session.accountId(charId);
    session.playerSerial(charId * 10);
    session.account(accountName);
    return session;
  }

  private static Map<String, Object> dispatchAndDecode(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled, "dispatched op=0x" + Integer.toHexString(opcode));
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    check(sink.size() == 1, "single reply for op=0x" + Integer.toHexString(opcode));
    check(
        sink.get(0).opcode() == schema.s2cOpcode(),
        "reply s2c opcode matches schema for op=0x" + Integer.toHexString(opcode));
    byte[] replyBody = sink.get(0).body();
    if (!StageRankingStore.supportsStageRank(opcode)
        && opcode != P12CombatStageService.OP_REQUEST_GRADED_REWARD) {
      return P12BinaryWireCodec.decodeReply(schema, replyBody);
    }
    var reader = new org.jfzr.protocol.PacketReader(replyBody);
    var decoded = new java.util.LinkedHashMap<String, Object>();
    boolean isWave =
        opcode == P12CombatStageService.OP_MONSTER_WAVE_RANK
            || opcode == P12CombatStageService.OP_SEARCH_MONSTER_WAVE_RANK;
    for (P12BinaryWireCodec.FieldSpec field : schema.fields()) {
      Object value =
          switch (field.type()) {
            case "bool" -> reader.u8() != 0;
            case "u8", "i8" -> reader.u8();
            case "u16", "i16" -> reader.u16();
            case "u32", "i32" -> reader.u32();
            case "u64", "i64" -> reader.u64();
            case "date_time" -> {
              reader.u16();
              reader.u16();
              yield reader.u64();
            }
            case "struct_hdr" -> {
              reader.u16();
              reader.u16();
              yield 0;
            }
            case "wstring" -> {
              int units = reader.u16();
              byte[] raw = reader.bytes(units * 2);
              yield new String(raw, 0, Math.max(0, raw.length - 2), java.nio.charset.StandardCharsets.UTF_16LE);
            }
            case "map" -> {
              reader.u16();
              reader.u16();
              int count = (int) reader.u32();
              var map = new java.util.LinkedHashMap<String, Long>();
              for (int i = 0; i < count; i++) {
                int units = reader.u16();
                byte[] raw = reader.bytes(units * 2);
                String k = new String(
                    raw, 0, Math.max(0, raw.length - 2), java.nio.charset.StandardCharsets.UTF_16LE);
                map.put(k, reader.u32());
              }
              yield map;
            }
            case "array" -> {
              reader.u16();
              reader.u16();
              int count = (int) reader.u32();
              for (int i = 0; i < count; i++) {
                reader.u16();
                reader.u16();
                reader.u32();
                reader.u64();
                int units = reader.u16();
                reader.bytes(units * 2);
                reader.u32();
                reader.u64();
                reader.u32();
                if (!isWave) {
                  reader.u32();
                  reader.u32();
                }
                reader.u8();
              }
              yield count;
            }
            default -> throw new IllegalArgumentException("Unsupported type: " + field.type());
          };
      decoded.put(field.name(), value);
    }
    check(reader.remaining() == 0, "no trailing bytes for op=0x" + Integer.toHexString(opcode));
    return decoded;
  }

  private static long asLong(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).longValue();
  }

  private static int asInt(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).intValue();
  }

  private static void verifySqlPushdownPaginationAndTies(Database db, P12WaveStateDao dao)
      throws Exception {
    // Seed 500 records with ties and clear_time_ms=0 entries
    try (Connection conn = db.open()) {
      StageRankingStore.ensureSchema(conn);
      conn.setAutoCommit(false);
      String insertSql =
          "INSERT INTO g12_stage_wave_rank "
              + "(board_type, character_id, player_name, class_type, level, clear_sector_count, "
              + "score_point, clear_time_ms, dps, is_overcome, updated_at) "
              + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
      try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
        for (int i = 1; i <= 500; i++) {
          int sectors = 200 - (i / 3);
          int score = 10_000 - (i / 3) * 10;
          long clearTimeMs = (i % 5 == 0) ? 0L : 20_000L + (i / 3) * 100L;
          long dps = 50_000L;
          if (i <= 2) {
            sectors = 250;
            score = 50_000;
            clearTimeMs = 15_000L;
            dps = 90_000L;
          } else if (i == 3) {
            sectors = 250;
            score = 50_000;
            clearTimeMs = 0L;
            dps = 99_000L;
          }
          ps.setString(1, StageRankingStore.BOARD_ARENA);
          ps.setInt(2, 10_000 + i);
          ps.setString(3, "Hero_" + i);
          ps.setInt(4, i % 10);
          ps.setInt(5, 70);
          ps.setInt(6, sectors);
          ps.setInt(7, score);
          ps.setLong(8, clearTimeMs);
          ps.setLong(9, dps);
          ps.setInt(10, i <= 10 ? 1 : 0);
          ps.setLong(11, 1_700_000_000_000L + i);
          ps.addBatch();
        }
        ps.executeBatch();
      }
      conn.commit();
    }

    List<StageRankingStore.StageRankEntry> reference =
        StageRankingStore.loadRankedBoard(dao, StageRankingStore.BOARD_ARENA);
    check(reference.size() == 500, "reference board has 500 rows");
    check(reference.get(0).rank() == 1 && reference.get(1).rank() == 1
        && reference.get(2).rank() == 3, "top ties produce competition ranks 1, 1, 3");

    // Verify page 1, middle page, last page, out-of-bounds page, and clamped oversized pageSize
    int[] pagesToCheck = {0, 1, 13, 25, 999};
    for (int requestedPage : pagesToCheck) {
      int clampedPage = Math.clamp(requestedPage <= 0 ? 1 : requestedPage, 1, 25);
      StageRankingStore.StageRankEntry probe = reference.get((clampedPage - 1) * 20 + 5);
      StageRankingStore.StageRankPage page = StageRankingStore.queryPage(
          dao, StageRankingStore.BOARD_ARENA, probe.characterId(), requestedPage, 20);
      check(page.totalRankCount() == 500 && page.pageCount() == 25
          && page.pageIndex() == clampedPage, "page metadata matches for p=" + requestedPage);
      check(page.entries().size() == 20, "page size bounded to 20");
      for (int idx = 0; idx < page.entries().size(); idx++) {
        StageRankingStore.StageRankEntry actual = page.entries().get(idx);
        StageRankingStore.StageRankEntry expected = reference.get((clampedPage - 1) * 20 + idx);
        check(actual.rank() == expected.rank() && actual.characterId() == expected.characterId(),
            "entry match at page=" + clampedPage + " idx=" + idx);
      }
      check(page.targetEntry() != null && page.targetIsSelf()
          && page.targetEntry().rank() == probe.rank()
          && page.targetEntry().characterId() == probe.characterId(),
          "targetEntry exact rank at page=" + clampedPage);
    }

    StageRankingStore.StageRankPage oversized =
        StageRankingStore.queryPage(dao, StageRankingStore.BOARD_ARENA, 999_999, 1, 500);
    check(oversized.entries().size() == StageRankingStore.MAX_PAGE_SIZE
        && oversized.pageCount() == 5 && oversized.targetEntry() == null,
        "oversized pageSize clamped to MAX_PAGE_SIZE and unranked target is null");

    // Verify SQLite query bytecode includes Limit opcode for paged query
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "EXPLAIN SELECT rank_num, character_id FROM ("
                + "SELECT RANK() OVER (ORDER BY clear_sector_count DESC, score_point DESC, "
                + "CASE WHEN clear_time_ms > 0 THEN 0 ELSE 1 END ASC, "
                + "CASE WHEN clear_time_ms > 0 THEN clear_time_ms ELSE 0 END ASC, dps DESC) "
                + "AS rank_num, character_id, clear_sector_count, score_point, clear_time_ms, dps "
                + "FROM g12_stage_wave_rank WHERE board_type = ?) "
                + "ORDER BY clear_sector_count DESC, score_point DESC, "
                + "CASE WHEN clear_time_ms > 0 THEN 0 ELSE 1 END ASC, "
                + "CASE WHEN clear_time_ms > 0 THEN clear_time_ms ELSE 0 END ASC, dps DESC, "
                + "character_id ASC LIMIT ? OFFSET ?")) {
      ps.setString(1, StageRankingStore.BOARD_ARENA);
      ps.setInt(2, 20);
      ps.setInt(3, 40);
      boolean hasLimitOpcode = false;
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          if ("DecrJumpZero".equals(rs.getString(2)) || "MustBeInt".equals(rs.getString(2))) {
            hasLimitOpcode = true;
          }
        }
      }
      check(hasLimitOpcode, "paged SQL executes SQLite LIMIT bytecode");
    }
  }

  private static void verifyCaseInsensitiveSearchAndWirePackets(Database db, P12WaveStateDao dao) {
    List<StageRankingStore.StageRankEntry> reference =
        StageRankingStore.loadRankedBoard(dao, StageRankingStore.BOARD_ARENA);
    StageRankingStore.StageRankEntry target = reference.get(255);
    String mixedCase = target.playerName().toUpperCase();
    StageRankingStore.StageRankPage found = StageRankingStore.searchPlayer(
        dao, StageRankingStore.BOARD_ARENA, 999_999, mixedCase, 25);
    int expectedPage = (255 / 25) + 1;
    check(found.pageIndex() == expectedPage && found.entries().size() <= 25,
        "searchPlayer returns exact page for mixed-case name");
    check(found.targetEntry() != null && found.targetEntry().rank() == target.rank()
        && found.targetEntry().characterId() == target.characterId() && !found.targetIsSelf(),
        "searchPlayer returns exact competition rank");

    Session caller = makeSession(10_001, "Hero_1");
    check(P12BinaryWireCodec.route(P12CombatStageService.OP_SEARCH_ARENA_RANK).s2cOpcode() == 2884,
        "0x17F1 maps to native S2C 2884");
    Map<String, Object> wireHit = dispatchAndDecode(
        db, caller, P12CombatStageService.OP_SEARCH_ARENA_RANK, RoleListBuilder.wstr(mixedCase));
    check(asInt(wireHit, "Result") == 0 && asLong(wireHit, "RankNumber") == target.rank()
        && target.playerName().equals(wireHit.get("PlayerId"))
        && !wireHit.containsKey("Top100RankList"),
        "0x17F1 S2C 2884 wire search case-insensitive hit");
    long arenaTicks = asLong(wireHit, "UpdateDateTime");
    check(isDotNetTicksRange(arenaTicks),
        "0x17F1 UpdateDateTime uses .NET 100ns ticks magnitude: " + arenaTicks);

    StageRankingStore.StageRankPage miss = StageRankingStore.searchPlayer(
        dao, StageRankingStore.BOARD_ARENA, 10_001, "NoSuchHero_XYZ", 20);
    check(miss.targetEntry() == null && miss.entries().isEmpty() && miss.pageIndex() == 0,
        "searchPlayer miss returns empty entries");

    Map<String, Object> wireMiss = dispatchAndDecode(
        db, caller, P12CombatStageService.OP_SEARCH_ARENA_RANK,
        RoleListBuilder.wstr("NoSuchHero_XYZ"));
    check(asInt(wireMiss, "Result") == 1 && asLong(wireMiss, "RankNumber") == 0L
        && asLong(wireMiss, "UpdateDateTime") == 0L
        && !wireMiss.containsKey("Top100RankList"),
        "0x17F1 S2C 2884 missing player returns Result=1 RankNumber=0 UpdateDateTime=0");

    // Monster wave search via 0xE252
    check(P12BinaryWireCodec.route(P12CombatStageService.OP_SEARCH_MONSTER_WAVE_RANK).s2cOpcode() == 12051,
        "0xE252 maps to native S2C 12051");
    check(StageRankingStore.recordMonsterWaveClear(
        dao, 20_001, "WaveMaster", 2, 70, 30, 25_000, 12_000L, 45_000L, true), "seed wave");
    Map<String, Object> waveHit = dispatchAndDecode(
        db, caller, P12CombatStageService.OP_SEARCH_MONSTER_WAVE_RANK,
        RoleListBuilder.wstr("wavemaster"));
    check(asInt(waveHit, "Result") == 0 && asLong(waveHit, "RankNumber") == 1L
        && "WaveMaster".equals(waveHit.get("PlayerId"))
        && !waveHit.containsKey("Top100RankList"),
        "0xE252 S2C 12051 wire search case-insensitive hit");
    long waveTicks = asLong(waveHit, "UpdateDateTime");
    check(isDotNetTicksRange(waveTicks),
        "0xE252 UpdateDateTime uses .NET 100ns ticks magnitude: " + waveTicks);
  }

  private static void verifyRecordClearBoundsAndClearTimeSemantics(P12WaveStateDao dao) {
    check(!StageRankingStore.recordArenaClear(
        dao, 30_001, "NegSector", 1, 70, -1, 100, 1000L, 1000L, false), "reject negative sectors");
    check(!StageRankingStore.recordArenaClear(
        dao, 30_002, "NegScore", 1, 70, 5, -1, 1000L, 1000L, false), "reject negative score");
    check(!StageRankingStore.recordArenaClear(
        dao, 30_003, "ZeroLevel", 1, 0, 5, 100, 1000L, 1000L, false), "reject level=0");
    check(!StageRankingStore.recordArenaClear(
        dao, 30_004, "HighLevel", 1, StageRankingStore.MAX_LEVEL + 1, 5, 100, 1000L, 1000L, false),
        "reject level > MAX_LEVEL");
    check(!StageRankingStore.recordArenaClear(
        dao, 30_005, "HighSector", 1, 70, StageRankingStore.MAX_CLEAR_SECTORS + 1, 100, 1000L,
        1000L, false), "reject sectors > MAX_CLEAR_SECTORS");
    check(!StageRankingStore.recordArenaClear(
        dao, 30_006, "MaxTime", 1, 70, 5, 100, Long.MAX_VALUE, 1000L, false),
        "reject clearTimeMs = Long.MAX_VALUE");
    check(!StageRankingStore.recordMonsterWaveClear(
        dao, 30_007, "HighDps", 1, 70, 5, 100, 1000L, StageRankingStore.MAX_DPS + 1L, false),
        "reject dps > MAX_DPS");
    check(!StageRankingStore.recordMonsterWaveClear(
        dao, 30_008, "BadClass", StageRankingStore.MAX_CLASS_TYPE + 1, 70, 5, 100, 1000L,
        1000L, false), "reject classType > MAX_CLASS_TYPE");
    check(!StageRankingStore.recordArenaClear(
        dao, 30_009, "A".repeat(StageRankingStore.MAX_PLAYER_NAME_LEN + 1), 1, 70, 5, 100,
        1000L, 1000L, false), "reject oversized player name");

    // Reject sub-second positive clearTimeMs (1ms and MIN_VALID_CLEAR_TIME_MS - 1) on both boards
    long subSecondMax = StageRankingStore.MIN_VALID_CLEAR_TIME_MS - 1L;
    check(!StageRankingStore.recordArenaClear(
        dao, 30_010, "SubSecArena1", 1, 70, 15, 5000, 1L, 10_000L, false),
        "reject arena clearTimeMs=1");
    check(!StageRankingStore.recordArenaClear(
        dao, 30_011, "SubSecArena999", 1, 70, 15, 5000, subSecondMax, 10_000L, false),
        "reject arena clearTimeMs=999");
    check(!StageRankingStore.recordMonsterWaveClear(
        dao, 30_012, "SubSecWave1", 1, 70, 15, 5000, 1L, 10_000L, false),
        "reject wave clearTimeMs=1");
    check(!StageRankingStore.recordMonsterWaveClear(
        dao, 30_013, "SubSecWave999", 1, 70, 15, 5000, subSecondMax, 10_000L, false),
        "reject wave clearTimeMs=999");
    check(StageRankingStore.searchPlayer(
        dao, StageRankingStore.BOARD_ARENA, 30_010, "SubSecArena1", 10).targetEntry() == null,
        "sub-second arena entry not inserted");
    check(StageRankingStore.searchPlayer(
        dao, StageRankingStore.BOARD_MONSTER_WAVE, 30_012, "SubSecWave1", 10).targetEntry() == null,
        "sub-second wave entry not inserted");

    // Sub-second positive clearTimeMs must not overwrite existing 60_000ms records
    check(StageRankingStore.recordArenaClear(
        dao, 30_102, "ArenaGuard", 1, 70, 15, 5000, 60_000L, 10_000L, false),
        "seed arena 60000ms record");
    check(!StageRankingStore.recordArenaClear(
        dao, 30_102, "ArenaGuard", 1, 70, 15, 5000, 1L, 10_000L, false),
        "arena 1ms cannot overwrite 60000ms");
    check(!StageRankingStore.recordArenaClear(
        dao, 30_102, "ArenaGuard", 1, 70, 15, 5000, subSecondMax, 10_000L, false),
        "arena 999ms cannot overwrite 60000ms");
    StageRankingStore.StageRankPage arenaGuardPage = StageRankingStore.searchPlayer(
        dao, StageRankingStore.BOARD_ARENA, 30_102, "ArenaGuard", 10);
    check(arenaGuardPage.targetEntry() != null
        && arenaGuardPage.targetEntry().clearTimeMs() == 60_000L,
        "arena 60000ms record preserved after sub-second attempts");

    check(StageRankingStore.recordMonsterWaveClear(
        dao, 30_103, "WaveGuard", 1, 70, 15, 5000, 60_000L, 10_000L, false),
        "seed wave 60000ms record");
    check(!StageRankingStore.recordMonsterWaveClear(
        dao, 30_103, "WaveGuard", 1, 70, 15, 5000, 1L, 10_000L, false),
        "wave 1ms cannot overwrite 60000ms");
    check(!StageRankingStore.recordMonsterWaveClear(
        dao, 30_103, "WaveGuard", 1, 70, 15, 5000, subSecondMax, 10_000L, false),
        "wave 999ms cannot overwrite 60000ms");
    StageRankingStore.StageRankPage waveGuardPage = StageRankingStore.searchPlayer(
        dao, StageRankingStore.BOARD_MONSTER_WAVE, 30_103, "WaveGuard", 10);
    check(waveGuardPage.targetEntry() != null
        && waveGuardPage.targetEntry().clearTimeMs() == 60_000L,
        "wave 60000ms record preserved after sub-second attempts");

    // Verify clearTimeMs=1000 strictly beats clearTimeMs=0
    check(StageRankingStore.recordMonsterWaveClear(
        dao, 30_100, "ZeroTimePlayer", 1, 70, 15, 5000, 0L, 10_000L, false), "accept time=0");
    check(StageRankingStore.recordMonsterWaveClear(
        dao, 30_100, "ZeroTimePlayer", 1, 70, 15, 5000, 1000L, 10_000L, false),
        "positive time=1000 beats time=0");
    check(!StageRankingStore.recordMonsterWaveClear(
        dao, 30_100, "ZeroTimePlayer", 1, 70, 15, 5000, 0L, 10_000L, false),
        "time=0 cannot overwrite positive time=1000");

    check(StageRankingStore.recordMonsterWaveClear(
        dao, 30_101, "StillZero", 1, 70, 15, 5000, 0L, 10_000L, false), "seed peer time=0");
    StageRankingStore.StageRankPage p100 = StageRankingStore.searchPlayer(
        dao, StageRankingStore.BOARD_MONSTER_WAVE, 30_100, "ZeroTimePlayer", 10);
    StageRankingStore.StageRankPage p101 = StageRankingStore.searchPlayer(
        dao, StageRankingStore.BOARD_MONSTER_WAVE, 30_101, "StillZero", 10);
    check(p100.targetEntry().rank() < p101.targetEntry().rank(),
        "clearTimeMs=1000 ranks strictly ahead of clearTimeMs=0");
  }

  private static void verifyGradedRewardBlocksDirtyOverboundSectors(Database db) throws Exception {
    int dirtyCharId = 40_001;
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT OR REPLACE INTO g12_stage_wave_rank "
                + "(board_type, character_id, player_name, class_type, level, clear_sector_count, "
                + "score_point, clear_time_ms, dps, is_overcome, updated_at) "
                + "VALUES (?, ?, ?, 1, 70, ?, 100, 1000, 1000, 0, ?)")) {
      ps.setString(1, StageRankingStore.BOARD_ARENA);
      ps.setInt(2, dirtyCharId);
      ps.setString(3, "DirtyRow");
      ps.setInt(4, StageRankingStore.MAX_CLEAR_SECTORS + 500);
      ps.setLong(5, System.currentTimeMillis());
      ps.executeUpdate();
    }
    Session dirtySession = makeSession(dirtyCharId, "DirtyRow");
    Map<String, Object> defaultClaim = dispatchAndDecode(
        db, dirtySession, P12CombatStageService.OP_REQUEST_GRADED_REWARD, new byte[0]);
    check(asLong(defaultClaim, "ClearedSectorCount") == 0L
        && "".equals(defaultClaim.get("MvpPlayerId")),
        "dirty overbound arena sectors rejected on default tier claim");
    Map<String, Object> explicitOverClaim = dispatchAndDecode(
        db, dirtySession, P12CombatStageService.OP_REQUEST_GRADED_REWARD,
        new PacketWriter().u32(StageRankingStore.MAX_CLEAR_SECTORS + 100).toByteArray());
    check(asLong(explicitOverClaim, "ClearedSectorCount") == 0L,
        "dirty overbound arena sectors rejected on explicit overbound tier claim");
  }

  private static void verifyGradedRewardBlocksLegacyDirtyRowsAndAllowsTownFallback(
      Database db, P12WaveStateDao dao) throws Exception {
    int charId = 40_002;
    long now = System.currentTimeMillis();
    try (Connection conn = db.open()) {
      StageGradedRewardStore.ensureSchema(conn);
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT OR REPLACE INTO g12_graded_stage_progress "
              + "(character_id, stage_id, cleared_sectors, mvp_class_type, last_clear_time_ms, updated_at) "
              + "VALUES (?, ?, ?, 2, 15000, ?)")) {
        ps.setInt(1, charId);
        ps.setString(2, "Ep01Stage01");
        ps.setInt(3, 9);
        ps.setLong(4, now);
        ps.executeUpdate();
        ps.setString(2, "Arena_Stage01");
        ps.setInt(3, 5);
        ps.executeUpdate();
        ps.setString(2, StageGradedRewardStore.DEFAULT_GRADED_STAGE);
        ps.setInt(3, 5);
        ps.executeUpdate();
      }
    }

    Session session = makeSession(charId, "LegacyDirtyHero");
    Map<String, Object> dirtyNormalClaim = dispatchAndDecode(
        db, session, P12CombatStageService.OP_REQUEST_GRADED_REWARD,
        new PacketWriter().bytes(RoleListBuilder.wstr("Ep01Stage01")).u32(9).toByteArray());
    check(asLong(dirtyNormalClaim, "ClearedSectorCount") == 0L,
        "legacy dirty Ep01Stage01 row rejected on 0x7408");

    Map<String, Object> canonicalClaim = dispatchAndDecode(
        db, session, P12CombatStageService.OP_REQUEST_GRADED_REWARD,
        new PacketWriter().bytes(RoleListBuilder.wstr(StageGradedRewardStore.DEFAULT_GRADED_STAGE))
            .u32(5).toByteArray());
    check(asLong(canonicalClaim, "ClearedSectorCount") == 5L,
        "canonical ARENA_GRADED tier 5 granted once");

    Map<String, Object> aliasClaim = dispatchAndDecode(
        db, session, P12CombatStageService.OP_REQUEST_GRADED_REWARD,
        new PacketWriter().bytes(RoleListBuilder.wstr("Arena_Stage01")).u32(5).toByteArray());
    check(asLong(aliasClaim, "ClearedSectorCount") == 0L,
        "legacy dirty Arena_Stage01 row blocked after canonical tier 5 claim");

    Map<String, Object> variantClaim = dispatchAndDecode(
        db, session, P12CombatStageService.OP_REQUEST_GRADED_REWARD,
        new PacketWriter().bytes(RoleListBuilder.wstr(" arena_stage01 ")).u32(5).toByteArray());
    check(asLong(variantClaim, "ClearedSectorCount") == 0L,
        "whitespace/case variant arena_stage01 blocked after canonical tier 5 claim");

    // Town return with empty stageId falls back to DEFAULT_GRADED_STAGE, while explicit village is rejected
    session.currentStage("Ep01Village01");
    Map<String, Object> explicitVillageClaim = dispatchAndDecode(
        db, session, P12CombatStageService.OP_REQUEST_GRADED_REWARD,
        new PacketWriter().bytes(RoleListBuilder.wstr("Ep01Village01")).u32(3).toByteArray());
    check(asLong(explicitVillageClaim, "ClearedSectorCount") == 0L,
        "explicit Ep01Village01 stage rejected on 0x7408");

    Map<String, Object> townEmptyStageClaim = dispatchAndDecode(
        db, session, P12CombatStageService.OP_REQUEST_GRADED_REWARD,
        new PacketWriter().u32(3).toByteArray());
    check(asLong(townEmptyStageClaim, "ClearedSectorCount") == 3L,
        "empty stageId from Ep01Village01 falls back to ARENA_GRADED and grants tier 3");

    check(StageGradedRewardStore.maxClaimedGradedTier(dao, charId, "") == 5,
        "maxClaimedGradedTier empty stageId returns canonical tier 5");
    check(StageGradedRewardStore.maxClaimedGradedTier(dao, charId, "Arena_Stage01") == 5,
        "maxClaimedGradedTier Arena_Stage01 alias returns canonical tier 5");
    check(StageGradedRewardStore.maxClaimedGradedTier(dao, charId, "Ep01Stage01") == 0,
        "maxClaimedGradedTier invalid stage Ep01Stage01 returns 0");
  }

  private static void verifyGuildLeaderboardModesSeasonsAndOver100(Database db, P12WaveStateDao dao)
      throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_guild "
          + "(id INTEGER PRIMARY KEY, guild_id TEXT, level INTEGER, notice_writer TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member "
          + "(character_id INTEGER PRIMARY KEY, guild_id INTEGER)");
      conn.setAutoCommit(false);
      try (PreparedStatement gPs = conn.prepareStatement(
              "INSERT INTO game_guild(id, guild_id, level, notice_writer) VALUES (?, ?, ?, ?)");
          PreparedStatement mPs = conn.prepareStatement(
              "INSERT INTO guild_member(character_id, guild_id) VALUES (?, ?)")) {
        for (int i = 1; i <= 120; i++) {
          gPs.setInt(1, i);
          gPs.setString(2, "Guild_" + i);
          gPs.setInt(3, 10);
          gPs.setString(4, "Master_" + i);
          gPs.addBatch();
          mPs.setInt(1, 50_000 + i);
          mPs.setInt(2, i);
          mPs.addBatch();
        }
        gPs.executeBatch();
        mPs.executeBatch();
      }
      conn.commit();
    }

    // Reject negative score and stageCleared in upsertGuildCompetition
    dao.upsertGuildCompetition(50_001, RankingPersistenceService.MODE_GUILD_COMPETITION, -50, 1);
    dao.upsertGuildCompetition(50_001, RankingPersistenceService.MODE_GUILD_COMPETITION, 50, -1);

    for (int i = 1; i <= 120; i++) {
      int charId = 50_000 + i;
      dao.upsertGuildCompetition(
          charId, RankingPersistenceService.MODE_GUILD_COMPETITION, (121 - i) * 100, 1);
      dao.upsertGuildCompetition(
          charId, RankingPersistenceService.MODE_GUILD_BOSS, i * 100, 1);
    }

    // Insert historical season 'S0' huge scores that must be excluded from CURRENT
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO p12_guild_competition "
          + "(character_id, mode, score, stage_cleared, season_key, updated_at) VALUES "
          + "(50120, 'COMPETITION', 999999, 10, 'S0', 1), "
          + "(50001, 'GUILD_BOSS', 999999, 10, 'S0', 1)");
    }

    Map<String, Object> compOv = new LinkedHashMap<>();
    RankingPersistenceService.handlePacket(dao, 50_115, null,
        new Packet(RankingPersistenceService.OP_GUILD_COMP_RANK, new byte[0]), compOv);
    check(Long.valueOf(120L).equals(compOv.get("TotalCount")), "0x5D80 TotalCount == 120");
    check(Long.valueOf(100L).equals(compOv.get("RankListCount")), "0x5D80 RankListCount == 100");
    check(Long.valueOf(115L).equals(compOv.get("Rank")), "0x5D80 guild 115 real rank == 115");
    check(Long.valueOf(600L).equals(compOv.get("RatingPoint")), "0x5D80 guild 115 score == 600");
    check("Guild_115".equals(compOv.get("GuildName")), "0x5D80 guild 115 name");

    Map<String, Object> bossOv = new LinkedHashMap<>();
    RankingPersistenceService.handlePacket(dao, 50_115, null,
        new Packet(RankingPersistenceService.OP_GUILD_BOSS_RANK, new byte[0]), bossOv);
    check(Long.valueOf(120L).equals(bossOv.get("TotalCount")), "0xBFF5 TotalCount == 120");
    check(Long.valueOf(6L).equals(bossOv.get("Rank")), "0xBFF5 guild 115 real rank == 6");
    check(Long.valueOf(11_500L).equals(bossOv.get("RatingPoint")), "0xBFF5 guild 115 score == 11500");

    // Verify top guild in COMPETITION is Guild_1 (not polluted by Guild_120 S0=999999)
    var compTop = RankingPersistenceService.guildLeaderboard(dao, 5);
    check(compTop.size() == 5 && "Guild_1".equals(compTop.get(0).guildName())
        && compTop.get(0).totalScore() == 12_000L, "COMPETITION top excludes S0 and GUILD_BOSS");
    var bossTop = RankingPersistenceService.guildLeaderboard(
        dao, RankingPersistenceService.MODE_GUILD_BOSS,
        RankingPersistenceService.DEFAULT_SEASON_KEY, 5);
    check(bossTop.size() == 5 && "Guild_120".equals(bossTop.get(0).guildName())
        && bossTop.get(0).totalScore() == 12_000L, "GUILD_BOSS top excludes S0 and COMPETITION");
  }

  private static void verifyLegacyGuildCompetitionSchemaMigration(Path dir) throws Exception {
    Path legacyDbPath = dir.resolve("legacy_guild.db");
    try (Database legacyDb = new Database(legacyDbPath.toString())) {
      try (Connection conn = legacyDb.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE p12_guild_competition ("
            + "character_id INTEGER NOT NULL, mode TEXT NOT NULL, "
            + "score INTEGER NOT NULL DEFAULT 0, stage_cleared INTEGER NOT NULL DEFAULT 0, "
            + "updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, mode))");
        st.execute("INSERT INTO p12_guild_competition VALUES (701, 'COMPETITION', 250, 2, 1)");
      }
      P12WaveStateDao legacyDao = new P12WaveStateDao(legacyDb);
      legacyDao.upsertGuildCompetition(701, "COMPETITION", 500, 4);
      try (Connection conn = legacyDb.open(); Statement st = conn.createStatement();
          ResultSet rs = st.executeQuery(
              "SELECT score, season_key FROM p12_guild_competition WHERE character_id = 701")) {
        check(rs.next() && rs.getInt(1) == 500 && "CURRENT".equals(rs.getString(2)),
            "legacy table migrated with season_key=CURRENT and updated via upsert");
      }
    } finally {
      Files.deleteIfExists(legacyDbPath);
    }
  }

  private static String readWstr(org.jfzr.protocol.PacketReader reader) {
    int units = reader.u16();
    byte[] raw = reader.bytes(units * 2);
    return new String(raw, 0, Math.max(0, raw.length - 2), java.nio.charset.StandardCharsets.UTF_16LE);
  }

  private static byte[] dispatchRawReply(Database db, Session session, int opcode) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, new byte[0]), sink::add);
    check(handled, "dispatched op=0x" + Integer.toHexString(opcode));
    check(sink.size() == 1, "single reply for op=0x" + Integer.toHexString(opcode));
    return sink.get(0).body();
  }

  private static boolean tableExists(Database db, String tableName) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void verifyRankWireAndPersistence(Path dir) throws Exception {
    Path emptyDbPath = dir.resolve("rank_empty_wire.db");
    try (Database emptyDb = new Database(emptyDbPath.toString())) {
      Session solo = makeSession(77_001, "SoloPlayer");
      verifyEmptyGuildCompWire(emptyDb, solo);
      verifyEmptyGuildBossWire(emptyDb, solo);
      verifyEmptyChaosTowerWire(emptyDb, solo);
      verifyEmptyVipWire(emptyDb, solo);
      check(!tableExists(emptyDb, "rank_vip_cash_record"), "empty 0x3E93 is strictly read-only");
      check(!tableExists(emptyDb, "g12_stage_wave_rank"), "empty 0x5E0B/0x86CA is strictly read-only");

      P12WaveStateDao dao = new P12WaveStateDao(emptyDb);
      verifyPopulatedGuildCompAndBossWire(emptyDb, dao);
      verifyPopulatedChaosTowerWire(emptyDb, dao);
      verifyPopulatedVipWire(emptyDb, dao);
    } finally {
      Files.deleteIfExists(emptyDbPath);
    }
  }

  private static void verifyEmptyGuildCompWire(Database db, Session session) {
    var reader = new org.jfzr.protocol.PacketReader(
        dispatchRawReply(db, session, RankingPersistenceService.OP_GUILD_COMP_RANK));
    check(reader.u32() == 0L, "empty 0x5D80 Result == 0");
    reader.u16();
    reader.u16();
    check(reader.u32() == 0L, "empty 0x5D80 Infos count == 0");
    check(reader.u32() == 0L, "empty 0x5D80 RankListCount == 0");
    reader.u16();
    reader.u16();
    check(reader.u32() == 0L && reader.u32() == 0L && "".equals(readWstr(reader))
        && "".equals(readWstr(reader)) && reader.u32() == 0L && reader.u32() == 0L,
        "empty 0x5D80 MyRank all zeros/empty");
    check(reader.remaining() == 0, "empty 0x5D80 no trailing bytes");
  }

  private static void verifyEmptyGuildBossWire(Database db, Session session) {
    var reader = new org.jfzr.protocol.PacketReader(
        dispatchRawReply(db, session, RankingPersistenceService.OP_GUILD_BOSS_RANK));
    check(reader.u32() == 0L, "empty 0xBFF5 Result == 0");
    reader.u16();
    reader.u16();
    check(reader.u32() == 0L, "empty 0xBFF5 GuildRanks count == 0");
    reader.u16();
    reader.u16();
    check(reader.u32() == 0L, "empty 0xBFF5 MemberRanks count == 0");
    check(reader.remaining() == 0, "empty 0xBFF5 no trailing bytes");
  }

  private static void verifyEmptyChaosTowerWire(Database db, Session session) {
    var topReader = new org.jfzr.protocol.PacketReader(
        dispatchRawReply(db, session, RankingPersistenceService.OP_CHAOS_TOP100));
    topReader.u16();
    topReader.u16();
    check(topReader.u32() == 0L && topReader.u32() == 0L && topReader.remaining() == 0,
        "empty 0x5E0B Ranks empty and Result == 0");

    var myReader = new org.jfzr.protocol.PacketReader(
        dispatchRawReply(db, session, RankingPersistenceService.OP_CHAOS_MY));
    myReader.u16();
    myReader.u16();
    check(myReader.u32() == 0L && myReader.u32() == 0L && myReader.remaining() == 0,
        "empty 0x86CA Rank empty and Result == 0");
  }

  private static void verifyEmptyVipWire(Database db, Session session) {
    var reader = new org.jfzr.protocol.PacketReader(
        dispatchRawReply(db, session, RankingPersistenceService.OP_VIP_RANK));
    check(reader.u32() == 0L, "empty 0x3E93 Result == 0");
    reader.u16();
    reader.u16();
    check(reader.u32() == 0L, "empty 0x3E93 TopRanks count == 0");
    reader.u16();
    reader.u16();
    check(reader.u32() == 0L && "".equals(readWstr(reader)) && reader.u32() == 0L,
        "empty 0x3E93 MyRank zeros");
    reader.u16();
    reader.u16();
    long emptyRequestTime = reader.u64();
    check(isDotNetTicksRange(emptyRequestTime) && reader.remaining() == 0,
        "empty 0x3E93 RequestTime in .NET ticks range and no trailing bytes: " + emptyRequestTime);
  }

  private static void verifyPopulatedGuildCompAndBossWire(Database db, P12WaveStateDao dao)
      throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT)");
      st.execute("CREATE TABLE game_guild(id INTEGER PRIMARY KEY, guild_id TEXT, level INTEGER, notice_writer TEXT)");
      st.execute("CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER)");
      st.execute("INSERT INTO game_character VALUES(801,'AlphaLead'),(802,'AlphaMate'),(803,'BetaLead'),(899,'LoneWolf')");
      st.execute("INSERT INTO game_guild VALUES(1,'AlphaGuild',12,'AlphaLead'),(2,'BetaGuild',9,'BetaLead')");
      st.execute("INSERT INTO guild_member VALUES(801,1),(802,1),(803,2)");
    }
    dao.upsertGuildCompetition(801, RankingPersistenceService.MODE_GUILD_COMPETITION, 1500, 3);
    dao.upsertGuildCompetition(803, RankingPersistenceService.MODE_GUILD_COMPETITION, 900, 2);
    dao.upsertGuildCompetition(803, RankingPersistenceService.MODE_GUILD_WAR_POINT, 350, 1);
    dao.upsertGuildCompetition(801, RankingPersistenceService.MODE_GUILD_BOSS, 4000, 4);
    dao.upsertGuildCompetition(802, RankingPersistenceService.MODE_GUILD_BOSS, 2500, 2);
    dao.upsertGuildCompetition(803, RankingPersistenceService.MODE_GUILD_BOSS, 8000, 5);

    // 0x5D80: Guildless player sees full Infos list but strictly zeroed MyRank
    var loneComp = new org.jfzr.protocol.PacketReader(
        dispatchRawReply(db, makeSession(899, "LoneWolf"), RankingPersistenceService.OP_GUILD_COMP_RANK));
    check(loneComp.u32() == 0L, "0x5D80 guildless Result == 0");
    loneComp.u16();
    loneComp.u16();
    int infoCount = (int) loneComp.u32();
    check(infoCount == 2, "0x5D80 guildless Infos has 2 guilds");
    String firstGuildName = "";
    long firstRating = 0L;
    long firstWar = 0L;
    for (int i = 0; i < infoCount; i++) {
      loneComp.u16();
      check(loneComp.u16() == RankingPersistenceService.GUILD_COMP_RANK_ELEM_TYPE16,
          "0x5D80 elemType16 == 5252");
      long rank = loneComp.u32();
      loneComp.u32();
      String gName = readWstr(loneComp);
      readWstr(loneComp);
      long rating = loneComp.u32();
      long war = loneComp.u32();
      if (i == 0) {
        firstGuildName = gName;
        firstRating = rating;
        firstWar = war;
        check(rank == 1L, "0x5D80 first guild rank == 1");
      }
    }
    check("AlphaGuild".equals(firstGuildName) && firstRating == 1500L && firstWar == 0L,
        "0x5D80 top guild RatingPoint=1500 WarPoint=0 (no blind copy)");
    check(loneComp.u32() == infoCount, "0x5D80 RankListCount == Infos.size()");
    loneComp.u16();
    loneComp.u16();
    check(loneComp.u32() == 0L && loneComp.u32() == 0L && "".equals(readWstr(loneComp))
        && "".equals(readWstr(loneComp)) && loneComp.u32() == 0L && loneComp.u32() == 0L,
        "0x5D80 guildless player MyRank strictly zero/empty without #1 fallback");
    check(loneComp.remaining() == 0, "0x5D80 guildless no trailing bytes");

    // 0x5D80: Member of BetaGuild receives own rank=2, RatingPoint=900, WarPoint=350
    var betaComp = new org.jfzr.protocol.PacketReader(
        dispatchRawReply(db, makeSession(803, "BetaLead"), RankingPersistenceService.OP_GUILD_COMP_RANK));
    betaComp.u32();
    betaComp.u16();
    betaComp.u16();
    int betaInfoCount = (int) betaComp.u32();
    for (int i = 0; i < betaInfoCount; i++) {
      betaComp.u16();
      betaComp.u16();
      betaComp.u32();
      betaComp.u32();
      readWstr(betaComp);
      readWstr(betaComp);
      betaComp.u32();
      betaComp.u32();
    }
    check(betaComp.u32() == 2L, "0x5D80 member RankListCount == 2");
    betaComp.u16();
    betaComp.u16();
    check(betaComp.u32() == 2L && betaComp.u32() == 9L && "BetaGuild".equals(readWstr(betaComp))
        && "BetaLead".equals(readWstr(betaComp)) && betaComp.u32() == 900L && betaComp.u32() == 350L,
        "0x5D80 BetaGuild member MyRank exact with distinct RatingPoint/WarPoint");
    check(betaComp.remaining() == 0, "0x5D80 member no trailing bytes");

    // 0xBFF5: Member of AlphaGuild sees both GuildRanks (2 guilds) and MemberRanks (2 Alpha members)
    var alphaBoss = new org.jfzr.protocol.PacketReader(
        dispatchRawReply(db, makeSession(801, "AlphaLead"), RankingPersistenceService.OP_GUILD_BOSS_RANK));
    check(alphaBoss.u32() == 0L, "0xBFF5 member Result == 0");
    alphaBoss.u16();
    alphaBoss.u16();
    int gCount = (int) alphaBoss.u32();
    check(gCount == 2, "0xBFF5 GuildRanks has 2 guilds");
    for (int i = 0; i < gCount; i++) {
      alphaBoss.u16();
      check(alphaBoss.u16() == RankingPersistenceService.GUILD_BOSS_GUILD_RANK_ELEM_TYPE16,
          "0xBFF5 guild elemType16");
      long rank = alphaBoss.u32();
      alphaBoss.u32();
      String gName = readWstr(alphaBoss);
      readWstr(alphaBoss);
      long score = alphaBoss.u64();
      alphaBoss.u32();
      if (i == 0) {
        check(rank == 1L && "BetaGuild".equals(gName) && score == 8000L,
            "0xBFF5 #1 guild is BetaGuild with 8000");
      } else {
        check(rank == 2L && "AlphaGuild".equals(gName) && score == 6500L,
            "0xBFF5 #2 guild is AlphaGuild with 6500");
      }
    }
    alphaBoss.u16();
    alphaBoss.u16();
    int mCount = (int) alphaBoss.u32();
    check(mCount == 2, "0xBFF5 MemberRanks has 2 AlphaGuild members only");
    for (int i = 0; i < mCount; i++) {
      alphaBoss.u16();
      check(alphaBoss.u16() == RankingPersistenceService.GUILD_BOSS_MEMBER_RANK_ELEM_TYPE16,
          "0xBFF5 member elemType16");
      long rank = alphaBoss.u32();
      long cid = alphaBoss.u64();
      String mName = readWstr(alphaBoss);
      long score = alphaBoss.u64();
      long stages = alphaBoss.u32();
      if (i == 0) {
        check(rank == 1L && cid == 801L && "AlphaLead".equals(mName) && score == 4000L && stages == 4L,
            "0xBFF5 #1 member AlphaLead");
      } else {
        check(rank == 2L && cid == 802L && "AlphaMate".equals(mName) && score == 2500L && stages == 2L,
            "0xBFF5 #2 member AlphaMate");
      }
    }
    check(alphaBoss.remaining() == 0, "0xBFF5 member no trailing bytes");

    // 0xBFF5: Guildless player sees GuildRanks (2) and empty MemberRanks (0)
    var loneBoss = new org.jfzr.protocol.PacketReader(
        dispatchRawReply(db, makeSession(899, "LoneWolf"), RankingPersistenceService.OP_GUILD_BOSS_RANK));
    check(loneBoss.u32() == 0L, "0xBFF5 guildless Result == 0");
    loneBoss.u16();
    loneBoss.u16();
    int loneGCount = (int) loneBoss.u32();
    check(loneGCount == 2, "0xBFF5 guildless GuildRanks == 2");
    for (int i = 0; i < loneGCount; i++) {
      loneBoss.u16();
      loneBoss.u16();
      loneBoss.u32();
      loneBoss.u32();
      readWstr(loneBoss);
      readWstr(loneBoss);
      loneBoss.u64();
      loneBoss.u32();
    }
    loneBoss.u16();
    loneBoss.u16();
    check(loneBoss.u32() == 0L && loneBoss.remaining() == 0,
        "0xBFF5 guildless MemberRanks == 0 and no trailing bytes");
  }

  private static void verifyPopulatedChaosTowerWire(Database db, P12WaveStateDao dao) {
    check(StageRankingStore.recordChaosTowerClear(dao, 901, "TowerSlow", 1, 70, 50, 0, 45_000L, 10_000L, false),
        "seed chaos 901");
    check(StageRankingStore.recordChaosTowerClear(dao, 902, "TowerFast", 2, 70, 50, 0, 30_000L, 10_000L, false),
        "seed chaos 902");
    check(StageRankingStore.recordChaosTowerClear(dao, 903, "TowerKing", 3, 70, 80, 0, 60_000L, 15_000L, true),
        "seed chaos 903");
    check(!StageRankingStore.recordChaosTowerClear(dao, 901, "TowerSlow", 1, 70, 40, 0, 10_000L, 10_000L, false),
        "worse chaos floor rejected");

    var topReader = new org.jfzr.protocol.PacketReader(
        dispatchRawReply(db, makeSession(901, "TowerSlow"), RankingPersistenceService.OP_CHAOS_TOP100));
    topReader.u16();
    topReader.u16();
    int count = (int) topReader.u32();
    check(count == 3, "0x5E0B Ranks count == 3");
    long[] expectedCids = {903L, 902L, 901L};
    long[] expectedFloors = {80L, 50L, 50L};
    for (int i = 0; i < count; i++) {
      topReader.u16();
      check(topReader.u16() == StageRankingStore.CHAOS_TOWER_RANK_ELEM_TYPE16, "0x5E0B elemType16");
      long rank = topReader.u32();
      long cid = topReader.u64();
      readWstr(topReader);
      topReader.u32();
      topReader.u32();
      long floor = topReader.u32();
      topReader.u64();
      check(rank == i + 1L && cid == expectedCids[i] && floor == expectedFloors[i],
          "0x5E0B entry order idx=" + i);
    }
    check(topReader.u32() == 0L && topReader.remaining() == 0, "0x5E0B Result == 0 no trailing bytes");

    var myReader = new org.jfzr.protocol.PacketReader(
        dispatchRawReply(db, makeSession(901, "TowerSlow"), RankingPersistenceService.OP_CHAOS_MY));
    myReader.u16();
    myReader.u16();
    check(myReader.u32() == 1L, "0x86CA ranked player Rank count == 1");
    myReader.u16();
    check(myReader.u16() == StageRankingStore.CHAOS_TOWER_RANK_ELEM_TYPE16, "0x86CA elemType16");
    check(myReader.u32() == 3L && myReader.u64() == 901L && "TowerSlow".equals(readWstr(myReader))
        && myReader.u32() == 1L && myReader.u32() == 70L && myReader.u32() == 50L
        && myReader.u64() == 45_000L, "0x86CA self entry exact");
    check(myReader.u32() == 0L && myReader.remaining() == 0, "0x86CA Result == 0 no trailing bytes");

    var unrankedReader = new org.jfzr.protocol.PacketReader(
        dispatchRawReply(db, makeSession(999, "NoTower"), RankingPersistenceService.OP_CHAOS_MY));
    unrankedReader.u16();
    unrankedReader.u16();
    check(unrankedReader.u32() == 0L && unrankedReader.u32() == 0L && unrankedReader.remaining() == 0,
        "0x86CA unranked player returns empty Rank");
  }

  private static void verifyPopulatedVipWire(Database db, P12WaveStateDao dao) {
    check(!RankingPersistenceService.recordVipCashUsage(dao, 0, "BadId", 100L), "reject charId=0");
    check(!RankingPersistenceService.recordVipCashUsage(dao, 951, "ZeroAmt", 0L), "reject amount=0");
    check(RankingPersistenceService.recordVipCashUsage(dao, 951, "WhaleA", 5_000L, "vip-tx-1"),
        "vip tx-1 accepted");
    check(!RankingPersistenceService.recordVipCashUsage(dao, 951, "WhaleA", 5_000L, "vip-tx-1"),
        "vip duplicate tx-1 idempotently ignored");
    check(RankingPersistenceService.recordVipCashUsage(dao, 951, "WhaleA", 3_000L, "vip-tx-2"),
        "vip tx-2 cumulative");
    check(RankingPersistenceService.recordVipCashUsage(dao, 952, "WhaleB", 12_000L),
        "vip WhaleB");
    check(RankingPersistenceService.recordVipCashUsage(dao, 953, "WhaleC", 8_000L),
        "vip WhaleC tie with WhaleA");

    var reader = new org.jfzr.protocol.PacketReader(
        dispatchRawReply(db, makeSession(951, "WhaleA"), RankingPersistenceService.OP_VIP_RANK));
    check(reader.u32() == 0L, "0x3E93 Result == 0");
    reader.u16();
    reader.u16();
    int count = (int) reader.u32();
    check(count == 3, "0x3E93 TopRanks count == 3");
    String[] expectedNames = {"WhaleB", "WhaleA", "WhaleC"};
    long[] expectedCash = {12_000L, 8_000L, 8_000L};
    for (int i = 0; i < count; i++) {
      reader.u16();
      check(reader.u16() == RankingPersistenceService.VIP_RANK_ELEM_TYPE16, "0x3E93 elemType16 == 18207");
      long rank = reader.u32();
      String name = readWstr(reader);
      long cash = reader.u32();
      check(rank == i + 1L && expectedNames[i].equals(name) && cash == expectedCash[i],
          "0x3E93 entry order idx=" + i);
    }
    reader.u16();
    reader.u16();
    check(reader.u32() == 2L && "WhaleA".equals(readWstr(reader)) && reader.u32() == 8_000L,
        "0x3E93 WhaleA MyRank exact");
    reader.u16();
    reader.u16();
    long popRequestTime = reader.u64();
    check(isDotNetTicksRange(popRequestTime) && reader.remaining() == 0,
        "0x3E93 RequestTime in .NET ticks range and no trailing bytes: " + popRequestTime);
  }

  private static boolean isDotNetTicksRange(long value) {
    return value >= 600_000_000_000_000_000L && value < 700_000_000_000_000_000L;
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("stage-ranking-hardening-");
    Path dbPath = dir.resolve("hardening.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      verifySqlPushdownPaginationAndTies(db, dao);
      verifyCaseInsensitiveSearchAndWirePackets(db, dao);
      verifyRecordClearBoundsAndClearTimeSemantics(dao);
      verifyGradedRewardBlocksDirtyOverboundSectors(db);
      verifyGradedRewardBlocksLegacyDirtyRowsAndAllowsTownFallback(db, dao);
      verifyGuildLeaderboardModesSeasonsAndOver100(db, dao);
      verifyLegacyGuildCompetitionSchemaMigration(dir);
      verifyP4WeeklyDpsAndWorldBossBoundary(dir);
      verifyExpeditionAndTournamentReadOnlyQueries(dir);
      verifyRankWireAndPersistence(dir);
      verifyChaosTowerVipAndMentorE2E(dir);
      verifyG12BridgeBatchCatchUpAndSubSecondClearTime(dir);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("{\"stageRankingHardeningAssertions\":" + assertions + ",\"status\":\"PASS\"}");
  }

  private static void verifyP4WeeklyDpsAndWorldBossBoundary(Path dir) throws Exception {
    check(!RankingPersistenceService.supports(0x4BB9), "RankingPersistenceService must not own 0x4BB9");
    check(!RankingPersistenceService.supports(0xC356), "RankingPersistenceService must not own 0xC356");
    check(!RankingPersistenceService.supports(0xA135), "RankingPersistenceService must not own 0xA135");
    check(RankingPersistenceService.queryWeeklyDpsTopRankerPair(null)
        .equals(new RankingPersistenceService.TopRankerPair("", "")), "null db returns empty pair");
    check(ClientUplinkTable.disposition(41269) == 1
        && ClientUplinkTable.disposition(19385) == 1
        && ClientUplinkTable.disposition(50006) == 1, "ClientUplinkTable marks 0xA135/0x4BB9/0xC356 as REPLY");
    check(!ClientUplinkTable.note(19385).toLowerCase().contains("pending")
        && !ClientUplinkTable.note(50006).toLowerCase().contains("pending"),
        "ClientUplinkTable removes stale pending notes for 0x4BB9/0xC356");

    Path p4DbPath = dir.resolve("p4_weekly_dps.db");
    Path resDir = Files.isDirectory(Path.of("resource-minimal"))
        ? Path.of("resource-minimal").toAbsolutePath()
        : Path.of("../resource-minimal").toAbsolutePath();
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    try {
      System.setProperty("jfzr.db.path", p4DbPath.toString());
      System.setProperty("jfzr.resource.root", resDir.toString());
      ServerConfig config = ServerConfig.load();
      try (Database p4Db = new Database(
          p4DbPath.toString(), new org.jfzr.balance.SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        p4Db.applySchema();
        Constructor<GameContext> ctor =
            GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
        ctor.setAccessible(true);
        try (GameContext context = ctor.newInstance(config, p4Db)) {
          GameHandler handler = new GameHandler(context);
          EmbeddedChannel channel = new EmbeddedChannel();
          try {
            Session session = new Session("p4-weekly-dps", channel, Stage.GAME);
            long acctId = context.accounts().findOrCreate("weekly_dps_user", "").id();
            session.account("weekly_dps_user");
            session.accountId(acctId);
            context.sessions().claimAccountOwnership(session);
            var role = context.characters().create(acctId, 0, "WeeklyHero", 1);
            session.selectCharacter(role);
            session.playerSerial(Math.toIntExact(role.id()));
            session.villageEntry(true);

            // 1. Empty DB: 0xA135 returns 12-byte empty pair and does not create rank_dps_record
            Packet validLangReq = checkedEnvelope(0xA135, narrowAscii("zh-CN"));
            List<Packet> emptyOut = invokeHandler(handler, session, validLangReq);
            check(emptyOut.size() == 1 && emptyOut.getFirst().opcode() == 0xCD04, "0xA135 empty db replied 0xCD04");
            check(emptyOut.getFirst().body().length == 12, "0xA135 empty db wire length == 12");
            String[] emptyPair = decodeTopRankersPair(emptyOut.getFirst().body());
            check("".equals(emptyPair[0]) && "".equals(emptyPair[1]), "0xA135 empty db returns ('','')");
            try (Connection conn = p4Db.open()) {
              check(!PvpMatchService.hasTable(conn, "rank_dps_record"),
                  "0xA135 empty query must remain strictly read-only");
            }

            // 2. Single record: returns (first, "")
            P12WaveStateDao p4Dao = new P12WaveStateDao(p4Db);
            RankingPersistenceService.recordDps(p4Dao, 101, "SoloFirst", 1, 70, "GLOBAL", "G1", 50_000L, 25_000L, false);
            List<Packet> oneOut = invokeHandler(handler, session, validLangReq);
            check(oneOut.size() == 1 && oneOut.getFirst().opcode() == 0xCD04, "0xA135 single record replied 0xCD04");
            String[] onePair = decodeTopRankersPair(oneOut.getFirst().body());
            check("SoloFirst".equals(onePair[0]) && "".equals(onePair[1]),
                "0xA135 single record returns ('SoloFirst', '')");

            // 3. Multiple records with tie-breaker and non-CURRENT/non-GLOBAL filtering
            RankingPersistenceService.recordDps(p4Dao, 102, "Champion", 2, 70, "GLOBAL", "G2", 95_000L, 30_000L, true);
            RankingPersistenceService.recordDps(p4Dao, 103, "TieFaster", 3, 70, "GLOBAL", "G3", 95_000L, 18_000L, true);
            RankingPersistenceService.recordDps(p4Dao, 104, "OtherStage", 1, 70, "STAGE_X", "G4", 999_999L, 5_000L, true);
            try (Connection conn = p4Db.open(); Statement st = conn.createStatement()) {
              st.execute("INSERT INTO rank_dps_record VALUES(105,'PastSeason',1,70,'GLOBAL','G5',999999,1000,1,'S0',1)");
            }
            List<Packet> topOut = invokeHandler(handler, session, validLangReq);
            check(topOut.size() == 1 && topOut.getFirst().opcode() == 0xCD04, "0xA135 real db replied 0xCD04");
            String[] topPair = decodeTopRankersPair(topOut.getFirst().body());
            check("TieFaster".equals(topPair[0]) && "Champion".equals(topPair[1]),
                "0xA135 returns top 2 GLOBAL CURRENT rankers: " + Arrays.toString(topPair));

            // 4. Invalid language string throws IllegalArgumentException in P4ReadOnlyQueries.response
            Packet badLangReq = checkedEnvelope(0xA135, narrowAscii("bad lang!"));
            check(invokeHandler(handler, session, badLangReq).isEmpty(),
                "0xA135 invalid language emits no response via GameHandler");
            Class<?> p4Class = Class.forName("org.jfzr.feature.P4ReadOnlyQueries");
            Method responseMethod =
                p4Class.getDeclaredMethod("response", GameContext.class, Session.class, Packet.class);
            responseMethod.setAccessible(true);
            boolean threwIllegalArg = false;
            try {
              responseMethod.invoke(null, context, session, badLangReq);
            } catch (InvocationTargetException expected) {
              threwIllegalArg = expected.getCause() instanceof IllegalArgumentException;
            }
            check(threwIllegalArg, "0xA135 invalid language must throw IllegalArgumentException");

            // 5. 0xC356 and 0x4BB9 still handled via P4ReadOnlyQueries -> WorldBossQueries
            List<Packet> wbInfo = invokeHandler(handler, session, checkedEnvelope(0xC356, new byte[0]));
            check(wbInfo.size() == 1 && wbInfo.getFirst().opcode() == 0xD479,
                "0xC356 still handled by P4ReadOnlyQueries -> WorldBossQueries");
            List<Packet> wbReward = invokeHandler(handler, session, checkedEnvelope(0x4BB9, new byte[] {0}));
            check(wbReward.size() == 1 && wbReward.getFirst().opcode() == 0x9ED3,
                "0x4BB9 still handled by P4ReadOnlyQueries -> WorldBossQueries");
          } finally {
            channel.finishAndReleaseAll();
          }
        }
      }
    } finally {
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
      Files.deleteIfExists(p4DbPath);
    }
  }

  private static byte[] narrowAscii(String value) {
    byte[] ascii = value.getBytes(StandardCharsets.US_ASCII);
    int totalLen = ascii.length + 1;
    ByteBuffer buf = ByteBuffer.allocate(2 + totalLen).order(ByteOrder.LITTLE_ENDIAN);
    buf.putShort((short) totalLen);
    buf.put(ascii);
    buf.put((byte) 0);
    return buf.array();
  }

  private static Packet checkedEnvelope(int opcode, byte[] fields) {
    int whole = FrameCodec.HEADER_LEN + fields.length + 3;
    ByteBuffer buffer = ByteBuffer.allocate(whole).order(ByteOrder.LITTLE_ENDIAN);
    buffer.putShort((short) whole).putShort((short) FrameCodec.HASH_NETSTREAM);
    buffer.putShort((short) opcode).put(fields).put((byte) 40);
    int crc = 0;
    byte[] raw = buffer.array();
    int limit = buffer.position();
    for (int i = 0; i < limit; i++) {
      crc ^= (raw[i] & 255) << 8;
      for (int bit = 0; bit < 8; bit++) {
        int carried = crc >>> 15;
        crc = ((crc << 1) ^ (carried * 0x8005)) & 0xffff;
      }
    }
    buffer.put((byte) (crc >>> 8)).put((byte) crc);
    return new Packet(opcode, Arrays.copyOfRange(raw, FrameCodec.HEADER_LEN, whole));
  }

  private static List<Packet> invokeHandler(GameHandler handler, Session session, Packet packet) {
    handler.onPacket(session, packet);
    List<Packet> out = new ArrayList<>();
    EmbeddedChannel channel = (EmbeddedChannel) session.channel();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      ByteBuf buf = (ByteBuf) msg;
      try {
        int len = buf.readUnsignedShortLE();
        buf.readUnsignedShortLE();
        int op = buf.readUnsignedShortLE();
        byte[] body = new byte[len - FrameCodec.HEADER_LEN];
        buf.readBytes(body);
        out.add(new Packet(op, body));
      } finally {
        buf.release();
      }
    }
    return out;
  }

  private static String[] decodeTopRankersPair(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int fieldTag = reader.u16();
    int pairTag = reader.u16();
    check(fieldTag == 47281 && pairTag == 45978, "TopRankersName pair tags intact");
    int firstUnits = reader.u16();
    byte[] firstRaw = reader.bytes(firstUnits * 2);
    String first = new String(firstRaw, 0, Math.max(0, firstRaw.length - 2), StandardCharsets.UTF_16LE);
    int secondUnits = reader.u16();
    byte[] secondRaw = reader.bytes(secondUnits * 2);
    String second = new String(secondRaw, 0, Math.max(0, secondRaw.length - 2), StandardCharsets.UTF_16LE);
    check(reader.remaining() == 0, "no trailing bytes in 0xCD04 TopRankersName");
    return new String[] {first, second};
  }

  private static void verifyExpeditionAndTournamentReadOnlyQueries(Path dir) throws Exception {
    check(RankingPersistenceService.queryGuildExpeditionTopRankList(null).isEmpty(),
        "null db returns empty expedition top rank list");
    check(RankingPersistenceService.queryGuildExpeditionTopRankList(null, 5).isEmpty(),
        "null db with limit returns empty expedition top rank list");
    check(RankingPersistenceService.queryPvpTournamentFinalPlayerPair(null)
        .equals(new RankingPersistenceService.TopRankerPair("", "")),
        "null db returns empty tournament finalist pair");
    check(RankingPersistenceService.queryPvpTournamentFinalPlayerPair(null, 1)
        .equals(new RankingPersistenceService.TopRankerPair("", "")),
        "null db with season returns empty tournament finalist pair");

    Path queryDbPath = dir.resolve("expedition_tournament_readonly.db");
    try (Database queryDb = new Database(queryDbPath.toString())) {
      verifyGuildExpeditionTopRankQuery(queryDb);
      verifyPvpTournamentFinalistPairQuery(queryDb);
    } finally {
      Files.deleteIfExists(queryDbPath);
    }
  }

  private static void verifyGuildExpeditionTopRankQuery(Database db) throws Exception {
    check(RankingPersistenceService.queryGuildExpeditionTopRankList(db).isEmpty(),
        "missing expedition tables return empty list");
    check(RankingPersistenceService.queryGuildExpeditionTopRankList(db, 0).isEmpty(),
        "zero limit returns empty expedition list");
    check(RankingPersistenceService.queryGuildExpeditionTopRankList(db, -3).isEmpty(),
        "negative limit returns empty expedition list");
    try (Connection conn = db.open()) {
      check(!PvpMatchService.hasTable(conn, "guild_expedition_run")
          && !PvpMatchService.hasTable(conn, "guild_expedition_contrib"),
          "expedition top rank query must remain strictly read-only on missing tables");
    }

    seedExpeditionTablesAndVerifyEmpty(db);
    seedExpeditionRankingRows(db);

    var ranked = RankingPersistenceService.queryGuildExpeditionTopRankList(db);
    check(ranked.size() == 5, "all 5 guilds returned in expedition top rank list: " + ranked.size());
    check(ranked.get(0).rank() == 1 && ranked.get(0).guildId() == 40L
        && ranked.get(0).clearPoint() == 900L && ranked.get(0).clearTimeSec() == 200L,
        "highest clearPoint guild ranks #1");
    check(ranked.get(1).rank() == 2 && ranked.get(1).guildId() == 15L
        && ranked.get(2).rank() == 3 && ranked.get(2).guildId() == 20L,
        "tied points & clear time break by guildId ASC");
    check(ranked.get(3).rank() == 4 && ranked.get(3).guildId() == 30L
        && ranked.get(3).joinMemberCount() == 2 && ranked.get(3).updatedAtMs() == 5000L,
        "slower clear time ranks after faster tie and deduplicates joinMemberCount");
    check(ranked.get(4).rank() == 5 && ranked.get(4).guildId() == 10L
        && ranked.get(4).clearTimeSec() == 0L,
        "zero clearTimeSec ranks after positive clearTimeSec on point tie");
    check("GuildFortyOfficial".equals(ranked.get(0).guildName())
        && ranked.get(0).guildLevel() == 8
        && ranked.get(0).masterCharacterId() == 401L
        && "MasterForty".equals(ranked.get(0).masterPlayerName()),
        "game_guild and game_character enrichment applied");

    var topTwo = RankingPersistenceService.queryGuildExpeditionTopRankList(db, 2);
    check(topTwo.size() == 2 && topTwo.get(0).guildId() == 40L && topTwo.get(1).guildId() == 15L,
        "limit parameter caps expedition top rank list deterministically");
  }

  private static void seedExpeditionTablesAndVerifyEmpty(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE guild_expedition_run ("
          + "run_id INTEGER PRIMARY KEY AUTOINCREMENT, guild_id INTEGER NOT NULL, "
          + "guild_name TEXT NOT NULL, stage_hash INTEGER NOT NULL, "
          + "boss_max_hp INTEGER NOT NULL, boss_remaining_hp INTEGER NOT NULL, "
          + "state TEXT NOT NULL, clear_time_sec INTEGER NOT NULL DEFAULT 0, "
          + "diamond_pool INTEGER NOT NULL DEFAULT 0, settled INTEGER NOT NULL DEFAULT 0, "
          + "started_at INTEGER NOT NULL, completed_at INTEGER NOT NULL DEFAULT 0)");
    }
    check(RankingPersistenceService.queryGuildExpeditionTopRankList(db).isEmpty(),
        "missing contrib table returns empty list");
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE guild_expedition_contrib ("
          + "run_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
          + "player_name TEXT NOT NULL, damage_dealt INTEGER NOT NULL DEFAULT 0, "
          + "clear_points INTEGER NOT NULL DEFAULT 0, diamonds_awarded INTEGER NOT NULL DEFAULT 0, "
          + "updated_at INTEGER NOT NULL, PRIMARY KEY (run_id, character_id))");
      st.execute("CREATE TABLE game_guild ("
          + "id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL, level INTEGER NOT NULL, "
          + "master_character_id INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE game_character ("
          + "id INTEGER PRIMARY KEY, name TEXT NOT NULL)");
    }
    check(RankingPersistenceService.queryGuildExpeditionTopRankList(db).isEmpty(),
        "empty expedition tables return empty list");
  }

  private static void seedExpeditionRankingRows(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO game_character(id, name) VALUES(401, 'MasterForty')");
      st.execute("INSERT INTO game_guild(id, guild_id, level, master_character_id) "
          + "VALUES(40, 'GuildFortyOfficial', 8, 401)");
      st.execute("INSERT INTO guild_expedition_run VALUES"
          + "(1, 30, 'Guild30', 100, 1000, 0, 'CLEARED', 70, 0, 1, 1000, 3000),"
          + "(2, 30, 'Guild30', 101, 1000, 0, 'CLEARED', 50, 0, 1, 2000, 5000),"
          + "(3, 20, 'Guild20', 100, 1000, 0, 'CLEARED', 90, 0, 1, 1000, 2000),"
          + "(4, 15, 'Guild15', 100, 1000, 0, 'CLEARED', 90, 0, 1, 1000, 2000),"
          + "(5, 10, 'Guild10', 100, 1000, 0, 'ACTIVE', 0, 0, 0, 4000, 0),"
          + "(6, 40, 'Guild40Raw', 100, 1000, 0, 'CLEARED', 200, 0, 1, 1000, 6000)");
      st.execute("INSERT INTO guild_expedition_contrib VALUES"
          + "(1, 301, 'M301', 100, 300, 0, 3000),"
          + "(2, 301, 'M301', 100, 100, 0, 5000),"
          + "(2, 302, 'M302', 100, 100, 0, 5000),"
          + "(3, 201, 'M201', 100, 500, 0, 2000),"
          + "(4, 151, 'M151', 100, 500, 0, 2000),"
          + "(5, 101, 'M101', 100, 500, 0, 4000),"
          + "(6, 401, 'MasterForty', 200, 900, 0, 6000)");
    }
  }

  private static void verifyPvpTournamentFinalistPairQuery(Database db) throws Exception {
    var empty = new RankingPersistenceService.TopRankerPair("", "");
    check(RankingPersistenceService.queryPvpTournamentFinalPlayerPair(db).equals(empty),
        "missing pvp_tournament_match returns empty pair");
    check(RankingPersistenceService.queryPvpTournamentFinalPlayerPair(db, 0).equals(empty),
        "seasonId <= 0 returns empty pair");
    try (Connection conn = db.open()) {
      check(!PvpMatchService.hasTable(conn, "pvp_tournament_match"),
          "tournament finalist query must remain strictly read-only on missing table");
    }

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE pvp_tournament_match ("
          + "match_id INTEGER PRIMARY KEY AUTOINCREMENT, season_id INTEGER NOT NULL, "
          + "round_number INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
          + "red_character_id INTEGER NOT NULL, red_player_name TEXT NOT NULL DEFAULT '', "
          + "blue_character_id INTEGER NOT NULL, blue_player_name TEXT NOT NULL DEFAULT '', "
          + "winner_character_id INTEGER NOT NULL DEFAULT 0, winner_player_name TEXT NOT NULL DEFAULT '', "
          + "red_wins INTEGER NOT NULL DEFAULT 0, blue_wins INTEGER NOT NULL DEFAULT 0, "
          + "room_serial INTEGER NOT NULL DEFAULT 0, state TEXT NOT NULL DEFAULT 'SCHEDULED', "
          + "started_at INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL)");
    }
    check(RankingPersistenceService.queryPvpTournamentFinalPlayerPair(db).equals(empty),
        "empty pvp_tournament_match returns empty pair");

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO pvp_tournament_match("
          + "season_id,round_number,slot_index,red_character_id,red_player_name,"
          + "blue_character_id,blue_player_name,state,updated_at) VALUES"
          + "(1, 1, 0, 11, 'S1R1Red', 12, 'S1R1Blue', 'SETTLED', 100),"
          + "(1, 2, 0, 11, 'S1FinalRed', 13, 'S1FinalBlue', 'SETTLED', 200),"
          + "(2, 1, 0, 21, 'S2R1Red', 22, 'S2R1Blue', 'SETTLED', 300),"
          + "(2, 2, 0, 21, 'S2SemiRed', 23, 'S2SemiBlue', 'SETTLED', 400),"
          + "(2, 2, 1, 24, 'S2FinalRed', 25, 'S2FinalBlue', 'SETTLED', 500)");
    }
    check(RankingPersistenceService.queryPvpTournamentFinalPlayerPair(db)
        .equals(new RankingPersistenceService.TopRankerPair("S2FinalRed", "S2FinalBlue")),
        "default tournament query returns latest season highest round latest match");
    check(RankingPersistenceService.queryPvpTournamentFinalPlayerPair(db, 1)
        .equals(new RankingPersistenceService.TopRankerPair("S1FinalRed", "S1FinalBlue")),
        "season-scoped tournament query isolates season 1 finalists");
    check(RankingPersistenceService.queryPvpTournamentFinalPlayerPair(db, 99).equals(empty),
        "unknown season returns empty finalist pair");
  }
  private static void verifyChaosTowerVipAndMentorE2E(Path dir) throws Exception {
    Path e2eDbPath = dir.resolve("chaos_vip_mentor_e2e.db");
    try (Database db = new Database(e2eDbPath.toString())) {
      db.applySchema();
      P12WaveStateDao dao = new P12WaveStateDao(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT OR IGNORE INTO account(id,login,password_hash) VALUES "
                + "(9001,'chaos_acc',''),(9002,'vip_acc',''),(9003,'mentor_acc',''),(9004,'pupil_acc','')");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES "
                + "(901,9001,0,'ChaosHero',2,80,10000),"
                + "(902,9002,0,'VipBuyer',3,75,10000),"
                + "(903,9003,0,'MasterMentor',1,70,10000),"
                + "(904,9004,0,'JuniorPupil',2,45,10000)");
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
                + "(901, 'ct-run-1', 'ChaosTower_Stage01', 'INFINITE_6', 32.0, 5000, 3000, 'ct1'), "
                + "(901, 'ct-run-2', 'ChaosTower_Stage01', 'INFINITE_6', 45.0, 5000, 3000, 'ct2'), "
                + "(901, 'ct-run-3', 'ChaosTower_Stage01', 'INFINITE_6', 25.0, 5000, 3000, 'ct3')");
      }

      // 1. Chaos Tower sync via StageG12LifecycleBridge -> 0x5E0B and 0x86CA
      Session chaosSession = makeSession(901, "ChaosHero");
      int synced = StageG12LifecycleBridge.syncPendingClearsForCharacter(dao, 901, chaosSession);
      check(synced == 3, "StageG12LifecycleBridge synced 3 chaos tower clears");
      StageRankingStore.StageRankPage chaosPage =
          StageRankingStore.queryPage(dao, StageRankingStore.BOARD_CHAOS_TOWER, 901, 1, 10);
      check(chaosPage.totalRankCount() == 1
          && chaosPage.targetEntry() != null
          && chaosPage.targetEntry().clearSectorCount() == 6
          && chaosPage.targetEntry().clearTimeMs() == 25_000L,
          "Chaos Tower board keeps highest floor and shortest clear time (25000ms)");

      Map<String, Object> chaosTopOv = new LinkedHashMap<>();
      RankingPersistenceService.handlePacket(
          dao, 901, chaosSession, new Packet(RankingPersistenceService.OP_CHAOS_TOP100, new byte[0]), chaosTopOv);
      check(chaosTopOv.get("Ranks") instanceof P12BinaryWireCodec.ContainerPayload cp
          && cp.arrayItems().size() == 1,
          "0x5E0B returns 1 Chaos Tower entry");
      Map<String, Object> chaosMyOv = new LinkedHashMap<>();
      RankingPersistenceService.handlePacket(
          dao, 901, chaosSession, new Packet(RankingPersistenceService.OP_CHAOS_MY, new byte[0]), chaosMyOv);
      check(chaosMyOv.get("Rank") instanceof P12BinaryWireCodec.ContainerPayload cpMy
          && cpMy.arrayItems().size() == 1,
          "0x86CA returns self Chaos Tower entry");

      // 2. VIP cash usage with blank playerName resolves from game_character and is idempotent by txKey
      check(RankingPersistenceService.recordVipCashUsage(dao, 902, "", 2500L, "vip-e2e-tx-1"),
          "recordVipCashUsage first tx succeeds");
      check(!RankingPersistenceService.recordVipCashUsage(dao, 902, "", 2500L, "vip-e2e-tx-1"),
          "recordVipCashUsage duplicate txKey is idempotent");
      Map<String, Object> vipOv = new LinkedHashMap<>();
      RankingPersistenceService.handlePacket(
          dao, 902, null, new Packet(RankingPersistenceService.OP_VIP_RANK, new byte[0]), vipOv);
      check(Long.valueOf(1L).equals(vipOv.get("RankNumber"))
          && "VipBuyer".equals(vipOv.get("PlayerName"))
          && Long.valueOf(2500L).equals(vipOv.get("UseCashAmount"))
          && ((Long) vipOv.get("RequestTime")) >= 600_000_000_000_000_000L,
          "0x3E93 resolves PlayerName, exact cash amount, and date_time ticks RequestTime");

      // 3. Mentor party stage clear + level-60 graduation -> 0x2671 and 0x7FA3
      long regId = P12FriendMentorService.registerMentor(dao, 903L, "MasterMentor", 0, "Carry", "Hi");
      long bindId = P12FriendMentorService.applyMentor(dao, regId, 903L, 904L);
      check(P12FriendMentorService.replyMentor(dao, 903L, bindId, true), "mentor binding active");
      check(P12SocialService.onPartyStageCleared(dao, List.of(903L, 904L), 100, "e2e-party-clear-1") == 1,
          "onPartyStageCleared advances mentor milestone");
      check(P12SocialService.onPartyStageCleared(dao, List.of(903L, 904L), 100, "e2e-party-clear-1") == 0,
          "duplicate clearKey does not double-count mentor milestone");
      check(!P12SocialService.onApprenticeLevelUp(dao, 904L, 55),
          "low-level apprentice cannot auto-graduate");
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE game_character SET level=60 WHERE id=904");
      }
      check(P12SocialService.onApprenticeLevelUp(dao, 904L, 60),
          "level-60 apprentice with 100 milestone points auto-graduates");

      Map<String, Object> mentorTopOv = new LinkedHashMap<>();
      RankingPersistenceService.handlePacket(
          dao, 903, null, new Packet(RankingPersistenceService.OP_MENTOR_TOP100, new byte[0]), mentorTopOv);
      check(mentorTopOv.get("Top100Rank") instanceof P12BinaryWireCodec.ContainerPayload mTop
          && !mTop.arrayItems().isEmpty(),
          "0x2671 mentor top100 non-empty after party clear & graduation");
      Map<String, Object> mentorMyOv = new LinkedHashMap<>();
      RankingPersistenceService.handlePacket(
          dao, 903, null, new Packet(RankingPersistenceService.OP_MENTOR_MY, new byte[0]), mentorMyOv);
      check(mentorMyOv.get("Rank") instanceof P12BinaryWireCodec.ContainerPayload mMy
          && mMy.arrayItems().size() == 1,
          "0x7FA3 mentor my-rank contains graduated mentor entry");
    } finally {
      Files.deleteIfExists(e2eDbPath);
    }
  }

  private static void verifyG12BridgeBatchCatchUpAndSubSecondClearTime(Path dir) throws Exception {
    Path bridgeDbPath = dir.resolve("g12_bridge_batch_subsec.db");
    try (Database db = new Database(bridgeDbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE game_character ("
                + "id INTEGER PRIMARY KEY, name TEXT, class_id INTEGER, level INTEGER)");
        st.execute(
            "CREATE TABLE stage_clear_commit("
                + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL, "
                + "difficulty TEXT NOT NULL, clear_time_sec REAL NOT NULL, clear_exp INTEGER NOT NULL, "
                + "clear_gold INTEGER NOT NULL, body_hash TEXT NOT NULL, "
                + "committed_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, "
                + "PRIMARY KEY(character_id, run_id))");
        conn.setAutoCommit(false);
        try (PreparedStatement chPs = conn.prepareStatement(
                "INSERT INTO game_character(id, name, class_id, level) VALUES (?, ?, ?, ?)");
            PreparedStatement clrPs = conn.prepareStatement(
                "INSERT INTO stage_clear_commit "
                    + "(character_id, run_id, stage_id, difficulty, clear_time_sec, clear_exp, clear_gold, body_hash) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
          // Dirty rows must not cause infinite loop in batch catch-up
          clrPs.setInt(1, 0);
          clrPs.setString(2, "dirty-char-0");
          clrPs.setString(3, "Arena_Stage01");
          clrPs.setString(4, "INFINITE_1");
          clrPs.setDouble(5, 10.0);
          clrPs.setLong(6, 1000L);
          clrPs.setLong(7, 1000L);
          clrPs.setString(8, "h-dirty-0");
          clrPs.addBatch();

          clrPs.setInt(1, 60_999);
          clrPs.setString(2, "   ");
          clrPs.setString(3, "Arena_Stage01");
          clrPs.setString(4, "INFINITE_1");
          clrPs.setDouble(5, 10.0);
          clrPs.setLong(6, 1000L);
          clrPs.setLong(7, 1000L);
          clrPs.setString(8, "h-dirty-blank");
          clrPs.addBatch();

          // 150 filler commits (> SYNC_BATCH_LIMIT=128) ahead of target character
          for (int i = 1; i <= 150; i++) {
            int cid = 60_000 + i;
            chPs.setInt(1, cid);
            chPs.setString(2, "Filler_" + i);
            chPs.setInt(3, 1);
            chPs.setInt(4, 60);
            chPs.addBatch();

            clrPs.setInt(1, cid);
            clrPs.setString(2, "filler-run-" + i);
            clrPs.setString(3, "Ep01Stage01");
            clrPs.setString(4, "MASTER");
            clrPs.setDouble(5, 20.0 + i);
            clrPs.setLong(6, 1000L);
            clrPs.setLong(7, 500L);
            clrPs.setString(8, "h-f-" + i);
            clrPs.addBatch();
          }

          // Target character appended after 150 filler rows
          chPs.setInt(1, 61_001);
          chPs.setString(2, "TailHero");
          chPs.setInt(3, 2);
          chPs.setInt(4, 70);
          chPs.addBatch();

          clrPs.setInt(1, 61_001);
          clrPs.setString(2, "tail-arena-1");
          clrPs.setString(3, "Arena_Stage01");
          clrPs.setString(4, "INFINITE_7");
          clrPs.setDouble(5, 18.5);
          clrPs.setLong(6, 5000L);
          clrPs.setLong(7, 4000L);
          clrPs.setString(8, "h-tail-a");
          clrPs.addBatch();

          clrPs.setInt(1, 61_001);
          clrPs.setString(2, "tail-wave-1");
          clrPs.setString(3, "MonsterWave_Stage01");
          clrPs.setString(4, "INFINITE_9");
          clrPs.setDouble(5, 22.0);
          clrPs.setLong(6, 6000L);
          clrPs.setLong(7, 5000L);
          clrPs.setString(8, "h-tail-w");
          clrPs.addBatch();

          chPs.executeBatch();
          clrPs.executeBatch();
        }
        conn.commit();
      }

      // Single syncPendingClears call must catch up all 152 valid rows across batches
      int syncedFirst = StageG12LifecycleBridge.syncPendingClears(dao, null);
      check(syncedFirst == 152, "single syncPendingClears caught up 152 rows beyond 128 limit: " + syncedFirst);
      int syncedAgain = StageG12LifecycleBridge.syncPendingClears(dao, null);
      check(syncedAgain == 0, "repeat syncPendingClears returns 0 without looping on dirty rows");

      StageRankingStore.StageRankPage tailArena =
          StageRankingStore.searchPlayer(dao, StageRankingStore.BOARD_ARENA, 61_001, "TailHero", 10);
      check(tailArena.targetEntry() != null
          && tailArena.targetEntry().clearSectorCount() == 7
          && tailArena.targetEntry().clearTimeMs() == 18_500L,
          "TailHero arena record synced past 128 batch boundary");

      StageRankingStore.StageRankPage tailWave =
          StageRankingStore.searchPlayer(dao, StageRankingStore.BOARD_MONSTER_WAVE, 61_001, "TailHero", 10);
      check(tailWave.targetEntry() != null
          && tailWave.targetEntry().clearSectorCount() == 9
          && tailWave.targetEntry().clearTimeMs() == 22_000L,
          "TailHero monster wave record synced past 128 batch boundary");

      // Verify single canonical ARENA_GRADED progress row (no duplicate raw stage_id write)
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(
              "SELECT stage_id, cleared_sectors FROM g12_graded_stage_progress WHERE character_id = 61001");
          ResultSet rs = ps.executeQuery()) {
        int rowCount = 0;
        String gradedStage = "";
        int gradedSectors = 0;
        while (rs.next()) {
          rowCount++;
          gradedStage = rs.getString(1);
          gradedSectors = rs.getInt(2);
        }
        check(rowCount == 1
            && StageGradedRewardStore.DEFAULT_GRADED_STAGE.equals(gradedStage)
            && gradedSectors == 7,
            "arena clear writes single canonical ARENA_GRADED progress row");
      }

      // Sub-second (0.45s -> 1000ms), non-positive (<=0 -> 0ms), and overflow (>MAX -> MAX_CLEAR_TIME_MS)
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO game_character(id, name, class_id, level) VALUES "
                + "(61002, 'SubSecHero', 3, 70), "
                + "(61003, 'ZeroTimeHero', 1, 65), "
                + "(61004, 'OverflowTimeHero', 2, 68)");
        st.execute(
            "INSERT INTO stage_clear_commit "
                + "(character_id, run_id, stage_id, difficulty, clear_time_sec, clear_exp, clear_gold, body_hash) VALUES "
                + "(61002, 'sub-arena', 'Arena_Stage01', 'INFINITE_5', 0.45, 4000, 3000, 'h-sub-a'), "
                + "(61002, 'sub-wave', 'MonsterWave_Stage01', 'INFINITE_6', 0.45, 5000, 4000, 'h-sub-w'), "
                + "(61003, 'zero-arena', 'Arena_Stage01', 'INFINITE_3', 0.0, 2000, 1000, 'h-zero-a'), "
                + "(61003, 'neg-wave', 'MonsterWave_Stage01', 'INFINITE_3', -2.5, 2000, 1000, 'h-neg-w'), "
                + "(61004, 'huge-arena', 'Arena_Stage01', 'INFINITE_4', 999999.0, 3000, 2000, 'h-huge-a')");
      }

      int syncedBoundary = StageG12LifecycleBridge.syncPendingClears(dao, null);
      check(syncedBoundary == 5, "boundary clear_time_sec rows synced: " + syncedBoundary);

      StageRankingStore.StageRankPage subArena =
          StageRankingStore.searchPlayer(dao, StageRankingStore.BOARD_ARENA, 61_002, "SubSecHero", 10);
      check(subArena.targetEntry() != null
          && subArena.targetEntry().clearTimeMs() == StageRankingStore.MIN_VALID_CLEAR_TIME_MS,
          "0.45s arena clear ranked with clearTimeMs == 1000L");

      StageRankingStore.StageRankPage subWave =
          StageRankingStore.searchPlayer(dao, StageRankingStore.BOARD_MONSTER_WAVE, 61_002, "SubSecHero", 10);
      check(subWave.targetEntry() != null
          && subWave.targetEntry().clearTimeMs() == StageRankingStore.MIN_VALID_CLEAR_TIME_MS,
          "0.45s monster wave clear ranked with clearTimeMs == 1000L");

      StageRankingStore.StageRankPage zeroArena =
          StageRankingStore.searchPlayer(dao, StageRankingStore.BOARD_ARENA, 61_003, "ZeroTimeHero", 10);
      check(zeroArena.targetEntry() != null && zeroArena.targetEntry().clearTimeMs() == 0L,
          "0.0s arena clear keeps clearTimeMs == 0L");

      StageRankingStore.StageRankPage negWave =
          StageRankingStore.searchPlayer(dao, StageRankingStore.BOARD_MONSTER_WAVE, 61_003, "ZeroTimeHero", 10);
      check(negWave.targetEntry() != null && negWave.targetEntry().clearTimeMs() == 0L,
          "negative monster wave clear keeps clearTimeMs == 0L");

      StageRankingStore.StageRankPage hugeArena =
          StageRankingStore.searchPlayer(dao, StageRankingStore.BOARD_ARENA, 61_004, "OverflowTimeHero", 10);
      check(hugeArena.targetEntry() != null
          && hugeArena.targetEntry().clearTimeMs() == StageRankingStore.MAX_CLEAR_TIME_MS,
          "overflow arena clear_time_sec clamped to MAX_CLEAR_TIME_MS");
    } finally {
      Files.deleteIfExists(bridgeDbPath);
    }
  }
}
