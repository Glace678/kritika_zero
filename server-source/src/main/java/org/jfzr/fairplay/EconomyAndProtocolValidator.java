// 【模块职责】从权威库存快照与会话观察中发现拟复核的一致性差异。
// 【上游入口与下游输出】接收 SQLite 连接和库存位置集合，返回 OID 冲突或协议 Signal。
// 【线程模型与不变量】库存并置须来自一致快照，速率状态按会话实例持有。
// 【安全修改指南（供人类与轻量 AI 阅读）】不要对快照纠错或写库；复核只使用去身份的隔离数据。

package org.jfzr.fairplay;

import java.util.*;
import java.sql.*;
import static org.jfzr.fairplay.Signal.issue;
import static org.jfzr.fairplay.Signal.Kind.*;

/**
 * Per-session rate state; shared inventory observations come from a single consistent owner
 * snapshot.
 */
public final class EconomyAndProtocolValidator {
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

  private static final int SERIAL_QUERY_BATCH_SIZE = 200;

  /**
   * Uses authoritative inventory identities. No inference from a product ID or an unissued
   * attachment.
   */
  public static List<Collision> inventory(Connection connection, Collection<Entry> other)
      throws SQLException {
    var entries = new ArrayList<>(other);
    try (var statement = connection.createStatement();
        var rows =
            statement.executeQuery(
                "SELECT id,character_id,item_serial,item_serial_hi FROM character_inventory")) {
      while (rows.next()) {
        long oid = readInventoryOid(rows);
        if (oid != 0) {
          entries.add(
              new Entry(oid, new Position(rows.getLong(2), Container.BAG, rows.getLong(1))));
        }
      }
    }
    return consistency(entries);
  }

  /**
   * Read-only character-scoped OID collision audit. Checks only OIDs held by {@code characterId}
   * for self-duplicates or cross-character sharing without attributing unrelated collisions.
   */
  public static List<Collision> inventoryForCharacter(
      Connection connection, long characterId, Collection<Entry> other) throws SQLException {
    if (characterId <= 0) {
      return List.of();
    }
    var entries = new ArrayList<Entry>();
    var targetOids = new HashSet<Long>();
    loadCharacterBagEntries(connection, characterId, entries, targetOids);
    if (other != null) {
      for (var entry : other) {
        if (entry != null && entry.held != null && entry.held.owner == characterId) {
          entries.add(entry);
          if (entry.oid != 0) {
            targetOids.add(entry.oid);
          }
        }
      }
    }
    if (targetOids.isEmpty()) {
      return filterCollisionsForOwner(consistency(entries), characterId);
    }
    if (other != null) {
      for (var entry : other) {
        if (entry != null
            && entry.held != null
            && entry.held.owner != characterId
            && targetOids.contains(entry.oid)) {
          entries.add(entry);
        }
      }
    }
    queryOtherOwnersBySerials(connection, characterId, targetOids, entries);
    return filterCollisionsForOwner(consistency(entries), characterId);
  }

  private static void loadCharacterBagEntries(
      Connection connection, long characterId, List<Entry> entries, Set<Long> targetOids)
      throws SQLException {
    try (var statement =
        connection.prepareStatement(
            "SELECT id,character_id,item_serial,item_serial_hi FROM character_inventory WHERE character_id = ?")) {
      statement.setLong(1, characterId);
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          long oid = readInventoryOid(rows);
          if (oid != 0) {
            entries.add(
                new Entry(oid, new Position(rows.getLong(2), Container.BAG, rows.getLong(1))));
            targetOids.add(oid);
          }
        }
      }
    }
  }

  private static void queryOtherOwnersBySerials(
      Connection connection, long characterId, Set<Long> targetOids, List<Entry> entries)
      throws SQLException {
    var serialCandidates = new ArrayList<Long>();
    var seen = new HashSet<Long>();
    for (long oid : targetOids) {
      long signedLo = (int) oid;
      long unsignedLo = Integer.toUnsignedLong((int) oid);
      if (seen.add(signedLo)) {
        serialCandidates.add(signedLo);
      }
      if (seen.add(unsignedLo)) {
        serialCandidates.add(unsignedLo);
      }
    }
    for (int start = 0; start < serialCandidates.size(); start += SERIAL_QUERY_BATCH_SIZE) {
      int end = Math.min(serialCandidates.size(), start + SERIAL_QUERY_BATCH_SIZE);
      querySerialBatch(connection, characterId, serialCandidates.subList(start, end), targetOids, entries);
    }
  }

  private static void querySerialBatch(
      Connection connection,
      long characterId,
      List<Long> batch,
      Set<Long> targetOids,
      List<Entry> entries)
      throws SQLException {
    var placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
    String sql =
        "SELECT id,character_id,item_serial,item_serial_hi FROM character_inventory "
            + "WHERE character_id <> ? AND item_serial IN ("
            + placeholders
            + ")";
    try (var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, characterId);
      for (int i = 0; i < batch.size(); i++) {
        statement.setLong(i + 2, batch.get(i));
      }
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          long oid = readInventoryOid(rows);
          if (oid != 0 && targetOids.contains(oid)) {
            entries.add(
                new Entry(oid, new Position(rows.getLong(2), Container.BAG, rows.getLong(1))));
          }
        }
      }
    }
  }

  private static long readInventoryOid(ResultSet rows) throws SQLException {
    return Integer.toUnsignedLong(rows.getInt(3)) | ((long) rows.getInt(4) << 32);
  }

  private static List<Collision> filterCollisionsForOwner(
      List<Collision> collisions, long characterId) {
    if (collisions.isEmpty()) {
      return List.of();
    }
    var matched = new ArrayList<Collision>(collisions.size());
    for (var collision : collisions) {
      if (collision.first.owner == characterId || collision.second.owner == characterId) {
        matched.add(collision);
      }
    }
    return List.copyOf(matched);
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
