// 【模块职责】管理副本层数与怪物波次的持久化成绩表、实时排序、并列计算、分页和玩家检索。
// 【上游入口与下游输出】StageVisitRequests 委派 0x17F1/0xF27F/0xC215/0xE252/0x282D/0x8212；读写 g12_stage_wave_rank。
// 【线程模型与不变量】写入经 P12WaveStateDao.runAtomic 仅保留更优成绩；空库与未上榜严格返回 RankNumber=0。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更排序或并列规则后运行 LoopG12StageRankingEventRegression 与 P12AllWavesRegression。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.session.Session;

public final class StageRankingStore {
  public static final String BOARD_ARENA = "ARENA";
  public static final String BOARD_MONSTER_WAVE = "MONSTER_WAVE";
  public static final String BOARD_CHAOS_TOWER = "CHAOS_TOWER";
  public static final int DEFAULT_PAGE_SIZE = 10;
  public static final int MAX_PAGE_SIZE = 100;
  public static final int MAX_CLEAR_SECTORS = 10_000;
  public static final int MAX_SCORE_POINT = 1_000_000_000;
  public static final long MIN_VALID_CLEAR_TIME_MS = 1_000L;
  public static final long MAX_CLEAR_TIME_MS = 86_400_000L;
  public static final long MAX_DPS = 1_000_000_000_000L;
  public static final int MAX_LEVEL = 200;
  public static final int MAX_CLASS_TYPE = 100;
  public static final int MAX_PLAYER_NAME_LEN = 64;

  private static final String PERFORMANCE_ORDER_SQL =
      "clear_sector_count DESC, score_point DESC, "
          + "CASE WHEN clear_time_ms > 0 THEN 0 ELSE 1 END ASC, "
          + "CASE WHEN clear_time_ms > 0 THEN clear_time_ms ELSE 0 END ASC, dps DESC";

  private static final String PAGE_QUERY_SQL =
      "SELECT rank_num, character_id, player_name, class_type, level, clear_sector_count, "
          + "score_point, clear_time_ms, dps, is_overcome, updated_at FROM ("
          + "SELECT RANK() OVER (ORDER BY " + PERFORMANCE_ORDER_SQL + ") AS rank_num, "
          + "character_id, player_name, class_type, level, clear_sector_count, "
          + "score_point, clear_time_ms, dps, is_overcome, updated_at "
          + "FROM g12_stage_wave_rank WHERE board_type = ?) "
          + "ORDER BY " + PERFORMANCE_ORDER_SQL + ", character_id ASC LIMIT ? OFFSET ?";
  public static final int ARENA_RANK_ELEM_TYPE16 = 26330;
  public static final int MONSTER_WAVE_RANK_ELEM_TYPE16 = 12713;
  public static final int CHAOS_TOWER_RANK_ELEM_TYPE16 =
      OpcodeHash.hash16("Apple::ChaosTowerRankInfo");

  private static final String CREATE_TABLE_SQL =
      "CREATE TABLE IF NOT EXISTS g12_stage_wave_rank ("
          + "board_type TEXT NOT NULL, "
          + "character_id INTEGER NOT NULL, "
          + "player_name TEXT NOT NULL DEFAULT '', "
          + "class_type INTEGER NOT NULL DEFAULT 0, "
          + "level INTEGER NOT NULL DEFAULT 1, "
          + "clear_sector_count INTEGER NOT NULL DEFAULT 0, "
          + "score_point INTEGER NOT NULL DEFAULT 0, "
          + "clear_time_ms INTEGER NOT NULL DEFAULT 0, "
          + "dps INTEGER NOT NULL DEFAULT 0, "
          + "is_overcome INTEGER NOT NULL DEFAULT 0, "
          + "updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY (board_type, character_id))";

  private static final String CREATE_INDEX_SQL =
      "CREATE INDEX IF NOT EXISTS idx_g12_stage_wave_rank_board "
          + "ON g12_stage_wave_rank (board_type, clear_sector_count DESC, score_point DESC, "
          + "clear_time_ms ASC, dps DESC, character_id ASC)";

