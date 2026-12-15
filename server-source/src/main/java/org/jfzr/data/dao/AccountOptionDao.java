/*
 * 【模块职责】保存登录账号的客户端选项并确认重置标记。
 * 【上游入口与下游输出】LoginBusinessFrames 提供已认证账号和 JSON，写 account_protocol_option。
 * 【线程模型与不变量】使用调用传入连接及事务封装；写前检验账号和原生 JSON 对象形状。
 * 【安全修改指南（供人类与轻量 AI 阅读）】合成库测无账号、非法 JSON 和已删除账号，不放宽更新范围。
 */
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.feature.WriteTxn;

/** The baseline account option table already uses the account id as its ownership key. */
public final class AccountOptionDao {
  private AccountOptionDao() {}

  public static void update(Connection connection, long account, String json) throws SQLException {
    if (account <= 0) {
      throw new IllegalArgumentException("No authenticated account");
    }

    try (var txn = new WriteTxn(connection)) {
      validate(connection, json);
      try (var statement =
          connection.prepareStatement(
              """
                INSERT INTO account_protocol_option(account_id,json_value,input_command_reset,source,updated_at)
                SELECT id,?,0,'client UpdateAccountOption',CURRENT_TIMESTAMP FROM account WHERE id=?
                ON CONFLICT(account_id) DO UPDATE SET json_value=excluded.json_value,
                    source=excluded.source,updated_at=CURRENT_TIMESTAMP
                """)) {
        statement.setString(1, json);
        statement.setLong(2, account);
        if (statement.executeUpdate() != 1) {
          throw new IllegalArgumentException("Account no longer exists");
        }
      }
      txn.commit();
    }
  }

  public static void acknowledgeReset(Connection connection, long account) throws SQLException {
    if (account <= 0) {
      throw new IllegalArgumentException("No authenticated account");
    }

    try (var txn = new WriteTxn(connection);
        var statement =
            connection.prepareStatement(
                """
                UPDATE account_protocol_option SET input_command_reset=0,updated_at=CURRENT_TIMESTAMP
                WHERE account_id=?
                """)) {
      statement.setLong(1, account);
      statement.executeUpdate();
      txn.commit();
    }
  }

  private static void validate(Connection connection, String json) throws SQLException {
    try (var statement =
        connection.prepareStatement(
            """
            SELECT json_valid(?),CASE WHEN json_valid(?) THEN
            json_type(?,'$.IC.Commands')='array' AND json_type(?,'$.OP')='array'
            AND json_extract(?,'$.Ver')=1
            AND NOT EXISTS(SELECT 1 FROM json_each(?,'$.OP') WHERE type!='object')
            ELSE 0 END
            """)) {
      for (int i = 1; i <= 6; i++) {
        statement.setString(i, json);
      }

      try (var rows = statement.executeQuery()) {
        if (!rows.next() || rows.getInt(1) != 1 || rows.getInt(2) != 1) {
          throw new IllegalArgumentException("Account options differ from native JSON schema");
        }
      }
    }
  }
}
