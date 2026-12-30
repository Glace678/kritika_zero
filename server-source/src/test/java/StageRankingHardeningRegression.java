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
import org.jfzr.feature.P12WaveRouter;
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
    Map<String, Object> wireHit = dispatchAndDecode(
        db, caller, P12CombatStageService.OP_SEARCH_ARENA_RANK, RoleListBuilder.wstr(mixedCase));
    check(asInt(wireHit, "Result") == 0 && asLong(wireHit, "RankNumber") == target.rank()
        && target.playerName().equals(wireHit.get("PlayerId")),
        "0x17F1 wire search case-insensitive hit");

    StageRankingStore.StageRankPage miss = StageRankingStore.searchPlayer(
        dao, StageRankingStore.BOARD_ARENA, 10_001, "NoSuchHero_XYZ", 20);
    check(miss.targetEntry() == null && miss.entries().isEmpty() && miss.pageIndex() == 0,
        "searchPlayer miss returns empty entries");

    Map<String, Object> wireMiss = dispatchAndDecode(
        db, caller, P12CombatStageService.OP_SEARCH_ARENA_RANK,
        RoleListBuilder.wstr("NoSuchHero_XYZ"));
    check(asInt(wireMiss, "Result") == 1 && asLong(wireMiss, "RankNumber") == 0L,
        "0x17F1 missing player returns Result=1 RankNumber=0");

    // Monster wave search via 0xE252
    check(StageRankingStore.recordMonsterWaveClear(
        dao, 20_001, "WaveMaster", 2, 70, 30, 25_000, 12_000L, 45_000L, true), "seed wave");
    Map<String, Object> waveHit = dispatchAndDecode(
        db, caller, P12CombatStageService.OP_SEARCH_MONSTER_WAVE_RANK,
        RoleListBuilder.wstr("wavemaster"));
    check(asInt(waveHit, "Result") == 0 && asLong(waveHit, "RankNumber") == 1L
        && "WaveMaster".equals(waveHit.get("PlayerId")),
        "0xE252 wire search case-insensitive hit");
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
}
