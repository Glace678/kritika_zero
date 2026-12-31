// 【模块职责】只读查询角色在拍卖、点券、交易、未领邮件、个人银行、竞猜押注、商城保管箱、团本待领战利品与小游戏托管奖励中的在途托管状态。
// 【上游入口与下游输出】供角色生命周期删角校验或运维审计调用；传入现有事务连接，返回在途来源列表。
// 【线程模型与不变量】严格只读、不吞异常、不开启额外事务，依赖调用方连接保证一致性快照。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增托管表时同步补充检查项，并运行 PhaseDEconomyRegression 与 L133PersonalBankEscrowGuardTest。

package org.jfzr.economy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Read-only escrow occupancy guard across auction, cash exchange, bilateral trade, mail, personal
 * bank, betting tickets, cash storage, raid pending loot, and minigame tile reward escrow.
 */
public final class EscrowGuard {
  private EscrowGuard() {}

  public static boolean hasActiveEscrow(Connection conn, long characterId) throws SQLException {
    return !listActiveEscrowSources(conn, characterId).isEmpty();
  }

  public static boolean hasActiveNonMailEscrow(Connection conn, long characterId)
      throws SQLException {
    return !listActiveNonMailEscrowSources(conn, characterId).isEmpty();
  }

  public static List<String> listActiveNonMailEscrowSources(Connection conn, long characterId)
      throws SQLException {
    return List.copyOf(collectActiveNonMailEscrowSources(conn, characterId));
  }

  public static List<String> listActiveEscrowSources(Connection conn, long characterId)
      throws SQLException {
    var sources = collectActiveNonMailEscrowSources(conn, characterId);
    if (hasUnclaimedAssetMail(conn, characterId)) {
      sources.add("track2_mail");
    }
    return List.copyOf(sources);
  }

  private static List<String> collectActiveNonMailEscrowSources(
      Connection conn, long characterId) throws SQLException {
    Objects.requireNonNull(conn, "connection");
    if (characterId <= 0L) {
      throw new IllegalArgumentException("Invalid character id: " + characterId);
    }
    var sources = new ArrayList<String>();
    checkSingleKey(conn, "auction_listings",
        "SELECT 1 FROM auction_listings WHERE seller_id=? AND status='ACTIVE' LIMIT 1",
        characterId, sources);
    checkSingleKey(conn, "auction_bids",
        "SELECT 1 FROM auction_bids WHERE bidder_id=? AND status='ACTIVE' LIMIT 1",
        characterId, sources);
    checkSingleKey(conn, "economy_auction_escrow",
        "SELECT 1 FROM economy_auction_escrow WHERE seller=? LIMIT 1",
        characterId, sources);
    checkSingleKey(conn, "p9_trades",
        "SELECT 1 FROM p9_trades WHERE owner=? AND qty>0 LIMIT 1",
        characterId, sources);
    checkSingleKey(conn, "p12_cash_exchange_order",
        "SELECT 1 FROM p12_cash_exchange_order WHERE character_id=? AND status='LISTED' LIMIT 1",
        characterId, sources);
    checkSingleKey(conn, "economy_cash_escrow",
        "SELECT 1 FROM economy_cash_escrow WHERE seller=? LIMIT 1",
        characterId, sources);
    if (hasActiveTradeSession(conn, characterId)) {
      sources.add("trade_sessions");
    }
    checkSingleKey(conn, "trade_escrow_items",
        "SELECT 1 FROM trade_escrow_items WHERE owner_id=? AND state='HELD' LIMIT 1",
        characterId, sources);
    checkSingleKey(conn, "trade_escrow_currency",
        "SELECT 1 FROM trade_escrow_currency WHERE owner_id=? AND state='HELD' LIMIT 1",
        characterId, sources);
    if (hasActiveP12TradeEscrow(conn, characterId)) {
      sources.add("p12_trade_escrow");
    }
    checkSingleKey(conn, "p8_bank_account",
        "SELECT 1 FROM p8_bank_account WHERE owner_id=? AND category=0 AND gold>0 LIMIT 1",
        characterId, sources);
    checkSingleKey(conn, "p8_bank_item",
        "SELECT 1 FROM p8_bank_item WHERE owner_id=? AND category=0 LIMIT 1",
        characterId, sources);
    collectFeatureAndExpansionEscrowSources(conn, characterId, sources);
    return sources;
  }

