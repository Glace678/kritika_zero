/*
 * 【模块职责】解析原库存高低位序列并核查背包及拍卖托管中的单一有效身份。
 * 【上游入口与下游输出】由交易、挂牌、强化与出售在同一连接内校验 character_inventory 和 economy_auction_escrow。
 * 【线程模型与不变量】先获得写锁再查；不将行号和非零物品序列混用，重复、缺失或歧义均拒绝。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改变序列布局时同步 SQL 与 Java 两种拼接方式，复测高位相同低位的多页签用例。
 */
package org.jfzr.economy.zenith;

import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.scalar;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

public final class StockIdentity {
  private static final String SERIAL = """
      COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32) | (item_serial & 4294967295)),0),id)
      """;
  private static final String OWNER_COUNT = """
      SELECT (SELECT count(*) FROM character_inventory WHERE %s = ?1)
        + (SELECT count(*) FROM economy_auction_escrow WHERE item_uid=?1)
      """.formatted(SERIAL);
  private static final String BY_ROW = "SELECT " + SERIAL
      + " FROM character_inventory WHERE id=? AND character_id=?";
  private static final String CHECK_ROW = "SELECT count(*) FROM character_inventory "
      + "WHERE character_id=? AND " + SERIAL + "=? AND stack_count=? AND item_id=?";

  private StockIdentity() {}

  public static long owned(Connection connection, long owner, long rowId) throws SQLException {
    long uid = scalar(connection, BY_ROW, rowId, owner);
    verify(connection, uid, 1);
    return uid;
  }

  public static void verify(Connection connection, long uid, int expected) throws SQLException {
    if (uid == 0 || scalar(connection, OWNER_COUNT, uid) != expected) {
      throw new BusinessRejectionException("Non-unique or absent stock identity");
    }
  }

  public static void assertStack(
      Connection connection, long owner, long uid, String item, int remaining) throws SQLException {
    int expected = remaining > 0 ? 1 : 0;
    verify(connection, uid, expected);
    if (remaining < 0 || scalar(connection, CHECK_ROW, owner, uid, remaining, item) != expected) {
      throw new BusinessRejectionException("Stock count or owner diverged");
    }
  }

  public static boolean hasIdentityColumns(Connection connection) throws SQLException {
    return scalar(connection, """
        SELECT count(*) FROM pragma_table_info('character_inventory')
        WHERE name IN ('id','item_serial','item_serial_hi','slot_key','tab')
        """) == 5;
  }

  public static boolean table(Connection connection, String name) throws SQLException {
    return scalar(connection, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name=?", name) == 1;
  }

  public static void assertWallet(Connection connection, long id, long gold, long dia) throws SQLException {
    long count = scalar(connection, """
        SELECT count(*) FROM game_character WHERE id=? AND gold=? AND dia=?
          AND typeof(gold)='integer' AND typeof(dia)='integer'
        """, id, gold, dia);
    if (count != 1) {
      throw new BusinessRejectionException("Wallet postcondition failed");
    }
  }
}
