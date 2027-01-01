// 【模块职责】读取和保存已经验明归属的界面配置，不接受连接或判断身份。
// 【上游入口与下游输出】只服务现有大厅业务；入口仍负责授权、路由与异常边界。
// 【线程模型与不变量】一次调用只持有本次数据库连接，不缓存玩家状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】用隔离玩家和正常数据核对展示值；不要更改游戏数值。

package org.jfzr.protocol;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Base64;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountOptionDao;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class LobbyPreferenceData {
  private static final Logger log = LoggerFactory.getLogger(LobbyPreferenceData.class);
  static final int MAX_ACCOUNT_OPTION_BYTES = 262_144;
  static final int MAX_ACCOUNT_OPTION_EXPANSION_RATIO = 64;
  static final RawLzmaCodec.Properties OPTION_LZMA =
      new RawLzmaCodec.Properties(3, 0, 2, 16384);
  private static final int MIN_RATIO_CHECK_BYTES = 4096;
  private static final String SANITIZE_OP_SQL =
      """
      SELECT
        CASE WHEN json_valid(?) = 1 AND json_type(?, '$.OP') = 'array' THEN
          (SELECT group_concat(COALESCE(json_extract(value, '$.Name'), ''), ',')
           FROM json_each(?, '$.OP')
           WHERE type = 'object'
             AND (LOWER(TRIM(COALESCE(json_extract(value, '$.Name'), ''))) = 'secondpassword_notuse'
                  OR LOWER(TRIM(COALESCE(json_extract(value, '$.Name'), ''))) LIKE 'secondpassword\\_%' ESCAPE '\\'))
        END,
        CASE WHEN json_valid(?) = 1 AND json_type(?, '$.OP') = 'array' THEN
          json_set(
            ?,
            '$.OP',
            json(COALESCE((
              SELECT json_group_array(
                CASE WHEN type IN ('object', 'array') THEN json(value) ELSE value END
              )
              FROM json_each(?, '$.OP')
              WHERE NOT (type = 'object'
                AND (LOWER(TRIM(COALESCE(json_extract(value, '$.Name'), ''))) = 'secondpassword_notuse'
                     OR LOWER(TRIM(COALESCE(json_extract(value, '$.Name'), ''))) LIKE 'secondpassword\\_%' ESCAPE '\\'))
            ), '[]'))
          )
        ELSE ? END
      """;

  private LobbyPreferenceData() {}

  record StoredAccountOption(String json, boolean reset) {}

  record SanitizedOptions(String json, String strippedKeys) {}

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
    String decoded = decodeAccountOptionJson(input);
    try (var connection = db.open()) {
      SanitizedOptions sanitized = sanitizeSecurityOptions(connection, decoded);
      if (sanitized.strippedKeys() != null) {
        log.warn(
            "[Gateway] Stripped reserved AccountOption keys accountId={} keys={}",
            account,
            sanitized.strippedKeys());
      }
      AccountOptionDao.update(connection, account, sanitized.json());
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot persist account options", failure);
    }
  }

  private static String decodeAccountOptionJson(PacketReader input) {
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
            OPTION_LZMA,
            outputBytes,
            MAX_ACCOUNT_OPTION_BYTES,
            MAX_ACCOUNT_OPTION_EXPANSION_RATIO);
    try {
      return StandardCharsets.UTF_16LE.newDecoder().decode(ByteBuffer.wrap(json)).toString();
    } catch (CharacterCodingException failure) {
      throw new IllegalArgumentException("Malformed UTF-16 account options", failure);
    }
  }

  static SanitizedOptions sanitizeSecurityOptions(Connection connection, String json)
      throws SQLException {
    try (var query = connection.prepareStatement(SANITIZE_OP_SQL)) {
      for (int i = 1; i <= 8; i++) {
        query.setString(i, json);
      }
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return new SanitizedOptions(json, null);
        }
        String stripped = rows.getString(1);
        return stripped == null
            ? new SanitizedOptions(json, null)
            : new SanitizedOptions(rows.getString(2), stripped);
      }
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
