// 【模块职责】管理混沌之塔按层锁定的 SQLite 随机祝福候选池、活跃层校验、原版契约生效与断线重连恢复。
// 【上游入口与下游输出】供 0x82C2 协议与重连恢复挂载；经 L025TowerBuffCatalogLoader 读取目录并经 P12WaveStateDao 读写 l025_tower_buff_pool。
// 【线程模型与不变量】无共享可变内存态；同 (character_id, run_id, floor) 候选池经 P12WaveStateDao.runAtomic 落盘锁定且仅可领取 1 次。
// 【安全修改指南（供人类与轻量 AI 阅读）】忠于 TowerBuffs.java:137 契约，禁止为脚本或未到期延迟 Buff 写入静态 CombatModifiers；变更后运行 L025HiddenFloorAndBuffPoolTest。

package org.jfzr.expansion.l025;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.combat.CombatModifiers;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

/**
 * Persistent per-floor buff candidate pool enforcing stock TowerBuffs contracts and reconnect
 * recovery via {@link P12WaveStateDao}.
 */
public final class L025TowerBuffPoolStore {
  public static final String EFFECT_APPLIED_IMMEDIATE = "APPLIED_IMMEDIATE";
  public static final String EFFECT_DEFERRED_DELAYED = "DEFERRED_DELAYED";
  public static final String EFFECT_SKIPPED_SCRIPT_NO_HOST = "SKIPPED_SCRIPT_NO_HOST";
  public static final String EFFECT_NOT_APPLIED = "NOT_APPLIED";

  public enum BuffKind {
    IMMEDIATE_STAT, SCRIPT_WHITELISTED, DELAYED_SCHEDULED, RECORDED_UNSUPPORTED
  }

  @FunctionalInterface
  public interface ActiveRunFloorValidator {
    boolean isActiveRunAtFloor(int characterId, String runId, int floor);
  }

  public record BuffKey(String buffId, String level) implements Comparable<BuffKey> {
    public BuffKey {
      buffId = buffId == null ? "" : buffId.trim();
      level = level == null ? "" : level.trim();
    }

    @Override
    public int compareTo(BuffKey other) {
      int idCmp = this.buffId.compareTo(other.buffId);
      if (idCmp != 0) {
        return idCmp;
      }
      if (isNumericLevel(this.level) && isNumericLevel(other.level)) {
        return Long.compare(Long.parseLong(this.level), Long.parseLong(other.level));
      }
      return this.level.compareTo(other.level);
    }

    private static boolean isNumericLevel(String text) {
      return !text.isEmpty() && text.length() <= 18 && text.chars().allMatch(c -> c >= '0' && c <= '9');
    }
  }

  public record BuffEntry(
      String buffId, String level, BuffKind kind, String conditionFunc, String mappedTriggerKey,
      double startTimeSeconds, double durationSeconds, Map<String, Double> statusDeltas, String note) {
    public BuffKey key() {
      return new BuffKey(buffId, level);
    }

    public boolean selectable() {
      return kind != BuffKind.RECORDED_UNSUPPORTED;
    }
  }

  public record DuplicateBuffConflict(BuffKey key, BuffEntry existing, BuffEntry duplicate) {}

  public record BuffCatalog(
      Map<Integer, List<String>> floorPools,
      Map<BuffKey, BuffEntry> entriesByKey,
      Map<String, List<BuffEntry>> entriesByBuffId,
      Map<String, BuffEntry> entries,
      List<BuffEntry> recordedUnsupported,
      List<DuplicateBuffConflict> duplicateConflicts) {
    public BuffEntry findEntry(String buffId, String level) {
      return entriesByKey.get(new BuffKey(buffId, level));
    }

    public List<BuffEntry> findByBuffId(String buffId) {
      return entriesByBuffId.getOrDefault(buffId, List.of());
    }

    public List<String> selectableForFloor(int floor) {
      List<String> raw = floorPools.get(floor);
      if (raw == null || raw.isEmpty()) {
        return List.of();
      }
      List<String> out = new ArrayList<>();
      for (String id : raw) {
        BuffEntry entry = entries.get(id);
        if (entry != null && entry.selectable()) {
          out.add(id);
        }
      }
      return List.copyOf(out);
    }
  }

