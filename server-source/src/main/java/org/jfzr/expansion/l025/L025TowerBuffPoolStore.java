// 【模块职责】管理混沌之塔按层锁定的 SQLite 随机祝福候选池、单次领取校验与属性增益生效。
// 【上游入口与下游输出】供 0x82C2 协议处理挂载；经 L025TowerBuffCatalogLoader 读取目录并读写 l025_tower_buff_pool。
// 【线程模型与不变量】无共享可变内存态；同一 (character_id, run_id, floor) 候选池落盘锁定且仅可领取 1 次。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止静默丢弃脚本或延迟型 Buff；变更后运行 L025HiddenFloorAndBuffPoolTest。

package org.jfzr.expansion.l025;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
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
import java.util.SplittableRandom;
import org.jfzr.combat.CombatModifiers;
import org.jfzr.data.Database;

/**
 * Persistent per-floor buff candidate pool preventing disconnect reroll and silent script drops.
 */
public final class L025TowerBuffPoolStore {
  public enum BuffKind {
    IMMEDIATE_STAT,
    SCRIPT_WHITELISTED,
    DELAYED_SCHEDULED,
    RECORDED_UNSUPPORTED
  }

  public record BuffEntry(
      String buffId,
      String level,
      BuffKind kind,
      String conditionFunc,
      String mappedTriggerKey,
      double startTimeSeconds,
      double durationSeconds,
      Map<String, Double> statusDeltas,
      String note) {
    public boolean selectable() {
      return kind != BuffKind.RECORDED_UNSUPPORTED;
    }
  }

  public record BuffCatalog(
      Map<Integer, List<String>> floorPools,
      Map<String, BuffEntry> entries,
      List<BuffEntry> recordedUnsupported) {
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
      int characterId,
      String runId,
      int floor,
      List<String> candidateBuffIds,
      String claimedBuffId,
      boolean loadedFromPersistence,
      long updatedAt) {}

  public record ClaimResult(
      boolean accepted,
      String reason,
      String claimedBuffId,
      BuffEntry buffEntry,
      List<String> candidateBuffIds) {}

