// 【模块职责】实现 L012 持久化待定抽卡状态机，接管 0x135B/0xB5E2/0x9077/0x1CDC 的原子事务流转。
// 【上下游】由 L012CardProtocolRouter_PR994 调用，复用既有 account_login_redraw_card/account_login_card/p9_traits/RandomCardInfo 表。
// 【线程模型与不变量】所有写操作在单一 WriteTxn 或 SqliteWriteBatchEngine 即时写事务内完成；定卡前绝不写入正式图鉴表。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁新增 DDL 或信任客户端卡牌 ID；变更后须跑 L012PendingDrawClosureTest。
package org.jfzr.expansion.l012;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.random.RandomGenerator;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.OpcodeHash;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L012CardDrawStateMachine {
  public static final int MAX_DRAW_COUNT = 50;
  public static final int MAX_REDRAW_COUNT = 5;
  public static final int DRAW_POINT_COST = 3;
  public static final int REDRAW_POINT_COST = 1;

  private static final List<String> ORDERED_GRADES =
      List.of("LOW", "MIDDLE", "HIGH", "RARE", "LEGENDARY", "MYTH");
  private static final Set<String> VALID_GRADES = Set.copyOf(ORDERED_GRADES);

  private static final Logger LOG = LoggerFactory.getLogger(L012CardDrawStateMachine.class);

  public record PendingCard(long oidCard, int cardHash, String expirationTime, int redrawCount) {}

  public record OwnedCard(String cardId, int count, int level) {}

  private record CardHashIndex(Map<Long, String> uniqueCards, Set<Long> ambiguousHashes) {}

  @FunctionalInterface
  private interface SqlWork<T> {
    T run(Connection connection) throws Exception;
  }

  private L012CardDrawStateMachine() {}

  public static List<PendingCard> makeRandomCard(
      Database db, SqliteWriteBatchEngine lane, long characterId, String requestedGrade,
      int count, Clock clock, RandomGenerator rng) throws Exception {
    require(db != null && characterId > 0 && count > 0 && count <= MAX_DRAW_COUNT);
    RandomGenerator effectiveRng = rng == null ? ThreadLocalRandom.current() : rng;
    String expirationIso = L012CardExpirationCodec.defaultExpirationIso(clock);
    int totalCost = Math.multiplyExact(count, DRAW_POINT_COST);

    return runWrite(db, lane, connection -> {
      long accountId = resolveAccountId(connection, characterId);
      List<String> pool = loadCardPool(connection, requestedGrade);
      require(!pool.isEmpty());
      deductPoints(connection, characterId, totalCost);
      long baseOid = maxPendingOid(connection, accountId);
      return insertPendingDraws(
          connection, accountId, baseOid, count, pool, expirationIso, effectiveRng);
    });
  }

  public static PendingCard redrawCard(
      Database db, SqliteWriteBatchEngine lane, long characterId, long oidCard,
      Clock clock, RandomGenerator rng) throws Exception {
    require(db != null && characterId > 0 && oidCard > 0);
    RandomGenerator effectiveRng = rng == null ? ThreadLocalRandom.current() : rng;
    Instant now = utcNow(clock);
    String nowIso = L012CardExpirationCodec.formatUtcIso(now);

    return runWrite(db, lane, connection -> {
      long accountId = resolveAccountId(connection, characterId);
      PendingCard existing = findActivePending(connection, accountId, oidCard, now, nowIso);
      require(existing != null && existing.redrawCount() < MAX_REDRAW_COUNT);
      List<String> pool = loadCardPool(connection, null);
      require(!pool.isEmpty());
      String nextCardId = pool.get(effectiveRng.nextInt(pool.size()));
      int nextHash = Math.toIntExact(OpcodeHash.hash(nextCardId));
      deductPoints(connection, characterId, REDRAW_POINT_COST);
      updatePendingHash(connection, accountId, oidCard, nextHash, nowIso);
      return new PendingCard(
          oidCard, nextHash, existing.expirationTime(), existing.redrawCount() + 1);
    });
  }

  public static int decisionCard(
      Database db, SqliteWriteBatchEngine lane, long characterId, long oidCard, Clock clock)
      throws Exception {
    require(db != null && characterId > 0 && oidCard > 0);
    Instant now = utcNow(clock);
    String nowIso = L012CardExpirationCodec.formatUtcIso(now);

    return runWrite(db, lane, connection -> {
      long accountId = resolveAccountId(connection, characterId);
      PendingCard pending = findActivePending(connection, accountId, oidCard, now, nowIso);
      require(pending != null);
      CardHashIndex knownCards = loadCardHashMap(connection, null);
      long targetHash = Integer.toUnsignedLong(pending.cardHash());
      if (knownCards.ambiguousHashes().contains(targetHash)) {
        LOG.warn("Rejected L012 decisionCard due to ambiguous card_hash={} accountId={} oidCard={}",
            targetHash, accountId, oidCard);
        require(false);
      }
      String cardId = knownCards.uniqueCards().get(targetHash);
      require(cardId != null);
      deletePending(connection, accountId, oidCard);
      mintOwnedCard(connection, accountId, cardId, 1);
      return 1;
    });
  }

  public static int decisionAllCard(
      Database db, SqliteWriteBatchEngine lane, long characterId, int gradeIndex, Clock clock)
      throws Exception {
    require(db != null && characterId > 0 && gradeIndex >= 0 && gradeIndex < ORDERED_GRADES.size());
    String grade = ORDERED_GRADES.get(gradeIndex);
    Instant now = utcNow(clock);
    String nowIso = L012CardExpirationCodec.formatUtcIso(now);

    return runWrite(db, lane, connection -> {
      long accountId = resolveAccountId(connection, characterId);
      CardHashIndex knownCards = loadCardHashMap(connection, grade);
      Map<Long, String> matched =
          collectMatchingPending(connection, accountId, now, nowIso, knownCards);
      require(!matched.isEmpty());
      for (var entry : matched.entrySet()) {
        deletePending(connection, accountId, entry.getKey());
        mintOwnedCard(connection, accountId, entry.getValue(), 1);
      }
      return matched.size();
    });
  }

  public static List<PendingCard> listActivePendingCards(
      Database db, SqliteWriteBatchEngine lane, long characterId, Clock clock) throws Exception {
    require(db != null && characterId > 0);
    Instant now = utcNow(clock);
    String nowIso = L012CardExpirationCodec.formatUtcIso(now);

    return runRead(db, lane, connection -> {
      String sql =
          "SELECT oid_card,card_hash,expiration_time,redraw_count FROM account_login_redraw_card"
              + " WHERE account_id=(SELECT account_id FROM game_character WHERE id=?) AND "
              + L012CardExpirationCodec.SQL_ACTIVE_FILTER
              + " ORDER BY oid_card LIMIT 64";
      List<PendingCard> rows = new ArrayList<>();
      try (PreparedStatement ps = connection.prepareStatement(sql)) {
        ps.setLong(1, characterId);
        ps.setString(2, nowIso);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            addIfActive(rows, rs, now);
          }
        }
      }
      return List.copyOf(rows);
    });
  }

  public static List<OwnedCard> listOwnedCards(
      Database db, SqliteWriteBatchEngine lane, long characterId) throws Exception {
    require(db != null && characterId > 0);
    return runRead(db, lane, connection -> {
      String sql =
          "SELECT card_id,count,level FROM account_login_card"
              + " WHERE account_id=(SELECT account_id FROM game_character WHERE id=?)"
              + " ORDER BY card_id LIMIT 256";
      List<OwnedCard> rows = new ArrayList<>();
      try (PreparedStatement ps = connection.prepareStatement(sql)) {
        ps.setLong(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            rows.add(new OwnedCard(rs.getString(1), rs.getInt(2), rs.getInt(3)));
          }
        }
      }
      return List.copyOf(rows);
    });
  }

  public static long readPoints(Database db, SqliteWriteBatchEngine lane, long characterId)
      throws Exception {
    require(db != null && characterId > 0);
    return runRead(db, lane, connection -> {
      String sql = "SELECT coalesce(sum(v),0) FROM p9_traits WHERE owner=? AND k='points'";
      try (PreparedStatement ps = connection.prepareStatement(sql)) {
        ps.setLong(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getLong(1) : 0L;
        }
      }
    });
  }

  private static void addIfActive(List<PendingCard> rows, ResultSet rs, Instant now)
      throws SQLException {
    String expiry = rs.getString(3);
    if (L012CardExpirationCodec.isActive(expiry, now)) {
      rows.add(new PendingCard(rs.getLong(1), rs.getInt(2), expiry, rs.getInt(4)));
    }
  }

  private static Instant utcNow(Clock clock) {
    return (clock == null ? Clock.systemUTC() : clock).instant();
  }

  private static <T> T runWrite(Database db, SqliteWriteBatchEngine lane, SqlWork<T> work)
      throws Exception {
    if (lane != null) {
      return lane.write(true, work::run);
    }
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      T result = work.run(connection);
      tx.commit();
      return result;
    }
  }

  private static <T> T runRead(Database db, SqliteWriteBatchEngine lane, SqlWork<T> work)
      throws Exception {
    if (lane != null) {
      return lane.read(work::run);
    }
    try (Connection connection = db.open()) {
      return work.run(connection);
    }
  }

  private static long resolveAccountId(Connection connection, long characterId) throws SQLException {
    try (PreparedStatement ps =
        connection.prepareStatement("SELECT account_id FROM game_character WHERE id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next());
        long accountId = rs.getLong(1);
        require(accountId > 0);
        return accountId;
      }
    }
  }

  private static List<String> loadCardPool(Connection connection, String requestedGrade)
      throws SQLException {
    boolean filterByGrade = requestedGrade != null && VALID_GRADES.contains(requestedGrade);
    String sql =
        filterByGrade
            ? "SELECT DISTINCT Id FROM RandomCardInfo WHERE Grade=? ORDER BY Id"
            : "SELECT DISTINCT Id FROM RandomCardInfo ORDER BY Id";
    List<String> pool = new ArrayList<>();
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      if (filterByGrade) {
        ps.setString(1, requestedGrade);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String id = rs.getString(1);
          if (id != null && !id.isBlank()) {
            pool.add(id);
          }
        }
      }
    }
    return pool;
  }

  private static CardHashIndex loadCardHashMap(Connection connection, String grade)
      throws SQLException {
    String sql = "SELECT DISTINCT Id, Grade FROM RandomCardInfo";
    Map<Long, String> allUnique = new HashMap<>();
    Map<Long, String> filteredUnique = new HashMap<>();
    Set<Long> ambiguous = new HashSet<>();
    try (PreparedStatement ps = connection.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        indexCardRow(rs.getString(1), rs.getString(2), grade, allUnique, filteredUnique, ambiguous);
      }
    }
    return new CardHashIndex(filteredUnique, ambiguous);
  }

  private static void indexCardRow(
      String id, String rowGrade, String gradeFilter, Map<Long, String> allUnique,
      Map<Long, String> filteredUnique, Set<Long> ambiguous) {
    if (id == null || id.isBlank()) {
      return;
    }
    long hash = OpcodeHash.hash(id);
    if (ambiguous.contains(hash)) {
      return;
    }
    String existing = allUnique.putIfAbsent(hash, id);
    if (existing != null && !existing.equals(id)) {
      allUnique.remove(hash);
      filteredUnique.remove(hash);
      ambiguous.add(hash);
      return;
    }
    if (gradeFilter == null || gradeFilter.equals(rowGrade)) {
      filteredUnique.put(hash, id);
    }
  }

  private static void deductPoints(Connection connection, long characterId, int cost)
      throws SQLException {
    require(cost > 0);
    String sql = "UPDATE p9_traits SET v=v-? WHERE owner=? AND k='points' AND v>=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, cost);
      ps.setLong(2, characterId);
      ps.setInt(3, cost);
      require(ps.executeUpdate() == 1);
    }
  }

  private static long maxPendingOid(Connection connection, long accountId) throws SQLException {
    String sql = "SELECT coalesce(max(oid_card),0) FROM account_login_redraw_card WHERE account_id=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static List<PendingCard> insertPendingDraws(
      Connection connection, long accountId, long baseOid, int count,
      List<String> pool, String expirationIso, RandomGenerator rng) throws SQLException {
    String sql =
        "INSERT INTO account_login_redraw_card"
            + "(account_id,oid_card,card_hash,expiration_time,redraw_count) VALUES(?,?,?,?,0)";
    List<PendingCard> created = new ArrayList<>(count);
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < count; i++) {
        long oid = Math.addExact(baseOid, i + 1L);
        String cardId = pool.get(rng.nextInt(pool.size()));
        int cardHash = Math.toIntExact(OpcodeHash.hash(cardId));
        ps.setLong(1, accountId);
        ps.setLong(2, oid);
        ps.setInt(3, cardHash);
        ps.setString(4, expirationIso);
        require(ps.executeUpdate() == 1);
        created.add(new PendingCard(oid, cardHash, expirationIso, 0));
      }
    }
    return List.copyOf(created);
  }

  private static PendingCard findActivePending(
      Connection connection, long accountId, long oidCard, Instant now, String nowIso)
      throws SQLException {
    String sql =
        "SELECT oid_card,card_hash,expiration_time,redraw_count FROM account_login_redraw_card"
            + " WHERE account_id=? AND oid_card=? AND "
            + L012CardExpirationCodec.SQL_ACTIVE_FILTER;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setLong(2, oidCard);
      ps.setString(3, nowIso);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        String expiry = rs.getString(3);
        if (!L012CardExpirationCodec.isActive(expiry, now)) {
          return null;
        }
        return new PendingCard(rs.getLong(1), rs.getInt(2), expiry, rs.getInt(4));
      }
    }
  }

  private static Map<Long, String> collectMatchingPending(
      Connection connection, long accountId, Instant now, String nowIso,
      CardHashIndex knownCards) throws SQLException {
    String sql =
        "SELECT oid_card,card_hash,expiration_time FROM account_login_redraw_card"
            + " WHERE account_id=? AND "
            + L012CardExpirationCodec.SQL_ACTIVE_FILTER
            + " ORDER BY oid_card";
    Map<Long, String> matched = new LinkedHashMap<>();
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setString(2, nowIso);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          collectIfResolvable(rs, accountId, now, knownCards, matched);
        }
      }
    }
    return matched;
  }

  private static void collectIfResolvable(
      ResultSet rs, long accountId, Instant now, CardHashIndex knownCards,
      Map<Long, String> matched) throws SQLException {
    if (!L012CardExpirationCodec.isActive(rs.getString(3), now)) {
      return;
    }
    long oidCard = rs.getLong(1);
    long cardHash = Integer.toUnsignedLong(rs.getInt(2));
    if (knownCards.ambiguousHashes().contains(cardHash)) {
      LOG.warn("Skipped L012 decisionAllCard pending row due to ambiguous card_hash={} accountId={} oidCard={}",
          cardHash, accountId, oidCard);
      return;
    }
    String cardId = knownCards.uniqueCards().get(cardHash);
    if (cardId != null) {
      matched.put(oidCard, cardId);
    }
  }

  private static void updatePendingHash(
      Connection connection, long accountId, long oidCard, int nextHash, String nowIso)
      throws SQLException {
    String sql =
        "UPDATE account_login_redraw_card SET card_hash=?,redraw_count=redraw_count+1"
            + " WHERE account_id=? AND oid_card=? AND redraw_count<? AND "
            + L012CardExpirationCodec.SQL_ACTIVE_FILTER;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, nextHash);
      ps.setLong(2, accountId);
      ps.setLong(3, oidCard);
      ps.setInt(4, MAX_REDRAW_COUNT);
      ps.setString(5, nowIso);
      require(ps.executeUpdate() == 1);
    }
  }

  private static void deletePending(Connection connection, long accountId, long oidCard)
      throws SQLException {
    String sql = "DELETE FROM account_login_redraw_card WHERE account_id=? AND oid_card=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setLong(2, oidCard);
      require(ps.executeUpdate() == 1);
    }
  }

  private static void mintOwnedCard(
      Connection connection, long accountId, String cardId, int count) throws SQLException {
    Objects.requireNonNull(cardId, "cardId");
    require(accountId > 0 && !cardId.isBlank() && count >= 1 && count <= 999);
    String sql =
        "INSERT INTO account_login_card(account_id,card_id,count) VALUES(?,?,?)"
            + " ON CONFLICT(account_id,card_id) DO UPDATE SET count=count+excluded.count";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setString(2, cardId);
      ps.setInt(3, count);
      ps.executeUpdate();
    }
  }

  private static void require(boolean condition) {
    if (!condition) {
      throw new IllegalArgumentException("Invalid or rejected L012 card draw action");
    }
  }
}
