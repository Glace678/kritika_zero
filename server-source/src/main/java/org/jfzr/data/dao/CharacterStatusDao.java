/*
 * 【模块职责】为角色状态覆盖表提供读写。
 * 【上游入口与下游输出】当前主源码未见外部调用；all 与 put 分别读取和更新 character_status。
 * 【线程模型与不变量】每次使用自己的连接，按角色与状态键 UPSERT。
 * 【安全修改指南（供人类与轻量 AI 阅读）】合成库测跨角色同键及缺项；不能把覆盖表当完整面板。
 */
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;

public final class CharacterStatusDao {
  private final Database db;

  public CharacterStatusDao(Database inputDb) {
    this.db = inputDb;
  }

  public Map<String, Double> all(long allId) {
    LinkedHashMap orderedLookup = new LinkedHashMap();

    try {
      try (Connection connection = this.db.open();
          PreparedStatement findCharacterStatus =
              connection.prepareStatement(
                  "SELECT status_key, value FROM character_status WHERE character_id = ?"); ) {
        findCharacterStatus.setLong(1, allId);

        try (ResultSet rows = findCharacterStatus.executeQuery()) {
          while (rows.next()) {
            orderedLookup.put(rows.getString(1), rows.getDouble(2));
          }
        }
      }

      return orderedLookup;
    } catch (Exception failure) {
      throw new IllegalStateException("\u8bfb\u5c5e\u6027\u5931\u8d25: " + allId, failure);
    }
  }

  public void put(long putId, String putKey, double amount, String inputPutKey) {
    try {
      try (Connection connection = this.db.open();
          PreparedStatement insertCharacterStatus =
              connection.prepareStatement(
                  "INSERT INTO character_status(character_id, status_key, value, source) VALUES(?,?,?,?) ON CONFLICT(character_id, status_key) DO UPDATE SET value=excluded.value, source=excluded.source"); ) {
        insertCharacterStatus.setLong(1, putId);
        insertCharacterStatus.setString(2, putKey);
        insertCharacterStatus.setDouble(3, amount);
        insertCharacterStatus.setString(4, inputPutKey == null ? "default" : inputPutKey);
        insertCharacterStatus.executeUpdate();
      }
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u5199\u5c5e\u6027\u5931\u8d25: " + putId + "/" + putKey, failure);
    }
  }
}
