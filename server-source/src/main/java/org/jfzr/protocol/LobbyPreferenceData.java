// 【模块职责】读取和保存已经验明归属的界面配置，不接受连接或判断身份。
// 【上游入口与下游输出】只服务现有大厅业务；入口仍负责授权、路由与异常边界。
// 【线程模型与不变量】一次调用只持有本次数据库连接，不缓存玩家状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】用隔离玩家和正常数据核对展示值；不要更改游戏数值。

package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Base64;
import org.jfzr.data.Database;

final class LobbyPreferenceData {
  static final int MAX_ACCOUNT_OPTION_BYTES = 262_144;
  static final int MAX_ACCOUNT_OPTION_EXPANSION_RATIO = 64;
  private static final int MIN_RATIO_CHECK_BYTES = 4096;

  private LobbyPreferenceData() {}

  record StoredAccountOption(String json, boolean reset) {}

  static StoredAccountOption readStoredAccountOption(Connection connection, long account)
      throws SQLException {
    try (var statement =
        connection.prepareStatement(
            "SELECT json_value,input_command_reset FROM account_protocol_option WHERE account_id=?")) {
      statement.setLong(1, account);
      try (var row = statement.executeQuery()) {
        if (!row.next()) {
          throw new IllegalStateException("Missing account options");
        }

        return new StoredAccountOption(row.getString(1), row.getBoolean(2));
      }
    }
  }

  static void save(Database db, long account, PacketReader input) {
    int length = input.u16();
    if (length < 2 || length != input.remaining()) {
      throw new IllegalArgumentException("Invalid account option length");
    }

    byte[] encoded = input.bytes(length);
    if (encoded[length - 1] != 0) {
      throw new IllegalArgumentException("Missing account option terminator");
    }

    String[] parts = new String(encoded, 0, length - 1, StandardCharsets.US_ASCII).split("\\|", -1);
    if (parts.length != 3) {
      throw new IllegalArgumentException("Invalid account option compression envelope");
    }

    byte[] compressed = Base64.getDecoder().decode(parts[0]);
    int inputBytes = Integer.parseInt(parts[1]);
    int outputBytes = Integer.parseInt(parts[2]);
    if (inputBytes <= 0
        || inputBytes != compressed.length
        || outputBytes < 2
        || outputBytes > MAX_ACCOUNT_OPTION_BYTES
        || (outputBytes & 1) != 0) {
      throw new IllegalArgumentException("Invalid account option sizes");
    }
    if (outputBytes > MIN_RATIO_CHECK_BYTES
        && outputBytes > (long) inputBytes * MAX_ACCOUNT_OPTION_EXPANSION_RATIO) {
      throw new IllegalArgumentException("Account option compression ratio exceeds limit");
    }
    byte[] json =
        RawLzmaCodec.decompressSized(
            compressed,
            new RawLzmaCodec.Properties(3, 0, 2, 16384),
            outputBytes,
            MAX_ACCOUNT_OPTION_BYTES,
            MAX_ACCOUNT_OPTION_EXPANSION_RATIO);
    try (var connection = db.open()) {
      String decoded =
          StandardCharsets.UTF_16LE.newDecoder().decode(java.nio.ByteBuffer.wrap(json)).toString();
      org.jfzr.data.dao.AccountOptionDao.update(connection, account, decoded);
    } catch (java.nio.charset.CharacterCodingException failure) {
      throw new IllegalArgumentException("Malformed UTF-16 account options", failure);
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot persist account options", failure);
    }
  }

  static void acknowledgeReset(Database db, long account) {
    try (var connection = db.open()) {
      org.jfzr.data.dao.AccountOptionDao.acknowledgeReset(connection, account);
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot persist input reset acknowledgement", failure);
    }
  }
}
