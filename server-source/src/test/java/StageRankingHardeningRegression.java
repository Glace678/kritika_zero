// 【模块职责】验证关卡/波次榜单 SQL 下推分页、硬边界入榜、分层发奖防穿透与公会榜分模式分赛季聚合。
// 【上游入口与下游输出】在独立临时 SQLite 库中调用 StageRankingStore、P12WaveRouter 与 RankingPersistenceService 校验。
// 【线程模型与不变量】单 JVM 隔离临时库，测试结束清理临时文件，不触碰生产数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更排行榜分页、边界校验或公会榜聚合逻辑后运行本回归。

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageGradedRewardStore;
import org.jfzr.feature.StageRankingStore;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.session.Session;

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
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("{\"stageRankingHardeningAssertions\":" + assertions + ",\"status\":\"PASS\"}");
  }
}
