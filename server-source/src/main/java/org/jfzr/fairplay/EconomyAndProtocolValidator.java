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
  private static final int IN_CLAUSE_BATCH_SIZE = 500;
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

  /**
   * Read-only inventory collision check scoped to a single character and any cross-character rows
   * sharing its non-zero item serials.
   */
  public static List<Collision> inventoryForCharacter(
      Connection connection, long characterId, Collection<Entry> other) throws SQLException {
    if (characterId <= 0) {
      return List.of();
    }
    var entries = new ArrayList<Entry>(other == null ? List.of() : other);
    var seenBagRowIds = new HashSet<Long>();
    var bagSeedSerials = new HashSet<Long>();
    String scope = "characterId=" + characterId;
    try (var statement = connection.prepareStatement(CHARACTER_INVENTORY_SCOPED_SQL)) {
      statement.setLong(1, characterId);
      try (var rows = statement.executeQuery()) {
        collectInventoryRows(rows, entries, scope, seenBagRowIds, characterId, bagSeedSerials);
      }
    }
    List<Long> extraSerialSeeds = collectExtraSerialSeeds(characterId, other, bagSeedSerials);
    if (!extraSerialSeeds.isEmpty()) {
      queryExtraInventoryRows(connection, extraSerialSeeds, entries, scope, seenBagRowIds);
    }
    return filterCollisionsForCharacter(consistency(entries), characterId);
  }

  private static List<Long> collectExtraSerialSeeds(
      long characterId, Collection<Entry> other, Set<Long> bagSeedSerials) {
    if (other == null || other.isEmpty()) {
      return List.of();
    }
    var extraSerialSeeds = new LinkedHashSet<Long>();
    for (Entry entry : other) {
      if (entry == null
          || entry.oid() == 0L
          || entry.held() == null
          || entry.held().owner() != characterId) {
        continue;
      }
      long loUnsigned = entry.oid() & 0xFFFFFFFFL;
      if (!bagSeedSerials.contains(loUnsigned)) {
        extraSerialSeeds.add(loUnsigned);
      }
      long loSigned = (int) entry.oid();
      if (!bagSeedSerials.contains(loSigned)) {
        extraSerialSeeds.add(loSigned);
      }
    }
    return extraSerialSeeds.isEmpty() ? List.of() : new ArrayList<>(extraSerialSeeds);
  }

  private static void queryExtraInventoryRows(
      Connection connection,
      List<Long> extraSerialSeeds,
      List<Entry> entries,
      String scope,
      Set<Long> seenBagRowIds)
      throws SQLException {
    for (int start = 0; start < extraSerialSeeds.size(); start += IN_CLAUSE_BATCH_SIZE) {
      int end = Math.min(start + IN_CLAUSE_BATCH_SIZE, extraSerialSeeds.size());
      int batchSize = end - start;
      String sql = buildInventoryBySerialsSql(batchSize);
      try (var statement = connection.prepareStatement(sql)) {
        for (int i = 0; i < batchSize; i++) {
          statement.setLong(i + 1, extraSerialSeeds.get(start + i));
        }
        try (var rows = statement.executeQuery()) {
          collectInventoryRows(rows, entries, scope, seenBagRowIds, 0L, null);
        }
      }
    }
  }

  private static String buildInventoryBySerialsSql(int batchSize) {
    var sql =
        new StringBuilder(
            "SELECT id, character_id, item_serial, item_serial_hi FROM character_inventory "
                + "WHERE item_serial IN (");
    for (int i = 0; i < batchSize; i++) {
      if (i > 0) {
        sql.append(',');
      }
      sql.append('?');
    }
    sql.append(')');
    return sql.toString();
  }

  private static List<Collision> filterCollisionsForCharacter(
      List<Collision> collisions, long characterId) {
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

  private static void collectInventoryRows(ResultSet rows, List<Entry> entries, String scope)
      throws SQLException {
    collectInventoryRows(rows, entries, scope, null, 0L, null);
  }

  private static void collectInventoryRows(
      ResultSet rows,
      List<Entry> entries,
      String scope,
      Set<Long> seenBagRowIds,
      long seedOwnerId,
      Set<Long> bagSeedSerials)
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
      long rawSerial = rows.getLong(3);
      long oid = Integer.toUnsignedLong((int) rawSerial) | ((long) rows.getInt(4) << 32);
      if (oid != 0) {
        entries.add(new Entry(oid, new Position(owner, Container.BAG, rowId)));
        if (bagSeedSerials != null && owner == seedOwnerId) {
          bagSeedSerials.add(rawSerial);
        }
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
