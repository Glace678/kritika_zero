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
        long oid = Integer.toUnsignedLong(rows.getInt(3)) | ((long) rows.getInt(4) << 32);
        if (oid != 0) {
          entries.add(
              new Entry(oid, new Position(rows.getLong(2), Container.BAG, rows.getLong(1))));
        }
      }
    }
    return consistency(entries);
  }

  /**
   * Read-only inventory OID conflict query scoped to non-zero OIDs held by {@code characterId}.
   * Returns both same-character duplicates and cross-character collisions sharing those OIDs
   * without scanning unrelated characters.
   */
  public static List<Collision> inventoryForCharacter(
      Connection connection, long characterId, Collection<Entry> other) throws SQLException {
    if (characterId <= 0) {
      return List.of();
    }
    var entries = new ArrayList<Entry>();
    var targetOids = new HashSet<Long>();
    String sql =
        "SELECT ci.id, ci.character_id, ci.item_serial, ci.item_serial_hi "
            + "FROM character_inventory ci "
            + "WHERE (ci.item_serial != 0 OR ci.item_serial_hi != 0) "
            + "AND EXISTS ("
            + "SELECT 1 FROM character_inventory mine "
            + "WHERE mine.character_id = ? "
            + "AND mine.item_serial = ci.item_serial "
            + "AND mine.item_serial_hi = ci.item_serial_hi)";
    try (var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, characterId);
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          long oid = Integer.toUnsignedLong(rows.getInt(3)) | ((long) rows.getInt(4) << 32);
          if (oid != 0) {
            targetOids.add(oid);
            entries.add(
                new Entry(oid, new Position(rows.getLong(2), Container.BAG, rows.getLong(1))));
          }
        }
      }
    }
    if (other != null) {
      for (Entry entry : other) {
        if (entry != null
            && entry.held() != null
            && (entry.held().owner() == characterId || targetOids.contains(entry.oid()))) {
          entries.add(entry);
        }
      }
    }
    return consistency(entries);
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
