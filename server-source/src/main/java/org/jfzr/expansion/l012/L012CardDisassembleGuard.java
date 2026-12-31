// 【模块职责】统一 0x9510 单卡分解、0xF3B8 批量分解与 0x544F 升星的底卡保底守卫、三轨入账与原子事务扣减。
// 【上下游】由 L012CardProtocolRouter 或测试入口调用；读写 account_login_card、account_login_profile 与 p9_card_deck_summary。
// 【线程模型与不变量】所有写路径在 WriteTxn(BEGIN IMMEDIATE) 串行写锁内执行；始终强制 count>n 保留至少 1 张图鉴底卡，禁止归零 DELETE。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后执行 L012DisassembleConcurrencyTest 与 L012EndToEndClosureTest。
package org.jfzr.expansion.l012;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.feature.CardDeckSupport;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.WriteTxn;

/**
 * Unified L012 guard for card disassembly (0x9510 / 0xF3B8) and star upgrade (0x544F).
 * Always preserves at least 1 base card row in account_login_card and never issues zero-count DELETE.
 */
public final class L012CardDisassembleGuard {
  public static final int MIN_RETAINED_BASE_CARDS = 1;
  public static final int MAX_SINGLE_OPERATION_COUNT = 999;
  private static final String[] CARD_GRADES = {
    "LOW", "MIDDLE", "HIGH", "RARE", "LEGENDARY", "MYTH"
  };

  private record DeckSlotRow(int level, int wins, int draws, int losses, String cardId) {}

  private L012CardDisassembleGuard() {}

  public static int disassembleCard(
      Database db,
      long ownerCharacterId,
      long accountId,
      String cardId,
      int requestedCount,
      String resourceRoot)
      throws SQLException {
    require(db != null, "Database must not be null");
    try (Connection connection = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(connection)) {
      int result =
          disassembleCardInTxn(
              connection, ownerCharacterId, accountId, cardId, requestedCount, resourceRoot);
      tx.commit();
      return result;
    }
  }

  public static int disassembleCardInTxn(
      Connection connection,
      long ownerCharacterId,
      long accountId,
      String cardId,
      int requestedCount,
      String resourceRoot)
      throws SQLException {
    require(connection != null, "Connection must not be null");
    require(ownerCharacterId > 0 && accountId > 0, "Invalid character or account id");
    require(cardId != null && !cardId.isBlank(), "Card id must not be blank");
    require(
        requestedCount >= 1 && requestedCount <= MAX_SINGLE_OPERATION_COUNT,
        "Disassemble count out of range");

    String grade = L012CardCatalog.findCardGrade(connection, cardId);
    L012CardEconomyGuard.GradeRule rule = guardFor(resourceRoot).ruleForGrade(grade);

    // 无论目标卡是否已装配，统一强制 count > requestedCount（至少保留 1 张图鉴底卡），彻底移除归零 DELETE。
    int updated =
        exec(
            connection,
            "UPDATE account_login_card SET count=count-? WHERE account_id=? AND card_id=?"
                + " AND count>?",
            requestedCount,
            accountId,
            cardId,
            requestedCount);
    require(updated == 1, "Insufficient duplicate cards to preserve base copy");

    int yield = Math.multiplyExact(rule.disassembleYield(), requestedCount);
    L012AccountPointLedger.adjustInTxn(connection, accountId, rule.track(), yield);
    refreshDeckSummaryIfPresent(connection, accountId, resourceRoot);
    return requestedCount;
  }

  public static int disassembleAllByGrade(
      Database db, long ownerCharacterId, long accountId, int gradeIndex, String resourceRoot)
      throws SQLException {
    require(db != null, "Database must not be null");
    try (Connection connection = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(connection)) {
      int result =
          disassembleAllByGradeInTxn(
              connection, ownerCharacterId, accountId, gradeIndex, resourceRoot);
      tx.commit();
      return result;
    }
  }

  public static int disassembleAllByGradeInTxn(
      Connection connection,
      long ownerCharacterId,
      long accountId,
      int gradeIndex,
      String resourceRoot)
      throws SQLException {
    require(connection != null, "Connection must not be null");
    require(ownerCharacterId > 0 && accountId > 0, "Invalid character or account id");
    require(gradeIndex >= 0 && gradeIndex < CARD_GRADES.length, "Invalid card grade index");

    String grade = CARD_GRADES[gradeIndex];
    L012CardEconomyGuard.GradeRule rule = guardFor(resourceRoot).ruleForGrade(grade);
    int totalExcess = sumExcessCopies(connection, accountId, grade);
    require(totalExcess > 0, "No duplicate cards available for batch disassemble");

    exec(
        connection,
        "UPDATE account_login_card SET count=1 WHERE account_id=? AND count>1"
            + " AND card_id IN(SELECT Id FROM RandomCardInfo WHERE Grade=?)",
        accountId,
        grade);
    int yield = Math.multiplyExact(rule.disassembleYield(), totalExcess);
    L012AccountPointLedger.adjustInTxn(connection, accountId, rule.track(), yield);
    refreshDeckSummaryIfPresent(connection, accountId, resourceRoot);
    return totalExcess;
  }

  public static int upgradeCardStar(
      Database db, long accountId, String cardId, int consumeCount, String resourceRoot)
      throws SQLException {
    require(db != null, "Database must not be null");
    try (Connection connection = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(connection)) {
      int result = upgradeCardStarInTxn(connection, accountId, cardId, consumeCount, resourceRoot);
      tx.commit();
      return result;
    }
  }