  public record PoolSnapshot(
      int characterId, String runId, int floor, List<String> candidateBuffIds,
      String claimedBuffId, boolean loadedFromPersistence, long updatedAt) {}

  public record ScheduledBuffActivation(
      String buffId, String level, long startsAtNanos, long expiresAtNanos,
      boolean permanent, Map<String, Double> statusDeltas) {
    public boolean isDue(long nowNanos) {
      return nowNanos >= startsAtNanos && (permanent || nowNanos < expiresAtNanos);
    }
  }

  public record ClaimResult(
      boolean accepted, String reason, String claimedBuffId, BuffEntry buffEntry,
      List<String> candidateBuffIds, String effectStatus, ScheduledBuffActivation scheduledActivation) {
    private static ClaimResult rejected(
        String reason, String claimedId, BuffEntry entry, List<String> candidates) {
      return new ClaimResult(false, reason, claimedId, entry, candidates, EFFECT_NOT_APPLIED, null);
    }
  }

  public record RestoreResult(
      int restoredCount, int expiredCount, int skippedScriptCount,
      List<String> restoredBuffIds, List<ScheduledBuffActivation> pendingDelayedBuffs) {}

  private record EffectOutcome(String status, ScheduledBuffActivation scheduled) {}

  private record ClaimedRow(int floor, String buffId, long claimedAtNanos, boolean hasClaimedAt) {}

  public void ensureSchema(P12WaveStateDao dao) {
    Objects.requireNonNull(dao, "dao");
    dao.runAtomic(true, conn -> {
      ensureSchemaOnConnection(conn);
      return null;
    });
  }

  private static void ensureSchemaOnConnection(Connection conn) throws SQLException {
    String ddl =
        "CREATE TABLE IF NOT EXISTS l025_tower_buff_pool ("
            + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, floor INTEGER NOT NULL, "
            + "candidate_buff_ids TEXT NOT NULL, claimed_buff_id TEXT, claimed_at INTEGER, "
            + "updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, run_id, floor))";
    try (Statement st = conn.createStatement()) {
      st.execute(ddl);
      if (!hasColumn(conn, "l025_tower_buff_pool", "claimed_at")) {
        st.execute("ALTER TABLE l025_tower_buff_pool ADD COLUMN claimed_at INTEGER");
      }
    }
  }

  private static boolean hasColumn(Connection conn, String table, String column) throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  public static BuffCatalog loadCatalog(Path resourceRoot) {
    return L025TowerBuffCatalogLoader.load(resourceRoot);
  }

  public PoolSnapshot drawOrLoadPool(
      P12WaveStateDao dao, int characterId, String runId, int floor,
      int candidateCount, BuffCatalog catalog, ActiveRunFloorValidator validator) {
    validateKey(dao, characterId, runId, floor);
    Objects.requireNonNull(catalog, "catalog");
    Objects.requireNonNull(validator, "validator");
    if (candidateCount < 1) {
      throw new IllegalArgumentException("candidateCount must be >= 1");
    }
    if (!validator.isActiveRunAtFloor(characterId, runId, floor)) {
      throw new BusinessRejectionException("INACTIVE_RUN_OR_FLOOR_MISMATCH");
    }
    return dao.runAtomic(
        true, conn -> drawOrLoadInTxn(conn, characterId, runId, floor, candidateCount, catalog));
  }

  public ClaimResult claimBuff(
      P12WaveStateDao dao, int characterId, String runId, int floor, String requestedBuffId,
      BuffCatalog catalog, CombatModifiers modifiers, long nowNanos,
      ActiveRunFloorValidator validator) {
    validateKey(dao, characterId, runId, floor);
    Objects.requireNonNull(catalog, "catalog");
    Objects.requireNonNull(validator, "validator");
    if (!validator.isActiveRunAtFloor(characterId, runId, floor)) {
      return ClaimResult.rejected("INACTIVE_RUN_OR_FLOOR_MISMATCH", null, null, List.of());
    }
    ClaimResult result = dao.runAtomic(
        true, conn -> claimInTxn(conn, characterId, runId, floor, requestedBuffId, catalog, nowNanos));
    if (!result.accepted() || result.buffEntry() == null) {
      return result;
    }
    EffectOutcome outcome = applyEffect(result.buffEntry(), modifiers, nowNanos);
    return new ClaimResult(
        true, result.reason(), result.claimedBuffId(), result.buffEntry(),
        result.candidateBuffIds(), outcome.status(), outcome.scheduled());
  }

