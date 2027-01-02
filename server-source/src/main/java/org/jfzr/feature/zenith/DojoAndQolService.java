/* 【模块职责】提供练功房秒伤/受击帧遥测、毫秒级配装快照切换、高价值词条防误分解与零重载重开令牌。
 * 【上游入口与下游输出】供游戏会话与管理端调用，返回防误拆保护判定、配装预设快照与 DPS 统计，支持 SQLite 持久化。
 * 【线程模型与不变量】按 characterId 隔离状态，内存缓存采用同步保护的有界 LRU；写库经 WriteTxn 提交，只读查询零 DDL。
 * 【安全修改指南（供人类与轻量 AI 阅读）】防误拆规则只收紧不放松，绝不绕过服务端装备归属校验或对只读库执行建表。
 */

package org.jfzr.feature.zenith;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.feature.WriteTxn;

public final class DojoAndQolService {
  public static final int MAX_PRESET_SLOTS = 8;
  public static final int MAX_CACHED_CHARACTERS = 4096;
  public static final int MAX_STAGE_ID_LENGTH = 64;
  public static final long MAX_RESTART_ELAPSED_NANOS = 60_000_000_000L;
  public static final int MAX_DOJO_HITS = 100_000;
  public static final int MAX_PRESET_NAME_LENGTH = 64;
  public static final int MAX_PRESET_ITEMS = 64;
  public static final int MAX_PRESET_SKILLS = 64;

  private static final String PRESET_TABLE = "p14_dojo_loadout_preset";
  private static final AtomicLong SAVEPOINT_SEQ = new AtomicLong();
  private static final Set<String> PROTECTED_AFFIXES =
      Set.of("BOSS_DAMAGE", "CRIT_DAMAGE_MAX", "COOLDOWN_REDUCTION", "ELEMENTAL_PENETRATION");

  public record GearItemDescriptor(
      long uid, int rarityTier, int enhanceLevel, Set<String> rareAffixes, boolean manualLock) {}

  public record SalvageDecision(boolean blocked, String reason) {}

  public record LoadoutPreset(
      int slotIndex, String name, List<Long> equippedItemUids, List<Integer> skillIds) {}

  public record InstantRestartToken(long tokenId, String stageId, long resetLatencyMicros) {}

  public record DojoTelemetry(
      long totalDamage, int hitCount, int superArmorBreaks, double durationSec, double dps) {}