  public static int upgradeCardStarInTxn(
      Connection connection, long accountId, String cardId, int consumeCount, String resourceRoot)
      throws SQLException {
    require(connection != null, "Connection must not be null");
    require(accountId > 0 && cardId != null && !cardId.isBlank(), "Invalid account or card id");
    require(
        consumeCount >= 1 && consumeCount <= MAX_SINGLE_OPERATION_COUNT,
        "Star upgrade consume count out of range");

    int updated =
        exec(
            connection,
            "UPDATE account_login_card SET count=count-?,level=level+1"
                + " WHERE account_id=? AND card_id=? AND count>? AND level<? AND level+1=?",
            consumeCount,
            accountId,
            cardId,
            consumeCount,
            CardDeckSupport.MAX_CARD_LEVEL,
            consumeCount);
    require(updated == 1, "Star upgrade preconditions not met");

    refreshDeckSummaryIfPresent(connection, accountId, resourceRoot);
    return consumeCount;
  }

  private static int sumExcessCopies(Connection connection, long accountId, String grade)
      throws SQLException {
    int total = 0;
    String sql =
        "SELECT count FROM account_login_card WHERE account_id=? AND count>1"
            + " AND card_id IN(SELECT Id FROM RandomCardInfo WHERE Grade=?)";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setString(2, grade);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          total = Math.addExact(total, rs.getInt(1) - MIN_RETAINED_BASE_CARDS);
        }
      }
    }
    return total;
  }

  private static L012CardEconomyGuard guardFor(String resourceRoot) {
    if (resourceRoot == null || resourceRoot.isBlank()) {
      return L012CardEconomyGuard.defaultGuard();
    }
    return L012CardEconomyGuard.fromResourceRoot(Path.of(resourceRoot));
  }

  static void refreshDeckSummaryIfPresent(
      Connection connection, long accountId, String resourceRoot) throws SQLException {
    if (!tableExists(connection, "p9_card_deck_slot")
        || !tableExists(connection, "p9_card_deck_summary")) {
      return;
    }
    List<DeckSlotRow> slots = readDeckSlots(connection, accountId);
    Map<String, Map<String, Double>> catalog = CollectionPassiveService.cardCatalog(resourceRoot);
    Map<String, Double> passiveTotals = new LinkedHashMap<>();
    int totalLevel = 0;
    int totalWins = 0;
    int totalDraws = 0;
    int totalLosses = 0;
    for (DeckSlotRow slot : slots) {
      totalLevel = Math.addExact(totalLevel, slot.level());
      totalWins = Math.addExact(totalWins, slot.wins());
      totalDraws = Math.addExact(totalDraws, slot.draws());
      totalLosses = Math.addExact(totalLosses, slot.losses());
      Map<String, Double> stats = catalog.get(slot.cardId());
      if (stats != null) {
        mergeFiniteStats(passiveTotals, stats);
      }
    }
    writeDeckSummary(
        connection, accountId, slots.size(), totalLevel, totalWins, totalDraws, totalLosses,
        passiveTotals);
  }

  private static List<DeckSlotRow> readDeckSlots(Connection connection, long accountId)
      throws SQLException {
    List<DeckSlotRow> rows = new ArrayList<>();
    String sql =
        "SELECT c.level, c.win_count, c.draw_count, c.lose_count, s.card_id"
            + " FROM p9_card_deck_slot s JOIN account_login_card c"
            + " ON c.account_id=s.account_id AND c.card_id=s.card_id"
            + " WHERE s.account_id=? ORDER BY s.slot_index";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(
              new DeckSlotRow(
                  rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4), rs.getString(5)));
        }
      }
    }
    return rows;
  }

  private static void writeDeckSummary(
      Connection connection,
      long accountId,
      int equippedCount,
      int totalLevel,
      int totalWins,
      int totalDraws,
      int totalLosses,
      Map<String, Double> passiveTotals)
      throws SQLException {
    exec(connection, "DELETE FROM p9_card_deck_summary WHERE account_id=?", accountId);
    writeMetric(connection, accountId, "equipped_count", equippedCount, 0);
    writeMetric(connection, accountId, "total_star_level", totalLevel, 0);
    writeMetric(connection, accountId, "total_wins", totalWins, 0);
    writeMetric(connection, accountId, "total_draws", totalDraws, 0);
    writeMetric(connection, accountId, "total_losses", totalLosses, 0);
    for (var entry : passiveTotals.entrySet()) {
      writeMetric(connection, accountId, entry.getKey(), entry.getValue(), 1);
    }
  }

  private static void mergeFiniteStats(Map<String, Double> target, Map<String, Double> delta) {
    for (var entry : delta.entrySet()) {
      double next = target.getOrDefault(entry.getKey(), 0.0) + entry.getValue();
      require(Double.isFinite(next), "Non-finite passive stat value");
      target.put(entry.getKey(), next);
    }
  }

  private static void writeMetric(
      Connection connection, long accountId, String key, double value, int isStaticStat)
      throws SQLException {
    exec(
        connection,
        "INSERT INTO p9_card_deck_summary(account_id,stat_key,stat_value,is_static_stat)"
            + " VALUES(?,?,?,?)",
        accountId,
        key,
        value,
        isStaticStat);
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int exec(Connection connection, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      return ps.executeUpdate();
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new IllegalArgumentException(message);
    }
  }
}
