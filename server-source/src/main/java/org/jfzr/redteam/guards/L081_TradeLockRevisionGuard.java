/* 【模块职责】为 Compat 交易锁单提供装备修订指纹（Gear Revision Fingerprint）与活跃锁单 UID 互斥防线。
 * 【上游入口与下游输出】供交易报价/锁单/结算与强化/附魔/重鉴定入口调用；单连接只读扫描库存、附魔与词条表，不修改 schema。
 * 【线程模型与不变量】互斥表与指纹快照按交易号原子登记/释放；同一 UID 不可被多笔交易并发锁单，篡改任意核心字段必拒结算。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更指纹字段或锁单语义后运行 EnhanceReidentifyRaceTest 验证靶场 4 调包拦截与并发压测。
 */
package org.jfzr.redteam.guards;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;

/** Standalone defense capsule preventing post-lock gear bait-and-switch on the Compat trade path. */
public final class L081_TradeLockRevisionGuard {
  private static final String CANONICAL_UID_EXPR =
      "COALESCE(NULLIF(((COALESCE(item_serial_hi,0) << 32) | (item_serial & 4294967295)), 0), id)";
  private static final String LEGACY_UID_EXPR =
      "COALESCE(NULLIF((item_serial & 4294967295), 0), id)";
  private static final char[] HEX = "0123456789abcdef".toCharArray();
  private static final L081_TradeLockRevisionGuard DEFAULT_INSTANCE =
      new L081_TradeLockRevisionGuard();

  private final Object lockMonitor = new Object();
  private final ConcurrentHashMap<Long, TradeLockEntry> locksByUid = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Long, TradeLockEntry> locksByRowId = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Map<Long, GearFingerprint>> tradeSnapshots =
      new ConcurrentHashMap<>();

  public record GearFingerprint(
      long ownerId,
      long itemUid,
      long rowId,
      String itemId,
      String grade,
      int enhanceLevel,
      double durability,
      int stackCount,
      boolean equipped,
      String optionChoice,
      int enchantCount,
      int statusCount,
      String digest) {}

  private record TradeLockEntry(String tradeId, long ownerId, long itemUid, long rowId) {}

  private record InventoryCore(
      long rowId,
      String itemId,
      String grade,
      int enhanceLevel,
      double durability,
      int stackCount,
      boolean equipped,
      String optionChoice) {}

  public L081_TradeLockRevisionGuard() {}

  public static L081_TradeLockRevisionGuard defaultGuard() {
    return DEFAULT_INSTANCE;
  }

  public static GearFingerprint captureFingerprint(
      Connection connection, long ownerId, long itemUid) throws SQLException {
    return DEFAULT_INSTANCE.capture(connection, ownerId, itemUid);
  }

  public static Map<Long, GearFingerprint> lockTradeItems(
      Connection connection, String tradeId, long ownerId, Collection<Long> itemUids)
      throws SQLException {
    return DEFAULT_INSTANCE.lockItems(connection, tradeId, ownerId, itemUids);
  }

  public static Map<Long, GearFingerprint> lockBilateralTrade(
      Connection connection,
      String tradeId,
      long partyA,
      Collection<Long> itemsA,
      long partyB,
      Collection<Long> itemsB)
      throws SQLException {
    return DEFAULT_INSTANCE.lockBilateral(connection, tradeId, partyA, itemsA, partyB, itemsB);
  }

  public static void releaseTradeLock(String tradeId) {
    DEFAULT_INSTANCE.releaseTrade(tradeId);
  }

  public static void assertNotTradeLocked(long itemUid) {
    DEFAULT_INSTANCE.checkNotLockedByUid(itemUid);
  }

  public static void assertNotTradeLockedByRowId(long rowId) {
    DEFAULT_INSTANCE.checkNotLockedByRowId(rowId);
  }

  public static void assertFingerprintUnchanged(
      Connection connection, long ownerId, long itemUid, GearFingerprint expected)
      throws SQLException {
    DEFAULT_INSTANCE.verifyFingerprint(connection, ownerId, itemUid, expected);
  }

  public static void assertTradeFingerprintsUnchanged(Connection connection, String tradeId)
      throws SQLException {
    DEFAULT_INSTANCE.verifyTradeFingerprints(connection, tradeId);
  }

