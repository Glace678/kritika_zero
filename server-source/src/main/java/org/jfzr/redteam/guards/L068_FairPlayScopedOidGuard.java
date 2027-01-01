// 【模块职责】提供选角登录态跨容器 OID 联合只读反查与 32 位货币上界校验的零冲突 FairPlay 防御胶囊。
// 【上游入口与下游输出】供 FairPlayReportBridge 与 EconomyAndProtocolValidator 接线调用，输出跨容器 DUPLICATE_OID 冲突列表与 CURRENCY 违规 Signal。
// 【线程模型与不变量】所有方法无状态且线程安全；仅执行参数化只读 SELECT，不修改 character_inventory 或引入写锁，按行主键去重避免重复计次。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止改为字符串拼接 SQL 或放宽 Integer.MAX_VALUE 货币上界；修改后执行 server-source/build.py 并运行 L068_FairPlayScopedOidFuzzTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.EconomyAndProtocolValidator.Collision;
import org.jfzr.fairplay.EconomyAndProtocolValidator.Container;
import org.jfzr.fairplay.EconomyAndProtocolValidator.Entry;
import org.jfzr.fairplay.EconomyAndProtocolValidator.Position;
import org.jfzr.fairplay.EconomyAndProtocolValidator.Source;
import org.jfzr.fairplay.Signal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Zero-conflict FairPlay guard capsule closing two audit blind spots:
 * 1) Cross-container MAIL/ESCROW vs BAG OID collisions missed by character-scoped bag SQL.
 * 2) Unbounded currency before/after values (> Integer.MAX_VALUE, including Long.MAX_VALUE).
 */
public final class L068_FairPlayScopedOidGuard {
  private static final Logger log = LoggerFactory.getLogger(L068_FairPlayScopedOidGuard.class);

  public static final int DEFAULT_SERIAL_BATCH_SIZE = 500;
  public static final long MAX_CURRENCY_CAP = Integer.MAX_VALUE;
  private static final int CURRENCY_VIOLATION_WEIGHT = 85;

  private static final String CHARACTER_INVENTORY_SCOPED_SQL =
      "SELECT id, character_id, item_serial, item_serial_hi FROM character_inventory "
          + "WHERE item_serial IN ("
          + "SELECT DISTINCT item_serial FROM character_inventory "
          + "WHERE character_id = ? AND (item_serial != 0 OR COALESCE(item_serial_hi, 0) != 0)"
          + ")";

  private static final String SERIAL_BATCH_SQL_PREFIX =
      "SELECT id, character_id, item_serial, item_serial_hi FROM character_inventory "
          + "WHERE item_serial IN (";

  private static final String ZERO_LOW_HI_BATCH_SQL_PREFIX =
      "SELECT id, character_id, item_serial, item_serial_hi FROM character_inventory "
          + "WHERE item_serial = 0 AND item_serial_hi IN (";

  private L068_FairPlayScopedOidGuard() {}

  /**
   * Read-only scoped OID collision check combining character bag serials and non-zero low-32-bit
   * serials extracted from {@code other} (MAIL/ESCROW), batched to respect SQLite bind limits.
   */
  public static List<Collision> inventoryForCharacter(
      Connection connection, long characterId, Collection<Entry> other) throws SQLException {
    return inventoryForCharacter(connection, characterId, other, DEFAULT_SERIAL_BATCH_SIZE);
  }

  public static List<Collision> inventoryForCharacter(
      Connection connection, long characterId, Collection<Entry> other, int batchSize)
      throws SQLException {
    if (characterId <= 0L) {
      return List.of();
    }
    if (connection == null) {
      throw new IllegalArgumentException("connection must not be null");
    }
    if (batchSize <= 0) {
      throw new IllegalArgumentException("batchSize must be positive: " + batchSize);
    }

    List<Entry> entries = new ArrayList<>(other == null ? List.of() : other);
    Set<Long> seenRowIds = new HashSet<>();
    String scope = "characterId=" + characterId;

    queryCharacterScopedRows(connection, characterId, entries, seenRowIds, scope);

    List<Long> lowSerials = extractNonZeroLowSerials(other);
    queryByBatchedSerials(
        connection, SERIAL_BATCH_SQL_PREFIX, lowSerials, batchSize, entries, seenRowIds, scope);

    List<Long> highOnlySerials = extractZeroLowHighSerials(other);
    queryByBatchedSerials(
        connection,
        ZERO_LOW_HI_BATCH_SQL_PREFIX,
        highOnlySerials,
        batchSize,
        entries,
        seenRowIds,
        scope);

    return filterCollisionsForCharacter(EconomyAndProtocolValidator.consistency(entries), characterId);
  }

  /**
   * Validates a currency delta while enforcing {@code before <= Integer.MAX_VALUE} and
   * {@code after <= Integer.MAX_VALUE} both before and after delegating to
   * {@link EconomyAndProtocolValidator#currency}.
   */
  public static Signal validateCurrencyWithCap(
      EconomyAndProtocolValidator validator,
      long at,
      Source source,
      long before,
      long delta,
      long after) {
    Signal capViolation = checkCurrencyCap(before, after);
    if (capViolation != null) {
      return capViolation;
    }
    EconomyAndProtocolValidator target =
        validator != null ? validator : new EconomyAndProtocolValidator();
    Signal delegated = target.currency(at, source, before, delta, after);
    if (!delegated.allowedEvent()) {
      return delegated;
    }
    Signal postCapViolation = checkCurrencyCap(before, after);
    return postCapViolation != null ? postCapViolation : delegated;
  }

