/* 【模块职责】通过自有交易入口核实一张要约内的金币与钻石一起落盘或一起回滚。
 * 【上下游】复用 Phase D 正常角色、正式交易分派、临时 SQLite 文件和独立连接回读。
 * 【不变量】正常编辑、数据库临时失败、重试及撤单均不能发布半张要约。
 * 【修改指南】分别核对钱包、托管行与会话版本，不以成功回包代替余额。
 */
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.Statement;
import java.util.HashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.protocol.PacketWriter;

public final class TradeCurrencyOfferRegression {
  private TradeCurrencyOfferRegression() {}

  private record Balance(long gold, long dia, long heldGold, long heldDia, long version) {}

  private static Balance read(Database db, String tradeId) throws Exception {
    String sql = "SELECT c.gold, c.dia, t.version,"
        + " MAX(CASE WHEN e.asset='GOLD' THEN e.amount ELSE 0 END),"
        + " MAX(CASE WHEN e.asset='DIA' THEN e.amount ELSE 0 END)"
        + " FROM trade_sessions t JOIN game_character c ON c.id=t.initiator_id"
        + " LEFT JOIN trade_escrow_currency e ON e.trade_id=t.trade_id AND e.owner_id=c.id"
        + " WHERE t.trade_id=? GROUP BY t.trade_id";
    try (var conn = db.open(); var statement = conn.prepareStatement(sql)) {
      statement.setString(1, tradeId);
      try (var row = statement.executeQuery()) {
        if (!row.next()) {
          throw new AssertionError("no trade");
        }
        return new Balance(row.getLong(1), row.getLong(2), row.getLong(4), row.getLong(5), row.getLong(3));
      }
    }
  }

  private static boolean offer(P12WaveStateDao dao, int gold, int dia) throws Exception {
    int op = P12SocialService.OP_TRADE_PUT_GOLD;
    byte[] fields = new PacketWriter().u32(gold).u32(dia).toByteArray();
    var result = new HashMap<String, Object>();
    P12SocialService.delegateLiveTrade(dao, 1, "Alice", op, fields, result);
    return result.get("Gold") instanceof Number value && value.intValue() == gold
        && result.get("Dia") instanceof Number gems && gems.intValue() == dia;
  }

  private static void execute(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement statement = conn.createStatement()) {
      statement.execute(sql);
    }
  }

  private static void check(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }

  public static void run(Database db) throws Exception {
    var service = new TradeTransactionService(db);
    String id = service.beginOpenTrade(1, 2, "Bob").tradeId();
    var dao = new P12WaveStateDao(db);
    check(offer(dao, 120, 80), "initial own two-currency edit");
    Balance before = read(db, id);
    check(before.gold == 4880 && before.dia == 920 && before.heldGold == 120 && before.heldDia == 80,
        "initial offer balances: " + before);
    execute(db, "CREATE TRIGGER cp_test_dia BEFORE UPDATE ON trade_escrow_currency WHEN NEW.asset='DIA'"
        + " BEGIN SELECT RAISE(ABORT, 'temporary fixture write failure'); END");
    check(!offer(dao, 150, 90), "failed second write reported as success");
    Balance after = read(db, id);
    check(before.equals(after), "half-published offer: before=" + before + " after=" + after);
    execute(db, "DROP TRIGGER cp_test_dia");
    check(offer(dao, 150, 90), "retry failed");
    Balance retry = read(db, id);
    check(retry.gold == 4850 && retry.dia == 910 && retry.heldGold == 150 && retry.heldDia == 90,
        "retry reserved more than the offer: " + retry);
    service.cancelTrade(2, id);
    Balance end = read(db, id);
    check(end.gold == 5000 && end.dia == 1000, "cancel did not restore both assets: " + end);
    System.out.println("two-currency offer rollback/retry/cancel: " + before + " -> " + after + " -> " + retry);
  }
}
