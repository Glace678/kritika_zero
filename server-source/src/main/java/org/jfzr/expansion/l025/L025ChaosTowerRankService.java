// 【模块职责】管理分难度混沌之塔持久化排行榜表 l025_chaos_tower_rank 的原子优胜写入与 0x5E0B/0x86CA 查询适配。
// 【上游入口与下游输出】供 TowerSettlement 结算后写入与 RankingPersistenceService 0x5E0B/0x86CA 查询委派，复用 StageRankingStore 线格式。
// 【线程模型与不变量】写入经 P12WaveStateDao.runAtomic 仅保留更优成绩；查询严格只读，按难度 {4, 109, 1009} 隔离并裁剪分页边界。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更排序、防伪边界或包体解析后运行 L025ChaosTowerRankServiceTest 与 StageRankingHardeningRegression。

package org.jfzr.expansion.l025;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.StageRankingStore;
import org.jfzr.feature.StageRankingStore.StageRankEntry;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;

public final class L025ChaosTowerRankService {
  public static final int OP_CHAOS_TOP100 = 0x5E0B;
  public static final int OP_CHAOS_MY = 0x86CA;

  public static final int DIFFICULTY_NORMAL = 4;
  public static final int DIFFICULTY_HARD = 109;
  public static final int DIFFICULTY_HELL = 1009;
  public static final int DEFAULT_DIFFICULTY = DIFFICULTY_NORMAL;
  public static final Set<Integer> VALID_DIFFICULTIES =
      Set.of(DIFFICULTY_NORMAL, DIFFICULTY_HARD, DIFFICULTY_HELL);

  public static final int MIN_CLEAR_FLOOR = 1;
  public static final int MAX_CLEAR_FLOOR = 20;
  public static final long MIN_VALID_CLEAR_TIME_MS = StageRankingStore.MIN_VALID_CLEAR_TIME_MS;
  public static final long MAX_CLEAR_TIME_MS = StageRankingStore.MAX_CLEAR_TIME_MS;
  public static final int DEFAULT_PAGE_SIZE = 100;
  public static final int MAX_PAGE_SIZE = StageRankingStore.MAX_PAGE_SIZE;

  public static final String TABLE_NAME = "l025_chaos_tower_rank";

  private static final String PERFORMANCE_ORDER_SQL =
      "clear_floor DESC, score_point DESC, clear_time_ms ASC, dps DESC";

  private static final String CREATE_TABLE_SQL =
      "CREATE TABLE IF NOT EXISTS l025_chaos_tower_rank ("
          + "difficulty INTEGER NOT NULL, "
          + "character_id INTEGER NOT NULL, "
          + "clear_floor INTEGER NOT NULL DEFAULT 1, "
          + "score_point INTEGER NOT NULL DEFAULT 0, "
          + "clear_time_ms INTEGER NOT NULL DEFAULT 1000, "
          + "dps INTEGER NOT NULL DEFAULT 0, "
          + "level INTEGER NOT NULL DEFAULT 1, "
          + "class_type INTEGER NOT NULL DEFAULT 0, "
          + "player_name TEXT NOT NULL DEFAULT '', "
          + "updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY (difficulty, character_id))";

  private static final String CREATE_INDEX_SQL =
      "CREATE INDEX IF NOT EXISTS idx_l025_chaos_tower_rank_diff "
          + "ON l025_chaos_tower_rank (difficulty, clear_floor DESC, score_point DESC, "
          + "clear_time_ms ASC, dps DESC, character_id ASC)";

  private static final String PAGE_QUERY_SQL =
      "SELECT rank_num, difficulty, character_id, clear_floor, score_point, "
          + "clear_time_ms, dps, level, class_type, player_name, updated_at FROM ("
          + "SELECT RANK() OVER (ORDER BY " + PERFORMANCE_ORDER_SQL + ") AS rank_num, "
          + "difficulty, character_id, clear_floor, score_point, clear_time_ms, dps, "
          + "level, class_type, player_name, updated_at "
          + "FROM l025_chaos_tower_rank WHERE difficulty = ?) "
          + "ORDER BY " + PERFORMANCE_ORDER_SQL + ", character_id ASC LIMIT ? OFFSET ?";

  private L025ChaosTowerRankService() {}

  @FunctionalInterface
  private interface SqlReadWork<T> {
    T execute(Connection conn) throws SQLException;
  }

  private record CharacterProfile(String playerName, int classType, int level) {}

