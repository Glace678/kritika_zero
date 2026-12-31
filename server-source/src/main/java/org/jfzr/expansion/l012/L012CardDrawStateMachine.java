// 【模块职责】实现 L012 统一权威待定抽卡状态机，在三轨账本与同品级隔离下接管 0x135B/0xB5E2/0x9077/0x1CDC。
// 【上下游】由 L012CardProtocolRouter 与 L012CardEconomyGuard 调用，复用 account_login_redraw_card/account_login_card/account_login_profile。
// 【线程模型与不变量】所有写操作在单一 WriteTxn 或调用方事务内完成；严格白名单品级、活跃池上限 64、同品级重抽隔离与定卡前零入库。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁新增 DDL、回退全池或双写 p9_traits；变更后运行 L012PendingDrawClosureTest 与 L012EndToEndClosureTest。
package org.jfzr.expansion.l012;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.random.RandomGenerator;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.expansion.l012.L012AccountPointLedger.PointBalance;
import org.jfzr.expansion.l012.L012CardEconomyGuard.GradeRule;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.OpcodeHash;

public final class L012CardDrawStateMachine {
  public static final int MAX_DRAW_COUNT = 50;
  public static final int MAX_REDRAW_COUNT = 5;
  public static final int MAX_ACTIVE_PENDING_CARDS = 64;

  private static final List<String> ORDERED_GRADES =
      List.of("LOW", "MIDDLE", "HIGH", "RARE", "LEGENDARY", "MYTH");

  public record PendingCard(long oidCard, int cardHash, String expirationTime, int redrawCount) {}

  public record OwnedCard(String cardId, int count, int level) {}

  public record DrawOutcome(
      List<PendingCard> created,
      String firstCardId,
      GradeRule rule,
      int totalCost,
      PointBalance balance) {}

  public record RedrawOutcome(
      PendingCard updated,
      String previousCardId,
      String newCardId,
      GradeRule rule,
      PointBalance balance) {}

  @FunctionalInterface
  private interface SqlWork<T> {
    T run(Connection connection) throws Exception;
  }

  private L012CardDrawStateMachine() {}

  public static List<PendingCard> makeRandomCard(
      Database db, SqliteWriteBatchEngine lane, long characterId, String requestedGrade,
      int count, Clock clock, RandomGenerator rng) throws Exception {
    return makeRandomCard(db, lane, characterId, requestedGrade, count, clock, rng, null);
  }

  public static List<PendingCard> makeRandomCard(
      Database db, SqliteWriteBatchEngine lane, long characterId, String requestedGrade,
      int count, Clock clock, RandomGenerator rng, String resourceRoot) throws Exception {
    require(db != null && characterId > 0 && count > 0 && count <= MAX_DRAW_COUNT);
    return runWrite(
        db,
        lane,
        connection -> {
          long accountId = L012AccountPointLedger.resolveAccountId(connection, characterId);
          return makeRandomCardInTxn(
                  connection, accountId, requestedGrade, count, clock, rng, resourceRoot)
              .created();
        });
  }

  public static DrawOutcome makeRandomCardInTxn(
      Connection connection,
      long accountId,
      String requestedGrade,
      int count,
      Clock clock,
      RandomGenerator rng,
      String resourceRoot)
      throws SQLException {
    require(connection != null && accountId > 0 && count > 0 && count <= MAX_DRAW_COUNT);
    L012CardEconomyGuard guard = guardFor(resourceRoot);
    GradeRule rule = guard.ruleForGrade(requestedGrade);
    RandomGenerator effectiveRng = rng == null ? ThreadLocalRandom.current() : rng;
    Instant now = utcNow(clock);
    String expirationIso = L012CardExpirationCodec.defaultExpirationIso(clock);

    int activeCount = pruneExpiredAndCountActive(connection, accountId, now);
    require(activeCount + count <= MAX_ACTIVE_PENDING_CARDS);

    List<String> pool = L012CardCatalog.loadStrictGradePool(connection, rule.grade());
    require(!pool.isEmpty());

    int totalCost = Math.multiplyExact(count, rule.makeRandomCost());
    PointBalance balance =
        L012AccountPointLedger.adjustInTxn(connection, accountId, rule.track(), -totalCost);
    long baseOid = L012CardCatalog.maxPendingOid(connection, accountId);
    List<String> chosenIds = pickIndependentCards(pool, count, effectiveRng);
    List<PendingCard> created =
        insertPendingDraws(connection, accountId, baseOid, chosenIds, expirationIso);
    return new DrawOutcome(created, chosenIds.getFirst(), rule, totalCost, balance);
  }

