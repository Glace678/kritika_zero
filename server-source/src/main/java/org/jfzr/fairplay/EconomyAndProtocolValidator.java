// 【模块职责】从权威库存快照与会话观察中发现拟复核的一致性差异。
// 【上游入口与下游输出】接收 SQLite 连接和库存位置集合，返回 OID 冲突或协议 Signal。
// 【线程模型与不变量】库存并置须来自一致快照，速率状态按会话实例持有。
// 【安全修改指南（供人类与轻量 AI 阅读）】不要对快照纠错或写库；复核只使用去身份的隔离数据。

package org.jfzr.fairplay;

import java.util.*;
import java.sql.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import static org.jfzr.fairplay.Signal.issue;
import static org.jfzr.fairplay.Signal.Kind.*;

/**
 * Per-session rate state; shared inventory observations come from a single consistent owner
 * snapshot.
 */
public final class EconomyAndProtocolValidator {
  private static final Logger log = LoggerFactory.getLogger(EconomyAndProtocolValidator.class);
  private static final String CHARACTER_INVENTORY_SCOPED_SQL =
      "SELECT id, character_id, item_serial, item_serial_hi FROM character_inventory "
          + "WHERE item_serial IN ("
          + "SELECT DISTINCT item_serial FROM character_inventory "
          + "WHERE character_id = ? AND (item_serial != 0 OR COALESCE(item_serial_hi, 0) != 0)"
          + ")";
  public enum Source {
    LOOT,
    QUEST,
    SHOP,
    MARKET,
    ADMIN,
    UNSPECIFIED
  }

  public enum Scene {
    TOWN,
    STAGE,
    ANY
  }

  public enum Container {
    BAG,
    STORAGE,
    MAIL,
    ESCROW
  }

  public record Position(long owner, Container location, long row) {}

  public record Entry(long oid, Position held) {}

  public record Collision(long oid, Position first, Position second, Signal signal) {}

  public static List<Collision> consistency(Iterable<Entry> authoritative) {
    Map<Long, Position> owners = new HashMap<>();
    var out = new ArrayList<Collision>();
    for (var entry : authoritative) {
      if (entry.oid == 0 || entry.held.owner <= 0 || entry.held.location == null) {
        throw new IllegalArgumentException("missing identity");
      }

      var previous = owners.putIfAbsent(entry.oid, entry.held);
      if (previous != null && !previous.equals(entry.held)) {
        out.add(
            new Collision(entry.oid, previous, entry.held, Signal.critical(DUPLICATE_OID, 2, 1)));
      }
    }
    return List.copyOf(out);
  }

  /**
   * Uses authoritative inventory identities. No inference from a product ID or an unissued
   * attachment.
   */
  public static List<Collision> inventory(Connection connection, Collection<Entry> other)
      throws SQLException {
    var entries = new ArrayList<Entry>(other == null ? List.of() : other);
    try (var statement = connection.createStatement();
        var rows =
            statement.executeQuery(
                "SELECT id,character_id,item_serial,item_serial_hi FROM character_inventory")) {
      collectInventoryRows(rows, entries, "global");
    }
    return consistency(entries);
  }

  private static final int CROSS_CONTAINER_OID_BATCH_SIZE = 200;

  /**
   * Read-only inventory collision check scoped to a single character and any cross-character rows
   * sharing its non-zero item serials (including held MAIL/ESCROW container entries).
   */
  public static List<Collision> inventoryForCharacter(
      Connection connection, long characterId, Collection<Entry> other) throws SQLException {
    if (characterId <= 0) {
      return List.of();
    }
    var entries = new ArrayList<Entry>(other == null ? List.of() : other);
    Set<Long> seenBagRowIds = new HashSet<>();
    String scope = "characterId=" + characterId;
    try (var statement = connection.prepareStatement(CHARACTER_INVENTORY_SCOPED_SQL)) {
      statement.setLong(1, characterId);
      try (var rows = statement.executeQuery()) {
        collectInventoryRows(rows, entries, seenBagRowIds, scope);
      }
    }
    List<Long> crossContainerOids = collectCharacterHeldOids(characterId, other);
    if (!crossContainerOids.isEmpty()) {
      queryCharacterInventoryByOids(connection, crossContainerOids, entries, seenBagRowIds, scope);
    }
    List<Collision> collisions = consistency(entries);
    if (collisions.isEmpty()) {
      return List.of();
    }
    var matched = new ArrayList<Collision>(collisions.size());
    for (Collision collision : collisions) {
      if (collision.first().owner() == characterId || collision.second().owner() == characterId) {
        matched.add(collision);
      }
    }
    return List.copyOf(matched);
  }