  public record ChaosTowerRankEntry(
      int rank,
      int difficulty,
      int characterId,
      String playerName,
      int classType,
      int level,
      int clearFloor,
      int scorePoint,
      long clearTimeMs,
      long dps,
      long updatedAt) {
    public StageRankEntry toStageRankEntry() {
      return new StageRankEntry(
          rank,
          StageRankingStore.BOARD_CHAOS_TOWER,
          characterId,
          playerName,
          classType,
          level,
          clearFloor,
          scorePoint,
          clearTimeMs,
          dps,
          clearFloor >= MAX_CLEAR_FLOOR,
          updatedAt);
    }
  }

  public record ChaosTowerRankPage(
      int difficulty,
      int totalRankCount,
      int pageIndex,
      int pageCount,
      List<ChaosTowerRankEntry> entries,
      ChaosTowerRankEntry myEntry) {}

  public record ChaosTowerRankRequest(int difficulty, int page, int pageSize) {}

  public static boolean isValidDifficulty(int difficulty) {
    return VALID_DIFFICULTIES.contains(difficulty);
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(CREATE_TABLE_SQL);
      stmt.execute(CREATE_INDEX_SQL);
    }
  }

  public static boolean recordClearAtomic(
      P12WaveStateDao dao, int difficulty, int charId, String playerName, int classType,
      int level, int clearFloor, int scorePoint, long clearTimeMs, long dps) {
    if (!isValidClearInput(
        dao, difficulty, charId, classType, level, clearFloor, scorePoint, clearTimeMs, dps)) {
      return false;
    }
    String safeName = playerName == null ? "" : playerName.trim();
    if (safeName.length() > StageRankingStore.MAX_PLAYER_NAME_LEN) {
      return false;
    }
    long now = System.currentTimeMillis();
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      ChaosTowerRankEntry current = loadSingleRow(conn, difficulty, charId);
      if (current != null
          && !isBetterRecord(clearFloor, scorePoint, clearTimeMs, dps, current)) {
        return false;
      }
      upsertRow(
          conn, difficulty, charId, clearFloor, scorePoint, clearTimeMs, dps,
          level, classType, safeName, now);
      return true;
    });
  }

  /**
   * 原子写入混沌之塔通关成绩，并在同一写事务内从 {@code game_character} 回查角色名、职业与等级，
   * 彻底摆脱对不存在的 {@code Session.playerName()/classType()} 的依赖。
   */
  public static boolean recordClearFromCharacterAtomic(
      P12WaveStateDao dao,
      int difficulty,
      int charId,
      int fallbackLevel,
      int clearFloor,
      int scorePoint,
      long clearTimeMs,
      long dps) {
    if (!isValidCoreClearInput(
        dao, difficulty, charId, clearFloor, scorePoint, clearTimeMs, dps)) {
      return false;
    }
    long now = System.currentTimeMillis();
    return dao.runAtomic(true, conn -> {
      CharacterProfile profile = loadCharacterProfile(conn, charId, fallbackLevel);
      String safeName = profile.playerName() == null ? "" : profile.playerName().trim();
      if (safeName.length() > StageRankingStore.MAX_PLAYER_NAME_LEN) {
        return false;
      }
      if (!isValidClearInput(
          dao,
          difficulty,
          charId,
          profile.classType(),
          profile.level(),
          clearFloor,
          scorePoint,
          clearTimeMs,
          dps)) {
        return false;
      }
      ensureSchema(conn);
      ChaosTowerRankEntry current = loadSingleRow(conn, difficulty, charId);
      if (current != null
          && !isBetterRecord(clearFloor, scorePoint, clearTimeMs, dps, current)) {
        return false;
      }
      upsertRow(
          conn,
          difficulty,
          charId,
          clearFloor,
          scorePoint,
          clearTimeMs,
          dps,
          profile.level(),
          profile.classType(),
          safeName,
          now);
      return true;
    });
  }

  private static <T> T runReadSnapshot(P12WaveStateDao dao, SqlReadWork<T> work, String label) {
    boolean readOnlySnapshot = dao.database().isReadOnlySnapshot();
    if (readOnlySnapshot && !dao.usesBatchEngine()) {
      try (Connection conn = dao.database().open()) {
        return work.execute(conn);
      } catch (SQLException failure) {
        throw new IllegalStateException("Failed to " + label, failure);
      }
    }
    try {
      return dao.runRead(conn -> {
        boolean startTx = !readOnlySnapshot && conn.getAutoCommit();
        if (startTx) {
          try (Statement tx = conn.createStatement()) {
            tx.execute("BEGIN DEFERRED");
          }
        }
        try {
          T result = work.execute(conn);
          if (startTx) {
            try (Statement tx = conn.createStatement()) {
              tx.execute("COMMIT");
            }
          }
          return result;
        } catch (SQLException | RuntimeException | Error failure) {
          if (startTx) {
            try (Statement tx = conn.createStatement()) {
              tx.execute("ROLLBACK");
            } catch (SQLException suppressed) {
              failure.addSuppressed(suppressed);
            }
          }
          throw failure;
        }
      });
    } catch (IllegalStateException failure) {
      throw new IllegalStateException("Failed to " + label, failure);
    }
  }

  public static ChaosTowerRankPage queryPage(
      P12WaveStateDao dao, int difficulty, int charId, int requestedPage, int requestedSize) {
    int safeDifficulty = isValidDifficulty(difficulty) ? difficulty : DEFAULT_DIFFICULTY;
    int pageSize = clampPageSize(requestedSize, DEFAULT_PAGE_SIZE);
    if (dao == null) {
      return emptyPage(safeDifficulty);
    }
    return runReadSnapshot(
        dao,
        conn -> {
          if (!hasRankTable(conn)) {
            return emptyPage(safeDifficulty);
          }
          int total = countDifficultyRows(conn, safeDifficulty);
          if (total == 0) {
            return emptyPage(safeDifficulty);
          }
          int pageCount = (total + pageSize - 1) / pageSize;
          int normalizedPage = requestedPage <= 0 ? 1 : requestedPage;
          int pageIndex = Math.clamp(normalizedPage, 1, pageCount);
          int offset = (pageIndex - 1) * pageSize;
          List<ChaosTowerRankEntry> entries =
              readRankedPage(conn, safeDifficulty, pageSize, offset);
          ChaosTowerRankEntry mine = loadRankedSelf(conn, safeDifficulty, charId);
          return new ChaosTowerRankPage(safeDifficulty, total, pageIndex, pageCount, entries, mine);
        },
        "query chaos tower rank page for difficulty " + safeDifficulty);
  }

  public static ChaosTowerRankEntry queryMyRank(P12WaveStateDao dao, int difficulty, int charId) {
    int safeDifficulty = isValidDifficulty(difficulty) ? difficulty : DEFAULT_DIFFICULTY;
    if (dao == null || charId <= 0) {
      return null;
    }
    return runReadSnapshot(
        dao,
        conn -> {
          if (!hasRankTable(conn)) {
            return null;
          }
          return loadRankedSelf(conn, safeDifficulty, charId);
        },
        "query chaos tower self rank for difficulty " + safeDifficulty);
  }

  public static ChaosTowerRankRequest parseRequest(byte[] body, int defaultPageSize) {
    int safeDefaultSize = clampPageSize(defaultPageSize, DEFAULT_PAGE_SIZE);
    if (body == null || body.length < 4) {
      return new ChaosTowerRankRequest(DEFAULT_DIFFICULTY, 1, safeDefaultSize);
    }
    int rawDifficulty = readIntLe(body, 0);
    int difficulty = isValidDifficulty(rawDifficulty) ? rawDifficulty : DEFAULT_DIFFICULTY;
    int page = 1;
    if (body.length >= 8) {
      int rawPage = readIntLe(body, 4);
      page = rawPage >= 1 ? rawPage : 1;
    }
    int pageSize = safeDefaultSize;
    if (body.length >= 12) {
      pageSize = clampPageSize(readIntLe(body, 8), safeDefaultSize);
    }
    return new ChaosTowerRankRequest(difficulty, page, pageSize);
  }

  public static void fillChaosTowerOverrides(
      P12WaveStateDao dao, int charId, int opcode, byte[] body, Map<String, Object> overrides) {
    if (overrides == null) {
      return;
    }
    boolean isTop100 = opcode == OP_CHAOS_TOP100;
    int defaultSize = isTop100 ? DEFAULT_PAGE_SIZE : 1;
    ChaosTowerRankRequest request = parseRequest(body, defaultSize);
    List<byte[]> items = new ArrayList<>();
    if (isTop100) {
      ChaosTowerRankPage page =
          queryPage(dao, request.difficulty(), charId, request.page(), request.pageSize());
      for (ChaosTowerRankEntry entry : page.entries()) {
        items.add(StageRankingStore.encodeChaosTowerEntry(entry.toStageRankEntry()));
      }
      overrides.put(
          "Ranks", ContainerPayload.arrayOf(items, StageRankingStore.CHAOS_TOWER_RANK_ELEM_TYPE16));
    } else {
      ChaosTowerRankEntry mine = queryMyRank(dao, request.difficulty(), charId);
      if (mine != null) {
        items.add(StageRankingStore.encodeChaosTowerEntry(mine.toStageRankEntry()));
      }
      overrides.put(
          "Rank", ContainerPayload.arrayOf(items, StageRankingStore.CHAOS_TOWER_RANK_ELEM_TYPE16));
    }
    overrides.put("Result", 0);
  }

  private static boolean isValidCoreClearInput(
      P12WaveStateDao dao, int difficulty, int charId,
      int clearFloor, int scorePoint, long clearTimeMs, long dps) {
    if (dao == null || !isValidDifficulty(difficulty) || charId <= 0) {
      return false;
    }
    if (clearFloor < MIN_CLEAR_FLOOR || clearFloor > MAX_CLEAR_FLOOR) {
      return false;
    }
    if (scorePoint < 0 || scorePoint > StageRankingStore.MAX_SCORE_POINT) {
      return false;
    }
    if (clearTimeMs < MIN_VALID_CLEAR_TIME_MS || clearTimeMs > MAX_CLEAR_TIME_MS) {
      return false;
    }
    return dps >= 0L && dps <= StageRankingStore.MAX_DPS;
  }

  private static boolean isValidClearInput(
      P12WaveStateDao dao, int difficulty, int charId, int classType, int level,
      int clearFloor, int scorePoint, long clearTimeMs, long dps) {
    if (!isValidCoreClearInput(dao, difficulty, charId, clearFloor, scorePoint, clearTimeMs, dps)) {
      return false;
    }
    if (level < 1 || level > StageRankingStore.MAX_LEVEL) {
      return false;
    }
    return classType >= 0 && classType <= StageRankingStore.MAX_CLASS_TYPE;
  }

  private static CharacterProfile loadCharacterProfile(
      Connection conn, int charId, int fallbackLevel) throws SQLException {
    Set<String> columns = new HashSet<>();
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(game_character)")) {
      while (rs.next()) {
        String colName = rs.getString("name");
        if (colName != null) {
          columns.add(colName.toLowerCase(Locale.ROOT));
        }
      }
    }
    if (columns.isEmpty() || !columns.contains("id")) {
      return new CharacterProfile("", 0, fallbackLevel);
    }
    boolean hasName = columns.contains("name");
    boolean hasClassId = columns.contains("class_id");
    boolean hasLevel = columns.contains("level");
    if (!hasName && !hasClassId && !hasLevel) {
      return new CharacterProfile("", 0, fallbackLevel);
    }
    String sql =
        "SELECT "
            + (hasName ? "name" : "''")
            + ", "
            + (hasClassId ? "class_id" : "0")
            + ", "
            + (hasLevel ? "level" : "0")
            + " FROM game_character WHERE id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new CharacterProfile("", 0, fallbackLevel);
        }
        String name = rs.getString(1);
        int classId = hasClassId ? rs.getInt(2) : 0;
        int dbLevel = hasLevel ? rs.getInt(3) : 0;
        int resolvedLevel = dbLevel > 0 ? dbLevel : fallbackLevel;
        return new CharacterProfile(name == null ? "" : name, Math.max(0, classId), resolvedLevel);
      }
    }
  }

  private static boolean isBetterRecord(
      int clearFloor, int scorePoint, long clearTimeMs, long dps, ChaosTowerRankEntry current) {
    if (clearFloor != current.clearFloor()) {
      return clearFloor > current.clearFloor();
    }
    if (scorePoint != current.scorePoint()) {
      return scorePoint > current.scorePoint();
    }
    if (clearTimeMs != current.clearTimeMs()) {
      return clearTimeMs < current.clearTimeMs();
    }
    return dps > current.dps();
  }

  private static void upsertRow(
      Connection conn, int difficulty, int charId, int clearFloor, int scorePoint,
      long clearTimeMs, long dps, int level, int classType, String playerName, long now)
      throws SQLException {
    String sql =
        "INSERT INTO l025_chaos_tower_rank (difficulty, character_id, clear_floor, score_point, "
            + "clear_time_ms, dps, level, class_type, player_name, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT(difficulty, character_id) DO UPDATE SET "
            + "clear_floor = excluded.clear_floor, score_point = excluded.score_point, "
            + "clear_time_ms = excluded.clear_time_ms, dps = excluded.dps, "
            + "level = excluded.level, class_type = excluded.class_type, "
            + "player_name = excluded.player_name, updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, difficulty);
      ps.setInt(2, charId);
      ps.setInt(3, clearFloor);
      ps.setInt(4, scorePoint);
      ps.setLong(5, clearTimeMs);
      ps.setLong(6, dps);
      ps.setInt(7, level);
      ps.setInt(8, classType);
      ps.setString(9, playerName);
      ps.setLong(10, now);
      ps.executeUpdate();
    }
  }

  private static int countDifficultyRows(Connection conn, int difficulty) throws SQLException {
    String sql = "SELECT COUNT(*) FROM l025_chaos_tower_rank WHERE difficulty = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, difficulty);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static List<ChaosTowerRankEntry> readRankedPage(
      Connection conn, int difficulty, int limit, int offset) throws SQLException {
    List<ChaosTowerRankEntry> page = new ArrayList<>(limit);
    try (PreparedStatement ps = conn.prepareStatement(PAGE_QUERY_SQL)) {
      ps.setInt(1, difficulty);
      ps.setInt(2, limit);
      ps.setInt(3, offset);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          page.add(new ChaosTowerRankEntry(
              rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getString(10), rs.getInt(9),
              rs.getInt(8), rs.getInt(4), rs.getInt(5), rs.getLong(6), rs.getLong(7),
              rs.getLong(11)));
        }
      }
    }
    return page;
  }

  private static ChaosTowerRankEntry loadRankedSelf(
      Connection conn, int difficulty, int charId) throws SQLException {
    if (charId <= 0) {
      return null;
    }
    ChaosTowerRankEntry row = loadSingleRow(conn, difficulty, charId);
    if (row == null) {
      return null;
    }
    int rank = queryRank(conn, difficulty, row);
    return new ChaosTowerRankEntry(
        rank, row.difficulty(), row.characterId(), row.playerName(), row.classType(),
        row.level(), row.clearFloor(), row.scorePoint(), row.clearTimeMs(), row.dps(),
        row.updatedAt());
  }

  private static int queryRank(Connection conn, int difficulty, ChaosTowerRankEntry target)
      throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM l025_chaos_tower_rank WHERE difficulty = ? AND ("
            + "clear_floor > ? "
            + "OR (clear_floor = ? AND score_point > ?) "
            + "OR (clear_floor = ? AND score_point = ? AND clear_time_ms < ?) "
            + "OR (clear_floor = ? AND score_point = ? AND clear_time_ms = ? AND dps > ?))";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, difficulty);
      ps.setInt(2, target.clearFloor());
      ps.setInt(3, target.clearFloor());
      ps.setInt(4, target.scorePoint());
      ps.setInt(5, target.clearFloor());
      ps.setInt(6, target.scorePoint());
      ps.setLong(7, target.clearTimeMs());
      ps.setInt(8, target.clearFloor());
      ps.setInt(9, target.scorePoint());
      ps.setLong(10, target.clearTimeMs());
      ps.setLong(11, target.dps());
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? 1 + rs.getInt(1) : 1;
      }
    }
  }

  private static ChaosTowerRankEntry loadSingleRow(
      Connection conn, int difficulty, int charId) throws SQLException {
    String sql =
        "SELECT difficulty, character_id, clear_floor, score_point, clear_time_ms, dps, "
            + "level, class_type, player_name, updated_at FROM l025_chaos_tower_rank "
            + "WHERE difficulty = ? AND character_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, difficulty);
      ps.setInt(2, charId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new ChaosTowerRankEntry(
            0, rs.getInt(1), rs.getInt(2), rs.getString(9), rs.getInt(8), rs.getInt(7),
            rs.getInt(3), rs.getInt(4), rs.getLong(5), rs.getLong(6), rs.getLong(10));
      }
    }
  }

  private static boolean hasRankTable(Connection conn) throws SQLException {
    String sql =
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name='l025_chaos_tower_rank' LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      return rs.next();
    }
  }

  private static ChaosTowerRankPage emptyPage(int difficulty) {
    return new ChaosTowerRankPage(difficulty, 0, 0, 0, List.of(), null);
  }

  private static int clampPageSize(int requestedSize, int fallbackSize) {
    int safeFallback = Math.clamp(fallbackSize, 1, MAX_PAGE_SIZE);
    int normalized = requestedSize <= 0 ? safeFallback : requestedSize;
    return Math.clamp(normalized, 1, MAX_PAGE_SIZE);
  }

  private static int readIntLe(byte[] body, int offset) {
    return (body[offset] & 0xFF)
        | ((body[offset + 1] & 0xFF) << 8)
        | ((body[offset + 2] & 0xFF) << 16)
        | ((body[offset + 3] & 0xFF) << 24);
  }
}
