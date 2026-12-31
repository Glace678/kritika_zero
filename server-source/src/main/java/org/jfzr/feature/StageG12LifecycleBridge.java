// 【模块职责】只读同步 stage_clear_commit 至 G12 存储、维护可观战房间生命周期并幂等初始化默认活动本限次规则。
// 【上游入口与下游输出】StageVisitRequests 与 P12CombatReports 调用；只读扫描 stage_clear_commit，写入 G12 持久化表与游标表。
// 【线程模型与不变量】游标占位经 P12WaveStateDao.runAtomic 保证单次计入；缺失源表安全跳过，不吞掉 SQL 异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更同步映射、房间号推导或默认活动本规则后运行 LoopG12StageRankingEventRegression 与 P12AllWavesRegression。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.ItemHash;
import org.jfzr.redteam.guards.L061_StageSettlementModeGuard;
import org.jfzr.redteam.guards.L061_StageSettlementModeGuard_PR1189;
import org.jfzr.redteam.guards.L084_G12AtomicProgressGuard;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class StageG12LifecycleBridge {
  private static final Logger log = LoggerFactory.getLogger(StageG12LifecycleBridge.class);
  public static final String CHAOS_TOWER_RANK_PROP = "jfzr.ranking.chaosTowerWrite";
  private static final int SYNC_BATCH_LIMIT = 128;

  private static final String CLAIM_CURSOR_SQL =
      "INSERT OR IGNORE INTO g12_clear_sync_cursor (character_id, run_id, synced_at) "
          + "VALUES (?, ?, ?)";

  private record DefaultEventRule(
      String stageKey, int dailyLimit, int weeklyLimit, boolean enabled, int minLevel) {}

  private record PendingClearRow(
      int characterId,
      String runId,
      String stageId,
      String difficulty,
      double clearTimeSec,
      long clearExp,
      long clearGold,
      int clearedSectors,
      long baseClearExp,
      long baseClearGold,
      long combatScore,
      String playerName,
      int classType,
      int level) {}

  private record CommitColumns(
      boolean hasClearedSectors, boolean hasBaseClearExp, boolean hasBaseClearGold) {}

  private record CharacterColumns(boolean hasName, boolean hasClassId, boolean hasLevel) {}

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
    List<PendingClearRow> pending = loadPendingClears(dao, filterCharacterId);
    if (pending.isEmpty()) {
      return 0;
    }
    ensureSyncSchemasCommitted(dao);
    int synced = 0;
    long nowMs = System.currentTimeMillis();
    for (PendingClearRow row : pending) {
      if (applyPendingRow(dao, row, session, nowMs)) {
        synced++;
      }
    }
    return synced;
  }

  private static void ensureSyncSchemasCommitted(P12WaveStateDao dao) {
    L084_G12AtomicProgressGuard.ensureSchemaCommitted(dao);
    StageRankingStore.ensureSchemaCommitted(dao);
    StageGradedRewardStore.ensureSchemaCommitted(dao);
  }

  private static List<PendingClearRow> loadPendingClears(
      P12WaveStateDao dao, int filterCharacterId) {
    try (Connection conn = dao.database().open()) {
      if (!StageEventLimitStore.tableExists(conn, "stage_clear_commit")) {
        return List.of();
      }
      boolean hasCursor = StageEventLimitStore.tableExists(conn, "g12_clear_sync_cursor");
      CommitColumns commitCols = inspectCommitColumns(conn);
      boolean hasSoloPerfScore = hasSoloPerformanceScoreColumn(conn);
      CharacterColumns charCols = inspectCharacterColumns(conn);
      String sql =
          buildPendingQuerySql(hasCursor, commitCols, hasSoloPerfScore, charCols, filterCharacterId > 0);
      return executePendingQuery(conn, sql, filterCharacterId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to scan stage_clear_commit for G12 sync", failure);
    }
  }

  private static String buildPendingQuerySql(
      boolean hasCursor,
      CommitColumns commitCols,
      boolean hasSoloPerfScore,
      CharacterColumns cols,
      boolean filterByCharacter) {
    String sectorsExpr = commitCols.hasClearedSectors() ? "COALESCE(c.cleared_sectors, 0)" : "0";
    String baseExpExpr = commitCols.hasBaseClearExp() ? "COALESCE(c.base_clear_exp, 0)" : "0";
    String baseGoldExpr = commitCols.hasBaseClearGold() ? "COALESCE(c.base_clear_gold, 0)" : "0";
    String combatScoreExpr = hasSoloPerfScore ? "COALESCE(sp.score, 0)" : "0";
    String nameExpr = cols.hasName() ? "COALESCE(ch.name, '')" : "''";
    String classExpr = cols.hasClassId() ? "COALESCE(ch.class_id, 0)" : "0";
    String levelExpr = cols.hasLevel() ? "COALESCE(ch.level, 1)" : "1";
    StringBuilder sql = new StringBuilder();
    sql.append("SELECT c.character_id, c.run_id, c.stage_id, c.difficulty, ")
        .append("c.clear_time_sec, c.clear_exp, c.clear_gold, ")
        .append(sectorsExpr).append(", ").append(baseExpExpr).append(", ")
        .append(baseGoldExpr).append(", ").append(combatScoreExpr).append(", ")
        .append(nameExpr).append(", ").append(classExpr).append(", ").append(levelExpr)
        .append(" FROM stage_clear_commit c ");
    if (hasCursor) {
      sql.append("LEFT JOIN g12_clear_sync_cursor cur ")
          .append("ON cur.character_id = c.character_id AND cur.run_id = c.run_id ");
    }
    if (hasSoloPerfScore) {
      sql.append("LEFT JOIN solo_run_performance sp ")
          .append("ON sp.character_id = c.character_id AND sp.run_id = c.run_id ");
    }
    if (cols.hasName() || cols.hasClassId() || cols.hasLevel()) {
      sql.append("LEFT JOIN game_character ch ON ch.id = c.character_id ");
    }
    sql.append("WHERE 1=1 ");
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
      Connection conn, String sql, int filterCharacterId) throws SQLException {
    List<PendingClearRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (filterCharacterId > 0) {
        ps.setInt(1, filterCharacterId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(
              new PendingClearRow(
                  rs.getInt(1),
                  rs.getString(2),
                  rs.getString(3),
                  rs.getString(4),
                  rs.getDouble(5),
                  rs.getLong(6),
                  rs.getLong(7),
                  rs.getInt(8),
                  rs.getLong(9),
                  rs.getLong(10),
                  rs.getLong(11),
                  rs.getString(12),
                  rs.getInt(13),
                  rs.getInt(14)));
        }
      }
    }
    return rows;
  }

  private static CommitColumns inspectCommitColumns(Connection conn) throws SQLException {
    boolean hasClearedSectors = false;
    boolean hasBaseClearExp = false;
    boolean hasBaseClearGold = false;
    try (PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(stage_clear_commit)");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        String col = rs.getString(2);
        if ("cleared_sectors".equalsIgnoreCase(col)) {
          hasClearedSectors = true;
        } else if ("base_clear_exp".equalsIgnoreCase(col)) {
          hasBaseClearExp = true;
        } else if ("base_clear_gold".equalsIgnoreCase(col)) {
          hasBaseClearGold = true;
        }
      }
    }
    return new CommitColumns(hasClearedSectors, hasBaseClearExp, hasBaseClearGold);
  }

  private static boolean hasSoloPerformanceScoreColumn(Connection conn) throws SQLException {
    if (!StageEventLimitStore.tableExists(conn, "solo_run_performance")) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(solo_run_performance)");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        if ("score".equalsIgnoreCase(rs.getString(2))) {
          return true;
        }
      }
    }
    return false;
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

  private static boolean applyPendingRow(
      P12WaveStateDao dao, PendingClearRow row, Session session, long nowMs) {
    if (row.characterId() <= 0 || row.runId() == null || row.runId().isBlank()) {
      return false;
    }
    String stageId = row.stageId() == null ? "" : row.stageId().trim();
    if (stageId.isEmpty()) {
      return dao.runAtomic(true, conn -> insertSyncCursorInTx(conn, row.characterId(), row.runId(), nowMs));
    }
    int clearedSectors = resolveClearedSectors(row, stageId, session);
    long clearTimeMs = row.clearTimeSec() > 0.0 ? Math.max(1L, Math.round(row.clearTimeSec() * 1000.0)) : 0L;
    long effectiveBaseExp = row.baseClearExp() > 0L ? row.baseClearExp() : row.clearExp();
    long effectiveBaseGold = row.baseClearGold() > 0L ? row.baseClearGold() : row.clearGold();
    int combatScore = (int) Math.min(StageRankingStore.MAX_SCORE_POINT, Math.max(0L, row.combatScore()));
    int scorePoint =
        L061_StageSettlementModeGuard_PR1189.computeAuthoritativeRankScore(
            combatScore, clearedSectors, effectiveBaseExp, effectiveBaseGold);
    long dps = L061_StageSettlementModeGuard_PR1189.computeDps(scorePoint, clearTimeMs);
    boolean overcome = isOvercomeDifficulty(row.difficulty(), clearedSectors);
    String playerName = resolvePlayerName(row, session);
    int classType = Math.max(0, row.classType());
    int level = Math.max(1, row.level());

    boolean isMonsterWave = isMonsterWaveStage(stageId);
    boolean isChaosTower = !isMonsterWave && isChaosTowerStage(stageId);
    boolean isArena = !isMonsterWave && !isChaosTower && isArenaStage(stageId);
    return dao.runAtomic(
        true,
        conn -> {
          boolean claimed =
              isArena
                  ? L084_G12AtomicProgressGuard.claimCursorAndIncrementInTx(
                      conn, row.characterId(), row.runId(), stageId, nowMs)
                  : insertSyncCursorInTx(conn, row.characterId(), row.runId(), nowMs);
          if (!claimed) {
            return false;
          }
          writeRankingAndGradedInTx(
              conn, row.characterId(), stageId, playerName, classType, level,
              clearedSectors, scorePoint, clearTimeMs, dps, overcome,
              isMonsterWave, isChaosTower, isArena, nowMs);
          return true;
        });
  }

  private static void writeRankingAndGradedInTx(
      Connection conn,
      int characterId,
      String stageId,
      String playerName,
      int classType,
      int level,
      int clearedSectors,
      int scorePoint,
      long clearTimeMs,
      long dps,
      boolean overcome,
      boolean isMonsterWave,
      boolean isChaosTower,
      boolean isArena,
      long nowMs)
      throws SQLException {
    if (isMonsterWave) {
      StageRankingStore.recordClearInTx(
          conn, StageRankingStore.BOARD_MONSTER_WAVE, characterId, playerName, classType, level,
          clearedSectors, scorePoint, clearTimeMs, dps, overcome, nowMs);
    } else if (isChaosTower) {
      if (Boolean.parseBoolean(System.getProperty(CHAOS_TOWER_RANK_PROP, "true"))) {
        StageRankingStore.recordClearInTx(
            conn, StageRankingStore.BOARD_CHAOS_TOWER, characterId, playerName, classType, level,
            clearedSectors, scorePoint, clearTimeMs, dps, overcome, nowMs);
      }
    } else if (isArena) {
      StageRankingStore.recordClearInTx(
          conn, StageRankingStore.BOARD_ARENA, characterId, playerName, classType, level,
          clearedSectors, scorePoint, clearTimeMs, dps, overcome, nowMs);
      StageGradedRewardStore.recordGradedClearInTx(
          conn, characterId, StageGradedRewardStore.DEFAULT_GRADED_STAGE,
          clearedSectors, Math.max(1, classType), clearTimeMs, nowMs);
    }
    if (!StageGradedRewardStore.DEFAULT_GRADED_STAGE.equals(stageId)) {
      StageGradedRewardStore.recordGradedClearInTx(
          conn, characterId, stageId, clearedSectors, Math.max(1, classType), clearTimeMs, nowMs);
    }
  }

  private static boolean insertSyncCursorInTx(
      Connection conn, int characterId, String runId, long nowMs) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(CLAIM_CURSOR_SQL)) {
      ps.setInt(1, characterId);
      ps.setString(2, runId);
      ps.setLong(3, nowMs);
      return ps.executeUpdate() == 1;
    }
  }

  private static int resolveClearedSectors(PendingClearRow row, String stageId, Session session) {
    if (row.clearedSectors() > 0) {
      return L061_StageSettlementModeGuard.resolveAuthoritativeClearedSectors(row.clearedSectors());
    }
    if (session != null
        && session.characterId() == row.characterId()
        && session.clearedSectors() != null
        && !session.clearedSectors().isEmpty()) {
      return L061_StageSettlementModeGuard.resolveAuthoritativeClearedSectors(
          session.clearedSectors(), stageId);
    }
    return L061_StageSettlementModeGuard.MIN_CLEARED_SECTORS;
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