  public void ensureSchema(Database db) {
    Objects.requireNonNull(db, "db");
    String ddl =
        "CREATE TABLE IF NOT EXISTS l025_tower_buff_pool ("
            + "character_id INTEGER NOT NULL,"
            + "run_id TEXT NOT NULL,"
            + "floor INTEGER NOT NULL,"
            + "candidate_buff_ids TEXT NOT NULL,"
            + "claimed_buff_id TEXT,"
            + "updated_at INTEGER NOT NULL,"
            + "PRIMARY KEY (character_id, run_id, floor))";
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(ddl);
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to initialize l025_tower_buff_pool", ex);
    }
  }

  public static BuffCatalog loadCatalog(Path resourceRoot) {
    return L025TowerBuffCatalogLoader.load(resourceRoot);
  }

  public PoolSnapshot drawOrLoadPool(
      Database db,
      int characterId,
      String runId,
      int floor,
      int candidateCount,
      BuffCatalog catalog) {
    validateKey(db, characterId, runId, floor);
    Objects.requireNonNull(catalog, "catalog");
    if (candidateCount < 1) {
      throw new IllegalArgumentException("candidateCount must be >= 1");
    }
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("PRAGMA busy_timeout=5000");
      tx.execute("BEGIN IMMEDIATE");
      return drawOrLoadInTxn(conn, tx, characterId, runId, floor, candidateCount, catalog);
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to draw or load L025 buff pool", ex);
    }
  }

  public ClaimResult claimBuff(
      Database db,
      int characterId,
      String runId,
      int floor,
      String requestedBuffId,
      BuffCatalog catalog,
      CombatModifiers modifiers,
      long nowNanos) {
    validateKey(db, characterId, runId, floor);
    Objects.requireNonNull(catalog, "catalog");
    ClaimResult result;
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("PRAGMA busy_timeout=5000");
      tx.execute("BEGIN IMMEDIATE");
      result = claimInTxn(conn, tx, characterId, runId, floor, requestedBuffId, catalog);
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to claim L025 tower buff", ex);
    }
    if (result.accepted() && modifiers != null && result.buffEntry() != null) {
      applyEffect(result.buffEntry(), modifiers, nowNanos);
    }
    return result;
  }

  private PoolSnapshot drawOrLoadInTxn(
      Connection conn,
      Statement tx,
      int characterId,
      String runId,
      int floor,
      int candidateCount,
      BuffCatalog catalog)
      throws SQLException {
    try {
      PoolSnapshot existing = readPoolRow(conn, characterId, runId, floor);
      if (existing != null) {
        tx.execute("COMMIT");
        return existing;
      }
      List<String> eligible = catalog.selectableForFloor(floor);
      if (eligible.isEmpty()) {
        throw new IllegalStateException("No selectable buffs configured for floor " + floor);
      }
      List<String> drawn = deterministicDraw(eligible, characterId, runId, floor, candidateCount);
      long now = System.currentTimeMillis();
      insertPoolRow(conn, characterId, runId, floor, drawn, now);
      tx.execute("COMMIT");
      return new PoolSnapshot(characterId, runId, floor, drawn, null, false, now);
    } catch (SQLException | RuntimeException ex) {
      rollback(tx, ex);
      throw ex;
    }
  }

  private ClaimResult claimInTxn(
      Connection conn,
      Statement tx,
      int characterId,
      String runId,
      int floor,
      String requestedBuffId,
      BuffCatalog catalog)
      throws SQLException {
    try {
      PoolSnapshot pool = readPoolRow(conn, characterId, runId, floor);
      if (pool == null) {
        tx.execute("COMMIT");
        return new ClaimResult(false, "POOL_NOT_DRAWN", null, null, List.of());
      }
      if (pool.claimedBuffId() != null && !pool.claimedBuffId().isBlank()) {
        tx.execute("COMMIT");
        return new ClaimResult(
            false,
            "ALREADY_CLAIMED",
            pool.claimedBuffId(),
            catalog.entries().get(pool.claimedBuffId()),
            pool.candidateBuffIds());
      }
      String chosenId = resolveChosenBuffId(requestedBuffId, pool.candidateBuffIds());
      if (chosenId == null) {
        tx.execute("COMMIT");
        return new ClaimResult(
            false, "BUFF_NOT_IN_CANDIDATE_POOL", null, null, pool.candidateBuffIds());
      }
      BuffEntry entry = catalog.entries().get(chosenId);
      if (entry == null || !entry.selectable()) {
        tx.execute("COMMIT");
        return new ClaimResult(
            false, "BUFF_NOT_SELECTABLE", null, entry, pool.candidateBuffIds());
      }
      updateClaimedRow(conn, characterId, runId, floor, chosenId, System.currentTimeMillis());
      tx.execute("COMMIT");
      return new ClaimResult(true, "CLAIMED", chosenId, entry, pool.candidateBuffIds());
    } catch (SQLException | RuntimeException ex) {
      rollback(tx, ex);
      throw ex;
    }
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

  private static void applyEffect(BuffEntry entry, CombatModifiers modifiers, long nowNanos) {
    if (entry.statusDeltas().isEmpty()) {
      return;
    }
    if (entry.durationSeconds() < 0.0) {
      modifiers.putPermanent(entry.buffId(), entry.statusDeltas());
      return;
    }
    long delayNanos = Math.round(Math.max(0.0, entry.startTimeSeconds()) * 1e9);
    long durationNanos = Math.round(entry.durationSeconds() * 1e9);
    modifiers.put(entry.buffId(), entry.statusDeltas(), nowNanos + delayNanos + durationNanos);
  }

  private static PoolSnapshot readPoolRow(
      Connection conn, int characterId, String runId, int floor) throws SQLException {
    String sql =
        "SELECT candidate_buff_ids, claimed_buff_id, updated_at "
            + "FROM l025_tower_buff_pool WHERE character_id = ? AND run_id = ? AND floor = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, runId);
      ps.setInt(3, floor);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        List<String> ids = decodeBuffList(rs.getString(1));
        return new PoolSnapshot(
            characterId, runId, floor, ids, rs.getString(2), true, rs.getLong(3));
      }
    }
  }

  private static void insertPoolRow(
      Connection conn,
      int characterId,
      String runId,
      int floor,
      List<String> drawn,
      long now)
      throws SQLException {
    String sql =
        "INSERT INTO l025_tower_buff_pool "
            + "(character_id, run_id, floor, candidate_buff_ids, claimed_buff_id, updated_at) "
            + "VALUES (?, ?, ?, ?, NULL, ?)";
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
      Connection conn, int characterId, String runId, int floor, String chosenId, long now)
      throws SQLException {
    String sql =
        "UPDATE l025_tower_buff_pool SET claimed_buff_id = ?, updated_at = ? "
            + "WHERE character_id = ? AND run_id = ? AND floor = ? AND claimed_buff_id IS NULL";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, chosenId);
      ps.setLong(2, now);
      ps.setInt(3, characterId);
      ps.setString(4, runId);
      ps.setInt(5, floor);
      if (ps.executeUpdate() != 1) {
        throw new IllegalStateException("Concurrent buff claim detected for floor " + floor);
      }
    }
  }

  private static List<String> deterministicDraw(
      List<String> eligible, int characterId, String runId, int floor, int count) {
    List<String> bag = new ArrayList<>(eligible);
    SplittableRandom rng = new SplittableRandom(deriveSeed(characterId, runId, floor));
    int target = Math.min(count, bag.size());
    List<String> chosen = new ArrayList<>(target);
    for (int i = 0; i < target; i++) {
      chosen.add(bag.remove(rng.nextInt(bag.size())));
    }
    return List.copyOf(chosen);
  }

  private static long deriveSeed(int characterId, String runId, int floor) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      String raw = characterId + "|" + runId + "|" + floor;
      byte[] digest = md.digest(raw.getBytes(StandardCharsets.UTF_8));
      long seed = 0L;
      for (int i = 0; i < 8; i++) {
        seed = (seed << 8) | (digest[i] & 0xFFL);
      }
      return seed;
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 unavailable", ex);
    }
  }

  private static List<String> decodeBuffList(String csv) {
    if (csv == null || csv.isBlank()) {
      return List.of();
    }
    return Arrays.stream(csv.split(",")).filter(s -> !s.isBlank()).toList();
  }

  private static void validateKey(Database db, int characterId, String runId, int floor) {
    Objects.requireNonNull(db, "db");
    if (characterId <= 0 || runId == null || runId.isBlank() || floor < 1) {
      throw new IllegalArgumentException("Valid characterId, runId, and floor are required");
    }
  }

  private static void rollback(Statement tx, Throwable primary) {
    try {
      tx.execute("ROLLBACK");
    } catch (SQLException suppressed) {
      primary.addSuppressed(suppressed);
    }
  }
}