  /** Computes a deterministic Gear Revision Fingerprint on the supplied Connection (read-only). */
  public GearFingerprint capture(Connection connection, long ownerId, long itemUid)
      throws SQLException {
    if (connection == null || ownerId <= 0L || itemUid <= 0L) {
      throw new BusinessRejectionException("Invalid fingerprint arguments");
    }
    if (!TradeModels.tableExists(connection, "character_inventory")) {
      throw new BusinessRejectionException("character_inventory table missing");
    }
    InventoryCore core = readInventoryCore(connection, ownerId, itemUid);
    List<String> enchantLines = readEnchantLines(connection, core.rowId());
    List<String> statusLines = readStatusLines(connection, core.rowId());
    String digest = computeDigest(ownerId, itemUid, core, enchantLines, statusLines);
    return new GearFingerprint(
        ownerId, itemUid, core.rowId(), core.itemId(), core.grade(), core.enhanceLevel(),
        core.durability(), core.stackCount(), core.equipped(), core.optionChoice(),
        enchantLines.size(), statusLines.size(), digest);
  }

  /** Atomically captures fingerprints and registers active UID/rowId locks for one party. */
  public Map<Long, GearFingerprint> lockItems(
      Connection connection, String tradeId, long ownerId, Collection<Long> itemUids)
      throws SQLException {
    validateTradeId(tradeId);
    if (itemUids == null || itemUids.isEmpty()) {
      return Map.of();
    }
    return registerCapturedLocks(tradeId, captureCollection(connection, ownerId, itemUids));
  }

  /** Atomically captures fingerprints and registers active locks for both trade parties. */
  public Map<Long, GearFingerprint> lockBilateral(
      Connection connection,
      String tradeId,
      long partyA,
      Collection<Long> itemsA,
      long partyB,
      Collection<Long> itemsB)
      throws SQLException {
    validateTradeId(tradeId);
    List<GearFingerprint> captured = new ArrayList<>();
    if (itemsA != null && !itemsA.isEmpty()) {
      captured.addAll(captureCollection(connection, partyA, itemsA));
    }
    if (itemsB != null && !itemsB.isEmpty()) {
      captured.addAll(captureCollection(connection, partyB, itemsB));
    }
    return registerCapturedLocks(tradeId, captured);
  }

  /** Releases all active UID/rowId locks and fingerprint snapshots for {@code tradeId}. */
  public void releaseTrade(String tradeId) {
    if (tradeId == null || tradeId.isBlank()) {
      return;
    }
    synchronized (lockMonitor) {
      Map<Long, GearFingerprint> removed = tradeSnapshots.remove(tradeId);
      if (removed == null) {
        return;
      }
      for (GearFingerprint fp : removed.values()) {
        locksByUid.computeIfPresent(
            fp.itemUid(), (k, entry) -> tradeId.equals(entry.tradeId()) ? null : entry);
        locksByRowId.computeIfPresent(
            fp.rowId(), (k, entry) -> tradeId.equals(entry.tradeId()) ? null : entry);
      }
    }
  }

  public boolean isTradeLocked(long itemUid) {
    return itemUid > 0L && locksByUid.containsKey(itemUid);
  }

  public boolean isRowTradeLocked(long rowId) {
    return rowId > 0L && locksByRowId.containsKey(rowId);
  }

  public String activeLockTradeId(long itemUid) {
    TradeLockEntry entry = locksByUid.get(itemUid);
    return entry == null ? null : entry.tradeId();
  }

  public int activeLockCount() {
    return locksByUid.size();
  }

  public void checkNotLockedByUid(long itemUid) {
    TradeLockEntry entry = locksByUid.get(itemUid);
    if (entry != null) {
      throw new BusinessRejectionException(
          "Item UID " + itemUid + " is trade-locked by " + entry.tradeId());
    }
  }

  public void checkNotLockedByRowId(long rowId) {
    TradeLockEntry entry = locksByRowId.get(rowId);
    if (entry != null) {
      throw new BusinessRejectionException(
          "Inventory row " + rowId + " is trade-locked by " + entry.tradeId());
    }
  }

  /** Re-computes live fingerprint on {@code connection} and rejects any field drift. */
  public void verifyFingerprint(
      Connection connection, long ownerId, long itemUid, GearFingerprint expected)
      throws SQLException {
    if (expected == null) {
      throw new BusinessRejectionException("Missing expected gear fingerprint for UID " + itemUid);
    }
    GearFingerprint current = capture(connection, ownerId, itemUid);
    if (!Objects.equals(expected.digest(), current.digest())) {
      throw new BusinessRejectionException(
          "Gear revision fingerprint mismatch for UID " + itemUid
              + " (expected=" + expected.digest() + ", actual=" + current.digest() + ")");
    }
  }

