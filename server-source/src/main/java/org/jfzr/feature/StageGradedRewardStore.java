// 【模块职责】管理分级奖励副本通关前置记录、真实 ItemInfo 评级发奖原子事务与单档防重。
// 【上游入口与下游输出】StageVisitRequests 委派 0x7408，StageRankingStore 查已领档位；读写 g12_graded_*、背包与角色成长表。
// 【线程模型与不变量】建表独立提交，发奖/扣重/入包/经验升级同事务原子提交或整单回滚；严禁伪造 ItemInfo 外物品或重复领奖。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更分级领奖规则后运行 StageGradedRewardAtomicityRegression、LoopG12StageRankingEventRegression 与 StageRankingHardeningRegression。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;

public final class StageGradedRewardStore {
  public static final String DEFAULT_GRADED_STAGE = "ARENA_GRADED";
  public static final long BASE_TIER_EXP = 1000L;

  public record OpcodeAliasCheckpoint(
      String packetName, String direction, int wireSchemaOpcode, int formulaHashOpcode) {}

  private static final List<OpcodeAliasCheckpoint> OPCODE_ALIAS_CHECKPOINTS =
      List.of(
          new OpcodeAliasCheckpoint("RequestGradedReward", "C2S", 0x7408, 0xA97D),
          new OpcodeAliasCheckpoint("GradedRewardStageEnd", "S2C", 0x33B0, 0x8FF0),
          new OpcodeAliasCheckpoint("ListAccountStageLimit", "S2C", 0x70C4, 0x6040));

  private static final String[] SCHEMA_DDL = {
    "CREATE TABLE IF NOT EXISTS g12_graded_stage_progress ("
        + "character_id INTEGER NOT NULL, "
        + "stage_id TEXT NOT NULL, "
        + "cleared_sectors INTEGER NOT NULL DEFAULT 0, "
        + "mvp_class_type INTEGER NOT NULL DEFAULT 1, "
        + "last_clear_time_ms INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY (character_id, stage_id))",
    "CREATE TABLE IF NOT EXISTS g12_graded_reward_claim ("
        + "character_id INTEGER NOT NULL, "
        + "stage_id TEXT NOT NULL, "
        + "reward_tier INTEGER NOT NULL, "
        + "claimed_at INTEGER NOT NULL, "
        + "PRIMARY KEY (character_id, stage_id, reward_tier))",
    "CREATE TABLE IF NOT EXISTS g12_graded_reward_ledger ("
        + "character_id INTEGER NOT NULL, "
        + "stage_id TEXT NOT NULL, "
        + "reward_tier INTEGER NOT NULL, "
        + "exp_granted INTEGER NOT NULL, "
        + "item_id TEXT NOT NULL, "
        + "item_count INTEGER NOT NULL, "
        + "granted_at INTEGER NOT NULL, "
        + "PRIMARY KEY (character_id, stage_id, reward_tier))",
    "CREATE TABLE IF NOT EXISTS g12_graded_reward_config ("
        + "stage_id TEXT NOT NULL, "
        + "reward_tier INTEGER NOT NULL, "
        + "item_id TEXT NOT NULL DEFAULT '', "
        + "item_count INTEGER NOT NULL DEFAULT 0, "
        + "exp_granted INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY (stage_id, reward_tier))",
    "CREATE TABLE IF NOT EXISTS p12_progression_state ("
        + "character_id INTEGER NOT NULL, "
        + "state_key TEXT NOT NULL, "
        + "state_value TEXT NOT NULL DEFAULT '', "
        + "level_value INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY (character_id, state_key))"
  };

  private StageGradedRewardStore() {}

  private record GradedClaimOutcome(
      boolean granted,
      int tier,
      int mvpClass,
      long expGranted,
      String itemId,
      int itemCount,
      List<FeatureDb.InventoryChange> inventoryChanges,
      CharacterProgressionDao.Change progressionChange) {
    private static GradedClaimOutcome rejected() {
      return new GradedClaimOutcome(false, 0, 0, 0L, "", 0, List.of(), null);
    }
  }