  public static Signal validateCurrencyWithCap(
      long at, Source source, long before, long delta, long after) {
    return validateCurrencyWithCap(null, at, source, before, delta, after);
  }

  private static Signal checkCurrencyCap(long before, long after) {
    if (before > MAX_CURRENCY_CAP || after > MAX_CURRENCY_CAP) {
      double observed = (double) Math.max(before, after);
      return new Signal(
          Signal.Kind.CURRENCY, CURRENCY_VIOLATION_WEIGHT, observed, MAX_CURRENCY_CAP, false);
    }
    return null;
  }

  private static void queryCharacterScopedRows(
      Connection connection,
      long characterId,
      List<Entry> entries,
      Set<Long> seenRowIds,
      String scope)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(CHARACTER_INVENTORY_SCOPED_SQL)) {
      statement.setLong(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        collectInventoryRows(rows, entries, seenRowIds, scope);
      }
    }
  }

  private static void queryByBatchedSerials(
      Connection connection,
      String sqlPrefix,
      List<Long> serials,
      int batchSize,
      List<Entry> entries,
      Set<Long> seenRowIds,
      String scope)
      throws SQLException {
    if (serials.isEmpty()) {
      return;
    }
    for (int start = 0; start < serials.size(); start += batchSize) {
      int end = Math.min(start + batchSize, serials.size());
      List<Long> batch = serials.subList(start, end);
      executeBatchQuery(connection, sqlPrefix, batch, entries, seenRowIds, scope);
    }
  }

  private static void executeBatchQuery(
      Connection connection,
      String sqlPrefix,
      List<Long> batch,
      List<Entry> entries,
      Set<Long> seenRowIds,
      String scope)
      throws SQLException {
    String sql = buildParameterizedInSql(sqlPrefix, batch.size());
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < batch.size(); i++) {
        statement.setLong(i + 1, batch.get(i));
      }
      try (ResultSet rows = statement.executeQuery()) {
        collectInventoryRows(rows, entries, seenRowIds, scope);
      }
    }
  }

  private static String buildParameterizedInSql(String prefix, int count) {
    StringBuilder sb = new StringBuilder(prefix.length() + count * 2 + 1);
    sb.append(prefix);
    for (int i = 0; i < count; i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append('?');
    }
    sb.append(')');
    return sb.toString();
  }

  private static List<Long> extractNonZeroLowSerials(Collection<Entry> other) {
    if (other == null || other.isEmpty()) {
      return List.of();
    }
    Set<Long> serials = new LinkedHashSet<>();
    for (Entry entry : other) {
      if (entry == null) {
        continue;
      }
      int lowSigned = (int) entry.oid();
      if (lowSigned == 0) {
        continue;
      }
      serials.add((long) lowSigned);
      long lowUnsigned = Integer.toUnsignedLong(lowSigned);
      if (lowUnsigned != (long) lowSigned) {
        serials.add(lowUnsigned);
      }
    }
    return new ArrayList<>(serials);
  }

  private static List<Long> extractZeroLowHighSerials(Collection<Entry> other) {
    if (other == null || other.isEmpty()) {
      return List.of();
    }
    Set<Long> highSerials = new LinkedHashSet<>();
    for (Entry entry : other) {
      if (entry == null) {
        continue;
      }
      int low = (int) entry.oid();
      int high = (int) (entry.oid() >>> 32);
      if (low == 0 && high != 0) {
        highSerials.add((long) high);
      }
    }
    return new ArrayList<>(highSerials);
  }

  private static void collectInventoryRows(
      ResultSet rows, List<Entry> entries, Set<Long> seenRowIds, String scope) throws SQLException {
    int skippedDirtyRows = 0;
    while (rows.next()) {
      long rowId = rows.getLong(1);
      if (!seenRowIds.add(rowId)) {
        continue;
      }
      long owner = rows.getLong(2);
      if (owner <= 0L) {
        skippedDirtyRows++;
        continue;
      }
      long oid = Integer.toUnsignedLong(rows.getInt(3)) | ((long) rows.getInt(4) << 32);
      if (oid != 0L) {
        entries.add(new Entry(oid, new Position(owner, Container.BAG, rowId)));
      }
    }
    if (skippedDirtyRows > 0) {
      log.warn(
          "[fairplay] skipped {} dirty character_inventory rows with character_id <= 0 (scope={})",
          skippedDirtyRows,
          scope);
    }
  }

  private static List<Collision> filterCollisionsForCharacter(
      List<Collision> collisions, long characterId) {
    if (collisions.isEmpty()) {
      return List.of();
    }
    List<Collision> matched = new ArrayList<>(collisions.size());
    for (Collision collision : collisions) {
      if (collision.first().owner() == characterId || collision.second().owner() == characterId) {
        matched.add(collision);
      }
    }
    return List.copyOf(matched);
  }
}