  public RestoreResult restoreClaimedBuffs(
      P12WaveStateDao dao, int characterId, String runId,
      BuffCatalog catalog, CombatModifiers modifiers, long nowNanos) {
    Objects.requireNonNull(dao, "dao");
    Objects.requireNonNull(catalog, "catalog");
    Objects.requireNonNull(modifiers, "modifiers");
    if (characterId <= 0 || runId == null || runId.isBlank()) {
      throw new IllegalArgumentException("Valid characterId and runId are required");
    }
    List<ClaimedRow> rows = dao.runRead(conn -> readClaimedRows(conn, characterId, runId));
    List<String> restoredIds = new ArrayList<>();
    List<ScheduledBuffActivation> pendingDelayed = new ArrayList<>();
    int expiredCount = 0;
    int skippedScriptCount = 0;
    for (ClaimedRow row : rows) {
      BuffEntry entry = catalog.entries().get(row.buffId());
      if (entry == null || !entry.selectable() || entry.statusDeltas().isEmpty()) {
        continue;
      }
      if (entry.kind() == BuffKind.SCRIPT_WHITELISTED) {
        skippedScriptCount++;
        continue;
      }
      if (restoreSingleRow(entry, row, modifiers, nowNanos, restoredIds, pendingDelayed) < 0) {
        expiredCount++;
      }
    }
    return new RestoreResult(
        restoredIds.size(), expiredCount, skippedScriptCount,
        List.copyOf(restoredIds), List.copyOf(pendingDelayed));
  }

  public static boolean activateScheduledIfDue(
      ScheduledBuffActivation scheduled, CombatModifiers modifiers, long nowNanos) {
    if (scheduled == null || modifiers == null || !scheduled.isDue(nowNanos)) {
      return false;
    }
    if (scheduled.permanent()) {
      modifiers.putPermanent(scheduled.buffId(), scheduled.statusDeltas());
      return true;
    }
    modifiers.put(scheduled.buffId(), scheduled.statusDeltas(), scheduled.expiresAtNanos());
    return true;
  }

  private static int restoreSingleRow(
      BuffEntry entry, ClaimedRow row, CombatModifiers modifiers, long nowNanos,
      List<String> restoredIds, List<ScheduledBuffActivation> pendingDelayed) {
    if (entry.kind() == BuffKind.IMMEDIATE_STAT && entry.startTimeSeconds() <= 0.0) {
      if (entry.durationSeconds() >= 0.0 && !row.hasClaimedAt()) {
        return -1;
      }
      long elapsed = row.hasClaimedAt() ? Math.max(0L, nowNanos - row.claimedAtNanos()) : 0L;
      return applyRemainingTimed(entry, modifiers, nowNanos, elapsed, restoredIds);
    }
    if (entry.kind() != BuffKind.DELAYED_SCHEDULED || !row.hasClaimedAt()) {
      return entry.kind() == BuffKind.DELAYED_SCHEDULED ? -1 : 0;
    }
    long delayNanos = Math.round(Math.max(0.0, entry.startTimeSeconds()) * 1e9);
    long elapsedNanos = Math.max(0L, nowNanos - row.claimedAtNanos());
    if (elapsedNanos < delayNanos) {
      pendingDelayed.add(buildScheduledActivation(entry, nowNanos, elapsedNanos));
      return 0;
    }
    return applyRemainingTimed(entry, modifiers, nowNanos, elapsedNanos - delayNanos, restoredIds);
  }