  public static List<OpcodeAliasCheckpoint> opcodeAliasCheckpoints() {
    return OPCODE_ALIAS_CHECKPOINTS;
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      for (String ddl : SCHEMA_DDL) {
        stmt.execute(ddl);
      }
    }
  }

  private static void ensureSchemaCommitted(P12WaveStateDao dao) {
    dao.runAtomic(
        true,
        conn -> {
          ensureSchema(conn);
          return null;
        });
  }

  public static void configureTierReward(
      P12WaveStateDao dao,
      String stageId,
      int tier,
      String itemId,
      int itemCount,
      long expGranted) {
    if (dao == null
        || tier <= 0
        || tier > StageRankingStore.MAX_CLEAR_SECTORS
        || itemCount < 0
        || expGranted < 0L) {
      return;
    }
    String safeStage =
        stageId == null || stageId.isBlank()
            ? DEFAULT_GRADED_STAGE
            : canonicalizeGradedStageId(stageId);
    if (safeStage == null) {
      return;
    }
    String safeItem = itemId == null ? "" : itemId.trim();
    int safeCount = safeItem.isEmpty() ? 0 : itemCount;
    long now = StageEventLimitStore.currentMillis();
    ensureSchemaCommitted(dao);
    dao.runAtomic(
        true,
        conn -> {
          String sql =
              "INSERT INTO g12_graded_reward_config "
                  + "(stage_id, reward_tier, item_id, item_count, exp_granted, updated_at) "
                  + "VALUES (?, ?, ?, ?, ?, ?) "
                  + "ON CONFLICT(stage_id, reward_tier) DO UPDATE SET "
                  + "item_id = excluded.item_id, "
                  + "item_count = excluded.item_count, "
                  + "exp_granted = excluded.exp_granted, "
                  + "updated_at = excluded.updated_at";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, safeStage);
            ps.setInt(2, tier);
            ps.setString(3, safeItem);
            ps.setInt(4, safeCount);
            ps.setLong(5, expGranted);
            ps.setLong(6, now);
            ps.executeUpdate();
          }
          return null;
        });
  }

  public static void recordGradedClear(
      P12WaveStateDao dao,
      int characterId,
      String stageId,
      int clearedSectors,
      int mvpClassType,
      long clearTimeMs) {
    if (dao == null
        || characterId <= 0
        || clearedSectors <= 0
        || clearedSectors > StageRankingStore.MAX_CLEAR_SECTORS
        || clearTimeMs < 0L) {
      return;
    }
    String safeStage = canonicalizeGradedStageId(stageId);
    if (safeStage == null) {
      return;
    }
    int safeClass = Math.max(1, mvpClassType);
    long now = StageEventLimitStore.currentMillis();
    ensureSchemaCommitted(dao);
    dao.runAtomic(
        true,
        conn -> {
          String sql =
              "INSERT INTO g12_graded_stage_progress "
                  + "(character_id, stage_id, cleared_sectors, mvp_class_type, last_clear_time_ms, updated_at) "
                  + "VALUES (?, ?, ?, ?, ?, ?) "
                  + "ON CONFLICT(character_id, stage_id) DO UPDATE SET "
                  + "cleared_sectors = MAX(g12_graded_stage_progress.cleared_sectors, excluded.cleared_sectors), "
                  + "mvp_class_type = excluded.mvp_class_type, "
                  + "last_clear_time_ms = excluded.last_clear_time_ms, "
                  + "updated_at = excluded.updated_at";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, characterId);
            ps.setString(2, safeStage);
            ps.setInt(3, clearedSectors);
            ps.setInt(4, safeClass);
            ps.setLong(5, clearTimeMs);
            ps.setLong(6, now);
            ps.executeUpdate();
          }
          return null;
        });
  }

  public static int maxClaimedGradedTier(P12WaveStateDao dao, int characterId, String stageId) {
    if (dao == null || characterId <= 0) {
      return 0;
    }
    String safeStage =
        stageId == null || stageId.isBlank()
            ? DEFAULT_GRADED_STAGE
            : canonicalizeGradedStageId(stageId);
    if (safeStage == null) {
      return 0;
    }
    try (Connection conn = dao.database().open()) {
      if (!StageEventLimitStore.tableExists(conn, "g12_graded_reward_claim")) {
        return 0;
      }
      String sql =
          "SELECT COALESCE(MAX(reward_tier), 0) FROM g12_graded_reward_claim "
              + "WHERE character_id = ? AND stage_id = ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        ps.setString(2, safeStage);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getInt(1) : 0;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read claimed graded tier", failure);
    }
  }

  static void handleGradedReward(
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (dao == null
        || characterId <= 0
        || clientSession == null
        || clientSession.characterId() != characterId
        || packet == null) {
      rejectGradedReward(overrides);
      return;
    }
    Packet business;
    try {
      business = SocialBody.businessPacket(clientSession, packet);
    } catch (BusinessRejectionException rejected) {
      rejectGradedReward(overrides);
      return;
    }
    byte[] body = business.body() == null ? new byte[0] : business.body();
    String parsedStage = P12WireDecoders.tryReadWideStringAt(body, 0).trim();
    int requestedTier = parseGradedTier(body, parsedStage);
    String stageId = resolveGradedStageId(parsedStage, clientSession);
    if (stageId == null) {
      rejectGradedReward(overrides);
      return;
    }
    long now = StageEventLimitStore.currentMillis();
    ensureSchemaCommitted(dao);
    GradedClaimOutcome outcome;
    try {
      outcome =
          dao.runAtomic(
              true, conn -> claimGradedRewardAtomic(conn, characterId, stageId, requestedTier, now));
    } catch (BusinessRejectionException rejected) {
      rejectGradedReward(overrides);
      return;
    }
    if (!outcome.granted()) {
      rejectGradedReward(overrides);
      return;
    }
    applyGrantedOverrides(characterId, clientSession, outcome, overrides);
  }

  private static void applyGrantedOverrides(
      int characterId,
      Session clientSession,
      GradedClaimOutcome outcome,
      Map<String, Object> overrides) {
    String playerId = P12CombatStageService.safeAccount(clientSession);
    overrides.put("MvpPlayerId", playerId);
    overrides.put("MvpPlayerClass", outcome.mvpClass());
    overrides.put("ClearedSectorCount", (long) outcome.tier());
    if (outcome.expGranted() > 0L) {
      String expKey = playerId.isEmpty() ? "CHAR_" + characterId : playerId;
      overrides.put("Exps", encodeSingleMap(expKey, outcome.expGranted()));
    }
    if (!outcome.itemId().isEmpty() && outcome.itemCount() > 0) {
      overrides.put("SectorRewardItems", encodeSingleMap(outcome.itemId(), outcome.itemCount()));
    }
    if (!outcome.inventoryChanges().isEmpty()) {
      overrides.put(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY, outcome.inventoryChanges());
    }
    if (outcome.progressionChange() != null && outcome.progressionChange().applied()) {
      overrides.put(P12StockSaveBridge.PROGRESSION_SYNC_KEY, outcome.progressionChange());
    }
  }

  private static GradedClaimOutcome claimGradedRewardAtomic(
      Connection conn, int characterId, String stageId, int requestedTier, long now)
      throws SQLException {
    if (!DEFAULT_GRADED_STAGE.equals(stageId)) {
      return GradedClaimOutcome.rejected();
    }
    int[] progress = loadGradedProgress(conn, characterId, stageId);
    int clearedSectors = progress[0];
    int mvpClass = progress[1];
    int targetTier = requestedTier > 0 ? requestedTier : clearedSectors;
    if (clearedSectors <= 0
        || clearedSectors > StageRankingStore.MAX_CLEAR_SECTORS
        || targetTier <= 0
        || targetTier > clearedSectors
        || targetTier > StageRankingStore.MAX_CLEAR_SECTORS) {
      return GradedClaimOutcome.rejected();
    }
    if (!insertClaimRow(conn, characterId, stageId, targetTier, now)) {
      return GradedClaimOutcome.rejected();
    }
    StageGradedRewardCatalog.TierReward reward =
        StageGradedRewardCatalog.resolveTierReward(conn, stageId, targetTier);
    List<FeatureDb.InventoryChange> changes =
        StageGradedRewardCatalog.grantInventoryItemStrict(
            conn, characterId, reward.itemId(), reward.itemCount());
    CharacterProgressionDao.Change expChange =
        StageGradedRewardExp.applyInTx(conn, characterId, stageId, targetTier, reward.expGranted());
    long actualExp = (expChange != null && expChange.applied()) ? expChange.amount() : 0L;
    String actualItemId = changes.isEmpty() ? "" : reward.itemId();
    int actualItemCount = changes.isEmpty() ? 0 : reward.itemCount();
    insertRewardLedger(
        conn, characterId, stageId, targetTier, actualExp, actualItemId, actualItemCount, now);
    upsertGradedLastTier(conn, characterId, stageId, targetTier, now);
    return new GradedClaimOutcome(
        true, targetTier, mvpClass, actualExp, actualItemId, actualItemCount, changes, expChange);
  }

  private static void upsertGradedLastTier(
      Connection conn, int characterId, String stageId, int tier, long now) throws SQLException {
    String sql =
        "INSERT INTO p12_progression_state "
            + "(character_id, state_key, state_value, level_value, updated_at) "
            + "VALUES (?, 'graded_reward_last_tier', ?, ?, ?) "
            + "ON CONFLICT(character_id, state_key) DO UPDATE SET "
            + "state_value = excluded.state_value, "
            + "level_value = MAX(level_value, excluded.level_value), "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, stageId);
      ps.setInt(3, tier);
      ps.setLong(4, now);
      ps.executeUpdate();
    }
  }

  private static int[] loadGradedProgress(Connection conn, int characterId, String stageId)
      throws SQLException {
    int clearedSectors = 0;
    int mvpClass = 1;
    String selectSql =
        "SELECT cleared_sectors, mvp_class_type FROM g12_graded_stage_progress "
            + "WHERE character_id = ? AND stage_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
      ps.setInt(1, characterId);
      ps.setString(2, stageId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          clearedSectors = rs.getInt(1);
          mvpClass = Math.max(1, rs.getInt(2));
        }
      }
    }
    if (clearedSectors <= 0 && DEFAULT_GRADED_STAGE.equals(stageId)) {
      clearedSectors = StageRankingStore.loadArenaClearedSectors(conn, characterId);
    }
    return new int[] {clearedSectors, mvpClass};
  }

  private static boolean insertClaimRow(
      Connection conn, int characterId, String stageId, int tier, long now) throws SQLException {
    String claimSql =
        "INSERT OR IGNORE INTO g12_graded_reward_claim "
            + "(character_id, stage_id, reward_tier, claimed_at) VALUES (?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(claimSql)) {
      ps.setInt(1, characterId);
      ps.setString(2, stageId);
      ps.setInt(3, tier);
      ps.setLong(4, now);
      return ps.executeUpdate() == 1;
    }
  }

  private static void insertRewardLedger(
      Connection conn,
      int characterId,
      String stageId,
      int tier,
      long expGranted,
      String itemId,
      int itemCount,
      long now)
      throws SQLException {
    String sql =
        "INSERT INTO g12_graded_reward_ledger "
            + "(character_id, stage_id, reward_tier, exp_granted, item_id, item_count, granted_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, stageId);
      ps.setInt(3, tier);
      ps.setLong(4, expGranted);
      ps.setString(5, itemId);
      ps.setInt(6, itemCount);
      ps.setLong(7, now);
      ps.executeUpdate();
    }
  }

  private static ContainerPayload encodeSingleMap(String key, long value) {
    long clamped = Math.max(0L, Math.min(0xFFFFFFFFL, value));
    byte[] keyBytes = RoleListBuilder.wstr(key);
    byte[] valBytes = new PacketWriter().u32(clamped).toByteArray();
    return ContainerPayload.mapOf(List.of(Map.entry(keyBytes, valBytes)));
  }

  private static int parseGradedTier(byte[] body, String parsedStage) {
    if (!parsedStage.isEmpty()) {
      int next = P12WireDecoders.nextWideStringOffset(body, 0);
      return next > 0 && next + 4 <= body.length ? P12WireDecoders.readIntAt(body, next) : 0;
    }
    return body.length >= 4 ? P12WireDecoders.readIntAt(body, 0) : 0;
  }

  private static String resolveGradedStageId(String parsedStage, Session session) {
    if (!parsedStage.isEmpty()) {
      return canonicalizeGradedStageId(parsedStage);
    }
    String sessionStage = session == null ? null : session.currentStage();
    String canonicalSessionStage = canonicalizeGradedStageId(sessionStage);
    return canonicalSessionStage != null ? canonicalSessionStage : DEFAULT_GRADED_STAGE;
  }

  private static String canonicalizeGradedStageId(String rawStageId) {
    if (rawStageId == null || rawStageId.isBlank()) {
      return null;
    }
    String upper = rawStageId.trim().toUpperCase(Locale.ROOT);
    if (DEFAULT_GRADED_STAGE.equals(upper)) {
      return DEFAULT_GRADED_STAGE;
    }
    if (upper.contains("MONSTERWAVE")
        || upper.contains("MONSTER_WAVE")
        || upper.startsWith("WAVE")
        || upper.contains("_WAVE")
        || upper.contains("CHAOS")
        || upper.contains("TOWER")) {
      return null;
    }
    if (upper.contains("ARENA")
        || upper.contains("GRADED")
        || upper.contains("INFINITE")) {
      return DEFAULT_GRADED_STAGE;
    }
    return null;
  }

  private static void rejectGradedReward(Map<String, Object> overrides) {
    overrides.put("MvpPlayerId", "");
    overrides.put("MvpPlayerClass", 0);
    overrides.put("ClearedSectorCount", 0L);
    overrides.put("zenith.suppressUnresolvedReply", true);
  }
}
