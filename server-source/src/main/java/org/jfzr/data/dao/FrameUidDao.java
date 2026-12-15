/*
 * 【模块职责】按职业查询帧 UID 并导入默认映射。
 * 【上游入口与下游输出】GameContext 初始化 class_frame_uid，静态种子来自类路径 TSV。
 * 【线程模型与不变量】默认种子逐行各自租借连接，不能假定整份文件原子；已有职业保留。
 * 【安全修改指南（供人类与轻量 AI 阅读）】测空键返回零、非法行和已有映射；零不是已确认 UID。
 */
package org.jfzr.data.dao;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class FrameUidDao {
  private static final Logger log = LoggerFactory.getLogger(FrameUidDao.class);
  private final Database db;

  public FrameUidDao(Database inputDb) {
    this.db = inputDb;
  }

  public void ensureSchema() {
    try (Connection connection = this.db.open();
        Statement statement = connection.createStatement(); ) {
      statement.executeUpdate(
          "CREATE TABLE IF NOT EXISTS class_frame_uid (class_code TEXT PRIMARY KEY, frame_uid "
              + " INTEGER NOT NULL, source     TEXT NOT NULL DEFAULT 'official-frame', note      "
              + " TEXT)");
    } catch (Exception failure) {
      log.warn("\u5efa class_frame_uid \u5931\u8d25: {}", failure.toString());
    }
  }

  public int frameUidOf(String frameUidOfKey) {
    if (frameUidOfKey != null && !frameUidOfKey.isBlank()) {
      try (Connection connection = this.db.open();
          PreparedStatement findClassFrameUid =
              connection.prepareStatement(
                  "SELECT frame_uid FROM class_frame_uid WHERE class_code = ? LIMIT 1"); ) {
        findClassFrameUid.setString(1, frameUidOfKey);

        try (ResultSet rows = findClassFrameUid.executeQuery()) {
          if (rows.next()) {
            int number = rows.getInt(1);
            return rows.wasNull() ? 0 : number;
          } else {
            return 0;
          }
        }
      } catch (Exception failure) {
        log.warn("\u67e5 class_frame_uid \u5931\u8d25 {}: {}", frameUidOfKey, failure.toString());
        return 0;
      }
    } else {
      return 0;
    }
  }

  public void put(String putKey, int putIndex, String inputPutKey) {
    try (Connection connection = this.db.open();
        PreparedStatement insertClassFrameUid =
            connection.prepareStatement(
                "INSERT INTO class_frame_uid(class_code, frame_uid, source, note) VALUES(?,?,?,?)"
                    + " ON CONFLICT(class_code) DO UPDATE SET frame_uid=excluded.frame_uid,"
                    + " note=excluded.note"); ) {
      insertClassFrameUid.setString(1, putKey);
      insertClassFrameUid.setInt(2, putIndex);
      insertClassFrameUid.setString(3, "official-frame");
      insertClassFrameUid.setString(4, inputPutKey);
      insertClassFrameUid.executeUpdate();
    } catch (Exception failure) {
      log.warn("\u5199 class_frame_uid \u5931\u8d25 {}: {}", putKey, failure.toString());
    }
  }

  public void ensureDefaultsFromResource(String ensureDefaultsFromResourceKey) {
    try (InputStream input = FrameUidDao.class.getResourceAsStream(ensureDefaultsFromResourceKey)) {
      if (input == null) {
        throw new IllegalStateException(
            "Missing frame UID resource: " + ensureDefaultsFromResourceKey);
      }

      String text;
      try (BufferedReader bufferedReader =
          new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
        while ((text = bufferedReader.readLine()) != null) {
          text = text.trim();
          if (!(!text.isEmpty() && !text.startsWith("#"))) {
            continue;
          }

          String[] split = text.split("\\t", -1);
          if (!(split.length >= 2)) {
            continue;
          }

          int number = Integer.parseInt(split[1].trim());
          String currentText = split.length > 2 ? split[2].trim() : "resource-config";

          try (Connection connection = this.db.open();
              PreparedStatement insertClassFrameUid =
                  connection.prepareStatement(
                      "INSERT OR IGNORE INTO class_frame_uid(class_code,frame_uid,source,note)"
                          + " VALUES(?,?,?,?)"); ) {
            insertClassFrameUid.setString(1, split[0].trim());
            insertClassFrameUid.setInt(2, number);
            insertClassFrameUid.setString(3, "official-frame-resource");
            insertClassFrameUid.setString(4, currentText);
            insertClassFrameUid.executeUpdate();
          }
        }
      }
    } catch (Exception failure) {
      throw new IllegalStateException(
          "Load frame UID resource failed: " + ensureDefaultsFromResourceKey, failure);
    }
  }
}
