/*
 * 【模块职责】读写角色村庄出入与教程推进记录。
 * 【上游入口与下游输出】GameContext 和 RoleBusinessFrames 通过 character_progress 读取进度和所在村。
 * 【线程模型与不变量】每个入口独立取连接，村庄进入用原子 UPSERT 递增计数。
 * 【安全修改指南（供人类与轻量 AI 阅读）】验证首次入村、重复进入和没有进度行，区别静默更新与增量。
 */
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class CharacterProgressDao {
  private static final Logger log = LoggerFactory.getLogger(CharacterProgressDao.class);
  private final Database db;

  public CharacterProgressDao(Database inputDb) {
    this.db = inputDb;
  }

  public CharacterProgressDao.Progress find(long findId) {
    try {
      CharacterProgressDao.Progress currentProgress;
      try (Connection connection = this.db.open();
          PreparedStatement findCharacterProgress =
              connection.prepareStatement(
                  "SELECT character_id, enter_count, first_enter_at, tutorial_done, tutorial_stage,"
                      + " current_village, pending_guides, last_enter_at, tutorial_end_at FROM"
                      + " character_progress WHERE character_id = ?"); ) {
        findCharacterProgress.setLong(1, findId);

        try (ResultSet rows = findCharacterProgress.executeQuery()) {
          if (!rows.next()) {
            return null;
          }

          currentProgress =
              new CharacterProgressDao.Progress(
                  rows.getLong(1),
                  rows.getInt(2),
                  rows.getString(3),
                  rows.getInt(4) != 0,
                  rows.getString(5),
                  rows.getString(6),
                  rows.getString(7),
                  rows.getString(8),
                  rows.getString(9));
        }
      }

      return currentProgress;
    } catch (Exception failure) {
      throw new IllegalStateException("\u8bfb\u8fdb\u5ea6\u5931\u8d25: " + findId, failure);
    }
  }

  public void touchVillageOnLogin(long touchVillageOnLoginId) {
    try (Connection connection = this.db.open();
        PreparedStatement updateCharacterProgress =
            connection.prepareStatement(
                "UPDATE character_progress SET last_enter_at=datetime('now') WHERE"
                    + " character_id=?"); ) {
      updateCharacterProgress.setLong(1, touchVillageOnLoginId);
      updateCharacterProgress.executeUpdate();
    } catch (Exception failure) {
      log.warn(
          "[progress] \u767b\u5f55\u5237\u65b0\u57ce\u9547\u65f6\u95f4\u5931\u8d25: {}",
          failure.getMessage());
    }
  }

  public void touchVillageOnExit(
      long touchVillageOnExitId, String touchVillageOnExitKey, boolean enabled) {
    if (touchVillageOnExitId > 0L) {
      try (Connection connection = this.db.open()) {
        if (enabled && touchVillageOnExitKey != null && !touchVillageOnExitKey.isBlank()) {
          try (PreparedStatement updateCharacterProgress =
              connection.prepareStatement(
                  "UPDATE character_progress SET current_village=? WHERE character_id=?")) {
            updateCharacterProgress.setString(1, touchVillageOnExitKey);
            updateCharacterProgress.setLong(2, touchVillageOnExitId);
            updateCharacterProgress.executeUpdate();
          }
        }
      } catch (Exception failure) {
        log.warn("[progress] \u9000\u51fa\u5199\u57ce\u9547\u5931\u8d25: {}", failure.getMessage());
      }
    }
  }

  public void recordVillageEnter(long recordVillageEnterId, String recordVillageEnterKey) {
    try (Connection connection = this.db.open();
        PreparedStatement insertCharacterProgress =
            connection.prepareStatement(
                "INSERT INTO character_progress(character_id, enter_count, current_village,"
                    + " last_enter_at) VALUES(?, 1, ?, datetime('now')) ON CONFLICT(character_id)"
                    + " DO UPDATE SET enter_count = character_progress.enter_count + 1,"
                    + " current_village = excluded.current_village, last_enter_at ="
                    + " excluded.last_enter_at"); ) {
      insertCharacterProgress.setLong(1, recordVillageEnterId);
      insertCharacterProgress.setString(
          2,
          recordVillageEnterKey != null && !recordVillageEnterKey.isBlank()
              ? recordVillageEnterKey
              : "Ep01Village01");
      insertCharacterProgress.executeUpdate();

      try (PreparedStatement updateCharacterProgress =
          connection.prepareStatement(
              "UPDATE character_progress SET tutorial_done=1, tutorial_end_at=datetime('now') WHERE"
                  + " character_id=? AND tutorial_done=0 AND tutorial_end_at IS NULL")) {
        updateCharacterProgress.setLong(1, recordVillageEnterId);
        if (updateCharacterProgress.executeUpdate() > 0) {
          log.info(
              "[progress] \u2605\u7b2c\u4e00\u6b21\u8fdb\u5165\u6751\u5e84 \u21d2"
                  + " \u6559\u7a0b\u5173\u7ed3\u675f\uff08character={} village={}\uff09",
              recordVillageEnterId,
              recordVillageEnterKey);
        }
      }
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bb0\u5f55\u8fdb\u6751\u5931\u8d25: " + recordVillageEnterId, failure);
    }
  }

  public void upsert(long upsertId, String upsertKey, String inputUpsertKey, boolean enabled) {
    try (Connection connection = this.db.open();
        PreparedStatement insertCharacterProgress =
            connection.prepareStatement(
                "INSERT INTO character_progress(character_id, current_village, tutorial_stage,"
                    + " tutorial_done) VALUES(?,?,?,?) ON CONFLICT(character_id) DO UPDATE SET"
                    + " current_village=excluded.current_village,"
                    + " tutorial_stage=excluded.tutorial_stage, tutorial_end_at = CASE WHEN"
                    + " excluded.tutorial_done=1 THEN COALESCE(character_progress.tutorial_end_at,"
                    + " datetime('now')) ELSE character_progress.tutorial_end_at END,"
                    + " tutorial_done=excluded.tutorial_done"); ) {
      insertCharacterProgress.setLong(1, upsertId);
      insertCharacterProgress.setString(2, upsertKey);
      insertCharacterProgress.setString(3, inputUpsertKey);
      insertCharacterProgress.setInt(4, enabled ? 1 : 0);
      insertCharacterProgress.executeUpdate();
    } catch (Exception failure) {
      throw new IllegalStateException("\u5199\u8fdb\u5ea6\u5931\u8d25: " + upsertId, failure);
    }
  }

  public static record Progress(
      long characterId,
      int enterCount,
      String firstEnterAt,
      boolean tutorialDone,
      String tutorialStage,
      String currentVillage,
      String pendingGuides,
      String lastEnterAt,
      String tutorialEndAt) {}
}