  private static int applyRemainingTimed(
      BuffEntry entry, CombatModifiers modifiers, long nowNanos,
      long activeElapsedNanos, List<String> restoredIds) {
    if (entry.durationSeconds() < 0.0) {
      modifiers.putPermanent(entry.buffId(), entry.statusDeltas());
      restoredIds.add(entry.buffId());
      return 1;
    }
    long remainingNanos = Math.round(entry.durationSeconds() * 1e9) - activeElapsedNanos;
    if (remainingNanos <= 0L) {
      return -1;
    }
    modifiers.put(entry.buffId(), entry.statusDeltas(), nowNanos + remainingNanos);
    restoredIds.add(entry.buffId());
    return 1;
  }

  private PoolSnapshot drawOrLoadInTxn(
      Connection conn, int characterId, String runId, int floor,
      int candidateCount, BuffCatalog catalog) throws SQLException {
    PoolSnapshot existing = readPoolRow(conn, characterId, runId, floor);
    if (existing != null) {
      return existing;
    }
    List<String> eligible = catalog.selectableForFloor(floor);
    if (eligible.isEmpty()) {
      throw new IllegalStateException("No selectable buffs configured for floor " + floor);
    }
    List<String> drawn =
        L025TowerBuffCatalogLoader.deterministicDraw(eligible, characterId, runId, floor, candidateCount);
    long now = System.currentTimeMillis();
    insertPoolRow(conn, characterId, runId, floor, drawn, now);
    return new PoolSnapshot(characterId, runId, floor, drawn, null, false, now);
  }

  private ClaimResult claimInTxn(
      Connection conn, int characterId, String runId, int floor,
      String requestedBuffId, BuffCatalog catalog, long nowNanos) throws SQLException {
    PoolSnapshot pool = readPoolRow(conn, characterId, runId, floor);
    if (pool == null) {
      return ClaimResult.rejected("POOL_NOT_DRAWN", null, null, List.of());
    }
    if (pool.claimedBuffId() != null && !pool.claimedBuffId().isBlank()) {
      return ClaimResult.rejected(
          "ALREADY_CLAIMED", pool.claimedBuffId(),
          catalog.entries().get(pool.claimedBuffId()), pool.candidateBuffIds());
    }
    String chosenId = resolveChosenBuffId(requestedBuffId, pool.candidateBuffIds());
    if (chosenId == null) {
      return ClaimResult.rejected("BUFF_NOT_IN_CANDIDATE_POOL", null, null, pool.candidateBuffIds());
    }
    BuffEntry entry = catalog.entries().get(chosenId);
    if (entry == null || !entry.selectable()) {
      return ClaimResult.rejected("BUFF_NOT_SELECTABLE", null, entry, pool.candidateBuffIds());
    }
    updateClaimedRow(conn, characterId, runId, floor, chosenId, nowNanos, System.currentTimeMillis());
    return new ClaimResult(
        true, "CLAIMED", chosenId, entry, pool.candidateBuffIds(), EFFECT_NOT_APPLIED, null);
  }

  private static String resolveChosenBuffId(String requestedBuffId, List<String> candidates) {
    if (candidates.isEmpty()) {
      return null;
    }
    if (requestedBuffId == null || requestedBuffId.isBlank()) {
      return candidates.get(0);
    }
    return candidates.contains(requestedBuffId) ? requestedBuffId : null;
  }

  private static EffectOutcome applyEffect(
      BuffEntry entry, CombatModifiers modifiers, long nowNanos) {
    if (entry.statusDeltas().isEmpty()) {
      return new EffectOutcome(EFFECT_NOT_APPLIED, null);
    }
    if (entry.kind() == BuffKind.SCRIPT_WHITELISTED) {
      // 忠于 TowerBuffs.java:137 原版契约：无真实触发宿主时禁止写入静态属性。
      return new EffectOutcome(EFFECT_SKIPPED_SCRIPT_NO_HOST, null);
    }
    if (entry.kind() == BuffKind.DELAYED_SCHEDULED) {
      return new EffectOutcome(EFFECT_DEFERRED_DELAYED, buildScheduledActivation(entry, nowNanos, 0L));
    }
    if (entry.kind() != BuffKind.IMMEDIATE_STAT || entry.startTimeSeconds() > 0.0 || modifiers == null) {
      return new EffectOutcome(EFFECT_NOT_APPLIED, null);
    }
    if (entry.durationSeconds() < 0.0) {
      modifiers.putPermanent(entry.buffId(), entry.statusDeltas());
    } else {
      modifiers.put(entry.buffId(), entry.statusDeltas(), nowNanos + Math.round(entry.durationSeconds() * 1e9));
    }
    return new EffectOutcome(EFFECT_APPLIED_IMMEDIATE, null);
  }