  private static List<Long> collectCharacterHeldOids(long characterId, Collection<Entry> other) {
    if (other == null || other.isEmpty()) {
      return List.of();
    }
    Set<Long> seeds = new LinkedHashSet<>();
    for (Entry entry : other) {
      if (entry != null
          && entry.oid() != 0L
          && entry.held() != null
          && entry.held().owner() == characterId) {
        seeds.add(entry.oid());
      }
    }
    return seeds.isEmpty() ? List.of() : new ArrayList<>(seeds);
  }

  private static void queryCharacterInventoryByOids(
      Connection connection,
      List<Long> oids,
      List<Entry> entries,
      Set<Long> seenBagRowIds,
      String scope)
      throws SQLException {
    for (int start = 0; start < oids.size(); start += CROSS_CONTAINER_OID_BATCH_SIZE) {
      int end = Math.min(oids.size(), start + CROSS_CONTAINER_OID_BATCH_SIZE);
      String sql = buildCrossContainerOidSql(end - start);
      try (var statement = connection.prepareStatement(sql)) {
        int param = 1;
        for (int i = start; i < end; i++) {
          long oid = oids.get(i);
          statement.setLong(param++, (int) oid);
          statement.setLong(param++, oid & 0xFFFFFFFFL);
          statement.setInt(param++, (int) (oid >>> 32));
        }
        try (var rows = statement.executeQuery()) {
          collectInventoryRows(rows, entries, seenBagRowIds, scope);
        }
      }
    }
  }

  private static String buildCrossContainerOidSql(int batchCount) {
    StringBuilder sql =
        new StringBuilder(
            "SELECT id, character_id, item_serial, item_serial_hi FROM character_inventory WHERE ");
    for (int i = 0; i < batchCount; i++) {
      if (i > 0) {
        sql.append(" OR ");
      }
      sql.append("((item_serial = ? OR item_serial = ?) AND COALESCE(item_serial_hi, 0) = ?)");
    }
    return sql.toString();
  }

  private static void collectInventoryRows(ResultSet rows, List<Entry> entries, String scope)
      throws SQLException {
    collectInventoryRows(rows, entries, null, scope);
  }

  private static void collectInventoryRows(
      ResultSet rows, List<Entry> entries, Set<Long> seenBagRowIds, String scope)
      throws SQLException {
    int skippedDirtyRows = 0;
    while (rows.next()) {
      long rowId = rows.getLong(1);
      if (seenBagRowIds != null && !seenBagRowIds.add(rowId)) {
        continue;
      }
      long owner = rows.getLong(2);
      if (owner <= 0) {
        skippedDirtyRows++;
        continue;
      }
      long oid = Integer.toUnsignedLong(rows.getInt(3)) | ((long) rows.getInt(4) << 32);
      if (oid != 0) {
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

  private long last = -1, sequence = -1, lastBusiness = -1;
  private double credits = 80, business = 30;

  public Signal currency(long at, Source source, long before, long delta, long after) {
    if (before < 0
        || after < 0
        || at < 0
        || at < lastBusiness
        || source == null
        || source == Source.UNSPECIFIED) {
      return issue(CURRENCY, 85, delta, 0);
    }

    try {
      if (Math.addExact(before, delta) != after) {
        return issue(CURRENCY, 85, after, before);
      }
    } catch (ArithmeticException ex) {
      return issue(CURRENCY, 85, delta, 0);
    }
    if (source == Source.MARKET || source == Source.SHOP) {
      if (lastBusiness >= 0) {
        business = Math.min(30, business + (at - lastBusiness) * .008);
      }

      lastBusiness = at;
      if (business < 1) {
        return issue(CURRENCY, 85, 1, business);
      }

      business--;
    }
    return Signal.OK;
  }

  public Signal message(
      long at, long serial, Scene actual, Scene required, long value, long maximum) {
    if (at < 0
        || at < last
        || actual == null
        || actual == Scene.ANY
        || required == null
        || required != Scene.ANY && required != actual
        || value < 0
        || value > maximum) {
      return issue(PHASE, 60, value, maximum);
    }

    if (serial <= sequence) {
      return issue(SEQUENCE, 60, serial, sequence + 1.);
    }

    if (last >= 0) {
      credits = Math.min(80, credits + (at - last) * .05);
    }

    last = at;
    if (credits < 1) {
      return issue(RATE, 30, 1, credits);
    }

    credits--;
    sequence = serial;
    return Signal.OK;
  }
}