  private static final String CREATE_NAME_INDEX_SQL =
      "CREATE INDEX IF NOT EXISTS idx_g12_stage_wave_rank_name "
          + "ON g12_stage_wave_rank (board_type, player_name COLLATE NOCASE)";

  private StageRankingStore() {}

  private record RankPosition(int rank, int matchIndex) {}

  public record StageRankEntry(
      int rank,
      String boardType,
      int characterId,
      String playerName,
      int classType,
      int level,
      int clearSectorCount,
      int scorePoint,
      long clearTimeMs,
      long dps,
      boolean overcome,
      long updatedAt) {}

  public enum RecordOutcome {
    RECORDED,
    SKIPPED_NOT_BETTER,
    SKIPPED_INVALID,
    WRITE_FAILED
  }

  public record StageRankPage(
      int totalRankCount,
      int pageIndex,
      int pageCount,
      List<StageRankEntry> entries,
      StageRankEntry targetEntry,
      boolean targetIsSelf) {}

  public static boolean supportsStageRank(int opcode) {
    return opcode == P12CombatStageService.OP_SEARCH_ARENA_RANK
        || opcode == P12CombatStageService.OP_REQUEST_ARENA_RANK
        || opcode == P12CombatStageService.OP_MONSTER_WAVE_RANK
        || opcode == P12CombatStageService.OP_SEARCH_MONSTER_WAVE_RANK;
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(CREATE_TABLE_SQL);
      stmt.execute(CREATE_INDEX_SQL);
      stmt.execute(CREATE_NAME_INDEX_SQL);
    }
  }

  public static void ensureSchemaCommitted(P12WaveStateDao dao) {
    if (dao == null) {
      return;
    }
    dao.runAtomic(
        true,
        conn -> {
          ensureSchema(conn);
          return null;
        });
  }

  public static boolean recordArenaClear(
      P12WaveStateDao dao, int characterId, String playerName, int classType, int level,
      int clearSectorCount, int scorePoint, long clearTimeMs, long dps, boolean overcome) {
    return recordArenaClearOutcome(
        dao, characterId, playerName, classType, level,
        clearSectorCount, scorePoint, clearTimeMs, dps, overcome) == RecordOutcome.RECORDED;
  }

  public static RecordOutcome recordArenaClearOutcome(
      P12WaveStateDao dao, int characterId, String playerName, int classType, int level,
      int clearSectorCount, int scorePoint, long clearTimeMs, long dps, boolean overcome) {
    return recordClearOutcome(
        dao, BOARD_ARENA, characterId, playerName, classType, level,
        clearSectorCount, scorePoint, clearTimeMs, dps, overcome);
  }

  public static boolean recordMonsterWaveClear(
      P12WaveStateDao dao, int characterId, String playerName, int classType, int level,
      int waveCount, int scorePoint, long clearTimeMs, long dps, boolean overcome) {
    return recordMonsterWaveClearOutcome(
        dao, characterId, playerName, classType, level,
        waveCount, scorePoint, clearTimeMs, dps, overcome) == RecordOutcome.RECORDED;
  }

  public static RecordOutcome recordMonsterWaveClearOutcome(
      P12WaveStateDao dao, int characterId, String playerName, int classType, int level,
      int waveCount, int scorePoint, long clearTimeMs, long dps, boolean overcome) {
    return recordClearOutcome(
        dao, BOARD_MONSTER_WAVE, characterId, playerName, classType, level,
        waveCount, scorePoint, clearTimeMs, dps, overcome);
  }

  public static boolean recordChaosTowerClear(
      P12WaveStateDao dao, int characterId, String playerName, int classType, int level,
      int highestFloor, int scorePoint, long clearTimeMs, long dps, boolean overcome) {
    return recordClearOutcome(
        dao, BOARD_CHAOS_TOWER, characterId, playerName, classType, level,
        highestFloor, scorePoint, clearTimeMs, dps, overcome) == RecordOutcome.RECORDED;
  }

  public static byte[] encodeChaosTowerEntry(StageRankEntry entry) {
    return new PacketWriter()
        .u32(entry.rank())
        .u64(entry.characterId())
        .bytes(RoleListBuilder.wstr(entry.playerName()))
        .u32(entry.classType())
        .u32(entry.level())
        .u32(entry.clearSectorCount())
        .u64(entry.clearTimeMs())
        .toByteArray();
  }

  public static RecordOutcome recordClearInTx(
      Connection conn, String boardType, int characterId, String playerName, int classType,
      int level, int clearSectorCount, int scorePoint, long clearTimeMs, long dps,
      boolean overcome, long now) throws SQLException {
    String safeName = validateRecordInput(
        boardType, characterId, playerName, classType, level,
        clearSectorCount, scorePoint, clearTimeMs, dps);
    if (conn == null || safeName == null) {
      return RecordOutcome.SKIPPED_INVALID;
    }
    StageRankEntry current = loadSingleRow(conn, boardType, characterId);
    if (current != null
        && !isBetterRecord(clearSectorCount, scorePoint, clearTimeMs, dps, current)) {
      return RecordOutcome.SKIPPED_NOT_BETTER;
    }
    int updated = upsertRow(
        conn, boardType, characterId, safeName, classType, level,
        clearSectorCount, scorePoint, clearTimeMs, dps, overcome, now);
    return updated > 0 ? RecordOutcome.RECORDED : RecordOutcome.WRITE_FAILED;
  }

  private static RecordOutcome recordClearOutcome(
      P12WaveStateDao dao, String boardType, int characterId, String playerName, int classType,
      int level, int clearSectorCount, int scorePoint, long clearTimeMs, long dps, boolean overcome) {
    String safeName = validateRecordInput(
        boardType, characterId, playerName, classType, level,
        clearSectorCount, scorePoint, clearTimeMs, dps);
    if (dao == null || safeName == null) {
      return RecordOutcome.SKIPPED_INVALID;
    }
    long now = System.currentTimeMillis();
    ensureSchemaCommitted(dao);
    return dao.runAtomic(
        true,
        conn ->
            recordClearInTx(
                conn, boardType, characterId, safeName, classType, level,
                clearSectorCount, scorePoint, clearTimeMs, dps, overcome, now));
  }

  private static String validateRecordInput(
      String boardType, int characterId, String playerName, int classType, int level,
      int clearSectorCount, int scorePoint, long clearTimeMs, long dps) {
    if (boardType == null || boardType.isBlank() || characterId <= 0
        || clearSectorCount < 0 || clearSectorCount > MAX_CLEAR_SECTORS
        || scorePoint < 0 || scorePoint > MAX_SCORE_POINT
        || clearTimeMs < 0L
        || (clearTimeMs > 0L && clearTimeMs < MIN_VALID_CLEAR_TIME_MS)
        || clearTimeMs > MAX_CLEAR_TIME_MS
        || dps < 0L || dps > MAX_DPS
        || level < 1 || level > MAX_LEVEL
        || classType < 0 || classType > MAX_CLASS_TYPE) {
      return null;
    }
    if (clearSectorCount == 0 && scorePoint == 0) {
      return null;
    }
    String safeName = playerName == null ? "" : playerName.trim();
    return safeName.length() > MAX_PLAYER_NAME_LEN ? null : safeName;
  }

  private static boolean isBetterRecord(
      int sectors, int point, long clearTimeMs, long dps, StageRankEntry current) {
    if (sectors != current.clearSectorCount()) {
      return sectors > current.clearSectorCount();
    }
    if (point != current.scorePoint()) {
      return point > current.scorePoint();
    }
    int timeCmp = compareClearTime(clearTimeMs, current.clearTimeMs());
    if (timeCmp != 0) {
      return timeCmp < 0;
    }
    return dps > current.dps();
  }

  private static int upsertRow(
      Connection conn, String boardType, int characterId, String playerName, int classType,
      int level, int sectors, int point, long clearTimeMs, long dps, boolean overcome, long now)
      throws SQLException {
    String sql =
        "INSERT INTO g12_stage_wave_rank (board_type, character_id, player_name, class_type, "
            + "level, clear_sector_count, score_point, clear_time_ms, dps, is_overcome, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT(board_type, character_id) DO UPDATE SET "
            + "player_name = excluded.player_name, class_type = excluded.class_type, "
            + "level = excluded.level, clear_sector_count = excluded.clear_sector_count, "
            + "score_point = excluded.score_point, clear_time_ms = excluded.clear_time_ms, "
            + "dps = excluded.dps, is_overcome = excluded.is_overcome, updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, boardType);
      ps.setInt(2, characterId);
      ps.setString(3, playerName);
      ps.setInt(4, classType);
      ps.setInt(5, level);
      ps.setInt(6, sectors);
      ps.setInt(7, point);
      ps.setLong(8, clearTimeMs);
      ps.setLong(9, dps);
      ps.setInt(10, overcome ? 1 : 0);
      ps.setLong(11, now);
      return ps.executeUpdate();
    }
  }

  public static List<StageRankEntry> loadRankedBoard(P12WaveStateDao dao, String boardType) {
    if (dao == null || boardType == null || boardType.isBlank()) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!hasRankTable(conn)) {
        return List.of();
      }
      return readSortedRankedRows(conn, boardType);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load stage rank board " + boardType, failure);
    }
  }

  @FunctionalInterface
  private interface SqlReadWork<T> {
    T execute(Connection conn) throws SQLException;
  }

  private static <T> T runReadSnapshot(P12WaveStateDao dao, SqlReadWork<T> work, String label) {
    try (Connection conn = dao.database().open()) {
      try (Statement tx = conn.createStatement()) {
        tx.execute("BEGIN DEFERRED");
      }
      try {
        T result = work.execute(conn);
        try (Statement tx = conn.createStatement()) {
          tx.execute("COMMIT");
        }
        return result;
      } catch (SQLException | RuntimeException failure) {
        try (Statement tx = conn.createStatement()) {
          tx.execute("ROLLBACK");
        } catch (SQLException suppressed) {
          failure.addSuppressed(suppressed);
        }
        throw failure;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to " + label, failure);
    }
  }

  public static StageRankPage queryPage(
      P12WaveStateDao dao, String boardType, int characterId, int requestedPage, int requestedSize) {
    int pageSize = clampPageSize(requestedSize);
    if (dao == null || boardType == null || boardType.isBlank()) {
      return new StageRankPage(0, 0, 0, List.of(), null, false);
    }
    return runReadSnapshot(
        dao,
        conn -> {
          if (!hasRankTable(conn)) {
            return new StageRankPage(0, 0, 0, List.of(), null, false);
          }
          int total = countBoardRows(conn, boardType);
          if (total == 0) {
            return new StageRankPage(0, 0, 0, List.of(), null, false);
          }
          int pageCount = (total + pageSize - 1) / pageSize;
          int pageIndex = Math.clamp(requestedPage <= 0 ? 1 : requestedPage, 1, pageCount);
          int offset = (pageIndex - 1) * pageSize;
          List<StageRankEntry> entries = readRankedPage(conn, boardType, pageSize, offset);
          StageRankEntry mine = loadRankedSelf(conn, boardType, characterId);
          return new StageRankPage(total, pageIndex, pageCount, entries, mine, mine != null);
        },
        "query stage rank page " + boardType);
  }

  public static StageRankPage searchPlayer(
      P12WaveStateDao dao, String boardType, int characterId, String targetPlayerName, int requestedSize) {
    int pageSize = clampPageSize(requestedSize);
    if (dao == null || boardType == null || boardType.isBlank()) {
      return new StageRankPage(0, 0, 0, List.of(), null, false);
    }
    return runReadSnapshot(
        dao,
        conn -> {
          if (!hasRankTable(conn)) {
            return new StageRankPage(0, 0, 0, List.of(), null, false);
          }
          int total = countBoardRows(conn, boardType);
          if (total == 0) {
            return new StageRankPage(0, 0, 0, List.of(), null, false);
          }
          int pageCount = (total + pageSize - 1) / pageSize;
          StageRankEntry target = loadSearchTarget(conn, boardType, characterId, targetPlayerName);
          if (target == null) {
            return new StageRankPage(total, 0, pageCount, List.of(), null, false);
          }
          RankPosition position = queryRankPosition(conn, boardType, target);
          int pageIndex = (position.matchIndex() / pageSize) + 1;
          int offset = (pageIndex - 1) * pageSize;
          List<StageRankEntry> entries = readRankedPage(conn, boardType, pageSize, offset);
          StageRankEntry matched = withRank(target, position.rank());
          boolean isSelf = matched.characterId() == characterId;
          return new StageRankPage(total, pageIndex, pageCount, entries, matched, isSelf);
        },
        "search stage rank " + boardType);
  }

  static void handleStageRank(
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (dao == null || overrides == null) {
      return;
    }
    boolean isMonsterWave =
        opcode == P12CombatStageService.OP_MONSTER_WAVE_RANK
            || opcode == P12CombatStageService.OP_SEARCH_MONSTER_WAVE_RANK;
    boolean isSearch =
        opcode == P12CombatStageService.OP_SEARCH_ARENA_RANK
            || opcode == P12CombatStageService.OP_SEARCH_MONSTER_WAVE_RANK;
    String boardType = isMonsterWave ? BOARD_MONSTER_WAVE : BOARD_ARENA;
    byte[] body = packet == null || packet.body() == null ? new byte[0] : packet.body();
    if (isSearch) {
      String targetName = P12WireDecoders.tryReadWideStringAt(body, 0).trim();
      StageRankPage page = searchPlayer(dao, boardType, characterId, targetName, DEFAULT_PAGE_SIZE);
      writeSearchRankOverrides(overrides, page, isMonsterWave, !targetName.isEmpty());
      return;
    }
    StageRankPage page = resolveListPage(dao, boardType, characterId, body);
    writeListRankOverrides(overrides, page, isMonsterWave);
  }

  static void handleArenaInfo(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    StageRankEntry arena = findArenaEntry(dao, characterId);
    int clearedFloor = arena != null ? arena.clearSectorCount() : 0;
    long clearTimeSec = arena != null && arena.clearTimeMs() > 0L ? Math.max(1L, arena.clearTimeMs() / 1000L) : 0L;
    int claimedTier = StageGradedRewardStore.maxClaimedGradedTier(
        dao, characterId, StageGradedRewardStore.DEFAULT_GRADED_STAGE);
    overrides.put("LastSectorClearTime", clearTimeSec);
    overrides.put("ClearFloorNumber", (long) clearedFloor);
    overrides.put("StartedFloorNumber", clearedFloor > 0 ? 1L : 0L);
    overrides.put("OneTimeRewardSectorWhenStarted", (long) claimedTier);
    overrides.put("OneTimeRewardSector", (long) claimedTier);
    overrides.put("NeedNewArenaInfo", clearedFloor == 0);
  }

  static void handleArenaClearCount(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    int clears = dao == null || characterId <= 0
        ? 0
        : Math.max(0, dao.loadProgressionLevel(characterId, "arena_clear_count", 0));
    overrides.put("ClearCount", (long) clears);
  }

  static int loadArenaClearedSectors(Connection conn, int characterId) throws SQLException {
    if (!hasRankTable(conn)) {
      return 0;
    }
    StageRankEntry entry = loadSingleRow(conn, BOARD_ARENA, characterId);
    return entry == null ? 0 : entry.clearSectorCount();
  }

  private static StageRankEntry findArenaEntry(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return null;
    }
    try (Connection conn = dao.database().open()) {
      if (!hasRankTable(conn)) {
        return null;
      }
      return loadSingleRow(conn, BOARD_ARENA, characterId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load arena info for character " + characterId, failure);
    }
  }

  private static StageRankPage resolveListPage(
      P12WaveStateDao dao, String boardType, int characterId, byte[] body) {
    int requestedPage = body.length >= 4 ? P12WireDecoders.readIntAt(body, 0) : 1;
    int requestedSize = body.length >= 8 ? P12WireDecoders.readIntAt(body, 4) : DEFAULT_PAGE_SIZE;
    return queryPage(dao, boardType, characterId, requestedPage, requestedSize);
  }

  private static void writeSearchRankOverrides(
      Map<String, Object> overrides,
      StageRankPage page,
      boolean isMonsterWave,
      boolean hasExplicitQuery) {
    StageRankEntry target = page.targetEntry();
    boolean explicitSearchMiss = hasExplicitQuery && target == null;
    overrides.put("Result", explicitSearchMiss ? 1 : 0);
    writeRankEntryFields(overrides, target, page.totalRankCount(), isMonsterWave);
  }

  private static void writeListRankOverrides(
      Map<String, Object> overrides, StageRankPage page, boolean isMonsterWave) {
    StageRankEntry target = page.targetEntry();
    overrides.put("Result", 0);
    overrides.put("TotalRankCount", (long) page.totalRankCount());
    overrides.put("PageIndex", (long) page.pageIndex());
    overrides.put("PageCount", (long) page.pageCount());
    writeRankEntryFields(overrides, target, page.totalRankCount(), isMonsterWave);
    overrides.put("IsMyRank", page.targetIsSelf());
    if (!page.entries().isEmpty()) {
      overrides.put("Top100RankList", encodeRankList(page, isMonsterWave));
    }
  }

  private static void writeRankEntryFields(
      Map<String, Object> overrides, StageRankEntry target, int totalRankCount, boolean isMonsterWave) {
    overrides.put("RankNumber", target == null ? 0L : (long) target.rank());
    overrides.put("OidPlayer", target == null ? 0L : (long) target.characterId());
    overrides.put("PlayerId", target == null ? "" : target.playerName());
    overrides.put("Level", target == null ? 0L : (long) target.level());
    overrides.put("AttackPowerForSecond", target == null ? 0L : target.dps());
    overrides.put("Point", target == null ? 0L : (long) target.scorePoint());
    overrides.put("UpdateDateTime",
        target == null ? 0L : RankingPersistenceService.toDateTimeTicks(target.updatedAt()));
    if (!isMonsterWave) {
      overrides.put("ClearSectorCount", target == null ? 0L : (long) target.clearSectorCount());
      overrides.put("TotalCount", (long) totalRankCount);
    }
    overrides.put("IsOvercome", target != null && target.overcome());
    overrides.put("ClassType", target == null ? 0 : target.classType());
  }

  private static ContainerPayload encodeRankList(StageRankPage page, boolean isMonsterWave) {
    List<byte[]> items = new ArrayList<>(page.entries().size());
    for (StageRankEntry entry : page.entries()) {
      items.add(encodeRankEntry(entry, page.totalRankCount(), isMonsterWave));
    }
    int elemType16 = isMonsterWave ? MONSTER_WAVE_RANK_ELEM_TYPE16 : ARENA_RANK_ELEM_TYPE16;
    return ContainerPayload.arrayOf(items, elemType16);
  }

  private static byte[] encodeRankEntry(
      StageRankEntry entry, int totalRankCount, boolean isMonsterWave) {
    PacketWriter writer = new PacketWriter()
        .u32(entry.rank())
        .u64(entry.characterId())
        .bytes(RoleListBuilder.wstr(entry.playerName()))
        .u32(entry.level())
        .u64(entry.dps())
        .u32(entry.scorePoint());
    if (!isMonsterWave) {
      writer.u32(entry.clearSectorCount()).u32(totalRankCount);
    }
    writer.u8(entry.overcome() ? 1 : 0);
    return writer.toByteArray();
  }

  private static int clampPageSize(int requestedSize) {
    int normalized = requestedSize <= 0 ? DEFAULT_PAGE_SIZE : requestedSize;
    return Math.clamp(normalized, 1, MAX_PAGE_SIZE);
  }

  private static int countBoardRows(Connection conn, String boardType) throws SQLException {
    String sql = "SELECT COUNT(*) FROM g12_stage_wave_rank WHERE board_type = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, boardType);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static List<StageRankEntry> readRankedPage(
      Connection conn, String boardType, int limit, int offset) throws SQLException {
    List<StageRankEntry> page = new ArrayList<>(limit);
    try (PreparedStatement ps = conn.prepareStatement(PAGE_QUERY_SQL)) {
      ps.setString(1, boardType);
      ps.setInt(2, limit);
      ps.setInt(3, offset);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          page.add(new StageRankEntry(
              rs.getInt(1), boardType, rs.getInt(2), rs.getString(3), rs.getInt(4), rs.getInt(5),
              rs.getInt(6), rs.getInt(7), rs.getLong(8), rs.getLong(9), rs.getInt(10) != 0,
              rs.getLong(11)));
        }
      }
    }
    return page;
  }

  private static StageRankEntry loadRankedSelf(
      Connection conn, String boardType, int characterId) throws SQLException {
    if (characterId <= 0) {
      return null;
    }
    StageRankEntry row = loadSingleRow(conn, boardType, characterId);
    if (row == null) {
      return null;
    }
    RankPosition position = queryRankPosition(conn, boardType, row);
    return withRank(row, position.rank());
  }

  private static StageRankEntry loadSearchTarget(
      Connection conn, String boardType, int characterId, String targetPlayerName)
      throws SQLException {
    if (targetPlayerName != null && !targetPlayerName.isBlank()) {
      String sql =
          "SELECT character_id, player_name, class_type, level, clear_sector_count, score_point, "
              + "clear_time_ms, dps, is_overcome, updated_at FROM g12_stage_wave_rank "
              + "WHERE board_type = ? AND player_name = ? COLLATE NOCASE "
              + "ORDER BY " + PERFORMANCE_ORDER_SQL + ", character_id ASC LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, boardType);
        ps.setString(2, targetPlayerName.trim());
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? mapRow(boardType, 0, rs) : null;
        }
      }
    }
    return characterId > 0 ? loadSingleRow(conn, boardType, characterId) : null;
  }

  private static RankPosition queryRankPosition(
      Connection conn, String boardType, StageRankEntry target) throws SQLException {
    int noTime = target.clearTimeMs() > 0L ? 0 : 1;
    long effTime = target.clearTimeMs() > 0L ? target.clearTimeMs() : 0L;
    String sql =
        "WITH target AS (SELECT ? AS s, ? AS p, ? AS nt, ? AS et, ? AS d, ? AS cid), "
            + "ranked AS ("
            + "SELECT character_id, clear_sector_count AS s, score_point AS p, "
            + "CASE WHEN clear_time_ms > 0 THEN 0 ELSE 1 END AS nt, "
            + "CASE WHEN clear_time_ms > 0 THEN clear_time_ms ELSE 0 END AS et, dps AS d "
            + "FROM g12_stage_wave_rank WHERE board_type = ?) "
            + "SELECT COALESCE(SUM(CASE WHEN NOT (r.s = t.s AND r.p = t.p AND r.nt = t.nt "
            + "AND r.et = t.et AND r.d = t.d) THEN 1 ELSE 0 END), 0), COUNT(*) "
            + "FROM ranked r, target t WHERE r.s > t.s "
            + "OR (r.s = t.s AND r.p > t.p) "
            + "OR (r.s = t.s AND r.p = t.p AND r.nt < t.nt) "
            + "OR (r.s = t.s AND r.p = t.p AND r.nt = t.nt AND r.et < t.et) "
            + "OR (r.s = t.s AND r.p = t.p AND r.nt = t.nt AND r.et = t.et AND r.d > t.d) "
            + "OR (r.s = t.s AND r.p = t.p AND r.nt = t.nt AND r.et = t.et AND r.d = t.d "
            + "AND r.character_id < t.cid)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, target.clearSectorCount());
      ps.setInt(2, target.scorePoint());
      ps.setInt(3, noTime);
      ps.setLong(4, effTime);
      ps.setLong(5, target.dps());
      ps.setInt(6, target.characterId());
      ps.setString(7, boardType);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new RankPosition(1, 0);
        }
        return new RankPosition(1 + rs.getInt(1), rs.getInt(2));
      }
    }
  }

  private static List<StageRankEntry> readSortedRankedRows(Connection conn, String boardType)
      throws SQLException {
    String sql =
        "SELECT character_id, player_name, class_type, level, clear_sector_count, score_point, "
            + "clear_time_ms, dps, is_overcome, updated_at FROM g12_stage_wave_rank "
            + "WHERE board_type = ? ORDER BY " + PERFORMANCE_ORDER_SQL + ", character_id ASC";
    List<StageRankEntry> ranked = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, boardType);
      try (ResultSet rs = ps.executeQuery()) {
        int position = 0;
        int currentRank = 0;
        StageRankEntry previous = null;
        while (rs.next()) {
          position++;
          StageRankEntry raw = mapRow(boardType, 0, rs);
          boolean tied = previous != null && isPerformanceTie(previous, raw);
          currentRank = tied ? currentRank : position;
          StageRankEntry assigned = withRank(raw, currentRank);
          ranked.add(assigned);
          previous = assigned;
        }
      }
    }
    return ranked;
  }

  private static StageRankEntry loadSingleRow(Connection conn, String boardType, int characterId)
      throws SQLException {
    String sql =
        "SELECT character_id, player_name, class_type, level, clear_sector_count, score_point, "
            + "clear_time_ms, dps, is_overcome, updated_at FROM g12_stage_wave_rank "
            + "WHERE board_type = ? AND character_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, boardType);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? mapRow(boardType, 0, rs) : null;
      }
    }
  }

  private static StageRankEntry mapRow(String boardType, int rank, ResultSet rs) throws SQLException {
    return new StageRankEntry(
        rank, boardType, rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getInt(4),
        rs.getInt(5), rs.getInt(6), rs.getLong(7), rs.getLong(8), rs.getInt(9) != 0, rs.getLong(10));
  }

  private static StageRankEntry withRank(StageRankEntry entry, int rank) {
    return new StageRankEntry(
        rank, entry.boardType(), entry.characterId(), entry.playerName(), entry.classType(),
        entry.level(), entry.clearSectorCount(), entry.scorePoint(), entry.clearTimeMs(),
        entry.dps(), entry.overcome(), entry.updatedAt());
  }

  private static boolean isPerformanceTie(StageRankEntry a, StageRankEntry b) {
    return a.clearSectorCount() == b.clearSectorCount()
        && a.scorePoint() == b.scorePoint()
        && compareClearTime(a.clearTimeMs(), b.clearTimeMs()) == 0
        && a.dps() == b.dps();
  }

  private static int compareClearTime(long leftMs, long rightMs) {
    boolean leftValid = leftMs > 0L;
    boolean rightValid = rightMs > 0L;
    if (leftValid != rightValid) {
      return leftValid ? -1 : 1;
    }
    if (!leftValid) {
      return 0;
    }
    return Long.compare(leftMs, rightMs);
  }

  private static boolean hasRankTable(Connection conn) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name='g12_stage_wave_rank' LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      return rs.next();
    }
  }
}