  private final Object presetLock = new Object();
  private long cacheEpoch;
  private final Map<Long, Map<Integer, LoadoutPreset>> presets =
      new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, Map<Integer, LoadoutPreset>> eldest) {
          return size() > MAX_CACHED_CHARACTERS;
        }
      };
  private final AtomicLong restartSeq = new AtomicLong(1L);

  /** 仅创建本线程独占的教学房，绝不修改原版实时房间或玩家 HP。 */
  public org.jfzr.feature.dojo.SparringRoom openSparring(
      int level, org.jfzr.feature.dojo.SparringRoom.Mode mode) {
    return new org.jfzr.feature.dojo.SparringRoom(level, mode);
  }

  public void ensureSchema(Connection conn) throws SQLException {
    requireConnection(conn);
    try (var st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS " + PRESET_TABLE + " ("
              + "character_id INTEGER NOT NULL, "
              + "slot_index INTEGER NOT NULL, "
              + "name TEXT NOT NULL, "
              + "equipped_item_uids TEXT NOT NULL, "
              + "skill_ids TEXT NOT NULL, "
              + "updated_at_ms INTEGER NOT NULL, "
              + "PRIMARY KEY(character_id, slot_index))");
    }
  }

  public SalvageDecision evaluateAntiSalvage(GearItemDescriptor item) {
    if (item == null) {
      throw new IllegalArgumentException("GearItemDescriptor required");
    }
    if (item.manualLock()) {
      return new SalvageDecision(true, "MANUAL_VAULT_LOCK");
    }
    if (item.rarityTier() >= 4) {
      return new SalvageDecision(true, "LEGENDARY_OR_MYTHIC_PROTECTED");
    }
    if (item.enhanceLevel() >= 12) {
      return new SalvageDecision(true, "HIGH_ENHANCE_PROTECTED");
    }
    String matchedAffix = findProtectedAffix(item.rareAffixes());
    if (matchedAffix != null) {
      return new SalvageDecision(true, "RARE_AFFIX_" + matchedAffix);
    }
    return new SalvageDecision(false, "SAFE_TO_SALVAGE");
  }

  public LoadoutPreset savePreset(
      long characterId, int slotIndex, String name, List<Long> items, List<Integer> skills) {
    LoadoutPreset preset = buildValidatedPreset(characterId, slotIndex, name, items, skills);
    cachePreset(characterId, preset);
    return preset;
  }

  public LoadoutPreset savePreset(
      Connection conn,
      long characterId,
      int slotIndex,
      String name,
      List<Long> items,
      List<Integer> skills,
      long nowMs)
      throws SQLException {
    requireConnection(conn);
    if (nowMs < 0L) {
      throw new IllegalArgumentException("Non-negative nowMs required");
    }
    LoadoutPreset preset = buildValidatedPreset(characterId, slotIndex, name, items, skills);
    ensureSchema(conn);
    boolean committedLocally = persistPresetInTxn(conn, characterId, preset, nowMs);
    if (committedLocally) {
      cachePreset(characterId, preset);
    } else {
      evictCharacter(characterId);
    }
    return preset;
  }

  public LoadoutPreset swapPreset(long characterId, int slotIndex) {
    requireCharacterAndSlot(characterId, slotIndex);
    synchronized (presetLock) {
      Map<Integer, LoadoutPreset> bySlot = presets.get(characterId);
      LoadoutPreset preset = bySlot == null ? null : bySlot.get(slotIndex);
      if (preset == null) {
        throw new IllegalArgumentException("Preset slot empty: " + slotIndex);
      }
      return preset;
    }
  }

  public LoadoutPreset swapPreset(Connection conn, long characterId, int slotIndex)
      throws SQLException {
    requireConnection(conn);
    requireCharacterAndSlot(characterId, slotIndex);
    long observedEpoch = currentCacheEpoch();
    if (!presetTableExists(conn)) {
      throw new IllegalArgumentException("Preset slot empty: " + slotIndex);
    }
    LoadoutPreset preset = loadValidatedPreset(conn, characterId, slotIndex);
    if (conn.getAutoCommit()) {
      cachePresetIfUnchanged(characterId, preset, observedEpoch);
      WriteTxn.onRollback(c -> evictCharacter(characterId));
    }
    return preset;
  }

  public List<LoadoutPreset> listPresets(Connection conn, long characterId) throws SQLException {
    requireConnection(conn);
    if (characterId <= 0L) {
      throw new IllegalArgumentException("Valid characterId required");
    }
    if (!presetTableExists(conn)) {
      return List.of();
    }
    List<LoadoutPreset> out = new ArrayList<>();
    try (var ps = conn.prepareStatement(
        "SELECT slot_index, name, equipped_item_uids, skill_ids FROM " + PRESET_TABLE
            + " WHERE character_id = ? ORDER BY slot_index ASC")) {
      ps.setLong(1, characterId);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(buildValidatedPreset(
              characterId,
              rs.getInt(1),
              rs.getString(2),
              decodeLongs(rs.getString(3)),
              decodeInts(rs.getString(4))));
        }
      }
    }
    return List.copyOf(out);
  }

  public void evictCharacter(long characterId) {
    synchronized (presetLock) {
      presets.remove(characterId);
      cacheEpoch++;
    }
  }

  public InstantRestartToken issueZeroReloadRestart(String stageId, long resetStartNanos) {
    if (stageId == null || stageId.isBlank()) {
      throw new IllegalArgumentException("Valid stageId required");
    }
    String normalizedStageId = stageId.strip();
    if (normalizedStageId.length() > MAX_STAGE_ID_LENGTH) {
      throw new IllegalArgumentException("stageId length exceeds " + MAX_STAGE_ID_LENGTH);
    }
    long now = System.nanoTime();
    long elapsedNanos = now - resetStartNanos;
    if (elapsedNanos < 0L || elapsedNanos > MAX_RESTART_ELAPSED_NANOS) {
      throw new IllegalArgumentException("Invalid resetStartNanos window");
    }
    long elapsedUs = Math.max(1L, elapsedNanos / 1_000L);
    return new InstantRestartToken(restartSeq.getAndIncrement(), normalizedStageId, elapsedUs);
  }

  public DojoTelemetry aggregateDojo(
      List<Long> hitDamages, int superArmorBreaks, double durationSec) {
    if (hitDamages == null
        || hitDamages.size() > MAX_DOJO_HITS
        || superArmorBreaks < 0
        || !Double.isFinite(durationSec)
        || durationSec <= 0.0) {
      throw new IllegalArgumentException(
          "Valid bounded hitDamages, non-negative superArmorBreaks, and positive finite durationSec required");
    }
    long total = 0L;
    int hitCount = 0;
    for (Long damage : hitDamages) {
      if (damage == null || damage <= 0L) {
        continue;
      }
      hitCount++;
      if (damage > Long.MAX_VALUE - total) {
        total = Long.MAX_VALUE;
      } else {
        total += damage;
      }
    }
    double safeSec = Math.max(0.05, durationSec);
    return new DojoTelemetry(total, hitCount, superArmorBreaks, safeSec, total / safeSec);
  }

  private long currentCacheEpoch() {
    synchronized (presetLock) {
      return cacheEpoch;
    }
  }

  private void cachePreset(long characterId, LoadoutPreset preset) {
    synchronized (presetLock) {
      putPresetLocked(characterId, preset);
      cacheEpoch++;
    }
  }

  private void cachePresetIfUnchanged(long characterId, LoadoutPreset preset, long expectedEpoch) {
    synchronized (presetLock) {
      if (cacheEpoch != expectedEpoch) {
        return;
      }
      putPresetLocked(characterId, preset);
    }
  }

  private void putPresetLocked(long characterId, LoadoutPreset preset) {
    Map<Integer, LoadoutPreset> bySlot = presets.get(characterId);
    if (bySlot == null) {
      bySlot = new HashMap<>();
      presets.put(characterId, bySlot);
    }
    bySlot.put(preset.slotIndex(), preset);
  }

  private LoadoutPreset loadValidatedPreset(Connection conn, long characterId, int slotIndex)
      throws SQLException {
    try (var ps = conn.prepareStatement(
        "SELECT name, equipped_item_uids, skill_ids FROM " + PRESET_TABLE
            + " WHERE character_id = ? AND slot_index = ?")) {
      ps.setLong(1, characterId);
      ps.setInt(2, slotIndex);
      try (var rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Preset slot empty: " + slotIndex);
        }
        return buildValidatedPreset(
            characterId,
            slotIndex,
            rs.getString(1),
            decodeLongs(rs.getString(2)),
            decodeInts(rs.getString(3)));
      }
    }
  }

  private boolean persistPresetInTxn(
      Connection conn, long characterId, LoadoutPreset preset, long nowMs) throws SQLException {
    if (!conn.getAutoCommit()) {
      upsertPreset(conn, characterId, preset, nowMs);
      return false;
    }
    WriteTxn tx = tryBeginWriteTxn(conn);
    if (tx == null) {
      runUpsertInSavepoint(conn, characterId, preset, nowMs);
      return false;
    }
    try (tx) {
      upsertPreset(conn, characterId, preset, nowMs);
      tx.commit();
      return true;
    }
  }

  private static WriteTxn tryBeginWriteTxn(Connection conn) throws SQLException {
    try {
      return WriteTxn.withFiveSecondWait(conn);
    } catch (SQLException e) {
      if (isAlreadyInTransaction(e)) {
        return null;
      }
      throw e;
    }
  }

  private static boolean isAlreadyInTransaction(SQLException e) {
    String message = e.getMessage();
    return message != null
        && message.toLowerCase(Locale.ROOT)
            .contains("cannot start a transaction within a transaction");
  }

  private static void runUpsertInSavepoint(
      Connection conn, long characterId, LoadoutPreset preset, long nowMs) throws SQLException {
    String savepoint = "dojo_sp_" + SAVEPOINT_SEQ.incrementAndGet();
    execSql(conn, "SAVEPOINT " + savepoint);
    boolean committed = false;
    try {
      upsertPreset(conn, characterId, preset, nowMs);
      execSql(conn, "RELEASE SAVEPOINT " + savepoint);
      committed = true;
    } catch (Throwable t) {
      if (!committed) {
        rollbackAndReleaseSavepoint(conn, savepoint, t);
      }
      throw t;
    }
  }

  private static void rollbackAndReleaseSavepoint(
      Connection conn, String savepoint, Throwable primary) {
    try {
      execSql(conn, "ROLLBACK TO SAVEPOINT " + savepoint);
      execSql(conn, "RELEASE SAVEPOINT " + savepoint);
    } catch (SQLException rollbackError) {
      primary.addSuppressed(rollbackError);
    }
  }

  private static void execSql(Connection conn, String sql) throws SQLException {
    try (var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void upsertPreset(
      Connection conn, long characterId, LoadoutPreset preset, long nowMs) throws SQLException {
    try (var ps = conn.prepareStatement(
        "INSERT INTO " + PRESET_TABLE
            + "(character_id, slot_index, name, equipped_item_uids, skill_ids, updated_at_ms) "
            + "VALUES (?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, slot_index) DO UPDATE SET "
            + "name = excluded.name, "
            + "equipped_item_uids = excluded.equipped_item_uids, "
            + "skill_ids = excluded.skill_ids, "
            + "updated_at_ms = excluded.updated_at_ms")) {
      ps.setLong(1, characterId);
      ps.setInt(2, preset.slotIndex());
      ps.setString(3, preset.name());
      ps.setString(4, encodeCsv(preset.equippedItemUids()));
      ps.setString(5, encodeCsv(preset.skillIds()));
      ps.setLong(6, nowMs);
      ps.executeUpdate();
    }
  }

  private static LoadoutPreset buildValidatedPreset(
      long characterId, int slotIndex, String name, List<Long> items, List<Integer> skills) {
    if (characterId <= 0L || slotIndex < 0 || slotIndex >= MAX_PRESET_SLOTS
        || name == null || name.isBlank() || items == null || skills == null) {
      throw new IllegalArgumentException("Valid characterId, preset slot 0..7, name, items, skills required");
    }
    String normalizedName = name.strip();
    if (normalizedName.length() > MAX_PRESET_NAME_LENGTH) {
      throw new IllegalArgumentException("Preset name length exceeds " + MAX_PRESET_NAME_LENGTH);
    }
    List<Long> validatedItems = validatePositiveUnique(items, MAX_PRESET_ITEMS, "items");
    List<Integer> validatedSkills = validatePositiveUnique(skills, MAX_PRESET_SKILLS, "skills");
    return new LoadoutPreset(slotIndex, normalizedName, validatedItems, validatedSkills);
  }

  private static <T extends Number> List<T> validatePositiveUnique(
      List<T> values, int maxSize, String fieldName) {
    if (values.size() > maxSize) {
      throw new IllegalArgumentException(fieldName + " count exceeds " + maxSize);
    }
    Set<T> seen = new HashSet<>(values.size());
    for (T value : values) {
      if (value == null || value.longValue() <= 0L) {
        throw new IllegalArgumentException("Positive non-null element required in " + fieldName);
      }
      if (!seen.add(value)) {
        throw new IllegalArgumentException("Duplicate element not allowed in " + fieldName);
      }
    }
    return List.copyOf(values);
  }

  private static void requireConnection(Connection conn) {
    if (conn == null) {
      throw new IllegalArgumentException("Connection required");
    }
  }

  private static void requireCharacterAndSlot(long characterId, int slotIndex) {
    if (characterId <= 0L || slotIndex < 0 || slotIndex >= MAX_PRESET_SLOTS) {
      throw new IllegalArgumentException("Valid characterId and preset slot 0..7 required");
    }
  }

  private static boolean presetTableExists(Connection conn) throws SQLException {
    try (var ps = conn.prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'p14_dojo_loadout_preset'");
        var rs = ps.executeQuery()) {
      return rs.next();
    }
  }

  private static String findProtectedAffix(Set<String> rareAffixes) {
    if (rareAffixes == null) {
      return null;
    }
    for (String affix : rareAffixes) {
      if (affix == null) {
        continue;
      }
      String normalized = affix.strip().toUpperCase(Locale.ROOT);
      if (PROTECTED_AFFIXES.contains(normalized)) {
        return normalized;
      }
    }
    return null;
  }

  private static String encodeCsv(List<? extends Number> values) {
    if (values.isEmpty()) {
      return "";
    }
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < values.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(values.get(i));
    }
    return sb.toString();
  }

  private static List<Long> decodeLongs(String raw) {
    if (raw == null || raw.isBlank()) {
      return List.of();
    }
    String[] parts = raw.split(",");
    List<Long> out = new ArrayList<>(parts.length);
    for (String part : parts) {
      out.add(Long.parseLong(part.strip()));
    }
    return List.copyOf(out);
  }

  private static List<Integer> decodeInts(String raw) {
    if (raw == null || raw.isBlank()) {
      return List.of();
    }
    String[] parts = raw.split(",");
    List<Integer> out = new ArrayList<>(parts.length);
    for (String part : parts) {
      out.add(Integer.parseInt(part.strip()));
    }
    return List.copyOf(out);
  }
}