  public static PendingCard redrawCard(
      Database db, SqliteWriteBatchEngine lane, long characterId, long oidCard,
      Clock clock, RandomGenerator rng) throws Exception {
    return redrawCard(db, lane, characterId, oidCard, clock, rng, null);
  }

  public static PendingCard redrawCard(
      Database db, SqliteWriteBatchEngine lane, long characterId, long oidCard,
      Clock clock, RandomGenerator rng, String resourceRoot) throws Exception {
    require(db != null && characterId > 0 && oidCard > 0);
    return runWrite(
        db,
        lane,
        connection -> {
          long accountId = L012AccountPointLedger.resolveAccountId(connection, characterId);
          return redrawCardInTxn(connection, accountId, oidCard, clock, rng, resourceRoot)
              .updated();
        });
  }

  public static RedrawOutcome redrawCardInTxn(
      Connection connection,
      long accountId,
      long oidCard,
      Clock clock,
      RandomGenerator rng,
      String resourceRoot)
      throws SQLException {
    require(connection != null && accountId > 0 && oidCard > 0);
    RandomGenerator effectiveRng = rng == null ? ThreadLocalRandom.current() : rng;
    Instant now = utcNow(clock);
    L012CardEconomyGuard guard = guardFor(resourceRoot);

    L012CardCatalog.PendingCard existing =
        L012CardCatalog.loadPendingCard(connection, accountId, oidCard, now);
    if (existing.redrawCount() >= MAX_REDRAW_COUNT) {
      throw new IllegalStateException("Redraw limit reached for oid_card=" + oidCard);
    }

    Map<String, String> cardGrades = L012CardCatalog.loadRandomCardGrades(connection);
    String previousCardId = L012CardCatalog.resolveCardIdByHash(cardGrades, existing.cardHash());
    String grade = cardGrades.get(previousCardId);
    GradeRule rule = guard.ruleForGrade(grade);
    String nextCardId =
        L012CardCatalog.pickSameGradeCard(cardGrades, grade, previousCardId, effectiveRng, true);

    PointBalance balance =
        L012AccountPointLedger.adjustInTxn(connection, accountId, rule.track(), -rule.redrawCost());
    long nextHash = OpcodeHash.hash(nextCardId);
    int updatedRows =
        L012CardCatalog.updateRedrawRow(
            connection, accountId, oidCard, nextHash, MAX_REDRAW_COUNT, now);
    if (updatedRows != 1) {
      throw new IllegalStateException("Failed to update redraw card row: " + oidCard);
    }
    PendingCard updated =
        new PendingCard(
            oidCard, Math.toIntExact(nextHash), existing.expirationTime(), existing.redrawCount() + 1);
    return new RedrawOutcome(updated, previousCardId, nextCardId, rule, balance);
  }

  public static int decisionCard(
      Database db, SqliteWriteBatchEngine lane, long characterId, long oidCard, Clock clock)
      throws Exception {
    return decisionCard(db, lane, characterId, oidCard, clock, null);
  }

  public static int decisionCard(
      Database db, SqliteWriteBatchEngine lane, long characterId, long oidCard,
      Clock clock, String resourceRoot) throws Exception {
    require(db != null && characterId > 0 && oidCard > 0);
    return runWrite(
        db,
        lane,
        connection -> {
          long accountId = L012AccountPointLedger.resolveAccountId(connection, characterId);
          return decisionCardInTxn(connection, accountId, oidCard, clock, resourceRoot);
        });
  }

  public static int decisionCardInTxn(
      Connection connection, long accountId, long oidCard, Clock clock, String resourceRoot)
      throws SQLException {
    require(connection != null && accountId > 0 && oidCard > 0);
    Instant now = utcNow(clock);
    L012CardCatalog.PendingCard pending =
        L012CardCatalog.loadPendingCard(connection, accountId, oidCard, now);
    Map<Long, String> knownCards = L012CardCatalog.loadCardHashMap(connection, null);
    String cardId = knownCards.get(pending.cardHash());
    require(cardId != null);
    L012CardCatalog.deletePending(connection, accountId, oidCard);
    mintOwnedCard(connection, accountId, cardId, 1);
    L012CardDisassembleGuard.refreshDeckSummaryIfPresent(connection, accountId, resourceRoot);
    return 1;
  }

  public static int decisionAllCard(
      Database db, SqliteWriteBatchEngine lane, long characterId, int gradeIndex, Clock clock)
      throws Exception {
    return decisionAllCard(db, lane, characterId, gradeIndex, clock, null);
  }

  public static int decisionAllCard(
      Database db, SqliteWriteBatchEngine lane, long characterId, int gradeIndex,
      Clock clock, String resourceRoot) throws Exception {
    require(db != null && characterId > 0 && gradeIndex >= 0 && gradeIndex < ORDERED_GRADES.size());
    return runWrite(
        db,
        lane,
        connection -> {
          long accountId = L012AccountPointLedger.resolveAccountId(connection, characterId);
          return decisionAllCardInTxn(connection, accountId, gradeIndex, clock, resourceRoot);
        });
  }

