// 【模块职责】只读同步 stage_clear_commit 至 G12 存储、维护可观战房间生命周期并幂等初始化默认活动本限次规则。
// 【上游入口与下游输出】StageVisitRequests 与 P12CombatReports 调用；只读扫描 stage_clear_commit，写入 G12 持久化表与游标表。
// 【线程模型与不变量】游标占位经 P12WaveStateDao.runAtomic 保证单次计入；缺失源表安全跳过，不吞掉 SQL 异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更同步映射、房间号推导或默认活动本规则后运行 LoopG12StageRankingEventRegression 与 P12AllWavesRegression。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.ItemHash;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class StageG12LifecycleBridge {
  private static final Logger log = LoggerFactory.getLogger(StageG12LifecycleBridge.class);
  public static final String CHAOS_TOWER_RANK_PROP = "jfzr.ranking.chaosTowerWrite";
  public static final int SYNC_BATCH_LIMIT = 128;
  public static final int MAX_SYNC_BATCHES_PER_RUN = 16;

  private static final String CREATE_CURSOR_TABLE_SQL =
      "CREATE TABLE IF NOT EXISTS g12_clear_sync_cursor ("
          + "character_id INTEGER NOT NULL, "
          + "run_id TEXT NOT NULL, "
          + "synced_at INTEGER NOT NULL, "
          + "PRIMARY KEY (character_id, run_id))";

  private record DefaultEventRule(
      String stageKey, int dailyLimit, int weeklyLimit, boolean enabled, int minLevel) {}

  private record PendingClearRow(
      long rowId,
      int characterId,
      String runId,
      String stageId,
      String difficulty,
      double clearTimeSec,
      long clearExp,
      long clearGold,
      String playerName,
      int classType,
      int level,
      int actualClearedSectors,
      int actualScorePoint,
      long actualDps) {}

  private record CharacterColumns(boolean hasName, boolean hasClassId, boolean hasLevel) {}

  private record ClearCommitColumns(String sectorCol, String scoreCol, String dpsCol) {}

  private record ResolvedClearMetrics(
      int clearedSectors,
      int scorePoint,
      long clearTimeMs,
      long dps,
      boolean usedSectorFallback,
      boolean usedScoreFallback) {}

  private enum ApplyOutcome {
    SYNCED,
    SKIPPED,
    WRITE_FAILED
  }

  private static final List<DefaultEventRule> DEFAULT_EVENT_RULES =
      List.of(
          new DefaultEventRule("Event_GoldVault", 2, 7, true, 15),
          new DefaultEventRule("Event_ExpTrial", 2, 10, true, 10),
          new DefaultEventRule("Event_MonsterWave", 1, 5, true, 30),
          new DefaultEventRule("Event_ChaosTrial", 1, 3, true, 60),
          new DefaultEventRule("Event_BossRush", 2, 6, true, 50));

  private StageG12LifecycleBridge() {}

  public static int syncPendingClearsForCharacter(
      P12WaveStateDao dao, int characterId, Session session) {
    if (dao == null || dao.database() == null || characterId <= 0) {
      return 0;
    }
    return syncPendingInternal(dao, characterId, session);
  }

  public static int syncPendingClears(P12WaveStateDao dao, Session session) {
    if (dao == null || dao.database() == null) {
      return 0;
    }
    return syncPendingInternal(dao, 0, session);
  }

  public static void ensureDefaultEventRules(P12WaveStateDao dao) {
    if (dao == null || dao.database() == null) {
      return;
    }
    Set<String> existingKeys = loadExistingEventRuleKeys(dao);
    for (DefaultEventRule rule : DEFAULT_EVENT_RULES) {
      if (existingKeys.contains(rule.stageKey())) {
        continue;
      }
      StageEventLimitStore.configureStageLimitRule(
          dao, rule.stageKey(), rule.dailyLimit(), rule.weeklyLimit(), rule.enabled(), rule.minLevel());
    }
  }

  public static long resolveWatchableRoomNumber(Session session, int characterId) {
    if (session != null && session.playerSerial() > 0) {
      return Integer.toUnsignedLong(session.playerSerial());
    }
    return characterId > 0 ? Integer.toUnsignedLong(characterId) : 0L;
  }

  public static void onSectorRenewed(Database db, Session session, int sectorRenewals) {
    if (db == null || session == null) {
      return;
    }
    int characterId = session.characterId();
    long roomNumber = resolveWatchableRoomNumber(session, characterId);
    if (characterId <= 0 || roomNumber <= 0L) {
      return;
    }
    String stageName = firstNonBlank(session.currentStage(), "Stage_Default");
    if (isTownStage(stageName)) {
      return;
    }
    String sectorId =
        firstNonBlank(
            session.combatSector(),
            session.entrySector(),
            "Sector" + Math.max(1, sectorRenewals));
    int stageHash = ItemHash.of(stageName);
    int difficulty = Math.max(1, session.dungeonDifficulty());
    int routeIndex = Math.max(0, sectorRenewals - 1);
    boolean pvp = stageName.toLowerCase(Locale.ROOT).contains("pvp");
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    StageLobbyStateStore.observeSession(session);
    StageLobbyStateStore.registerWatchableRoom(
        dao, roomNumber, characterId, stageHash, sectorId, difficulty, routeIndex, pvp);
    StageLobbyStateStore.broadcastToSpectators(
        roomNumber, StageLobbyStateStore.buildChangeSectorLoadEndPacket(session));
  }

  public static void onStageEnded(Database db, Session session) {
    if (db == null || session == null) {
      return;
    }
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    closeWatchableRoom(dao, session, session.characterId());
  }

  public static void closeWatchableRoom(P12WaveStateDao dao, Session session, int characterId) {
    if (dao == null) {
      return;
    }
    long roomNumber = resolveWatchableRoomNumber(session, characterId);
    if (roomNumber <= 0L) {
      return;
    }
    StageLobbyStateStore.broadcastToSpectators(
        roomNumber, StageLobbyStateStore.buildStageMoveFinishedPacket(true));
    StageLobbyStateStore.closeWatchableRoom(dao, roomNumber);
  }

  private static int syncPendingInternal(P12WaveStateDao dao, int filterCharacterId, Session session) {
    int synced = 0;
    long lastRowId = 0L;
    long nowMs = System.currentTimeMillis();
    for (int batch = 0; batch < MAX_SYNC_BATCHES_PER_RUN; batch++) {
      List<PendingClearRow> pending = loadPendingClears(dao, filterCharacterId, lastRowId);
      if (pending.isEmpty()) {
        break;
      }
      boolean writeFailed = false;
      for (PendingClearRow row : pending) {
        ApplyOutcome outcome = applyPendingRow(dao, row, session, nowMs);
        if (outcome == ApplyOutcome.WRITE_FAILED) {
          writeFailed = true;
          break;
        }
        if (outcome == ApplyOutcome.SYNCED) {
          synced++;
        }
        lastRowId = row.rowId();
      }
      if (writeFailed || pending.size() < SYNC_BATCH_LIMIT) {
        break;
      }
    }
    return synced;
  }

  private static List<PendingClearRow> loadPendingClears(
      P12WaveStateDao dao, int filterCharacterId, long afterRowId) {
    try (Connection conn = dao.database().open()) {
      if (!StageEventLimitStore.tableExists(conn, "stage_clear_commit")) {
        return List.of();
      }
      boolean hasCursor = StageEventLimitStore.tableExists(conn, "g12_clear_sync_cursor");
      CharacterColumns charCols = inspectCharacterColumns(conn);
      ClearCommitColumns commitCols = inspectClearCommitColumns(conn);
      String sql = buildPendingQuerySql(hasCursor, charCols, commitCols, filterCharacterId > 0);
      return executePendingQuery(conn, sql, filterCharacterId, afterRowId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to scan stage_clear_commit for G12 sync", failure);
    }
  }

  private static String buildPendingQuerySql(
      boolean hasCursor,
      CharacterColumns cols,
      ClearCommitColumns commitCols,
      boolean filterByCharacter) {
    String nameExpr = cols.hasName() ? "COALESCE(ch.name, '')" : "''";
    String classExpr = cols.hasClassId() ? "COALESCE(ch.class_id, 0)" : "0";
    String levelExpr = cols.hasLevel() ? "COALESCE(ch.level, 1)" : "1";
    String sectorExpr =
        commitCols.sectorCol() != null ? "COALESCE(c." + commitCols.sectorCol() + ", 0)" : "0";
    String scoreExpr =
        commitCols.scoreCol() != null ? "COALESCE(c." + commitCols.scoreCol() + ", 0)" : "0";
    String dpsExpr =
        commitCols.dpsCol() != null ? "COALESCE(c." + commitCols.dpsCol() + ", 0)" : "0";
    StringBuilder sql = new StringBuilder();
    sql.append("SELECT c.rowid, c.character_id, c.run_id, c.stage_id, c.difficulty, ")
        .append("c.clear_time_sec, c.clear_exp, c.clear_gold, ")
        .append(nameExpr).append(", ").append(classExpr).append(", ").append(levelExpr)
        .append(", ").append(sectorExpr).append(", ").append(scoreExpr).append(", ").append(dpsExpr)
        .append(" FROM stage_clear_commit c ");
    if (hasCursor) {
      sql.append("LEFT JOIN g12_clear_sync_cursor cur ")
          .append("ON cur.character_id = c.character_id AND cur.run_id = c.run_id ");
    }
    if (cols.hasName() || cols.hasClassId() || cols.hasLevel()) {
      sql.append("LEFT JOIN game_character ch ON ch.id = c.character_id ");
    }
    sql.append("WHERE c.rowid > ? ");
    if (hasCursor) {
      sql.append("AND cur.run_id IS NULL ");
    }
    if (filterByCharacter) {
      sql.append("AND c.character_id = ? ");
    }
    sql.append("ORDER BY c.rowid ASC LIMIT ").append(SYNC_BATCH_LIMIT);
    return sql.toString();
  }

  private static List<PendingClearRow> executePendingQuery(
      Connection conn, String sql, int filterCharacterId, long afterRowId) throws SQLException {
    List<PendingClearRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, afterRowId);
      if (filterCharacterId > 0) {
        ps.setInt(2, filterCharacterId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(
              new PendingClearRow(
                  rs.getLong(1),
                  rs.getInt(2),
                  rs.getString(3),
                  rs.getString(4),
                  rs.getString(5),
                  rs.getDouble(6),
                  rs.getLong(7),
                  rs.getLong(8),
                  rs.getString(9),
                  rs.getInt(10),
                  rs.getInt(11),
                  rs.getInt(12),
                  rs.getInt(13),
                  rs.getLong(14)));
        }
      }
    }
    return rows;
  }

  private static ClearCommitColumns inspectClearCommitColumns(Connection conn) throws SQLException {
    Set<String> present = new HashSet<>();
    try (PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(stage_clear_commit)");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        String col = rs.getString(2);
        if (col != null) {
          present.add(col.toLowerCase(Locale.ROOT));
        }
      }
    }
    String sectorCol =
        pickFirstPresent(present, "cleared_waves", "cleared_sectors", "clear_sector_count", "wave_count");
    String scoreCol = pickFirstPresent(present, "score_point", "wave_score", "clear_score");
    String dpsCol = pickFirstPresent(present, "dps", "clear_dps");
    return new ClearCommitColumns(sectorCol, scoreCol, dpsCol);
  }

  private static String pickFirstPresent(Set<String> present, String... candidates) {
    for (String candidate : candidates) {
      if (present.contains(candidate)) {
        return candidate;
      }
    }
    return null;
  }

  private static CharacterColumns inspectCharacterColumns(Connection conn) throws SQLException {
    if (!StageEventLimitStore.tableExists(conn, "game_character")) {
      return new CharacterColumns(false, false, false);
    }
    boolean hasName = false;
    boolean hasClassId = false;
    boolean hasLevel = false;
    try (PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(game_character)");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        String col = rs.getString(2);
        if ("name".equalsIgnoreCase(col)) {
          hasName = true;
        } else if ("class_id".equalsIgnoreCase(col)) {
          hasClassId = true;
        } else if ("level".equalsIgnoreCase(col)) {
          hasLevel = true;
        }
      }
    }
    return new CharacterColumns(hasName, hasClassId, hasLevel);
  }

  private static ApplyOutcome applyPendingRow(
      P12WaveStateDao dao, PendingClearRow row, Session session, long nowMs) {
    if (row.characterId() <= 0 || row.runId() == null || row.runId().isBlank()) {
      return ApplyOutcome.SKIPPED;
    }
    String stageId = row.stageId() == null ? "" : row.stageId().trim();
    if (stageId.isEmpty()) {
      return claimSyncCursor(dao, row.characterId(), row.runId(), nowMs)
          ? ApplyOutcome.SYNCED
          : ApplyOutcome.SKIPPED;
    }
    ResolvedClearMetrics metrics = resolveClearMetrics(row);
    boolean isMonsterWave = isMonsterWaveStage(stageId);
    boolean isChaosTower = !isMonsterWave && isChaosTowerStage(stageId);
    boolean isArena = !isMonsterWave && !isChaosTower && isArenaStage(stageId);
    if (isMonsterWave && (metrics.usedSectorFallback() || metrics.usedScoreFallback())) {
      log.debug(
          "G12 bridge monster wave metrics fallback char={} run={} stage={} sectorFallback={} scoreFallback={}",
          row.characterId(), row.runId(), stageId, metrics.usedSectorFallback(), metrics.usedScoreFallback());
    }
    StageRankingStore.RecordOutcome rankOutcome =
        recordStageRanking(dao, row, session, metrics, isMonsterWave, isChaosTower, isArena, stageId);
    if (rankOutcome == StageRankingStore.RecordOutcome.WRITE_FAILED) {
      return ApplyOutcome.WRITE_FAILED;
    }
    if (rankOutcome == StageRankingStore.RecordOutcome.SKIPPED_INVALID) {
      return claimSyncCursor(dao, row.characterId(), row.runId(), nowMs)
          ? ApplyOutcome.SYNCED
          : ApplyOutcome.SKIPPED;
    }
    boolean claimed = claimSyncCursor(dao, row.characterId(), row.runId(), nowMs);
    if (claimed && isArena) {
      dao.incrementProgressionLevel(row.characterId(), "arena_clear_count", stageId, 1);
    }
    return claimed ? ApplyOutcome.SYNCED : ApplyOutcome.SKIPPED;
  }

  private static ResolvedClearMetrics resolveClearMetrics(PendingClearRow row) {
    boolean usedSectorFallback = row.actualClearedSectors() <= 0;
    int clearedSectors = usedSectorFallback
        ? deriveClearedSectors(row.difficulty())
        : row.actualClearedSectors();
    long clearTimeMs = row.clearTimeSec() > 0.0
        ? Math.max(1L, Math.round(row.clearTimeSec() * 1000.0))
        : 0L;
    boolean usedScoreFallback = row.actualScorePoint() <= 0;
    int scorePoint = usedScoreFallback
        ? deriveScorePoint(clearedSectors, row.clearExp(), row.clearGold())
        : row.actualScorePoint();
    long dps;
    if (row.actualDps() > 0L) {
      dps = row.actualDps();
    } else if (clearTimeMs > 0L) {
      dps = Math.max(1L, (scorePoint * 1000L) / Math.max(1000L, clearTimeMs));
    } else {
      dps = scorePoint;
    }
    return new ResolvedClearMetrics(
        clearedSectors, scorePoint, clearTimeMs, dps, usedSectorFallback, usedScoreFallback);
  }

  private static StageRankingStore.RecordOutcome recordStageRanking(
      P12WaveStateDao dao,
      PendingClearRow row,
      Session session,
      ResolvedClearMetrics metrics,
      boolean isMonsterWave,
      boolean isChaosTower,
      boolean isArena,
      String stageId) {
    String playerName = resolvePlayerName(row, session);
    int classType = Math.max(0, row.classType());
    int level = Math.max(1, row.level());
    boolean overcome = isOvercomeDifficulty(row.difficulty(), metrics.clearedSectors());
    try {
      StageRankingStore.RecordOutcome outcome = StageRankingStore.RecordOutcome.RECORDED;
      if (isMonsterWave) {
        outcome = StageRankingStore.recordMonsterWaveClearOutcome(
            dao, row.characterId(), playerName, classType, level,
            metrics.clearedSectors(), metrics.scorePoint(), metrics.clearTimeMs(), metrics.dps(), overcome);
      } else if (isChaosTower) {
        if (Boolean.parseBoolean(System.getProperty(CHAOS_TOWER_RANK_PROP, "true"))) {
          StageRankingStore.recordChaosTowerClear(
              dao, row.characterId(), playerName, classType, level,
              metrics.clearedSectors(), metrics.scorePoint(), metrics.clearTimeMs(), metrics.dps(), overcome);
        }
      } else if (isArena) {
        outcome = StageRankingStore.recordArenaClearOutcome(
            dao, row.characterId(), playerName, classType, level,
            metrics.clearedSectors(), metrics.scorePoint(), metrics.clearTimeMs(), metrics.dps(), overcome);
        if (outcome != StageRankingStore.RecordOutcome.WRITE_FAILED
            && outcome != StageRankingStore.RecordOutcome.SKIPPED_INVALID) {
          StageGradedRewardStore.recordGradedClear(
              dao, row.characterId(), StageGradedRewardStore.DEFAULT_GRADED_STAGE,
              metrics.clearedSectors(), Math.max(1, classType), metrics.clearTimeMs());
        }
      }
      if (outcome == StageRankingStore.RecordOutcome.WRITE_FAILED) {
        log.warn("G12 bridge ranking write failed char={} run={} stage={}", row.characterId(), row.runId(), stageId);
        return StageRankingStore.RecordOutcome.WRITE_FAILED;
      }
      if (outcome != StageRankingStore.RecordOutcome.SKIPPED_INVALID
          && !StageGradedRewardStore.DEFAULT_GRADED_STAGE.equals(stageId)) {
        StageGradedRewardStore.recordGradedClear(
            dao, row.characterId(), stageId, metrics.clearedSectors(), Math.max(1, classType), metrics.clearTimeMs());
      }
      return outcome;
    } catch (RuntimeException failure) {
      log.warn(
          "G12 bridge ranking sync aborted for retry char={} run={} stage={} err={}",
          row.characterId(), row.runId(), stageId, failure.getMessage());
      return StageRankingStore.RecordOutcome.WRITE_FAILED;
    }
  }

  private static boolean claimSyncCursor(
      P12WaveStateDao dao, int characterId, String runId, long nowMs) {
    return dao.runAtomic(true, conn -> {
      try (Statement stmt = conn.createStatement()) {
        stmt.execute(CREATE_CURSOR_TABLE_SQL);
      }
      String sql =
          "INSERT OR IGNORE INTO g12_clear_sync_cursor (character_id, run_id, synced_at) "
              + "VALUES (?, ?, ?)";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        ps.setString(2, runId);
        ps.setLong(3, nowMs);
        return ps.executeUpdate() == 1;
      }
    });
  }

  private static Set<String> loadExistingEventRuleKeys(P12WaveStateDao dao) {
    Set<String> keys = new HashSet<>();
    try (Connection conn = dao.database().open()) {
      if (!StageEventLimitStore.tableExists(conn, "g12_account_stage_limit_rule")) {
        return keys;
      }
      String sql = "SELECT stage_key FROM g12_account_stage_limit_rule";
      try (PreparedStatement ps = conn.prepareStatement(sql);
          ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          keys.add(rs.getString(1));
        }
      }
      return keys;
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load g12_account_stage_limit_rule keys", failure);
    }
  }

  private static boolean isMonsterWaveStage(String stageId) {
    String upper = stageId.toUpperCase(Locale.ROOT);
    return upper.contains("MONSTERWAVE")
        || upper.contains("MONSTER_WAVE")
        || upper.startsWith("WAVE")
        || upper.contains("_WAVE");
  }

  private static boolean isChaosTowerStage(String stageId) {
    String upper = stageId.toUpperCase(Locale.ROOT);
    return upper.contains("CHAOS") || upper.contains("TOWER");
  }

  private static boolean isArenaStage(String stageId) {
    String upper = stageId.toUpperCase(Locale.ROOT);
    return upper.contains("ARENA")
        || upper.contains("GRADED")
        || upper.contains("INFINITE");
  }

  private static boolean isTownStage(String stageId) {
    String lower = stageId.toLowerCase(Locale.ROOT);
    return lower.contains("village") || lower.contains("town");
  }

  private static int deriveClearedSectors(String difficulty) {
    if (difficulty == null || difficulty.isBlank()) {
      return 1;
    }
    String upper = difficulty.trim().toUpperCase(Locale.ROOT);
    int trailing = parseTrailingPositiveInt(upper);
    if (trailing > 0) {
      return trailing;
    }
    return switch (upper) {
      case "CHALLENGE" -> 2;
      case "MASTER" -> 3;
      case "HELL" -> 4;
      case "UBERNORMAL" -> 5;
      case "UBERCHALLENGE" -> 6;
      case "UBERMASTER" -> 7;
      case "UBERHELL" -> 8;
      case "HERO" -> 9;
      default -> 1;
    };
  }

  private static int parseTrailingPositiveInt(String text) {
    int end = text.length();
    int start = end;
    while (start > 0 && Character.isDigit(text.charAt(start - 1))) {
      start--;
    }
    if (start == end) {
      return 0;
    }
    try {
      int value = Integer.parseInt(text.substring(start, end));
      return Math.max(0, value);
    } catch (NumberFormatException overflow) {
      return 0;
    }
  }

  private static int deriveScorePoint(int clearedSectors, long clearExp, long clearGold) {
    long rewardSum = Math.max(0L, clearExp) + Math.max(0L, clearGold);
    long base = Math.max(1L, clearedSectors) * 1000L;
    return (int) Math.min(Integer.MAX_VALUE, Math.max(base, rewardSum));
  }

  private static boolean isOvercomeDifficulty(String difficulty, int clearedSectors) {
    if (clearedSectors >= 4) {
      return true;
    }
    if (difficulty == null) {
      return false;
    }
    String upper = difficulty.toUpperCase(Locale.ROOT);
    return upper.contains("HERO") || upper.contains("HELL") || upper.contains("INFINITE");
  }

  private static String resolvePlayerName(PendingClearRow row, Session session) {
    if (row.playerName() != null && !row.playerName().isBlank()) {
      return row.playerName().trim();
    }
    if (session != null && session.characterId() == row.characterId()) {
      String account = P12CombatStageService.safeAccount(session).trim();
      if (!account.isEmpty()) {
        return account;
      }
    }
    return "Char" + row.characterId();
  }

  private static String firstNonBlank(String... candidates) {
    for (String candidate : candidates) {
      if (candidate != null && !candidate.isBlank()) {
        return candidate.trim();
      }
    }
    return "";
  }
}