  private static void collectFeatureAndExpansionEscrowSources(
      Connection conn, long characterId, List<String> sources) throws SQLException {
    checkSingleKey(conn, "p12_betting_ticket",
        "SELECT 1 FROM p12_betting_ticket WHERE character_id=? AND status='PLACED' LIMIT 1",
        characterId, sources);
    checkSingleKey(conn, "character_cash_storage",
        "SELECT 1 FROM character_cash_storage WHERE character_id=? AND status='STORED' LIMIT 1",
        characterId, sources);
    checkSingleKey(conn, "l008_raid_pending_loot",
        "SELECT 1 FROM l008_raid_pending_loot WHERE character_id=? AND status='PENDING' LIMIT 1",
        characterId, sources);
    checkSingleKey(conn, "l007_minigame_tile_escrow",
        "SELECT 1 FROM l007_minigame_tile_escrow WHERE character_id=? AND status='PENDING' LIMIT 1",
        characterId, sources);
  }

  private static boolean hasActiveP12TradeEscrow(Connection conn, long characterId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_trade_escrow")) {
      return false;
    }
    String sql = "SELECT 1 FROM p12_trade_escrow WHERE (initiator_id=? OR partner_id=?) "
        + "AND state NOT IN ('COMMITTED','ROLLED_BACK','CONSERVATION_ERROR') LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      stmt.setLong(2, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void checkSingleKey(
      Connection conn, String table, String sql, long characterId, List<String> sources)
      throws SQLException {
    if (TradeModels.tableExists(conn, table) && exists(conn, sql, characterId)) {
      sources.add(table);
    }
  }

  private static boolean hasActiveTradeSession(Connection conn, long characterId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "trade_sessions")) {
      return false;
    }
    String sql = "SELECT 1 FROM trade_sessions WHERE (initiator_id=? OR partner_id=?) "
        + "AND status IN ('PENDING','OPEN','FIRST_CONFIRMED') LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      stmt.setLong(2, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (rows.next()) {
          return true;
        }
      }
    }
    if (!TradeModels.tableExists(conn, "game_character")) {
      return false;
    }
    return exists(conn,
        "SELECT 1 FROM trade_sessions t JOIN game_character c ON c.id=? AND c.delete_at IS NULL "
            + "WHERE t.status='PENDING' AND TRIM(t.target_name)=TRIM(c.name) LIMIT 1",
        characterId);
  }

  private static boolean hasUnclaimedAssetMail(Connection conn, long characterId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "track2_mail")) {
      return false;
    }
    if (exists(conn,
        "SELECT 1 FROM track2_mail WHERE owner=? AND claimed=0 AND deleted=0 "
            + "AND (gold>0 OR quantity>0) LIMIT 1",
        characterId)) {
      return true;
    }
    if (TradeModels.tableExists(conn, "mail_currency_meta")
        && exists(conn,
            "SELECT 1 FROM track2_mail t JOIN mail_currency_meta m ON m.mail_id=t.id "
                + "WHERE t.owner=? AND t.claimed=0 AND t.deleted=0 "
                + "AND (m.dia>0 OR m.quartz>0) LIMIT 1",
            characterId)) {
      return true;
    }
    return TradeModels.tableExists(conn, "mail_attachments")
        && exists(conn,
            "SELECT 1 FROM track2_mail t JOIN mail_attachments a ON a.mail_id=t.id "
                + "WHERE t.owner=? AND t.claimed=0 AND t.deleted=0 AND a.state='HELD' LIMIT 1",
            characterId);
  }

  private static boolean exists(Connection conn, String sql, long characterId)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }
}
