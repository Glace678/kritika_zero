/* 【模块职责】将玩家挂单的整数金币和钻石报价封存，匹配或撤回时只能结算一次。
 * 【上游入口与下游输出】0xBB33/0xCB21/0x057A 经 P12StockSaveBridge 更新 gameplay 钱包、订单和 economy_cash_escrow。
 * 【线程模型与不变量】同一 WAL 写锁下核对原始整数；浮点汇率只供显示，绝不反推扣款。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动币种时先核对 game_character.dia 与商城点数的边界，运行点券错价及并发测试。
 */

package org.jfzr.economy.zenith;

import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.player;
import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.scalar;
import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.update;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

public record CashEscrow(long order, int seller, long gold, long dia) {
  public CashEscrow {
    if (order < 1 || seller < 1 || gold < 1 || dia < 1 || gold > Integer.MAX_VALUE || dia > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Invalid exchange order");
    }
  }

  private String escrow() {
    return "exchange:" + order;
  }

  public void register(Connection connection, long nextGold) throws SQLException {
    var journal = new UnifiedGameLedgerRepository(connection, 0xBB33, "lock:" + escrow());
    if (update(connection, "INSERT INTO economy_cash_escrow VALUES(?,?,?,?)", order, seller, gold, dia) != 1) {
      throw new SQLException("Failed to escrow seller quote");
    }
    verifyCredit(connection, nextGold, seller);
    journal.transfer(player(seller), escrow(), "GOLD", 0, gold, nextGold, gold);
  }

  public static CashEscrow withdraw(Connection connection, long order, int seller, long gold)
      throws SQLException {
    LedgerSchema.install(connection);
    String condition = " WHERE order_id=? AND seller=? AND gold=?";
    long dia = scalar(connection, "SELECT dia FROM economy_cash_escrow" + condition, order, seller, gold);
    var quote = new CashEscrow(order, seller, gold, dia);
    if (update(connection, "DELETE FROM economy_cash_escrow" + condition, order, seller, gold) != 1) {
      throw new BusinessRejectionException("Missing funds in escrow");
    }
    return quote;
  }

  public void cancel(Connection connection, long nextGold) throws SQLException {
    var journal = new UnifiedGameLedgerRepository(connection, 0x057A, "settle:" + escrow());
    verifyCredit(connection, nextGold, seller);
    journal.transfer(escrow(), player(seller), "GOLD", 0, gold, 0, nextGold);
  }

<<<<<<< HEAD
  public void cancelToMail(Connection connection, long mailId) throws SQLException {
    if (mailId <= 0L) {
      throw new BusinessRejectionException("Invalid refund mail id");
    }
    var journal = new UnifiedGameLedgerRepository(connection, 0x057A, "settle:" + escrow());
    journal.transfer(escrow(), "escrow:mail:" + seller + ":" + mailId, "GOLD", 0, gold, 0, gold);
=======
  public static CashEscrow forfeitOrphan(
      Connection connection, long order, int seller, long expectedGold) throws SQLException {
    var quote = withdraw(connection, order, seller, expectedGold);
    var journal = new UnifiedGameLedgerRepository(connection, 0x057A, "forfeit:" + quote.escrow());
    journal.forfeitToOrphanEscrow(quote.escrow(), "GOLD", quote.gold());
    return quote;
>>>>>>> refs/remotes/pr/402
  }

  public void match(Connection connection, int buyer, long[] buyerWallet, long[] sellerWallet)
      throws SQLException {
    var journal = new UnifiedGameLedgerRepository(connection, 0xCB21, "settle:" + escrow());
    StockIdentity.assertWallet(connection, buyer, buyerWallet[0], buyerWallet[1]);
    StockIdentity.assertWallet(connection, seller, sellerWallet[0], sellerWallet[1]);
    journal.transfer(escrow(), player(buyer), "GOLD", 0, gold, 0, buyerWallet[0]);
    journal.transfer(player(buyer), player(seller), "DIA", 0, dia, buyerWallet[1], sellerWallet[1]);
  }

  private static void verifyCredit(Connection connection, long nextGold, int seller) throws SQLException {
    if (scalar(connection, "SELECT gold FROM game_character WHERE id=?", seller) != nextGold) {
      throw new BusinessRejectionException("Gold mutation not persisted");
    }
  }
}