  /** Verifies all items locked under {@code tradeId} inside the settlement Connection. */
  public void verifyTradeFingerprints(Connection connection, String tradeId) throws SQLException {
    validateTradeId(tradeId);
    Map<Long, GearFingerprint> snapshot;
    synchronized (lockMonitor) {
      Map<Long, GearFingerprint> stored = tradeSnapshots.get(tradeId);
      snapshot = stored == null ? null : Map.copyOf(stored);
    }
    if (snapshot == null) {
      throw new BusinessRejectionException("No locked fingerprint snapshot for trade " + tradeId);
    }
    for (GearFingerprint expected : snapshot.values()) {
      verifyFingerprint(connection, expected.ownerId(), expected.itemUid(), expected);
    }
  }

  /** Clears all in-memory lock entries (intended for test isolation). */
  public void clearAll() {
    synchronized (lockMonitor) {
      locksByUid.clear();
      locksByRowId.clear();
      tradeSnapshots.clear();
    }
  }

  private List<GearFingerprint> captureCollection(
      Connection connection, long ownerId, Collection<Long> itemUids) throws SQLException {
    Set<Long> unique = new LinkedHashSet<>(itemUids);
    List<GearFingerprint> captured = new ArrayList<>(unique.size());
    for (Long uid : unique) {
      if (uid == null || uid <= 0L) {
        throw new BusinessRejectionException("Invalid item UID in trade lock request");
      }
      captured.add(capture(connection, ownerId, uid));
    }
    return captured;
  }

  private Map<Long, GearFingerprint> registerCapturedLocks(
      String tradeId, List<GearFingerprint> captured) {
    synchronized (lockMonitor) {
      assertNoForeignLockConflict(tradeId, captured);
      Map<Long, GearFingerprint> byUid =
          tradeSnapshots.computeIfAbsent(tradeId, ignored -> new LinkedHashMap<>());
      for (GearFingerprint fp : captured) {
        TradeLockEntry entry = new TradeLockEntry(tradeId, fp.ownerId(), fp.itemUid(), fp.rowId());
        locksByUid.put(fp.itemUid(), entry);
        locksByRowId.put(fp.rowId(), entry);
        byUid.put(fp.itemUid(), fp);
      }
      return Map.copyOf(byUid);
    }
  }

  private void assertNoForeignLockConflict(String tradeId, List<GearFingerprint> captured) {
    for (GearFingerprint fp : captured) {
      TradeLockEntry existingUid = locksByUid.get(fp.itemUid());
      if (existingUid != null && !tradeId.equals(existingUid.tradeId())) {
        throw new BusinessRejectionException(
            "Item UID " + fp.itemUid() + " already locked by trade " + existingUid.tradeId());
      }
      TradeLockEntry existingRow = locksByRowId.get(fp.rowId());
      if (existingRow != null && !tradeId.equals(existingRow.tradeId())) {
        throw new BusinessRejectionException(
            "Inventory row " + fp.rowId() + " already locked by trade " + existingRow.tradeId());
      }
    }
  }