  private static ScheduledBuffActivation buildScheduledActivation(
      BuffEntry entry, long nowNanos, long elapsedNanos) {
    long delayNanos = Math.round(Math.max(0.0, entry.startTimeSeconds()) * 1e9);
    long startsAtNanos = nowNanos + Math.max(0L, delayNanos - elapsedNanos);
    boolean permanent = entry.durationSeconds() < 0.0;
    long expiresAtNanos =
        permanent ? Long.MAX_VALUE : startsAtNanos + Math.round(entry.durationSeconds() * 1e9);
    return new ScheduledBuffActivation(
        entry.buffId(), entry.level(), startsAtNanos, expiresAtNanos, permanent, entry.statusDeltas());
  }

  private static List<ClaimedRow> readClaimedRows(
      Connection conn, int characterId, String runId) throws SQLException {
    String sql =
        "SELECT floor, claimed_buff_id, claimed_at FROM l025_tower_buff_pool "
            + "WHERE character_id = ? AND run_id = ? AND claimed_buff_id IS NOT NULL ORDER BY floor ASC";
    List<ClaimedRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, runId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          long claimedAt = rs.getLong(3);
          rows.add(new ClaimedRow(rs.getInt(1), rs.getString(2), claimedAt, !rs.wasNull()));
        }
      }
    }
    return rows;
  }

  private static PoolSnapshot readPoolRow(
      Connection conn, int characterId, String runId, int floor) throws SQLException {
    String sql =
        "SELECT candidate_buff_ids, claimed_buff_id, updated_at FROM l025_tower_buff_pool "
            + "WHERE character_id = ? AND run_id = ? AND floor = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, runId);
      ps.setInt(3, floor);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new PoolSnapshot(
            characterId, runId, floor, decodeBuffList(rs.getString(1)),
            rs.getString(2), true, rs.getLong(3));
      }
    }
  }

  private static void insertPoolRow(
      Connection conn, int characterId, String runId, int floor, List<String> drawn, long now)
      throws SQLException {
    String sql =
        "INSERT INTO l025_tower_buff_pool "
            + "(character_id, run_id, floor, candidate_buff_ids, claimed_buff_id, claimed_at, updated_at) "
            + "VALUES (?, ?, ?, ?, NULL, NULL, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, runId);
      ps.setInt(3, floor);
      ps.setString(4, String.join(",", drawn));
      ps.setLong(5, now);
      if (ps.executeUpdate() != 1) {
        throw new SQLException("Expected 1 inserted buff pool row");
      }
    }
  }

  private static void updateClaimedRow(
      Connection conn, int characterId, String runId, int floor,
      String chosenId, long claimedAtNanos, long updatedAtMillis) throws SQLException {
    String sql =
        "UPDATE l025_tower_buff_pool SET claimed_buff_id = ?, claimed_at = ?, updated_at = ? "
            + "WHERE character_id = ? AND run_id = ? AND floor = ? AND claimed_buff_id IS NULL";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, chosenId);
      ps.setLong(2, claimedAtNanos);
      ps.setLong(3, updatedAtMillis);
      ps.setInt(4, characterId);
      ps.setString(5, runId);
      ps.setInt(6, floor);
      if (ps.executeUpdate() != 1) {
        throw new IllegalStateException("Concurrent buff claim detected for floor " + floor);
      }
    }
  }

  private static List<String> decodeBuffList(String csv) {
    if (csv == null || csv.isBlank()) {
      return List.of();
    }
    return Arrays.stream(csv.split(",")).filter(s -> !s.isBlank()).toList();
  }

  private static void validateKey(P12WaveStateDao dao, int characterId, String runId, int floor) {
    Objects.requireNonNull(dao, "dao");
    if (characterId <= 0 || runId == null || runId.isBlank() || floor < 1) {
      throw new IllegalArgumentException("Valid characterId, runId, and floor are required");
    }
  }
}
