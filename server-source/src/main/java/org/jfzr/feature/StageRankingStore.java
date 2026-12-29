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
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class StageRankingStore {
  public static final String BOARD_ARENA = "ARENA";
  public static final String BOARD_MONSTER_WAVE = "MONSTER_WAVE";
  public static final int DEFAULT_PAGE_SIZE = 10;
  public static final int MAX_PAGE_SIZE = 100;
  public static final int ARENA_RANK_ELEM_TYPE16 = 26330;
  public static final int MONSTER_WAVE_RANK_ELEM_TYPE16 = 12713;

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

  private StageRankingStore() {}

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
    }
  }

  public static boolean recordArenaClear(
      P12WaveStateDao dao, int characterId, String playerName, int classType, int level,
      int clearSectorCount, int scorePoint, long clearTimeMs, long dps, boolean overcome) {
    return recordClear(
        dao, BOARD_ARENA, characterId, playerName, classType, level,
        clearSectorCount, scorePoint, clearTimeMs, dps, overcome);
  }

  public static boolean recordMonsterWaveClear(
      P12WaveStateDao dao, int characterId, String playerName, int classType, int level,
      int waveCount, int scorePoint, long clearTimeMs, long dps, boolean overcome) {
    return recordClear(
        dao, BOARD_MONSTER_WAVE, characterId, playerName, classType, level,
        waveCount, scorePoint, clearTimeMs, dps, overcome);
  }

  private static boolean recordClear(
      P12WaveStateDao dao, String boardType, int characterId, String playerName, int classType,
      int level, int clearSectorCount, int scorePoint, long clearTimeMs, long dps, boolean overcome) {
    if (dao == null || characterId <= 0 || clearTimeMs < 0L || dps < 0L) {
      return false;
    }
    if (clearSectorCount <= 0 && scorePoint <= 0) {
      return false;
    }
    String safeName = playerName == null ? "" : playerName.trim();
    int safeLevel = Math.max(1, level);
    int safeClass = Math.max(0, classType);
    int safeSectors = Math.max(0, clearSectorCount);
    int safePoint = Math.max(0, scorePoint);
    long now = System.currentTimeMillis();
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      StageRankEntry current = loadSingleRow(conn, boardType, characterId);
      if (current != null && !isBetterRecord(safeSectors, safePoint, clearTimeMs, dps, current)) {
        return false;
      }
      upsertRow(
          conn, boardType, characterId, safeName, safeClass, safeLevel,
          safeSectors, safePoint, clearTimeMs, dps, overcome, now);
      return true;
    });
  }

  private static boolean isBetterRecord(
      int sectors, int point, long clearTimeMs, long dps, StageRankEntry current) {
    if (sectors != current.clearSectorCount()) {
      return sectors > current.clearSectorCount();
    }
    if (point != current.scorePoint()) {
      return point > current.scorePoint();
    }
    long newTime = effectiveTime(clearTimeMs);
    long oldTime = effectiveTime(current.clearTimeMs());
    if (newTime != oldTime) {
      return newTime < oldTime;
    }
    return dps > current.dps();
  }

  private static void upsertRow(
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
      ps.executeUpdate();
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

  public static StageRankPage queryPage(
      P12WaveStateDao dao, String boardType, int characterId, int requestedPage, int requestedSize) {
    List<StageRankEntry> all = loadRankedBoard(dao, boardType);
    int total = all.size();
    int pageSize = Math.clamp(requestedSize <= 0 ? DEFAULT_PAGE_SIZE : requestedSize, 1, MAX_PAGE_SIZE);
    if (total == 0) {
      return new StageRankPage(0, 0, 0, List.of(), null, false);
    }
    int pageCount = (total + pageSize - 1) / pageSize;
    int pageIndex = Math.clamp(requestedPage <= 0 ? 1 : requestedPage, 1, pageCount);
    int from = (pageIndex - 1) * pageSize;
    int to = Math.min(total, from + pageSize);
    StageRankEntry mine = findByCharacterId(all, characterId);
    return new StageRankPage(total, pageIndex, pageCount, List.copyOf(all.subList(from, to)), mine, mine != null);
  }

  public static StageRankPage searchPlayer(
      P12WaveStateDao dao, String boardType, int characterId, String targetPlayerName, int requestedSize) {
    List<StageRankEntry> all = loadRankedBoard(dao, boardType);
    int total = all.size();
    int pageSize = Math.clamp(requestedSize <= 0 ? DEFAULT_PAGE_SIZE : requestedSize, 1, MAX_PAGE_SIZE);
    if (total == 0) {
      return new StageRankPage(0, 0, 0, List.of(), null, false);
    }
    int pageCount = (total + pageSize - 1) / pageSize;
    int matchIdx = findTargetIndex(all, characterId, targetPlayerName);
    if (matchIdx < 0) {
      return new StageRankPage(total, 0, pageCount, List.of(), null, false);
    }
    int pageIndex = (matchIdx / pageSize) + 1;
    int from = (pageIndex - 1) * pageSize;
    int to = Math.min(total, from + pageSize);
    StageRankEntry matched = all.get(matchIdx);
    boolean isSelf = matched.characterId() == characterId;
    return new StageRankPage(total, pageIndex, pageCount, List.copyOf(all.subList(from, to)), matched, isSelf);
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
    StageRankPage page = isSearch
        ? resolveSearchPage(dao, boardType, characterId, body)
        : resolveListPage(dao, boardType, characterId, body);
    writeRankOverrides(overrides, page, isMonsterWave, isSearch, body);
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

  private static StageRankPage resolveSearchPage(
      P12WaveStateDao dao, String boardType, int characterId, byte[] body) {
    String targetName = P12WireDecoders.tryReadWideStringAt(body, 0).trim();
    return searchPlayer(dao, boardType, characterId, targetName, DEFAULT_PAGE_SIZE);
  }

  private static void writeRankOverrides(
      Map<String, Object> overrides,
      StageRankPage page,
      boolean isMonsterWave,
      boolean isSearch,
      byte[] body) {
    StageRankEntry target = page.targetEntry();
    boolean explicitSearchMiss =
        isSearch && !P12WireDecoders.tryReadWideStringAt(body, 0).trim().isEmpty() && target == null;
    overrides.put("Result", explicitSearchMiss ? 1 : 0);
    overrides.put("TotalRankCount", (long) page.totalRankCount());
    overrides.put("TotalCount", (long) page.totalRankCount());
    overrides.put("PageIndex", (long) page.pageIndex());
    overrides.put("PageCount", (long) page.pageCount());
    overrides.put("RankNumber", target == null ? 0L : (long) target.rank());
    overrides.put("OidPlayer", target == null ? 0L : (long) target.characterId());
    overrides.put("PlayerId", target == null ? "" : target.playerName());
    overrides.put("Level", target == null ? 0L : (long) target.level());
    overrides.put("AttackPowerForSecond", target == null ? 0L : target.dps());
    overrides.put("Point", target == null ? 0L : (long) target.scorePoint());
    overrides.put("ClearSectorCount", target == null ? 0L : (long) target.clearSectorCount());
    overrides.put("IsOvercome", target != null && target.overcome());
    overrides.put("IsMyRank", page.targetIsSelf());
    overrides.put("ClassType", target == null ? 0 : target.classType());
    overrides.put("UpdateDateTime", target == null ? 0L : target.updatedAt());
    if (!page.entries().isEmpty()) {
      overrides.put("Top100RankList", encodeRankList(page, isMonsterWave));
    }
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

  private static List<StageRankEntry> readSortedRankedRows(Connection conn, String boardType)
      throws SQLException {
    String sql =
        "SELECT character_id, player_name, class_type, level, clear_sector_count, score_point, "
            + "clear_time_ms, dps, is_overcome, updated_at FROM g12_stage_wave_rank "
            + "WHERE board_type = ? "
            + "ORDER BY clear_sector_count DESC, score_point DESC, "
            + "CASE WHEN clear_time_ms > 0 THEN clear_time_ms ELSE 9223372036854775807 END ASC, "
            + "dps DESC, character_id ASC";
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
    return List.copyOf(ranked);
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
        && effectiveTime(a.clearTimeMs()) == effectiveTime(b.clearTimeMs())
        && a.dps() == b.dps();
  }

  private static long effectiveTime(long clearTimeMs) {
    return clearTimeMs > 0L ? clearTimeMs : Long.MAX_VALUE;
  }

  private static StageRankEntry findByCharacterId(List<StageRankEntry> all, int characterId) {
    if (characterId <= 0) {
      return null;
    }
    for (StageRankEntry entry : all) {
      if (entry.characterId() == characterId) {
        return entry;
      }
    }
    return null;
  }

  private static int findTargetIndex(
      List<StageRankEntry> all, int characterId, String targetPlayerName) {
    boolean hasName = targetPlayerName != null && !targetPlayerName.isBlank();
    for (int i = 0; i < all.size(); i++) {
      StageRankEntry entry = all.get(i);
      if (hasName && entry.playerName().equalsIgnoreCase(targetPlayerName)) {
        return i;
      }
      if (!hasName && characterId > 0 && entry.characterId() == characterId) {
        return i;
      }
    }
    return -1;
  }

  private static boolean hasRankTable(Connection conn) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name='g12_stage_wave_rank' LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      return rs.next();
    }
  }
}