  public static int decisionAllCardInTxn(
      Connection connection, long accountId, int gradeIndex, Clock clock, String resourceRoot)
      throws SQLException {
    require(connection != null && accountId > 0
        && gradeIndex >= 0 && gradeIndex < ORDERED_GRADES.size());
    String grade = ORDERED_GRADES.get(gradeIndex);
    Instant now = utcNow(clock);
    String nowIso = L012CardExpirationCodec.formatUtcIso(now);
    Map<Long, String> knownCards = L012CardCatalog.loadCardHashMap(connection, grade);
    Map<Long, String> matched =
        collectMatchingPending(connection, accountId, now, nowIso, knownCards);
    require(!matched.isEmpty());
    for (var entry : matched.entrySet()) {
      L012CardCatalog.deletePending(connection, accountId, entry.getKey());
      mintOwnedCard(connection, accountId, entry.getValue(), 1);
    }
    L012CardDisassembleGuard.refreshDeckSummaryIfPresent(connection, accountId, resourceRoot);
    return matched.size();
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
              + " ORDER BY oid_card LIMIT " + MAX_ACTIVE_PENDING_CARDS;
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

  public static PointBalance readPointBalance(
      Database db, SqliteWriteBatchEngine lane, long characterId) throws Exception {
    require(db != null && characterId > 0);
    return runRead(db, lane, connection -> {
      long accountId = L012AccountPointLedger.resolveAccountId(connection, characterId);
      return L012AccountPointLedger.readBalanceInTxn(connection, accountId);
    });
  }

  public static long readPoints(Database db, SqliteWriteBatchEngine lane, long characterId)
      throws Exception {
    return readPointBalance(db, lane, characterId).normalPoint();
  }

  private static L012CardEconomyGuard guardFor(String resourceRoot) {
    if (resourceRoot == null || resourceRoot.isBlank()) {
      return L012CardEconomyGuard.defaultGuard();
    }
    return L012CardEconomyGuard.fromResourceRoot(Path.of(resourceRoot));
  }

  private static int pruneExpiredAndCountActive(
      Connection connection, long accountId, Instant now) throws SQLException {
    List<Long> expiredOids = new ArrayList<>();
    int activeCount = 0;
    String sql =
        "SELECT oid_card, expiration_time FROM account_login_redraw_card WHERE account_id=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          if (L012CardExpirationCodec.isActive(rs.getString(2), now)) {
            activeCount++;
          } else {
            expiredOids.add(rs.getLong(1));
          }
        }
      }
    }
    for (long expiredOid : expiredOids) {
      L012CardCatalog.deletePending(connection, accountId, expiredOid);
    }
    return activeCount;
  }

  private static List<String> pickIndependentCards(
      List<String> pool, int count, RandomGenerator rng) {
    List<String> chosen = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      chosen.add(pool.get(rng.nextInt(pool.size())));
    }
    return chosen;
  }

  private static List<PendingCard> insertPendingDraws(
      Connection connection,
      long accountId,
      long baseOid,
      List<String> chosenIds,
      String expirationIso)
      throws SQLException {
    String sql =
        "INSERT INTO account_login_redraw_card"
            + "(account_id,oid_card,card_hash,expiration_time,redraw_count) VALUES(?,?,?,?,0)";
    List<PendingCard> created = new ArrayList<>(chosenIds.size());
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < chosenIds.size(); i++) {
        long oid = Math.addExact(baseOid, i + 1L);
        int cardHash = Math.toIntExact(OpcodeHash.hash(chosenIds.get(i)));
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

  private static Map<Long, String> collectMatchingPending(
      Connection connection, long accountId, Instant now, String nowIso,
      Map<Long, String> knownCards) throws SQLException {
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
          String cardId = knownCards.get(Integer.toUnsignedLong(rs.getInt(2)));
          if (cardId != null && L012CardExpirationCodec.isActive(rs.getString(3), now)) {
            matched.put(rs.getLong(1), cardId);
          }
        }
      }
    }
    return matched;
  }

  private static void mintOwnedCard(
      Connection connection, long accountId, String cardId, int count) throws SQLException {
    Objects.requireNonNull(cardId, "cardId");
    require(accountId > 0 && !cardId.isBlank() && count >= 1 && count <= 999);
    L012CardCatalog.mintCardInTxn(connection, accountId, cardId, count);
  }

  private static void require(boolean condition) {
    if (!condition) {
      throw new IllegalArgumentException("Invalid or rejected L012 card draw action");
    }
  }
}