  private static InventoryCore readInventoryCore(
      Connection connection, long ownerId, long itemUid) throws SQLException {
    String sql = buildInventoryQuery(connection);
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, ownerId);
      ps.setLong(2, itemUid);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException(
              "Item UID " + itemUid + " not owned by character " + ownerId);
        }
        InventoryCore core = new InventoryCore(
            rs.getLong(1), nonNull(rs.getString(2)), nonNull(rs.getString(3)), rs.getInt(4),
            normalizeDouble(rs.getDouble(5)), rs.getInt(6), rs.getInt(7) != 0,
            nonNull(rs.getString(8)));
        if (rs.next()) {
          throw new BusinessRejectionException("Duplicate item UID in inventory: " + itemUid);
        }
        return core;
      }
    }
  }

  private static String buildInventoryQuery(Connection connection) throws SQLException {
    boolean hasSerialHi = TradeModels.columnExists(connection, "character_inventory", "item_serial_hi");
    String gradeCol = TradeModels.columnExists(connection, "character_inventory", "grade") ? "COALESCE(grade, '')" : "''";
    String enhCol = TradeModels.columnExists(connection, "character_inventory", "enhance_level") ? "COALESCE(enhance_level, 0)" : "0";
    String durCol = TradeModels.columnExists(connection, "character_inventory", "durability") ? "COALESCE(durability, 0.0)" : "0.0";
    String stackCol = TradeModels.columnExists(connection, "character_inventory", "stack_count") ? "COALESCE(stack_count, 1)" : "1";
    String eqCol = TradeModels.columnExists(connection, "character_inventory", "equipped") ? "COALESCE(equipped, 0)" : "0";
    String optCol = TradeModels.columnExists(connection, "character_inventory", "option_choice") ? "COALESCE(option_choice, '')" : "''";
    String uidExpr = hasSerialHi ? CANONICAL_UID_EXPR : LEGACY_UID_EXPR;
    return "SELECT id, item_id, " + gradeCol + ", " + enhCol + ", " + durCol + ", " + stackCol
        + ", " + eqCol + ", " + optCol + " FROM character_inventory WHERE character_id = ? AND "
        + uidExpr + " = ?";
  }

  private static List<String> readEnchantLines(Connection connection, long rowId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "character_item_enchants")) {
      return List.of();
    }
    String sql =
        "SELECT slot_index, enchant_id, scroll_item_id, COALESCE(grade, ''), "
            + "COALESCE(stat_key, ''), COALESCE(increase_type, ''), "
            + "COALESCE(stat_value, 0.0), COALESCE(relative_rate, 0.0) "
            + "FROM character_item_enchants WHERE inventory_id = ? "
            + "ORDER BY slot_index, enchant_id, scroll_item_id, stat_key";
    List<String> lines = new ArrayList<>();
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, rowId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          long statBits = Double.doubleToLongBits(normalizeDouble(rs.getDouble(7)));
          long rateBits = Double.doubleToLongBits(normalizeDouble(rs.getDouble(8)));
          lines.add(rs.getInt(1) + "|" + nonNull(rs.getString(2)) + "|" + nonNull(rs.getString(3))
              + "|" + nonNull(rs.getString(4)) + "|" + nonNull(rs.getString(5))
              + "|" + nonNull(rs.getString(6)) + "|" + statBits + "|" + rateBits);
        }
      }
    }
    return lines;
  }

  private static List<String> readStatusLines(Connection connection, long rowId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "equipment_instance_status")) {
      return List.of();
    }
    boolean hasSource = TradeModels.columnExists(connection, "equipment_instance_status", "source");
    String sql = "SELECT kind, status_key, value, " + (hasSource ? "COALESCE(source, '')" : "''")
        + " FROM equipment_instance_status WHERE instance_id = ? "
        + "ORDER BY kind, status_key, " + (hasSource ? "source" : "value");
    List<String> lines = new ArrayList<>();
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, rowId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          long valBits = Double.doubleToLongBits(normalizeDouble(rs.getDouble(3)));
          lines.add(nonNull(rs.getString(1)) + "|" + nonNull(rs.getString(2))
              + "|" + valBits + "|" + nonNull(rs.getString(4)));
        }
      }
    }
    return lines;
  }

  private static String computeDigest(
      long ownerId, long itemUid, InventoryCore core,
      List<String> enchantLines, List<String> statusLines) {
    StringBuilder payload = new StringBuilder(256);
    payload.append("v1|owner=").append(ownerId).append("|uid=").append(itemUid)
        .append("|row=").append(core.rowId()).append("|item=").append(core.itemId())
        .append("|grade=").append(core.grade()).append("|enh=").append(core.enhanceLevel())
        .append("|dur=").append(Double.doubleToLongBits(core.durability()))
        .append("|stack=").append(core.stackCount())
        .append("|eq=").append(core.equipped() ? 1 : 0)
        .append("|opt=").append(core.optionChoice())
        .append("|enchants=").append(enchantLines.size());
    for (String line : enchantLines) {
      payload.append("\nE:").append(line);
    }
    payload.append("\n|statuses=").append(statusLines.size());
    for (String line : statusLines) {
      payload.append("\nS:").append(line);
    }
    return sha256Hex(payload.toString());
  }

  private static String sha256Hex(String text) {
    try {
      byte[] raw = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
      char[] out = new char[raw.length * 2];
      for (int i = 0; i < raw.length; i++) {
        int b = raw[i] & 0xff;
        out[i * 2] = HEX[b >>> 4];
        out[i * 2 + 1] = HEX[b & 0x0f];
      }
      return new String(out);
    } catch (NoSuchAlgorithmException unreachable) {
      throw new IllegalStateException("SHA-256 unavailable", unreachable);
    }
  }

  private static void validateTradeId(String tradeId) {
    if (tradeId == null || tradeId.isBlank()) {
      throw new BusinessRejectionException("Invalid empty tradeId");
    }
  }

  private static double normalizeDouble(double value) {
    return value == 0.0 ? 0.0 : value;
  }

  private static String nonNull(String value) {
    return value == null ? "" : value;
  }
}
