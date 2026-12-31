// 【模块职责】在自动对战选牌 (0x034B) 与卡组入槽前，强制校验卡牌目录白名单与账号拥有权。
// 【上下游】由 CardSelection (0x034B) 及 L012CardDeckPresetService 调用；只读查询 RandomCardInfo 与 account_login_card。
// 【线程模型与不变量】纯只读校验不写库；缺表、非白名单或 count<=0 一律 fail-closed 拒单。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更白名单来源前核对 RandomCardInfo 结构，改后运行 L012DeckPresetAndSynergyTest。
package org.jfzr.expansion.l012;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import org.jfzr.data.Database;

public final class L012AutoBattleOwnershipGuard {
  private L012AutoBattleOwnershipGuard() {}

  public static void verifySelectionAllowed(Database db, long accountId, String cardId)
      throws SQLException {
    verifySelectionAllowed(db, accountId, cardId, true);
  }

  public static void verifySelectionAllowed(
      Database db, long accountId, String cardId, boolean adding) throws SQLException {
    if (db == null) {
      throw new IllegalArgumentException("database must not be null");
    }
    try (Connection connection = db.open()) {
      verifySelectionAllowed(connection, accountId, cardId, adding);
    }
  }

  public static void verifySelectionAllowed(Connection connection, long accountId, String cardId)
      throws SQLException {
    verifySelectionAllowed(connection, accountId, cardId, true);
  }

  public static void verifySelectionAllowed(
      Connection connection, long accountId, String cardId, boolean adding) throws SQLException {
    if (connection == null || accountId <= 0) {
      throw new IllegalArgumentException("invalid connection or accountId");
    }
    if (cardId == null || cardId.isBlank()) {
      throw new IllegalArgumentException("cardId must not be blank");
    }
    if (!adding) {
      return;
    }
    if (!isInRandomCardCatalog(connection, cardId)) {
      throw new IllegalArgumentException("card not in RandomCardInfo catalog: " + cardId);
    }
    if (!isOwnedByAccount(connection, accountId, cardId)) {
      throw new IllegalArgumentException("account does not own card: " + cardId);
    }
  }

  public static void verifyOwnedCards(
      Connection connection, long accountId, Collection<String> cardIds) throws SQLException {
    if (cardIds == null) {
      throw new IllegalArgumentException("cardIds must not be null");
    }
    for (String cardId : cardIds) {
      verifySelectionAllowed(connection, accountId, cardId, true);
    }
  }

  public static boolean isCardOwnedAndWhitelisted(
      Connection connection, long accountId, String cardId) throws SQLException {
    if (connection == null || accountId <= 0 || cardId == null || cardId.isBlank()) {
      return false;
    }
    return isInRandomCardCatalog(connection, cardId)
        && isOwnedByAccount(connection, accountId, cardId);
  }

  private static boolean isInRandomCardCatalog(Connection connection, String cardId)
      throws SQLException {
    if (!tableExists(connection, "RandomCardInfo")) {
      return false;
    }
    return countMatch(connection, "SELECT count(*) FROM RandomCardInfo WHERE Id=?", cardId) > 0;
  }

  private static boolean isOwnedByAccount(Connection connection, long accountId, String cardId)
      throws SQLException {
    if (!tableExists(connection, "account_login_card")) {
      return false;
    }
    String sql =
        "SELECT count(*) FROM account_login_card WHERE account_id=? AND card_id=? AND count>0";
    return countMatch(connection, sql, accountId, cardId) == 1;
  }

  private static long countMatch(Connection connection, String sql, Object... args)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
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
}
